//! ClearURLs (`ClearURLs/Rules`, LGPL-3.0) rule engine compiled with `regex-lite`.
//!
//! Reads runtime-synced `data.minify.json` from `RustStore` key
//! `"clearurls_rules_json"` (up to 4 MB), with a compact baseline fallback so
//! tracking parameter stripping works even before first sync.

use regex_lite::Regex;
use std::sync::{OnceLock, RwLock};

pub const STORE_KEY: &str = "clearurls_rules_json";
const MAX_RULES_BYTES: usize = 4 * 1024 * 1024;
const MAX_PROVIDERS: usize = 512;

#[derive(Debug)]
struct CompiledProvider {
    name: String,
    url_pattern: Regex,
    complete_provider: bool,
    rules: Vec<Regex>,
    raw_rules: Vec<Regex>,
    exceptions: Vec<Regex>,
    referral_marketing: Vec<Regex>,
    redirections: Vec<Regex>,
}

#[derive(Debug, Default)]
struct ClearUrlsDb {
    providers: Vec<CompiledProvider>,
    revision: String,
}

static DB: OnceLock<RwLock<ClearUrlsDb>> = OnceLock::new();

fn db_lock() -> &'static RwLock<ClearUrlsDb> {
    DB.get_or_init(|| RwLock::new(ClearUrlsDb::default()))
}

fn compile_list(val: Option<&serde_json::Value>, anchored_param: bool) -> Vec<Regex> {
    let Some(arr) = val.and_then(|v| v.as_array()) else {
        return Vec::new();
    };
    let mut out = Vec::with_capacity(arr.len().min(128));
    for item in arr.iter().take(128) {
        let Some(pat) = item.as_str() else { continue };
        let trimmed = pat.trim();
        if trimmed.is_empty() || trimmed.len() > 256 {
            continue;
        }
        let expr = if anchored_param {
            format!("(?i)^(?:{trimmed})$")
        } else {
            format!("(?i){trimmed}")
        };
        if let Ok(re) = Regex::new(&expr) {
            out.push(re);
        }
    }
    out
}

fn compile_db(json_bytes: &[u8]) -> Option<ClearUrlsDb> {
    if json_bytes.is_empty() || json_bytes.len() > MAX_RULES_BYTES {
        return None;
    }
    let root: serde_json::Value = serde_json::from_slice(json_bytes).ok()?;
    let provs = root.get("providers")?.as_object()?;
    let mut out = Vec::with_capacity(provs.len().min(MAX_PROVIDERS));
    for (name, p) in provs.iter().take(MAX_PROVIDERS) {
        let Some(url_pat) = p.get("urlPattern").and_then(|v| v.as_str()) else {
            continue;
        };
        if url_pat.is_empty() || url_pat.len() > 512 {
            continue;
        }
        let Ok(url_pattern) = Regex::new(&format!("(?i){url_pat}")) else {
            continue;
        };
        out.push(CompiledProvider {
            name: name.clone(),
            url_pattern,
            complete_provider: p
                .get("completeProvider")
                .and_then(|v| v.as_bool())
                .unwrap_or(false),
            rules: compile_list(p.get("rules"), true),
            raw_rules: compile_list(p.get("rawRules"), false),
            exceptions: compile_list(p.get("exceptions"), false),
            referral_marketing: compile_list(p.get("referralMarketing"), true),
            redirections: compile_list(p.get("redirections"), false),
        });
    }
    let rev = crate::sha1::to_hex(&crate::sha256::sha256(json_bytes)[..4]);
    Some(ClearUrlsDb {
        providers: out,
        revision: rev,
    })
}

/// Reload ClearURLs rules from `RustStore` (idempotent).
pub fn reload_from_store() -> usize {
    if let Ok(Some(bytes)) = crate::store::bytes_read(STORE_KEY) {
        if let Some(db) = compile_db(&bytes) {
            let n = db.providers.len();
            if let Ok(mut g) = db_lock().write() {
                *g = db;
            }
            return n;
        }
    }
    0
}

pub fn load_json(json_bytes: &[u8]) -> Result<usize, String> {
    let db = compile_db(json_bytes).ok_or_else(|| "invalid ClearURLs JSON".to_string())?;
    let n = db.providers.len();
    let mut g = db_lock().write().map_err(|_| "lock poisoned".to_string())?;
    *g = db;
    Ok(n)
}

pub fn stats() -> serde_json::Value {
    let g = db_lock().read().ok();
    let (count, rev) = g
        .map(|d| (d.providers.len(), d.revision.clone()))
        .unwrap_or((0, String::new()));
    serde_json::json!({
        "providers": count,
        "revision": rev,
    })
}

fn percent_decode(input: &str) -> String {
    let bytes = input.as_bytes();
    let mut out = Vec::with_capacity(bytes.len());
    let mut i = 0usize;
    let hex = |b: u8| -> Option<u8> {
        match b {
            b'0'..=b'9' => Some(b - b'0'),
            b'a'..=b'f' => Some(b - b'a' + 10),
            b'A'..=b'F' => Some(b - b'A' + 10),
            _ => None,
        }
    };
    while i < bytes.len() {
        if bytes[i] == b'%' && i + 2 < bytes.len() {
            if let (Some(hi), Some(lo)) = (hex(bytes[i + 1]), hex(bytes[i + 2])) {
                out.push((hi << 4) | lo);
                i += 3;
                continue;
            }
        }
        out.push(bytes[i]);
        i += 1;
    }
    String::from_utf8(out).unwrap_or_else(|_| input.to_string())
}

fn apply_db(db: &ClearUrlsDb, raw_url: &str, strip_referrals: bool) -> (String, usize) {
    let mut url = raw_url.trim().to_string();
    let lower = url.to_ascii_lowercase();
    if !(lower.starts_with("http://") || lower.starts_with("https://")) {
        return (url, 0);
    }
    let mut removed = 0usize;
    // Pass 1: unwrap nested redirections first so global/provider rules strip params on the target URL.
    for _ in 0..3 {
        let mut unwrapped = false;
        for p in &db.providers {
            if p.complete_provider || p.redirections.is_empty() || !p.url_pattern.is_match(&url) {
                continue;
            }
            if p.exceptions.iter().any(|re| re.is_match(&url)) {
                continue;
            }
            for re in &p.redirections {
                if let Some(caps) = re.captures(&url) {
                    if let Some(target) = caps.get(1) {
                        let decoded = percent_decode(target.as_str());
                        let dl = decoded.to_ascii_lowercase();
                        if (dl.starts_with("http://") || dl.starts_with("https://")) && decoded != url {
                            url = decoded;
                            removed += 1;
                            unwrapped = true;
                            break;
                        }
                    }
                }
            }
            if unwrapped {
                break;
            }
        }
        if !unwrapped {
            break;
        }
    }
    // Pass 2: apply raw rules, query rules, and optional referral rules on the unwrapped URL.
    for p in &db.providers {
        if !p.url_pattern.is_match(&url) {
            continue;
        }
        if p.exceptions.iter().any(|re| re.is_match(&url)) {
            continue;
        }
        if p.complete_provider {
            continue;
        }
        // Raw rules.
        for re in &p.raw_rules {
            let next = re.replace_all(&url, "").into_owned();
            if next != url {
                url = next;
                removed += 1;
            }
        }
        // Query rules + optional referral marketing rules.
        if !p.rules.is_empty() || (strip_referrals && !p.referral_marketing.is_empty()) {
            let (before_frag, frag) = match url.find('#') {
                Some(h) => (&url[..h], &url[h..]),
                None => (url.as_str(), ""),
            };
            if let Some(q_pos) = before_frag.find('?') {
                let base = &before_frag[..q_pos];
                let query = &before_frag[q_pos + 1..];
                let mut kept = Vec::new();
                let mut changed = false;
                for pair in query.split('&') {
                    if pair.is_empty() {
                        continue;
                    }
                    let key = pair.split('=').next().unwrap_or(pair);
                    let drop_key = p.rules.iter().any(|re| re.is_match(key))
                        || (strip_referrals
                            && p.referral_marketing.iter().any(|re| re.is_match(key)));
                    if drop_key {
                        changed = true;
                        removed += 1;
                    } else {
                        kept.push(pair);
                    }
                }
                if changed {
                    url = if kept.is_empty() {
                        format!("{base}{frag}")
                    } else {
                        format!("{base}?{}{frag}", kept.join("&"))
                    };
                }
            }
        }
    }
    (url, removed)
}

/// Clean a URL using ClearURLs provider rules (if loaded) plus Dextop's
/// built-in baseline tracking parameter list.
pub fn clean_url(raw_url: &str, strip_referrals: bool) -> (String, usize) {
    let base_cleaned = crate::url_resolver::strip_tracking_params(raw_url);
    let mut total_removed = usize::from(base_cleaned != raw_url.trim());
    let result = if let Ok(g) = db_lock().read() {
        if g.providers.is_empty() {
            base_cleaned
        } else {
            let (u, n) = apply_db(&g, &base_cleaned, strip_referrals);
            total_removed += n;
            u
        }
    } else {
        base_cleaned
    };
    (result, total_removed)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn provider_rules_exceptions_and_redirect_unwrap() {
        let sample = br#"{
            "providers": {
                "globalRules": {
                    "urlPattern": ".*",
                    "rules": ["utm_[a-z_]+", "gclid", "msclkid"],
                    "exceptions": ["^https://safe\\.example/"],
                    "referralMarketing": ["ref"]
                },
                "redir": {
                    "urlPattern": "^https?://l\\.example/go\\?",
                    "redirections": ["^https?://l\\.example/go\\?u=([^&]+)"]
                }
            }
        }"#;
        let db = compile_db(sample).unwrap();
        let (u, n) = apply_db(&db, "https://news.test/p?id=42&gclid=xyz&ref=home#sec", true);
        assert_eq!(u, "https://news.test/p?id=42#sec");
        assert_eq!(n, 2);
        let (exc, n2) = apply_db(&db, "https://safe.example/p?gclid=keep", true);
        assert_eq!(exc, "https://safe.example/p?gclid=keep");
        assert_eq!(n2, 0);
        let (rd, n3) = apply_db(
            &db,
            "https://l.example/go?u=https%3A%2F%2Ftarget.test%2Fa%3Fgclid%3D9",
            false,
        );
        assert_eq!(rd, "https://target.test/a");
        assert!(n3 >= 2);
    }
}
