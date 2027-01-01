//! Port of Kotlin `DownloadRangePlanner` + the pure helpers of
//! `DownloadHelper` (Content-Disposition filename extraction, torrent MIME
//! detection). The multi-connection transport itself stays in the Kotlin
//! shell (Android storage/MediaStore); planning and formatting live here.

pub const DEFAULT_MAX_CONNECTIONS: i64 = 8;
pub const MIN_CHUNK_SIZE_BYTES: i64 = 262_144; // 256 KiB

#[derive(Debug, Clone, PartialEq)]
pub struct DownloadChunk {
    pub index: i64,
    pub start_byte: i64,
    pub end_byte: i64,
    pub current_byte: i64,
}

impl DownloadChunk {
    pub fn bytes_completed(&self) -> i64 {
        (self.current_byte - self.start_byte).max(0)
    }
    pub fn is_complete(&self) -> bool {
        self.end_byte >= 0 && self.current_byte > self.end_byte
    }
}

pub fn compute_chunks(
    total_bytes: i64,
    supports_range: bool,
    max_connections: i64,
    min_chunk_bytes: i64,
) -> Vec<DownloadChunk> {
    if total_bytes <= 0 {
        return vec![DownloadChunk {
            index: 0,
            start_byte: 0,
            end_byte: -1,
            current_byte: 0,
        }];
    }
    if !supports_range
        || max_connections <= 1
        || min_chunk_bytes <= 0
        || total_bytes < min_chunk_bytes.saturating_mul(2)
    {
        return vec![DownloadChunk {
            index: 0,
            start_byte: 0,
            end_byte: total_bytes - 1,
            current_byte: 0,
        }];
    }
    let max_by_size = (total_bytes / min_chunk_bytes).max(1);
    let count = max_connections.min(max_by_size);
    let base_size = total_bytes / count;
    let mut out = Vec::with_capacity(count as usize);
    let mut offset: i64 = 0;
    for i in 0..count {
        let end = if i == count - 1 {
            total_bytes - 1
        } else {
            offset.saturating_add(base_size - 1)
        };
        out.push(DownloadChunk {
            index: i,
            start_byte: offset,
            end_byte: end,
            current_byte: offset,
        });
        offset = end.saturating_add(1);
    }
    out
}

/// Block-expansion for dynamic scheduling: splits each chunk's
/// remaining range into work blocks sized ~total/(connections*8)
/// (clamped to [256 KiB, 16 MiB], at most ~4096 blocks) so executor
/// workers can pull the next block when free instead of owning a fixed
/// segment. A partially-downloaded chunk keeps its completed prefix as
/// one complete row. Output tiles the same ranges, renumbered in start
/// order; `is_valid_resume_chunk_set` accepts the result (and any
/// permutation of it). Single-chunk/unknown-total inputs pass through.
pub fn expand_work_blocks(
    chunks: &[DownloadChunk],
    total_bytes: i64,
    max_connections: i64,
) -> Vec<DownloadChunk> {
    if chunks.len() <= 1 || total_bytes <= 0 {
        return chunks.to_vec();
    }
    const BLOCKS_PER_CONNECTION: i64 = 8;
    const MAX_BLOCK_BYTES: i64 = 16 * 1024 * 1024;
    const MAX_BLOCKS: i64 = 4096;
    let conns = max_connections.clamp(1, 32);
    let target_blocks = conns.saturating_mul(BLOCKS_PER_CONNECTION).max(1);
    let mut block = (total_bytes / target_blocks).clamp(MIN_CHUNK_SIZE_BYTES, MAX_BLOCK_BYTES);
    if total_bytes / block + 1 > MAX_BLOCKS {
        block = (total_bytes / MAX_BLOCKS + 1).max(block);
    }
    let mut sorted: Vec<DownloadChunk> = chunks.to_vec();
    sorted.sort_by_key(|c| c.start_byte);
    let mut out: Vec<DownloadChunk> = Vec::new();
    let mut next_index: i64 = 0;
    for c in &sorted {
        if c.end_byte < c.start_byte {
            out.push(DownloadChunk {
                index: next_index,
                ..c.clone()
            });
            next_index += 1;
            continue;
        }
        let rem_start = c.current_byte.clamp(c.start_byte, c.end_byte + 1);
        if rem_start > c.start_byte {
            out.push(DownloadChunk {
                index: next_index,
                start_byte: c.start_byte,
                end_byte: rem_start - 1,
                current_byte: rem_start,
            });
            next_index += 1;
        }
        let mut s = rem_start;
        while s <= c.end_byte {
            let e = s.saturating_add(block - 1).min(c.end_byte);
            out.push(DownloadChunk {
                index: next_index,
                start_byte: s,
                end_byte: e,
                current_byte: s,
            });
            next_index += 1;
            s = e + 1;
        }
    }
    out
}

pub fn is_valid_resume_chunk_set(chunks: &[DownloadChunk], total_bytes: i64) -> bool {
    if chunks.is_empty() || total_bytes <= 0 {
        return false;
    }
    // Order-insensitive tiling validation: work blocks may be stored in
    // any order (dynamic scheduling expands/renumbers them), so the set
    // is valid when indices are unique, progress stays within its
    // range, and ranges tile [0, total_bytes) exactly once sorted by
    // start. Legacy positional sets remain valid under this rule.
    let mut indices: Vec<i64> = chunks.iter().map(|c| c.index).collect();
    indices.sort_unstable();
    if indices.windows(2).any(|w| w[0] == w[1]) {
        return false;
    }
    for c in chunks {
        if c.end_byte < c.start_byte || c.end_byte >= i64::MAX {
            return false;
        }
        if c.current_byte < c.start_byte || c.current_byte > c.end_byte + 1 {
            return false;
        }
    }
    let mut sorted: Vec<&DownloadChunk> = chunks.iter().collect();
    sorted.sort_by_key(|c| c.start_byte);
    let mut expected_offset: i64 = 0;
    for c in sorted {
        if c.start_byte != expected_offset {
            return false;
        }
        expected_offset = c.end_byte + 1;
    }
    expected_offset == total_bytes
}

pub fn sum_downloaded_bytes(chunks: &[DownloadChunk]) -> i64 {
    chunks.iter().map(|c| c.bytes_completed()).sum()
}

pub fn format_bytes(bytes: i64) -> String {
    if bytes < 0 {
        return "Unknown".to_string();
    }
    if bytes < 1024 {
        return format!("{bytes} B");
    }
    let kb = bytes as f64 / 1024.0;
    if kb < 1024.0 {
        return format!("{kb:.1} KB");
    }
    let mb = kb / 1024.0;
    if mb < 1024.0 {
        return format!("{mb:.1} MB");
    }
    format!("{:.2} GB", mb / 1024.0)
}

pub fn format_speed(bytes_per_sec: i64) -> String {
    if bytes_per_sec <= 0 {
        String::new()
    } else {
        format!("{}/s", format_bytes(bytes_per_sec))
    }
}

pub fn format_eta(remaining_bytes: i64, speed_bytes_per_sec: i64) -> String {
    if remaining_bytes <= 0 || speed_bytes_per_sec <= 0 {
        return String::new();
    }
    let sec = remaining_bytes / speed_bytes_per_sec;
    let m = sec / 60;
    let s = sec % 60;
    if m > 0 {
        format!("{m}m {s}s")
    } else {
        format!("{s}s")
    }
}

pub fn parse_content_range_strict(header: Option<&str>) -> Option<(i64, i64, Option<i64>)> {
    let h = header?.trim();
    if h.len() < 6 || !h[..5].eq_ignore_ascii_case("bytes") || !h.as_bytes()[5].is_ascii_whitespace() {
        return None;
    }
    let rest = h[5..].trim();
    let (range_part, total_part) = rest.split_once('/')?;
    if total_part.contains('/') {
        return None;
    }
    let range_part = range_part.trim();
    let total_part = total_part.trim();
    let total = if total_part == "*" {
        None
    } else if total_part.is_empty() || !total_part.bytes().all(|b| b.is_ascii_digit()) {
        return None;
    } else {
        let v = total_part.parse::<i64>().ok()?;
        if v <= 0 {
            return None;
        }
        Some(v)
    };
    let (start_s, end_s) = range_part.split_once('-')?;
    if end_s.contains('-')
        || start_s.is_empty()
        || end_s.is_empty()
        || !start_s.bytes().all(|b| b.is_ascii_digit())
        || !end_s.bytes().all(|b| b.is_ascii_digit())
    {
        return None;
    }
    let start = start_s.parse::<i64>().ok()?;
    let end = end_s.parse::<i64>().ok()?;
    if start < 0 || end < start {
        return None;
    }
    if let Some(t) = total {
        if end >= t {
            return None;
        }
    }
    Some((start, end, total))
}

pub fn parse_content_range_total(header: Option<&str>) -> i64 {
    let Some(h) = header.map(str::trim) else { return -1 };
    if let Some((_, _, total)) = parse_content_range_strict(Some(h)) {
        return total.unwrap_or(-1);
    }
    // Also accept RFC 9110 unsatisfied-range form "bytes */<total>" (used by 416).
    if h.len() >= 6 && h[..5].eq_ignore_ascii_case("bytes") && h.as_bytes()[5].is_ascii_whitespace() {
        if let Some(total_part) = h[5..].trim().strip_prefix("*/") {
            let t = total_part.trim();
            if !t.is_empty() && t.bytes().all(|b| b.is_ascii_digit()) {
                return t.parse::<i64>().ok().filter(|v| *v > 0).unwrap_or(-1);
            }
        }
    }
    -1
}

pub fn is_unexpected_html_response(
    expected_filename: &str,
    expected_mime: Option<&str>,
    response_content_type: Option<&str>,
) -> bool {
    let actual = response_content_type
        .map(|s| s.split(';').next().unwrap_or("").trim().to_lowercase())
        .unwrap_or_default();
    if actual != "text/html" && actual != "application/xhtml+xml" {
        return false;
    }
    let expected = expected_mime
        .map(|s| s.split(';').next().unwrap_or("").trim().to_lowercase())
        .unwrap_or_default();
    if expected == "text/html" || expected == "application/xhtml+xml" {
        return false;
    }
    let ext = expected_filename
        .rsplit('.')
        .next()
        .unwrap_or("")
        .to_lowercase();
    !matches!(ext.as_str(), "html" | "htm" | "xhtml" | "mhtml")
}

pub fn is_transient_http_status(code: i64) -> bool {
    // 410 Gone joins the transient set: an expired signed link refreshes by
    // re-probing the original URL (and failing over to mirrors) on retry
    // instead of failing the download outright.
    code == 408 || code == 410 || code == 429 || (500..=504).contains(&code)
}

pub fn retry_delay_ms(attempt: i64) -> i64 {
    match attempt {
        0 => 1_500,
        1 => 3_500,
        _ => 6_000,
    }
}

/// Extracts an HTTP status code from a message like `"HTTP 502"` — the pure
/// core of Kotlin `isRetryableException` (the Kotlin shell keeps mapping
/// exception types; this decides transient-vs-fatal from the message).
pub fn extract_http_status(message: &str) -> Option<i64> {
    // \bHTTP (\d{3})\b
    let bytes = message.as_bytes();
    let needle = b"HTTP ";
    let mut i = 0;
    while i + needle.len() + 3 <= bytes.len() {
        if &bytes[i..i + needle.len()] == needle {
            let before_ok = i == 0 || !is_word_byte(bytes[i - 1]);
            let digits = &message[i + needle.len()..i + needle.len() + 3];
            let after_idx = i + needle.len() + 3;
            let after_ok = after_idx >= bytes.len() || !is_word_byte(bytes[after_idx]);
            if before_ok
                && after_ok
                && digits.bytes().all(|b| b.is_ascii_digit())
            {
                return digits.parse::<i64>().ok();
            }
        }
        i += 1;
    }
    None
}

fn is_word_byte(b: u8) -> bool {
    b.is_ascii_alphanumeric() || b == b'_'
}

/// Message-level retryability, mirroring the Kotlin loop body order:
/// HTML-instead-of-file is fatal, HTTP status decides by transience,
/// "Incomplete download" is retryable.
pub fn is_retryable_message(message: &str) -> Option<bool> {
    if message.to_lowercase().contains("html instead of downloadable file") {
        return Some(false);
    }
    if let Some(code) = extract_http_status(message) {
        return Some(is_transient_http_status(code));
    }
    if message.to_lowercase().contains("incomplete download") {
        return Some(true);
    }
    None
}

fn find_case_insensitive(haystack: &str, needle: &str, from: usize) -> Option<usize> {
    let h = haystack.as_bytes();
    let n = needle.as_bytes();
    if n.is_empty() || h.len() < n.len() || from > h.len() - n.len() {
        return None;
    }
    (from..=h.len() - n.len())
        .find(|&i| h[i..i + n.len()].eq_ignore_ascii_case(n))
}

/// Port of `DownloadHelper.extractContentDispositionFilename`.
pub fn extract_content_disposition_filename(header: Option<&str>) -> Option<String> {
    let header = header?;
    if header.trim().is_empty() {
        return None;
    }

    // filename* = <value>  (RFC 5987), preferred over filename=
    let mut star_from = 0;
    while let Some(star) = find_case_insensitive(header, "filename*", star_from) {
        let before_ok = star == 0
            || matches!(header.as_bytes()[star - 1], b';' | b' ' | b'\t' | b'\r' | b'\n');
        if !before_ok {
            star_from = star + "filename*".len();
            continue;
        }
        let after = &header[star + "filename*".len()..];
        let after = after.trim_start();
        if let Some(rest) = after.strip_prefix('=') {
            let value = rest.split(';').next().unwrap_or("").trim();
            let value = value.trim_matches(|c| c == '"' || c == '\'');
            if !value.is_empty() {
                let encoded_part = match value.find("''") {
                    Some(idx) => &value[idx + 2..],
                    None => value,
                };
                // RFC 5987 percent-decoding MUST preserve literal '+' (unlike form-urlencoded).
                let decoded = crate::url_resolver::percent_decode(encoded_part)
                    .trim()
                    .to_string();
                if !decoded.is_empty() {
                    return Some(decoded);
                }
            }
        }
        star_from = star + "filename*".len();
    }

    // filename = "quoted" | filename = token
    let mut search_from = 0;
    while let Some(pos) = find_case_insensitive(header, "filename", search_from) {
        let before_ok = pos == 0
            || matches!(
                header.as_bytes()[pos - 1],
                b';' | b' ' | b'\t' | b'\r' | b'\n'
            );
        if !before_ok {
            search_from = pos + "filename".len();
            continue;
        }
        let after_name = &header[pos + "filename".len()..];
        if after_name.starts_with('*') {
            search_from = pos + "filename*".len();
            continue;
        }
        let after = after_name.trim_start();
        let Some(rest) = after.strip_prefix('=') else {
            search_from = pos + "filename".len();
            continue;
        };
        let rest = rest.trim_start();
        if let Some(quoted) = rest.strip_prefix('"') {
            if let Some(end) = quoted.find('"') {
                let v = quoted[..end].trim().trim_matches(|c| c == '"' || c == '\'');
                if !v.is_empty() {
                    return Some(v.to_string());
                }
            }
            return None;
        }
        let token: String = rest
            .chars()
            .take_while(|c| !c.is_whitespace() && *c != ';')
            .collect();
        let v = token.trim().trim_matches(|c| c == '"' || c == '\'');
        if !v.is_empty() {
            return Some(v.to_string());
        }
        return None;
    }
    None
}

pub const TORRENT_MIME: &str = "application/x-bittorrent";

pub fn is_torrent_download(
    url: Option<&str>,
    content_type: Option<&str>,
    content_disposition: Option<&str>,
) -> bool {
    let mime = content_type
        .map(|s| s.split(';').next().unwrap_or("").trim().to_lowercase())
        .unwrap_or_default();
    if mime == TORRENT_MIME {
        return true;
    }
    if let Some(name) = extract_content_disposition_filename(content_disposition) {
        if name.to_lowercase().ends_with(".torrent") {
            return true;
        }
    }
    match url {
        None => false,
        Some(u) => {
            let clean = u.trim().to_lowercase();
            let path_part = clean.split('#').next().unwrap_or("").split('?').next().unwrap_or("");
            path_part.ends_with(".torrent")
        }
    }
}

pub fn sanitize_filename(raw: &str) -> String {
    let after_slash = raw.rsplit('/').next().unwrap_or("");
    let stripped: String = after_slash
        .rsplit('\\')
        .next()
        .unwrap_or("")
        .chars()
        .map(|c| {
            if (c as u32) <= 0x1F
                || c == '\x7F'
                || matches!(c, ':' | '*' | '?' | '"' | '<' | '>' | '|')
            {
                '_'
            } else {
                c
            }
        })
        .collect();
    let trimmed = stripped.trim();
    if trimmed.is_empty() || trimmed == "." || trimmed == ".." {
        "download.bin".to_string()
    } else {
        trimmed.to_string()
    }
}

pub fn header_ignore_case(headers: &[(String, String)], target: &str) -> Option<String> {
    headers
        .iter()
        .find(|(k, _)| k.eq_ignore_ascii_case(target))
        .map(|(_, v)| v.clone())
}

#[derive(Debug, Clone, PartialEq)]
pub enum RedirectDecision {
    Return,
    Redirect,
    Error(String),
}

/// Mirrors the redirect branch decisions in
/// `MultiConnectionDownloader.openConnectionWithRedirects`.
pub fn redirect_decision(
    code: i64,
    has_location: bool,
    redirects_done: i64,
    max_redirects: i64,
    current_is_https: bool,
    next_is_http: bool,
) -> RedirectDecision {
    if !(300..=399).contains(&code) {
        return RedirectDecision::Return;
    }
    if !has_location {
        return RedirectDecision::Error(format!("Redirect without Location ({code})"));
    }
    if current_is_https && next_is_http {
        return RedirectDecision::Error(
            "Blocked insecure HTTPS to HTTP downgrade redirect".to_string(),
        );
    }
    if redirects_done + 1 >= max_redirects {
        return RedirectDecision::Error(format!("Too many redirects ({max_redirects})"));
    }
    RedirectDecision::Redirect
}

pub fn next_unique_id(prev: i64, now_ms: i64) -> i64 {
    (prev + 1).max(now_ms)
}

/// Whether `now_min` (minutes since midnight; any sign accepted, normalized)
/// falls inside the scheduler window `[start_min, end_min)`.
/// A negative start or end disables the scheduler (always inside);
/// `start == end` is a 24h window (always inside); `start > end` wraps
/// overnight (e.g. 22:00-06:00). Adopted from Mister Download Manager's
/// queue/scheduler behavior, implemented clean-room.
pub fn in_scheduler_window(now_min: i64, start_min: i64, end_min: i64) -> bool {
    if start_min < 0 || end_min < 0 {
        return true;
    }
    let now = now_min.rem_euclid(1440);
    let start = start_min.rem_euclid(1440);
    let end = end_min.rem_euclid(1440);
    if start == end {
        return true;
    }
    if start < end {
        now >= start && now < end
    } else {
        now >= start || now < end
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum QueueDecision {
    Start,
    WaitForSlot,
    WaitForWindow,
}

/// Admission decision for starting one more download. `max_concurrent <= 0`
/// means unlimited slots (scheduler window still applies).
pub fn queue_admission(running: i64, max_concurrent: i64, in_window: bool) -> QueueDecision {
    if !in_window {
        return QueueDecision::WaitForWindow;
    }
    if max_concurrent > 0 && running >= max_concurrent {
        return QueueDecision::WaitForSlot;
    }
    QueueDecision::Start
}

/// Category folder name for a completed download, by extension first, then
/// MIME top-level type. Mirrors Mister Download Manager's file-type
/// categories (clean-room reimplementation).
pub fn download_category(filename: &str, mime: &str) -> &'static str {
    let lower_name = filename.to_ascii_lowercase();
    let ext = match lower_name.rsplit_once('.') {
        Some((_, e)) if !e.is_empty() => e,
        _ => "",
    };
    match ext {
        "mp4" | "mkv" | "webm" | "avi" | "mov" | "m4v" | "3gp" | "ts" | "wmv" | "flv" | "mpg"
        | "mpeg" | "m2ts" => return "Videos",
        "mp3" | "flac" | "wav" | "ogg" | "oga" | "m4a" | "aac" | "opus" | "wma" | "aiff" => {
            return "Music"
        }
        "jpg" | "jpeg" | "png" | "gif" | "webp" | "bmp" | "avif" | "svg" | "heic" | "heif"
        | "ico" | "tif" | "tiff" => return "Images",
        "pdf" | "doc" | "docx" | "xls" | "xlsx" | "ppt" | "pptx" | "txt" | "rtf" | "csv" | "md"
        | "epub" | "odt" | "ods" | "odp" => return "Documents",
        "zip" | "rar" | "7z" | "tar" | "gz" | "bz2" | "xz" | "zst" | "lz4" | "cab" | "iso" => {
            return "Archives"
        }
        "apk" | "exe" | "msi" | "dmg" | "deb" | "rpm" | "appimage" => return "Programs",
        _ => {}
    }
    let m = mime.trim().to_ascii_lowercase();
    if m.starts_with("text/html") {
        return "Other";
    }
    match m.split_once('/') {
        Some(("video", _)) => "Videos",
        Some(("audio", _)) => "Music",
        Some(("image", _)) => "Images",
        Some(("text", _)) => "Documents",
        _ => "Other",
    }
}

/// Same-file identity check before mixing segments across mirror sources:
/// totals must agree when both sides know them, and ETags must agree when
/// both sides present one (weak-validator prefix `W/` ignored).
pub fn mirrors_are_same_file(
    primary_total: i64,
    primary_etag: &str,
    cand_total: i64,
    cand_etag: &str,
) -> bool {
    if primary_total > 0 && cand_total > 0 && primary_total != cand_total {
        return false;
    }
    fn norm(e: &str) -> &str {
        let t = e.trim();
        t.strip_prefix("W/").unwrap_or(t)
    }
    let (p, c) = (norm(primary_etag), norm(cand_etag));
    if !p.is_empty() && !c.is_empty() && p != c {
        return false;
    }
    true
}

/// Token-bucket rate limiter state machine with injected time (pure).
/// `acquire` borrows `bytes` against the bucket (debt allowed) and returns
/// how many milliseconds the caller should sleep before proceeding.
/// Capacity is one second of rate (at least the borrowed chunk size);
/// a fresh bucket starts full so the first burst is not delayed.
#[derive(Debug, Clone)]
pub struct RateBucket {
    tokens: i64,
    last_ms: i64,
}

impl RateBucket {
    pub const fn new() -> RateBucket {
        RateBucket {
            tokens: 0,
            last_ms: 0,
        }
    }

    pub fn acquire(&mut self, now_ms: i64, bytes: i64, rate_bps: i64) -> i64 {
        if rate_bps <= 0 || bytes <= 0 {
            return 0;
        }
        if self.last_ms == 0 {
            self.tokens = rate_bps.max(bytes);
            self.last_ms = now_ms;
        }
        let elapsed = (now_ms - self.last_ms).max(0);
        self.last_ms = now_ms;
        let refill = elapsed.saturating_mul(rate_bps) / 1000;
        let capacity = rate_bps.max(bytes);
        self.tokens = self.tokens.saturating_add(refill).min(capacity);
        self.tokens -= bytes;
        if self.tokens >= 0 {
            0
        } else {
            ((-self.tokens).saturating_mul(1000) + rate_bps - 1) / rate_bps
        }
    }
}

impl Default for RateBucket {
    fn default() -> Self {
        Self::new()
    }
}

#[cfg(test)]
mod tests {
    #[test]
    fn sanitize_and_redirect() {
        assert_eq!(super::sanitize_filename("/a/b/file:name?.bin"), "file_name_.bin");
        assert_eq!(super::sanitize_filename("C:\\dir\\x.txt"), "x.txt");
        assert_eq!(super::sanitize_filename("  "), "download.bin");
        assert_eq!(
            super::header_ignore_case(&[("Content-Length".into(), "5".into())], "content-length"),
            Some("5".to_string())
        );
        use super::RedirectDecision::*;
        assert_eq!(super::redirect_decision(200, false, 0, 6, true, false), Return);
        assert_eq!(
            super::redirect_decision(302, false, 0, 6, true, false),
            Error("Redirect without Location (302)".to_string())
        );
        assert_eq!(
            super::redirect_decision(302, true, 0, 6, true, true),
            Error("Blocked insecure HTTPS to HTTP downgrade redirect".to_string())
        );
        assert_eq!(super::redirect_decision(302, true, 2, 6, true, false), Redirect);
        assert_eq!(
            super::redirect_decision(302, true, 5, 6, false, false),
            Error("Too many redirects (6)".to_string())
        );
        assert_eq!(super::next_unique_id(10, 5), 11);
        assert_eq!(super::next_unique_id(10, 99), 99);
    }

    use super::*;

    // Ported from DownloadRangePlannerTest.kt
    #[test]
    fn compute_chunks_splits_and_covers() {
        let total = 10_000_000;
        let chunks = compute_chunks(total, true, 4, MIN_CHUNK_SIZE_BYTES);
        assert_eq!(chunks.len(), 4);
        assert_eq!(chunks.first().unwrap().start_byte, 0);
        assert_eq!(chunks.last().unwrap().end_byte, total - 1);
        for w in chunks.windows(2) {
            assert_eq!(w[0].end_byte + 1, w[1].start_byte);
        }
        let covered: i64 = chunks.iter().map(|c| c.end_byte - c.start_byte + 1).sum();
        assert_eq!(covered, total);
    }

    #[test]
    fn compute_chunks_single_when_no_range_or_small() {
        let no_range = compute_chunks(10_000_000, false, 4, MIN_CHUNK_SIZE_BYTES);
        assert_eq!(no_range.len(), 1);
        assert_eq!(no_range[0].start_byte, 0);
        assert_eq!(no_range[0].end_byte, 9_999_999);
        let small = compute_chunks(100_000, true, 4, MIN_CHUNK_SIZE_BYTES);
        assert_eq!(small.len(), 1);
    }

    #[test]
    fn formatting_helpers() {
        assert_eq!(format_bytes(512), "512 B");
        assert_eq!(format_bytes(1536), "1.5 KB");
        assert_eq!(format_speed(2 * 1024 * 1024), "2.0 MB/s");
        assert_eq!(format_eta(125_000, 1_000), "2m 5s");
    }

    #[test]
    fn content_range_and_html_guards() {
        assert_eq!(parse_content_range_total(Some("bytes 0-0/524288000")), 524_288_000);
        assert_eq!(parse_content_range_total(Some("bytes 0-0/*")), -1);
        assert_eq!(parse_content_range_total(Some("bytes */1024")), 1024);
        assert_eq!(parse_content_range_total(Some("items 0-0/1024")), -1);
        assert_eq!(parse_content_range_total(Some("bytes 5-2/1024")), -1);
        assert_eq!(parse_content_range_total(Some("bytes 0-1024/1024")), -1);
        assert_eq!(parse_content_range_total(None), -1);

        assert!(is_unexpected_html_response(
            "archive.zip",
            Some("application/zip"),
            Some("text/html; charset=utf-8")
        ));
        assert!(!is_unexpected_html_response(
            "page.html",
            Some("text/html"),
            Some("text/html; charset=utf-8")
        ));
        assert!(!is_unexpected_html_response(
            "video.mp4",
            Some("video/mp4"),
            Some("application/octet-stream")
        ));

        assert_eq!(
            extract_content_disposition_filename(Some(
                "attachment; filename=\"fallback.mp4\"; filename*=UTF-8''My%20Video%20%281080p%29.mp4"
            ))
            .as_deref(),
            Some("My Video (1080p).mp4")
        );
        assert_eq!(
            extract_content_disposition_filename(Some("attachment; filename=\"release-v1.0.17.apk\""))
                .as_deref(),
            Some("release-v1.0.17.apk")
        );
        assert_eq!(extract_content_disposition_filename(Some("inline")), None);
    }

    #[test]
    fn resume_chunk_set_validation() {
        let total = 10_000_000;
        let mut chunks = compute_chunks(total, true, 4, MIN_CHUNK_SIZE_BYTES);
        assert!(is_valid_resume_chunk_set(&chunks, total));
        chunks[0].current_byte = chunks[0].end_byte + 1;
        chunks[1].current_byte = chunks[1].start_byte + 512;
        assert!(is_valid_resume_chunk_set(&chunks, total));
        assert!(!is_valid_resume_chunk_set(&chunks, total + 1));
        assert!(!is_valid_resume_chunk_set(
            &[DownloadChunk { index: 0, start_byte: -1, end_byte: 99, current_byte: 0 }],
            100
        ));
        assert!(!is_valid_resume_chunk_set(
            &[DownloadChunk { index: 0, start_byte: 0, end_byte: 99, current_byte: 105 }],
            100
        ));
        assert!(!is_valid_resume_chunk_set(&[], 100));
    }

    #[test]
    fn retry_helpers() {
        assert!(is_transient_http_status(503));
        assert!(is_transient_http_status(429));
        assert!(!is_transient_http_status(404));
        assert!(retry_delay_ms(0) < retry_delay_ms(1));
        assert_eq!(is_retryable_message("HTTP 502"), Some(true));
        assert_eq!(is_retryable_message("HTTP 403"), Some(false));
        assert_eq!(
            is_retryable_message("Server returned HTML instead of downloadable file"),
            Some(false)
        );
        assert_eq!(is_retryable_message("Incomplete download: got 3 of 10"), Some(true));
    }

    #[test]
    fn content_disposition_rfc5987_preserves_plus_and_word_boundary() {
        assert_eq!(
            extract_content_disposition_filename(Some("attachment; filename*=UTF-8''C++%20Guide+v1.pdf")).as_deref(),
            Some("C++ Guide+v1.pdf")
        );
        assert_eq!(
            extract_content_disposition_filename(Some("attachment; xfilename*=UTF-8''evil.exe; filename=\"good.txt\"")).as_deref(),
            Some("good.txt")
        );
        assert!(is_torrent_download(Some("https://example.com/linux.torrent"), None, None));
        assert!(is_torrent_download(Some("https://example.com/dl"), Some("application/x-bittorrent; charset=utf-8"), None));
        assert!(!is_torrent_download(Some("https://example.com/file.zip"), Some("application/zip"), None));
        assert_eq!(sanitize_filename(".."), "download.bin");
        assert_eq!(sanitize_filename("."), "download.bin");
        assert_eq!(sanitize_filename("a\x00b\x1fc.txt"), "a_b_c.txt");
        assert_eq!(
            extract_content_disposition_filename(Some("attachment; xfilename=\"evil.exe\"")),
            None
        );
    }

    #[test]
    fn scheduler_window_cases() {
        // Disabled scheduler: negative bounds always inside.
        assert!(in_scheduler_window(100, -1, -1));
        assert!(in_scheduler_window(100, -1, 500));
        // Same-day window 09:00-17:00, end exclusive.
        assert!(in_scheduler_window(540, 540, 1020));
        assert!(in_scheduler_window(1019, 540, 1020));
        assert!(!in_scheduler_window(1020, 540, 1020));
        assert!(!in_scheduler_window(539, 540, 1020));
        // Overnight wrap 22:00-06:00.
        assert!(in_scheduler_window(1320, 1320, 360));
        assert!(in_scheduler_window(0, 1320, 360));
        assert!(in_scheduler_window(359, 1320, 360));
        assert!(!in_scheduler_window(360, 1320, 360));
        assert!(!in_scheduler_window(1200, 1320, 360));
        // start == end: 24h window.
        assert!(in_scheduler_window(700, 600, 600));
        // Out-of-range minutes normalize into the day.
        assert!(in_scheduler_window(1440 + 540, 540, 1020));
        assert!(in_scheduler_window(-60, 1320, 360));
    }

    #[test]
    fn queue_admission_cases() {
        assert_eq!(queue_admission(0, 3, true), QueueDecision::Start);
        assert_eq!(queue_admission(2, 3, true), QueueDecision::Start);
        assert_eq!(queue_admission(3, 3, true), QueueDecision::WaitForSlot);
        assert_eq!(queue_admission(99, 0, true), QueueDecision::Start);
        assert_eq!(queue_admission(0, 3, false), QueueDecision::WaitForWindow);
    }

    #[test]
    fn rate_bucket_cases() {
        let mut b = RateBucket::new();
        // First burst free up to capacity (1s of rate).
        assert_eq!(b.acquire(1_000, 1_000, 1_000), 0);
        // Borrowing another 1s of bytes at the same instant waits 1s.
        assert_eq!(b.acquire(1_000, 1_000, 1_000), 1_000);
        // 1s later the refill restores the debt; 500 more bytes wait 500ms.
        assert_eq!(b.acquire(2_000, 500, 1_000), 500);
        // Unlimited rate never waits.
        assert_eq!(b.acquire(2_000, 10_000_000, 0), 0);
        // Long idle does not overflow and caps at capacity.
        assert_eq!(b.acquire(2_000 + 86_400_000, 1_000, 1_000), 0);
    }

    #[test]
    fn category_and_mirror_identity_cases() {
        assert_eq!(download_category("movie.MP4", ""), "Videos");
        assert_eq!(download_category("song.flac", "audio/flac"), "Music");
        assert_eq!(download_category("photo", "image/png"), "Images");
        assert_eq!(download_category("doc.pdf", "application/pdf"), "Documents");
        assert_eq!(download_category("backup.tar.gz", "application/gzip"), "Archives");
        assert_eq!(
            download_category("app.apk", "application/vnd.android.package-archive"),
            "Programs"
        );
        assert_eq!(download_category("data.bin", "application/octet-stream"), "Other");
        assert_eq!(download_category("page", "text/html; charset=utf-8"), "Other");
        assert_eq!(download_category("notes", "text/plain"), "Documents");
        assert!(mirrors_are_same_file(100, "\"abc\"", 100, "W/\"abc\""));
        assert!(!mirrors_are_same_file(100, "", 200, ""));
        assert!(!mirrors_are_same_file(100, "\"a\"", 100, "\"b\""));
        assert!(mirrors_are_same_file(-1, "", -1, ""));
    }

    #[test]
    fn resume_validator_accepts_any_order_and_expanded_blocks() {
        let total = MIN_CHUNK_SIZE_BYTES * 16;
        let chunks = compute_chunks(total, true, 4, MIN_CHUNK_SIZE_BYTES);
        assert!(is_valid_resume_chunk_set(&chunks, total));
        // Stored order no longer matters (blocks may be renumbered).
        let mut shuffled = chunks.clone();
        shuffled.reverse();
        assert!(is_valid_resume_chunk_set(&shuffled, total));
        // Expanded work blocks validate and preserve progress bytes.
        let mut progressed = chunks.clone();
        progressed[1].current_byte = progressed[1].start_byte + 1000;
        let before = sum_downloaded_bytes(&progressed);
        let blocks = expand_work_blocks(&progressed, total, 8);
        assert!(blocks.len() > chunks.len());
        assert_eq!(sum_downloaded_bytes(&blocks), before);
        assert!(is_valid_resume_chunk_set(&blocks, total));
    }

    #[test]
    fn resume_validator_rejects_gaps_duplicates_and_overflow() {
        let total = MIN_CHUNK_SIZE_BYTES * 3;
        let chunks = compute_chunks(total, true, 3, MIN_CHUNK_SIZE_BYTES);
        let mut gapped = chunks.clone();
        gapped[1].end_byte -= 1;
        assert!(!is_valid_resume_chunk_set(&gapped, total));
        let mut dup = chunks.clone();
        dup[1].index = dup[0].index;
        assert!(!is_valid_resume_chunk_set(&dup, total));
        let mut over = chunks.clone();
        over[0].current_byte = over[0].end_byte + 2;
        assert!(!is_valid_resume_chunk_set(&over, total));
    }

    #[test]
    fn expand_work_blocks_caps_blocks_and_passes_single_through() {
        let total: i64 = 1 << 40;
        let chunks = compute_chunks(total, true, 32, MIN_CHUNK_SIZE_BYTES);
        let blocks = expand_work_blocks(&chunks, total, 32);
        assert!(blocks.len() <= 4096 + 32);
        assert!(is_valid_resume_chunk_set(&blocks, total));
        let single = vec![DownloadChunk {
            index: 0,
            start_byte: 0,
            end_byte: 99,
            current_byte: 0,
        }];
        assert_eq!(expand_work_blocks(&single, 100, 8), single);
    }
}
