package com.dextop.rust.data

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import androidx.core.app.NotificationCompat
import com.dextop.rust.R
import com.dextop.rust.RustCore
import com.dextop.rust.crash.CrashLogger
import com.dextop.rust.crash.WebDebugLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.mozilla.geckoview.GeckoResult
import org.mozilla.geckoview.GeckoRuntime
import org.mozilla.geckoview.GeckoWebExecutor
import org.mozilla.geckoview.WebRequest
import org.mozilla.geckoview.WebResponse
import java.io.Closeable
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URL
import java.io.EOFException
import java.net.ConnectException
import java.net.ProtocolException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLHandshakeException
import com.dextop.rust.profiles.ProxyConfig
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Multi-connection HTTP Range download engine with Gecko session stream support and persisted pause/resume state.
 */
class MultiConnectionDownloader(
    context: Context,
    private val repository: BrowserRepository
) {
    companion object {
        private const val CHANNEL_ID = "dextop_downloads"
        private const val CONNECT_TIMEOUT_MS = 15_000
        private const val READ_TIMEOUT_MS = 30_000
        private const val BUFFER_SIZE = 128 * 1024
        private const val MAX_REDIRECTS = 6
        private const val UI_UPDATE_INTERVAL_MS = 400L
        // Chunk-meta persistence cadence during active transfer; pause/finish always save.
        // A crash loses at most this much recorded progress (resume re-fetches the tail).
        private const val META_SAVE_INTERVAL_MS = 5_000L

        internal fun effectivePort(uri: java.net.URI): Int = when {
            uri.port > 0 -> uri.port
            uri.scheme.equals("https", ignoreCase = true) -> 443
            uri.scheme.equals("http", ignoreCase = true) -> 80
            else -> uri.port
        }

        internal fun sanitizeHeadersForRedirect(
            headers: Map<String, String>,
            fromUrl: String,
            toUrl: String
        ): Map<String, String> {
            if (headers.isEmpty()) return headers
            val fromUri = runCatching { java.net.URI(fromUrl) }.getOrNull() ?: return headers
            val toUri = runCatching { java.net.URI(toUrl) }.getOrNull() ?: return headers
            val sameOrigin = fromUri.scheme.equals(toUri.scheme, ignoreCase = true) &&
                fromUri.host.equals(toUri.host, ignoreCase = true) &&
                effectivePort(fromUri) == effectivePort(toUri)
            if (sameOrigin) return headers
            val isDowngrade = fromUri.scheme.equals("https", ignoreCase = true) &&
                toUri.scheme.equals("http", ignoreCase = true)
            val result = LinkedHashMap<String, String>(headers.size)
            for ((k, v) in headers) {
                when {
                    k.equals("Authorization", ignoreCase = true) -> continue
                    k.equals("Cookie", ignoreCase = true) -> continue
                    k.equals("Referer", ignoreCase = true) -> {
                        if (isDowngrade) continue
                        val refUri = runCatching { java.net.URI(v.trim()) }.getOrNull()
                        if (refUri != null && refUri.scheme != null && refUri.host != null) {
                            val refDowngrade = refUri.scheme.equals("https", ignoreCase = true) &&
                                toUri.scheme.equals("http", ignoreCase = true)
                            if (!refDowngrade) {
                                val portPart = if (refUri.port > 0) ":${refUri.port}" else ""
                                result[k] = "${refUri.scheme}://${refUri.host}$portPart/"
                            }
                        }
                    }
                    else -> result[k] = v
                }
            }
            return result
        }
    }

    data class InitialStreamSource(
        val stream: InputStream,
        val statusCode: Int,
        val totalBytes: Long,
        val supportsRange: Boolean,
        val etag: String,
        val contentType: String
    )

    private data class StreamResponse(
        val finalUrl: String,
        val statusCode: Int,
        val contentLength: Long,
        val contentType: String,
        val etag: String,
        val acceptRanges: String,
        val contentRange: String,
        val body: InputStream,
        private val closer: Closeable?
    ) : Closeable {
        override fun close() {
            runCatching { body.close() }
            runCatching { closer?.close() }
        }
    }

    private data class ProbeResult(
        val finalUrl: String,
        val totalBytes: Long,
        val supportsRange: Boolean,
        val etag: String,
        val contentType: String,
        val openStream: StreamResponse? = null
    )

    private class ActiveControl {
        val pauseRequested = AtomicBoolean(false)
        val cancelRequested = AtomicBoolean(false)
        /** Set when one attempt fell through from the Rust engine to Kotlin. */
        val rustRouteFailed = AtomicBoolean(false)
        var job: Job? = null
        private val activeStreams = ConcurrentHashMap.newKeySet<Closeable>()
        private val activeResults = ConcurrentHashMap.newKeySet<GeckoResult<*>>()

        fun trackStream(resource: Closeable) {
            activeStreams.add(resource)
            if (pauseRequested.get() || cancelRequested.get()) {
                activeStreams.remove(resource)
                runCatching { resource.close() }
            }
        }

        fun untrackStream(resource: Closeable) {
            activeStreams.remove(resource)
        }

        fun trackResult(result: GeckoResult<*>) {
            activeResults.add(result)
            if (pauseRequested.get() || cancelRequested.get()) {
                activeResults.remove(result)
                runCatching { result.cancel() }
            }
        }

        fun untrackResult(result: GeckoResult<*>) {
            activeResults.remove(result)
        }

        fun cancelResources() {
            val results = activeResults.toList()
            activeResults.clear()
            results.forEach { res -> runCatching { res.cancel() } }

            val streams = activeStreams.toList()
            activeStreams.clear()
            streams.forEach { stream -> runCatching { stream.close() } }
        }
    }

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val recordLock = Any()
    private val workerExceptionHandler = CoroutineExceptionHandler { _, throwable ->
        CrashLogger.logNonFatal(appContext, "MultiConnectionDownloader", throwable)
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + workerExceptionHandler)
    @Volatile
    private var geckoExecutor: GeckoWebExecutor? = null

    /**
     * Provides active profile proxy config and loopback port so fallback HTTP connections
     * never bypass the profile proxy or leak the device's real IP.
     */
    @Volatile
    var localProxyProvider: (() -> Pair<ProxyConfig, Int>)? = null

    private val privateDownloads = LinkedHashMap<Long, DownloadRecord>()
    private val downloadProfiles = ConcurrentHashMap<Long, String>()

    fun reloadForActiveProfile() {
        synchronized(recordLock) {
            emitMergedLocked()
        }
    }

    private fun emitMergedLocked() {
        val persisted = repository.downloads.value
        val priv = if (privateDownloads.isEmpty()) {
            emptyList()
        } else {
            privateDownloads.values.sortedByDescending { it.id }
        }
        _downloads.value = if (priv.isEmpty()) {
            persisted
        } else {
            (priv + persisted).distinctBy { it.id }
        }
    }

    private val baseDir: File by lazy {
        val parent = appContext.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: appContext.filesDir
        File(parent, "dextop_dl").apply { mkdirs() }
    }

    private val completedApkDir: File by lazy {
        File(appContext.filesDir, "updates").apply { mkdirs() }
    }

    private val _downloads = MutableStateFlow(repository.downloads.value)
    val downloads: StateFlow<List<DownloadRecord>> = _downloads.asStateFlow()

    private val activeControls = ConcurrentHashMap<Long, ActiveControl>()

    /** Shared global speed-limit bucket (rate re-read from settings per acquire). */
    private val globalRateBucket = DownloadRangePlanner.RateBucket()
    private val promotionScheduled = AtomicBoolean(false)
    private val promotionRunnable = Runnable {
        promotionScheduled.set(false)
        tryPromoteQueued()
    }
    private val pendingStreams = ConcurrentHashMap<Long, InitialStreamSource>()
    private val completionCallbacks = ConcurrentHashMap<Long, (DownloadRecord) -> Unit>()
    private val lastId = AtomicLong(System.currentTimeMillis())

    init {
        ensureNotificationChannel()
    }

    fun attachRuntime(runtime: GeckoRuntime) {
        geckoExecutor = GeckoWebExecutor(runtime)
    }

    fun enqueue(
        url: String,
        filename: String,
        mimeType: String = "application/octet-stream",
        headers: Map<String, String> = emptyMap(),
        isPrivate: Boolean = false,
        initialStream: InitialStreamSource? = null,
        mirrorUrls: List<String> = emptyList(),
        // onComplete stays last: existing callers pass it as a trailing lambda.
        onComplete: ((DownloadRecord) -> Unit)? = null
    ): DownloadRecord {
        val safeName = sanitizeFilename(filename)
        val id = generateUniqueId()
        val partFile = File(baseDir, "$id.part")

        val record = DownloadRecord(
            id = id,
            filename = safeName,
            url = url,
            mimeType = mimeType,
            totalBytes = initialStream?.totalBytes ?: -1L,
            downloadedBytes = 0L,
            status = DownloadStatus.QUEUED,
            connections = 1,
            supportsRange = initialStream?.supportsRange ?: false,
            speedBytesPerSec = 0L,
            localPartPath = partFile.absolutePath,
            requestHeaders = headers,
            isPrivate = isPrivate,
            mirrorUrls = mirrorUrls.filter { it.isNotBlank() }
        )

        if (initialStream != null) {
            pendingStreams[id] = initialStream
        }
        if (onComplete != null) {
            completionCallbacks[id] = onComplete
        }
        synchronized(recordLock) {
            downloadProfiles[id] = repository.activeProfileId
        }
        persistAndEmit(record)
        if (initialStream != null) {
            // Live Gecko body streams cannot wait in the queue; start now.
            startWorker(id)
        } else {
            tryPromoteQueued()
        }
        return record
    }

    fun pause(id: Long) {
        activeControls[id]?.let { ctrl ->
            ctrl.pauseRequested.set(true)
            RustCore.callOrNull("download.pause", JSONObject().put("id", id))
            ctrl.cancelResources()
            ctrl.job?.cancel()
        }
        pendingStreams.remove(id)?.let { runCatching { it.stream.close() } }
        val current = _downloads.value.firstOrNull { it.id == id } ?: return
        if (current.status == DownloadStatus.RUNNING || current.status == DownloadStatus.QUEUED) {
            persistAndEmit(current.copy(status = DownloadStatus.PAUSED, speedBytesPerSec = 0L))
        }
    }

    fun resume(id: Long, onComplete: ((DownloadRecord) -> Unit)? = null) {
        val existing = synchronized(recordLock) {
            _downloads.value.firstOrNull { it.id == id }
        } ?: return
        if (existing.status == DownloadStatus.RUNNING || existing.status == DownloadStatus.COMPLETED) {
            return
        }
        if (onComplete != null) {
            completionCallbacks[id] = onComplete
        }
        persistAndEmit(
            existing.copy(
                status = DownloadStatus.QUEUED,
                errorMessage = "",
                speedBytesPerSec = 0L,
                waitingForSchedule = false
            )
        )
        tryPromoteQueued()
    }

    fun remove(id: Long) {
        activeControls[id]?.let { ctrl ->
            ctrl.cancelRequested.set(true)
            RustCore.callOrNull("download.cancel", JSONObject().put("id", id))
            ctrl.cancelResources()
            ctrl.job?.cancel()
        }
        activeControls.remove(id)
        pendingStreams.remove(id)?.let { runCatching { it.stream.close() } }
        completionCallbacks.remove(id)
        synchronized(recordLock) {
            val existing = privateDownloads.remove(id) ?: _downloads.value.firstOrNull { it.id == id }
            if (existing != null && existing.localPartPath.isNotBlank()) {
                runCatching { File(existing.localPartPath).delete() }
            }
            runCatching { metaFileFor(id).delete() }
            val profileId = downloadProfiles.remove(id) ?: repository.activeProfileId
            if (existing?.isPrivate != true) {
                repository.removeDownload(id, profileId)
            }
            emitMergedLocked()
        }
    }

    /** Re-evaluate queue admission after enqueue/resume/finish/settings changes. */
    fun onLimitsChanged() {
        runCatching {
            RustCore.callOrNull(
                "download.setGlobalLimit",
                JSONObject().put("bps", repository.downloadSpeedLimitBps)
            )
        }
        tryPromoteQueued()
    }

    /** MDM 1:1: live per-download speed limit (no restart required). */
    fun setJobLimitLive(id: Long, bps: Long) {
        updateRecord(id) { it.copy(perDownloadLimitBps = bps.coerceAtLeast(0L)) }
        runCatching {
            RustCore.callOrNull(
                "download.setJobLimit",
                JSONObject().put("id", id).put("bps", bps.coerceAtLeast(0L))
            )
        }
    }

    /** MDM 1:1: toggle sequential Preview-while-downloading order live. */
    fun setSequentialMode(id: Long, on: Boolean) {
        updateRecord(id) { it.copy(sequentialMode = on) }
        runCatching {
            RustCore.callOrNull(
                "download.setSequential",
                JSONObject().put("id", id).put("on", on)
            )
        }
    }

    /** MDM 1:1: add & byte-verify a mirror URL on an active download. */
    fun addMirror(id: Long, mirrorUrl: String, onDone: (Boolean) -> Unit) {
        val clean = mirrorUrl.trim()
        if (clean.isEmpty()) {
            onDone(false)
            return
        }
        updateRecord(id) { rec ->
            if (rec.mirrorUrls.contains(clean)) rec
            else rec.copy(mirrorUrls = rec.mirrorUrls + clean)
        }
        scope.launch {
            val accepted = RustCore.callOrNull(
                "download.addMirror",
                JSONObject().put("id", id).put("url", clean)
            )?.optBoolean("accepted", false) ?: false
            withContext(Dispatchers.Main) { onDone(accepted) }
        }
    }

    /** MDM 1:1: swap expired download URL after verifying same-file size/validators/overlap. */
    fun refreshDownloadUrl(id: Long, newUrl: String, onDone: (Result<String>) -> Unit) {
        val rec = _downloads.value.firstOrNull { it.id == id } ?: run {
            onDone(Result.failure(IllegalArgumentException("Download not found")))
            return
        }
        val partFile = File(baseDir, "$id.part")
        val metaFile = metaFileFor(id)
        scope.launch {
            val res = RustCore.callOrNull(
                "download.refreshUrl",
                JSONObject()
                    .put("metaPath", metaFile.absolutePath)
                    .put("partPath", partFile.absolutePath)
                    .put("newUrl", newUrl.trim())
            )
            withContext(Dispatchers.Main) {
                if (res != null && res.optBoolean("ok", false)) {
                    updateRecord(id) {
                        it.copy(
                            url = newUrl.trim(),
                            validatorEtag = res.optString("etag", it.validatorEtag),
                            validatorLastModified = res.optString("lastModified", it.validatorLastModified),
                            errorMessage = ""
                        )
                    }
                    onDone(Result.success(res.optString("finalUrl", newUrl.trim())))
                } else {
                    onDone(Result.failure(IOException("New URL did not match the existing partial download")))
                }
            }
        }
    }

    /** MDM 1:1: verify checksum of a completed/partial download via Rust core. */
    fun verifyChecksum(id: Long, expectedHash: String, onDone: (Result<Pair<Boolean, String>>) -> Unit) {
        val rec = _downloads.value.firstOrNull { it.id == id } ?: run {
            onDone(Result.failure(IllegalArgumentException("Download not found")))
            return
        }
        val path = when {
            rec.savedPathOrUri.isNotBlank() && File(rec.savedPathOrUri).exists() -> rec.savedPathOrUri
            rec.localPartPath.isNotBlank() && File(rec.localPartPath).exists() -> rec.localPartPath
            else -> ""
        }
        if (path.isEmpty()) {
            onDone(Result.failure(IOException("Local file not accessible for checksum verification")))
            return
        }
        updateRecord(id) { it.copy(expectedHash = expectedHash.trim()) }
        scope.launch {
            val res = RustCore.callOrNull(
                "download.verify",
                JSONObject().put("path", path).put("expectedHash", expectedHash.trim())
            )
            withContext(Dispatchers.Main) {
                if (res != null) {
                    val ok = res.optBoolean("ok", false)
                    val actual = res.optString("actual", "")
                    updateRecord(id) {
                        it.copy(
                            verifyStatus = if (ok) "ok" else "mismatch",
                            verifyWarning = if (ok) "" else "Mismatch: $actual"
                        )
                    }
                    onDone(Result.success(ok to actual))
                } else {
                    onDone(Result.failure(IOException("Invalid checksum format or file read error")))
                }
            }
        }
    }

    /** MDM 1:1: verify ZIP CRC32 entries and optionally prepare targeted byte-range repair. */
    fun repairZip(id: Long, prepareRepair: Boolean, onDone: (Result<JSONObject>) -> Unit) {
        val rec = _downloads.value.firstOrNull { it.id == id } ?: run {
            onDone(Result.failure(IllegalArgumentException("Download not found")))
            return
        }
        val path = when {
            rec.savedPathOrUri.isNotBlank() && File(rec.savedPathOrUri).exists() -> rec.savedPathOrUri
            rec.localPartPath.isNotBlank() && File(rec.localPartPath).exists() -> rec.localPartPath
            else -> ""
        }
        if (path.isEmpty()) {
            onDone(Result.failure(IOException("Local ZIP file not directly readable")))
            return
        }
        val partFile = File(baseDir, "$id.part")
        val metaFile = metaFileFor(id)
        scope.launch {
            val res = RustCore.callOrNull(
                "download.repairZip",
                JSONObject()
                    .put("path", path)
                    .put("prepareRepair", prepareRepair)
                    .put("partPath", partFile.absolutePath)
                    .put("metaPath", metaFile.absolutePath)
                    .put("url", rec.url)
                    .put("finalUrl", rec.url)
            )
            withContext(Dispatchers.Main) {
                if (res != null) {
                    if (res.optBoolean("prepared", false)) {
                        updateRecord(id) {
                            it.copy(
                                status = DownloadStatus.PAUSED,
                                localPartPath = partFile.absolutePath,
                                errorMessage = "Repair ready — tap Resume to re-fetch damaged bytes"
                            )
                        }
                    }
                    onDone(Result.success(res))
                } else {
                    onDone(Result.failure(IOException("ZIP integrity check failed")))
                }
            }
        }
    }

    /** Enqueue a batch of pasted URLs (MDM Link Grabber lite). */
    fun enqueueBatch(urls: List<String>): Int {
        var added = 0
        for (raw in urls) {
            val u = raw.trim()
            if (!(u.startsWith("http://", true) || u.startsWith("https://", true))) continue
            val smartName = RustCore.callOrNull(
                "download.answerName",
                JSONObject().put("url", u)
            )?.optString("name").orEmpty().ifBlank {
                u.substringBefore('?').substringAfterLast('/').ifBlank { "download.bin" }
            }
            enqueue(url = u, filename = smartName)
            added++
        }
        return added
    }

    private fun nowMinOfDay(): Int {
        val cal = java.util.Calendar.getInstance()
        return cal.get(java.util.Calendar.HOUR_OF_DAY) * 60 + cal.get(java.util.Calendar.MINUTE)
    }

    /**
     * Promote QUEUED downloads (oldest first) while a concurrency slot is
     * free and the scheduler window (if configured) is open. Records that
     * cannot start yet stay QUEUED; outside the window they are flagged
     * [DownloadRecord.waitingForSchedule] and a recheck is armed so they
     * start when the window opens even without further user action.
     */
    private fun tryPromoteQueued() {
        val inWindow = DownloadRangePlanner.inSchedulerWindow(
            nowMinOfDay(),
            repository.downloadScheduleStartMin,
            repository.downloadScheduleEndMin
        )
        val maxConcurrent = repository.maxConcurrentDownloads.let {
            if (it <= 0) Int.MAX_VALUE else it
        }
        val toStart = mutableListOf<Long>()
        var hasWaiting = false
        synchronized(recordLock) {
            val all = _downloads.value
            var running = all.count { it.status == DownloadStatus.RUNNING }
            val queued = all.filter { it.status == DownloadStatus.QUEUED }.sortedBy { it.timestamp }
            for (rec in queued) {
                if (!inWindow) {
                    hasWaiting = true
                    if (!rec.waitingForSchedule) {
                        persistAndEmit(rec.copy(waitingForSchedule = true))
                    }
                    continue
                }
                if (rec.waitingForSchedule) {
                    persistAndEmit(rec.copy(waitingForSchedule = false))
                }
                if (running >= maxConcurrent) {
                    hasWaiting = true
                    continue
                }
                if (activeControls.containsKey(rec.id)) continue
                toStart.add(rec.id)
                running++
            }
        }
        toStart.forEach { startWorker(it) }
        if (hasWaiting && !inWindow) {
            schedulePromotionRecheck()
        }
    }

    private fun schedulePromotionRecheck() {
        if (promotionScheduled.compareAndSet(false, true)) {
            mainHandler.postDelayed(promotionRunnable, 30_000L)
        }
    }

    private suspend fun throttleBytes(bytes: Int, perDownload: DownloadRangePlanner.RateBucket?) {
        if (bytes <= 0) return
        val globalRate = repository.downloadSpeedLimitBps
        val perRate = repository.downloadPerDownloadLimitBps
        if (globalRate <= 0L && (perRate <= 0L || perDownload == null)) return
        val now = System.currentTimeMillis()
        var waitMs = 0L
        if (globalRate > 0L) {
            waitMs += synchronized(globalRateBucket) {
                globalRateBucket.acquire(now, bytes.toLong(), globalRate)
            }
        }
        if (perRate > 0L && perDownload != null) {
            waitMs += synchronized(perDownload) {
                perDownload.acquire(now, bytes.toLong(), perRate)
            }
        }
        if (waitMs > 0L) delay(waitMs)
    }

    private fun startWorker(id: Long) {
        // Promotion races with pause/remove: never (re)start a settled record.
        val current = _downloads.value.firstOrNull { it.id == id }
        if (current == null || current.status == DownloadStatus.PAUSED ||
            current.status == DownloadStatus.COMPLETED || current.status == DownloadStatus.FAILED ||
            current.status == DownloadStatus.CANCELED
        ) {
            return
        }
        val previousCtrl = activeControls[id]
        previousCtrl?.cancelRequested?.set(true)
        previousCtrl?.cancelResources()
        previousCtrl?.let { RustCore.callOrNull("download.cancel", JSONObject().put("id", id)) }
        val previousJob = previousCtrl?.job

        val ctrl = ActiveControl()
        activeControls[id] = ctrl

        ctrl.job = scope.launch {
            if (previousJob != null && previousJob.isActive) {
                runCatching { previousJob.cancelAndJoin() }
            }
            try {
                executeDownloadWithAutoRetry(id, ctrl)
            } catch (ce: CancellationException) {
                if (ctrl.cancelRequested.get()) {
                    return@launch
                }
                if (ctrl.pauseRequested.get()) {
                    runCatching {
                        updateRecord(id) { it.copy(status = DownloadStatus.PAUSED, speedBytesPerSec = 0L) }
                    }
                }
            } catch (err: Throwable) {
                CrashLogger.logNonFatal(appContext, "MultiConnectionDownloader", err)
                if (!ctrl.cancelRequested.get() && !ctrl.pauseRequested.get()) {
                    val msg = err.message?.takeIf { it.isNotBlank() } ?: "Download failed"
                    runCatching {
                        updateRecord(id) {
                            it.copy(
                                status = DownloadStatus.FAILED,
                                speedBytesPerSec = 0L,
                                errorMessage = msg
                            )
                        }
                    }
                    // Release any Activity-capturing completion callback on terminal failure.
                    completionCallbacks.remove(id)
                    postNotification(
                        id = id.toInt(),
                        title = "Download failed",
                        text = msg
                    )
                }
            } finally {
                ctrl.cancelResources()
                activeControls.remove(id, ctrl)
                // A slot may have freed up (or the scheduler window opened).
                tryPromoteQueued()
            }
        }
    }

    private suspend fun executeDownloadWithAutoRetry(id: Long, ctrl: ActiveControl) {
        val maxAutoRetries = 2
        var attempt = 0
        while (true) {
            try {
                executeDownload(id, ctrl)
                return
            } catch (ce: CancellationException) {
                throw ce
            } catch (err: Throwable) {
                if (ctrl.cancelRequested.get() || ctrl.pauseRequested.get()) throw err
                val current = _downloads.value.firstOrNull { it.id == id }
                val isHttp = current?.url?.let {
                    it.startsWith("http://", ignoreCase = true) ||
                        it.startsWith("https://", ignoreCase = true)
                } == true
                if (attempt >= maxAutoRetries || !DownloadRangePlanner.isRetryableException(err, isHttp)) {
                    throw err
                }
                delay(DownloadRangePlanner.retryDelayMs(attempt))
                attempt++
            }
        }
    }

    /**
     * Connections-per-download snapshot from settings, sanity-capped
     * so concurrent downloads cannot exhaust file descriptors (total
     * sockets bounded to ~96, matching the proxy listener cap).
     */
    private fun effectiveConnectionsPerDownload(): Int {
        val setting = repository.downloadConnectionsPerDownload.coerceIn(1, 32)
        val concurrent = repository.maxConcurrentDownloads
        if (concurrent <= 0) return setting
        val capByQueue = (96 / concurrent).coerceAtLeast(1)
        return minOf(setting, capByQueue)
    }

    private suspend fun executeDownload(id: Long, ctrl: ActiveControl) {
        val pending = pendingStreams.remove(id)
        val initial = _downloads.value.firstOrNull { it.id == id }
        if (initial == null) {
            pending?.let { runCatching { it.stream.close() } }
            return
        }
        val candidatePart = if (initial.localPartPath.isNotBlank()) {
            File(initial.localPartPath)
        } else {
            File(baseDir, "$id.part")
        }
        val partFile = if (candidatePart.parentFile?.let { it.exists() || it.mkdirs() } == true) {
            candidatePart
        } else {
            File(baseDir, "$id.part").apply { parentFile?.mkdirs() }
        }

        val metaFile = metaFileFor(id)
        val effectiveConnections = effectiveConnectionsPerDownload()

        // Routing (v1.15.3): public http(s) downloads with no session
        // dependency run in the Rust engine even when Gecko is attached
        // — it owns probe/Range/redirects/proxy + chunk-meta in native
        // worker threads. Anything that needs Gecko's session (a live
        // pending stream, private tab, or explicit Cookie/Authorization
        // headers) stays on the Gecko/Kotlin transport below. A Rust
        // failure discards the engine-local partial files and falls
        // through to the Kotlin transport for the same attempt.
        val needsGeckoSession = initial.isPrivate ||
            initial.requestHeaders.keys.any {
                it.equals("cookie", ignoreCase = true) ||
                    it.equals("authorization", ignoreCase = true)
            }
        if (pending == null && !needsGeckoSession && !ctrl.rustRouteFailed.get()) {
            val rustIsHttp = initial.url.startsWith("http://", ignoreCase = true) ||
                initial.url.startsWith("https://", ignoreCase = true)
            if (!rustIsHttp) {
                throw IOException("Temporary page download cannot be resumed; start the download from the page again")
            }
            try {
                runRustDownload(id, ctrl, initial, partFile, metaFile)
                return
            } catch (ce: CancellationException) {
                throw ce
            } catch (err: Throwable) {
                if (ctrl.cancelRequested.get() || ctrl.pauseRequested.get()) throw err
                ctrl.rustRouteFailed.set(true)
                CrashLogger.logNonFatal(appContext, "MultiConnectionDownloader", err)
                // Preserve part/meta files on transient errors so the Kotlin fallback can resume cleanly.
            }
        }

        val probe: ProbeResult
        var chunks: MutableList<DownloadChunk>

        if (pending != null) {
            if (pending.statusCode >= 400) {
                runCatching { pending.stream.close() }
                throw IOException("HTTP ${pending.statusCode}")
            }
            // A live Gecko stream normally pins the download to one
            // connection. When the original response advertised Range
            // support, probe first through the Gecko executor (session
            // cookies apply) while the stream stays open and unread;
            // only an identity-confirmed multi-connection probe lets us
            // discard the stream. Any failure/mismatch drains the live
            // stream exactly as before.
            val probed = if (pending.supportsRange && pending.totalBytes > 0L) {
                try {
                    probeUrl(
                        rawUrl = initial.url,
                        headers = initial.requestHeaders,
                        isPrivate = initial.isPrivate,
                        expectedFilename = initial.filename,
                        expectedMimeType = initial.mimeType,
                        ctrl = ctrl
                    )
                } catch (ce: CancellationException) {
                    throw ce
                } catch (err: Throwable) {
                    null
                }
            } else {
                null
            }
            val identityOk = probed != null && DownloadRangePlanner.mirrorsAreSameFile(
                pending.totalBytes, pending.etag, probed.totalBytes, probed.etag
            )
            if (probed != null && DownloadRangePlanner.shouldUseProbedMultiConnection(
                    probeSupportsRange = probed.supportsRange,
                    probeTotalBytes = probed.totalBytes,
                    probeHasStream = probed.openStream != null,
                    streamTotalBytes = pending.totalBytes,
                    identityMatches = identityOk
                )
            ) {
                runCatching { pending.stream.close() }
                WebDebugLogger.log(
                    "download",
                    "live stream discarded for multi-connection id=$id total=${probed.totalBytes}",
                    force = true
                )
                probe = probed
                chunks = buildChunksFromProbe(probe, partFile, metaFile, effectiveConnections)
            } else {
                probed?.openStream?.let { runCatching { it.close() } }
                WebDebugLogger.log(
                    "download",
                    "live stream kept single-connection id=$id supportsRange=${pending.supportsRange}",
                    force = true
                )
                val streamResp = StreamResponse(
                    finalUrl = initial.url,
                    statusCode = if (pending.statusCode == 0) HttpURLConnection.HTTP_OK else pending.statusCode,
                    contentLength = pending.totalBytes,
                    contentType = pending.contentType,
                    etag = pending.etag,
                    acceptRanges = if (pending.supportsRange) "bytes" else "",
                    contentRange = "",
                    body = pending.stream,
                    closer = null
                )
                probe = ProbeResult(
                    finalUrl = initial.url,
                    totalBytes = pending.totalBytes,
                    supportsRange = pending.supportsRange,
                    etag = pending.etag,
                    contentType = pending.contentType,
                    openStream = streamResp
                )
                if (partFile.exists()) {
                    partFile.delete()
                }
                val singleEnd = if (pending.totalBytes > 0L) pending.totalBytes - 1L else -1L
                chunks = mutableListOf(
                    DownloadChunk(index = 0, startByte = 0L, endByte = singleEnd, currentByte = 0L)
                )
                if (pending.supportsRange && pending.totalBytes > 0L) {
                    RandomAccessFile(partFile, "rw").use { raf ->
                        raf.setLength(pending.totalBytes)
                    }
                    saveChunkMeta(metaFile, probe.finalUrl, probe.etag, chunks)
                }
            }
        } else {
            val isHttpResume = initial.url.startsWith("http://", ignoreCase = true) ||
                initial.url.startsWith("https://", ignoreCase = true)
            if (!isHttpResume) {
                throw IOException("Temporary page download cannot be resumed; start the download from the page again")
            }
            probe = probeUrl(
                rawUrl = initial.url,
                headers = initial.requestHeaders,
                isPrivate = initial.isPrivate,
                expectedFilename = initial.filename,
                expectedMimeType = initial.mimeType,
                ctrl = ctrl
            )
            chunks = buildChunksFromProbe(probe, partFile, metaFile, effectiveConnections)
        }

        // Verified mirror sources for chunked downloads (primary first):
        // a mirror joins only when its probed identity (total + ETag when
        // both sides present one) matches the primary probe and it can
        // serve Range requests.
        val verifiedSources: List<String> = if (
            probe.openStream == null && probe.supportsRange && initial.mirrorUrls.isNotEmpty()
        ) {
            val sources = mutableListOf(probe.finalUrl)
            for (mirror in initial.mirrorUrls) {
                val mp = try {
                    probeUrl(
                        rawUrl = mirror,
                        headers = initial.requestHeaders,
                        isPrivate = initial.isPrivate,
                        expectedFilename = initial.filename,
                        expectedMimeType = initial.mimeType,
                        ctrl = ctrl
                    )
                } catch (ce: CancellationException) {
                    throw ce
                } catch (err: Throwable) {
                    null
                } ?: continue
                val ok = mp.supportsRange && DownloadRangePlanner.mirrorsAreSameFile(
                    probe.totalBytes, probe.etag, mp.totalBytes, mp.etag
                )
                if (ok) sources.add(mp.finalUrl)
                mp.openStream?.let { runCatching { it.close() } }
            }
            sources
        } else {
            listOf(probe.finalUrl)
        }

        val activeMime = initial.mimeType.takeIf {
            it.isNotBlank() && it != "application/octet-stream"
        } ?: probe.contentType

        updateRecord(id) {
            it.copy(
                totalBytes = probe.totalBytes,
                downloadedBytes = DownloadRangePlanner.sumDownloadedBytes(chunks),
                status = DownloadStatus.RUNNING,
                connections = if (probe.openStream != null) 1 else minOf(
                    effectiveConnections,
                    chunks.count { !it.isComplete }
                ).coerceAtLeast(1),
                supportsRange = probe.supportsRange,
                mimeType = activeMime,
                localPartPath = partFile.absolutePath,
                errorMessage = "",
                waitingForSchedule = false
            )
        }

        val sessionBytesCounter = AtomicLong(0L)
        val perDownloadBucket = DownloadRangePlanner.RateBucket()
        val speedLock = Any()
        var lastSampleTimeMs = System.currentTimeMillis()
        var lastSampleBytesVal = 0L
        val lastEmitTime = AtomicLong(0L)
        val lastMetaSaveMs = AtomicLong(0L)

        fun publishProgress(force: Boolean = false) {
            val now = System.currentTimeMillis()
            val prev = lastEmitTime.get()
            if (!force && (now - prev < UI_UPDATE_INTERVAL_MS || !lastEmitTime.compareAndSet(prev, now))) {
                return
            }
            if (force) {
                lastEmitTime.set(now)
            }

            val totalDone = synchronized(chunks) {
                DownloadRangePlanner.sumDownloadedBytes(chunks)
            }
            val speed = synchronized(speedLock) {
                val totalSessionBytes = sessionBytesCounter.get()
                val elapsedMs = (now - lastSampleTimeMs).coerceAtLeast(1L)
                if (elapsedMs >= 500L) {
                    val deltaBytes = (totalSessionBytes - lastSampleBytesVal).coerceAtLeast(0L)
                    lastSampleTimeMs = now
                    lastSampleBytesVal = totalSessionBytes
                    (deltaBytes * 1000L) / elapsedMs
                } else {
                    _downloads.value.firstOrNull { it.id == id }?.speedBytesPerSec ?: 0L
                }
            }

            if (probe.supportsRange && probe.totalBytes > 0L) {
                val prevMetaSave = lastMetaSaveMs.get()
                if (force || now - prevMetaSave >= META_SAVE_INTERVAL_MS) {
                    if (force || lastMetaSaveMs.compareAndSet(prevMetaSave, now)) {
                        // Snapshot counters under the lock, serialize/write outside it so
                        // chunk workers are not stalled behind meta-file IO.
                        val snapshot = synchronized(chunks) { chunks.map { it.copy() } }
                        saveChunkMeta(metaFile, probe.finalUrl, probe.etag, snapshot)
                    }
                }
            }
            updateRecord(id) { rec ->
                val resolvedTotal = if (probe.totalBytes > 0L) probe.totalBytes else rec.totalBytes
                rec.copy(
                    totalBytes = resolvedTotal,
                    downloadedBytes = totalDone,
                    speedBytesPerSec = speed,
                    status = DownloadStatus.RUNNING
                )
            }
        }

        try {
            val openStream = probe.openStream
            if (openStream != null) {
                val singleChunk = chunks.first()
                streamResponseToPartFile(
                    stream = openStream,
                    partFile = partFile,
                    chunk = singleChunk,
                    ctrl = ctrl,
                    rateBucket = perDownloadBucket,
                    onBytesWritten = { written ->
                        sessionBytesCounter.addAndGet(written.toLong())
                        publishProgress(false)
                    }
                )
            } else {
                // Block-pull scheduling: workers claim the next
                // incomplete block instead of owning a fixed segment,
                // so connections never idle behind a lagging range.
                coroutineScope {
                    val claimed = mutableSetOf<Int>()
                    val workerCount = minOf(
                        effectiveConnections,
                        chunks.count { !it.isComplete }
                    ).coerceAtLeast(1)
                    val jobs = (0 until workerCount).map {
                        async(Dispatchers.IO) {
                            while (isActive) {
                                val chunk = synchronized(chunks) {
                                    chunks.firstOrNull { !it.isComplete && it.index !in claimed }
                                        ?.also { claimed.add(it.index) }
                                } ?: break
                                try {
                                    val sourceUrl = verifiedSources[chunk.index % verifiedSources.size]
                                    try {
                                        downloadChunk(
                                            url = sourceUrl,
                                            headers = initial.requestHeaders,
                                            isPrivate = initial.isPrivate,
                                            expectedFilename = initial.filename,
                                            expectedMimeType = activeMime,
                                            partFile = partFile,
                                            chunk = chunk,
                                            supportsRange = probe.supportsRange,
                                            ctrl = ctrl,
                                            rateBucket = perDownloadBucket,
                                            onBytesWritten = { written ->
                                                sessionBytesCounter.addAndGet(written.toLong())
                                                publishProgress(false)
                                            }
                                        )
                                    } catch (ce: CancellationException) {
                                        throw ce
                                    } catch (err: Throwable) {
                                        // A failed mirror segment retries once on the primary.
                                        if (sourceUrl == probe.finalUrl || ctrl.pauseRequested.get() ||
                                            ctrl.cancelRequested.get()
                                        ) {
                                            throw err
                                        }
                                        downloadChunk(
                                            url = probe.finalUrl,
                                            headers = initial.requestHeaders,
                                            isPrivate = initial.isPrivate,
                                            expectedFilename = initial.filename,
                                            expectedMimeType = activeMime,
                                            partFile = partFile,
                                            chunk = chunk,
                                            supportsRange = probe.supportsRange,
                                            ctrl = ctrl,
                                            rateBucket = perDownloadBucket,
                                            onBytesWritten = { written ->
                                                sessionBytesCounter.addAndGet(written.toLong())
                                                publishProgress(false)
                                            }
                                        )
                                    }
                                } finally {
                                    synchronized(chunks) { claimed.remove(chunk.index) }
                                }
                            }
                        }
                    }
                    jobs.awaitAll()
                }
            }
        } finally {
            runCatching { probe.openStream?.close() }
            if (probe.supportsRange && probe.totalBytes > 0L) {
                val snapshot = synchronized(chunks) { chunks.map { it.copy() } }
                // Final save (pause/cancel/finish): fsync-backed atomic write so the
                // recorded offsets never point past data lost from the page cache.
                saveChunkMeta(metaFile, probe.finalUrl, probe.etag, snapshot, syncData = true)
            }
        }

        if (ctrl.cancelRequested.get()) return
        if (ctrl.pauseRequested.get()) {
            val doneNow = DownloadRangePlanner.sumDownloadedBytes(chunks)
            updateRecord(id) {
                it.copy(
                    downloadedBytes = doneNow,
                    status = DownloadStatus.PAUSED,
                    speedBytesPerSec = 0L
                )
            }
            return
        }

        val totalDownloaded = DownloadRangePlanner.sumDownloadedBytes(chunks)
        if (probe.totalBytes > 0L && totalDownloaded < probe.totalBytes) {
            throw IOException("Incomplete download ($totalDownloaded / ${probe.totalBytes} bytes)")
        }

        val finalSize = partFile.length()
        val exportedLocation = exportCompletedFile(partFile, initial.filename, activeMime)
        metaFile.delete()
        partFile.delete()

        val finished = updateRecord(id) { rec ->
            rec.copy(
                totalBytes = if (rec.totalBytes > 0L) rec.totalBytes else finalSize,
                downloadedBytes = finalSize,
                status = DownloadStatus.COMPLETED,
                speedBytesPerSec = 0L,
                savedPathOrUri = exportedLocation
            )
        }
        if (finished != null) {
            postNotification(
                id = id.toInt(),
                title = finished.filename,
                text = "Download complete (${DownloadRangePlanner.formatBytes(finalSize)})"
            )
            completionCallbacks.remove(id)?.invoke(finished)
        }
    }

    /**
     * Direct-transport execution via the Rust download engine: probe,
     * Range chunks, redirects, loopback-proxy routing and chunk-meta
     * persistence all run in Rust worker threads; this polls status and
     * keeps the existing record/notification/export behavior.
     */
    private suspend fun runRustDownload(
        id: Long,
        ctrl: ActiveControl,
        initial: DownloadRecord,
        partFile: File,
        metaFile: File
    ) {
        val proxyPair = localProxyProvider?.invoke()
        val activeProxy = proxyPair?.first
        val localPort = proxyPair?.second ?: 0
        var proxyHost = ""
        var proxyPort = 0
        var proxyType = ""
        if (activeProxy?.isEnabled == true) {
            if (localPort !in 1..65535) {
                throw IOException("Active profile proxy bridge unavailable (fail-closed)")
            }
            proxyHost = "127.0.0.1"
            proxyPort = localPort
            proxyType = if (activeProxy.type.isSocks) "socks" else "http"
        }
        val headersJson = JSONArray()
        initial.requestHeaders.forEach { (k, v) ->
            headersJson.put(JSONArray().apply { put(k); put(v) })
        }
        RustCore.callOrNull(
            "download.start",
            JSONObject()
                .put("id", id)
                .put("url", initial.url)
                .put("partPath", partFile.absolutePath)
                .put("metaPath", metaFile.absolutePath)
                .put("headers", headersJson)
                .put("expectedFilename", initial.filename)
                .put("expectedMimeType", initial.mimeType)
                .put("proxyHost", proxyHost)
                .put("proxyPort", proxyPort)
                .put("proxyType", proxyType)
                .put(
                    "defaultUserAgent",
                    "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:${com.dextop.rust.BuildConfig.FIREFOX_VERSION}) Gecko/20100101 Firefox/${com.dextop.rust.BuildConfig.FIREFOX_VERSION}"
                )
                .put("speedLimitBps", repository.downloadSpeedLimitBps)
                .put(
                    "perDownloadBps",
                    if (initial.perDownloadLimitBps > 0L) initial.perDownloadLimitBps
                    else repository.downloadPerDownloadLimitBps
                )
                .put("maxConnections", effectiveConnectionsPerDownload())
                .put("mirrorUrls", JSONArray(initial.mirrorUrls))
                .put("expectedHash", initial.expectedHash)
                .put("sequential", initial.sequentialMode)
        ) ?: throw IOException("Rust download engine unavailable")
        try {
            while (true) {
                val st = RustCore.callOrNull("download.status", JSONObject().put("id", id))
                    ?: throw IOException("Rust download status unavailable")
                when (st.optString("state")) {
                    "DONE" -> {
                        updateRecord(id) { rec ->
                            rec.copy(
                                verifyStatus = st.optString("verifyStatus", rec.verifyStatus),
                                verifyWarning = st.optString("verifyWarning", rec.verifyWarning),
                                contentEncoding = st.optString("contentEncoding", rec.contentEncoding),
                                validatorEtag = st.optString("etag", rec.validatorEtag),
                                validatorLastModified = st.optString("lastModified", rec.validatorLastModified),
                                segmentsJson = st.optJSONArray("segments")?.toString() ?: rec.segmentsJson,
                                mirrorsJson = st.optJSONArray("mirrors")?.toString() ?: rec.mirrorsJson
                            )
                        }
                        break
                    }
                    "FAILED" -> {
                        updateRecord(id) { rec ->
                            rec.copy(
                                verifyStatus = st.optString("verifyStatus", rec.verifyStatus),
                                verifyWarning = st.optString("verifyWarning", rec.verifyWarning),
                                mirrorsJson = st.optJSONArray("mirrors")?.toString() ?: rec.mirrorsJson
                            )
                        }
                        val msg = st.optString("error").ifBlank { "Download failed" }
                        throw when (st.optString("errorKind")) {
                            "timeout" -> SocketTimeoutException(msg)
                            "connect" -> ConnectException(msg)
                            "unknownHost" -> UnknownHostException(msg)
                            "eof" -> EOFException(msg)
                            "protocol" -> ProtocolException(msg)
                            "tls" -> SSLHandshakeException(msg)
                            else -> IOException(msg)
                        }
                    }
                    "PAUSED" -> {
                        updateRecord(id) {
                            it.copy(
                                downloadedBytes = st.optLong("downloadedBytes"),
                                status = DownloadStatus.PAUSED,
                                speedBytesPerSec = 0L,
                                segmentsJson = st.optJSONArray("segments")?.toString() ?: it.segmentsJson,
                                mirrorsJson = st.optJSONArray("mirrors")?.toString() ?: it.mirrorsJson
                            )
                        }
                        return
                    }
                    else -> {
                        updateRecord(id) { rec ->
                            val probedType = st.optString("contentType")
                            rec.copy(
                                totalBytes = st.optLong("totalBytes").takeIf { it > 0 } ?: rec.totalBytes,
                                downloadedBytes = st.optLong("downloadedBytes"),
                                speedBytesPerSec = st.optLong("speedBytesPerSec"),
                                status = DownloadStatus.RUNNING,
                                connections = st.optInt("connections", rec.connections),
                                supportsRange = st.optBoolean("supportsRange", rec.supportsRange),
                                mimeType = when {
                                    rec.mimeType.isNotBlank() && rec.mimeType != "application/octet-stream" -> rec.mimeType
                                    probedType.isNotBlank() -> probedType
                                    else -> rec.mimeType
                                },
                                contentEncoding = st.optString("contentEncoding", rec.contentEncoding),
                                validatorEtag = st.optString("etag", rec.validatorEtag),
                                validatorLastModified = st.optString("lastModified", rec.validatorLastModified),
                                expectedHash = st.optString("expectedHash").ifBlank { rec.expectedHash },
                                verifyStatus = st.optString("verifyStatus", rec.verifyStatus),
                                verifyWarning = st.optString("verifyWarning", rec.verifyWarning),
                                sequentialMode = st.optBoolean("sequential", rec.sequentialMode),
                                segmentsJson = st.optJSONArray("segments")?.toString() ?: rec.segmentsJson,
                                mirrorsJson = st.optJSONArray("mirrors")?.toString() ?: rec.mirrorsJson,
                                localPartPath = partFile.absolutePath,
                                errorMessage = ""
                            )
                        }
                        delay(UI_UPDATE_INTERVAL_MS)
                    }
                }
            }
        } catch (ce: CancellationException) {
            runCatching { RustCore.callOrNull("download.pause", JSONObject().put("id", id)) }
            throw ce
        } finally {
            // Reclaim terminal Rust job entry immediately once we've read its final state.
            runCatching { RustCore.callOrNull("download.remove", JSONObject().put("id", id)) }
        }
        if (ctrl.cancelRequested.get()) return
        if (ctrl.pauseRequested.get()) {
            updateRecord(id) {
                it.copy(
                    status = DownloadStatus.PAUSED,
                    speedBytesPerSec = 0L
                )
            }
            return
        }
        val finalSize = partFile.length()
        val finishedRecord = _downloads.value.firstOrNull { it.id == id }
        val activeMime = finishedRecord?.mimeType?.takeIf { it.isNotBlank() }
            ?: "application/octet-stream"
        val exportedLocation = exportCompletedFile(partFile, initial.filename, activeMime)
        metaFile.delete()
        partFile.delete()
        val finished = updateRecord(id) { rec ->
            rec.copy(
                totalBytes = if (rec.totalBytes > 0L) rec.totalBytes else finalSize,
                downloadedBytes = finalSize,
                status = DownloadStatus.COMPLETED,
                speedBytesPerSec = 0L,
                savedPathOrUri = exportedLocation
            )
        }
        if (finished != null) {
            postNotification(
                id = id.toInt(),
                title = finished.filename,
                text = "Download complete (${DownloadRangePlanner.formatBytes(finalSize)})"
            )
            completionCallbacks.remove(id)?.invoke(finished)
        }
    }

    private suspend fun streamResponseToPartFile(
        stream: StreamResponse,
        partFile: File,
        chunk: DownloadChunk,
        ctrl: ActiveControl,
        rateBucket: DownloadRangePlanner.RateBucket?,
        onBytesWritten: (Int) -> Unit
    ) = coroutineScope {
        ctrl.trackStream(stream)
        try {
            stream.use { resp ->
                RandomAccessFile(partFile, "rw").use { raf ->
                    raf.seek(chunk.currentByte.coerceAtLeast(0L))
                    val buffer = ByteArray(BUFFER_SIZE)
                    while (isActive && !ctrl.pauseRequested.get() && !ctrl.cancelRequested.get()) {
                        val read = resp.body.read(buffer)
                        if (read == -1) break
                        if (read > 0) {
                            throttleBytes(read, rateBucket)
                            raf.write(buffer, 0, read)
                            chunk.currentByte += read
                            onBytesWritten(read)
                        }
                    }
                }
            }
        } finally {
            ctrl.untrackStream(stream)
        }
    }

    private suspend fun downloadChunk(
        url: String,
        headers: Map<String, String>,
        isPrivate: Boolean,
        expectedFilename: String,
        expectedMimeType: String,
        partFile: File,
        chunk: DownloadChunk,
        supportsRange: Boolean,
        ctrl: ActiveControl,
        rateBucket: DownloadRangePlanner.RateBucket?,
        onBytesWritten: (Int) -> Unit
    ) = coroutineScope {
        val rangeHeader = if (supportsRange && chunk.endByte >= chunk.currentByte) {
            "bytes=${chunk.currentByte}-${chunk.endByte}"
        } else {
            null
        }
        val stream = openDownloadStream(
            rawUrl = url,
            headers = headers,
            rangeHeader = rangeHeader,
            isPrivate = isPrivate,
            ctrl = ctrl
        )
        ctrl.trackStream(stream)
        try {
            stream.use { resp ->
                val code = resp.statusCode
                if (supportsRange && code != HttpURLConnection.HTTP_PARTIAL && code != HttpURLConnection.HTTP_OK) {
                    throw IOException("HTTP $code")
                }
                if (!supportsRange && code !in 200..299) {
                    throw IOException("HTTP $code")
                }
                if (DownloadRangePlanner.isUnexpectedHtmlResponse(expectedFilename, expectedMimeType, resp.contentType)) {
                    throw IOException("Server returned HTML instead of downloadable file")
                }
                if (supportsRange && code == HttpURLConnection.HTTP_OK && chunk.currentByte > 0L) {
                    // Server ignored Range header mid-resume — never write byte 0 at a non-zero offset!
                    throw IOException("Server ignored Range header during resume")
                }

                RandomAccessFile(partFile, "rw").use { raf ->
                    raf.seek(chunk.currentByte.coerceAtLeast(0L))
                    val buffer = ByteArray(BUFFER_SIZE)
                    while (isActive && !ctrl.pauseRequested.get() && !ctrl.cancelRequested.get()) {
                        val remaining = if (chunk.endByte >= 0L) chunk.endByte - chunk.currentByte + 1L else Long.MAX_VALUE
                        if (remaining <= 0L) break
                        val toRead = minOf(buffer.size.toLong(), remaining).toInt()
                        val read = resp.body.read(buffer, 0, toRead)
                        if (read == -1) break
                        if (read > 0) {
                            throttleBytes(read, rateBucket)
                            raf.write(buffer, 0, read)
                            chunk.currentByte += read
                            onBytesWritten(read)
                        }
                    }
                }
            }
        } finally {
            ctrl.untrackStream(stream)
        }
    }

    private suspend fun probeUrl(
        rawUrl: String,
        headers: Map<String, String>,
        isPrivate: Boolean,
        expectedFilename: String,
        expectedMimeType: String,
        ctrl: ActiveControl
    ): ProbeResult {
        var resp = openDownloadStream(
            rawUrl = rawUrl,
            headers = headers,
            rangeHeader = "bytes=0-0",
            isPrivate = isPrivate,
            ctrl = ctrl
        )
        ctrl.trackStream(resp)
        if (resp.statusCode == 416) {
            ctrl.untrackStream(resp)
            resp.close()
            resp = openDownloadStream(
                rawUrl = rawUrl,
                headers = headers,
                rangeHeader = null,
                isPrivate = isPrivate,
                ctrl = ctrl
            )
            ctrl.trackStream(resp)
        }
        var keepStreamOpen = false
        try {
            val code = resp.statusCode
            if (code !in 200..299) {
                throw IOException("HTTP $code")
            }
            if (DownloadRangePlanner.isUnexpectedHtmlResponse(expectedFilename, expectedMimeType, resp.contentType)) {
                throw IOException("Server returned HTML instead of downloadable file")
            }

            if (code == HttpURLConnection.HTTP_PARTIAL) {
                val totalFromRange = DownloadRangePlanner.parseContentRangeTotal(resp.contentRange)
                if (totalFromRange > 0L) {
                    return ProbeResult(
                        finalUrl = resp.finalUrl,
                        totalBytes = totalFromRange,
                        supportsRange = true,
                        etag = resp.etag,
                        contentType = resp.contentType,
                        openStream = null
                    )
                }
                // Partial response with unknown total length ("bytes 0-0/*"): fall back to full GET stream.
                val fullResp = openDownloadStream(
                    rawUrl = resp.finalUrl,
                    headers = headers,
                    rangeHeader = null,
                    isPrivate = isPrivate,
                    ctrl = ctrl
                )
                ctrl.trackStream(fullResp)
                return ProbeResult(
                    finalUrl = fullResp.finalUrl,
                    totalBytes = fullResp.contentLength,
                    supportsRange = false,
                    etag = fullResp.etag,
                    contentType = fullResp.contentType,
                    openStream = fullResp
                )
            }

            // Server returned 200 OK (ignored Range: bytes=0-0): keep this live body instead of wasting a second request.
            keepStreamOpen = true
            return ProbeResult(
                finalUrl = resp.finalUrl,
                totalBytes = resp.contentLength,
                supportsRange = false,
                etag = resp.etag,
                contentType = resp.contentType,
                openStream = resp
            )
        } finally {
            ctrl.untrackStream(resp)
            if (!keepStreamOpen) {
                resp.close()
            }
        }
    }

    private suspend fun openDownloadStream(
        rawUrl: String,
        headers: Map<String, String>,
        rangeHeader: String?,
        isPrivate: Boolean,
        ctrl: ActiveControl
    ): StreamResponse {
        val executor = geckoExecutor
        if (executor != null) {
            try {
                return fetchWithGecko(executor, rawUrl, headers, rangeHeader, isPrivate, ctrl)
            } catch (ce: CancellationException) {
                throw ce
            } catch (geckoErr: Throwable) {
                if (ctrl.pauseRequested.get() || ctrl.cancelRequested.get()) {
                    throw CancellationException("Download stopped")
                }
                if (isPrivate) {
                    throw geckoErr
                }
                // Fallback to direct HTTP client for non-private public hosts if GeckoWebExecutor fails on Range/resume.
                if (!rawUrl.startsWith("http://", ignoreCase = true) &&
                    !rawUrl.startsWith("https://", ignoreCase = true)
                ) {
                    throw geckoErr
                }
            }
        }
        val conn = openConnectionWithRedirects(rawUrl, headers, rangeHeader)
        val contentType = conn.contentType?.substringBefore(';')?.trim()
            ?.ifBlank { "application/octet-stream" } ?: "application/octet-stream"
        return StreamResponse(
            finalUrl = conn.url.toString(),
            statusCode = conn.responseCode,
            contentLength = conn.contentLengthLong,
            contentType = contentType,
            etag = conn.getHeaderField("ETag").orEmpty(),
            acceptRanges = conn.getHeaderField("Accept-Ranges").orEmpty(),
            contentRange = conn.getHeaderField("Content-Range").orEmpty(),
            body = conn.inputStream,
            closer = Closeable { conn.disconnect() }
        )
    }

    private suspend fun fetchWithGecko(
        executor: GeckoWebExecutor,
        rawUrl: String,
        headers: Map<String, String>,
        rangeHeader: String?,
        isPrivate: Boolean,
        ctrl: ActiveControl
    ): StreamResponse {
        val reqBuilder = WebRequest.Builder(rawUrl)
            .cacheMode(WebRequest.CACHE_MODE_NO_STORE)
        headers.entries.firstOrNull { it.key.equals("Referer", ignoreCase = true) }?.value
            ?.takeIf { it.startsWith("http://", ignoreCase = true) || it.startsWith("https://", ignoreCase = true) }
            ?.let { reqBuilder.referrer(it) }
        headers.forEach { (k, v) ->
            if (!k.equals("Range", ignoreCase = true) &&
                !k.equals("Referer", ignoreCase = true) &&
                !k.equals("User-Agent", ignoreCase = true)
            ) {
                reqBuilder.header(k, v)
            }
        }
        if (rangeHeader != null) {
            reqBuilder.header("Range", rangeHeader)
        }
        val flags = if (isPrivate) {
            GeckoWebExecutor.FETCH_FLAGS_PRIVATE
        } else {
            GeckoWebExecutor.FETCH_FLAGS_NONE
        }

        val deferred = CompletableDeferred<WebResponse>()
        val completedResp = AtomicReference<WebResponse?>(null)
        val rawResultRef = AtomicReference<GeckoResult<WebResponse>?>(null)

        withContext(Dispatchers.Main.immediate) {
            val rawResult = executor.fetch(reqBuilder.build(), flags)
            rawResultRef.set(rawResult)
            ctrl.trackResult(rawResult)
            rawResult.withHandler(mainHandler).accept(
                { resp ->
                    ctrl.untrackResult(rawResult)
                    if (resp != null) {
                        completedResp.set(resp)
                        if (!deferred.complete(resp)) {
                            runCatching { resp.body?.close() }
                        }
                    } else {
                        deferred.completeExceptionally(IOException("Empty response from GeckoWebExecutor"))
                    }
                },
                { err ->
                    ctrl.untrackResult(rawResult)
                    deferred.completeExceptionally(err ?: IOException("GeckoWebExecutor fetch failed"))
                }
            )
        }

        val webResponse = try {
            deferred.await()
        } catch (ce: CancellationException) {
            rawResultRef.get()?.let { raw ->
                ctrl.untrackResult(raw)
                runCatching { raw.cancel() }
            }
            runCatching { completedResp.get()?.body?.close() }
            throw ce
        }

        webResponse.setReadTimeoutMillis(60_000L)
        val body = webResponse.body ?: throw IOException("Response body missing (HTTP ${webResponse.statusCode})")
        val contentType = headerIgnoreCase(webResponse.headers, "content-type")
            ?.substringBefore(';')
            ?.trim()
            ?.ifBlank { "application/octet-stream" }
            ?: "application/octet-stream"
        val contentLength = headerIgnoreCase(webResponse.headers, "content-length")
            ?.trim()
            ?.toLongOrNull()
            ?: -1L
        return StreamResponse(
            finalUrl = webResponse.uri,
            statusCode = webResponse.statusCode,
            contentLength = contentLength,
            contentType = contentType,
            etag = headerIgnoreCase(webResponse.headers, "etag").orEmpty(),
            acceptRanges = headerIgnoreCase(webResponse.headers, "accept-ranges").orEmpty(),
            contentRange = headerIgnoreCase(webResponse.headers, "content-range").orEmpty(),
            body = body,
            closer = null
        )
    }

    private fun headerIgnoreCase(headers: Map<String, String>, target: String): String? =
        headers.entries.firstOrNull { it.key.equals(target, ignoreCase = true) }?.value

    private fun openConnectionWithRedirects(
        rawUrl: String,
        headers: Map<String, String>,
        rangeHeader: String?
    ): HttpURLConnection {
        var currentUrl = rawUrl
        var activeHeaders = headers
        var redirects = 0
        while (redirects < MAX_REDIRECTS) {
            val parsed = URL(currentUrl)
            val proxyPair = localProxyProvider?.invoke()
            val activeProxy = proxyPair?.first
            val localPort = proxyPair?.second ?: 0
            val rawConn = if (activeProxy?.isEnabled == true) {
                if (localPort !in 1..65535) {
                    throw IOException("Active profile proxy bridge unavailable (fail-closed)")
                }
                val jType = if (activeProxy.type.isSocks) Proxy.Type.SOCKS else Proxy.Type.HTTP
                parsed.openConnection(Proxy(jType, InetSocketAddress("127.0.0.1", localPort)))
            } else {
                parsed.openConnection()
            }
            val conn = (rawConn as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                requestMethod = "GET"
                setRequestProperty("Accept-Encoding", "identity")
                activeHeaders.forEach { (k, v) ->
                    if (!k.equals("Range", ignoreCase = true)) {
                        setRequestProperty(k, v)
                    }
                }
                if (!activeHeaders.keys.any { it.equals("User-Agent", ignoreCase = true) }) {
                    setRequestProperty(
                        "User-Agent",
                        "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:${com.dextop.rust.BuildConfig.FIREFOX_VERSION}) Gecko/20100101 Firefox/${com.dextop.rust.BuildConfig.FIREFOX_VERSION}"
                    )
                }
                if (rangeHeader != null) {
                    setRequestProperty("Range", rangeHeader)
                }
            }
            val code = conn.responseCode
            if (code in 300..399) {
                val location = conn.getHeaderField("Location")
                conn.disconnect()
                val nextUrlResult = runCatching { if (location.isNullOrBlank()) null else URL(parsed, location) }
                val nextUrl = nextUrlResult.getOrNull()
                if (RustCore.available) {
                    val args = JSONObject().apply {
                        put("code", code)
                        put("hasLocation", !location.isNullOrBlank())
                        put("redirectsDone", redirects)
                        put("maxRedirects", MAX_REDIRECTS)
                        put("curHttps", parsed.protocol.equals("https", ignoreCase = true))
                        put("nextHttp", nextUrl?.protocol?.equals("http", ignoreCase = true) ?: false)
                    }
                    val result = RustCore.callOrNull("download.redirectDecision", args)
                    if (result != null) {
                        when (result.optString("action")) {
                            "error" -> throw IOException(result.optString("message"))
                            "redirect" -> {
                                val resolved = nextUrlResult.getOrThrow()?.toString()
                                    ?: throw IOException("Redirect without Location ($code)")
                                activeHeaders = sanitizeHeadersForRedirect(activeHeaders, currentUrl, resolved)
                                currentUrl = resolved
                                redirects++
                                continue
                            }
                        }
                    }
                }
                // Fallback redirect handling when Rust core is unavailable.
                if (location.isNullOrBlank()) {
                    throw IOException("Redirect without Location ($code)")
                }
                val resolvedUrl = nextUrlResult.getOrThrow()
                    ?: throw IOException("Invalid redirect Location ($code)")
                if (parsed.protocol.equals("https", ignoreCase = true) &&
                    resolvedUrl.protocol.equals("http", ignoreCase = true)
                ) {
                    throw IOException("Blocked insecure redirect downgrade ($code)")
                }
                val resolved = resolvedUrl.toString()
                activeHeaders = sanitizeHeadersForRedirect(activeHeaders, currentUrl, resolved)
                currentUrl = resolved
                redirects++
                continue
            }
            return conn
        }
        throw IOException("Too many redirects ($MAX_REDIRECTS)")
    }

    private fun exportCompletedFile(partFile: File, filename: String, mimeType: String): String {
        val isApk = filename.endsWith(".apk", ignoreCase = true) ||
            mimeType == "application/vnd.android.package-archive"
        if (isApk) {
            val targetApk = File(completedApkDir, "${System.currentTimeMillis()}-$filename")
            partFile.copyTo(targetApk, overwrite = true)
            // Also mirror to MediaStore Downloads best-effort on Android 10+
            runCatching { writeToMediaStoreDownloads(partFile, filename, mimeType) }
            return targetApk.absolutePath
        }

        // Category subfolder (Download/Dextop/<Category>); null keeps the
        // legacy flat destination exactly as before categories existed.
        val categoryRelPath: String? = if (repository.downloadCategoriesEnabled) {
            val c = DownloadRangePlanner.downloadCategory(filename, mimeType)
            if (c != "Other") "Dextop/$c" else "Dextop"
        } else {
            null
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val uri = writeToMediaStoreDownloads(partFile, filename, mimeType, categoryRelPath)
            if (uri != null) return uri.toString()
            val fallbackBase = appContext.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
                ?: throw java.io.IOException("MediaStore Downloads unavailable")
            val fallbackDir = if (categoryRelPath != null) {
                File(fallbackBase, categoryRelPath)
            } else {
                fallbackBase
            }
            fallbackDir.mkdirs()
            val dest = uniqueFile(fallbackDir, filename)
            FileInputStream(partFile).use { input ->
                FileOutputStream(dest).use { output ->
                    input.copyTo(output)
                }
            }
            return dest.absolutePath
        }

        @Suppress("DEPRECATION")
        val publicBase = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        val publicDownloads = if (categoryRelPath != null) {
            File(publicBase, categoryRelPath)
        } else {
            publicBase
        }
        publicDownloads.mkdirs()
        val dest = uniqueFile(publicDownloads, filename)
        FileInputStream(partFile).use { input ->
            FileOutputStream(dest).use { output ->
                input.copyTo(output)
            }
        }
        return dest.absolutePath
    }

    private fun writeToMediaStoreDownloads(
        source: File,
        filename: String,
        mimeType: String,
        relativePath: String? = null
    ): Uri? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        val resolver = appContext.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, filename)
            put(MediaStore.Downloads.MIME_TYPE, mimeType)
            put(MediaStore.Downloads.IS_PENDING, 1)
            if (relativePath != null) {
                put(MediaStore.Downloads.RELATIVE_PATH, "Download/$relativePath")
            }
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return null
        return try {
            val outStream = resolver.openOutputStream(uri)
                ?: throw IOException("openOutputStream returned null for $uri")
            outStream.use { out ->
                FileInputStream(source).use { input -> input.copyTo(out) }
            }
            values.clear()
            values.put(MediaStore.Downloads.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            uri
        } catch (err: Throwable) {
            runCatching { resolver.delete(uri, null, null) }
            null
        }
    }

    private fun saveChunkMeta(
        metaFile: File,
        finalUrl: String,
        etag: String,
        chunks: List<DownloadChunk>,
        syncData: Boolean = false
    ) {
        val obj = JSONObject().apply {
            put("finalUrl", finalUrl)
            put("etag", etag)
            put("chunks", JSONArray().apply {
                chunks.forEach { c ->
                    put(JSONObject().apply {
                        put("index", c.index)
                        put("start", c.startByte)
                        put("end", c.endByte)
                        put("current", c.currentByte)
                    })
                }
            })
        }
        val text = obj.toString()
        runCatching {
            // Atomic temp-file + rename: a crash mid-write can no longer corrupt the meta JSON.
            val tmpFile = File(metaFile.parentFile, metaFile.name + ".tmp")
            if (syncData) {
                FileOutputStream(tmpFile).use { out ->
                    out.write(text.toByteArray(Charsets.UTF_8))
                    out.channel.force(false)
                }
            } else {
                tmpFile.writeText(text)
            }
            if (!tmpFile.renameTo(metaFile)) {
                metaFile.writeText(text)
                tmpFile.delete()
            }
        }
    }

    /**
     * Chunk/block construction from a probe outcome, shared by the
     * probed paths. Resumes a valid saved chunk set when present;
     * otherwise plans fresh chunks. Either way the result is expanded
     * into pull-able work blocks for dynamic scheduling; the fresh
     * case also preallocates the part file and persists meta.
     */
    private fun buildChunksFromProbe(
        probe: ProbeResult,
        partFile: File,
        metaFile: File,
        maxConnections: Int
    ): MutableList<DownloadChunk> {
        val existingChunks = loadChunkMeta(metaFile, probe.finalUrl, probe.etag)
        val isResumingValidChunks = probe.openStream == null &&
            probe.supportsRange &&
            partFile.exists() &&
            probe.totalBytes > 0L &&
            partFile.length() == probe.totalBytes &&
            DownloadRangePlanner.isValidResumeChunkSet(existingChunks, probe.totalBytes)

        if (isResumingValidChunks) {
            return DownloadRangePlanner.expandWorkBlocks(
                existingChunks, probe.totalBytes, maxConnections
            ).toMutableList()
        }
        if (partFile.exists() && (!probe.supportsRange || probe.openStream != null || probe.totalBytes <= 0L)) {
            partFile.delete()
        }
        val base = if (probe.openStream != null) {
            val end = if (probe.totalBytes > 0L) probe.totalBytes - 1L else -1L
            listOf(DownloadChunk(index = 0, startByte = 0L, endByte = end, currentByte = 0L))
        } else {
            DownloadRangePlanner.computeChunks(
                totalBytes = probe.totalBytes,
                supportsRange = probe.supportsRange,
                maxConnections = maxConnections
            )
        }
        val expanded = DownloadRangePlanner.expandWorkBlocks(base, probe.totalBytes, maxConnections)
        if (probe.openStream == null && probe.totalBytes > 0L) {
            RandomAccessFile(partFile, "rw").use { raf ->
                raf.setLength(probe.totalBytes)
            }
            saveChunkMeta(metaFile, probe.finalUrl, probe.etag, expanded)
        }
        return expanded.toMutableList()
    }

    private fun loadChunkMeta(
        metaFile: File,
        expectedFinalUrl: String,
        expectedEtag: String
    ): List<DownloadChunk> {
        if (!metaFile.exists()) return emptyList()
        return runCatching {
            val obj = JSONObject(metaFile.readText())
            val savedEtag = obj.optString("etag")
            if (expectedEtag.isNotBlank() && savedEtag.isNotBlank() && savedEtag != expectedEtag) {
                return emptyList()
            }
            if (obj.optString("finalUrl").isBlank() ||
                (expectedFinalUrl.isNotBlank() && obj.optString("finalUrl") != expectedFinalUrl && savedEtag.isBlank())
            ) {
                return emptyList()
            }
            val arr = obj.getJSONArray("chunks")
            buildList(arr.length()) {
                for (i in 0 until arr.length()) {
                    val c = arr.getJSONObject(i)
                    add(
                        DownloadChunk(
                            index = c.getInt("index"),
                            startByte = c.getLong("start"),
                            endByte = c.getLong("end"),
                            currentByte = c.getLong("current")
                        )
                    )
                }
            }
        }.getOrDefault(emptyList())
    }

    private fun persistAndEmit(record: DownloadRecord) {
        synchronized(recordLock) {
            val profileId = downloadProfiles.getOrPut(record.id) { repository.activeProfileId }
            if (record.isPrivate) {
                privateDownloads[record.id] = record
            } else {
                repository.recordDownload(record, profileId)
            }
            emitMergedLocked()
        }
    }

    private fun updateRecord(id: Long, transform: (DownloadRecord) -> DownloadRecord): DownloadRecord? {
        synchronized(recordLock) {
            val current = privateDownloads[id] ?: _downloads.value.firstOrNull { it.id == id } ?: return null
            val updated = transform(current)
            val profileId = downloadProfiles.getOrPut(id) { repository.activeProfileId }
            if (updated.isPrivate) {
                privateDownloads[id] = updated
            } else {
                repository.updateDownload(updated, profileId)
            }
            emitMergedLocked()
            return updated
        }
    }

    private fun metaFileFor(id: Long): File = File(baseDir, "$id.meta.json")

    private fun generateUniqueId(): Long {
        while (true) {
            val prev = lastId.get()
            val candidate = maxOf(prev + 1L, System.currentTimeMillis())
            if (lastId.compareAndSet(prev, candidate)) return candidate
        }
    }

    private fun sanitizeFilename(raw: String): String {
        if (RustCore.available) {
            val args = JSONObject().put("raw", raw)
            val result = RustCore.callOrNull("download.sanitizeFilename", args)
            if (result != null) return result.optString("result")
        }
        return raw.substringAfterLast('/').substringAfterLast('\\').trim().ifBlank { "download.bin" }
    }

    private fun uniqueFile(dir: File, filename: String): File {
        var candidate = File(dir, filename)
        if (!candidate.exists()) return candidate
        val dot = filename.lastIndexOf('.')
        val stem = if (dot > 0) filename.substring(0, dot) else filename
        val ext = if (dot > 0) filename.substring(dot) else ""
        var idx = 1
        while (candidate.exists()) {
            candidate = File(dir, "$stem ($idx)$ext")
            idx++
        }
        return candidate
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            val existing = nm.getNotificationChannel(CHANNEL_ID)
            if (existing == null) {
                nm.createNotificationChannel(
                    NotificationChannel(
                        CHANNEL_ID,
                        "Dextop Downloads",
                        NotificationManager.IMPORTANCE_LOW
                    )
                )
            }
        }
    }

    private fun postNotification(id: Int, title: String, text: String) {
        runCatching {
            val nm = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            val notification = NotificationCompat.Builder(appContext, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_downloads)
                .setContentTitle(title)
                .setContentText(text)
                .setAutoCancel(true)
                .build()
            nm.notify(id, notification)
        }
    }
}
