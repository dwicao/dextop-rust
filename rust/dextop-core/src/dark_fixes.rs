//! Dark Reader (`darkreader/darkreader`, MIT) per-site fix config parser.
//!
//! Runtime-syncs ONLY the lightweight data configs (`dark-sites.config` and
//! `dynamic-theme-fixes.config`) into `RustStore` so Dextop's existing OKLab
//! `dark_engine.js` stays tiny and fast while gaining upstream compatibility
//! fixes for hundreds of real-world sites.

use rustc_hash::{FxHashMap, FxHashSet};
use serde::Serialize;
use std::sync::{OnceLock, RwLock};

pub const DARK_SITES_KEY: &str = "darkreader_dark_sites";
pub const DYNAMIC_FIXES_KEY: &str = "darkreader_dynamic_fixes";
const MAX_CONFIG_BYTES: usize = 4 * 1024 * 1024;

#[derive(Clone, Debug, Default, PartialEq, Eq, Serialize)]
pub struct SiteDarkFix {
    pub is_dark_site: bool,
    pub invert: Vec<String>,
    pub ignore_inline_style: Vec<String>,
    pub ignore_image_analysis: Vec<String>,
    pub css: String,
}

#[derive(Debug, Default)]
struct FixDb {
    dark_sites: FxHashSet<String>,
    fixes: FxHashMap<String, SiteDarkFix>,
}

static DB: OnceLock<RwLock<FixDb>> = OnceLock::new();

fn db_lock() -> &'static RwLock<FixDb> {
    DB.get_or_init(|| RwLock::new(FixDb::default()))
}

fn norm_host(raw: &str) -> String {
    raw.trim()
        .trim_start_matches("www.")
        .trim_start_matches("*.")
        .to_ascii_lowercase()
}

pub fn parse_dark_sites(text: &str) -> FxHashSet<String> {
    let mut set = FxHashSet::default();
    for line in text.lines() {
        let t = line.trim();
        if t.is_empty() || t.starts_with('#') || t.starts_with("//") {
            continue;
        }
        let host = t.split('/').next().unwrap_or(t);
        let h = norm_host(host);
        if !h.is_empty() && h.contains('.') {
            set.insert(h);
        }
    }
    set
}

pub fn parse_dynamic_fixes(text: &str) -> FxHashMap<String, SiteDarkFix> {
    let mut map: FxHashMap<String, SiteDarkFix> = FxHashMap::default();
    for block in text.split("================================") {
        let mut hosts: Vec<String> = Vec::new();
        let mut fix = SiteDarkFix::default();
        let mut section = "";
        let mut reading_hosts = true;
        for raw_line in block.lines() {
            let line = raw_line.trim();
            if line.is_empty() {
                continue;
            }
            if line.starts_with('#') {
                continue;
            }
            match line {
                "INVERT" | "IGNORE INLINE STYLE" | "IGNORE IMAGE ANALYSIS" | "CSS" => {
                    reading_hosts = false;
                    section = line;
                    continue;
                }
                _ => {}
            }
            if reading_hosts {
                if !line.contains(' ') {
                    let host = line.split('/').next().unwrap_or(line);
                    let h = norm_host(host);
                    if !h.is_empty() && h.contains('.') && h != "*" {
                        hosts.push(h);
                    }
                }
                continue;
            }
            match section {
                "INVERT" => fix.invert.push(line.to_string()),
                "IGNORE INLINE STYLE" => fix.ignore_inline_style.push(line.to_string()),
                "IGNORE IMAGE ANALYSIS" => fix.ignore_image_analysis.push(line.to_string()),
                "CSS" => {
                    if !fix.css.is_empty() {
                        fix.css.push('\n');
                    }
                    fix.css.push_str(raw_line);
                }
                _ => {}
            }
        }
        if hosts.is_empty()
            || (fix.invert.is_empty()
                && fix.ignore_inline_style.is_empty()
                && fix.ignore_image_analysis.is_empty()
                && fix.css.is_empty())
        {
            continue;
        }
        for h in hosts {
            map.insert(h, fix.clone());
        }
    }
    map
}

pub fn reload_from_store() -> (usize, usize) {
    let dark_sites = crate::store::bytes_read(DARK_SITES_KEY)
        .ok()
        .flatten()
        .filter(|b| b.len() <= MAX_CONFIG_BYTES)
        .and_then(|b| String::from_utf8(b).ok())
        .map(|s| parse_dark_sites(&s))
        .unwrap_or_default();
    let fixes = crate::store::bytes_read(DYNAMIC_FIXES_KEY)
        .ok()
        .flatten()
        .filter(|b| b.len() <= MAX_CONFIG_BYTES)
        .and_then(|b| String::from_utf8(b).ok())
        .map(|s| parse_dynamic_fixes(&s))
        .unwrap_or_default();
    let counts = (dark_sites.len(), fixes.len());
    if let Ok(mut g) = db_lock().write() {
        g.dark_sites = dark_sites;
        g.fixes = fixes;
    }
    counts
}

pub fn load_texts(dark_sites_text: &str, fixes_text: &str) -> (usize, usize) {
    let dark_sites = parse_dark_sites(dark_sites_text);
    let fixes = parse_dynamic_fixes(fixes_text);
    let counts = (dark_sites.len(), fixes.len());
    if let Ok(mut g) = db_lock().write() {
        g.dark_sites = dark_sites;
        g.fixes = fixes;
    }
    counts
}

/// Look up dark-site status and dynamic fix rules for `host` (walking parent domains).
pub fn lookup(host: &str) -> SiteDarkFix {
    let h = norm_host(host);
    if h.is_empty() {
        return SiteDarkFix::default();
    }
    let Ok(g) = db_lock().read() else {
        return SiteDarkFix::default();
    };
    let mut is_dark = false;
    let mut cur = h.as_str();
    loop {
        if g.dark_sites.contains(cur) {
            is_dark = true;
            break;
        }
        match cur.split_once('.') {
            Some((_, rest)) if rest.contains('.') => cur = rest,
            _ => break,
        }
    }
    let mut result = SiteDarkFix {
        is_dark_site: is_dark,
        ..SiteDarkFix::default()
    };
    let mut cur2 = h.as_str();
    loop {
        if let Some(f) = g.fixes.get(cur2) {
            result.invert = f.invert.clone();
            result.ignore_inline_style = f.ignore_inline_style.clone();
            result.ignore_image_analysis = f.ignore_image_analysis.clone();
            result.css = f.css.clone();
            break;
        }
        match cur2.split_once('.') {
            Some((_, rest)) if rest.contains('.') => cur2 = rest,
            _ => break,
        }
    }
    result
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_dark_sites_and_dynamic_fixes_with_parent_lookup() {
        let sites = "# comment\ndiscord.com\nwww.netflix.com\n";
        let fixes = "\
example.org\n\
INVERT\n\
.icon-dark\n\
IGNORE INLINE STYLE\n\
.preserve\n\
CSS\n\
body { color: #eee !important; }\n\
================================\n";
        load_texts(sites, fixes);
        assert!(lookup("ptb.discord.com").is_dark_site);
        assert!(lookup("netflix.com").is_dark_site);
        let f = lookup("sub.example.org");
        assert!(!f.is_dark_site);
        assert_eq!(f.invert, vec![".icon-dark"]);
        assert_eq!(f.ignore_inline_style, vec![".preserve"]);
        assert!(f.css.contains("#eee"));
    }
}
