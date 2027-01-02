package com.dextop.rust.adblock

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.os.Handler
import android.os.Looper
import com.dextop.rust.BuildConfig
import com.dextop.rust.PackedReader
import com.dextop.rust.RustCore
import com.dextop.rust.data.RustStore
import com.dextop.rust.crash.CrashLogger
import com.dextop.rust.crash.WebDebugLogger
import com.dextop.rust.profiles.BrowserProfile
import com.dextop.rust.profiles.GeolocationSpoof
import com.dextop.rust.profiles.LocalProxyBridge
import com.dextop.rust.profiles.ProxyConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.mozilla.geckoview.ContentBlocking
import org.mozilla.geckoview.ExperimentalGeckoViewApi
import org.mozilla.geckoview.GeckoPreferenceController
import org.mozilla.geckoview.GeckoResult
import org.mozilla.geckoview.GeckoRuntime
import org.mozilla.geckoview.GeckoRuntimeSettings
import org.mozilla.geckoview.WebExtension
import java.util.Locale
import java.util.Properties
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicReference

enum class FingerprintingMode(val label: String) {
    OFF("Off (Identity & Network Only)"),
    STANDARD("Zero-Tamper Native (Recommended)"),
    NATIVE_HARDENED("Engine RFP Shield (C++ Randomization)"),
    STRICT("Strict Tor-Style RFP");

    companion object {
        fun fromStored(raw: String?): FingerprintingMode =
            entries.firstOrNull { it.name.equals(raw, ignoreCase = true) } ?: STANDARD
    }
}

enum class SecureDnsMode(val label: String, val trrMode: Int) {
    OFF("Off (System DNS)", GeckoRuntimeSettings.TRR_MODE_OFF),
    AUTOMATIC("Automatic (DoH First)", GeckoRuntimeSettings.TRR_MODE_FIRST),
    STRICT("Strict (DoH Only)", GeckoRuntimeSettings.TRR_MODE_ONLY);

    companion object {
        fun fromStored(raw: String?): SecureDnsMode =
            entries.firstOrNull { it.name.equals(raw, ignoreCase = true) } ?: AUTOMATIC
    }
}

enum class HttpsOnlyMode(val label: String, val shortLabel: String, val geckoValue: Int) {
    OFF("Off (Allow HTTP)", "Off", GeckoRuntimeSettings.ALLOW_ALL),
    PRIVATE_ONLY("Private Tabs Only (Recommended)", "Private Only", GeckoRuntimeSettings.HTTPS_ONLY_PRIVATE),
    ALL_SITES("All Sites (Strict HTTPS-Only)", "All Sites", GeckoRuntimeSettings.HTTPS_ONLY);

    companion object {
        fun fromStored(raw: String?): HttpsOnlyMode =
            entries.firstOrNull { it.name.equals(raw, ignoreCase = true) } ?: PRIVATE_ONLY
    }
}

enum class SecureDnsProvider(val label: String, val dohUri: String) {
    CLOUDFLARE("Cloudflare", "https://mozilla.cloudflare-dns.com/dns-query"),
    QUAD9("Quad9", "https://dns.quad9.net/dns-query"),
    ADGUARD("AdGuard DNS", "https://dns.adguard-dns.com/dns-query"),
    NEXTDNS("NextDNS", "https://firefox.dns.nextdns.io/"),
    GOOGLE("Google Public DNS", "https://dns.google/dns-query"),
    CUSTOM("Custom URL", "");

    companion object {
        fun fromStored(raw: String?): SecureDnsProvider =
            entries.firstOrNull { it.name.equals(raw, ignoreCase = true) } ?: CLOUDFLARE
    }
}

enum class ObliviousDnsPreset(
    val label: String,
    val shortLabel: String,
    val relayUri: String,
    val configUri: String,
    val targetUri: String
) {
    FASTLY_CLOUDFLARE(
        label = "Fastly Relay → Cloudflare DoOH",
        shortLabel = "Cloudflare DoOH",
        relayUri = "https://dooh.waterfox.net/",
        configUri = "https://dooh.cloudflare-dns.com/.well-known/doohconfig",
        targetUri = "https://dooh.cloudflare-dns.com/dns-query"
    ),
    CUSTOM(
        label = "Custom OHTTP Relay & Target",
        shortLabel = "Custom",
        relayUri = "",
        configUri = "",
        targetUri = ""
    );

    companion object {
        fun fromStored(raw: String?): ObliviousDnsPreset =
            entries.firstOrNull { it.name.equals(raw, ignoreCase = true) } ?: FASTLY_CLOUDFLARE
    }
}

enum class GlobalDarkModePolicy(val label: String) {
    AUTO("Auto (Phone)"),
    ALWAYS_ON("Always On"),
    OFF("Off");

    companion object {
        fun fromStored(raw: String?, legacyForceDark: Boolean = false): GlobalDarkModePolicy =
            when (raw?.trim()?.uppercase()) {
                "AUTO" -> AUTO
                "ALWAYS_ON", "ON" -> ALWAYS_ON
                "OFF" -> OFF
                else -> if (legacyForceDark) ALWAYS_ON else AUTO
            }
    }
}

data class SiteDarkStatus(
    val host: String,
    val state: String,
    val detectedTheme: String
)

data class AdblockStatus(
    val globalEnabled: Boolean = true,
    val cosmeticEnabled: Boolean = true,
    val indonesianEnabled: Boolean = true,
    val sponsorBlockEnabled: Boolean = true,
    val blockYoutubeShortsEnabled: Boolean = false,
    val strictEtpEnabled: Boolean = false,
    val httpsOnlyMode: HttpsOnlyMode = HttpsOnlyMode.PRIVATE_ONLY,
    val privateLockEnabled: Boolean = false,
    val globalDarkModePolicy: GlobalDarkModePolicy = GlobalDarkModePolicy.AUTO,
    val fingerprintingMode: FingerprintingMode = FingerprintingMode.STANDARD,
    val stealthModeEnabled: Boolean = true,
    val preventLanguageFingerprinting: Boolean = true,
    val identityPreset: IdentityProfilePreset = IdentityProfilePreset.NATIVE_STEALTH_LINUX,
    val deterministicNoiseEnabled: Boolean = false,
    val profileSeed: String = "",
    val screenPreset: ScreenProfilePreset = ScreenProfilePreset.DEVICE_DEX,
    val colorSchemeOverride: ColorSchemeOverride = ColorSchemeOverride.SYSTEM,
    val webRtcPolicy: WebRtcPolicy = WebRtcPolicy.PUBLIC_INTERFACE_ONLY,
    val timezoneOverride: String = "",
    val localeOverride: String = "",
    val spoofWebGlEnabled: Boolean = true,
    val webglRendererOverride: String = "",
    val spoofDeviceSpecsEnabled: Boolean = true,
    val hardwareConcurrencyOverride: Int = 0,
    val blockSensorsAndBattery: Boolean = true,
    val customUserAgent: String = "",
    val geolocation: GeolocationSpoof = GeolocationSpoof(),
    val activeProxy: ProxyConfig = ProxyConfig(),
    val secureDnsMode: SecureDnsMode = SecureDnsMode.AUTOMATIC,
    val secureDnsProvider: SecureDnsProvider = SecureDnsProvider.CLOUDFLARE,
    val customDohUri: String = "",
    val obliviousHttpDnsEnabled: Boolean = false,
    val obliviousDnsPreset: ObliviousDnsPreset = ObliviousDnsPreset.FASTLY_CLOUDFLARE,
    val customOhttpRelayUri: String = "",
    val customOhttpConfigUri: String = "",
    val customOhttpTargetUri: String = "",
    val totalBlockedSession: Long = 0L,
    val sessionBytesSaved: Long = 0L,
    val sessionTimeSavedMs: Long = 0L,
    val lifetimeAdsBlocked: Long = 0L,
    val lifetimeTrackersBlocked: Long = 0L,
    val lifetimeFingerprintingBlocked: Long = 0L,
    val lifetimeBytesSaved: Long = 0L,
    val lifetimeTimeSavedMs: Long = 0L,
    val topBlockedDomains: Map<String, Int> = emptyMap(),
    val allowlistedHosts: Set<String> = emptySet(),
    val ohttpBypassDomains: Set<String> = emptySet(),
    val customBlockedDomains: Set<String> = emptySet(),
    val blockedByPageHost: Map<String, PageBlockStats> = emptyMap()
) {
    val lifetimeTotalBlocked: Long
        get() = lifetimeAdsBlocked + lifetimeTrackersBlocked

    val activeDohUri: String
        get() = if (secureDnsProvider == SecureDnsProvider.CUSTOM) {
            customDohUri.trim()
        } else {
            secureDnsProvider.dohUri
        }

    val activeOhttpRelayUri: String
        get() = if (obliviousDnsPreset == ObliviousDnsPreset.CUSTOM) {
            customOhttpRelayUri.trim()
        } else {
            obliviousDnsPreset.relayUri
        }

    val activeOhttpConfigUri: String
        get() = if (obliviousDnsPreset == ObliviousDnsPreset.CUSTOM) {
            customOhttpConfigUri.trim()
        } else {
            obliviousDnsPreset.configUri
        }

    val activeOhttpTargetUri: String
        get() = if (obliviousDnsPreset == ObliviousDnsPreset.CUSTOM) {
            customOhttpTargetUri.trim()
        } else {
            obliviousDnsPreset.targetUri
        }

    val isOhttpDnsActive: Boolean
        get() = secureDnsMode != SecureDnsMode.OFF &&
            obliviousHttpDnsEnabled &&
            activeOhttpRelayUri.isNotBlank() &&
            activeOhttpConfigUri.isNotBlank() &&
            activeOhttpTargetUri.isNotBlank()

    val effectiveTrrFallbackUri: String
        get() = if (isOhttpDnsActive) {
            activeDohUri.ifBlank { activeOhttpTargetUri }
        } else {
            activeDohUri
        }

    /**
     * Fail-closed TRR mode: Oblivious HTTP is pointless if a single slow query can fall back
     * to plaintext system DNS (TRR_FIRST), which is exactly what DNS leak tests flood for.
     * When OHTTP is active, Gecko must never touch the OS resolver — if the relay/target
     * is unreachable, lookups fail instead of leaking.
     */
    val effectiveTrrMode: Int
        get() = if (isOhttpDnsActive) {
            GeckoRuntimeSettings.TRR_MODE_ONLY
        } else {
            secureDnsMode.trrMode
        }

    fun toShieldConfig(desktopMode: Boolean): FingerprintShieldConfig = FingerprintShieldConfig(
        desktopMode = desktopMode,
        stealthModeEnabled = stealthModeEnabled,
        fingerprintingMode = fingerprintingMode,
        identityPreset = identityPreset,
        deterministicNoiseEnabled = deterministicNoiseEnabled,
        profileSeed = profileSeed,
        screenPreset = screenPreset,
        colorSchemeOverride = colorSchemeOverride,
        webRtcPolicy = webRtcPolicy,
        timezoneOverride = timezoneOverride,
        localeOverride = localeOverride,
        preventLanguageFingerprinting = preventLanguageFingerprinting,
        spoofWebGlEnabled = spoofWebGlEnabled,
        webglRendererOverride = webglRendererOverride,
        spoofDeviceSpecsEnabled = spoofDeviceSpecsEnabled,
        hardwareConcurrencyOverride = hardwareConcurrencyOverride,
        blockSensorsAndBattery = blockSensorsAndBattery,
        geolocationEnabled = geolocation.isValid(),
        geolocationLat = geolocation.latitude,
        geolocationLon = geolocation.longitude,
        geolocationAccuracyMeters = geolocation.accuracyMeters,
        proxyActive = activeProxy.isEnabled,
        customUserAgent = customUserAgent
    )
}

data class PageBlockStats(
    val count: Int = 0,
    val recentDomains: List<String> = emptyList()
)

/**
 * Coordinates Dextop's Brave-style Shields:
 * 1) Built-in GeckoView WebExtension (network + cosmetic + YouTube Shorts + Brave-style FP & language farbling)
 * 2) GeckoView native ContentBlocking + FingerprintingProtection + Trusted Recursive Resolver (Secure DNS / DoH)
 * 3) Persistent lifetime stats (ads/trackers blocked, bandwidth saved, time saved)
 */
class AdblockManager(context: Context) {

    companion object {
        const val EXTENSION_ID = "adblock@dextop.browser"
        const val EXTENSION_URI = "resource://android/assets/extensions/dextop_adblock/"
        const val NATIVE_APP_ID = "dextopAdblock"

        // GeckoView 162's EventDispatcher rejects raw org.json.JSONObject replies with
        // "Error: Invalid event data for callback"; serialize sync/async JSON replies as String.
        internal fun serializeMessageReply(payload: JSONObject): String = payload.toString()

        private const val PREFS_NAME = "dextop_adblock_prefs"
        private const val KEY_GLOBAL_ENABLED = "global_enabled"
        private const val KEY_COSMETIC_ENABLED = "cosmetic_enabled"
        private const val KEY_BRAVE_COSMETIC_ENABLED = "brave_cosmetic_enabled"
        private const val KEY_INDONESIAN_ENABLED = "indonesian_enabled"
        private const val KEY_SPONSORBLOCK_ENABLED = "sponsorblock_enabled"
        private const val KEY_BLOCK_YOUTUBE_SHORTS = "block_youtube_shorts"
        private const val KEY_STRICT_ETP = "strict_etp"
        private const val KEY_HTTPS_ONLY_MODE = "https_only_mode"
        private const val KEY_PRIVATE_LOCK_ENABLED = "private_lock_enabled"
        private const val KEY_GLOBAL_FORCE_DARK_MODE = "global_force_dark_mode"
        private const val KEY_GLOBAL_DARK_MODE_POLICY = "global_dark_mode_policy"
        private const val KEY_FINGERPRINTING_MODE = "fingerprinting_mode"
        private const val KEY_STEALTH_MODE = "stealth_mode_enabled"
        private const val KEY_PREVENT_LANG_FP = "prevent_lang_fp"
        private const val KEY_IDENTITY_PRESET = "fp_identity_preset"
        private const val KEY_DETERMINISTIC_NOISE = "fp_deterministic_noise"
        private const val KEY_PROFILE_SEED = "fp_profile_seed"
        private const val KEY_SCREEN_PRESET = "fp_screen_preset"
        private const val KEY_COLOR_SCHEME_OVERRIDE = "fp_color_scheme_override"
        private const val KEY_WEBRTC_POLICY = "fp_webrtc_policy"
        private const val KEY_TIMEZONE_OVERRIDE = "fp_timezone_override"
        private const val KEY_LOCALE_OVERRIDE = "fp_locale_override"
        private const val KEY_SPOOF_WEBGL = "fp_spoof_webgl"
        private const val KEY_SPOOF_DEVICE_SPECS = "fp_spoof_device_specs"
        private const val KEY_BLOCK_SENSORS_BATTERY = "fp_block_sensors_battery"
        private const val KEY_SECURE_DNS_MODE = "secure_dns_mode"
        private const val KEY_SECURE_DNS_PROVIDER = "secure_dns_provider"
        private const val KEY_CUSTOM_DOH_URI = "custom_doh_uri"
        private const val KEY_OHTTP_DNS_ENABLED = "ohttp_dns_enabled"
        private const val KEY_OHTTP_DNS_PRESET = "ohttp_dns_preset"
        private const val KEY_CUSTOM_OHTTP_RELAY_URI = "custom_ohttp_relay_uri"
        private const val KEY_CUSTOM_OHTTP_CONFIG_URI = "custom_ohttp_config_uri"
        private const val KEY_CUSTOM_OHTTP_TARGET_URI = "custom_ohttp_target_uri"
        private const val KEY_LIFETIME_ADS = "lifetime_ads_blocked"
        private const val KEY_LIFETIME_TRACKERS = "lifetime_trackers_blocked"
        private const val KEY_LIFETIME_FP = "lifetime_fp_blocked"
        private const val KEY_LIFETIME_BYTES = "lifetime_bytes_saved"
        private const val KEY_LIFETIME_TIME_MS = "lifetime_time_saved_ms"
        private const val KEY_TOP_BLOCKED_DOMAINS = "top_blocked_domains_json"
        private const val KEY_ALLOWLIST = "allowlisted_hosts"
        private const val KEY_OHTTP_BYPASS = "ohttp_bypass_domains"
        private const val MAX_OHTTP_BYPASS_DOMAINS = 64
        internal const val KEY_CUSTOM_RULES = "custom_blocked_domains"
        internal const val KEY_CUSTOM_COSMETIC_RULES = "custom_cosmetic_rules"
        private const val MAX_RECENT_DOMAINS = 25
        private const val MAX_TOP_DOMAINS = 40

        internal fun shouldSkipPrefSync(hasAttachedRuntime: Boolean, specsUnchanged: Boolean): Boolean =
            hasAttachedRuntime && specsUnchanged

        internal fun scopedPrefKey(profileId: String, baseKey: String): String {
            if (com.dextop.rust.RustCore.available) {
                val args = org.json.JSONObject().apply {
                    put("profileId", profileId)
                    put("baseKey", baseKey)
                }
                return com.dextop.rust.RustCore.callString("repo.scopedKey", args, "result")
            }
            return baseKey
        }

        val DEFAULT_SPONSORBLOCK_CATEGORIES = listOf(
            "sponsor",
            "selfpromo",
            "interaction",
            "intro",
            "outro",
            "music_offtopic",
            "preview",
            "filler",
            "poi_highlight"
        )

        val DEFAULT_SPONSORBLOCK_ACTION_TYPES = listOf("skip", "mute", "full", "poi")

        fun isValidHttpsEndpoint(rawUrl: String): Boolean {
            if (com.dextop.rust.RustCore.available) {
                val args = org.json.JSONObject().put("raw", rawUrl)
                val result = com.dextop.rust.RustCore.callOrNull("adblock.isValidHttpsEndpoint", args)
                if (result != null) return result.optBoolean("result")
            }
            return false
        }

        /**
         * Builds Gecko TRR Oblivious HTTP (DoOH) preferences.
         * OHTTP encapsulates DNS queries in a POST body (useGET = false) and routes them
         * through an intermediate OHTTP relay so neither relay nor target sees both IP and query.
         */
        fun buildObliviousDnsGeckoPrefs(
            status: AdblockStatus,
            relayUriOverride: String? = null
        ): List<GeckoPrefSpec> {
            if (com.dextop.rust.RustCore.available) {
                val bypass = org.json.JSONArray().apply { status.ohttpBypassDomains.forEach { put(it) } }
                val args = org.json.JSONObject().apply {
                    put("isActive", status.isOhttpDnsActive)
                    if (relayUriOverride != null) put("relayOverride", relayUriOverride)
                    put("statusRelay", status.activeOhttpRelayUri)
                    put("configUri", status.activeOhttpConfigUri)
                    put("targetUri", status.activeOhttpTargetUri)
                    put("bypassDomains", bypass)
                }
                val result = com.dextop.rust.RustCore.callOrNull("adblock.obliviousDnsPrefs", args)
                if (result != null) {
                    val arr = result.optJSONArray("prefs") ?: org.json.JSONArray()
                    return List(arr.length()) { idx ->
                        val entry = arr.optJSONObject(idx) ?: org.json.JSONObject()
                        val value = if (entry.isNull("value")) null else entry.optJSONObject("value")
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
            }
            return listOf(GeckoPrefSpec("network.trr.use_ohttp", GeckoPrefValue.Bool(false)))
        }

        data class StartupFingerprintEnv(
            val timezoneOverride: String = "",
            val localeOverride: String = ""
        )

        data class ContentBlockingSpec(
            val antiTracking: Int,
            val etpLevel: Int,
            val etpCategory: Int,
            val strictSocialTrackingProtection: Boolean,
            val cookiePurging: Boolean,
            val queryParameterStrippingEnabled: Boolean
        )

        /**
         * Resolves GeckoView ContentBlocking policy flags from [status].
         *
         * Excludes [ContentBlocking.AntiTracking.CONTENT] (`content-track-digest256`) even when
         * Strict ETP is enabled because standalone GeckoView lacks Firefox's RemoteSettings
         * skip-URL exemptions, causing `CONTENT` to hard-block major script/font CDNs such as
         * `cdn.jsdelivr.net` (`video.js`) and `fonts.gstatic.com`.
         */
        fun resolveContentBlockingSpec(status: AdblockStatus): ContentBlockingSpec {
            if (com.dextop.rust.RustCore.available) {
                val constants = org.json.JSONObject()
                    .put("atDefault", ContentBlocking.AntiTracking.DEFAULT)
                    .put("atStrict", ContentBlocking.AntiTracking.STRICT)
                    .put("atContent", ContentBlocking.AntiTracking.CONTENT)
                    .put("atStp", ContentBlocking.AntiTracking.STP)
                    .put("atFingerprinting", ContentBlocking.AntiTracking.FINGERPRINTING)
                    .put("etpStrict", ContentBlocking.EtpLevel.STRICT)
                    .put("etpDefault", ContentBlocking.EtpLevel.DEFAULT)
                    .put("catCustom", ContentBlocking.EtpCategory.CUSTOM)
                    .put("catStandard", ContentBlocking.EtpCategory.STANDARD)
                val spec = com.dextop.rust.RustCore.call(
                    "adblock.contentBlockingSpec",
                    org.json.JSONObject()
                        .put("strictEtp", status.strictEtpEnabled)
                        .put("fingerprintingOff", status.fingerprintingMode == FingerprintingMode.OFF)
                        .put("constants", constants)
                ).getJSONObject("spec")
                return ContentBlockingSpec(
                    antiTracking = spec.optInt("antiTracking"),
                    etpLevel = spec.optInt("etpLevel"),
                    etpCategory = spec.optInt("etpCategory"),
                    strictSocialTrackingProtection = spec.optBoolean("strictSocialTrackingProtection"),
                    cookiePurging = spec.optBoolean("cookiePurging"),
                    queryParameterStrippingEnabled = spec.optBoolean("queryParameterStrippingEnabled")
                )
            }
            val strictEtp = status.strictEtpEnabled
            val fpFlag = if (status.fingerprintingMode != FingerprintingMode.OFF) {
                ContentBlocking.AntiTracking.FINGERPRINTING
            } else {
                0
            }
            val strictAntiTracking =
                (ContentBlocking.AntiTracking.STRICT and ContentBlocking.AntiTracking.CONTENT.inv()) or
                    ContentBlocking.AntiTracking.STP
            val antiTracking =
                (if (strictEtp) strictAntiTracking else ContentBlocking.AntiTracking.DEFAULT) or fpFlag
            return ContentBlockingSpec(
                antiTracking = antiTracking,
                etpLevel = if (strictEtp) ContentBlocking.EtpLevel.STRICT else ContentBlocking.EtpLevel.DEFAULT,
                etpCategory = if (strictEtp) ContentBlocking.EtpCategory.CUSTOM else ContentBlocking.EtpCategory.STANDARD,
                strictSocialTrackingProtection = strictEtp,
                cookiePurging = strictEtp,
                queryParameterStrippingEnabled = strictEtp
            )
        }

        fun buildContentBlockingSettings(status: AdblockStatus): ContentBlocking.Settings {
            val spec = resolveContentBlockingSpec(status)
            return ContentBlocking.Settings.Builder()
                .antiTracking(spec.antiTracking)
                .safeBrowsing(ContentBlocking.SafeBrowsing.DEFAULT)
                .cookieBehavior(ContentBlocking.CookieBehavior.ACCEPT_FIRST_PARTY_AND_ISOLATE_OTHERS)
                .cookieBehaviorPrivateMode(ContentBlocking.CookieBehavior.ACCEPT_FIRST_PARTY_AND_ISOLATE_OTHERS)
                .enhancedTrackingProtectionLevel(spec.etpLevel)
                .enhancedTrackingProtectionCategory(spec.etpCategory)
                .strictSocialTrackingProtection(spec.strictSocialTrackingProtection)
                .cookiePurging(spec.cookiePurging)
                .queryParameterStrippingEnabled(spec.queryParameterStrippingEnabled)
                .queryParameterStrippingPrivateBrowsingEnabled(true)
                .emailTrackerBlockingPrivateMode(true)
                .build()
        }

        fun applyContentBlockingSettings(target: ContentBlocking.Settings, status: AdblockStatus) {
            val spec = resolveContentBlockingSpec(status)
            target.setAntiTracking(spec.antiTracking)
            target.setSafeBrowsing(ContentBlocking.SafeBrowsing.DEFAULT)
            target.setCookieBehavior(ContentBlocking.CookieBehavior.ACCEPT_FIRST_PARTY_AND_ISOLATE_OTHERS)
            target.setCookieBehaviorPrivateMode(ContentBlocking.CookieBehavior.ACCEPT_FIRST_PARTY_AND_ISOLATE_OTHERS)
            target.setEnhancedTrackingProtectionLevel(spec.etpLevel)
            target.setEnhancedTrackingProtectionCategory(spec.etpCategory)
            target.setStrictSocialTrackingProtection(spec.strictSocialTrackingProtection)
            target.setCookiePurging(spec.cookiePurging)
            target.setQueryParameterStrippingEnabled(spec.queryParameterStrippingEnabled)
            target.setQueryParameterStrippingPrivateBrowsingEnabled(true)
            target.setEmailTrackerBlockingPrivateBrowsing(true)
        }

        /**
         * Fast process-safe reader invoked in DextopApp.onCreate() before Gecko child processes fork,
         * allowing TZ & Locale to be exported to ICU/SpiderMonkey natively across main and :tab processes.
         */
        fun readStartupEnv(context: Context): StartupFingerprintEnv {
            val text = RustStore.readStartupPropsText(context) ?: return StartupFingerprintEnv()
            return runCatching {
                val props = Properties()
                props.load(java.io.StringReader(text))
                StartupFingerprintEnv(
                    timezoneOverride = FingerprintProfileEngine.normalizeTimezoneId(
                        props.getProperty("timezoneOverride")
                    ),
                    localeOverride = FingerprintProfileEngine.normalizeLocaleTag(
                        props.getProperty("localeOverride")
                    )
                )
            }.getOrDefault(StartupFingerprintEnv())
        }
    }

    private val mainLooperHandler = Handler(Looper.getMainLooper())
    @Volatile
    private var lastDesktopModeForSync: Boolean = true

    private val appContext: Context = context.applicationContext

    private val prefs: SharedPreferences =
        RustStore.sharedPrefs(appContext, PREFS_NAME)

    // Declared BEFORE _status: property initializers run in textual order, and any code
    // reached during _status initialization must not read still-uninitialized properties.
    // (The v1.0.61 startup crash was exactly this: scopedPrefKey(activeProfileId, ...) in
    // loadInitialStatus() while both were still null.)
    @Volatile
    private var activeProfileId: String = BrowserProfile.DEFAULT_PROFILE_ID

    private val _status = MutableStateFlow(loadInitialStatus())
    val status: StateFlow<AdblockStatus> = _status.asStateFlow()

    private val filterListRepository = FilterListRepository(appContext, prefs) { snapshot ->
        pushFilterSyncMetaToExtension(snapshot)
    }
    val filterListState: StateFlow<FilterListSummaryState> = filterListRepository.state

    private val pageStatsMap = object : java.util.LinkedHashMap<String, PageBlockStats>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, PageBlockStats>?): Boolean =
            size > 200
    }
    private val pageStatsLock = Any()
    private val statsLock = Any()
    private val topDomainCounts = HashMap<String, Int>(_status.value.topBlockedDomains)
    private val hostFaviconHints = android.util.LruCache<String, String>(256)
    private val pendingMcpEvals = ConcurrentHashMap<String, CompletableDeferred<JSONObject>>()
    private val pendingCookieOps = ConcurrentHashMap<String, CompletableDeferred<JSONObject>>()
    private val faviconListeners = mutableListOf<java.lang.ref.WeakReference<(String, String) -> Unit>>()
    private val openTabListeners = mutableListOf<java.lang.ref.WeakReference<(String, Boolean) -> Unit>>()
    private val allowlistChangedListeners = CopyOnWriteArraySet<(host: String) -> Unit>()
    private val videoDimensionsListeners = CopyOnWriteArraySet<(Int, Int) -> Unit>()
    private val profileFingerprintMutatedListeners = CopyOnWriteArraySet<(AdblockStatus) -> Unit>()
    private val extensionReadyCallbacks = CopyOnWriteArraySet<() -> Unit>()
    private val onExtensionReadyRef = AtomicReference<(() -> Unit)?>(null)
    @Volatile
    private var activePort: WebExtension.Port? = null

    /** True once the AdShield extension port is connected and received the desktop config. */
    val isExtensionReady: Boolean get() = activePort != null

    /** One-shot hook fired on the next extension connect, after the desktop config is pushed. */
    var onExtensionReady: (() -> Unit)?
        get() = onExtensionReadyRef.get()
        set(value) {
            onExtensionReadyRef.set(value)
        }

    fun addExtensionReadyCallback(callback: () -> Unit) {
        extensionReadyCallbacks.add(callback)
    }

    fun removeExtensionReadyCallback(callback: () -> Unit) {
        extensionReadyCallbacks.remove(callback)
    }

    private fun drainExtensionReadyCallbacks() {
        val singleSlot = onExtensionReadyRef.getAndSet(null)
        val snapshot = extensionReadyCallbacks.toList()
        if (snapshot.isNotEmpty()) {
            extensionReadyCallbacks.removeAll(snapshot.toSet())
        }
        singleSlot?.let { ready -> runCatching { ready() } }
        for (cb in snapshot) {
            runCatching { cb() }
        }
    }

    /** Fired when a site is added to or removed from the per-profile allowlist. */
    @Volatile
    var onAllowlistChanged: ((host: String) -> Unit)? = null

    fun addAllowlistChangedListener(listener: (host: String) -> Unit) {
        allowlistChangedListeners.add(listener)
    }

    fun removeAllowlistChangedListener(listener: (host: String) -> Unit) {
        allowlistChangedListeners.remove(listener)
    }

    private fun notifyAllowlistChanged(host: String) {
        onAllowlistChanged?.let { runCatching { it(host) } }
        for (listener in allowlistChangedListeners) {
            runCatching { listener(host) }
        }
    }

    private var attachedRuntime: GeckoRuntime? = null
    private var proxyBridge: LocalProxyBridge? = null
    private val fontSyncExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "DextopFontSync").apply { isDaemon = true }
    }
    private val sponsorBlockExecutor = java.util.concurrent.Executors.newFixedThreadPool(2) { r ->
        Thread(r, "DextopSponsorBlock").apply { isDaemon = true }
    }
    private val ohttpRelayBridge = ObliviousHttpRelayBridge(
        firefoxVersion = BuildConfig.FIREFOX_VERSION,
        androidVersion = Build.VERSION.RELEASE ?: "16"
    )
    @Volatile
    private var lastSyncedNativePrefSpecs: List<GeckoPrefSpec>? = null

    /** Last activity-window width (dp) reported by TabManager; 0 = unknown yet. */
    @Volatile
    private var lastWindowWidthDp: Int = 0

    /** Set during cold start so pref/bridge work is deferred until after the first frame. */
    @Volatile
    var deferNativeSync: Boolean = false

    @Volatile
    var onVideoDimensionsChanged: ((Int, Int) -> Unit)? = null

    fun addVideoDimensionsListener(listener: (Int, Int) -> Unit) {
        videoDimensionsListeners.add(listener)
    }

    fun removeVideoDimensionsListener(listener: (Int, Int) -> Unit) {
        videoDimensionsListeners.remove(listener)
    }

    private fun notifyVideoDimensionsChanged(width: Int, height: Int) {
        onVideoDimensionsChanged?.let { runCatching { it(width, height) } }
        for (listener in videoDimensionsListeners) {
            runCatching { listener(width, height) }
        }
    }

    fun setPipActive(active: Boolean) {
        postToExtensionPort(JSONObject().put("type", "pipState").put("active", active))
    }

    fun sendPipCommand(command: String) {
        postToExtensionPort(JSONObject().put("type", "pipCommand").put("command", command))
    }

    @Volatile
    var siteDesktopMobileHosts: Set<String> = emptySet()

    fun updateSiteDesktopMobileHosts(hosts: Set<String>) {
        if (siteDesktopMobileHosts != hosts) {
            siteDesktopMobileHosts = hosts
            pushConfigToExtension()
        }
    }

    @Volatile
    var darkModeOverrides: Map<String, String> = emptyMap()

    @Volatile
    var systemIsDark: Boolean = (
        appContext.resources.configuration.uiMode and
            android.content.res.Configuration.UI_MODE_NIGHT_MASK
        ) == android.content.res.Configuration.UI_MODE_NIGHT_YES

    private val _siteDarkStates = MutableStateFlow<Map<String, SiteDarkStatus>>(emptyMap())
    val siteDarkStates: StateFlow<Map<String, SiteDarkStatus>> = _siteDarkStates.asStateFlow()

    fun updateDarkModeOverrides(overrides: Map<String, String>) {
        if (darkModeOverrides != overrides) {
            darkModeOverrides = overrides.toMap()
            pushConfigToExtension()
        }
    }

    fun updateSystemIsDark(isDark: Boolean) {
        if (systemIsDark != isDark) {
            systemIsDark = isDark
            pushConfigToExtension()
        }
    }

    suspend fun extractReaderArticle(
        targetUrl: String?,
        timeoutMs: Long = 8_000L,
        tabId: Int? = null,
        preferActive: Boolean? = null,
        targetIncognito: Boolean? = null
    ): JSONObject {
        val readabilityJs = runCatching {
            appContext.assets.open("reader/Readability.js").bufferedReader().use { it.readText() }
        }.getOrDefault("")
        val code = """
            (function() {
              try {
                // Prefer official mozilla/readability (Apache-2.0) when bundled.
                if (!window.Readability && ${if (readabilityJs.isNotEmpty()) "true" else "false"}) {
                  try {
                    var module = { exports: {} };
                    (function() {
                      $readabilityJs
                    })();
                    if (typeof module.exports === "function") {
                      window.Readability = module.exports;
                    }
                  } catch (re) {}
                }
                if (typeof window.Readability === "function") {
                  try {
                    var docClone = document.cloneNode(true);
                    var article = new window.Readability(docClone).parse();
                    if (article && article.textContent && article.textContent.trim().length > 80) {
                      var cleanText = article.textContent.replace(/\n{3,}/g, "\n\n").trim();
                      var wc = cleanText.split(/\s+/).length;
                      return JSON.stringify({
                        ok: true,
                        engine: "readability",
                        title: article.title || document.title || "",
                        byline: (article.byline || "").slice(0, 120),
                        siteName: (article.siteName || "").slice(0, 80),
                        wordCount: wc,
                        estMinutes: Math.max(1, Math.round(wc / 220)),
                        text: cleanText.slice(0, 40000)
                      });
                    }
                  } catch (rpe) {}
                }
                var clone = document.body ? document.body.cloneNode(true) : null;
                if (!clone) return JSON.stringify({ ok: false, error: "Empty document" });
                var removeSel = "script,style,noscript,iframe,svg,canvas,nav,header,footer,aside,form,button,input,select,textarea,[role='navigation'],[role='banner'],[role='complementary'],[aria-hidden='true'],.ad,.ads,.advert,.sidebar,.comments,.related,.share,.newsletter,.cookie,.popup,.modal";
                var garbage = clone.querySelectorAll(removeSel);
                for (var i = 0; i < garbage.length; i++) { garbage[i].remove(); }
                var root = clone.querySelector("article") || clone.querySelector("main") || clone.querySelector("[role='main']") || clone;
                var blocks = [];
                var nodes = root.querySelectorAll("h1,h2,h3,h4,p,li,blockquote,pre");
                var totalWords = 0;
                for (var j = 0; j < nodes.length; j++) {
                  var el = nodes[j];
                  var txt = (el.innerText || el.textContent || "").replace(/\s+/g, " ").trim();
                  if (!txt || (el.tagName === "P" && txt.length < 24)) continue;
                  var tag = el.tagName.toLowerCase();
                  if (tag === "h1" || tag === "h2" || tag === "h3" || tag === "h4") {
                    blocks.push("\n" + txt + "\n");
                  } else if (tag === "li") {
                    blocks.push("• " + txt);
                  } else if (tag === "blockquote") {
                    blocks.push("“" + txt + "”");
                  } else if (tag === "pre") {
                    blocks.push(el.textContent.trim().slice(0, 4000));
                  } else {
                    blocks.push(txt);
                  }
                  totalWords += txt.split(/\s+/).length;
                  if (blocks.length >= 250) break;
                }
                if (blocks.length === 0) {
                  var fallback = (root.innerText || "").replace(/\n{3,}/g, "\n\n").trim();
                  if (!fallback) return JSON.stringify({ ok: false, error: "No readable article text found" });
                  blocks.push(fallback.slice(0, 20000));
                  totalWords = fallback.split(/\s+/).length;
                }
                var bylineEl = document.querySelector("meta[name='author'],[rel='author'],.author,.byline");
                var byline = bylineEl ? (bylineEl.content || bylineEl.textContent || "").trim() : "";
                return JSON.stringify({
                  ok: true,
                  title: document.title || "",
                  byline: byline.slice(0, 120),
                  wordCount: totalWords,
                  estMinutes: Math.max(1, Math.round(totalWords / 220)),
                  text: blocks.join("\n\n").slice(0, 40000)
                });
              } catch (e) {
                return JSON.stringify({ ok: false, error: String(e && e.message || e) });
              }
            })();
        """.trimIndent()
        return executeScriptInTab(
            targetUrl = targetUrl,
            code = code,
            timeoutMs = timeoutMs,
            allowPrivate = true,
            tabId = tabId,
            preferActive = preferActive,
            targetIncognito = targetIncognito
        )
    }

    suspend fun setVideoPlaybackSpeed(
        targetUrl: String?,
        speed: Double,
        timeoutMs: Long = 5_000L,
        tabId: Int? = null,
        preferActive: Boolean? = null,
        targetIncognito: Boolean? = null
    ): JSONObject {
        val clamped = speed.coerceIn(0.25, 4.0)
        val code = """
            (function() {
              var vids = document.querySelectorAll("video");
              var count = 0;
              for (var i = 0; i < vids.length; i++) {
                try {
                  vids[i].preservesPitch = true;
                  vids[i].playbackRate = $clamped;
                  count++;
                } catch (e) {}
              }
              return JSON.stringify({ ok: true, count: count, speed: $clamped });
            })();
        """.trimIndent()
        return executeScriptInTab(
            targetUrl = targetUrl,
            code = code,
            timeoutMs = timeoutMs,
            allowPrivate = true,
            tabId = tabId,
            preferActive = preferActive,
            targetIncognito = targetIncognito
        )
    }

    // Cached bridge state: avoids reopening the local proxy / OHTTP relay (socket + threads +
    // warm-up request) on every tab switch when nothing relevant actually changed.
    private var lastAppliedProxy: com.dextop.rust.profiles.ProxyConfig? = null
    private var lastOhttpUpstream: String? = null
    private var lastOhttpLocalUri: String = ""

    @Volatile
    var onProfileFingerprintMutated: ((AdblockStatus) -> Unit)? = null

    fun addProfileFingerprintMutatedListener(listener: (AdblockStatus) -> Unit) {
        profileFingerprintMutatedListeners.add(listener)
    }

    fun removeProfileFingerprintMutatedListener(listener: (AdblockStatus) -> Unit) {
        profileFingerprintMutatedListeners.remove(listener)
    }

    private fun notifyProfileFingerprintMutated(status: AdblockStatus) {
        onProfileFingerprintMutated?.let { runCatching { it(status) } }
        for (listener in profileFingerprintMutatedListeners) {
            runCatching { listener(status) }
        }
    }

    fun attachProxyBridge(bridge: LocalProxyBridge) {
        proxyBridge = bridge
        filterListRepository.localProxyProvider = {
            bridge.currentProxy() to bridge.boundPort
        }
    }

    /**
     * Applies a complete [BrowserProfile] (fingerprint, GPU, CPU, screen, locale, TZ, geolocation,
     * WebRTC, and upstream Proxy) into AdblockManager, LocalProxyBridge, GeckoRuntime, and WebExtension.
     */
    fun applyProfile(
        profile: BrowserProfile,
        runtime: GeckoRuntime? = attachedRuntime,
        deferNativeSync: Boolean = false
    ) {
        activeProfileId = profile.id.ifBlank { BrowserProfile.DEFAULT_PROFILE_ID }
        val allowlistKey = scopedPrefKey(activeProfileId, KEY_ALLOWLIST)
        val customRulesKey = scopedPrefKey(activeProfileId, KEY_CUSTOM_RULES)
        val profileAllowlist = prefs.getStringSet(allowlistKey, emptySet())?.toSet() ?: emptySet()
        val profileCustomRules = prefs.getStringSet(customRulesKey, emptySet())?.toSet() ?: emptySet()
        val profileOhttpBypass = prefs.getStringSet(scopedPrefKey(activeProfileId, KEY_OHTTP_BYPASS), emptySet())?.toSet() ?: emptySet()

        val nextProxy = profile.proxy
        if (nextProxy.isEnabled) {
            proxyBridge?.configure(nextProxy)
        } else {
            proxyBridge?.configure(ProxyConfig())
        }
        prefs.edit()
            .putString(KEY_IDENTITY_PRESET, profile.identityPreset.name)
            .putString(KEY_FINGERPRINTING_MODE, profile.fingerprintingMode.name)
            .putBoolean(KEY_STEALTH_MODE, profile.stealthModeEnabled)
            .putBoolean(KEY_DETERMINISTIC_NOISE, profile.deterministicNoiseEnabled)
            .putString(KEY_PROFILE_SEED, profile.profileSeed)
            .putString(KEY_SCREEN_PRESET, profile.screenPreset.name)
            .putString(KEY_COLOR_SCHEME_OVERRIDE, profile.colorSchemeOverride.name)
            .putString(KEY_WEBRTC_POLICY, profile.webRtcPolicy.name)
            .putString(KEY_TIMEZONE_OVERRIDE, profile.timezoneOverride)
            .putString(KEY_LOCALE_OVERRIDE, profile.localeOverride)
            .putBoolean(KEY_PREVENT_LANG_FP, profile.preventLanguageFingerprinting)
            .putBoolean(KEY_SPOOF_WEBGL, profile.spoofWebGlEnabled)
            .putBoolean(KEY_SPOOF_DEVICE_SPECS, profile.spoofDeviceSpecsEnabled)
            .putBoolean(KEY_BLOCK_SENSORS_BATTERY, profile.blockSensorsAndBattery)
            .apply()

        _status.update { snap ->
            snap.copy(
                identityPreset = profile.identityPreset,
                fingerprintingMode = profile.fingerprintingMode,
                stealthModeEnabled = profile.stealthModeEnabled,
                deterministicNoiseEnabled = profile.deterministicNoiseEnabled,
                profileSeed = profile.profileSeed,
                screenPreset = profile.screenPreset,
                colorSchemeOverride = profile.colorSchemeOverride,
                webRtcPolicy = profile.webRtcPolicy,
                timezoneOverride = profile.timezoneOverride,
                localeOverride = profile.localeOverride,
                preventLanguageFingerprinting = profile.preventLanguageFingerprinting,
                spoofWebGlEnabled = profile.spoofWebGlEnabled,
                webglRendererOverride = profile.webglRendererOverride,
                spoofDeviceSpecsEnabled = profile.spoofDeviceSpecsEnabled,
                hardwareConcurrencyOverride = profile.hardwareConcurrencyOverride,
                blockSensorsAndBattery = profile.blockSensorsAndBattery,
                customUserAgent = profile.customUserAgent,
                geolocation = profile.geolocation,
                activeProxy = nextProxy,
                allowlistedHosts = profileAllowlist,
                ohttpBypassDomains = profileOhttpBypass,
                customBlockedDomains = profileCustomRules
            )
        }
        AdblockRuleMatcher.syncAllowlistedHosts(profileAllowlist)
        persistStartupEnv(profile.timezoneOverride, profile.localeOverride, profile.screenPreset.name)
        lastSyncedNativePrefSpecs = null
        // Preserve the just-configured proxy so syncNativeFingerprintPrefs doesn't configure it twice.
        lastAppliedProxy = if (nextProxy.isEnabled) nextProxy else ProxyConfig()
        lastOhttpUpstream = null
        lastOhttpLocalUri = ""
        synchronized(statsLock) {
            accInitialized = false
        }
        if (runtime != null) {
            applyRuntimePrivacySettings(runtime)
        } else if (!deferNativeSync) {
            syncNativeFingerprintPrefs(lastDesktopModeForSync)
        }
        pushConfigToExtension()
    }

    private suspend fun postToExtensionPortSuspend(payload: JSONObject): Boolean =
        withContext(Dispatchers.Main.immediate) {
            val port = activePort ?: return@withContext false
            port.postMessage(payload)
            true
        }

    suspend fun exportProfileCookiesJson(timeoutMs: Long = 8_000L): JSONObject {
        if (activePort == null) {
            return JSONObject()
                .put("ok", false)
                .put("error", "WebExtension bridge not connected yet")
        }
        val requestId = UUID.randomUUID().toString()
        val deferred = CompletableDeferred<JSONObject>()
        pendingCookieOps[requestId] = deferred
        return try {
            val posted = postToExtensionPortSuspend(
                JSONObject()
                    .put("type", "exportCookies")
                    .put("requestId", requestId)
            )
            if (!posted) {
                return JSONObject().put("ok", false).put("error", "WebExtension bridge not connected yet")
            }
            withTimeoutOrNull(timeoutMs) { deferred.await() }
                ?: JSONObject().put("ok", false).put("error", "Cookie export timed out")
        } catch (err: Throwable) {
            JSONObject().put("ok", false).put("error", err.message ?: "Cookie export failed")
        } finally {
            pendingCookieOps.remove(requestId)
        }
    }

    suspend fun importProfileCookiesJson(cookiesJson: String, timeoutMs: Long = 10_000L): JSONObject {
        if (activePort == null) {
            return JSONObject()
                .put("ok", false)
                .put("error", "WebExtension bridge not connected yet")
        }
        val requestId = UUID.randomUUID().toString()
        val deferred = CompletableDeferred<JSONObject>()
        pendingCookieOps[requestId] = deferred
        return try {
            val posted = postToExtensionPortSuspend(
                JSONObject()
                    .put("type", "importCookies")
                    .put("requestId", requestId)
                    .put("cookiesJson", cookiesJson)
            )
            if (!posted) {
                return JSONObject().put("ok", false).put("error", "WebExtension bridge not connected yet")
            }
            withTimeoutOrNull(timeoutMs) { deferred.await() }
                ?: JSONObject().put("ok", false).put("error", "Cookie import timed out")
        } catch (err: Throwable) {
            JSONObject().put("ok", false).put("error", err.message ?: "Cookie import failed")
        } finally {
            pendingCookieOps.remove(requestId)
        }
    }
    @Volatile
    private var lastStatsFlushAt = 0L
    private var lastStatusPushAt = 0L
    private var accInitialized = false
    private var totalBlockedSessionAcc = 0L
    private var sessionBytesSavedAcc = 0L
    private var sessionTimeSavedMsAcc = 0L
    private var lifetimeAdsBlockedAcc = 0L
    private var lifetimeTrackersBlockedAcc = 0L
    private var lifetimeFingerprintingBlockedAcc = 0L
    private var lifetimeBytesSavedAcc = 0L
    private var lifetimeTimeSavedMsAcc = 0L

    fun setFaviconListener(listener: ((pageUrl: String, iconUrl: String) -> Unit)?) {
        if (listener == null) return
        synchronized(faviconListeners) {
            faviconListeners.removeAll { it.get() == null || it.get() === listener }
            faviconListeners.add(java.lang.ref.WeakReference(listener))
        }
    }

    fun removeFaviconListener(listener: (pageUrl: String, iconUrl: String) -> Unit) {
        synchronized(faviconListeners) {
            faviconListeners.removeAll { it.get() == null || it.get() === listener }
        }
    }

    fun setOpenTabListener(listener: ((url: String, select: Boolean) -> Unit)?) {
        if (listener == null) return
        synchronized(openTabListeners) {
            openTabListeners.removeAll { it.get() == null || it.get() === listener }
            openTabListeners.add(java.lang.ref.WeakReference(listener))
        }
    }

    fun removeOpenTabListener(listener: (url: String, select: Boolean) -> Unit) {
        synchronized(openTabListeners) {
            openTabListeners.removeAll { it.get() == null || it.get() === listener }
        }
    }

    suspend fun executeScriptInTab(
        targetUrl: String?,
        code: String,
        timeoutMs: Long = 10_000L,
        allowPrivate: Boolean = false,
        tabId: Int? = null,
        preferActive: Boolean? = null,
        targetIncognito: Boolean? = null
    ): JSONObject {
        if (activePort == null) {
            return JSONObject()
                .put("ok", false)
                .put("error", "WebExtension bridge not connected yet")
        }
        val requestId = UUID.randomUUID().toString()
        val deferred = CompletableDeferred<JSONObject>()
        pendingMcpEvals[requestId] = deferred
        return try {
            val payload = JSONObject()
                .put("type", "mcpExec")
                .put("requestId", requestId)
                .put("targetUrl", targetUrl.orEmpty())
                .put("code", code)
                .put("allowPrivate", allowPrivate)
            if (tabId != null) payload.put("tabId", tabId)
            if (preferActive != null) payload.put("preferActive", preferActive)
            if (targetIncognito != null) payload.put("targetIncognito", targetIncognito)
            val posted = postToExtensionPortSuspend(payload)
            if (!posted) {
                return JSONObject().put("ok", false).put("error", "WebExtension bridge not connected yet")
            }
            withTimeoutOrNull(timeoutMs) { deferred.await() }
                ?: JSONObject().put("ok", false).put("error", "Script execution timed out")
        } catch (err: Throwable) {
            JSONObject().put("ok", false).put("error", err.message ?: "Script execution failed")
        } finally {
            pendingMcpEvals.remove(requestId)
        }
    }

    fun getFaviconHint(pageUrl: String?): String? {
        val host = AdblockRuleMatcher.normalizeHost(pageUrl) ?: return null
        return hostFaviconHints.get(host)
    }

    private fun loadInitialStatus(): AdblockStatus {
        val topDomainsMap = runCatching {
            val raw = prefs.getString(KEY_TOP_BLOCKED_DOMAINS, null) ?: return@runCatching emptyMap()
            val obj = JSONObject(raw)
            buildMap {
                obj.keys().forEach { key ->
                    val count = obj.optInt(key, 0)
                    if (count > 0) put(key, count)
                }
            }
        }.getOrDefault(emptyMap())

        val storedSeed = prefs.getString(KEY_PROFILE_SEED, null)
        val profileSeed = if (FingerprintProfileEngine.isValidSeed(storedSeed)) {
            storedSeed!!
        } else {
            FingerprintProfileEngine.generateProfileSeed().also { generated ->
                prefs.edit().putString(KEY_PROFILE_SEED, generated).apply()
            }
        }
        val timezoneOverride = FingerprintProfileEngine.normalizeTimezoneId(
            prefs.getString(KEY_TIMEZONE_OVERRIDE, "")
        )
        val localeOverride = FingerprintProfileEngine.normalizeLocaleTag(
            prefs.getString(KEY_LOCALE_OVERRIDE, "")
        )
        WebDebugLogger.init(appContext)

        return AdblockStatus(
            globalEnabled = prefs.getBoolean(KEY_GLOBAL_ENABLED, true),
            cosmeticEnabled = prefs.getBoolean(KEY_COSMETIC_ENABLED, true),
            indonesianEnabled = prefs.getBoolean(KEY_INDONESIAN_ENABLED, true),
            sponsorBlockEnabled = prefs.getBoolean(KEY_SPONSORBLOCK_ENABLED, true),
            blockYoutubeShortsEnabled = prefs.getBoolean(KEY_BLOCK_YOUTUBE_SHORTS, false),
            strictEtpEnabled = prefs.getBoolean(KEY_STRICT_ETP, false),
            httpsOnlyMode = HttpsOnlyMode.fromStored(prefs.getString(KEY_HTTPS_ONLY_MODE, null)),
            privateLockEnabled = prefs.getBoolean(KEY_PRIVATE_LOCK_ENABLED, false),
            globalDarkModePolicy = GlobalDarkModePolicy.fromStored(
                prefs.getString(KEY_GLOBAL_DARK_MODE_POLICY, null),
                legacyForceDark = prefs.getBoolean(KEY_GLOBAL_FORCE_DARK_MODE, false)
            ),
            fingerprintingMode = FingerprintingMode.fromStored(prefs.getString(KEY_FINGERPRINTING_MODE, null)),
            stealthModeEnabled = prefs.getBoolean(KEY_STEALTH_MODE, true),
            preventLanguageFingerprinting = prefs.getBoolean(KEY_PREVENT_LANG_FP, true),
            identityPreset = IdentityProfilePreset.fromStored(prefs.getString(KEY_IDENTITY_PRESET, null)),
            deterministicNoiseEnabled = prefs.getBoolean(KEY_DETERMINISTIC_NOISE, false),
            profileSeed = profileSeed,
            screenPreset = ScreenProfilePreset.fromStored(prefs.getString(KEY_SCREEN_PRESET, null)),
            colorSchemeOverride = ColorSchemeOverride.fromStored(prefs.getString(KEY_COLOR_SCHEME_OVERRIDE, null)),
            webRtcPolicy = WebRtcPolicy.fromStored(prefs.getString(KEY_WEBRTC_POLICY, null)),
            timezoneOverride = timezoneOverride,
            localeOverride = localeOverride,
            spoofWebGlEnabled = prefs.getBoolean(KEY_SPOOF_WEBGL, true),
            spoofDeviceSpecsEnabled = prefs.getBoolean(KEY_SPOOF_DEVICE_SPECS, true),
            blockSensorsAndBattery = prefs.getBoolean(KEY_BLOCK_SENSORS_BATTERY, true),
            secureDnsMode = SecureDnsMode.fromStored(prefs.getString(KEY_SECURE_DNS_MODE, null)),
            secureDnsProvider = SecureDnsProvider.fromStored(prefs.getString(KEY_SECURE_DNS_PROVIDER, null)),
            customDohUri = prefs.getString(KEY_CUSTOM_DOH_URI, "") ?: "",
            obliviousHttpDnsEnabled = prefs.getBoolean(KEY_OHTTP_DNS_ENABLED, false),
            obliviousDnsPreset = ObliviousDnsPreset.fromStored(prefs.getString(KEY_OHTTP_DNS_PRESET, null)),
            customOhttpRelayUri = prefs.getString(KEY_CUSTOM_OHTTP_RELAY_URI, "") ?: "",
            customOhttpConfigUri = prefs.getString(KEY_CUSTOM_OHTTP_CONFIG_URI, "") ?: "",
            customOhttpTargetUri = prefs.getString(KEY_CUSTOM_OHTTP_TARGET_URI, "") ?: "",
            lifetimeAdsBlocked = prefs.getLong(KEY_LIFETIME_ADS, 0L),
            lifetimeTrackersBlocked = prefs.getLong(KEY_LIFETIME_TRACKERS, 0L),
            lifetimeFingerprintingBlocked = prefs.getLong(KEY_LIFETIME_FP, 0L),
            lifetimeBytesSaved = prefs.getLong(KEY_LIFETIME_BYTES, 0L),
            lifetimeTimeSavedMs = prefs.getLong(KEY_LIFETIME_TIME_MS, 0L),
            topBlockedDomains = topDomainsMap,
            allowlistedHosts = prefs.getStringSet(KEY_ALLOWLIST, emptySet())?.toSet() ?: emptySet(),
            ohttpBypassDomains = prefs.getStringSet(KEY_OHTTP_BYPASS, emptySet())?.toSet() ?: emptySet(),
            customBlockedDomains = prefs.getStringSet(KEY_CUSTOM_RULES, emptySet())?.toSet() ?: emptySet()
        ).also { AdblockRuleMatcher.syncAllowlistedHosts(it.allowlistedHosts) }
    }

    fun applyRuntimePrivacySettings(runtime: GeckoRuntime) {
        attachedRuntime = runtime
        val snap = _status.value
        val settings = runtime.settings
        val rfpOverrides = FingerprintProfileEngine.buildRfpOverrides(snap.fingerprintingMode)

        when (snap.fingerprintingMode) {
            FingerprintingMode.OFF -> {
                settings.setBaselineFingerprintingProtection(false)
                settings.setBaselineFingerprintingProtectionOverrides("")
                settings.setFingerprintingProtection(false)
                settings.setFingerprintingProtectionPrivateBrowsing(false)
                settings.setFingerprintingProtectionOverrides("")
                settings.setFdlibmMathEnabled(false)
            }
            FingerprintingMode.STANDARD -> {
                if (snap.stealthModeEnabled) {
                    // True Stealth Mode: rely on network-level ContentBlocking.AntiTracking.FINGERPRINTING
                    // plus coherent native C++ identity/WebGL/NetInfo/WebRTC/Storage/Locale prefs so
                    // anti-tamper checks see zero DOM/prototype anomalies.
                    settings.setBaselineFingerprintingProtection(false)
                    settings.setBaselineFingerprintingProtectionOverrides("")
                    settings.setFingerprintingProtection(false)
                    settings.setFingerprintingProtectionPrivateBrowsing(false)
                    settings.setFingerprintingProtectionOverrides("")
                } else {
                    settings.setBaselineFingerprintingProtection(true)
                    settings.setBaselineFingerprintingProtectionOverrides("-CSSPrefersColorScheme")
                    settings.setFingerprintingProtection(false)
                    settings.setFingerprintingProtectionPrivateBrowsing(true)
                    settings.setFingerprintingProtectionOverrides("-CSSPrefersColorScheme")
                }
                settings.setFdlibmMathEnabled(false)
            }
            FingerprintingMode.NATIVE_HARDENED -> {
                // C++ Engine RFP Shield: enables Gecko's native CanvasRandomization, AudioContext,
                // WebGLRenderCapability/Info/VendorSanitize, WebGPULimits, DiskStorageLimit,
                // MediaDevices, NetworkConnection, MaxTouchPointsCollapse, ScreenAvailToResolution,
                // FontVisibilityLangPack, and ReduceTimerPrecision with zero JS prototype hooks.
                settings.setBaselineFingerprintingProtection(true)
                settings.setBaselineFingerprintingProtectionOverrides(rfpOverrides)
                settings.setFingerprintingProtection(true)
                settings.setFingerprintingProtectionPrivateBrowsing(true)
                settings.setFingerprintingProtectionOverrides(rfpOverrides)
                settings.setFdlibmMathEnabled(false)
            }
            FingerprintingMode.STRICT -> {
                settings.setBaselineFingerprintingProtection(true)
                settings.setBaselineFingerprintingProtectionOverrides(rfpOverrides)
                settings.setFingerprintingProtection(true)
                settings.setFingerprintingProtectionPrivateBrowsing(true)
                settings.setFingerprintingProtectionOverrides(rfpOverrides)
                settings.setFdlibmMathEnabled(true)
            }
        }

        val colorScheme = when {
            snap.colorSchemeOverride == ColorSchemeOverride.DARK -> GeckoRuntimeSettings.COLOR_SCHEME_DARK
            snap.colorSchemeOverride == ColorSchemeOverride.LIGHT -> GeckoRuntimeSettings.COLOR_SCHEME_LIGHT
            snap.globalDarkModePolicy == GlobalDarkModePolicy.ALWAYS_ON -> GeckoRuntimeSettings.COLOR_SCHEME_DARK
            else -> GeckoRuntimeSettings.COLOR_SCHEME_SYSTEM
        }
        settings.setPreferredColorScheme(colorScheme)

        val shieldConfig = snap.toShieldConfig(lastDesktopModeForSync)
        val effectiveLocale = FingerprintProfileEngine.resolveEffectiveLocaleTag(shieldConfig)
        if (snap.localeOverride.isNotBlank() ||
            snap.fingerprintingMode == FingerprintingMode.STRICT ||
            (snap.fingerprintingMode != FingerprintingMode.OFF && snap.preventLanguageFingerprinting)
        ) {
            runCatching { settings.setLocales(arrayOf(effectiveLocale)) }
        } else {
            runCatching { settings.setLocales(null) }
        }

        runCatching { applyContentBlockingSettings(settings.contentBlocking, snap) }
        runCatching { settings.setAllowInsecureConnections(snap.httpsOnlyMode.geckoValue) }

        syncNativeFingerprintPrefs(lastDesktopModeForSync)

        val uri = snap.effectiveTrrFallbackUri
        // When a profile proxy is active, disable TRR/DoH so DNS resolves strictly via the proxy (zero DNS leak).
        runCatching {
            if (snap.activeProxy.isEnabled || snap.secureDnsMode == SecureDnsMode.OFF || uri.isBlank()) {
                settings.setTrustedRecursiveResolverMode(GeckoRuntimeSettings.TRR_MODE_OFF)
            } else {
                settings.setDefaultRecursiveResolverUri(uri)
                settings.setTrustedRecursiveResolverUri(uri)
                settings.setTrustedRecursiveResolverMode(snap.effectiveTrrMode)
            }
        }
    }

    fun syncNativeFingerprintPrefs(
        desktopMode: Boolean = lastDesktopModeForSync,
        force: Boolean = false,
        onApplied: (() -> Unit)? = null,
        windowWidthDp: Int? = null
    ) {
        // Window width caps the desktop-viewport floor; remember the last
        // reported width so deferred and settings-driven re-syncs keep it.
        if (windowWidthDp != null) lastWindowWidthDp = windowWidthDp
        if (deferNativeSync) {
            onApplied?.invoke()
            return
        }
        val desktopChanged = lastDesktopModeForSync != desktopMode
        lastDesktopModeForSync = desktopMode
        val snap = _status.value
        val config = snap.toShieldConfig(desktopMode).copy(windowWidthDp = lastWindowWidthDp)
        val proxyActive = snap.activeProxy.isEnabled
        // Re-configuring the local proxy opens/rebinds sockets; only do it when the config changed.
        val localProxyPort = if (lastAppliedProxy == snap.activeProxy) {
            proxyBridge?.boundPort ?: 0
        } else if (proxyActive) {
            lastAppliedProxy = snap.activeProxy
            runCatching { proxyBridge?.configure(snap.activeProxy) ?: 0 }.getOrDefault(0)
        } else {
            lastAppliedProxy = snap.activeProxy
            runCatching { proxyBridge?.stop() }
            0
        }
        // ensureStarted() opens a ServerSocket, a thread pool and a warm-up request. Cache the
        // resolved local URI so repeated calls (e.g. tab switches) are cheap no-ops.
        val effectiveRelayUri = if (
            !proxyActive &&
            snap.isOhttpDnsActive &&
            snap.activeOhttpRelayUri.startsWith("https://", ignoreCase = true)
        ) {
            if (lastOhttpUpstream == snap.activeOhttpRelayUri && lastOhttpLocalUri.isNotBlank()) {
                lastOhttpLocalUri
            } else {
                val started = runCatching { ohttpRelayBridge.ensureStarted(snap.activeOhttpRelayUri) }
                    .getOrElse { err ->
                        WebDebugLogger.log("OHTTP_DNS", "Bridge start failed: ${err.message}")
                        snap.activeOhttpRelayUri
                    }
                lastOhttpUpstream = snap.activeOhttpRelayUri
                lastOhttpLocalUri = started
                started
            }
        } else {
            if (lastOhttpUpstream != null || lastOhttpLocalUri.isNotBlank()) {
                ohttpRelayBridge.stop()
                lastOhttpUpstream = null
                lastOhttpLocalUri = ""
            }
            snap.activeOhttpRelayUri
        }
        val ohttpSpecs = if (proxyActive) {
            listOf(GeckoPrefSpec("network.trr.use_ohttp", GeckoPrefValue.Bool(false)))
        } else {
            buildObliviousDnsGeckoPrefs(snap, relayUriOverride = effectiveRelayUri)
        }
        val specs = FingerprintProfileEngine.buildNativeGeckoPrefs(config) +
            ohttpSpecs +
            LocalProxyBridge.buildProxyGeckoPrefs(snap.activeProxy, localProxyPort)
        val hasRuntime = attachedRuntime != null
        val specsUnchanged = !force && specs == lastSyncedNativePrefSpecs
        if (desktopChanged || force) {
            pushConfigToExtension()
        }
        if (shouldSkipPrefSync(hasRuntime, specsUnchanged)) {
            onApplied?.invoke()
            return
        }
        val desktopFontsEnabled = config.desktopMode && config.fingerprintingMode != FingerprintingMode.OFF
        fontSyncExecutor.execute {
            runCatching {
                DesktopFontInstaller.syncProfileFonts(appContext, desktopFontsEnabled, config.identityPreset)
            }
        }
        if (!hasRuntime) {
            // Do not call GeckoPreferenceController or cache specs before GeckoRuntime.create().
            onApplied?.invoke()
            return
        }

        val applyRunnable = Runnable {
            applyNativePrefSpecs(specs, onApplied)
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            applyRunnable.run()
        } else {
            mainLooperHandler.post(applyRunnable)
        }
    }

    @androidx.annotation.OptIn(markerClass = [ExperimentalGeckoViewApi::class])
    @OptIn(ExperimentalGeckoViewApi::class)
    private fun applyNativePrefSpecs(
        specs: List<GeckoPrefSpec>,
        onApplied: (() -> Unit)? = null
    ) {
        var callbackFired = false
        val fireOnce = {
            if (!callbackFired) {
                callbackFired = true
                onApplied?.invoke()
            }
        }
        runCatching {
            val branch = GeckoPreferenceController.PREF_BRANCH_USER
            val toSet = ArrayList<GeckoPreferenceController.SetGeckoPreference<*>>(specs.size)
            val pendingFutures = ArrayList<org.mozilla.geckoview.GeckoResult<*>>()
            for (spec in specs) {
                when (val v = spec.value) {
                    null -> {
                        val cleared = runCatching {
                            GeckoPreferenceController.clearGeckoUserPref(spec.name)
                        }.getOrNull()
                        if (cleared != null) pendingFutures.add(cleared)
                    }
                    is GeckoPrefValue.Str ->
                        toSet.add(GeckoPreferenceController.SetGeckoPreference.setStringPref(spec.name, v.value, branch))
                    is GeckoPrefValue.Bool ->
                        toSet.add(GeckoPreferenceController.SetGeckoPreference.setBoolPref(spec.name, v.value, branch))
                    is GeckoPrefValue.IntVal ->
                        toSet.add(GeckoPreferenceController.SetGeckoPreference.setIntPref(spec.name, v.value, branch))
                }
            }
            if (toSet.isNotEmpty()) {
                val setFuture = GeckoPreferenceController.setGeckoPrefs(toSet)
                setFuture.accept(
                    { results ->
                        val failed = results?.filterValues { !it }?.keys.orEmpty()
                        if (failed.isNotEmpty()) {
                            WebDebugLogger.log("OHTTP_DNS", "Gecko prefs rejected: ${failed.joinToString()}")
                        }
                    },
                    { err ->
                        WebDebugLogger.log("OHTTP_DNS", "setGeckoPrefs failed: ${err?.message}")
                    }
                )
                pendingFutures.add(setFuture)
            }
            lastSyncedNativePrefSpecs = specs
            if (onApplied != null) {
                if (pendingFutures.isEmpty()) {
                    fireOnce()
                } else {
                    // Failsafe so a stalled pref IPC can never prevent a tab reload.
                    mainLooperHandler.postDelayed({ fireOnce() }, 250L)
                    val remaining = java.util.concurrent.atomic.AtomicInteger(pendingFutures.size)
                    val onOneDone: () -> Unit = {
                        if (remaining.decrementAndGet() <= 0) {
                            mainLooperHandler.post { fireOnce() }
                        }
                    }
                    for (future in pendingFutures) {
                        @Suppress("UNCHECKED_CAST")
                        (future as org.mozilla.geckoview.GeckoResult<Any?>).accept(
                            { onOneDone() },
                            { onOneDone() }
                        )
                    }
                }
            }
        }.onFailure {
            fireOnce()
        }
    }

    private fun persistStartupEnv(
        timezone: String,
        locale: String,
        screenPresetName: String = _status.value.screenPreset.name
    ) {
        synchronized(RustStore.startupPropsLock) {
            runCatching {
                val props = Properties()
                RustStore.readStartupPropsText(appContext)?.let { text ->
                    runCatching { props.load(java.io.StringReader(text)) }
                }
                props.setProperty("timezoneOverride", timezone)
                props.setProperty("localeOverride", locale)
                props.setProperty("screenPreset", screenPresetName)
                val sw = java.io.StringWriter()
                props.store(sw, "Dextop startup fingerprint env")
                RustStore.writeText(RustStore.STARTUP_PROPS_NAME, sw.toString())
            }
        }
    }

    fun installAndAttach(runtime: GeckoRuntime) {
        applyRuntimePrivacySettings(runtime)
        filterListRepository.initializeAsync()
        val controller = runtime.webExtensionController
        controller.ensureBuiltIn(EXTENSION_URI, EXTENSION_ID).accept(
            { ext ->
                if (ext == null) return@accept
                controller.setAllowedInPrivateBrowsing(ext, true)
                ext.setMessageDelegate(object : WebExtension.MessageDelegate {
                    override fun onMessage(
                        nativeApp: String,
                        message: Any,
                        sender: WebExtension.MessageSender
                    ): GeckoResult<Any>? {
                        val json = message as? JSONObject ?: return null
                        return when (json.optString("type")) {
                            "abpMatch" -> {
                                if (!filterListRepository.rustHeldActive || !RustCore.available) {
                                    return GeckoResult.fromValue(4 as Any)
                                }
                                val code = RustCore.nativeAbpMatch(
                                    url = json.optString("u"),
                                    reqHost = json.optString("h"),
                                    originHost = json.optString("o"),
                                    reqType = json.optString("t", "other")
                                )
                                GeckoResult.fromValue(code as Any)
                            }
                            "abpMatchDetail" -> {
                                if (!filterListRepository.rustHeldActive || !RustCore.available) {
                                    return GeckoResult.fromValue(
                                        JSONObject().put("code", 4).toString() as Any
                                    )
                                }
                                val args = JSONObject()
                                    .put("url", json.optString("u"))
                                    .put("sourceUrl", json.optString("s"))
                                    .put("reqHost", json.optString("h"))
                                    .put("originHost", json.optString("o"))
                                    .put("reqType", json.optString("t", "other"))
                                    .put("method", json.optString("m"))
                                val res = RustCore.callOrNull("abp.matchDetail", args)
                                    ?: JSONObject().put("code", 4)
                                GeckoResult.fromValue(serializeMessageReply(res) as Any)
                            }
                            "abpCsp" -> {
                                if (!filterListRepository.rustHeldActive || !RustCore.available) {
                                    return GeckoResult.fromValue(
                                        JSONObject().put("csp", "").toString() as Any
                                    )
                                }
                                val args = JSONObject()
                                    .put("url", json.optString("u"))
                                    .put("sourceUrl", json.optString("s"))
                                    .put("reqType", json.optString("t", "document"))
                                    .put("method", json.optString("m", "get"))
                                val res = RustCore.callOrNull("abp.braveCsp", args)
                                    ?: JSONObject().put("csp", "")
                                GeckoResult.fromValue(serializeMessageReply(res) as Any)
                            }
                            "getDarkSiteFix" -> {
                                if (!RustCore.available) {
                                    return GeckoResult.fromValue(JSONObject().put("isDarkSite", false).toString() as Any)
                                }
                                val host = json.optString("host")
                                val res = RustCore.callOrNull("dark.siteFix", JSONObject().put("host", host))
                                    ?: JSONObject().put("isDarkSite", false)
                                GeckoResult.fromValue(serializeMessageReply(res) as Any)
                            }
                            "mediaDetected" -> {
                                val mediaUrl = json.optString("url")
                                if (mediaUrl.startsWith("http://", true) || mediaUrl.startsWith("https://", true)) {
                                    val mime = json.optString("mimeType")
                                    com.dextop.rust.media.MediaSnifferStore.record(
                                        com.dextop.rust.media.SniffedMediaItem(
                                            url = mediaUrl,
                                            pageUrl = json.optString("pageUrl"),
                                            mimeType = mime,
                                            contentLength = json.optLong("contentLength", -1L),
                                            referer = json.optString("referer"),
                                            userAgent = json.optString("userAgent"),
                                            kind = com.dextop.rust.media.MediaSnifferStore.classifyKind(mediaUrl, mime)
                                        )
                                    )
                                }
                                GeckoResult.fromValue(JSONObject().put("ok", true).toString() as Any)
                            }
                            "fetchRydVotes" -> {
                                val out = GeckoResult<Any>()
                                if (!RustCore.available) {
                                    out.complete(JSONObject().put("ok", false).toString())
                                    return out
                                }
                                val vid = json.optString("videoId")
                                sponsorBlockExecutor.execute {
                                    val payload = runCatching {
                                        RustCore.call("yt.rydVotes", JSONObject().put("videoId", vid))
                                    }.getOrElse { JSONObject().put("ok", false).put("votes", JSONObject.NULL) }
                                    val serialized = serializeMessageReply(payload)
                                    mainLooperHandler.post { out.complete(serialized) }
                                }
                                out
                            }
                            "fetchDeArrow" -> {
                                val out = GeckoResult<Any>()
                                if (!RustCore.available) {
                                    out.complete(JSONObject().put("ok", false).toString())
                                    return out
                                }
                                val vid = json.optString("videoId")
                                sponsorBlockExecutor.execute {
                                    val payload = runCatching {
                                        RustCore.call("yt.dearrowBranding", JSONObject().put("videoId", vid))
                                    }.getOrElse { JSONObject().put("ok", false).put("branding", JSONObject.NULL) }
                                    val serialized = serializeMessageReply(payload)
                                    mainLooperHandler.post { out.complete(serialized) }
                                }
                                out
                            }
                            "fetchSponsorBlock" -> {
                                val out = GeckoResult<Any>()
                                if (!RustCore.available) {
                                    out.complete(
                                        JSONObject().put("ok", false).put("segments", JSONArray()).toString()
                                    )
                                    return out
                                }
                                val videoId = json.optString("videoId")
                                val categories = json.optJSONArray("categories")
                                    ?: JSONArray(DEFAULT_SPONSORBLOCK_CATEGORIES)
                                val actionTypes = json.optJSONArray("actionTypes")
                                    ?: JSONArray(DEFAULT_SPONSORBLOCK_ACTION_TYPES)
                                val proxy = _status.value.activeProxy
                                val startMs = System.currentTimeMillis()
                                sponsorBlockExecutor.execute {
                                    val payload = runCatching {
                                        val args = JSONObject()
                                            .put("videoId", videoId)
                                            .put("categories", categories)
                                            .put("actionTypes", actionTypes)
                                        if (proxy.isEnabled) {
                                            if (proxy.host.isBlank() || proxy.port !in 1..65535) {
                                                throw IllegalStateException("Invalid active profile proxy")
                                            }
                                            args.put(
                                                "proxy",
                                                JSONObject()
                                                    .put("type", proxy.type.name)
                                                    .put("host", proxy.host)
                                                    .put("port", proxy.port)
                                                    .put("username", proxy.username)
                                                    .put("password", proxy.password)
                                            )
                                        }
                                        val res = RustCore.call("sponsor.fetchSegments", args)
                                        val segs = res.optJSONArray("segments") ?: JSONArray()
                                        val elapsed = System.currentTimeMillis() - startMs
                                        WebDebugLogger.log(
                                            "SPONSORBLOCK",
                                            "vid=$videoId status=${res.optInt("status")} cached=${res.optBoolean("fromCache")} segs=${segs.length()} ${elapsed}ms"
                                        )
                                        JSONObject()
                                            .put("ok", true)
                                            .put("segments", segs)
                                    }.getOrElse { err ->
                                        WebDebugLogger.log(
                                            "SPONSORBLOCK",
                                            "vid=$videoId ERROR: ${err.message ?: err.javaClass.simpleName}",
                                            force = false
                                        )
                                        JSONObject()
                                            .put("ok", false)
                                            .put("segments", JSONArray())
                                            .put("error", err.message ?: "fetch failed")
                                    }
                                    val serialized = serializeMessageReply(payload)
                                    mainLooperHandler.post { out.complete(serialized) }
                                }
                                out
                            }
                            "getGenericCss" -> {
                                if (!filterListRepository.rustHeldActive || !RustCore.available) {
                                    return GeckoResult.fromValue(
                                        JSONObject().put("revision", "empty").put("css", "").toString() as Any
                                    )
                                }
                                val res = RustCore.callOrNull("abp.getGenericCss")
                                    ?: JSONObject().put("revision", "empty").put("css", "")
                                GeckoResult.fromValue(serializeMessageReply(res) as Any)
                            }
                            "setRejectedGeneric" -> {
                                if (!filterListRepository.rustHeldActive || !RustCore.available) {
                                    return GeckoResult.fromValue(false as Any)
                                }
                                val rev = json.optString("revision")
                                val rejected = json.optJSONArray("rejected") ?: JSONArray()
                                val updated = RustCore.callOrNull(
                                    "abp.setRejectedGeneric",
                                    JSONObject().put("revision", rev).put("rejected", rejected)
                                )?.optBoolean("updated", false) ?: false
                                if (updated) {
                                    filterListRepository.markHeldCssValidated()
                                }
                                GeckoResult.fromValue(updated as Any)
                            }
                            else -> null
                        }
                    }

                    override fun onConnect(port: WebExtension.Port) {
                        activePort = port
                        port.setDelegate(object : WebExtension.PortDelegate {
                            override fun onPortMessage(message: Any, port: WebExtension.Port) {
                                runCatching { handleExtensionMessage(message) }
                                    .onFailure { err ->
                                        CrashLogger.logNonFatal(appContext, "AdblockPortMessage", err)
                                    }
                            }

                            override fun onDisconnect(port: WebExtension.Port) {
                                if (activePort === port) {
                                    activePort = null
                                    val errObj = JSONObject()
                                        .put("ok", false)
                                        .put("error", "WebExtension bridge disconnected")
                                    pendingMcpEvals.keys.toList().forEach { k ->
                                        pendingMcpEvals.remove(k)?.complete(errObj)
                                    }
                                    pendingCookieOps.keys.toList().forEach { k ->
                                        pendingCookieOps.remove(k)?.complete(errObj)
                                    }
                                }
                            }
                        })
                        pushConfigToExtension()
                        pushFilterSyncMetaToExtension(filterListRepository.currentSnapshot)
                        drainExtensionReadyCallbacks()
                    }
                }, NATIVE_APP_ID)
            },
            { err ->
                CrashLogger.logNonFatal(
                    appContext,
                    "AdblockExtensionInstall",
                    err,
                    "Built-in AdShield extension failed to attach"
                )
            }
        )
    }

    private fun handleExtensionMessage(message: Any) {
        val json = message as? JSONObject ?: return
        when (json.optString("type")) {
            "blocked" -> {
                if (json.optBoolean("isPrivate", false)) return
                val resourceType = json.optString("resourceType").ifBlank { "other" }
                val ev = resolveBlockedEvent(
                    pageUrl = null,
                    pageHostRaw = json.optString("pageHost"),
                    blockedHostRaw = json.optString("blockedHost").ifBlank { "tracker" },
                    normalizeBlocked = false,
                    resourceType = resourceType
                )
                recordBlockedHit(ev.pageHost, ev.blockedHost, ev.deltaBytes, ev.deltaTimeMs, isTracker = false, isFingerprinting = false)
            }
            "blockedBatch" -> {
                if (json.optBoolean("isPrivate", false)) return
                val events = json.optJSONArray("events") ?: return
                if (events.length() == 0) return
                // Single JNI crossing for the entire 250ms batch.
                val resolved = if (com.dextop.rust.RustCore.available) {
                    com.dextop.rust.RustCore.callOrNull(
                        "adblock.blockedEventsBatch",
                        JSONObject().put("events", events)
                    )?.optJSONArray("events")
                } else {
                    null
                }
                if (resolved != null) {
                    for (i in 0 until resolved.length()) {
                        val r = resolved.optJSONObject(i) ?: continue
                        recordBlockedHit(
                            pageHost = if (r.isNull("pageHost")) "global" else r.optString("pageHost"),
                            blockedHost = r.optString("blockedHost", "tracker"),
                            deltaBytes = r.optLong("deltaBytes"),
                            deltaTimeMs = r.optLong("deltaTimeMs"),
                            isTracker = false,
                            isFingerprinting = false
                        )
                    }
                } else {
                    for (i in 0 until events.length()) {
                        val item = events.optJSONObject(i) ?: continue
                        if (item.optBoolean("isPrivate", false)) continue
                        val resourceType = item.optString("resourceType").ifBlank { "other" }
                        val ev = resolveBlockedEvent(
                            pageUrl = null,
                            pageHostRaw = item.optString("pageHost"),
                            blockedHostRaw = item.optString("blockedHost").ifBlank { "tracker" },
                            normalizeBlocked = false,
                            resourceType = resourceType
                        )
                        recordBlockedHit(ev.pageHost, ev.blockedHost, ev.deltaBytes, ev.deltaTimeMs, isTracker = false, isFingerprinting = false)
                    }
                }
            }
            "webDebugLog" -> {
                if (json.optBoolean("isPrivate", false)) return
                val cat = json.optString("category", "JS")
                val msg = json.optString("message", "")
                if (msg.isNotBlank()) {
                    WebDebugLogger.log(cat, msg)
                }
            }
            "darkModeState" -> {
                if (json.optBoolean("isPrivate", false)) return
                val host = AdblockRuleMatcher.normalizeHost(json.optString("host", "")) ?: return
                val st = json.optString("state", "AUTO_OFF")
                val detected = json.optString("detectedTheme", "unknown")
                _siteDarkStates.update { prev ->
                    val next = prev.toMutableMap()
                    if (next.size >= 100 && !next.containsKey(host)) {
                        next.keys.firstOrNull()?.let { next.remove(it) }
                    }
                    next[host] = SiteDarkStatus(host = host, state = st, detectedTheme = detected)
                    next
                }
            }
            "ohttpBypass" -> {
                if (json.optBoolean("isPrivate", false)) return
                val host = json.optString("host", "")
                // Only auto-bypass while OHTTP DNS is actually carrying lookups; a 403 with
                // OHTTP off has nothing to do with the relay and must not pollute the list.
                if (host.isNotBlank() && _status.value.isOhttpDnsActive) {
                    if (addOhttpBypassDomain(host)) {
                        WebDebugLogger.log("OHTTP_DNS", "403 auto-bypass added for $host")
                    }
                }
            }
            "fingerprintingBlocked" -> {
                if (json.optBoolean("isPrivate", false)) return
                val ev = resolveBlockedEvent(
                    pageUrl = null,
                    pageHostRaw = json.optString("pageHost"),
                    blockedHostRaw = json.optString("vector").ifBlank { "fp-shield" },
                    normalizeBlocked = false,
                    resourceType = "fingerprinting"
                )
                recordBlockedHit(ev.pageHost, ev.blockedHost, ev.deltaBytes, ev.deltaTimeMs, isTracker = true, isFingerprinting = true)
            }
            "favicon" -> {
                if (json.optBoolean("isPrivate", false)) return
                val pageUrl = json.optString("pageUrl")
                val iconUrl = json.optString("iconUrl")
                // Skip huge inline data: URIs so favicon hints never bloat JVM heap.
                val cacheable = !(iconUrl.startsWith("data:", ignoreCase = true) && iconUrl.length > 16_384)
                if (pageUrl.isNotBlank() && iconUrl.isNotBlank() && cacheable) {
                    AdblockRuleMatcher.normalizeHost(pageUrl)?.let { host ->
                        hostFaviconHints.put(host, iconUrl)
                    }
                    val targetListener = synchronized(faviconListeners) {
                        faviconListeners.removeAll { it.get() == null }
                        faviconListeners.lastOrNull()?.get()
                    }
                    targetListener?.invoke(pageUrl, iconUrl)
                }
            }
            "openInNewTab" -> {
                val url = json.optString("url")
                val active = json.optBoolean("active", false)
                if (url.startsWith("http://", ignoreCase = true) ||
                    url.startsWith("https://", ignoreCase = true)
                ) {
                    val targetListener = synchronized(openTabListeners) {
                        openTabListeners.removeAll { it.get() == null }
                        openTabListeners.lastOrNull()?.get()
                    }
                    targetListener?.invoke(url, active)
                }
            }
            "cookieOpResult" -> {
                val requestId = json.optString("requestId")
                val deferred = pendingCookieOps.remove(requestId) ?: return
                deferred.complete(json)
            }
            "mcpExecResult" -> {
                val requestId = json.optString("requestId")
                val deferred = pendingMcpEvals.remove(requestId) ?: return
                if (!json.optBoolean("ok", false)) {
                    deferred.complete(
                        JSONObject()
                            .put("ok", false)
                            .put("error", json.optString("error", "Script evaluation failed"))
                    )
                    return
                }
                val rawResult = json.optString("resultJson", "")
                val parsed = runCatching { JSONObject(rawResult) }.getOrElse {
                    JSONObject().put("ok", true).put("value", rawResult)
                }
                deferred.complete(parsed)
            }
            "pullFilterChunk" -> {
                val kind = json.optString("kind", "net")
                val rev = json.optString("revision")
                val offset = json.optInt("offset", 0)
                val maxChars = json.optInt("maxChars", 120_000).coerceIn(4_096, 200_000)
                if (filterListRepository.rustHeldActive && RustCore.available) {
                    val heldRev = filterListRepository.heldRevision
                    if (rev.isNotBlank() && rev != heldRev) {
                        pushFilterSyncMetaToExtension(filterListRepository.currentSnapshot)
                        return
                    }
                    val res = RustCore.callOrNull(
                        "abp.getChunk",
                        JSONObject()
                            .put("kind", kind)
                            .put("offset", offset)
                            .put("maxChars", maxChars)
                    ) ?: return
                    postToExtensionPort(
                        JSONObject()
                            .put("type", "filterChunk")
                            .put("kind", kind)
                            .put("revision", res.optString("revision", heldRev))
                            .put("offset", res.optInt("offset", offset))
                            .put("totalLength", res.optInt("totalLength", 0))
                            .put("data", res.optString("data"))
                            .put("done", res.optBoolean("done", true))
                    )
                    return
                }
                val snapshot = filterListRepository.currentSnapshot
                if (rev.isNotBlank() && rev != snapshot.revision) {
                    pushFilterSyncMetaToExtension(snapshot)
                    return
                }
                val chunk = snapshot.getChunk(kind, offset, maxChars)
                postToExtensionPort(
                    JSONObject()
                        .put("type", "filterChunk")
                        .put("kind", chunk.kind)
                        .put("revision", chunk.revision)
                        .put("offset", chunk.offset)
                        .put("totalLength", chunk.totalLength)
                        .put("data", chunk.data)
                        .put("done", chunk.done)
                )
            }
            "videoDimensions" -> {
                val w = json.optInt("width", 0)
                val h = json.optInt("height", 0)
                if (w > 0 && h > 0) {
                    notifyVideoDimensionsChanged(w, h)
                }
            }
            "getBraveCosmetic" -> {
                val requestId = json.optString("requestId")
                val url = json.optString("url")
                if (requestId.isBlank()) return
                val disabled = !prefs.getBoolean(KEY_BRAVE_COSMETIC_ENABLED, true) ||
                    !filterListRepository.rustHeldActive || !RustCore.available || url.isBlank()
                if (disabled) {
                    postToExtensionPort(
                        JSONObject()
                            .put("type", "braveCosmeticResponse")
                            .put("requestId", requestId)
                            .put("enabled", false)
                    )
                    return
                }
                val res = RustCore.callOrNull(
                    "abp.braveCosmetic",
                    JSONObject().put("url", url)
                )
                if (res == null) {
                    postToExtensionPort(
                        JSONObject()
                            .put("type", "braveCosmeticResponse")
                            .put("requestId", requestId)
                            .put("enabled", false)
                    )
                    return
                }
                val hideSelectors = res.optJSONArray("hideSelectors") ?: JSONArray()
                val css = StringBuilder()
                for (i in 0 until hideSelectors.length()) {
                    val sel = hideSelectors.optString(i)
                    if (sel.isNotBlank()) {
                        // Entries already carrying a declaration block
                        // (pure-CSS :style() rules) pass through as-is.
                        if (sel.contains("{")) css.append(sel).append("\n")
                        else css.append(sel).append(" { display: none !important; }\n")
                    }
                }
                val customCss = buildCustomCosmeticCssForHost(
                    AdblockRuleMatcher.normalizeHost(url) ?: ""
                )
                if (customCss.isNotBlank()) css.append(customCss)
                postToExtensionPort(
                    JSONObject()
                        .put("type", "braveCosmeticResponse")
                        .put("requestId", requestId)
                        .put("enabled", true)
                        .put("hideCss", css.toString())
                        .put("exceptions", res.optJSONArray("exceptions") ?: JSONArray())
                        .put("injectedScript", res.optString("injectedScript"))
                        .put("generichide", res.optBoolean("generichide"))
                        .put("proceduralActions", res.optJSONArray("proceduralActions") ?: JSONArray())
                )
            }
            "getBraveHiddenSelectors" -> {
                val requestId = json.optString("requestId")
                if (requestId.isBlank()) return
                var css = ""
                if (prefs.getBoolean(KEY_BRAVE_COSMETIC_ENABLED, true) &&
                    filterListRepository.rustHeldActive && RustCore.available
                ) {
                    val res = RustCore.callOrNull(
                        "abp.braveHiddenSelectors",
                        JSONObject()
                            .put("classes", json.optJSONArray("classes") ?: JSONArray())
                            .put("ids", json.optJSONArray("ids") ?: JSONArray())
                            .put("exceptions", json.optJSONArray("exceptions") ?: JSONArray())
                    )
                    css = res?.optString("css").orEmpty()
                }
                postToExtensionPort(
                    JSONObject()
                        .put("type", "braveHiddenSelectorsResponse")
                        .put("requestId", requestId)
                        .put("css", css)
                )
            }
            "getSiteCosmetic" -> {
                val requestId = json.optString("requestId")
                val host = json.optString("host")
                val includeFilteredGeneric = json.optBoolean("includeFilteredGeneric", false)
                if (requestId.isBlank()) return
                val customCss = buildCustomCosmeticCssForHost(host)
                if (filterListRepository.rustHeldActive && RustCore.available) {
                    val res = RustCore.callOrNull(
                        "abp.resolveSiteCosmetic",
                        JSONObject()
                            .put("host", host)
                            .put("includeFilteredGeneric", includeFilteredGeneric)
                    )
                    val baseSiteCss = res?.optString("siteCss").orEmpty()
                    val mergedSiteCss = when {
                        customCss.isBlank() -> baseSiteCss
                        baseSiteCss.isBlank() -> customCss
                        else -> "$baseSiteCss\n$customCss"
                    }
                    postToExtensionPort(
                        JSONObject()
                            .put("type", "siteCosmeticResponse")
                            .put("requestId", requestId)
                            .put("siteCss", mergedSiteCss)
                            .put("genericCss", res?.optString("genericCss").orEmpty())
                            .put("excludedSelectors", res?.optJSONArray("excludedSelectors") ?: JSONArray())
                    )
                    return
                }
                val snapshot = filterListRepository.currentSnapshot
                val res = snapshot.resolveSiteCosmetic(host)
                val mergedSiteCss = when {
                    customCss.isBlank() -> res.siteCss
                    res.siteCss.isBlank() -> customCss
                    else -> "${res.siteCss}\n$customCss"
                }
                postToExtensionPort(
                    JSONObject()
                        .put("type", "siteCosmeticResponse")
                        .put("requestId", requestId)
                        .put("siteCss", mergedSiteCss)
                        .put("genericCss", "")
                        .put("excludedSelectors", JSONArray(res.excludedGenericSelectors))
                )
            }
            "zapperRuleAdd" -> {
                val host = json.optString("host")
                val selector = json.optString("selector")
                addCustomCosmeticRule(host, selector)
            }
            "zapperRuleUndo" -> {
                val host = json.optString("host")
                val selector = json.optString("selector")
                removeCustomCosmeticRule(host, selector)
            }
            "zapperRuleReset" -> {
                val host = json.optString("host")
                clearCustomCosmeticRulesForHost(host)
            }
            "searchFilterRuleAdded" -> {
                val rule = json.optString("rule")
                if (rule.isNotBlank()) {
                    com.dextop.rust.ui.SearchFilterDialog.appendSearchFilterRule(appContext, rule)
                }
            }
            "getSiteBoost" -> {
                val requestId = json.optString("requestId")
                val host = json.optString("host")
                if (requestId.isBlank()) return
                val boostJson = siteBoostProvider?.invoke(host)?.takeUnless { it.isDefault }?.toJson()
                postToExtensionPort(
                    JSONObject()
                        .put("type", "siteBoostResponse")
                        .put("requestId", requestId)
                        .put("boost", boostJson ?: JSONObject.NULL)
                )
            }
        }
    }

    fun pushSearchFilterConfig(enabled: Boolean, rules: String) {
        postToExtensionPort(
            JSONObject()
                .put("type", "setSearchFilterRules")
                .put("enabled", enabled)
                .put("rules", rules)
        )
    }

    fun recordNativeBlock(pageUrl: String?, blockedUrl: String) {
        val ev = resolveBlockedEvent(
            pageUrl = pageUrl,
            pageHostRaw = null,
            blockedHostRaw = blockedUrl,
            normalizeBlocked = true,
            resourceType = "native-tracker"
        )
        recordBlockedHit(ev.pageHost, ev.blockedHost, ev.deltaBytes, ev.deltaTimeMs, isTracker = true, isFingerprinting = false)
    }

    // Single-entry immutable memo for resolveBlockedEvent's page-host resolution:
    // every block on one page load resolves the same page host without torn key/host reads.
    private data class BlockedPageMemo(val key: String, val host: String)

    @Volatile
    private var blockedPageMemo: BlockedPageMemo? = null

    private data class BlockedEventResolved(
        val pageHost: String,
        val blockedHost: String,
        val deltaBytes: Long,
        val deltaTimeMs: Long
    )

    // One JNI round-trip resolves page host + blocked host + savings estimates
    // (previously up to 4 calls per blocked resource).
    private fun resolveBlockedEvent(
        pageUrl: String?,
        pageHostRaw: String?,
        blockedHostRaw: String,
        normalizeBlocked: Boolean,
        resourceType: String?
    ): BlockedEventResolved {
        // Page-host resolution repeats for every block on the same page:
        // memoize the last resolution; on a hit the remaining fields are
        // resolved locally with the same helpers as the fallback below.
        val memoKey = if (pageHostRaw != null) "H:$pageHostRaw" else "U:${pageUrl.orEmpty()}"
        if (RustCore.available) {
            val memo = blockedPageMemo
            val memoHost = if (memo != null && memo.key == memoKey) memo.host else null
            if (memoHost != null) {
                return BlockedEventResolved(
                    pageHost = memoHost,
                    blockedHost = if (normalizeBlocked) {
                        AdblockRuleMatcher.normalizeHost(blockedHostRaw) ?: blockedHostRaw
                    } else {
                        blockedHostRaw
                    },
                    deltaBytes = AdblockRuleMatcher.estimateBytesSaved(resourceType),
                    deltaTimeMs = AdblockRuleMatcher.estimateTimeSavedMs(resourceType)
                )
            }
            val packed = runCatching {
                RustCore.nativeBlockedEvent(
                    pageUrl = pageUrl.orEmpty(),
                    pageHost = pageHostRaw.orEmpty(),
                    blockedHost = blockedHostRaw,
                    normalizeBlocked = normalizeBlocked,
                    resourceType = resourceType.orEmpty()
                )
            }.getOrNull()
            if (packed != null) {
                val parsed = runCatching {
                    val r = PackedReader(packed)
                    val pageHost = if (r.readU8() != 0) r.readStr() else "global"
                    BlockedEventResolved(
                        pageHost = pageHost,
                        blockedHost = r.readStr(),
                        deltaBytes = r.readLong(),
                        deltaTimeMs = r.readLong()
                    )
                }.getOrNull()
                if (parsed != null) {
                    blockedPageMemo = BlockedPageMemo(memoKey, parsed.pageHost)
                    return parsed
                }
            }
        }
        return BlockedEventResolved(
            pageHost = (if (pageHostRaw != null) {
                AdblockRuleMatcher.normalizeHost(pageHostRaw)
            } else {
                AdblockRuleMatcher.normalizeHost(pageUrl)
            }) ?: "global",
            blockedHost = if (normalizeBlocked) {
                AdblockRuleMatcher.normalizeHost(blockedHostRaw) ?: blockedHostRaw
            } else {
                blockedHostRaw
            },
            deltaBytes = AdblockRuleMatcher.estimateBytesSaved(resourceType),
            deltaTimeMs = AdblockRuleMatcher.estimateTimeSavedMs(resourceType)
        )
    }

    private fun recordBlockedHit(
        pageHost: String,
        blockedHost: String,
        deltaBytes: Long,
        deltaTimeMs: Long,
        isTracker: Boolean,
        isFingerprinting: Boolean
    ) {
        synchronized(pageStatsLock) {
            val current = pageStatsMap[pageHost] ?: PageBlockStats()
            val updatedDomains = buildList {
                add(blockedHost)
                current.recentDomains.forEach { if (it != blockedHost && size < MAX_RECENT_DOMAINS) add(it) }
            }
            pageStatsMap[pageHost] = PageBlockStats(
                count = current.count + 1,
                recentDomains = updatedDomains
            )
        }

        val now = System.currentTimeMillis()
        var shouldPush = false
        var shouldFlush = false
        var adsSnapshot = 0L
        var trackersSnapshot = 0L
        var fpSnapshot = 0L
        var lifetimeBytesSnapshot = 0L
        var lifetimeTimeSnapshot = 0L
        var totalSessionSnapshot = 0L
        var sessionBytesSnapshot = 0L
        var sessionTimeSnapshot = 0L
        var sortedTop: Map<String, Int> = emptyMap()

        synchronized(statsLock) {
            if (!isFingerprinting) {
                topDomainCounts[blockedHost] = (topDomainCounts[blockedHost] ?: 0) + 1
                if (topDomainCounts.size > MAX_TOP_DOMAINS * 2) {
                    val keepKeys = topDomainCounts.entries
                        .sortedByDescending { it.value }
                        .take(MAX_TOP_DOMAINS)
                        .map { it.key }
                        .toSet()
                    topDomainCounts.keys.retainAll(keepKeys)
                }
            }

            // Keep lifetime counters in a mutable accumulator; only push to the StateFlow (which
            // triggers UI recomposition) at most ~4 times per second to avoid jank on busy pages.
            if (!accInitialized) {
                val snap = _status.value
                totalBlockedSessionAcc = snap.totalBlockedSession
                sessionBytesSavedAcc = snap.sessionBytesSaved
                sessionTimeSavedMsAcc = snap.sessionTimeSavedMs
                lifetimeAdsBlockedAcc = snap.lifetimeAdsBlocked
                lifetimeTrackersBlockedAcc = snap.lifetimeTrackersBlocked
                lifetimeFingerprintingBlockedAcc = snap.lifetimeFingerprintingBlocked
                lifetimeBytesSavedAcc = snap.lifetimeBytesSaved
                lifetimeTimeSavedMsAcc = snap.lifetimeTimeSavedMs
                accInitialized = true
            }
            lifetimeAdsBlockedAcc += if (!isTracker) 1L else 0L
            lifetimeTrackersBlockedAcc += if (isTracker) 1L else 0L
            lifetimeFingerprintingBlockedAcc += if (isFingerprinting) 1L else 0L
            lifetimeBytesSavedAcc += deltaBytes
            lifetimeTimeSavedMsAcc += deltaTimeMs
            totalBlockedSessionAcc += 1L
            sessionBytesSavedAcc += deltaBytes
            sessionTimeSavedMsAcc += deltaTimeMs

            if (now - lastStatusPushAt >= 250L) {
                lastStatusPushAt = now
                shouldPush = true
                totalSessionSnapshot = totalBlockedSessionAcc
                sessionBytesSnapshot = sessionBytesSavedAcc
                sessionTimeSnapshot = sessionTimeSavedMsAcc
                adsSnapshot = lifetimeAdsBlockedAcc
                trackersSnapshot = lifetimeTrackersBlockedAcc
                fpSnapshot = lifetimeFingerprintingBlockedAcc
                lifetimeBytesSnapshot = lifetimeBytesSavedAcc
                lifetimeTimeSnapshot = lifetimeTimeSavedMsAcc
                sortedTop = topDomainCounts.entries
                    .sortedByDescending { it.value }
                    .take(MAX_TOP_DOMAINS)
                    .associate { it.key to it.value }
                if (now - lastStatsFlushAt > 1500L) {
                    lastStatsFlushAt = now
                    shouldFlush = true
                }
            }
        }

        if (shouldPush) {
            val pageMapSnapshot = synchronized(pageStatsLock) { HashMap(pageStatsMap) }
            _status.update { snap ->
                snap.copy(
                    totalBlockedSession = totalSessionSnapshot,
                    sessionBytesSaved = sessionBytesSnapshot,
                    sessionTimeSavedMs = sessionTimeSnapshot,
                    lifetimeAdsBlocked = adsSnapshot,
                    lifetimeTrackersBlocked = trackersSnapshot,
                    lifetimeFingerprintingBlocked = fpSnapshot,
                    lifetimeBytesSaved = lifetimeBytesSnapshot,
                    lifetimeTimeSavedMs = lifetimeTimeSnapshot,
                    topBlockedDomains = sortedTop,
                    blockedByPageHost = pageMapSnapshot
                )
            }
            if (shouldFlush) {
                persistLifetimeStats(
                    adsSnapshot,
                    trackersSnapshot,
                    fpSnapshot,
                    lifetimeBytesSnapshot,
                    lifetimeTimeSnapshot,
                    sortedTop
                )
            }
        }
    }

    private fun persistLifetimeStats(
        ads: Long,
        trackers: Long,
        fp: Long,
        bytes: Long,
        timeMs: Long,
        topDomains: Map<String, Int>
    ) {
        val obj = JSONObject()
        topDomains.forEach { (k, v) -> obj.put(k, v) }
        prefs.edit()
            .putLong(KEY_LIFETIME_ADS, ads)
            .putLong(KEY_LIFETIME_TRACKERS, trackers)
            .putLong(KEY_LIFETIME_FP, fp)
            .putLong(KEY_LIFETIME_BYTES, bytes)
            .putLong(KEY_LIFETIME_TIME_MS, timeMs)
            .putString(KEY_TOP_BLOCKED_DOMAINS, obj.toString())
            .apply()
    }

    fun resetPrivacyStats() {
        synchronized(pageStatsLock) { pageStatsMap.clear() }
        synchronized(statsLock) {
            topDomainCounts.clear()
            totalBlockedSessionAcc = 0L
            sessionBytesSavedAcc = 0L
            sessionTimeSavedMsAcc = 0L
            lifetimeAdsBlockedAcc = 0L
            lifetimeTrackersBlockedAcc = 0L
            lifetimeFingerprintingBlockedAcc = 0L
            lifetimeBytesSavedAcc = 0L
            lifetimeTimeSavedMsAcc = 0L
            accInitialized = false
            lastStatusPushAt = 0L
            lastStatsFlushAt = 0L
        }
        blockedPageMemo = null
        prefs.edit()
            .putLong(KEY_LIFETIME_ADS, 0L)
            .putLong(KEY_LIFETIME_TRACKERS, 0L)
            .putLong(KEY_LIFETIME_FP, 0L)
            .putLong(KEY_LIFETIME_BYTES, 0L)
            .putLong(KEY_LIFETIME_TIME_MS, 0L)
            .remove(KEY_TOP_BLOCKED_DOMAINS)
            .apply()
        _status.update { snap ->
            snap.copy(
                totalBlockedSession = 0L,
                sessionBytesSaved = 0L,
                sessionTimeSavedMs = 0L,
                lifetimeAdsBlocked = 0L,
                lifetimeTrackersBlocked = 0L,
                lifetimeFingerprintingBlocked = 0L,
                lifetimeBytesSaved = 0L,
                lifetimeTimeSavedMs = 0L,
                topBlockedDomains = emptyMap(),
                blockedByPageHost = emptyMap()
            )
        }
    }

    fun clearPageStats(url: String?) {
        val host = AdblockRuleMatcher.normalizeHost(url) ?: return
        val snapshot = synchronized(pageStatsLock) {
            pageStatsMap.remove(host)
            HashMap(pageStatsMap)
        }
        _status.update { it.copy(blockedByPageHost = snapshot) }
    }

    fun statsForUrl(url: String?): PageBlockStats {
        val host = AdblockRuleMatcher.normalizeHost(url) ?: return PageBlockStats()
        return synchronized(pageStatsLock) { pageStatsMap[host] } ?: PageBlockStats()
    }

    fun isProtectedForUrl(url: String?): Boolean {
        val snap = _status.value
        return AdblockRuleMatcher.isSiteProtected(url, snap.globalEnabled, snap.allowlistedHosts)
    }

    fun setGlobalEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_GLOBAL_ENABLED, enabled).apply()
        _status.update { it.copy(globalEnabled = enabled) }
        pushConfigToExtension()
    }

    fun setCosmeticEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_COSMETIC_ENABLED, enabled).apply()
        _status.update { it.copy(cosmeticEnabled = enabled) }
        pushConfigToExtension()
    }

    fun setIndonesianEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_INDONESIAN_ENABLED, enabled).apply()
        _status.update { it.copy(indonesianEnabled = enabled) }
        filterListRepository.setBuiltinEnabled(BuiltinFilterList.ABPINDO, enabled)
        pushConfigToExtension()
    }

    fun setSponsorBlockEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_SPONSORBLOCK_ENABLED, enabled).apply()
        _status.update { it.copy(sponsorBlockEnabled = enabled) }
        pushConfigToExtension()
    }

    fun setBlockYoutubeShortsEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_BLOCK_YOUTUBE_SHORTS, enabled).apply()
        _status.update { it.copy(blockYoutubeShortsEnabled = enabled) }
        pushConfigToExtension()
    }

    fun setStrictEtpEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_STRICT_ETP, enabled).apply()
        _status.update { it.copy(strictEtpEnabled = enabled) }
        attachedRuntime?.let { applyRuntimePrivacySettings(it) }
    }

    fun setHttpsOnlyMode(mode: HttpsOnlyMode) {
        prefs.edit().putString(KEY_HTTPS_ONLY_MODE, mode.name).apply()
        _status.update { it.copy(httpsOnlyMode = mode) }
        attachedRuntime?.let { applyRuntimePrivacySettings(it) }
    }

    fun setPrivateLockEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_PRIVATE_LOCK_ENABLED, enabled).apply()
        _status.update { it.copy(privateLockEnabled = enabled) }
    }

    fun setGlobalDarkModePolicy(policy: GlobalDarkModePolicy) {
        prefs.edit()
            .putString(KEY_GLOBAL_DARK_MODE_POLICY, policy.name)
            .putBoolean(KEY_GLOBAL_FORCE_DARK_MODE, policy == GlobalDarkModePolicy.ALWAYS_ON)
            .apply()
        _status.update { it.copy(globalDarkModePolicy = policy) }
        attachedRuntime?.let { applyRuntimePrivacySettings(it) }
        pushConfigToExtension()
    }

    fun setWebDebugEnabled(enabled: Boolean) {
        WebDebugLogger.setEnabled(appContext, enabled)
        pushConfigToExtension()
    }

    fun setFingerprintingMode(mode: FingerprintingMode) {
        prefs.edit().putString(KEY_FINGERPRINTING_MODE, mode.name).apply()
        val updated = _status.updateAndGet { it.copy(fingerprintingMode = mode) }
        notifyProfileFingerprintMutated(updated)
        attachedRuntime?.let { applyRuntimePrivacySettings(it) }
        pushConfigToExtension()
    }

    fun setStealthModeEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_STEALTH_MODE, enabled).apply()
        val updated = _status.updateAndGet { it.copy(stealthModeEnabled = enabled) }
        notifyProfileFingerprintMutated(updated)
        attachedRuntime?.let { applyRuntimePrivacySettings(it) }
        pushConfigToExtension()
    }

    fun setPreventLanguageFingerprinting(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_PREVENT_LANG_FP, enabled).apply()
        val updated = _status.updateAndGet { it.copy(preventLanguageFingerprinting = enabled) }
        notifyProfileFingerprintMutated(updated)
        attachedRuntime?.let { applyRuntimePrivacySettings(it) }
        pushConfigToExtension()
    }

    fun setIdentityPreset(preset: IdentityProfilePreset) {
        prefs.edit().putString(KEY_IDENTITY_PRESET, preset.name).apply()
        val updated = _status.updateAndGet { it.copy(identityPreset = preset, webglRendererOverride = "") }
        notifyProfileFingerprintMutated(updated)
        attachedRuntime?.let { applyRuntimePrivacySettings(it) }
        pushConfigToExtension()
    }

    fun setDeterministicNoiseEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_DETERMINISTIC_NOISE, enabled).apply()
        val updated = _status.updateAndGet { it.copy(deterministicNoiseEnabled = enabled) }
        notifyProfileFingerprintMutated(updated)
        pushConfigToExtension()
    }

    fun regenerateProfileSeed(): String {
        val nextSeed = FingerprintProfileEngine.generateProfileSeed()
        prefs.edit().putString(KEY_PROFILE_SEED, nextSeed).apply()
        val updated = _status.updateAndGet { it.copy(profileSeed = nextSeed) }
        notifyProfileFingerprintMutated(updated)
        pushConfigToExtension()
        return nextSeed
    }

    fun setScreenPreset(preset: ScreenProfilePreset) {
        prefs.edit().putString(KEY_SCREEN_PRESET, preset.name).apply()
        val updated = _status.updateAndGet { it.copy(screenPreset = preset) }
        persistStartupEnv(updated.timezoneOverride, updated.localeOverride, preset.name)
        notifyProfileFingerprintMutated(updated)
        attachedRuntime?.let { applyRuntimePrivacySettings(it) }
        pushConfigToExtension()
    }

    fun setColorSchemeOverride(override: ColorSchemeOverride) {
        prefs.edit().putString(KEY_COLOR_SCHEME_OVERRIDE, override.name).apply()
        val updated = _status.updateAndGet { it.copy(colorSchemeOverride = override) }
        notifyProfileFingerprintMutated(updated)
        attachedRuntime?.let { applyRuntimePrivacySettings(it) }
        pushConfigToExtension()
    }

    fun setWebRtcPolicy(policy: WebRtcPolicy) {
        prefs.edit().putString(KEY_WEBRTC_POLICY, policy.name).apply()
        val updated = _status.updateAndGet { it.copy(webRtcPolicy = policy) }
        notifyProfileFingerprintMutated(updated)
        syncNativeFingerprintPrefs()
    }

    fun setTimezoneOverride(rawTz: String): Boolean {
        val trimmed = rawTz.trim()
        val normalized = if (trimmed.isEmpty()) "" else {
            FingerprintProfileEngine.normalizeTimezoneId(trimmed).ifEmpty { return false }
        }
        prefs.edit().putString(KEY_TIMEZONE_OVERRIDE, normalized).apply()
        val updated = _status.updateAndGet { it.copy(timezoneOverride = normalized) }
        persistStartupEnv(normalized, updated.localeOverride)
        notifyProfileFingerprintMutated(updated)
        pushConfigToExtension()
        return true
    }

    fun setLocaleOverride(rawLocale: String): Boolean {
        val trimmed = rawLocale.trim()
        val normalized = if (trimmed.isEmpty()) "" else {
            FingerprintProfileEngine.normalizeLocaleTag(trimmed).ifEmpty { return false }
        }
        prefs.edit().putString(KEY_LOCALE_OVERRIDE, normalized).apply()
        val updated = _status.updateAndGet { it.copy(localeOverride = normalized) }
        persistStartupEnv(updated.timezoneOverride, normalized)
        notifyProfileFingerprintMutated(updated)
        attachedRuntime?.let { applyRuntimePrivacySettings(it) }
        pushConfigToExtension()
        return true
    }

    fun setSpoofWebGlEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_SPOOF_WEBGL, enabled).apply()
        val updated = _status.updateAndGet { it.copy(spoofWebGlEnabled = enabled) }
        notifyProfileFingerprintMutated(updated)
        syncNativeFingerprintPrefs()
        pushConfigToExtension()
    }

    fun setSpoofDeviceSpecsEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_SPOOF_DEVICE_SPECS, enabled).apply()
        val updated = _status.updateAndGet { it.copy(spoofDeviceSpecsEnabled = enabled) }
        notifyProfileFingerprintMutated(updated)
        syncNativeFingerprintPrefs()
        pushConfigToExtension()
    }

    fun setBlockSensorsAndBattery(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_BLOCK_SENSORS_BATTERY, enabled).apply()
        val updated = _status.updateAndGet { it.copy(blockSensorsAndBattery = enabled) }
        notifyProfileFingerprintMutated(updated)
        syncNativeFingerprintPrefs()
    }

    fun setSecureDns(
        mode: SecureDnsMode,
        provider: SecureDnsProvider,
        customUri: String = _status.value.customDohUri,
        obliviousHttpEnabled: Boolean = _status.value.obliviousHttpDnsEnabled,
        obliviousPreset: ObliviousDnsPreset = _status.value.obliviousDnsPreset,
        customOhttpRelayUri: String = _status.value.customOhttpRelayUri,
        customOhttpConfigUri: String = _status.value.customOhttpConfigUri,
        customOhttpTargetUri: String = _status.value.customOhttpTargetUri
    ) {
        val cleanCustom = customUri.trim()
        val cleanRelay = customOhttpRelayUri.trim()
        val cleanConfig = customOhttpConfigUri.trim()
        val cleanTarget = customOhttpTargetUri.trim()
        var ohttpEndpointChanged = false
        prefs.edit()
            .putString(KEY_SECURE_DNS_MODE, mode.name)
            .putString(KEY_SECURE_DNS_PROVIDER, provider.name)
            .putString(KEY_CUSTOM_DOH_URI, cleanCustom)
            .putBoolean(KEY_OHTTP_DNS_ENABLED, obliviousHttpEnabled)
            .putString(KEY_OHTTP_DNS_PRESET, obliviousPreset.name)
            .putString(KEY_CUSTOM_OHTTP_RELAY_URI, cleanRelay)
            .putString(KEY_CUSTOM_OHTTP_CONFIG_URI, cleanConfig)
            .putString(KEY_CUSTOM_OHTTP_TARGET_URI, cleanTarget)
            .apply()
        _status.update { prev ->
            ohttpEndpointChanged =
                obliviousPreset != prev.obliviousDnsPreset ||
                    cleanRelay != prev.customOhttpRelayUri ||
                    cleanConfig != prev.customOhttpConfigUri ||
                    cleanTarget != prev.customOhttpTargetUri
            prev.copy(
                secureDnsMode = mode,
                secureDnsProvider = provider,
                customDohUri = cleanCustom,
                obliviousHttpDnsEnabled = obliviousHttpEnabled,
                obliviousDnsPreset = obliviousPreset,
                customOhttpRelayUri = cleanRelay,
                customOhttpConfigUri = cleanConfig,
                customOhttpTargetUri = cleanTarget
            )
        }
        // Bypass entries were earned against the previous relay/target; don't carry them over.
        if (ohttpEndpointChanged) clearOhttpBypassDomains()
        attachedRuntime?.let { applyRuntimePrivacySettings(it) }
    }

    fun toggleSiteAllowlist(url: String?): Boolean {
        val host = AdblockRuleMatcher.normalizeHost(url) ?: return false
        var nowProtected = true
        var updatedSet: Set<String> = emptySet()
        _status.update { snap ->
            val current = snap.allowlistedHosts.toMutableSet()
            nowProtected = if (current.contains(host)) {
                current.remove(host)
                true
            } else {
                current.add(host)
                false
            }
            updatedSet = current.toSet()
            snap.copy(allowlistedHosts = updatedSet)
        }
        prefs.edit().putStringSet(scopedPrefKey(activeProfileId, KEY_ALLOWLIST), updatedSet).apply()
        AdblockRuleMatcher.syncAllowlistedHosts(updatedSet)
        pushConfigToExtension()
        notifyAllowlistChanged(host)
        return nowProtected
    }

    fun addOhttpBypassDomain(url: String?): Boolean {
        val host = AdblockRuleMatcher.normalizeHost(url) ?: return false
        var added = false
        var updatedSet: Set<String> = emptySet()
        _status.update { snap ->
            val current = snap.ohttpBypassDomains.toMutableSet()
            if (current.size >= MAX_OHTTP_BYPASS_DOMAINS && host !in current) {
                snap
            } else if (current.add(host)) {
                added = true
                updatedSet = current.toSet()
                snap.copy(ohttpBypassDomains = updatedSet)
            } else {
                snap
            }
        }
        if (added) {
            prefs.edit().putStringSet(scopedPrefKey(activeProfileId, KEY_OHTTP_BYPASS), updatedSet).apply()
            attachedRuntime?.let { applyRuntimePrivacySettings(it) }
        }
        return added
    }

    fun removeOhttpBypassDomain(url: String?): Boolean {
        val host = AdblockRuleMatcher.normalizeHost(url) ?: return false
        var removed = false
        var updatedSet: Set<String> = emptySet()
        _status.update { snap ->
            val current = snap.ohttpBypassDomains.toMutableSet()
            if (current.remove(host)) {
                removed = true
                updatedSet = current.toSet()
                snap.copy(ohttpBypassDomains = updatedSet)
            } else {
                snap
            }
        }
        if (removed) {
            prefs.edit().putStringSet(scopedPrefKey(activeProfileId, KEY_OHTTP_BYPASS), updatedSet).apply()
            attachedRuntime?.let { applyRuntimePrivacySettings(it) }
        }
        return removed
    }

    fun clearOhttpBypassDomains() {
        prefs.edit().remove(scopedPrefKey(activeProfileId, KEY_OHTTP_BYPASS)).apply()
        _status.update { it.copy(ohttpBypassDomains = emptySet()) }
    }

    fun cycleOhttpProvider(): ObliviousDnsPreset {
        val presets = ObliviousDnsPreset.entries.filter { it != ObliviousDnsPreset.CUSTOM }
        var next = ObliviousDnsPreset.FASTLY_CLOUDFLARE
        _status.update { snap ->
            val nextIndex = (presets.indexOf(snap.obliviousDnsPreset) + 1) % presets.size
            next = presets[nextIndex]
            snap.copy(obliviousDnsPreset = next)
        }
        prefs.edit().putString(KEY_OHTTP_DNS_PRESET, next.name).apply()
        clearOhttpBypassDomains()
        attachedRuntime?.let { applyRuntimePrivacySettings(it) }
        pushConfigToExtension()
        return next
    }

    fun addCustomBlockedDomain(rawDomain: String): Boolean {
        val normalized = AdblockRuleMatcher.normalizeHost(rawDomain) ?: return false
        var added = false
        _status.update { snap ->
            val current = snap.customBlockedDomains.toMutableSet()
            if (current.add(normalized)) {
                added = true
                prefs.edit().putStringSet(scopedPrefKey(activeProfileId, KEY_CUSTOM_RULES), current).apply()
                snap.copy(customBlockedDomains = current.toSet())
            } else {
                snap
            }
        }
        if (added) {
            pushConfigToExtension()
        }
        return added
    }

    fun removeCustomBlockedDomain(domain: String): Boolean {
        val normalized = AdblockRuleMatcher.normalizeHost(domain)
            ?: domain.trim().lowercase(Locale.ROOT).takeIf { it.isNotEmpty() }
            ?: return false
        var removed = false
        _status.update { snap ->
            val current = snap.customBlockedDomains.toMutableSet()
            if (current.remove(normalized) || current.remove(domain)) {
                removed = true
                prefs.edit().putStringSet(scopedPrefKey(activeProfileId, KEY_CUSTOM_RULES), current).apply()
                snap.copy(customBlockedDomains = current.toSet())
            } else {
                snap
            }
        }
        if (removed) {
            pushConfigToExtension()
        }
        return removed
    }

    @Volatile
    var siteBoostProvider: ((String) -> com.dextop.rust.data.SiteBoostConfig?)? = null

    private fun customCosmeticPrefKey(profileId: String = activeProfileId): String =
        scopedPrefKey(profileId, KEY_CUSTOM_COSMETIC_RULES)

    fun customCosmeticRules(profileId: String = activeProfileId): Set<String> =
        prefs.getStringSet(customCosmeticPrefKey(profileId), emptySet())?.toSet() ?: emptySet()

    fun addCustomCosmeticRule(rawHost: String, rawSelector: String): Boolean {
        val host = AdblockRuleMatcher.normalizeHost(rawHost) ?: return false
        val sel = rawSelector.trim()
        if (sel.isEmpty() || sel.length > 256) return false
        val validated = if (RustCore.available) {
            val res = RustCore.callOrNull(
                "abp.validateCustomCosmetic",
                JSONObject().put("host", host).put("selector", sel)
            )
            if (res?.optBoolean("valid", false) == true) res.optString("rule") else null
        } else {
            val lower = sel.lowercase(Locale.ROOT)
            if (sel.contains('{') || sel.contains('}') || sel.contains(';') ||
                lower in setOf("*", "html", "body", ":root", "head")
            ) null else "$host##$sel"
        } ?: return false
        val key = customCosmeticPrefKey()
        val current = prefs.getStringSet(key, emptySet())?.toMutableSet() ?: mutableSetOf()
        val added = current.add(validated)
        if (added) {
            prefs.edit().putStringSet(key, current).apply()
        }
        return added
    }

    fun removeCustomCosmeticRule(rawHost: String, rawSelector: String): Boolean {
        val host = AdblockRuleMatcher.normalizeHost(rawHost) ?: return false
        val rule = "$host##${rawSelector.trim()}"
        val key = customCosmeticPrefKey()
        val current = prefs.getStringSet(key, emptySet())?.toMutableSet() ?: mutableSetOf()
        val removed = current.remove(rule)
        if (removed) {
            prefs.edit().putStringSet(key, current).apply()
        }
        return removed
    }

    fun clearCustomCosmeticRulesForHost(rawHost: String): Int {
        val host = AdblockRuleMatcher.normalizeHost(rawHost) ?: return 0
        val prefix = "$host##"
        val key = customCosmeticPrefKey()
        val current = prefs.getStringSet(key, emptySet())?.toMutableSet() ?: mutableSetOf()
        val before = current.size
        current.removeAll { it.startsWith(prefix) }
        val removed = before - current.size
        if (removed > 0) {
            prefs.edit().putStringSet(key, current).apply()
        }
        return removed
    }

    fun buildCustomCosmeticCssForHost(rawHost: String): String {
        val rules = customCosmeticRules()
        if (rules.isEmpty()) return ""
        val host = AdblockRuleMatcher.normalizeHost(rawHost) ?: return ""
        if (RustCore.available) {
            val arr = JSONArray().apply { rules.forEach(::put) }
            val res = RustCore.callOrNull(
                "abp.buildCustomCosmeticCss",
                JSONObject().put("host", host).put("rules", arr)
            )
            if (res != null) return res.optString("css", "")
        }
        val prefix = "$host##"
        val sels = rules.filter { it.startsWith(prefix) }.map { it.removePrefix(prefix) }.filter { it.isNotBlank() }
        return if (sels.isEmpty()) "" else "${sels.joinToString(",")}{display:none!important}"
    }

    fun sendStartZapper() {
        postToExtensionPort(JSONObject().put("type", "startZapper"))
    }

    fun sendStopZapper() {
        postToExtensionPort(JSONObject().put("type", "stopZapper"))
    }

    fun sendToggleLinkHints() {
        postToExtensionPort(JSONObject().put("type", "toggleLinkHints"))
    }

    fun sendApplySiteBoost(host: String, config: com.dextop.rust.data.SiteBoostConfig) {
        val norm = config.normalized()
        postToExtensionPort(
            JSONObject()
                .put("type", "applySiteBoost")
                .put("host", host)
                .put("boost", if (norm.isDefault) JSONObject.NULL else norm.toJson())
        )
    }

    fun clearProfileAdblockData(profileId: String) {
        if (profileId.isBlank() || profileId == BrowserProfile.DEFAULT_PROFILE_ID) return
        prefs.edit()
            .remove(scopedPrefKey(profileId, KEY_ALLOWLIST))
            .remove(scopedPrefKey(profileId, KEY_CUSTOM_RULES))
            .remove(scopedPrefKey(profileId, KEY_CUSTOM_COSMETIC_RULES))
            .remove(scopedPrefKey(profileId, KEY_OHTTP_BYPASS))
            .apply()
    }

    fun setBuiltinFilterListEnabled(list: BuiltinFilterList, enabled: Boolean) {
        if (list == BuiltinFilterList.ABPINDO) {
            prefs.edit().putBoolean(KEY_INDONESIAN_ENABLED, enabled).apply()
            _status.update { it.copy(indonesianEnabled = enabled) }
            pushConfigToExtension()
        } else if (list == BuiltinFilterList.YOUTUBE_SHORTS) {
            prefs.edit().putBoolean(KEY_BLOCK_YOUTUBE_SHORTS, enabled).apply()
            _status.update { it.copy(blockYoutubeShortsEnabled = enabled) }
            pushConfigToExtension()
        }
        filterListRepository.setBuiltinEnabled(list, enabled)
    }

    fun addCustomFilterList(url: String): Boolean = filterListRepository.addCustomFilterList(url)

    fun setCustomFilterListEnabled(url: String, enabled: Boolean) {
        filterListRepository.setCustomFilterListEnabled(url, enabled)
    }

    fun removeCustomFilterList(url: String): Boolean = filterListRepository.removeCustomFilterList(url)

    fun refreshFilterListsNow(force: Boolean = true) {
        filterListRepository.refreshListsNow(force = force)
    }

    fun setFilterUpdateInterval(interval: FilterUpdateInterval) {
        filterListRepository.setAutoUpdateInterval(interval)
    }

    private fun postToExtensionPort(payload: JSONObject) {
        val emit = Runnable {
            runCatching { activePort?.postMessage(payload) }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            emit.run()
        } else {
            mainLooperHandler.post(emit)
        }
    }

    private fun pushFilterSyncMetaToExtension(snapshot: AbpFilterEngine.CompiledFilterSnapshot) {
        val rev = if (filterListRepository.rustHeldActive) filterListRepository.heldRevision else snapshot.revision
        val netCount = if (filterListRepository.rustHeldActive) filterListRepository.heldNetworkRuleCount else snapshot.networkRuleCount
        val cosCount = if (filterListRepository.rustHeldActive) {
            filterListRepository.heldCosmeticRuleCount
        } else {
            snapshot.genericCosmeticCount + snapshot.specificCosmeticCount
        }
        val excludedDomains = if (filterListRepository.rustHeldActive && RustCore.available && rev != "empty") {
            RustCore.callOrNull("abp.excludedGenericDomains")?.optJSONArray("domains") ?: JSONArray()
        } else {
            JSONArray()
        }
        postToExtensionPort(
            JSONObject()
                .put("type", "filterSyncMeta")
                .put("revision", rev)
                .put("networkRuleCount", netCount)
                .put("cosmeticRuleCount", cosCount)
                .put("cssValidated", filterListRepository.rustHeldActive && filterListRepository.heldCssValidated)
                .put("excludedGenericDomains", excludedDomains)
        )
    }

    private fun pushConfigToExtension() {
        if (activePort == null) return
        val snap = _status.value
        val shieldConfig = snap.toShieldConfig(lastDesktopModeForSync)
        val identity = FingerprintProfileEngine.resolveDesktopIdentity(
            desktopMode = lastDesktopModeForSync,
            stealthModeEnabled = snap.stealthModeEnabled,
            requestedPreset = snap.identityPreset,
            fingerprintingMode = snap.fingerprintingMode,
            customUserAgent = snap.customUserAgent
        )
        val reducedAcceptLang = FingerprintProfileEngine.resolveAcceptLanguageHeader(shieldConfig)
        val effectiveLocale = FingerprintProfileEngine.resolveEffectiveLocaleTag(shieldConfig)
        val payload = JSONObject().apply {
            put("type", "config")
            put("enabled", snap.globalEnabled)
            put("cosmeticEnabled", snap.cosmeticEnabled)
            put("indonesianEnabled", snap.indonesianEnabled)
            put("sponsorBlockEnabled", snap.sponsorBlockEnabled)
            put("blockYoutubeShorts", snap.blockYoutubeShortsEnabled)
            put("fingerprintingMode", snap.fingerprintingMode.name)
            put("stealthMode", snap.stealthModeEnabled)
            put("identityPreset", snap.identityPreset.name)
            put("deterministicNoiseEnabled", snap.deterministicNoiseEnabled)
            put("profileSeed", snap.profileSeed)
            put("desktopUserAgent", identity?.userAgent.orEmpty())
            put("screenPreset", snap.screenPreset.name)
            put("screenWidth", snap.screenPreset.width)
            put("screenHeight", snap.screenPreset.height)
            put("screenDpr", snap.screenPreset.dpr.toDouble())
            put(
                "hardwareConcurrency",
                if (snap.fingerprintingMode == FingerprintingMode.STRICT) 2
                else snap.hardwareConcurrencyOverride.takeIf { it in 2..32 }
                    ?: (identity?.hardwareConcurrency ?: 8)
            )
            put("maxTouchPoints", identity?.maxTouchPoints ?: 0)
            put("preventLanguageFingerprinting", snap.preventLanguageFingerprinting)
            put("localeOverride", snap.localeOverride)
            put("effectiveLocaleTag", effectiveLocale)
            put("reducedAcceptLanguage", reducedAcceptLang)
            put("timezoneOverride", snap.timezoneOverride)
            put("engineFirefoxVersion", BuildConfig.FIREFOX_VERSION)
            put("debugLoggingEnabled", WebDebugLogger.isEnabled(appContext))
            put("ohttpDnsActive", snap.isOhttpDnsActive)
            if (com.dextop.rust.RustCore.available) {
                com.dextop.rust.RustCore.callOrNull("perf.extensionConfig")?.let { perfCfg ->
                    put("perfConfig", perfCfg)
                }
            }
            put("sponsorBlockCategories", JSONArray(DEFAULT_SPONSORBLOCK_CATEGORIES))
            put("allowlistedHosts", JSONArray(snap.allowlistedHosts.toList()))
            put("customBlockedDomains", JSONArray(snap.customBlockedDomains.toList()))
            put("siteDesktopMobileHosts", JSONArray(siteDesktopMobileHosts.toList()))
            put("darkModeOverrides", JSONObject().apply {
                darkModeOverrides.forEach { (h, mode) -> put(h, mode) }
            })
            put("globalDarkMode", snap.globalDarkModePolicy.name)
            put("systemIsDark", systemIsDark)
        }
        postToExtensionPort(payload)
    }
}
