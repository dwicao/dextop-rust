//! Pure-Rust DASH (`.mpd`) manifest parser & downloader (inspired by
//! `emarsden/dash-mpd-cli` & `clitic/vsd`).
//!
//! Extracts video/audio `Representation` tracks with `BaseURL` or
//! `SegmentTemplate` (`$Number$` / `$RepresentationID$`), rejects DRM
//! `ContentProtection` streams honestly, and downloads init + segments cleanly.

use crate::http_io::http_request;
use crate::media_hls::resolve_relative_url;
use serde::Serialize;
use std::fs::{self, File};
use std::io::Write;
use std::path::Path;
use std::time::Duration;

const TIMEOUT: Duration = Duration::from_secs(15);
const MAX_MPD_BYTES: usize = 4 * 1024 * 1024;
const MAX_SEGMENT_BYTES: usize = 64 * 1024 * 1024;

#[derive(Clone, Debug, PartialEq, Eq, Serialize)]
pub struct DashTrack {
    pub id: String,
    pub mime_type: String,
    pub codecs: String,
    pub width: i64,
    pub height: i64,
    pub bandwidth: i64,
    pub base_url: Option<String>,
    pub init_url: Option<String>,
    pub media_template: Option<String>,
    pub start_number: i64,
    pub label: String,
}

#[derive(Clone, Debug, Serialize)]
pub struct DashParsed {
    pub drm_protected: bool,
    pub tracks: Vec<DashTrack>,
}

fn xml_attr(tag: &str, name: &str) -> Option<String> {
    let needle = format!("{name}=\"");
    let pos = tag.find(&needle)?;
    let rest = &tag[pos + needle.len()..];
    let end = rest.find('"')?;
    Some(rest[..end].replace("&amp;", "&"))
}

fn tag_text(block: &str, tag_name: &str) -> Option<String> {
    let open = format!("<{tag_name}");
    let close = format!("</{tag_name}>");
    let s = block.find(&open)?;
    let after = block[s..].find('>')? + s + 1;
    let e = block[after..].find(&close)? + after;
    let val = block[after..e].trim().replace("&amp;", "&");
    (!val.is_empty()).then_some(val)
}

pub fn parse_mpd(base_url: &str, xml: &str) -> DashParsed {
    let low = xml.to_ascii_lowercase();
    let drm_protected = low.contains("contentprotection")
        && (low.contains("widevine")
            || low.contains("playready")
            || low.contains("fairplay")
            || low.contains("edef8ba9-79d6-4ace-a3c8-27dcd51d21ed"));
    let mut tracks = Vec::new();
    let mut rest = xml;
    while let Some(pos) = rest.find("<AdaptationSet") {
        let after = &rest[pos..];
        let Some(end) = after.find("</AdaptationSet>") else {
            break;
        };
        let aset = &after[..end];
        rest = &after[end + 16..];
        let aset_open_end = aset.find('>').unwrap_or(0);
        let aset_open = &aset[..aset_open_end];
        let aset_mime = xml_attr(aset_open, "mimeType").unwrap_or_default();
        let aset_tmpl = aset.find("<SegmentTemplate").and_then(|tp| {
            let te = aset[tp..].find('>')? + tp + 1;
            Some(&aset[tp..te])
        });
        let aset_init = aset_tmpl.and_then(|t| xml_attr(t, "initialization"));
        let aset_media = aset_tmpl.and_then(|t| xml_attr(t, "media"));
        let aset_start = aset_tmpl
            .and_then(|t| xml_attr(t, "startNumber"))
            .and_then(|v| v.parse::<i64>().ok())
            .unwrap_or(1);

        let mut r_rest = aset;
        while let Some(rpos) = r_rest.find("<Representation") {
            let r_after = &r_rest[rpos..];
            let open_end = r_after.find('>').unwrap_or(r_after.len());
            let open_tag = &r_after[..open_end];
            let self_closed = open_end > 0 && r_after.as_bytes()[open_end - 1] == b'/';
            let r_block = if self_closed {
                r_rest = &r_after[open_end + 1..];
                &r_after[..open_end + 1]
            } else if let Some(rend) = r_after.find("</Representation>") {
                r_rest = &r_after[rend + 17..];
                &r_after[..rend]
            } else {
                break;
            };

            let id = xml_attr(open_tag, "id").unwrap_or_default();
            let mime = xml_attr(open_tag, "mimeType").unwrap_or_else(|| aset_mime.clone());
            let codecs = xml_attr(open_tag, "codecs").unwrap_or_default();
            let width = xml_attr(open_tag, "width").and_then(|v| v.parse().ok()).unwrap_or(0);
            let height = xml_attr(open_tag, "height").and_then(|v| v.parse().ok()).unwrap_or(0);
            let bandwidth = xml_attr(open_tag, "bandwidth").and_then(|v| v.parse().ok()).unwrap_or(0);
            let rep_base = tag_text(r_block, "BaseURL").map(|u| resolve_relative_url(base_url, &u));
            let rep_tmpl = r_block.find("<SegmentTemplate").and_then(|tp| {
                let te = r_block[tp..].find('>')? + tp + 1;
                Some(&r_block[tp..te])
            });
            let init_raw = rep_tmpl
                .and_then(|t| xml_attr(t, "initialization"))
                .or_else(|| aset_init.clone());
            let media_raw = rep_tmpl
                .and_then(|t| xml_attr(t, "media"))
                .or_else(|| aset_media.clone());
            let start_number = rep_tmpl
                .and_then(|t| xml_attr(t, "startNumber"))
                .and_then(|v| v.parse().ok())
                .unwrap_or(aset_start);

            let init_url = init_raw.map(|u| {
                resolve_relative_url(base_url, &u.replace("$RepresentationID$", &id))
            });
            let media_template = media_raw.map(|u| {
                resolve_relative_url(base_url, &u.replace("$RepresentationID$", &id))
            });
            let label = if height > 0 {
                format!("{height}p ({} kbps)", bandwidth / 1000)
            } else {
                format!("audio ({} kbps)", bandwidth / 1000)
            };
            tracks.push(DashTrack {
                id,
                mime_type: mime,
                codecs,
                width,
                height,
                bandwidth,
                base_url: rep_base,
                init_url,
                media_template,
                start_number,
                label,
            });
        }
    }
    tracks.sort_by(|a, b| b.height.cmp(&a.height).then_with(|| b.bandwidth.cmp(&a.bandwidth)));
    DashParsed {
        drm_protected,
        tracks,
    }
}

pub fn fetch_and_parse(url: &str, headers: &[(String, String)]) -> Result<DashParsed, String> {
    let resp = http_request("GET", url, headers, &[], TIMEOUT, TIMEOUT, true, MAX_MPD_BYTES)?;
    if !(200..300).contains(&resp.status) {
        return Err(format!("DASH HTTP {}", resp.status));
    }
    let xml = String::from_utf8_lossy(&resp.body);
    Ok(parse_mpd(url, &xml))
}

/// Download a DASH track defined by a `BaseURL` or numbered `SegmentTemplate`.
pub fn download_track(
    track: &DashTrack,
    output_path: &str,
    headers: &[(String, String)],
    max_segments: usize,
) -> Result<u64, String> {
    let out_p = Path::new(output_path);
    if let Some(parent) = out_p.parent() {
        let _ = fs::create_dir_all(parent);
    }
    let tmp = out_p.with_file_name(format!(
        "{}.dash.tmp",
        out_p.file_name().unwrap_or_default().to_string_lossy()
    ));
    let res = (|| -> Result<u64, String> {
        let mut f = File::create(&tmp).map_err(|e| e.to_string())?;
        let mut total = 0u64;
        if let Some(base) = &track.base_url {
            let r = http_request("GET", base, headers, &[], TIMEOUT, TIMEOUT, true, MAX_SEGMENT_BYTES)?;
            if !(200..300).contains(&r.status) {
                return Err(format!("DASH BaseURL HTTP {}", r.status));
            }
            f.write_all(&r.body).map_err(|e| e.to_string())?;
            total += r.body.len() as u64;
        } else {
            if let Some(init) = &track.init_url {
                let r = http_request("GET", init, headers, &[], TIMEOUT, TIMEOUT, true, MAX_SEGMENT_BYTES)?;
                if !(200..300).contains(&r.status) {
                    return Err(format!("DASH init HTTP {}", r.status));
                }
                f.write_all(&r.body).map_err(|e| e.to_string())?;
                total += r.body.len() as u64;
            }
            let Some(tmpl) = &track.media_template else {
                return Err("DASH track missing BaseURL and SegmentTemplate media".to_string());
            };
            let cap = max_segments.clamp(1, 4000);
            for i in 0..cap {
                let seg_url = tmpl.replace("$Number$", &(track.start_number + i as i64).to_string());
                let r = http_request("GET", &seg_url, headers, &[], TIMEOUT, TIMEOUT, true, MAX_SEGMENT_BYTES)?;
                if r.status == 404 {
                    break;
                }
                if !(200..300).contains(&r.status) {
                    return Err(format!("DASH segment {i} HTTP {}", r.status));
                }
                f.write_all(&r.body).map_err(|e| e.to_string())?;
                total += r.body.len() as u64;
            }
        }
        f.sync_data().map_err(|e| e.to_string())?;
        Ok(total)
    })();
    match res {
        Ok(bytes) => {
            fs::rename(&tmp, out_p).map_err(|e| e.to_string())?;
            Ok(bytes)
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
    fn parses_base_url_template_and_drm() {
        let mpd = r#"<MPD>
          <AdaptationSet mimeType="video/mp4">
            <SegmentTemplate initialization="init_$RepresentationID$.mp4" media="seg_$RepresentationID$_$Number$.m4s" startNumber="1"/>
            <Representation id="1080" width="1920" height="1080" bandwidth="5000000" codecs="avc1"/>
          </AdaptationSet>
          <AdaptationSet mimeType="audio/mp4">
            <Representation id="a1" bandwidth="128000" codecs="mp4a"><BaseURL>audio.m4a</BaseURL></Representation>
          </AdaptationSet>
        </MPD>"#;
        let p = parse_mpd("https://cdn.test/v/manifest.mpd", mpd);
        assert!(!p.drm_protected);
        assert_eq!(p.tracks.len(), 2);
        assert_eq!(p.tracks[0].height, 1080);
        assert_eq!(p.tracks[0].init_url.as_deref(), Some("https://cdn.test/v/init_1080.mp4"));
        assert_eq!(p.tracks[1].base_url.as_deref(), Some("https://cdn.test/v/audio.m4a"));

        let drm = "<MPD><ContentProtection schemeIdUri=\"urn:uuid:edef8ba9-79d6-4ace-a3c8-27dcd51d21ed\"/></MPD>";
        assert!(parse_mpd("https://x/m.mpd", drm).drm_protected);
    }
}
