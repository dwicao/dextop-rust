package com.dextop.rust.agent

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.dextop.rust.RustCore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.KeyStore
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

data class GeminiAgentConfig(
    val enabled: Boolean = true,
    val mcpUrl: String = "",
    val mcpBearerToken: String = "",
    val workspaceRoot: String = "/sdcard/Projects",
    val builtInToolsEnabled: Boolean = true,
    val autoRunMode: AgentAutoRunMode = AgentAutoRunMode.SAFE_READ
)

data class GeminiAgentStatus(
    val config: GeminiAgentConfig = GeminiAgentConfig(),
    val externalTools: List<McpToolInfo> = emptyList(),
    val connected: Boolean = false,
    val lastStatusMessage: String = "Configure your MCP URL/Bearer token or use Built-In Workspace Tools"
)

/**
 * Coordinates Dextop's Gemini Web Agentic Coding bridge:
 * - Connects to external MCP JSON-RPC 2.0 over HTTP endpoints (with Bearer auth & Mcp-Session-Id)
 * - Runs optional built-in local workspace coding tools (`workspace_*`)
 * - Exposes compact prompts & request-correlated execution to Dextop's WebExtension
 */
class GeminiMcpBridge(context: Context) {

    companion object {
        private const val PREFS_NAME = "dextop_gemini_agent"
        private const val KEY_ENABLED = "agent_enabled"
        private const val KEY_MCP_URL = "mcp_url"
        private const val KEY_MCP_BEARER = "mcp_bearer_token"
        private const val KEY_MCP_BEARER_ENC = "mcp_bearer_token_enc"
        private const val KEY_WORKSPACE_ROOT = "workspace_root"
        private const val KEY_BUILTIN_TOOLS = "builtin_tools_enabled"
        private const val KEY_AUTORUN_MODE = "autorun_mode"
        private const val KEYSTORE_ALIAS = "dextop_mcp_bearer_aes_v1"
        private const val TIMEOUT_MS = 20_000
        private val BEARER_TOKEN_REGEX = Regex("""Bearer\s+\S+""", RegexOption.IGNORE_CASE)
        private const val DISCOVERY_COOLDOWN_MS = 60_000L
        private const val MAX_RESPONSE_CHARS = 8_000_000

        fun isSafeMcpEndpointUrl(rawUrl: String): Boolean {
            if (RustCore.available) {
                return RustCore.callBool(
                    "agent.isSafeMcpEndpointUrl",
                    JSONObject().put("raw", rawUrl)
                )
            }
            val trimmed = rawUrl.trim()
            if (trimmed.isEmpty()) return true
            val uri = runCatching { java.net.URI(trimmed) }.getOrNull() ?: return false
            val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return false
            val host = uri.host?.lowercase(Locale.ROOT) ?: return false
            if (scheme == "https") return true
            if (scheme != "http") return false
            return host == "127.0.0.1" ||
                host == "localhost" ||
                host == "::1" ||
                host.startsWith("192.168.") ||
                host.startsWith("10.")
        }
    }

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val rpcCounter = AtomicInteger(1)

    @Volatile
    private var lastFailedDiscoveryAtMs: Long = 0L
    @Volatile
    private var mcpSessionId: String? = null

    private val _status = MutableStateFlow(GeminiAgentStatus(config = loadConfig()))
    val status: StateFlow<GeminiAgentStatus> = _status.asStateFlow()

    var localBrowserToolFallback: (suspend (name: String, args: JSONObject) -> McpCallResponse)? = null
    var localBrowserToolsProvider: (() -> List<McpToolInfo>)? = null

    private val localTools = LocalWorkspaceTools {
        _status.value.config.workspaceRoot
    }

    fun executeWorkspaceTool(name: String, args: JSONObject): McpCallResponse {
        val cfg = _status.value.config
        if (!cfg.builtInToolsEnabled) {
            return McpCallResponse(false, "Built-In Workspace Tools are disabled in Dextop Settings.")
        }
        return localTools.execute(name, args)
    }

    private fun loadConfig(): GeminiAgentConfig {
        val mode = runCatching {
            AgentAutoRunMode.valueOf(
                prefs.getString(KEY_AUTORUN_MODE, AgentAutoRunMode.SAFE_READ.name)!!
            )
        }.getOrDefault(AgentAutoRunMode.SAFE_READ)

        return GeminiAgentConfig(
            enabled = prefs.getBoolean(KEY_ENABLED, true),
            mcpUrl = prefs.getString(KEY_MCP_URL, "") ?: "",
            mcpBearerToken = readStoredToken(),
            workspaceRoot = prefs.getString(KEY_WORKSPACE_ROOT, "/sdcard/Projects") ?: "/sdcard/Projects",
            builtInToolsEnabled = prefs.getBoolean(KEY_BUILTIN_TOOLS, true),
            autoRunMode = mode
        )
    }

    fun updateConfig(transform: (GeminiAgentConfig) -> GeminiAgentConfig) {
        val next = transform(_status.value.config)
        val editor = prefs.edit()
            .putBoolean(KEY_ENABLED, next.enabled)
            .putString(KEY_MCP_URL, next.mcpUrl.trim())
            .putString(KEY_WORKSPACE_ROOT, next.workspaceRoot.trim().ifBlank { "/sdcard/Projects" })
            .putBoolean(KEY_BUILTIN_TOOLS, next.builtInToolsEnabled)
            .putString(KEY_AUTORUN_MODE, next.autoRunMode.name)
        writeStoredToken(editor, next.mcpBearerToken.trim())
        editor.apply()
        if (next.mcpUrl != _status.value.config.mcpUrl || next.mcpBearerToken != _status.value.config.mcpBearerToken) {
            mcpSessionId = null
        }
        _status.value = _status.value.copy(config = next)
    }

    fun allActiveTools(): List<McpToolInfo> {
        val snap = _status.value
        val builtIn = if (snap.config.builtInToolsEnabled) LocalWorkspaceTools.BUILT_IN_TOOL_INFOS else emptyList()
        val extOrBrowser = if (snap.externalTools.isNotEmpty()) {
            snap.externalTools
        } else if (snap.config.mcpUrl.isBlank()) {
            localBrowserToolsProvider?.invoke().orEmpty()
        } else {
            emptyList()
        }
        return (builtIn + extOrBrowser).distinctBy { it.name }
    }

    fun buildSystemPromptText(): String {
        val snap = _status.value
        val builtIn = if (snap.config.builtInToolsEnabled) LocalWorkspaceTools.BUILT_IN_TOOL_INFOS else emptyList()
        val extOrBrowser = if (snap.externalTools.isNotEmpty()) {
            snap.externalTools.filterNot { LocalWorkspaceTools.isBuiltInTool(it.name) }
        } else if (snap.config.mcpUrl.isBlank()) {
            localBrowserToolsProvider?.invoke().orEmpty()
        } else {
            emptyList()
        }
        return McpProtocol.buildAgentSystemPrompt(
            workspaceRoot = snap.config.workspaceRoot,
            builtInTools = builtIn,
            externalTools = extOrBrowser
        )
    }

    suspend fun testAndDiscoverTools(): McpCallResponse = withContext(Dispatchers.IO) {
        val cfg = _status.value.config
        if (cfg.mcpUrl.isBlank()) {
            _status.value = _status.value.copy(
                externalTools = emptyList(),
                connected = false,
                lastStatusMessage = "MCP URL is blank (using Built-In Tools only)"
            )
            return@withContext McpCallResponse(
                ok = cfg.builtInToolsEnabled,
                output = "MCP URL is blank. Built-In Workspace Tools: ${if (cfg.builtInToolsEnabled) LocalWorkspaceTools.BUILT_IN_TOOL_INFOS.size else 0}"
            )
        }

        return@withContext runCatching {
            mcpSessionId = null
            postMcpJson(cfg, McpProtocol.buildInitializeRequest(rpcCounter.getAndIncrement()))
            runCatching {
                postMcpJson(cfg, McpProtocol.buildInitializedNotification(), expectResponse = false)
            }
            val listResp = postMcpJson(cfg, McpProtocol.buildToolsListRequest(rpcCounter.getAndIncrement()))
                ?: throw IOException("No response from MCP tools/list")
            val tools = McpProtocol.parseToolsList(listResp)
            val msg = "Connected to MCP (${tools.size} external tool${if (tools.size == 1) "" else "s"}): " +
                tools.joinToString(", ") { it.name }.ifBlank { "(none)" }
            lastFailedDiscoveryAtMs = 0L
            _status.value = _status.value.copy(
                externalTools = tools,
                connected = true,
                lastStatusMessage = msg
            )
            McpCallResponse(ok = true, output = msg)
        }.getOrElse { err ->
            lastFailedDiscoveryAtMs = System.currentTimeMillis()
            val msg = "MCP error: ${err.message ?: err.javaClass.simpleName}"
            _status.value = _status.value.copy(connected = false, lastStatusMessage = msg)
            McpCallResponse(ok = false, output = msg)
        }
    }

    suspend fun handleExtensionAction(request: JSONObject): JSONObject {
        val action = request.optString("action")
        return when (action) {
            "getState" -> {
                val cfg = _status.value.config
                if (cfg.mcpUrl.isNotBlank() && _status.value.externalTools.isEmpty() &&
                    System.currentTimeMillis() - lastFailedDiscoveryAtMs > DISCOVERY_COOLDOWN_MS
                ) {
                    // Auto-discovery only; a dead endpoint otherwise costs ~20s per getState forever.
                    runCatching { testAndDiscoverTools() }
                }
                val snap = _status.value
                val toolsArr = JSONArray().apply {
                    allActiveTools().forEach { t ->
                        put(JSONObject().apply {
                            put("name", t.name)
                            put("description", t.description)
                            put("paramsSummary", t.paramsSummary)
                        })
                    }
                }
                JSONObject().apply {
                    put("ok", true)
                    put("enabled", snap.config.enabled)
                    put("autoRunMode", snap.config.autoRunMode.name)
                    put("connected", snap.connected)
                    put("mcpConfigured", snap.config.mcpUrl.isNotBlank())
                    put("builtInToolsEnabled", snap.config.builtInToolsEnabled)
                    put("toolCount", toolsArr.length())
                    put("tools", toolsArr)
                    put("systemPrompt", buildSystemPromptText())
                    put("statusMessage", snap.lastStatusMessage)
                }
            }

            "discoverTools" -> {
                val res = testAndDiscoverTools()
                JSONObject().apply {
                    put("ok", res.ok)
                    put("output", res.output)
                    put("toolCount", allActiveTools().size)
                    put("systemPrompt", buildSystemPromptText())
                }
            }

            "callTool" -> {
                val toolName = request.optString("tool").trim()
                val args = request.optJSONObject("arguments") ?: JSONObject()
                val res = executeToolCall(toolName, args)
                JSONObject().apply {
                    put("ok", res.ok)
                    put("tool", toolName)
                    put("output", res.output)
                    put("readOnly", McpProtocol.isReadOnlyTool(toolName, args))
                }
            }

            else -> JSONObject().apply {
                put("ok", false)
                put("output", "Unsupported action: $action")
            }
        }
    }

    suspend fun executeToolCall(toolName: String, arguments: JSONObject): McpCallResponse =
        withContext(Dispatchers.IO) {
            val cfg = _status.value.config
            if (!cfg.enabled) {
                return@withContext McpCallResponse(false, "Gemini Agent Mode is disabled in Dextop.")
            }
            if (LocalWorkspaceTools.isBuiltInTool(toolName)) {
                if (!cfg.builtInToolsEnabled) {
                    return@withContext McpCallResponse(false, "Built-In Workspace Tools are disabled.")
                }
                return@withContext localTools.execute(toolName, arguments)
            }
            if (cfg.mcpUrl.isBlank()) {
                val fallback = localBrowserToolFallback
                if (fallback != null && toolName.startsWith("browser_")) {
                    return@withContext fallback(toolName, arguments)
                }
                return@withContext McpCallResponse(
                    false,
                    "External MCP URL is not configured (cannot invoke $toolName)."
                )
            }
            return@withContext runCatching {
                if (mcpSessionId == null && _status.value.externalTools.isEmpty()) {
                    postMcpJson(cfg, McpProtocol.buildInitializeRequest(rpcCounter.getAndIncrement()))
                }
                val rpc = McpProtocol.buildToolsCallRequest(
                    id = rpcCounter.getAndIncrement(),
                    toolName = toolName,
                    arguments = arguments
                )
                val resp = postMcpJson(cfg, rpc)
                    ?: return@runCatching McpCallResponse(false, "Empty response from MCP server")
                McpProtocol.parseToolCallResult(resp)
            }.getOrElse { err ->
                McpCallResponse(
                    ok = false,
                    output = "MCP call failed ($toolName): ${err.message ?: err.javaClass.simpleName}"
                )
            }
        }

    private fun postMcpJson(
        cfg: GeminiAgentConfig,
        payload: JSONObject,
        expectResponse: Boolean = true
    ): JSONObject? {
        if (!isSafeMcpEndpointUrl(cfg.mcpUrl)) {
            throw SecurityException("Insecure MCP endpoint blocked (use https:// for remote hosts or http:// only on localhost/LAN)")
        }
        val url = URL(cfg.mcpUrl.trim())
        val conn = (url.openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = false
            connectTimeout = TIMEOUT_MS
            readTimeout = TIMEOUT_MS
            requestMethod = "POST"
            doOutput = true
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
            setRequestProperty("Accept", "application/json, text/event-stream")
            if (cfg.mcpBearerToken.isNotBlank()) {
                setRequestProperty("Authorization", "Bearer ${cfg.mcpBearerToken.trim()}")
            }
            mcpSessionId?.let { sid ->
                setRequestProperty("Mcp-Session-Id", sid)
            }
        }
        try {
            conn.outputStream.use { out ->
                out.write(payload.toString().toByteArray(Charsets.UTF_8))
            }
            conn.getHeaderField("Mcp-Session-Id")?.takeIf { it.isNotBlank() }?.let { sid ->
                mcpSessionId = sid
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.bufferedReader()?.use { reader ->
                val sb = StringBuilder()
                val buf = CharArray(8192)
                while (true) {
                    val read = reader.read(buf)
                    if (read <= 0) break
                    val take = minOf(read, MAX_RESPONSE_CHARS - sb.length)
                    if (take <= 0) break
                    sb.append(buf, 0, take)
                }
                sb.toString()
            }.orEmpty()
            if (code !in 200..299) {
                val cleanBody = if (RustCore.available) {
                    RustCore.callString(
                        "agent.redactBearerTokens",
                        JSONObject().put("text", body),
                        "result"
                    )
                } else {
                    body.replace(BEARER_TOKEN_REGEX, "Bearer ••••")
                }
                throw IOException("HTTP $code: ${cleanBody.take(300)}")
            }
            if (!expectResponse || body.isBlank()) return null
            return McpProtocol.extractJsonRpcObject(body)
        } finally {
            // No disconnect(): the consumed stream returns the connection to the
            // keep-alive pool instead of forcing a fresh TCP+TLS handshake per call.
        }
    }

    private fun readStoredToken(): String {
        val enc = prefs.getString(KEY_MCP_BEARER_ENC, null)
        if (!enc.isNullOrBlank()) {
            decryptWithKeystore(enc)?.let { return it }
        }
        val legacy = prefs.getString(KEY_MCP_BEARER, "") ?: ""
        if (legacy.isNotBlank()) {
            val encrypted = encryptWithKeystore(legacy)
            if (encrypted != null) {
                prefs.edit().putString(KEY_MCP_BEARER_ENC, encrypted).remove(KEY_MCP_BEARER).apply()
            }
        }
        return legacy
    }

    private fun writeStoredToken(editor: SharedPreferences.Editor, token: String) {
        if (token.isEmpty()) {
            editor.remove(KEY_MCP_BEARER_ENC).remove(KEY_MCP_BEARER)
            return
        }
        val encrypted = encryptWithKeystore(token)
        if (encrypted != null) {
            editor.putString(KEY_MCP_BEARER_ENC, encrypted).remove(KEY_MCP_BEARER)
        } else {
            editor.putString(KEY_MCP_BEARER, token)
        }
    }

    private fun getOrCreateKeystoreKey(): SecretKey? = runCatching {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(KEYSTORE_ALIAS, null) as? SecretKey) ?: run {
            val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
            gen.init(
                KeyGenParameterSpec.Builder(
                    KEYSTORE_ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build()
            )
            gen.generateKey()
        }
    }.getOrNull()

    private fun encryptWithKeystore(plain: String): String? = runCatching {
        val key = getOrCreateKeystoreKey() ?: return null
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(Cipher.ENCRYPT_MODE, key)
        }
        val ct = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        val ivB64 = Base64.encodeToString(cipher.iv, Base64.NO_WRAP)
        val ctB64 = Base64.encodeToString(ct, Base64.NO_WRAP)
        "$ivB64:$ctB64"
    }.getOrNull()

    private fun decryptWithKeystore(packed: String): String? = runCatching {
        val parts = packed.split(':', limit = 2)
        if (parts.size != 2) return null
        val key = getOrCreateKeystoreKey() ?: return null
        val iv = Base64.decode(parts[0], Base64.NO_WRAP)
        val ct = Base64.decode(parts[1], Base64.NO_WRAP)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
        }
        String(cipher.doFinal(ct), Charsets.UTF_8)
    }.getOrNull()
}
