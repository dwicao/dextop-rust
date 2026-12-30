//! SponsorBlock client logic aligned with `ajayyy/SponsorBlock`:
//! - SHA-256 4-char K-anonymity prefix lookup (`/api/skipSegments/{prefix}`)
//! - `service=YouTube`, all 9 default categories, and `skip`/`mute`/`full`/`poi` action types
//! - Quality filtering (`locked > votes`, drop unlocked `votes < -1`, duration clamping)
//! - Same-category overlap deduplication
//! - Bounded TTL-aware cache (1h hits, 5m 404 misses, never caches transient errors)

use serde_json::Value;
use std::collections::{HashMap, HashSet};
use std::sync::Mutex;
use std::time::{Duration, Instant};

use crate::sha1::to_hex;
use crate::sha256::sha256;

pub const DEFAULT_CATEGORIES: &[&str] = &[
    "sponsor",
    "selfpromo",
    "interaction",
    "intro",
    "outro",
    "music_offtopic",
    "preview",
    "filler",
    "poi_highlight",
];

pub const DEFAULT_ACTION_TYPES: &[&str] = &["skip", "mute", "full", "poi"];

const MAX_CACHE_ENTRIES: usize = 100;
const MAX_RESPONSE_BYTES: usize = 2 * 1024 * 1024;
const HIT_TTL: Duration = Duration::from_secs(3600);
const MISS_404_TTL: Duration = Duration::from_secs(300);

#[derive(Debug, Clone, PartialEq)]
pub struct SponsorSegment {
    pub uuid: String,
    pub category: String,
    pub action_type: String,
    pub start_seconds: f64,
    pub end_seconds: f64,
    pub video_duration: f64,
    pub locked: i64,
    pub votes: i64,
    pub description: String,
}

impl SponsorSegment {
    pub fn contains_time(&self, seconds: f64, buffer_seconds: f64) -> bool {
        self.end_seconds - self.start_seconds >= 0.5
            && seconds >= self.start_seconds
            && seconds < (self.end_seconds - buffer_seconds)
    }

    pub fn is_point_action(&self) -> bool {
        self.action_type == "poi" || self.action_type == "full"
    }
}

pub fn sha256_prefix4(video_id: &str) -> String {
    let digest = sha256(video_id.as_bytes());
    to_hex(&digest[..2])
}

pub fn category_label(category: &str) -> &'static str {
    match category {
        "sponsor" => "Sponsor",
        "selfpromo" => "Self-Promo",
        "interaction" => "Interaction Reminder",
        "intro" => "Intro / Intermission",
        "outro" => "Outro / Credits",
        "music_offtopic" => "Non-Music Section",
        "preview" => "Preview / Recap",
        "filler" => "Filler / Tangent",
        "poi_highlight" => "Highlight",
        "chapter" => "Chapter",
        _ => "Sponsor Segment",
    }
}

/// Canonical `ajayyy/SponsorBlock` `barTypes` hex color palette.
pub fn category_color(category: &str) -> &'static str {
    match category {
        "sponsor" => "#00D400",
        "selfpromo" => "#FFFF00",
        "interaction" => "#CC00FF",
        "intro" => "#00FFFF",
        "outro" => "#0202ED",
        "music_offtopic" => "#FF9900",
        "preview" => "#008FD6",
        "filler" => "#7300FF",
        "poi_highlight" => "#FF1684",
        _ => "#00D400",
    }
}

fn opt_string_map(obj: &serde_json::Map<String, Value>, key: &str, default: &str) -> String {
    obj.get(key)
        .and_then(|v| v.as_str())
        .unwrap_or(default)
        .to_string()
}

/// Builds the official K-anonymous `skipSegments` API URL.
pub fn build_skip_segments_url(
    video_id: &str,
    categories: &[String],
    action_types: &[String],
) -> String {
    let prefix = sha256_prefix4(video_id);
    let cats_json = serde_json::to_string(categories).unwrap_or_else(|_| "[\"sponsor\"]".to_string());
    let acts_json =
        serde_json::to_string(action_types).unwrap_or_else(|_| "[\"skip\",\"mute\",\"full\",\"poi\"]".to_string());
    let cats_enc = crate::url_resolver::url_encode_java(&cats_json);
    let acts_enc = crate::url_resolver::url_encode_java(&acts_json);
    format!(
        "https://sponsor.ajay.app/api/skipSegments/{prefix}?service=YouTube&categories={cats_enc}&actionTypes={acts_enc}"
    )
}

pub fn normalize_categories(raw: &[String]) -> Vec<String> {
    let mut cats: Vec<String> = raw
        .iter()
        .map(|c| c.trim().to_string())
        .filter(|c| !c.is_empty())
        .collect();
    if cats.is_empty() {
        cats = DEFAULT_CATEGORIES.iter().map(|s| s.to_string()).collect();
    }
    cats.sort();
    cats.dedup();
    cats
}

pub fn normalize_action_types(raw: &[String]) -> Vec<String> {
    let mut acts: Vec<String> = raw
        .iter()
        .map(|a| a.trim().to_string())
        .filter(|a| matches!(a.as_str(), "skip" | "mute" | "full" | "poi" | "chapter"))
        .collect();
    if acts.is_empty() {
        acts = DEFAULT_ACTION_TYPES.iter().map(|s| s.to_string()).collect();
    }
    acts.sort();
    acts.dedup();
    acts
}

/// Parses a `skipSegments` JSON array response for `target_video_id`.
/// Keeps `poi` (`start == end`) and `full` (`0..=0` or duration) segments while
/// rejecting reversed/invalid ranges and negative unlocked scores (`votes < -1`).
pub fn parse_segments_response(json_text: &str, target_video_id: &str) -> Vec<SponsorSegment> {
    if json_text.trim().is_empty() || target_video_id.trim().is_empty() {
        return Vec::new();
    }
    let Ok(Value::Array(array)) = serde_json::from_str::<Value>(json_text) else {
        return Vec::new();
    };
    for item in &array {
        let Some(item) = item.as_object() else { continue };
        if item.get("videoID").and_then(Value::as_str).unwrap_or("") != target_video_id {
            continue;
        }
        let Some(segments) = item.get("segments").and_then(|v| v.as_array()) else {
            return Vec::new();
        };
        let mut out = Vec::with_capacity(segments.len());
        for seg_obj in segments {
            let Some(seg_map) = seg_obj.as_object() else {
                continue;
            };
            let Some(bounds) = seg_map.get("segment").and_then(|v| v.as_array()) else {
                continue;
            };
            if bounds.len() < 2 {
                continue;
            }
            let action_type = opt_string_map(seg_map, "actionType", "skip");
            let mut start = bounds[0].as_f64().unwrap_or(-1.0);
            let mut end = bounds[1].as_f64().unwrap_or(-1.0);
            if !start.is_finite() || !end.is_finite() || start < 0.0 || end < 0.0 {
                continue;
            }
            let is_poi = action_type == "poi";
            let is_full = action_type == "full";
            if is_poi {
                if end < start {
                    end = start;
                }
            } else if is_full {
                start = 0.0;
                if end < 0.0 {
                    end = 0.0;
                }
            } else if end <= start {
                continue;
            }
            let video_duration = seg_map
                .get("videoDuration")
                .and_then(Value::as_f64)
                .filter(|d| d.is_finite() && *d >= 0.0)
                .unwrap_or(0.0);
            if video_duration > 0.0 && !is_full {
                let cap = video_duration + 1.0;
                if start > cap {
                    continue;
                }
                if end > cap {
                    end = video_duration;
                }
                if !is_poi && end <= start {
                    continue;
                }
            }
            let locked = seg_map.get("locked").and_then(Value::as_i64).unwrap_or(0);
            let votes = seg_map.get("votes").and_then(Value::as_i64).unwrap_or(0);
            if locked == 0 && votes < -1 {
                continue;
            }
            let uuid = match seg_map.get("UUID").and_then(Value::as_str) {
                Some(u) if !u.is_empty() => u.to_string(),
                _ => format!("{start}-{end}-{action_type}"),
            };
            let description = opt_string_map(seg_map, "description", "");
            out.push(SponsorSegment {
                uuid,
                category: opt_string_map(seg_map, "category", "sponsor"),
                action_type,
                start_seconds: start,
                end_seconds: end,
                video_duration,
                locked,
                votes,
                description,
            });
        }
        return resolve_segments(out);
    }
    Vec::new()
}

/// Resolves overlapping segments within the same `(category, action_type)`
/// favoring `locked` over higher `votes` (mirroring `ajayyy/SponsorBlock`).
pub fn resolve_segments(mut segments: Vec<SponsorSegment>) -> Vec<SponsorSegment> {
    if segments.len() <= 1 {
        return segments;
    }
    segments.sort_by(|a, b| {
        b.locked
            .cmp(&a.locked)
            .then_with(|| b.votes.cmp(&a.votes))
            .then_with(|| a.start_seconds.total_cmp(&b.start_seconds))
    });
    let mut kept: Vec<SponsorSegment> = Vec::with_capacity(segments.len());
    for seg in segments {
        if matches!(seg.action_type.as_str(), "poi" | "full") {
            let dup = kept.iter().any(|k| {
                k.category == seg.category
                    && k.action_type == seg.action_type
                    && (k.start_seconds - seg.start_seconds).abs() < 1.0
            });
            if !dup {
                kept.push(seg);
            }
            continue;
        }
        let seg_len = (seg.end_seconds - seg.start_seconds).max(0.0);
        let overlaps_higher = kept.iter().any(|k| {
            if k.category != seg.category || k.action_type != seg.action_type {
                return false;
            }
            let overlap = k.end_seconds.min(seg.end_seconds) - k.start_seconds.max(seg.start_seconds);
            if overlap <= 0.0 {
                return false;
            }
            let k_len = (k.end_seconds - k.start_seconds).max(0.0);
            let min_len = seg_len.min(k_len).max(0.001);
            overlap / min_len >= 0.6
        });
        if !overlaps_higher {
            kept.push(seg);
        }
    }
    kept.sort_by(|a, b| a.start_seconds.total_cmp(&b.start_seconds));
    kept
}

pub fn find_skip_target<'a>(
    segments: &'a [SponsorSegment],
    current_time_seconds: f64,
    already_skipped: &HashSet<String>,
) -> Option<&'a SponsorSegment> {
    segments.iter().find(|seg| {
        seg.action_type == "skip"
            && !already_skipped.contains(&seg.uuid)
            && seg.contains_time(current_time_seconds, 0.35)
    })
}

struct CacheEntry {
    segments: Vec<SponsorSegment>,
    expires_at: Instant,
}

static SB_CACHE: Mutex<Option<HashMap<String, CacheEntry>>> = Mutex::new(None);

fn lock_cache() -> std::sync::MutexGuard<'static, Option<HashMap<String, CacheEntry>>> {
    SB_CACHE.lock().unwrap_or_else(|e| e.into_inner())
}

fn proxy_cache_scope(proxy: &crate::http_io::ProxySpec) -> String {
    let kind = match proxy.kind {
        crate::http_io::ProxyKind::Direct => "direct",
        crate::http_io::ProxyKind::Http => "http",
        crate::http_io::ProxyKind::Https => "https",
        crate::http_io::ProxyKind::Socks5 => "socks5",
        crate::http_io::ProxyKind::Socks4a => "socks4a",
    };
    let user_hash = if proxy.username.is_empty() {
        String::new()
    } else {
        to_hex(&sha256(proxy.username.as_bytes())[..4])
    };
    format!(
        "{kind}:{}:{}:{user_hash}",
        proxy.host.trim().to_ascii_lowercase(),
        proxy.port
    )
}

fn build_cache_key(
    vid: &str,
    cats: &[String],
    acts: &[String],
    proxy: &crate::http_io::ProxySpec,
) -> String {
    format!(
        "{}|{vid}|{}|{}",
        proxy_cache_scope(proxy),
        cats.join(","),
        acts.join(",")
    )
}

fn cache_get(key: &str, now: Instant) -> Option<Vec<SponsorSegment>> {
    let mut g = lock_cache();
    let map = g.as_mut()?;
    if let Some(entry) = map.get(key) {
        if now < entry.expires_at {
            return Some(entry.segments.clone());
        }
    }
    map.remove(key);
    None
}

fn cache_put(key: String, segs: Vec<SponsorSegment>, ttl: Duration, now: Instant) {
    let mut g = lock_cache();
    let map = g.get_or_insert_with(HashMap::new);
    map.retain(|_, v| now < v.expires_at);
    if map.len() >= MAX_CACHE_ENTRIES {
        if let Some(oldest_key) = map
            .iter()
            .min_by_key(|(_, v)| v.expires_at)
            .map(|(k, _)| k.clone())
        {
            map.remove(&oldest_key);
        }
    }
    map.insert(
        key,
        CacheEntry {
            segments: segs,
            expires_at: now + ttl,
        },
    );
}

#[derive(Debug, Clone)]
pub struct FetchResult {
    pub segments: Vec<SponsorSegment>,
    pub from_cache: bool,
    pub prefix: String,
    pub status: u16,
}

/// Fetches SponsorBlock segments for a YouTube `video_id` through `http_io`
/// (IPv4/IPv6 multi-address fallback + fail-closed profile proxy) with a
/// bounded TTL-aware cache. Never caches transient errors.
pub fn fetch_segments_cached(
    video_id: &str,
    categories: &[String],
    action_types: &[String],
    proxy: &crate::http_io::ProxySpec,
) -> Result<FetchResult, String> {
    let vid = video_id.trim();
    if vid.len() != 11
        || !vid
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || b == b'-' || b == b'_')
    {
        return Ok(FetchResult {
            segments: Vec::new(),
            from_cache: true,
            prefix: String::new(),
            status: 0,
        });
    }
    let cats = normalize_categories(categories);
    let acts = normalize_action_types(action_types);
    let prefix = sha256_prefix4(vid);
    let cache_key = build_cache_key(vid, &cats, &acts, proxy);
    let now = Instant::now();
    if let Some(hit) = cache_get(&cache_key, now) {
        return Ok(FetchResult {
            segments: hit,
            from_cache: true,
            prefix,
            status: 200,
        });
    }
    let url = build_skip_segments_url(vid, &cats, &acts);
    let headers = vec![
        ("Accept".to_string(), "application/json".to_string()),
        ("Accept-Encoding".to_string(), "identity".to_string()),
        ("User-Agent".to_string(), "DextopBrowser/1.0".to_string()),
    ];
    let resp = crate::http_io::http_request_proxied(
        "GET",
        &url,
        &headers,
        &[],
        proxy,
        Duration::from_secs(8),
        Duration::from_secs(10),
        2,
        true,
        MAX_RESPONSE_BYTES,
    )?;
    let (segments, ttl) = if resp.status == 404 {
        (Vec::new(), MISS_404_TTL)
    } else if (200..=299).contains(&resp.status) {
        let body = std::str::from_utf8(&resp.body)
            .map_err(|_| "SponsorBlock returned invalid UTF-8".to_string())?;
        (parse_segments_response(body, vid), HIT_TTL)
    } else {
        return Err(format!("SponsorBlock HTTP {}", resp.status));
    };
    cache_put(cache_key, segments.clone(), ttl, now);
    Ok(FetchResult {
        segments,
        from_cache: false,
        prefix,
        status: resp.status,
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn sha256_prefix4_format() {
        let prefix = sha256_prefix4("dQw4w9WgXcQ");
        assert_eq!(prefix.len(), 4);
        assert!(prefix.chars().all(|c| c.is_ascii_hexdigit() && !c.is_uppercase()));
        assert_eq!(sha256_prefix4("abc"), "ba78");
    }

    #[test]
    fn parse_and_skip_with_poi_mute_and_quality_filter() {
        let json = r#"[
          {"videoID":"other123456","segments":[{"UUID":"u0","category":"intro","actionType":"skip","segment":[0.0,12.0]}]},
          {"videoID":"abcDEF12345","segments":[
            {"UUID":"bad","category":"sponsor","actionType":"skip","segment":[10.0,20.0],"locked":0,"votes":-3},
            {"UUID":"u1_low","category":"sponsor","actionType":"skip","segment":[15.0,45.0],"locked":0,"votes":1,"videoDuration":200.0},
            {"UUID":"u1_lock","category":"sponsor","actionType":"skip","segment":[15.5,45.2],"locked":1,"votes":0,"videoDuration":200.0},
            {"UUID":"u2","category":"poi_highlight","actionType":"poi","segment":[50.0,50.0],"locked":1,"votes":5,"videoDuration":200.0},
            {"UUID":"u_mute","category":"music_offtopic","actionType":"mute","segment":[70.0,85.0],"locked":0,"votes":2,"videoDuration":200.0},
            {"UUID":"u3","category":"outro","actionType":"skip","segment":[120.0,205.0],"videoDuration":200.0}
          ]}
        ]"#;
        let segments = parse_segments_response(json, "abcDEF12345");
        assert_eq!(segments.len(), 4);
        // Locked segment beat higher-voted unlocked overlap.
        assert_eq!(segments[0].uuid, "u1_lock");
        // POI highlight preserved.
        assert_eq!(segments[1].action_type, "poi");
        assert_eq!(segments[1].start_seconds, 50.0);
        // Mute segment preserved.
        assert_eq!(segments[2].action_type, "mute");
        // Outro clamped to videoDuration.
        assert_eq!(segments[3].end_seconds, 200.0);

        let hit = find_skip_target(&segments, 20.0, &HashSet::new());
        assert_eq!(hit.map(|s| s.uuid.as_str()), Some("u1_lock"));
        assert!(find_skip_target(&segments, 20.0, &HashSet::from(["u1_lock".to_string()])).is_none());
        assert!(find_skip_target(&segments, 75.0, &HashSet::new()).is_none());
    }

    #[test]
    fn url_builder_includes_service_categories_and_actions() {
        let cats = normalize_categories(&[]);
        let acts = normalize_action_types(&[]);
        let url = build_skip_segments_url("9bZkp7q19f0", &cats, &acts);
        assert!(url.starts_with("https://sponsor.ajay.app/api/skipSegments/2691?service=YouTube&categories="));
        assert!(url.contains("&actionTypes="));
        assert!(url.contains("poi_highlight"));
        assert!(url.contains("filler"));
    }

    #[test]
    fn ttl_cache_expires_cleanly() {
        let now = Instant::now();
        cache_put("ttl-test-key".to_string(), Vec::new(), Duration::from_millis(20), now);
        assert!(cache_get("ttl-test-key", now).is_some());
        assert!(cache_get("ttl-test-key", now + Duration::from_millis(25)).is_none());
    }

    #[test]
    fn canonical_colors_match_upstream() {
        assert_eq!(category_color("sponsor"), "#00D400");
        assert_eq!(category_color("poi_highlight"), "#FF1684");
        assert_eq!(category_color("filler"), "#7300FF");
    }

    #[test]
    fn cache_key_isolates_proxies() {
        use crate::http_io::{ProxyKind, ProxySpec};
        let cats = vec!["sponsor".to_string()];
        let acts = vec!["skip".to_string()];
        let direct = ProxySpec::direct();
        let p1 = ProxySpec {
            kind: ProxyKind::Http,
            host: "1.2.3.4".to_string(),
            port: 8080,
            username: String::new(),
            password: String::new(),
        };
        let p2 = ProxySpec {
            kind: ProxyKind::Http,
            host: "1.2.3.4".to_string(),
            port: 8080,
            username: "alice".to_string(),
            password: String::new(),
        };
        let p3 = ProxySpec {
            kind: ProxyKind::Socks5,
            host: "1.2.3.4".to_string(),
            port: 8080,
            username: String::new(),
            password: String::new(),
        };
        let k_direct = build_cache_key("abcDEF12345", &cats, &acts, &direct);
        let k_p1 = build_cache_key("abcDEF12345", &cats, &acts, &p1);
        let k_p2 = build_cache_key("abcDEF12345", &cats, &acts, &p2);
        let k_p3 = build_cache_key("abcDEF12345", &cats, &acts, &p3);
        assert_ne!(k_direct, k_p1);
        assert_ne!(k_p1, k_p2);
        assert_ne!(k_p1, k_p3);
        assert!(!k_p2.contains("alice"));
    }
}
