//! Port of the pure companion logic of Kotlin `TabManager`: hibernation
//! victim ordering, bulk-close targets, pin/reorder grouping, tab-search
//! filtering, desktop auto-sync, crash-recovery circuit breaker, popup
//! burst guards, viewport-mode naming, and the load-error HTML page.
//!
//! The `TabManager` class itself (GeckoSession lifecycles, delegates,
//! persistence) stays in the Kotlin shell; these stateless decisions are
//! the testable core the Kotlin tests exercise through the facades.
//! GeckoView numeric constants (WebRequestError, ContentBlocking,
//! viewport modes) stay single-sourced in Kotlin: Rust receives symbolic
//! kinds or the constant values as arguments.

use rustc_hash::{FxHashMap, FxHashSet};

#[derive(Debug, Clone)]
pub struct HibernateCandidate {
    pub id: String,
    pub is_active: bool,
    pub is_pinned: bool,
    pub is_loading: bool,
    pub is_media_playing: bool,
    pub last_active_at_ms: i64,
}

/// LRU-ordered hibernation victims: excludes active/pinned/loading tabs (and
/// media-playing tabs unless [include_media]), oldest lastActiveAtMs first.
pub fn order_hibernate_victims(candidates: &[HibernateCandidate], include_media: bool) -> Vec<String> {
    order_hibernate_victims_with_grace(candidates, include_media, 0, 0)
}

/// LRU-ordered hibernation victims with an optional recency grace window:
/// tabs interacted with within the last `grace_ms` milliseconds are spared
/// so switching back to a tab you just used never reloads it.
pub fn order_hibernate_victims_with_grace(
    candidates: &[HibernateCandidate],
    include_media: bool,
    now_ms: i64,
    grace_ms: i64,
) -> Vec<String> {
    let mut eligible: Vec<&HibernateCandidate> = candidates
        .iter()
        .filter(|c| {
            if c.is_active || c.is_pinned || c.is_loading || (!include_media && c.is_media_playing) {
                return false;
            }
            if grace_ms > 0 && now_ms > 0 && c.last_active_at_ms > 0 {
                if now_ms.saturating_sub(c.last_active_at_ms) < grace_ms {
                    return false;
                }
            }
            true
        })
        .collect();
    eligible.sort_by_key(|c| c.last_active_at_ms);
    eligible.iter().map(|c| c.id.clone()).collect()
}

/// RAM-tiered live-tab limits so 8-16 GB Samsung DeX devices keep many tabs
/// live while low-RAM phones still shed pressure gracefully.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct AdaptiveMemoryCaps {
    pub max_live_sessions: i64,
    pub moderate_keep_recent: i64,
    pub critical_keep_recent: i64,
    pub moderate_grace_ms: i64,
    pub trim_cooldown_ms: i64,
}

pub fn compute_adaptive_caps(total_mem_mb: i64) -> AdaptiveMemoryCaps {
    if total_mem_mb >= 11_000 {
        // 12-16 GB flagships / DeX
        AdaptiveMemoryCaps {
            max_live_sessions: 16,
            moderate_keep_recent: 8,
            critical_keep_recent: 3,
            moderate_grace_ms: 4 * 60 * 1000,
            trim_cooldown_ms: 25_000,
        }
    } else if total_mem_mb >= 7_000 {
        // 8 GB phones / tablets
        AdaptiveMemoryCaps {
            max_live_sessions: 12,
            moderate_keep_recent: 6,
            critical_keep_recent: 2,
            moderate_grace_ms: 3 * 60 * 1000,
            trim_cooldown_ms: 25_000,
        }
    } else if total_mem_mb >= 5_000 {
        // 6 GB devices
        AdaptiveMemoryCaps {
            max_live_sessions: 8,
            moderate_keep_recent: 4,
            critical_keep_recent: 2,
            moderate_grace_ms: 2 * 60 * 1000,
            trim_cooldown_ms: 20_000,
        }
    } else {
        // <= 4 GB devices
        AdaptiveMemoryCaps {
            max_live_sessions: 5,
            moderate_keep_recent: 3,
            critical_keep_recent: 1,
            moderate_grace_ms: 90 * 1000,
            trim_cooldown_ms: 15_000,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct TrimDecision {
    pub should_hibernate: bool,
    pub keep_most_recent: i64,
    pub grace_ms: i64,
    pub clear_favicon_cache: bool,
}

/// Decides what (if anything) to hibernate on Android `onTrimMemory(level)`.
/// Android `ComponentCallbacks2` constants:
/// - `TRIM_MEMORY_RUNNING_MODERATE` = 5
/// - `TRIM_MEMORY_RUNNING_LOW`      = 10
/// - `TRIM_MEMORY_RUNNING_CRITICAL` = 15
/// - `TRIM_MEMORY_UI_HIDDEN`        = 20  (NOT memory pressure — just app switch!)
/// - `TRIM_MEMORY_BACKGROUND`       = 40  (routine backgrounding)
/// - `TRIM_MEMORY_MODERATE`         = 60
/// - `TRIM_MEMORY_COMPLETE`         = 80
pub fn decide_trim_action(
    level: i64,
    total_mem_mb: i64,
    avail_mem_mb: i64,
    low_memory: bool,
    ms_since_last_trim: i64,
) -> TrimDecision {
    let caps = compute_adaptive_caps(total_mem_mb);
    let noop = TrimDecision {
        should_hibernate: false,
        keep_most_recent: caps.max_live_sessions,
        grace_ms: 0,
        clear_favicon_cache: false,
    };

    // Routine app switch / alt-tab / picker open: NEVER kill tabs!
    if level == 20 && !low_memory {
        return noop;
    }

    let avail_ratio = if total_mem_mb > 0 {
        avail_mem_mb as f64 / total_mem_mb as f64
    } else {
        0.5
    };

    // Real critical pressure (or system lowMemory flag).
    if low_memory || level == 15 || level >= 80 {
        // Still keep a handful of recent tabs unless truly close to OOM (< 256 MB).
        let keep = if avail_mem_mb > 0 && avail_mem_mb < 256 {
            0
        } else {
            caps.critical_keep_recent
        };
        return TrimDecision {
            should_hibernate: true,
            keep_most_recent: keep,
            grace_ms: 0,
            clear_favicon_cache: true,
        };
    }

    // Cooldown prevents thrashing on rapid app switches.
    if ms_since_last_trim >= 0 && ms_since_last_trim < caps.trim_cooldown_ms {
        return noop;
    }

    // Moderate pressure: RUNNING_LOW (10) or MODERATE (60) — only trim when
    // available RAM is genuinely tight (< 25% of total or < 1024 MB).
    if level == 10 || level == 60 {
        let tight = avail_mem_mb > 0 && (avail_mem_mb < 1024 || avail_ratio < 0.25);
        if tight {
            return TrimDecision {
                should_hibernate: true,
                keep_most_recent: caps.moderate_keep_recent,
                grace_ms: caps.moderate_grace_ms,
                clear_favicon_cache: false,
            };
        }
        return noop;
    }

    // Routine TRIM_MEMORY_BACKGROUND (40): only act if RAM is actually scarce (< 20%).
    if level == 40 && avail_mem_mb > 0 && (avail_mem_mb < 768 || avail_ratio < 0.20) {
        return TrimDecision {
            should_hibernate: true,
            keep_most_recent: caps.moderate_keep_recent,
            grace_ms: caps.moderate_grace_ms,
            clear_favicon_cache: false,
        };
    }

    noop
}

/// Indices closed by a bulk-close: unpinned items left/right of (or other
/// than) the anchor. Out-of-range anchors close nothing.
pub fn bulk_close_indices(pinned: &[bool], anchor_idx: i64, direction: &str) -> Vec<usize> {
    if anchor_idx < 0 || anchor_idx as usize >= pinned.len() {
        return Vec::new();
    }
    let anchor = anchor_idx as usize;
    pinned
        .iter()
        .enumerate()
        .filter(|(index, &is_pinned)| {
            if is_pinned {
                return false;
            }
            match direction {
                "LEFT" => *index < anchor,
                "RIGHT" => *index > anchor,
                _ => *index != anchor, // OTHERS
            }
        })
        .map(|(index, _)| index)
        .collect()
}

/// Partitions remaining (non-toggled) positions into pinned-first groups,
/// preserving relative order inside each group. The caller inserts the
/// toggled item between the two groups, mirroring the Kotlin original.
pub fn partition_after_pin_toggle(pinned_remaining: &[bool]) -> (Vec<usize>, Vec<usize>) {
    let mut pinned = Vec::new();
    let mut unpinned = Vec::new();
    for (i, &is_pinned) in pinned_remaining.iter().enumerate() {
        if is_pinned {
            pinned.push(i);
        } else {
            unpinned.push(i);
        }
    }
    (pinned, unpinned)
}

/// Applies a drag order (`ordered_ids`) to `ids`, then groups pinned first.
/// Unknown ids are ignored, duplicates apply once, unmentioned tabs keep
/// their relative order at the end (then pin-grouped). Returns positions.
pub fn reorder_by_ids(ids: &[String], pinned: &[bool], ordered_ids: &[String]) -> Vec<usize> {
    let len = ids.len().min(pinned.len());
    let mut by_id: FxHashMap<&str, usize> =
        FxHashMap::with_capacity_and_hasher(len, Default::default());
    for (i, id) in ids.iter().take(len).enumerate() {
        by_id.insert(id.as_str(), i); // last wins, like Kotlin associateBy
    }
    let mut seen: FxHashSet<&str> =
        FxHashSet::with_capacity_and_hasher(len, Default::default());
    let mut pinned_out: Vec<usize> = Vec::new();
    let mut unpinned_out: Vec<usize> = Vec::with_capacity(len);
    for wanted in ordered_ids {
        if let Some(&pos) = by_id.get(wanted.as_str()) {
            if seen.insert(wanted.as_str()) {
                if pinned[pos] {
                    pinned_out.push(pos);
                } else {
                    unpinned_out.push(pos);
                }
            }
        }
    }
    for (i, id) in ids.iter().take(len).enumerate() {
        if !seen.contains(id.as_str()) {
            if pinned[i] {
                pinned_out.push(i);
            } else {
                unpinned_out.push(i);
            }
        }
    }
    pinned_out.extend(unpinned_out);
    pinned_out
}

fn contains_ignore_case(haystack: &str, needle_lower: &str) -> bool {
    if haystack.is_ascii() && needle_lower.is_ascii() {
        let h = haystack.as_bytes();
        let n = needle_lower.as_bytes();
        if n.is_empty() {
            return true;
        }
        return h
            .windows(n.len())
            .any(|w| w.iter().zip(n).all(|(a, b)| a.to_ascii_lowercase() == *b));
    }
    haystack.to_lowercase().contains(needle_lower)
}

/// Indices of tabs whose title or URL contains the query (case-insensitive).
/// Blank queries match everything.
pub fn filter_tab_indices(titles: &[String], urls: &[String], query: &str) -> Vec<usize> {
    let clean = query.trim();
    if clean.is_empty() {
        return (0..titles.len().min(urls.len())).collect();
    }
    let needle = clean.to_lowercase();
    titles
        .iter()
        .zip(urls.iter())
        .enumerate()
        .filter(|(_, (title, url))| {
            contains_ignore_case(title, &needle) || contains_ignore_case(url, &needle)
        })
        .map(|(i, _)| i)
        .collect()
}

/// Computes fuzzy subsequence/prefix/substring ranking for the Command Palette.
/// Returns indices sorted by descending score (deterministic tie-break by input order).
pub fn score_command_palette_entries(
    titles: &[String],
    subtitles: &[String],
    query: &str,
    max_results: usize,
) -> Vec<usize> {
    let n = titles.len().min(subtitles.len());
    if n == 0 || max_results == 0 {
        return Vec::new();
    }
    let clean = query.trim().to_lowercase();
    if clean.is_empty() {
        return (0..n).take(max_results).collect();
    }
    let tokens: Vec<&str> = clean.split_whitespace().filter(|t| !t.is_empty()).collect();
    if tokens.is_empty() {
        return (0..n).take(max_results).collect();
    }

    let subseq_score = |haystack: &str, needle: &str| -> Option<i64> {
        if needle.is_empty() {
            return Some(0);
        }
        if haystack.starts_with(needle) {
            return Some(120 - (haystack.len() as i64).min(40));
        }
        if let Some(pos) = haystack.find(needle) {
            let word_bonus = if pos == 0 || !haystack.as_bytes()[pos - 1].is_ascii_alphanumeric() {
                30
            } else {
                0
            };
            return Some(80 + word_bonus - (pos as i64).min(30));
        }
        let mut h_chars = haystack.char_indices();
        let mut first_pos: Option<usize> = None;
        let mut prev_pos: Option<usize> = None;
        let mut streak: i64 = 0;
        let mut bonus: i64 = 0;
        for nc in needle.chars() {
            let mut matched = None;
            for (pos, hc) in h_chars.by_ref() {
                if hc == nc {
                    matched = Some(pos);
                    break;
                }
            }
            let pos = matched?;
            if first_pos.is_none() {
                first_pos = Some(pos);
            }
            if let Some(p) = prev_pos {
                if pos == p + 1 {
                    streak += 1;
                    bonus += streak * 4;
                } else {
                    streak = 0;
                }
            }
            prev_pos = Some(pos);
        }
        let span = prev_pos.unwrap_or(0).saturating_sub(first_pos.unwrap_or(0)) as i64;
        Some((45 + bonus - span.min(35)).max(1))
    };

    let mut scored: Vec<(i64, usize)> = Vec::new();
    for i in 0..n {
        let t = titles[i].to_lowercase();
        let s = subtitles[i].to_lowercase();
        let mut total: i64 = 0;
        let mut all_match = true;
        for tok in &tokens {
            let ts = subseq_score(&t, tok).map(|v| v * 2);
            let ss = subseq_score(&s, tok);
            match (ts, ss) {
                (Some(a), Some(b)) => total += a.max(b) + (a.min(b) / 4),
                (Some(a), None) => total += a,
                (None, Some(b)) => total += b,
                (None, None) => {
                    all_match = false;
                    break;
                }
            }
        }
        if all_match {
            scored.push((total, i));
        }
    }
    scored.sort_by(|a, b| b.0.cmp(&a.0).then_with(|| a.1.cmp(&b.1)));
    scored.into_iter().take(max_results).map(|(_, i)| i).collect()
}

/// Computes visual tree indentation depth for opt-in Tab "Trails".
/// Strictly cycle-safe and capped at `max_depth`.
pub fn compute_tab_trail_depths(
    ids: &[String],
    opener_ids: &[Option<String>],
    max_depth: usize,
) -> Vec<usize> {
    let n = ids.len().min(opener_ids.len());
    if n == 0 || max_depth == 0 {
        return vec![0; n];
    }
    let mut index_by_id = std::collections::HashMap::with_capacity(n);
    for (idx, id) in ids.iter().take(n).enumerate() {
        index_by_id.insert(id.as_str(), idx);
    }
    let mut out = vec![0usize; n];
    for i in 0..n {
        let mut depth = 0usize;
        let mut cur = i;
        let mut seen = vec![i];
        while depth < max_depth {
            let parent_id = match opener_ids[cur].as_deref() {
                Some(p) if !p.is_empty() => p,
                _ => break,
            };
            let parent_idx = match index_by_id.get(parent_id) {
                Some(&p) if p != cur => p,
                _ => break,
            };
            if seen.contains(&parent_idx) {
                break;
            }
            seen.push(parent_idx);
            depth += 1;
            cur = parent_idx;
        }
        out[i] = depth;
    }
    out
}

pub fn should_auto_sync_tab(has_manual_override: bool, tab_desktop_mode: bool, target_desktop_mode: bool) -> bool {
    !has_manual_override && tab_desktop_mode != target_desktop_mode
}

pub fn should_auto_recover_crash(
    previous_crash_count_in_window: i64,
    elapsed_since_last_crash_ms: i64,
    crash_window_ms: i64,
) -> bool {
    elapsed_since_last_crash_ms > crash_window_ms || previous_crash_count_in_window < 1
}

pub fn should_throttle_popup_burst(
    recent_timestamps_ms: &[i64],
    now_ms: i64,
    window_ms: i64,
    max_popups_in_window: i64,
) -> bool {
    recent_timestamps_ms
        .iter()
        .filter(|&&ts| (0..=window_ms).contains(&now_ms.saturating_sub(ts)))
        .count() as i64
        >= max_popups_in_window
}

/// Popup-burst decision for `onNewSession`. Google sign-in popups
/// (accounts.google.*) are exempt — see `adblock::is_google_sign_in_host`.
pub fn should_throttle_new_session_popup(
    uri: Option<&str>,
    recent_timestamps_ms: &[i64],
    now_ms: i64,
) -> bool {
    !crate::adblock::is_google_sign_in_host(uri)
        && should_throttle_popup_burst(recent_timestamps_ms, now_ms, 3_000, 2)
}

pub fn viewport_mode_name(desktop_mode: bool) -> &'static str {
    if desktop_mode {
        "desktop"
    } else {
        "mobile"
    }
}

/// Single source of truth for resolving whether a tab should render in Desktop
/// or Mobile mode, keeping Samsung DeX and phone choices strictly isolated so
/// unchecking Desktop on a phone can NEVER force a DeX monitor into mobile view
/// after a force-close or update (and vice-versa).
pub fn resolve_effective_desktop_mode(
    preference: &str,
    is_desktop_env: bool,
    scoped_choice: Option<bool>,
    record_is_desktop: Option<bool>,
) -> bool {
    resolve_effective_desktop_mode_with_site(
        preference,
        is_desktop_env,
        scoped_choice,
        record_is_desktop,
        None,
    )
}

/// Same as [resolve_effective_desktop_mode] with an optional per-site override
/// that takes highest precedence over both environment-scoped and global choices.
pub fn resolve_effective_desktop_mode_with_site(
    preference: &str,
    is_desktop_env: bool,
    scoped_choice: Option<bool>,
    _record_is_desktop: Option<bool>,
    site_override: Option<bool>,
) -> bool {
    if let Some(site) = site_override {
        return site;
    }
    if let Some(choice) = scoped_choice {
        return choice;
    }
    match preference {
        "ALWAYS_DESKTOP" => true,
        "MOBILE" => false,
        // AUTO_DEX: always honor the live environment (DeX monitor => desktop,
        // portrait phone => mobile) rather than a stale saved record from before
        // docking/undocking or updating.
        _ => is_desktop_env,
    }
}

/// Gecko ContentBlocking policy resolution. GeckoView constant values are
/// passed in by the Kotlin facade (single source of truth in GeckoView);
/// the combination logic — including the deliberate exclusion of the
/// CONTENT category that breaks script/font CDNs in standalone GeckoView —
/// lives here.
#[derive(Debug, Clone, PartialEq)]
pub struct ContentBlockingSpec {
    pub anti_tracking: i64,
    pub etp_level: i64,
    pub etp_category: i64,
    pub strict_social_tracking_protection: bool,
    pub cookie_purging: bool,
    pub query_parameter_stripping_enabled: bool,
}

#[derive(Debug, Clone, Copy)]
pub struct ContentBlockingConstants {
    pub at_default: i64,
    pub at_strict: i64,
    pub at_content: i64,
    pub at_stp: i64,
    pub at_fingerprinting: i64,
    pub etp_strict: i64,
    pub etp_default: i64,
    pub cat_custom: i64,
    pub cat_standard: i64,
}

pub fn resolve_content_blocking_spec(
    strict_etp: bool,
    fingerprinting_off: bool,
    c: &ContentBlockingConstants,
) -> ContentBlockingSpec {
    let strict_anti_tracking = (c.at_strict & !c.at_content) | c.at_stp;
    let base_anti_tracking = if strict_etp { strict_anti_tracking } else { c.at_default };
    let anti_tracking = if fingerprinting_off {
        base_anti_tracking & !c.at_fingerprinting
    } else {
        base_anti_tracking | c.at_fingerprinting
    };
    ContentBlockingSpec {
        anti_tracking,
        etp_level: if strict_etp { c.etp_strict } else { c.etp_default },
        etp_category: if strict_etp { c.cat_custom } else { c.cat_standard },
        strict_social_tracking_protection: strict_etp,
        cookie_purging: strict_etp,
        query_parameter_stripping_enabled: strict_etp,
    }
}

pub const LOAD_RETRY_DELAY_MS: i64 = 2_000;
pub const MAX_LOAD_RETRY: i64 = 2;

pub fn escape_html(raw: &str) -> String {
    let mut out = String::with_capacity(raw.len());
    for ch in raw.chars() {
        match ch {
            '&' => out.push_str("&amp;"),
            '<' => out.push_str("&lt;"),
            '>' => out.push_str("&gt;"),
            '"' => out.push_str("&quot;"),
            '\'' => out.push_str("&#39;"),
            other => out.push(other),
        }
    }
    out
}

/// Builds the GeckoView load-error page. [kind] is one of HTTPS_ONLY,
/// BAD_CERT, UNKNOWN_HOST, TIMEOUT, REFUSED, OTHER (mapped from
/// WebRequestError codes by the Kotlin facade); [category] is SECURITY,
/// NETWORK, or OTHER and only consulted for OTHER.
pub fn build_load_error_html(
    uri: Option<&str>,
    kind: &str,
    category: &str,
    error_code: i64,
    retrying: bool,
    attempt: i64,
) -> String {
    let (heading, subtitle): (&str, String) = match kind {
        "HTTPS_ONLY" => (
            "HTTPS-Only Protection Blocked This Page",
            "This site does not support an encrypted HTTPS connection, and HTTPS-Only protection is enabled for this session.".to_string(),
        ),
        "BAD_CERT" => (
            "Connection Not Trusted",
            "The security certificate for this site could not be verified. Check your network connection or device clock.".to_string(),
        ),
        "UNKNOWN_HOST" => (
            "Domain Lookup Failed",
            "Could not resolve or reach this host. Check your Wi-Fi, mobile data, VPN, or Secure DNS / OHTTP settings.".to_string(),
        ),
        "TIMEOUT" => (
            "Connection Timed Out",
            "The server took too long to respond.".to_string(),
        ),
        "REFUSED" => (
            "Connection Refused",
            "The remote server actively refused the connection.".to_string(),
        ),
        _ => match category {
            "SECURITY" => (
                "Secure Connection Error",
                format!("A security policy prevented loading this page (code {error_code})."),
            ),
            "NETWORK" => (
                "Network Error",
                format!("A network failure interrupted this page load (code {error_code})."),
            ),
            _ => (
                "Unable to Load Page",
                format!("GeckoView encountered an error loading this address (code {error_code})."),
            ),
        },
    };

    let uri_text = uri.unwrap_or("");
    let safe_uri_text = escape_html(if uri_text.trim().is_empty() {
        "unknown"
    } else {
        uri_text
    });
    let lower_uri = uri_text.to_lowercase();
    let can_retry_directly = uri.is_some()
        && (lower_uri.starts_with("http://") || lower_uri.starts_with("https://"));
    let retry_href = if can_retry_directly {
        escape_html(uri_text)
    } else {
        String::new()
    };
    let retry_button = if !retry_href.is_empty() {
        format!("<a class=\"btn\" href=\"{retry_href}\">Try Again</a>")
    } else {
        String::new()
    };
    let auto_retry_notice = if retrying && attempt <= MAX_LOAD_RETRY {
        format!(
            "<p style=\"font-size:12px;color:#2563eb;margin-top:12px;\">Retrying automatically in {}s (attempt {}/{})…</p>",
            LOAD_RETRY_DELAY_MS / 1000,
            attempt,
            MAX_LOAD_RETRY
        )
    } else {
        String::new()
    };

    format!(
        "<!DOCTYPE html>\n\
        <html>\n\
        <head>\n\
            <meta name=\"viewport\" content=\"width=device-width, initial-scale=1.0\">\n\
            <title>{heading}</title>\n\
            <style>\n\
                :root {{ color-scheme: light dark; }}\n\
                body {{\n\
                    font-family: system-ui, -apple-system, sans-serif;\n\
                    margin: 0; padding: 32px 20px;\n\
                    display: flex; justify-content: center; align-items: center; min-height: 75vh;\n\
                    background: #f3f5f8; color: #121721;\n\
                }}\n\
                .card {{\n\
                    max-width: 520px; width: 100%; background: #fff;\n\
                    border-radius: 14px; padding: 24px; box-shadow: 0 6px 24px rgba(0,0,0,0.08);\n\
                }}\n\
                h1 {{ font-size: 20px; margin: 0 0 10px 0; }}\n\
                p {{ font-size: 14px; line-height: 1.5; color: #566074; margin: 0 0 14px 0; }}\n\
                .url {{ font-family: monospace; font-size: 12px; word-break: break-all; background: #e7ebf1; padding: 8px 10px; border-radius: 8px; margin-bottom: 18px; }}\n\
                .btn {{\n\
                    display: inline-block; background: #2563eb; color: #fff; text-decoration: none;\n\
                    padding: 10px 18px; border-radius: 8px; font-weight: 600; font-size: 14px;\n\
                }}\n\
                @media (prefers-color-scheme: dark) {{\n\
                    body {{ background: #11161f; color: #eef2f7; }}\n\
                    .card {{ background: #1a2230; }}\n\
                    p {{ color: #a7b3c6; }}\n\
                    .url {{ background: #252f42; color: #cfd8e3; }}\n\
                }}\n\
            </style>\n\
        </head>\n\
        <body>\n\
            <div class=\"card\">\n\
                <h1>{heading}</h1>\n\
                <p>{subtitle}</p>\n\
                <div class=\"url\">{safe_uri_text}</div>\n\
                {auto_retry_notice}\n\
                {retry_button}\n\
            </div>\n\
        </body>\n\
        </html>"
    )
}

#[cfg(test)]
mod tests {
    use super::*;

    fn cand(id: &str, last: i64, active: bool, pinned: bool, loading: bool, media: bool) -> HibernateCandidate {
        HibernateCandidate {
            id: id.to_string(),
            is_active: active,
            is_pinned: pinned,
            is_loading: loading,
            is_media_playing: media,
            last_active_at_ms: last,
        }
    }

    // Ported from HibernateSelectionTest.kt
    #[test]
    fn hibernate_excludes_active_pinned_loading_media() {
        let candidates = vec![
            cand("active", 100, true, false, false, false),
            cand("pinned", 90, false, true, false, false),
            cand("loading", 80, false, false, true, false),
            cand("media", 70, false, false, false, true),
            cand("plain", 60, false, false, false, false),
        ];
        assert_eq!(order_hibernate_victims(&candidates, false), vec!["plain"]);
    }

    #[test]
    fn hibernate_include_media_and_lru() {
        let candidates = vec![
            cand("media", 70, false, false, false, true),
            cand("pinned-media", 60, false, true, false, true),
            cand("plain", 50, false, false, false, false),
        ];
        assert_eq!(order_hibernate_victims(&candidates, true), vec!["plain", "media"]);

        let lru = vec![
            cand("newest", 300, false, false, false, false),
            cand("oldest", 100, false, false, false, false),
            cand("middle", 200, false, false, false, false),
            cand("never-active", 0, false, false, false, false),
        ];
        assert_eq!(
            order_hibernate_victims(&lru, false),
            vec!["never-active", "oldest", "middle", "newest"]
        );
        assert!(order_hibernate_victims(&[], true).is_empty());
    }

    #[test]
    fn adaptive_trim_never_kills_on_ui_hidden_or_ample_ram() {
        let flagship = compute_adaptive_caps(12_288);
        assert_eq!(flagship.max_live_sessions, 16);
        assert_eq!(flagship.moderate_keep_recent, 8);

        // UI_HIDDEN (20) must NEVER kill tabs.
        assert!(!decide_trim_action(20, 12_288, 6_000, false, 999_999).should_hibernate);
        // BACKGROUND (40) with ample RAM must NOT kill tabs.
        assert!(!decide_trim_action(40, 12_288, 5_000, false, 999_999).should_hibernate);
        // RUNNING_LOW (10) with tight RAM (< 25%) trims gently with grace period.
        let mod_trim = decide_trim_action(10, 12_288, 2_000, false, 60_000);
        assert!(mod_trim.should_hibernate);
        assert_eq!(mod_trim.keep_most_recent, 8);
        assert!(mod_trim.grace_ms > 0);
        // Respects cooldown.
        assert!(!decide_trim_action(10, 12_288, 2_000, false, 5_000).should_hibernate);
        // Critical trim keeps a small hot set unless nearly OOM.
        let crit = decide_trim_action(15, 12_288, 1_000, false, 1_000);
        assert!(crit.should_hibernate);
        assert_eq!(crit.keep_most_recent, 3);
        assert!(crit.clear_favicon_cache);
        let oom = decide_trim_action(80, 4_096, 180, true, 0);
        assert!(oom.should_hibernate);
        assert_eq!(oom.keep_most_recent, 0);

        // Grace window spares recently used tabs.
        let candidates = vec![
            cand("recent", 1_000_000, false, false, false, false),
            cand("old", 100_000, false, false, false, false),
        ];
        assert_eq!(
            order_hibernate_victims_with_grace(&candidates, false, 1_100_000, 300_000),
            vec!["old"]
        );
    }

    #[test]
    fn resolve_effective_desktop_mode_isolates_phone_and_dex() {
        // DeX monitor with no DeX-specific override ALWAYS renders desktop,
        // even if ALWAYS_DESKTOP or AUTO_DEX and regardless of a stale mobile record.
        assert!(resolve_effective_desktop_mode("AUTO_DEX", true, None, Some(false)));
        assert!(resolve_effective_desktop_mode("ALWAYS_DESKTOP", true, None, Some(false)));
        // Explicit DeX-side override wins on DeX.
        assert!(!resolve_effective_desktop_mode("AUTO_DEX", true, Some(false), Some(true)));
        assert!(!resolve_effective_desktop_mode("ALWAYS_DESKTOP", true, Some(false), Some(true)));
        // Phone with Desktop unchecked stays mobile even when pref is ALWAYS_DESKTOP.
        assert!(!resolve_effective_desktop_mode("ALWAYS_DESKTOP", false, Some(false), Some(true)));
        // Phone under AUTO_DEX with stale desktop record snaps back to mobile.
        assert!(!resolve_effective_desktop_mode("AUTO_DEX", false, None, Some(true)));
        // Global MOBILE pref with no override stays mobile.
        assert!(!resolve_effective_desktop_mode("MOBILE", true, None, Some(true)));
        // Per-site override beats both scoped choice and global preference.
        assert!(!resolve_effective_desktop_mode_with_site("ALWAYS_DESKTOP", true, Some(true), Some(true), Some(false)));
        assert!(resolve_effective_desktop_mode_with_site("MOBILE", false, Some(false), Some(false), Some(true)));
    }

    // Ported from TabManagementTest.kt pure cases
    #[test]
    fn bulk_close_respects_pinned() {
        // items: [p1(pinned), u1, u2, u3], anchor on u2 (index 2)
        let pinned = [true, false, false, false];
        assert_eq!(bulk_close_indices(&pinned, 2, "LEFT"), vec![1]);
        assert_eq!(bulk_close_indices(&pinned, 2, "RIGHT"), vec![3]);
        assert_eq!(bulk_close_indices(&pinned, 2, "OTHERS"), vec![1, 3]);
        assert!(bulk_close_indices(&pinned, 99, "LEFT").is_empty());
    }

    #[test]
    fn pin_toggle_partition_and_reorder_by_ids() {
        // After toggling u1 pinned: remaining [p1(p), u2(u)] -> pinned [0], unpinned [1]
        let (p, u) = partition_after_pin_toggle(&[true, false]);
        assert_eq!(p, vec![0]);
        assert_eq!(u, vec![1]);

        // reorderByIds: items [p1,p2,u1,u2] pinned [p1,p2], drag order [u2,u1,...]
        let ids: Vec<String> = ["p1", "p2", "u1", "u2"].iter().map(|s| s.to_string()).collect();
        let pin = [true, true, false, false];
        let order = reorder_by_ids(&ids, &pin, &["u2".to_string(), "u1".to_string()]);
        let names: Vec<&str> = order.iter().map(|&i| ids[i].as_str()).collect();
        assert_eq!(names, vec!["p1", "p2", "u2", "u1"]);

        // Unknown ids ignored, missing appended: items [a,b,c] none pinned, order [c,x]
        let ids2: Vec<String> = ["a", "b", "c"].iter().map(|s| s.to_string()).collect();
        let order2 = reorder_by_ids(&ids2, &[false, false, false], &["c".to_string(), "x".to_string()]);
        let names2: Vec<&str> = order2.iter().map(|&i| ids2[i].as_str()).collect();
        assert_eq!(names2, vec!["c", "a", "b"]);
    }

    #[test]
    fn filter_tabs_by_query() {
        let titles = vec!["GitHub".to_string(), "News".to_string()];
        let urls = vec!["https://github.com".to_string(), "https://news.site".to_string()];
        assert_eq!(filter_tab_indices(&titles, &urls, "git"), vec![0]);
        assert_eq!(filter_tab_indices(&titles, &urls, "  "), vec![0, 1]);
        assert!(filter_tab_indices(&titles, &urls, "zzz").is_empty());
    }

    #[test]
    fn auto_sync_crash_and_popup_guards() {
        assert!(!should_auto_sync_tab(true, false, true));
        assert!(should_auto_sync_tab(false, false, true));
        assert!(!should_auto_sync_tab(false, true, true));

        assert!(should_auto_recover_crash(0, i64::MAX, 15_000));
        assert!(!should_auto_recover_crash(1, 2_000, 15_000));
        assert!(should_auto_recover_crash(2, 20_000, 15_000));

        let now = 10_000;
        assert!(!should_throttle_popup_burst(&[8_500], now, 3_000, 2));
        assert!(should_throttle_popup_burst(&[8_500, 9_200], now, 3_000, 2));
        assert!(!should_throttle_popup_burst(&[1_000, 2_000, 9_500], now, 3_000, 2));

        // Google sign-in popups exempt even under burst
        assert!(!should_throttle_new_session_popup(
            Some("https://accounts.google.com/o/oauth2/auth"),
            &[9_000, 9_500],
            now
        ));
        assert!(should_throttle_new_session_popup(
            Some("https://ads.example.com/pop"),
            &[9_000, 9_500],
            now
        ));
    }

    #[test]
    fn error_html_escapes_and_hides_js_href() {
        let html = build_load_error_html(
            Some("https://example.com/<script>alert(1)</script>"),
            "HTTPS_ONLY",
            "OTHER",
            0,
            false,
            0,
        );
        assert!(html.contains("HTTPS-Only Protection Blocked This Page"));
        assert!(html.contains("&lt;script&gt;alert(1)&lt;/script&gt;"));
        assert!(!html.contains("<script>alert(1)</script>"));

        let unsafe_uri = build_load_error_html(Some("javascript:alert(1)"), "OTHER", "NETWORK", 42, false, 0);
        assert!(unsafe_uri.contains("Network Error"));
        assert!(unsafe_uri.contains("(code 42)"));
        assert!(!unsafe_uri.contains("href=\"javascript:"));
        assert!(!unsafe_uri.contains("Try Again"));

        let retry = build_load_error_html(Some("https://example.com/"), "TIMEOUT", "OTHER", 0, true, 1);
        assert!(retry.contains("href=\"https://example.com/\""));
        assert!(retry.contains("attempt 1/2"));
    }

    #[test]
    fn content_blocking_spec_excludes_content_category() {
        let c = ContentBlockingConstants {
            at_default: 0b000_1111,
            at_strict: 0b111_1111,
            at_content: 0b000_1000,
            at_stp: 0b1_0000_0000,
            at_fingerprinting: 0b10_0000_0000,
            etp_strict: 2,
            etp_default: 1,
            cat_custom: 3,
            cat_standard: 4,
        };
        let standard = resolve_content_blocking_spec(false, false, &c);
        // Non-strict passes Gecko's DEFAULT mask through untouched (the
        // CONTENT exclusion applies only to the strict composite below).
        assert_eq!(standard.anti_tracking, c.at_default | c.at_fingerprinting);
        assert_eq!(standard.etp_level, c.etp_default);
        assert_eq!(standard.etp_category, c.cat_standard);
        assert_ne!(standard.anti_tracking & c.at_fingerprinting, 0);

        let strict = resolve_content_blocking_spec(true, false, &c);
        assert_eq!(strict.anti_tracking & c.at_content, 0);
        assert_ne!(strict.anti_tracking & c.at_stp, 0);
        assert_eq!(strict.etp_level, c.etp_strict);
        assert_eq!(strict.etp_category, c.cat_custom);
        assert!(strict.strict_social_tracking_protection && strict.cookie_purging && strict.query_parameter_stripping_enabled);
    }

    #[test]
    fn viewport_mode_names() {
        assert_eq!(viewport_mode_name(true), "desktop");
        assert_eq!(viewport_mode_name(false), "mobile");
    }

    #[test]
    fn reorder_by_ids_handles_mismatched_pinned_len_without_panic() {
        let ids = vec!["a".to_string(), "b".to_string(), "c".to_string()];
        let pinned_short = vec![true];
        let out = reorder_by_ids(&ids, &pinned_short, &["c".to_string(), "a".to_string()]);
        assert_eq!(out, vec![0]);
    }

    #[test]
    fn fingerprinting_off_clears_at_fingerprinting_bit_and_unknown_host_message_mentions_dns() {
        let c = ContentBlockingConstants {
            at_default: 1 | 64,
            at_strict: 1 | 2 | 4 | 64,
            at_content: 4,
            at_fingerprinting: 64,
            at_stp: 32,
            etp_default: 1,
            etp_strict: 2,
            cat_custom: 3,
            cat_standard: 1,
        };
        let off = resolve_content_blocking_spec(false, true, &c);
        assert_eq!(off.anti_tracking & c.at_fingerprinting, 0);
        let strict_off = resolve_content_blocking_spec(true, true, &c);
        assert_eq!(strict_off.anti_tracking & c.at_fingerprinting, 0);

        let html = build_load_error_html(Some("https://example.com"), "UNKNOWN_HOST", "NETWORK", -2, false, 0);
        assert!(html.contains("Domain Lookup Failed"));
        assert!(html.contains("Secure DNS / OHTTP"));
    }

    #[test]
    fn command_palette_fuzzy_scorer_ranks_prefix_and_subsequence() {
        let titles = vec![
            "History".to_string(),
            "New Private Tab".to_string(),
            "Hide Distracting Items".to_string(),
            "Command Palette".to_string(),
        ];
        let subs = vec![
            "Ctrl+H".to_string(),
            "Ctrl+Shift+N".to_string(),
            "Element Zapper".to_string(),
            "Ctrl+Space".to_string(),
        ];
        assert_eq!(score_command_palette_entries(&titles, &subs, "", 2), vec![0, 1]);
        assert_eq!(score_command_palette_entries(&titles, &subs, "zap", 5), vec![2]);
        assert_eq!(score_command_palette_entries(&titles, &subs, "priv tab", 5), vec![1]);
        assert_eq!(score_command_palette_entries(&titles, &subs, "cmd", 5), vec![3]);
        assert!(score_command_palette_entries(&titles, &subs, "zzzz", 5).is_empty());
    }

    #[test]
    fn tab_trail_depths_cap_and_break_cycles() {
        let ids = vec!["a", "b", "c", "d", "e", "x", "y"]
            .into_iter()
            .map(String::from)
            .collect::<Vec<_>>();
        let openers = vec![
            None,
            Some("a".to_string()),
            Some("b".to_string()),
            Some("c".to_string()),
            Some("d".to_string()),
            Some("y".to_string()),
            Some("x".to_string()),
        ];
        assert_eq!(compute_tab_trail_depths(&ids, &openers, 3), vec![0, 1, 2, 3, 3, 1, 1]);
    }
}
