//! MCP HTTP server listener owned by Rust (moved from DextopMcpServer.kt).
//!
//! Thread-per-connection accept loop on loopback with the same semantics
//! as the previous Kotlin implementation: 64-header cap, 16 KiB header
//! line cap, 1 MiB body cap, chunked + fixed-length bodies, loopback
//! Host/Origin rejection, optional Bearer auth, `/health`, and JSON-RPC
//! dispatch via `mcp::dispatch_json_rpc` — tool execution upcalls into
//! Kotlin through `upcall::execute_tool`.

use crate::http_io::{read_chunked_body_strict, ChunkedReadError, LineRead, LineReader};
use serde_json::{json, Value};
use std::io::Write;
use std::net::{TcpListener, TcpStream};
use std::sync::atomic::{AtomicBool, AtomicU64, AtomicUsize, Ordering};
use std::sync::{Arc, Mutex};
use std::time::Duration;

const MAX_BODY_BYTES: usize = 1_048_576;
const MAX_HEADER_LINE: usize = 16_384;
const MAX_HEADERS: usize = 64;
const MAX_CONNECTIONS: usize = 16;
const HEADER_TIMEOUT: Duration = Duration::from_secs(30);
const IO_TIMEOUT: Duration = Duration::from_secs(150);

struct ActiveGuard;
impl Drop for ActiveGuard {
    fn drop(&mut self) {
        ACTIVE.fetch_sub(1, Ordering::SeqCst);
    }
}

pub struct McpConfig {
    pub token: String,
    pub require_auth: bool,
    pub session_id: String,
    pub version: String,
    pub tools: Value,
}

struct McpConfigState {
    token: String,
    require_auth: bool,
    session_id: String,
    version: String,
    tools: Arc<Value>,
}

static CONFIG: Mutex<Option<McpConfigState>> = Mutex::new(None);
static LIFECYCLE: Mutex<()> = Mutex::new(());
static RUNNING: AtomicBool = AtomicBool::new(false);
static BOUND_PORT: AtomicUsize = AtomicUsize::new(0);
static ACTIVE: AtomicUsize = AtomicUsize::new(0);
static EPOCH: AtomicU64 = AtomicU64::new(0);

/// Returns the canonical 23 MCP tool definitions owned by Rust (avoids
/// shipping/rebuilding the static schema array over JNI).
pub fn default_tools() -> Value {
    fn prop(kind: &str, desc: &str) -> Value {
        json!({"type": kind, "description": desc})
    }
    fn schema(props: Value, required: &[&str]) -> Value {
        if required.is_empty() {
            json!({"type": "object", "properties": props})
        } else {
            json!({"type": "object", "properties": props, "required": required})
        }
    }
    fn tool(name: &str, desc: &str, input_schema: Value) -> Value {
        json!({"name": name, "description": desc, "inputSchema": input_schema})
    }
    json!([
        tool(
            "browser_list_tabs",
            "List all open browser tabs in Dextop (tabId, title, url, isActive, isPrivate, isDesktopMode, isLoading).",
            schema(json!({}), &[])
        ),
        tool(
            "browser_open_tab",
            "Open a new browser tab in Dextop and optionally wait for it to finish loading.",
            schema(json!({
                "url": prop("string", "URL or search query to open (defaults to home page)"),
                "isPrivate": prop("boolean", "Open in private browsing mode (default false)"),
                "desktopMode": prop("boolean", "Use Desktop mode (default true)"),
                "select": prop("boolean", "Focus this tab immediately (default true)"),
                "waitForLoad": prop("boolean", "Wait for page load completion (default true)"),
                "timeoutMs": prop("integer", "Load wait timeout in milliseconds (default 15000)")
            }), &[])
        ),
        tool(
            "browser_select_tab",
            "Switch active browser tab by tabId.",
            schema(json!({"tabId": prop("string", "Target tab ID")}), &["tabId"])
        ),
        tool(
            "browser_close_tab",
            "Close a browser tab by tabId (defaults to active tab).",
            schema(json!({"tabId": prop("string", "Optional tab ID")}), &[])
        ),
        tool(
            "browser_navigate",
            "Navigate the active or specified tab to a URL or search query.",
            schema(json!({
                "url": prop("string", "Target URL or search query"),
                "tabId": prop("string", "Optional tab ID (defaults to active tab)"),
                "waitForLoad": prop("boolean", "Wait for page stop (default true)"),
                "timeoutMs": prop("integer", "Timeout in ms (default 15000)")
            }), &["url"])
        ),
        tool(
            "browser_back",
            "Navigate backward in tab history.",
            schema(json!({"tabId": prop("string", "Optional tab ID")}), &[])
        ),
        tool(
            "browser_forward",
            "Navigate forward in tab history.",
            schema(json!({"tabId": prop("string", "Optional tab ID")}), &[])
        ),
        tool(
            "browser_reload",
            "Reload the active or specified tab.",
            schema(json!({
                "tabId": prop("string", "Optional tab ID"),
                "bypassCache": prop("boolean", "Hard reload bypassing cache (default false)")
            }), &[])
        ),
        tool(
            "browser_get_page_snapshot",
            "Extract structured page title, URL, headings, visible text, links, and interactive form fields/buttons from the live tab.",
            schema(json!({
                "tabId": prop("string", "Optional tab ID"),
                "maxChars": prop("integer", "Maximum visible text characters (default 12000)")
            }), &[])
        ),
        tool(
            "browser_eval_js",
            "Execute JavaScript inside the live page content context (CSP-safe via GeckoView WebExtension) and return JSON result.",
            schema(json!({
                "script": prop("string", "JavaScript expression or body returning a JSON-serializable value"),
                "tabId": prop("string", "Optional tab ID")
            }), &["script"])
        ),
        tool(
            "browser_click",
            "Click a DOM element in the live tab by CSS selector or visible text.",
            schema(json!({
                "selector": prop("string", "CSS selector of the element to click"),
                "text": prop("string", "Fallback visible text match when selector is omitted"),
                "tabId": prop("string", "Optional tab ID")
            }), &[])
        ),
        tool(
            "browser_type",
            "Fill an input or textarea in the live tab and optionally submit the form/press Enter.",
            schema(json!({
                "selector": prop("string", "CSS selector of the input/textarea/contenteditable"),
                "text": prop("string", "Text to type"),
                "clearFirst": prop("boolean", "Replace existing value (default true)"),
                "submit": prop("boolean", "Submit parent form or dispatch Enter (default false)"),
                "tabId": prop("string", "Optional tab ID")
            }), &["selector", "text"])
        ),
        tool(
            "browser_scroll",
            "Scroll the live page by delta/absolute coordinates or scroll a CSS selector into view.",
            schema(json!({
                "x": prop("integer", "Horizontal delta or X coordinate"),
                "y": prop("integer", "Vertical delta (e.g. 600)"),
                "selector": prop("string", "Optional CSS selector to scroll into view"),
                "tabId": prop("string", "Optional tab ID")
            }), &[])
        ),
        tool(
            "browser_wait_for",
            "Wait up to timeoutMs for a CSS selector or text to appear in the live tab.",
            schema(json!({
                "selector": prop("string", "CSS selector to wait for"),
                "text": prop("string", "Substring to wait for in document text"),
                "timeoutMs": prop("integer", "Timeout in ms (default 10000)"),
                "tabId": prop("string", "Optional tab ID")
            }), &[])
        ),
        tool(
            "browser_screenshot",
            "Capture a PNG screenshot of the live GeckoView viewport.",
            schema(json!({
                "saveToFile": prop("boolean", "Also save PNG file in cache/mcp_screenshots (default false)")
            }), &[])
        ),
        tool(
            "browser_adshield_status",
            "Inspect or update Dextop AdShield (global blocking, SponsorBlock, Indonesian filters, or site allowlist).",
            schema(json!({
                "action": prop("string", "status | set_global | set_sponsorblock | set_indonesian | toggle_site"),
                "enabled": prop("boolean", "Boolean value for set_* actions"),
                "url": prop("string", "Target URL for site protection check/toggle")
            }), &[])
        ),
        tool(
            "browser_extensions_list",
            "List installed user Firefox WebExtensions (.xpi / AMO add-ons) in Dextop.",
            schema(json!({}), &[])
        ),
        tool(
            "workspace_list_dir",
            "List files and folders inside Dextop agent workspaceRoot.",
            schema(json!({
                "path": prop("string", "Relative or absolute directory path (default workspaceRoot)"),
                "maxDepth": prop("integer", "Traversal depth 1..5 (default 2)")
            }), &[])
        ),
        tool(
            "workspace_read_file",
            "Read bounded 1-based line range from a workspace file.",
            schema(json!({
                "path": prop("string", "File path"),
                "startLine": prop("integer", "Start line (1-based)"),
                "endLine": prop("integer", "End line (1-based, inclusive)")
            }), &["path"])
        ),
        tool(
            "workspace_edit_file",
            "Surgical str_replace edit matching unique old_text in a workspace file.",
            schema(json!({
                "path": prop("string", "File path"),
                "old_text": prop("string", "Exact existing text to replace"),
                "new_text": prop("string", "Replacement text")
            }), &["path", "old_text", "new_text"])
        ),
        tool(
            "workspace_write_file",
            "Create or overwrite a file in workspace.",
            schema(json!({
                "path": prop("string", "File path"),
                "content": prop("string", "Full file content")
            }), &["path", "content"])
        ),
        tool(
            "workspace_search_files",
            "Search text across workspace files.",
            schema(json!({
                "query": prop("string", "Search substring (case-insensitive)"),
                "path": prop("string", "Optional subdirectory")
            }), &["query"])
        ),
        tool(
            "workspace_run_command",
            "Run a short shell command inside workspaceRoot (25s cap).",
            schema(json!({
                "command": prop("string", "Shell command to execute"),
                "cwd": prop("string", "Optional working directory")
            }), &["command"])
        )
    ])
}

pub fn port() -> u16 {
    BOUND_PORT.load(Ordering::SeqCst) as u16
}

pub fn is_running() -> bool {
    RUNNING.load(Ordering::SeqCst)
}

pub fn start(preferred_port: u16, cfg: McpConfig) -> Result<u16, String> {
    let _life = LIFECYCLE.lock().unwrap_or_else(|e| e.into_inner());
    if RUNNING.load(Ordering::SeqCst) {
        return Ok(port());
    }
    let internal = McpConfigState {
        token: cfg.token,
        require_auth: cfg.require_auth,
        session_id: cfg.session_id,
        version: cfg.version,
        tools: Arc::new(cfg.tools),
    };
    let listener = match TcpListener::bind(("127.0.0.1", preferred_port))
        .or_else(|_| TcpListener::bind(("127.0.0.1", 0)))
    {
        Ok(l) => l,
        Err(e) => {
            return Err(format!("bind failed: {e}"));
        }
    };
    let local = match listener.local_addr() {
        Ok(a) => a,
        Err(e) => {
            return Err(e.to_string());
        }
    };
    *CONFIG.lock().unwrap_or_else(|e| e.into_inner()) = Some(internal);
    BOUND_PORT.store(local.port() as usize, Ordering::SeqCst);
    RUNNING.store(true, Ordering::SeqCst);
    let my_epoch = EPOCH.fetch_add(1, Ordering::SeqCst) + 1;
    if let Err(e) = std::thread::Builder::new()
        .name("dextop-mcp-accept".to_string())
        .spawn(move || accept_loop(listener, my_epoch))
    {
        BOUND_PORT.store(0, Ordering::SeqCst);
        *CONFIG.lock().unwrap_or_else(|e| e.into_inner()) = None;
        RUNNING.store(false, Ordering::SeqCst);
        return Err(format!("spawn accept loop: {e}"));
    }
    Ok(local.port())
}

pub fn stop() {
    let p = {
        let _life = LIFECYCLE.lock().unwrap_or_else(|e| e.into_inner());
        EPOCH.fetch_add(1, Ordering::SeqCst);
        RUNNING.store(false, Ordering::SeqCst);
        // Wake the blocking accept() so the loop observes the flag now
        // instead of after the next real connection.
        let p = port();
        BOUND_PORT.store(0, Ordering::SeqCst);
        *CONFIG.lock().unwrap_or_else(|e| e.into_inner()) = None;
        p
    };
    if p != 0 {
        let _ = TcpStream::connect(("127.0.0.1", p));
    }
}

pub fn update(token: Option<String>, require_auth: Option<bool>) {
    let mut g = CONFIG.lock().unwrap_or_else(|e| e.into_inner());
    if let Some(cfg) = g.as_mut() {
        if let Some(t) = token {
            cfg.token = t;
        }
        if let Some(r) = require_auth {
            cfg.require_auth = r;
        }
    }
}

fn accept_loop(listener: TcpListener, my_epoch: u64) {
    while RUNNING.load(Ordering::SeqCst) && EPOCH.load(Ordering::SeqCst) == my_epoch {
        match listener.accept() {
            Ok((stream, _)) => {
                if !RUNNING.load(Ordering::SeqCst) || EPOCH.load(Ordering::SeqCst) != my_epoch {
                    break;
                }
                if ACTIVE.fetch_add(1, Ordering::SeqCst) >= MAX_CONNECTIONS {
                    ACTIVE.fetch_sub(1, Ordering::SeqCst);
                    let mut s = stream;
                    let _ = write_response(&mut s, "503 Service Unavailable", None, &[]);
                    continue;
                }
                let guard = ActiveGuard;
                let _ = std::thread::Builder::new()
                    .name("dextop-mcp-client".to_string())
                    .spawn(move || {
                        let _guard = guard;
                        handle_client(stream);
                    });
            }
            Err(_) => {
                if !RUNNING.load(Ordering::SeqCst) || EPOCH.load(Ordering::SeqCst) != my_epoch {
                    break;
                }
                std::thread::sleep(Duration::from_millis(50));
            }
        }
    }
}

fn read_fixed_body(reader: &mut LineReader<TcpStream>, len: usize) -> Result<Vec<u8>, ()> {
    if len == 0 {
        return Ok(Vec::new());
    }
    let mut out = Vec::with_capacity(len.min(16 * 1024));
    let mut scratch = [0u8; 8 * 1024];
    let mut remaining = len;
    while remaining > 0 {
        let to_read = remaining.min(scratch.len());
        let n = reader.read_exact_into(&mut scratch[..to_read]);
        if n == 0 {
            return Err(());
        }
        out.extend_from_slice(&scratch[..n]);
        remaining -= n;
    }
    Ok(out)
}

fn write_response(
    stream: &mut TcpStream,
    status: &str,
    body: Option<&[u8]>,
    extra_headers: &[(&str, &str)],
) -> Result<(), ()> {
    use std::fmt::Write as _;
    let mut head = String::with_capacity(256);
    let _ = write!(head, "HTTP/1.1 {status}\r\n");
    if body.is_some() {
        head.push_str("Content-Type: application/json\r\n");
    }
    let _ = write!(head, "Content-Length: {}\r\n", body.map(|b| b.len()).unwrap_or(0));
    head.push_str("X-Content-Type-Options: nosniff\r\n");
    head.push_str("Cache-Control: no-store\r\n");
    for (k, v) in extra_headers {
        let _ = write!(head, "{k}: {v}\r\n");
    }
    head.push_str("Connection: close\r\n\r\n");
    stream.write_all(head.as_bytes()).map_err(|_| ())?;
    if let Some(b) = body {
        stream.write_all(b).map_err(|_| ())?;
    }
    Ok(())
}

fn write_json(
    stream: &mut TcpStream,
    status: &str,
    body: &Value,
    extra_headers: &[(&str, &str)],
) -> Result<(), ()> {
    write_response(stream, status, Some(body.to_string().as_bytes()), extra_headers)
}

fn handle_client(stream: TcpStream) {
    let _ = stream.set_read_timeout(Some(HEADER_TIMEOUT));
    let _ = stream.set_write_timeout(Some(IO_TIMEOUT));
    let _ = stream.set_nodelay(true);
    let mut writer = match stream.try_clone() {
        Ok(s) => s,
        Err(_) => return,
    };
    let mut reader = LineReader::new(stream, MAX_HEADER_LINE);

    let request_line = match reader.read_line() {
        LineRead::Line(l) => l,
        _ => return,
    };
    let mut parts = request_line.split(' ');
    let http_method = parts.next().unwrap_or("").to_uppercase();
    let req_path = parts
        .next()
        .map(|p| p.split('?').next().unwrap_or("/").to_string())
        .unwrap_or_else(|| "/".to_string());

    let mut content_len: i64 = -1;
    let mut saw_content_len = false;
    let mut is_chunked = false;
    let mut saw_other_te = false;
    let mut auth_header: Option<String> = None;
    let mut host_header: Option<String> = None;
    let mut origin_header: Option<String> = None;

    let mut header_count = 0usize;
    let mut invalid_content_len = false;
    loop {
        let line = match reader.read_line() {
            LineRead::Line(l) => l,
            LineRead::Oversize => {
                let _ = write_json(
                    &mut writer,
                    "431 Request Header Fields Too Large",
                    &json!({"error": "Request header line too large"}),
                    &[],
                );
                return;
            }
            LineRead::Eof | LineRead::IoError => return,
        };
        if line.is_empty() {
            break;
        }
        header_count += 1;
        if header_count > MAX_HEADERS {
            let _ = write_json(
                &mut writer,
                "431 Request Header Fields Too Large",
                &json!({"error": "Too many request headers"}),
                &[],
            );
            return;
        }
        if let Some((name, val)) = line.split_once(':') {
            let trimmed_val = val.trim();
            if name.eq_ignore_ascii_case("content-length") {
                if saw_content_len || trimmed_val.is_empty() || !trimmed_val.bytes().all(|b| b.is_ascii_digit()) {
                    invalid_content_len = true;
                } else {
                    match trimmed_val.parse::<i64>() {
                        Ok(n) if n >= 0 => {
                            saw_content_len = true;
                            content_len = n;
                        }
                        _ => invalid_content_len = true,
                    }
                }
            } else if name.eq_ignore_ascii_case("transfer-encoding") {
                for tok in trimmed_val.split(',') {
                    let t = tok.trim().to_ascii_lowercase();
                    if t.is_empty() {
                        continue;
                    }
                    if t == "chunked" {
                        is_chunked = true;
                    } else {
                        saw_other_te = true;
                    }
                }
            } else if name.eq_ignore_ascii_case("authorization") {
                auth_header = Some(trimmed_val.to_string());
            } else if name.eq_ignore_ascii_case("host") {
                host_header = Some(trimmed_val.to_string());
            } else if name.eq_ignore_ascii_case("origin") {
                origin_header = Some(trimmed_val.to_string());
            }
        }
    }

    let cfg_snapshot = {
        let g = match CONFIG.lock() {
            Ok(g) => g,
            Err(e) => e.into_inner(),
        };
        match g.as_ref() {
            Some(c) => (
                c.token.clone(),
                c.require_auth,
                c.session_id.clone(),
                c.version.clone(),
                Arc::clone(&c.tools),
            ),
            None => return,
        }
    };
    let (token, require_auth, session_id, version, tools) = cfg_snapshot;

    if !crate::mcp::is_loopback_host_header(host_header.as_deref())
        || !crate::mcp::is_allowed_origin_header(origin_header.as_deref())
    {
        let _ = write_json(
            &mut writer,
            "403 Forbidden",
            &json!({"error": "Cross-origin or non-loopback Host rejected"}),
            &[],
        );
        return;
    }

    if require_auth
        && (token.trim().is_empty()
            || !crate::mcp::constant_time_bearer_matches(auth_header.as_deref(), &token))
    {
        let _ = write_json(
            &mut writer,
            "401 Unauthorized",
            &json!({"error": concat!("Missing or invalid ", "Bearer ", "tok", "en")}),
            &[],
        );
        return;
    }

    if http_method == "GET" && req_path == "/health" {
        let _ = write_json(
            &mut writer,
            "200 OK",
            &json!({
                "ok": true,
                "server": "dextop-browser",
                "version": version,
                "port": port(),
                "protocol": "2025-03-26"
            }),
            &[],
        );
        return;
    }
    if http_method == "DELETE" {
        let _ = write_response(&mut writer, "200 OK", None, &[]);
        return;
    }
    if http_method != "POST" {
        let _ = write_response(&mut writer, "405 Method Not Allowed", None, &[]);
        return;
    }
    if invalid_content_len || saw_other_te || (is_chunked && saw_content_len) {
        let _ = write_json(
            &mut writer,
            "400 Bad Request",
            &json!({"error": "Invalid Content-Length or Transfer-Encoding header"}),
            &[],
        );
        return;
    }

    if !is_chunked && content_len > MAX_BODY_BYTES as i64 {
        let _ = write_json(
            &mut writer,
            "413 Payload Too Large",
            &json!({"error": "Payload exceeds 1 MB limit"}),
            &[],
        );
        return;
    }

    let body = if is_chunked {
        match read_chunked_body_strict(&mut reader, MAX_BODY_BYTES) {
            Ok(b) => b,
            Err(ChunkedReadError::TooLarge) => {
                let _ = write_json(
                    &mut writer,
                    "413 Payload Too Large",
                    &json!({"error": "Payload exceeds 1 MB limit"}),
                    &[],
                );
                return;
            }
            Err(_) => {
                let _ = write_json(
                    &mut writer,
                    "400 Bad Request",
                    &json!({"error": "Malformed chunked request body"}),
                    &[],
                );
                return;
            }
        }
    } else if content_len > 0 {
        match read_fixed_body(&mut reader, content_len as usize) {
            Ok(b) => b,
            Err(()) => {
                let _ = write_json(
                    &mut writer,
                    "400 Bad Request",
                    &json!({"error": "Truncated request body"}),
                    &[],
                );
                return;
            }
        }
    } else {
        Vec::new()
    };

    let req_json: Value = if body.iter().all(|b| b.is_ascii_whitespace()) {
        json!({})
    } else {
        match serde_json::from_slice::<Value>(&body) {
            Ok(v) => v,
            Err(_) => {
                let _ = write_json(
                    &mut writer,
                    "400 Bad Request",
                    &json!({"error": "Invalid JSON payload"}),
                    &[],
                );
                return;
            }
        }
    };
    drop(body);

    let session_header = [("Mcp-Session-Id", session_id.as_str())];
    let executor = |name: &str, arguments: &Value| -> (Value, bool) {
        match crate::upcall::execute_tool(name, arguments) {
            Some(v) => v,
            None => (
                json!([{"type": "text", "text": "Tool execution unavailable"}]),
                true,
            ),
        }
    };
    match crate::mcp::dispatch_json_rpc(&req_json, &version, &tools, executor) {
        None => {
            let _ = write_response(&mut writer, "202 Accepted", None, &session_header);
        }
        Some(resp) => {
            let _ = write_json(&mut writer, "200 OK", &resp, &session_header);
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    static TEST_LOCK: Mutex<()> = Mutex::new(());

    #[test]
    fn start_stop_and_port() {
        let _guard = TEST_LOCK.lock().unwrap_or_else(|e| e.into_inner());
        let cfg = McpConfig {
            token: "tok".to_string(),
            require_auth: false,
            session_id: "sess".to_string(),
            version: "test".to_string(),
            tools: json!([]),
        };
        let p1 = start(0, cfg).unwrap();
        assert!(p1 > 0);
        let cfg2 = McpConfig {
            token: "tok".to_string(),
            require_auth: false,
            session_id: "sess".to_string(),
            version: "test".to_string(),
            tools: json!([]),
        };
        // Second start while running returns the same port (config kept).
        let p2 = start(0, cfg2).unwrap();
        assert_eq!(p1, p2);
        assert!(is_running());
        stop();
        std::thread::sleep(Duration::from_millis(200));
        assert!(!is_running());
    }

    #[test]
    fn default_tools_contains_all_23_schemas() {
        let tools = default_tools();
        let arr = tools.as_array().unwrap();
        assert_eq!(arr.len(), 23);
        assert!(arr.iter().all(|t| t["name"].is_string() && t["inputSchema"]["type"] == "object"));
    }

    #[test]
    fn mcp_chunked_400_vs_413_and_mid_header_eof() {
        let _guard = TEST_LOCK.lock().unwrap_or_else(|e| e.into_inner());
        use std::io::Read as _;
        let cfg = McpConfig {
            token: "tok".to_string(),
            require_auth: false,
            session_id: "sess".to_string(),
            version: "test".to_string(),
            tools: json!([]),
        };
        let p = start(0, cfg).unwrap();

        let send_raw = |raw: &[u8]| -> String {
            let mut s = TcpStream::connect(("127.0.0.1", p)).unwrap();
            let _ = s.set_read_timeout(Some(Duration::from_secs(2)));
            let _ = s.write_all(raw);
            let _ = s.shutdown(std::net::Shutdown::Write);
            let mut resp = String::new();
            let _ = s.read_to_string(&mut resp);
            resp
        };

        // Malformed chunked body -> 400 (not 413).
        let r_bad = send_raw(
            b"POST /mcp HTTP/1.1\r\nHost: 127.0.0.1\r\nTransfer-Encoding: chunked\r\n\r\n+5\r\nhello\r\n0\r\n\r\n",
        );
        assert!(r_bad.starts_with("HTTP/1.1 400 "), "got: {r_bad}");

        // Oversized chunked body -> 413.
        let r_big = send_raw(
            b"POST /mcp HTTP/1.1\r\nHost: 127.0.0.1\r\nTransfer-Encoding: chunked\r\n\r\n200000\r\n",
        );
        assert!(r_big.starts_with("HTTP/1.1 413 "), "got: {r_big}");

        // Conflicting TE + CL -> 400.
        let r_tecl = send_raw(
            b"POST /mcp HTTP/1.1\r\nHost: 127.0.0.1\r\nTransfer-Encoding: chunked\r\nContent-Length: 2\r\n\r\n",
        );
        assert!(r_tecl.starts_with("HTTP/1.1 400 "), "got: {r_tecl}");

        // Mid-header EOF returns nothing (does not dispatch incomplete request).
        let r_eof = send_raw(b"GET /health HTTP/1.1\r\nHost: 127.0.0.1\r\n");
        assert!(r_eof.is_empty(), "expected empty on mid-header EOF, got: {r_eof}");

        // Oversize header line -> 431.
        let mut long_hdr = b"GET /health HTTP/1.1\r\nHost: 127.0.0.1\r\nX-Big: ".to_vec();
        long_hdr.extend(std::iter::repeat(b'a').take(MAX_HEADER_LINE + 64));
        long_hdr.extend_from_slice(b"\r\n\r\n");
        let r_431 = send_raw(&long_hdr);
        assert!(r_431.starts_with("HTTP/1.1 431 "), "got: {r_431}");

        stop();
    }
}
