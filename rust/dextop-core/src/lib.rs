//! Dextop Rust core: all pure logic ported from the Kotlin Dextop browser,
//! exposed to the Android shell over JNI as a single JSON-in/JSON-out
//! dispatcher (`RustCore.nativeCall(method, argsJson) -> resultJson`).
//!
//! On error the result JSON is `{"error": "..."}`. Byte arrays cross the
//! boundary base64-encoded. Stateful objects (PiecePicker) are referenced
//! by opaque i64 handles owned by a process-wide registry.

pub mod abp_engine;
pub mod abp_matcher;
pub mod archiver;
pub mod brave_engine;
pub mod adblock;
pub mod clearurls;
pub mod dark_fixes;
pub mod dark_mode;
pub mod dex;
pub mod dl_coding;
pub mod dl_limiter;
pub mod dl_mirrors;
pub mod dl_naming;
pub mod dl_planner;
pub mod dl_repair;
pub mod dl_state;
pub mod dl_verify;
pub mod download_planner;
pub mod downloader;
pub mod files;
pub mod fingerprint;
pub mod http_io;
pub mod indie_wiki;
pub mod logging;
pub mod mcp;
pub mod mcp_listener;
pub mod media_dash;
pub mod media_hls;
pub mod media_yt;
pub mod perf;
pub mod upcall;
pub mod profile;
pub mod proxy_listener;
pub mod qr;
pub mod relay_listener;
pub mod repo;
pub mod search_filter;
pub mod sha1;
pub mod sha256;
pub mod sponsorblock;
pub mod store;
pub mod tabs;
pub mod timezones;
pub mod torrent;
pub mod torrent_dht;
pub mod torrent_extras;
pub mod torrent_session;
pub mod update;
pub mod url_resolver;
pub mod url_rewriter;
pub mod vault;
pub mod workspace;
pub mod yt_enhance;

pub const CORE_VERSION: &str = "1.15.6";

#[global_allocator]
static GLOBAL: mimalloc::MiMalloc = mimalloc::MiMalloc;

const MAX_PICKER_PIECES: usize = torrent::MAX_PIECES;
const MAX_PICKER_HANDLES: usize = 64;
const MAX_BINARY_PAYLOAD: usize = 64 * 1024 * 1024;
const MAX_JSON_DEPTH: usize = 64;

/// Configures mimalloc for Android RSS hygiene (decommit freed pages immediately
/// instead of retaining idle slab arenas) and forces collection on demand.
fn configure_allocator_for_android() {
    // Verified against libmimalloc-sys 0.1.49 c_src/mimalloc/v3/include/mimalloc.h.
    const MI_OPTION_PURGE_DECOMMITS: libmimalloc_sys::mi_option_t = 5;
    const MI_OPTION_PURGE_DELAY: libmimalloc_sys::mi_option_t = 15;
    const MI_OPTION_ARENA_PURGE_MULT: libmimalloc_sys::mi_option_t = 24;
    static CONFIGURED: std::sync::Once = std::sync::Once::new();
    CONFIGURED.call_once(|| unsafe {
        libmimalloc_sys::mi_option_set(MI_OPTION_PURGE_DECOMMITS, 1);
        libmimalloc_sys::mi_option_set(MI_OPTION_PURGE_DELAY, 100);
        libmimalloc_sys::mi_option_set(MI_OPTION_ARENA_PURGE_MULT, 1);
    });
}

pub fn trim_allocator_memory(force: bool) {
    configure_allocator_for_android();
    unsafe {
        libmimalloc_sys::mi_collect(force);
    }
}

use std::collections::{HashMap, HashSet};
use std::sync::atomic::{AtomicI64, Ordering};
use std::sync::{Arc, Mutex, OnceLock};

use serde_json::{json, Value};

use torrent::{BencodeValue, PiecePicker};

// --- base64 (standard alphabet, with padding) -------------------------------

const B64: &[u8; 64] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";

pub fn b64_encode(data: &[u8]) -> String {
    let mut out = String::with_capacity((data.len() + 2) / 3 * 4);
    for chunk in data.chunks(3) {
        let b = [chunk[0], *chunk.get(1).unwrap_or(&0), *chunk.get(2).unwrap_or(&0)];
        out.push(B64[(b[0] >> 2) as usize] as char);
        out.push(B64[(((b[0] & 0x3) << 4) | (b[1] >> 4)) as usize] as char);
        if chunk.len() > 1 {
            out.push(B64[(((b[1] & 0xF) << 2) | (b[2] >> 6)) as usize] as char);
        } else {
            out.push('=');
        }
        if chunk.len() > 2 {
            out.push(B64[(b[2] & 0x3F) as usize] as char);
        } else {
            out.push('=');
        }
    }
    out
}

fn b64_val(c: u8) -> Option<u8> {
    match c {
        b'A'..=b'Z' => Some(c - b'A'),
        b'a'..=b'z' => Some(c - b'a' + 26),
        b'0'..=b'9' => Some(c - b'0' + 52),
        b'+' => Some(62),
        b'/' => Some(63),
        _ => None,
    }
}

pub fn b64_decode(s: &str) -> Result<Vec<u8>, String> {
    let clean_cow: std::borrow::Cow<'_, [u8]> = if s.bytes().any(|b| b.is_ascii_whitespace()) {
        std::borrow::Cow::Owned(s.bytes().filter(|b| !b.is_ascii_whitespace()).collect())
    } else {
        std::borrow::Cow::Borrowed(s.as_bytes())
    };
    let clean = clean_cow.as_ref();
    if clean.len() % 4 != 0 {
        return Err("invalid base64 length".to_string());
    }
    let num_chunks = clean.len() / 4;
    let mut out = Vec::with_capacity(num_chunks * 3);
    for (ci, chunk) in clean.chunks(4).enumerate() {
        let is_last = ci + 1 == num_chunks;
        let pad = match (chunk[2] == b'=', chunk[3] == b'=') {
            (false, false) => 0,
            (false, true) => 1,
            (true, true) => 2,
            (true, false) => return Err("invalid base64 padding".to_string()),
        };
        if pad > 0 && !is_last {
            return Err("invalid base64 padding".to_string());
        }
        let mut vals = [0u8; 4];
        for i in 0..(4 - pad) {
            vals[i] = b64_val(chunk[i]).ok_or("invalid base64 character")?;
        }
        if pad == 1 && (vals[2] & 0x03) != 0 {
            return Err("non-zero base64 padding bits".to_string());
        }
        if pad == 2 && (vals[1] & 0x0F) != 0 {
            return Err("non-zero base64 padding bits".to_string());
        }
        out.push((vals[0] << 2) | (vals[1] >> 4));
        if pad < 2 {
            out.push(((vals[1] & 0xF) << 4) | (vals[2] >> 2));
        }
        if pad < 1 {
            out.push(((vals[2] & 0x3) << 6) | vals[3]);
        }
    }
    Ok(out)
}

// --- argument helpers ---------------------------------------------------------

fn arg_str(args: &Value, key: &str) -> Result<String, String> {
    args.get(key)
        .and_then(|v| v.as_str())
        .map(|s| s.to_string())
        .ok_or_else(|| format!("missing string arg: {key}"))
}
fn arg_opt_str(args: &Value, key: &str) -> Option<String> {
    args.get(key).and_then(|v| v.as_str()).map(|s| s.to_string())
}
fn arg_i64(args: &Value, key: &str) -> Result<i64, String> {
    args.get(key)
        .and_then(|v| v.as_i64())
        .ok_or_else(|| format!("missing int arg: {key}"))
}
fn arg_i64_default(args: &Value, key: &str, default: i64) -> i64 {
    args.get(key).and_then(|v| v.as_i64()).unwrap_or(default)
}
fn arg_non_neg_usize(args: &Value, key: &str, default: Option<i64>) -> Result<usize, String> {
    let raw = match default {
        Some(d) => arg_i64_default(args, key, d),
        None => arg_i64(args, key)?,
    };
    if raw < 0 {
        return Err(format!("{key} must be non-negative: {raw}"));
    }
    usize::try_from(raw).map_err(|_| format!("{key} out of range: {raw}"))
}
fn arg_u16_port(
    args: &Value,
    key: &str,
    default: Option<i64>,
    allow_zero: bool,
) -> Result<u16, String> {
    let raw = match default {
        Some(d) => arg_i64_default(args, key, d),
        None => arg_i64(args, key)?,
    };
    let min = if allow_zero { 0 } else { 1 };
    if raw < min || raw > u16::MAX as i64 {
        return Err(format!("invalid port {key}: {raw}"));
    }
    Ok(raw as u16)
}
fn arg_bool(args: &Value, key: &str) -> bool {
    args.get(key).and_then(|v| v.as_bool()).unwrap_or(false)
}
fn arg_str_set(args: &Value, key: &str) -> HashSet<String> {
    args.get(key)
        .and_then(|v| v.as_array())
        .map(|arr| {
            arr.iter()
                .filter_map(|v| v.as_str().map(|s| s.to_string()))
                .collect()
        })
        .unwrap_or_default()
}
fn arg_str_vec(args: &Value, key: &str) -> Vec<String> {
    args.get(key)
        .and_then(|v| v.as_array())
        .map(|arr| {
            arr.iter()
                .filter_map(|v| v.as_str().map(|s| s.to_string()))
                .collect()
        })
        .unwrap_or_default()
}

fn arg_obj(args: &Value, key: &str) -> Result<Value, String> {
    args.get(key)
        .cloned()
        .ok_or_else(|| format!("missing arg: {key}"))
}
fn opt_str_value(v: Option<String>) -> Value {
    match v {
        Some(s) => Value::String(s),
        None => Value::Null,
    }
}

// --- PiecePicker registry -------------------------------------------------------

fn pickers() -> &'static Mutex<rustc_hash::FxHashMap<i64, Arc<PiecePicker>>> {
    static PICKERS: OnceLock<Mutex<rustc_hash::FxHashMap<i64, Arc<PiecePicker>>>> =
        OnceLock::new();
    PICKERS.get_or_init(|| Mutex::new(rustc_hash::FxHashMap::default()))
}
static NEXT_HANDLE: AtomicI64 = AtomicI64::new(1);

fn get_picker(args: &Value) -> Result<Arc<PiecePicker>, String> {
    let handle = arg_i64(args, "handle")?;
    pickers()
        .lock()
        .map_err(|_| "picker registry poisoned".to_string())?
        .get(&handle)
        .cloned()
        .ok_or_else(|| "unknown picker handle".to_string())
}

// --- bencode JSON tree conversion ------------------------------------------------

fn tree_from_json(v: &Value) -> Result<BencodeValue, String> {
    tree_from_json_depth(v, 0)
}

fn tree_from_json_depth(v: &Value, depth: usize) -> Result<BencodeValue, String> {
    if depth > MAX_JSON_DEPTH {
        return Err("bencode tree nesting too deep".to_string());
    }
    let t = v.get("t").and_then(|x| x.as_str()).unwrap_or("");
    match t {
        "i" => Ok(BencodeValue::Int(v.get("v").and_then(|x| x.as_i64()).unwrap_or(0))),
        "b" => {
            let b64 = v.get("b64").and_then(|x| x.as_str()).unwrap_or("");
            Ok(BencodeValue::Bytes(b64_decode(b64)?))
        }
        "s" => Ok(BencodeValue::Bytes(
            v.get("v").and_then(|x| x.as_str()).unwrap_or("").as_bytes().to_vec(),
        )),
        "l" => {
            let items = v
                .get("v")
                .and_then(|x| x.as_array())
                .ok_or("list tree needs v[]")?;
            let mut out = Vec::with_capacity(items.len());
            for item in items {
                out.push(tree_from_json_depth(item, depth + 1)?);
            }
            Ok(BencodeValue::List(out))
        }
        "d" => {
            let obj = v
                .get("v")
                .and_then(|x| x.as_object())
                .ok_or("dict tree needs v{}")?;
            let mut out = Vec::with_capacity(obj.len());
            for (k, val) in obj {
                out.push((k.clone(), tree_from_json_depth(val, depth + 1)?));
            }
            Ok(BencodeValue::Dict(out))
        }
        other => Err(format!("unknown bencode tree tag: {other}")),
    }
}

fn tree_to_json(value: &BencodeValue) -> Value {
    tree_to_json_depth(value, 0)
}

fn tree_to_json_depth(value: &BencodeValue, depth: usize) -> Value {
    if depth > MAX_JSON_DEPTH {
        return Value::Null;
    }
    match value {
        BencodeValue::Int(n) => json!({"t": "i", "v": n}),
        BencodeValue::Bytes(b) => json!({"t": "b", "b64": b64_encode(b)}),
        BencodeValue::List(items) => {
            json!({"t": "l", "v": items.iter().map(|it| tree_to_json_depth(it, depth + 1)).collect::<Vec<_>>()})
        }
        BencodeValue::Dict(entries) => {
            let mut obj = serde_json::Map::with_capacity(entries.len());
            for (k, v) in entries {
                obj.insert(k.clone(), tree_to_json_depth(v, depth + 1));
            }
            json!({"t": "d", "v": obj})
        }
    }
}

pub(crate) fn metainfo_to_json(meta: &torrent::TorrentMetainfo) -> Value {
    json!({
        "infoHashHex": sha1::to_hex(&meta.info_hash),
        "name": meta.name,
        "pieceLength": meta.piece_length,
        "pieceHashesHex": meta.piece_hashes.iter().map(|h| sha1::to_hex(h)).collect::<Vec<_>>(),
        "files": meta.files.iter().map(|f| json!({
            "path": f.path, "length": f.length, "offset": f.offset
        })).collect::<Vec<_>>(),
        "announce": opt_str_value(meta.announce.clone()),
        "announceList": meta.announce_list,
        "infoTree": tree_to_json(&BencodeValue::Dict(meta.info_dict.clone())),
    })
}

fn remote_info_to_json(info: &update::RemoteVersionInfo) -> Value {
    json!({
        "versionName": info.version_name,
        "versionCode": info.version_code,
        "tag": info.tag,
        "apkUrl": info.apk_url,
        "sha256Url": info.sha256_url,
        "releaseNotes": info.release_notes,
        "publishedAt": info.published_at,
        "geckoviewVersion": info.geckoview_version,
    })
}

fn remote_info_from_json(v: &Value) -> update::RemoteVersionInfo {
    update::RemoteVersionInfo {
        version_name: v.get("versionName").and_then(|x| x.as_str()).unwrap_or("").to_string(),
        version_code: v.get("versionCode").and_then(|x| x.as_i64()).unwrap_or(0),
        tag: v.get("tag").and_then(|x| x.as_str()).unwrap_or("").to_string(),
        apk_url: v.get("apkUrl").and_then(|x| x.as_str()).unwrap_or("").to_string(),
        sha256_url: v.get("sha256Url").and_then(|x| x.as_str()).unwrap_or("").to_string(),
        release_notes: v.get("releaseNotes").and_then(|x| x.as_str()).unwrap_or("").to_string(),
        published_at: v.get("publishedAt").and_then(|x| x.as_str()).unwrap_or("").to_string(),
        geckoview_version: v.get("geckoviewVersion").and_then(|x| x.as_str()).unwrap_or("").to_string(),
    }
}

// --- torrent session bridge ---------------------------------------------------

fn session_create_args(
    args: &Value,
    metainfo_bytes: Option<Vec<u8>>,
) -> Result<torrent_session::CreateArgs, String> {
    Ok(torrent_session::CreateArgs {
        info_hash_hex: arg_str(args, "infoHashHex")?,
        peer_id_hex: arg_opt_str(args, "peerIdHex"),
        root_dir: arg_str(args, "rootDir")?,
        listen_port: arg_u16_port(args, "listenPort", Some(6881), true)?,
        magnet_display_name: arg_opt_str(args, "magnetDisplayName"),
        trackers: arg_str_vec(args, "trackers"),
        wanted_files: i64_array_arg(args, "wantedFiles"),
        files_confirmed: arg_bool(args, "filesConfirmed"),
        seed_after_complete: arg_bool(args, "seedAfterComplete"),
        metainfo_bytes,
    })
}

fn session_or_err(id: &str) -> Result<std::sync::Arc<torrent_session::SessionInner>, String> {
    torrent_session::get_session(id).ok_or_else(|| "unknown torrent session".to_string())
}

fn abp_held_meta_json(meta: &abp_engine::HeldMeta) -> Value {
    json!({
        "revision": meta.revision,
        "networkRuleCount": meta.network_rule_count,
        "genericCosmeticCount": meta.generic_cosmetic_count,
        "specificCosmeticCount": meta.specific_cosmetic_count,
        "formatVersion": meta.format_version,
        "rawNetworkRules": meta.raw_network_rules,
        "fallbackCount": meta.fallback_count,
        "plainFallbackCount": meta.plain_fallback_count,
        "cssValidated": meta.css_validated,
    })
}

fn abp_snapshot_json(compiled: &abp_engine::CompiledSnapshot) -> Value {
    let pairs_json = |pairs: &[(String, Vec<String>)]| {
        pairs
            .iter()
            .map(|(d, sels)| json!([d, sels]))
            .collect::<Vec<_>>()
    };
    json!({
        "compiledNetworkTsv": compiled.compiled_network_tsv,
        "genericSelectorsText": compiled.generic_selectors_text,
        "networkRuleCount": compiled.network_rule_count,
        "genericCosmeticCount": compiled.generic_cosmetic_count,
        "specificCosmeticCount": compiled.specific_cosmetic_count,
        "specificRulesByDomain": pairs_json(&compiled.specific_rules_by_domain),
        "specificExceptionsByDomain": pairs_json(&compiled.specific_exceptions_by_domain),
        "excludedRulesByDomain": pairs_json(&compiled.excluded_rules_by_domain),
        "globalCosmeticExceptions": compiled.global_cosmetic_exceptions,
        "specificCssByDomain": [],
        "formatVersion": compiled.format_version,
        "rawNetworkRules": compiled.raw_network_rules,
        "fallbackCount": compiled.fallback_count,
        "plainFallbackCount": compiled.plain_fallback_count,
    })
}

// --- dispatch ---------------------------------------------------------------------

pub fn dispatch(method: &str, args: &Value) -> Result<Value, String> {
    match method {
        "core.version" => {
            configure_allocator_for_android();
            Ok(json!({
                "version": CORE_VERSION,
                "core": "dextop-core/1.0.0",
            }))
        }
        "core.trimMemory" => {
            trim_allocator_memory(arg_bool(args, "force"));
            Ok(json!({"ok": true}))
        }

        // Store (Rust-owned persistence; see store.rs)
        "store.init" => Ok(json!({"result": store::init(&arg_str(args, "dir")?)})),

        "files.rankEntries" => {
            let entries: Vec<files::FileEntry> = args
                .get("entries")
                .and_then(|v| v.as_array())
                .map(|arr| {
                    arr.iter()
                        .filter_map(|v| serde_json::from_value(v.clone()).ok())
                        .collect()
                })
                .unwrap_or_default();
            let mime_types = arg_str_vec(args, "mimeTypes");
            let query = arg_opt_str(args, "query").unwrap_or_default();
            let sort_raw = arg_opt_str(args, "sort").unwrap_or_default();
            let offset = arg_i64_default(args, "offset", 0).max(0) as usize;
            let limit = arg_i64_default(args, "limit", 50).max(0) as usize;
            let (page, total) = files::rank_entries(
                entries,
                &mime_types,
                &query,
                files::SortMode::parse(&sort_raw),
                offset,
                limit,
            );
            Ok(json!({
                "entries": page.iter().map(|e| json!({
                    "name": e.name,
                    "size": e.size,
                    "mime": e.mime,
                    "modifiedMs": e.modified_ms,
                    "uri": e.uri,
                })).collect::<Vec<_>>(),
                "total": total,
            }))
        }
        "files.normalizePath" => {
            let path = arg_opt_str(args, "path").unwrap_or_default();
            let candidates = files::normalize_pasted_path(&path);
            Ok(json!({"candidates": candidates}))
        }
        "files.statPath" => {
            let path = arg_opt_str(args, "path").unwrap_or_default();
            Ok(files::stat_path(&path))
        }
        "files.importToCache" => {
            let path = arg_opt_str(args, "path").unwrap_or_default();
            let cache_dir = arg_opt_str(args, "cacheDir").unwrap_or_default();
            let dest = files::import_to_cache(&path, &cache_dir)?;
            Ok(json!({"path": dest}))
        }
        "files.cleanupCache" => {
            let dir = arg_str(args, "dir")?;
            let max_age_ms = arg_i64_default(args, "maxAgeMs", files::STAGE_MAX_AGE_MS as i64).max(0) as u64;
            let max_bytes = arg_i64_default(args, "maxBytes", files::MAX_STAGE_BYTES as i64).max(0) as u64;
            Ok(json!({"removed": files::cleanup_cache(&dir, max_age_ms, max_bytes) as i64}))
        }
        "files.uniqueDestPath" => {
            let dir = arg_str(args, "dir")?;
            let name = arg_str(args, "name")?;
            Ok(json!({"path": files::unique_dest_path(&dir, &name)}))
        }
        "files.normalizeUploadMimes" => {
            let raw = arg_str_vec(args, "mimeTypes");
            let (mimes, fallback_any) = files::normalize_upload_mime_types(&raw);
            Ok(json!({"mimeTypes": mimes, "fallbackAny": fallback_any}))
        }
        "files.classifyUploadPrompt" => {
            let raw = arg_str_vec(args, "mimeTypes");
            let capture = arg_i64_default(args, "capture", 0) as i32;
            let prompt_type = arg_i64_default(args, "promptType", 0) as i32;
            let plan = files::classify_upload_prompt(&raw, capture, prompt_type);
            Ok(serde_json::to_value(plan).unwrap_or_else(|_| json!({})))
        }
        "files.sanitizeUploadFilename" => {
            let name = arg_opt_str(args, "name").unwrap_or_default();
            let mime = arg_opt_str(args, "mime").unwrap_or_default();
            Ok(json!({"name": files::sanitize_upload_filename(&name, &mime)}))
        }
        "files.extractPastePath" => {
            let text = arg_opt_str(args, "text").unwrap_or_default();
            Ok(json!({"path": opt_str_value(files::extract_paste_path_text(&text))}))
        }
        "files.extensionForMime" => {
            let mime = arg_opt_str(args, "mime").unwrap_or_default();
            Ok(json!({"ext": files::extension_for_mime(&mime)}))
        }
        "files.mimeForExtension" => {
            let name = arg_opt_str(args, "name").unwrap_or_default();
            Ok(json!({"mime": files::mime_for_extension(&name)}))
        }
        "perf.classifyPage" => {
            let url = arg_opt_str(args, "url").unwrap_or_default();
            let is_top = arg_bool(args, "isTopFrame");
            let policy = perf::classify_page(&url, is_top);
            Ok(serde_json::to_value(policy).unwrap_or_else(|_| json!({})))
        }
        "perf.extensionConfig" => Ok(perf::extension_perf_config_json()),
        "perf.geckoPrefs" => {
            let prefs = match args.get("totalMemMb").and_then(|v| v.as_i64()) {
                Some(mb) if mb > 0 => perf::gecko_perf_prefs_for_ram(mb),
                _ => perf::gecko_perf_prefs(),
            };
            Ok(json!({"prefs": prefs}))
        }
        "store.read" => {
            let name = arg_str(args, "name")?;
            Ok(json!({"json": store::doc_read(&name)?}))
        }
        "store.write" => {
            let name = arg_str(args, "name")?;
            let doc = args.get("json").cloned().unwrap_or(Value::Null);
            Ok(json!({"result": store::doc_write(&name, &doc)?}))
        }
        "store.stat" => {
            let name = arg_str(args, "name")?;
            store::stat_json(&name)
        }
        "store.delete" => {
            let name = arg_str(args, "name")?;
            Ok(json!({"result": store::delete(&name)?}))
        }
        "store.importFile" => {
            let name = arg_str(args, "name")?;
            let path = arg_str(args, "path")?;
            Ok(json!({"result": store::import_file(&name, &path)?}))
        }

        // URL
        "url.rewriteDesktop" => Ok(json!({
            "url": url_rewriter::rewrite_to_desktop_if_needed(&arg_str(args, "url")?)
        })),
        "url.resolveInput" => Ok(json!({
            "url": url_resolver::resolve_input(&arg_str(args, "input")?, &arg_str(args, "template")?)
        })),
        "url.resolveNewTab" => Ok(json!({
            "url": url_resolver::resolve_new_tab_page_url(&arg_str(args, "input")?)
        })),
        "url.displayHost" => Ok(json!({
            "host": url_resolver::display_host(arg_opt_str(args, "url").as_deref())
        })),
        "url.isBlankNewTab" => Ok(json!({
            "result": url_resolver::is_blank_new_tab_url(arg_opt_str(args, "url").as_deref())
        })),
        "url.stripTrackingParams" => {
            let (cleaned, _) = clearurls::clean_url(&arg_str(args, "url")?, true);
            Ok(json!({ "url": cleaned }))
        }
        "clearurls.reload" => Ok(json!({ "providers": clearurls::reload_from_store() })),
        "clearurls.stats" => Ok(clearurls::stats()),
        "clearurls.clean" => {
            let strip_ref = args
                .get("stripReferrals")
                .and_then(|v| v.as_bool())
                .unwrap_or(true);
            let (cleaned, removed) = clearurls::clean_url(&arg_str(args, "url")?, strip_ref);
            Ok(json!({ "url": cleaned, "removed": removed }))
        }
        "dark.reloadFixes" => {
            let (sites, fixes) = dark_fixes::reload_from_store();
            Ok(json!({ "darkSites": sites, "fixes": fixes }))
        }
        "dark.siteFix" => {
            let fix = dark_fixes::lookup(&arg_str(args, "host")?);
            Ok(json!({
                "isDarkSite": fix.is_dark_site,
                "invert": fix.invert,
                "ignoreInlineStyle": fix.ignore_inline_style,
                "ignoreImageAnalysis": fix.ignore_image_analysis,
                "css": fix.css,
            }))
        }
        "yt.rydVotes" => {
            let vid = arg_str(args, "videoId")?;
            match yt_enhance::fetch_ryd_votes(&vid)? {
                Some(v) => Ok(json!({ "ok": true, "votes": v })),
                None => Ok(json!({ "ok": true, "votes": Value::Null })),
            }
        }
        "yt.dearrowBranding" => {
            let vid = arg_str(args, "videoId")?;
            match yt_enhance::fetch_dearrow_branding(&vid)? {
                Some(b) => Ok(json!({ "ok": true, "branding": b })),
                None => Ok(json!({ "ok": true, "branding": Value::Null })),
            }
        }
        "media.ytExtract" => {
            let url = arg_str(args, "url")?;
            let cookie = arg_opt_str(args, "cookie").unwrap_or_default();
            let res = media_yt::extract(&url, &cookie)?;
            serde_json::to_value(res).map_err(|e| e.to_string())
        }
        "media.hlsParse" => {
            let url = arg_str(args, "url")?;
            let hdrs = parse_header_pairs(args);
            let res = media_hls::fetch_and_parse(&url, &hdrs)?;
            serde_json::to_value(res).map_err(|e| e.to_string())
        }
        "media.hlsDownload" => {
            let url = arg_str(args, "url")?;
            let out_path = arg_str(args, "outputPath")?;
            let hdrs = parse_header_pairs(args);
            let (segs, bytes) = media_hls::download_hls(&url, &out_path, &hdrs)?;
            Ok(json!({ "ok": true, "segments": segs, "bytes": bytes }))
        }
        "media.dashParse" => {
            let url = arg_str(args, "url")?;
            let hdrs = parse_header_pairs(args);
            let res = media_dash::fetch_and_parse(&url, &hdrs)?;
            serde_json::to_value(res).map_err(|e| e.to_string())
        }
        "media.dashDownload" => {
            let track_v = args.get("track").ok_or_else(|| "missing `track`".to_string())?;
            let out_path = arg_str(args, "outputPath")?;
            let hdrs = parse_header_pairs(args);
            let track = media_dash::DashTrack {
                id: track_v.get("id").and_then(|v| v.as_str()).unwrap_or("").to_string(),
                mime_type: track_v.get("mime_type").and_then(|v| v.as_str()).unwrap_or("").to_string(),
                codecs: track_v.get("codecs").and_then(|v| v.as_str()).unwrap_or("").to_string(),
                width: track_v.get("width").and_then(|v| v.as_i64()).unwrap_or(0),
                height: track_v.get("height").and_then(|v| v.as_i64()).unwrap_or(0),
                bandwidth: track_v.get("bandwidth").and_then(|v| v.as_i64()).unwrap_or(0),
                base_url: track_v.get("base_url").and_then(|v| v.as_str()).map(|s| s.to_string()),
                init_url: track_v.get("init_url").and_then(|v| v.as_str()).map(|s| s.to_string()),
                media_template: track_v.get("media_template").and_then(|v| v.as_str()).map(|s| s.to_string()),
                start_number: track_v.get("start_number").and_then(|v| v.as_i64()).unwrap_or(1),
                label: track_v.get("label").and_then(|v| v.as_str()).unwrap_or("").to_string(),
            };
            let max_segs = args.get("maxSegments").and_then(|v| v.as_u64()).unwrap_or(600) as usize;
            let bytes = media_dash::download_track(&track, &out_path, &hdrs, max_segs)?;
            Ok(json!({ "ok": true, "bytes": bytes }))
        }
        "torrent.dhtGetPeers" => {
            let hex = arg_str(args, "infoHashHex")?;
            let raw = hex_decode(&hex).ok_or_else(|| "invalid infoHashHex".to_string())?;
            if raw.len() != 20 {
                return Err("infoHashHex must be 20 bytes".to_string());
            }
            let mut ih = [0u8; 20];
            ih.copy_from_slice(&raw);
            let timeout_ms = args
                .get("timeoutMs")
                .and_then(|v| v.as_u64())
                .unwrap_or(5000)
                .clamp(500, 15_000);
            let peers = torrent_dht::get_peers(&ih, std::time::Duration::from_millis(timeout_ms))?;
            Ok(json!({
                "peers": peers.into_iter().map(|(ip, port)| json!({"ip": ip, "port": port})).collect::<Vec<_>>()
            }))
        }
        "torrent.blocklistLoad" => Ok(json!({
            "ranges": torrent_extras::load_blocklist_text(&arg_str(args, "text")?)
        })),
        "torrent.blocklistCheck" => Ok(json!({
            "blocked": torrent_extras::is_ip_blocked(&arg_str(args, "ip")?)
        })),
        "torrent.publicTrackers" => Ok(json!({
            "trackers": torrent_extras::PUBLIC_TRACKERS
        })),
        "torrent.parseRss" => {
            let xml = arg_str(args, "xml")?;
            let filter = arg_opt_str(args, "filterRegex");
            Ok(json!({
                "items": torrent_extras::parse_rss_items(&xml, filter.as_deref())
            }))
        }
        "torrent.scanWatchDir" => {
            let dir = arg_str(args, "dir")?;
            Ok(json!({
                "files": torrent_extras::scan_watch_dir(std::path::Path::new(&dir))
            }))
        }
        "vault.openAndQuery" => {
            let path = arg_str(args, "path")?;
            let password = arg_str(args, "password")?;
            let query = arg_opt_str(args, "query").unwrap_or_default();
            let entries = vault::open_and_query(&path, &password, &query)?;
            Ok(json!({ "entries": entries }))
        }
        "vault.totp" => {
            let otp = arg_str(args, "otp")?;
            let now = std::time::SystemTime::now()
                .duration_since(std::time::UNIX_EPOCH)
                .map(|d| d.as_secs())
                .unwrap_or(0);
            match vault::totp_from_otp_field(&otp, now) {
                Some((code, remaining)) => Ok(json!({ "ok": true, "code": code, "remainingSec": remaining })),
                None => Ok(json!({ "ok": false })),
            }
        }
        "archive.saveSingleHtml" => {
            let url = arg_str(args, "url")?;
            let html_override = arg_opt_str(args, "html");
            let strip_scripts = args.get("stripScripts").and_then(|v| v.as_bool()).unwrap_or(true);
            let res = archiver::archive_page(&url, html_override.as_deref(), strip_scripts)?;
            Ok(json!({
                "ok": true,
                "url": res.url,
                "html": res.html,
                "bytes": res.bytes,
                "assetsInlined": res.assets_inlined,
                "assetsSkipped": res.assets_skipped
            }))
        }
        "search.validateRules" => {
            let text = arg_str(args, "text")?;
            let rules = search_filter::parse_rules(&text);
            Ok(json!({ "ok": true, "count": rules.len() }))
        }
        "search.filterUrls" => {
            let text = arg_str(args, "text")?;
            let urls: Vec<String> = args
                .get("urls")
                .and_then(|v| v.as_array())
                .map(|arr| {
                    arr.iter()
                        .filter_map(|x| x.as_str().map(str::to_string))
                        .collect()
                })
                .unwrap_or_default();
            let rules = search_filter::parse_rules(&text);
            let decisions = rules.evaluate_batch(&urls);
            Ok(json!({ "ok": true, "decisions": decisions }))
        }
        "wiki.resolveIndie" => {
            let url = arg_str(args, "url")?;
            let bw = arg_opt_str(args, "breezeWikiHost");
            match indie_wiki::resolve_indie_wiki(&url, bw.as_deref()) {
                Some(m) => Ok(json!({
                    "matched": true,
                    "targetUrl": m.target_url,
                    "targetName": m.target_name,
                    "originalHost": m.original_host
                })),
                None => Ok(json!({ "matched": false })),
            }
        }
        "url.buildSuggestions" => {
            let to_inputs = |key: &str| -> Vec<url_resolver::SuggestionInput> {
                args.get(key)
                    .and_then(|v| v.as_array())
                    .map(|arr| {
                        arr.iter()
                            .map(|o| url_resolver::SuggestionInput {
                                title: o.get("title").and_then(|x| x.as_str()).unwrap_or("").to_string(),
                                url: o.get("url").and_then(|x| x.as_str()).unwrap_or("").to_string(),
                            })
                            .collect()
                    })
                    .unwrap_or_default()
            };
            let history = to_inputs("history");
            let bookmarks = to_inputs("bookmarks");
            let open_tabs: Vec<(String, String)> = args
                .get("openTabs")
                .and_then(|v| v.as_array())
                .map(|arr| {
                    arr.iter()
                        .map(|p| {
                            (
                                p.get(0).and_then(|x| x.as_str()).unwrap_or("").to_string(),
                                p.get(1).and_then(|x| x.as_str()).unwrap_or("").to_string(),
                            )
                        })
                        .collect()
                })
                .unwrap_or_default();
            let max = arg_i64_default(args, "maxResults", 8).clamp(1, 200) as usize;
            let suggestions =
                url_resolver::build_address_suggestions(&arg_str(args, "query")?, &history, &bookmarks, &open_tabs, max);
            Ok(json!({
                "suggestions": suggestions.iter().map(|s| json!({
                    "title": s.title, "url": s.url, "source": s.source
                })).collect::<Vec<_>>()
            }))
        }

        // Downloads
        "download.computeChunks" => {
            let chunks = download_planner::compute_chunks(
                arg_i64(args, "totalBytes")?,
                arg_bool(args, "supportsRange"),
                arg_i64_default(args, "maxConnections", download_planner::DEFAULT_MAX_CONNECTIONS),
                arg_i64_default(args, "minChunkBytes", download_planner::MIN_CHUNK_SIZE_BYTES),
            );
            Ok(json!({
                "chunks": chunks.iter().map(|c| json!({
                    "index": c.index, "startByte": c.start_byte,
                    "endByte": c.end_byte, "currentByte": c.current_byte
                })).collect::<Vec<_>>()
            }))
        }
        "download.isValidResumeChunkSet" => {
            let chunks = parse_chunks(args)?;
            Ok(json!({
                "result": download_planner::is_valid_resume_chunk_set(&chunks, arg_i64(args, "totalBytes")?)
            }))
        }
        "download.sumDownloadedBytes" => {
            let chunks = parse_chunks(args)?;
            Ok(json!({"result": download_planner::sum_downloaded_bytes(&chunks)}))
        }
        "download.formatBytes" => Ok(json!({"result": download_planner::format_bytes(arg_i64(args, "bytes")?)})),
        "download.formatSpeed" => Ok(json!({
            "result": download_planner::format_speed(arg_i64(args, "bytesPerSec")?)
        })),
        "download.formatEta" => Ok(json!({
            "result": download_planner::format_eta(arg_i64(args, "remainingBytes")?, arg_i64(args, "speedBytesPerSec")?)
        })),
        "download.parseContentRangeTotal" => Ok(json!({
            "result": download_planner::parse_content_range_total(arg_opt_str(args, "header").as_deref())
        })),
        "download.isUnexpectedHtmlResponse" => Ok(json!({
            "result": download_planner::is_unexpected_html_response(
                &arg_str(args, "filename")?,
                arg_opt_str(args, "mimeType").as_deref(),
                arg_opt_str(args, "contentType").as_deref(),
            )
        })),
        "download.isTransientHttpStatus" => Ok(json!({
            "result": download_planner::is_transient_http_status(arg_i64(args, "code")?)
        })),
        "download.retryDelayMs" => Ok(json!({
            "result": download_planner::retry_delay_ms(arg_i64(args, "attempt")?)
        })),
        "download.isRetryableMessage" => Ok(json!({
            "result": download_planner::is_retryable_message(&arg_str(args, "message")?)
        })),
        "download.inSchedulerWindow" => Ok(json!({
            "result": download_planner::in_scheduler_window(
                arg_i64(args, "nowMin")?,
                arg_i64(args, "startMin")?,
                arg_i64(args, "endMin")?,
            )
        })),
        "download.queueAdmission" => Ok(json!({
            "result": match download_planner::queue_admission(
                arg_i64(args, "running")?,
                arg_i64(args, "maxConcurrent")?,
                arg_bool(args, "inWindow"),
            ) {
                download_planner::QueueDecision::Start => "START",
                download_planner::QueueDecision::WaitForSlot => "WAIT_SLOT",
                download_planner::QueueDecision::WaitForWindow => "WAIT_WINDOW",
            }
        })),
        "download.category" => Ok(json!({
            "result": download_planner::download_category(
                &arg_str(args, "filename")?,
                &arg_str(args, "mimeType").unwrap_or_default(),
            )
        })),
        "download.mirrorsSameFile" => Ok(json!({
            "result": download_planner::mirrors_are_same_file(
                arg_i64(args, "primaryTotal")?,
                &arg_str(args, "primaryEtag").unwrap_or_default(),
                arg_i64(args, "candidateTotal")?,
                &arg_str(args, "candidateEtag").unwrap_or_default(),
            )
        })),
        "download.start" => {
            let headers = args
                .get("headers")
                .and_then(|v| v.as_array())
                .map(|arr| {
                    arr.iter()
                        .filter_map(|pair| {
                            let pair = pair.as_array()?;
                            let k = pair.first()?.as_str()?;
                            let v = pair.get(1)?.as_str()?;
                            Some((k.to_string(), v.to_string()))
                        })
                        .collect::<Vec<(String, String)>>()
                })
                .unwrap_or_default();
            downloader::start(downloader::StartArgs {
                id: arg_i64(args, "id")?,
                url: arg_str(args, "url")?,
                part_path: arg_str(args, "partPath")?,
                meta_path: arg_str(args, "metaPath")?,
                headers,
                expected_filename: arg_str(args, "expectedFilename").unwrap_or_default(),
                expected_mime: arg_str(args, "expectedMimeType").unwrap_or_default(),
                proxy_host: arg_str(args, "proxyHost").unwrap_or_default(),
                proxy_port: arg_u16_port(args, "proxyPort", Some(0), true)?,
                proxy_type: arg_str(args, "proxyType").unwrap_or_default(),
                default_user_agent: arg_str(args, "defaultUserAgent").unwrap_or_default(),
                speed_limit_bps: args
                    .get("speedLimitBps")
                    .and_then(|v| v.as_i64())
                    .unwrap_or(0),
                per_download_bps: args
                    .get("perDownloadBps")
                    .and_then(|v| v.as_i64())
                    .unwrap_or(0),
                max_connections: args
                    .get("maxConnections")
                    .and_then(|v| v.as_i64())
                    .unwrap_or(download_planner::DEFAULT_MAX_CONNECTIONS),
                mirror_urls: args
                    .get("mirrorUrls")
                    .and_then(|v| v.as_array())
                    .map(|arr| {
                        arr.iter()
                            .filter_map(|v| v.as_str().map(|s| s.to_string()))
                            .collect()
                    })
                    .unwrap_or_default(),
                expected_hash: arg_opt_str(args, "expectedHash").unwrap_or_default(),
                sequential: args
                    .get("sequential")
                    .and_then(|v| v.as_bool())
                    .unwrap_or(false),
            })?;
            Ok(json!({"ok": true}))
        }
        "download.setGlobalLimit" => {
            downloader::set_global_limit(args.get("bps").and_then(|v| v.as_i64()).unwrap_or(0));
            Ok(json!({"ok": true}))
        }
        "download.setJobLimit" => Ok(json!({
            "ok": downloader::set_job_limit(
                arg_i64(args, "id")?,
                args.get("bps").and_then(|v| v.as_i64()).unwrap_or(0),
            )
        })),
        "download.setSequential" => Ok(json!({
            "ok": downloader::set_sequential(
                arg_i64(args, "id")?,
                args.get("on").and_then(|v| v.as_bool()).unwrap_or(false),
            )
        })),
        "download.addMirror" => Ok(json!({
            "accepted": downloader::add_mirror(arg_i64(args, "id")?, &arg_str(args, "url")?)?
        })),
        "download.refreshUrl" => downloader::refresh_url(
            &arg_str(args, "metaPath")?,
            &arg_str(args, "partPath")?,
            &arg_str(args, "newUrl")?,
        ),
        "download.parseHash" => {
            let text = arg_str(args, "text")?;
            Ok(match dl_verify::Hash::parse(&text) {
                Some(h) => json!({
                    "valid": true,
                    "algo": h.algo.name(),
                    "display": h.display(),
                }),
                None => json!({"valid": false}),
            })
        }
        "download.verify" => {
            let path_s = arg_str(args, "path")?;
            let hash_s = arg_str(args, "expectedHash")?;
            let h = dl_verify::Hash::parse(&hash_s)
                .ok_or_else(|| "invalid checksum format".to_string())?;
            let (ok, actual) = dl_verify::verify_file(std::path::Path::new(&path_s), &h)
                .map_err(|e| e.to_string())?;
            Ok(json!({
                "ok": ok,
                "expected": h.display(),
                "actual": actual,
                "algo": h.algo.name(),
            }))
        }
        "download.repairZip" => {
            let path_s = arg_str(args, "path")?;
            let p = std::path::Path::new(&path_s);
            let report = dl_repair::check_zip_entries(p).map_err(|e| e.to_string())?;
            let apply = args
                .get("prepareRepair")
                .and_then(|v| v.as_bool())
                .unwrap_or(false);
            let mut prepared = false;
            if apply && !report.valid {
                let meta_s = arg_str(args, "metaPath")?;
                let part_s = arg_str(args, "partPath")?;
                let size = std::fs::metadata(p).map_err(|e| e.to_string())?.len();
                let bad: Vec<(u64, u64)> =
                    report.damaged.iter().map(|d| (d.start, d.end)).collect();
                if let Some(segs) = dl_repair::default_repair_segments(size, &bad) {
                    let meta_p = std::path::Path::new(&meta_s);
                    let mut st = dl_state::load_state(meta_p).unwrap_or(dl_state::ResumeState {
                        version: dl_state::STATE_VERSION,
                        url: arg_opt_str(args, "url").unwrap_or_default(),
                        final_url: arg_opt_str(args, "finalUrl").unwrap_or_default(),
                        size,
                        validators: dl_state::Validators::default(),
                        segments: segs.clone(),
                        content_type: "application/zip".to_string(),
                        content_encoding: String::new(),
                        expected_hash: String::new(),
                        hash_origin: String::new(),
                        sequential: false,
                    });
                    st.segments = segs;
                    st.size = size;
                    if p != std::path::Path::new(&part_s) {
                        std::fs::copy(p, &part_s).map_err(|e| e.to_string())?;
                    }
                    dl_state::save_state(meta_p, &st, true).map_err(|e| e.to_string())?;
                    prepared = true;
                }
            }
            Ok(json!({
                "entries": report.entries,
                "valid": report.valid,
                "damaged": report.damaged,
                "prepared": prepared,
            }))
        }
        "download.answerName" => Ok(json!({
            "name": dl_naming::answer_name(
                &arg_str(args, "url")?,
                arg_opt_str(args, "contentDisposition").as_deref(),
                arg_opt_str(args, "contentType").as_deref(),
                &[],
                arg_opt_str(args, "pageTitle").as_deref(),
            )
        })),
        "download.status" => Ok(downloader::status(arg_i64(args, "id")?)
            .ok_or_else(|| "unknown download job".to_string())?),
        "download.pause" => {
            downloader::pause(arg_i64(args, "id")?);
            Ok(json!({"ok": true}))
        }
        "download.cancel" => Ok(json!({
            "result": downloader::cancel(arg_i64(args, "id")?)
        })),
        "download.remove" => Ok(json!({
            "result": downloader::remove(arg_i64(args, "id")?)
        })),
        "download.extractFilename" => Ok(json!({
            "result": opt_str_value(download_planner::extract_content_disposition_filename(
                arg_opt_str(args, "contentDisposition").as_deref()
            ))
        })),
        "download.isTorrentDownload" => Ok(json!({
            "result": download_planner::is_torrent_download(
                arg_opt_str(args, "url").as_deref(),
                arg_opt_str(args, "contentType").as_deref(),
                arg_opt_str(args, "contentDisposition").as_deref(),
            )
        })),

        // Adblock matcher
        "adblock.normalizeHost" => Ok(json!({
            "result": opt_str_value(adblock::normalize_host(arg_opt_str(args, "input").as_deref()))
        })),
        "adblock.matchesDomainSet" => Ok(json!({
            "result": adblock::matches_domain_set(
                arg_opt_str(args, "host").as_deref(),
                &arg_str_set(args, "domains")
            )
        })),
        "adblock.isSiteProtected" => Ok(json!({
            "result": adblock::is_site_protected(
                arg_opt_str(args, "url").as_deref(),
                arg_bool(args, "globalEnabled"),
                &arg_str_set(args, "allowlisted")
            )
        })),
        "adblock.isYoutubeHost" => Ok(json!({
            "result": adblock::is_youtube_host(arg_opt_str(args, "host").as_deref())
        })),
        "adblock.isGoogleSignInHost" => Ok(json!({
            "result": adblock::is_google_sign_in_host(arg_opt_str(args, "host").as_deref())
        })),
        "adblock.extractYoutubeShortsVideoId" => Ok(json!({
            "result": opt_str_value(adblock::extract_youtube_shorts_video_id(
                arg_opt_str(args, "url").as_deref()
            ))
        })),
        "adblock.isYoutubeShortsFeedUrl" => Ok(json!({
            "result": adblock::is_youtube_shorts_feed_url(arg_opt_str(args, "url").as_deref())
        })),
        "adblock.estimateBytesSaved" => Ok(json!({
            "result": adblock::estimate_bytes_saved(arg_opt_str(args, "resourceType").as_deref())
        })),
        "adblock.estimateTimeSavedMs" => Ok(json!({
            "result": adblock::estimate_time_saved_ms(arg_opt_str(args, "resourceType").as_deref())
        })),
        "adblock.blockedEvent" => {
            let ev = adblock::blocked_event(
                arg_opt_str(args, "pageUrl").as_deref(),
                arg_opt_str(args, "pageHost").as_deref(),
                &arg_str(args, "blockedHost")?,
                arg_bool(args, "normalizeBlocked"),
                arg_opt_str(args, "resourceType").as_deref(),
            );
            Ok(json!({
                "pageHost": ev.page_host,
                "blockedHost": ev.blocked_host,
                "deltaBytes": ev.delta_bytes,
                "deltaTimeMs": ev.delta_time_ms
            }))
        }
        "adblock.blockedEventsBatch" => {
            let empty_vec = Vec::new();
            let events = args
                .get("events")
                .and_then(|v| v.as_array())
                .unwrap_or(&empty_vec);
            let mut out = Vec::with_capacity(events.len());
            for item in events {
                if item.get("isPrivate").and_then(|x| x.as_bool()).unwrap_or(false) {
                    continue;
                }
                let page_host = item.get("pageHost").and_then(|x| x.as_str());
                let blocked_raw = item
                    .get("blockedHost")
                    .and_then(|x| x.as_str())
                    .filter(|s| !s.is_empty())
                    .unwrap_or("tracker");
                let res_type = item
                    .get("resourceType")
                    .and_then(|x| x.as_str())
                    .filter(|s| !s.is_empty())
                    .unwrap_or("other");
                let ev = adblock::blocked_event(None, page_host, blocked_raw, false, Some(res_type));
                out.push(json!({
                    "pageHost": ev.page_host,
                    "blockedHost": ev.blocked_host,
                    "deltaBytes": ev.delta_bytes,
                    "deltaTimeMs": ev.delta_time_ms
                }));
            }
            Ok(json!({"events": out}))
        }
        "adblock.formatDataSaved" => Ok(json!({
            "result": adblock::format_data_saved(arg_i64(args, "bytes")?)
        })),
        "adblock.formatTimeSaved" => Ok(json!({
            "result": adblock::format_time_saved(arg_i64(args, "ms")?)
        })),
        "adblock.buildReducedAcceptLanguage" => Ok(json!({
            "result": adblock::build_reduced_accept_language(
                arg_opt_str(args, "raw").as_deref(),
                arg_bool(args, "strictEnglishOnly")
            )
        })),
        "adblock.buildIntlAcceptLanguagesPref" => Ok(json!({
            "result": adblock::build_intl_accept_languages_pref(
                arg_opt_str(args, "raw").as_deref(),
                arg_bool(args, "strictEnglishOnly")
            )
        })),

        // Smart Dark Mode policy
        "darkmode.resolve" => {
            let opt = |k: &str| args.get(k).and_then(|v| v.as_str()).unwrap_or("");
            let policy = dark_mode::GlobalDarkModePolicy::from_str_lossy(opt("globalPolicy"));
            let system_is_dark = arg_bool(args, "systemIsDark");
            let site_override = dark_mode::SiteDarkOverride::from_str_lossy(opt("siteOverride"));
            let detected = dark_mode::DetectedSiteTheme::from_str_lossy(opt("detectedTheme"));
            let cached_native = arg_bool(args, "cachedNativeDark");
            let state = dark_mode::resolve_effective_dark_mode(
                policy,
                system_is_dark,
                site_override,
                detected,
            );
            Ok(json!({
                "state": state.as_str(),
                "active": state.is_force_dark_active(),
                "rewriteStylesheet": dark_mode::should_rewrite_stylesheet(
                    policy,
                    system_is_dark,
                    site_override,
                    cached_native,
                ),
            }))
        }

        // SponsorBlock
        "sponsor.sha256Prefix4" => Ok(json!({
            "result": sponsorblock::sha256_prefix4(&arg_str(args, "videoId")?)
        })),
        "sponsor.parseSegments" => {
            let segments = sponsorblock::parse_segments_response(
                &arg_str(args, "json")?,
                &arg_str(args, "videoId")?,
            );
            Ok(json!({
                "segments": segments.iter().map(|s| json!({
                    "uuid": s.uuid, "UUID": s.uuid,
                    "category": s.category, "actionType": s.action_type,
                    "startSeconds": s.start_seconds, "endSeconds": s.end_seconds,
                    "segment": [s.start_seconds, s.end_seconds],
                    "videoDuration": s.video_duration,
                    "locked": s.locked, "votes": s.votes,
                    "description": s.description
                })).collect::<Vec<_>>()
            }))
        }
        "sponsor.fetchSegments" => {
            let video_id = arg_str(args, "videoId")?;
            let categories = arg_str_vec(args, "categories");
            let action_types = arg_str_vec(args, "actionTypes");
            let proxy = http_io::ProxySpec::from_json_checked(args.get("proxy"))?;
            let res = sponsorblock::fetch_segments_cached(&video_id, &categories, &action_types, &proxy)?;
            let out: Vec<Value> = res
                .segments
                .into_iter()
                .map(|s| {
                    json!({
                        "UUID": s.uuid,
                        "uuid": s.uuid,
                        "category": s.category,
                        "actionType": s.action_type,
                        "segment": [s.start_seconds, s.end_seconds],
                        "videoDuration": s.video_duration,
                        "locked": s.locked,
                        "votes": s.votes,
                        "description": s.description,
                        "color": sponsorblock::category_color(&s.category),
                        "label": sponsorblock::category_label(&s.category),
                    })
                })
                .collect();
            Ok(json!({
                "segments": out,
                "fromCache": res.from_cache,
                "prefix": res.prefix,
                "status": res.status,
            }))
        }
        "sponsor.findSkipTarget" => {
            let segments = parse_sponsor_segments(&arg_obj(args, "segments")?);
            let skipped: HashSet<String> = args
                .get("skipped")
                .and_then(|v| v.as_array())
                .map(|a| a.iter().filter_map(|x| x.as_str().map(|s| s.to_string())).collect())
                .unwrap_or_default();
            let current = args.get("currentTime").and_then(|v| v.as_f64()).unwrap_or(0.0);
            let hit = sponsorblock::find_skip_target(&segments, current, &skipped);
            Ok(json!({
                "segment": hit.map(|s| json!({
                    "uuid": s.uuid, "category": s.category, "actionType": s.action_type,
                    "startSeconds": s.start_seconds, "endSeconds": s.end_seconds
                })).unwrap_or(Value::Null)
            }))
        }

        // DeX + shortcuts
        "dex.computeState" => {
            let state = dex::compute_dex_state(
                arg_bool(args, "samsungDex"),
                arg_bool(args, "deskUiMode"),
                arg_bool(args, "hasExternalDisplay"),
                arg_bool(args, "hasHardwareInput"),
                arg_bool(args, "inDesktopWindow"),
                arg_i64(args, "screenWidthDp")?,
                &arg_str(args, "preference")?,
            );
            Ok(json!({
                "state": {
                    "isSamsungDex": state.is_samsung_dex,
                    "isDeskUiMode": state.is_desk_ui_mode,
                    "hasExternalDisplay": state.has_external_display,
                    "hasHardwareKeyboardOrMouse": state.has_hardware_keyboard_or_mouse,
                    "isWideViewport": state.is_wide_viewport,
                    "effectiveDesktopLayout": state.effective_desktop_layout,
                    "effectiveDesktopUserAgent": state.effective_desktop_user_agent,
                }
            }))
        }
        "shortcut.resolve" => Ok(json!({
            "shortcut": opt_str_value(
                dex::resolve_shortcut(
                    arg_i64(args, "keyCode")? as i32,
                    arg_bool(args, "ctrl"),
                    arg_bool(args, "shift"),
                    arg_bool(args, "alt"),
                )
                .map(|s| s.to_string())
            )
        })),
        "dex.shouldUseBottomOmnibox" => Ok(json!({
            "result": dex::should_use_bottom_omnibox(
                arg_bool(args, "forced"),
                arg_bool(args, "hideAllChrome"),
                arg_bool(args, "isInCaptionBarMode"),
                arg_bool(args, "effectiveDesktopLayout"),
                arg_bool(args, "isPortrait"),
            )
        })),
        "dex.shouldUseSidebarTabs" => Ok(json!({
            "result": dex::should_use_sidebar_tabs(
                arg_opt_str(args, "mode").as_deref().unwrap_or("TOP"),
                arg_bool(args, "samsungDex"),
                arg_bool(args, "deskUiMode"),
                arg_bool(args, "inCaptionBarMode"),
                arg_bool(args, "hideAllChrome"),
                arg_bool(args, "bottomOmniboxMode"),
            )
        })),
        "dex.clampSidebarWidthDp" => Ok(json!({
            "widthDp": dex::clamp_sidebar_width_dp(arg_i64_default(args, "widthDp", 0))
        })),
        "dex.computePinnedGridSpan" => Ok(json!({
            "span": dex::compute_pinned_grid_span(arg_i64_default(args, "sidebarWidthDp", 0))
        })),
        "dex.computeCaptionReserves" => {
            let empty_vec = Vec::new();
            let raw_rects = args
                .get("rects")
                .and_then(|v| v.as_array())
                .unwrap_or(&empty_vec);
            let rects: Vec<(i64, i64, i64, i64)> = raw_rects
                .iter()
                .filter_map(|r| {
                    let l = r.get("left")?.as_i64()?;
                    let t = r.get("top")?.as_i64()?;
                    let ri = r.get("right")?.as_i64()?;
                    let b = r.get("bottom")?.as_i64()?;
                    Some((l, t, ri, b))
                })
                .collect();
            let (left, right) = dex::compute_caption_reserves(
                arg_i64_default(args, "viewWidth", 0),
                arg_i64_default(args, "cutoutLeft", 0),
                arg_i64_default(args, "cutoutRight", 0),
                &rects,
                arg_i64_default(args, "fallbackRightPx", 0),
            );
            Ok(json!({"left": left, "right": right}))
        }
        "dex.computeTabWidthDp" => Ok(json!({
            "widthDp": dex::compute_tab_width_dp(
                arg_i64_default(args, "stripWidthDp", 0),
                arg_i64_default(args, "regularCount", 0),
            )
        })),
        "dex.computePinnedStripWidthPx" => Ok(json!({
            "widthPx": dex::compute_pinned_strip_width_px(
                arg_i64_default(args, "rowWidthPx", 0),
                arg_i64_default(args, "pinnedCount", 0),
                arg_i64_default(args, "perTabPx", 0),
            )
        })),
        "dex.extractHttpIntentUrl" => Ok(json!({
            "url": opt_str_value(dex::extract_http_intent_url(
                arg_opt_str(args, "action").as_deref(),
                arg_opt_str(args, "dataString").as_deref(),
            ))
        })),
        "dex.pipAspectRational" => {
            let (w, h) = dex::pip_aspect_rational(
                arg_i64_default(args, "w", 0),
                arg_i64_default(args, "h", 0),
            );
            Ok(json!({"w": w, "h": h}))
        }
        "dex.shortcutsHelpText" => Ok(json!({
            "text": dex::format_shortcuts_help()
        })),

        // MCP protocol
        "mcp.isReadOnlyTool" => Ok(json!({
            "result": mcp::is_read_only_tool(
                &arg_str(args, "tool")?,
                args.get("arguments")
            )
        })),
        "mcp.buildInitializeRequest" => Ok(json!({
            "json": mcp::build_initialize_request(arg_i64_default(args, "id", 1)).to_string()
        })),
        "mcp.buildInitializedNotification" => Ok(json!({
            "json": mcp::build_initialized_notification().to_string()
        })),
        "mcp.buildToolsListRequest" => Ok(json!({
            "json": mcp::build_tools_list_request(arg_i64_default(args, "id", 2)).to_string()
        })),
        "mcp.buildToolsCallRequest" => Ok(json!({
            "json": mcp::build_tools_call_request(
                arg_i64(args, "id")?,
                &arg_str(args, "tool")?,
                arg_obj(args, "arguments")?,
            )
            .to_string()
        })),
        "mcp.extractJsonRpcObject" => Ok(json!({
            "json": opt_str_value(
                mcp::extract_json_rpc_object(&arg_str(args, "body")?).map(|v| v.to_string())
            )
        })),
        "mcp.parseToolsList" => {
            let tools = mcp::parse_tools_list(&arg_obj(args, "response")?);
            Ok(json!({
                "tools": tools.iter().map(|t| json!({
                    "name": t.name, "description": t.description, "paramsSummary": t.params_summary
                })).collect::<Vec<_>>()
            }))
        }
        "mcp.parseToolCallResult" => {
            let parsed = mcp::parse_tool_call_result(&arg_obj(args, "response")?);
            Ok(json!({"ok": parsed.ok, "output": parsed.output}))
        }
        "mcp.extractToolCalls" => {
            let calls = mcp::extract_tool_calls(&arg_str(args, "text")?);
            Ok(json!({
                "calls": calls.iter().map(|c| json!({
                    "tool": c.tool, "arguments": c.arguments
                })).collect::<Vec<_>>()
            }))
        }
        "mcp.buildAgentSystemPrompt" => {
            let to_tools = |key: &str| -> Vec<mcp::McpToolInfo> {
                args.get(key)
                    .and_then(|v| v.as_array())
                    .map(|arr| {
                        arr.iter()
                            .map(|o| mcp::McpToolInfo {
                                name: o.get("name").and_then(|x| x.as_str()).unwrap_or("").to_string(),
                                description: o.get("description").and_then(|x| x.as_str()).unwrap_or("").to_string(),
                                params_summary: o.get("paramsSummary").and_then(|x| x.as_str()).unwrap_or("").to_string(),
                            })
                            .collect()
                    })
                    .unwrap_or_default()
            };
            Ok(json!({
                "result": mcp::build_agent_system_prompt(
                    &arg_str(args, "workspaceRoot")?,
                    &to_tools("builtIn"),
                    &to_tools("external")
                )
            }))
        }

        // Updater
        "update.isTrustedUpdateUrl" => Ok(json!({
            "result": update::is_trusted_update_url(arg_opt_str(args, "url").as_deref())
        })),
        "update.parseVersionJson" => Ok(json!({
            "info": update::parse_version_json(&arg_str(args, "json")?)
                .map(|i| remote_info_to_json(&i))
                .unwrap_or(Value::Null)
        })),
        "update.parseGitHubReleaseApi" => Ok(json!({
            "info": update::parse_github_release_api_json(&arg_str(args, "json")?)
                .map(|i| remote_info_to_json(&i))
                .unwrap_or(Value::Null)
        })),
        "update.pickNewest" => {
            let candidates: Vec<update::RemoteVersionInfo> = args
                .get("candidates")
                .and_then(|v| v.as_array())
                .map(|a| a.iter().map(remote_info_from_json).collect())
                .unwrap_or_default();
            Ok(json!({
                "info": update::pick_newest_remote_version(&candidates)
                    .map(|i| remote_info_to_json(&i))
                    .unwrap_or(Value::Null)
            }))
        }
        "update.isUpdateAvailable" => Ok(json!({
            "result": update::is_update_available(
                arg_i64(args, "currentVersionCode")?,
                &arg_str(args, "currentVersionName")?,
                &remote_info_from_json(&arg_obj(args, "remote")?),
            )
        })),
        "update.compareSemver" => Ok(json!({
            "result": update::compare_semver(&arg_str(args, "a")?, &arg_str(args, "b")?)
        })),
        "update.parseExpectedSha256" => Ok(json!({
            "result": opt_str_value(update::parse_expected_sha256(&arg_str(args, "text")?))
        })),
        "update.verifyFileSha256" => {
            let path = arg_str(args, "path")?;
            let expected = arg_str(args, "expectedText")?;
            let (ok, actual) = update::verify_file_sha256(&path, &expected)?;
            Ok(json!({"ok": ok, "sha256": actual}))
        }
        "update.parseMavenLatestVersion" => Ok(json!({
            "result": opt_str_value(update::parse_maven_latest_version(&arg_str(args, "xml")?))
        })),
        "update.compareGeckoViewVersions" => Ok(json!({
            "result": update::compare_gecko_view_versions(
                arg_opt_str(args, "a").as_deref(),
                arg_opt_str(args, "b").as_deref()
            )
        })),

        // Torrent: bencode / magnet / metainfo / tracker packets
        "torrent.bencodeEncode" => {
            let tree = tree_from_json(&arg_obj(args, "tree")?)?;
            Ok(json!({"dataB64": b64_encode(&torrent::bencode_encode(&tree))}))
        }
        "torrent.bencodeParse" => {
            let data = b64_decode(&arg_str(args, "dataB64")?)?;
            let value = torrent::bencode_parse(&data)?;
            Ok(json!({"tree": tree_to_json(&value)}))
        }
        "torrent.bencodeParsePrefix" => {
            let data = b64_decode(&arg_str(args, "dataB64")?)?;
            let offset = arg_non_neg_usize(args, "offset", Some(0))?;
            let (value, consumed) = torrent::bencode_parse_prefix(&data, offset)?;
            Ok(json!({"tree": tree_to_json(&value), "consumed": consumed as i64}))
        }
        "torrent.sha1Hex" => {
            let data = b64_decode(&arg_str(args, "dataB64")?)?;
            Ok(json!({"hex": sha1::to_hex(&sha1::sha1(&data))}))
        }
        "torrent.magnetParse" => {
            let magnet = torrent::parse_magnet(&arg_str(args, "uri")?)?;
            Ok(json!({
                "infoHashHex": magnet.info_hash_hex(),
                "displayName": opt_str_value(magnet.display_name.clone()),
                "trackers": magnet.trackers,
                "rawUri": magnet.raw_uri,
            }))
        }
        "torrent.metainfoParse" => {
            let data = b64_decode(&arg_str(args, "dataB64")?)?;
            let meta = torrent::parse_metainfo(&data)?;
            Ok(json!({"metainfo": metainfo_to_json(&meta)}))
        }
        "torrent.metainfoFromInfo" => {
            let tree = tree_from_json(&arg_obj(args, "infoTree")?)?;
            let info_dict = tree.as_dict().cloned().unwrap_or_default();
            let hash = sha1::hex_to_bytes(&arg_str(args, "infoHashHex")?)
                .ok_or("invalid infoHashHex")?;
            let announce_list: Vec<Vec<String>> = args
                .get("announceList")
                .and_then(|v| v.as_array())
                .map(|tiers| {
                    tiers
                        .iter()
                        .filter_map(|t| t.as_array())
                        .map(|tier| {
                            tier.iter()
                                .filter_map(|x| x.as_str().map(|s| s.to_string()))
                                .collect()
                        })
                        .collect()
                })
                .unwrap_or_default();
            let meta = torrent::metainfo_from_info_dict(
                info_dict,
                hash,
                arg_opt_str(args, "announce"),
                announce_list,
            )?;
            Ok(json!({"metainfo": metainfo_to_json(&meta)}))
        }
        "torrent.filePieceRange" => {
            let piece_length = arg_i64(args, "pieceLength")?;
            if piece_length <= 0 {
                return Err("pieceLength must be positive".to_string());
            }
            let offset = arg_i64(args, "offset")?;
            let length = arg_i64(args, "length")?;
            if offset < 0 || length < 0 {
                return Err("offset and length must be non-negative".to_string());
            }
            let (first, last) = if length == 0 {
                (-1, -2)
            } else {
                let end = offset
                    .checked_add(length - 1)
                    .ok_or_else(|| "offset + length overflow".to_string())?;
                (offset / piece_length, end / piece_length)
            };
            Ok(json!({"first": first, "last": last}))
        }
        "torrent.trackerConnectRequest" => Ok(json!({
            "dataB64": b64_encode(&torrent::build_udp_connect_request(arg_i64(args, "transactionId")? as i32))
        })),
        "torrent.trackerParseConnectResponse" => {
            let data = b64_decode(&arg_str(args, "dataB64")?)?;
            let connection_id = torrent::parse_udp_connect_response(
                &data,
                arg_i64(args, "transactionId")? as i32,
            )?;
            Ok(json!({"connectionId": connection_id}))
        }
        "torrent.trackerAnnounceRequest" => {
            let info_hash = b64_decode(&arg_str(args, "infoHashB64")?)?;
            let peer_id = b64_decode(&arg_str(args, "peerIdB64")?)?;
            let data = torrent::build_udp_announce_request(
                arg_i64(args, "connectionId")?,
                arg_i64(args, "transactionId")? as i32,
                &info_hash,
                &peer_id,
                arg_i64(args, "downloaded")?,
                arg_i64(args, "left")?,
                arg_i64(args, "uploaded")?,
                arg_i64(args, "event")?,
                arg_i64_default(args, "ip", 0) as i32,
                arg_i64(args, "key")? as i32,
                arg_i64(args, "listenPort")?,
            )?;
            Ok(json!({"dataB64": b64_encode(&data)}))
        }
        "torrent.trackerParseAnnounceResponse" => {
            let data = b64_decode(&arg_str(args, "dataB64")?)?;
            let result = torrent::parse_udp_announce_response(
                &data,
                arg_i64(args, "transactionId")? as i32,
            )?;
            Ok(json!({
                "intervalSec": result.interval_sec,
                "peers": result.peers.iter().map(|(ip, port)| json!({"ip": ip, "port": *port})).collect::<Vec<_>>(),
            }))
        }
        "torrent.trackerParseCompactPeers" => {
            let data = b64_decode(&arg_str(args, "dataB64")?)?;
            let peers = torrent::parse_compact_peers(&data);
            Ok(json!({
                "peers": peers.iter().map(|(ip, port)| json!({"ip": ip, "port": *port})).collect::<Vec<_>>()
            }))
        }
        "torrent.trackerHttpQuery" => {
            let info_hash = b64_decode(&arg_str(args, "infoHashB64")?)?;
            let peer_id = b64_decode(&arg_str(args, "peerIdB64")?)?;
            Ok(json!({
                "query": torrent::build_http_announce_query(
                    &info_hash, &peer_id,
                    arg_i64(args, "listenPort")?,
                    arg_i64(args, "uploaded")?,
                    arg_i64(args, "downloaded")?,
                    arg_i64(args, "left")?,
                    arg_i64(args, "event")?,
                )
            }))
        }
        "torrent.trackerParseHttpResponse" => {
            let data = b64_decode(&arg_str(args, "dataB64")?)?;
            let result = torrent::parse_http_announce_response(&data)?;
            Ok(json!({
                "intervalSec": result.interval_sec,
                "warning": opt_str_value(result.warning.clone()),
                "peers": result.peers.iter().map(|(ip, port)| json!({"ip": ip, "port": *port})).collect::<Vec<_>>(),
            }))
        }
        "torrent.sanitizeSegment" => Ok(json!({
            "result": torrent::sanitize_segment(&arg_str(args, "raw")?)
        })),

        // PiecePicker (stateful handles)
        "picker.create" => {
            let piece_count_raw = arg_i64(args, "pieceCount")?;
            if piece_count_raw < 0 || piece_count_raw as usize > MAX_PICKER_PIECES {
                return Err(format!("invalid pieceCount: {piece_count_raw}"));
            }
            let piece_count = piece_count_raw as usize;
            let wanted: Vec<bool> = args
                .get("wanted")
                .and_then(|v| v.as_array())
                .map(|a| a.iter().map(|x| x.as_bool().unwrap_or(false)).collect())
                .unwrap_or_default();
            let picker = PiecePicker::new(piece_count, wanted)?;
            let handle = NEXT_HANDLE.fetch_add(1, Ordering::SeqCst);
            let mut map = pickers()
                .lock()
                .map_err(|_| "picker registry poisoned".to_string())?;
            if map.len() >= MAX_PICKER_HANDLES {
                return Err("picker handle limit reached".to_string());
            }
            map.insert(handle, Arc::new(picker));
            Ok(json!({"handle": handle}))
        }
        "picker.free" => {
            let handle = arg_i64(args, "handle")?;
            let mut map = pickers()
                .lock()
                .map_err(|_| "picker registry poisoned".to_string())?;
            map.remove(&handle);
            if map.is_empty() && map.capacity() > 8 {
                map.shrink_to_fit();
            }
            Ok(json!({"result": true}))
        }
        "picker.freeAll" => {
            let mut map = pickers()
                .lock()
                .map_err(|_| "picker registry poisoned".to_string())?;
            map.clear();
            map.shrink_to_fit();
            Ok(json!({"result": true}))
        }
        "picker.setWanted" => {
            let picker = get_picker(args)?;
            let wanted: Vec<bool> = args
                .get("wanted")
                .and_then(|v| v.as_array())
                .map(|a| a.iter().map(|x| x.as_bool().unwrap_or(false)).collect())
                .unwrap_or_default();
            picker.set_wanted_pieces(wanted)?;
            Ok(json!({"result": true}))
        }
        "picker.markCompleted" => {
            get_picker(args)?.mark_completed(arg_i64(args, "piece")?);
            Ok(json!({"result": true}))
        }
        "picker.onPeerBitfield" => {
            let picker = get_picker(args)?;
            let bits = bool_array_arg(args, "bitfield");
            picker.on_peer_bitfield(&bits);
            Ok(json!({"result": true}))
        }
        "picker.onHave" => {
            get_picker(args)?.on_have(arg_i64(args, "piece")?);
            Ok(json!({"result": true}))
        }
        "picker.onHaveBatch" => {
            get_picker(args)?.on_have_batch(&i64_array_arg(args, "pieces"));
            Ok(json!({"result": true}))
        }
        "picker.onPeerPiecesGone" => {
            let picker = get_picker(args)?;
            let pieces: HashSet<i64> = args
                .get("pieces")
                .and_then(|v| v.as_array())
                .map(|a| a.iter().filter_map(|x| x.as_i64()).collect())
                .unwrap_or_default();
            picker.on_peer_pieces_gone(&pieces);
            Ok(json!({"result": true}))
        }
        "picker.onPeerGone" => {
            let picker = get_picker(args)?;
            match args.get("bitfield") {
                Some(v) if v.is_array() => {
                    let bits: Vec<bool> = v
                        .as_array()
                        .unwrap()
                        .iter()
                        .map(|x| x.as_bool().unwrap_or(false))
                        .collect();
                    picker.on_peer_gone(Some(&bits));
                }
                _ => picker.on_peer_gone(None),
            }
            Ok(json!({"result": true}))
        }
        "picker.acquireInFlight" => {
            get_picker(args)?.acquire_in_flight(arg_i64(args, "piece")?);
            Ok(json!({"result": true}))
        }
        "picker.releaseInFlight" => {
            get_picker(args)?.release_in_flight(arg_i64(args, "piece")?);
            Ok(json!({"result": true}))
        }
        "picker.clearInFlight" => {
            get_picker(args)?.clear_in_flight(arg_i64(args, "piece")?);
            Ok(json!({"result": true}))
        }
        "picker.pickSet" => {
            let picker = get_picker(args)?;
            let pieces: HashSet<i64> = args
                .get("pieces")
                .and_then(|v| v.as_array())
                .map(|a| a.iter().filter_map(|x| x.as_i64()).collect())
                .unwrap_or_default();
            Ok(json!({"piece": picker.pick_set(&pieces).unwrap_or(-1)}))
        }
        "picker.pickSetAcquire" => {
            let picker = get_picker(args)?;
            let pieces: HashSet<i64> = args
                .get("pieces")
                .and_then(|v| v.as_array())
                .map(|a| a.iter().filter_map(|x| x.as_i64()).collect())
                .unwrap_or_default();
            Ok(json!({"piece": picker.pick_set_acquire(&pieces).unwrap_or(-1)}))
        }
        "picker.pickBitfield" => {
            let picker = get_picker(args)?;
            let bits = bool_array_arg(args, "peerHas");
            Ok(json!({"piece": picker.pick_bitfield(&bits).unwrap_or(-1)}))
        }
        "picker.completedSnapshot" => {
            let picker = get_picker(args)?;
            Ok(json!({"completed": picker.completed_snapshot()}))
        }
        "picker.counts" => {
            let picker = get_picker(args)?;
            Ok(json!({
                "wantedCount": picker.wanted_count(),
                "completedWantedCount": picker.completed_wanted_count(),
                "allWantedComplete": picker.all_wanted_complete(),
            }))
        }
        "picker.isWanted" => {
            let piece = arg_non_neg_usize(args, "piece", None)?;
            Ok(json!({
                "result": get_picker(args)?.is_wanted(piece)
            }))
        }
        "picker.isComplete" => {
            let piece = arg_non_neg_usize(args, "piece", None)?;
            Ok(json!({
                "result": get_picker(args)?.is_complete(piece)
            }))
        }
        "picker.wantedForFiles" => {
            let meta_json = arg_obj(args, "metainfo")?;
            let meta = metainfo_from_json(&meta_json);
            validate_metainfo_ranges(&meta)?;
            let wanted_files: HashSet<usize> = args
                .get("wantedFiles")
                .and_then(|v| v.as_array())
                .map(|a| {
                    a.iter()
                        .filter_map(|x| x.as_i64())
                        .filter(|&x| x >= 0)
                        .map(|x| x as usize)
                        .collect()
                })
                .unwrap_or_default();
            Ok(json!({"wanted": torrent::wanted_pieces_for_files(&meta, &wanted_files)}))
        }

        // ABP filter compilation
        "abp.parseAndCompile" => {
            let sources: Vec<(String, String)> = args
                .get("sources")
                .and_then(|v| v.as_array())
                .map(|arr| {
                    arr.iter()
                        .map(|o| {
                            (
                                o.get("id").and_then(|x| x.as_str()).unwrap_or("").to_string(),
                                o.get("rawText").and_then(|x| x.as_str()).unwrap_or("").to_string(),
                            )
                        })
                        .collect()
                })
                .unwrap_or_default();
            let revision = arg_str(args, "revision").unwrap_or_default();
            let compiled = abp_engine::parse_and_compile(&sources, &revision);
            drop(sources);
            abp_engine::save_snapshot_cache(&revision, &compiled);
            let out = abp_snapshot_json(&compiled);
            drop(compiled);
            trim_allocator_memory(false);
            Ok(json!({"snapshot": out}))
        }
        "abp.loadCachedSnapshot" => {
            let revision = arg_str(args, "revision").unwrap_or_default();
            match abp_engine::load_snapshot_cache(&revision) {
                Some(compiled) => {
                    let out = abp_snapshot_json(&compiled);
                    drop(compiled);
                    trim_allocator_memory(false);
                    Ok(json!({"hit": true, "snapshot": out}))
                }
                None => Ok(json!({"hit": false})),
            }
        }
        "abp.compileAndHold" => {
            let store_keys = arg_str_vec(args, "storeKeys");
            let inline_sources: Vec<(String, String)> = args
                .get("sources")
                .and_then(|v| v.as_array())
                .map(|arr| {
                    arr.iter()
                        .map(|o| {
                            (
                                o.get("id").and_then(|x| x.as_str()).unwrap_or("").to_string(),
                                o.get("rawText").and_then(|x| x.as_str()).unwrap_or("").to_string(),
                            )
                        })
                        .collect()
                })
                .unwrap_or_default();
            let revision = arg_str(args, "revision").unwrap_or_default();
            let meta = abp_engine::compile_from_store_and_hold(&store_keys, &inline_sources, &revision);
            drop(inline_sources);
            trim_allocator_memory(true);
            Ok(json!({"meta": abp_held_meta_json(&meta)}))
        }
        "abp.loadAndHold" => {
            let revision = arg_str(args, "revision").unwrap_or_default();
            match abp_engine::load_and_hold(&revision) {
                Some(meta) => {
                    trim_allocator_memory(false);
                    Ok(json!({"hit": true, "meta": abp_held_meta_json(&meta)}))
                }
                None => Ok(json!({"hit": false})),
            }
        }
        "abp.getChunk" => {
            let kind = arg_str(args, "kind").unwrap_or_else(|_| "net".to_string());
            let offset = arg_i64_default(args, "offset", 0).max(0) as usize;
            let max_chars = arg_i64_default(args, "maxChars", 120_000).max(1024) as usize;
            match abp_engine::held_chunk(&kind, offset, max_chars) {
                Some((rev, data, safe_off, total, done)) => Ok(json!({
                    "revision": rev,
                    "offset": safe_off,
                    "totalLength": total,
                    "data": data,
                    "done": done,
                })),
                None => Ok(json!({
                    "revision": "empty",
                    "offset": 0,
                    "totalLength": 0,
                    "data": "",
                    "done": true,
                })),
            }
        }
        "abp.resolveSiteCosmetic" => {
            let host = arg_opt_str(args, "host").unwrap_or_default();
            let include_filtered_generic = args
                .get("includeFilteredGeneric")
                .and_then(|v| v.as_bool())
                .unwrap_or(false);
            let (site_css, generic_css, excluded) =
                abp_engine::held_resolve_site_cosmetic_full(&host, include_filtered_generic);
            Ok(json!({
                "siteCss": site_css,
                "genericCss": generic_css,
                "excludedSelectors": excluded,
            }))
        }
        "abp.getGenericCss" => match abp_engine::held_generic_css() {
            Some((rev, css)) => Ok(json!({
                "revision": rev,
                "css": css,
            })),
            None => Ok(json!({
                "revision": "empty",
                "css": "",
            })),
        },
        "abp.matchDetail" => {
            let d = abp_engine::held_match_detail_full(
                &arg_str(args, "url").unwrap_or_default(),
                &arg_str(args, "sourceUrl").unwrap_or_default(),
                &arg_str(args, "reqHost").unwrap_or_default(),
                &arg_str(args, "originHost").unwrap_or_default(),
                &arg_str(args, "reqType").unwrap_or_default(),
                &arg_str(args, "method").unwrap_or_default(),
            );
            Ok(json!({
                "code": d.code,
                "redirectName": d.redirect_name,
                "redirectMime": d.redirect_mime,
                "redirectBody": d.redirect_body,
                "redirectDataUrl": d.redirect_data_url,
                "rewrittenUrl": d.rewritten_url,
            }))
        }
        "abp.braveDebugInfo" => match brave_engine::held_meta() {
            Some(m) => Ok(json!({
                "active": true,
                "revision": m.revision,
                "resourcesCount": m.resources_count,
                "resourcesRev": m.resources_rev,
                "serializedBytes": m.serialized_bytes,
                "sourceCount": m.source_count,
                "networkRuleCount": m.network_rule_count,
                "genericCosmeticCount": m.generic_cosmetic_count,
                "specificCosmeticCount": m.specific_cosmetic_count,
            })),
            None => Ok(json!({ "active": false })),
        },
        "abp.braveCosmetic" => {
            let url = arg_str(args, "url").unwrap_or_default();
            match brave_engine::cosmetic_for_held(&url) {
                Some(info) => Ok(json!({
                    "hideSelectors": info.hide_selectors,
                    "exceptions": info.exceptions,
                    "injectedScript": info.injected_script,
                    "generichide": info.generichide,
                    "proceduralActions": info.procedural_actions,
                })),
                None => Ok(json!({
                    "hideSelectors": [],
                    "exceptions": [],
                    "injectedScript": "",
                    "generichide": false,
                    "proceduralActions": [],
                })),
            }
        }
        "abp.braveHiddenSelectors" => {
            let classes = arg_str_vec(args, "classes");
            let ids = arg_str_vec(args, "ids");
            let exceptions = arg_str_vec(args, "exceptions");
            Ok(json!({
                "css": brave_engine::hidden_css_for_held(&classes, &ids, &exceptions),
            }))
        }
        "abp.braveCsp" => {
            let url = arg_str(args, "url").unwrap_or_default();
            let source_url = arg_str(args, "sourceUrl").unwrap_or_default();
            let req_type = arg_str(args, "reqType").unwrap_or_else(|_| "document".to_string());
            let method = arg_str(args, "method").unwrap_or_else(|_| "get".to_string());
            Ok(json!({
                "csp": brave_engine::csp_for_held_full(&url, &source_url, &req_type, &method)
            }))
        }
        "abp.setRejectedGeneric" => {
            let revision = arg_str(args, "revision").unwrap_or_default();
            let rejected = arg_str_vec(args, "rejected");
            let updated = abp_engine::held_set_rejected_generic(&revision, rejected);
            trim_allocator_memory(false);
            Ok(json!({"updated": updated}))
        }
        "abp.excludedGenericDomains" => Ok(json!({
            "domains": abp_engine::held_excluded_generic_domains()
        })),
        "abp.releaseHeld" => {
            abp_engine::release_held();
            trim_allocator_memory(true);
            Ok(json!({"ok": true}))
        }
        "abp.domainCandidates" => {
            let host = arg_opt_str(args, "host").unwrap_or_default();
            Ok(json!({"candidates": abp_engine::domain_candidates(&host)}))
        }
        "abp.buildChunkedCosmeticCss" => {
            let selectors = arg_str_vec(args, "selectors");
            let chunk_size = arg_i64_default(args, "chunkSize", 150).max(1) as usize;
            Ok(json!({"css": abp_engine::build_chunked_cosmetic_css(&selectors, chunk_size)}))
        }
        "abp.validateCustomCosmetic" => {
            let raw_selector = arg_opt_str(args, "selector").unwrap_or_default();
            let raw_host = arg_opt_str(args, "host").unwrap_or_default();
            let sanitized = abp_engine::sanitize_custom_cosmetic_selector(&raw_selector);
            let norm_host = adblock::normalize_host(Some(&raw_host));
            match (norm_host, sanitized) {
                (Some(h), Some(s)) => Ok(json!({
                    "valid": true,
                    "host": h,
                    "selector": s,
                    "rule": format!("{h}##{s}")
                })),
                _ => Ok(json!({"valid": false})),
            }
        }
        "abp.buildCustomCosmeticCss" => {
            let host = arg_opt_str(args, "host").unwrap_or_default();
            let rules = arg_str_vec(args, "rules");
            Ok(json!({"css": abp_engine::build_custom_cosmetic_css(&host, &rules)}))
        }

        // TabManager pure decisions
        "tabs.orderHibernateVictims" => {
            let candidates: Vec<tabs::HibernateCandidate> = args
                .get("candidates")
                .and_then(|v| v.as_array())
                .map(|arr| {
                    arr.iter()
                        .map(|o| tabs::HibernateCandidate {
                            id: o.get("id").and_then(|x| x.as_str()).unwrap_or("").to_string(),
                            is_active: o.get("isActive").and_then(|x| x.as_bool()).unwrap_or(false),
                            is_pinned: o.get("isPinned").and_then(|x| x.as_bool()).unwrap_or(false),
                            is_loading: o.get("isLoading").and_then(|x| x.as_bool()).unwrap_or(false),
                            is_media_playing: o.get("isMediaPlaying").and_then(|x| x.as_bool()).unwrap_or(false),
                            last_active_at_ms: o.get("lastActiveAtMs").and_then(|x| x.as_i64()).unwrap_or(0),
                        })
                        .collect()
                })
                .unwrap_or_default();
            Ok(json!({
                "ids": tabs::order_hibernate_victims_with_grace(
                    &candidates,
                    arg_bool(args, "includeMedia"),
                    arg_i64_default(args, "nowMs", 0),
                    arg_i64_default(args, "graceMs", 0),
                )
            }))
        }
        "tabs.adaptiveCaps" => {
            let caps = tabs::compute_adaptive_caps(arg_i64_default(args, "totalMemMb", 8192));
            Ok(json!({
                "maxLiveSessions": caps.max_live_sessions,
                "moderateKeepRecent": caps.moderate_keep_recent,
                "criticalKeepRecent": caps.critical_keep_recent,
                "moderateGraceMs": caps.moderate_grace_ms,
                "trimCooldownMs": caps.trim_cooldown_ms
            }))
        }
        "tabs.decideTrimAction" => {
            let decision = tabs::decide_trim_action(
                arg_i64_default(args, "level", 0),
                arg_i64_default(args, "totalMemMb", 8192),
                arg_i64_default(args, "availMemMb", 4096),
                arg_bool(args, "lowMemory"),
                arg_i64_default(args, "msSinceLastTrim", i64::MAX),
            );
            Ok(json!({
                "shouldHibernate": decision.should_hibernate,
                "keepMostRecent": decision.keep_most_recent,
                "graceMs": decision.grace_ms,
                "clearFaviconCache": decision.clear_favicon_cache
            }))
        }
        "tabs.bulkCloseIndices" => {
            let pinned = bool_array_arg(args, "pinned");
            Ok(json!({
                "indices": tabs::bulk_close_indices(&pinned, arg_i64(args, "anchorIdx")?, &arg_str(args, "direction")?)
            }))
        }
        "tabs.partitionAfterPinToggle" => {
            let pinned = bool_array_arg(args, "pinnedRemaining");
            let (p, u) = tabs::partition_after_pin_toggle(&pinned);
            Ok(json!({"pinnedIndices": p, "unpinnedIndices": u}))
        }
        "tabs.reorderByIds" => {
            let ids: Vec<String> = args
                .get("ids")
                .and_then(|v| v.as_array())
                .map(|a| a.iter().filter_map(|x| x.as_str().map(|s| s.to_string())).collect())
                .unwrap_or_default();
            let pinned = bool_array_arg(args, "pinned");
            let ordered_ids: Vec<String> = args
                .get("orderedIds")
                .and_then(|v| v.as_array())
                .map(|a| a.iter().filter_map(|x| x.as_str().map(|s| s.to_string())).collect())
                .unwrap_or_default();
            Ok(json!({"indices": tabs::reorder_by_ids(&ids, &pinned, &ordered_ids)}))
        }
        "tabs.filterByQuery" => {
            let to_strings = |key: &str| -> Vec<String> {
                args.get(key)
                    .and_then(|v| v.as_array())
                    .map(|a| a.iter().filter_map(|x| x.as_str().map(|s| s.to_string())).collect())
                    .unwrap_or_default()
            };
            let titles = to_strings("titles");
            let urls = to_strings("urls");
            Ok(json!({
                "indices": tabs::filter_tab_indices(&titles, &urls, &arg_str(args, "query")?)
            }))
        }
        "tabs.scorePalette" => {
            let titles = arg_str_vec(args, "titles");
            let subtitles = arg_str_vec(args, "subtitles");
            let query = arg_opt_str(args, "query").unwrap_or_default();
            let max_results = arg_i64_default(args, "maxResults", 30).max(1) as usize;
            Ok(json!({
                "indices": tabs::score_command_palette_entries(&titles, &subtitles, &query, max_results)
            }))
        }
        "tabs.trailDepths" => {
            let ids = arg_str_vec(args, "ids");
            let opener_ids: Vec<Option<String>> = args
                .get("openerIds")
                .and_then(|v| v.as_array())
                .map(|a| {
                    a.iter()
                        .map(|x| x.as_str().map(|s| s.to_string()).filter(|s| !s.is_empty()))
                        .collect()
                })
                .unwrap_or_default();
            let max_depth = arg_i64_default(args, "maxDepth", 4).max(0) as usize;
            Ok(json!({
                "depths": tabs::compute_tab_trail_depths(&ids, &opener_ids, max_depth)
            }))
        }
        "tabs.shouldAutoSync" => Ok(json!({
            "result": tabs::should_auto_sync_tab(
                arg_bool(args, "hasManualOverride"),
                arg_bool(args, "tabDesktopMode"),
                arg_bool(args, "targetDesktopMode")
            )
        })),
        "tabs.shouldAutoRecoverCrash" => Ok(json!({
            "result": tabs::should_auto_recover_crash(
                arg_i64(args, "previousCrashCountInWindow")?,
                arg_i64(args, "elapsedSinceLastCrashMs")?,
                arg_i64_default(args, "crashWindowMs", 15_000)
            )
        })),
        "tabs.shouldThrottlePopupBurst" => {
            let timestamps = i64_array_arg(args, "timestampsMs");
            Ok(json!({
                "result": tabs::should_throttle_popup_burst(
                    &timestamps,
                    arg_i64(args, "nowMs")?,
                    arg_i64_default(args, "windowMs", 3_000),
                    arg_i64_default(args, "maxPopupsInWindow", 2)
                )
            }))
        }
        "tabs.shouldThrottleNewSessionPopup" => {
            let timestamps = i64_array_arg(args, "timestampsMs");
            Ok(json!({
                "result": tabs::should_throttle_new_session_popup(
                    arg_opt_str(args, "uri").as_deref(),
                    &timestamps,
                    arg_i64(args, "nowMs")?
                )
            }))
        }
        "tabs.viewportMode" => Ok(json!({
            "mode": tabs::viewport_mode_name(arg_bool(args, "desktop"))
        })),
        "tabs.resolveEffectiveDesktopMode" => {
            let scoped_choice = args.get("scopedChoice").and_then(|v| v.as_bool());
            let record_is_desktop = args.get("recordIsDesktop").and_then(|v| v.as_bool());
            let site_override = args.get("siteOverride").and_then(|v| v.as_bool());
            Ok(json!({
                "desktop": tabs::resolve_effective_desktop_mode_with_site(
                    &arg_str(args, "preference").unwrap_or_else(|_| "ALWAYS_DESKTOP".to_string()),
                    arg_bool(args, "isDesktopEnv"),
                    scoped_choice,
                    record_is_desktop,
                    site_override,
                )
            }))
        }
        "tabs.buildLoadErrorHtml" => Ok(json!({
            "html": tabs::build_load_error_html(
                arg_opt_str(args, "uri").as_deref(),
                &arg_str(args, "kind")?,
                &arg_str(args, "category")?,
                arg_i64(args, "errorCode")?,
                arg_bool(args, "retrying"),
                arg_i64_default(args, "attempt", 0)
            )
        })),
        "adblock.contentBlockingSpec" => {
            let c_values = arg_obj(args, "constants")?;
            let get = |k: &str| c_values.get(k).and_then(|v| v.as_i64()).unwrap_or(0);
            let constants = tabs::ContentBlockingConstants {
                at_default: get("atDefault"),
                at_strict: get("atStrict"),
                at_content: get("atContent"),
                at_stp: get("atStp"),
                at_fingerprinting: get("atFingerprinting"),
                etp_strict: get("etpStrict"),
                etp_default: get("etpDefault"),
                cat_custom: get("catCustom"),
                cat_standard: get("catStandard"),
            };
            let spec = tabs::resolve_content_blocking_spec(
                arg_bool(args, "strictEtp"),
                arg_bool(args, "fingerprintingOff"),
                &constants,
            );
            Ok(json!({
                "spec": {
                    "antiTracking": spec.anti_tracking,
                    "etpLevel": spec.etp_level,
                    "etpCategory": spec.etp_category,
                    "strictSocialTrackingProtection": spec.strict_social_tracking_protection,
                    "cookiePurging": spec.cookie_purging,
                    "queryParameterStrippingEnabled": spec.query_parameter_stripping_enabled,
                }
            }))
        }

        // Fingerprint engine
        "fingerprint.buildId" => Ok(json!({
            "result": fingerprint::resolve_build_id_from_gecko_view_version(&arg_str(args, "geckoViewVersion")?)
        })),
        "fingerprint.isValidSeed" => Ok(json!({
            "result": fingerprint::is_valid_seed(arg_opt_str(args, "seed").as_deref())
        })),
        "fingerprint.normalizeTimezone" => Ok(json!({
            "result": fingerprint::normalize_timezone_id(arg_opt_str(args, "raw").as_deref())
        })),
        "fingerprint.normalizeLocale" => Ok(json!({
            "result": fingerprint::normalize_locale_tag(arg_opt_str(args, "raw").as_deref())
        })),
        "fingerprint.effectiveLocale" => Ok(json!({
            "result": fingerprint::resolve_effective_locale_tag(
                &arg_str(args, "mode").unwrap_or_else(|_| "STANDARD".to_string()),
                &arg_str(args, "localeOverride").unwrap_or_default(),
                &arg_str(args, "systemTag").unwrap_or_default()
            )
        })),
        "fingerprint.effectivePreset" => Ok(json!({
            "preset": fingerprint::resolve_effective_preset(
                arg_bool(args, "desktop"),
                arg_bool(args, "stealth"),
                &arg_str(args, "preset")?,
                &arg_str(args, "mode")?
            )
        })),
        "fingerprint.identity" => {
            let identity = fingerprint::resolve_desktop_identity(
                arg_bool(args, "desktop"),
                arg_bool(args, "stealth"),
                &arg_str(args, "preset")?,
                &arg_str(args, "firefoxVersion")?,
                &arg_str(args, "geckoViewVersion")?,
                &arg_str(args, "mode")?,
                &arg_str(args, "customUserAgent").unwrap_or_default(),
            );
            Ok(json!({
                "identity": identity.map(|id| json!({
                    "preset": id.preset,
                    "userAgent": id.user_agent,
                    "appVersion": id.app_version,
                    "platform": id.platform,
                    "oscpu": id.oscpu,
                    "buildId": id.build_id,
                    "webglVendor": id.webgl_vendor,
                    "webglRenderer": id.webgl_renderer,
                    "hardwareConcurrency": id.hardware_concurrency,
                    "storageQuotaKb": id.storage_quota_kb,
                    "maxTouchPoints": id.max_touch_points
                }))
            }))
        }
        "fingerprint.rfpOverrides" => Ok(json!({
            "result": fingerprint::build_rfp_overrides(&arg_str(args, "mode")?)
        })),
        "fingerprint.nativePrefs" => {
            let cfg_value = arg_obj(args, "config")?;
            let cfg = shield_config_from_json(&cfg_value);
            let prefs = fingerprint::build_native_gecko_prefs(
                &cfg,
                &arg_str(args, "firefoxVersion")?,
                &arg_str(args, "geckoViewVersion")?,
                &arg_str(args, "systemTag")?,
            );
            Ok(json!({"prefs": prefs_to_json(&prefs)}))
        }

        // Logging formatting
        "log.sanitize" => Ok(json!({
            "result": logging::sanitize_message(&arg_str(args, "raw")?)
        })),
        "log.truncate" => {
            let max = arg_non_neg_usize(args, "max", Some(1200))?;
            Ok(json!({
                "result": logging::truncate_chars(&arg_str(args, "raw")?, max)
            }))
        }
        "log.cleanMessage" => {
            let max = arg_non_neg_usize(args, "max", Some(1200))?;
            Ok(json!({
                "result": logging::clean_message(&arg_str(args, "raw")?, max)
            }))
        }
        "log.formatHms" => Ok(json!({
            "result": logging::format_hms(arg_i64(args, "epochMs")?, arg_i64(args, "offsetMs")?)
        })),
        "log.formatDateTimeZ" => Ok(json!({
            "result": logging::format_datetime_z(arg_i64(args, "epochMs")?, arg_i64(args, "offsetMs")?)
        })),
        "log.formatFilenameTs" => Ok(json!({
            "result": logging::format_filename_ts(arg_i64(args, "epochMs")?, arg_i64(args, "offsetMs")?)
        })),
        "log.formatEntries" => {
            let entries = parse_log_entries(args);
            Ok(json!({"result": logging::format_entries(&entries)}))
        }
        "log.bufPush" => {
            let ts = arg_i64(args, "ts")?;
            let offset = arg_i64_default(args, "offset", 0);
            let category = arg_str(args, "category")?;
            let message = arg_str(args, "message")?;
            let sanitize = args.get("sanitize").and_then(|v| v.as_bool()).unwrap_or(true);
            logging::buf_push(ts, offset, &category, &message, sanitize);
            Ok(json!({"result": true}))
        }
        "log.bufClear" => {
            logging::buf_clear();
            Ok(json!({"result": true}))
        }
        "log.bufTrim" => {
            let target = arg_i64_default(args, "target", 0).max(0) as usize;
            logging::buf_trim(target);
            Ok(json!({"result": true}))
        }
        "log.bufSnapshot" => Ok(json!({"entries": logging::buf_snapshot_json()})),
        "log.bufFormat" => Ok(json!({"result": logging::buf_format()})),
        "log.bufBuildReport" => Ok(json!({
            "result": logging::buf_build_report(
                arg_i64(args, "nowMs")?,
                arg_i64(args, "nowOffsetMs")?,
                &arg_str(args, "applicationId")?,
                &arg_str(args, "versionName")?,
                arg_i64(args, "versionCode")?,
                &arg_str(args, "geckviewVersion")?,
                arg_bool(args, "captureEnabled"),
                arg_opt_str(args, "activeUrl").as_deref(),
                arg_bool(args, "isDesktopMode"),
                &arg_str(args, "envSummary").unwrap_or_default(),
            )
        })),
        "log.buildWebDebugReport" => {
            let entries = parse_log_entries(args);
            Ok(json!({
                "result": logging::build_webdebug_report(
                    arg_i64(args, "nowMs")?,
                    arg_i64(args, "nowOffsetMs")?,
                    &arg_str(args, "applicationId")?,
                    &arg_str(args, "versionName")?,
                    arg_i64(args, "versionCode")?,
                    &arg_str(args, "geckviewVersion")?,
                    arg_bool(args, "captureEnabled"),
                    arg_opt_str(args, "activeUrl").as_deref(),
                    arg_bool(args, "isDesktopMode"),
                    &arg_str(args, "envSummary").unwrap_or_default(),
                    &entries
                )
            }))
        }
        "log.extractReportVersionCode" => Ok(json!({
            "code": logging::extract_report_version_code(arg_opt_str(args, "report").as_deref())
        })),
        "log.isReportForVersion" => Ok(json!({
            "result": logging::is_report_for_version(
                arg_opt_str(args, "report").as_deref(),
                arg_i64(args, "versionCode")?
            )
        })),
        "log.buildCrashReport" => Ok(json!({
            "result": logging::build_crash_report(
                &arg_str(args, "kind")?,
                arg_i64(args, "nowMs")?,
                arg_i64(args, "nowOffsetMs")?,
                &arg_str(args, "applicationId")?,
                &arg_str(args, "versionName")?,
                arg_i64(args, "versionCode")?,
                &arg_str(args, "manufacturer")?,
                &arg_str(args, "model")?,
                &arg_str(args, "androidRelease")?,
                arg_i64(args, "sdkInt")?,
                &arg_str(args, "processName")?,
                &arg_str(args, "threadName")?,
                &arg_str(args, "dexInfo")?,
                arg_opt_str(args, "extraMessage").as_deref(),
                arg_opt_str(args, "exceptionClass").as_deref(),
                arg_opt_str(args, "exceptionMessage").as_deref(),
                &arg_str(args, "stackTrace")?
            )
        })),
        "log.dedupeKey" => Ok(json!({
            "result": logging::build_dedupe_key(
                &arg_str(args, "tag")?,
                arg_opt_str(args, "throwableClass").as_deref(),
                &arg_str(args, "message")?
            )
        })),
        "log.shouldSuppressNonFatal" => Ok(json!({
            "result": logging::should_suppress_non_fatal(
                &arg_str(args, "lastKey")?,
                arg_i64(args, "lastAtMs")?,
                arg_i64(args, "nowMs")?,
                &arg_str(args, "key")?
            )
        })),

        // Profiles & proxies
        "proxy.parse" => {
            let default_type = arg_str(args, "defaultType").unwrap_or_else(|_| "HTTP".to_string());
            Ok(json!({
                "proxy": profile::parse_proxy(&arg_str(args, "raw")?, &default_type).as_ref().map(proxy_to_json)
            }))
        }
        "proxy.parseBulk" => {
            let default_type = arg_str(args, "defaultType").unwrap_or_else(|_| "SOCKS5".to_string());
            let proxies = profile::parse_proxy_bulk(&arg_str(args, "raw")?, &default_type);
            Ok(json!({
                "proxies": proxies.iter().map(proxy_to_json).collect::<Vec<_>>()
            }))
        }
        "proxy.isEnabled" => Ok(json!({
            "result": profile::proxy_is_enabled(
                &arg_str(args, "type")?,
                &arg_str(args, "host")?,
                arg_i64(args, "port")?
            )
        })),
        "proxy.displaySummary" => Ok(json!({
            "result": profile::proxy_display_summary(
                &arg_str(args, "type")?,
                &arg_str(args, "host")?,
                arg_i64(args, "port")?,
                &arg_str(args, "countryCode").unwrap_or_default(),
                &arg_str(args, "ip").unwrap_or_default(),
                arg_i64_default(args, "latencyMs", -1)
            )
        })),
        "proxy.compactBadge" => Ok(json!({
            "result": profile::proxy_compact_badge(
                &arg_str(args, "type")?,
                &arg_str(args, "host")?,
                arg_i64(args, "port")?,
                &arg_str(args, "countryCode").unwrap_or_default()
            )
        })),
        "savedProxy.displayTitle" => Ok(json!({
            "result": profile::saved_proxy_display_title(
                &arg_str(args, "label").unwrap_or_default(),
                &arg_str(args, "type")?,
                &arg_str(args, "host")?,
                arg_i64(args, "port")?,
                &arg_str(args, "countryCode").unwrap_or_default()
            )
        })),
        "geo.dataUri" => Ok(json!({
            "result": profile::geolocation_data_uri(
                arg_f64(args, "lat", 0.0),
                arg_f64(args, "lon", 0.0),
                arg_f64(args, "accuracy", 100.0)
            )
        })),
        "geo.isValid" => Ok(json!({
            "result": profile::geolocation_valid(
                arg_bool(args, "enabled"),
                arg_f64(args, "lat", 0.0),
                arg_f64(args, "lon", 0.0)
            )
        })),
        "locale.forCountryCode" => Ok(json!({
            "result": profile::country_locale(arg_opt_str(args, "countryCode").as_deref())
        })),
        "geo.parseJson" => {
            let r = profile::parse_geo_json(
                &arg_str(args, "raw")?,
                &arg_str(args, "provider")?,
                arg_i64(args, "latencyMs")?,
            );
            Ok(json!({
                "result": {
                    "ok": r.ok,
                    "exitIp": r.exit_ip,
                    "country": r.country,
                    "countryCode": r.country_code,
                    "city": r.city,
                    "timezone": r.timezone,
                    "suggestedLocale": r.suggested_locale,
                    "isp": r.isp,
                    "latitude": r.latitude,
                    "longitude": r.longitude,
                    "latencyMs": r.latency_ms,
                    "errorMessage": r.error_message
                }
            }))
        }
        "gpu.optionsForPreset" => Ok(json!({
            "options": profile::gpu_options_for_preset(&arg_str(args, "preset")?)
                .iter()
                .map(|(a, b)| json!([a, b]))
                .collect::<Vec<_>>()
        })),
        "gpu.shortLabelFor" => Ok(json!({
            "result": profile::gpu_short_label_for(
                &arg_str(args, "preset")?,
                &arg_str(args, "renderer")?
            )
        })),
        "profile.newContextId" => Ok(json!({
            "result": profile::new_context_id(&arg_str(args, "profileId")?)
        })),
        "profile.effectiveCores" => Ok(json!({
            "result": profile::effective_hardware_concurrency(arg_i64(args, "override")?)
        })),
        "profile.hardwareSummary" => Ok(json!({
            "result": profile::hardware_summary(
                &arg_str(args, "presetShortLabel")?,
                &arg_str(args, "gpuLabel")?,
                arg_i64(args, "cores")?,
                &arg_str(args, "screenLabel")?
            )
        })),
        "proxy.basicAuthHeader" => Ok(json!({
            "result": profile::basic_auth_header(
                &arg_str(args, "username")?,
                &arg_str(args, "password")?
            )
        })),
        "proxy.formatAuthority" => Ok(json!({
            "result": profile::format_authority(&arg_str(args, "host")?, arg_i64(args, "port")?)
        })),
        "proxy.isNumericIpLiteral" => Ok(json!({
            "result": profile::is_numeric_ip_literal(&arg_str(args, "host")?)
        })),
        "proxy.socks5Greeting" => Ok(json!({
            "bytes": b64_encode(&profile::socks5_greeting_bytes(arg_bool(args, "hasAuth")))
        })),
        "proxy.socks5Auth" => Ok(json!({
            "bytes": profile::socks5_auth_bytes(
                &arg_str(args, "username")?,
                &arg_str(args, "password")?
            )
            .map(|b| b64_encode(&b))
        })),
        "proxy.socks5Connect" => Ok(json!({
            "bytes": profile::socks5_connect_request(
                &arg_str(args, "host")?,
                arg_i64(args, "port")?
            )
            .map(|b| b64_encode(&b))
        })),
        "proxy.socks4aRequest" => Ok(json!({
            "bytes": b64_encode(&profile::socks4a_request(
                &arg_str(args, "host")?,
                arg_i64(args, "port")?,
                &arg_str(args, "username").unwrap_or_default()
            ))
        })),
        "proxy.httpConnect" => Ok(json!({
            "bytes": b64_encode(&profile::http_connect_request(
                &arg_str(args, "host")?,
                arg_i64(args, "port")?,
                arg_opt_str(args, "authHeader").as_deref()
            ))
        })),
        "proxy.geckoPrefs" => {
            let prefs = profile::build_proxy_gecko_prefs(
                &arg_str(args, "type")?,
                arg_bool(args, "enabled"),
                arg_i64(args, "port")?,
            );
            Ok(json!({"prefs": prefs_to_json(&prefs)}))
        }
        "relay.userAgent" => Ok(json!({
            "result": profile::relay_user_agent(
                &arg_str(args, "firefoxVersion")?,
                &arg_str(args, "androidVersion")?
            )
        })),
        "relay.startListener" => {
            let cfg = relay_listener::RelayCfg {
                upstream_url: arg_str(args, "upstreamUrl")?,
                firefox_version: arg_str(args, "firefoxVersion")?,
                android_version: arg_str(args, "androidVersion")?,
                use_upcall: arg_bool(args, "useUpcall"),
            };
            Ok(json!({"result": relay_listener::start(cfg)}))
        }
        "relay.stopListener" => {
            relay_listener::stop();
            Ok(json!({"result": true}))
        }

        // Workspace tools & agent/filter-repo helpers
        "ws.executeTool" => {
            let root = arg_str(args, "root")?;
            let tool = arg_str(args, "tool")?;
            let empty = json!({});
            let tool_args = args.get("args").unwrap_or(&empty);
            let (ok, output) = workspace::execute_tool(&root, &tool, tool_args);
            Ok(json!({"ok": ok, "output": output}))
        }
        "ws.capOutput" => Ok(json!({
            "result": workspace::cap_output(&arg_str(args, "raw")?)
        })),
        "ws.searchFiles" => {
            let root = arg_str(args, "root")?;
            let dir = arg_str(args, "dir")?;
            let query = arg_str(args, "query")?;
            let root_path = std::fs::canonicalize(&root)
                .unwrap_or_else(|_| std::path::PathBuf::from(&root));
            let safe_dir = workspace::ws_resolve_safe_path(&root_path, &dir)
                .map_err(|_| "dir escapes workspace root".to_string())?;
            Ok(json!({
                "result": workspace::search_files(
                    &root_path.to_string_lossy(),
                    &safe_dir.to_string_lossy(),
                    &query
                )
            }))
        }
        "ws.isBinaryBytes" => Ok(json!({
            "result": workspace::is_binary_bytes(&base64_arg(args, "bytes")?)
        })),
        "ws.isDestructiveCommand" => Ok(json!({
            "result": workspace::is_destructive_command(&arg_str(args, "command")?)
        })),
        "ws.pathWithinRoot" => Ok(json!({
            "result": workspace::path_within_root(&arg_str(args, "root")?, &arg_str(args, "target")?)
        })),
        "ws.kotlinLineCount" => Ok(json!({
            "result": workspace::kotlin_line_count(&arg_str(args, "text")?) as i64
        })),
        "ws.formatReadSlice" => Ok(json!({
            "result": workspace::format_read_slice(
                &arg_str(args, "path")?,
                &arg_str(args, "text")?,
                arg_i64(args, "startLine")?,
                arg_i64(args, "explicitEnd")?
            )
        })),
        "agent.isSafeMcpEndpointUrl" => Ok(json!({
            "result": workspace::is_safe_mcp_endpoint_url(&arg_str(args, "raw")?)
        })),
        "agent.redactBearerTokens" => Ok(json!({
            "result": workspace::redact_bearer_tokens(&arg_str(args, "text")?)
        })),
        "filterrepo.looksLikeHtmlErrorPage" => Ok(json!({
            "result": workspace::looks_like_html_error_page(&arg_str(args, "text")?)
        })),
        "filterrepo.deriveCustomLabel" => Ok(json!({
            "result": workspace::derive_custom_label(&arg_str(args, "rawUrl")?)
        })),
        "filterrepo.sha256Short" => Ok(json!({
            "result": workspace::sha256_short(&arg_str(args, "input")?)
        })),
        "filterrepo.downloadToStore" => {
            let url = arg_str(args, "url")?;
            if !adblock::is_valid_https_endpoint(&url) {
                return Ok(json!({"status": "failed", "error": "Invalid HTTPS URL"}));
            }
            let store_key = arg_str(args, "storeKey")?;
            let etag = arg_opt_str(args, "etag").unwrap_or_default();
            let max_bytes = arg_i64_default(args, "maxBytes", 12 * 1024 * 1024)
                .clamp(1024, 16 * 1024 * 1024) as usize;
            let connect_ms = arg_i64_default(args, "connectTimeoutMs", 12_000).clamp(1_000, 60_000) as u64;
            let read_ms = arg_i64_default(args, "readTimeoutMs", 25_000).clamp(1_000, 120_000) as u64;
            let proxy = match http_io::ProxySpec::from_json_checked(args.get("proxy")) {
                Ok(p) => p,
                Err(e) => return Ok(json!({"status": "failed", "error": e})),
            };
            let mut req_headers = vec![
                ("User-Agent".to_string(), "DextopBrowser/1.0".to_string()),
                ("Accept".to_string(), "text/plain,*/*;q=0.8".to_string()),
            ];
            if !etag.trim().is_empty() {
                req_headers.push(("If-None-Match".to_string(), etag.trim().to_string()));
            }
            let resp = match http_io::http_request_proxied(
                "GET",
                &url,
                &req_headers,
                &[],
                &proxy,
                std::time::Duration::from_millis(connect_ms),
                std::time::Duration::from_millis(read_ms),
                4,
                true,
                max_bytes,
            ) {
                Ok(r) => r,
                Err(e) => return Ok(json!({"status": "failed", "error": e})),
            };
            if resp.status == 304 {
                return Ok(json!({"status": "not_modified", "etag": etag}));
            }
            if !(200..=299).contains(&resp.status) {
                return Ok(json!({"status": "failed", "error": format!("HTTP {}", resp.status)}));
            }
            let text = match std::str::from_utf8(&resp.body) {
                Ok(s) => s,
                Err(_) => return Ok(json!({"status": "failed", "error": "Invalid UTF-8 filter list"})),
            };
            if text.trim().is_empty() {
                return Ok(json!({"status": "failed", "error": "Empty filter list"}));
            }
            if workspace::looks_like_html_error_page(text) {
                return Ok(json!({"status": "failed", "error": "Unexpected HTML response"}));
            }
            let resp_etag = resp.header("etag").unwrap_or_default().trim().to_string();
            let size = resp.body.len() as i64;
            match store::bytes_write(&store_key, &resp.body) {
                Ok(true) => Ok(json!({"status": "updated", "etag": resp_etag, "size": size})),
                _ => Ok(json!({"status": "failed", "error": "Failed to write filter cache"})),
            }
        }
        "http.fetch" => {
            let url = arg_str(args, "url")?;
            let method = arg_opt_str(args, "method").unwrap_or_else(|| "GET".to_string());
            let max_bytes = arg_i64_default(args, "maxBytes", 1024 * 1024)
                .clamp(1024, 16 * 1024 * 1024) as usize;
            let connect_ms = arg_i64_default(args, "connectTimeoutMs", 10_000).clamp(1_000, 60_000) as u64;
            let read_ms = arg_i64_default(args, "readTimeoutMs", 12_000).clamp(1_000, 120_000) as u64;
            let max_redirects = arg_i64_default(args, "maxRedirects", 4).clamp(0, 8) as usize;
            let require_https = args.get("requireHttps").and_then(|v| v.as_bool()).unwrap_or(false);
            let proxy = match http_io::ProxySpec::from_json_checked(args.get("proxy")) {
                Ok(p) => p,
                Err(e) => return Ok(json!({"ok": false, "status": 0, "error": e})),
            };
            let req_headers: Vec<(String, String)> = args
                .get("headers")
                .and_then(|v| v.as_object())
                .map(|m| {
                    m.iter()
                        .filter_map(|(k, v)| v.as_str().map(|s| (k.clone(), s.to_string())))
                        .collect()
                })
                .unwrap_or_default();
            match http_io::http_request_proxied(
                &method,
                &url,
                &req_headers,
                &[],
                &proxy,
                std::time::Duration::from_millis(connect_ms),
                std::time::Duration::from_millis(read_ms),
                max_redirects,
                require_https,
                max_bytes,
            ) {
                Ok(resp) => Ok(json!({
                    "ok": (200..=299).contains(&resp.status),
                    "status": resp.status,
                    "etag": resp.header("etag").unwrap_or_default(),
                    "contentType": resp.header("content-type").unwrap_or_default(),
                    "body": String::from_utf8_lossy(&resp.body).into_owned(),
                })),
                Err(e) => Ok(json!({"ok": false, "status": 0, "error": e})),
            }
        }
        "filterrepo.metaRev" => {
            let parts: Vec<(String, bool, Option<(i64, i64)>, i64)> = args
                .get("parts")
                .and_then(|v| v.as_array())
                .map(|arr| {
                    arr.iter()
                        .map(|o| {
                            let cached = o.get("cachedLen").and_then(|x| x.as_i64()).map(|len| {
                                (len, o.get("cachedMtime").and_then(|x| x.as_i64()).unwrap_or(0))
                            });
                            (
                                o.get("id").and_then(|x| x.as_str()).unwrap_or("").to_string(),
                                o.get("enabled").and_then(|x| x.as_bool()).unwrap_or(false),
                                cached,
                                o.get("hint").and_then(|x| x.as_i64()).unwrap_or(0),
                            )
                        })
                        .collect()
                })
                .unwrap_or_default();
            Ok(json!({
                "result": workspace::meta_rev(&parts, arg_bool(args, "abpindoEnabled"))
            }))
        }
        "repo.scopedKey" => Ok(json!({
            "result": workspace::scoped_key(&arg_str(args, "profileId")?, &arg_str(args, "baseKey")?)
        })),

        // Torrent peer wire codec
        "peer.buildHandshake" => Ok(json!({
            "bytes": b64_encode(&torrent::build_peer_handshake(
                &base64_arg(args, "infoHash")?,
                &base64_arg(args, "peerId")?
            ))
        })),
        "peer.parseHandshake" => {
            let parsed = torrent::parse_peer_handshake(
                &base64_arg(args, "header")?,
                &base64_arg(args, "infoHash")?,
            )?;
            Ok(json!({
                "peerIdText": parsed.peer_id_text,
                "supportsExtensions": parsed.supports_extensions
            }))
        }
        "peer.frameMessage" => Ok(json!({
            "bytes": b64_encode(&torrent::frame_peer_message(
                (arg_i64(args, "id")? & 0xFF) as u8,
                &base64_arg(args, "payload")?
            ))
        })),
        "peer.keepAlive" => Ok(json!({
            "bytes": b64_encode(&torrent::keep_alive_frame())
        })),
        "peer.haveMessage" => Ok(json!({
            "bytes": b64_encode(&torrent::have_message(arg_i64(args, "piece")? as i32))
        })),
        "peer.extendedHandshake" => Ok(json!({
            "bytes": b64_encode(&torrent::extended_handshake_frame())
        })),
        "peer.extendedMessage" => Ok(json!({
            "bytes": b64_encode(&torrent::extended_message_frame(
                (arg_i64(args, "id")? & 0xFF) as u8,
                &base64_arg(args, "payload")?
            ))
        })),

        // MCP server dispatch core & header guards
        "mcpserver.toolDefinitions" => Ok(json!({
            "tools": mcp_listener::default_tools()
        })),
        "mcpserver.startListener" => {
            let preferred = arg_u16_port(args, "preferredPort", Some(0), true)?;
            let tools = match args.get("tools") {
                Some(t) if t.is_array() && !t.as_array().map(|a| a.is_empty()).unwrap_or(true) => t.clone(),
                _ => mcp_listener::default_tools(),
            };
            let cfg = mcp_listener::McpConfig {
                token: arg_str(args, "token")?,
                require_auth: arg_bool(args, "requireAuth"),
                session_id: arg_str(args, "sessionId")?,
                version: arg_str(args, "version")?,
                tools,
            };
            let port = mcp_listener::start(preferred, cfg)?;
            Ok(json!({"result": port}))
        }
        "mcpserver.stopListener" => {
            mcp_listener::stop();
            Ok(json!({"result": true}))
        }
        "mcpserver.updateListenerConfig" => {
            let token = arg_opt_str(args, "token");
            let require_auth = if args.get("requireAuth").is_some() {
                Some(arg_bool(args, "requireAuth"))
            } else {
                None
            };
            mcp_listener::update(token, require_auth);
            Ok(json!({"result": true}))
        }
        "mcpserver.isLoopbackHostHeader" => Ok(json!({
            "result": mcp::is_loopback_host_header(arg_opt_str(args, "host").as_deref())
        })),
        "mcpserver.isAllowedOriginHeader" => Ok(json!({
            "result": mcp::is_allowed_origin_header(arg_opt_str(args, "origin").as_deref())
        })),
        "mcpserver.constantTimeBearerMatches" => Ok(json!({
            "result": mcp::constant_time_bearer_matches(
                arg_opt_str(args, "auth").as_deref(),
                &arg_str(args, "token")?
            )
        })),
        "mcpserver.antigravitySnippet" => Ok(json!({
            "result": mcp::build_antigravity_config_snippet(
                &arg_str(args, "endpointUrl")?,
                arg_bool(args, "requireAuth"),
                &arg_str(args, "authToken").unwrap_or_default()
            )
        })),
        "mcpserver.classify" => {
            let req = args.get("req").ok_or_else(|| "missing arg: req".to_string())?;
            let default_tools_val;
            let tools_ref = match args.get("tools") {
                Some(t) if !t.is_null() => t,
                _ => {
                    default_tools_val = mcp_listener::default_tools();
                    &default_tools_val
                }
            };
            match mcp::dispatch_classify(
                req,
                &arg_str(args, "serverVersion")?,
                tools_ref,
            ) {
                mcp::DispatchOutcome::None => Ok(json!({"kind": "none"})),
                mcp::DispatchOutcome::Respond(resp) => {
                    Ok(json!({"kind": "respond", "response": resp}))
                }
                mcp::DispatchOutcome::Call { id, name, arguments } => Ok(json!({
                    "kind": "call", "id": id, "name": name, "arguments": arguments
                })),
            }
        }
        "mcpserver.callResult" => {
            let id: Value = args
                .get("idJson")
                .and_then(|v| v.as_str())
                .and_then(|s| serde_json::from_str(s).ok())
                .unwrap_or(Value::Null);
            let content: Value = args
                .get("contentJson")
                .and_then(|v| v.as_str())
                .and_then(|s| serde_json::from_str(s).ok())
                .unwrap_or(Value::Null);
            Ok(json!({
                "response": mcp::build_call_result(&id, &content, arg_bool(args, "isError"))
            }))
        }

        // v1.2.0 Tier A/B additions
        "repo.filterProfiles" => {
            let items: Vec<(String, String, String, String, String, String, String, String)> = args
                .get("items")
                .and_then(|v| v.as_array())
                .map(|arr| {
                    arr.iter()
                        .map(|o| {
                            let g = |k: &str| o.get(k).and_then(|x| x.as_str()).unwrap_or("").to_string();
                            (g("name"), g("notes"), g("label"), g("gpu"), g("host"), g("ip"), g("cc"), g("tz"))
                        })
                        .collect()
                })
                .unwrap_or_default();
            let refs: Vec<(&str, &str, &str, &str, &str, &str, &str, &str)> = items
                .iter()
                .map(|t| (t.0.as_str(), t.1.as_str(), t.2.as_str(), t.3.as_str(), t.4.as_str(), t.5.as_str(), t.6.as_str(), t.7.as_str()))
                .collect();
            Ok(json!({
                "indices": repo::filter_profile_indices(&refs, &arg_str(args, "query").unwrap_or_default())
            }))
        }
        "repo.normalizeProfile" => {
            let count = arg_non_neg_usize(args, "count", Some(0))?;
            let n = repo::normalize_profile_decision(
                &arg_str(args, "id").unwrap_or_default(),
                &arg_str(args, "name").unwrap_or_default(),
                count,
                arg_opt_str(args, "contextId").as_deref(),
                &arg_str(args, "timezone").unwrap_or_default(),
                &arg_str(args, "locale").unwrap_or_default(),
                &arg_str(args, "seed").unwrap_or_default(),
            );
            Ok(json!({
                "safeId": n.safe_id,
                "name": n.name,
                "contextId": n.context_id,
                "timezone": n.timezone,
                "locale": n.locale,
                "seedValid": n.seed_valid
            }))
        }
        "repo.requiresRestart" => Ok(json!({
            "result": repo::requires_restart_for_coherence(
                &arg_str(args, "targetTz")?,
                &arg_str(args, "bootTz")?,
                &arg_str(args, "targetScreen")?,
                &arg_str(args, "bootScreen")?,
            )
        })),
        "repo.savedProxyUpsert" => {
            let existing_raw: Vec<(String, String, i64, String)> = args
                .get("existing")
                .and_then(|v| v.as_array())
                .map(|arr| {
                    arr.iter()
                        .map(|o| {
                            (
                                o.get("type").and_then(|x| x.as_str()).unwrap_or("").to_string(),
                                o.get("host").and_then(|x| x.as_str()).unwrap_or("").to_string(),
                                o.get("port").and_then(|x| x.as_i64()).unwrap_or(0),
                                o.get("username").and_then(|x| x.as_str()).unwrap_or("").to_string(),
                            )
                        })
                        .collect()
                })
                .unwrap_or_default();
            let existing: Vec<(&str, &str, i64, &str)> = existing_raw
                .iter()
                .map(|t| (t.0.as_str(), t.1.as_str(), t.2, t.3.as_str()))
                .collect();
            let labels: Vec<String> = args
                .get("existingLabels")
                .and_then(|v| v.as_array())
                .map(|a| a.iter().map(|x| x.as_str().unwrap_or("").to_string()).collect())
                .unwrap_or_default();
            let label_refs: Vec<&str> = labels.iter().map(|s| s.as_str()).collect();
            let (index, label) = repo::saved_proxy_upsert_decision(
                &existing,
                &arg_str(args, "type")?,
                &arg_str(args, "host")?,
                arg_i64(args, "port")?,
                &arg_str(args, "username").unwrap_or_default(),
                &arg_str(args, "label").unwrap_or_default(),
                &label_refs,
            );
            Ok(json!({"index": index, "label": label}))
        }
        "repo.savedProxyUpsertBatch" => {
            let to_tuples = |key: &str| -> Vec<(String, String, i64, String, String)> {
                args.get(key)
                    .and_then(|v| v.as_array())
                    .map(|arr| {
                        arr.iter()
                            .map(|o| {
                                (
                                    o.get("type").and_then(|x| x.as_str()).unwrap_or("").to_string(),
                                    o.get("host").and_then(|x| x.as_str()).unwrap_or("").to_string(),
                                    o.get("port").and_then(|x| x.as_i64()).unwrap_or(0),
                                    o.get("username").and_then(|x| x.as_str()).unwrap_or("").to_string(),
                                    o.get("label").and_then(|x| x.as_str()).unwrap_or("").to_string(),
                                )
                            })
                            .collect()
                    })
                    .unwrap_or_default()
            };
            let existing = to_tuples("existing");
            let incoming = to_tuples("incoming");
            let decisions = repo::saved_proxy_upsert_batch(&existing, &incoming);
            Ok(json!({
                "decisions": decisions.into_iter().map(|(i, l)| json!({"index": i, "label": l})).collect::<Vec<_>>()
            }))
        }
        "repo.desktopMigration" => Ok(json!({
            "result": repo::resolve_desktop_mode_migration(
                arg_opt_str(args, "stored").as_deref(),
                arg_bool(args, "alreadyMigrated")
            )
        })),
        "repo.healNeeded" => Ok(json!({
            "result": repo::resolve_update_heal_needed(
                args.get("lastSeen").and_then(|v| v.as_i64()),
                arg_i64(args, "current")?
            )
        })),
        "repo.bookmarkAction" => {
            let ordered = arg_str_vec(args, "urls");
            match repo::bookmark_action(&ordered, &arg_str(args, "target")?) {
                repo::BookmarkAction::Ignore => Ok(json!({"action": "ignore", "index": -1})),
                repo::BookmarkAction::Remove(i) => Ok(json!({"action": "remove", "index": i as i64})),
                repo::BookmarkAction::Add => Ok(json!({"action": "add", "index": -1})),
            }
        }
        "repo.urlInList" => Ok(json!({
            "result": repo::url_in_list(&arg_str_vec(args, "urls"), arg_opt_str(args, "target").as_deref())
        })),
        "repo.exportBookmarks" => {
            let items: Vec<(String, String, i64)> = args
                .get("items")
                .and_then(|v| v.as_array())
                .map(|arr| {
                    arr.iter()
                        .map(|o| {
                            (
                                o.get("url").and_then(|x| x.as_str()).unwrap_or("").to_string(),
                                o.get("title").and_then(|x| x.as_str()).unwrap_or("").to_string(),
                                o.get("createdAt").and_then(|x| x.as_i64()).unwrap_or(0),
                            )
                        })
                        .collect()
                })
                .unwrap_or_default();
            let refs: Vec<(&str, &str, i64)> = items
                .iter()
                .map(|t| (t.0.as_str(), t.1.as_str(), t.2))
                .collect();
            Ok(json!({"result": repo::export_bookmarks_netscape(&refs)}))
        }
        "repo.importBookmarks" => {
            let html = arg_str(args, "html")?;
            let max_items = args
                .get("maxItems")
                .and_then(|v| v.as_u64())
                .unwrap_or(2000) as usize;
            let items: Vec<Value> = repo::import_bookmarks_netscape(&html, max_items)
                .into_iter()
                .map(|(url, title, created_at)| {
                    json!({
                        "url": url,
                        "title": title,
                        "createdAt": created_at,
                    })
                })
                .collect();
            Ok(json!({"items": items}))
        }
        "repo.importBookmarksMerge" => {
            let html = arg_str(args, "html")?;
            let existing = arg_str_vec(args, "existingUrls");
            let max_items = arg_i64_default(args, "maxItems", 2000).clamp(1, 5000) as usize;
            let max_total = arg_i64_default(args, "maxTotal", 5000).clamp(1, 10000) as usize;
            let now_ms = arg_i64_default(args, "nowMs", 0);
            let items: Vec<Value> = repo::import_bookmarks_merge(&html, &existing, max_items, max_total, now_ms)
                .into_iter()
                .map(|(url, title, created_at)| json!({"url": url, "title": title, "createdAt": created_at}))
                .collect();
            Ok(json!({"items": items}))
        }
        "ext.isXpiDownload" => Ok(json!({
            "result": repo::is_xpi_download(&arg_str(args, "url")?, arg_opt_str(args, "mime").as_deref())
        })),
        "ext.resolvePageUri" => Ok(json!({
            "uri": repo::resolve_extension_page_uri(
                arg_opt_str(args, "raw").as_deref(),
                arg_opt_str(args, "base").as_deref()
            )
        })),
        "ext.resolveAmoXpiUrl" => {
            let proxy = http_io::ProxySpec::from_json_checked(args.get("proxy"))?;
            let url = arg_str(args, "slugOrUrl")?;
            Ok(json!({
                "url": repo::resolve_amo_xpi_url(&url, &proxy)
            }))
        }
        "favicon.originKey" => Ok(json!({
            "result": repo::favicon_origin_key(arg_opt_str(args, "url").as_deref())
        })),
        "favicon.hostOf" => Ok(json!({
            "result": repo::favicon_host_of(arg_opt_str(args, "url").as_deref())
        })),
        "favicon.icoPngRange" => Ok(json!({
            "range": repo::embedded_png_range(&base64_arg(args, "bytes")?)
                .map(|(s, e)| json!([s as i64, e as i64]))
        })),
        "fonts.forPreset" => Ok(json!({
            "fonts": repo::fonts_for_preset(&arg_str(args, "preset")?, &arg_str_vec(args, "available"))
        })),
        "fonts.profilesIniCandidates" => Ok(json!({
            "candidates": repo::profiles_ini_candidates(&arg_str(args, "ini")?)
                .iter()
                .map(|(p, rel)| json!([p, rel]))
                .collect::<Vec<_>>()
        })),
        "filterrepo.refreshDue" => {
            let items: Vec<(bool, bool, i64)> = args
                .get("items")
                .and_then(|v| v.as_array())
                .map(|arr| {
                    arr.iter()
                        .map(|o| {
                            (
                                o.get("enabled").and_then(|x| x.as_bool()).unwrap_or(false),
                                o.get("downloaded").and_then(|x| x.as_bool()).unwrap_or(false),
                                o.get("lastUpdated").and_then(|x| x.as_i64()).unwrap_or(0),
                            )
                        })
                        .collect()
                })
                .unwrap_or_default();
            let (manual_only, due) = repo::refresh_due(
                &items,
                arg_bool(args, "force"),
                arg_i64(args, "intervalMs")?,
                arg_i64(args, "now")?,
            );
            Ok(json!({"manualOnly": manual_only, "due": due}))
        }
        "adblock.shouldSkipPrefSync" => Ok(json!({
            "result": adblock::should_skip_pref_sync(arg_bool(args, "hasRuntime"), arg_bool(args, "unchanged"))
        })),
        "adblock.isValidHttpsEndpoint" => Ok(json!({
            "result": adblock::is_valid_https_endpoint(&arg_str(args, "raw")?)
        })),
        "adblock.obliviousDnsPrefs" => {
            let bypass = arg_str_vec(args, "bypassDomains");
            let prefs = adblock::build_oblivious_dns_prefs(
                arg_bool(args, "isActive"),
                arg_opt_str(args, "relayOverride").as_deref(),
                &arg_str(args, "statusRelay").unwrap_or_default(),
                &arg_str(args, "configUri").unwrap_or_default(),
                &arg_str(args, "targetUri").unwrap_or_default(),
                &bypass,
            );
            Ok(json!({"prefs": prefs_to_json(&prefs)}))
        }
        "relay.parseHead" => {
            let head = adblock::parse_relay_request_head(
                &arg_str(args, "requestLine")?,
                &arg_str_vec(args, "headerLines"),
            );
            Ok(json!({
                "partsOk": head.parts_ok,
                "method": head.method,
                "isChunked": head.is_chunked,
                "contentLength": head.content_length,
                "closeAfter": head.close_after,
                "contentType": head.content_type,
                "accept": head.accept
            }))
        }
        "relay.simpleResponseHead" => {
            let body_len = arg_non_neg_usize(args, "bodyLength", Some(0))?;
            Ok(json!({
                "result": adblock::simple_response_head(
                    arg_i64(args, "status")?,
                    &arg_str(args, "reason")?,
                    &arg_str(args, "contentType")?,
                    body_len,
                    arg_bool(args, "close")
                )
            }))
        }
        "download.sanitizeFilename" => Ok(json!({
            "result": download_planner::sanitize_filename(&arg_str(args, "raw")?)
        })),
        "download.headerIgnoreCase" => {
            let headers: Vec<(String, String)> = args
                .get("headers")
                .and_then(|v| v.as_array())
                .map(|arr| {
                    arr.iter()
                        .filter_map(|p| p.as_array())
                        .filter_map(|pair| {
                            if pair.len() >= 2 {
                                Some((
                                    pair[0].as_str()?.to_string(),
                                    pair[1].as_str()?.to_string(),
                                ))
                            } else {
                                None
                            }
                        })
                        .collect()
                })
                .unwrap_or_default();
            Ok(json!({
                "value": download_planner::header_ignore_case(&headers, &arg_str(args, "target")?)
            }))
        }
        "download.redirectDecision" => {
            match download_planner::redirect_decision(
                arg_i64(args, "code")?,
                arg_bool(args, "hasLocation"),
                arg_i64(args, "redirectsDone")?,
                arg_i64(args, "maxRedirects")?,
                arg_bool(args, "curHttps"),
                arg_bool(args, "nextHttp"),
            ) {
                download_planner::RedirectDecision::Return => Ok(json!({"action": "return"})),
                download_planner::RedirectDecision::Redirect => Ok(json!({"action": "redirect"})),
                download_planner::RedirectDecision::Error(msg) => {
                    Ok(json!({"action": "error", "message": msg}))
                }
            }
        }
        "download.nextUniqueId" => Ok(json!({
            "result": download_planner::next_unique_id(arg_i64(args, "prev")?, arg_i64(args, "now")?)
        })),

        "torrent.verifyPiece" => {
            let expected = base64_arg(args, "hash")?;
            Ok(json!({
                "result": torrent::verify_piece_single(&expected, &base64_arg(args, "data")?)
            }))
        }
        "torrent.syntheticId" => Ok(json!({
            "result": torrent::synthetic_download_id(&arg_str(args, "infoHashHex")?)
        })),
        "torrent.effectiveWanted" => {
            let file_count = arg_non_neg_usize(args, "fileCount", Some(0))?;
            Ok(json!({
                "indices": torrent::effective_wanted_indices(
                    file_count,
                    &i64_array_arg(args, "wanted")
                )
            }))
        }
        "torrent.totalSelectedBytes" => Ok(json!({
            "result": torrent::total_selected_bytes(
                &i64_array_arg(args, "lengths"),
                &i64_array_arg(args, "wanted")
            )
        })),
        "torrent.isActiveDownloading" => Ok(json!({
            "result": torrent::is_active_downloading_state(&arg_str(args, "state")?)
        })),
        "torrent.createSession" => {
            let id = torrent_session::create_session(session_create_args(args, None)?)?;
            Ok(json!({"id": id}))
        }
        "torrent.sessionStart" => {
            session_or_err(&arg_str(args, "id")?)?.start();
            Ok(json!({"ok": true}))
        }
        "torrent.sessionPause" => {
            session_or_err(&arg_str(args, "id")?)?.pause();
            Ok(json!({"ok": true}))
        }
        "torrent.sessionDispose" => {
            session_or_err(&arg_str(args, "id")?)?.dispose();
            Ok(json!({"ok": true}))
        }
        "torrent.sessionSetWanted" => {
            let session = session_or_err(&arg_str(args, "id")?)?;
            let files: std::collections::HashSet<i64> =
                i64_array_arg(args, "files").into_iter().collect();
            session.set_wanted_files(files, arg_bool(args, "seedAfterComplete"));
            Ok(json!({"ok": true}))
        }
        "torrent.sessionAddPeer" => {
            let session = session_or_err(&arg_str(args, "id")?)?;
            let port = arg_u16_port(args, "port", None, false)?;
            session.add_peer_endpoint(arg_str(args, "host")?, port);
            Ok(json!({"ok": true}))
        }
        "torrent.sessionSnapshot" => {
            let session = session_or_err(&arg_str(args, "id")?)?;
            Ok(session.snapshot_json())
        }
        "torrent.sessionMetainfo" => {
            let session = session_or_err(&arg_str(args, "id")?)?;
            Ok(json!({"metainfo": session.metainfo_json().unwrap_or(Value::Null)}))
        }
        "torrent.snapshotError" => Ok(json!({
            "result": torrent::snapshot_error_text(
                &arg_str(args, "state")?,
                &arg_str(args, "errorMessage").unwrap_or_default(),
                arg_i64(args, "peerCount")?,
                &arg_str(args, "lastTrackerError").unwrap_or_default()
            )
        })),
        "torrent.downloadStatus" => Ok(json!({
            "result": torrent::download_status_for_state(&arg_str(args, "label")?)
        })),
        "torrent.detailLine" => Ok(json!({
            "result": torrent::torrent_detail_line(
                &arg_str(args, "label")?,
                arg_i64(args, "peerCount")?,
                arg_i64(args, "downSpeed")?,
                arg_i64(args, "upSpeed")?,
                arg_i64(args, "totalBytes")?,
                arg_i64(args, "downloadedBytes")?,
                &arg_str(args, "errorMessage").unwrap_or_default()
            )
        })),
        "proxy.parseHttpHead" => {
            let head = profile::parse_proxy_request_head(
                &arg_str(args, "requestLine")?,
                &arg_str_vec(args, "headerLines"),
            );
            Ok(json!({
                "partsOk": head.parts_ok,
                "method": head.method,
                "target": head.target,
                "version": head.version,
                "headers": head.headers.iter().map(|(k, v)| json!([k, v])).collect::<Vec<_>>()
            }))
        }
        "proxy.parseConnectTarget" => Ok(json!({
            "target": profile::parse_connect_target(&arg_str(args, "raw")?)
                .map(|(h, p)| json!([h, p]))
        })),
        "proxy.httpErrorResponse" => Ok(json!({
            "result": profile::http_error_response(arg_i64(args, "code")?, &arg_str(args, "reason")?)
        })),
        "proxy.configureListener" => {
            let kind = match arg_str(args, "type")?.as_str() {
                "SOCKS5" => proxy_listener::ProxyKind::Socks5,
                "SOCKS4A" => proxy_listener::ProxyKind::Socks4a,
                "HTTP" => proxy_listener::ProxyKind::Http,
                "HTTPS" => proxy_listener::ProxyKind::Https,
                _ => proxy_listener::ProxyKind::Direct,
            };
            let port = arg_u16_port(args, "port", None, true)?;
            let cfg = proxy_listener::ProxyCfg {
                enabled: arg_bool(args, "enabled"),
                kind,
                host: arg_str(args, "host")?,
                port,
                username: arg_opt_str(args, "username").unwrap_or_default(),
                password: arg_opt_str(args, "password").unwrap_or_default(),
            };
            Ok(json!({"result": proxy_listener::configure(cfg)}))
        }
        "proxy.stopListener" => {
            proxy_listener::stop();
            Ok(json!({"result": true}))
        }
        "proxy.socks5GreetingOk" => Ok(json!({
            "result": arg_i64(args, "ver")? == 0x05 && arg_i64(args, "nMethods")? > 0
        })),
        "proxy.socks5ClientDecision" => {
            let header = base64_arg(args, "header")?;
            let decision = profile::socks5_client_request_decision(&header);
            let (kind, reply): (&str, Option<Vec<u8>>) = match decision {
                profile::Socks5ClientDecision::Close => ("close", None),
                profile::Socks5ClientDecision::CmdUnsupported => {
                    ("cmdUnsupported", Some(profile::socks5_reply_bytes(0x07).to_vec()))
                }
                profile::Socks5ClientDecision::AddrUnsupported => {
                    ("addrUnsupported", Some(profile::socks5_reply_bytes(0x08).to_vec()))
                }
                profile::Socks5ClientDecision::NeedIpv4 => ("needIpv4", None),
                profile::Socks5ClientDecision::NeedDomain => ("needDomain", None),
                profile::Socks5ClientDecision::NeedIpv6 => ("needIpv6", None),
            };
            Ok(json!({
                "kind": kind,
                "replyBytes": reply.map(|b| b64_encode(&b))
            }))
        }
        "proxy.socks5Domain" => Ok(json!({
            "result": profile::socks5_domain(&base64_arg(args, "bytes")?)
        })),
        "proxy.socks5Reply" => Ok(json!({
            "bytes": b64_encode(&profile::socks5_reply_bytes(
                (arg_i64(args, "code")? & 0xFF) as u8
            ))
        })),
        "profile.generatorAssembly" => {
            let a = profile::generator_assembly(
                arg_non_neg_usize(args, "osIndex", Some(0))?,
                arg_non_neg_usize(args, "gpuIndex", Some(0))?,
                arg_non_neg_usize(args, "coresIndex", Some(0))?,
                arg_non_neg_usize(args, "screenIndex", Some(0))?,
                arg_non_neg_usize(args, "colorIndex", Some(0))?,
                arg_bool(args, "proxyEnabled"),
                &arg_str(args, "proxyTimezone").unwrap_or_default(),
                &arg_str(args, "proxyCountryCode").unwrap_or_default(),
                args.get("proxyLat").and_then(|v| v.as_f64()),
                args.get("proxyLon").and_then(|v| v.as_f64()),
            );
            Ok(json!({
                "preset": a.preset,
                "gpuRenderer": a.gpu_renderer,
                "gpuShortLabel": a.gpu_short_label,
                "cores": a.cores,
                "screenPreset": a.screen_preset,
                "colorTag": a.color_tag,
                "webRtcPolicy": a.web_rtc_policy,
                "timezoneOverride": a.timezone_override,
                "localeOverride": a.locale_override,
                "geolocationEnabled": a.geolocation_enabled,
                "geolocationLat": a.geolocation_lat,
                "geolocationLon": a.geolocation_lon
            }))
        }
        "mcpbridge.resolveTabIndex" => Ok(json!({
            "index": mcp::resolve_tab_index(
                &arg_str_vec(args, "ids"),
                arg_opt_str(args, "activeId").as_deref(),
                &arg_str(args, "requested").unwrap_or_default()
            )
        })),

        other => Err(format!("unknown method: {other}")),
    }
}

fn base64_arg(args: &Value, key: &str) -> Result<Vec<u8>, String> {
    b64_decode(&arg_str(args, key)?)
}

fn hex_decode(s: &str) -> Option<Vec<u8>> {
    let clean = s.trim();
    if clean.len() % 2 != 0 {
        return None;
    }
    let b = clean.as_bytes();
    let mut out = Vec::with_capacity(b.len() / 2);
    for i in (0..b.len()).step_by(2) {
        out.push(u8::from_str_radix(std::str::from_utf8(&b[i..i + 2]).ok()?, 16).ok()?);
    }
    Some(out)
}

// --- Binary dispatch -------------------------------------------------------
// Companion channel to `dispatch`: bulk bytes travel as a raw JNI byte array
// instead of base64 inside a JSON string (+33% size, UTF-16 jstring copies).
// Existing JSON methods remain for control-plane calls; this routes the
// binary-heavy torrent/peer/proxy/favicon paths.

pub fn dispatch_binary(method: &str, args: &Value, payload: &[u8]) -> Result<Vec<u8>, String> {
    match method {
        "torrent.verifyPiece" => {
            let hash = hex_decode(&arg_str(args, "hashHex")?)
                .ok_or_else(|| "bad `hashHex`".to_string())?;
            Ok(vec![torrent::verify_piece_single(&hash, payload) as u8])
        }
        "torrent.sha1" => Ok(crate::sha1::sha1(payload).to_vec()),
        "qr.encode" => {
            let text = arg_str(args, "text")?;
            crate::qr::encode_packed(&text)
                .ok_or_else(|| "URL empty or too long for QR (max 192 bytes)".to_string())
        }
        "qr.decode" => {
            let w = arg_i64(args, "width")? as usize;
            let h = arg_i64(args, "height")? as usize;
            let results = crate::qr::decode_luma(w, h, payload)?;
            Ok(json!({ "codes": results }).to_string().into_bytes())
        }
        "peer.buildHandshake" => {
            let info_hash = hex_decode(&arg_str(args, "infoHashHex")?)
                .ok_or_else(|| "bad `infoHashHex`".to_string())?;
            let peer_id = hex_decode(&arg_str(args, "peerIdHex")?)
                .ok_or_else(|| "bad `peerIdHex`".to_string())?;
            Ok(torrent::build_peer_handshake(&info_hash, &peer_id))
        }
        "peer.parseHandshake" => {
            let info_hash = hex_decode(&arg_str(args, "infoHashHex")?)
                .ok_or_else(|| "bad `infoHashHex`".to_string())?;
            let parsed = torrent::parse_peer_handshake(payload, &info_hash)?;
            Ok(json!({
                "peerIdText": parsed.peer_id_text,
                "supportsExtensions": parsed.supports_extensions
            })
            .to_string()
            .into_bytes())
        }
        "peer.frameMessage" => Ok(torrent::frame_peer_message(
            (arg_i64(args, "id")? & 0xFF) as u8,
            payload,
        )),
        "peer.extendedMessage" => Ok(torrent::extended_message_frame(
            (arg_i64(args, "id")? & 0xFF) as u8,
            payload,
        )),
        "peer.keepAlive" => Ok(torrent::keep_alive_frame().to_vec()),
        "peer.haveMessage" => Ok(torrent::have_message(arg_i64(args, "piece")? as i32)),
        "peer.extendedHandshake" => Ok(torrent::extended_handshake_frame()),
        "torrent.trackerAnnounceRequest" => {
            let info_hash = hex_decode(&arg_str(args, "infoHashHex")?)
                .ok_or_else(|| "bad `infoHashHex`".to_string())?;
            let peer_id = hex_decode(&arg_str(args, "peerIdHex")?)
                .ok_or_else(|| "bad `peerIdHex`".to_string())?;
            torrent::build_udp_announce_request(
                arg_i64(args, "connectionId")?,
                arg_i64(args, "transactionId")? as i32,
                &info_hash,
                &peer_id,
                arg_i64(args, "downloaded")?,
                arg_i64(args, "left")?,
                arg_i64(args, "uploaded")?,
                arg_i64(args, "event")?,
                arg_i64_default(args, "ip", 0) as i32,
                arg_i64(args, "key")? as i32,
                arg_i64(args, "listenPort")?,
            )
        }
        "torrent.bencodeEncode" => {
            let tree = tree_from_json(args.get("tree").ok_or("missing arg: tree")?)?;
            Ok(torrent::bencode_encode(&tree))
        }
        "torrent.trackerConnectRequest" => {
            Ok(torrent::build_udp_connect_request(arg_i64(args, "transactionId")? as i32))
        }
        "store.readText" => {
            let name = arg_str(args, "name")?;
            store::text_read(&name)?
                .map(|s| s.into_bytes())
                .ok_or_else(|| "store entry missing".to_string())
        }
        "store.writeText" => {
            let name = arg_str(args, "name")?;
            let text = std::str::from_utf8(payload).map_err(|_| "payload not UTF-8".to_string())?;
            Ok(vec![store::text_write(&name, text)? as u8])
        }
        "proxy.socks5Greeting" => Ok(profile::socks5_greeting_bytes(arg_bool(args, "hasAuth")).to_vec()),
        "proxy.socks5Auth" => profile::socks5_auth_bytes(
            &arg_str(args, "username")?,
            &arg_str(args, "password")?,
        )
        .ok_or_else(|| "socks5 auth credentials too long".to_string()),
        "proxy.socks5Connect" => profile::socks5_connect_request(
            &arg_str(args, "host")?,
            arg_i64(args, "port")?,
        )
        .ok_or_else(|| "socks5 host too long".to_string()),
        "proxy.socks4aRequest" => Ok(profile::socks4a_request(
            &arg_str(args, "host")?,
            arg_i64(args, "port")?,
            &arg_str(args, "username").unwrap_or_default(),
        )),
        "proxy.httpConnect" => Ok(profile::http_connect_request(
            &arg_str(args, "host")?,
            arg_i64(args, "port")?,
            arg_opt_str(args, "authHeader").as_deref(),
        )),
        "proxy.socks5Reply" => {
            Ok(profile::socks5_reply_bytes((arg_i64(args, "code")? & 0xFF) as u8).to_vec())
        }
        "torrent.trackerHttpQuery" => {
            let info_hash = hex_decode(&arg_str(args, "infoHashHex")?)
                .ok_or_else(|| "bad `infoHashHex`".to_string())?;
            let peer_id = hex_decode(&arg_str(args, "peerIdHex")?)
                .ok_or_else(|| "bad `peerIdHex`".to_string())?;
            Ok(json!({
                "query": torrent::build_http_announce_query(
                    &info_hash, &peer_id,
                    arg_i64(args, "listenPort")?,
                    arg_i64(args, "uploaded")?,
                    arg_i64(args, "downloaded")?,
                    arg_i64(args, "left")?,
                    arg_i64(args, "event")?,
                )
            })
            .to_string()
            .into_bytes())
        }
        "torrent.bencodeParse" => {
            let value = torrent::bencode_parse(payload)?;
            Ok(json!({"tree": tree_to_json(&value)}).to_string().into_bytes())
        }
        "torrent.bencodeParsePrefix" => {
            let offset = arg_i64_default(args, "offset", 0).max(0) as usize;
            let (value, consumed) = torrent::bencode_parse_prefix(payload, offset)?;
            Ok(json!({"tree": tree_to_json(&value), "consumed": consumed as i64})
                .to_string()
                .into_bytes())
        }
        "torrent.metainfoParse" => {
            let meta = torrent::parse_metainfo(payload)?;
            Ok(json!({"metainfo": metainfo_to_json(&meta)}).to_string().into_bytes())
        }
        "torrent.trackerParseConnectResponse" => {
            let connection_id = torrent::parse_udp_connect_response(
                payload,
                arg_i64(args, "transactionId")? as i32,
            )?;
            Ok(json!({"connectionId": connection_id}).to_string().into_bytes())
        }
        "torrent.trackerParseAnnounceResponse" => {
            let result = torrent::parse_udp_announce_response(
                payload,
                arg_i64(args, "transactionId")? as i32,
            )?;
            Ok(json!({
                "intervalSec": result.interval_sec,
                "peers": result.peers.iter().map(|(ip, port)| json!({"ip": ip, "port": *port})).collect::<Vec<_>>(),
            })
            .to_string()
            .into_bytes())
        }
        "torrent.trackerParseHttpResponse" => {
            let result = torrent::parse_http_announce_response(payload)?;
            Ok(json!({
                "intervalSec": result.interval_sec,
                "warning": opt_str_value(result.warning),
                "peers": result.peers.iter().map(|(ip, port)| json!({"ip": ip, "port": *port})).collect::<Vec<_>>(),
            })
            .to_string()
            .into_bytes())
        }
        "torrent.trackerParseCompactPeers" => {
            let peers = torrent::parse_compact_peers(payload);
            Ok(json!({
                "peers": peers.iter().map(|(ip, port)| json!({"ip": ip, "port": *port})).collect::<Vec<_>>()
            })
            .to_string()
            .into_bytes())
        }
        "favicon.icoPngRange" => Ok(json!({
            "range": repo::embedded_png_range(payload).map(|(s, e)| json!([s as i64, e as i64]))
        })
        .to_string()
        .into_bytes()),
        "ws.isBinaryBytes" => Ok(json!({"result": workspace::is_binary_bytes(payload)})
            .to_string()
            .into_bytes()),
        "abp.compileFromGzAndHold" => {
            let store_keys = arg_str_vec(args, "storeKeys");
            let mut inline_sources: Vec<(String, String)> = args
                .get("sources")
                .and_then(|v| v.as_array())
                .map(|arr| {
                    arr.iter()
                        .map(|o| {
                            (
                                o.get("id").and_then(|x| x.as_str()).unwrap_or("").to_string(),
                                o.get("rawText").and_then(|x| x.as_str()).unwrap_or("").to_string(),
                            )
                        })
                        .collect()
                })
                .unwrap_or_default();
            if args.get("extraGlobal").and_then(|v| v.as_bool()).unwrap_or(false) {
                inline_sources.push((
                    "dextop_extra_global".to_string(),
                    abp_engine::BUNDLED_EXTRA_GLOBAL_RULES.to_string(),
                ));
            }
            if args.get("extraAbpindo").and_then(|v| v.as_bool()).unwrap_or(false) {
                inline_sources.push((
                    "dextop_extra_abpindo".to_string(),
                    abp_engine::BUNDLED_EXTRA_ABPINDO_RULES.to_string(),
                ));
            }
            let revision = arg_str(args, "revision").unwrap_or_default();
            let mut raw_sources: Vec<(String, &[u8])> = Vec::new();
            let mut pos = 0usize;
            let read_u32_le = |buf: &[u8], p: &mut usize| -> Option<usize> {
                if *p + 4 > buf.len() {
                    return None;
                }
                let v = u32::from_le_bytes([buf[*p], buf[*p + 1], buf[*p + 2], buf[*p + 3]]) as usize;
                *p += 4;
                Some(v)
            };
            if let Some(count) = read_u32_le(payload, &mut pos) {
                if count > 64 {
                    return Err(format!("too many filter sources: {count} (max 64)"));
                }
                for _ in 0..count {
                    let Some(id_len) = read_u32_le(payload, &mut pos) else {
                        return Err("truncated filter source id length".to_string());
                    };
                    if id_len > payload.len().saturating_sub(pos) {
                        return Err("truncated filter source id".to_string());
                    }
                    let id = String::from_utf8_lossy(&payload[pos..pos + id_len]).into_owned();
                    pos += id_len;
                    let Some(data_len) = read_u32_le(payload, &mut pos) else {
                        return Err("truncated filter source data length".to_string());
                    };
                    if data_len > payload.len().saturating_sub(pos) {
                        return Err("truncated filter source data".to_string());
                    }
                    let slice = &payload[pos..pos + data_len];
                    pos += data_len;
                    raw_sources.push((id, slice));
                }
            }
            let meta = abp_engine::compile_from_store_and_gz_and_hold(
                &store_keys,
                &raw_sources,
                &inline_sources,
                &revision,
            );
            drop(inline_sources);
            trim_allocator_memory(true);
            Ok(json!({"meta": abp_held_meta_json(&meta)}).to_string().into_bytes())
        }
        "http.fetchBytes" => {
            let url = arg_str(args, "url")?;
            let method = arg_opt_str(args, "method").unwrap_or_else(|| "GET".to_string());
            let max_bytes = arg_i64_default(args, "maxBytes", 1024 * 1024)
                .clamp(1024, 16 * 1024 * 1024) as usize;
            let connect_ms = arg_i64_default(args, "connectTimeoutMs", 10_000).clamp(1_000, 60_000) as u64;
            let read_ms = arg_i64_default(args, "readTimeoutMs", 12_000).clamp(1_000, 120_000) as u64;
            let max_redirects = arg_i64_default(args, "maxRedirects", 4).clamp(0, 8) as usize;
            let require_https = args.get("requireHttps").and_then(|v| v.as_bool()).unwrap_or(false);
            let proxy = http_io::ProxySpec::from_json_checked(args.get("proxy"))?;
            let req_headers: Vec<(String, String)> = args
                .get("headers")
                .and_then(|v| v.as_object())
                .map(|m| {
                    m.iter()
                        .filter_map(|(k, v)| v.as_str().map(|s| (k.clone(), s.to_string())))
                        .collect()
                })
                .unwrap_or_default();
            let reject_cts = arg_str_vec(args, "rejectContentTypes");
            let resp = http_io::http_request_proxied(
                &method,
                &url,
                &req_headers,
                &[],
                &proxy,
                std::time::Duration::from_millis(connect_ms),
                std::time::Duration::from_millis(read_ms),
                max_redirects,
                require_https,
                max_bytes,
            )?;
            if !(200..=299).contains(&resp.status) {
                return Err(format!("HTTP {}", resp.status));
            }
            if !reject_cts.is_empty() {
                let ct = resp.header("content-type").unwrap_or_default().to_ascii_lowercase();
                if reject_cts.iter().any(|r| ct.contains(&r.to_ascii_lowercase())) {
                    return Err(format!("rejected content-type: {ct}"));
                }
            }
            Ok(resp.body)
        }
        "proxy.socks5Domain" => Ok(json!({"result": profile::socks5_domain(payload)})
            .to_string()
            .into_bytes()),
        "proxy.socks5ClientDecision" => {
            let decision = profile::socks5_client_request_decision(payload);
            let (kind, reply): (&str, Option<Vec<u8>>) = match decision {
                profile::Socks5ClientDecision::Close => ("close", None),
                profile::Socks5ClientDecision::CmdUnsupported => {
                    ("cmdUnsupported", Some(profile::socks5_reply_bytes(0x07).to_vec()))
                }
                profile::Socks5ClientDecision::AddrUnsupported => {
                    ("addrUnsupported", Some(profile::socks5_reply_bytes(0x08).to_vec()))
                }
                profile::Socks5ClientDecision::NeedIpv4 => ("needIpv4", None),
                profile::Socks5ClientDecision::NeedDomain => ("needDomain", None),
                profile::Socks5ClientDecision::NeedIpv6 => ("needIpv6", None),
            };
            Ok(json!({
                "kind": kind,
                "replyBytes": reply.map(|b| b64_encode(&b))
            })
            .to_string()
            .into_bytes())
        }
        "torrent.createSession" => {
            let bytes = if payload.is_empty() {
                None
            } else {
                Some(payload.to_vec())
            };
            let id = torrent_session::create_session(session_create_args(args, bytes)?)?;
            Ok(json!({"id": id}).to_string().into_bytes())
        }
        other => Err(format!("unknown binary method: {other}")),
    }
}

fn proxy_to_json(p: &profile::ParsedProxy) -> Value {
    json!({
        "type": p.type_name,
        "host": p.host,
        "port": p.port,
        "username": p.username,
        "password": p.password
    })
}

fn parse_log_entries(args: &Value) -> Vec<logging::LogEntry> {
    args.get("entries")
        .and_then(|v| v.as_array())
        .map(|arr| {
            arr.iter()
                .map(|o| logging::LogEntry {
                    timestamp_ms: o.get("ts").and_then(|x| x.as_i64()).unwrap_or(0),
                    offset_ms: o.get("offset").and_then(|x| x.as_i64()).unwrap_or(0),
                    category: o
                        .get("category")
                        .and_then(|x| x.as_str())
                        .unwrap_or("")
                        .to_string(),
                    message: o
                        .get("message")
                        .and_then(|x| x.as_str())
                        .unwrap_or("")
                        .to_string(),
                })
                .collect()
        })
        .unwrap_or_default()
}

fn arg_f64(args: &Value, key: &str, default: f64) -> f64 {
    args.get(key).and_then(|v| v.as_f64()).unwrap_or(default)
}

fn prefs_to_json(prefs: &[fingerprint::PrefSpec]) -> Value {
    Value::Array(
        prefs
            .iter()
            .map(|p| {
                let value = match &p.value {
                    Some(fingerprint::PrefValue::Str(s)) => json!({"t": "s", "v": s}),
                    Some(fingerprint::PrefValue::Bool(b)) => json!({"t": "b", "v": b}),
                    Some(fingerprint::PrefValue::Int(n)) => json!({"t": "i", "v": n}),
                    None => Value::Null,
                };
                json!({"name": p.name, "value": value})
            })
            .collect(),
    )
}

fn shield_config_from_json(cfg: &Value) -> fingerprint::ShieldConfig {
    let get_str = |k: &str, d: &str| {
        cfg.get(k)
            .and_then(|v| v.as_str())
            .unwrap_or(d)
            .to_string()
    };
    let get_bool = |k: &str, d: bool| cfg.get(k).and_then(|v| v.as_bool()).unwrap_or(d);
    fingerprint::ShieldConfig {
        desktop_mode: get_bool("desktopMode", true),
        stealth_mode_enabled: get_bool("stealthModeEnabled", true),
        fingerprinting_mode: get_str("fingerprintingMode", "STANDARD"),
        identity_preset: get_str("identityPreset", "NATIVE_STEALTH_LINUX"),
        screen_preset: get_str("screenPreset", "DEVICE_DEX"),
        color_scheme_override: get_str("colorSchemeOverride", "SYSTEM"),
        web_rtc_policy: get_str("webRtcPolicy", "PUBLIC_INTERFACE_ONLY"),
        locale_override: get_str("localeOverride", ""),
        prevent_language_fingerprinting: get_bool("preventLanguageFingerprinting", true),
        spoof_web_gl_enabled: get_bool("spoofWebGlEnabled", true),
        webgl_renderer_override: get_str("webglRendererOverride", ""),
        spoof_device_specs_enabled: get_bool("spoofDeviceSpecsEnabled", true),
        hardware_concurrency_override: cfg
            .get("hardwareConcurrencyOverride")
            .and_then(|v| v.as_i64())
            .unwrap_or(0),
        block_sensors_and_battery: get_bool("blockSensorsAndBattery", true),
        geolocation_enabled: get_bool("geolocationEnabled", false),
        geolocation_lat: cfg.get("geolocationLat").and_then(|v| v.as_f64()).unwrap_or(0.0),
        geolocation_lon: cfg.get("geolocationLon").and_then(|v| v.as_f64()).unwrap_or(0.0),
        geolocation_accuracy_meters: cfg
            .get("geolocationAccuracyMeters")
            .and_then(|v| v.as_f64())
            .unwrap_or(100.0),
        proxy_active: get_bool("proxyActive", false),
        custom_user_agent: get_str("customUserAgent", ""),
        window_width_dp: cfg.get("windowWidthDp").and_then(|v| v.as_i64()).unwrap_or(0),
    }
}

fn i64_array_arg(args: &Value, key: &str) -> Vec<i64> {
    args.get(key)
        .and_then(|v| v.as_array())
        .map(|a| a.iter().filter_map(|x| x.as_i64()).collect())
        .unwrap_or_default()
}

fn parse_header_pairs(args: &Value) -> Vec<(String, String)> {
    args.get("headers")
        .and_then(|v| v.as_array())
        .map(|arr| {
            arr.iter()
                .filter_map(|pair| {
                    let p = pair.as_array()?;
                    let k = p.first()?.as_str()?;
                    let v = p.get(1)?.as_str()?;
                    Some((k.to_string(), v.to_string()))
                })
                .collect()
        })
        .unwrap_or_default()
}

fn parse_chunks(args: &Value) -> Result<Vec<download_planner::DownloadChunk>, String> {
    let arr = args
        .get("chunks")
        .and_then(|v| v.as_array())
        .ok_or("missing chunks[]")?;
    Ok(arr
        .iter()
        .map(|c| download_planner::DownloadChunk {
            index: c.get("index").and_then(|x| x.as_i64()).unwrap_or(0),
            start_byte: c.get("startByte").and_then(|x| x.as_i64()).unwrap_or(0),
            end_byte: c.get("endByte").and_then(|x| x.as_i64()).unwrap_or(0),
            current_byte: c.get("currentByte").and_then(|x| x.as_i64()).unwrap_or(0),
        })
        .collect())
}

fn parse_sponsor_segments(v: &Value) -> Vec<sponsorblock::SponsorSegment> {
    v.as_array()
        .map(|arr| {
            arr.iter()
                .map(|s| sponsorblock::SponsorSegment {
                    uuid: s
                        .get("uuid")
                        .or_else(|| s.get("UUID"))
                        .and_then(|x| x.as_str())
                        .unwrap_or("")
                        .to_string(),
                    category: s.get("category").and_then(|x| x.as_str()).unwrap_or("").to_string(),
                    action_type: s.get("actionType").and_then(|x| x.as_str()).unwrap_or("skip").to_string(),
                    start_seconds: s.get("startSeconds").and_then(|x| x.as_f64()).unwrap_or(0.0),
                    end_seconds: s.get("endSeconds").and_then(|x| x.as_f64()).unwrap_or(0.0),
                    video_duration: s.get("videoDuration").and_then(|x| x.as_f64()).unwrap_or(0.0),
                    locked: s.get("locked").and_then(|x| x.as_i64()).unwrap_or(0),
                    votes: s.get("votes").and_then(|x| x.as_i64()).unwrap_or(0),
                    description: s.get("description").and_then(|x| x.as_str()).unwrap_or("").to_string(),
                })
                .collect()
        })
        .unwrap_or_default()
}

fn bool_array_arg(args: &Value, key: &str) -> Vec<bool> {
    args.get(key)
        .and_then(|v| v.as_array())
        .map(|a| a.iter().map(|x| x.as_bool().unwrap_or(false)).collect())
        .unwrap_or_default()
}

fn validate_metainfo_ranges(meta: &torrent::TorrentMetainfo) -> Result<(), String> {
    if meta.piece_length <= 0 {
        return Err("pieceLength must be positive".to_string());
    }
    for f in &meta.files {
        if f.offset < 0 || f.length < 0 {
            return Err("file offset and length must be non-negative".to_string());
        }
        if f.length > 0 && f.offset.checked_add(f.length - 1).is_none() {
            return Err("file range overflow".to_string());
        }
    }
    Ok(())
}

fn metainfo_from_json(v: &Value) -> torrent::TorrentMetainfo {
    let files = v
        .get("files")
        .and_then(|x| x.as_array())
        .map(|arr| {
            arr.iter()
                .map(|f| torrent::TorrentFileEntry {
                    path: f
                        .get("path")
                        .and_then(|p| p.as_array())
                        .map(|a| a.iter().filter_map(|x| x.as_str().map(|s| s.to_string())).collect())
                        .unwrap_or_default(),
                    length: f.get("length").and_then(|x| x.as_i64()).unwrap_or(0),
                    offset: f.get("offset").and_then(|x| x.as_i64()).unwrap_or(0),
                })
                .collect()
        })
        .unwrap_or_default();
    let piece_hashes: Vec<[u8; 20]> = v
        .get("pieceHashesHex")
        .and_then(|x| x.as_array())
        .map(|a| {
            a.iter()
                .filter_map(|h| {
                    let bytes = h.as_str().and_then(sha1::hex_to_bytes)?;
                    bytes.try_into().ok()
                })
                .collect()
        })
        .unwrap_or_default();
    let info_tree = v
        .get("infoTree")
        .and_then(|t| tree_from_json(t).ok())
        .unwrap_or(BencodeValue::Dict(vec![]));
    torrent::TorrentMetainfo {
        info_hash: v
            .get("infoHashHex")
            .and_then(|x| x.as_str())
            .and_then(sha1::hex_to_bytes)
            .unwrap_or_default(),
        name: v.get("name").and_then(|x| x.as_str()).unwrap_or("").to_string(),
        piece_length: v.get("pieceLength").and_then(|x| x.as_i64()).unwrap_or(0),
        piece_hashes,
        files,
        announce: v.get("announce").and_then(|x| x.as_str()).map(|s| s.to_string()),
        announce_list: v
            .get("announceList")
            .and_then(|x| x.as_array())
            .map(|tiers| {
                tiers
                    .iter()
                    .filter_map(|t| t.as_array())
                    .map(|tier| tier.iter().filter_map(|x| x.as_str().map(|s| s.to_string())).collect())
                    .collect()
            })
            .unwrap_or_default(),
        info_dict: info_tree.as_dict().cloned().unwrap_or_default(),
    }
}

// --- Packed binary codec for typed JNI fast paths (v1.15.4) ------------------
//
// Small fixed-layout payloads (little-endian) crossing as raw byte[]:
// strings are u32-length-prefixed UTF-8. Kotlin mirrors this exact layout
// (PackedReader/PackedWriter in RustCore.kt); Rust unit tests pin the bytes
// so the two sides cannot drift silently.

pub(crate) fn pack_str(out: &mut Vec<u8>, s: &str) {
    out.extend_from_slice(&(s.len() as u32).to_le_bytes());
    out.extend_from_slice(s.as_bytes());
}

pub(crate) fn pack_u32(out: &mut Vec<u8>, v: u32) {
    out.extend_from_slice(&v.to_le_bytes());
}

pub(crate) fn pack_i64(out: &mut Vec<u8>, v: i64) {
    out.extend_from_slice(&v.to_le_bytes());
}

pub(crate) struct PackReader<'a> {
    buf: &'a [u8],
    pos: usize,
}

impl<'a> PackReader<'a> {
    pub(crate) fn new(buf: &'a [u8]) -> Self {
        Self { buf, pos: 0 }
    }

    pub(crate) fn u8(&mut self) -> Option<u8> {
        let b = *self.buf.get(self.pos)?;
        self.pos += 1;
        Some(b)
    }

    pub(crate) fn u32(&mut self) -> Option<u32> {
        let end = self.pos.checked_add(4)?;
        let s = self.buf.get(self.pos..end)?;
        self.pos = end;
        Some(u32::from_le_bytes(s.try_into().ok()?))
    }

    pub(crate) fn i64(&mut self) -> Option<i64> {
        let end = self.pos.checked_add(8)?;
        let s = self.buf.get(self.pos..end)?;
        self.pos = end;
        Some(i64::from_le_bytes(s.try_into().ok()?))
    }

    pub(crate) fn str(&mut self) -> Option<String> {
        let n = self.u32()? as usize;
        let end = self.pos.checked_add(n)?;
        let s = self.buf.get(self.pos..end)?;
        self.pos = end;
        std::str::from_utf8(s).ok().map(|x| x.to_string())
    }

    pub(crate) fn done(&self) -> bool {
        self.pos == self.buf.len()
    }
}

/// One blocked-event resolution packed for Kotlin:
/// [u8 page-host present][str page host?][str blocked host][i64 delta bytes][i64 delta ms].
fn encode_blocked_event(ev: &adblock::BlockedEvent) -> Vec<u8> {
    let mut out = Vec::with_capacity(64);
    match &ev.page_host {
        Some(h) => {
            out.push(1);
            pack_str(&mut out, h);
        }
        None => out.push(0),
    }
    pack_str(&mut out, &ev.blocked_host);
    pack_i64(&mut out, ev.delta_bytes);
    pack_i64(&mut out, ev.delta_time_ms);
    out
}

/// Typed-path twin of the `adblock.blockedEvent` JSON dispatch: same pure
/// function, packed reply. Empty strings mean "absent" (Kotlin null) —
/// mapping them to None here preserves the JSON handler's semantics for
/// both caller patterns (pageUrl-only and pageHost-only).
fn opt_non_empty(s: &str) -> Option<&str> {
    if s.is_empty() {
        None
    } else {
        Some(s)
    }
}

fn resolve_blocked_event_packed(
    page_url: &str,
    page_host: &str,
    blocked_host: &str,
    normalize_blocked: bool,
    resource_type: &str,
) -> Vec<u8> {
    let ev = adblock::blocked_event(
        opt_non_empty(page_url),
        opt_non_empty(page_host),
        blocked_host,
        normalize_blocked,
        opt_non_empty(resource_type),
    );
    encode_blocked_event(&ev)
}

// --- Omnibox suggestion cache (v1.15.4) ---------------------------------------
// History/bookmarks/open-tabs are pushed once per change as a packed
// payload; per-keystroke calls then carry only the query string instead
// of re-serializing up to 300 entries through JSON on every character.

struct SuggestionCache {
    history: Vec<url_resolver::SuggestionInput>,
    bookmarks: Vec<url_resolver::SuggestionInput>,
    open_tabs: Vec<(String, String)>,
}

static SUGGESTION_CACHE: Mutex<Option<SuggestionCache>> = Mutex::new(None);

fn decode_suggestion_pairs(r: &mut PackReader, count: u32) -> Option<Vec<(String, String)>> {
    if count > 100_000 {
        return None;
    }
    let mut out = Vec::with_capacity(count as usize);
    for _ in 0..count {
        out.push((r.str()?, r.str()?));
    }
    Some(out)
}

fn set_suggestion_cache_from_packed(payload: &[u8]) -> bool {
    let mut r = PackReader::new(payload);
    let Some(hist_n) = r.u32() else { return false };
    let Some(history_pairs) = decode_suggestion_pairs(&mut r, hist_n) else { return false };
    let Some(bm_n) = r.u32() else { return false };
    let Some(bookmark_pairs) = decode_suggestion_pairs(&mut r, bm_n) else { return false };
    let Some(tab_n) = r.u32() else { return false };
    let Some(open_tabs) = decode_suggestion_pairs(&mut r, tab_n) else { return false };
    if !r.done() {
        return false;
    }
    let to_input = |pairs: Vec<(String, String)>| -> Vec<url_resolver::SuggestionInput> {
        pairs
            .into_iter()
            .map(|(title, url)| url_resolver::SuggestionInput { title, url })
            .collect()
    };
    let cache = SuggestionCache {
        history: to_input(history_pairs),
        bookmarks: to_input(bookmark_pairs),
        open_tabs,
    };
    *SUGGESTION_CACHE.lock().unwrap_or_else(|e| e.into_inner()) = Some(cache);
    true
}

/// Packed reply: [u32 count] then per suggestion [str title][str url][str source].
fn build_suggestions_cached(query: &str, max_results: usize) -> Option<Vec<u8>> {
    let guard = SUGGESTION_CACHE.lock().unwrap_or_else(|e| e.into_inner());
    let cache = guard.as_ref()?;
    let suggestions = url_resolver::build_address_suggestions(
        query,
        &cache.history,
        &cache.bookmarks,
        &cache.open_tabs,
        max_results,
    );
    let mut out = Vec::with_capacity(256);
    pack_u32(&mut out, suggestions.len() as u32);
    for s in &suggestions {
        pack_str(&mut out, &s.title);
        pack_str(&mut out, &s.url);
        pack_str(&mut out, s.source);
    }
    Some(out)
}

// --- JNI entry point -----------------------------------------------------------

#[cfg(not(test))]
mod jni_bridge {
    use jni::objects::{JObject, JString};
    use jni::sys::jstring;
    use jni::JNIEnv;

    /// RustCore object: `external fun nativeCall(method: String, argsJson: String): String`
    /// JNI name for com.dextop.rust.RustCore.nativeCall
    #[allow(deprecated)] // jni 0.22: get_string is deprecated in favor of JString::*; still the direct Env API here
    #[no_mangle]
    pub extern "system" fn Java_com_dextop_rust_RustCore_nativeCall(
        mut env: JNIEnv,
        _this: JObject,
        method: JString,
        args_json: JString,
    ) -> jstring {
        // with_env catch-unwinds panics; dispatch errors are reported to
        // Kotlin as {"error": "..."} JSON, JNI-level failures throw.
        env.with_env(|env| -> Result<jstring, jni::errors::Error> {
            let method_text: String = env.get_string(&method)?.into();
            let args_text: String = env.get_string(&args_json)?.into();
            let text = if args_text.trim().is_empty() {
                let empty = serde_json::json!({});
                match crate::dispatch(&method_text, &empty) {
                    Ok(value) => value.to_string(),
                    Err(message) => serde_json::json!({"error": message}).to_string(),
                }
            } else {
                match serde_json::from_str::<serde_json::Value>(&args_text) {
                    Ok(args) => match crate::dispatch(&method_text, &args) {
                        Ok(value) => value.to_string(),
                        Err(message) => serde_json::json!({"error": message}).to_string(),
                    },
                    Err(e) => serde_json::json!({"error": format!("invalid args JSON: {e}")}).to_string(),
                }
            };
            Ok(env.new_string(text)?.into_raw())
        })
        .resolve::<jni::errors::ThrowRuntimeExAndDefault>()
    }

    // --- Typed fast paths (v1.15.0) -------------------------------------
    // Single-string hot calls that used to pay full JSON round-trips
    // (JSONObject build/serialize on the Kotlin side plus
    // serde_json parse/Value tree on this side, per navigation and
    // per adblock decision). Same pure functions as the JSON
    // dispatch methods, minus the envelope. The JSON dispatcher
    // stays for everything else.

    /// `external fun nativeUrlRewriteDesktop(url: String): String`
    #[allow(deprecated)]
    #[no_mangle]
    pub extern "system" fn Java_com_dextop_rust_RustCore_nativeUrlRewriteDesktop(
        mut env: JNIEnv,
        _this: JObject,
        url: JString,
    ) -> jstring {
        env.with_env(|env| -> Result<jstring, jni::errors::Error> {
            let text: String = env.get_string(&url)?.into();
            let out = crate::url_rewriter::rewrite_to_desktop_if_needed(&text);
            Ok(env.new_string(out)?.into_raw())
        })
        .resolve::<jni::errors::ThrowRuntimeExAndDefault>()
    }

    /// `external fun nativeNormalizeHost(input: String): String?`
    #[allow(deprecated)]
    #[no_mangle]
    pub extern "system" fn Java_com_dextop_rust_RustCore_nativeNormalizeHost(
        mut env: JNIEnv,
        _this: JObject,
        input: JString,
    ) -> jstring {
        env.with_env(|env| -> Result<jstring, jni::errors::Error> {
            let text: String = env.get_string(&input)?.into();
            Ok(match crate::adblock::normalize_host(Some(&text)) {
                Some(s) => env.new_string(s)?.into_raw(),
                None => std::ptr::null_mut(),
            })
        })
        .resolve::<jni::errors::ThrowRuntimeExAndDefault>()
    }

    /// `external fun nativeIsYoutubeHost(host: String): Boolean`
    #[allow(deprecated)]
    #[no_mangle]
    pub extern "system" fn Java_com_dextop_rust_RustCore_nativeIsYoutubeHost(
        mut env: JNIEnv,
        _this: JObject,
        host: JString,
    ) -> jni::sys::jboolean {
        env.with_env(|env| -> Result<jni::sys::jboolean, jni::errors::Error> {
            let text: String = env.get_string(&host)?.into();
            Ok(
                if crate::adblock::is_youtube_host(Some(&text)) {
                    jni::sys::JNI_TRUE
                } else {
                    jni::sys::JNI_FALSE
                },
            )
        })
        .resolve::<jni::errors::ThrowRuntimeExAndDefault>()
    }

    /// `external fun nativeIsGoogleSignInHost(host: String): Boolean`
    #[allow(deprecated)]
    #[no_mangle]
    pub extern "system" fn Java_com_dextop_rust_RustCore_nativeIsGoogleSignInHost(
        mut env: JNIEnv,
        _this: JObject,
        host: JString,
    ) -> jni::sys::jboolean {
        env.with_env(|env| -> Result<jni::sys::jboolean, jni::errors::Error> {
            let text: String = env.get_string(&host)?.into();
            Ok(
                if crate::adblock::is_google_sign_in_host(Some(&text)) {
                    jni::sys::JNI_TRUE
                } else {
                    jni::sys::JNI_FALSE
                },
            )
        })
        .resolve::<jni::errors::ThrowRuntimeExAndDefault>()
    }

    /// `external fun nativeExtractYoutubeShortsVideoId(url: String): String?`
    #[allow(deprecated)]
    #[no_mangle]
    pub extern "system" fn Java_com_dextop_rust_RustCore_nativeExtractYoutubeShortsVideoId(
        mut env: JNIEnv,
        _this: JObject,
        url: JString,
    ) -> jstring {
        env.with_env(|env| -> Result<jstring, jni::errors::Error> {
            let text: String = env.get_string(&url)?.into();
            Ok(match crate::adblock::extract_youtube_shorts_video_id(Some(&text)) {
                Some(s) => env.new_string(s)?.into_raw(),
                None => std::ptr::null_mut(),
            })
        })
        .resolve::<jni::errors::ThrowRuntimeExAndDefault>()
    }

    /// `external fun nativeIsYoutubeShortsFeedUrl(url: String): Boolean`
    #[allow(deprecated)]
    #[no_mangle]
    pub extern "system" fn Java_com_dextop_rust_RustCore_nativeIsYoutubeShortsFeedUrl(
        mut env: JNIEnv,
        _this: JObject,
        url: JString,
    ) -> jni::sys::jboolean {
        env.with_env(|env| -> Result<jni::sys::jboolean, jni::errors::Error> {
            let text: String = env.get_string(&url)?.into();
            Ok(
                if crate::adblock::is_youtube_shorts_feed_url(Some(&text)) {
                    jni::sys::JNI_TRUE
                } else {
                    jni::sys::JNI_FALSE
                },
            )
        })
        .resolve::<jni::errors::ThrowRuntimeExAndDefault>()
    }

    // --- Typed fast paths, batch 2 (v1.15.3) ---------------------------

    /// `external fun nativeFaviconOriginKey(url: String): String?`
    #[allow(deprecated)]
    #[no_mangle]
    pub extern "system" fn Java_com_dextop_rust_RustCore_nativeFaviconOriginKey(
        mut env: JNIEnv,
        _this: JObject,
        url: JString,
    ) -> jstring {
        env.with_env(|env| -> Result<jstring, jni::errors::Error> {
            let text: String = env.get_string(&url)?.into();
            Ok(match crate::repo::favicon_origin_key(Some(&text)) {
                Some(s) => env.new_string(s)?.into_raw(),
                None => std::ptr::null_mut(),
            })
        })
        .resolve::<jni::errors::ThrowRuntimeExAndDefault>()
    }

    /// `external fun nativeFaviconHostOf(url: String): String?`
    #[allow(deprecated)]
    #[no_mangle]
    pub extern "system" fn Java_com_dextop_rust_RustCore_nativeFaviconHostOf(
        mut env: JNIEnv,
        _this: JObject,
        url: JString,
    ) -> jstring {
        env.with_env(|env| -> Result<jstring, jni::errors::Error> {
            let text: String = env.get_string(&url)?.into();
            Ok(match crate::repo::favicon_host_of(Some(&text)) {
                Some(s) => env.new_string(s)?.into_raw(),
                None => std::ptr::null_mut(),
            })
        })
        .resolve::<jni::errors::ThrowRuntimeExAndDefault>()
    }

    /// `external fun nativeComputeTabWidthDp(stripWidthDp: Int, regularCount: Int): Int`
    #[no_mangle]
    pub extern "system" fn Java_com_dextop_rust_RustCore_nativeComputeTabWidthDp(
        _env: JNIEnv,
        _this: JObject,
        strip_width_dp: jni::sys::jint,
        regular_count: jni::sys::jint,
    ) -> jni::sys::jint {
        crate::dex::compute_tab_width_dp(strip_width_dp as i64, regular_count as i64)
            as jni::sys::jint
    }

    /// `external fun nativeViewportIsDesktop(desktop: Boolean): Boolean`
    #[no_mangle]
    pub extern "system" fn Java_com_dextop_rust_RustCore_nativeViewportIsDesktop(
        _env: JNIEnv,
        _this: JObject,
        desktop: jni::sys::jboolean,
    ) -> jni::sys::jboolean {
        if crate::tabs::viewport_mode_name(desktop) == "desktop" {
            jni::sys::JNI_TRUE
        } else {
            jni::sys::JNI_FALSE
        }
    }

    /// Copies `bytes` into a fresh Java byte[]. Pattern mirrors nativeCallBinary.
    fn byte_array_from(env: &mut jni::Env<'_>, bytes: &[u8]) -> Result<jni::sys::jbyteArray, jni::errors::Error> {
        let arr = env.new_byte_array(bytes.len())?;
        if !bytes.is_empty() {
            // SAFETY: i8 and u8 have identical size/alignment; the slice is
            // only read by the JNI call.
            let bytes_i8: &[i8] = unsafe {
                std::slice::from_raw_parts(bytes.as_ptr() as *const i8, bytes.len())
            };
            env.set_byte_array_region(&arr, 0, bytes_i8)?;
        }
        Ok(arr.as_raw() as jni::sys::jbyteArray)
    }

    /// `external fun nativeEstimateBytesSaved(resourceType: String): Long`
    #[allow(deprecated)]
    #[no_mangle]
    pub extern "system" fn Java_com_dextop_rust_RustCore_nativeEstimateBytesSaved(
        mut env: JNIEnv,
        _this: JObject,
        resource_type: JString,
    ) -> jni::sys::jlong {
        env.with_env(|env| -> Result<jni::sys::jlong, jni::errors::Error> {
            let text: String = env.get_string(&resource_type)?.into();
            Ok(crate::adblock::estimate_bytes_saved(if text.is_empty() {
                None
            } else {
                Some(&text)
            }))
        })
        .resolve::<jni::errors::ThrowRuntimeExAndDefault>()
    }

    /// `external fun nativeEstimateTimeSavedMs(resourceType: String): Long`
    #[allow(deprecated)]
    #[no_mangle]
    pub extern "system" fn Java_com_dextop_rust_RustCore_nativeEstimateTimeSavedMs(
        mut env: JNIEnv,
        _this: JObject,
        resource_type: JString,
    ) -> jni::sys::jlong {
        env.with_env(|env| -> Result<jni::sys::jlong, jni::errors::Error> {
            let text: String = env.get_string(&resource_type)?.into();
            Ok(crate::adblock::estimate_time_saved_ms(if text.is_empty() {
                None
            } else {
                Some(&text)
            }))
        })
        .resolve::<jni::errors::ThrowRuntimeExAndDefault>()
    }

    /// `external fun nativeSetAllowlistedHosts(payload: ByteArray): Boolean`
    /// Packed payload: [u32 count][str host]...
    #[no_mangle]
    pub extern "system" fn Java_com_dextop_rust_RustCore_nativeSetAllowlistedHosts(
        mut env: JNIEnv,
        _this: JObject,
        payload: jni::objects::JByteArray,
    ) -> jni::sys::jboolean {
        env.with_env(|env| -> Result<jni::sys::jboolean, jni::errors::Error> {
            let mut bytes: Vec<u8> = Vec::new();
            if !payload.is_null() {
                let raw_len = env.get_array_length(&payload)?;
                if raw_len < 0 || raw_len as usize > crate::MAX_BINARY_PAYLOAD {
                    return Ok(jni::sys::JNI_FALSE);
                }
                let len = raw_len as usize;
                if len > 0 {
                    bytes = vec![0u8; len];
                    let buf_i8: &mut [i8] = unsafe {
                        std::slice::from_raw_parts_mut(bytes.as_mut_ptr() as *mut i8, len)
                    };
                    env.get_byte_array_region(&payload, 0, buf_i8)?;
                }
            }
            let mut hosts: Vec<String> = Vec::new();
            let mut pos = 0usize;
            if bytes.len() >= 4 {
                let count = u32::from_le_bytes([bytes[0], bytes[1], bytes[2], bytes[3]]) as usize;
                pos = 4;
                for _ in 0..count.min(10_000) {
                    if pos + 4 > bytes.len() {
                        break;
                    }
                    let slen = u32::from_le_bytes([
                        bytes[pos],
                        bytes[pos + 1],
                        bytes[pos + 2],
                        bytes[pos + 3],
                    ]) as usize;
                    pos += 4;
                    if slen > bytes.len().saturating_sub(pos) {
                        break;
                    }
                    if let Ok(s) = std::str::from_utf8(&bytes[pos..pos + slen]) {
                        hosts.push(s.to_string());
                    }
                    pos += slen;
                }
            }
            crate::adblock::set_allowlisted_hosts(hosts);
            Ok(jni::sys::JNI_TRUE)
        })
        .resolve::<jni::errors::ThrowRuntimeExAndDefault>()
    }

    /// `external fun nativeWriteDocRaw(name: String, jsonUtf8: ByteArray): Boolean`
    /// Writes raw UTF-8 JSON bytes straight to the Rust store with zero
    /// `serde_json` parse / `Value::clone` / re-serialize round-trip.
    #[allow(deprecated)]
    #[no_mangle]
    pub extern "system" fn Java_com_dextop_rust_RustCore_nativeWriteDocRaw(
        mut env: JNIEnv,
        _this: JObject,
        name: JString,
        json_utf8: jni::objects::JByteArray,
    ) -> jni::sys::jboolean {
        env.with_env(|env| -> Result<jni::sys::jboolean, jni::errors::Error> {
            let name_s: String = env.get_string(&name)?.into();
            if json_utf8.is_null() {
                return Ok(jni::sys::JNI_FALSE);
            }
            let len = env.get_array_length(&json_utf8)?;
            if len <= 0 || len as u64 > crate::store::MAX_DOC_BYTES {
                return Ok(jni::sys::JNI_FALSE);
            }
            let mut bytes = vec![0u8; len as usize];
            let buf_i8: &mut [i8] = unsafe {
                std::slice::from_raw_parts_mut(bytes.as_mut_ptr() as *mut i8, len as usize)
            };
            env.get_byte_array_region(&json_utf8, 0, buf_i8)?;
            let ok = crate::store::bytes_write(&name_s, &bytes).unwrap_or(false);
            Ok(if ok {
                jni::sys::JNI_TRUE
            } else {
                jni::sys::JNI_FALSE
            })
        })
        .resolve::<jni::errors::ThrowRuntimeExAndDefault>()
    }

    /// `external fun nativeReadDocRaw(name: String): ByteArray?`
    /// Reads raw UTF-8 JSON bytes straight from the Rust store (no tag byte / no `copyOfRange`).
    #[allow(deprecated)]
    #[no_mangle]
    pub extern "system" fn Java_com_dextop_rust_RustCore_nativeReadDocRaw(
        mut env: JNIEnv,
        _this: JObject,
        name: JString,
    ) -> jni::sys::jbyteArray {
        env.with_env(|env| -> Result<jni::sys::jbyteArray, jni::errors::Error> {
            let name_s: String = env.get_string(&name)?.into();
            let Some(bytes) = crate::store::bytes_read_capped(&name_s, crate::store::MAX_DOC_BYTES)
                .ok()
                .flatten()
            else {
                return Ok(std::ptr::null_mut());
            };
            let arr = env.new_byte_array(bytes.len())?;
            if !bytes.is_empty() {
                let out_i8: &[i8] = unsafe {
                    std::slice::from_raw_parts(bytes.as_ptr() as *const i8, bytes.len())
                };
                env.set_byte_array_region(&arr, 0, out_i8)?;
            }
            Ok(arr.into_raw() as jni::sys::jbyteArray)
        })
        .resolve::<jni::errors::ThrowRuntimeExAndDefault>()
    }

    /// `external fun nativeIsSiteProtected(url: String, globalEnabled: Boolean): Boolean`
    #[allow(deprecated)]
    #[no_mangle]
    pub extern "system" fn Java_com_dextop_rust_RustCore_nativeIsSiteProtected(
        mut env: JNIEnv,
        _this: JObject,
        url: JString,
        global_enabled: jni::sys::jboolean,
    ) -> jni::sys::jboolean {
        env.with_env(|env| -> Result<jni::sys::jboolean, jni::errors::Error> {
            let text: String = env.get_string(&url)?.into();
            Ok(
                if crate::adblock::is_site_protected_cached(
                    if text.is_empty() { None } else { Some(&text) },
                    global_enabled,
                ) {
                    jni::sys::JNI_TRUE
                } else {
                    jni::sys::JNI_FALSE
                },
            )
        })
        .resolve::<jni::errors::ThrowRuntimeExAndDefault>()
    }

    /// `external fun nativeShouldAutoSyncTab(hasManualOverride: Boolean, tabDesktopMode: Boolean, targetDesktopMode: Boolean): Boolean`
    #[no_mangle]
    pub extern "system" fn Java_com_dextop_rust_RustCore_nativeShouldAutoSyncTab(
        mut env: JNIEnv,
        _this: JObject,
        has_manual_override: jni::sys::jboolean,
        tab_desktop_mode: jni::sys::jboolean,
        target_desktop_mode: jni::sys::jboolean,
    ) -> jni::sys::jboolean {
        env.with_env(|_env| -> Result<jni::sys::jboolean, jni::errors::Error> {
            Ok(
                if crate::tabs::should_auto_sync_tab(
                    has_manual_override,
                    tab_desktop_mode,
                    target_desktop_mode,
                ) {
                    jni::sys::JNI_TRUE
                } else {
                    jni::sys::JNI_FALSE
                },
            )
        })
        .resolve::<jni::errors::ThrowRuntimeExAndDefault>()
    }

    /// `external fun nativeResolveEffectiveDesktopMode(preference: String, isDesktopEnv: Boolean, hasScoped: Boolean, scopedChoice: Boolean, hasRecord: Boolean, recordIsDesktop: Boolean, hasSite: Boolean, siteOverride: Boolean): Boolean`
    #[allow(deprecated)]
    #[no_mangle]
    pub extern "system" fn Java_com_dextop_rust_RustCore_nativeResolveEffectiveDesktopMode(
        mut env: JNIEnv,
        _this: JObject,
        preference: JString,
        is_desktop_env: jni::sys::jboolean,
        has_scoped: jni::sys::jboolean,
        scoped_choice: jni::sys::jboolean,
        has_record: jni::sys::jboolean,
        record_is_desktop: jni::sys::jboolean,
        has_site: jni::sys::jboolean,
        site_override: jni::sys::jboolean,
    ) -> jni::sys::jboolean {
        env.with_env(|env| -> Result<jni::sys::jboolean, jni::errors::Error> {
            let pref_text: String = env.get_string(&preference)?.into();
            Ok(
                if crate::tabs::resolve_effective_desktop_mode_with_site(
                    &pref_text,
                    is_desktop_env,
                    if has_scoped { Some(scoped_choice) } else { None },
                    if has_record { Some(record_is_desktop) } else { None },
                    if has_site { Some(site_override) } else { None },
                ) {
                    jni::sys::JNI_TRUE
                } else {
                    jni::sys::JNI_FALSE
                },
            )
        })
        .resolve::<jni::errors::ThrowRuntimeExAndDefault>()
    }

    /// `external fun nativeAbpMatch(url: String, reqHost: String, originHost: String, reqType: String): Int`
    /// Evaluates a network request directly against the Rust-held `NetMatcher`.
    /// Returns: 0=none, 1=allow, 2=block, 3=block_important, 4=empty.
    #[allow(deprecated)] // jni 0.22: get_string deprecated alias, same as nativeCall
    #[no_mangle]
    pub extern "system" fn Java_com_dextop_rust_RustCore_nativeAbpMatch(
        mut env: JNIEnv,
        _this: JObject,
        url: JString,
        req_host: JString,
        origin_host: JString,
        req_type: JString,
    ) -> jni::sys::jint {
        env.with_env(|env| -> Result<jni::sys::jint, jni::errors::Error> {
            let url_s: String = env.get_string(&url)?.into();
            let req_host_s: String = env.get_string(&req_host)?.into();
            let origin_host_s: String = env.get_string(&origin_host)?.into();
            let req_type_s: String = env.get_string(&req_type)?.into();
            Ok(crate::abp_engine::held_match_request(
                &url_s,
                &req_host_s,
                &origin_host_s,
                &req_type_s,
            ) as jni::sys::jint)
        })
        .resolve::<jni::errors::ThrowRuntimeExAndDefault>()
    }

    /// `external fun nativeBlockedEvent(pageUrl: String, pageHost: String, blockedHost: String, normalizeBlocked: Boolean, resourceType: String): ByteArray?`
    /// Packed reply: [u8 page-host present][str page-host?][str blocked host]
    /// [i64 delta bytes][i64 delta ms]. Empty string arguments mean absent.
    #[allow(deprecated)] // jni 0.22: get_string deprecated alias, same as nativeCall
    #[no_mangle]
    pub extern "system" fn Java_com_dextop_rust_RustCore_nativeBlockedEvent(
        mut env: JNIEnv,
        _this: JObject,
        page_url: JString,
        page_host: JString,
        blocked_host: JString,
        normalize_blocked: jni::sys::jboolean,
        resource_type: JString,
    ) -> jni::sys::jbyteArray {
        env.with_env(|env| -> Result<jni::sys::jbyteArray, jni::errors::Error> {
            let page_url_text: String = env.get_string(&page_url)?.into();
            let page_host_text: String = env.get_string(&page_host)?.into();
            let blocked_host_text: String = env.get_string(&blocked_host)?.into();
            let resource_type_text: String = env.get_string(&resource_type)?.into();
            let out = crate::resolve_blocked_event_packed(
                &page_url_text,
                &page_host_text,
                &blocked_host_text,
                normalize_blocked,
                &resource_type_text,
            );
            byte_array_from(env, &out)
        })
        .resolve::<jni::errors::ThrowRuntimeExAndDefault>()
    }

    /// `external fun nativeSetSuggestionCache(payload: ByteArray): Boolean`
    /// Packed payload: [u32 hist][str title][str url]... [u32 bookmarks]...
    /// [u32 openTabs][str title][str url]...
    #[no_mangle]
    pub extern "system" fn Java_com_dextop_rust_RustCore_nativeSetSuggestionCache(
        mut env: JNIEnv,
        _this: JObject,
        payload: jni::objects::JByteArray,
    ) -> jni::sys::jboolean {
        env.with_env(|env| -> Result<jni::sys::jboolean, jni::errors::Error> {
            let mut bytes: Vec<u8> = Vec::new();
            if !payload.is_null() {
                let raw_len = env.get_array_length(&payload)?;
                if raw_len < 0 || raw_len as usize > crate::MAX_BINARY_PAYLOAD {
                    return Ok(jni::sys::JNI_FALSE);
                }
                let len = raw_len as usize;
                if len > 0 {
                    bytes = vec![0u8; len];
                    // SAFETY: i8 and u8 have identical size/alignment and
                    // the buffer is fully initialized (zero-filled).
                    let buf_i8: &mut [i8] = unsafe {
                        std::slice::from_raw_parts_mut(bytes.as_mut_ptr() as *mut i8, len)
                    };
                    env.get_byte_array_region(&payload, 0, buf_i8)?;
                }
            }
            Ok(if crate::set_suggestion_cache_from_packed(&bytes) {
                jni::sys::JNI_TRUE
            } else {
                jni::sys::JNI_FALSE
            })
        })
        .resolve::<jni::errors::ThrowRuntimeExAndDefault>()
    }

    /// `external fun nativeBuildSuggestions(query: String, maxResults: Int): ByteArray?`
    /// Packed reply: [u32 count] then per suggestion [str title][str url][str source].
    /// Null when the suggestion cache has not been populated yet.
    #[allow(deprecated)]
    #[no_mangle]
    pub extern "system" fn Java_com_dextop_rust_RustCore_nativeBuildSuggestions(
        mut env: JNIEnv,
        _this: JObject,
        query: JString,
        max_results: jni::sys::jint,
    ) -> jni::sys::jbyteArray {
        env.with_env(|env| -> Result<jni::sys::jbyteArray, jni::errors::Error> {
            let query_text: String = env.get_string(&query)?.into();
            match crate::build_suggestions_cached(&query_text, max_results.clamp(1, 200) as usize) {
                Some(out) => byte_array_from(env, &out),
                None => Ok(std::ptr::null_mut()),
            }
        })
        .resolve::<jni::errors::ThrowRuntimeExAndDefault>()
    }

    /// `external fun nativeTorrentSnapshot(id: String): ByteArray?`
    /// Packed session snapshot; layout documented on `snapshot_bytes`.
    /// Null for unknown session ids.
    #[allow(deprecated)]
    #[no_mangle]
    pub extern "system" fn Java_com_dextop_rust_RustCore_nativeTorrentSnapshot(
        mut env: JNIEnv,
        _this: JObject,
        id: JString,
    ) -> jni::sys::jbyteArray {
        env.with_env(|env| -> Result<jni::sys::jbyteArray, jni::errors::Error> {
            let id_text: String = env.get_string(&id)?.into();
            match crate::torrent_session::get_session(&id_text) {
                Some(session) => {
                    let out = session.snapshot_bytes();
                    byte_array_from(env, &out)
                }
                None => Ok(std::ptr::null_mut()),
            }
        })
        .resolve::<jni::errors::ThrowRuntimeExAndDefault>()
    }

    /// Registers the Kotlin relay connector for Rust relay upcalls:
    /// `external fun nativeRegisterRelayExecutor(executor: Any?)`
    #[no_mangle]
    pub extern "system" fn Java_com_dextop_rust_RustCore_nativeRegisterRelayExecutor(
        mut env: JNIEnv,
        _this: JObject,
        executor: JObject,
    ) {
        let _ = env.with_env(|env| -> Result<(), jni::errors::Error> {
            if executor.is_null() {
                crate::upcall::clear_relay();
                return Ok(());
            }
            let vm = env.get_java_vm()?;
            let _ = crate::upcall::register_relay(vm, &executor, env);
            Ok(())
        });
    }

    /// Registers the Kotlin MCP tool executor for Rust listener upcalls:
    /// `external fun nativeRegisterMcpExecutor(executor: Any?)`
    #[no_mangle]
    pub extern "system" fn Java_com_dextop_rust_RustCore_nativeRegisterMcpExecutor(
        mut env: JNIEnv,
        _this: JObject,
        executor: JObject,
    ) {
        let _ = env.with_env(|env| -> Result<(), jni::errors::Error> {
            if executor.is_null() {
                crate::upcall::clear();
                return Ok(());
            }
            let vm = env.get_java_vm()?;
            let _ = crate::upcall::register(vm, &executor, env);
            Ok(())
        });
    }

    /// Binary companion entry:
    /// `external fun nativeCallBinary(method: String, argsJson: String, payload: ByteArray?): ByteArray?`
    /// Returns a tagged envelope: leading `0x01` + raw result bytes on success,
    /// or leading `0x00` + UTF-8 error message on failure. Bulk bytes cross as
    /// a raw `byte[]` instead of base64 inside the JSON string.
    #[allow(deprecated)]
    #[no_mangle]
    pub extern "system" fn Java_com_dextop_rust_RustCore_nativeCallBinary(
        mut env: JNIEnv,
        _this: JObject,
        method: JString,
        args_json: JString,
        payload: jni::objects::JByteArray,
    ) -> jni::sys::jbyteArray {
        env.with_env(|env| -> Result<jni::sys::jbyteArray, jni::errors::Error> {
            let method_text: String = env.get_string(&method)?.into();
            let args_text: String = env.get_string(&args_json)?.into();
            let args: serde_json::Value = if args_text.trim().is_empty() || args_text == "{}" {
                serde_json::Value::Object(serde_json::Map::new())
            } else {
                match serde_json::from_str(&args_text) {
                    Ok(v) => v,
                    Err(e) => {
                        let msg = format!("bad args json: {e}");
                        let mb = msg.as_bytes();
                        let arr = env.new_byte_array(1 + mb.len())?;
                        env.set_byte_array_region(&arr, 0, &[0i8])?;
                        let msg_i8: &[i8] = unsafe {
                            std::slice::from_raw_parts(mb.as_ptr() as *const i8, mb.len())
                        };
                        env.set_byte_array_region(&arr, 1, msg_i8)?;
                        return Ok(arr.into_raw() as jni::sys::jbyteArray);
                    }
                }
            };
            let mut payload_bytes: Vec<u8> = Vec::new();
            if !payload.is_null() {
                let raw_len = env.get_array_length(&payload)?;
                if raw_len < 0 || raw_len as usize > crate::MAX_BINARY_PAYLOAD {
                    let msg = b"binary payload out of bounds";
                    let arr = env.new_byte_array(1 + msg.len())?;
                    let tag = [0i8];
                    env.set_byte_array_region(&arr, 0, &tag)?;
                    let msg_i8: &[i8] = unsafe {
                        std::slice::from_raw_parts(msg.as_ptr() as *const i8, msg.len())
                    };
                    env.set_byte_array_region(&arr, 1, msg_i8)?;
                    return Ok(arr.into_raw() as jni::sys::jbyteArray);
                }
                let len = raw_len as usize;
                if len > 0 {
                    payload_bytes = vec![0u8; len];
                    // SAFETY: i8 and u8 have identical size/alignment and
                    // the buffer is fully initialized (zero-filled).
                    let buf_i8: &mut [i8] = unsafe {
                        std::slice::from_raw_parts_mut(payload_bytes.as_mut_ptr() as *mut i8, len)
                    };
                    env.get_byte_array_region(&payload, 0, buf_i8)?;
                }
            }
            // Write tagged envelope (0x01 + payload, or 0x00 + UTF-8 error)
            // straight into the JByteArray without allocating an extra copy Vec.
            let (tag, body_bytes): (i8, Vec<u8>) =
                match crate::dispatch_binary(&method_text, &args, &payload_bytes) {
                    Ok(bytes) => (1i8, bytes),
                    Err(message) => (0i8, message.into_bytes()),
                };
            drop(payload_bytes);
            let arr = env.new_byte_array(1 + body_bytes.len())?;
            env.set_byte_array_region(&arr, 0, &[tag])?;
            if !body_bytes.is_empty() {
                // SAFETY: i8 and u8 have identical size/alignment; the
                // slice is only read by the JNI call.
                let out_i8: &[i8] = unsafe {
                    std::slice::from_raw_parts(body_bytes.as_ptr() as *const i8, body_bytes.len())
                };
                env.set_byte_array_region(&arr, 1, out_i8)?;
            }
            Ok(arr.into_raw() as jni::sys::jbyteArray)
        })
        .resolve::<jni::errors::ThrowRuntimeExAndDefault>()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn base64_round_trip() {
        for data in [&b""[..], b"f", b"fo", b"foo", b"foob", b"hello world", &[0u8, 255, 128, 1][..]] {
            assert_eq!(b64_decode(&b64_encode(data)).unwrap(), data);
        }
        assert_eq!(b64_encode(b"foo"), "Zm9v");
        assert_eq!(b64_encode(b"f"), "Zg==");
        assert!(b64_decode("AB=C").is_err());
        assert!(b64_decode("====").is_err());
        assert!(b64_decode("Zg==AAAA").is_err());
        assert!(b64_decode("AB==").is_err());
        assert!(b64_decode("AAB=").is_err());
        assert_eq!(b64_decode("AQ==").unwrap(), vec![1]);
    }

    #[test]
    fn dispatch_validation_guards() {
        assert!(dispatch(
            "picker.wantedForFiles",
            &json!({"metainfo": {"pieceLength": 0, "files": [{"offset": 0, "length": 10}]}, "wantedFiles": [0]})
        )
        .is_err());
        assert!(dispatch(
            "picker.wantedForFiles",
            &json!({"metainfo": {"pieceLength": 16, "files": [{"offset": -1, "length": 10}]}, "wantedFiles": [0]})
        )
        .is_err());
        assert!(dispatch(
            "torrent.filePieceRange",
            &json!({"pieceLength": 16, "offset": i64::MAX, "length": 10})
        )
        .is_err());
        assert!(dispatch(
            "log.cleanMessage",
            &json!({"raw": "hello", "max": -1})
        )
        .is_err());
        assert!(dispatch(
            "log.truncate",
            &json!({"raw": "hello", "max": -5})
        )
        .is_err());
        assert!(dispatch(
            "torrent.sessionAddPeer",
            &json!({"id": "missing", "host": "127.0.0.1", "port": 70000})
        )
        .is_err());
        let created = dispatch("picker.create", &json!({"pieceCount": 2, "wanted": [true, false]})).unwrap();
        let h = created["handle"].as_i64().unwrap();
        assert!(dispatch("picker.isWanted", &json!({"handle": h, "piece": -1})).is_err());
        assert!(dispatch("picker.isComplete", &json!({"handle": h, "piece": -1})).is_err());
        let _ = dispatch("picker.free", &json!({"handle": h}));
    }

    #[test]
    fn blocked_event_packed_matches_json_dispatch() {
        // (pageUrl, pageHost, blockedHost, normalize, resourceType) —
        // empty string means "absent" (Kotlin null), mirroring both
        // caller patterns: pageUrl-only (native blocks) and
        // pageHost-only (extension blocks).
        let cases: [(&str, &str, &str, bool, &str); 4] = [
            ("https://www.example.com/page", "", "https://ads.tracker.net/pixel.gif", true, "script"),
            ("", "news.site.com", "tracker.example", false, ""),
            ("", "", "tracker.example", false, "media"),
            ("not a url at all", "", "", true, "other"),
        ];
        for (page_url, page_host, blocked, normalize, rtype) in cases {
            let packed = resolve_blocked_event_packed(page_url, page_host, blocked, normalize, rtype);
            let mut r = PackReader::new(&packed);
            let packed_host = if r.u8().unwrap() != 0 {
                Some(r.str().unwrap())
            } else {
                None
            };
            let packed_blocked = r.str().unwrap();
            let packed_bytes = r.i64().unwrap();
            let packed_ms = r.i64().unwrap();
            assert!(r.done(), "packed reply must be fully consumed");
            let ev = dispatch(
                "adblock.blockedEvent",
                &json!({
                    "pageUrl": opt_non_empty(page_url),
                    "pageHost": opt_non_empty(page_host),
                    "blockedHost": blocked,
                    "normalizeBlocked": normalize,
                    "resourceType": opt_non_empty(rtype),
                }),
            )
            .unwrap();
            assert_eq!(packed_host, ev["pageHost"].as_str().map(|s| s.to_string()));
            assert_eq!(packed_blocked, ev["blockedHost"].as_str().unwrap());
            assert_eq!(packed_bytes, ev["deltaBytes"].as_i64().unwrap());
            assert_eq!(packed_ms, ev["deltaTimeMs"].as_i64().unwrap());
        }
    }

    #[test]
    fn suggestion_cache_packed_roundtrip_replace_and_reject() {
        let input = |title: &str, url: &str| url_resolver::SuggestionInput {
            title: title.to_string(),
            url: url.to_string(),
        };
        let history = vec![
            input("GitHub", "https://github.com/"),
            input("Git Tutorial", "https://git-scm.com/"),
        ];
        let bookmarks = vec![input("GitLab", "https://gitlab.com/")];

        let mut payload = Vec::new();
        pack_u32(&mut payload, history.len() as u32);
        for e in &history {
            pack_str(&mut payload, &e.title);
            pack_str(&mut payload, &e.url);
        }
        pack_u32(&mut payload, bookmarks.len() as u32);
        for e in &bookmarks {
            pack_str(&mut payload, &e.title);
            pack_str(&mut payload, &e.url);
        }
        pack_u32(&mut payload, 0);
        assert!(set_suggestion_cache_from_packed(&payload));

        let packed = build_suggestions_cached("git", 8).unwrap();
        let mut r = PackReader::new(&packed);
        let count = r.u32().unwrap();
        let decoded: Vec<(String, String, String)> = (0..count)
            .map(|_| (r.str().unwrap(), r.str().unwrap(), r.str().unwrap()))
            .collect();
        assert!(r.done(), "packed suggestions must be fully consumed");
        let direct = url_resolver::build_address_suggestions("git", &history, &bookmarks, &[], 8);
        let direct_triples: Vec<(String, String, String)> = direct
            .iter()
            .map(|s| (s.title.clone(), s.url.clone(), s.source.to_string()))
            .collect();
        assert_eq!(decoded, direct_triples);
        assert!(!decoded.is_empty(), "query 'git' must match the seeded inputs");

        // Replacement push (the per-change invalidation path Kotlin takes).
        let mut empty = Vec::new();
        for _ in 0..3 {
            pack_u32(&mut empty, 0);
        }
        assert!(set_suggestion_cache_from_packed(&empty));
        let packed2 = build_suggestions_cached("git", 8).unwrap();
        let mut r2 = PackReader::new(&packed2);
        assert_eq!(r2.u32().unwrap(), 0);

        // Corrupt/truncated payloads are rejected, never partially applied.
        assert!(!set_suggestion_cache_from_packed(&[1, 2, 3]));
        assert!(!set_suggestion_cache_from_packed(&[]));
    }

    #[test]
    fn dispatch_smoke_and_picker_handle() {
        let v = dispatch("core.version", &json!({})).unwrap();
        assert_eq!(v["version"], CORE_VERSION);

        let created = dispatch("picker.create", &json!({"pieceCount": 2, "wanted": [true, true]})).unwrap();
        let handle = created["handle"].as_i64().unwrap();
        let picked = dispatch("picker.pickSet", &json!({"handle": handle, "pieces": [0, 1]})).unwrap();
        assert_eq!(picked["piece"], 0);
        dispatch("picker.markCompleted", &json!({"handle": handle, "piece": 0})).unwrap();
        let counts = dispatch("picker.counts", &json!({"handle": handle})).unwrap();
        assert_eq!(counts["completedWantedCount"], 1);
        dispatch("picker.free", &json!({"handle": handle})).unwrap();
        assert!(dispatch("picker.counts", &json!({"handle": handle})).is_err());
    }

    #[test]
    fn dispatch_unknown_method_errors() {
        assert!(dispatch("nope.nope", &json!({})).is_err());
    }

    #[test]
    fn dispatch_binary_verify_sha1_and_frame() {
        let hash = crate::sha1::sha1(b"abc");
        let hash_hex = crate::sha1::to_hex(&hash);
        let ok = dispatch_binary("torrent.verifyPiece", &json!({"hashHex": hash_hex}), b"abc").unwrap();
        assert_eq!(ok, vec![1]);
        let bad = dispatch_binary("torrent.verifyPiece", &json!({"hashHex": hash_hex}), b"abd").unwrap();
        assert_eq!(bad, vec![0]);

        let digest = dispatch_binary("torrent.sha1", &json!({}), b"abc").unwrap();
        assert_eq!(digest, hash.to_vec());

        // Binary frameMessage (raw payload) must equal the JSON+b64 path.
        let via_json = dispatch("peer.frameMessage", &json!({"id": 5, "payload": b64_encode(b"hi")})).unwrap();
        let expected = b64_decode(via_json["bytes"].as_str().unwrap()).unwrap();
        let via_bin = dispatch_binary("peer.frameMessage", &json!({"id": 5}), b"hi").unwrap();
        assert_eq!(via_bin, expected);

        // Binary-in JSON-out: bencodeParse of "i42e".
        let parsed = dispatch_binary("torrent.bencodeParse", &json!({}), b"i42e").unwrap();
        let v: Value = serde_json::from_slice(&parsed).unwrap();
        assert_eq!(v["tree"]["t"], "i");
        assert_eq!(v["tree"]["v"], 42);

        assert!(dispatch_binary("nope.nope", &json!({}), b"").is_err());
    }
}
