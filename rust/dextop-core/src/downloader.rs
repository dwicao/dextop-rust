//! Direct HTTP(S) download engine (port of the HttpURLConnection transport
//! in `MultiConnectionDownloader.kt`): probe, parallel Range chunks with
//! pause/resume chunk-meta persistence, redirects, loopback profile-proxy
//! routing, and progress sampling.
//!
//! The Gecko-executor transport stays in Kotlin: `fetchWithGecko` runs
//! inside Gecko's networking stack, which owns the session cookie jar and
//! private-mode isolation. This engine is used when no Gecko runtime is
//! attached (the path that previously fell back to HttpURLConnection).

use crate::download_planner::{
    compute_chunks, expand_work_blocks, header_ignore_case, is_unexpected_html_response,
    is_valid_resume_chunk_set, mirrors_are_same_file, parse_content_range_strict,
    parse_content_range_total, redirect_decision, sum_downloaded_bytes, DownloadChunk, RateBucket,
    RedirectDecision, MIN_CHUNK_SIZE_BYTES,
};
use crate::http_io::{
    parse_body_framing, parse_chunk_size_strict_u64, parse_url, read_connect_response_unbuffered,
    resolve_first, wrap_tls, AnyStream, BodyFraming, LineRead, LineReader, MAX_CHUNK_TRAILERS,
};
use rustc_hash::FxHashMap;
use std::io::{Read, Write};
use std::net::TcpStream;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicI64, AtomicU64, AtomicU8, Ordering};
use std::sync::{Arc, Condvar, Mutex, MutexGuard};
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

const CONNECT_TIMEOUT: Duration = Duration::from_secs(15);
const READ_TIMEOUT: Duration = Duration::from_secs(30);
const WRITE_TIMEOUT: Duration = Duration::from_secs(30);
const BUFFER_SIZE: usize = 64 * 1024;
const MAX_REDIRECTS: i64 = 6;
const MAX_META_BYTES: u64 = 256 * 1024;
const MAX_TERMINAL_JOBS: usize = 16;
const META_SAVE_INTERVAL_MS: i64 = 5_000;
const MAX_INTERIM_RESPONSES: usize = 5;

fn lock_ok<T>(m: &Mutex<T>) -> MutexGuard<'_, T> {
    m.lock().unwrap_or_else(|e| e.into_inner())
}

const CTRL_RUN: u8 = 0;
const CTRL_PAUSE: u8 = 1;
const CTRL_CANCEL: u8 = 2;
const CTRL_ERROR: u8 = 3;

#[derive(Debug, Clone)]
pub struct DlError {
    pub message: String,
    /// "" (generic IOException), "timeout", "connect", "unknownHost",
    /// "socket", "eof", "protocol", "tls" — mapped by Kotlin to the same
    /// exception types the HttpURLConnection path produced, so the
    /// auto-retry classifier sees identical inputs.
    pub kind: &'static str,
}

impl DlError {
    fn new(message: impl Into<String>, kind: &'static str) -> Self {
        DlError {
            message: message.into(),
            kind,
        }
    }
    fn http(code: u16) -> Self {
        DlError::new(format!("HTTP {code}"), "")
    }
    fn io(e: &std::io::Error) -> Self {
        let msg = e.to_string();
        let kind = match e.kind() {
            std::io::ErrorKind::TimedOut | std::io::ErrorKind::WouldBlock => "timeout",
            std::io::ErrorKind::ConnectionRefused => "connect",
            std::io::ErrorKind::UnexpectedEof => "eof",
            _ => {
                if msg.contains("lookup") || msg.contains("name resolution") {
                    "unknownHost"
                } else if msg.contains("timed out") {
                    "timeout"
                } else if msg.contains("Connection refused") {
                    "connect"
                } else {
                    "socket"
                }
            }
        };
        DlError::new(msg, kind)
    }
}

#[derive(Debug, Clone, Copy, PartialEq)]
enum JobState {
    Running,
    Paused,
    Done,
    Failed,
}

impl JobState {
    fn name(&self) -> &'static str {
        match self {
            JobState::Running => "RUNNING",
            JobState::Paused => "PAUSED",
            JobState::Done => "DONE",
            JobState::Failed => "FAILED",
        }
    }
}

pub struct StartArgs {
    pub id: i64,
    pub url: String,
    pub part_path: String,
    pub meta_path: String,
    pub headers: Vec<(String, String)>,
    pub expected_filename: String,
    pub expected_mime: String,
    pub proxy_host: String,
    pub proxy_port: u16,
    pub proxy_type: String,
    pub default_user_agent: String,
    /// Global speed cap (bytes/sec, 0 = unlimited), shared across jobs.
    pub speed_limit_bps: i64,
    /// Per-download speed cap (bytes/sec, 0 = unlimited).
    pub per_download_bps: i64,
    /// Alternate URLs of the same file (mirrors), verified at probe time.
    pub mirror_urls: Vec<String>,
    /// Parallel connections per download (clamped 1..=32 in start()).
    pub max_connections: i64,
}

pub struct Job {
    id: i64,
    url: String,
    part_path: PathBuf,
    meta_path: PathBuf,
    headers: Vec<(String, String)>,
    expected_filename: String,
    expected_mime: String,
    proxy_host: String,
    proxy_port: u16,
    proxy_type: String,
    default_user_agent: String,
    mirror_urls: Vec<String>,
    per_download_bps: i64,
    per_bucket: Mutex<RateBucket>,
    max_connections: i64,
    sources: Mutex<Vec<String>>,

    control: AtomicU8,
    state: Mutex<JobState>,
    error: Mutex<Option<DlError>>,
    chunks: Mutex<Vec<DownloadChunk>>,
    total_bytes: AtomicI64,
    supports_range: AtomicBool2,
    connections: AtomicI64,
    final_url: Mutex<String>,
    etag: Mutex<String>,
    content_type: Mutex<String>,
    active_mime: Mutex<String>,
    meta_decided: AtomicBool2,
    session_bytes: AtomicI64,
    sample: Mutex<(Instant, i64, i64)>,
    last_meta_save_ms: AtomicI64,
    next_socket_id: AtomicU64,
    sockets: Mutex<FxHashMap<u64, TcpStream>>,
    finished: (Mutex<bool>, Condvar),
}

// Plain AtomicBool alias kept local to avoid a second import group above.
type AtomicBool2 = std::sync::atomic::AtomicBool;

static JOBS: Mutex<Option<FxHashMap<i64, Arc<Job>>>> = Mutex::new(None);

/// Shared global speed limiter state (rate set from the latest `start`).
static GLOBAL_RATE_BPS: AtomicI64 = AtomicI64::new(0);
static GLOBAL_BUCKET: Mutex<RateBucket> = Mutex::new(RateBucket::new());
static META_TMP_SEQ: AtomicU64 = AtomicU64::new(0);

fn with_jobs<R>(f: impl FnOnce(&mut FxHashMap<i64, Arc<Job>>) -> R) -> R {
    let mut g = lock_ok(&JOBS);
    if g.is_none() {
        *g = Some(FxHashMap::default());
    }
    f(g.as_mut().unwrap())
}

fn prune_terminal_jobs(m: &mut FxHashMap<i64, Arc<Job>>) {
    let terminal_ids: Vec<i64> = m
        .iter()
        .filter(|(_, job)| !matches!(*lock_ok(&job.state), JobState::Running))
        .map(|(id, _)| *id)
        .collect();
    if terminal_ids.len() > MAX_TERMINAL_JOBS {
        let drop_count = terminal_ids.len() - MAX_TERMINAL_JOBS;
        for id in terminal_ids.into_iter().take(drop_count) {
            m.remove(&id);
        }
    }
    if m.is_empty() && m.capacity() > 16 {
        m.shrink_to_fit();
    }
}

pub fn remove(id: i64) -> bool {
    with_jobs(|m| {
        let removed = m.remove(&id).is_some();
        if m.is_empty() && m.capacity() > 16 {
            m.shrink_to_fit();
        }
        removed
    })
}

pub fn get_job(id: i64) -> Option<Arc<Job>> {
    with_jobs(|m| m.get(&id).cloned())
}

fn now_ms() -> i64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as i64)
        .unwrap_or(0)
}

impl Job {
    fn control(&self) -> u8 {
        self.control.load(Ordering::SeqCst)
    }
    fn is_running(&self) -> bool {
        self.control() == CTRL_RUN
    }
    fn register_socket(&self, handle: Option<TcpStream>) -> Option<u64> {
        let s = handle?;
        if !self.is_running() {
            let _ = s.shutdown(std::net::Shutdown::Both);
            return None;
        }
        let id = self.next_socket_id.fetch_add(1, Ordering::Relaxed);
        lock_ok(&self.sockets).insert(id, s);
        if !self.is_running() {
            if let Some(s) = lock_ok(&self.sockets).remove(&id) {
                let _ = s.shutdown(std::net::Shutdown::Both);
            }
            return None;
        }
        Some(id)
    }
    fn unregister_socket(&self, id: Option<u64>) {
        if let Some(id) = id {
            let mut g = lock_ok(&self.sockets);
            g.remove(&id);
            if g.is_empty() && g.capacity() > 8 {
                g.shrink_to_fit();
            }
        }
    }
    fn shutdown_sockets(&self) {
        let handles: FxHashMap<u64, TcpStream> = {
            let mut g = lock_ok(&self.sockets);
            let taken = std::mem::take(&mut *g);
            g.shrink_to_fit();
            taken
        };
        for (_, s) in handles {
            let _ = s.shutdown(std::net::Shutdown::Both);
        }
    }
    fn mark_finished(&self) {
        let (lock, cvar) = &self.finished;
        let mut done = lock_ok(lock);
        *done = true;
        cvar.notify_all();
    }
    fn wait_finished(&self, timeout: Duration) {
        let (lock, cvar) = &self.finished;
        let deadline = Instant::now() + timeout;
        let mut done = lock_ok(lock);
        while !*done {
            let remaining = deadline.saturating_duration_since(Instant::now());
            if remaining.is_zero() {
                break;
            }
            let (guard, wait_res) = cvar
                .wait_timeout(done, remaining)
                .unwrap_or_else(|e| e.into_inner());
            done = guard;
            if wait_res.timed_out() {
                break;
            }
        }
    }
    fn set_error(&self, err: DlError) {
        {
            let mut slot = lock_ok(&self.error);
            if slot.is_none() {
                *slot = Some(err);
            }
        }
        if self.control() == CTRL_RUN {
            self.control.store(CTRL_ERROR, Ordering::SeqCst);
        }
        self.shutdown_sockets();
    }
    fn progress_downloaded(&self) -> i64 {
        let chunks = lock_ok(&self.chunks);
        sum_downloaded_bytes(&chunks)
    }
    fn sample_speed(&self) -> i64 {
        let mut sample = lock_ok(&self.sample);
        let (t, bytes_at_sample, last_speed) = &mut *sample;
        let elapsed_ms = t.elapsed().as_millis() as i64;
        if elapsed_ms >= 500 {
            let current = self.session_bytes.load(Ordering::Relaxed);
            *last_speed = (current - *bytes_at_sample) * 1000 / elapsed_ms.max(1);
            *t = Instant::now();
            *bytes_at_sample = current;
        }
        *last_speed
    }
}

pub fn start(args: StartArgs) -> Result<(), String> {
    GLOBAL_RATE_BPS.store(args.speed_limit_bps, Ordering::SeqCst);
    if let Some(old) = with_jobs(|m| m.remove(&args.id)) {
        old.control.store(CTRL_CANCEL, Ordering::SeqCst);
        old.shutdown_sockets();
        old.wait_finished(Duration::from_secs(5));
    }
    let job = Arc::new(Job {
        id: args.id,
        url: args.url,
        part_path: PathBuf::from(&args.part_path),
        meta_path: PathBuf::from(&args.meta_path),
        headers: args.headers,
        expected_filename: args.expected_filename,
        expected_mime: args.expected_mime,
        proxy_host: args.proxy_host,
        proxy_port: args.proxy_port,
        proxy_type: args.proxy_type,
        default_user_agent: args.default_user_agent,
        mirror_urls: args.mirror_urls,
        per_download_bps: args.per_download_bps,
        per_bucket: Mutex::new(RateBucket::new()),
        max_connections: args.max_connections.clamp(1, 32),
        sources: Mutex::new(Vec::new()),
        control: AtomicU8::new(CTRL_RUN),
        state: Mutex::new(JobState::Running),
        error: Mutex::new(None),
        chunks: Mutex::new(Vec::new()),
        total_bytes: AtomicI64::new(-1),
        supports_range: AtomicBool2::new(false),
        connections: AtomicI64::new(1),
        final_url: Mutex::new(String::new()),
        etag: Mutex::new(String::new()),
        content_type: Mutex::new(String::new()),
        active_mime: Mutex::new(String::new()),
        meta_decided: AtomicBool2::new(false),
        session_bytes: AtomicI64::new(0),
        sample: Mutex::new((Instant::now(), 0, 0)),
        last_meta_save_ms: AtomicI64::new(0),
        next_socket_id: AtomicU64::new(1),
        sockets: Mutex::new(FxHashMap::default()),
        finished: (Mutex::new(false), Condvar::new()),
    });
    with_jobs(|m| {
        prune_terminal_jobs(m);
        m.insert(args.id, job.clone());
    });
    let runner = job.clone();
    if let Err(e) = std::thread::Builder::new()
        .name(format!("dextop-download-{}", args.id))
        .spawn(move || run_job(runner))
    {
        with_jobs(|m| {
            m.remove(&args.id);
        });
        return Err(format!("failed to spawn download thread: {e}"));
    }
    Ok(())
}

pub fn pause(id: i64) {
    if let Some(job) = get_job(id) {
        if job.control() == CTRL_RUN {
            job.control.store(CTRL_PAUSE, Ordering::SeqCst);
        }
        job.shutdown_sockets();
    }
}

pub fn cancel(id: i64) -> bool {
    let job = with_jobs(|m| m.remove(&id));
    match job {
        Some(job) => {
            job.control.store(CTRL_CANCEL, Ordering::SeqCst);
            job.shutdown_sockets();
            true
        }
        None => false,
    }
}

pub fn status(id: i64) -> Option<serde_json::Value> {
    let job = get_job(id)?;
    let state = *lock_ok(&job.state);
    let (error, error_kind) = match lock_ok(&job.error).clone() {
        Some(e) => (e.message, e.kind.to_string()),
        None => (String::new(), String::new()),
    };
    Some(serde_json::json!({
        "state": state.name(),
        "downloadedBytes": job.progress_downloaded(),
        "totalBytes": job.total_bytes.load(Ordering::SeqCst),
        "speedBytesPerSec": job.sample_speed(),
        "connections": job.connections.load(Ordering::SeqCst),
        "supportsRange": job.supports_range.load(Ordering::SeqCst),
        "contentType": lock_ok(&job.content_type).clone(),
        "finalUrl": lock_ok(&job.final_url).clone(),
        "etag": lock_ok(&job.etag).clone(),
        "error": error,
        "errorKind": error_kind,
    }))
}

// --- connection establishment ------------------------------------------------

fn set_sock_timeouts(tcp: &TcpStream) {
    let _ = tcp.set_read_timeout(Some(READ_TIMEOUT));
    let _ = tcp.set_write_timeout(Some(WRITE_TIMEOUT));
}

fn classify_connect_message(msg: &str) -> &'static str {
    if msg.contains("timed out") {
        "timeout"
    } else if msg.contains("lookup") || msg.contains("name resolution") {
        "unknownHost"
    } else if msg.contains("Connection refused") {
        "connect"
    } else {
        "socket"
    }
}

fn connect_tcp(job: &Job, host: &str, port: u16) -> Result<(TcpStream, Option<u64>), DlError> {
    if !job.is_running() {
        return Err(DlError::new("Download cancelled", "socket"));
    }
    let tcp = resolve_first(host, port, CONNECT_TIMEOUT)
        .map_err(|m| DlError::new(m.clone(), classify_connect_message(&m)))?;
    set_sock_timeouts(&tcp);
    let sock_id = job.register_socket(tcp.try_clone().ok());
    if !job.is_running() {
        job.unregister_socket(sock_id);
        let _ = tcp.shutdown(std::net::Shutdown::Both);
        return Err(DlError::new("Download cancelled", "socket"));
    }
    Ok((tcp, sock_id))
}

fn socks5_connect(tcp: &mut TcpStream, target_host: &str, target_port: u16) -> Result<(), DlError> {
    use std::io::Read as _;
    tcp.write_all(&crate::profile::socks5_greeting_bytes(false))
        .map_err(|e| DlError::io(&e))?;
    let mut greeting = [0u8; 2];
    tcp.read_exact(&mut greeting)
        .map_err(|e| DlError::io(&e))?;
    if greeting[0] != 0x05 || greeting[1] != 0x00 {
        return Err(DlError::new("SOCKS proxy authentication required", "socket"));
    }
    let request = crate::profile::socks5_connect_request(target_host, target_port as i64)
        .ok_or_else(|| DlError::new("SOCKS target host too long", "protocol"))?;
    tcp.write_all(&request).map_err(|e| DlError::io(&e))?;
    // Reply: VER REP RSV ATYP, then bound address + port.
    let mut head = [0u8; 4];
    tcp.read_exact(&mut head).map_err(|e| DlError::io(&e))?;
    if head[0] != 0x05 {
        return Err(DlError::new("Invalid SOCKS reply", "protocol"));
    }
    let addr_len = match head[3] {
        0x01 => 4usize,
        0x03 => {
            let mut len_byte = [0u8; 1];
            tcp.read_exact(&mut len_byte).map_err(|e| DlError::io(&e))?;
            len_byte[0] as usize
        }
        0x04 => 16usize,
        _ => return Err(DlError::new("Invalid SOCKS reply address", "protocol")),
    };
    let mut rest = [0u8; 257];
    tcp.read_exact(&mut rest[..addr_len + 2])
        .map_err(|e| DlError::io(&e))?;
    if head[1] != 0x00 {
        return Err(DlError::new(
            format!("SOCKS connect failed ({})", head[1]),
            "connect",
        ));
    }
    Ok(())
}

fn http_connect_tunnel(tcp: &mut TcpStream, host: &str, port: u16) -> Result<(), DlError> {
    if host.bytes().any(|b| matches!(b, b'\r' | b'\n' | b'\0')) {
        return Err(DlError::new("Invalid proxy tunnel host", "protocol"));
    }
    let authority = if host.contains(':') && !host.starts_with('[') {
        format!("[{host}]:{port}")
    } else {
        format!("{host}:{port}")
    };
    let head = format!("CONNECT {authority} HTTP/1.1\r\nHost: {authority}\r\n\r\n");
    tcp.write_all(head.as_bytes()).map_err(|e| DlError::io(&e))?;
    let (status, _) = read_connect_response_unbuffered(&mut *tcp, 16 * 1024, 100)
        .map_err(|m| DlError::new(m, "protocol"))?;
    if status != 200 {
        return Err(DlError::new(format!("HTTP CONNECT {status}"), "connect"));
    }
    Ok(())
}

/// Connects to the origin (directly, via the loopback HTTP proxy bridge,
/// or via its SOCKS5 front) and wraps TLS when the URL is https.
/// `via_http_proxy` reports whether the request line must use absolute-form.
fn connect_origin(job: &Job, parsed: &crate::http_io::ParsedUrl) -> Result<(AnyStream, bool, Option<u64>), DlError> {
    if job.proxy_port > 0 {
        let (mut tcp, sock_id) = connect_tcp(job, &job.proxy_host, job.proxy_port)?;
        if job.proxy_type == "socks" {
            if let Err(e) = socks5_connect(&mut tcp, &parsed.host, parsed.port) {
                job.unregister_socket(sock_id);
                return Err(e);
            }
            if parsed.https {
                let stream = wrap_tls(tcp, &parsed.host).map_err(|m| {
                    job.unregister_socket(sock_id);
                    DlError::new(m, "tls")
                })?;
                return Ok((stream, false, sock_id));
            }
            return Ok((AnyStream::Plain(tcp), false, sock_id));
        }
        // HTTP proxy bridge.
        if parsed.https {
            if let Err(e) = http_connect_tunnel(&mut tcp, &parsed.host, parsed.port) {
                job.unregister_socket(sock_id);
                return Err(e);
            }
            let stream = wrap_tls(tcp, &parsed.host).map_err(|m| {
                job.unregister_socket(sock_id);
                DlError::new(m, "tls")
            })?;
            Ok((stream, false, sock_id))
        } else {
            Ok((AnyStream::Plain(tcp), true, sock_id))
        }
    } else {
        let (tcp, sock_id) = connect_tcp(job, &parsed.host, parsed.port)?;
        if parsed.https {
            let stream = wrap_tls(tcp, &parsed.host).map_err(|m| {
                job.unregister_socket(sock_id);
                DlError::new(m, "tls")
            })?;
            Ok((stream, false, sock_id))
        } else {
            Ok((AnyStream::Plain(tcp), false, sock_id))
        }
    }
}

fn parse_status_code(line: &str) -> Option<u16> {
    line.split_whitespace().nth(1).and_then(|s| s.parse().ok())
}

pub struct Opened {
    pub status: u16,
    pub headers: Vec<(String, String)>,
    pub final_url: String,
    pub reader: LineReader<AnyStream>,
    pub sock_id: Option<u64>,
}

impl Opened {
    pub fn header(&self, name: &str) -> Option<String> {
        header_ignore_case(&self.headers, name)
    }
    pub fn content_type(&self) -> String {
        self.header("content-type")
            .map(|v| {
                v.split(';')
                    .next()
                    .unwrap_or("")
                    .trim()
                    .to_string()
            })
            .filter(|v| !v.is_empty())
            .unwrap_or_else(|| "application/octet-stream".to_string())
    }
    pub fn content_length(&self) -> i64 {
        self.header("content-length")
            .and_then(|v| v.trim().parse::<i64>().ok())
            .unwrap_or(-1)
    }
    pub fn is_chunked(&self) -> bool {
        self.header("transfer-encoding")
            .map(|v| v.to_lowercase().contains("chunked"))
            .unwrap_or(false)
    }
}

fn format_dl_authority(host: &str, port: u16, default_port: u16) -> String {
    let bracketed = if host.contains(':') && !host.starts_with('[') {
        format!("[{host}]")
    } else {
        host.to_string()
    };
    if port == default_port {
        bracketed
    } else {
        format!("{bracketed}:{port}")
    }
}

fn same_dl_origin(a: &crate::http_io::ParsedUrl, b: &crate::http_io::ParsedUrl) -> bool {
    a.https == b.https && a.port == b.port && a.host.eq_ignore_ascii_case(&b.host)
}

fn has_crlf_or_nul(s: &str) -> bool {
    s.bytes().any(|b| matches!(b, b'\r' | b'\n' | b'\0'))
}

fn resolve_redirect(current_url: &str, location: &str) -> String {
    let location = location.split('#').next().unwrap_or(location);
    let lower = location.to_lowercase();
    if lower.starts_with("http://") || lower.starts_with("https://") {
        return location.to_string();
    }
    let parsed = match parse_url(current_url) {
        Ok(p) => p,
        Err(_) => return location.to_string(),
    };
    let scheme = if parsed.https { "https" } else { "http" };
    let default_port = if parsed.https { 443 } else { 80 };
    let origin = format!("{scheme}://{}", format_dl_authority(&parsed.host, parsed.port, default_port));
    if let Some(rest) = location.strip_prefix("//") {
        return format!("{scheme}://{rest}");
    }
    if location.starts_with('/') {
        return format!("{origin}{location}");
    }
    let path_only = parsed.path_query.split('?').next().unwrap_or("/");
    if location.starts_with('?') {
        return format!("{origin}{path_only}{location}");
    }
    let dir = match path_only.rfind('/') {
        Some(idx) => &path_only[..=idx],
        None => "/",
    };
    format!("{origin}{dir}{location}")
}

fn open_stream(
    job: &Job,
    url: &str,
    range: Option<&str>,
) -> Result<Opened, DlError> {
    let initial_parsed = parse_url(url).map_err(|m| DlError::new(m, "protocol"))?;
    let mut current_url = url.to_string();
    let mut redirects_done: i64 = 0;
    loop {
        if !job.is_running() {
            return Err(DlError::new("Download cancelled", "socket"));
        }
        let parsed = parse_url(&current_url)
            .map_err(|m| DlError::new(m, "protocol"))?;
        let cross_origin = !same_dl_origin(&initial_parsed, &parsed);
        let (stream, absolute_form, sock_id) = connect_origin(job, &parsed)?;
        let res = (|| -> Result<Option<Opened>, DlError> {
            let default_port = if parsed.https { 443 } else { 80 };
            let host_header = format_dl_authority(&parsed.host, parsed.port, default_port);
            if has_crlf_or_nul(&host_header) {
                return Err(DlError::new("Invalid request host", "protocol"));
            }
            let target = if absolute_form {
                current_url.clone()
            } else {
                parsed.path_query.clone()
            };
            if has_crlf_or_nul(&target) {
                return Err(DlError::new("Invalid request target", "protocol"));
            }
            let mut head = format!("GET {target} HTTP/1.1\r\nHost: {host_header}\r\n");
            head.push_str("Accept-Encoding: identity\r\n");
            let mut has_user_agent = false;
            for (k, v) in &job.headers {
                if has_crlf_or_nul(k) || has_crlf_or_nul(v) {
                    return Err(DlError::new("Invalid request header", "protocol"));
                }
                if k.eq_ignore_ascii_case("Range") {
                    continue;
                }
                if cross_origin
                    && (k.eq_ignore_ascii_case("Authorization")
                        || k.eq_ignore_ascii_case("Cookie")
                        || k.eq_ignore_ascii_case("Proxy-Authorization"))
                {
                    continue;
                }
                if k.eq_ignore_ascii_case("User-Agent") {
                    has_user_agent = true;
                }
                head.push_str(&format!("{k}: {v}\r\n"));
            }
            if !has_user_agent && !job.default_user_agent.is_empty() {
                if has_crlf_or_nul(&job.default_user_agent) {
                    return Err(DlError::new("Invalid User-Agent header", "protocol"));
                }
                head.push_str(&format!("User-Agent: {}\r\n", job.default_user_agent));
            }
            if let Some(range) = range {
                head.push_str(&format!("Range: {range}\r\n"));
            }
            head.push_str("Connection: close\r\n\r\n");
            let mut stream = stream;
            stream
                .write_all(head.as_bytes())
                .map_err(|e| DlError::io(&e))?;
            let _ = stream.flush();
            let mut reader = LineReader::new(stream, 16 * 1024);
            let mut status = 0u16;
            let mut headers: Vec<(String, String)> = Vec::new();
            let mut got_final = false;
            for _ in 0..=MAX_INTERIM_RESPONSES {
                let status_line = match reader.read_line() {
                    LineRead::Line(l) => l,
                    LineRead::Eof => return Err(DlError::new("EOF", "eof")),
                    _ => return Err(DlError::new("empty response", "protocol")),
                };
                status = parse_status_code(&status_line)
                    .ok_or_else(|| DlError::new("Bad response status line", "protocol"))?;
                headers.clear();
                loop {
                    match reader.read_line() {
                        LineRead::Line(l) => {
                            if l.is_empty() {
                                break;
                            }
                            if let Some((k, v)) = l.split_once(':') {
                                headers.push((k.trim().to_string(), v.trim().to_string()));
                            }
                            if headers.len() > 100 {
                                return Err(DlError::new("too many response headers", "protocol"));
                            }
                        }
                        _ => return Err(DlError::new("truncated response headers", "protocol")),
                    }
                }
                if (100..200).contains(&status) && status != 101 {
                    continue;
                }
                got_final = true;
                break;
            }
            if !got_final {
                return Err(DlError::new("too many interim 1xx responses", "protocol"));
            }
            // Validate framing strictly (reject duplicate/conflicting Content-Length and TE+CL).
            parse_body_framing(&headers).map_err(|m| DlError::new(m, "protocol"))?;
            if (300..=399).contains(&(status as i64)) {
                let location = header_ignore_case(&headers, "location");
                let next_url = location.as_deref().map(|loc| resolve_redirect(&current_url, loc));
                let next_is_http = next_url
                    .as_deref()
                    .map(|u| u.to_ascii_lowercase().starts_with("http://"))
                    .unwrap_or(false);
                match redirect_decision(
                    status as i64,
                    location.is_some(),
                    redirects_done,
                    MAX_REDIRECTS,
                    parsed.https,
                    next_is_http,
                ) {
                    RedirectDecision::Error(message) => return Err(DlError::new(message, "")),
                    RedirectDecision::Redirect => {
                        current_url = next_url.unwrap();
                        redirects_done += 1;
                        return Ok(None);
                    }
                    RedirectDecision::Return => unreachable!("3xx always decides redirect/error"),
                }
            }
            Ok(Some(Opened {
                status,
                headers,
                final_url: current_url.clone(),
                reader,
                sock_id,
            }))
        })();
        match res {
            Ok(Some(opened)) => {
                // Socket stays registered in job.sockets until finalize() or error;
                // remove after caller finishes reading by relying on shutdown_sockets in finalize.
                return Ok(opened);
            }
            Ok(None) => {
                // Release redirect hop FD immediately so hops never leak.
                job.unregister_socket(sock_id);
                continue;
            }
            Err(e) => {
                job.unregister_socket(sock_id);
                return Err(e);
            }
        }
    }
}

// --- body framing -------------------------------------------------------------

enum BodyMode {
    Length(u64),
    Chunked,
    Eof,
}

pub struct BodyReader {
    reader: LineReader<AnyStream>,
    mode: BodyMode,
    chunk_state: u8, // 0=size 1=data 2=after-data 3=trailers 4=done
    chunk_remaining: u64,
    trailer_count: usize,
}

impl BodyReader {
    pub fn new(opened: Opened) -> Self {
        let mode = match parse_body_framing(&opened.headers) {
            Ok(BodyFraming::Chunked) => BodyMode::Chunked,
            Ok(BodyFraming::Fixed(len)) => BodyMode::Length(len),
            _ => BodyMode::Eof,
        };
        BodyReader {
            reader: opened.reader,
            mode,
            chunk_state: 0,
            chunk_remaining: 0,
            trailer_count: 0,
        }
    }

    fn read_line(&mut self) -> Result<String, DlError> {
        match self.reader.read_line() {
            LineRead::Line(l) => Ok(l),
            LineRead::Eof => Err(DlError::new("EOF", "eof")),
            LineRead::Oversize => Err(DlError::new("oversized chunk header", "protocol")),
            LineRead::IoError => Err(DlError::new("socket read failed", "socket")),
        }
    }

    pub fn read_body(&mut self, buf: &mut [u8]) -> Result<usize, DlError> {
        match &mut self.mode {
            BodyMode::Length(remaining) => {
                if *remaining == 0 {
                    return Ok(0);
                }
                let want = (*remaining).min(buf.len() as u64) as usize;
                let n = self
                    .reader
                    .read(&mut buf[..want])
                    .map_err(|e| DlError::io(&e))?;
                *remaining -= n as u64;
                Ok(n)
            }
            BodyMode::Eof => self.reader.read(buf).map_err(|e| DlError::io(&e)),
            BodyMode::Chunked => loop {
                match self.chunk_state {
                    4 => return Ok(0),
                    0 => {
                        let line = self.read_line()?;
                        let size = parse_chunk_size_strict_u64(&line).ok_or_else(|| {
                            DlError::new("invalid chunk size", "protocol")
                        })?;
                        if size == 0 {
                            self.chunk_state = 3;
                            self.trailer_count = 0;
                        } else {
                            self.chunk_remaining = size;
                            self.chunk_state = 1;
                        }
                    }
                    3 => {
                        let trailer = self.read_line()?;
                        if trailer.is_empty() {
                            self.chunk_state = 4;
                            return Ok(0);
                        }
                        self.trailer_count += 1;
                        if self.trailer_count > MAX_CHUNK_TRAILERS {
                            return Err(DlError::new("too many chunk trailers", "protocol"));
                        }
                    }
                    2 => {
                        let after = self.read_line()?;
                        if !after.is_empty() {
                            return Err(DlError::new("missing CRLF after chunk", "protocol"));
                        }
                        self.chunk_state = 0;
                    }
                    _ => {
                        if self.chunk_remaining == 0 {
                            self.chunk_state = 2;
                            continue;
                        }
                        let want = self.chunk_remaining.min(buf.len() as u64) as usize;
                        let n = self
                            .reader
                            .read(&mut buf[..want])
                            .map_err(|e| DlError::io(&e))?;
                        if n == 0 {
                            return Err(DlError::new("Unexpected EOF in chunked body", "eof"));
                        }
                        self.chunk_remaining -= n as u64;
                        if self.chunk_remaining == 0 {
                            self.chunk_state = 2;
                        }
                        return Ok(n);
                    }
                }
            },
        }
    }
}

/// Sleep in short slices so pause/cancel stay responsive while throttled.
fn sleep_throttled(job: &Job, mut wait_ms: i64) {
    while wait_ms > 0 && job.is_running() {
        let slice = wait_ms.min(25);
        std::thread::sleep(Duration::from_millis(slice as u64));
        wait_ms -= slice;
    }
}

fn stream_to_file(
    job: &Job,
    reader: &mut BodyReader,
    file: &mut std::fs::File,
    start_offset: i64,
    chunk_index: i64,
    max_bytes: Option<i64>,
) -> Result<(), DlError> {
    use std::os::unix::fs::FileExt;
    const STAGE_CAP: usize = 128 * 1024;
    let mut buf = vec![0u8; BUFFER_SIZE];
    let mut stage = Vec::with_capacity(STAGE_CAP);
    let mut stage_start_offset: i64 = start_offset;
    let mut written_total: i64 = 0;
    let mut last_progress_sync: i64 = 0;

    let flush_stage = |file: &mut std::fs::File,
                       stage: &mut Vec<u8>,
                       base_offset: &mut i64,
                       written_total: i64|
     -> Result<(), DlError> {
        if stage.is_empty() {
            return Ok(());
        }
        let mut slice = stage.as_slice();
        let mut offset = *base_offset as u64;
        while !slice.is_empty() {
            let w = file.write_at(slice, offset).map_err(|e| DlError::io(&e))?;
            if w == 0 {
                return Err(DlError::new("file write returned 0", "socket"));
            }
            offset += w as u64;
            slice = &slice[w..];
        }
        stage.clear();
        *base_offset = start_offset + written_total;
        Ok(())
    };

    loop {
        if !job.is_running() {
            break;
        }
        let read_cap = match max_bytes {
            Some(limit) => {
                let left = limit - written_total;
                if left <= 0 {
                    break;
                }
                left.min(buf.len() as i64) as usize
            }
            None => buf.len(),
        };
        let n = reader.read_body(&mut buf[..read_cap])?;
        if n == 0 {
            break;
        }
        // Speed limits: shared global bucket + per-download bucket.
        let mut wait_ms: i64 = 0;
        let global_rate = GLOBAL_RATE_BPS.load(Ordering::SeqCst);
        if global_rate > 0 {
            let mut bucket = lock_ok(&GLOBAL_BUCKET);
            wait_ms += bucket.acquire(now_ms(), n as i64, global_rate);
        }
        if job.per_download_bps > 0 {
            let mut bucket = lock_ok(&job.per_bucket);
            wait_ms += bucket.acquire(now_ms(), n as i64, job.per_download_bps);
        }
        if wait_ms > 0 {
            sleep_throttled(job, wait_ms);
            if !job.is_running() {
                break;
            }
        }
        if stage.len() + n > STAGE_CAP {
            flush_stage(file, &mut stage, &mut stage_start_offset, written_total)?;
        }
        stage.extend_from_slice(&buf[..n]);
        written_total += n as i64;
        job.session_bytes.fetch_add(n as i64, Ordering::Relaxed);
        if stage.len() >= STAGE_CAP || written_total - last_progress_sync >= STAGE_CAP as i64 {
            flush_stage(file, &mut stage, &mut stage_start_offset, written_total)?;
            last_progress_sync = written_total;
            {
                let mut chunks = lock_ok(&job.chunks);
                if let Some(c) = chunks.iter_mut().find(|c| c.index == chunk_index) {
                    c.current_byte = start_offset + written_total;
                }
            }
            job.maybe_save_meta();
        }
    }
    flush_stage(file, &mut stage, &mut stage_start_offset, written_total)?;
    {
        let mut chunks = lock_ok(&job.chunks);
        if let Some(c) = chunks.iter_mut().find(|c| c.index == chunk_index) {
            c.current_byte = start_offset + written_total;
        }
    }
    if job.is_running() {
        if let Some(limit) = max_bytes {
            if written_total < limit {
                return Err(DlError::new(
                    format!("Incomplete chunk ({written_total} / {limit} bytes)"),
                    "eof",
                ));
            }
        }
    }
    Ok(())
}

impl Job {
    fn maybe_save_meta(&self) {
        if !self.supports_range.load(Ordering::SeqCst) || self.total_bytes.load(Ordering::SeqCst) <= 0 {
            return;
        }
        let now = now_ms();
        let prev = self.last_meta_save_ms.load(Ordering::SeqCst);
        if now - prev >= META_SAVE_INTERVAL_MS
            && self
                .last_meta_save_ms
                .compare_exchange(prev, now, Ordering::SeqCst, Ordering::SeqCst)
                .is_ok()
        {
            save_meta(self, false);
        }
    }
}

// --- chunk meta persistence (same JSON shape as the Kotlin files) -------------

fn meta_tmp_path(meta_path: &Path) -> PathBuf {
    let name = meta_path
        .file_name()
        .map(|n| n.to_string_lossy().into_owned())
        .unwrap_or_default();
    let seq = META_TMP_SEQ.fetch_add(1, Ordering::Relaxed);
    meta_path.with_file_name(format!("{name}.{}.{seq}.tmp", now_ms()))
}

fn save_meta(job: &Job, sync: bool) {
    if job.control() == CTRL_CANCEL {
        return;
    }
    let snapshot: Vec<DownloadChunk> = lock_ok(&job.chunks).clone();
    let obj = serde_json::json!({
        "finalUrl": lock_ok(&job.final_url).clone(),
        "etag": lock_ok(&job.etag).clone(),
        "chunks": snapshot.iter().map(|c| serde_json::json!({
            "index": c.index,
            "start": c.start_byte,
            "end": c.end_byte,
            "current": c.current_byte,
        })).collect::<Vec<_>>(),
    });
    let text = obj.to_string();
    let meta_path = &job.meta_path;
    let tmp_path = meta_tmp_path(meta_path);
    let write_tmp = |path: &Path| -> std::io::Result<()> {
        let mut f = std::fs::File::create(path)?;
        f.write_all(text.as_bytes())?;
        if sync {
            f.sync_data()?;
        }
        Ok(())
    };
    if write_tmp(&tmp_path).is_ok() && std::fs::rename(&tmp_path, meta_path).is_ok() {
        return;
    }
    let _ = std::fs::remove_file(&tmp_path);
}

fn load_meta(path: &Path, expected_final_url: &str, expected_etag: &str) -> Vec<DownloadChunk> {
    if expected_etag.trim().is_empty() {
        return Vec::new();
    }
    if std::fs::metadata(path).map(|m| m.len() > MAX_META_BYTES).unwrap_or(true) {
        return Vec::new();
    }
    let text = match std::fs::read_to_string(path) {
        Ok(t) => t,
        Err(_) => return Vec::new(),
    };
    let obj: serde_json::Value = match serde_json::from_str(&text) {
        Ok(v) => v,
        Err(_) => return Vec::new(),
    };
    let saved_etag = obj.get("etag").and_then(|v| v.as_str()).unwrap_or("");
    if saved_etag.trim().is_empty() || saved_etag != expected_etag {
        return Vec::new();
    }
    let saved_final = obj.get("finalUrl").and_then(|v| v.as_str()).unwrap_or("");
    if saved_final.is_empty()
        || (!expected_final_url.is_empty() && saved_final != expected_final_url)
    {
        return Vec::new();
    }
    let arr = match obj.get("chunks").and_then(|v| v.as_array()) {
        Some(a) => a,
        None => return Vec::new(),
    };
    let mut out = Vec::with_capacity(arr.len());
    for c in arr {
        let get = |k: &str| c.get(k).and_then(|v| v.as_i64());
        match (get("index"), get("start"), get("end"), get("current")) {
            (Some(index), Some(start_byte), Some(end_byte), Some(current_byte)) => {
                out.push(DownloadChunk {
                    index,
                    start_byte,
                    end_byte,
                    current_byte,
                });
            }
            _ => return Vec::new(),
        }
    }
    out
}

// --- probe + chunk planning (mirror of probeUrl / executeDownload) ------------

struct ProbeOutcome {
    total: i64,
    supports_range: bool,
    has_stream: bool,
}

fn set_probe_fields(
    job: &Job,
    final_url: &str,
    etag: &str,
    content_type: &str,
    total: i64,
    supports_range: bool,
) {
    *lock_ok(&job.final_url) = final_url.to_string();
    *lock_ok(&job.etag) = etag.to_string();
    *lock_ok(&job.content_type) = content_type.to_string();
    let active_mime = if !job.expected_mime.trim().is_empty()
        && job.expected_mime != "application/octet-stream"
    {
        job.expected_mime.clone()
    } else {
        content_type.to_string()
    };
    *lock_ok(&job.active_mime) = active_mime;
    job.total_bytes.store(total, Ordering::SeqCst);
    job.supports_range.store(supports_range, Ordering::SeqCst);
}

fn probe(job: &Job) -> Result<(ProbeOutcome, Option<Opened>), DlError> {
    let mut opened = open_stream(job, &job.url, Some("bytes=0-0"))?;
    if opened.status == 416 {
        let s = opened.sock_id;
        drop(opened);
        job.unregister_socket(s);
        opened = open_stream(job, &job.url, None)?;
    }
    let code = opened.status;
    if !(200..300).contains(&code) {
        let s = opened.sock_id;
        drop(opened);
        job.unregister_socket(s);
        return Err(DlError::http(code));
    }
    let content_type = opened.content_type();
    if is_unexpected_html_response(
        &job.expected_filename,
        Some(&job.expected_mime),
        Some(&content_type),
    ) {
        let s = opened.sock_id;
        drop(opened);
        job.unregister_socket(s);
        return Err(DlError::new(
            "Server returned HTML instead of downloadable file",
            "",
        ));
    }
    let etag = opened.header("etag").unwrap_or_default();
    if code == 206 {
        let total = parse_content_range_total(opened.header("content-range").as_deref());
        let final_url_copy = opened.final_url.clone();
        let probe_sock = opened.sock_id;
        drop(opened);
        job.unregister_socket(probe_sock);
        if total > 0 {
            set_probe_fields(job, &final_url_copy, &etag, &content_type, total, true);
            return Ok((
                ProbeOutcome {
                    total,
                    supports_range: true,
                    has_stream: false,
                },
                None,
            ));
        }
        // Partial response with unknown total: fall back to a full GET stream.
        let full = open_stream(job, &final_url_copy, None)?;
        if !(200..300).contains(&full.status) {
            let s = full.sock_id;
            let st = full.status;
            drop(full);
            job.unregister_socket(s);
            return Err(DlError::http(st));
        }
        let full_type = full.content_type();
        if is_unexpected_html_response(
            &job.expected_filename,
            Some(&job.expected_mime),
            Some(&full_type),
        ) {
            let s = full.sock_id;
            drop(full);
            job.unregister_socket(s);
            return Err(DlError::new(
                "Server returned HTML instead of downloadable file",
                "",
            ));
        }
        let full_etag = full.header("etag").unwrap_or_default();
        let total = full.content_length();
        let outcome = ProbeOutcome {
            total,
            supports_range: false,
            has_stream: true,
        };
        set_probe_fields(job, &full.final_url, &full_etag, &full_type, total, false);
        return Ok((outcome, Some(full)));
    }
    // 200 OK (Range ignored): keep this live body.
    let total = opened.content_length();
    set_probe_fields(job, &opened.final_url, &etag, &content_type, total, false);
    Ok((
        ProbeOutcome {
            total,
            supports_range: false,
            has_stream: true,
        },
        Some(opened),
    ))
}

/// Returns (chunks, resuming_valid_meta).
fn decide_chunks(job: &Job, probe: &ProbeOutcome) -> (Vec<DownloadChunk>, bool) {
    let part_exists = job.part_path.exists();
    let part_len = if part_exists {
        std::fs::metadata(&job.part_path)
            .map(|m| m.len() as i64)
            .unwrap_or(-1)
    } else {
        -1
    };
    let final_url = lock_ok(&job.final_url).clone();
    let etag = lock_ok(&job.etag).clone();
    let existing = load_meta(&job.meta_path, &final_url, &etag);
    let resuming = !probe.has_stream
        && probe.supports_range
        && part_exists
        && probe.total > 0
        && part_len == probe.total
        && is_valid_resume_chunk_set(&existing, probe.total);
    if resuming {
        return (
            expand_work_blocks(&existing, probe.total, job.max_connections),
            true,
        );
    }
    if part_exists && (!probe.supports_range || probe.has_stream || probe.total <= 0) {
        let _ = std::fs::remove_file(&job.part_path);
    }
    let chunks = if probe.has_stream {
        vec![DownloadChunk {
            index: 0,
            start_byte: 0,
            end_byte: if probe.total > 0 { probe.total - 1 } else { -1 },
            current_byte: 0,
        }]
    } else {
        expand_work_blocks(
            &compute_chunks(
                probe.total,
                probe.supports_range,
                job.max_connections,
                MIN_CHUNK_SIZE_BYTES,
            ),
            probe.total,
            job.max_connections,
        )
    };
    (chunks, false)
}

fn open_part_file(path: &Path) -> Result<std::fs::File, DlError> {
    if let Some(parent) = path.parent() {
        let _ = std::fs::create_dir_all(parent);
    }
    std::fs::OpenOptions::new()
        .read(true)
        .write(true)
        .create(true)
        .open(path)
        .map_err(|e| DlError::io(&e))
}

/// Probe one mirror URL with a 1-byte Range request. Returns
/// `(final_url, total, etag)` only for a Range-capable (206) response;
/// anything else (dead mirror, no Range support) is skipped by the caller.
fn probe_mirror(job: &Job, url: &str) -> Option<(String, i64, String)> {
    let opened = open_stream(job, url, Some("bytes=0-0")).ok()?;
    let sock = opened.sock_id;
    if opened.status == 206 {
        let total = parse_content_range_total(opened.header("content-range").as_deref());
        let etag = opened.header("etag").unwrap_or_default();
        let final_url = opened.final_url.clone();
        drop(opened);
        job.unregister_socket(sock);
        if total > 0 {
            return Some((final_url, total, etag));
        }
    } else {
        drop(opened);
        job.unregister_socket(sock);
    }
    None
}

fn run_chunk(job: &Arc<Job>, seed: &DownloadChunk) -> Result<(), DlError> {
    if seed.is_complete() {
        return Ok(());
    }
    let primary = {
        let f = lock_ok(&job.final_url);
        if f.is_empty() {
            job.url.clone()
        } else {
            f.clone()
        }
    };
    let source = {
        let sources = lock_ok(&job.sources);
        if sources.is_empty() {
            primary.clone()
        } else {
            sources[(seed.index as usize) % sources.len()].clone()
        }
    };
    match run_chunk_at(job, seed, &source) {
        Ok(()) => Ok(()),
        Err(e) => {
            // A failed mirror segment retries once against the primary.
            if source != primary && job.control() == CTRL_RUN {
                run_chunk_at(job, seed, &primary)
            } else {
                Err(e)
            }
        }
    }
}

fn run_chunk_at(job: &Job, seed: &DownloadChunk, url: &str) -> Result<(), DlError> {
    let supports = job.supports_range.load(Ordering::SeqCst);
    let range = if supports && seed.end_byte >= seed.current_byte {
        Some(format!("bytes={}-{}", seed.current_byte, seed.end_byte))
    } else {
        None
    };
    let opened = open_stream(job, url, range.as_deref())?;
    let code = opened.status;
    if supports && code != 206 && code != 200 {
        let s = opened.sock_id;
        drop(opened);
        job.unregister_socket(s);
        return Err(DlError::http(code));
    }
    if !supports && !(200..300).contains(&code) {
        let s = opened.sock_id;
        drop(opened);
        job.unregister_socket(s);
        return Err(DlError::http(code));
    }
    let content_type = opened.content_type();
    let active_mime = lock_ok(&job.active_mime).clone();
    if is_unexpected_html_response(
        &job.expected_filename,
        Some(&active_mime),
        Some(&content_type),
    ) {
        let s = opened.sock_id;
        drop(opened);
        job.unregister_socket(s);
        return Err(DlError::new(
            "Server returned HTML instead of downloadable file",
            "",
        ));
    }
    if supports && code != 206 {
        // Server ignored Range header (even on chunk 0!) — never overwrite adjacent chunks.
        let s = opened.sock_id;
        drop(opened);
        job.unregister_socket(s);
        return Err(DlError::new(
            "Server ignored Range header during chunk download",
            "",
        ));
    }
    if supports {
        let cr = opened.header("content-range");
        let job_total = job.total_bytes.load(Ordering::SeqCst);
        let valid = match parse_content_range_strict(cr.as_deref()) {
            Some((start, end, total)) => {
                start == seed.current_byte
                    && end >= start
                    && (job_total <= 0 || total == Some(job_total))
            }
            None => false,
        };
        if !valid {
            let s = opened.sock_id;
            drop(opened);
            job.unregister_socket(s);
            return Err(DlError::new("Server returned invalid Content-Range", "protocol"));
        }
    }
    let chunk_sock = opened.sock_id;
    let max_bytes = if supports && seed.end_byte >= seed.current_byte {
        Some(seed.end_byte - seed.current_byte + 1)
    } else {
        None
    };
    let mut file = open_part_file(&job.part_path)?;
    let mut reader = BodyReader::new(opened);
    let res = stream_to_file(job, &mut reader, &mut file, seed.current_byte, seed.index, max_bytes);
    job.unregister_socket(chunk_sock);
    res?;
    Ok(())
}

fn run_job(job: Arc<Job>) {
    struct FinishGuard<'a>(&'a Job);
    impl Drop for FinishGuard<'_> {
        fn drop(&mut self) {
            self.0.mark_finished();
        }
    }
    let _finish = FinishGuard(&job);
    let mut transfer_started = false;
    let result: Result<(), DlError> = (|| {
        let (probe_outcome, stream) = probe(&job)?;
        let (chunks, resuming) = decide_chunks(&job, &probe_outcome);
        // Verified mirror sources (primary first) for chunked downloads:
        // a mirror joins only when its probed identity matches the primary.
        if stream.is_none() && probe_outcome.supports_range && !job.mirror_urls.is_empty() {
            let primary_final = lock_ok(&job.final_url).clone();
            let primary_etag = lock_ok(&job.etag).clone();
            let mut sources = vec![primary_final];
            for m in &job.mirror_urls {
                if let Some((final_url, total, etag)) = probe_mirror(&job, m) {
                    if mirrors_are_same_file(probe_outcome.total, &primary_etag, total, &etag) {
                        sources.push(final_url);
                    }
                }
            }
            *lock_ok(&job.sources) = sources;
        }
        *lock_ok(&job.chunks) = chunks.clone();
        job.connections.store(chunks.len() as i64, Ordering::SeqCst);
        job.meta_decided.store(true, Ordering::SeqCst);
        if !resuming && stream.is_none() && probe_outcome.total > 0 {
            let file = open_part_file(&job.part_path)?;
            file.set_len(probe_outcome.total as u64)
                .map_err(|e| DlError::io(&e))?;
            drop(file);
            save_meta(&job, false);
        }
        transfer_started = true;
        match stream {
            Some(opened) => {
                let s = opened.sock_id;
                let mut file = open_part_file(&job.part_path)?;
                let mut reader = BodyReader::new(opened);
                let start = chunks.first().map(|c| c.current_byte).unwrap_or(0);
                let res = stream_to_file(&job, &mut reader, &mut file, start, 0, None);
                job.unregister_socket(s);
                res?;
                let _ = file.sync_data();
            }
            None => {
                // Block-pull worker pool: `chunks` are expanded work
                // blocks (see expand_work_blocks); each worker claims
                // the next incomplete block so fast connections never
                // idle behind a lagging fixed segment.
                use std::collections::VecDeque;
                let queue: Arc<Mutex<VecDeque<i64>>> = Arc::new(Mutex::new(
                    chunks
                        .iter()
                        .filter(|c| !c.is_complete())
                        .map(|c| c.index)
                        .collect(),
                ));
                let queued = lock_ok(&queue).len();
                let worker_count = (job.max_connections as usize).min(queued).max(1);
                job.connections
                    .store(worker_count as i64, Ordering::SeqCst);
                let mut handles = Vec::new();
                let mut spawn_err: Option<DlError> = None;
                for _ in 0..worker_count {
                    let worker_job = job.clone();
                    let queue = queue.clone();
                    match std::thread::Builder::new()
                        .name(format!("dextop-download-{}-worker", job.id))
                        .spawn(move || loop {
                            if worker_job.control() != CTRL_RUN {
                                break;
                            }
                            if lock_ok(&worker_job.error).is_some() {
                                break;
                            }
                            let claim = lock_ok(&queue).pop_front();
                            let Some(index) = claim else {
                                break;
                            };
                            let seed = {
                                let cs = lock_ok(&worker_job.chunks);
                                match cs.iter().find(|c| c.index == index) {
                                    Some(c) => c.clone(),
                                    None => continue,
                                }
                            };
                            if seed.is_complete() {
                                continue;
                            }
                            if let Err(e) = run_chunk(&worker_job, &seed) {
                                if worker_job.control() == CTRL_RUN {
                                    worker_job.set_error(e);
                                }
                                break;
                            }
                        }) {
                        Ok(handle) => handles.push(handle),
                        Err(e) => {
                            let err = DlError::new(
                                format!("failed to spawn chunk worker: {e}"),
                                "socket",
                            );
                            job.set_error(err.clone());
                            spawn_err = Some(err);
                            break;
                        }
                    }
                }
                for h in handles {
                    let _ = h.join();
                }
                // Single fdatasync barrier after all chunk workers exit instead of 4 parallel syncs.
                if let Ok(f) = open_part_file(&job.part_path) {
                    let _ = f.sync_data();
                }
                if let Some(err) = spawn_err {
                    return Err(err);
                }
            }
        }
        Ok(())
    })();
    finalize(&job, result, transfer_started);
}

fn finalize(job: &Job, result: Result<(), DlError>, transfer_started: bool) {
    // Always release all duplicated TCP socket FDs on every terminal exit.
    job.shutdown_sockets();
    let control = job.control();
    let meta_save = transfer_started
        && job.supports_range.load(Ordering::SeqCst)
        && job.total_bytes.load(Ordering::SeqCst) > 0;
    if control == CTRL_PAUSE {
        if meta_save {
            save_meta(job, true);
        }
        *lock_ok(&job.state) = JobState::Paused;
        return;
    }
    if control == CTRL_CANCEL {
        *lock_ok(&job.state) = JobState::Failed;
        return;
    }
    if meta_save {
        save_meta(job, true);
    }
    if let Err(e) = result {
        let mut slot = lock_ok(&job.error);
        if slot.is_none() {
            *slot = Some(e);
        }
        *lock_ok(&job.state) = JobState::Failed;
        return;
    }
    if lock_ok(&job.error).is_some() {
        *lock_ok(&job.state) = JobState::Failed;
        return;
    }
    let total = job.total_bytes.load(Ordering::SeqCst);
    let done = job.progress_downloaded();
    if total > 0 && done < total {
        let mut slot = lock_ok(&job.error);
        if slot.is_none() {
            *slot = Some(DlError::new(
                format!("Incomplete download ({done} / {total} bytes)"),
                "",
            ));
        }
        *lock_ok(&job.state) = JobState::Failed;
        return;
    }
    *lock_ok(&job.state) = JobState::Done;
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::{Read as _, Write as _};
    use std::net::TcpListener;
    use std::sync::atomic::{AtomicU8, Ordering as AtomicOrdering};

    const MODE_RANGE: u8 = 0;
    const MODE_ALWAYS_200: u8 = 1;
    const MODE_CHUNKED: u8 = 2;
    const MODE_404: u8 = 3;
    const MODE_DRIP: u8 = 4;

    fn test_data(n: usize) -> Vec<u8> {
        (0..n).map(|i| ((i * 31) % 251) as u8).collect()
    }

    fn read_head(stream: &mut TcpStream) -> String {
        let mut buf = Vec::new();
        let mut byte = [0u8; 1];
        while !buf.ends_with(b"\r\n\r\n") && buf.len() < 64 * 1024 {
            match stream.read(&mut byte) {
                Ok(0) => break,
                Ok(_) => buf.push(byte[0]),
                Err(_) => break,
            }
        }
        String::from_utf8_lossy(&buf).into_owned()
    }

    fn serve(listener: TcpListener, mode: Arc<AtomicU8>, data: Vec<u8>) {
        for conn in listener.incoming() {
            let mut stream = match conn {
                Ok(s) => s,
                Err(_) => continue,
            };
            let _ = stream.set_read_timeout(Some(Duration::from_secs(10)));
            let head = read_head(&mut stream);
            let mode = mode.load(AtomicOrdering::SeqCst);
            if mode == MODE_DRIP {
                std::thread::sleep(Duration::from_secs(30));
                continue;
            }
            let range = head
                .lines()
                .find(|l| l.to_lowercase().starts_with("range:"))
                .and_then(|l| l.split(':').nth(1))
                .map(|v| v.trim().to_string());
            let response: Vec<u8> = match mode {
                MODE_404 => b"HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".to_vec(),
                MODE_RANGE => {
                    let (start, end) = parse_range_header(range.as_deref(), data.len());
                    let slice = &data[start..=end];
                    let mut r = format!(
                        "HTTP/1.1 206 Partial Content\r\nContent-Range: bytes {}-{}/{}\r\nContent-Length: {}\r\nETag: \"v1\"\r\nConnection: close\r\n\r\n",
                        start,
                        end,
                        data.len(),
                        slice.len()
                    )
                    .into_bytes();
                    r.extend_from_slice(slice);
                    r
                }
                MODE_CHUNKED => {
                    let mut r = b"HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\nConnection: close\r\n\r\n".to_vec();
                    for chunk in data.chunks(8192) {
                        r.extend_from_slice(format!("{:x}\r\n", chunk.len()).as_bytes());
                        r.extend_from_slice(chunk);
                        r.extend_from_slice(b"\r\n");
                    }
                    r.extend_from_slice(b"0\r\n\r\n");
                    r
                }
                _ => {
                    let mut r = format!(
                        "HTTP/1.1 200 OK\r\nContent-Length: {}\r\nConnection: close\r\n\r\n",
                        data.len()
                    )
                    .into_bytes();
                    r.extend_from_slice(&data);
                    r
                }
            };
            let _ = stream.write_all(&response);
            let _ = stream.flush();
        }
    }

    fn parse_range_header(range: Option<&str>, len: usize) -> (usize, usize) {
        let Some(range) = range else {
            return (0, len.saturating_sub(1));
        };
        let spec = range.trim().strip_prefix("bytes=").unwrap_or("");
        let mut parts = spec.split('-');
        let start: usize = parts.next().and_then(|s| s.parse().ok()).unwrap_or(0);
        let end: usize = parts
            .next()
            .and_then(|s| s.parse().ok())
            .unwrap_or_else(|| len.saturating_sub(1));
        (start.min(len.saturating_sub(1)), end.min(len.saturating_sub(1)))
    }

    struct Fixture {
        port: u16,
        dir: PathBuf,
        part: PathBuf,
        meta: PathBuf,
    }

    fn fixture(tag: &str, mode: u8, size: usize) -> (Fixture, Vec<u8>) {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let port = listener.local_addr().unwrap().port();
        let data = test_data(size);
        let mode_arc = Arc::new(AtomicU8::new(mode));
        let server_data = data.clone();
        std::thread::spawn(move || serve(listener, mode_arc, server_data));
        let nanos = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .map(|d| d.as_nanos())
            .unwrap_or(0);
        let dir = std::env::temp_dir().join(format!(
            "dextop-dl-{tag}-{}-{nanos}",
            std::process::id()
        ));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();
        let part = dir.join("file.bin.part");
        let meta = dir.join("1.meta.json");
        (
            Fixture {
                port,
                dir,
                part,
                meta,
            },
            data,
        )
    }

    fn start_fixture(fx: &Fixture, id: i64) -> Result<(), String> {
        start(StartArgs {
            id,
            url: format!("http://127.0.0.1:{}/file.bin", fx.port),
            part_path: fx.part.to_string_lossy().into_owned(),
            meta_path: fx.meta.to_string_lossy().into_owned(),
            headers: Vec::new(),
            expected_filename: "file.bin".to_string(),
            expected_mime: "application/octet-stream".to_string(),
            proxy_host: String::new(),
            proxy_port: 0,
            proxy_type: String::new(),
            default_user_agent: "dextop-test".to_string(),
            speed_limit_bps: 0,
            per_download_bps: 0,
            mirror_urls: Vec::new(),
            max_connections: 8,
        })
    }

    fn wait_terminal(id: i64, timeout: Duration) -> serde_json::Value {
        let deadline = Instant::now() + timeout;
        loop {
            let st = status(id).expect("job present");
            let state = st["state"].as_str().unwrap_or("");
            if state == "DONE" || state == "FAILED" {
                return st;
            }
            assert!(Instant::now() < deadline, "timed out waiting for job {id}");
            std::thread::sleep(Duration::from_millis(25));
        }
    }

    #[test]
    fn range_download_completes() {
        let (fx, data) = fixture("range", MODE_RANGE, 600_000);
        start_fixture(&fx, 910_001).unwrap();
        let st = wait_terminal(910_001, Duration::from_secs(20));
        assert_eq!(st["state"], serde_json::json!("DONE"), "status: {st}");
        assert_eq!(st["supportsRange"], serde_json::json!(true));
        assert_eq!(std::fs::read(&fx.part).unwrap(), data);
        cancel(910_001);
        let _ = std::fs::remove_dir_all(&fx.dir);
    }

    #[test]
    fn always200_download_completes_via_probe_stream() {
        let (fx, data) = fixture("always200", MODE_ALWAYS_200, 50_000);
        start_fixture(&fx, 910_002).unwrap();
        let st = wait_terminal(910_002, Duration::from_secs(20));
        assert_eq!(st["state"], serde_json::json!("DONE"), "status: {st}");
        assert_eq!(std::fs::read(&fx.part).unwrap(), data);
        cancel(910_002);
        let _ = std::fs::remove_dir_all(&fx.dir);
    }

    #[test]
    fn chunked_body_download_completes() {
        let (fx, data) = fixture("chunked", MODE_CHUNKED, 50_000);
        start_fixture(&fx, 910_003).unwrap();
        let st = wait_terminal(910_003, Duration::from_secs(20));
        assert_eq!(st["state"], serde_json::json!("DONE"), "status: {st}");
        assert_eq!(std::fs::read(&fx.part).unwrap(), data);
        cancel(910_003);
        let _ = std::fs::remove_dir_all(&fx.dir);
    }

    #[test]
    fn http_404_fails_with_status_message() {
        let (fx, _data) = fixture("404", MODE_404, 1024);
        start_fixture(&fx, 910_004).unwrap();
        let st = wait_terminal(910_004, Duration::from_secs(20));
        assert_eq!(st["state"], serde_json::json!("FAILED"), "status: {st}");
        assert_eq!(st["error"], serde_json::json!("HTTP 404"));
        cancel(910_004);
        let _ = std::fs::remove_dir_all(&fx.dir);
    }

    #[test]
    fn cancel_removes_job() {
        let (fx, _data) = fixture("cancel", MODE_DRIP, 1024);
        start_fixture(&fx, 910_005).unwrap();
        assert!(cancel(910_005));
        assert!(status(910_005).is_none());
        let _ = std::fs::remove_dir_all(&fx.dir);
    }

    #[test]
    fn meta_rejects_empty_etag_and_generates_unique_tmp() {
        let dir = std::env::temp_dir().join(format!("dextop-dl-meta-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();
        let meta = dir.join("1.meta.json");
        std::fs::write(
            &meta,
            r#"{"finalUrl":"https://example.com/a","etag":"","chunks":[{"index":0,"start":0,"end":99,"current":50}]}"#,
        )
        .unwrap();
        assert!(load_meta(&meta, "https://example.com/a", "").is_empty());

        std::fs::write(
            &meta,
            r#"{"finalUrl":"https://example.com/a","etag":"\"v1\"","chunks":[{"index":0,"start":0,"end":99,"current":50}]}"#,
        )
        .unwrap();
        assert!(load_meta(&meta, "https://example.com/a", "").is_empty());
        assert_eq!(load_meta(&meta, "https://example.com/a", "\"v1\"").len(), 1);

        let t1 = meta_tmp_path(&meta);
        let t2 = meta_tmp_path(&meta);
        assert_ne!(t1, t2);
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn chunk_rejects_mismatched_content_range_and_short_206() {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let port = listener.local_addr().unwrap().port();
        let srv = std::thread::spawn(move || {
            for i in 0..2 {
                if let Ok((mut s, _)) = listener.accept() {
                    let _ = read_head(&mut s);
                    if i == 0 {
                        // Bad probe total? No, return valid 206 for probe.
                        let _ = s.write_all(b"HTTP/1.1 206 Partial Content\r\nContent-Range: bytes 0-0/10\r\nContent-Length: 1\r\nETag: \"e\"\r\n\r\na");
                    } else {
                        // Return mismatched total on chunk download.
                        let _ = s.write_all(b"HTTP/1.1 206 Partial Content\r\nContent-Range: bytes 0-9/99\r\nContent-Length: 10\r\n\r\n0123456789");
                    }
                }
            }
        });
        let dir = std::env::temp_dir().join(format!("dextop-dl-cr-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();
        let fx = Fixture {
            port,
            dir: dir.clone(),
            part: dir.join("f.part"),
            meta: dir.join("f.meta.json"),
        };
        start_fixture(&fx, 910_006).unwrap();
        let st = wait_terminal(910_006, Duration::from_secs(10));
        let _ = srv.join();
        assert_eq!(st["state"], serde_json::json!("FAILED"), "status: {st}");
        cancel(910_006);
        let _ = std::fs::remove_dir_all(&dir);
    }
}
