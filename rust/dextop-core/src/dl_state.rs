//! Versioned resume state, `If-Range` validators, 64-byte overlap check, and
//! temp-dir `StateLock` — clean-room 1:1 port of
//! `anefzaoui/misterdownloadmanager` `crates/engine/src/state.rs` (GPL-3.0).

use crate::dl_planner::SavedSegment;
use crate::sha256;
use serde::{Deserialize, Serialize};
use std::fs::{self, File, OpenOptions};
use std::io::{self, Read, Write};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU64, Ordering};
use std::time::{SystemTime, UNIX_EPOCH};

pub const STATE_VERSION: u32 = 1;
pub const OVERLAP_BYTES: u64 = 64;
const MAX_META_BYTES: u64 = 512 * 1024;
static TMP_SEQ: AtomicU64 = AtomicU64::new(0);

#[derive(Clone, Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
pub struct Validators {
    #[serde(default)]
    pub etag: String,
    #[serde(default)]
    pub last_modified: String,
}

impl Validators {
    /// Choose the best `If-Range` validator: strong ETag first, else Last-Modified.
    pub fn if_range(&self) -> Option<&str> {
        let e = self.etag.trim();
        if !e.is_empty() && !e.starts_with("W/") && !e.starts_with("w/") {
            return Some(e);
        }
        let lm = self.last_modified.trim();
        if !lm.is_empty() {
            return Some(lm);
        }
        None
    }

    /// True if validators conflict (both sides present and disagree).
    pub fn conflicts_with(&self, other: &Validators) -> bool {
        fn norm_etag(s: &str) -> &str {
            let t = s.trim();
            t.strip_prefix("W/")
                .or_else(|| t.strip_prefix("w/"))
                .unwrap_or(t)
        }
        let (a, b) = (norm_etag(&self.etag), norm_etag(&other.etag));
        if !a.is_empty() && !b.is_empty() && a != b {
            return true;
        }
        let (la, lb) = (self.last_modified.trim(), other.last_modified.trim());
        if !la.is_empty() && !lb.is_empty() && la != lb && (a.is_empty() || b.is_empty()) {
            return true;
        }
        false
    }

    pub fn is_empty(&self) -> bool {
        self.etag.trim().is_empty() && self.last_modified.trim().is_empty()
    }
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
pub struct ResumeState {
    pub version: u32,
    pub url: String,
    pub final_url: String,
    pub size: u64,
    #[serde(default)]
    pub validators: Validators,
    pub segments: Vec<SavedSegment>,
    #[serde(default)]
    pub content_type: String,
    #[serde(default)]
    pub content_encoding: String,
    #[serde(default)]
    pub expected_hash: String,
    #[serde(default)]
    pub hash_origin: String,
    #[serde(default)]
    pub sequential: bool,
}

/// Exclusive per-state lock in the OS temp folder (no `.lock` clutter beside
/// downloads). Automatically released when the process exits or crashes.
pub struct StateLock {
    _file: File,
}

fn lock_path(state_file: &Path) -> PathBuf {
    let abs = if state_file.is_absolute() {
        state_file.to_path_buf()
    } else {
        std::env::current_dir().unwrap_or_default().join(state_file)
    };
    let parent = abs
        .parent()
        .and_then(|d| d.canonicalize().ok())
        .unwrap_or_else(|| abs.parent().map(Path::to_path_buf).unwrap_or_default());
    let key = parent.join(abs.file_name().unwrap_or_default());
    let digest = crate::sha1::to_hex(&sha256::sha256(key.to_string_lossy().as_bytes()));
    std::env::temp_dir()
        .join("dextop-dl-locks")
        .join(format!("{digest}.lock"))
}

impl StateLock {
    pub fn acquire(state_file: &Path) -> io::Result<Option<StateLock>> {
        let path = lock_path(state_file);
        if let Some(dir) = path.parent() {
            fs::create_dir_all(dir)?;
        }
        let file = OpenOptions::new()
            .create(true)
            .truncate(false)
            .read(true)
            .write(true)
            .open(path)?;
        match file.try_lock() {
            Ok(()) => Ok(Some(StateLock { _file: file })),
            Err(std::fs::TryLockError::WouldBlock) => Ok(None),
            Err(std::fs::TryLockError::Error(e)) => Err(e),
        }
    }
}

fn now_ms() -> u128 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis())
        .unwrap_or(0)
}

pub fn save_state(path: &Path, state: &ResumeState, sync: bool) -> io::Result<()> {
    let json = serde_json::to_vec(state).map_err(io::Error::other)?;
    let name = path
        .file_name()
        .map(|n| n.to_string_lossy().into_owned())
        .unwrap_or_else(|| "meta".to_string());
    let seq = TMP_SEQ.fetch_add(1, Ordering::Relaxed);
    let tmp = path.with_file_name(format!("{name}.{}.{seq}.tmp", now_ms()));
    if let Some(parent) = path.parent() {
        let _ = fs::create_dir_all(parent);
    }
    let write_res = (|| -> io::Result<()> {
        let mut f = File::create(&tmp)?;
        f.write_all(&json)?;
        if sync {
            f.sync_data()?;
        }
        Ok(())
    })();
    if write_res.is_ok() && fs::rename(&tmp, path).is_ok() {
        return Ok(());
    }
    let _ = fs::remove_file(&tmp);
    write_res
}

/// Load either MDM v1 `ResumeState` or Dextop's legacy `{ finalUrl, etag, chunks }` JSON.
pub fn load_state(path: &Path) -> Option<ResumeState> {
    let meta = fs::metadata(path).ok()?;
    if meta.len() == 0 || meta.len() > MAX_META_BYTES {
        return None;
    }
    let text = fs::read_to_string(path).ok()?;
    if let Ok(state) = serde_json::from_str::<ResumeState>(&text) {
        if state.version == STATE_VERSION && !state.segments.is_empty() {
            return Some(state);
        }
    }
    // Legacy Dextop JSON fallback.
    let obj: serde_json::Value = serde_json::from_str(&text).ok()?;
    let final_url = obj.get("finalUrl")?.as_str()?.to_string();
    let etag = obj
        .get("etag")
        .and_then(|v| v.as_str())
        .unwrap_or("")
        .to_string();
    let arr = obj.get("chunks")?.as_array()?;
    let mut segs: Vec<SavedSegment> = Vec::with_capacity(arr.len());
    for c in arr {
        let start = c.get("start")?.as_i64()?;
        let end = c.get("end")?.as_i64()?;
        let current = c.get("current")?.as_i64()?;
        if start < 0 || end < start || current < start {
            return None;
        }
        segs.push(SavedSegment {
            start: start as u64,
            cursor: (current as u64).min(end as u64 + 1),
            end: end as u64 + 1,
        });
    }
    segs.sort_by_key(|s| s.start);
    let size = segs.last()?.end;
    Some(ResumeState {
        version: STATE_VERSION,
        url: final_url.clone(),
        final_url,
        size,
        validators: Validators {
            etag,
            last_modified: String::new(),
        },
        segments: segs,
        content_type: String::new(),
        content_encoding: String::new(),
        expected_hash: String::new(),
        hash_origin: String::new(),
        sequential: false,
    })
}

/// Read up to `OVERLAP_BYTES` immediately before `pos` from the `.part` file
/// for MDM-style resume overlap verification.
pub fn read_overlap_prefix(part_path: &Path, start: u64, pos: u64) -> io::Result<(u64, Vec<u8>)> {
    use std::os::unix::fs::FileExt;
    let avail = pos.saturating_sub(start).min(OVERLAP_BYTES);
    if avail == 0 {
        return Ok((pos, Vec::new()));
    }
    let from = pos - avail;
    let f = File::open(part_path)?;
    let mut buf = vec![0u8; avail as usize];
    let mut filled = 0usize;
    while filled < buf.len() {
        let n = f.read_at(&mut buf[filled..], from + filled as u64)?;
        if n == 0 {
            break;
        }
        filled += n;
    }
    buf.truncate(filled);
    Ok((from, buf))
}

/// Verify received bytes against the local overlap prefix (`Ok(true)` = safe to resume).
pub fn verify_overlap(expected: &[u8], reader: &mut impl Read) -> io::Result<bool> {
    if expected.is_empty() {
        return Ok(true);
    }
    let mut actual = vec![0u8; expected.len()];
    let mut off = 0usize;
    while off < actual.len() {
        let n = reader.read(&mut actual[off..])?;
        if n == 0 {
            return Ok(false);
        }
        off += n;
    }
    Ok(actual == expected)
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::Cursor;

    #[test]
    fn validators_if_range_and_conflict() {
        let strong = Validators {
            etag: "\"abc\"".into(),
            last_modified: "Wed, 01 Jan 2025 00:00:00 GMT".into(),
        };
        assert_eq!(strong.if_range(), Some("\"abc\""));
        let weak = Validators {
            etag: "W/\"abc\"".into(),
            last_modified: "Wed, 01 Jan 2025 00:00:00 GMT".into(),
        };
        assert_eq!(weak.if_range(), Some("Wed, 01 Jan 2025 00:00:00 GMT"));
        assert!(!strong.conflicts_with(&weak));
        let other = Validators {
            etag: "\"xyz\"".into(),
            last_modified: String::new(),
        };
        assert!(strong.conflicts_with(&other));
        assert!(!Validators::default().conflicts_with(&strong));
    }

    #[test]
    fn state_save_load_legacy_and_lock() {
        let dir = std::env::temp_dir().join(format!("dextop_dl_state_{}", now_ms()));
        fs::create_dir_all(&dir).unwrap();
        let meta = dir.join("1.meta.json");
        let st = ResumeState {
            version: STATE_VERSION,
            url: "https://a/b".into(),
            final_url: "https://a/b".into(),
            size: 1000,
            validators: Validators {
                etag: String::new(),
                last_modified: "Thu, 02 Jan 2025 00:00:00 GMT".into(),
            },
            segments: vec![SavedSegment { start: 0, cursor: 128, end: 1000 }],
            content_type: "application/octet-stream".into(),
            content_encoding: String::new(),
            expected_hash: String::new(),
            hash_origin: String::new(),
            sequential: true,
        };
        save_state(&meta, &st, true).unwrap();
        let loaded = load_state(&meta).unwrap();
        assert_eq!(loaded, st);

        // Lock contention test.
        let lock1 = StateLock::acquire(&meta).unwrap();
        assert!(lock1.is_some());
        let lock2 = StateLock::acquire(&meta).unwrap();
        assert!(lock2.is_none());
        drop(lock1);
        assert!(StateLock::acquire(&meta).unwrap().is_some());

        // Legacy fallback.
        let legacy = dir.join("legacy.meta.json");
        fs::write(
            &legacy,
            r#"{"finalUrl":"https://x/y","etag":"\"e\"","chunks":[{"index":0,"start":0,"end":99,"current":40}]}"#,
        )
        .unwrap();
        let l = load_state(&legacy).unwrap();
        assert_eq!(l.size, 100);
        assert_eq!(l.segments[0].cursor, 40);
        assert_eq!(l.validators.etag, "\"e\"");

        // Overlap check.
        let part = dir.join("a.part");
        fs::write(&part, b"0123456789abcdef").unwrap();
        let (from, prefix) = read_overlap_prefix(&part, 0, 10).unwrap();
        assert_eq!(from, 0);
        assert_eq!(prefix, b"0123456789");
        assert!(verify_overlap(&prefix, &mut Cursor::new(b"0123456789TAIL")).unwrap());
        assert!(!verify_overlap(&prefix, &mut Cursor::new(b"012345678XTAIL")).unwrap());
        let _ = fs::remove_dir_all(&dir);
    }
}
