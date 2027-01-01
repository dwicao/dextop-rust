package com.dextop.rust.data

import android.content.Context
import android.webkit.URLUtil
import com.dextop.rust.DextopApp
import com.dextop.rust.RustCore
import org.json.JSONObject
import org.mozilla.geckoview.WebResponse

object DownloadHelper {
    const val TORRENT_MIME = "application/x-bittorrent"
    const val MAX_TORRENT_BYTES = 16 * 1024 * 1024

    /** True when a response (or URL) denotes a .torrent metainfo file. (Rust core) */
    fun isTorrentDownload(url: String?, contentType: String?, contentDisposition: String? = null): Boolean {
        if (!RustCore.available) {
            return contentType?.substringBefore(';')?.trim()?.lowercase() == TORRENT_MIME
        }
        return RustCore.callBool(
            "download.isTorrentDownload",
            JSONObject()
                .put("url", url ?: JSONObject.NULL)
                .put("contentType", contentType ?: JSONObject.NULL)
                .put("contentDisposition", contentDisposition ?: JSONObject.NULL)
        )
    }

    /** Reads a response body fully, capped at [MAX_TORRENT_BYTES] (fails beyond it). */
    fun readTorrentBytes(input: java.io.InputStream): ByteArray =
        com.dextop.rust.torrent.TorrentStorage.readAllCapped(input, MAX_TORRENT_BYTES)

    fun enqueueDownload(
        context: Context,
        response: WebResponse,
        @Suppress("UNUSED_PARAMETER") repository: BrowserRepository,
        refererUrl: String? = null,
        isPrivate: Boolean = false,
        mirrorUrls: List<String> = emptyList()
    ): DownloadRecord? {
        val uriString = response.uri
        val hasLiveBody = response.body != null
        val isHttp = uriString.startsWith("http://", ignoreCase = true) ||
            uriString.startsWith("https://", ignoreCase = true)
        val isBlobOrData = uriString.startsWith("blob:", ignoreCase = true) ||
            uriString.startsWith("data:", ignoreCase = true)
        if (!isHttp && !(hasLiveBody && isBlobOrData)) {
            runCatching { response.body?.close() }
            return null
        }

        val contentDisposition = headerIgnoreCase(response.headers, "content-disposition")
        val rawContentType = headerIgnoreCase(response.headers, "content-type")
            ?.substringBefore(';')
            ?.trim()
            ?.ifBlank { null }
            ?: "application/octet-stream"
        val filename = resolveFileName(uriString, contentDisposition, rawContentType)

        val contentLength = headerIgnoreCase(response.headers, "content-length")
            ?.trim()
            ?.toLongOrNull()
            ?.takeIf { it > 0L }
            ?: -1L
        val acceptRanges = headerIgnoreCase(response.headers, "accept-ranges").orEmpty()
        val supportsRange = isHttp && acceptRanges.equals("bytes", ignoreCase = true) && contentLength > 0L
        val etag = headerIgnoreCase(response.headers, "etag").orEmpty()

        val headers = buildOriginRefererHeaders(refererUrl, uriString)

        val app = context.applicationContext as? DextopApp ?: run {
            runCatching { response.body?.close() }
            return null
        }
        val initialStream = response.body?.let { stream ->
            response.setReadTimeoutMillis(60_000L)
            MultiConnectionDownloader.InitialStreamSource(
                stream = stream,
                statusCode = response.statusCode,
                totalBytes = contentLength,
                supportsRange = supportsRange,
                etag = etag,
                contentType = rawContentType
            )
        }
        return app.downloader.enqueue(
            url = uriString,
            filename = filename,
            mimeType = rawContentType,
            headers = headers,
            isPrivate = isPrivate,
            initialStream = initialStream,
            mirrorUrls = mirrorUrls
        )
    }

    fun enqueueDirectUrl(
        context: Context,
        url: String,
        filename: String? = null,
        mimeType: String = "application/octet-stream",
        refererUrl: String? = null,
        isPrivate: Boolean = false,
        mirrorUrls: List<String> = emptyList(),
        // onComplete stays last: existing callers pass it as a trailing lambda.
        onComplete: ((DownloadRecord) -> Unit)? = null
    ): DownloadRecord? {
        if (!url.startsWith("http://", ignoreCase = true) &&
            !url.startsWith("https://", ignoreCase = true)
        ) {
            return null
        }
        val guessed = filename?.takeIf { it.isNotBlank() }
            ?: resolveFileName(url, null, mimeType)
        val headers = buildOriginRefererHeaders(refererUrl, url)
        val app = context.applicationContext as? DextopApp ?: return null
        return app.downloader.enqueue(
            url = url,
            filename = guessed,
            mimeType = mimeType,
            headers = headers,
            isPrivate = isPrivate,
            onComplete = onComplete,
            mirrorUrls = mirrorUrls
        )
    }

    /** RFC 5987 / quoted filename extraction. Implementation in Rust core. */
    fun extractContentDispositionFilename(contentDisposition: String?): String? {
        if (!RustCore.available) return null
        return RustCore.callNullableString(
            "download.extractFilename",
            JSONObject().put("contentDisposition", contentDisposition ?: JSONObject.NULL),
            "result"
        )
    }

    private fun resolveFileName(url: String, contentDisposition: String?, mimeType: String?): String {
        val fromHeader = extractContentDispositionFilename(contentDisposition)
        if (!fromHeader.isNullOrBlank()) return fromHeader
        return URLUtil.guessFileName(url, contentDisposition, mimeType)
            .ifBlank { "download.bin" }
    }

    internal fun buildOriginRefererHeaders(refererUrl: String?, targetUrl: String): Map<String, String> {
        val clean = refererUrl?.trim()?.takeIf {
            it.startsWith("http://", ignoreCase = true) ||
                it.startsWith("https://", ignoreCase = true)
        } ?: return emptyMap()
        return runCatching {
            val refUri = java.net.URI(clean)
            val tgtUri = java.net.URI(targetUrl)
            // Never leak an HTTPS Referer across an HTTPS->HTTP downgrade.
            if (refUri.scheme.equals("https", ignoreCase = true) &&
                tgtUri.scheme.equals("http", ignoreCase = true)
            ) {
                return@runCatching emptyMap()
            }
            // Trim cross-origin Referer to origin (scheme://host[:port]/) to avoid leaking paths/queries.
            val sameOrigin = refUri.scheme.equals(tgtUri.scheme, ignoreCase = true) &&
                refUri.host.equals(tgtUri.host, ignoreCase = true) &&
                refUri.port == tgtUri.port
            if (sameOrigin) {
                mapOf("Referer" to clean)
            } else {
                val portPart = if (refUri.port > 0) ":${refUri.port}" else ""
                mapOf("Referer" to "${refUri.scheme}://${refUri.host}$portPart/")
            }
        }.getOrDefault(emptyMap())
    }

    private fun headerIgnoreCase(headers: Map<String, String>, target: String): String? =
        headers.entries.firstOrNull { it.key.equals(target, ignoreCase = true) }?.value
}
