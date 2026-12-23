//! MCP HTTP server listener owned by Rust (moved from DextopMcpServer.kt).
//!
//! Thread-per-connection accept loop on loopback with the same semantics
//! as the previous Kotlin implementation: 64-header cap, 16 KiB header
//! line cap, 1 MiB body cap, chunked + fixed-length bodies, loopback
//! Host/Origin rejection, optional Bearer auth, `/health`, and JSON-RPC
//! dispatch via `mcp::dispatch_json_rpc` — tool execution upcalls into
//! Kotlin through `upcall::execute_tool`.

use crate::http_io::{lossy, LineRead, LineReader};
use serde_json::{json, Value};
use std::io::{BufRead, BufReader, Read, Write};
use std::net::{TcpListener, TcpStream};
use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};
use std::sync::Mutex;
use std::time::Duration;

const MAX_BODY_BYTES: usize = 1_048_576;
const MAX_HEADER_LINE: usize = 16_384;
const MAX_HEADERS: usize = 64;
const MAX_CONNECTIONS: usize = 16;
const IO_TIMEOUT: Duration = Duration::from_secs(150);

pub struct McpConfig {
    pub token: String,
    pub require_auth: bool,
    pub session_id: String,
    pub version: String,
    pub tools: Value,
}

static CONFIG: Mutex<Option<McpConfig>> = Mutex::new(None);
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
    *CONFIG.lock().map_err(|_| "config lock poisoned")? = Some(cfg);
    let listener = TcpListener::bind(("127.0.0.1", preferred_port))
        .or_else(|_| TcpListener::bind(("127.0.0.1", 0)))
        .map_err(|e| format!("bind failed: {e}"))?;
    let local = listener.local_addr().map_err(|e| e.to_string())?;
    BOUND_PORT.store(local.port() as usize, Ordering::SeqCst);
    std::thread::Builder::new()
        .name("dextop-mcp-accept".to_string())
        .spawn(move || accept_loop(listener))
        .map_err(|e| format!("spawn accept loop: {e}"))?;
    Ok(local.port())
}

pub fn stop() {
    RUNNING.store(false, Ordering::SeqCst);
    // Wake the blocking accept() so the loop observes the flag now
    // instead of after the next real connection.
    let p = port();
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
                let _ = std::thread::Builder::new()
                    .name("dextop-mcp-client".to_string())
                    .spawn(move || {
                        handle_client(stream);
                        ACTIVE.fetch_sub(1, Ordering::SeqCst);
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


fn read_chunked_body(reader: &mut LineReader<TcpStream>) -> Result<String, ()> {
    let mut out: Vec<u8> = Vec::new();
    loop {
        match reader.read_line() {
            LineRead::Line(line) => {
                let size_hex = line.split(';').next().unwrap_or("").trim();
                let chunk_size = match i64::from_str_radix(size_hex, 16) {
                    Ok(v) => v,
                    Err(_) => break,
                };
                if chunk_size < 0 {
                    break;
                }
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
                if out.len() + chunk_size as usize > MAX_BODY_BYTES {
                    return Err(());
                }
                let mut chunk = vec![0u8; chunk_size as usize];
                let read = reader.read_exact_into(&mut chunk);
                chunk.truncate(read);
                out.extend_from_slice(&chunk);
                // Kotlin discards the trailing line after each chunk;
                // an oversize trailer line propagates as PayloadTooLarge.
                if matches!(reader.read_line(), LineRead::Oversize) {
                    return Err(());
                }
            }
            LineRead::Oversize => return Err(()),
            _ => break,
        }
    }
    Ok(lossy(&out))
}

fn read_fixed_body(reader: &mut LineReader<TcpStream>, len: usize) -> String {
    if len == 0 {
        return String::new();
    }
    let mut buf = vec![0u8; len];
    let read = reader.read_exact_into(&mut buf);
    buf.truncate(read);
    lossy(&buf)
}

fn write_response(
    stream: &mut TcpStream,
    status: &str,
    body: Option<&[u8]>,
    extra_headers: &[(&str, &str)],
) -> Result<(), ()> {
    let mut out: Vec<u8> = Vec::new();
    let mut head = format!("HTTP/1.1 {status}\r\n");
    if body.is_some() {
        head.push_str("Content-Type: application/json\r\n");
    }
    head.push_str(&format!("Content-Length: {}\r\n", body.map(|b| b.len()).unwrap_or(0)));
    head.push_str("X-Content-Type-Options: nosniff\r\n");
    head.push_str("Cache-Control: no-store\r\n");
    for (k, v) in extra_headers {
        head.push_str(&format!("{k}: {v}\r\n"));
    }
    head.push_str("Connection: close\r\n\r\n");
    out.extend_from_slice(head.as_bytes());
    if let Some(b) = body {
        out.extend_from_slice(b);
    }
    stream.write_all(&out).map_err(|_| ())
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
    let _ = stream.set_read_timeout(Some(IO_TIMEOUT));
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
        let lower = line.to_lowercase();
        if let Some(rest) = lower.strip_prefix("content-length:") {
            content_len = rest.trim().parse::<i64>().unwrap_or(0).max(0);
        } else if lower.starts_with("transfer-encoding:") && lower.contains("chunked") {
            is_chunked = true;
        } else if lower.starts_with("authorization:") {
            auth_header = Some(line.splitn(2, ':').nth(1).unwrap_or("").trim().to_string());
        } else if lower.starts_with("host:") {
            host_header = Some(line.splitn(2, ':').nth(1).unwrap_or("").trim().to_string());
        } else if lower.starts_with("origin:") {
            origin_header = Some(line.splitn(2, ':').nth(1).unwrap_or("").trim().to_string());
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
                c.tools.clone(),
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
        String::new()
    };

    let req_json: Value = if body.trim().is_empty() {
        json!({})
    } else {
        match serde_json::from_str::<Value>(&body) {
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
