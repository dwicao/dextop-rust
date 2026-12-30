package com.dextop.rust

import com.dextop.rust.data.BookmarkItem
import com.dextop.rust.data.HistoryEntry
import com.dextop.rust.data.SearchEngine
import com.dextop.rust.data.SuggestionSource
import com.dextop.rust.data.UrlResolver
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UrlResolverTest {

    @Test
    fun resolveInput_handlesUrlsHostsLocalhostAndSearchQueries() {
        assertEquals(
            "https://mozilla.org/en-US/",
            UrlResolver.resolveInput("https://mozilla.org/en-US/", SearchEngine.DUCKDUCKGO)
        )
        assertEquals(
            "https://github.com/dwicao",
            UrlResolver.resolveInput("github.com/dwicao", SearchEngine.DUCKDUCKGO)
        )
        assertEquals(
            "http://localhost:8080/app",
            UrlResolver.resolveInput("localhost:8080/app", SearchEngine.DUCKDUCKGO)
        )
        assertEquals(
            "https://duckduckgo.com/?q=samsung+dex+browser",
            UrlResolver.resolveInput("samsung dex browser", SearchEngine.DUCKDUCKGO)
        )
        assertEquals(
            "about:config",
            UrlResolver.resolveInput("about:config", SearchEngine.GOOGLE)
        )
    }

    @Test
    fun displayHost_stripsSchemeAndWww() {
        assertEquals("en.wikipedia.org", UrlResolver.displayHost("https://en.wikipedia.org/wiki/Main_Page"))
        assertEquals("youtube.com", UrlResolver.displayHost("https://www.youtube.com/watch?v=123"))
    }

    @Test
    fun resolveNewTabPageUrl_handlesBlankPresetsAndCustomDomains() {
        assertEquals(UrlResolver.DEFAULT_HOME_URL, UrlResolver.resolveNewTabPageUrl("   "))
        assertEquals("about:blank", UrlResolver.resolveNewTabPageUrl("about:blank"))
        assertEquals("about:blank", UrlResolver.resolveNewTabPageUrl("BLANK"))
        assertEquals("https://google.com", UrlResolver.resolveNewTabPageUrl("google.com"))
        assertEquals("https://github.com/dwicao", UrlResolver.resolveNewTabPageUrl("https://github.com/dwicao"))
        assertEquals("https://www.google.com/", SearchEngine.GOOGLE.homePageUrl)
    }

    @Test
    fun isBlankNewTabUrl_detectsEmptyAndAboutBlankVariantsOnly() {
        assertTrue(UrlResolver.isBlankNewTabUrl(null))
        assertTrue(UrlResolver.isBlankNewTabUrl(""))
        assertTrue(UrlResolver.isBlankNewTabUrl("   "))
        assertTrue(UrlResolver.isBlankNewTabUrl("about:blank"))
        assertTrue(UrlResolver.isBlankNewTabUrl("ABOUT:BLANK#section"))
        assertTrue(UrlResolver.isBlankNewTabUrl("about:blank?newtab=1"))
        org.junit.Assert.assertFalse(UrlResolver.isBlankNewTabUrl("about:config"))
        org.junit.Assert.assertFalse(UrlResolver.isBlankNewTabUrl("https://duckduckgo.com/"))
    }

    @Test
    fun buildAddressSuggestions_ranksHostPrefixDeduplicatesAndIncludesSources() {
        val history = listOf(
            HistoryEntry("Mozilla Docs", "https://developer.mozilla.org/en-US/"),
            HistoryEntry("GitHub Dashboard", "https://github.com/"),
            HistoryEntry("My Blog on GitHub Pages", "https://example.github.io/")
        )
        val bookmarks = listOf(
            BookmarkItem("b1", "GitHub", "https://github.com"),
            BookmarkItem("b2", "DuckDuckGo", "https://duckduckgo.com/")
        )
        val openTabs = listOf(
            "YouTube" to "https://www.youtube.com/"
        )

        val gitMatches = UrlResolver.buildAddressSuggestions(
            rawQuery = "git",
            history = history,
            bookmarks = bookmarks,
            openTabs = openTabs
        )
        assertEquals(2, gitMatches.size)
        assertEquals("https://github.com", gitMatches[0].url)
        assertEquals(SuggestionSource.BOOKMARK, gitMatches[0].source)
        assertEquals("https://example.github.io/", gitMatches[1].url)

        val emptyMatches = UrlResolver.buildAddressSuggestions(
            rawQuery = "",
            history = history,
            bookmarks = bookmarks,
            openTabs = openTabs,
            maxResults = 4
        )
        assertTrue(emptyMatches.isNotEmpty())
        assertTrue(emptyMatches.size <= 4)
    }

    @Test
    fun buildAddressSuggestions_typedCacheReflectsMutatedHistory() {
        val withAlpha = listOf(
            HistoryEntry("Alpha Docs", "https://alpha.example.com/"),
            HistoryEntry("Beta Blog", "https://beta.example.com/")
        )
        val first = UrlResolver.buildAddressSuggestions(
            rawQuery = "example",
            history = withAlpha,
            bookmarks = emptyList()
        )
        assertTrue(first.any { it.url == "https://alpha.example.com/" })

        // Same query, mutated history: the Rust-side suggestion cache
        // must be refreshed on fingerprint change, not serve stale rows.
        val withoutAlpha = listOf(
            HistoryEntry("Beta Blog", "https://beta.example.com/")
        )
        val second = UrlResolver.buildAddressSuggestions(
            rawQuery = "example",
            history = withoutAlpha,
            bookmarks = emptyList()
        )
        assertTrue(second.none { it.url == "https://alpha.example.com/" })
        assertTrue(second.any { it.url == "https://beta.example.com/" })
    }

    @Test
    fun stripTrackingParamsRemovesKnownTrackersAndPreservesContentParams() {
        val cleaned = UrlResolver.stripTrackingParams(
            "https://example.com/article?id=42&utm_source=x&fbclid=abc&gclid=def#sec"
        )
        assertTrue(cleaned.contains("id=42"))
        assertTrue(cleaned.contains("#sec"))
        assertFalse(cleaned.contains("utm_source"))
        assertFalse(cleaned.contains("fbclid"))
        assertFalse(cleaned.contains("gclid"))
    }
}
