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

    @Test
    fun geckoViewDisablesDefaultFocusHighlightAndPreservesStateDrawable() {
        val layoutFile = listOf(
            File("src/main/res/layout/activity_browser.xml"),
            File("app/src/main/res/layout/activity_browser.xml")
        ).firstOrNull { it.isFile }
            ?: error("Could not locate activity_browser.xml")
        val layout = layoutFile.readText()
        assertTrue(
            "activity_browser.xml must define geckoViewportContainer",
            layout.contains("android:id=\"@+id/geckoViewportContainer\"")
        )
        val geckoTagMatch = Regex("""<org\.mozilla\.geckoview\.GeckoView[\s\S]*?/>""").find(layout)
            ?: error("Could not locate GeckoView element in activity_browser.xml")
        assertTrue(
            "activity_browser.xml GeckoView must set android:defaultFocusHighlightEnabled=\"false\"",
            geckoTagMatch.value.contains("android:defaultFocusHighlightEnabled=\"false\"")
        )

        val uiRoot = listOf(
            File("src/main/java/com/dextop/rust/ui"),
            File("app/src/main/java/com/dextop/rust/ui")
        ).firstOrNull { it.isDirectory }
            ?: error("Could not locate ui source directory")
        val violations = mutableListOf<String>()
        uiRoot.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .forEach { file ->
                file.readLines().forEachIndexed { idx, line ->
                    if (line.contains("geckoView.setBackgroundColor(")) {
                        violations += "${file.name}:${idx + 1}: ${line.trim()}"
                    }
                }
            }
        assertTrue(
            "Do not call geckoView.setBackgroundColor() directly; use geckoViewportContainer so GeckoView's state_focused StateListDrawable stays intact:\n${violations.joinToString("\n")}",
            violations.isEmpty()
        )

        val browserActivity = File(uiRoot, "BrowserActivity.kt").readText()
        val popupBlock = Regex("""val\s+geckoView\s*=\s*GeckoView\(this\)\.apply\s*\{[\s\S]*?\}""")
            .find(browserActivity)
            ?: error("Could not locate programmatic GeckoView(this) block in BrowserActivity.kt")
        assertTrue(
            "Programmatic GeckoView(this) in BrowserActivity must set defaultFocusHighlightEnabled = false",
            popupBlock.value.contains("defaultFocusHighlightEnabled = false")
        )
    }
}
