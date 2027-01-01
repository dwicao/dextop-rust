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
    resources::{MimeType, Resource, ResourceType},
    Engine,
};
use std::collections::HashSet;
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

/// Minimal bundled resource subset (original stubs written for
/// Dextop): redirect no-ops. Scriptlet *content* is intentionally not
/// bundled this cycle — plumbing is wired (`injected_script` flows
/// through to the page) but no scriptlet templates ship, so `##+js`
/// rules inject nothing rather than running unvetted snippets blind.
struct SubsetMeta {
    name: &'static str,
    mime: MimeType,
    mime_str: &'static str,
    text_body: Option<&'static str>,
}

/// Standard 1x1 transparent GIF (base64).
const GIF_1X1_B64: &str = "R0lGODlhAQABAIAAAAAAAP///ywAAAAAAQABAAACAUwAOw==";

const SUBSET_META: &[SubsetMeta] = &[
    SubsetMeta {
        name: "noop.js",
        mime: MimeType::ApplicationJavascript,
        mime_str: "application/javascript",
        text_body: Some("(function(){}());"),
    },
    SubsetMeta {
        name: "noop.txt",
        mime: MimeType::TextPlain,
        mime_str: "text/plain",
        text_body: Some(""),
    },
    SubsetMeta {
        name: "noop.html",
        mime: MimeType::TextHtml,
        mime_str: "text/html",
        text_body: Some("<!doctype html><title></title>"),
    },
    SubsetMeta {
        name: "1x1.gif",
        mime: MimeType::ImageGif,
        mime_str: "image/gif",
        text_body: None,
    },
];

fn subset_content_b64(meta: &SubsetMeta) -> String {
    match meta.text_body {
        Some(body) => base64_encode(body.as_bytes()),
        None => GIF_1X1_B64.to_string(),
    }
}

fn subset_resources() -> Vec<Resource> {
    SUBSET_META
        .iter()
        .map(|m| Resource {
            name: m.name.to_string(),
            aliases: vec![m.name.to_string()],
            kind: ResourceType::Mime(m.mime.clone()),
            content: subset_content_b64(m),
            dependencies: Vec::new(),
            permission: Default::default(),
        })
        .collect()
}

/// Minimal standard-alphabet base64 encoder (subset resources only;
/// avoids a new direct dependency for a handful of tiny bodies).
fn base64_encode(data: &[u8]) -> String {
    const ALPHABET: &[u8; 64] =
        b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    let mut out = String::with_capacity(data.len().div_ceil(3) * 4);
    for chunk in data.chunks(3) {
        let b = [
            chunk[0],
            *chunk.get(1).unwrap_or(&0),
            *chunk.get(2).unwrap_or(&0),
        ];
        let n = ((b[0] as u32) << 16) | ((b[1] as u32) << 8) | b[2] as u32;
        out.push(ALPHABET[(n >> 18) as usize & 63] as char);
        out.push(ALPHABET[(n >> 12) as usize & 63] as char);
        out.push(if chunk.len() > 1 {
            ALPHABET[(n >> 6) as usize & 63] as char
        } else {
            '='
        });
        out.push(if chunk.len() > 2 {
            ALPHABET[n as usize & 63] as char
        } else {
            '='
        });
    }
    out
}

/// Builds an Engine from raw list texts (pure; tests use this too).
pub fn build_engine(texts: &[String]) -> Engine {
    let mut filter_set = FilterSet::new(false);
    for text in texts {
        if !text.trim().is_empty() {
            filter_set.add_filter_list(text.clone(), ParseOptions::default());
        }
    }
    let mut engine = Engine::new_with_filter_set(filter_set);
    engine.use_resources(subset_resources());
    engine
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

/// Rich decision for one request: action code plus Brave's redirect /
/// rewrite outcomes, with redirect bodies mapped back to the bundled
/// subset resource that produced them (name + MIME + body, for the JS
/// shim to build a data: redirect URL).
pub struct DetailDecision {
    pub code: u8,
    pub redirect_name: Option<String>,
    pub redirect_mime: Option<String>,
    pub redirect_body: Option<String>,
    pub rewritten_url: Option<String>,
}

impl DetailDecision {
    pub fn legacy(code: u8) -> Self {
        DetailDecision {
            code,
            redirect_name: None,
            redirect_mime: None,
            redirect_body: None,
            rewritten_url: None,
        }
    }
}

fn subset_for_redirect_body(body: &str) -> Option<&'static SubsetMeta> {
    // The engine returns a full data URL ("data:<mime>;base64,<data>"),
    // so the subset resource is identified by its MIME type.
    let rest = body.strip_prefix("data:")?;
    let (mime, _data) = rest.split_once(";base64,")?;
    SUBSET_META.iter().find(|m| m.mime_str == mime)
}

pub fn check_detail(
    engine: &Engine,
    url: &str,
    origin_host: &str,
    req_type: &str,
) -> DetailDecision {
    let source_url = if origin_host.is_empty() {
        String::new()
    } else {
        format!("https://{origin_host}/")
    };
    let request = match Request::new(url, &source_url, req_type, "") {
        Ok(r) => r,
        Err(_) => return DetailDecision::legacy(0),
    };
    let result = engine.check_network_request(&request);
    let code = if result.important {
        3
    } else if result.should_block() {
        2
    } else if result.exception.is_some() {
        1
    } else {
        0
    };
    let (redirect_name, redirect_mime, redirect_body) = match &result.redirect {
        Some(body) => match subset_for_redirect_body(body) {
            Some(meta) => (
                Some(meta.name.to_string()),
                Some(meta.mime_str.to_string()),
                Some(match meta.text_body {
                    Some(text) => text.to_string(),
                    None => GIF_1X1_B64.to_string(),
                }),
            ),
            None => (None, None, None),
        },
        None => (None, None, None),
    };
    DetailDecision {
        code,
        redirect_name,
        redirect_mime,
        redirect_body,
        rewritten_url: result.rewritten_url.clone(),
    }
}

pub fn match_detail_for_revision(
    revision: &str,
    url: &str,
    origin_host: &str,
    req_type: &str,
) -> Option<DetailDecision> {
    let g = HELD.read().ok()?;
    let h = g.as_ref()?;
    if h.revision != revision {
        return None;
    }
    Some(check_detail(&h.engine, url, origin_host, req_type))
}

/// Static cosmetic resources for a page URL (Brave contract): selectors
/// to hide immediately, class/id exceptions, scriptlet JS (empty until
/// scriptlet templates are bundled), and the generichide flag.
pub struct CosmeticInfo {
    pub hide_selectors: Vec<String>,
    pub exceptions: Vec<String>,
    pub injected_script: String,
    pub generichide: bool,
    pub procedural_count: usize,
}

pub fn cosmetic_info(engine: &Engine, url: &str) -> CosmeticInfo {
    let res = engine.url_cosmetic_resources(url);
    let mut hide_selectors: Vec<String> = res.hide_selectors.into_iter().collect();
    hide_selectors.sort();
    let mut exceptions: Vec<String> = res.exceptions.into_iter().collect();
    exceptions.sort();
    CosmeticInfo {
        hide_selectors,
        exceptions,
        injected_script: res.injected_script,
        generichide: res.generichide,
        procedural_count: res.procedural_actions.len(),
    }
}

pub fn cosmetic_for_held(url: &str) -> Option<CosmeticInfo> {
    let g = HELD.read().ok()?;
    let h = g.as_ref()?;
    Some(cosmetic_info(&h.engine, url))
}

/// Dynamic generic-hide lookup for classes/ids present on the page:
/// returns stylesheet texts to inject (empty when generichide applies
/// or nothing matches).
pub fn hidden_css_for_held(classes: &[String], ids: &[String], exceptions: &[String]) -> String {
    let Ok(g) = HELD.read() else {
        return String::new();
    };
    let Some(h) = g.as_ref() else {
        return String::new();
    };
    let exc: HashSet<String> = exceptions.iter().cloned().collect();
    h.engine
        .hidden_class_id_selectors(
            classes.iter().map(|s| s.as_str()),
            ids.iter().map(|s| s.as_str()),
            &exc,
        )
        .join("\n")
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
    // Resources may not survive serialization; re-applying the same
    // subset is idempotent (storage is replaced wholesale).
    engine.use_resources(subset_resources());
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

    #[test]
    fn base64_encode_vectors() {
        assert_eq!(base64_encode(b""), "");
        assert_eq!(base64_encode(b"f"), "Zg==");
        assert_eq!(base64_encode(b"fo"), "Zm8=");
        assert_eq!(base64_encode(b"foo"), "Zm9v");
        assert_eq!(base64_encode(b"foob"), "Zm9vYg==");
        assert_eq!(base64_encode(b"fooba"), "Zm9vYmE=");
        assert_eq!(base64_encode(b"foobar"), "Zm9vYmFy");
    }

    const COSMETIC_CORPUS: &str = "\
example.com##.ad-slot\n\
##.generic-ad\n\
~other.site##.generic-ad\n\
@@||example.com^$generichide\n\
||ads.example.com^$redirect=noop.js\n\
||track.example.com^$removeparam=utm_source\n";

    #[test]
    fn cosmetic_resources_and_dynamic_hiding() {
        let engine = build_engine(&[COSMETIC_CORPUS.to_string()]);
        let info = cosmetic_info(&engine, "https://example.com/page");
        assert!(info.generichide);
        assert!(
            info.hide_selectors.iter().any(|s| s.contains("ad-slot")),
            "hide_selectors={:?}",
            info.hide_selectors
        );
        // Dynamic generic-hide on a non-generichide domain: the global
        // cosmetic exception suppresses .generic-ad only when passed.
        let other = cosmetic_info(&engine, "https://other.site/page");
        assert!(!other.generichide);
        let exc_set: HashSet<String> = other.exceptions.iter().cloned().collect();
        let suppressed =
            engine.hidden_class_id_selectors(["generic-ad"], Vec::<&str>::new(), &exc_set);
        assert!(
            suppressed.iter().all(|css| !css.contains("generic-ad")),
            "suppressed={suppressed:?} exceptions={:?}",
            other.exceptions
        );
        let plain: HashSet<String> = HashSet::new();
        let shown = engine.hidden_class_id_selectors(["generic-ad"], Vec::<&str>::new(), &plain);
        assert!(
            shown.iter().any(|css| css.contains("generic-ad")),
            "shown={shown:?}"
        );
    }

    #[test]
    fn redirect_and_removeparam_detail() {
        let engine = build_engine(&[COSMETIC_CORPUS.to_string()]);
        let d = check_detail(&engine, "https://ads.example.com/x.js", "news.site", "script");
        assert_eq!(d.redirect_name.as_deref(), Some("noop.js"));
        assert_eq!(
            d.redirect_mime.as_deref(),
            Some("application/javascript")
        );
        assert!(d.redirect_body.unwrap_or_default().contains("function"));
        let r = check_detail(
            &engine,
            "https://track.example.com/p?utm_source=x&keep=1",
            "news.site",
            "xhr",
        );
        assert_eq!(
            r.rewritten_url.as_deref(),
            Some("https://track.example.com/p?keep=1")
        );
    }
}
