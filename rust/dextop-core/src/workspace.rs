//! Workspace-tool safety/formatting helpers, MCP endpoint URL safety,
//! filter-list repository text helpers, and repository key scoping.
//! Mirrors the pure parts of `LocalWorkspaceTools.kt`,
//! `FilterListRepository.kt`, and `BrowserRepository.kt`.
//! File IO stays in Kotlin.

pub const MAX_WORKSPACE_OUTPUT_CHARS: usize = 12_000;
pub const DEFAULT_READ_LIMIT: i64 = 220;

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
    use std::io::{BufRead, BufReader};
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
        let meta = match std::fs::symlink_metadata(target) {
            Ok(m) => m,
            Err(_) => return,
        };
        if meta.file_type().is_symlink() {
            return;
        }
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
    if root_path == "/" {
        return target_path.starts_with('/');
    }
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
        start.saturating_add(DEFAULT_READ_LIMIT - 1)
    };
    let end = if explicit_end >= 0 {
        explicit_end.clamp(start, total.max(start))
    } else {
        total.min(start.saturating_add(DEFAULT_READ_LIMIT - 1))
    };
    let cap_lines = (end.saturating_sub(start).saturating_add(1)).max(0).min(4096) as usize;
    let mut out = String::with_capacity(256 + cap_lines * 48);
    let _ = writeln!(out, "// {path} (lines {start}-{end} of {total})");
    let skip = start.saturating_sub(1) as usize;
    let take = (collect_end.min(total).saturating_sub(start).saturating_add(1)).max(0) as usize;
    for (idx, line) in text.lines().skip(skip).take(take).enumerate() {
        let _ = writeln!(out, "{}: {line}", start.saturating_add(idx as i64));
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

    // rm\s+-[^\s]*[rR][^\s]* ... /(\*|/\s|$)
    let mut from = 0;
    while let Some(at) = find_bytes(bytes, b"rm", from) {
        let before_ok = at == 0 || !is_word_byte(bytes[at - 1]);
        let mut i = at + 2;
        if before_ok && i < bytes.len() && is_ws_byte(bytes[i]) {
            let mut saw_recursive = false;
            loop {
                let ws_start = i;
                i = skip_ws_bytes(bytes, i);
                if i == ws_start || i >= bytes.len() {
                    break;
                }
                if bytes[i] == b'-' {
                    let tok_start = i;
                    while i < bytes.len() && !is_ws_byte(bytes[i]) {
                        i += 1;
                    }
                    let tok = &bytes[tok_start..i];
                    if tok == b"--" {
                        i = skip_ws_bytes(bytes, i);
                        break;
                    }
                    if tok.contains(&b'r') || tok.contains(&b'R') {
                        saw_recursive = true;
                    }
                    continue;
                }
                break;
            }
            if saw_recursive && i < bytes.len() {
                let mut target_slice = &bytes[i..];
                if target_slice.starts_with(b"\"") || target_slice.starts_with(b"'") {
                    target_slice = &target_slice[1..];
                }
                if target_slice.starts_with(b"/") {
                    // Collapse repeated slashes and treat `/`, `/*`, `/.` as root wipes.
                    let mut j = 0;
                    while j < target_slice.len() && target_slice[j] == b'/' {
                        j += 1;
                    }
                    let rest = &target_slice[j..];
                    let end_tok = |b: u8| {
                        is_ws_byte(b) || matches!(b, b'"' | b'\'' | b';' | b'&' | b'|' | b')')
                    };
                    let is_root = rest.is_empty()
                        || end_tok(rest[0])
                        || (rest[0] == b'*' && (rest.len() == 1 || end_tok(rest[1])))
                        || (rest[0] == b'.' && (rest.len() == 1 || end_tok(rest[1])));
                    if is_root {
                        return true;
                    }
                }
            }
        }
        from = at + 2;
    }

    if cmd.contains("mkfs.") {
        return true;
    }

    // \bdd\s+.*(if=.*of=/dev/|of=/dev/.*if=)
    let mut from = 0;
    while let Some(at) = find_bytes(bytes, b"dd", from) {
        let before_ok = at == 0 || !is_word_byte(bytes[at - 1]);
        let i = skip_ws_bytes(bytes, at + 2);
        if before_ok && i > at + 2 {
            let line_end = bytes[i..].iter().position(|&b| matches!(b, b';' | b'\n' | b'|')).map(|o| i + o).unwrap_or(bytes.len());
            let seg = &bytes[i..line_end];
            if find_bytes(seg, b"if=", 0).is_some() && find_bytes(seg, b"of=/dev/", 0).is_some() {
                return true;
            }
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

    // chmod (-R|-Rf|--recursive) (777|0777) /(|*|.)
    let mut from = 0;
    while let Some(at) = find_bytes(bytes, b"chmod", from) {
        let before_ok = at == 0 || !is_word_byte(bytes[at - 1]);
        let mut i = skip_ws_bytes(bytes, at + 5);
        if before_ok && i > at + 5 {
            let mut saw_rec = false;
            while i < bytes.len() && bytes[i] == b'-' {
                let start = i;
                while i < bytes.len() && !is_ws_byte(bytes[i]) {
                    i += 1;
                }
                let flag = &bytes[start..i];
                if flag == b"--recursive" || (flag.starts_with(b"-") && !flag.starts_with(b"--") && (flag.contains(&b'R') || flag.contains(&b'r'))) {
                    saw_rec = true;
                }
                i = skip_ws_bytes(bytes, i);
            }
            if saw_rec && (bytes[i..].starts_with(b"777") || bytes[i..].starts_with(b"0777")) {
                let adv = if bytes[i..].starts_with(b"0777") { 4 } else { 3 };
                let j = skip_ws_bytes(bytes, i + adv);
                if j > i + adv && j < bytes.len() {
                    let mut target_slice = &bytes[j..];
                    if target_slice.starts_with(b"\"") || target_slice.starts_with(b"'") {
                        target_slice = &target_slice[1..];
                    }
                    if target_slice.starts_with(b"/") {
                        let mut k = 0;
                        while k < target_slice.len() && target_slice[k] == b'/' {
                            k += 1;
                        }
                        let rest = &target_slice[k..];
                        let end_tok = |b: u8| {
                            is_ws_byte(b) || matches!(b, b'"' | b'\'' | b';' | b'&' | b'|' | b')')
                        };
                        let is_root = rest.is_empty()
                            || end_tok(rest[0])
                            || (rest[0] == b'*' && (rest.len() == 1 || end_tok(rest[1])))
                            || (rest[0] == b'.' && (rest.len() == 1 || end_tok(rest[1])));
                        if is_root {
                            return true;
                        }
                    }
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

    // /data/(data|user/\d+)/(com\.dextop\.rust|com\.dextop\.browser)\b (scan ALL occurrences)
    for pkg in ["com.dextop.rust", "com.dextop.browser"] {
        let needle = format!("/data/data/{pkg}");
        let mut from = 0;
        while let Some(rel) = cmd[from..].find(&needle) {
            let after = from + rel + needle.len();
            let next = cmd[after..].chars().next();
            if next.map(|c| !is_word_char(c)).unwrap_or(true) {
                return true;
            }
            from = after;
        }
        let user_pkg = format!("/{pkg}");
        let mut from = 0;
        while let Some(rel) = cmd[from..].find("/data/user/") {
            let base = from + rel + "/data/user/".len();
            let rest = &cmd[base..];
            let digits: usize = rest.bytes().take_while(|b| b.is_ascii_digit()).count();
            if digits > 0 && rest[digits..].starts_with(&user_pkg) {
                let after = digits + user_pkg.len();
                let next = rest[after..].chars().next();
                if next.map(|c| !is_word_char(c)).unwrap_or(true) {
                    return true;
                }
            }
            from = base;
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
    if authority.contains('@') {
        return false;
    }
    let host_port = authority;
    let host: Option<String> = if let Some(rest) = host_port.strip_prefix('[') {
        match rest.find(']') {
            Some(close) => {
                let inner = &rest[..close];
                let after = &rest[close + 1..];
                let port_ok = after.is_empty()
                    || after
                        .strip_prefix(':')
                        .is_some_and(|p| p.parse::<u16>().is_ok_and(|n| n > 0));
                if port_ok
                    && !inner.is_empty()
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
        let (bare, port_ok) = match host_port.split_once(':') {
            Some((h, p)) => (h, p.parse::<u16>().is_ok_and(|n| n > 0)),
            None => (host_port, true),
        };
        if port_ok
            && !bare.is_empty()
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
    if host == "127.0.0.1" || host == "localhost" || host == "::1" {
        return true;
    }
    if let Ok(ip) = host.parse::<std::net::Ipv4Addr>() {
        let oct = ip.octets();
        return oct[0] == 10 || (oct[0] == 192 && oct[1] == 168);
    }
    false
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
        let before_ok = i == 0 || !is_word_byte(bytes[i - 1]);
        if before_ok && bytes[i..i + NEEDLE.len()].eq_ignore_ascii_case(NEEDLE) {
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

fn canonicalize_best_effort(path: &std::path::Path) -> Result<std::path::PathBuf, String> {
    if let Ok(c) = std::fs::canonicalize(path) {
        return Ok(c);
    }
    if std::fs::symlink_metadata(path).is_ok_and(|m| m.file_type().is_symlink()) {
        return Err(format!(
            "Symlink escapes or cannot be resolved inside workspace root: {}",
            path.display()
        ));
    }
    let mut cur = path;
    let mut tail: Vec<std::ffi::OsString> = Vec::new();
    let base = loop {
        if let Ok(c) = std::fs::canonicalize(cur) {
            break c;
        }
        if std::fs::symlink_metadata(cur).is_ok_and(|m| m.file_type().is_symlink()) {
            return Err(format!(
                "Symlink escapes or cannot be resolved inside workspace root: {}",
                path.display()
            ));
        }
        match cur.file_name() {
            Some(n) => {
                tail.push(n.to_os_string());
                match cur.parent() {
                    Some(p) if !p.as_os_str().is_empty() => cur = p,
                    _ => break std::path::PathBuf::from("/"),
                }
            }
            None => break std::path::PathBuf::from("/"),
        }
    };
    let mut out = base;
    for seg in tail.into_iter().rev() {
        if seg == "." {
            continue;
        } else if seg == ".." {
            out.pop();
        } else {
            out.push(seg);
        }
    }
    Ok(out)
}

pub fn execute_tool(root_raw: &str, tool_name: &str, args: &serde_json::Value) -> (bool, String) {
    let root_in = if root_raw.trim().is_empty() {
        "/sdcard/Projects"
    } else {
        root_raw.trim()
    };
    let root_dir = match canonicalize_best_effort(std::path::Path::new(root_in)) {
        Ok(p) => p,
        Err(_) => std::path::PathBuf::from(root_in),
    };
    match tool_name {
        "workspace_list_dir" => ws_list_dir(&root_dir, args),
        "workspace_read_file" => ws_read_file(&root_dir, args),
        "workspace_edit_file" => ws_edit_file(&root_dir, args),
        "workspace_write_file" => ws_write_file(&root_dir, args),
        "workspace_search_files" => ws_search_files(&root_dir, args),
        "workspace_run_command" => ws_run_command(&root_dir, args),
        _ => (false, format!("Unknown built-in tool: {tool_name}")),
    }
}

pub(crate) fn ws_resolve_safe_path(root_dir: &std::path::Path, raw_path: &str) -> Result<std::path::PathBuf, String> {
    let cleaned = raw_path.trim();
    if cleaned.is_empty() || cleaned == "." {
        return Ok(root_dir.to_path_buf());
    }
    let joined = if cleaned.starts_with('/') {
        std::path::PathBuf::from(cleaned)
    } else {
        root_dir.join(cleaned)
    };
    let target = canonicalize_best_effort(&joined)?;
    let root_raw = root_dir.to_string_lossy();
    let trimmed = root_raw.trim_end_matches('/');
    let root_s = if trimmed.is_empty() { "/" } else { trimmed };
    let target_s = target.to_string_lossy();
    if !path_within_root(root_s, &target_s) {
        return Err(format!("Path escapes workspace root ({root_s}): {cleaned}"));
    }
    Ok(target)
}

fn ws_list_dir(root_dir: &std::path::Path, args: &serde_json::Value) -> (bool, String) {
    let raw = args.get("path").and_then(|v| v.as_str()).unwrap_or("");
    let dir = match ws_resolve_safe_path(root_dir, raw) {
        Ok(d) => d,
        Err(e) => return (false, e),
    };
    if !dir.exists() {
        return (false, format!("Directory does not exist: {}", dir.display()));
    }
    if !dir.is_dir() {
        return (false, format!("Not a directory: {}", dir.display()));
    }
    let max_depth = args.get("maxDepth").and_then(|v| v.as_i64()).unwrap_or(2).clamp(1, 5) as usize;
    let mut entries = Vec::new();
    fn walk(root: &std::path::Path, current: &std::path::Path, depth: usize, max_depth: usize, entries: &mut Vec<String>) {
        if entries.len() >= 250 {
            return;
        }
        let Ok(rd) = std::fs::read_dir(current) else {
            return;
        };
        let mut children: Vec<(bool, String, std::path::PathBuf, u64)> = rd
            .flatten()
            .filter_map(|e| {
                let p = e.path();
                let name = p.file_name()?.to_str()?.to_string();
                if matches!(name.as_str(), ".git" | "node_modules" | "build" | ".gradle") {
                    return None;
                }
                let meta = std::fs::symlink_metadata(&p).ok()?;
                if meta.file_type().is_symlink() {
                    return None;
                }
                Some((meta.is_dir(), name, p, meta.len()))
            })
            .collect();
        children.sort_by(|a, b| (!a.0).cmp(&(!b.0)).then_with(|| a.1.to_lowercase().cmp(&b.1.to_lowercase())));
        for (is_dir, name, p, len) in children {
            let rel = p
                .strip_prefix(root)
                .ok()
                .and_then(|r| r.to_str())
                .filter(|s| !s.is_empty())
                .unwrap_or(&name);
            if is_dir {
                entries.push(format!("{rel}/"));
            } else {
                entries.push(format!("{rel} ({len} B)"));
            }
            if entries.len() >= 250 {
                return;
            }
            if is_dir && depth < max_depth {
                walk(root, &p, depth + 1, max_depth, entries);
            }
        }
    }
    walk(root_dir, &dir, 1, max_depth, &mut entries);
    let text = if entries.is_empty() {
        "(empty directory)".to_string()
    } else {
        entries.join("\n")
    };
    (true, cap_output(&text))
}

fn ws_read_file(root_dir: &std::path::Path, args: &serde_json::Value) -> (bool, String) {
    let raw_path = args.get("path").and_then(|v| v.as_str()).unwrap_or("").trim();
    if raw_path.is_empty() {
        return (false, "Missing required argument: path".to_string());
    }
    let file = match ws_resolve_safe_path(root_dir, raw_path) {
        Ok(f) => f,
        Err(e) => return (false, e),
    };
    let Ok(meta) = std::fs::metadata(&file) else {
        return (false, format!("File not found: {}", file.display()));
    };
    if !meta.is_file() {
        return (false, format!("File not found: {}", file.display()));
    }
    if meta.len() > 2 * 1024 * 1024 {
        return (false, format!("File too large ({} bytes); inspect specific range or command.", meta.len()));
    }
    let bytes = match std::fs::read(&file) {
        Ok(b) => b,
        Err(e) => return (false, format!("Read failed: {e}")),
    };
    if is_binary_bytes(&bytes) {
        return (false, format!("Binary file skipped: {} ({} bytes)", file.display(), bytes.len()));
    }
    let text = String::from_utf8_lossy(&bytes);
    let start_line = args.get("startLine").and_then(|v| v.as_i64()).unwrap_or(1).max(1);
    let explicit_end = args.get("endLine").and_then(|v| v.as_i64()).unwrap_or(-1);
    let path_s = file.to_string_lossy();
    (true, cap_output(&format_read_slice(&path_s, &text, start_line, explicit_end)))
}

fn ws_edit_file(root_dir: &std::path::Path, args: &serde_json::Value) -> (bool, String) {
    let raw_path = args.get("path").and_then(|v| v.as_str()).unwrap_or("").trim();
    let old_text = args.get("old_text").and_then(|v| v.as_str()).unwrap_or("");
    let new_text = args.get("new_text").and_then(|v| v.as_str()).unwrap_or("");
    if raw_path.is_empty() || old_text.is_empty() {
        return (false, "Missing required arguments: path and old_text".to_string());
    }
    let file = match ws_resolve_safe_path(root_dir, raw_path) {
        Ok(f) => f,
        Err(e) => return (false, e),
    };
    let Ok(meta) = std::fs::metadata(&file) else {
        return (false, format!("File not found: {}", file.display()));
    };
    if !meta.is_file() {
        return (false, format!("File not found: {}", file.display()));
    }
    if meta.len() > 2 * 1024 * 1024 {
        return (false, format!("File too large ({} bytes); edit aborted.", meta.len()));
    }
    let original = match std::fs::read_to_string(&file) {
        Ok(s) => s,
        Err(e) => return (false, format!("Read failed: {e}")),
    };
    let Some(first) = original.find(old_text) else {
        return (false, format!("old_text not found in {}. Re-read target lines.", file.display()));
    };
    if original[first + old_text.len()..].contains(old_text) {
        return (false, format!("old_text matched multiple locations in {}; include more context.", file.display()));
    }
    let mut updated = String::with_capacity(original.len() - old_text.len() + new_text.len());
    updated.push_str(&original[..first]);
    updated.push_str(new_text);
    updated.push_str(&original[first + old_text.len()..]);
    if let Err(e) = std::fs::write(&file, updated.as_bytes()) {
        return (false, format!("Write failed: {e}"));
    }
    (true, format!("Updated {} (-{} / +{} lines)", file.display(), kotlin_line_count(old_text), kotlin_line_count(new_text)))
}

fn ws_write_file(root_dir: &std::path::Path, args: &serde_json::Value) -> (bool, String) {
    let raw_path = args.get("path").and_then(|v| v.as_str()).unwrap_or("").trim();
    if raw_path.is_empty() || args.get("content").is_none() {
        return (false, "Missing required arguments: path and content".to_string());
    }
    let content = args.get("content").and_then(|v| v.as_str()).unwrap_or("");
    let file = match ws_resolve_safe_path(root_dir, raw_path) {
        Ok(f) => f,
        Err(e) => return (false, e),
    };
    if let Some(parent) = file.parent() {
        if let Err(e) = std::fs::create_dir_all(parent) {
            return (false, format!("mkdir failed: {e}"));
        }
    }
    if let Err(e) = std::fs::write(&file, content.as_bytes()) {
        return (false, format!("Write failed: {e}"));
    }
    (true, format!("Wrote {} chars to {}", content.chars().count(), file.display()))
}

fn ws_search_files(root_dir: &std::path::Path, args: &serde_json::Value) -> (bool, String) {
    let query = args.get("query").and_then(|v| v.as_str()).unwrap_or("").trim();
    if query.is_empty() {
        return (false, "Missing required argument: query".to_string());
    }
    let raw = args.get("path").and_then(|v| v.as_str()).unwrap_or("");
    let dir = match ws_resolve_safe_path(root_dir, raw) {
        Ok(d) => d,
        Err(e) => return (false, e),
    };
    if !dir.exists() {
        return (false, format!("Path not found: {}", dir.display()));
    }
    (true, search_files(&root_dir.to_string_lossy(), &dir.to_string_lossy(), query))
}

fn spawn_pipe_reader<R: std::io::Read + Send + 'static>(
    pipe: Option<R>,
    max_bytes: usize,
) -> std::sync::mpsc::Receiver<Vec<u8>> {
    let (tx, rx) = std::sync::mpsc::channel();
    let _ = std::thread::Builder::new()
        .name("dextop-ws-pipe".to_string())
        .spawn(move || {
            let mut out = Vec::new();
            if let Some(mut r) = pipe {
                let mut buf = [0u8; 2048];
                while let Ok(n) = r.read(&mut buf) {
                    if n == 0 {
                        break;
                    }
                    if out.len() < max_bytes {
                        let keep = n.min(max_bytes - out.len());
                        out.extend_from_slice(&buf[..keep]);
                    }
                }
            }
            let _ = tx.send(out);
        });
    rx
}

#[cfg(unix)]
extern "C" {
    fn kill(pid: i32, sig: i32) -> i32;
}

fn kill_process_group(child: &mut std::process::Child) {
    #[cfg(unix)]
    {
        const SIGTERM: i32 = 15;
        const SIGKILL: i32 = 9;
        let pid = child.id();
        if pid > 0 && pid <= i32::MAX as u32 {
            let pgid = -(pid as i32);
            unsafe {
                kill(pgid, SIGTERM);
            }
            let grace = std::time::Instant::now() + std::time::Duration::from_millis(200);
            while std::time::Instant::now() < grace {
                if matches!(child.try_wait(), Ok(Some(_))) {
                    // Still signal group with SIGKILL in case a grandchild outlived the leader.
                    unsafe {
                        kill(pgid, SIGKILL);
                    }
                    return;
                }
                std::thread::sleep(std::time::Duration::from_millis(20));
            }
            unsafe {
                kill(pgid, SIGKILL);
            }
        }
    }
    let _ = child.kill();
    let _ = child.wait();
}

fn ws_run_command(root_dir: &std::path::Path, args: &serde_json::Value) -> (bool, String) {
    ws_run_command_with_timeout(root_dir, args, std::time::Duration::from_secs(25))
}

fn ws_run_command_with_timeout(
    root_dir: &std::path::Path,
    args: &serde_json::Value,
    timeout: std::time::Duration,
) -> (bool, String) {
    use std::process::{Command, Stdio};
    use std::time::{Duration, Instant};

    let cmd = args.get("command").and_then(|v| v.as_str()).unwrap_or("").trim();
    if cmd.is_empty() {
        return (false, "Missing required argument: command".to_string());
    }
    if is_destructive_command(cmd) {
        return (false, "Blocked destructive command by Dextop safety guard.".to_string());
    }
    let raw_cwd = args.get("cwd").and_then(|v| v.as_str()).unwrap_or("");
    let cwd = match ws_resolve_safe_path(root_dir, raw_cwd) {
        Ok(d) => d,
        Err(e) => return (false, e),
    };
    if !cwd.exists() {
        return (false, format!("Working directory not found: {}", cwd.display()));
    }
    let shell = if std::path::Path::new("/system/bin/sh").exists() {
        "/system/bin/sh"
    } else {
        "/bin/sh"
    };
    let mut command = Command::new(shell);
    command
        .arg("-c")
        .arg(cmd)
        .current_dir(&cwd)
        .env_remove("LD_PRELOAD")
        .env_remove("LD_LIBRARY_PATH")
        .stdin(Stdio::null())
        .stdout(Stdio::piped())
        .stderr(Stdio::piped());
    #[cfg(unix)]
    {
        use std::os::unix::process::CommandExt;
        command.process_group(0);
    }
    let mut child = match command.spawn() {
        Ok(c) => c,
        Err(e) => return (false, format!("Failed to spawn shell: {e}")),
    };
    let max_bytes = MAX_WORKSPACE_OUTPUT_CHARS * 4;
    let stdout_rx = spawn_pipe_reader(child.stdout.take(), max_bytes);
    let stderr_rx = spawn_pipe_reader(child.stderr.take(), max_bytes);
    let deadline = Instant::now() + timeout;
    let mut timed_out = false;
    let exit_code = loop {
        match child.try_wait() {
            Ok(Some(status)) => break status.code().unwrap_or(-1),
            Ok(None) => {
                if Instant::now() >= deadline {
                    timed_out = true;
                    kill_process_group(&mut child);
                    break -1;
                }
                std::thread::sleep(Duration::from_millis(25));
            }
            Err(_) => break -1,
        }
    };
    let drain_wait = if timed_out {
        Duration::from_millis(500)
    } else {
        Duration::from_secs(2)
    };
    let mut merged = stdout_rx.recv_timeout(drain_wait).unwrap_or_default();
    let err_b = stderr_rx.recv_timeout(Duration::from_millis(250)).unwrap_or_default();
    if !err_b.is_empty() && merged.len() < max_bytes {
        let keep = err_b.len().min(max_bytes - merged.len());
        merged.extend_from_slice(&err_b[..keep]);
    }
    let output = String::from_utf8_lossy(&merged);
    if timed_out {
        let secs = timeout.as_secs();
        return (false, cap_output(&format!("Timed out after {secs}s\n{output}")));
    }
    let body = if output.trim().is_empty() {
        "(no output)"
    } else {
        output.as_ref()
    };
    (exit_code == 0, cap_output(&format!("[exit={exit_code}]\n{body}")))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn destructive_guard() {
        assert!(is_destructive_command("rm -rf /"));
        assert!(is_destructive_command("rm -rf /; echo hi"));
        assert!(is_destructive_command("rm -rf /&"));
        assert!(is_destructive_command("rm -rf /| cat"));
        assert!(is_destructive_command("(rm -rf /)"));
        assert!(!is_destructive_command("rm -rf /data"));
        assert!(!is_destructive_command("rm file.txt"));
        assert!(!is_destructive_command("ls -la /storage"));
        assert!(is_destructive_command("mkfs.ext4 /dev/sda"));
        assert!(is_destructive_command("dd if=/dev/zero of=/dev/sda bs=1M"));
        assert!(is_destructive_command("echo x >: /dev/sda"));
        assert!(is_destructive_command("chmod -R 777 /"));
        assert!(is_destructive_command("chmod -R 777 ///"));
        assert!(is_destructive_command("chmod -R 777 /."));
        assert!(is_destructive_command("chmod -R 777 /;"));
        assert!(!is_destructive_command("chmod -R 777 /sdcard"));
        assert!(is_destructive_command("wipefs -a /dev/sda"));
        assert!(is_destructive_command("cat /data/data/com.dextop.browser/files/x"));
        assert!(is_destructive_command("cat /data/user/0/com.dextop.browser/x"));
        assert!(!is_destructive_command("cat /data/user/0/com.dextop.browserx/x"));
        assert!(is_destructive_command(":() { :|:& }; :"));
        assert!(is_destructive_command("rm -R /"));
        assert!(is_destructive_command("rm -rf -- /"));
        assert!(is_destructive_command("rm -r -f /"));
        assert!(is_destructive_command("rm -rf /*"));
        assert!(is_destructive_command("echo /data/data/com.dextop.browserx && rm -rf /data/data/com.dextop.browser"));
        assert!(!is_destructive_command("form -r /"));
        assert!(!is_destructive_command("add if=x of=/dev/null"));
        assert!(!is_safe_mcp_endpoint_url("http://192.168.evil.com/mcp"));
        assert!(is_safe_mcp_endpoint_url("http://192.168.1.10:8080/mcp"));
        assert_eq!(redact_bearer_tokens("unbearerable token"), "unbearerable token");
        assert_eq!(redact_bearer_tokens("Authorization: Bearer secret123"), "Authorization: Bearer ••••");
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
    fn read_slice_format_and_i64_max() {
        let text = "l1\nl2\nl3\nl4\nl5\n";
        assert_eq!(
            format_read_slice("/x.txt", text, 2, 3),
            "// /x.txt (lines 2-3 of 5)\n2: l2\n3: l3\n"
        );
        assert_eq!(
            format_read_slice("/x.txt", text, 99, -1),
            "(file has 5 lines; requested startLine=99)"
        );
        assert!(format_read_slice("/x.txt", text, i64::MAX, -1).contains("requested startLine="));
        assert!(format_read_slice("/x.txt", text, 1, i64::MAX).contains("5: l5"));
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

    #[test]
    fn root_dir_triple_slash_stays_root() {
        let p = ws_resolve_safe_path(std::path::Path::new("///"), "/tmp").unwrap();
        assert!(p.starts_with("/"));
    }

    #[test]
    fn execute_tool_round_trip_and_traversal_block() {
        let root = std::env::temp_dir().join(format!("dextop-ws-test-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&root);
        std::fs::create_dir_all(&root).unwrap();
        let root_s = root.to_str().unwrap();

        let (ok, _) = execute_tool(
            root_s,
            "workspace_write_file",
            &serde_json::json!({"path": "hello.txt", "content": "line1\nline2\nline3\n"}),
        );
        assert!(ok);

        let (ok, list) = execute_tool(root_s, "workspace_list_dir", &serde_json::json!({}));
        assert!(ok && list.contains("hello.txt"));

        let (ok, read) = execute_tool(
            root_s,
            "workspace_read_file",
            &serde_json::json!({"path": "hello.txt", "startLine": 2, "endLine": 2}),
        );
        assert!(ok && read.contains("2: line2"));

        let (ok, edit) = execute_tool(
            root_s,
            "workspace_edit_file",
            &serde_json::json!({"path": "hello.txt", "old_text": "line2", "new_text": "LINE_TWO"}),
        );
        assert!(ok && edit.contains("Updated"));

        let (ok, search) = execute_tool(
            root_s,
            "workspace_search_files",
            &serde_json::json!({"query": "line_two"}),
        );
        assert!(ok && search.contains("hello.txt:2:"));

        let (ok, err) = execute_tool(
            root_s,
            "workspace_read_file",
            &serde_json::json!({"path": "../etc/passwd"}),
        );
        assert!(!ok && err.contains("escapes workspace root"));

        let (ok, blocked) = execute_tool(
            root_s,
            "workspace_run_command",
            &serde_json::json!({"command": "rm -rf /"}),
        );
        assert!(!ok && blocked.contains("destructive"));

        let _ = std::fs::remove_dir_all(&root);
    }

    #[test]
    fn run_command_timeout_kills_grandchild_without_hanging() {
        let root = std::env::temp_dir().join(format!("dextop-ws-cmd-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&root);
        std::fs::create_dir_all(&root).unwrap();
        let t0 = std::time::Instant::now();
        let (ok, out) = ws_run_command_with_timeout(
            &root,
            &serde_json::json!({"command": "sh -c 'echo started; sleep 30' & wait"}),
            std::time::Duration::from_millis(300),
        );
        assert!(!ok);
        assert!(out.contains("Timed out"));
        assert!(t0.elapsed() < std::time::Duration::from_secs(5));
        let _ = std::fs::remove_dir_all(&root);
    }
}
