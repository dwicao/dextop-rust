package com.dextop.rust.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PopupPlacementTest {

    @Test
    fun topAnchor_fitsBelow() {
        val p = computePopupPlacement(
            anchorTopPx = 0,
            anchorHeightPx = 56,
            screenHeightPx = 800,
            desiredHeightPx = 300,
            marginPx = 12,
            gapPx = 6
        )
        assertFalse(p.showAbove)
        assertEquals(300, p.heightPx)
        assertEquals(6, p.yOffsetPx)
    }

    @Test
    fun bottomAnchor_flipsAboveWhenItFits() {
        val p = computePopupPlacement(
            anchorTopPx = 740,
            anchorHeightPx = 56,
            screenHeightPx = 800,
            desiredHeightPx = 300,
            marginPx = 12,
            gapPx = 6
        )
        assertTrue(p.showAbove)
        assertEquals(300, p.heightPx)
        assertEquals(-(56 + 300 + 6), p.yOffsetPx)
        // showAsDropDown offsets are relative to the anchor's bottom:
        // popup top = anchorTop + anchorHeight + yOffset. Must stay >= 0.
        assertTrue(740 + 56 + p.yOffsetPx >= 0)
    }

    @Test
    fun shortScreen_clampsHeightAboveAnchor() {
        val p = computePopupPlacement(
            anchorTopPx = 440,
            anchorHeightPx = 56,
            screenHeightPx = 500,
            desiredHeightPx = 600,
            marginPx = 12,
            gapPx = 6
        )
        assertTrue(p.showAbove)
        assertEquals(428, p.heightPx)
        // Popup top = anchorTop + anchorHeight + yOffset; must stay on screen.
        assertTrue(440 + 56 + p.yOffsetPx >= 0)
        // Bottom edge must not cross the anchor top.
        assertTrue(440 + 56 + p.yOffsetPx + p.heightPx <= 440)
    }

    @Test
    fun shortScreen_clampsHeightBelowAnchor() {
        val p = computePopupPlacement(
            anchorTopPx = 0,
            anchorHeightPx = 56,
            screenHeightPx = 300,
            desiredHeightPx = 600,
            marginPx = 12,
            gapPx = 6
        )
        assertFalse(p.showAbove)
        assertEquals(232, p.heightPx)
        assertEquals(6, p.yOffsetPx)
        // Bottom edge stays within the screen margin.
        assertEquals(294, 56 + p.yOffsetPx + p.heightPx)
    }
}
