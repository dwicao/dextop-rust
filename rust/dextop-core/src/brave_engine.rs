//! Brave `adblock` crate (MPL-2.0) integration: the network-matching
//! engine held process-wide behind an RwLock, built from the same
//! filter-list texts as the legacy `abp_engine` snapshot.
//! `abp_engine::held_match_request` consults this engine first when its
//! revision matches the held snapshot and falls back to the legacy
//! hand-rolled NetMatcher otherwise (old compiler stays as fallback).
//!
//! The crate is used with `default-features = false` plus
//! `embedded-domain-resolver` and `full-regex-handling`, deliberately
//! WITHOUT `single-thread`, so `Engine` is `Send + Sync` and can be
//! queried directly from any JNI thread through a read lock.
//! See THIRD_PARTY_NOTICES.md for MPL attribution.

use adblock::{
    lists::{FilterSet, ParseOptions},
    request::Request,
    Engine,
};
use std::sync::RwLock;

struct HeldEngine {
    revision: String,
    engine: Engine,
}

static HELD: RwLock<Option<HeldEngine>> = RwLock::new(None);

const CACHE_PREFIX: &str = "abpbrave_";
const MAX_CACHE_BYTES: u64 = 128 * 1024 * 1024;

fn cache_name(revision: &str) -> Option<String> {
    if revision.is_empty() || revision.len() > 180 {
        return None;
    }
    Some(format!("{CACHE_PREFIX}{revision}"))
}

/// Builds an Engine from raw list texts (pure; tests use this too).
pub fn build_engine(texts: &[String]) -> Engine {
    let mut filter_set = FilterSet::new(false);
    for text in texts {
        if !text.trim().is_empty() {
            filter_set.add_filter_list(text.clone(), ParseOptions::default());
        }
    }
    Engine::new_with_filter_set(filter_set)
}

/// Pure decision mapping (Dextop action codes: 0=none, 1=allow/exception,
/// 2=block, 3=block_important), mirroring the legacy NetMatcher contract
/// that `nativeAbpMatch` and the JS shim already consume.
/// `origin_host` is a bare host ("" = first-party/unknown); the request's
/// source URL is reconstructed as `https://{origin_host}/`.
pub fn check(engine: &Engine, url: &str, origin_host: &str, req_type: &str) -> u8 {
    let source_url = if origin_host.is_empty() {
        String::new()
    } else {
        format!("https://{origin_host}/")
    };
    let request = match Request::new(url, &source_url, req_type, "") {
        Ok(r) => r,
        Err(_) => return 0,
    };
    let result = engine.check_network_request(&request);
    if result.important {
        3
    } else if result.should_block() {
        2
    } else if result.exception.is_some() {
        1
    } else {
        0
    }
}

/// Builds an engine from `texts` and holds it as the current engine for
/// `revision`; also writes the serialized form to the store cache so the
/// next cold start can `load_and_hold` without recompiling. Best-effort:
/// cache failure never fails the build. Returns true when held.
pub fn build_and_hold(revision: &str, texts: &[String]) -> bool {
    let engine = build_engine(texts);
    if let Some(name) = cache_name(revision) {
        let bytes = engine.serialize();
        if crate::store::bytes_write(&name, &bytes).unwrap_or(false) {
            if let Ok(entries) = crate::store::list_prefix(CACHE_PREFIX) {
                for entry in entries {
                    if entry != name {
                        let _ = crate::store::delete(&entry);
                    }
                }
            }
        }
    }
    if let Ok(mut g) = HELD.write() {
        *g = Some(HeldEngine {
            revision: revision.to_string(),
            engine,
        });
        true
    } else {
        false
    }
}

/// Loads the serialized cache for `revision` (no-op if already held for
/// it). Returns true when an engine for `revision` is held afterwards.
pub fn load_and_hold(revision: &str) -> bool {
    if let Ok(g) = HELD.read() {
        if let Some(h) = g.as_ref() {
            if h.revision == revision {
                return true;
            }
        }
    }
    let Some(name) = cache_name(revision) else {
        return false;
    };
    let Some(bytes) = crate::store::bytes_read_capped(&name, MAX_CACHE_BYTES)
        .ok()
        .flatten()
    else {
        return false;
    };
    let mut engine = Engine::new_with_filter_set(FilterSet::new(false));
    if engine.deserialize(&bytes).is_err() {
        return false;
    }
    if let Ok(mut g) = HELD.write() {
        *g = Some(HeldEngine {
            revision: revision.to_string(),
            engine,
        });
        true
    } else {
        false
    }
}

/// Decision for `revision` when the held engine matches it; `None` means
/// "no Brave engine for this revision" and the caller falls back.
pub fn match_for_revision(
    revision: &str,
    url: &str,
    origin_host: &str,
    req_type: &str,
) -> Option<u8> {
    let g = HELD.read().ok()?;
    let h = g.as_ref()?;
    if h.revision != revision {
        return None;
    }
    Some(check(&h.engine, url, origin_host, req_type))
}

/// Drops the held engine (called from `abp_engine::release_held`).
pub fn release() {
    if let Ok(mut g) = HELD.write() {
        *g = None;
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    const CORPUS: &str = "\
||ads.example.com^\n\
||tracker.example.net^$third-party\n\
@@||ads.example.com^$document\n\
/banner.*.png/\n\
||important.example.com^$important\n\
@@||important.example.com^\n\
||velvetloom.net^\n\
example.com##.ad-slot\n";

    fn host_of(url: &str) -> String {
        crate::adblock::normalize_host(Some(url)).unwrap_or_default()
    }

    #[test]
    fn brave_agrees_with_legacy_matcher_on_corpus() {
        let texts = vec![CORPUS.to_string()];
        let engine = build_engine(&texts);
        let sources: Vec<(String, String)> = texts
            .iter()
            .cloned()
            .enumerate()
            .map(|(i, t)| (format!("list{i}"), t))
            .collect();
        let compiled = crate::abp_engine::parse_and_compile(&sources, "test-rev");
        let legacy =
            crate::abp_matcher::NetMatcher::from_tsv(&compiled.compiled_network_tsv);
        let cases: &[(&str, &str, &str)] = &[
            ("https://ads.example.com/banner.js", "news.site", "script"),
            ("https://ads.example.com/", "ads.example.com", "main_frame"),
            ("https://tracker.example.net/pixel.gif", "news.site", "image"),
            (
                "https://tracker.example.net/pixel.gif",
                "tracker.example.net",
                "main_frame",
            ),
            ("https://important.example.com/x.js", "news.site", "script"),
            ("https://cdn.example.org/banner.foo.png", "news.site", "image"),
            ("https://velvetloom.net/x.js", "news.site", "script"),
            ("https://example.com/article", "example.com", "main_frame"),
            ("https://news.site/story", "news.site", "main_frame"),
        ];
        for &(url, origin_host, ty) in cases {
            let brave = check(&engine, url, origin_host, ty);
            let req_host = host_of(url);
            let legacy_code = legacy.match_request(url, &req_host, origin_host, ty);
            assert_eq!(
                brave, legacy_code,
                "url={url} origin={origin_host} type={ty}"
            );
        }
    }

    #[test]
    fn serialize_roundtrip_preserves_decisions() {
        let engine = build_engine(&[CORPUS.to_string()]);
        let bytes = engine.serialize();
        assert!(!bytes.is_empty());
        let mut restored = Engine::new_with_filter_set(FilterSet::new(false));
        restored
            .deserialize(&bytes)
            .expect("deserialize serialized engine");
        assert_eq!(
            check(&restored, "https://ads.example.com/banner.js", "news.site", "script"),
            2
        );
        assert_eq!(
            check(&restored, "https://news.site/story", "news.site", "main_frame"),
            0
        );
    }
}
