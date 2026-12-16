package com.dextop.rust

import com.dextop.rust.agent.LocalWorkspaceTools
import org.json.JSONObject
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LocalWorkspaceToolsTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun writeReadEditSearchAndList_workInsideWorkspaceAndRejectEscape() {
        val root = tempFolder.newFolder("proj")
        val tools = LocalWorkspaceTools { root.absolutePath }

        val writeRes = tools.execute(
            "workspace_write_file",
            JSONObject().put("path", "src/Hello.kt").put("content", "fun greet() = \"hi\"\n")
        )
        assertTrue(writeRes.ok)

        val readRes = tools.execute(
            "workspace_read_file",
            JSONObject().put("path", "src/Hello.kt").put("startLine", 1).put("endLine", 5)
        )
        assertTrue(readRes.ok)
        assertTrue(readRes.output.contains("fun greet()"))

        val editRes = tools.execute(
            "workspace_edit_file",
            JSONObject()
                .put("path", "src/Hello.kt")
                .put("old_text", "\"hi\"")
                .put("new_text", "\"hello dextop\"")
        )
        assertTrue(editRes.ok)

        val searchRes = tools.execute(
            "workspace_search_files",
            JSONObject().put("query", "hello dextop")
        )
        assertTrue(searchRes.ok)
        assertTrue(searchRes.output.contains("Hello.kt:1:"))

        val listRes = tools.execute("workspace_list_dir", JSONObject().put("maxDepth", 3))
        assertTrue(listRes.ok)
        assertTrue(listRes.output.contains("src/Hello.kt"))

        val escapeRes = tools.execute(
            "workspace_read_file",
            JSONObject().put("path", "../../etc/passwd")
        )
        assertFalse(escapeRes.ok)
        assertTrue(escapeRes.output.contains("escapes workspace root"))

        val binFile = java.io.File(root, "blob.bin")
        binFile.writeBytes(byteArrayOf(0x50, 0x4B, 0x00, 0x04))
        val binRes = tools.execute("workspace_read_file", JSONObject().put("path", "blob.bin"))
        assertFalse(binRes.ok)
        assertTrue(binRes.output.contains("Binary file skipped"))

        val badCmd = tools.execute(
            "workspace_run_command",
            JSONObject().put("command", ":(){ :|:& };:")
        )
        assertFalse(badCmd.ok)
        assertTrue(badCmd.output.contains("Blocked destructive command"))
    }
}
