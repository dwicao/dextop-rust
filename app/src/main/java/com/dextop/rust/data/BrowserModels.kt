package com.dextop.rust.data

import com.dextop.rust.PackedReader
import com.dextop.rust.PackedWriter
import com.dextop.rust.RustCore
import org.json.JSONArray
import org.json.JSONObject

enum class SearchEngine(
    val label: String,
    val searchUrlTemplate: String,
    val homePageUrl: String
) {
    DUCKDUCKGO("DuckDuckGo", "https://duckduckgo.com/?q=%s", "https://duckduckgo.com/"),
    GOOGLE("Google", "https://www.google.com/search?q=%s", "https://www.google.com/"),
    BRAVE("Brave Search", "https://search.brave.com/search?q=%s", "https://search.brave.com/"),
    STARTPAGE("Startpage", "https://www.startpage.com/sp/search?query=%s", "https://www.startpage.com/")
}

data class BookmarkItem(
    val id: String,
    val title: String,
    val url: String,
    val createdAt: Long = System.currentTimeMillis()
)

data class HistoryEntry(
    val title: String,
    val url: String,
    val visitedAt: Long = System.currentTimeMillis()
)

enum class SuggestionSource {
    BOOKMARK,
    OPEN_TAB,
    HISTORY
}

data class OmniboxSuggestion(
    val title: String,
    val url: String,
    val source: SuggestionSource
)

data class SavedTabRecord(
    val url: String,
    val title: String,
    val isDesktopMode: Boolean = true,
    val isPinned: Boolean = false,
    val groupId: String? = null,
    val sessionStateJson: String? = null
)

data class TabGroup(
    val id: String,
    val name: String,
    val colorHex: String = "#2563EB",
    val collapsed: Boolean = false
)

data class ReadingListItem(
    val id: String,
    val url: String,
    val title: String,
    val host: String,
    val addedAtMs: Long = System.currentTimeMillis(),
    val isRead: Boolean = false,
    val estMinutes: Int = 1
)

data class SavedSessionSnapshot(
    val tabs: List<SavedTabRecord>,
    val activeIndex: Int = 0,
    val groups: List<TabGroup> = emptyList()
)

enum class DownloadStatus {
    QUEUED,
    RUNNING,
    PAUSED,
    COMPLETED,
    FAILED,
    CANCELED
}

data class DownloadChunk(
    val index: Int,
    val startByte: Long,
    val endByte: Long,
    @Volatile var currentByte: Long = startByte
) {
    val isComplete: Boolean get() = endByte >= 0L && currentByte > endByte
    val bytesCompleted: Long get() = (currentByte - startByte).coerceAtLeast(0L)
}

data class DownloadRecord(
    val id: Long,
    val filename: String,
    val url: String,
    val mimeType: String,
    val timestamp: Long = System.currentTimeMillis(),
    val totalBytes: Long = -1L,
    val downloadedBytes: Long = 0L,
    val status: DownloadStatus = DownloadStatus.QUEUED,
    val connections: Int = 1,
    val supportsRange: Boolean = false,
    val speedBytesPerSec: Long = 0L,
    val localPartPath: String = "",
    val savedPathOrUri: String = "",
    val errorMessage: String = "",
    val requestHeaders: Map<String, String> = emptyMap(),
    val isPrivate: Boolean = false,
    /** Alternate URLs of the same file; segments may be fetched across sources. */
    val mirrorUrls: List<String> = emptyList(),
    /** True while QUEUED outside the download scheduler window. */
    val waitingForSchedule: Boolean = false,
    /** MDM 1:1 fields (checksums, coding, sequential mode, live segments, mirrors). */
    val expectedHash: String = "",
    val verifyStatus: String = "",
    val verifyWarning: String = "",
    val contentEncoding: String = "",
    val sequentialMode: Boolean = false,
    val segmentsJson: String = "",
    val mirrorsJson: String = "",
    val validatorEtag: String = "",
    val validatorLastModified: String = "",
    val perDownloadLimitBps: Long = 0L,
    /** True for rows synthesized from torrent sessions in the Downloads list. */
    val torrentKind: Boolean = false,
    val torrentInfoHash: String = "",
    val torrentState: String = ""
) {
    val progressPercent: Int
        get() = if (totalBytes > 0L) ((downloadedBytes * 100L) / totalBytes).toInt().coerceIn(0, 100) else 0
}

/**
 * Omnibox URL resolution and suggestion ranking.
 *
 * Implementation lives in Rust (`dextop-core::url_resolver`); this object
 * translates the Kotlin types at the JNI seam.
 */
object UrlResolver {

    const val DEFAULT_HOME_URL = "https://duckduckgo.com/"
    const val BLANK_PAGE_URL = "about:blank"

    fun isBlankNewTabUrl(rawUrl: String?): Boolean {
        if (!RustCore.available) return rawUrl.isNullOrBlank()
        return RustCore.callOrNull(
            "url.isBlankNewTab",
            JSONObject().put("url", rawUrl ?: JSONObject.NULL)
        )?.optBoolean("result") ?: rawUrl.isNullOrBlank()
    }

    fun resolveNewTabPageUrl(rawInput: String): String {
        if (!RustCore.available) return DEFAULT_HOME_URL
        return RustCore.callOrNull(
            "url.resolveNewTab",
            JSONObject().put("input", rawInput)
        )?.optString("url")?.ifBlank { DEFAULT_HOME_URL } ?: DEFAULT_HOME_URL
    }

    fun resolveInput(rawInput: String, searchEngine: SearchEngine): String {
        if (!RustCore.available) return rawInput.trim().ifBlank { DEFAULT_HOME_URL }
        return RustCore.callOrNull(
            "url.resolveInput",
            JSONObject()
                .put("input", rawInput)
                .put("template", searchEngine.searchUrlTemplate)
        )?.optString("url")?.ifBlank { DEFAULT_HOME_URL } ?: DEFAULT_HOME_URL
    }

    fun displayHost(url: String?): String {
        if (url.isNullOrBlank() || !RustCore.available) return ""
        return RustCore.callOrNull(
            "url.displayHost",
            JSONObject().put("url", url)
        )?.optString("host").orEmpty()
    }

    fun stripTrackingParams(url: String): String {
        if (url.isBlank() || !RustCore.available) return url
        return RustCore.callOrNull(
            "url.stripTrackingParams",
            JSONObject().put("url", url)
        )?.optString("url")?.ifBlank { url } ?: url
    }

    // Fingerprint of the last history/bookmarks/open-tabs payload pushed
    // into the Rust suggestion cache. Lets the per-keystroke path carry
    // only the query string; a (negligible) hash collision would serve
    // the previous suggestion set until the next content change.
    private val suggestionCacheLock = Any()
    private var suggestionCacheFingerprint: Long = 0L

    private fun suggestionsFingerprint(
        history: List<HistoryEntry>,
        bookmarks: List<BookmarkItem>,
        openTabs: List<Pair<String, String>>
    ): Long {
        var h = 1123L
        h = h * 31 + history.size
        for (e in history) {
            h = h * 31 + e.title.hashCode()
            h = h * 31 + e.url.hashCode()
        }
        h = h * 31 + bookmarks.size
        for (e in bookmarks) {
            h = h * 31 + e.title.hashCode()
            h = h * 31 + e.url.hashCode()
        }
        h = h * 31 + openTabs.size
        for ((title, url) in openTabs) {
            h = h * 31 + title.hashCode()
            h = h * 31 + url.hashCode()
        }
        return h
    }

    /** Typed fast path: cached inputs in Rust, query-only per keystroke. */
    private fun buildAddressSuggestionsTyped(
        rawQuery: String,
        history: List<HistoryEntry>,
        bookmarks: List<BookmarkItem>,
        openTabs: List<Pair<String, String>>,
        maxResults: Int
    ): List<OmniboxSuggestion>? {
        val bytes: ByteArray? = synchronized(suggestionCacheLock) {
            val fp = suggestionsFingerprint(history, bookmarks, openTabs)
            if (fp != suggestionCacheFingerprint) {
                val w = PackedWriter()
                w.putU32(history.size)
                for (e in history) {
                    w.putStr(e.title); w.putStr(e.url)
                }
                w.putU32(bookmarks.size)
                for (e in bookmarks) {
                    w.putStr(e.title); w.putStr(e.url)
                }
                w.putU32(openTabs.size)
                for ((title, url) in openTabs) {
                    w.putStr(title); w.putStr(url)
                }
                if (!RustCore.nativeSetSuggestionCache(w.toByteArray())) return null
                suggestionCacheFingerprint = fp
            }
            RustCore.nativeBuildSuggestions(rawQuery, maxResults)
        }
        bytes ?: return null
        return runCatching {
            val r = PackedReader(bytes)
            val count = r.readU32().toInt()
            List(count) {
                val title = r.readStr()
                val url = r.readStr()
                val source = runCatching { SuggestionSource.valueOf(r.readStr()) }
                    .getOrDefault(SuggestionSource.HISTORY)
                OmniboxSuggestion(title = title, url = url, source = source)
            }
        }.getOrNull()
    }

    fun buildAddressSuggestions(
        rawQuery: String,
        history: List<HistoryEntry>,
        bookmarks: List<BookmarkItem>,
        openTabs: List<Pair<String, String>> = emptyList(),
        maxResults: Int = 8
    ): List<OmniboxSuggestion> {
        if (!RustCore.available) return emptyList()
        runCatching {
            buildAddressSuggestionsTyped(rawQuery, history, bookmarks, openTabs, maxResults)
        }.getOrNull()?.let { return it }
        val toJson = { items: List<Pair<String, String>> ->
            JSONArray().apply { items.forEach { (title, url) -> put(JSONObject().put("title", title).put("url", url)) } }
        }
        val args = JSONObject()
            .put("query", rawQuery)
            .put("history", toJson(history.map { it.title to it.url }))
            .put("bookmarks", toJson(bookmarks.map { it.title to it.url }))
            .put("openTabs", JSONArray().apply { openTabs.forEach { (t, u) -> put(JSONArray().put(t).put(u)) } })
            .put("maxResults", maxResults)
        val arr = RustCore.callOrNull("url.buildSuggestions", args)?.optJSONArray("suggestions") ?: JSONArray()
        return List(arr.length()) { i ->
            val obj = arr.getJSONObject(i)
            OmniboxSuggestion(
                title = obj.optString("title"),
                url = obj.optString("url"),
                source = runCatching { SuggestionSource.valueOf(obj.optString("source")) }
                    .getOrDefault(SuggestionSource.HISTORY)
            )
        }
    }
}
