package com.dextop.rust.adblock

import android.os.Build
import com.dextop.rust.BuildConfig
import com.dextop.rust.RustCore
import org.json.JSONObject
import java.security.SecureRandom
import java.util.Locale

/**
 * Coherent OS / Browser identity presets for Dextop's engine-level emulation.
 * Every preset keeps User-Agent, appVersion, platform, oscpu, WebGL vendor/renderer,
 * CPU concurrency, storage quota, and pointer/touch capabilities mutually consistent.
 */
enum class IdentityProfilePreset(
    val label: String,
    val shortLabel: String,
    val isDesktop: Boolean
) {
    NATIVE_STEALTH_LINUX("Native DeX Stealth (Linux)", "Native Linux", true),
    DESKTOP_WINDOWS_11("Windows 11 Desktop (Firefox)", "Windows 11", true),
    DESKTOP_MACOS("macOS Desktop (Firefox)", "macOS", true),
    DESKTOP_LINUX_X64("Linux x86_64 Desktop (Firefox)", "Linux x64", true);

    companion object {
        fun fromStored(raw: String?): IdentityProfilePreset =
            entries.firstOrNull { it.name.equals(raw, ignoreCase = true) } ?: NATIVE_STEALTH_LINUX
    }
}

enum class ScreenProfilePreset(
    val label: String,
    val width: Int,
    val height: Int,
    val dpr: Float
) {
    DEVICE_DEX("Device / DeX Auto", 0, 0, 0f),
    FHD_1080P("1920 × 1080 (1x)", 1920, 1080, 1.0f),
    QHD_1440P("2560 × 1440 (1x)", 2560, 1440, 1.0f),
    UHD_4K("3840 × 2160 (2x)", 3840, 2160, 2.0f),
    LAPTOP_1536("1536 × 864 (1x)", 1536, 864, 1.0f),
    LAPTOP_1440("1440 × 900 (1x)", 1440, 900, 1.0f),
    LAPTOP_1366("1366 × 768 (1x)", 1366, 768, 1.0f);

    companion object {
        fun fromStored(raw: String?): ScreenProfilePreset =
            entries.firstOrNull { it.name.equals(raw, ignoreCase = true) } ?: DEVICE_DEX
    }
}

enum class ColorSchemeOverride(
    val label: String,
    val geckoPrefValue: Int
) {
    SYSTEM("Follow System", 2),
    LIGHT("Light", 1),
    DARK("Dark", 0);

    companion object {
        fun fromStored(raw: String?): ColorSchemeOverride =
            entries.firstOrNull { it.name.equals(raw, ignoreCase = true) } ?: SYSTEM
    }
}

enum class WebRtcPolicy(val label: String) {
    PUBLIC_INTERFACE_ONLY("Public Interface Only (Recommended)"),
    DISABLE_NON_PROXIED_UDP("Force Proxy / Relay Only"),
    DEFAULT_OBFUSCATED("Default (mDNS Obfuscated)"),
    DISABLED("Disable WebRTC Completely");

    companion object {
        fun fromStored(raw: String?): WebRtcPolicy =
            entries.firstOrNull { it.name.equals(raw, ignoreCase = true) } ?: PUBLIC_INTERFACE_ONLY
    }
}

data class ResolvedDesktopIdentity(
    val preset: IdentityProfilePreset,
    val userAgent: String,
    val appVersion: String,
    val platform: String,
    val oscpu: String,
    val buildId: String,
    val webglVendor: String?,
    val webglRenderer: String?,
    val hardwareConcurrency: Int,
    val storageQuotaKb: Int,
    val maxTouchPoints: Int
)

sealed interface GeckoPrefValue {
    data class Str(val value: String) : GeckoPrefValue
    data class Bool(val value: Boolean) : GeckoPrefValue
    data class IntVal(val value: Int) : GeckoPrefValue
}

data class GeckoPrefSpec(
    val name: String,
    val value: GeckoPrefValue? // null means clearUserPref
)

data class FingerprintShieldConfig(
    val desktopMode: Boolean = true,
    val stealthModeEnabled: Boolean = true,
    val fingerprintingMode: FingerprintingMode = FingerprintingMode.STANDARD,
    val identityPreset: IdentityProfilePreset = IdentityProfilePreset.NATIVE_STEALTH_LINUX,
    val deterministicNoiseEnabled: Boolean = false,
    val profileSeed: String = "",
    val screenPreset: ScreenProfilePreset = ScreenProfilePreset.DEVICE_DEX,
    val colorSchemeOverride: ColorSchemeOverride = ColorSchemeOverride.SYSTEM,
    val webRtcPolicy: WebRtcPolicy = WebRtcPolicy.PUBLIC_INTERFACE_ONLY,
    val timezoneOverride: String = "",
    val localeOverride: String = "",
    val preventLanguageFingerprinting: Boolean = true,
    val spoofWebGlEnabled: Boolean = true,
    val webglRendererOverride: String = "",
    val spoofDeviceSpecsEnabled: Boolean = true,
    val hardwareConcurrencyOverride: Int = 0,
    val blockSensorsAndBattery: Boolean = true,
    val geolocationEnabled: Boolean = false,
    val geolocationLat: Double = 0.0,
    val geolocationLon: Double = 0.0,
    val geolocationAccuracyMeters: Double = 100.0,
    val proxyActive: Boolean = false,
    val customUserAgent: String = "",
    /** Current activity window width in dp (≈ CSS px); 0 = unknown. */
    val windowWidthDp: Int = 0
)

/**
 * Pure configuration engine mapping Dextop's 13-vector anti-fingerprinting settings
 * to coherent GeckoView 161 native C++ preferences, RFPTarget overrides, and deterministic seeds.
 */
object FingerprintProfileEngine {

    /**
     * Fallback buildID only when the GeckoView version string carries no
     * build timestamp. The spoofed UA advertises the current Firefox
     * version (e.g. rv:162.0); pairing it with a 2018 buildID is a glaring
     * incoherence that bot-risk engines (reCAPTCHA Enterprise / Firebase
     * AppCheck token exchange) can flag, scoring the token as invalid.
     */
    const val FIREFOX_STANDARD_BUILD_ID = "20181001000000"

    /**
     * Derives navigator.buildID from the GeckoView version string
     * ("162.0.20261204170453" -> "20261204170453", a YYYYMMDDHHMMSS
     * timestamp), keeping buildID coherent with the spoofed UA version.
     */
    fun resolveBuildIdFromGeckoViewVersion(
        geckoViewVersion: String = BuildConfig.GECKOVIEW_VERSION
    ): String {
        if (RustCore.available) {
            return RustCore.callString(
                "fingerprint.buildId",
                JSONObject().put("geckoViewVersion", geckoViewVersion),
                "result"
            )
        }
        return FIREFOX_STANDARD_BUILD_ID
    }
    const val DEFAULT_STORAGE_QUOTA_KB = 10_485_760 // 10 GiB standard desktop quota
    /** Minimum CSS viewport for desktop-mode pages; Gecko uses max(window width, this). */
    const val DESKTOP_VIEWPORT_WIDTH_PX = 1280

    /**
     * Effective `browser.viewport.desktopWidth` floor: the 1280px desktop
     * layout minimum capped at the current window width, so narrow
     * freeform (DeX) windows fit their layout instead of scaling a 1280px
     * layout down. Non-positive width (unknown window) keeps 1280.
     * Mirrors `fingerprint::desktop_viewport_width_px` in Rust core.
     */
    fun resolveDesktopViewportWidthPx(windowWidthDp: Int): Int =
        if (windowWidthDp <= 0) DESKTOP_VIEWPORT_WIDTH_PX
        else minOf(windowWidthDp, DESKTOP_VIEWPORT_WIDTH_PX)
    const val DESKTOP_POINTER_CAPABILITIES_FINE_HOVER = 6 // Fine (2) | Hover (4)
    const val POINTING_DEVICE_MOUSE = 1 // PointingDeviceKinds::Mouse

    val COMMON_TIMEZONES = listOf(
        "" to "System Default",
        "UTC" to "UTC (Coordinated Universal Time)",
        "America/New_York" to "America/New_York (ET)",
        "America/Chicago" to "America/Chicago (CT)",
        "America/Los_Angeles" to "America/Los_Angeles (PT)",
        "Europe/London" to "Europe/London (GMT/BST)",
        "Europe/Berlin" to "Europe/Berlin (CET)",
        "Asia/Jakarta" to "Asia/Jakarta (WIB)",
        "Asia/Singapore" to "Asia/Singapore (SGT)",
        "Asia/Tokyo" to "Asia/Tokyo (JST)"
    )

    val COMMON_LOCALES = listOf(
        "" to "System Default",
        "en-US" to "English (United States)",
        "en-GB" to "English (United Kingdom)",
        "id-ID" to "Indonesian (Indonesia)",
        "de-DE" to "German (Germany)",
        "fr-FR" to "French (France)",
        "ja-JP" to "Japanese (Japan)"
    )

    fun generateProfileSeed(): String {
        val bytes = ByteArray(16)
        SecureRandom().nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(Locale.ROOT, it) }
    }

    fun isValidSeed(seed: String?): Boolean {
        if (RustCore.available) {
            return RustCore.callBool(
                "fingerprint.isValidSeed",
                JSONObject().put("seed", seed ?: JSONObject.NULL)
            )
        }
        return false
    }

    fun normalizeTimezoneId(raw: String?): String {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return ""
        if (RustCore.available) {
            return RustCore.callString(
                "fingerprint.normalizeTimezone",
                JSONObject().put("raw", raw ?: JSONObject.NULL),
                "result"
            )
        }
        return ""
    }

    fun normalizeLocaleTag(raw: String?): String {
        if (RustCore.available) {
            return RustCore.callString(
                "fingerprint.normalizeLocale",
                JSONObject().put("raw", raw ?: JSONObject.NULL),
                "result"
            )
        }
        return ""
    }

    fun resolveEffectiveLocaleTag(
        config: FingerprintShieldConfig,
        systemLocaleTag: String = Locale.getDefault().toLanguageTag()
    ): String {
        if (RustCore.available) {
            return RustCore.callString(
                "fingerprint.effectiveLocale",
                JSONObject()
                    .put("mode", config.fingerprintingMode.name)
                    .put("localeOverride", config.localeOverride)
                    .put("systemTag", systemLocaleTag),
                "result"
            )
        }
        return "en-US"
    }

    fun resolveAcceptLanguageHeader(
        config: FingerprintShieldConfig,
        systemLocaleTag: String = Locale.getDefault().toLanguageTag()
    ): String {
        val tag = resolveEffectiveLocaleTag(config, systemLocaleTag)
        return AdblockRuleMatcher.buildReducedAcceptLanguage(
            tag,
            strictEnglishOnly = config.fingerprintingMode == FingerprintingMode.STRICT
        )
    }

    fun resolveIntlAcceptLanguagesPref(
        config: FingerprintShieldConfig,
        systemLocaleTag: String = Locale.getDefault().toLanguageTag()
    ): String {
        val tag = resolveEffectiveLocaleTag(config, systemLocaleTag)
        return AdblockRuleMatcher.buildIntlAcceptLanguagesPref(
            tag,
            strictEnglishOnly = config.fingerprintingMode == FingerprintingMode.STRICT
        )
    }

    fun resolveEffectivePreset(
        desktopMode: Boolean,
        stealthModeEnabled: Boolean,
        requestedPreset: IdentityProfilePreset,
        fingerprintingMode: FingerprintingMode = FingerprintingMode.STANDARD
    ): IdentityProfilePreset? {
        if (RustCore.available) {
            val result = RustCore.call(
                "fingerprint.effectivePreset",
                JSONObject()
                    .put("desktop", desktopMode)
                    .put("stealth", stealthModeEnabled)
                    .put("preset", requestedPreset.name)
                    .put("mode", fingerprintingMode.name)
            )
            if (result.isNull("preset")) return null
            return runCatching { IdentityProfilePreset.valueOf(result.optString("preset")) }
                .getOrDefault(requestedPreset)
                .takeIf {
                    !(desktopMode.not() || fingerprintingMode == FingerprintingMode.OFF)
                }
        }
        return null
    }

    fun resolveDesktopIdentity(
        desktopMode: Boolean,
        stealthModeEnabled: Boolean,
        requestedPreset: IdentityProfilePreset = IdentityProfilePreset.NATIVE_STEALTH_LINUX,
        firefoxVersion: String = BuildConfig.FIREFOX_VERSION,
        primaryAbi: String = Build.SUPPORTED_ABIS?.firstOrNull().orEmpty(),
        fingerprintingMode: FingerprintingMode = FingerprintingMode.STANDARD,
        customUserAgent: String = ""
    ): ResolvedDesktopIdentity? {
        if (RustCore.available) {
            val result = RustCore.call(
                "fingerprint.identity",
                JSONObject()
                    .put("desktop", desktopMode)
                    .put("stealth", stealthModeEnabled)
                    .put("preset", requestedPreset.name)
                    .put("firefoxVersion", firefoxVersion)
                    .put("geckoViewVersion", BuildConfig.GECKOVIEW_VERSION)
                    .put("mode", fingerprintingMode.name)
                    .put("customUserAgent", customUserAgent)
            )
            if (result.isNull("identity")) return null
            val id = result.getJSONObject("identity")
            return ResolvedDesktopIdentity(
                preset = runCatching { IdentityProfilePreset.valueOf(id.optString("preset")) }
                    .getOrDefault(requestedPreset),
                userAgent = id.optString("userAgent"),
                appVersion = id.optString("appVersion"),
                platform = id.optString("platform"),
                oscpu = id.optString("oscpu"),
                buildId = id.optString("buildId"),
                webglVendor = if (id.isNull("webglVendor")) null else id.optString("webglVendor"),
                webglRenderer = if (id.isNull("webglRenderer")) null else id.optString("webglRenderer"),
                hardwareConcurrency = id.optInt("hardwareConcurrency"),
                storageQuotaKb = id.optInt("storageQuotaKb"),
                maxTouchPoints = id.optInt("maxTouchPoints")
            )
        }
        return null
    }

    /**
     * Computes Gecko 161 native C++ RFPTarget override string.
     * In STANDARD (Zero-Tamper Native), returns empty string because Baseline/FPP targets are off
     * and native identity/network/WebRTC/GPU prefs handle coherence without modifying DOM outputs.
     * In NATIVE_HARDENED, turns on Gecko's C++ randomization/hardening targets without touching UTC/theme.
     * In STRICT, enables Tor-style full RFP targets except color scheme.
     */
    fun buildRfpOverrides(mode: FingerprintingMode): String {
        if (RustCore.available) {
            return RustCore.callString(
                "fingerprint.rfpOverrides",
                JSONObject().put("mode", mode.name),
                "result"
            )
        }
        return ""
    }

    /**
     * Produces the complete set of native Gecko C++ preferences for all 13 categories.
     * Every preference in this list has been verified to exist in GeckoView 161 libxul.so.
     */
    fun buildNativeGeckoPrefs(
        config: FingerprintShieldConfig,
        firefoxVersion: String = BuildConfig.FIREFOX_VERSION,
        primaryAbi: String = Build.SUPPORTED_ABIS?.firstOrNull().orEmpty(),
        systemLocaleTag: String = Locale.getDefault().toLanguageTag()
    ): List<GeckoPrefSpec> {
        if (RustCore.available) {
            val cfgJson = JSONObject()
                .put("desktopMode", config.desktopMode)
                .put("stealthModeEnabled", config.stealthModeEnabled)
                .put("fingerprintingMode", config.fingerprintingMode.name)
                .put("identityPreset", config.identityPreset.name)
                .put("screenPreset", config.screenPreset.name)
                .put("colorSchemeOverride", config.colorSchemeOverride.name)
                .put("webRtcPolicy", config.webRtcPolicy.name)
                .put("localeOverride", config.localeOverride)
                .put("preventLanguageFingerprinting", config.preventLanguageFingerprinting)
                .put("spoofWebGlEnabled", config.spoofWebGlEnabled)
                .put("webglRendererOverride", config.webglRendererOverride)
                .put("spoofDeviceSpecsEnabled", config.spoofDeviceSpecsEnabled)
                .put("hardwareConcurrencyOverride", config.hardwareConcurrencyOverride)
                .put("blockSensorsAndBattery", config.blockSensorsAndBattery)
                .put(
                    "geolocationEnabled",
                    config.geolocationEnabled && !config.geolocationLat.isNaN() && !config.geolocationLon.isNaN()
                )
                .put("geolocationLat", if (config.geolocationLat.isNaN()) 0.0 else config.geolocationLat)
                .put("geolocationLon", if (config.geolocationLon.isNaN()) 0.0 else config.geolocationLon)
                .put("geolocationAccuracyMeters", config.geolocationAccuracyMeters)
                .put("proxyActive", config.proxyActive)
                .put("customUserAgent", config.customUserAgent)
                .put("windowWidthDp", config.windowWidthDp)
            val arr = RustCore.call(
                "fingerprint.nativePrefs",
                JSONObject()
                    .put("config", cfgJson)
                    .put("firefoxVersion", firefoxVersion)
                    .put("geckoViewVersion", BuildConfig.GECKOVIEW_VERSION)
                    .put("systemTag", systemLocaleTag)
            ).optJSONArray("prefs") ?: org.json.JSONArray()
            return List(arr.length()) { idx ->
                val entry = arr.getJSONObject(idx)
                val value = if (entry.isNull("value")) null else entry.getJSONObject("value")
                GeckoPrefSpec(
                    name = entry.optString("name"),
                    value = value?.let { v ->
                        when (v.optString("t")) {
                            "s" -> GeckoPrefValue.Str(v.optString("v"))
                            "b" -> GeckoPrefValue.Bool(v.optBoolean("v"))
                            else -> GeckoPrefValue.IntVal(v.optInt("v"))
                        }
                    }
                )
            }
        }
        return emptyList()
    }
}
