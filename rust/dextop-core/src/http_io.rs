//! Shared HTTP/TCP plumbing for the Rust-owned listeners (MCP, proxy,
//! relay, tracker, downloader): capped line reading, timeout connects,
//! TLS wrapping via rustls, bidirectional splicing, and a small
//! HTTP/1.1 client. Std-only networking plus rustls for HTTPS endpoints
//! (HTTPS proxies, OHTTP relay, HTTPS trackers/downloads).

use std::io::{BufRead, BufReader, Read, Write};
use std::net::{Shutdown, TcpStream, ToSocketAddrs};
use std::sync::OnceLock;
use std::time::Duration;

// --- line reading ----------------------------------------------------------

pub enum LineRead {
    Line(String),
    Eof,
    Oversize,
    IoError,
}

pub struct LineReader<R: Read> {
    inner: BufReader<R>,
    cap: usize,
    pushback: Option<u8>,
}

impl<R: Read> LineReader<R> {
    pub fn new(inner: R, cap: usize) -> Self {
        LineReader {
            inner: BufReader::with_capacity(16 * 1024, inner),
            cap,
            pushback: None,
        }
    }

    /// Pushes one byte back so the next reads see it first (used to peek
    /// the first byte of a connection without consuming buffered input).
    pub fn unread(&mut self, b: u8) {
        self.pushback = Some(b);
    }

    /// Mirrors the Kotlin readAsciiLine: skips '\r', stops at '\n', flags
    /// lines longer than `cap` non-CR bytes as Oversize. EOF before the
    /// first byte is Eof; EOF mid-line returns the partial line.
    pub fn read_line(&mut self) -> LineRead {
        let mut out: Vec<u8> = Vec::new();
        let mut first = true;
        if let Some(b) = self.pushback.take() {
            first = false;
            if b == b'\n' {
                return LineRead::Line(String::new());
            }
            if b != b'\r' {
                if self.cap == 0 {
                    return LineRead::Oversize;
                }
                out.push(b);
            }
        }
        loop {
            let avail = match self.inner.fill_buf() {
                Ok(buf) => buf,
                Err(_) => return LineRead::IoError,
            };
            if avail.is_empty() {
                return if first {
                    LineRead::Eof
                } else {
                    LineRead::Line(lossy(&out))
                };
            }
            first = false;
            let mut consume_len = avail.len();
            let mut done = false;
            if let Some(nl) = avail.iter().position(|&b| b == b'\n') {
                consume_len = nl + 1;
                done = true;
            }
            let slice = if done { &avail[..consume_len - 1] } else { avail };
            // Fast path: no '\r' in slice.
            if !slice.contains(&b'\r') {
                if out.len().saturating_add(slice.len()) > self.cap {
                    let rem = self.cap.saturating_sub(out.len());
                    self.inner.consume(rem + 1);
                    return LineRead::Oversize;
                }
                out.extend_from_slice(slice);
            } else {
                for (i, &b) in slice.iter().enumerate() {
                    if b != b'\r' {
                        if out.len() >= self.cap {
                            self.inner.consume(i + 1);
                            return LineRead::Oversize;
                        }
                        out.push(b);
                    }
                }
            }
            self.inner.consume(consume_len);
            if done {
                return LineRead::Line(lossy(&out));
            }
        }
    }

    pub fn read_exact_result(&mut self, buf: &mut [u8]) -> std::io::Result<usize> {
        let mut read = 0;
        while read < buf.len() {
            match self.read(&mut buf[read..]) {
                Ok(0) => break,
                Ok(n) => read += n,
                Err(e) if e.kind() == std::io::ErrorKind::Interrupted => continue,
                Err(e) => {
                    return if read > 0 {
                        Ok(read)
                    } else {
                        Err(e)
                    };
                }
            }
        }
        Ok(read)
    }

    pub fn read_exact_into(&mut self, buf: &mut [u8]) -> usize {
        self.read_exact_result(buf).unwrap_or(0)
    }
}

pub(crate) fn read_line_unbuffered<R: Read>(reader: &mut R, cap: usize) -> LineRead {
    let mut out: Vec<u8> = Vec::new();
    let mut first = true;
    let mut b = [0u8; 1];
    loop {
        match reader.read(&mut b) {
            Ok(0) => {
                return if first {
                    LineRead::Eof
                } else {
                    LineRead::Line(lossy(&out))
                };
            }
            Ok(_) => {
                first = false;
                if b[0] == b'\n' {
                    return LineRead::Line(lossy(&out));
                }
                if b[0] != b'\r' {
                    if out.len() >= cap {
                        return LineRead::Oversize;
                    }
                    out.push(b[0]);
                }
            }
            Err(e) if e.kind() == std::io::ErrorKind::Interrupted => continue,
            Err(_) => return LineRead::IoError,
        }
    }
}

pub(crate) const MAX_CHUNK_TRAILERS: usize = 64;
const MAX_RESPONSE_HEADERS: usize = 100;
const MAX_INTERIM_RESPONSES: usize = 5;

#[derive(Debug, Clone, PartialEq, Eq)]
pub(crate) enum ChunkedReadError {
    TooLarge,
    BadFormat(String),
    Truncated,
    IoError,
}

pub(crate) fn parse_chunk_size_strict_u64(line: &str) -> Option<u64> {
    let hex = line.split(';').next().unwrap_or("").trim();
    if hex.is_empty() || !hex.bytes().all(|b| b.is_ascii_hexdigit()) {
        return None;
    }
    u64::from_str_radix(hex, 16).ok()
}

pub(crate) fn parse_chunk_size_strict(line: &str) -> Option<usize> {
    parse_chunk_size_strict_u64(line).and_then(|v| usize::try_from(v).ok())
}

pub(crate) fn read_chunked_body_strict<R: Read>(
    reader: &mut LineReader<R>,
    max_body: usize,
) -> Result<Vec<u8>, ChunkedReadError> {
    let mut out: Vec<u8> = Vec::new();
    let mut scratch = [0u8; 8 * 1024];
    loop {
        let size_line = match reader.read_line() {
            LineRead::Line(l) => l,
            LineRead::Eof => return Err(ChunkedReadError::Truncated),
            LineRead::Oversize => {
                return Err(ChunkedReadError::BadFormat("oversized chunk header".to_string()));
            }
            LineRead::IoError => return Err(ChunkedReadError::IoError),
        };
        let size = parse_chunk_size_strict(&size_line)
            .ok_or_else(|| ChunkedReadError::BadFormat("bad chunk size".to_string()))?;
        if size == 0 {
            let mut trailers = 0usize;
            loop {
                match reader.read_line() {
                    LineRead::Line(trailer) if trailer.is_empty() => return Ok(out),
                    LineRead::Line(_) => {
                        trailers += 1;
                        if trailers > MAX_CHUNK_TRAILERS {
                            return Err(ChunkedReadError::BadFormat(
                                "too many chunk trailers".to_string(),
                            ));
                        }
                    }
                    LineRead::Eof => return Err(ChunkedReadError::Truncated),
                    LineRead::Oversize => {
                        return Err(ChunkedReadError::BadFormat(
                            "oversized chunk trailer".to_string(),
                        ));
                    }
                    LineRead::IoError => return Err(ChunkedReadError::IoError),
                }
            }
        }
        if size > max_body.saturating_sub(out.len()) {
            return Err(ChunkedReadError::TooLarge);
        }
        let mut remaining = size;
        while remaining > 0 {
            let to_read = remaining.min(scratch.len());
            match reader.read_exact_result(&mut scratch[..to_read]) {
                Ok(0) => return Err(ChunkedReadError::Truncated),
                Ok(n) => {
                    out.extend_from_slice(&scratch[..n]);
                    remaining -= n;
                }
                Err(_) => return Err(ChunkedReadError::IoError),
            }
        }
        match reader.read_line() {
            LineRead::Line(l) if l.is_empty() => {}
            LineRead::Line(_) => {
                return Err(ChunkedReadError::BadFormat(
                    "missing CRLF after chunk".to_string(),
                ));
            }
            LineRead::Eof => return Err(ChunkedReadError::Truncated),
            LineRead::Oversize => {
                return Err(ChunkedReadError::BadFormat(
                    "oversized chunk terminator".to_string(),
                ));
            }
            LineRead::IoError => return Err(ChunkedReadError::IoError),
        }
    }
}

pub(crate) enum BodyFraming {
    Chunked,
    Fixed(u64),
    CloseDelimited,
}

pub(crate) fn parse_body_framing(headers: &[(String, String)]) -> Result<BodyFraming, String> {
    let mut has_chunked = false;
    let mut has_other_te = false;
    for (k, v) in headers {
        if k.eq_ignore_ascii_case("transfer-encoding") {
            for tok in v.split(',') {
                let t = tok.trim().to_ascii_lowercase();
                if t.is_empty() {
                    continue;
                }
                if t == "chunked" {
                    has_chunked = true;
                } else {
                    has_other_te = true;
                }
            }
        }
    }
    let mut content_length: Option<u64> = None;
    for (k, v) in headers {
        if k.eq_ignore_ascii_case("content-length") {
            for part in v.split(',') {
                let trimmed = part.trim();
                if trimmed.is_empty() || !trimmed.bytes().all(|b| b.is_ascii_digit()) {
                    return Err("invalid content-length".to_string());
                }
                let parsed = trimmed
                    .parse::<u64>()
                    .map_err(|_| "invalid content-length".to_string())?;
                if content_length.is_some() {
                    return Err("duplicate content-length header".to_string());
                }
                content_length = Some(parsed);
            }
        }
    }
    if (has_chunked || has_other_te) && content_length.is_some() {
        return Err("conflicting transfer-encoding and content-length".to_string());
    }
    if has_other_te && !has_chunked {
        return Err("unsupported transfer-encoding".to_string());
    }
    if has_chunked {
        Ok(BodyFraming::Chunked)
    } else if let Some(len) = content_length {
        Ok(BodyFraming::Fixed(len))
    } else {
        Ok(BodyFraming::CloseDelimited)
    }
}

pub(crate) fn read_connect_response_unbuffered<S: Read>(
    stream: &mut S,
    max_header_line: usize,
    max_headers: usize,
) -> Result<(u16, String), String> {
    let status_line = match read_line_unbuffered(stream, max_header_line) {
        LineRead::Line(l) => l,
        LineRead::Eof => return Err("empty proxy CONNECT response".to_string()),
        LineRead::Oversize => return Err("oversized proxy CONNECT status line".to_string()),
        LineRead::IoError => return Err("proxy CONNECT status read error".to_string()),
    };
    let (code, _) = parse_status_line(&status_line)?;
    let mut count = 0usize;
    loop {
        match read_line_unbuffered(stream, max_header_line) {
            LineRead::Line(l) if l.is_empty() => break,
            LineRead::Line(_) => {
                count += 1;
                if count > max_headers {
                    return Err("too many proxy CONNECT headers".to_string());
                }
            }
            LineRead::Eof => return Err("truncated proxy CONNECT headers".to_string()),
            LineRead::Oversize => return Err("oversized proxy CONNECT header".to_string()),
            LineRead::IoError => return Err("proxy CONNECT header read error".to_string()),
        }
    }
    Ok((code, status_line))
}

impl<R: Read> Read for LineReader<R> {
    fn read(&mut self, buf: &mut [u8]) -> std::io::Result<usize> {
        if !buf.is_empty() {
            if let Some(b) = self.pushback.take() {
                buf[0] = b;
                return Ok(1);
            }
        }
        self.inner.read(buf)
    }
}

pub fn lossy(bytes: &[u8]) -> String {
    String::from_utf8_lossy(bytes).into_owned()
}

pub fn read_exact<R: Read>(reader: &mut R, count: usize) -> Result<Vec<u8>, String> {
    let mut buf = vec![0u8; count];
    let mut offset = 0;
    while offset < count {
        match reader.read(&mut buf[offset..]) {
            Ok(0) => return Err(format!("Unexpected EOF reading {count} bytes")),
            Ok(n) => offset += n,
            Err(e) => return Err(format!("read failed: {e}")),
        }
    }
    Ok(buf)
}

// --- streams ----------------------------------------------------------------

pub enum AnyStream {
    Plain(TcpStream),
    /// TLS stream plus a clone of the underlying socket taken before
    /// wrapping, used to force-unblock the peer copy thread on teardown.
    Tls(
        Box<rustls::StreamOwned<rustls::client::ClientConnection, TcpStream>>,
        Option<TcpStream>,
    ),
}

impl AnyStream {
    /// A cloneable handle for shutdown-signalling the peer direction.
    pub fn shutdown_handle(&self) -> Option<TcpStream> {
        match self {
            AnyStream::Plain(s) => s.try_clone().ok(),
            AnyStream::Tls(_, handle) => handle.as_ref().and_then(|s| s.try_clone().ok()),
        }
    }

    pub fn set_timeouts(&self, read: Option<Duration>, write: Option<Duration>) {
        match self {
            AnyStream::Plain(s) => {
                let _ = s.set_read_timeout(read);
                let _ = s.set_write_timeout(write);
            }
            AnyStream::Tls(_, handle) => {
                // The stored handle shares the same socket options.
                if let Some(s) = handle {
                    let _ = s.set_read_timeout(read);
                    let _ = s.set_write_timeout(write);
                }
            }
        }
    }
}

impl Read for AnyStream {
    fn read(&mut self, buf: &mut [u8]) -> std::io::Result<usize> {
        match self {
            AnyStream::Plain(s) => s.read(buf),
            AnyStream::Tls(s, _) => s.read(buf),
        }
    }
}

impl Write for AnyStream {
    fn write(&mut self, buf: &[u8]) -> std::io::Result<usize> {
        match self {
            AnyStream::Plain(s) => s.write(buf),
            AnyStream::Tls(s, _) => s.write(buf),
        }
    }
    fn flush(&mut self) -> std::io::Result<()> {
        match self {
            AnyStream::Plain(s) => s.flush(),
            AnyStream::Tls(s, _) => s.flush(),
        }
    }
}

fn shutdown_both(a: &Option<TcpStream>, b: &Option<TcpStream>) {
    if let Some(s) = a {
        let _ = s.shutdown(Shutdown::Both);
    }
    if let Some(s) = b {
        let _ = s.shutdown(Shutdown::Both);
    }
}

/// Thread-shareable stream wrapper: each read/write locks briefly, so the
/// two splice directions can share both streams (TLS streams cannot be
/// split into halves). A blocking read holds the lock until data/timeout;
/// shutdown handles force blocked reads to return on teardown.
pub struct SharedStream(pub std::sync::Arc<std::sync::Mutex<AnyStream>>);

impl SharedStream {
    pub fn new(stream: AnyStream) -> Self {
        SharedStream(std::sync::Arc::new(std::sync::Mutex::new(stream)))
    }
    pub fn clone_shared(&self) -> Self {
        SharedStream(self.0.clone())
    }
    pub fn shutdown_handle(&self) -> Option<TcpStream> {
        self.0.lock().unwrap_or_else(|e| e.into_inner()).shutdown_handle()
    }
    fn with<T>(&self, f: impl FnOnce(&mut AnyStream) -> T) -> T {
        let mut g = self.0.lock().unwrap_or_else(|e| e.into_inner());
        f(&mut g)
    }
}

impl Read for SharedStream {
    fn read(&mut self, buf: &mut [u8]) -> std::io::Result<usize> {
        self.with(|s| s.read(buf))
    }
}

impl Write for SharedStream {
    fn write(&mut self, buf: &[u8]) -> std::io::Result<usize> {
        self.with(|s| {
            let n = s.write(buf)?;
            if !matches!(s, AnyStream::Plain(_)) {
                let _ = s.flush();
            }
            Ok(n)
        })
    }
    fn write_all(&mut self, buf: &[u8]) -> std::io::Result<()> {
        self.with(|s| {
            s.write_all(buf)?;
            if !matches!(s, AnyStream::Plain(_)) {
                s.flush()?;
            }
            Ok(())
        })
    }
    fn flush(&mut self) -> std::io::Result<()> {
        self.with(|s| s.flush())
    }
}

/// One end of an `splice_io` pair: independent read/write halves (the
/// client side keeps its buffered reader) plus a shutdown handle.
pub struct DuplexEnd {
    pub reader: Box<dyn Read + Send>,
    pub writer: Box<dyn Write + Send>,
    pub shutdown: Option<TcpStream>,
}

/// Bidirectional copy with per-chunk flush (mirrors the Kotlin splice):
/// when one direction ends, both sockets are shut down to unblock the peer.
pub fn splice_io(a: DuplexEnd, b: DuplexEnd) {
    splice_io_inner(a, b, None);
}

/// Like `splice_io`, but reads retry on would-block/timeout (with the
/// given idle limit) instead of ending the copy. Used when one end is a
/// `SharedStream`: its mutex must not be held across a long blocking
/// read or the opposite direction's write can never acquire it, so the
/// underlying socket gets a short read timeout and the copy polls,
/// releasing the lock between attempts.
pub fn splice_io_polling(a: DuplexEnd, b: DuplexEnd, idle_limit: std::time::Duration) {
    splice_io_inner(a, b, Some(idle_limit));
}

fn splice_io_inner(mut a: DuplexEnd, mut b: DuplexEnd, idle_limit: Option<std::time::Duration>) {
    let ah = a.shutdown.take();
    let bh = b.shutdown.take();
    let ah2 = ah.as_ref().and_then(|s| s.try_clone().ok());
    let bh2 = bh.as_ref().and_then(|s| s.try_clone().ok());
    let down = match std::thread::Builder::new()
        .name("dextop-splice".to_string())
        .spawn(move || {
            match idle_limit {
                Some(limit) => copy_stream_polling(&mut b.reader, &mut a.writer, limit),
                None => copy_stream(&mut b.reader, &mut a.writer),
            }
            shutdown_both(&ah, &bh);
        }) {
        Ok(h) => h,
        Err(_) => {
            shutdown_both(&ah2, &bh2);
            return;
        }
    };
    match idle_limit {
        Some(limit) => copy_stream_polling(&mut a.reader, &mut b.writer, limit),
        None => copy_stream(&mut a.reader, &mut b.writer),
    }
    shutdown_both(&ah2, &bh2);
    let _ = down.join();
}

fn copy_stream_polling(
    src: &mut dyn Read,
    dst: &mut dyn Write,
    idle_limit: std::time::Duration,
) {
    let mut buf = [0u8; 32 * 1024];
    let mut last_progress = std::time::Instant::now();
    loop {
        match src.read(&mut buf) {
            Ok(0) => break,
            Ok(n) => {
                if dst.write_all(&buf[..n]).is_err() {
                    break;
                }
                last_progress = std::time::Instant::now();
            }
            Err(e)
                if matches!(
                    e.kind(),
                    std::io::ErrorKind::WouldBlock | std::io::ErrorKind::TimedOut
                ) =>
            {
                if last_progress.elapsed() > idle_limit {
                    break;
                }
            }
            Err(_) => break,
        }
    }
}

fn copy_stream(src: &mut dyn Read, dst: &mut dyn Write) {
    let mut buf = [0u8; 32 * 1024];
    loop {
        match src.read(&mut buf) {
            Ok(0) => break,
            Ok(n) => {
                if dst.write_all(&buf[..n]).is_err() {
                    break;
                }
            }
            Err(_) => break,
        }
    }
}

// --- connect / TLS ------------------------------------------------------------

/// Connects to the first reachable address returned by DNS (preferring IPv4
/// before IPv6 so unreachable IPv6 on mobile networks never stalls or breaks
/// requests). Multiple addresses share a bounded per-address connect timeout.
pub fn resolve_first(host: &str, port: u16, timeout: Duration) -> Result<TcpStream, String> {
    let addrs: Vec<std::net::SocketAddr> = (host, port)
        .to_socket_addrs()
        .map_err(|e| format!("resolve {host}:{port}: {e}"))?
        .collect();
    if addrs.is_empty() {
        return Err(format!("no address for {host}:{port}"));
    }
    let mut ordered = Vec::with_capacity(addrs.len());
    ordered.extend(addrs.iter().copied().filter(|a| a.is_ipv4()));
    ordered.extend(addrs.iter().copied().filter(|a| a.is_ipv6()));
    let per_addr = if ordered.len() > 1 {
        timeout.min(Duration::from_secs(4)).max(Duration::from_millis(500))
    } else {
        timeout
    };
    let mut last_err = String::new();
    for addr in ordered {
        match TcpStream::connect_timeout(&addr, per_addr) {
            Ok(stream) => {
                let _ = stream.set_nodelay(true);
                return Ok(stream);
            }
            Err(e) => last_err = format!("connect {host}:{port} ({addr}): {e}"),
        }
    }
    Err(last_err)
}

fn tls_config() -> &'static std::sync::Arc<rustls::ClientConfig> {
    static CFG: OnceLock<std::sync::Arc<rustls::ClientConfig>> = OnceLock::new();
    CFG.get_or_init(|| {
        let mut roots = rustls::RootCertStore::empty();
        roots.extend(webpki_roots::TLS_SERVER_ROOTS.iter().cloned());
        let mut cfg = rustls::ClientConfig::builder_with_provider(
            std::sync::Arc::new(rustls::crypto::ring::default_provider()),
        )
        .with_safe_default_protocol_versions()
        .expect("tls12+tls13 versions")
        .with_root_certificates(roots)
        .with_no_client_auth();
        // Disable rustls's default 256-session in-memory cache to save RAM and
        // prevent cross-profile session ticket reuse.
        cfg.resumption = rustls::client::Resumption::disabled();
        std::sync::Arc::new(cfg)
    })
}

pub fn wrap_tls(tcp: TcpStream, host: &str) -> Result<AnyStream, String> {
    let server_name: rustls::pki_types::ServerName<'static> =
        match host.parse::<std::net::IpAddr>() {
            Ok(std::net::IpAddr::V4(v4)) => Ok(rustls::pki_types::ServerName::IpAddress(
                rustls::pki_types::IpAddr::V4(rustls::pki_types::Ipv4Addr::from(v4.octets())),
            )),
            Ok(std::net::IpAddr::V6(v6)) => Ok(rustls::pki_types::ServerName::IpAddress(
                rustls::pki_types::IpAddr::V6(rustls::pki_types::Ipv6Addr::from(v6.segments())),
            )),
            Err(_) => rustls::pki_types::ServerName::try_from(host.to_string())
                .map_err(|e| format!("bad server name {host}: {e}")),
        }?;
    let handle = tcp.try_clone().ok();
    let mut conn = rustls::client::ClientConnection::new(tls_config().clone(), server_name)
        .map_err(|e| format!("tls client conn: {e}"))?;
    conn.set_buffer_limit(Some(64 * 1024));
    let stream = rustls::StreamOwned::new(conn, tcp);
    Ok(AnyStream::Tls(Box::new(stream), handle))
}

// --- URL + HTTP client ---------------------------------------------------------

pub struct ParsedUrl {
    pub https: bool,
    pub host: String,
    pub port: u16,
    pub path_query: String,
}

pub fn parse_url(url: &str) -> Result<ParsedUrl, String> {
    let (scheme, rest) = url
        .split_once("://")
        .ok_or_else(|| format!("missing scheme in url"))?;
    let https = match scheme.to_ascii_lowercase().as_str() {
        "https" => true,
        "http" => false,
        other => return Err(format!("unsupported scheme {other}")),
    };
    let (authority, path) = match rest.find(|c| c == '/' || c == '?' || c == '#') {
        Some(i) => (&rest[..i], &rest[i..]),
        None => (rest, "/"),
    };
    let authority = authority.rsplit('@').next().unwrap_or(authority);
    let (host, port) = if let Some(stripped) = authority.strip_prefix('[') {
        // IPv6 literal [::1]:port
        let end = stripped.find(']').ok_or("bad ipv6 authority")?;
        let h = &stripped[..end];
        let rest = &stripped[end + 1..];
        let p = if let Some(p) = rest.strip_prefix(':') {
            p.parse::<u16>().map_err(|_| "bad port")?
        } else if !rest.is_empty() {
            return Err("bad ipv6 authority".to_string());
        } else if https {
            443
        } else {
            80
        };
        (h.to_string(), p)
    } else if let Some((h, p)) = authority.rsplit_once(':') {
        let port = p.parse::<u16>().map_err(|_| "bad port")?;
        (h.to_string(), port)
    } else {
        (authority.to_string(), if https { 443 } else { 80 })
    };
    if host.is_empty() || host.bytes().any(|b| b <= b' ' || b == 0x7f) || port == 0 {
        return Err("invalid url host or port".to_string());
    }
    let path_query = if path.starts_with('?') {
        format!("/{path}")
    } else if path.is_empty() {
        "/".to_string()
    } else {
        // Strip fragment.
        path.split('#').next().unwrap_or("/").to_string()
    };
    Ok(ParsedUrl {
        https,
        host,
        port,
        path_query,
    })
}

pub struct HttpResponseData {
    pub status: u16,
    pub reason: String,
    pub headers: Vec<(String, String)>,
    pub body: Vec<u8>,
}

impl HttpResponseData {
    pub fn header(&self, name: &str) -> Option<String> {
        self.headers
            .iter()
            .find(|(k, _)| k.eq_ignore_ascii_case(name))
            .map(|(_, v)| v.clone())
    }
}

/// Minimal HTTP/1.1 client mirroring the HttpURLConnection behaviours the
/// shell relied on: status line + headers parse, Content-Length/chunked/
/// close-delimited bodies, optional redirect following (301/302/303 → GET).
/// Opens a TCP (and optional rustls TLS) connection suitable for HTTP/1.1
/// keep-alive reuse by a single scoped caller (e.g. `relay_listener`).
pub fn dial_http_stream(
    url: &str,
    connect_timeout: Duration,
    read_timeout: Duration,
) -> Result<AnyStream, String> {
    let parsed = parse_url(url)?;
    let tcp = resolve_first(&parsed.host, parsed.port, connect_timeout)?;
    let _ = tcp.set_read_timeout(Some(read_timeout));
    let _ = tcp.set_write_timeout(Some(read_timeout));
    if parsed.https {
        wrap_tls(tcp, &parsed.host)
    } else {
        Ok(AnyStream::Plain(tcp))
    }
}

/// Executes one HTTP/1.1 request over an existing `AnyStream` requesting
/// `Connection: keep-alive`. Returns `(response, Some(stream))` when the
/// socket is cleanly positioned for reuse (explicit Content-Length or chunked
/// body, HTTP/1.1 default keep-alive or HTTP/1.0 explicit keep-alive, and no
/// `Connection: close` header).
pub fn http_request_on_stream(
    mut stream: AnyStream,
    method: &str,
    url: &str,
    headers: &[(String, String)],
    body: &[u8],
    max_body: usize,
) -> Result<(HttpResponseData, Option<AnyStream>), String> {
    let parsed = parse_url(url)?;
    let head = build_request_head(method, &parsed, headers, body, false, "keep-alive")?;
    stream
        .write_all(head.as_bytes())
        .map_err(|e| format!("write request: {e}"))?;
    if !body.is_empty() {
        stream
            .write_all(body)
            .map_err(|e| format!("write body: {e}"))?;
    }
    let _ = stream.flush();

    let (is_http_1_1, status, reason, resp_headers, resp_body, has_framing) = {
        let mut reader = LineReader::new(&mut stream, 16 * 1024);
        let (is_http_1_1, status, reason, resp_headers) = read_response_head(&mut reader)?;
        let framing = parse_body_framing(&resp_headers)?;
        let has_framing = !matches!(framing, BodyFraming::CloseDelimited);
        let resp_body = if method == "HEAD" || matches!(status, 204 | 304) || (100..200).contains(&status) {
            Vec::new()
        } else {
            read_response_body_generic(&mut reader, framing, max_body)?
        };
        (is_http_1_1, status, reason, resp_headers, resp_body, has_framing)
    };
    let (has_close, has_keep_alive) = parse_connection_tokens(&resp_headers);
    let keep_alive_ok = (is_http_1_1 && !has_close) || (!is_http_1_1 && has_keep_alive && !has_close);
    let reusable = if has_framing && keep_alive_ok && status != 101 {
        Some(stream)
    } else {
        None
    };
    Ok((
        HttpResponseData {
            status,
            reason,
            headers: resp_headers,
            body: resp_body,
        },
        reusable,
    ))
}

pub fn http_request(
    method: &str,
    url: &str,
    headers: &[(String, String)],
    body: &[u8],
    connect_timeout: Duration,
    read_timeout: Duration,
    follow_redirects: bool,
    max_body: usize,
) -> Result<HttpResponseData, String> {
    let initial_parsed = parse_url(url)?;
    let mut current_url = url.to_string();
    let mut current_method = method.to_string();
    let mut has_body = !body.is_empty();
    for _hop in 0..=5 {
        let current_body: &[u8] = if has_body { body } else { &[] };
        let parsed = parse_url(&current_url)?;
        let cross_origin = !same_origin(&initial_parsed, &parsed);
        let head = build_request_head(
            &current_method,
            &parsed,
            headers,
            current_body,
            cross_origin,
            "close",
        )?;
        let tcp = resolve_first(&parsed.host, parsed.port, connect_timeout)?;
        let _ = tcp.set_read_timeout(Some(read_timeout));
        let _ = tcp.set_write_timeout(Some(read_timeout));
        let mut stream: AnyStream = if parsed.https {
            wrap_tls(tcp, &parsed.host)?
        } else {
            AnyStream::Plain(tcp)
        };
        stream
            .write_all(head.as_bytes())
            .map_err(|e| format!("write request: {e}"))?;
        if !current_body.is_empty() {
            stream
                .write_all(current_body)
                .map_err(|e| format!("write body: {e}"))?;
        }
        let _ = stream.flush();

        let mut reader = LineReader::new(&mut stream, 16 * 1024);
        let (_is_http_1_1, status, reason, resp_headers) = read_response_head(&mut reader)?;

        if follow_redirects && matches!(status, 301 | 302 | 303 | 307 | 308) {
            if let Some(location) = header_value(&resp_headers, "location").map(|s| s.to_string()) {
                current_url = resolve_redirect(&current_url, &location, &parsed)?;
                if matches!(status, 301 | 302 | 303) {
                    current_method = "GET".to_string();
                    has_body = false;
                }
                continue;
            }
        }

        let resp_body = if current_method == "HEAD" || matches!(status, 204 | 304) || (100..200).contains(&status) {
            Vec::new()
        } else {
            let framing = parse_body_framing(&resp_headers)?;
            read_response_body_generic(&mut reader, framing, max_body)?
        };
        return Ok(HttpResponseData {
            status,
            reason,
            headers: resp_headers,
            body: resp_body,
        });
    }
    Err("too many redirects".to_string())
}

fn build_request_head(
    method: &str,
    parsed: &ParsedUrl,
    headers: &[(String, String)],
    body: &[u8],
    strip_auth_headers: bool,
    connection: &str,
) -> Result<String, String> {
    use std::fmt::Write as _;
    let host_header = format_host_header(&parsed.host, parsed.port, default_port(parsed.https));
    if has_crlf_or_nul(method)
        || has_crlf_or_nul(&parsed.path_query)
        || has_crlf_or_nul(&host_header)
    {
        return Err("invalid control character in request".to_string());
    }
    let mut head = String::with_capacity(192);
    let _ = write!(
        head,
        "{method} {} HTTP/1.1\r\nHost: {host_header}\r\n",
        parsed.path_query
    );
    for (k, v) in headers {
        if has_crlf_or_nul(k) || has_crlf_or_nul(v) {
            return Err("invalid control character in header".to_string());
        }
        if k.eq_ignore_ascii_case("host")
            || k.eq_ignore_ascii_case("content-length")
            || k.eq_ignore_ascii_case("connection")
        {
            continue;
        }
        if strip_auth_headers
            && (k.eq_ignore_ascii_case("authorization")
                || k.eq_ignore_ascii_case("cookie")
                || k.eq_ignore_ascii_case("proxy-authorization"))
        {
            continue;
        }
        let _ = write!(head, "{k}: {v}\r\n");
    }
    if !body.is_empty() || matches!(method, "POST" | "PUT") {
        let _ = write!(head, "Content-Length: {}\r\n", body.len());
    }
    let _ = write!(head, "Connection: {connection}\r\n\r\n");
    Ok(head)
}

fn parse_connection_tokens(headers: &[(String, String)]) -> (bool, bool) {
    let mut has_close = false;
    let mut has_keep_alive = false;
    for (k, v) in headers {
        if k.eq_ignore_ascii_case("connection") {
            for tok in v.split(',') {
                let t = tok.trim().to_ascii_lowercase();
                if t == "close" {
                    has_close = true;
                } else if t == "keep-alive" {
                    has_keep_alive = true;
                }
            }
        }
    }
    (has_close, has_keep_alive)
}

fn has_crlf_or_nul(s: &str) -> bool {
    s.bytes().any(|b| matches!(b, b'\r' | b'\n' | b'\0'))
}

fn format_host_header(host: &str, port: u16, def_port: u16) -> String {
    let bracketed = if host.contains(':') && !host.starts_with('[') {
        format!("[{host}]")
    } else {
        host.to_string()
    };
    if port == def_port {
        bracketed
    } else {
        format!("{bracketed}:{port}")
    }
}

fn same_origin(a: &ParsedUrl, b: &ParsedUrl) -> bool {
    a.https == b.https && a.port == b.port && a.host.eq_ignore_ascii_case(&b.host)
}

fn default_port(https: bool) -> u16 {
    if https { 443 } else { 80 }
}

fn resolve_redirect(current_url: &str, location: &str, parsed: &ParsedUrl) -> Result<String, String> {
    let location = location.split('#').next().unwrap_or(location);
    let lower = location.to_ascii_lowercase();
    if lower.starts_with("http://") || lower.starts_with("https://") {
        return Ok(location.to_string());
    }
    let scheme = if parsed.https { "https" } else { "http" };
    if let Some(path) = location.strip_prefix("//") {
        return Ok(format!("{scheme}://{path}"));
    }
    let authority = format_host_header(&parsed.host, parsed.port, default_port(parsed.https));
    if location.starts_with('/') {
        return Ok(format!("{scheme}://{authority}{location}"));
    }
    // Relative to current path directory.
    let cur_path = parsed.path_query.split('?').next().unwrap_or("/");
    if location.starts_with('?') {
        return Ok(format!("{scheme}://{authority}{cur_path}{location}"));
    }
    let dir = match cur_path.rfind('/') {
        Some(i) => &cur_path[..=i],
        None => "/",
    };
    let _ = current_url;
    Ok(format!("{scheme}://{authority}{dir}{location}"))
}

pub(crate) fn parse_status_line_full(line: &str) -> Result<(bool, u16, String), String> {
    // HTTP/1.1 200 OK
    let mut parts = line.splitn(3, ' ');
    let version = parts.next().ok_or("bad status line")?;
    let is_http_1_1 = match version {
        "HTTP/1.1" => true,
        "HTTP/1.0" => false,
        _ => return Err(format!("unsupported HTTP version: {version}")),
    };
    let code_str = parts.next().ok_or("bad status code")?;
    if code_str.len() != 3 || !code_str.bytes().all(|b| b.is_ascii_digit()) {
        return Err("bad status code".to_string());
    }
    let code: u16 = code_str.parse().map_err(|_| "bad status code")?;
    if !(100..=599).contains(&code) {
        return Err("bad status code".to_string());
    }
    let reason = parts.next().unwrap_or("").to_string();
    Ok((is_http_1_1, code, reason))
}

fn parse_status_line(line: &str) -> Result<(u16, String), String> {
    let (_, code, reason) = parse_status_line_full(line)?;
    Ok((code, reason))
}

fn read_response_head<R: Read>(
    reader: &mut LineReader<R>,
) -> Result<(bool, u16, String, Vec<(String, String)>), String> {
    for _ in 0..=MAX_INTERIM_RESPONSES {
        let status_line = match reader.read_line() {
            LineRead::Line(l) => l,
            LineRead::Eof => return Err("empty response".to_string()),
            LineRead::Oversize => return Err("oversized status line".to_string()),
            LineRead::IoError => return Err("status line read error".to_string()),
        };
        let (is_http_1_1, status, reason) = parse_status_line_full(&status_line)?;
        let mut resp_headers: Vec<(String, String)> = Vec::new();
        loop {
            match reader.read_line() {
                LineRead::Line(l) => {
                    if l.is_empty() {
                        break;
                    }
                    if let Some((k, v)) = l.split_once(':') {
                        resp_headers.push((k.trim().to_string(), v.trim().to_string()));
                    }
                    if resp_headers.len() > MAX_RESPONSE_HEADERS {
                        return Err("too many response headers".to_string());
                    }
                }
                _ => return Err("truncated response headers".to_string()),
            }
        }
        if (100..200).contains(&status) && status != 101 {
            continue;
        }
        return Ok((is_http_1_1, status, reason, resp_headers));
    }
    Err("too many interim 1xx responses".to_string())
}

fn header_value<'a>(headers: &'a [(String, String)], name: &str) -> Option<&'a str> {
    headers
        .iter()
        .find(|(k, _)| k.eq_ignore_ascii_case(name))
        .map(|(_, v)| v.as_str())
}

fn read_response_body_generic<R: Read>(
    reader: &mut LineReader<R>,
    framing: BodyFraming,
    max_body: usize,
) -> Result<Vec<u8>, String> {
    let cap = if max_body == 0 { 8 * 1024 * 1024 } else { max_body };
    let mut scratch = [0u8; 8 * 1024];
    match framing {
        BodyFraming::Chunked => read_chunked_body_strict(reader, cap).map_err(|e| match e {
            ChunkedReadError::TooLarge => "response body exceeds limit".to_string(),
            ChunkedReadError::BadFormat(m) => m,
            ChunkedReadError::Truncated => "truncated chunked body".to_string(),
            ChunkedReadError::IoError => "chunked body read error".to_string(),
        }),
        BodyFraming::Fixed(len_u64) => {
            if len_u64 > cap as u64 {
                return Err("response body exceeds limit".to_string());
            }
            let len = len_u64 as usize;
            let mut out: Vec<u8> = Vec::with_capacity(len.min(16 * 1024));
            let mut remaining = len;
            while remaining > 0 {
                let to_read = remaining.min(scratch.len());
                let n = reader
                    .read_exact_result(&mut scratch[..to_read])
                    .map_err(|e| format!("response body read error: {e}"))?;
                if n == 0 {
                    return Err("truncated response body".to_string());
                }
                out.extend_from_slice(&scratch[..n]);
                remaining -= n;
            }
            Ok(out)
        }
        BodyFraming::CloseDelimited => {
            let mut out: Vec<u8> = Vec::new();
            loop {
                let n = reader
                    .read_exact_result(&mut scratch)
                    .map_err(|e| format!("response body read error: {e}"))?;
                if n == 0 {
                    break;
                }
                if n > cap.saturating_sub(out.len()) {
                    return Err("response body exceeds limit".to_string());
                }
                out.extend_from_slice(&scratch[..n]);
            }
            Ok(out)
        }
    }
}

// --- Unified proxied HTTP/HTTPS client (Wave 2/3) --------------------------

#[derive(Clone, Debug)]
pub enum ProxyKind {
    Direct,
    Http,
    Https,
    Socks5,
    Socks4a,
}

#[derive(Clone, Debug)]
pub struct ProxySpec {
    pub kind: ProxyKind,
    pub host: String,
    pub port: u16,
    pub username: String,
    pub password: String,
}

impl ProxySpec {
    pub fn direct() -> Self {
        Self {
            kind: ProxyKind::Direct,
            host: String::new(),
            port: 0,
            username: String::new(),
            password: String::new(),
        }
    }

    pub fn from_json(v: Option<&serde_json::Value>) -> Self {
        Self::from_json_checked(v).unwrap_or_else(|_| Self::direct())
    }

    /// Fail-closed proxy parser: returns `Err` when a proxy object is present
    /// with a non-DIRECT type and invalid/missing host, port, or unknown type.
    pub fn from_json_checked(v: Option<&serde_json::Value>) -> Result<Self, String> {
        let Some(v) = v else {
            return Ok(Self::direct());
        };
        if v.is_null() {
            return Ok(Self::direct());
        }
        let Some(obj) = v.as_object() else {
            return Err("Invalid proxy configuration".to_string());
        };
        let host = obj
            .get("host")
            .and_then(|x| x.as_str())
            .unwrap_or("")
            .trim()
            .to_string();
        let port = obj.get("port").and_then(|x| x.as_i64()).unwrap_or(0);
        let kind_str = obj
            .get("type")
            .and_then(|x| x.as_str())
            .unwrap_or("DIRECT")
            .trim()
            .to_ascii_uppercase();
        let kind = match kind_str.as_str() {
            "" | "DIRECT" | "NONE" => ProxyKind::Direct,
            "HTTP" => ProxyKind::Http,
            "HTTPS" => ProxyKind::Https,
            "SOCKS5" => ProxyKind::Socks5,
            "SOCKS4A" => ProxyKind::Socks4a,
            other => return Err(format!("Unsupported proxy type: {other}")),
        };
        if matches!(kind, ProxyKind::Direct) {
            return Ok(Self::direct());
        }
        if host.is_empty() || !(1..=65535).contains(&port) {
            return Err("Invalid proxy host or port".to_string());
        }
        Ok(Self {
            kind,
            host,
            port: port as u16,
            username: obj
                .get("username")
                .and_then(|x| x.as_str())
                .unwrap_or("")
                .to_string(),
            password: obj
                .get("password")
                .and_then(|x| x.as_str())
                .unwrap_or("")
                .to_string(),
        })
    }
}

enum ClientIo {
    Tcp(TcpStream),
    Tls(Box<rustls::StreamOwned<rustls::ClientConnection, TcpStream>>),
    DoubleTls(
        Box<
            rustls::StreamOwned<
                rustls::ClientConnection,
                rustls::StreamOwned<rustls::ClientConnection, TcpStream>,
            >,
        >,
    ),
}

impl Read for ClientIo {
    fn read(&mut self, buf: &mut [u8]) -> std::io::Result<usize> {
        match self {
            ClientIo::Tcp(s) => s.read(buf),
            ClientIo::Tls(s) => s.read(buf),
            ClientIo::DoubleTls(s) => s.read(buf),
        }
    }
}

impl Write for ClientIo {
    fn write(&mut self, buf: &[u8]) -> std::io::Result<usize> {
        match self {
            ClientIo::Tcp(s) => s.write(buf),
            ClientIo::Tls(s) => s.write(buf),
            ClientIo::DoubleTls(s) => s.write(buf),
        }
    }
    fn flush(&mut self) -> std::io::Result<()> {
        match self {
            ClientIo::Tcp(s) => s.flush(),
            ClientIo::Tls(s) => s.flush(),
            ClientIo::DoubleTls(s) => s.flush(),
        }
    }
}

fn make_server_name(host: &str) -> Result<rustls::pki_types::ServerName<'static>, String> {
    match host.parse::<std::net::IpAddr>() {
        Ok(std::net::IpAddr::V4(v4)) => Ok(rustls::pki_types::ServerName::IpAddress(
            rustls::pki_types::IpAddr::V4(rustls::pki_types::Ipv4Addr::from(v4.octets())),
        )),
        Ok(std::net::IpAddr::V6(v6)) => Ok(rustls::pki_types::ServerName::IpAddress(
            rustls::pki_types::IpAddr::V6(rustls::pki_types::Ipv6Addr::from(v6.segments())),
        )),
        Err(_) => rustls::pki_types::ServerName::try_from(host.to_string())
            .map_err(|e| format!("bad server name {host}: {e}")),
    }
}

fn make_tls_conn(host: &str) -> Result<rustls::ClientConnection, String> {
    let sn = make_server_name(host)?;
    let mut conn = rustls::client::ClientConnection::new(tls_config().clone(), sn)
        .map_err(|e| format!("tls client conn: {e}"))?;
    conn.set_buffer_limit(Some(64 * 1024));
    Ok(conn)
}

fn b64_basic_auth(username: &str, password: &str) -> String {
    const TABLE: &[u8; 64] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    let raw = format!("{username}:{password}");
    let bytes = raw.as_bytes();
    let mut out = String::with_capacity(6 + ((bytes.len() + 2) / 3) * 4);
    out.push_str("Basic ");
    let mut i = 0;
    while i < bytes.len() {
        let b0 = bytes[i] as u32;
        let b1 = if i + 1 < bytes.len() { bytes[i + 1] as u32 } else { 0 };
        let b2 = if i + 2 < bytes.len() { bytes[i + 2] as u32 } else { 0 };
        let n = (b0 << 16) | (b1 << 8) | b2;
        out.push(TABLE[((n >> 18) & 63) as usize] as char);
        out.push(TABLE[((n >> 12) & 63) as usize] as char);
        out.push(if i + 1 < bytes.len() { TABLE[((n >> 6) & 63) as usize] as char } else { '=' });
        out.push(if i + 2 < bytes.len() { TABLE[(n & 63) as usize] as char } else { '=' });
        i += 3;
    }
    out
}

fn socks5_handshake<S: Read + Write>(
    stream: &mut S,
    target_host: &str,
    target_port: u16,
    username: &str,
    password: &str,
) -> Result<(), String> {
    let has_auth = !username.is_empty() || !password.is_empty();
    stream
        .write_all(&crate::profile::socks5_greeting_bytes(has_auth))
        .map_err(|e| format!("socks5 greeting: {e}"))?;
    let mut greeting = [0u8; 2];
    stream
        .read_exact(&mut greeting)
        .map_err(|e| format!("socks5 reply: {e}"))?;
    if greeting[0] != 0x05 {
        return Err("invalid socks5 version".to_string());
    }
    if greeting[1] == 0x02 {
        if !has_auth {
            return Err("socks5 proxy requires auth".to_string());
        }
        let auth = crate::profile::socks5_auth_bytes(username, password)
            .ok_or_else(|| "socks5 credentials too long".to_string())?;
        stream
            .write_all(&auth)
            .map_err(|e| format!("socks5 auth write: {e}"))?;
        let mut auth_resp = [0u8; 2];
        stream
            .read_exact(&mut auth_resp)
            .map_err(|e| format!("socks5 auth read: {e}"))?;
        if auth_resp[0] != 0x01 || auth_resp[1] != 0x00 {
            return Err("socks5 auth rejected".to_string());
        }
    } else if greeting[1] != 0x00 {
        return Err("socks5 method unsupported".to_string());
    }
    let req = crate::profile::socks5_connect_request(target_host, target_port as i64)
        .ok_or_else(|| "socks5 target host too long".to_string())?;
    stream
        .write_all(&req)
        .map_err(|e| format!("socks5 connect write: {e}"))?;
    let mut head = [0u8; 4];
    stream
        .read_exact(&mut head)
        .map_err(|e| format!("socks5 connect head: {e}"))?;
    if head[0] != 0x05 {
        return Err("invalid socks5 connect reply".to_string());
    }
    let addr_len = match head[3] {
        0x01 => 4usize,
        0x03 => {
            let mut b = [0u8; 1];
            stream
                .read_exact(&mut b)
                .map_err(|e| format!("socks5 domain len: {e}"))?;
            b[0] as usize
        }
        0x04 => 16usize,
        _ => return Err("invalid socks5 atyp".to_string()),
    };
    let mut rest = [0u8; 257];
    stream
        .read_exact(&mut rest[..addr_len + 2])
        .map_err(|e| format!("socks5 bind read: {e}"))?;
    if head[1] != 0x00 {
        return Err(format!("socks5 connect failed ({})", head[1]));
    }
    Ok(())
}

fn socks4a_handshake<S: Read + Write>(
    stream: &mut S,
    target_host: &str,
    target_port: u16,
    username: &str,
) -> Result<(), String> {
    let req = crate::profile::socks4a_request(target_host, target_port as i64, username);
    if req.is_empty() {
        return Err("socks4a invalid request target or credentials".into());
    }
    stream
        .write_all(&req)
        .map_err(|e| format!("socks4a write: {e}"))?;
    let mut resp = [0u8; 8];
    stream
        .read_exact(&mut resp)
        .map_err(|e| format!("socks4a read: {e}"))?;
    if resp[1] != 0x5A {
        return Err(format!("socks4a rejected ({})", resp[1]));
    }
    Ok(())
}

fn http_connect_handshake<S: Read + Write>(
    stream: &mut S,
    target_host: &str,
    target_port: u16,
    username: &str,
    password: &str,
) -> Result<(), String> {
    let auth = if !username.is_empty() || !password.is_empty() {
        Some(b64_basic_auth(username, password))
    } else {
        None
    };
    let req = crate::profile::http_connect_request(target_host, target_port as i64, auth.as_deref());
    stream
        .write_all(&req)
        .map_err(|e| format!("proxy connect write: {e}"))?;
    let _ = stream.flush();
    let (code, _) = read_connect_response_unbuffered(stream, 16 * 1024, MAX_RESPONSE_HEADERS)?;
    if code != 200 {
        return Err(format!("proxy CONNECT HTTP {code}"));
    }
    Ok(())
}

fn open_client_io(
    target_host: &str,
    target_port: u16,
    target_tls: bool,
    proxy: &ProxySpec,
    connect_timeout: Duration,
    read_timeout: Duration,
) -> Result<ClientIo, String> {
    match proxy.kind {
        ProxyKind::Direct => {
            let tcp = resolve_first(target_host, target_port, connect_timeout)?;
            let _ = tcp.set_read_timeout(Some(read_timeout));
            let _ = tcp.set_write_timeout(Some(read_timeout));
            if target_tls {
                let conn = make_tls_conn(target_host)?;
                Ok(ClientIo::Tls(Box::new(rustls::StreamOwned::new(conn, tcp))))
            } else {
                Ok(ClientIo::Tcp(tcp))
            }
        }
        ProxyKind::Socks5 => {
            let mut tcp = resolve_first(&proxy.host, proxy.port, connect_timeout)?;
            let _ = tcp.set_read_timeout(Some(read_timeout));
            let _ = tcp.set_write_timeout(Some(read_timeout));
            socks5_handshake(&mut tcp, target_host, target_port, &proxy.username, &proxy.password)?;
            if target_tls {
                let conn = make_tls_conn(target_host)?;
                Ok(ClientIo::Tls(Box::new(rustls::StreamOwned::new(conn, tcp))))
            } else {
                Ok(ClientIo::Tcp(tcp))
            }
        }
        ProxyKind::Socks4a => {
            let mut tcp = resolve_first(&proxy.host, proxy.port, connect_timeout)?;
            let _ = tcp.set_read_timeout(Some(read_timeout));
            let _ = tcp.set_write_timeout(Some(read_timeout));
            socks4a_handshake(&mut tcp, target_host, target_port, &proxy.username)?;
            if target_tls {
                let conn = make_tls_conn(target_host)?;
                Ok(ClientIo::Tls(Box::new(rustls::StreamOwned::new(conn, tcp))))
            } else {
                Ok(ClientIo::Tcp(tcp))
            }
        }
        ProxyKind::Http => {
            let mut tcp = resolve_first(&proxy.host, proxy.port, connect_timeout)?;
            let _ = tcp.set_read_timeout(Some(read_timeout));
            let _ = tcp.set_write_timeout(Some(read_timeout));
            http_connect_handshake(&mut tcp, target_host, target_port, &proxy.username, &proxy.password)?;
            if target_tls {
                let conn = make_tls_conn(target_host)?;
                Ok(ClientIo::Tls(Box::new(rustls::StreamOwned::new(conn, tcp))))
            } else {
                Ok(ClientIo::Tcp(tcp))
            }
        }
        ProxyKind::Https => {
            let tcp = resolve_first(&proxy.host, proxy.port, connect_timeout)?;
            let _ = tcp.set_read_timeout(Some(read_timeout));
            let _ = tcp.set_write_timeout(Some(read_timeout));
            let proxy_conn = make_tls_conn(&proxy.host)?;
            let mut tls = rustls::StreamOwned::new(proxy_conn, tcp);
            http_connect_handshake(&mut tls, target_host, target_port, &proxy.username, &proxy.password)?;
            if target_tls {
                let target_conn = make_tls_conn(target_host)?;
                Ok(ClientIo::DoubleTls(Box::new(rustls::StreamOwned::new(
                    target_conn,
                    tls,
                ))))
            } else {
                Ok(ClientIo::Tls(Box::new(tls)))
            }
        }
    }
}

pub fn http_request_proxied(
    method: &str,
    url: &str,
    headers: &[(String, String)],
    body: &[u8],
    proxy: &ProxySpec,
    connect_timeout: Duration,
    read_timeout: Duration,
    max_redirects: usize,
    require_https: bool,
    max_body: usize,
) -> Result<HttpResponseData, String> {
    let initial_parsed = parse_url(url)?;
    let mut current_url = url.to_string();
    let mut current_method = method.to_string();
    let mut has_body = !body.is_empty();
    for _hop in 0..=max_redirects {
        let parsed = parse_url(&current_url)?;
        if require_https && !parsed.https {
            return Err("non-HTTPS URL rejected".to_string());
        }
        let cross_origin = !same_origin(&initial_parsed, &parsed);
        let current_body: &[u8] = if has_body { body } else { &[] };
        let head = build_request_head(
            &current_method,
            &parsed,
            headers,
            current_body,
            cross_origin,
            "close",
        )?;
        let mut stream = open_client_io(
            &parsed.host,
            parsed.port,
            parsed.https,
            proxy,
            connect_timeout,
            read_timeout,
        )?;
        stream
            .write_all(head.as_bytes())
            .map_err(|e| format!("write request: {e}"))?;
        if !current_body.is_empty() {
            stream
                .write_all(current_body)
                .map_err(|e| format!("write body: {e}"))?;
        }
        let _ = stream.flush();

        let mut reader = LineReader::new(&mut stream, 16 * 1024);
        let (_is_http_1_1, status, reason, resp_headers) = read_response_head(&mut reader)?;

        if max_redirects > 0 && matches!(status, 301 | 302 | 303 | 307 | 308) {
            if let Some(location) = header_value(&resp_headers, "location").map(|s| s.to_string()) {
                current_url = resolve_redirect(&current_url, &location, &parsed)?;
                if matches!(status, 301 | 302 | 303) {
                    current_method = "GET".to_string();
                    has_body = false;
                }
                continue;
            }
        }

        let resp_body = if current_method == "HEAD" || matches!(status, 204 | 304) || (100..200).contains(&status) {
            Vec::new()
        } else {
            let framing = parse_body_framing(&resp_headers)?;
            read_response_body_generic(&mut reader, framing, max_body)?
        };
        return Ok(HttpResponseData {
            status,
            reason,
            headers: resp_headers,
            body: resp_body,
        });
    }
    Err("too many redirects".to_string())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn http_request_proxied_direct_loopback() {
        let listener = std::net::TcpListener::bind(("127.0.0.1", 0)).unwrap();
        let port = listener.local_addr().unwrap().port();
        let srv = std::thread::spawn(move || {
            if let Ok((mut s, _)) = listener.accept() {
                let mut buf = [0u8; 512];
                let _ = s.read(&mut buf);
                let _ = s.write_all(
                    b"HTTP/1.1 200 OK\r\nContent-Length: 5\r\nETag: \"abc\"\r\n\r\nhello",
                );
            }
        });
        let resp = http_request_proxied(
            "GET",
            &format!("http://127.0.0.1:{port}/test"),
            &[("Accept".to_string(), "text/plain".to_string())],
            &[],
            &ProxySpec::direct(),
            Duration::from_secs(3),
            Duration::from_secs(3),
            0,
            false,
            1024,
        )
        .unwrap();
        let _ = srv.join();
        assert_eq!(resp.status, 200);
        assert_eq!(resp.header("etag").as_deref(), Some("\"abc\""));
        assert_eq!(resp.body, b"hello");
    }

    #[test]
    fn proxy_spec_from_json_checked_fails_closed() {
        assert!(ProxySpec::from_json_checked(None).is_ok());
        assert!(ProxySpec::from_json_checked(Some(&serde_json::json!({"type": "DIRECT"}))).is_ok());
        assert!(ProxySpec::from_json_checked(Some(&serde_json::json!({
            "type": "SOCKS5",
            "host": "127.0.0.1",
            "port": 1080
        }))).is_ok());
        assert!(ProxySpec::from_json_checked(Some(&serde_json::json!({
            "type": "SOCKS5",
            "host": "",
            "port": 1080
        }))).is_err());
        assert!(ProxySpec::from_json_checked(Some(&serde_json::json!({
            "type": "HTTP",
            "host": "127.0.0.1",
            "port": 0
        }))).is_err());
        assert!(ProxySpec::from_json_checked(Some(&serde_json::json!({
            "type": "BOGUS",
            "host": "127.0.0.1",
            "port": 8080
        }))).is_err());
    }

    #[test]
    fn resolve_redirect_brackets_ipv6_and_rejects_bad_content_length() {
        let parsed = ParsedUrl {
            https: false,
            host: "::1".to_string(),
            port: 8080,
            path_query: "/a".to_string(),
        };
        assert_eq!(
            resolve_redirect("http://[::1]:8080/a", "/b", &parsed).unwrap(),
            "http://[::1]:8080/b"
        );
        // Loopback server returning invalid Content-Length and truncated body
        for resp in [
            "HTTP/1.1 200 OK\r\nContent-Length: abc\r\nConnection: close\r\n\r\nhello",
            "HTTP/1.1 200 OK\r\nContent-Length: 20\r\nConnection: close\r\n\r\nshort",
        ] {
            let listener = std::net::TcpListener::bind("127.0.0.1:0").expect("bind");
            let addr = listener.local_addr().expect("addr");
            let body_bytes = resp.as_bytes().to_vec();
            let handle = std::thread::spawn(move || {
                if let Ok((mut s, _)) = listener.accept() {
                    use std::io::{Read, Write};
                    let mut req = [0u8; 512];
                    let _ = s.read(&mut req);
                    let _ = s.write_all(&body_bytes);
                }
            });
            let url = format!("http://127.0.0.1:{}/t", addr.port());
            let direct = ProxySpec {
                kind: ProxyKind::Direct,
                host: String::new(),
                port: 0,
                username: String::new(),
                password: String::new(),
            };
            let res = http_request_proxied(
                "GET",
                &url,
                &[],
                &[],
                &direct,
                Duration::from_secs(3),
                Duration::from_secs(3),
                2,
                false,
                1024,
            );
            let _ = handle.join();
            assert!(res.is_err(), "expected error for bad response: {resp}");
        }
    }

    #[test]
    fn connect_handshake_preserves_tail_and_caps_headers() {
        use std::io::Cursor;
        let raw = b"HTTP/1.1 200 Connection Established\r\nProxy-Agent: test\r\n\r\nTAIL_BYTES";
        let mut cursor = Cursor::new(raw.as_slice());
        let (code, _) = read_connect_response_unbuffered(&mut cursor, 1024, 16).unwrap();
        assert_eq!(code, 200);
        let mut tail = Vec::new();
        cursor.read_to_end(&mut tail).unwrap();
        assert_eq!(tail, b"TAIL_BYTES");

        let mut many = b"HTTP/1.1 200 OK\r\n".to_vec();
        for i in 0..20 {
            many.extend_from_slice(format!("X-{i}: v\r\n").as_bytes());
        }
        many.extend_from_slice(b"\r\n");
        let mut c2 = Cursor::new(many.as_slice());
        assert!(read_connect_response_unbuffered(&mut c2, 1024, 16).is_err());

        let mut trunc = Cursor::new(&b"HTTP/1.1 200 OK\r\nX-A: 1\r\n"[..]);
        assert!(read_connect_response_unbuffered(&mut trunc, 1024, 16).is_err());
    }

    #[test]
    fn framing_interim_1xx_http10_and_chunked_strict() {
        // Duplicate/conflicting Content-Length and TE+CL rejected.
        assert!(parse_body_framing(&[
            ("Content-Length".into(), "5".into()),
            ("Content-Length".into(), "5".into()),
        ])
        .is_err());
        assert!(parse_body_framing(&[
            ("Transfer-Encoding".into(), "chunked".into()),
            ("Content-Length".into(), "5".into()),
        ])
        .is_err());

        // Strict chunked rejects '+', '-0', missing CRLF, truncated EOF, and excess trailers.
        for bad in [
            &b"+5\r\nhello\r\n0\r\n\r\n"[..],
            &b"-0\r\n\r\n"[..],
            &b"5\r\nhelloBAD\r\n0\r\n\r\n"[..],
            &b"5\r\nhello\r\n0\r\n"[..],
            &b"5\r\nhel"[..],
        ] {
            let mut r = LineReader::new(std::io::Cursor::new(bad), 1024);
            assert!(read_chunked_body_strict(&mut r, 1024).is_err());
        }
        let mut trailers = b"0\r\n".to_vec();
        for i in 0..=MAX_CHUNK_TRAILERS {
            trailers.extend_from_slice(format!("X-T{i}: v\r\n").as_bytes());
        }
        trailers.extend_from_slice(b"\r\n");
        let mut rt = LineReader::new(std::io::Cursor::new(trailers.as_slice()), 1024);
        assert!(read_chunked_body_strict(&mut rt, 1024).is_err());

        // Valid chunked + 1xx interim skipped.
        let mut r1xx = LineReader::new(
            std::io::Cursor::new(
                &b"HTTP/1.1 100 Continue\r\n\r\nHTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok"[..],
            ),
            1024,
        );
        let (is_11, status, _, hdrs) = read_response_head(&mut r1xx).unwrap();
        assert!(is_11 && status == 200);
        let framing = parse_body_framing(&hdrs).unwrap();
        assert_eq!(read_response_body_generic(&mut r1xx, framing, 1024).unwrap(), b"ok");

        // HTTP/1.0 without keep-alive is not reusable.
        let srv = std::net::TcpListener::bind(("127.0.0.1", 0)).unwrap();
        let port = srv.local_addr().unwrap().port();
        let th = std::thread::spawn(move || {
            if let Ok((mut s, _)) = srv.accept() {
                let mut buf = [0u8; 512];
                let _ = s.read(&mut buf);
                let _ = s.write_all(b"HTTP/1.0 200 OK\r\nContent-Length: 2\r\n\r\nhi");
            }
        });
        let stream = dial_http_stream(
            &format!("http://127.0.0.1:{port}/"),
            Duration::from_secs(2),
            Duration::from_secs(2),
        )
        .unwrap();
        let (resp, reuse) = http_request_on_stream(
            stream,
            "GET",
            &format!("http://127.0.0.1:{port}/"),
            &[],
            &[],
            1024,
        )
        .unwrap();
        let _ = th.join();
        assert_eq!(resp.body, b"hi");
        assert!(reuse.is_none());

        // http_request_proxied rejects CRLF injection and strips auth headers cross-origin.
        assert!(http_request_proxied(
            "GET",
            "http://127.0.0.1:1/",
            &[("X-Evil".into(), "a\r\nb".into())],
            &[],
            &ProxySpec::direct(),
            Duration::from_secs(1),
            Duration::from_secs(1),
            0,
            false,
            1024,
        )
        .is_err());
        let l1 = std::net::TcpListener::bind(("127.0.0.1", 0)).unwrap();
        let p1 = l1.local_addr().unwrap().port();
        let l2 = std::net::TcpListener::bind(("127.0.0.1", 0)).unwrap();
        let p2 = l2.local_addr().unwrap().port();
        let h1 = std::thread::spawn(move || {
            if let Ok((mut s, _)) = l1.accept() {
                let mut buf = [0u8; 1024];
                let _ = s.read(&mut buf);
                let resp = format!(
                    "HTTP/1.1 302 Found\r\nLocation: http://127.0.0.1:{p2}/dest\r\nContent-Length: 0\r\n\r\n"
                );
                let _ = s.write_all(resp.as_bytes());
            }
        });
        let h2 = std::thread::spawn(move || {
            let mut got = String::new();
            if let Ok((mut s, _)) = l2.accept() {
                let mut buf = [0u8; 1024];
                let n = s.read(&mut buf).unwrap_or(0);
                got = String::from_utf8_lossy(&buf[..n]).into_owned();
                let _ = s.write_all(b"HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok");
            }
            got
        });
        let r = http_request_proxied(
            "GET",
            &format!("http://127.0.0.1:{p1}/start"),
            &[
                ("Authorization".into(), "Bearer secret".into()),
                ("Cookie".into(), "sid=123".into()),
                ("Proxy-Authorization".into(), "Basic abc".into()),
            ],
            &[],
            &ProxySpec::direct(),
            Duration::from_secs(2),
            Duration::from_secs(2),
            2,
            false,
            1024,
        )
        .unwrap();
        let _ = h1.join();
        let dest_req = h2.join().unwrap().to_ascii_lowercase();
        assert_eq!(r.status, 200);
        assert!(!dest_req.contains("authorization:"));
        assert!(!dest_req.contains("cookie:"));
        assert!(!dest_req.contains("proxy-authorization:"));
    }
}
