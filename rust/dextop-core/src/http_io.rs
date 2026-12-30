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
/// body and no `Connection: close` header).
pub fn http_request_on_stream(
    mut stream: AnyStream,
    method: &str,
    url: &str,
    headers: &[(String, String)],
    body: &[u8],
    max_body: usize,
) -> Result<(HttpResponseData, Option<AnyStream>), String> {
    use std::fmt::Write as _;
    let parsed = parse_url(url)?;
    if has_crlf_or_nul(method) || has_crlf_or_nul(&parsed.path_query) || has_crlf_or_nul(&parsed.host) {
        return Err("invalid control character in request".to_string());
    }
    let mut head = String::with_capacity(192);
    let _ = write!(
        head,
        "{method} {} HTTP/1.1\r\nHost: {}\r\n",
        parsed.path_query,
        format_host_header(&parsed.host, parsed.port, default_port(parsed.https))
    );
    for (k, v) in headers {
        if has_crlf_or_nul(k) || has_crlf_or_nul(v) {
            return Err("invalid control character in header".to_string());
        }
        if k.eq_ignore_ascii_case("content-length") {
            continue;
        }
        let _ = write!(head, "{k}: {v}\r\n");
    }
    if !body.is_empty() || matches!(method, "POST" | "PUT") {
        let _ = write!(head, "Content-Length: {}\r\n", body.len());
    }
    head.push_str("Connection: keep-alive\r\n\r\n");
    stream
        .write_all(head.as_bytes())
        .map_err(|e| format!("write request: {e}"))?;
    if !body.is_empty() {
        stream
            .write_all(body)
            .map_err(|e| format!("write body: {e}"))?;
    }
    let _ = stream.flush();

    let (status, reason, resp_headers, resp_body, has_framing) = {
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
        let has_framing = header_value(&resp_headers, "content-length").is_some()
            || header_value(&resp_headers, "transfer-encoding")
                .is_some_and(|v| v.to_ascii_lowercase().contains("chunked"));
        let resp_body = if method == "HEAD" || matches!(status, 204 | 304) {
            Vec::new()
        } else {
            read_response_body(&mut reader, &resp_headers, max_body)?
        };
        (status, reason, resp_headers, resp_body, has_framing)
    };
    let wants_close = header_value(&resp_headers, "connection")
        .is_some_and(|v| v.to_ascii_lowercase().contains("close"));
    let reusable = if has_framing && !wants_close {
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
        if has_crlf_or_nul(&current_method) || has_crlf_or_nul(&parsed.path_query) || has_crlf_or_nul(&parsed.host) {
            return Err("invalid control character in request".to_string());
        }
        let cross_origin = !same_origin(&initial_parsed, &parsed);
        let tcp = resolve_first(&parsed.host, parsed.port, connect_timeout)?;
        let _ = tcp.set_read_timeout(Some(read_timeout));
        let _ = tcp.set_write_timeout(Some(read_timeout));
        let mut stream: AnyStream = if parsed.https {
            wrap_tls(tcp, &parsed.host)?
        } else {
            AnyStream::Plain(tcp)
        };
        let host_header = format_host_header(&parsed.host, parsed.port, default_port(parsed.https));
        let mut head = format!("{current_method} {} HTTP/1.1\r\nHost: {host_header}\r\n", parsed.path_query);
        for (k, v) in headers {
            if has_crlf_or_nul(k) || has_crlf_or_nul(v) {
                return Err("invalid control character in header".to_string());
            }
            if k.eq_ignore_ascii_case("content-length") {
                continue;
            }
            if cross_origin
                && (k.eq_ignore_ascii_case("authorization")
                    || k.eq_ignore_ascii_case("cookie")
                    || k.eq_ignore_ascii_case("proxy-authorization"))
            {
                continue;
            }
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

        let resp_body = if current_method == "HEAD" || matches!(status, 204 | 304) || (100..200).contains(&status) {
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
        let len: usize = len_str
            .trim()
            .parse()
            .map_err(|_| format!("invalid content-length: {len_str}"))?;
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
                return Err("truncated response body".to_string());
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
    let mut reader = LineReader::new(&mut *stream, 16 * 1024);
    let status_line = match reader.read_line() {
        LineRead::Line(l) => l,
        _ => return Err("empty proxy CONNECT response".to_string()),
    };
    let (code, _) = parse_status_line(&status_line)?;
    loop {
        match reader.read_line() {
            LineRead::Line(l) if l.is_empty() => break,
            LineRead::Line(_) => continue,
            _ => return Err("truncated proxy CONNECT headers".to_string()),
        }
    }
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

fn read_response_body_io(
    reader: &mut LineReader<&mut ClientIo>,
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
            let _ = reader.read_line();
        }
        return Ok(out);
    }
    if let Some(len_str) = header_value(headers, "content-length") {
        let len: usize = len_str
            .trim()
            .parse()
            .map_err(|_| "invalid content-length".to_string())?;
        if len > cap {
            return Err("response body exceeds limit".to_string());
        }
        let mut out: Vec<u8> = Vec::with_capacity(len.min(16 * 1024));
        let mut remaining = len;
        while remaining > 0 {
            let to_read = remaining.min(scratch.len());
            let n = reader.read_exact_into(&mut scratch[..to_read]);
            if n == 0 {
                return Err("truncated response body".to_string());
            }
            out.extend_from_slice(&scratch[..n]);
            remaining -= n;
        }
        return Ok(out);
    }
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
    let mut current_url = url.to_string();
    let mut current_method = method.to_string();
    let mut has_body = !body.is_empty();
    for _hop in 0..=max_redirects {
        let parsed = parse_url(&current_url)?;
        if require_https && !parsed.https {
            return Err("non-HTTPS URL rejected".to_string());
        }
        let mut stream = open_client_io(
            &parsed.host,
            parsed.port,
            parsed.https,
            proxy,
            connect_timeout,
            read_timeout,
        )?;
        let current_body: &[u8] = if has_body { body } else { &[] };
        let host_header = if parsed.port == default_port(parsed.https) {
            parsed.host.clone()
        } else {
            format!("{}:{}", parsed.host, parsed.port)
        };
        let mut head = format!(
            "{current_method} {} HTTP/1.1\r\nHost: {host_header}\r\n",
            parsed.path_query
        );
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
                .write_all(current_body)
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
            read_response_body_io(&mut reader, &resp_headers, max_body)?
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
}
