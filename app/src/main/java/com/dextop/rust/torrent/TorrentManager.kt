package com.dextop.rust.torrent

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.dextop.rust.RustCore
import com.dextop.rust.crash.WebDebugLogger
import com.dextop.rust.data.DownloadRangePlanner
import com.dextop.rust.data.DownloadRecord
import com.dextop.rust.data.DownloadStatus
import com.dextop.rust.profiles.BrowserProfile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URLConnection
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/** UI-facing snapshot of one torrent (rendered inside the Downloads list). */
data class TorrentRecord(
    val infoHashHex: String,
    val name: String,
    val stateLabel: String,
    val totalBytes: Long,
    val downloadedBytes: Long,
    val uploadedBytes: Long,
    val downloadSpeedBytesPerSec: Long,
    val uploadSpeedBytesPerSec: Long,
    val peerCount: Int,
    val filesConfirmed: Boolean,
    val metainfoReady: Boolean,
    val seedAfterComplete: Boolean,
    val savedPathOrUri: String,
    val errorMessage: String,
    val magnetUri: String?,
    val addedAt: Long
) {
    val progressPercent: Int
        get() = if (totalBytes > 0L) {
            ((downloadedBytes * 100L) / totalBytes).toInt().coerceIn(0, 100)
        } else {
            0
        }

    fun toDownloadState(): DownloadStatus = when (stateLabel) {
        "DOWNLOADING", "SEEDING" -> DownloadStatus.RUNNING
        "PAUSED" -> DownloadStatus.PAUSED
        "COMPLETED" -> DownloadStatus.COMPLETED
        "ERROR" -> DownloadStatus.FAILED
        else -> DownloadStatus.QUEUED
    }

    fun detailLine(): String {
        if (RustCore.available) {
            val args = JSONObject().apply {
                put("label", stateLabel)
                put("peerCount", peerCount)
                put("downSpeed", downloadSpeedBytesPerSec)
                put("upSpeed", uploadSpeedBytesPerSec)
                put("totalBytes", totalBytes)
                put("downloadedBytes", downloadedBytes)
                put("errorMessage", errorMessage)
            }
            val result = RustCore.callOrNull("torrent.detailLine", args)
            if (result != null) return result.optString("result")
        }
        return "Torrent"
    }

    /** Stable negative id so torrent rows never collide with HTTP download ids. */
    fun syntheticDownloadId(): Long =
        -((infoHashHex.hashCode().toLong() and 0x7FFFFFFFL) + 1L)

    fun toDownloadRecord(): DownloadRecord = DownloadRecord(
        id = syntheticDownloadId(),
        filename = name,
        url = magnetUri ?: "torrent://$infoHashHex",
        mimeType = "application/x-bittorrent",
        timestamp = addedAt,
        totalBytes = totalBytes,
        downloadedBytes = downloadedBytes,
        status = toDownloadState(),
        connections = peerCount,
        supportsRange = false,
        speedBytesPerSec = downloadSpeedBytesPerSec,
        savedPathOrUri = savedPathOrUri,
        errorMessage = detailLine(),
        isPrivate = false,
        torrentKind = true,
        torrentInfoHash = infoHashHex,
        torrentState = stateLabel
    )
}

/**
 * Android-facing owner of all torrent sessions: persistence
 * (`filesDir/torrents.json` + per-torrent metainfo/data), foreground
 * service sync, and moving completed trees into public Downloads.
 * Torrents are refused while a proxy profile is active (peer traffic
 * cannot traverse Dextop's HTTP proxy bridge without leaking the IP).
 */
class TorrentManager(
    context: Context,
    private val isProxyActive: () -> Boolean
) {
    private val appContext: Context = context.applicationContext

    private val sessions = ConcurrentHashMap<String, TorrentSession>()
    private val extras = ConcurrentHashMap<String, Extra>()
    private val ioExecutor = Executors.newFixedThreadPool(3) { runnable ->
        Thread(runnable, "dextop-torrent-io").apply { isDaemon = true }
    }
    private val watchLock = Any()
    private var watchExecutor: ScheduledExecutorService? = null
    private var watchFuture: ScheduledFuture<*>? = null
    private val observerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var proxyObserverJob: Job? = null
    @Volatile private var isShutdown = false

    private val _torrents = MutableStateFlow<List<TorrentRecord>>(emptyList())
    val torrents: StateFlow<List<TorrentRecord>> = _torrents.asStateFlow()

    @Volatile private var lastEmitMs = 0L
    private val emitLock = Any()

    private data class Extra(
        var finalized: Boolean = false,
        var savedPathOrUri: String = "",
        var addedAt: Long = System.currentTimeMillis()
    )

    private val sessionListener = object : TorrentSession.Listener {
        override fun onSessionChanged(session: TorrentSession) {
            emitThrottled()
        }

        override fun onMetadataReady(session: TorrentSession) {
            persistMetainfoFile(session)
            persist()
            WebDebugLogger.log(
                "AUTH_FLOW",
                "torrent metadata ready hash=${session.infoHashHex.take(8)} files=${session.metainfo?.files?.size}"
            )
            emit(force = true)
        }

        override fun onCompleted(session: TorrentSession) {
            persist()
            WebDebugLogger.log("AUTH_FLOW", "torrent completed hash=${session.infoHashHex.take(8)}")
            finalizeCompletionAsync(session)
            emit(force = true)
        }
    }

    // --- public API --------------------------------------------------------

    fun parseTorrentBytes(bytes: ByteArray): TorrentMetainfo = TorrentMetainfo.parse(bytes)

    fun addMagnet(rawUri: String): Result<TorrentRecord> = runCatching {
        if (isProxyActive()) {
            throw IllegalStateException("Disable the proxy profile to use torrents")
        }
        val magnet = MagnetLink.parse(rawUri)
        val hex = magnet.infoHashHex
        sessions[hex]?.let { existing ->
            return@runCatching snapshotOf(existing)
        }
        val session = TorrentSession(
            infoHash = magnet.infoHash,
            magnetUri = magnet.rawUri,
            initialMetainfo = null,
            dataRoot = dataRootFor(hex),
            initialWantedFiles = emptySet(),
            initialFilesConfirmed = false,
            seedAfterComplete = false,
            listener = sessionListener,
            log = { WebDebugLogger.log("TORRENT", it) }
        )
        sessions[hex] = session
        extras.putIfAbsent(hex, Extra(addedAt = System.currentTimeMillis()))
        persist()
        WebDebugLogger.log("AUTH_FLOW", "magnet added hash=${hex.take(8)} trackers=${magnet.trackers.size}")
        session.start()
        ensureWatcherRunning()
        syncForegroundService()
        snapshotOf(session)
    }

    /**
     * Observes the active profile's proxy state and immediately pauses all active
     * torrents whenever a proxy becomes enabled, preventing direct-socket IP leaks.
     */
    fun observeProfileProxy(activeProfile: StateFlow<BrowserProfile>) {
        proxyObserverJob?.cancel()
        proxyObserverJob = observerScope.launch {
            activeProfile
                .map { it.proxy.isEnabled }
                .distinctUntilChanged()
                .collect { proxyEnabled ->
                    if (proxyEnabled) {
                        pauseAll()
                    }
                }
        }
    }

    /** Pauses every active/fetching/seeding torrent session. Returns how many were paused. */
    fun pauseAll(): Int {
        var paused = 0
        for (session in sessions.values) {
            if (session.isActiveDownloading()) {
                runCatching { session.pause() }
                paused++
            }
        }
        if (paused > 0) {
            WebDebugLogger.log("TORRENT", "paused $paused active torrent(s) due to proxy activation")
            persist()
            syncForegroundService()
            emit(force = true)
        }
        return paused
    }

    fun addTorrentBytes(
        bytes: ByteArray,
        wantedFiles: Set<Int>,
        seedAfterComplete: Boolean
    ): Result<TorrentRecord> = runCatching {
        if (isProxyActive()) {
            throw IllegalStateException("Disable the proxy profile to use torrents")
        }
        val metainfo = TorrentMetainfo.parse(bytes)
        val hex = metainfo.infoHash.toHex()
        sessions[hex]?.let { existing ->
            existing.setWantedFiles(wantedFiles, seedAfterComplete)
            persist()
            ensureWatcherRunning()
            syncForegroundService()
            emit(force = true)
            return@runCatching snapshotOf(existing)
        }
        saveMetainfoBytes(hex, bytes)
        val session = TorrentSession(
            infoHash = metainfo.infoHash,
            magnetUri = null,
            initialMetainfo = metainfo,
            dataRoot = dataRootFor(hex),
            initialWantedFiles = wantedFiles,
            initialFilesConfirmed = true,
            seedAfterComplete = seedAfterComplete,
            listener = sessionListener,
            log = { WebDebugLogger.log("TORRENT", it) }
        )
        sessions[hex] = session
        extras.putIfAbsent(hex, Extra(addedAt = System.currentTimeMillis()))
        persist()
        WebDebugLogger.log(
            "AUTH_FLOW",
            "torrent file added hash=${hex.take(8)} files=${wantedFiles.size}/${metainfo.files.size}"
        )
        session.start()
        ensureWatcherRunning()
        syncForegroundService()
        snapshotOf(session)
    }

    fun confirmFileSelection(infoHashHex: String, wantedFiles: Set<Int>, seedAfterComplete: Boolean) {
        val session = sessions[infoHashHex] ?: return
        session.setWantedFiles(wantedFiles, seedAfterComplete)
        persist()
        ensureWatcherRunning()
        syncForegroundService()
        emit(force = true)
    }

    fun metainfoFor(infoHashHex: String): TorrentMetainfo? = sessions[infoHashHex]?.metainfo

    fun pauseTorrent(infoHashHex: String) {
        val session = sessions[infoHashHex] ?: return
        WebDebugLogger.log("AUTH_FLOW", "torrent pause hash=${infoHashHex.take(8)}")
        session.pause()
        persist()
        syncForegroundService()
        emit(force = true)
    }

    fun resumeTorrent(infoHashHex: String): Result<Unit> = runCatching {
        if (isProxyActive()) {
            throw IllegalStateException("Disable the proxy profile to use torrents")
        }
        val session = sessions[infoHashHex]
            ?: throw IllegalArgumentException("Torrent not found")
        WebDebugLogger.log("AUTH_FLOW", "torrent resume hash=${infoHashHex.take(8)}")
        session.start()
        persist()
        ensureWatcherRunning()
        syncForegroundService()
        emit(force = true)
    }

    fun removeTorrent(infoHashHex: String) {
        val session = sessions.remove(infoHashHex)
        extras.remove(infoHashHex)
        runCatching { session?.dispose() }
        runCatching { dataRootFor(infoHashHex).deleteRecursively() }
        runCatching { metainfoFileFor(infoHashHex).delete() }
        WebDebugLogger.log("AUTH_FLOW", "torrent removed hash=${infoHashHex.take(8)}")
        persist()
        syncForegroundService()
        emit(force = true)
    }

    fun recordFor(infoHashHex: String): TorrentRecord? =
        _torrents.value.firstOrNull { it.infoHashHex == infoHashHex }

    /** Restores persisted sessions; active ones resume, paused ones stay paused. */
    fun restore() {
        ioExecutor.execute {
            val arr = runCatching {
                val file = stateFile()
                if (!file.exists() || file.length() > MAX_STATE_FILE_BYTES) return@runCatching JSONArray()
                JSONArray(file.readText())
            }.getOrDefault(JSONArray())
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val hex = obj.optString("infoHashHex")
                if (hex.isBlank() || sessions.containsKey(hex)) continue
                val infoHash = hexToBytes(hex) ?: continue
                val metainfo = metainfoFileFor(hex)
                    .takeIf { it.exists() && it.length() <= TorrentSession.MAX_METADATA_BYTES }
                    ?.let { file ->
                        runCatching { TorrentMetainfo.parse(file.readBytes()) }.getOrNull()
                    }
                val wanted = buildSet {
                    val wantedArr = obj.optJSONArray("wantedFiles") ?: JSONArray()
                    for (j in 0 until wantedArr.length()) add(wantedArr.optInt(j))
                }
                val session = TorrentSession(
                    infoHash = infoHash,
                    magnetUri = obj.optString("magnetUri").takeIf { it.isNotBlank() },
                    initialMetainfo = metainfo,
                    dataRoot = dataRootFor(hex),
                    initialWantedFiles = wanted,
                    initialFilesConfirmed = obj.optBoolean("filesConfirmed", metainfo != null),
                    seedAfterComplete = obj.optBoolean("seedAfterComplete", false),
                    listener = sessionListener,
                    log = { WebDebugLogger.log("TORRENT", it) }
                )
                sessions[hex] = session
                extras[hex] = Extra(
                    finalized = obj.optBoolean("finalized", false),
                    savedPathOrUri = obj.optString("savedPathOrUri", ""),
                    addedAt = obj.optLong("addedAt", System.currentTimeMillis())
                )
                val proxyActive = isProxyActive()
                when (obj.optString("state")) {
                    TorrentState.DOWNLOADING.name,
                    TorrentState.SEEDING.name,
                    TorrentState.FETCHING_METADATA.name -> {
                        if (!proxyActive) session.start()
                    }
                    TorrentState.COMPLETED.name -> {
                        // Never start peer/tracker networking for already-COMPLETED torrents,
                        // and still run local Downloads export finalization even while proxied.
                        if (extras[hex]?.finalized != true) {
                            runCatching { finalizeCompletionAsync(session) }
                        }
                    }
                    else -> Unit // PAUSED / AWAITING_FILES / ERROR stay parked
                }
            }
            emit(force = true)
            ensureWatcherRunning()
            syncForegroundService()
        }
    }

    fun shutdown() {
        isShutdown = true
        proxyObserverJob?.cancel()
        observerScope.cancel()
        synchronized(watchLock) {
            watchFuture?.cancel(false)
            watchFuture = null
            watchExecutor?.shutdownNow()
            watchExecutor = null
        }
        ioExecutor.shutdownNow()
        sessions.values.forEach { runCatching { it.dispose() } }
        sessions.clear()
        extras.clear()
    }

    private fun ensureWatcherRunning() {
        if (isShutdown || sessions.values.none { it.needsPolling() }) return
        synchronized(watchLock) {
            if (isShutdown || watchFuture != null) return
            val exec = watchExecutor ?: Executors.newSingleThreadScheduledExecutor { runnable ->
                Thread(runnable, "dextop-torrent-watch").apply { isDaemon = true }
            }.also { watchExecutor = it }
            watchFuture = exec.scheduleWithFixedDelay(
                { runCatching { pollActiveSessions() } },
                WATCH_INTERVAL_MS,
                WATCH_INTERVAL_MS,
                TimeUnit.MILLISECONDS
            )
        }
    }

    private fun pollActiveSessions() {
        if (isProxyActive()) {
            pauseAll()
            return
        }
        var anyActive = false
        for (session in sessions.values) {
            if (session.needsPolling()) {
                anyActive = true
                runCatching { session.pollRefresh() }
            }
        }
        if (!anyActive) {
            synchronized(watchLock) {
                if (sessions.values.none { it.needsPolling() }) {
                    watchFuture?.cancel(false)
                    watchFuture = null
                }
            }
        }
    }

    // --- snapshots / persistence ---------------------------------------------

    private fun snapshotOf(session: TorrentSession): TorrentRecord {
        val snap = session.snapshot()
        val extra = extras[session.infoHashHex]
        val stateLabel = if (snap.state == TorrentState.PAUSED && !snap.filesConfirmed && session.metainfo != null) {
            TorrentState.AWAITING_FILES.name
        } else {
            snap.state.name
        }
        return TorrentRecord(
            infoHashHex = session.infoHashHex,
            name = snap.name,
            stateLabel = stateLabel,
            totalBytes = snap.totalSelectedBytes,
            downloadedBytes = snap.downloadedBytes,
            uploadedBytes = snap.uploadedBytes,
            downloadSpeedBytesPerSec = snap.downloadSpeedBytesPerSec,
            uploadSpeedBytesPerSec = snap.uploadSpeedBytesPerSec,
            peerCount = snap.peerCount,
            filesConfirmed = snap.filesConfirmed,
            metainfoReady = session.metainfo != null,
            seedAfterComplete = session.seedAfterComplete,
            savedPathOrUri = extra?.savedPathOrUri.orEmpty(),
            errorMessage = snap.errorMessage,
            magnetUri = session.magnetUri,
            addedAt = extra?.addedAt ?: System.currentTimeMillis()
        )
    }

    private fun emitThrottled() {
        val now = System.currentTimeMillis()
        synchronized(emitLock) {
            if (now - lastEmitMs < 700L) return
            lastEmitMs = now
        }
        emitNow()
    }

    private fun emit(force: Boolean) {
        if (!force) {
            emitThrottled()
            return
        }
        synchronized(emitLock) { lastEmitMs = System.currentTimeMillis() }
        emitNow()
        persist()
        syncForegroundService()
    }

    private fun emitNow() {
        val records = sessions.values.map { snapshotOf(it) }
            .sortedByDescending { it.addedAt }
        _torrents.value = records
    }

    private fun syncForegroundService() {
        val anyActive = sessions.values.any { it.isActiveDownloading() }
        TorrentDownloadService.sync(appContext, anyActive)
    }

    private fun stateFile(): File = File(appContext.filesDir, "torrents.json")

    private fun metainfoDir(): File = File(appContext.filesDir, "torrents").apply { mkdirs() }

    private fun isWithinCanonicalRoot(root: File, candidate: File): Boolean = runCatching {
        val rootPath = root.canonicalPath
        val candPath = candidate.canonicalPath
        candPath == rootPath || candPath.startsWith(rootPath + File.separator)
    }.getOrDefault(false)

    private fun metainfoFileFor(infoHashHex: String): File {
        val dir = metainfoDir()
        val safeHex = TorrentMetainfo.sanitizeSegment(infoHashHex)
        val candidate = File(dir, "$safeHex.torrent")
        require(isWithinCanonicalRoot(dir, candidate)) { "Invalid metainfo path" }
        return candidate
    }

    private fun dataRootFor(infoHashHex: String): File {
        val root = File(appContext.filesDir, "torrents_data").apply { mkdirs() }
        val safeHex = TorrentMetainfo.sanitizeSegment(infoHashHex)
        val candidate = File(root, safeHex)
        require(isWithinCanonicalRoot(root, candidate)) { "Invalid torrent data path" }
        return candidate.apply { mkdirs() }
    }

    private fun saveMetainfoBytes(infoHashHex: String, bytes: ByteArray) {
        runCatching {
            val tmp = File(metainfoDir(), "$infoHashHex.torrent.tmp")
            tmp.writeBytes(bytes)
            val dest = metainfoFileFor(infoHashHex)
            if (!tmp.renameTo(dest)) {
                dest.writeBytes(bytes)
                tmp.delete()
            }
        }
    }

    private fun persistMetainfoFile(session: TorrentSession) {
        val meta = session.metainfo ?: return
        saveMetainfoBytes(session.infoHashHex, meta.encodeMetainfoBytes())
    }

    private fun persist() {
        val arr = JSONArray()
        for (session in sessions.values) {
            val snap = session.snapshot()
            val extra = extras[session.infoHashHex]
            arr.put(JSONObject().apply {
                put("infoHashHex", session.infoHashHex)
                put("magnetUri", session.magnetUri ?: "")
                put("state", snap.state.name)
                put("filesConfirmed", snap.filesConfirmed)
                put("wantedFiles", JSONArray(snap.wantedFiles.toList()))
                put("seedAfterComplete", session.seedAfterComplete)
                put("finalized", extra?.finalized ?: false)
                put("savedPathOrUri", extra?.savedPathOrUri ?: "")
                put("addedAt", extra?.addedAt ?: System.currentTimeMillis())
            })
        }
        runCatching {
            val tmp = File(appContext.filesDir, "torrents.json.tmp")
            tmp.writeText(arr.toString())
            val dest = stateFile()
            if (!tmp.renameTo(dest)) {
                dest.writeText(arr.toString())
                tmp.delete()
            }
        }
    }

    // --- completion finalize (copy data tree into public Downloads) -----------

    private fun finalizeCompletionAsync(session: TorrentSession) {
        ioExecutor.execute {
            val hex = session.infoHashHex
            val extra = extras[hex] ?: return@execute
            synchronized(extra) {
                if (extra.finalized) return@execute
                extra.finalized = true // claim; reset below on failure
            }
            val meta = session.metainfo
            val store = session.storage
            if (meta == null || store == null) {
                synchronized(extra) { extra.finalized = false }
                return@execute
            }
            val wantedFiles = session.wantedFiles.ifEmpty { meta.files.indices.toSet() }
            val sourceRoot = store.torrentDir
            val keepForSeeding = session.seedAfterComplete
            var success = true
            var savedLabel = sourceRoot.absolutePath
            if (!keepForSeeding) {
                runCatching { store.close() }
            }
            try {
                for (index in wantedFiles.sorted()) {
                    if (index !in meta.files.indices) {
                        success = false
                        break
                    }
                    val source = store.fileForIndex(index)
                    if (!source.exists()) {
                        success = false
                        break
                    }
                    val subPath = meta.files[index].path.joinToString("/")
                    val copied = copyToPublicDownloads(
                        source = source,
                        torrentName = meta.name,
                        relativeSubPath = subPath
                    )
                    if (!copied) {
                        success = false
                        break
                    }
                }
                if (success) {
                    savedLabel = publicDownloadsLabel(meta.name)
                }
            } catch (err: Throwable) {
                success = false
                WebDebugLogger.log("TORRENT", "finalize copy failed: ${err.message}")
            }
            synchronized(extra) {
                extra.finalized = success
                extra.savedPathOrUri = savedLabel
            }
            if (success && !keepForSeeding) {
                runCatching { session.dataRoot.deleteRecursively() }
            }
            persist()
            emit(force = true)
        }
    }

    private fun publicDownloadsLabel(torrentName: String): String =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            "Downloads/Dextop/$torrentName"
        } else {
            File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                "Dextop/$torrentName"
            ).absolutePath
        }

    private fun copyToPublicDownloads(
        source: File,
        torrentName: String,
        relativeSubPath: String
    ): Boolean {
        val mime = URLConnection.guessContentTypeFromName(source.name)
            ?: "application/octet-stream"
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            copyViaMediaStore(source, torrentName, relativeSubPath, mime)
        } else {
            copyViaLegacyExternalStorage(source, torrentName, relativeSubPath)
        }
    }

    @androidx.annotation.RequiresApi(Build.VERSION_CODES.Q)
    private fun copyViaMediaStore(
        source: File,
        torrentName: String,
        relativeSubPath: String,
        mime: String
    ): Boolean {
        val resolver = appContext.contentResolver
        val relativeDir = if (relativeSubPath.isBlank()) {
            "Download/Dextop/$torrentName"
        } else {
            "Download/Dextop/$torrentName/${relativeSubPath.substringBeforeLast('/', "")}"
                .trimEnd('/')
        }
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, source.name)
            put(MediaStore.Downloads.MIME_TYPE, mime)
            put(MediaStore.Downloads.RELATIVE_PATH, relativeDir)
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val uri: Uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: return false
        return try {
            val out = resolver.openOutputStream(uri)
            if (out == null) {
                runCatching { resolver.delete(uri, null, null) }
                return false
            }
            out.use { stream ->
                source.inputStream().use { input -> input.copyTo(stream) }
            }
            values.clear()
            values.put(MediaStore.Downloads.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            true
        } catch (err: Throwable) {
            runCatching { resolver.delete(uri, null, null) }
            false
        }
    }

    @Suppress("DEPRECATION")
    private fun copyViaLegacyExternalStorage(source: File, torrentName: String, relativeSubPath: String): Boolean {
        val base = File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
            "Dextop/$torrentName"
        )
        val target = if (relativeSubPath.isBlank()) File(base, source.name) else File(base, relativeSubPath)
        if (!isWithinCanonicalRoot(base, target)) {
            WebDebugLogger.log("TORRENT", "Blocked path traversal in legacy export: $relativeSubPath")
            return false
        }
        target.parentFile?.mkdirs()
        return runCatching {
            source.inputStream().use { input ->
                target.outputStream().use { output -> input.copyTo(output) }
            }
            true
        }.getOrDefault(false)
    }

    companion object {
        private const val WATCH_INTERVAL_MS = 500L
        private const val MAX_STATE_FILE_BYTES = 4L * 1024 * 1024
    }
}
