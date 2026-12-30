//! Oblivious HTTP relay listener owned by Rust (moved from
//! ObliviousHttpRelayBridge.kt).
//!
//! Gecko's TRR sends HPKE-encrypted `message/ohttp-req` payloads to
//! loopback; this listener forwards the opaque ciphertext to the upstream
//! HTTPS relay with an Android Firefox User-Agent (public relays reject
//! desktop UAs). Persistent connections mirror the Kotlin loop: parse the
//! head with `adblock::parse_relay_request_head`, read the body
//! (chunked/fixed, 64 KiB cap), require POST, forward, and reply with
//! `adblock::simple_response_head`. When a Kotlin connector is registered
//! (unit tests), forwarding upcalls into it instead of doing HTTP here.

use crate::adblock;
use crate::profile;
use crate::http_io::{
    dial_http_stream, http_request_on_stream, read_chunked_body_strict, AnyStream,
    ChunkedReadError, LineRead, LineReader,
};
use std::io::{Read, Write};
use std::net::TcpStream;
use std::sync::atomic::{AtomicBool, AtomicU64, AtomicUsize, Ordering};
use std::sync::Mutex;
use std::time::{Duration, Instant};

const MAX_HEADER_LINE: usize = 16_384;
const MAX_HEADERS: usize = 64;
const MAX_BODY_BYTES: usize = 65_536;
const MAX_RESPONSE_BYTES: usize = 256 * 1024;
const MAX_CONNECTIONS: usize = 32;
const MAX_CONSECUTIVE_EMPTY_LINES: usize = 16;
const SOCKET_TIMEOUT: Duration = Duration::from_secs(30);
const CONNECT_TIMEOUT: Duration = Duration::from_secs(8);
const READ_TIMEOUT: Duration = Duration::from_secs(8);

#[derive(Debug, Clone)]
pub struct RelayCfg {
    pub upstream_url: String,
    pub firefox_version: String,
    pub android_version: String,
    pub use_upcall: bool,
}

static CONFIG: Mutex<Option<RelayCfg>> = Mutex::new(None);
/// Scoped single-upstream HTTP/1.1 keep-alive socket for OHTTP relay requests.
/// Keeps `rustls::client::Resumption::disabled()` globally intact while letting
/// warmup + subsequent DNS queries share one warm TLS socket (1 RTT steady state).
static IDLE_UPSTREAM: Mutex<Option<(String, AnyStream, Instant)>> = Mutex::new(None);
const KEEPALIVE_MAX_IDLE: Duration = Duration::from_secs(25);
static RUNNING: AtomicBool = AtomicBool::new(false);
static BOUND_PORT: AtomicUsize = AtomicUsize::new(0);
static ACTIVE: AtomicUsize = AtomicUsize::new(0);
static EPOCH: AtomicU64 = AtomicU64::new(0);

struct ActiveGuard;
impl Drop for ActiveGuard {
    fn drop(&mut self) {
        ACTIVE.fetch_sub(1, Ordering::SeqCst);
    }
}

pub fn port() -> u16 {
    BOUND_PORT.load(Ordering::SeqCst) as u16
}

static LIFECYCLE: Mutex<()> = Mutex::new(());

pub fn start(cfg: RelayCfg) -> u16 {
    let warmup_url = if !cfg.use_upcall && cfg.upstream_url.to_ascii_lowercase().starts_with("https://") {
        Some(cfg.upstream_url.clone())
    } else {
        None
    };
    let _life = LIFECYCLE.lock().unwrap_or_else(|e| e.into_inner());
    {
        let mut g = CONFIG.lock().unwrap_or_else(|e| e.into_inner());
        let changed = g
            .as_ref()
            .is_some_and(|prev| prev.upstream_url != cfg.upstream_url);
        *g = Some(cfg);
        if changed {
            *IDLE_UPSTREAM.lock().unwrap_or_else(|e| e.into_inner()) = None;
        }
    }
    if !RUNNING.load(Ordering::SeqCst) {
        let listener = match std::net::TcpListener::bind(("127.0.0.1", 0)) {
            Ok(l) => l,
            Err(_) => return 0,
        };
        let local = match listener.local_addr() {
            Ok(a) => a,
            Err(_) => return 0,
        };
        BOUND_PORT.store(local.port() as usize, Ordering::SeqCst);
        RUNNING.store(true, Ordering::SeqCst);
        let my_epoch = EPOCH.fetch_add(1, Ordering::SeqCst) + 1;
        if std::thread::Builder::new()
            .name("dextop-ohttp-accept".to_string())
            .spawn(move || accept_loop(listener, my_epoch))
            .is_err()
        {
            BOUND_PORT.store(0, Ordering::SeqCst);
            RUNNING.store(false, Ordering::SeqCst);
            return 0;
        }
        if let Some(url) = warmup_url {
            let _ = std::thread::Builder::new()
                .name("dextop-ohttp-warmup".to_string())
                .spawn(move || {
                    if let Ok(stream) = dial_http_stream(&url, CONNECT_TIMEOUT, READ_TIMEOUT) {
                        let mut idle = IDLE_UPSTREAM.lock().unwrap_or_else(|e| e.into_inner());
                        if RUNNING.load(Ordering::SeqCst)
                            && EPOCH.load(Ordering::SeqCst) == my_epoch
                        {
                            *idle = Some((url, stream, Instant::now()));
                        }
                    }
                });
        }
    }
    port()
}

pub fn stop() {
    let wake_port = {
        let _life = LIFECYCLE.lock().unwrap_or_else(|e| e.into_inner());
        EPOCH.fetch_add(1, Ordering::SeqCst);
        RUNNING.store(false, Ordering::SeqCst);
        let p = port();
        BOUND_PORT.store(0, Ordering::SeqCst);
        *CONFIG.lock().unwrap_or_else(|e| e.into_inner()) = None;
        *IDLE_UPSTREAM.lock().unwrap_or_else(|e| e.into_inner()) = None;
        p
    };
    if wake_port != 0 {
        let _ = TcpStream::connect(("127.0.0.1", wake_port));
    }
}

fn accept_loop(listener: std::net::TcpListener, my_epoch: u64) {
    while RUNNING.load(Ordering::SeqCst) && EPOCH.load(Ordering::SeqCst) == my_epoch {
        match listener.accept() {
            Ok((stream, _)) => {
                if !RUNNING.load(Ordering::SeqCst) || EPOCH.load(Ordering::SeqCst) != my_epoch {
                    break;
                }
                if ACTIVE.fetch_add(1, Ordering::SeqCst) >= MAX_CONNECTIONS {
                    ACTIVE.fetch_sub(1, Ordering::SeqCst);
                    let mut s = stream;
                    write_simple(&mut s, 503, "Service Unavailable", "text/plain", &[], true);
                    continue;
                }
                let guard = ActiveGuard;
                let _ = std::thread::Builder::new()
                    .name("dextop-ohttp-client".to_string())
                    .spawn(move || {
                        let _guard = guard;
                        handle_client(stream, my_epoch);
                    });
            }
            Err(_) => {
                if !RUNNING.load(Ordering::SeqCst) {
                    break;
                }
                std::thread::sleep(Duration::from_millis(25));
            }
        }
    }
}

fn write_simple(
    writer: &mut TcpStream,
    status: u16,
    reason: &str,
    content_type: &str,
    body: &[u8],
    close: bool,
) {
    let head = adblock::simple_response_head(status as i64, reason, content_type, body.len(), close);
    let _ = writer.write_all(head.as_bytes());
    if !body.is_empty() {
        let _ = writer.write_all(body);
    }
    let _ = writer.flush();
}

fn read_exact_relay(reader: &mut LineReader<TcpStream>, len: usize) -> Result<Vec<u8>, bool> {
    if len > MAX_BODY_BYTES {
        return Err(true);
    }
    let mut buf = vec![0u8; len];
    let mut read = 0;
    while read < len {
        match reader.read(&mut buf[read..]) {
            Ok(0) => return Err(false),
            Ok(n) => read += n,
            Err(e) if e.kind() == std::io::ErrorKind::Interrupted => continue,
            Err(_) => return Err(false),
        }
    }
    Ok(buf)
}

fn handle_client(stream: TcpStream, my_epoch: u64) {
    let _ = stream.set_read_timeout(Some(SOCKET_TIMEOUT));
    let _ = stream.set_write_timeout(Some(SOCKET_TIMEOUT));
    let _ = stream.set_nodelay(true);
    let writer_tcp = match stream.try_clone() {
        Ok(s) => s,
        Err(_) => return,
    };
    let mut reader = LineReader::new(stream, MAX_HEADER_LINE);
    let mut writer = writer_tcp;
    let mut empty_lines = 0usize;

    'conn: loop {
        let request_line = match reader.read_line() {
            LineRead::Line(l) => l,
            _ => break,
        };
        if request_line.is_empty() {
            empty_lines += 1;
            if empty_lines > MAX_CONSECUTIVE_EMPTY_LINES {
                break;
            }
            continue;
        }
        empty_lines = 0;
        let parts: Vec<&str> = request_line.split(' ').collect();
        if parts.len() < 2 {
            write_simple(&mut writer, 400, "Bad Request", "text/plain", &[], true);
            break;
        }
        let mut header_lines: Vec<String> = Vec::new();
        loop {
            match reader.read_line() {
                LineRead::Line(l) => {
                    if l.is_empty() {
                        break;
                    }
                    if header_lines.len() >= MAX_HEADERS {
                        write_simple(&mut writer, 431, "Request Header Fields Too Large", "text/plain", &[], true);
                        break 'conn;
                    }
                    header_lines.push(l);
                }
                _ => break 'conn,
            }
        }
        let head = adblock::parse_relay_request_head(&request_line, &header_lines);
        if !head.parts_ok {
            write_simple(&mut writer, 400, "Bad Request", "text/plain", &[], true);
            break;
        }
        if !head.is_chunked && head.content_length < 0 {
            write_simple(&mut writer, 400, "Bad Request", "text/plain", &[], true);
            break;
        }
        let body = if head.is_chunked {
            match read_chunked_body_strict(&mut reader, MAX_BODY_BYTES) {
                Ok(b) => b,
                Err(ChunkedReadError::TooLarge) => {
                    write_simple(&mut writer, 413, "Payload Too Large", "text/plain", &[], true);
                    break;
                }
                Err(_) => {
                    write_simple(&mut writer, 400, "Bad Request", "text/plain", &[], true);
                    break;
                }
            }
        } else if head.content_length > 0 {
            match read_exact_relay(&mut reader, head.content_length as usize) {
                Ok(b) => b,
                Err(true) => {
                    write_simple(&mut writer, 413, "Payload Too Large", "text/plain", &[], true);
                    break;
                }
                Err(false) => {
                    write_simple(&mut writer, 400, "Bad Request", "text/plain", &[], true);
                    break;
                }
            }
        } else {
            Vec::new()
        };

        if head.method != "POST" {
            write_simple(&mut writer, 405, "Method Not Allowed", "text/plain", &[], true);
            break;
        }

        let cfg = match CONFIG.lock().unwrap_or_else(|e| e.into_inner()).clone() {
            Some(c) => c,
            None => break,
        };
        if cfg.upstream_url.is_empty() {
            write_simple(&mut writer, 503, "Service Unavailable", "text/plain", &[], true);
            break;
        }
        let content_type = head.content_type.clone().unwrap_or_else(|| "message/ohttp-req".to_string());
        let accept = head.accept.clone().unwrap_or_else(|| "message/ohttp-res".to_string());
        let user_agent = profile::relay_user_agent(&cfg.firefox_version, &cfg.android_version);

        let forwarded = if cfg.use_upcall {
            crate::upcall::forward_upstream(
                &cfg.upstream_url,
                &head.method,
                &content_type,
                &accept,
                &user_agent,
                &body,
            )
        } else {
            let req_headers = [
                ("Content-Type".to_string(), content_type.clone()),
                ("Accept".to_string(), accept.clone()),
                ("User-Agent".to_string(), user_agent.clone()),
            ];
            let reused = {
                let mut slot = IDLE_UPSTREAM.lock().unwrap_or_else(|e| e.into_inner());
                let matches = slot.as_ref().is_some_and(|(u, _, ts)| {
                    u == &cfg.upstream_url && ts.elapsed() < KEEPALIVE_MAX_IDLE
                });
                if matches {
                    slot.take().map(|(_, s, _)| s)
                } else {
                    *slot = None;
                    None
                }
            };
            let mut result = reused.and_then(|stream| {
                http_request_on_stream(
                    stream,
                    &head.method,
                    &cfg.upstream_url,
                    &req_headers,
                    &body,
                    MAX_RESPONSE_BYTES,
                )
                .ok()
            });
            if result.is_none() {
                if let Ok(fresh) = dial_http_stream(&cfg.upstream_url, CONNECT_TIMEOUT, READ_TIMEOUT)
                {
                    result = http_request_on_stream(
                        fresh,
                        &head.method,
                        &cfg.upstream_url,
                        &req_headers,
                        &body,
                        MAX_RESPONSE_BYTES,
                    )
                    .ok();
                }
            }
            result.map(|(r, keep)| {
                if let Some(s) = keep {
                    let mut slot = IDLE_UPSTREAM.lock().unwrap_or_else(|e| e.into_inner());
                    if RUNNING.load(Ordering::SeqCst)
                        && EPOCH.load(Ordering::SeqCst) == my_epoch
                    {
                        *slot = Some((cfg.upstream_url.clone(), s, Instant::now()));
                    }
                }
                let ct = r.header("content-type").unwrap_or_else(|| "message/ohttp-res".to_string());
                let reason = if r.reason.is_empty() {
                    if r.status == 200 { "OK".to_string() } else { "Error".to_string() }
                } else {
                    r.reason
                };
                (r.status, reason, ct, r.body)
            })
        };
        let (status, reason, resp_ct, resp_body) = match forwarded {
            Some(v) => v,
            None => {
                write_simple(&mut writer, 502, "Bad Gateway", "text/plain", &[], true);
                break;
            }
        };
        write_simple(&mut writer, status, &reason, &resp_ct, &resp_body, head.close_after);
        if head.close_after {
            break;
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    static TEST_LOCK: Mutex<()> = Mutex::new(());

    #[test]
    fn relay_start_binds_loopback() {
        let _guard = TEST_LOCK.lock().unwrap_or_else(|e| e.into_inner());
        let cfg = RelayCfg {
            upstream_url: "http://127.0.0.1:9/relay".to_string(),
            firefox_version: "161.0".to_string(),
            android_version: "16".to_string(),
            use_upcall: true,
        };
        let p = start(cfg);
        assert!(p > 0);
        stop();
    }

    #[test]
    fn relay_rejects_blank_flood_and_bad_chunked_body() {
        let _guard = TEST_LOCK.lock().unwrap_or_else(|e| e.into_inner());
        let cfg = RelayCfg {
            upstream_url: "http://127.0.0.1:9/relay".to_string(),
            firefox_version: "161.0".to_string(),
            android_version: "16".to_string(),
            use_upcall: true,
        };
        let p = start(cfg);
        assert!(p > 0);

        // Blank-line flood closes connection cleanly.
        let mut s = TcpStream::connect(("127.0.0.1", p)).unwrap();
        let _ = s.set_read_timeout(Some(Duration::from_secs(2)));
        s.write_all(&b"\r\n".repeat(MAX_CONSECUTIVE_EMPTY_LINES + 5)).unwrap();
        let mut buf = [0u8; 64];
        assert_eq!(s.read(&mut buf).unwrap_or(0), 0);

        // Truncated/malformed chunked body returns HTTP 400.
        let mut s2 = TcpStream::connect(("127.0.0.1", p)).unwrap();
        let _ = s2.set_read_timeout(Some(Duration::from_secs(2)));
        s2.write_all(b"POST / HTTP/1.1\r\nHost: 127.0.0.1\r\nTransfer-Encoding: chunked\r\n\r\n+5\r\nhello\r\n0\r\n\r\n").unwrap();
        let mut resp = String::new();
        let _ = s2.read_to_string(&mut resp);
        assert!(resp.starts_with("HTTP/1.1 400 "), "got: {resp}");

        // Oversized chunked body returns HTTP 413.
        let mut s3 = TcpStream::connect(("127.0.0.1", p)).unwrap();
        let _ = s3.set_read_timeout(Some(Duration::from_secs(2)));
        s3.write_all(b"POST / HTTP/1.1\r\nHost: 127.0.0.1\r\nTransfer-Encoding: chunked\r\n\r\n20000\r\n").unwrap();
        let mut resp3 = String::new();
        let _ = s3.read_to_string(&mut resp3);
        assert!(resp3.starts_with("HTTP/1.1 413 "), "got: {resp3}");

        stop();
    }
}
