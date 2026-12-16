//! Port of Kotlin `AdblockRuleMatcher`: host normalization, domain-set
//! matching, YouTube/Google-sign-in host classification, privacy-stat
//! estimates, and Accept-Language fingerprint reduction.
//!
//! The Kotlin original used an `LruCache` in front of `normalizeHost`;
//! the Rust port relies on the callers' own caching (the matcher is pure
//! and cheap) — behavior is identical, minus the cache.

use std::collections::HashSet;

use crate::url_rewriter::parse_url;

pub fn normalize_host(raw_input: Option<&str>) -> Option<String> {
    let raw_input = raw_input?;
    if raw_input.trim().is_empty() {
        return None;
    }
    let trimmed = raw_input.trim().to_lowercase();
    let candidate: String = if trimmed.contains("://") {
        match parse_url(&trimmed) {
            Some(p) if !p.host.is_empty() => p.host,
            _ => extract_host_fallback(&trimmed),
        }
    } else {
        trimmed
            .rsplit('@')
            .next()
            .unwrap_or(&trimmed)
            .split('/')
            .next()
            .unwrap_or(&trimmed)
            .split(':')
            .next()
            .unwrap_or(&trimmed)
            .split('?')
            .next()
            .unwrap_or(&trimmed)
            .to_string()
    };
    // Kotlin substringAfter('@') keeps everything after the FIRST '@' for
    // the no-scheme branch; rsplit would differ for "a@b@c.com". Use first.
    let candidate = if trimmed.contains("://") {
        candidate
    } else {
        trimmed
            .split('@')
            .nth(1)
            .map(|rest| {
                let joined = trimmed.split('@').skip(1).collect::<Vec<_>>().join("@");
                let _ = rest;
                joined
            })
            .unwrap_or_else(|| candidate.clone())
    };
    let candidate = if trimmed.contains("://") {
        candidate
    } else {
        candidate
            .split('/')
            .next()
            .unwrap_or(&candidate)
            .split(':')
            .next()
            .unwrap_or(&candidate)
            .split('?')
            .next()
            .unwrap_or(&candidate)
            .to_string()
    };
    let clean = candidate.trim_start_matches('.').trim_end_matches('.');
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
    if host.trim().is_empty() || domain_set.is_empty() {
        return false;
    }
    let mut candidate = host.to_lowercase().trim_end_matches('.').to_string();
    loop {
        if candidate.is_empty() {
            return false;
        }
        if domain_set.contains(&candidate) {
            return true;
        }
        match candidate.find('.') {
            Some(idx) => candidate = candidate[idx + 1..].to_string(),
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
    let set: HashSet<String> = YOUTUBE_HOSTS.iter().map(|s| s.to_string()).collect();
    matches_domain_set(Some(&clean), &set)
}

pub fn is_google_sign_in_host(host: Option<&str>) -> bool {
    let Some(clean) = normalize_host(host) else {
        return false;
    };
    if clean == "apis.google.com" {
        return true;
    }
    let parts: Vec<&str> = clean.split('.').collect();
    if parts.len() < 3 || parts[0] != "accounts" || parts[1] != "google" {
        return false;
    }
    parts.len() == 3 || (parts.len() == 4 && parts[2].len() == 2)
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
    if rest.len() < 11 {
        return None;
    }
    let id = &rest[..11];
    if !id
        .chars()
        .all(|c| c.is_ascii_alphanumeric() || c == '_' || c == '-')
    {
        return None;
    }
    let after_ok = rest.len() == 11
        || matches!(rest[11..].chars().next(), Some('/') | Some('?') | Some('#'));
    if after_ok {
        Some(id.to_string())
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
    match resource_type.map(|s| s.to_lowercase()).as_deref() {
        Some("script") => 45_000,
        Some("sub_frame") | Some("media") | Some("youtube-ad-payload") => 96_000,
        Some("image") => 32_000,
        Some("stylesheet") | Some("font") => 24_000,
        Some("xmlhttprequest")
        | Some("fetch")
        | Some("youtube-ad-scriptlet")
        | Some("json-prune")
        | Some("youtube-shorts") => 28_000,
        Some("native-tracker") => 25_000,
        _ => 20_000,
    }
}

pub fn estimate_time_saved_ms(resource_type: Option<&str>) -> i64 {
    match resource_type.map(|s| s.to_lowercase()).as_deref() {
        Some("script") | Some("sub_frame") | Some("media") | Some("youtube-ad-payload") => 75,
        Some("xmlhttprequest")
        | Some("fetch")
        | Some("json-prune")
        | Some("youtube-ad-scriptlet") => 60,
        Some("fingerprinting") => 25,
        _ => 45,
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

#[cfg(test)]
mod tests {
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
    }
}
