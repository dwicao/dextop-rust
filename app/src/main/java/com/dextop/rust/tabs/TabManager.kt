package com.dextop.rust.tabs

import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import com.dextop.rust.BuildConfig
import com.dextop.rust.RustCore
import org.json.JSONArray
import org.json.JSONObject
import com.dextop.rust.adblock.AdblockManager
import com.dextop.rust.adblock.AdblockRuleMatcher
import com.dextop.rust.adblock.FingerprintProfileEngine
import com.dextop.rust.adblock.FingerprintingMode
import com.dextop.rust.adblock.IdentityProfilePreset
import com.dextop.rust.crash.CrashLogger
import com.dextop.rust.crash.WebDebugLogger
import com.dextop.rust.data.BrowserRepository
import com.dextop.rust.data.SavedSessionSnapshot
import com.dextop.rust.data.SavedTabRecord
import com.dextop.rust.data.TabGroup
import com.dextop.rust.data.UrlResolver
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.mozilla.geckoview.AllowOrDeny
import org.mozilla.geckoview.ContentBlocking
import org.mozilla.geckoview.ExperimentalGeckoViewApi
import org.mozilla.geckoview.GeckoPreferenceController
import org.mozilla.geckoview.GeckoResult
import org.mozilla.geckoview.GeckoRuntime
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.GeckoSessionSettings
import org.mozilla.geckoview.MediaSession
import org.mozilla.geckoview.WebRequestError
import org.mozilla.geckoview.WebResponse
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException

interface TabSessionCallbacks {
    fun onExternalDownload(response: WebResponse, pageUrl: String? = null, isPrivate: Boolean = false)
    fun onContextMenuRequested(
        tab: BrowserTab,
        screenX: Int,
        screenY: Int,
        element: GeckoSession.ContentDelegate.ContextElement
    )
    fun onFullScreenChanged(tab: BrowserTab, fullScreen: Boolean)
    fun onExternalUriNavigation(uri: String): Boolean
    fun onMagnetLink(uri: String, isPrivate: Boolean): Boolean = false
    fun onPopupBlocked(tab: BrowserTab, uri: String) {}
    fun attachPromptDelegate(session: GeckoSession)
    fun attachPermissionDelegate(session: GeckoSession)
    fun resetSessionPromptState(session: GeckoSession) {}
    fun onSessionCreated(session: GeckoSession)
    fun onSessionClosed(session: GeckoSession)
}

enum class BulkCloseDirection {
    LEFT,
    RIGHT,
    OTHERS
}

/** Routing decision for a mouse back/forward key press; see TabManager.resolveMouseBackForwardAction. */
enum class MouseBackForwardAction {
    NAVIGATE_BACK,
    NAVIGATE_FORWARD,
    DISMISS_OVERLAY,
    CONSUME_NOOP,
    PASS_THROUGH
}

enum class HistoryNavDirection {
    BACK,
    FORWARD
}

/**
 * Manages browser tabs, GeckoSession lifecycles, closed-tab recovery, and per-tab DeX settings.
 */
/** Pure-data snapshot of the fields hibernation policy needs (unit-testable). */
data class HibernateCandidate(
    val id: String,
    val isActive: Boolean,
    val isPinned: Boolean,
    val isLoading: Boolean,
    val isMediaPlaying: Boolean,
    val lastActiveAtMs: Long
)

class TabManager(
    context: Context,
    private val runtime: GeckoRuntime,
    private val adblockManager: AdblockManager,
    private val repository: BrowserRepository,
    private val callbacks: TabSessionCallbacks
) {
    private val uiContext = context
    private val appContext = context.applicationContext
    private val tabScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val _tabs = MutableStateFlow<List<BrowserTab>>(emptyList())
    val tabs: StateFlow<List<BrowserTab>> = _tabs.asStateFlow()

    private val _activeTabId = MutableStateFlow<String?>(null)
    val activeTabId: StateFlow<String?> = _activeTabId.asStateFlow()

    private val _tabGroups = MutableStateFlow<List<TabGroup>>(emptyList())
    val tabGroups: StateFlow<List<TabGroup>> = _tabGroups.asStateFlow()

    fun groupFor(groupId: String?): TabGroup? =
        if (groupId.isNullOrBlank()) null else _tabGroups.value.firstOrNull { it.id == groupId }

    fun createTabGroup(name: String, colorHex: String, initialTabId: String? = null): TabGroup {
        val cleanName = name.trim().ifBlank { "Group ${_tabGroups.value.size + 1}" }.take(24)
        val group = TabGroup(
            id = java.util.UUID.randomUUID().toString(),
            name = cleanName,
            colorHex = colorHex.ifBlank { "#2563EB" },
            collapsed = false
        )
        _tabGroups.value = _tabGroups.value + group
        if (initialTabId != null) {
            updateTab(initialTabId) { it.copy(groupId = group.id) }
        }
        schedulePersistOpenTabs()
        return group
    }

    fun assignTabToGroup(tabId: String, groupId: String?) {
        val targetGroup = if (groupId.isNullOrBlank()) null else groupFor(groupId)?.id
        updateTab(tabId) { it.copy(groupId = targetGroup) }
        pruneEmptyGroups()
        schedulePersistOpenTabs()
    }

    fun toggleGroupCollapsed(groupId: String): Boolean? {
        val current = _tabGroups.value.toMutableList()
        val idx = current.indexOfFirst { it.id == groupId }
        if (idx < 0) return null
        val updated = current[idx].copy(collapsed = !current[idx].collapsed)
        current[idx] = updated
        _tabGroups.value = current
        schedulePersistOpenTabs()
        return updated.collapsed
    }

    fun renameTabGroup(groupId: String, newName: String, newColorHex: String? = null) {
        val current = _tabGroups.value.toMutableList()
        val idx = current.indexOfFirst { it.id == groupId }
        if (idx < 0) return
        val old = current[idx]
        current[idx] = old.copy(
            name = newName.trim().ifBlank { old.name }.take(24),
            colorHex = newColorHex?.ifBlank { old.colorHex } ?: old.colorHex
        )
        _tabGroups.value = current
        schedulePersistOpenTabs()
    }

    fun closeTabGroup(groupId: String, defaultDesktopMode: Boolean = repository.desktopModePreference != com.dextop.rust.dex.DesktopModePreference.MOBILE): Int {
        val current = _tabs.value
        val toClose = current.filter { it.groupId == groupId && !it.isPinned }
        val closingIds = toClose.mapTo(HashSet()) { it.id }
        val remaining = current.filterNot { it.id in closingIds }
        var pushed = 0
        toClose.forEach { closing ->
            if (!closing.isPrivate && closing.url.isNotBlank()) {
                closedTabStack.addFirst(
                    ClosedTabRecord(
                        url = closing.url,
                        title = closing.title,
                        isPrivate = false,
                        isDesktopMode = closing.isDesktopMode
                    )
                )
                if (closedTabStack.size > 20) closedTabStack.removeLast()
                pushed++
            }
        }
        syncClosedTabsFlow()
        _tabGroups.value = _tabGroups.value.filterNot { it.id == groupId }
        val cleanedRemaining = remaining.map { if (it.groupId == groupId) it.copy(groupId = null) else it }
        closingIds.forEach { cleanupTabState(it) }
        if (cleanedRemaining.isEmpty()) {
            _tabs.value = emptyList()
            setActiveTabInternal(null)
            openNewTab(
                initialUrl = repository.homeUrl,
                isPrivate = false,
                desktopMode = defaultDesktopMode,
                select = true
            )
        } else {
            val activeWasClosed = _activeTabId.value in closingIds
            _tabs.value = cleanedRemaining
            if (activeWasClosed) {
                setActiveTabInternal(cleanedRemaining.first().id)
            } else {
                schedulePersistOpenTabs()
            }
        }
        pruneEmptyGroups()
        toClose.forEach { closing ->
            clearSessionDelegates(closing.session)
            callbacks.onSessionClosed(closing.session)
            runCatching { closing.session.close() }
        }
        schedulePersistOpenTabs()
        return pushed
    }

    private fun pruneEmptyGroups() {
        val used = _tabs.value.mapNotNull { it.groupId }.toSet()
        if (_tabGroups.value.any { it.id !in used }) {
            _tabGroups.value = _tabGroups.value.filter { it.id in used }
        }
    }

    private val closedTabStack = ArrayDeque<ClosedTabRecord>()
    private val pendingHistoryNav = mutableMapOf<String, Pair<HistoryNavDirection, Long>>()
    private val _closedTabs = MutableStateFlow<List<ClosedTabRecord>>(emptyList())
    val closedTabs: StateFlow<List<ClosedTabRecord>> = _closedTabs.asStateFlow()

    private fun syncClosedTabsFlow() {
        _closedTabs.value = closedTabStack.toList()
    }
    private val recentDesktopRewrites = mutableMapOf<String, Pair<String, Long>>()
    private val recentPopupTimestamps = mutableMapOf<String, ArrayDeque<Long>>()
    // Tabs created by NavigationDelegate.onNewSession (window.open /
    // target=_blank). Their sessions must be returned to GeckoView
    // UNOPENED (Gecko opens them and links them to the opener), so they
    // are only selected once their first page starts loading.
    private val pendingPopupTabIds = mutableSetOf<String>()
    private val activeMediaSessions = ConcurrentHashMap<String, MediaSession>()
    // Real video dimensions per tab, from MediaSession.ElementMetadata
    // (delivered on fullscreen transitions). Used for the PiP aspect
    // ratio; entries are pruned against live tabs on read.
    private val mediaVideoDims = ConcurrentHashMap<String, Pair<Int, Int>>()
    private val mediaHasVideoTabs = ConcurrentHashMap.newKeySet<String>()
    @Volatile
    var onMediaVideoInfoChanged: (() -> Unit)? = null
    // Automatic reload retry counter for transient network errors (per tab).
    private val loadRetryAttempts = mutableMapOf<String, Int>()
    // Batched native-block counter deltas so heavy tracker bursts don't copy
    // the entire _tabs list and trigger RecyclerView DiffUtil per request.
    private val pendingNativeBlockDeltas = ConcurrentHashMap<String, Int>()
    private var nativeBlockFlushScheduled = false
    private val nativeBlockFlushRunnable = Runnable {
        nativeBlockFlushScheduled = false
        if (pendingNativeBlockDeltas.isEmpty()) return@Runnable
        val snapshot = HashMap<String, Int>(pendingNativeBlockDeltas.size)
        val keys = pendingNativeBlockDeltas.keys.toList()
        for (k in keys) {
            val delta = pendingNativeBlockDeltas.remove(k) ?: continue
            if (delta > 0) snapshot[k] = delta
        }
        if (snapshot.isEmpty()) return@Runnable
        _tabs.update { list ->
            list.map { tab ->
                val d = snapshot[tab.id]
                if (d != null && d > 0) tab.copy(nativeBlockedCount = tab.nativeBlockedCount + d) else tab
            }
        }
    }

    private fun isTransientLoadError(error: WebRequestError): Boolean =
        error.code == WebRequestError.ERROR_OFFLINE ||
            error.code == WebRequestError.ERROR_NET_TIMEOUT ||
            error.code == WebRequestError.ERROR_CONNECTION_REFUSED ||
            error.code == WebRequestError.ERROR_UNKNOWN_HOST
    private var lastNotifiedActiveSession: GeckoSession? = null
    private var lastNotifiedWasOpen = false
    private val persistHandler = Handler(Looper.getMainLooper())
    private val persistRunnable = Runnable { persistOpenTabsNow() }
    private val persistExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "dextop-tab-persist").apply { isDaemon = true }
    }
    private val persistWriteLock = Any()
    @Volatile
    private var persistSeq: Long = 0L
    @Volatile
    private var isClosed: Boolean = false
    var persistSessionEnabled: Boolean = true
    @Volatile
    var activeContextId: String? = null

    fun activeTab(): BrowserTab? {
        val id = _activeTabId.value ?: return null
        return _tabs.value.firstOrNull { it.id == id }
    }

    fun findTabBySession(session: GeckoSession): BrowserTab? =
        _tabs.value.firstOrNull { it.session === session }

    fun ensureActiveSessionNotified(session: GeckoSession) {
        if (activeTab()?.session === session && session.isOpen) {
            syncActiveTabForExtensions()
        }
    }

    /** Immediately updates Gecko Tracking Protection for open tabs on [host] after allowlist toggle. */
    fun refreshTrackingProtectionForHost(host: String) {
        val norm = com.dextop.rust.adblock.AdblockRuleMatcher.normalizeHost(host) ?: return
        _tabs.value.forEach { tab ->
            val tabHost = com.dextop.rust.adblock.AdblockRuleMatcher.normalizeHost(tab.url)
            if (tabHost != null && (tabHost == norm || tabHost.endsWith(".$norm"))) {
                tab.session.settings.useTrackingProtection = adblockManager.isProtectedForUrl(tab.url)
            }
        }
    }

    /**
     * Called when the host activity returns to the foreground after being
     * stopped (long AFK, app switch, DeX window unfocused for a while).
     * The content process may have been frozen/killed meanwhile, in which
     * case [ensureSessionOpened] reopens and restores it; if it is still
     * open, re-assert active/focused so interaction (clicks, scroll) works
     * immediately instead of staying dormant until the next tab switch.
     */
    fun onHostResumed() {
        val active = activeTab() ?: return
        ensureSessionOpened(active, restoreContent = true)
        val current = findTab(active.id) ?: active
        if (current.session.isOpen) {
            runCatching {
                current.session.setActive(true)
                current.session.setFocused(true)
            }
        }
        ensureActiveSessionNotified(current.session)
    }

    fun updateTabFromExtension(session: GeckoSession, active: Boolean?): Boolean {
        val tab = findTabBySession(session) ?: return false
        if (active == true) {
            selectTab(tab.id)
        }
        return true
    }

    fun closeTabBySession(session: GeckoSession, defaultDesktopMode: Boolean): Boolean {
        val tab = findTabBySession(session) ?: return false
        return closeTab(tab.id, defaultDesktopMode)
    }

    private fun setActiveTabInternal(tabId: String?) {
        val prevId = _activeTabId.value
        if (prevId != null && prevId != tabId) {
            findTab(prevId)?.session?.let { prevSession ->
                if (prevSession.isOpen) {
                    runCatching { prevSession.setFocused(false) }
                }
            }
        }
        _activeTabId.value = tabId
        if (tabId != null) {
            val now = System.currentTimeMillis()
            updateTab(tabId) { it.copy(lastActiveAtMs = now) }
        }
        val nextTab = _tabs.value.firstOrNull { it.id == tabId }
        if (nextTab != null) {
            // Sync global UA/identity prefs BEFORE opening/restoring a hibernated tab
            // so its very first HTTP request carries the tab's true Desktop/Mobile UA.
            syncGlobalDesktopPrefs(nextTab.isDesktopMode)
            ensureSessionOpened(nextTab, restoreContent = true)
            if (nextTab.session.isOpen) {
                runCatching {
                    nextTab.session.setActive(true)
                    nextTab.session.setFocused(true)
                }
            }
        }
        // Live sessions of non-active tabs are not attached to any
        // GeckoView in this window; mark them inactive so Gecko
        // throttles and flushes them (restored via setActive(true)
        // when the tab becomes active again).
        for (tab in _tabs.value) {
            if (tab.id == tabId) continue
            // Keep background tabs that are actively playing media alive so
            // switching tabs never kills audio/video playback.
            if (tab.isMediaPlaying || activeMediaSessions.containsKey(tab.id)) continue
            tab.session?.let { session ->
                if (session.isOpen) {
                    runCatching { session.setActive(false) }
                }
            }
        }
        syncActiveTabForExtensions()
        // Gentle cap: only LRU sessions beyond MAX_LIVE_SESSIONS are hibernated.
        runCatching { enforceLiveSessionCap() }
        schedulePersistOpenTabs()
    }

    private fun ensureSessionOpened(tab: BrowserTab, restoreContent: Boolean): Boolean {
        val session = tab.session
        var openedNow = false
        if (!session.isOpen) {
            // Assert UA/viewport BEFORE opening/loading so the first request uses the right mode.
            applyDesktopSettings(session, tab.isDesktopMode)
            session.open(runtime)
            openedNow = true
            if (restoreContent) {
                // Always load the tab's URL cleanly instead of calling session.restoreState(),
                // because GeckoView serializes visual-viewport zoom/resolution matrices into
                // SessionState — restoring them leaves the tab stuck zoomed-in even after reload.
                if (tab.url.isNotBlank()) {
                    session.loadUri(tab.url)
                } else {
                    tab.sessionState?.let { session.restoreState(it) }
                }
                applyDesktopSettings(session, tab.isDesktopMode)
                WebDebugLogger.log(
                    "DESKTOP_MODE",
                    "ensureOpened tab=${tab.id.take(8)} desktop=${tab.isDesktopMode} uaMode=${session.settings.userAgentMode} viewport=${session.settings.viewportMode}",
                )
            }
        }
        if (openedNow || tab.isHibernated) {
            updateTab(tab.id) {
                it.copy(isHibernated = false, hasCrashed = false)
            }
        }
        return openedNow
    }

    fun schedulePersistOpenTabs() {
        if (!persistSessionEnabled) return
        persistHandler.removeCallbacks(persistRunnable)
        persistHandler.postDelayed(persistRunnable, 1200L)
    }

    private fun buildSavedTabRecords(
        nonPrivateTabs: List<BrowserTab>,
        activeId: String?
    ): List<SavedTabRecord> = nonPrivateTabs.map { tab ->
        SavedTabRecord(
            url = tab.url.ifBlank { repository.homeUrl },
            title = tab.title,
            isDesktopMode = tab.isDesktopMode,
            isPinned = tab.isPinned,
            groupId = tab.groupId,
            // Do not serialize GeckoSession.SessionState across cold starts: it embeds
            // computed visual-viewport zoom/resolution matrices that leave restored tabs
            // permanently zoomed-in even after reload.
            sessionStateJson = null
        )
    }

    fun persistOpenTabsNow() {
        if (!persistSessionEnabled || isClosed) return
        persistHandler.removeCallbacks(persistRunnable)
        val currentTabs = _tabs.value
        if (currentTabs.isEmpty()) return
        val nonPrivateTabs = currentTabs.filterNot { it.isPrivate }
        val seq = ++persistSeq
        if (nonPrivateTabs.isEmpty()) {
            // Clear saved non-private session if only private tabs remain open.
            synchronized(persistWriteLock) {
                if (seq == persistSeq) {
                    repository.saveOpenTabsSession(SavedSessionSnapshot(tabs = emptyList(), activeIndex = 0))
                }
            }
            return
        }
        val activeId = _activeTabId.value
        val activeIndex = nonPrivateTabs.indexOfFirst { it.id == activeId }.coerceAtLeast(0)
        // Marshalling SessionState to JSON can be large; do it off the main thread. Only the
        // active tab keeps its state — background tabs are restored from their URL instead.
        val groupsSnap = _tabGroups.value
        if (isClosed || persistExecutor.isShutdown) return
        try {
            persistExecutor.execute {
                val savedRecords = buildSavedTabRecords(nonPrivateTabs, activeId)
                synchronized(persistWriteLock) {
                    if (seq != persistSeq || isClosed) return@synchronized
                    repository.saveOpenTabsSession(
                        SavedSessionSnapshot(
                            tabs = savedRecords,
                            activeIndex = activeIndex,
                            groups = groupsSnap
                        )
                    )
                }
            }
        } catch (_: RejectedExecutionException) {
            // Executor shut down concurrently during Activity teardown.
        }
    }

    fun persistOpenTabsSync() {
        if (!persistSessionEnabled || isClosed) return
        persistHandler.removeCallbacks(persistRunnable)
        val currentTabs = _tabs.value
        if (currentTabs.isEmpty()) return
        val nonPrivateTabs = currentTabs.filterNot { it.isPrivate }
        val seq = ++persistSeq
        if (nonPrivateTabs.isEmpty()) {
            synchronized(persistWriteLock) {
                if (seq == persistSeq) {
                    repository.saveOpenTabsSessionSync(SavedSessionSnapshot(tabs = emptyList(), activeIndex = 0))
                }
            }
            return
        }
        val activeId = _activeTabId.value
        val activeIndex = nonPrivateTabs.indexOfFirst { it.id == activeId }.coerceAtLeast(0)
        val savedRecords = buildSavedTabRecords(nonPrivateTabs, activeId)
        val groupsSnap = _tabGroups.value
        synchronized(persistWriteLock) {
            if (seq == persistSeq) {
                repository.saveOpenTabsSessionSync(
                    SavedSessionSnapshot(
                        tabs = savedRecords,
                        activeIndex = activeIndex,
                        groups = groupsSnap
                    )
                )
            }
        }
    }

    /**
     * Cleanly closes all tabs belonging to the outgoing profile, updates GeckoView's isolated
     * storage contextId, clears cross-profile in-memory caches, and restores or opens tabs for
     * the newly active profile.
     */
    fun switchToProfileContext(
        newContextId: String?,
        defaultDesktopMode: Boolean,
        isDesktopEnv: Boolean = false,
        persistOutgoing: Boolean = true
    ) {
        if (persistOutgoing) {
            persistOpenTabsSync()
        }
        val oldTabs = _tabs.value
        ++persistSeq
        persistHandler.removeCallbacks(persistRunnable)
        persistHandler.removeCallbacks(nativeBlockFlushRunnable)
        nativeBlockFlushScheduled = false
        pendingNativeBlockDeltas.clear()
        activeMediaSessions.clear()
        mediaVideoDims.clear()
        mediaHasVideoTabs.clear()
        recentDesktopRewrites.clear()
        recentPopupTimestamps.clear()
        pendingPopupTabIds.clear()
        closedTabStack.clear()
        syncClosedTabsFlow()
        loadRetryAttempts.clear()
        _tabs.value = emptyList()
        _activeTabId.value = null
        _tabGroups.value = emptyList()
        lastNotifiedActiveSession = null
        lastNotifiedWasOpen = false
        oldTabs.forEach { tab ->
            clearSessionDelegates(tab.session)
            callbacks.onSessionClosed(tab.session)
            runCatching { tab.session.close() }
        }
        activeContextId = newContextId?.takeIf { it.isNotBlank() }
        adblockManager.updateSiteDesktopMobileHosts(repository.siteDesktopMobileHosts())
        val restored = restoreSavedTabs(isDesktopEnv = isDesktopEnv)
        if (!restored) {
            openNewTab(
                initialUrl = repository.homeUrl,
                isPrivate = false,
                desktopMode = defaultDesktopMode,
                select = true
            )
        }
    }

    @Volatile
    private var suppressBlankLocationTabId: String? = null

    fun clearUpdateHealBlankGuard() {
        suppressBlankLocationTabId = null
    }

    fun restoreSavedTabs(
        isDesktopEnv: Boolean = false,
        skipActiveStateRestore: Boolean = false
    ): Boolean {
        val snapshot = repository.loadOpenTabsSession() ?: return false
        if (snapshot.tabs.isEmpty()) return false
        val pref = repository.desktopModePreference
        val scopedChoice = repository.desktopSiteChoiceFor(isDesktopEnv)
        WebDebugLogger.log(
            "DESKTOP_MODE",
            "restoreSavedTabs pref=$pref isDesktopEnv=$isDesktopEnv scopedChoice=$scopedChoice skipActiveStateRestore=$skipActiveStateRestore tabs=${snapshot.tabs.size} widthDp=${uiContext.resources.configuration.screenWidthDp}",
            force = true
        )
        val rawActiveIdx = snapshot.activeIndex.coerceIn(snapshot.tabs.indices)
        val restored = snapshot.tabs.mapIndexed { index, record ->
            // Never call GeckoSession.restoreState() on cold start: serialized SessionState
            // embeds stale visual-viewport zoom/resolution matrices that stay stuck even on
            // reload (forcing users to reopen the URL in a new tab). Always boot with a fresh
            // loadUri(record.url) using the current window's desktop/mobile viewport settings.
            val parsedState: GeckoSession.SessionState? = null
            val siteOverride = repository.getSiteDesktopOverride(record.url)
            val effectiveDesktop = resolveEffectiveDesktopMode(
                preference = pref,
                isDesktopEnv = isDesktopEnv,
                scopedChoice = scopedChoice,
                recordIsDesktop = record.isDesktopMode,
                siteOverride = siteOverride
            )
            val isInitiallyActive = index == rawActiveIdx
            val session = createConfiguredSession(isPrivate = false, desktopMode = effectiveDesktop)
            val fallbackTitle = UrlResolver.displayHost(record.url).ifBlank { "Restored Tab" }
            val tab = BrowserTab(
                session = session,
                isPrivate = false,
                isDesktopMode = effectiveDesktop,
                hasManualDesktopOverride = siteOverride != null || scopedChoice != null,
                isPinned = record.isPinned,
                groupId = record.groupId,
                title = record.title.ifBlank { fallbackTitle },
                url = record.url,
                isHibernated = !isInitiallyActive,
                sessionState = parsedState
            )
            wireSessionDelegates(tab.id, session)
            // Lazy restore: only boot GeckoSession for the foreground tab at cold start;
            // background tabs stay hibernated until the user selects them.
            if (isInitiallyActive) {
                // Sync global UA/identity prefs BEFORE opening/restoring so the very
                // first HTTP request after force-close/update carries the right UA!
                syncGlobalDesktopPrefs(effectiveDesktop)
                applyDesktopSettings(session, effectiveDesktop)
                if (shouldArmUpdateHealBlankGuard(skipActiveStateRestore, record.url)) {
                    // Opening a session without loading its URI causes GeckoView to emit an
                    // initial onLocationChange("about:blank"); guard the tab's saved URL until
                    // update-heal dispatches the real load.
                    suppressBlankLocationTabId = tab.id
                }
                session.open(runtime)
                if (!skipActiveStateRestore && record.url.isNotBlank()) {
                    session.loadUri(record.url)
                }
                // Never trust settings serialized into restored state (see ensureSessionOpened).
                applyDesktopSettings(session, effectiveDesktop)
                WebDebugLogger.log(
                    "DESKTOP_MODE",
                    "restore active pref=$pref isDesktopEnv=$isDesktopEnv desktop=$effectiveDesktop uaMode=${session.settings.userAgentMode} viewport=${session.settings.viewportMode}",
                    force = true
                )
            }
            tab
        }
        if (restored.isEmpty()) return false
        val ordered = restored.filter { it.isPinned } + restored.filterNot { it.isPinned }
        val activeRestored = restored[rawActiveIdx]
        syncGlobalDesktopPrefs(activeRestored.isDesktopMode)
        _tabs.value = ordered
        _tabGroups.value = snapshot.groups
        pruneEmptyGroups()
        _activeTabId.value = activeRestored.id
        syncActiveTabForExtensions()
        return true
    }

    private fun syncActiveTabForExtensions() {
        val next = activeTab()?.session
        val prev = lastNotifiedActiveSession
        if (prev === next && (next == null || lastNotifiedWasOpen == next.isOpen)) {
            return
        }
        if (prev != null && prev !== next && prev.isOpen) {
            runCatching { runtime.webExtensionController.setTabActive(prev, false) }
        }
        lastNotifiedActiveSession = next
        if (next != null && next.isOpen) {
            lastNotifiedWasOpen = true
            runCatching { runtime.webExtensionController.setTabActive(next, true) }
        } else {
            lastNotifiedWasOpen = false
        }
    }

    fun openNewTab(
        initialUrl: String? = repository.homeUrl,
        isPrivate: Boolean = false,
        desktopMode: Boolean = true,
        select: Boolean = true,
        openAdjacent: Boolean = false,
        openerTabId: String? = null
    ): BrowserTab {
        val resolvedUrl = initialUrl?.trim()?.takeIf { it.isNotEmpty() }
            ?.let { UrlResolver.resolveInput(it, repository.searchEngine) }
        val effectiveDesktopMode = desktopMode
        val session = createConfiguredSession(isPrivate = isPrivate, desktopMode = effectiveDesktopMode)
        val resolvedOpenerId = openerTabId ?: if (openAdjacent) _activeTabId.value else null
        val tab = BrowserTab(
            session = session,
            isPrivate = isPrivate,
            isDesktopMode = effectiveDesktopMode,
            hasManualDesktopOverride = false,
            url = resolvedUrl.orEmpty(),
            openerTabId = resolvedOpenerId,
            lastActiveAtMs = System.currentTimeMillis()
        )
        wireSessionDelegates(tab.id, session)
        session.open(runtime)

        val current = _tabs.value
        val activeIdx = current.indexOfFirst { it.id == _activeTabId.value }
        val firstUnpinnedIdx = current.indexOfFirst { !it.isPinned }.let { if (it < 0) current.size else it }
        _tabs.value = if (openAdjacent && activeIdx >= 0) {
            val insertAt = maxOf(activeIdx + 1, firstUnpinnedIdx).coerceAtMost(current.size)
            current.toMutableList().apply { add(insertAt, tab) }
        } else {
            current + tab
        }
        if (select || _activeTabId.value == null) {
            setActiveTabInternal(tab.id)
        }
        runCatching { enforceLiveSessionCap() }
        if (!resolvedUrl.isNullOrBlank()) {
            session.loadUri(resolvedUrl)
        }
        return tab
    }

    fun openTabWithExistingSession(
        session: GeckoSession,
        desktopMode: Boolean,
        select: Boolean = true,
        openIfClosed: Boolean = true
    ): BrowserTab {
        val isPrivate = session.settings.usePrivateMode
        applyDesktopSettings(session, desktopMode)
        val tab = BrowserTab(
            session = session,
            isPrivate = isPrivate,
            isDesktopMode = desktopMode
        )
        wireSessionDelegates(tab.id, session)
        if (openIfClosed && !session.isOpen) {
            session.open(runtime)
        }
        _tabs.value = _tabs.value + tab
        if (!openIfClosed && !session.isOpen) {
            if (select) pendingPopupTabIds.add(tab.id)
        } else if (select || _activeTabId.value == null) {
            setActiveTabInternal(tab.id)
        }
        return tab
    }

    fun openExtensionTab(
        initialUrl: String?,
        desktopMode: Boolean = true,
        select: Boolean = true,
        openSession: Boolean = false
    ): GeckoSession {
        val session = createConfiguredSession(isPrivate = false, desktopMode = desktopMode)
        val tab = BrowserTab(
            session = session,
            isPrivate = false,
            isDesktopMode = desktopMode,
            url = initialUrl.orEmpty()
        )
        wireSessionDelegates(tab.id, session)
        if (openSession) {
            session.open(runtime)
            if (!initialUrl.isNullOrBlank()) {
                session.loadUri(initialUrl)
            }
        }
        _tabs.value = _tabs.value + tab
        if (!openSession) {
            if (select) pendingPopupTabIds.add(tab.id)
        } else if (select || _activeTabId.value == null) {
            setActiveTabInternal(tab.id)
        }
        return session
    }

    fun selectTab(tabId: String) {
        if (_tabs.value.any { it.id == tabId }) {
            // Cap enforced centrally in setActiveTabInternal (LRU excess only).
            setActiveTabInternal(tabId)
        }
    }

    fun selectTabByIndex(index: Int) {
        val list = _tabs.value
        if (index in list.indices) {
            setActiveTabInternal(list[index].id)
        }
    }

    fun selectNextTab() {
        val list = _tabs.value
        if (list.size <= 1) return
        val currentIdx = list.indexOfFirst { it.id == _activeTabId.value }
        val nextIdx = if (currentIdx < 0) 0 else (currentIdx + 1) % list.size
        setActiveTabInternal(list[nextIdx].id)
    }

    fun selectPreviousTab() {
        val list = _tabs.value
        if (list.size <= 1) return
        val currentIdx = list.indexOfFirst { it.id == _activeTabId.value }
        val prevIdx = if (currentIdx <= 0) list.lastIndex else currentIdx - 1
        setActiveTabInternal(list[prevIdx].id)
    }

    fun closeTab(tabId: String, defaultDesktopMode: Boolean): Boolean {
        val list = _tabs.value
        val idx = list.indexOfFirst { it.id == tabId }
        if (idx < 0) return false
        val closing = list[idx]
        if (closing.isPinned) return false

        if (!closing.isPrivate && closing.url.isNotBlank()) {
            closedTabStack.addFirst(
                ClosedTabRecord(
                    url = closing.url,
                    title = closing.title,
                    isPrivate = false,
                    isDesktopMode = closing.isDesktopMode
                )
            )
            if (closedTabStack.size > 20) {
                closedTabStack.removeLast()
            }
            syncClosedTabsFlow()
        }

        val updated = list.filterNot { it.id == tabId }
        cleanupTabState(tabId)
        if (updated.isEmpty()) {
            clearSessionDelegates(closing.session)
            callbacks.onSessionClosed(closing.session)
            runCatching { closing.session.close() }
            _tabs.value = emptyList()
            _tabGroups.value = emptyList()
            setActiveTabInternal(null)
            openNewTab(
                initialUrl = repository.homeUrl,
                isPrivate = false,
                desktopMode = defaultDesktopMode,
                select = true
            )
            return true
        }

        if (_activeTabId.value == tabId) {
            val nextIdx = idx.coerceAtMost(updated.lastIndex)
            _tabs.value = updated
            pruneEmptyGroups()
            setActiveTabInternal(updated[nextIdx].id)
        } else {
            _tabs.value = updated
            pruneEmptyGroups()
            schedulePersistOpenTabs()
        }
        clearSessionDelegates(closing.session)
        callbacks.onSessionClosed(closing.session)
        runCatching { closing.session.close() }
        return true
    }

    fun togglePinTab(tabId: String): Boolean? {
        val current = _tabs.value
        val idx = current.indexOfFirst { it.id == tabId }
        if (idx < 0) return null
        val target = current[idx]
        val nextPinned = !target.isPinned
        val updatedTab = target.copy(isPinned = nextPinned)
        _tabs.value = reorderTabsAfterPinToggle(current, updatedTab, { it.isPinned }) { it.id == tabId }
        schedulePersistOpenTabs()
        return nextPinned
    }

    /**
     * Applies a user drag-reorder of the tab strip. [orderedIds] is the full
     * visual order after the drag; unknown ids are ignored, tabs missing from
     * the list keep their relative order at the end, and the pinned-prefix
     * invariant (pinned tabs first) is re-established.
     */
    fun reorderTabsByIds(orderedIds: List<String>): Boolean {
        val current = _tabs.value
        if (orderedIds.size < 2) return false
        val currentIds = current.map { it.id }
        // Merge the visible subset order into the full list so hidden tabs inside
        // collapsed groups remain in place instead of moving to the tail.
        val currentIdSet = currentIds.toHashSet()
        val visibleSet = orderedIds.toHashSet()
        val orderedQueue = ArrayDeque(orderedIds.filter { it in currentIdSet })
        val mergedIds = currentIds.map { id ->
            if (id in visibleSet && orderedQueue.isNotEmpty()) orderedQueue.removeFirst() else id
        }
        val reordered = reorderByIds(current, mergedIds, { it.id }) { it.isPinned }
        if (reordered.map { it.id } == currentIds) return false
        _tabs.value = reordered
        schedulePersistOpenTabs()
        return true
    }

    fun duplicateTab(tabId: String): BrowserTab? {
        val source = findTab(tabId) ?: return null
        return openNewTab(
            initialUrl = source.url.ifBlank { repository.homeUrl },
            isPrivate = source.isPrivate,
            desktopMode = source.isDesktopMode,
            select = true,
            openAdjacent = true
        )
    }

    fun reloadTab(tabId: String, bypassCache: Boolean = false): Boolean {
        val tab = findTab(tabId) ?: return false
        if (tab.hasCrashed || !tab.session.isOpen) {
            val activeSession = if (tab.session.isOpen) {
                tab.session
            } else {
                ensureSessionOpened(tab, restoreContent = false)
                findTab(tabId)?.session ?: tab.session
            }
            updateTab(tabId) {
                it.copy(
                    hasCrashed = false,
                    isHibernated = false,
                    crashCount = 0
                )
            }
            when {
                tab.url.isNotBlank() -> activeSession.loadUri(tab.url)
                tab.sessionState != null -> activeSession.restoreState(tab.sessionState)
                else -> activeSession.loadUri(repository.homeUrl)
            }
            return true
        }
        val flags = if (bypassCache) GeckoSession.LOAD_FLAGS_BYPASS_CACHE else GeckoSession.LOAD_FLAGS_NONE
        tab.session.reload(flags)
        return true
    }

    fun reloadActiveTab(bypassCache: Boolean = false): Boolean {
        val activeId = _activeTabId.value ?: return false
        return reloadTab(activeId, bypassCache)
    }

    /**
     * Clears all locally-stored data for the site of [tabId] (cookies, DOM storage,
     * caches, auth tokens) and reloads the tab from a clean, logged-out slate — fast.
     *
     * Speed comes from *not* tearing down and recreating the [GeckoSession] (which used to
     * cost a full session close + open cycle). Instead we instantly unload the page to
     * `about:blank` (no network) so the site's scripts/service workers can't re-write the
     * data we're about to clear, clear by *base domain* (eTLD+1, covering subdomains and
     * third-party storage so `.youtube.com` cookies die even on `www.youtube.com`), and
     * reload the URL the instant the clear completes.
     *
     * @return true if clearing was started, false if the tab or its host could not be resolved.
     */
    fun clearSiteDataForTab(tabId: String, flags: Long, onComplete: (Boolean) -> Unit = {}): Boolean {
        val tab = findTab(tabId) ?: return false
        // Guard: clearing by base domain on a private tab would wipe normal-profile
        // cookies/storage for that domain on GeckoRuntime's shared storageController.
        if (tab.isPrivate) return false
        val host = AdblockRuleMatcher.normalizeHost(tab.url)
        if (host.isNullOrBlank()) return false
        val reloadUrl = tab.url.ifBlank { repository.homeUrl }
        val session = tab.session

        // Unload the page immediately (about:blank is free — no network) so nothing can
        // re-accumulate the data mid-clear. Gives instant visual feedback too.
        activeMediaSessions.remove(tabId)
        if (session.isOpen) {
            runCatching { session.loadUri("about:blank") }
        }
        updateTab(tabId) {
            it.copy(isLoading = true, progress = 0, canGoBack = false, canGoForward = false)
        }

        // Clear by base domain, then reload the moment it finishes.
        runtime.storageController.clearDataFromBaseDomain(host, flags).accept(
            {
                mainLooperHandler.post {
                    onComplete(true)
                    if (findTab(tabId)?.session === session && session.isOpen) {
                        runCatching { session.loadUri(reloadUrl) }
                    }
                }
            },
            {
                mainLooperHandler.post {
                    onComplete(false)
                    if (findTab(tabId)?.session === session && session.isOpen) {
                        runCatching { session.loadUri(reloadUrl) }
                    }
                }
            }
        )
        schedulePersistOpenTabs()
        return true
    }

    fun toggleMuteTab(tabId: String): Boolean? {
        val tab = findTab(tabId) ?: return null
        val nextMuted = !tab.isMuted
        updateTab(tabId) { it.copy(isMuted = nextMuted) }
        activeMediaSessions[tabId]?.let { media ->
            runCatching { media.muteAudio(nextMuted) }
        }
        return nextMuted
    }

    fun hibernateTab(tabId: String): Boolean {
        if (tabId == _activeTabId.value) return false
        val tab = findTab(tabId) ?: return false
        if (tab.isHibernated && !tab.session.isOpen) return false
        replaceSessionWithHibernatedShell(tab)
        return true
    }

    /**
     * Hibernates background sessions, least-recently-active first.
     * Always spares: the active tab, pinned tabs, and still-loading tabs
     * (media-playing tabs too, unless [includeMediaTabs]).
     * [keepMostRecent] spares that many most-recently-active candidates.
     * [graceMs] spares tabs interacted with within the last `graceMs` ms.
     */
    fun hibernateBackgroundTabs(
        includeMediaTabs: Boolean = false,
        keepMostRecent: Int = 0,
        graceMs: Long = 0L
    ): Int {
        val eligible = _tabs.value.filter { tab -> !tab.isHibernated || tab.session.isOpen }
        val victimIds = orderHibernateVictims(
            eligible.map { it.toHibernateCandidate() },
            includeMedia = includeMediaTabs,
            nowMs = System.currentTimeMillis(),
            graceMs = graceMs
        )
        val toHibernateIds = if (keepMostRecent > 0) {
            victimIds.dropLast(keepMostRecent.coerceAtMost(victimIds.size))
        } else {
            victimIds
        }
        val byId = eligible.associateBy { it.id }
        toHibernateIds.forEach { id -> byId[id]?.let { replaceSessionWithHibernatedShell(it) } }
        return toHibernateIds.size
    }

    /**
     * Keeps BOTH AdblockManager's fingerprint prefs AND TabManager's global
     * Gecko identity prefs (`general.useragent.override`, `platform`, `oscpu`,
     * `appversion`) strictly synchronized with the active tab's mode.
     */
    fun syncGlobalDesktopPrefs(desktopMode: Boolean, onApplied: (() -> Unit)? = null) {
        val snap = adblockManager.status.value
        syncNativeIdentityPrefs(
            desktopMode = desktopMode,
            stealthModeEnabled = snap.stealthModeEnabled,
            identityPreset = snap.identityPreset,
            fingerprintingMode = snap.fingerprintingMode,
            customUserAgent = snap.customUserAgent
        )
        adblockManager.syncNativeFingerprintPrefs(
            desktopMode,
            onApplied = onApplied,
            windowWidthDp = uiContext.resources.configuration.screenWidthDp
        )
    }

    private fun BrowserTab.toHibernateCandidate(): HibernateCandidate = HibernateCandidate(
        id = id,
        isActive = id == _activeTabId.value,
        isPinned = isPinned,
        isLoading = isLoading,
        isMediaPlaying = isMediaPlaying,
        lastActiveAtMs = lastActiveAtMs
    )

    private val adaptiveMaxLiveSessions: Int by lazy {
        val am = appContext.getSystemService(Context.ACTIVITY_SERVICE) as? android.app.ActivityManager
        val memInfo = android.app.ActivityManager.MemoryInfo()
        val totalMb = if (am != null) {
            am.getMemoryInfo(memInfo)
            (memInfo.totalMem / (1024L * 1024L)).coerceAtLeast(1024L)
        } else {
            8192L
        }
        if (RustCore.available) {
            RustCore.callOrNull(
                "tabs.adaptiveCaps",
                JSONObject().put("totalMemMb", totalMb)
            )?.optInt("maxLiveSessions") ?: MAX_LIVE_SESSIONS
        } else {
            when {
                totalMb >= 11_000L -> 28
                totalMb >= 7_000L -> 20
                totalMb >= 5_000L -> 16
                else -> 10
            }
        }
    }

    /**
     * Soft cap enforcement: if more than [maxLive] sessions are open, hibernate only the
     * least-recently-active excess (sparing active, pinned, loading, and media tabs).
     */
    fun enforceLiveSessionCap(maxLive: Int = adaptiveMaxLiveSessions): Int {
        val liveTabs = _tabs.value.filter { it.session.isOpen }
        val excess = liveTabs.size - maxLive
        if (excess <= 0) return 0
        val victimIds = orderHibernateVictims(
            liveTabs.map { it.toHibernateCandidate() },
            includeMedia = false
        ).take(excess)
        val byId = liveTabs.associateBy { it.id }
        victimIds.forEach { id -> byId[id]?.let { replaceSessionWithHibernatedShell(it) } }
        return victimIds.size
    }

    private fun cleanupTabState(tabId: String) {
        recentDesktopRewrites.remove(tabId)
        recentPopupTimestamps.remove(tabId)
        pendingPopupTabIds.remove(tabId)
        pendingNativeBlockDeltas.remove(tabId)
        activeMediaSessions.remove(tabId)
        mediaVideoDims.remove(tabId)
        mediaHasVideoTabs.remove(tabId)
        loadRetryAttempts.remove(tabId)
        pendingHistoryNav.remove(tabId)
    }

    private fun clearSessionDelegates(session: GeckoSession) {
        runCatching {
            session.contentDelegate = null
            session.progressDelegate = null
            session.navigationDelegate = null
            session.historyDelegate = null
            session.mediaSessionDelegate = null
            session.contentBlockingDelegate = null
            session.promptDelegate = null
            session.permissionDelegate = null
        }
    }

    private fun replaceSessionWithHibernatedShell(tab: BrowserTab) {
        val oldSession = tab.session
        cleanupTabState(tab.id)
        clearSessionDelegates(oldSession)
        callbacks.onSessionClosed(oldSession)
        if (oldSession.isOpen) {
            runCatching { oldSession.close() }
        }
        val freshSession = createConfiguredSession(
            isPrivate = tab.isPrivate,
            desktopMode = tab.isDesktopMode
        )
        wireSessionDelegates(tab.id, freshSession)
        updateTab(tab.id) {
            it.copy(
                session = freshSession,
                isHibernated = true,
                isLoading = false,
                hasCrashed = false,
                isMediaPlaying = false,
                favicon = null
            )
        }
    }

    fun closeTabsToLeft(tabId: String): Int = closeTabsMatching(tabId, BulkCloseDirection.LEFT)

    fun closeTabsToRight(tabId: String): Int = closeTabsMatching(tabId, BulkCloseDirection.RIGHT)

    fun closeOtherTabs(tabId: String): Int = closeTabsMatching(tabId, BulkCloseDirection.OTHERS)

    private fun closeTabsMatching(keepTabId: String, direction: BulkCloseDirection): Int {
        val current = _tabs.value
        val anchorIdx = current.indexOfFirst { it.id == keepTabId }
        if (anchorIdx < 0) return 0

        val toClose = computeBulkCloseTargets(current, anchorIdx, direction) { it.isPinned }
        if (toClose.isEmpty()) return 0

        val closingIds = toClose.mapTo(HashSet()) { it.id }
        var pushed = 0
        toClose.forEach { closing ->
            if (!closing.isPrivate && closing.url.isNotBlank()) {
                closedTabStack.addFirst(
                    ClosedTabRecord(
                        url = closing.url,
                        title = closing.title,
                        isPrivate = false,
                        isDesktopMode = closing.isDesktopMode
                    )
                )
                if (closedTabStack.size > 20) {
                    closedTabStack.removeLast()
                }
                pushed++
            }
        }
        if (pushed > 0) syncClosedTabsFlow()
        val activeWasClosed = _activeTabId.value in closingIds
        _tabs.value = current.filterNot { it.id in closingIds }
        closingIds.forEach { cleanupTabState(it) }
        pruneEmptyGroups()
        if (activeWasClosed) {
            setActiveTabInternal(keepTabId)
        }
        schedulePersistOpenTabs()
        toClose.forEach { closing ->
            clearSessionDelegates(closing.session)
            callbacks.onSessionClosed(closing.session)
            runCatching { closing.session.close() }
        }
        return pushed
    }

    data class DesktopIdentityProfile(
        val userAgent: String,
        val appVersion: String,
        val platform: String,
        val oscpu: String
    )

    companion object {
        internal const val MOUSE_NAV_COALESCE_WINDOW_MS = 180L
        internal const val HISTORY_TRAVERSAL_WINDOW_MS = 3_000L

        /**
         * Coalesces duplicate Back/Forward triggers arriving from mouse switch bounce
         * or dual MotionEvent (BUTTON_BACK) + synthesized KeyEvent (KEYCODE_BACK) delivery.
         * Opposite-direction reversals (BACK -> FORWARD) are never suppressed.
         */
        internal fun shouldCoalesceMouseNav(
            lastAtMs: Long,
            nowMs: Long,
            lastDir: HistoryNavDirection?,
            dir: HistoryNavDirection,
            windowMs: Long = MOUSE_NAV_COALESCE_WINDOW_MS
        ): Boolean {
            if (lastDir != dir || lastAtMs <= 0L) return false
            val elapsed = nowMs - lastAtMs
            return elapsed in 0L until windowMs
        }

        /**
         * Skips DesktopUrlRewriter during an active Back/Forward traversal so returning
         * to a mobile URL already in history does not cancel the traversal or trap Back.
         */
        internal fun shouldSkipDesktopRewriteForHistoryNav(
            pendingDir: HistoryNavDirection?,
            pendingAtMs: Long,
            nowMs: Long,
            windowMs: Long = HISTORY_TRAVERSAL_WINDOW_MS
        ): Boolean {
            if (pendingDir == null || pendingAtMs <= 0L) return false
            val elapsed = nowMs - pendingAtMs
            return elapsed in 0L until windowMs
        }

        /**
         * Prevents onPageStart/onLocationChange from falsely repairing canGoBack = true
         * while Gecko is traversing BACK toward the bottom of the history stack.
         */
        internal fun shouldForceCanGoBackOnNav(
            pendingDir: HistoryNavDirection?,
            pendingAtMs: Long,
            nowMs: Long,
            windowMs: Long = HISTORY_TRAVERSAL_WINDOW_MS
        ): Boolean {
            if (pendingDir != HistoryNavDirection.BACK || pendingAtMs <= 0L) return true
            val elapsed = nowMs - pendingAtMs
            return elapsed < 0L || elapsed >= windowMs
        }

        internal fun sanitizeNavUrlForLog(rawUrl: String?, isPrivate: Boolean): String {
            if (isPrivate) return "[private]"
            val clean = rawUrl?.trim().orEmpty()
            if (clean.isEmpty()) return ""
            return runCatching {
                val uri = java.net.URI(clean)
                val scheme = uri.scheme ?: return@runCatching clean.substringBefore('?').take(64)
                val host = uri.host ?: return@runCatching "$scheme:..."
                "$scheme://$host"
            }.getOrElse { clean.substringBefore('?').take(64) }
        }

        internal fun shouldArmUpdateHealBlankGuard(
            skipActiveStateRestore: Boolean,
            savedUrl: String?
        ): Boolean =
            skipActiveStateRestore &&
                !savedUrl.isNullOrBlank() &&
                !savedUrl.equals("about:blank", ignoreCase = true)

        /**
         * Returns (suppress, clearGuard) for onLocationChange during update-heal.
         */
        internal fun evaluateBlankLocationGuard(
            guardTabId: String?,
            tabId: String,
            rawUrl: String?
        ): Pair<Boolean, Boolean> {
            if (guardTabId == null || tabId != guardTabId) return false to false
            val clean = rawUrl.orEmpty()
            return if (clean.isBlank() || clean.equals("about:blank", ignoreCase = true)) {
                true to false
            } else {
                false to true
            }
        }

        /**
         * Pure routing policy for mouse back/forward side buttons (which
         * arrive as KEYCODE_BACK/FORWARD). Mouse navigation keys must never
         * finish the activity (desktop convention): key repeats from a held
         * button are swallowed, overlay UI dismisses first, and at the
         * history stack bottom the press is a consumed no-op. During load
         * the canGoBack mirror may lag Gecko's delegate, so navigation is
         * attempted and Gecko no-ops if truly at the bottom. Non-mouse
         * sources and unrelated key codes pass through untouched.
         */
        internal fun resolveMouseBackForwardAction(
            keyCode: Int,
            isMouseSource: Boolean,
            repeatCount: Int,
            canGoBack: Boolean,
            canGoForward: Boolean,
            isLoading: Boolean,
            hasOverlayUi: Boolean,
            isKeyUp: Boolean = false
        ): MouseBackForwardAction {
            if (!isMouseSource) return MouseBackForwardAction.PASS_THROUGH
            val isBack = keyCode == android.view.KeyEvent.KEYCODE_BACK
            val isForward = keyCode == android.view.KeyEvent.KEYCODE_FORWARD
            if (!isBack && !isForward) return MouseBackForwardAction.PASS_THROUGH
            // The key-up half of a handled mouse press is consumed with its
            // key-down: letting ACTION_UP fall through to the system-back
            // callback or the focused GeckoView can issue a second goBack()
            // while the first back-navigation is still loading, cancelling
            // it and leaving the omnibox URL ahead of the page content.
            if (isKeyUp) return MouseBackForwardAction.CONSUME_NOOP
            if (repeatCount > 0) return MouseBackForwardAction.CONSUME_NOOP
            if (hasOverlayUi) return MouseBackForwardAction.DISMISS_OVERLAY
            return if (isBack) {
                if (canGoBack || isLoading) {
                    MouseBackForwardAction.NAVIGATE_BACK
                } else {
                    MouseBackForwardAction.CONSUME_NOOP
                }
            } else {
                if (canGoForward || isLoading) {
                    MouseBackForwardAction.NAVIGATE_FORWARD
                } else {
                    MouseBackForwardAction.CONSUME_NOOP
                }
            }
        }

        /**
         * LRU-ordered hibernation victims: excludes active/pinned/loading tabs (and
         * media-playing tabs unless [includeMedia]), oldest lastActiveAtMs first.
         */
        fun orderHibernateVictims(
            candidates: List<HibernateCandidate>,
            includeMedia: Boolean,
            nowMs: Long = 0L,
            graceMs: Long = 0L
        ): List<String> {
            if (!RustCore.available) return emptyList()
            val arr = RustCore.callArray(
                "tabs.orderHibernateVictims",
                JSONObject()
                    .put("candidates", JSONArray().apply {
                        candidates.forEach { c ->
                            put(
                                JSONObject()
                                    .put("id", c.id)
                                    .put("isActive", c.isActive)
                                    .put("isPinned", c.isPinned)
                                    .put("isLoading", c.isLoading)
                                    .put("isMediaPlaying", c.isMediaPlaying)
                                    .put("lastActiveAtMs", c.lastActiveAtMs)
                            )
                        }
                    })
                    .put("includeMedia", includeMedia)
                    .put("nowMs", nowMs)
                    .put("graceMs", graceMs),
                "ids"
            )
            return List(arr.length()) { arr.optString(it) }
        }

        /** Soft cap on simultaneously live (opened) GeckoSessions. Only LRU excess beyond
         *  this is hibernated — recent background tabs stay live. */
        const val MAX_LIVE_SESSIONS = 12

        /** On moderate memory pressure, spare this many most-recent background sessions. */
        const val TRIM_KEEP_LIVE_SESSIONS = 5

        private const val MAX_LOAD_RETRY = 2
        private const val LOAD_RETRY_DELAY_MS = 2_000L

        /** Opt-in WebDebug probe; must stay side-effect free. */
        private const val VIEWPORT_METRICS_SCRIPT = """(() => {
          try {
            return JSON.stringify({
              iw: window.innerWidth,
              ih: window.innerHeight,
              dw: document.documentElement ? document.documentElement.clientWidth : null,
              dpr: window.devicePixelRatio,
              sw: window.screen ? window.screen.width : null,
              sh: window.screen ? window.screen.height : null,
              vw: window.visualViewport ? window.visualViewport.width : null,
              mq1000: window.matchMedia ? window.matchMedia('(min-width: 1000px)').matches : null,
              mq1280: window.matchMedia ? window.matchMedia('(min-width: 1280px)').matches : null,
              meta: (document.querySelector('meta[name="viewport"]') || {}).content || null,
              uaMobile: navigator.userAgentData ? navigator.userAgentData.mobile : null,
              ua: navigator.userAgent
            });
          } catch (e) {
            return JSON.stringify({ error: String((e && e.message) || e) });
          }
        })()"""

        private const val PREF_UA_OVERRIDE = "general.useragent.override"
        private const val PREF_APPVERSION_OVERRIDE = "general.appversion.override"
        private const val PREF_PLATFORM_OVERRIDE = "general.platform.override"
        private const val PREF_OSCPU_OVERRIDE = "general.oscpu.override"

        private val mainLooperHandler = Handler(Looper.getMainLooper())
        @Volatile
        private var lastSyncedIdentityProfile: DesktopIdentityProfile? = null
        @Volatile
        private var hasSyncedIdentityOnce = false

        fun shouldAutoSyncTab(
            hasManualOverride: Boolean,
            tabDesktopMode: Boolean,
            targetDesktopMode: Boolean
        ): Boolean {
            if (!RustCore.available) return false
            return RustCore.nativeShouldAutoSyncTab(
                hasManualOverride = hasManualOverride,
                tabDesktopMode = tabDesktopMode,
                targetDesktopMode = targetDesktopMode
            )
        }

        /**
         * Desktop tabs always use Gecko's forced-desktop viewport. Gecko computes it as
         * max(window width, browser.viewport.desktopWidth), so wide DeX windows still get
         * 1:1 CSS pixels while narrower windows get a >=1280px desktop layout instead of
         * the page's mobile <meta viewport>. The old width-dependent switching sent wide
         * (>=1024dp) windows to VIEWPORT_MODE_MOBILE; that honored the page's mobile
         * <meta viewport>, while fullscreen ignored it (Gecko's fullscreen exemption),
         * which is why the same page rendered desktop only after maximizing.
         */
        fun resolveEffectiveDesktopMode(
            preference: com.dextop.rust.dex.DesktopModePreference,
            isDesktopEnv: Boolean,
            scopedChoice: Boolean?,
            recordIsDesktop: Boolean?,
            siteOverride: Boolean? = null
        ): Boolean {
            if (RustCore.available) {
                return RustCore.nativeResolveEffectiveDesktopMode(
                    preference = preference.name,
                    isDesktopEnv = isDesktopEnv,
                    hasScoped = scopedChoice != null,
                    scopedChoice = scopedChoice ?: false,
                    hasRecord = recordIsDesktop != null,
                    recordIsDesktop = recordIsDesktop ?: false,
                    hasSite = siteOverride != null,
                    siteOverride = siteOverride ?: false
                )
            }
            if (siteOverride != null) return siteOverride
            if (scopedChoice != null) return scopedChoice
            return when (preference) {
                com.dextop.rust.dex.DesktopModePreference.ALWAYS_DESKTOP -> true
                com.dextop.rust.dex.DesktopModePreference.MOBILE -> false
                com.dextop.rust.dex.DesktopModePreference.AUTO_DEX -> isDesktopEnv
            }
        }

        fun resolveDesktopViewportMode(desktopMode: Boolean): Int {
            if (!RustCore.available) {
                return if (desktopMode) GeckoSessionSettings.VIEWPORT_MODE_DESKTOP
                else GeckoSessionSettings.VIEWPORT_MODE_MOBILE
            }
            return if (RustCore.nativeViewportIsDesktop(desktopMode)) {
                GeckoSessionSettings.VIEWPORT_MODE_DESKTOP
            } else {
                GeckoSessionSettings.VIEWPORT_MODE_MOBILE
            }
        }

        /**
         * Resolves a coherent desktop C++ Navigator + WorkerNavigator + HTTP User-Agent identity profile.
         * GeckoView's userAgentOverride alone leaves navigator.appVersion as "5.0 (Android ...)" and
         * navigator.platform / navigator.oscpu as "Linux armv81", which triggers anti-tamper OS mismatches.
         */
        fun resolveDesktopIdentityProfile(
            desktopMode: Boolean,
            stealthModeEnabled: Boolean,
            firefoxVersion: String = BuildConfig.FIREFOX_VERSION,
            primaryAbi: String = Build.SUPPORTED_ABIS?.firstOrNull().orEmpty(),
            identityPreset: IdentityProfilePreset = IdentityProfilePreset.NATIVE_STEALTH_LINUX,
            fingerprintingMode: FingerprintingMode = FingerprintingMode.STANDARD,
            customUserAgent: String = ""
        ): DesktopIdentityProfile? {
            val resolved = FingerprintProfileEngine.resolveDesktopIdentity(
                desktopMode = desktopMode,
                stealthModeEnabled = stealthModeEnabled,
                requestedPreset = identityPreset,
                firefoxVersion = firefoxVersion,
                primaryAbi = primaryAbi,
                fingerprintingMode = fingerprintingMode,
                customUserAgent = customUserAgent
            ) ?: return null
            return DesktopIdentityProfile(
                userAgent = resolved.userAgent,
                appVersion = resolved.appVersion,
                platform = resolved.platform,
                oscpu = resolved.oscpu
            )
        }

        fun resolveDesktopUserAgentOverride(
            desktopMode: Boolean,
            stealthModeEnabled: Boolean,
            firefoxVersion: String = BuildConfig.FIREFOX_VERSION,
            primaryAbi: String = Build.SUPPORTED_ABIS?.firstOrNull().orEmpty(),
            identityPreset: IdentityProfilePreset = IdentityProfilePreset.NATIVE_STEALTH_LINUX,
            fingerprintingMode: FingerprintingMode = FingerprintingMode.STANDARD,
            customUserAgent: String = ""
        ): String? = resolveDesktopIdentityProfile(
            desktopMode = desktopMode,
            stealthModeEnabled = stealthModeEnabled,
            firefoxVersion = firefoxVersion,
            primaryAbi = primaryAbi,
            identityPreset = identityPreset,
            fingerprintingMode = fingerprintingMode,
            customUserAgent = customUserAgent
        )?.userAgent

        fun syncNativeIdentityPrefs(
            desktopMode: Boolean,
            stealthModeEnabled: Boolean,
            firefoxVersion: String = BuildConfig.FIREFOX_VERSION,
            primaryAbi: String = Build.SUPPORTED_ABIS?.firstOrNull().orEmpty(),
            identityPreset: IdentityProfilePreset = IdentityProfilePreset.NATIVE_STEALTH_LINUX,
            fingerprintingMode: FingerprintingMode = FingerprintingMode.STANDARD,
            customUserAgent: String = ""
        ) {
            val profile = resolveDesktopIdentityProfile(
                desktopMode = desktopMode,
                stealthModeEnabled = stealthModeEnabled,
                firefoxVersion = firefoxVersion,
                primaryAbi = primaryAbi,
                identityPreset = identityPreset,
                fingerprintingMode = fingerprintingMode,
                customUserAgent = customUserAgent
            )
            if (hasSyncedIdentityOnce && lastSyncedIdentityProfile == profile) {
                return
            }
            hasSyncedIdentityOnce = true
            lastSyncedIdentityProfile = profile

            val applyPrefs = Runnable {
                applyIdentityProfilePrefs(profile)
            }
            if (Looper.myLooper() == Looper.getMainLooper()) {
                applyPrefs.run()
            } else {
                mainLooperHandler.post(applyPrefs)
            }
        }

        @androidx.annotation.OptIn(markerClass = [ExperimentalGeckoViewApi::class])
        @OptIn(ExperimentalGeckoViewApi::class)
        private fun applyIdentityProfilePrefs(profile: DesktopIdentityProfile?) {
            runCatching {
                if (profile == null) {
                    GeckoPreferenceController.clearGeckoUserPref(PREF_UA_OVERRIDE)
                    GeckoPreferenceController.clearGeckoUserPref(PREF_APPVERSION_OVERRIDE)
                    GeckoPreferenceController.clearGeckoUserPref(PREF_PLATFORM_OVERRIDE)
                    GeckoPreferenceController.clearGeckoUserPref(PREF_OSCPU_OVERRIDE)
                } else {
                    val branch = GeckoPreferenceController.PREF_BRANCH_USER
                    GeckoPreferenceController.setGeckoPrefs(
                        listOf(
                            GeckoPreferenceController.SetGeckoPreference.setStringPref(PREF_UA_OVERRIDE, profile.userAgent, branch),
                            GeckoPreferenceController.SetGeckoPreference.setStringPref(PREF_APPVERSION_OVERRIDE, profile.appVersion, branch),
                            GeckoPreferenceController.SetGeckoPreference.setStringPref(PREF_PLATFORM_OVERRIDE, profile.platform, branch),
                            GeckoPreferenceController.SetGeckoPreference.setStringPref(PREF_OSCPU_OVERRIDE, profile.oscpu, branch)
                        )
                    )
                }
            }
        }

        fun <T> computeBulkCloseTargets(
            items: List<T>,
            anchorIdx: Int,
            direction: BulkCloseDirection,
            isPinned: (T) -> Boolean
        ): List<T> {
            if (anchorIdx !in items.indices) return emptyList()
            if (!RustCore.available) return emptyList()
            val arr = RustCore.callArray(
                "tabs.bulkCloseIndices",
                JSONObject()
                    .put("pinned", JSONArray().apply { items.forEach { put(isPinned(it)) } })
                    .put("anchorIdx", anchorIdx)
                    .put("direction", direction.name),
                "indices"
            )
            return List(arr.length()) { items[arr.optInt(it)] }
        }

        fun <T> reorderTabsAfterPinToggle(
            items: List<T>,
            toggledItem: T,
            isPinned: (T) -> Boolean,
            isMatch: (T) -> Boolean
        ): List<T> {
            val remainingIndices = items.indices.filter { !isMatch(items[it]) }
            if (!RustCore.available) return items
            val result = RustCore.call(
                "tabs.partitionAfterPinToggle",
                JSONObject().put(
                    "pinnedRemaining",
                    JSONArray().apply { remainingIndices.forEach { put(isPinned(items[it])) } }
                )
            )
            val pinnedArr = result.optJSONArray("pinnedIndices") ?: JSONArray()
            val unpinnedArr = result.optJSONArray("unpinnedIndices") ?: JSONArray()
            val out = ArrayList<T>(items.size)
            for (i in 0 until pinnedArr.length()) out.add(items[remainingIndices[pinnedArr.optInt(i)]])
            out.add(toggledItem)
            for (i in 0 until unpinnedArr.length()) out.add(items[remainingIndices[unpinnedArr.optInt(i)]])
            return out
        }

        fun <T> reorderByIds(
            items: List<T>,
            orderedIds: List<String>,
            idOf: (T) -> String,
            isPinned: (T) -> Boolean
        ): List<T> {
            if (!RustCore.available) return items
            val arr = RustCore.callArray(
                "tabs.reorderByIds",
                JSONObject()
                    .put("ids", JSONArray().apply { items.forEach { put(idOf(it)) } })
                    .put("pinned", JSONArray().apply { items.forEach { put(isPinned(it)) } })
                    .put("orderedIds", JSONArray().apply { orderedIds.forEach { put(it) } }),
                "indices"
            )
            return List(arr.length()) { items[arr.optInt(it)] }
        }

        fun filterTabsByQuery(tabs: List<BrowserTab>, query: String): List<BrowserTab> {
            val clean = query.trim()
            if (clean.isEmpty()) return tabs
            if (!RustCore.available) return tabs
            val arr = RustCore.callArray(
                "tabs.filterByQuery",
                JSONObject()
                    .put("titles", JSONArray().apply { tabs.forEach { put(it.title) } })
                    .put("urls", JSONArray().apply { tabs.forEach { put(it.url) } })
                    .put("query", clean),
                "indices"
            )
            return List(arr.length()) { tabs[arr.optInt(it)] }
        }

        fun shouldAutoRecoverCrash(
            previousCrashCountInWindow: Int,
            elapsedSinceLastCrashMs: Long,
            crashWindowMs: Long = 15_000L
        ): Boolean {
            if (!RustCore.available) return false
            return RustCore.callBool(
                "tabs.shouldAutoRecoverCrash",
                JSONObject()
                    .put("previousCrashCountInWindow", previousCrashCountInWindow)
                    .put("elapsedSinceLastCrashMs", elapsedSinceLastCrashMs)
                    .put("crashWindowMs", crashWindowMs)
            )
        }

        fun shouldThrottlePopupBurst(
            recentTimestampsMs: Collection<Long>,
            nowMs: Long,
            windowMs: Long = 3_000L,
            maxPopupsInWindow: Int = 2
        ): Boolean {
            if (!RustCore.available) return false
            return RustCore.callBool(
                "tabs.shouldThrottlePopupBurst",
                JSONObject()
                    .put("timestampsMs", JSONArray(recentTimestampsMs.toList()))
                    .put("nowMs", nowMs)
                    .put("windowMs", windowMs)
                    .put("maxPopupsInWindow", maxPopupsInWindow)
            )
        }

        /**
         * Popup-burst decision for `onNewSession`. Google sign-in popups
         * (accounts.google.*) are exempt: a site that already spawned ad
         * popups must not be able to starve the user's explicit
         * "Sign in with Google" window, whose completion postMessages the
         * opener and closes itself.
         */
        fun shouldThrottleNewSessionPopup(
            uri: String?,
            recentTimestampsMs: Collection<Long>,
            nowMs: Long
        ): Boolean {
            if (RustCore.available) {
                return RustCore.callBool(
                    "tabs.shouldThrottleNewSessionPopup",
                    JSONObject()
                        .put("uri", uri ?: JSONObject.NULL)
                        .put("timestampsMs", JSONArray(recentTimestampsMs.toList()))
                        .put("nowMs", nowMs)
                )
            }
            return false
        }

        fun buildLoadErrorHtml(
            uri: String?,
            errorCode: Int,
            errorCategory: Int,
            retrying: Boolean = false,
            attempt: Int = 0
        ): String {
            if (RustCore.available) {
                val kind = when (errorCode) {
                    WebRequestError.ERROR_HTTPS_ONLY -> "HTTPS_ONLY"
                    WebRequestError.ERROR_BAD_HSTS_CERT,
                    WebRequestError.ERROR_SECURITY_SSL,
                    WebRequestError.ERROR_SECURITY_BAD_CERT -> "BAD_CERT"
                    WebRequestError.ERROR_UNKNOWN_HOST,
                    WebRequestError.ERROR_OFFLINE -> "UNKNOWN_HOST"
                    WebRequestError.ERROR_NET_TIMEOUT -> "TIMEOUT"
                    WebRequestError.ERROR_CONNECTION_REFUSED -> "REFUSED"
                    else -> "OTHER"
                }
                val category = when (errorCategory) {
                    WebRequestError.ERROR_CATEGORY_SECURITY -> "SECURITY"
                    WebRequestError.ERROR_CATEGORY_NETWORK -> "NETWORK"
                    else -> "OTHER"
                }
                return RustCore.callString(
                    "tabs.buildLoadErrorHtml",
                    JSONObject()
                        .put("uri", uri ?: JSONObject.NULL)
                        .put("kind", kind)
                        .put("category", category)
                        .put("errorCode", errorCode)
                        .put("retrying", retrying)
                        .put("attempt", attempt),
                    "html"
                )
            }
            return "<html><body><h1>Page failed to load</h1></body></html>"
        }

    }

    fun reopenLastClosedTab(): BrowserTab? = reopenClosedTabAt(0)

    fun reopenClosedTabAt(index: Int): BrowserTab? {
        if (index < 0 || index >= closedTabStack.size) return null
        val record = closedTabStack.removeAt(index)
        syncClosedTabsFlow()
        return openNewTab(
            initialUrl = record.url,
            isPrivate = record.isPrivate,
            desktopMode = record.isDesktopMode,
            select = true
        )
    }

    fun navigateBack(source: String = "ui"): Boolean {
        val tab = activeTab() ?: return false
        val now = android.os.SystemClock.elapsedRealtime()
        pendingHistoryNav[tab.id] = HistoryNavDirection.BACK to now
        val urlLog = sanitizeNavUrlForLog(tab.url, tab.isPrivate)
        val msg = "navigateBack src=$source canGoBack=${tab.canGoBack} canGoForward=${tab.canGoForward} loading=${tab.isLoading} url=$urlLog"
        WebDebugLogger.log("BACK_NAV", msg, force = true)
        android.util.Log.d("DextopNav", msg)
        tab.session.goBack(true)
        return true
    }

    fun navigateForward(source: String = "ui"): Boolean {
        val tab = activeTab() ?: return false
        val now = android.os.SystemClock.elapsedRealtime()
        pendingHistoryNav[tab.id] = HistoryNavDirection.FORWARD to now
        val urlLog = sanitizeNavUrlForLog(tab.url, tab.isPrivate)
        val msg = "navigateForward src=$source canGoBack=${tab.canGoBack} canGoForward=${tab.canGoForward} loading=${tab.isLoading} url=$urlLog"
        WebDebugLogger.log("BACK_NAV", msg, force = true)
        android.util.Log.d("DextopNav", msg)
        tab.session.goForward(true)
        return true
    }

    fun loadInActiveTab(rawInput: String) {
        val resolved = UrlResolver.resolveInput(rawInput, repository.searchEngine)
        val tab = activeTab() ?: return
        ensureSessionOpened(tab, restoreContent = false)
        val currentSession = findTab(tab.id)?.session ?: tab.session
        adblockManager.clearPageStats(resolved)
        updateTab(tab.id) { it.copy(nativeBlockedCount = 0, hasCrashed = false, isHibernated = false) }
        loadRetryAttempts.remove(tab.id)
        currentSession.loadUri(resolved)
    }

    fun toggleDesktopModeForActiveTab(): Boolean? {
        val tab = activeTab() ?: return null
        val next = !tab.isDesktopMode
        applyDesktopSettings(tab.session, next)
        updateTab(tab.id) { it.copy(isDesktopMode = next, hasManualDesktopOverride = true) }
        val currentUrl = tab.url
        val rewritten = if (next) DesktopUrlRewriter.rewriteToDesktopIfNeeded(currentUrl) else currentUrl
        // Wait for Gecko's global UA/identity prefs to commit/clear BEFORE reloading,
        // otherwise the reload sends the stale UA (e.g. Desktop UA when switching to Mobile)
        // and background.js/desktop_spoof.js trap the tab in the wrong mode.
        syncGlobalDesktopPrefs(next) {
            if (findTab(tab.id)?.session !== tab.session || !tab.session.isOpen) return@syncGlobalDesktopPrefs
            applyDesktopSettings(tab.session, next)
            if (rewritten != currentUrl) {
                tab.session.loadUri(rewritten)
            } else {
                tab.session.reload(GeckoSession.LOAD_FLAGS_BYPASS_CACHE)
            }
        }
        return next
    }

    /**
     * Persists a per-domain Desktop/Mobile override (or clears it when null),
     * pushes the updated mobile-host list to the extension, and reloads the
     * active tab after Gecko identity prefs commit.
     */
    fun applySiteDesktopOverrideForActiveTab(overrideDesktop: Boolean?, isDesktopEnv: Boolean): Boolean? {
        val tab = activeTab() ?: return null
        val host = com.dextop.rust.adblock.AdblockRuleMatcher.normalizeHost(tab.url) ?: return null
        if (!tab.isPrivate) {
            repository.setSiteDesktopOverride(host, overrideDesktop)
            adblockManager.updateSiteDesktopMobileHosts(repository.siteDesktopMobileHosts())
        }
        val effective = resolveEffectiveDesktopMode(
            preference = repository.desktopModePreference,
            isDesktopEnv = isDesktopEnv,
            scopedChoice = repository.desktopSiteChoiceFor(isDesktopEnv),
            recordIsDesktop = null,
            siteOverride = overrideDesktop
        )
        applyDesktopSettings(tab.session, effective)
        updateTab(tab.id) {
            it.copy(isDesktopMode = effective, hasManualDesktopOverride = overrideDesktop != null)
        }
        val currentUrl = tab.url
        val rewritten = if (effective) DesktopUrlRewriter.rewriteToDesktopIfNeeded(currentUrl) else currentUrl
        syncGlobalDesktopPrefs(effective) {
            if (findTab(tab.id)?.session !== tab.session || !tab.session.isOpen) return@syncGlobalDesktopPrefs
            applyDesktopSettings(tab.session, effective)
            if (rewritten != currentUrl) {
                tab.session.loadUri(rewritten)
            } else {
                tab.session.reload(GeckoSession.LOAD_FLAGS_BYPASS_CACHE)
            }
        }
        return effective
    }

    private fun currentMediaSession(): MediaSession? {
        val playingTab = _tabs.value.firstOrNull { it.isMediaPlaying }
        if (playingTab != null) {
            activeMediaSessions[playingTab.id]?.let { return it }
        }
        return activeMediaSessions.values.firstOrNull()
    }

    fun playActiveMedia() {
        currentMediaSession()?.play()
    }

    fun pauseActiveMedia() {
        currentMediaSession()?.pause()
    }

    fun stopActiveMedia() {
        currentMediaSession()?.stop()
    }

    fun notifyActiveMediaAudioFocus(change: Int) {
        currentMediaSession()?.notifySystemAudioFocusChange(change)
    }

    fun hasActiveMediaSession(): Boolean = activeMediaSessions.isNotEmpty()

    fun isAnyMediaPlaying(): Boolean = _tabs.value.any { it.isMediaPlaying }

    fun isActiveTabMediaPlaying(): Boolean = activeTab()?.isMediaPlaying == true

    /**
     * Records live HTML5 `<video>` dimensions reported from the content script
     * so inline videos (before tapping fullscreen) get accurate PiP aspect
     * ratios and video-only auto-PiP eligibility.
     */
    fun updateActiveVideoDimensions(width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        val active = activeTab() ?: return
        val prev = mediaVideoDims[active.id]
        val next = width to height
        if (prev != next || !mediaHasVideoTabs.contains(active.id)) {
            mediaVideoDims[active.id] = next
            mediaHasVideoTabs.add(active.id)
            onMediaVideoInfoChanged?.invoke()
        }
    }

    /**
     * True when the foreground (active) tab is playing video media suitable
     * for PiP. Avoids entering PiP onto a non-video tab just because a
     * background tab is playing audio/music.
     */
    fun isActiveTabVideoEligibleForPip(): Boolean {
        val active = activeTab() ?: return false
        if (!active.isMediaPlaying) return false
        if (mediaVideoDims.containsKey(active.id)) return true
        if (mediaHasVideoTabs.contains(active.id)) return true
        return active.mediaTitle.isNotBlank()
    }

    /**
     * Real video dimensions (width to height) for the tab that should
     * drive PiP: prefer the active playing tab, else any playing tab with
     * known dims. Null when no fullscreen metadata was ever delivered.
     */
    fun activeMediaVideoSize(): Pair<Int, Int>? {
        val liveIds = _tabs.value.map { it.id }.toSet()
        mediaVideoDims.keys.retainAll(liveIds)
        val active = activeTab()
        if (active != null && active.isMediaPlaying) {
            mediaVideoDims[active.id]?.let { return it }
        }
        val playingTab = _tabs.value.firstOrNull { it.isMediaPlaying }
        playingTab?.let { mediaVideoDims[it.id]?.let { dims -> return dims } }
        return _tabs.value.firstNotNullOfOrNull { mediaVideoDims[it.id] }
    }

    /** True when a playing/known tab reported actual video tracks. */
    fun activeMediaHasVideo(): Boolean =
        _tabs.value.any { it.isMediaPlaying && mediaHasVideoTabs.contains(it.id) }

    /** Re-assert setActive(true) on playing/active-media tabs (activity-stop path). */
    fun ensurePlayingTabSessionActive() {
        _tabs.value
            .filter { it.isMediaPlaying || activeMediaSessions.containsKey(it.id) }
            .forEach { tab ->
                if (tab.session.isOpen) {
                    runCatching { tab.session.setActive(true) }
                }
            }
    }

    fun syncDesktopModeForAutoDex(desktopMode: Boolean) {
        val activeTab = activeTab()
        val activeTarget = if (activeTab?.hasManualDesktopOverride == true) activeTab.isDesktopMode else desktopMode
        syncGlobalDesktopPrefs(activeTarget)
        // Single mapped assignment: per-tab updateTab calls copied the whole list N times.
        var changed = false
        val mapped = _tabs.value.map { tab ->
            if (shouldAutoSyncTab(tab.hasManualDesktopOverride, tab.isDesktopMode, desktopMode)) {
                applyDesktopSettings(tab.session, desktopMode)
                changed = true
                tab.copy(isDesktopMode = desktopMode)
            } else {
                tab
            }
        }
        if (changed) _tabs.value = mapped
    }

    fun applyPreferenceDesktopModeToAllTabs(desktopMode: Boolean) {
        syncGlobalDesktopPrefs(desktopMode)
        var changed = false
        val mapped = _tabs.value.map { tab ->
            applyDesktopSettings(tab.session, desktopMode)
            if (tab.isDesktopMode != desktopMode || tab.hasManualDesktopOverride) {
                changed = true
                tab.copy(isDesktopMode = desktopMode, hasManualDesktopOverride = false)
            } else {
                tab
            }
        }
        if (changed) _tabs.value = mapped
    }

    fun refreshDesktopSettingsForAllTabs() {
        val pref = repository.desktopModePreference
        // For the global ALWAYS_DESKTOP / MOBILE preferences the preference wins over any
        // per-tab snapshot; AUTO_DEX keeps each tab's own mode (manual overrides included).
        fun targetFor(tab: BrowserTab): Boolean = when {
            // Explicit per-tab user overrides always win (e.g. toolbar Desktop toggle).
            tab.hasManualDesktopOverride -> tab.isDesktopMode
            pref == com.dextop.rust.dex.DesktopModePreference.ALWAYS_DESKTOP -> true
            pref == com.dextop.rust.dex.DesktopModePreference.MOBILE -> false
            else -> tab.isDesktopMode // AUTO_DEX: keep per-tab mode
        }
        val activeTarget = activeTab()?.let { targetFor(it) } ?: true
        syncGlobalDesktopPrefs(activeTarget)
        var changed = false
        val mapped = _tabs.value.map { tab ->
            val target = targetFor(tab)
            applyDesktopSettings(tab.session, target)
            if (tab.isDesktopMode != target) {
                changed = true
                tab.copy(isDesktopMode = target, hasManualDesktopOverride = false)
            } else {
                tab
            }
        }
        if (changed) _tabs.value = mapped
        WebDebugLogger.log(
            "DESKTOP_MODE",
            "refreshDesktopSettings pref=$pref activeTarget=$activeTarget widthDp=${uiContext.resources.configuration.screenWidthDp} " +
                "viewport=${_tabs.value.firstOrNull { it.id == _activeTabId.value }?.session?.settings?.viewportMode}",
        )
    }

    /**
     * Re-assert each tab's own desktop/mobile mode after restore (used by
     * the update heal). Unlike refreshDesktopSettingsForAllTabs this never
     * re-derives modes from the global preference, so a restored mobile
     * tab cannot be flipped to a wide desktop viewport by the heal path.
     */
    fun reassertRestoredDesktopSettings() {
        _tabs.value.forEach { tab ->
            applyDesktopSettings(tab.session, tab.isDesktopMode)
        }
    }

    private var lastViewportWidthSyncDp: Int = -1

    fun refreshViewportMode() {
        val widthDp = uiContext.resources.configuration.screenWidthDp
        var desktopTabs = 0
        _tabs.value.forEach { tab ->
            if (tab.isDesktopMode) desktopTabs++
            val viewportMode = resolveViewportMode(tab.isDesktopMode)
            if (tab.session.settings.viewportMode != viewportMode) {
                tab.session.settings.viewportMode = viewportMode
            }
        }
        // Keep the desktop-viewport floor capped at the current window
        // width: a narrow freeform (DeX) window otherwise renders a 1280px
        // desktop layout scaled down. Spec equality inside the sync makes
        // unchanged mode+width a no-op.
        if (widthDp != lastViewportWidthSyncDp) {
            lastViewportWidthSyncDp = widthDp
            adblockManager.syncNativeFingerprintPrefs(windowWidthDp = widthDp)
        }
        WebDebugLogger.log(
            "DESKTOP_MODE",
            "refreshViewport widthDp=$widthDp floor=${FingerprintProfileEngine.resolveDesktopViewportWidthPx(widthDp)} tabs=${_tabs.value.size} desktopTabs=$desktopTabs",
        )
    }

    private fun resolveViewportMode(desktopMode: Boolean): Int =
        resolveDesktopViewportMode(desktopMode)

    fun refreshTrackingProtectionForUrl(@Suppress("UNUSED_PARAMETER") url: String?) {
        _tabs.value.forEach { tab ->
            tab.session.settings.useTrackingProtection = adblockManager.isProtectedForUrl(tab.url)
        }
    }

    /**
     * Non-destructive session teardown for active-profile storage wipes.
     * Closes open GeckoSessions and clears transient per-tab state while keeping
     * [tabScope], [persistExecutor], and [onMediaVideoInfoChanged] alive for
     * subsequent [switchToProfileContext] reuse.
     */
    fun releaseSessionsForWipe() {
        ++persistSeq
        persistHandler.removeCallbacks(persistRunnable)
        persistHandler.removeCallbacks(nativeBlockFlushRunnable)
        nativeBlockFlushScheduled = false
        pendingNativeBlockDeltas.clear()
        loadRetryAttempts.clear()
        activeMediaSessions.clear()
        mediaVideoDims.clear()
        mediaHasVideoTabs.clear()
        recentDesktopRewrites.clear()
        recentPopupTimestamps.clear()
        pendingPopupTabIds.clear()
        closedTabStack.clear()
        syncClosedTabsFlow()
        val oldTabs = _tabs.value
        _tabs.value = emptyList()
        _activeTabId.value = null
        _tabGroups.value = emptyList()
        lastNotifiedActiveSession = null
        lastNotifiedWasOpen = false
        oldTabs.forEach {
            clearSessionDelegates(it.session)
            callbacks.onSessionClosed(it.session)
            runCatching { it.session.close() }
        }
    }

    fun closeAllSessions() {
        isClosed = true
        ++persistSeq
        persistHandler.removeCallbacks(persistRunnable)
        persistHandler.removeCallbacks(nativeBlockFlushRunnable)
        nativeBlockFlushScheduled = false
        pendingNativeBlockDeltas.clear()
        tabScope.cancel()
        loadRetryAttempts.clear()
        // TabManager is per-Activity; release its persist thread instead of leaking
        // one daemon thread per multi-window instance. shutdown() drains queued writes.
        persistExecutor.shutdown()
        activeMediaSessions.clear()
        mediaVideoDims.clear()
        mediaHasVideoTabs.clear()
        recentDesktopRewrites.clear()
        recentPopupTimestamps.clear()
        pendingPopupTabIds.clear()
        closedTabStack.clear()
        syncClosedTabsFlow()
        onMediaVideoInfoChanged = null
        _tabs.value.forEach {
            clearSessionDelegates(it.session)
            callbacks.onSessionClosed(it.session)
            runCatching { it.session.close() }
        }
        lastNotifiedActiveSession = null
        _tabs.value = emptyList()
        _activeTabId.value = null
        _tabGroups.value = emptyList()
    }

    fun onFaviconDiscovered(pageUrl: String, iconUrl: String) {
        val discoveredOrigin = FaviconLoader.normalizeOriginKey(pageUrl) ?: return
        val matchingTabs = _tabs.value.filter {
            !it.isPrivate && FaviconLoader.normalizeOriginKey(it.url) == discoveredOrigin
        }
        if (matchingTabs.isEmpty()) return
        matchingTabs.forEach { tab ->
            refreshFaviconForTab(tab.id, pageUrl, iconUrl, allowThirdPartyFallback = false)
        }
    }

    private fun refreshFaviconForTab(
        tabId: String,
        pageUrl: String,
        hintIconUrl: String?,
        allowThirdPartyFallback: Boolean = false
    ) {
        val tab = findTab(tabId) ?: return
        if (tab.isPrivate && hintIconUrl.isNullOrBlank()) return
        val targetOrigin = FaviconLoader.normalizeOriginKey(pageUrl) ?: return
        val ctxKey = activeContextId ?: "default"
        tabScope.launch {
            val bmp = FaviconLoader.loadFavicon(
                pageUrl = pageUrl,
                iconHintUrl = hintIconUrl,
                isPrivate = tab.isPrivate,
                allowThirdPartyFallback = !tab.isPrivate && allowThirdPartyFallback,
                contextId = ctxKey
            ) ?: return@launch
            updateTab(tabId) { current ->
                if (FaviconLoader.normalizeOriginKey(current.url) == targetOrigin) {
                    current.copy(favicon = bmp)
                } else {
                    current
                }
            }
        }
    }

    private fun createConfiguredSession(
        isPrivate: Boolean,
        desktopMode: Boolean
    ): GeckoSession {
        val snap = adblockManager.status.value
        val ctxId = activeContextId
        val builder = GeckoSessionSettings.Builder()
            .usePrivateMode(isPrivate)
            .apply {
                if (!isPrivate && !ctxId.isNullOrBlank()) {
                    contextId(ctxId)
                }
            }
            .useTrackingProtection(snap.globalEnabled)
            .userAgentMode(
                if (desktopMode) GeckoSessionSettings.USER_AGENT_MODE_DESKTOP
                else GeckoSessionSettings.USER_AGENT_MODE_MOBILE
            )
            .viewportMode(resolveViewportMode(desktopMode))
            .displayMode(GeckoSessionSettings.DISPLAY_MODE_BROWSER)
            .allowJavascript(true)
            .suspendMediaWhenInactive(false)
        resolveDesktopUserAgentOverride(
            desktopMode = desktopMode,
            stealthModeEnabled = snap.stealthModeEnabled,
            identityPreset = snap.identityPreset,
            fingerprintingMode = snap.fingerprintingMode,
            customUserAgent = snap.customUserAgent
        )?.let { ua ->
            builder.userAgentOverride(ua)
        }
        return GeckoSession(builder.build())
    }

    private fun applyDesktopSettings(session: GeckoSession, desktopMode: Boolean) {
        val snap = adblockManager.status.value
        session.settings.userAgentMode =
            if (desktopMode) GeckoSessionSettings.USER_AGENT_MODE_DESKTOP
            else GeckoSessionSettings.USER_AGENT_MODE_MOBILE
        session.settings.userAgentOverride = resolveDesktopUserAgentOverride(
            desktopMode = desktopMode,
            stealthModeEnabled = snap.stealthModeEnabled,
            identityPreset = snap.identityPreset,
            fingerprintingMode = snap.fingerprintingMode,
            customUserAgent = snap.customUserAgent
        )
        session.settings.viewportMode = resolveViewportMode(desktopMode)
    }

    private fun updateTab(tabId: String, transform: (BrowserTab) -> BrowserTab) {
        val current = _tabs.value
        val idx = current.indexOfFirst { it.id == tabId }
        if (idx < 0) return
        val newTab = transform(current[idx])
        if (newTab == current[idx]) return
        val updated = current.toMutableList()
        updated[idx] = newTab
        _tabs.value = updated
    }

    fun findTab(tabId: String): BrowserTab? = _tabs.value.firstOrNull { it.id == tabId }

    private fun wireSessionDelegates(tabId: String, session: GeckoSession) {
        callbacks.attachPromptDelegate(session)
        callbacks.attachPermissionDelegate(session)
        callbacks.onSessionCreated(session)

        session.contentDelegate = object : GeckoSession.ContentDelegate {
            override fun onTitleChange(session: GeckoSession, title: String?) {
                val clean = title?.takeIf { it.isNotBlank() } ?: return
                updateTab(tabId) { it.copy(title = clean) }
                findTab(tabId)?.let { tab ->
                    if (!tab.isPrivate && tab.url.isNotBlank()) {
                        repository.recordVisit(clean, tab.url)
                    }
                }
            }

            override fun onFullScreen(session: GeckoSession, fullScreen: Boolean) {
                findTab(tabId)?.let { callbacks.onFullScreenChanged(it, fullScreen) }
            }

            override fun onCloseRequest(session: GeckoSession) {
                val currentDesktop = findTab(tabId)?.isDesktopMode ?: true
                closeTab(tabId, currentDesktop)
            }

            override fun onContextMenu(
                session: GeckoSession,
                screenX: Int,
                screenY: Int,
                element: GeckoSession.ContentDelegate.ContextElement
            ) {
                findTab(tabId)?.let { tab ->
                    callbacks.onContextMenuRequested(tab, screenX, screenY, element)
                }
            }

            override fun onExternalResponse(session: GeckoSession, response: WebResponse) {
                val tab = findTab(tabId)
                callbacks.onExternalDownload(
                    response = response,
                    pageUrl = tab?.url,
                    isPrivate = tab?.isPrivate ?: session.settings.usePrivateMode
                )
            }

            override fun onCrash(session: GeckoSession) {
                val tab = findTab(tabId) ?: return
                val msg = if (tab.isPrivate) {
                    "Content process crashed in private tab"
                } else {
                    "Content process crashed on url=${tab.url.substringBefore('?')}"
                }
                CrashLogger.logNonFatal(
                    appContext,
                    "GeckoSession.onCrash",
                    null,
                    msg
                )
                handleSessionTermination(tab, session, isCrash = true)
            }

            override fun onKill(session: GeckoSession) {
                val tab = findTab(tabId) ?: return
                val msg = if (tab.isPrivate) {
                    "Content process killed in private tab"
                } else {
                    "Content process killed on url=${tab.url.substringBefore('?')}"
                }
                CrashLogger.logNonFatal(
                    appContext,
                    "GeckoSession.onKill",
                    null,
                    msg
                )
                handleSessionTermination(tab, session, isCrash = false)
            }
        }

        session.mediaSessionDelegate = object : MediaSession.Delegate {
            override fun onActivated(session: GeckoSession, mediaSession: MediaSession) {
                WebDebugLogger.log("MEDIA_DEBUG", "media activated tab=${tabId.take(8)}", force = true)
                activeMediaSessions[tabId] = mediaSession
                val muted = findTab(tabId)?.isMuted == true
                if (muted) {
                    runCatching { mediaSession.muteAudio(true) }
                }
                updateTab(tabId) { it.copy(isMediaPlaying = true) }
            }

            override fun onDeactivated(session: GeckoSession, mediaSession: MediaSession) {
                WebDebugLogger.log("MEDIA_DEBUG", "media deactivated tab=${tabId.take(8)}", force = true)
                activeMediaSessions.remove(tabId)
                mediaVideoDims.remove(tabId)
                mediaHasVideoTabs.remove(tabId)
                onMediaVideoInfoChanged?.invoke()
                updateTab(tabId) { it.copy(isMediaPlaying = false, mediaTitle = "") }
            }

            override fun onFullscreen(
                session: GeckoSession,
                mediaSession: MediaSession,
                fullscreen: Boolean,
                metadata: MediaSession.ElementMetadata?
            ) {
                // ElementMetadata carries the video element's real size —
                // the correct PiP aspect source (the whole-view rect is
                // the portrait phone screen, not the video).
                if (metadata == null) {
                    WebDebugLogger.log(
                        "MEDIA_DEBUG",
                        "media fullscreen=$fullscreen tab=${tabId.take(8)} metadata=null",
                        force = true,
                    )
                    return
                }
                val w = metadata.width.toInt()
                val h = metadata.height.toInt()
                WebDebugLogger.log(
                    "MEDIA_DEBUG",
                    "media fullscreen=$fullscreen tab=${tabId.take(8)} size=${w}x$h " +
                        "videoTracks=${metadata.videoTrackCount} audioTracks=${metadata.audioTrackCount}",
                    force = true,
                )
                if (metadata.videoTrackCount > 0) {
                    mediaHasVideoTabs.add(tabId)
                } else {
                    mediaHasVideoTabs.remove(tabId)
                }
                if (w > 0 && h > 0) {
                    mediaVideoDims[tabId] = w to h
                }
                onMediaVideoInfoChanged?.invoke()
            }

            override fun onMetadata(
                session: GeckoSession,
                mediaSession: MediaSession,
                metadata: MediaSession.Metadata
            ) {
                val title = metadata.title?.trim().orEmpty()
                if (title.isNotEmpty()) {
                    updateTab(tabId) { it.copy(mediaTitle = title) }
                }
            }

            override fun onPlay(session: GeckoSession, mediaSession: MediaSession) {
                WebDebugLogger.log("MEDIA_DEBUG", "media play tab=${tabId.take(8)}", force = true)
                activeMediaSessions[tabId] = mediaSession
                updateTab(tabId) { it.copy(isMediaPlaying = true) }
            }

            override fun onPause(session: GeckoSession, mediaSession: MediaSession) {
                WebDebugLogger.log("MEDIA_DEBUG", "media pause tab=${tabId.take(8)}", force = true)
                updateTab(tabId) { it.copy(isMediaPlaying = false) }
            }

            override fun onStop(session: GeckoSession, mediaSession: MediaSession) {
                WebDebugLogger.log("MEDIA_DEBUG", "media stop tab=${tabId.take(8)}", force = true)
                activeMediaSessions.remove(tabId)
                mediaVideoDims.remove(tabId)
                mediaHasVideoTabs.remove(tabId)
                onMediaVideoInfoChanged?.invoke()
                updateTab(tabId) { it.copy(isMediaPlaying = false) }
            }
        }

        session.historyDelegate = object : GeckoSession.HistoryDelegate {
            override fun onHistoryStateChange(
                session: GeckoSession,
                historyList: GeckoSession.HistoryDelegate.HistoryList
            ) {
                val idx = historyList.currentIndex
                val total = historyList.size
                val canBack = idx > 0
                val canFwd = idx >= 0 && idx < total - 1
                updateTab(tabId) {
                    if (it.canGoBack == canBack && it.canGoForward == canFwd) it
                    else it.copy(canGoBack = canBack, canGoForward = canFwd)
                }
                if (tabId == _activeTabId.value) {
                    val t = findTab(tabId)
                    val msg = "HIST_STATE idx=$idx/$total canBack=$canBack canFwd=$canFwd url=${sanitizeNavUrlForLog(t?.url, t?.isPrivate == true)}"
                    android.util.Log.d("DextopNav", msg)
                    WebDebugLogger.log("HIST_STATE", msg, force = false)
                }
            }
        }

        session.progressDelegate = object : GeckoSession.ProgressDelegate {
            override fun onPageStart(session: GeckoSession, url: String) {
                // Popup tab from onNewSession: Gecko has opened its
                // session by now, so it is safe to select/attach it.
                selectPendingPopupTab(tabId)
                callbacks.resetSessionPromptState(session)
                ensureActiveSessionNotified(session)
                val tabSnapshot = findTab(tabId)
                val isPriv = tabSnapshot?.isPrivate == true
                if (!isPriv) {
                    adblockManager.clearPageStats(url)
                }
                session.settings.useTrackingProtection = adblockManager.isProtectedForUrl(url)
                val nextOrigin = FaviconLoader.normalizeOriginKey(url)
                val prevOrigin = FaviconLoader.normalizeOriginKey(tabSnapshot?.url)
                val cached = FaviconLoader.getCachedForPage(url, isPriv, activeContextId ?: "default")
                // A real navigation (previous page was non-blank and different)
                // means history has a previous entry; repair the canGoBack
                // mirror until Gecko's onCanGoBack delegate confirms/corrects,
                // EXCEPT while traversing BACK (which would falsely pin canGoBack=true).
                val prevUrl = tabSnapshot?.url.orEmpty()
                val navigatedToNewUrl = prevUrl.isNotBlank() &&
                    !prevUrl.equals("about:blank", ignoreCase = true) && prevUrl != url
                val pendingNav = pendingHistoryNav[tabId]
                val allowForceBack = shouldForceCanGoBackOnNav(
                    pendingDir = pendingNav?.first,
                    pendingAtMs = pendingNav?.second ?: 0L,
                    nowMs = android.os.SystemClock.elapsedRealtime()
                )
                if (tabId == _activeTabId.value) {
                    val msg = "onPageStart dir=${pendingNav?.first ?: "NONE"} url=${sanitizeNavUrlForLog(url, isPriv)}"
                    android.util.Log.d("DextopNav", msg)
                    WebDebugLogger.log("BACK_NAV", msg, force = false)
                }
                updateTab(tabId) {
                    val keepExisting = prevOrigin != null && prevOrigin == nextOrigin && it.favicon != null
                    it.copy(
                        url = url,
                        canGoBack = if (navigatedToNewUrl && allowForceBack) true else it.canGoBack,
                        favicon = if (keepExisting) it.favicon else cached,
                        isLoading = true,
                        progress = 10,
                        isSecure = false,
                        securityHost = "",
                        securityOrigin = "",
                        securityMode = 0,
                        hasCrashed = false,
                        isHibernated = false,
                        nativeBlockedCount = 0
                    )
                }
            }

            override fun onProgressChange(session: GeckoSession, progress: Int) {
                updateTab(tabId) {
                    it.copy(
                        progress = progress,
                        isLoading = progress in 1..99
                    )
                }
            }

            override fun onPageStop(session: GeckoSession, success: Boolean) {
                if (success) loadRetryAttempts.remove(tabId)
                val finishedNav = pendingHistoryNav.remove(tabId)
                if (tabId == _activeTabId.value && finishedNav != null) {
                    val t = findTab(tabId)
                    val msg = "onPageStop dir=${finishedNav.first} ok=$success canGoBack=${t?.canGoBack} canGoForward=${t?.canGoForward} url=${sanitizeNavUrlForLog(t?.url, t?.isPrivate == true)}"
                    android.util.Log.d("DextopNav", msg)
                    WebDebugLogger.log("BACK_NAV", msg, force = true)
                }
                updateTab(tabId) {
                    it.copy(
                        isLoading = false,
                        progress = 100,
                        crashCount = if (success) 0 else it.crashCount
                    )
                }
                findTab(tabId)?.let { tab ->
                    if (success && !tab.isPrivate && tab.url.isNotBlank()) {
                        repository.recordVisit(tab.title, tab.url)
                    }
                    if (!tab.isPrivate &&
                        (tab.url.startsWith("http://", ignoreCase = true) ||
                            tab.url.startsWith("https://", ignoreCase = true))
                    ) {
                        refreshFaviconForTab(
                            tabId = tab.id,
                            pageUrl = tab.url,
                            hintIconUrl = adblockManager.getFaviconHint(tab.url),
                            allowThirdPartyFallback = true
                        )
                    }
                    schedulePersistOpenTabs()
                }
                if (success && tabId == _activeTabId.value && WebDebugLogger.isEnabled(appContext)) {
                    // One small, opt-in probe per finished active-tab load. This captures the
                    // actual CSS viewport Gecko laid out, which is the only reliable way to
                    // distinguish a window-size issue from a desktop-mode/viewport-mode issue.
                    val pageUrl = findTab(tabId)?.url
                    tabScope.launch {
                        val result = adblockManager.executeScriptInTab(
                            targetUrl = pageUrl,
                            code = VIEWPORT_METRICS_SCRIPT,
                            timeoutMs = 4_000L
                        )
                        WebDebugLogger.log(
                            "VIEWPORT",
                            result.optString("resultJson", result.toString()),
                        )
                    }
                }
            }

            override fun onSecurityChange(
                session: GeckoSession,
                securityInfo: GeckoSession.ProgressDelegate.SecurityInformation
            ) {
                updateTab(tabId) {
                    it.copy(
                        isSecure = securityInfo.isSecure,
                        securityHost = securityInfo.host.orEmpty(),
                        securityOrigin = securityInfo.origin.orEmpty(),
                        securityMode = securityInfo.securityMode
                    )
                }
            }

            override fun onSessionStateChange(
                session: GeckoSession,
                sessionState: GeckoSession.SessionState
            ) {
                updateTab(tabId) { it.copy(sessionState = sessionState) }
                schedulePersistOpenTabs()
            }
        }

        session.navigationDelegate = object : GeckoSession.NavigationDelegate {
            override fun onLocationChange(
                session: GeckoSession,
                url: String?,
                perms: MutableList<GeckoSession.PermissionDelegate.ContentPermission>,
                hasUserGesture: Boolean
            ) {
                // Fallback selection point for popup tabs whose first
                // load is an about:blank / JS-driven navigation.
                selectPendingPopupTab(tabId)
                val cleanUrl = url.orEmpty()
                val (suppressBlank, clearGuard) = evaluateBlankLocationGuard(
                    suppressBlankLocationTabId,
                    tabId,
                    cleanUrl
                )
                if (clearGuard) suppressBlankLocationTabId = null
                if (suppressBlank) return
                session.settings.useTrackingProtection = adblockManager.isProtectedForUrl(cleanUrl)
                val tabSnapshot = findTab(tabId)
                val isPriv = tabSnapshot?.isPrivate == true
                val pendingNav = pendingHistoryNav[tabId]
                val allowForceBack = shouldForceCanGoBackOnNav(
                    pendingDir = pendingNav?.first,
                    pendingAtMs = pendingNav?.second ?: 0L,
                    nowMs = android.os.SystemClock.elapsedRealtime()
                )
                if (tabId == _activeTabId.value) {
                    val msg = "onLocationChange dir=${pendingNav?.first ?: "NONE"} gesture=$hasUserGesture url=${sanitizeNavUrlForLog(cleanUrl, isPriv)}"
                    android.util.Log.d("DextopNav", msg)
                    WebDebugLogger.log("BACK_NAV", msg, force = pendingNav != null)
                }
                val cachedFavicon = FaviconLoader.getCachedForPage(cleanUrl, isPriv, activeContextId ?: "default")
                updateTab(tabId) {
                    val sameOrigin = FaviconLoader.normalizeOriginKey(it.url) ==
                        FaviconLoader.normalizeOriginKey(cleanUrl)
                    it.copy(
                        url = cleanUrl,
                        // Same mirror repair as onPageStart, for same-document
                        // (pushState) navigations that never fire onPageStart.
                        canGoBack = if (allowForceBack && it.url.isNotBlank() &&
                            !it.url.equals("about:blank", ignoreCase = true) &&
                            it.url != cleanUrl
                        ) true else it.canGoBack,
                        favicon = if (sameOrigin) (it.favicon ?: cachedFavicon) else cachedFavicon,
                        title = if (it.title == "New Tab" || it.title == "Private Tab") {
                            UrlResolver.displayHost(cleanUrl).ifBlank { it.title }
                        } else {
                            it.title
                        }
                    )
                }
                if (!isPriv &&
                    (cleanUrl.startsWith("http://", ignoreCase = true) ||
                        cleanUrl.startsWith("https://", ignoreCase = true))
                ) {
                    refreshFaviconForTab(
                        tabId = tabId,
                        pageUrl = cleanUrl,
                        hintIconUrl = adblockManager.getFaviconHint(cleanUrl),
                        allowThirdPartyFallback = false
                    )
                }
            }

            override fun onCanGoBack(session: GeckoSession, canGoBack: Boolean) {
                updateTab(tabId) { it.copy(canGoBack = canGoBack) }
            }

            override fun onCanGoForward(session: GeckoSession, canGoForward: Boolean) {
                updateTab(tabId) { it.copy(canGoForward = canGoForward) }
            }

            override fun onLoadRequest(
                session: GeckoSession,
                request: GeckoSession.NavigationDelegate.LoadRequest
            ): GeckoResult<AllowOrDeny>? {
                val uri = request.uri
                val isHttpOrHttps = uri.startsWith("http://", ignoreCase = true) ||
                    uri.startsWith("https://", ignoreCase = true)
                val isWebScheme = isHttpOrHttps ||
                    uri.startsWith("about:", ignoreCase = true) ||
                    uri.startsWith("data:", ignoreCase = true) ||
                    uri.startsWith("blob:", ignoreCase = true) ||
                    uri.startsWith("moz-extension:", ignoreCase = true) ||
                    uri.startsWith("view-source:", ignoreCase = true)

                // Magnet links start torrent downloads inside Dextop
                // (file picker in the Downloads flow) instead of being
                // handed to an external app or loaded by Gecko.
                if (uri.startsWith("magnet:", ignoreCase = true)) {
                    val magnetPrivate = findTab(tabId)?.isPrivate ?: false
                    callbacks.onMagnetLink(uri, magnetPrivate)
                    return GeckoResult.deny()
                }

                if (!isWebScheme) {
                    if (uri.startsWith("file:", ignoreCase = true) ||
                        uri.startsWith("content:", ignoreCase = true) ||
                        uri.startsWith("javascript:", ignoreCase = true)
                    ) {
                        return GeckoResult.deny()
                    }
                    callbacks.onExternalUriNavigation(uri)
                    return GeckoResult.deny()
                }

                val currentTab = findTab(tabId)
                val pendingNav = pendingHistoryNav[tabId]
                val isHistoryTraversal = shouldSkipDesktopRewriteForHistoryNav(
                    pendingDir = pendingNav?.first,
                    pendingAtMs = pendingNav?.second ?: 0L,
                    nowMs = android.os.SystemClock.elapsedRealtime()
                )
                if (isHttpOrHttps &&
                    !request.isRedirect &&
                    !isHistoryTraversal &&
                    request.target != GeckoSession.NavigationDelegate.TARGET_WINDOW_NEW
                ) {
                    val indieMatch = com.dextop.rust.ui.SearchFilterDialog.resolveIndieWikiIfEnabled(appContext, uri)
                    if (indieMatch != null) {
                        val (target, _) = indieMatch
                        val now = System.currentTimeMillis()
                        val last = recentDesktopRewrites[tabId]
                        if (last == null || last.first != target || now - last.second > 4_000L) {
                            recentDesktopRewrites[tabId] = target to now
                            session.loadUri(target)
                            return GeckoResult.deny()
                        }
                    }
                }

                if (currentTab?.isDesktopMode == true &&
                    isHttpOrHttps &&
                    !request.isRedirect &&
                    !isHistoryTraversal &&
                    request.target != GeckoSession.NavigationDelegate.TARGET_WINDOW_NEW
                ) {
                    val rewritten = DesktopUrlRewriter.rewriteToDesktopIfNeeded(uri)
                    if (rewritten != uri) {
                        val now = System.currentTimeMillis()
                        val last = recentDesktopRewrites[tabId]
                        if (last == null || last.first != rewritten || now - last.second > 4_000L) {
                            recentDesktopRewrites[tabId] = rewritten to now
                            session.loadUri(rewritten)
                            return GeckoResult.deny()
                        }
                    }
                }

                // TARGET_WINDOW_NEW loads (target="_blank" links and script
                // window.open()) are intentionally NOT intercepted here.
                // Denying the load and opening a standalone tab instead
                // severs the new window from its opener: window.open()
                // returns null in the opener script and window.opener is
                // gone, so Google Sign-In (GIS) popups can authenticate but
                // can never postMessage the result back to the originating
                // site — the login appears stuck on accounts.google.com.
                // Returning null (allow) lets Gecko drive the new window
                // through onNewSession below, which creates the tab from
                // the session Gecko itself links to the opener (popup
                // burst throttling lives there).
                return null
            }

            override fun onNewSession(
                session: GeckoSession,
                uri: String
            ): GeckoResult<GeckoSession> {
                val currentTab = findTab(tabId)
                if (currentTab != null && recordAndCheckPopupBurst(tabId, uri)) {
                    callbacks.onPopupBlocked(currentTab, uri)
                    return GeckoResult.fromValue(null)
                }
                val newSession = createConfiguredSession(
                    isPrivate = currentTab?.isPrivate ?: false,
                    desktopMode = currentTab?.isDesktopMode ?: true
                )
                // The returned session MUST stay unopened: GeckoView opens
                // it, loads the popup URI, and links it to the opener
                // itself. Opening it here (e.g. by selecting the tab,
                // which opens its session) trips GeckoView's assertion
                // "Must use an unopened GeckoSession instance" and
                // crashes on the main thread. Register the tab without
                // selecting/opening it; selectPendingPopupTab() selects
                // it on first page start, when Gecko has opened it.
                val popupTab = openTabWithExistingSession(
                    session = newSession,
                    desktopMode = currentTab?.isDesktopMode ?: true,
                    select = false,
                    openIfClosed = false
                )
                pendingPopupTabIds.add(popupTab.id)
                return GeckoResult.fromValue(newSession)
            }

            override fun onLoadError(
                session: GeckoSession,
                uri: String?,
                error: WebRequestError
            ): GeckoResult<String>? {
                val tab = findTab(tabId)
                if (tab?.isPrivate != true && WebDebugLogger.isEnabled(appContext)) {
                    WebDebugLogger.log(
                        "LOAD_ERR",
                        "code=${error.code} cat=${error.category} uri=${uri.orEmpty()}"
                    )
                }

                // Automatic retry for transient network errors (max MAX_LOAD_RETRY attempts).
                val canRetry = uri != null &&
                    (uri.startsWith("http://", ignoreCase = true) || uri.startsWith("https://", ignoreCase = true)) &&
                    isTransientLoadError(error) &&
                    loadRetryAttempts.getOrDefault(tabId, 0) < MAX_LOAD_RETRY
                if (canRetry) {
                    val nextAttempt = loadRetryAttempts.getOrDefault(tabId, 0) + 1
                    loadRetryAttempts[tabId] = nextAttempt
                    updateTab(tabId) { it.copy(isLoading = false, progress = 100) }
                    tabScope.launch {
                        delay(LOAD_RETRY_DELAY_MS)
                        val liveTab = findTab(tabId)
                        // Only retry if tab is still open, on the same attempt count, and user hasn't navigated away.
                        if (session.isOpen && liveTab != null &&
                            loadRetryAttempts[tabId] == nextAttempt &&
                            (liveTab.url.isBlank() || liveTab.url == uri || liveTab.url.startsWith("data:text/html"))
                        ) {
                            session.loadUri(uri)
                        }
                    }
                    val html = buildLoadErrorHtml(uri, error.code, error.category, retrying = true, attempt = nextAttempt)
                    return GeckoResult.fromValue("data:text/html;charset=utf-8," + Uri.encode(html))
                }

                loadRetryAttempts.remove(tabId)
                updateTab(tabId) { it.copy(isLoading = false, progress = 100) }
                val html = buildLoadErrorHtml(uri, error.code, error.category)
                return GeckoResult.fromValue("data:text/html;charset=utf-8," + Uri.encode(html))
            }
        }

        session.contentBlockingDelegate = object : ContentBlocking.Delegate {
            override fun onContentBlocked(
                session: GeckoSession,
                event: ContentBlocking.BlockEvent
            ) {
                if (!event.isBlocking) return
                val tab = findTab(tabId) ?: return
                if (!tab.isPrivate) {
                    adblockManager.recordNativeBlock(tab.url, event.uri)
                    if (WebDebugLogger.isEnabled(appContext)) {
                        WebDebugLogger.log(
                            "CB_BLOCK",
                            "antiTracking=${event.antiTrackingCategory} cookie=${event.cookieBehaviorCategory} page=${tab.url} blocked=${event.uri}"
                        )
                    }
                }
                pendingNativeBlockDeltas.merge(tabId, 1) { old, one -> old + one }
                if (!nativeBlockFlushScheduled) {
                    nativeBlockFlushScheduled = true
                    persistHandler.postDelayed(nativeBlockFlushRunnable, 250L)
                }
            }
        }
    }

    /**
     * Selects a tab created via onNewSession once Gecko has opened its
     * session and started loading (first page start / location change).
     * No-op for ordinary tabs and after the first selection.
     */
    private fun selectPendingPopupTab(tabId: String) {
        if (!pendingPopupTabIds.remove(tabId)) return
        if (_tabs.value.any { it.id == tabId }) {
            selectTab(tabId)
        }
    }

    private fun recordAndCheckPopupBurst(tabId: String, uri: String? = null): Boolean {
        val now = System.currentTimeMillis()
        val queue = recentPopupTimestamps.getOrPut(tabId) { ArrayDeque() }
        while (queue.isNotEmpty() && now - queue.first() > 3_000L) {
            queue.removeFirst()
        }
        val throttled = shouldThrottleNewSessionPopup(uri, queue, now)
        queue.addLast(now)
        return throttled
    }

    private fun handleSessionTermination(tab: BrowserTab, deadSession: GeckoSession, isCrash: Boolean) {
        if (findTab(tab.id)?.session !== deadSession) return
        activeMediaSessions.remove(tab.id)
        val isActive = tab.id == _activeTabId.value
        if (!isActive) {
            // Background tab killed/crashed: keep hibernated shell instead of respawning under memory pressure.
            cleanupTabState(tab.id)
            clearSessionDelegates(deadSession)
            callbacks.onSessionClosed(deadSession)
            if (deadSession.isOpen) {
                runCatching { deadSession.close() }
            }
            val fresh = createConfiguredSession(isPrivate = tab.isPrivate, desktopMode = tab.isDesktopMode)
            wireSessionDelegates(tab.id, fresh)
            updateTab(tab.id) {
                it.copy(
                    session = fresh,
                    isHibernated = true,
                    isLoading = false,
                    isMediaPlaying = false
                )
            }
            return
        }

        val now = System.currentTimeMillis()
        val elapsed = if (tab.lastCrashAtMs > 0L) now - tab.lastCrashAtMs else Long.MAX_VALUE
        val inWindow = elapsed <= 15_000L
        val nextCount = if (inWindow) tab.crashCount + 1 else 1
        val autoRecover = shouldAutoRecoverCrash(tab.crashCount, elapsed)

        if (autoRecover) {
            updateTab(tab.id) {
                it.copy(
                    crashCount = nextCount,
                    lastCrashAtMs = now,
                    hasCrashed = false,
                    isLoading = false,
                    isMediaPlaying = false
                )
            }
            if (!deadSession.isOpen) {
                applyDesktopSettings(deadSession, tab.isDesktopMode)
                runCatching { deadSession.open(runtime) }
            }
            if (deadSession.isOpen) {
                if (tab.url.isNotBlank()) {
                    runCatching { deadSession.loadUri(tab.url) }
                } else if (!isCrash && tab.sessionState != null) {
                    runCatching { deadSession.restoreState(tab.sessionState) }
                }
                applyDesktopSettings(deadSession, tab.isDesktopMode)
                syncActiveTabForExtensions()
            }
        } else {
            // Circuit breaker tripped after repeated crashes: surface recovery card cleanly.
            if (lastNotifiedActiveSession === deadSession) lastNotifiedActiveSession = null
            clearSessionDelegates(deadSession)
            callbacks.onSessionClosed(deadSession)
            if (deadSession.isOpen) {
                runCatching { deadSession.close() }
            }
            val fresh = createConfiguredSession(isPrivate = tab.isPrivate, desktopMode = tab.isDesktopMode)
            wireSessionDelegates(tab.id, fresh)
            updateTab(tab.id) {
                it.copy(
                    session = fresh,
                    hasCrashed = true,
                    isHibernated = false,
                    isLoading = false,
                    isMediaPlaying = false,
                    crashCount = nextCount,
                    lastCrashAtMs = now
                )
            }
        }
    }
}
