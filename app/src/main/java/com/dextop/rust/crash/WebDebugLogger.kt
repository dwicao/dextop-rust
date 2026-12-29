package com.dextop.rust.crash

import android.content.Context
import android.content.SharedPreferences
import com.dextop.rust.BuildConfig
import com.dextop.rust.RustCore
import org.json.JSONArray
import org.json.JSONObject
import java.util.TimeZone
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class WebDebugEntry(
    val timestampMs: Long,
    val category: String,
    val message: String
)

/**
 * Opt-in ring-buffered logger for diagnosing site breakages (network failures, HTTP >= 400,
 * ContentBlocking events, CSP violations, and in-page fetch/XHR/console errors) on non-private tabs.
 * Disabled by default so zero JS hooks or overhead run during normal browsing.
 */
object WebDebugLogger {

    private const val PREFS_NAME = "dextop_debug_prefs"
    private const val KEY_ENABLED = "web_debug_enabled"
    private const val MAX_ENTRIES = 500
    private val lock = Any()
    private val buffer = ArrayDeque<WebDebugEntry>(MAX_ENTRIES)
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

    private fun entriesToJson(entries: List<WebDebugEntry>): JSONArray = JSONArray().apply {
        entries.forEach { entry ->
            put(
                JSONObject()
                    .put("ts", entry.timestampMs)
                    .put("offset", zoneOffsetMs(entry.timestampMs))
                    .put("category", entry.category)
                    .put("message", entry.message)
            )
        }
    }

    fun log(category: String, message: String, force: Boolean = false) {
        if (!force && !_enabled.value) return
        val cleanMsg = if (_enabled.value && RustCore.available) {
            val args = JSONObject().apply {
                put("raw", message)
                put("max", 1200)
            }
            val result = RustCore.callOrNull("log.cleanMessage", args)
            result?.optString("result") ?: message.take(1200)
        } else {
            message.take(1200)
        }
        synchronized(lock) {
            if (buffer.size >= MAX_ENTRIES) {
                buffer.removeFirst()
            }
            buffer.addLast(
                WebDebugEntry(
                    timestampMs = System.currentTimeMillis(),
                    category = category.uppercase(Locale.ROOT),
                    message = cleanMsg
                )
            )
        }
        _logVersion.value = _logVersion.value + 1L
    }

    fun clear() {
        synchronized(lock) {
            buffer.clear()
        }
        _logVersion.value = _logVersion.value + 1L
    }

    fun trimOnMemoryPressure(level: Int) {
        synchronized(lock) {
            val target = if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL ||
                level >= android.content.ComponentCallbacks2.TRIM_MEMORY_COMPLETE
            ) {
                0
            } else {
                100
            }
            while (buffer.size > target) {
                buffer.removeFirst()
            }
        }
    }

    fun snapshot(): List<WebDebugEntry> = synchronized(lock) { buffer.toList() }

    fun sanitizeMessage(raw: String): String {
        if (RustCore.available) {
            return RustCore.callString(
                "log.sanitize",
                JSONObject().put("raw", raw),
                "result"
            )
        }
        return raw
    }

    fun formatEntries(entries: List<WebDebugEntry> = snapshot()): String {
        if (RustCore.available) {
            return RustCore.callString(
                "log.formatEntries",
                JSONObject().put("entries", entriesToJson(entries)),
                "result"
            )
        }
        return entries.joinToString("\n") { "[${it.category}] ${it.message}" }
    }

    fun buildReport(
        activeUrl: String?,
        isDesktopMode: Boolean,
        envSummary: String
    ): String {
        if (RustCore.available) {
            val nowMs = System.currentTimeMillis()
            return RustCore.callString(
                "log.buildWebDebugReport",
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
                    .put("envSummary", envSummary)
                    .put("entries", entriesToJson(snapshot())),
                "result"
            )
        }
        return sanitizeMessage(activeUrl.orEmpty())
    }

}
