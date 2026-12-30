//! Port of Kotlin `SponsorBlockHelper`: SHA-256 4-char privacy prefix,
//! segment-response parsing, and skip-target matching.

use serde_json::Value;

use crate::sha1::to_hex;
use crate::sha256::sha256;

#[derive(Debug, Clone, PartialEq)]
pub struct SponsorSegment {
    pub uuid: String,
    pub category: String,
    pub action_type: String,
    pub start_seconds: f64,
    pub end_seconds: f64,
}

impl SponsorSegment {
    pub fn contains_time(&self, seconds: f64, buffer_seconds: f64) -> bool {
        self.end_seconds - self.start_seconds >= 0.5
            && seconds >= self.start_seconds
            && seconds < (self.end_seconds - buffer_seconds)
    }
}

pub fn sha256_prefix4(video_id: &str) -> String {
    let digest = sha256(video_id.as_bytes());
    to_hex(&digest[..2])
}

fn opt_string_map(obj: &serde_json::Map<String, Value>, key: &str, default: &str) -> String {
    obj.get(key)
        .and_then(|v| v.as_str())
        .unwrap_or(default)
        .to_string()
}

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
            let start = bounds[0].as_f64().unwrap_or(-1.0);
            let end = bounds[1].as_f64().unwrap_or(-1.0);
            if start < 0.0 || end <= start {
                continue;
            }
            let uuid = match seg_map.get("UUID").and_then(Value::as_str) {
                Some(u) => u.to_string(),
                None => format!("{start}-{end}"),
            };
            out.push(SponsorSegment {
                uuid,
                category: opt_string_map(seg_map, "category", "sponsor"),
                action_type: opt_string_map(seg_map, "actionType", "skip"),
                start_seconds: start,
                end_seconds: end,
            });
        }
        return out;
    }
    Vec::new()
}

pub fn find_skip_target<'a>(
    segments: &'a [SponsorSegment],
    current_time_seconds: f64,
    already_skipped: &std::collections::HashSet<String>,
) -> Option<&'a SponsorSegment> {
    segments.iter().find(|seg| {
        seg.action_type == "skip"
            && !already_skipped.contains(&seg.uuid)
            && seg.contains_time(current_time_seconds, 0.35)
    })
}

const MAX_CACHE_ENTRIES: usize = 100;
static SB_CACHE: std::sync::Mutex<Option<std::collections::HashMap<String, Vec<SponsorSegment>>>> =
    std::sync::Mutex::new(None);

fn cache_get(key: &str) -> Option<Vec<SponsorSegment>> {
    SB_CACHE
        .lock()
        .ok()
        .and_then(|g| g.as_ref().and_then(|m| m.get(key).cloned()))
}

fn cache_put(key: String, segs: Vec<SponsorSegment>) {
    if let Ok(mut g) = SB_CACHE.lock() {
        let map = g.get_or_insert_with(std::collections::HashMap::new);
        if map.len() >= MAX_CACHE_ENTRIES {
            if let Some(first) = map.keys().next().cloned() {
                map.remove(&first);
            }
        }
        map.insert(key, segs);
    }
}

/// Fetches SponsorBlock segments for a YouTube `video_id` through `http_io`
/// (honoring the active profile proxy with fail-closed validation) and caches
/// up to 100 results inside Rust.
pub fn fetch_segments_cached(
    video_id: &str,
    categories: &[String],
    proxy: &crate::http_io::ProxySpec,
) -> Result<Vec<SponsorSegment>, String> {
    let vid = video_id.trim();
    if vid.len() != 11
        || !vid
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || b == b'-' || b == b'_')
    {
        return Ok(Vec::new());
    }
    let mut cats: Vec<String> = categories
        .iter()
        .map(|c| c.trim().to_string())
        .filter(|c| !c.is_empty())
        .collect();
    if cats.is_empty() {
        cats = vec![
            "sponsor".to_string(),
            "selfpromo".to_string(),
            "interaction".to_string(),
            "intro".to_string(),
            "outro".to_string(),
            "preview".to_string(),
        ];
    }
    cats.sort();
    cats.dedup();
    let cache_key = format!("{vid}|{}", cats.join(","));
    if let Some(hit) = cache_get(&cache_key) {
        return Ok(hit);
    }
    let prefix = sha256_prefix4(vid);
    let cats_json = serde_json::to_string(&cats).unwrap_or_else(|_| "[\"sponsor\"]".to_string());
    let cats_enc = crate::url_resolver::url_encode_java(&cats_json);
    let url = format!("https://sponsor.ajay.app/api/skipSegments/{prefix}?categories={cats_enc}");
    let headers = vec![
        ("Accept".to_string(), "application/json".to_string()),
        ("User-Agent".to_string(), "DextopBrowser/1.0".to_string()),
    ];
    let resp = crate::http_io::http_request_proxied(
        "GET",
        &url,
        &headers,
        &[],
        proxy,
        std::time::Duration::from_secs(8),
        std::time::Duration::from_secs(8),
        2,
        true,
        512 * 1024,
    )?;
    let segments = if resp.status == 404 {
        Vec::new()
    } else if (200..=299).contains(&resp.status) {
        let body = std::str::from_utf8(&resp.body).unwrap_or("");
        parse_segments_response(body, vid)
    } else {
        return Err(format!("SponsorBlock HTTP {}", resp.status));
    };
    cache_put(cache_key, segments.clone());
    Ok(segments)
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::collections::HashSet;

    // Ported from SponsorBlockHelperTest.kt
    #[test]
    fn sha256_prefix4_format() {
        let prefix = sha256_prefix4("dQw4w9WgXcQ");
        assert_eq!(prefix.len(), 4);
        assert!(prefix.chars().all(|c| c.is_ascii_hexdigit() && !c.is_uppercase()));
        // Independent vector: sha256("abc") starts ba78
        assert_eq!(sha256_prefix4("abc"), "ba78");
    }

    #[test]
    fn parse_and_skip() {
        let json = r#"[
          {"videoID":"other123456","segments":[{"UUID":"u0","category":"intro","actionType":"skip","segment":[0.0,12.0]}]},
          {"videoID":"abcDEF12345","segments":[
            {"UUID":"u1","category":"sponsor","actionType":"skip","segment":[15.5,45.2]},
            {"UUID":"u2","category":"poi_highlight","actionType":"poi","segment":[50.0,50.0]},
            {"UUID":"u3","category":"outro","actionType":"skip","segment":[120.0,135.0]}
          ]}
        ]"#;
        let segments = parse_segments_response(json, "abcDEF12345");
        assert_eq!(segments.len(), 2);
        assert_eq!(segments[0].category, "sponsor");

        let hit = find_skip_target(&segments, 20.0, &HashSet::new());
        assert_eq!(hit.map(|s| s.uuid.as_str()), Some("u1"));
        assert!(find_skip_target(&segments, 20.0, &set1("u1")).is_none());
        assert!(find_skip_target(&segments, 45.0, &HashSet::new()).is_none());
    }

    fn set1(x: &str) -> HashSet<String> {
        HashSet::from([x.to_string()])
    }
}
