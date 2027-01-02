package com.dextop.rust.ui

import android.app.Activity
import android.os.Environment
import android.widget.Toast
import com.dextop.rust.DextopApp
import com.dextop.rust.RustCore
import com.dextop.rust.data.DownloadRangePlanner
import com.dextop.rust.media.AndroidMediaMuxer
import com.dextop.rust.media.MediaSnifferStore
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Unified YouTube & All-Site Media Downloader sheet:
 * - On YouTube URLs: runs pure-Rust InnerTube extraction (`media.ytExtract`),
 *   offering progressive MP4, HD Adaptive MP4 + Audio (auto-muxed via Android
 *   MediaMuxer with zero ffmpeg bloat), Audio-only M4A/WebM, and HLS.
 * - On any site: shows all live-sniffed video/audio/HLS/DASH streams captured
 *   by `background.js` `onHeadersReceived` and expands `.m3u8`/`.mpd` variants.
 */
object MediaDownloadDialog {

    private data class Choice(
        val label: String,
        val action: () -> Unit
    )

    fun show(
        activity: Activity,
        app: DextopApp,
        scope: CoroutineScope,
        pageUrl: String,
        pageTitle: String,
        isPrivate: Boolean
    ) {
        if (!pageUrl.startsWith("http://", true) && !pageUrl.startsWith("https://", true)) {
            Toast.makeText(activity, "Open a video or media page first", Toast.LENGTH_SHORT).show()
            return
        }
        val isYouTube = pageUrl.contains("youtube.com", true) ||
            pageUrl.contains("youtu.be", true) ||
            pageUrl.contains("youtube-nocookie.com", true)

        Toast.makeText(
            activity,
            if (isYouTube) "Extracting YouTube streams…" else "Scanning detected media…",
            Toast.LENGTH_SHORT
        ).show()

        scope.launch {
            val ytJson = if (isYouTube && RustCore.available) {
                withContext(Dispatchers.IO) {
                    RustCore.callOrNull(
                        "media.ytExtract",
                        JSONObject().put("url", pageUrl)
                    )
                }
            } else null

            val sniffed = MediaSnifferStore.listForPage(pageUrl)
            if (activity.isFinishing || activity.isDestroyed) return@launch

            val choices = mutableListOf<Choice>()
            val safeBase = sanitizeBase(
                ytJson?.optString("title").orEmpty().ifBlank { pageTitle }.ifBlank { "media" }
            )

            // 1. YouTube InnerTube formats
            if (ytJson != null) {
                val bestAudio = ytJson.optJSONObject("best_audio_m4a")
                val fmts = ytJson.optJSONArray("formats") ?: JSONArray()
                for (i in 0 until fmts.length()) {
                    val f = fmts.optJSONObject(i) ?: continue
                    val url = f.optString("url")
                    if (url.isBlank()) continue
                    val hasV = f.optBoolean("has_video", false)
                    val hasA = f.optBoolean("has_audio", false)
                    val container = f.optString("container", "mp4")
                    val qLabel = f.optString("quality_label", "stream")
                    val fps = f.optInt("fps", 0)
                    val size = f.optLong("content_length", -1L)
                    val sizeStr = if (size > 0L) " • ${DownloadRangePlanner.formatBytes(size)}" else ""
                    val fpsStr = if (fps > 30) " ${fps}fps" else ""
                    when {
                        hasV && hasA -> {
                            val name = "${safeBase}_${qLabel}.$container"
                            choices += Choice("YT Progressive • $qLabel$fpsStr ($container)$sizeStr") {
                                app.downloader.enqueue(url = url, filename = name, isPrivate = isPrivate)
                                Toast.makeText(activity, "Queued $name", Toast.LENGTH_SHORT).show()
                            }
                        }
                        hasV && !hasA && container == "mp4" && bestAudio != null && bestAudio.optString("container") == "m4a" -> {
                            val audioUrl = bestAudio.optString("url")
                            val outName = "${safeBase}_${qLabel}.mp4"
                            choices += Choice("YT HD Muxed • $qLabel$fpsStr (MP4+AAC)$sizeStr") {
                                startMuxedDownload(activity, app, scope, url, audioUrl, outName, isPrivate)
                            }
                        }
                        !hasV && hasA -> {
                            val name = "${safeBase}_audio.$container"
                            choices += Choice("YT Audio • $qLabel ($container)$sizeStr") {
                                app.downloader.enqueue(url = url, filename = name, isPrivate = isPrivate)
                                Toast.makeText(activity, "Queued $name", Toast.LENGTH_SHORT).show()
                            }
                        }
                    }
                }
                val hlsUrl = ytJson.optString("hls_manifest_url")
                if (hlsUrl.isNotBlank()) {
                    choices += Choice("YT Live/HLS Stream (.m3u8)") {
                        downloadHlsDialog(activity, scope, hlsUrl, safeBase, emptyMap())
                    }
                }
            }

            // 2. Live-sniffed streams from GeckoView onHeadersReceived (all sites!)
            for (item in sniffed) {
                val headers = buildMap {
                    if (item.referer.isNotBlank()) put("Referer", item.referer)
                    if (item.userAgent.isNotBlank()) put("User-Agent", item.userAgent)
                }
                when (item.kind) {
                    "hls" -> choices += Choice(item.label) {
                        downloadHlsDialog(activity, scope, item.url, safeBase, headers)
                    }
                    "dash" -> choices += Choice(item.label) {
                        downloadDashDialog(activity, scope, item.url, safeBase, headers)
                    }
                    else -> choices += Choice(item.label) {
                        val ext = guessExt(item.url, item.mimeType)
                        val name = "${safeBase}.$ext"
                        app.downloader.enqueue(
                            url = item.url,
                            filename = name,
                            mimeType = item.mimeType.ifBlank { "application/octet-stream" },
                            headers = headers,
                            isPrivate = isPrivate
                        )
                        Toast.makeText(activity, "Queued $name", Toast.LENGTH_SHORT).show()
                    }
                }
            }

            if (choices.isEmpty()) {
                val note = ytJson?.optString("error").orEmpty()
                val msg = if (note.isNotBlank()) {
                    "No downloadable streams found yet.\n($note)\n\nTip: Play the video for 1–2 seconds so the browser sniffer can capture live streams."
                } else {
                    "No media streams detected on this page yet. Start playing the video/audio first, then open Download Media again."
                }
                MaterialAlertDialogBuilder(activity)
                    .setTitle("Download Media / Video")
                    .setMessage(msg)
                    .setPositiveButton("OK", null)
                    .show()
                return@launch
            }

            val title = if (isYouTube && !ytJson?.optString("title").isNullOrBlank()) {
                "Download: ${ytJson?.optString("title")?.take(48)}"
            } else {
                "Download Media (${choices.size} found)"
            }
            MaterialAlertDialogBuilder(activity)
                .setTitle(title)
                .setItems(choices.map { it.label }.toTypedArray()) { _, idx ->
                    choices[idx].action()
                }
                .setNegativeButton("Close", null)
                .show()
        }
    }

    private fun startMuxedDownload(
        activity: Activity,
        app: DextopApp,
        scope: CoroutineScope,
        videoUrl: String,
        audioUrl: String,
        outputName: String,
        isPrivate: Boolean
    ) {
        Toast.makeText(activity, "Downloading video + audio to mux…", Toast.LENGTH_SHORT).show()
        val videoPath = java.util.concurrent.atomic.AtomicReference<String?>(null)
        val audioPath = java.util.concurrent.atomic.AtomicReference<String?>(null)
        val muxStarted = java.util.concurrent.atomic.AtomicBoolean(false)
        fun maybeMux() {
            val vp = videoPath.get() ?: return
            val ap = audioPath.get() ?: return
            if (!muxStarted.compareAndSet(false, true)) return
            scope.launch(Dispatchers.IO) {
                val dlDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                val outFile = File(File(dlDir, "Dextop"), outputName)
                val res = AndroidMediaMuxer.muxToMp4(File(vp), File(ap), outFile)
                withContext(Dispatchers.Main) {
                    res.fold(
                        onSuccess = { f ->
                            Toast.makeText(activity, "Saved muxed MP4: ${f.name}", Toast.LENGTH_LONG).show()
                        },
                        onFailure = { err ->
                            Toast.makeText(activity, "Mux failed: ${err.message}", Toast.LENGTH_LONG).show()
                        }
                    )
                }
            }
        }
        app.downloader.enqueue(url = videoUrl, filename = "${outputName}.video.mp4", isPrivate = isPrivate) { rec ->
            if (rec.savedPathOrUri.isNotBlank() && File(rec.savedPathOrUri).exists()) {
                videoPath.set(rec.savedPathOrUri)
                maybeMux()
            }
        }
        app.downloader.enqueue(url = audioUrl, filename = "${outputName}.audio.m4a", isPrivate = isPrivate) { rec ->
            if (rec.savedPathOrUri.isNotBlank() && File(rec.savedPathOrUri).exists()) {
                audioPath.set(rec.savedPathOrUri)
                maybeMux()
            }
        }
    }

    private fun downloadHlsDialog(
        activity: Activity,
        scope: CoroutineScope,
        url: String,
        safeBase: String,
        headers: Map<String, String>
    ) {
        scope.launch {
            val parsed = withContext(Dispatchers.IO) {
                RustCore.callOrNull(
                    "media.hlsParse",
                    JSONObject().put("url", url).put("headers", headersToJson(headers))
                )
            }
            if (activity.isFinishing || activity.isDestroyed) return@launch
            if (parsed == null) {
                Toast.makeText(activity, "Could not parse HLS playlist", Toast.LENGTH_SHORT).show()
                return@launch
            }
            if (parsed.optBoolean("drm_protected", false)) {
                Toast.makeText(activity, "DRM-protected stream cannot be downloaded", Toast.LENGTH_LONG).show()
                return@launch
            }
            val variants = parsed.optJSONArray("variants")
            val dlDir = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                "Dextop"
            )
            if (variants != null && variants.length() > 0) {
                val labels = Array(variants.length()) { variants.getJSONObject(it).optString("label") }
                MaterialAlertDialogBuilder(activity)
                    .setTitle("Select HLS Quality")
                    .setItems(labels) { _, idx ->
                        val vUrl = variants.getJSONObject(idx).optString("url")
                        runHlsSave(activity, scope, vUrl, File(dlDir, "${safeBase}_hls.ts"), headers)
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
            } else {
                val ext = parsed.optString("extension", "ts")
                runHlsSave(activity, scope, url, File(dlDir, "${safeBase}.$ext"), headers)
            }
        }
    }

    private fun runHlsSave(
        activity: Activity,
        scope: CoroutineScope,
        url: String,
        outFile: File,
        headers: Map<String, String>
    ) {
        Toast.makeText(activity, "Downloading HLS stream…", Toast.LENGTH_SHORT).show()
        scope.launch(Dispatchers.IO) {
            val res = RustCore.callOrNull(
                "media.hlsDownload",
                JSONObject()
                    .put("url", url)
                    .put("outputPath", outFile.absolutePath)
                    .put("headers", headersToJson(headers))
            )
            withContext(Dispatchers.Main) {
                if (res != null && res.optBoolean("ok", false)) {
                    Toast.makeText(activity, "Saved ${outFile.name} (${res.optInt("segments")} segs)", Toast.LENGTH_LONG).show()
                } else {
                    Toast.makeText(activity, res?.optString("error") ?: "HLS download failed", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun downloadDashDialog(
        activity: Activity,
        scope: CoroutineScope,
        url: String,
        safeBase: String,
        headers: Map<String, String>
    ) {
        scope.launch {
            val parsed = withContext(Dispatchers.IO) {
                RustCore.callOrNull(
                    "media.dashParse",
                    JSONObject().put("url", url).put("headers", headersToJson(headers))
                )
            }
            if (activity.isFinishing || activity.isDestroyed) return@launch
            if (parsed == null) {
                Toast.makeText(activity, "Could not parse DASH manifest", Toast.LENGTH_SHORT).show()
                return@launch
            }
            if (parsed.optBoolean("drm_protected", false)) {
                Toast.makeText(activity, "DRM-protected stream cannot be downloaded", Toast.LENGTH_LONG).show()
                return@launch
            }
            val tracks = parsed.optJSONArray("tracks") ?: JSONArray()
            if (tracks.length() == 0) {
                Toast.makeText(activity, "No playable tracks found in DASH manifest", Toast.LENGTH_SHORT).show()
                return@launch
            }
            val dlDir = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                "Dextop"
            )
            val labels = Array(tracks.length()) { tracks.getJSONObject(it).optString("label") }
            MaterialAlertDialogBuilder(activity)
                .setTitle("Select DASH Track")
                .setItems(labels) { _, idx ->
                    val tr = tracks.getJSONObject(idx)
                    val ext = if (tr.optInt("height", 0) > 0) "mp4" else "m4a"
                    val outFile = File(dlDir, "${safeBase}_${tr.optString("id", "t")}.$ext")
                    Toast.makeText(activity, "Downloading DASH track…", Toast.LENGTH_SHORT).show()
                    scope.launch(Dispatchers.IO) {
                        val res = RustCore.callOrNull(
                            "media.dashDownload",
                            JSONObject()
                                .put("track", tr)
                                .put("outputPath", outFile.absolutePath)
                                .put("headers", headersToJson(headers))
                        )
                        withContext(Dispatchers.Main) {
                            if (res != null && res.optBoolean("ok", false)) {
                                Toast.makeText(activity, "Saved ${outFile.name}", Toast.LENGTH_LONG).show()
                            } else {
                                Toast.makeText(activity, res?.optString("error") ?: "DASH download failed", Toast.LENGTH_LONG).show()
                            }
                        }
                    }
                }
                .setNegativeButton("Cancel", null)
                .show()
        }
    }

    private fun headersToJson(headers: Map<String, String>): JSONArray = JSONArray().apply {
        headers.forEach { (k, v) -> put(JSONArray().apply { put(k); put(v) }) }
    }

    private fun guessExt(url: String, mime: String): String {
        val tail = url.substringBefore('?').substringAfterLast('.').lowercase()
        if (tail in setOf("mp4", "webm", "m4a", "mp3", "ogg", "wav", "flac", "mkv", "mov")) return tail
        return when {
            mime.contains("mp4") -> if (mime.startsWith("audio/")) "m4a" else "mp4"
            mime.contains("webm") -> "webm"
            mime.contains("mpeg") -> "mp3"
            mime.contains("ogg") -> "ogg"
            mime.contains("flac") -> "flac"
            else -> "mp4"
        }
    }

    private fun sanitizeBase(raw: String): String =
        raw.replace(Regex("[\\\\/:*?\"<>|\\r\\n]+"), "_").trim().take(60).ifBlank { "media" }
}
