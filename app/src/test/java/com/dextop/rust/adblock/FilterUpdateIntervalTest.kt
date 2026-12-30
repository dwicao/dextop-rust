package com.dextop.rust.adblock

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FilterUpdateIntervalTest {

    @Test
    fun fromStored_defaultsToDailyForNullOrUnknown() {
        assertEquals(FilterUpdateInterval.DAILY, FilterUpdateInterval.fromStored(null))
        assertEquals(FilterUpdateInterval.DAILY, FilterUpdateInterval.fromStored(""))
        assertEquals(FilterUpdateInterval.DAILY, FilterUpdateInterval.fromStored("HOURLY"))
    }

    @Test
    fun fromStored_roundTripsEveryEntry() {
        for (interval in FilterUpdateInterval.entries) {
            assertEquals(interval, FilterUpdateInterval.fromStored(interval.name))
        }
    }

    @Test
    fun intervalDurations_areMonotonicWithManualLast() {
        assertEquals(0L, FilterUpdateInterval.EVERY_STARTUP.intervalMs)
        assertEquals(86_400_000L, FilterUpdateInterval.DAILY.intervalMs)
        assertEquals(3L * 86_400_000L, FilterUpdateInterval.EVERY_3_DAYS.intervalMs)
        assertEquals(7L * 86_400_000L, FilterUpdateInterval.WEEKLY.intervalMs)
        assertEquals(30L * 86_400_000L, FilterUpdateInterval.MONTHLY.intervalMs)
        assertEquals(Long.MAX_VALUE, FilterUpdateInterval.MANUAL_ONLY.intervalMs)
        val ordered = listOf(
            FilterUpdateInterval.EVERY_STARTUP,
            FilterUpdateInterval.DAILY,
            FilterUpdateInterval.EVERY_3_DAYS,
            FilterUpdateInterval.WEEKLY,
            FilterUpdateInterval.MONTHLY,
            FilterUpdateInterval.MANUAL_ONLY
        )
        assertTrue(ordered.zipWithNext().all { (a, b) -> a.intervalMs < b.intervalMs })
        assertEquals(ordered, FilterUpdateInterval.entries)
    }

    @Test
    fun filterListRepositoryHelpersDetectHtmlErrorAndDeriveLabel() {
        assertTrue(FilterListRepository.looksLikeHtmlErrorPage("<!DOCTYPE html><html><body>404</body></html>"))
        assertTrue(FilterListRepository.looksLikeHtmlErrorPage("   <html><head></head></html>"))
        assertFalse(FilterListRepository.looksLikeHtmlErrorPage("! Title: EasyList\n||ads.example.com^"))
        assertTrue(FilterListRepository.deriveCustomLabel("https://filters.example.com/custom-list.txt").isNotBlank())
    }
}
