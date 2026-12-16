package com.dextop.rust

import com.dextop.rust.extensions.ExtensionManager
import com.dextop.rust.tabs.FaviconLoader
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FaviconAndExtensionTest {

    @Test
    fun faviconLoader_normalizesOriginAndHost() {
        assertEquals(
            "https://www.youtube.com",
            FaviconLoader.normalizeOriginKey("https://www.youtube.com/watch?v=dQw4w9WgXcQ")
        )
        assertEquals(
            "http://localhost:8080",
            FaviconLoader.normalizeOriginKey("http://localhost:8080/dashboard")
        )
        assertNull(FaviconLoader.normalizeOriginKey("about:blank"))
        assertEquals("github.com", FaviconLoader.hostOf("https://github.com/dwicao/dextop"))
    }

    @Test
    fun extensionManager_detectsXpiDownloadsAndMimeTypes() {
        assertTrue(
            ExtensionManager.isXpiDownload(
                "https://addons.mozilla.org/firefox/downloads/file/4421/ublock_origin-1.60.0.xpi?src=dp",
                "application/octet-stream"
            )
        )
        assertTrue(
            ExtensionManager.isXpiDownload(
                "https://example.com/download?id=1",
                "application/x-xpinstall"
            )
        )
        assertFalse(
            ExtensionManager.isXpiDownload(
                "https://example.com/archive.zip",
                "application/zip"
            )
        )
    }

    @Test
    fun extensionManager_resolvesRelativeAndAbsoluteExtensionUrls() {
        assertEquals(
            "moz-extension://abc-123/dashboard.html",
            ExtensionManager.resolveExtensionPageUri(
                "dashboard.html",
                "moz-extension://abc-123/"
            )
        )
        assertEquals(
            "moz-extension://abc-123/popup.html#tab=1",
            ExtensionManager.resolveExtensionPageUri(
                "moz-extension://abc-123/popup.html#tab=1",
                "moz-extension://other/"
            )
        )
        assertNull(ExtensionManager.resolveExtensionPageUri("   ", "moz-extension://abc-123/"))
        assertNull(ExtensionManager.resolveExtensionPageUri("options.html", null))
    }
}
