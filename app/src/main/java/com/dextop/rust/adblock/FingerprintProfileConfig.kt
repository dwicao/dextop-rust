package com.dextop.rust.adblock

import android.os.Build
import com.dextop.rust.BuildConfig
import com.dextop.rust.RustCore
import org.json.JSONObject
import java.security.SecureRandom
import java.util.Locale
import java.util.TimeZone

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
    val customUserAgent: String = ""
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
        val timestamp = geckoViewVersion.substringAfterLast('.', "").trim()
        return if (timestamp.length == 14 && timestamp.all { it.isDigit() }) {
            timestamp
        } else {
            FIREFOX_STANDARD_BUILD_ID
        }
    }
    const val DEFAULT_STORAGE_QUOTA_KB = 10_485_760 // 10 GiB standard desktop quota
    /** Minimum CSS viewport for desktop-mode pages; Gecko uses max(window width, this). */
    const val DESKTOP_VIEWPORT_WIDTH_PX = 1280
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
        return !seed.isNullOrBlank() && seed.length >= 16 && seed.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }
    }

    fun normalizeTimezoneId(raw: String?): String {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return ""
        if (RustCore.available) {
            return RustCore.callString(
                "fingerprint.normalizeTimezone",
                JSONObject()
                    .put("raw", raw ?: JSONObject.NULL)
                    .put("available", org.json.JSONArray(TimeZone.getAvailableIDs().toList())),
                "result"
            )
        }
        val available = TimeZone.getAvailableIDs()
        return available.firstOrNull { it.equals(trimmed, ignoreCase = true) } ?: ""
    }

    fun normalizeLocaleTag(raw: String?): String {
        if (RustCore.available) {
            return RustCore.callString(
                "fingerprint.normalizeLocale",
                JSONObject().put("raw", raw ?: JSONObject.NULL),
                "result"
            )
        }
        val trimmed = raw?.trim()?.replace('_', '-').orEmpty()
        if (trimmed.isEmpty()) return ""
        val parts = trimmed.split('-').filter { it.isNotEmpty() }
        if (parts.isEmpty()) return ""
        val lang = parts[0].lowercase(Locale.ROOT)
        if (!lang.all { it in 'a'..'z' } || lang.length !in 2..3) return ""
        if (parts.size == 1) return lang
        val region = parts[1].uppercase(Locale.ROOT)
        if (!region.all { it in 'A'..'Z' || it in '0'..'9' } || region.length !in 2..3) return lang
        return "$lang-$region"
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
        if (config.fingerprintingMode == FingerprintingMode.STRICT) {
            return "en-US"
        }
        val explicit = normalizeLocaleTag(config.localeOverride)
        if (explicit.isNotEmpty()) {
            return explicit
        }
        return normalizeLocaleTag(systemLocaleTag).ifEmpty { "en-US" }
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
        if (!desktopMode || fingerprintingMode == FingerprintingMode.OFF) return null
        if (!stealthModeEnabled && requestedPreset == IdentityProfilePreset.NATIVE_STEALTH_LINUX) {
            return IdentityProfilePreset.DESKTOP_WINDOWS_11
        }
        return requestedPreset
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
        val effectivePreset = resolveEffectivePreset(
            desktopMode = desktopMode,
            stealthModeEnabled = stealthModeEnabled,
            requestedPreset = requestedPreset,
            fingerprintingMode = fingerprintingMode
        ) ?: return null

        val buildId = resolveBuildIdFromGeckoViewVersion()
        val base = when (effectivePreset) {
            IdentityProfilePreset.DESKTOP_WINDOWS_11 -> ResolvedDesktopIdentity(
                preset = effectivePreset,
                userAgent = "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:$firefoxVersion) Gecko/20100101 Firefox/$firefoxVersion",
                appVersion = "5.0 (Windows)",
                platform = "Win32",
                oscpu = "Windows NT 10.0; Win64; x64",
                buildId = buildId,
                webglVendor = "Mozilla",
                webglRenderer = "ANGLE (NVIDIA, NVIDIA GeForce RTX 3060 Direct3D11 vs_5_0 ps_5_0, D3D11)",
                hardwareConcurrency = 8,
                storageQuotaKb = DEFAULT_STORAGE_QUOTA_KB,
                maxTouchPoints = 0
            )
            IdentityProfilePreset.DESKTOP_MACOS -> ResolvedDesktopIdentity(
                preset = effectivePreset,
                userAgent = "Mozilla/5.0 (Macintosh; Intel Mac OS X 10.15; rv:$firefoxVersion) Gecko/20100101 Firefox/$firefoxVersion",
                appVersion = "5.0 (Macintosh)",
                platform = "MacIntel",
                oscpu = "Intel Mac OS X 10.15",
                buildId = buildId,
                webglVendor = "Mozilla",
                webglRenderer = "Apple M2",
                hardwareConcurrency = 8,
                storageQuotaKb = DEFAULT_STORAGE_QUOTA_KB,
                maxTouchPoints = 0
            )
            // GeckoView's USER_AGENT_MODE_DESKTOP leaks "Android; Mobile" into Dedicated WebWorkers
            // while reporting "Linux x86_64" on window, triggering tampering checks. Both presets
            // enforce a coherent C++ Linux x86_64 Navigator + WorkerNavigator + Mesa Intel identity.
            IdentityProfilePreset.NATIVE_STEALTH_LINUX,
            IdentityProfilePreset.DESKTOP_LINUX_X64 -> ResolvedDesktopIdentity(
                preset = effectivePreset,
                userAgent = "Mozilla/5.0 (X11; Linux x86_64; rv:$firefoxVersion) Gecko/20100101 Firefox/$firefoxVersion",
                appVersion = "5.0 (X11)",
                platform = "Linux x86_64",
                oscpu = "Linux x86_64",
                buildId = buildId,
                webglVendor = "Mozilla",
                webglRenderer = "Mesa Intel(R) UHD Graphics 630 (CFL GT2)",
                hardwareConcurrency = 8,
                storageQuotaKb = DEFAULT_STORAGE_QUOTA_KB,
                maxTouchPoints = 0
            )
        }
        val cleanCustomUa = customUserAgent.trim()
        return if (cleanCustomUa.isNotEmpty()) base.copy(userAgent = cleanCustomUa) else base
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
        return when (mode) {
        FingerprintingMode.OFF -> ""
        FingerprintingMode.STANDARD -> ""
        FingerprintingMode.NATIVE_HARDENED -> listOf(
            "+CanvasRandomization",
            "+EfficientCanvasRandomization",
            "+AudioContext",
            "+AudioSampleRate",
            "+WebGLRenderCapability",
            "+WebGLRenderInfo",
            "+WebGLVendorSanitize",
            "+WebGPULimits",
            "+WebGPUSubgroupSizes",
            "+DiskStorageLimit",
            "+MediaDevices",
            "+NetworkConnection",
            "+MaxTouchPointsCollapse",
            "+ScreenAvailToResolution",
            "+NavigatorHWConcurrencyTiered",
            "+FontVisibilityLangPack",
            "+FontVisibilityBaseSystem",
            "+ReduceTimerPrecision",
            "-CSSPrefersColorScheme",
            "-JSDateTimeUTC"
        ).joinToString(",")
        FingerprintingMode.STRICT -> "+AllTargets,-CSSPrefersColorScheme"
        }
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
        val identity = resolveDesktopIdentity(
            desktopMode = config.desktopMode,
            stealthModeEnabled = config.stealthModeEnabled,
            requestedPreset = config.identityPreset,
            firefoxVersion = firefoxVersion,
            primaryAbi = primaryAbi,
            fingerprintingMode = config.fingerprintingMode,
            customUserAgent = config.customUserAgent
        )

        val prefs = mutableListOf<GeckoPrefSpec>()
        val isOff = config.fingerprintingMode == FingerprintingMode.OFF

        // 01. Browser Fingerprint (Native C++ Navigator & WorkerNavigator identity)
        if (identity == null) {
            prefs += GeckoPrefSpec("general.useragent.override", null)
            prefs += GeckoPrefSpec("general.appversion.override", null)
            prefs += GeckoPrefSpec("general.platform.override", null)
            prefs += GeckoPrefSpec("general.oscpu.override", null)
            prefs += GeckoPrefSpec("general.buildID.override", null)
            prefs += GeckoPrefSpec("general.useragent.compatMode.firefox", null)
        } else {
            prefs += GeckoPrefSpec("general.useragent.override", GeckoPrefValue.Str(identity.userAgent))
            prefs += GeckoPrefSpec("general.appversion.override", GeckoPrefValue.Str(identity.appVersion))
            prefs += GeckoPrefSpec("general.platform.override", GeckoPrefValue.Str(identity.platform))
            prefs += GeckoPrefSpec("general.oscpu.override", GeckoPrefValue.Str(identity.oscpu))
            prefs += GeckoPrefSpec("general.buildID.override", GeckoPrefValue.Str(identity.buildId))
            prefs += GeckoPrefSpec("general.useragent.compatMode.firefox", GeckoPrefValue.Bool(false))
        }

        // 02. Screen & Window (Color Scheme + DPR override if configured)
        prefs += GeckoPrefSpec(
            "layout.css.prefers-color-scheme.content-override",
            GeckoPrefValue.IntVal(config.colorSchemeOverride.geckoPrefValue)
        )
        if (config.screenPreset != ScreenProfilePreset.DEVICE_DEX && config.screenPreset.dpr > 0f) {
            prefs += GeckoPrefSpec(
                "layout.css.devPixelsPerPx",
                GeckoPrefValue.Str(config.screenPreset.dpr.toString())
            )
        } else {
            prefs += GeckoPrefSpec("layout.css.devPixelsPerPx", null)
        }
        // Desktop mode ignores the page's mobile <meta viewport> and uses
        // max(window width, this value). Gecko's 980px stock fallback sits below common
        // desktop breakpoints (1000/1024/1200), so windowed DeX sessions rendered
        // tablet/mobile layouts until maximized; 1280 keeps them desktop at any width.
        prefs += GeckoPrefSpec(
            "browser.viewport.desktopWidth",
            GeckoPrefValue.IntVal(DESKTOP_VIEWPORT_WIDTH_PX)
        )

        // 03. WebGL & WebGPU (Native C++ vendor/renderer strings matching OS preset or profile GPU override)
        val effectiveWebGlRenderer = config.webglRendererOverride.trim().ifBlank { identity?.webglRenderer.orEmpty() }
        val applyWebGlOverride = config.spoofWebGlEnabled &&
            identity?.webglVendor != null &&
            effectiveWebGlRenderer.isNotEmpty() &&
            config.fingerprintingMode != FingerprintingMode.STRICT
        if (applyWebGlOverride) {
            prefs += GeckoPrefSpec("webgl.override-unmasked-vendor", GeckoPrefValue.Str(identity.webglVendor))
            prefs += GeckoPrefSpec("webgl.override-unmasked-renderer", GeckoPrefValue.Str(effectiveWebGlRenderer))
        } else {
            prefs += GeckoPrefSpec("webgl.override-unmasked-vendor", null)
            prefs += GeckoPrefSpec("webgl.override-unmasked-renderer", null)
        }
        prefs += GeckoPrefSpec(
            "webgl.sanitize-unmasked-renderer",
            if (isOff) null else GeckoPrefValue.Bool(true)
        )

        // 04/05/10/11. Native RFP Randomization stability across session (avoid mid-session drift)
        if (isOff) {
            prefs += GeckoPrefSpec("privacy.resistFingerprinting.randomization.daily_reset.enabled", null)
            prefs += GeckoPrefSpec("privacy.resistFingerprinting.randomization.daily_reset.private.enabled", null)
        } else {
            val persistSessionSeed = config.fingerprintingMode == FingerprintingMode.NATIVE_HARDENED
            prefs += GeckoPrefSpec(
                "privacy.resistFingerprinting.randomization.daily_reset.enabled",
                GeckoPrefValue.Bool(!persistSessionSeed)
            )
            prefs += GeckoPrefSpec(
                "privacy.resistFingerprinting.randomization.daily_reset.private.enabled",
                GeckoPrefValue.Bool(!persistSessionSeed)
            )
        }

        // 06. Device Specs & Storage (CPU concurrency & storage quota in native C++)
        val isSpoofedDesktopOs = identity != null
        val applyDeviceSpecSpoof = config.spoofDeviceSpecsEnabled &&
            config.fingerprintingMode != FingerprintingMode.OFF &&
            (isSpoofedDesktopOs ||
                config.fingerprintingMode == FingerprintingMode.NATIVE_HARDENED ||
                config.fingerprintingMode == FingerprintingMode.STRICT)
        if (applyDeviceSpecSpoof) {
            val defaultCores = config.hardwareConcurrencyOverride.takeIf { it in 2..32 }
                ?: identity?.hardwareConcurrency
                ?: 8
            val cores = if (config.fingerprintingMode == FingerprintingMode.STRICT) 2 else defaultCores
            prefs += GeckoPrefSpec("dom.maxHardwareConcurrency", GeckoPrefValue.IntVal(cores))
            prefs += GeckoPrefSpec(
                "dom.quotaManager.temporaryStorage.fixedLimit",
                GeckoPrefValue.IntVal(identity?.storageQuotaKb ?: DEFAULT_STORAGE_QUOTA_KB)
            )
        } else {
            prefs += GeckoPrefSpec("dom.maxHardwareConcurrency", null)
            prefs += GeckoPrefSpec("dom.quotaManager.temporaryStorage.fixedLimit", null)
        }

        // Align touch, CSS pointer/hover media queries, and speech synthesis with desktop presets in native C++.
        // Setting dom.w3c_touch_events.enabled = 0 disables web TouchEvent/ontouchstart detection without disabling APZ scroll/tap.
        if (isSpoofedDesktopOs) {
            prefs += GeckoPrefSpec("dom.maxtouchpoints.testing.value", GeckoPrefValue.IntVal(identity.maxTouchPoints))
            prefs += GeckoPrefSpec("dom.w3c_touch_events.enabled", GeckoPrefValue.IntVal(0))
            prefs += GeckoPrefSpec("dom.w3c_touch_events.legacy_apis.enabled", GeckoPrefValue.Bool(false))
            prefs += GeckoPrefSpec(
                "ui.primaryPointerCapabilities",
                GeckoPrefValue.IntVal(DESKTOP_POINTER_CAPABILITIES_FINE_HOVER)
            )
            prefs += GeckoPrefSpec(
                "ui.allPointerCapabilities",
                GeckoPrefValue.IntVal(DESKTOP_POINTER_CAPABILITIES_FINE_HOVER)
            )
            prefs += GeckoPrefSpec("ui.touchDeviceSupportPresent", GeckoPrefValue.IntVal(0))
            prefs += GeckoPrefSpec("ui.pointingDeviceKinds", GeckoPrefValue.IntVal(POINTING_DEVICE_MOUSE))
            prefs += GeckoPrefSpec("media.webspeech.synth.enabled", GeckoPrefValue.Bool(false))
        } else {
            prefs += GeckoPrefSpec("dom.maxtouchpoints.testing.value", null)
            prefs += GeckoPrefSpec("dom.w3c_touch_events.enabled", null)
            prefs += GeckoPrefSpec("dom.w3c_touch_events.legacy_apis.enabled", null)
            prefs += GeckoPrefSpec("ui.primaryPointerCapabilities", null)
            prefs += GeckoPrefSpec("ui.allPointerCapabilities", null)
            prefs += GeckoPrefSpec("ui.touchDeviceSupportPresent", null)
            prefs += GeckoPrefSpec("ui.pointingDeviceKinds", null)
            prefs += GeckoPrefSpec("media.webspeech.synth.enabled", null)
        }

        // 07. Network Info, Mobile Sensors/Battery & WebRTC IP leak protection
        // Desktop Firefox does not expose navigator.connection, BatteryManager, or mobile motion/orientation sensors.
        val suppressMobileApis = config.fingerprintingMode != FingerprintingMode.OFF &&
            (config.desktopMode || config.blockSensorsAndBattery)
        if (config.fingerprintingMode == FingerprintingMode.OFF) {
            prefs += GeckoPrefSpec("dom.netinfo.enabled", null)
        } else {
            prefs += GeckoPrefSpec("dom.netinfo.enabled", GeckoPrefValue.Bool(!suppressMobileApis))
        }
        if (config.fingerprintingMode != FingerprintingMode.OFF && config.blockSensorsAndBattery) {
            prefs += GeckoPrefSpec("dom.battery.enabled", GeckoPrefValue.Bool(false))
            prefs += GeckoPrefSpec("device.sensors.enabled", GeckoPrefValue.Bool(false))
            prefs += GeckoPrefSpec("device.sensors.motion.enabled", GeckoPrefValue.Bool(false))
            prefs += GeckoPrefSpec("device.sensors.orientation.enabled", GeckoPrefValue.Bool(false))
            prefs += GeckoPrefSpec("device.sensors.ambientLight.enabled", GeckoPrefValue.Bool(false))
            val disableGamepad = config.fingerprintingMode == FingerprintingMode.NATIVE_HARDENED ||
                config.fingerprintingMode == FingerprintingMode.STRICT
            prefs += GeckoPrefSpec("dom.gamepad.enabled", if (disableGamepad) GeckoPrefValue.Bool(false) else null)
        } else {
            prefs += GeckoPrefSpec("dom.battery.enabled", null)
            prefs += GeckoPrefSpec("device.sensors.enabled", null)
            prefs += GeckoPrefSpec("device.sensors.motion.enabled", null)
            prefs += GeckoPrefSpec("device.sensors.orientation.enabled", null)
            prefs += GeckoPrefSpec("device.sensors.ambientLight.enabled", null)
            prefs += GeckoPrefSpec("dom.gamepad.enabled", null)
        }

        if (isOff && !config.proxyActive) {
            prefs += GeckoPrefSpec("media.peerconnection.enabled", null)
            prefs += GeckoPrefSpec("media.peerconnection.ice.default_address_only", null)
            prefs += GeckoPrefSpec("media.peerconnection.ice.no_host", null)
            prefs += GeckoPrefSpec("media.peerconnection.ice.obfuscate_host_addresses", null)
            prefs += GeckoPrefSpec("media.peerconnection.ice.proxy_only", null)
            prefs += GeckoPrefSpec("media.peerconnection.ice.proxy_only_if_behind_proxy", null)
        } else {
            // Whenever a profile proxy is active, enforce at least proxy-only WebRTC ICE so UDP STUN cannot leak real IP.
            val effectiveWebRtcPolicy = if (config.proxyActive &&
                config.webRtcPolicy != WebRtcPolicy.DISABLED
            ) {
                WebRtcPolicy.DISABLE_NON_PROXIED_UDP
            } else {
                config.webRtcPolicy
            }
            when (effectiveWebRtcPolicy) {
                WebRtcPolicy.DISABLED -> {
                    prefs += GeckoPrefSpec("media.peerconnection.enabled", GeckoPrefValue.Bool(false))
                    prefs += GeckoPrefSpec("media.peerconnection.ice.default_address_only", GeckoPrefValue.Bool(true))
                    prefs += GeckoPrefSpec("media.peerconnection.ice.no_host", GeckoPrefValue.Bool(true))
                    prefs += GeckoPrefSpec("media.peerconnection.ice.proxy_only", GeckoPrefValue.Bool(true))
                }
                WebRtcPolicy.DISABLE_NON_PROXIED_UDP -> {
                    prefs += GeckoPrefSpec("media.peerconnection.enabled", GeckoPrefValue.Bool(true))
                    prefs += GeckoPrefSpec("media.peerconnection.ice.default_address_only", GeckoPrefValue.Bool(true))
                    prefs += GeckoPrefSpec("media.peerconnection.ice.no_host", GeckoPrefValue.Bool(true))
                    prefs += GeckoPrefSpec("media.peerconnection.ice.obfuscate_host_addresses", GeckoPrefValue.Bool(true))
                    prefs += GeckoPrefSpec("media.peerconnection.ice.proxy_only", GeckoPrefValue.Bool(true))
                }
                WebRtcPolicy.PUBLIC_INTERFACE_ONLY -> {
                    prefs += GeckoPrefSpec("media.peerconnection.enabled", GeckoPrefValue.Bool(true))
                    prefs += GeckoPrefSpec("media.peerconnection.ice.default_address_only", GeckoPrefValue.Bool(true))
                    prefs += GeckoPrefSpec("media.peerconnection.ice.no_host", GeckoPrefValue.Bool(true))
                    prefs += GeckoPrefSpec("media.peerconnection.ice.obfuscate_host_addresses", GeckoPrefValue.Bool(true))
                    prefs += GeckoPrefSpec("media.peerconnection.ice.proxy_only", GeckoPrefValue.Bool(false))
                    prefs += GeckoPrefSpec("media.peerconnection.ice.proxy_only_if_behind_proxy", GeckoPrefValue.Bool(true))
                }
                WebRtcPolicy.DEFAULT_OBFUSCATED -> {
                    prefs += GeckoPrefSpec("media.peerconnection.enabled", GeckoPrefValue.Bool(true))
                    prefs += GeckoPrefSpec("media.peerconnection.ice.default_address_only", GeckoPrefValue.Bool(false))
                    prefs += GeckoPrefSpec("media.peerconnection.ice.no_host", GeckoPrefValue.Bool(false))
                    prefs += GeckoPrefSpec("media.peerconnection.ice.obfuscate_host_addresses", GeckoPrefValue.Bool(true))
                    prefs += GeckoPrefSpec("media.peerconnection.ice.proxy_only", GeckoPrefValue.Bool(false))
                    prefs += GeckoPrefSpec("media.peerconnection.ice.proxy_only_if_behind_proxy", GeckoPrefValue.Bool(false))
                }
            }
        }

        // 07b. Native C++ Geolocation Provider Override (matches proxy city coordinates with zero JS hooks)
        if (config.geolocationEnabled &&
            !config.geolocationLat.isNaN() &&
            !config.geolocationLon.isNaN() &&
            config.geolocationLat in -90.0..90.0 &&
            config.geolocationLon in -180.0..180.0
        ) {
            val acc = config.geolocationAccuracyMeters.coerceIn(10.0, 50_000.0)
            val dataUri = String.format(
                Locale.US,
                """data:application/json,{"location":{"lat":%.6f,"lng":%.6f},"accuracy":%.1f}""",
                config.geolocationLat,
                config.geolocationLon,
                acc
            )
            prefs += GeckoPrefSpec("geo.enabled", GeckoPrefValue.Bool(true))
            prefs += GeckoPrefSpec("geo.provider.testing", GeckoPrefValue.Bool(true))
            prefs += GeckoPrefSpec("geo.provider.network.url", GeckoPrefValue.Str(dataUri))
        } else {
            prefs += GeckoPrefSpec("geo.provider.testing", null)
            prefs += GeckoPrefSpec("geo.provider.network.url", null)
        }

        // 08. Locale & Language Consistency (Accept-Language & Intl)
        if (config.localeOverride.isNotBlank() ||
            config.fingerprintingMode == FingerprintingMode.STRICT ||
            (config.fingerprintingMode != FingerprintingMode.OFF && config.preventLanguageFingerprinting)
        ) {
            val effectiveTag = resolveEffectiveLocaleTag(config, systemLocaleTag)
            val intlAcceptLangs = resolveIntlAcceptLanguagesPref(config, systemLocaleTag)
            prefs += GeckoPrefSpec("intl.accept_languages", GeckoPrefValue.Str(intlAcceptLangs))
            prefs += GeckoPrefSpec("intl.locale.requested", GeckoPrefValue.Str(effectiveTag))
            prefs += GeckoPrefSpec(
                "privacy.spoof_english",
                GeckoPrefValue.IntVal(if (effectiveTag.startsWith("en", ignoreCase = true)) 2 else 1)
            )
        } else {
            prefs += GeckoPrefSpec("intl.accept_languages", null)
            prefs += GeckoPrefSpec("intl.locale.requested", null)
            prefs += GeckoPrefSpec("privacy.spoof_english", null)
        }

        // 09. Headers, HTTPS-Only Private Browsing & Tracking Hygiene
        prefs += GeckoPrefSpec("browser.send_pings", if (isOff) null else GeckoPrefValue.Bool(false))
        prefs += GeckoPrefSpec(
            "network.http.referer.XOriginTrimmingPolicy",
            if (isOff) null else GeckoPrefValue.IntVal(2)
        )
        prefs += GeckoPrefSpec("dom.security.https_only_mode_pbm", if (isOff) null else GeckoPrefValue.Bool(true))

        return prefs
    }
}
