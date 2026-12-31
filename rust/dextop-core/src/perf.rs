//! Heavy-page performance policy & GeckoView tuning prefs.
//!
//! Single source of truth for:
//! 1) Detecting heavy SPA / high-churn DOM apps (Gemini AI with thousands of
//!    chat turns, ChatGPT, Claude, YouTube Live chat iframes) where injecting
//!    tens of thousands of generic EasyList cosmetic selectors causes severe
//!    style-recalc/layout lag.
//! 2) CSS `content-visibility: auto` containment rules so Gecko skips layout
//!    and paint for offscreen chat messages without deleting history.
//! 3) Safe GeckoView cache/performance preferences applied at startup.

use serde::Serialize;

#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
pub struct PagePerfPolicy {
    pub profile: &'static str,
    pub skip_generic_cosmetic: bool,
    pub skip_anti_fouc: bool,
    pub skip_yt_shorts_observer: bool,
    pub containment_css: &'static str,
}

/// Hosts where injecting thousands of generic EasyList cosmetic selectors
/// causes severe reflow/style-recalc lag over large chat/message DOMs.
/// Network ad/tracker blocking and site-specific cosmetic rules stay ON.
pub const HEAVY_GENERIC_SKIP_HOSTS: &[&str] = &[
    "gemini.google.com",
    "aistudio.google.com",
    "chatgpt.com",
    "chat.openai.com",
    "claude.ai",
    "perplexity.ai",
    "chat.deepseek.com",
    "copilot.microsoft.com",
];

/// CSS injected at document_start on Gemini AI so Gecko skips layout & paint
/// for thousands of offscreen conversation turns while keeping full history
/// intact and searchable.
pub const GEMINI_CONTAINMENT_CSS: &str = "\
conversation-container,\
model-response,\
user-query,\
.conversation-container,\
message-content,\
[data-test-id=\"conversation-turn\"] {\
  content-visibility: auto;\
  contain-intrinsic-size: auto 220px;\
  contain: layout style;\
}\
infinite-scroller,\
.chat-history {\
  overflow-anchor: auto;\
}\
";

/// CSS for other heavy AI chat apps (ChatGPT, Claude, Perplexity, DeepSeek).
pub const AI_CHAT_CONTAINMENT_CSS: &str = "\
article,\
[data-testid^=\"conversation-turn-\"],\
[data-message-id],\
[data-test-render-count] {\
  content-visibility: auto;\
  contain-intrinsic-size: auto 180px;\
  contain: layout style;\
}\
";

/// CSS for YouTube Live chat iframes & panels so enormous streams of chat
/// messages stay smooth without dropping messages or stalling video decode.
pub const YT_LIVE_CHAT_CONTAINMENT_CSS: &str = "\
yt-live-chat-text-message-renderer,\
yt-live-chat-paid-message-renderer,\
yt-live-chat-paid-sticker-renderer,\
yt-live-chat-membership-item-renderer,\
yt-live-chat-legacy-paid-message-renderer,\
yt-live-chat-mode-change-message-renderer,\
yt-live-chat-viewer-engagement-message-renderer {\
  content-visibility: auto;\
  contain-intrinsic-size: auto 48px;\
  contain: layout style paint;\
}\
yt-live-chat-item-list-renderer #items {\
  contain: layout style;\
}\
";

/// Returns the heavy-page performance CSS map exported to the WebExtension
/// so JS never duplicates host lists or containment selectors.
pub fn extension_perf_config_json() -> serde_json::Value {
    serde_json::json!({
        "heavyGenericSkipHosts": HEAVY_GENERIC_SKIP_HOSTS,
        "geminiCss": GEMINI_CONTAINMENT_CSS,
        "aiChatCss": AI_CHAT_CONTAINMENT_CSS,
        "ytLiveChatCss": YT_LIVE_CHAT_CONTAINMENT_CSS,
    })
}

fn split_url_host_path(raw_url: &str) -> (String, String) {
    let trimmed = raw_url.trim();
    let without_scheme = match trimmed.find("://") {
        Some(idx) => &trimmed[idx + 3..],
        None => trimmed,
    };
    let (authority, rest) = match without_scheme.find(['/', '?', '#']) {
        Some(idx) => (&without_scheme[..idx], &without_scheme[idx..]),
        None => (without_scheme, "/"),
    };
    let host_port = authority.rsplit('@').next().unwrap_or(authority);
    let raw_host = if let Some(rest) = host_port.strip_prefix('[') {
        match rest.find(']') {
            Some(end) => &rest[..end],
            None => host_port,
        }
    } else {
        host_port.split(':').next().unwrap_or(host_port)
    };
    let host = raw_host.trim_end_matches('.').to_ascii_lowercase();
    let path = rest
        .split(['?', '#'])
        .next()
        .unwrap_or("/")
        .to_ascii_lowercase();
    (host, path)
}

fn host_matches(host: &str, domain: &str) -> bool {
    // Allocation-free suffix check: exact match, or a `.`-separated
    // subdomain of `domain`. (Previously allocated a `format!`t String
    // on every call, per candidate host.)
    host == domain
        || (host.len() > domain.len()
            && host.ends_with(domain)
            && host.as_bytes()[host.len() - domain.len() - 1] == b'.')
}

pub fn is_youtube_host(host: &str) -> bool {
    host_matches(host, "youtube.com") || host_matches(host, "youtube-nocookie.com")
}

pub fn is_live_chat_path(path: &str) -> bool {
    path == "/live_chat"
        || path.starts_with("/live_chat/")
        || path == "/live_chat_replay"
        || path.starts_with("/live_chat_replay/")
}

pub fn is_watch_or_live_path(path: &str) -> bool {
    path == "/watch" || path == "/live" || path.starts_with("/live/")
}

/// Classifies a document URL + frame position into a heavy-page policy.
pub fn classify_page(url: &str, is_top_frame: bool) -> PagePerfPolicy {
    let (host, path) = split_url_host_path(url);

    if is_youtube_host(&host) {
        if is_live_chat_path(&path) {
            return PagePerfPolicy {
                profile: "yt_live_chat",
                skip_generic_cosmetic: true,
                skip_anti_fouc: true,
                skip_yt_shorts_observer: true,
                containment_css: YT_LIVE_CHAT_CONTAINMENT_CSS,
            };
        }
        let watch_or_live = is_watch_or_live_path(&path);
        return PagePerfPolicy {
            profile: if watch_or_live { "yt_watch" } else { "yt_feed" },
            skip_generic_cosmetic: false,
            skip_anti_fouc: !is_top_frame,
            skip_yt_shorts_observer: !is_top_frame || watch_or_live,
            containment_css: if watch_or_live {
                YT_LIVE_CHAT_CONTAINMENT_CSS
            } else {
                ""
            },
        };
    }

    if host_matches(&host, "gemini.google.com") || host_matches(&host, "aistudio.google.com") {
        return PagePerfPolicy {
            profile: "gemini_ai",
            skip_generic_cosmetic: true,
            // Heavy SPAs paint immediately; hiding them behind the
            // cosmetic-state round-trip reads as a hang (cosmetic.js
            // mirrors this via isHeavyAiChatHost).
            skip_anti_fouc: true,
            skip_yt_shorts_observer: true,
            containment_css: GEMINI_CONTAINMENT_CSS,
        };
    }

    for domain in HEAVY_GENERIC_SKIP_HOSTS {
        if host_matches(&host, domain) {
            return PagePerfPolicy {
                profile: "ai_chat",
                skip_generic_cosmetic: true,
                skip_anti_fouc: true,
                skip_yt_shorts_observer: true,
                containment_css: AI_CHAT_CONTAINMENT_CSS,
            };
        }
    }

    PagePerfPolicy {
        profile: "standard",
        skip_generic_cosmetic: false,
        skip_anti_fouc: !is_top_frame,
        skip_yt_shorts_observer: true,
        containment_css: "",
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
pub struct GeckoPerfPref {
    pub name: &'static str,
    pub kind: &'static str, // "bool" | "int"
    pub bool_val: bool,
    pub int_val: i64,
}

impl GeckoPerfPref {
    const fn bool_pref(name: &'static str, val: bool) -> Self {
        Self {
            name,
            kind: "bool",
            bool_val: val,
            int_val: 0,
        }
    }
    const fn int_pref(name: &'static str, val: i64) -> Self {
        Self {
            name,
            kind: "int",
            bool_val: false,
            int_val: val,
        }
    }
}

/// Safe, well-supported GeckoView performance & cache prefs scaled to device
/// RAM (`total_mem_mb`) so Android devices do not hold desktop-sized caches.
pub fn gecko_perf_prefs_for_ram(total_mem_mb: i64) -> Vec<GeckoPerfPref> {
    let (disk_cache_kb, mem_cache_kb, bfcache_viewers, media_cache_kb, image_cache_bytes, prefetch) =
        if total_mem_mb >= 11_000 {
            // 12-16 GB flagships / DeX
            (393_216, 65_536, 2, 131_072, 12_582_912, true)
        } else if total_mem_mb >= 7_000 {
            // 8 GB phones / tablets
            (262_144, 49_152, 2, 98_304, 8_388_608, false)
        } else if total_mem_mb >= 5_000 {
            // 6 GB devices
            (196_608, 32_768, 1, 65_536, 6_291_456, false)
        } else {
            // <= 4 GB devices
            (131_072, 16_384, 1, 32_768, 4_194_304, false)
        };
    vec![
        // RAM-scaled caches balance SPA re-parse speed against Android LMK pressure.
        GeckoPerfPref::int_pref("browser.cache.disk.capacity", disk_cache_kb),
        GeckoPerfPref::bool_pref("browser.cache.disk.smart_size.enabled", false),
        GeckoPerfPref::int_pref("browser.cache.memory.capacity", mem_cache_kb),
        GeckoPerfPref::int_pref("browser.cache.check_doc_frequency", 0),
        GeckoPerfPref::bool_pref("browser.cache.use_new_backend", true),
        // Compact bfcache keeps recent Back/Forward instant without pinning many DOM trees.
        GeckoPerfPref::int_pref("browser.sessionhistory.max_total_viewers", bfcache_viewers),
        // Networking concurrency for complex SPAs & media streams.
        GeckoPerfPref::bool_pref("network.http.http2.enabled", true),
        GeckoPerfPref::bool_pref("network.http.spdy.enabled", true),
        GeckoPerfPref::bool_pref("network.http.pacing.requests.enabled", false),
        GeckoPerfPref::int_pref("network.http.max-persistent-connections-per-server", 6),
        GeckoPerfPref::bool_pref("network.dns.disablePrefetch", false),
        GeckoPerfPref::bool_pref("network.prefetch-next", prefetch),
        GeckoPerfPref::bool_pref("network.predictor.enabled", prefetch),
        // Enable CSS content-visibility so offscreen chat turns skip layout/paint.
        GeckoPerfPref::bool_pref("layout.css.content-visibility.enabled", true),
        // Batch DOM layout notifications slightly while streaming huge responses.
        GeckoPerfPref::int_pref("content.notify.interval", 100_000),
        GeckoPerfPref::int_pref("nglayout.initialpaint.delay", 0),
        // Aggressive timer throttling on inactive background tabs so the active tab stays smooth.
        GeckoPerfPref::int_pref("dom.min_background_timeout_value", 10_000),
        // Break stale wheel-scroll latching immediately when the cursor moves between
        // multi-column panes (e.g. Standard Notes, Slack, Gmail) on DeX.
        // Use 50ms (not 0) to avoid any legacy special-case interpreting 0 as no timeout.
        GeckoPerfPref::int_pref("mousewheel.transaction.timeout", 50),
        GeckoPerfPref::int_pref("mousewheel.transaction.ignoremovedelay", 0),
        // RAM-scaled media & image decode buffering.
        GeckoPerfPref::int_pref("media.cache_size", media_cache_kb),
        GeckoPerfPref::int_pref("image.cache.size", image_cache_bytes),
        GeckoPerfPref::int_pref("image.mem.decode_bytes_at_a_time", 65_536),
        // Disable background telemetry overhead.
        GeckoPerfPref::bool_pref("toolkit.telemetry.enabled", false),
        GeckoPerfPref::bool_pref("datareporting.healthreport.uploadEnabled", false),
        GeckoPerfPref::bool_pref("experiments.enabled", false),
    ]
}

/// Default balanced GeckoView performance & cache prefs (assumes 8 GB tier).
pub fn gecko_perf_prefs() -> Vec<GeckoPerfPref> {
    gecko_perf_prefs_for_ram(8_192)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn gemini_skips_generic_and_injects_containment() {
        let p = classify_page("https://gemini.google.com/app/abcdef", true);
        assert_eq!(p.profile, "gemini_ai");
        assert!(p.skip_generic_cosmetic);
        assert!(p.skip_anti_fouc);
        assert!(p.containment_css.contains("content-visibility: auto"));
    }

    #[test]
    fn ai_chat_hosts_match_subdomains() {
        let p = classify_page("https://www.chatgpt.com/c/123", true);
        assert_eq!(p.profile, "ai_chat");
        assert!(p.skip_generic_cosmetic);
        assert!(!p.containment_css.is_empty());

        let c = classify_page("https://claude.ai/chat/xyz", false);
        assert_eq!(c.profile, "ai_chat");
        assert!(c.skip_anti_fouc);
    }

    #[test]
    fn youtube_live_chat_iframe_skips_heavy_work() {
        let p = classify_page("https://www.youtube.com/live_chat?is_popout=1&v=abc", false);
        assert_eq!(p.profile, "yt_live_chat");
        assert!(p.skip_generic_cosmetic);
        assert!(p.skip_anti_fouc);
        assert!(p.skip_yt_shorts_observer);
        assert!(p.containment_css.contains("yt-live-chat-text-message-renderer"));

        let w = classify_page("https://www.youtube.com/watch?v=12345678901", true);
        assert_eq!(w.profile, "yt_watch");
        assert!(!w.skip_generic_cosmetic);
        assert!(w.skip_yt_shorts_observer);

        let f = classify_page("https://www.youtube.com/", true);
        assert_eq!(f.profile, "yt_feed");
        assert!(!f.skip_yt_shorts_observer);
    }

    #[test]
    fn standard_sites_keep_full_adblock() {
        let p = classify_page("https://example.com/news", true);
        assert_eq!(p.profile, "standard");
        assert!(!p.skip_generic_cosmetic);
        assert!(!p.skip_anti_fouc);
        assert!(p.containment_css.is_empty());

        // Subframe still skips anti-FOUC.
        let sub = classify_page("https://example.com/embed", false);
        assert!(sub.skip_anti_fouc);
    }

    #[test]
    fn perf_prefs_contain_cache_and_content_visibility() {
        let prefs = gecko_perf_prefs();
        assert!(prefs.iter().any(|p| p.name == "layout.css.content-visibility.enabled" && p.bool_val));
        assert!(prefs.iter().any(|p| p.name == "browser.cache.memory.capacity" && p.int_val == 49_152));
        let low = gecko_perf_prefs_for_ram(4_096);
        assert!(low.iter().any(|p| p.name == "browser.cache.memory.capacity" && p.int_val == 16_384));
        assert!(low.iter().any(|p| p.name == "browser.sessionhistory.max_total_viewers" && p.int_val == 1));
        assert!(low.iter().any(|p| p.name == "network.prefetch-next" && !p.bool_val));
        let high = gecko_perf_prefs_for_ram(12_000);
        assert!(high.iter().any(|p| p.name == "browser.cache.memory.capacity" && p.int_val == 65_536));
        assert!(prefs.iter().any(|p| p.name == "mousewheel.transaction.timeout" && p.int_val == 50));
        assert!(prefs.iter().any(|p| p.name == "mousewheel.transaction.ignoremovedelay" && p.int_val == 0));
    }

    #[test]
    fn split_url_host_path_handles_ipv6() {
        assert_eq!(
            split_url_host_path("http://[::1]:8080/chat?a=1"),
            ("::1".to_string(), "/chat".to_string())
        );
        assert_eq!(
            split_url_host_path("https://user@[2001:db8::1]/path#frag"),
            ("2001:db8::1".to_string(), "/path".to_string())
        );
    }
}
