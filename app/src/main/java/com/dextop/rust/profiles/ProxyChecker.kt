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
        if (RustCore.available) {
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
        return runCatching {
            val obj = JSONObject(rawJson)
            if (provider == "ipwho.is") {
                if (obj.has("success") && !obj.optBoolean("success", true)) {
                    return ProxyCheckResult(
                        ok = false,
                        errorMessage = obj.optString("message", "Geo lookup rejected")
                    )
                }
                val ip = obj.optString("ip", "")
                if (ip.isBlank()) {
                    return ProxyCheckResult(ok = false, errorMessage = "Empty IP response")
                }
                val cc = obj.optString("country_code", "").uppercase(Locale.ROOT)
                val tz = obj.optJSONObject("timezone")?.optString("id", "").orEmpty()
                val isp = obj.optJSONObject("connection")?.optString("isp", "")
                    ?.ifBlank { obj.optJSONObject("connection")?.optString("org", "").orEmpty() }
                    .orEmpty()
                val lat = obj.optDouble("latitude").takeIf { !it.isNaN() }
                val lon = obj.optDouble("longitude").takeIf { !it.isNaN() }
                ProxyCheckResult(
                    ok = true,
                    exitIp = ip,
                    country = obj.optString("country", ""),
                    countryCode = cc,
                    city = obj.optString("city", ""),
                    timezone = tz,
                    suggestedLocale = CountryLocaleMapper.localeForCountryCode(cc),
                    isp = isp,
                    latitude = lat,
                    longitude = lon,
                    latencyMs = latencyMs
                )
            } else {
                if (obj.optBoolean("error", false)) {
                    return ProxyCheckResult(
                        ok = false,
                        errorMessage = obj.optString("reason", "Geo lookup error")
                    )
                }
                val ip = obj.optString("ip", "")
                if (ip.isBlank()) {
                    return ProxyCheckResult(ok = false, errorMessage = "Empty IP response")
                }
                val cc = obj.optString("country_code", "").uppercase(Locale.ROOT)
                val tz = obj.optString("timezone", "")
                val isp = obj.optString("org", "")
                val lat = obj.optDouble("latitude").takeIf { !it.isNaN() }
                val lon = obj.optDouble("longitude").takeIf { !it.isNaN() }
                ProxyCheckResult(
                    ok = true,
                    exitIp = ip,
                    country = obj.optString("country_name", ""),
                    countryCode = cc,
                    city = obj.optString("city", ""),
                    timezone = tz,
                    suggestedLocale = CountryLocaleMapper.localeForCountryCode(cc),
                    isp = isp,
                    latitude = lat,
                    longitude = lon,
                    latencyMs = latencyMs
                )
            }
        }.getOrElse { err ->
            ProxyCheckResult(ok = false, errorMessage = "Invalid geo JSON: ${err.message}")
        }
    }

    private fun fetchGeoEndpoint(proxy: ProxyConfig, host: String, path: String): String {
        if (RustCore.available) {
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
            if (res != null) {
                if (!res.optBoolean("ok", false)) {
                    val status = res.optInt("status", 0)
                    val err = res.optString("error").ifBlank { "Geo endpoint returned HTTP $status" }
                    throw IOException(err)
                }
                return res.optString("body").trim()
            }
        }
        val rawSocket = LocalProxyBridge.openProxiedSocket(
            targetHost = host,
            targetPort = 443,
            proxy = proxy,
            connectTimeoutMs = CHECK_TIMEOUT_MS
        )
        var sslSocket: SSLSocket? = null
        try {
            val sslFactory = SSLSocketFactory.getDefault() as SSLSocketFactory
            sslSocket = (sslFactory.createSocket(rawSocket, host, 443, true) as SSLSocket).apply {
                soTimeout = CHECK_TIMEOUT_MS
                runCatching {
                    val params: SSLParameters = sslParameters
                    params.serverNames = listOf(SNIHostName(host))
                    sslParameters = params
                }
                startHandshake()
            }
            val req = "GET $path HTTP/1.1\r\n" +
                "Host: $host\r\n" +
                "User-Agent: Mozilla/5.0 (X11; Linux x86_64; rv:161.0) Gecko/20100101 Firefox/161.0\r\n" +
                "Accept: application/json\r\n" +
                "Connection: close\r\n\r\n"
            val out = sslSocket.getOutputStream()
            out.write(req.toByteArray(Charsets.US_ASCII))
            out.flush()

            val input = BufferedInputStream(sslSocket.getInputStream(), 8192)
            val statusLine = readAsciiLine(input) ?: throw IOException("Empty HTTP response")
            val statusCode = statusLine.split(' ').getOrNull(1)?.toIntOrNull() ?: 0
            var chunked = false
            while (true) {
                val line = readAsciiLine(input) ?: break
                if (line.isEmpty()) break
                if (line.startsWith("Transfer-Encoding:", ignoreCase = true) &&
                    line.contains("chunked", ignoreCase = true)
                ) {
                    chunked = true
                }
            }
            if (statusCode !in 200..299) {
                throw IOException("Geo endpoint returned HTTP $statusCode")
            }
            val bodyBytes = if (chunked) readChunked(input) else readCapped(input, MAX_RESPONSE_BYTES)
            return String(bodyBytes, Charsets.UTF_8).trim()
        } finally {
            runCatching { sslSocket?.close() }
            runCatching { rawSocket.close() }
        }
    }

    private fun readCapped(input: InputStream, maxBytes: Int): ByteArray {
        val out = ByteArrayOutputStream(minOf(4096, maxBytes))
        val buf = ByteArray(4096)
        while (true) {
            val remaining = maxBytes - out.size()
            if (remaining <= 0) break
            val n = input.read(buf, 0, minOf(buf.size, remaining))
            if (n <= 0) break
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    private fun readChunked(input: InputStream): ByteArray {
        val out = ByteArrayOutputStream()
        val scratch = ByteArray(4096)
        while (true) {
            val sizeLine = readAsciiLine(input) ?: break
            val size = sizeLine.substringBefore(';').trim().toIntOrNull(16) ?: break
            if (size <= 0) break
            if (size > MAX_RESPONSE_BYTES - out.size()) {
                throw IOException("Geo response exceeds ${MAX_RESPONSE_BYTES} byte limit")
            }
            var remaining = size
            while (remaining > 0) {
                val n = input.read(scratch, 0, minOf(scratch.size, remaining))
                if (n <= 0) break
                out.write(scratch, 0, n)
                remaining -= n
            }
            readAsciiLine(input)
        }
        return out.toByteArray()
    }

    private fun readAsciiLine(input: InputStream): String? {
        val out = ByteArrayOutputStream(128)
        var prev = -1
        while (true) {
            val b = input.read()
            if (b == -1) return if (out.size() == 0) null else out.toString(Charsets.US_ASCII.name())
            if (b == '\n'.code) {
                val raw = out.toByteArray()
                val len = if (prev == '\r'.code && raw.isNotEmpty()) raw.size - 1 else raw.size
                return String(raw, 0, len, Charsets.US_ASCII)
            }
            if (out.size() >= MAX_HEADER_LINE_BYTES) {
                throw IOException("HTTP header line too long")
            }
            out.write(b)
            prev = b
        }
    }

    private const val MAX_RESPONSE_BYTES = 64 * 1024
    private const val MAX_HEADER_LINE_BYTES = 16 * 1024
}
