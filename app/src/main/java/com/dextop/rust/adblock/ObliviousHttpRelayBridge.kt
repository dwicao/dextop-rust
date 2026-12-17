package com.dextop.rust.adblock

import com.dextop.rust.RustCore
import org.json.JSONObject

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

    @Volatile
    private var upstreamRelayUrl: String = ""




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
            if (!RustCore.available) return ""
            val useUpcall = upstreamConnector != null
            if (useUpcall) {
                runCatching { RustCore.nativeRegisterRelayExecutor(this) }
            }
            boundPort = RustCore.callInt(
                "relay.startListener",
                JSONObject()
                    .put("upstreamUrl", cleanUpstream)
                    .put("firefoxVersion", firefoxVersion)
                    .put("androidVersion", androidVersion)
                    .put("useUpcall", useUpcall)
            )
            return localRelayUri
        }
    }


    fun stop() {
        synchronized(lock) {
            upstreamRelayUrl = ""
            boundPort = 0
            if (RustCore.available) {
                runCatching { RustCore.callOrNull("relay.stopListener", JSONObject()) }
            }
        }
    }


}


    /**
     * Upcall target for the Rust relay listener when a connector is
     * injected (unit tests): forwards via [upstreamConnector] and returns
     * JSON with the response body base64-encoded.
     */
    fun forwardUpstreamBlockingJson(
        upstreamUrl: String,
        method: String,
        contentType: String,
        accept: String,
        userAgent: String,
        body: ByteArray
    ): String {
        val connector = upstreamConnector
            ?: return JSONObject().put("error", "no upstream connector").toString()
        val res = connector(upstreamUrl, method, contentType, accept, userAgent, body)
        return JSONObject()
            .put("statusCode", res.statusCode)
            .put("statusMessage", res.statusMessage)
            .put("contentType", res.contentType)
            .put("bodyB64", java.util.Base64.getEncoder().encodeToString(res.body))
            .toString()
    }
}
