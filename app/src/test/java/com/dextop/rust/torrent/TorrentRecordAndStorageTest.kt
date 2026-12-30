package com.dextop.rust.torrent

import com.dextop.rust.data.DownloadStatus
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream

class TorrentRecordAndStorageTest {

    @Test
    fun torrentRecordProgressStatesAndSyntheticId() {
        val rec = TorrentRecord(
            infoHashHex = "0123456789abcdef0123456789abcdef01234567",
            name = "ubuntu.iso",
            stateLabel = "DOWNLOADING",
            totalBytes = 1000L,
            downloadedBytes = 250L,
            uploadedBytes = 50L,
            downloadSpeedBytesPerSec = 1024L,
            uploadSpeedBytesPerSec = 128L,
            peerCount = 4,
            filesConfirmed = true,
            metainfoReady = true,
            seedAfterComplete = false,
            savedPathOrUri = "",
            errorMessage = "",
            magnetUri = null,
            addedAt = 123L
        )
        assertEquals(25, rec.progressPercent)
        assertEquals(DownloadStatus.RUNNING, rec.toDownloadState())
        assertEquals(DownloadStatus.PAUSED, rec.copy(stateLabel = "PAUSED").toDownloadState())
        assertEquals(DownloadStatus.COMPLETED, rec.copy(stateLabel = "COMPLETED").toDownloadState())
        assertEquals(DownloadStatus.FAILED, rec.copy(stateLabel = "ERROR").toDownloadState())
        assertTrue(rec.syntheticDownloadId() < 0L)
        assertEquals(rec.syntheticDownloadId(), rec.syntheticDownloadId())
        assertTrue(rec.detailLine().isNotBlank())
        assertTrue(rec.toDownloadRecord().torrentKind)
    }

    @Test
    fun readAllCappedAllowsExactLimitAndRejectsOverflow() {
        val bytes = ByteArray(16) { it.toByte() }
        assertArrayEquals(bytes, TorrentStorage.readAllCapped(ByteArrayInputStream(bytes), 16))
        assertArrayEquals(ByteArray(0), TorrentStorage.readAllCapped(ByteArrayInputStream(ByteArray(0)), 0))
        var threw = false
        try {
            TorrentStorage.readAllCapped(ByteArrayInputStream(bytes), 15)
        } catch (_: IllegalArgumentException) {
            threw = true
        }
        assertTrue(threw)
    }
}
