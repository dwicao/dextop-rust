//! Clean-room pure-Rust single-file HTML archiver inspired by `Y2Z/monolith` (0BSD).
//!
//! Fetches a page (or takes pre-fetched HTML) and inlines external stylesheets,
//! favicon, and `<img>` assets as `data:` URIs using Dextop's existing `rustls`
//! HTTP client (`http_io.rs`). Caps asset count and byte size so archiving on
//! Android never spikes RSS or hangs on giant pages.

use crate::b64_encode;
use crate::http_io::{http_request, HttpResponseData};
use crate::url_rewriter::parse_url;
use regex_lite::Regex;
use serde::Serialize;
use std::collections::HashSet;
use std::net::IpAddr;
use std::sync::OnceLock;
use std::time::Duration;

const MAX_ASSETS: usize = 40;
const MAX_SINGLE_ASSET_BYTES: usize = 2 * 1024 * 1024;
const MAX_TOTAL_BYTES: usize = 12 * 1024 * 1024;
const FETCH_TIMEOUT: Duration = Duration::from_secs(10);
const USER_AGENT: &str = "Mozilla/5.0 (Linux; Android 15) AppleWebKit/537.36 DextopRust/1.30";

#[derive(Clone, Debug, Serialize)]
pub struct ArchiveResult {
    pub url: String,
    pub html: String,
    pub bytes: usize,
    pub assets_inlined: usize,
    pub assets_skipped: usize,
}

fn is_disallowed_host(host: &str) -> bool {
    let h = host.trim().trim_matches(|c| c == '[' || c == ']').to_ascii_lowercase();
    if h.is_empty() || h == "localhost" || h.ends_with(".localhost") || h.ends_with(".local") {
        return true;
    }
    if let Ok(ip) = h.parse::<IpAddr>() {
        return match ip {
            IpAddr::V4(v4) => {
                v4.is_loopback()
                    || v4.is_private()
                    || v4.is_link_local()
                    || v4.is_broadcast()
                    || v4.is_unspecified()
            }
            IpAddr::V6(v6) => v6.is_loopback() || v6.is_unspecified(),
        };
    }
    false
}

/// Resolve a relative URL against an HTTP(S) base URL without external crates.
pub fn resolve_url(base_url: &str, raw_ref: &str) -> Option<String> {
    let r = raw_ref.trim();
    if r.is_empty()
        || r.starts_with('#')
        || r.starts_with("data:")
        || r.starts_with("blob:")
        || r.starts_with("javascript:")
        || r.starts_with("mailto:")
    {
        return None;
    }
    let base = parse_url(base_url)?;
    if r.starts_with("http://") || r.starts_with("https://") {
        return Some(r.to_string());
    }
    if r.starts_with("//") {
        return Some(format!("{}:{r}", base.scheme));
    }
    let port_part = if base.port > 0 {
        format!(":{}", base.port)
    } else {
        String::new()
    };
    let origin = format!("{}://{}{}", base.scheme, base.host, port_part);
    if r.starts_with('/') {
        return Some(format!("{origin}{r}"));
    }
    let dir = match base.raw_path.rfind('/') {
        Some(idx) => &base.raw_path[..=idx],
        None => "/",
    };
    let combined = format!("{dir}{r}");
    let (path_part, tail) = match combined.find(|c| c == '?' || c == '#') {
        Some(i) => (&combined[..i], &combined[i..]),
        None => (combined.as_str(), ""),
    };
    let mut segs: Vec<&str> = Vec::new();
    for seg in path_part.split('/') {
        match seg {
            "" | "." => {}
            ".." => {
                segs.pop();
            }
            other => segs.push(other),
        }
    }
    Some(format!("{origin}/{}{tail}", segs.join("/")))
}

fn guess_mime(url: &str, content_type_header: Option<&str>) -> String {
    if let Some(ct) = content_type_header {
        let base = ct.split(';').next().unwrap_or("").trim().to_ascii_lowercase();
        if !base.is_empty() && base != "application/octet-stream" {
            return base;
        }
    }
    let lower = url.split('?').next().unwrap_or(url).to_ascii_lowercase();
    if lower.ends_with(".css") {
        "text/css"
    } else if lower.ends_with(".svg") {
        "image/svg+xml"
    } else if lower.ends_with(".png") {
        "image/png"
    } else if lower.ends_with(".jpg") || lower.ends_with(".jpeg") {
        "image/jpeg"
    } else if lower.ends_with(".webp") {
        "image/webp"
    } else if lower.ends_with(".gif") {
        "image/gif"
    } else if lower.ends_with(".ico") {
        "image/x-icon"
    } else if lower.ends_with(".woff2") {
        "font/woff2"
    } else if lower.ends_with(".woff") {
        "font/woff"
    } else {
        "application/octet-stream"
    }
    .to_string()
}

fn header_value<'a>(resp: &'a HttpResponseData, name: &str) -> Option<&'a str> {
    resp.headers
        .iter()
        .find(|(k, _)| k.eq_ignore_ascii_case(name))
        .map(|(_, v)| v.as_str())
}

fn fetch_asset(url: &str) -> Option<(String, Vec<u8>)> {
    let parsed = parse_url(url)?;
    if parsed.scheme != "http" && parsed.scheme != "https" {
        return None;
    }
    if is_disallowed_host(&parsed.host) {
        return None;
    }
    let headers = [("User-Agent".to_string(), USER_AGENT.to_string())];
    let resp = http_request(
        "GET",
        url,
        &headers,
        &[],
        FETCH_TIMEOUT,
        FETCH_TIMEOUT,
        true,
        MAX_SINGLE_ASSET_BYTES,
    )
    .ok()?;
    if resp.status < 200 || resp.status >= 300 || resp.body.len() > MAX_SINGLE_ASSET_BYTES {
        return None;
    }
    let mime = guess_mime(url, header_value(&resp, "content-type"));
    Some((mime, resp.body))
}

fn data_uri(mime: &str, bytes: &[u8]) -> String {
    format!("data:{mime};base64,{}", b64_encode(bytes))
}

fn strip_scripts_html(html: &str) -> String {
    static RE: OnceLock<Regex> = OnceLock::new();
    let re = RE.get_or_init(|| {
        Regex::new(r"(?is)<script\b[^>]*>.*?</script>|<script\b[^>]*/?>").expect("script regex")
    });
    re.replace_all(html, "").into_owned()
}

fn inline_css_urls(
    css: &str,
    css_base_url: &str,
    fetch: &mut dyn FnMut(&str) -> Option<(String, Vec<u8>)>,
    used_bytes: &mut usize,
    inlined: &mut usize,
    skipped: &mut usize,
    seen_count: &mut usize,
) -> String {
    static CSS_URL_RE: OnceLock<Regex> = OnceLock::new();
    let re = CSS_URL_RE
        .get_or_init(|| Regex::new(r#"(?i)url\(\s*['"]?([^'")\s]+)['"]?\s*\)"#).expect("css url"));
    let mut out = String::with_capacity(css.len());
    let mut last = 0usize;
    for cap in re.captures_iter(css) {
        let m = cap.get(0).unwrap();
        let raw_u = cap.get(1).map(|x| x.as_str()).unwrap_or("");
        out.push_str(&css[last..m.start()]);
        last = m.end();
        if *seen_count >= MAX_ASSETS || *used_bytes >= MAX_TOTAL_BYTES {
            *skipped += 1;
            out.push_str(m.as_str());
            continue;
        }
        if let Some(abs) = resolve_url(css_base_url, raw_u) {
            *seen_count += 1;
            if let Some((mime, bytes)) = fetch(&abs) {
                if *used_bytes + bytes.len() <= MAX_TOTAL_BYTES {
                    *used_bytes += bytes.len();
                    *inlined += 1;
                    out.push_str(&format!("url(\"{}\")", data_uri(&mime, &bytes)));
                    continue;
                }
            }
            *skipped += 1;
        }
        out.push_str(m.as_str());
    }
    out.push_str(&css[last..]);
    out
}

/// Transform raw HTML into a self-contained single-file HTML string using a custom fetcher
/// (enables deterministic unit testing without network access).
pub fn archive_html_with_fetcher(
    base_url: &str,
    raw_html: &str,
    strip_scripts: bool,
    fetch: &mut dyn FnMut(&str) -> Option<(String, Vec<u8>)>,
) -> ArchiveResult {
    static LINK_RE: OnceLock<Regex> = OnceLock::new();
    static IMG_RE: OnceLock<Regex> = OnceLock::new();
    static HREF_RE: OnceLock<Regex> = OnceLock::new();
    static REL_RE: OnceLock<Regex> = OnceLock::new();
    static SRC_RE: OnceLock<Regex> = OnceLock::new();

    let link_re = LINK_RE.get_or_init(|| Regex::new(r"(?is)<link\b[^>]*>").expect("link regex"));
    let img_re = IMG_RE.get_or_init(|| Regex::new(r"(?is)<img\b[^>]*>").expect("img regex"));
    let href_re = HREF_RE.get_or_init(|| {
        Regex::new(r#"(?i)\bhref\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s>]+))"#).expect("href regex")
    });
    let rel_re = REL_RE.get_or_init(|| {
        Regex::new(r#"(?i)\brel\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s>]+))"#).expect("rel regex")
    });
    let src_re = SRC_RE.get_or_init(|| {
        Regex::new(r#"(?i)\bsrc\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s>]+))"#).expect("src regex")
    });

    let working = if strip_scripts {
        strip_scripts_html(raw_html)
    } else {
        raw_html.to_string()
    };

    let mut used_bytes = working.len();
    let mut inlined = 0usize;
    let mut skipped = 0usize;
    let mut seen_count = 0usize;
    let mut seen_css = HashSet::new();

    let cap_val = |cap: &regex_lite::Captures| -> String {
        cap.get(1)
            .or_else(|| cap.get(2))
            .or_else(|| cap.get(3))
            .map(|m| m.as_str().to_string())
            .unwrap_or_default()
    };

    // Pass 1: inline <link rel="stylesheet"> and favicon <link rel="icon">.
    let mut step1 = String::with_capacity(working.len());
    let mut last = 0usize;
    for m in link_re.find_iter(&working) {
        let tag = m.as_str();
        step1.push_str(&working[last..m.start()]);
        last = m.end();
        let rel = rel_re
            .captures(tag)
            .map(|c| cap_val(&c).to_ascii_lowercase())
            .unwrap_or_default();
        let href = href_re.captures(tag).map(|c| cap_val(&c)).unwrap_or_default();
        if href.is_empty() {
            step1.push_str(tag);
            continue;
        }
        let Some(abs) = resolve_url(base_url, &href) else {
            step1.push_str(tag);
            continue;
        };
        if rel.split_whitespace().any(|tok| tok == "stylesheet") {
            if seen_count >= MAX_ASSETS || used_bytes >= MAX_TOTAL_BYTES || !seen_css.insert(abs.clone()) {
                skipped += 1;
                step1.push_str(tag);
                continue;
            }
            seen_count += 1;
            if let Some((mime, bytes)) = fetch(&abs) {
                if mime.contains("css") || bytes.len() <= MAX_SINGLE_ASSET_BYTES {
                    let css_text = String::from_utf8_lossy(&bytes);
                    let inlined_css = inline_css_urls(
                        &css_text,
                        &abs,
                        fetch,
                        &mut used_bytes,
                        &mut inlined,
                        &mut skipped,
                        &mut seen_count,
                    );
                    if used_bytes + inlined_css.len() <= MAX_TOTAL_BYTES {
                        used_bytes += inlined_css.len();
                        inlined += 1;
                        let safe_css = inlined_css.replace("</style", "<\\/style");
                        step1.push_str(&format!("<style data-dextop-src=\"{abs}\">{safe_css}</style>"));
                        continue;
                    }
                }
            }
            skipped += 1;
            step1.push_str(tag);
        } else if rel.contains("icon") {
            if seen_count >= MAX_ASSETS || used_bytes >= MAX_TOTAL_BYTES {
                skipped += 1;
                step1.push_str(tag);
                continue;
            }
            seen_count += 1;
            if let Some((mime, bytes)) = fetch(&abs) {
                if used_bytes + bytes.len() <= MAX_TOTAL_BYTES {
                    used_bytes += bytes.len();
                    inlined += 1;
                    let uri = data_uri(&mime, &bytes);
                    let replaced = href_re.replace(tag, format!("href=\"{uri}\""));
                    step1.push_str(&replaced);
                    continue;
                }
            }
            skipped += 1;
            step1.push_str(tag);
        } else {
            step1.push_str(tag);
        }
    }
    step1.push_str(&working[last..]);

    // Pass 2: inline <img src="..."> as data: URIs.
    let mut step2 = String::with_capacity(step1.len());
    last = 0;
    for m in img_re.find_iter(&step1) {
        let tag = m.as_str();
        step2.push_str(&step1[last..m.start()]);
        last = m.end();
        let src = src_re.captures(tag).map(|c| cap_val(&c)).unwrap_or_default();
        if let Some(abs) = resolve_url(base_url, &src) {
            if seen_count < MAX_ASSETS && used_bytes < MAX_TOTAL_BYTES {
                seen_count += 1;
                if let Some((mime, bytes)) = fetch(&abs) {
                    if used_bytes + bytes.len() <= MAX_TOTAL_BYTES {
                        used_bytes += bytes.len();
                        inlined += 1;
                        let uri = data_uri(&mime, &bytes);
                        let replaced = src_re.replace(tag, format!("src=\"{uri}\""));
                        step2.push_str(&replaced);
                        continue;
                    }
                }
                skipped += 1;
            } else {
                skipped += 1;
            }
        }
        step2.push_str(tag);
    }
    step2.push_str(&step1[last..]);

    let safe_url = base_url.replace("--", "%2D%2D");
    let header = format!(
        "<!-- Saved offline by Dextop Rust (monolith-inspired 0BSD archiver) from {safe_url} -->\n"
    );
    let final_html = if step2.to_ascii_lowercase().contains("<!doctype") {
        format!("{header}{step2}")
    } else {
        format!("<!DOCTYPE html>\n{header}<meta charset=\"utf-8\">\n{step2}")
    };
    let bytes = final_html.len();
    ArchiveResult {
        url: base_url.to_string(),
        html: final_html,
        bytes,
        assets_inlined: inlined,
        assets_skipped: skipped,
    }
}

/// Fetch `url` (or use `html_override` if provided) and produce a single self-contained HTML file.
pub fn archive_page(
    url: &str,
    html_override: Option<&str>,
    strip_scripts: bool,
) -> Result<ArchiveResult, String> {
    let parsed = parse_url(url).ok_or_else(|| "invalid http/https URL".to_string())?;
    if parsed.scheme != "http" && parsed.scheme != "https" {
        return Err("only http:// and https:// pages can be archived".to_string());
    }
    if is_disallowed_host(&parsed.host) {
        return Err("refusing to archive private/local host".to_string());
    }
    let page_html = match html_override {
        Some(h) if !h.trim().is_empty() => h.to_string(),
        _ => {
            let headers = [("User-Agent".to_string(), USER_AGENT.to_string())];
            let resp = http_request(
                "GET",
                url,
                &headers,
                &[],
                FETCH_TIMEOUT,
                FETCH_TIMEOUT,
                true,
                MAX_TOTAL_BYTES / 2,
            )?;
            if resp.status < 200 || resp.status >= 400 {
                return Err(format!("page fetch returned HTTP {}", resp.status));
            }
            String::from_utf8_lossy(&resp.body).into_owned()
        }
    };
    let mut fetcher = |u: &str| fetch_asset(u);
    Ok(archive_html_with_fetcher(url, &page_html, strip_scripts, &mut fetcher))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn resolves_relative_and_protocol_relative_urls() {
        assert_eq!(
            resolve_url("https://example.com/a/b/page.html", "../img/logo.png").as_deref(),
            Some("https://example.com/a/img/logo.png")
        );
        assert_eq!(
            resolve_url("https://example.com/dir/page.html", "//cdn.example.com/s.css").as_deref(),
            Some("https://cdn.example.com/s.css")
        );
        assert_eq!(resolve_url("https://example.com/", "data:image/png;base64,AA"), None);
        assert!(is_disallowed_host("127.0.0.1"));
        assert!(is_disallowed_host("localhost"));
        assert!(!is_disallowed_host("example.com"));
    }

    #[test]
    fn inlines_css_img_and_strips_scripts() {
        let html = r#"<!DOCTYPE html><html><head>
            <link rel="stylesheet" href="/app.css">
            <link rel="icon" href="/fav.png">
            <script>alert(1)</script>
        </head><body><img src="pic.png" alt="hi"></body></html>"#;
        let mut fake = |u: &str| -> Option<(String, Vec<u8>)> {
            match u {
                "https://example.com/app.css" => {
                    Some(("text/css".to_string(), b"body{background:url(bg.png)}".to_vec()))
                }
                "https://example.com/bg.png" | "https://example.com/fav.png" | "https://example.com/pic.png" => {
                    Some(("image/png".to_string(), vec![137, 80, 78, 71]))
                }
                _ => None,
            }
        };
        let res = archive_html_with_fetcher("https://example.com/", html, true, &mut fake);
        assert!(!res.html.contains("<script"));
        assert!(res.html.contains("<style data-dextop-src=\"https://example.com/app.css\">"));
        assert!(res.html.contains("data:image/png;base64,"));
        assert_eq!(res.assets_inlined, 4);
    }
}
