//! Smart file naming and magic-byte sniffing — clean-room 1:1 port of
//! `anefzaoui/misterdownloadmanager` `crates/engine/src/naming.rs` (GPL-3.0).
//!
//! Never assigns executable extensions from Content-Type or magic bytes.

use crate::download_planner::{extract_content_disposition_filename, sanitize_filename};

/// Safe MIME-to-extension map (media, images, documents, archives only).
fn ext_from_mime(mime: &str) -> Option<&'static str> {
    let ct = mime
        .split(';')
        .next()
        .unwrap_or("")
        .trim()
        .to_ascii_lowercase();
    match ct.as_str() {
        "video/mp4" => Some("mp4"),
        "video/webm" => Some("webm"),
        "video/x-matroska" => Some("mkv"),
        "video/quicktime" => Some("mov"),
        "audio/mpeg" => Some("mp3"),
        "audio/flac" => Some("flac"),
        "audio/ogg" => Some("ogg"),
        "audio/wav" | "audio/x-wav" => Some("wav"),
        "audio/mp4" => Some("m4a"),
        "audio/opus" => Some("opus"),
        "image/png" => Some("png"),
        "image/jpeg" => Some("jpg"),
        "image/gif" => Some("gif"),
        "image/webp" => Some("webp"),
        "image/bmp" => Some("bmp"),
        "image/avif" => Some("avif"),
        "image/svg+xml" => Some("svg"),
        "application/pdf" => Some("pdf"),
        "application/zip" => Some("zip"),
        "application/gzip" | "application/x-gzip" => Some("gz"),
        "application/x-tar" => Some("tar"),
        "application/x-7z-compressed" => Some("7z"),
        "application/vnd.rar" | "application/x-rar-compressed" => Some("rar"),
        "application/x-xz" => Some("xz"),
        "application/zstd" => Some("zst"),
        "text/plain" => Some("txt"),
        "text/csv" => Some("csv"),
        "application/json" => Some("json"),
        _ => None,
    }
}

/// Safe magic-byte sniffer (never returns executable extensions like `.exe`/`.apk`/`.sh`).
pub fn sniff(bytes: &[u8]) -> Option<&'static str> {
    if bytes.len() >= 8 && &bytes[..8] == b"\x89PNG\r\n\x1a\n" {
        return Some("png");
    }
    if bytes.len() >= 3 && &bytes[..3] == b"\xff\xd8\xff" {
        return Some("jpg");
    }
    if bytes.len() >= 6 && (&bytes[..6] == b"GIF87a" || &bytes[..6] == b"GIF89a") {
        return Some("gif");
    }
    if bytes.len() >= 12 && &bytes[..4] == b"RIFF" && &bytes[8..12] == b"WEBP" {
        return Some("webp");
    }
    if bytes.len() >= 12 && &bytes[..4] == b"RIFF" && &bytes[8..12] == b"WAVE" {
        return Some("wav");
    }
    if bytes.len() >= 5 && &bytes[..5] == b"%PDF-" {
        return Some("pdf");
    }
    if bytes.len() >= 4 && (&bytes[..4] == b"PK\x03\x04" || &bytes[..4] == b"PK\x05\x06") {
        return Some("zip");
    }
    if bytes.len() >= 2 && &bytes[..2] == b"\x1f\x8b" {
        return Some("gz");
    }
    if bytes.len() >= 6 && &bytes[..6] == b"7z\xbc\xaf\x27\x1c" {
        return Some("7z");
    }
    if bytes.len() >= 7 && &bytes[..7] == b"Rar!\x1a\x07\x00" {
        return Some("rar");
    }
    if bytes.len() >= 6 && &bytes[..6] == b"\xfd7zXZ\x00" {
        return Some("xz");
    }
    if bytes.len() >= 4 && &bytes[..4] == b"\x28\xb5\x2f\xfd" {
        return Some("zst");
    }
    if bytes.len() >= 12 && &bytes[4..8] == b"ftyp" {
        let brand = &bytes[8..12];
        if brand == b"M4A " || brand == b"M4B " {
            return Some("m4a");
        }
        if brand == b"qt  " {
            return Some("mov");
        }
        return Some("mp4");
    }
    if bytes.len() >= 4 && &bytes[..4] == b"\x1a\x45\xdf\xa3" {
        return Some("mkv");
    }
    if bytes.len() >= 4 && &bytes[..4] == b"fLaC" {
        return Some("flac");
    }
    if bytes.len() >= 4 && &bytes[..4] == b"OggS" {
        return Some("ogg");
    }
    if bytes.len() >= 3 && &bytes[..3] == b"ID3" {
        return Some("mp3");
    }
    if bytes.len() >= 2 && &bytes[..2] == b"BM" {
        return Some("bmp");
    }
    None
}

fn is_script_or_generic_ext(ext: &str) -> bool {
    matches!(
        ext.to_ascii_lowercase().as_str(),
        "" | "php" | "asp" | "aspx" | "cgi" | "jsp" | "do" | "action" | "html" | "htm" | "bin"
    )
}

/// True when a URL-derived filename is meaningless (`videoplayback`, pure ID,
/// long hex hash, or server script name).
pub fn means_nothing(name: &str) -> bool {
    let base = match name.rsplit_once('.') {
        Some((stem, ext)) if !is_script_or_generic_ext(ext) => stem,
        Some((stem, _)) => stem,
        None => name,
    }
    .trim()
    .to_ascii_lowercase();
    if base.is_empty()
        || matches!(
            base.as_str(),
            "download" | "file" | "index" | "stream" | "videoplayback" | "get" | "dl" | "media"
        )
    {
        return true;
    }
    if base.bytes().all(|b| b.is_ascii_digit()) {
        return true;
    }
    if base.len() >= 24 && base.bytes().all(|b| b.is_ascii_hexdigit()) {
        return true;
    }
    false
}

fn extract_url_name(url: &str) -> Option<String> {
    let no_frag = url.split('#').next().unwrap_or(url);
    let (path, query) = match no_frag.split_once('?') {
        Some((p, q)) => (p, q),
        None => (no_frag, ""),
    };
    for pair in query.split('&') {
        if let Some((k, v)) = pair.split_once('=') {
            if matches!(k.to_ascii_lowercase().as_str(), "file" | "filename" | "name") && !v.is_empty() {
                return Some(v.replace("%20", " "));
            }
        }
    }
    let after_scheme = path.split_once("://").map(|(_, r)| r).unwrap_or(path);
    let path_only = after_scheme.split_once('/').map(|(_, r)| r).unwrap_or("");
    let last = path_only.rsplit('/').next().unwrap_or("").trim();
    if last.is_empty() {
        None
    } else {
        Some(last.replace("%20", " "))
    }
}

/// MDM `answer_name` priority:
/// 1. `Content-Disposition` filename (always wins)
/// 2. URL query `file=` or last path segment
/// 3. `page_title` if URL name `means_nothing()`
/// 4. Safe MIME or magic-byte extension appended when missing or script ext.
pub fn answer_name(
    url: &str,
    content_disposition: Option<&str>,
    content_type: Option<&str>,
    first_bytes: &[u8],
    page_title: Option<&str>,
) -> String {
    if let Some(cd_name) = extract_content_disposition_filename(content_disposition) {
        return sanitize_filename(&cd_name);
    }
    let safe_ext = content_type
        .and_then(ext_from_mime)
        .or_else(|| sniff(first_bytes));
    let mut candidate = extract_url_name(url).unwrap_or_default();
    if (candidate.is_empty() || means_nothing(&candidate))
        && page_title.is_some_and(|t| !t.trim().is_empty())
    {
        candidate = page_title.unwrap().trim().to_string();
    }
    if candidate.is_empty() {
        candidate = "download".to_string();
    }
    let (stem, ext) = match candidate.rsplit_once('.') {
        Some((s, e)) if e.len() <= 6 && e.bytes().all(|b| b.is_ascii_alphanumeric()) => (s, e),
        _ => (candidate.as_str(), ""),
    };
    let final_name = if is_script_or_generic_ext(ext) {
        if let Some(e) = safe_ext {
            format!("{stem}.{e}")
        } else {
            candidate
        }
    } else {
        candidate
    };
    sanitize_filename(&final_name)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn priority_and_magic_sniffing() {
        assert_eq!(
            answer_name(
                "https://cdn.example/videoplayback?id=123",
                None,
                Some("video/mp4"),
                &[],
                Some("Cool Trailer"),
            ),
            "Cool Trailer.mp4"
        );
        assert_eq!(
            answer_name(
                "https://cdn.example/get.php?id=9",
                Some("attachment; filename=\"real.zip\""),
                Some("text/html"),
                b"\x89PNG\r\n\x1a\n",
                Some("Ignored"),
            ),
            "real.zip"
        );
        assert_eq!(sniff(b"\x89PNG\r\n\x1a\n\x00"), Some("png"));
        assert_eq!(sniff(b"\x7fELF\x02\x01\x01\x00"), None);
        assert!(means_nothing("videoplayback"));
        assert!(means_nothing("0123456789abcdef0123456789abcdef"));
        assert!(!means_nothing("ubuntu-24.04.iso"));
    }
}
