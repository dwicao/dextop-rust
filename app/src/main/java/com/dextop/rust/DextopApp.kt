package com.dextop.rust

import android.app.Application
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.system.Os
import com.dextop.rust.adblock.AdblockManager
import com.dextop.rust.adblock.ColorSchemeOverride
import com.dextop.rust.adblock.DesktopFontInstaller
import com.dextop.rust.adblock.FingerprintProfileEngine
import com.dextop.rust.adblock.FingerprintingMode
import com.dextop.rust.adblock.ScreenProfilePreset
import com.dextop.rust.agent.McpCallResponse
import com.dextop.rust.agent.McpProtocol
import com.dextop.rust.crash.CrashLogger
import com.dextop.rust.crash.WebDebugLogger
import com.dextop.rust.data.BrowserRepository
import com.dextop.rust.data.RustStore
import com.dextop.rust.data.MultiConnectionDownloader
import com.dextop.rust.dex.DexEnvironment
import com.dextop.rust.dex.DexState
import com.dextop.rust.extensions.ExtensionManager
import com.dextop.rust.mcp.DextopMcpBridge
import com.dextop.rust.mcp.DextopMcpServer
import com.dextop.rust.mcp.DextopMcpService
import com.dextop.rust.profiles.LocalProxyBridge
import com.dextop.rust.profiles.ProfileManager
import com.dextop.rust.tabs.FaviconLoader
import com.dextop.rust.torrent.TorrentManager
import com.dextop.rust.tabs.TabManager
import org.mozilla.geckoview.GeckoRuntime
import org.mozilla.geckoview.GeckoRuntimeSettings
import java.util.TimeZone

class DextopApp : Application() {

    lateinit var geckoRuntime: GeckoRuntime
        private set

    lateinit var adblockManager: AdblockManager
        private set

    lateinit var profileManager: ProfileManager
        private set

    lateinit var localProxyBridge: LocalProxyBridge
        private set

    lateinit var repository: BrowserRepository
        private set

    lateinit var downloader: MultiConnectionDownloader
        private set

    lateinit var extensionManager: ExtensionManager
        private set

    lateinit var torrentManager: TorrentManager
        private set

    lateinit var mcpBridge: DextopMcpBridge
        private set

    lateinit var mcpServer: DextopMcpServer
        private set

    /** Precomputed in Application so BrowserActivity doesn't re-inspect the environment. */
    lateinit var initialDexState: DexState
        private set

    private val mainHandler = Handler(Looper.getMainLooper())

    override fun onCreate() {
        super.onCreate()
        CrashLogger.install(this)

        // Rust core (libdextop_core.so) backs all ported pure logic. Touch
        // it once here so a missing/broken native build is visible in logs
        // at startup instead of failing later inside a feature.
        try {
            WebDebugLogger.log("RustCore", "available=${RustCore.available} version=${RustCore.coreVersion()}")
        } catch (t: Throwable) {
            WebDebugLogger.log("RustCore", "probe failed: ${t.message}")
        }

        // Rust-owned persistence must be ready before any repository or
        // startup-env reader touches it (including in child processes).
        RustStore.init(this)

        // Apply profile timezone before child (:tab / :isolatedTab) processes or Gecko ICU initialize.
        val startupEnv = AdblockManager.readStartupEnv(this)
        if (startupEnv.timezoneOverride.isNotBlank()) {
            runCatching {
                Os.setenv("TZ", startupEnv.timezoneOverride, true)
                TimeZone.setDefault(TimeZone.getTimeZone(startupEnv.timezoneOverride))
            }
        }

        // GeckoView launches :tab, :isolatedTab, :gpu, :media, and :crashhelper services in separate processes.
        // Only the main browser process must initialize GeckoRuntime, repositories, and preferences.
        if (!CrashLogger.isMainProcess(this)) {
            return
        }

        localProxyBridge = LocalProxyBridge()
        adblockManager = AdblockManager(this).apply { deferNativeSync = true }
        profileManager = ProfileManager(this, adblockManager.status.value)
        val activeProfile = profileManager.activeProfile.value
        adblockManager.attachProxyBridge(localProxyBridge)
        adblockManager.applyProfile(activeProfile, runtime = null, deferNativeSync = true)
        adblockManager.onProfileFingerprintMutated = { st ->
            profileManager.syncFromAdblockStatus(st)
        }
        FaviconLoader.localProxyProvider = {
            localProxyBridge.currentProxy() to localProxyBridge.boundPort
        }
        FaviconLoader.cacheDirProvider = { this@DextopApp.cacheDir }

        repository = BrowserRepository(this, activeProfile.id)
        adblockManager.siteDesktopMobileHosts = repository.siteDesktopMobileHosts()
        downloader = MultiConnectionDownloader(this, repository).apply {
            localProxyProvider = {
                localProxyBridge.currentProxy() to localProxyBridge.boundPort
            }
        }
        extensionManager = ExtensionManager(this).apply {
            activeContextIdProvider = {
                profileManager.activeProfile.value.geckoContextId
            }
        }
        torrentManager = TorrentManager(this) {
            adblockManager.status.value.activeProxy.isEnabled
        }.apply { restore() }

        val status = adblockManager.status.value
        val contentBlockingSettings = AdblockManager.buildContentBlockingSettings(status)

        val initialDexState = DexEnvironment.inspect(
            context = this,
            config = resources.configuration,
            preference = repository.desktopModePreference
        )
        this.initialDexState = initialDexState
        WebDebugLogger.log(
            "DESKTOP_MODE",
            "cold-start pref=${repository.desktopModePreference} effectiveUa=${initialDexState.effectiveDesktopUserAgent} " +
                "effectiveLayout=${initialDexState.effectiveDesktopLayout} widthDp=${resources.configuration.screenWidthDp}",
            force = true
        )
        val initialShieldConfig = status.toShieldConfig(initialDexState.effectiveDesktopUserAgent)
        val effectiveTz = status.timezoneOverride.ifBlank { startupEnv.timezoneOverride }
        val effectiveLocale = FingerprintProfileEngine.resolveEffectiveLocaleTag(initialShieldConfig)
        profileManager.recordRuntimeBootFingerprint(effectiveTz, status.screenPreset)
        val colorScheme = when (status.colorSchemeOverride) {
            ColorSchemeOverride.DARK -> GeckoRuntimeSettings.COLOR_SCHEME_DARK
            ColorSchemeOverride.LIGHT -> GeckoRuntimeSettings.COLOR_SCHEME_LIGHT
            ColorSchemeOverride.SYSTEM -> GeckoRuntimeSettings.COLOR_SCHEME_SYSTEM
        }

        val initialTrrMode = if (activeProfile.proxy.isEnabled) {
            GeckoRuntimeSettings.TRR_MODE_OFF
        } else {
            status.effectiveTrrMode
        }

        val runtimeSettings = GeckoRuntimeSettings.Builder()
            .contentBlocking(contentBlockingSettings)
            .extensionsProcessEnabled(true)
            .extensionsWebAPIEnabled(true)
            .globalPrivacyControlEnabled(status.fingerprintingMode != FingerprintingMode.OFF)
            .useMaxScreenDepth(false)
            .trustedRecursiveResolverMode(initialTrrMode)
            .apply {
                val fallbackTrrUri = status.effectiveTrrFallbackUri
                if (!activeProfile.proxy.isEnabled && fallbackTrrUri.isNotBlank()) {
                    defaultRecursiveResolverUri(fallbackTrrUri)
                    trustedRecursiveResolverUri(fallbackTrrUri)
                }
                if (effectiveTz.isNotBlank()) {
                    extras(Bundle().apply {
                        putString("env0", "TZ=$effectiveTz")
                    })
                }
                if (status.localeOverride.isNotBlank() ||
                    status.fingerprintingMode == FingerprintingMode.STRICT ||
                    (status.fingerprintingMode != FingerprintingMode.OFF && status.preventLanguageFingerprinting)
                ) {
                    locales(arrayOf(effectiveLocale))
                }
                if (status.screenPreset != ScreenProfilePreset.DEVICE_DEX &&
                    status.screenPreset.width > 0 &&
                    status.screenPreset.height > 0
                ) {
                    screenSizeOverride(status.screenPreset.width, status.screenPreset.height)
                    if (status.screenPreset.dpr > 0f) {
                        displayDensityOverride(status.screenPreset.dpr)
                    }
                }
            }
            .preferredColorScheme(colorScheme)
            .webManifest(true)
            .automaticFontSizeAdjustment(false)
            .fontSizeFactor(1.0f)
            .consoleOutput(BuildConfig.DEBUG)
            .build()

        // Install desktop compatibility TTFs into existing Gecko profiles BEFORE GeckoRuntime initializes gfxFT2FontList.
        val desktopFontsEnabled = initialDexState.effectiveDesktopUserAgent &&
            status.fingerprintingMode != FingerprintingMode.OFF
        val fontSyncKey = "${desktopFontsEnabled}|${activeProfile.identityPreset}"
        val prefs = getSharedPreferences("dextop_font_sync", MODE_PRIVATE)
        val alreadySynced = prefs.getString("key", null) == fontSyncKey
        val syncedProfileFontDirs = if (alreadySynced) {
            1
        } else {
            val r = runCatching {
                DesktopFontInstaller.syncProfileFonts(this, desktopFontsEnabled, activeProfile.identityPreset)
            }.getOrDefault(0)
            if (r > 0) prefs.edit().putString("key", fontSyncKey).apply()
            r
        }

        geckoRuntime = GeckoRuntime.create(this, runtimeSettings)
        if (desktopFontsEnabled && syncedProfileFontDirs == 0) {
            Thread {
                repeat(20) {
                    Thread.sleep(250)
                    val synced = runCatching {
                        DesktopFontInstaller.syncProfileFonts(
                            this,
                            true,
                            profileManager.activeProfile.value.identityPreset
                        )
                    }.getOrDefault(0)
                    if (synced > 0) return@Thread
                }
            }.apply {
                isDaemon = true
                name = "DextopFontSync"
                start()
            }
        }
        downloader.attachRuntime(geckoRuntime)
        geckoRuntime.delegate = GeckoRuntime.Delegate {
            CrashLogger.logNonFatal(
                this,
                "GeckoRuntime.onShutdown",
                null,
                "GeckoRuntime shut down unexpectedly"
            )
        }
        adblockManager.installAndAttach(geckoRuntime)
        extensionManager.attach(geckoRuntime)

        // MCP objects must exist before BrowserActivity.onCreate() reads them, but starting the
        // loopback server and applying the full native pref set are not needed for the first frame.
        mcpBridge = DextopMcpBridge(this)
        mcpServer = DextopMcpServer(this) { toolName, args ->
            mcpBridge.executeTool(toolName, args)
        }

        // Apply initial identity/fingerprint prefs using the environment-scoped
        // choice (so a phone user who unchecked Desktop never gets a desktop UA
        // written back into Gecko prefs.js on cold start).
        val initialIsDesktopEnv = initialDexState.isSamsungDex ||
            initialDexState.isDeskUiMode ||
            initialDexState.hasExternalDisplay ||
            initialDexState.hasHardwareKeyboardOrMouse ||
            initialDexState.isWideViewport
        val initialEffectiveDesktop = TabManager.resolveEffectiveDesktopMode(
            preference = repository.desktopModePreference,
            isDesktopEnv = initialIsDesktopEnv,
            scopedChoice = repository.desktopSiteChoiceFor(initialIsDesktopEnv),
            recordIsDesktop = null
        )
        adblockManager.deferNativeSync = false
        adblockManager.syncNativeFingerprintPrefs(initialEffectiveDesktop)
        TabManager.syncNativeIdentityPrefs(
            desktopMode = initialEffectiveDesktop,
            stealthModeEnabled = status.stealthModeEnabled,
            identityPreset = status.identityPreset,
            fingerprintingMode = status.fingerprintingMode,
            customUserAgent = activeProfile.customUserAgent
        )

        mainHandler.post {
            mcpServer.startIfEnabled()
            DextopMcpService.syncServiceState(this, mcpServer.state.value)

            tuneGeckoHttpCache()
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (!CrashLogger.isMainProcess(this)) return
        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            FaviconLoader.clearMemoryCache()
            WebDebugLogger.trimOnMemoryPressure(level)
        }
        if (RustCore.available) {
            RustCore.callOrNull(
                "core.trimMemory",
                org.json.JSONObject().put(
                    "force",
                    level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW
                )
            )
        }
    }

    @androidx.annotation.OptIn(markerClass = [org.mozilla.geckoview.ExperimentalGeckoViewApi::class])
    @OptIn(org.mozilla.geckoview.ExperimentalGeckoViewApi::class)
    private fun tuneGeckoHttpCache() {
        runCatching {
            val branch = org.mozilla.geckoview.GeckoPreferenceController.PREF_BRANCH_USER
            val prefsToSet = mutableListOf<org.mozilla.geckoview.GeckoPreferenceController.SetGeckoPreference<*>>()
            val totalMemMb = runCatching {
                val am = getSystemService(ACTIVITY_SERVICE) as? android.app.ActivityManager
                val info = android.app.ActivityManager.MemoryInfo()
                if (am != null) {
                    am.getMemoryInfo(info)
                    (info.totalMem / (1024L * 1024L)).coerceAtLeast(1024L)
                } else {
                    8192L
                }
            }.getOrDefault(8192L)
            if (RustCore.available) {
                val arr = RustCore.callOrNull(
                    "perf.geckoPrefs",
                    org.json.JSONObject().put("totalMemMb", totalMemMb)
                )?.optJSONArray("prefs")
                if (arr != null && arr.length() > 0) {
                    for (i in 0 until arr.length()) {
                        val obj = arr.optJSONObject(i) ?: continue
                        val name = obj.optString("name").takeIf { it.isNotBlank() } ?: continue
                        when (obj.optString("kind")) {
                            "bool" -> prefsToSet.add(
                                org.mozilla.geckoview.GeckoPreferenceController.SetGeckoPreference.setBoolPref(
                                    name, obj.optBoolean("bool_val"), branch
                                )
                            )
                            "int" -> prefsToSet.add(
                                org.mozilla.geckoview.GeckoPreferenceController.SetGeckoPreference.setIntPref(
                                    name, obj.optInt("int_val"), branch
                                )
                            )
                        }
                    }
                }
            }
            if (prefsToSet.isEmpty()) {
                prefsToSet.addAll(
                    listOf(
                        org.mozilla.geckoview.GeckoPreferenceController.SetGeckoPreference.setIntPref(
                            "browser.cache.disk.capacity", 262144, branch
                        ),
                        org.mozilla.geckoview.GeckoPreferenceController.SetGeckoPreference.setIntPref(
                            "browser.cache.memory.capacity", 49152, branch
                        ),
                        org.mozilla.geckoview.GeckoPreferenceController.SetGeckoPreference.setIntPref(
                            "browser.sessionhistory.max_total_viewers", 2, branch
                        ),
                        org.mozilla.geckoview.GeckoPreferenceController.SetGeckoPreference.setIntPref(
                            "media.cache_size", 98304, branch
                        ),
                        org.mozilla.geckoview.GeckoPreferenceController.SetGeckoPreference.setIntPref(
                            "image.cache.size", 8388608, branch
                        ),
                        org.mozilla.geckoview.GeckoPreferenceController.SetGeckoPreference.setBoolPref(
                            "layout.css.content-visibility.enabled", true, branch
                        ),
                        org.mozilla.geckoview.GeckoPreferenceController.SetGeckoPreference.setBoolPref(
                            "network.http.http2.enabled", true, branch
                        ),
                        org.mozilla.geckoview.GeckoPreferenceController.SetGeckoPreference.setBoolPref(
                            "network.http.spdy.enabled", true, branch
                        ),
                        org.mozilla.geckoview.GeckoPreferenceController.SetGeckoPreference.setIntPref(
                            "browser.cache.check_doc_frequency", 0, branch
                        ),
                        org.mozilla.geckoview.GeckoPreferenceController.SetGeckoPreference.setBoolPref(
                            "network.dns.disablePrefetch", false, branch
                        ),
                        org.mozilla.geckoview.GeckoPreferenceController.SetGeckoPreference.setBoolPref(
                            "network.prefetch-next", false, branch
                        ),
                        org.mozilla.geckoview.GeckoPreferenceController.SetGeckoPreference.setBoolPref(
                            "browser.cache.use_new_backend", true, branch
                        ),
                        org.mozilla.geckoview.GeckoPreferenceController.SetGeckoPreference.setBoolPref(
                            "toolkit.telemetry.enabled", false, branch
                        ),
                        org.mozilla.geckoview.GeckoPreferenceController.SetGeckoPreference.setBoolPref(
                            "datareporting.healthreport.uploadEnabled", false, branch
                        ),
                        org.mozilla.geckoview.GeckoPreferenceController.SetGeckoPreference.setBoolPref(
                            "experiments.enabled", false, branch
                        )
                    )
                )
            }
            org.mozilla.geckoview.GeckoPreferenceController.setGeckoPrefs(prefsToSet)
        }
    }
}
