package com.dextop.rust.dex

import com.dextop.rust.data.BrowserRepository
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DesktopModePreferenceTest {

    private fun compute(
        preference: DesktopModePreference,
        samsungDex: Boolean = false,
        deskUiMode: Boolean = false,
        hasExternalDisplay: Boolean = false,
        hasHardwareInput: Boolean = false,
        inDesktopWindow: Boolean = false,
        screenWidthDp: Int = 320
    ) = DexEnvironment.computeState(
        samsungDex = samsungDex,
        deskUiMode = deskUiMode,
        hasExternalDisplay = hasExternalDisplay,
        hasHardwareInput = hasHardwareInput,
        inDesktopWindow = inDesktopWindow,
        screenWidthDp = screenWidthDp,
        preference = preference
    )

    @Test
    fun computeState_alwaysDesktopWinsInPhoneSizedNonDexEnvironment() {
        val state = compute(DesktopModePreference.ALWAYS_DESKTOP)
        assertTrue(state.effectiveDesktopUserAgent)
        assertTrue(state.effectiveDesktopLayout)
    }

    @Test
    fun computeState_mobileWinsEvenInDexWideEnvironment() {
        val state = compute(
            preference = DesktopModePreference.MOBILE,
            samsungDex = true,
            hasExternalDisplay = true,
            hasHardwareInput = true,
            screenWidthDp = 1920
        )
        assertFalse(state.effectiveDesktopUserAgent)
        assertFalse(state.effectiveDesktopLayout)
    }

    @Test
    fun computeState_autoDexFollowsEnvironment() {
        assertTrue(
            compute(
                DesktopModePreference.AUTO_DEX,
                hasExternalDisplay = true
            ).effectiveDesktopUserAgent
        )
        assertTrue(
            compute(
                DesktopModePreference.AUTO_DEX,
                screenWidthDp = 1600
            ).effectiveDesktopUserAgent
        )
        assertFalse(compute(DesktopModePreference.AUTO_DEX).effectiveDesktopUserAgent)
    }

    @Test
    fun migration_preservesStoredChoiceOnceMigrated() {
        // The reported scenario: Always Desktop stored, app updates, choice must survive.
        assertEquals(
            DesktopModePreference.ALWAYS_DESKTOP,
            BrowserRepository.resolveDesktopModeMigration("ALWAYS_DESKTOP", alreadyMigrated = true)
        )
        assertEquals(
            DesktopModePreference.MOBILE,
            BrowserRepository.resolveDesktopModeMigration("MOBILE", alreadyMigrated = true)
        )
        assertEquals(
            DesktopModePreference.AUTO_DEX,
            BrowserRepository.resolveDesktopModeMigration("AUTO_DEX", alreadyMigrated = true)
        )
        assertEquals(
            DesktopModePreference.ALWAYS_DESKTOP,
            BrowserRepository.resolveDesktopModeMigration(null, alreadyMigrated = true)
        )
    }

    @Test
    fun migration_oneTimeUpgradeDefaultsAutoToAlwaysButKeepsMobile() {
        assertEquals(
            DesktopModePreference.ALWAYS_DESKTOP,
            BrowserRepository.resolveDesktopModeMigration("AUTO_DEX", alreadyMigrated = false)
        )
        assertEquals(
            DesktopModePreference.MOBILE,
            BrowserRepository.resolveDesktopModeMigration("MOBILE", alreadyMigrated = false)
        )
        assertEquals(
            DesktopModePreference.ALWAYS_DESKTOP,
            BrowserRepository.resolveDesktopModeMigration(null, alreadyMigrated = false)
        )
    }

    @Test
    fun shouldUseBottomOmnibox_manualToggleOverridesDesktopClassification() {
        // The reported phone case: ALWAYS_DESKTOP classification, but the
        // user forced Bottom Navigation on — bottom mode must win.
        assertTrue(
            DexEnvironment.shouldUseBottomOmnibox(
                forced = true,
                hideAllChrome = false,
                isInCaptionBarMode = false,
                effectiveDesktopLayout = true,
                isPortrait = true,
            )
        )
        // Forced also sticks in landscape (manual choice, not rotation-based).
        assertTrue(
            DexEnvironment.shouldUseBottomOmnibox(
                forced = true,
                hideAllChrome = false,
                isInCaptionBarMode = false,
                effectiveDesktopLayout = true,
                isPortrait = false,
            )
        )
        // Guards still win over the toggle.
        assertFalse(
            DexEnvironment.shouldUseBottomOmnibox(
                forced = true,
                hideAllChrome = true,
                isInCaptionBarMode = false,
                effectiveDesktopLayout = false,
                isPortrait = true,
            )
        )
        assertFalse(
            DexEnvironment.shouldUseBottomOmnibox(
                forced = true,
                hideAllChrome = false,
                isInCaptionBarMode = true,
                effectiveDesktopLayout = true,
                isPortrait = true,
            )
        )
        // Automatic rule unchanged when the toggle is off.
        assertTrue(
            DexEnvironment.shouldUseBottomOmnibox(
                forced = false,
                hideAllChrome = false,
                isInCaptionBarMode = false,
                effectiveDesktopLayout = false,
                isPortrait = true,
            )
        )
        assertFalse(
            DexEnvironment.shouldUseBottomOmnibox(
                forced = false,
                hideAllChrome = false,
                isInCaptionBarMode = false,
                effectiveDesktopLayout = true,
                isPortrait = true,
            )
        )
        assertFalse(
            DexEnvironment.shouldUseBottomOmnibox(
                forced = false,
                hideAllChrome = false,
                isInCaptionBarMode = false,
                effectiveDesktopLayout = false,
                isPortrait = false,
            )
        )
    }
}
