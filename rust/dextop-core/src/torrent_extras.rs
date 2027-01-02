//! BitTorrent Pro extras — clean-room ports inspired by `ikatson/rqbit`
//! (Apache-2.0) and `anefzaoui/misterdownloadmanager` `crates/torrent` (GPL-3.0):
//! - BEP-11 PEX (`ut_pex`) compact peer message encode/decode
//! - BEP-19 WebSeed (`url-list`) extraction
//! - Peer IP Blocklist (`ipfilter.dat` / P2P `label:start-end` binary search)
//! - Curated public trackers list
//! - Watched `.torrent` folder scanner
//! - Minimal RSS/Atom feed parser with regex auto-download filtering

use crate::torrent::{bencode_parse, BencodeValue};
use regex_lite::Regex;
use serde::Serialize;
use std::fs;
use std::net::Ipv4Addr;
use std::path::Path;
use std::sync::{OnceLock, RwLock};

pub const PUBLIC_TRACKERS: &[&str] = &[
    "udp://tracker.opentrackr.org:1337/announce",
    "udp://open.stealth.si:80/announce",
    "udp://tracker.torrent.eu.org:451/announce",
    "udp://open.demonii.com:1337/announce",
    "udp://exodus.desync.com:6969/announce",
    "udp://explodie.org:6969/announce",
    "udp://tracker.tiny-vps.com:6969/announce",
    "https://tracker.tamersunion.org:443/announce",
];

// --- BEP-11 PEX (ut_pex) -----------------------------------------------------

pub fn encode_ut_pex(added: &[(Ipv4Addr, u16)], dropped: &[(Ipv4Addr, u16)]) -> Vec<u8> {
    let mut a_bytes = Vec::with_capacity(added.len() * 6);
    for (ip, port) in added {
        a_bytes.extend_from_slice(&ip.octets());
        a_bytes.extend_from_slice(&port.to_be_bytes());
    }
    let mut d_bytes = Vec::with_capacity(dropped.len() * 6);
    for (ip, port) in dropped {
        d_bytes.extend_from_slice(&ip.octets());
        d_bytes.extend_from_slice(&port.to_be_bytes());
    }
    let mut out = Vec::with_capacity(a_bytes.len() + d_bytes.len() + 32);
    out.extend_from_slice(b"d5:added");
    out.extend_from_slice(a_bytes.len().to_string().as_bytes());
    out.push(b':');
    out.extend_from_slice(&a_bytes);
    out.extend_from_slice(b"7:dropped");
    out.extend_from_slice(d_bytes.len().to_string().as_bytes());
    out.push(b':');
    out.extend_from_slice(&d_bytes);
    out.push(b'e');
    out
}

pub fn decode_ut_pex(payload: &[u8]) -> (Vec<(String, u16)>, Vec<(String, u16)>) {
    let Ok(root) = bencode_parse(payload) else {
        return (Vec::new(), Vec::new());
    };
    let added = root
        .b_string("added")
        .map(crate::torrent_dht::parse_compact_peers)
        .unwrap_or_default();
    let dropped = root
        .b_string("dropped")
        .map(crate::torrent_dht::parse_compact_peers)
        .unwrap_or_default();
    (added, dropped)
}

// --- BEP-19 WebSeed (`url-list`) --------------------------------------------

pub fn extract_webseed_urls(torrent_bytes: &[u8]) -> Vec<String> {
    let Ok(root) = bencode_parse(torrent_bytes) else {
        return Vec::new();
    };
    let mut out = Vec::new();
    if let Some(b) = root.b_string("url-list") {
        if let Ok(s) = std::str::from_utf8(b) {
            if s.starts_with("http://") || s.starts_with("https://") {
                out.push(s.to_string());
            }
        }
    } else if let Some(list) = root.b_list("url-list") {
        for item in list {
            if let BencodeValue::Bytes(b) = item {
                if let Ok(s) = std::str::from_utf8(b) {
                    if s.starts_with("http://") || s.starts_with("https://") {
                        out.push(s.to_string());
                    }
                }
            }
        }
    }
    out
}

// --- IP Blocklist (ipfilter.dat / PeerGuardian P2P ranges) -------------------

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
struct IpRange {
    start: u32,
    end: u32,
}

static BLOCKLIST: OnceLock<RwLock<Vec<IpRange>>> = OnceLock::new();

fn blocklist_lock() -> &'static RwLock<Vec<IpRange>> {
    BLOCKLIST.get_or_init(|| RwLock::new(Vec::new()))
}

fn parse_ipv4_u32(s: &str) -> Option<u32> {
    s.trim().parse::<Ipv4Addr>().ok().map(u32::from)
}

pub fn parse_blocklist(text: &str) -> Vec<(u32, u32)> {
    let mut ranges: Vec<IpRange> = Vec::new();
    for raw in text.lines() {
        let line = raw.trim();
        if line.is_empty() || line.starts_with('#') || line.starts_with("//") {
            continue;
        }
        let range_part = if let Some((_, r)) = line.rsplit_once(':') {
            r.trim()
        } else {
            line.split(',').next().unwrap_or("").trim()
        };
        if let Some((a, b)) = range_part.split_once('-') {
            if let (Some(s), Some(e)) = (parse_ipv4_u32(a), parse_ipv4_u32(b)) {
                let (lo, hi) = if s <= e { (s, e) } else { (e, s) };
                ranges.push(IpRange { start: lo, end: hi });
            }
        } else if let Some((ip_s, prefix_s)) = range_part.split_once('/') {
            if let (Some(ip), Ok(bits)) = (parse_ipv4_u32(ip_s), prefix_s.trim().parse::<u32>()) {
                if bits <= 32 {
                    let mask = if bits == 0 { 0 } else { u32::MAX << (32 - bits) };
                    let start = ip & mask;
                    let end = start | (!mask);
                    ranges.push(IpRange { start, end });
                }
            }
        }
    }
    ranges.sort_unstable_by_key(|r| (r.start, r.end));
    let mut merged: Vec<IpRange> = Vec::with_capacity(ranges.len());
    for r in ranges {
        match merged.last_mut() {
            Some(last) if r.start <= last.end.saturating_add(1) => {
                last.end = last.end.max(r.end);
            }
            _ => merged.push(r),
        }
    }
    merged.into_iter().map(|r| (r.start, r.end)).collect()
}

pub fn load_blocklist_text(text: &str) -> usize {
    let pairs = parse_blocklist(text);
    let n = pairs.len();
    if let Ok(mut g) = blocklist_lock().write() {
        *g = pairs
            .into_iter()
            .map(|(start, end)| IpRange { start, end })
            .collect();
    }
    n
}

pub fn is_ip_blocked(ip_str: &str) -> bool {
    let Some(ip) = parse_ipv4_u32(ip_str) else {
        return false;
    };
    let Ok(g) = blocklist_lock().read() else {
        return false;
    };
    let idx = g.partition_point(|r| r.start <= ip);
    idx > 0 && ip <= g[idx - 1].end
}

// --- Watched `.torrent` folder scanner ---------------------------------------

pub fn scan_watch_dir(dir: &Path) -> Vec<String> {
    let Ok(entries) = fs::read_dir(dir) else {
        return Vec::new();
    };
    let mut out = Vec::new();
    for entry in entries.flatten() {
        let p = entry.path();
        if p.is_file()
            && p.extension()
                .and_then(|e| e.to_str())
                .is_some_and(|e| e.eq_ignore_ascii_case("torrent"))
        {
            out.push(p.to_string_lossy().into_owned());
        }
    }
    out.sort();
    out
}

// --- RSS / Atom feed parser with regex filter -------------------------------

#[derive(Clone, Debug, PartialEq, Eq, Serialize)]
pub struct RssItem {
    pub title: String,
    pub link: String,
}

fn extract_tag(block: &str, tag: &str) -> Option<String> {
    let open = format!("<{tag}");
    let close = format!("</{tag}>");
    let start_idx = block.find(&open)?;
    let after_open = block[start_idx..].find('>')? + start_idx + 1;
    let end_idx = block[after_open..].find(&close)? + after_open;
    let raw = block[after_open..end_idx].trim();
    let stripped = raw
        .strip_prefix("<![CDATA[")
        .and_then(|s| s.strip_suffix("]]>"))
        .unwrap_or(raw)
        .trim();
    (!stripped.is_empty()).then(|| stripped.to_string())
}

pub fn parse_rss_items(xml: &str, filter_regex: Option<&str>) -> Vec<RssItem> {
    let compiled = filter_regex
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .and_then(|s| Regex::new(&format!("(?i){s}")).ok());
    let mut items = Vec::new();
    let mut rest = xml;
    while let Some(pos) = rest.find("<item").or_else(|| rest.find("<entry")) {
        let after = &rest[pos..];
        let close_tag = if after.starts_with("<entry") {
            "</entry>"
        } else {
            "</item>"
        };
        let Some(end) = after.find(close_tag) else {
            break;
        };
        let block = &after[..end + close_tag.len()];
        rest = &after[end + close_tag.len()..];
        let title = extract_tag(block, "title").unwrap_or_default();
        let link = extract_tag(block, "link")
            .or_else(|| {
                let re = Regex::new(r#"url="([^"]+)""#).ok()?;
                re.captures(block)?.get(1).map(|m| m.as_str().to_string())
            })
            .unwrap_or_default();
        if link.is_empty() {
            continue;
        }
        if let Some(re) = compiled.as_ref() {
            if !re.is_match(&title) {
                continue;
            }
        }
        items.push(RssItem { title, link });
    }
    items
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn pex_round_trip_and_blocklist_binary_search() {
        let enc = encode_ut_pex(&[(Ipv4Addr::new(10, 0, 0, 1), 6881)], &[(Ipv4Addr::new(10, 0, 0, 2), 6882)]);
        let (a, d) = decode_ut_pex(&enc);
        assert_eq!(a, vec![("10.0.0.1".to_string(), 6881)]);
        assert_eq!(d, vec![("10.0.0.2".to_string(), 6882)]);

        let n = load_blocklist_text(
            "# comment\nbadpeer:198.51.100.0-198.51.100.50\n192.0.2.0/24\n",
        );
        assert_eq!(n, 2);
        assert!(is_ip_blocked("198.51.100.25"));
        assert!(is_ip_blocked("192.0.2.200"));
        assert!(!is_ip_blocked("203.0.113.5"));
    }

    #[test]
    fn webseed_and_rss_regex_filter() {
        let raw = b"d8:url-listl22:https://cdn.a/file.isoee";
        assert_eq!(extract_webseed_urls(raw), vec!["https://cdn.a/file.iso"]);

        let xml = r#"
            <rss><channel>
                <item><title><![CDATA[Ubuntu 26.04 ISO]]></title><link>magnet:?xt=urn:btih:111</link></item>
                <item><title>Other Release</title><link>magnet:?xt=urn:btih:222</link></item>
            </channel></rss>"#;
        let filtered = parse_rss_items(xml, Some("ubuntu"));
        assert_eq!(filtered.len(), 1);
        assert!(filtered[0].link.contains("111"));
    }
}
