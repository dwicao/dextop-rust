package com.dextop.rust

import com.dextop.rust.data.BrowserRepository
import com.dextop.rust.dex.DesktopModePreference
import com.dextop.rust.dex.DexEnvironment
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DexEnvironmentAndDefaultModeTest {

    @Test
    fun desktopModeMigration_defaultsAndUpgradesAutoToAlwaysDesktop() {
        // Fresh install: no saved preference -> ALWAYS_DESKTOP
        assertEquals(
            DesktopModePreference.ALWAYS_DESKTOP,
            BrowserRepository.resolveDesktopModeMigration(storedRaw = null, alreadyMigrated = false)
        )
        // Updating from legacy AUTO_DEX default -> upgrades once to ALWAYS_DESKTOP
        assertEquals(
            DesktopModePreference.ALWAYS_DESKTOP,
            BrowserRepository.resolveDesktopModeMigration(
                storedRaw = DesktopModePreference.AUTO_DEX.name,
                alreadyMigrated = false
            )
        )
        // Existing explicit MOBILE preference before update -> preserved
        assertEquals(
            DesktopModePreference.MOBILE,
            BrowserRepository.resolveDesktopModeMigration(
                storedRaw = DesktopModePreference.MOBILE.name,
                alreadyMigrated = false
            )
        )
        // User explicitly chooses AUTO_DEX after migration -> respected
        assertEquals(
            DesktopModePreference.AUTO_DEX,
            BrowserRepository.resolveDesktopModeMigration(
                storedRaw = DesktopModePreference.AUTO_DEX.name,
                alreadyMigrated = true
            )
        )
    }

    @Test
    fun computeState_alwaysDesktopStaysDesktopOnCompactPhone() {
        val state = DexEnvironment.computeState(
            samsungDex = false,
            deskUiMode = false,
            hasExternalDisplay = false,
            hasHardwareInput = false,
            inDesktopWindow = false,
            screenWidthDp = 384,
            preference = DesktopModePreference.ALWAYS_DESKTOP
        )
        assertTrue(state.effectiveDesktopLayout)
        assertTrue(state.effectiveDesktopUserAgent)
    }

    @Test
    fun computeState_autoDexRecognizesDesktopWindowingAndHardwareInput() {
        val captionBarWindow = DexEnvironment.computeState(
            samsungDex = false,
            deskUiMode = false,
            hasExternalDisplay = false,
            hasHardwareInput = false,
            inDesktopWindow = true,
            screenWidthDp = 520,
            preference = DesktopModePreference.AUTO_DEX
        )
        assertTrue(captionBarWindow.effectiveDesktopLayout)
        assertTrue(captionBarWindow.effectiveDesktopUserAgent)
        assertTrue(captionBarWindow.isDeskUiMode)

        val mouseAttached = DexEnvironment.computeState(
            samsungDex = false,
            deskUiMode = false,
            hasExternalDisplay = false,
            hasHardwareInput = true,
            inDesktopWindow = false,
            screenWidthDp = 412,
            preference = DesktopModePreference.AUTO_DEX
        )
        assertTrue(mouseAttached.effectiveDesktopLayout)
        assertTrue(mouseAttached.effectiveDesktopUserAgent)

        val narrowTouchPhone = DexEnvironment.computeState(
            samsungDex = false,
            deskUiMode = false,
            hasExternalDisplay = false,
            hasHardwareInput = false,
            inDesktopWindow = false,
            screenWidthDp = 412,
            preference = DesktopModePreference.AUTO_DEX
        )
        assertFalse(narrowTouchPhone.effectiveDesktopLayout)
        assertFalse(narrowTouchPhone.effectiveDesktopUserAgent)

        val forcedMobile = DexEnvironment.computeState(
            samsungDex = true,
            deskUiMode = true,
            hasExternalDisplay = true,
            hasHardwareInput = true,
            inDesktopWindow = true,
            screenWidthDp = 1920,
            preference = DesktopModePreference.MOBILE
        )
        assertFalse(forcedMobile.effectiveDesktopLayout)
        assertFalse(forcedMobile.effectiveDesktopUserAgent)
    }

    @Test
    fun updateHeal_onlyWhenVersionChanged() {
        // Fresh install: no recorded version -> no heal reload needed (tabs open fresh).
        assertFalse(
            BrowserRepository.resolveUpdateHealNeeded(lastSeenVersionCode = null, currentVersionCode = 49)
        )
        // Same version cold start -> no heal.
        assertFalse(
            BrowserRepository.resolveUpdateHealNeeded(lastSeenVersionCode = 49, currentVersionCode = 49)
        )
        // APK updated (or downgraded) -> one-time desktop heal reload on next start.
        assertTrue(
            BrowserRepository.resolveUpdateHealNeeded(lastSeenVersionCode = 48, currentVersionCode = 49)
        )
        assertTrue(
            BrowserRepository.resolveUpdateHealNeeded(lastSeenVersionCode = 50, currentVersionCode = 49)
        )
    }
}
