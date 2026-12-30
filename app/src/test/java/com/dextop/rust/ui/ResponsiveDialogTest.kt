package com.dextop.rust.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class ResponsiveDialogTest {

    @Test
    fun clampsWidthOnWideDexDisplayAndUses92PercentOnPhone() {
        // Phone: 1080px wide at 2.75x density (max 560dp = 1540px) -> 92% = 993px
        assertEquals(
            (1080 * 0.92f).toInt(),
            ResponsiveDialog.computeTargetWidthPx(widthPixels = 1080, density = 2.75f, maxWidthDp = 560)
        )

        // Wide DeX: 1920px wide at 1.0x density (max 560dp = 560px) -> capped at 560px
        assertEquals(
            560,
            ResponsiveDialog.computeTargetWidthPx(widthPixels = 1920, density = 1.0f, maxWidthDp = 560)
        )

        // Wide dialog preset on 1920px DeX at 1.0x density -> capped at 720px
        assertEquals(
            720,
            ResponsiveDialog.computeTargetWidthPx(widthPixels = 1920, density = 1.0f, maxWidthDp = 720)
        )

        // Small split-screen window: 400px wide at 1.5x density (max 840px) -> 92% = 368px
        assertEquals(
            368,
            ResponsiveDialog.computeTargetWidthPx(widthPixels = 400, density = 1.5f, maxWidthDp = 560)
        )
    }
}
