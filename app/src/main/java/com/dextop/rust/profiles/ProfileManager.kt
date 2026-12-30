package com.dextop.rust.profiles

import android.content.Context
import android.content.SharedPreferences
import com.dextop.rust.RustCore
import com.dextop.rust.adblock.AdblockStatus
import com.dextop.rust.adblock.FingerprintProfileEngine
import com.dextop.rust.adblock.ScreenProfilePreset
import com.dextop.rust.data.RustStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import org.mozilla.geckoview.GeckoRuntime
import java.util.Properties
import java.util.UUID

/**
 * Manages GoLogin-style isolated browser profiles:
 * - Persists profile catalog and active profile selection
 * - Migrates existing v1.0.43 AdblockStatus fingerprint config into the Default profile seamlessly
 * - Tracks process-boot TZ and Screen preset to know when a clean relaunch is needed for 100% Native C++ 0-lies stealth
 * - Wipes isolated GeckoView session context storage on profile reset or deletion
 */
class ProfileManager(
    context: Context,
    initialLegacyStatus: AdblockStatus? = null
) {
    companion object {
        private const val PREFS_NAME = "dextop_profiles_prefs"
        private const val KEY_PROFILES_JSON = "profiles_json"
        private const val KEY_SAVED_PROXIES_JSON = "saved_proxies_json"
        private const val KEY_ACTIVE_PROFILE_ID = "active_profile_id"

        fun filterProfiles(profiles: List<BrowserProfile>, rawQuery: String): List<BrowserProfile> {
            if (RustCore.available) {
                val items = JSONArray().apply {
                    profiles.forEach { p ->
                        put(
                            JSONObject().apply {
                                put("name", p.name)
                                put("notes", p.notes)
                                put("label", p.identityPreset.label)
                                put("gpu", p.effectiveGpuLabel)
                                put("host", p.proxy.host)
                                put("ip", p.proxy.lastCheckedIp)
                                put("cc", p.proxy.lastCheckedCountryCode)
                                put("tz", p.timezoneOverride)
                            }
                        )
                    }
                }
                val args = JSONObject().apply {
                    put("items", items)
                    put("query", rawQuery)
                }
                val result = RustCore.callOrNull("repo.filterProfiles", args)
                if (result != null) {
                    val arr = result.optJSONArray("indices") ?: JSONArray()
                    return (0 until arr.length()).mapNotNull { profiles.getOrNull(arr.optInt(it, -1)) }
                }
            }
            return profiles
        }

        fun readStartupScreenPreset(context: Context): ScreenProfilePreset {
            val text = RustStore.readStartupPropsText(context)
                ?: return ScreenProfilePreset.DEVICE_DEX
            return runCatching {
                val props = Properties()
                props.load(java.io.StringReader(text))
                ScreenProfilePreset.fromStored(props.getProperty("screenPreset"))
            }.getOrDefault(ScreenProfilePreset.DEVICE_DEX)
        }
    }

    private val appContext = context.applicationContext
    private val prefs: SharedPreferences =
        RustStore.sharedPrefs(appContext, PREFS_NAME)
    private val lock = Any()

    private val _profiles = MutableStateFlow<List<BrowserProfile>>(emptyList())
    val profiles: StateFlow<List<BrowserProfile>> = _profiles.asStateFlow()

    private val _savedProxies = MutableStateFlow<List<SavedProxyItem>>(emptyList())
    val savedProxies: StateFlow<List<SavedProxyItem>> = _savedProxies.asStateFlow()

    private val _activeProfile = MutableStateFlow(createDefaultProfile(initialLegacyStatus))
    val activeProfile: StateFlow<BrowserProfile> = _activeProfile.asStateFlow()

    @Volatile
    var bootTimezone: String = ""
        private set

    @Volatile
    var bootScreenPreset: ScreenProfilePreset = ScreenProfilePreset.DEVICE_DEX
        private set

    init {
        val loaded = loadProfilesFromDisk(initialLegacyStatus)
        val storedActiveId = prefs.getString(KEY_ACTIVE_PROFILE_ID, BrowserProfile.DEFAULT_PROFILE_ID)
            ?: BrowserProfile.DEFAULT_PROFILE_ID
        val resolvedActive = loaded.firstOrNull { it.id == storedActiveId }
            ?: loaded.first()
        _profiles.value = loaded
        _savedProxies.value = loadSavedProxiesFromDisk()
        _activeProfile.value = resolvedActive
        persistStartupEnvForProfile(resolvedActive)
    }

    fun saveProxyToPool(proxy: ProxyConfig, label: String = ""): SavedProxyItem? {
        if (!proxy.isEnabled) return null
        synchronized(lock) {
            val current = _savedProxies.value.toMutableList()
            val item = upsertSavedProxyLocked(current, proxy, label)
            _savedProxies.value = current
            persistSavedProxiesLocked(current)
            return item
        }
    }

    private fun upsertSavedProxyLocked(
        current: MutableList<SavedProxyItem>,
        proxy: ProxyConfig,
        label: String
    ): SavedProxyItem {
        if (RustCore.available) {
            val existing = JSONArray().apply {
                current.forEach { item ->
                    put(
                        JSONObject().apply {
                            put("type", item.proxy.type.name)
                            put("host", item.proxy.host)
                            put("port", item.proxy.port)
                            put("username", item.proxy.username)
                        }
                    )
                }
            }
            val labels = JSONArray().apply { current.forEach { put(it.label) } }
            val args = JSONObject().apply {
                put("existing", existing)
                put("existingLabels", labels)
                put("type", proxy.type.name)
                put("host", proxy.host)
                put("port", proxy.port)
                put("username", proxy.username)
                put("label", label)
            }
            val result = RustCore.callOrNull("repo.savedProxyUpsert", args)
            if (result != null) {
                val index = result.optInt("index", -1)
                val resolvedLabel = result.optString("label")
                return if (index >= 0) {
                    current[index].copy(label = resolvedLabel, proxy = proxy).also { current[index] = it }
                } else {
                    SavedProxyItem(label = resolvedLabel, proxy = proxy).also { current.add(0, it) }
                }
            }
        }
        val item = SavedProxyItem(label = label.trim(), proxy = proxy)
        current.add(0, item)
        return item
    }

    fun bulkImportProxies(
        rawLines: String,
        defaultType: ProxyType = ProxyType.SOCKS5,
        createProfiles: Boolean = false
    ): Pair<Int, Int> {
        val parsed = ProxyParser.parseBulk(rawLines, defaultType)
        if (parsed.isEmpty()) return 0 to 0
        var savedCount = 0
        var createdCount = 0
        // Batched under one lock with one persist per collection at the end; the previous
        // per-item path rewrote both JSON stores (and commit()ed profiles) N times.
        synchronized(lock) {
            val workingProxies = _savedProxies.value.toMutableList()
            val workingProfiles = _profiles.value.toMutableList()
            val enabledProxies = parsed.filter { it.isEnabled }
            if (enabledProxies.isNotEmpty() && RustCore.available) {
                val existingArr = JSONArray().apply {
                    workingProxies.forEach { item ->
                        put(
                            JSONObject()
                                .put("type", item.proxy.type.name)
                                .put("host", item.proxy.host)
                                .put("port", item.proxy.port)
                                .put("username", item.proxy.username)
                                .put("label", item.label)
                        )
                    }
                }
                val incomingArr = JSONArray().apply {
                    enabledProxies.forEach { p ->
                        put(
                            JSONObject()
                                .put("type", p.type.name)
                                .put("host", p.host)
                                .put("port", p.port)
                                .put("username", p.username)
                                .put("label", "")
                        )
                    }
                }
                val decisions = RustCore.callOrNull(
                    "repo.savedProxyUpsertBatch",
                    JSONObject().put("existing", existingArr).put("incoming", incomingArr)
                )?.optJSONArray("decisions")
                if (decisions != null && decisions.length() == enabledProxies.size) {
                    for (i in enabledProxies.indices) {
                        val proxy = enabledProxies[i]
                        val d = decisions.optJSONObject(i) ?: continue
                        val idx = d.optInt("index", -1)
                        val resolvedLabel = d.optString("label")
                        if (idx in workingProxies.indices) {
                            workingProxies[idx] = workingProxies[idx].copy(label = resolvedLabel, proxy = proxy)
                        } else {
                            workingProxies.add(0, SavedProxyItem(label = resolvedLabel, proxy = proxy))
                        }
                        savedCount++
                    }
                } else {
                    for (proxy in enabledProxies) {
                        upsertSavedProxyLocked(workingProxies, proxy, "")
                        savedCount++
                    }
                }
            } else {
                for (proxy in enabledProxies) {
                    upsertSavedProxyLocked(workingProxies, proxy, "")
                    savedCount++
                }
            }
            if (createProfiles) {
                for (proxy in enabledProxies) {
                    val idx = workingProfiles.size + 1
                    val prof = BrowserProfileGenerator.generateStealthProfile(
                        name = "Proxy #$idx (${proxy.host})",
                        proxy = proxy
                    )
                    workingProfiles.add(normalizeNewProfile(prof, workingProfiles.size))
                    createdCount++
                }
            }
            _savedProxies.value = workingProxies
            persistSavedProxiesLocked(workingProxies)
            if (createProfiles && createdCount > 0) {
                _profiles.value = workingProfiles
                persistProfilesLocked(workingProfiles, _activeProfile.value.id)
            }
        }
        return savedCount to createdCount
    }

    fun removeSavedProxy(proxyId: String): Boolean {
        synchronized(lock) {
            val updated = _savedProxies.value.filterNot { it.id == proxyId }
            if (updated.size == _savedProxies.value.size) return false
            _savedProxies.value = updated
            persistSavedProxiesLocked(updated)
            return true
        }
    }

    private fun loadSavedProxiesFromDisk(): List<SavedProxyItem> {
        val raw = prefs.getString(KEY_SAVED_PROXIES_JSON, null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    arr.optJSONObject(i)?.let { obj ->
                        SavedProxyItem.fromJson(obj)?.let { add(it) }
                    }
                }
            }
        }.getOrDefault(emptyList())
    }

    private fun persistSavedProxiesLocked(items: List<SavedProxyItem>) {
        val arr = JSONArray()
        items.forEach { arr.put(it.toJson()) }
        prefs.edit().putString(KEY_SAVED_PROXIES_JSON, arr.toString()).apply()
    }

    fun recordRuntimeBootFingerprint(timezone: String, screenPreset: ScreenProfilePreset) {
        bootTimezone = FingerprintProfileEngine.normalizeTimezoneId(timezone)
        bootScreenPreset = screenPreset
    }

    /**
     * Returns true when switching to [target] requires a clean process relaunch so Gecko ICU
     * (`TZ` env var) and native `screenSizeOverride` remain 100% C++ consistent with zero JS hooks.
     */
    fun requiresRestartForNativeCoherence(target: BrowserProfile): Boolean {
        if (RustCore.available) {
            val args = JSONObject().apply {
                put("targetTz", target.timezoneOverride)
                put("bootTz", bootTimezone)
                put("targetScreen", target.screenPreset.name)
                put("bootScreen", bootScreenPreset.name)
            }
            val result = RustCore.callOrNull("repo.requiresRestart", args)
            if (result != null) return result.optBoolean("result")
        }
        return true
    }

    fun getProfileById(profileId: String): BrowserProfile? =
        _profiles.value.firstOrNull { it.id == profileId }

    private fun normalizeNewProfile(profile: BrowserProfile, currentProfileCount: Int): BrowserProfile {
        if (RustCore.available) {
            val args = JSONObject().apply {
                put("id", profile.id)
                put("name", profile.name)
                put("count", currentProfileCount)
                if (!profile.geckoContextId.isNullOrBlank()) put("contextId", profile.geckoContextId)
                put("timezone", profile.timezoneOverride)
                put("locale", profile.localeOverride)
                put("seed", profile.profileSeed)
            }
            val result = RustCore.callOrNull("repo.normalizeProfile", args)
            if (result != null) {
                val safeId = result.optString("safeId").ifBlank { UUID.randomUUID().toString() }
                val seed = if (result.optBoolean("seedValid")) profile.profileSeed else FingerprintProfileEngine.generateProfileSeed()
                return profile.copy(
                    id = safeId,
                    name = result.optString("name").ifBlank { profile.name },
                    geckoContextId = if (safeId == BrowserProfile.DEFAULT_PROFILE_ID) {
                        null
                    } else {
                        result.optString("contextId").takeIf { it.isNotBlank() }
                            ?: BrowserProfile.newContextId(safeId)
                    },
                    timezoneOverride = result.optString("timezone"),
                    localeOverride = result.optString("locale"),
                    profileSeed = seed
                )
            }
        }
        val safeId = profile.id.ifBlank { UUID.randomUUID().toString() }
        return profile.copy(
            id = safeId,
            name = profile.name.trim().ifBlank { "Profile ${currentProfileCount + 1}" },
            geckoContextId = if (safeId == BrowserProfile.DEFAULT_PROFILE_ID) {
                null
            } else {
                profile.geckoContextId?.takeIf { it.isNotBlank() } ?: BrowserProfile.newContextId(safeId)
            }
        )
    }

    fun createProfile(profile: BrowserProfile): BrowserProfile {
        synchronized(lock) {
            val normalized = normalizeNewProfile(profile, _profiles.value.size)
            val updated = _profiles.value + normalized
            _profiles.value = updated
            persistProfilesLocked(updated, _activeProfile.value.id)
            return normalized
        }
    }

    fun updateProfile(profile: BrowserProfile): BrowserProfile {
        synchronized(lock) {
            val existing = _profiles.value.firstOrNull { it.id == profile.id }
                ?: return createProfile(profile)
            val normalized = profile.copy(
                id = existing.id,
                name = profile.name.trim().ifBlank { existing.name },
                geckoContextId = existing.geckoContextId,
                createdAt = existing.createdAt,
                timezoneOverride = FingerprintProfileEngine.normalizeTimezoneId(profile.timezoneOverride),
                localeOverride = FingerprintProfileEngine.normalizeLocaleTag(profile.localeOverride),
                profileSeed = if (FingerprintProfileEngine.isValidSeed(profile.profileSeed)) {
                    profile.profileSeed
                } else {
                    existing.profileSeed
                }
            )
            val updated = _profiles.value.map { if (it.id == normalized.id) normalized else it }
            _profiles.value = updated
            if (_activeProfile.value.id == normalized.id) {
                _activeProfile.value = normalized
                persistStartupEnvForProfile(normalized)
            }
            persistProfilesLocked(updated, _activeProfile.value.id)
            return normalized
        }
    }

    fun duplicateProfile(sourceId: String): BrowserProfile? {
        val source = getProfileById(sourceId) ?: return null
        val newId = UUID.randomUUID().toString()
        val now = System.currentTimeMillis()
        val clone = source.copy(
            id = newId,
            name = "${source.name} (Copy)",
            geckoContextId = BrowserProfile.newContextId(newId),
            createdAt = now,
            lastUsedAt = now,
            profileSeed = FingerprintProfileEngine.generateProfileSeed()
        )
        return createProfile(clone)
    }

    fun setActiveProfile(profileId: String): BrowserProfile? {
        synchronized(lock) {
            val target = _profiles.value.firstOrNull { it.id == profileId } ?: return null
            val stamped = target.copy(lastUsedAt = System.currentTimeMillis())
            val updated = _profiles.value.map { if (it.id == stamped.id) stamped else it }
            _profiles.value = updated
            _activeProfile.value = stamped
            persistProfilesLocked(updated, stamped.id)
            persistStartupEnvForProfile(stamped)
            return stamped
        }
    }

    /**
     * Syncs edits made via the legacy 13-Vector Fingerprint Suite dialog back into the active profile
     * so both UIs stay 100% in sync.
     */
    fun syncFromAdblockStatus(status: AdblockStatus) {
        synchronized(lock) {
            val cur = _activeProfile.value
            val updatedProfile = cur.copy(
                identityPreset = status.identityPreset,
                fingerprintingMode = status.fingerprintingMode,
                stealthModeEnabled = status.stealthModeEnabled,
                deterministicNoiseEnabled = status.deterministicNoiseEnabled,
                profileSeed = status.profileSeed,
                screenPreset = status.screenPreset,
                colorSchemeOverride = status.colorSchemeOverride,
                webRtcPolicy = status.webRtcPolicy,
                timezoneOverride = status.timezoneOverride,
                localeOverride = status.localeOverride,
                preventLanguageFingerprinting = status.preventLanguageFingerprinting,
                spoofWebGlEnabled = status.spoofWebGlEnabled,
                webglRendererOverride = status.webglRendererOverride,
                spoofDeviceSpecsEnabled = status.spoofDeviceSpecsEnabled,
                hardwareConcurrencyOverride = status.hardwareConcurrencyOverride,
                blockSensorsAndBattery = status.blockSensorsAndBattery,
                customUserAgent = status.customUserAgent
            )
            if (updatedProfile == cur) return
            val updatedList = _profiles.value.map { if (it.id == updatedProfile.id) updatedProfile else it }
            _profiles.value = updatedList
            _activeProfile.value = updatedProfile
            persistProfilesLocked(updatedList, updatedProfile.id)
            persistStartupEnvForProfile(updatedProfile)
        }
    }

    fun deleteProfile(profileId: String, runtime: GeckoRuntime?): Boolean {
        if (profileId == BrowserProfile.DEFAULT_PROFILE_ID) return false
        val removedProfile: BrowserProfile
        synchronized(lock) {
            removedProfile = _profiles.value.firstOrNull { it.id == profileId } ?: return false
            val remaining = _profiles.value.filterNot { it.id == profileId }
            val nextActive = if (_activeProfile.value.id == profileId) {
                remaining.firstOrNull { it.isDefault } ?: remaining.first()
            } else {
                _activeProfile.value
            }
            _profiles.value = remaining
            _activeProfile.value = nextActive
            persistProfilesLocked(remaining, nextActive.id)
            persistStartupEnvForProfile(nextActive)
        }
        val ctxId = removedProfile.geckoContextId
        if (!ctxId.isNullOrBlank() && runtime != null) {
            runCatching { runtime.storageController.clearDataForSessionContext(ctxId) }
        }
        return true
    }

    fun wipeProfileStorage(profileId: String, runtime: GeckoRuntime): Boolean {
        val target = getProfileById(profileId) ?: return false
        val ctxId = target.geckoContextId
        return if (!ctxId.isNullOrBlank()) {
            runCatching { runtime.storageController.clearDataForSessionContext(ctxId) }.isSuccess
        } else {
            runCatching {
                runtime.storageController.clearData(org.mozilla.geckoview.StorageController.ClearFlags.SITE_DATA)
            }.isSuccess
        }
    }

    private fun persistStartupEnvForProfile(profile: BrowserProfile) {
        synchronized(RustStore.startupPropsLock) {
            runCatching {
                val props = Properties()
                RustStore.readStartupPropsText(appContext)?.let { text ->
                    runCatching { props.load(java.io.StringReader(text)) }
                }
                props.setProperty("timezoneOverride", profile.timezoneOverride)
                props.setProperty("localeOverride", profile.localeOverride)
                props.setProperty("screenPreset", profile.screenPreset.name)
                props.setProperty("activeProfileId", profile.id)
                val sw = java.io.StringWriter()
                props.store(sw, "Dextop active profile startup env")
                RustStore.writeText(RustStore.STARTUP_PROPS_NAME, sw.toString())
            }
        }
    }

    private fun loadProfilesFromDisk(initialLegacyStatus: AdblockStatus?): List<BrowserProfile> {
        val raw = prefs.getString(KEY_PROFILES_JSON, null)
        if (!raw.isNullOrBlank()) {
            val parsed = runCatching {
                val arr = JSONArray(raw)
                buildList {
                    for (i in 0 until arr.length()) {
                        arr.optJSONObject(i)?.let { add(BrowserProfile.fromJson(it)) }
                    }
                }
            }.getOrDefault(emptyList())
            if (parsed.isNotEmpty()) {
                val hasDefault = parsed.any { it.isDefault }
                return if (hasDefault) parsed else listOf(createDefaultProfile(initialLegacyStatus)) + parsed
            }
            // Back up corrupt profiles JSON instead of silently wiping user profiles/proxies.
            val backedUp = RustStore.writeText("profiles_corrupt_${System.currentTimeMillis()}.bak", raw)
            if (!backedUp) {
                prefs.edit().putString("${KEY_PROFILES_JSON}_corrupt_backup", raw).commit()
            }
        }
        val defaultProfile = createDefaultProfile(initialLegacyStatus)
        val initialList = listOf(defaultProfile)
        persistProfilesLocked(initialList, defaultProfile.id)
        return initialList
    }

    private fun persistProfilesLocked(list: List<BrowserProfile>, activeId: String) {
        val arr = JSONArray()
        list.forEach { arr.put(it.toJson()) }
        // Use commit() on active profile switch so an immediate process relaunch never loses state.
        prefs.edit()
            .putString(KEY_PROFILES_JSON, arr.toString())
            .putString(KEY_ACTIVE_PROFILE_ID, activeId)
            .commit()
    }

    private fun createDefaultProfile(legacy: AdblockStatus?): BrowserProfile {
        val now = System.currentTimeMillis()
        if (legacy == null) {
            return BrowserProfile(
                id = BrowserProfile.DEFAULT_PROFILE_ID,
                name = "Default",
                notes = "Primary Dextop stealth profile",
                colorTag = ProfileColorTag.BLUE,
                geckoContextId = null,
                createdAt = now,
                lastUsedAt = now
            )
        }
        return BrowserProfile(
            id = BrowserProfile.DEFAULT_PROFILE_ID,
            name = "Default",
            notes = "Primary Dextop stealth profile",
            colorTag = ProfileColorTag.BLUE,
            geckoContextId = null,
            createdAt = now,
            lastUsedAt = now,
            identityPreset = legacy.identityPreset,
            fingerprintingMode = legacy.fingerprintingMode,
            stealthModeEnabled = legacy.stealthModeEnabled,
            deterministicNoiseEnabled = legacy.deterministicNoiseEnabled,
            profileSeed = legacy.profileSeed,
            screenPreset = legacy.screenPreset,
            colorSchemeOverride = legacy.colorSchemeOverride,
            webRtcPolicy = legacy.webRtcPolicy,
            timezoneOverride = legacy.timezoneOverride,
            localeOverride = legacy.localeOverride,
            preventLanguageFingerprinting = legacy.preventLanguageFingerprinting,
            spoofWebGlEnabled = legacy.spoofWebGlEnabled,
            webglRendererOverride = legacy.webglRendererOverride,
            spoofDeviceSpecsEnabled = legacy.spoofDeviceSpecsEnabled,
            hardwareConcurrencyOverride = legacy.hardwareConcurrencyOverride,
            blockSensorsAndBattery = legacy.blockSensorsAndBattery
        )
    }
}
