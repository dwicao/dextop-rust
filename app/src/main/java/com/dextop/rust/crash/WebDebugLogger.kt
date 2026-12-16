package com.dextop.rust.crash

import android.content.Context
import android.content.SharedPreferences
import com.dextop.rust.BuildConfig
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
    private val SENSITIVE_QUERY_PARAM_REGEX =
        Regex("""([?&](?:access_token|id_token|refresh_token|token|auth|sap?isid|code)=)[^&\s]+""", RegexOption.IGNORE_CASE)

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

    fun log(category: String, message: String, force: Boolean = false) {
        if (!force && !_enabled.value) return
        val cleanMsg = sanitizeMessage(message).take(1200)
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

    fun snapshot(): List<WebDebugEntry> = synchronized(lock) { buffer.toList() }

    fun sanitizeMessage(raw: String): String =
        SENSITIVE_QUERY_PARAM_REGEX.replace(raw, "$1[REDACTED]")

    fun formatEntries(entries: List<WebDebugEntry> = snapshot()): String {
        if (entries.isEmpty()) return "(no web debug events captured yet)"
        val fmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
        return buildString {
            for (entry in entries) {
                append('[')
                append(fmt.format(Date(entry.timestampMs)))
                append("] [")
                append(entry.category)
                append("] ")
                appendLine(entry.message)
            }
        }
    }

    fun buildReport(
        activeUrl: String?,
        isDesktopMode: Boolean,
        envSummary: String
    ): String {
        val now = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS Z", Locale.US).format(Date())
        val entries = snapshot()
        return buildString {
            appendLine("=== DEXTOP WEB DEBUG LOG ===")
            appendLine("Time: $now")
            appendLine("App: ${BuildConfig.APPLICATION_ID} v${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) / GeckoView ${BuildConfig.GECKOVIEW_VERSION}")
            appendLine("Capture Enabled: ${_enabled.value}")
            appendLine("Active URL: ${sanitizeMessage(activeUrl.orEmpty().ifBlank { "(none)" })}")
            appendLine("Active Tab Desktop Mode: $isDesktopMode")
            appendLine(envSummary)
            appendLine("Events (${entries.size}):")
            appendLine()
            append(formatEntries(entries))
        }
    }
}
