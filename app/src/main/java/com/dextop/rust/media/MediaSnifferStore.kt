package com.dextop.rust.media

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

data class SniffedMediaItem(
    val url: String,
    val pageUrl: String,
    val mimeType: String,
    val contentLength: Long,
    val referer: String,
    val userAgent: String,
    val kind: String, // "direct", "hls", "dash", "yt_stream"
    val timestampMs: Long = System.currentTimeMillis()
) {
    val label: String
        get() {
            val size = if (contentLength > 0L) {
                val mb = contentLength / (1024.0 * 1024.0)
                if (mb >= 1.0) " • %.1f MB".format(mb) else " • ${contentLength / 1024} KB"
            } else ""
            val tag = when (kind) {
                "hls" -> "HLS (.m3u8)"
                "dash" -> "DASH (.mpd)"
                "yt_stream" -> "YouTube Stream"
                else -> mimeType.ifBlank { "media" }
            }
            val tail = url.substringBefore('?').substringAfterLast('/').take(38).ifBlank { "stream" }
            return "$tag • $tail$size"
        }
}

/**
 * In-memory per-tab media capture registry populated by AdShield's
 * non-blocking `webRequest.onHeadersReceived` media sniffer.
 * Never persisted to disk (safe for Private Mode).
 */
object MediaSnifferStore {

    private const val MAX_ITEMS_PER_HOST = 32
    private val byHost = ConcurrentHashMap<String, CopyOnWriteArrayList<SniffedMediaItem>>()

    private fun hostKey(pageUrl: String): String = runCatching {
        java.net.URI(pageUrl).host?.lowercase().orEmpty()
    }.getOrDefault("")

    fun record(item: SniffedMediaItem) {
        val key = hostKey(item.pageUrl).ifBlank { hostKey(item.url) }
        if (key.isEmpty()) return
        val list = byHost.computeIfAbsent(key) { CopyOnWriteArrayList() }
        if (list.any { it.url == item.url }) return
        list.add(0, item)
        while (list.size > MAX_ITEMS_PER_HOST) {
            list.removeAt(list.lastIndex)
        }
    }

    fun listForPage(pageUrl: String): List<SniffedMediaItem> {
        val key = hostKey(pageUrl)
        if (key.isEmpty()) return emptyList()
        return byHost[key]?.toList().orEmpty()
    }

    fun clearHost(pageUrl: String) {
        val key = hostKey(pageUrl)
        if (key.isNotEmpty()) byHost.remove(key)
    }

    fun clearAll() {
        byHost.clear()
    }

    fun classifyKind(url: String, mimeType: String): String {
        val lowUrl = url.lowercase()
        val lowMime = mimeType.lowercase()
        return when {
            lowUrl.contains("googlevideo.com/videoplayback") -> "yt_stream"
            lowMime.contains("mpegurl") || lowUrl.substringBefore('?').endsWith(".m3u8") -> "hls"
            lowMime.contains("dash+xml") || lowUrl.substringBefore('?').endsWith(".mpd") -> "dash"
            else -> "direct"
        }
    }
}
