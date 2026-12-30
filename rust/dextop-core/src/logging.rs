//! Crash/debug log formatting: sensitive-token redaction, timestamp
//! formatting (epoch + timezone offset supplied by the Kotlin facade, which
//! owns `TimeZone`), report assembly, report version extraction, and the
//! non-fatal dedupe decision. Mirrors `WebDebugLogger.kt` / `CrashLogger.kt`.

pub const NON_FATAL_DEDUPE_WINDOW_MS: i64 = 60_000;
pub const MAX_LOG_MESSAGE_CHARS: usize = 1200;
pub const MAX_WEB_DEBUG_ENTRIES: usize = 500;

static WEB_DEBUG_BUF: std::sync::Mutex<std::collections::VecDeque<LogEntry>> =
    std::sync::Mutex::new(std::collections::VecDeque::new());

pub fn buf_push(timestamp_ms: i64, offset_ms: i64, category: &str, raw_message: &str, sanitize: bool) {
    let message = if sanitize {
        clean_message(raw_message, MAX_LOG_MESSAGE_CHARS)
    } else {
        truncate_chars(raw_message, MAX_LOG_MESSAGE_CHARS)
    };
    let entry = LogEntry {
        timestamp_ms,
        offset_ms,
        category: category.to_ascii_uppercase(),
        message,
    };
    if let Ok(mut buf) = WEB_DEBUG_BUF.lock() {
        while buf.len() >= MAX_WEB_DEBUG_ENTRIES {
            buf.pop_front();
        }
        buf.push_back(entry);
    }
}

pub fn buf_clear() {
    if let Ok(mut buf) = WEB_DEBUG_BUF.lock() {
        buf.clear();
    }
}

pub fn buf_trim(target: usize) {
    if let Ok(mut buf) = WEB_DEBUG_BUF.lock() {
        while buf.len() > target {
            buf.pop_front();
        }
    }
}

pub fn buf_len() -> usize {
    WEB_DEBUG_BUF.lock().map(|b| b.len()).unwrap_or(0)
}

pub fn buf_snapshot_json() -> serde_json::Value {
    let items: Vec<serde_json::Value> = match WEB_DEBUG_BUF.lock() {
        Ok(buf) => buf
            .iter()
            .map(|e| {
                serde_json::json!({
                    "ts": e.timestamp_ms,
                    "offset": e.offset_ms,
                    "category": e.category,
                    "message": e.message,
                })
            })
            .collect(),
        Err(_) => Vec::new(),
    };
    serde_json::Value::Array(items)
}

pub fn buf_format() -> String {
    let snapshot: Vec<LogEntry> = match WEB_DEBUG_BUF.lock() {
        Ok(buf) => buf.iter().cloned().collect(),
        Err(_) => return "(log buffer unavailable)".to_string(),
    };
    format_entries(&snapshot)
}

#[allow(clippy::too_many_arguments)]
pub fn buf_build_report(
    now_ms: i64,
    now_offset_ms: i64,
    application_id: &str,
    version_name: &str,
    version_code: i64,
    geckview_version: &str,
    capture_enabled: bool,
    active_url: Option<&str>,
    is_desktop_mode: bool,
    env_summary: &str,
) -> String {
    let snapshot: Vec<LogEntry> = match WEB_DEBUG_BUF.lock() {
        Ok(buf) => buf.iter().cloned().collect(),
        Err(_) => Vec::new(),
    };
    build_webdebug_report(
        now_ms,
        now_offset_ms,
        application_id,
        version_name,
        version_code,
        geckview_version,
        capture_enabled,
        active_url,
        is_desktop_mode,
        env_summary,
        &snapshot,
    )
}

// --- sensitive query-token redaction -----------------------------------------
// ([?&](?:access_token|id_token|refresh_token|token|auth|sap?isid|code)=)[^&\s]+

const SENSITIVE_NAMES: [&str; 8] = [
    "access_token",
    "id_token",
    "refresh_token",
    "token",
    "auth",
    "sapisid",
    "saisid",
    "code",
];

fn is_regex_space(b: u8) -> bool {
    matches!(b, b' ' | b'\t' | b'\n' | 0x0B | 0x0C | b'\r')
}

pub fn sanitize_message(raw: &str) -> String {
    sanitize_message_bounded(raw, usize::MAX)
}

fn sanitize_message_bounded(raw: &str, max_chars: usize) -> String {
    let bytes = raw.as_bytes();
    let lower = |b: u8| b.to_ascii_lowercase();
    let mut out = String::new();
    let mut i = 0usize;
    let mut last = 0usize;
    let mut out_chars = 0usize;
    while i < bytes.len() {
        if bytes[i] == b'?' || bytes[i] == b'&' {
            let matched_name_len = SENSITIVE_NAMES
                .iter()
                .find(|name| {
                    let n = name.len();
                    i + 1 + n < bytes.len()
                        && bytes[i + 1 + n] == b'='
                        && name
                            .bytes()
                            .enumerate()
                            .all(|(k, c)| lower(bytes[i + 1 + k]) == c)
                })
                .map(|name| name.len());
            if let Some(nl) = matched_name_len {
                let value_start = i + 1 + nl + 1;
                let mut value_end = value_start;
                while value_end < bytes.len()
                    && bytes[value_end] != b'&'
                    && !is_regex_space(bytes[value_end])
                {
                    value_end += 1;
                }
                if value_end > value_start {
                    let prefix = &raw[last..value_start];
                    if max_chars != usize::MAX {
                        for ch in prefix.chars() {
                            if out_chars >= max_chars {
                                return out;
                            }
                            out.push(ch);
                            out_chars += 1;
                        }
                        for ch in "[REDACTED]".chars() {
                            if out_chars >= max_chars {
                                return out;
                            }
                            out.push(ch);
                            out_chars += 1;
                        }
                    } else {
                        if out.is_empty() {
                            out.reserve(raw.len());
                        }
                        out.push_str(prefix);
                        out.push_str("[REDACTED]");
                    }
                    last = value_end;
                    i = value_end;
                    continue;
                }
            }
        }
        i += 1;
    }
    if max_chars != usize::MAX {
        for ch in raw[last..].chars() {
            if out_chars >= max_chars {
                break;
            }
            out.push(ch);
            out_chars += 1;
        }
        return out;
    }
    if last == 0 {
        return raw.to_string();
    }
    out.push_str(&raw[last..]);
    out
}

pub fn truncate_chars(s: &str, max: usize) -> String {
    match s.char_indices().nth(max) {
        Some((idx, _)) => s[..idx].to_string(),
        None => s.to_string(),
    }
}

/// Sanitize + truncate in one pass for the hot `WebDebugLogger.log` path
/// without allocating a sanitized copy of huge inputs past `max`.
pub fn clean_message(raw: &str, max: usize) -> String {
    sanitize_message_bounded(raw, max)
}

// --- civil date conversion (Howard Hinnant's algorithms) ----------------------

fn civil_from_days(z: i64) -> (i64, u32, u32) {
    let z = z + 719_468;
    let era = if z >= 0 { z } else { z - 146_096 } / 146_097;
    let doe = (z - era * 146_097) as u64; // [0, 146096]
    let yoe = (doe - doe / 1460 + doe / 36524 - doe / 146_096) / 365; // [0, 399]
    let y = yoe as i64 + era * 400;
    let doy = doe - (365 * yoe + yoe / 4 - yoe / 100); // [0, 365]
    let mp = (5 * doy + 2) / 153; // [0, 11]
    let d = (doy - (153 * mp + 2) / 5 + 1) as u32; // [1, 31]
    let m = if mp < 10 { mp + 3 } else { mp - 9 } as u32; // [1, 12]
    (if m <= 2 { y + 1 } else { y }, m, d)
}

struct DateTimeParts {
    year: i64,
    month: u32,
    day: u32,
    hour: i64,
    minute: i64,
    second: i64,
    millis: i64,
}

fn parts(epoch_ms: i64, offset_ms: i64) -> DateTimeParts {
    let local = epoch_ms.saturating_add(offset_ms);
    let days = local.div_euclid(86_400_000);
    let ms_of_day = local.rem_euclid(86_400_000);
    let (year, month, day) = civil_from_days(days);
    DateTimeParts {
        year,
        month,
        day,
        hour: ms_of_day / 3_600_000,
        minute: (ms_of_day / 60_000) % 60,
        second: (ms_of_day / 1_000) % 60,
        millis: ms_of_day % 1_000,
    }
}

/// `HH:mm:ss.SSS` in the supplied zone offset.
pub fn format_hms(epoch_ms: i64, offset_ms: i64) -> String {
    let p = parts(epoch_ms, offset_ms);
    format!(
        "{:02}:{:02}:{:02}.{:03}",
        p.hour, p.minute, p.second, p.millis
    )
}

/// `yyyy-MM-dd HH:mm:ss.SSS Z` (Z = ±HHMM) in the supplied zone offset.
pub fn format_datetime_z(epoch_ms: i64, offset_ms: i64) -> String {
    let p = parts(epoch_ms, offset_ms);
    let sign = if offset_ms < 0 { '-' } else { '+' };
    let abs_min = offset_ms.unsigned_abs() / 60_000;
    format!(
        "{:04}-{:02}-{:02} {:02}:{:02}:{:02}.{:03} {}{:02}{:02}",
        p.year,
        p.month,
        p.day,
        p.hour,
        p.minute,
        p.second,
        p.millis,
        sign,
        abs_min / 60,
        abs_min % 60
    )
}

/// `yyyyMMdd-HHmmss` in the supplied zone offset.
pub fn format_filename_ts(epoch_ms: i64, offset_ms: i64) -> String {
    let p = parts(epoch_ms, offset_ms);
    format!(
        "{:04}{:02}{:02}-{:02}{:02}{:02}",
        p.year, p.month, p.day, p.hour, p.minute, p.second
    )
}

// --- web debug entries ---------------------------------------------------------

#[derive(Debug, Clone)]
pub struct LogEntry {
    pub timestamp_ms: i64,
    pub offset_ms: i64,
    pub category: String,
    pub message: String,
}

pub fn format_entries(entries: &[LogEntry]) -> String {
    if entries.is_empty() {
        return "(no web debug events captured yet)".to_string();
    }
    let mut out = String::new();
    for e in entries {
        out.push('[');
        out.push_str(&format_hms(e.timestamp_ms, e.offset_ms));
        out.push_str("] [");
        out.push_str(&e.category);
        out.push_str("] ");
        out.push_str(&e.message);
        out.push('\n');
    }
    out
}

pub fn build_webdebug_report(
    now_ms: i64,
    now_offset_ms: i64,
    application_id: &str,
    version_name: &str,
    version_code: i64,
    geckview_version: &str,
    capture_enabled: bool,
    active_url: Option<&str>,
    is_desktop_mode: bool,
    env_summary: &str,
    entries: &[LogEntry],
) -> String {
    let now = format_datetime_z(now_ms, now_offset_ms);
    let active = match active_url {
        Some(u) if !u.trim().is_empty() => sanitize_message(u),
        _ => "(none)".to_string(),
    };
    let mut out = String::new();
    out.push_str("=== DEXTOP WEB DEBUG LOG ===\n");
    out.push_str(&format!("Time: {now}\n"));
    out.push_str(&format!(
        "App: {application_id} v{version_name} ({version_code}) / GeckoView {geckview_version}\n"
    ));
    out.push_str(&format!("Capture Enabled: {capture_enabled}\n"));
    out.push_str(&format!("Active URL: {active}\n"));
    out.push_str(&format!("Active Tab Desktop Mode: {is_desktop_mode}\n"));
    out.push_str(env_summary);
    out.push('\n');
    out.push_str(&format!("Events ({}):\n", entries.len()));
    out.push('\n');
    out.push_str(&format_entries(entries));
    out
}

// --- crash reports -------------------------------------------------------------

/// Regex equivalent: `^App:\s+.*\((\d+)\)\s*$` (multiline), first match wins.
pub fn extract_report_version_code(report: Option<&str>) -> Option<i64> {
    let report = report?;
    if report.trim().is_empty() {
        return None;
    }
    for line in report.split('\n') {
        let Some(rest) = line.strip_prefix("App:") else {
            continue;
        };
        let mut chars = rest.chars();
        match chars.next() {
            Some(c) if c.is_whitespace() => {}
            _ => continue,
        }
        // Greedy `.*` before the final `(digits)` group.
        let trimmed_end = rest.trim_end();
        if !trimmed_end.ends_with(')') {
            continue;
        }
        let inner = &trimmed_end[..trimmed_end.len() - 1];
        let Some(open) = inner.rfind('(') else {
            continue;
        };
        let digits = &inner[open + 1..];
        if !digits.is_empty() && digits.bytes().all(|b| b.is_ascii_digit()) {
            if let Ok(code) = digits.parse::<i64>() {
                return Some(code);
            }
        }
    }
    None
}

pub fn is_report_for_version(report: Option<&str>, version_code: i64) -> bool {
    extract_report_version_code(report).map(|c| c == version_code).unwrap_or(false)
}

pub fn build_crash_report(
    kind: &str,
    now_ms: i64,
    now_offset_ms: i64,
    application_id: &str,
    version_name: &str,
    version_code: i64,
    manufacturer: &str,
    model: &str,
    android_release: &str,
    sdk_int: i64,
    process_name: &str,
    thread_name: &str,
    dex_info: &str,
    extra_message: Option<&str>,
    exception_class: Option<&str>,
    exception_message: Option<&str>,
    stack_trace: &str,
) -> String {
    let now = format_datetime_z(now_ms, now_offset_ms);
    let mut out = String::new();
    out.push_str("=== DEXTOP BROWSER REPORT ===\n");
    out.push_str(&format!("Type: {kind}\n"));
    out.push_str(&format!("Time: {now}\n"));
    out.push_str(&format!(
        "App: {application_id} v{version_name} ({version_code})\n"
    ));
    out.push_str(&format!(
        "Device: {manufacturer} {model} (Android {android_release}, API {sdk_int})\n"
    ));
    out.push_str(&format!("Process: {process_name}\n"));
    out.push_str(&format!("Thread: {thread_name}\n"));
    out.push_str(&format!("DeX: {dex_info}\n"));
    if let Some(msg) = extra_message {
        if !msg.trim().is_empty() {
            out.push_str(&format!("Details: {msg}\n"));
        }
    }
    if let Some(class) = exception_class {
        let message = exception_message.unwrap_or("null");
        out.push_str(&format!("Exception: {class}: {message}\n"));
    }
    out.push('\n');
    out.push_str("--- STACKTRACE ---\n");
    out.push_str(stack_trace);
    out.push('\n');
    out
}

pub fn build_dedupe_key(tag: &str, throwable_class: Option<&str>, message: &str) -> String {
    format!(
        "{}|{}|{}",
        tag,
        throwable_class.unwrap_or(""),
        truncate_chars(message, 120)
    )
}

pub fn should_suppress_non_fatal(
    last_key: &str,
    last_at_ms: i64,
    now_ms: i64,
    key: &str,
) -> bool {
    key == last_key && now_ms.saturating_sub(last_at_ms) < NON_FATAL_DEDUPE_WINDOW_MS
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn clean_message_sanitizes_and_truncates() {
        let out = clean_message("GET /x?token=secret&ok=1 trailing", 12);
        assert!(!out.contains("secret"));
        assert_eq!(out.chars().count(), 12);
        assert_eq!(clean_message("short", 1200), "short");
    }

    #[test]
    fn sanitize_redacts_sensitive_only() {
        let raw = "POST https://x/v1?access_token=secret123&k=publicKey&auth=abc999";
        let out = sanitize_message(raw);
        assert!(!out.contains("secret123"));
        assert!(!out.contains("abc999"));
        assert!(out.contains("k=publicKey"));
        assert!(out.contains("[REDACTED]"));
        assert_eq!(
            sanitize_message("a?SAPISID=xyz&b=1"),
            "a?SAPISID=[REDACTED]&b=1"
        );
        assert_eq!(sanitize_message("no tokens"), "no tokens");
    }

    #[test]
    fn civil_conversions() {
        // 2026-11-28 22:26:53.623 at +07:00 == 2026-11-28T15:26:53.623Z
        // epoch ms for 2026-11-28T15:26:53.623Z:
        let epoch = 1_795_879_613_623i64;
        assert_eq!(format_hms(epoch, 7 * 3_600_000), "22:26:53.623");
        let dtz = format_datetime_z(epoch, 7 * 3_600_000);
        assert_eq!(dtz, "2026-11-28 22:26:53.623 +0700");
        assert_eq!(format_filename_ts(epoch, 7 * 3_600_000), "20261128-222653");
        // Epoch sanity
        assert_eq!(format_hms(0, 0), "00:00:00.000");
        assert_eq!(format_datetime_z(0, 0), "1970-01-01 00:00:00.000 +0000");
    }

    #[test]
    fn report_version_extraction() {
        let report = "=== DEXTOP BROWSER REPORT ===\nType: NON_FATAL (X)\nTime: 2026-11-28 22:26:53.623 +0700\nApp: com.dextop.rust v1.0.20 (21)\nDevice: samsung SM-F946B\n";
        assert_eq!(extract_report_version_code(Some(report)), Some(21));
        assert!(is_report_for_version(Some(report), 21));
        assert!(!is_report_for_version(Some(report), 24));
        assert_eq!(extract_report_version_code(Some("Malformed report")), None);
        assert_eq!(extract_report_version_code(None), None);
        assert_eq!(extract_report_version_code(Some("  ")), None);
    }

    #[test]
    fn crash_report_shape() {
        let out = build_crash_report(
            "FATAL_CRASH",
            0,
            0,
            "com.dextop.rust",
            "1.1.0",
            3,
            "samsung",
            "SM-F946B",
            "16",
            36,
            "com.dextop.rust",
            "main",
            "unavailable",
            Some("details here"),
            Some("java.lang.Exception"),
            None,
            "java.lang.Exception\n\tat X.y(X.kt:1)\n",
        );
        assert!(out.contains("App: com.dextop.rust v1.1.0 (3)\n"));
        assert!(out.contains("Exception: java.lang.Exception: null\n"));
        assert!(out.ends_with("at X.y(X.kt:1)\n\n"));
        assert_eq!(extract_report_version_code(Some(&out)), Some(3));
    }

    #[test]
    fn dedupe_logic() {
        assert!(should_suppress_non_fatal("k", 1_000, 5_000, "k"));
        assert!(!should_suppress_non_fatal("k", 1_000, 61_001, "k"));
        assert!(!should_suppress_non_fatal("k", 1_000, 5_000, "other"));
        assert_eq!(build_dedupe_key("T", None, "m"), "T||m");
    }

    #[test]
    fn ring_buffer_push_trim_and_format() {
        buf_clear();
        for i in 0..505 {
            buf_push(1_000 + i, 0, "net", &format!("GET /x?token=s{i}"), true);
        }
        assert_eq!(buf_len(), MAX_WEB_DEBUG_ENTRIES);
        let fmt = buf_format();
        assert!(!fmt.contains("s504"));
        assert!(fmt.contains("[REDACTED]"));
        assert!(fmt.contains("[NET]"));
        buf_trim(100);
        assert_eq!(buf_len(), 100);
        buf_clear();
        assert_eq!(buf_len(), 0);
    }
}
