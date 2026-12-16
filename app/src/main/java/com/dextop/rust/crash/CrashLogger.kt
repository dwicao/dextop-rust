package com.dextop.rust.crash

import android.app.Application
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Environment
import android.os.Process
import android.provider.MediaStore
import android.util.Log
import com.dextop.rust.BuildConfig
import com.dextop.rust.RustCore
import com.dextop.rust.dex.DexEnvironment
import org.json.JSONObject
import java.util.TimeZone
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.system.exitProcess

/**
 * Captures uncaught exceptions and runtime/Gecko errors, displays stacktraces via CrashActivity,
 * and persists logs to Download/Dextop.
 */
object CrashLogger {

    private const val TAG = "DextopCrashLogger"
    private const val LAST_CRASH_FILE = "last_crash_report.txt"
    private const val LAST_CRASH_VERSION_FILE = "last_crash_version.txt"
    private val REPORT_VERSION_CODE_REGEX = Regex("""^App:\s+.*\((\d+)\)\s*$""", RegexOption.MULTILINE)
    private var installed = false

    // Repeated identical non-fatal errors (e.g. a flapping network call) otherwise
    // write a fresh internal report + MediaStore file per occurrence.
    private const val NON_FATAL_DEDUPE_WINDOW_MS = 60_000L
    private val nonFatalDedupeLock = Any()
    private var lastNonFatalKey: String = ""
    private var lastNonFatalAtMs: Long = 0L
    private var suppressedNonFatalCount: Int = 0

    fun currentProcessName(context: Context): String? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            return Application.getProcessName()
        }
        return runCatching {
            File("/proc/self/cmdline").readText().trim('\u0000', ' ', '\n', '\r')
        }.getOrNull()
    }

    fun isMainProcess(context: Context): Boolean {
        return currentProcessName(context) == context.packageName
    }

    fun isIsolatedProcess(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            Process.isIsolated()
        } else {
            false
        }
    }

    @Synchronized
    fun install(application: Application) {
        if (installed || isIsolatedProcess()) return
        installed = true

        val isMain = isMainProcess(application)
        if (isMain) {
            clearStaleCrashReports(application)
        }
        val previousHandler = Thread.getDefaultUncaughtExceptionHandler()

        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            val savedPath = runCatching {
                val report = buildCrashReport(
                    context = application,
                    kind = "FATAL_CRASH",
                    threadName = thread.name,
                    throwable = throwable
                )
                saveInternalCrashReport(application, report)
                val downloadPath = runCatching {
                    saveToDownloadsFolder(
                        context = application,
                        fileName = "dextop-crash-${timestampForFilename()}.txt",
                        content = report
                    )
                }.getOrNull()
                if (isMain) {
                    launchCrashUi(application, report, downloadPath)
                }
                downloadPath
            }.getOrNull()

            Log.e(TAG, "Uncaught exception in ${currentProcessName(application)} (saved=$savedPath)", throwable)

            if (isMain) {
                Process.killProcess(Process.myPid())
                exitProcess(10)
            } else {
                previousHandler?.uncaughtException(thread, throwable) ?: exitProcess(10)
            }
        }
    }

    private fun shouldSuppressNonFatal(key: String, nowMs: Long): Boolean {
        if (RustCore.available) {
            return RustCore.callBool(
                "log.shouldSuppressNonFatal",
                JSONObject()
                    .put("lastKey", lastNonFatalKey)
                    .put("lastAtMs", lastNonFatalAtMs)
                    .put("nowMs", nowMs)
                    .put("key", key)
            )
        }
        return key == lastNonFatalKey && nowMs - lastNonFatalAtMs < NON_FATAL_DEDUPE_WINDOW_MS
    }

    fun logNonFatal(context: Context, tag: String, throwable: Throwable?, message: String? = null) {
        if (isIsolatedProcess()) return
        val dedupeKey = if (RustCore.available) {
            RustCore.callString(
                "log.dedupeKey",
                JSONObject()
                    .put("tag", tag)
                    .put("throwableClass", throwable?.javaClass?.name ?: JSONObject.NULL)
                    .put("message", throwable?.message ?: message ?: ""),
                "result"
            )
        } else {
            tag + "|" + (throwable?.javaClass?.name ?: "") + "|" +
                (throwable?.message ?: message ?: "").take(120)
        }
        val suppressedCount = synchronized(nonFatalDedupeLock) {
            val now = System.currentTimeMillis()
            if (shouldSuppressNonFatal(dedupeKey, now)) {
                suppressedNonFatalCount++
                return
            }
            lastNonFatalKey = dedupeKey
            lastNonFatalAtMs = now
            val pending = suppressedNonFatalCount
            suppressedNonFatalCount = 0
            pending
        }
        runCatching {
            val report = buildCrashReport(
                context = context,
                kind = "NON_FATAL ($tag)",
                threadName = Thread.currentThread().name,
                throwable = throwable,
                extraMessage = if (suppressedCount > 0) {
                    (message ?: "") + " (+$suppressedCount duplicate(s) suppressed within 60s)"
                } else {
                    message
                }
            )
            saveInternalCrashReport(context, report)
            saveToDownloadsFolder(
                context = context,
                fileName = "dextop-error-${timestampForFilename()}.txt",
                content = report
            )
        }.onFailure { err ->
            Log.e(TAG, "Failed writing non-fatal log", err)
        }
    }

    fun extractReportVersionCode(report: String?): Int? {
        if (report.isNullOrBlank()) return null
        if (RustCore.available) {
            val result = RustCore.call(
                "log.extractReportVersionCode",
                JSONObject().put("report", report)
            )
            return if (result.isNull("code")) null else result.optInt("code")
        }
        return REPORT_VERSION_CODE_REGEX.find(report)?.groupValues?.getOrNull(1)?.toIntOrNull()
    }

    fun isReportForVersion(report: String?, versionCode: Int): Boolean {
        if (RustCore.available) {
            return RustCore.callBool(
                "log.isReportForVersion",
                JSONObject()
                    .put("report", report ?: JSONObject.NULL)
                    .put("versionCode", versionCode)
            )
        }
        val reportCode = extractReportVersionCode(report) ?: return false
        return reportCode == versionCode
    }

    fun clearStaleCrashReports(
        context: Context,
        currentVersionCode: Int = BuildConfig.VERSION_CODE
    ) {
        runCatching {
            val reportFile = File(context.filesDir, LAST_CRASH_FILE)
            val versionFile = File(context.filesDir, LAST_CRASH_VERSION_FILE)
            val recordedVersion = versionFile.takeIf { it.exists() }
                ?.runCatching { readText().trim().toIntOrNull() }
                ?.getOrNull()
                ?: reportFile.takeIf { it.exists() }
                    ?.runCatching { extractReportVersionCode(readText()) }
                    ?.getOrNull()
            if (recordedVersion != null && recordedVersion != currentVersionCode) {
                reportFile.delete()
                versionFile.delete()
            } else if (!reportFile.exists() && versionFile.exists()) {
                versionFile.delete()
            } else if (reportFile.exists() && recordedVersion == null) {
                reportFile.delete()
                versionFile.delete()
            }
        }
    }

    fun readLastCrashReport(
        context: Context,
        currentVersionOnly: Boolean = true
    ): String? {
        val file = File(context.filesDir, LAST_CRASH_FILE)
        val versionFile = File(context.filesDir, LAST_CRASH_VERSION_FILE)
        if (!file.exists()) return null
        val content = runCatching { file.readText() }.getOrNull() ?: return null
        if (!currentVersionOnly) return content

        val savedCode = versionFile.takeIf { it.exists() }
            ?.runCatching { readText().trim().toIntOrNull() }
            ?.getOrNull()
            ?: extractReportVersionCode(content)
        if (savedCode != BuildConfig.VERSION_CODE) {
            runCatching { file.delete() }
            runCatching { versionFile.delete() }
            return null
        }
        return content
    }

    fun buildCrashReport(
        context: Context,
        kind: String,
        threadName: String,
        throwable: Throwable?,
        extraMessage: String? = null
    ): String {
        val now = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS Z", Locale.US).format(Date())
        val proc = currentProcessName(context) ?: "unknown"
        val dexInfo = runCatching {
            val dex = DexEnvironment.inspect(context)
            "samsungDex=${dex.isSamsungDex}, deskMode=${dex.isDeskUiMode}, extDisplay=${dex.hasExternalDisplay}, widthDp=${context.resources.configuration.screenWidthDp}"
        }.getOrDefault("unavailable")

        val stackTrace = if (throwable != null) {
            StringWriter().also { sw ->
                throwable.printStackTrace(PrintWriter(sw))
            }.toString()
        } else {
            "(no throwable)"
        }

        if (RustCore.available) {
            val nowMs = System.currentTimeMillis()
            return RustCore.callString(
                "log.buildCrashReport",
                JSONObject()
                    .put("kind", kind)
                    .put("nowMs", nowMs)
                    .put("nowOffsetMs", TimeZone.getDefault().getOffset(nowMs).toLong())
                    .put("applicationId", BuildConfig.APPLICATION_ID)
                    .put("versionName", BuildConfig.VERSION_NAME)
                    .put("versionCode", BuildConfig.VERSION_CODE)
                    .put("manufacturer", Build.MANUFACTURER)
                    .put("model", Build.MODEL)
                    .put("androidRelease", Build.VERSION.RELEASE)
                    .put("sdkInt", Build.VERSION.SDK_INT)
                    .put("processName", proc)
                    .put("threadName", threadName)
                    .put("dexInfo", dexInfo)
                    .put("extraMessage", extraMessage ?: JSONObject.NULL)
                    .put("exceptionClass", throwable?.javaClass?.name ?: JSONObject.NULL)
                    .put("exceptionMessage", throwable?.message ?: JSONObject.NULL)
                    .put("stackTrace", stackTrace),
                "result"
            )
        }

        return buildString {
            appendLine("=== DEXTOP BROWSER REPORT ===")
            appendLine("Type: $kind")
            appendLine("Time: $now")
            appendLine("App: ${BuildConfig.APPLICATION_ID} v${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
            appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL} (Android ${Build.VERSION.RELEASE}, API ${Build.VERSION.SDK_INT})")
            appendLine("Process: $proc")
            appendLine("Thread: $threadName")
            appendLine("DeX: $dexInfo")
            if (!extraMessage.isNullOrBlank()) {
                appendLine("Details: $extraMessage")
            }
            if (throwable != null) {
                appendLine("Exception: ${throwable.javaClass.name}: ${throwable.message}")
            }
            appendLine()
            appendLine("--- STACKTRACE ---")
            appendLine(stackTrace)
        }
    }

    private fun saveInternalCrashReport(context: Context, content: String) {
        runCatching {
            File(context.filesDir, LAST_CRASH_FILE).writeText(content)
            File(context.filesDir, LAST_CRASH_VERSION_FILE).writeText(BuildConfig.VERSION_CODE.toString())
        }
    }

    fun saveToDownloadsFolder(context: Context, fileName: String, content: String): String {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = context.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                put(MediaStore.Downloads.MIME_TYPE, "text/plain")
                put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/Dextop")
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            if (uri != null) {
                runCatching {
                    resolver.openOutputStream(uri)?.use { out ->
                        out.write(content.toByteArray(Charsets.UTF_8))
                        out.flush()
                    }
                    values.clear()
                    values.put(MediaStore.Downloads.IS_PENDING, 0)
                    resolver.update(uri, values, null, null)
                }.onFailure {
                    resolver.delete(uri, null, null)
                    throw it
                }
                return "Download/Dextop/$fileName"
            }
        }

        @Suppress("DEPRECATION")
        val publicDir = File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
            "Dextop"
        )
        val targetDir = if (publicDir.exists() || publicDir.mkdirs()) {
            publicDir
        } else {
            File(context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), "Dextop").apply {
                mkdirs()
            }
        }
        val outFile = File(targetDir, fileName)
        outFile.writeText(content, Charsets.UTF_8)
        return outFile.absolutePath
    }

    private fun launchCrashUi(context: Context, report: String, savedPath: String?) {
        val intent = Intent(context, CrashActivity::class.java).apply {
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TASK or
                    Intent.FLAG_ACTIVITY_NO_ANIMATION
            )
            putExtra(CrashActivity.EXTRA_REPORT, report)
            putExtra(CrashActivity.EXTRA_SAVED_PATH, savedPath ?: "Internal storage only")
        }
        context.startActivity(intent)
    }

    private fun timestampForFilename(): String {
        if (RustCore.available) {
            val nowMs = System.currentTimeMillis()
            return RustCore.callString(
                "log.formatFilenameTs",
                JSONObject()
                    .put("epochMs", nowMs)
                    .put("offsetMs", TimeZone.getDefault().getOffset(nowMs).toLong()),
                "result"
            )
        }
        return SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
    }
}
