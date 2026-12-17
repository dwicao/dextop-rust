package com.dextop.rust.profiles

import com.dextop.rust.RustCore
import com.dextop.rust.adblock.ColorSchemeOverride
import com.dextop.rust.adblock.FingerprintProfileEngine
import com.dextop.rust.adblock.FingerprintingMode
import com.dextop.rust.adblock.IdentityProfilePreset
import com.dextop.rust.adblock.ScreenProfilePreset
import com.dextop.rust.adblock.WebRtcPolicy
import org.json.JSONObject
import java.net.URI
import java.security.SecureRandom
import java.util.Locale
import java.util.UUID

enum class ProxyType(val label: String, val shortLabel: String) {
    DIRECT("Direct (No Proxy)", "Direct"),
    HTTP("HTTP Proxy", "HTTP"),
    HTTPS("HTTPS Proxy (TLS)", "HTTPS"),
    SOCKS5("SOCKS5 Proxy", "SOCKS5"),
    SOCKS4A("SOCKS4a Proxy", "SOCKS4a");

    val isSocks: Boolean
        get() = this == SOCKS5 || this == SOCKS4A

    companion object {
        fun fromStored(raw: String?): ProxyType =
            entries.firstOrNull { it.name.equals(raw, ignoreCase = true) } ?: DIRECT
    }
}

data class ProxyConfig(
    val type: ProxyType = ProxyType.DIRECT,
    val host: String = "",
    val port: Int = 0,
    val username: String = "",
    val password: String = "",
    val lastCheckedIp: String = "",
    val lastCheckedCountry: String = "",
    val lastCheckedCountryCode: String = "",
    val lastCheckedCity: String = "",
    val lastCheckedTimezone: String = "",
    val lastCheckedIsp: String = "",
    val lastCheckedLat: Double? = null,
    val lastCheckedLon: Double? = null,
    val lastCheckedLatencyMs: Long = -1L
) {
    val isEnabled: Boolean
        get() = if (RustCore.available) {
            RustCore.callBool(
                "proxy.isEnabled",
                JSONObject().put("type", type.name).put("host", host).put("port", port)
            )
        } else {
            false
        }

    val hasAuth: Boolean
        get() = username.isNotEmpty() || password.isNotEmpty()

    fun displaySummary(): String {
        if (RustCore.available) {
            return RustCore.callString(
                "proxy.displaySummary",
                JSONObject()
                    .put("type", type.name)
                    .put("host", host)
                    .put("port", port)
                    .put("countryCode", lastCheckedCountryCode)
                    .put("ip", lastCheckedIp)
                    .put("latencyMs", lastCheckedLatencyMs),
                "result"
            )
        }
        return "Direct"
    }

    fun compactBadgeLabel(): String {
        if (RustCore.available) {
            return RustCore.callString(
                "proxy.compactBadge",
                JSONObject()
                    .put("type", type.name)
                    .put("host", host)
                    .put("port", port)
                    .put("countryCode", lastCheckedCountryCode),
                "result"
            )
        }
        return ""
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("type", type.name)
        put("host", host.trim())
        put("port", port)
        put("username", username)
        put("password", password)
        put("lastCheckedIp", lastCheckedIp)
        put("lastCheckedCountry", lastCheckedCountry)
        put("lastCheckedCountryCode", lastCheckedCountryCode)
        put("lastCheckedCity", lastCheckedCity)
        put("lastCheckedTimezone", lastCheckedTimezone)
        put("lastCheckedIsp", lastCheckedIsp)
        if (lastCheckedLat != null) put("lastCheckedLat", lastCheckedLat)
        if (lastCheckedLon != null) put("lastCheckedLon", lastCheckedLon)
        put("lastCheckedLatencyMs", lastCheckedLatencyMs)
    }

    companion object {
        fun fromJson(obj: JSONObject?): ProxyConfig {
            if (obj == null) return ProxyConfig()
            val lat = if (obj.has("lastCheckedLat") && !obj.isNull("lastCheckedLat")) {
                obj.optDouble("lastCheckedLat").takeIf { !it.isNaN() }
            } else null
            val lon = if (obj.has("lastCheckedLon") && !obj.isNull("lastCheckedLon")) {
                obj.optDouble("lastCheckedLon").takeIf { !it.isNaN() }
            } else null
            return ProxyConfig(
                type = ProxyType.fromStored(obj.optString("type", ProxyType.DIRECT.name)),
                host = obj.optString("host", "").trim(),
                port = obj.optInt("port", 0).coerceIn(0, 65535),
                username = obj.optString("username", ""),
                password = obj.optString("password", ""),
                lastCheckedIp = obj.optString("lastCheckedIp", ""),
                lastCheckedCountry = obj.optString("lastCheckedCountry", ""),
                lastCheckedCountryCode = obj.optString("lastCheckedCountryCode", ""),
                lastCheckedCity = obj.optString("lastCheckedCity", ""),
                lastCheckedTimezone = obj.optString("lastCheckedTimezone", ""),
                lastCheckedIsp = obj.optString("lastCheckedIsp", ""),
                lastCheckedLat = lat,
                lastCheckedLon = lon,
                lastCheckedLatencyMs = obj.optLong("lastCheckedLatencyMs", -1L)
            )
        }
    }
}

/**
 * Smart parser accepting all common proxy export formats:
 * - socks5://user:pass@host:port
 * - socks5h://user:pass@host:port
 * - socks4://host:port / socks4a://host:port
 * - http://user:pass@host:port / https://user:pass@host:port
 * - user:pass@host:port
 * - host:port:user:pass
 * - host:port
 */
object ProxyParser {
    private fun proxyFromRustJson(obj: JSONObject): ProxyConfig = ProxyConfig(
        type = ProxyType.fromStored(obj.optString("type", ProxyType.HTTP.name)),
        host = obj.optString("host"),
        port = obj.optInt("port"),
        username = obj.optString("username"),
        password = obj.optString("password")
    )

    fun parse(rawInput: String, defaultType: ProxyType = ProxyType.HTTP): ProxyConfig? {
        if (RustCore.available) {
            val result = RustCore.call(
                "proxy.parse",
                JSONObject().put("raw", rawInput).put("defaultType", defaultType.name)
            )
            if (result.isNull("proxy")) return null
            return proxyFromRustJson(result.getJSONObject("proxy"))
        }
        return null
    }

    /**
     * Multi-line proxy parser for GoLogin-style bulk proxy imports.
     * Ignores blank lines and `#` comments; returns all valid parsed proxies.
     */
    fun parseBulk(rawLines: String, defaultType: ProxyType = ProxyType.SOCKS5): List<ProxyConfig> {
        if (RustCore.available) {
            val arr = RustCore.callArray(
                "proxy.parseBulk",
                JSONObject().put("raw", rawLines).put("defaultType", defaultType.name),
                "proxies"
            )
            return List(arr.length()) { proxyFromRustJson(arr.getJSONObject(it)) }
        }
        return emptyList()
    }

}

data class GeolocationSpoof(
    val enabled: Boolean = false,
    val latitude: Double = 0.0,
    val longitude: Double = 0.0,
    val accuracyMeters: Double = 100.0
) {
    fun isValid(): Boolean {
        if (RustCore.available) {
            return RustCore.callBool(
                "geo.isValid",
                JSONObject()
                    .put("enabled", enabled)
                    .put("lat", if (latitude.isNaN()) 0.0 else latitude)
                    .put("lon", if (longitude.isNaN()) 0.0 else longitude)
            )
        }
        return false
    }

    fun toGeckoProviderDataUri(): String {
        if (RustCore.available) {
            return RustCore.callString(
                "geo.dataUri",
                JSONObject()
                    .put("lat", if (latitude.isNaN()) 0.0 else latitude)
                    .put("lon", if (longitude.isNaN()) 0.0 else longitude)
                    .put("accuracy", accuracyMeters),
                "result"
            )
        }
        return ""
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("enabled", enabled)
        put("latitude", latitude)
        put("longitude", longitude)
        put("accuracyMeters", accuracyMeters)
    }

    companion object {
        fun fromJson(obj: JSONObject?): GeolocationSpoof {
            if (obj == null) return GeolocationSpoof()
            return GeolocationSpoof(
                enabled = obj.optBoolean("enabled", false),
                latitude = obj.optDouble("latitude", 0.0).takeIf { !it.isNaN() } ?: 0.0,
                longitude = obj.optDouble("longitude", 0.0).takeIf { !it.isNaN() } ?: 0.0,
                accuracyMeters = obj.optDouble("accuracyMeters", 100.0).takeIf { !it.isNaN() } ?: 100.0
            )
        }
    }
}

enum class ProfileColorTag(val label: String, val colorHex: Int) {
    BLUE("Blue", 0xFF2563EB.toInt()),
    EMERALD("Emerald", 0xFF10B981.toInt()),
    VIOLET("Violet", 0xFF7C3AED.toInt()),
    AMBER("Amber", 0xFFD97706.toInt()),
    ROSE("Rose", 0xFFE11D48.toInt()),
    CYAN("Cyan", 0xFF0891B2.toInt()),
    INDIGO("Indigo", 0xFF4F46E5.toInt()),
    ORANGE("Orange", 0xFFEA580C.toInt());

    companion object {
        fun fromStored(raw: String?): ProfileColorTag =
            entries.firstOrNull { it.name.equals(raw, ignoreCase = true) } ?: BLUE
    }
}

/**
 * Curated realistic OS-matched desktop GPU renderer strings so multiple profiles do not
 * share an identical WebGL signature while staying 100% plausible for their OS preset.
 */
object DesktopGpuCatalog {
    data class GpuOption(val shortLabel: String, val renderer: String)

    val CPU_CORE_OPTIONS = listOf(4, 6, 8, 12, 16)

    fun optionsForPreset(preset: IdentityProfilePreset): List<GpuOption> {
        if (RustCore.available) {
            val result = RustCore.callOrNull(
                "gpu.optionsForPreset",
                JSONObject().put("preset", preset.name)
            )
            val arr = result?.optJSONArray("options")
            if (arr != null) {
                return (0 until arr.length()).mapNotNull { i ->
                    arr.optJSONArray(i)?.let { GpuOption(it.optString(0), it.optString(1)) }
                }
            }
        }
        return listOf(GpuOption("Unknown GPU", ""))
    }

    fun shortLabelFor(preset: IdentityProfilePreset, renderer: String): String {
        if (RustCore.available) {
            return RustCore.callString(
                "gpu.shortLabelFor",
                JSONObject().put("preset", preset.name).put("renderer", renderer),
                "result"
            )
        }
        return renderer.take(28)
    }
}

data class BrowserProfile(
    val id: String,
    val name: String,
    val notes: String = "",
    val colorTag: ProfileColorTag = ProfileColorTag.BLUE,
    /**
     * Null for the built-in Default profile so existing cookies/storage migrate seamlessly.
     * Unique string for every additional profile to enforce native GeckoView OriginAttributes isolation.
     */
    val geckoContextId: String? = null,
    val createdAt: Long = System.currentTimeMillis(),
    val lastUsedAt: Long = System.currentTimeMillis(),
    // Fingerprint & Stealth parameters
    val identityPreset: IdentityProfilePreset = IdentityProfilePreset.NATIVE_STEALTH_LINUX,
    val fingerprintingMode: FingerprintingMode = FingerprintingMode.STANDARD,
    val stealthModeEnabled: Boolean = true,
    val deterministicNoiseEnabled: Boolean = false,
    val profileSeed: String = FingerprintProfileEngine.generateProfileSeed(),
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
    val customUserAgent: String = "",
    val geolocation: GeolocationSpoof = GeolocationSpoof(),
    // Network Proxy
    val proxy: ProxyConfig = ProxyConfig()
) {
    val isDefault: Boolean get() = id == DEFAULT_PROFILE_ID

    val effectiveHardwareConcurrency: Int
        get() = if (RustCore.available) {
            RustCore.callInt(
                "profile.effectiveCores",
                JSONObject().put("override", hardwareConcurrencyOverride)
            )
        } else {
            8
        }

    val effectiveGpuLabel: String
        get() = if (!spoofWebGlEnabled) "Native GPU"
        else DesktopGpuCatalog.shortLabelFor(identityPreset, webglRendererOverride)

    fun hardwareSummary(): String {
        val screen = if (screenPreset == ScreenProfilePreset.DEVICE_DEX) "Auto" else "${screenPreset.width}×${screenPreset.height}"
        if (RustCore.available) {
            return RustCore.callString(
                "profile.hardwareSummary",
                JSONObject()
                    .put("presetShortLabel", identityPreset.shortLabel)
                    .put("gpuLabel", effectiveGpuLabel)
                    .put("cores", effectiveHardwareConcurrency)
                    .put("screenLabel", screen),
                "result"
            )
        }
        return identityPreset.shortLabel
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("name", name)
        put("notes", notes)
        put("colorTag", colorTag.name)
        if (geckoContextId != null) put("geckoContextId", geckoContextId)
        put("createdAt", createdAt)
        put("lastUsedAt", lastUsedAt)
        put("identityPreset", identityPreset.name)
        put("fingerprintingMode", fingerprintingMode.name)
        put("stealthModeEnabled", stealthModeEnabled)
        put("deterministicNoiseEnabled", deterministicNoiseEnabled)
        put("profileSeed", profileSeed)
        put("screenPreset", screenPreset.name)
        put("colorSchemeOverride", colorSchemeOverride.name)
        put("webRtcPolicy", webRtcPolicy.name)
        put("timezoneOverride", timezoneOverride)
        put("localeOverride", localeOverride)
        put("preventLanguageFingerprinting", preventLanguageFingerprinting)
        put("spoofWebGlEnabled", spoofWebGlEnabled)
        put("webglRendererOverride", webglRendererOverride)
        put("spoofDeviceSpecsEnabled", spoofDeviceSpecsEnabled)
        put("hardwareConcurrencyOverride", hardwareConcurrencyOverride)
        put("blockSensorsAndBattery", blockSensorsAndBattery)
        if (customUserAgent.isNotBlank()) put("customUserAgent", customUserAgent)
        put("geolocation", geolocation.toJson())
        put("proxy", proxy.toJson())
    }

    companion object {
        const val DEFAULT_PROFILE_ID = "default"

        fun newContextId(profileId: String): String {
            if (RustCore.available) {
                return RustCore.callString(
                    "profile.newContextId",
                    JSONObject().put("profileId", profileId),
                    "result"
                )
            }
            return "dextop_profile_${profileId.replace("-", "").take(16)}"
        }

        fun fromJson(obj: JSONObject): BrowserProfile {
            val id = obj.optString("id", UUID.randomUUID().toString()).ifBlank { UUID.randomUUID().toString() }
            val rawCtx = if (obj.has("geckoContextId") && !obj.isNull("geckoContextId")) {
                obj.optString("geckoContextId", "").takeIf { it.isNotBlank() }
            } else {
                if (id == DEFAULT_PROFILE_ID) null else newContextId(id)
            }
            val rawSeed = obj.optString("profileSeed", "")
            val validSeed = if (FingerprintProfileEngine.isValidSeed(rawSeed)) rawSeed else FingerprintProfileEngine.generateProfileSeed()
            return BrowserProfile(
                id = id,
                name = obj.optString("name", if (id == DEFAULT_PROFILE_ID) "Default" else "Profile").ifBlank { "Profile" },
                notes = obj.optString("notes", ""),
                colorTag = ProfileColorTag.fromStored(obj.optString("colorTag", "")),
                geckoContextId = if (id == DEFAULT_PROFILE_ID) null else rawCtx,
                createdAt = obj.optLong("createdAt", System.currentTimeMillis()),
                lastUsedAt = obj.optLong("lastUsedAt", System.currentTimeMillis()),
                identityPreset = IdentityProfilePreset.fromStored(obj.optString("identityPreset", "")),
                fingerprintingMode = FingerprintingMode.fromStored(obj.optString("fingerprintingMode", "")),
                stealthModeEnabled = obj.optBoolean("stealthModeEnabled", true),
                deterministicNoiseEnabled = obj.optBoolean("deterministicNoiseEnabled", false),
                profileSeed = validSeed,
                screenPreset = ScreenProfilePreset.fromStored(obj.optString("screenPreset", "")),
                colorSchemeOverride = ColorSchemeOverride.fromStored(obj.optString("colorSchemeOverride", "")),
                webRtcPolicy = WebRtcPolicy.fromStored(obj.optString("webRtcPolicy", "")),
                timezoneOverride = FingerprintProfileEngine.normalizeTimezoneId(obj.optString("timezoneOverride", "")),
                localeOverride = FingerprintProfileEngine.normalizeLocaleTag(obj.optString("localeOverride", "")),
                preventLanguageFingerprinting = obj.optBoolean("preventLanguageFingerprinting", true),
                spoofWebGlEnabled = obj.optBoolean("spoofWebGlEnabled", true),
                webglRendererOverride = obj.optString("webglRendererOverride", ""),
                spoofDeviceSpecsEnabled = obj.optBoolean("spoofDeviceSpecsEnabled", true),
                hardwareConcurrencyOverride = obj.optInt("hardwareConcurrencyOverride", 0).coerceIn(0, 32),
                blockSensorsAndBattery = obj.optBoolean("blockSensorsAndBattery", true),
                customUserAgent = obj.optString("customUserAgent", "").trim(),
                geolocation = GeolocationSpoof.fromJson(obj.optJSONObject("geolocation")),
                proxy = ProxyConfig.fromJson(obj.optJSONObject("proxy"))
            )
        }
    }
}

data class SavedProxyItem(
    val id: String = UUID.randomUUID().toString(),
    val label: String = "",
    val proxy: ProxyConfig,
    val createdAt: Long = System.currentTimeMillis()
) {
    fun displayTitle(): String {
        if (RustCore.available) {
            return RustCore.callString(
                "savedProxy.displayTitle",
                JSONObject()
                    .put("label", label)
                    .put("type", proxy.type.name)
                    .put("host", proxy.host)
                    .put("port", proxy.port)
                    .put("countryCode", proxy.lastCheckedCountryCode),
                "result"
            )
        }
        return label.trim().ifBlank { "${proxy.type.shortLabel} · ${proxy.host}:${proxy.port}" }
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("label", label)
        put("proxy", proxy.toJson())
        put("createdAt", createdAt)
    }

    companion object {
        fun fromJson(obj: JSONObject): SavedProxyItem? {
            val proxy = ProxyConfig.fromJson(obj.optJSONObject("proxy"))
            if (!proxy.isEnabled) return null
            return SavedProxyItem(
                id = obj.optString("id", UUID.randomUUID().toString()).ifBlank { UUID.randomUUID().toString() },
                label = obj.optString("label", ""),
                proxy = proxy,
                createdAt = obj.optLong("createdAt", System.currentTimeMillis())
            )
        }
    }
}

/**
 * Portable GoLogin-style profile bundle supporting optional exported cookies.
 */
data class ProfileExportBundle(
    val profile: BrowserProfile,
    val cookiesJson: String = "[]"
) {
    fun toJsonString(): String = JSONObject().apply {
        put("format", "dextop-profile-v1")
        put("exportedAt", System.currentTimeMillis())
        put("profile", profile.toJson())
        val parsedCookies = runCatching { org.json.JSONArray(cookiesJson) }.getOrNull()
        if (parsedCookies != null) {
            put("cookies", parsedCookies)
        }
    }.toString(2)

    companion object {
        fun fromJsonString(raw: String): ProfileExportBundle? = runCatching {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return null
            val root = JSONObject(trimmed)
            val profileObj = root.optJSONObject("profile") ?: root
            if (!profileObj.has("name") && !profileObj.has("identityPreset")) return null
            val rawProf = BrowserProfile.fromJson(profileObj)
            val freshId = UUID.randomUUID().toString()
            val importedProfile = rawProf.copy(
                id = freshId,
                geckoContextId = BrowserProfile.newContextId(freshId),
                createdAt = System.currentTimeMillis(),
                lastUsedAt = System.currentTimeMillis()
            )
            val cookiesArr = root.optJSONArray("cookies")
            ProfileExportBundle(
                profile = importedProfile,
                cookiesJson = cookiesArr?.toString() ?: "[]"
            )
        }.getOrNull()
    }
}

/**
 * GoLogin-style coherent stealth fingerprint generator.
 */
object BrowserProfileGenerator {
    private val rng = SecureRandom()

    private val REALISTIC_OS_POOL = listOf(
        IdentityProfilePreset.DESKTOP_WINDOWS_11,
        IdentityProfilePreset.DESKTOP_WINDOWS_11,
        IdentityProfilePreset.DESKTOP_MACOS,
        IdentityProfilePreset.DESKTOP_LINUX_X64
    )

    fun generateStealthProfile(
        name: String,
        preferredOs: IdentityProfilePreset? = null,
        proxy: ProxyConfig = ProxyConfig(),
        colorTag: ProfileColorTag? = null
    ): BrowserProfile {
        if (RustCore.available) {
            val assembled = assembleViaRust(preferredOs, proxy, colorTag)
            if (assembled != null) {
                val (os, result) = assembled
                val id = UUID.randomUUID().toString()
                val now = System.currentTimeMillis()
                return BrowserProfile(
                    id = id,
                    name = name.ifBlank { "Stealth ${os.shortLabel}" },
                    colorTag = runCatching { ProfileColorTag.valueOf(result.optString("colorTag")) }
                        .getOrDefault(colorTag ?: ProfileColorTag.BLUE),
                    geckoContextId = BrowserProfile.newContextId(id),
                    createdAt = now,
                    lastUsedAt = now,
                    identityPreset = os,
                    fingerprintingMode = FingerprintingMode.STANDARD,
                    stealthModeEnabled = true,
                    deterministicNoiseEnabled = false,
                    profileSeed = FingerprintProfileEngine.generateProfileSeed(),
                    screenPreset = runCatching { ScreenProfilePreset.valueOf(result.optString("screenPreset")) }
                        .getOrDefault(ScreenProfilePreset.FHD_1080P),
                    colorSchemeOverride = ColorSchemeOverride.SYSTEM,
                    webRtcPolicy = runCatching { WebRtcPolicy.valueOf(result.optString("webRtcPolicy")) }
                        .getOrDefault(WebRtcPolicy.PUBLIC_INTERFACE_ONLY),
                    timezoneOverride = result.optString("timezoneOverride"),
                    localeOverride = result.optString("localeOverride"),
                    preventLanguageFingerprinting = true,
                    spoofWebGlEnabled = true,
                    webglRendererOverride = result.optString("gpuRenderer"),
                    spoofDeviceSpecsEnabled = true,
                    hardwareConcurrencyOverride = result.optInt("cores"),
                    blockSensorsAndBattery = true,
                    geolocation = if (result.optBoolean("geolocationEnabled")) {
                        GeolocationSpoof(
                            true,
                            result.optDouble("geolocationLat"),
                            result.optDouble("geolocationLon"),
                            120.0
                        )
                    } else {
                        GeolocationSpoof()
                    },
                    proxy = proxy
                )
            }
        }
        val id = UUID.randomUUID().toString()
        val os = preferredOs ?: IdentityProfilePreset.DESKTOP_LINUX_X64
        val now = System.currentTimeMillis()
        return BrowserProfile(
            id = id,
            name = name.ifBlank { "Stealth ${os.shortLabel}" },
            colorTag = colorTag ?: ProfileColorTag.BLUE,
            geckoContextId = BrowserProfile.newContextId(id),
            createdAt = now,
            lastUsedAt = now,
            identityPreset = os,
            fingerprintingMode = FingerprintingMode.STANDARD,
            stealthModeEnabled = true,
            deterministicNoiseEnabled = false,
            profileSeed = FingerprintProfileEngine.generateProfileSeed(),
            screenPreset = ScreenProfilePreset.FHD_1080P,
            colorSchemeOverride = ColorSchemeOverride.SYSTEM,
            webRtcPolicy = if (proxy.isEnabled) WebRtcPolicy.DISABLE_NON_PROXIED_UDP else WebRtcPolicy.PUBLIC_INTERFACE_ONLY,
            timezoneOverride = proxy.lastCheckedTimezone,
            localeOverride = CountryLocaleMapper.localeForCountryCode(proxy.lastCheckedCountryCode),
            preventLanguageFingerprinting = true,
            spoofWebGlEnabled = true,
            spoofDeviceSpecsEnabled = true,
            blockSensorsAndBattery = true,
            proxy = proxy
        )
    }

    private fun assembleViaRust(
        preferredOs: IdentityProfilePreset?,
        proxy: ProxyConfig,
        preferredColor: ProfileColorTag?
    ): Pair<IdentityProfilePreset, JSONObject>? {
        val osIndex = when {
            preferredOs == null -> rng.nextInt(REALISTIC_OS_POOL.size)
            else -> REALISTIC_OS_POOL.indexOf(preferredOs).takeIf { it >= 0 }
                ?: REALISTIC_OS_POOL.indexOfFirst { it == IdentityProfilePreset.DESKTOP_LINUX_X64 }
        }
        val os = preferredOs ?: REALISTIC_OS_POOL[osIndex]
        val gpuPoolSize = DesktopGpuCatalog.optionsForPreset(os).size.coerceAtLeast(1)
        val args = JSONObject().apply {
            put("osIndex", osIndex)
            put("gpuIndex", rng.nextInt(gpuPoolSize))
            put("coresIndex", rng.nextInt(DesktopGpuCatalog.CPU_CORE_OPTIONS.size))
            put("screenIndex", rng.nextInt(6))
            put("colorIndex", preferredColor?.ordinal ?: rng.nextInt(ProfileColorTag.entries.size))
            put("proxyEnabled", proxy.isEnabled)
            put("proxyTimezone", proxy.lastCheckedTimezone)
            put("proxyCountryCode", proxy.lastCheckedCountryCode)
            if (proxy.lastCheckedLat != null) put("proxyLat", proxy.lastCheckedLat)
            if (proxy.lastCheckedLon != null) put("proxyLon", proxy.lastCheckedLon)
        }
        val result = RustCore.callOrNull("profile.generatorAssembly", args) ?: return null
        if (result.optString("gpuRenderer").isEmpty()) return null
        return os to result
    }

    fun randomizeFingerprint(existing: BrowserProfile): BrowserProfile {
        if (RustCore.available) {
            val assembled = assembleViaRust(null, existing.proxy, null)
            if (assembled != null) {
                val (os, result) = assembled
                return existing.copy(
                    identityPreset = os,
                    profileSeed = FingerprintProfileEngine.generateProfileSeed(),
                    webglRendererOverride = result.optString("gpuRenderer"),
                    hardwareConcurrencyOverride = result.optInt("cores"),
                    screenPreset = runCatching { ScreenProfilePreset.valueOf(result.optString("screenPreset")) }
                        .getOrDefault(existing.screenPreset)
                )
            }
        }
        return existing.copy(
            profileSeed = FingerprintProfileEngine.generateProfileSeed()
        )
    }
}

object CountryLocaleMapper {
    fun localeForCountryCode(countryCode: String?): String {
        if (RustCore.available) {
            return RustCore.callString(
                "locale.forCountryCode",
                JSONObject().put("countryCode", countryCode ?: JSONObject.NULL),
                "result"
            )
        }
        return ""
    }
}
