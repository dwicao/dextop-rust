package com.dextop.rust.agent

import com.dextop.rust.RustCore
import org.json.JSONObject
import java.io.File
import java.util.Base64
import java.util.concurrent.TimeUnit

/**
 * Built-in workspace coding tools for Gemini Web Agent Mode (works offline/standalone
 * or alongside an external MCP server such as Antigravity Go's PhoneMcpServer).
 */
class LocalWorkspaceTools(
    private val workspaceRootProvider: () -> String
) {
    companion object {
        private const val MAX_OUTPUT_CHARS = 12_000
        private const val DEFAULT_READ_LIMIT = 220
        private const val COMMAND_TIMEOUT_SEC = 25L

        private val DESTRUCTIVE_PATTERNS = listOf(
            Regex("""rm\s+-[^\s]*r[^\s]*\s+/(\s|$)"""),
            Regex("""mkfs\."""),
            Regex("""\bdd\s+if=.*of=/dev/"""),
            Regex(""">:\s*/dev/"""),
            Regex(""":\(\)\s*\{\s*:\|:\s*&\s*\}\s*;"""),
            Regex("""chmod\s+-R\s+777\s+/(\s|$)"""),
            Regex("""\bwipefs\b"""),
            Regex("""/data/(data|user/\d+)/com\.dextop\.browser\b""")
        )

        private fun isLikelyBinary(file: File): Boolean {
            return runCatching {
                file.inputStream().use { input ->
                    val buf = ByteArray(512)
                    val read = input.read(buf)
                    val head = if (read > 0) buf.copyOf(read) else ByteArray(0)
                    if (RustCore.available) {
                        return@use RustCore.callBool(
                            "ws.isBinaryBytes",
                            JSONObject().put("bytes", Base64.getEncoder().encodeToString(head))
                        )
                    }
                    for (b in head) {
                        if (b.toInt() == 0) return@use true
                    }
                    false
                }
            }.getOrDefault(false)
        }

        private fun isDestructiveCommand(cmd: String): Boolean {
            if (RustCore.available) {
                return RustCore.callBool(
                    "ws.isDestructiveCommand",
                    JSONObject().put("command", cmd)
                )
            }
            return DESTRUCTIVE_PATTERNS.any { it.containsMatchIn(cmd) }
        }

        private fun kotlinLineCount(text: String): Int {
            if (RustCore.available) {
                return RustCore.callInt(
                    "ws.kotlinLineCount",
                    JSONObject().put("text", text)
                )
            }
            return text.lines().size
        }

        val BUILT_IN_TOOL_INFOS = listOf(
            McpToolInfo(
                name = "workspace_list_dir",
                description = "List files/directories under path (relative to workspaceRoot or absolute).",
                paramsSummary = "path, maxDepth"
            ),
            McpToolInfo(
                name = "workspace_read_file",
                description = "Read bounded line slice of a file (startLine, endLine, 1-based).",
                paramsSummary = "path*, startLine, endLine"
            ),
            McpToolInfo(
                name = "workspace_edit_file",
                description = "Surgical str_replace edit on a file matching exact old_text.",
                paramsSummary = "path*, old_text*, new_text*"
            ),
            McpToolInfo(
                name = "workspace_write_file",
                description = "Create or overwrite a file cleanly.",
                paramsSummary = "path*, content*"
            ),
            McpToolInfo(
                name = "workspace_search_files",
                description = "Case-insensitive grep across source files in workspace.",
                paramsSummary = "query*, path"
            ),
            McpToolInfo(
                name = "workspace_run_command",
                description = "Run a short shell command inside workspaceRoot (capped 25s).",
                paramsSummary = "command*, cwd"
            )
        )

        fun isBuiltInTool(name: String): Boolean =
            BUILT_IN_TOOL_INFOS.any { it.name == name }
    }

    fun execute(toolName: String, args: JSONObject): McpCallResponse {
        val rootDir = resolveWorkspaceRoot()
        return runCatching {
            when (toolName) {
                "workspace_list_dir" -> listDir(rootDir, args)
                "workspace_read_file" -> readFile(rootDir, args)
                "workspace_edit_file" -> editFile(rootDir, args)
                "workspace_write_file" -> writeFile(rootDir, args)
                "workspace_search_files" -> searchFiles(rootDir, args)
                "workspace_run_command" -> runCommand(rootDir, args)
                else -> McpCallResponse(ok = false, output = "Unknown built-in tool: $toolName")
            }
        }.getOrElse { err ->
            McpCallResponse(
                ok = false,
                output = "Tool error ($toolName): ${err.message ?: err.javaClass.simpleName}"
            )
        }
    }

    private fun resolveWorkspaceRoot(): File {
        val raw = workspaceRootProvider().trim().ifBlank { "/sdcard/Projects" }
        return File(raw).canonicalFile
    }

    private fun resolveSafePath(rootDir: File, rawPath: String?): File {
        val cleaned = rawPath?.trim().orEmpty()
        if (cleaned.isEmpty() || cleaned == ".") return rootDir
        val target = if (cleaned.startsWith("/")) {
            File(cleaned).canonicalFile
        } else {
            File(rootDir, cleaned).canonicalFile
        }
        val rootPath = rootDir.path
        val targetPath = target.path
        val withinRoot = if (RustCore.available) {
            RustCore.callBool(
                "ws.pathWithinRoot",
                JSONObject().put("root", rootPath).put("target", targetPath)
            )
        } else {
            targetPath == rootPath || targetPath.startsWith("$rootPath${File.separator}")
        }
        if (!withinRoot) {
            throw SecurityException("Path escapes workspace root ($rootPath): $cleaned")
        }
        return target
    }

    private fun listDir(rootDir: File, args: JSONObject): McpCallResponse {
        val dir = resolveSafePath(rootDir, args.optString("path", ""))
        if (!dir.exists()) return McpCallResponse(false, "Directory does not exist: ${dir.path}")
        if (!dir.isDirectory) return McpCallResponse(false, "Not a directory: ${dir.path}")
        val maxDepth = args.optInt("maxDepth", 2).coerceIn(1, 5)
        val entries = mutableListOf<String>()

        fun walk(current: File, depth: Int) {
            if (entries.size >= 250) return
            val children = current.listFiles()?.sortedWith(
                compareBy<File>({ !it.isDirectory }, { it.name.lowercase() })
            ) ?: return
            for (child in children) {
                if (child.name == ".git" || child.name == "node_modules" || child.name == "build" || child.name == ".gradle") {
                    continue
                }
                val rel = child.relativeTo(rootDir).path.ifEmpty { child.name }
                entries.add(if (child.isDirectory) "$rel/" else "$rel (${child.length()} B)")
                if (entries.size >= 250) return
                if (child.isDirectory && depth < maxDepth) {
                    walk(child, depth + 1)
                }
            }
        }

        walk(dir, 1)
        val text = if (entries.isEmpty()) "(empty directory)" else entries.joinToString("\n")
        return McpCallResponse(true, capOutput(text))
    }

    private fun readFile(rootDir: File, args: JSONObject): McpCallResponse {
        val rawPath = args.optString("path").trim()
        if (rawPath.isEmpty()) return McpCallResponse(false, "Missing required argument: path")
        val file = resolveSafePath(rootDir, rawPath)
        if (!file.exists() || !file.isFile) return McpCallResponse(false, "File not found: ${file.path}")
        if (file.length() > 2 * 1024 * 1024) {
            return McpCallResponse(false, "File too large (${file.length()} bytes); inspect specific range or command.")
        }
        if (isLikelyBinary(file)) {
            return McpCallResponse(false, "Binary file skipped: ${file.path} (${file.length()} bytes)")
        }

        if (RustCore.available) {
            val slice = RustCore.callString(
                "ws.formatReadSlice",
                JSONObject()
                    .put("path", file.path)
                    .put("text", file.readText(Charsets.UTF_8))
                    .put("startLine", args.optInt("startLine", 1))
                    .put("explicitEnd", args.optInt("endLine", -1)),
                "result"
            )
            return McpCallResponse(true, capOutput(slice))
        }

        val start = args.optInt("startLine", 1).coerceAtLeast(1)
        val explicitEnd = args.optInt("endLine", -1)
        val collectEnd = if (explicitEnd >= 0) maxOf(start, explicitEnd) else start + DEFAULT_READ_LIMIT - 1
        // Stream the file once: count total lines and keep only the requested slice
        // instead of materializing every line of up to 2 MB.
        var total = 0
        val sliceBody = StringBuilder()
        file.bufferedReader(Charsets.UTF_8).use { reader ->
            reader.forEachLine { line ->
                total++
                if (total in start..collectEnd) {
                    sliceBody.append(total).append(": ").appendLine(line)
                }
            }
        }
        if (start > total) {
            return McpCallResponse(true, "(file has $total lines; requested startLine=$start)")
        }
        val end = if (explicitEnd >= 0) {
            explicitEnd.coerceIn(start, maxOf(start, total))
        } else {
            minOf(total, start + DEFAULT_READ_LIMIT - 1)
        }

        val slice = buildString {
            appendLine("// ${file.path} (lines $start-$end of $total)")
            append(sliceBody)
        }
        return McpCallResponse(true, capOutput(slice))
    }

    private fun editFile(rootDir: File, args: JSONObject): McpCallResponse {
        val rawPath = args.optString("path").trim()
        val oldText = args.optString("old_text")
        val newText = args.optString("new_text")
        if (rawPath.isEmpty() || oldText.isEmpty()) {
            return McpCallResponse(false, "Missing required arguments: path and old_text")
        }
        val file = resolveSafePath(rootDir, rawPath)
        if (!file.exists() || !file.isFile) return McpCallResponse(false, "File not found: ${file.path}")
        if (file.length() > 2 * 1024 * 1024) {
            return McpCallResponse(false, "File too large (${file.length()} bytes); edit aborted.")
        }

        val original = file.readText()
        val firstIdx = original.indexOf(oldText)
        if (firstIdx < 0) {
            return McpCallResponse(false, "old_text not found in ${file.path}. Re-read target lines.")
        }
        val secondIdx = original.indexOf(oldText, startIndex = firstIdx + oldText.length)
        if (secondIdx >= 0) {
            return McpCallResponse(false, "old_text matched multiple locations in ${file.path}; include more context.")
        }

        val updated = original.substring(0, firstIdx) + newText + original.substring(firstIdx + oldText.length)
        file.writeText(updated)
        return McpCallResponse(true, "Updated ${file.path} (-${kotlinLineCount(oldText)} / +${kotlinLineCount(newText)} lines)")
    }

    private fun writeFile(rootDir: File, args: JSONObject): McpCallResponse {
        val rawPath = args.optString("path").trim()
        if (rawPath.isEmpty() || !args.has("content")) {
            return McpCallResponse(false, "Missing required arguments: path and content")
        }
        val content = args.optString("content")
        val file = resolveSafePath(rootDir, rawPath)
        file.parentFile?.mkdirs()
        file.writeText(content)
        return McpCallResponse(true, "Wrote ${content.length} chars to ${file.path}")
    }

    private fun searchFiles(rootDir: File, args: JSONObject): McpCallResponse {
        val query = args.optString("query").trim()
        if (query.isEmpty()) return McpCallResponse(false, "Missing required argument: query")
        val dir = resolveSafePath(rootDir, args.optString("path", ""))
        if (!dir.exists()) return McpCallResponse(false, "Path not found: ${dir.path}")

        val matches = mutableListOf<String>()
        var filesScanned = 0

        fun scan(target: File) {
            if (matches.size >= 80 || filesScanned >= 400) return
            if (target.isDirectory) {
                if (target.name in setOf(".git", "node_modules", "build", ".gradle", ".dart_tool")) return
                target.listFiles()?.forEach { scan(it) }
                return
            }
            if (!target.isFile || target.length() > 512_000 || isLikelyBinary(target)) return
            filesScanned++
            var lineNo = 0
            runCatching {
                target.bufferedReader(Charsets.UTF_8).use { reader ->
                    reader.forEachLine { line ->
                        lineNo++
                        if (matches.size < 80 && line.contains(query, ignoreCase = true)) {
                            val rel = target.relativeTo(rootDir).path
                            matches.add("$rel:$lineNo: ${line.trim().take(160)}")
                        }
                    }
                }
            }
        }

        scan(dir)
        val out = if (matches.isEmpty()) "No matches for '$query' in $filesScanned files." else matches.joinToString("\n")
        return McpCallResponse(true, capOutput(out))
    }

    private fun runCommand(rootDir: File, args: JSONObject): McpCallResponse {
        val cmd = args.optString("command").trim()
        if (cmd.isEmpty()) return McpCallResponse(false, "Missing required argument: command")
        if (isDestructiveCommand(cmd)) {
            return McpCallResponse(false, "Blocked destructive command by Dextop safety guard.")
        }
        val cwd = resolveSafePath(rootDir, args.optString("cwd", ""))
        if (!cwd.exists()) return McpCallResponse(false, "Working directory not found: ${cwd.path}")

        val pb = ProcessBuilder("/system/bin/sh", "-c", cmd)
            .directory(cwd)
            .redirectErrorStream(true)
        pb.environment().apply {
            remove("LD_PRELOAD")
            remove("LD_LIBRARY_PATH")
        }
        val proc = pb.start()
        val maxCapture = MAX_OUTPUT_CHARS * 4
        val sb = StringBuilder()
        val readerThread = Thread {
            runCatching {
                proc.inputStream.bufferedReader().use { reader ->
                    val buf = CharArray(2048)
                    while (true) {
                        val n = reader.read(buf)
                        if (n < 0) break
                        if (sb.length < maxCapture) {
                            val remain = maxCapture - sb.length
                            sb.append(buf, 0, minOf(n, remain))
                        }
                    }
                }
            }
        }.apply {
            isDaemon = true
            start()
        }

        val finished = proc.waitFor(COMMAND_TIMEOUT_SEC, TimeUnit.SECONDS)
        if (!finished) {
            proc.destroyForcibly()
            readerThread.join(600L)
            return McpCallResponse(false, capOutput("Timed out after ${COMMAND_TIMEOUT_SEC}s\n$sb"))
        }
        readerThread.join(1000L)
        val output = sb.toString()
        val code = proc.exitValue()
        val formatted = "[exit=$code]\n${output.ifBlank { "(no output)" }}"
        return McpCallResponse(ok = code == 0, output = capOutput(formatted))
    }

    private fun capOutput(raw: String): String {
        if (RustCore.available) {
            return RustCore.callString(
                "ws.capOutput",
                JSONObject().put("raw", raw),
                "result"
            )
        }
        if (raw.length <= MAX_OUTPUT_CHARS) return raw
        return raw.take(MAX_OUTPUT_CHARS) + "\n…[truncated ${raw.length - MAX_OUTPUT_CHARS} chars]"
    }
}
