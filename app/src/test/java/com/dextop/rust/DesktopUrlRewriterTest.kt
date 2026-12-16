package com.dextop.rust

import com.dextop.rust.tabs.DesktopUrlRewriter
import org.junit.Assert.assertEquals
import org.junit.Test

class DesktopUrlRewriterTest {

    @Test
    fun rewriteToDesktopIfNeeded_upgradesMobileHostsAndQueries() {
        assertEquals(
            "https://www.youtube.com/watch?v=dQw4w9WgXcQ",
            DesktopUrlRewriter.rewriteToDesktopIfNeeded("https://m.youtube.com/watch?v=dQw4w9WgXcQ")
        )
        assertEquals(
            "https://x.com/mozilla",
            DesktopUrlRewriter.rewriteToDesktopIfNeeded("https://mobile.twitter.com/mozilla")
        )
        assertEquals(
            "https://id.wikipedia.org/wiki/Samsung_DeX",
            DesktopUrlRewriter.rewriteToDesktopIfNeeded("https://id.m.wikipedia.org/wiki/Samsung_DeX")
        )
        assertEquals(
            "https://www.kompas.com/tren/read/artikel",
            DesktopUrlRewriter.rewriteToDesktopIfNeeded("https://m.kompas.com/tren/read/artikel")
        )
        assertEquals(
            "https://example.blogspot.com/2026/post.html",
            DesktopUrlRewriter.rewriteToDesktopIfNeeded("https://example.blogspot.com/2026/post.html?m=1")
        )
        assertEquals(
            "https://github.com/dwicao/dextop",
            DesktopUrlRewriter.rewriteToDesktopIfNeeded("https://github.com/dwicao/dextop")
        )
        // Must not double-encode %20 / %2F / %3A or rewrite non-mobile CDN hosts
        assertEquals(
            "https://www.youtube.com/results?search_query=hello%20world%2Ftest",
            DesktopUrlRewriter.rewriteToDesktopIfNeeded("https://m.youtube.com/results?search_query=hello%20world%2Ftest")
        )
        assertEquals(
            "https://m.media-amazon.com/images/I/foo%20bar.jpg",
            DesktopUrlRewriter.rewriteToDesktopIfNeeded("https://m.media-amazon.com/images/I/foo%20bar.jpg")
        )
    }
}
