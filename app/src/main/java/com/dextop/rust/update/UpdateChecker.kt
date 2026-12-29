package com.dextop.rust.update

import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import com.dextop.rust.BuildConfig
import com.dextop.rust.RustCore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

data class RemoteVersionInfo(
    val versionName: String,
    val versionCode: Int,
    val tag: String,
    val apkUrl: String,
    val sha256Url: String,
    val releaseNotes: String,
    val publishedAt: String,
    val geckoviewVersion: String = ""
)

/**
 * Checks GitHub Releases / version.json for newer Dextop Rust APK builds and
 * prepares FileProvider installation.
 *
 * Parsing and version policy live in Rust (`dextop-core::update`); HTTP
 * fetching, prefs, file hashing, and install intents stay in this shell.
 */
object UpdateChecker {

    private const val PREFS_NAME = "dextop_updater_prefs"
    private const val KEY_LAST_CHECK_MS = "last_check_ms"
    private const val CHECK_INTERVAL_MS = 12L * 60L * 60L * 1000L

    private const val GITHUB_LATEST_RELEASE_API =
        "https://api.github.com/repos/dwicao/dextop-rust/releases/latest"

    private val VERSION_URLS = listOf(
        "https://github.com/dwicao/dextop-rust/releases/latest/download/version.json",
        "https://raw.githubusercontent.com/dwicao/dextop-rust/main/version.json"
    )

    private fun JSONObject?.toRemoteVersionInfo(): RemoteVersionInfo? {
        val obj = this ?: return null
        return RemoteVersionInfo(
            versionName = obj.optString("versionName"),
            versionCode = obj.optInt("versionCode"),
            tag = obj.optString("tag"),
            apkUrl = obj.optString("apkUrl"),
            sha256Url = obj.optString("sha256Url"),
            releaseNotes = obj.optString("releaseNotes"),
            publishedAt = obj.optString("publishedAt"),
            geckoviewVersion = obj.optString("geckoviewVersion")
        )
    }

    private fun RemoteVersionInfo.toJson(): JSONObject = JSONObject()
        .put("versionName", versionName)
        .put("versionCode", versionCode)
        .put("tag", tag)
        .put("apkUrl", apkUrl)
        .put("sha256Url", sha256Url)
        .put("releaseNotes", releaseNotes)
        .put("publishedAt", publishedAt)
        .put("geckoviewVersion", geckoviewVersion)

    fun isTrustedUpdateUrl(rawUrl: String?): Boolean {
        if (!RustCore.available) return false
        return RustCore.callBool(
            "update.isTrustedUpdateUrl",
            JSONObject().put("url", rawUrl ?: JSONObject.NULL)
        )
    }

    fun parseVersionJson(jsonText: String): RemoteVersionInfo? {
        if (!RustCore.available) return null
        val info = RustCore.call(
            "update.parseVersionJson",
            JSONObject().put("json", jsonText)
        ).optJSONObject("info")
        return info.toRemoteVersionInfo()
    }

    /**
     * Parses `/repos/{owner}/{repo}/releases/latest` as a resilient fallback
     * when `version.json` metadata lags behind the published release.
     */
    fun parseGitHubReleaseApiJson(jsonText: String): RemoteVersionInfo? {
        if (!RustCore.available) return null
        val info = RustCore.call(
            "update.parseGitHubReleaseApi",
            JSONObject().put("json", jsonText)
        ).optJSONObject("info")
        return info.toRemoteVersionInfo()
    }

    fun pickNewestRemoteVersion(candidates: List<RemoteVersionInfo>): RemoteVersionInfo? {
        if (!RustCore.available || candidates.isEmpty()) return null
        val arr = JSONArray().apply { candidates.forEach { put(it.toJson()) } }
        val info = RustCore.call(
            "update.pickNewest",
            JSONObject().put("candidates", arr)
        ).optJSONObject("info")
        return info.toRemoteVersionInfo()
    }

    fun isUpdateAvailable(
        currentVersionCode: Int,
        currentVersionName: String,
        remote: RemoteVersionInfo
    ): Boolean {
        if (!RustCore.available) return false
        return RustCore.callBool(
            "update.isUpdateAvailable",
            JSONObject()
                .put("currentVersionCode", currentVersionCode)
                .put("currentVersionName", currentVersionName)
                .put("remote", remote.toJson())
        )
    }

    fun compareSemver(a: String, b: String): Int {
        if (!RustCore.available) return 0
        return RustCore.callInt(
            "update.compareSemver",
            JSONObject().put("a", a).put("b", b)
        )
    }

    fun parseExpectedSha256(rawText: String): String? {
        if (!RustCore.available) return null
        return RustCore.callNullableString(
            "update.parseExpectedSha256",
            JSONObject().put("text", rawText),
            "result"
        )
    }

    /**
     * Streams a file through SHA-256. This stays in the shell: it is file
     * IO over arbitrarily large APKs, not policy logic.
     */
    fun computeFileSha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buf = ByteArray(16 * 1024)
            while (true) {
                val read = input.read(buf)
                if (read <= 0) break
                digest.update(buf, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    fun shouldRunPeriodicCheck(context: Context, nowMs: Long = System.currentTimeMillis()): Boolean {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val last = prefs.getLong(KEY_LAST_CHECK_MS, 0L)
        return nowMs - last >= CHECK_INTERVAL_MS
    }

    fun markChecked(context: Context, nowMs: Long = System.currentTimeMillis()) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putLong(KEY_LAST_CHECK_MS, nowMs).apply()
    }

    suspend fun fetchRemoteVersion(): RemoteVersionInfo? = withContext(Dispatchers.IO) {
        // All three endpoints are independent; fetching serially cost up to 3x TLS
        // handshakes (each with 10s+10s timeouts) before any parsing could start.
        val fetched = coroutineScope {
            (VERSION_URLS + GITHUB_LATEST_RELEASE_API).map { endpoint ->
                async(Dispatchers.IO) { endpoint to fetchText(endpoint) }
            }.awaitAll()
        }
        val candidates = mutableListOf<RemoteVersionInfo>()
        for ((endpoint, raw) in fetched) {
            if (endpoint == GITHUB_LATEST_RELEASE_API || raw == null) continue
            parseVersionJson(raw)?.let { candidates += it }
        }

        val apiRaw = fetched.firstOrNull { it.first == GITHUB_LATEST_RELEASE_API }?.second
        if (apiRaw != null) {
            parseGitHubReleaseApiJson(apiRaw)?.let { apiInfo ->
                val matchingMetadata = candidates.firstOrNull {
                    compareSemver(it.versionName, apiInfo.versionName) == 0
                }
                candidates += if (matchingMetadata != null) {
                    matchingMetadata.copy(
                        apkUrl = apiInfo.apkUrl,
                        sha256Url = apiInfo.sha256Url.ifBlank { matchingMetadata.sha256Url }
                    )
                } else {
                    apiInfo
                }
            }
        }

        pickNewestRemoteVersion(candidates)
    }

    suspend fun checkForUpdate(): RemoteVersionInfo? {
        val remote = fetchRemoteVersion() ?: return null
        return if (isUpdateAvailable(BuildConfig.VERSION_CODE, BuildConfig.VERSION_NAME, remote)) {
            remote
        } else {
            null
        }
    }

    suspend fun verifyDownloadedApk(apkFile: File, sha256Url: String): Boolean = withContext(Dispatchers.IO) {
        if (!isTrustedUpdateUrl(sha256Url)) return@withContext false
        val rawSha = fetchText(sha256Url) ?: return@withContext false
        val expected = parseExpectedSha256(rawSha) ?: return@withContext false
        val actual = runCatching { computeFileSha256(apkFile) }.getOrNull() ?: return@withContext false
        actual.equals(expected, ignoreCase = true)
    }

    fun buildApkInstallIntent(context: Context, apkFile: File): Intent {
        val contentUri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            apkFile
        )
        return Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(contentUri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    private fun fetchText(rawUrl: String): String? {
        if (RustCore.available) {
            val res = RustCore.callOrNull(
                "http.fetch",
                JSONObject()
                    .put("url", rawUrl)
                    .put("connectTimeoutMs", 10_000)
                    .put("readTimeoutMs", 10_000)
                    .put("maxRedirects", 4)
                    .put("maxBytes", 1024 * 1024)
                    .put(
                        "headers",
                        JSONObject()
                            .put("Accept", "application/vnd.github+json,application/json,text/plain,*/*")
                            .put("Cache-Control", "no-cache")
                            .put("User-Agent", "DextopRust-Updater/${BuildConfig.VERSION_NAME}")
                    )
            )
            if (res != null) {
                return if (res.optBoolean("ok", false)) res.optString("body") else null
            }
        }
        return runCatching {
            val conn = (URL(rawUrl).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = true
                connectTimeout = 10_000
                readTimeout = 10_000
                setRequestProperty("Accept", "application/vnd.github+json,application/json,text/plain,*/*")
                setRequestProperty("Cache-Control", "no-cache")
                setRequestProperty("User-Agent", "DextopRust-Updater/${BuildConfig.VERSION_NAME}")
            }
            if (conn.responseCode !in 200..299) {
                runCatching { conn.errorStream?.close() }
                conn.disconnect()
                return@runCatching null
            }
            // Closing the stream returns the connection to the pool for reuse;
            // disconnect() would force a fresh TCP+TLS handshake on the next fetch.
            conn.inputStream.use { input ->
                val out = java.io.ByteArrayOutputStream()
                val buf = ByteArray(8 * 1024)
                val maxBytes = 1024 * 1024
                while (true) {
                    val rem = maxBytes - out.size()
                    if (rem <= 0) break
                    val n = input.read(buf, 0, minOf(buf.size, rem))
                    if (n <= 0) break
                    out.write(buf, 0, n)
                }
                out.toString(Charsets.UTF_8.name())
            }
        }.getOrNull()
    }
}
