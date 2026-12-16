package com.dextop.rust

import com.dextop.rust.adblock.DesktopFontInstaller
import com.dextop.rust.adblock.IdentityProfilePreset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import kotlin.io.path.createTempDirectory

class DesktopFontInstallerTest {

    @Test
    fun findGeckoProfileDirs_parsesProfilesIniAndFallbackDirs() {
        val root = createTempDirectory("dextop-font-test").toFile()
        try {
            val mozillaDir = File(root, "mozilla").apply { mkdirs() }
            val iniProfile = File(mozillaDir, "abc123.default-release").apply { mkdirs() }
            val fallbackProfile = File(mozillaDir, "xyz999.default").apply {
                mkdirs()
                File(this, "prefs.js").writeText("// prefs")
            }
            val externalProfile = File(root, "custom_profile").apply { mkdirs() }
            File(mozillaDir, "crash reports").mkdirs()

            File(mozillaDir, "profiles.ini").writeText(
                """
                [Profile0]
                Name=default
                IsRelative=1
                Path=abc123.default-release

                [Profile1]
                Name=custom
                IsRelative=0
                Path=${externalProfile.absolutePath}
                """.trimIndent()
            )

            val dirs = DesktopFontInstaller.findGeckoProfileDirs(mozillaDir)
                .map { it.canonicalPath }
                .toSet()

            assertEquals(
                setOf(
                    iniProfile.canonicalPath,
                    fallbackProfile.canonicalPath,
                    externalProfile.canonicalPath
                ),
                dirs
            )
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun syncSingleProfileDir_installsPreservesUserFontsAndCleansWhenDisabled() {
        val root = createTempDirectory("dextop-font-sync").toFile()
        try {
            val fontsDir = File(root, "fonts").apply { mkdirs() }
            val userFont = File(fontsDir, "custom_user_font.ttf").apply { writeBytes(byteArrayOf(1, 2, 3)) }
            val staleFont = File(fontsDir, "dextop_old.ttf").apply { writeBytes(byteArrayOf(4, 5)) }

            val payload = byteArrayOf(0, 1, 0, 0, 10, 20, 30)
            DesktopFontInstaller.syncSingleProfileDir(
                fontsDir = fontsDir,
                enabled = true,
                assetNames = listOf("dextop_arial.ttf"),
                openAsset = { ByteArrayInputStream(payload) }
            )

            val arial = File(fontsDir, "dextop_arial.ttf")
            assertTrue(arial.isFile)
            assertEquals(payload.size.toLong(), arial.length())
            assertFalse(staleFont.exists())
            assertTrue(userFont.exists())

            val origMtime = 1_700_000_000_000L
            arial.setLastModified(origMtime)
            DesktopFontInstaller.syncSingleProfileDir(
                fontsDir = fontsDir,
                enabled = true,
                assetNames = listOf("dextop_arial.ttf"),
                openAsset = { ByteArrayInputStream(payload) }
            )
            assertEquals(origMtime, arial.lastModified())

            DesktopFontInstaller.syncSingleProfileDir(
                fontsDir = fontsDir,
                enabled = false,
                assetNames = emptyList(),
                openAsset = { ByteArrayInputStream(ByteArray(0)) }
            )
            assertFalse(arial.exists())
            assertTrue(userFont.exists())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun fontsForPreset_returnsDistinctOsMatchedSubsets() {
        val allAssets = listOf(
            "dextop_arial.ttf",
            "dextop_bookman.ttf",
            "dextop_geneva.ttf",
            "dextop_helvetica.ttf",
            "dextop_lucida_sans_unicode.ttf",
            "dextop_monaco.ttf",
            "dextop_tahoma.ttf",
            "dextop_times_new_roman.ttf"
        )
        val winFonts = DesktopFontInstaller.fontsForPreset(IdentityProfilePreset.DESKTOP_WINDOWS_11, allAssets)
        val macFonts = DesktopFontInstaller.fontsForPreset(IdentityProfilePreset.DESKTOP_MACOS, allAssets)
        val linuxFonts = DesktopFontInstaller.fontsForPreset(IdentityProfilePreset.DESKTOP_LINUX_X64, allAssets)

        assertTrue("dextop_tahoma.ttf" in winFonts)
        assertFalse("dextop_monaco.ttf" in winFonts)
        assertFalse("dextop_geneva.ttf" in winFonts)

        assertTrue("dextop_monaco.ttf" in macFonts)
        assertTrue("dextop_geneva.ttf" in macFonts)
        assertFalse("dextop_tahoma.ttf" in macFonts)

        assertTrue("dextop_helvetica.ttf" in linuxFonts)
        assertFalse("dextop_monaco.ttf" in linuxFonts)
        assertFalse("dextop_tahoma.ttf" in linuxFonts)

        assertNotEquals(winFonts, macFonts)
        assertNotEquals(macFonts, linuxFonts)
    }
}
