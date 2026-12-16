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

    fun sumDownloadedBytes(chunks: List<DownloadChunk>): Long {
        if (!RustCore.available) return chunks.sumOf { it.bytesCompleted }
        return RustCore.callLong(
            "download.sumDownloadedBytes",
            JSONObject().put("chunks", chunksToJson(chunks))
        )
    }

    fun formatBytes(bytes: Long): String {
        if (!RustCore.available) return "Unknown"
        return RustCore.callString(
            "download.formatBytes",
            JSONObject().put("bytes", bytes),
            "result"
        )
    }

    fun formatSpeed(bytesPerSec: Long): String {
        if (!RustCore.available) return ""
        return RustCore.callString(
            "download.formatSpeed",
            JSONObject().put("bytesPerSec", bytesPerSec),
            "result"
        )
    }

    fun formatEta(remainingBytes: Long, speedBytesPerSec: Long): String {
        if (!RustCore.available) return ""
        return RustCore.callString(
            "download.formatEta",
            JSONObject()
                .put("remainingBytes", remainingBytes)
                .put("speedBytesPerSec", speedBytesPerSec),
            "result"
        )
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
        if (!RustCore.available) return code == 408 || code == 429 || code in 500..504
        return RustCore.callBool(
            "download.isTransientHttpStatus",
            JSONObject().put("code", code)
        )
    }

    fun retryDelayMs(attempt: Int): Long {
        if (!RustCore.available) return when (attempt) {
            0 -> 1_500L
            1 -> 3_500L
            else -> 6_000L
        }
        return RustCore.callLong(
            "download.retryDelayMs",
            JSONObject().put("attempt", attempt)
        )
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
