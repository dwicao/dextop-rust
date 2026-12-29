//! Workspace-tool safety/formatting helpers, MCP endpoint URL safety,
//! filter-list repository text helpers, and repository key scoping.
//! Mirrors the pure parts of `LocalWorkspaceTools.kt`,
//! `FilterListRepository.kt`, and `BrowserRepository.kt`.
//! File IO stays in Kotlin.

pub const MAX_WORKSPACE_OUTPUT_CHARS: usize = 12_000;
pub const DEFAULT_READ_LIMIT: i64 = 220;

fn is_ws(c: char) -> bool {
    matches!(c, ' ' | '\t' | '\n' | '\x0B' | '\x0C' | '\r')
}

pub fn cap_output(raw: &str) -> String {
    cap_output_max(raw, MAX_WORKSPACE_OUTPUT_CHARS)
}

pub fn cap_output_max(raw: &str, max: usize) -> String {
    let len = raw.chars().count();
    if len <= max {
        return raw.to_string();
    }
    let head: String = raw.chars().take(max).collect();
    format!("{head}\n…[truncated {} chars]", len - max)
}

pub fn is_binary_bytes(bytes: &[u8]) -> bool {
    bytes.iter().take(512).any(|&b| b == 0)
}

pub fn search_files(root_dir: &str, target_dir: &str, query: &str) -> String {
    use std::io::{BufRead, BufReader, Read};
    use std::path::Path;

    let q_trim = query.trim();
    if q_trim.is_empty() {
        return "Missing required argument: query".to_string();
    }
    let root = Path::new(root_dir);
    let start = Path::new(target_dir);
    if !start.exists() {
        return format!("Path not found: {target_dir}");
    }
    let q_lower = q_trim.to_lowercase();
    let q_bytes = q_lower.as_bytes();
    let q_ascii = q_lower.is_ascii();
    let mut matches: Vec<String> = Vec::new();
    let mut files_scanned: usize = 0;

    fn contains_ci(line: &str, q_lower: &str, q_bytes: &[u8], q_ascii: bool) -> bool {
        if q_ascii {
            let lb = line.as_bytes();
            if lb.len() < q_bytes.len() {
                return false;
            }
            lb.windows(q_bytes.len())
                .any(|w| w.eq_ignore_ascii_case(q_bytes))
        } else {
            line.to_lowercase().contains(q_lower)
        }
    }

    fn scan(
        root: &Path,
        target: &Path,
        q_lower: &str,
        q_bytes: &[u8],
        q_ascii: bool,
        matches: &mut Vec<String>,
        files_scanned: &mut usize,
    ) {
        if matches.len() >= 80 || *files_scanned >= 400 {
            return;
        }
        let meta = match std::fs::metadata(target) {
            Ok(m) => m,
            Err(_) => return,
        };
        if meta.is_dir() {
            let name = target.file_name().and_then(|n| n.to_str()).unwrap_or("");
            if matches!(name, ".git" | "node_modules" | "build" | ".gradle" | ".dart_tool") {
                return;
            }
            if let Ok(entries) = std::fs::read_dir(target) {
                for entry in entries.flatten() {
                    scan(root, &entry.path(), q_lower, q_bytes, q_ascii, matches, files_scanned);
                    if matches.len() >= 80 || *files_scanned >= 400 {
                        return;
                    }
                }
            }
            return;
        }
        if !meta.is_file() || meta.len() > 512_000 {
            return;
        }
        let f = match std::fs::File::open(target) {
            Ok(f) => f,
            Err(_) => return,
        };
        let mut reader = BufReader::with_capacity(32 * 1024, f);
        {
            let Ok(avail) = reader.fill_buf() else {
                return;
            };
            let n = avail.len().min(512);
            if is_binary_bytes(&avail[..n]) {
                return;
            }
        }
        *files_scanned += 1;
        let rel = target
            .strip_prefix(root)
            .ok()
            .and_then(|p| p.to_str())
            .unwrap_or_else(|| target.to_str().unwrap_or(""));
        let mut line = String::with_capacity(256);
        let mut idx = 0usize;
        loop {
            line.clear();
            match std::io::BufRead::read_line(&mut reader, &mut line) {
                Ok(0) | Err(_) => break,
                Ok(_) => {
                    if contains_ci(&line, q_lower, q_bytes, q_ascii) {
                        let trimmed = line.trim();
                        let preview: String = trimmed.chars().take(160).collect();
                        matches.push(format!("{rel}:{}: {preview}", idx + 1));
                        if matches.len() >= 80 {
                            return;
                        }
                    }
                    idx += 1;
                }
            }
        }
    }

    scan(root, start, &q_lower, q_bytes, q_ascii, &mut matches, &mut files_scanned);
    if matches.is_empty() {
        cap_output(&format!("No matches for '{q_trim}' in {files_scanned} files."))
    } else {
        cap_output(&matches.join("\n"))
    }
}

/// Kotlin `String.lines().size` semantics.
pub fn kotlin_line_count(s: &str) -> usize {
    if s.is_empty() {
        return 1;
    }
    let mut count = 0usize;
    let mut chars = s.chars().peekable();
    let mut last_was_terminator = false;
    while let Some(c) = chars.next() {
        last_was_terminator = false;
        if c == '\r' {
            if chars.peek() == Some(&'\n') {
                chars.next();
            }
            count += 1;
            last_was_terminator = true;
        } else if c == '\n' {
            count += 1;
            last_was_terminator = true;
        }
    }
    if last_was_terminator {
        count
    } else {
        count + 1
    }
}

pub fn path_within_root(root_path: &str, target_path: &str) -> bool {
    target_path == root_path
        || target_path
            .strip_prefix(root_path)
            .map(|rest| rest.starts_with('/'))
            .unwrap_or(false)
}

/// Formats a bounded read slice exactly like `LocalWorkspaceTools.readFile`.
/// `explicit_end < 0` means "default window".
pub fn format_read_slice(path: &str, text: &str, start_line: i64, explicit_end: i64) -> String {
    use std::fmt::Write;
    let start = start_line.max(1);
    let total = text.lines().count() as i64;
    if start > total {
        return format!("(file has {total} lines; requested startLine={start})");
    }
    let collect_end = if explicit_end >= 0 {
        start.max(explicit_end)
    } else {
        start + DEFAULT_READ_LIMIT - 1
    };
    let end = if explicit_end >= 0 {
        explicit_end.clamp(start, total.max(start))
    } else {
        total.min(start + DEFAULT_READ_LIMIT - 1)
    };
    let mut out = String::with_capacity(256 + ((end - start + 1).max(0) as usize).min(4096) * 48);
    let _ = writeln!(out, "// {path} (lines {start}-{end} of {total})");
    let skip = (start - 1) as usize;
    let take = (collect_end.min(total) - start + 1).max(0) as usize;
    for (idx, line) in text.lines().skip(skip).take(take).enumerate() {
        let _ = writeln!(out, "{}: {line}", start + idx as i64);
    }
    out
}

fn find_bytes(haystack: &[u8], needle: &[u8], from: usize) -> Option<usize> {
    if needle.is_empty() || haystack.len() < from + needle.len() {
        return None;
    }
    haystack[from..]
        .windows(needle.len())
        .position(|w| w == needle)
        .map(|rel| from + rel)
}

fn skip_ws_bytes(bytes: &[u8], mut i: usize) -> usize {
    while i < bytes.len() {
        let b = bytes[i];
        if b.is_ascii_whitespace() {
            i += 1;
        } else {
            break;
        }
    }
    i
}

fn is_ws_byte(b: u8) -> bool {
    b.is_ascii_whitespace()
}

fn is_word_byte(b: u8) -> bool {
    b.is_ascii_alphanumeric() || b == b'_'
}

fn is_word_char(c: char) -> bool {
    c.is_ascii_alphanumeric() || c == '_'
}

/// Mirrors the DESTRUCTIVE_PATTERNS guard list in LocalWorkspaceTools.
/// Operates directly on UTF-8 bytes (all guarded tokens are ASCII) to avoid
/// `Vec<char>` expansion and O(N²) tail copies on large commands.
pub fn is_destructive_command(cmd: &str) -> bool {
    let bytes = cmd.as_bytes();

    // rm\s+-[^\s]*r[^\s]*\s+/(\s|$)
    let mut from = 0;
    while let Some(at) = find_bytes(bytes, b"rm", from) {
        let mut i = at + 2;
        let ws_start = i;
        i = skip_ws_bytes(bytes, i);
        if i > ws_start && i < bytes.len() && bytes[i] == b'-' {
            let tok_start = i;
            while i < bytes.len() && !is_ws_byte(bytes[i]) {
                i += 1;
            }
            if bytes[tok_start..i].contains(&b'r') {
                let ws2 = i;
                i = skip_ws_bytes(bytes, i);
                if i > ws2
                    && i < bytes.len()
                    && bytes[i] == b'/'
                    && (i + 1 >= bytes.len() || is_ws_byte(bytes[i + 1]))
                {
                    return true;
                }
            }
        }
        from = at + 2;
    }

    if cmd.contains("mkfs.") {
        return true;
    }

    // \bdd\s+if=.*of=/dev/
    let mut from = 0;
    while let Some(at) = find_bytes(bytes, b"dd", from) {
        let i = skip_ws_bytes(bytes, at + 2);
        if i > at + 2 && bytes[i..].starts_with(b"if=") && find_bytes(bytes, b"of=/dev/", i).is_some()
        {
            return true;
        }
        from = at + 2;
    }

    // >:\s*/dev/
    let mut from = 0;
    while let Some(at) = find_bytes(bytes, b">:", from) {
        let i = skip_ws_bytes(bytes, at + 2);
        if bytes[i..].starts_with(b"/dev/") {
            return true;
        }
        from = at + 2;
    }

    // :\(\)\s*\{\s*:\|:\s*&\s*\}\s*;
    let mut from = 0;
    while let Some(at) = find_bytes(bytes, b":()", from) {
        let mut i = skip_ws_bytes(bytes, at + 3);
        if i < bytes.len() && bytes[i] == b'{' {
            i = skip_ws_bytes(bytes, i + 1);
            if bytes[i..].starts_with(b":|:") {
                i = skip_ws_bytes(bytes, i + 3);
                if i < bytes.len() && bytes[i] == b'&' {
                    i = skip_ws_bytes(bytes, i + 1);
                    if i < bytes.len() && bytes[i] == b'}' {
                        i = skip_ws_bytes(bytes, i + 1);
                        if i < bytes.len() && bytes[i] == b';' {
                            return true;
                        }
                    }
                }
            }
        }
        from = at + 3;
    }

    // chmod\s+-R\s+777\s+/(\s|$)
    let mut from = 0;
    while let Some(at) = find_bytes(bytes, b"chmod", from) {
        let mut i = skip_ws_bytes(bytes, at + 5);
        if i > at + 5 && bytes[i..].starts_with(b"-R") {
            i = skip_ws_bytes(bytes, i + 2);
            if bytes[i..].starts_with(b"777") {
                let j = skip_ws_bytes(bytes, i + 3);
                if j > i + 3
                    && j < bytes.len()
                    && bytes[j] == b'/'
                    && (j + 1 >= bytes.len() || is_ws_byte(bytes[j + 1]))
                {
                    return true;
                }
            }
        }
        from = at + 5;
    }

    // \bwipefs\b
    let mut from = 0;
    while let Some(at) = find_bytes(bytes, b"wipefs", from) {
        let before_ok = at == 0 || !is_word_byte(bytes[at - 1]);
        let after = at + 6;
        let after_ok = after >= bytes.len() || !is_word_byte(bytes[after]);
        if before_ok && after_ok {
            return true;
        }
        from = at + 6;
    }

    // /data/(data|user/\d+)/com\.dextop\.browser\b
    if let Some(db) = cmd.find("/data/data/com.dextop.browser") {
        let after = db + "/data/data/com.dextop.browser".len();
        let next = cmd[after..].chars().next();
        if next.map(|c| !is_word_char(c)).unwrap_or(true) {
            return true;
        }
    }
    if let Some(u) = cmd.find("/data/user/") {
        let rest = &cmd[u + "/data/user/".len()..];
        let digits: usize = rest.bytes().take_while(|b| b.is_ascii_digit()).count();
        if digits > 0 && rest[digits..].starts_with("/com.dextop.browser") {
            let after = digits + "/com.dextop.browser".len();
            let next = rest[after..].chars().next();
            if next.map(|c| !is_word_char(c)).unwrap_or(true) {
                return true;
            }
        }
    }

    false
}

/// Mirrors the former Kotlin endpoint-URL safety check (Java URI host
/// semantics: a non-server-based authority yields a null host, rejected).
pub fn is_safe_mcp_endpoint_url(raw_url: &str) -> bool {
    let trimmed = raw_url.trim();
    if trimmed.is_empty() {
        return true;
    }
    if trimmed.chars().any(|c| c <= ' ' || c.is_control()) {
        return false;
    }
    let Some(sep) = trimmed.find("://") else {
        return false;
    };
    let scheme = trimmed[..sep].to_lowercase();
    if scheme.is_empty()
        || !scheme
            .chars()
            .all(|c| c.is_ascii_lowercase() || c.is_ascii_digit() || matches!(c, '+' | '-' | '.'))
        || !scheme.chars().next().map(|c| c.is_ascii_alphabetic()).unwrap_or(false)
    {
        return false;
    }
    let authority = trimmed[sep + 3..]
        .split(['/', '?', '#'])
        .next()
        .unwrap_or("");
    let host_port = authority.rsplit('@').next().unwrap_or("");
    let host: Option<String> = if let Some(rest) = host_port.strip_prefix('[') {
        match rest.find(']') {
            Some(close) => {
                let inner = &rest[..close];
                if !inner.is_empty()
                    && inner
                        .chars()
                        .all(|c| c.is_ascii_hexdigit() || matches!(c, ':' | '.' | '%'))
                {
                    Some(inner.to_lowercase())
                } else {
                    None
                }
            }
            None => None,
        }
    } else {
        let bare = host_port.split(':').next().unwrap_or("");
        if !bare.is_empty()
            && bare
                .chars()
                .all(|c| c.is_ascii_alphanumeric() || matches!(c, '-' | '.'))
        {
            Some(bare.to_lowercase())
        } else {
            None
        }
    };
    let Some(host) = host else {
        return false;
    };
    if scheme == "https" {
        return true;
    }
    if scheme != "http" {
        return false;
    }
    host == "127.0.0.1"
        || host == "localhost"
        || host == "::1"
        || host.starts_with("192.168.")
        || host.starts_with("10.")
}

/// Mirrors `body.replace(BEARER_TOKEN_REGEX, "Bearer ••••")` (case-insensitive).
/// Scans UTF-8 bytes directly (no `Vec<char>` copies) so large logs don't spike 8× RAM.
pub fn redact_bearer_tokens(text: &str) -> String {
    let bytes = text.as_bytes();
    const NEEDLE: &[u8] = b"bearer";
    let mut out = String::new();
    let mut i = 0;
    let mut last = 0;
    while i + NEEDLE.len() <= bytes.len() {
        if bytes[i..i + NEEDLE.len()].eq_ignore_ascii_case(NEEDLE) {
            let mut j = i + NEEDLE.len();
            let ws_start = j;
            while j < bytes.len() && bytes[j].is_ascii_whitespace() {
                j += 1;
            }
            if j > ws_start {
                let tok_start = j;
                while j < bytes.len() && !bytes[j].is_ascii_whitespace() {
                    j += 1;
                }
                if j > tok_start {
                    if last == 0 {
                        out.reserve(bytes.len());
                    }
                    out.push_str(&text[last..i]);
                    out.push_str("Bearer ••••");
                    last = j;
                    i = j;
                    continue;
                }
            }
        }
        i += 1;
    }
    if last == 0 {
        return text.to_string();
    }
    out.push_str(&text[last..]);
    out
}

pub fn looks_like_html_error_page(text: &str) -> bool {
    let trimmed = text.trim_start();
    trimmed
        .get(..14)
        .is_some_and(|p| p.eq_ignore_ascii_case("<!doctype html"))
        || trimmed
            .get(..5)
            .is_some_and(|p| p.eq_ignore_ascii_case("<html"))
}

/// Mirrors `FilterListRepository.deriveCustomLabel` (java.net.URL host/path).
pub fn derive_custom_label(raw_url: &str) -> String {
    match url_host_and_path(raw_url) {
        Some((host, path)) => {
            let file = path.rsplit('/').next().unwrap_or("");
            let file = if file.is_empty() { host.as_str() } else { file };
            format!("{host} / {file}")
        }
        None => raw_url.to_string(),
    }
}

fn url_host_and_path(raw: &str) -> Option<(String, String)> {
    let sep = raw.find("://")?;
    let scheme = &raw[..sep];
    if scheme.is_empty()
        || !scheme
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'+' | b'.' | b'-'))
    {
        return None;
    }
    if raw.chars().any(|c| c <= ' ') {
        return None;
    }
    let rest = &raw[sep + 3..];
    let auth_end = rest.find('/').unwrap_or(rest.len());
    let authority = &rest[..auth_end];
    let path = &rest[auth_end..];
    let host_port = authority.rsplit('@').next().unwrap_or("");
    let host = if let Some(bracket) = host_port.strip_prefix('[') {
        let close = bracket.find(']')?;
        bracket[..close].to_string()
    } else {
        host_port.split(':').next().unwrap_or("").to_string()
    };
    if host.is_empty() {
        return None;
    }
    Some((host, path.to_string()))
}

pub fn scoped_key(profile_id: &str, base_key: &str) -> String {
    if profile_id.trim().is_empty() || profile_id == "default" {
        base_key.to_string()
    } else {
        format!("p_{profile_id}_{base_key}")
    }
}

pub fn sha256_short(input: &str) -> String {
    let digest = crate::sha256::sha256(input.as_bytes());
    digest[..8]
        .iter()
        .map(|b| format!("{b:02x}"))
        .collect::<String>()
}

/// Assembles the compile-cache revision string (see
/// `FilterListRepository.buildMetaRev`); parts are precomputed by the facade
/// which owns the filesystem: (id, enabled, cached (len, mtime) or bundled hint).
pub fn meta_rev(parts: &[(String, bool, Option<(i64, i64)>, i64)], abpindo_enabled: bool) -> String {
    let mut out = String::new();
    let mut any_enabled = false;
    for (id, enabled, cached, hint) in parts {
        if !enabled {
            continue;
        }
        any_enabled = true;
        match cached {
            Some((len, mtime)) if *len > 0 => {
                out.push_str(&format!("{id}:{len}:{mtime};"));
            }
            _ => {
                out.push_str(&format!("{id}:bundled:{hint};"));
            }
        }
    }
    if any_enabled {
        out.push_str("extra_global:v1;");
    }
    if abpindo_enabled {
        out.push_str("extra_abpindo:v1;");
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn destructive_guard() {
        assert!(is_destructive_command("rm -rf /"));
        // Kotlin regex requires '/' followed by whitespace/end, so "/data" alone does not match.
        assert!(!is_destructive_command("rm -rf /data"));
        assert!(!is_destructive_command("rm file.txt"));
        assert!(!is_destructive_command("ls -la /storage"));
        assert!(is_destructive_command("mkfs.ext4 /dev/sda"));
        assert!(is_destructive_command("dd if=/dev/zero of=/dev/sda bs=1M"));
        assert!(is_destructive_command("echo x >: /dev/sda"));
        assert!(is_destructive_command("chmod -R 777 /"));
        assert!(!is_destructive_command("chmod -R 777 /sdcard"));
        assert!(is_destructive_command("wipefs -a /dev/sda"));
        assert!(is_destructive_command("cat /data/data/com.dextop.browser/files/x"));
        assert!(is_destructive_command("cat /data/user/0/com.dextop.browser/x"));
        assert!(!is_destructive_command("cat /data/user/0/com.dextop.browserx/x"));
        assert!(is_destructive_command(":() { :|:& }; :"));
    }

    #[test]
    fn output_and_lines() {
        assert_eq!(cap_output("abc"), "abc");
        let long = "x".repeat(12_005);
        let capped = cap_output(&long);
        assert!(capped.ends_with("…[truncated 5 chars]"));
        assert_eq!(kotlin_line_count(""), 1);
        assert_eq!(kotlin_line_count("a\n"), 1);
        assert_eq!(kotlin_line_count("a\n\n"), 2);
        assert_eq!(kotlin_line_count("a\nb"), 2);
        assert_eq!(kotlin_line_count("a\r\nb\r\n"), 2);
        assert!(is_binary_bytes(&[1, 2, 0]));
        assert!(!is_binary_bytes(&[1, 2, 3]));
    }

    #[test]
    fn read_slice_format() {
        let text = "l1\nl2\nl3\nl4\nl5\n";
        assert_eq!(
            format_read_slice("/x.txt", text, 2, 3),
            "// /x.txt (lines 2-3 of 5)\n2: l2\n3: l3\n"
        );
        assert_eq!(
            format_read_slice("/x.txt", text, 99, -1),
            "(file has 5 lines; requested startLine=99)"
        );
    }

    #[test]
    fn url_safety_and_redaction() {
        assert!(is_safe_mcp_endpoint_url(""));
        assert!(is_safe_mcp_endpoint_url("https://example.com/mcp"));
        assert!(!is_safe_mcp_endpoint_url("http://example.com/mcp"));
        assert!(is_safe_mcp_endpoint_url("http://192.168.1.5:8080/mcp"));
        assert!(is_safe_mcp_endpoint_url("http://localhost:3000"));
        assert!(!is_safe_mcp_endpoint_url("ftp://127.0.0.1"));
        assert_eq!(
            redact_bearer_tokens("Authorization: Bearer abc123 ok"),
            "Authorization: Bearer •••• ok"
        );
        assert!(looks_like_html_error_page("  <!DOCTYPE html><html>"));
        assert!(!looks_like_html_error_page("||ads.example^"));
        assert_eq!(
            derive_custom_label("https://lists.example.com/path/filters.txt"),
            "lists.example.com / filters.txt"
        );
        assert_eq!(scoped_key("abc123", "bookmarks_json"), "p_abc123_bookmarks_json");
        assert_eq!(scoped_key("default", "bookmarks_json"), "bookmarks_json");
    }
}
