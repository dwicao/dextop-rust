package com.dextop.rust.torrent

import com.dextop.rust.PackedReader
import com.dextop.rust.RustCore
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.InetSocketAddress
import kotlin.random.Random

enum class TorrentState {
    FETCHING_METADATA,
    AWAITING_FILES,
    DOWNLOADING,
    SEEDING,
    PAUSED,
    COMPLETED,
    ERROR
}

/**
 * Thin adapter over the Rust-owned torrent session (`torrent_session` in
 * dextop-core): tracker loop, peer connections, piece storage, resume
 * bitfield and completion transitions all run in Rust. This class keeps
 * the original public API, caches snapshot fields for synchronous readers
 * (manager/tests read [state]/[metainfo] directly), and forwards Rust
 * completion/metadata events to [Listener] from a shared manager poll.
 */
class TorrentSession(
    val infoHash: ByteArray,
    val magnetUri: String?,
    initialMetainfo: TorrentMetainfo?,
    val dataRoot: File,
    initialWantedFiles: Set<Int>,
    initialFilesConfirmed: Boolean,
    @Volatile var seedAfterComplete: Boolean,
    private val listener: Listener,
    private val log: (String) -> Unit = {}
) {
    interface Listener {
        fun onSessionChanged(session: TorrentSession)
        fun onMetadataReady(session: TorrentSession)
        fun onCompleted(session: TorrentSession)
    }

    data class Snapshot(
        val state: TorrentState,
        val name: String,
        val totalSelectedBytes: Long,
        val downloadedBytes: Long,
        val uploadedBytes: Long,
        val downloadSpeedBytesPerSec: Long,
        val uploadSpeedBytesPerSec: Long,
        val peerCount: Int,
        val filesConfirmed: Boolean,
        val wantedFiles: Set<Int>,
        val errorMessage: String
    )

    val infoHashHex: String = infoHash.toHex()
    val peerId: ByteArray = generatePeerId()

    @Volatile var metainfo: TorrentMetainfo? = initialMetainfo

    @Volatile var storage: TorrentStorage? = initialMetainfo?.let { TorrentStorage(dataRoot, it) }

    /** Retained for API compatibility; the live picker is Rust-owned. */
    @Volatile var picker: PiecePicker? = null

    @Volatile var wantedFiles: Set<Int> = initialWantedFiles

    @Volatile var filesConfirmed: Boolean = initialFilesConfirmed

    @Volatile var state: TorrentState = TorrentState.PAUSED

    @Volatile var errorMessage: String = ""

    private val rustId: String = infoHashHex.lowercase()
    private val magnetParsed: MagnetLink? =
        magnetUri?.let { runCatching { MagnetLink.parse(it) }.getOrNull() }
    @Volatile private var disposed = false
    private var lastCompletionEvents = 0L
    private var lastMetadataEvents = 0L
    private var lastSnapshotKey = ""

    init {
        val trackersJson = JSONArray()
        magnetParsed?.trackers?.forEach { trackersJson.put(it) }
        val wantedJson = JSONArray()
        initialWantedFiles.forEach { wantedJson.put(it) }
        val args = JSONObject()
            .put("infoHashHex", infoHashHex)
            .put("peerIdHex", peerId.toHex())
            .put("rootDir", dataRoot.absolutePath)
            .put("listenPort", LISTEN_PORT)
            .put("trackers", trackersJson)
            .put("wantedFiles", wantedJson)
            .put("filesConfirmed", initialFilesConfirmed)
            .put("seedAfterComplete", seedAfterComplete)
        magnetParsed?.displayName?.let { args.put("magnetDisplayName", it) }
        val payload = initialMetainfo?.encodeMetainfoBytes() ?: ByteArray(0)
        runCatching { RustCore.callBinaryJson("torrent.createSession", args, payload) }
            .onFailure { err ->
                log("createSession failed for ${infoHashHex.take(8)}: ${err.message ?: err.javaClass.simpleName}")
                errorMessage = err.message ?: "Failed to create torrent session"
            }
        val initial = fetchSnapshotJson()
        if (initial != null) {
            applySnapshotFields(initial)
            lastCompletionEvents = initial.optLong("completionEvents", 0L)
            lastMetadataEvents = initial.optLong("metadataReadyEvents", 0L)
            lastSnapshotKey = snapshotKey(initial)
        }
    }

    fun trackers(): List<String> =
        metainfo?.trackers ?: magnetParsed?.trackers.orEmpty()

    fun isActiveDownloading(): Boolean =
        state == TorrentState.DOWNLOADING ||
            state == TorrentState.SEEDING ||
            state == TorrentState.FETCHING_METADATA

    fun start() {
        if (disposed) return
        val current = state
        if (current == TorrentState.DOWNLOADING ||
            current == TorrentState.SEEDING ||
            current == TorrentState.FETCHING_METADATA
        ) {
            return
        }
        RustCore.callOrNull("torrent.sessionStart", JSONObject().put("id", rustId))
        silentRefresh()
        listener.onSessionChanged(this)
    }

    fun pause() {
        RustCore.callOrNull("torrent.sessionPause", JSONObject().put("id", rustId))
        silentRefresh()
        listener.onSessionChanged(this)
    }

    fun dispose() {
        if (disposed) return
        disposed = true
        RustCore.callOrNull("torrent.sessionDispose", JSONObject().put("id", rustId))
        runCatching { storage?.close() }
    }

    fun setWantedFiles(files: Set<Int>, seedAfterComplete: Boolean) {
        this.seedAfterComplete = seedAfterComplete
        if (metainfo == null) return
        wantedFiles = files
        filesConfirmed = true
        val arr = JSONArray()
        files.forEach { arr.put(it) }
        RustCore.callOrNull(
            "torrent.sessionSetWanted",
            JSONObject()
                .put("id", rustId)
                .put("files", arr)
                .put("seedAfterComplete", seedAfterComplete)
        )
        silentRefresh()
        listener.onSessionChanged(this)
    }

    fun addPeerEndpoint(address: InetSocketAddress) {
        val host = address.address?.hostAddress ?: address.hostString ?: return
        RustCore.callOrNull(
            "torrent.sessionAddPeer",
            JSONObject().put("id", rustId).put("host", host).put("port", address.port)
        )
    }

    fun addPeerEndpoints(addresses: Collection<InetSocketAddress>) {
        addresses.forEach { addPeerEndpoint(it) }
    }

    fun snapshot(): Snapshot {
        val json = fetchSnapshotJson()
        if (json != null) {
            applySnapshotFields(json)
            return snapshotFromJson(json)
        }
        val meta = metainfo
        val totalSelected = if (meta == null) {
            0L
        } else {
            val wanted = wantedFiles.ifEmpty { meta.files.indices.toSet() }
            meta.files.indices.filter { it in wanted }.sumOf { meta.files[it].length }
        }
        return Snapshot(
            state = state,
            name = meta?.name ?: magnetParsed?.displayName ?: "Torrent $infoHashHex",
            totalSelectedBytes = totalSelected,
            downloadedBytes = 0L,
            uploadedBytes = 0L,
            downloadSpeedBytesPerSec = 0L,
            uploadSpeedBytesPerSec = 0L,
            peerCount = 0,
            filesConfirmed = filesConfirmed,
            wantedFiles = wantedFiles.toSet(),
            errorMessage = errorMessage
        )
    }

    // --- Rust snapshot plumbing -------------------------------------------

    private fun fetchSnapshotJson(): JSONObject? {
        if (disposed) return null
        return RustCore.callOrNull(
            "torrent.sessionSnapshot",
            JSONObject().put("id", rustId)
        )
    }

    private fun silentRefresh() {
        val json = fetchSnapshotJson() ?: return
        applySnapshotFields(json)
    }

    // Packed snapshot for the 500ms watcher poll; layout mirrors
    // torrent_session.rs `snapshot_bytes`. Null falls back to JSON below.
    private data class PackedSnapshot(
        val state: String,
        val errorMessage: String,
        val filesConfirmed: Boolean,
        val wantedFiles: Set<Int>,
        val metainfoReady: Boolean,
        val completionEvents: Long,
        val metadataReadyEvents: Long,
        val key: String
    )

    private fun fetchSnapshotPacked(): PackedSnapshot? {
        if (disposed) return null
        val bytes = runCatching { RustCore.nativeTorrentSnapshot(rustId) }.getOrNull() ?: return null
        return runCatching {
            val r = PackedReader(bytes)
            val state = r.readStr()
            r.readStr() // name (only the cold JSON snapshot() uses it)
            val errorMessage = r.readStr()
            r.readLong() // totalSelectedBytes (ditto)
            val downloaded = r.readLong()
            val uploaded = r.readLong()
            val downSpeed = r.readLong()
            val upSpeed = r.readLong()
            val peerCount = r.readLong()
            val completionEvents = r.readLong()
            val metadataEvents = r.readLong()
            val flags = r.readU8()
            val filesConfirmed = (flags and 1) != 0
            val metainfoReady = (flags and 2) != 0
            val wantedCount = r.readU32().toInt()
            val wanted = (0 until wantedCount).map { r.readLong().toInt() }.toSet()
            val key = listOf(
                state, downloaded, uploaded, downSpeed, upSpeed,
                peerCount, metainfoReady, filesConfirmed, wanted.sorted().joinToString(","), errorMessage
            ).joinToString("|")
            PackedSnapshot(
                state = state,
                errorMessage = errorMessage,
                filesConfirmed = filesConfirmed,
                wantedFiles = wanted,
                metainfoReady = metainfoReady,
                completionEvents = completionEvents,
                metadataReadyEvents = metadataEvents,
                key = key
            )
        }.getOrNull()
    }

    private fun applySnapshotFields(packed: PackedSnapshot) {
        runCatching { state = TorrentState.valueOf(packed.state) }
        errorMessage = packed.errorMessage
        filesConfirmed = packed.filesConfirmed
        wantedFiles = packed.wantedFiles
        if (packed.metainfoReady && metainfo == null) {
            loadMetainfo()
        }
    }

    internal fun needsPolling(): Boolean =
        !disposed && (
            state == TorrentState.DOWNLOADING ||
                state == TorrentState.SEEDING ||
                state == TorrentState.FETCHING_METADATA
            )

    internal fun pollRefresh() {
        if (disposed) return
        val packed = fetchSnapshotPacked()
        if (packed != null) {
            applySnapshotFields(packed)
            while (lastCompletionEvents < packed.completionEvents) {
                lastCompletionEvents++
                listener.onCompleted(this)
            }
            while (lastMetadataEvents < packed.metadataReadyEvents) {
                lastMetadataEvents++
                listener.onMetadataReady(this)
            }
            if (packed.key != lastSnapshotKey) {
                lastSnapshotKey = packed.key
                listener.onSessionChanged(this)
            }
            return
        }
        val json = fetchSnapshotJson() ?: return
        applySnapshotFields(json)
        val completions = json.optLong("completionEvents", lastCompletionEvents)
        while (lastCompletionEvents < completions) {
            lastCompletionEvents++
            listener.onCompleted(this)
        }
        val metadataEvents = json.optLong("metadataReadyEvents", lastMetadataEvents)
        while (lastMetadataEvents < metadataEvents) {
            lastMetadataEvents++
            listener.onMetadataReady(this)
        }
        val key = snapshotKey(json)
        if (key != lastSnapshotKey) {
            lastSnapshotKey = key
            listener.onSessionChanged(this)
        }
    }

    private fun applySnapshotFields(json: JSONObject) {
        runCatching { state = TorrentState.valueOf(json.optString("state")) }
        errorMessage = json.optString("errorMessage", errorMessage)
        filesConfirmed = json.optBoolean("filesConfirmed", filesConfirmed)
        val wantedArr = json.optJSONArray("wantedFiles")
        if (wantedArr != null) {
            wantedFiles = (0 until wantedArr.length()).map { wantedArr.optInt(it) }.toSet()
        }
        if (json.optBoolean("metainfoReady") && metainfo == null) {
            loadMetainfo()
        }
    }

    private fun snapshotFromJson(json: JSONObject): Snapshot {
        val wantedArr = json.optJSONArray("wantedFiles")
        val wanted = if (wantedArr != null) {
            (0 until wantedArr.length()).map { wantedArr.optInt(it) }.toSet()
        } else {
            wantedFiles
        }
        return Snapshot(
            state = runCatching { TorrentState.valueOf(json.optString("state")) }
                .getOrDefault(state),
            name = json.optString("name").ifEmpty {
                metainfo?.name ?: magnetParsed?.displayName ?: "Torrent $infoHashHex"
            },
            totalSelectedBytes = json.optLong("totalSelectedBytes"),
            downloadedBytes = json.optLong("downloadedBytes"),
            uploadedBytes = json.optLong("uploadedBytes"),
            downloadSpeedBytesPerSec = json.optLong("downloadSpeedBytesPerSec"),
            uploadSpeedBytesPerSec = json.optLong("uploadSpeedBytesPerSec"),
            peerCount = json.optInt("peerCount"),
            filesConfirmed = json.optBoolean("filesConfirmed", filesConfirmed),
            wantedFiles = wanted,
            errorMessage = json.optString("errorMessage", errorMessage)
        )
    }

    private fun loadMetainfo() {
        if (metainfo != null) return
        val result = RustCore.callOrNull(
            "torrent.sessionMetainfo",
            JSONObject().put("id", rustId)
        ) ?: return
        val metaObj = result.optJSONObject("metainfo") ?: return
        val meta = runCatching { TorrentMetainfo.metainfoFromJson(metaObj) }.getOrNull() ?: return
        metainfo = meta
        storage = TorrentStorage(dataRoot, meta)
    }

    private fun snapshotKey(json: JSONObject): String {
        val wantedArr = json.optJSONArray("wantedFiles")
        val wantedKey = if (wantedArr == null) {
            ""
        } else {
            (0 until wantedArr.length()).map { wantedArr.optInt(it) }.sorted().joinToString(",")
        }
        return listOf(
            json.optString("state"),
            json.optLong("downloadedBytes"),
            json.optLong("uploadedBytes"),
            json.optLong("downloadSpeedBytesPerSec"),
            json.optLong("uploadSpeedBytesPerSec"),
            json.optInt("peerCount"),
            json.optBoolean("metainfoReady"),
            json.optBoolean("filesConfirmed"),
            wantedKey,
            json.optString("errorMessage")
        ).joinToString("|")
    }

    companion object {
        const val LISTEN_PORT = 6881
        const val MAX_PEERS = 50
        const val DEFAULT_ANNOUNCE_INTERVAL_SEC = 1800
        const val UPLOAD_LIMIT_BYTES_PER_SEC = 512L * 1024L
        const val MAX_METADATA_BYTES = 10L * 1024 * 1024

        fun generatePeerId(): ByteArray {
            val charset = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ"
            val randomPart = (1..12).map { charset[Random.nextInt(charset.length)] }
                .joinToString("")
            return ("-DX0001-$randomPart").toByteArray(Charsets.US_ASCII)
        }
    }
}
