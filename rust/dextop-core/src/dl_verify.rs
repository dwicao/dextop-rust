//! Whole-file checksum verification — clean-room 1:1 port of
//! `anefzaoui/misterdownloadmanager` `crates/engine/src/verify.rs` (GPL-3.0).
//!
//! Uses `ring::digest` (already linked) for SHA-1/SHA-256/SHA-512 plus compact
//! pure-Rust ISO 3309 CRC32 and RFC 1321 MD5 (zero new dependencies).

use ring::digest;
use serde::{Deserialize, Serialize};
use std::fs::File;
use std::io::{self, Read};
use std::path::Path;
use std::sync::atomic::{AtomicU64, Ordering};

#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize, Deserialize)]
pub enum Algo {
    Crc32,
    Md5,
    Sha1,
    Sha256,
    Sha512,
}

impl Algo {
    pub fn name(self) -> &'static str {
        match self {
            Algo::Crc32 => "crc32",
            Algo::Md5 => "md5",
            Algo::Sha1 => "sha1",
            Algo::Sha256 => "sha256",
            Algo::Sha512 => "sha512",
        }
    }

    pub fn byte_len(self) -> usize {
        match self {
            Algo::Crc32 => 4,
            Algo::Md5 => 16,
            Algo::Sha1 => 20,
            Algo::Sha256 => 32,
            Algo::Sha512 => 64,
        }
    }

    pub fn strength(self) -> u8 {
        match self {
            Algo::Crc32 => 0,
            Algo::Md5 => 1,
            Algo::Sha1 => 2,
            Algo::Sha256 => 3,
            Algo::Sha512 => 4,
        }
    }
}

/// Hash provenance determines mismatch policy (MDM 1:1):
/// - `User` / `Published`: mismatch fails the download (keeps `.part`).
/// - `Server`: mismatch emits a warning and keeps the finished file.
#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize, Deserialize)]
pub enum Origin {
    User,
    Published,
    Server,
}

impl Origin {
    pub fn as_str(self) -> &'static str {
        match self {
            Origin::User => "user",
            Origin::Published => "published",
            Origin::Server => "server",
        }
    }

    pub fn from_str_lossy(s: &str) -> Self {
        match s.trim().to_ascii_lowercase().as_str() {
            "user" => Origin::User,
            "published" => Origin::Published,
            _ => Origin::Server,
        }
    }

    pub fn is_strict(self) -> bool {
        matches!(self, Origin::User | Origin::Published)
    }
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Hash {
    pub algo: Algo,
    pub value: Vec<u8>,
    pub origin: Origin,
}

impl Hash {
    pub fn display(&self) -> String {
        format!("{}:{}", self.algo.name(), hex_encode(&self.value))
    }

    /// Parse user-supplied hash text: raw hex, grouped hex, `sha256:...`,
    /// `SHA-256 = ...`, or `sha256sum` lines (`<hex>  *file`).
    pub fn parse(input: &str) -> Option<Hash> {
        let text = input.trim();
        if text.is_empty() {
            return None;
        }
        let (name, rest) = match text.split_once(':').or_else(|| text.split_once('=')) {
            Some((n, r))
                if !n.is_empty()
                    && n.len() <= 10
                    && n.trim()
                        .bytes()
                        .all(|b| b.is_ascii_alphanumeric() || b == b'-') =>
            {
                (
                    Some(n.trim().to_ascii_lowercase().replace('-', "")),
                    r.trim(),
                )
            }
            _ => (None, text),
        };
        let first = rest.split_whitespace().next()?;
        let groups: String = rest
            .split_whitespace()
            .take_while(|w| w.len() == first.len() && w.bytes().all(|b| b.is_ascii_hexdigit()))
            .collect();
        let candidate = if first.len() <= 8 {
            from_hex(name.as_deref(), &groups).or_else(|| from_hex(name.as_deref(), first))
        } else {
            from_hex(name.as_deref(), first)
        };
        candidate.map(|(algo, value)| Hash {
            algo,
            value,
            origin: Origin::User,
        })
    }

    /// Extract strongest server-announced hash from HTTP response headers
    /// (`Digest`, `Repr-Digest`, `Content-MD5`, `x-goog-hash: md5=...`).
    /// Skips transformed bodies (`transformed(headers) == true`).
    pub fn from_headers(headers: &[(String, String)]) -> Option<Hash> {
        if transformed(headers) {
            return None;
        }
        let mut found: Vec<Hash> = Vec::new();
        for (k, v) in headers {
            if k.eq_ignore_ascii_case("repr-digest") {
                for item in v.split(',') {
                    if let Some((alg, val)) = item.split_once('=') {
                        let algo = match alg.trim().to_ascii_lowercase().as_str() {
                            "sha-512" | "sha512" => Some(Algo::Sha512),
                            "sha-256" | "sha256" => Some(Algo::Sha256),
                            _ => None,
                        };
                        let inner = val.trim().trim_matches(':');
                        if let (Some(a), Some(bytes)) = (algo, b64_decode(inner)) {
                            if bytes.len() == a.byte_len() {
                                found.push(Hash { algo: a, value: bytes, origin: Origin::Server });
                            }
                        }
                    }
                }
            } else if k.eq_ignore_ascii_case("digest") {
                for item in v.split(',') {
                    if let Some((alg, val)) = item.split_once('=') {
                        let algo = match alg.trim().to_ascii_lowercase().as_str() {
                            "sha-512" | "sha512" => Some(Algo::Sha512),
                            "sha-256" | "sha256" => Some(Algo::Sha256),
                            "sha" | "sha-1" | "sha1" => Some(Algo::Sha1),
                            "md5" => Some(Algo::Md5),
                            _ => None,
                        };
                        if let (Some(a), Some(bytes)) = (algo, b64_decode(val.trim())) {
                            if bytes.len() == a.byte_len() {
                                found.push(Hash { algo: a, value: bytes, origin: Origin::Server });
                            }
                        }
                    }
                }
            } else if k.eq_ignore_ascii_case("content-md5") {
                if let Some(bytes) = b64_decode(v.trim()) {
                    if bytes.len() == 16 {
                        found.push(Hash { algo: Algo::Md5, value: bytes, origin: Origin::Server });
                    }
                }
            } else if k.eq_ignore_ascii_case("x-goog-hash") {
                let decompressed = headers.iter().any(|(hk, hv)| {
                    hk.eq_ignore_ascii_case("x-goog-stored-content-encoding")
                        && !hv.trim().eq_ignore_ascii_case("identity")
                        && !hv.trim().is_empty()
                }) && !headers.iter().any(|(hk, hv)| {
                    hk.eq_ignore_ascii_case("content-encoding")
                        && !hv.trim().eq_ignore_ascii_case("identity")
                        && !hv.trim().is_empty()
                });
                if !decompressed {
                    for part in v.split(',') {
                        if let Some(rest) = part.trim().strip_prefix("md5=") {
                            if let Some(bytes) = b64_decode(rest.trim()) {
                                if bytes.len() == 16 {
                                    found.push(Hash {
                                        algo: Algo::Md5,
                                        value: bytes,
                                        origin: Origin::Server,
                                    });
                                }
                            }
                        }
                    }
                }
            }
        }
        found.into_iter().max_by_key(|h| h.algo.strength())
    }
}

/// True when the response body may differ from the stored/hashed object
/// (`Content-Encoding != identity`, `x-oss-meta-encode`, or `Warning: 214`).
pub fn transformed(headers: &[(String, String)]) -> bool {
    for (k, v) in headers {
        let t = v.trim();
        if k.eq_ignore_ascii_case("content-encoding") {
            if t.split(',')
                .map(str::trim)
                .any(|c| !c.is_empty() && !c.eq_ignore_ascii_case("identity"))
            {
                return true;
            }
        } else if k.eq_ignore_ascii_case("x-oss-meta-encode") {
            if !(t.is_empty() || t == "0" || t.eq_ignore_ascii_case("false")) {
                return true;
            }
        } else if k.eq_ignore_ascii_case("warning") && t.starts_with("214") {
            return true;
        }
    }
    false
}

fn from_hex(name: Option<&str>, digits: &str) -> Option<(Algo, Vec<u8>)> {
    let bytes = hex_decode(digits)?;
    let algo = match name {
        Some("crc32") => Algo::Crc32,
        Some("md5") => Algo::Md5,
        Some("sha1") | Some("sha") => Algo::Sha1,
        Some("sha256") => Algo::Sha256,
        Some("sha512") => Algo::Sha512,
        Some(_) => return None,
        None => match bytes.len() {
            4 => Algo::Crc32,
            16 => Algo::Md5,
            20 => Algo::Sha1,
            32 => Algo::Sha256,
            64 => Algo::Sha512,
            _ => return None,
        },
    };
    if bytes.len() == algo.byte_len() {
        Some((algo, bytes))
    } else {
        None
    }
}

pub fn hex_encode(bytes: &[u8]) -> String {
    const HEX: &[u8; 16] = b"0123456789abcdef";
    let mut out = String::with_capacity(bytes.len() * 2);
    for &b in bytes {
        out.push(HEX[(b >> 4) as usize] as char);
        out.push(HEX[(b & 0xf) as usize] as char);
    }
    out
}

pub fn hex_decode(s: &str) -> Option<Vec<u8>> {
    if s.is_empty() || s.len() % 2 != 0 {
        return None;
    }
    let mut out = Vec::with_capacity(s.len() / 2);
    let b = s.as_bytes();
    let val = |c: u8| -> Option<u8> {
        match c {
            b'0'..=b'9' => Some(c - b'0'),
            b'a'..=b'f' => Some(c - b'a' + 10),
            b'A'..=b'F' => Some(c - b'A' + 10),
            _ => None,
        }
    };
    let mut i = 0;
    while i < b.len() {
        out.push((val(b[i])? << 4) | val(b[i + 1])?);
        i += 2;
    }
    Some(out)
}

fn b64_decode(input: &str) -> Option<Vec<u8>> {
    let clean: Vec<u8> = input
        .bytes()
        .filter(|b| !b.is_ascii_whitespace())
        .collect();
    if clean.is_empty() || clean.len() % 4 != 0 {
        return None;
    }
    let lut = |c: u8| -> Option<u8> {
        match c {
            b'A'..=b'Z' => Some(c - b'A'),
            b'a'..=b'z' => Some(c - b'a' + 26),
            b'0'..=b'9' => Some(c - b'0' + 52),
            b'+' => Some(62),
            b'/' => Some(63),
            _ => None,
        }
    };
    let mut out = Vec::with_capacity(clean.len() / 4 * 3);
    for chunk in clean.chunks_exact(4) {
        let a = lut(chunk[0])?;
        let b = lut(chunk[1])?;
        out.push((a << 2) | (b >> 4));
        if chunk[2] != b'=' {
            let c = lut(chunk[2])?;
            out.push((b << 4) | (c >> 2));
            if chunk[3] != b'=' {
                let d = lut(chunk[3])?;
                out.push((c << 6) | d);
            }
        } else if chunk[3] != b'=' {
            return None;
        }
    }
    Some(out)
}

// --- Pure-Rust ISO 3309 CRC32 -----------------------------------------------

pub struct Crc32 {
    state: u32,
}

impl Crc32 {
    pub fn new() -> Self {
        Self { state: 0xFFFF_FFFF }
    }

    pub fn update(&mut self, data: &[u8]) {
        let mut crc = self.state;
        for &byte in data {
            crc ^= byte as u32;
            for _ in 0..8 {
                let mask = (crc & 1).wrapping_neg();
                crc = (crc >> 1) ^ (0xEDB8_8320 & mask);
            }
        }
        self.state = crc;
    }

    pub fn finalize(self) -> u32 {
        !self.state
    }
}

impl Default for Crc32 {
    fn default() -> Self {
        Self::new()
    }
}

pub fn crc32(data: &[u8]) -> u32 {
    let mut h = Crc32::new();
    h.update(data);
    h.finalize()
}

// --- Pure-Rust RFC 1321 MD5 -------------------------------------------------

const MD5_S: [u32; 64] = [
    7, 12, 17, 22, 7, 12, 17, 22, 7, 12, 17, 22, 7, 12, 17, 22,
    5, 9, 14, 20, 5, 9, 14, 20, 5, 9, 14, 20, 5, 9, 14, 20,
    4, 11, 16, 23, 4, 11, 16, 23, 4, 11, 16, 23, 4, 11, 16, 23,
    6, 10, 15, 21, 6, 10, 15, 21, 6, 10, 15, 21, 6, 10, 15, 21,
];

const MD5_K: [u32; 64] = [
    0xd76aa478, 0xe8c7b756, 0x242070db, 0xc1bdceee, 0xf57c0faf, 0x4787c62a, 0xa8304613, 0xfd469501,
    0x698098d8, 0x8b44f7af, 0xffff5bb1, 0x895cd7be, 0x6b901122, 0xfd987193, 0xa679438e, 0x49b40821,
    0xf61e2562, 0xc040b340, 0x265e5a51, 0xe9b6c7aa, 0xd62f105d, 0x02441453, 0xd8a1e681, 0xe7d3fbc8,
    0x21e1cde6, 0xc33707d6, 0xf4d50d87, 0x455a14ed, 0xa9e3e905, 0xfcefa3f8, 0x676f02d9, 0x8d2a4c8a,
    0xfffa3942, 0x8771f681, 0x6d9d6122, 0xfde5380c, 0xa4beea44, 0x4bdecfa9, 0xf6bb4b60, 0xbebfbc70,
    0x289b7ec6, 0xeaa127fa, 0xd4ef3085, 0x04881d05, 0xd9d4d039, 0xe6db99e5, 0x1fa27cf8, 0xc4ac5665,
    0xf4292244, 0x432aff97, 0xab9423a7, 0xfc93a039, 0x655b59c3, 0x8f0ccc92, 0xffeff47d, 0x85845dd1,
    0x6fa87e4f, 0xfe2ce6e0, 0xa3014314, 0x4e0811a1, 0xf7537e82, 0xbd3af235, 0x2ad7d2bb, 0xeb86d391,
];

pub struct Md5 {
    state: [u32; 4],
    count: u64,
    buf: [u8; 64],
    buf_len: usize,
}

impl Md5 {
    pub fn new() -> Self {
        Self {
            state: [0x6745_2301, 0xefcd_ab89, 0x98ba_dcfe, 0x1032_5476],
            count: 0,
            buf: [0u8; 64],
            buf_len: 0,
        }
    }

    fn compress(&mut self, block: &[u8; 64]) {
        let mut m = [0u32; 16];
        for i in 0..16 {
            m[i] = u32::from_le_bytes([
                block[i * 4],
                block[i * 4 + 1],
                block[i * 4 + 2],
                block[i * 4 + 3],
            ]);
        }
        let (mut a, mut b, mut c, mut d) = (self.state[0], self.state[1], self.state[2], self.state[3]);
        for i in 0..64 {
            let (f, g) = match i {
                0..=15 => ((b & c) | (!b & d), i),
                16..=31 => ((d & b) | (!d & c), (5 * i + 1) % 16),
                32..=47 => (b ^ c ^ d, (3 * i + 5) % 16),
                _ => (c ^ (b | !d), (7 * i) % 16),
            };
            let tmp = d;
            d = c;
            c = b;
            let x = a.wrapping_add(f).wrapping_add(MD5_K[i]).wrapping_add(m[g]);
            b = b.wrapping_add(x.rotate_left(MD5_S[i]));
            a = tmp;
        }
        self.state[0] = self.state[0].wrapping_add(a);
        self.state[1] = self.state[1].wrapping_add(b);
        self.state[2] = self.state[2].wrapping_add(c);
        self.state[3] = self.state[3].wrapping_add(d);
    }

    pub fn update(&mut self, data: &[u8]) {
        self.count = self.count.wrapping_add(data.len() as u64);
        let mut off = 0usize;
        if self.buf_len > 0 {
            let need = (64 - self.buf_len).min(data.len());
            self.buf[self.buf_len..self.buf_len + need].copy_from_slice(&data[..need]);
            self.buf_len += need;
            off += need;
            if self.buf_len == 64 {
                let block = self.buf;
                self.compress(&block);
                self.buf_len = 0;
            }
        }
        while off + 64 <= data.len() {
            let block: [u8; 64] = data[off..off + 64].try_into().unwrap();
            self.compress(&block);
            off += 64;
        }
        if off < data.len() {
            let rem = data.len() - off;
            self.buf[..rem].copy_from_slice(&data[off..]);
            self.buf_len = rem;
        }
    }

    pub fn finalize(mut self) -> [u8; 16] {
        let bits = self.count.wrapping_mul(8);
        self.update(&[0x80]);
        let pad = if self.buf_len <= 56 {
            56 - self.buf_len
        } else {
            120 - self.buf_len
        };
        let zeros = [0u8; 64];
        let mut rem = pad;
        while rem > 0 {
            let take = rem.min(64);
            self.update(&zeros[..take]);
            rem -= take;
        }
        self.update(&bits.to_le_bytes());
        let mut out = [0u8; 16];
        for i in 0..4 {
            out[i * 4..i * 4 + 4].copy_from_slice(&self.state[i].to_le_bytes());
        }
        out
    }
}

impl Default for Md5 {
    fn default() -> Self {
        Self::new()
    }
}

pub fn digest_file_counted(path: &Path, algo: Algo, read: &AtomicU64) -> io::Result<Vec<u8>> {
    let mut f = File::open(path)?;
    let mut buf = vec![0u8; 256 * 1024];
    Ok(match algo {
        Algo::Crc32 => {
            let mut h = Crc32::new();
            loop {
                let n = f.read(&mut buf)?;
                if n == 0 {
                    break;
                }
                h.update(&buf[..n]);
                read.fetch_add(n as u64, Ordering::Relaxed);
            }
            h.finalize().to_be_bytes().to_vec()
        }
        Algo::Md5 => {
            let mut h = Md5::new();
            loop {
                let n = f.read(&mut buf)?;
                if n == 0 {
                    break;
                }
                h.update(&buf[..n]);
                read.fetch_add(n as u64, Ordering::Relaxed);
            }
            h.finalize().to_vec()
        }
        Algo::Sha1 | Algo::Sha256 | Algo::Sha512 => {
            let alg = match algo {
                Algo::Sha1 => &digest::SHA1_FOR_LEGACY_USE_ONLY,
                Algo::Sha256 => &digest::SHA256,
                _ => &digest::SHA512,
            };
            let mut ctx = digest::Context::new(alg);
            loop {
                let n = f.read(&mut buf)?;
                if n == 0 {
                    break;
                }
                ctx.update(&buf[..n]);
                read.fetch_add(n as u64, Ordering::Relaxed);
            }
            ctx.finish().as_ref().to_vec()
        }
    })
}

pub fn verify_file(path: &Path, expected: &Hash) -> io::Result<(bool, String)> {
    let actual = digest_file_counted(path, expected.algo, &AtomicU64::new(0))?;
    let hex = format!("{}:{}", expected.algo.name(), hex_encode(&actual));
    Ok((actual == expected.value, hex))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn md5_and_crc32_rfc_vectors() {
        let mut m = Md5::new();
        m.update(b"abc");
        assert_eq!(hex_encode(&m.finalize()), "900150983cd24fb0d6963f7d28e17f72");
        assert_eq!(crc32(b"123456789"), 0xcbf4_3926);
    }

    #[test]
    fn parse_user_hashes_and_groups() {
        let h = Hash::parse("SHA256: e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855 *empty.bin").unwrap();
        assert_eq!(h.algo, Algo::Sha256);
        assert_eq!(h.origin, Origin::User);
        let grouped = Hash::parse("e3b0c442 98fc1c14 9afbf4c8 996fb924 27ae41e4 649b934c a495991b 7852b855").unwrap();
        assert_eq!(grouped.algo, Algo::Sha256);
        assert!(Hash::parse("md5:bad").is_none());
    }

    #[test]
    fn server_headers_and_transformed_guard() {
        let headers = vec![
            ("Content-MD5".into(), "kAFQmDzST7DWlj99KOF/cg==".into()),
            ("Repr-Digest".into(), "sha-256=:ungWv48Bz+pBQUDeXa4iI7ADYaOWF3qctBD/YfIAFa0=:".into()),
        ];
        let h = Hash::from_headers(&headers).unwrap();
        assert_eq!(h.algo, Algo::Sha256);
        assert_eq!(h.origin, Origin::Server);

        let coded = vec![
            ("Content-Encoding".into(), "gzip".into()),
            ("Content-MD5".into(), "kAFQmDzST7DWlj99KOF/cg==".into()),
        ];
        assert!(transformed(&coded));
        assert!(Hash::from_headers(&coded).is_none());
    }
}
