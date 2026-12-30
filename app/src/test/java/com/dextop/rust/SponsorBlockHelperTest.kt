package com.dextop.rust

import com.dextop.rust.adblock.SponsorBlockHelper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SponsorBlockHelperTest {

    @Test
    fun sha256Prefix4_producesFourLowercaseHexChars() {
        val prefix = SponsorBlockHelper.sha256Prefix4("dQw4w9WgXcQ")
        assertEquals(4, prefix.length)
        assertEquals(true, prefix.all { it in '0'..'9' || it in 'a'..'f' })
    }

    @Test
    fun parseSegmentsResponse_extractsVideoSegmentsAndSkipsCorrectly() {
        val json = """
            [
              {
                "videoID": "other123456",
                "segments": [
                  { "UUID": "u0", "category": "intro", "actionType": "skip", "segment": [0.0, 12.0] }
                ]
              },
              {
                "videoID": "abcDEF12345",
                "segments": [
                  { "UUID": "u1", "category": "sponsor", "actionType": "skip", "segment": [15.5, 45.2] },
                  { "UUID": "u2", "category": "poi_highlight", "actionType": "poi", "segment": [50.0, 50.0] },
                  { "UUID": "u3", "category": "outro", "actionType": "skip", "segment": [120.0, 135.0] }
                ]
              }
            ]
        """.trimIndent()

        val segments = SponsorBlockHelper.parseSegmentsResponse(json, "abcDEF12345")
        assertEquals(3, segments.size)
        assertEquals("sponsor", segments[0].category)
        assertEquals("poi_highlight", segments[1].category)
        assertEquals("poi", segments[1].actionType)
        assertEquals("outro", segments[2].category)

        val hit = SponsorBlockHelper.findSkipTarget(segments, 20.0, emptySet())
        assertNotNull(hit)
        assertEquals("u1", hit?.uuid)

        assertNull(SponsorBlockHelper.findSkipTarget(segments, 20.0, setOf("u1")))
        assertNull(SponsorBlockHelper.findSkipTarget(segments, 50.0, emptySet()))
        assertNull(SponsorBlockHelper.findSkipTarget(segments, 45.0, emptySet()))
    }

    @Test
    fun sponsorSegmentContainsTimeHandlesShortAndBufferBoundaries() {
        val tiny = com.dextop.rust.adblock.SponsorSegment(
            uuid = "tiny",
            category = "sponsor",
            actionType = "skip",
            startSeconds = 10.0,
            endSeconds = 10.3
        )
        assertFalse(tiny.containsTime(10.1))

        val normal = com.dextop.rust.adblock.SponsorSegment(
            uuid = "norm",
            category = "sponsor",
            actionType = "skip",
            startSeconds = 10.0,
            endSeconds = 20.0
        )
        assertFalse(normal.containsTime(9.99))
        assertTrue(normal.containsTime(10.0))
        assertTrue(normal.containsTime(19.6))
        assertFalse(normal.containsTime(19.7))
        assertFalse(normal.containsTime(20.0))
    }
}
