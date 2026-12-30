//! Loopback proxy listener owned by Rust (moved from LocalProxyBridge.kt).
//!
//! GeckoView is pointed at 127.0.0.1:<port> for HTTP/HTTPS/SOCKS; this
//! listener sniffs the first byte (0x05 = SOCKS5 client, else HTTP proxy
//! client), parses the client head with the existing Rust decision
//! functions, dials the configured upstream strictly through the profile
//! proxy (SOCKS5/SOCKS4a/HTTP CONNECT/HTTPS CONNECT/direct), then splices
//! bytes. Fail-closed when the upstream profile is disabled.

use crate::http_io::{
    read_exact, resolve_first, wrap_tls, AnyStream, DuplexEnd, LineRead, LineReader,
    SharedStream,
};
use crate::profile;
use std::io::{Read, Write};
use std::net::TcpStream;
use std::sync::atomic::{AtomicBool, AtomicU64, AtomicUsize, Ordering};
use std::sync::Mutex;
use std::time::Duration;

const CONNECT_TIMEOUT: Duration = Duration::from_secs(12);
const CLIENT_HANDSHAKE_TIMEOUT: Duration = Duration::from_secs(15);
const RELAY_IDLE_TIMEOUT: Duration = Duration::from_secs(120);
const MAX_HEADER_LINE: usize = 16_384;
const MAX_HEADERS: usize = 128;
const MAX_CONNECTIONS: usize = 96;

#[derive(Debug, Clone, Copy, PartialEq)]
pub enum ProxyKind {
    Direct,
    Socks5,
    Socks4a,
    Http,
    Https,
}

#[derive(Debug, Clone)]
pub struct ProxyCfg {
    pub enabled: bool,
    pub kind: ProxyKind,
    pub host: String,
    pub port: u16,
    pub username: String,
    pub password: String,
}

impl ProxyCfg {
    pub fn has_auth(&self) -> bool {
        !self.username.is_empty() || !self.password.is_empty()
    }
}

static CONFIG: Mutex<Option<ProxyCfg>> = Mutex::new(None);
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

pub fn configure(cfg: ProxyCfg) -> u16 {
    let _life = LIFECYCLE.lock().unwrap_or_else(|e| e.into_inner());
    let enabled = cfg.enabled;
    *CONFIG.lock().unwrap_or_else(|e| e.into_inner()) = if enabled { Some(cfg) } else { None };
    if enabled {
        if !RUNNING.load(Ordering::SeqCst) {
            start_locked();
        }
    } else {
        stop_locked();
        return 0;
    }
    port()
}

pub fn stop() {
    let wake_port = {
        let _life = LIFECYCLE.lock().unwrap_or_else(|e| e.into_inner());
        stop_locked()
    };
    if wake_port != 0 {
        let _ = TcpStream::connect(("127.0.0.1", wake_port));
    }
}

fn stop_locked() -> u16 {
    EPOCH.fetch_add(1, Ordering::SeqCst);
    RUNNING.store(false, Ordering::SeqCst);
    let p = port();
    BOUND_PORT.store(0, Ordering::SeqCst);
    *CONFIG.lock().unwrap_or_else(|e| e.into_inner()) = None;
    p
}

fn start_locked() {
    if RUNNING.load(Ordering::SeqCst) {
        return;
    }
    let listener = match std::net::TcpListener::bind(("127.0.0.1", 0)) {
        Ok(l) => l,
        Err(_) => return,
    };
    let local = match listener.local_addr() {
        Ok(a) => a,
        Err(_) => return,
    };
    BOUND_PORT.store(local.port() as usize, Ordering::SeqCst);
    RUNNING.store(true, Ordering::SeqCst);
    let my_epoch = EPOCH.fetch_add(1, Ordering::SeqCst) + 1;
    if std::thread::Builder::new()
        .name("dextop-proxy-accept".to_string())
        .spawn(move || accept_loop(listener, my_epoch))
        .is_err()
    {
        BOUND_PORT.store(0, Ordering::SeqCst);
        RUNNING.store(false, Ordering::SeqCst);
    }
}

fn accept_loop(listener: std::net::TcpListener, my_epoch: u64) {
    while RUNNING.load(Ordering::SeqCst) && EPOCH.load(Ordering::SeqCst) == my_epoch {
        match listener.accept() {
            Ok((stream, _)) => {
                if !RUNNING.load(Ordering::SeqCst) {
                    break;
                }
                if ACTIVE.fetch_add(1, Ordering::SeqCst) >= MAX_CONNECTIONS {
                    ACTIVE.fetch_sub(1, Ordering::SeqCst);
                    continue;
                }
                let guard = ActiveGuard;
                if let Err(_) = std::thread::Builder::new()
                    .name("dextop-proxy-client".to_string())
                    .spawn(move || {
                        let _guard = guard;
                        handle_client(stream);
                    })
                {
                    // guard drops here and decrements ACTIVE automatically
                }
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

type ClientReader = LineReader<TcpStream>;

fn read_one(reader: &mut ClientReader) -> Option<u8> {
    let mut b = [0u8; 1];
    if reader.read_exact_into(&mut b) == 1 {
        Some(b[0])
    } else {
        None
    }
}

fn read_line_req(reader: &mut ClientReader) -> Option<String> {
    match reader.read_line() {
        LineRead::Line(l) => Some(l),
        _ => None,
    }
}

fn handle_client(stream: TcpStream) {
    let _ = stream.set_nodelay(true);
    let _ = stream.set_read_timeout(Some(CLIENT_HANDSHAKE_TIMEOUT));
    let _ = stream.set_write_timeout(Some(CLIENT_HANDSHAKE_TIMEOUT));
    let client_shutdown = stream.try_clone().ok();
    let writer_tcp = match stream.try_clone() {
        Ok(s) => s,
        Err(_) => return,
    };
    let mut reader = ClientReader::new(stream, MAX_HEADER_LINE);
    let mut first = [0u8; 1];
    if reader.read_exact_into(&mut first) == 0 {
        return;
    }
    let cfg = match CONFIG.lock().unwrap_or_else(|e| e.into_inner()).clone() {
        Some(c) => c,
        None => return,
    };
    if !cfg.enabled {
        return;
    }
    reader.unread(first[0]);
    if first[0] == 0x05 {
        handle_socks5_server(reader, writer_tcp, &cfg, client_shutdown);
    } else {
        handle_http_proxy(reader, writer_tcp, &cfg, client_shutdown);
    }
}

fn copy_shared_idle(
    src: &mut dyn Read,
    dst: &mut dyn Write,
    start: std::time::Instant,
    last_ms: &AtomicU64,
    limit_ms: u64,
) {
    let mut buf = [0u8; 32 * 1024];
    loop {
        match src.read(&mut buf) {
            Ok(0) => break,
            Ok(n) => {
                if dst.write_all(&buf[..n]).is_err() {
                    break;
                }
                last_ms.store(start.elapsed().as_millis() as u64, Ordering::Relaxed);
            }
            Err(e)
                if matches!(
                    e.kind(),
                    std::io::ErrorKind::WouldBlock
                        | std::io::ErrorKind::TimedOut
                        | std::io::ErrorKind::Interrupted
                ) =>
            {
                let now_ms = start.elapsed().as_millis() as u64;
                let prev = last_ms.load(Ordering::Relaxed);
                if now_ms.saturating_sub(prev) > limit_ms {
                    break;
                }
            }
            Err(_) => break,
        }
    }
}

fn splice_io_shared_idle(mut a: DuplexEnd, mut b: DuplexEnd, idle_limit: Duration) {
    use std::sync::Arc;
    use std::time::Instant;

    let ah = a.shutdown.take();
    let bh = b.shutdown.take();
    let ah2 = ah.as_ref().and_then(|s| s.try_clone().ok());
    let bh2 = bh.as_ref().and_then(|s| s.try_clone().ok());
    let start = Instant::now();
    let last_activity_ms = Arc::new(AtomicU64::new(0));
    let last_down = Arc::clone(&last_activity_ms);
    let limit_ms = idle_limit.as_millis() as u64;

    let down = match std::thread::Builder::new()
        .name("dextop-proxy-splice".to_string())
        .spawn(move || {
            copy_shared_idle(&mut b.reader, &mut a.writer, start, &last_down, limit_ms);
            if let Some(s) = &ah {
                let _ = s.shutdown(std::net::Shutdown::Both);
            }
            if let Some(s) = &bh {
                let _ = s.shutdown(std::net::Shutdown::Both);
            }
        }) {
        Ok(h) => h,
        Err(_) => {
            if let Some(s) = &ah2 {
                let _ = s.shutdown(std::net::Shutdown::Both);
            }
            if let Some(s) = &bh2 {
                let _ = s.shutdown(std::net::Shutdown::Both);
            }
            return;
        }
    };
    copy_shared_idle(&mut a.reader, &mut b.writer, start, &last_activity_ms, limit_ms);
    if let Some(s) = &ah2 {
        let _ = s.shutdown(std::net::Shutdown::Both);
    }
    if let Some(s) = &bh2 {
        let _ = s.shutdown(std::net::Shutdown::Both);
    }
    let _ = down.join();
}

fn splice_client_upstream(
    reader: ClientReader,
    writer: TcpStream,
    client_shutdown: Option<TcpStream>,
    upstream: AnyStream,
) {
    let poll_timeout = Duration::from_millis(250);
    let _ = writer.set_read_timeout(Some(poll_timeout));
    let _ = writer.set_write_timeout(Some(RELAY_IDLE_TIMEOUT));
    let client_end = DuplexEnd {
        reader: Box::new(reader),
        writer: Box::new(writer),
        shutdown: client_shutdown,
    };
    match upstream {
        AnyStream::Plain(tcp) => {
            let _ = tcp.set_read_timeout(Some(poll_timeout));
            let _ = tcp.set_write_timeout(Some(RELAY_IDLE_TIMEOUT));
            let up_writer = tcp.try_clone().ok();
            let up_shutdown = tcp.try_clone().ok();
            let up_end = match up_writer {
                Some(w) => DuplexEnd {
                    reader: Box::new(tcp),
                    writer: Box::new(w),
                    shutdown: up_shutdown,
                },
                None => {
                    let _ = tcp.set_read_timeout(Some(Duration::from_millis(100)));
                    let shared = SharedStream::new(AnyStream::Plain(tcp));
                    let shutdown = shared.shutdown_handle();
                    DuplexEnd {
                        reader: Box::new(shared.clone_shared()),
                        writer: Box::new(shared),
                        shutdown,
                    }
                }
            };
            splice_io_shared_idle(client_end, up_end, RELAY_IDLE_TIMEOUT);
        }
        tls_stream => {
            // TLS streams cannot be split into halves; poll with a short
            // read timeout so the shared mutex is released between reads.
            tls_stream.set_timeouts(
                Some(Duration::from_millis(100)),
                Some(RELAY_IDLE_TIMEOUT),
            );
            let upstream_shared = SharedStream::new(tls_stream);
            let up_shutdown = upstream_shared.shutdown_handle();
            let up_end = DuplexEnd {
                reader: Box::new(upstream_shared.clone_shared()),
                writer: Box::new(upstream_shared),
                shutdown: up_shutdown,
            };
            splice_io_shared_idle(client_end, up_end, RELAY_IDLE_TIMEOUT);
        }
    }
}

// --- SOCKS5 server side (the local client is GeckoView) -------------------

fn handle_socks5_server(
    mut reader: ClientReader,
    mut writer: TcpStream,
    cfg: &ProxyCfg,
    client_shutdown: Option<TcpStream>,
) {
    let ver = match read_one(&mut reader) {
        Some(v) => v,
        None => return,
    };
    let n_methods = match read_one(&mut reader) {
        Some(v) => v,
        None => return,
    };
    if !(ver == 0x05 && n_methods > 0) {
        return;
    }
    let mut methods_buf = [0u8; 255];
    let methods = &mut methods_buf[..n_methods as usize];
    if reader.read_exact_into(methods) < methods.len() {
        return;
    }
    if writer.write_all(&[0x05, 0x00]).is_err() || writer.flush().is_err() {
        return;
    }
    let hdr = match read_exact(&mut reader, 4) {
        Ok(h) => h,
        Err(_) => return,
    };
    let target_host: String = match profile::socks5_client_request_decision(&hdr) {
        profile::Socks5ClientDecision::Close => return,
        profile::Socks5ClientDecision::CmdUnsupported => {
            let _ = writer.write_all(&profile::socks5_reply_bytes(0x07));
            let _ = writer.flush();
            return;
        }
        profile::Socks5ClientDecision::AddrUnsupported => {
            let _ = writer.write_all(&profile::socks5_reply_bytes(0x08));
            let _ = writer.flush();
            return;
        }
        profile::Socks5ClientDecision::NeedIpv4 => {
            match read_exact(&mut reader, 4) {
                Ok(b) => format!("{}.{}.{}.{}", b[0], b[1], b[2], b[3]),
                Err(_) => return,
            }
        }
        profile::Socks5ClientDecision::NeedDomain => {
            let len = match read_one(&mut reader) {
                Some(v) => v as usize,
                None => return,
            };
            match read_exact(&mut reader, len) {
                Ok(b) => profile::socks5_domain(&b),
                Err(_) => return,
            }
        }
        profile::Socks5ClientDecision::NeedIpv6 => {
            match read_exact(&mut reader, 16) {
                Ok(b) => {
                    let mut arr = [0u8; 16];
                    arr.copy_from_slice(&b);
                    std::net::Ipv6Addr::from(arr).to_string()
                }
                Err(_) => return,
            }
        }
    };
    let port_bytes = match read_exact(&mut reader, 2) {
        Ok(b) => b,
        Err(_) => return,
    };
    let target_port = u16::from_be_bytes([port_bytes[0], port_bytes[1]]);
    match open_proxied(&target_host, target_port, cfg) {
        Ok(upstream) => {
            if writer.write_all(&profile::socks5_reply_bytes(0x00)).is_err() {
                return;
            }
            let _ = writer.flush();
            splice_client_upstream(reader, writer, client_shutdown, upstream);
        }
        Err(_) => {
            let _ = writer.write_all(&profile::socks5_reply_bytes(0x05));
            let _ = writer.flush();
        }
    }
}

// --- HTTP proxy side --------------------------------------------------------

fn write_http_error(writer: &mut TcpStream, code: i64, reason: &str) {
    let text = profile::http_error_response(code, reason);
    let _ = writer.write_all(text.as_bytes());
    let _ = writer.flush();
}

fn has_upgrade_header(headers: &[(String, String)]) -> bool {
    headers.iter().any(|(k, _)| k.eq_ignore_ascii_case("Upgrade"))
}

fn format_http_proxy_forward_head(
    request_line: &str,
    headers: &[(String, String)],
    auth_header: Option<&str>,
) -> String {
    let mut req = String::new();
    req.push_str(request_line);
    req.push_str("\r\n");
    let is_upgrade = has_upgrade_header(headers);
    for (k, v) in headers {
        if k.eq_ignore_ascii_case("Proxy-Authorization")
            || k.eq_ignore_ascii_case("Connection")
            || k.eq_ignore_ascii_case("Proxy-Connection")
            || k.eq_ignore_ascii_case("Keep-Alive")
        {
            continue;
        }
        req.push_str(&format!("{k}: {v}\r\n"));
    }
    if let Some(auth) = auth_header {
        req.push_str(&format!("Proxy-Authorization: {auth}\r\n"));
    }
    if is_upgrade {
        req.push_str("Connection: Upgrade\r\n");
    } else {
        req.push_str("Connection: close\r\n");
    }
    req.push_str("\r\n");
    req
}

fn format_socks_forward_head(
    method: &str,
    origin_path: &str,
    version: &str,
    headers: &[(String, String)],
    target_host: &str,
    target_port: u16,
) -> String {
    let mut req = String::new();
    req.push_str(&format!("{method} {origin_path} {version}\r\n"));
    let is_upgrade = has_upgrade_header(headers);
    let mut has_host = false;
    for (k, v) in headers {
        if k.eq_ignore_ascii_case("Proxy-Connection")
            || k.eq_ignore_ascii_case("Proxy-Authorization")
            || k.eq_ignore_ascii_case("Connection")
            || k.eq_ignore_ascii_case("Keep-Alive")
        {
            continue;
        }
        if k.eq_ignore_ascii_case("Host") {
            has_host = true;
        }
        req.push_str(&format!("{k}: {v}\r\n"));
    }
    if !has_host {
        let bracketed = if target_host.contains(':') && !target_host.starts_with('[') {
            format!("[{target_host}]")
        } else {
            target_host.to_string()
        };
        req.push_str(&format!("Host: {bracketed}"));
        if target_port != 80 {
            req.push_str(&format!(":{target_port}"));
        }
        req.push_str("\r\n");
    }
    if is_upgrade {
        req.push_str("Connection: Upgrade\r\n");
    } else {
        req.push_str("Connection: close\r\n");
    }
    req.push_str("\r\n");
    req
}

fn handle_http_proxy(
    mut reader: ClientReader,
    mut writer: TcpStream,
    cfg: &ProxyCfg,
    client_shutdown: Option<TcpStream>,
) {
    let request_line = match read_line_req(&mut reader) {
        Some(l) => l,
        None => return,
    };
    let parts: Vec<&str> = request_line.split(' ').collect();
    if parts.len() < 3 {
        write_http_error(&mut writer, 400, "Bad Request");
        return;
    }
    let mut header_lines: Vec<String> = Vec::new();
    loop {
        match read_line_req(&mut reader) {
            Some(l) => {
                if l.is_empty() {
                    break;
                }
                if header_lines.len() >= MAX_HEADERS {
                    write_http_error(&mut writer, 431, "Request Header Fields Too Large");
                    return;
                }
                header_lines.push(l);
            }
            None => return,
        }
    }
    let head = profile::parse_proxy_request_head(&request_line, &header_lines);
    if !head.parts_ok {
        write_http_error(&mut writer, 400, "Bad Request");
        return;
    }

    if head.method == "CONNECT" {
        let (target_host, target_port) = match profile::parse_connect_target(&head.target) {
            Some((h, p)) => (h, p as u16),
            None => {
                write_http_error(&mut writer, 400, "Bad Request");
                return;
            }
        };
        match open_proxied(&target_host, target_port, cfg) {
            Ok(upstream) => {
                if writer
                    .write_all(b"HTTP/1.1 200 Connection Established\r\n\r\n")
                    .is_err()
                {
                    return;
                }
                let _ = writer.flush();
                splice_client_upstream(reader, writer, client_shutdown, upstream);
            }
            Err(_) => write_http_error(&mut writer, 502, "Bad Gateway"),
        }
        return;
    }

    if cfg.kind == ProxyKind::Http || cfg.kind == ProxyKind::Https {
        // Plain HTTP forwarded verbatim (absolute-form) to the HTTP proxy.
        match connect_raw_upstream(cfg, cfg.kind == ProxyKind::Https) {
            Ok(mut upstream) => {
                let auth = if cfg.has_auth() {
                    Some(profile::basic_auth_header(&cfg.username, &cfg.password))
                } else {
                    None
                };
                let req = format_http_proxy_forward_head(
                    &request_line,
                    &head.headers,
                    auth.as_deref(),
                );
                if upstream.write_all(req.as_bytes()).is_err() {
                    return;
                }
                let _ = upstream.flush();
                splice_client_upstream(reader, writer, client_shutdown, upstream);
            }
            Err(_) => write_http_error(&mut writer, 502, "Bad Gateway"),
        }
        return;
    }

    // Plain HTTP forwarded origin-form through a SOCKS upstream.
    let (target_host, target_port, origin_path) =
        match parse_origin_target(&head.target, &head.headers) {
            Some(v) => v,
            None => {
                write_http_error(&mut writer, 400, "Bad Request");
                return;
            }
        };
    match open_proxied(&target_host, target_port, cfg) {
        Ok(mut upstream) => {
            let req = format_socks_forward_head(
                &head.method,
                &origin_path,
                &head.version,
                &head.headers,
                &target_host,
                target_port,
            );
            if upstream.write_all(req.as_bytes()).is_err() {
                return;
            }
            let _ = upstream.flush();
            splice_client_upstream(reader, writer, client_shutdown, upstream);
        }
        Err(_) => write_http_error(&mut writer, 502, "Bad Gateway"),
    }
}

/// Absolute-form target parsing mirroring the Kotlin URI/Host-header logic.
/// Returns (host, port, origin-form path+query).
fn parse_origin_target(
    target: &str,
    headers: &[(String, String)],
) -> Option<(String, u16, String)> {
    let host_header = headers
        .iter()
        .find(|(k, _)| k.eq_ignore_ascii_case("Host"))
        .map(|(_, v)| v.clone());
    if let Ok(parsed) = crate::http_io::parse_url(target) {
        let port = parsed.port;
        return Some((parsed.host, port, parsed.path_query));
    }
    let host_value = host_header?;
    let (host, port) = parse_host_header(&host_value);
    let origin = if target.is_empty() { "/".to_string() } else { target.to_string() };
    Some((host, port, origin))
}

fn parse_host_header(value: &str) -> (String, u16) {
    let v = value.trim();
    if let Some(rest) = v.strip_prefix('[') {
        if let Some(end) = rest.find(']') {
            let host = &rest[..end];
            let port = rest[end + 1..]
                .strip_prefix(':')
                .and_then(|p| p.parse().ok())
                .unwrap_or(80);
            return (host.to_string(), port);
        }
    }
    match v.rsplit_once(':') {
        Some((h, p)) => match p.parse::<u16>() {
            Ok(port) if port > 0 => (h.to_string(), port),
            _ => (v.to_string(), 80),
        },
        None => (v.to_string(), 80),
    }
}

// --- upstream dialing ---------------------------------------------------------

pub fn open_proxied(target_host: &str, target_port: u16, cfg: &ProxyCfg) -> Result<AnyStream, String> {
    let clean = target_host.trim();
    if clean.is_empty() || !(1..=65535).contains(&target_port) {
        return Err(format!("Invalid target endpoint {target_host}:{target_port}"));
    }
    if !cfg.enabled {
        return Err("Proxy listener disabled: direct fallback blocked".to_string());
    }
    match cfg.kind {
        ProxyKind::Direct => Err("Proxy misconfigured: direct fallback blocked".to_string()),
        ProxyKind::Socks5 => open_via_socks5(clean, target_port, cfg),
        ProxyKind::Socks4a => open_via_socks4a(clean, target_port, cfg),
        ProxyKind::Http => open_via_http_connect(clean, target_port, cfg, false),
        ProxyKind::Https => open_via_http_connect(clean, target_port, cfg, true),
    }
}

fn connect_raw_upstream(cfg: &ProxyCfg, use_tls: bool) -> Result<AnyStream, String> {
    let tcp = resolve_first(cfg.host.trim(), cfg.port, CONNECT_TIMEOUT)?;
    let _ = tcp.set_read_timeout(Some(CONNECT_TIMEOUT));
    let _ = tcp.set_write_timeout(Some(CONNECT_TIMEOUT));
    if !use_tls {
        return Ok(AnyStream::Plain(tcp));
    }
    wrap_tls(tcp, cfg.host.trim())
}

fn open_via_socks5(target_host: &str, target_port: u16, cfg: &ProxyCfg) -> Result<AnyStream, String> {
    let mut socket = connect_raw_upstream(cfg, false)?;
    socket
        .write_all(&profile::socks5_greeting_bytes(cfg.has_auth()))
        .map_err(|e| format!("socks5 greeting write: {e}"))?;
    socket.flush().map_err(|e| format!("socks5 greeting flush: {e}"))?;
    let mut one = [0u8; 1];
    let mut read_byte = |s: &mut AnyStream| -> Result<u8, String> {
        match s.read(&mut one) {
            Ok(1) => Ok(one[0]),
            _ => Err("SOCKS5 upstream closed".to_string()),
        }
    };
    let ver = read_byte(&mut socket)?;
    let method = read_byte(&mut socket)?;
    if ver != 0x05 {
        return Err(format!("Upstream proxy is not SOCKS5 (ver={ver})"));
    }
    match method {
        0x00 => {}
        0x02 => {
            let auth = profile::socks5_auth_bytes(&cfg.username, &cfg.password)
                .ok_or("SOCKS5 credentials exceed 255 bytes")?;
            socket.write_all(&auth).map_err(|e| format!("socks5 auth write: {e}"))?;
            socket.flush().map_err(|e| format!("socks5 auth flush: {e}"))?;
            let auth_ver = read_byte(&mut socket)?;
            let auth_status = read_byte(&mut socket)?;
            if auth_ver != 0x01 || auth_status != 0x00 {
                return Err(format!("SOCKS5 authentication failed (status={auth_status})"));
            }
        }
        0xFF => return Err("SOCKS5 proxy rejected authentication methods".to_string()),
        other => return Err(format!("Unsupported SOCKS5 auth method: {other}")),
    }
    let req = profile::socks5_connect_request(target_host, target_port as i64)
        .ok_or("Target hostname too long for SOCKS5")?;
    socket.write_all(&req).map_err(|e| format!("socks5 connect write: {e}"))?;
    socket.flush().map_err(|e| format!("socks5 connect flush: {e}"))?;
    let rep = read_exact(&mut socket, 4)?;
    if rep[0] != 0x05 {
        return Err("Invalid SOCKS5 reply version".to_string());
    }
    let rep_code = rep[1];
    if rep_code != 0x00 {
        return Err(format!("SOCKS5 CONNECT failed (code=0x{rep_code:x})"));
    }
    match rep[3] {
        0x01 => {
            read_exact(&mut socket, 6)?;
        }
        0x03 => {
            let len = read_byte(&mut socket)? as usize;
            read_exact(&mut socket, len + 2)?;
        }
        0x04 => {
            read_exact(&mut socket, 18)?;
        }
        other => return Err(format!("Unknown SOCKS5 reply ATYP={other}")),
    }
    Ok(socket)
}

fn open_via_socks4a(target_host: &str, target_port: u16, cfg: &ProxyCfg) -> Result<AnyStream, String> {
    let mut socket = connect_raw_upstream(cfg, false)?;
    let req = profile::socks4a_request(target_host, target_port as i64, &cfg.username);
    if req.is_empty() {
        return Err("socks4a invalid request target or credentials".into());
    }
    socket.write_all(&req).map_err(|e| format!("socks4a write: {e}"))?;
    socket.flush().map_err(|e| format!("socks4a flush: {e}"))?;
    let reply = read_exact(&mut socket, 8)?;
    if reply[1] != 0x5A {
        return Err(format!("SOCKS4a CONNECT rejected (code={})", reply[1]));
    }
    Ok(socket)
}

fn open_via_http_connect(
    target_host: &str,
    target_port: u16,
    cfg: &ProxyCfg,
    use_tls: bool,
) -> Result<AnyStream, String> {
    let mut socket = connect_raw_upstream(cfg, use_tls)?;
    let auth_header = if cfg.has_auth() {
        Some(profile::basic_auth_header(&cfg.username, &cfg.password))
    } else {
        None
    };
    let req = profile::http_connect_request(target_host, target_port as i64, auth_header.as_deref());
    socket.write_all(&req).map_err(|e| format!("http connect write: {e}"))?;
    socket.flush().map_err(|e| format!("http connect flush: {e}"))?;
    let (code, status_line) = crate::http_io::read_connect_response_unbuffered(
        &mut socket,
        MAX_HEADER_LINE,
        MAX_HEADERS,
    )?;
    if !(200..=299).contains(&code) {
        return Err(format!("HTTP proxy CONNECT failed: {status_line}"));
    }
    Ok(socket)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn proxy_kind_and_host_header_parse() {
        assert_eq!(parse_host_header("example.com"), ("example.com".to_string(), 80));
        assert_eq!(parse_host_header("example.com:8443"), ("example.com".to_string(), 8443));
        assert_eq!(parse_host_header("[::1]:8080"), ("::1".to_string(), 8080));
        let cfg = ProxyCfg {
            enabled: true,
            kind: ProxyKind::Socks5,
            host: "127.0.0.1".into(),
            port: 1080,
            username: String::new(),
            password: String::new(),
        };
        assert!(!cfg.has_auth());
        assert!(open_proxied("", 80, &cfg).is_err());
        assert!(open_proxied("example.com", 0, &cfg).is_err());
    }

    #[test]
    fn upgrade_header_preserved_and_open_proxied_fails_closed() {
        let ws_headers = vec![
            ("Host".to_string(), "example.com".to_string()),
            ("Connection".to_string(), "keep-alive, Upgrade".to_string()),
            ("Upgrade".to_string(), "websocket".to_string()),
        ];
        let http_head = format_http_proxy_forward_head(
            "GET http://example.com/ws HTTP/1.1",
            &ws_headers,
            None,
        );
        assert!(http_head.contains("Connection: Upgrade\r\n"));
        assert!(!http_head.contains("Connection: close\r\n"));

        let socks_head = format_socks_forward_head("GET", "/ws", "HTTP/1.1", &ws_headers, "example.com", 80);
        assert!(socks_head.contains("Connection: Upgrade\r\n"));
        assert!(!socks_head.contains("Connection: close\r\n"));

        let plain_headers = vec![("Host".to_string(), "example.com".to_string())];
        let plain_head = format_socks_forward_head("GET", "/", "HTTP/1.1", &plain_headers, "example.com", 80);
        assert!(plain_head.contains("Connection: close\r\n"));

        let disabled = ProxyCfg {
            enabled: false,
            kind: ProxyKind::Socks5,
            host: "127.0.0.1".into(),
            port: 1080,
            username: String::new(),
            password: String::new(),
        };
        assert!(open_proxied("127.0.0.1", 80, &disabled).is_err());
        let direct = ProxyCfg {
            enabled: true,
            kind: ProxyKind::Direct,
            host: String::new(),
            port: 0,
            username: String::new(),
            password: String::new(),
        };
        assert!(open_proxied("127.0.0.1", 80, &direct).is_err());
    }

    #[test]
    fn unidirectional_stream_survives_shared_idle_timeout() {
        let (a_r, mut a_w) = (
            std::net::TcpListener::bind(("127.0.0.1", 0)).unwrap(),
            Option::<TcpStream>::None,
        );
        let port = a_r.local_addr().unwrap().port();
        let srv = std::thread::spawn(move || a_r.accept().unwrap().0);
        let client_sock = TcpStream::connect(("127.0.0.1", port)).unwrap();
        let srv_sock = srv.join().unwrap();
        let _ = a_w.replace(srv_sock.try_clone().unwrap());

        let b_l = std::net::TcpListener::bind(("127.0.0.1", 0)).unwrap();
        let b_port = b_l.local_addr().unwrap().port();
        let srv2 = std::thread::spawn(move || b_l.accept().unwrap().0);
        let up_sock = TcpStream::connect(("127.0.0.1", b_port)).unwrap();
        let mut up_peer = srv2.join().unwrap();

        let _ = client_sock.set_read_timeout(Some(Duration::from_millis(50)));
        let _ = up_sock.set_read_timeout(Some(Duration::from_millis(50)));
        let end_a = DuplexEnd {
            reader: Box::new(client_sock.try_clone().unwrap()),
            writer: Box::new(client_sock.try_clone().unwrap()),
            shutdown: client_sock.try_clone().ok(),
        };
        let end_b = DuplexEnd {
            reader: Box::new(up_sock.try_clone().unwrap()),
            writer: Box::new(up_sock.try_clone().unwrap()),
            shutdown: up_sock.try_clone().ok(),
        };
        let splicer = std::thread::spawn(move || {
            splice_io_shared_idle(end_a, end_b, Duration::from_millis(220));
        });
        let mut client_peer = a_w.take().unwrap();
        let _ = client_peer.set_read_timeout(Some(Duration::from_secs(2)));
        // Send unidirectional chunks every 80ms for ~320ms (> 220ms idle limit).
        for _ in 0..4 {
            std::thread::sleep(Duration::from_millis(80));
            up_peer.write_all(b"x").unwrap();
            let mut got = [0u8; 1];
            client_peer.read_exact(&mut got).unwrap();
            assert_eq!(got, [b'x']);
        }
        drop(up_peer);
        drop(client_peer);
        let _ = splicer.join();
    }
}
