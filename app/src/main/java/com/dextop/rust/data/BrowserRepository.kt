package com.dextop.rust.data

import android.content.Context
import android.content.SharedPreferences
import com.dextop.rust.RustCore
import com.dextop.rust.dex.DesktopModePreference
import com.dextop.rust.dex.DexEnvironment
import com.dextop.rust.dex.SidebarSide
import com.dextop.rust.dex.SidebarTabMode
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.Executors

/**
 * Lightweight local persistence for bookmarks, browsing history, downloads, and DeX preferences.
 */
enum class SiteDarkOverride(val label: String) {
    AUTO("Auto (Smart)"),
    ON("Force On"),
    OFF("Off for Site");

    companion object {
        fun fromStored(raw: String?): SiteDarkOverride = when (raw?.trim()?.uppercase()) {
            "ON", "FORCE_ON", "TRUE" -> ON
            "OFF", "FORCE_OFF", "FALSE" -> OFF
            else -> AUTO
        }
    }
}

class BrowserRepository(
    context: Context,
    initialProfileId: String = com.dextop.rust.profiles.BrowserProfile.DEFAULT_PROFILE_ID
) {

    companion object {
        private const val PREFS_NAME = "dextop_browser_data"

        internal fun parseDarkModeOverridesDoc(
            doc: JSONObject?,
            hostNormalizer: (String?) -> String?
        ): Map<String, SiteDarkOverride> {
            if (doc == null) return emptyMap()
            return runCatching {
                buildMap {
                    val obj = doc.optJSONObject("overrides")
                    if (obj != null) {
                        val keys = obj.keys()
                        while (keys.hasNext()) {
                            val rawKey = keys.next()
                            val h = hostNormalizer(rawKey) ?: continue
                            val mode = SiteDarkOverride.fromStored(obj.optString(rawKey, ""))
                            if (mode != SiteDarkOverride.AUTO) put(h, mode)
                        }
                    } else {
                        val arr = doc.optJSONArray("hosts")
                        if (arr != null) {
                            for (i in 0 until arr.length()) {
                                val h = hostNormalizer(arr.optString(i, ""))
                                if (h != null) put(h, SiteDarkOverride.ON)
                            }
                        }
                    }
                }
            }.getOrDefault(emptyMap())
        }

        internal fun resolveSiteDarkOverride(
            overrides: Map<String, SiteDarkOverride>,
            rawHostOrUrl: String?,
            hostNormalizer: (String?) -> String?
        ): SiteDarkOverride {
            val host = hostNormalizer(rawHostOrUrl) ?: return SiteDarkOverride.AUTO
            var candidate = host
            while (candidate.isNotEmpty()) {
                overrides[candidate]?.let { return it }
                val dot = candidate.indexOf('.')
                if (dot < 0) break
                candidate = candidate.substring(dot + 1)
            }
            return SiteDarkOverride.AUTO
        }
        private const val KEY_BOOKMARKS = "bookmarks_json"
        private const val KEY_HISTORY = "history_json"
        private const val KEY_DOWNLOADS = "downloads_json"
        private const val KEY_SEARCH_ENGINE = "search_engine"
        private const val KEY_HOME_URL = "home_url"
        private const val KEY_DESKTOP_MODE_PREF = "desktop_mode_pref"
        private const val KEY_DESKTOP_DEFAULT_MIGRATED_V45 = "desktop_default_migrated_v45"
        private const val KEY_LAST_SEEN_VERSION_CODE = "last_seen_version_code"
        private const val KEY_SHOW_BOOKMARKS_BAR = "show_bookmarks_bar"
        private const val KEY_BOTTOM_NAVIGATION_FORCED = "bottom_navigation_forced"
        private const val KEY_SIDEBAR_TAB_MODE = "sidebar_tab_mode"
        private const val KEY_SIDEBAR_SIDE = "sidebar_side"
        private const val KEY_SIDEBAR_WIDTH_DP = "sidebar_width_dp"
        private const val KEY_SIDEBAR_HOVER_EXPAND = "sidebar_hover_expand"
        private const val KEY_DESKTOP_SITE_CHOICE = "desktop_site_choice"
        private const val KEY_DESKTOP_SITE_CHOICE_PHONE = "desktop_site_choice_phone"
        private const val KEY_DESKTOP_SITE_CHOICE_DEX = "desktop_site_choice_dex"
        private const val KEY_SAVED_TABS = "saved_open_tabs_json"
        private const val KEY_SITE_PERMISSIONS = "site_permissions_json"
        private const val KEY_SITE_DESKTOP_OVERRIDES = "site_desktop_overrides_json"
        private const val KEY_THEME_STYLE_PRESET = "theme_style_preset"
        private const val KEY_FIRE_SKIP_CONFIRM = "fire_skip_confirm"
        private const val KEY_TAB_TRAILS_ENABLED = "tab_trails_enabled"
        private const val KEY_DL_MAX_CONCURRENT = "dl_max_concurrent"
        private const val KEY_DL_SPEED_LIMIT_BPS = "dl_speed_limit_bps"
        private const val KEY_DL_PER_DOWNLOAD_BPS = "dl_per_download_bps"
        private const val KEY_DL_CONNECTIONS = "dl_connections_per_download"
        private const val KEY_DL_SCHED_START_MIN = "dl_sched_start_min"
        private const val KEY_DL_SCHED_END_MIN = "dl_sched_end_min"
        private const val KEY_DL_CATEGORIES_ENABLED = "dl_categories_enabled"
        private const val KEY_DEX_UTILITY_DRAWER_ENABLED = "dex_utility_drawer_enabled"
        private const val KEY_DEX_TOOLBAR_SLOTS = "dex_toolbar_slots"
        private const val KEY_MOBILE_TOOLBAR_SLOTS = "mobile_toolbar_slots"
        private const val KEY_MOBILE_HORIZ_TAB_SWIPE = "mobile_horiz_tab_swipe"
        private const val KEY_MOBILE_SWIPE_UP_ACTION = "mobile_swipe_up_action"
        private const val KEY_MOBILE_SWIPE_DOWN_ACTION = "mobile_swipe_down_action"
        private const val KEY_MOBILE_EDGE_SWIPE_BACK = "mobile_edge_swipe_back"
        private const val MAX_HISTORY_ITEMS = 300
        private const val MAX_DOWNLOAD_ITEMS = 100
        private const val MAX_SAVED_TABS = 40
        private const val MAX_SESSION_STATE_CHARS = 32_768
        private const val MAX_TOTAL_BOOKMARKS = 5_000
        private const val MAX_BOOKMARK_IMPORT_BYTES = 8 * 1024 * 1024

        internal fun resolveDesktopModeMigration(
            storedRaw: String?,
            alreadyMigrated: Boolean
        ): DesktopModePreference {
            if (RustCore.available) {
                val args = JSONObject().apply {
                    if (storedRaw != null) put("stored", storedRaw)
                    put("alreadyMigrated", alreadyMigrated)
                }
                val result = RustCore.callOrNull("repo.desktopMigration", args)
                if (result != null) {
                    return runCatching {
                        DesktopModePreference.valueOf(result.optString("result"))
                    }.getOrDefault(DesktopModePreference.ALWAYS_DESKTOP)
                }
            }
            return DesktopModePreference.ALWAYS_DESKTOP
        }

        /**
         * True when the app version changed since the last cold start, meaning restored tabs
         * may have first-loaded before the AdShield extension re-attached after the APK update.
         * Fresh installs (null) never need the one-time desktop heal reload.
         */
        fun resolveUpdateHealNeeded(lastSeenVersionCode: Int?, currentVersionCode: Int): Boolean {
            if (RustCore.available) {
                val args = JSONObject().apply {
                    if (lastSeenVersionCode != null) put("lastSeen", lastSeenVersionCode)
                    put("current", currentVersionCode)
                }
                val result = RustCore.callOrNull("repo.healNeeded", args)
                if (result != null) return result.optBoolean("result")
            }
            return false
        }

        internal fun scopedKey(profileId: String, baseKey: String): String {
            if (RustCore.available) {
                RustCore.callOrNull(
                    "repo.scopedKey",
                    JSONObject().put("profileId", profileId).put("baseKey", baseKey)
                )?.optString("result")?.takeIf { it.isNotBlank() }?.let { return it }
            }
            return if (profileId.isBlank() || profileId == com.dextop.rust.profiles.BrowserProfile.DEFAULT_PROFILE_ID) {
                baseKey
            } else {
                "p_${profileId}_$baseKey"
            }
        }
    }

    private val prefs: SharedPreferences =
        RustStore.sharedPrefs(context.applicationContext, PREFS_NAME)
    private val bookmarksLock = Any()
    private val historyLock = Any()
    private val readingListLock = Any()
    private val darkSitesLock = Any()
    private val downloadsLock = Any()
    private val persistExecutor = Executors.newSingleThreadExecutor()

    @Volatile
    var activeProfileId: String = initialProfileId.ifBlank {
        com.dextop.rust.profiles.BrowserProfile.DEFAULT_PROFILE_ID
    }
        private set

    private fun bookmarksKey(profileId: String = activeProfileId) = scopedKey(profileId, KEY_BOOKMARKS)
    private fun historyKey(profileId: String = activeProfileId) = scopedKey(profileId, KEY_HISTORY)
    private fun downloadsKey(profileId: String = activeProfileId) = scopedKey(profileId, KEY_DOWNLOADS)
    private fun savedTabsKey(profileId: String = activeProfileId) = scopedKey(profileId, KEY_SAVED_TABS)
    private fun sitePermissionsKey(profileId: String = activeProfileId) = scopedKey(profileId, KEY_SITE_PERMISSIONS)
    private fun siteDesktopOverridesKey(profileId: String = activeProfileId) = scopedKey(profileId, KEY_SITE_DESKTOP_OVERRIDES)

    private fun repoDocName(kind: String, profileId: String = activeProfileId): String {
        val safe = profileId.ifBlank { com.dextop.rust.profiles.BrowserProfile.DEFAULT_PROFILE_ID }
            .replace(Regex("[^a-zA-Z0-9_]"), "_")
        return "repo_${kind}_${safe}.json"
    }

    private val initialBookmarksLoaded: List<BookmarkItem>? = loadBookmarks()
    private val _bookmarks = MutableStateFlow(initialBookmarksLoaded ?: emptyList())
    val bookmarks: StateFlow<List<BookmarkItem>> = _bookmarks.asStateFlow()

    private val _history = MutableStateFlow(loadHistory())
    val history: StateFlow<List<HistoryEntry>> = _history.asStateFlow()

    private val _downloads = MutableStateFlow(loadDownloads())
    val downloads: StateFlow<List<DownloadRecord>> = _downloads.asStateFlow()

    private val _readingList = MutableStateFlow(loadReadingList())
    val readingList: StateFlow<List<ReadingListItem>> = _readingList.asStateFlow()

    private val _darkModeOverrides = MutableStateFlow(loadDarkModeOverrides())
    val darkModeOverrides: StateFlow<Map<String, SiteDarkOverride>> = _darkModeOverrides.asStateFlow()

    var searchEngine: SearchEngine
        get() = runCatching {
            SearchEngine.valueOf(prefs.getString(KEY_SEARCH_ENGINE, SearchEngine.DUCKDUCKGO.name)!!)
        }.getOrDefault(SearchEngine.DUCKDUCKGO)
        set(value) {
            prefs.edit().putString(KEY_SEARCH_ENGINE, value.name).apply()
        }

    var homeUrl: String
        get() = prefs.getString(KEY_HOME_URL, UrlResolver.DEFAULT_HOME_URL) ?: UrlResolver.DEFAULT_HOME_URL
        set(value) {
            prefs.edit().putString(KEY_HOME_URL, value.ifBlank { UrlResolver.DEFAULT_HOME_URL }).apply()
        }

    /** Max simultaneous downloads (queue cap); 0 = unlimited. Default 3. */
    var maxConcurrentDownloads: Int
        get() = prefs.getInt(KEY_DL_MAX_CONCURRENT, 3)
        set(value) {
            prefs.edit().putInt(KEY_DL_MAX_CONCURRENT, value).apply()
        }

    /** Global speed cap in bytes/sec; 0 = off. */
    var downloadSpeedLimitBps: Long
        get() = prefs.getLong(KEY_DL_SPEED_LIMIT_BPS, 0L)
        set(value) {
            prefs.edit().putLong(KEY_DL_SPEED_LIMIT_BPS, value).apply()
        }

    /** Per-download speed cap in bytes/sec; 0 = off. */
    var downloadPerDownloadLimitBps: Long
        get() = prefs.getLong(KEY_DL_PER_DOWNLOAD_BPS, 0L)
        set(value) {
            prefs.edit().putLong(KEY_DL_PER_DOWNLOAD_BPS, value).apply()
        }

    /** Parallel connections per Range download; clamped 1..=32. Default 8. */
    var downloadConnectionsPerDownload: Int
        get() = prefs.getInt(KEY_DL_CONNECTIONS, 8).coerceIn(1, 32)
        set(value) {
            prefs.edit().putInt(KEY_DL_CONNECTIONS, value.coerceIn(1, 32)).apply()
        }

    /** Scheduler window start, minutes since midnight; -1 = disabled. */
    var downloadScheduleStartMin: Int
        get() = prefs.getInt(KEY_DL_SCHED_START_MIN, -1)
        set(value) {
            prefs.edit().putInt(KEY_DL_SCHED_START_MIN, value).apply()
        }

    /** Scheduler window end (exclusive), minutes since midnight; -1 = disabled. */
    var downloadScheduleEndMin: Int
        get() = prefs.getInt(KEY_DL_SCHED_END_MIN, -1)
        set(value) {
            prefs.edit().putInt(KEY_DL_SCHED_END_MIN, value).apply()
        }

    /** File-type category subfolders for completed downloads. */
    var downloadCategoriesEnabled: Boolean
        get() = prefs.getBoolean(KEY_DL_CATEGORIES_ENABLED, true)
        set(value) {
            prefs.edit().putBoolean(KEY_DL_CATEGORIES_ENABLED, value).apply()
        }

    var desktopModePreference: DesktopModePreference
        get() = runCatching {
            DesktopModePreference.valueOf(
                prefs.getString(KEY_DESKTOP_MODE_PREF, DesktopModePreference.ALWAYS_DESKTOP.name)!!
            )
        }.getOrDefault(DesktopModePreference.ALWAYS_DESKTOP)
        set(value) {
            // Use commit() so desktop/mobile preference survives immediate profile relaunches or updates.
            prefs.edit()
                .putString(KEY_DESKTOP_MODE_PREF, value.name)
                .putBoolean(KEY_DESKTOP_DEFAULT_MIGRATED_V45, true)
                .commit()
        }

    var showBookmarksBar: Boolean
        get() = prefs.getBoolean(KEY_SHOW_BOOKMARKS_BAR, true)
        set(value) {
            prefs.edit().putBoolean(KEY_SHOW_BOOKMARKS_BAR, value).apply()
        }

    var themeStylePreset: ThemeStylePreset
        get() = ThemeStylePreset.fromStored(prefs.getString(KEY_THEME_STYLE_PRESET, ThemeStylePreset.CLASSIC.name))
        set(value) {
            prefs.edit().putString(KEY_THEME_STYLE_PRESET, value.name).apply()
        }

    var fireSkipConfirm: Boolean
        get() = prefs.getBoolean(KEY_FIRE_SKIP_CONFIRM, false)
        set(value) {
            prefs.edit().putBoolean(KEY_FIRE_SKIP_CONFIRM, value).apply()
        }

    var tabTrailsEnabled: Boolean
        get() = prefs.getBoolean(KEY_TAB_TRAILS_ENABLED, false)
        set(value) {
            prefs.edit().putBoolean(KEY_TAB_TRAILS_ENABLED, value).apply()
        }

    var dexUtilityDrawerEnabled: Boolean
        get() = prefs.getBoolean(KEY_DEX_UTILITY_DRAWER_ENABLED, false)
        set(value) {
            prefs.edit().putBoolean(KEY_DEX_UTILITY_DRAWER_ENABLED, value).apply()
        }

    var dexToolbarSlots: Set<String>
        get() = prefs.getStringSet(KEY_DEX_TOOLBAR_SLOTS, ToolbarSlots.DEFAULT_DEX_SLOTS)?.toSet()
            ?: ToolbarSlots.DEFAULT_DEX_SLOTS
        set(value) {
            prefs.edit().putStringSet(KEY_DEX_TOOLBAR_SLOTS, value.toSet()).apply()
        }

    var mobileToolbarSlots: Set<String>
        get() = prefs.getStringSet(KEY_MOBILE_TOOLBAR_SLOTS, ToolbarSlots.DEFAULT_MOBILE_SLOTS)?.toSet()
            ?: ToolbarSlots.DEFAULT_MOBILE_SLOTS
        set(value) {
            prefs.edit().putStringSet(KEY_MOBILE_TOOLBAR_SLOTS, value.toSet()).apply()
        }

    var mobileHorizontalTabSwipeEnabled: Boolean
        get() = prefs.getBoolean(KEY_MOBILE_HORIZ_TAB_SWIPE, true)
        set(value) {
            prefs.edit().putBoolean(KEY_MOBILE_HORIZ_TAB_SWIPE, value).apply()
        }

    var mobileSwipeUpAction: SwipeGestureAction
        get() = SwipeGestureAction.fromStored(
            prefs.getString(KEY_MOBILE_SWIPE_UP_ACTION, SwipeGestureAction.TAB_HUB.name),
            SwipeGestureAction.TAB_HUB
        )
        set(value) {
            prefs.edit().putString(KEY_MOBILE_SWIPE_UP_ACTION, value.name).apply()
        }

    var mobileSwipeDownAction: SwipeGestureAction
        get() = SwipeGestureAction.fromStored(
            prefs.getString(KEY_MOBILE_SWIPE_DOWN_ACTION, SwipeGestureAction.RELOAD.name),
            SwipeGestureAction.RELOAD
        )
        set(value) {
            prefs.edit().putString(KEY_MOBILE_SWIPE_DOWN_ACTION, value.name).apply()
        }

    var mobileEdgeSwipeBackEnabled: Boolean
        get() = prefs.getBoolean(KEY_MOBILE_EDGE_SWIPE_BACK, false)
        set(value) {
            prefs.edit().putBoolean(KEY_MOBILE_EDGE_SWIPE_BACK, value).apply()
        }

    fun getSiteBoost(hostRaw: String?, profileId: String = activeProfileId): SiteBoostConfig? {
        val host = com.dextop.rust.adblock.AdblockRuleMatcher.normalizeHost(hostRaw) ?: return null
        val doc = RustStore.readDoc(repoDocName("site_boosts", profileId)) ?: return null
        val boostsObj = doc.optJSONObject("boosts") ?: return null
        var candidate = host
        while (candidate.isNotEmpty()) {
            val item = boostsObj.optJSONObject(candidate)
            if (item != null) return SiteBoostConfig.fromJson(item)
            val dot = candidate.indexOf('.')
            if (dot < 0) break
            candidate = candidate.substring(dot + 1)
        }
        return null
    }

    fun setSiteBoost(hostRaw: String?, config: SiteBoostConfig, profileId: String = activeProfileId) {
        val host = com.dextop.rust.adblock.AdblockRuleMatcher.normalizeHost(hostRaw) ?: return
        val docName = repoDocName("site_boosts", profileId)
        val doc = RustStore.readDoc(docName) ?: JSONObject()
        val boostsObj = doc.optJSONObject("boosts") ?: JSONObject()
        val norm = config.normalized()
        if (norm.isDefault) {
            boostsObj.remove(host)
        } else {
            boostsObj.put(host, norm.toJson())
        }
        doc.put("boosts", boostsObj)
        RustStore.writeDoc(docName, doc, sync = false)
    }

    fun loadQuickNotes(profileId: String = activeProfileId): List<QuickNote> {
        val arr = RustStore.readDoc(repoDocName("notes", profileId))?.optJSONArray("items") ?: return emptyList()
        return buildList {
            for (i in 0 until arr.length()) {
                QuickNote.fromJson(arr.optJSONObject(i))?.let(::add)
            }
        }
    }

    fun saveQuickNotes(notes: List<QuickNote>, profileId: String = activeProfileId) {
        val arr = JSONArray().apply { notes.take(200).forEach { put(it.toJson()) } }
        RustStore.writeDoc(repoDocName("notes", profileId), JSONObject().put("items", arr), sync = false)
    }

    fun loadCollections(profileId: String = activeProfileId): List<ResearchCollection> {
        val arr = RustStore.readDoc(repoDocName("collections", profileId))?.optJSONArray("items") ?: return emptyList()
        return buildList {
            for (i in 0 until arr.length()) {
                ResearchCollection.fromJson(arr.optJSONObject(i))?.let(::add)
            }
        }
    }

    fun saveCollections(collections: List<ResearchCollection>, profileId: String = activeProfileId) {
        val arr = JSONArray().apply { collections.take(50).forEach { put(it.toJson()) } }
        RustStore.writeDoc(repoDocName("collections", profileId), JSONObject().put("items", arr), sync = false)
    }

    /**
     * Manual Bottom Navigation override (overflow menu toggle). When
     * true, chrome uses the bottom-anchored omnibox even if the
     * environment classifies the device as desktop layout (e.g. the
     * default ALWAYS_DESKTOP preference on a phone). Chrome placement
     * only; desktop/mobile page mode is unaffected.
     */
    var bottomNavigationForced: Boolean
        get() = prefs.getBoolean(KEY_BOTTOM_NAVIGATION_FORCED, false)
        set(value) {
            prefs.edit().putBoolean(KEY_BOTTOM_NAVIGATION_FORCED, value).apply()
        }

    var sidebarTabMode: SidebarTabMode
        get() = runCatching {
            SidebarTabMode.valueOf(
                prefs.getString(KEY_SIDEBAR_TAB_MODE, SidebarTabMode.TOP.name)!!
            )
        }.getOrDefault(SidebarTabMode.TOP)
        set(value) {
            prefs.edit().putString(KEY_SIDEBAR_TAB_MODE, value.name).apply()
        }

    var sidebarSide: SidebarSide
        get() = runCatching {
            SidebarSide.valueOf(
                prefs.getString(KEY_SIDEBAR_SIDE, SidebarSide.LEFT.name)!!
            )
        }.getOrDefault(SidebarSide.LEFT)
        set(value) {
            prefs.edit().putString(KEY_SIDEBAR_SIDE, value.name).apply()
        }

    var sidebarWidthDp: Int
        get() = DexEnvironment.clampSidebarWidthDp(
            prefs.getInt(KEY_SIDEBAR_WIDTH_DP, DexEnvironment.SIDEBAR_WIDTH_DEFAULT_DP)
        )
        set(value) {
            prefs.edit().putInt(KEY_SIDEBAR_WIDTH_DP, DexEnvironment.clampSidebarWidthDp(value)).apply()
        }

    var sidebarHoverExpand: Boolean
        get() = prefs.getBoolean(KEY_SIDEBAR_HOVER_EXPAND, true)
        set(value) {
            prefs.edit().putBoolean(KEY_SIDEBAR_HOVER_EXPAND, value).apply()
        }

    /**
     * Last manual Desktop Site choice, strictly scoped by environment so
     * unchecking Desktop on a portrait phone never forces a Samsung DeX
     * monitor into mobile view after a force-close or APK update.
     */
    var desktopSiteChoice: Boolean?
        get() = if (prefs.contains(KEY_DESKTOP_SITE_CHOICE)) {
            prefs.getBoolean(KEY_DESKTOP_SITE_CHOICE, false)
        } else {
            null
        }
        set(value) {
            val editor = prefs.edit()
            if (value == null) {
                editor.remove(KEY_DESKTOP_SITE_CHOICE)
            } else {
                editor.putBoolean(KEY_DESKTOP_SITE_CHOICE, value)
            }
            editor.apply()
        }

    fun desktopSiteChoiceFor(isDesktopEnv: Boolean): Boolean? {
        val key = if (isDesktopEnv) KEY_DESKTOP_SITE_CHOICE_DEX else KEY_DESKTOP_SITE_CHOICE_PHONE
        if (prefs.contains(key)) {
            return prefs.getBoolean(key, false)
        }
        // Only inherit legacy global desktop_site_choice on phone; never let an
        // old phone toggle poison Samsung DeX into mobile view on launch/update.
        return if (!isDesktopEnv && prefs.contains(KEY_DESKTOP_SITE_CHOICE)) {
            prefs.getBoolean(KEY_DESKTOP_SITE_CHOICE, false)
        } else {
            null
        }
    }

    fun setDesktopSiteChoiceFor(isDesktopEnv: Boolean, value: Boolean?) {
        val key = if (isDesktopEnv) KEY_DESKTOP_SITE_CHOICE_DEX else KEY_DESKTOP_SITE_CHOICE_PHONE
        val editor = prefs.edit()
        if (value == null) {
            editor.remove(key)
        } else {
            editor.putBoolean(key, value)
        }
        // Keep commit() here so toggling Desktop/Mobile survives immediate force-close.
        editor.commit()
    }

    /**
     * Records the running version code and reports whether it changed since the last start.
     * Used once per cold start to trigger the one-time desktop heal reload after APK updates.
     */
    fun consumeVersionChange(currentVersionCode: Int): Boolean {
        val lastSeen = if (prefs.contains(KEY_LAST_SEEN_VERSION_CODE)) {
            prefs.getInt(KEY_LAST_SEEN_VERSION_CODE, currentVersionCode)
        } else {
            null
        }
        if (lastSeen == null || lastSeen != currentVersionCode) {
            prefs.edit().putInt(KEY_LAST_SEEN_VERSION_CODE, currentVersionCode).apply()
        }
        return resolveUpdateHealNeeded(lastSeen, currentVersionCode)
    }

    init {
        if (!prefs.getBoolean(KEY_DESKTOP_DEFAULT_MIGRATED_V45, false)) {
            val resolved = resolveDesktopModeMigration(
                storedRaw = prefs.getString(KEY_DESKTOP_MODE_PREF, null),
                alreadyMigrated = false
            )
            prefs.edit()
                .putString(KEY_DESKTOP_MODE_PREF, resolved.name)
                .putBoolean(KEY_DESKTOP_DEFAULT_MIGRATED_V45, true)
                .commit()
        }
        if (initialBookmarksLoaded == null) {
            seedDefaultBookmarks()
        }
    }

    /**
     * Switches repository isolation namespace to [profileId] (bookmarks, history, saved tabs, site permissions).
     * Default profile preserves legacy SharedPreferences keys for zero-loss migration.
     */
    fun switchProfile(profileId: String) {
        val nextId = profileId.ifBlank { com.dextop.rust.profiles.BrowserProfile.DEFAULT_PROFILE_ID }
        if (nextId == activeProfileId) return
        // Load all target profile data before exposing the new activeProfileId so observers
        // never see half-switched state.
        val nextBookmarks = loadBookmarks(nextId)
        val nextHistory = loadHistory(nextId)
        val nextDownloads = loadDownloads(nextId)
        val nextReadingList = loadReadingList(nextId)
        val nextDarkOverrides = loadDarkModeOverrides(nextId)
        val nextSitePermissions = loadSitePermissions(nextId)

        lastSavedTabsPayload = null
        synchronized(bookmarksLock) {
            if (nextBookmarks == null) {
                val defaults = defaultBookmarks()
                saveBookmarks(defaults, nextId)
                _bookmarks.value = defaults
            } else {
                _bookmarks.value = nextBookmarks
            }
        }
        synchronized(historyLock) {
            _history.value = nextHistory
        }
        synchronized(downloadsLock) {
            _downloads.value = nextDownloads
        }
        synchronized(readingListLock) {
            _readingList.value = nextReadingList
        }
        synchronized(darkSitesLock) {
            _darkModeOverrides.value = nextDarkOverrides
        }
        synchronized(sitePermissionsLock) {
            sitePermissionsCache.clear()
            sitePermissionsCache.putAll(nextSitePermissions)
        }
        synchronized(siteDesktopOverridesLock) {
            siteDesktopOverridesCache.clear()
            siteDesktopOverridesCacheProfile = null
        }
        activeProfileId = nextId
    }

    fun clearProfileData(profileId: String) {
        if (profileId.isBlank() || profileId == com.dextop.rust.profiles.BrowserProfile.DEFAULT_PROFILE_ID) return
        val bmKey = bookmarksKey(profileId)
        val histKey = historyKey(profileId)
        val dlKey = downloadsKey(profileId)
        val tabsKey = savedTabsKey(profileId)
        val permKey = sitePermissionsKey(profileId)
        val desktopKey = siteDesktopOverridesKey(profileId)
        persistExecutor.execute {
            prefs.edit()
                .remove(bmKey)
                .remove(histKey)
                .remove(dlKey)
                .remove(tabsKey)
                .remove(permKey)
                .remove(desktopKey)
                .apply()
            RustStore.delete(repoDocName("bookmarks", profileId))
            RustStore.delete(repoDocName("history", profileId))
            RustStore.delete(repoDocName("downloads", profileId))
            RustStore.delete(repoDocName("tabs", profileId))
            RustStore.delete(repoDocName("reading_list", profileId))
            RustStore.delete(repoDocName("dark_sites", profileId))
        }
        if (profileId == activeProfileId) {
            synchronized(sitePermissionsLock) { sitePermissionsCache.clear() }
        }
        synchronized(siteDesktopOverridesLock) {
            if (siteDesktopOverridesCacheProfile == profileId) {
                siteDesktopOverridesCache.clear()
                siteDesktopOverridesCacheProfile = null
            }
        }
    }

    private fun defaultBookmarks(): List<BookmarkItem> = listOf(
        BookmarkItem(UUID.randomUUID().toString(), "DuckDuckGo", "https://duckduckgo.com/"),
        BookmarkItem(UUID.randomUUID().toString(), "Wikipedia", "https://en.wikipedia.org/"),
        BookmarkItem(UUID.randomUUID().toString(), "GitHub", "https://github.com/"),
        BookmarkItem(UUID.randomUUID().toString(), "YouTube", "https://www.youtube.com/")
    )

    private fun seedDefaultBookmarks(profileId: String = activeProfileId) {
        saveBookmarks(defaultBookmarks(), profileId)
    }

    @Volatile
    private var bookmarkUrlCache: Pair<List<BookmarkItem>, Set<String>>? = null

    fun isBookmarked(url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        val list = _bookmarks.value
        val cached = bookmarkUrlCache
        val urls = if (cached != null && cached.first === list) {
            cached.second
        } else {
            HashSet<String>(list.size * 2).apply {
                for (b in list) {
                    add(b.url.trim().trimEnd('/').lowercase())
                }
            }.also { built ->
                bookmarkUrlCache = list to built
            }
        }
        return urls.contains(url.trim().trimEnd('/').lowercase())
    }

    fun toggleBookmark(title: String, url: String): Boolean {
        val trimmed = url.trim()
        if (trimmed.isBlank() || trimmed.startsWith("about:", ignoreCase = true)) return false
        synchronized(bookmarksLock) {
            val current = _bookmarks.value.toMutableList()
            val normTarget = trimmed.trimEnd('/').lowercase()
            if (RustCore.available) {
                val args = JSONObject().apply {
                    put("urls", JSONArray().apply { current.forEach { put(it.url) } })
                    put("target", trimmed)
                }
                val result = RustCore.callOrNull("repo.bookmarkAction", args)
                if (result != null) {
                    return when (result.optString("action")) {
                        "ignore" -> false
                        "remove" -> {
                            val idx = result.optInt("index", -1)
                            if (idx in current.indices) current.removeAt(idx)
                            saveBookmarks(current)
                            false
                        }
                        else -> {
                            if (current.size >= MAX_TOTAL_BOOKMARKS) {
                                current.removeAt(current.lastIndex)
                            }
                            current.add(
                                0,
                                BookmarkItem(
                                    id = UUID.randomUUID().toString(),
                                    title = title.ifBlank { UrlResolver.displayHost(trimmed).ifBlank { trimmed } },
                                    url = trimmed
                                )
                            )
                            saveBookmarks(current)
                            true
                        }
                    }
                }
            }
            val existingIdx = current.indexOfFirst { it.url.trim().trimEnd('/').lowercase() == normTarget }
            return if (existingIdx >= 0) {
                current.removeAt(existingIdx)
                saveBookmarks(current)
                false
            } else {
                if (current.size >= MAX_TOTAL_BOOKMARKS) {
                    current.removeAt(current.lastIndex)
                }
                current.add(
                    0,
                    BookmarkItem(
                        id = UUID.randomUUID().toString(),
                        title = title.ifBlank { UrlResolver.displayHost(trimmed).ifBlank { trimmed } },
                        url = trimmed
                    )
                )
                saveBookmarks(current)
                true
            }
        }
    }

    fun removeBookmark(id: String) {
        synchronized(bookmarksLock) {
            val updated = _bookmarks.value.filterNot { it.id == id }
            saveBookmarks(updated)
        }
    }

    private fun saveBookmarks(items: List<BookmarkItem>, profileId: String = activeProfileId) {
        val docName = repoDocName("bookmarks", profileId)
        val fallbackKey = bookmarksKey(profileId)
        if (profileId == activeProfileId) {
            _bookmarks.value = items
        }
        persistExecutor.execute {
            val arr = JSONArray()
            items.forEach { item ->
                arr.put(JSONObject().apply {
                    put("id", item.id)
                    put("title", item.title)
                    put("url", item.url)
                    put("createdAt", item.createdAt)
                })
            }
            if (!RustStore.writeDoc(docName, JSONObject().put("items", arr))) {
                prefs.edit().putString(fallbackKey, arr.toString()).apply()
            }
        }
    }

    /** Returns null ONLY when neither RustStore nor legacy prefs has any saved bookmarks doc. */
    private fun loadBookmarks(profileId: String = activeProfileId): List<BookmarkItem>? {
        val docName = repoDocName("bookmarks", profileId)
        val legacyKey = bookmarksKey(profileId)
        val arr = RustStore.readDoc(docName)?.optJSONArray("items") ?: run {
            if (!prefs.contains(legacyKey)) return null
            val raw = prefs.getString(legacyKey, null) ?: return null
            val parsed = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
            if (RustStore.writeDoc(docName, JSONObject().put("items", parsed), sync = true)) {
                prefs.edit().remove(legacyKey).apply()
            }
            parsed
        }
        return buildList {
            for (i in 0 until arr.length().coerceAtMost(MAX_TOTAL_BOOKMARKS)) {
                val obj = arr.optJSONObject(i) ?: continue
                runCatching {
                    val url = obj.optString("url", "").trim()
                    if (url.isNotBlank()) {
                        add(
                            BookmarkItem(
                                id = obj.optString("id", UUID.randomUUID().toString()),
                                title = obj.optString("title"),
                                url = url,
                                createdAt = obj.optLong("createdAt", 0L)
                            )
                        )
                    }
                }
            }
        }
    }

    fun recordVisit(title: String, url: String) {
        if (url.isBlank() || url.startsWith("about:") || url.startsWith("data:")) return
        val cleanTitle = title.ifBlank { UrlResolver.displayHost(url).ifBlank { url } }
        synchronized(historyLock) {
            val head = _history.value.firstOrNull()
            if (head != null && head.url == url && head.title == cleanTitle) return
            val current = _history.value.toMutableList()
            current.removeAll { it.url == url }
            current.add(0, HistoryEntry(title = cleanTitle, url = url))
            saveHistory(current.take(MAX_HISTORY_ITEMS))
        }
    }

    fun clearHistory() {
        synchronized(historyLock) {
            saveHistory(emptyList())
        }
    }

    private fun saveHistory(items: List<HistoryEntry>, profileId: String = activeProfileId) {
        val docName = repoDocName("history", profileId)
        val fallbackKey = historyKey(profileId)
        if (profileId == activeProfileId) {
            _history.value = items
        }
        persistExecutor.execute {
            val arr = JSONArray()
            items.forEach { item ->
                arr.put(JSONObject().apply {
                    put("title", item.title)
                    put("url", item.url)
                    put("visitedAt", item.visitedAt)
                })
            }
            if (!RustStore.writeDoc(docName, JSONObject().put("items", arr))) {
                prefs.edit().putString(fallbackKey, arr.toString()).apply()
            }
        }
    }

    private fun loadHistory(profileId: String = activeProfileId): List<HistoryEntry> {
        val docName = repoDocName("history", profileId)
        val legacyKey = historyKey(profileId)
        val arr = RustStore.readDoc(docName)?.optJSONArray("items") ?: run {
            val raw = prefs.getString(legacyKey, null) ?: return emptyList()
            val parsed = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
            if (RustStore.writeDoc(docName, JSONObject().put("items", parsed), sync = true)) {
                prefs.edit().remove(legacyKey).apply()
            }
            parsed
        }
        return buildList {
            for (i in 0 until arr.length().coerceAtMost(MAX_HISTORY_ITEMS)) {
                val obj = arr.optJSONObject(i) ?: continue
                runCatching {
                    val url = obj.optString("url", "").trim()
                    if (url.isNotBlank()) {
                        add(
                            HistoryEntry(
                                title = obj.optString("title"),
                                url = url,
                                visitedAt = obj.optLong("visitedAt", 0L)
                            )
                        )
                    }
                }
            }
        }
    }

    fun recordDownload(record: DownloadRecord, profileId: String = activeProfileId) {
        if (record.isPrivate) return
        synchronized(downloadsLock) {
            val base = if (profileId == activeProfileId) _downloads.value else loadDownloads(profileId)
            val filtered = base.filterNot { it.id == record.id }
            val updated = (listOf(record) + filtered).take(MAX_DOWNLOAD_ITEMS)
            saveDownloadsLocked(updated, profileId)
        }
    }

    fun updateDownload(record: DownloadRecord, profileId: String = activeProfileId) {
        if (record.isPrivate) return
        synchronized(downloadsLock) {
            val base = if (profileId == activeProfileId) _downloads.value else loadDownloads(profileId)
            val current = base.toMutableList()
            val idx = current.indexOfFirst { it.id == record.id }
            if (idx >= 0) {
                current[idx] = record
            } else {
                current.add(0, record)
            }
            saveDownloadsLocked(current.take(MAX_DOWNLOAD_ITEMS), profileId)
        }
    }

    fun removeDownload(id: Long, profileId: String = activeProfileId) {
        synchronized(downloadsLock) {
            val base = if (profileId == activeProfileId) _downloads.value else loadDownloads(profileId)
            saveDownloadsLocked(base.filterNot { it.id == id }, profileId)
        }
    }

    @Volatile
    private var lastSavedTabsPayload: String? = null

    private fun serializeOpenTabsSnapshotObject(snapshot: SavedSessionSnapshot): JSONObject {
        val trimmed = snapshot.tabs.take(MAX_SAVED_TABS)
        val arr = JSONArray()
        trimmed.forEach { tab ->
            arr.put(JSONObject().apply {
                put("url", tab.url)
                put("title", tab.title)
                put("isDesktopMode", tab.isDesktopMode)
                put("isPinned", tab.isPinned)
                if (!tab.groupId.isNullOrBlank()) {
                    put("groupId", tab.groupId)
                }
                val safeState = tab.sessionStateJson?.takeIf { it.length <= MAX_SESSION_STATE_CHARS }
                if (!safeState.isNullOrBlank()) {
                    put("sessionStateJson", safeState)
                }
            })
        }
        val groupsArr = JSONArray()
        snapshot.groups.forEach { g ->
            groupsArr.put(JSONObject().apply {
                put("id", g.id)
                put("name", g.name)
                put("colorHex", g.colorHex)
                put("collapsed", g.collapsed)
            })
        }
        return JSONObject().apply {
            put("activeIndex", snapshot.activeIndex.coerceIn(0, (trimmed.size - 1).coerceAtLeast(0)))
            put("tabs", arr)
            if (groupsArr.length() > 0) {
                put("groups", groupsArr)
            }
        }
    }

    fun saveOpenTabsSession(snapshot: SavedSessionSnapshot, profileId: String = activeProfileId) {
        val docName = repoDocName("tabs", profileId)
        val fallbackKey = savedTabsKey(profileId)
        persistExecutor.execute {
            val root = serializeOpenTabsSnapshotObject(snapshot)
            val json = root.toString()
            val cacheKey = "$docName|$json"
            if (cacheKey != lastSavedTabsPayload) {
                lastSavedTabsPayload = cacheKey
                if (!RustStore.writeDocJsonString(docName, json, root)) {
                    prefs.edit().putString(fallbackKey, json).apply()
                }
            }
        }
    }

    fun saveOpenTabsSessionSync(snapshot: SavedSessionSnapshot, profileId: String = activeProfileId) {
        val docName = repoDocName("tabs", profileId)
        val fallbackKey = savedTabsKey(profileId)
        val future = persistExecutor.submit {
            val root = serializeOpenTabsSnapshotObject(snapshot)
            val json = root.toString()
            lastSavedTabsPayload = "$docName|$json"
            if (!RustStore.writeDocJsonString(docName, json, root, sync = true)) {
                prefs.edit().putString(fallbackKey, json).commit()
            }
        }
        runCatching { future.get() }
    }

    fun loadOpenTabsSession(profileId: String = activeProfileId): SavedSessionSnapshot? {
        val docName = repoDocName("tabs", profileId)
        val legacyKey = savedTabsKey(profileId)
        val root = RustStore.readDoc(docName) ?: run {
            val raw = prefs.getString(legacyKey, null) ?: return null
            val parsed = runCatching { JSONObject(raw) }.getOrNull() ?: return null
            if (RustStore.writeDoc(docName, parsed, sync = true)) {
                prefs.edit().remove(legacyKey).apply()
            }
            parsed
        }
        return runCatching {
            val arr = root.optJSONArray("tabs") ?: return null
            val tabs = buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val url = obj.optString("url", "").trim()
                    val stateJson = obj.optString("sessionStateJson", "").takeIf { it.isNotBlank() }
                    if (url.isBlank() && stateJson == null) continue
                    add(
                        SavedTabRecord(
                            url = url,
                            title = obj.optString("title", ""),
                            isDesktopMode = obj.optBoolean("isDesktopMode", true),
                            isPinned = obj.optBoolean("isPinned", false),
                            groupId = obj.optString("groupId", "").takeIf { it.isNotBlank() },
                            sessionStateJson = stateJson
                        )
                    )
                }
            }
            if (tabs.isEmpty()) return null
            val groupsArr = root.optJSONArray("groups")
            val groups = if (groupsArr == null) emptyList() else buildList {
                for (i in 0 until groupsArr.length()) {
                    val g = groupsArr.optJSONObject(i) ?: continue
                    val id = g.optString("id", "").trim()
                    val name = g.optString("name", "").trim()
                    if (id.isBlank() || name.isBlank()) continue
                    add(
                        TabGroup(
                            id = id,
                            name = name,
                            colorHex = g.optString("colorHex", "#2563EB").ifBlank { "#2563EB" },
                            collapsed = g.optBoolean("collapsed", false)
                        )
                    )
                }
            }
            SavedSessionSnapshot(
                tabs = tabs,
                activeIndex = root.optInt("activeIndex", 0).coerceIn(0, tabs.lastIndex),
                groups = groups
            )
        }.getOrNull()
    }

    private fun saveDownloadsLocked(items: List<DownloadRecord>, profileId: String = activeProfileId) {
        val docName = repoDocName("downloads", profileId)
        val fallbackKey = downloadsKey(profileId)
        if (profileId == activeProfileId) {
            _downloads.value = items
        }
        val publicOnly = items.filterNot { it.isPrivate }
        val arr = JSONArray()
        publicOnly.forEach { item ->
            arr.put(JSONObject().apply {
                put("id", item.id)
                put("filename", item.filename)
                put("url", item.url)
                put("mimeType", item.mimeType)
                put("timestamp", item.timestamp)
                put("totalBytes", item.totalBytes)
                put("downloadedBytes", item.downloadedBytes)
                put("status", item.status.name)
                put("connections", item.connections)
                put("supportsRange", item.supportsRange)
                put("localPartPath", item.localPartPath)
                put("savedPathOrUri", item.savedPathOrUri)
                put("errorMessage", item.errorMessage)
                put("isPrivate", false)
                if (item.requestHeaders.isNotEmpty()) {
                    put("requestHeaders", JSONObject(item.requestHeaders))
                }
                if (item.mirrorUrls.isNotEmpty()) {
                    put("mirrorUrls", JSONArray(item.mirrorUrls))
                }
                put("waitingForSchedule", item.waitingForSchedule)
                if (item.expectedHash.isNotEmpty()) put("expectedHash", item.expectedHash)
                if (item.verifyStatus.isNotEmpty()) put("verifyStatus", item.verifyStatus)
                if (item.verifyWarning.isNotEmpty()) put("verifyWarning", item.verifyWarning)
                if (item.contentEncoding.isNotEmpty()) put("contentEncoding", item.contentEncoding)
                if (item.sequentialMode) put("sequentialMode", true)
                if (item.validatorEtag.isNotEmpty()) put("validatorEtag", item.validatorEtag)
                if (item.validatorLastModified.isNotEmpty()) put("validatorLastModified", item.validatorLastModified)
                if (item.perDownloadLimitBps > 0L) put("perDownloadLimitBps", item.perDownloadLimitBps)
            })
        }
        if (!RustStore.writeDoc(docName, JSONObject().put("items", arr))) {
            prefs.edit().putString(fallbackKey, arr.toString()).apply()
        }
    }

    data class SitePermissionRule(
        val origin: String,
        val permissionKey: String,
        val allow: Boolean
    )

    private val sitePermissionsLock = Any()
    private val sitePermissionsCache: MutableMap<String, Boolean> by lazy { loadSitePermissions() }

    fun getSitePermissionDecision(rawUrl: String?, permissionKey: String): Boolean? {
        val origin = normalizeOrigin(rawUrl) ?: return null
        val composite = "$origin|$permissionKey"
        synchronized(sitePermissionsLock) {
            return sitePermissionsCache[composite]
        }
    }

    fun setSitePermissionDecision(rawUrl: String?, permissionKey: String, allow: Boolean) {
        val origin = normalizeOrigin(rawUrl) ?: return
        val composite = "$origin|$permissionKey"
        synchronized(sitePermissionsLock) {
            sitePermissionsCache[composite] = allow
            persistSitePermissionsLocked()
        }
    }

    fun listSitePermissionsForUrl(rawUrl: String?): List<SitePermissionRule> {
        val origin = normalizeOrigin(rawUrl) ?: return emptyList()
        synchronized(sitePermissionsLock) {
            return sitePermissionsCache.entries.mapNotNull { (k, allow) ->
                val sep = k.indexOf('|')
                if (sep <= 0) return@mapNotNull null
                val itemOrigin = k.substring(0, sep)
                val permKey = k.substring(sep + 1)
                if (itemOrigin == origin) SitePermissionRule(itemOrigin, permKey, allow) else null
            }.sortedBy { it.permissionKey }
        }
    }

    fun clearSitePermissionsForHost(rawHostOrUrl: String?) {
        val targetHost = normalizeHost(rawHostOrUrl) ?: return
        synchronized(sitePermissionsLock) {
            val iter = sitePermissionsCache.keys.iterator()
            var changed = false
            while (iter.hasNext()) {
                val origin = iter.next().substringBefore('|')
                val originHost = normalizeHost(origin)
                if (originHost == targetHost) {
                    iter.remove()
                    changed = true
                }
            }
            if (changed) persistSitePermissionsLocked()
        }
    }

    fun clearAllSitePermissions() {
        val targetKey = sitePermissionsKey()
        synchronized(sitePermissionsLock) {
            sitePermissionsCache.clear()
        }
        persistExecutor.execute {
            prefs.edit().remove(targetKey).apply()
        }
    }

    // --- Per-site Desktop / Mobile overrides (scoped per profile) ---

    private val siteDesktopOverridesLock = Any()
    private val siteDesktopOverridesCache = LinkedHashMap<String, Boolean>()
    private var siteDesktopOverridesCacheProfile: String? = null

    fun listSiteDesktopOverrides(profileId: String = activeProfileId): Map<String, Boolean> {
        synchronized(siteDesktopOverridesLock) {
            if (siteDesktopOverridesCacheProfile == profileId) {
                return LinkedHashMap(siteDesktopOverridesCache)
            }
            siteDesktopOverridesCache.clear()
            siteDesktopOverridesCacheProfile = profileId
            val raw = prefs.getString(siteDesktopOverridesKey(profileId), null) ?: return emptyMap()
            runCatching {
                val obj = JSONObject(raw)
                val keys = obj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    if (k.isNotBlank()) siteDesktopOverridesCache[k] = obj.optBoolean(k, true)
                }
            }
            return LinkedHashMap(siteDesktopOverridesCache)
        }
    }

    fun siteDesktopMobileHosts(profileId: String = activeProfileId): Set<String> =
        listSiteDesktopOverrides(profileId)
            .filterValues { desktop -> !desktop }
            .keys

    fun getSiteDesktopOverride(rawHostOrUrl: String?, profileId: String = activeProfileId): Boolean? {
        val host = normalizeHost(rawHostOrUrl) ?: return null
        val overrides = listSiteDesktopOverrides(profileId)
        if (overrides.isEmpty()) return null
        var candidate = host
        while (candidate.isNotEmpty()) {
            overrides[candidate]?.let { return it }
            val dot = candidate.indexOf('.')
            if (dot < 0) break
            candidate = candidate.substring(dot + 1)
        }
        return null
    }

    fun setSiteDesktopOverride(
        rawHostOrUrl: String?,
        desktopMode: Boolean?,
        profileId: String = activeProfileId
    ) {
        val host = normalizeHost(rawHostOrUrl) ?: return
        synchronized(siteDesktopOverridesLock) {
            val next = LinkedHashMap(listSiteDesktopOverrides(profileId))
            if (desktopMode == null) {
                next.remove(host)
            } else {
                next[host] = desktopMode
            }
            val key = siteDesktopOverridesKey(profileId)
            if (next.isEmpty()) {
                prefs.edit().remove(key).commit()
            } else {
                val obj = JSONObject()
                next.forEach { (k, v) -> obj.put(k, v) }
                prefs.edit().putString(key, obj.toString()).commit()
            }
            if (siteDesktopOverridesCacheProfile == profileId) {
                siteDesktopOverridesCache.clear()
                siteDesktopOverridesCache.putAll(next)
            }
        }
    }

    fun exportBookmarksAsNetscapeHtml(): String {
        if (RustCore.available) {
            val items = JSONArray().apply {
                _bookmarks.value.forEach { bm ->
                    put(
                        JSONObject().apply {
                            put("url", bm.url)
                            put("title", bm.title)
                            put("createdAt", bm.createdAt)
                        }
                    )
                }
            }
            val args = JSONObject().put("items", items)
            val result = RustCore.callOrNull("repo.exportBookmarks", args)
            if (result != null) return result.optString("result")
        }
        return ""
    }

    /**
     * Parses a Chrome/Firefox/Brave/Edge Netscape bookmarks HTML file in Rust and merges
     * non-duplicate entries into the active profile. Returns the number of newly added items.
     */
    fun importBookmarksFromNetscapeHtml(html: String): Int {
        if (html.isBlank() || !RustCore.available) return 0
        if (utf8ByteCountExceeds(html, MAX_BOOKMARK_IMPORT_BYTES)) return 0
        val targetProfile = activeProfileId
        synchronized(bookmarksLock) {
            if (targetProfile != activeProfileId) return 0
            val current = _bookmarks.value.toMutableList()
            if (current.size >= MAX_TOTAL_BOOKMARKS) return 0
            val now = System.currentTimeMillis()
            val args = JSONObject()
                .put("html", html)
                .put("existingUrls", JSONArray(current.map { it.url }))
                .put("maxItems", 2000)
                .put("maxTotal", MAX_TOTAL_BOOKMARKS)
                .put("nowMs", now)
            val result = RustCore.callOrNull("repo.importBookmarksMerge", args) ?: return 0
            val arr = result.optJSONArray("items") ?: return 0
            if (arr.length() == 0) return 0
            var added = 0
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val url = obj.optString("url", "").trim()
                if (url.isBlank()) continue
                val title = obj.optString("title", "").ifBlank { url }
                val createdAt = obj.optLong("createdAt", now).let { if (it > 0L) it else now }
                current.add(
                    BookmarkItem(
                        id = UUID.randomUUID().toString(),
                        title = title,
                        url = url,
                        createdAt = createdAt
                    )
                )
                added++
            }
            if (added > 0) saveBookmarks(current, targetProfile)
            return added
        }
    }

    // --- Reading List (coalesced RustStore doc per profile) ---

    fun isInReadingList(url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        val norm = url.trim().trimEnd('/').lowercase()
        return _readingList.value.any { it.url.trim().trimEnd('/').lowercase() == norm }
    }

    fun addToReadingList(title: String, url: String, estMinutes: Int = 1): Boolean {
        val cleanUrl = url.trim()
        if (cleanUrl.isBlank() || cleanUrl.startsWith("about:") || cleanUrl.startsWith("data:")) return false
        val norm = cleanUrl.trimEnd('/').lowercase()
        synchronized(readingListLock) {
            val current = _readingList.value.toMutableList()
            if (current.any { it.url.trim().trimEnd('/').lowercase() == norm }) return false
            val host = UrlResolver.displayHost(cleanUrl).ifBlank { cleanUrl }
            current.add(
                0,
                ReadingListItem(
                    id = UUID.randomUUID().toString(),
                    url = cleanUrl,
                    title = title.ifBlank { host },
                    host = host,
                    addedAtMs = System.currentTimeMillis(),
                    isRead = false,
                    estMinutes = estMinutes.coerceAtLeast(1)
                )
            )
            saveReadingList(current.take(500))
            return true
        }
    }

    fun toggleReadingListRead(id: String): Boolean? {
        synchronized(readingListLock) {
            val current = _readingList.value.toMutableList()
            val idx = current.indexOfFirst { it.id == id }
            if (idx < 0) return null
            val updated = current[idx].copy(isRead = !current[idx].isRead)
            current[idx] = updated
            saveReadingList(current)
            return updated.isRead
        }
    }

    fun removeFromReadingList(id: String): ReadingListItem? {
        synchronized(readingListLock) {
            val current = _readingList.value.toMutableList()
            val idx = current.indexOfFirst { it.id == id }
            if (idx < 0) return null
            val removed = current.removeAt(idx)
            saveReadingList(current)
            return removed
        }
    }

    fun restoreReadingListItem(item: ReadingListItem) {
        synchronized(readingListLock) {
            val current = _readingList.value.toMutableList()
            if (current.none { it.id == item.id }) {
                current.add(0, item)
                current.sortByDescending { it.addedAtMs }
                saveReadingList(current.take(500))
            }
        }
    }

    private fun saveReadingList(items: List<ReadingListItem>) {
        val docName = repoDocName("reading_list")
        _readingList.value = items
        persistExecutor.execute {
            val arr = JSONArray()
            items.forEach { item ->
                arr.put(JSONObject().apply {
                    put("id", item.id)
                    put("url", item.url)
                    put("title", item.title)
                    put("host", item.host)
                    put("addedAtMs", item.addedAtMs)
                    put("isRead", item.isRead)
                    put("estMinutes", item.estMinutes)
                })
            }
            RustStore.writeDoc(docName, JSONObject().put("items", arr))
        }
    }

    private fun loadReadingList(profileId: String = activeProfileId): List<ReadingListItem> {
        val docName = repoDocName("reading_list", profileId)
        val arr = RustStore.readDoc(docName)?.optJSONArray("items") ?: return emptyList()
        return runCatching {
            buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val url = obj.optString("url", "").trim()
                    if (url.isBlank()) continue
                    add(
                        ReadingListItem(
                            id = obj.optString("id", UUID.randomUUID().toString()),
                            url = url,
                            title = obj.optString("title", url),
                            host = obj.optString("host", ""),
                            addedAtMs = obj.optLong("addedAtMs", 0L),
                            isRead = obj.optBoolean("isRead", false),
                            estMinutes = obj.optInt("estMinutes", 1).coerceAtLeast(1)
                        )
                    )
                }
            }
        }.getOrDefault(emptyList())
    }

    // --- Per-Site Smart Dark Mode Overrides (tri-state, coalesced RustStore doc per profile) ---

    fun getSiteDarkOverride(rawHostOrUrl: String?): SiteDarkOverride =
        resolveSiteDarkOverride(_darkModeOverrides.value, rawHostOrUrl, ::normalizeHost)

    fun setSiteDarkOverride(rawHostOrUrl: String?, override: SiteDarkOverride): SiteDarkOverride {
        val host = normalizeHost(rawHostOrUrl) ?: return SiteDarkOverride.AUTO
        synchronized(darkSitesLock) {
            val next = _darkModeOverrides.value.toMutableMap()
            if (override == SiteDarkOverride.AUTO) {
                next.remove(host)
            } else {
                next[host] = override
            }
            saveDarkModeOverrides(next)
            return override
        }
    }

    private fun saveDarkModeOverrides(overrides: Map<String, SiteDarkOverride>) {
        val docName = repoDocName("dark_sites")
        val immutable = overrides.toMap()
        _darkModeOverrides.value = immutable
        persistExecutor.execute {
            val obj = JSONObject()
            immutable.toSortedMap().forEach { (host, mode) ->
                if (mode != SiteDarkOverride.AUTO) {
                    obj.put(host, mode.name)
                }
            }
            RustStore.writeDoc(docName, JSONObject().put("overrides", obj))
        }
    }

    private fun loadDarkModeOverrides(profileId: String = activeProfileId): Map<String, SiteDarkOverride> {
        val docName = repoDocName("dark_sites", profileId)
        return parseDarkModeOverridesDoc(RustStore.readDoc(docName), ::normalizeHost)
    }

    private fun normalizeOrigin(rawUrl: String?): String? {
        if (rawUrl.isNullOrBlank()) return null
        return runCatching {
            val uri = java.net.URI(rawUrl.trim())
            val scheme = uri.scheme?.lowercase() ?: return null
            if (scheme != "http" && scheme != "https") return null
            val host = uri.host?.lowercase() ?: return null
            val port = if (uri.port > 0) ":${uri.port}" else ""
            "$scheme://$host$port"
        }.getOrNull()
    }

    private fun utf8ByteCountExceeds(text: String, maxBytes: Int): Boolean {
        if (text.length > maxBytes) return true
        var bytes = 0
        var i = 0
        while (i < text.length) {
            val ch = text[i]
            when {
                ch.code <= 0x7F -> bytes += 1
                ch.code <= 0x7FF -> bytes += 2
                Character.isHighSurrogate(ch) && i + 1 < text.length && Character.isLowSurrogate(text[i + 1]) -> {
                    bytes += 4
                    i++
                }
                else -> bytes += 3
            }
            if (bytes > maxBytes) return true
            i++
        }
        return false
    }

    private fun normalizeHost(rawHostOrUrl: String?): String? {
        if (rawHostOrUrl.isNullOrBlank()) return null
        val trimmed = rawHostOrUrl.trim().lowercase()
        return runCatching {
            if (trimmed.contains("://")) {
                java.net.URI(trimmed).host?.lowercase()
            } else {
                val authority = trimmed.substringBefore('/').substringBefore('?').substringBefore('#')
                val hostPart = authority.substringAfterLast('@')
                if (hostPart.startsWith("[")) {
                    val close = hostPart.indexOf(']')
                    if (close > 1) hostPart.substring(0, close + 1) else null
                } else {
                    hostPart.substringBefore(':')
                }
            }
        }.getOrNull()?.trimEnd('.')?.takeIf { it.isNotBlank() }
    }

    private fun loadSitePermissions(profileId: String = activeProfileId): MutableMap<String, Boolean> {
        val raw = prefs.getString(sitePermissionsKey(profileId), null) ?: return mutableMapOf()
        return runCatching {
            val obj = JSONObject(raw)
            mutableMapOf<String, Boolean>().apply {
                obj.keys().forEach { k -> put(k, obj.optBoolean(k)) }
            }
        }.getOrDefault(mutableMapOf())
    }

    private fun persistSitePermissionsLocked() {
        val targetKey = sitePermissionsKey()
        val snapshot = JSONObject()
        sitePermissionsCache.forEach { (k, v) -> snapshot.put(k, v) }
        persistExecutor.execute {
            prefs.edit().putString(targetKey, snapshot.toString()).apply()
        }
    }

    private fun loadDownloads(profileId: String = activeProfileId): List<DownloadRecord> {
        val docName = repoDocName("downloads", profileId)
        val legacyKey = downloadsKey(profileId)
        val arr = RustStore.readDoc(docName)?.optJSONArray("items") ?: run {
            val raw = prefs.getString(legacyKey, null) ?: return emptyList()
            val parsed = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
            if (RustStore.writeDoc(docName, JSONObject().put("items", parsed), sync = true)) {
                prefs.edit().remove(legacyKey).apply()
            }
            parsed
        }
        return buildList {
            for (i in 0 until arr.length().coerceAtMost(MAX_DOWNLOAD_ITEMS)) {
                val obj = arr.optJSONObject(i) ?: continue
                runCatching {
                    val rawStatus = obj.optString("status", DownloadStatus.COMPLETED.name)
                    val parsedStatus = runCatching { DownloadStatus.valueOf(rawStatus) }
                        .getOrDefault(DownloadStatus.PAUSED)
                    val normalizedStatus = if (
                        parsedStatus == DownloadStatus.RUNNING || parsedStatus == DownloadStatus.QUEUED
                    ) {
                        DownloadStatus.PAUSED
                    } else {
                        parsedStatus
                    }
                    val headerMap = mutableMapOf<String, String>()
                    obj.optJSONObject("requestHeaders")?.let { hObj ->
                        hObj.keys().forEach { k -> headerMap[k] = hObj.optString(k) }
                    }
                    add(
                        DownloadRecord(
                            id = obj.optLong("id", 0L),
                            filename = obj.optString("filename"),
                            url = obj.optString("url"),
                            mimeType = obj.optString("mimeType"),
                            timestamp = obj.optLong("timestamp", 0L),
                            totalBytes = obj.optLong("totalBytes", -1L),
                            downloadedBytes = obj.optLong("downloadedBytes", 0L),
                            status = normalizedStatus,
                            connections = obj.optInt("connections", 1),
                            supportsRange = obj.optBoolean("supportsRange", false),
                            localPartPath = obj.optString("localPartPath", ""),
                            savedPathOrUri = obj.optString("savedPathOrUri", ""),
                            errorMessage = obj.optString("errorMessage", ""),
                            requestHeaders = headerMap,
                            isPrivate = obj.optBoolean("isPrivate", false),
                            mirrorUrls = obj.optJSONArray("mirrorUrls")?.let { arr ->
                                List(arr.length()) { arr.optString(it) }.filter { it.isNotBlank() }
                            } ?: emptyList(),
                            waitingForSchedule = obj.optBoolean("waitingForSchedule", false),
                            expectedHash = obj.optString("expectedHash", ""),
                            verifyStatus = obj.optString("verifyStatus", ""),
                            verifyWarning = obj.optString("verifyWarning", ""),
                            contentEncoding = obj.optString("contentEncoding", ""),
                            sequentialMode = obj.optBoolean("sequentialMode", false),
                            validatorEtag = obj.optString("validatorEtag", ""),
                            validatorLastModified = obj.optString("validatorLastModified", ""),
                            perDownloadLimitBps = obj.optLong("perDownloadLimitBps", 0L)
                        )
                    )
                }
            }
        }
    }
}
