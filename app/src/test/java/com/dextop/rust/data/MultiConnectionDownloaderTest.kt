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

    @Test
    fun expandWorkBlocks_tilesRangesAndPreservesProgress() {
        val mib = 1024 * 1024L
        val total = 16 * mib
        val chunks = listOf(
            DownloadChunk(0, 0L, 8 * mib - 1, 0L),
            DownloadChunk(1, 8 * mib, total - 1, 8 * mib + 1000L)
        )
        val blocks = DownloadRangePlanner.expandWorkBlocks(chunks, total, 8)
        assertTrue(blocks.size > chunks.size)
        val sorted = blocks.sortedBy { it.startByte }
        assertEquals(0L, sorted.first().startByte)
        for (i in 1 until sorted.size) {
            assertEquals(sorted[i - 1].endByte + 1, sorted[i].startByte)
        }
        assertEquals(total - 1, sorted.last().endByte)
        assertEquals(blocks.size, blocks.map { it.index }.toSet().size)
        assertEquals(1000L, blocks.sumOf { it.bytesCompleted })
    }

    @Test
    fun expandWorkBlocks_singleChunkUnchanged() {
        val single = listOf(DownloadChunk(0, 0L, 99L, 0L))
        assertEquals(single, DownloadRangePlanner.expandWorkBlocks(single, 100L, 8))
    }

    @Test
    fun shouldUseProbedMultiConnection_truthTable() {
        fun decide(
            supports: Boolean = true,
            probeTotal: Long = 1000L,
            hasStream: Boolean = false,
            streamTotal: Long = 1000L,
            identity: Boolean = true
        ) = DownloadRangePlanner.shouldUseProbedMultiConnection(
            probeSupportsRange = supports,
            probeTotalBytes = probeTotal,
            probeHasStream = hasStream,
            streamTotalBytes = streamTotal,
            identityMatches = identity
        )
        assertTrue(decide())
        assertFalse(decide(supports = false))
        assertFalse(decide(hasStream = true))
        assertFalse(decide(probeTotal = 999L))
        assertFalse(decide(streamTotal = 0L))
        assertFalse(decide(identity = false))
    }

    @Test
    fun downloadRecord_mdmDefaultsAreBackwardCompatible() {
        val rec = DownloadRecord(
            id = 42L,
            filename = "archive.zip",
            url = "https://example.com/archive.zip",
            mimeType = "application/zip"
        )
        assertEquals("", rec.expectedHash)
        assertEquals("", rec.verifyStatus)
        assertEquals("", rec.verifyWarning)
        assertEquals("", rec.contentEncoding)
        assertFalse(rec.sequentialMode)
        assertEquals("", rec.segmentsJson)
        assertEquals("", rec.mirrorsJson)
        assertEquals(0L, rec.perDownloadLimitBps)
    }

    @Test
    fun segmentProgressView_parsesValidAndIgnoresDegenerateSegments() {
        val json = """[
            {"start":0,"cursor":50,"reserved":75,"end":100,"active":true,"receiving":true},
            {"start":100,"cursor":100,"reserved":100,"end":100,"active":false,"receiving":false},
            {"start":100,"cursor":120,"reserved":150,"end":200,"active":true,"receiving":false}
        ]"""
        val bars = com.dextop.rust.ui.SegmentProgressView.parseSegments(json)
        assertEquals(2, bars.size)
        assertEquals(0L, bars[0].start)
        assertEquals(50L, bars[0].cursor)
        assertEquals(75L, bars[0].reserved)
        assertTrue(bars[0].receiving)
        assertEquals(100L, bars[1].start)
        assertFalse(bars[1].receiving)
        assertTrue(com.dextop.rust.ui.SegmentProgressView.parseSegments("").isEmpty())
    }
}
