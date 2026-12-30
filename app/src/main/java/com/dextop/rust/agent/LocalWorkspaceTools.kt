package com.dextop.rust.agent

import com.dextop.rust.RustCore
import org.json.JSONObject

/**
 * Built-in workspace coding tools for MCP clients.
 * All file I/O, traversal guards, binary checks, edits, search, and shell
 * execution run inside Rust (`dextop-core::workspace::execute_tool`).
 */
class LocalWorkspaceTools(
    private val workspaceRootProvider: () -> String
) {
    fun execute(toolName: String, args: JSONObject): McpCallResponse {
        if (!RustCore.available) {
            return McpCallResponse(ok = false, output = "Rust core unavailable for $toolName")
        }
        val root = workspaceRootProvider().trim().ifBlank { "/sdcard/Projects" }
        return runCatching {
            val res = RustCore.callOrNull(
                "ws.executeTool",
                JSONObject()
                    .put("root", root)
                    .put("tool", toolName)
                    .put("args", args)
            )
            if (res == null) {
                McpCallResponse(ok = false, output = "Tool execution failed ($toolName): no response")
            } else {
                McpCallResponse(
                    ok = res.optBoolean("ok", false),
                    output = res.optString("output", "")
                )
            }
        }.getOrElse { err ->
            McpCallResponse(
                ok = false,
                output = "Tool error ($toolName): ${err.message ?: err.javaClass.simpleName}"
            )
        }
    }
}
