package com.dextop.rust.torrent

import com.dextop.rust.RustCore
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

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
 * One torrent download session (pure JVM: files + sockets + threads).
 * The Android-facing [TorrentManager] owns persistence, UI snapshots,
 * the foreground service, and moving completed data to public Downloads.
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
    val peerId: ByteArray = PeerConnection.generatePeerId()

    @Volatile var metainfo: TorrentMetainfo? = initialMetainfo
        private set
    @Volatile var storage: TorrentStorage? = null
        private set
    @Volatile var picker: PiecePicker? = null
        private set
    @Volatile var wantedFiles: Set<Int> = initialWantedFiles
        private set
    @Volatile var filesConfirmed: Boolean = initialFilesConfirmed
        private set
    @Volatile var state: TorrentState = TorrentState.PAUSED
        private set
    @Volatile var errorMessage: String = ""
        private set

    private val downloadedConfirmedBytes = AtomicLong(0)
    private val uploadedBytesTotal = AtomicLong(0)
    private val downloadWireBytes = AtomicLong(0)

    private val downloadLimiter = RateLimiter(0L)
    private val uploadLimiter = RateLimiter(UPLOAD_LIMIT_BYTES_PER_SEC)

    private val executor = Executors.newCachedThreadPool { runnable ->
        Thread(runnable, "dextop-torrent").apply { isDaemon = true }
    }
    private val peers = ConcurrentHashMap<String, PeerConnection>()
    private val connectingEndpoints = ConcurrentHashMap.newKeySet<String>()
    private val knownEndpoints = ConcurrentHashMap<String, InetSocketAddress>()

    @Volatile private var generation = 0
    @Volatile private var disposed = false
    private var completedEventAnnounced = false
    private var lastTrackerError: String = ""

    // BEP9 metadata assembly.
    private val metadataLock = Any()
    private val metadataPieces = HashMap<Int, ByteArray>()
    private var metadataTotalSize: Long? = null

    // Speed sampling (updated from snapshot()).
    private var speedSampleLock = Any()
    private var speedSampleTimeMs = 0L
    private var speedSampleDownloaded = 0L
    private var speedSampleUploaded = 0L
    private var lastDownloadSpeed = 0L
    private var lastUploadSpeed = 0L

    init {
        dataRoot.mkdirs()
    }

    fun trackers(): List<String> =
        metainfo?.trackers
            ?: runCatching { magnetUri?.let { MagnetLink.parse(it).trackers } }
                .getOrDefault(emptyList())
                .orEmpty()

    fun isActiveDownloading(): Boolean {
        if (RustCore.available) {
            val args = JSONObject().put("state", state.name)
            val result = RustCore.callOrNull("torrent.isActiveDownloading", args)
            if (result != null) return result.optBoolean("result")
        }
        return false
    }

    fun start() {
        if (disposed) return
        synchronized(this) {
            if (state == TorrentState.DOWNLOADING ||
                state == TorrentState.SEEDING ||
                state == TorrentState.FETCHING_METADATA
            ) {
                return
            }
            generation++
        }
        val gen = generation
        try {
            val meta = metainfo
            if (meta == null) {
                state = TorrentState.FETCHING_METADATA
                errorMessage = ""
                startLoops(gen)
            } else if (!filesConfirmed) {
                state = TorrentState.AWAITING_FILES
                ensureStorageAndPicker()
            } else {
                ensureStorageAndPicker()
                val activePicker = picker!!
                if (activePicker.allWantedComplete()) {
                    onAllPiecesComplete()
                } else {
                    state = TorrentState.DOWNLOADING
                    errorMessage = ""
                    startLoops(gen)
                }
            }
        } catch (err: Throwable) {
            state = TorrentState.ERROR
            errorMessage = err.message ?: "Torrent failed to start"
            log("start failed: ${err.message}")
        }
        listener.onSessionChanged(this)
    }

    fun pause() {
        val wasSeeding = state == TorrentState.SEEDING
        val allComplete = picker?.allWantedComplete() == true && filesConfirmed
        synchronized(this) { generation++ }
        closeAllPeers()
        persistBitfield()
        state = when {
            metainfo == null -> TorrentState.PAUSED
            !filesConfirmed -> TorrentState.AWAITING_FILES
            allComplete -> TorrentState.COMPLETED
            else -> TorrentState.PAUSED
        }
        if (wasSeeding && state == TorrentState.COMPLETED) {
            listener.onCompleted(this)
        }
        listener.onSessionChanged(this)
    }

    fun dispose() {
        disposed = true
        synchronized(this) { generation++ }
        closeAllPeers()
        runCatching { executor.shutdownNow() }
        runCatching { storage?.close() }
    }

    fun setWantedFiles(files: Set<Int>, seedAfterComplete: Boolean) {
        this.seedAfterComplete = seedAfterComplete
        val meta = metainfo ?: return
        wantedFiles = files
        filesConfirmed = true
        synchronized(metadataLock) {
            metadataPieces.clear()
        }
        ensureStorageAndPicker()
        val activePicker = picker ?: return
        downloadedConfirmedBytes.set(confirmedDownloadedBytes(meta, activePicker))
        if (activePicker.allWantedComplete()) {
            onAllPiecesComplete()
        } else if (state == TorrentState.AWAITING_FILES || state == TorrentState.PAUSED) {
            start()
            return
        } else if (state == TorrentState.SEEDING) {
            // Selection grew while seeding: go back to downloading the rest.
            synchronized(this) {
                generation++
                state = TorrentState.DOWNLOADING
            }
            startLoops(generation)
        }
        listener.onSessionChanged(this)
    }

    fun addPeerEndpoint(address: InetSocketAddress) {
        val key = endpointKey(address)
        knownEndpoints.putIfAbsent(key, address)
        if (!isActiveDownloading()) return
        launchConnectTask(generation, address)
    }

    fun addPeerEndpoints(addresses: Collection<InetSocketAddress>) {
        addresses.forEach { addPeerEndpoint(it) }
    }

    fun snapshot(): Snapshot {
        val meta = metainfo
        val totalSelected = if (meta == null) {
            0L
        } else if (RustCore.available) {
            val lengths = JSONArray().apply { meta.files.forEach { put(it.length) } }
            val wanted = JSONArray().apply { wantedFiles.forEach { put(it) } }
            val args = JSONObject().apply {
                put("lengths", lengths)
                put("wanted", wanted)
            }
            val result = RustCore.callOrNull("torrent.totalSelectedBytes", args)
            result?.optLong("result") ?: 0L
        } else {
            val wanted = effectiveWantedFiles(meta)
            meta.files.indices.filter { it in wanted }.sumOf { meta.files[it].length }
        }
        updateSpeeds()
        val peerCount = peers.size
        val error = if (RustCore.available) {
            val args = JSONObject().apply {
                put("state", state.name)
                put("errorMessage", errorMessage)
                put("peerCount", peerCount)
                put("lastTrackerError", lastTrackerError)
            }
            val result = RustCore.callOrNull("torrent.snapshotError", args)
            result?.optString("result") ?: errorMessage
        } else {
            errorMessage
        }
        return Snapshot(
            state = state,
            name = meta?.name ?: runCatching {
                magnetUri?.let { MagnetLink.parse(it).displayName }
            }.getOrNull() ?: "Torrent $infoHashHex",
            totalSelectedBytes = totalSelected,
            downloadedBytes = downloadedConfirmedBytes.get(),
            uploadedBytes = uploadedBytesTotal.get(),
            downloadSpeedBytesPerSec = lastDownloadSpeed,
            uploadSpeedBytesPerSec = lastUploadSpeed,
            peerCount = peerCount,
            filesConfirmed = filesConfirmed,
            wantedFiles = wantedFiles.toSet(),
            errorMessage = error
        )
    }

    // --- storage / picker setup -------------------------------------------

    private fun effectiveWantedFiles(meta: TorrentMetainfo): Set<Int> {
        if (RustCore.available) {
            val wanted = JSONArray().apply { wantedFiles.forEach { put(it) } }
            val args = JSONObject().apply {
                put("fileCount", meta.files.size)
                put("wanted", wanted)
            }
            val result = RustCore.callOrNull("torrent.effectiveWanted", args)
            if (result != null) {
                val arr = result.optJSONArray("indices") ?: JSONArray()
                return (0 until arr.length()).map { arr.optInt(it) }.toSet()
            }
        }
        return if (wantedFiles.isEmpty()) meta.files.indices.toSet() else wantedFiles
    }

    @Synchronized
    private fun ensureStorageAndPicker() {
        val meta = metainfo ?: return
        val store = storage ?: TorrentStorage(dataRoot, meta).also { created ->
            created.ensureFiles()
            storage = created
        }
        if (picker == null) {
            val wanted = PiecePicker.wantedPiecesForFiles(meta, effectiveWantedFiles(meta))
            val newPicker = PiecePicker(meta.pieceCount, wanted)
            picker = newPicker
            restoreResumeBitfield(meta, store, newPicker)
            downloadedConfirmedBytes.set(confirmedDownloadedBytes(meta, newPicker))
        } else {
            val wanted = PiecePicker.wantedPiecesForFiles(meta, effectiveWantedFiles(meta))
            picker!!.setWantedPieces(wanted)
        }
    }

    private fun confirmedDownloadedBytes(meta: TorrentMetainfo, activePicker: PiecePicker): Long {
        val completed = activePicker.completedSnapshot()
        var total = 0L
        for (piece in completed.indices) {
            if (completed[piece] && activePicker.isWanted(piece)) {
                total += meta.pieceByteCount(piece)
            }
        }
        return total
    }

    private fun restoreResumeBitfield(meta: TorrentMetainfo, store: TorrentStorage, activePicker: PiecePicker) {
        val bitfieldFile = bitfieldFile()
        if (!bitfieldFile.exists()) return
        val bytes = runCatching { bitfieldFile.readBytes() }.getOrNull() ?: return
        var index = 0
        for (piece in 0 until meta.pieceCount) {
            val bytePos = piece / 8
            if (bytePos >= bytes.size) break
            val marked = (bytes[bytePos].toInt() and (0x80 shr (piece % 8))) != 0
            if (!marked) continue
            if (store.verifyPieceOnDisk(piece)) {
                activePicker.markCompleted(piece)
                index++
            }
        }
        log("resume: verified $index pieces from bitfield")
    }

    private fun bitfieldFile(): File = File(dataRoot, "bitfield.bin")

    private fun persistBitfield() {
        val activePicker = picker ?: return
        val completed = activePicker.completedSnapshot()
        val bytes = ByteArray((completed.size + 7) / 8)
        for (piece in completed.indices) {
            if (completed[piece]) {
                bytes[piece / 8] = (bytes[piece / 8].toInt() or (0x80 shr (piece % 8))).toByte()
            }
        }
        runCatching {
            val tmp = File(dataRoot, "bitfield.bin.tmp")
            tmp.writeBytes(bytes)
            if (!tmp.renameTo(bitfieldFile())) {
                bitfieldFile().writeBytes(bytes)
                tmp.delete()
            }
        }
    }

    private fun closeAllPeers() {
        val snapshot = peers.values.toList()
        peers.clear()
        snapshot.forEach { runCatching { it.close() } }
    }

    // --- tracker + peer loops ----------------------------------------------

    private fun isGenerationActive(gen: Int): Boolean =
        gen == generation && !disposed && isActiveDownloading()

    private fun startLoops(gen: Int) {
        executor.execute { trackerLoop(gen) }
        knownEndpoints.values.forEach { launchConnectTask(gen, it) }
    }

    private fun trackerLoop(gen: Int) {
        var announceIntervalSec = DEFAULT_ANNOUNCE_INTERVAL_SEC
        var firstAnnounce = true
        while (isGenerationActive(gen)) {
            val trackers = trackers()
            if (trackers.isEmpty()) {
                lastTrackerError = "No trackers available for this torrent"
                sleepInterruptibly(30_000L, gen)
                continue
            }
            val meta = metainfo
            val wantedTotal = if (meta != null) {
                effectiveWantedFiles(meta).sumOf { meta.files[it].length }
            } else {
                0L
            }
            val left = (wantedTotal - downloadedConfirmedBytes.get()).coerceAtLeast(0L)
            val event = when {
                completedEventAnnounced -> TrackerClient.EVENT_NONE
                firstAnnounce && state == TorrentState.FETCHING_METADATA -> TrackerClient.EVENT_STARTED
                firstAnnounce -> TrackerClient.EVENT_STARTED
                state == TorrentState.SEEDING && !completedEventAnnounced -> TrackerClient.EVENT_COMPLETED
                else -> TrackerClient.EVENT_NONE
            }
            var anySuccess = false
            var minInterval = Int.MAX_VALUE
            for (trackerUrl in trackers) {
                if (!isGenerationActive(gen)) break
                try {
                    val result = TrackerClient.announce(
                        trackerUrl = trackerUrl,
                        infoHash = infoHash,
                        peerId = peerId,
                        listenPort = LISTEN_PORT,
                        uploaded = uploadedBytesTotal.get(),
                        downloaded = downloadedConfirmedBytes.get(),
                        left = if (meta == null) 0L else left,
                        event = event,
                        timeoutMs = 15_000
                    )
                    anySuccess = true
                    if (result.intervalSec < minInterval) minInterval = result.intervalSec
                    addPeerEndpoints(result.peers)
                } catch (err: Throwable) {
                    lastTrackerError = "${trackerHost(trackerUrl)}: ${err.message?.take(80) ?: "unreachable"}"
                }
            }
            if (event == TrackerClient.EVENT_COMPLETED && anySuccess) {
                completedEventAnnounced = true
            }
            firstAnnounce = false
            if (anySuccess) {
                lastTrackerError = ""
                if (minInterval != Int.MAX_VALUE) announceIntervalSec = minInterval
            }
            val sleepMs = if (anySuccess) {
                (announceIntervalSec * 1000L).coerceIn(30_000L, 3_600_000L)
            } else {
                30_000L
            }
            sleepInterruptibly(sleepMs, gen)
        }
    }

    private fun trackerHost(url: String): String =
        runCatching { java.net.URI(url).host }.getOrNull() ?: "tracker"

    private fun sleepInterruptibly(ms: Long, gen: Int) {
        var remaining = ms
        while (remaining > 0 && isGenerationActive(gen)) {
            val chunk = minOf(remaining, 1_000L)
            try {
                Thread.sleep(chunk)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                return
            }
            remaining -= chunk
        }
    }

    private fun endpointKey(address: InetSocketAddress): String {
        val host = address.address?.hostAddress ?: address.hostString ?: address.toString()
        return "$host:${address.port}"
    }

    private fun launchConnectTask(gen: Int, address: InetSocketAddress) {
        val key = endpointKey(address)
        if (key in connectingEndpoints || peers.containsKey(key)) return
        if (!connectingEndpoints.add(key)) return
        executor.execute {
            try {
                while (isGenerationActive(gen)) {
                    if (peers.size >= MAX_PEERS) {
                        sleepInterruptibly(5_000L, gen)
                        continue
                    }
                    val callbacks = sessionCallbacks(gen)
                    val connection = PeerConnection(address, infoHash, peerId, callbacks)
                    peers[key] = connection
                    try {
                        connection.run()
                    } catch (err: Throwable) {
                        log("peer $key failed: ${err.message}")
                    } finally {
                        peers.remove(key, connection)
                    }
                    if (!isGenerationActive(gen)) break
                    sleepInterruptibly(15_000L, gen)
                }
            } finally {
                connectingEndpoints.remove(key)
            }
        }
    }

    private fun sessionCallbacks(gen: Int): PeerConnection.Callbacks = object : PeerConnection.Callbacks {
        override fun isActive(): Boolean = isGenerationActive(gen)

        override fun metainfo(): TorrentMetainfo? = this@TorrentSession.metainfo

        override fun pickPiece(havePieces: Set<Int>): Int? {
            if (!filesConfirmed) return null
            if (state != TorrentState.DOWNLOADING) return null
            return picker?.pick(havePieces)
        }

        override fun acquirePiece(piece: Int) {
            picker?.acquireInFlight(piece)
        }

        override fun releasePiece(piece: Int) {
            picker?.releaseInFlight(piece)
        }

        override fun onPieceData(peer: PeerConnection, piece: Int, data: ByteArray) {
            handlePieceData(piece, data)
        }

        override fun onMetadataPiece(peer: PeerConnection, pieceIndex: Int, data: ByteArray) {
            handleMetadataPiece(pieceIndex, data)
        }

        override fun onMetadataSize(peer: PeerConnection, size: Long) {
            synchronized(metadataLock) {
                if (metadataTotalSize == null && size in 1..MAX_METADATA_BYTES) {
                    metadataTotalSize = size
                }
            }
        }

        override fun onBitfield(peer: PeerConnection) {
            val meta = metainfo ?: return
            val activePicker = picker ?: return
            activePicker.onPeerBitfield(BooleanArray(meta.pieceCount) { it in peer.havePieces })
        }

        override fun onHave(peer: PeerConnection, piece: Int) {
            picker?.onHave(piece)
        }

        override fun onPeerDisconnected(peer: PeerConnection) {
            picker?.onPeerPiecesGone(peer.havePieces)
            listener.onSessionChanged(this@TorrentSession)
        }

        override fun readPieceBlock(piece: Int, begin: Int, length: Int): ByteArray? {
            val meta = metainfo ?: return null
            val store = storage ?: return null
            if (piece !in 0 until meta.pieceCount) return null
            val activePicker = picker ?: return null
            if (!activePicker.isComplete(piece)) return null
            val offset = piece.toLong() * meta.pieceLength + begin.toLong()
            val bytes = runCatching { store.readRange(offset, length) }.getOrNull() ?: return null
            uploadedBytesTotal.addAndGet(bytes.size.toLong())
            return bytes
        }

        override fun downloadLimiter(): RateLimiter = downloadLimiter

        override fun uploadLimiter(): RateLimiter = uploadLimiter

        override fun log(message: String) {
            this@TorrentSession.log(message)
        }
    }

    // --- piece + metadata handling -------------------------------------------

    private fun handlePieceData(piece: Int, data: ByteArray) {
        val meta = metainfo ?: return
        val store = storage ?: return
        val activePicker = picker ?: return
        if (piece !in 0 until meta.pieceCount) return
        if (!store.verifyPiece(piece, data)) {
            activePicker.releaseInFlight(piece)
            log("piece $piece failed SHA1 check, will re-request")
            return
        }
        try {
            store.writePiece(piece, data)
        } catch (err: Throwable) {
            log("piece $piece write failed: ${err.message}")
            activePicker.releaseInFlight(piece)
            return
        }
        val wasWanted = activePicker.isWanted(piece)
        activePicker.markCompleted(piece)
        if (wasWanted) {
            downloadedConfirmedBytes.addAndGet(meta.pieceByteCount(piece))
        }
        persistBitfield()
        val peersSnapshot = peers.values.toList()
        if (wasWanted) {
            peersSnapshot.forEach { runCatching { it.sendHave(piece) } }
        }
        log("piece $piece complete (${activePicker.completedWantedCount}/${activePicker.wantedCount})")
        if (activePicker.allWantedComplete()) {
            onAllPiecesComplete()
        }
        listener.onSessionChanged(this)
    }

    private fun handleMetadataPiece(pieceIndex: Int, data: ByteArray) {
        var assembled: ByteArray? = null
        synchronized(metadataLock) {
            if (metainfo != null) return
            metadataPieces[pieceIndex] = data
            val totalSize = metadataTotalSize ?: return
            val totalPieces = ((totalSize + PeerConnection.METADATA_PIECE_SIZE - 1) /
                PeerConnection.METADATA_PIECE_SIZE).toInt()
            if (metadataPieces.size < totalPieces) return
            if ((0 until totalPieces).any { it !in metadataPieces }) return
            val joined = java.io.ByteArrayOutputStream(totalSize.toInt())
            for (i in 0 until totalPieces) {
                joined.write(metadataPieces.getValue(i))
            }
            assembled = joined.toByteArray()
        }
        val infoBytes = assembled ?: return
        try {
            require(infoBytes.size.toLong() == (metadataTotalSize ?: -1L)) {
                "Metadata size mismatch"
            }
            require(sha1(infoBytes).contentEquals(infoHash)) {
                "Metadata infohash verification failed"
            }
            val info = Bencode.parse(infoBytes).asBencodeMap()
                ?: throw IllegalArgumentException("Corrupt metadata received from peer")
            val magnetTrackers = trackers()
            val meta = TorrentMetainfo.fromInfoDict(
                info = info,
                infoHash = infoHash,
                announce = magnetTrackers.firstOrNull(),
                announceList = if (magnetTrackers.isNotEmpty()) listOf(magnetTrackers) else emptyList()
            )
            onMetainfoReady(meta)
        } catch (err: Throwable) {
            log("metadata assembly failed: ${err.message}")
            synchronized(metadataLock) { metadataPieces.clear() }
        }
    }

    private fun onMetainfoReady(meta: TorrentMetainfo) {
        metainfo = meta
        ensureStorageAndPicker()
        // Peers that sent bitfields before metadata existed were not yet
        // registered in picker availability; register them now.
        picker?.let { activePicker ->
            peers.values.forEach { peer ->
                activePicker.onPeerBitfield(
                    BooleanArray(meta.pieceCount) { it in peer.havePieces }
                )
            }
        }
        state = if (filesConfirmed) {
            if (picker?.allWantedComplete() == true) TorrentState.COMPLETED else TorrentState.DOWNLOADING
        } else {
            TorrentState.AWAITING_FILES
        }
        log("metadata ready: ${meta.files.size} files, ${meta.totalLength} bytes")
        listener.onMetadataReady(this)
        listener.onSessionChanged(this)
        if (state == TorrentState.COMPLETED) {
            onAllPiecesComplete()
        }
    }

    private fun onAllPiecesComplete() {
        val meta = metainfo ?: return
        val store = storage ?: return
        persistBitfield()
        if (seedAfterComplete) {
            if (state != TorrentState.SEEDING) {
                state = TorrentState.SEEDING
                errorMessage = ""
                completedEventAnnounced = false
                log("download complete, seeding")
                listener.onSessionChanged(this)
            }
            return
        }
        synchronized(this) {
            if (state == TorrentState.COMPLETED) return
            state = TorrentState.COMPLETED
            generation++
        }
        closeAllPeers()
        runCatching { store.pruneUnwanted(wantedFiles) }
        log("download complete")
        listener.onCompleted(this)
        listener.onSessionChanged(this)
    }

    private fun updateSpeeds() {
        synchronized(speedSampleLock) {
            val now = System.currentTimeMillis()
            if (speedSampleTimeMs == 0L) {
                speedSampleTimeMs = now
                speedSampleDownloaded = downloadedConfirmedBytes.get()
                speedSampleUploaded = uploadedBytesTotal.get()
                lastDownloadSpeed = 0
                lastUploadSpeed = 0
                return
            }
            val elapsedMs = now - speedSampleTimeMs
            if (elapsedMs < 500L) return
            val dlDelta = downloadedConfirmedBytes.get() - speedSampleDownloaded
            val ulDelta = uploadedBytesTotal.get() - speedSampleUploaded
            lastDownloadSpeed = if (elapsedMs > 0) dlDelta * 1000L / elapsedMs else 0L
            lastUploadSpeed = if (elapsedMs > 0) ulDelta * 1000L / elapsedMs else 0L
            speedSampleTimeMs = now
            speedSampleDownloaded = downloadedConfirmedBytes.get()
            speedSampleUploaded = uploadedBytesTotal.get()
            downloadWireBytes.set(0)
        }
    }

    companion object {
        const val LISTEN_PORT = 6881
        const val MAX_PEERS = 50
        const val DEFAULT_ANNOUNCE_INTERVAL_SEC = 1800
        const val UPLOAD_LIMIT_BYTES_PER_SEC = 512L * 1024L
        const val MAX_METADATA_BYTES = 10L * 1024 * 1024
    }
}
