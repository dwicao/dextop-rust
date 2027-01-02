//! Pure-Rust HLS (`.m3u8`) parser & segmented downloader (inspired by
//! `clitic/vsd` & `includeamin/m3u8-parser`).
//!
//! Supports master playlists (variant resolution/bandwidth selection), media
//! playlists (`.ts` and fMP4 `.m4s` with `EXT-X-MAP`), relative URL resolution,
//! and live DRM refusal (`SAMPLE-AES` / FairPlay / Widevine).

use crate::http_io::http_request;
use serde::Serialize;
use std::fs::{self, File};
use std::io::Write;
use std::path::Path;
use std::time::Duration;

const TIMEOUT: Duration = Duration::from_secs(15);
const MAX_PLAYLIST_BYTES: usize = 4 * 1024 * 1024;
const MAX_SEGMENT_BYTES: usize = 64 * 1024 * 1024;
const MAX_SEGMENTS: usize = 8000;

#[derive(Clone, Debug, PartialEq, Eq, Serialize)]
pub struct HlsVariant {
    pub url: String,
    pub bandwidth: u64,
    pub resolution: String,
    pub codecs: String,
    pub label: String,
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize)]
pub struct HlsParsed {
    pub is_master: bool,
    pub variants: Vec<HlsVariant>,
    pub init_url: Option<String>,
    pub segment_count: usize,
    pub drm_protected: bool,
    pub extension: String,
}

pub fn resolve_relative_url(base: &str, reference: &str) -> String {
    let r = reference.trim();
    if r.starts_with("http://") || r.starts_with("https://") {
        return r.to_string();
    }
    let no_frag = base.split('#').next().unwrap_or(base);
    let no_query = no_frag.split('?').next().unwrap_or(no_frag);
    let Some((scheme, rest)) = no_query.split_once("://") else {
        return r.to_string();
    };
    if let Some(stripped) = r.strip_prefix("//") {
        return format!("{scheme}://{stripped}");
    }
    let origin_end = rest.find('/').unwrap_or(rest.len());
    let origin = format!("{scheme}://{}", &rest[..origin_end]);
    if r.starts_with('/') {
        return format!("{origin}{r}");
    }
    let path_part = &rest[origin_end..];
    let dir = match path_part.rfind('/') {
        Some(idx) => &path_part[..=idx],
        None => "/",
    };
    format!("{origin}{dir}{r}")
}

fn attr_value(attrs: &str, key: &str) -> Option<String> {
    let needle = format!("{key}=");
    let pos = attrs.find(&needle)?;
    let rest = &attrs[pos + needle.len()..];
    if let Some(quoted) = rest.strip_prefix('"') {
        let end = quoted.find('"')?;
        Some(quoted[..end].to_string())
    } else {
        let end = rest.find(',').unwrap_or(rest.len());
        Some(rest[..end].trim().to_string())
    }
}

pub fn parse_m3u8(base_url: &str, text: &str) -> (HlsParsed, Vec<String>) {
    let mut variants = Vec::new();
    let mut segments = Vec::new();
    let mut init_url: Option<String> = None;
    let mut drm_protected = false;
    let mut pending_inf: Option<String> = None;
    let mut is_master = false;

    for raw in text.lines() {
        let line = raw.trim();
        if line.is_empty() {
            continue;
        }
        if let Some(attrs) = line.strip_prefix("#EXT-X-STREAM-INF:") {
            is_master = true;
            pending_inf = Some(attrs.to_string());
            continue;
        }
        if let Some(attrs) = line.strip_prefix("#EXT-X-KEY:") {
            let method = attr_value(attrs, "METHOD").unwrap_or_default().to_ascii_uppercase();
            if method.contains("SAMPLE-AES") || method.contains("CENC") || method.contains("FAIRPLAY") {
                drm_protected = true;
            }
            continue;
        }
        if let Some(attrs) = line.strip_prefix("#EXT-X-MAP:") {
            if let Some(uri) = attr_value(attrs, "URI") {
                init_url = Some(resolve_relative_url(base_url, &uri));
            }
            continue;
        }
        if line.starts_with('#') {
            continue;
        }
        let resolved = resolve_relative_url(base_url, line);
        if let Some(attrs) = pending_inf.take() {
            let bandwidth = attr_value(&attrs, "BANDWIDTH")
                .and_then(|v| v.parse::<u64>().ok())
                .unwrap_or(0);
            let resolution = attr_value(&attrs, "RESOLUTION").unwrap_or_default();
            let codecs = attr_value(&attrs, "CODECS").unwrap_or_default();
            let label = if !resolution.is_empty() {
                format!("{resolution} ({} kbps)", bandwidth / 1000)
            } else {
                format!("{} kbps", bandwidth / 1000)
            };
            variants.push(HlsVariant {
                url: resolved,
                bandwidth,
                resolution,
                codecs,
                label,
            });
        } else if segments.len() < MAX_SEGMENTS {
            segments.push(resolved);
        }
    }
    variants.sort_by(|a, b| b.bandwidth.cmp(&a.bandwidth));
    let extension = if init_url.is_some() { "mp4" } else { "ts" }.to_string();
    let parsed = HlsParsed {
        is_master,
        variants,
        init_url,
        segment_count: segments.len(),
        drm_protected,
        extension,
    };
    (parsed, segments)
}

pub fn fetch_and_parse(url: &str, headers: &[(String, String)]) -> Result<HlsParsed, String> {
    let resp = http_request("GET", url, headers, &[], TIMEOUT, TIMEOUT, true, MAX_PLAYLIST_BYTES)?;
    if !(200..300).contains(&resp.status) {
        return Err(format!("HLS HTTP {}", resp.status));
    }
    let text = String::from_utf8_lossy(&resp.body);
    let (parsed, _) = parse_m3u8(url, &text);
    Ok(parsed)
}

/// Download an HLS media playlist (resolving master -> highest variant if needed)
/// sequentially into `output_path` via a temp file + atomic rename.
pub fn download_hls(
    url: &str,
    output_path: &str,
    headers: &[(String, String)],
) -> Result<(usize, u64), String> {
    let resp = http_request("GET", url, headers, &[], TIMEOUT, TIMEOUT, true, MAX_PLAYLIST_BYTES)?;
    if !(200..300).contains(&resp.status) {
        return Err(format!("HLS HTTP {}", resp.status));
    }
    let text = String::from_utf8_lossy(&resp.body).into_owned();
    let (mut parsed, mut segments) = parse_m3u8(url, &text);
    if parsed.drm_protected {
        return Err("DRM-protected HLS streams are not supported".to_string());
    }
    if parsed.is_master {
        let best = parsed
            .variants
            .first()
            .ok_or_else(|| "Master HLS playlist has no variants".to_string())?
            .url
            .clone();
        let sub = http_request("GET", &best, headers, &[], TIMEOUT, TIMEOUT, true, MAX_PLAYLIST_BYTES)?;
        if !(200..300).contains(&sub.status) {
            return Err(format!("HLS variant HTTP {}", sub.status));
        }
        let sub_text = String::from_utf8_lossy(&sub.body);
        let (p2, s2) = parse_m3u8(&best, &sub_text);
        parsed = p2;
        segments = s2;
        if parsed.drm_protected {
            return Err("DRM-protected HLS variant is not supported".to_string());
        }
    }
    if segments.is_empty() {
        return Err("HLS playlist contains no media segments".to_string());
    }

    let out_p = Path::new(output_path);
    if let Some(parent) = out_p.parent() {
        let _ = fs::create_dir_all(parent);
    }
    let tmp = out_p.with_file_name(format!(
        "{}.hls.tmp",
        out_p.file_name().unwrap_or_default().to_string_lossy()
    ));
    let res = (|| -> Result<(usize, u64), String> {
        let mut f = File::create(&tmp).map_err(|e| format!("create temp failed: {e}"))?;
        let mut total_bytes = 0u64;
        if let Some(init) = &parsed.init_url {
            let r = http_request("GET", init, headers, &[], TIMEOUT, TIMEOUT, true, MAX_SEGMENT_BYTES)?;
            if !(200..300).contains(&r.status) {
                return Err(format!("HLS init segment HTTP {}", r.status));
            }
            f.write_all(&r.body).map_err(|e| e.to_string())?;
            total_bytes += r.body.len() as u64;
        }
        for (i, seg_url) in segments.iter().enumerate() {
            let r = http_request("GET", seg_url, headers, &[], TIMEOUT, TIMEOUT, true, MAX_SEGMENT_BYTES)?;
            if !(200..300).contains(&r.status) {
                return Err(format!("HLS segment {i} HTTP {}", r.status));
            }
            f.write_all(&r.body).map_err(|e| e.to_string())?;
            total_bytes += r.body.len() as u64;
        }
        f.sync_data().map_err(|e| e.to_string())?;
        Ok((segments.len(), total_bytes))
    })();
    match res {
        Ok(stats) => {
            fs::rename(&tmp, out_p).map_err(|e| e.to_string())?;
            Ok(stats)
        }
        Err(e) => {
            let _ = fs::remove_file(&tmp);
            Err(e)
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_master_and_media_playlists_and_detects_drm() {
        let master = "\
#EXTM3U\n\
#EXT-X-STREAM-INF:BANDWIDTH=800000,RESOLUTION=640x360,CODECS=\"avc1\"\n\
low/index.m3u8\n\
#EXT-X-STREAM-INF:BANDWIDTH=4500000,RESOLUTION=1920x1080,CODECS=\"avc1\"\n\
/hd/index.m3u8\n";
        let (p, _) = parse_m3u8("https://cdn.test/live/master.m3u8", master);
        assert!(p.is_master);
        assert_eq!(p.variants.len(), 2);
        assert_eq!(p.variants[0].url, "https://cdn.test/hd/index.m3u8");
        assert_eq!(p.variants[1].url, "https://cdn.test/live/low/index.m3u8");

        let media = "\
#EXTM3U\n\
#EXT-X-MAP:URI=\"init.mp4\"\n\
#EXTINF:4.0,\n\
seg0.m4s\n\
#EXTINF:4.0,\n\
seg1.m4s\n";
        let (pm, segs) = parse_m3u8("https://cdn.test/hd/index.m3u8", media);
        assert!(!pm.is_master);
        assert_eq!(pm.extension, "mp4");
        assert_eq!(pm.init_url.as_deref(), Some("https://cdn.test/hd/init.mp4"));
        assert_eq!(segs.len(), 2);

        let drm = "#EXTM3U\n#EXT-X-KEY:METHOD=SAMPLE-AES,URI=\"skd://x\"\nseg.ts\n";
        let (pd, _) = parse_m3u8("https://cdn.test/d.m3u8", drm);
        assert!(pd.drm_protected);
    }
}
