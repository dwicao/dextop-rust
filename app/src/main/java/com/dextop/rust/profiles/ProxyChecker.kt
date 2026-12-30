package com.dextop.rust.profiles

import com.dextop.rust.RustCore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.Locale
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLParameters
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

data class ProxyCheckResult(
    val ok: Boolean,
    val exitIp: String = "",
    val country: String = "",
    val countryCode: String = "",
    val city: String = "",
    val timezone: String = "",
    val suggestedLocale: String = "",
    val isp: String = "",
    val latitude: Double? = null,
    val longitude: Double? = null,
    val latencyMs: Long = -1L,
    val errorMessage: String = ""
) {
    fun applyTo(proxy: ProxyConfig): ProxyConfig = proxy.copy(
        lastCheckedIp = exitIp,
        lastCheckedCountry = country,
        lastCheckedCountryCode = countryCode,
        lastCheckedCity = city,
        lastCheckedTimezone = timezone,
        lastCheckedIsp = isp,
        lastCheckedLat = latitude,
        lastCheckedLon = longitude,
        lastCheckedLatencyMs = latencyMs
    )
}

/**
 * Verifies any ProxyConfig (or Direct connection) strictly through [LocalProxyBridge.openProxiedSocket],
 * measuring RTT latency and resolving Exit IP, Country, City, Timezone, ISP, and Coordinates for
 * 1-click GoLogin-style Timezone/Locale/Geolocation synchronization.
 */
object ProxyChecker {

    private const val CHECK_TIMEOUT_MS = 12_000

    suspend fun check(proxy: ProxyConfig): ProxyCheckResult = withContext(Dispatchers.IO) {
        val startMs = System.currentTimeMillis()
        val firstAttempt = runCatching {
            fetchGeoEndpoint(proxy, "ipwho.is", "/")
        }
        val (rawJson, provider) = if (firstAttempt.isSuccess) {
            firstAttempt.getOrThrow() to "ipwho.is"
        } else {
            val fallbackAttempt = runCatching {
                fetchGeoEndpoint(proxy, "ipapi.co", "/json/")
            }
            if (fallbackAttempt.isFailure) {
                val primaryErr = firstAttempt.exceptionOrNull()?.message
                val fallbackErr = fallbackAttempt.exceptionOrNull()?.message
                return@withContext ProxyCheckResult(
                    ok = false,
                    errorMessage = primaryErr ?: fallbackErr ?: "Proxy connection failed"
                )
            }
            fallbackAttempt.getOrThrow() to "ipapi.co"
        }

        val elapsedMs = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)
        parseGeoJson(rawJson, provider, elapsedMs)
    }

    internal fun parseGeoJson(rawJson: String, provider: String, latencyMs: Long): ProxyCheckResult {
        if (!RustCore.available) {
            return ProxyCheckResult(ok = false, errorMessage = "Rust core unavailable")
        }
        val r = RustCore.call(
            "geo.parseJson",
            JSONObject()
                .put("raw", rawJson)
                .put("provider", provider)
                .put("latencyMs", latencyMs)
        ).getJSONObject("result")
        return ProxyCheckResult(
            ok = r.optBoolean("ok"),
            exitIp = r.optString("exitIp"),
            country = r.optString("country"),
            countryCode = r.optString("countryCode"),
            city = r.optString("city"),
            timezone = r.optString("timezone"),
            suggestedLocale = r.optString("suggestedLocale"),
            isp = r.optString("isp"),
            latitude = if (r.isNull("latitude")) null else r.optDouble("latitude"),
            longitude = if (r.isNull("longitude")) null else r.optDouble("longitude"),
            latencyMs = r.optLong("latencyMs", -1L),
            errorMessage = r.optString("errorMessage")
        )
    }

    private fun fetchGeoEndpoint(proxy: ProxyConfig, host: String, path: String): String {
        if (!RustCore.available) {
            throw IOException("Rust core unavailable")
        }
        val args = JSONObject()
            .put("url", "https://$host$path")
            .put("connectTimeoutMs", CHECK_TIMEOUT_MS)
            .put("readTimeoutMs", CHECK_TIMEOUT_MS)
            .put("maxRedirects", 2)
            .put("requireHttps", true)
            .put("maxBytes", MAX_RESPONSE_BYTES)
            .put(
                "headers",
                JSONObject()
                    .put("User-Agent", "Mozilla/5.0 (X11; Linux x86_64; rv:161.0) Gecko/20100101 Firefox/161.0")
                    .put("Accept", "application/json")
            )
        if (proxy.isEnabled) {
            if (proxy.host.isBlank() || proxy.port !in 1..65535) {
                throw IOException("Invalid proxy host or port")
            }
            args.put(
                "proxy",
                JSONObject()
                    .put("type", proxy.type.name)
                    .put("host", proxy.host)
                    .put("port", proxy.port)
                    .put("username", proxy.username)
                    .put("password", proxy.password)
            )
        }
        val res = RustCore.callOrNull("http.fetch", args)
            ?: throw IOException("Geo lookup failed")
        if (!res.optBoolean("ok", false)) {
            val status = res.optInt("status", 0)
            val err = res.optString("error").ifBlank { "Geo endpoint returned HTTP $status" }
            throw IOException(err)
        }
        return res.optString("body").trim()
    }

    private const val MAX_RESPONSE_BYTES = 64 * 1024
}
