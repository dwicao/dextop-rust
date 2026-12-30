package com.dextop.rust.ui

import android.graphics.Color
import com.dextop.rust.adblock.GlobalDarkModePolicy
import com.dextop.rust.data.SiteDarkOverride
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class DialogAndBackdropGuardTest {

    @Test
    fun noDialogBuilderUsesNonActivityThemeContext() {
        val root = listOf(
            File("src/main/java/com/dextop/rust/ui"),
            File("app/src/main/java/com/dextop/rust/ui")
        ).firstOrNull { it.isDirectory }
            ?: error("Could not locate ui source directory")

        val badPattern = Regex(
            """(MaterialAlertDialogBuilder|AlertDialog\.Builder)\s*\(\s*(?:activity\.)?(themeContext|currentThemeContext|dialogContext|themeCtx)"""
        )
        val violations = mutableListOf<String>()
        root.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .forEach { file ->
                file.readLines().forEachIndexed { idx, line ->
                    if (badPattern.containsMatchIn(line)) {
                        violations += "${file.name}:${idx + 1}: ${line.trim()}"
                    }
                }
            }
        assertTrue(
            "Dialogs must use an Activity context to avoid BadTokenException:\n${violations.joinToString("\n")}",
            violations.isEmpty()
        )
    }

    @Test
    fun viewportBackdropIsWhiteWhenSmartDarkIsOffEvenOnDarkPhone() {
        val nativeDark = 0xFF0F141D.toInt()
        val smartDark = 0xFF14171D.toInt()
        assertEquals(
            Color.WHITE,
            BrowserActivity.chooseViewportBackdropColor(
                reportedState = null,
                override = SiteDarkOverride.AUTO,
                policy = GlobalDarkModePolicy.OFF,
                systemIsDark = true,
                nativeDarkBackdrop = nativeDark
            )
        )
        assertEquals(
            Color.WHITE,
            BrowserActivity.chooseViewportBackdropColor(
                reportedState = "USER_OFF",
                override = SiteDarkOverride.OFF,
                policy = GlobalDarkModePolicy.ALWAYS_ON,
                systemIsDark = true,
                nativeDarkBackdrop = nativeDark
            )
        )
        assertEquals(
            Color.WHITE,
            BrowserActivity.chooseViewportBackdropColor(
                reportedState = null,
                override = SiteDarkOverride.AUTO,
                policy = GlobalDarkModePolicy.AUTO,
                systemIsDark = false,
                nativeDarkBackdrop = nativeDark
            )
        )
        assertEquals(
            smartDark,
            BrowserActivity.chooseViewportBackdropColor(
                reportedState = "FORCE_DARK_ACTIVE",
                override = SiteDarkOverride.AUTO,
                policy = GlobalDarkModePolicy.AUTO,
                systemIsDark = true,
                nativeDarkBackdrop = nativeDark
            )
        )
        assertEquals(
            nativeDark,
            BrowserActivity.chooseViewportBackdropColor(
                reportedState = "NATIVE_DARK",
                override = SiteDarkOverride.AUTO,
                policy = GlobalDarkModePolicy.AUTO,
                systemIsDark = true,
                nativeDarkBackdrop = nativeDark
            )
        )
    }
}
