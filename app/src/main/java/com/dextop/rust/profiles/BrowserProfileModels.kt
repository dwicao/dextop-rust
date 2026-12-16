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
            type != ProxyType.DIRECT && host.trim().isNotEmpty() && port in 1..65535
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
        if (!isEnabled) return "Direct"
        val loc = buildList {
            if (lastCheckedCountryCode.isNotBlank()) add(lastCheckedCountryCode.uppercase(Locale.ROOT))
            if (lastCheckedIp.isNotBlank()) add(lastCheckedIp)
        }.joinToString(" · ")
        val endpoint = "$host:$port"
        val latency = if (lastCheckedLatencyMs >= 0L) " (${lastCheckedLatencyMs}ms)" else ""
        return if (loc.isNotBlank()) {
            "${type.shortLabel} · $loc$latency"
        } else {
            "${type.shortLabel} · $endpoint$latency"
        }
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
        if (!isEnabled) return ""
        val cc = lastCheckedCountryCode.trim().uppercase(Locale.ROOT)
        return if (cc.isNotEmpty()) "${type.shortLabel} $cc" else type.shortLabel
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
    private val SCHEME_REGEX = Regex("^([a-zA-Z0-9+.-]+)://(.+)$")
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
        val raw = rawInput.trim()
        if (raw.isEmpty()) return null

        val schemeMatch = SCHEME_REGEX.matchEntire(raw)
        val parsedType: ProxyType
        val remainder: String
        if (schemeMatch != null) {
            val scheme = schemeMatch.groupValues[1].lowercase(Locale.ROOT)
            parsedType = when (scheme) {
                "http" -> ProxyType.HTTP
                "https" -> ProxyType.HTTPS
                "socks", "socks5", "socks5h" -> ProxyType.SOCKS5
                "socks4", "socks4a" -> ProxyType.SOCKS4A
                else -> return null
            }
            remainder = schemeMatch.groupValues[2].trim().substringBefore('/')
        } else {
            parsedType = if (defaultType == ProxyType.DIRECT) ProxyType.HTTP else defaultType
            remainder = raw.substringBefore('/')
        }

        // Case 1: user:pass@host:port or user@host:port
        val atIdx = remainder.lastIndexOf('@')
        if (atIdx > 0) {
            val creds = remainder.substring(0, atIdx)
            val hostPort = remainder.substring(atIdx + 1)
            val (host, port) = parseHostPort(hostPort) ?: return null
            val colonIdx = creds.indexOf(':')
            val user = decodeUriComponent(if (colonIdx >= 0) creds.substring(0, colonIdx) else creds)
            val pass = decodeUriComponent(if (colonIdx >= 0) creds.substring(colonIdx + 1) else "")
            return ProxyConfig(
                type = parsedType,
                host = host,
                port = port,
                username = user,
                password = pass
            )
        }

        // Case 2: IPv6 bracket form [::1]:1080 or [::1]:1080:user:pass
        if (remainder.startsWith("[")) {
            val closeBracket = remainder.indexOf(']')
            if (closeBracket <= 1) return null
            val host = remainder.substring(1, closeBracket).trim()
            val after = remainder.substring(closeBracket + 1)
            if (!after.startsWith(":")) return null
            val parts = after.substring(1).split(':')
            val port = parts.firstOrNull()?.toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
            val user = parts.getOrNull(1).orEmpty()
            val pass = if (parts.size > 2) parts.drop(2).joinToString(":") else ""
            return ProxyConfig(type = parsedType, host = host, port = port, username = user, password = pass)
        }

        // Case 3: host:port or host:port:user:pass
        val parts = remainder.split(':')
        return when {
            parts.size == 2 -> {
                val host = parts[0].trim()
                val port = parts[1].trim().toIntOrNull() ?: return null
                if (host.isEmpty() || port !in 1..65535) return null
                ProxyConfig(type = parsedType, host = host, port = port)
            }
            parts.size >= 4 -> {
                val host = parts[0].trim()
                val port = parts[1].trim().toIntOrNull() ?: return null
                if (host.isEmpty() || port !in 1..65535) return null
                val user = parts[2]
                val pass = parts.drop(3).joinToString(":")
                ProxyConfig(type = parsedType, host = host, port = port, username = user, password = pass)
            }
            else -> null
        }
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
        if (rawLines.isBlank()) return emptyList()
        return rawLines.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") && !it.startsWith("//") }
            .mapNotNull { line -> parse(line, defaultType) }
            .toList()
    }

    private fun parseHostPort(raw: String): Pair<String, Int>? {
        val clean = raw.trim()
        if (clean.startsWith("[")) {
            val closeIdx = clean.indexOf(']')
            if (closeIdx <= 1) return null
            val host = clean.substring(1, closeIdx).trim()
            val portStr = clean.substring(closeIdx + 1).removePrefix(":")
            val port = portStr.toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
            return host to port
        }
        val colonIdx = clean.lastIndexOf(':')
        if (colonIdx <= 0) return null
        val host = clean.substring(0, colonIdx).trim()
        val port = clean.substring(colonIdx + 1).trim().toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
        if (host.isEmpty()) return null
        return host to port
    }

    private fun decodeUriComponent(raw: String): String =
        runCatching { URI("http://$raw@localhost").userInfo ?: raw }.getOrDefault(raw)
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
        return enabled &&
            !latitude.isNaN() && !longitude.isNaN() &&
            latitude in -90.0..90.0 &&
            longitude in -180.0..180.0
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
        val safeAcc = accuracyMeters.coerceIn(10.0, 50_000.0)
        val latStr = String.format(Locale.US, "%.6f", latitude)
        val lonStr = String.format(Locale.US, "%.6f", longitude)
        val accStr = String.format(Locale.US, "%.1f", safeAcc)
        return """data:application/json,{"location":{"lat":$latStr,"lng":$lonStr},"accuracy":$accStr}"""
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

    val WINDOWS_GPUS = listOf(
        GpuOption("RTX 3060 (D3D11)", "ANGLE (NVIDIA, NVIDIA GeForce RTX 3060 Direct3D11 vs_5_0 ps_5_0, D3D11)"),
        GpuOption("RTX 4070 (D3D11)", "ANGLE (NVIDIA, NVIDIA GeForce RTX 4070 Direct3D11 vs_5_0 ps_5_0, D3D11)"),
        GpuOption("RTX 4060 (D3D11)", "ANGLE (NVIDIA, NVIDIA GeForce RTX 4060 Direct3D11 vs_5_0 ps_5_0, D3D11)"),
        GpuOption("GTX 1660 SUPER", "ANGLE (NVIDIA, NVIDIA GeForce GTX 1660 SUPER Direct3D11 vs_5_0 ps_5_0, D3D11)"),
        GpuOption("Intel Iris Xe", "ANGLE (Intel, Intel(R) Iris(R) Xe Graphics Direct3D11 vs_5_0 ps_5_0, D3D11)"),
        GpuOption("Intel UHD 630", "ANGLE (Intel, Intel(R) UHD Graphics 630 Direct3D11 vs_5_0 ps_5_0, D3D11)"),
        GpuOption("AMD RX 6700 XT", "ANGLE (AMD, AMD Radeon RX 6700 XT Direct3D11 vs_5_0 ps_5_0, D3D11)")
    )

    val MACOS_GPUS = listOf(
        GpuOption("Apple M2", "Apple M2"),
        GpuOption("Apple M3", "Apple M3"),
        GpuOption("Apple M1", "Apple M1"),
        GpuOption("Apple M1 Pro", "Apple M1 Pro"),
        GpuOption("Apple M2 Pro", "Apple M2 Pro"),
        GpuOption("Intel Iris Plus 645", "Intel(R) Iris(TM) Plus Graphics 645")
    )

    val LINUX_GPUS = listOf(
        GpuOption("Mesa Intel UHD 630", "Mesa Intel(R) UHD Graphics 630 (CFL GT2)"),
        GpuOption("Mesa Intel Iris Xe", "Mesa Intel(R) Xe Graphics (TGL GT2)"),
        GpuOption("Mesa Intel HD 620", "Mesa Intel(R) HD Graphics 620 (KBL GT2)"),
        GpuOption("AMD Radeon RX 6600", "AMD Radeon RX 6600 (radeonsi, navi23, LLVM 17.0.6, DRM 3.54)"),
        GpuOption("AMD Radeon Graphics", "AMD Radeon Graphics (radeonsi, renoir, LLVM 17.0.6, DRM 3.54)")
    )

    val CPU_CORE_OPTIONS = listOf(4, 6, 8, 12, 16)

    fun optionsForPreset(preset: IdentityProfilePreset): List<GpuOption> = when (preset) {
        IdentityProfilePreset.DESKTOP_WINDOWS_11 -> WINDOWS_GPUS
        IdentityProfilePreset.DESKTOP_MACOS -> MACOS_GPUS
        IdentityProfilePreset.NATIVE_STEALTH_LINUX,
        IdentityProfilePreset.DESKTOP_LINUX_X64 -> LINUX_GPUS
    }

    fun shortLabelFor(preset: IdentityProfilePreset, renderer: String): String {
        if (RustCore.available) {
            return RustCore.callString(
                "gpu.shortLabelFor",
                JSONObject().put("preset", preset.name).put("renderer", renderer),
                "result"
            )
        }
        if (renderer.isBlank()) return optionsForPreset(preset).first().shortLabel
        return optionsForPreset(preset).firstOrNull { it.renderer == renderer }?.shortLabel
            ?: renderer.take(28)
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
        } else if (hardwareConcurrencyOverride in 2..32) {
            hardwareConcurrencyOverride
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
        return "${identityPreset.shortLabel} · $effectiveGpuLabel · ${effectiveHardwareConcurrency}c · $screen"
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
        val base = label.trim().ifBlank { "${proxy.type.shortLabel} · ${proxy.host}:${proxy.port}" }
        val cc = proxy.lastCheckedCountryCode.trim().uppercase(Locale.ROOT)
        return if (cc.isNotEmpty() && !base.contains(cc)) "$base [$cc]" else base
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

    private val REALISTIC_DESKTOP_SCREENS = listOf(
        ScreenProfilePreset.FHD_1080P,
        ScreenProfilePreset.FHD_1080P,
        ScreenProfilePreset.QHD_1440P,
        ScreenProfilePreset.LAPTOP_1536,
        ScreenProfilePreset.LAPTOP_1440,
        ScreenProfilePreset.LAPTOP_1366
    )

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
        val id = UUID.randomUUID().toString()
        val os = preferredOs ?: REALISTIC_OS_POOL[rng.nextInt(REALISTIC_OS_POOL.size)]
        val gpuPool = DesktopGpuCatalog.optionsForPreset(os)
        val gpu = gpuPool[rng.nextInt(gpuPool.size)]
        val cores = DesktopGpuCatalog.CPU_CORE_OPTIONS[rng.nextInt(DesktopGpuCatalog.CPU_CORE_OPTIONS.size)]
        val screen = REALISTIC_DESKTOP_SCREENS[rng.nextInt(REALISTIC_DESKTOP_SCREENS.size)]
        val color = colorTag ?: ProfileColorTag.entries[rng.nextInt(ProfileColorTag.entries.size)]
        val now = System.currentTimeMillis()
        return BrowserProfile(
            id = id,
            name = name.ifBlank { "Stealth ${os.shortLabel}" },
            colorTag = color,
            geckoContextId = BrowserProfile.newContextId(id),
            createdAt = now,
            lastUsedAt = now,
            identityPreset = os,
            fingerprintingMode = FingerprintingMode.STANDARD,
            stealthModeEnabled = true,
            deterministicNoiseEnabled = false,
            profileSeed = FingerprintProfileEngine.generateProfileSeed(),
            screenPreset = screen,
            colorSchemeOverride = ColorSchemeOverride.SYSTEM,
            webRtcPolicy = if (proxy.isEnabled) WebRtcPolicy.DISABLE_NON_PROXIED_UDP else WebRtcPolicy.PUBLIC_INTERFACE_ONLY,
            timezoneOverride = proxy.lastCheckedTimezone,
            localeOverride = CountryLocaleMapper.localeForCountryCode(proxy.lastCheckedCountryCode),
            preventLanguageFingerprinting = true,
            spoofWebGlEnabled = true,
            webglRendererOverride = gpu.renderer,
            spoofDeviceSpecsEnabled = true,
            hardwareConcurrencyOverride = cores,
            blockSensorsAndBattery = true,
            geolocation = if (proxy.lastCheckedLat != null && proxy.lastCheckedLon != null) {
                GeolocationSpoof(true, proxy.lastCheckedLat, proxy.lastCheckedLon, 120.0)
            } else {
                GeolocationSpoof()
            },
            proxy = proxy
        )
    }

    fun randomizeFingerprint(existing: BrowserProfile): BrowserProfile {
        val os = REALISTIC_OS_POOL[rng.nextInt(REALISTIC_OS_POOL.size)]
        val gpuPool = DesktopGpuCatalog.optionsForPreset(os)
        val gpu = gpuPool[rng.nextInt(gpuPool.size)]
        val cores = DesktopGpuCatalog.CPU_CORE_OPTIONS[rng.nextInt(DesktopGpuCatalog.CPU_CORE_OPTIONS.size)]
        val screen = REALISTIC_DESKTOP_SCREENS[rng.nextInt(REALISTIC_DESKTOP_SCREENS.size)]
        return existing.copy(
            identityPreset = os,
            profileSeed = FingerprintProfileEngine.generateProfileSeed(),
            webglRendererOverride = gpu.renderer,
            hardwareConcurrencyOverride = cores,
            screenPreset = screen
        )
    }
}

object CountryLocaleMapper {
    private val MAP = mapOf(
        "US" to "en-US",
        "GB" to "en-GB",
        "UK" to "en-GB",
        "CA" to "en-CA",
        "AU" to "en-AU",
        "NZ" to "en-NZ",
        "IE" to "en-IE",
        "SG" to "en-SG",
        "ID" to "id-ID",
        "MY" to "ms-MY",
        "PH" to "en-PH",
        "IN" to "en-IN",
        "DE" to "de-DE",
        "AT" to "de-AT",
        "CH" to "de-CH",
        "FR" to "fr-FR",
        "BE" to "fr-BE",
        "NL" to "nl-NL",
        "ES" to "es-ES",
        "MX" to "es-MX",
        "AR" to "es-AR",
        "IT" to "it-IT",
        "PT" to "pt-PT",
        "BR" to "pt-BR",
        "JP" to "ja-JP",
        "KR" to "ko-KR",
        "TW" to "zh-TW",
        "HK" to "zh-HK",
        "CN" to "zh-CN",
        "VN" to "vi-VN",
        "TH" to "th-TH",
        "PL" to "pl-PL",
        "SE" to "sv-SE",
        "NO" to "nb-NO",
        "DK" to "da-DK",
        "FI" to "fi-FI",
        "CZ" to "cs-CZ",
        "TR" to "tr-TR",
        "RU" to "ru-RU",
        "UA" to "uk-UA",
        "AE" to "en-AE",
        "SA" to "ar-SA",
        "ZA" to "en-ZA"
    )

    fun localeForCountryCode(countryCode: String?): String {
        if (RustCore.available) {
            return RustCore.callString(
                "locale.forCountryCode",
                JSONObject().put("countryCode", countryCode ?: JSONObject.NULL),
                "result"
            )
        }
        val code = countryCode?.trim()?.uppercase(Locale.ROOT).orEmpty()
        if (code.isEmpty()) return ""
        return MAP[code] ?: "en-US"
    }
}
