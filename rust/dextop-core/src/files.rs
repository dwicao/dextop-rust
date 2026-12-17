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
}
