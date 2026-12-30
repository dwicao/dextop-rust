package com.dextop.rust.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TabStripAdapterTest {

    private fun item(id: String, pinned: Boolean = false, active: Boolean = false) =
        TabStripAdapter.TabUiItem(
            id = id,
            title = "Tab $id",
            favicon = null,
            isPrivate = false,
            isPinned = pinned,
            isActive = active,
            url = "https://example.com/$id"
        )

    private fun newAdapter() = TabStripAdapter(
        onSelectTab = {},
        onCloseTab = {},
        onTabContextMenu = { _, _ -> }
    ).apply { skipObserverNotifyForTests = true }

    @Test
    fun dragSwapUsesShiftSemanticsAndNeverSnapsBack() {
        val adapter = newAdapter()
        adapter.submitList(listOf(item("a"), item("b"), item("c"), item("d")))
        assertEquals(listOf("a", "b", "c", "d"), adapter.currentList.map { it.id })

        adapter.beginDragSession()
        assertTrue(adapter.isDragging)
        assertFalse(adapter.swapDuringDrag(1, 1))
        assertFalse(adapter.swapDuringDrag(-1, 2))
        assertFalse(adapter.swapDuringDrag(0, 99))

        // Forward shift (removeAt + add): [a, b, c, d] -> [b, c, d, a]
        assertTrue(adapter.swapDuringDrag(0, 3))
        assertEquals(listOf("b", "c", "d", "a"), adapter.currentList.map { it.id })

        // Backward shift: [b, c, d, a] -> [a, b, c, d]
        assertTrue(adapter.swapDuringDrag(3, 0))
        assertEquals(listOf("a", "b", "c", "d"), adapter.currentList.map { it.id })

        // Pending list submitted mid-drag must stay buffered until flushPendingAfterDrag
        var committed = false
        adapter.submitList(listOf(item("x")), Runnable { committed = true })
        assertEquals(listOf("a", "b", "c", "d"), adapter.currentList.map { it.id })
        assertFalse(committed)

        val dropped = adapter.endDragSession()
        assertFalse(adapter.isDragging)
        assertEquals(listOf("a", "b", "c", "d"), dropped)
        assertEquals(listOf("a", "b", "c", "d"), adapter.currentList.map { it.id })
        assertFalse(committed)

        adapter.flushPendingAfterDrag()
        assertEquals(listOf("x"), adapter.currentList.map { it.id })
        assertTrue(committed)
    }

    @Test
    fun endDragWithoutSwapAutoFlushesPendingList() {
        val adapter = newAdapter()
        adapter.submitList(listOf(item("a"), item("b")))

        var flushed = false
        adapter.beginDragSession()
        adapter.submitList(listOf(item("z")), Runnable { flushed = true })
        adapter.endDragSession()

        assertTrue(flushed)
        assertEquals(listOf("z"), adapter.currentList.map { it.id })
    }

    @Test
    fun stationaryLongPressReturnsOnceAndClearsOnSwap() {
        val adapter = newAdapter()
        adapter.submitList(listOf(item("a"), item("b")))

        adapter.beginDragSession()
        adapter.noteStationaryLongPressId("a")
        adapter.endDragSession()
        assertEquals("a", adapter.consumeStationaryLongPressId())
        assertNull(adapter.consumeStationaryLongPressId())

        adapter.beginDragSession()
        adapter.noteStationaryLongPressId("a")
        assertTrue(adapter.swapDuringDrag(0, 1))
        adapter.endDragSession()
        assertNull(adapter.consumeStationaryLongPressId())

        adapter.noteStationaryLongPressId("b")
        adapter.clearStationaryLongPressCandidate()
        assertNull(adapter.consumeStationaryLongPressId())
    }

    @Test
    fun audioBadgeStatePrioritizesMutedOverPlaying() {
        assertEquals(
            TabStripAdapter.AudioBadgeState.NONE,
            TabStripAdapter.audioBadgeState(isMuted = false, isMediaPlaying = false)
        )
        assertEquals(
            TabStripAdapter.AudioBadgeState.PLAYING,
            TabStripAdapter.audioBadgeState(isMuted = false, isMediaPlaying = true)
        )
        assertEquals(
            TabStripAdapter.AudioBadgeState.MUTED,
            TabStripAdapter.audioBadgeState(isMuted = true, isMediaPlaying = false)
        )
        assertEquals(
            TabStripAdapter.AudioBadgeState.MUTED,
            TabStripAdapter.audioBadgeState(isMuted = true, isMediaPlaying = true)
        )
    }
}
