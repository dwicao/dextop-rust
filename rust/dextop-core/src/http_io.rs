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
    pushback: std::collections::VecDeque<u8>,
}

impl<R: Read> LineReader<R> {
    pub fn new(inner: R, cap: usize) -> Self {
        LineReader {
            inner: BufReader::with_capacity(16 * 1024, inner),
            cap,
            pushback: std::collections::VecDeque::new(),
        }
    }

    /// Pushes one byte back so the next reads see it first (used to peek
    /// the first byte of a connection without consuming buffered input).
    pub fn unread(&mut self, b: u8) {
        self.pushback.push_back(b);
    }

    fn next_byte(&mut self) -> std::io::Result<Option<u8>> {
        if let Some(b) = self.pushback.pop_front() {
            return Ok(Some(b));
        }
        let mut byte = [0u8; 1];
        match self.inner.read(&mut byte) {
            Ok(0) => Ok(None),
            Ok(_) => Ok(Some(byte[0])),
            Err(e) => Err(e),
        }
    }

    /// Mirrors the Kotlin readAsciiLine: skips '\r', stops at '\n', flags
    /// lines longer than `cap` non-CR bytes as Oversize. EOF before the
    /// first byte is Eof; EOF mid-line returns the partial line.
    pub fn read_line(&mut self) -> LineRead {
        let mut out: Vec<u8> = Vec::new();
        let mut first = true;
        loop {
            match self.next_byte() {
                Ok(None) => {
                    return if first {
                        LineRead::Eof
                    } else {
                        LineRead::Line(lossy(&out))
                    }
                }
                Ok(Some(b)) => {
                    first = false;
                    if b == b'\n' {
                        return LineRead::Line(lossy(&out));
                    }
                    if b != b'\r' {
                        if out.len() >= self.cap {
                            return LineRead::Oversize;
                        }
                        out.push(b);
                    }
                }
                Err(_) => return LineRead::IoError,
            }
        }
    }

    pub fn read_exact_into(&mut self, buf: &mut [u8]) -> usize {
        let mut read = 0;
        while read < buf.len() {
            match self.read(&mut buf[read..]) {
                Ok(0) => break,
                Ok(n) => read += n,
                Err(_) => break,
            }
        }
        read
    }
}

impl<R: Read> Read for LineReader<R> {
    fn read(&mut self, buf: &mut [u8]) -> std::io::Result<usize> {
        if !self.pushback.is_empty() {
            let n = buf.len().min(self.pushback.len());
            for slot in buf.iter_mut().take(n) {
                *slot = self.pushback.pop_front().unwrap();
            }
            return Ok(n);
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
        self.0.lock().ok()?.shutdown_handle()
    }
    fn with<T>(&self, f: impl FnOnce(&mut AnyStream) -> T) -> T {
        let mut g = self.0.lock().expect("stream lock poisoned");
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
        self.with(|s| s.write(buf))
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
    let down = std::thread::spawn(move || {
        match idle_limit {
            Some(limit) => copy_stream_polling(&mut b.reader, &mut a.writer, limit),
            None => copy_stream(&mut b.reader, &mut a.writer),
        }
        shutdown_both(&ah, &bh);
    });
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
    let mut buf = [0u8; 8 * 1024];
    let mut last_progress = std::time::Instant::now();
    loop {
        match src.read(&mut buf) {
            Ok(0) => break,
            Ok(n) => {
                if dst.write_all(&buf[..n]).is_err() {
                    break;
                }
                let _ = dst.flush();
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
                std::thread::sleep(std::time::Duration::from_millis(5));
            }
            Err(_) => break,
        }
    }
}

fn copy_stream(src: &mut dyn Read, dst: &mut dyn Write) {
    let mut buf = [0u8; 8 * 1024];
    loop {
        match src.read(&mut buf) {
            Ok(0) => break,
            Ok(n) => {
                if dst.write_all(&buf[..n]).is_err() {
                    break;
                }
                let _ = dst.flush();
            }
            Err(_) => break,
        }
    }
}

// --- connect / TLS ------------------------------------------------------------

pub fn resolve_first(host: &str, port: u16, timeout: Duration) -> Result<TcpStream, String> {
    let addrs: Vec<std::net::SocketAddr> = (host, port)
        .to_socket_addrs()
        .map_err(|e| format!("resolve {host}:{port}: {e}"))?
        .collect();
    let addr = addrs
        .first()
        .ok_or_else(|| format!("no address for {host}:{port}"))?;
    let stream = TcpStream::connect_timeout(addr, timeout)
        .map_err(|e| format!("connect {host}:{port}: {e}"))?;
    let _ = stream.set_nodelay(true);
    Ok(stream)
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
        } else if https {
            443
        } else {
            80
        };
        (h.to_string(), p)
    } else if let Some((h, p)) = authority.rsplit_once(':') {
        match p.parse::<u16>() {
            Ok(port) => (h.to_string(), port),
            Err(_) => (authority.to_string(), if https { 443 } else { 80 }),
        }
    } else {
        (authority.to_string(), if https { 443 } else { 80 })
    };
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
    let mut current_url = url.to_string();
    let mut current_method = method.to_string();
    let mut has_body = !body.is_empty();
    for _hop in 0..=5 {
        let current_body: &[u8] = if has_body { body } else { &[] };
        let parsed = parse_url(&current_url)?;
        let tcp = resolve_first(&parsed.host, parsed.port, connect_timeout)?;
        let _ = tcp.set_read_timeout(Some(read_timeout));
        let _ = tcp.set_write_timeout(Some(read_timeout));
        let mut stream: AnyStream = if parsed.https {
            wrap_tls(tcp, &parsed.host)?
        } else {
            AnyStream::Plain(tcp)
        };
        let host_header = if parsed.port == default_port(parsed.https) {
            parsed.host.clone()
        } else {
            format!("{}:{}", parsed.host, parsed.port)
        };
        let mut head = format!("{current_method} {} HTTP/1.1\r\nHost: {host_header}\r\n", parsed.path_query);
        for (k, v) in headers {
            head.push_str(&format!("{k}: {v}\r\n"));
        }
        if !current_body.is_empty() || matches!(current_method.as_str(), "POST" | "PUT") {
            head.push_str(&format!("Content-Length: {}\r\n", current_body.len()));
        }
        head.push_str("Connection: close\r\n\r\n");
        stream
            .write_all(head.as_bytes())
            .map_err(|e| format!("write request: {e}"))?;
        if !current_body.is_empty() {
            stream
                .write_all(&current_body)
                .map_err(|e| format!("write body: {e}"))?;
        }
        let _ = stream.flush();

        let mut reader = LineReader::new(&mut stream, 16 * 1024);
        let status_line = match reader.read_line() {
            LineRead::Line(l) => l,
            _ => return Err("empty response".to_string()),
        };
        let (status, reason) = parse_status_line(&status_line)?;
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
                    if resp_headers.len() > 100 {
                        return Err("too many response headers".to_string());
                    }
                }
                _ => return Err("truncated response headers".to_string()),
            }
        }

        if follow_redirects && matches!(status, 301 | 302 | 303 | 307 | 308) {
            if let Some(location) = resp_headers
                .iter()
                .find(|(k, _)| k.eq_ignore_ascii_case("location"))
                .map(|(_, v)| v.clone())
            {
                current_url = resolve_redirect(&current_url, &location, &parsed)?;
                if matches!(status, 301 | 302 | 303) {
                    current_method = "GET".to_string();
                    has_body = false;
                }
                continue;
            }
        }

        let resp_body = if current_method == "HEAD" {
            Vec::new()
        } else {
            read_response_body(&mut reader, &resp_headers, max_body)?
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

fn default_port(https: bool) -> u16 {
    if https { 443 } else { 80 }
}

fn resolve_redirect(current_url: &str, location: &str, parsed: &ParsedUrl) -> Result<String, String> {
    if location.contains("://") {
        return Ok(location.to_string());
    }
    let scheme = if parsed.https { "https" } else { "http" };
    if let Some(path) = location.strip_prefix("//") {
        return Ok(format!("{scheme}://{path}"));
    }
    if location.starts_with('/') {
        return Ok(format!("{scheme}://{}:{}{}", parsed.host, parsed.port, location));
    }
    // Relative to current path directory.
    let cur_path = parsed.path_query.split('?').next().unwrap_or("/");
    let dir = match cur_path.rfind('/') {
        Some(i) => &cur_path[..=i],
        None => "/",
    };
    let _ = current_url;
    Ok(format!(
        "{scheme}://{}:{}{}{}",
        parsed.host, parsed.port, dir, location
    ))
}

fn parse_status_line(line: &str) -> Result<(u16, String), String> {
    // HTTP/1.1 200 OK
    let mut parts = line.splitn(3, ' ');
    let _version = parts.next().ok_or("bad status line")?;
    let code: u16 = parts
        .next()
        .and_then(|s| s.parse().ok())
        .ok_or("bad status code")?;
    let reason = parts.next().unwrap_or("").to_string();
    Ok((code, reason))
}

fn header_value<'a>(headers: &'a [(String, String)], name: &str) -> Option<&'a str> {
    headers
        .iter()
        .find(|(k, _)| k.eq_ignore_ascii_case(name))
        .map(|(_, v)| v.as_str())
}

fn read_response_body(
    reader: &mut LineReader<&mut AnyStream>,
    headers: &[(String, String)],
    max_body: usize,
) -> Result<Vec<u8>, String> {
    let cap = if max_body == 0 { 8 * 1024 * 1024 } else { max_body };
    let chunked = header_value(headers, "transfer-encoding")
        .map(|v| v.to_ascii_lowercase().contains("chunked"))
        .unwrap_or(false);
    let mut scratch = [0u8; 8 * 1024];
    if chunked {
        let mut out: Vec<u8> = Vec::new();
        loop {
            let size_line = match reader.read_line() {
                LineRead::Line(l) => l,
                _ => return Err("truncated chunk header".to_string()),
            };
            let hex = size_line.split(';').next().unwrap_or("").trim();
            let size = usize::from_str_radix(hex, 16).map_err(|_| "bad chunk size")?;
            if size == 0 {
                loop {
                    match reader.read_line() {
                        LineRead::Line(l) if !l.is_empty() => continue,
                        _ => break,
                    }
                }
                break;
            }
            if size > cap.saturating_sub(out.len()) {
                return Err("response body exceeds limit".to_string());
            }
            let mut remaining = size;
            while remaining > 0 {
                let to_read = remaining.min(scratch.len());
                let n = reader.read_exact_into(&mut scratch[..to_read]);
                if n == 0 {
                    return Err("truncated chunk body".to_string());
                }
                out.extend_from_slice(&scratch[..n]);
                remaining -= n;
            }
            // Trailing CRLF line.
            let _ = reader.read_line();
        }
        return Ok(out);
    }
    if let Some(len_str) = header_value(headers, "content-length") {
        let len: usize = len_str.trim().parse().unwrap_or(0);
        if len > cap {
            return Err("response body exceeds limit".to_string());
        }
        // Stream incrementally instead of allocating an untrusted Content-Length upfront.
        let mut out: Vec<u8> = Vec::with_capacity(len.min(16 * 1024));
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
        return Ok(out);
    }
    // Close-delimited: read to EOF (bounded).
    let mut out: Vec<u8> = Vec::new();
    loop {
        let n = reader.read_exact_into(&mut scratch);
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
