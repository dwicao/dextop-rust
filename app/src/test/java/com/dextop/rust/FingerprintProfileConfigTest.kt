package com.dextop.rust

import com.dextop.rust.adblock.ColorSchemeOverride
import com.dextop.rust.adblock.FingerprintProfileEngine
import com.dextop.rust.adblock.FingerprintShieldConfig
import com.dextop.rust.adblock.FingerprintingMode
import com.dextop.rust.adblock.GeckoPrefValue
import com.dextop.rust.adblock.IdentityProfilePreset
import com.dextop.rust.adblock.ScreenProfilePreset
import com.dextop.rust.adblock.WebRtcPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FingerprintProfileConfigTest {

    @Test
    fun resolveBuildId_derivesTimestampFromGeckoViewVersion() {
        assertEquals(
            "20261204170453",
            FingerprintProfileEngine.resolveBuildIdFromGeckoViewVersion("162.0.20261204170453")
        )
        assertEquals(
            "20181001000000",
            FingerprintProfileEngine.resolveBuildIdFromGeckoViewVersion("162.0")
        )
        assertEquals(
            FingerprintProfileEngine.FIREFOX_STANDARD_BUILD_ID,
            FingerprintProfileEngine.resolveBuildIdFromGeckoViewVersion("garbage")
        )
        // The default (actual) build must be a plausible current buildID,
        // never the 2018 legacy fallback paired with today's UA version.
        val actual = FingerprintProfileEngine.resolveBuildIdFromGeckoViewVersion()
        assertTrue(actual.length == 14 && actual.all { it.isDigit() })
        assertNotEquals("20181001000000", actual)
    }

    @Test
    fun resolveDesktopIdentity_maintainsCrossApiCoherencePerPreset() {
        val win = FingerprintProfileEngine.resolveDesktopIdentity(
            desktopMode = true,
            stealthModeEnabled = true,
            requestedPreset = IdentityProfilePreset.DESKTOP_WINDOWS_11,
            firefoxVersion = "161.0",
            primaryAbi = "arm64-v8a"
        )!!
        assertEquals("Win32", win.platform)
        assertEquals("5.0 (Windows)", win.appVersion)
        assertEquals("Windows NT 10.0; Win64; x64", win.oscpu)
        assertTrue(win.userAgent.contains("Windows NT 10.0; Win64; x64; rv:161.0"))
        assertEquals("Mozilla", win.webglVendor)
        assertTrue(win.webglRenderer!!.contains("Direct3D11"))
        assertEquals(0, win.maxTouchPoints)

        val mac = FingerprintProfileEngine.resolveDesktopIdentity(
            desktopMode = true,
            stealthModeEnabled = true,
            requestedPreset = IdentityProfilePreset.DESKTOP_MACOS,
            firefoxVersion = "161.0",
            primaryAbi = "arm64-v8a"
        )!!
        assertEquals("MacIntel", mac.platform)
        assertEquals("5.0 (Macintosh)", mac.appVersion)
        assertEquals("Intel Mac OS X 10.15", mac.oscpu)
        assertEquals("Mozilla", mac.webglVendor)

        val linux = FingerprintProfileEngine.resolveDesktopIdentity(
            desktopMode = true,
            stealthModeEnabled = true,
            requestedPreset = IdentityProfilePreset.NATIVE_STEALTH_LINUX,
            firefoxVersion = "161.0",
            primaryAbi = "arm64-v8a"
        )!!
        // NATIVE_STEALTH_LINUX enforces a coherent x86_64 Linux + Mesa Intel C++ identity
        // across both window and Dedicated WebWorkers (avoiding GeckoView USER_AGENT_MODE_DESKTOP leaks).
        assertEquals("Linux x86_64", linux.platform)
        assertEquals("5.0 (X11)", linux.appVersion)
        assertEquals("Linux x86_64", linux.oscpu)
        assertEquals("Mozilla", linux.webglVendor)

        val linuxX64 = FingerprintProfileEngine.resolveDesktopIdentity(
            desktopMode = true,
            stealthModeEnabled = true,
            requestedPreset = IdentityProfilePreset.DESKTOP_LINUX_X64,
            firefoxVersion = "161.0",
            primaryAbi = "arm64-v8a"
        )!!
        assertEquals("Linux x86_64", linuxX64.platform)
        assertEquals("5.0 (X11)", linuxX64.appVersion)
        assertEquals("Mozilla", linuxX64.webglVendor)

        assertNull(
            FingerprintProfileEngine.resolveDesktopIdentity(
                desktopMode = true,
                stealthModeEnabled = true,
                requestedPreset = IdentityProfilePreset.DESKTOP_WINDOWS_11,
                firefoxVersion = "161.0",
                primaryAbi = "arm64-v8a",
                fingerprintingMode = FingerprintingMode.OFF
            )
        )
    }

    @Test
    fun buildNativeGeckoPrefs_alignsAll13VectorsWithoutContradictions() {
        val cfg = FingerprintShieldConfig(
            desktopMode = true,
            stealthModeEnabled = true,
            fingerprintingMode = FingerprintingMode.STANDARD,
            identityPreset = IdentityProfilePreset.DESKTOP_WINDOWS_11,
            screenPreset = ScreenProfilePreset.FHD_1080P,
            colorSchemeOverride = ColorSchemeOverride.DARK,
            webRtcPolicy = WebRtcPolicy.DISABLE_NON_PROXIED_UDP,
            localeOverride = "en-US",
            spoofWebGlEnabled = true,
            spoofDeviceSpecsEnabled = true,
            blockSensorsAndBattery = true
        )
        val prefs = FingerprintProfileEngine.buildNativeGeckoPrefs(
            config = cfg,
            firefoxVersion = "161.0",
            primaryAbi = "arm64-v8a",
            systemLocaleTag = "id-ID"
        ).associate { it.name to it.value }

        assertEquals(GeckoPrefValue.Str("Win32"), prefs["general.platform.override"])
        assertEquals(GeckoPrefValue.Str("5.0 (Windows)"), prefs["general.appversion.override"])
        assertEquals(
            GeckoPrefValue.Str(FingerprintProfileEngine.resolveBuildIdFromGeckoViewVersion()),
            prefs["general.buildID.override"]
        )
        assertEquals(GeckoPrefValue.Str("Mozilla"), prefs["webgl.override-unmasked-vendor"])
        assertEquals(GeckoPrefValue.Bool(true), prefs["webgl.sanitize-unmasked-renderer"])
        assertEquals(GeckoPrefValue.IntVal(0), prefs["dom.maxtouchpoints.testing.value"])
        assertEquals(GeckoPrefValue.IntVal(0), prefs["dom.w3c_touch_events.enabled"])
        assertEquals(GeckoPrefValue.Bool(false), prefs["dom.w3c_touch_events.legacy_apis.enabled"])
        assertEquals(GeckoPrefValue.IntVal(6), prefs["ui.primaryPointerCapabilities"])
        assertEquals(GeckoPrefValue.IntVal(6), prefs["ui.allPointerCapabilities"])
        assertEquals(GeckoPrefValue.IntVal(0), prefs["ui.touchDeviceSupportPresent"])
        assertEquals(GeckoPrefValue.IntVal(1), prefs["ui.pointingDeviceKinds"])
        assertEquals(GeckoPrefValue.Bool(false), prefs["media.webspeech.synth.enabled"])
        assertEquals(GeckoPrefValue.Bool(false), prefs["dom.netinfo.enabled"])
        assertEquals(GeckoPrefValue.Bool(false), prefs["dom.battery.enabled"])
        assertEquals(GeckoPrefValue.Bool(false), prefs["device.sensors.enabled"])
        assertEquals(GeckoPrefValue.IntVal(8), prefs["dom.maxHardwareConcurrency"])
        assertEquals(
            GeckoPrefValue.IntVal(FingerprintProfileEngine.DEFAULT_STORAGE_QUOTA_KB),
            prefs["dom.quotaManager.temporaryStorage.fixedLimit"]
        )
        assertEquals(GeckoPrefValue.Bool(true), prefs["media.peerconnection.ice.proxy_only"])
        assertEquals(GeckoPrefValue.IntVal(0), prefs["layout.css.prefers-color-scheme.content-override"])
        assertNull(prefs["layout.css.devPixelsPerPx"])
        assertEquals(
            GeckoPrefValue.IntVal(FingerprintProfileEngine.DESKTOP_VIEWPORT_WIDTH_PX),
            prefs["browser.viewport.desktopWidth"]
        )
        assertEquals(GeckoPrefValue.Str("en-US, en"), prefs["intl.accept_languages"])
        assertEquals(GeckoPrefValue.Str("en-US"), prefs["intl.locale.requested"])
        assertEquals(GeckoPrefValue.IntVal(2), prefs["network.http.referer.XOriginTrimmingPolicy"])
        assertNull(prefs["dom.gamepad.enabled"])
    }

    @Test
    fun resolveDesktopViewportWidthPx_capsFloorAtWindowWidth() {
        // Unknown window keeps the classic desktop-layout floor.
        assertEquals(1280, FingerprintProfileEngine.resolveDesktopViewportWidthPx(0))
        assertEquals(1280, FingerprintProfileEngine.resolveDesktopViewportWidthPx(-5))
        // Narrow windows cap the floor so the layout fits the window.
        assertEquals(360, FingerprintProfileEngine.resolveDesktopViewportWidthPx(360))
        assertEquals(768, FingerprintProfileEngine.resolveDesktopViewportWidthPx(768))
        // Wide windows keep the 1280px minimum desktop layout.
        assertEquals(1280, FingerprintProfileEngine.resolveDesktopViewportWidthPx(1280))
        assertEquals(1280, FingerprintProfileEngine.resolveDesktopViewportWidthPx(1920))
    }

    @Test
    fun buildNativeGeckoPrefs_keepsNativeStealthZeroTamperAndOffClean() {
        val stealthStandard = FingerprintShieldConfig(
            desktopMode = true,
            stealthModeEnabled = true,
            fingerprintingMode = FingerprintingMode.STANDARD,
            identityPreset = IdentityProfilePreset.NATIVE_STEALTH_LINUX
        )
        val stealthPrefs = FingerprintProfileEngine.buildNativeGeckoPrefs(
            config = stealthStandard,
            firefoxVersion = "161.0",
            primaryAbi = "arm64-v8a",
            systemLocaleTag = "en-US"
        ).associate { it.name to it.value }

        assertEquals(GeckoPrefValue.Str("Linux x86_64"), stealthPrefs["general.platform.override"])
        assertEquals(GeckoPrefValue.Str("Linux x86_64"), stealthPrefs["general.oscpu.override"])
        assertEquals(GeckoPrefValue.Str("Mozilla"), stealthPrefs["webgl.override-unmasked-vendor"])
        assertEquals(GeckoPrefValue.Bool(true), stealthPrefs["webgl.sanitize-unmasked-renderer"])
        assertEquals(GeckoPrefValue.IntVal(0), stealthPrefs["dom.maxtouchpoints.testing.value"])
        assertEquals(GeckoPrefValue.IntVal(0), stealthPrefs["dom.w3c_touch_events.enabled"])
        assertEquals(GeckoPrefValue.Bool(false), stealthPrefs["dom.w3c_touch_events.legacy_apis.enabled"])
        assertEquals(GeckoPrefValue.IntVal(6), stealthPrefs["ui.primaryPointerCapabilities"])
        assertEquals(GeckoPrefValue.IntVal(6), stealthPrefs["ui.allPointerCapabilities"])
        assertEquals(GeckoPrefValue.IntVal(0), stealthPrefs["ui.touchDeviceSupportPresent"])
        assertEquals(GeckoPrefValue.IntVal(1), stealthPrefs["ui.pointingDeviceKinds"])
        assertEquals(GeckoPrefValue.Bool(false), stealthPrefs["media.webspeech.synth.enabled"])
        assertEquals(GeckoPrefValue.IntVal(8), stealthPrefs["dom.maxHardwareConcurrency"])
        assertEquals(
            GeckoPrefValue.IntVal(FingerprintProfileEngine.DEFAULT_STORAGE_QUOTA_KB),
            stealthPrefs["dom.quotaManager.temporaryStorage.fixedLimit"]
        )
        assertNull(stealthPrefs["dom.gamepad.enabled"])

        val fpOff = FingerprintShieldConfig(
            desktopMode = true,
            stealthModeEnabled = true,
            fingerprintingMode = FingerprintingMode.OFF,
            identityPreset = IdentityProfilePreset.DESKTOP_WINDOWS_11
        )
        val offPrefs = FingerprintProfileEngine.buildNativeGeckoPrefs(
            config = fpOff,
            firefoxVersion = "161.0",
            primaryAbi = "arm64-v8a",
            systemLocaleTag = "en-US"
        ).associate { it.name to it.value }

        assertNull(offPrefs["general.useragent.override"])
        assertNull(offPrefs["general.appversion.override"])
        assertNull(offPrefs["general.platform.override"])
        assertNull(offPrefs["general.oscpu.override"])
        assertNull(offPrefs["general.buildID.override"])
        assertNull(offPrefs["general.useragent.compatMode.firefox"])
        // Desktop-mode viewport widening is layout policy, not fingerprinting: it must
        // stay active when the fingerprint shield is off.
        assertEquals(
            GeckoPrefValue.IntVal(FingerprintProfileEngine.DESKTOP_VIEWPORT_WIDTH_PX),
            offPrefs["browser.viewport.desktopWidth"]
        )
        assertNull(offPrefs["dom.maxHardwareConcurrency"])
        assertNull(offPrefs["dom.quotaManager.temporaryStorage.fixedLimit"])
        assertNull(offPrefs["dom.netinfo.enabled"])
        assertNull(offPrefs["dom.battery.enabled"])
        assertNull(offPrefs["device.sensors.enabled"])
        assertNull(offPrefs["dom.gamepad.enabled"])
        assertNull(offPrefs["dom.maxtouchpoints.testing.value"])
        assertNull(offPrefs["dom.w3c_touch_events.enabled"])
        assertNull(offPrefs["dom.w3c_touch_events.legacy_apis.enabled"])
        assertNull(offPrefs["ui.primaryPointerCapabilities"])
        assertNull(offPrefs["ui.allPointerCapabilities"])
        assertNull(offPrefs["ui.touchDeviceSupportPresent"])
        assertNull(offPrefs["ui.pointingDeviceKinds"])
        assertNull(offPrefs["media.webspeech.synth.enabled"])
        assertNull(offPrefs["webgl.sanitize-unmasked-renderer"])
        assertNull(offPrefs["media.peerconnection.enabled"])
        assertNull(offPrefs["media.peerconnection.ice.default_address_only"])
        assertNull(offPrefs["intl.accept_languages"])
        assertNull(offPrefs["browser.send_pings"])
        assertNull(offPrefs["network.http.referer.XOriginTrimmingPolicy"])
        assertNull(offPrefs["dom.security.https_only_mode_pbm"])

        val mobileStandard = FingerprintShieldConfig(
            desktopMode = false,
            stealthModeEnabled = true,
            fingerprintingMode = FingerprintingMode.STANDARD,
            identityPreset = IdentityProfilePreset.NATIVE_STEALTH_LINUX
        )
        val mobilePrefs = FingerprintProfileEngine.buildNativeGeckoPrefs(
            config = mobileStandard,
            firefoxVersion = "161.0",
            primaryAbi = "arm64-v8a",
            systemLocaleTag = "en-US"
        ).associate { it.name to it.value }

        assertNull(mobilePrefs["dom.maxtouchpoints.testing.value"])
        assertNull(mobilePrefs["dom.w3c_touch_events.enabled"])
        assertNull(mobilePrefs["dom.w3c_touch_events.legacy_apis.enabled"])
        assertNull(mobilePrefs["ui.primaryPointerCapabilities"])
        assertNull(mobilePrefs["ui.allPointerCapabilities"])
        assertNull(mobilePrefs["ui.touchDeviceSupportPresent"])
        assertNull(mobilePrefs["ui.pointingDeviceKinds"])
        assertNull(mobilePrefs["media.webspeech.synth.enabled"])
    }

    @Test
    fun buildRfpOverrides_matchesProtectionTiers() {
        assertEquals("", FingerprintProfileEngine.buildRfpOverrides(FingerprintingMode.OFF))
        assertEquals("", FingerprintProfileEngine.buildRfpOverrides(FingerprintingMode.STANDARD))

        val hardened = FingerprintProfileEngine.buildRfpOverrides(FingerprintingMode.NATIVE_HARDENED)
        assertTrue(hardened.contains("+CanvasRandomization"))
        assertTrue(hardened.contains("+EfficientCanvasRandomization"))
        assertTrue(hardened.contains("+AudioContext"))
        assertTrue(hardened.contains("+WebGPULimits"))
        assertTrue(hardened.contains("+DiskStorageLimit"))
        assertTrue(hardened.contains("+MediaDevices"))
        assertTrue(hardened.contains("-CSSPrefersColorScheme"))
        assertTrue(hardened.contains("-JSDateTimeUTC"))

        val strict = FingerprintProfileEngine.buildRfpOverrides(FingerprintingMode.STRICT)
        assertEquals("+AllTargets,-CSSPrefersColorScheme", strict)
    }

    @Test
    fun seedAndRegionHelpers_validateAndNormalizeInputs() {
        val s1 = FingerprintProfileEngine.generateProfileSeed()
        val s2 = FingerprintProfileEngine.generateProfileSeed()
        assertEquals(32, s1.length)
        assertTrue(FingerprintProfileEngine.isValidSeed(s1))
        assertNotEquals(s1, s2)
        assertFalse(FingerprintProfileEngine.isValidSeed("bad-seed"))

        assertEquals("America/New_York", FingerprintProfileEngine.normalizeTimezoneId("america/new_york"))
        assertEquals("", FingerprintProfileEngine.normalizeTimezoneId("Invalid/Zone"))

        assertEquals("en-US", FingerprintProfileEngine.normalizeLocaleTag("en_us"))
        assertEquals("id-ID", FingerprintProfileEngine.normalizeLocaleTag("id-id"))
        assertEquals("", FingerprintProfileEngine.normalizeLocaleTag("12345"))
    }
}
