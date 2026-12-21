package com.dextop.rust.ui

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Pure-geometry tests for the bottom-omnibox suggestions popup placement
 * (BrowserActivity.bottomPopupY / bottomPopupMaxHeight).
 *
 * Regression context: on the first tap of the URL input the popup was
 * positioned against the anchor's pre-keyboard coordinates; as the IME
 * insets moved the bottom bar up, the settled popup covered the omnibox
 * until the next keystroke refreshed it. These helpers are what the
 * reposition-on-layout-change path uses to glue the popup above the
 * anchor's settled position.
 */
class OmniboxPopupGeometryTest {

    @Test
    fun bottomEdgeSitsGapAboveAnchorTop() {
        // Anchor settled above the keyboard, popup 600px tall, 12px gap.
        val y = BrowserActivity.bottomPopupY(
            anchorTopPx = 1400,
            contentHeightPx = 600,
            gapPx = 12,
            topInsetPx = 80,
        )
        assertEquals(788, y)
        assertEquals(1400, y + 600 + 12)
    }

    @Test
    fun popupNeverSlidesUnderStatusInset() {
        val y = BrowserActivity.bottomPopupY(
            anchorTopPx = 300,
            contentHeightPx = 600,
            gapPx = 12,
            topInsetPx = 80,
        )
        assertEquals(80, y)
    }

    @Test
    fun maxHeightIsCappedAt45PercentOfScreen() {
        val max = BrowserActivity.bottomPopupMaxHeight(
            anchorTopPx = 1400,
            screenHeightPx = 2400,
            topInsetPx = 80,
            gapPx = 16,
            minHeightPx = 200,
        )
        assertEquals(1080, max)
    }

    @Test
    fun maxHeightIsCappedBySpaceAboveAnchor() {
        val max = BrowserActivity.bottomPopupMaxHeight(
            anchorTopPx = 500,
            screenHeightPx = 2400,
            topInsetPx = 80,
            gapPx = 12,
            minHeightPx = 120,
        )
        assertEquals(408, max)
    }

    @Test
    fun maxHeightKeepsMinimumFloor() {
        val max = BrowserActivity.bottomPopupMaxHeight(
            anchorTopPx = 150,
            screenHeightPx = 2400,
            topInsetPx = 80,
            gapPx = 12,
            minHeightPx = 120,
        )
        assertEquals(120, max)
    }
}
