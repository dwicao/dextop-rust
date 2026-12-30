package com.dextop.rust.tabs

import com.dextop.rust.profiles.ProxyConfig
import com.dextop.rust.profiles.ProxyType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FaviconLoaderTest {

    @Test
    fun dataUriSizeCapEnforcesMaxBase64LengthBeforeDecode() {
        val small = "data:image/png;base64," + "A".repeat(128)
        assertTrue(FaviconLoader.isDataUriWithinSizeCap(small))

        val atLimit = "data:image/png;base64," + "A".repeat(FaviconLoader.MAX_DATA_BASE64_LENGTH)
        assertTrue(FaviconLoader.isDataUriWithinSizeCap(atLimit))

        val overLimit = "data:image/png;base64," + "A".repeat(FaviconLoader.MAX_DATA_BASE64_LENGTH + 1)
        assertFalse(FaviconLoader.isDataUriWithinSizeCap(overLimit))

        assertFalse(FaviconLoader.isDataUriWithinSizeCap("data:image/png;base64,"))
        assertFalse(FaviconLoader.isDataUriWithinSizeCap("https://example.com/favicon.png"))
    }

    @Test
    fun svgIconUrlStripsFragmentAndQueryBeforeCheckingExtension() {
        assertTrue(FaviconLoader.isSvgIconUrl("https://example.com/icon.svg"))
        assertTrue(FaviconLoader.isSvgIconUrl("https://example.com/icon.SVG?v=2"))
        assertTrue(FaviconLoader.isSvgIconUrl("https://example.com/icon.svg#logo"))
        assertTrue(FaviconLoader.isSvgIconUrl("https://example.com/icon.svg?v=2#logo"))
        assertFalse(FaviconLoader.isSvgIconUrl("https://example.com/icon.png?fmt=svg"))
        assertFalse(FaviconLoader.isSvgIconUrl("https://example.com/favicon.ico#top"))
    }

    @Test
    fun cacheAndInFlightKeysPartitionByContextPrivacyAndProxy() {
        assertEquals("default", FaviconLoader.sanitizeCacheSegment(""))
        assertEquals("default", FaviconLoader.sanitizeCacheSegment(".."))
        assertEquals("prof_1", FaviconLoader.sanitizeCacheSegment("prof/1"))

        assertNotEquals(
            FaviconLoader.buildMemoryCacheKey("profileA", "https://example.com"),
            FaviconLoader.buildMemoryCacheKey("profileB", "https://example.com")
        )

        val directKey = FaviconLoader.buildProxyKey(null)
        val proxyKey = FaviconLoader.buildProxyKey(
            ProxyConfig(type = ProxyType.SOCKS5, host = "127.0.0.1", port = 1080)
        )
        assertNotEquals(directKey, proxyKey)

        assertNotEquals(
            FaviconLoader.buildInFlightKey(false, "p1", directKey, "https://example.com/favicon.ico"),
            FaviconLoader.buildInFlightKey(false, "p1", proxyKey, "https://example.com/favicon.ico")
        )
        assertNotEquals(
            FaviconLoader.buildInFlightKey(false, "p1", directKey, "https://example.com/favicon.ico"),
            FaviconLoader.buildInFlightKey(true, "p1", directKey, "https://example.com/favicon.ico")
        )
        assertNotEquals(
            FaviconLoader.buildInFlightKey(false, "p1", directKey, "https://example.com/favicon.ico"),
            FaviconLoader.buildInFlightKey(false, "p2", directKey, "https://example.com/favicon.ico")
        )
    }
}
