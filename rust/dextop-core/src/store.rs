//! File-backed document store owned by the Rust core.
//!
//! Kotlin hands the app files directory to `store.init` once at startup;
//! from then on preference documents and text blobs (filter-list caches,
//! startup properties) live as flat files under `<dir>/dextop-store/` and
//! are written atomically (tmp file + rename), replacing the previous
//! `SharedPreferences` XML files and hand-rolled `File` cache writes.
//! Names are restricted to a flat `[A-Za-z0-9._-]` namespace so a hostile
//! or buggy caller can never escape the store directory.

use serde_json::{json, Value};
use std::io::BufWriter;
use std::path::PathBuf;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::Mutex;

/// Safety cap for whole-file reads into memory (prevents corrupt/huge files from spiking RSS).
pub const DEFAULT_MAX_READ_BYTES: u64 = 32 * 1024 * 1024;
/// Unified cap for JSON document reads/writes across Kotlin and Rust JNI.
pub const MAX_DOC_BYTES: u64 = 16 * 1024 * 1024;

static ROOT: Mutex<Option<PathBuf>> = Mutex::new(None);
static TMP_SEQ: AtomicU64 = AtomicU64::new(0);

pub fn init(dir: &str) -> bool {
    let root = PathBuf::from(dir).join("dextop-store");
    if std::fs::create_dir_all(&root).is_err() {
        return false;
    }
    match ROOT.lock() {
        Ok(mut g) => {
            *g = Some(root);
            true
        }
        Err(_) => false,
    }
}

pub fn initialized() -> bool {
    matches!(ROOT.lock(), Ok(g) if g.is_some())
}

fn resolve(name: &str) -> Result<PathBuf, String> {
    if name.is_empty()
        || name.len() > 200
        || name.contains("..")
        || !name
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || b == b'.' || b == b'_' || b == b'-')
    {
        return Err(format!("invalid store name: {name}"));
    }
    let root = ROOT
        .lock()
        .map_err(|_| "store lock poisoned".to_string())?
        .clone()
        .ok_or_else(|| "store not initialized".to_string())?;
    Ok(root.join(name))
}

fn tmp_path_for(path: &PathBuf) -> PathBuf {
    let seq = TMP_SEQ.fetch_add(1, Ordering::Relaxed);
    let pid = std::process::id();
    let name = path.file_name().and_then(|s| s.to_str()).unwrap_or("doc");
    path.with_file_name(format!("{name}.tmp.{pid}.{seq}"))
}

fn atomic_write(path: &PathBuf, bytes: &[u8]) -> bool {
    use std::io::Write;
    let tmp = tmp_path_for(path);
    let write_res = std::fs::File::create(&tmp).and_then(|mut f| {
        f.write_all(bytes)?;
        f.sync_all()
    });
    if write_res.is_err() {
        let _ = std::fs::remove_file(&tmp);
        return false;
    }
    if std::fs::rename(&tmp, path).is_err() {
        let _ = std::fs::remove_file(&tmp);
        return false;
    }
    true
}

fn read_capped(path: &PathBuf, max_bytes: u64) -> Option<Vec<u8>> {
    use std::io::Read;
    let f = std::fs::File::open(path).ok()?;
    let meta = f.metadata().ok()?;
    if !meta.is_file() || meta.len() > max_bytes {
        return None;
    }
    let mut buf = Vec::with_capacity(meta.len().min(max_bytes) as usize);
    f.take(max_bytes.saturating_add(1)).read_to_end(&mut buf).ok()?;
    if (buf.len() as u64) > max_bytes {
        return None;
    }
    Some(buf)
}

struct CappedWriter<W: std::io::Write> {
    inner: W,
    written: u64,
    limit: u64,
}

impl<W: std::io::Write> std::io::Write for CappedWriter<W> {
    fn write(&mut self, buf: &[u8]) -> std::io::Result<usize> {
        let next = self.written.saturating_add(buf.len() as u64);
        if next > self.limit {
            return Err(std::io::Error::new(
                std::io::ErrorKind::InvalidData,
                "write exceeds limit",
            ));
        }
        let n = self.inner.write(buf)?;
        self.written = self.written.saturating_add(n as u64);
        Ok(n)
    }
    fn flush(&mut self) -> std::io::Result<()> {
        self.inner.flush()
    }
}

pub fn doc_write(name: &str, value: &Value) -> Result<bool, String> {
    use std::io::Write;
    let path = resolve(name)?;
    let tmp = tmp_path_for(&path);
    let write_res = std::fs::File::create(&tmp).and_then(|file| {
        let mut writer = CappedWriter {
            inner: BufWriter::new(file),
            written: 0,
            limit: MAX_DOC_BYTES,
        };
        serde_json::to_writer(&mut writer, value)
            .map_err(|e| std::io::Error::new(std::io::ErrorKind::InvalidData, e))?;
        writer.flush()?;
        let inner = writer.inner.into_inner().map_err(|e| e.into_error())?;
        inner.sync_all()
    });
    if write_res.is_err() {
        let _ = std::fs::remove_file(&tmp);
        return Ok(false);
    }
    if std::fs::rename(&tmp, &path).is_err() {
        let _ = std::fs::remove_file(&tmp);
        return Ok(false);
    }
    Ok(true)
}

pub fn doc_read(name: &str) -> Result<Option<Value>, String> {
    let path = resolve(name)?;
    Ok(read_capped(&path, MAX_DOC_BYTES).and_then(|bytes| serde_json::from_slice(&bytes).ok()))
}

pub fn text_write(name: &str, text: &str) -> Result<bool, String> {
    let path = resolve(name)?;
    if (text.len() as u64) > DEFAULT_MAX_READ_BYTES {
        return Ok(false);
    }
    Ok(atomic_write(&path, text.as_bytes()))
}

pub fn bytes_write(name: &str, bytes: &[u8]) -> Result<bool, String> {
    let path = resolve(name)?;
    if (bytes.len() as u64) > DEFAULT_MAX_READ_BYTES {
        return Ok(false);
    }
    Ok(atomic_write(&path, bytes))
}

pub fn bytes_read(name: &str) -> Result<Option<Vec<u8>>, String> {
    let path = resolve(name)?;
    Ok(read_capped(&path, DEFAULT_MAX_READ_BYTES))
}

pub fn bytes_read_capped(name: &str, max_bytes: u64) -> Result<Option<Vec<u8>>, String> {
    let path = resolve(name)?;
    Ok(read_capped(&path, max_bytes))
}

pub fn text_read(name: &str) -> Result<Option<String>, String> {
    let path = resolve(name)?;
    Ok(read_capped(&path, DEFAULT_MAX_READ_BYTES)
        .and_then(|bytes| String::from_utf8(bytes).ok()))
}

/// Lists entry names inside the store whose filename starts with `prefix`.
pub fn list_prefix(prefix: &str) -> Result<Vec<String>, String> {
    let root = ROOT
        .lock()
        .map_err(|_| "store lock poisoned".to_string())?
        .clone()
        .ok_or_else(|| "store not initialized".to_string())?;
    let mut names = Vec::new();
    if let Ok(entries) = std::fs::read_dir(&root) {
        for entry in entries.flatten() {
            if let Some(name) = entry.file_name().to_str() {
                if name.starts_with(prefix) {
                    names.push(name.to_string());
                }
            }
        }
    }
    Ok(names)
}

/// (size bytes, mtime epoch millis); None when the entry does not exist.
pub fn stat(name: &str) -> Result<Option<(u64, u64)>, String> {
    let path = resolve(name)?;
    let meta = match std::fs::metadata(&path) {
        Ok(m) => m,
        Err(_) => return Ok(None),
    };
    let mtime_ms = meta
        .modified()
        .ok()
        .and_then(|t| t.duration_since(std::time::UNIX_EPOCH).ok())
        .map(|d| d.as_millis() as u64)
        .unwrap_or(0);
    Ok(Some((meta.len(), mtime_ms)))
}

pub fn delete(name: &str) -> Result<bool, String> {
    let path = resolve(name)?;
    Ok(std::fs::remove_file(&path).is_ok())
}

/// Copies `from_path` into the store under `name` when `name` is absent
/// (one-time legacy migration). Returns true when the entry now exists.
pub fn import_file(name: &str, from_path: &str) -> Result<bool, String> {
    use std::io::{Read, Write};
    let dest = resolve(name)?;
    if dest.exists() {
        return Ok(true);
    }
    let meta = match std::fs::metadata(from_path) {
        Ok(m) if m.is_file() && m.len() <= DEFAULT_MAX_READ_BYTES => m,
        _ => return Ok(false),
    };
    let _ = meta;
    let tmp = tmp_path_for(&dest);
    let copy_res = std::fs::File::open(from_path).and_then(|src| {
        let file = std::fs::File::create(&tmp)?;
        let mut writer = CappedWriter {
            inner: BufWriter::new(file),
            written: 0,
            limit: DEFAULT_MAX_READ_BYTES,
        };
        let mut limited = src.take(DEFAULT_MAX_READ_BYTES.saturating_add(1));
        std::io::copy(&mut limited, &mut writer)?;
        writer.flush()?;
        let inner = writer.inner.into_inner().map_err(|e| e.into_error())?;
        inner.sync_all()
    });
    if copy_res.is_err() || std::fs::rename(&tmp, &dest).is_err() {
        let _ = std::fs::remove_file(&tmp);
        return Ok(false);
    }
    Ok(true)
}

pub fn stat_json(name: &str) -> Result<Value, String> {
    match stat(name)? {
        Some((size, mtime_ms)) => Ok(json!({"size": size, "mtimeMs": mtime_ms})),
        None => Ok(json!({"size": -1, "mtimeMs": -1})),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    #[test]
    fn store_round_trip_and_guards() {
        let seq = TMP_SEQ.fetch_add(1, Ordering::Relaxed);
        let dir = std::env::temp_dir().join(format!(
            "dextop-store-mod-test-{}-{seq}",
            std::process::id()
        ));
        let dir_s = dir.to_string_lossy().to_string();
        assert!(init(&dir_s));
        assert!(initialized());

        assert!(doc_write("prefs_test.json", &json!({"a": 1, "b": "x"})).unwrap());
        assert_eq!(
            doc_read("prefs_test.json").unwrap(),
            Some(json!({"a": 1, "b": "x"}))
        );
        assert_eq!(doc_read("missing.json").unwrap(), None);

        // Pre-write cap aborts immediately before writing full oversize tmp file.
        {
            use std::io::Write;
            let mut sink = CappedWriter {
                inner: Vec::<u8>::new(),
                written: 0,
                limit: 8,
            };
            assert!(sink.write_all(b"12345").is_ok());
            assert!(sink.write_all(b"6789").is_err());
            assert_eq!(sink.inner.len(), 5);
        }

        assert!(text_write("blob.txt", "hello").unwrap());
        assert_eq!(text_read("blob.txt").unwrap().as_deref(), Some("hello"));
        let st = stat("blob.txt").unwrap().unwrap();
        assert_eq!(st.0, 5);

        // Legacy import: copies once, keeps existing store content after.
        let legacy = dir.join("legacy.txt");
        std::fs::write(&legacy, b"legacy-bytes").unwrap();
        assert!(import_file("blob2.txt", legacy.to_str().unwrap()).unwrap());
        assert_eq!(text_read("blob2.txt").unwrap().as_deref(), Some("legacy-bytes"));
        std::fs::write(&legacy, b"changed").unwrap();
        assert!(import_file("blob2.txt", legacy.to_str().unwrap()).unwrap());
        assert_eq!(text_read("blob2.txt").unwrap().as_deref(), Some("legacy-bytes"));

        assert!(delete("blob.txt").unwrap());
        assert_eq!(text_read("blob.txt").unwrap(), None);

        // Path traversal and separators are rejected.
        assert!(doc_write("../evil.json", &json!({})).is_err());
        assert!(doc_write("a/b.json", &json!({})).is_err());
        assert!(doc_write("", &json!({})).is_err());

        let _ = std::fs::remove_dir_all(&dir);
    }
}
