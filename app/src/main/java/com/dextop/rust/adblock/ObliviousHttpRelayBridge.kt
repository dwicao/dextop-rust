package com.dextop.rust.adblock

import com.dextop.rust.RustCore
import com.dextop.rust.crash.WebDebugLogger
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URL
import java.util.Locale
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Local loopback HTTP-to-HTTPS forwarder for Oblivious HTTP (DoOH) DNS lookups.
 *
 * Why this exists:
 * Gecko's TRRServiceChannel inherits global `general.useragent.override` (Desktop Linux/Win/macOS
 * when Desktop Mode is active), whereas public OHTTP relays such as `dooh.waterfox.net` reject
 * desktop User-Agent headers with HTTP 401. Routing Gecko's already HPKE-encrypted
 * `message/ohttp-req` payloads via `http://127.0.0.1:<port>/` lets Dextop forward opaque
 * ciphertext to the upstream HTTPS relay with an Android Firefox User-Agent while requiring
 * zero DNS lookup to reach the loopback relay in Strict (`TRR_MODE_ONLY`) mode.
 */
class ObliviousHttpRelayBridge(
    private val firefoxVersion: String = "161.0",
    private val androidVersion: String = "16",
    private val upstreamConnector: ((upstreamUrl: String, method: String, contentType: String, accept: String, userAgent: String, body: ByteArray) -> UpstreamResponse)? = null
) {

    data class UpstreamResponse(
        val statusCode: Int,
        val statusMessage: String,
        val contentType: String,
        val body: ByteArray
    )

    companion object {
        private const val MAX_HEADER_LINE_BYTES = 16_384
        private const val MAX_BODY_BYTES = 65_536
        private const val SOCKET_TIMEOUT_MS = 30_000
        private const val CONNECT_TIMEOUT_MS = 8_000
        private const val READ_TIMEOUT_MS = 8_000

        fun buildRelayUserAgent(firefoxVersion: String, androidVersion: String): String {
            if (RustCore.available) {
                return RustCore.callString(
                    "relay.userAgent",
                    JSONObject()
                        .put("firefoxVersion", firefoxVersion)
                        .put("androidVersion", androidVersion),
                    "result"
                )
            }
            val cleanAndroid = androidVersion.trim().ifEmpty { "16" }
            val cleanFf = firefoxVersion.trim().ifEmpty { "161.0" }
            return "Mozilla/5.0 (Android $cleanAndroid; Mobile; rv:$cleanFf) Gecko/$cleanFf Firefox/$cleanFf"
        }
    }

    private val lock = Any()
    private val threadCounter = AtomicInteger(1)

    @Volatile
    private var upstreamRelayUrl: String = ""

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var acceptThread: Thread? = null

    @Volatile
    private var executor: ThreadPoolExecutor? = null

    @Volatile
    var boundPort: Int = 0
        private set

    val localRelayUri: String
        get() {
            val port = boundPort
            return if (port > 0) "http://127.0.0.1:$port/" else ""
        }

    fun ensureStarted(upstreamUrl: String): String {
        val cleanUpstream = upstreamUrl.trim()
        if (cleanUpstream.isEmpty()) {
            stop()
            return ""
        }
        synchronized(lock) {
            upstreamRelayUrl = cleanUpstream
            val existing = serverSocket
            if (existing != null && !existing.isClosed && boundPort > 0) {
                return localRelayUri
            }

            // SynchronousQueue spawns worker threads immediately without queueing behind idle keep-alive sockets.
            val pool = ThreadPoolExecutor(
                4,
                64,
                60L,
                TimeUnit.SECONDS,
                SynchronousQueue(),
                ThreadFactory { r ->
                    Thread(r, "dextop-ohttp-relay-${threadCounter.getAndIncrement()}").apply {
                        isDaemon = true
                    }
                },
                ThreadPoolExecutor.CallerRunsPolicy()
            )

            val ss = ServerSocket(0, 32, InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)))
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
            }, "dextop-ohttp-accept")
            listener.isDaemon = true
            acceptThread = listener
            listener.start()
            warmUpstreamConnection(pool, cleanUpstream)

            return localRelayUri
        }
    }

    private fun warmUpstreamConnection(pool: ThreadPoolExecutor, upstreamUrl: String) {
        if (upstreamConnector != null || !upstreamUrl.startsWith("https://", ignoreCase = true)) {
            return
        }
        runCatching {
            pool.execute {
                var conn: HttpURLConnection? = null
                try {
                    conn = (URL(upstreamUrl).openConnection() as HttpURLConnection).apply {
                        requestMethod = "HEAD"
                        useCaches = false
                        instanceFollowRedirects = false
                        connectTimeout = CONNECT_TIMEOUT_MS
                        readTimeout = READ_TIMEOUT_MS
                        setRequestProperty("User-Agent", buildRelayUserAgent(firefoxVersion, androidVersion))
                    }
                    val code = conn.responseCode
                    val stream = if (code >= 400) conn.errorStream else conn.inputStream
                    stream?.use { it.readBytes() }
                } catch (_: Throwable) {
                    runCatching { conn?.disconnect() }
                }
            }
        }
    }

    fun stop() {
        synchronized(lock) {
            upstreamRelayUrl = ""
            boundPort = 0
            runCatching { serverSocket?.close() }
            serverSocket = null
            acceptThread?.interrupt()
            acceptThread = null
            executor?.shutdownNow()
            executor = null
        }
    }

    private fun handleClient(socket: Socket) {
        try {
            socket.soTimeout = SOCKET_TIMEOUT_MS
            socket.tcpNoDelay = true
            val input = BufferedInputStream(socket.getInputStream(), 8192)
            val output = socket.getOutputStream()

            while (!socket.isClosed) {
                val requestLine = readAsciiLine(input) ?: break
                if (requestLine.isEmpty()) continue

                val parts = requestLine.split(' ')
                if (parts.size < 2) {
                    writeSimpleResponse(output, 400, "Bad Request", "text/plain", ByteArray(0), close = true)
                    break
                }
                val headerLines = mutableListOf<String>()
                while (true) {
                    val line = readAsciiLine(input) ?: throw EOFException("Unexpected EOF in headers")
                    if (line.isEmpty()) break
                    headerLines += line
                }

                var method = parts[0].uppercase(Locale.ROOT)
                var isChunked = false
                var contentLength = 0
                var closeAfter = false
                var contentTypeHeader: String? = null
                var acceptHeader: String? = null
                var parsedByRust = false
                if (RustCore.available) {
                    val lines = JSONArray().apply { headerLines.forEach { put(it) } }
                    val args = JSONObject().apply {
                        put("requestLine", requestLine)
                        put("headerLines", lines)
                    }
                    val result = RustCore.callOrNull("relay.parseHead", args)
                    if (result != null && result.optBoolean("partsOk")) {
                        parsedByRust = true
                        method = result.optString("method")
                        isChunked = result.optBoolean("isChunked")
                        contentLength = result.optInt("contentLength")
                        closeAfter = result.optBoolean("closeAfter")
                        contentTypeHeader = if (result.has("contentType") && !result.isNull("contentType")) {
                            result.optString("contentType")
                        } else {
                            null
                        }
                        acceptHeader = if (result.has("accept") && !result.isNull("accept")) {
                            result.optString("accept")
                        } else {
                            null
                        }
                    }
                }
                if (!parsedByRust) {
                    writeSimpleResponse(output, 400, "Bad Request", "text/plain", ByteArray(0), close = true)
                    break
                }
                val body = when {
                    isChunked -> readChunkedBody(input)
                    contentLength > 0 -> readExactBytes(input, contentLength)
                    else -> ByteArray(0)
                }

                if (method != "POST") {
                    writeSimpleResponse(output, 405, "Method Not Allowed", "text/plain", ByteArray(0), close = true)
                    break
                }

                val targetUpstream = upstreamRelayUrl
                if (targetUpstream.isEmpty()) {
                    writeSimpleResponse(output, 503, "Service Unavailable", "text/plain", ByteArray(0), close = true)
                    break
                }

                val contentType = contentTypeHeader ?: "message/ohttp-req"
                val accept = acceptHeader ?: "message/ohttp-res"
                val relayUa = buildRelayUserAgent(firefoxVersion, androidVersion)

                val res = try {
                    forwardUpstream(
                        upstreamUrl = targetUpstream,
                        method = method,
                        contentType = contentType,
                        accept = accept,
                        userAgent = relayUa,
                        body = body
                    )
                } catch (err: Throwable) {
                    WebDebugLogger.log("OHTTP_DNS", "Upstream relay error ($targetUpstream): ${err.message}")
                    writeSimpleResponse(output, 502, "Bad Gateway", "text/plain", ByteArray(0), close = true)
                    break
                }

                if (res.statusCode >= 400) {
                    WebDebugLogger.log("OHTTP_DNS", "Upstream relay returned HTTP ${res.statusCode} from $targetUpstream")
                }

                writeSimpleResponse(
                    output = output,
                    statusCode = res.statusCode,
                    reason = res.statusMessage,
                    contentType = res.contentType,
                    body = res.body,
                    close = closeAfter
                )
                if (closeAfter) break
            }
        } catch (_: SocketTimeoutException) {
            // Normal idle timeout on persistent connection
        } catch (_: Throwable) {
            // Connection closed or aborted by client
        } finally {
            runCatching { socket.close() }
        }
    }

    private fun forwardUpstream(
        upstreamUrl: String,
        method: String,
        contentType: String,
        accept: String,
        userAgent: String,
        body: ByteArray
    ): UpstreamResponse {
        upstreamConnector?.let { connector ->
            return connector(upstreamUrl, method, contentType, accept, userAgent, body)
        }

        val conn = (URL(upstreamUrl).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            doOutput = true
            doInput = true
            useCaches = false
            instanceFollowRedirects = false
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            setFixedLengthStreamingMode(body.size)
            setRequestProperty("Content-Type", contentType)
            setRequestProperty("Accept", accept)
            setRequestProperty("User-Agent", userAgent)
        }
        return try {
            conn.outputStream.use { os ->
                os.write(body)
                os.flush()
            }
            val code = conn.responseCode
            val msg = conn.responseMessage ?: if (code == 200) "OK" else "Error"
            val ct = conn.contentType ?: "message/ohttp-res"
            val stream = if (code >= 400) conn.errorStream else conn.inputStream
            val bytes = stream?.use { it.readBytes() } ?: ByteArray(0)
            // Intentionally avoid conn.disconnect() on clean completion so HttpURLConnection keeps the TLS socket pooled.
            UpstreamResponse(code, msg, ct, bytes)
        } catch (err: Throwable) {
            runCatching { conn.disconnect() }
            throw err
        }
    }

    private fun writeSimpleResponse(
        output: java.io.OutputStream,
        statusCode: Int,
        reason: String,
        contentType: String,
        body: ByteArray,
        close: Boolean
    ) {
        val headerText = if (RustCore.available) {
            val args = JSONObject().apply {
                put("status", statusCode)
                put("reason", reason)
                put("contentType", contentType)
                put("bodyLength", body.size)
                put("close", close)
            }
            val result = RustCore.callOrNull("relay.simpleResponseHead", args)
            result?.optString("result") ?: ""
        } else {
            ""
        }
        val effectiveHead = headerText.ifEmpty {
            "HTTP/1.1 $statusCode $reason\r\nContent-Type: $contentType\r\n" +
                "Content-Length: ${body.size}\r\nConnection: close\r\n\r\n"
        }
        output.write(effectiveHead.toByteArray(Charsets.US_ASCII))
        if (body.isNotEmpty()) {
            output.write(body)
        }
        output.flush()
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
                throw IllegalStateException("Header line exceeds limit")
            }
            out.write(b)
            prev = b
        }
    }

    private fun readExactBytes(input: InputStream, length: Int): ByteArray {
        if (length > MAX_BODY_BYTES) {
            throw IllegalStateException("Request body exceeds $MAX_BODY_BYTES bytes")
        }
        val buf = ByteArray(length)
        var offset = 0
        while (offset < length) {
            val read = input.read(buf, offset, length - offset)
            if (read == -1) throw EOFException("Truncated request body")
            offset += read
        }
        return buf
    }

    private fun readChunkedBody(input: InputStream): ByteArray {
        val out = ByteArrayOutputStream()
        while (true) {
            val sizeLine = readAsciiLine(input) ?: throw EOFException("Truncated chunk header")
            val hex = sizeLine.substringBefore(';').trim()
            val chunkSize = hex.toInt(16)
            if (chunkSize == 0) {
                while (true) {
                    val trailer = readAsciiLine(input) ?: break
                    if (trailer.isEmpty()) break
                }
                break
            }
            if (out.size() + chunkSize > MAX_BODY_BYTES) {
                throw IllegalStateException("Chunked body exceeds $MAX_BODY_BYTES bytes")
            }
            val chunk = readExactBytes(input, chunkSize)
            out.write(chunk)
            readAsciiLine(input) // CRLF after chunk
        }
        return out.toByteArray()
    }
}
