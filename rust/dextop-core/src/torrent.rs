//! Port of the pure BitTorrent logic from Kotlin: `Bencode`, `MagnetLink`,
//! `TorrentMetainfo`, `PiecePicker`, and the `TrackerClient` UDP/compact
//! wire formats. Socket transport and session management stay in the
//! Kotlin shell; this module owns the byte formats and piece selection.

use std::collections::HashSet;
use std::sync::Mutex;

use crate::sha1::{hex_to_bytes, sha1, to_hex};
use crate::url_resolver::{percent_decode, url_decode_java};

fn lock_ok<T>(m: &Mutex<T>) -> std::sync::MutexGuard<'_, T> {
    m.lock().unwrap_or_else(|e| e.into_inner())
}

// --- Bencode ---------------------------------------------------------------

#[derive(Debug, Clone, PartialEq)]
pub enum BencodeValue {
    Int(i64),
    Bytes(Vec<u8>),
    List(Vec<BencodeValue>),
    Dict(Vec<(String, BencodeValue)>),
}

impl BencodeValue {
    pub fn as_dict(&self) -> Option<&Vec<(String, BencodeValue)>> {
        match self {
            BencodeValue::Dict(d) => Some(d),
            _ => None,
        }
    }
    pub fn b_string(&self, key: &str) -> Option<&[u8]> {
        self.as_dict()?
            .iter()
            .find(|(k, _)| k == key)
            .and_then(|(_, v)| match v {
                BencodeValue::Bytes(b) => Some(b.as_slice()),
                _ => None,
            })
    }
    pub fn b_long(&self, key: &str) -> Option<i64> {
        self.as_dict()?
            .iter()
            .find(|(k, _)| k == key)
            .and_then(|(_, v)| match v {
                BencodeValue::Int(n) => Some(*n),
                _ => None,
            })
    }
    pub fn b_map(&self, key: &str) -> Option<&BencodeValue> {
        self.as_dict()?
            .iter()
            .find(|(k, _)| k == key)
            .map(|(_, v)| v)
            .filter(|v| v.as_dict().is_some())
    }
    pub fn b_list(&self, key: &str) -> Option<&Vec<BencodeValue>> {
        self.as_dict()?
            .iter()
            .find(|(k, _)| k == key)
            .and_then(|(_, v)| match v {
                BencodeValue::List(l) => Some(l),
                _ => None,
            })
    }
}

pub fn utf8_or_null(bytes: &[u8]) -> Option<String> {
    let s = String::from_utf8_lossy(bytes).into_owned();
    if s.trim().is_empty() {
        None
    } else {
        Some(s)
    }
}

fn dict_get<'a>(dict: &'a [(String, BencodeValue)], key: &str) -> Option<&'a BencodeValue> {
    dict.iter().find(|(k, _)| k == key).map(|(_, v)| v)
}

pub fn bencode_parse(data: &[u8]) -> Result<BencodeValue, String> {
    let (value, consumed) = bencode_parse_prefix(data, 0)?;
    if consumed != data.len() {
        return Err("Trailing bytes after bencoded value".to_string());
    }
    Ok(value)
}

pub fn bencode_parse_prefix(data: &[u8], offset: usize) -> Result<(BencodeValue, usize), String> {
    let mut parser = Parser { data, pos: offset };
    let value = parser.parse_value(0)?;
    Ok((value, parser.pos))
}

struct Parser<'a> {
    data: &'a [u8],
    pos: usize,
}

impl Parser<'_> {
    fn parse_value(&mut self, depth: usize) -> Result<BencodeValue, String> {
        if depth > 100 {
            return Err("Bencode nesting too deep".to_string());
        }
        if self.pos >= self.data.len() {
            return Err("Unexpected end of bencoded data".to_string());
        }
        match self.data[self.pos] {
            b'i' => self.parse_integer(),
            b'l' => self.parse_list(depth),
            b'd' => self.parse_dict(depth),
            b'0'..=b'9' => Ok(BencodeValue::Bytes(self.parse_string()?)),
            other => Err(format!(
                "Invalid bencode prefix at {}: {}",
                self.pos, other as char
            )),
        }
    }

    fn parse_integer(&mut self) -> Result<BencodeValue, String> {
        self.pos += 1;
        let end = self.find_byte(b'e').ok_or("Unterminated bencode integer")?;
        let text = std::str::from_utf8(&self.data[self.pos..end])
            .map_err(|_| "Invalid bencode integer encoding".to_string())?;
        self.pos = end + 1;
        if text.is_empty()
            || text == "-0"
            || text.starts_with('+')
            || (text.len() > 1 && text.starts_with('0'))
            || (text.len() > 2 && text.starts_with("-0"))
        {
            return Err(format!("Non-canonical bencode integer: {text}"));
        }
        text.parse::<i64>()
            .map(BencodeValue::Int)
            .map_err(|_| format!("Invalid bencode integer: {text}"))
    }

    fn parse_string(&mut self) -> Result<Vec<u8>, String> {
        let colon = self.find_byte(b':').ok_or("Missing ':' in bencode string")?;
        let len_text = std::str::from_utf8(&self.data[self.pos..colon])
            .map_err(|_| "Invalid bencode string length encoding".to_string())?;
        if len_text.is_empty()
            || !len_text.bytes().all(|b| b.is_ascii_digit())
            || (len_text.len() > 1 && len_text.starts_with('0'))
        {
            return Err("Invalid bencode string length".to_string());
        }
        let length: usize = len_text
            .parse()
            .map_err(|_| "Invalid bencode string length".to_string())?;
        let start = colon + 1;
        if start > self.data.len() || length > self.data.len() - start {
            return Err("Bencode string overruns input".to_string());
        }
        self.pos = start + length;
        Ok(self.data[start..start + length].to_vec())
    }

    fn parse_list(&mut self, depth: usize) -> Result<BencodeValue, String> {
        self.pos += 1;
        let mut out = Vec::new();
        loop {
            if self.pos >= self.data.len() {
                return Err("Unterminated bencode list".to_string());
            }
            if self.data[self.pos] == b'e' {
                self.pos += 1;
                return Ok(BencodeValue::List(out));
            }
            out.push(self.parse_value(depth + 1)?);
        }
    }

    fn parse_dict(&mut self, depth: usize) -> Result<BencodeValue, String> {
        self.pos += 1;
        let mut out = Vec::new();
        let mut seen_keys: HashSet<Vec<u8>> = HashSet::new();
        loop {
            if self.pos >= self.data.len() {
                return Err("Unterminated bencode dict".to_string());
            }
            if self.data[self.pos] == b'e' {
                self.pos += 1;
                return Ok(BencodeValue::Dict(out));
            }
            let key_bytes = self.parse_string()?;
            if !seen_keys.insert(key_bytes.clone()) {
                return Err("Duplicate bencode dict key".to_string());
            }
            let key = String::from_utf8_lossy(&key_bytes).into_owned();
            let value = self.parse_value(depth + 1)?;
            out.push((key, value));
        }
    }

    fn find_byte(&self, needle: u8) -> Option<usize> {
        (self.pos..self.data.len()).find(|&i| self.data[i] == needle)
    }
}

pub fn bencode_encode(value: &BencodeValue) -> Vec<u8> {
    let mut out = Vec::new();
    encode_into(value, &mut out);
    out
}

fn encode_into(value: &BencodeValue, out: &mut Vec<u8>) {
    match value {
        BencodeValue::Int(n) => {
            out.push(b'i');
            out.extend_from_slice(n.to_string().as_bytes());
            out.push(b'e');
        }
        BencodeValue::Bytes(b) => {
            out.extend_from_slice(b.len().to_string().as_bytes());
            out.push(b':');
            out.extend_from_slice(b);
        }
        BencodeValue::List(items) => {
            out.push(b'l');
            for item in items {
                encode_into(item, out);
            }
            out.push(b'e');
        }
        BencodeValue::Dict(entries) => {
            out.push(b'd');
            let mut sorted: Vec<(&[u8], &BencodeValue)> = entries
                .iter()
                .map(|(k, v)| (k.as_bytes(), v))
                .collect();
            sorted.sort_by(|a, b| a.0.cmp(b.0));
            for (key, v) in sorted {
                out.extend_from_slice(key.len().to_string().as_bytes());
                out.push(b':');
                out.extend_from_slice(key);
                encode_into(v, out);
            }
            out.push(b'e');
        }
    }
}

pub fn compare_bytes(a: &[u8], b: &[u8]) -> std::cmp::Ordering {
    a.cmp(b)
}

// --- MagnetLink --------------------------------------------------------------

#[derive(Debug, Clone)]
pub struct MagnetLink {
    pub info_hash: Vec<u8>,
    pub display_name: Option<String>,
    pub trackers: Vec<String>,
    pub raw_uri: String,
}

impl MagnetLink {
    pub fn info_hash_hex(&self) -> String {
        to_hex(&self.info_hash)
    }
}

pub fn is_magnet_uri(raw: Option<&str>) -> bool {
    raw.map(|s| s.trim().to_lowercase().starts_with("magnet:"))
        .unwrap_or(false)
}

pub fn parse_magnet(raw_uri: &str) -> Result<MagnetLink, String> {
    let trimmed = raw_uri.trim();
    if !is_magnet_uri(Some(trimmed)) {
        return Err("Not a magnet link".to_string());
    }
    let query = trimmed.split_once('?').map(|(_, q)| q).unwrap_or("");
    let mut info_hash: Option<Vec<u8>> = None;
    let mut display_name: Option<String> = None;
    let mut trackers: Vec<String> = Vec::new();
    for pair in query.split('&') {
        if pair.is_empty() {
            continue;
        }
        let key = pair.split('=').next().unwrap_or("").to_lowercase();
        let raw_value = pair.split_once('=').map(|(_, v)| v).unwrap_or("");
        match key.as_str() {
            "xt" => {
                let value = percent_decode(raw_value);
                let xt = value.trim();
                if xt.get(..9).is_some_and(|p| p.eq_ignore_ascii_case("urn:btih:")) {
                    info_hash = parse_btih(&xt[9..]);
                }
            }
            "dn" => {
                let value = url_decode_java(raw_value);
                if !value.trim().is_empty() {
                    display_name = Some(value);
                }
            }
            "tr" => {
                let value = percent_decode(raw_value);
                if !value.trim().is_empty() && !trackers.contains(&value) {
                    trackers.push(value);
                }
            }
            _ => {}
        }
    }
    let hash = info_hash
        .ok_or_else(|| "Magnet link has no BitTorrent v1 infohash".to_string())?;
    Ok(MagnetLink {
        info_hash: hash,
        display_name,
        trackers,
        raw_uri: trimmed.to_string(),
    })
}

/// btih payload: 40-char hex or 32-char base32 (RFC 4648, no padding).
pub fn parse_btih(payload: &str) -> Option<Vec<u8>> {
    let clean = payload.trim();
    if clean.len() == 40 {
        return hex_to_bytes(clean);
    }
    if clean.len() != 32 {
        return None;
    }
    let mut out = vec![0u8; 20];
    let mut buffer: u32 = 0;
    let mut bits_left: u32 = 0;
    let mut out_pos = 0usize;
    for ch in clean.to_uppercase().chars() {
        let value: u32 = match ch {
            'A'..='Z' => ch as u32 - 'A' as u32,
            '2'..='7' => ch as u32 - '2' as u32 + 26,
            _ => return None,
        };
        buffer = (buffer << 5) | value;
        bits_left += 5;
        if bits_left >= 8 {
            bits_left -= 8;
            if out_pos < out.len() {
                out[out_pos] = ((buffer >> bits_left) & 0xFF) as u8;
                out_pos += 1;
            }
        }
    }
    if out_pos == 20 {
        Some(out)
    } else {
        None
    }
}

// --- TorrentMetainfo ---------------------------------------------------------

#[derive(Debug, Clone)]
pub struct TorrentFileEntry {
    pub path: Vec<String>,
    pub length: i64,
    pub offset: i64,
}

impl TorrentFileEntry {
    pub fn display_path(&self) -> String {
        self.path.join("/")
    }
}

#[derive(Debug, Clone)]
pub struct TorrentMetainfo {
    pub info_hash: Vec<u8>,
    pub name: String,
    pub piece_length: i64,
    pub piece_hashes: Vec<[u8; 20]>,
    pub files: Vec<TorrentFileEntry>,
    pub announce: Option<String>,
    pub announce_list: Vec<Vec<String>>,
    pub info_dict: Vec<(String, BencodeValue)>,
}

pub const MAX_PIECE_LENGTH: i64 = 64 * 1024 * 1024;
pub const MAX_PIECES: usize = 250_000;

impl TorrentMetainfo {
    pub fn total_length(&self) -> i64 {
        self.files.iter().map(|f| f.length).sum()
    }
    pub fn piece_count(&self) -> usize {
        self.piece_hashes.len()
    }
    pub fn trackers(&self) -> Vec<String> {
        let mut out = Vec::new();
        if let Some(a) = &self.announce {
            if !a.trim().is_empty() {
                out.push(a.clone());
            }
        }
        for tier in &self.announce_list {
            for tracker in tier {
                if !tracker.trim().is_empty() && !out.contains(tracker) {
                    out.push(tracker.clone());
                }
            }
        }
        out
    }
    pub fn piece_byte_count(&self, piece_index: i64) -> i64 {
        if piece_index < 0 || self.piece_length <= 0 {
            return 0;
        }
        let Some(start) = piece_index.checked_mul(self.piece_length) else {
            return 0;
        };
        self.piece_length.min(self.total_length().saturating_sub(start)).max(0)
    }
    /// (first, last) piece indices; empty/invalid file -> (-1, -2) like Kotlin -1..-2.
    pub fn file_piece_range(&self, file_index: usize) -> (i64, i64) {
        if self.piece_length <= 0 {
            return (-1, -2);
        }
        let Some(file) = self.files.get(file_index) else {
            return (-1, -2);
        };
        if file.length <= 0 || file.offset < 0 {
            return (-1, -2);
        }
        let Some(end_byte) = file.offset.checked_add(file.length - 1) else {
            return (-1, -2);
        };
        let first = file.offset / self.piece_length;
        let last = end_byte / self.piece_length;
        (first, last)
    }
    pub fn encode_metainfo_bytes(&self) -> Vec<u8> {
        let mut top: Vec<(String, BencodeValue)> =
            vec![("info".to_string(), BencodeValue::Dict(self.info_dict.clone()))];
        if let Some(announce) = &self.announce {
            top.push((
                "announce".to_string(),
                BencodeValue::Bytes(announce.as_bytes().to_vec()),
            ));
        }
        if !self.announce_list.is_empty() {
            let tiers = self
                .announce_list
                .iter()
                .map(|tier| {
                    BencodeValue::List(
                        tier.iter()
                            .map(|t| BencodeValue::Bytes(t.as_bytes().to_vec()))
                            .collect(),
                    )
                })
                .collect();
            top.push(("announce-list".to_string(), BencodeValue::List(tiers)));
        }
        bencode_encode(&BencodeValue::Dict(top))
    }
}

/// Scans a top-level bencoded dict for the raw byte span of the `"info"` value
/// so `parse_metainfo` can SHA-1 hash it directly without cloning/re-encoding.
fn find_raw_info_span(data: &[u8]) -> Option<(usize, usize)> {
    fn skip_value(data: &[u8], pos: usize, depth: usize) -> Option<usize> {
        if depth > 100 || pos >= data.len() {
            return None;
        }
        match data[pos] {
            b'i' => {
                let end = (pos + 1..data.len()).find(|&i| data[i] == b'e')?;
                Some(end + 1)
            }
            b'l' => {
                let mut p = pos + 1;
                while p < data.len() && data[p] != b'e' {
                    p = skip_value(data, p, depth + 1)?;
                }
                if p < data.len() { Some(p + 1) } else { None }
            }
            b'd' => {
                let mut p = pos + 1;
                while p < data.len() && data[p] != b'e' {
                    p = skip_value(data, p, depth + 1)?;
                    p = skip_value(data, p, depth + 1)?;
                }
                if p < data.len() { Some(p + 1) } else { None }
            }
            b'0'..=b'9' => {
                let colon = (pos..data.len()).find(|&i| data[i] == b':')?;
                let len_str = std::str::from_utf8(&data[pos..colon]).ok()?;
                let len: usize = len_str.parse().ok()?;
                let start = colon + 1;
                if start > data.len() || len > data.len() - start {
                    return None;
                }
                Some(start + len)
            }
            _ => None,
        }
    }
    if data.first() != Some(&b'd') {
        return None;
    }
    let mut p = 1usize;
    while p < data.len() && data[p] != b'e' {
        let colon = (p..data.len()).find(|&i| data[i] == b':')?;
        let len_str = std::str::from_utf8(&data[p..colon]).ok()?;
        let len: usize = len_str.parse().ok()?;
        let k_start = colon + 1;
        if k_start > data.len() || len > data.len() - k_start {
            return None;
        }
        let key = &data[k_start..k_start + len];
        let v_start = k_start + len;
        let v_end = skip_value(data, v_start, 1)?;
        if key == b"info" {
            return Some((v_start, v_end));
        }
        p = v_end;
    }
    None
}

pub fn parse_metainfo(bytes: &[u8]) -> Result<TorrentMetainfo, String> {
    let raw_info_span = find_raw_info_span(bytes);
    let top = bencode_parse(bytes)?;
    let BencodeValue::Dict(top_dict) = top else {
        return Err("Torrent file is not a bencoded dictionary".to_string());
    };
    let mut info: Option<Vec<(String, BencodeValue)>> = None;
    let mut announce: Option<String> = None;
    let mut announce_list: Vec<Vec<String>> = Vec::new();
    for (k, v) in top_dict {
        match k.as_str() {
            "info" => {
                if let BencodeValue::Dict(d) = v {
                    info = Some(d);
                }
            }
            "announce" => {
                if let BencodeValue::Bytes(b) = v {
                    announce = utf8_or_null(&b);
                }
            }
            "announce-list" => {
                if let BencodeValue::List(list) = v {
                    announce_list = parse_announce_list(Some(&list));
                }
            }
            _ => {}
        }
    }
    let info = info.ok_or_else(|| "Torrent file has no info dictionary".to_string())?;
    let info_hash = match raw_info_span {
        Some((s, e)) => sha1(&bytes[s..e]),
        None => sha1(&bencode_encode(&BencodeValue::Dict(info.clone()))),
    };
    metainfo_from_info_dict(info, info_hash.to_vec(), announce, announce_list)
}

pub fn metainfo_from_info_dict(
    info: Vec<(String, BencodeValue)>,
    info_hash: Vec<u8>,
    announce: Option<String>,
    announce_list: Vec<Vec<String>>,
) -> Result<TorrentMetainfo, String> {
    if info_hash.len() != 20 {
        return Err("Invalid infohash length".to_string());
    }
    let name = dict_get(&info, "name.utf-8")
        .or_else(|| dict_get(&info, "name"))
        .and_then(|v| match v {
            BencodeValue::Bytes(b) => utf8_or_null(b),
            _ => None,
        })
        .ok_or_else(|| "Torrent has no name".to_string())?;
    let piece_length = dict_get(&info, "piece length")
        .and_then(|v| match v {
            BencodeValue::Int(n) => Some(*n),
            _ => None,
        })
        .ok_or_else(|| "Torrent has no piece length".to_string())?;
    if !(1..=MAX_PIECE_LENGTH).contains(&piece_length) {
        return Err(format!("Unsupported piece length: {piece_length}"));
    }
    let pieces_raw = dict_get(&info, "pieces")
        .and_then(|v| match v {
            BencodeValue::Bytes(b) => Some(b.as_slice()),
            _ => None,
        })
        .ok_or_else(|| "Torrent has no pieces".to_string())?;
    if pieces_raw.len() % 20 != 0 {
        return Err("Corrupt pieces hash data".to_string());
    }
    let mut hashes: Vec<[u8; 20]> = Vec::with_capacity(pieces_raw.len() / 20);
    for chunk in pieces_raw.chunks_exact(20) {
        let mut h = [0u8; 20];
        h.copy_from_slice(chunk);
        hashes.push(h);
    }
    if hashes.is_empty() || hashes.len() > MAX_PIECES {
        return Err(format!("Unsupported piece count: {}", hashes.len()));
    }

    let mut files: Vec<TorrentFileEntry> = Vec::new();
    let mut offset: i64 = 0;
    match dict_get(&info, "files").and_then(|v| match v {
        BencodeValue::List(l) => Some(l),
        _ => None,
    }) {
        Some(file_list) => {
            for entry in file_list {
                let Some(file_map) = entry.as_dict() else {
                    return Err("Corrupt file entry in torrent".to_string());
                };
                let length = dict_get(file_map, "length")
                    .and_then(|v| match v {
                        BencodeValue::Int(n) => Some(*n),
                        _ => None,
                    })
                    .ok_or_else(|| "Torrent file has no length".to_string())?;
                if length < 0 {
                    return Err("Negative torrent file length".to_string());
                }
                let path_segments: Vec<String> = dict_get(file_map, "path")
                    .and_then(|v| match v {
                        BencodeValue::List(l) => Some(l),
                        _ => None,
                    })
                    .map(|segments| {
                        segments
                            .iter()
                            .filter_map(|seg| match seg {
                                BencodeValue::Bytes(b) => utf8_or_null(&b),
                                _ => None,
                            })
                            .filter(|s| !s.trim().is_empty() && s != "." && s != "..")
                            .map(|s| sanitize_segment(&s))
                            .collect()
                    })
                    .unwrap_or_default();
                if path_segments.is_empty() {
                    return Err("Torrent file has empty path".to_string());
                }
                files.push(TorrentFileEntry {
                    path: path_segments,
                    length,
                    offset,
                });
                offset = offset
                    .checked_add(length)
                    .ok_or_else(|| "Torrent total size overflow".to_string())?;
            }
        }
        None => {
            let length = dict_get(&info, "length")
                .and_then(|v| match v {
                    BencodeValue::Int(n) => Some(*n),
                    _ => None,
                })
                .ok_or_else(|| "Torrent has no file length".to_string())?;
            if length < 0 {
                return Err("Negative torrent file length".to_string());
            }
            files.push(TorrentFileEntry {
                path: vec![sanitize_segment(&name)],
                length,
                offset: 0,
            });
            offset = length;
        }
    }
    if files.is_empty() {
        return Err("Torrent contains no files".to_string());
    }
    let expected_pieces = if offset == 0 {
        1
    } else {
        let num = offset
            .checked_add(piece_length - 1)
            .ok_or_else(|| "Torrent piece calculation overflow".to_string())?;
        num / piece_length
    };
    if expected_pieces != hashes.len() as i64 {
        return Err("Piece hash count mismatch (metainfo corrupt or truncated)".to_string());
    }
    Ok(TorrentMetainfo {
        info_hash,
        name: sanitize_segment(&name),
        piece_length,
        piece_hashes: hashes,
        files,
        announce: announce.filter(|a| !a.trim().is_empty()),
        announce_list,
        info_dict: info,
    })
}

fn parse_announce_list(raw: Option<&Vec<BencodeValue>>) -> Vec<Vec<String>> {
    let Some(raw) = raw else { return Vec::new() };
    let mut out = Vec::new();
    for tier in raw {
        if let BencodeValue::List(items) = tier {
            let cleaned: Vec<String> = items
                .iter()
                .filter_map(|t| match t {
                    BencodeValue::Bytes(b) => utf8_or_null(b),
                    _ => None,
                })
                .filter(|s| !s.trim().is_empty())
                .collect();
            if !cleaned.is_empty() {
                out.push(cleaned);
            }
        }
    }
    out
}

pub fn sanitize_segment(raw: &str) -> String {
    let cleaned: String = raw
        .chars()
        .map(|c| {
            if matches!(c, '\\' | '/' | ':' | '*' | '?' | '"' | '<' | '>' | '|')
                || (c as u32) <= 0x1F
            {
                '_'
            } else {
                c
            }
        })
        .collect();
    let trimmed = cleaned.trim();
    if trimmed.is_empty() || trimmed == "." || trimmed == ".." {
        "_".to_string()
    } else {
        trimmed.to_string()
    }
}

// --- PiecePicker -------------------------------------------------------------

#[inline]
fn bit_get(bits: &[u8], i: usize) -> bool {
    bits.get(i / 8).is_some_and(|&b| (b & (0x80u8 >> (i % 8))) != 0)
}

#[inline]
fn bit_set(bits: &mut [u8], i: usize, val: bool) {
    let byte = &mut bits[i / 8];
    let mask = 0x80u8 >> (i % 8);
    if val {
        *byte |= mask;
    } else {
        *byte &= !mask;
    }
}

struct PickerInner {
    piece_count: usize,
    wanted: Vec<u8>,
    completed: Vec<u8>,
    availability: Vec<u16>,
    in_flight: Vec<u16>,
    wanted_count: i64,
    completed_wanted_count: i64,
}

/// Thread-safe (Mutex) rarest-first piece picker with endgame support,
/// mirroring the Kotlin `@Synchronized` PiecePicker. Uses packed bitsets
/// and u16 counters (~4.2× less RAM than Vec<bool> + Vec<i64>).
pub struct PiecePicker {
    inner: Mutex<PickerInner>,
}

impl PiecePicker {
    pub fn new(piece_count: usize, wanted_pieces: Vec<bool>) -> Result<Self, String> {
        if wanted_pieces.len() != piece_count {
            return Err("Wanted bitmap size mismatch".to_string());
        }
        let byte_len = piece_count.div_ceil(8);
        let mut wanted = vec![0u8; byte_len];
        let mut wanted_count = 0i64;
        for (i, &w) in wanted_pieces.iter().enumerate() {
            if w {
                bit_set(&mut wanted, i, true);
                wanted_count += 1;
            }
        }
        Ok(Self {
            inner: Mutex::new(PickerInner {
                piece_count,
                wanted,
                completed: vec![0u8; byte_len],
                availability: vec![0; piece_count],
                in_flight: vec![0; piece_count],
                wanted_count,
                completed_wanted_count: 0,
            }),
        })
    }

    pub fn wanted_count(&self) -> i64 {
        lock_ok(&self.inner).wanted_count
    }
    pub fn completed_wanted_count(&self) -> i64 {
        lock_ok(&self.inner).completed_wanted_count
    }
    pub fn is_wanted(&self, piece: usize) -> bool {
        bit_get(&lock_ok(&self.inner).wanted, piece)
    }
    pub fn is_complete(&self, piece: usize) -> bool {
        bit_get(&lock_ok(&self.inner).completed, piece)
    }
    pub fn all_wanted_complete(&self) -> bool {
        let g = lock_ok(&self.inner);
        g.completed_wanted_count >= g.wanted_count
    }

    pub fn set_wanted_pieces(&self, new_wanted: Vec<bool>) -> Result<(), String> {
        let mut g = lock_ok(&self.inner);
        if new_wanted.len() != g.piece_count {
            return Err("Wanted bitmap size mismatch".to_string());
        }
        let mut wanted = vec![0u8; g.piece_count.div_ceil(8)];
        let mut wanted_count = 0i64;
        let mut completed_wanted = 0i64;
        for (i, &w) in new_wanted.iter().enumerate() {
            if w {
                bit_set(&mut wanted, i, true);
                wanted_count += 1;
                if bit_get(&g.completed, i) {
                    completed_wanted += 1;
                }
            }
        }
        g.wanted = wanted;
        g.wanted_count = wanted_count;
        g.completed_wanted_count = completed_wanted;
        Ok(())
    }

    pub fn mark_completed(&self, piece: i64) {
        let _ = self.mark_completed_returning(piece);
    }

    /// Marks `piece` complete and returns `(newly_completed, was_wanted)`.
    pub fn mark_completed_returning(&self, piece: i64) -> (bool, bool) {
        let mut g = lock_ok(&self.inner);
        if piece >= 0 && (piece as usize) < g.piece_count {
            let p = piece as usize;
            let was_wanted = bit_get(&g.wanted, p);
            let newly = !bit_get(&g.completed, p);
            if newly {
                bit_set(&mut g.completed, p, true);
                if was_wanted {
                    g.completed_wanted_count += 1;
                }
            }
            g.in_flight[p] = 0;
            return (newly, was_wanted);
        }
        (false, false)
    }

    pub fn on_peer_bitfield(&self, bitfield: &[bool]) {
        let mut g = lock_ok(&self.inner);
        let n = bitfield.len().min(g.piece_count);
        for i in 0..n {
            if bitfield[i] {
                g.availability[i] = g.availability[i].saturating_add(1);
            }
        }
    }

    pub fn on_peer_bitset(&self, bits: &[u8]) {
        let mut g = lock_ok(&self.inner);
        let n = (bits.len().saturating_mul(8)).min(g.piece_count);
        let full_bytes = n / 8;
        for byte_idx in 0..full_bytes {
            let mut b = bits[byte_idx];
            let base = byte_idx * 8;
            while b != 0 {
                let off = b.leading_zeros() as usize;
                g.availability[base + off] = g.availability[base + off].saturating_add(1);
                b &= !(0x80u8 >> off);
            }
        }
        for i in (full_bytes * 8)..n {
            if bit_get(bits, i) {
                g.availability[i] = g.availability[i].saturating_add(1);
            }
        }
    }

    pub fn on_peer_bitset_gone(&self, bits: &[u8]) {
        let mut g = lock_ok(&self.inner);
        let n = (bits.len().saturating_mul(8)).min(g.piece_count);
        let full_bytes = n / 8;
        for byte_idx in 0..full_bytes {
            let mut b = bits[byte_idx];
            let base = byte_idx * 8;
            while b != 0 {
                let off = b.leading_zeros() as usize;
                g.availability[base + off] = g.availability[base + off].saturating_sub(1);
                b &= !(0x80u8 >> off);
            }
        }
        for i in (full_bytes * 8)..n {
            if bit_get(bits, i) {
                g.availability[i] = g.availability[i].saturating_sub(1);
            }
        }
    }

    pub fn on_have(&self, piece: i64) {
        let mut g = lock_ok(&self.inner);
        if piece >= 0 && (piece as usize) < g.piece_count {
            let p = piece as usize;
            g.availability[p] = g.availability[p].saturating_add(1);
        }
    }

    /// Batched HAVE application: identical per-piece accounting to repeated
    /// [`Self::on_have`] calls under one lock acquisition.
    pub fn on_have_batch(&self, pieces: &[i64]) {
        let mut g = lock_ok(&self.inner);
        for &piece in pieces {
            if piece >= 0 && (piece as usize) < g.piece_count {
                let p = piece as usize;
                g.availability[p] = g.availability[p].saturating_add(1);
            }
        }
    }

    pub fn on_peer_pieces_gone(&self, pieces: &HashSet<i64>) {
        let mut g = lock_ok(&self.inner);
        for &piece in pieces {
            if piece >= 0 && (piece as usize) < g.piece_count {
                let p = piece as usize;
                g.availability[p] = g.availability[p].saturating_sub(1);
            }
        }
    }

    pub fn on_peer_gone(&self, bitfield: Option<&[bool]>) {
        let Some(bitfield) = bitfield else { return };
        let mut g = lock_ok(&self.inner);
        let n = bitfield.len().min(g.piece_count);
        for i in 0..n {
            if bitfield[i] {
                g.availability[i] = g.availability[i].saturating_sub(1);
            }
        }
    }

    pub fn acquire_in_flight(&self, piece: i64) {
        let mut g = lock_ok(&self.inner);
        if piece >= 0 && (piece as usize) < g.piece_count {
            let p = piece as usize;
            g.in_flight[p] = g.in_flight[p].saturating_add(1);
        }
    }
    pub fn release_in_flight(&self, piece: i64) {
        let mut g = lock_ok(&self.inner);
        if piece >= 0 && (piece as usize) < g.piece_count {
            let p = piece as usize;
            g.in_flight[p] = g.in_flight[p].saturating_sub(1);
        }
    }
    pub fn clear_in_flight(&self, piece: i64) {
        let mut g = lock_ok(&self.inner);
        if piece >= 0 && (piece as usize) < g.piece_count {
            g.in_flight[piece as usize] = 0;
        }
    }

    pub fn pick_bitset_acquire(&self, have_bits: &[u8]) -> Option<i64> {
        let mut g = lock_ok(&self.inner);
        let n = (have_bits.len().saturating_mul(8)).min(g.piece_count);
        let mut best_fresh: i64 = -1;
        let mut best_fresh_avail = u32::MAX;
        let mut best_any: i64 = -1;
        let mut best_any_avail = u32::MAX;
        let full_bytes = n / 8;
        for byte_idx in 0..full_bytes {
            let mut cand = have_bits[byte_idx] & g.wanted[byte_idx] & !g.completed[byte_idx];
            if cand == 0 {
                continue;
            }
            let base = byte_idx * 8;
            while cand != 0 {
                let off = cand.leading_zeros() as usize;
                let i = base + off;
                let avail = g.availability[i] as u32;
                if avail < best_any_avail {
                    best_any_avail = avail;
                    best_any = i as i64;
                }
                if g.in_flight[i] == 0 && avail < best_fresh_avail {
                    best_fresh_avail = avail;
                    best_fresh = i as i64;
                }
                cand &= !(0x80u8 >> off);
            }
        }
        for i in (full_bytes * 8)..n {
            if !bit_get(have_bits, i) || !bit_get(&g.wanted, i) || bit_get(&g.completed, i) {
                continue;
            }
            let avail = g.availability[i] as u32;
            if avail < best_any_avail {
                best_any_avail = avail;
                best_any = i as i64;
            }
            if g.in_flight[i] == 0 && avail < best_fresh_avail {
                best_fresh_avail = avail;
                best_fresh = i as i64;
            }
        }
        let picked = if best_fresh >= 0 {
            best_fresh
        } else if best_any >= 0 {
            best_any
        } else {
            return None;
        };
        let p = picked as usize;
        g.in_flight[p] = g.in_flight[p].saturating_add(1);
        Some(picked)
    }

    pub fn pick_set(&self, have_pieces: &HashSet<i64>) -> Option<i64> {
        let g = lock_ok(&self.inner);
        let mut best_fresh: i64 = -1;
        let mut best_fresh_avail = u16::MAX;
        let mut best_any: i64 = -1;
        let mut best_any_avail = u16::MAX;
        for i in 0..g.piece_count {
            if !have_pieces.contains(&(i as i64))
                || !bit_get(&g.wanted, i)
                || bit_get(&g.completed, i)
            {
                continue;
            }
            let avail = g.availability[i];
            if avail < best_any_avail {
                best_any_avail = avail;
                best_any = i as i64;
            }
            if g.in_flight[i] == 0 && avail < best_fresh_avail {
                best_fresh_avail = avail;
                best_fresh = i as i64;
            }
        }
        if best_fresh >= 0 {
            Some(best_fresh)
        } else if best_any >= 0 {
            Some(best_any)
        } else {
            None
        }
    }

    /// Pick + acquire atomically under one lock.
    pub fn pick_set_acquire(&self, have_pieces: &HashSet<i64>) -> Option<i64> {
        let mut g = lock_ok(&self.inner);
        let mut best_fresh: i64 = -1;
        let mut best_fresh_avail = u16::MAX;
        let mut best_any: i64 = -1;
        let mut best_any_avail = u16::MAX;
        for i in 0..g.piece_count {
            if !have_pieces.contains(&(i as i64))
                || !bit_get(&g.wanted, i)
                || bit_get(&g.completed, i)
            {
                continue;
            }
            let avail = g.availability[i];
            if avail < best_any_avail {
                best_any_avail = avail;
                best_any = i as i64;
            }
            if g.in_flight[i] == 0 && avail < best_fresh_avail {
                best_fresh_avail = avail;
                best_fresh = i as i64;
            }
        }
        let picked = if best_fresh >= 0 {
            best_fresh
        } else if best_any >= 0 {
            best_any
        } else {
            return None;
        };
        let p = picked as usize;
        g.in_flight[p] = g.in_flight[p].saturating_add(1);
        Some(picked)
    }

    pub fn pick_bitfield(&self, peer_has: &[bool]) -> Option<i64> {
        let g = lock_ok(&self.inner);
        let mut best_fresh: i64 = -1;
        let mut best_fresh_avail = u16::MAX;
        let mut best_any: i64 = -1;
        let mut best_any_avail = u16::MAX;
        let n = peer_has.len().min(g.piece_count);
        for i in 0..n {
            if !peer_has[i] || !bit_get(&g.wanted, i) || bit_get(&g.completed, i) {
                continue;
            }
            let avail = g.availability[i];
            if avail < best_any_avail {
                best_any_avail = avail;
                best_any = i as i64;
            }
            if g.in_flight[i] == 0 && avail < best_fresh_avail {
                best_fresh_avail = avail;
                best_fresh = i as i64;
            }
        }
        if best_fresh >= 0 {
            Some(best_fresh)
        } else if best_any >= 0 {
            Some(best_any)
        } else {
            None
        }
    }

    /// Pick by slice-bitfield + acquire under ONE lock acquisition.
    /// (`pick_bitfield` + `acquire_in_flight` as separate calls leaves a
    /// window where two peers pick the same piece as fresh.)
    pub fn pick_bitfield_acquire(&self, peer_has: &[bool]) -> Option<i64> {
        let mut g = lock_ok(&self.inner);
        let mut best_fresh: i64 = -1;
        let mut best_fresh_avail = i64::MAX;
        let mut best_any: i64 = -1;
        let mut best_any_avail = i64::MAX;
        let n = peer_has.len().min(g.piece_count);
        for i in 0..n {
            if !peer_has[i] || !bit_get(&g.wanted, i) || bit_get(&g.completed, i) {
                continue;
            }
            let avail = g.availability[i] as i64;
            if avail < best_any_avail {
                best_any_avail = avail;
                best_any = i as i64;
            }
            if g.in_flight[i] == 0 && avail < best_fresh_avail {
                best_fresh_avail = avail;
                best_fresh = i as i64;
            }
        }
        let picked = if best_fresh >= 0 {
            best_fresh
        } else if best_any >= 0 {
            best_any
        } else {
            return None;
        };
        g.in_flight[picked as usize] = g.in_flight[picked as usize].saturating_add(1);
        Some(picked)
    }

    pub fn completed_bitset_snapshot(&self) -> (usize, Vec<u8>) {
        let g = lock_ok(&self.inner);
        (g.piece_count, g.completed.clone())
    }

    pub fn completed_wanted_bytes(&self, meta: &TorrentMetainfo) -> i64 {
        let g = lock_ok(&self.inner);
        let total_len = meta.total_length();
        let piece_len = meta.piece_length;
        let full_bytes = g.piece_count / 8;
        let mut total = 0i64;
        for byte_idx in 0..full_bytes {
            let mut both = g.completed[byte_idx] & g.wanted[byte_idx];
            if both == 0 {
                continue;
            }
            let base = byte_idx * 8;
            while both != 0 {
                let off = both.leading_zeros() as usize;
                let start = (base + off) as i64 * piece_len;
                total += piece_len.min(total_len - start).max(0);
                both &= !(0x80u8 >> off);
            }
        }
        for i in (full_bytes * 8)..g.piece_count {
            if bit_get(&g.completed, i) && bit_get(&g.wanted, i) {
                let start = i as i64 * piece_len;
                total += piece_len.min(total_len - start).max(0);
            }
        }
        total
    }

    pub fn completed_snapshot(&self) -> Vec<bool> {
        let g = lock_ok(&self.inner);
        (0..g.piece_count).map(|i| bit_get(&g.completed, i)).collect()
    }
}

pub fn wanted_pieces_for_files(metainfo: &TorrentMetainfo, wanted_files: &HashSet<usize>) -> Vec<bool> {
    let mut wanted = vec![false; metainfo.piece_count()];
    if metainfo.piece_length <= 0 || wanted.is_empty() {
        return wanted;
    }
    let max_idx = (wanted.len() - 1) as i64;
    for &file_index in wanted_files {
        if file_index >= metainfo.files.len() {
            continue;
        }
        let (first, last) = metainfo.file_piece_range(file_index);
        if first > last || last < 0 || first > max_idx {
            continue;
        }
        let lo = first.max(0) as usize;
        let hi = last.min(max_idx) as usize;
        for slot in &mut wanted[lo..=hi] {
            *slot = true;
        }
    }
    wanted
}

// --- Tracker wire formats ------------------------------------------------------

pub const EVENT_NONE: i64 = 0;
pub const EVENT_COMPLETED: i64 = 1;
pub const EVENT_STARTED: i64 = 2;
pub const EVENT_STOPPED: i64 = 3;

const UDP_CONNECT_MAGIC: u64 = 0x41727101980;

pub fn build_udp_connect_request(transaction_id: i32) -> Vec<u8> {
    let mut buf = Vec::with_capacity(16);
    buf.extend_from_slice(&UDP_CONNECT_MAGIC.to_be_bytes());
    buf.extend_from_slice(&0i32.to_be_bytes());
    buf.extend_from_slice(&transaction_id.to_be_bytes());
    buf
}

pub fn parse_udp_connect_response(data: &[u8], expected_transaction_id: i32) -> Result<i64, String> {
    if data.len() < 16 {
        return Err("Short UDP connect response".to_string());
    }
    let action = i32::from_be_bytes([data[0], data[1], data[2], data[3]]);
    let transaction_id = i32::from_be_bytes([data[4], data[5], data[6], data[7]]);
    if action != 0 || transaction_id != expected_transaction_id {
        return Err("UDP connect mismatch".to_string());
    }
    Ok(i64::from_be_bytes([
        data[8], data[9], data[10], data[11], data[12], data[13], data[14], data[15],
    ]))
}

pub fn build_udp_announce_request(
    connection_id: i64,
    transaction_id: i32,
    info_hash: &[u8],
    peer_id: &[u8],
    downloaded: i64,
    left: i64,
    uploaded: i64,
    event: i64,
    ip: i32,
    key: i32,
    listen_port: i64,
) -> Result<Vec<u8>, String> {
    if info_hash.len() != 20 {
        return Err("infohash must be 20 bytes".to_string());
    }
    if peer_id.len() != 20 {
        return Err("peer id must be 20 bytes".to_string());
    }
    let mut buf = Vec::with_capacity(98);
    buf.extend_from_slice(&connection_id.to_be_bytes());
    buf.extend_from_slice(&1i32.to_be_bytes());
    buf.extend_from_slice(&transaction_id.to_be_bytes());
    buf.extend_from_slice(info_hash);
    buf.extend_from_slice(peer_id);
    buf.extend_from_slice(&downloaded.to_be_bytes());
    buf.extend_from_slice(&left.to_be_bytes());
    buf.extend_from_slice(&uploaded.to_be_bytes());
    buf.extend_from_slice(&(event as i32).to_be_bytes());
    buf.extend_from_slice(&ip.to_be_bytes());
    buf.extend_from_slice(&key.to_be_bytes());
    buf.extend_from_slice(&(-1i32).to_be_bytes());
    buf.extend_from_slice(&(listen_port as i16).to_be_bytes());
    Ok(buf)
}

#[derive(Debug, Clone, PartialEq)]
pub struct AnnounceResult {
    pub peers: Vec<(String, u16)>, // (ipv4 dotted, port)
    pub interval_sec: i64,
    pub warning: Option<String>,
}

pub fn parse_udp_announce_response(
    data: &[u8],
    expected_transaction_id: i32,
) -> Result<AnnounceResult, String> {
    if data.len() < 20 {
        return Err("Short UDP announce response".to_string());
    }
    let action = i32::from_be_bytes([data[0], data[1], data[2], data[3]]);
    let transaction_id = i32::from_be_bytes([data[4], data[5], data[6], data[7]]);
    if action != 1 || transaction_id != expected_transaction_id {
        return Err("UDP announce mismatch".to_string());
    }
    let interval = i32::from_be_bytes([data[8], data[9], data[10], data[11]])
        .clamp(30, 86_400) as i64;
    // leechers (12..16), seeders (16..20) skipped like the Kotlin original.
    let peers = parse_compact_peers(&data[20..]);
    Ok(AnnounceResult {
        peers,
        interval_sec: interval,
        warning: None,
    })
}

pub fn parse_compact_peers(raw: &[u8]) -> Vec<(String, u16)> {
    if raw.len() < 6 {
        return Vec::new();
    }
    let mut out = Vec::with_capacity(raw.len() / 6);
    let mut offset = 0;
    while offset + 6 <= raw.len() {
        let ip = format!(
            "{}.{}.{}.{}",
            raw[offset], raw[offset + 1], raw[offset + 2], raw[offset + 3]
        );
        let port = u16::from_be_bytes([raw[offset + 4], raw[offset + 5]]);
        if port > 0 {
            out.push((ip, port));
        }
        offset += 6;
    }
    out
}

pub fn percent_encode_bytes(data: &[u8]) -> String {
    const HEX: &[u8; 16] = b"0123456789ABCDEF";
    let mut sb = String::with_capacity(data.len() * 3);
    for &v in data {
        let ch = v as char;
        if ch.is_ascii_alphanumeric() || matches!(ch, '-' | '.' | '_' | '~') {
            sb.push(ch);
        } else {
            sb.push('%');
            sb.push(HEX[(v >> 4) as usize] as char);
            sb.push(HEX[(v & 0x0F) as usize] as char);
        }
    }
    sb
}

pub fn build_http_announce_query(
    info_hash: &[u8],
    peer_id: &[u8],
    listen_port: i64,
    uploaded: i64,
    downloaded: i64,
    left: i64,
    event: i64,
) -> String {
    let mut q = String::new();
    q.push_str("?info_hash=");
    q.push_str(&percent_encode_bytes(info_hash));
    q.push_str("&peer_id=");
    q.push_str(&percent_encode_bytes(peer_id));
    q.push_str(&format!("&port={listen_port}&uploaded={uploaded}&downloaded={downloaded}&left={left}&compact=1"));
    if event != EVENT_NONE {
        let name = match event {
            EVENT_COMPLETED => "completed",
            EVENT_STARTED => "started",
            EVENT_STOPPED => "stopped",
            _ => "none",
        };
        q.push_str("&event=");
        q.push_str(name);
    }
    q
}

pub fn parse_http_announce_response(body: &[u8]) -> Result<AnnounceResult, String> {
    let dict = bencode_parse(body)?;
    if dict.as_dict().is_none() {
        return Err("Invalid tracker response".to_string());
    }
    if let Some(failure) = dict.b_string("failure reason").and_then(utf8_or_null) {
        if !failure.trim().is_empty() {
            return Err(failure);
        }
    }
    let interval = dict.b_long("interval").unwrap_or(1800).clamp(30, 86_400);
    let mut peers = match dict_get(dict.as_dict().unwrap(), "peers") {
        Some(BencodeValue::Bytes(raw)) => parse_compact_peers(raw),
        Some(BencodeValue::List(list)) => list
            .iter()
            .filter_map(|item| {
                let ip = item.b_string("ip").and_then(utf8_or_null)?;
                let port = item.b_long("port")?;
                if !ip.is_empty() && (1..=65535).contains(&port) {
                    Some((ip, port as u16))
                } else {
                    None
                }
            })
            .collect(),
        _ => Vec::new(),
    };
    if let Some(peers6_raw) = dict.b_string("peers6") {
        let mut i = 0usize;
        while i + 18 <= peers6_raw.len() {
            let mut octets = [0u8; 16];
            octets.copy_from_slice(&peers6_raw[i..i + 16]);
            let ip = std::net::Ipv6Addr::from(octets);
            let port = u16::from_be_bytes([peers6_raw[i + 16], peers6_raw[i + 17]]);
            if port > 0 && !ip.is_unspecified() {
                peers.push((ip.to_string(), port));
            }
            i += 18;
        }
    }
    let warning = dict.b_string("warning message").and_then(utf8_or_null);
    Ok(AnnounceResult {
        peers,
        interval_sec: interval,
        warning,
    })
}

// --- peer wire codec (PeerConnection.kt pure framing) --------------------------

pub const MSG_CHOKE: u8 = 0;
pub const MSG_UNCHOKE: u8 = 1;
pub const MSG_INTERESTED: u8 = 2;
pub const MSG_NOT_INTERESTED: u8 = 3;
pub const MSG_HAVE: u8 = 4;
pub const MSG_BITFIELD: u8 = 5;
pub const MSG_REQUEST: u8 = 6;
pub const MSG_PIECE: u8 = 7;
pub const MSG_CANCEL: u8 = 8;
pub const MSG_EXTENDED: u8 = 20;

pub fn build_peer_handshake(info_hash: &[u8], peer_id: &[u8]) -> Vec<u8> {
    let mut out = vec![0u8; 68];
    out[0] = 19;
    out[1..20].copy_from_slice(b"BitTorrent protocol");
    out[25] = 0x10; // BEP10 extension protocol bit (reserved[5])
    let ih_len = info_hash.len().min(20);
    let pid_len = peer_id.len().min(20);
    out[28..28 + ih_len].copy_from_slice(&info_hash[..ih_len]);
    out[48..48 + pid_len].copy_from_slice(&peer_id[..pid_len]);
    out
}

pub struct ParsedHandshake {
    pub peer_id_text: String,
    pub supports_extensions: bool,
}

pub fn parse_peer_handshake(
    header: &[u8],
    expected_info_hash: &[u8],
) -> Result<ParsedHandshake, String> {
    if header.len() < 68 {
        return Err("Bad peer handshake".to_string());
    }
    if header[0] != 19 {
        return Err("Bad peer handshake".to_string());
    }
    if &header[1..20] != b"BitTorrent protocol" {
        return Err("Bad peer protocol string".to_string());
    }
    if expected_info_hash.len() < 20 {
        return Err("Invalid expected infohash length".to_string());
    }
    if &header[28..48] != &expected_info_hash[..20] {
        return Err("Infohash mismatch with peer".to_string());
    }
    let peer_id_text: String = header[48..68]
        .iter()
        .filter(|&&b| !(b < 0x20 || b == 0x7f))
        .map(|&b| if b < 0x80 { b as char } else { '\u{FFFD}' })
        .collect();
    Ok(ParsedHandshake {
        peer_id_text,
        supports_extensions: header[25] & 0x10 != 0,
    })
}

pub fn frame_peer_message(id: u8, payload: &[u8]) -> Vec<u8> {
    let mut out = Vec::with_capacity(5 + payload.len());
    out.extend_from_slice(&((1 + payload.len()) as i32).to_be_bytes());
    out.push(id);
    out.extend_from_slice(payload);
    out
}

pub fn keep_alive_frame() -> [u8; 4] {
    [0, 0, 0, 0]
}

pub fn have_message(piece: i32) -> Vec<u8> {
    frame_peer_message(MSG_HAVE, &piece.to_be_bytes())
}

pub fn extended_handshake_frame() -> Vec<u8> {
    let dict = BencodeValue::Dict(vec![(
        "m".to_string(),
        BencodeValue::Dict(vec![("ut_metadata".to_string(), BencodeValue::Int(1))]),
    )]);
    let mut framed = vec![MSG_EXTENDED, 0u8];
    framed.extend_from_slice(&bencode_encode(&dict));
    let mut out = (framed.len() as i32).to_be_bytes().to_vec();
    out.extend_from_slice(&framed);
    out
}

pub fn extended_message_frame(extended_id: u8, payload_after_id: &[u8]) -> Vec<u8> {
    let mut framed = Vec::with_capacity(2 + payload_after_id.len());
    framed.push(MSG_EXTENDED);
    framed.push(extended_id);
    framed.extend_from_slice(payload_after_id);
    let mut out = (framed.len() as i32).to_be_bytes().to_vec();
    out.extend_from_slice(&framed);
    out
}

/// Verifies one piece against its expected SHA-1 hash. Passing a single
/// hash (instead of the whole piece-hash list) keeps the JNI payload O(1)
/// per verification instead of O(piece count).
pub fn verify_piece_single(expected_hash: &[u8], data: &[u8]) -> bool {
    let digest = crate::sha1::sha1(data);
    digest.as_slice() == expected_hash
}

/// Java `String.hashCode` over UTF-16 code units.
pub fn java_string_hash_code(s: &str) -> i64 {
    let mut h: i32 = 0;
    for unit in s.encode_utf16() {
        h = h.wrapping_mul(31).wrapping_add(unit as i32);
    }
    h as i64
}

pub fn synthetic_download_id(info_hash_hex: &str) -> i64 {
    -((java_string_hash_code(info_hash_hex) & 0x7FFF_FFFF) + 1)
}

pub fn effective_wanted_indices(file_count: usize, wanted_files: &[i64]) -> Vec<i64> {
    if wanted_files.is_empty() {
        (0..file_count as i64).collect()
    } else {
        wanted_files.to_vec()
    }
}

pub fn total_selected_bytes(file_lengths: &[i64], wanted_files: &[i64]) -> i64 {
    let wanted = effective_wanted_indices(file_lengths.len(), wanted_files);
    wanted
        .iter()
        .filter_map(|&i| {
            if i >= 0 && (i as usize) < file_lengths.len() {
                Some(file_lengths[i as usize])
            } else {
                None
            }
        })
        .sum()
}

pub fn is_active_downloading_state(state: &str) -> bool {
    matches!(state, "FETCHING_METADATA" | "DOWNLOADING" | "SEEDING")
}

pub fn snapshot_error_text(
    state: &str,
    error_message: &str,
    peer_count: i64,
    last_tracker_error: &str,
) -> String {
    if state == "ERROR" {
        return error_message.to_string();
    }
    if peer_count == 0 && (state == "DOWNLOADING" || state == "FETCHING_METADATA") {
        if last_tracker_error.trim().is_empty() {
            return "Looking for peers…".to_string();
        }
        return last_tracker_error.to_string();
    }
    error_message.to_string()
}

pub fn download_status_for_state(state_label: &str) -> &'static str {
    match state_label {
        "DOWNLOADING" | "SEEDING" => "RUNNING",
        "PAUSED" => "PAUSED",
        "COMPLETED" => "COMPLETED",
        "ERROR" => "FAILED",
        _ => "QUEUED",
    }
}

pub fn torrent_detail_line(
    state_label: &str,
    peer_count: i64,
    download_speed: i64,
    upload_speed: i64,
    total_bytes: i64,
    downloaded_bytes: i64,
    error_message: &str,
) -> String {
    match state_label {
        "FETCHING_METADATA" => format!("Fetching torrent info • {peer_count} peers"),
        "AWAITING_FILES" => "Choose files to download".to_string(),
        "DOWNLOADING" => {
            let mut out = "Torrent • ".to_string();
            let speed = crate::download_planner::format_speed(download_speed);
            if !speed.is_empty() {
                out.push_str(&format!("{speed} ↓ • "));
            }
            if upload_speed > 0 {
                out.push_str(&format!(
                    "{} ↑ • ",
                    crate::download_planner::format_speed(upload_speed)
                ));
            }
            out.push_str(&format!("{peer_count} peers"));
            let eta = crate::download_planner::format_eta(
                (total_bytes - downloaded_bytes).max(0),
                download_speed,
            );
            if !eta.is_empty() {
                out.push_str(&format!(" • ETA {eta}"));
            }
            out
        }
        "SEEDING" => format!(
            "Seeding • {} ↑ • {peer_count} peers",
            crate::download_planner::format_speed(upload_speed)
        ),
        "PAUSED" => format!("Torrent paused • {peer_count} peers"),
        "COMPLETED" => "Torrent completed".to_string(),
        "ERROR" => format!(
            "Torrent failed: {}",
            if error_message.trim().is_empty() {
                "Unknown error"
            } else {
                error_message
            }
        ),
        _ => "Torrent".to_string(),
    }
}

#[cfg(test)]
mod tests {
    #[test]
    fn torrent_pure_helpers() {
        let hash = crate::sha1::sha1(b"abc");
        assert!(super::verify_piece_single(&hash, b"abc"));
        assert!(!super::verify_piece_single(&hash, b"abd"));
        assert!(!super::verify_piece_single(&[], b"abc"));
        // Java hashCode("abc") = 96354
        assert_eq!(super::java_string_hash_code("abc"), 96354);
        assert_eq!(super::synthetic_download_id("abc"), -96355);
        assert_eq!(super::effective_wanted_indices(3, &[]), vec![0, 1, 2]);
        assert_eq!(super::effective_wanted_indices(3, &[2]), vec![2]);
        assert_eq!(super::total_selected_bytes(&[10, 20, 30], &[]), 60);
        assert_eq!(super::total_selected_bytes(&[10, 20, 30], &[2]), 30);
        assert!(super::is_active_downloading_state("DOWNLOADING"));
        assert!(!super::is_active_downloading_state("PAUSED"));
        assert_eq!(super::snapshot_error_text("DOWNLOADING", "err", 0, ""), "Looking for peers…");
        assert_eq!(super::snapshot_error_text("DOWNLOADING", "err", 0, "tracker down"), "tracker down");
        assert_eq!(super::snapshot_error_text("ERROR", "boom", 3, ""), "boom");
        assert_eq!(super::download_status_for_state("FETCHING_METADATA"), "QUEUED");
        assert_eq!(super::download_status_for_state("SEEDING"), "RUNNING");
        assert_eq!(
            super::torrent_detail_line("ERROR", 0, 0, 0, 0, 0, ""),
            "Torrent failed: Unknown error"
        );
        assert_eq!(
            super::torrent_detail_line("AWAITING_FILES", 0, 0, 0, 0, 0, ""),
            "Choose files to download"
        );
    }

    #[test]
    fn peer_handshake_roundtrip() {
        let hash = [7u8; 20];
        let pid = *b"-qB0000-123456789012";
        let hs = build_peer_handshake(&hash, &pid);
        assert_eq!(hs.len(), 68);
        assert_eq!(hs[0], 19);
        assert_eq!(hs[25], 0x10);
        let parsed = parse_peer_handshake(&hs, &hash).unwrap();
        assert!(parsed.supports_extensions);
        assert_eq!(parsed.peer_id_text, "-qB0000-123456789012");
        assert!(parse_peer_handshake(&hs, &[9u8; 20]).is_err());
        let bad = { let mut b = hs.clone(); b[0] = 1; b };
        assert_eq!(parse_peer_handshake(&bad, &hash).err().unwrap(), "Bad peer handshake");
    }

    #[test]
    fn peer_framing() {
        assert_eq!(keep_alive_frame(), [0, 0, 0, 0]);
        let have = have_message(0x01020304);
        assert_eq!(have, vec![0, 0, 0, 5, 4, 1, 2, 3, 4]);
        let ext = extended_handshake_frame();
        assert_eq!(ext[4], MSG_EXTENDED);
        assert_eq!(ext[5], 0);
        let m = extended_message_frame(3, &[9, 9]);
        assert_eq!(m, vec![0, 0, 0, 4, MSG_EXTENDED, 3, 9, 9]);
    }

    use super::*;

    fn dict(entries: Vec<(&str, BencodeValue)>) -> BencodeValue {
        BencodeValue::Dict(
            entries
                .into_iter()
                .map(|(k, v)| (k.to_string(), v))
                .collect(),
        )
    }
    fn s(text: &str) -> BencodeValue {
        BencodeValue::Bytes(text.as_bytes().to_vec())
    }

    // Ported from TorrentEngineTest.kt
    #[test]
    fn bencode_round_trips_nested() {
        let value = dict(vec![
            ("announce", s("udp://tracker.example.com:6969/announce")),
            (
                "info",
                dict(vec![
                    ("name", s("hello.txt")),
                    ("piece length", BencodeValue::Int(16384)),
                    ("length", BencodeValue::Int(5)),
                    ("pieces", BencodeValue::Bytes(vec![1, 2, 3, 4, 5])),
                ]),
            ),
            (
                "list",
                BencodeValue::List(vec![
                    BencodeValue::Int(1),
                    s("two"),
                    BencodeValue::Bytes(vec![9, 9]),
                ]),
            ),
        ]);
        let encoded = bencode_encode(&value);
        let parsed = bencode_parse(&encoded).unwrap();
        assert_eq!(
            parsed.b_map("info").unwrap().b_string("name").and_then(utf8_or_null),
            Some("hello.txt".to_string())
        );
        assert_eq!(parsed.b_map("info").unwrap().b_long("piece length"), Some(16384));
        assert_eq!(parsed.b_map("info").unwrap().b_string("pieces"), Some(&[1u8, 2, 3, 4, 5][..]));
        assert_eq!(parsed.b_list("list").unwrap().len(), 3);
    }

    #[test]
    fn bencode_parse_prefix_leaves_trailing() {
        let dict_bytes = bencode_encode(&dict(vec![
            ("msg_type", BencodeValue::Int(1)),
            ("piece", BencodeValue::Int(2)),
        ]));
        let mut payload = vec![7u8];
        payload.extend_from_slice(&dict_bytes);
        payload.extend_from_slice(&[10, 20, 30, 40]);
        let (value, consumed) = bencode_parse_prefix(&payload, 1).unwrap();
        assert_eq!(value.b_long("msg_type"), Some(1));
        assert_eq!(payload.len(), consumed + 4);
        assert_eq!(&payload[consumed..], &[10, 20, 30, 40]);
    }

    #[test]
    fn magnet_parses_hex_base32_trackers() {
        let from_hex = parse_magnet(
            "magnet:?xt=urn:btih:da39a3ee5e6b4b0d3255bfef95601890afd80709\
             &dn=My%20Torrent&tr=udp%3A%2F%2Ftracker.example.com%3A6969%2Fannounce\
             &tr=https%3A%2F%2Ftracker2.example.com%2Fannounce",
        )
        .unwrap();
        assert_eq!(from_hex.info_hash_hex(), "da39a3ee5e6b4b0d3255bfef95601890afd80709");
        assert_eq!(from_hex.display_name.as_deref(), Some("My Torrent"));
        assert_eq!(from_hex.trackers.len(), 2);

        let from_base32 =
            parse_magnet("magnet:?xt=urn:btih:3I42H3S6NNFQ2MSVX7XZKYAYSCX5QBYJ&dn=x").unwrap();
        assert_eq!(from_base32.info_hash_hex(), "da39a3ee5e6b4b0d3255bfef95601890afd80709");

        let range = parse_magnet("magnet:?xt=urn:btih:AAAQEAYEAUDAOCAJBIFQYDIOB4IBCEQT").unwrap();
        assert_eq!(range.info_hash_hex(), "000102030405060708090a0b0c0d0e0f10111213");
    }

    #[test]
    fn magnet_rejects_invalid() {
        for uri in [
            "https://example.com/file.torrent",
            "magnet:?dn=no-xt",
            "magnet:?xt=urn:btmh:1220da39a3ee5e6b4b0d3255bfef95601890afd80709",
            "magnet:?xt=urn:btih:not-valid!!",
        ] {
            assert!(parse_magnet(uri).is_err(), "expected failure for {uri}");
        }
    }

    fn build_torrent_bytes(
        name: &str,
        files: Vec<(Vec<String>, Vec<u8>)>,
        piece_length: i64,
        single_file: bool,
        announce: &str,
    ) -> Vec<u8> {
        let mut global: Vec<u8> = Vec::new();
        for (_, data) in &files {
            global.extend_from_slice(data);
        }
        let mut piece_hashes: Vec<u8> = Vec::new();
        for chunk in global.chunks(piece_length as usize) {
            piece_hashes.extend_from_slice(&sha1(chunk));
        }
        let mut info_entries: Vec<(String, BencodeValue)> = vec![
            ("name".to_string(), s(name)),
            ("piece length".to_string(), BencodeValue::Int(piece_length)),
            ("pieces".to_string(), BencodeValue::Bytes(piece_hashes)),
        ];
        if single_file {
            info_entries.push((
                "length".to_string(),
                BencodeValue::Int(files[0].1.len() as i64),
            ));
        } else {
            let file_entries = files
                .iter()
                .map(|(path, data)| {
                    dict(vec![
                        ("length", BencodeValue::Int(data.len() as i64)),
                        (
                            "path",
                            BencodeValue::List(path.iter().map(|p| s(p)).collect()),
                        ),
                    ])
                })
                .collect();
            info_entries.push(("files".to_string(), BencodeValue::List(file_entries)));
        }
        bencode_encode(&dict(vec![
            ("announce", s(announce)),
            ("info", BencodeValue::Dict(info_entries)),
        ]))
    }

    #[test]
    fn metainfo_multi_and_single() {
        // Mirror the Kotlin multi-file case: 3 files totaling 35000 bytes.
        let f0 = vec![b'a'; 20_000];
        let f1 = vec![b'b'; 10_000];
        let f2 = vec![b'c'; 5_000];
        let bytes = build_torrent_bytes(
            "album",
            vec![
                (vec!["album".into(), "01.mp3".into()], f0),
                (vec!["album".into(), "02.mp3".into()], f1),
                (vec!["album".into(), "03.mp3".into()], f2),
            ],
            16384,
            false,
            "udp://tracker.example.com:6969/announce",
        );
        let meta = parse_metainfo(&bytes).unwrap();
        assert_eq!(meta.name, "album");
        assert_eq!(meta.files.len(), 3);
        assert_eq!(meta.total_length(), 35_000);
        assert_eq!(meta.files[0].offset, 0);
        assert_eq!(meta.files[1].offset, 20_000);
        assert_eq!(meta.files[2].offset, 30_000);
        assert_eq!(meta.piece_count(), 3);
        assert_eq!(meta.piece_byte_count(0), 16384);
        assert_eq!(meta.piece_byte_count(2), 35_000 - 2 * 16384);
        assert_eq!(meta.file_piece_range(0), (0, 1));
        assert_eq!(meta.file_piece_range(2), (1, 2));
        assert_eq!(meta.trackers(), vec!["udp://tracker.example.com:6969/announce".to_string()]);

        let reparsed = parse_metainfo(&meta.encode_metainfo_bytes()).unwrap();
        assert_eq!(meta.info_hash, reparsed.info_hash);
        assert_eq!(
            meta.files.iter().map(|f| f.display_path()).collect::<Vec<_>>(),
            reparsed.files.iter().map(|f| f.display_path()).collect::<Vec<_>>()
        );

        let single = build_torrent_bytes(
            "data.bin",
            vec![(vec!["data.bin".into()], vec![7u8; 100])],
            16384,
            true,
            "udp://127.0.0.1:1/announce",
        );
        let meta1 = parse_metainfo(&single).unwrap();
        assert_eq!(meta1.files.len(), 1);
        assert_eq!(meta1.files[0].path, vec!["data.bin".to_string()]);
        assert_eq!(meta1.total_length(), 100);
    }

    #[test]
    fn metainfo_rejects_piece_count_mismatch() {
        // Corrupt piece count: build with 2 pieces worth of hashes but claim
        // a length needing 3 pieces by truncating the pieces blob.
        let mut global = vec![0u8; 50_000];
        let mut hashes: Vec<u8> = Vec::new();
        for chunk in global.chunks(16384) {
            hashes.extend_from_slice(&sha1(chunk));
        }
        hashes.truncate(2 * 20);
        let info = dict(vec![
            ("name", s("data.bin")),
            ("piece length", BencodeValue::Int(16384)),
            ("pieces", BencodeValue::Bytes(hashes)),
            ("length", BencodeValue::Int(global.len() as i64)),
        ]);
        let bytes = bencode_encode(&dict(vec![("info", info)]));
        let err = parse_metainfo(&bytes).unwrap_err();
        assert!(err.contains("Piece hash count"), "unexpected error: {err}");
        global.clear();
    }

    #[test]
    fn piece_picker_batch_have_and_pick_acquire() {
        let picker = PiecePicker::new(4, vec![true, true, true, true]).unwrap();
        picker.on_have_batch(&[0, 1, 1, 2]);
        // Availability: piece0=1, piece1=2, piece2=1, piece3=0.
        let have: HashSet<i64> = [0, 1, 2, 3].into_iter().collect();
        // Rarest fresh first (piece 3, avail 0), acquired atomically.
        assert_eq!(picker.pick_set_acquire(&have), Some(3));
        // Next pick skips in-flight piece 3, takes avail-1 piece (0 before 2).
        assert_eq!(picker.pick_set_acquire(&have), Some(0));
        picker.on_have_batch(&[]);
        assert_eq!(picker.pick_set(&have), Some(2));
    }

    #[test]
    fn piece_picker_bitfield_acquire_is_atomic_and_releasable() {
        let picker = PiecePicker::new(4, vec![true, true, true, true]).unwrap();
        picker.on_peer_bitfield(&[true, true, true, false]);
        // Availability: pieces 0..2 = 1, piece 3 = 0; peer has all.
        let peer_has = [true, true, true, true];
        assert_eq!(picker.pick_bitfield_acquire(&peer_has), Some(3));
        // The acquire already counted piece 3 in-flight, so a plain
        // pick now treats it as taken and moves to the next rarest.
        assert_eq!(picker.pick_bitfield(&peer_has), Some(0));
        // Releasing (disconnect path) makes it fresh again.
        picker.release_in_flight(3);
        assert_eq!(picker.pick_bitfield(&peer_has), Some(3));
    }

    #[test]
    fn piece_picker_rarest_endgame_wanted() {
        let picker = PiecePicker::new(4, vec![true, true, false, false]).unwrap();
        picker.on_peer_bitfield(&[true, true, false, true]);
        picker.on_peer_bitfield(&[true, false, true, false]);
        assert_eq!(picker.wanted_count(), 2);
        let have: HashSet<i64> = [0, 1].into_iter().collect();
        assert_eq!(picker.pick_set(&have), Some(1));
        picker.acquire_in_flight(1);
        assert_eq!(picker.pick_set(&have), Some(0));
        picker.acquire_in_flight(0);
        assert_eq!(picker.pick_set(&have), Some(1)); // endgame duplicate
        picker.mark_completed(1);
        assert_eq!(picker.completed_wanted_count(), 1);
        assert_eq!(picker.pick_set(&[1, 3].into_iter().collect()), None);
        picker.mark_completed(0);
        assert!(picker.all_wanted_complete());

        let picker2 = PiecePicker::new(3, vec![true, false, false]).unwrap();
        picker2.mark_completed(0);
        picker2.mark_completed(1);
        assert_eq!(picker2.completed_wanted_count(), 1);
        picker2.set_wanted_pieces(vec![true, true, false]).unwrap();
        assert_eq!(picker2.completed_wanted_count(), 2);

        let picker3 = PiecePicker::new(2, vec![true, true]).unwrap();
        assert_eq!(picker3.mark_completed_returning(0), (true, true));
        assert_eq!(picker3.mark_completed_returning(0), (false, true));

        // Reject duplicate dict keys and non-canonical integers; allow unsorted keys for interop.
        assert!(bencode_parse(b"d1:ai1e1:ai2ee").is_err());
        assert!(bencode_parse(b"d1:bi1e1:ai2ee").is_ok());
        assert!(bencode_parse(b"i-0e").is_err());
        assert!(bencode_parse(b"i01e").is_err());
        assert!(bencode_parse(b"01:a").is_err());

        // Support BEP 3 dict-list peers and BEP 7 compact peers6.
        let dict_resp = b"d8:intervali60e5:peersld2:ip7:1.2.3.44:porti6881eee6:peers618:\x20\x01\x0d\xb8\x00\x00\x00\x00\x00\x00\x00\x00\x00\x00\x00\x01\x1a\xe1e";
        let ann = parse_http_announce_response(dict_resp).unwrap();
        assert_eq!(ann.peers.len(), 2);
        assert_eq!(ann.peers[0].0, "1.2.3.4");
        assert_eq!(ann.peers[1].1, 6881);
    }

    #[test]
    fn tracker_udp_packets() {
        let connect = build_udp_connect_request(0x01020304);
        assert_eq!(connect.len(), 16);
        assert_eq!(i64::from_be_bytes(connect[0..8].try_into().unwrap()), 0x41727101980);
        assert_eq!(i32::from_be_bytes(connect[8..12].try_into().unwrap()), 0);
        assert_eq!(i32::from_be_bytes(connect[12..16].try_into().unwrap()), 0x01020304);

        let mut connect_response = Vec::new();
        connect_response.extend_from_slice(&0i32.to_be_bytes());
        connect_response.extend_from_slice(&0x01020304i32.to_be_bytes());
        connect_response.extend_from_slice(&0x1122334455667788i64.to_be_bytes());
        assert_eq!(
            parse_udp_connect_response(&connect_response, 0x01020304).unwrap(),
            0x1122334455667788
        );

        let info_hash: Vec<u8> = (0u8..20).collect();
        let peer_id = vec![65u8; 20];
        let announce = build_udp_announce_request(
            42, 7, &info_hash, &peer_id, 1000, 2000, 3000, 2, 0, 99, 6881,
        )
        .unwrap();
        assert_eq!(announce.len(), 98);
        assert_eq!(i64::from_be_bytes(announce[0..8].try_into().unwrap()), 42);
        assert_eq!(i32::from_be_bytes(announce[8..12].try_into().unwrap()), 1);
        assert_eq!(i32::from_be_bytes(announce[12..16].try_into().unwrap()), 7);
        assert_eq!(&announce[16..36], &info_hash[..]);
        assert_eq!(&announce[36..56], &peer_id[..]);
        assert_eq!(i64::from_be_bytes(announce[56..64].try_into().unwrap()), 1000);
        assert_eq!(i64::from_be_bytes(announce[64..72].try_into().unwrap()), 2000);
        assert_eq!(i64::from_be_bytes(announce[72..80].try_into().unwrap()), 3000);
        assert_eq!(i32::from_be_bytes(announce[80..84].try_into().unwrap()), 2);
        assert_eq!(i32::from_be_bytes(announce[84..88].try_into().unwrap()), 0);
        assert_eq!(i32::from_be_bytes(announce[88..92].try_into().unwrap()), 99);
        assert_eq!(i32::from_be_bytes(announce[92..96].try_into().unwrap()), -1);
        assert_eq!(
            i16::from_be_bytes(announce[96..98].try_into().unwrap()) as u16,
            6881
        );

        let peer_bytes: [u8; 12] = [127, 0, 0, 1, 0x1A, 0xE1, 10, 0, 0, 2, 0x00, 0x50];
        let mut response = Vec::new();
        response.extend_from_slice(&1i32.to_be_bytes());
        response.extend_from_slice(&7i32.to_be_bytes());
        response.extend_from_slice(&1800i32.to_be_bytes());
        response.extend_from_slice(&3i32.to_be_bytes());
        response.extend_from_slice(&4i32.to_be_bytes());
        response.extend_from_slice(&peer_bytes);
        let result = parse_udp_announce_response(&response, 7).unwrap();
        assert_eq!(result.interval_sec, 1800);
        assert_eq!(result.peers.len(), 2);
        assert_eq!(result.peers[0], ("127.0.0.1".to_string(), 6881));
        assert_eq!(result.peers[1], ("10.0.0.2".to_string(), 80));
    }

    #[test]
    fn sanitize_segment_blocks_dot_segments_and_separators() {
        assert_eq!(sanitize_segment(".."), "_");
        assert_eq!(sanitize_segment("."), "_");
        assert_eq!(sanitize_segment("  "), "_");
        assert_eq!(sanitize_segment("a/b\\c"), "a_b_c");
    }

    #[test]
    fn parse_magnet_survives_multibyte_utf8_xt() {
        let res = parse_magnet("magnet:?xt=éééééé");
        assert!(res.is_err());
    }

    #[test]
    fn peer_handshake_handles_short_inputs_without_panic() {
        let short_ih = [1u8; 5];
        let short_pid = [2u8; 3];
        let hs = build_peer_handshake(&short_ih, &short_pid);
        assert_eq!(hs.len(), 68);
        assert_eq!(&hs[28..33], &short_ih);
        assert_eq!(&hs[48..51], &short_pid);
        assert!(parse_peer_handshake(&hs, &short_ih).is_err());
    }

    #[test]
    fn pick_bitfield_acquire_saturates_in_flight_u16() {
        let picker = PiecePicker::new(1, vec![true]).expect("picker");
        picker.on_peer_bitfield(&[true]);
        for _ in 0..3 {
            assert_eq!(picker.pick_bitfield_acquire(&[true]), Some(0));
        }
    }

    #[test]
    fn parse_magnet_preserves_plus_in_tracker_url() {
        let m = parse_magnet(
            "magnet:?xt=urn:btih:da39a3ee5e6b4b0d3255bfef95601890afd80709\
             &dn=Hello+World\
             &tr=https%3A%2F%2Ftracker.example.com%2Fannounce%3Ftag%3Da+b",
        )
        .unwrap();
        assert_eq!(m.display_name.as_deref(), Some("Hello World"));
        assert_eq!(
            m.trackers,
            vec!["https://tracker.example.com/announce?tag=a+b".to_string()]
        );
    }

    #[test]
    fn file_piece_range_guards_zero_piece_length_and_overflow() {
        let meta = TorrentMetainfo {
            info_hash: vec![0u8; 20],
            name: "bad".to_string(),
            piece_length: 0,
            piece_hashes: vec![[0u8; 20]],
            files: vec![
                TorrentFileEntry {
                    path: vec!["a".to_string()],
                    length: 100,
                    offset: 0,
                },
                TorrentFileEntry {
                    path: vec!["b".to_string()],
                    length: 10,
                    offset: i64::MAX - 2,
                },
                TorrentFileEntry {
                    path: vec!["c".to_string()],
                    length: 10,
                    offset: -5,
                },
            ],
            announce: None,
            announce_list: Vec::new(),
            info_dict: Vec::new(),
        };
        assert_eq!(meta.file_piece_range(0), (-1, -2));
        assert_eq!(meta.piece_byte_count(0), 0);
        let mut valid_len = meta.clone();
        valid_len.piece_length = 16;
        assert_eq!(valid_len.file_piece_range(1), (-1, -2));
        assert_eq!(valid_len.file_piece_range(2), (-1, -2));
        assert_eq!(valid_len.file_piece_range(99), (-1, -2));
        let wanted = wanted_pieces_for_files(&valid_len, &HashSet::from([0, 1, 2, 99]));
        assert_eq!(wanted, vec![true]);
    }
}
