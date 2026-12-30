//! Pure ranking/filtering for the in-app file picker's entry list.
//! Kotlin enumerates a user-granted SAF tree and ships entry metadata
//! here; this module owns mime matching, search filtering, sorting and
//! paging so the logic is unit-testable without Android APIs.

use serde::{Deserialize, Serialize};

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct FileEntry {
    pub name: String,
    pub size: i64,
    pub mime: String,
    pub modified_ms: i64,
    pub uri: String,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum SortMode {
    Recent,
    Name,
    SizeDesc,
    SizeAsc,
}

impl SortMode {
    pub fn parse(raw: &str) -> SortMode {
        match raw.trim().to_ascii_lowercase().as_str() {
            "name" => SortMode::Name,
            "size_desc" | "sizedesc" => SortMode::SizeDesc,
            "size_asc" | "sizeasc" => SortMode::SizeAsc,
            _ => SortMode::Recent,
        }
    }
}

/// Whether an entry mime satisfies the prompt's accepted-type filters.
/// Empty filters and `*/*` accept everything; an entry with unknown
/// mime only passes unfiltered.
pub fn mime_matches(mime: &str, filters: &[String]) -> bool {
    let mime_l = mime.trim().to_ascii_lowercase();
    if filters.is_empty() {
        return true;
    }
    for f in filters {
        let f_l = f.trim().to_ascii_lowercase();
        if f_l.is_empty() || f_l == "*/*" {
            return true;
        }
        if mime_l.is_empty() {
            continue;
        }
        if let Some(prefix) = f_l.strip_suffix("/*") {
            if mime_l.starts_with(prefix) && mime_l[prefix.len()..].starts_with('/') {
                return true;
            }
        } else if mime_l == f_l {
            return true;
        }
    }
    false
}

/// Effective MIME type for an entry: falls back to filename extension when
/// Android's ContentResolver returns empty or `application/octet-stream`.
pub fn effective_entry_mime(name: &str, raw_mime: &str) -> String {
    let clean = raw_mime
        .split(';')
        .next()
        .unwrap_or("")
        .trim()
        .to_ascii_lowercase();
    if clean.is_empty() || clean == "application/octet-stream" {
        let guessed = mime_for_extension(name);
        if guessed != "application/octet-stream" {
            return guessed.to_string();
        }
    }
    clean
}

/// Filter by mime + name query, sort, and page. Returns the page and
/// the total number of entries after filtering (before paging).
/// `limit == 0` means "to the end".
pub fn rank_entries(
    entries: Vec<FileEntry>,
    mime_types: &[String],
    query: &str,
    sort: SortMode,
    offset: usize,
    limit: usize,
) -> (Vec<FileEntry>, usize) {
    let q = query.trim().to_lowercase();
    // Pre-normalize mime filters once instead of O(entries * filters) lowercasing.
    let norm_filters: Vec<String> = mime_types
        .iter()
        .map(|f| f.trim().to_ascii_lowercase())
        .collect();
    // Precompute lowercase name once per surviving entry (avoids O(N log N) allocations).
    let mut keyed: Vec<(String, FileEntry)> = entries
        .into_iter()
        .filter_map(|e| {
            let eff_mime = effective_entry_mime(&e.name, &e.mime);
            if !mime_matches(&eff_mime, &norm_filters) {
                return None;
            }
            let lower_name = e.name.to_lowercase();
            if !q.is_empty() && !lower_name.contains(&q) {
                return None;
            }
            Some((lower_name, e))
        })
        .collect();
    let total = keyed.len();
    if offset >= total {
        return (Vec::new(), total);
    }
    let end = if limit == 0 {
        total
    } else {
        offset.saturating_add(limit).min(total)
    };
    let cmp_entry = |a: &(String, FileEntry), b: &(String, FileEntry)| {
        let by_name = a
            .0
            .cmp(&b.0)
            .then_with(|| a.1.modified_ms.cmp(&b.1.modified_ms));
        match sort {
            SortMode::Recent => b.1.modified_ms.cmp(&a.1.modified_ms).then(by_name),
            SortMode::Name => by_name,
            SortMode::SizeDesc => b.1.size.cmp(&a.1.size).then(by_name),
            SortMode::SizeAsc => a.1.size.cmp(&b.1.size).then(by_name),
        }
    };
    keyed.sort_unstable_by(cmp_entry);
    let page = keyed
        .into_iter()
        .skip(offset)
        .take(end - offset)
        .map(|(_, e)| e)
        .collect();
    (page, total)
}

const KNOWN_EXTENSIONS: &[&str] = &[
    "jpg", "jpeg", "png", "gif", "webp", "bmp", "svg", "heic", "heif", "avif", "ico",
    "mp4", "webm", "mov", "mkv", "m4v", "3gp", "avi",
    "mp3", "wav", "ogg", "m4a", "aac", "flac", "opus",
    "pdf", "txt", "json", "xml", "zip", "gz", "tar", "rar", "7z",
    "doc", "docx", "xls", "xlsx", "ppt", "pptx", "csv", "html", "htm", "md", "rtf", "apk",
];

/// Mime type guessed from a file-name extension; falls back to
/// application/octet-stream for unknown or missing extensions.
pub fn mime_for_extension(name: &str) -> &'static str {
    let lower = name.trim().to_ascii_lowercase();
    let ext = match lower.rfind('.') {
        Some(i) if i + 1 < lower.len() => &lower[i + 1..],
        _ => return "application/octet-stream",
    };
    match ext {
        "jpg" | "jpeg" => "image/jpeg",
        "png" => "image/png",
        "gif" => "image/gif",
        "webp" => "image/webp",
        "bmp" => "image/bmp",
        "svg" => "image/svg+xml",
        "heic" => "image/heic",
        "heif" => "image/heif",
        "avif" => "image/avif",
        "ico" => "image/x-icon",
        "mp4" | "m4v" => "video/mp4",
        "webm" => "video/webm",
        "mov" => "video/quicktime",
        "mkv" => "video/x-matroska",
        "3gp" => "video/3gpp",
        "avi" => "video/x-msvideo",
        "mp3" => "audio/mpeg",
        "wav" => "audio/wav",
        "ogg" | "opus" => "audio/ogg",
        "m4a" => "audio/mp4",
        "aac" => "audio/aac",
        "flac" => "audio/flac",
        "pdf" => "application/pdf",
        "txt" | "log" => "text/plain",
        "csv" => "text/csv",
        "html" | "htm" => "text/html",
        "xml" => "application/xml",
        "md" => "text/markdown",
        "rtf" => "application/rtf",
        "json" => "application/json",
        "zip" => "application/zip",
        "gz" => "application/gzip",
        "tar" => "application/x-tar",
        "rar" => "application/vnd.rar",
        "7z" => "application/x-7z-compressed",
        "doc" => "application/msword",
        "docx" => {
            "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
        }
        "xls" => "application/vnd.ms-excel",
        "xlsx" => "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
        "ppt" => "application/vnd.ms-powerpoint",
        "pptx" => {
            "application/vnd.openxmlformats-officedocument.presentationml.presentation"
        }
        "apk" => "application/vnd.android.package-archive",
        _ => "application/octet-stream",
    }
}

/// Default file extension for a MIME type (used when staging `content://` URIs
/// whose DisplayName lacks an extension, so sites checking extensions accept them).
pub fn extension_for_mime(mime: &str) -> &'static str {
    let clean = mime.split(';').next().unwrap_or("").trim().to_ascii_lowercase();
    match clean.as_str() {
        "image/jpeg" | "image/jpg" => "jpg",
        "image/png" => "png",
        "image/gif" => "gif",
        "image/webp" => "webp",
        "image/bmp" => "bmp",
        "image/svg+xml" => "svg",
        "image/heic" => "heic",
        "image/heif" => "heif",
        "image/avif" => "avif",
        "video/mp4" => "mp4",
        "video/webm" => "webm",
        "video/quicktime" => "mov",
        "video/x-matroska" => "mkv",
        "video/3gpp" => "3gp",
        "audio/mpeg" | "audio/mp3" => "mp3",
        "audio/wav" | "audio/x-wav" => "wav",
        "audio/ogg" => "ogg",
        "audio/mp4" | "audio/x-m4a" => "m4a",
        "audio/aac" => "aac",
        "audio/flac" => "flac",
        "application/pdf" => "pdf",
        "text/plain" => "txt",
        "text/csv" => "csv",
        "text/html" => "html",
        "text/markdown" => "md",
        "application/json" => "json",
        "application/zip" => "zip",
        "application/gzip" => "gz",
        "application/msword" => "doc",
        "application/vnd.openxmlformats-officedocument.wordprocessingml.document" => "docx",
        "application/vnd.ms-excel" => "xls",
        "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet" => "xlsx",
        "application/vnd.ms-powerpoint" => "ppt",
        "application/vnd.openxmlformats-officedocument.presentationml.presentation" => "pptx",
        "application/vnd.android.package-archive" => "apk",
        _ => "",
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct UploadPromptPlan {
    /// Normalized MIME types for internal matching/filtering.
    pub mime_types: Vec<String>,
    /// MIME types safe to pass to Android `OpenDocument` / `GetContent`.
    /// Falls back to `["*/*"]` when unknown extensions or ambiguous mixes
    /// would otherwise grey out valid files on Android/Samsung My Files.
    pub android_picker_mimes: Vec<String>,
    pub accepts_image: bool,
    pub accepts_video: bool,
    pub accepts_audio: bool,
    pub accepts_any: bool,
    pub offer_photo_picker: bool,
    pub offer_camera: bool,
    pub offer_video_capture: bool,
    pub prefer_camera: bool,
    pub is_multiple: bool,
    pub is_folder: bool,
}

/// Normalizes `<input type="file" accept="...">` tokens coming from GeckoView.
/// Unlike the old Kotlin `sanitizeMimeTypes` (which silently dropped `.jpg`,
/// `.pdf`, `.webp`, etc. and broke uploads on many sites), this converts
/// extension tokens to MIME types, strips `;charset=...` parameters, and keeps
/// an Android-safe fallback so valid files are never greyed out.
pub fn normalize_upload_mime_types(raw: &[String]) -> (Vec<String>, bool) {
    let mut out = Vec::<String>::new();
    let mut saw_unknown_ext = false;
    let mut saw_wildcard = false;

    let push_unique = |vec: &mut Vec<String>, val: String| {
        if !vec.iter().any(|x| x == &val) {
            vec.push(val);
        }
    };

    for entry in raw {
        // Some sites pass a single comma-separated string.
        for token in entry.split(',') {
            let clean = token
                .split(';')
                .next()
                .unwrap_or("")
                .trim()
                .to_ascii_lowercase();
            if clean.is_empty() {
                continue;
            }
            if clean == "*/*" || clean == "*" {
                saw_wildcard = true;
                push_unique(&mut out, "*/*".to_string());
                continue;
            }
            if clean.starts_with('.') {
                let guessed = mime_for_extension(&format!("x{clean}"));
                if guessed == "application/octet-stream" {
                    saw_unknown_ext = true;
                } else {
                    push_unique(&mut out, guessed.to_string());
                }
                continue;
            }
            if clean.contains('/') {
                let mut parts = clean.splitn(2, '/');
                let top = parts.next().unwrap_or("").trim();
                let sub = parts.next().unwrap_or("").trim();
                if !top.is_empty() && !sub.is_empty() {
                    // Normalize non-standard aliases seen on web apps.
                    let normalized = match (top, sub) {
                        ("image", "jpg") => "image/jpeg".to_string(),
                        ("application", "x-pdf") => "application/pdf".to_string(),
                        ("audio", "mp3") => "audio/mpeg".to_string(),
                        ("audio", "x-m4a") => "audio/mp4".to_string(),
                        _ => format!("{top}/{sub}"),
                    };
                    push_unique(&mut out, normalized);
                }
            } else {
                // Bare extension token without leading dot (rare).
                let guessed = mime_for_extension(&format!("x.{clean}"));
                if guessed != "application/octet-stream" {
                    push_unique(&mut out, guessed.to_string());
                } else {
                    saw_unknown_ext = true;
                }
            }
        }
    }

    if out.is_empty() || saw_wildcard {
        return (vec!["*/*".to_string()], true);
    }
    // If the site listed an unknown extension alongside known ones (e.g. ".heic,.custom"),
    // Android's picker must allow */* so the user can actually pick that file.
    (out, saw_unknown_ext)
}

/// Computes what picker options to show for a GeckoView `FilePrompt`.
/// `prompt_type`: 0 = SINGLE, 1 = MULTIPLE, 2 = FOLDER (matching GeckoView).
/// `capture`: 0 = NONE, >0 = camera/camcorder/mic requested.
pub fn classify_upload_prompt(raw_mimes: &[String], capture: i32, prompt_type: i32) -> UploadPromptPlan {
    let (mimes, needs_any_fallback) = normalize_upload_mime_types(raw_mimes);
    let accepts_any = needs_any_fallback || mimes.iter().any(|m| m == "*/*");
    let accepts_image = accepts_any || mimes.iter().any(|m| m.starts_with("image/"));
    let accepts_video = accepts_any || mimes.iter().any(|m| m.starts_with("video/"));
    let accepts_audio = accepts_any || mimes.iter().any(|m| m.starts_with("audio/"));

    // For Android OpenDocument, specific non-media mixes (e.g. image/svg+xml,
    // application/json, .md) often grey out real files in Samsung My Files
    // or Downloads providers whose MIME is octet-stream. Use */* when ambiguous
    // or when multiple non-wildcard types are mixed.
    let only_broad_media = mimes.len() == 1
        && matches!(mimes[0].as_str(), "image/*" | "video/*" | "audio/*");
    let android_picker_mimes = if accepts_any || !only_broad_media && mimes.len() > 1 {
        vec!["*/*".to_string()]
    } else if only_broad_media || mimes.len() == 1 {
        mimes.clone()
    } else {
        vec!["*/*".to_string()]
    };

    let offer_photo_picker = prompt_type != 2 && (accepts_image || accepts_video);
    let offer_camera = prompt_type != 2 && accepts_image;
    let offer_video_capture = prompt_type != 2 && accepts_video;
    let prefer_camera = capture > 0 && (accepts_image || accepts_video);

    UploadPromptPlan {
        mime_types: mimes,
        android_picker_mimes,
        accepts_image,
        accepts_video,
        accepts_audio,
        accepts_any,
        offer_photo_picker,
        offer_camera,
        offer_video_capture,
        prefer_camera,
        is_multiple: prompt_type == 1,
        is_folder: prompt_type == 2,
    }
}

fn truncate_utf8_bytes(s: &str, max_bytes: usize) -> &str {
    if s.len() <= max_bytes {
        return s;
    }
    let mut end = max_bytes;
    while end > 0 && !s.is_char_boundary(end) {
        end -= 1;
    }
    &s[..end]
}

/// Sanitizes an uploaded filename (strips directory segments, control chars,
/// and appends a matching extension from `mime` when missing).
pub fn sanitize_upload_filename(raw_name: &str, mime: &str) -> String {
    const MAX_NAME_BYTES: usize = 140;
    let base = raw_name
        .trim()
        .rsplit(['/', '\\'])
        .next()
        .unwrap_or("")
        .trim();
    let cleaned: String = base
        .chars()
        .map(|c| {
            if c.is_control() || matches!(c, ':' | '*' | '?' | '"' | '<' | '>' | '|') {
                '_'
            } else {
                c
            }
        })
        .collect();
    let mut name = cleaned.trim().trim_matches('.').to_string();
    if name.is_empty() {
        name = "upload".to_string();
    }
    if name.len() > MAX_NAME_BYTES {
        if let Some(dot) = name.rfind('.').filter(|&i| i > 0) {
            let ext = &name[dot..];
            if ext.len() > 32 {
                let trunc = truncate_utf8_bytes(&name, MAX_NAME_BYTES);
                name = if trunc.is_empty() {
                    "upload".to_string()
                } else {
                    trunc.to_string()
                };
            } else {
                let keep_bytes = MAX_NAME_BYTES.saturating_sub(ext.len()).max(1);
                let stem = truncate_utf8_bytes(&name[..dot], keep_bytes);
                let safe_stem = if stem.is_empty() { "f" } else { stem };
                name = format!("{safe_stem}{ext}");
            }
        } else {
            let trunc = truncate_utf8_bytes(&name, MAX_NAME_BYTES);
            name = if trunc.is_empty() {
                "upload".to_string()
            } else {
                trunc.to_string()
            };
        }
    }
    let has_ext = name
        .rfind('.')
        .map(|i| i > 0 && i + 1 < name.len())
        .unwrap_or(false);
    if !has_ext {
        let ext = extension_for_mime(mime);
        if !ext.is_empty() && name.len() + 1 + ext.len() <= 200 {
            name.push('.');
            name.push_str(ext);
        }
    }
    name
}

fn first_unquoted_line(raw: &str) -> Option<String> {
    let mut t = raw
        .lines()
        .map(|l| l.trim())
        .find(|l| !l.is_empty())?
        .to_string();
    if t.len() >= 2 {
        let first = t.as_bytes()[0];
        let last = t.as_bytes()[t.len() - 1];
        if (first == b'"' && last == b'"') || (first == b'\'' && last == b'\'') {
            t = t[1..t.len() - 1].trim().to_string();
        }
    }
    if t.is_empty() {
        None
    } else {
        Some(t)
    }
}

fn strip_file_uri(t: &str) -> Option<String> {
    if t.len() < 7 || !t[..7].eq_ignore_ascii_case("file://") {
        return None;
    }
    let rest = &t[7..];
    let rest = if rest.len() >= 10 && rest[..10].eq_ignore_ascii_case("localhost/") {
        &rest[9..]
    } else {
        rest
    };
    let no_query = rest.split(['?', '#']).next().unwrap_or("");
    let decoded = percent_decode_utf8(no_query);
    if decoded.starts_with('/') {
        Some(decoded)
    } else {
        Some(format!("/{decoded}"))
    }
}

/// Extracts a filesystem path from pasted text (first non-empty line, one pair
/// of surrounding quotes stripped, `file://` decoded to path). Returns `None`
/// for `content://` URIs and non-path strings.
pub fn extract_paste_path_text(raw: &str) -> Option<String> {
    let t = first_unquoted_line(raw)?;
    if t.len() >= 10 && t[..10].eq_ignore_ascii_case("content://") {
        return None;
    }
    if let Some(path) = strip_file_uri(&t) {
        return Some(path);
    }
    if t.starts_with('/') {
        Some(t)
    } else {
        None
    }
}

fn percent_decode_utf8(input: &str) -> String {
    let bytes = input.as_bytes();
    let mut out = Vec::with_capacity(bytes.len());
    let mut i = 0;
    while i < bytes.len() {
        if bytes[i] == b'%' && i + 2 < bytes.len() {
            if let (Some(hi), Some(lo)) = (hex_val(bytes[i + 1]), hex_val(bytes[i + 2])) {
                out.push((hi << 4) | lo);
                i += 3;
                continue;
            }
        }
        out.push(bytes[i]);
        i += 1;
    }
    String::from_utf8_lossy(&out).into_owned()
}

fn hex_val(b: u8) -> Option<u8> {
    match b {
        b'0'..=b'9' => Some(b - b'0'),
        b'a'..=b'f' => Some(b - b'a' + 10),
        b'A'..=b'F' => Some(b - b'A' + 10),
        _ => None,
    }
}

fn is_known_extension(ext: &str) -> bool {
    KNOWN_EXTENSIONS.contains(&ext.to_ascii_lowercase().as_str())
}

fn basename(path: &str) -> String {
    path.trim_end_matches('/')
        .rsplit('/')
        .next()
        .unwrap_or(path)
        .to_string()
}

/// Clean pasted text into path candidates: first non-empty line,
/// trimmed, one pair of surrounding quotes removed, `file://` origin
/// stripped. Returns the exact candidate plus a comma-to-dot variant
/// when the final segment's suffix after its last comma looks like a
/// known extension (covers pasted names like `contact_sheet,jpg`).
pub fn normalize_pasted_path(raw: &str) -> Vec<String> {
    let Some(mut line) = first_unquoted_line(raw) else {
        return Vec::new();
    };
    if let Some(decoded) = strip_file_uri(&line) {
        line = decoded;
    }
    if line.is_empty() {
        return Vec::new();
    }
    let mut out = vec![line.clone()];
    let seg_start = line.rfind('/').map(|i| i + 1).unwrap_or(0);
    let seg = &line[seg_start..];
    if let Some(ci) = seg.rfind(',') {
        let suffix = &seg[ci + 1..];
        if is_known_extension(suffix) {
            let mut variant = String::with_capacity(line.len());
            variant.push_str(&line[..seg_start + ci]);
            variant.push('.');
            variant.push_str(suffix);
            if variant != line {
                out.push(variant);
            }
        }
    }
    out
}

/// Stat a shared-storage path for the picker's direct-path resolution.
/// Missing paths report `errorKind` as not_found / permission / other
/// so the UI can tell the user which one happened.
pub fn stat_path(path: &str) -> serde_json::Value {
    use serde_json::json;
    match std::fs::metadata(path) {
        Ok(m) => json!({
            "exists": true,
            "isFile": m.is_file(),
            "isDir": m.is_dir(),
            "size": m.len(),
            "name": basename(path),
            "mime": mime_for_extension(path),
        }),
        Err(e) => json!({
            "exists": false,
            "isFile": false,
            "isDir": false,
            "size": 0,
            "name": basename(path),
            "mime": mime_for_extension(path),
            "errorKind": match e.kind() {
                std::io::ErrorKind::NotFound => "not_found",
                std::io::ErrorKind::PermissionDenied => "permission",
                _ => "other",
            },
        }),
    }
}

/// Copy an existing file into `<cache_dir>/picker-imports/` under a
/// deduped name and return the destination absolute path. The picker
/// then hands that app-private copy to GeckoView through the app's
/// FileProvider, which works under scoped storage for any source path
/// the app may read (all-files access).
pub const MAX_STAGE_BYTES: u64 = 250 * 1024 * 1024;
pub const STAGE_MAX_AGE_MS: u64 = 24 * 60 * 60 * 1000;

/// Deletes staged upload cache files older than `max_age_ms`, then evicts
/// oldest files until total size is <= `max_bytes`. Returns removed file count.
pub fn cleanup_cache(dir_path: &str, max_age_ms: u64, max_bytes: u64) -> usize {
    use std::time::{SystemTime, UNIX_EPOCH};
    let dir = std::path::Path::new(dir_path);
    let Ok(rd) = std::fs::read_dir(dir) else {
        return 0;
    };
    let now_ms = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as u64)
        .unwrap_or(0);
    let cutoff_ms = now_ms.saturating_sub(max_age_ms);
    let mut removed = 0usize;
    let mut remaining: Vec<(std::path::PathBuf, u64, u64)> = Vec::new();
    let mut total_bytes = 0u64;
    for entry in rd.flatten() {
        let path = entry.path();
        let Ok(meta) = std::fs::metadata(&path) else {
            continue;
        };
        if !meta.is_file() {
            continue;
        }
        let mtime_ms = meta
            .modified()
            .ok()
            .and_then(|t| t.duration_since(UNIX_EPOCH).ok())
            .map(|d| d.as_millis() as u64)
            .unwrap_or(now_ms);
        let len = meta.len();
        if mtime_ms < cutoff_ms {
            if std::fs::remove_file(&path).is_ok() {
                removed += 1;
            }
        } else {
            total_bytes = total_bytes.saturating_add(len);
            remaining.push((path, mtime_ms, len));
        }
    }
    if total_bytes > max_bytes {
        remaining.sort_unstable_by_key(|(_, mtime, _)| *mtime);
        for (path, _, len) in remaining {
            if total_bytes <= max_bytes {
                break;
            }
            if std::fs::remove_file(&path).is_ok() {
                total_bytes = total_bytes.saturating_sub(len);
                removed += 1;
            }
        }
    }
    removed
}

/// Returns a collision-free path inside `dir_path` using `stem-N.ext` suffixes.
pub fn unique_dest_path(dir_path: &str, safe_name: &str) -> String {
    let dir = std::path::Path::new(dir_path);
    let base_name = if safe_name.is_empty() {
        "imported-file"
    } else {
        safe_name
    };
    let (stem, ext) = match base_name.rfind('.') {
        Some(i) if i > 0 => (&base_name[..i], &base_name[i..]),
        _ => (base_name, ""),
    };
    let mut dest = dir.join(base_name);
    let mut n = 1u32;
    while dest.exists() {
        dest = dir.join(format!("{stem}-{n}{ext}"));
        n = match n.checked_add(1) {
            Some(next) => next,
            None => break,
        };
    }
    dest.to_string_lossy().into_owned()
}

pub fn import_to_cache(path: &str, cache_dir: &str) -> Result<String, String> {
    use std::io::{Read, Write};
    let meta = std::fs::metadata(path).map_err(|e| format!("stat failed: {e}"))?;
    if !meta.is_file() {
        return Err(format!("not a file: {path}"));
    }
    if meta.len() > MAX_STAGE_BYTES {
        return Err(format!("file exceeds {MAX_STAGE_BYTES} byte limit"));
    }
    let dir = std::path::Path::new(cache_dir).join("picker-imports");
    std::fs::create_dir_all(&dir).map_err(|e| format!("mkdir failed: {e}"))?;
    let dir_s = dir.to_string_lossy();
    let _ = cleanup_cache(&dir_s, STAGE_MAX_AGE_MS, MAX_STAGE_BYTES);
    let safe_name = sanitize_upload_filename(&basename(path), "");
    let (dest, mut dst_file) = {
        let mut chosen = None;
        for _ in 0..64 {
            let candidate = unique_dest_path(&dir_s, &safe_name);
            match std::fs::OpenOptions::new()
                .write(true)
                .create_new(true)
                .open(&candidate)
            {
                Ok(f) => {
                    chosen = Some((candidate, f));
                    break;
                }
                Err(e) if e.kind() == std::io::ErrorKind::AlreadyExists => continue,
                Err(e) => return Err(format!("create dest failed: {e}")),
            }
        }
        chosen.ok_or_else(|| "could not allocate unique cache file".to_string())?
    };
    let src_file = match std::fs::File::open(path) {
        Ok(f) => f,
        Err(e) => {
            let _ = std::fs::remove_file(&dest);
            return Err(format!("open failed: {e}"));
        }
    };
    let mut limited = src_file.take(MAX_STAGE_BYTES.saturating_add(1));
    let mut buf = [0u8; 64 * 1024];
    let mut copied: u64 = 0;
    loop {
        match limited.read(&mut buf) {
            Ok(0) => break,
            Ok(n) => {
                copied = copied.saturating_add(n as u64);
                if copied > MAX_STAGE_BYTES {
                    drop(dst_file);
                    let _ = std::fs::remove_file(&dest);
                    return Err(format!("file exceeds {MAX_STAGE_BYTES} byte limit"));
                }
                if let Err(e) = dst_file.write_all(&buf[..n]) {
                    drop(dst_file);
                    let _ = std::fs::remove_file(&dest);
                    return Err(format!("copy failed: {e}"));
                }
            }
            Err(e) if e.kind() == std::io::ErrorKind::Interrupted => continue,
            Err(e) => {
                drop(dst_file);
                let _ = std::fs::remove_file(&dest);
                return Err(format!("copy failed: {e}"));
            }
        }
    }
    Ok(dest)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn entry(name: &str, size: i64, mime: &str, modified_ms: i64) -> FileEntry {
        FileEntry {
            name: name.to_string(),
            size,
            mime: mime.to_string(),
            modified_ms,
            uri: format!("content://tree/{name}"),
        }
    }

    #[test]
    fn mime_filter_wildcard_and_exact() {
        assert!(mime_matches("image/png", &["image/*".to_string()]));
        assert!(mime_matches("IMAGE/PNG", &["image/*".to_string()]));
        assert!(!mime_matches("text/plain", &["image/*".to_string()]));
        assert!(mime_matches("application/pdf", &["application/pdf".to_string()]));
        assert!(mime_matches("anything/at-all", &["*/*".to_string()]));
        assert!(mime_matches("", &[]));
        assert!(!mime_matches("", &["image/*".to_string()]));
    }

    #[test]
    fn query_sort_and_paging() {
        let entries = vec![
            entry("Beta.jpg", 300, "image/jpeg", 10),
            entry("alpha.png", 100, "image/png", 30),
            entry("notes.txt", 200, "text/plain", 20),
            entry("Alpha2.jpg", 400, "image/jpeg", 40),
        ];
        let (page, total) = rank_entries(
            entries.clone(),
            &["image/*".to_string()],
            "alpha",
            SortMode::Recent,
            0,
            50,
        );
        assert_eq!(total, 2);
        let names: Vec<&str> = page.iter().map(|e| e.name.as_str()).collect();
        assert_eq!(names, vec!["Alpha2.jpg", "alpha.png"]);

        let (page, total) = rank_entries(entries.clone(), &[], "", SortMode::SizeAsc, 1, 2);
        assert_eq!(total, 4);
        let names: Vec<&str> = page.iter().map(|e| e.name.as_str()).collect();
        assert_eq!(names, vec!["notes.txt", "Beta.jpg"]);

        let (page, total) = rank_entries(entries, &[], "", SortMode::Name, 99, 50);
        assert_eq!(total, 4);
        assert!(page.is_empty());

        assert_eq!(SortMode::parse("name"), SortMode::Name);
        assert_eq!(SortMode::parse("SIZE_DESC"), SortMode::SizeDesc);
        assert_eq!(SortMode::parse("whatever"), SortMode::Recent);
    }

    #[test]
    fn normalize_pasted_path_variants() {
        assert_eq!(
            normalize_pasted_path("/storage/emulated/0/a/b.jpg"),
            vec!["/storage/emulated/0/a/b.jpg"]
        );
        assert_eq!(
            normalize_pasted_path("  \"file:///storage/emulated/0/a/b.jpg\"\n"),
            vec!["/storage/emulated/0/a/b.jpg"]
        );
        assert_eq!(
            normalize_pasted_path("file://localhost/storage/emulated/0/a.png"),
            vec!["/storage/emulated/0/a.png"]
        );
        assert_eq!(
            normalize_pasted_path("/storage/emulated/0/out/contact_sheet,jpg"),
            vec![
                "/storage/emulated/0/out/contact_sheet,jpg",
                "/storage/emulated/0/out/contact_sheet.jpg",
            ]
        );
        // Suffix after the comma is not a known extension: no variant.
        assert_eq!(normalize_pasted_path("/x/a,b"), vec!["/x/a,b"]);
        // Only the first non-empty line is used.
        assert_eq!(
            normalize_pasted_path("\n'/x/a.png'\nignored"),
            vec!["/x/a.png"]
        );
        assert!(normalize_pasted_path("   \n\t").is_empty());
        assert_eq!(mime_for_extension("Photo.JPEG"), "image/jpeg");
        assert_eq!(mime_for_extension("noext"), "application/octet-stream");
        assert_eq!(mime_for_extension("a.bin"), "application/octet-stream");
    }

    fn temp_root(tag: &str) -> std::path::PathBuf {
        let root = std::env::temp_dir().join(format!(
            "dextop-files-test-{}-{tag}",
            std::process::id()
        ));
        let _ = std::fs::remove_dir_all(&root);
        std::fs::create_dir_all(&root).unwrap();
        root
    }

    #[test]
    fn stat_and_import_round_trip() {
        let root = temp_root("stat-import");
        let src = root.join("photo,jpg");
        std::fs::write(&src, b"fake-jpeg-bytes").unwrap();
        let src_s = src.to_str().unwrap();

        let st = stat_path(src_s);
        assert_eq!(st["exists"], true);
        assert_eq!(st["isFile"], true);
        assert_eq!(st["size"], 15);
        assert_eq!(st["name"], "photo,jpg");
        assert_eq!(st["mime"], "application/octet-stream");

        let root_s = root.to_str().unwrap();
        let dest = import_to_cache(src_s, root_s).unwrap();
        assert_eq!(std::fs::read(&dest).unwrap(), b"fake-jpeg-bytes");
        assert!(dest.ends_with("photo,jpg"));
        assert!(dest.contains("picker-imports"));

        // A second import of the same name dedupes instead of clobbering.
        let dest2 = import_to_cache(src_s, root_s).unwrap();
        assert_ne!(dest, dest2);
        assert_eq!(std::fs::read(&dest2).unwrap(), b"fake-jpeg-bytes");

        // Directories stat as dirs and refuse to import.
        let dst = stat_path(root_s);
        assert_eq!(dst["isDir"], true);
        assert_eq!(dst["isFile"], false);
        assert!(import_to_cache(root_s, root_s).is_err());

        // Missing paths report not_found.
        let missing = stat_path("/definitely/not/here.bin");
        assert_eq!(missing["exists"], false);
        assert_eq!(missing["errorKind"], "not_found");

        let _ = std::fs::remove_dir_all(&root);
    }

    #[test]
    fn upload_mime_normalization_handles_extensions_and_aliases() {
        let (m, fb) = normalize_upload_mime_types(&[
            ".jpg".to_string(),
            ".png".to_string(),
            "image/jpeg;charset=utf-8".to_string(),
            "image/jpg".to_string(),
        ]);
        assert!(!fb);
        assert_eq!(m, vec!["image/jpeg", "image/png"]);

        let (m2, fb2) = normalize_upload_mime_types(&[".pdf".to_string(), ".unknownxyz".to_string()]);
        assert!(fb2);
        assert_eq!(m2, vec!["application/pdf"]);

        let plan = classify_upload_prompt(&["image/png".to_string(), ".webp".to_string()], 1, 1);
        assert!(plan.offer_photo_picker);
        assert!(plan.offer_camera);
        assert!(plan.prefer_camera);
        assert!(plan.is_multiple);
        assert_eq!(plan.android_picker_mimes, vec!["*/*"]);

        let single_img = classify_upload_prompt(&["image/*".to_string()], 0, 0);
        assert_eq!(single_img.android_picker_mimes, vec!["image/*"]);
        assert!(single_img.offer_photo_picker);
        assert!(!single_img.prefer_camera);
    }

    #[test]
    fn sanitize_filename_and_extension_fallback() {
        assert_eq!(sanitize_upload_filename("../evil/photo:1.jpg", "image/jpeg"), "photo_1.jpg");
        assert_eq!(sanitize_upload_filename("image_123", "image/webp"), "image_123.webp");
        assert_eq!(sanitize_upload_filename("", "video/mp4"), "upload.mp4");
        assert_eq!(effective_entry_mime("pic.HEIC", "application/octet-stream"), "image/heic");
        assert_eq!(
            extract_paste_path_text("  \"file:///storage/emulated/0/My%20File.png\"\n"),
            Some("/storage/emulated/0/My File.png".to_string())
        );
        assert_eq!(extract_paste_path_text("content://media/picker/1"), None);
    }

    #[test]
    fn classify_upload_prompt_maps_folder_and_multiple() {
        let folder = classify_upload_prompt(&["*/*".to_string()], 0, 2);
        assert!(!folder.offer_photo_picker);
        assert!(!folder.offer_camera);
        assert!(!folder.offer_video_capture);
        assert!(!folder.is_multiple);

        let multi = classify_upload_prompt(&["image/*".to_string()], 0, 1);
        assert!(multi.offer_photo_picker);
        assert!(multi.offer_camera);
        assert!(multi.is_multiple);
    }

    #[test]
    fn cleanup_cache_and_unique_dest() {
        let root = temp_root("cleanup-lru");
        let f1 = root.join("a.bin");
        let f2 = root.join("b.bin");
        let f3 = root.join("c.bin");
        std::fs::write(&f1, vec![0u8; 60]).unwrap();
        std::thread::sleep(std::time::Duration::from_millis(20));
        std::fs::write(&f2, vec![1u8; 60]).unwrap();
        std::thread::sleep(std::time::Duration::from_millis(20));
        std::fs::write(&f3, vec![2u8; 60]).unwrap();

        let root_s = root.to_str().unwrap();
        let removed = cleanup_cache(root_s, 3_600_000, 120);
        assert_eq!(removed, 1);
        assert!(!f1.exists());
        assert!(f2.exists() && f3.exists());

        let u1 = unique_dest_path(root_s, "b.bin");
        assert!(u1.ends_with("b-1.bin"));
        let _ = std::fs::remove_dir_all(&root);
    }

    #[test]
    fn paste_uri_normalization_and_utf8_filename_cap() {
        assert_eq!(
            normalize_pasted_path("FILE://LOCALHOST/storage/My%20Doc.pdf?dl=1#top"),
            vec!["/storage/My Doc.pdf"]
        );
        assert_eq!(
            extract_paste_path_text("FILE:///tmp/a%20b.txt?x=1#y"),
            Some("/tmp/a b.txt".to_string())
        );
        let emoji_name = format!("{}.png", "😀".repeat(60));
        let san = sanitize_upload_filename(&emoji_name, "image/png");
        assert!(san.len() <= 140);
        assert!(san.ends_with(".png"));
        let long_ext = format!("file.{}", "x".repeat(200));
        let san_ext = sanitize_upload_filename(&long_ext, "");
        assert!(san_ext.len() <= 140);
    }

    #[test]
    fn import_to_cache_rejects_oversize_file() {
        let root = temp_root("import-cap");
        let big = root.join("huge.bin");
        let f = std::fs::File::create(&big).unwrap();
        f.set_len(MAX_STAGE_BYTES + 1).unwrap();
        drop(f);
        assert!(import_to_cache(big.to_str().unwrap(), root.to_str().unwrap()).is_err());
        let _ = std::fs::remove_dir_all(&root);
    }
}
