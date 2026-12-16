package com.dextop.rust.profiles

import com.dextop.rust.RustCore
import com.dextop.rust.adblock.GeckoPrefSpec
import com.dextop.rust.adblock.GeckoPrefValue
import com.dextop.rust.crash.WebDebugLogger
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URI
import java.util.Base64
import java.util.Locale
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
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
            val raw = "$username:$password".toByteArray(Charsets.UTF_8)
            val encoded = Base64.getEncoder().encodeToString(raw)
            return "Basic $encoded"
        }

        private fun rustBytes(method: String, args: JSONObject): ByteArray =
            Base64.getDecoder().decode(RustCore.callString(method, args, "bytes"))

        private fun rustNullableBytes(method: String, args: JSONObject): ByteArray? {
            val result = RustCore.call(method, args)
            if (result.isNull("bytes")) return null
            return Base64.getDecoder().decode(result.optString("bytes"))
        }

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
                if (RustCore.available) {
                    output.write(
                        rustBytes(
                            "proxy.socks5Greeting",
                            JSONObject().put("hasAuth", proxy.hasAuth)
                        )
                    )
                } else if (proxy.hasAuth) {
                    output.write(byteArrayOf(0x05, 0x02, 0x00, 0x02))
                } else {
                    output.write(byteArrayOf(0x05, 0x01, 0x00))
                }
                output.flush()

                val ver = input.read()
                val method = input.read()
                if (ver != 0x05) throw IOException("Upstream proxy is not SOCKS5 (ver=$ver)")
                when (method) {
                    0x00 -> Unit // No auth required
                    0x02 -> {
                        val authBuf = if (RustCore.available) {
                            rustNullableBytes(
                                "proxy.socks5Auth",
                                JSONObject()
                                    .put("username", proxy.username)
                                    .put("password", proxy.password)
                            ) ?: throw IOException("SOCKS5 credentials exceed 255 bytes")
                        } else {
                            val userBytes = proxy.username.toByteArray(Charsets.UTF_8)
                            val passBytes = proxy.password.toByteArray(Charsets.UTF_8)
                            if (userBytes.size > 255 || passBytes.size > 255) {
                                throw IOException("SOCKS5 credentials exceed 255 bytes")
                            }
                            val buf = ByteArray(3 + userBytes.size + passBytes.size)
                            buf[0] = 0x01
                            buf[1] = userBytes.size.toByte()
                            System.arraycopy(userBytes, 0, buf, 2, userBytes.size)
                            buf[2 + userBytes.size] = passBytes.size.toByte()
                            System.arraycopy(passBytes, 0, buf, 3 + userBytes.size, passBytes.size)
                            buf
                        }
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
                val req = if (RustCore.available) {
                    rustNullableBytes(
                        "proxy.socks5Connect",
                        JSONObject().put("host", targetHost).put("port", targetPort)
                    ) ?: throw IOException("Target hostname too long for SOCKS5")
                } else {
                    val hostBytes = targetHost.toByteArray(Charsets.US_ASCII)
                    if (hostBytes.size > 255) throw IOException("Target hostname too long for SOCKS5")
                    val buf = ByteArray(7 + hostBytes.size)
                    buf[0] = 0x05 // VER
                    buf[1] = 0x01 // CMD = CONNECT
                    buf[2] = 0x00 // RSV
                    buf[3] = 0x03 // ATYP = DOMAINNAME
                    buf[4] = hostBytes.size.toByte()
                    System.arraycopy(hostBytes, 0, buf, 5, hostBytes.size)
                    buf[5 + hostBytes.size] = ((targetPort ushr 8) and 0xFF).toByte()
                    buf[6 + hostBytes.size] = (targetPort and 0xFF).toByte()
                    buf
                }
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
                val outBytes = if (RustCore.available) {
                    rustBytes(
                        "proxy.socks4aRequest",
                        JSONObject()
                            .put("host", targetHost)
                            .put("port", targetPort)
                            .put("username", proxy.username)
                    )
                } else {
                    val userBytes = proxy.username.toByteArray(Charsets.UTF_8)
                    val hostBytes = targetHost.toByteArray(Charsets.US_ASCII)
                    val out = ByteArrayOutputStream(10 + userBytes.size + hostBytes.size)
                    out.write(0x04) // VN
                    out.write(0x01) // CD = CONNECT
                    out.write((targetPort ushr 8) and 0xFF)
                    out.write(targetPort and 0xFF)
                    // 0.0.0.1 signals SOCKS4a remote DNS resolution
                    out.write(byteArrayOf(0x00, 0x00, 0x00, 0x01))
                    out.write(userBytes)
                    out.write(0x00)
                    out.write(hostBytes)
                    out.write(0x00)
                    out.toByteArray()
                }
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
                val reqBytes = if (RustCore.available) {
                    rustBytes(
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
                } else {
                    val authority = formatAuthority(targetHost, targetPort)
                    val reqText = buildString {
                        append("CONNECT ").append(authority).append(" HTTP/1.1\r\n")
                        append("Host: ").append(authority).append("\r\n")
                        append("Proxy-Connection: keep-alive\r\n")
                        if (proxy.hasAuth) {
                            append("Proxy-Authorization: ")
                                .append(buildBasicProxyAuthHeader(proxy.username, proxy.password))
                                .append("\r\n")
                        }
                        append("\r\n")
                    }
                    reqText.toByteArray(Charsets.US_ASCII)
                }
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
            if (!proxy.isEnabled || localBridgePort !in 1..65535) {
                return listOf(
                    GeckoPrefSpec("network.proxy.type", GeckoPrefValue.IntVal(0)),
                    GeckoPrefSpec("network.proxy.http", null),
                    GeckoPrefSpec("network.proxy.http_port", null),
                    GeckoPrefSpec("network.proxy.ssl", null),
                    GeckoPrefSpec("network.proxy.ssl_port", null),
                    GeckoPrefSpec("network.proxy.socks", null),
                    GeckoPrefSpec("network.proxy.socks_port", null),
                    GeckoPrefSpec("network.proxy.socks_version", null),
                    GeckoPrefSpec("network.proxy.socks_remote_dns", null),
                    GeckoPrefSpec("network.proxy.share_proxy_settings", null),
                    GeckoPrefSpec("network.proxy.no_proxies_on", null),
                    GeckoPrefSpec("network.http.http3.enable", null),
                    GeckoPrefSpec("network.http.http3.enabled", null),
                    GeckoPrefSpec("network.dns.disablePrefetch", null),
                    GeckoPrefSpec("network.prefetch-next", null)
                )
            }

            val prefs = mutableListOf<GeckoPrefSpec>()
            prefs += GeckoPrefSpec("network.proxy.type", GeckoPrefValue.IntVal(1))
            prefs += GeckoPrefSpec("network.proxy.no_proxies_on", GeckoPrefValue.Str("localhost, 127.0.0.1"))
            prefs += GeckoPrefSpec("network.proxy.allow_hijacking_localhost", GeckoPrefValue.Bool(false))
            prefs += GeckoPrefSpec("network.proxy.share_proxy_settings", GeckoPrefValue.Bool(false))

            if (proxy.type.isSocks) {
                prefs += GeckoPrefSpec("network.proxy.socks", GeckoPrefValue.Str("127.0.0.1"))
                prefs += GeckoPrefSpec("network.proxy.socks_port", GeckoPrefValue.IntVal(localBridgePort))
                prefs += GeckoPrefSpec("network.proxy.socks_version", GeckoPrefValue.IntVal(5))
                prefs += GeckoPrefSpec("network.proxy.socks_remote_dns", GeckoPrefValue.Bool(true))
                prefs += GeckoPrefSpec("network.proxy.http", GeckoPrefValue.Str(""))
                prefs += GeckoPrefSpec("network.proxy.http_port", GeckoPrefValue.IntVal(0))
                prefs += GeckoPrefSpec("network.proxy.ssl", GeckoPrefValue.Str(""))
                prefs += GeckoPrefSpec("network.proxy.ssl_port", GeckoPrefValue.IntVal(0))
            } else {
                prefs += GeckoPrefSpec("network.proxy.http", GeckoPrefValue.Str("127.0.0.1"))
                prefs += GeckoPrefSpec("network.proxy.http_port", GeckoPrefValue.IntVal(localBridgePort))
                prefs += GeckoPrefSpec("network.proxy.ssl", GeckoPrefValue.Str("127.0.0.1"))
                prefs += GeckoPrefSpec("network.proxy.ssl_port", GeckoPrefValue.IntVal(localBridgePort))
                prefs += GeckoPrefSpec("network.proxy.socks", GeckoPrefValue.Str(""))
                prefs += GeckoPrefSpec("network.proxy.socks_port", GeckoPrefValue.IntVal(0))
                prefs += GeckoPrefSpec("network.proxy.socks_remote_dns", GeckoPrefValue.Bool(true))
            }

            // Anti-leak hardening while proxied: block QUIC/UDP bypass, disable DoH/TRR bypass, disable DNS prefetch
            prefs += GeckoPrefSpec("network.http.http3.enable", GeckoPrefValue.Bool(false))
            prefs += GeckoPrefSpec("network.http.http3.enabled", GeckoPrefValue.Bool(false))
            prefs += GeckoPrefSpec("network.trr.mode", GeckoPrefValue.IntVal(0))
            prefs += GeckoPrefSpec("network.trr.use_ohttp", GeckoPrefValue.Bool(false))
            prefs += GeckoPrefSpec("network.dns.disablePrefetch", GeckoPrefValue.Bool(true))
            prefs += GeckoPrefSpec("network.prefetch-next", GeckoPrefValue.Bool(false))
            return prefs
        }

        private fun formatAuthority(host: String, port: Int): String {
            if (RustCore.available) {
                return RustCore.callString(
                    "proxy.formatAuthority",
                    JSONObject().put("host", host).put("port", port),
                    "result"
                )
            }
            return if (host.contains(':') && !host.startsWith("[")) "[$host]:$port" else "$host:$port"
        }

        private fun isNumericIpLiteral(host: String): Boolean {
            if (RustCore.available) {
                return RustCore.callBool(
                    "proxy.isNumericIpLiteral",
                    JSONObject().put("host", host)
                )
            }
            val clean = host.removePrefix("[").removeSuffix("]")
            if (clean.contains(':')) return true
            return clean.all { it in '0'..'9' || it == '.' }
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
    private val threadCounter = AtomicInteger(1)

    @Volatile
    private var activeProxy: ProxyConfig = ProxyConfig()

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var acceptThread: Thread? = null

    @Volatile
    private var executor: ThreadPoolExecutor? = null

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
            return boundPort
        }
        return ensureStarted()
    }

    fun ensureStarted(): Int {
        synchronized(lock) {
            val existing = serverSocket
            if (existing != null && !existing.isClosed && boundPort > 0) {
                return boundPort
            }
            val pool = ThreadPoolExecutor(
                4,
                192,
                60L,
                TimeUnit.SECONDS,
                SynchronousQueue(),
                ThreadFactory { r ->
                    Thread(r, "dextop-proxy-${threadCounter.getAndIncrement()}").apply {
                        isDaemon = true
                    }
                },
                ThreadPoolExecutor.CallerRunsPolicy()
            )
            val ss = ServerSocket(0, 64, InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)))
            ss.reuseAddress = true
            boundPort = ss.localPort
            serverSocket = ss
            executor = pool

            val listener = Thread({
                while (!ss.isClosed) {
                    val client = try {
                        ss.accept()
                    } catch (_: Throwable) {
                        break
                    }
                    try {
                        pool.execute { handleClient(client) }
                    } catch (_: Throwable) {
                        runCatching { client.close() }
                    }
                }
            }, "dextop-proxy-accept")
            listener.isDaemon = true
            acceptThread = listener
            listener.start()
            return boundPort
        }
    }

    fun stop() {
        synchronized(lock) {
            boundPort = 0
            runCatching { serverSocket?.close() }
            serverSocket = null
            acceptThread?.interrupt()
            acceptThread = null
            executor?.shutdownNow()
            executor = null
        }
    }

    private fun handleClient(client: Socket) {
        try {
            client.tcpNoDelay = true
            client.soTimeout = CLIENT_HANDSHAKE_TIMEOUT_MS
            val input = BufferedInputStream(client.getInputStream(), BUFFER_SIZE)
            val output = client.getOutputStream()

            val upstreamCfg = activeProxy
            if (!upstreamCfg.isEnabled) {
                // Fail-closed: never silently fall back to direct traffic
                return
            }

            input.mark(1)
            val firstByte = input.read()
            if (firstByte == -1) return
            input.reset()

            if (firstByte == 0x05) {
                handleSocks5Client(client, input, output, upstreamCfg)
            } else {
                handleHttpProxyClient(client, input, output, upstreamCfg)
            }
        } catch (_: SocketTimeoutException) {
            // Normal idle timeout
        } catch (err: Throwable) {
            WebDebugLogger.log("PROXY", "Bridge client error: ${err.message}")
        } finally {
            runCatching { client.close() }
        }
    }

    private fun handleSocks5Client(
        client: Socket,
        input: BufferedInputStream,
        output: OutputStream,
        upstreamCfg: ProxyConfig
    ) {
        val ver = input.read()
        val nMethods = input.read()
        if (ver != 0x05 || nMethods <= 0) return
        readExact(input, nMethods)
        // Loopback accepts no-auth from local GeckoView
        output.write(byteArrayOf(0x05, 0x00))
        output.flush()

        val reqHdr = readExact(input, 4)
        if (reqHdr[0].toInt() != 0x05) return
        val cmd = reqHdr[1].toInt() and 0xFF
        val atyp = reqHdr[3].toInt() and 0xFF
        if (cmd != 0x01) {
            output.write(byteArrayOf(0x05, 0x07, 0x00, 0x01, 0, 0, 0, 0, 0, 0))
            output.flush()
            return
        }

        val targetHost = when (atyp) {
            0x01 -> {
                val b = readExact(input, 4)
                InetAddress.getByAddress(b).hostAddress.orEmpty()
            }
            0x03 -> {
                val len = input.read()
                if (len <= 0) return
                String(readExact(input, len), Charsets.US_ASCII)
            }
            0x04 -> {
                val b = readExact(input, 16)
                InetAddress.getByAddress(b).hostAddress.orEmpty()
            }
            else -> {
                output.write(byteArrayOf(0x05, 0x08, 0x00, 0x01, 0, 0, 0, 0, 0, 0))
                output.flush()
                return
            }
        }
        val portBytes = readExact(input, 2)
        val targetPort = ((portBytes[0].toInt() and 0xFF) shl 8) or (portBytes[1].toInt() and 0xFF)

        val upstream = try {
            openProxiedSocket(targetHost, targetPort, upstreamCfg, DEFAULT_CONNECT_TIMEOUT_MS)
        } catch (err: Throwable) {
            WebDebugLogger.log("PROXY", "SOCKS5 upstream failed for $targetHost:$targetPort: ${err.message}")
            output.write(byteArrayOf(0x05, 0x05, 0x00, 0x01, 0, 0, 0, 0, 0, 0))
            output.flush()
            return
        }

        try {
            output.write(byteArrayOf(0x05, 0x00, 0x00, 0x01, 0, 0, 0, 0, 0, 0))
            output.flush()
            spliceBidirectional(client, input, output, upstream)
        } finally {
            runCatching { upstream.close() }
        }
    }

    private fun handleHttpProxyClient(
        client: Socket,
        input: BufferedInputStream,
        output: OutputStream,
        upstreamCfg: ProxyConfig
    ) {
        val requestLine = readAsciiLine(input) ?: return
        val parts = requestLine.split(' ')
        if (parts.size < 3) {
            writeHttpError(output, 400, "Bad Request")
            return
        }
        val method = parts[0].uppercase(Locale.ROOT)
        val target = parts[1]
        val httpVersion = parts[2]

        val headers = mutableListOf<Pair<String, String>>()
        while (true) {
            val line = readAsciiLine(input) ?: return
            if (line.isEmpty()) break
            val colon = line.indexOf(':')
            if (colon > 0) {
                headers += line.substring(0, colon).trim() to line.substring(colon + 1).trim()
            }
        }

        if (method == "CONNECT") {
            val (targetHost, targetPort) = parseConnectTarget(target) ?: run {
                writeHttpError(output, 400, "Bad Request")
                return
            }
            val upstream = try {
                openProxiedSocket(targetHost, targetPort, upstreamCfg, DEFAULT_CONNECT_TIMEOUT_MS)
            } catch (err: Throwable) {
                WebDebugLogger.log("PROXY", "CONNECT upstream failed for $targetHost:$targetPort: ${err.message}")
                writeHttpError(output, 502, "Bad Gateway")
                return
            }
            try {
                output.write("HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray(Charsets.US_ASCII))
                output.flush()
                spliceBidirectional(client, input, output, upstream)
            } finally {
                runCatching { upstream.close() }
            }
            return
        }

        // Plain HTTP proxy request (e.g., GET http://example.com/path HTTP/1.1)
        if (upstreamCfg.type == ProxyType.HTTP || upstreamCfg.type == ProxyType.HTTPS) {
            val upstream = try {
                connectRawUpstream(
                    proxy = upstreamCfg,
                    useTls = upstreamCfg.type == ProxyType.HTTPS,
                    connectTimeoutMs = DEFAULT_CONNECT_TIMEOUT_MS
                )
            } catch (err: Throwable) {
                WebDebugLogger.log("PROXY", "HTTP upstream failed: ${err.message}")
                writeHttpError(output, 502, "Bad Gateway")
                return
            }
            try {
                val upOut = upstream.getOutputStream()
                val reqBuilder = StringBuilder()
                reqBuilder.append(requestLine).append("\r\n")
                for ((k, v) in headers) {
                    if (k.equals("Proxy-Authorization", ignoreCase = true)) continue
                    reqBuilder.append(k).append(": ").append(v).append("\r\n")
                }
                if (upstreamCfg.hasAuth) {
                    reqBuilder.append("Proxy-Authorization: ")
                        .append(buildBasicProxyAuthHeader(upstreamCfg.username, upstreamCfg.password))
                        .append("\r\n")
                }
                reqBuilder.append("\r\n")
                upOut.write(reqBuilder.toString().toByteArray(Charsets.US_ASCII))
                upOut.flush()
                spliceBidirectional(client, input, output, upstream)
            } finally {
                runCatching { upstream.close() }
            }
        } else {
            // Plain HTTP request forwarded through upstream SOCKS5/SOCKS4a
            val parsedUri = runCatching { URI(target) }.getOrNull()
            val targetHost = parsedUri?.host?.takeIf { it.isNotBlank() }
                ?: headers.firstOrNull { it.first.equals("Host", ignoreCase = true) }
                    ?.second?.substringBefore(':')
                ?: run {
                    writeHttpError(output, 400, "Bad Request")
                    return
                }
            val targetPort = parsedUri?.port?.takeIf { it > 0 }
                ?: headers.firstOrNull { it.first.equals("Host", ignoreCase = true) }
                    ?.second?.substringAfter(':', "")?.toIntOrNull()?.takeIf { it in 1..65535 }
                ?: 80
            val originPath = buildString {
                val p = parsedUri?.rawPath.orEmpty()
                append(if (p.isEmpty()) "/" else p)
                val q = parsedUri?.rawQuery
                if (!q.isNullOrEmpty()) append('?').append(q)
            }
            val upstream = try {
                openProxiedSocket(targetHost, targetPort, upstreamCfg, DEFAULT_CONNECT_TIMEOUT_MS)
            } catch (err: Throwable) {
                WebDebugLogger.log("PROXY", "SOCKS HTTP upstream failed for $targetHost:$targetPort: ${err.message}")
                writeHttpError(output, 502, "Bad Gateway")
                return
            }
            try {
                val upOut = upstream.getOutputStream()
                val reqBuilder = StringBuilder()
                reqBuilder.append(method).append(' ').append(originPath).append(' ').append(httpVersion).append("\r\n")
                var hasHost = false
                for ((k, v) in headers) {
                    if (k.equals("Proxy-Connection", ignoreCase = true) ||
                        k.equals("Proxy-Authorization", ignoreCase = true)
                    ) continue
                    if (k.equals("Host", ignoreCase = true)) hasHost = true
                    reqBuilder.append(k).append(": ").append(v).append("\r\n")
                }
                if (!hasHost) {
                    reqBuilder.append("Host: ").append(targetHost)
                    if (targetPort != 80) reqBuilder.append(':').append(targetPort)
                    reqBuilder.append("\r\n")
                }
                reqBuilder.append("\r\n")
                upOut.write(reqBuilder.toString().toByteArray(Charsets.US_ASCII))
                upOut.flush()
                spliceBidirectional(client, input, output, upstream)
            } finally {
                runCatching { upstream.close() }
            }
        }
    }

    private fun parseConnectTarget(raw: String): Pair<String, Int>? {
        val clean = raw.trim()
        if (clean.startsWith("[")) {
            val closeIdx = clean.indexOf(']')
            if (closeIdx <= 1) return null
            val host = clean.substring(1, closeIdx)
            val port = clean.substring(closeIdx + 1).removePrefix(":").toIntOrNull() ?: 443
            return if (port in 1..65535) host to port else null
        }
        val colon = clean.lastIndexOf(':')
        if (colon <= 0) return clean to 443
        val host = clean.substring(0, colon)
        val port = clean.substring(colon + 1).toIntOrNull() ?: return null
        return if (host.isNotBlank() && port in 1..65535) host to port else null
    }

    private fun writeHttpError(output: OutputStream, code: Int, reason: String) {
        val body = "$code $reason\n"
        val response = "HTTP/1.1 $code $reason\r\n" +
            "Content-Type: text/plain\r\n" +
            "Content-Length: ${body.length}\r\n" +
            "Connection: close\r\n\r\n$body"
        runCatching {
            output.write(response.toByteArray(Charsets.US_ASCII))
            output.flush()
        }
    }

    private fun spliceBidirectional(
        client: Socket,
        clientIn: InputStream,
        clientOut: OutputStream,
        upstream: Socket
    ) {
        client.soTimeout = RELAY_IDLE_TIMEOUT_MS
        upstream.soTimeout = RELAY_IDLE_TIMEOUT_MS
        val upIn = upstream.getInputStream()
        val upOut = upstream.getOutputStream()

        val pool = executor
        val downstreamTask = Runnable {
            try {
                copyStream(upIn, clientOut)
                runCatching { client.shutdownOutput() }
            } catch (_: Throwable) {
                runCatching { client.close() }
                runCatching { upstream.close() }
            }
        }
        val downstreamFuture = if (pool != null && !pool.isShutdown) {
            runCatching { pool.submit(downstreamTask) }.getOrNull()
        } else null
        val fallbackThread = if (downstreamFuture == null) {
            Thread(downstreamTask, "dextop-proxy-pump").apply {
                isDaemon = true
                start()
            }
        } else null

        try {
            copyStream(clientIn, upOut)
            runCatching { upstream.shutdownOutput() }
        } catch (_: Throwable) {
            runCatching { upstream.close() }
            runCatching { client.close() }
        }

        if (downstreamFuture != null) {
            runCatching { downstreamFuture.get(5, TimeUnit.SECONDS) }
        } else {
            runCatching { fallbackThread?.join(5_000L) }
        }
    }

    private fun copyStream(source: InputStream, dest: OutputStream) {
        val buf = ByteArray(BUFFER_SIZE)
        while (true) {
            val read = source.read(buf)
            if (read == -1) break
            dest.write(buf, 0, read)
            dest.flush()
        }
    }
}
