package com.dextop.rust.ui

import com.dextop.rust.data.DownloadRecord
import com.dextop.rust.data.DownloadStatus
import org.junit.Assert.assertEquals
import org.junit.Test

class DownloadsAdapterTest {

    private fun httpRecord(status: DownloadStatus, name: String = "archive.zip") = DownloadRecord(
        id = 1L,
        filename = name,
        url = "https://example.com/$name",
        mimeType = "application/zip",
        status = status,
        torrentKind = false
    )

    private fun torrentRecord(state: String, name: String = "ubuntu.iso") = DownloadRecord(
        id = 2L,
        filename = name,
        url = "magnet:?xt=urn:btih:deadbeef",
        mimeType = "application/x-bittorrent",
        status = DownloadStatus.RUNNING,
        torrentKind = true,
        torrentState = state
    )

    @Test
    fun httpDownloadsUseDownloadLabelsNotTorrentLabels() {
        assertEquals(
            "Pause download archive.zip",
            DownloadsAdapter.primaryActionContentDescription(httpRecord(DownloadStatus.QUEUED))
        )
        assertEquals(
            "Pause download archive.zip",
            DownloadsAdapter.primaryActionContentDescription(httpRecord(DownloadStatus.RUNNING))
        )
        assertEquals(
            "Resume download archive.zip",
            DownloadsAdapter.primaryActionContentDescription(httpRecord(DownloadStatus.PAUSED))
        )
        assertEquals(
            "Open download archive.zip",
            DownloadsAdapter.primaryActionContentDescription(httpRecord(DownloadStatus.COMPLETED))
        )
        assertEquals(
            "Retry download archive.zip",
            DownloadsAdapter.primaryActionContentDescription(httpRecord(DownloadStatus.FAILED))
        )
        assertEquals(
            "Retry download archive.zip",
            DownloadsAdapter.primaryActionContentDescription(httpRecord(DownloadStatus.CANCELED))
        )
    }

    @Test
    fun torrentDownloadsUseStateSpecificTorrentLabels() {
        assertEquals(
            "Pause torrent ubuntu.iso",
            DownloadsAdapter.primaryActionContentDescription(torrentRecord("FETCHING_METADATA"))
        )
        assertEquals(
            "Pause torrent ubuntu.iso",
            DownloadsAdapter.primaryActionContentDescription(torrentRecord("DOWNLOADING"))
        )
        assertEquals(
            "Pause torrent ubuntu.iso",
            DownloadsAdapter.primaryActionContentDescription(torrentRecord("SEEDING"))
        )
        assertEquals(
            "Choose files for torrent ubuntu.iso",
            DownloadsAdapter.primaryActionContentDescription(torrentRecord("AWAITING_FILES"))
        )
        assertEquals(
            "Resume torrent ubuntu.iso",
            DownloadsAdapter.primaryActionContentDescription(torrentRecord("PAUSED"))
        )
        assertEquals(
            "Open torrent ubuntu.iso",
            DownloadsAdapter.primaryActionContentDescription(torrentRecord("COMPLETED"))
        )
        assertEquals(
            "Retry torrent ubuntu.iso",
            DownloadsAdapter.primaryActionContentDescription(torrentRecord("ERROR"))
        )
    }
}
