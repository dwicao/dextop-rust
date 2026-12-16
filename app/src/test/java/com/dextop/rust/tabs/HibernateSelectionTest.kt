package com.dextop.rust.tabs

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HibernateSelectionTest {

    private fun candidate(
        id: String,
        lastActiveAtMs: Long,
        isActive: Boolean = false,
        isPinned: Boolean = false,
        isLoading: Boolean = false,
        isMediaPlaying: Boolean = false
    ) = HibernateCandidate(
        id = id,
        isActive = isActive,
        isPinned = isPinned,
        isLoading = isLoading,
        isMediaPlaying = isMediaPlaying,
        lastActiveAtMs = lastActiveAtMs
    )

    @Test
    fun orderHibernateVictims_excludesActivePinnedLoadingAndMedia() {
        val candidates = listOf(
            candidate("active", 100, isActive = true),
            candidate("pinned", 90, isPinned = true),
            candidate("loading", 80, isLoading = true),
            candidate("media", 70, isMediaPlaying = true),
            candidate("plain", 60)
        )
        assertEquals(
            listOf("plain"),
            TabManager.orderHibernateVictims(candidates, includeMedia = false)
        )
    }

    @Test
    fun orderHibernateVictims_includeMediaKeepsOthersExcluded() {
        val candidates = listOf(
            candidate("media", 70, isMediaPlaying = true),
            candidate("pinned-media", 60, isPinned = true, isMediaPlaying = true),
            candidate("plain", 50)
        )
        assertEquals(
            listOf("plain", "media"),
            TabManager.orderHibernateVictims(candidates, includeMedia = true)
        )
    }

    @Test
    fun orderHibernateVictims_lruFirst() {
        val candidates = listOf(
            candidate("newest", 300),
            candidate("oldest", 100),
            candidate("middle", 200),
            candidate("never-active", 0)
        )
        assertEquals(
            listOf("never-active", "oldest", "middle", "newest"),
            TabManager.orderHibernateVictims(candidates, includeMedia = false)
        )
    }

    @Test
    fun orderHibernateVictims_emptyWhenNothingEligible() {
        val candidates = listOf(
            candidate("active", 10, isActive = true),
            candidate("pinned", 20, isPinned = true)
        )
        assertTrue(TabManager.orderHibernateVictims(candidates, includeMedia = true).isEmpty())
        assertTrue(TabManager.orderHibernateVictims(emptyList(), includeMedia = false).isEmpty())
    }
}
