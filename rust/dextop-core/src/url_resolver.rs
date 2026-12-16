//! Port of Kotlin `UrlResolver` (BrowserModels.kt): omnibox input handling,
//! new-tab page resolution, display hosts, and ranked address suggestions.

pub const DEFAULT_HOME_URL: &str = "https://duckduckgo.com/";
pub const BLANK_PAGE_URL: &str = "about:blank";
pub const DUCKDUCKGO_TEMPLATE: &str = "https://duckduckgo.com/?q=%s";

/// Java `URLEncoder.encode(s, "UTF-8")`: alphanumerics and `. - * _` pass
/// through, space becomes `+`, everything else is `%XX` of the UTF-8 bytes.
pub fn url_encode_java(s: &str) -> String {
    let mut out = String::with_capacity(s.len());
    for &b in s.as_bytes() {
        match b {
            b'A'..=b'Z' | b'a'..=b'z' | b'0'..=b'9' | b'.' | b'-' | b'*' | b'_' => {
                out.push(b as char)
            }
            b' ' => out.push('+'),
            _ => out.push_str(&format!("%{:02X}", b)),
        }
    }
    out
}

/// Percent-decodes `%XX` sequences (UTF-8). Invalid sequences pass through,
/// mirroring the Kotlin `runCatching { URLDecoder.decode(...) }.getOrDefault`.
pub fn percent_decode(s: &str) -> String {
    let bytes = s.as_bytes();
    let mut out: Vec<u8> = Vec::with_capacity(bytes.len());
    let mut i = 0;
    while i < bytes.len() {
        if bytes[i] == b'%'
            && i + 2 < bytes.len()
            && (bytes[i + 1] as char).is_ascii_hexdigit()
            && (bytes[i + 2] as char).is_ascii_hexdigit()
        {
            let hi = (bytes[i + 1] as char).to_digit(16).unwrap() as u8;
            let lo = (bytes[i + 2] as char).to_digit(16).unwrap() as u8;
            out.push((hi << 4) | lo);
            i += 3;
        } else {
            out.push(bytes[i]);
            i += 1;
        }
    }
    String::from_utf8_lossy(&out).into_owned()
}

/// `URLDecoder.decode` semantics: `+` becomes space, then percent-decoding.
pub fn url_decode_java(s: &str) -> String {
    percent_decode(&s.replace('+', " "))
}

fn has_scheme(s: &str) -> bool {
    // ^[a-zA-Z][a-zA-Z0-9+.-]*://.*
    let Some(idx) = s.find("://") else { return false };
    let scheme = &s[..idx];
    !scheme.is_empty()
        && scheme.chars().next().is_some_and(|c| c.is_ascii_alphabetic())
        && scheme
            .chars()
            .all(|c| c.is_ascii_alphanumeric() || matches!(c, '+' | '-' | '.'))
}

fn is_host_with_tld(s: &str) -> bool {
    // ^([a-zA-Z0-9-]+\.)+[a-zA-Z]{2,}(:\d+)?(/.*)?$
    let before_path = s.split('/').next().unwrap_or(s);
    let hostport = before_path;
    let host = match hostport.rfind(':') {
        Some(c) => {
            let port = &hostport[c + 1..];
            if port.is_empty() || !port.bytes().all(|b| b.is_ascii_digit()) {
                return false;
            }
            &hostport[..c]
        }
        None => hostport,
    };
    let labels: Vec<&str> = host.split('.').collect();
    if labels.len() < 2 {
        return false;
    }
    for label in &labels[..labels.len() - 1] {
        if label.is_empty()
            || !label
                .chars()
                .all(|c| c.is_ascii_alphanumeric() || c == '-')
        {
            return false;
        }
    }
    let tld = labels[labels.len() - 1];
    tld.len() >= 2 && tld.chars().all(|c| c.is_ascii_alphabetic())
}

fn is_localhost_or_ip(s: &str) -> bool {
    // ^(localhost|\d{1,3}(\.\d{1,3}){3}|\[[0-9a-fA-F:]+\])(:\d+)?(/.*)?$
    let before_path = s.split('/').next().unwrap_or(s);
    let hostport = before_path;
    let host = if let Some(stripped) = hostport.strip_prefix('[') {
        match stripped.find(']') {
            Some(close) => {
                let inner = &stripped[..close];
                if inner.is_empty()
                    || !inner
                        .chars()
                        .all(|c| c.is_ascii_hexdigit() || c == ':')
                {
                    return false;
                }
                let after = &stripped[close + 1..];
                if after.is_empty() {
                    // host is the bracketed literal itself
                    let _ = inner;
                    return true;
                }
                match after.strip_prefix(':') {
                    Some(p) if !p.is_empty() && p.bytes().all(|b| b.is_ascii_digit()) => {
                        return true;
                    }
                    _ => return false,
                }
            }
            None => return false,
        }
    } else {
        match hostport.rfind(':') {
            Some(c) => {
                let port = &hostport[c + 1..];
                if port.is_empty() || !port.bytes().all(|b| b.is_ascii_digit()) {
                    return false;
                }
                &hostport[..c]
            }
            None => hostport,
        }
    };
    if host == "localhost" {
        return true;
    }
    let parts: Vec<&str> = host.split('.').collect();
    parts.len() == 4
        && parts
            .iter()
            .all(|p| !p.is_empty() && p.len() <= 3 && p.bytes().all(|b| b.is_ascii_digit()))
}

pub fn is_blank_new_tab_url(raw_url: Option<&str>) -> bool {
    let trimmed = raw_url.map(|s| s.trim()).unwrap_or("");
    trimmed.is_empty()
        || trimmed.eq_ignore_ascii_case(BLANK_PAGE_URL)
        || trimmed
            .to_lowercase()
            .starts_with(&format!("{BLANK_PAGE_URL}#"))
        || trimmed
            .to_lowercase()
            .starts_with(&format!("{BLANK_PAGE_URL}?"))
}

pub fn resolve_input(raw_input: &str, search_template: &str) -> String {
    let trimmed = raw_input.trim();
    if trimmed.is_empty() {
        return DEFAULT_HOME_URL.to_string();
    }
    let lower = trimmed.to_lowercase();
    if lower.starts_with("about:")
        || lower.starts_with("data:")
        || lower.starts_with("file:")
        || lower.starts_with("magnet:")
    {
        return trimmed.to_string();
    }
    if has_scheme(trimmed) {
        return trimmed.to_string();
    }
    if !trimmed.contains(' ')
        && (is_host_with_tld(trimmed) || is_localhost_or_ip(trimmed))
    {
        return if is_localhost_or_ip(trimmed) {
            format!("http://{trimmed}")
        } else {
            format!("https://{trimmed}")
        };
    }
    let encoded = url_encode_java(trimmed);
    search_template.replace("%s", &encoded)
}

pub fn resolve_new_tab_page_url(raw_input: &str) -> String {
    let trimmed = raw_input.trim();
    if trimmed.is_empty() {
        return DEFAULT_HOME_URL.to_string();
    }
    if trimmed.eq_ignore_ascii_case("about:blank") || trimmed.eq_ignore_ascii_case("blank") {
        return BLANK_PAGE_URL.to_string();
    }
    resolve_input(trimmed, DUCKDUCKGO_TEMPLATE)
}

pub fn display_host(url: Option<&str>) -> String {
    let Some(url) = url else { return String::new() };
    if url.trim().is_empty() {
        return String::new();
    }
    let after_scheme = match url.find("://") {
        Some(i) => &url[i + 3..],
        None => url,
    };
    let host = after_scheme
        .split('/')
        .next()
        .unwrap_or(after_scheme)
        .split('?')
        .next()
        .unwrap_or(after_scheme);
    host.strip_prefix("www.").unwrap_or(host).to_string()
}

#[derive(Debug, Clone, PartialEq)]
pub struct SuggestionInput {
    pub title: String,
    pub url: String,
}

#[derive(Debug, Clone, PartialEq)]
pub struct Suggestion {
    pub title: String,
    pub url: String,
    pub source: &'static str, // BOOKMARK | OPEN_TAB | HISTORY
}

pub fn build_address_suggestions(
    raw_query: &str,
    history: &[SuggestionInput],
    bookmarks: &[SuggestionInput],
    open_tabs: &[(String, String)],
    max_results: usize,
) -> Vec<Suggestion> {
    let query = raw_query.trim().to_lowercase();
    struct Scored {
        suggestion: Suggestion,
        score: i64,
        order: usize,
    }
    let mut candidates: Vec<Scored> = Vec::new();
    let mut seq = 0usize;

    let score_candidate = |title: &str,
                               url: &str,
                               source: &'static str,
                               recency_boost: i64,
                               candidates: &mut Vec<Scored>,
                               seq: &mut usize| {
        if url.trim().is_empty()
            || url.to_lowercase().starts_with("about:blank")
            || url.to_lowercase().starts_with("data:")
        {
            return;
        }
        let url_lower = url.to_lowercase();
        let title_lower = title.to_lowercase();
        let host_lower = display_host(Some(url)).to_lowercase();
        let source_boost: i64 = match source {
            "BOOKMARK" => 45,
            "OPEN_TAB" => 30,
            _ => 15,
        };
        let base_score: i64 = if query.is_empty() {
            match source {
                "BOOKMARK" => 120,
                "HISTORY" => 100,
                _ => 80,
            }
        } else if host_lower.starts_with(&query) {
            320
        } else if url_lower.starts_with(&query) {
            270
        } else if host_lower.contains(&query) {
            200
        } else if url_lower.contains(&query) {
            150
        } else if title_lower.starts_with(&query) {
            130
        } else if title_lower.contains(&query) {
            100
        } else {
            return;
        };
        let display_title = if title.trim().is_empty() {
            let h = display_host(Some(url));
            if h.is_empty() {
                url.to_string()
            } else {
                h
            }
        } else {
            title.to_string()
        };
        candidates.push(Scored {
            suggestion: Suggestion {
                title: display_title,
                url: url.to_string(),
                source,
            },
            score: base_score + source_boost + recency_boost,
            order: *seq,
        });
        *seq += 1;
    };

    for (idx, b) in bookmarks.iter().enumerate() {
        let boost = (20i64 - idx as i64).max(0);
        score_candidate(&b.title, &b.url, "BOOKMARK", boost, &mut candidates, &mut seq);
    }
    for (idx, h) in history.iter().enumerate() {
        let boost = (30i64 - idx as i64).max(0);
        score_candidate(&h.title, &h.url, "HISTORY", boost, &mut candidates, &mut seq);
    }
    for (idx, (title, url)) in open_tabs.iter().enumerate() {
        let boost = (15i64 - idx as i64).max(0);
        score_candidate(title, url, "OPEN_TAB", boost, &mut candidates, &mut seq);
    }

    candidates.sort_by(|a, b| b.score.cmp(&a.score).then(a.order.cmp(&b.order)));
    let mut seen = std::collections::HashSet::new();
    let mut out = Vec::new();
    for c in candidates {
        let key = c.suggestion.url.trim().trim_end_matches('/').to_lowercase();
        if seen.insert(key) {
            out.push(c.suggestion);
            if out.len() >= max_results.max(1) {
                break;
            }
        }
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    // Ported from UrlResolverTest.kt
    #[test]
    fn resolve_input_handles_urls_hosts_localhost_and_search() {
        assert_eq!(
            resolve_input("https://mozilla.org/en-US/", "https://duckduckgo.com/?q=%s"),
            "https://mozilla.org/en-US/"
        );
        assert_eq!(
            resolve_input("github.com/dwicao", "https://duckduckgo.com/?q=%s"),
            "https://github.com/dwicao"
        );
        assert_eq!(
            resolve_input("localhost:8080/app", "https://duckduckgo.com/?q=%s"),
            "http://localhost:8080/app"
        );
        assert_eq!(
            resolve_input("samsung dex browser", "https://duckduckgo.com/?q=%s"),
            "https://duckduckgo.com/?q=samsung+dex+browser"
        );
        assert_eq!(
            resolve_input("about:config", "https://www.google.com/search?q=%s"),
            "about:config"
        );
    }

    #[test]
    fn display_host_strips_scheme_and_www() {
        assert_eq!(
            display_host(Some("https://en.wikipedia.org/wiki/Main_Page")),
            "en.wikipedia.org"
        );
        assert_eq!(
            display_host(Some("https://www.youtube.com/watch?v=123")),
            "youtube.com"
        );
    }

    #[test]
    fn resolve_new_tab_handles_blank_presets_and_custom() {
        assert_eq!(resolve_new_tab_page_url("   "), DEFAULT_HOME_URL);
        assert_eq!(resolve_new_tab_page_url("about:blank"), "about:blank");
        assert_eq!(resolve_new_tab_page_url("BLANK"), "about:blank");
        assert_eq!(resolve_new_tab_page_url("google.com"), "https://google.com");
        assert_eq!(
            resolve_new_tab_page_url("https://github.com/dwicao"),
            "https://github.com/dwicao"
        );
    }

    #[test]
    fn is_blank_detects_variants_only() {
        assert!(is_blank_new_tab_url(None));
        assert!(is_blank_new_tab_url(Some("")));
        assert!(is_blank_new_tab_url(Some("   ")));
        assert!(is_blank_new_tab_url(Some("about:blank")));
        assert!(is_blank_new_tab_url(Some("ABOUT:BLANK#section")));
        assert!(is_blank_new_tab_url(Some("about:blank?newtab=1")));
        assert!(!is_blank_new_tab_url(Some("about:config")));
        assert!(!is_blank_new_tab_url(Some("https://duckduckgo.com/")));
    }

    #[test]
    fn suggestions_rank_dedupe_and_sources() {
        let history = vec![
            SuggestionInput { title: "Mozilla Docs".into(), url: "https://developer.mozilla.org/en-US/".into() },
            SuggestionInput { title: "GitHub Dashboard".into(), url: "https://github.com/".into() },
            SuggestionInput { title: "My Blog on GitHub Pages".into(), url: "https://example.github.io/".into() },
        ];
        let bookmarks = vec![
            SuggestionInput { title: "GitHub".into(), url: "https://github.com".into() },
            SuggestionInput { title: "DuckDuckGo".into(), url: "https://duckduckgo.com/".into() },
        ];
        let open_tabs = vec![("YouTube".to_string(), "https://www.youtube.com/".to_string())];

        let git = build_address_suggestions("git", &history, &bookmarks, &open_tabs, 8);
        assert_eq!(git.len(), 2);
        assert_eq!(git[0].url, "https://github.com");
        assert_eq!(git[0].source, "BOOKMARK");
        assert_eq!(git[1].url, "https://example.github.io/");

        let empty = build_address_suggestions("", &history, &bookmarks, &open_tabs, 4);
        assert!(!empty.is_empty() && empty.len() <= 4);
    }
}
