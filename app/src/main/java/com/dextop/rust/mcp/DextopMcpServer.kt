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
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.InputStream
import java.net.InetAddress
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale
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
 * `McpHttpClient` and `~/.gemini/config/mcp_config.json` (`type: "http"`, `serverUrl`, `Mcp-Session-Id`).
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

        // Built once (~30 schema objects): tools/list and the Gemini provider previously
        // rebuilt the whole JSONArray on every call. Callers only serialize/read it.
        private val cachedToolDefinitions: JSONArray by lazy { buildToolDefinitions() }

        fun toolDefinitions(): JSONArray = cachedToolDefinitions

        private fun buildToolDefinitions(): JSONArray {
            fun strProp(desc: String) = JSONObject().put("type", "string").put("description", desc)
            fun intProp(desc: String) = JSONObject().put("type", "integer").put("description", desc)
            fun boolProp(desc: String) = JSONObject().put("type", "boolean").put("description", desc)
            fun schema(props: JSONObject, required: List<String> = emptyList()): JSONObject {
                val obj = JSONObject()
                    .put("type", "object")
                    .put("properties", props)
                if (required.isNotEmpty()) {
                    obj.put("required", JSONArray(required))
                }
                return obj
            }

            fun tool(name: String, desc: String, inputSchema: JSONObject) = JSONObject()
                .put("name", name)
                .put("description", desc)
                .put("inputSchema", inputSchema)

            return JSONArray()
                .put(
                    tool(
                        "browser_list_tabs",
                        "List all open browser tabs in Dextop (tabId, title, url, isActive, isPrivate, isDesktopMode, isLoading).",
                        schema(JSONObject())
                    )
                )
                .put(
                    tool(
                        "browser_open_tab",
                        "Open a new browser tab in Dextop and optionally wait for it to finish loading.",
                        schema(
                            JSONObject()
                                .put("url", strProp("URL or search query to open (defaults to home page)"))
                                .put("isPrivate", boolProp("Open in private browsing mode (default false)"))
                                .put("desktopMode", boolProp("Use Desktop mode (default true)"))
                                .put("select", boolProp("Focus this tab immediately (default true)"))
                                .put("waitForLoad", boolProp("Wait for page load completion (default true)"))
                                .put("timeoutMs", intProp("Load wait timeout in milliseconds (default 15000)")),
                            emptyList()
                        )
                    )
                )
                .put(
                    tool(
                        "browser_select_tab",
                        "Switch active browser tab by tabId.",
                        schema(JSONObject().put("tabId", strProp("Target tab ID")), listOf("tabId"))
                    )
                )
                .put(
                    tool(
                        "browser_close_tab",
                        "Close a browser tab by tabId (defaults to active tab).",
                        schema(JSONObject().put("tabId", strProp("Optional tab ID")))
                    )
                )
                .put(
                    tool(
                        "browser_navigate",
                        "Navigate the active or specified tab to a URL or search query.",
                        schema(
                            JSONObject()
                                .put("url", strProp("Target URL or search query"))
                                .put("tabId", strProp("Optional tab ID (defaults to active tab)"))
                                .put("waitForLoad", boolProp("Wait for page stop (default true)"))
                                .put("timeoutMs", intProp("Timeout in ms (default 15000)")),
                            listOf("url")
                        )
                    )
                )
                .put(
                    tool(
                        "browser_back",
                        "Navigate backward in tab history.",
                        schema(JSONObject().put("tabId", strProp("Optional tab ID")))
                    )
                )
                .put(
                    tool(
                        "browser_forward",
                        "Navigate forward in tab history.",
                        schema(JSONObject().put("tabId", strProp("Optional tab ID")))
                    )
                )
                .put(
                    tool(
                        "browser_reload",
                        "Reload the active or specified tab.",
                        schema(
                            JSONObject()
                                .put("tabId", strProp("Optional tab ID"))
                                .put("bypassCache", boolProp("Hard reload bypassing cache (default false)"))
                        )
                    )
                )
                .put(
                    tool(
                        "browser_get_page_snapshot",
                        "Extract structured page title, URL, headings, visible text, links, and interactive form fields/buttons from the live tab.",
                        schema(
                            JSONObject()
                                .put("tabId", strProp("Optional tab ID"))
                                .put("maxChars", intProp("Maximum visible text characters (default 12000)"))
                        )
                    )
                )
                .put(
                    tool(
                        "browser_eval_js",
                        "Execute JavaScript inside the live page content context (CSP-safe via GeckoView WebExtension) and return JSON result.",
                        schema(
                            JSONObject()
                                .put("script", strProp("JavaScript expression or body returning a JSON-serializable value"))
                                .put("tabId", strProp("Optional tab ID")),
                            listOf("script")
                        )
                    )
                )
                .put(
                    tool(
                        "browser_click",
                        "Click a DOM element in the live tab by CSS selector or visible text.",
                        schema(
                            JSONObject()
                                .put("selector", strProp("CSS selector of the element to click"))
                                .put("text", strProp("Fallback visible text match when selector is omitted"))
                                .put("tabId", strProp("Optional tab ID"))
                        )
                    )
                )
                .put(
                    tool(
                        "browser_type",
                        "Fill an input or textarea in the live tab and optionally submit the form/press Enter.",
                        schema(
                            JSONObject()
                                .put("selector", strProp("CSS selector of the input/textarea/contenteditable"))
                                .put("text", strProp("Text to type"))
                                .put("clearFirst", boolProp("Replace existing value (default true)"))
                                .put("submit", boolProp("Submit parent form or dispatch Enter (default false)"))
                                .put("tabId", strProp("Optional tab ID")),
                            listOf("selector", "text")
                        )
                    )
                )
                .put(
                    tool(
                        "browser_scroll",
                        "Scroll the live page by delta/absolute coordinates or scroll a CSS selector into view.",
                        schema(
                            JSONObject()
                                .put("x", intProp("Horizontal delta or X coordinate"))
                                .put("y", intProp("Vertical delta (e.g. 600)"))
                                .put("selector", strProp("Optional CSS selector to scroll into view"))
                                .put("tabId", strProp("Optional tab ID"))
                        )
                    )
                )
                .put(
                    tool(
                        "browser_wait_for",
                        "Wait up to timeoutMs for a CSS selector or text to appear in the live tab.",
                        schema(
                            JSONObject()
                                .put("selector", strProp("CSS selector to wait for"))
                                .put("text", strProp("Substring to wait for in document text"))
                                .put("timeoutMs", intProp("Timeout in ms (default 10000)"))
                                .put("tabId", strProp("Optional tab ID"))
                        )
                    )
                )
                .put(
                    tool(
                        "browser_screenshot",
                        "Capture a PNG screenshot of the live GeckoView viewport.",
                        schema(
                            JSONObject()
                                .put("saveToFile", boolProp("Also save PNG file in cache/mcp_screenshots (default false)"))
                        )
                    )
                )
                .put(
                    tool(
                        "browser_adshield_status",
                        "Inspect or update Dextop AdShield (global blocking, SponsorBlock, Indonesian filters, or site allowlist).",
                        schema(
                            JSONObject()
                                .put("action", strProp("status | set_global | set_sponsorblock | set_indonesian | toggle_site"))
                                .put("enabled", boolProp("Boolean value for set_* actions"))
                                .put("url", strProp("Target URL for site protection check/toggle"))
                        )
                    )
                )
                .put(
                    tool(
                        "browser_extensions_list",
                        "List installed user Firefox WebExtensions (.xpi / AMO add-ons) in Dextop.",
                        schema(JSONObject())
                    )
                )
                .put(
                    tool(
                        "workspace_list_dir",
                        "List files and folders inside Dextop agent workspaceRoot.",
                        schema(
                            JSONObject()
                                .put("path", strProp("Relative or absolute directory path (default workspaceRoot)"))
                                .put("maxDepth", intProp("Traversal depth 1..5 (default 2)"))
                        )
                    )
                )
                .put(
                    tool(
                        "workspace_read_file",
                        "Read bounded 1-based line range from a workspace file.",
                        schema(
                            JSONObject()
                                .put("path", strProp("File path"))
                                .put("startLine", intProp("Start line (1-based)"))
                                .put("endLine", intProp("End line (1-based, inclusive)")),
                            listOf("path")
                        )
                    )
                )
                .put(
                    tool(
                        "workspace_edit_file",
                        "Surgical str_replace edit matching unique old_text in a workspace file.",
                        schema(
                            JSONObject()
                                .put("path", strProp("File path"))
                                .put("old_text", strProp("Exact existing text to replace"))
                                .put("new_text", strProp("Replacement text")),
                            listOf("path", "old_text", "new_text")
                        )
                    )
                )
                .put(
                    tool(
                        "workspace_write_file",
                        "Create or overwrite a file in workspace.",
                        schema(
                            JSONObject()
                                .put("path", strProp("File path"))
                                .put("content", strProp("Full file content")),
                            listOf("path", "content")
                        )
                    )
                )
                .put(
                    tool(
                        "workspace_search_files",
                        "Search text across workspace files.",
                        schema(
                            JSONObject()
                                .put("query", strProp("Search substring (case-insensitive)"))
                                .put("path", strProp("Optional subdirectory")),
                            listOf("query")
                        )
                    )
                )
                .put(
                    tool(
                        "workspace_run_command",
                        "Run a short shell command inside workspaceRoot (25s cap).",
                        schema(
                            JSONObject()
                                .put("command", strProp("Shell command to execute"))
                                .put("cwd", strProp("Optional working directory")),
                            listOf("command")
                        )
                    )
                )
                .put(
                    tool(
                        "gemini_web_status",
                        "Check if a logged-in Gemini Web tab (gemini.google.com) is open and ready in Dextop.",
                        schema(
                            JSONObject()
                                .put("openIfMissing", boolProp("Open gemini.google.com/app if no Gemini tab is open (default false)"))
                                .put("tabId", strProp("Optional Gemini Web tab ID to inspect"))
                        )
                    )
                )
                .put(
                    tool(
                        "gemini_web_prompt",
                        "Submit a prompt to logged-in Gemini Web (gemini.google.com) inside Dextop. Supports blocking completion or async=true for live polling via gemini_web_poll.",
                        schema(
                            JSONObject()
                                .put("prompt", strProp("Prompt text to send to Gemini Web"))
                                .put("tabId", strProp("Optional existing Gemini Web tab ID to continue"))
                                .put("newChat", boolProp("Start a fresh Gemini conversation at gemini.google.com/app before sending (default false)"))
                                .put("openIfMissing", boolProp("Open Gemini tab automatically if not open (default true)"))
                                .put("async", boolProp("Return immediately after submitting prompt so client can stream via gemini_web_poll (default false)"))
                                .put("timeoutMs", intProp("Max wait in ms for full response when async=false (default 120000)")),
                            listOf("prompt")
                        )
                    )
                )
                .put(
                    tool(
                        "gemini_web_poll",
                        "Poll live streaming response state and latest Markdown text from an active Gemini Web tab.",
                        schema(
                            JSONObject()
                                .put("tabId", strProp("Optional Gemini Web tab ID to poll"))
                                .put("prevResponseCount", intProp("Previous response block count captured on submit"))
                                .put("prevLastText", strProp("Previous last response text captured on submit"))
                        )
                    )
                )
                .put(
                    tool(
                        "gemini_web_stop",
                        "Stop active response generation on a Gemini Web tab by clicking Gemini's Stop button.",
                        schema(
                            JSONObject()
                                .put("tabId", strProp("Optional Gemini Web tab ID to stop"))
                        )
                    )
                )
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
                .put("tools", toolDefinitions())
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

        /**
         * Suspending JSON-RPC 2.0 MCP request dispatcher for suspend tool executors.
         * The sync [dispatchJsonRpc] above is kept for unit tests and sync callers.
         */
        suspend fun dispatchJsonRpcSuspend(
            req: JSONObject,
            serverVersion: String = BuildConfig.VERSION_NAME,
            toolExecutor: suspend (name: String, args: JSONObject) -> ToolExecutionResult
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
        val port = RustCore.callInt(
            "mcpserver.startListener",
            JSONObject()
                .put("preferredPort", DEFAULT_PORT)
                .put("token", snap.authToken)
                .put("requireAuth", snap.requireAuth)
                .put("sessionId", mcpSessionId)
                .put("version", BuildConfig.VERSION_NAME)
                .put("tools", toolDefinitions())
        )
        _state.value = snap.copy(enabled = true, running = true, port = port)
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
        }
        serverJob.cancel()
        if (disablePref) {
            prefs.edit().putBoolean(KEY_ENABLED, false).apply()
        }
        _state.value = _state.value.copy(
            enabled = if (disablePref) false else _state.value.enabled,
            running = false
        )
    }


    fun setRequireAuth(require: Boolean) {
        prefs.edit().putBoolean(KEY_REQUIRE_AUTH, require).apply()
        _state.value = _state.value.copy(requireAuth = require)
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
        _state.value = _state.value.copy(keepAliveBackground = keepAlive)
    }

    fun regenerateToken(): String {
        val fresh = generateToken()
        prefs.edit().putString(KEY_AUTH_TOKEN, fresh).apply()
        _state.value = _state.value.copy(authToken = fresh)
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
