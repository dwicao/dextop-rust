package com.dextop.rust.crash

import android.content.Context
import android.content.SharedPreferences
import com.dextop.rust.BuildConfig
import com.dextop.rust.RustCore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONObject
import java.util.Locale
import java.util.TimeZone

data class WebDebugEntry(
    val timestampMs: Long,
    val category: String,
    val message: String
)

/**
 * Opt-in ring-buffered logger for diagnosing site breakages (network failures, HTTP >= 400,
 * ContentBlocking events, CSP violations, and in-page fetch/XHR/console errors) on non-private tabs.
 * The 500-entry ring buffer, sanitization, and report formatting live inside Rust (`dextop-core::logging`).
 */
object WebDebugLogger {

    private const val PREFS_NAME = "dextop_debug_prefs"
    private const val KEY_ENABLED = "web_debug_enabled"
    private val lock = Any()
    private val _enabled = MutableStateFlow(false)
    val enabled: StateFlow<Boolean> = _enabled.asStateFlow()

    private val _logVersion = MutableStateFlow(0L)
    val logVersion: StateFlow<Long> = _logVersion.asStateFlow()

    @Volatile
    private var initialized = false

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun init(context: Context): Boolean {
        if (!initialized) {
            synchronized(lock) {
                if (!initialized) {
                    _enabled.value = prefs(context).getBoolean(KEY_ENABLED, false)
                    initialized = true
                }
            }
        }
        return _enabled.value
    }

    fun isEnabled(context: Context? = null): Boolean {
        if (!initialized && context != null) {
            return init(context)
        }
        return _enabled.value
    }

    fun setEnabled(context: Context, enabled: Boolean) {
        init(context)
        prefs(context).edit().putBoolean(KEY_ENABLED, enabled).apply()
        _enabled.value = enabled
        log(
            category = "SYS",
            message = "Web debug capture ${if (enabled) "ENABLED" else "DISABLED"} on v${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})",
            force = true
        )
    }

    private fun zoneOffsetMs(epochMs: Long): Long =
        TimeZone.getDefault().getOffset(epochMs).toLong()

    fun log(category: String, message: String, force: Boolean = false) {
        if (!force && !_enabled.value) return
        if (RustCore.available) {
            val nowMs = System.currentTimeMillis()
            RustCore.callOrNull(
                "log.bufPush",
                JSONObject()
                    .put("ts", nowMs)
                    .put("offset", zoneOffsetMs(nowMs))
                    .put("category", category.uppercase(Locale.ROOT))
                    .put("message", message)
                    .put("sanitize", true)
            )
            _logVersion.update { it + 1L }
        }
    }

    fun clear() {
        if (RustCore.available) {
            RustCore.callOrNull("log.bufClear", JSONObject())
        }
        _logVersion.update { it + 1L }
    }

    fun trimOnMemoryPressure(level: Int) {
        if (!RustCore.available) return
        val target = if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL ||
            level >= android.content.ComponentCallbacks2.TRIM_MEMORY_COMPLETE
        ) {
            0
        } else {
            100
        }
        RustCore.callOrNull("log.bufTrim", JSONObject().put("target", target))
    }

    fun snapshot(): List<WebDebugEntry> {
        if (!RustCore.available) return emptyList()
        val arr = RustCore.callOrNull("log.bufSnapshot", JSONObject())?.optJSONArray("entries")
            ?: return emptyList()
        return buildList(arr.length()) {
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                add(
                    WebDebugEntry(
                        timestampMs = o.optLong("ts"),
                        category = o.optString("category"),
                        message = o.optString("message")
                    )
                )
            }
        }
    }

    fun sanitizeMessage(raw: String): String {
        if (RustCore.available) {
            return RustCore.callString("log.sanitize", JSONObject().put("raw", raw), "result")
        }
        return raw
    }

    fun formatEntries(entries: List<WebDebugEntry>? = null): String {
        if (!RustCore.available) {
            return entries?.joinToString("\n") { "[${it.category}] ${it.message}" }.orEmpty()
        }
        if (entries == null) {
            return RustCore.callString("log.bufFormat", JSONObject(), "result")
        }
        val arr = org.json.JSONArray()
        entries.forEach { e ->
            arr.put(
                JSONObject()
                    .put("ts", e.timestampMs)
                    .put("offset", zoneOffsetMs(e.timestampMs))
                    .put("category", e.category)
                    .put("message", e.message)
            )
        }
        return RustCore.callString("log.formatEntries", JSONObject().put("entries", arr), "result")
    }

    fun buildReport(
        activeUrl: String?,
        isDesktopMode: Boolean,
        envSummary: String
    ): String {
        if (RustCore.available) {
            val nowMs = System.currentTimeMillis()
            return RustCore.callString(
                "log.bufBuildReport",
                JSONObject()
                    .put("nowMs", nowMs)
                    .put("nowOffsetMs", zoneOffsetMs(nowMs))
                    .put("applicationId", BuildConfig.APPLICATION_ID)
                    .put("versionName", BuildConfig.VERSION_NAME)
                    .put("versionCode", BuildConfig.VERSION_CODE)
                    .put("geckviewVersion", BuildConfig.GECKOVIEW_VERSION)
                    .put("captureEnabled", _enabled.value)
                    .put("activeUrl", activeUrl ?: JSONObject.NULL)
                    .put("isDesktopMode", isDesktopMode)
                    .put("envSummary", envSummary),
                "result"
            )
        }
        return sanitizeMessage(activeUrl.orEmpty())
    }
}
