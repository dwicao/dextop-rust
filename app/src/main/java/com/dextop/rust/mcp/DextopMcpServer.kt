package com.dextop.rust.mcp

import android.content.Context
import android.content.SharedPreferences
import com.dextop.rust.BuildConfig
import com.dextop.rust.RustCore
import com.dextop.rust.crash.WebDebugLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

data class McpServerState(
    val enabled: Boolean = true,
    val running: Boolean = false,
    val port: Int = DextopMcpServer.DEFAULT_PORT,
    val requireAuth: Boolean = true,
    val keepAliveBackground: Boolean = false,
    val authToken: String = ""
) {
    val endpointUrl: String get() = "http://127.0.0.1:$port/mcp"
}

/**
 * Loopback Streamable HTTP (JSON-RPC 2.0) MCP server 100% compatible with Antigravity Go's
 * `McpHttpClient` and `~/.config/mcp/mcp_config.json` (`type: "http"`, `serverUrl`, `Mcp-Session-Id`).
 */
class DextopMcpServer(
    context: Context,
    private val toolExecutor: suspend (name: String, args: JSONObject) -> ToolExecutionResult
) {

    private var serverJob = SupervisorJob()
    @Volatile
    private var serverScope = CoroutineScope(serverJob + Dispatchers.IO)

    data class ToolExecutionResult(
        val content: JSONArray,
        val isError: Boolean = false
    ) {
        companion object {
            fun text(value: String, isError: Boolean = false): ToolExecutionResult {
                val arr = JSONArray().put(
                    JSONObject()
                        .put("type", "text")
                        .put("text", value)
                )
                return ToolExecutionResult(arr, isError)
            }

            fun json(obj: JSONObject, isError: Boolean = false): ToolExecutionResult =
                text(obj.toString(2), isError)
        }
    }

    companion object {
        const val DEFAULT_PORT = 38901
        private const val MAX_BODY_BYTES = 1_048_576
        private const val MAX_HEADER_LINE_BYTES = 16_384
        private const val PREFS_NAME = "dextop_mcp_prefs"
        private const val KEY_ENABLED = "mcp_enabled"
        private const val KEY_REQUIRE_AUTH = "mcp_require_auth"
        private const val KEY_KEEP_ALIVE = "mcp_keep_alive"
        private const val KEY_AUTH_TOKEN = "mcp_auth_token"

        // All 23 MCP tool schemas are owned by Rust (`mcp_listener::default_tools`).
        fun toolDefinitions(): JSONArray {
            if (!RustCore.available) return JSONArray()
            return RustCore.callOrNull("mcpserver.toolDefinitions", JSONObject())
                ?.optJSONArray("tools")
                ?: JSONArray()
        }

        /**
         * Pure JSON-RPC 2.0 MCP request dispatcher (returns null for JSON-RPC notifications without an `id`).
         */
        private fun classifyRequest(
            req: JSONObject,
            serverVersion: String
        ): JSONObject = RustCore.call(
            "mcpserver.classify",
            JSONObject()
                .put("req", req)
                .put("serverVersion", serverVersion)
        )

        private fun callResultResponse(
            id: Any?,
            content: JSONArray,
            isError: Boolean
        ): JSONObject = RustCore.call(
            "mcpserver.callResult",
            JSONObject()
                .put(
                    "idJson",
                    when (id) {
                        null -> "null"
                        is String -> JSONObject.quote(id)
                        else -> id.toString()
                    }
                )
                .put("contentJson", content.toString())
                .put("isError", isError)
        ).getJSONObject("response")

        fun dispatchJsonRpc(
            req: JSONObject,
            serverVersion: String = BuildConfig.VERSION_NAME,
            toolExecutor: (name: String, args: JSONObject) -> ToolExecutionResult
        ): JSONObject? {
            if (RustCore.available) {
                val classified = classifyRequest(req, serverVersion)
                return when (classified.optString("kind")) {
                    "none" -> null
                    "call" -> {
                        val toolName = classified.optString("name")
                        val args = classified.optJSONObject("arguments") ?: JSONObject()
                        val exec = runCatching { toolExecutor(toolName, args) }.getOrElse { err ->
                            ToolExecutionResult.text(err.message ?: err.toString(), isError = true)
                        }
                        callResultResponse(classified.opt("id"), exec.content, exec.isError)
                    }
                    else -> classified.optJSONObject("response")
                }
            }
            return null

        }

        fun buildAntigravityConfigSnippet(state: McpServerState): String {
            if (RustCore.available) {
                return RustCore.callString(
                    "mcpserver.antigravitySnippet",
                    JSONObject()
                        .put("endpointUrl", state.endpointUrl)
                        .put("requireAuth", state.requireAuth)
                        .put("authToken", state.authToken),
                    "result"
                )
            }
            return ""
        }

        private fun generateToken(): String {
            val bytes = ByteArray(16)
            SecureRandom().nextBytes(bytes)
            return bytes.joinToString("") { "%02x".format(it) }
        }

        fun isLoopbackHostHeader(hostHeader: String?): Boolean {
            if (RustCore.available) {
                return RustCore.callBool(
                    "mcpserver.isLoopbackHostHeader",
                    JSONObject().put("host", hostHeader ?: JSONObject.NULL)
                )
            }
            return false
        }

        fun isAllowedOriginHeader(originHeader: String?): Boolean {
            if (RustCore.available) {
                return RustCore.callBool(
                    "mcpserver.isAllowedOriginHeader",
                    JSONObject().put("origin", originHeader ?: JSONObject.NULL)
                )
            }
            return false
        }

        fun constantTimeBearerMatches(authHeader: String?, expectedToken: String): Boolean {
            if (RustCore.available) {
                return RustCore.callBool(
                    "mcpserver.constantTimeBearerMatches",
                    JSONObject()
                        .put("auth", authHeader ?: JSONObject.NULL)
                        .put("token", expectedToken)
                )
            }
            return false
        }
    }

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    @Volatile
    private var mcpSessionId: String = UUID.randomUUID().toString()

    private val _state = MutableStateFlow(loadInitialState())
    val state: StateFlow<McpServerState> = _state.asStateFlow()

    private fun loadInitialState(): McpServerState {
        var token = prefs.getString(KEY_AUTH_TOKEN, "").orEmpty()
        if (token.isBlank()) {
            token = generateToken()
            prefs.edit().putString(KEY_AUTH_TOKEN, token).apply()
        }
        return McpServerState(
            enabled = prefs.getBoolean(KEY_ENABLED, true),
            running = false,
            port = DEFAULT_PORT,
            requireAuth = prefs.getBoolean(KEY_REQUIRE_AUTH, true),
            keepAliveBackground = prefs.getBoolean(KEY_KEEP_ALIVE, false),
            authToken = token
        )
    }

    @Synchronized
    fun startIfEnabled(): Int? {
        if (!_state.value.enabled) return null
        return start()
    }

    @Synchronized
    fun start(): Int {
        if (_state.value.running) return _state.value.port
        if (!RustCore.available) {
            WebDebugLogger.log("MCP", "Rust core unavailable; listener not started")
            return -1
        }
        if (serverJob.isCancelled) {
            serverJob = SupervisorJob()
            serverScope = CoroutineScope(serverJob + Dispatchers.IO)
        }
        mcpSessionId = UUID.randomUUID().toString()
        runCatching { RustCore.nativeRegisterMcpExecutor(this) }
        val snap = _state.value
        val port = RustCore.callOrNull(
            "mcpserver.startListener",
            JSONObject()
                .put("preferredPort", DEFAULT_PORT)
                .put("token", snap.authToken)
                .put("requireAuth", snap.requireAuth)
                .put("sessionId", mcpSessionId)
                .put("version", BuildConfig.VERSION_NAME)
        )?.optInt("result", -1) ?: -1
        if (port !in 1..65535) {
            runCatching { RustCore.nativeRegisterMcpExecutor(null) }
            _state.update { it.copy(running = false, port = DEFAULT_PORT) }
            return -1
        }
        _state.update { it.copy(enabled = true, running = true, port = port) }
        prefs.edit().putBoolean(KEY_ENABLED, true).apply()
        return port
    }

    /**
     * Blocking tool executor invoked from Rust listener threads via JNI
     * upcall. Runs the suspending [toolExecutor] on [serverScope] and
     * returns `{"content": <JSONArray>, "isError": <bool>}` JSON.
     */
    fun executeToolBlockingJson(toolName: String, argumentsJson: String): String {
        val args = runCatching { JSONObject(argumentsJson) }.getOrNull() ?: JSONObject()
        val future = CompletableFuture<ToolExecutionResult>()
        val job = serverScope.launch {
            try {
                future.complete(toolExecutor(toolName, args))
            } catch (err: Throwable) {
                future.completeExceptionally(err)
            }
        }
        job.invokeOnCompletion { err ->
            if (err is kotlinx.coroutines.CancellationException) {
                future.completeExceptionally(err)
            }
        }
        val exec = try {
            future.get(150_000L, TimeUnit.MILLISECONDS)
        } catch (err: Throwable) {
            future.cancel(true)
            job.cancel()
            ToolExecutionResult.text(
                "Tool execution failed: ${err.message ?: err.javaClass.simpleName}",
                true
            )
        }
        return JSONObject().put("content", exec.content).put("isError", exec.isError).toString()
    }


    @Synchronized
    fun stop(disablePref: Boolean = false) {
        if (RustCore.available) {
            runCatching { RustCore.callOrNull("mcpserver.stopListener", JSONObject()) }
            runCatching { RustCore.nativeRegisterMcpExecutor(null) }
        }
        serverJob.cancel()
        if (disablePref) {
            prefs.edit().putBoolean(KEY_ENABLED, false).apply()
        }
        _state.update { cur ->
            cur.copy(
                enabled = if (disablePref) false else cur.enabled,
                running = false,
                port = DEFAULT_PORT
            )
        }
    }


    fun setRequireAuth(require: Boolean) {
        prefs.edit().putBoolean(KEY_REQUIRE_AUTH, require).apply()
        _state.update { it.copy(requireAuth = require) }
        if (RustCore.available) {
            runCatching {
                RustCore.callOrNull(
                    "mcpserver.updateListenerConfig",
                    JSONObject().put("requireAuth", require)
                )
            }
        }
    }

    fun setKeepAliveBackground(keepAlive: Boolean) {
        prefs.edit().putBoolean(KEY_KEEP_ALIVE, keepAlive).apply()
        _state.update { it.copy(keepAliveBackground = keepAlive) }
    }

    fun regenerateToken(): String {
        val fresh = generateToken()
        prefs.edit().putString(KEY_AUTH_TOKEN, fresh).apply()
        _state.update { it.copy(authToken = fresh) }
        if (RustCore.available) {
            runCatching {
                RustCore.callOrNull(
                    "mcpserver.updateListenerConfig",
                    JSONObject().put("token", fresh)
                )
            }
        }
        return fresh
    }

}
