//! Port of Kotlin `McpProtocol`: MCP JSON-RPC 2.0 codec helpers and the
//! `<mcp_call>` extraction protocol, plus the agent system
//! prompt builder. Values cross JNI as `serde_json::Value`.

use std::collections::HashSet;

use serde_json::{json, Map, Value};

#[derive(Debug, Clone, PartialEq)]
pub struct McpToolInfo {
    pub name: String,
    pub description: String,
    pub params_summary: String,
}

const READ_ONLY_TOOL_NAMES: &[&str] = &[
    "workspace_list_dir",
    "workspace_read_file",
    "workspace_search_files",
    "browser_list_tabs",
    "browser_get_page_snapshot",
    "browser_adshield_status",
    "browser_extensions_list",
    "var_inspect",
    "phone_device_info",
    "phone_screen_tree",
    "phone_shizuku_ui_dump",
    "phone_shizuku_logcat",
    "phone_toast",
];

pub fn is_read_only_tool(tool_name: &str, arguments: Option<&Value>) -> bool {
    let norm = tool_name.trim().to_lowercase();
    if READ_ONLY_TOOL_NAMES.contains(&norm.as_str()) {
        return true;
    }
    if norm == "phone_clipboard" {
        return arguments
            .and_then(|a| a.get("mode"))
            .and_then(|m| m.as_str())
            .map(|m| m.eq_ignore_ascii_case("get"))
            .unwrap_or(false);
    }
    false
}

pub fn build_initialize_request(id: i64) -> Value {
    json!({
        "jsonrpc": "2.0",
        "id": id,
        "method": "initialize",
        "params": {
            "protocolVersion": "2024-11-05",
            "capabilities": {},
            "clientInfo": { "name": "DextopMcpBridge", "version": "1.0.4" }
        }
    })
}

pub fn build_initialized_notification() -> Value {
    json!({ "jsonrpc": "2.0", "method": "notifications/initialized" })
}

pub fn build_tools_list_request(id: i64) -> Value {
    json!({ "jsonrpc": "2.0", "id": id, "method": "tools/list", "params": {} })
}

pub fn build_tools_call_request(id: i64, tool_name: &str, arguments: Value) -> Value {
    json!({
        "jsonrpc": "2.0",
        "id": id,
        "params": { "name": tool_name, "arguments": arguments },
        "method": "tools/call"
    })
}

pub fn extract_json_rpc_object(raw_body: &str) -> Option<Value> {
    let trimmed = raw_body.trim();
    if trimmed.is_empty() {
        return None;
    }
    if trimmed.starts_with('{') {
        return serde_json::from_str(trimmed).ok();
    }
    // Streamable HTTP SSE payloads: keep the last parseable `data: {...}`.
    let mut last: Option<Value> = None;
    for line in trimmed.lines() {
        let clean = line.trim();
        if let Some(json_part) = clean.strip_prefix("data:") {
            let json_part = json_part.trim();
            if json_part.starts_with('{') {
                if let Ok(obj) = serde_json::from_str::<Value>(json_part) {
                    last = Some(obj);
                }
            }
        }
    }
    last
}

fn opt_string(obj: &Map<String, Value>, key: &str) -> String {
    obj.get(key)
        .and_then(|v| v.as_str())
        .unwrap_or("")
        .to_string()
}

pub fn parse_tools_list(response: &Value) -> Vec<McpToolInfo> {
    let Some(result) = response.get("result").and_then(|r| r.as_object()) else {
        return Vec::new();
    };
    let Some(tools) = result.get("tools").and_then(|t| t.as_array()) else {
        return Vec::new();
    };
    let mut out = Vec::new();
    for t in tools {
        let Some(t) = t.as_object() else { continue };
        let name = opt_string(t, "name").trim().to_string();
        if name.is_empty() {
            continue;
        }
        let desc = opt_string(t, "description").trim().to_string();
        let schema = t.get("inputSchema");
        let props = schema
            .and_then(|s| s.get("properties"))
            .and_then(|p| p.as_object());
        let required: HashSet<String> = schema
            .and_then(|s| s.get("required"))
            .and_then(|r| r.as_array())
            .map(|arr| {
                arr.iter()
                    .filter_map(|v| v.as_str().map(|s| s.to_string()))
                    .collect()
            })
            .unwrap_or_default();
        let summary = match props {
            Some(props) if !props.is_empty() => props
                .keys()
                .map(|k| {
                    if required.contains(k) {
                        format!("{k}*")
                    } else {
                        k.clone()
                    }
                })
                .collect::<Vec<_>>()
                .join(", "),
            _ => String::new(),
        };
        out.push(McpToolInfo {
            name,
            description: desc,
            params_summary: summary,
        });
    }
    out
}

#[derive(Debug, Clone, PartialEq)]
pub struct McpCallResponse {
    pub ok: bool,
    pub output: String,
}

pub fn parse_tool_call_result(response: &Value) -> McpCallResponse {
    if let Some(err) = response.get("error").and_then(|e| e.as_object()) {
        let msg = err
            .get("message")
            .and_then(|m| m.as_str())
            .unwrap_or("Unknown MCP error")
            .to_string();
        return McpCallResponse { ok: false, output: msg };
    }
    let Some(result) = response.get("result").and_then(|r| r.as_object()) else {
        return McpCallResponse {
            ok: false,
            output: "Empty MCP result".to_string(),
        };
    };
    let is_error = result
        .get("isError")
        .and_then(|v| v.as_bool())
        .unwrap_or(false);
    let text = match result.get("content").and_then(|c| c.as_array()) {
        Some(items) if !items.is_empty() => {
            let mut parts: Vec<String> = Vec::new();
            for item in items {
                if let Some(obj) = item.as_object() {
                    let part = opt_string(obj, "text");
                    if !part.is_empty() {
                        parts.push(part);
                    }
                }
            }
            let joined = parts.join("\n");
            if joined.is_empty() {
                Value::Object(result.clone()).to_string()
            } else {
                joined
            }
        }
        _ => Value::Object(result.clone()).to_string(),
    };
    McpCallResponse {
        ok: !is_error,
        output: text,
    }
}

/// Linear-time balanced-brace JSON extractor (string/escape aware), mirroring
/// the Kotlin implementation.
fn extract_balanced_json_object(text: &str, start_index: usize) -> Option<String> {
    let bytes = text.as_bytes();
    if start_index >= bytes.len() || bytes[start_index] != b'{' {
        return None;
    }
    let mut depth = 0usize;
    let mut in_string = false;
    let mut escaped = false;
    for i in start_index..bytes.len() {
        let ch = bytes[i] as char;
        if escaped {
            escaped = false;
            continue;
        }
        if in_string {
            if ch == '\\' {
                escaped = true;
            } else if ch == '"' {
                in_string = false;
            }
            continue;
        }
        match ch {
            '"' => in_string = true,
            '{' => depth += 1,
            '}' => {
                depth -= 1;
                if depth == 0 {
                    return Some(text[start_index..=i].to_string());
                }
            }
            _ => {}
        }
    }
    None
}

#[derive(Debug, Clone, PartialEq)]
pub struct McpCallRequest {
    pub tool: String,
    pub arguments: Value,
}

/// Finds `<mcp_call>`/`<tool_call>` tags and ``` fences, then extracts the
/// balanced JSON object after each opener — like Kotlin `extractToolCalls`.
pub fn extract_tool_calls(response_text: &str) -> Vec<McpCallRequest> {
    if response_text.trim().is_empty() {
        return Vec::new();
    }
    let lower = response_text.to_ascii_lowercase();
    let mut occurrences: Vec<usize> = Vec::new(); // byte offsets just past opener

    // Tag openers: (<|&lt;)(mcp_call|tool_call)(>|&gt;)\s*
    for tag in ["mcp_call", "tool_call"] {
        let mut from = 0;
        while let Some(pos) = lower[from..].find(tag) {
            let abs = from + pos;
            // must be preceded by '<' or '&lt;' and followed by '>' or '&gt;'
            let before_ok = lower[..abs].ends_with('<') || lower[..abs].ends_with("&lt;");
            let after_start = abs + tag.len();
            let after = &lower[after_start..];
            let after_ok = after.starts_with('>') || after.starts_with("&gt;");
            if before_ok && after_ok {
                let mut idx = after_start + if after.starts_with("&gt;") { 4 } else { 1 };
                // (\s* after opener in the Kotlin regex, greedy)
                while idx < response_text.len() && response_text.as_bytes()[idx].is_ascii_whitespace()
                {
                    idx += 1;
                }
                occurrences.push(idx);
            }
            from = abs + tag.len();
        }
    }

    // Fence openers: ```(mcp_call|tool_call|mcp)\s*\r?\n — the Kotlin
    // regex's \s* is greedy across newlines; backtracking only demands the
    // run ends with a newline. Net effect: fence + whitespace run that
    // contains at least one '\n'.
    let mut fence_starts: Vec<usize> = Vec::new();
    for fence in ["```mcp_call", "```tool_call", "```mcp"] {
        let mut from = 0;
        while let Some(pos) = lower[from..].find(fence) {
            let abs = from + pos;
            let after = &response_text[abs + fence.len()..];
            let bytes = after.as_bytes();
            let mut i = 0;
            let mut saw_newline = false;
            while i < bytes.len() && bytes[i].is_ascii_whitespace() {
                if bytes[i] == b'\n' {
                    saw_newline = true;
                }
                i += 1;
            }
            if saw_newline {
                fence_starts.push(abs + fence.len() + i);
            }
            from = abs + fence.len();
        }
    }
    fence_starts.sort_unstable();

    // Kotlin collects tag matches first (document order), then fence
    // matches (document order), skipping already-used spans. Replicate.
    occurrences.sort_unstable();
    let mut found: Vec<McpCallRequest> = Vec::new();
    let mut used_spans: Vec<(usize, usize)> = Vec::new();
    for json_start in occurrences.into_iter().chain(fence_starts.into_iter()) {
        if json_start >= response_text.len() || !response_text[json_start..].starts_with('{') {
            continue;
        }
        if used_spans.iter().any(|&(s, e)| json_start >= s && json_start < e) {
            continue;
        }
        let Some(json_str) = extract_balanced_json_object(response_text, json_start) else {
            continue;
        };
        let Ok(obj) = serde_json::from_str::<Value>(&json_str) else {
            continue;
        };
        let tool = obj
            .get("tool")
            .and_then(|v| v.as_str())
            .unwrap_or("")
            .trim()
            .to_string();
        let tool = if tool.is_empty() {
            obj.get("name")
                .and_then(|v| v.as_str())
                .unwrap_or("")
                .trim()
                .to_string()
        } else {
            tool
        };
        if tool.is_empty() {
            continue;
        }
        let arguments = obj
            .get("arguments")
            .or_else(|| obj.get("args"))
            .cloned()
            .unwrap_or_else(|| json!({}));
        found.push(McpCallRequest { tool, arguments });
        used_spans.push((json_start, json_start + json_str.len()));
    }
    found
}

pub fn build_agent_system_prompt(
    workspace_root: &str,
    built_in_tools: &[McpToolInfo],
    external_tools: &[McpToolInfo],
) -> String {
    let mut all_tools: Vec<&McpToolInfo> = built_in_tools.iter().collect();
    all_tools.extend(external_tools.iter());
    let tool_lines = if all_tools.is_empty() {
        "- (No tools connected yet — configure MCP or Built-In Workspace Tools in Dextop settings)".to_string()
    } else {
        all_tools
            .iter()
            .map(|t| {
                let args_text = if t.params_summary.is_empty() {
                    "()".to_string()
                } else {
                    format!("({})", t.params_summary)
                };
                let short_desc: String = t.description.chars().take(120).collect();
                format!("- {}{}: {}", t.name, args_text, short_desc)
            })
            .collect::<Vec<_>>()
            .join("\n")
    };
    format!(
        "<dextop_agent_system>\n\
        You are operating in **Agentic Coding Mode** inside Dextop Browser.\n\
        Workspace root: {workspace_root}\n\
        \n\
        Available tools:\n\
        {tool_lines}\n\
        \n\
        Protocol:\n\
        1. Think concisely, then invoke a tool by outputting ONLY valid JSON inside:\n\
        <mcp_call>{{\"tool\":\"TOOL_NAME\",\"arguments\":{{...}}}}</mcp_call>\n\
        2. You may batch multiple read-only inspection calls (e.g. `workspace_read_file`, `workspace_list_dir`, `workspace_search_files`, `browser_get_page_snapshot`) in a single response; for edits or shell commands, emit ONE <mcp_call>, wait for <mcp_result>, and verify step-by-step.\n\
        3. Prefer targeted `workspace_read_file` (with startLine/endLine) and `workspace_edit_file` over overwriting whole files. If `phone_shizuku_exec` is present, you can also run shell/build commands via Shizuku.\n\
        </dextop_agent_system>"
    )
}

// --- DextopMcpServer pure dispatch & header guards -----------------------------

fn uri_host_lower(raw: &str) -> Option<String> {
    let sep = raw.find("://")?;
    let scheme = &raw[..sep];
    if !scheme.eq_ignore_ascii_case("http") && !scheme.eq_ignore_ascii_case("https") {
        return None;
    }
    let authority = raw[sep + 3..].split(['/', '?', '#']).next().unwrap_or("");
    if authority.contains('@') {
        return None;
    }
    if let Some(rest) = authority.strip_prefix('[') {
        let close = rest.find(']')?;
        let inner = &rest[..close];
        let after = &rest[close + 1..];
        if !after.is_empty()
            && !after
                .strip_prefix(':')
                .is_some_and(|p| p.parse::<u16>().is_ok_and(|n| n > 0))
        {
            return None;
        }
        if !inner.is_empty()
            && inner
                .chars()
                .all(|c| c.is_ascii_hexdigit() || matches!(c, ':' | '.' | '%'))
        {
            return Some(inner.to_lowercase());
        }
        return None;
    }
    let (bare, port_ok) = match authority.split_once(':') {
        Some((h, p)) => (h, p.parse::<u16>().is_ok_and(|n| n > 0)),
        None => (authority, true),
    };
    if port_ok
        && !bare.is_empty()
        && bare
            .chars()
            .all(|c| c.is_ascii_alphanumeric() || matches!(c, '-' | '.'))
    {
        Some(bare.to_lowercase())
    } else {
        None
    }
}

pub fn is_loopback_host_header(host_header: Option<&str>) -> bool {
    let Some(raw) = host_header else {
        return true;
    };
    if raw.trim().is_empty() {
        return true;
    }
    let cleaned = raw.trim().to_lowercase();
    if cleaned.contains('@') {
        return false;
    }
    let (bare, port_ok): (&str, bool) = if let Some(rest) = cleaned.strip_prefix('[') {
        let Some(close) = rest.find(']') else {
            return false;
        };
        let after = &rest[close + 1..];
        let ok = after.is_empty()
            || after
                .strip_prefix(':')
                .is_some_and(|p| p.parse::<u16>().is_ok_and(|n| n > 0));
        (&rest[..close], ok)
    } else {
        match cleaned.split_once(':') {
            Some((h, p)) => (h, p.parse::<u16>().is_ok_and(|n| n > 0)),
            None => (cleaned.as_str(), true),
        }
    };
    port_ok && (bare == "127.0.0.1" || bare == "localhost" || bare == "::1")
}

pub fn is_allowed_origin_header(origin_header: Option<&str>) -> bool {
    let Some(raw) = origin_header else {
        return true;
    };
    if raw.trim().is_empty() {
        return true;
    }
    let lower = raw.trim().to_lowercase();
    if lower == "null" {
        return false;
    }
    if lower.starts_with("moz-extension://") || lower.starts_with("chrome-extension://") {
        return true;
    }
    match uri_host_lower(&lower) {
        Some(host) => host == "127.0.0.1" || host == "localhost" || host == "::1",
        None => false,
    }
}

pub fn constant_time_bearer_matches(auth_header: Option<&str>, expected_token: &str) -> bool {
    let Some(auth) = auth_header else {
        return false;
    };
    if auth.is_empty() || expected_token.trim().is_empty() {
        return false;
    }
    let expected = format!("Bearer {expected_token}");
    let a = auth.as_bytes();
    let b = expected.as_bytes();
    if a.len() != b.len() {
        return false;
    }
    let mut diff = 0u8;
    for i in 0..a.len() {
        diff |= a[i] ^ b[i];
    }
    diff == 0
}

pub fn build_antigravity_config_snippet(
    endpoint_url: &str,
    require_auth: bool,
    auth_token: &str,
) -> String {
    let mut server = serde_json::Map::new();
    server.insert("disabled".to_string(), serde_json::json!(false));
    server.insert("type".to_string(), serde_json::json!("http"));
    server.insert("serverUrl".to_string(), serde_json::json!(endpoint_url));
    server.insert("url".to_string(), serde_json::json!(endpoint_url));
    if require_auth && !auth_token.is_empty() {
        server.insert(
            "headers".to_string(),
            serde_json::json!({ "Authorization": format!("Bearer {auth_token}") }),
        );
    }
    let root = serde_json::json!({ "mcpServers": { "dextop-browser": server } });
    serde_json::to_string_pretty(&root).unwrap_or_default()
}

/// Outcome of classifying a JSON-RPC request: either fully answered,
/// a notification to drop, or a `tools/call` for the host to execute.
pub enum DispatchOutcome {
    None,
    Respond(serde_json::Value),
    Call {
        id: serde_json::Value,
        name: String,
        arguments: serde_json::Value,
    },
}

/// Dispatcher core (see `DextopMcpServer.dispatchJsonRpc` /
/// `dispatchJsonRpcSuspend`): everything except actual tool execution,
/// which stays with the Kotlin host (sync or suspend).
pub fn dispatch_classify(
    req: &serde_json::Value,
    server_version: &str,
    tools: &serde_json::Value,
) -> DispatchOutcome {
    use serde_json::json;
    let Some(id) = req.get("id").filter(|v| !v.is_null()).cloned() else {
        return DispatchOutcome::None;
    };
    let method = req
        .get("method")
        .and_then(|v| v.as_str())
        .unwrap_or("")
        .to_string();
    let empty_obj = serde_json::Value::Object(serde_json::Map::new());
    let params = req.get("params").filter(|v| v.is_object()).unwrap_or(&empty_obj);

    let result = |value: serde_json::Value| json!({ "jsonrpc": "2.0", "id": id, "result": value });
    let error = |code: i64, message: String| {
        json!({ "jsonrpc": "2.0", "id": id, "error": { "code": code, "message": message } })
    };

    match method.as_str() {
        "initialize" => {
            let req_proto = params
                .get("protocolVersion")
                .and_then(|v| v.as_str())
                .unwrap_or("2025-03-26");
            let proto = if req_proto.starts_with("202") {
                req_proto
            } else {
                "2025-03-26"
            };
            DispatchOutcome::Respond(result(json!({
                "protocolVersion": proto,
                "capabilities": { "tools": { "listChanged": false } },
                "serverInfo": { "name": "dextop-browser", "version": server_version }
            })))
        }
        "ping" => DispatchOutcome::Respond(result(json!({}))),
        "resources/list" => DispatchOutcome::Respond(result(json!({ "resources": [] }))),
        "prompts/list" => DispatchOutcome::Respond(result(json!({ "prompts": [] }))),
        "tools/list" => DispatchOutcome::Respond(result(json!({ "tools": tools }))),
        "tools/call" => {
            let tool_name = params
                .get("name")
                .and_then(|v| v.as_str())
                .unwrap_or("")
                .to_string();
            if tool_name.trim().is_empty() {
                DispatchOutcome::Respond(error(-32602, "Missing tool name".to_string()))
            } else {
                let args = params
                    .get("arguments")
                    .filter(|v| v.is_object())
                    .cloned()
                    .unwrap_or_else(|| serde_json::Value::Object(serde_json::Map::new()));
                DispatchOutcome::Call {
                    id,
                    name: tool_name,
                    arguments: args,
                }
            }
        }
        _ => DispatchOutcome::Respond(error(-32601, format!("Method not found: {method}"))),
    }
}

pub fn build_call_result(
    id: &serde_json::Value,
    content: &serde_json::Value,
    is_error: bool,
) -> serde_json::Value {
    serde_json::json!({
        "jsonrpc": "2.0",
        "id": id,
        "result": { "content": content, "isError": is_error }
    })
}

/// Sync JSON-RPC dispatcher (see `DextopMcpServer.dispatchJsonRpc`).
/// `executor` maps (tool name, arguments) to (content JSON, isError);
/// it is only invoked for a well-formed `tools/call`.
pub fn dispatch_json_rpc<F>(
    req: &serde_json::Value,
    server_version: &str,
    tools: &serde_json::Value,
    executor: F,
) -> Option<serde_json::Value>
where
    F: Fn(&str, &serde_json::Value) -> (serde_json::Value, bool),
{
    match dispatch_classify(req, server_version, tools) {
        DispatchOutcome::None => None,
        DispatchOutcome::Respond(v) => Some(v),
        DispatchOutcome::Call {
            id,
            name,
            arguments,
        } => {
            let (content, is_error) = executor(&name, &arguments);
            Some(build_call_result(&id, &content, is_error))
        }
    }
}

/// Mirrors `DextopMcpBridge.resolveTab` over tab ids: blank requested id
/// selects the active tab; otherwise the first exact id match.
pub fn resolve_tab_index(
    tab_ids: &[String],
    active_tab_id: Option<&str>,
    requested_tab_id: &str,
) -> Option<usize> {
    if !requested_tab_id.trim().is_empty() {
        tab_ids.iter().position(|id| id == requested_tab_id)
    } else {
        let active = active_tab_id?;
        tab_ids.iter().position(|id| id == active)
    }
}

#[cfg(test)]
mod tests_audit {
    use super::*;

    #[test]
    fn host_and_origin_guards_reject_spoofing() {
        assert!(!is_loopback_host_header(Some("127.0.0.1:80@evil.com")));
        assert!(!is_loopback_host_header(Some("localhost:notaport")));
        assert!(!is_loopback_host_header(Some("[::1]evil.com")));
        assert!(is_loopback_host_header(Some("127.0.0.1:38765")));
        assert!(is_loopback_host_header(Some("[::1]:38765")));
        assert!(!is_allowed_origin_header(Some("https://evil.com@127.0.0.1")));
        assert!(!is_allowed_origin_header(Some("ftp://127.0.0.1")));
        assert!(!is_allowed_origin_header(Some("http://[::1]evil")));
        assert!(is_allowed_origin_header(Some("http://localhost:3000")));
    }
}

#[cfg(test)]
mod tests {
    #[test]
    fn tab_resolution() {
        let ids = vec!["a".to_string(), "b".to_string()];
        assert_eq!(super::resolve_tab_index(&ids, Some("b"), ""), Some(1));
        assert_eq!(super::resolve_tab_index(&ids, Some("b"), "a"), Some(0));
        assert_eq!(super::resolve_tab_index(&ids, Some("b"), "zzz"), None);
        assert_eq!(super::resolve_tab_index(&ids, None, "  "), None);
    }

    #[test]
    fn server_dispatch_core() {
        use serde_json::json;
        let tools = json!([{"name": "t"}]);
        let exec = |name: &str, _args: &serde_json::Value| (json!([{"type": "text", "text": name}]), false);
        let init = dispatch_json_rpc(
            &json!({"jsonrpc": "2.0", "id": 1, "method": "initialize", "params": {"protocolVersion": "2024-11-05"}}),
            "9.9", &tools, exec,
        ).unwrap();
        assert_eq!(init["result"]["protocolVersion"], "2024-11-05");
        assert_eq!(init["result"]["serverInfo"]["name"], "dextop-browser");
        let ping = dispatch_json_rpc(&json!({"id": "x", "method": "ping"}), "9.9", &tools, exec).unwrap();
        assert_eq!(ping["result"], json!({}));
        assert!(dispatch_json_rpc(&json!({"method": "ping"}), "9.9", &tools, exec).is_none());
        let call = dispatch_json_rpc(&json!({"id": 2, "method": "tools/call", "params": {"name": "t"}}), "9.9", &tools, exec).unwrap();
        assert_eq!(call["result"]["content"][0]["text"], "t");
        let missing = dispatch_json_rpc(&json!({"id": 3, "method": "tools/call", "params": {}}), "9.9", &tools, exec).unwrap();
        assert_eq!(missing["error"]["code"], -32602);
        let unknown = dispatch_json_rpc(&json!({"id": 4, "method": "nope"}), "9.9", &tools, exec).unwrap();
        assert_eq!(unknown["error"]["code"], -32601);
        assert_eq!(unknown["error"]["message"], "Method not found: nope");
    }

    #[test]
    fn header_guards() {
        assert!(is_loopback_host_header(None));
        assert!(is_loopback_host_header(Some("127.0.0.1:8911")));
        assert!(is_loopback_host_header(Some("[::1]:8911")));
        assert!(!is_loopback_host_header(Some("example.com:8911")));
        assert!(is_allowed_origin_header(Some("moz-extension://abc")));
        assert!(!is_allowed_origin_header(Some("null")));
        assert!(!is_allowed_origin_header(Some("https://example.com")));
        assert!(constant_time_bearer_matches(Some("Bearer tok123"), "tok123"));
        assert!(!constant_time_bearer_matches(Some("Bearer tok124"), "tok123"));
        assert!(!constant_time_bearer_matches(None, "tok123"));
        let snippet = build_antigravity_config_snippet("http://127.0.0.1:8911/mcp", true, "tok123");
        let parsed: serde_json::Value = serde_json::from_str(&snippet).unwrap();
        assert_eq!(parsed["mcpServers"]["dextop-browser"]["headers"]["Authorization"], "Bearer tok123");
    }

    use super::*;

    // Ported from McpProtocolTest.kt (protocol cases; server/bridge guard
    // cases remain in Kotlin where those classes live).
    #[test]
    fn extract_tool_calls_xml_and_fence() {
        let sample = "Let's inspect the directory first:\n\
            <mcp_call>{\"tool\":\"workspace_list_dir\",\"arguments\":{\"path\":\"Dextop\",\"maxDepth\":2}}</mcp_call>\n\n\
            And also check tabs:\n\
            ```mcp_call\n\
            {\"tool\":\"browser_list_tabs\",\"arguments\":{}}\n\
            ```";
        let calls = extract_tool_calls(sample);
        assert_eq!(calls.len(), 2);
        assert_eq!(calls[0].tool, "workspace_list_dir");
        assert_eq!(calls[0].arguments["path"].as_str(), Some("Dextop"));
        assert_eq!(calls[1].tool, "browser_list_tabs");
    }

    #[test]
    fn tools_list_and_call_result_sse() {
        let sse = "event: message\ndata: {\"jsonrpc\":\"2.0\",\"id\":2,\"result\":{\"tools\":[{\"name\":\"workspace_read_file\",\"description\":\"Read file\",\"inputSchema\":{\"type\":\"object\",\"properties\":{\"path\":{\"type\":\"string\"},\"startLine\":{\"type\":\"integer\"}},\"required\":[\"path\"]}}]}}";
        let rpc = extract_json_rpc_object(sse).expect("rpc");
        let tools = parse_tools_list(&rpc);
        assert_eq!(tools.len(), 1);
        assert_eq!(tools[0].name, "workspace_read_file");
        assert!(tools[0].params_summary.contains("path*"));

        let call_resp: Value = serde_json::from_str(
            "{\"jsonrpc\":\"2.0\",\"id\":3,\"result\":{\"content\":[{\"type\":\"text\",\"text\":\"line 1\\nline 2\"}],\"isError\":false}}",
        )
        .unwrap();
        let parsed = parse_tool_call_result(&call_resp);
        assert!(parsed.ok);
        assert_eq!(parsed.output, "line 1\nline 2");
    }

    #[test]
    fn read_only_tools_classification() {
        assert!(is_read_only_tool("workspace_read_file", None));
        assert!(is_read_only_tool("workspace_search_files", None));
        assert!(is_read_only_tool("browser_list_tabs", None));
        assert!(is_read_only_tool("browser_get_page_snapshot", None));
        assert!(!is_read_only_tool("workspace_edit_file", None));
        assert!(!is_read_only_tool("workspace_run_command", None));
    }

    #[test]
    fn extract_tool_calls_nested_braces_and_entities() {
        let nested = "&lt;mcp_call&gt;{\"tool\":\"workspace_edit_file\",\"arguments\":{\"path\":\"A.kt\",\"old_text\":\"fun a() { return }\",\"new_text\":\"fun a() { println(\\\"ok\\\"); }\"}}&lt;/mcp_call&gt;";
        let calls = extract_tool_calls(nested);
        assert_eq!(calls.len(), 1);
        assert_eq!(calls[0].tool, "workspace_edit_file");
        assert!(calls[0].arguments["new_text"]
            .as_str()
            .unwrap_or("")
            .contains("println"));
    }
}
