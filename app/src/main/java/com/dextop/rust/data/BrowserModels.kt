package com.dextop.rust.data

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
    val sessionStateJson: String? = null
)

data class SavedSessionSnapshot(
    val tabs: List<SavedTabRecord>,
    val activeIndex: Int = 0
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
        if (!RustCore.available) {
            val trimmed = rawUrl?.trim().orEmpty()
            return trimmed.isEmpty() || trimmed.equals(BLANK_PAGE_URL, ignoreCase = true) ||
                trimmed.startsWith("$BLANK_PAGE_URL#", ignoreCase = true) ||
                trimmed.startsWith("$BLANK_PAGE_URL?", ignoreCase = true)
        }
        return RustCore.callBool(
            "url.isBlankNewTab",
            JSONObject().put("url", rawUrl ?: JSONObject.NULL)
        )
    }

    fun resolveNewTabPageUrl(rawInput: String): String {
        if (!RustCore.available) return DEFAULT_HOME_URL
        return RustCore.callString(
            "url.resolveNewTab",
            JSONObject().put("input", rawInput),
            "url"
        )
    }

    fun resolveInput(rawInput: String, searchEngine: SearchEngine): String {
        if (!RustCore.available) return DEFAULT_HOME_URL
        return RustCore.callString(
            "url.resolveInput",
            JSONObject()
                .put("input", rawInput)
                .put("template", searchEngine.searchUrlTemplate),
            "url"
        )
    }

    fun displayHost(url: String?): String {
        if (!RustCore.available) return ""
        return RustCore.callString(
            "url.displayHost",
            JSONObject().put("url", url ?: JSONObject.NULL),
            "host"
        )
    }

    fun buildAddressSuggestions(
        rawQuery: String,
        history: List<HistoryEntry>,
        bookmarks: List<BookmarkItem>,
        openTabs: List<Pair<String, String>> = emptyList(),
        maxResults: Int = 8
    ): List<OmniboxSuggestion> {
        if (!RustCore.available) return emptyList()
        val toJson = { items: List<Pair<String, String>> ->
            JSONArray().apply { items.forEach { (title, url) -> put(JSONObject().put("title", title).put("url", url)) } }
        }
        val args = JSONObject()
            .put("query", rawQuery)
            .put("history", toJson(history.map { it.title to it.url }))
            .put("bookmarks", toJson(bookmarks.map { it.title to it.url }))
            .put("openTabs", JSONArray().apply { openTabs.forEach { (t, u) -> put(JSONArray().put(t).put(u)) } })
            .put("maxResults", maxResults)
        val arr = RustCore.callArray("url.buildSuggestions", args, "suggestions")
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
