//! Pure-Rust YouTube InnerTube media extractor (aligned with `yt-dlp` 2026/2027
//! client profiles & `TeamNewPipe/NewPipeExtractor` GPL-3.0).
//!
//! Queries `/youtubei/v1/player` with fallback client order:
//! `ANDROID_VR` (1.65.10) -> `IOS` (21.26.4) -> `ANDROID` (21.26.364) -> `TVHTML5`.
//! Zero external Python/yt-dlp/Node binaries required. Adaptive video+audio pairs
//! are merged on Android using built-in `android.media.MediaMuxer`.

use crate::http_io::http_request;
use serde::Serialize;
use std::time::Duration;

const HTTP_TIMEOUT: Duration = Duration::from_secs(12);
const MAX_PLAYER_BYTES: usize = 6 * 1024 * 1024;
const INNERTUBE_PLAYER_URL: &str = "https://www.youtube.com/youtubei/v1/player?prettyPrint=false";

#[derive(Clone, Debug, PartialEq, Eq, Serialize)]
pub struct YtFormat {
    pub itag: i64,
    pub url: String,
    pub mime_type: String,
    pub container: String,
    pub quality_label: String,
    pub height: i64,
    pub fps: i64,
    pub bitrate: i64,
    pub content_length: i64,
    pub has_video: bool,
    pub has_audio: bool,
    pub is_adaptive: bool,
    pub client: String,
}

#[derive(Clone, Debug, Serialize)]
pub struct YtExtractResult {
    pub video_id: String,
    pub title: String,
    pub author: String,
    pub duration_secs: i64,
    pub thumbnail_url: String,
    pub hls_manifest_url: String,
    pub client_used: String,
    pub formats: Vec<YtFormat>,
    pub best_audio_m4a: Option<YtFormat>,
    pub playability_status: String,
    pub error: String,
}

struct ClientSpec {
    name: &'static str,
    version: &'static str,
    ua: &'static str,
    os_name: &'static str,
    os_version: &'static str,
    device_make: Option<&'static str>,
    device_model: Option<&'static str>,
    android_sdk: Option<u32>,
    client_id: &'static str,
}

// Verified against yt-dlp/yt-dlp `_base.py` (2026/2027).
const CLIENTS: &[ClientSpec] = &[
    ClientSpec {
        name: "ANDROID_VR",
        version: "1.65.10",
        ua: "com.google.android.apps.youtube.vr.oculus/1.65.10 (Linux; U; Android 12L; eureka-user Build/SQ3A.220605.009.A1) gzip",
        os_name: "Android",
        os_version: "12L",
        device_make: Some("Oculus"),
        device_model: Some("Quest 3"),
        android_sdk: Some(32),
        client_id: "28",
    },
    ClientSpec {
        name: "IOS",
        version: "21.26.4",
        ua: "com.google.ios.youtube/21.26.4 (iPhone16,2; U; CPU iOS 18_3_2 like Mac OS X;)",
        os_name: "iPhone",
        os_version: "18.3.2.22D82",
        device_make: Some("Apple"),
        device_model: Some("iPhone16,2"),
        android_sdk: None,
        client_id: "5",
    },
    ClientSpec {
        name: "ANDROID",
        version: "21.26.364",
        ua: "com.google.android.youtube/21.26.364 (Linux; U; Android 11) gzip",
        os_name: "Android",
        os_version: "11",
        device_make: None,
        device_model: None,
        android_sdk: Some(30),
        client_id: "3",
    },
    ClientSpec {
        name: "TVHTML5",
        version: "7.20260707.07.00",
        ua: "Mozilla/5.0 (ChromiumStylePlatform) Cobalt/25.lts.30.1034943-gold (unlike Gecko), Unknown_TV_Unknown_0/Unknown (Unknown, Unknown)",
        os_name: "",
        os_version: "",
        device_make: None,
        device_model: None,
        android_sdk: None,
        client_id: "7",
    },
];

/// Extract an 11-char YouTube video ID from watch, shorts, embed, live, or youtu.be URLs.
pub fn extract_video_id(input: &str) -> Option<String> {
    let s = input.trim();
    let is_id = |id: &str| {
        id.len() == 11
            && id
                .bytes()
                .all(|b| b.is_ascii_alphanumeric() || b == b'-' || b == b'_')
    };
    if is_id(s) {
        return Some(s.to_string());
    }
    let no_frag = s.split('#').next().unwrap_or(s);
    let lower = no_frag.to_ascii_lowercase();
    if !(lower.contains("youtube.com") || lower.contains("youtu.be") || lower.contains("youtube-nocookie.com")) {
        return None;
    }
    if let Some((_, query)) = no_frag.split_once('?') {
        for pair in query.split('&') {
            if let Some((k, v)) = pair.split_once('=') {
                if k == "v" && is_id(v) {
                    return Some(v.to_string());
                }
            }
        }
    }
    let path = no_frag
        .split('?')
        .next()
        .unwrap_or(no_frag)
        .split("://")
        .nth(1)
        .and_then(|r| r.split_once('/').map(|(_, p)| p))
        .unwrap_or("");
    let segs: Vec<&str> = path.split('/').filter(|p| !p.is_empty()).collect();
    if lower.contains("youtu.be") {
        return segs.first().copied().filter(|id| is_id(id)).map(|s| s.to_string());
    }
    if segs.len() >= 2 && matches!(segs[0], "shorts" | "embed" | "live" | "v") && is_id(segs[1]) {
        return Some(segs[1].to_string());
    }
    None
}

fn container_from_mime(mime: &str) -> String {
    let base = mime.split(';').next().unwrap_or("").trim().to_ascii_lowercase();
    match base.as_str() {
        "video/mp4" => "mp4",
        "audio/mp4" => "m4a",
        "video/webm" | "audio/webm" => "webm",
        "video/3gpp" => "3gp",
        "audio/mpeg" => "mp3",
        _ => {
            if base.contains("mp4") {
                if base.starts_with("audio/") { "m4a" } else { "mp4" }
            } else if base.contains("webm") {
                "webm"
            } else {
                "mp4"
            }
        }
    }
    .to_string()
}

fn parse_format_item(item: &serde_json::Value, is_adaptive: bool, client: &str) -> Option<YtFormat> {
    // Skip encrypted signatureCipher entries (we cannot decipher without JS player).
    let url = item.get("url").and_then(|v| v.as_str())?;
    if !url.starts_with("https://") && !url.starts_with("http://") {
        return None;
    }
    let mime = item
        .get("mimeType")
        .and_then(|v| v.as_str())
        .unwrap_or("")
        .to_string();
    let has_video = mime.starts_with("video/") || item.get("height").is_some();
    let has_audio = mime.starts_with("audio/")
        || !is_adaptive
        || mime.contains("mp4a")
        || mime.contains("opus");
    let height = item.get("height").and_then(|v| v.as_i64()).unwrap_or(0);
    let fps = item.get("fps").and_then(|v| v.as_i64()).unwrap_or(0);
    let bitrate = item.get("bitrate").and_then(|v| v.as_i64()).unwrap_or(0);
    let quality_label = item
        .get("qualityLabel")
        .and_then(|v| v.as_str())
        .map(|s| s.to_string())
        .unwrap_or_else(|| {
            if has_video && height > 0 {
                format!("{height}p")
            } else if has_audio && !has_video {
                format!("{} kbps audio", (bitrate / 1000).max(1))
            } else {
                item.get("quality")
                    .and_then(|v| v.as_str())
                    .unwrap_or("stream")
                    .to_string()
            }
        });
    let content_length = item
        .get("contentLength")
        .and_then(|v| v.as_str().and_then(|s| s.parse::<i64>().ok()).or_else(|| v.as_i64()))
        .unwrap_or(-1);
    Some(YtFormat {
        itag: item.get("itag").and_then(|v| v.as_i64()).unwrap_or(0),
        url: url.to_string(),
        mime_type: mime.clone(),
        container: container_from_mime(&mime),
        quality_label,
        height,
        fps,
        bitrate,
        content_length,
        has_video,
        has_audio: if is_adaptive { mime.starts_with("audio/") } else { has_audio },
        is_adaptive,
        client: client.to_string(),
    })
}

pub fn parse_player_response(video_id: &str, client: &str, body: &[u8]) -> Option<YtExtractResult> {
    let root: serde_json::Value = serde_json::from_slice(body).ok()?;
    let playability = root
        .get("playabilityStatus")
        .and_then(|p| p.get("status"))
        .and_then(|s| s.as_str())
        .unwrap_or("UNKNOWN")
        .to_string();
    let reason = root
        .get("playabilityStatus")
        .and_then(|p| p.get("reason"))
        .and_then(|s| s.as_str())
        .unwrap_or("")
        .to_string();
    let vd = root.get("videoDetails");
    let title = vd
        .and_then(|d| d.get("title"))
        .and_then(|v| v.as_str())
        .unwrap_or("")
        .to_string();
    let author = vd
        .and_then(|d| d.get("author"))
        .and_then(|v| v.as_str())
        .unwrap_or("")
        .to_string();
    let duration_secs = vd
        .and_then(|d| d.get("lengthSeconds"))
        .and_then(|v| v.as_str().and_then(|s| s.parse::<i64>().ok()).or_else(|| v.as_i64()))
        .unwrap_or(0);
    let thumbnail_url = vd
        .and_then(|d| d.get("thumbnail"))
        .and_then(|t| t.get("thumbnails"))
        .and_then(|a| a.as_array())
        .and_then(|arr| arr.last())
        .and_then(|o| o.get("url"))
        .and_then(|v| v.as_str())
        .unwrap_or("")
        .to_string();

    let sd = root.get("streamingData");
    let hls_manifest_url = sd
        .and_then(|s| s.get("hlsManifestUrl"))
        .and_then(|v| v.as_str())
        .unwrap_or("")
        .to_string();

    let mut formats = Vec::new();
    if let Some(arr) = sd.and_then(|s| s.get("formats")).and_then(|v| v.as_array()) {
        for item in arr {
            if let Some(f) = parse_format_item(item, false, client) {
                formats.push(f);
            }
        }
    }
    if let Some(arr) = sd
        .and_then(|s| s.get("adaptiveFormats"))
        .and_then(|v| v.as_array())
    {
        for item in arr {
            if let Some(f) = parse_format_item(item, true, client) {
                formats.push(f);
            }
        }
    }
    // Sort progressive first, then by height descending, then bitrate descending.
    formats.sort_by(|a, b| {
        b.height
            .cmp(&a.height)
            .then_with(|| (a.has_video && a.has_audio).cmp(&(b.has_video && b.has_audio)).reverse())
            .then_with(|| b.bitrate.cmp(&a.bitrate))
    });
    let best_audio_m4a = formats
        .iter()
        .filter(|f| !f.has_video && f.has_audio && f.container == "m4a")
        .max_by_key(|f| f.bitrate)
        .cloned()
        .or_else(|| {
            formats
                .iter()
                .filter(|f| !f.has_video && f.has_audio)
                .max_by_key(|f| f.bitrate)
                .cloned()
        });

    Some(YtExtractResult {
        video_id: video_id.to_string(),
        title,
        author,
        duration_secs,
        thumbnail_url,
        hls_manifest_url,
        client_used: client.to_string(),
        formats,
        best_audio_m4a,
        playability_status: playability,
        error: reason,
    })
}

fn build_player_payload(video_id: &str, c: &ClientSpec) -> Vec<u8> {
    let mut client_obj = serde_json::json!({
        "clientName": c.name,
        "clientVersion": c.version,
        "hl": "en",
        "gl": "US",
    });
    if !c.os_name.is_empty() {
        client_obj["osName"] = serde_json::json!(c.os_name);
    }
    if !c.os_version.is_empty() {
        client_obj["osVersion"] = serde_json::json!(c.os_version);
    }
    if let Some(m) = c.device_make {
        client_obj["deviceMake"] = serde_json::json!(m);
    }
    if let Some(m) = c.device_model {
        client_obj["deviceModel"] = serde_json::json!(m);
    }
    if let Some(sdk) = c.android_sdk {
        client_obj["androidSdkVersion"] = serde_json::json!(sdk);
    }
    serde_json::json!({
        "context": { "client": client_obj },
        "videoId": video_id,
        "contentCheckOk": true,
        "racyCheckOk": true,
    })
    .to_string()
    .into_bytes()
}

/// Extract playable YouTube streams by trying `ANDROID_VR` -> `IOS` -> `ANDROID` -> `TVHTML5`.
pub fn extract(url_or_id: &str, cookie_header: &str) -> Result<YtExtractResult, String> {
    let video_id = extract_video_id(url_or_id)
        .ok_or_else(|| "Not a valid YouTube URL or video ID".to_string())?;
    let mut last_err = String::new();
    let mut best_empty: Option<YtExtractResult> = None;

    for client in CLIENTS {
        let body = build_player_payload(&video_id, client);
        let mut headers = vec![
            ("Content-Type".to_string(), "application/json".to_string()),
            ("User-Agent".to_string(), client.ua.to_string()),
            ("X-YouTube-Client-Name".to_string(), client.client_id.to_string()),
            ("X-YouTube-Client-Version".to_string(), client.version.to_string()),
            ("Origin".to_string(), "https://www.youtube.com".to_string()),
        ];
        // ANDROID_VR ignores cookies; only send session cookies to TVHTML5/IOS if present.
        if !cookie_header.trim().is_empty() && client.name != "ANDROID_VR" {
            headers.push(("Cookie".to_string(), cookie_header.trim().to_string()));
        }
        let resp = match http_request(
            "POST",
            INNERTUBE_PLAYER_URL,
            &headers,
            &body,
            HTTP_TIMEOUT,
            HTTP_TIMEOUT,
            true,
            MAX_PLAYER_BYTES,
        ) {
            Ok(r) => r,
            Err(e) => {
                last_err = e;
                continue;
            }
        };
        if !(200..300).contains(&resp.status) {
            last_err = format!("{} HTTP {}", client.name, resp.status);
            continue;
        }
        if let Some(parsed) = parse_player_response(&video_id, client.name, &resp.body) {
            if !parsed.formats.is_empty() || !parsed.hls_manifest_url.is_empty() {
                return Ok(parsed);
            }
            if !parsed.error.is_empty() {
                last_err = parsed.error.clone();
            }
            if best_empty.is_none() {
                best_empty = Some(parsed);
            }
        }
    }
    if let Some(mut empty) = best_empty {
        if empty.error.is_empty() {
            empty.error = if last_err.is_empty() {
                "No direct URLs returned (YouTube may require live browser stream capture)".to_string()
            } else {
                last_err
            };
        }
        return Ok(empty);
    }
    Err(if last_err.is_empty() {
        "YouTube extraction failed across all InnerTube clients".to_string()
    } else {
        last_err
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn extracts_video_ids_from_all_youtube_urls() {
        assert_eq!(extract_video_id("https://www.youtube.com/watch?v=dQw4w9WgXcQ&t=5s").as_deref(), Some("dQw4w9WgXcQ"));
        assert_eq!(extract_video_id("https://youtu.be/dQw4w9WgXcQ?si=abc").as_deref(), Some("dQw4w9WgXcQ"));
        assert_eq!(extract_video_id("https://www.youtube.com/shorts/dQw4w9WgXcQ").as_deref(), Some("dQw4w9WgXcQ"));
        assert_eq!(extract_video_id("https://m.youtube.com/live/dQw4w9WgXcQ").as_deref(), Some("dQw4w9WgXcQ"));
        assert_eq!(extract_video_id("https://vimeo.com/123456"), None);
    }

    #[test]
    fn parses_progressive_and_adaptive_formats() {
        let sample = br#"{
            "playabilityStatus": {"status": "OK"},
            "videoDetails": {
                "title": "Sample Video",
                "author": "Tester",
                "lengthSeconds": "120",
                "thumbnail": {"thumbnails": [{"url": "https://i.ytimg.com/vi/x/hqdefault.jpg"}]}
            },
            "streamingData": {
                "formats": [
                    {"itag": 18, "url": "https://rr1.googlevideo.com/v18", "mimeType": "video/mp4; codecs=\"avc1\"", "qualityLabel": "360p", "height": 360, "bitrate": 500000, "contentLength": "1000"}
                ],
                "adaptiveFormats": [
                    {"itag": 137, "url": "https://rr1.googlevideo.com/v137", "mimeType": "video/mp4; codecs=\"avc1\"", "qualityLabel": "1080p", "height": 1080, "fps": 30, "bitrate": 4000000},
                    {"itag": 140, "url": "https://rr1.googlevideo.com/a140", "mimeType": "audio/mp4; codecs=\"mp4a.40.2\"", "bitrate": 128000}
                ]
            }
        }"#;
        let res = parse_player_response("dQw4w9WgXcQ", "ANDROID_VR", sample).unwrap();
        assert_eq!(res.title, "Sample Video");
        assert_eq!(res.duration_secs, 120);
        assert_eq!(res.formats.len(), 3);
        assert_eq!(res.formats[0].height, 1080);
        assert_eq!(res.best_audio_m4a.unwrap().itag, 140);
    }
}
