package com.dextop.rust.data

import com.dextop.rust.RustCore
import org.json.JSONArray
import org.json.JSONObject
import java.io.EOFException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.ProtocolException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLHandshakeException

/**
 * Pure chunk planner & formatting utilities for multi-connection HTTP Range downloads.
 *
 * Implementation lives in Rust (`dextop-core::download_planner`); exception
 * type classification stays here because it inspects live JVM throwables,
 * while the message policy (HTML guard / HTTP status / incomplete) is Rust's.
 */
object DownloadRangePlanner {

    const val DEFAULT_MAX_CONNECTIONS = 4
    const val MIN_CHUNK_SIZE_BYTES = 262_144L // 256 KiB

    fun computeChunks(
        totalBytes: Long,
        supportsRange: Boolean,
        maxConnections: Int = DEFAULT_MAX_CONNECTIONS,
        minChunkBytes: Long = MIN_CHUNK_SIZE_BYTES
    ): List<DownloadChunk> {
        if (!RustCore.available) {
            return listOf(
                DownloadChunk(
                    index = 0,
                    startByte = 0L,
                    endByte = if (totalBytes > 0L) totalBytes - 1L else -1L,
                    currentByte = 0L
                )
            )
        }
        val arr = RustCore.callArray(
            "download.computeChunks",
            JSONObject()
                .put("totalBytes", totalBytes)
                .put("supportsRange", supportsRange)
                .put("maxConnections", maxConnections)
                .put("minChunkBytes", minChunkBytes),
            "chunks"
        )
        return List(arr.length()) { i ->
            val obj = arr.getJSONObject(i)
            DownloadChunk(
                index = obj.optInt("index"),
                startByte = obj.optLong("startByte"),
                endByte = obj.optLong("endByte"),
                currentByte = obj.optLong("currentByte")
            )
        }
    }

    private fun chunksToJson(chunks: List<DownloadChunk>): JSONArray =
        JSONArray().apply {
            chunks.forEach { c ->
                put(
                    JSONObject()
                        .put("index", c.index)
                        .put("startByte", c.startByte)
                        .put("endByte", c.endByte)
                        .put("currentByte", c.currentByte)
                )
            }
        }

    fun isValidResumeChunkSet(chunks: List<DownloadChunk>, totalBytes: Long): Boolean {
        if (!RustCore.available) return false
        return RustCore.callBool(
            "download.isValidResumeChunkSet",
            JSONObject().put("chunks", chunksToJson(chunks)).put("totalBytes", totalBytes)
        )
    }

    fun sumDownloadedBytes(chunks: List<DownloadChunk>): Long =
        chunks.sumOf { it.bytesCompleted }

    fun formatBytes(bytes: Long): String {
        if (bytes < 0L) return "Unknown"
        if (bytes < 1024L) return "$bytes B"
        val kb = bytes.toDouble() / 1024.0
        if (kb < 1024.0) return String.format(java.util.Locale.US, "%.1f KB", kb)
        val mb = kb / 1024.0
        if (mb < 1024.0) return String.format(java.util.Locale.US, "%.1f MB", mb)
        return String.format(java.util.Locale.US, "%.2f GB", mb / 1024.0)
    }

    fun formatSpeed(bytesPerSec: Long): String =
        if (bytesPerSec <= 0L) "" else "${formatBytes(bytesPerSec)}/s"

    fun formatEta(remainingBytes: Long, speedBytesPerSec: Long): String {
        if (remainingBytes <= 0L || speedBytesPerSec <= 0L) return ""
        val sec = remainingBytes / speedBytesPerSec
        val m = sec / 60L
        val s = sec % 60L
        return if (m > 0L) "${m}m ${s}s" else "${s}s"
    }

    fun parseContentRangeTotal(contentRangeHeader: String?): Long {
        if (!RustCore.available) return -1L
        return RustCore.callLong(
            "download.parseContentRangeTotal",
            JSONObject().put("header", contentRangeHeader ?: JSONObject.NULL)
        )
    }

    fun isUnexpectedHtmlResponse(
        expectedFilename: String,
        expectedMimeType: String?,
        responseContentType: String?
    ): Boolean {
        if (!RustCore.available) return false
        return RustCore.callBool(
            "download.isUnexpectedHtmlResponse",
            JSONObject()
                .put("filename", expectedFilename)
                .put("mimeType", expectedMimeType ?: JSONObject.NULL)
                .put("contentType", responseContentType ?: JSONObject.NULL)
        )
    }

    fun isTransientHttpStatus(code: Int): Boolean {
        if (!RustCore.available) return false
        return RustCore.callBool(
            "download.isTransientHttpStatus",
            JSONObject().put("code", code)
        )
    }

    fun retryDelayMs(attempt: Int): Long {
        if (!RustCore.available) return 6_000L
        return RustCore.callLong(
            "download.retryDelayMs",
            JSONObject().put("attempt", attempt)
        )
    }

    /** Token-bucket rate limiter (stateful; synchronize on the instance). */
    class RateBucket {
        private var tokens: Long = 0L
        private var lastMs: Long = 0L

        fun acquire(nowMs: Long, bytes: Long, rateBps: Long): Long {
            if (rateBps <= 0L || bytes <= 0L) return 0L
            if (lastMs == 0L) {
                tokens = maxOf(rateBps, bytes)
                lastMs = nowMs
            }
            val elapsed = (nowMs - lastMs).coerceAtLeast(0L)
            lastMs = nowMs
            // Refill beyond ~1 minute is capped by bucket capacity anyway.
            val refill = minOf(elapsed, 60_000L) * rateBps / 1000L
            val capacity = maxOf(rateBps, bytes)
            tokens = minOf(tokens + refill, capacity)
            tokens -= bytes
            return if (tokens >= 0L) 0L else ((-tokens) * 1000L + rateBps - 1L) / rateBps
        }
    }

    fun inSchedulerWindow(nowMin: Int, startMin: Int, endMin: Int): Boolean {
        if (RustCore.available) {
            return RustCore.callBool(
                "download.inSchedulerWindow",
                JSONObject()
                    .put("nowMin", nowMin)
                    .put("startMin", startMin)
                    .put("endMin", endMin)
            )
        }
        if (startMin < 0 || endMin < 0) return true
        val now = ((nowMin % 1440) + 1440) % 1440
        val start = ((startMin % 1440) + 1440) % 1440
        val end = ((endMin % 1440) + 1440) % 1440
        if (start == end) return true
        return if (start < end) now >= start && now < end else now >= start || now < end
    }

    fun downloadCategory(filename: String, mimeType: String): String {
        if (RustCore.available) {
            return RustCore.callString(
                "download.category",
                JSONObject().put("filename", filename).put("mimeType", mimeType),
                "result"
            )
        }
        val ext = filename.substringAfterLast('.', "").lowercase()
        when (ext) {
            "mp4", "mkv", "webm", "avi", "mov", "m4v", "3gp", "ts", "wmv", "flv", "mpg", "mpeg", "m2ts" -> return "Videos"
            "mp3", "flac", "wav", "ogg", "oga", "m4a", "aac", "opus", "wma", "aiff" -> return "Music"
            "jpg", "jpeg", "png", "gif", "webp", "bmp", "avif", "svg", "heic", "heif", "ico", "tif", "tiff" -> return "Images"
            "pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "txt", "rtf", "csv", "md", "epub", "odt", "ods", "odp" -> return "Documents"
            "zip", "rar", "7z", "tar", "gz", "bz2", "xz", "zst", "lz4", "cab", "iso" -> return "Archives"
            "apk", "exe", "msi", "dmg", "deb", "rpm", "appimage" -> return "Programs"
        }
        val m = mimeType.trim().lowercase()
        if (m.startsWith("text/html")) return "Other"
        return when (m.substringBefore('/')) {
            "video" -> "Videos"
            "audio" -> "Music"
            "image" -> "Images"
            "text" -> "Documents"
            else -> "Other"
        }
    }

    fun mirrorsAreSameFile(
        primaryTotal: Long,
        primaryEtag: String,
        candidateTotal: Long,
        candidateEtag: String
    ): Boolean {
        if (RustCore.available) {
            return RustCore.callBool(
                "download.mirrorsSameFile",
                JSONObject()
                    .put("primaryTotal", primaryTotal)
                    .put("primaryEtag", primaryEtag)
                    .put("candidateTotal", candidateTotal)
                    .put("candidateEtag", candidateEtag)
            )
        }
        if (primaryTotal > 0L && candidateTotal > 0L && primaryTotal != candidateTotal) return false
        fun norm(e: String): String {
            val t = e.trim()
            return if (t.startsWith("W/")) t.substring(2) else t
        }
        val p = norm(primaryEtag)
        val c = norm(candidateEtag)
        return !(p.isNotEmpty() && c.isNotEmpty() && p != c)
    }

    fun isRetryableException(err: Throwable, isResumableHttpUrl: Boolean): Boolean {
        if (!isResumableHttpUrl) return false
        var current: Throwable? = err
        while (current != null) {
            when (current) {
                is SSLHandshakeException,
                is SecurityException -> return false

                is SocketTimeoutException,
                is ConnectException,
                is UnknownHostException,
                is SocketException,
                is EOFException,
                is ProtocolException,
                is InterruptedIOException -> return true
            }
            // Message policy (HTML guard, HTTP status transience, incomplete
            // download) lives in Rust.
            if (RustCore.available) {
                val result = RustCore.call(
                    "download.isRetryableMessage",
                    JSONObject().put("message", current.message.orEmpty())
                )
                if (!result.isNull("result")) {
                    return result.optBoolean("result")
                }
            }
            current = current.cause
        }
        return false
    }
}
