package com.dextop.rust.agent

import com.dextop.rust.RustCore
import org.json.JSONArray
import org.json.JSONObject

enum class AgentAutoRunMode(val label: String) {
    ASK_EVERY("Ask before every tool"),
    SAFE_READ("Auto-run safe read tools"),
    FULL_AUTO("Full auto-run (agent loop)")
}

data class McpToolInfo(
    val name: String,
    val description: String,
    val paramsSummary: String = ""
)

data class McpCallRequest(
    val tool: String,
    val arguments: JSONObject
)

data class McpCallResponse(
    val ok: Boolean,
    val output: String
)

/**
 * MCP JSON-RPC 2.0 codec + Gemini Web <mcp_call> protocol helpers.
 *
 * Implementation lives in Rust (`dextop-core::mcp`); this object translates
 * org.json values at the JNI seam. The HTTP transports (GeminiMcpBridge,
 * DextopMcpServer) stay in Kotlin and call through here.
 */
object McpProtocol {

    fun isReadOnlyTool(toolName: String, arguments: JSONObject? = null): Boolean {
        if (!RustCore.available) return false
        return RustCore.callBool(
            "mcp.isReadOnlyTool",
            JSONObject()
                .put("tool", toolName)
                .put("arguments", arguments ?: JSONObject.NULL)
        )
    }

    fun buildInitializeRequest(id: Int = 1): JSONObject {
        if (!RustCore.available) {
            return JSONObject()
                .put("jsonrpc", "2.0").put("id", id).put("method", "initialize")
                .put("params", JSONObject().put("protocolVersion", "2024-11-05"))
        }
        val json = RustCore.callString(
            "mcp.buildInitializeRequest",
            JSONObject().put("id", id),
            "json"
        )
        return JSONObject(json)
    }

    fun buildInitializedNotification(): JSONObject {
        if (!RustCore.available) {
            return JSONObject().put("jsonrpc", "2.0").put("method", "notifications/initialized")
        }
        val json = RustCore.callString("mcp.buildInitializedNotification", JSONObject(), "json")
        return JSONObject(json)
    }

    fun buildToolsListRequest(id: Int = 2): JSONObject {
        if (!RustCore.available) {
            return JSONObject()
                .put("jsonrpc", "2.0").put("id", id).put("method", "tools/list")
                .put("params", JSONObject())
        }
        val json = RustCore.callString(
            "mcp.buildToolsListRequest",
            JSONObject().put("id", id),
            "json"
        )
        return JSONObject(json)
    }

    fun buildToolsCallRequest(
        id: Int,
        toolName: String,
        arguments: JSONObject
    ): JSONObject {
        if (!RustCore.available) {
            return JSONObject()
                .put("jsonrpc", "2.0").put("id", id).put("method", "tools/call")
                .put("params", JSONObject().put("name", toolName).put("arguments", arguments))
        }
        val json = RustCore.callString(
            "mcp.buildToolsCallRequest",
            JSONObject().put("id", id).put("tool", toolName).put("arguments", arguments),
            "json"
        )
        return JSONObject(json)
    }

    fun extractJsonRpcObject(rawBody: String): JSONObject? {
        if (!RustCore.available) return null
        val json = RustCore.callNullableString(
            "mcp.extractJsonRpcObject",
            JSONObject().put("body", rawBody),
            "json"
        ) ?: return null
        return runCatching { JSONObject(json) }.getOrNull()
    }

    fun parseToolsList(rpcResponse: JSONObject): List<McpToolInfo> {
        if (!RustCore.available) return emptyList()
        val arr = RustCore.callArray(
            "mcp.parseToolsList",
            JSONObject().put("response", rpcResponse),
            "tools"
        )
        return List(arr.length()) { i ->
            val obj = arr.getJSONObject(i)
            McpToolInfo(
                name = obj.optString("name"),
                description = obj.optString("description"),
                paramsSummary = obj.optString("paramsSummary")
            )
        }
    }

    fun parseToolCallResult(rpcResponse: JSONObject): McpCallResponse {
        if (!RustCore.available) return McpCallResponse(ok = false, output = "Rust core unavailable")
        val result = RustCore.call(
            "mcp.parseToolCallResult",
            JSONObject().put("response", rpcResponse)
        )
        return McpCallResponse(
            ok = result.optBoolean("ok"),
            output = result.optString("output")
        )
    }

    fun extractToolCalls(responseText: String): List<McpCallRequest> {
        if (!RustCore.available) return emptyList()
        val arr = RustCore.callArray(
            "mcp.extractToolCalls",
            JSONObject().put("text", responseText),
            "calls"
        )
        return List(arr.length()) { i ->
            val obj = arr.getJSONObject(i)
            McpCallRequest(
                tool = obj.optString("tool"),
                arguments = obj.optJSONObject("arguments") ?: JSONObject()
            )
        }
    }

    fun buildAgentSystemPrompt(
        workspaceRoot: String,
        builtInTools: List<McpToolInfo>,
        externalTools: List<McpToolInfo>
    ): String {
        if (!RustCore.available) return ""
        fun toJson(tools: List<McpToolInfo>): JSONArray = JSONArray().apply {
            tools.forEach { t ->
                put(
                    JSONObject()
                        .put("name", t.name)
                        .put("description", t.description)
                        .put("paramsSummary", t.paramsSummary)
                )
            }
        }
        return RustCore.callString(
            "mcp.buildAgentSystemPrompt",
            JSONObject()
                .put("workspaceRoot", workspaceRoot)
                .put("builtIn", toJson(builtInTools))
                .put("external", toJson(externalTools)),
            "result"
        )
    }
}
