//! Content-Encoding post-download decoding — clean-room 1:1 port of
//! `anefzaoui/misterdownloadmanager` `crates/engine/src/coding.rs` (GPL-3.0).
//!
//! Fetches coded representation bytes (RFC 9110 §8.4.1) over Range requests,
//! then decodes once finished — keeping Chromium's exception for files that
//! are themselves compressed (`.gz`, `.tgz`, `application/gzip`).

use flate2::read::{DeflateDecoder, MultiGzDecoder, ZlibDecoder};
use std::fs::{self, File};
use std::io::{self, Read, Write};
use std::path::Path;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Coding {
    Gzip,
    Deflate,
}

impl Coding {
    pub fn name(self) -> &'static str {
        match self {
            Coding::Gzip => "gzip",
            Coding::Deflate => "deflate",
        }
    }

    fn parse(token: &str) -> Option<Coding> {
        match token.trim().to_ascii_lowercase().as_str() {
            "gzip" | "x-gzip" => Some(Coding::Gzip),
            "deflate" => Some(Coding::Deflate),
            _ => None,
        }
    }
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub enum Plan {
    Plain,
    Decode(Vec<Coding>),
    Compressed(Coding),
    Unknown(String),
}

/// Decide whether a finished download's `Content-Encoding` should be decoded.
pub fn plan(content_encoding: &str, content_type: &str, filename: &str) -> Plan {
    let raw = content_encoding.trim();
    if raw.is_empty() || raw.eq_ignore_ascii_case("identity") {
        return Plan::Plain;
    }
    let mut codings = Vec::new();
    for tok in raw.split(',').map(str::trim) {
        if tok.is_empty() || tok.eq_ignore_ascii_case("identity") {
            continue;
        }
        match Coding::parse(tok) {
            Some(c) => codings.push(c),
            None => return Plan::Unknown(raw.to_string()),
        }
    }
    if codings.is_empty() {
        return Plan::Plain;
    }
    // Chromium exception: do not double-decompress files that are already gzip archives.
    if codings.len() == 1 && codings[0] == Coding::Gzip {
        let low_name = filename.to_ascii_lowercase();
        let low_ct = content_type
            .split(';')
            .next()
            .unwrap_or("")
            .trim()
            .to_ascii_lowercase();
        if low_name.ends_with(".gz")
            || low_name.ends_with(".tgz")
            || low_name.ends_with(".svgz")
            || matches!(
                low_ct.as_str(),
                "application/gzip" | "application/x-gzip" | "application/x-compressed"
            )
        {
            return Plan::Compressed(Coding::Gzip);
        }
    }
    Plan::Decode(codings)
}

/// Decode `path` in-place via a sibling temp file, applying `codings` in reverse
/// order (last applied by server decoded first). Returns decoded byte length.
pub fn decode_file_in_place(path: &Path, codings: &[Coding]) -> io::Result<u64> {
    let mut current_size = fs::metadata(path)?.len();
    for &coding in codings.iter().rev() {
        let tmp = path.with_file_name(format!(
            "{}.decode.tmp",
            path.file_name().unwrap_or_default().to_string_lossy()
        ));
        let res = (|| -> io::Result<u64> {
            let src = File::open(path)?;
            let mut dst = File::create(&tmp)?;
            let mut buf = vec![0u8; 128 * 1024];
            let mut copy_from = |reader: &mut dyn Read, out: &mut File| -> io::Result<u64> {
                let mut total = 0u64;
                loop {
                    let n = reader.read(&mut buf)?;
                    if n == 0 {
                        break;
                    }
                    out.write_all(&buf[..n])?;
                    total += n as u64;
                }
                Ok(total)
            };
            let written: u64 = match coding {
                Coding::Gzip => {
                    let mut dec = MultiGzDecoder::new(src);
                    copy_from(&mut dec, &mut dst)?
                }
                Coding::Deflate => {
                    let mut zlib = ZlibDecoder::new(src);
                    match copy_from(&mut zlib, &mut dst) {
                        Ok(n) => n,
                        Err(_) => {
                            drop(dst);
                            dst = File::create(&tmp)?;
                            let raw_src = File::open(path)?;
                            let mut raw_dec = DeflateDecoder::new(raw_src);
                            copy_from(&mut raw_dec, &mut dst)?
                        }
                    }
                }
            };
            dst.sync_data()?;
            Ok(written)
        })();
        match res {
            Ok(n) => {
                fs::rename(&tmp, path)?;
                current_size = n;
            }
            Err(e) => {
                let _ = fs::remove_file(&tmp);
                return Err(e);
            }
        }
    }
    Ok(current_size)
}

#[cfg(test)]
mod tests {
    use super::*;
    use flate2::write::GzEncoder;
    use flate2::Compression;

    #[test]
    fn plan_respects_chromium_gzip_exception() {
        assert_eq!(plan("", "text/plain", "a.txt"), Plan::Plain);
        assert_eq!(plan("gzip", "text/plain", "a.txt"), Plan::Decode(vec![Coding::Gzip]));
        assert_eq!(plan("gzip", "application/octet-stream", "archive.tar.gz"), Plan::Compressed(Coding::Gzip));
        assert_eq!(plan("gzip", "application/gzip", "blob.bin"), Plan::Compressed(Coding::Gzip));
        assert_eq!(plan("br", "text/plain", "a.txt"), Plan::Unknown("br".into()));
    }

    #[test]
    fn decode_gzip_in_place() {
        let dir = std::env::temp_dir().join("dextop_dl_coding_test");
        let _ = fs::create_dir_all(&dir);
        let p = dir.join("sample.txt");
        let mut enc = GzEncoder::new(Vec::new(), Compression::default());
        enc.write_all(b"hello mister download manager!").unwrap();
        fs::write(&p, enc.finish().unwrap()).unwrap();
        let n = decode_file_in_place(&p, &[Coding::Gzip]).unwrap();
        assert_eq!(n, 30);
        assert_eq!(fs::read_to_string(&p).unwrap(), "hello mister download manager!");
        let _ = fs::remove_dir_all(&dir);
    }
}
