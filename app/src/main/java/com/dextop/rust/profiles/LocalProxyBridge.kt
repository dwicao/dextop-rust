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
         * Builds native Gecko C++ proxy and leak-prevention preferences for [proxy].
         * All proxy socket tunneling and leak-prevention rules live in Rust (`proxy_listener.rs`).
         */
        fun buildProxyGeckoPrefs(proxy: ProxyConfig, localBridgePort: Int): List<GeckoPrefSpec> {
            if (!RustCore.available) return emptyList()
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
        synchronized(lock) {
            activeProxy = proxy
            if (!proxy.isEnabled) {
                boundPort = 0
                updateRustListener(proxy)
                return 0
            }
            if (!RustCore.available) return boundPort
            if (boundPort > 0) {
                updateRustListener(proxy)
                return boundPort
            }
            boundPort = RustCore.callInt("proxy.configureListener", proxyListenerArgs(proxy))
            return boundPort
        }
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
