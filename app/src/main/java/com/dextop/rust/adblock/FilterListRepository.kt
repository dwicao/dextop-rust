package com.dextop.rust.adblock

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.Locale
import java.util.zip.GZIPInputStream
import com.dextop.rust.RustCore
import com.dextop.rust.crash.CrashLogger
import com.dextop.rust.data.RustStore
import com.dextop.rust.profiles.ProxyConfig

/**
 * How often enabled filter lists are auto-checked for updates at startup.
 * Checks are conditional (ETag) when a list is already downloaded, so EVERY_STARTUP
 * costs a lightweight 304 round-trip per list rather than a full re-download.
 */
enum class FilterUpdateInterval(val label: String, val intervalMs: Long) {
    EVERY_STARTUP("Every startup", 0L),
    DAILY("Daily", 24L * 60L * 60L * 1000L),
    EVERY_3_DAYS("Every 3 days", 3L * 24L * 60L * 60L * 1000L),
    WEEKLY("Weekly (7 days)", 7L * 24L * 60L * 60L * 1000L),
    MONTHLY("Monthly (30 days)", 30L * 24L * 60L * 60L * 1000L),
    MANUAL_ONLY("Manual only", Long.MAX_VALUE);

    companion object {
        fun fromStored(raw: String?): FilterUpdateInterval =
            entries.firstOrNull { it.name == raw } ?: DAILY
    }
}

data class FilterListItemStatus(
    val id: String,
    val label: String,
    val description: String,
    val url: String,
    val isBuiltin: Boolean,
    val enabled: Boolean,
    val downloaded: Boolean,
    val lastUpdatedMs: Long,
    val byteSize: Long,
    val lastError: String? = null
)

data class FilterListSummaryState(
    val items: List<FilterListItemStatus> = emptyList(),
    val isUpdating: Boolean = false,
    val compiledRevision: String = "empty",
    val networkRuleCount: Int = 0,
    val cosmeticRuleCount: Int = 0,
    val lastSyncError: String? = null,
    val autoUpdateInterval: FilterUpdateInterval = FilterUpdateInterval.DAILY
) {
    val enabledCount: Int get() = items.count { it.enabled }
    val totalRuleCount: Int get() = networkRuleCount + cosmeticRuleCount
}

/**
 * Manages built-in (EasyList, EasyPrivacy, ABPindo, Peter Lowe) and custom user ABP filter lists:
 * downloads, ETag caching, disk persistence, and background compilation into [AbpFilterEngine].
 */
class FilterListRepository(
    context: Context,
    private val prefs: SharedPreferences,
    private val onSnapshotCompiled: (AbpFilterEngine.CompiledFilterSnapshot) -> Unit
) {
    private val appContext = context.applicationContext
    private val exceptionHandler = CoroutineExceptionHandler { _, throwable ->
        CrashLogger.logNonFatal(appContext, "FilterListRepository", throwable)
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + exceptionHandler)
    private val compileMutex = Mutex()
    private val refreshMutex = Mutex()
    private val metaLock = Any()

    @Volatile
    var currentSnapshot: AbpFilterEngine.CompiledFilterSnapshot = AbpFilterEngine.CompiledFilterSnapshot.empty()
        private set

    /** True when the compiled ABP snapshot lives solely in Rust native memory (zero JVM copy). */
    @Volatile
    var rustHeldActive: Boolean = false
        private set

    @Volatile
    var heldRevision: String = "empty"
        private set

    @Volatile
    var heldNetworkRuleCount: Int = 0
        private set

    @Volatile
    var heldCosmeticRuleCount: Int = 0
        private set

    @Volatile
    var heldCssValidated: Boolean = false
        private set

    fun markHeldCssValidated() {
        heldCssValidated = true
    }

    @Volatile
    var localProxyProvider: (() -> Pair<ProxyConfig, Int>)? = null

    private val _state = MutableStateFlow(
        FilterListSummaryState(autoUpdateInterval = currentInterval())
    )
    val state: StateFlow<FilterListSummaryState> = _state.asStateFlow()

    companion object {
        private const val KEY_BUILTIN_PREFIX = "fl_builtin_enabled_"
        private const val KEY_CUSTOM_URLS = "fl_custom_urls"
        private const val KEY_CUSTOM_DISABLED = "fl_custom_disabled"
        private const val KEY_LIST_META_JSON = "fl_list_meta_json"
        private const val KEY_AUTO_UPDATE_INTERVAL = "fl_auto_update_interval"
        private val SAFE_LIST_ID_REGEX = Regex("[a-z0-9_]+")
        private const val MAX_FILTER_BYTES = 12 * 1024 * 1024
        private const val CONNECT_TIMEOUT_MS = 12_000
        private const val READ_TIMEOUT_MS = 25_000
        private const val MAX_REDIRECTS = 4

        internal fun looksLikeHtmlErrorPage(text: String): Boolean {
            if (com.dextop.rust.RustCore.available) {
                return com.dextop.rust.RustCore.callBool(
                    "filterrepo.looksLikeHtmlErrorPage",
                    JSONObject().put("text", text)
                )
            }
            val head = text.trimStart().take(256).lowercase(Locale.ROOT)
            return head.startsWith("<!doctype html") || head.startsWith("<html")
        }

        internal fun deriveCustomLabel(rawUrl: String): String {
            if (com.dextop.rust.RustCore.available) {
                return com.dextop.rust.RustCore.callString(
                    "filterrepo.deriveCustomLabel",
                    JSONObject().put("rawUrl", rawUrl),
                    "result"
                )
            }
            return runCatching {
                val u = URL(rawUrl)
                val file = u.path.substringAfterLast('/').ifBlank { u.host }
                "${u.host} / $file"
            }.getOrDefault(rawUrl)
        }
    }

    private data class ListCacheMeta(
        val lastUpdatedMs: Long = 0L,
        val etag: String = "",
        val lastError: String? = null
    )

    private fun readAllMeta(): MutableMap<String, ListCacheMeta> {
        val out = HashMap<String, ListCacheMeta>()
        val raw = prefs.getString(KEY_LIST_META_JSON, null) ?: return out
        runCatching {
            val obj = JSONObject(raw)
            obj.keys().forEach { id ->
                val item = obj.optJSONObject(id) ?: return@forEach
                out[id] = ListCacheMeta(
                    lastUpdatedMs = item.optLong("lastUpdatedMs", 0L),
                    etag = item.optString("etag", ""),
                    lastError = item.optString("lastError", "").takeIf { it.isNotEmpty() }
                )
            }
        }
        return out
    }

    private fun saveAllMeta(meta: Map<String, ListCacheMeta>) {
        val obj = JSONObject()
        for ((id, m) in meta) {
            obj.put(
                id,
                JSONObject()
                    .put("lastUpdatedMs", m.lastUpdatedMs)
                    .put("etag", m.etag)
                    .put("lastError", m.lastError.orEmpty())
            )
        }
        prefs.edit().putString(KEY_LIST_META_JSON, obj.toString()).apply()
    }

    private fun safeListFileName(id: String): String =
        if (id.matches(SAFE_LIST_ID_REGEX)) {
            "$id.txt"
        } else {
            val digest = MessageDigest.getInstance("SHA-256").digest(id.toByteArray(Charsets.UTF_8))
            "custom_" + digest.take(12).joinToString("") { "%02x".format(it) } + ".txt"
        }

    // Filter-list bodies live in the Rust store (Tier 2); the legacy
    // filesDir/adblock_lists files are imported once on first stat.
    private fun cacheStoreName(id: String): String =
        "filtercache_" + safeListFileName(id).removeSuffix(".txt")

    private fun legacyCacheFile(id: String): File =
        File(File(appContext.filesDir, "adblock_lists"), safeListFileName(id))

    /** (sizeBytes, mtimeMs) of the cached body, importing legacy file once. */
    private fun cacheStat(id: String): Pair<Long, Long>? {
        val name = cacheStoreName(id)
        RustStore.stat(name)?.let { return it }
        val legacy = legacyCacheFile(id)
        if (legacy.exists()) {
            RustStore.importFileOnce(name, legacy.absolutePath)
            return RustStore.stat(name)
        }
        return null
    }

    private fun cacheReadText(id: String): String? {
        cacheStat(id) ?: return null
        return RustStore.readText(cacheStoreName(id))
    }

    // Bundled assets are immutable for the lifetime of an install; probe once per id.
    private val bundledAssetExists = ConcurrentHashMap<String, Boolean>()

    // Metadata-only fingerprint of the inputs used for the last compile (compileMutex-guarded).
    // Lets unchanged toggles skip the full read + re-parse of every enabled list.
    private var lastCompiledMetaRev: String? = null

    // AGP decompresses *.txt.gz assets and strips the suffix when packaging, so the
    // APK (and AssetManager) only ever serve the plain "$id.txt" entry. Probe that
    // first and fall back to the gzipped source name for unpackaged/dev assets.
    private fun probeBundledAsset(id: String): Boolean =
        runCatching {
            appContext.assets.open("adblock_lists/$id.txt").use { true }
        }.getOrDefault(false) ||
            runCatching {
                appContext.assets.open("adblock_lists/$id.txt.gz").use { true }
            }.getOrDefault(false)

    private fun hasBundledAsset(id: String): Boolean {
        if (!id.matches(SAFE_LIST_ID_REGEX)) return false
        return bundledAssetExists.computeIfAbsent(id) { probeBundledAsset(it) }
    }

    private fun readBundledAssetBytes(id: String): ByteArray? {
        if (!id.matches(SAFE_LIST_ID_REGEX)) return null
        runCatching {
            appContext.assets.open("adblock_lists/$id.txt").use { it.readBytes() }
        }.getOrNull()?.let { return it }
        return runCatching {
            appContext.assets.open("adblock_lists/$id.txt.gz").use { it.readBytes() }
        }.getOrNull()
    }

    private fun readBundledAssetText(id: String): String? {
        if (!id.matches(SAFE_LIST_ID_REGEX)) return null
        runCatching {
            appContext.assets.open("adblock_lists/$id.txt").use { raw ->
                raw.bufferedReader(Charsets.UTF_8).readText()
            }
        }.getOrNull()?.let { return it }
        return runCatching {
            appContext.assets.open("adblock_lists/$id.txt.gz").use { raw ->
                GZIPInputStream(raw).bufferedReader(Charsets.UTF_8).readText()
            }
        }.getOrNull()
    }

    private fun bundledAssetByteHint(id: String): Long = when (id) {
        BuiltinFilterList.EASYLIST.id -> 2_100_000L
        BuiltinFilterList.EASYPRIVACY.id -> 1_520_000L
        BuiltinFilterList.ABPINDO.id -> 320_000L
        BuiltinFilterList.YOUTUBE_SHORTS.id -> 1_100L
        else -> 0L
    }

    private fun isBuiltinEnabled(list: BuiltinFilterList): Boolean {
        val key = KEY_BUILTIN_PREFIX + list.id
        if (!prefs.contains(key)) {
            if (list == BuiltinFilterList.ABPINDO) {
                return prefs.getBoolean("adblock_indonesian", list.defaultEnabled)
            }
            if (list == BuiltinFilterList.YOUTUBE_SHORTS) {
                return prefs.getBoolean("adblock_block_yt_shorts", list.defaultEnabled)
            }
        }
        return prefs.getBoolean(key, list.defaultEnabled)
    }

    private fun getCustomUrls(): List<String> =
        (prefs.getStringSet(KEY_CUSTOM_URLS, emptySet()) ?: emptySet())
            .filter { AdblockManager.isValidHttpsEndpoint(it) }
            .sorted()

    private fun getDisabledCustomUrls(): Set<String> =
        prefs.getStringSet(KEY_CUSTOM_DISABLED, emptySet()) ?: emptySet()

    private fun buildItemsSnapshot(meta: Map<String, ListCacheMeta> = readAllMeta()): List<FilterListItemStatus> {
        val items = ArrayList<FilterListItemStatus>()
        for (builtin in BuiltinFilterList.entries) {
            val stat = cacheStat(builtin.id)
            val m = meta[builtin.id]
            val cachedOnDisk = stat != null && stat.first > 0L
            val bundled = !cachedOnDisk && hasBundledAsset(builtin.id)
            items.add(
                FilterListItemStatus(
                    id = builtin.id,
                    label = builtin.label,
                    description = builtin.description,
                    url = builtin.url,
                    isBuiltin = true,
                    enabled = isBuiltinEnabled(builtin),
                    downloaded = cachedOnDisk || bundled,
                    lastUpdatedMs = m?.lastUpdatedMs ?: 0L,
                    byteSize = if (cachedOnDisk) stat!!.first else if (bundled) bundledAssetByteHint(builtin.id) else 0L,
                    lastError = m?.lastError
                )
            )
        }
        val disabledCustom = getDisabledCustomUrls()
        for (customUrl in getCustomUrls()) {
            val id = customUrl
            val stat = cacheStat(id)
            val m = meta[id]
            items.add(
                FilterListItemStatus(
                    id = id,
                    label = deriveCustomLabel(customUrl),
                    description = customUrl,
                    url = customUrl,
                    isBuiltin = false,
                    enabled = !disabledCustom.contains(customUrl),
                    downloaded = stat != null && stat.first > 0L,
                    lastUpdatedMs = m?.lastUpdatedMs ?: 0L,
                    byteSize = stat?.first ?: 0L,
                    lastError = m?.lastError
                )
            )
        }
        return items
    }

    fun initializeAsync() {
        scope.launch {
            _state.value = _state.value.copy(items = buildItemsSnapshot())
            recompileFromDiskCache()
            refreshStaleOrMissing(force = false)
        }
    }

    fun setBuiltinEnabled(list: BuiltinFilterList, enabled: Boolean) {
        prefs.edit().putBoolean(KEY_BUILTIN_PREFIX + list.id, enabled).apply()
        scope.launch {
            recompileFromDiskCache()
            if (enabled) {
                refreshStaleOrMissing(force = false)
            }
        }
    }

    fun addCustomFilterList(rawUrl: String): Boolean {
        val clean = rawUrl.trim()
        if (!AdblockManager.isValidHttpsEndpoint(clean)) return false
        val existing = getCustomUrls().toMutableSet()
        val added = existing.add(clean)
        val disabled = getDisabledCustomUrls().toMutableSet()
        disabled.remove(clean)
        prefs.edit()
            .putStringSet(KEY_CUSTOM_URLS, existing)
            .putStringSet(KEY_CUSTOM_DISABLED, disabled)
            .apply()
        scope.launch {
            _state.value = _state.value.copy(items = buildItemsSnapshot())
            refreshStaleOrMissing(force = false)
        }
        return added
    }

    fun setCustomFilterListEnabled(url: String, enabled: Boolean) {
        val disabled = getDisabledCustomUrls().toMutableSet()
        if (enabled) disabled.remove(url) else disabled.add(url)
        prefs.edit().putStringSet(KEY_CUSTOM_DISABLED, disabled).apply()
        scope.launch {
            recompileFromDiskCache()
            if (enabled) refreshStaleOrMissing(force = false)
        }
    }

    fun removeCustomFilterList(url: String): Boolean {
        val existing = getCustomUrls().toMutableSet()
        if (!existing.remove(url)) return false
        val disabled = getDisabledCustomUrls().toMutableSet()
        disabled.remove(url)
        prefs.edit()
            .putStringSet(KEY_CUSTOM_URLS, existing)
            .putStringSet(KEY_CUSTOM_DISABLED, disabled)
            .apply()
        scope.launch {
            refreshMutex.withLock {
                runCatching {
                    RustStore.delete(cacheStoreName(url))
                    legacyCacheFile(url).delete()
                }
                synchronized(metaLock) {
                    val meta = readAllMeta()
                    meta.remove(url)
                    saveAllMeta(meta)
                }
                recompileFromDiskCache()
            }
        }
        return true
    }

    fun currentInterval(): FilterUpdateInterval =
        FilterUpdateInterval.fromStored(prefs.getString(KEY_AUTO_UPDATE_INTERVAL, null))

    fun setAutoUpdateInterval(interval: FilterUpdateInterval) {
        prefs.edit().putString(KEY_AUTO_UPDATE_INTERVAL, interval.name).apply()
        _state.value = _state.value.copy(autoUpdateInterval = interval)
        if (interval != FilterUpdateInterval.MANUAL_ONLY) {
            // Switching to an active cadence checks immediately against the new interval.
            scope.launch { refreshStaleOrMissing(force = false) }
        }
    }

    fun refreshListsNow(force: Boolean = true) {
        scope.launch {
            refreshStaleOrMissing(force = force)
        }
    }

    private fun buildMetaRev(items: List<FilterListItemStatus>): String {
        if (com.dextop.rust.RustCore.available) {
            val parts = org.json.JSONArray()
            var abpindoEnabled = false
            for (item in items) {
                if (item.enabled && item.id == BuiltinFilterList.ABPINDO.id) abpindoEnabled = true
                val stat = cacheStat(item.id)
                val part = JSONObject()
                    .put("id", item.id)
                    .put("enabled", item.enabled)
                if (stat != null && stat.first > 0L) {
                    part.put("cachedLen", stat.first).put("cachedMtime", stat.second)
                } else {
                    part.put("hint", bundledAssetByteHint(item.id))
                }
                parts.put(part)
            }
            return com.dextop.rust.RustCore.callString(
                "filterrepo.metaRev",
                JSONObject().put("parts", parts).put("abpindoEnabled", abpindoEnabled),
                "result"
            )
        }
        val sb = StringBuilder()
        var anyEnabled = false
        var abpindoEnabled = false
        for (item in items) {
            if (!item.enabled) continue
            anyEnabled = true
            if (item.id == BuiltinFilterList.ABPINDO.id) abpindoEnabled = true
            val stat = cacheStat(item.id)
            if (stat != null && stat.first > 0L) {
                sb.append(item.id).append(':').append(stat.first).append(':').append(stat.second).append(';')
            } else {
                sb.append(item.id).append(":bundled:").append(bundledAssetByteHint(item.id)).append(';')
            }
        }
        if (anyEnabled) sb.append("extra_global:v1;")
        if (abpindoEnabled) sb.append("extra_abpindo:v1;")
        return sb.toString()
    }

    private suspend fun recompileFromDiskCache() {
        compileMutex.withLock {
            val items = buildItemsSnapshot()
            // Metadata pre-check: if no enabled list's file (len+mtime) or bundled
            // identity changed since the last compile, the snapshot is still valid.
            val metaRev = buildMetaRev(items)
            if (metaRev == lastCompiledMetaRev && lastCompiledMetaRev != null) {
                _state.value = _state.value.copy(items = items)
                return@withLock
            }
            // Pass 1 (metadata only): compute the compile revision from
            // cache stats (+ bundled asset lengths) without reading list
            // bodies, so a Rust-side cached snapshot can be reused.
            val revBuilder = StringBuilder()
            var anyEnabled = false
            var abpindoEnabled = false
            var hasListText = false
            for (item in items) {
                if (!item.enabled) continue
                anyEnabled = true
                if (item.id == BuiltinFilterList.ABPINDO.id) {
                    abpindoEnabled = true
                }
                val stat = cacheStat(item.id)
                if (stat != null && stat.first > 0L) {
                    hasListText = true
                    revBuilder.append(item.id).append(':').append(stat.first).append(':').append(stat.second).append(';')
                } else if (item.isBuiltin && hasBundledAsset(item.id)) {
                    // Use versionCode + byte hint so cold starts skip gunzipping bundled .txt.gz assets.
                    hasListText = true
                    revBuilder.append(item.id)
                        .append(":bundled:")
                        .append(com.dextop.rust.BuildConfig.VERSION_CODE)
                        .append(':')
                        .append(bundledAssetByteHint(item.id))
                        .append(';')
                }
            }
            if (anyEnabled) {
                revBuilder.append("extra_global:v1;")
            }
            if (abpindoEnabled) {
                revBuilder.append("extra_abpindo:v1;")
            }
            val rev = if (!hasListText && !anyEnabled) "empty" else sha256Short(revBuilder.toString())
            if (RustCore.available) {
                if (rev == "empty") {
                    RustCore.callOrNull("abp.releaseHeld")
                    rustHeldActive = true
                    heldRevision = "empty"
                    heldNetworkRuleCount = 0
                    heldCosmeticRuleCount = 0
                    heldCssValidated = false
                    lastCompiledMetaRev = metaRev
                    currentSnapshot = AbpFilterEngine.CompiledFilterSnapshot.empty("empty")
                    _state.value = _state.value.copy(
                        items = items,
                        compiledRevision = "empty",
                        networkRuleCount = 0,
                        cosmeticRuleCount = 0
                    )
                    onSnapshotCompiled(currentSnapshot)
                    return@withLock
                }
                val loadRes = RustCore.callOrNull("abp.loadAndHold", JSONObject().put("revision", rev))
                val metaObj = if (loadRes?.optBoolean("hit") == true) {
                    loadRes.optJSONObject("meta")
                } else {
                    val storeKeys = JSONArray()
                    val rawEntries = ArrayList<Pair<String, ByteArray>>()
                    for (item in items) {
                        if (!item.enabled) continue
                        val stat = cacheStat(item.id)
                        if (stat != null && stat.first > 0L) {
                            storeKeys.put(cacheStoreName(item.id))
                        } else if (item.isBuiltin) {
                            val raw = readBundledAssetBytes(item.id)
                            if (raw != null && raw.isNotEmpty()) {
                                rawEntries.add(item.id to raw)
                            }
                        }
                    }
                    val packed = com.dextop.rust.PackedWriter().apply {
                        putU32(rawEntries.size)
                        for ((id, bytes) in rawEntries) {
                            putStr(id)
                            putU32(bytes.size)
                            putRawBytes(bytes)
                        }
                    }.toByteArray()
                    rawEntries.clear()
                    RustCore.callBinaryJson(
                        "abp.compileFromGzAndHold",
                        JSONObject()
                            .put("storeKeys", storeKeys)
                            .put("extraGlobal", anyEnabled)
                            .put("extraAbpindo", abpindoEnabled)
                            .put("revision", rev),
                        packed
                    )?.optJSONObject("meta")
                }
                if (metaObj != null) {
                    rustHeldActive = true
                    heldRevision = metaObj.optString("revision", rev)
                    heldNetworkRuleCount = metaObj.optInt("networkRuleCount")
                    heldCosmeticRuleCount =
                        metaObj.optInt("genericCosmeticCount") + metaObj.optInt("specificCosmeticCount")
                    heldCssValidated = metaObj.optBoolean("cssValidated", false)
                    lastCompiledMetaRev = metaRev
                    // Keep JVM currentSnapshot empty: Rust owns the single compiled copy.
                    currentSnapshot = AbpFilterEngine.CompiledFilterSnapshot.empty(heldRevision)
                    _state.value = _state.value.copy(
                        items = items,
                        compiledRevision = heldRevision,
                        networkRuleCount = heldNetworkRuleCount,
                        cosmeticRuleCount = heldCosmeticRuleCount
                    )
                    onSnapshotCompiled(currentSnapshot)
                    return@withLock
                }
            }
            rustHeldActive = false
            heldCssValidated = false
            val cached = if (rev != "empty") AbpFilterEngine.loadCachedSnapshot(rev) else null
            val compiled = cached ?: if (!hasListText && !anyEnabled) {
                AbpFilterEngine.CompiledFilterSnapshot.empty("empty")
            } else {
                val sources = ArrayList<AbpFilterEngine.FilterListSource>()
                for (item in items) {
                    if (!item.enabled) continue
                    val text = runCatching { cacheReadText(item.id) }.getOrNull()
                        ?: if (item.isBuiltin) readBundledAssetText(item.id) else null
                    if (text.isNullOrBlank()) continue
                    sources.add(AbpFilterEngine.FilterListSource(item.id, text))
                }
                if (anyEnabled) {
                    sources.add(AbpFilterEngine.FilterListSource("dextop_extra_global", AbpFilterEngine.BUNDLED_EXTRA_GLOBAL_RULES))
                }
                if (abpindoEnabled) {
                    sources.add(AbpFilterEngine.FilterListSource("dextop_extra_abpindo", AbpFilterEngine.BUNDLED_EXTRA_ABPINDO_RULES))
                }
                AbpFilterEngine.parseAndCompile(sources, revision = rev)
            }
            lastCompiledMetaRev = metaRev
            currentSnapshot = compiled
            heldRevision = compiled.revision
            heldNetworkRuleCount = compiled.networkRuleCount
            heldCosmeticRuleCount = compiled.genericCosmeticCount + compiled.specificCosmeticCount
            _state.update {
                it.copy(
                    items = items,
                    compiledRevision = compiled.revision,
                    networkRuleCount = compiled.networkRuleCount,
                    cosmeticRuleCount = compiled.genericCosmeticCount + compiled.specificCosmeticCount
                )
            }
            onSnapshotCompiled(compiled)
        }
    }

    private suspend fun refreshStaleOrMissing(force: Boolean) {
        refreshMutex.withLock {
            val now = System.currentTimeMillis()
            val meta = readAllMeta()
            val items = buildItemsSnapshot(meta)
            val intervalMs = currentInterval().intervalMs
            if (RustCore.available) {
                val payload = JSONArray().apply {
                    items.forEach { item ->
                        put(
                            JSONObject().apply {
                                put("enabled", item.enabled)
                                put("downloaded", item.downloaded)
                                put("lastUpdated", item.lastUpdatedMs)
                            }
                        )
                    }
                }
                val args = JSONObject().apply {
                    put("items", payload)
                    put("force", force)
                    put("intervalMs", intervalMs)
                    put("now", now)
                }
                val result = RustCore.callOrNull("filterrepo.refreshDue", args)
                if (result != null) {
                    if (result.optBoolean("manualOnly")) {
                        // Manual-only cadence: never auto-download; the dialog's update button
                        // (force = true) remains available.
                        _state.value = _state.value.copy(items = items, isUpdating = false)
                        return
                    }
                    val dueArr = result.optJSONArray("due") ?: JSONArray()
                    val due = (0 until dueArr.length()).mapNotNull { items.getOrNull(dueArr.optInt(it, -1)) }
                    if (due.isEmpty()) {
                        _state.value = _state.value.copy(items = items, isUpdating = false)
                        return
                    }
                    _state.value = _state.value.copy(isUpdating = true, lastSyncError = null, items = items)
                    refreshDueNow(due, meta, force, now)
                    return
                }
            }
            _state.value = _state.value.copy(items = items, isUpdating = false)
        }
    }

    private suspend fun refreshDueNow(
        due: List<FilterListItemStatus>,
        meta: MutableMap<String, ListCacheMeta>,
        force: Boolean,
        now: Long
    ) {
        _state.update { it.copy(isUpdating = true, lastSyncError = null, items = buildItemsSnapshot(meta)) }

        var anyChanged = false
        var firstError: String? = null
        val braveResourcesTask = scope.async {
            syncBraveResourcesIfNeeded(force = force)
        }
        val clearUrlsTask = scope.async {
            syncAuxJsonToStore(
                url = "https://rules2.clearurls.xyz/data.minify.json",
                storeKey = "clearurls_rules_json",
                etagKey = "clearurls_rules_etag",
                maxBytes = 4L * 1024L * 1024L,
                force = force
            )
        }
        val darkSitesTask = scope.async {
            syncAuxJsonToStore(
                url = "https://raw.githubusercontent.com/darkreader/darkreader/main/src/config/dark-sites.config",
                storeKey = "darkreader_dark_sites",
                etagKey = "darkreader_dark_sites_etag",
                maxBytes = 1024L * 1024L,
                force = force
            )
        }
        val darkFixesTask = scope.async {
            syncAuxJsonToStore(
                url = "https://raw.githubusercontent.com/darkreader/darkreader/main/src/config/dynamic-theme-fixes.config",
                storeKey = "darkreader_dynamic_fixes",
                etagKey = "darkreader_dynamic_fixes_etag",
                maxBytes = 4L * 1024L * 1024L,
                force = force
            )
        }
        val results = due.map { item ->
            scope.async {
                val prevMeta = meta[item.id]
                val outcome = downloadFilterList(
                    itemId = item.id,
                    url = item.url,
                    etag = if (item.downloaded && !force) prevMeta?.etag.orEmpty() else ""
                )
                item to outcome
            }
        }.awaitAll()
        if (braveResourcesTask.await()) {
            anyChanged = true
        }
        if (clearUrlsTask.await()) {
            runCatching { RustCore.callOrNull("clearurls.reload", JSONObject()) }
        }
        val dsChanged = darkSitesTask.await()
        val dfChanged = darkFixesTask.await()
        if (dsChanged || dfChanged) {
            runCatching { RustCore.callOrNull("dark.reloadFixes", JSONObject()) }
        }

        val mergedMeta = synchronized(metaLock) {
            val latestMeta = readAllMeta()
            val validIds = buildSet {
                BuiltinFilterList.entries.forEach { add(it.id) }
                getCustomUrls().forEach { add(it) }
            }
            latestMeta.keys.retainAll(validIds)

            for ((item, outcome) in results) {
                if (item.id !in validIds) {
                    // List was removed while download was in-flight; drop its body and do not resurrect meta.
                    runCatching {
                        RustStore.delete(cacheStoreName(item.id))
                        legacyCacheFile(item.id).delete()
                    }
                    continue
                }
                when (outcome) {
                    is DownloadOutcome.UpdatedInStore -> {
                        latestMeta[item.id] = ListCacheMeta(
                            lastUpdatedMs = now,
                            etag = outcome.etag,
                            lastError = null
                        )
                        anyChanged = true
                    }
                    is DownloadOutcome.NotModified -> {
                        val prev = latestMeta[item.id]
                        latestMeta[item.id] = ListCacheMeta(
                            lastUpdatedMs = now,
                            etag = prev?.etag.orEmpty(),
                            lastError = null
                        )
                    }
                    is DownloadOutcome.Failed -> {
                        val prev = latestMeta[item.id]
                        latestMeta[item.id] = ListCacheMeta(
                            lastUpdatedMs = prev?.lastUpdatedMs ?: 0L,
                            etag = prev?.etag.orEmpty(),
                            lastError = outcome.reason
                        )
                        if (firstError == null) firstError = "${item.label}: ${outcome.reason}"
                    }
                }
            }
            saveAllMeta(latestMeta)
            latestMeta
        }

        if (anyChanged) {
            runCatching { recompileFromDiskCache() }
                .onFailure { err ->
                    CrashLogger.logNonFatal(appContext, "FilterListCompile", err)
                    if (firstError == null) firstError = err.message ?: "Filter compile failed"
                }
        }
        _state.update {
            it.copy(
                isUpdating = false,
                lastSyncError = firstError,
                items = buildItemsSnapshot(mergedMeta)
            )
        }
    }

    private sealed class DownloadOutcome {
        data class UpdatedInStore(val etag: String) : DownloadOutcome()
        data object NotModified : DownloadOutcome()
        data class Failed(val reason: String) : DownloadOutcome()
    }

    private fun syncBraveResourcesIfNeeded(force: Boolean): Boolean =
        syncAuxJsonToStore(
            url = "https://raw.githubusercontent.com/brave/adblock-resources/master/dist/resources.json",
            storeKey = "brave_resources_json",
            etagKey = "brave_resources_etag",
            maxBytes = 8L * 1024L * 1024L,
            force = force
        )

    private fun syncAuxJsonToStore(
        url: String,
        storeKey: String,
        etagKey: String,
        maxBytes: Long,
        force: Boolean
    ): Boolean {
        if (!RustCore.available) return false
        val prevEtag = if (force) "" else prefs.getString(etagKey, "").orEmpty()
        val args = JSONObject()
            .put("url", url)
            .put("storeKey", storeKey)
            .put("etag", prevEtag)
            .put("maxBytes", maxBytes)
            .put("connectTimeoutMs", CONNECT_TIMEOUT_MS)
            .put("readTimeoutMs", READ_TIMEOUT_MS)
        val activeProxy = localProxyProvider?.invoke()?.first
        if (activeProxy?.isEnabled == true && activeProxy.host.isNotBlank() && activeProxy.port in 1..65535) {
            args.put(
                "proxy",
                JSONObject()
                    .put("type", activeProxy.type.name)
                    .put("host", activeProxy.host)
                    .put("port", activeProxy.port)
                    .put("username", activeProxy.username)
                    .put("password", activeProxy.password)
            )
        }
        val res = RustCore.callOrNull("filterrepo.downloadToStore", args) ?: return false
        return if (res.optString("status") == "updated") {
            val nextEtag = res.optString("etag")
            prefs.edit().putString(etagKey, nextEtag).apply()
            true
        } else {
            false
        }
    }

    private fun downloadFilterList(itemId: String, url: String, etag: String): DownloadOutcome {
        if (!AdblockManager.isValidHttpsEndpoint(url)) {
            return DownloadOutcome.Failed("Invalid HTTPS URL")
        }
        if (!RustCore.available) {
            return DownloadOutcome.Failed("Rust core unavailable")
        }
        val proxyPair = localProxyProvider?.invoke()
        val activeProxy = proxyPair?.first
        val args = JSONObject()
            .put("url", url)
            .put("storeKey", cacheStoreName(itemId))
            .put("etag", etag)
            .put("maxBytes", MAX_FILTER_BYTES)
            .put("connectTimeoutMs", CONNECT_TIMEOUT_MS)
            .put("readTimeoutMs", READ_TIMEOUT_MS)
        if (activeProxy?.isEnabled == true) {
            if (activeProxy.host.isBlank() || activeProxy.port !in 1..65535) {
                return DownloadOutcome.Failed("Invalid active profile proxy")
            }
            args.put(
                "proxy",
                JSONObject()
                    .put("type", activeProxy.type.name)
                    .put("host", activeProxy.host)
                    .put("port", activeProxy.port)
                    .put("username", activeProxy.username)
                    .put("password", activeProxy.password)
            )
        }
        val res = RustCore.callOrNull("filterrepo.downloadToStore", args)
            ?: return DownloadOutcome.Failed("Download failed")
        return when (res.optString("status")) {
            "updated" -> DownloadOutcome.UpdatedInStore(res.optString("etag"))
            "not_modified" -> DownloadOutcome.NotModified
            else -> DownloadOutcome.Failed(res.optString("error", "Download failed"))
        }
    }

    private fun sha256Short(input: String): String {
        if (com.dextop.rust.RustCore.available) {
            return com.dextop.rust.RustCore.callString(
                "filterrepo.sha256Short",
                JSONObject().put("input", input),
                "result"
            )
        }
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        return digest.take(8).joinToString("") { "%02x".format(it) }
    }
}
