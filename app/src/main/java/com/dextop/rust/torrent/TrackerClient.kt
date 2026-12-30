package com.dextop.rust.torrent

import com.dextop.rust.RustCore
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URI
import java.net.URL

data class AnnounceResult(
    val peers: List<InetSocketAddress>,
    val intervalSec: Int,
    val warning: String? = null
)

/**
 * BitTorrent tracker client: HTTP announce (BEP 3) and UDP announce (BEP 15).
 * IPv6 compact peer results are ignored in Phase 1.
 *
 * Wire formats (connect/announce packets, compact peers, HTTP query and
 * response parsing) live in Rust (`dextop-core::torrent`); socket transport
 * stays here in the shell.
 */
object TrackerClient {

    const val EVENT_NONE = 0
    const val EVENT_COMPLETED = 1
    const val EVENT_STARTED = 2
    const val EVENT_STOPPED = 3

    fun announce(
        trackerUrl: String,
        infoHash: ByteArray,
        peerId: ByteArray,
        listenPort: Int,
        uploaded: Long,
        downloaded: Long,
        left: Long,
        event: Int,
        timeoutMs: Int = 15_000
    ): AnnounceResult {
        val url = trackerUrl.trim()
        return if (url.startsWith("udp:", ignoreCase = true)) {
            announceUdp(url, infoHash, peerId, listenPort, uploaded, downloaded, left, event, timeoutMs)
        } else {
            announceHttp(url, infoHash, peerId, listenPort, uploaded, downloaded, left, event, timeoutMs)
        }
    }

    fun announceHttp(
        trackerUrl: String,
        infoHash: ByteArray,
        peerId: ByteArray,
        listenPort: Int,
        uploaded: Long,
        downloaded: Long,
        left: Long,
        event: Int,
        timeoutMs: Int
    ): AnnounceResult {
        check(RustCore.available) { "Rust core unavailable" }
        val query = runCatching {
            val args = JSONObject()
                .put("infoHashHex", infoHash.toHex())
                .put("peerIdHex", peerId.toHex())
                .put("listenPort", listenPort)
                .put("uploaded", uploaded)
                .put("downloaded", downloaded)
                .put("left", left)
                .put("event", event)
            RustCore.callBinaryJson("torrent.trackerHttpQuery", args)?.optString("query")
                ?: throw IllegalArgumentException("trackerHttpQuery failed")
        }.getOrElse { throw IllegalArgumentException(it.message) }
        val baseUrl = trackerUrl.substringBefore('#')
        val fullUrl = if (baseUrl.contains('?')) {
            "$baseUrl&${query.trimStart('?')}"
        } else {
            baseUrl + query
        }
        val body = RustCore.callBinaryOrNull(
            "http.fetchBytes",
            JSONObject()
                .put("url", fullUrl)
                .put("connectTimeoutMs", timeoutMs)
                .put("readTimeoutMs", timeoutMs)
                .put("maxRedirects", 4)
                .put("maxBytes", 1024 * 1024)
                .put("headers", JSONObject().put("User-Agent", "DextopTorrent/1.0"))
        ) ?: run {
            val connection = (URL(fullUrl).openConnection() as HttpURLConnection).apply {
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
                requestMethod = "GET"
                setRequestProperty("User-Agent", "DextopTorrent/1.0")
            }
            try {
                connection.inputStream.use { input ->
                    val out = java.io.ByteArrayOutputStream()
                    val buf = ByteArray(8 * 1024)
                    val maxBytes = 1024 * 1024
                    while (true) {
                        val remaining = maxBytes - out.size()
                        if (remaining <= 0) break
                        val n = input.read(buf, 0, minOf(buf.size, remaining))
                        if (n <= 0) break
                        out.write(buf, 0, n)
                    }
                    out.toByteArray()
                }
            } finally {
                connection.disconnect()
            }
        }
        val result = runCatching {
            RustCore.callBinaryJson("torrent.trackerParseHttpResponse", JSONObject(), body)
                ?: throw IllegalStateException("trackerParseHttpResponse failed")
        }.getOrElse { throw IllegalStateException(it.message) }
        return AnnounceResult(
            peers = result.peersToAddresses(),
            intervalSec = result.optInt("intervalSec"),
            warning = if (result.isNull("warning")) null else result.optString("warning")
        )
    }

    fun announceUdp(
        trackerUrl: String,
        infoHash: ByteArray,
        peerId: ByteArray,
        listenPort: Int,
        uploaded: Long,
        downloaded: Long,
        left: Long,
        event: Int,
        timeoutMs: Int
    ): AnnounceResult {
        val parsed = URI(trackerUrl)
        val host = parsed.host ?: throw IllegalArgumentException("Invalid UDP tracker URL: $trackerUrl")
        val port = parsed.port.takeIf { it > 0 } ?: 6969
        val address = InetAddress.getByName(host)
        DatagramSocket().use { socket ->
            socket.soTimeout = timeoutMs
            val transactionId = (Math.random() * Int.MAX_VALUE).toInt()
            val connectRequest = buildUdpConnectRequest(transactionId)
            socket.send(DatagramPacket(connectRequest, connectRequest.size, address, port))
            val connectBuffer = ByteArray(16)
            val connectPacket = DatagramPacket(connectBuffer, connectBuffer.size)
            socket.receive(connectPacket)
            val connectionId = parseUdpConnectResponse(
                connectBuffer.copyOf(connectPacket.length), transactionId
            )
            val key = (Math.random() * Int.MAX_VALUE).toInt()
            val announceRequest = buildUdpAnnounceRequest(
                connectionId = connectionId,
                transactionId = transactionId,
                infoHash = infoHash,
                peerId = peerId,
                downloaded = downloaded,
                left = left,
                uploaded = uploaded,
                event = event,
                ip = 0,
                key = key,
                listenPort = listenPort
            )
            socket.send(DatagramPacket(announceRequest, announceRequest.size, address, port))
            val responseBuffer = ByteArray(64 * 1024)
            val responsePacket = DatagramPacket(responseBuffer, responseBuffer.size)
            socket.receive(responsePacket)
            return parseUdpAnnounceResponse(
                responseBuffer.copyOf(responsePacket.length), transactionId
            )
        }
    }

    internal fun buildUdpConnectRequest(transactionId: Int): ByteArray {
        check(RustCore.available) { "Rust core unavailable" }
        return RustCore.callBinary(
            "torrent.trackerConnectRequest",
            JSONObject().put("transactionId", transactionId)
        )
    }

    internal fun parseUdpConnectResponse(data: ByteArray, expectedTransactionId: Int): Long {
        check(RustCore.available) { "Rust core unavailable" }
        val result = runCatching {
            val args = JSONObject().put("transactionId", expectedTransactionId)
            val bytes = RustCore.callBinary("torrent.trackerParseConnectResponse", args, data)
            JSONObject(String(bytes, Charsets.UTF_8))
        }.getOrElse { throw IllegalArgumentException(it.message) }
        return result.optLong("connectionId")
    }

    internal fun buildUdpAnnounceRequest(
        connectionId: Long,
        transactionId: Int,
        infoHash: ByteArray,
        peerId: ByteArray,
        downloaded: Long,
        left: Long,
        uploaded: Long,
        event: Int,
        ip: Int,
        key: Int,
        listenPort: Int
    ): ByteArray {
        check(RustCore.available) { "Rust core unavailable" }
        val result = runCatching {
            RustCore.callBinary(
                "torrent.trackerAnnounceRequest",
                JSONObject()
                    .put("connectionId", connectionId)
                    .put("transactionId", transactionId)
                    .put("infoHashHex", infoHash.toHex())
                    .put("peerIdHex", peerId.toHex())
                    .put("downloaded", downloaded)
                    .put("left", left)
                    .put("uploaded", uploaded)
                    .put("event", event)
                    .put("ip", ip)
                    .put("key", key)
                    .put("listenPort", listenPort)
            )
        }.getOrElse { throw IllegalArgumentException(it.message) }
        return result
    }

    internal fun parseUdpAnnounceResponse(data: ByteArray, expectedTransactionId: Int): AnnounceResult {
        check(RustCore.available) { "Rust core unavailable" }
        val result = runCatching {
            val args = JSONObject().put("transactionId", expectedTransactionId)
            val bytes = RustCore.callBinary("torrent.trackerParseAnnounceResponse", args, data)
            JSONObject(String(bytes, Charsets.UTF_8))
        }.getOrElse { throw IllegalArgumentException(it.message) }
        return AnnounceResult(
            peers = result.peersToAddresses(),
            intervalSec = result.optInt("intervalSec")
        )
    }

    internal fun parseCompactPeers(raw: ByteArray?): List<InetSocketAddress> {
        if (raw == null || raw.size < 6) return emptyList()
        check(RustCore.available) { "Rust core unavailable" }
        val bytes = RustCore.callBinary("torrent.trackerParseCompactPeers", JSONObject(), raw)
        val result = JSONObject(String(bytes, Charsets.UTF_8))
        return result.peersToAddresses()
    }

    private fun JSONObject.peersToAddresses(): List<InetSocketAddress> {
        val arr = optJSONArray("peers") ?: return emptyList()
        return List(arr.length()) { i ->
            val peer = arr.getJSONObject(i)
            InetSocketAddress(InetAddress.getByName(peer.optString("ip")), peer.optInt("port"))
        }
    }
}
