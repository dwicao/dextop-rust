package com.dextop.rust.update

import android.content.Context
import com.dextop.rust.BuildConfig
import com.dextop.rust.RustCore
import org.json.JSONObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL

enum class GeckoEngineChannel(val label: String, val metadataUrl: String) {
    RELEASE(
        label = "Release (geckoview-omni)",
        metadataUrl = "https://maven.mozilla.org/maven2/org/mozilla/geckoview/geckoview-omni/maven-metadata.xml"
    ),
    NIGHTLY(
        label = "Nightly (geckoview-nightly)",
        metadataUrl = "https://maven.mozilla.org/maven2/org/mozilla/geckoview/geckoview-nightly-arm64-v8a/maven-metadata.xml"
    );

    companion object {
        fun fromStored(raw: String?): GeckoEngineChannel =
            entries.firstOrNull { it.name.equals(raw, ignoreCase = true) } ?: RELEASE
    }
}

data class EngineUpdateReport(
    val bundledGeckoVersion: String,
    val bundledFirefoxVersion: String,
    val channel: GeckoEngineChannel,
    val upstreamGeckoVersion: String?,
    val remoteAppInfo: RemoteVersionInfo?,
    val hasAppApkUpdate: Boolean,
    val hasUpstreamEngineUpdate: Boolean
)

/**
 * Checks bundled GeckoView vs Mozilla Maven upstream builds and GitHub Dextop APK releases.
 * Because Android forbids hot-swapping unsigned native libxul.so binaries inside a signed APK,
 * engine upgrades install seamlessly in-app whenever a newer signed Dextop+GeckoView APK is published.
 */
object GeckoEngineUpdater {

    private const val PREFS_NAME = "dextop_engine_updater"
    private const val KEY_CHANNEL = "engine_channel"
    const val WORKFLOW_DISPATCH_URL =
        "https://github.com/dwicao/dextop-rust/actions/workflows/update-geckoview.yml"

    fun getSelectedChannel(context: Context): GeckoEngineChannel {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return GeckoEngineChannel.fromStored(prefs.getString(KEY_CHANNEL, null))
    }

    fun setSelectedChannel(context: Context, channel: GeckoEngineChannel) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putString(KEY_CHANNEL, channel.name).apply()
    }

    // Maven-metadata parsing and GeckoView version comparison live in the
    // Rust core (`dextop-core::update`); fetching stays below.
    fun parseMavenLatestVersion(xmlText: String): String? {
        if (!RustCore.available) return null
        return RustCore.callNullableString(
            "update.parseMavenLatestVersion",
            JSONObject().put("xml", xmlText),
            "result"
        )
    }

    fun compareGeckoViewVersions(a: String?, b: String?): Int {
        if (!RustCore.available) return 0
        return RustCore.callInt(
            "update.compareGeckoViewVersions",
            JSONObject()
                .put("a", a ?: JSONObject.NULL)
                .put("b", b ?: JSONObject.NULL)
        )
    }

    suspend fun fetchUpstreamGeckoVersion(channel: GeckoEngineChannel): String? =
        withContext(Dispatchers.IO) {
            if (RustCore.available) {
                val res = RustCore.callOrNull(
                    "http.fetch",
                    JSONObject()
                        .put("url", channel.metadataUrl)
                        .put("connectTimeoutMs", 10_000)
                        .put("readTimeoutMs", 10_000)
                        .put("maxRedirects", 4)
                        .put("maxBytes", 1024 * 1024)
                        .put(
                            "headers",
                            JSONObject()
                                .put("Accept", "application/xml,text/xml,*/*")
                                .put("Cache-Control", "no-cache")
                        )
                )
                if (res != null) {
                    if (!res.optBoolean("ok", false)) return@withContext null
                    return@withContext parseMavenLatestVersion(res.optString("body"))
                }
            }
            runCatching {
                val conn = (URL(channel.metadataUrl).openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = true
                    connectTimeout = 10_000
                    readTimeout = 10_000
                    setRequestProperty("Accept", "application/xml,text/xml,*/*")
                    setRequestProperty("Cache-Control", "no-cache")
                }
                if (conn.responseCode !in 200..299) {
                    runCatching { conn.errorStream?.close() }
                    conn.disconnect()
                    return@runCatching null
                }
                val xml = conn.inputStream.use { input ->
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
                parseMavenLatestVersion(xml)
            }.getOrNull()
        }

    suspend fun checkEngineAndAppStatus(context: Context): EngineUpdateReport {
        val channel = getSelectedChannel(context)
        val (upstreamGecko, remoteApp) = coroutineScope {
            val upstreamDeferred = async(Dispatchers.IO) { fetchUpstreamGeckoVersion(channel) }
            val remoteDeferred = async(Dispatchers.IO) { UpdateChecker.fetchRemoteVersion() }
            upstreamDeferred.await() to remoteDeferred.await()
        }
        val hasApkUpdate = remoteApp != null && UpdateChecker.isUpdateAvailable(
            BuildConfig.VERSION_CODE,
            BuildConfig.VERSION_NAME,
            remoteApp
        )
        val hasUpstream = !upstreamGecko.isNullOrBlank() &&
            compareGeckoViewVersions(upstreamGecko, BuildConfig.GECKOVIEW_VERSION) > 0

        return EngineUpdateReport(
            bundledGeckoVersion = BuildConfig.GECKOVIEW_VERSION,
            bundledFirefoxVersion = BuildConfig.FIREFOX_VERSION,
            channel = channel,
            upstreamGeckoVersion = upstreamGecko,
            remoteAppInfo = remoteApp,
            hasAppApkUpdate = hasApkUpdate,
            hasUpstreamEngineUpdate = hasUpstream
        )
    }
}
