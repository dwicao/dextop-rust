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
//!
//! Capability matrix vs the crate (audited v1.25.9):
//! - Network block/allow/important/exception/regex/PSL: full.
//! - Cosmetic static (hide selectors, generichide, exceptions): full.
//! - Cosmetic dynamic class/id: full (bare selectors wrapped here).
//! - Procedural cosmetic: parsed by the crate, executed JS-side
//!   (css-selector/has-text/matches-attr/matches-css*/min-text-length/
//!   upward operators; hide/remove/style/remove-attr/remove-class).
//! - Scriptlets: plumbing wired; no scriptlet bodies bundled
//!   (AdGuard scriptlets are ES modules needing their build pipeline;
//!   vendoring deferred to a dedicated cycle).
//! - Redirect: bundled subset names/aliases only; unknown names
//!   degrade to a plain block. $removeparam: full. $csp: wired.
//! - $rewrite (`abp-resource:`): not supported by the crate parser.
//! - CNAME uncloaking: no crate API (caller/DNS layer); accepted gap.

use adblock::{
    lists::{FilterFormat, FilterSet, ParseOptions, RuleTypes},
    request::Request,
    resources::{MimeType, PermissionMask, Resource, ResourceType},
    Engine,
};
use std::collections::HashSet;
use std::sync::RwLock;

#[derive(Debug, Clone)]
pub struct BraveEngineMeta {
    pub revision: String,
    pub resources_count: usize,
    pub resources_rev: String,
    pub serialized_bytes: usize,
    pub source_count: usize,
    pub network_rule_count: i64,
    pub generic_cosmetic_count: i64,
    pub specific_cosmetic_count: i64,
}

struct HeldEngine {
    revision: String,
    engine: Engine,
    meta: BraveEngineMeta,
}

static HELD: RwLock<Option<HeldEngine>> = RwLock::new(None);

const CACHE_PREFIX: &str = "abpbrave_v2_";
const LEGACY_BRAVE_PREFIX: &str = "abpbrave_";
const LEGACY_ABP_PREFIX: &str = "abpcache_";
pub const RESOURCES_STORE_KEY: &str = "brave_resources_json";
const MAX_CACHE_BYTES: u64 = 128 * 1024 * 1024;
const MAX_RESOURCES_BYTES: u64 = 16 * 1024 * 1024;

fn short_hash_str(bytes: &[u8]) -> String {
    // Stable FNV-1a 64-bit hash for cache key tagging (not cryptographic).
    let mut h: u64 = 0xcbf29ce484222325;
    for &b in bytes {
        h ^= b as u64;
        h = h.wrapping_mul(0x100000001b3);
    }
    format!("{h:016x}")
}

fn cache_name(revision: &str, resources_rev: &str) -> Option<String> {
    if revision.is_empty() || revision.len() > 160 {
        return None;
    }
    let tag = if resources_rev.is_empty() {
        "stub"
    } else {
        resources_rev
    };
    Some(format!("{CACHE_PREFIX}{tag}_{revision}"))
}

/// Minimal bundled resource subset (original stubs written for
/// Dextop): redirect no-ops. Scriptlet *content* is intentionally not
/// bundled this cycle — plumbing is wired (`injected_script` flows
/// through to the page) but no scriptlet templates ship, so `##+js`
/// rules inject nothing rather than running unvetted snippets blind.
struct SubsetMeta {
    name: &'static str,
    aliases: &'static [&'static str],
    mime: MimeType,
    mime_str: &'static str,
    text_body: Option<&'static str>,
}

/// Standard 1x1 transparent GIF (base64).
const GIF_1X1_B64: &str = "R0lGODlhAQABAIAAAAAAAP///ywAAAAAAQABAAACAUwAOw==";

/// Builds a minimal valid MP4 (ftyp/free/mdat/moov+mvhd skeleton,
/// 160 bytes) and returns it base64-encoded. Constructed box-by-box
/// at runtime so no long magic literal can drift.
fn mp4_1s_base64() -> String {
    fn bx(out: &mut Vec<u8>, typ: &[u8; 4], payload: &[u8]) {
        out.extend_from_slice(&((payload.len() + 8) as u32).to_be_bytes());
        out.extend_from_slice(typ);
        out.extend_from_slice(payload);
    }
    let mut data: Vec<u8> = Vec::with_capacity(160);
    let mut ftyp: Vec<u8> = Vec::new();
    ftyp.extend_from_slice(b"isom");
    ftyp.extend_from_slice(&512u32.to_be_bytes());
    ftyp.extend_from_slice(b"isomiso2mp41");
    bx(&mut data, b"ftyp", &ftyp);
    bx(&mut data, b"free", &[]);
    bx(&mut data, b"mdat", &[]);
    let mut mvhd: Vec<u8> = Vec::with_capacity(100);
    mvhd.extend_from_slice(&0u32.to_be_bytes()); // version/flags
    mvhd.extend_from_slice(&0u32.to_be_bytes()); // creation time
    mvhd.extend_from_slice(&0u32.to_be_bytes()); // modification time
    mvhd.extend_from_slice(&1000u32.to_be_bytes()); // timescale
    mvhd.extend_from_slice(&1000u32.to_be_bytes()); // duration (1s)
    mvhd.extend_from_slice(&0x0001_0000u32.to_be_bytes()); // rate 1.0
    mvhd.extend_from_slice(&0x0100u16.to_be_bytes()); // volume 1.0
    mvhd.extend_from_slice(&0u16.to_be_bytes()); // reserved
    mvhd.extend_from_slice(&[0u8; 8]); // reserved
    for v in [0x0001_0000i32, 0, 0, 0, 0x0001_0000, 0, 0, 0, 0x4000_0000] {
        mvhd.extend_from_slice(&v.to_be_bytes());
    }
    mvhd.extend_from_slice(&[0u8; 24]); // predefined
    mvhd.extend_from_slice(&2u32.to_be_bytes()); // next_track_id
    let mut moov: Vec<u8> = Vec::new();
    bx(&mut moov, b"mvhd", &mvhd);
    bx(&mut data, b"moov", &moov);
    base64_encode(&data)
}

const SUBSET_META: &[SubsetMeta] = &[
    SubsetMeta {
        name: "noop.js",
        // Brave-style bare names and common tracker script names that
        // filter lists redirect to a no-op script.
        aliases: &[
            "noopjs",
            "chartbeat.js",
            "googletagmanager_gtm.js",
            "fingerprint2.js",
        ],
        mime: MimeType::ApplicationJavascript,
        mime_str: "application/javascript",
        text_body: Some("(function(){}());"),
    },
    SubsetMeta {
        name: "noop.txt",
        aliases: &["nooptext"],
        mime: MimeType::TextPlain,
        mime_str: "text/plain",
        text_body: Some(""),
    },
    SubsetMeta {
        name: "noop.html",
        aliases: &[],
        mime: MimeType::TextHtml,
        mime_str: "text/html",
        text_body: Some("<!doctype html><title></title>"),
    },
    SubsetMeta {
        name: "noopjson",
        aliases: &["noop.json"],
        mime: MimeType::ApplicationJson,
        mime_str: "application/json",
        text_body: Some("{}"),
    },
    SubsetMeta {
        name: "1x1.gif",
        aliases: &[],
        mime: MimeType::ImageGif,
        mime_str: "image/gif",
        text_body: None,
    },
    SubsetMeta {
        name: "noopmp4-1s",
        aliases: &["blank-mp4"],
        mime: MimeType::VideoMp4,
        mime_str: "video/mp4",
        text_body: None,
    },
];

fn subset_content_b64(meta: &SubsetMeta) -> String {
    match meta.name {
        "1x1.gif" => GIF_1X1_B64.to_string(),
        "noopmp4-1s" => mp4_1s_base64(),
        _ => base64_encode(meta.text_body.unwrap_or("").as_bytes()),
    }
}

fn subset_redirect_body(meta: &SubsetMeta) -> String {
    match meta.name {
        "1x1.gif" => GIF_1X1_B64.to_string(),
        "noopmp4-1s" => mp4_1s_base64(),
        _ => meta.text_body.unwrap_or("").to_string(),
    }
}

fn subset_resources() -> Vec<Resource> {
    SUBSET_META
        .iter()
        .map(|m| {
            let mut aliases: Vec<String> = vec![m.name.to_string()];
            aliases.extend(m.aliases.iter().map(|a| a.to_string()));
            Resource {
                name: m.name.to_string(),
                aliases,
                kind: ResourceType::Mime(m.mime.clone()),
                content: subset_content_b64(m),
                dependencies: Vec::new(),
                permission: Default::default(),
            }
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

/// Loads official `brave/adblock-resources` JSON from `store` (if synced) and
/// merges any missing stub fallbacks from `SUBSET_META` so basic no-op redirects
/// always work even offline before first resource sync.
pub fn load_resources_merged() -> (Vec<Resource>, String) {
    let mut out = Vec::new();
    let mut seen_names: HashSet<String> = HashSet::new();
    let mut rev = "stub".to_string();
    if let Ok(Some(bytes)) = crate::store::bytes_read_capped(RESOURCES_STORE_KEY, MAX_RESOURCES_BYTES) {
        if let Ok(parsed) = serde_json::from_slice::<Vec<Resource>>(&bytes) {
            if !parsed.is_empty() {
                rev = short_hash_str(&bytes);
                for r in parsed {
                    if !r.name.is_empty() && seen_names.insert(r.name.clone()) {
                        out.push(r);
                    }
                }
            }
        }
    }
    for stub in subset_resources() {
        if seen_names.insert(stub.name.clone()) {
            out.push(stub);
        }
    }
    (out, rev)
}

/// Counts active network, generic cosmetic, and specific cosmetic lines cheaply
/// without running the legacy dual compiler.
pub fn count_rule_breakdown(texts: &[String]) -> (i64, i64, i64) {
    let mut net = 0i64;
    let mut gen_cos = 0i64;
    let mut spec_cos = 0i64;
    for text in texts {
        for raw in text.lines() {
            let line = raw.trim();
            if line.is_empty() || line.starts_with('!') || line.starts_with('[') {
                continue;
            }
            if let Some(idx) = line.find("##") {
                if idx == 0 {
                    gen_cos += 1;
                } else {
                    spec_cos += 1;
                }
            } else if line.contains("#@#") || line.contains("#?#") {
                spec_cos += 1;
            } else {
                net += 1;
            }
        }
    }
    (net, gen_cos, spec_cos)
}

/// Builds an Engine from raw list texts (pure; tests use this too).
pub fn build_engine(texts: &[String]) -> Engine {
    let entries: Vec<(String, bool)> = texts.iter().map(|t| (t.clone(), true)).collect();
    build_engine_with_trust(&entries, subset_resources())
}

/// Builds an Engine honoring per-list trust (`PermissionMask`):
/// trusted built-in lists can authorize privileged scriptlets, whereas
/// untrusted user-added custom lists are limited to `PermissionMask::from_bits(0)`.
pub fn build_engine_with_trust(texts_and_trust: &[(String, bool)], resources: Vec<Resource>) -> Engine {
    let mut filter_set = FilterSet::new(false);
    for (text, trusted) in texts_and_trust {
        if text.trim().is_empty() {
            continue;
        }
        let opts = ParseOptions {
            format: FilterFormat::Standard,
            rule_types: RuleTypes::All,
            permissions: if *trusted {
                PermissionMask::from_bits(u8::MAX)
            } else {
                PermissionMask::from_bits(0)
            },
        };
        filter_set.add_filter_list(text.clone(), opts);
    }
    let mut engine = Engine::new_with_filter_set(filter_set);
    engine.use_resources(resources);
    engine
}

fn resolve_source_url(source_url: &str, origin_host: &str) -> String {
    let trimmed = source_url.trim();
    if trimmed.starts_with("http://") || trimmed.starts_with("https://") {
        return trimmed.to_string();
    }
    if origin_host.is_empty() {
        String::new()
    } else {
        format!("https://{origin_host}/")
    }
}

/// Pure decision mapping (Dextop action codes: 0=none, 1=allow/exception,
/// 2=block, 3=block_important), mirroring the legacy NetMatcher contract
/// that `nativeAbpMatch` and the JS shim already consume.
/// `origin_host` is a bare host ("" = first-party/unknown); the request's
/// source URL is reconstructed as `https://{origin_host}/`.
pub fn check(engine: &Engine, url: &str, origin_host: &str, req_type: &str) -> u8 {
    let source_url = resolve_source_url("", origin_host);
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
/// rewrite outcomes. `redirect_data_url` carries the exact data URL returned
/// by `adblock-rust` so distinct JS/HTML/JSON/media redirects never collapse
/// by MIME type.
pub struct DetailDecision {
    pub code: u8,
    pub redirect_name: Option<String>,
    pub redirect_mime: Option<String>,
    pub redirect_body: Option<String>,
    pub redirect_data_url: Option<String>,
    pub rewritten_url: Option<String>,
}

impl DetailDecision {
    pub fn legacy(code: u8) -> Self {
        DetailDecision {
            code,
            redirect_name: None,
            redirect_mime: None,
            redirect_body: None,
            redirect_data_url: None,
            rewritten_url: None,
        }
    }
}

fn match_subset_by_exact_data_url(data_url: &str) -> Option<&'static SubsetMeta> {
    let rest = data_url.strip_prefix("data:")?;
    let (mime, payload) = rest.split_once(";base64,")?;
    SUBSET_META
        .iter()
        .find(|m| m.mime_str == mime && subset_content_b64(m) == payload)
}

pub fn check_detail(
    engine: &Engine,
    url: &str,
    origin_host: &str,
    req_type: &str,
) -> DetailDecision {
    check_detail_full(engine, url, "", origin_host, req_type, "")
}

pub fn check_detail_full(
    engine: &Engine,
    url: &str,
    source_url: &str,
    origin_host: &str,
    req_type: &str,
    http_method: &str,
) -> DetailDecision {
    let resolved_src = resolve_source_url(source_url, origin_host);
    let method_lc = http_method.trim().to_ascii_lowercase();
    let request = match Request::new(url, &resolved_src, req_type, &method_lc) {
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
    let (redirect_name, redirect_mime, redirect_body, redirect_data_url) = match &result.redirect {
        Some(data_url) if !data_url.is_empty() => {
            if let Some(meta) = match_subset_by_exact_data_url(data_url) {
                (
                    Some(meta.name.to_string()),
                    Some(meta.mime_str.to_string()),
                    Some(subset_redirect_body(meta)),
                    Some(data_url.clone()),
                )
            } else {
                let mime = data_url
                    .strip_prefix("data:")
                    .and_then(|r| r.split_once(';'))
                    .map(|(m, _)| m.to_string());
                (Some("brave-resource".to_string()), mime, None, Some(data_url.clone()))
            }
        }
        _ => (None, None, None, None),
    };
    // Prevent infinite $removeparam redirect loops when rewritten URL equals original URL.
    let rewritten_url = result
        .rewritten_url
        .clone()
        .filter(|u| !u.is_empty() && u != url);
    DetailDecision {
        code,
        redirect_name,
        redirect_mime,
        redirect_body,
        redirect_data_url,
        rewritten_url,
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

pub fn match_detail_for_held_full(
    url: &str,
    source_url: &str,
    origin_host: &str,
    req_type: &str,
    http_method: &str,
) -> Option<DetailDecision> {
    let g = HELD.read().ok()?;
    let h = g.as_ref()?;
    Some(check_detail_full(&h.engine, url, source_url, origin_host, req_type, http_method))
}

pub fn match_for_held(url: &str, origin_host: &str, req_type: &str) -> Option<u8> {
    let g = HELD.read().ok()?;
    let h = g.as_ref()?;
    Some(check(&h.engine, url, origin_host, req_type))
}

pub fn held_meta() -> Option<BraveEngineMeta> {
    HELD.read().ok()?.as_ref().map(|h| h.meta.clone())
}

/// Static cosmetic resources for a page URL (Brave contract): selectors
/// to hide immediately, class/id exceptions, scriptlet JS (empty until
/// scriptlet templates are bundled), and the generichide flag.
pub struct CosmeticInfo {
    pub hide_selectors: Vec<String>,
    pub exceptions: Vec<String>,
    pub injected_script: String,
    pub generichide: bool,
    pub procedural_actions: Vec<String>,
}

pub fn cosmetic_info(engine: &Engine, url: &str) -> CosmeticInfo {
    let res = engine.url_cosmetic_resources(url);
    let mut hide_selectors: Vec<String> = res.hide_selectors.into_iter().collect();
    hide_selectors.sort();
    let mut exceptions: Vec<String> = res.exceptions.into_iter().collect();
    exceptions.sort();
    let mut procedural_actions: Vec<String> = res.procedural_actions.into_iter().collect();
    procedural_actions.sort();
    CosmeticInfo {
        hide_selectors,
        exceptions,
        injected_script: res.injected_script,
        generichide: res.generichide,
        procedural_actions,
    }
}

/// Wraps a bare selector as a hide rule. Entries already carrying a
/// declaration block (pure-CSS `:style()` rules flattened by the
/// engine into full rules) pass through unchanged — wrapping them
/// again would corrupt the stylesheet.
fn wrap_selector(selector: &str) -> String {
    if selector.contains('{') {
        selector.to_string()
    } else {
        format!("{selector} {{ display: none !important; }}")
    }
}

/// CSP directives for a document/subdocument request from `$csp` rules (None when
/// no directive matches).
pub fn csp_directives(engine: &Engine, url: &str) -> Option<String> {
    csp_directives_full(engine, url, url, "document", "get")
}

pub fn csp_directives_full(
    engine: &Engine,
    url: &str,
    source_url: &str,
    req_type: &str,
    http_method: &str,
) -> Option<String> {
    let src = if source_url.trim().is_empty() {
        url
    } else {
        source_url.trim()
    };
    let ty = if req_type.trim().is_empty() {
        "document"
    } else {
        req_type.trim()
    };
    let method = if http_method.trim().is_empty() {
        "get"
    } else {
        http_method.trim()
    };
    let request = Request::new(url, src, ty, &method.to_ascii_lowercase()).ok()?;
    engine.get_csp_directives(&request)
}

pub fn csp_for_held(url: &str) -> Option<String> {
    csp_for_held_full(url, url, "document", "get")
}

pub fn csp_for_held_full(
    url: &str,
    source_url: &str,
    req_type: &str,
    http_method: &str,
) -> Option<String> {
    let g = HELD.read().ok()?;
    let h = g.as_ref()?;
    csp_directives_full(&h.engine, url, source_url, req_type, http_method)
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
    // The engine returns bare selectors; wrap each as a hide rule so
    // the result is injectable CSS text.
    h.engine
        .hidden_class_id_selectors(
            classes.iter().map(|s| s.as_str()),
            ids.iter().map(|s| s.as_str()),
            &exc,
        )
        .iter()
        .map(|s| wrap_selector(s))
        .collect::<Vec<String>>()
        .join("\n")
}

/// Builds an engine from `texts` (all trusted) and holds it as the current engine
/// for `revision`; persists serialized FlatBuffer cache + purges stale caches.
pub fn build_and_hold(revision: &str, texts: &[String]) -> Option<BraveEngineMeta> {
    let trusted: Vec<(String, bool)> = texts.iter().map(|t| (t.clone(), true)).collect();
    build_and_hold_with_trust(revision, &trusted)
}

pub fn build_and_hold_with_trust(
    revision: &str,
    texts_and_trust: &[(String, bool)],
) -> Option<BraveEngineMeta> {
    let plain_texts: Vec<String> = texts_and_trust.iter().map(|(t, _)| t.clone()).collect();
    let (net_cnt, gen_cos_cnt, spec_cos_cnt) = count_rule_breakdown(&plain_texts);
    drop(plain_texts);

    let (resources, resources_rev) = load_resources_merged();
    let resources_count = resources.len();
    let engine = build_engine_with_trust(texts_and_trust, resources);
    let bytes = engine.serialize();
    let serialized_bytes = bytes.len();

    if let Some(name) = cache_name(revision, &resources_rev) {
        if crate::store::bytes_write(&name, &bytes).unwrap_or(false) {
            if let Ok(entries) = crate::store::list_prefix(LEGACY_BRAVE_PREFIX) {
                for entry in entries {
                    if entry != name {
                        let _ = crate::store::delete(&entry);
                    }
                }
            }
            if let Ok(legacy_entries) = crate::store::list_prefix(LEGACY_ABP_PREFIX) {
                for entry in legacy_entries {
                    let _ = crate::store::delete(&entry);
                }
            }
        }
    }

    let meta = BraveEngineMeta {
        revision: revision.to_string(),
        resources_count,
        resources_rev,
        serialized_bytes,
        source_count: texts_and_trust.len(),
        network_rule_count: net_cnt,
        generic_cosmetic_count: gen_cos_cnt,
        specific_cosmetic_count: spec_cos_cnt,
    };
    if let Ok(mut g) = HELD.write() {
        *g = Some(HeldEngine {
            revision: revision.to_string(),
            engine,
            meta: meta.clone(),
        });
        Some(meta)
    } else {
        None
    }
}

/// Loads the serialized cache for `revision` matching the current `resources_rev`
/// (no-op if already held for it). Returns `Some(BraveEngineMeta)` on cache hit.
pub fn load_and_hold(revision: &str) -> Option<BraveEngineMeta> {
    let (resources, resources_rev) = load_resources_merged();
    let resources_count = resources.len();
    if let Ok(g) = HELD.read() {
        if let Some(h) = g.as_ref() {
            if h.revision == revision && h.meta.resources_rev == resources_rev {
                return Some(h.meta.clone());
            }
        }
    }
    let name = cache_name(revision, &resources_rev)?;
    let bytes = crate::store::bytes_read_capped(&name, MAX_CACHE_BYTES)
        .ok()
        .flatten()?;
    let serialized_bytes = bytes.len();
    let mut engine = Engine::new_with_filter_set(FilterSet::new(false));
    if engine.deserialize(&bytes).is_err() {
        return None;
    }
    // Resources may not survive serialization; re-applying the same set is idempotent.
    engine.use_resources(resources);
    let meta = BraveEngineMeta {
        revision: revision.to_string(),
        resources_count,
        resources_rev,
        serialized_bytes,
        source_count: 0,
        network_rule_count: 0,
        generic_cosmetic_count: 0,
        specific_cosmetic_count: 0,
    };
    if let Ok(mut g) = HELD.write() {
        *g = Some(HeldEngine {
            revision: revision.to_string(),
            engine,
            meta: meta.clone(),
        });
        Some(meta)
    } else {
        None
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

    #[test]
    fn dynamic_selectors_wrapped_as_css() {
        // Engine returns bare selectors; wrap_selector must turn them
        // into injectable hide rules, leaving full rules untouched.
        let engine = build_engine(&[COSMETIC_CORPUS.to_string()]);
        let plain: HashSet<String> = HashSet::new();
        let raw =
            engine.hidden_class_id_selectors(["generic-ad"], Vec::<&str>::new(), &plain);
        let wrapped: Vec<String> = raw.iter().map(|s| wrap_selector(s)).collect();
        assert!(
            wrapped
                .iter()
                .any(|css| css.contains(".generic-ad { display: none !important; }")),
            "wrapped={wrapped:?}"
        );
        assert_eq!(
            wrap_selector(".x { color: red; }"),
            ".x { color: red; }"
        );
    }

    #[test]
    fn style_and_procedural_representation() {
        let corpus = "\
example.com##.banner:style(margin: 0px)\n\
example.com##.promo:has-text(Sponsored)\n";
        let engine = build_engine(&[corpus.to_string()]);
        let info = cosmetic_info(&engine, "https://example.com/page");
        // :style() may surface as full CSS rules via the dynamic
        // class/id path rather than in hide_selectors/procedural.
        let exc: HashSet<String> = info.exceptions.iter().cloned().collect();
        let styles =
            engine.hidden_class_id_selectors(["banner"], Vec::<&str>::new(), &exc);
        let joined = info
            .hide_selectors
            .iter()
            .chain(info.procedural_actions.iter())
            .chain(styles.iter())
            .cloned()
            .collect::<Vec<String>>()
            .join("\n");
        assert!(joined.contains("margin"), "joined={joined}");
        assert!(
            info.procedural_actions.iter().any(|a| a.contains("Sponsored")),
            "procedural={:?}",
            info.procedural_actions
        );
    }

    #[test]
    fn csp_directives_match() {
        let engine =
            build_engine(&["||example.com^$csp=script-src 'none'\n".to_string()]);
        let csp = csp_directives(&engine, "https://example.com/page")
            .expect("csp directives for example.com document");
        assert!(csp.contains("script-src"), "csp={csp}");
        assert!(csp_directives(&engine, "https://other.site/page").is_none());
    }

    #[test]
    fn redirect_alias_and_mp4_subset() {
        let corpus = "\
||ads.example.com^$redirect=noopjs\n\
||v.example.com^$redirect=noopmp4-1s\n";
        let engine = build_engine(&[corpus.to_string()]);
        let d = check_detail(&engine, "https://ads.example.com/x.js", "news.site", "script");
        assert_eq!(d.redirect_name.as_deref(), Some("noop.js"));
        let m = check_detail(&engine, "https://v.example.com/v.mp4", "news.site", "media");
        assert_eq!(m.redirect_name.as_deref(), Some("noopmp4-1s"));
        assert_eq!(m.redirect_mime.as_deref(), Some("video/mp4"));
        assert!(m.redirect_body.unwrap_or_default().starts_with("AAAAHGZ0eXB"));
    }

    #[test]
    fn distinct_js_redirects_do_not_collapse_by_mime() {
        let res_a = Resource {
            name: "alpha.js".to_string(),
            aliases: vec![],
            kind: ResourceType::Mime(MimeType::ApplicationJavascript),
            content: base64_encode(b"window.__alpha = 1;"),
            dependencies: vec![],
            permission: PermissionMask::default(),
        };
        let res_b = Resource {
            name: "beta.js".to_string(),
            aliases: vec![],
            kind: ResourceType::Mime(MimeType::ApplicationJavascript),
            content: base64_encode(b"window.__beta = 2;"),
            dependencies: vec![],
            permission: PermissionMask::default(),
        };
        let rules = "\
||a.example.com/a.js$script,redirect=alpha.js\n\
||b.example.com/b.js$script,redirect=beta.js\n";
        let engine = build_engine_with_trust(&[(rules.to_string(), true)], vec![res_a, res_b]);
        let da = check_detail_full(&engine, "https://a.example.com/a.js", "https://news.site/p", "news.site", "script", "GET");
        let db = check_detail_full(&engine, "https://b.example.com/b.js", "https://news.site/p", "news.site", "script", "GET");
        let ua = da.redirect_data_url.expect("alpha data url");
        let ub = db.redirect_data_url.expect("beta data url");
        assert_ne!(ua, ub, "distinct JS redirects must not collapse into noop.js");
        assert!(ua.contains(&base64_encode(b"window.__alpha = 1;")));
        assert!(ub.contains(&base64_encode(b"window.__beta = 2;")));
    }

    #[test]
    fn permission_mask_blocks_privileged_scriptlet_from_untrusted_list() {
        let priv_res = Resource {
            name: "priv-test.js".to_string(),
            aliases: vec![],
            kind: ResourceType::Template,
            content: base64_encode(b"window.__priv = true;"),
            dependencies: vec![],
            permission: PermissionMask::from_bits(1),
        };
        let rule = "example.com##+js(priv-test)\n";
        let untrusted = build_engine_with_trust(&[(rule.to_string(), false)], vec![priv_res.clone()]);
        assert!(
            cosmetic_info(&untrusted, "https://example.com/").injected_script.is_empty(),
            "untrusted list must not inject privileged scriptlet"
        );
        let trusted = build_engine_with_trust(&[(rule.to_string(), true)], vec![priv_res]);
        assert!(
            trusted.url_cosmetic_resources("https://example.com/").injected_script.contains("__priv"),
            "trusted list should inject scriptlet"
        );
    }

    #[test]
    fn csp_subframe_and_removeparam_loop_guard() {
        // adblock-rust rejects $csp combined with content-type options (CspWithContentType);
        // $csp implicitly applies to document and subdocument/sub_frame requests only.
        let rules = "\
||embed.example.com^$csp=default-src 'none'\n\
||p.example.com^$removeparam=utm_source\n";
        let engine = build_engine(&[rules.to_string()]);
        let csp = csp_directives_full(&engine, "https://embed.example.com/f", "https://news.site/", "sub_frame", "GET");
        assert!(csp.unwrap_or_default().contains("default-src"));
        assert!(csp_directives_full(&engine, "https://embed.example.com/f.js", "https://news.site/", "script", "GET").is_none());
        let clean = check_detail_full(&engine, "https://p.example.com/a?keep=1", "https://p.example.com/", "p.example.com", "document", "GET");
        assert!(clean.rewritten_url.is_none(), "unchanged URL must not self-redirect");
    }
}
