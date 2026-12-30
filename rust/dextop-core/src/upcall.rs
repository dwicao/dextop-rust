//! JNI upcalls from Rust-owned listener threads back into Kotlin.
//!
//! The MCP server listener runs in Rust, but tool execution drives the
//! Android UI and must happen in Kotlin. Kotlin registers its
//! `DextopMcpServer` instance once; Rust listener threads attach to the
//! JVM, invoke `executeToolBlockingJson(name, argumentsJson)`, and parse
//! the returned `{"content": ..., "isError": ...}` JSON.

use jni::objects::{GlobalRef, JObject, JString, JValue};
use jni::{jni_sig, jni_str, Env};
use serde_json::Value;
use std::sync::{Arc, Mutex};

struct UpcallState {
    vm: Option<jni::JavaVM>,
    executor: Option<Arc<GlobalRef<JObject<'static>>>>,
    relay_executor: Option<Arc<GlobalRef<JObject<'static>>>>,
}

static STATE: Mutex<UpcallState> = Mutex::new(UpcallState {
    vm: None,
    executor: None,
    relay_executor: None,
});

pub fn register(
    vm: jni::JavaVM,
    executor: &JObject,
    env: &mut Env,
) -> Result<(), String> {
    let gref = env
        .new_global_ref(executor)
        .map_err(|e| format!("new_global_ref: {e}"))?;
    let mut g = STATE.lock().map_err(|_| "upcall lock poisoned")?;
    g.executor = Some(Arc::new(gref));
    g.vm = Some(vm);
    Ok(())
}

pub fn clear() {
    if let Ok(mut g) = STATE.lock() {
        g.executor = None;
        if g.relay_executor.is_none() {
            g.vm = None;
        }
    }
}

pub fn clear_relay() {
    if let Ok(mut g) = STATE.lock() {
        g.relay_executor = None;
        if g.executor.is_none() {
            g.vm = None;
        }
    }
}

pub fn register_relay(
    vm: jni::JavaVM,
    executor: &JObject,
    env: &mut Env,
) -> Result<(), String> {
    let gref = env
        .new_global_ref(executor)
        .map_err(|e| format!("new_global_ref: {e}"))?;
    let mut g = STATE.lock().map_err(|_| "upcall lock poisoned")?;
    g.relay_executor = Some(Arc::new(gref));
    g.vm = Some(vm);
    Ok(())
}

fn with_attached<T>(
    f: impl FnOnce(&mut Env, &JObject) -> Result<T, jni::errors::Error>,
    relay: bool,
) -> Option<T> {
    // Clone VM + Arc<GlobalRef> under one lock and drop immediately so blocking
    // JNI upcalls never serialize each other or race register/clear.
    let (vm, executor) = {
        let g = STATE.lock().ok()?;
        let vm = g.vm.clone()?;
        let exec = if relay {
            g.relay_executor.as_ref().map(Arc::clone)?
        } else {
            g.executor.as_ref().map(Arc::clone)?
        };
        (vm, exec)
    };
    vm.attach_current_thread(|env| {
        env.with_local_frame(16, |env| f(env, executor.as_ref()))
    })
    .ok()
}

pub(crate) fn parse_relay_response_json(text: &str) -> Option<(u16, String, String, Vec<u8>)> {
    let parsed: Value = serde_json::from_str(text).ok()?;
    let status = u16::try_from(parsed.get("statusCode")?.as_u64()?).ok()?;
    let reason = parsed
        .get("statusMessage")
        .and_then(Value::as_str)
        .unwrap_or("")
        .to_string();
    let ct = parsed
        .get("contentType")
        .and_then(Value::as_str)
        .unwrap_or("message/ohttp-res")
        .to_string();
    let body_b64 = parsed.get("bodyB64").and_then(Value::as_str).unwrap_or("");
    let bytes = crate::b64_decode(body_b64).ok()?;
    Some((status, reason, ct, bytes))
}

/// Calls the Kotlin relay connector:
/// `forwardUpstreamBlockingJson(url, method, contentType, accept,
/// userAgent, body: byte[]) -> {"statusCode","statusMessage",
/// "contentType","bodyB64"}`. Returns (status, reason, contentType, body).
pub fn forward_upstream(
    url: &str,
    method: &str,
    content_type: &str,
    accept: &str,
    user_agent: &str,
    body: &[u8],
) -> Option<(u16, String, String, Vec<u8>)> {
    let text = with_attached(
        |env, executor| {
            let j_url = env.new_string(url)?;
            let j_method = env.new_string(method)?;
            let j_ct = env.new_string(content_type)?;
            let j_accept = env.new_string(accept)?;
            let j_ua = env.new_string(user_agent)?;
            let j_body = env.new_byte_array(body.len())?;
            if !body.is_empty() {
                // SAFETY: i8 and u8 have identical size/alignment and the slice is read-only.
                let body_i8: &[i8] = unsafe {
                    std::slice::from_raw_parts(body.as_ptr() as *const i8, body.len())
                };
                env.set_byte_array_region(&j_body, 0, body_i8)?;
            }
            let result = env.call_method(
                executor,
                jni_str!("forwardUpstreamBlockingJson"),
                jni_sig!("(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;[B)Ljava/lang/String;"),
                &[
                    JValue::Object(&j_url),
                    JValue::Object(&j_method),
                    JValue::Object(&j_ct),
                    JValue::Object(&j_accept),
                    JValue::Object(&j_ua),
                    JValue::Object(&j_body),
                ],
            )?;
            let obj = result.l()?;
            let jstr = env.cast_local::<JString>(obj)?;
            let text: String = env.get_string(&jstr)?.into();
            Ok(text)
        },
        true,
    )?;
    parse_relay_response_json(&text)
}

/// Invokes the Kotlin tool executor. Returns (content, isError).
pub fn execute_tool(name: &str, arguments: &Value) -> Option<(Value, bool)> {
    let args_text = arguments.to_string();
    let text = with_attached(
        |env, executor| {
            let name_j = env.new_string(name)?;
            let args_j = env.new_string(&args_text)?;
            let result = env.call_method(
                executor,
                jni_str!("executeToolBlockingJson"),
                jni_sig!("(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;"),
                &[JValue::Object(&name_j), JValue::Object(&args_j)],
            )?;
            let obj = result.l()?;
            let jstr = env.cast_local::<JString>(obj)?;
            let text: String = env.get_string(&jstr)?.into();
            Ok(text)
        },
        false,
    )?;
    let parsed: Value = serde_json::from_str(&text).ok()?;
    let content = parsed
        .get("content")
        .cloned()
        .unwrap_or(Value::Array(Vec::new()));
    let is_error = parsed
        .get("isError")
        .and_then(Value::as_bool)
        .unwrap_or(false);
    Some((content, is_error))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parse_relay_response_rejects_malformed_base64() {
        let ok = parse_relay_response_json(
            r#"{"statusCode":200,"statusMessage":"OK","contentType":"message/ohttp-res","bodyB64":"aGk="}"#,
        )
        .unwrap();
        assert_eq!(ok.0, 200);
        assert_eq!(ok.3, b"hi");

        let empty = parse_relay_response_json(
            r#"{"statusCode":204,"statusMessage":"No Content","contentType":"message/ohttp-res","bodyB64":""}"#,
        )
        .unwrap();
        assert_eq!(empty.3, b"");

        assert!(parse_relay_response_json(
            r#"{"statusCode":200,"statusMessage":"OK","contentType":"message/ohttp-res","bodyB64":"!!!bad!!!"}"#,
        )
        .is_none());
    }
}
