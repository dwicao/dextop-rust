package com.dextop.rust

import com.dextop.rust.data.DownloadChunk
import com.dextop.rust.data.DownloadHelper
import com.dextop.rust.data.DownloadRangePlanner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.SocketTimeoutException
import javax.net.ssl.SSLHandshakeException

class DownloadRangePlannerTest {

    @Test
    fun computeChunks_splitsLargeRangeSupportedDownloadsIntoContiguousChunks() {
        val total = 10_000_000L
        val chunks = DownloadRangePlanner.computeChunks(totalBytes = total, supportsRange = true, maxConnections = 4)
        assertEquals(4, chunks.size)
        assertEquals(0L, chunks.first().startByte)
        assertEquals(total - 1L, chunks.last().endByte)
        for (i in 0 until chunks.size - 1) {
            assertEquals(chunks[i].endByte + 1L, chunks[i + 1].startByte)
        }
        val coveredBytes = chunks.sumOf { it.endByte - it.startByte + 1L }
        assertEquals(total, coveredBytes)
    }

    @Test
    fun computeChunks_usesSingleConnectionWhenRangeUnsupportedOrSmallFile() {
        val noRange = DownloadRangePlanner.computeChunks(totalBytes = 10_000_000L, supportsRange = false)
        assertEquals(1, noRange.size)
        assertEquals(0L, noRange[0].startByte)
        assertEquals(9_999_999L, noRange[0].endByte)

        val small = DownloadRangePlanner.computeChunks(totalBytes = 100_000L, supportsRange = true)
        assertEquals(1, small.size)
    }

    @Test
    fun formattingHelpers_produceReadableSizesAndEta() {
        assertEquals("512 B", DownloadRangePlanner.formatBytes(512L))
        assertEquals("1.5 KB", DownloadRangePlanner.formatBytes(1536L))
        assertEquals("2.0 MB/s", DownloadRangePlanner.formatSpeed(2L * 1024L * 1024L))
        assertEquals("2m 5s", DownloadRangePlanner.formatEta(125_000L, 1_000L))
    }

    @Test
    fun contentRangeAndHtmlGuards_detectRealSizesAndHtmlErrorPages() {
        assertEquals(524_288_000L, DownloadRangePlanner.parseContentRangeTotal("bytes 0-0/524288000"))
        assertEquals(-1L, DownloadRangePlanner.parseContentRangeTotal("bytes 0-0/*"))
        assertEquals(-1L, DownloadRangePlanner.parseContentRangeTotal(null))

        assertTrue(
            DownloadRangePlanner.isUnexpectedHtmlResponse(
                expectedFilename = "archive.zip",
                expectedMimeType = "application/zip",
                responseContentType = "text/html; charset=utf-8"
            )
        )
        assertFalse(
            DownloadRangePlanner.isUnexpectedHtmlResponse(
                expectedFilename = "page.html",
                expectedMimeType = "text/html",
                responseContentType = "text/html; charset=utf-8"
            )
        )
        assertFalse(
            DownloadRangePlanner.isUnexpectedHtmlResponse(
                expectedFilename = "video.mp4",
                expectedMimeType = "video/mp4",
                responseContentType = "application/octet-stream"
            )
        )

        assertEquals(
            "My Video (1080p).mp4",
            DownloadHelper.extractContentDispositionFilename(
                """attachment; filename="fallback.mp4"; filename*=UTF-8''My%20Video%20%281080p%29.mp4"""
            )
        )
        assertEquals(
            "release-v1.0.17.apk",
            DownloadHelper.extractContentDispositionFilename("""attachment; filename="release-v1.0.17.apk"""")
        )
        assertNull(DownloadHelper.extractContentDispositionFilename("inline"))
    }

    @Test
    fun isValidResumeChunkSet_acceptsValidChunksAndRejectsCorruptMetadata() {
        val total = 10_000_000L
        val chunks = DownloadRangePlanner.computeChunks(totalBytes = total, supportsRange = true)
        assertTrue(DownloadRangePlanner.isValidResumeChunkSet(chunks, total))

        // Partially completed + completed chunk boundaries remain valid
        chunks[0].currentByte = chunks[0].endByte + 1L
        chunks[1].currentByte = chunks[1].startByte + 512L
        assertTrue(DownloadRangePlanner.isValidResumeChunkSet(chunks, total))
        assertFalse(DownloadRangePlanner.isValidResumeChunkSet(chunks, total + 1L))

        // Negative offset or past-end currentByte must be rejected
        assertFalse(
            DownloadRangePlanner.isValidResumeChunkSet(
                listOf(DownloadChunk(index = 0, startByte = -1L, endByte = 99L, currentByte = 0L)),
                100L
            )
        )
        assertFalse(
            DownloadRangePlanner.isValidResumeChunkSet(
                listOf(DownloadChunk(index = 0, startByte = 0L, endByte = 99L, currentByte = 105L)),
                100L
            )
        )
        assertFalse(DownloadRangePlanner.isValidResumeChunkSet(emptyList(), 100L))
    }

    @Test
    fun retryHelpers_distinguishTransientVsFatalDownloadFailures() {
        assertTrue(DownloadRangePlanner.isTransientHttpStatus(503))
        assertTrue(DownloadRangePlanner.isTransientHttpStatus(429))
        assertFalse(DownloadRangePlanner.isTransientHttpStatus(404))

        assertTrue(DownloadRangePlanner.retryDelayMs(0) < DownloadRangePlanner.retryDelayMs(1))
        assertTrue(DownloadRangePlanner.isRetryableException(SocketTimeoutException("timeout"), isResumableHttpUrl = true))
        assertTrue(DownloadRangePlanner.isRetryableException(IOException("HTTP 502"), isResumableHttpUrl = true))
        assertFalse(DownloadRangePlanner.isRetryableException(SocketTimeoutException("timeout"), isResumableHttpUrl = false))
        assertFalse(DownloadRangePlanner.isRetryableException(IOException("HTTP 403"), isResumableHttpUrl = true))
        assertFalse(DownloadRangePlanner.isRetryableException(SSLHandshakeException("cert error"), isResumableHttpUrl = true))
        assertFalse(DownloadRangePlanner.isRetryableException(IOException("Server returned HTML instead of downloadable file"), isResumableHttpUrl = true))
    }

    @Test
    fun isTorrentDownloadDetectsUrlMimeAndContentDisposition() {
        assertTrue(com.dextop.rust.data.DownloadHelper.isTorrentDownload("https://example.com/a.torrent", null, null))
        assertTrue(com.dextop.rust.data.DownloadHelper.isTorrentDownload("https://example.com/dl", "application/x-bittorrent; charset=utf-8", null))
        assertTrue(com.dextop.rust.data.DownloadHelper.isTorrentDownload("https://example.com/dl", null, "attachment; filename=\"linux.torrent\""))
        assertFalse(com.dextop.rust.data.DownloadHelper.isTorrentDownload("https://example.com/file.zip", "application/zip", null))
    }

    @Test
    fun inSchedulerWindow_handlesDisabledSameDayAndOvernightWindows() {
        assertTrue(DownloadRangePlanner.inSchedulerWindow(100, -1, -1))
        assertTrue(DownloadRangePlanner.inSchedulerWindow(540, 540, 1020))
        assertTrue(DownloadRangePlanner.inSchedulerWindow(1019, 540, 1020))
        assertFalse(DownloadRangePlanner.inSchedulerWindow(1020, 540, 1020))
        assertFalse(DownloadRangePlanner.inSchedulerWindow(539, 540, 1020))
        assertTrue(DownloadRangePlanner.inSchedulerWindow(1320, 1320, 360))
        assertTrue(DownloadRangePlanner.inSchedulerWindow(0, 1320, 360))
        assertTrue(DownloadRangePlanner.inSchedulerWindow(359, 1320, 360))
        assertFalse(DownloadRangePlanner.inSchedulerWindow(360, 1320, 360))
        assertFalse(DownloadRangePlanner.inSchedulerWindow(1200, 1320, 360))
        assertTrue(DownloadRangePlanner.inSchedulerWindow(700, 600, 600))
    }

    @Test
    fun rateBucket_burstThenDebtWaitMatchesSharedMath() {
        val bucket = DownloadRangePlanner.RateBucket()
        assertEquals(0L, bucket.acquire(1_000L, 1_000L, 1_000L))
        assertEquals(1_000L, bucket.acquire(1_000L, 1_000L, 1_000L))
        assertEquals(500L, bucket.acquire(2_000L, 500L, 1_000L))
        assertEquals(0L, bucket.acquire(2_000L, 10_000_000L, 0L))
    }

    @Test
    fun downloadCategory_classifiesByExtensionThenMime() {
        assertEquals("Videos", DownloadRangePlanner.downloadCategory("movie.MP4", ""))
        assertEquals("Music", DownloadRangePlanner.downloadCategory("song.flac", "audio/flac"))
        assertEquals("Images", DownloadRangePlanner.downloadCategory("photo", "image/png"))
        assertEquals("Documents", DownloadRangePlanner.downloadCategory("doc.pdf", "application/pdf"))
        assertEquals("Archives", DownloadRangePlanner.downloadCategory("backup.tar.gz", "application/gzip"))
        assertEquals(
            "Programs",
            DownloadRangePlanner.downloadCategory("app.apk", "application/vnd.android.package-archive")
        )
        assertEquals("Other", DownloadRangePlanner.downloadCategory("data.bin", "application/octet-stream"))
        assertEquals("Other", DownloadRangePlanner.downloadCategory("page", "text/html; charset=utf-8"))
    }

    @Test
    fun mirrorsAreSameFile_requiresCompatibleTotalsAndEtags() {
        assertTrue(DownloadRangePlanner.mirrorsAreSameFile(100L, "\"abc\"", 100L, "W/\"abc\""))
        assertFalse(DownloadRangePlanner.mirrorsAreSameFile(100L, "", 200L, ""))
        assertFalse(DownloadRangePlanner.mirrorsAreSameFile(100L, "\"a\"", 100L, "\"b\""))
        assertTrue(DownloadRangePlanner.mirrorsAreSameFile(-1L, "", -1L, ""))
    }

    @Test
    fun transientStatus_includesExpiredLinkGone() {
        assertTrue(DownloadRangePlanner.isTransientHttpStatus(410))
        assertTrue(
            DownloadRangePlanner.isRetryableException(
                IOException("HTTP 410"),
                isResumableHttpUrl = true
            )
        )
    }
}
