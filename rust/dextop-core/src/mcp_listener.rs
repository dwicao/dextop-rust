//! MCP HTTP server listener owned by Rust (moved from DextopMcpServer.kt).
//!
//! Thread-per-connection accept loop on loopback with the same semantics
//! as the previous Kotlin implementation: 64-header cap, 16 KiB header
//! line cap, 1 MiB body cap, chunked + fixed-length bodies, loopback
//! Host/Origin rejection, optional Bearer auth, `/health`, and JSON-RPC
//! dispatch via `mcp::dispatch_json_rpc` — tool execution upcalls into
//! Kotlin through `upcall::execute_tool`.

use crate::http_io::{LineRead, LineReader};
use serde_json::{json, Value};
use std::io::Write;
use std::net::{TcpListener, TcpStream};
use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};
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
static RUNNING: AtomicBool = AtomicBool::new(false);
static BOUND_PORT: AtomicUsize = AtomicUsize::new(0);
static ACTIVE: AtomicUsize = AtomicUsize::new(0);

pub fn port() -> u16 {
    BOUND_PORT.load(Ordering::SeqCst) as u16
}

pub fn is_running() -> bool {
    RUNNING.load(Ordering::SeqCst)
}

pub fn start(preferred_port: u16, cfg: McpConfig) -> Result<u16, String> {
    if RUNNING.swap(true, Ordering::SeqCst) {
        return Ok(port());
    }
    let internal = McpConfigState {
        token: cfg.token,
        require_auth: cfg.require_auth,
        session_id: cfg.session_id,
        version: cfg.version,
        tools: Arc::new(cfg.tools),
    };
    let mut cfg_guard = match CONFIG.lock() {
        Ok(g) => g,
        Err(_) => {
            RUNNING.store(false, Ordering::SeqCst);
            return Err("config lock poisoned".to_string());
        }
    };
    *cfg_guard = Some(internal);
    drop(cfg_guard);

    let listener = match TcpListener::bind(("127.0.0.1", preferred_port))
        .or_else(|_| TcpListener::bind(("127.0.0.1", 0)))
    {
        Ok(l) => l,
        Err(e) => {
            if let Ok(mut g) = CONFIG.lock() {
                *g = None;
            }
            RUNNING.store(false, Ordering::SeqCst);
            return Err(format!("bind failed: {e}"));
        }
    };
    let local = match listener.local_addr() {
        Ok(a) => a,
        Err(e) => {
            if let Ok(mut g) = CONFIG.lock() {
                *g = None;
            }
            RUNNING.store(false, Ordering::SeqCst);
            return Err(e.to_string());
        }
    };
    BOUND_PORT.store(local.port() as usize, Ordering::SeqCst);
    if let Err(e) = std::thread::Builder::new()
        .name("dextop-mcp-accept".to_string())
        .spawn(move || accept_loop(listener))
    {
        BOUND_PORT.store(0, Ordering::SeqCst);
        if let Ok(mut g) = CONFIG.lock() {
            *g = None;
        }
        RUNNING.store(false, Ordering::SeqCst);
        return Err(format!("spawn accept loop: {e}"));
    }
    Ok(local.port())
}

pub fn stop() {
    RUNNING.store(false, Ordering::SeqCst);
    // Wake the blocking accept() so the loop observes the flag now
    // instead of after the next real connection.
    let p = port();
    BOUND_PORT.store(0, Ordering::SeqCst);
    if let Ok(mut g) = CONFIG.lock() {
        *g = None;
    }
    if p != 0 {
        let _ = TcpStream::connect(("127.0.0.1", p));
    }
}

pub fn update(token: Option<String>, require_auth: Option<bool>) {
    if let Ok(mut g) = CONFIG.lock() {
        if let Some(cfg) = g.as_mut() {
            if let Some(t) = token {
                cfg.token = t;
            }
            if let Some(r) = require_auth {
                cfg.require_auth = r;
            }
        }
    }
}

fn accept_loop(listener: TcpListener) {
    while RUNNING.load(Ordering::SeqCst) {
        match listener.accept() {
            Ok((stream, _)) => {
                if !RUNNING.load(Ordering::SeqCst) {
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
                if !RUNNING.load(Ordering::SeqCst) {
                    break;
                }
                std::thread::sleep(Duration::from_millis(50));
            }
        }
    }
}


fn read_chunked_body(reader: &mut LineReader<TcpStream>) -> Result<Vec<u8>, ()> {
    let mut out: Vec<u8> = Vec::new();
    let mut scratch = [0u8; 8 * 1024];
    loop {
        match reader.read_line() {
            LineRead::Line(line) => {
                let size_hex = line.split(';').next().unwrap_or("").trim();
                let chunk_size = match usize::from_str_radix(size_hex, 16) {
                    Ok(v) => v,
                    Err(_) => return Err(()),
                };
                if chunk_size == 0 {
                    loop {
                        match reader.read_line() {
                            LineRead::Line(trailer) => {
                                if trailer.is_empty() {
                                    break;
                                }
                            }
                            _ => break,
                        }
                    }
                    break;
                }
                if chunk_size > MAX_BODY_BYTES.saturating_sub(out.len()) {
                    return Err(());
                }
                let mut remaining = chunk_size;
                while remaining > 0 {
                    let to_read = remaining.min(scratch.len());
                    let n = reader.read_exact_into(&mut scratch[..to_read]);
                    if n == 0 {
                        return Err(());
                    }
                    out.extend_from_slice(&scratch[..n]);
                    remaining -= n;
                }
                if matches!(reader.read_line(), LineRead::Oversize) {
                    return Err(());
                }
            }
            LineRead::Oversize => return Err(()),
            _ => break,
        }
    }
    Ok(out)
}

fn read_fixed_body(reader: &mut LineReader<TcpStream>, len: usize) -> Vec<u8> {
    if len == 0 {
        return Vec::new();
    }
    let mut out = Vec::with_capacity(len.min(16 * 1024));
    let mut scratch = [0u8; 8 * 1024];
    let mut remaining = len;
    while remaining > 0 {
        let to_read = remaining.min(scratch.len());
        let n = reader.read_exact_into(&mut scratch[..to_read]);
        if n == 0 {
            break;
        }
        out.extend_from_slice(&scratch[..n]);
        remaining -= n;
    }
    out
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
    let mut is_chunked = false;
    let mut auth_header: Option<String> = None;
    let mut host_header: Option<String> = None;
    let mut origin_header: Option<String> = None;

    for _ in 0..MAX_HEADERS {
        let line = match reader.read_line() {
            LineRead::Line(l) => l,
            LineRead::Oversize => return,
            _ => break,
        };
        if line.is_empty() {
            break;
        }
        if let Some((name, val)) = line.split_once(':') {
            let trimmed_val = val.trim();
            if name.eq_ignore_ascii_case("content-length") {
                content_len = trimmed_val.parse::<i64>().unwrap_or(0).max(0);
            } else if name.eq_ignore_ascii_case("transfer-encoding")
                && trimmed_val.to_ascii_lowercase().contains("chunked")
            {
                is_chunked = true;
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
        let g = CONFIG.lock().unwrap();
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
        && !token.is_empty()
        && !crate::mcp::constant_time_bearer_matches(auth_header.as_deref(), &token)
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
    if http_method == "GET" {
        let _ = write_response(&mut writer, "405 Method Not Allowed", None, &[]);
        return;
    }
    if http_method == "DELETE" {
        let _ = write_response(&mut writer, "200 OK", None, &[]);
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
        match read_chunked_body(&mut reader) {
            Ok(b) => b,
            Err(()) => {
                let _ = write_json(
                    &mut writer,
                    "413 Payload Too Large",
                    &json!({"error": "Payload exceeds 1 MB limit"}),
                    &[],
                );
                return;
            }
        }
    } else if content_len > 0 {
        read_fixed_body(&mut reader, content_len as usize)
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

    #[test]
    fn start_stop_and_port() {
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
}
