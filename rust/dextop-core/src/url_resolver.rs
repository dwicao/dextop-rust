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
    // ^([a-zA-Z0-9-]+\.)+[a-zA-Z]{2,}(:\d+)?([/?#].*)?$
    let before_path = s.split(['/', '?', '#']).next().unwrap_or(s);
    let hostport = before_path;
    let host = match hostport.rfind(':') {
        Some(c) => {
            let port = &hostport[c + 1..];
            if port.is_empty() || !port.parse::<u16>().is_ok_and(|p| p > 0) {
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
    // ^(localhost|\d{1,3}(\.\d{1,3}){3}|\[[0-9a-fA-F:]+\])(:\d+)?([/?#].*)?$
    let before_path = s.split(['/', '?', '#']).next().unwrap_or(s);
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
                    return true;
                }
                match after.strip_prefix(':') {
                    Some(p) if !p.is_empty() && p.parse::<u16>().is_ok_and(|n| n > 0) => {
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
                if port.is_empty() || !port.parse::<u16>().is_ok_and(|n| n > 0) {
                    return false;
                }
                &hostport[..c]
            }
            None => hostport,
        }
    };
    if host.eq_ignore_ascii_case("localhost") {
        return true;
    }
    let parts: Vec<&str> = host.split('.').collect();
    parts.len() == 4
        && parts.iter().all(|p| {
            !p.is_empty()
                && p.bytes().all(|b| b.is_ascii_digit())
                && (p.len() == 1 || !p.starts_with('0'))
                && p.parse::<u8>().is_ok()
        })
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
    let trimmed = url.trim();
    if trimmed.is_empty() {
        return String::new();
    }
    let after_scheme = match trimmed.find("://") {
        Some(i) => &trimmed[i + 3..],
        None => trimmed,
    };
    let authority = after_scheme
        .split(['/', '?', '#'])
        .next()
        .unwrap_or(after_scheme);
    let host = match authority.rsplit_once('@') {
        Some((_, h)) => h,
        None => authority,
    };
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
    let max_out = max_results.max(1);
    struct Scored<'a> {
        title: &'a str,
        url: &'a str,
        source: &'static str,
        score: i64,
        order: usize,
    }
    let mut candidates: Vec<Scored<'_>> = Vec::new();
    let mut seq = 0usize;

    fn score_candidate<'a>(
        query: &str,
        title: &'a str,
        url: &'a str,
        source: &'static str,
        recency_boost: i64,
        candidates: &mut Vec<Scored<'a>>,
        seq: &mut usize,
    ) {
        let contains_ci = |hay: &str, needle: &str| -> bool {
            if hay.is_ascii() && needle.is_ascii() {
                let hb = hay.as_bytes();
                let nb = needle.as_bytes();
                if nb.is_empty() {
                    return true;
                }
                return hb
                    .windows(nb.len())
                    .any(|w| w.iter().zip(nb).all(|(a, b)| a.to_ascii_lowercase() == *b));
            }
            hay.to_lowercase().contains(needle)
        };
        let starts_ci = |hay: &str, needle: &str| -> bool {
            if hay.is_ascii() && needle.is_ascii() {
                return hay.len() >= needle.len()
                    && hay.as_bytes()[..needle.len()].eq_ignore_ascii_case(needle.as_bytes());
            }
            hay.to_lowercase().starts_with(needle)
        };
        let trimmed_url = url.trim();
        if trimmed_url.is_empty()
            || starts_ci(url, "about:blank")
            || starts_ci(url, "data:")
        {
            return;
        }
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
        } else {
            let host = display_host(Some(url));
            if starts_ci(&host, query) {
                320
            } else if starts_ci(url, query) {
                270
            } else if contains_ci(&host, query) {
                200
            } else if contains_ci(url, query) {
                150
            } else if starts_ci(title, query) {
                130
            } else if contains_ci(title, query) {
                100
            } else {
                return;
            }
        };
        candidates.push(Scored {
            title,
            url,
            source,
            score: base_score + source_boost + recency_boost,
            order: *seq,
        });
        *seq += 1;
    }

    for (idx, b) in bookmarks.iter().enumerate() {
        let boost = (20i64 - idx as i64).max(0);
        score_candidate(&query, &b.title, &b.url, "BOOKMARK", boost, &mut candidates, &mut seq);
    }
    for (idx, h) in history.iter().enumerate() {
        let boost = (30i64 - idx as i64).max(0);
        score_candidate(&query, &h.title, &h.url, "HISTORY", boost, &mut candidates, &mut seq);
    }
    for (idx, (title, url)) in open_tabs.iter().enumerate() {
        let boost = (15i64 - idx as i64).max(0);
        score_candidate(&query, title, url, "OPEN_TAB", boost, &mut candidates, &mut seq);
    }

    candidates.sort_by(|a, b| b.score.cmp(&a.score).then(a.order.cmp(&b.order)));
    let max_out = max_out.clamp(1, 200);
    let mut seen = std::collections::HashSet::with_capacity(max_out);
    let mut out = Vec::with_capacity(max_out);
    for c in candidates {
        let key = c.url.trim().trim_end_matches('/').to_lowercase();
        if seen.insert(key) {
            let display_title = if c.title.trim().is_empty() {
                let h = display_host(Some(c.url));
                if h.is_empty() { c.url.to_string() } else { h }
            } else {
                c.title.to_string()
            };
            out.push(Suggestion {
                title: display_title,
                url: c.url.to_string(),
                source: c.source,
            });
            if out.len() >= max_out {
                break;
            }
        }
    }
    out
}

fn is_tracking_param(key: &str) -> bool {
    let k = key.to_ascii_lowercase();
    if k.starts_with("utm_") || k.starts_with("mc_") || k.starts_with("oly_") {
        return true;
    }
    matches!(
        k.as_str(),
        "fbclid"
            | "gclid"
            | "dclid"
            | "yclid"
            | "gbraid"
            | "wbraid"
            | "igshid"
            | "igsh"
            | "si"
            | "ref_src"
            | "ref_url"
            | "mkt_tok"
            | "vero_id"
            | "hsctatracking"
            | "_hsenc"
            | "_hsmi"
            | "s_kwcid"
            | "msclkid"
            | "twclid"
            | "zanpid"
            | "spm"
            | "rb_clickid"
    )
}

/// Strips well-known marketing/tracking query parameters while preserving
/// functional params, order, and `#fragment`. Returns the original URL
/// unchanged (no extra rewrite) when nothing is stripped.
pub fn strip_tracking_params(raw_url: &str) -> String {
    let trimmed = raw_url.trim();
    let lower = trimmed.to_ascii_lowercase();
    if !(lower.starts_with("http://") || lower.starts_with("https://")) {
        return trimmed.to_string();
    }
    // RFC 3986: strip `#fragment` BEFORE searching for `?`.
    let (before_frag, frag) = match trimmed.find('#') {
        Some(h) => (&trimmed[..h], &trimmed[h..]),
        None => (trimmed, ""),
    };
    let Some(q_pos) = before_frag.find('?') else {
        return trimmed.to_string();
    };
    let base = &before_frag[..q_pos];
    let query = &before_frag[q_pos + 1..];
    if query.is_empty() {
        return trimmed.to_string();
    }
    let mut kept: Vec<&str> = Vec::new();
    let mut removed_any = false;
    for pair in query.split('&') {
        if pair.is_empty() {
            continue;
        }
        let key = pair.split('=').next().unwrap_or(pair).trim_start_matches('?');
        if is_tracking_param(key) {
            removed_any = true;
        } else {
            kept.push(pair);
        }
    }
    if !removed_any {
        return trimmed.to_string();
    }
    if kept.is_empty() {
        format!("{base}{frag}")
    } else {
        format!("{base}?{}{frag}", kept.join("&"))
    }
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

    #[test]
    fn strip_tracking_params_keeps_functional_and_fragment() {
        assert_eq!(
            strip_tracking_params("https://example.com/post?id=7&utm_source=x&fbclid=abc#top"),
            "https://example.com/post?id=7#top"
        );
        assert_eq!(
            strip_tracking_params("https://youtu.be/abc123?si=track123&t=42"),
            "https://youtu.be/abc123?t=42"
        );
        assert_eq!(
            strip_tracking_params("https://example.com/?utm_medium=email"),
            "https://example.com/"
        );
        assert_eq!(
            strip_tracking_params("https://example.com/page?foo=bar"),
            "https://example.com/page?foo=bar"
        );
        // # before ? must NOT mutate fragment
        assert_eq!(
            strip_tracking_params("https://example.com/page#sec?utm_source=x"),
            "https://example.com/page#sec?utm_source=x"
        );
        // Empty trailing ? stays unchanged when nothing is stripped
        assert_eq!(
            strip_tracking_params("https://example.com/page?"),
            "https://example.com/page?"
        );
        // Double leading ??utm_source still stripped
        assert_eq!(
            strip_tracking_params("https://example.com/page??utm_source=ad&id=7"),
            "https://example.com/page?id=7"
        );
        // Non-HTTP schemes untouched
        assert_eq!(
            strip_tracking_params("magnet:?xt=urn:btih:abc&utm_source=x"),
            "magnet:?xt=urn:btih:abc&utm_source=x"
        );
        // display_host strips userinfo@ and #fragment
        assert_eq!(display_host(Some("https://user:pass@www.example.com#frag")), "example.com");
    }

    #[test]
    fn build_suggestions_clamps_huge_max_results() {
        let out = build_address_suggestions("a", &[], &[], &[], usize::MAX);
        assert!(out.is_empty());
    }
}
