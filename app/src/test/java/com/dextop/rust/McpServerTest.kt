package com.dextop.rust

import com.dextop.rust.mcp.DextopMcpServer
import com.dextop.rust.mcp.McpServerState
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class McpServerTest {

    @Test
    fun dispatchJsonRpc_handlesInitializeToolsListNotificationsAndCall() {
        val initReq = JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", 1)
            .put("method", "initialize")
            .put("params", JSONObject().put("protocolVersion", "2025-03-26"))

        val initResp = DextopMcpServer.dispatchJsonRpc(initReq, "1.0.6") { _, _ ->
            DextopMcpServer.ToolExecutionResult.text("unused")
        }
        assertNotNull(initResp)
        assertEquals("2025-03-26", initResp!!.getJSONObject("result").getString("protocolVersion"))
        assertEquals(
            "dextop-browser",
            initResp.getJSONObject("result").getJSONObject("serverInfo").getString("name")
        )

        val notifyReq = JSONObject()
            .put("jsonrpc", "2.0")
            .put("method", "notifications/initialized")
        assertNull(DextopMcpServer.dispatchJsonRpc(notifyReq, "1.0.6") { _, _ ->
            DextopMcpServer.ToolExecutionResult.text("unused")
        })

        val listReq = JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", 2)
            .put("method", "tools/list")
        val listResp = DextopMcpServer.dispatchJsonRpc(listReq, "1.0.6") { _, _ ->
            DextopMcpServer.ToolExecutionResult.text("unused")
        }
        val tools = listResp!!.getJSONObject("result").getJSONArray("tools")
        assertTrue(tools.length() >= 15)

        val callReq = JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", 3)
            .put("method", "tools/call")
            .put(
                "params",
                JSONObject()
                    .put("name", "browser_list_tabs")
                    .put("arguments", JSONObject())
            )
        val callResp = DextopMcpServer.dispatchJsonRpc(callReq, "1.0.6") { name, _ ->
            DextopMcpServer.ToolExecutionResult.text("called:$name")
        }
        val result = callResp!!.getJSONObject("result")
        assertFalse(result.getBoolean("isError"))
        assertEquals("called:browser_list_tabs", result.getJSONArray("content").getJSONObject(0).getString("text"))
    }

    @Test
    fun buildAntigravityConfigSnippet_matchesCustomizationsSchema() {
        val state = McpServerState(
            enabled = true,
            running = true,
            port = 38901,
            requireAuth = true,
            authToken = "abc123token"
        )
        val json = JSONObject(DextopMcpServer.buildAntigravityConfigSnippet(state))
        val server = json.getJSONObject("mcpServers").getJSONObject("dextop-browser")
        assertEquals("http", server.getString("type"))
        assertEquals("http://127.0.0.1:38901/mcp", server.getString("serverUrl"))
        assertEquals("http://127.0.0.1:38901/mcp", server.getString("url"))
        assertEquals("Bearer abc123token", server.getJSONObject("headers").getString("Authorization"))
    }

    @Test
    fun defaultState_keepsDefaultPortWhenStopped() {
        val state = McpServerState(running = false)
        assertEquals(DextopMcpServer.DEFAULT_PORT, state.port)
        assertEquals("http://127.0.0.1:${DextopMcpServer.DEFAULT_PORT}/mcp", state.endpointUrl)
    }
}
