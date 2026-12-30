//! Port of Kotlin `AdblockRuleMatcher`: host normalization, domain-set
//! matching, YouTube/Google-sign-in host classification, privacy-stat
//! estimates, and Accept-Language fingerprint reduction.
//!
//! The Kotlin original used an `LruCache` in front of `normalizeHost`;
//! the Rust port relies on the callers' own caching (the matcher is pure
//! and cheap) — behavior is identical, minus the cache.

use std::collections::HashSet;
use std::sync::{OnceLock, RwLock};

use crate::url_rewriter::parse_url;

static CACHED_ALLOWLIST: OnceLock<RwLock<HashSet<String>>> = OnceLock::new();

fn allowlist_lock() -> &'static RwLock<HashSet<String>> {
    CACHED_ALLOWLIST.get_or_init(|| RwLock::new(HashSet::new()))
}

pub fn set_allowlisted_hosts(hosts: Vec<String>) {
    let mut set = HashSet::with_capacity(hosts.len());
    for h in hosts {
        let lower = h.trim().trim_end_matches('.').to_lowercase();
        if !lower.is_empty() {
            set.insert(lower);
        }
    }
    let mut g = allowlist_lock().write().unwrap_or_else(|e| e.into_inner());
    *g = set;
}

pub fn is_site_protected_cached(url: Option<&str>, global_enabled: bool) -> bool {
    if !global_enabled {
        return false;
    }
    let Some(host) = normalize_host(url) else {
        return true;
    };
    let g = allowlist_lock().read().unwrap_or_else(|e| e.into_inner());
    !matches_domain_set(Some(&host), &g)
}

pub fn normalize_host(raw_input: Option<&str>) -> Option<String> {
    let raw_input = raw_input?;
    let trimmed_raw = raw_input.trim();
    if trimmed_raw.is_empty() {
        return None;
    }
    let trimmed = trimmed_raw.to_lowercase();
    let candidate = if trimmed.contains("://") {
        match parse_url(&trimmed) {
            Some(p) if !p.host.is_empty() => p.host,
            _ => extract_host_fallback(&trimmed),
        }
    } else {
        // Kotlin substringAfter('@') keeps everything after the FIRST '@'.
        let after_at = match trimmed.find('@') {
            Some(idx) => &trimmed[idx + 1..],
            None => trimmed.as_str(),
        };
        let host = after_at
            .split(['/', ':', '?'])
            .next()
            .unwrap_or(after_at);
        let clean = host.trim_matches('.');
        if clean.is_empty() || clean.contains(' ') || !clean.contains('.') {
            return None;
        }
        return Some(clean.to_string());
    };
    let clean = candidate.trim_matches('.');
    if clean.is_empty() || clean.contains(' ') || !clean.contains('.') {
        return None;
    }
    Some(clean.to_string())
}

fn extract_host_fallback(url: &str) -> String {
    let after_scheme = match url.find("://") {
        Some(i) => &url[i + 3..],
        None => url,
    };
    let authority = after_scheme
        .split('/')
        .next()
        .unwrap_or(after_scheme)
        .split('?')
        .next()
        .unwrap_or(after_scheme)
        .split('#')
        .next()
        .unwrap_or(after_scheme);
    match authority.rfind('@') {
        Some(at) => authority[at + 1..].split(':').next().unwrap_or("").to_string(),
        None => authority.split(':').next().unwrap_or("").to_string(),
    }
}

pub fn matches_domain_set(host: Option<&str>, domain_set: &HashSet<String>) -> bool {
    let Some(host) = host else { return false };
    let trimmed = host.trim();
    if trimmed.is_empty() || domain_set.is_empty() {
        return false;
    }
    let lowered: std::borrow::Cow<'_, str> = if trimmed.bytes().any(|b| b.is_ascii_uppercase()) {
        std::borrow::Cow::Owned(trimmed.to_ascii_lowercase())
    } else {
        std::borrow::Cow::Borrowed(trimmed)
    };
    let mut candidate: &str = lowered.trim_end_matches('.');
    loop {
        if candidate.is_empty() {
            return false;
        }
        if domain_set.contains(candidate) {
            return true;
        }
        match candidate.find('.') {
            Some(idx) => candidate = &candidate[idx + 1..],
            None => return false,
        }
    }
}

pub fn is_site_protected(
    url: Option<&str>,
    global_enabled: bool,
    allowlisted_hosts: &HashSet<String>,
) -> bool {
    if !global_enabled {
        return false;
    }
    let Some(host) = normalize_host(url) else {
        return true;
    };
    !matches_domain_set(Some(&host), allowlisted_hosts)
}

const YOUTUBE_HOSTS: &[&str] = &["youtube.com", "youtube-nocookie.com"];

pub fn is_youtube_host(host: Option<&str>) -> bool {
    let Some(clean) = normalize_host(host) else {
        return false;
    };
    // Direct slice check against the static host list — no HashSet
    // construction (and its per-host String allocations) per call.
    YOUTUBE_HOSTS.iter().any(|domain| {
        clean == *domain
            || (clean.len() > domain.len()
                && clean.ends_with(domain)
                && clean.as_bytes()[clean.len() - domain.len() - 1] == b'.')
    })
}

pub fn is_google_sign_in_host(host: Option<&str>) -> bool {
    let Some(clean) = normalize_host(host) else {
        return false;
    };
    if clean == "apis.google.com" {
        return true;
    }
    let mut it = clean.split('.');
    let Some(p0) = it.next() else { return false };
    let Some(p1) = it.next() else { return false };
    let Some(p2) = it.next() else { return false };
    if p0 != "accounts" || p1 != "google" {
        return false;
    }
    match it.next() {
        None => p2 == "com" || p2 == "de" || p2 == "fr" || p2 == "it" || p2 == "es" || p2 == "nl" || p2 == "pl" || p2 == "ca" || p2 == "ru" || p2 == "be" || p2 == "ch" || p2 == "at" || p2 == "se" || p2 == "no" || p2 == "dk" || p2 == "fi" || p2 == "pt" || p2 == "ie" || p2 == "cz" || p2 == "hu" || p2 == "ro" || p2 == "gr" || p2 == "cl",
        Some(p3) => {
            it.next().is_none()
                && matches!(p2, "co" | "com")
                && matches!(
                    p3,
                    "uk" | "jp" | "id" | "in" | "kr" | "th" | "nz" | "za" | "il"
                        | "br" | "au" | "mx" | "ar" | "tr" | "sg" | "my" | "ph" | "vn"
                        | "hk" | "tw" | "eg" | "pk" | "ng" | "ke" | "co" | "pe" | "ua"
                )
        }
    }
}

fn url_path(raw_url: &str) -> Option<String> {
    // Kotlin: runCatching { URI(rawUrl).path } — for relative/host inputs
    // URI path may be empty; absolute URLs give the decoded path. We only
    // need the raw path for /shorts/ matching.
    if raw_url.contains("://") {
        parse_url(raw_url).map(|p| p.raw_path)
    } else {
        // e.g. "www.youtube.com/shorts/..." (no scheme): Java URI treats the
        // whole string as path. Mirror that.
        Some(
            raw_url
                .split('?')
                .next()
                .unwrap_or(raw_url)
                .split('#')
                .next()
                .unwrap_or(raw_url)
                .to_string(),
        )
    }
}

pub fn extract_youtube_shorts_video_id(raw_url: Option<&str>) -> Option<String> {
    let raw_url = raw_url?;
    if raw_url.trim().is_empty() {
        return None;
    }
    let host = normalize_host(Some(raw_url))?;
    if !is_youtube_host(Some(&host)) {
        return None;
    }
    let path = url_path(raw_url)?;
    // ^/shorts/([a-zA-Z0-9_-]{11})(?:[/?#]|$)
    let rest = path.strip_prefix("/shorts/")?;
    let rb = rest.as_bytes();
    if rb.len() < 11 {
        return None;
    }
    let id_bytes = &rb[..11];
    if !id_bytes
        .iter()
        .all(|&b| b.is_ascii_alphanumeric() || b == b'_' || b == b'-')
    {
        return None;
    }
    let after_ok = matches!(rb.get(11), None | Some(b'/') | Some(b'?') | Some(b'#'));
    if after_ok {
        Some(String::from_utf8(id_bytes.to_vec()).unwrap_or_default())
    } else {
        None
    }
}

pub fn is_youtube_shorts_feed_url(raw_url: Option<&str>) -> bool {
    let Some(raw_url) = raw_url else { return false };
    if raw_url.trim().is_empty() {
        return false;
    }
    let Some(host) = normalize_host(Some(raw_url)) else {
        return false;
    };
    if !is_youtube_host(Some(&host)) {
        return false;
    }
    let path = url_path(raw_url).unwrap_or_default();
    path == "/shorts" || path.starts_with("/shorts/")
}

pub fn estimate_bytes_saved(resource_type: Option<&str>) -> i64 {
    let Some(rt) = resource_type else { return 20_000 };
    if rt.eq_ignore_ascii_case("script") {
        45_000
    } else if rt.eq_ignore_ascii_case("sub_frame")
        || rt.eq_ignore_ascii_case("media")
        || rt.eq_ignore_ascii_case("youtube-ad-payload")
    {
        96_000
    } else if rt.eq_ignore_ascii_case("image") {
        32_000
    } else if rt.eq_ignore_ascii_case("stylesheet") || rt.eq_ignore_ascii_case("font") {
        24_000
    } else if rt.eq_ignore_ascii_case("xmlhttprequest")
        || rt.eq_ignore_ascii_case("fetch")
        || rt.eq_ignore_ascii_case("youtube-ad-scriptlet")
        || rt.eq_ignore_ascii_case("json-prune")
        || rt.eq_ignore_ascii_case("youtube-shorts")
    {
        28_000
    } else if rt.eq_ignore_ascii_case("native-tracker") {
        25_000
    } else {
        20_000
    }
}

/// One-shot resolution of a blocked-resource event: page host, blocked
/// host, and saved-resource estimates. Previously this cost up to four JNI
/// round-trips per blocked resource (2× normalizeHost + 2× estimate).
pub struct BlockedEvent {
    pub page_host: Option<String>,
    pub blocked_host: String,
    pub delta_bytes: i64,
    pub delta_time_ms: i64,
}

pub fn blocked_event(
    page_url: Option<&str>,
    page_host_raw: Option<&str>,
    blocked_host_raw: &str,
    normalize_blocked: bool,
    resource_type: Option<&str>,
) -> BlockedEvent {
    let page_host = match page_host_raw {
        Some(h) => normalize_host(Some(h)),
        None => normalize_host(page_url),
    };
    let blocked_host = if normalize_blocked {
        normalize_host(Some(blocked_host_raw))
            .unwrap_or_else(|| blocked_host_raw.to_string())
    } else {
        blocked_host_raw.to_string()
    };
    BlockedEvent {
        page_host,
        blocked_host,
        delta_bytes: estimate_bytes_saved(resource_type),
        delta_time_ms: estimate_time_saved_ms(resource_type),
    }
}

pub fn estimate_time_saved_ms(resource_type: Option<&str>) -> i64 {
    let Some(rt) = resource_type else { return 45 };
    if rt.eq_ignore_ascii_case("script")
        || rt.eq_ignore_ascii_case("sub_frame")
        || rt.eq_ignore_ascii_case("media")
        || rt.eq_ignore_ascii_case("youtube-ad-payload")
    {
        75
    } else if rt.eq_ignore_ascii_case("xmlhttprequest")
        || rt.eq_ignore_ascii_case("fetch")
        || rt.eq_ignore_ascii_case("json-prune")
        || rt.eq_ignore_ascii_case("youtube-ad-scriptlet")
    {
        60
    } else if rt.eq_ignore_ascii_case("fingerprinting") {
        25
    } else {
        45
    }
}

pub fn format_data_saved(bytes: i64) -> String {
    let safe = bytes.max(0);
    if safe < 1024 {
        format!("{safe} B")
    } else if safe < 1024 * 1024 {
        format!("{:.1} KB", safe as f64 / 1024.0)
    } else if safe < 1024 * 1024 * 1024 {
        format!("{:.1} MB", safe as f64 / (1024.0 * 1024.0))
    } else {
        format!("{:.2} GB", safe as f64 / (1024.0 * 1024.0 * 1024.0))
    }
}

pub fn format_time_saved(ms: i64) -> String {
    let secs = ms.max(0) as f64 / 1000.0;
    if secs < 60.0 {
        format!("{} sec", secs as i64)
    } else if secs < 3600.0 {
        format!("{:.1} min", secs / 60.0)
    } else {
        format!("{:.1} hrs", secs / 3600.0)
    }
}

fn parse_primary_locale_parts(raw: Option<&str>) -> (String, Option<String>) {
    let first = raw
        .and_then(|s| s.split(',').next())
        .map(|s| s.split(';').next().unwrap_or("").trim().replace('_', "-"))
        .filter(|s| !s.is_empty())
        .unwrap_or_else(|| "en-US".to_string());
    let parts: Vec<&str> = first.split('-').filter(|p| !p.is_empty()).collect();
    if parts.is_empty() {
        return ("en".to_string(), Some("US".to_string()));
    }
    let base = parts[0].to_lowercase();
    if parts.len() == 1 {
        return (base, None);
    }
    (base, Some(parts[1].to_uppercase()))
}

pub fn build_reduced_accept_language(raw: Option<&str>, strict_english_only: bool) -> String {
    if strict_english_only {
        return "en-US,en;q=0.9".to_string();
    }
    let (base, region) = parse_primary_locale_parts(raw);
    match region {
        None => base,
        Some(region) => format!("{base}-{region},{base};q=0.9"),
    }
}

pub fn build_intl_accept_languages_pref(raw: Option<&str>, strict_english_only: bool) -> String {
    if strict_english_only {
        return "en-US, en".to_string();
    }
    let (base, region) = parse_primary_locale_parts(raw);
    match region {
        None => base,
        Some(region) => format!("{base}-{region}, {base}"),
    }
}

pub fn should_skip_pref_sync(has_attached_runtime: bool, specs_unchanged: bool) -> bool {
    has_attached_runtime && specs_unchanged
}

/// Mirrors `AdblockManager.isValidHttpsEndpoint` (java.net.URI host rules).
pub fn is_valid_https_endpoint(raw_url: &str) -> bool {
    let trimmed = raw_url.trim();
    if !trimmed
        .as_bytes()
        .get(..8)
        .is_some_and(|p| p.eq_ignore_ascii_case(b"https://"))
    {
        return false;
    }
    if trimmed.chars().any(|c| c <= ' ' || c.is_control()) {
        return false;
    }
    let authority = trimmed[8..].split(['/', '?', '#']).next().unwrap_or("");
    if authority.contains('@') {
        return false;
    }
    let host_valid = if let Some(rest) = authority.strip_prefix('[') {
        match rest.find(']') {
            Some(close) => {
                let inner = &rest[..close];
                let after = &rest[close + 1..];
                let port_ok = after.is_empty()
                    || after
                        .strip_prefix(':')
                        .is_some_and(|p| p.parse::<u16>().is_ok_and(|n| n > 0));
                port_ok
                    && !inner.is_empty()
                    && inner
                        .chars()
                        .all(|c| c.is_ascii_hexdigit() || matches!(c, ':' | '.' | '%'))
            }
            None => false,
        }
    } else {
        let (host, port_ok) = match authority.split_once(':') {
            Some((h, p)) => (h, p.parse::<u16>().is_ok_and(|n| n > 0)),
            None => (authority, true),
        };
        port_ok
            && !host.is_empty()
            && host
                .chars()
                .all(|c| c.is_ascii_alphanumeric() || matches!(c, '-' | '.'))
    };
    host_valid
}

/// Gecko TRR Oblivious-HTTP preferences (see `AdblockManager.buildObliviousDnsGeckoPrefs`).
pub fn build_oblivious_dns_prefs(
    is_ohttp_active: bool,
    relay_uri_override: Option<&str>,
    status_relay_uri: &str,
    config_uri: &str,
    target_uri: &str,
    bypass_domains: &[String],
) -> Vec<crate::fingerprint::PrefSpec> {
    use crate::fingerprint::{spec_pub, PrefValue};
    let effective_relay = relay_uri_override
        .map(|s| s.trim())
        .filter(|s| !s.is_empty())
        .unwrap_or(status_relay_uri);
    if is_ohttp_active && !effective_relay.trim().is_empty() {
        let excluded = if bypass_domains.is_empty() {
            None
        } else {
            Some(PrefValue::Str(bypass_domains.join(",")))
        };
        vec![
            spec_pub("network.trr.useGET", Some(PrefValue::Bool(false))),
            spec_pub(
                "network.trr.ohttp.relay_uri",
                Some(PrefValue::Str(effective_relay.to_string())),
            ),
            spec_pub(
                "network.trr.ohttp.config_uri",
                Some(PrefValue::Str(config_uri.to_string())),
            ),
            spec_pub(
                "network.trr.ohttp.uri",
                Some(PrefValue::Str(target_uri.to_string())),
            ),
            spec_pub("network.trr.excluded-domains", excluded),
            spec_pub("network.trr.use_ohttp", Some(PrefValue::Bool(true))),
        ]
    } else {
        vec![
            spec_pub("network.trr.use_ohttp", Some(PrefValue::Bool(false))),
            spec_pub("network.trr.useGET", None),
            spec_pub("network.trr.ohttp.relay_uri", None),
            spec_pub("network.trr.ohttp.config_uri", None),
            spec_pub("network.trr.ohttp.uri", None),
            spec_pub("network.trr.excluded-domains", None),
        ]
    }
}

// --- OHTTP relay request-head parsing (Tier B) -------------------------------------

#[derive(Debug, Clone)]
pub struct RelayHead {
    pub parts_ok: bool,
    pub method: String,
    pub is_chunked: bool,
    pub content_length: i64,
    pub close_after: bool,
    pub content_type: Option<String>,
    pub accept: Option<String>,
}

fn parse_header_lines(header_lines: &[String]) -> Vec<(String, String)> {
    let mut out = Vec::new();
    for line in header_lines {
        if let Some(colon) = line.find(':') {
            if colon > 0 {
                let name = line[..colon].trim().to_lowercase();
                let value = line[colon + 1..].trim().to_string();
                out.push((name, value));
            }
        }
    }
    out
}

/// Mirrors the header decisions in `ObliviousHttpRelayBridge.handleClient`.
pub fn parse_relay_request_head(request_line: &str, header_lines: &[String]) -> RelayHead {
    let parts: Vec<&str> = request_line.split(' ').collect();
    let headers = parse_header_lines(header_lines);
    // Kotlin stores headers in a map, so duplicate names resolve to the last value.
    let get = |name: &str| {
        headers
            .iter()
            .rev()
            .find(|(k, _)| k == name)
            .map(|(_, v)| v.clone())
    };
    let is_chunked = get("transfer-encoding")
        .map(|v| v.to_lowercase().contains("chunked"))
        .unwrap_or(false);
    let content_length = match get("content-length") {
        None => 0,
        Some(v) => match v.trim().parse::<i64>() {
            Ok(n) if n >= 0 => n,
            _ => -1,
        },
    };
    let close_after = get("connection")
        .map(|v| v.to_lowercase().contains("close"))
        .unwrap_or(false);
    RelayHead {
        parts_ok: parts.len() >= 2,
        method: parts.first().copied().unwrap_or("").to_uppercase(),
        is_chunked,
        content_length,
        close_after,
        content_type: get("content-type"),
        accept: get("accept"),
    }
}

pub fn simple_response_head(
    status_code: i64,
    reason: &str,
    content_type: &str,
    body_len: usize,
    close: bool,
) -> String {
    format!(
        "HTTP/1.1 {status_code} {reason}\r\nContent-Type: {content_type}\r\nContent-Length: {body_len}\r\nConnection: {}\r\n\r\n",
        if close { "close" } else { "keep-alive" }
    )
}

#[cfg(test)]
mod tests {
    #[test]
    fn blocked_event_resolves_hosts_and_estimates() {
        let ev = super::blocked_event(
            Some("https://News.Example.com:8443/article?x=1"),
            None,
            "https://Ads.Example.NET/pixel.gif",
            true,
            Some("image"),
        );
        assert_eq!(ev.page_host.as_deref(), Some("news.example.com"));
        assert_eq!(ev.blocked_host, "ads.example.net");
        assert_eq!(ev.delta_bytes, 32_000);
        assert_eq!(ev.delta_time_ms, 45);

        // Extension path: hosts arrive pre-normalized from JS.
        let ev2 = super::blocked_event(None, Some("example.com"), "tracker", false, Some("script"));
        assert_eq!(ev2.page_host.as_deref(), Some("example.com"));
        assert_eq!(ev2.blocked_host, "tracker");
        assert_eq!(ev2.delta_bytes, 45_000);
        assert_eq!(ev2.delta_time_ms, 75);

        let ev3 = super::blocked_event(None, None, "about:blank", true, None);
        assert_eq!(ev3.page_host, None);
        assert_eq!(ev3.blocked_host, "about:blank");
    }

    #[test]
    fn oblivious_prefs_and_endpoint() {
        use crate::fingerprint::PrefValue;
        assert!(super::is_valid_https_endpoint("https://dns.example.com/dns-query"));
        assert!(super::is_valid_https_endpoint("HTTPS://1.1.1.1/dns-query"));
        assert!(!super::is_valid_https_endpoint("http://dns.example.com"));
        assert!(!super::is_valid_https_endpoint("https://"));
        assert!(!super::is_valid_https_endpoint("https://exa mple.com"));
        let off = super::build_oblivious_dns_prefs(false, None, "https://relay", "cfg", "tgt", &[]);
        assert_eq!(off.len(), 6);
        assert_eq!(off[0].name, "network.trr.use_ohttp");
        assert_eq!(off[0].value, Some(PrefValue::Bool(false)));
        assert_eq!(off[1].value, None);
        let on = super::build_oblivious_dns_prefs(
            true,
            Some(" https://override "),
            "https://relay",
            "cfg",
            "tgt",
            &["a.com".to_string(), "b.com".to_string()],
        );
        assert_eq!(on[1].value, Some(PrefValue::Str("https://override".to_string())));
        assert_eq!(on[4].value, Some(PrefValue::Str("a.com,b.com".to_string())));
        let on_empty = super::build_oblivious_dns_prefs(true, None, "https://relay", "cfg", "tgt", &[]);
        assert_eq!(on_empty[4].name, "network.trr.excluded-domains");
        assert_eq!(on_empty[4].value, None);
        assert!(super::should_skip_pref_sync(true, true));
        assert!(!super::should_skip_pref_sync(true, false));
    }

    #[test]
    fn relay_head_parsing() {
        let head = super::parse_relay_request_head(
            "POST / HTTP/1.1",
            &[
                "Transfer-Encoding: chunked".to_string(),
                "Content-Type: message/ohttp-req".to_string(),
                "Connection: close".to_string(),
            ],
        );
        assert!(head.parts_ok);
        assert_eq!(head.method, "POST");
        assert!(head.is_chunked);
        assert!(head.close_after);
        assert_eq!(head.content_type.as_deref(), Some("message/ohttp-req"));
        let bad = super::parse_relay_request_head("POST", &[]);
        assert!(!bad.parts_ok);
        assert!(super::simple_response_head(502, "Bad Gateway", "text/plain", 0, true)
            .starts_with("HTTP/1.1 502 Bad Gateway\r\nContent-Type: text/plain\r\n"));
    }

    use super::*;

    fn set(items: &[&str]) -> HashSet<String> {
        items.iter().map(|s| s.to_string()).collect()
    }

    // Ported from AdblockRuleMatcherTest.kt (matcher cases)
    #[test]
    fn normalize_host_extracts() {
        assert_eq!(
            normalize_host(Some("https://Ads.Example.com/banner.js?x=1")).as_deref(),
            Some("ads.example.com")
        );
        assert_eq!(
            normalize_host(Some("  doubleclick.net:443/pixel ")).as_deref(),
            Some("doubleclick.net")
        );
        assert_eq!(
            normalize_host(Some("https://user:pass@example.com/path?q=hello world")).as_deref(),
            Some("example.com")
        );
        assert_eq!(normalize_host(Some("not a host")), None);
        assert_eq!(normalize_host(Some("localhost")), None);
        assert_eq!(normalize_host(Some("")), None);
    }

    #[test]
    fn matches_domain_set_exact_and_subdomains() {
        let rules = set(&["doubleclick.net", "taboola.com"]);
        assert!(matches_domain_set(Some("doubleclick.net"), &rules));
        assert!(matches_domain_set(Some("securepubads.g.doubleclick.net"), &rules));
        assert!(matches_domain_set(Some("cdn.taboola.com"), &rules));
        assert!(!matches_domain_set(Some("notdoubleclick.net"), &rules));
        assert!(!matches_domain_set(Some("example.org"), &rules));
    }

    #[test]
    fn site_protected_respects_toggle_and_allowlist() {
        let allowlist = set(&["example.com"]);
        assert!(is_site_protected(Some("https://news.ycombinator.com"), true, &allowlist));
        assert!(!is_site_protected(Some("https://sub.example.com/article"), true, &allowlist));
        assert!(!is_site_protected(Some("https://news.ycombinator.com"), false, &allowlist));
    }

    #[test]
    fn youtube_shorts_helpers() {
        assert!(is_youtube_host(Some("https://www.youtube.com/shorts/abc123DEF45")));
        assert!(is_youtube_host(Some("m.youtube.com")));
        assert!(!is_youtube_host(Some("notyoutube.com")));
        assert_eq!(
            extract_youtube_shorts_video_id(Some("https://www.youtube.com/shorts/abc123DEF45?feature=share")).as_deref(),
            Some("abc123DEF45")
        );
        assert_eq!(
            extract_youtube_shorts_video_id(Some("https://www.youtube.com/watch?v=abc123DEF45")),
            None
        );
        assert!(is_youtube_shorts_feed_url(Some("https://m.youtube.com/shorts")));
        assert!(is_youtube_shorts_feed_url(Some("https://www.youtube.com/shorts/")));
        assert!(!is_youtube_shorts_feed_url(Some("https://www.youtube.com/feed/subscriptions")));
    }

    #[test]
    fn stats_and_language_formatting() {
        assert_eq!(format_data_saved(512), "512 B");
        assert_eq!(format_data_saved(45 * 1024), "45.0 KB");
        assert_eq!(format_data_saved((2.5 * 1024.0 * 1024.0) as i64), "2.5 MB");
        assert_eq!(format_time_saved(45_000), "45 sec");
        assert_eq!(format_time_saved(180_000), "3.0 min");
        assert_eq!(format_time_saved(5_400_000), "1.5 hrs");

        assert_eq!(
            build_reduced_accept_language(Some("id-ID,id;q=0.9,en-US;q=0.8,en;q=0.7"), false),
            "id-ID,id;q=0.9"
        );
        assert_eq!(
            build_reduced_accept_language(Some("id-ID,en-US;q=0.8"), true),
            "en-US,en;q=0.9"
        );
        assert_eq!(build_intl_accept_languages_pref(Some("en-US"), false), "en-US, en");
        assert_eq!(
            build_intl_accept_languages_pref(Some("id-ID,id;q=0.9,en-US;q=0.8"), false),
            "id-ID, id"
        );
        assert_eq!(build_intl_accept_languages_pref(Some("id-ID"), true), "en-US, en");
    }

    #[test]
    fn google_sign_in_only_real_endpoints() {
        assert!(is_google_sign_in_host(Some("accounts.google.com")));
        assert!(is_google_sign_in_host(Some("ACCOUNTS.GOOGLE.COM")));
        assert!(is_google_sign_in_host(Some("https://accounts.google.com/o/oauth2/v2/auth?client_id=x")));
        assert!(is_google_sign_in_host(Some("accounts.google.co.uk")));
        assert!(is_google_sign_in_host(Some("apis.google.com")));
        assert!(!is_google_sign_in_host(Some("www.google.com")));
        assert!(!is_google_sign_in_host(Some("accounts.google.com.evil.com")));
        assert!(!is_google_sign_in_host(Some("accounts.google.evil.com")));
        assert!(!is_google_sign_in_host(Some("evilaccounts.google.com")));
        assert!(!is_google_sign_in_host(Some("example.com")));
        assert!(!is_google_sign_in_host(None));
        assert!(!is_google_sign_in_host(Some("")));
        assert!(!is_google_sign_in_host(Some("accounts.google.co.evil")));
        assert!(!is_google_sign_in_host(Some("accounts.google.zz")));
    }

    #[test]
    fn allowlist_cache_and_edge_helpers() {
        set_allowlisted_hosts(vec!["example.com".to_string()]);
        assert!(!is_site_protected_cached(Some("https://sub.example.com/a"), true));
        assert!(is_site_protected_cached(Some("https://other.org/a"), true));
        assert!(!is_site_protected_cached(Some("https://other.org/a"), false));
        assert_eq!(build_reduced_accept_language(None, false), "en-US,en;q=0.9");
        assert_eq!(format_data_saved(-5), "0 B");
        assert_eq!(format_time_saved(-100), "0 sec");
    }

    #[test]
    fn utf8_inputs_never_panic_and_invalid_content_length_rejected() {
        assert_eq!(extract_youtube_shorts_video_id(Some("https://www.youtube.com/shorts/abcdefghijé")), None);
        assert!(!is_valid_https_endpoint("1234567é"));
        assert!(!is_valid_https_endpoint("https://evil.com@example.com/a"));
        assert!(!is_valid_https_endpoint("https://example.com:99999/a"));
        let head = parse_relay_request_head("POST / HTTP/1.1", &["Content-Length: -5".to_string()]);
        assert_eq!(head.content_length, -1);
    }
}
