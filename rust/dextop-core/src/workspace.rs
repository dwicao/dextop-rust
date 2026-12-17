//! Workspace-tool safety/formatting helpers, MCP endpoint URL safety,
//! filter-list repository text helpers, and repository key scoping.
//! Mirrors the pure parts of `LocalWorkspaceTools.kt`,
//! `GeminiMcpBridge.kt`, `FilterListRepository.kt`, and
//! `BrowserRepository.kt`. File IO stays in Kotlin.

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
    let start = start_line.max(1);
    let lines: Vec<&str> = text.lines().collect();
    let total = lines.len() as i64;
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
    let mut out = format!("// {path} (lines {start}-{end} of {total})\n");
    let mut n = start;
    while n <= collect_end && n <= total {
        out.push_str(&format!("{n}: {}\n", lines[(n - 1) as usize]));
        n += 1;
    }
    out
}

fn find_subslice(haystack: &[char], needle: &str, from: usize) -> Option<usize> {
    let n: Vec<char> = needle.chars().collect();
    if n.is_empty() || haystack.len() < n.len() {
        return None;
    }
    (from..=haystack.len() - n.len()).find(|&i| haystack[i..i + n.len()] == n[..])
}

fn skip_ws(chars: &[char], mut i: usize) -> usize {
    while i < chars.len() && is_ws(chars[i]) {
        i += 1;
    }
    i
}

fn is_word_char(c: char) -> bool {
    c.is_ascii_alphanumeric() || c == '_'
}

/// Mirrors the DESTRUCTIVE_PATTERNS guard list in LocalWorkspaceTools.
pub fn is_destructive_command(cmd: &str) -> bool {
    let chars: Vec<char> = cmd.chars().collect();

    // rm\s+-[^\s]*r[^\s]*\s+/(\s|$)
    let mut from = 0;
    while let Some(at) = find_subslice(&chars, "rm", from) {
        let mut i = at + 2;
        let ws_start = i;
        i = skip_ws(&chars, i);
        if i > ws_start && i < chars.len() && chars[i] == '-' {
            let tok_start = i;
            while i < chars.len() && !is_ws(chars[i]) {
                i += 1;
            }
            let token: String = chars[tok_start..i].iter().collect();
            if token.contains('r') {
                let ws2 = i;
                i = skip_ws(&chars, i);
                if i > ws2
                    && i < chars.len()
                    && chars[i] == '/'
                    && (i + 1 >= chars.len() || is_ws(chars[i + 1]))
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
    while let Some(at) = find_subslice(&chars, "dd", from) {
        let mut i = skip_ws(&chars, at + 2);
        if i > at + 2 && cmd[chars[..i].iter().map(|c| c.len_utf8()).sum::<usize>()..].starts_with("if=") {
            let rest: String = chars[i..].iter().collect();
            if rest.contains("of=/dev/") {
                return true;
            }
        }
        from = at + 2;
    }

    // >:\s*/dev/
    let mut from = 0;
    while let Some(at) = find_subslice(&chars, ">:", from) {
        let i = skip_ws(&chars, at + 2);
        if i + 5 <= chars.len() && chars[i..i + 5] == ['/', 'd', 'e', 'v', '/'] {
            return true;
        }
        from = at + 2;
    }

    // :\(\)\s*\{\s*:\|:\s*&\s*\}\s*;
    let mut from = 0;
    while let Some(at) = find_subslice(&chars, ":()", from) {
        let mut i = skip_ws(&chars, at + 3);
        let ok = i < chars.len() && chars[i] == '{';
        if ok {
            i = skip_ws(&chars, i + 1);
            if chars[i..].iter().collect::<String>().starts_with(":|:") {
                i = skip_ws(&chars, i + 3);
                let ok2 = i < chars.len() && chars[i] == '&';
                if ok2 {
                    i = skip_ws(&chars, i + 1);
                    let ok3 = i < chars.len() && chars[i] == '}';
                    if ok3 {
                        i = skip_ws(&chars, i + 1);
                        if i < chars.len() && chars[i] == ';' {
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
    while let Some(at) = find_subslice(&chars, "chmod", from) {
        let mut i = skip_ws(&chars, at + 5);
        let rest: String = chars[i..].iter().collect();
        if i > at + 5 && rest.starts_with("-R") {
            i = skip_ws(&chars, i + 2);
            let rest2: String = chars[i..].iter().collect();
            if rest2.starts_with("777") {
                let j = skip_ws(&chars, i + 3);
                if j > i + 3 && j < chars.len() && chars[j] == '/' && (j + 1 >= chars.len() || is_ws(chars[j + 1])) {
                    return true;
                }
            }
        }
        from = at + 5;
    }

    // \bwipefs\b
    let mut from = 0;
    while let Some(at) = find_subslice(&chars, "wipefs", from) {
        let before_ok = at == 0 || !is_word_char(chars[at - 1]);
        let after = at + 6;
        let after_ok = after >= chars.len() || !is_word_char(chars[after]);
        if before_ok && after_ok {
            return true;
        }
        from = at + 6;
    }

    // /data/(data|user/\d+)/com\.dextop\.browser\b
    let check_browser = |text: &str| -> bool {
        let suffix = "/com.dextop.browser";
        if let Some(idx) = text.find(suffix) {
            let after = idx + suffix.len();
            let next = text[after..].chars().next();
            return next.map(|c| !is_word_char(c)).unwrap_or(true);
        }
        false
    };
    if cmd.contains("/data/data") && check_browser(cmd) {
        // Ensure the /data/data prefix is the one feeding the browser suffix.
        if let Some(db) = cmd.find("/data/data/com.dextop.browser") {
            let after = db + "/data/data/com.dextop.browser".len();
            let next = cmd[after..].chars().next();
            if next.map(|c| !is_word_char(c)).unwrap_or(true) {
                return true;
            }
        }
    }
    if let Some(u) = cmd.find("/data/user/") {
        let rest = &cmd[u + "/data/user/".len()..];
        let digits: usize = rest.chars().take_while(|c| c.is_ascii_digit()).count();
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

/// Mirrors `GeminiMcpBridge.isSafeMcpEndpointUrl` (Java URI host semantics:
/// a non-server-based authority yields a null host, which is rejected).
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
pub fn redact_bearer_tokens(text: &str) -> String {
    let chars: Vec<char> = text.chars().collect();
    let lower: Vec<char> = chars.iter().map(|c| c.to_ascii_lowercase()).collect();
    let needle: Vec<char> = "bearer".chars().collect();
    let mut out = String::new();
    let mut i = 0;
    let mut last = 0;
    while i + needle.len() <= chars.len() {
        if lower[i..i + needle.len()] == needle[..] {
            let mut j = i + needle.len();
            let ws_start = j;
            while j < chars.len() && is_ws(chars[j]) {
                j += 1;
            }
            if j > ws_start {
                let tok_start = j;
                while j < chars.len() && !is_ws(chars[j]) {
                    j += 1;
                }
                if j > tok_start {
                    out.push_str(&chars[last..i].iter().collect::<String>());
                    out.push_str("Bearer ••••");
                    last = j;
                    i = j;
                    continue;
                }
            }
        }
        i += 1;
    }
    out.push_str(&chars[last..].iter().collect::<String>());
    out
}

pub fn looks_like_html_error_page(text: &str) -> bool {
    let head: String = text
        .trim_start()
        .chars()
        .take(256)
        .collect::<String>()
        .to_lowercase();
    head.starts_with("<!doctype html") || head.starts_with("<html")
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
