//! YouTube enhancements complementing `sponsorblock.rs`:
//! - `Anarios/return-youtube-dislike` (GPL-3.0): dislike count & ratio lookup
//! - `ajayyy/DeArrow` (GPL-3.0): K-anonymous SHA-256 prefix4 crowdsourced clean
//!   titles & thumbnails (same privacy model as SponsorBlock).

use crate::http_io::{http_request, HttpResponseData};
use crate::sha1::to_hex;
use crate::sha256::sha256;
use rustc_hash::FxHashMap;
use serde::Serialize;
use std::sync::{Mutex, OnceLock};
use std::time::{Duration, Instant};

const MAX_CACHE: usize = 256;
const HIT_TTL: Duration = Duration::from_secs(1800);
const MISS_TTL: Duration = Duration::from_secs(300);
const HTTP_TIMEOUT: Duration = Duration::from_secs(6);
const MAX_BODY_BYTES: usize = 512 * 1024;

#[derive(Clone, Debug, PartialEq, Serialize)]
pub struct RydVotes {
    pub video_id: String,
    pub likes: i64,
    pub dislikes: i64,
    pub rating: f64,
    pub view_count: i64,
    pub dislikes_label: String,
}

#[derive(Clone, Debug, PartialEq, Serialize)]
pub struct DeArrowBranding {
    pub video_id: String,
    pub title: Option<String>,
    pub thumbnail_time: Option<f64>,
    pub locked: bool,
}

struct CacheEntry<T> {
    expires_at: Instant,
    value: Option<T>,
}

#[derive(Default)]
struct Caches {
    ryd: FxHashMap<String, CacheEntry<RydVotes>>,
    dearrow: FxHashMap<String, CacheEntry<DeArrowBranding>>,
}

static CACHES: OnceLock<Mutex<Caches>> = OnceLock::new();

fn caches() -> &'static Mutex<Caches> {
    CACHES.get_or_init(|| Mutex::new(Caches::default()))
}

fn is_valid_video_id(id: &str) -> bool {
    let t = id.trim();
    (6..=20).contains(&t.len())
        && t.bytes()
            .all(|b| b.is_ascii_alphanumeric() || b == b'-' || b == b'_')
}

pub fn format_compact_count(n: i64) -> String {
    if n < 0 {
        return "0".to_string();
    }
    if n < 1_000 {
        return n.to_string();
    }
    if n < 1_000_000 {
        let k = n as f64 / 1_000.0;
        return if k >= 100.0 {
            format!("{k:.0}K")
        } else {
            format!("{k:.1}K").replace(".0K", "K")
        };
    }
    if n < 1_000_000_000 {
        let m = n as f64 / 1_000_000.0;
        return if m >= 100.0 {
            format!("{m:.0}M")
        } else {
            format!("{m:.1}M").replace(".0M", "M")
        };
    }
    format!("{:.1}B", n as f64 / 1_000_000_000.0).replace(".0B", "B")
}

pub fn sha256_prefix4(video_id: &str) -> String {
    to_hex(&sha256(video_id.as_bytes())[..2])
}

pub fn parse_ryd_json(video_id: &str, body: &[u8]) -> Option<RydVotes> {
    let v: serde_json::Value = serde_json::from_slice(body).ok()?;
    let likes = v.get("likes").and_then(|x| x.as_i64()).unwrap_or(0).max(0);
    let dislikes = v
        .get("dislikes")
        .and_then(|x| x.as_i64())
        .unwrap_or(0)
        .max(0);
    let rating = v.get("rating").and_then(|x| x.as_f64()).unwrap_or(0.0);
    let view_count = v
        .get("viewCount")
        .and_then(|x| x.as_i64())
        .unwrap_or(0)
        .max(0);
    Some(RydVotes {
        video_id: video_id.to_string(),
        likes,
        dislikes,
        rating,
        view_count,
        dislikes_label: format_compact_count(dislikes),
    })
}

pub fn parse_dearrow_json(video_id: &str, body: &[u8]) -> Option<DeArrowBranding> {
    let v: serde_json::Value = serde_json::from_slice(body).ok()?;
    // Supports both `/api/branding/{prefix}` map shape and direct `{ titles, thumbnails }`.
    let obj = if v.get(video_id).is_some() {
        v.get(video_id)?
    } else {
        &v
    };
    let best_title = obj
        .get("titles")
        .and_then(|t| t.as_array())
        .and_then(|arr| {
            arr.iter()
                .filter(|item| {
                    let votes = item.get("votes").and_then(|x| x.as_i64()).unwrap_or(0);
                    let locked = item.get("locked").and_then(|x| x.as_bool()).unwrap_or(false);
                    locked || votes >= 0
                })
                .max_by_key(|item| {
                    let locked = i64::from(item.get("locked").and_then(|x| x.as_bool()).unwrap_or(false));
                    let votes = item.get("votes").and_then(|x| x.as_i64()).unwrap_or(0);
                    (locked, votes)
                })
        })
        .and_then(|item| item.get("title").and_then(|s| s.as_str()))
        .map(|s| s.trim().replace('>', ""))
        .filter(|s| !s.is_empty());
    let thumb_time = obj
        .get("thumbnails")
        .and_then(|t| t.as_array())
        .and_then(|arr| {
            arr.iter()
                .filter(|item| {
                    let votes = item.get("votes").and_then(|x| x.as_i64()).unwrap_or(0);
                    let locked = item.get("locked").and_then(|x| x.as_bool()).unwrap_or(false);
                    let original = item.get("original").and_then(|x| x.as_bool()).unwrap_or(false);
                    !original && (locked || votes >= 0)
                })
                .max_by_key(|item| {
                    let locked = i64::from(item.get("locked").and_then(|x| x.as_bool()).unwrap_or(false));
                    let votes = item.get("votes").and_then(|x| x.as_i64()).unwrap_or(0);
                    (locked, votes)
                })
        })
        .and_then(|item| item.get("timestamp").and_then(|x| x.as_f64()))
        .filter(|&t| t.is_finite() && t >= 0.0);
    let locked = obj
        .get("titles")
        .and_then(|t| t.as_array())
        .map(|arr| {
            arr.iter()
                .any(|item| item.get("locked").and_then(|x| x.as_bool()).unwrap_or(false))
        })
        .unwrap_or(false);
    if best_title.is_none() && thumb_time.is_none() {
        return None;
    }
    Some(DeArrowBranding {
        video_id: video_id.to_string(),
        title: best_title,
        thumbnail_time: thumb_time,
        locked,
    })
}

fn trim_cache<T>(map: &mut FxHashMap<String, CacheEntry<T>>) {
    if map.len() > MAX_CACHE {
        let now = Instant::now();
        map.retain(|_, v| v.expires_at > now);
        if map.len() > MAX_CACHE {
            map.clear();
        }
    }
}

fn get_url_bytes(url: &str) -> Result<HttpResponseData, String> {
    http_request("GET", url, &[], &[], HTTP_TIMEOUT, HTTP_TIMEOUT, true, MAX_BODY_BYTES)
}

pub fn fetch_ryd_votes(video_id: &str) -> Result<Option<RydVotes>, String> {
    let vid = video_id.trim();
    if !is_valid_video_id(vid) {
        return Err("invalid YouTube video ID".to_string());
    }
    if let Ok(g) = caches().lock() {
        if let Some(entry) = g.ryd.get(vid) {
            if entry.expires_at > Instant::now() {
                return Ok(entry.value.clone());
            }
        }
    }
    let url = format!("https://returnyoutubedislikeapi.com/votes?videoId={vid}");
    let resp = get_url_bytes(&url)?;
    let (parsed, ttl) = if resp.status == 404 {
        (None, MISS_TTL)
    } else if (200..300).contains(&resp.status) {
        (parse_ryd_json(vid, &resp.body), HIT_TTL)
    } else {
        return Err(format!("RYD HTTP {}", resp.status));
    };
    if let Ok(mut g) = caches().lock() {
        trim_cache(&mut g.ryd);
        g.ryd.insert(
            vid.to_string(),
            CacheEntry {
                expires_at: Instant::now() + ttl,
                value: parsed.clone(),
            },
        );
    }
    Ok(parsed)
}

pub fn fetch_dearrow_branding(video_id: &str) -> Result<Option<DeArrowBranding>, String> {
    let vid = video_id.trim();
    if !is_valid_video_id(vid) {
        return Err("invalid YouTube video ID".to_string());
    }
    if let Ok(g) = caches().lock() {
        if let Some(entry) = g.dearrow.get(vid) {
            if entry.expires_at > Instant::now() {
                return Ok(entry.value.clone());
            }
        }
    }
    let prefix = sha256_prefix4(vid);
    let url = format!("https://sponsor.ajay.app/api/branding/{prefix}?videoID={vid}");
    let resp = get_url_bytes(&url)?;
    let (parsed, ttl) = if resp.status == 404 {
        (None, MISS_TTL)
    } else if (200..300).contains(&resp.status) {
        (parse_dearrow_json(vid, &resp.body), HIT_TTL)
    } else {
        return Err(format!("DeArrow HTTP {}", resp.status));
    };
    if let Ok(mut g) = caches().lock() {
        trim_cache(&mut g.dearrow);
        g.dearrow.insert(
            vid.to_string(),
            CacheEntry {
                expires_at: Instant::now() + ttl,
                value: parsed.clone(),
            },
        );
    }
    Ok(parsed)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn compact_counts_and_parsers() {
        assert_eq!(format_compact_count(999), "999");
        assert_eq!(format_compact_count(1_200), "1.2K");
        assert_eq!(format_compact_count(25_000), "25.0K".replace(".0K", "K"));
        assert_eq!(format_compact_count(1_500_000), "1.5M");

        let ryd = parse_ryd_json(
            "dQw4w9WgXcQ",
            br#"{"likes":500,"dislikes":42,"rating":4.69,"viewCount":10000}"#,
        )
        .unwrap();
        assert_eq!(ryd.dislikes, 42);
        assert_eq!(ryd.dislikes_label, "42");

        let da = parse_dearrow_json(
            "abc12345",
            br#"{"abc12345":{"titles":[{"title":">Clear Title","votes":5,"locked":true}],"thumbnails":[{"timestamp":12.5,"votes":2,"original":false}]}}"#,
        )
        .unwrap();
        assert_eq!(da.title.as_deref(), Some("Clear Title"));
        assert_eq!(da.thumbnail_time, Some(12.5));
        assert!(da.locked);
        assert_eq!(sha256_prefix4("abc12345").len(), 4);
    }
}
