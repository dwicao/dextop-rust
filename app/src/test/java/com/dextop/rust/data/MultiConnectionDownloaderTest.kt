package com.dextop.rust.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MultiConnectionDownloaderTest {

    @Test
    fun sanitizeHeadersForRedirect_keepsHeadersOnSameOrigin() {
        val headers = mapOf(
            "Authorization" to "Bearer secret",
            "Cookie" to "sid=abc",
            "Referer" to "https://example.com/private/page?tok=1",
            "Accept" to "*/*"
        )
        val out = MultiConnectionDownloader.sanitizeHeadersForRedirect(
            headers = headers,
            fromUrl = "https://example.com/download/file.zip",
            toUrl = "https://example.com:443/cdn/file.zip"
        )
        assertEquals("Bearer secret", out["Authorization"])
        assertEquals("sid=abc", out["Cookie"])
        assertEquals("https://example.com/private/page?tok=1", out["Referer"])
        assertEquals("*/*", out["Accept"])
    }

    @Test
    fun sanitizeHeadersForRedirect_stripsAuthAndCookieAndTrimsRefererCrossOrigin() {
        val headers = mapOf(
            "Authorization" to "Bearer secret",
            "Cookie" to "sid=abc",
            "Referer" to "https://app.example.com/account/settings?token=xyz",
            "Accept" to "application/octet-stream"
        )
        val out = MultiConnectionDownloader.sanitizeHeadersForRedirect(
            headers = headers,
            fromUrl = "https://app.example.com/export",
            toUrl = "https://cdn.other-host.net/bundle.zip"
        )
        assertFalse(out.containsKey("Authorization"))
        assertFalse(out.containsKey("Cookie"))
        assertEquals("https://app.example.com/", out["Referer"])
        assertEquals("application/octet-stream", out["Accept"])
    }

    @Test
    fun sanitizeHeadersForRedirect_dropsRefererOnHttpsToHttpDowngrade() {
        val headers = mapOf(
            "Authorization" to "Bearer secret",
            "Cookie" to "sid=abc",
            "Referer" to "https://secure.example.com/secret"
        )
        val out = MultiConnectionDownloader.sanitizeHeadersForRedirect(
            headers = headers,
            fromUrl = "https://secure.example.com/file",
            toUrl = "http://mirror.example.org/file"
        )
        assertFalse(out.containsKey("Authorization"))
        assertFalse(out.containsKey("Cookie"))
        assertNull(out["Referer"])
    }

    @Test
    fun downloadHelper_dropsHttpsRefererOnHttpsToHttpDowngrade() {
        val downgraded = DownloadHelper.buildOriginRefererHeaders(
            refererUrl = "https://secure.example.com/private/path",
            targetUrl = "http://insecure.example.org/file.bin"
        )
        assertTrue(downgraded.isEmpty())

        val crossOriginHttps = DownloadHelper.buildOriginRefererHeaders(
            refererUrl = "https://secure.example.com/private/path?secret=1",
            targetUrl = "https://cdn.example.org/file.bin"
        )
        assertEquals("https://secure.example.com/", crossOriginHttps["Referer"])

        val sameOrigin = DownloadHelper.buildOriginRefererHeaders(
            refererUrl = "https://secure.example.com/page?tab=1",
            targetUrl = "https://secure.example.com/download"
        )
        assertEquals("https://secure.example.com/page?tab=1", sameOrigin["Referer"])
    }
}
