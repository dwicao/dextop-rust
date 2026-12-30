//! Remaining pure logic from the profile/repository/extension/favicon/font
//! layer: profile filtering & normalization decisions, saved-proxy merge,
//! desktop-mode migration, bookmark actions & Netscape export, extension
//! URI/path helpers, favicon origin/ICO parsing, desktop font selection,
//! profiles.ini parsing, and the filter-list refresh due-decision.

use crate::fingerprint;

// --- ProfileManager ----------------------------------------------------------

/// Fields used by `ProfileManager.filterProfiles` per profile:
/// (name, notes, identityPresetLabel, effectiveGpuLabel, proxyHost,
/// proxyLastCheckedIp, proxyLastCheckedCountryCode, timezoneOverride)
pub fn filter_profile_indices(
    items: &[(&str, &str, &str, &str, &str, &str, &str, &str)],
    raw_query: &str,
) -> Vec<usize> {
    let q = raw_query.trim().to_lowercase();
    if q.is_empty() {
        return (0..items.len()).collect();
    }
    items
        .iter()
        .enumerate()
        .filter(|(_, f)| {
            f.0.to_lowercase().contains(&q)
                || f.1.to_lowercase().contains(&q)
                || f.2.to_lowercase().contains(&q)
                || f.3.to_lowercase().contains(&q)
                || f.4.to_lowercase().contains(&q)
                || f.5.to_lowercase().contains(&q)
                || f.6.to_lowercase().contains(&q)
                || f.7.to_lowercase().contains(&q)
        })
        .map(|(i, _)| i)
        .collect()
}

#[derive(Debug, Clone)]
pub struct NormalizedProfile {
    /// Empty when the caller must generate a fresh UUID.
    pub safe_id: String,
    pub name: String,
    /// None for the default profile (no Gecko context isolation).
    pub context_id: Option<String>,
    pub timezone: String,
    pub locale: String,
    pub seed_valid: bool,
}

pub fn normalize_profile_decision(
    id: &str,
    name: &str,
    current_profile_count: usize,
    gecko_context_id: Option<&str>,
    timezone_raw: &str,
    locale_raw: &str,
    seed: &str,
) -> NormalizedProfile {
    let safe_id = id.to_string();
    let trimmed_name = name.trim();
    let resolved_name = if trimmed_name.is_empty() {
        format!("Profile {}", current_profile_count + 1)
    } else {
        trimmed_name.to_string()
    };
    let context_id = if safe_id == "default" {
        None
    } else {
        match gecko_context_id {
            Some(existing) if !existing.trim().is_empty() => Some(existing.to_string()),
            _ => Some(crate::profile::new_context_id(&safe_id)),
        }
    };
    NormalizedProfile {
        safe_id,
        name: resolved_name,
        context_id,
        timezone: fingerprint::normalize_timezone_id(Some(timezone_raw)),
        locale: fingerprint::normalize_locale_tag(Some(locale_raw)),
        seed_valid: fingerprint::is_valid_seed(Some(seed)),
    }
}

pub fn requires_restart_for_coherence(
    target_tz_raw: &str,
    boot_timezone: &str,
    target_screen_preset: &str,
    boot_screen_preset: &str,
) -> bool {
    let target_tz = fingerprint::normalize_timezone_id(Some(target_tz_raw));
    let tz_differs = !target_tz.eq_ignore_ascii_case(boot_timezone);
    let screen_differs = target_screen_preset != boot_screen_preset;
    tz_differs || screen_differs
}

/// (type, host, port, username) per existing saved proxy; returns
/// (index or -1, resolved label).
pub fn saved_proxy_upsert_decision(
    existing: &[(&str, &str, i64, &str)],
    proxy_type: &str,
    proxy_host: &str,
    proxy_port: i64,
    proxy_username: &str,
    label: &str,
    existing_labels: &[&str],
) -> (i64, String) {
    let idx = existing.iter().position(|(t, h, p, u)| {
        *t == proxy_type && h.eq_ignore_ascii_case(proxy_host) && *p == proxy_port && *u == proxy_username
    });
    match idx {
        Some(i) => {
            let trimmed = label.trim();
            let resolved = if trimmed.is_empty() {
                existing_labels.get(i).copied().unwrap_or("").to_string()
            } else {
                trimmed.to_string()
            };
            (i as i64, resolved)
        }
        None => (-1, label.trim().to_string()),
    }
}

/// Batched proxy upsert decision across N imported proxies in a single Rust pass,
/// eliminating the O(N²) JSON serialization loop in `ProfileManager.bulkImportProxies`.
/// Returns `(index_or_neg1, resolved_label)` per input item; updates the running
/// working table in-place so duplicates within the same batch collapse cleanly.
pub fn saved_proxy_upsert_batch(
    existing: &[(String, String, i64, String, String)], // (type, host, port, username, label)
    incoming: &[(String, String, i64, String, String)],
) -> Vec<(i64, String)> {
    use rustc_hash::FxHashMap;
    // Map (type, lower_host, port, username) -> (logical_offset, label_index).
    // Logical index at any point is `logical_offset + prepended_count`,
    // matching prepend-at-0 semantics in O(N) instead of O(N^2).
    let mut index: FxHashMap<(String, String, i64, String), (isize, usize)> =
        FxHashMap::with_capacity_and_hasher(existing.len() + incoming.len(), Default::default());
    let mut labels: Vec<String> = Vec::with_capacity(existing.len() + incoming.len());
    for (i, (t, h, p, u, lbl)) in existing.iter().enumerate() {
        labels.push(lbl.clone());
        let key = (t.clone(), h.to_ascii_lowercase(), *p, u.clone());
        index.entry(key).or_insert((i as isize, i));
    }
    let mut prepended: isize = 0;
    let mut out = Vec::with_capacity(incoming.len());
    for (p_type, p_host, p_port, p_user, label) in incoming {
        let key = (
            p_type.clone(),
            p_host.to_ascii_lowercase(),
            *p_port,
            p_user.clone(),
        );
        let trimmed = label.trim();
        if let Some(&(offset, lbl_idx)) = index.get(&key) {
            let resolved = if trimmed.is_empty() {
                labels[lbl_idx].clone()
            } else {
                trimmed.to_string()
            };
            labels[lbl_idx] = resolved.clone();
            out.push(((offset + prepended) as i64, resolved));
        } else {
            let resolved = trimmed.to_string();
            let lbl_idx = labels.len();
            labels.push(resolved.clone());
            prepended += 1;
            index.insert(key, (-prepended, lbl_idx));
            out.push((-1, resolved));
        }
    }
    out
}

/// Parses Netscape bookmark HTML and merges against `existing_urls` inside Rust,
/// filling empty titles with `url_resolver::display_host` so Kotlin skips up to
/// 2,000 per-item JNI calls during import.
pub fn import_bookmarks_merge(
    html: &str,
    existing_urls: &[String],
    max_items: usize,
    max_total: usize,
    now_ms: i64,
) -> Vec<(String, String, i64)> {
    use rustc_hash::FxHashSet;
    let remaining_cap = max_total.saturating_sub(existing_urls.len()).min(max_items);
    if remaining_cap == 0 {
        return Vec::new();
    }
    let mut seen: FxHashSet<String> = existing_urls
        .iter()
        .map(|u| u.trim().trim_end_matches('/').to_lowercase())
        .collect();
    let parsed = import_bookmarks_netscape(html, max_items);
    let mut out = Vec::new();
    for (url, title, created_at) in parsed {
        if out.len() >= remaining_cap {
            break;
        }
        let trimmed = url.trim();
        if trimmed.is_empty() {
            continue;
        }
        let key = trimmed.trim_end_matches('/').to_lowercase();
        if !seen.insert(key) {
            continue;
        }
        let final_title = if title.trim().is_empty() || title.trim() == trimmed {
            let host = crate::url_resolver::display_host(Some(trimmed));
            if host.is_empty() {
                trimmed.to_string()
            } else {
                host
            }
        } else {
            title
        };
        let ts = if created_at > 0 { created_at } else { now_ms };
        out.push((trimmed.to_string(), final_title, ts));
    }
    out
}

// --- BrowserRepository ---------------------------------------------------------

pub fn resolve_desktop_mode_migration(stored_raw: Option<&str>, already_migrated: bool) -> &'static str {
    let parsed: Option<&str> = match stored_raw {
        Some("AUTO_DEX") => Some("AUTO_DEX"),
        Some("ALWAYS_DESKTOP") => Some("ALWAYS_DESKTOP"),
        Some("MOBILE") => Some("MOBILE"),
        _ => None,
    };
    if already_migrated {
        return parsed.unwrap_or("ALWAYS_DESKTOP");
    }
    match parsed {
        Some("MOBILE") => "MOBILE",
        _ => "ALWAYS_DESKTOP",
    }
}

pub fn resolve_update_heal_needed(last_seen: Option<i64>, current: i64) -> bool {
    matches!(last_seen, Some(v) if v != current)
}

#[derive(Debug, Clone, PartialEq)]
pub enum BookmarkAction {
    Ignore,
    Remove(usize),
    Add,
}

pub fn bookmark_action(urls: &[String], target_url: &str) -> BookmarkAction {
    let norm_target = target_url.trim().trim_end_matches('/').to_lowercase();
    if norm_target.is_empty() || norm_target.starts_with("about:") {
        return BookmarkAction::Ignore;
    }
    match urls
        .iter()
        .position(|u| u.trim().trim_end_matches('/').to_lowercase() == norm_target)
    {
        Some(i) => BookmarkAction::Remove(i),
        None => BookmarkAction::Add,
    }
}

pub fn url_in_list(urls: &[String], target: Option<&str>) -> bool {
    let Some(target) = target else {
        return false;
    };
    let norm = target.trim().trim_end_matches('/').to_lowercase();
    if norm.is_empty() {
        return false;
    }
    urls.iter()
        .any(|u| u.trim().trim_end_matches('/').to_lowercase() == norm)
}

fn escape_attr(s: &str) -> String {
    s.replace('&', "&amp;")
        .replace('"', "&quot;")
        .replace('<', "&lt;")
        .replace('>', "&gt;")
}

fn escape_text(s: &str) -> String {
    s.replace('&', "&amp;")
        .replace('<', "&lt;")
        .replace('>', "&gt;")
}

/// Items are (url, title, createdAtMs).
pub fn export_bookmarks_netscape(items: &[(&str, &str, i64)]) -> String {
    let mut out = String::new();
    out.push_str("<!DOCTYPE NETSCAPE-Bookmark-file-1>\n");
    out.push_str("<!-- Dextop Browser Bookmarks Export -->\n");
    out.push_str("<META HTTP-EQUIV=\"Content-Type\" CONTENT=\"text/html; charset=UTF-8\">\n");
    out.push_str("<TITLE>Bookmarks</TITLE>\n");
    out.push_str("<H1>Bookmarks</H1>\n");
    out.push_str("<DL><p>\n");
    for (url, title, created_at) in items {
        let safe_url = escape_attr(url);
        let effective_title = if title.trim().is_empty() { *url } else { title };
        let safe_title = escape_text(effective_title);
        let add_date = (created_at / 1000).max(0);
        out.push_str(&format!(
            "    <DT><A HREF=\"{safe_url}\" ADD_DATE=\"{add_date}\">{safe_title}</A>\n"
        ));
    }
    out.push_str("</DL><p>\n");
    out
}

fn unescape_html(s: &str) -> String {
    if !s.contains('&') {
        return s.to_string();
    }
    let mut out = String::with_capacity(s.len());
    let mut rest = s;
    while let Some(amp) = rest.find('&') {
        out.push_str(&rest[..amp]);
        rest = &rest[amp..];
        if let Some(semi) = rest.find(';').filter(|&i| i <= 8) {
            let ent = rest[..=semi].to_ascii_lowercase();
            let repl = match ent.as_str() {
                "&amp;" => Some("&"),
                "&lt;" => Some("<"),
                "&gt;" => Some(">"),
                "&quot;" => Some("\""),
                "&#39;" | "&#039;" | "&apos;" => Some("'"),
                "&nbsp;" => Some(" "),
                _ => None,
            };
            if let Some(r) = repl {
                out.push_str(r);
                rest = &rest[semi + 1..];
                continue;
            }
        }
        out.push('&');
        rest = &rest[1..];
    }
    out.push_str(rest);
    out
}

/// Parses a Netscape bookmark HTML export (Chrome, Firefox, Brave, Edge, Dextop)
/// into `(url, title, created_at_ms)` tuples. Accepts only `http://` and `https://`,
/// deduplicates case-insensitively, and caps at `max_items`.
pub fn import_bookmarks_netscape(html: &str, max_items: usize) -> Vec<(String, String, i64)> {
    const MAX_HTML_BYTES: usize = 8 * 1024 * 1024;
    let html = if html.len() > MAX_HTML_BYTES {
        let mut end = MAX_HTML_BYTES;
        while end > 0 && !html.is_char_boundary(end) {
            end -= 1;
        }
        &html[..end]
    } else {
        html
    };
    let limit = max_items.clamp(1, 2000);
    let mut out: Vec<(String, String, i64)> = Vec::new();
    let mut seen: std::collections::HashSet<String> = std::collections::HashSet::new();
    let lower = html.to_ascii_lowercase();
    let mut pos = 0usize;
    let mut no_more_close_a = false;
    while out.len() < limit && pos < lower.len() {
        let Some(rel_a) = lower[pos..].find("<a") else {
            break;
        };
        let a_start = pos + rel_a;
        let next_ch = lower.as_bytes().get(a_start + 2).copied();
        if !matches!(next_ch, Some(b' ' | b'\t' | b'\n' | b'\r')) {
            pos = a_start + 2;
            continue;
        }
        let Some(rel_gt) = html[a_start..].find('>') else {
            break;
        };
        let attrs_end = a_start + rel_gt;
        let attrs = &html[a_start + 3..attrs_end];
        let attrs_l = &lower[a_start + 3..attrs_end];
        pos = attrs_end + 1;

        let extract_attr = |name: &str| -> Option<&str> {
            let mut search = 0usize;
            while let Some(idx) = attrs_l[search..].find(name) {
                let start = search + idx;
                let prev_ok = start == 0
                    || attrs_l.as_bytes()[start - 1].is_ascii_whitespace();
                search = start + name.len();
                if !prev_ok {
                    continue;
                }
                let mut cur = search;
                while cur < attrs.len() && attrs.as_bytes()[cur].is_ascii_whitespace() {
                    cur += 1;
                }
                if attrs.as_bytes().get(cur) != Some(&b'=') {
                    continue;
                }
                cur += 1;
                while cur < attrs.len() && attrs.as_bytes()[cur].is_ascii_whitespace() {
                    cur += 1;
                }
                let quote = attrs.as_bytes().get(cur).copied();
                if quote == Some(b'"') || quote == Some(b'\'') {
                    let q = quote.unwrap() as char;
                    let val_start = cur + 1;
                    let val_end = attrs[val_start..].find(q)?;
                    return Some(&attrs[val_start..val_start + val_end]);
                }
            }
            None
        };

        let Some(raw_href) = extract_attr("href") else {
            continue;
        };
        let url = unescape_html(raw_href).trim().to_string();
        if url.chars().any(|c| c.is_whitespace() || c.is_control()) {
            continue;
        }
        let url_l = url.trim_end_matches('/').to_ascii_lowercase();
        let after_scheme = if let Some(r) = url_l.strip_prefix("http://") {
            r
        } else if let Some(r) = url_l.strip_prefix("https://") {
            r
        } else {
            continue;
        };
        let authority = after_scheme.split(['/', '?', '#']).next().unwrap_or("");
        let host_part = authority.rsplit('@').next().unwrap_or("");
        if host_part.is_empty() {
            continue;
        }
        let add_date_ms = extract_attr("add_date")
            .and_then(|v| v.trim().parse::<i64>().ok())
            .map(|sec| sec.max(0).saturating_mul(1000))
            .unwrap_or(0);

        let title = if !no_more_close_a {
            let next_a_rel = lower[pos..]
                .find("<a")
                .filter(|&i| {
                    matches!(
                        lower.as_bytes().get(pos + i + 2).copied(),
                        Some(b' ' | b'\t' | b'\n' | b'\r')
                    )
                })
                .unwrap_or(lower.len() - pos);
            if let Some(rel_end) = lower[pos..pos + next_a_rel].find("</a>") {
                let raw_title = html[pos..pos + rel_end].trim();
                pos += rel_end + 4;
                unescape_html(raw_title)
            } else {
                if next_a_rel == lower.len() - pos && lower[pos..].find("</a>").is_none() {
                    no_more_close_a = true;
                }
                String::new()
            }
        } else {
            String::new()
        };
        if seen.insert(url_l) {
            let final_title = if title.is_empty() { url.clone() } else { title };
            out.push((url, final_title, add_date_ms));
        }
    }
    out
}

// --- ExtensionManager ------------------------------------------------------------

pub fn is_xpi_download(url: &str, mime_type: Option<&str>) -> bool {
    let clean = url
        .split('?')
        .next()
        .unwrap_or("")
        .split('#')
        .next()
        .unwrap_or("")
        .to_lowercase();
    clean.ends_with(".xpi")
        || mime_type
            .map(|m| m.eq_ignore_ascii_case("application/x-xpinstall"))
            .unwrap_or(false)
}

pub fn resolve_extension_page_uri(raw_uri: Option<&str>, base_url: Option<&str>) -> Option<String> {
    let candidate = raw_uri?.trim();
    if candidate.is_empty() {
        return None;
    }
    let lower = candidate.to_lowercase();
    if lower.starts_with("moz-extension://")
        || lower.starts_with("http://")
        || lower.starts_with("https://")
        || lower.starts_with("about:")
    {
        return Some(candidate.to_string());
    }
    let root = base_url?.trim();
    if root.is_empty() {
        return None;
    }
    let normalized_root = if root.ends_with('/') {
        root.to_string()
    } else {
        format!("{root}/")
    };
    let rel = candidate.trim_start_matches('/');
    Some(format!("{normalized_root}{rel}"))
}

/// Classifies an AMO addon page URL, direct `.xpi` URL, or bare slug.
/// Returns `Ok(Some(direct_xpi_url))` if already a direct URL,
/// `Ok(None)` if empty/invalid, or `Err(slug)` when AMO v5 API lookup is needed.
pub fn parse_amo_target(slug_or_url: &str) -> Result<Option<String>, String> {
    let trimmed = slug_or_url.trim();
    if trimmed.is_empty() {
        return Ok(None);
    }
    let lower = trimmed.to_ascii_lowercase();
    if lower.starts_with("https://") {
        let before_q = trimmed.split('?').next().unwrap_or(trimmed);
        if before_q.to_ascii_lowercase().ends_with(".xpi") {
            return Ok(Some(trimmed.to_string()));
        }
        if let Some(slug) = extract_amo_slug(trimmed) {
            return Err(slug);
        }
        return Ok(Some(trimmed.to_string()));
    }
    if lower.starts_with("http://") {
        return Ok(None);
    }
    Err(trimmed.to_string())
}

pub fn extract_amo_slug(url: &str) -> Option<String> {
    let Some((scheme, after_scheme)) = url.split_once("://") else {
        return None;
    };
    if !scheme.eq_ignore_ascii_case("https") && !scheme.eq_ignore_ascii_case("http") {
        return None;
    }
    let (authority, path_and_rest) = match after_scheme.find('/') {
        Some(i) => (&after_scheme[..i], &after_scheme[i + 1..]),
        None => return None,
    };
    let host = authority
        .rsplit('@')
        .next()
        .unwrap_or("")
        .split(':')
        .next()
        .unwrap_or("")
        .to_ascii_lowercase();
    if host != "addons.mozilla.org" && host != "www.addons.mozilla.org" {
        return None;
    }
    let rest = path_and_rest;
    let addon_marker = "firefox/addon/";
    let rest_lower = rest.to_ascii_lowercase();
    let addon_idx = rest_lower.find(addon_marker)?;
    // Allow either directly "firefox/addon/" or a single locale segment "<loc>/firefox/addon/".
    let prefix = &rest[..addon_idx];
    if !prefix.is_empty() {
        let trimmed_prefix = prefix.strip_suffix('/')?;
        if trimmed_prefix.is_empty() || trimmed_prefix.contains('/') {
            return None;
        }
    }
    let slug = rest[addon_idx + addon_marker.len()..]
        .split(['/', '?', '#'])
        .next()
        .unwrap_or("")
        .trim();
    if slug.is_empty() {
        None
    } else {
        Some(slug.to_string())
    }
}

pub fn parse_amo_api_xpi_url(json_body: &str) -> Option<String> {
    let v: serde_json::Value = serde_json::from_str(json_body).ok()?;
    let url = v
        .get("current_version")?
        .get("file")?
        .get("url")?
        .as_str()?
        .trim();
    if url.is_empty() || !url.to_ascii_lowercase().starts_with("https://") {
        None
    } else {
        Some(url.to_string())
    }
}

/// Resolves an AMO slug or URL to a downloadable `.xpi` URL using `http_io`
/// with fail-closed proxy enforcement (never falls back to direct on proxy error).
pub fn resolve_amo_xpi_url(
    slug_or_url: &str,
    proxy: &crate::http_io::ProxySpec,
) -> Option<String> {
    let slug = match parse_amo_target(slug_or_url) {
        Ok(direct) => return direct,
        Err(s) => s,
    };
    if slug.is_empty()
        || slug == "."
        || slug == ".."
        || !slug
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'.' | b'_' | b'-'))
    {
        return None;
    }
    let api_url = format!("https://addons.mozilla.org/api/v5/addons/addon/{slug}/");
    let headers = vec![
        ("Accept".to_string(), "application/json".to_string()),
        ("User-Agent".to_string(), "DextopBrowser/1.0".to_string()),
    ];
    let resp = crate::http_io::http_request_proxied(
        "GET",
        &api_url,
        &headers,
        &[],
        proxy,
        std::time::Duration::from_secs(10),
        std::time::Duration::from_secs(10),
        4,
        true,
        512 * 1024,
    )
    .ok()?;
    if !(200..=299).contains(&resp.status) {
        return None;
    }
    let body = std::str::from_utf8(&resp.body).ok()?;
    parse_amo_api_xpi_url(body)
}

// --- FaviconLoader ---------------------------------------------------------------

fn uri_scheme_host_port(raw: &str) -> Option<(String, String, Option<i64>)> {
    if raw.chars().any(|c| c <= ' ') {
        return None;
    }
    let sep = raw.find("://")?;
    let scheme = &raw[..sep];
    if scheme.is_empty()
        || !scheme
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'+' | b'.' | b'-'))
    {
        return None;
    }
    let authority = raw[sep + 3..].split(['/', '?', '#']).next().unwrap_or("");
    let host_port = authority.rsplit('@').next().unwrap_or("");
    let parse_valid_port = |p: &str| -> Option<i64> {
        if p.is_empty() || !p.bytes().all(|b| b.is_ascii_digit()) {
            return None;
        }
        let n: i64 = p.parse().ok()?;
        if (1..=65535).contains(&n) {
            Some(n)
        } else {
            None
        }
    };
    if let Some(rest) = host_port.strip_prefix('[') {
        let close = rest.find(']')?;
        let host = &rest[..close];
        if host.is_empty()
            || !host
                .chars()
                .all(|c| c.is_ascii_hexdigit() || matches!(c, ':' | '.' | '%'))
        {
            return None;
        }
        let after = &rest[close + 1..];
        let port = if let Some(p) = after.strip_prefix(':') {
            Some(parse_valid_port(p)?)
        } else if after.is_empty() {
            None
        } else {
            return None;
        };
        return Some((scheme.to_lowercase(), host.to_lowercase(), port));
    }
    let (host, port) = match host_port.rfind(':') {
        Some(colon) => (&host_port[..colon], Some(parse_valid_port(&host_port[colon + 1..])?)),
        None => (host_port, None),
    };
    if host.is_empty()
        || !host
            .chars()
            .all(|c| c.is_ascii_alphanumeric() || matches!(c, '-' | '.'))
    {
        return None;
    }
    Some((scheme.to_lowercase(), host.to_lowercase(), port))
}

pub fn favicon_origin_key(raw_url: Option<&str>) -> Option<String> {
    let raw = raw_url?;
    if raw.trim().is_empty() {
        return None;
    }
    // Kotlin `URI()` rejects whitespace-padded input; mimic instead of trimming.
    if raw.trim() != raw {
        return None;
    }
    let (scheme, host, port) = uri_scheme_host_port(raw)?;
    if scheme != "http" && scheme != "https" {
        return None;
    }
    let formatted_host = if host.contains(':') {
        format!("[{host}]")
    } else {
        host
    };
    let port_suffix = match port {
        Some(p) if (1..=65535).contains(&p) => format!(":{p}"),
        _ => String::new(),
    };
    Some(format!("{scheme}://{formatted_host}{port_suffix}"))
}

pub fn favicon_host_of(raw_url: Option<&str>) -> Option<String> {
    let raw = raw_url?;
    if raw.trim().is_empty() {
        return None;
    }
    if raw.trim() != raw {
        return None;
    }
    uri_scheme_host_port(raw).map(|(_, host, _)| host)
}

pub const PNG_MAGIC: [u8; 8] = [0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A];
pub const PNG_IEND_CHUNK: [u8; 12] = [
    0x00, 0x00, 0x00, 0x00, 0x49, 0x45, 0x4E, 0x44, 0xAE, 0x42, 0x60, 0x82,
];

pub fn index_of_sequence(haystack: &[u8], needle: &[u8], from_index: usize) -> i64 {
    if needle.is_empty() || haystack.len().saturating_sub(from_index) < needle.len() {
        return -1;
    }
    let last_start = haystack.len() - needle.len();
    let mut i = from_index;
    while i <= last_start {
        if &haystack[i..i + needle.len()] == needle {
            return i as i64;
        }
        i += 1;
    }
    -1
}

/// Returns the PNG byte range (start, end-exclusive) embedded in [bytes],
/// mirroring `FaviconLoader.decodeEmbeddedPngFromIco`'s range selection.
pub fn embedded_png_range(bytes: &[u8]) -> Option<(usize, usize)> {
    // ICO directory branch
    if bytes.len() >= 22
        && bytes[0] == 0
        && bytes[1] == 0
        && (bytes[2] == 1 || bytes[2] == 2)
        && bytes[3] == 0
    {
        let count = ((bytes[5] as usize) << 8) | bytes[4] as usize;
        if (1..=64).contains(&count) && bytes.len() >= 6 + count * 16 {
            let mut best_offset: i64 = -1;
            let mut best_size: i64 = -1;
            for i in 0..count {
                let base = 6 + i * 16;
                let u32le = |at: usize| -> u32 {
                    (bytes[at] as u32)
                        | ((bytes[at + 1] as u32) << 8)
                        | ((bytes[at + 2] as u32) << 16)
                        | ((bytes[at + 3] as u32) << 24)
                };
                let size = u32le(base + 8) as i64;
                let offset = u32le(base + 12) as i64;
                if offset >= 0
                    && size > PNG_MAGIC.len() as i64
                    && (offset as usize)
                        .checked_add(size as usize)
                        .is_some_and(|end| end <= bytes.len())
                {
                    let start = offset as usize;
                    if bytes[start..start + PNG_MAGIC.len()] == PNG_MAGIC[..]
                        && size > best_size
                    {
                        best_size = size;
                        best_offset = offset;
                    }
                }
            }
            if best_offset >= 0 && best_size > 0 {
                let start = best_offset as usize;
                return start.checked_add(best_size as usize).map(|end| (start, end));
            }
        }
    }
    // Embedded PNG scan branch
    let start = index_of_sequence(bytes, &PNG_MAGIC, 0);
    if start < 0 {
        return None;
    }
    let start = start as usize;
    let iend = index_of_sequence(bytes, &PNG_IEND_CHUNK, start + PNG_MAGIC.len());
    let end = if iend > start as i64 {
        (iend as usize)
            .checked_add(PNG_IEND_CHUNK.len())
            .filter(|&e| e <= bytes.len())
            .unwrap_or(bytes.len())
    } else {
        bytes.len()
    };
    Some((start, end))
}

// --- DesktopFontInstaller ---------------------------------------------------------

const WINDOWS_SPECIFIC_FONTS: [&str; 3] = [
    "dextop_tahoma.ttf",
    "dextop_lucida_sans_unicode.ttf",
    "dextop_bookman.ttf",
];
const MACOS_ONLY_FONTS: [&str; 2] = ["dextop_geneva.ttf", "dextop_monaco.ttf"];

pub fn fonts_for_preset(preset: &str, available_assets: &[String]) -> Vec<String> {
    let mut excluded: Vec<&str> = Vec::new();
    match preset {
        // MACOS_EXCLUDED_FONTS == WINDOWS_SPECIFIC_FONTS
        "DESKTOP_MACOS" => excluded.extend(WINDOWS_SPECIFIC_FONTS),
        // WINDOWS_EXCLUDED = MACOS_ONLY + helvetica
        "DESKTOP_WINDOWS_11" => {
            excluded.extend(MACOS_ONLY_FONTS);
            excluded.push("dextop_helvetica.ttf");
        }
        // LINUX_EXCLUDED = MACOS_ONLY + tahoma + lucida
        _ => {
            excluded.extend(MACOS_ONLY_FONTS);
            excluded.push("dextop_tahoma.ttf");
            excluded.push("dextop_lucida_sans_unicode.ttf");
        }
    }
    let mut out: Vec<String> = available_assets
        .iter()
        .filter(|a| !excluded.contains(&a.as_str()))
        .cloned()
        .collect();
    out.sort();
    out
}

/// Returns (path, isRelative) candidates per INI section, in order.
pub fn profiles_ini_candidates(ini_text: &str) -> Vec<(String, bool)> {
    let mut out: Vec<(String, bool)> = Vec::new();
    let mut current_path: Option<String> = None;
    let mut current_relative = true;
    let mut flush = |path: &Option<String>, rel: bool, out: &mut Vec<(String, bool)>| {
        let raw = path.as_deref().unwrap_or("").trim();
        if !raw.is_empty() {
            out.push((raw.to_string(), rel));
        }
    };
    for raw_line in ini_text.lines() {
        let line = raw_line.trim();
        if line.is_empty() || line.starts_with(';') || line.starts_with('#') {
            continue;
        }
        if line.starts_with('[') && line.ends_with(']') {
            flush(&current_path, current_relative, &mut out);
            current_path = None;
            current_relative = true;
            continue;
        }
        let Some(eq) = line.find('=') else {
            continue;
        };
        if eq == 0 {
            continue;
        }
        let key = line[..eq].trim();
        let value = line[eq + 1..].trim();
        if key.eq_ignore_ascii_case("Path") {
            current_path = Some(value.to_string());
        } else if key.eq_ignore_ascii_case("IsRelative") {
            current_relative = value != "0";
        }
    }
    flush(&current_path, current_relative, &mut out);
    out
}

// --- FilterListRepository refresh decision -----------------------------------------
// Items are (enabled, downloaded, lastUpdatedMs).

pub fn refresh_due(
    items: &[(bool, bool, i64)],
    force: bool,
    interval_ms: i64,
    now_ms: i64,
) -> (bool, Vec<usize>) {
    if !force && interval_ms == i64::MAX {
        return (true, Vec::new());
    }
    let due = items
        .iter()
        .enumerate()
        .filter(|(_, (enabled, downloaded, last_updated))| {
            *enabled && (force || !downloaded || now_ms.saturating_sub(*last_updated) >= interval_ms)
        })
        .map(|(i, _)| i)
        .collect();
    (false, due)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn profile_filter_and_normalize() {
        let items = [
            ("US Work", "", "Windows 11", "RTX 3060 (D3D11)", "1.2.3.4", "", "US", ""),
            ("Personal", "notes", "macOS", "Apple M2", "", "", "", ""),
        ];
        assert_eq!(filter_profile_indices(&items, "  "), vec![0, 1]);
        assert_eq!(filter_profile_indices(&items, "windows"), vec![0]);
        assert_eq!(filter_profile_indices(&items, "M2"), vec![1]);
        let n = normalize_profile_decision("", "  ", 2, None, "america/new_york", "en_us", "bad");
        assert_eq!(n.name, "Profile 3");
        assert_eq!(n.timezone, "America/New_York");
        assert_eq!(n.locale, "en-US");
        assert!(!n.seed_valid);
        assert_eq!(n.context_id, Some("dextop_profile_".to_string()));
        let d = normalize_profile_decision("default", "Def", 0, Some("ctx"), "UTC", "", "0123456789abcdef");
        assert_eq!(d.context_id, None);
    }

    #[test]
    fn restart_and_upsert() {
        assert!(requires_restart_for_coherence("UTC", "America/New_York", "DEVICE_DEX", "DEVICE_DEX"));
        assert!(!requires_restart_for_coherence("america/new_york", "America/New_York", "FHD_1080P", "FHD_1080P"));
        let existing = [("SOCKS5", "Proxy.Example.com", 1080, "alice")];
        let labels = ["Old label"];
        let (idx, label) = saved_proxy_upsert_decision(&existing, "SOCKS5", "proxy.example.com", 1080, "alice", "  ", &labels);
        assert_eq!(idx, 0);
        assert_eq!(label, "Old label");
        let (idx2, label2) = saved_proxy_upsert_decision(&existing, "HTTP", "h", 80, "", " New ", &labels);
        assert_eq!(idx2, -1);
        assert_eq!(label2, "New");
    }

    #[test]
    fn migration_heal_bookmarks() {
        assert_eq!(resolve_desktop_mode_migration(Some("MOBILE"), false), "MOBILE");
        assert_eq!(resolve_desktop_mode_migration(Some("AUTO_DEX"), false), "ALWAYS_DESKTOP");
        assert_eq!(resolve_desktop_mode_migration(Some("AUTO_DEX"), true), "AUTO_DEX");
        assert_eq!(resolve_desktop_mode_migration(None, true), "ALWAYS_DESKTOP");
        assert_eq!(resolve_desktop_mode_migration(Some("bogus"), true), "ALWAYS_DESKTOP");
        assert!(!resolve_update_heal_needed(None, 5));
        assert!(resolve_update_heal_needed(Some(4), 5));
        assert!(!resolve_update_heal_needed(Some(5), 5));
        let urls = vec!["https://a.com".to_string()];
        assert_eq!(bookmark_action(&urls, "about:blank"), BookmarkAction::Ignore);
        assert_eq!(bookmark_action(&urls, "HTTPS://A.COM"), BookmarkAction::Remove(0));
        assert_eq!(bookmark_action(&urls, "https://b.com"), BookmarkAction::Add);
        assert!(url_in_list(&urls, Some("https://A.com")));
        assert!(!url_in_list(&urls, None));
    }

    #[test]
    fn netscape_export() {
        let out = export_bookmarks_netscape(&[
            ("https://a.com/?x=1&y=2", "A&B <x>", 1_700_000_000_123),
            ("https://b.com", "", 500),
        ]);
        assert!(out.starts_with("<!DOCTYPE NETSCAPE-Bookmark-file-1>\n"));
        assert!(out.contains("HREF=\"https://a.com/?x=1&amp;y=2\" ADD_DATE=\"1700000000\""));
        assert!(out.contains(">A&amp;B &lt;x&gt;</A>"));
        assert!(out.contains(">https://b.com</A>"));
        assert!(out.ends_with("</DL><p>\n"));
    }

    #[test]
    fn extension_and_favicon() {
        assert!(is_xpi_download("https://x.com/a.XPI?dl=1", None));
        assert!(is_xpi_download("https://x.com/a", Some("Application/X-XPInstall")));
        assert!(!is_xpi_download("https://x.com/a.zip", None));
        assert_eq!(
            resolve_extension_page_uri(Some("popup.html"), Some("moz-extension://abc")),
            Some("moz-extension://abc/popup.html".to_string())
        );
        assert_eq!(
            resolve_extension_page_uri(Some("/abs.html"), Some("moz-extension://abc/")),
            Some("moz-extension://abc/abs.html".to_string())
        );
        assert_eq!(resolve_extension_page_uri(None, Some("x")), None);
        assert_eq!(
            favicon_origin_key(Some("HTTPS://Example.COM:8443/path")),
            Some("https://example.com:8443".to_string())
        );
        assert_eq!(favicon_origin_key(Some("ftp://x.com")), None);
        assert_eq!(favicon_host_of(Some("https://Sub.Example.com/a")), Some("sub.example.com".to_string()));
        // ICO range selection
        let mut ico = vec![0u8, 0, 1, 0, 1, 0];
        // entry: width,height,colors,reserved,planes(2),bpp(2),size(4),offset(4)
        ico.extend_from_slice(&[0, 0, 0, 0, 1, 0, 24, 0]);
        ico.extend_from_slice(&16u32.to_le_bytes()); // size
        ico.extend_from_slice(&22u32.to_le_bytes()); // offset
        ico.extend_from_slice(&PNG_MAGIC);
        ico.extend_from_slice(&[1, 2, 3, 4, 5, 6, 7, 8]);
        assert_eq!(embedded_png_range(&ico), Some((22, 38)));
        // raw embedded png without IEND -> to EOF
        let mut raw = vec![9u8, 9];
        raw.extend_from_slice(&PNG_MAGIC);
        raw.extend_from_slice(&[1, 2]);
        assert_eq!(embedded_png_range(&raw), Some((2, raw.len())));
    }

    #[test]
    fn fonts_ini_and_refresh() {
        let assets = vec![
            "dextop_geneva.ttf".to_string(),
            "dextop_arial.ttf".to_string(),
            "dextop_tahoma.ttf".to_string(),
        ];
        assert_eq!(
            fonts_for_preset("DESKTOP_WINDOWS_11", &assets),
            vec!["dextop_arial.ttf".to_string(), "dextop_tahoma.ttf".to_string()]
        );
        assert_eq!(
            fonts_for_preset("DESKTOP_LINUX_X64", &assets),
            vec!["dextop_arial.ttf".to_string()]
        );
        let ini = "[Profile0]\nName=x\nIsRelative=1\nPath=abc.default\n\n[Profile1]\nIsRelative=0\nPath=/abs/path\n";
        assert_eq!(
            profiles_ini_candidates(ini),
            vec![
                ("abc.default".to_string(), true),
                ("/abs/path".to_string(), false)
            ]
        );
        let items = [(true, false, 0), (true, true, 100), (false, false, 0)];
        let (manual, due) = refresh_due(&items, false, i64::MAX, 1000);
        assert!(manual && due.is_empty());
        let (_, due) = refresh_due(&items, false, 500, 1000);
        assert_eq!(due, vec![0, 1]);
        let (_, due) = refresh_due(&items, true, 500, 1000);
        assert_eq!(due, vec![0, 1]);
    }

    #[test]
    fn import_bookmarks_parses_escapes_dedups_and_filters() {
        let html = r#"
        <!DOCTYPE NETSCAPE-Bookmark-file-1>
        <DL><p>
          <DT><A HREF="https://example.com/?a=1&amp;b=2" ADD_DATE="1700000000">Example &amp; Co</A>
          <DT><A HREF="https://EXAMPLE.com/?a=1&amp;b=2">Duplicate</A>
          <DT><A HREF="javascript:alert(1)">Bad JS</A>
          <DT><A HREF="http://docs.rs/tokio" ADD_DATE="1700000100">Tokio</A>
        </DL><p>
        "#;
        let parsed = import_bookmarks_netscape(html, 50);
        assert_eq!(parsed.len(), 2);
        assert_eq!(parsed[0].0, "https://example.com/?a=1&b=2");
        assert_eq!(parsed[0].1, "Example & Co");
        assert_eq!(parsed[0].2, 1_700_000_000_000);
        assert_eq!(parsed[1].0, "http://docs.rs/tokio");
    }

    #[test]
    fn import_bookmarks_handles_unclosed_tags_and_single_quotes() {
        let html = r#"
          <a href='https://first.example'>First unclosed
          <a	HREF="https://second.example">Second &AMP; Final</A>
          <a href="https://third.example/">Unclosed trailing
        "#;
        let parsed = import_bookmarks_netscape(html, 50);
        assert_eq!(parsed.len(), 3);
        assert_eq!(parsed[0].0, "https://first.example");
        assert_eq!(parsed[1].0, "https://second.example");
        assert_eq!(parsed[1].1, "Second & Final");
        assert_eq!(parsed[2].0, "https://third.example/");
    }

    #[test]
    fn bookmark_action_normalizes_trailing_slash_and_whitespace() {
        let urls = vec!["https://duckduckgo.com/".to_string()];
        assert_eq!(
            bookmark_action(&urls, "  https://duckduckgo.com "),
            BookmarkAction::Remove(0)
        );
        assert_eq!(
            bookmark_action(&urls, "ABOUT:blank"),
            BookmarkAction::Ignore
        );
    }

    #[test]
    fn amo_slug_and_api_extraction() {
        assert_eq!(
            extract_amo_slug("https://addons.mozilla.org/en-US/firefox/addon/ublock-origin/?utm_source=x"),
            Some("ublock-origin".to_string())
        );
        assert_eq!(
            extract_amo_slug("https://addons.mozilla.org/firefox/addon/darkreader/"),
            Some("darkreader".to_string())
        );
        assert_eq!(
            parse_amo_target("https://example.com/test.xpi?v=1"),
            Ok(Some("https://example.com/test.xpi?v=1".to_string()))
        );
        assert_eq!(
            parse_amo_target("ublock-origin"),
            Err("ublock-origin".to_string())
        );
        assert_eq!(
            parse_amo_api_xpi_url(r#"{"current_version":{"file":{"url":"https://addons.mozilla.org/dl/ublock.xpi"}}}"#),
            Some("https://addons.mozilla.org/dl/ublock.xpi".to_string())
        );
    }

    #[test]
    fn import_bookmarks_merge_dedups_and_fills_host_title() {
        let html = r#"
          <A HREF="https://dup.example/">Dup</A>
          <A HREF="https://new.example/path"></A>
        "#;
        let existing = vec!["https://dup.example".to_string()];
        let merged = import_bookmarks_merge(html, &existing, 50, 5000, 12345);
        assert_eq!(merged.len(), 1);
        assert_eq!(merged[0].0, "https://new.example/path");
        assert_eq!(merged[0].1, "new.example");
        assert_eq!(merged[0].2, 12345);
    }

    #[test]
    fn saved_proxy_upsert_batch_collapses_duplicates() {
        let existing = vec![(
            "SOCKS5".to_string(),
            "1.2.3.4".to_string(),
            1080,
            "".to_string(),
            "Home".to_string(),
        )];
        let incoming = vec![
            ("SOCKS5".to_string(), "1.2.3.4".to_string(), 1080, "".to_string(), "".to_string()),
            ("HTTP".to_string(), "5.6.7.8".to_string(), 8080, "".to_string(), "Work".to_string()),
            ("HTTP".to_string(), "5.6.7.8".to_string(), 8080, "".to_string(), "".to_string()),
        ];
        let res = saved_proxy_upsert_batch(&existing, &incoming);
        assert_eq!(res.len(), 3);
        assert_eq!(res[0], (0, "Home".to_string()));
        assert_eq!(res[1], (-1, "Work".to_string()));
        assert_eq!(res[2], (0, "Work".to_string()));
    }

    #[test]
    fn extract_amo_slug_requires_real_host() {
        assert_eq!(
            extract_amo_slug("https://addons.mozilla.org/en-US/firefox/addon/ublock-origin/").as_deref(),
            Some("ublock-origin")
        );
        assert_eq!(
            extract_amo_slug("https://evil.com/addons.mozilla.org/firefox/addon/fake"),
            None
        );
        assert_eq!(
            extract_amo_slug("ftp://addons.mozilla.org/firefox/addon/fake"),
            None
        );
    }
}
