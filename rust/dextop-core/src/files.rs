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

/// Filter by mime + name query, sort, and page. Returns the page and
/// the total number of entries after filtering (before paging).
/// `limit == 0` means "to the end".
pub fn rank_entries(
    mut entries: Vec<FileEntry>,
    mime_types: &[String],
    query: &str,
    sort: SortMode,
    offset: usize,
    limit: usize,
) -> (Vec<FileEntry>, usize) {
    let q = query.trim().to_lowercase();
    entries.retain(|e| {
        mime_matches(&e.mime, mime_types)
            && (q.is_empty() || e.name.to_lowercase().contains(&q))
    });
    let total = entries.len();
    entries.sort_by(|a, b| {
        let by_name = a
            .name
            .to_lowercase()
            .cmp(&b.name.to_lowercase())
            .then_with(|| a.modified_ms.cmp(&b.modified_ms));
        match sort {
            SortMode::Recent => b.modified_ms.cmp(&a.modified_ms).then(by_name),
            SortMode::Name => by_name,
            SortMode::SizeDesc => b.size.cmp(&a.size).then(by_name),
            SortMode::SizeAsc => a.size.cmp(&b.size).then(by_name),
        }
    });
    if offset >= total {
        return (Vec::new(), total);
    }
    let end = if limit == 0 {
        total
    } else {
        (offset + limit).min(total)
    };
    (entries[offset..end].to_vec(), total)
}

const KNOWN_EXTENSIONS: &[&str] = &[
    "jpg", "jpeg", "png", "gif", "webp", "bmp", "svg", "mp4", "webm", "mov", "mkv", "mp3",
    "wav", "ogg", "pdf", "txt", "json", "zip", "gz", "doc", "docx", "xls", "xlsx", "ppt",
    "pptx", "csv", "html", "htm", "md", "apk",
];

/// Mime type guessed from a file-name extension; falls back to
/// application/octet-stream for unknown or missing extensions.
pub fn mime_for_extension(name: &str) -> &'static str {
    let lower = name.to_ascii_lowercase();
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
        "mp4" => "video/mp4",
        "webm" => "video/webm",
        "mov" => "video/quicktime",
        "mkv" => "video/x-matroska",
        "mp3" => "audio/mpeg",
        "wav" => "audio/wav",
        "ogg" => "audio/ogg",
        "pdf" => "application/pdf",
        "txt" => "text/plain",
        "csv" => "text/csv",
        "html" | "htm" => "text/html",
        "md" => "text/markdown",
        "json" => "application/json",
        "zip" => "application/zip",
        "gz" => "application/gzip",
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
    let mut line = raw
        .lines()
        .map(|l| l.trim())
        .find(|l| !l.is_empty())
        .unwrap_or("")
        .to_string();
    if line.len() >= 2 {
        let first = line.as_bytes()[0];
        let last = line.as_bytes()[line.len() - 1];
        if (first == b'"' && last == b'"') || (first == b'\'' && last == b'\'') {
            line = line[1..line.len() - 1].trim().to_string();
        }
    }
    if let Some(rest) = line.strip_prefix("file://") {
        let rest = rest.strip_prefix("localhost/").unwrap_or(rest);
        line = if rest.starts_with('/') {
            rest.to_string()
        } else {
            format!("/{rest}")
        };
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
pub fn import_to_cache(path: &str, cache_dir: &str) -> Result<String, String> {
    let meta = std::fs::metadata(path).map_err(|e| format!("stat failed: {e}"))?;
    if !meta.is_file() {
        return Err(format!("not a file: {path}"));
    }
    let dir = std::path::Path::new(cache_dir).join("picker-imports");
    std::fs::create_dir_all(&dir).map_err(|e| format!("mkdir failed: {e}"))?;
    let name = basename(path);
    let safe_name = if name.is_empty() {
        "imported-file".to_string()
    } else {
        name
    };
    let (stem, ext) = match safe_name.rfind('.') {
        Some(i) if i > 0 => (safe_name[..i].to_string(), safe_name[i..].to_string()),
        _ => (safe_name.clone(), String::new()),
    };
    let mut dest = dir.join(&safe_name);
    let mut n = 1u32;
    while dest.exists() {
        dest = dir.join(format!("{stem}-{n}{ext}"));
        n += 1;
    }
    std::fs::copy(path, &dest).map_err(|e| format!("copy failed: {e}"))?;
    Ok(dest.to_string_lossy().into_owned())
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
}
