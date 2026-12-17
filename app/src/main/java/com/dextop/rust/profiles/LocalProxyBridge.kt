package com.dextop.rust.profiles

import com.dextop.rust.RustCore
import com.dextop.rust.adblock.GeckoPrefSpec
import com.dextop.rust.adblock.GeckoPrefValue
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLParameters
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * Dual-protocol loopback proxy bridge (127.0.0.1:<port>) for Dextop's multi-profile antidetect engine.
 *
 * Accepts both SOCKS5 (RFC 1928) and HTTP/HTTPS CONNECT proxy traffic from GeckoView on localhost
 * without authentication prompts, then forwards all connections upstream through the active profile's
 * HTTP, HTTPS (TLS), SOCKS5 (RFC 1929 auth + remote DNS), or SOCKS4a proxy.
 *
 * Fail-closed guarantee: never falls back to a direct connection when a proxy is configured.
 */
class LocalProxyBridge {

    companion object {
        private const val DEFAULT_CONNECT_TIMEOUT_MS = 12_000
        private const val CLIENT_HANDSHAKE_TIMEOUT_MS = 15_000
        private const val RELAY_IDLE_TIMEOUT_MS = 120_000
        private const val MAX_HEADER_LINE_BYTES = 16_384
        private const val BUFFER_SIZE = 16_384

        fun buildBasicProxyAuthHeader(username: String, password: String): String {
            if (RustCore.available) {
                return RustCore.callString(
                    "proxy.basicAuthHeader",
                    JSONObject().put("username", username).put("password", password),
                    "result"
                )
            }
            return ""
        }

        private fun rustBytes(method: String, args: JSONObject): ByteArray =
            RustCore.callBinary(method, args)

        private fun rustNullableBytes(method: String, args: JSONObject): ByteArray? =
            RustCore.callBinaryOrNull(method, args)

        private fun prefsFromRustArray(arr: JSONArray): List<GeckoPrefSpec> =
            List(arr.length()) { idx ->
                val entry = arr.getJSONObject(idx)
                val value = if (entry.isNull("value")) null else entry.getJSONObject("value")
                GeckoPrefSpec(
                    name = entry.optString("name"),
                    value = value?.let { v ->
                        when (v.optString("t")) {
                            "s" -> GeckoPrefValue.Str(v.optString("v"))
                            "b" -> GeckoPrefValue.Bool(v.optBoolean("v"))
                            else -> GeckoPrefValue.IntVal(v.optInt("v"))
                        }
                    }
                )
            }

        /**
         * Opens a raw TCP socket to [targetHost]:[targetPort] tunneled strictly through [proxy]
         * using remote DNS resolution at the proxy server (zero local DNS leakage).
         */
        fun openProxiedSocket(
            targetHost: String,
            targetPort: Int,
            proxy: ProxyConfig,
            connectTimeoutMs: Int = DEFAULT_CONNECT_TIMEOUT_MS
        ): Socket {
            val cleanTarget = targetHost.trim()
            if (cleanTarget.isEmpty() || targetPort !in 1..65535) {
                throw IOException("Invalid target endpoint $targetHost:$targetPort")
            }
            if (!proxy.isEnabled) {
                val direct = Socket()
                direct.tcpNoDelay = true
                direct.connect(InetSocketAddress(cleanTarget, targetPort), connectTimeoutMs)
                return direct
            }

            return when (proxy.type) {
                ProxyType.SOCKS5 -> openViaSocks5(cleanTarget, targetPort, proxy, connectTimeoutMs)
                ProxyType.SOCKS4A -> openViaSocks4a(cleanTarget, targetPort, proxy, connectTimeoutMs)
                ProxyType.HTTP -> openViaHttpConnect(cleanTarget, targetPort, proxy, useTls = false, connectTimeoutMs)
                ProxyType.HTTPS -> openViaHttpConnect(cleanTarget, targetPort, proxy, useTls = true, connectTimeoutMs)
                ProxyType.DIRECT -> {
                    val direct = Socket()
                    direct.tcpNoDelay = true
                    direct.connect(InetSocketAddress(cleanTarget, targetPort), connectTimeoutMs)
                    direct
                }
            }
        }

        private fun connectRawUpstream(proxy: ProxyConfig, useTls: Boolean, connectTimeoutMs: Int): Socket {
            val raw = Socket()
            raw.tcpNoDelay = true
            raw.soTimeout = connectTimeoutMs
            raw.connect(InetSocketAddress(proxy.host.trim(), proxy.port), connectTimeoutMs)
            if (!useTls) return raw
            return try {
                val sslFactory = SSLSocketFactory.getDefault() as SSLSocketFactory
                val ssl = sslFactory.createSocket(raw, proxy.host.trim(), proxy.port, true) as SSLSocket
                ssl.soTimeout = connectTimeoutMs
                val host = proxy.host.trim()
                if (!isNumericIpLiteral(host)) {
                    runCatching {
                        val params: SSLParameters = ssl.sslParameters
                        params.serverNames = listOf(SNIHostName(host))
                        ssl.sslParameters = params
                    }
                }
                ssl.startHandshake()
                ssl
            } catch (err: Throwable) {
                runCatching { raw.close() }
                throw err
            }
        }

        private fun openViaSocks5(
            targetHost: String,
            targetPort: Int,
            proxy: ProxyConfig,
            connectTimeoutMs: Int
        ): Socket {
            val socket = connectRawUpstream(proxy, useTls = false, connectTimeoutMs = connectTimeoutMs)
            try {
                val input = BufferedInputStream(socket.getInputStream(), 4096)
                val output = socket.getOutputStream()

                // 1. Method negotiation
                if (!RustCore.available) throw IOException("SOCKS5 unavailable without Rust core")
                output.write(
                    rustBytes(
                        "proxy.socks5Greeting",
                        JSONObject().put("hasAuth", proxy.hasAuth)
                    )
                )
                output.flush()

                val ver = input.read()
                val method = input.read()
                if (ver != 0x05) throw IOException("Upstream proxy is not SOCKS5 (ver=$ver)")
                when (method) {
                    0x00 -> Unit // No auth required
                    0x02 -> {
                        val authBuf = rustNullableBytes(
                            "proxy.socks5Auth",
                            JSONObject()
                                .put("username", proxy.username)
                                .put("password", proxy.password)
                        ) ?: throw IOException("SOCKS5 credentials exceed 255 bytes")
                        output.write(authBuf)
                        output.flush()

                        val authVer = input.read()
                        val authStatus = input.read()
                        if (authVer != 0x01 || authStatus != 0x00) {
                            throw IOException("SOCKS5 authentication failed (status=$authStatus)")
                        }
                    }
                    0xFF -> throw IOException("SOCKS5 proxy rejected authentication methods")
                    else -> throw IOException("Unsupported SOCKS5 auth method: $method")
                }

                // 2. CONNECT command with ATYP=0x03 (remote DNS resolution on proxy)
                val req = rustNullableBytes(
                    "proxy.socks5Connect",
                    JSONObject().put("host", targetHost).put("port", targetPort)
                ) ?: throw IOException("Target hostname too long for SOCKS5")
                output.write(req)
                output.flush()

                val repHeader = readExact(input, 4)
                if (repHeader[0].toInt() != 0x05) throw IOException("Invalid SOCKS5 reply version")
                val repCode = repHeader[1].toInt() and 0xFF
                if (repCode != 0x00) {
                    throw IOException("SOCKS5 CONNECT failed (code=0x${repCode.toString(16)})")
                }
                when (repHeader[3].toInt() and 0xFF) {
                    0x01 -> readExact(input, 4 + 2) // IPv4 + port
                    0x03 -> {
                        val len = input.read()
                        if (len < 0) throw EOFException("Truncated SOCKS5 domain reply")
                        readExact(input, len + 2)
                    }
                    0x04 -> readExact(input, 16 + 2) // IPv6 + port
                    else -> throw IOException("Unknown SOCKS5 reply ATYP=${repHeader[3]}")
                }
                return socket
            } catch (err: Throwable) {
                runCatching { socket.close() }
                throw err
            }
        }

        private fun openViaSocks4a(
            targetHost: String,
            targetPort: Int,
            proxy: ProxyConfig,
            connectTimeoutMs: Int
        ): Socket {
            val socket = connectRawUpstream(proxy, useTls = false, connectTimeoutMs = connectTimeoutMs)
            try {
                val input = socket.getInputStream()
                val output = socket.getOutputStream()
                if (!RustCore.available) throw IOException("SOCKS4a unavailable without Rust core")
                val outBytes = rustBytes(
                    "proxy.socks4aRequest",
                    JSONObject()
                        .put("host", targetHost)
                        .put("port", targetPort)
                        .put("username", proxy.username)
                )
                output.write(outBytes)
                output.flush()

                val reply = readExact(input, 8)
                if ((reply[1].toInt() and 0xFF) != 0x5A) {
                    throw IOException("SOCKS4a CONNECT rejected (code=${reply[1].toInt() and 0xFF})")
                }
                return socket
            } catch (err: Throwable) {
                runCatching { socket.close() }
                throw err
            }
        }

        private fun openViaHttpConnect(
            targetHost: String,
            targetPort: Int,
            proxy: ProxyConfig,
            useTls: Boolean,
            connectTimeoutMs: Int
        ): Socket {
            val socket = connectRawUpstream(proxy, useTls = useTls, connectTimeoutMs = connectTimeoutMs)
            try {
                val input = BufferedInputStream(socket.getInputStream(), 4096)
                val output = socket.getOutputStream()
                if (!RustCore.available) throw IOException("HTTP CONNECT unavailable without Rust core")
                val reqBytes = rustBytes(
                    "proxy.httpConnect",
                    JSONObject()
                        .put("host", targetHost)
                        .put("port", targetPort)
                        .put(
                            "authHeader",
                            if (proxy.hasAuth) {
                                buildBasicProxyAuthHeader(proxy.username, proxy.password)
                            } else {
                                JSONObject.NULL
                            }
                        )
                )
                output.write(reqBytes)
                output.flush()

                val statusLine = readAsciiLine(input) ?: throw EOFException("Upstream HTTP proxy closed connection")
                val code = statusLine.split(' ').getOrNull(1)?.toIntOrNull() ?: 0
                while (true) {
                    val line = readAsciiLine(input) ?: break
                    if (line.isEmpty()) break
                }
                if (code !in 200..299) {
                    throw IOException("HTTP proxy CONNECT failed: $statusLine")
                }
                return socket
            } catch (err: Throwable) {
                runCatching { socket.close() }
                throw err
            }
        }

        /**
         * Builds native Gecko C++ proxy and leak-prevention preferences for [proxy].
         * When [proxy] is active, forces all traffic through the loopback bridge, disables HTTP/3 QUIC
         * (preventing UDP real-IP bypass), forces remote DNS over proxy, and disables prefetch leaks.
         */
        fun buildProxyGeckoPrefs(proxy: ProxyConfig, localBridgePort: Int): List<GeckoPrefSpec> {
            if (RustCore.available) {
                val arr = RustCore.callArray(
                    "proxy.geckoPrefs",
                    JSONObject()
                        .put("type", proxy.type.name)
                        .put("enabled", proxy.isEnabled)
                        .put("port", localBridgePort),
                    "prefs"
                )
                return prefsFromRustArray(arr)
            }
            return listOf(
                GeckoPrefSpec("network.proxy.type", GeckoPrefValue.IntVal(1)),
                GeckoPrefSpec("network.proxy.http", GeckoPrefValue.Str("127.0.0.1")),
                GeckoPrefSpec("network.proxy.http_port", GeckoPrefValue.IntVal(localBridgePort)),
                GeckoPrefSpec("network.proxy.ssl", GeckoPrefValue.Str("127.0.0.1")),
                GeckoPrefSpec("network.proxy.ssl_port", GeckoPrefValue.IntVal(localBridgePort)),
                GeckoPrefSpec("network.proxy.socks", GeckoPrefValue.Str("127.0.0.1")),
                GeckoPrefSpec("network.proxy.socks_port", GeckoPrefValue.IntVal(localBridgePort)),
                GeckoPrefSpec("network.proxy.socks_remote_dns", GeckoPrefValue.Bool(true))
            )
        }

        private fun formatAuthority(host: String, port: Int): String {
            if (RustCore.available) {
                return RustCore.callString(
                    "proxy.formatAuthority",
                    JSONObject().put("host", host).put("port", port),
                    "result"
                )
            }
            return "$host:$port"
        }

        private fun isNumericIpLiteral(host: String): Boolean {
            if (RustCore.available) {
                return RustCore.callBool(
                    "proxy.isNumericIpLiteral",
                    JSONObject().put("host", host)
                )
            }
            return false
        }

        private fun readExact(input: InputStream, count: Int): ByteArray {
            val buf = ByteArray(count)
            var offset = 0
            while (offset < count) {
                val n = input.read(buf, offset, count - offset)
                if (n == -1) throw EOFException("Unexpected EOF reading $count bytes")
                offset += n
            }
            return buf
        }

        private fun readAsciiLine(input: InputStream): String? {
            val out = ByteArrayOutputStream(128)
            var prev = -1
            while (true) {
                val b = input.read()
                if (b == -1) {
                    return if (out.size() == 0) null else out.toString(Charsets.US_ASCII.name())
                }
                if (b == '\n'.code) {
                    val raw = out.toByteArray()
                    val len = if (prev == '\r'.code && raw.isNotEmpty()) raw.size - 1 else raw.size
                    return String(raw, 0, len, Charsets.US_ASCII)
                }
                if (out.size() >= MAX_HEADER_LINE_BYTES) {
                    throw IOException("Proxy header line exceeds limit")
                }
                out.write(b)
                prev = b
            }
        }
    }

    private val lock = Any()

    @Volatile
    private var activeProxy: ProxyConfig = ProxyConfig()




    @Volatile
    var boundPort: Int = 0
        private set

    fun currentProxy(): ProxyConfig = activeProxy

    /**
     * Ensures the loopback bridge is running when [proxy] is enabled and atomically updates
     * the upstream target without dropping the bound localhost port.
     */
    fun configure(proxy: ProxyConfig): Int {
        activeProxy = proxy
        if (!proxy.isEnabled) {
            updateRustListener(proxy)
            return boundPort
        }
        return ensureStarted()
    }

    fun ensureStarted(): Int {
        synchronized(lock) {
            if (!RustCore.available) return boundPort
            if (boundPort > 0) {
                updateRustListener(activeProxy)
                return boundPort
            }
            boundPort = RustCore.callInt("proxy.configureListener", proxyListenerArgs(activeProxy))
            return boundPort
        }
    }

    fun stop() {
        synchronized(lock) {
            boundPort = 0
            if (RustCore.available) {
                runCatching { RustCore.callOrNull("proxy.stopListener", JSONObject()) }
            }
        }
    }

    private fun proxyListenerArgs(proxy: ProxyConfig): JSONObject = JSONObject()
        .put("enabled", proxy.isEnabled)
        .put("type", proxy.type.name)
        .put("host", proxy.host)
        .put("port", proxy.port)
        .put("username", proxy.username)
        .put("password", proxy.password)

    private fun updateRustListener(proxy: ProxyConfig) {
        if (!RustCore.available) return
        runCatching {
            RustCore.callOrNull("proxy.configureListener", proxyListenerArgs(proxy))
        }
    }


}
