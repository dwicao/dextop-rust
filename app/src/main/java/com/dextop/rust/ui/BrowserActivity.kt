package com.dextop.rust.ui

import android.app.PendingIntent
import android.app.PictureInPictureParams
import android.app.RemoteAction
import android.graphics.drawable.Icon
import com.dextop.rust.media.MediaPlaybackService
import android.app.role.RoleManager
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.ComponentCallbacks2
import android.content.ContentValues
import android.os.PersistableBundle
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.SystemClock
import android.provider.MediaStore
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.util.Rational
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowInsetsController
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.ArrayAdapter
import android.widget.CheckBox
import android.widget.EditText
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.PopupWindow
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.dextop.rust.BuildConfig
import com.dextop.rust.DextopApp
import com.dextop.rust.R
import com.dextop.rust.adblock.AdblockManager
import com.dextop.rust.adblock.AdblockRuleMatcher
import com.dextop.rust.adblock.AdblockStatus
import com.dextop.rust.adblock.BuiltinFilterList
import com.dextop.rust.adblock.FilterListSummaryState
import com.dextop.rust.adblock.ColorSchemeOverride
import com.dextop.rust.adblock.FingerprintProfileEngine
import com.dextop.rust.adblock.FingerprintingMode
import com.dextop.rust.adblock.GlobalDarkModePolicy
import com.dextop.rust.adblock.IdentityProfilePreset
import com.dextop.rust.adblock.ObliviousDnsPreset
import com.dextop.rust.adblock.ScreenProfilePreset
import com.dextop.rust.adblock.SecureDnsMode
import com.dextop.rust.adblock.SecureDnsProvider
import com.dextop.rust.adblock.WebRtcPolicy
import com.dextop.rust.agent.AgentAutoRunMode
import com.dextop.rust.crash.CrashActivity
import com.dextop.rust.crash.CrashLogger
import com.dextop.rust.crash.WebDebugLogger
import com.dextop.rust.data.DownloadHelper
import com.dextop.rust.data.DownloadRecord
import com.dextop.rust.data.DownloadStatus
import com.dextop.rust.data.SearchEngine
import com.dextop.rust.data.SiteDarkOverride
import com.dextop.rust.data.SwipeGestureAction
import com.dextop.rust.data.ThemeStylePreset
import com.dextop.rust.data.ToolbarSlots
import com.google.android.material.chip.Chip
import com.dextop.rust.data.UrlResolver
import java.io.File
import com.dextop.rust.databinding.ActivityBrowserBinding
import com.dextop.rust.databinding.DialogAdshieldBinding
import com.dextop.rust.databinding.DialogExtensionsBinding
import com.dextop.rust.databinding.DialogFilterListsBinding
import com.dextop.rust.databinding.DialogFingerprintSuiteBinding
import com.dextop.rust.databinding.DialogListPanelBinding
import com.dextop.rust.databinding.DialogMcpBinding
import com.dextop.rust.databinding.DialogNewTabPageBinding
import com.dextop.rust.databinding.DialogPrivacyStatsBinding
import com.dextop.rust.databinding.DialogQrShareBinding
import com.dextop.rust.databinding.DialogReaderModeBinding
import com.dextop.rust.databinding.DialogSecureDnsBinding
import com.dextop.rust.databinding.DialogSettingsBinding
import com.dextop.rust.databinding.DialogSiteInfoBinding
import com.dextop.rust.databinding.DialogTabSearchBinding
import com.dextop.rust.databinding.PopupBrowserMenuBinding
import com.dextop.rust.RustCore
import com.dextop.rust.data.TabGroup
import org.json.JSONObject
import com.dextop.rust.databinding.DialogWebDebugBinding
import com.dextop.rust.databinding.IncludeShieldImpactStatsBinding
import com.dextop.rust.databinding.PopupOmniboxSuggestionsBinding
import com.dextop.rust.tabs.BulkCloseDirection
import com.dextop.rust.tabs.MouseBackForwardAction
import com.dextop.rust.extensions.ExtensionManager
import com.dextop.rust.mcp.DextopMcpBridge
import com.dextop.rust.mcp.DextopMcpServer
import com.dextop.rust.mcp.DextopMcpService
import com.dextop.rust.dex.BrowserShortcut
import com.dextop.rust.dex.DesktopModePreference
import com.dextop.rust.dex.DexEnvironment
import com.dextop.rust.dex.DexState
import com.dextop.rust.dex.ShortcutDispatcher
import com.dextop.rust.tabs.BrowserTab
import com.dextop.rust.tabs.FaviconLoader
import com.dextop.rust.tabs.TabManager
import com.dextop.rust.tabs.TabSessionCallbacks
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.mozilla.geckoview.AllowOrDeny
import org.mozilla.geckoview.GeckoResult
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.GeckoView
import org.mozilla.geckoview.StorageController
import org.mozilla.geckoview.WebExtension
import org.mozilla.geckoview.WebResponse
import kotlin.math.abs
import kotlin.math.roundToInt

class BrowserActivity : AppCompatActivity(), TabSessionCallbacks, ExtensionManager.UiHost, DextopMcpBridge.Host {

    private lateinit var binding: ActivityBrowserBinding
    private lateinit var app: DextopApp
    private lateinit var tabManager: TabManager
    private lateinit var promptHelper: GeckoPromptHelper
    private lateinit var profileUiController: ProfileUiController
    private lateinit var shieldUiController: ShieldUiController
    private lateinit var libraryUiController: LibraryUiController
    private lateinit var updateUiController: UpdateUiController
    private lateinit var dexUiController: DexUiController
    private lateinit var sidebarUiController: SidebarUiController
    private lateinit var fireBurnController: FireBurnController
    private lateinit var splitViewController: SplitViewController
    private lateinit var tabStripAdapter: TabStripAdapter
    private lateinit var pinnedTabStripAdapter: TabStripAdapter
    private lateinit var bookmarksBarAdapter: BookmarksBarAdapter
    private var lastObservedProfileId: String = ""
    private var pendingExtensionReadyCallback: (() -> Unit)? = null

    /** True while the post-update heal load is pending; suppresses flip-reloads until it fires. */
    private var updateHealPending: Boolean = false
    private var pendingAllowlistChangedCallback: ((String) -> Unit)? = null

    /**
     * Everything renderActiveTab() touches except progress. Progress ticks are frequent; when
     * this key is unchanged we only update the progress bar and skip all other View mutations.
     */
    private data class ChromeBindKey(
        val sessionIdentity: Int,
        val tabId: String,
        val url: String,
        val canGoBack: Boolean,
        val canGoForward: Boolean,
        val hasCrashed: Boolean,
        val isBlankNewTab: Boolean,
        val isLoading: Boolean,
        val isSecure: Boolean,
        val isPrivate: Boolean,
        val isDesktopMode: Boolean,
        val isProtected: Boolean,
        val totalOnPage: Int,
        val isBookmarked: Boolean,
        val adStatus: AdblockStatus,
        val filterListState: FilterListSummaryState,
        val nightMask: Int
    )

    private var lastChromeBind: ChromeBindKey? = null
    private var lastBlankCheckUrl: String? = null
    private var lastBlankCheckResult: Boolean = false
    private var themedUiContext: Context? = null
    private var lastAppliedNightMask: Int = -1
    private var appThemeCallbacksRegistered = false
    // Listen to Application-level uiMode updates too so toggling Dark/Light in
    // phone settings updates the Samsung DeX desktop UI immediately even if the
    // external display Activity config lags behind.
    private val appThemeCallbacks = object : ComponentCallbacks2 {
        override fun onConfigurationChanged(newConfig: Configuration) {
            val nightMask = newConfig.uiMode and Configuration.UI_MODE_NIGHT_MASK
            if (nightMask == lastAppliedNightMask) return
            runOnUiThread {
                if (isDestroyed || isFinishing || !::binding.isInitialized) return@runOnUiThread
                val merged = Configuration(resources.configuration).apply {
                    uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or nightMask
                }
                applyLiveThemeColors(merged)
                if (::app.isInitialized) {
                    val systemIsDark = nightMask == Configuration.UI_MODE_NIGHT_YES
                    app.adblockManager.updateSystemIsDark(systemIsDark)
                }
                if (::tabManager.isInitialized) {
                    updateDarkModeToggleButton(tabManager.activeTab()?.url.orEmpty())
                }
            }
        }

        @Deprecated("Deprecated in Java")
        override fun onLowMemory() = Unit

        override fun onTrimMemory(level: Int) = Unit
    }



    private lateinit var dexState: DexState
    private var isFullscreen = false
    private var isInCaptionBarMode = false
    private var sidebarTabsActive = false
    private var lastCaptionTopPx = 0
    private var lastCaptionLeftReservePx = 0
    private var lastCaptionRightReservePx = 0
    private var lastCutoutLeftPx = 0
    private var lastCutoutRightPx = 0
    private var lastGeckoWheelX = Float.NaN
    private var lastGeckoWheelY = Float.NaN
    private var isInPipMode = false
    private var isImeVisible = false
    // While >0 (file picker, SAF dialogs, ...), PiP auto-enter is
    // suppressed; the last eligibility is re-pushed on restore.
    @Volatile private var pipSuppressCount = 0
    // Mirrors litube's PlaybackActivity.pipWasActive so dismissing PiP via X
    // pauses media while expanding back to fullscreen or turning the screen off keeps playing.
    private var pipWasActive = false
    private val pipActionToggle = "com.dextop.rust.pip.TOGGLE"
    private var pipReceiverRegistered = false
    private val pipActionsReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || !isInPictureInPictureMode) return
            if (intent.action == pipActionToggle && ::tabManager.isInitialized) {
                if (tabManager.isActiveTabMediaPlaying()) {
                    app.adblockManager.sendPipCommand("pause")
                    tabManager.pauseActiveMedia()
                } else {
                    app.adblockManager.sendPipCommand("play")
                    tabManager.playActiveMedia()
                    MediaPlaybackService.requestStart(
                        context = this@BrowserActivity,
                        action = MediaPlaybackService.ACTION_PLAY,
                        allowColdStart = true
                    )
                }
                updatePictureInPictureParams()
            }
        }
    }

    // Portrait phones: omnibox lives in the bottom bar and the top
    // chrome is hidden. The omnibox's original slot is captured on
    // first reparent so rotating back restores it exactly.
    private var bottomOmniboxMode = false
    private var omniboxHomeParent: ViewGroup? = null
    private var omniboxHomeIndex = -1
    private var omniboxHomeParams: ViewGroup.LayoutParams? = null

    // Status-bar top inset captured by the insets listener. Applied to
    // the top chrome normally; in bottom-nav mode that chrome is GONE,
    // so it pads the root instead — otherwise web content slides under
    // the status bar.
    private var chromeTopInsetPx = 0

    // Original bottom-bar cell params, captured on first apply so the
    // tabs/menu cells can shrink to fixed 40dp in bottom-nav mode.
    private var tabsCellHomeParams: android.widget.LinearLayout.LayoutParams? = null
    private var menuBtnHomeParams: android.widget.LinearLayout.LayoutParams? = null

    companion object {
        internal fun shouldSyncHoverBeforeWheel(
            hasLast: Boolean,
            lastX: Float,
            lastY: Float,
            x: Float,
            y: Float,
            thresholdPx: Float
        ): Boolean {
            if (!hasLast) return true
            val dx = x - lastX
            val dy = y - lastY
            return (dx * dx + dy * dy) >= (thresholdPx * thresholdPx)
        }

        internal fun chooseViewportBackdropColor(
            reportedState: String?,
            override: SiteDarkOverride,
            policy: GlobalDarkModePolicy,
            systemIsDark: Boolean,
            nativeDarkBackdrop: Int
        ): Int = when {
            reportedState == "NATIVE_DARK" -> nativeDarkBackdrop
            reportedState == "USER_OFF" || override == SiteDarkOverride.OFF -> android.graphics.Color.WHITE
            reportedState == "FORCE_DARK_ACTIVE" ||
                override == SiteDarkOverride.ON ||
                policy == GlobalDarkModePolicy.ALWAYS_ON ||
                (policy == GlobalDarkModePolicy.AUTO && systemIsDark) -> 0xFF14171D.toInt()
            else -> android.graphics.Color.WHITE
        }
        const val EXTRA_SKIP_SESSION_RESTORE = "dextop.extra.SKIP_SESSION_RESTORE"

        /** Touch hold time after which a horizontal move arms tab drag (mouse/stylus: instant). */
        const val FAST_DRAG_HOLD_MS = 200L

        /**
         * Max height for the bottom-omnibox suggestions popup: at most 45%
         * of the screen and at most the space above the anchor (minus the
         * top inset and the reserved gap), with a small floor so the
         * popup never collapses to nothing. Pure geometry, unit-tested.
         */
        internal fun bottomPopupMaxHeight(
            anchorTopPx: Int,
            screenHeightPx: Int,
            topInsetPx: Int,
            gapPx: Int,
            minHeightPx: Int,
        ): Int {
            val spaceAbove = (anchorTopPx - topInsetPx - gapPx).coerceAtLeast(minHeightPx)
            return minOf((screenHeightPx * 0.45f).toInt(), spaceAbove)
        }

        /**
         * Y of the bottom-omnibox suggestions popup: its bottom edge sits
         * [gapPx] above the anchor's top edge, clamped so the popup never
         * slides under the status-bar inset. Pure geometry, unit-tested.
         */
        internal fun bottomPopupY(
            anchorTopPx: Int,
            contentHeightPx: Int,
            gapPx: Int,
            topInsetPx: Int,
        ): Int = (anchorTopPx - contentHeightPx - gapPx).coerceAtLeast(topInsetPx)
    }

    private var currentZoomFactor = 1.0f
    private var activeExtensionPopupDialog: androidx.appcompat.app.AlertDialog? = null
    private var lastScrolledActiveTabId: String? = null
    private var scrollUpdatePending = false
    private var lastObservedActiveTabId: String? = null
    private var isSyncingOmniboxText = false
    private var omniboxSuggestionsPopup: PopupWindow? = null
    private var omniboxSuggestionsAdapter: OmniboxSuggestionAdapter? = null
    private var omniboxDebounceJob: Job? = null
    private var findDebounceJob: Job? = null
    private var findGeneration = 0L
    private var isPrimaryTaskWindow = true
    private var attachedFaviconListener: ((String, String) -> Unit)? = null
    private var attachedOpenTabListener: ((String, Boolean) -> Unit)? = null

    private val requestBrowserRoleLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            val message = if (isDefaultBrowser()) {
                "Dextop is now your default browser"
            } else {
                "Dextop was not set as default browser"
            }
            Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
        }

    private var wasBackgroundedForPrivateLock = false
    private var privateUnlocked = false
    private var privateUnlockInFlight = false
    private var activeOverflowPopup: PopupWindow? = null

    private val privateUnlockLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            privateUnlockInFlight = false
            restorePipAutoEnter()
            if (result.resultCode == RESULT_OK) {
                privateUnlocked = true
                wasBackgroundedForPrivateLock = false
                if (::binding.isInitialized) binding.geckoView.visibility = View.VISIBLE
                Toast.makeText(this, "Private tabs unlocked", Toast.LENGTH_SHORT).show()
            } else {
                wasBackgroundedForPrivateLock = false
                privateUnlocked = false
                // Switch to a non-private tab (or open one) if unlock was cancelled.
                if (::tabManager.isInitialized) {
                    val nonPriv = tabManager.tabs.value.firstOrNull { !it.isPrivate }
                    if (nonPriv != null) {
                        tabManager.selectTab(nonPriv.id)
                    } else {
                        tabManager.openNewTab(
                            initialUrl = app.repository.homeUrl,
                            isPrivate = false,
                            desktopMode = defaultDesktopMode(),
                            select = true
                        )
                    }
                }
            }
        }

    private val pickBookmarksHtmlLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            restorePipAutoEnter()
            if (uri == null) return@registerForActivityResult
            lifecycleScope.launch {
                val added = withContext(Dispatchers.IO) {
                    runCatching {
                        val maxBytes = 8 * 1024 * 1024
                        contentResolver.openInputStream(uri)?.use { stream ->
                            val out = java.io.ByteArrayOutputStream()
                            val buf = ByteArray(8192)
                            var total = 0
                            while (total < maxBytes) {
                                val read = stream.read(buf, 0, minOf(buf.size, maxBytes - total))
                                if (read <= 0) break
                                out.write(buf, 0, read)
                                total += read
                            }
                            if (stream.read() != -1) return@use null // Exceeded 8 MiB safety cap
                            String(out.toByteArray(), Charsets.UTF_8)
                        }?.let { html ->
                            app.repository.importBookmarksFromNetscapeHtml(html)
                        } ?: -1
                    }.getOrDefault(0)
                }
                if (isFinishing || isDestroyed) return@launch
                Toast.makeText(
                    this@BrowserActivity,
                    when {
                        added < 0 -> "Bookmarks file exceeds 8 MiB safety limit"
                        added > 0 -> "Imported $added bookmark(s)"
                        else -> "No new bookmarks found in HTML file"
                    },
                    Toast.LENGTH_LONG
                ).show()
            }
        }

    fun launchImportBookmarksPicker() {
        suppressPipAutoEnter()
        runCatching {
            pickBookmarksHtmlLauncher.launch(arrayOf("text/html", "application/xhtml+xml", "text/plain"))
        }.onFailure {
            restorePipAutoEnter()
            Toast.makeText(this, "Unable to open file picker", Toast.LENGTH_SHORT).show()
        }
    }

    private fun updateSecureWindowFlag(isPrivateActive: Boolean) {
        if (isPrivateActive) {
            window.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
        } else {
            window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
        }
    }

    private fun ensurePrivateTabUnlockedIfNeeded() {
        if (!::tabManager.isInitialized || privateUnlockInFlight || isFinishing || isDestroyed) return
        val active = tabManager.activeTab() ?: return
        updateSecureWindowFlag(active.isPrivate)
        if (!active.isPrivate) return
        if (!app.adblockManager.status.value.privateLockEnabled) return
        if (!wasBackgroundedForPrivateLock || privateUnlocked) return
        val km = getSystemService(Context.KEYGUARD_SERVICE) as? android.app.KeyguardManager ?: return
        if (!km.isDeviceSecure) return
        @Suppress("DEPRECATION")
        val intent = km.createConfirmDeviceCredentialIntent(
            "Unlock Private Tabs",
            "Verify your screen lock to view private tabs"
        ) ?: return
        binding.geckoView.visibility = View.INVISIBLE
        privateUnlockInFlight = true
        suppressPipAutoEnter()
        runCatching { privateUnlockLauncher.launch(intent) }
            .onFailure {
                privateUnlockInFlight = false
                binding.geckoView.visibility = View.VISIBLE
                restorePipAutoEnter()
            }
    }

    private val pickXpiLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            restorePipAutoEnter()
            if (uri == null) return@registerForActivityResult
            Toast.makeText(this, "Installing Firefox extension…", Toast.LENGTH_SHORT).show()
            lifecycleScope.launch {
                runCatching {
                    app.extensionManager.installFromContentUri(uri) { result ->
                        handleExtensionInstallResult(result)
                    }
                }.onFailure { err ->
                    Toast.makeText(
                        this@BrowserActivity,
                        "Unable to open .xpi file: ${err.message}",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }

    private val pickVaultLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            restorePipAutoEnter()
            if (uri == null) return@registerForActivityResult
            val active = tabManager.activeTab()
            val host = AdblockRuleMatcher.normalizeHost(active?.url.orEmpty()).orEmpty()
            VaultDialog.showUnlockForUri(
                activity = this,
                scope = lifecycleScope,
                uri = uri,
                initialQuery = host,
                isPrivate = active?.isPrivate == true
            )
        }

    private val pickQrImageLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            restorePipAutoEnter()
            if (uri == null) return@registerForActivityResult
            QrDecodeHelper.decodeFromUri(this, lifecycleScope, uri) { target ->
                tabManager.loadInActiveTab(target)
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        binding = ActivityBrowserBinding.inflate(layoutInflater)
        setContentView(binding.root)
        configureCaptionBarAppearance()
        setupWindowInsets()
        runCatching {
            ContextCompat.registerReceiver(
                this,
                pipActionsReceiver,
                android.content.IntentFilter(pipActionToggle),
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
            pipReceiverRegistered = true
        }

        app = application as DextopApp
        if (!appThemeCallbacksRegistered) {
            app.registerComponentCallbacks(appThemeCallbacks)
            appThemeCallbacksRegistered = true
        }
        lastAppliedNightMask = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        themedUiContext = android.view.ContextThemeWrapper(
            createConfigurationContext(resources.configuration),
            R.style.Theme_Dextop
        )
        applyViewportBackdropColor(resolveViewportBackdropColor(resources.configuration))
        isPrimaryTaskWindow = !intent.getBooleanExtra(EXTRA_SKIP_SESSION_RESTORE, false)
        app.extensionManager.setUiHost(this)
        app.mcpBridge.attachHost(this)
        attachedFaviconListener = { pageUrl, iconUrl ->
            runOnUiThread {
                if (!isDestroyed) tabManager.onFaviconDiscovered(pageUrl, iconUrl)
            }
        }
        attachedOpenTabListener = { url, select ->
            runOnUiThread {
                if (!isDestroyed) {
                    val active = tabManager.activeTab()
                    tabManager.openNewTab(
                        initialUrl = url,
                        isPrivate = active?.isPrivate ?: false,
                        desktopMode = active?.isDesktopMode ?: defaultDesktopMode(),
                        select = select,
                        openAdjacent = true
                    )
                }
            }
        }
        app.adblockManager.setFaviconListener(attachedFaviconListener)
        app.adblockManager.setOpenTabListener(attachedOpenTabListener)
        promptHelper = GeckoPromptHelper(this, app.repository)
        // Always inspect THIS Activity's configuration (NOT Application's, which
        // on Samsung DeX can still report the phone display instead of the monitor!).
        dexState = DexEnvironment.inspect(
            context = this,
            config = resources.configuration,
            preference = app.repository.desktopModePreference,
            inDesktopWindow = isInCaptionBarMode
        )

        tabManager = TabManager(
            context = this,
            runtime = app.geckoRuntime,
            adblockManager = app.adblockManager,
            repository = app.repository,
            callbacks = this
        ).apply {
            persistSessionEnabled = isPrimaryTaskWindow
            activeContextId = app.profileManager.activeProfile.value.geckoContextId
        }
        val allowlistHook: (String) -> Unit = { host ->
            runOnUiThread {
                if (!isDestroyed && ::tabManager.isInitialized) {
                    tabManager.refreshTrackingProtectionForHost(host)
                }
            }
        }
        pendingAllowlistChangedCallback = allowlistHook
        app.adblockManager.addAllowlistChangedListener(allowlistHook)
        profileUiController = ProfileUiController(
            activity = this,
            app = app,
            tabManager = tabManager,
            lifecycleScope = lifecycleScope,
            defaultDesktopModeProvider = { defaultDesktopMode() }
        )
        shieldUiController = ShieldUiController(
            activity = this,
            app = app,
            tabManager = tabManager,
            lifecycleScope = lifecycleScope,
            defaultDesktopModeProvider = { defaultDesktopMode() }
        )
        libraryUiController = LibraryUiController(
            activity = this,
            app = app,
            tabManager = tabManager,
            lifecycleScope = lifecycleScope,
            copyToClipboard = { label, text -> copyToClipboard(label, text) }
        )
        dexUiController = DexUiController(
            activity = this,
            app = app,
            tabManager = tabManager,
            effectiveDesktopModeProvider = { defaultDesktopMode() },
            isDesktopEnvProvider = { isCurrentDesktopEnv() },
            refreshDexEnvironment = { refreshDexEnvironment() }
        )
        updateUiController = UpdateUiController(
            activity = this,
            app = app,
            tabManager = tabManager,
            lifecycleScope = lifecycleScope,
            effectiveDesktopModeProvider = { defaultDesktopMode() },
            isAlive = { !isFinishing && !isDestroyed },
            promptInstallApk = { apkFile -> libraryUiController.promptInstallApk(apkFile) },
            showDownloadsDialog = { libraryUiController.showDownloadsDialog() }
        )
        sidebarUiController = SidebarUiController(
            activity = this,
            binding = binding,
            app = app,
            tabManager = tabManager,
            onOpenNewTab = { openNewTabFromUi() },
            onOpenNewPrivateTab = {
                tabManager.openNewTab(
                    initialUrl = app.repository.homeUrl,
                    isPrivate = true,
                    desktopMode = defaultDesktopMode()
                )
                Toast.makeText(this, "New private tab", Toast.LENGTH_SHORT).show()
                focusOmnibox()
            },
            onCloseTab = { tabId -> closeTabWithUndo(tabId) },
            onShowTabContextMenu = { tabId, anchor -> showTabContextMenu(tabId, anchor) },
            onShowSearchTabs = { showSearchTabsDialog() },
            onShowDexModeDialog = { dexUiController.showDexModeDialog() },
            onShowProfilesDialog = { profileUiController.showProfilesManagerDialog() },
            onLayoutChanged = { applyDexChromeLayout() }
        )
        sidebarUiController.setup()
        fireBurnController = FireBurnController(
            activity = this,
            app = app,
            tabManager = tabManager,
            overlayParent = binding.contentSplitContainer,
            onAfterBurn = { applyDexChromeLayout() }
        )
        splitViewController = SplitViewController(
            activity = this,
            app = app,
            tabManager = tabManager,
            viewportHost = binding.geckoViewportContainer,
            primaryGeckoView = binding.geckoView
        )
        app.adblockManager.siteBoostProvider = { host ->
            if (tabManager.activeTab()?.isPrivate == true) null else app.repository.getSiteBoost(host)
        }
        lastObservedProfileId = app.profileManager.activeProfile.value.id

        setupRecyclerViews()
        setupToolbarControls()
        setupFindBar()
        setupBackNavigation()
        observeState()

        handleTorrentIntent(intent)
        val intentUrl = extractUrlFromIntent(intent)
        val skipRestore = !isPrimaryTaskWindow
        val isDesktopEnvNow = isCurrentDesktopEnv()
        val needsUpdateHeal = !skipRestore && app.repository.consumeVersionChange(BuildConfig.VERSION_CODE)
        val restored = if (!skipRestore) {
            tabManager.restoreSavedTabs(
                isDesktopEnv = isDesktopEnvNow,
                skipActiveStateRestore = needsUpdateHeal
            )
        } else {
            false
        }
        val newTabDesktopMode = TabManager.resolveEffectiveDesktopMode(
            preference = app.repository.desktopModePreference,
            isDesktopEnv = isDesktopEnvNow,
            scopedChoice = app.repository.desktopSiteChoiceFor(isDesktopEnvNow),
            recordIsDesktop = null
        )
        if (!restored) {
            tabManager.openNewTab(
                initialUrl = intentUrl ?: app.repository.homeUrl,
                isPrivate = false,
                desktopMode = newTabDesktopMode,
                select = true
            )
        } else if (intentUrl != null) {
            tabManager.openNewTab(
                initialUrl = intentUrl,
                isPrivate = false,
                desktopMode = newTabDesktopMode,
                select = true
            )
        }
        if (needsUpdateHeal && restored) {
            updateHealPending = true
            // First start after an APK update: skip restoring stale serialized zoom/resolution
            // matrices, reset fontSizeFactor to 1.0, re-assert desktop settings, and load the
            // active tab URL cleanly once after layout + global prefs + extension are ready.
            val healTab = tabManager.activeTab()
            val healTabId = healTab?.id
            val healTargetUrl = healTab?.url
                ?.takeIf { it.isNotBlank() && !it.equals("about:blank", ignoreCase = true) }
            val activeDesktop = healTab?.isDesktopMode ?: newTabDesktopMode
            WebDebugLogger.log(
                "DESKTOP_MODE",
                "update-heal pref=${app.repository.desktopModePreference} isDesktopEnv=$isDesktopEnvNow activeDesktop=$activeDesktop " +
                    "widthDp=${resources.configuration.screenWidthDp}",
                force = true
            )
            currentZoomFactor = 1.0f
            app.geckoRuntime.settings.fontSizeFactor = 1.0f
            syncZoomBadgeFromRuntime()
            tabManager.reassertRestoredDesktopSettings()
            var healed = false
            val healLoad = {
                if (!healed && !isFinishing && !isDestroyed) {
                    healed = true
                    binding.geckoView.post {
                        if (!isFinishing && !isDestroyed) {
                            // Re-read the mode at load time: a DeX config change during the
                            // heal wait may have re-derived it via syncDesktopModeForAutoDex.
                            val currentDesktop = tabManager.activeTab()?.isDesktopMode ?: activeDesktop
                            tabManager.syncGlobalDesktopPrefs(currentDesktop) {
                                updateHealPending = false
                                val tab = tabManager.activeTab()
                                if (tab != null && (healTabId == null || tab.id == healTabId)) {
                                    val url = healTargetUrl
                                        ?: tab.url.takeIf {
                                            it.isNotBlank() && !it.equals("about:blank", ignoreCase = true)
                                        }
                                    tabManager.clearUpdateHealBlankGuard()
                                    if (url != null) {
                                        tab.session.loadUri(url)
                                    }
                                } else {
                                    tabManager.clearUpdateHealBlankGuard()
                                }
                            }
                        }
                    }
                }
            }
            if (app.adblockManager.isExtensionReady) {
                healLoad()
            } else {
                val readyCallback: () -> Unit = { runOnUiThread { healLoad() } }
                pendingExtensionReadyCallback = readyCallback
                app.adblockManager.addExtensionReadyCallback(readyCallback)
                binding.geckoView.postDelayed({ healLoad() }, 1500L)
            }
        }
        applyDexChromeLayout()
        updateUiController.maybeRunStartupUpdateCheck()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (handleTorrentIntent(intent)) return
        val url = extractUrlFromIntent(intent) ?: return
        tabManager.openNewTab(
            initialUrl = url,
            isPrivate = false,
            desktopMode = defaultDesktopMode(),
            select = true
        )
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        applyLiveThemeColors(newConfig)
        val systemIsDark = (newConfig.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        app.adblockManager.updateSystemIsDark(systemIsDark)
        refreshDexEnvironment(newConfig)
        ViewCompat.requestApplyInsets(binding.rootContainer)
        updatePictureInPictureParams()
        updateDarkModeToggleButton(tabManager.activeTab()?.url.orEmpty())
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        // Adopted from litube: API 31+ uses PictureInPictureParams.setAutoEnterEnabled
        // directly; calling enterPictureInPictureMode or updating params here races
        // the OS gesture animation and causes black/frozen frames on One UI / Pixel.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) return
        if (!isInPipMode && isPipEligible()) {
            WebDebugLogger.log(
                "MEDIA_DEBUG",
                "userLeaveHint -> legacy pip fullscreen=$isFullscreen",
                force = true,
            )
            enterPictureInPictureModeIfSupported(silent = true)
        }
    }

    @Suppress("DEPRECATION")
    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode)
        handlePipChanged(isInPictureInPictureMode)
    }

    override fun onPictureInPictureModeChanged(
        isInPictureInPictureMode: Boolean,
        newConfig: Configuration
    ) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        handlePipChanged(isInPictureInPictureMode)
    }

    private fun handlePipChanged(inPip: Boolean) {
        WebDebugLogger.log("MEDIA_DEBUG", "pip changed=$inPip", force = true)
        isInPipMode = inPip
        if (inPip) {
            pipWasActive = true
        }
        if (inPip && binding.findBarContainer.visibility == View.VISIBLE) {
            closeFindBar()
        }
        // Isolate pure <video> edge-to-edge while PiP is active (and restore full
        // page UI immediately on exit). Re-assert once after GeckoView resizes.
        app.adblockManager.setPipActive(inPip)
        if (inPip) {
            if (::tabManager.isInitialized) {
                tabManager.ensurePlayingTabSessionActive()
            }
            binding.root.postDelayed({
                if (isInPipMode && !isDestroyed) {
                    app.adblockManager.setPipActive(true)
                    if (::tabManager.isInitialized) {
                        tabManager.ensurePlayingTabSessionActive()
                    }
                }
            }, 120L)
        }
        applyDexChromeLayout()
        ViewCompat.requestApplyInsets(binding.rootContainer)
        if (!inPip) {
            updatePictureInPictureParams()
        }
    }

    private var lastTrimMemoryAtMs: Long = 0L
    private var lastPinnedWidthKey: String = ""
    private var lastPinnedWidthPx: Int = 0
    private var lastTabWidthKey: String = ""
    private var lastTabWidthDp: Int = 172

    @Suppress("DEPRECATION")
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (!::tabManager.isInitialized) return
        val am = getSystemService(Context.ACTIVITY_SERVICE) as? android.app.ActivityManager
        val memInfo = android.app.ActivityManager.MemoryInfo()
        val (totalMb, availMb, lowMem) = if (am != null) {
            am.getMemoryInfo(memInfo)
            Triple(
                (memInfo.totalMem / (1024L * 1024L)).coerceAtLeast(1024L),
                (memInfo.availMem / (1024L * 1024L)).coerceAtLeast(0L),
                memInfo.lowMemory
            )
        } else {
            Triple(8192L, 4096L, false)
        }
        val now = System.currentTimeMillis()
        val elapsed = if (lastTrimMemoryAtMs > 0L) now - lastTrimMemoryAtMs else Long.MAX_VALUE
        val decision = if (com.dextop.rust.RustCore.available) {
            com.dextop.rust.RustCore.callOrNull(
                "tabs.decideTrimAction",
                org.json.JSONObject()
                    .put("level", level)
                    .put("totalMemMb", totalMb)
                    .put("availMemMb", availMb)
                    .put("lowMemory", lowMem)
                    .put("msSinceLastTrim", elapsed)
            )
        } else {
            null
        }
        if (decision != null) {
            if (decision.optBoolean("clearFaviconCache")) {
                FaviconLoader.clearMemoryCache()
                WebDebugLogger.trimOnMemoryPressure(level)
            }
            if (decision.optBoolean("shouldHibernate")) {
                val keep = decision.optInt("keepMostRecent", TabManager.TRIM_KEEP_LIVE_SESSIONS)
                val grace = decision.optLong("graceMs", 0L)
                val slept = tabManager.hibernateBackgroundTabs(
                    includeMediaTabs = false,
                    keepMostRecent = keep,
                    graceMs = grace
                )
                lastTrimMemoryAtMs = now
                WebDebugLogger.log(
                    "MEM_TRIM",
                    "level=$level avail=${availMb}/${totalMb}MB low=$lowMem keep=$keep graceMs=$grace slept=$slept"
                )
            }
            if (com.dextop.rust.RustCore.available) {
                val forcePurge = lowMem || level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW
                com.dextop.rust.RustCore.callOrNull(
                    "core.trimMemory",
                    org.json.JSONObject().put("force", forcePurge)
                )
            }
            return
        }
        // Fallback if Rust core is unavailable: never kill on UI_HIDDEN (20).
        if (lowMem || level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL ||
            level >= ComponentCallbacks2.TRIM_MEMORY_COMPLETE
        ) {
            tabManager.hibernateBackgroundTabs(includeMediaTabs = false, keepMostRecent = 3)
            FaviconLoader.clearMemoryCache()
            lastTrimMemoryAtMs = now
        }
    }

    fun themeContext(): Context = currentThemeContext()

    private fun currentThemeContext(config: Configuration = resources.configuration): Context {
        val desiredMask = if (lastAppliedNightMask != -1) {
            lastAppliedNightMask
        } else {
            config.uiMode and Configuration.UI_MODE_NIGHT_MASK
        }
        val existing = themedUiContext
        if (existing != null &&
            (existing.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == desiredMask
        ) {
            return existing
        }
        val effective = Configuration(config).apply {
            uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or desiredMask
        }
        return android.view.ContextThemeWrapper(
            createConfigurationContext(effective),
            R.style.Theme_Dextop
        ).also { themedUiContext = it }
    }

    private fun resolveViewportBackdropColor(config: Configuration = resources.configuration): Int {
        val nightMask = if (lastAppliedNightMask != -1) {
            lastAppliedNightMask
        } else {
            config.uiMode and Configuration.UI_MODE_NIGHT_MASK
        }
        val sysDark = nightMask == Configuration.UI_MODE_NIGHT_YES
        val themeCtx = currentThemeContext(config)
        val themeBg = ContextCompat.getColor(themeCtx, R.color.dextop_bg)
        if (!::app.isInitialized || !::tabManager.isInitialized) {
            return if (sysDark) 0xFF14171D.toInt() else android.graphics.Color.WHITE
        }
        val url = tabManager.activeTab()?.url.orEmpty()
        val host = AdblockRuleMatcher.normalizeHost(url)
        val override = app.repository.getSiteDarkOverride(url)
        val policy = app.adblockManager.status.value.globalDarkModePolicy
        val reported = host?.let { app.adblockManager.siteDarkStates.value[it]?.state }
        return chooseViewportBackdropColor(
            reportedState = reported,
            override = override,
            policy = policy,
            systemIsDark = sysDark,
            nativeDarkBackdrop = themeBg
        )
    }

    private fun applyViewportBackdropColor(color: Int) {
        // Apply the backdrop on the parent container instead of GeckoView itself so we
        // never replace GeckoView's internal state_focused StateListDrawable (which
        // suppresses Android's grey default focus highlight overlay in DeX / keyboard mode).
        binding.geckoViewportContainer.setBackgroundColor(color)
        binding.geckoView.defaultFocusHighlightEnabled = false
    }

    @Suppress("DEPRECATION")
    private fun applyLiveThemeColors(config: Configuration, force: Boolean = false) {
        if (!::binding.isInitialized) return
        val nightMask = config.uiMode and Configuration.UI_MODE_NIGHT_MASK
        if (!force && nightMask == lastAppliedNightMask) return
        lastAppliedNightMask = nightMask
        val mergedConfig = Configuration(resources.configuration).apply {
            uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or nightMask
        }
        val themeCtx = android.view.ContextThemeWrapper(
            createConfigurationContext(mergedConfig),
            R.style.Theme_Dextop
        )
        themedUiContext = themeCtx

        configureCaptionBarAppearance(mergedConfig)

        val bgColor = ContextCompat.getColor(themeCtx, R.color.dextop_bg)
        val surfaceColor = ContextCompat.getColor(themeCtx, R.color.dextop_surface)
        val privateSurfaceColor = ContextCompat.getColor(themeCtx, R.color.dextop_private_surface)
        val tabStripBgColor = ContextCompat.getColor(themeCtx, R.color.dextop_tab_strip_bg)
        val dividerColor = ContextCompat.getColor(themeCtx, R.color.dextop_divider)
        val textPrimary = ContextCompat.getColor(themeCtx, R.color.dextop_text_primary)
        val textSecondary = ContextCompat.getColor(themeCtx, R.color.dextop_text_secondary)
        val accent = ContextCompat.getColor(themeCtx, R.color.dextop_accent)
        val accentText = ContextCompat.getColor(themeCtx, R.color.dextop_accent_text)
        val textPrimaryList = ColorStateList.valueOf(textPrimary)

        val isPrivate = ::tabManager.isInitialized && (tabManager.activeTab()?.isPrivate == true)
        val stylePreset = if (::app.isInitialized) app.repository.themeStylePreset else ThemeStylePreset.CLASSIC
        val isDarkUi = (nightMask == Configuration.UI_MODE_NIGHT_YES)
        val effectiveBg = if (isDarkUi && stylePreset == ThemeStylePreset.OLED_BLACK) Color.BLACK else bgColor
        val effectiveSurface = when {
            isPrivate -> privateSurfaceColor
            isDarkUi && stylePreset == ThemeStylePreset.OLED_BLACK -> Color.BLACK
            stylePreset == ThemeStylePreset.SOFT_GLASSY ->
                Color.argb(232, Color.red(surfaceColor), Color.green(surfaceColor), Color.blue(surfaceColor))
            else -> surfaceColor
        }
        val effectiveTabStrip = if (isDarkUi && stylePreset == ThemeStylePreset.OLED_BLACK) Color.BLACK else tabStripBgColor
        val activeSurface = effectiveSurface

        window.statusBarColor = effectiveTabStrip
        window.navigationBarColor = activeSurface

        binding.rootContainer.setBackgroundColor(effectiveBg)
        binding.chromeContainer.setBackgroundColor(effectiveSurface)
        binding.tabStripRow.setBackgroundColor(effectiveTabStrip)
        binding.navToolbar.setBackgroundColor(activeSurface)
        binding.bookmarksBarRecycler.setBackgroundColor(effectiveSurface)
        binding.chromeBottomDivider.setBackgroundColor(dividerColor)

        binding.mobileBottomBar.setBackgroundColor(activeSurface)
        binding.mobileBottomBarDivider.setBackgroundColor(dividerColor)
        listOf(
            binding.btnMobileBack,
            binding.btnMobileForward,
            binding.btnMobileHome,
            binding.btnMobileShare,
            binding.btnMobileNewTab,
            binding.btnMobileMenu
        ).forEach { it.imageTintList = textPrimaryList }
        binding.btnMobileTabs.background = ContextCompat.getDrawable(themeCtx, R.drawable.bg_dex_badge)
        binding.btnMobileTabs.setTextColor(accentText)

        // Desktop / Samsung DeX top chrome, omnibox, tab strip controls, and find bar
        binding.dexModeBadge.background = ContextCompat.getDrawable(themeCtx, R.drawable.bg_dex_badge)
        binding.dexModeBadge.setTextColor(accent)
        binding.btnProfileSwitcher.background = ContextCompat.getDrawable(themeCtx, R.drawable.bg_profile_pill)
        binding.tvActiveProfilePill.setTextColor(textPrimary)
        listOf(
            binding.btnPinnedScrollLeft,
            binding.btnPinnedScrollRight,
            binding.btnTabScrollLeft,
            binding.btnTabScrollRight,
            binding.btnTabNew,
            binding.btnSidebarToggle,
            binding.btnBack,
            binding.btnForward,
            binding.btnReload,
            binding.btnBookmarkStar,
            binding.btnExtensions,
            binding.btnDownloads,
            binding.btnMenu,
            binding.btnDesktopToggle
        ).forEach { it.imageTintList = textPrimaryList }

        binding.omniboxContainer.background = ContextCompat.getDrawable(themeCtx, R.drawable.bg_omnibox)
        binding.etOmnibox.setTextColor(textPrimary)
        binding.etOmnibox.setHintTextColor(textSecondary)
        binding.btnZoomBadge.setTextColor(textSecondary)

        binding.findBarContainer.background = ContextCompat.getDrawable(themeCtx, R.drawable.bg_find_bar)
        binding.etFindInput.setTextColor(textPrimary)
        binding.etFindInput.setHintTextColor(textSecondary)
        binding.tvFindCount.setTextColor(textSecondary)
        listOf(binding.btnFindPrev, binding.btnFindNext, binding.btnFindClose)
            .forEach { it.imageTintList = textPrimaryList }

        val accentSoft = ContextCompat.getColor(themeCtx, R.color.dextop_accent_soft)
        binding.blankTabShieldOverlay.setBackgroundColor(bgColor)
        binding.blankTabShieldCard.background = ContextCompat.getDrawable(themeCtx, R.drawable.bg_card_rounded)
        binding.tvBlankShieldTitle.setTextColor(textPrimary)
        binding.tvBlankShieldStatus.setTextColor(textSecondary)
        binding.blankShieldImpactSection.let { sec ->
            sec.tvStatHeader.setTextColor(textSecondary)
            val tileBg = R.drawable.bg_omnibox
            sec.statTileBlocked.background = ContextCompat.getDrawable(themeCtx, tileBg)
            sec.statTileData.background = ContextCompat.getDrawable(themeCtx, tileBg)
            sec.statTileTime.background = ContextCompat.getDrawable(themeCtx, tileBg)
            sec.tvStatTotalBlocked.setTextColor(ContextCompat.getColor(themeCtx, R.color.dextop_shield_active))
            sec.tvStatDataSaved.setTextColor(accent)
            sec.tvStatTimeSaved.setTextColor(textPrimary)
            sec.statLabelBlocked.setTextColor(textSecondary)
            sec.statLabelData.setTextColor(textSecondary)
            sec.statLabelTime.setTextColor(textSecondary)
            sec.tvStatBreakdown.setTextColor(textPrimary)
            sec.tvStatSessionSummary.setTextColor(textSecondary)
        }
        listOf(binding.btnBlankQuickSearch, binding.btnBlankShieldSettings, binding.btnBlankFullStats).forEach { btn ->
            (btn as? com.google.android.material.button.MaterialButton)?.strokeColor =
                ColorStateList.valueOf(dividerColor)
            btn.setTextColor(if (btn === binding.btnBlankQuickSearch) textSecondary else accent)
        }
        listOf(binding.btnBlankProfiles, binding.btnBlankReadingList).forEach { btn ->
            btn.backgroundTintList = ColorStateList.valueOf(accentSoft)
            btn.setTextColor(accentText)
        }
        binding.tabCrashOverlay.setBackgroundColor(bgColor)
        binding.tvTabCrashTitle.setTextColor(textPrimary)
        binding.tvTabCrashSubtitle.setTextColor(textSecondary)

        applyViewportBackdropColor(resolveViewportBackdropColor(mergedConfig))

        if (::pinnedTabStripAdapter.isInitialized) {
            pinnedTabStripAdapter.setThemeContext(themeCtx)
        }
        if (::tabStripAdapter.isInitialized) {
            tabStripAdapter.setThemeContext(themeCtx)
        }
        if (::bookmarksBarAdapter.isInitialized) {
            bookmarksBarAdapter.setThemeContext(themeCtx)
        }
        if (::sidebarUiController.isInitialized) {
            sidebarUiController.applyLiveTheme(themeCtx, isPrivate)
        }
        omniboxSuggestionsAdapter?.setThemeContext(themeCtx)
        runCatching { omniboxSuggestionsPopup?.dismiss() }
        omniboxSuggestionsPopup = null
        if (::app.isInitialized) {
            renderSpeedDialTiles(app.repository.bookmarks.value)
        }

        // Force renderActiveTab to refresh adShield pill & security icon tints with the new palette.
        lastChromeBind = null
        if (::tabManager.isInitialized && ::app.isInitialized) {
            tabManager.activeTab()?.let { active ->
                renderActiveTab(
                    active,
                    app.adblockManager.status.value,
                    app.adblockManager.filterListState.value
                )
            }
        }
    }

    private fun configureCaptionBarAppearance(config: Configuration = resources.configuration) {
        val isNight =
            (config.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = !isNight
            isAppearanceLightNavigationBars = !isNight
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            val appearance = WindowInsetsController.APPEARANCE_TRANSPARENT_CAPTION_BAR_BACKGROUND or
                if (!isNight) WindowInsetsController.APPEARANCE_LIGHT_CAPTION_BARS else 0
            val mask = WindowInsetsController.APPEARANCE_TRANSPARENT_CAPTION_BAR_BACKGROUND or
                WindowInsetsController.APPEARANCE_LIGHT_CAPTION_BARS
            window.insetsController?.setSystemBarsAppearance(appearance, mask)
        }
    }

    private fun setupWindowInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(binding.rootContainer) { view, windowInsets ->
            if (isFullscreen || isInPipMode) {
                isInCaptionBarMode = false
                binding.rootContainer.setPadding(0, 0, 0, 0)
                binding.chromeContainer.setPadding(0, 0, 0, 0)
                updateCaptionExclusionRects()
                return@setOnApplyWindowInsetsListener windowInsets
            }

            val captionInsets = windowInsets.getInsets(WindowInsetsCompat.Type.captionBar())
            val statusInsets = windowInsets.getInsets(WindowInsetsCompat.Type.statusBars())
            val cutoutInsets = windowInsets.getInsets(WindowInsetsCompat.Type.displayCutout())
            val bottomInsets = windowInsets.getInsets(
                WindowInsetsCompat.Type.navigationBars() or WindowInsetsCompat.Type.ime()
            )
            val imeVisibleNow = windowInsets.getInsets(WindowInsetsCompat.Type.ime()).bottom > 0
            if (imeVisibleNow != isImeVisible) {
                isImeVisible = imeVisibleNow
                if (::dexState.isInitialized) {
                    view.post {
                        applyDexChromeLayout()
                        // The bar may have just moved (IME shown/hidden):
                        // re-glue a showing suggestions popup to it. The
                        // anchor layout listener covers the animated
                        // frames in between; this covers the settled jump.
                        if (omniboxSuggestionsPopup?.isShowing == true && binding.etOmnibox.hasFocus()) {
                            positionOmniboxSuggestionsPopup()
                        }
                    }
                }
            }

            binding.rootContainer.setPadding(0, 0, 0, bottomInsets.bottom)

            val canDrawIntoCaptionBar =
                captionInsets.top > 0 && Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM
            val prevCaptionBarMode = isInCaptionBarMode

            if (canDrawIntoCaptionBar) {
                // Samsung DeX / Desktop Windowing caption bar: place tab strip inside the top caption bar
                // aligned alongside Minimize / Maximize / Close window controls.
                isInCaptionBarMode = true
                binding.chromeContainer.setPadding(0, 0, 0, 0)

                val viewWidth = view.width.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels
                val captionRects = windowInsets.getBoundingRects(WindowInsetsCompat.Type.captionBar())

                var leftReserve = cutoutInsets.left
                var rightReserve = cutoutInsets.right
                val fallbackRight = dpToPx(136)
                if (com.dextop.rust.RustCore.available) {
                    val rectsJson = org.json.JSONArray()
                    for (rect in captionRects) {
                        rectsJson.put(
                            org.json.JSONObject()
                                .put("left", rect.left)
                                .put("top", rect.top)
                                .put("right", rect.right)
                                .put("bottom", rect.bottom)
                        )
                    }
                    val reserves = com.dextop.rust.RustCore.callOrNull(
                        "dex.computeCaptionReserves",
                        org.json.JSONObject()
                            .put("viewWidth", viewWidth)
                            .put("cutoutLeft", cutoutInsets.left)
                            .put("cutoutRight", cutoutInsets.right)
                            .put("rects", rectsJson)
                            .put("fallbackRightPx", fallbackRight)
                    )
                    if (reserves != null) {
                        leftReserve = reserves.optInt("left", leftReserve)
                        rightReserve = reserves.optInt("right", rightReserve)
                    }
                } else {
                    for (rect in captionRects) {
                        if (rect.isEmpty) continue
                        if (rect.width() >= (viewWidth * 0.65f).toInt()) continue
                        if (rect.left <= (viewWidth * 0.25f).toInt() && rect.right < viewWidth / 2) {
                            leftReserve = maxOf(leftReserve, rect.right)
                        } else if (rect.right >= (viewWidth * 0.75f).toInt() && rect.left > viewWidth / 2) {
                            rightReserve = maxOf(rightReserve, viewWidth - rect.left)
                        }
                    }
                    if (captionRects.isEmpty() || rightReserve == 0) {
                        rightReserve = maxOf(rightReserve, fallbackRight)
                    }
                }

                lastCaptionTopPx = captionInsets.top
                lastCaptionLeftReservePx = leftReserve
                lastCaptionRightReservePx = rightReserve
                lastCutoutLeftPx = cutoutInsets.left
                lastCutoutRightPx = cutoutInsets.right
                applyCaptionBarGeometry()
            } else {
                // Standard phone / pre-API 35 mode: sit cleanly below caption/status bars
                isInCaptionBarMode = false
                lastCaptionTopPx = 0
                lastCaptionLeftReservePx = 0
                lastCaptionRightReservePx = 0
                lastCutoutLeftPx = cutoutInsets.left
                lastCutoutRightPx = cutoutInsets.right
                chromeTopInsetPx = maxOf(captionInsets.top, statusInsets.top, cutoutInsets.top)
                applyTopInsetPadding()
                applyCaptionBarGeometry()
            }

            if (prevCaptionBarMode != isInCaptionBarMode &&
                ::dexState.isInitialized &&
                ::tabManager.isInitialized
            ) {
                view.post { refreshDexEnvironment() }
            }

            windowInsets
        }
    }

    private val captionActionButtons: List<View> by lazy {
        listOf(
            binding.dexModeBadge,
            binding.btnProfileSwitcher,
            binding.btnPinnedScrollLeft,
            binding.btnPinnedScrollRight,
            binding.btnTabScrollLeft,
            binding.btnTabScrollRight
        )
    }
    private val navCaptionActionButtons: List<View> by lazy {
        listOf(
            binding.btnSidebarToggle,
            binding.btnBack,
            binding.btnForward,
            binding.btnReload,
            binding.omniboxContainer,
            binding.btnExtensions,
            binding.btnDownloads,
            binding.btnMenu
        )
    }
    private var captionExclusionsCleared = false
    private var lastTabStripExclusionRects: List<Rect>? = null
    private var lastPinnedTabStripExclusionRects: List<Rect>? = null
    private val lastCaptionButtonRects = mutableMapOf<View, List<Rect>>()

    private fun applyCaptionBarGeometry() {
        val defaultStripHeight = dpToPx(38)
        val defaultNavHeight = dpToPx(46)
        if (isInCaptionBarMode && !isFullscreen && !isInPipMode) {
            if (sidebarTabsActive) {
                val navParams = binding.navToolbar.layoutParams
                val navHeight = maxOf(lastCaptionTopPx, dpToPx(42))
                if (navParams.height != navHeight) {
                    navParams.height = navHeight
                    binding.navToolbar.layoutParams = navParams
                }
                binding.navToolbar.setPaddingRelative(
                    lastCaptionLeftReservePx + dpToPx(6),
                    0,
                    lastCaptionRightReservePx + dpToPx(8),
                    0
                )
                binding.navToolbar.post { updateCaptionExclusionRects() }
            } else {
                val navParams = binding.navToolbar.layoutParams
                if (navParams.height != defaultNavHeight) {
                    navParams.height = defaultNavHeight
                    binding.navToolbar.layoutParams = navParams
                }
                binding.navToolbar.setPaddingRelative(dpToPx(6), 0, dpToPx(6), 0)
                val stripParams = binding.tabStripRow.layoutParams
                val stripHeight = maxOf(lastCaptionTopPx, defaultStripHeight)
                if (stripParams.height != stripHeight) {
                    stripParams.height = stripHeight
                    binding.tabStripRow.layoutParams = stripParams
                }
                binding.tabStripRow.setPaddingRelative(
                    lastCaptionLeftReservePx + dpToPx(6),
                    0,
                    lastCaptionRightReservePx + dpToPx(8),
                    0
                )
                binding.tabStripRow.post { updateCaptionExclusionRects() }
            }
        } else {
            val navParams = binding.navToolbar.layoutParams
            if (navParams.height != defaultNavHeight) {
                navParams.height = defaultNavHeight
                binding.navToolbar.layoutParams = navParams
            }
            binding.navToolbar.setPaddingRelative(dpToPx(6), 0, dpToPx(6), 0)
            val stripParams = binding.tabStripRow.layoutParams
            if (stripParams.height != defaultStripHeight) {
                stripParams.height = defaultStripHeight
                binding.tabStripRow.layoutParams = stripParams
            }
            binding.tabStripRow.setPaddingRelative(
                lastCutoutLeftPx + dpToPx(6),
                0,
                lastCutoutRightPx + dpToPx(8),
                0
            )
            updateCaptionExclusionRects()
        }
    }

    private fun updateCaptionExclusionRects(force: Boolean = false) {
        if (force) {
            // The system can drop our exclusion rects while the window is
            // backgrounded/unfocused (long AFK). Our equality caches cannot
            // tell, so a forced pass must re-apply even unchanged rects —
            // skip the caches entirely and re-push them.
            lastTabStripExclusionRects = null
            lastPinnedTabStripExclusionRects = null
            lastCaptionButtonRects.clear()
            captionExclusionsCleared = false
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        if (!isInCaptionBarMode || isFullscreen) {
            // Called from layout/scroll/insets listeners; re-clearing every time is
            // pure churn once the exclusions are already empty.
            if (captionExclusionsCleared) return
            captionExclusionsCleared = true
            ViewCompat.setSystemGestureExclusionRects(binding.tabStripRecycler, emptyList())
            ViewCompat.setSystemGestureExclusionRects(binding.pinnedTabStripRecycler, emptyList())
            captionActionButtons.forEach { btn ->
                ViewCompat.setSystemGestureExclusionRects(btn, emptyList())
            }
            navCaptionActionButtons.forEach { btn ->
                ViewCompat.setSystemGestureExclusionRects(btn, emptyList())
            }
            return
        }
        captionExclusionsCleared = false

        if (sidebarTabsActive) {
            ViewCompat.setSystemGestureExclusionRects(binding.tabStripRecycler, emptyList())
            ViewCompat.setSystemGestureExclusionRects(binding.pinnedTabStripRecycler, emptyList())
            captionActionButtons.forEach { btn ->
                ViewCompat.setSystemGestureExclusionRects(btn, emptyList())
            }
            navCaptionActionButtons.forEach { btn ->
                val rects = if (btn.visibility == View.VISIBLE && btn.width > 0 && btn.height > 0) {
                    listOf(Rect(0, 0, btn.width, btn.height))
                } else {
                    emptyList()
                }
                if (lastCaptionButtonRects[btn] != rects) {
                    lastCaptionButtonRects[btn] = rects
                    ViewCompat.setSystemGestureExclusionRects(btn, rects)
                }
            }
            return
        } else {
            navCaptionActionButtons.forEach { btn ->
                if (lastCaptionButtonRects.remove(btn) != null) {
                    ViewCompat.setSystemGestureExclusionRects(btn, emptyList())
                }
            }
        }

        // Exclude interactive tabs and action buttons from Desktop Windowing / Samsung DeX caption drag
        // capture so clicks reach the browser tabs while empty header space remains draggable.
        // Rects are relative to the view they are set on, so each strip (regular
        // and pinned) gets its own child rects.
        fun exclusionRectsFor(recycler: RecyclerView): List<Rect> = buildList {
            for (i in 0 until recycler.childCount) {
                val child = recycler.getChildAt(i) ?: continue
                if (child.width > 0 && child.height > 0) {
                    add(Rect(child.left, child.top, child.right, child.bottom))
                }
            }
        }

        val tabRects = exclusionRectsFor(binding.tabStripRecycler)
        if (tabRects != lastTabStripExclusionRects) {
            lastTabStripExclusionRects = tabRects
            ViewCompat.setSystemGestureExclusionRects(binding.tabStripRecycler, tabRects)
        }

        val pinnedTabRects = exclusionRectsFor(binding.pinnedTabStripRecycler)
        if (pinnedTabRects != lastPinnedTabStripExclusionRects) {
            lastPinnedTabStripExclusionRects = pinnedTabRects
            ViewCompat.setSystemGestureExclusionRects(binding.pinnedTabStripRecycler, pinnedTabRects)
        }

        captionActionButtons.forEach { btn ->
            val rects = if (btn.width > 0 && btn.height > 0) {
                listOf(Rect(0, 0, btn.width, btn.height))
            } else {
                emptyList()
            }
            if (lastCaptionButtonRects[btn] != rects) {
                lastCaptionButtonRects[btn] = rects
                ViewCompat.setSystemGestureExclusionRects(btn, rects)
            }
        }
    }

    private fun dpToPx(dp: Int): Int = (dp * resources.displayMetrics.density).roundToInt()

    override fun onResume() {
        super.onResume()
        app.extensionManager.setUiHost(this)
        app.mcpBridge.attachHost(this)
        attachedFaviconListener?.let { app.adblockManager.setFaviconListener(it) }
        attachedOpenTabListener?.let { app.adblockManager.setOpenTabListener(it) }
        syncZoomBadgeFromRuntime()
        if (::tabManager.isInitialized) {
            // Returning to foreground means any previous picker/chooser has
            // finished: clear any leaked PiP suppress count so PiP can never
            // get permanently stuck off.
            if (pipSuppressCount > 0) {
                WebDebugLogger.log("MEDIA_DEBUG", "onResume: clearing leaked pipSuppressCount=$pipSuppressCount", force = true)
                pipSuppressCount = 0
            }
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || !isInPictureInPictureMode) {
                pipWasActive = false
            }
            // After a long background period the active content process may
            // have been frozen/killed and the window system may have dropped
            // our caption-bar exclusion rects (which made tabs in the caption
            // bar uncapturable-as-clicks). Re-assert both on return.
            tabManager.onHostResumed()
            updatePictureInPictureParams()
            binding.tabStripRow.post { updateCaptionExclusionRects(force = true) }
            ensurePrivateTabUnlockedIfNeeded()
        }
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        if (hasWindowFocus && ::tabManager.isInitialized) {
            binding.tabStripRow.post { updateCaptionExclusionRects(force = true) }
        }
    }

    override fun onPause() {
        // No hibernation on pause: switching away briefly must not kill live tabs.
        // Real memory pressure is handled in onTrimMemory.
        lastGeckoWheelX = Float.NaN
        lastGeckoWheelY = Float.NaN
        if (::sidebarUiController.isInitialized) sidebarUiController.onPause()
        if (::tabManager.isInitialized) tabManager.persistOpenTabsNow()
        super.onPause()
    }

    override fun onStop() {
        runCatching { activeOverflowPopup?.dismiss() }
        activeOverflowPopup = null
        // Adopted from litube's closeStoppedPip(): only pause when the user
        // actually dismissed the PiP window (X button) while screen is on.
        if (!isChangingConfigurations && pipSuppressCount == 0 && !privateUnlockInFlight) {
            wasBackgroundedForPrivateLock = true
            privateUnlocked = false
        }
        val pm = getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager
        val dismissedPip = pipWasActive &&
            !isInPictureInPictureMode &&
            !isChangingConfigurations &&
            (pm?.isInteractive != false)
        if (dismissedPip) {
            pipWasActive = false
            if (::tabManager.isInitialized && tabManager.isActiveTabMediaPlaying()) {
                WebDebugLogger.log(
                    "MEDIA_DEBUG",
                    "onStop: PiP dismissed via X -> pausing active media",
                    force = true,
                )
                app.adblockManager.sendPipCommand("pause")
                tabManager.pauseActiveMedia()
            }
            super.onStop()
            return
        }
        // Keep the playing tab's Gecko session active while the
        // foreground playback service carries audio in the background.
        val keepPlaying = ::tabManager.isInitialized && tabManager.isAnyMediaPlaying()
        if (keepPlaying) {
            WebDebugLogger.log(
                "MEDIA_DEBUG",
                "onStop: re-assert playing tab session active",
                force = true,
            )
            tabManager.ensurePlayingTabSessionActive()
        }
        super.onStop()
        if (keepPlaying) {
            // GeckoView may deactivate the session inside super.onStop(); re-assert once after.
            binding.root.post {
                if (!isDestroyed && ::tabManager.isInitialized && tabManager.isAnyMediaPlaying()) {
                    tabManager.ensurePlayingTabSessionActive()
                }
            }
        }
    }

    override fun onDestroy() {
        omniboxDebounceJob?.cancel()
        findDebounceJob?.cancel()
        dismissOmniboxSuggestions()
        runCatching { activeOverflowPopup?.dismiss() }
        activeOverflowPopup = null
        runCatching { activeExtensionPopupDialog?.dismiss() }
        activeExtensionPopupDialog = null
        if (::splitViewController.isInitialized) splitViewController.close()
        if (::app.isInitialized) app.adblockManager.siteBoostProvider = null
        if (::tabManager.isInitialized) tabManager.persistOpenTabsNow()
        if (::app.isInitialized) {
            // Break app-singleton -> Activity references cleanly across multi-window DeX instances.
            pendingExtensionReadyCallback?.let { app.adblockManager.removeExtensionReadyCallback(it) }
            pendingExtensionReadyCallback = null
            pendingAllowlistChangedCallback?.let { app.adblockManager.removeAllowlistChangedListener(it) }
            pendingAllowlistChangedCallback = null
            attachedVideoDimsListener?.let { app.adblockManager.removeVideoDimensionsListener(it) }
            attachedVideoDimsListener = null
            app.mcpBridge.detachHost(this)
            app.extensionManager.detachUiHost(this)
            attachedFaviconListener?.let { app.adblockManager.removeFaviconListener(it) }
            attachedOpenTabListener?.let { app.adblockManager.removeOpenTabListener(it) }
        }
        if (::promptHelper.isInitialized) promptHelper.destroy()
        if (::sidebarUiController.isInitialized) sidebarUiController.onDestroy()
        if (pipReceiverRegistered) {
            runCatching { unregisterReceiver(pipActionsReceiver) }
            pipReceiverRegistered = false
        }
        if (MediaPlaybackService.transport === attachedMediaTransport) {
            MediaPlaybackService.transport = null
        }
        attachedMediaTransport = null
        if (MediaPlaybackService.onExternalPauseRequested === attachedExternalPauseListener) {
            MediaPlaybackService.onExternalPauseRequested = null
        }
        attachedExternalPauseListener = null
        if (::binding.isInitialized) binding.geckoView.releaseSession()
        if (::tabManager.isInitialized) tabManager.closeAllSessions()
        if (appThemeCallbacksRegistered && ::app.isInitialized) {
            runCatching { app.unregisterComponentCallbacks(appThemeCallbacks) }
            appThemeCallbacksRegistered = false
        }
        super.onDestroy()
    }

    private fun extractUrlFromIntent(intent: Intent?): String? {
        if (com.dextop.rust.RustCore.available) {
            val res = com.dextop.rust.RustCore.callOrNull(
                "dex.extractHttpIntentUrl",
                org.json.JSONObject()
                    .put("action", intent?.action ?: org.json.JSONObject.NULL)
                    .put("dataString", intent?.dataString ?: org.json.JSONObject.NULL)
            )
            if (res != null) {
                return if (res.isNull("url")) null else res.optString("url").takeIf { it.isNotEmpty() }
            }
        }
        if (intent?.action == Intent.ACTION_VIEW) {
            val raw = intent.dataString?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            if (raw.startsWith("http://", ignoreCase = true) ||
                raw.startsWith("https://", ignoreCase = true)
            ) {
                return raw
            }
        }
        return null
    }

    private fun refreshDexEnvironment(config: Configuration = resources.configuration) {
        val beforeTab = tabManager.activeTab()
        val beforeTabId = beforeTab?.id
        val beforeDesktopMode = beforeTab?.isDesktopMode
        dexState = DexEnvironment.inspect(
            context = this,
            config = config,
            preference = app.repository.desktopModePreference,
            inDesktopWindow = isInCaptionBarMode
        )
        if (app.repository.desktopModePreference == DesktopModePreference.AUTO_DEX) {
            tabManager.syncDesktopModeForAutoDex(dexState.effectiveDesktopUserAgent)
        }
        tabManager.refreshViewportMode()
        WebDebugLogger.log(
            "DESKTOP_MODE",
            "refreshDex widthDp=${config.screenWidthDp} heightDp=${config.screenHeightDp} density=${config.densityDpi} " +
                "pref=${app.repository.desktopModePreference} ua=${dexState.effectiveDesktopUserAgent} " +
                "layout=${dexState.effectiveDesktopLayout} samsungDex=${dexState.isSamsungDex} external=${dexState.hasExternalDisplay}",
        )
        applyDexChromeLayout()
        // If the auto-DeX sync flipped the active tab's mode after its page
        // already loaded, Gecko keeps the stale viewport mode until the next
        // navigation — reload once so the restored page picks up the new
        // mode. Skipped during the post-update heal window (its pending
        // load already uses the re-derived settings) and mid-load.
        val afterTab = tabManager.activeTab()
        if (
            !updateHealPending &&
            afterTab != null &&
            afterTab.id == beforeTabId &&
            beforeDesktopMode != null &&
            afterTab.isDesktopMode != beforeDesktopMode &&
            afterTab.session.isOpen &&
            !afterTab.isLoading &&
            afterTab.url.isNotBlank() &&
            !afterTab.url.equals("about:blank", ignoreCase = true)
        ) {
            WebDebugLogger.log(
                "DESKTOP_MODE",
                "refreshDex mode flip $beforeDesktopMode->${afterTab.isDesktopMode} tab=${afterTab.id} reload",
            )
            tabManager.reloadActiveTab(bypassCache = false)
        }
    }

    private fun applyDexChromeLayout() {
        binding.dexModeBadge.text = when {
            dexState.isSamsungDex || dexState.isDeskUiMode -> getString(R.string.dex_badge_active)
            dexState.effectiveDesktopLayout -> getString(R.string.dex_badge_desktop)
            else -> getString(R.string.dex_badge_mobile)
        }

        val hideAllChrome = isFullscreen || isInPipMode

        // Portrait phones get a bottom-anchored omnibox (thumb reach,
        // reclaimed top space); wide windows and DeX keep top chrome.
        // Caption-bar mode only occurs in wide windows, so the desktop
        // layout flag already excludes it; the explicit check is a guard.
        val useBottomOmnibox = DexEnvironment.shouldUseBottomOmnibox(
            forced = app.repository.bottomNavigationForced,
            hideAllChrome = hideAllChrome,
            isInCaptionBarMode = isInCaptionBarMode,
            effectiveDesktopLayout = dexState.effectiveDesktopLayout,
            isPortrait = resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT,
        )
        if (useBottomOmnibox != bottomOmniboxMode) {
            bottomOmniboxMode = useBottomOmnibox
            moveOmniboxToBottomBar(useBottomOmnibox)
            WebDebugLogger.log(
                "CHROME_LAYOUT",
                "bottomOmnibox=$useBottomOmnibox forced=${app.repository.bottomNavigationForced} widthDp=${resources.configuration.screenWidthDp}",
            )
        }

        binding.chromeContainer.visibility =
            if (hideAllChrome || useBottomOmnibox) View.GONE else View.VISIBLE

        val dexEligible = dexState.isSamsungDex || dexState.isDeskUiMode || isInCaptionBarMode
        val useSidebar = DexEnvironment.shouldUseSidebarTabs(
            mode = app.repository.sidebarTabMode,
            isSamsungDex = dexState.isSamsungDex,
            isDeskUiMode = dexState.isDeskUiMode,
            isInCaptionBarMode = isInCaptionBarMode,
            hideAllChrome = hideAllChrome,
            bottomOmniboxMode = useBottomOmnibox
        )
        val sidebarChanged = useSidebar != sidebarTabsActive
        sidebarTabsActive = useSidebar
        binding.btnSidebarToggle.visibility =
            if (dexEligible && !hideAllChrome && !useBottomOmnibox) View.VISIBLE else View.GONE
        binding.tabStripRow.visibility =
            if (hideAllChrome || useBottomOmnibox || useSidebar) View.GONE else View.VISIBLE
        if (::sidebarUiController.isInitialized) {
            sidebarUiController.updateDexBadgeText(binding.dexModeBadge.text)
            sidebarUiController.applyState(
                active = useSidebar,
                mode = app.repository.sidebarTabMode,
                side = app.repository.sidebarSide,
                widthDp = app.repository.sidebarWidthDp,
                hoverExpand = app.repository.sidebarHoverExpand
            )
        }
        applyCaptionBarGeometry()
        if (sidebarChanged) {
            binding.navToolbar.post { updateCaptionExclusionRects(force = true) }
        }

        // In portrait-bottom mode the bar rides above the keyboard
        // (it holds the omnibox); elsewhere it hides while typing.
        val useMobileBottomBar = !hideAllChrome &&
            (useBottomOmnibox || (!dexState.effectiveDesktopLayout && !isImeVisible))
        binding.mobileBottomBar.visibility = if (useMobileBottomBar) View.VISIBLE else View.GONE
        val targetBottomBarHeight = dpToPx(if (useBottomOmnibox) 56 else 48)
        if (binding.mobileBottomBar.layoutParams.height != targetBottomBarHeight) {
            binding.mobileBottomBar.layoutParams = binding.mobileBottomBar.layoutParams.apply {
                height = targetBottomBarHeight
            }
        }

        // Keep load progress bar flush against whichever edge holds the omnibox.
        (binding.progressBar.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
            val targetGravity = if (useBottomOmnibox) {
                android.view.Gravity.BOTTOM
            } else {
                android.view.Gravity.TOP
            }
            if (lp.gravity != targetGravity) {
                lp.gravity = targetGravity
                binding.progressBar.layoutParams = lp
            }
        }

        // Anchor Find-in-Page bar near the thumb above the bottom omnibox on portrait phones.
        (binding.findBarContainer.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
            val targetGravity = if (useBottomOmnibox) {
                android.view.Gravity.BOTTOM or android.view.Gravity.CENTER_HORIZONTAL
            } else {
                android.view.Gravity.TOP or android.view.Gravity.END
            }
            val targetWidth = if (useBottomOmnibox) {
                FrameLayout.LayoutParams.MATCH_PARENT
            } else {
                FrameLayout.LayoutParams.WRAP_CONTENT
            }
            if (lp.gravity != targetGravity || lp.width != targetWidth) {
                lp.gravity = targetGravity
                lp.width = targetWidth
                if (useBottomOmnibox) {
                    lp.marginStart = dpToPx(10)
                    lp.marginEnd = dpToPx(10)
                    lp.topMargin = 0
                    lp.bottomMargin = dpToPx(8)
                } else {
                    lp.marginStart = 0
                    lp.marginEnd = dpToPx(16)
                    lp.topMargin = dpToPx(10)
                    lp.bottomMargin = 0
                }
                binding.findBarContainer.layoutParams = lp
            }
        }
        (binding.etFindInput.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
            val wantWidth = if (useBottomOmnibox) 0 else dpToPx(180)
            val wantWeight = if (useBottomOmnibox) 1f else 0f
            if (lp.width != wantWidth || lp.weight != wantWeight) {
                lp.width = wantWidth
                lp.weight = wantWeight
                binding.etFindInput.layoutParams = lp
            }
        }

        binding.mobileOmniboxSlot.visibility = if (useBottomOmnibox) View.VISIBLE else View.GONE
        val mobileSlots = app.repository.mobileToolbarSlots
        val mobileSecondaryVisibility = if (useBottomOmnibox) View.GONE else View.VISIBLE
        binding.btnMobileHome.visibility =
            if (!useBottomOmnibox && "home" in mobileSlots) View.VISIBLE else View.GONE
        binding.btnMobileShare.visibility =
            if (!useBottomOmnibox && "share" in mobileSlots) View.VISIBLE else View.GONE
        binding.btnMobileForward.visibility = mobileSecondaryVisibility
        binding.btnMobileBack.visibility = mobileSecondaryVisibility
        binding.btnMobileNewTab.visibility =
            if (useBottomOmnibox && "new_tab" in mobileSlots) View.VISIBLE else View.GONE
        applyBottomBarCellWidths(useBottomOmnibox)
        // Reclaim omnibox width in the bottom bar; the toggle stays
        // reachable via the overflow menu's Desktop Site item.
        val dexSlots = app.repository.dexToolbarSlots
        binding.btnDarkModeToggle.visibility =
            if (useBottomOmnibox || "dark_mode" !in dexSlots) View.GONE else View.VISIBLE
        binding.btnDesktopToggle.visibility =
            if (useBottomOmnibox || "desktop" !in dexSlots) View.GONE else View.VISIBLE
        binding.btnBookmarkStar.visibility = if (useBottomOmnibox) View.GONE else View.VISIBLE
        binding.etOmnibox.setHint(
            if (useBottomOmnibox) R.string.omnibox_hint_mobile else R.string.omnibox_hint
        )
        applyTopInsetPadding()

        // On compact phones, move secondary nav actions to mobileBottomBar so the omnibox stays wide.
        val topSecondaryVisibility = if (!dexState.effectiveDesktopLayout && !hideAllChrome) {
            View.GONE
        } else {
            View.VISIBLE
        }
        binding.btnBack.visibility = topSecondaryVisibility
        binding.btnForward.visibility = topSecondaryVisibility
        binding.btnExtensions.visibility =
            if (topSecondaryVisibility == View.VISIBLE && "extensions" in dexSlots) View.VISIBLE else View.GONE
        binding.btnDownloads.visibility =
            if (topSecondaryVisibility == View.VISIBLE && "downloads" in dexSlots) View.VISIBLE else View.GONE

        val showBookmarksBar =
            !hideAllChrome &&
                dexState.effectiveDesktopLayout &&
                app.repository.showBookmarksBar &&
                app.repository.bookmarks.value.isNotEmpty()
        binding.bookmarksBarRecycler.visibility = if (showBookmarksBar) View.VISIBLE else View.GONE
    }

    // Warm-cache CI timing sample (no behavior change).
    private fun openNewTabFromUi() {
        tabManager.openNewTab(
            initialUrl = app.repository.homeUrl,
            isPrivate = false,
            desktopMode = defaultDesktopMode(),
        )
        focusOmnibox()
    }

    private fun applyBottomBarCellWidths(useBottom: Boolean) {
        fun swap(
            view: android.view.View,
            home: android.widget.LinearLayout.LayoutParams?,
        ): android.widget.LinearLayout.LayoutParams? {
            val params = view.layoutParams as? android.widget.LinearLayout.LayoutParams
                ?: return home
            if (home == null) {
                val captured = android.widget.LinearLayout.LayoutParams(params)
                if (useBottom) {
                    params.width = dpToPx(48)
                    params.weight = 0f
                    view.layoutParams = params
                }
                return captured
            }
            if (useBottom) {
                params.width = dpToPx(48)
                params.weight = 0f
            } else {
                params.width = home.width
                params.weight = home.weight
            }
            view.layoutParams = params
            return home
        }
        tabsCellHomeParams = swap(binding.btnMobileTabsCell, tabsCellHomeParams)
        menuBtnHomeParams = swap(binding.btnMobileMenu, menuBtnHomeParams)
    }

    private data class MediaSyncState(
        val hasPlaying: Boolean,
        val hasActiveSession: Boolean,
        val title: String,
        val started: Boolean,
        val inPip: Boolean
    )

    private var lastMediaSyncState: MediaSyncState? = null
    private var attachedMediaTransport: MediaPlaybackService.MediaTransport? = null
    private var attachedExternalPauseListener: (() -> Unit)? = null
    private var attachedVideoDimsListener: ((Int, Int) -> Unit)? = null

    private fun syncMediaPlaybackService(tabs: List<com.dextop.rust.tabs.BrowserTab>) {
        val playingTab = tabs.firstOrNull { it.isMediaPlaying }
        val hasSession = playingTab != null || tabManager.hasActiveMediaSession()
        val title = when {
            playingTab != null -> playingTab.mediaTitle.ifBlank { playingTab.title }.ifBlank { playingTab.url }
            hasSession -> tabs.firstOrNull { it.mediaTitle.isNotBlank() }?.mediaTitle.orEmpty()
            else -> ""
        }
        val started = lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
        val syncState = MediaSyncState(
            hasPlaying = playingTab != null,
            hasActiveSession = hasSession,
            title = title,
            started = started,
            inPip = isInPipMode
        )
        if (syncState == lastMediaSyncState) return
        lastMediaSyncState = syncState

        when {
            playingTab != null -> {
                MediaPlaybackService.requestStart(
                    context = this,
                    action = MediaPlaybackService.ACTION_SYNC,
                    title = title,
                    playing = true,
                    allowColdStart = started || isInPipMode
                )
                updatePictureInPictureParams()
            }
            hasSession -> {
                val serviceIntent = Intent(this, MediaPlaybackService::class.java).apply {
                    action = MediaPlaybackService.ACTION_SYNC
                    putExtra(MediaPlaybackService.EXTRA_TITLE, title)
                    putExtra(MediaPlaybackService.EXTRA_PLAYING, false)
                }
                // Avoid Android 8+ IllegalStateException from calling startService() in background.
                if (started && MediaPlaybackService.fgsCoordinator.isRunning()) {
                    runCatching { startService(serviceIntent) }.onFailure { err ->
                        WebDebugLogger.log("MEDIA_DEBUG", "sync paused startService failed: ${err.message}", force = true)
                    }
                }
                // Refresh PiP transport icon/aspect for the paused state.
                updatePictureInPictureParams()
            }
            else -> {
                // While stopped/PiP the Gecko session may transiently
                // deactivate; killing the service then freezes playback
                // for good. Only stop from a started, non-PiP state.
                if (started && !isInPipMode) {
                    WebDebugLogger.log(
                        "MEDIA_DEBUG",
                        "sync: stopping service (no active session)",
                        force = true,
                    )
                    MediaPlaybackService.requestStop(this)
                } else {
                    WebDebugLogger.log(
                        "MEDIA_DEBUG",
                        "sync: keeping service (no session, deferred stop)",
                        force = true,
                    )
                }
            }
        }
    }

    private fun applyTopInsetPadding() {
        if (isInCaptionBarMode || isFullscreen) {
            // Caption-bar placement (and fullscreen) own these paddings.
            binding.chromeContainer.setPadding(0, 0, 0, 0)
            val root = binding.rootContainer
            root.setPadding(0, 0, 0, root.paddingBottom)
            return
        }
        val useBottom = bottomOmniboxMode
        binding.chromeContainer.setPadding(0, if (useBottom) 0 else chromeTopInsetPx, 0, 0)
        val root = binding.rootContainer
        root.setPadding(0, if (useBottom) chromeTopInsetPx else 0, 0, root.paddingBottom)
    }

    private fun moveOmniboxToBottomBar(toBottom: Boolean) {
        val omnibox = binding.omniboxContainer
        if (omniboxHomeParent == null) {
            val parent = omnibox.parent as? ViewGroup ?: return
            omniboxHomeParent = parent
            omniboxHomeIndex = parent.indexOfChild(omnibox)
            omniboxHomeParams = omnibox.layoutParams
        }
        val hadFocus = omnibox.findFocus() != null
        val selection = binding.etOmnibox.selectionStart
        (omnibox.parent as? ViewGroup)?.removeView(omnibox)
        if (toBottom) {
            binding.mobileOmniboxSlot.addView(
                omnibox,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT,
                ),
            )
        } else {
            val parent = omniboxHomeParent ?: return
            val params = omniboxHomeParams
                ?: ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                )
            parent.addView(omnibox, omniboxHomeIndex.coerceIn(0, parent.childCount), params)
        }
        if (hadFocus) {
            binding.etOmnibox.requestFocus()
            if (selection >= 0) binding.etOmnibox.setSelection(selection)
        }
    }

    /**
     * Fast drag arming at the RecyclerView level. Added BEFORE the
     * ItemTouchHelper attaches, so its onInterceptTouchEvent runs first
     * (listeners run in the order added, before RecyclerView's own scroll
     * interception and before child views see the event — a child touch
     * listener never receives the MOVE that crosses touch slop). On a
     * hold-then-move it calls helper.startDrag(...) and returns false,
     * letting the helper's listener (next in line, now with a selected
     * holder) claim the gesture; returning true here would starve the
     * helper of all further events. ItemTouchHelper's built-in long-press
     * detector (stationary hold ~500ms) remains enabled as a backstop.
     */
    private inner class TabFastDragListener(
        private val adapter: TabStripAdapter,
        private val helper: ItemTouchHelper
    ) : RecyclerView.OnItemTouchListener {
        private var downX = 0f
        private var downTimeMs = 0L
        private var downToolType = MotionEvent.TOOL_TYPE_FINGER
        private var downHolder: RecyclerView.ViewHolder? = null
        private var touchSlopPx = -1
        private var dragClaimed = false

        override fun onInterceptTouchEvent(recyclerView: RecyclerView, event: MotionEvent): Boolean {
            if (touchSlopPx < 0) {
                touchSlopPx = ViewConfiguration.get(recyclerView.context).scaledTouchSlop
            }
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.x
                    downTimeMs = SystemClock.uptimeMillis()
                    downToolType = event.getToolType(event.actionIndex)
                    downHolder = recyclerView.findChildViewUnder(event.x, event.y)
                        ?.let { recyclerView.getChildViewHolder(it) }
                    dragClaimed = false
                }
                MotionEvent.ACTION_MOVE -> {
                    val holder = downHolder
                    if (holder != null && !adapter.isDragging &&
                        recyclerView.scrollState != RecyclerView.SCROLL_STATE_DRAGGING &&
                        !dragClaimed
                    ) {
                        val heldMs = SystemClock.uptimeMillis() - downTimeMs
                        val holdReady =
                            downToolType == MotionEvent.TOOL_TYPE_MOUSE ||
                                downToolType == MotionEvent.TOOL_TYPE_STYLUS ||
                                heldMs >= FAST_DRAG_HOLD_MS
                        if (holdReady && abs(event.x - downX) > touchSlopPx) {
                            dragClaimed = true
                            // Cegah RecyclerView menangkap geser horizontal sebagai scroll
                            // sehingga ItemTouchHelper dapat mulai drag tab dengan hold-mouse.
                            recyclerView.requestDisallowInterceptTouchEvent(true)
                            helper.startDrag(holder)
                            // Return false so ItemTouchHelper continues receiving MOVE/UP events.
                            return false
                        }
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    downHolder = null
                    dragClaimed = false
                }
            }
            return false
        }

        override fun onTouchEvent(recyclerView: RecyclerView, event: MotionEvent) = Unit

        override fun onRequestDisallowInterceptTouchEvent(disallowIntercept: Boolean) {
            if (!disallowIntercept) {
                downHolder = null
            }
        }
    }

    private fun createTabDragCallback(adapter: TabStripAdapter) = object : ItemTouchHelper.Callback() {
        override fun getMovementFlags(
            recyclerView: RecyclerView,
            viewHolder: RecyclerView.ViewHolder
        ): Int = makeMovementFlags(ItemTouchHelper.LEFT or ItemTouchHelper.RIGHT, 0)

        override fun onMove(
            recyclerView: RecyclerView,
            viewHolder: RecyclerView.ViewHolder,
            target: RecyclerView.ViewHolder
        ): Boolean {
            val from = viewHolder.bindingAdapterPosition
            val to = target.bindingAdapterPosition
            if (from == RecyclerView.NO_POSITION || to == RecyclerView.NO_POSITION) return false
            return adapter.swapDuringDrag(from, to)
        }

        override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) = Unit

        // NOTE: isLongPressDragEnabled stays at its default (true) — the
        // helper's GestureDetector starts the drag on a stationary long
        // hold. Disabling it (plus a child-touch MOVE trigger that never
        // fires because RecyclerView intercepts MOVE for scrolling) is
        // exactly what made hold-drag reorder silently fall back to
        // strip scrolling in 1.0.73.

        override fun isItemViewSwipeEnabled(): Boolean = false

        override fun onSelectedChanged(viewHolder: RecyclerView.ViewHolder?, actionState: Int) {
            super.onSelectedChanged(viewHolder, actionState)
            if (actionState == ItemTouchHelper.ACTION_STATE_DRAG) {
                adapter.beginDragSession()
            }
        }

        override fun clearView(recyclerView: RecyclerView, viewHolder: RecyclerView.ViewHolder) {
            super.clearView(recyclerView, viewHolder)
            val orderedIds = adapter.endDragSession()
            val reordered = orderedIds.size > 1 && tabManager.reorderTabsByIds(orderedIds)
            if (!reordered) {
                adapter.flushPendingAfterDrag()
            }
            // Stationary long-press released without ever moving: that was a
            // context-menu request, not a reorder.
            adapter.consumeStationaryLongPressMenu()?.let { (tabId, anchor) ->
                showTabContextMenu(tabId, anchor)
            }
            recyclerView.post {
                updateCaptionExclusionRects(force = true)
                updateTabStripScrollButtons()
            }
        }
    }

    private fun attachTabDrag(recyclerView: RecyclerView, adapter: TabStripAdapter) {
        val helper = ItemTouchHelper(createTabDragCallback(adapter))
        // Fast-drag listener first (see TabFastDragListener), then the helper.
        recyclerView.addOnItemTouchListener(TabFastDragListener(adapter, helper))
        helper.attachToRecyclerView(recyclerView)
    }

    private fun createTabStripAdapter() = TabStripAdapter(
        onSelectTab = { tabId -> tabManager.selectTab(tabId) },
        onCloseTab = { tabId -> closeTabWithUndo(tabId) },
        onTabContextMenu = { tabId, anchor ->
            showTabContextMenu(tabId, anchor)
        },
        onToggleMuteTab = { tabId ->
            val muted = tabManager.toggleMuteTab(tabId)
            if (muted != null) {
                Toast.makeText(
                    this,
                    if (muted) "Tab muted" else "Tab unmuted",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    )

    private fun configureTabStrip(recyclerView: RecyclerView, adapter: TabStripAdapter) {
        recyclerView.apply {
            layoutManager = LinearLayoutManager(this@BrowserActivity, LinearLayoutManager.HORIZONTAL, false)
            this.adapter = adapter
            itemAnimator = null
            addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                updateCaptionExclusionRects()
                updateTabStripScrollButtons()
            }
            addOnScrollListener(object : RecyclerView.OnScrollListener() {
                override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                    // Throttle: caption exclusion rects / scroll buttons don't need per-pixel updates.
                    if (!scrollUpdatePending) {
                        scrollUpdatePending = true
                        binding.root.postDelayed({
                            scrollUpdatePending = false
                            updateCaptionExclusionRects()
                            updateTabStripScrollButtons()
                        }, 16L)
                    }
                }
            })
            // Enable desktop mouse-wheel horizontal scrolling over the tab strip
            setOnGenericMotionListener { view, event ->
                if (event.action == MotionEvent.ACTION_SCROLL) {
                    val hDelta = event.getAxisValue(MotionEvent.AXIS_HSCROLL)
                    val vDelta = event.getAxisValue(MotionEvent.AXIS_VSCROLL)
                    val delta = if (hDelta != 0f) hDelta else -vDelta
                    if (delta != 0f) {
                        view.scrollBy((delta * dpToPx(72)).roundToInt(), 0)
                        true
                    } else {
                        false
                    }
                } else {
                    false
                }
            }
        }
        attachTabDrag(recyclerView, adapter)
    }

    private fun setupRecyclerViews() {
        // Pinned and regular tabs get separate strips: the pinned strip sits
        // outside the scrolling area so pinned tabs stay visible at the left
        // edge no matter how far the regular strip is scrolled, and drag
        // reorder can never move a tab across the pinned boundary.
        pinnedTabStripAdapter = createTabStripAdapter()
        tabStripAdapter = createTabStripAdapter()
        configureTabStrip(binding.pinnedTabStripRecycler, pinnedTabStripAdapter)
        configureTabStrip(binding.tabStripRecycler, tabStripAdapter)
        binding.tabStripRecycler.setHasFixedSize(true)

        listOf(
            binding.btnTabScrollLeft,
            binding.btnTabScrollRight,
            binding.btnPinnedScrollLeft,
            binding.btnPinnedScrollRight
        ).forEach { btn ->
            btn.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                updateCaptionExclusionRects()
            }
        }

        binding.btnPinnedScrollLeft.setOnClickListener {
            binding.pinnedTabStripRecycler.smoothScrollBy(-dpToPx(176), 0)
        }
        binding.btnPinnedScrollRight.setOnClickListener {
            binding.pinnedTabStripRecycler.smoothScrollBy(dpToPx(176), 0)
        }

        bookmarksBarAdapter = BookmarksBarAdapter { bookmark ->
            tabManager.loadInActiveTab(bookmark.url)
        }
        binding.bookmarksBarRecycler.apply {
            layoutManager = LinearLayoutManager(this@BrowserActivity, LinearLayoutManager.HORIZONTAL, false)
            setHasFixedSize(true)
            adapter = bookmarksBarAdapter
            // Enable desktop mouse-wheel horizontal scrolling on the bookmarks bar.
            setOnGenericMotionListener { view, event ->
                if (event.action == MotionEvent.ACTION_SCROLL) {
                    val hDelta = event.getAxisValue(MotionEvent.AXIS_HSCROLL)
                    val vDelta = event.getAxisValue(MotionEvent.AXIS_VSCROLL)
                    val delta = if (hDelta != 0f) hDelta else -vDelta
                    if (delta != 0f) {
                        view.scrollBy((delta * dpToPx(72)).roundToInt(), 0)
                        true
                    } else {
                        false
                    }
                } else {
                    false
                }
            }
        }
    }

    private fun setupToolbarControls() {
        binding.dexModeBadge.setOnClickListener {
            dexUiController.showDexModeDialog()
        }
        binding.btnSidebarToggle.setOnClickListener {
            sidebarUiController.toggleFromShortcutOrButton()
        }
        binding.btnSidebarToggle.setOnLongClickListener { v ->
            v.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
            sidebarUiController.showQuickModeMenu(v)
            true
        }
        binding.btnSidebarToggle.setOnGenericMotionListener { v, ev ->
            if (ev.action == MotionEvent.ACTION_BUTTON_PRESS &&
                ev.isFromSource(android.view.InputDevice.SOURCE_MOUSE) &&
                ev.actionButton == MotionEvent.BUTTON_SECONDARY
            ) {
                sidebarUiController.showQuickModeMenu(v)
                true
            } else {
                false
            }
        }
        binding.btnProfileSwitcher.setOnClickListener {
            profileUiController.showProfilesManagerDialog()
        }
        binding.btnTabScrollLeft.setOnClickListener {
            binding.tabStripRecycler.smoothScrollBy(-dpToPx(220), 0)
        }
        binding.btnTabScrollRight.setOnClickListener {
            binding.tabStripRecycler.smoothScrollBy(dpToPx(220), 0)
        }
        binding.btnTabNew.setOnClickListener { openNewTabFromUi() }
        binding.btnTabNew.setOnLongClickListener { v ->
            v.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
            tabManager.openNewTab(
                initialUrl = app.repository.homeUrl,
                isPrivate = true,
                desktopMode = defaultDesktopMode()
            )
            Toast.makeText(this, "New private tab", Toast.LENGTH_SHORT).show()
            focusOmnibox()
            true
        }
        // Double-click empty tab strip space to open a new tab (desktop habit).
        val stripDblClickDetector = android.view.GestureDetector(
            this,
            object : android.view.GestureDetector.SimpleOnGestureListener() {
                override fun onDoubleTap(e: MotionEvent): Boolean {
                    openNewTabFromUi()
                    return true
                }
            }
        )
        binding.tabStripRecycler.setOnTouchListener { rv, ev ->
            val child = (rv as RecyclerView).findChildViewUnder(ev.x, ev.y)
            if (child == null) stripDblClickDetector.onTouchEvent(ev) else false
        }
        binding.ivSecurityIcon.tooltipText = getString(R.string.site_security)
        binding.btnMobileNewTab.setOnClickListener { openNewTabFromUi() }
        binding.btnMobileNewTab.setOnLongClickListener { v ->
            v.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
            tabManager.openNewTab(
                initialUrl = app.repository.homeUrl,
                isPrivate = true,
                desktopMode = defaultDesktopMode()
            )
            Toast.makeText(this, "New private tab", Toast.LENGTH_SHORT).show()
            focusOmnibox()
            true
        }

        binding.btnBack.setOnClickListener {
            tabManager.navigateBack("toolbar_back")
        }
        binding.btnForward.setOnClickListener {
            tabManager.navigateForward("toolbar_fwd")
        }
        binding.btnReload.setOnClickListener {
            val tab = tabManager.activeTab() ?: return@setOnClickListener
            if (tab.isLoading) tab.session.stop() else tabManager.reloadActiveTab(bypassCache = false)
        }
        binding.btnMobileBack.setOnClickListener { tabManager.navigateBack("mobile_back") }
        binding.btnMobileForward.setOnClickListener { tabManager.navigateForward("mobile_fwd") }
        binding.btnMobileHome.setOnClickListener { tabManager.loadInActiveTab(app.repository.homeUrl) }
        binding.btnMobileTabsCell.setOnClickListener {
            showSearchTabsDialog(autoFocusSearch = false)
        }
        binding.btnMobileTabsCell.setOnLongClickListener { anchor ->
            anchor.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
            val quick = PopupMenu(this, anchor)
            quick.menu.add(0, 1, 0, "New tab")
            quick.menu.add(0, 2, 1, "New private tab")
            quick.menu.add(0, 3, 2, "Close current tab")
            quick.menu.add(0, 4, 3, "Reopen closed tab")
            quick.setOnMenuItemClickListener { item ->
                when (item.itemId) {
                    1 -> { openNewTabFromUi(); true }
                    2 -> {
                        tabManager.openNewTab(
                            initialUrl = app.repository.homeUrl,
                            isPrivate = true,
                            desktopMode = defaultDesktopMode()
                        )
                        focusOmnibox()
                        true
                    }
                    3 -> {
                        tabManager.activeTab()?.id?.let { closeTabWithUndo(it) }
                        true
                    }
                    4 -> {
                        if (tabManager.reopenLastClosedTab() == null) {
                            Toast.makeText(this, "No closed tab to reopen", Toast.LENGTH_SHORT).show()
                        }
                        true
                    }
                    else -> false
                }
            }
            quick.show()
            true
        }
        setupMobileBottomBarSwipeGestures()
        binding.btnMobileShare.setOnClickListener { shareCurrentPage() }
        binding.btnMobileMenu.setOnClickListener { showOverflowMenu(it) }

        binding.btnCrashReload.setOnClickListener {
            tabManager.reloadActiveTab(bypassCache = false)
        }
        binding.btnCrashClose.setOnClickListener {
            tabManager.activeTab()?.id?.let { closeTabWithUndo(it) }
        }
        binding.btnCrashDiagnostics.setOnClickListener { openDiagnosticsViewer() }

        binding.btnBlankQuickSearch.setOnClickListener {
            binding.etOmnibox.requestFocus()
            binding.etOmnibox.selectAll()
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.showSoftInput(binding.etOmnibox, InputMethodManager.SHOW_IMPLICIT)
        }
        binding.btnBlankReadingList.setOnClickListener { libraryUiController.showReadingListDialog() }
        binding.btnBlankProfiles.setOnClickListener { profileUiController.showProfilesManagerDialog() }
        binding.btnBlankShieldSettings.setOnClickListener { shieldUiController.showAdShieldDialog() }
        binding.btnBlankFullStats.setOnClickListener { shieldUiController.showPrivacyStatsDialog() }

        setupOmniboxSuggestions()

        binding.ivSecurityIcon.setOnClickListener { showPageSecurityDialog() }

        binding.btnDarkModeToggle.setOnClickListener {
            toggleSmartDarkForActiveTab()
        }
        binding.btnDarkModeToggle.setOnLongClickListener {
            showSiteDarkModeDialog(tabManager.activeTab()?.url.orEmpty())
            true
        }

        binding.btnDesktopToggle.setOnClickListener {
            dexUiController.toggleDesktopModeFromUi()
        }

        binding.btnAdShield.setOnClickListener { shieldUiController.showAdShieldDialog() }

        binding.btnBookmarkStar.setOnClickListener { toggleBookmarkForCurrentPage() }

        binding.btnZoomBadge.setOnClickListener { resetZoom() }

        binding.btnExtensions.setOnClickListener { showExtensionsDialog() }

        binding.btnDownloads.setOnClickListener { libraryUiController.showDownloadsDialog() }

        binding.btnMenu.setOnClickListener { showOverflowMenu(it) }
    }

    private fun setupFindBar() {
        binding.etFindInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                val query = s?.toString().orEmpty()
                findDebounceJob?.cancel()
                if (query.isEmpty()) {
                    performFind("", backwards = false)
                } else {
                    findDebounceJob = lifecycleScope.launch {
                        delay(150L)
                        performFind(query, backwards = false)
                    }
                }
            }
        })

        binding.etFindInput.setOnEditorActionListener { _, actionId, event ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH ||
                (event?.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)
            ) {
                findDebounceJob?.cancel()
                val backwards = event?.isShiftPressed == true
                performFind(binding.etFindInput.text?.toString().orEmpty(), backwards = backwards)
                true
            } else {
                false
            }
        }

        binding.btnFindNext.setOnClickListener {
            performFind(binding.etFindInput.text?.toString().orEmpty(), backwards = false)
        }
        binding.btnFindPrev.setOnClickListener {
            performFind(binding.etFindInput.text?.toString().orEmpty(), backwards = true)
        }
        binding.btnFindClose.setOnClickListener { closeFindBar() }
    }

    private fun performFind(query: String, backwards: Boolean) {
        val session = tabManager.activeTab()?.session ?: return
        val gen = ++findGeneration
        if (query.isEmpty()) {
            session.finder.clear()
            binding.tvFindCount.text = "0/0"
            return
        }
        val flags = if (backwards) GeckoSession.FINDER_FIND_BACKWARDS else GeckoSession.FINDER_FIND_FORWARD
        session.finder.displayFlags = GeckoSession.FINDER_DISPLAY_HIGHLIGHT_ALL
        session.finder.find(query, flags).accept(
            { result ->
                if (gen != findGeneration || tabManager.activeTab()?.session !== session) return@accept
                if (result != null) {
                    binding.tvFindCount.text = "${result.current}/${result.total}"
                }
            },
            { err ->
                CrashLogger.logNonFatal(this, "SessionFinder", err)
            }
        )
    }

    private fun openFindBar() {
        binding.findBarContainer.visibility = View.VISIBLE
        binding.etFindInput.requestFocus()
        binding.etFindInput.selectAll()
        showKeyboard(binding.etFindInput)
    }

    private fun closeFindBar() {
        findDebounceJob?.cancel()
        ++findGeneration
        binding.findBarContainer.visibility = View.GONE
        binding.etFindInput.setText("")
        tabManager.activeTab()?.session?.finder?.clear()
        binding.geckoView.requestFocus()
    }

    private var lastMouseNavAtMs: Long = 0L
    private var lastMouseNavDir: com.dextop.rust.tabs.HistoryNavDirection? = null
    private var lastMouseMotionNavAtMs: Long = 0L
    private var lastMouseMotionNavDir: com.dextop.rust.tabs.HistoryNavDirection? = null

    private fun isDesktopModeWindow(): Boolean =
        ::dexState.isInitialized && (dexState.isSamsungDex || dexState.isDeskUiMode)

    @android.annotation.SuppressLint("GestureBackNavigation")
    private fun handleMouseSideButtonNavigation(
        dir: com.dextop.rust.tabs.HistoryNavDirection,
        sourceLabel: String
    ): Boolean {
        val activeTab = if (::tabManager.isInitialized) tabManager.activeTab() else null
        val now = android.os.SystemClock.elapsedRealtime()
        val hasOverlayUi = omniboxSuggestionsPopup?.isShowing == true ||
            binding.findBarContainer.visibility == View.VISIBLE || isFullscreen
        if (TabManager.shouldCoalesceMouseNav(lastMouseNavAtMs, now, lastMouseNavDir, dir)) {
            android.util.Log.d(
                "DextopNav",
                "COALESCE src=$sourceLabel dir=$dir dt=${now - lastMouseNavAtMs}ms"
            )
            WebDebugLogger.log("MOUSE_NAV", "COALESCE src=$sourceLabel dir=$dir dt=${now - lastMouseNavAtMs}ms", force = true)
            return true
        }
        val keyCode = if (dir == com.dextop.rust.tabs.HistoryNavDirection.BACK) {
            KeyEvent.KEYCODE_BACK
        } else {
            KeyEvent.KEYCODE_FORWARD
        }
        val decision = TabManager.resolveMouseBackForwardAction(
            keyCode = keyCode,
            isMouseSource = true,
            repeatCount = 0,
            canGoBack = activeTab?.canGoBack == true,
            canGoForward = activeTab?.canGoForward == true,
            isLoading = activeTab?.isLoading == true,
            hasOverlayUi = hasOverlayUi,
            isKeyUp = false
        )
        val logMsg = "src=$sourceLabel dir=$dir decision=$decision " +
            "canGoBack=${activeTab?.canGoBack} canGoForward=${activeTab?.canGoForward} " +
            "loading=${activeTab?.isLoading} url=${TabManager.sanitizeNavUrlForLog(activeTab?.url, activeTab?.isPrivate == true)}"
        android.util.Log.d("DextopNav", logMsg)
        WebDebugLogger.log("MOUSE_NAV", logMsg, force = true)
        when (decision) {
            MouseBackForwardAction.NAVIGATE_BACK -> {
                lastMouseNavAtMs = now
                lastMouseNavDir = dir
                tabManager.navigateBack(sourceLabel)
            }
            MouseBackForwardAction.NAVIGATE_FORWARD -> {
                lastMouseNavAtMs = now
                lastMouseNavDir = dir
                tabManager.navigateForward(sourceLabel)
            }
            MouseBackForwardAction.DISMISS_OVERLAY -> {
                lastMouseNavAtMs = now
                lastMouseNavDir = dir
                when {
                    omniboxSuggestionsPopup?.isShowing == true -> dismissOmniboxSuggestions()
                    binding.findBarContainer.visibility == View.VISIBLE -> closeFindBar()
                    isFullscreen -> setFullscreen(false)
                }
            }
            MouseBackForwardAction.CONSUME_NOOP,
            MouseBackForwardAction.PASS_THROUGH -> Unit
        }
        return true
    }

    private fun setupBackNavigation() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                val activeTab = if (::tabManager.isInitialized) tabManager.activeTab() else null
                val now = android.os.SystemClock.elapsedRealtime()
                val recentMouseMotionBack = lastMouseMotionNavDir == com.dextop.rust.tabs.HistoryNavDirection.BACK &&
                    (now - lastMouseMotionNavAtMs) in 0L..450L
                val recentMouseNavBack = lastMouseNavDir == com.dextop.rust.tabs.HistoryNavDirection.BACK &&
                    (now - lastMouseNavAtMs) in 0L..450L
                android.util.Log.d(
                    "DextopNav",
                    "systemBack canGoBack=${activeTab?.canGoBack} loading=${activeTab?.isLoading} " +
                        "dex=${isDesktopModeWindow()} recentMotion=$recentMouseMotionBack recentMouse=$recentMouseNavBack"
                )
                if (recentMouseMotionBack || recentMouseNavBack) {
                    WebDebugLogger.log("BACK_NAV", "system back swallowed (paired with mouse side button)", force = true)
                    return
                }
                when {
                    omniboxSuggestionsPopup?.isShowing == true || binding.etOmnibox.hasFocus() -> {
                        dismissOmniboxSuggestions()
                        blurOmnibox()
                    }
                    binding.findBarContainer.visibility == View.VISIBLE -> closeFindBar()
                    isFullscreen -> setFullscreen(false)
                    activeTab?.canGoBack == true -> {
                        tabManager.navigateBack("system_back_can")
                    }
                    // During load the canGoBack mirror may lag Gecko's delegate;
                    // navigating is safe (Gecko no-ops at the stack bottom) and
                    // must not fall through to finishing the activity.
                    activeTab?.isLoading == true -> {
                        tabManager.navigateBack("system_back_loading")
                    }
                    // Desktop convention: in Samsung DeX, Back must never close the browser window.
                    isDesktopModeWindow() -> {
                        WebDebugLogger.log("BACK_NAV", "system back consumed at bottom in DeX", force = true)
                    }
                    else -> {
                        isEnabled = false
                        onBackPressedDispatcher.onBackPressed()
                        if (!isFinishing && !isDestroyed) isEnabled = true
                    }
                }
            }
        })
    }

    private fun observeState() {
        val transport = object : MediaPlaybackService.MediaTransport {
            override fun play() = tabManager.playActiveMedia()
            override fun pause() = tabManager.pauseActiveMedia()
            override fun stop() = tabManager.stopActiveMedia()
            override fun isPlaying() = tabManager.isAnyMediaPlaying()
            override fun notifyAudioFocusChange(change: Int) =
                tabManager.notifyActiveMediaAudioFocus(change)
        }
        attachedMediaTransport = transport
        MediaPlaybackService.transport = transport

        val externalPause: () -> Unit = {
            app.adblockManager.sendPipCommand("pause")
        }
        attachedExternalPauseListener = externalPause
        MediaPlaybackService.onExternalPauseRequested = externalPause

        tabManager.onMediaVideoInfoChanged = {
            runOnUiThread {
                if (!isDestroyed) updatePictureInPictureParams()
            }
        }
        val videoDims: (Int, Int) -> Unit = { w, h ->
            runOnUiThread {
                if (!isDestroyed && ::tabManager.isInitialized) {
                    tabManager.updateActiveVideoDimensions(w, h)
                }
            }
        }
        attachedVideoDimsListener = videoDims
        app.adblockManager.addVideoDimensionsListener(videoDims)
        lifecycleScope.launch {
            tabManager.tabs.collect { tabs -> syncMediaPlaybackService(tabs) }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    app.profileManager.activeProfile.collect { activeProfile ->
                        binding.viewProfileColorDot.backgroundTintList =
                            android.content.res.ColorStateList.valueOf(activeProfile.colorTag.colorHex)
                        val proxyBadge = activeProfile.proxy.compactBadgeLabel()
                        binding.tvActiveProfilePill.text = if (proxyBadge.isNotEmpty()) {
                            "${activeProfile.name} · $proxyBadge"
                        } else {
                            activeProfile.name
                        }
                        binding.btnProfileSwitcher.post { updateCaptionExclusionRects() }
                        if (::sidebarUiController.isInitialized) {
                            sidebarUiController.bindProfile(activeProfile)
                        }
                        if (lastObservedProfileId.isNotEmpty() && activeProfile.id != lastObservedProfileId) {
                            lastObservedProfileId = activeProfile.id
                            if (tabManager.activeContextId != activeProfile.geckoContextId) {
                                tabManager.switchToProfileContext(
                                    activeProfile.geckoContextId,
                                    defaultDesktopMode()
                                )
                            }
                        } else {
                            lastObservedProfileId = activeProfile.id
                        }
                    }
                }
                launch {
                    app.repository.bookmarks.collect { bookmarks ->
                        bookmarksBarAdapter.submitList(bookmarks)
                        renderSpeedDialTiles(bookmarks)
                    }
                }
                launch {
                    app.repository.darkModeOverrides.collect { overrides ->
                        app.adblockManager.updateDarkModeOverrides(overrides.mapValues { it.value.name })
                        applyViewportBackdropColor(resolveViewportBackdropColor())
                        updateDarkModeToggleButton(tabManager.activeTab()?.url.orEmpty())
                    }
                }
                launch {
                    app.adblockManager.siteDarkStates.collect {
                        applyViewportBackdropColor(resolveViewportBackdropColor())
                        updateDarkModeToggleButton(tabManager.activeTab()?.url.orEmpty())
                    }
                }
                launch {
                    combine(
                        tabManager.tabs,
                        tabManager.activeTabId,
                        tabManager.tabGroups
                    ) { tabs, activeId, groups ->
                        Pair(TabStripAdapter.fromTabs(tabs, activeId, groups), Triple(activeId, tabs, groups))
                    }.distinctUntilChanged().collect { (stripItems, meta) ->
                        val (activeId, allTabs, groups) = meta
                        binding.btnMobileTabs.text = allTabs.size.toString()
                        val activeTabNow = allTabs.firstOrNull { it.id == activeId }
                        updateSecureWindowFlag(activeTabNow?.isPrivate == true)
                        if (activeTabNow?.isPrivate == true) {
                            ensurePrivateTabUnlockedIfNeeded()
                        } else if (binding.geckoView.visibility != View.VISIBLE) {
                            binding.geckoView.visibility = View.VISIBLE
                        }
                        if (::sidebarUiController.isInitialized) {
                            sidebarUiController.submitTabs(allTabs, activeId, groups)
                        }
                        val pinnedItems = stripItems.filter { it.isPinned }
                        val unpinnedItems = stripItems.filterNot { it.isPinned }
                        pinnedTabStripAdapter.submitList(pinnedItems)
                        tabStripAdapter.submitList(unpinnedItems) {
                            binding.tabStripRecycler.post {
                                updateCaptionExclusionRects(force = false)
                                updateTabStripScrollButtons()
                                if (activeId != null && activeId != lastScrolledActiveTabId) {
                                    lastScrolledActiveTabId = activeId
                                    // Pinned tabs are always visible; only the
                                    // regular strip needs scrolling to the active tab.
                                    val activePos = unpinnedItems.indexOfFirst { it.id == activeId }
                                    if (activePos in unpinnedItems.indices) {
                                        binding.tabStripRecycler.smoothScrollToPosition(activePos)
                                    }
                                }
                            }
                        }
                        applyDexChromeLayout()
                    }
                }
                launch {
                    combine(
                        tabManager.tabs,
                        tabManager.activeTabId,
                        app.adblockManager.status,
                        app.adblockManager.filterListState
                    ) { tabs, activeId, adStatus, flState ->
                        Triple(tabs.firstOrNull { it.id == activeId }, adStatus, flState)
                    }.distinctUntilChanged().collect { (activeTab, adStatus, flState) ->
                        if (activeTab != null) {
                            if (activeTab.id != lastObservedActiveTabId) {
                                lastObservedActiveTabId = activeTab.id
                                if (binding.findBarContainer.visibility == View.VISIBLE) {
                                    findDebounceJob?.cancel()
                                    ++findGeneration
                                    binding.tvFindCount.text = "0/0"
                                }
                            }
                            renderActiveTab(activeTab, adStatus, flState)
                        }
                    }
                }
            }
        }
    }

    private fun renderActiveTab(
        tab: BrowserTab,
        adStatus: com.dextop.rust.adblock.AdblockStatus,
        filterListState: com.dextop.rust.adblock.FilterListSummaryState
    ) {
        val globalAdblockEnabled = adStatus.globalEnabled
        val allowlistedHosts = adStatus.allowlistedHosts
        if (binding.geckoView.session !== tab.session) {
            // Cover the surface with the theme background until this tab's
            // first paint, instead of flashing white / a stale frame / the
            // new page's unstyled skeleton HTML for a split second. This is
            // intentionally ONLY for session switches (tab switch / new tab):
            // for in-session navigations (link clicks within a site) Gecko
            // keeps the previous page painted until the new page's first
            // paint, and covering here caused a visible blank beat on every
            // click-through in 1.0.73.
            binding.geckoView.coverUntilFirstPaint(resolveViewportBackdropColor())
            binding.geckoView.setSession(tab.session)
            app.extensionManager.onActiveTabSessionChanged()
        }
        tabManager.ensureActiveSessionNotified(tab.session)

        val isBlankNewTab = if (tab.url == lastBlankCheckUrl) {
            lastBlankCheckResult
        } else {
            UrlResolver.isBlankNewTabUrl(tab.url).also {
                lastBlankCheckUrl = tab.url
                lastBlankCheckResult = it
            }
        }
        val showBlankShieldDashboard = !tab.hasCrashed && isBlankNewTab
        val isProtected = AdblockRuleMatcher.isSiteProtected(
            tab.url, globalAdblockEnabled, allowlistedHosts
        )
        val stats = app.adblockManager.statsForUrl(tab.url)
        val totalOnPage = maxOf(stats.count, tab.nativeBlockedCount)
        val isBookmarked = app.repository.isBookmarked(tab.url)
        val bindKey = ChromeBindKey(
            sessionIdentity = System.identityHashCode(tab.session),
            tabId = tab.id,
            url = tab.url,
            canGoBack = tab.canGoBack,
            canGoForward = tab.canGoForward,
            hasCrashed = tab.hasCrashed,
            isBlankNewTab = showBlankShieldDashboard,
            isLoading = tab.isLoading,
            isSecure = tab.isSecure,
            isPrivate = tab.isPrivate,
            isDesktopMode = tab.isDesktopMode,
            isProtected = isProtected,
            totalOnPage = totalOnPage,
            isBookmarked = isBookmarked,
            adStatus = adStatus,
            filterListState = filterListState,
            nightMask = lastAppliedNightMask
        )
        if (lastChromeBind == bindKey) {
            // Progress is the only thing that changes on most emissions — skip all other work.
            binding.progressBar.progress = tab.progress
            return
        }
        lastChromeBind = bindKey

        if (!binding.etOmnibox.hasFocus() && binding.etOmnibox.text?.toString() != tab.url) {
            isSyncingOmniboxText = true
            binding.etOmnibox.setText(tab.url)
            isSyncingOmniboxText = false
        }

        binding.btnBack.isEnabled = tab.canGoBack
        binding.btnBack.alpha = if (tab.canGoBack) 1.0f else 0.35f
        binding.btnForward.isEnabled = tab.canGoForward
        binding.btnForward.alpha = if (tab.canGoForward) 1.0f else 0.35f
        binding.btnMobileBack.isEnabled = tab.canGoBack
        binding.btnMobileBack.alpha = if (tab.canGoBack) 1.0f else 0.35f
        binding.btnMobileForward.isEnabled = tab.canGoForward
        binding.btnMobileForward.alpha = if (tab.canGoForward) 1.0f else 0.35f

        binding.tabCrashOverlay.visibility = if (tab.hasCrashed) View.VISIBLE else View.GONE

        binding.blankTabShieldOverlay.visibility = if (showBlankShieldDashboard) View.VISIBLE else View.GONE
        if (showBlankShieldDashboard) {
            shieldUiController.bindShieldImpactSection(binding.blankShieldImpactSection, adStatus)
            val dnsText = when {
                adStatus.secureDnsMode == SecureDnsMode.OFF -> "OS DNS"
                adStatus.isOhttpDnsActive -> "OHTTP (${adStatus.obliviousDnsPreset.shortLabel})"
                else -> adStatus.secureDnsProvider.label
            }
            val rulesText = if (filterListState.totalRuleCount > 0) {
                "${filterListState.totalRuleCount} filter rules"
            } else {
                "${filterListState.enabledCount} lists"
            }
            binding.tvBlankShieldStatus.text =
                "${if (adStatus.globalEnabled) "Active" else "Paused"} · $rulesText · ${adStatus.fingerprintingMode.label} FP · $dnsText"
        }

        val reloadRes = if (tab.isLoading) R.drawable.ic_close else R.drawable.ic_refresh
        val reloadLabel = getString(if (tab.isLoading) R.string.stop else R.string.reload)
        binding.btnReload.setImageResource(reloadRes)
        binding.btnReload.contentDescription = reloadLabel
        binding.btnReload.tooltipText = reloadLabel
        val themeCtx = currentThemeContext()
        val surfaceColor = ContextCompat.getColor(
            themeCtx,
            if (tab.isPrivate) R.color.dextop_private_surface else R.color.dextop_surface
        )
        binding.navToolbar.setBackgroundColor(surfaceColor)
        binding.mobileBottomBar.setBackgroundColor(surfaceColor)
        if (::sidebarUiController.isInitialized) {
            sidebarUiController.applyLiveTheme(themeCtx, tab.isPrivate)
        }
        @Suppress("DEPRECATION")
        window.navigationBarColor = surfaceColor
        applyViewportBackdropColor(resolveViewportBackdropColor())
        binding.progressBar.visibility = if (tab.isLoading) View.VISIBLE else View.GONE
        binding.progressBar.progress = tab.progress

        val isPlainHttp = tab.url.startsWith("http://", ignoreCase = true)
        binding.ivSecurityIcon.setImageResource(
            when {
                tab.isPrivate -> R.drawable.ic_incognito
                tab.isSecure -> R.drawable.ic_lock
                else -> R.drawable.ic_globe
            }
        )
        if (isPlainHttp) {
            binding.ivSecurityIcon.setColorFilter(
                ContextCompat.getColor(themeCtx, R.color.dextop_shield_paused)
            )
            binding.ivSecurityIcon.contentDescription = "Not secure (HTTP)"
        } else {
            binding.ivSecurityIcon.setColorFilter(
                ContextCompat.getColor(themeCtx, R.color.dextop_text_primary)
            )
            binding.ivSecurityIcon.contentDescription = when {
                tab.isPrivate -> "Private browsing"
                tab.isSecure -> "Connection is secure (HTTPS)"
                else -> "Site information"
            }
        }

        binding.btnDesktopToggle.setImageResource(
            if (tab.isDesktopMode) R.drawable.ic_desktop else R.drawable.ic_phone
        )
        updateDarkModeToggleButton(tab.url)

        binding.tvAdShieldCount.text = totalOnPage.toString()

        val shieldColor = ContextCompat.getColor(
            themeCtx,
            if (isProtected) R.color.dextop_shield_active else R.color.dextop_shield_paused
        )
        binding.tvAdShieldCount.setTextColor(shieldColor)
        binding.ivAdShieldIcon.setColorFilter(shieldColor)
        ViewCompat.setBackgroundTintList(
            binding.btnAdShield,
            ColorStateList.valueOf(
                ContextCompat.getColor(
                    themeCtx,
                    if (isProtected) R.color.dextop_shield_active_bg else R.color.dextop_shield_paused_bg
                )
            )
        )

        binding.btnBookmarkStar.setImageResource(
            if (isBookmarked) R.drawable.ic_star_filled else R.drawable.ic_star
        )
    }

    private var edgeSwipeStartX = 0f
    private var edgeSwipeStartY = 0f
    private var edgeSwipeActive = false

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (bottomOmniboxMode && ::app.isInitialized && app.repository.mobileEdgeSwipeBackEnabled) {
            val edgeZonePx = dpToPx(24).toFloat()
            val minSwipePx = dpToPx(72).toFloat()
            val w = binding.rootContainer.width.toFloat().coerceAtLeast(1f)
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    if (ev.rawX <= edgeZonePx || ev.rawX >= w - edgeZonePx) {
                        edgeSwipeStartX = ev.rawX
                        edgeSwipeStartY = ev.rawY
                        edgeSwipeActive = true
                    } else {
                        edgeSwipeActive = false
                    }
                }
                MotionEvent.ACTION_UP -> {
                    if (edgeSwipeActive) {
                        edgeSwipeActive = false
                        val dx = ev.rawX - edgeSwipeStartX
                        val dy = kotlin.math.abs(ev.rawY - edgeSwipeStartY)
                        if (kotlin.math.abs(dx) >= minSwipePx && kotlin.math.abs(dx) > dy * 1.5f) {
                            val active = tabManager.activeTab()
                            if (edgeSwipeStartX <= edgeZonePx && dx > 0 && active?.canGoBack == true) {
                                active.session.goBack()
                                return true
                            }
                            if (edgeSwipeStartX >= w - edgeZonePx && dx < 0 && active?.canGoForward == true) {
                                active.session.goForward()
                                return true
                            }
                        }
                    }
                }
                MotionEvent.ACTION_CANCEL -> edgeSwipeActive = false
            }
        }
        return super.dispatchTouchEvent(ev)
    }

    override fun dispatchGenericMotionEvent(ev: MotionEvent): Boolean {
        // Intercept mouse side buttons (BTN_SIDE / BTN_EXTRA -> BUTTON_BACK / BUTTON_FORWARD)
        // BEFORE they reach GeckoView so raw mouse button 3/4 cannot race with synthesized
        // KEYCODE_BACK / KEYCODE_FORWARD events or trigger double history traversal.
        val isPointerSrc = ev.isFromSource(android.view.InputDevice.SOURCE_MOUSE) ||
            ev.isFromSource(android.view.InputDevice.SOURCE_CLASS_POINTER)
        if (isPointerSrc &&
            (ev.actionMasked == MotionEvent.ACTION_BUTTON_PRESS ||
                ev.actionMasked == MotionEvent.ACTION_BUTTON_RELEASE)
        ) {
            val btn = ev.actionButton
            val dir = when (btn) {
                MotionEvent.BUTTON_BACK -> com.dextop.rust.tabs.HistoryNavDirection.BACK
                MotionEvent.BUTTON_FORWARD -> com.dextop.rust.tabs.HistoryNavDirection.FORWARD
                else -> null
            }
            if (dir != null) {
                val now = android.os.SystemClock.elapsedRealtime()
                lastMouseMotionNavAtMs = now
                lastMouseMotionNavDir = dir
                if (ev.actionMasked == MotionEvent.ACTION_BUTTON_PRESS) {
                    return handleMouseSideButtonNavigation(dir, "motion_press")
                }
                android.util.Log.d("DextopNav", "motion_release dir=$dir btn=$btn consumed=true")
                return true
            }
        }
        if (::sidebarUiController.isInitialized) {
            if (sidebarUiController.handleScrollEvent(ev)) {
                return true
            }
            sidebarUiController.handlePointerMotion(ev)
        }
        syncGeckoHoverBeforeScroll(ev)
        return super.dispatchGenericMotionEvent(ev)
    }

    /**
     * Ensures GeckoView's PanZoomController / WheelTransaction sees the latest cursor
     * coordinates before processing ACTION_SCROLL so multi-column web apps (e.g.
     * Standard Notes, Slack, Gmail) immediately scroll whichever pane is under the pointer.
     */
    private fun syncGeckoHoverBeforeScroll(ev: MotionEvent) {
        if (ev.actionMasked != MotionEvent.ACTION_SCROLL) return
        if (!ev.isFromSource(android.view.InputDevice.SOURCE_CLASS_POINTER)) return
        if (!::binding.isInitialized || binding.geckoView.visibility != View.VISIBLE) return
        val gv = binding.geckoView
        val loc = IntArray(2)
        gv.getLocationInWindow(loc)
        val localX = ev.x - loc[0]
        val localY = ev.y - loc[1]
        if (localX < 0f || localY < 0f || localX >= gv.width || localY >= gv.height) return

        val hasLast = !lastGeckoWheelX.isNaN() && !lastGeckoWheelY.isNaN()
        val moved = shouldSyncHoverBeforeWheel(
            hasLast = hasLast,
            lastX = lastGeckoWheelX,
            lastY = lastGeckoWheelY,
            x = ev.x,
            y = ev.y,
            thresholdPx = dpToPx(8).toFloat()
        )
        lastGeckoWheelX = ev.x
        lastGeckoWheelY = ev.y
        if (!moved) return

        val props = arrayOf(
            MotionEvent.PointerProperties().apply {
                id = 0
                toolType = MotionEvent.TOOL_TYPE_MOUSE
            }
        )
        val coords = arrayOf(
            MotionEvent.PointerCoords().apply {
                x = localX
                y = localY
                pressure = 0f
                size = 0f
            }
        )
        val hoverEv = MotionEvent.obtain(
            ev.downTime,
            ev.eventTime,
            MotionEvent.ACTION_HOVER_MOVE,
            1,
            props,
            coords,
            ev.metaState,
            ev.buttonState,
            1f,
            1f,
            ev.deviceId,
            0,
            android.view.InputDevice.SOURCE_MOUSE,
            0
        )
        try {
            gv.dispatchGenericMotionEvent(hoverEv)
        } finally {
            hoverEv.recycle()
        }
    }

    @android.annotation.SuppressLint("GestureBackNavigation")
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        // Mouse back/forward side buttons arrive as KEYCODE_BACK/FORWARD (sometimes
        // right after MotionEvent ACTION_BUTTON_PRESS, and on some DeX setups via a
        // synthetic non-SOURCE_MOUSE device right after BUTTON_BACK). Route both
        // halves through the unified coalescing gate so a single click executes
        // exactly one navigation and never closes the app.
        if ((event.action == KeyEvent.ACTION_DOWN || event.action == KeyEvent.ACTION_UP) &&
            (event.keyCode == KeyEvent.KEYCODE_BACK || event.keyCode == KeyEvent.KEYCODE_FORWARD)
        ) {
            val activeTab = if (::tabManager.isInitialized) tabManager.activeTab() else null
            val isMouseSrc = event.isFromSource(android.view.InputDevice.SOURCE_MOUSE)
            val isKeyUp = event.action == KeyEvent.ACTION_UP
            val dir = if (event.keyCode == KeyEvent.KEYCODE_BACK) {
                com.dextop.rust.tabs.HistoryNavDirection.BACK
            } else {
                com.dextop.rust.tabs.HistoryNavDirection.FORWARD
            }
            val now = android.os.SystemClock.elapsedRealtime()
            val pairedWithRecentMotion = lastMouseMotionNavDir == dir &&
                (now - lastMouseMotionNavAtMs) in 0L..450L

            val devName = runCatching { event.device?.name.orEmpty() }.getOrDefault("")
            android.util.Log.d(
                "DextopNav",
                "keyEvent act=${if (isKeyUp) "UP" else "DOWN"} key=${event.keyCode} src=0x${event.source.toString(16)} " +
                    "mouse=$isMouseSrc pairedMotion=$pairedWithRecentMotion rep=${event.repeatCount} dev=$devName"
            )

            if (pairedWithRecentMotion) {
                if (isKeyUp) return true
                return handleMouseSideButtonNavigation(dir, "key_paired_motion")
            }

            if (isMouseSrc) {
                val hasOverlayUi = omniboxSuggestionsPopup?.isShowing == true ||
                    binding.findBarContainer.visibility == View.VISIBLE || isFullscreen
                val decision = TabManager.resolveMouseBackForwardAction(
                    keyCode = event.keyCode,
                    isMouseSource = true,
                    repeatCount = event.repeatCount,
                    canGoBack = activeTab?.canGoBack == true,
                    canGoForward = activeTab?.canGoForward == true,
                    isLoading = activeTab?.isLoading == true,
                    hasOverlayUi = hasOverlayUi,
                    isKeyUp = isKeyUp
                )
                WebDebugLogger.log(
                    "MOUSE_NAV",
                    "action=${if (isKeyUp) "UP" else "DOWN"} key=${event.keyCode} " +
                        "mouse=true repeat=${event.repeatCount} dev=$devName " +
                        "decision=$decision canGoBack=${activeTab?.canGoBack} canGoForward=${activeTab?.canGoForward} " +
                        "loading=${activeTab?.isLoading} url=${TabManager.sanitizeNavUrlForLog(activeTab?.url, activeTab?.isPrivate == true)}",
                    force = true
                )
                return when (decision) {
                    MouseBackForwardAction.NAVIGATE_BACK -> handleMouseSideButtonNavigation(dir, "key_mouse")
                    MouseBackForwardAction.NAVIGATE_FORWARD -> handleMouseSideButtonNavigation(dir, "key_mouse")
                    MouseBackForwardAction.DISMISS_OVERLAY -> {
                        lastMouseNavAtMs = now
                        lastMouseNavDir = dir
                        when {
                            omniboxSuggestionsPopup?.isShowing == true -> dismissOmniboxSuggestions()
                            binding.findBarContainer.visibility == View.VISIBLE -> closeFindBar()
                            isFullscreen -> setFullscreen(false)
                        }
                        true
                    }
                    MouseBackForwardAction.CONSUME_NOOP -> true
                    MouseBackForwardAction.PASS_THROUGH -> false
                }
            }
        }
        if (event.action == KeyEvent.ACTION_DOWN) {
            val shortcut = ShortcutDispatcher.resolve(
                keyCode = event.keyCode,
                isCtrl = event.isCtrlPressed,
                isShift = event.isShiftPressed,
                isAlt = event.isAltPressed
            )
            val allowRepeat = shortcut == BrowserShortcut.NEXT_TAB ||
                shortcut == BrowserShortcut.PREV_TAB ||
                shortcut == BrowserShortcut.ZOOM_IN ||
                shortcut == BrowserShortcut.ZOOM_OUT
            if (shortcut != null && (event.repeatCount == 0 || allowRepeat) && handleShortcut(shortcut)) {
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun handleShortcut(shortcut: BrowserShortcut): Boolean {
        val active = tabManager.activeTab()
        when (shortcut) {
            BrowserShortcut.NEW_TAB -> {
                tabManager.openNewTab(
                    initialUrl = app.repository.homeUrl,
                    isPrivate = false,
                    desktopMode = defaultDesktopMode()
                )
                focusOmnibox()
            }
            BrowserShortcut.NEW_PRIVATE_TAB -> {
                tabManager.openNewTab(
                    initialUrl = app.repository.homeUrl,
                    isPrivate = true,
                    desktopMode = defaultDesktopMode()
                )
                focusOmnibox()
            }
            BrowserShortcut.REOPEN_CLOSED_TAB -> {
                tabManager.reopenLastClosedTab()
            }
            BrowserShortcut.CLOSE_TAB -> {
                if (active != null) {
                    closeTabWithUndo(active.id)
                }
            }
            BrowserShortcut.NEXT_TAB -> tabManager.selectNextTab()
            BrowserShortcut.PREV_TAB -> tabManager.selectPreviousTab()
            BrowserShortcut.FOCUS_OMNIBOX -> focusOmnibox()
            BrowserShortcut.RELOAD -> tabManager.reloadActiveTab(bypassCache = false)
            BrowserShortcut.HARD_RELOAD -> tabManager.reloadActiveTab(bypassCache = true)
            BrowserShortcut.FIND_IN_PAGE -> openFindBar()
            BrowserShortcut.BOOKMARK_PAGE -> toggleBookmarkForCurrentPage()
            BrowserShortcut.OPEN_HISTORY -> libraryUiController.showHistoryDialog()
            BrowserShortcut.OPEN_DOWNLOADS -> libraryUiController.showDownloadsDialog()
            BrowserShortcut.TOGGLE_BOOKMARKS_BAR -> {
                app.repository.showBookmarksBar = !app.repository.showBookmarksBar
                applyDexChromeLayout()
            }
            BrowserShortcut.TOGGLE_SIDEBAR_TABS -> {
                val eligible = ::dexState.isInitialized &&
                    (dexState.isSamsungDex || dexState.isDeskUiMode || isInCaptionBarMode)
                if (eligible) {
                    sidebarUiController.toggleFromShortcutOrButton()
                } else {
                    Toast.makeText(this, "Sidebar tabs are available in Samsung DeX mode", Toast.LENGTH_SHORT).show()
                }
            }
            BrowserShortcut.BACK -> if (active?.canGoBack == true) tabManager.navigateBack("shortcut_back")
            BrowserShortcut.FORWARD -> if (active?.canGoForward == true) tabManager.navigateForward("shortcut_fwd")
            BrowserShortcut.ZOOM_IN -> adjustZoom(0.1f)
            BrowserShortcut.ZOOM_OUT -> adjustZoom(-0.1f)
            BrowserShortcut.ZOOM_RESET -> resetZoom()
            BrowserShortcut.TOGGLE_FULLSCREEN -> setFullscreen(!isFullscreen)
            BrowserShortcut.SEARCH_TABS -> showSearchTabsDialog()
            BrowserShortcut.COMMAND_PALETTE -> showCommandPalette()
            BrowserShortcut.TOGGLE_SPLIT_VIEW -> {
                val eligible = ::dexState.isInitialized &&
                    (dexState.isSamsungDex || dexState.isDeskUiMode || isInCaptionBarMode || dexState.isWideViewport)
                if (eligible) {
                    splitViewController.toggle()
                } else {
                    Toast.makeText(this, "Split View is available in Samsung DeX / wide mode", Toast.LENGTH_SHORT).show()
                }
            }
            BrowserShortcut.LINK_HINTS -> {
                app.adblockManager.sendToggleLinkHints()
                Toast.makeText(this, "Link hints toggled (Esc to cancel)", Toast.LENGTH_SHORT).show()
            }
            BrowserShortcut.NEW_WINDOW -> openNewDexWindow()
            BrowserShortcut.TOGGLE_DESKTOP_MODE -> dexUiController.toggleDesktopModeFromUi()
            BrowserShortcut.GO_HOME -> tabManager.loadInActiveTab(app.repository.homeUrl)
            BrowserShortcut.ESCAPE -> {
                when {
                    omniboxSuggestionsPopup?.isShowing == true -> dismissOmniboxSuggestions()
                    binding.findBarContainer.visibility == View.VISIBLE -> closeFindBar()
                    isFullscreen -> setFullscreen(false)
                    binding.etOmnibox.hasFocus() -> blurOmnibox()
                    active?.isLoading == true -> active.session.stop()
                    else -> return false
                }
            }
            BrowserShortcut.SWITCH_TAB_1 -> tabManager.selectTabByIndex(0)
            BrowserShortcut.SWITCH_TAB_2 -> tabManager.selectTabByIndex(1)
            BrowserShortcut.SWITCH_TAB_3 -> tabManager.selectTabByIndex(2)
            BrowserShortcut.SWITCH_TAB_4 -> tabManager.selectTabByIndex(3)
            BrowserShortcut.SWITCH_TAB_5 -> tabManager.selectTabByIndex(4)
            BrowserShortcut.SWITCH_TAB_6 -> tabManager.selectTabByIndex(5)
            BrowserShortcut.SWITCH_TAB_7 -> tabManager.selectTabByIndex(6)
            BrowserShortcut.SWITCH_TAB_8 -> tabManager.selectTabByIndex(7)
            BrowserShortcut.SWITCH_TAB_LAST -> {
                val last = tabManager.tabs.value.lastIndex
                if (last >= 0) tabManager.selectTabByIndex(last)
            }
        }
        return true
    }

    private fun focusOmnibox() {
        binding.etOmnibox.requestFocus()
        binding.etOmnibox.selectAll()
        showKeyboard(binding.etOmnibox)
        refreshOmniboxSuggestions("")
    }

    private fun blurOmnibox() {
        dismissOmniboxSuggestions()
        binding.etOmnibox.clearFocus()
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(binding.etOmnibox.windowToken, 0)
        tabManager.activeTab()?.let {
            isSyncingOmniboxText = true
            binding.etOmnibox.setText(it.url)
            isSyncingOmniboxText = false
        }
        binding.geckoView.requestFocus()
    }

    private fun setupOmniboxSuggestions() {
        val adapter = OmniboxSuggestionAdapter { suggestion ->
            tabManager.loadInActiveTab(suggestion.url)
            blurOmnibox()
        }
        omniboxSuggestionsAdapter = adapter

        // Keep the popup glued to the omnibox while the keyboard is
        // animating in/out (window insets move the bottom bar every
        // frame), on rotation, and on bottom-bar height changes. The
        // anchor is the same view in both top and bottom slots (it is
        // reparented, not recreated), so one registration covers both.
        // Positioning the popup does not re-layout the anchor, so this
        // cannot recurse.
        binding.omniboxContainer.addOnLayoutChangeListener(
            object : View.OnLayoutChangeListener {
                override fun onLayoutChange(
                    v: View,
                    left: Int,
                    top: Int,
                    right: Int,
                    bottom: Int,
                    oldLeft: Int,
                    oldTop: Int,
                    oldRight: Int,
                    oldBottom: Int,
                ) {
                    if (omniboxSuggestionsPopup?.isShowing == true && binding.etOmnibox.hasFocus()) {
                        positionOmniboxSuggestionsPopup()
                    }
                }
            }
        )

        binding.etOmnibox.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                if (isSyncingOmniboxText || !binding.etOmnibox.hasFocus()) return
                // Clear stale highlighted suggestion immediately so quick Enter navigates to typed text.
                omniboxSuggestionsAdapter?.clearSelection()
                val query = s?.toString().orEmpty()
                omniboxDebounceJob?.cancel()
                omniboxDebounceJob = lifecycleScope.launch {
                    delay(90L)
                    refreshOmniboxSuggestions(query)
                }
            }
        })

        binding.etOmnibox.setOnFocusChangeListener { _, hasFocus ->
            if (hasFocus) {
                refreshOmniboxSuggestions(binding.etOmnibox.text?.toString().orEmpty())
            } else {
                dismissOmniboxSuggestions()
            }
        }

        binding.etOmnibox.setOnClickListener {
            if (binding.etOmnibox.hasFocus() && omniboxSuggestionsPopup?.isShowing != true) {
                refreshOmniboxSuggestions(binding.etOmnibox.text?.toString().orEmpty())
            }
        }

        binding.etOmnibox.setOnKeyListener { _, keyCode, event ->
            if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
            if (omniboxSuggestionsPopup?.isShowing != true) return@setOnKeyListener false
            when (keyCode) {
                KeyEvent.KEYCODE_DPAD_DOWN -> {
                    val chosen = omniboxSuggestionsAdapter?.moveSelection(1)
                    if (chosen != null) {
                        isSyncingOmniboxText = true
                        binding.etOmnibox.setText(chosen.url)
                        binding.etOmnibox.setSelection(chosen.url.length)
                        isSyncingOmniboxText = false
                    }
                    true
                }
                KeyEvent.KEYCODE_DPAD_UP -> {
                    val chosen = omniboxSuggestionsAdapter?.moveSelection(-1)
                    if (chosen != null) {
                        isSyncingOmniboxText = true
                        binding.etOmnibox.setText(chosen.url)
                        binding.etOmnibox.setSelection(chosen.url.length)
                        isSyncingOmniboxText = false
                    }
                    true
                }
                else -> false
            }
        }

        binding.etOmnibox.setOnEditorActionListener { _, actionId, event ->
            if (actionId == EditorInfo.IME_ACTION_GO ||
                actionId == EditorInfo.IME_ACTION_DONE ||
                (event != null && event.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)
            ) {
                val highlighted = omniboxSuggestionsAdapter?.currentSelected()
                val target = highlighted?.url ?: binding.etOmnibox.text?.toString().orEmpty()
                tabManager.loadInActiveTab(target)
                blurOmnibox()
                true
            } else {
                false
            }
        }
    }

    private var omniboxSuggestionsRequestSeq = 0L

    private fun refreshOmniboxSuggestions(query: String) {
        if (!binding.etOmnibox.hasFocus()) return
        val seq = ++omniboxSuggestionsRequestSeq
        val openTabPairs = tabManager.tabs.value
            .filterNot { it.isPrivate || it.url.isBlank() }
            .map { it.title to it.url }
        val historySnapshot = app.repository.history.value
        val bookmarksSnapshot = app.repository.bookmarks.value
        // Suggestion building scans/sorts history+bookmarks; keep it off the main thread
        // (the 90 ms debounce already bounds how often this runs per keystroke burst).
        lifecycleScope.launch(Dispatchers.Default) {
            val suggestions = UrlResolver.buildAddressSuggestions(
                rawQuery = query,
                history = historySnapshot,
                bookmarks = bookmarksSnapshot,
                openTabs = openTabPairs,
                maxResults = 8
            )
            withContext(Dispatchers.Main) {
                if (seq != omniboxSuggestionsRequestSeq || !binding.etOmnibox.hasFocus()) {
                    return@withContext
                }
                applyOmniboxSuggestions(suggestions)
            }
        }
    }

    private fun applyOmniboxSuggestions(suggestions: List<com.dextop.rust.data.OmniboxSuggestion>) {
        if (suggestions.isEmpty()) {
            dismissOmniboxSuggestions()
            return
        }
        val adapter = omniboxSuggestionsAdapter ?: return
        adapter.submit(suggestions)

        val anchor = binding.omniboxContainer
        if (anchor.width <= 0) return

        val popup = omniboxSuggestionsPopup ?: run {
            val popupBinding = PopupOmniboxSuggestionsBinding.inflate(LayoutInflater.from(currentThemeContext()))
            popupBinding.rvOmniboxSuggestions.layoutManager = LinearLayoutManager(this)
            popupBinding.rvOmniboxSuggestions.adapter = adapter
            PopupWindow(
                popupBinding.root,
                maxOf(anchor.width, dpToPx(360)),
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
                false
            ).apply {
                isOutsideTouchable = true
                inputMethodMode = PopupWindow.INPUT_METHOD_NEEDED
                elevation = dpToPx(8).toFloat()
            }.also { omniboxSuggestionsPopup = it }
        }
        positionOmniboxSuggestionsPopup()
    }

    /**
     * (Re)positions the suggestions popup against the omnibox anchor.
     *
     * Called on every suggestion refresh AND whenever the anchor moves
     * (see the layout listener in [setupOmniboxSuggestions]): the first
     * tap computes suggestions in milliseconds, long before the IME
     * animation settles, and the window insets keep moving the bottom
     * bar up while the keyboard slides in. Without repositioning, the
     * popup stayed at its pre-keyboard coordinates and covered the
     * omnibox until the next keystroke (e.g. backspace) refreshed it.
     */
    private fun positionOmniboxSuggestionsPopup() {
        val popup = omniboxSuggestionsPopup ?: return
        val anchor = binding.omniboxContainer
        if (anchor.width <= 0) return
        val screenWidth = resources.displayMetrics.widthPixels
        val popupWidth = if (bottomOmniboxMode) screenWidth else maxOf(anchor.width, dpToPx(320))
        if (bottomOmniboxMode) {
            // Omnibox sits at the screen bottom: show suggestions full-width ABOVE
            // it so they never cover the typed text or slip under the status bar.
            val content = popup.contentView
            val location = IntArray(2)
            anchor.getLocationOnScreen(location)
            val maxHeight = bottomPopupMaxHeight(
                anchorTopPx = location[1],
                screenHeightPx = resources.displayMetrics.heightPixels,
                topInsetPx = chromeTopInsetPx,
                gapPx = dpToPx(8),
                minHeightPx = dpToPx(120),
            )
            content.measure(
                android.view.View.MeasureSpec.makeMeasureSpec(
                    popupWidth,
                    android.view.View.MeasureSpec.EXACTLY,
                ),
                android.view.View.MeasureSpec.makeMeasureSpec(
                    maxHeight,
                    android.view.View.MeasureSpec.AT_MOST,
                ),
            )
            val popupHeight = minOf(content.measuredHeight, maxHeight)
            val x = 0
            val y = bottomPopupY(
                anchorTopPx = location[1],
                contentHeightPx = popupHeight,
                gapPx = dpToPx(6),
                topInsetPx = chromeTopInsetPx,
            )
            popup.width = popupWidth
            popup.height = popupHeight
            if (!popup.isShowing) {
                popup.showAtLocation(
                    anchor,
                    android.view.Gravity.TOP or android.view.Gravity.START,
                    x,
                    y,
                )
            } else {
                popup.update(x, y, popupWidth, popupHeight)
            }
        } else if (!popup.isShowing) {
            popup.width = popupWidth
            popup.showAsDropDown(anchor, 0, dpToPx(4))
        } else {
            popup.update(anchor, 0, dpToPx(4), popupWidth, android.view.ViewGroup.LayoutParams.WRAP_CONTENT)
        }
    }

    private fun dismissOmniboxSuggestions() {
        omniboxSuggestionsPopup?.let {
            if (it.isShowing) {
                runCatching { it.dismiss() }
            }
        }
    }

    private fun showKeyboard(view: View) {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.showSoftInput(view, InputMethodManager.SHOW_IMPLICIT)
    }

    private fun adjustZoom(delta: Float) {
        currentZoomFactor = (currentZoomFactor + delta).coerceIn(0.5f, 2.0f)
        app.geckoRuntime.settings.fontSizeFactor = currentZoomFactor
        syncZoomBadgeFromRuntime()
    }

    private fun resetZoom() {
        currentZoomFactor = 1.0f
        app.geckoRuntime.settings.fontSizeFactor = 1.0f
        syncZoomBadgeFromRuntime()
    }

    private fun syncZoomBadgeFromRuntime() {
        currentZoomFactor = app.geckoRuntime.settings.fontSizeFactor.coerceIn(0.5f, 2.0f)
        val pct = (currentZoomFactor * 100f).roundToInt()
        binding.btnZoomBadge.text = "$pct%"
        binding.btnZoomBadge.visibility = if (pct == 100) View.GONE else View.VISIBLE
    }

    private fun updateDarkModeToggleButton(url: String) {
        if (!::binding.isInitialized) return
        val host = AdblockRuleMatcher.normalizeHost(url)
        val override = app.repository.getSiteDarkOverride(url)
        val reported = host?.let { app.adblockManager.siteDarkStates.value[it] }
        val policy = app.adblockManager.status.value.globalDarkModePolicy
        val sysDark = app.adblockManager.systemIsDark

        val effectiveState = when {
            override == SiteDarkOverride.OFF -> "USER_OFF"
            override == SiteDarkOverride.ON -> "FORCE_DARK_ACTIVE"
            reported != null -> reported.state
            policy == GlobalDarkModePolicy.ALWAYS_ON -> "FORCE_DARK_ACTIVE"
            policy == GlobalDarkModePolicy.AUTO && sysDark -> "FORCE_DARK_ACTIVE"
            else -> "AUTO_OFF"
        }

        val (iconRes, tintRes, tip) = when (effectiveState) {
            "FORCE_DARK_ACTIVE" -> Triple(
                R.drawable.ic_dark_mode_on,
                R.color.dextop_accent,
                "Smart Dark: ON (tap to disable for site, hold for options)"
            )
            "NATIVE_DARK" -> Triple(
                R.drawable.ic_dark_mode_auto,
                R.color.dextop_shield_active,
                "Native dark site detected (auto-off, hold for options)"
            )
            "USER_OFF" -> Triple(
                R.drawable.ic_dark_mode_off,
                R.color.dextop_text_secondary,
                "Smart Dark: OFF for this site (tap to enable)"
            )
            else -> Triple(
                R.drawable.ic_dark_mode_auto,
                R.color.dextop_text_secondary,
                "Smart Dark: Auto (tap to force dark, hold for options)"
            )
        }
        binding.btnDarkModeToggle.setImageResource(iconRes)
        binding.btnDarkModeToggle.imageTintList =
            ColorStateList.valueOf(ContextCompat.getColor(currentThemeContext(), tintRes))
        binding.btnDarkModeToggle.tooltipText = tip
        binding.btnDarkModeToggle.contentDescription = tip
        binding.btnDarkModeToggle.isEnabled = host != null
        binding.btnDarkModeToggle.alpha = if (host != null) 1f else 0.45f
    }

    private fun toggleSmartDarkForActiveTab() {
        val url = tabManager.activeTab()?.url.orEmpty()
        val host = AdblockRuleMatcher.normalizeHost(url)
        if (host == null) {
            Toast.makeText(this, "Open a web page first", Toast.LENGTH_SHORT).show()
            return
        }
        val override = app.repository.getSiteDarkOverride(url)
        val reported = app.adblockManager.siteDarkStates.value[host]
        val policy = app.adblockManager.status.value.globalDarkModePolicy
        val sysDark = app.adblockManager.systemIsDark

        if (override == SiteDarkOverride.AUTO && reported?.state == "NATIVE_DARK") {
            Toast.makeText(this, "$host already uses a native dark theme", Toast.LENGTH_SHORT).show()
            return
        }

        val currentlyForcedOn = when {
            override == SiteDarkOverride.ON -> true
            override == SiteDarkOverride.OFF -> false
            reported != null -> reported.state == "FORCE_DARK_ACTIVE"
            else -> policy == GlobalDarkModePolicy.ALWAYS_ON || (policy == GlobalDarkModePolicy.AUTO && sysDark)
        }
        val next = if (currentlyForcedOn) SiteDarkOverride.OFF else SiteDarkOverride.ON
        app.repository.setSiteDarkOverride(url, next)
        app.adblockManager.updateDarkModeOverrides(
            app.repository.darkModeOverrides.value.mapValues { it.value.name }
        )
        updateDarkModeToggleButton(url)
        Toast.makeText(
            this,
            if (next == SiteDarkOverride.ON) "Smart Dark enabled for $host" else "Smart Dark disabled for $host",
            Toast.LENGTH_SHORT
        ).show()
    }

    private fun showSiteDarkModeDialog(url: String, onUpdated: (() -> Unit)? = null) {
        val host = AdblockRuleMatcher.normalizeHost(url)
        if (host == null) {
            Toast.makeText(this, "Open a web page first", Toast.LENGTH_SHORT).show()
            return
        }
        val options = SiteDarkOverride.entries
        val labels = arrayOf(
            "Auto (Smart: Phone + Site Theme)",
            "Force Dark on $host",
            "Off on $host"
        )
        val currentIdx = options.indexOf(app.repository.getSiteDarkOverride(url)).coerceAtLeast(0)
        MaterialAlertDialogBuilder(this)
            .setTitle("Dark Mode — $host")
            .setSingleChoiceItems(labels, currentIdx) { dlg, which ->
                val chosen = options[which]
                app.repository.setSiteDarkOverride(url, chosen)
                app.adblockManager.updateDarkModeOverrides(
                    app.repository.darkModeOverrides.value.mapValues { it.value.name }
                )
                updateDarkModeToggleButton(url)
                onUpdated?.invoke()
                dlg.dismiss()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showSiteDesktopOverrideDialog(host: String) {
        val current = app.repository.getSiteDesktopOverride(host)
        val labels = arrayOf(
            "Use Default (Phone / DeX)",
            "Always Desktop for $host",
            "Always Mobile for $host"
        )
        val checkedIdx = when (current) {
            null -> 0
            true -> 1
            false -> 2
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("Site View Override")
            .setSingleChoiceItems(labels, checkedIdx) { dialog, which ->
                val target: Boolean? = when (which) {
                    1 -> true
                    2 -> false
                    else -> null
                }
                val resolved = tabManager.applySiteDesktopOverrideForActiveTab(
                    overrideDesktop = target,
                    isDesktopEnv = isCurrentDesktopEnv()
                )
                dialog.dismiss()
                if (resolved != null) {
                    val msg = when (target) {
                        true -> "$host locked to Desktop"
                        false -> "$host locked to Mobile"
                        null -> "$host reset to Default"
                    }
                    Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun renderSpeedDialTiles(bookmarks: List<com.dextop.rust.data.BookmarkItem>) {
        val container = binding.speedDialContainer
        container.removeAllViews()
        val top = bookmarks.take(6)
        binding.speedDialScroll.visibility = if (top.isEmpty()) View.GONE else View.VISIBLE
        val marginEnd = dpToPx(8)
        val themeCtx = currentThemeContext()
        val chipTextColor = ContextCompat.getColor(themeCtx, R.color.dextop_text_primary)
        val chipStrokeColor = ContextCompat.getColor(themeCtx, R.color.dextop_divider)
        val chipRippleColor = ContextCompat.getColor(themeCtx, R.color.dextop_ripple)
        top.forEach { bm ->
            val chip = com.google.android.material.button.MaterialButton(
                themeCtx,
                null,
                com.google.android.material.R.attr.materialButtonOutlinedStyle
            ).apply {
                text = bm.title.ifBlank { UrlResolver.displayHost(bm.url).ifBlank { "Site" } }.take(16)
                isAllCaps = false
                textSize = 12f
                setTextColor(chipTextColor)
                strokeColor = ColorStateList.valueOf(chipStrokeColor)
                rippleColor = ColorStateList.valueOf(chipRippleColor)
                minHeight = dpToPx(40)
                setPadding(dpToPx(12), dpToPx(4), dpToPx(12), dpToPx(4))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { setMarginEnd(marginEnd) }
                setOnClickListener { tabManager.loadInActiveTab(bm.url) }
            }
            container.addView(chip)
        }
    }

    private fun copyCleanCurrentUrl() {
        val raw = tabManager.activeTab()?.url?.trim().orEmpty()
        if (raw.isBlank() || raw.startsWith("about:")) {
            Toast.makeText(this, "No web URL to copy", Toast.LENGTH_SHORT).show()
            return
        }
        val clean = UrlResolver.stripTrackingParams(raw)
        copyToClipboard("Clean URL", clean)
        val msg = if (clean != raw) "Copied clean URL (tracking params removed)" else "Copied clean URL"
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    private fun translateCurrentPage() {
        val raw = tabManager.activeTab()?.url?.trim().orEmpty()
        if (!raw.startsWith("http://", ignoreCase = true) && !raw.startsWith("https://", ignoreCase = true)) {
            Toast.makeText(this, "Open an HTTP/HTTPS page to translate", Toast.LENGTH_SHORT).show()
            return
        }
        val targetLang = java.util.Locale.getDefault().language.ifBlank { "en" }
        val encoded = runCatching { java.net.URLEncoder.encode(raw, "UTF-8") }.getOrDefault(raw)
        val translateUrl = "https://translate.google.com/translate?sl=auto&tl=$targetLang&u=$encoded"
        val active = tabManager.activeTab()
        tabManager.openNewTab(
            initialUrl = translateUrl,
            isPrivate = active?.isPrivate ?: false,
            desktopMode = active?.isDesktopMode ?: defaultDesktopMode(),
            select = true,
            openAdjacent = true
        )
    }

    private fun showQrShareDialog(rawUrl: String) {
        val cleanUrl = UrlResolver.stripTrackingParams(rawUrl.trim())
        if (cleanUrl.isBlank() || cleanUrl.startsWith("about:")) {
            Toast.makeText(this, "Open a web page to generate a QR code", Toast.LENGTH_SHORT).show()
            return
        }
        val qrBinding = DialogQrShareBinding.inflate(LayoutInflater.from(currentThemeContext()))
        qrBinding.tvQrUrl.text = cleanUrl
        val packed = if (RustCore.available) {
            RustCore.callBinaryOrNull("qr.encode", JSONObject().put("text", cleanUrl))
        } else null
        if (packed != null && packed.size > 1) {
            val size = packed[0].toInt() and 0xFF
            val quiet = 4
            val total = size + quiet * 2
            val scale = (720 / total).coerceAtLeast(4)
            val pxSize = total * scale
            val bitmap = Bitmap.createBitmap(pxSize, pxSize, Bitmap.Config.ARGB_8888)
            val canvas = android.graphics.Canvas(bitmap)
            canvas.drawColor(android.graphics.Color.WHITE)
            val paint = android.graphics.Paint().apply {
                color = android.graphics.Color.BLACK
                style = android.graphics.Paint.Style.FILL
            }
            for (r in 0 until size) {
                for (c in 0 until size) {
                    val bitIdx = r * size + c
                    val byteIdx = 1 + (bitIdx shr 3)
                    val bitPos = 7 - (bitIdx and 7)
                    val dark = byteIdx < packed.size && (((packed[byteIdx].toInt() and 0xFF) shr bitPos) and 1) == 1
                    if (dark) {
                        val left = (c + quiet) * scale.toFloat()
                        val top = (r + quiet) * scale.toFloat()
                        canvas.drawRect(left, top, left + scale, top + scale, paint)
                    }
                }
            }
            qrBinding.ivQrCode.setImageBitmap(bitmap)
        } else {
            qrBinding.ivQrCode.visibility = View.GONE
            qrBinding.tvQrError.visibility = View.VISIBLE
            qrBinding.tvQrError.text = "URL is too long for a compact QR code (max 192 UTF-8 bytes)."
        }
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle("Share as QR Code")
            .setView(qrBinding.root)
            .setNeutralButton("Copy Clean Link") { _, _ ->
                copyToClipboard("Clean URL", cleanUrl)
            }
            .setPositiveButton("Close", null)
            .show()
        ResponsiveDialog.apply(dialog)
    }

    private fun showReaderModeDialog() {
        val tab = tabManager.activeTab() ?: return
        val url = tab.url.trim()
        if (!url.startsWith("http://", ignoreCase = true) && !url.startsWith("https://", ignoreCase = true)) {
            Toast.makeText(this, "Open an article page to use Reader Mode", Toast.LENGTH_SHORT).show()
            return
        }
        Toast.makeText(this, "Extracting article…", Toast.LENGTH_SHORT).show()
        lifecycleScope.launch {
            val res = app.adblockManager.extractReaderArticle(url)
            if (isFinishing || isDestroyed) return@launch
            if (!res.optBoolean("ok", false)) {
                Toast.makeText(
                    this@BrowserActivity,
                    res.optString("error", "Could not extract article text"),
                    Toast.LENGTH_LONG
                ).show()
                return@launch
            }
            val title = res.optString("title", tab.title).ifBlank { tab.title }
            val byline = res.optString("byline", "")
            val estMinutes = res.optInt("estMinutes", 1).coerceAtLeast(1)
            val bodyText = res.optString("text", "")

            val rBinding = DialogReaderModeBinding.inflate(LayoutInflater.from(currentThemeContext()))
            rBinding.tvReaderTitle.text = title
            rBinding.tvReaderMeta.text = buildString {
                if (byline.isNotBlank()) append(byline).append(" · ")
                append("~$estMinutes min read · ").append(UrlResolver.displayHost(url))
            }
            rBinding.tvReaderBody.text = bodyText

            var fontSizeSp = 16f
            var useSerif = true
            fun applyTheme(bg: Int, fg: Int, sub: Int) {
                rBinding.readerRoot.setBackgroundColor(bg)
                rBinding.readerScrollView.setBackgroundColor(bg)
                rBinding.tvReaderTitle.setTextColor(fg)
                rBinding.tvReaderBody.setTextColor(fg)
                rBinding.tvReaderMeta.setTextColor(sub)
            }
            fun applyTypography() {
                rBinding.tvReaderBody.textSize = fontSizeSp
                rBinding.tvReaderBody.typeface = if (useSerif) android.graphics.Typeface.SERIF else android.graphics.Typeface.SANS_SERIF
                rBinding.btnReaderFontToggle.text = if (useSerif) "Serif" else "Sans"
            }
            applyTypography()

            rBinding.btnReaderThemeLight.setOnClickListener {
                applyTheme(android.graphics.Color.parseColor("#FFFFFF"), android.graphics.Color.parseColor("#1A1A1A"), android.graphics.Color.parseColor("#555555"))
            }
            rBinding.btnReaderThemeSepia.setOnClickListener {
                applyTheme(android.graphics.Color.parseColor("#F4ECD8"), android.graphics.Color.parseColor("#3B2F2F"), android.graphics.Color.parseColor("#6E5A4F"))
            }
            rBinding.btnReaderThemeDark.setOnClickListener {
                applyTheme(android.graphics.Color.parseColor("#18202C"), android.graphics.Color.parseColor("#E6EAF0"), android.graphics.Color.parseColor("#94A3B8"))
            }
            rBinding.btnReaderThemeOled.setOnClickListener {
                applyTheme(android.graphics.Color.BLACK, android.graphics.Color.parseColor("#E5E7EB"), android.graphics.Color.parseColor("#9CA3AF"))
            }
            rBinding.btnReaderFontToggle.setOnClickListener {
                useSerif = !useSerif
                applyTypography()
            }
            rBinding.btnReaderFontDown.setOnClickListener {
                fontSizeSp = (fontSizeSp - 1.5f).coerceAtLeast(12f)
                applyTypography()
            }
            rBinding.btnReaderFontUp.setOnClickListener {
                fontSizeSp = (fontSizeSp + 1.5f).coerceAtMost(28f)
                applyTypography()
            }

            val dlg = MaterialAlertDialogBuilder(this@BrowserActivity)
                .setView(rBinding.root)
                .setNegativeButton("Save to Reading List") { _, _ ->
                    val added = app.repository.addToReadingList(title, url, estMinutes)
                    Toast.makeText(
                        this@BrowserActivity,
                        if (added) "Saved to Reading List" else "Already in Reading List",
                        Toast.LENGTH_SHORT
                    ).show()
                }
                .setNeutralButton("Copy Text") { _, _ ->
                    copyToClipboard(title, "$title\n\n$bodyText")
                }
                .setPositiveButton("Close", null)
                .show()
            ResponsiveDialog.apply(dlg)
        }
    }

    private fun showVideoSpeedDialog() {
        val tab = tabManager.activeTab() ?: return
        val speeds = doubleArrayOf(0.5, 0.75, 1.0, 1.25, 1.5, 1.75, 2.0, 2.5, 3.0)
        val labels = speeds.map { "${it}×" }.toTypedArray()
        MaterialAlertDialogBuilder(this)
            .setTitle("Video Playback Speed")
            .setItems(labels) { _, which ->
                val speed = speeds[which]
                lifecycleScope.launch {
                    val res = app.adblockManager.setVideoPlaybackSpeed(tab.url, speed)
                    val count = res.optInt("count", 0)
                    Toast.makeText(
                        this@BrowserActivity,
                        if (count > 0) "Set $count video(s) to ${speed}×" else "No <video> element found on this page",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showPageSecurityDialog() {
        val tab = tabManager.activeTab() ?: return
        val isInternal = tab.url.startsWith("about:", ignoreCase = true) ||
            tab.url.startsWith("moz-extension://", ignoreCase = true)
        val connectionLine = when {
            isInternal -> "Internal Browser Page"
            tab.isSecure -> "Connection is secure (HTTPS / TLS)"
            else -> "Not secure (Plain HTTP / Unencrypted)"
        }
        val normalizedHost = AdblockRuleMatcher.normalizeHost(tab.url)
        val host = tab.securityHost.ifBlank { normalizedHost ?: "—" }
        val status = app.adblockManager.status.value
        val stats = app.adblockManager.statsForUrl(tab.url)
        val blockedCount = maxOf(stats.count, tab.nativeBlockedCount)
        val rules = app.repository.listSitePermissionsForUrl(tab.url)

        val infoBinding = DialogSiteInfoBinding.inflate(LayoutInflater.from(currentThemeContext()))
        infoBinding.tvSiteInfoTitle.text = connectionLine
        infoBinding.tvSiteInfoHost.text = host
        infoBinding.ivSiteInfoStatusIcon.setImageResource(
            when {
                tab.isPrivate -> R.drawable.ic_incognito
                tab.isSecure -> R.drawable.ic_lock
                else -> R.drawable.ic_globe
            }
        )
        val iconColor = when {
            isInternal -> R.color.dextop_text_secondary
            tab.isSecure -> R.color.dextop_shield_active
            else -> R.color.dextop_shield_paused
        }
        infoBinding.ivSiteInfoStatusIcon.imageTintList =
            ColorStateList.valueOf(ContextCompat.getColor(this, iconColor))

        infoBinding.tvSiteInfoMeta.text = buildString {
            if (tab.securityOrigin.isNotBlank()) append("Origin: ${tab.securityOrigin}\n")
            append("HTTPS-Only: ${status.httpsOnlyMode.shortLabel}")
            append(" · Blocked: $blockedCount on page")
            if (tab.isPrivate) append("\nPrivate tab (isolated session)")
        }

        infoBinding.switchSiteInfoAdShield.isEnabled = normalizedHost != null
        infoBinding.switchSiteInfoAdShield.isChecked = app.adblockManager.isProtectedForUrl(tab.url)
        infoBinding.btnSiteInfoDarkMode.isEnabled = normalizedHost != null
        fun updateSiteDarkLabel() {
            val ov = app.repository.getSiteDarkOverride(tab.url)
            val status = normalizedHost?.let { app.adblockManager.siteDarkStates.value[it] }
            val extra = if (ov == SiteDarkOverride.AUTO && status?.state == "NATIVE_DARK") " · Native Dark" else ""
            infoBinding.btnSiteInfoDarkMode.text = "Dark Mode: ${ov.label}$extra"
        }
        updateSiteDarkLabel()

        fun updateViewModeLabel() {
            val ov = app.repository.getSiteDesktopOverride(tab.url)
            infoBinding.btnSiteInfoDesktopOverride.text = when (ov) {
                true -> "View Mode: Always Desktop"
                false -> "View Mode: Always Mobile"
                null -> "View Mode: Default (${if (tab.isDesktopMode) "Desktop" else "Mobile"})"
            }
        }
        updateViewModeLabel()

        infoBinding.tvSiteInfoPermissions.text = if (rules.isEmpty()) {
            "No custom site permissions saved."
        } else {
            rules.joinToString("\n") { "• ${it.permissionKey}: ${if (it.allow) "Allow" else "Block"}" }
        }

        var reloadNeeded = false
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle("Site Info & Permissions")
            .setView(infoBinding.root)
            .setNegativeButton("AdShield") { _, _ -> shieldUiController.showAdShieldDialog() }
            .setPositiveButton("Close", null)
            .setOnDismissListener {
                if (reloadNeeded) {
                    tab.session.reload(GeckoSession.LOAD_FLAGS_BYPASS_CACHE)
                }
            }
            .show()
        ResponsiveDialog.apply(dialog)

        infoBinding.switchSiteInfoAdShield.setOnCheckedChangeListener { _, _ ->
            app.adblockManager.toggleSiteAllowlist(tab.url)
            tabManager.refreshTrackingProtectionForUrl(tab.url)
            reloadNeeded = true
        }
        infoBinding.btnSiteInfoDarkMode.setOnClickListener {
            showSiteDarkModeDialog(tab.url) {
                updateSiteDarkLabel()
            }
        }
        infoBinding.btnSiteInfoDesktopOverride.setOnClickListener {
            normalizedHost?.let { h ->
                dialog.dismiss()
                showSiteDesktopOverrideDialog(h)
            }
        }
        infoBinding.btnSiteInfoZapElement.setOnClickListener {
            dialog.dismiss()
            app.adblockManager.sendStartZapper()
            Toast.makeText(
                this,
                if (tab.isPrivate) "Zapper active (session only in Private tab)" else "Tap an element to hide it",
                Toast.LENGTH_SHORT
            ).show()
        }
        infoBinding.btnSiteInfoTweaks.setOnClickListener {
            if (normalizedHost != null) {
                dialog.dismiss()
                SiteBoostDialog.show(this, app, normalizedHost, tab.isPrivate)
            } else {
                Toast.makeText(this, "Open a website first to tweak it", Toast.LENGTH_SHORT).show()
            }
        }
        infoBinding.btnSiteInfoCopyClean.setOnClickListener {
            copyCleanCurrentUrl()
        }
        infoBinding.btnSiteInfoQr.setOnClickListener {
            dialog.dismiss()
            showQrShareDialog(tab.url)
        }
        infoBinding.btnSiteInfoTranslate.setOnClickListener {
            dialog.dismiss()
            translateCurrentPage()
        }
        infoBinding.btnSiteInfoClearData.setOnClickListener {
            if (tab.isPrivate) {
                Toast.makeText(this, "Private tabs do not store persistent site data", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            if (normalizedHost != null) {
                val flags = StorageController.ClearFlags.COOKIES or
                    StorageController.ClearFlags.DOM_STORAGES or
                    StorageController.ClearFlags.AUTH_SESSIONS or
                    StorageController.ClearFlags.NETWORK_CACHE or
                    StorageController.ClearFlags.IMAGE_CACHE
                app.repository.clearSitePermissionsForHost(normalizedHost)
                val tabId = tab.id
                val started = tabManager.clearSiteDataForTab(tabId, flags) { ok ->
                    Toast.makeText(
                        this,
                        if (ok) "Cleared site data & signed out of $normalizedHost"
                        else "Could not clear data for $normalizedHost",
                        Toast.LENGTH_SHORT
                    ).show()
                }
                if (!started) {
                    Toast.makeText(this, "No active web host to clear", Toast.LENGTH_SHORT).show()
                } else {
                    reloadNeeded = false
                    dialog.dismiss()
                }
            } else {
                Toast.makeText(this, "No active web host to clear", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun closeTabWithUndo(tabId: String) {
        val closing = tabManager.tabs.value.firstOrNull { it.id == tabId }
        val closed = tabManager.closeTab(tabId, defaultDesktopMode())
        if (!closed || closing == null || closing.isPrivate || closing.url.isBlank()) return
        val label = closing.title.ifBlank { closing.url }.take(28)
        binding.rootContainer.performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK)
        val snack = Snackbar.make(binding.rootContainer, "Closed \"$label\"", Snackbar.LENGTH_LONG)
            .setAction("UNDO") { tabManager.reopenLastClosedTab() }
        if (binding.mobileBottomBar.visibility == View.VISIBLE) {
            snack.setAnchorView(binding.mobileBottomBar)
        }
        snack.show()
    }

    private fun showBulkCloseUndoSnackbar(count: Int, label: String) {
        if (count <= 0) {
            Toast.makeText(this, "No $label tabs to close", Toast.LENGTH_SHORT).show()
            return
        }
        val noun = if (count == 1) "tab" else "tabs"
        val snack = Snackbar.make(binding.rootContainer, "Closed $count $label $noun", Snackbar.LENGTH_LONG)
            .setAction("UNDO") {
                repeat(count) { tabManager.reopenLastClosedTab() }
            }
        if (binding.mobileBottomBar.visibility == View.VISIBLE) {
            snack.setAnchorView(binding.mobileBottomBar)
        }
        snack.show()
    }

    private fun shareCurrentPage() {
        val tab = tabManager.activeTab() ?: return
        val url = tab.url.trim()
        if (url.isBlank() || url.startsWith("about:")) {
            Toast.makeText(this, "Nothing to share on this tab", Toast.LENGTH_SHORT).show()
            return
        }
        val shareIntent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, tab.title.ifBlank { "Dextop" })
            putExtra(Intent.EXTRA_TEXT, url)
        }
        runCatching {
            startActivity(Intent.createChooser(shareIntent, "Share page via"))
        }.onFailure {
            Toast.makeText(this, "No share app available", Toast.LENGTH_SHORT).show()
        }
    }

    private fun enterPictureInPictureModeIfSupported(silent: Boolean = false) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || isFinishing || isDestroyed) {
            if (!silent) {
                Toast.makeText(this, "Picture-in-Picture requires Android 8.0+", Toast.LENGTH_SHORT).show()
            }
            return
        }
        if (!packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)) {
            if (!silent) {
                Toast.makeText(this, "Picture-in-Picture not supported on this device", Toast.LENGTH_SHORT).show()
            }
            return
        }
        // Isolate the active <video> edge-to-edge before shrinking into PiP
        // so both inline and fullscreen videos render cleanly with no page chrome.
        app.adblockManager.setPipActive(true)
        binding.root.postDelayed({
            if (isFinishing || isDestroyed) return@postDelayed
            runCatching {
                enterPictureInPictureMode(buildPipParams())
            }.onFailure {
                app.adblockManager.setPipActive(false)
                if (!silent) {
                    Toast.makeText(this, "Unable to enter Picture-in-Picture", Toast.LENGTH_SHORT).show()
                }
            }
        }, 60L)
    }

    /**
     * Auto-PiP activates for any playing video in the foreground tab (inline OR
     * fullscreen). While PiP is active, cosmetic.js isolates the <video> element
     * edge-to-edge on #000 so YouTube logos, headers, and desktop UI never show.
     */
    private fun isPipEligible(): Boolean {
        if (pipSuppressCount > 0 || isFinishing || isDestroyed) return false
        if (!::tabManager.isInitialized) return false
        if (!tabManager.isActiveTabMediaPlaying()) return false
        return isFullscreen || tabManager.isActiveTabVideoEligibleForPip()
    }

    /** Aspect from real video dims when known; 16:9 for inline video. */
    private fun pipAspectRational(dims: Pair<Int, Int>?): Rational {
        if (dims == null || dims.first <= 0 || dims.second <= 0) return Rational(16, 9)
        if (RustCore.available) {
            val res = RustCore.callOrNull(
                "dex.pipAspectRational",
                JSONObject().put("w", dims.first).put("h", dims.second)
            )
            if (res != null) {
                return Rational(res.optInt("w", 16).coerceAtLeast(1), res.optInt("h", 9).coerceAtLeast(1))
            }
        }
        return Rational(dims.first.coerceAtLeast(1), dims.second.coerceAtLeast(1))
    }

    /** Suppress PiP auto-enter while an overlay/foreground flow runs. */
    fun suppressPipAutoEnter() {
        pipSuppressCount++
        WebDebugLogger.log(
            "MEDIA_DEBUG",
            "pip suppress count=$pipSuppressCount",
            force = true,
        )
        updatePictureInPictureParams()
    }

    /** Re-push the last eligibility after a suppressing flow ends. */
    fun restorePipAutoEnter() {
        if (pipSuppressCount > 0) pipSuppressCount--
        WebDebugLogger.log(
            "MEDIA_DEBUG",
            "pip suppress restored count=$pipSuppressCount",
            force = true,
        )
        updatePictureInPictureParams()
    }

    private fun buildPipParams(): PictureInPictureParams {
        val builder = PictureInPictureParams.Builder()
        if (isFullscreen) {
            val rect = android.graphics.Rect()
            val hasRect = runCatching { binding.geckoView.getGlobalVisibleRect(rect) }
                .getOrDefault(false) && !rect.isEmpty
            if (hasRect) {
                builder.setSourceRectHint(rect)
            }
        }
        val initialized = ::tabManager.isInitialized
        val dims = if (initialized) tabManager.activeMediaVideoSize() else null
        val playing = initialized && tabManager.isActiveTabMediaPlaying()
        val eligible = isPipEligible()
        val aspect = pipAspectRational(dims)
        builder.setAspectRatio(aspect)
        // Android 12+: seamless auto-enter on Home gesture, only for fullscreen video.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            builder.setAutoEnterEnabled(eligible)
            builder.setSeamlessResizeEnabled(true)
        }
        val iconRes = if (playing) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play
        val verb = if (playing) "Pause" else "Play"
        // Adopted from litube: use an in-process BroadcastReceiver PendingIntent
        // so PiP Play/Pause responds instantly on Android 8–16 / Samsung One UI.
        val toggleIntent = Intent(pipActionToggle).setPackage(packageName)
        val togglePendingIntent = PendingIntent.getBroadcast(
            this,
            pipActionToggle.hashCode(),
            toggleIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        builder.setActions(
            listOf(
                RemoteAction(
                    Icon.createWithResource(this, iconRes),
                    verb,
                    verb,
                    togglePendingIntent,
                )
            )
        )
        WebDebugLogger.log(
            "MEDIA_DEBUG",
            "pip params eligible=$eligible playing=$playing fullscreen=$isFullscreen dims=$dims " +
                "aspect=$aspect suppressed=$pipSuppressCount",
            force = true,
        )
        return builder.build()
    }

    private fun updatePictureInPictureParams() {
        runCatching { setPictureInPictureParams(buildPipParams()) }
            .onFailure { err ->
                WebDebugLogger.log(
                    "MEDIA_DEBUG",
                    "setPipParams failed: ${err.message}",
                    force = true,
                )
            }
    }

    private fun saveActivePageAsPdf() {
        val tab = tabManager.activeTab() ?: return
        if (!tab.session.isOpen || tab.url.isBlank()) {
            Toast.makeText(this, "Open a webpage before saving PDF", Toast.LENGTH_SHORT).show()
            return
        }
        val rawTitle = tab.title.ifBlank { UrlResolver.displayHost(tab.url) }.ifBlank { "page" }
        val safeBase = rawTitle.replace(Regex("[\\\\/:*?\"<>|\\s]+"), "_").trim('_').take(48).ifBlank { "page" }
        val filename = "${safeBase}_${System.currentTimeMillis() % 100_000}.pdf"
        val isPriv = tab.isPrivate
        val pageUrl = tab.url
        Toast.makeText(this, "Generating PDF…", Toast.LENGTH_SHORT).show()
        tab.session.saveAsPdf().accept(
            { inputStream ->
                if (inputStream == null) {
                    Toast.makeText(this, "Failed to generate PDF", Toast.LENGTH_SHORT).show()
                    return@accept
                }
                val appCtx = applicationContext
                val pdfJob = lifecycleScope.launch {
                    val savedPath = withContext(Dispatchers.IO) {
                        runCatching {
                            inputStream.use { src ->
                                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                                    val values = ContentValues().apply {
                                        put(MediaStore.Downloads.DISPLAY_NAME, filename)
                                        put(MediaStore.Downloads.MIME_TYPE, "application/pdf")
                                        put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                                        put(MediaStore.Downloads.IS_PENDING, 1)
                                    }
                                    val resolver = appCtx.contentResolver
                                    val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                                        ?: throw java.io.IOException("Unable to create Downloads entry")
                                    resolver.openOutputStream(uri)?.use { out ->
                                        src.copyTo(out)
                                    } ?: throw java.io.IOException("Unable to write PDF stream")
                                    values.clear()
                                    values.put(MediaStore.Downloads.IS_PENDING, 0)
                                    resolver.update(uri, values, null, null)
                                    uri.toString()
                                } else {
                                    @Suppress("DEPRECATION")
                                    val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                                    dir.mkdirs()
                                    val outFile = File(dir, filename)
                                    outFile.outputStream().use { out -> src.copyTo(out) }
                                    outFile.absolutePath
                                }
                            }
                        }.getOrNull()
                    }
                    withContext(Dispatchers.Main) {
                        if (savedPath != null) {
                            app.repository.recordDownload(
                                DownloadRecord(
                                    id = System.currentTimeMillis(),
                                    filename = filename,
                                    url = pageUrl,
                                    mimeType = "application/pdf",
                                    status = DownloadStatus.COMPLETED,
                                    savedPathOrUri = savedPath,
                                    isPrivate = isPriv
                                )
                            )
                            Toast.makeText(appCtx, "Saved PDF: $filename", Toast.LENGTH_LONG).show()
                        } else {
                            Toast.makeText(appCtx, "Failed to save PDF to Downloads", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
                pdfJob.invokeOnCompletion { cause ->
                    if (cause != null) runCatching { inputStream.close() }
                }
            },
            { err ->
                CrashLogger.logNonFatal(this, "SaveAsPdf", err)
                Toast.makeText(this, "Unable to save page as PDF", Toast.LENGTH_SHORT).show()
            }
        )
    }

    private fun setFullscreen(fullscreen: Boolean) {
        isFullscreen = fullscreen
        binding.chromeContainer.visibility = if (fullscreen) View.GONE else View.VISIBLE
        applyDexChromeLayout()

        WindowCompat.setDecorFitsSystemWindows(window, false)
        val controller = WindowInsetsControllerCompat(window, binding.root)
        if (fullscreen) {
            controller.hide(WindowInsetsCompat.Type.systemBars())
            controller.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        } else {
            controller.show(WindowInsetsCompat.Type.systemBars())
        }
        ViewCompat.requestApplyInsets(binding.rootContainer)
        updatePictureInPictureParams()
    }

    private fun openNewDexWindow() {
        val intent = Intent(this, BrowserActivity::class.java).apply {
            putExtra(EXTRA_SKIP_SESSION_RESTORE, true)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
        }
        startActivity(intent)
    }

    private fun toggleBookmarkForCurrentPage() {
        val tab = tabManager.activeTab() ?: return
        if (tab.url.isBlank() || tab.url.startsWith("about:")) return
        val added = app.repository.toggleBookmark(tab.title, tab.url)
        Toast.makeText(
            this,
            if (added) "Bookmark added" else "Bookmark removed",
            Toast.LENGTH_SHORT
        ).show()
    }

    private fun showOverflowMenu(anchor: View) {
        if (isFinishing || isDestroyed) return
        runCatching { activeOverflowPopup?.dismiss() }
        val mBinding = PopupBrowserMenuBinding.inflate(LayoutInflater.from(currentThemeContext()))
        val popup = PopupWindow(
            mBinding.root,
            dpToPx(276),
            ViewGroup.LayoutParams.WRAP_CONTENT,
            true
        ).apply {
            isOutsideTouchable = true
            isFocusable = true
            elevation = dpToPx(8).toFloat()
            setBackgroundDrawable(android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT))
            setOnDismissListener { if (activeOverflowPopup === this) activeOverflowPopup = null }
        }
        activeOverflowPopup = popup

        val activeTab = tabManager.activeTab()
        mBinding.menuQuickBack.isEnabled = activeTab?.canGoBack == true
        mBinding.menuQuickBack.alpha = if (activeTab?.canGoBack == true) 1.0f else 0.35f
        mBinding.menuQuickForward.isEnabled = activeTab?.canGoForward == true
        mBinding.menuQuickForward.alpha = if (activeTab?.canGoForward == true) 1.0f else 0.35f
        val isLoading = activeTab?.isLoading == true
        mBinding.menuQuickReload.setImageResource(if (isLoading) R.drawable.ic_close else R.drawable.ic_refresh)
        mBinding.menuQuickReload.contentDescription = if (isLoading) "Stop loading" else "Reload"
        mBinding.menuQuickReload.tooltipText = mBinding.menuQuickReload.contentDescription
        val isBookmarkedNow = activeTab != null && app.repository.isBookmarked(activeTab.url)
        mBinding.menuQuickBookmark.setImageResource(if (isBookmarkedNow) R.drawable.ic_star_filled else R.drawable.ic_star)
        mBinding.menuQuickBookmark.contentDescription = if (isBookmarkedNow) "Remove bookmark" else "Bookmark page"
        mBinding.menuQuickBookmark.tooltipText = mBinding.menuQuickBookmark.contentDescription
        mBinding.menuCheckDesktopSite.isChecked = activeTab?.isDesktopMode == true

        mBinding.menuQuickBack.setOnClickListener {
            popup.dismiss()
            tabManager.activeTab()?.session?.goBack()
        }
        mBinding.menuQuickForward.setOnClickListener {
            popup.dismiss()
            tabManager.activeTab()?.session?.goForward()
        }
        mBinding.menuQuickReload.setOnClickListener {
            popup.dismiss()
            val tab = tabManager.activeTab()
            if (tab?.isLoading == true) tab.session.stop() else tabManager.reloadActiveTab(bypassCache = false)
        }
        mBinding.menuQuickBookmark.setOnClickListener {
            popup.dismiss()
            toggleBookmarkForCurrentPage()
        }
        mBinding.menuQuickShare.setOnClickListener {
            popup.dismiss()
            shareCurrentPage()
        }

        mBinding.menuItemNewTab.setOnClickListener {
            popup.dismiss()
            handleShortcut(BrowserShortcut.NEW_TAB)
        }
        mBinding.menuItemNewPrivateTab.setOnClickListener {
            popup.dismiss()
            handleShortcut(BrowserShortcut.NEW_PRIVATE_TAB)
        }
        mBinding.menuItemBookmarks.setOnClickListener {
            popup.dismiss()
            libraryUiController.showBookmarksDialog()
        }
        mBinding.menuItemReadingList.setOnClickListener {
            popup.dismiss()
            libraryUiController.showReadingListDialog()
        }
        mBinding.menuItemHistory.setOnClickListener {
            popup.dismiss()
            handleShortcut(BrowserShortcut.OPEN_HISTORY)
        }
        mBinding.menuItemDownloads.setOnClickListener {
            popup.dismiss()
            handleShortcut(BrowserShortcut.OPEN_DOWNLOADS)
        }
        mBinding.menuItemExtensions.setOnClickListener {
            popup.dismiss()
            showExtensionsDialog()
        }
        mBinding.menuItemFindInPage.setOnClickListener {
            popup.dismiss()
            handleShortcut(BrowserShortcut.FIND_IN_PAGE)
        }
        mBinding.menuItemDesktopSite.setOnClickListener {
            popup.dismiss()
            dexUiController.toggleDesktopModeFromUi()
        }
        mBinding.menuItemPageTools.setOnClickListener {
            popup.dismiss()
            showPageToolsDialog()
        }
        mBinding.menuItemTabsTools.setOnClickListener {
            popup.dismiss()
            showTabsToolsDialog()
        }
        mBinding.menuItemCommandPalette.setOnClickListener {
            popup.dismiss()
            showCommandPalette()
        }
        mBinding.menuItemFireBurn.setOnClickListener {
            popup.dismiss()
            fireBurnController.trigger()
        }
        mBinding.menuItemSettings.setOnClickListener {
            popup.dismiss()
            showSettingsDialog()
        }

        mBinding.root.isFocusableInTouchMode = true
        mBinding.root.requestFocus()
        mBinding.root.setOnKeyListener { _, keyCode, event ->
            if (keyCode == KeyEvent.KEYCODE_ESCAPE && event.action == KeyEvent.ACTION_UP) {
                popup.dismiss()
                true
            } else false
        }

        mBinding.root.measure(
            View.MeasureSpec.makeMeasureSpec(dpToPx(276), View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(resources.displayMetrics.heightPixels, View.MeasureSpec.AT_MOST)
        )
        val desiredH = mBinding.root.measuredHeight
        val popupW = dpToPx(276)
        val loc = IntArray(2)
        anchor.getLocationOnScreen(loc)
        // Always fit on screen: on short displays the menu opens above
        // the bottom-bar anchor with height clamped to the available
        // space (the layout's ScrollView then scrolls) instead of
        // hanging off-screen below the anchor showing only one row.
        val placement = computePopupPlacement(
            anchorTopPx = loc[1],
            anchorHeightPx = anchor.height,
            screenHeightPx = resources.displayMetrics.heightPixels,
            desiredHeightPx = desiredH,
            marginPx = dpToPx(12),
            gapPx = dpToPx(6)
        )
        if (placement.heightPx < desiredH) {
            mBinding.root.measure(
                View.MeasureSpec.makeMeasureSpec(dpToPx(276), View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(placement.heightPx, View.MeasureSpec.AT_MOST)
            )
        }
        popup.height = placement.heightPx
        val xOff = (anchor.width - popupW).coerceAtMost(0)
        popup.showAsDropDown(anchor, xOff, placement.yOffsetPx)
    }

    private fun showPageToolsDialog() {
        val activeTab = tabManager.activeTab()
        val activeUrl = activeTab?.url.orEmpty()
        val activeHost = AdblockRuleMatcher.normalizeHost(activeUrl)
        val darkOv = app.repository.getSiteDarkOverride(activeUrl)
        val darkLabel = "Smart Dark Mode: ${darkOv.label}…"
        val items = mutableListOf(
            "Download Media / Video…",
            "Reader Mode",
            "Save to Reading List",
            darkLabel,
            "Video Playback Speed…",
            "Translate Page",
            "Copy Clean Link",
            "Share as QR Code…",
            "Scan QR from Image…",
            "Save Offline Single-HTML…",
            "Save Page as PDF",
            "KeePass Vault (.kdbx)…",
            "Search Filter & Indie Wiki…",
            "Picture-in-Picture (PiP)",
            "Toggle Fullscreen",
            "Site Info & Permissions…",
            "Home"
        )
        if (activeHost != null) {
            val ov = app.repository.getSiteDesktopOverride(activeHost)
            val label = when (ov) {
                true -> "Site View: Always Desktop ($activeHost)"
                false -> "Site View: Always Mobile ($activeHost)"
                null -> "Site View Override ($activeHost)…"
            }
            items.add(label)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("Page Tools")
            .setItems(items.toTypedArray()) { _, which ->
                when (which) {
                    0 -> MediaDownloadDialog.show(
                        activity = this,
                        app = app,
                        scope = lifecycleScope,
                        pageUrl = activeUrl,
                        pageTitle = activeTab?.title.orEmpty(),
                        isPrivate = activeTab?.isPrivate == true
                    )
                    1 -> showReaderModeDialog()
                    2 -> {
                        if (activeTab != null && activeUrl.startsWith("http", ignoreCase = true)) {
                            val added = app.repository.addToReadingList(activeTab.title, activeUrl)
                            Toast.makeText(
                                this,
                                if (added) "Saved to Reading List" else "Already in Reading List",
                                Toast.LENGTH_SHORT
                            ).show()
                        } else {
                            Toast.makeText(this, "Open a web page first", Toast.LENGTH_SHORT).show()
                        }
                    }
                    3 -> {
                        if (activeHost != null) {
                            showSiteDarkModeDialog(activeUrl)
                        } else {
                            Toast.makeText(this, "Open a web page first", Toast.LENGTH_SHORT).show()
                        }
                    }
                    4 -> showVideoSpeedDialog()
                    5 -> translateCurrentPage()
                    6 -> copyCleanCurrentUrl()
                    7 -> showQrShareDialog(activeUrl)
                    8 -> {
                        suppressPipAutoEnter()
                        pickQrImageLauncher.launch(arrayOf("image/*"))
                    }
                    9 -> PageArchiveDialog.show(this, lifecycleScope, activeUrl, activeTab?.title.orEmpty())
                    10 -> saveActivePageAsPdf()
                    11 -> {
                        if (activeTab?.isPrivate == true) {
                            Toast.makeText(this, "KeePass Vault is disabled in Private tabs", Toast.LENGTH_LONG).show()
                        } else {
                            suppressPipAutoEnter()
                            pickVaultLauncher.launch(arrayOf("*/*"))
                        }
                    }
                    12 -> SearchFilterDialog.show(this, app)
                    13 -> enterPictureInPictureModeIfSupported(silent = false)
                    14 -> handleShortcut(BrowserShortcut.TOGGLE_FULLSCREEN)
                    15 -> showPageSecurityDialog()
                    16 -> tabManager.loadInActiveTab(app.repository.homeUrl)
                    17 -> activeHost?.let { showSiteDesktopOverrideDialog(it) }
                }
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun showTabsToolsDialog() {
        val items = arrayOf(
            "Search Tabs",
            "Reopen Closed Tab",
            "New DeX Window",
            "Put Inactive Tabs to Sleep",
            "Tab Layout (DeX)…"
        )
        MaterialAlertDialogBuilder(this)
            .setTitle("Tabs & Windows")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> showSearchTabsDialog()
                    1 -> handleShortcut(BrowserShortcut.REOPEN_CLOSED_TAB)
                    2 -> handleShortcut(BrowserShortcut.NEW_WINDOW)
                    3 -> {
                        val slept = tabManager.hibernateBackgroundTabs(includeMediaTabs = false)
                        Toast.makeText(
                            this,
                            if (slept > 0) "Put $slept inactive tab(s) to sleep" else "No active background tabs to sleep",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                    4 -> sidebarUiController.showTabLayoutDialog()
                }
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun showCommandPalette() {
        val active = tabManager.activeTab()
        val entries = mutableListOf<CommandPaletteEntry>()
        entries += CommandPaletteEntry("ACTION", "New Tab", "Open a new browsing tab", "Ctrl+T") { openNewTabFromUi() }
        entries += CommandPaletteEntry("ACTION", "New Private Tab", "Browse without saving history", "Ctrl+Shift+N") {
            tabManager.openNewTab(initialUrl = app.repository.homeUrl, isPrivate = true, desktopMode = defaultDesktopMode())
            focusOmnibox()
        }
        entries += CommandPaletteEntry("ACTION", "Fire Burn Tabs & Data", "Wipe tabs and browsing data") { fireBurnController.trigger() }
        entries += CommandPaletteEntry("ACTION", "Hide Distracting Items", "Interactive Element Zapper") {
            app.adblockManager.sendStartZapper()
        }
        if (active != null) {
            val host = AdblockRuleMatcher.normalizeHost(active.url)
            if (host != null) {
                entries += CommandPaletteEntry("ACTION", "Site Tweaks (Boosts)", "Zoom, tint, banners, CSS for $host") {
                    SiteBoostDialog.show(this, app, host, active.isPrivate)
                }
            }
        }
        entries += CommandPaletteEntry("ACTION", "Toggle Split View (DeX)", "Side-by-side browsing", "Ctrl+Shift+L") {
            splitViewController.toggle()
        }
        entries += CommandPaletteEntry("ACTION", "Link Hints (Vim Mode)", "Keyboard click hints", "Ctrl+Shift+F") {
            app.adblockManager.sendToggleLinkHints()
        }
        entries += CommandPaletteEntry("ACTION", "Utility Drawer", "Quick Notes & Research Collections") {
            UtilityDrawerController.showMenu(this, app, active?.title.orEmpty(), active?.url.orEmpty()) { u ->
                tabManager.loadInActiveTab(u)
            }
        }
        entries += CommandPaletteEntry("ACTION", "Unified Tab Hub", "Open, Private, Groups, Closed", "Ctrl+Shift+A") {
            showSearchTabsDialog()
        }
        entries += CommandPaletteEntry("ACTION", "Toggle Desktop / Mobile Site", "Switch site view mode", "Ctrl+Shift+M") {
            dexUiController.toggleDesktopModeFromUi()
        }
        entries += CommandPaletteEntry("ACTION", "Toggle Smart Dark Mode", "Cycle site/global dark theme") {
            showSiteDarkModeDialog(active?.url.orEmpty())
        }
        entries += CommandPaletteEntry("ACTION", "Bookmarks", "Manage saved bookmarks") { libraryUiController.showBookmarksDialog() }
        entries += CommandPaletteEntry("ACTION", "History", "Browse visit history", "Ctrl+H") { libraryUiController.showHistoryDialog() }
        entries += CommandPaletteEntry("ACTION", "Downloads", "Manage downloads", "Ctrl+J") { libraryUiController.showDownloadsDialog() }
        entries += CommandPaletteEntry("ACTION", "Download Media / Video", "Extract YouTube, HLS, DASH & page videos") {
            val t = tabManager.activeTab()
            MediaDownloadDialog.show(this, app, lifecycleScope, t?.url.orEmpty(), t?.title.orEmpty(), t?.isPrivate == true)
        }
        entries += CommandPaletteEntry("ACTION", "Save Offline Single-HTML", "Archive page with inline CSS/images (monolith)") {
            val t = tabManager.activeTab()
            PageArchiveDialog.show(this, lifecycleScope, t?.url.orEmpty(), t?.title.orEmpty())
        }
        entries += CommandPaletteEntry("ACTION", "Scan QR Code from Image", "Decode QR offline via pure-Rust rqrr") {
            suppressPipAutoEnter()
            pickQrImageLauncher.launch(arrayOf("image/*"))
        }
        entries += CommandPaletteEntry("ACTION", "KeePass Vault (.kdbx)", "Unlock local password & TOTP vault") {
            if (tabManager.activeTab()?.isPrivate == true) {
                Toast.makeText(this, "KeePass Vault is disabled in Private tabs", Toast.LENGTH_LONG).show()
            } else {
                suppressPipAutoEnter()
                pickVaultLauncher.launch(arrayOf("*/*"))
            }
        }
        entries += CommandPaletteEntry("ACTION", "Search Filter & Indie Wiki", "uBlacklist SERP blocker & Indie Wiki Buddy") {
            SearchFilterDialog.show(this, app)
        }
        entries += CommandPaletteEntry("ACTION", "BitTorrent Pro Tools", "DHT lookup, IP blocklist, RSS & trackers") {
            TorrentDialogs.showTorrentToolsDialog(this, lifecycleScope)
        }
        entries += CommandPaletteEntry("ACTION", "Settings", "Searchable categorized settings") { showSettingsDialog() }

        tabManager.tabs.value.forEach { tab ->
            entries += CommandPaletteEntry(
                kindLabel = if (tab.isPrivate) "PRIV" else "TAB",
                title = tab.title.ifBlank { "Untitled Tab" },
                subtitle = tab.url.ifBlank { "New Tab" }
            ) {
                tabManager.selectTab(tab.id)
            }
        }
        app.repository.bookmarks.value.take(100).forEach { bm ->
            entries += CommandPaletteEntry("BOOK", bm.title.ifBlank { bm.url }, bm.url) {
                tabManager.loadInActiveTab(bm.url)
            }
        }
        app.repository.history.value.take(60).forEach { h ->
            entries += CommandPaletteEntry("HIST", h.title.ifBlank { h.url }, h.url) {
                tabManager.loadInActiveTab(h.url)
            }
        }

        CommandPaletteDialog.show(this, entries) { query ->
            tabManager.loadInActiveTab(query)
        }
    }

    private fun showSettingsDialog() {
        val sBinding = DialogSettingsBinding.inflate(LayoutInflater.from(currentThemeContext()))
        val sections = listOf(
            sBinding.chipSettingsAppearance.id to sBinding.sectionSettingsAppearance,
            sBinding.chipSettingsTabs.id to sBinding.sectionSettingsTabs,
            sBinding.chipSettingsPrivacy.id to sBinding.sectionSettingsPrivacy,
            sBinding.chipSettingsMedia.id to sBinding.sectionSettingsMedia,
            sBinding.chipSettingsSystem.id to sBinding.sectionSettingsSystem
        )

        fun applyCategoryAndSearch() {
            val q = sBinding.etSettingsSearch.text?.toString()?.trim()?.lowercase().orEmpty()
            val selectedId = sBinding.settingsCategoryChips.checkedChipId
            if (q.isEmpty()) {
                sBinding.tvSettingsSearchEmpty.visibility = View.GONE
                sections.forEach { (chipId, sec) ->
                    sec.visibility = if (chipId == selectedId) View.VISIBLE else View.GONE
                    for (i in 0 until sec.childCount) {
                        sec.getChildAt(i).visibility = View.VISIBLE
                    }
                }
                return
            }
            var totalMatches = 0
            sections.forEach { (_, sec) ->
                var secMatches = 0
                for (i in 0 until sec.childCount) {
                    val child = sec.getChildAt(i)
                    val label = (child as? android.widget.TextView)?.text?.toString().orEmpty().lowercase()
                    val match = label.contains(q)
                    child.visibility = if (match) View.VISIBLE else View.GONE
                    if (match) secMatches++
                }
                sec.visibility = if (secMatches > 0) View.VISIBLE else View.GONE
                totalMatches += secMatches
            }
            sBinding.tvSettingsSearchEmpty.visibility = if (totalMatches == 0) View.VISIBLE else View.GONE
        }

        fun refreshLabels() {
            val st = app.adblockManager.status.value
            sBinding.btnSettingDarkMode.text = "Smart Dark Mode  ·  ${st.globalDarkModePolicy.label}"
            sBinding.btnSettingThemePreset.text = "Theme Style  ·  ${app.repository.themeStylePreset.label}"
            sBinding.switchSettingBottomNav.isChecked = app.repository.bottomNavigationForced
            sBinding.switchSettingBookmarksBar.isChecked = app.repository.showBookmarksBar
            sBinding.switchSettingTabTrails.isChecked = app.repository.tabTrailsEnabled
            sBinding.switchSettingUtilityDrawer.isChecked = app.repository.dexUtilityDrawerEnabled
            sBinding.switchSettingPrivateLock.isChecked = st.privateLockEnabled

            val dexLabel = when (app.repository.desktopModePreference) {
                DesktopModePreference.AUTO_DEX -> "Auto (DeX)"
                DesktopModePreference.ALWAYS_DESKTOP -> "Always Desktop"
                DesktopModePreference.MOBILE -> "Mobile"
            }
            sBinding.btnSettingDexMode.text = "DeX Layout & UA Mode  ·  $dexLabel"
            sBinding.btnSettingTabLayout.text =
                "Tab Layout (DeX)  ·  ${app.repository.sidebarTabMode.label}"
            sBinding.btnSettingSearchEngine.text = "Search Engine  ·  ${app.repository.searchEngine.label}"
            sBinding.btnSettingHomePage.text = "New Tab & Home Page"
            val flState = app.adblockManager.filterListState.value
            sBinding.btnSettingAdShield.text = "AdShield & Filter Lists  ·  ${if (st.globalEnabled) "${flState.enabledCount} active" else "Paused"}"
            sBinding.btnSettingHttpsOnly.text = "HTTPS-Only Mode  ·  ${st.httpsOnlyMode.shortLabel}"
            val dnsLabel = when (st.secureDnsMode) {
                SecureDnsMode.OFF -> "Off"
                SecureDnsMode.AUTOMATIC -> if (st.isOhttpDnsActive) "OHTTP" else st.secureDnsProvider.label
                SecureDnsMode.STRICT -> if (st.isOhttpDnsActive) "OHTTP (Strict)" else "${st.secureDnsProvider.label} (Strict)"
            }
            sBinding.btnSettingSecureDns.text = "Secure DNS  ·  $dnsLabel"
            sBinding.btnSettingProfiles.text = "Profiles & Proxies  ·  ${app.profileManager.activeProfile.value.name}"
            sBinding.btnSettingFireResetConfirm.text =
                if (app.repository.fireSkipConfirm) "Fire Burn Confirm: Off (Tap to re-enable)" else "Fire Burn Confirm: On"
            sBinding.btnSettingDefaultBrowser.text =
                if (isDefaultBrowser()) "Default Browser (Active ✓)" else "Set as Default Browser"
        }
        refreshLabels()
        applyCategoryAndSearch()

        sBinding.settingsCategoryChips.setOnCheckedStateChangeListener { _, _ ->
            applyCategoryAndSearch()
        }
        sBinding.etSettingsSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) = applyCategoryAndSearch()
        })

        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle("Settings")
            .setView(sBinding.root)
            .setPositiveButton("Done", null)
            .show()
        ResponsiveDialog.apply(dialog)

        sBinding.btnSettingDarkMode.setOnClickListener {
            val policies = GlobalDarkModePolicy.entries
            val labels = arrayOf(
                "Auto (Follow Phone Theme)",
                "Always On (All Light Sites)",
                "Off (Manual Per-Site Only)"
            )
            val currentIdx = policies.indexOf(app.adblockManager.status.value.globalDarkModePolicy)
                .coerceAtLeast(0)
            MaterialAlertDialogBuilder(this)
                .setTitle("Smart Dark Mode")
                .setSingleChoiceItems(labels, currentIdx) { dlg, which ->
                    val chosen = policies[which]
                    app.adblockManager.setGlobalDarkModePolicy(chosen)
                    refreshLabels()
                    updateDarkModeToggleButton(tabManager.activeTab()?.url.orEmpty())
                    dlg.dismiss()
                }
                .setNegativeButton("Cancel", null)
                .show()
        }
        sBinding.btnSettingThemePreset.setOnClickListener {
            val presets = ThemeStylePreset.entries
            val labels = presets.map { it.label }.toTypedArray()
            val cur = presets.indexOf(app.repository.themeStylePreset).coerceAtLeast(0)
            MaterialAlertDialogBuilder(this)
                .setTitle("Theme Style Preset")
                .setSingleChoiceItems(labels, cur) { dlg, which ->
                    app.repository.themeStylePreset = presets[which]
                    applyLiveThemeColors(resources.configuration, force = true)
                    refreshLabels()
                    dlg.dismiss()
                }
                .setNegativeButton("Cancel", null)
                .show()
        }
        sBinding.switchSettingBottomNav.setOnCheckedChangeListener { _, isChecked ->
            app.repository.bottomNavigationForced = isChecked
            applyDexChromeLayout()
        }
        sBinding.switchSettingBookmarksBar.setOnCheckedChangeListener { _, isChecked ->
            app.repository.showBookmarksBar = isChecked
            applyDexChromeLayout()
        }
        sBinding.switchSettingTabTrails.setOnCheckedChangeListener { _, isChecked ->
            app.repository.tabTrailsEnabled = isChecked
            sidebarUiController.submitTabs(tabManager.tabs.value, tabManager.activeTabId.value, tabManager.tabGroups.value)
        }
        sBinding.switchSettingUtilityDrawer.setOnCheckedChangeListener { _, isChecked ->
            app.repository.dexUtilityDrawerEnabled = isChecked
            sidebarUiController.submitTabs(tabManager.tabs.value, tabManager.activeTabId.value, tabManager.tabGroups.value)
        }
        sBinding.btnSettingCustomizeToolbar.setOnClickListener {
            ToolbarAndGesturesDialog.showToolbarCustomizer(this, app) { applyDexChromeLayout() }
        }
        sBinding.btnSettingMobileGestures.setOnClickListener {
            ToolbarAndGesturesDialog.showMobileGestures(this, app)
        }
        sBinding.switchSettingPrivateLock.setOnCheckedChangeListener { _, isChecked ->
            app.adblockManager.setPrivateLockEnabled(isChecked)
            Toast.makeText(
                this,
                if (isChecked) "Private tabs will lock when leaving the app" else "Private tab lock disabled",
                Toast.LENGTH_SHORT
            ).show()
        }

        sBinding.btnSettingDexMode.setOnClickListener {
            dialog.dismiss()
            dexUiController.showDexModeDialog()
        }
        sBinding.btnSettingTabLayout.setOnClickListener {
            dialog.dismiss()
            sidebarUiController.showTabLayoutDialog()
        }
        sBinding.btnSettingSearchEngine.setOnClickListener {
            dialog.dismiss()
            showSearchEngineDialog()
        }
        sBinding.btnSettingHomePage.setOnClickListener {
            dialog.dismiss()
            showNewTabPageDialog()
        }
        sBinding.btnSettingAdShield.setOnClickListener {
            dialog.dismiss()
            shieldUiController.showAdShieldDialog()
        }
        sBinding.btnSettingHttpsOnly.setOnClickListener {
            shieldUiController.showHttpsOnlyModeDialog { refreshLabels() }
        }
        sBinding.btnSettingSecureDns.setOnClickListener {
            shieldUiController.showSecureDnsDialog { refreshLabels() }
        }
        sBinding.btnSettingProfiles.setOnClickListener {
            dialog.dismiss()
            profileUiController.showProfilesManagerDialog()
        }
        sBinding.btnSettingPrivacyStats.setOnClickListener {
            dialog.dismiss()
            shieldUiController.showPrivacyStatsDialog()
        }
        sBinding.btnSettingFireBurn.setOnClickListener {
            dialog.dismiss()
            fireBurnController.trigger()
        }
        sBinding.btnSettingFireResetConfirm.setOnClickListener {
            app.repository.fireSkipConfirm = !app.repository.fireSkipConfirm
            refreshLabels()
        }
        sBinding.btnSettingClearData.setOnClickListener {
            dialog.dismiss()
            libraryUiController.showClearBrowsingDataDialog()
        }
        sBinding.btnSettingOpenDownloads.setOnClickListener {
            dialog.dismiss()
            libraryUiController.showDownloadsDialog()
        }
        sBinding.btnSettingDefaultBrowser.setOnClickListener {
            dialog.dismiss()
            promptDefaultBrowser()
        }
        sBinding.btnSettingShortcuts.setOnClickListener {
            dialog.dismiss()
            showShortcutsHelpDialog()
        }
        sBinding.btnSettingUpdates.setOnClickListener {
            dialog.dismiss()
            updateUiController.showEngineUpdaterDialog()
        }
        sBinding.btnSettingDiagnostics.setOnClickListener {
            dialog.dismiss()
            showDiagnosticsDialog()
        }
    }

    private fun showDiagnosticsDialog() {
        val items = arrayOf(
            "Antigravity MCP Server",
            "Web Debug Log",
            "Crash & Diagnostic Logs"
        )
        MaterialAlertDialogBuilder(this)
            .setTitle("Developer & Diagnostics")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> showMcpServerDialog()
                    1 -> shieldUiController.showWebDebugDialog()
                    2 -> openDiagnosticsViewer()
                }
            }
            .setNegativeButton("Close", null)
            .show()
    }


    private fun showSearchEngineDialog() {
        val engines = SearchEngine.entries
        val labels = engines.map { it.label }.toTypedArray()
        val currentIdx = engines.indexOf(app.repository.searchEngine)
        MaterialAlertDialogBuilder(this)
            .setTitle("Default Search Engine")
            .setSingleChoiceItems(labels, currentIdx) { dialog, which ->
                app.repository.searchEngine = engines[which]
                dialog.dismiss()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showNewTabPageDialog() {
        val dialogBinding = DialogNewTabPageBinding.inflate(LayoutInflater.from(currentThemeContext()))
        val currentHome = app.repository.homeUrl
        val activeUrl = tabManager.activeTab()?.url.orEmpty().trim()
        val hasUsableCurrent = activeUrl.startsWith("http://", ignoreCase = true) ||
            activeUrl.startsWith("https://", ignoreCase = true)

        dialogBinding.etNewTabUrl.setText(currentHome)
        dialogBinding.rbNewTabCurrent.visibility = if (hasUsableCurrent) View.VISIBLE else View.GONE
        if (hasUsableCurrent) {
            dialogBinding.rbNewTabCurrent.text = "Use Current Page (${UrlResolver.displayHost(activeUrl).ifBlank { activeUrl }})"
        }

        val initialPresetId = when (currentHome.trim().trimEnd('/').lowercase()) {
            "https://www.google.com", "https://google.com" -> R.id.rbNewTabGoogle
            "https://duckduckgo.com" -> R.id.rbNewTabDuckDuckGo
            "https://search.brave.com" -> R.id.rbNewTabBrave
            "https://www.startpage.com", "https://startpage.com" -> R.id.rbNewTabStartpage
            "about:blank" -> R.id.rbNewTabBlank
            else -> R.id.rbNewTabCustom
        }
        dialogBinding.rgNewTabPresets.check(initialPresetId)

        var updatingProgrammatically = false
        dialogBinding.rgNewTabPresets.setOnCheckedChangeListener { _, checkedId ->
            if (updatingProgrammatically) return@setOnCheckedChangeListener
            val presetUrl = when (checkedId) {
                R.id.rbNewTabCurrent -> activeUrl
                R.id.rbNewTabGoogle -> SearchEngine.GOOGLE.homePageUrl
                R.id.rbNewTabDuckDuckGo -> SearchEngine.DUCKDUCKGO.homePageUrl
                R.id.rbNewTabBrave -> SearchEngine.BRAVE.homePageUrl
                R.id.rbNewTabStartpage -> SearchEngine.STARTPAGE.homePageUrl
                R.id.rbNewTabBlank -> UrlResolver.BLANK_PAGE_URL
                else -> return@setOnCheckedChangeListener
            }
            updatingProgrammatically = true
            dialogBinding.etNewTabUrl.setText(presetUrl)
            dialogBinding.etNewTabUrl.setSelection(presetUrl.length)
            updatingProgrammatically = false
        }

        dialogBinding.etNewTabUrl.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                if (updatingProgrammatically) return
                updatingProgrammatically = true
                dialogBinding.rgNewTabPresets.check(R.id.rbNewTabCustom)
                updatingProgrammatically = false
            }
        })

        MaterialAlertDialogBuilder(this)
            .setTitle("New Tab & Home Page")
            .setView(dialogBinding.root)
            .setNeutralButton("Reset Default") { _, _ ->
                app.repository.homeUrl = UrlResolver.DEFAULT_HOME_URL
                Toast.makeText(this, "New Tab reset to ${UrlResolver.DEFAULT_HOME_URL}", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Save") { _, _ ->
                val resolved = UrlResolver.resolveNewTabPageUrl(dialogBinding.etNewTabUrl.text?.toString().orEmpty())
                app.repository.homeUrl = resolved
                Toast.makeText(this, "New Tab page saved: $resolved", Toast.LENGTH_SHORT).show()
            }
            .show()
    }

    private fun showShortcutsHelpDialog() {
        val shortcutsText = if (com.dextop.rust.RustCore.available) {
            com.dextop.rust.RustCore.callOrNull("dex.shortcutsHelpText")?.optString("text")
        } else {
            null
        }.takeUnless { it.isNullOrBlank() } ?: """
            Tabs & Windows
            • Ctrl + T : New tab
            • Ctrl + Shift + N / P : New private tab
            • Ctrl + N : New DeX window
            • Ctrl + W / Ctrl + F4 : Close tab
            • Ctrl + Shift + T : Reopen closed tab
            • Ctrl + Shift + A : Search open tabs
            • Ctrl + Tab / Ctrl + Shift + Tab : Switch tabs
            • Ctrl + 1..9 : Jump to tab
            • Middle-click tab : Close tab
            • Right-click / Long-press tab : Pin & close left/right tabs

            Navigation & View
            • Ctrl + L / K / E / Alt + D / F6 : Focus address bar
            • Ctrl + R / F5 : Reload (Shift for hard reload)
            • Alt + Left / Alt + Right : Back / Forward
            • Alt + Home : Home page
            • Ctrl + Shift + M : Toggle Desktop / Mobile site
            • Ctrl + F : Find in page
            • Ctrl + + / Ctrl + - / Ctrl + 0 : Zoom
            • Ctrl + D : Bookmark page
            • Ctrl + Shift + B : Toggle Bookmarks Bar
            • Ctrl + H : History  |  Ctrl + J : Downloads
            • F11 : Fullscreen  |  Esc : Exit / Dismiss
        """.trimIndent()

        MaterialAlertDialogBuilder(this)
            .setTitle("Samsung DeX Keyboard Shortcuts")
            .setMessage(shortcutsText)
            .setPositiveButton("Got it", null)
            .show()
    }

    private fun updateTabStripScrollButtons() {
        // Pinned strip: always visible at the left (never scrolled away with
        // the regular strip). Size it to its content, capped at half the row
        // so a huge pinned count on a narrow window cannot starve the
        // regular strip (the pinned strip itself can then scroll internally).
        if (::pinnedTabStripAdapter.isInitialized) {
            val pinnedCount = pinnedTabStripAdapter.currentList.size
            binding.pinnedTabStripRecycler.visibility =
                if (pinnedCount == 0) View.GONE else View.VISIBLE
            if (pinnedCount > 0) {
                val rowWidth = binding.tabStripRow.width
                if (rowWidth > 0) {
                    val perTabPx = dpToPx(40)
                    val pinnedKey = "$rowWidth|$pinnedCount|$perTabPx"
                    val targetWidth = if (pinnedKey == lastPinnedWidthKey && lastPinnedWidthPx > 0) {
                        lastPinnedWidthPx
                    } else {
                        val computed = if (com.dextop.rust.RustCore.available) {
                            com.dextop.rust.RustCore.callOrNull(
                                "dex.computePinnedStripWidthPx",
                                org.json.JSONObject()
                                    .put("rowWidthPx", rowWidth)
                                    .put("pinnedCount", pinnedCount)
                                    .put("perTabPx", perTabPx)
                            )?.optInt("widthPx") ?: minOf(pinnedCount * perTabPx, (rowWidth * 0.5f).toInt())
                        } else {
                            minOf(pinnedCount * perTabPx, (rowWidth * 0.5f).toInt())
                        }
                        lastPinnedWidthKey = pinnedKey
                        lastPinnedWidthPx = computed
                        computed
                    }
                    val params = binding.pinnedTabStripRecycler.layoutParams
                    if (params.width != targetWidth) {
                        params.width = targetWidth
                        binding.pinnedTabStripRecycler.layoutParams = params
                    }
                }
            }
        }

        val recycler = binding.tabStripRecycler
        if (::tabStripAdapter.isInitialized && recycler.width > 0 && resources.displayMetrics.density > 0f) {
            val stripWidthDp = (recycler.width / resources.displayMetrics.density).toInt()
            val regularCount = tabStripAdapter.currentList.size
            if (regularCount > 0) {
                val tabWidthKey = "$stripWidthDp|$regularCount"
                if (tabWidthKey != lastTabWidthKey && com.dextop.rust.RustCore.available) {
                    val widthDp = com.dextop.rust.RustCore.nativeComputeTabWidthDp(
                        stripWidthDp,
                        regularCount,
                    )
                    if (widthDp > 0) {
                        lastTabWidthKey = tabWidthKey
                        lastTabWidthDp = widthDp
                        recycler.post {
                            if (!isFinishing && !isDestroyed) {
                                tabStripAdapter.setDynamicTabWidthDp(widthDp)
                            }
                        }
                    }
                }
            }
        }

        val canLeft = recycler.canScrollHorizontally(-1)
        val canRight = recycler.canScrollHorizontally(1)
        val hasOverflow = canLeft || canRight

        binding.btnTabScrollLeft.visibility = if (hasOverflow) View.VISIBLE else View.GONE
        binding.btnTabScrollRight.visibility = if (hasOverflow) View.VISIBLE else View.GONE
        binding.btnTabScrollLeft.isEnabled = canLeft
        binding.btnTabScrollRight.isEnabled = canRight
        binding.btnTabScrollLeft.alpha = if (canLeft) 1.0f else 0.35f
        binding.btnTabScrollRight.alpha = if (canRight) 1.0f else 0.35f

        // Pinned strip scroll buttons: only shown when pinned content overflows
        // the capped strip width (fixes arrows showing with 1-2 pinned tabs).
        if (::pinnedTabStripAdapter.isInitialized && pinnedTabStripAdapter.currentList.isNotEmpty()) {
            val pinnedRecycler = binding.pinnedTabStripRecycler
            val pinnedCanLeft = pinnedRecycler.canScrollHorizontally(-1)
            val pinnedCanRight = pinnedRecycler.canScrollHorizontally(1)
            val pinnedOverflow = pinnedCanLeft || pinnedCanRight
            binding.btnPinnedScrollLeft.visibility = if (pinnedOverflow) View.VISIBLE else View.GONE
            binding.btnPinnedScrollRight.visibility = if (pinnedOverflow) View.VISIBLE else View.GONE
            binding.btnPinnedScrollLeft.isEnabled = pinnedCanLeft
            binding.btnPinnedScrollRight.isEnabled = pinnedCanRight
            binding.btnPinnedScrollLeft.alpha = if (pinnedCanLeft) 1.0f else 0.35f
            binding.btnPinnedScrollRight.alpha = if (pinnedCanRight) 1.0f else 0.35f
        } else {
            binding.btnPinnedScrollLeft.visibility = View.GONE
            binding.btnPinnedScrollRight.visibility = View.GONE
        }
    }

    private fun showTabContextMenu(tabId: String, anchor: View, onMutated: () -> Unit = {}) {
        val tabs = tabManager.tabs.value
        val idx = tabs.indexOfFirst { it.id == tabId }
        if (idx < 0) return
        val tab = tabs[idx]

        val hasLeftTargets = TabManager.computeBulkCloseTargets(
            tabs, idx, BulkCloseDirection.LEFT
        ) { it.isPinned }.isNotEmpty()
        val hasRightTargets = TabManager.computeBulkCloseTargets(
            tabs, idx, BulkCloseDirection.RIGHT
        ) { it.isPinned }.isNotEmpty()
        val hasOtherTargets = TabManager.computeBulkCloseTargets(
            tabs, idx, BulkCloseDirection.OTHERS
        ) { it.isPinned }.isNotEmpty()

        val menu = PopupMenu(this, anchor)
        val isActiveTab = tab.id == tabManager.activeTabId.value
        menu.menu.add(0, 6, 0, "Reload tab")
        menu.menu.add(0, 7, 1, "Duplicate tab")
        if (::dexState.isInitialized && (dexState.isSamsungDex || dexState.isDeskUiMode || isInCaptionBarMode)) {
            menu.menu.add(0, 13, 2, "Open in Split View")
        }
        menu.menu.add(0, 8, 2, if (tab.isMuted) "Unmute tab" else "Mute tab")
        menu.menu.add(0, 9, 3, "Put tab to sleep").isEnabled = !isActiveTab && !tab.isHibernated
        menu.menu.add(0, 1, 4, if (tab.isPinned) "Unpin tab" else "Pin tab")
        val currentGroup = tabManager.groupFor(tab.groupId)
        menu.menu.add(0, 10, 5, if (currentGroup != null) "Group: ${currentGroup.name}…" else "Add to group…")
        if (currentGroup != null) {
            menu.menu.add(0, 11, 6, if (currentGroup.collapsed) "Expand group" else "Collapse group")
            menu.menu.add(0, 12, 7, "Close group (${currentGroup.name})")
        }
        menu.menu.add(0, 2, 8, "Close tab")
        menu.menu.add(0, 3, 9, "Close tabs to the left").isEnabled = hasLeftTargets
        menu.menu.add(0, 4, 10, "Close tabs to the right").isEnabled = hasRightTargets
        menu.menu.add(0, 5, 11, "Close other tabs").isEnabled = hasOtherTargets

        menu.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                6 -> {
                    tabManager.reloadTab(tabId, bypassCache = false)
                    onMutated()
                    true
                }
                7 -> {
                    tabManager.duplicateTab(tabId)
                    onMutated()
                    true
                }
                13 -> {
                    if (tab.url.isNotBlank()) splitViewController.open(tab.url)
                    onMutated()
                    true
                }
                8 -> {
                    val muted = tabManager.toggleMuteTab(tabId)
                    if (muted != null) {
                        Toast.makeText(
                            this,
                            if (muted) "Tab muted" else "Tab unmuted",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                    onMutated()
                    true
                }
                9 -> {
                    if (tabManager.hibernateTab(tabId)) {
                        Toast.makeText(this, "Tab put to sleep", Toast.LENGTH_SHORT).show()
                    }
                    onMutated()
                    true
                }
                1 -> {
                    val pinned = tabManager.togglePinTab(tabId)
                    if (pinned != null) {
                        Toast.makeText(
                            this,
                            if (pinned) "Tab pinned" else "Tab unpinned",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                    onMutated()
                    true
                }
                10 -> {
                    showAssignTabGroupDialog(tabId, onMutated)
                    true
                }
                11 -> {
                    tab.groupId?.let { tabManager.toggleGroupCollapsed(it) }
                    onMutated()
                    true
                }
                12 -> {
                    tab.groupId?.let { gid ->
                        val gName = tabManager.groupFor(gid)?.name ?: "group"
                        val closed = tabManager.closeTabGroup(gid)
                        showBulkCloseUndoSnackbar(closed, "\"$gName\"")
                    }
                    onMutated()
                    true
                }
                2 -> {
                    closeTabWithUndo(tabId)
                    onMutated()
                    true
                }
                3 -> {
                    val count = tabManager.closeTabsToLeft(tabId)
                    showBulkCloseUndoSnackbar(count, "to the left")
                    onMutated()
                    true
                }
                4 -> {
                    val count = tabManager.closeTabsToRight(tabId)
                    showBulkCloseUndoSnackbar(count, "to the right")
                    onMutated()
                    true
                }
                5 -> {
                    val count = tabManager.closeOtherTabs(tabId)
                    showBulkCloseUndoSnackbar(count, "other")
                    onMutated()
                    true
                }
                else -> false
            }
        }
        menu.show()
    }

    private fun showAssignTabGroupDialog(tabId: String, onMutated: () -> Unit) {
        val tab = tabManager.findTab(tabId) ?: return
        val groups = tabManager.tabGroups.value
        val palette = listOf(
            "Blue" to "#2563EB",
            "Green" to "#16A34A",
            "Amber" to "#D97706",
            "Rose" to "#E11D48",
            "Purple" to "#7E22CE",
            "Teal" to "#0D9488"
        )
        val options = buildList {
            add("+ Create new group…")
            groups.forEach { g ->
                val mark = if (tab.groupId == g.id) " ✓" else ""
                add("Group: ${g.name}$mark")
            }
            if (tab.groupId != null) add("Remove from group")
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("Tab Groups")
            .setItems(options.toTypedArray()) { _, which ->
                when {
                    which == 0 -> {
                        val container = LinearLayout(this).apply {
                            orientation = LinearLayout.VERTICAL
                            setPadding(dpToPx(20), dpToPx(12), dpToPx(20), dpToPx(4))
                        }
                        val nameInput = EditText(this).apply {
                            hint = "Group name (e.g. Work, Reading)"
                            isSingleLine = true
                        }
                        val colorSpinner = android.widget.Spinner(this).apply {
                            adapter = ArrayAdapter(
                                this@BrowserActivity,
                                android.R.layout.simple_spinner_dropdown_item,
                                palette.map { it.first }
                            )
                        }
                        container.addView(nameInput)
                        container.addView(colorSpinner)
                        MaterialAlertDialogBuilder(this)
                            .setTitle("New Tab Group")
                            .setView(container)
                            .setNegativeButton("Cancel", null)
                            .setPositiveButton("Create") { _, _ ->
                                val colorHex = palette.getOrNull(colorSpinner.selectedItemPosition)?.second ?: "#2563EB"
                                val grp = tabManager.createTabGroup(nameInput.text?.toString().orEmpty(), colorHex, tabId)
                                Toast.makeText(this, "Added to group \"${grp.name}\"", Toast.LENGTH_SHORT).show()
                                onMutated()
                            }
                            .show()
                    }
                    which <= groups.size -> {
                        val target = groups[which - 1]
                        tabManager.assignTabToGroup(tabId, target.id)
                        Toast.makeText(this, "Added to group \"${target.name}\"", Toast.LENGTH_SHORT).show()
                        onMutated()
                    }
                    else -> {
                        tabManager.assignTabToGroup(tabId, null)
                        Toast.makeText(this, "Removed from group", Toast.LENGTH_SHORT).show()
                        onMutated()
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun executeSwipeAction(action: SwipeGestureAction) {
        when (action) {
            SwipeGestureAction.DISABLED -> Unit
            SwipeGestureAction.TAB_HUB -> showSearchTabsDialog(autoFocusSearch = false)
            SwipeGestureAction.COMMAND_PALETTE -> showCommandPalette()
            SwipeGestureAction.RELOAD -> tabManager.reloadActiveTab(bypassCache = false)
            SwipeGestureAction.FOCUS_OMNIBOX -> focusOmnibox()
        }
    }

    private fun setupMobileBottomBarSwipeGestures() {
        val touchSlop = ViewConfiguration.get(this).scaledTouchSlop
        val swipeThreshold = maxOf(dpToPx(40), touchSlop * 2)
        var startX = 0f
        var startY = 0f
        var tracking = false
        val listener = View.OnTouchListener { v, event ->
            if (!bottomOmniboxMode) return@OnTouchListener false
            if (v === binding.etOmnibox && binding.etOmnibox.hasFocus()) {
                return@OnTouchListener false
            }
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startX = event.rawX
                    startY = event.rawY
                    tracking = true
                    false
                }
                MotionEvent.ACTION_UP -> {
                    if (!tracking) return@OnTouchListener false
                    tracking = false
                    val dx = event.rawX - startX
                    val dy = event.rawY - startY
                    val absDx = kotlin.math.abs(dx)
                    val absDy = kotlin.math.abs(dy)
                    when {
                        app.repository.mobileHorizontalTabSwipeEnabled &&
                            tabManager.tabs.value.size > 1 &&
                            absDx >= swipeThreshold &&
                            absDx > absDy * 1.4f -> {
                            v.performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK)
                            if (dx < 0) tabManager.selectNextTab() else tabManager.selectPreviousTab()
                            true
                        }
                        absDy >= swipeThreshold && absDy > absDx * 1.4f -> {
                            val act = if (dy < 0) app.repository.mobileSwipeUpAction else app.repository.mobileSwipeDownAction
                            if (act != SwipeGestureAction.DISABLED) {
                                v.performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK)
                                executeSwipeAction(act)
                                true
                            } else false
                        }
                        else -> false
                    }
                }
                MotionEvent.ACTION_CANCEL -> {
                    tracking = false
                    false
                }
                else -> false
            }
        }
        binding.omniboxContainer.setOnTouchListener(listener)
        binding.etOmnibox.setOnTouchListener(listener)
    }

    private fun showSearchTabsDialog(autoFocusSearch: Boolean = true) {
        val searchBinding = DialogTabSearchBinding.inflate(LayoutInflater.from(currentThemeContext()))
        lateinit var dialog: androidx.appcompat.app.AlertDialog

        var currentQuery = ""
        var selectedSegment = searchBinding.chipHubOpen.id
        var selectedGroupId: String? = null
        lateinit var adapter: TabSearchAdapter
        var currentDisplayedTabs: List<com.dextop.rust.tabs.BrowserTab> = emptyList()

        val closedAdapter = object : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
            private var closedItems: List<com.dextop.rust.tabs.ClosedTabRecord> = emptyList()
            fun submit(items: List<com.dextop.rust.tabs.ClosedTabRecord>) {
                closedItems = items
                notifyDataSetChanged()
            }
            override fun onCreateViewHolder(parent: android.view.ViewGroup, viewType: Int): RecyclerView.ViewHolder {
                val tv = android.widget.TextView(currentThemeContext()).apply {
                    val padH = dpToPx(12)
                    val padV = dpToPx(10)
                    setPadding(padH, padV, padH, padV)
                    textSize = 13f
                    setTextColor(ContextCompat.getColor(currentThemeContext(), R.color.dextop_text_primary))
                    setBackgroundResource(android.R.drawable.list_selector_background)
                    layoutParams = RecyclerView.LayoutParams(
                        android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                        android.view.ViewGroup.LayoutParams.WRAP_CONTENT
                    )
                }
                return object : RecyclerView.ViewHolder(tv) {}
            }
            override fun getItemCount(): Int = closedItems.size
            override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
                val rec = closedItems[position]
                val tv = holder.itemView as android.widget.TextView
                tv.text = "${rec.title.ifBlank { rec.url }}\n${rec.url}"
                tv.setOnClickListener {
                    tabManager.reopenClosedTabAt(position)
                    dialog.dismiss()
                }
            }
        }

        fun rebuildGroupChips() {
            val groups = tabManager.tabGroups.value
            searchBinding.tabHubGroupChips.removeAllViews()
            if (groups.isEmpty() || selectedSegment != searchBinding.chipHubGroups.id) {
                searchBinding.tabHubGroupStrip.visibility = View.GONE
                return
            }
            searchBinding.tabHubGroupStrip.visibility = View.VISIBLE
            val allChip = Chip(currentThemeContext()).apply {
                text = "All groups"
                isCheckable = true
                isChecked = selectedGroupId == null
                setOnClickListener {
                    selectedGroupId = null
                    selectedSegment = searchBinding.chipHubGroups.id
                    searchBinding.rvTabSearch.adapter = adapter
                    val tabs = tabManager.tabs.value
                    val base = tabs.filter { it.groupId != null }
                    val filtered = TabManager.filterTabsByQuery(base, currentQuery)
                    currentDisplayedTabs = filtered
                    adapter.update(filtered, tabManager.activeTabId.value)
                    searchBinding.tvTabSearchCount.text = "${filtered.size} grouped tabs"
                    searchBinding.tvTabSearchEmpty.visibility = if (filtered.isEmpty()) View.VISIBLE else View.GONE
                }
            }
            searchBinding.tabHubGroupChips.addView(allChip)
            groups.forEach { grp ->
                val chip = Chip(currentThemeContext()).apply {
                    text = grp.name
                    isCheckable = true
                    isChecked = selectedGroupId == grp.id
                    setOnClickListener {
                        selectedGroupId = grp.id
                        val tabs = tabManager.tabs.value
                        val base = tabs.filter { it.groupId == grp.id }
                        val filtered = TabManager.filterTabsByQuery(base, currentQuery)
                        currentDisplayedTabs = filtered
                        adapter.update(filtered, tabManager.activeTabId.value)
                        searchBinding.tvTabSearchCount.text = "${filtered.size} in ${grp.name}"
                        searchBinding.tvTabSearchEmpty.visibility = if (filtered.isEmpty()) View.VISIBLE else View.GONE
                    }
                }
                searchBinding.tabHubGroupChips.addView(chip)
            }
        }

        fun renderFilteredTabs(tabs: List<com.dextop.rust.tabs.BrowserTab>, activeId: String?) {
            if (selectedSegment == searchBinding.chipHubClosed.id) {
                searchBinding.tabHubGroupStrip.visibility = View.GONE
                if (searchBinding.rvTabSearch.adapter !== closedAdapter) {
                    searchBinding.rvTabSearch.adapter = closedAdapter
                }
                val closed = tabManager.closedTabs.value
                val q = currentQuery.trim().lowercase()
                val filteredClosed = if (q.isEmpty()) closed else closed.filter {
                    it.title.lowercase().contains(q) || it.url.lowercase().contains(q)
                }
                closedAdapter.submit(filteredClosed)
                searchBinding.tvTabSearchCount.text =
                    "${filteredClosed.size} recently closed · tap to restore"
                searchBinding.tvTabSearchEmpty.text = "No recently closed tabs."
                searchBinding.tvTabSearchEmpty.visibility = if (filteredClosed.isEmpty()) View.VISIBLE else View.GONE
                currentDisplayedTabs = emptyList()
                return
            }

            if (searchBinding.rvTabSearch.adapter !== adapter) {
                searchBinding.rvTabSearch.adapter = adapter
            }
            rebuildGroupChips()
            val baseTabs = when (selectedSegment) {
                searchBinding.chipHubPrivate.id -> tabs.filter { it.isPrivate }
                searchBinding.chipHubGroups.id -> tabs.filter {
                    if (selectedGroupId != null) it.groupId == selectedGroupId else it.groupId != null
                }
                else -> tabs
            }
            val filtered = TabManager.filterTabsByQuery(baseTabs, currentQuery)
            currentDisplayedTabs = filtered
            adapter.update(filtered, activeId)
            val lockSuffix = if (selectedSegment == searchBinding.chipHubPrivate.id &&
                app.adblockManager.status.value.privateLockEnabled
            ) " · 🔒 Lock ON" else ""
            searchBinding.tvTabSearchCount.text = if (currentQuery.isBlank()) {
                val noun = if (filtered.size == 1) "tab" else "tabs"
                "${filtered.size} $noun$lockSuffix"
            } else {
                val noun = if (baseTabs.size == 1) "tab" else "tabs"
                "Showing ${filtered.size} of ${baseTabs.size} $noun$lockSuffix"
            }
            searchBinding.tvTabSearchEmpty.text = "No matching tabs found."
            searchBinding.tvTabSearchEmpty.visibility = if (filtered.isEmpty()) View.VISIBLE else View.GONE
        }

        adapter = TabSearchAdapter(
            items = tabManager.tabs.value,
            activeTabId = tabManager.activeTabId.value,
            groupsProvider = { tabManager.tabGroups.value },
            onSelectTab = { tab ->
                tabManager.selectTab(tab.id)
                // Position within the regular (unpinned) strip; pinned tabs
                // live in their own always-visible strip and need no scroll.
                val pos = tabManager.tabs.value.filterNot { it.isPinned }
                    .indexOfFirst { it.id == tab.id }
                if (pos >= 0) {
                    binding.tabStripRecycler.post {
                        binding.tabStripRecycler.smoothScrollToPosition(pos)
                    }
                }
                dialog.dismiss()
            },
            onTogglePin = { tab ->
                tabManager.togglePinTab(tab.id)
                renderFilteredTabs(tabManager.tabs.value, tabManager.activeTabId.value)
            },
            onCloseTab = { tab ->
                if (tab.isPinned) {
                    Toast.makeText(this, "Unpin tab before closing", Toast.LENGTH_SHORT).show()
                } else {
                    closeTabWithUndo(tab.id)
                    renderFilteredTabs(tabManager.tabs.value, tabManager.activeTabId.value)
                }
            },
            onContextMenu = { tab, anchor ->
                showTabContextMenu(tab.id, anchor) {
                    renderFilteredTabs(tabManager.tabs.value, tabManager.activeTabId.value)
                }
            }
        )

        searchBinding.rvTabSearch.layoutManager = LinearLayoutManager(this)
        searchBinding.rvTabSearch.setHasFixedSize(true)
        searchBinding.rvTabSearch.itemAnimator = null
        searchBinding.rvTabSearch.adapter = adapter
        ItemTouchHelper(object : ItemTouchHelper.SimpleCallback(
            0,
            ItemTouchHelper.LEFT or ItemTouchHelper.RIGHT
        ) {
            override fun onMove(
                rv: RecyclerView,
                vh: RecyclerView.ViewHolder,
                target: RecyclerView.ViewHolder
            ): Boolean = false

            override fun onSwiped(vh: RecyclerView.ViewHolder, direction: Int) {
                if (selectedSegment == searchBinding.chipHubClosed.id) {
                    renderFilteredTabs(tabManager.tabs.value, tabManager.activeTabId.value)
                    return
                }
                val pos = vh.bindingAdapterPosition
                val tab = currentDisplayedTabs.getOrNull(pos)
                if (tab == null || tab.isPinned) {
                    if (tab?.isPinned == true) {
                        Toast.makeText(this@BrowserActivity, "Unpin tab before closing", Toast.LENGTH_SHORT).show()
                    }
                    adapter.notifyItemChanged(pos)
                    return
                }
                closeTabWithUndo(tab.id)
                renderFilteredTabs(tabManager.tabs.value, tabManager.activeTabId.value)
            }
        }).attachToRecyclerView(searchBinding.rvTabSearch)
        searchBinding.tabHubSegmentChips.setOnCheckedStateChangeListener { _, checkedIds ->
            selectedSegment = checkedIds.firstOrNull() ?: searchBinding.chipHubOpen.id
            if (selectedSegment != searchBinding.chipHubGroups.id) selectedGroupId = null
            renderFilteredTabs(tabManager.tabs.value, tabManager.activeTabId.value)
        }
        searchBinding.btnTabHubFire.setOnClickListener {
            dialog.dismiss()
            fireBurnController.trigger()
        }
        searchBinding.rvTabSearch.layoutParams = searchBinding.rvTabSearch.layoutParams.apply {
            height = (resources.displayMetrics.heightPixels * 0.42f).toInt().coerceIn(dpToPx(240), dpToPx(440))
        }
        renderFilteredTabs(tabManager.tabs.value, tabManager.activeTabId.value)

        searchBinding.btnTabSearchNewTab.setOnClickListener {
            dialog.dismiss()
            openNewTabFromUi()
        }
        searchBinding.btnTabSearchNewPrivate.setOnClickListener {
            dialog.dismiss()
            tabManager.openNewTab(
                initialUrl = app.repository.homeUrl,
                isPrivate = true,
                desktopMode = defaultDesktopMode()
            )
            focusOmnibox()
        }

        val observerJob = lifecycleScope.launch {
            combine(tabManager.tabs, tabManager.activeTabId, tabManager.closedTabs) { tabs, activeId, _ ->
                tabs to activeId
            }.collect { (tabs, activeId) ->
                renderFilteredTabs(tabs, activeId)
            }
        }

        searchBinding.etTabSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                currentQuery = s?.toString().orEmpty()
                renderFilteredTabs(tabManager.tabs.value, tabManager.activeTabId.value)
            }
        })

        dialog = MaterialAlertDialogBuilder(this)
            .setTitle(if (autoFocusSearch) "Search Open Tabs" else "Tabs")
            .setView(searchBinding.root)
            .setPositiveButton("Close", null)
            .setOnDismissListener { observerJob.cancel() }
            .show()
        ResponsiveDialog.apply(dialog)

        if (autoFocusSearch) {
            searchBinding.etTabSearch.requestFocus()
            showKeyboard(searchBinding.etTabSearch)
        }
    }

    private fun isDefaultBrowser(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val roleManager = getSystemService(RoleManager::class.java)
            if (roleManager != null && roleManager.isRoleAvailable(RoleManager.ROLE_BROWSER)) {
                return roleManager.isRoleHeld(RoleManager.ROLE_BROWSER)
            }
        }
        val probe = Intent(Intent.ACTION_VIEW, Uri.parse("https://example.com"))
        val resolved = packageManager.resolveActivity(probe, PackageManager.MATCH_DEFAULT_ONLY)
        return resolved?.activityInfo?.packageName == packageName
    }

    private fun promptDefaultBrowser() {
        if (isDefaultBrowser()) {
            MaterialAlertDialogBuilder(this)
                .setTitle("Default Browser")
                .setMessage("Dextop is already set as your default browser.")
                .setNegativeButton("Open System Settings") { _, _ ->
                    openDefaultAppsSettings()
                }
                .setPositiveButton("OK", null)
                .show()
            return
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val roleManager = getSystemService(RoleManager::class.java)
            if (roleManager != null && roleManager.isRoleAvailable(RoleManager.ROLE_BROWSER)) {
                runCatching {
                    val intent = roleManager.createRequestRoleIntent(RoleManager.ROLE_BROWSER)
                    requestBrowserRoleLauncher.launch(intent)
                }.onFailure {
                    openDefaultAppsSettings()
                }
                return
            }
        }
        openDefaultAppsSettings()
    }

    private fun openDefaultAppsSettings() {
        val intent = Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS)
        runCatching { startActivity(intent) }.onFailure {
            Toast.makeText(this, "Unable to open Default Apps settings", Toast.LENGTH_SHORT).show()
        }
    }

    private fun openDiagnosticsViewer() {
        // Report read/build (environment inspection) and the MediaStore export are
        // disk work; keep the click handler free of them and hop back only to launch.
        lifecycleScope.launch(Dispatchers.IO) {
            val lastReport = CrashLogger.readLastCrashReport(this@BrowserActivity)
            val report = lastReport ?: CrashLogger.buildCrashReport(
                context = this@BrowserActivity,
                kind = "DIAGNOSTIC_SNAPSHOT",
                threadName = Thread.currentThread().name,
                throwable = null,
                extraMessage = "No crashes or errors recorded in v${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}). Manual diagnostic export from browser menu."
            )
            val savedPath = runCatching {
                CrashLogger.saveToDownloadsFolder(
                    context = this@BrowserActivity,
                    fileName = "dextop-diagnostic-${System.currentTimeMillis()}.txt",
                    content = report
                )
            }.getOrElse { err ->
                "Failed to save to Download/Dextop: ${err.message}"
            }
            withContext(Dispatchers.Main) {
                if (isDestroyed || isFinishing) return@withContext
                startActivity(Intent(this@BrowserActivity, CrashActivity::class.java).apply {
                    putExtra(CrashActivity.EXTRA_REPORT, report)
                    putExtra(CrashActivity.EXTRA_SAVED_PATH, savedPath)
                })
            }
        }
    }

    override fun onMagnetLink(uri: String, isPrivate: Boolean): Boolean {
        handleMagnetUri(uri, isPrivate)
        return true
    }

    private fun handleMagnetUri(uri: String, isPrivate: Boolean) {
        if (isPrivate) {
            Toast.makeText(this, "Torrents are unavailable in Private tabs", Toast.LENGTH_LONG).show()
            return
        }
        if (app.adblockManager.status.value.activeProxy.isEnabled) {
            showTorrentProxyWarning()
            return
        }
        app.torrentManager.addMagnet(uri).onSuccess {
            Toast.makeText(
                this,
                "Fetching torrent info… choose files in Downloads",
                Toast.LENGTH_LONG
            ).show()
        }.onFailure { err ->
            Toast.makeText(this, "Invalid magnet link: ${err.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun showTorrentProxyWarning() {
        MaterialAlertDialogBuilder(this)
            .setTitle("Torrents disabled with proxy profile")
            .setMessage(
                "Torrent peers connect directly and would bypass your proxy " +
                    "profile, exposing your real IP address. Disable the proxy " +
                    "in Profiles to download torrents."
            )
            .setPositiveButton("Got it", null)
            .show()
    }

    /** Handles VIEW intents for magnet: links and .torrent files from other apps. */
    private fun handleTorrentIntent(intent: Intent?): Boolean {
        if (intent?.action != Intent.ACTION_VIEW) return false
        val data = intent.data ?: return false
        val scheme = data.scheme?.lowercase().orEmpty()
        if (scheme == "magnet") {
            handleMagnetUri(data.toString(), isPrivate = false)
            return true
        }
        val isTorrent = intent.type?.lowercase() == DownloadHelper.TORRENT_MIME ||
            data.path?.lowercase()?.endsWith(".torrent") == true
        if (!isTorrent) return false
        if (scheme != "content" && scheme != "file") {
            return false // http(s) falls through to the in-browser download flow
        }
        if (app.adblockManager.status.value.activeProxy.isEnabled) {
            showTorrentProxyWarning()
            return true
        }
        lifecycleScope.launch(Dispatchers.IO) {
            val bytes = runCatching {
                val stream = if (scheme == "content") {
                    val auth = data.authority.orEmpty()
                    if (auth == "${packageName}.fileprovider" || auth.startsWith("${packageName}.")) {
                        throw SecurityException("Refusing internal app URI")
                    }
                    contentResolver.openInputStream(data)
                } else {
                    val rawPath = data.path ?: throw IllegalArgumentException("Missing path")
                    if (GeckoPromptHelper.isBlockedAppSandboxPath(
                            rawPath = rawPath,
                            dataDir = applicationInfo.dataDir,
                            packageName = packageName
                        )
                    ) {
                        throw SecurityException("Refusing internal app file")
                    }
                    val canonical = java.io.File(rawPath).canonicalPath
                    java.io.File(canonical).inputStream()
                }
                stream?.use { DownloadHelper.readTorrentBytes(it) }
                    ?: throw IllegalArgumentException("Cannot open torrent file")
            }.getOrElse { err ->
                withContext(Dispatchers.Main) {
                    Toast.makeText(this@BrowserActivity, "Invalid torrent: ${err.message}", Toast.LENGTH_LONG).show()
                }
                return@launch
            }
            withContext(Dispatchers.Main) {
                showTorrentPickerForBytes(bytes)
            }
        }
        return true
    }

    private fun showTorrentPickerForBytes(bytes: ByteArray) {
        val metainfo = runCatching { app.torrentManager.parseTorrentBytes(bytes) }
            .getOrElse { err ->
                Toast.makeText(this, "Invalid torrent: ${err.message}", Toast.LENGTH_LONG).show()
                return
            }
        TorrentDialogs.showTorrentFilePicker(this, metainfo) { wantedFiles, seedAfterComplete ->
            app.torrentManager.addTorrentBytes(bytes, wantedFiles, seedAfterComplete)
                .onSuccess {
                    Toast.makeText(this, "Torrent downloading: ${metainfo.name}", Toast.LENGTH_SHORT).show()
                }
                .onFailure { err ->
                    Toast.makeText(this, err.message ?: "Torrent failed to start", Toast.LENGTH_LONG).show()
                }
        }
    }

    override fun onExternalDownload(response: WebResponse, pageUrl: String?, isPrivate: Boolean) {
        val contentType = response.headers.entries
            .firstOrNull { it.key.equals("content-type", ignoreCase = true) }?.value
        if (ExtensionManager.isXpiDownload(response.uri, contentType)) {
            runCatching { response.body?.close() }
            Toast.makeText(this, "Preparing Firefox extension install…", Toast.LENGTH_SHORT).show()
            app.extensionManager.installFromUri(response.uri) { result ->
                handleExtensionInstallResult(result)
            }
            return
        }
        val contentDisposition = response.headers.entries
            .firstOrNull { it.key.equals("content-disposition", ignoreCase = true) }?.value
        if (!isPrivate && DownloadHelper.isTorrentDownload(response.uri, contentType, contentDisposition)) {
            if (app.adblockManager.status.value.activeProxy.isEnabled) {
                runCatching { response.body?.close() }
                showTorrentProxyWarning()
                return
            }
            val torrentBody = response.body
            if (torrentBody != null) {
                response.setReadTimeoutMillis(60_000L)
                val torrentJob = lifecycleScope.launch(Dispatchers.IO) {
                    val bytes = runCatching { DownloadHelper.readTorrentBytes(torrentBody) }
                        .getOrElse { err ->
                            withContext(Dispatchers.Main) {
                                Toast.makeText(
                                    this@BrowserActivity,
                                    "Invalid torrent: ${err.message}",
                                    Toast.LENGTH_LONG
                                ).show()
                            }
                            return@launch
                        }
                    withContext(Dispatchers.Main) {
                        showTorrentPickerForBytes(bytes)
                    }
                }
                torrentJob.invokeOnCompletion { cause ->
                    if (cause != null) runCatching { torrentBody.close() }
                }
                return
            }
            // No live body (redirect-style response): fall through and let
            // the HTTP downloader handle it as a plain .torrent file save.
        }
        val record = DownloadHelper.enqueueDownload(
            context = this,
            response = response,
            repository = app.repository,
            refererUrl = pageUrl,
            isPrivate = isPrivate
        )
        if (record != null) {
            Toast.makeText(this, "Downloading ${record.filename}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun handleExtensionInstallResult(result: Result<WebExtension>) {
        result.onSuccess { ext ->
            val name = ext.metaData.name?.takeIf { it.isNotBlank() } ?: ext.id
            Toast.makeText(this, "Installed extension: $name", Toast.LENGTH_SHORT).show()
        }.onFailure { err ->
            Toast.makeText(
                this,
                "Extension install failed: ${err.message ?: "Invalid or unsigned add-on"}",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun showExtensionsDialog() {
        app.extensionManager.refreshExtensions()
        val extBinding = DialogExtensionsBinding.inflate(LayoutInflater.from(currentThemeContext()))
        lateinit var dialog: androidx.appcompat.app.AlertDialog

        val adapter = ExtensionsAdapter(
            items = app.extensionManager.extensions.value,
            actions = app.extensionManager.actions.value,
            onToggleEnabled = { ext, enabled ->
                app.extensionManager.setEnabled(ext, enabled)
            },
            onTogglePrivate = { ext, allowed ->
                app.extensionManager.setAllowedInPrivate(ext, allowed)
            },
            onOpenAction = { ext ->
                dialog.dismiss()
                app.extensionManager.triggerActionOrOptions(ext)
            },
            onOpenOptions = { ext ->
                dialog.dismiss()
                app.extensionManager.openOptionsPage(ext, fallbackToPopup = true)
            },
            onUninstall = { ext ->
                val label = ext.metaData.name?.takeIf { it.isNotBlank() } ?: ext.id
                MaterialAlertDialogBuilder(this)
                    .setTitle("Remove Extension?")
                    .setMessage("Uninstall $label from Dextop?")
                    .setNegativeButton("Cancel", null)
                    .setPositiveButton("Remove") { _, _ ->
                        app.extensionManager.uninstall(ext)
                    }
                    .show()
            }
        )

        extBinding.rvExtensions.layoutManager = LinearLayoutManager(this)
        extBinding.rvExtensions.setHasFixedSize(true)
        extBinding.rvExtensions.itemAnimator = null
        extBinding.rvExtensions.adapter = adapter
        extBinding.tvExtensionsEmpty.visibility =
            if (app.extensionManager.extensions.value.isEmpty()) View.VISIBLE else View.GONE

        val observerJob = lifecycleScope.launch {
            combine(app.extensionManager.extensions, app.extensionManager.actions) { list, acts ->
                list to acts
            }.collect { (list, acts) ->
                adapter.update(list, acts)
                extBinding.tvExtensionsEmpty.visibility =
                    if (list.isEmpty()) View.VISIBLE else View.GONE
            }
        }

        extBinding.btnBrowseAmo.setOnClickListener {
            dialog.dismiss()
            tabManager.openNewTab(
                initialUrl = "https://addons.mozilla.org/en-US/firefox/",
                isPrivate = false,
                desktopMode = true,
                select = true
            )
        }

        extBinding.btnInstallXpiFile.setOnClickListener {
            suppressPipAutoEnter()
            runCatching {
                pickXpiLauncher.launch(
                    arrayOf(
                        "application/x-xpinstall",
                        "application/zip",
                        "application/octet-stream",
                        "*/*"
                    )
                )
            }.onFailure { err ->
                restorePipAutoEnter()
                Toast.makeText(this, "Unable to open file picker: ${err.message}", Toast.LENGTH_SHORT).show()
            }
        }

        extBinding.btnPopularAddons.setOnClickListener {
            showPopularAddonsDialog()
        }

        extBinding.btnInstallExtUrl.setOnClickListener {
            val raw = extBinding.etExtensionUrl.text?.toString().orEmpty().trim()
            if (raw.isEmpty()) {
                Toast.makeText(this, "Enter an AMO link, slug, or .xpi URL", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            installExtensionFromSlugOrUrl(raw) {
                extBinding.etExtensionUrl.setText("")
            }
        }

        dialog = MaterialAlertDialogBuilder(this)
            .setTitle("Firefox Extensions")
            .setView(extBinding.root)
            .setPositiveButton("Close", null)
            .setOnDismissListener { observerJob.cancel() }
            .show()
        ResponsiveDialog.apply(dialog)
    }

    private fun showPopularAddonsDialog() {
        val recommendations = ExtensionManager.RECOMMENDED_ADDONS
        val labels = recommendations.map { "${it.title} — ${it.summary}" }.toTypedArray()
        MaterialAlertDialogBuilder(this)
            .setTitle("Popular Firefox Add-ons")
            .setItems(labels) { _, which ->
                val chosen = recommendations[which]
                installExtensionFromSlugOrUrl(chosen.slug)
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun installExtensionFromSlugOrUrl(slugOrUrl: String, onStarted: () -> Unit = {}) {
        Toast.makeText(this, "Resolving Firefox extension package…", Toast.LENGTH_SHORT).show()
        lifecycleScope.launch {
            val resolved = app.extensionManager.resolveAmoXpiUrl(slugOrUrl)
            if (resolved.isNullOrBlank()) {
                Toast.makeText(
                    this@BrowserActivity,
                    "Could not find extension package for \"$slugOrUrl\"",
                    Toast.LENGTH_LONG
                ).show()
                return@launch
            }
            onStarted()
            app.extensionManager.installFromUri(resolved) { result ->
                handleExtensionInstallResult(result)
            }
        }
    }

    override fun showExtensionInstallPrompt(
        extension: WebExtension,
        permissions: Array<out String>,
        origins: Array<out String>,
        dataCollectionPermissions: Array<out String>,
        result: GeckoResult<WebExtension.PermissionPromptResponse>
    ) {
        if (isFinishing || isDestroyed) {
            result.complete(WebExtension.PermissionPromptResponse(false, false, false))
            return
        }
        val meta = extension.metaData
        val title = meta.name?.takeIf { it.isNotBlank() } ?: extension.id
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dpToPx(20), dpToPx(8), dpToPx(20), 0)
        }
        val allowPrivateCheck = CheckBox(this).apply {
            text = "Allow this extension in Private tabs"
            isChecked = false
        }
        val permLines = buildString {
            append("Add \"$title\" (${meta.version})?\n\n")
            val combined = (permissions.toList() + origins.toList()).distinct().take(10)
            if (combined.isNotEmpty()) {
                append("Requested permissions:\n")
                combined.forEach { append("• $it\n") }
            } else {
                append("No special site permissions requested.\n")
            }
        }
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle("Add Firefox Extension")
            .setMessage(permLines.trim())
            .setView(container.apply { addView(allowPrivateCheck) })
            .setPositiveButton("Add") { _, _ ->
                result.complete(
                    WebExtension.PermissionPromptResponse(
                        true,
                        allowPrivateCheck.isChecked,
                        true
                    )
                )
            }
            .setNegativeButton("Cancel") { _, _ ->
                result.complete(WebExtension.PermissionPromptResponse(false, false, false))
            }
            .setOnCancelListener {
                result.complete(WebExtension.PermissionPromptResponse(false, false, false))
            }
            .show()

        meta.icon.getBitmap(96).accept(
            { bmp ->
                if (bmp != null && dialog.isShowing) {
                    dialog.setIcon(android.graphics.drawable.BitmapDrawable(resources, bmp))
                }
            },
            { _ -> }
        )
    }

    override fun showExtensionPermissionPrompt(
        title: String,
        extension: WebExtension,
        permissions: Array<out String>,
        origins: Array<out String>,
        result: GeckoResult<AllowOrDeny>
    ) {
        if (isFinishing || isDestroyed) {
            result.complete(AllowOrDeny.DENY)
            return
        }
        val name = extension.metaData.name?.takeIf { it.isNotBlank() } ?: extension.id
        val combined = (permissions.toList() + origins.toList()).distinct().take(10)
        val body = buildString {
            append("$name requests additional permissions:\n\n")
            combined.forEach { append("• $it\n") }
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(title)
            .setMessage(body.trim())
            .setPositiveButton("Allow") { _, _ -> result.complete(AllowOrDeny.ALLOW) }
            .setNegativeButton("Deny") { _, _ -> result.complete(AllowOrDeny.DENY) }
            .setOnCancelListener { result.complete(AllowOrDeny.DENY) }
            .show()
    }

    override fun openExtensionTab(url: String?, select: Boolean, openSession: Boolean): GeckoSession {
        if (select) {
            val popupToDismiss = activeExtensionPopupDialog
            activeExtensionPopupDialog = null
            binding.rootContainer.post { popupToDismiss?.dismiss() }
        }
        return tabManager.openExtensionTab(
            initialUrl = url,
            desktopMode = defaultDesktopMode(),
            select = select,
            openSession = openSession
        )
    }

    override fun openExtensionPopupSession(
        extension: WebExtension,
        session: GeckoSession,
        initialUrl: String?
    ) {
        if (isFinishing || isDestroyed) {
            if (session.isOpen) runCatching { session.close() }
            return
        }
        activeExtensionPopupDialog?.dismiss()

        val title = extension.metaData.name?.takeIf { it.isNotBlank() } ?: "Extension"
        var currentPopupUrl = initialUrl
        val geckoView = GeckoView(this).apply {
            // Use TextureView backend so extension popups composite reliably above the main SurfaceView on DeX.
            setViewBackend(GeckoView.BACKEND_TEXTURE_VIEW)
            defaultFocusHighlightEnabled = false
        }
        promptHelper.attachToSession(session)
        geckoView.setSession(session)

        val progressBar = android.widget.ProgressBar(
            this,
            null,
            android.R.attr.progressBarStyleHorizontal
        ).apply {
            isIndeterminate = true
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dpToPx(3)
            )
        }

        val actionBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.END or android.view.Gravity.CENTER_VERTICAL
            setPadding(dpToPx(8), dpToPx(2), dpToPx(8), dpToPx(2))
        }

        val hasOptionsPage = !extension.metaData.optionsPageUrl.isNullOrBlank()
        val accentColor = ContextCompat.getColor(this, R.color.dextop_accent)
        val btnDashboard = android.widget.Button(
            this,
            null,
            android.R.attr.borderlessButtonStyle
        ).apply {
            text = "Dashboard"
            textSize = 12f
            setTextColor(accentColor)
            visibility = if (hasOptionsPage) View.VISIBLE else View.GONE
        }
        val btnOpenInTab = android.widget.Button(
            this,
            null,
            android.R.attr.borderlessButtonStyle
        ).apply {
            text = "Open in Tab"
            textSize = 12f
            setTextColor(accentColor)
        }
        actionBar.addView(btnDashboard)
        actionBar.addView(btnOpenInTab)

        val popupHeight = (resources.displayMetrics.heightPixels * 0.62f)
            .roundToInt()
            .coerceIn(dpToPx(340), dpToPx(560))

        val geckoviewWrapper = FrameLayout(this).apply {
            addView(
                geckoView,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    popupHeight
                )
            )
        }

        val rootContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(progressBar)
            addView(actionBar)
            addView(geckoviewWrapper)
        }

        val popupDialog = MaterialAlertDialogBuilder(this)
            .setTitle(title)
            .setView(rootContainer)
            .setPositiveButton("Close", null)
            .setOnDismissListener { dialog ->
                if (activeExtensionPopupDialog === dialog) {
                    activeExtensionPopupDialog = null
                }
                geckoView.releaseSession()
                app.extensionManager.unbindSessionDelegates(session)
                promptHelper.resetSessionPromptState(session)
                runCatching {
                    session.progressDelegate = null
                    session.contentDelegate = null
                    session.navigationDelegate = null
                    session.promptDelegate = null
                    session.permissionDelegate = null
                    session.close()
                }
            }
            .create()

        activeExtensionPopupDialog = popupDialog

        btnDashboard.setOnClickListener {
            geckoView.post { popupDialog.dismiss() }
            app.extensionManager.openOptionsPage(extension, fallbackToPopup = false)
        }
        btnOpenInTab.setOnClickListener {
            val targetUrl = currentPopupUrl
                ?: extension.metaData.optionsPageUrl
                ?: extension.metaData.baseUrl
            if (!targetUrl.isNullOrBlank()) {
                geckoView.post { popupDialog.dismiss() }
                tabManager.openNewTab(
                    initialUrl = targetUrl,
                    isPrivate = false,
                    desktopMode = defaultDesktopMode(),
                    select = true
                )
            } else {
                Toast.makeText(this, "Popup URL is still loading…", Toast.LENGTH_SHORT).show()
            }
        }

        session.progressDelegate = object : GeckoSession.ProgressDelegate {
            override fun onPageStart(session: GeckoSession, url: String) {
                currentPopupUrl = url
                progressBar.visibility = View.VISIBLE
            }

            override fun onPageStop(session: GeckoSession, success: Boolean) {
                progressBar.visibility = View.GONE
            }
        }
        session.contentDelegate = object : GeckoSession.ContentDelegate {
            override fun onCloseRequest(session: GeckoSession) {
                geckoView.post { popupDialog.dismiss() }
            }
        }
        session.navigationDelegate = object : GeckoSession.NavigationDelegate {
            override fun onLocationChange(
                session: GeckoSession,
                url: String?,
                perms: MutableList<GeckoSession.PermissionDelegate.ContentPermission>,
                hasUserGesture: Boolean
            ) {
                if (!url.isNullOrBlank()) {
                    currentPopupUrl = url
                }
            }

            override fun onLoadRequest(
                session: GeckoSession,
                request: GeckoSession.NavigationDelegate.LoadRequest
            ): GeckoResult<AllowOrDeny>? {
                if (request.target == GeckoSession.NavigationDelegate.TARGET_WINDOW_NEW) {
                    tabManager.openNewTab(
                        initialUrl = request.uri,
                        isPrivate = false,
                        desktopMode = defaultDesktopMode(),
                        select = true
                    )
                    geckoView.post { popupDialog.dismiss() }
                    return GeckoResult.deny()
                }
                return null
            }

            override fun onNewSession(
                session: GeckoSession,
                uri: String
            ): GeckoResult<GeckoSession> {
                val next = tabManager.openExtensionTab(
                    initialUrl = uri,
                    desktopMode = defaultDesktopMode(),
                    select = true,
                    openSession = false
                )
                geckoView.post { popupDialog.dismiss() }
                return GeckoResult.fromValue(next)
            }

            override fun onLoadError(
                session: GeckoSession,
                uri: String?,
                error: org.mozilla.geckoview.WebRequestError
            ): GeckoResult<String>? {
                progressBar.visibility = View.GONE
                CrashLogger.logNonFatal(
                    this@BrowserActivity,
                    "ExtensionPopupLoadError",
                    null,
                    "ext=${extension.id}, uri=$uri, code=${error.code}, category=${error.category}"
                )
                Toast.makeText(
                    this@BrowserActivity,
                    "Extension popup load issue (code ${error.code})",
                    Toast.LENGTH_SHORT
                ).show()
                return null
            }
        }

        if (!initialUrl.isNullOrBlank()) {
            session.loadUri(initialUrl)
        }

        popupDialog.show()
        popupDialog.window?.let { win ->
            val maxDialogWidth = dpToPx(520)
            val screenWidth = (resources.displayMetrics.widthPixels * 0.92f).roundToInt()
            win.setLayout(
                minOf(maxDialogWidth, screenWidth),
                android.view.WindowManager.LayoutParams.WRAP_CONTENT
            )
            win.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        }
    }

    override fun activateExtensionSessionTab(session: GeckoSession): Boolean {
        val activated = tabManager.updateTabFromExtension(session, active = true)
        if (activated) {
            dismissExtensionPopup()
        }
        return activated
    }

    override fun closeExtensionSessionTab(session: GeckoSession): Boolean =
        tabManager.closeTabBySession(session, defaultDesktopMode())

    override fun activeExtensionTargetSession(): GeckoSession? = tabManager.activeTab()?.session

    override fun dismissExtensionPopup() {
        val popup = activeExtensionPopupDialog ?: return
        activeExtensionPopupDialog = null
        binding.rootContainer.post { popup.dismiss() }
    }

    override fun notifyExtensionEvent(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    override fun browserTabManager(): TabManager = tabManager

    override fun captureViewportBitmap(): GeckoResult<Bitmap>? = binding.geckoView.capturePixels()

    private fun isCurrentDesktopEnv(): Boolean =
        dexState.isSamsungDex ||
            dexState.isDeskUiMode ||
            dexState.hasExternalDisplay ||
            dexState.hasHardwareKeyboardOrMouse ||
            dexState.isWideViewport ||
            isInCaptionBarMode

    override fun defaultDesktopMode(): Boolean {
        val isDesktopEnv = isCurrentDesktopEnv()
        return TabManager.resolveEffectiveDesktopMode(
            preference = app.repository.desktopModePreference,
            isDesktopEnv = isDesktopEnv,
            scopedChoice = app.repository.desktopSiteChoiceFor(isDesktopEnv),
            recordIsDesktop = null
        )
    }

    private fun showMcpServerDialog() {
        val mcpBinding = DialogMcpBinding.inflate(LayoutInflater.from(currentThemeContext()))

        fun renderMcpState() {
            val s = app.mcpServer.state.value
            mcpBinding.tvMcpStatus.text = if (s.running) {
                "Running on ${s.endpointUrl}"
            } else {
                "MCP Server stopped"
            }
            mcpBinding.switchMcpEnabled.setOnCheckedChangeListener(null)
            mcpBinding.switchMcpEnabled.isChecked = s.running
            mcpBinding.switchMcpEnabled.setOnCheckedChangeListener { _, isChecked ->
                if (isChecked) {
                    app.mcpServer.start()
                } else {
                    app.mcpServer.stop(disablePref = true)
                }
                DextopMcpService.syncServiceState(this, app.mcpServer.state.value)
                renderMcpState()
            }

            mcpBinding.switchMcpAuth.setOnCheckedChangeListener(null)
            mcpBinding.switchMcpAuth.isChecked = s.requireAuth
            mcpBinding.switchMcpAuth.setOnCheckedChangeListener { _, isChecked ->
                app.mcpServer.setRequireAuth(isChecked)
                renderMcpState()
            }

            mcpBinding.switchMcpKeepAlive.setOnCheckedChangeListener(null)
            mcpBinding.switchMcpKeepAlive.isChecked = s.keepAliveBackground
            mcpBinding.switchMcpKeepAlive.setOnCheckedChangeListener { _, isChecked ->
                app.mcpServer.setKeepAliveBackground(isChecked)
                DextopMcpService.syncServiceState(this, app.mcpServer.state.value)
                renderMcpState()
            }

            mcpBinding.tvMcpConfigPreview.text = DextopMcpServer.buildAntigravityConfigSnippet(s)
        }

        renderMcpState()

        mcpBinding.btnMcpCopyUrl.setOnClickListener {
            copyToClipboard("Dextop MCP URL", app.mcpServer.state.value.endpointUrl)
        }
        mcpBinding.btnMcpCopyAuth.setOnClickListener {
            val s = app.mcpServer.state.value
            if (!s.requireAuth || s.authToken.isBlank()) {
                Toast.makeText(this, "Bearer auth is disabled", Toast.LENGTH_SHORT).show()
            } else {
                copyToClipboard("MCP Auth Header", "Bearer ${s.authToken}", isSensitive = true)
            }
        }
        mcpBinding.btnMcpCopyJson.setOnClickListener {
            val snippet = DextopMcpServer.buildAntigravityConfigSnippet(app.mcpServer.state.value)
            copyToClipboard("mcp_config.json", snippet, isSensitive = true)
        }
        mcpBinding.btnMcpRegenToken.setOnClickListener {
            app.mcpServer.regenerateToken()
            renderMcpState()
            Toast.makeText(this, "Generated new Bearer token", Toast.LENGTH_SHORT).show()
        }

        MaterialAlertDialogBuilder(this)
            .setTitle("Antigravity Go MCP Server")
            .setView(mcpBinding.root)
            .setPositiveButton("Done", null)
            .show()
    }

    override fun onContextMenuRequested(
        tab: BrowserTab,
        screenX: Int,
        screenY: Int,
        element: GeckoSession.ContentDelegate.ContextElement
    ) {
        if (isFinishing || isDestroyed) return
        val actions = mutableListOf<Pair<String, () -> Unit>>()
        val linkUri = element.linkUri
        val srcUri = element.srcUri

        if (!linkUri.isNullOrBlank()) {
            actions += "Open link in new tab" to {
                tabManager.openNewTab(
                    initialUrl = linkUri,
                    isPrivate = tab.isPrivate,
                    desktopMode = tab.isDesktopMode,
                    select = false
                )
            }
            actions += "Open link in private tab" to {
                tabManager.openNewTab(
                    initialUrl = linkUri,
                    isPrivate = true,
                    desktopMode = tab.isDesktopMode,
                    select = true
                )
            }
            if (linkUri.startsWith("http://", ignoreCase = true) ||
                linkUri.startsWith("https://", ignoreCase = true)
            ) {
                actions += "Open link in new DeX window" to {
                    val intent = Intent(this, BrowserActivity::class.java).apply {
                        action = Intent.ACTION_VIEW
                        data = Uri.parse(linkUri)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
                    }
                    startActivity(intent)
                }
            }
            actions += "Copy link address" to { copyToClipboard("Link", linkUri) }
            actions += "Download link" to {
                val record = DownloadHelper.enqueueDirectUrl(
                    context = this,
                    url = linkUri,
                    refererUrl = tab.url,
                    isPrivate = tab.isPrivate
                )
                if (record != null) {
                    Toast.makeText(this, "Downloading ${record.filename}", Toast.LENGTH_SHORT).show()
                }
            }
            actions += "Download with mirrors…" to {
                val mirrorInput = EditText(this).apply {
                    hint = "Mirror URLs, one per line"
                    minLines = 3
                }
                MaterialAlertDialogBuilder(this)
                    .setTitle("Download with mirrors")
                    .setMessage(
                        "Primary: $linkUri\n" +
                            "Add alternate URLs of the same file, one per line. " +
                            "Segments are fetched across sources after an identity check."
                    )
                    .setView(mirrorInput)
                    .setNegativeButton("Cancel", null)
                    .setPositiveButton("Download") { _, _ ->
                        val mirrors = mirrorInput.text?.toString().orEmpty()
                            .lineSequence()
                            .map { it.trim() }
                            .filter { it.isNotBlank() }
                            .toList()
                        val record = DownloadHelper.enqueueDirectUrl(
                            context = this,
                            url = linkUri,
                            refererUrl = tab.url,
                            isPrivate = tab.isPrivate,
                            mirrorUrls = mirrors
                        )
                        if (record != null) {
                            Toast.makeText(
                                this,
                                "Downloading ${record.filename} (+${mirrors.size} mirrors)",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    }
                    .show()
            }
        }

        if (!srcUri.isNullOrBlank()) {
            actions += "Open media in new tab" to {
                tabManager.openNewTab(
                    initialUrl = srcUri,
                    isPrivate = tab.isPrivate,
                    desktopMode = tab.isDesktopMode,
                    select = true
                )
            }
            actions += "Copy media address" to { copyToClipboard("Media URL", srcUri) }
            actions += "Download media" to {
                val record = DownloadHelper.enqueueDirectUrl(
                    context = this,
                    url = srcUri,
                    refererUrl = tab.url,
                    isPrivate = tab.isPrivate
                )
                if (record != null) {
                    Toast.makeText(this, "Downloading ${record.filename}", Toast.LENGTH_SHORT).show()
                }
            }
        }

        if (actions.isEmpty()) return

        val labels = actions.map { it.first }.toTypedArray()
        MaterialAlertDialogBuilder(this)
            .setTitle(linkUri ?: srcUri)
            .setItems(labels) { _, which -> actions[which].second.invoke() }
            .show()
    }

    private fun copyToClipboard(label: String, text: String, isSensitive: Boolean = false) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        val clip = ClipData.newPlainText(label, text).apply {
            if (isSensitive && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                description.extras = PersistableBundle().apply {
                    putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
                }
            }
        }
        cm.setPrimaryClip(clip)
        Toast.makeText(this, "Copied to clipboard", Toast.LENGTH_SHORT).show()
    }

    override fun onFullScreenChanged(tab: BrowserTab, fullScreen: Boolean) {
        if (tab.id == tabManager.activeTab()?.id) {
            setFullscreen(fullScreen)
        }
    }

    override fun onExternalUriNavigation(uri: String): Boolean {
        val lower = uri.trim().lowercase()
        if (lower.startsWith("file:") ||
            lower.startsWith("content:") ||
            lower.startsWith("javascript:") ||
            lower.startsWith("data:")
        ) {
            return false
        }
        return runCatching {
            val intent = Intent.parseUri(uri, Intent.URI_INTENT_SCHEME).apply {
                component = null
                selector = null
                clipData = null
                addCategory(Intent.CATEGORY_BROWSABLE)
                removeFlags(
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or
                        Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                        Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or
                        Intent.FLAG_GRANT_PREFIX_URI_PERMISSION
                )
            }
            val dataScheme = intent.data?.scheme?.lowercase().orEmpty()
            if (dataScheme == "file" || dataScheme == "content" ||
                dataScheme == "javascript" || dataScheme == "data"
            ) {
                return@runCatching false
            }
            if (intent.`package` == packageName) {
                intent.`package` = null
            }
            val fallbackUrl = intent.getStringExtra("browser_fallback_url")?.trim()
                ?.takeIf {
                    it.startsWith("http://", ignoreCase = true) ||
                        it.startsWith("https://", ignoreCase = true)
                }
            val resolvedHandler = packageManager.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)
            if (resolvedHandler == null) {
                if (fallbackUrl != null) {
                    tabManager.loadInActiveTab(fallbackUrl)
                    return@runCatching true
                }
                return@runCatching false
            }
            if (isFinishing || isDestroyed) return@runCatching false
            val targetLabel = intent.`package` ?: intent.scheme ?: "external app"
            MaterialAlertDialogBuilder(this)
                .setTitle("Open in External App?")
                .setMessage("Allow opening $targetLabel link outside Dextop?")
                .setPositiveButton("Open") { _, _ ->
                    runCatching { startActivity(intent) }.onFailure {
                        if (fallbackUrl != null) {
                            tabManager.loadInActiveTab(fallbackUrl)
                        } else {
                            Toast.makeText(this, "No app available to open link", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
                .setNegativeButton("Cancel", null)
                .show()
            true
        }.getOrDefault(false)
    }

    override fun onPopupBlocked(tab: BrowserTab, uri: String) {
        if (isFinishing || isDestroyed) return
        val cleanUri = uri.trim()
        if (cleanUri.isBlank()) return
        val snack = Snackbar.make(binding.rootContainer, "Popup blocked", Snackbar.LENGTH_LONG)
            .setAction("Allow") {
                tabManager.openNewTab(
                    initialUrl = cleanUri,
                    isPrivate = tab.isPrivate,
                    desktopMode = tab.isDesktopMode,
                    select = true,
                    openAdjacent = true
                )
            }
        if (binding.mobileBottomBar.visibility == View.VISIBLE) {
            snack.setAnchorView(binding.mobileBottomBar)
        }
        snack.show()
    }

    override fun resetSessionPromptState(session: GeckoSession) {
        promptHelper.resetSessionPromptState(session)
    }

    override fun attachPromptDelegate(session: GeckoSession) {
        promptHelper.attachToSession(session)
    }

    override fun attachPermissionDelegate(session: GeckoSession) {
        // Attached together in GeckoPromptHelper.attachToSession
    }

    override fun onSessionCreated(session: GeckoSession) {
        app.extensionManager.bindSessionDelegates(session)
    }

    override fun onSessionClosed(session: GeckoSession) {
        app.extensionManager.unbindSessionDelegates(session)
    }
}
