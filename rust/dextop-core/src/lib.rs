//! Dextop Rust core: all pure logic ported from the Kotlin Dextop browser,
//! exposed to the Android shell over JNI as a single JSON-in/JSON-out
//! dispatcher (`RustCore.nativeCall(method, argsJson) -> resultJson`).
//!
//! On error the result JSON is `{"error": "..."}`. Byte arrays cross the
//! boundary base64-encoded. Stateful objects (PiecePicker) are referenced
//! by opaque i64 handles owned by a process-wide registry.

pub mod abp_engine;
pub mod adblock;
pub mod dex;
pub mod download_planner;
pub mod mcp;
pub mod sha1;
pub mod sha256;
pub mod sponsorblock;
pub mod tabs;
pub mod torrent;
pub mod update;
pub mod url_resolver;
pub mod url_rewriter;

pub const CORE_VERSION: &str = "1.0.0";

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
    let clean: Vec<u8> = s.bytes().filter(|b| !b.is_ascii_whitespace()).collect();
    if clean.len() % 4 != 0 {
        return Err("invalid base64 length".to_string());
    }
    let mut out = Vec::with_capacity(clean.len() / 4 * 3);
    for chunk in clean.chunks(4) {
        let pad = chunk.iter().filter(|&&b| b == b'=').count();
        let mut vals = [0u8; 4];
        for (i, &c) in chunk.iter().enumerate() {
            if c == b'=' {
                vals[i] = 0;
            } else {
                vals[i] = b64_val(c).ok_or("invalid base64 character")?;
            }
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

fn pickers() -> &'static Mutex<HashMap<i64, Arc<PiecePicker>>> {
    static PICKERS: OnceLock<Mutex<HashMap<i64, Arc<PiecePicker>>>> = OnceLock::new();
    PICKERS.get_or_init(|| Mutex::new(HashMap::new()))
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
            let mut out = Vec::new();
            for item in items {
                out.push(tree_from_json(item)?);
            }
            Ok(BencodeValue::List(out))
        }
        "d" => {
            let obj = v
                .get("v")
                .and_then(|x| x.as_object())
                .ok_or("dict tree needs v{}")?;
            let mut out = Vec::new();
            for (k, val) in obj {
                out.push((k.clone(), tree_from_json(val)?));
            }
            Ok(BencodeValue::Dict(out))
        }
        other => Err(format!("unknown bencode tree tag: {other}")),
    }
}

fn tree_to_json(value: &BencodeValue) -> Value {
    match value {
        BencodeValue::Int(n) => json!({"t": "i", "v": n}),
        BencodeValue::Bytes(b) => json!({"t": "b", "b64": b64_encode(b)}),
        BencodeValue::List(items) => {
            json!({"t": "l", "v": items.iter().map(tree_to_json).collect::<Vec<_>>()})
        }
        BencodeValue::Dict(entries) => {
            let mut obj = serde_json::Map::new();
            for (k, v) in entries {
                obj.insert(k.clone(), tree_to_json(v));
            }
            json!({"t": "d", "v": obj})
        }
    }
}

fn metainfo_to_json(meta: &torrent::TorrentMetainfo) -> Value {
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

// --- dispatch ---------------------------------------------------------------------

pub fn dispatch(method: &str, args: &Value) -> Result<Value, String> {
    match method {
        "core.version" => Ok(json!({
            "version": CORE_VERSION,
            "core": "dextop-core/1.0.0",
        })),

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
            let max = arg_i64_default(args, "maxResults", 8) as usize;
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
                    "uuid": s.uuid, "category": s.category, "actionType": s.action_type,
                    "startSeconds": s.start_seconds, "endSeconds": s.end_seconds
                })).collect::<Vec<_>>()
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
            let offset = arg_i64_default(args, "offset", 0) as usize;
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
            let offset = arg_i64(args, "offset")?;
            let length = arg_i64(args, "length")?;
            let (first, last) = if length <= 0 {
                (-1, -2)
            } else {
                (offset / piece_length, (offset + length - 1) / piece_length)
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
            let piece_count = arg_i64(args, "pieceCount")? as usize;
            let wanted: Vec<bool> = args
                .get("wanted")
                .and_then(|v| v.as_array())
                .map(|a| a.iter().map(|x| x.as_bool().unwrap_or(false)).collect())
                .unwrap_or_default();
            let picker = PiecePicker::new(piece_count, wanted)?;
            let handle = NEXT_HANDLE.fetch_add(1, Ordering::SeqCst);
            pickers()
                .lock()
                .map_err(|_| "picker registry poisoned".to_string())?
                .insert(handle, Arc::new(picker));
            Ok(json!({"handle": handle}))
        }
        "picker.free" => {
            let handle = arg_i64(args, "handle")?;
            pickers()
                .lock()
                .map_err(|_| "picker registry poisoned".to_string())?
                .remove(&handle);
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
        "picker.isWanted" => Ok(json!({
            "result": get_picker(args)?.is_wanted(arg_i64(args, "piece")? as usize)
        })),
        "picker.isComplete" => Ok(json!({
            "result": get_picker(args)?.is_complete(arg_i64(args, "piece")? as usize)
        })),
        "picker.wantedForFiles" => {
            let meta_json = arg_obj(args, "metainfo")?;
            let meta = metainfo_from_json(&meta_json);
            let wanted_files: HashSet<usize> = args
                .get("wantedFiles")
                .and_then(|v| v.as_array())
                .map(|a| a.iter().filter_map(|x| x.as_i64()).filter(|&x| x >= 0).map(|x| x as usize).collect())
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
            let pairs_json = |pairs: &[(String, Vec<String>)]| {
                pairs
                    .iter()
                    .map(|(d, sels)| json!([d, sels]))
                    .collect::<Vec<_>>()
            };
            Ok(json!({
                "snapshot": {
                    "compiledNetworkTsv": compiled.compiled_network_tsv,
                    "genericSelectorsText": compiled.generic_selectors_text,
                    "networkRuleCount": compiled.network_rule_count,
                    "genericCosmeticCount": compiled.generic_cosmetic_count,
                    "specificCosmeticCount": compiled.specific_cosmetic_count,
                    "specificRulesByDomain": pairs_json(&compiled.specific_rules_by_domain),
                    "specificExceptionsByDomain": pairs_json(&compiled.specific_exceptions_by_domain),
                    "excludedRulesByDomain": pairs_json(&compiled.excluded_rules_by_domain),
                    "globalCosmeticExceptions": compiled.global_cosmetic_exceptions,
                }
            }))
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
                "ids": tabs::order_hibernate_victims(&candidates, arg_bool(args, "includeMedia"))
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

        other => Err(format!("unknown method: {other}")),
    }
}

fn i64_array_arg(args: &Value, key: &str) -> Vec<i64> {
    args.get(key)
        .and_then(|v| v.as_array())
        .map(|a| a.iter().filter_map(|x| x.as_i64()).collect())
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
                    uuid: s.get("uuid").and_then(|x| x.as_str()).unwrap_or("").to_string(),
                    category: s.get("category").and_then(|x| x.as_str()).unwrap_or("").to_string(),
                    action_type: s.get("actionType").and_then(|x| x.as_str()).unwrap_or("").to_string(),
                    start_seconds: s.get("startSeconds").and_then(|x| x.as_f64()).unwrap_or(0.0),
                    end_seconds: s.get("endSeconds").and_then(|x| x.as_f64()).unwrap_or(0.0),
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
    let piece_hashes = v
        .get("pieceHashesHex")
        .and_then(|x| x.as_array())
        .map(|a| {
            a.iter()
                .filter_map(|h| h.as_str().and_then(sha1::hex_to_bytes))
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
            let text = match serde_json::from_str::<serde_json::Value>(&args_text) {
                Ok(args) if !args_text.trim().is_empty() => match crate::dispatch(&method_text, &args) {
                    Ok(value) => value.to_string(),
                    Err(message) => serde_json::json!({"error": message}).to_string(),
                },
                _ => {
                    let empty = serde_json::json!({});
                    match crate::dispatch(&method_text, &empty) {
                        Ok(value) => value.to_string(),
                        Err(message) => serde_json::json!({"error": message}).to_string(),
                    }
                }
            };
            Ok(env.new_string(text)?.into_raw())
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
    }

    #[test]
    fn dispatch_smoke_and_picker_handle() {
        let v = dispatch("core.version", &json!({})).unwrap();
        assert_eq!(v["version"], "1.0.0");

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
}
