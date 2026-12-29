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

static VM: Mutex<Option<jni::JavaVM>> = Mutex::new(None);
static EXECUTOR: Mutex<Option<Arc<GlobalRef<JObject<'static>>>>> = Mutex::new(None);
static RELAY_EXECUTOR: Mutex<Option<Arc<GlobalRef<JObject<'static>>>>> = Mutex::new(None);

fn clear_vm_if_idle() {
    let exec_empty = EXECUTOR.lock().map(|g| g.is_none()).unwrap_or(true);
    let relay_empty = RELAY_EXECUTOR.lock().map(|g| g.is_none()).unwrap_or(true);
    if exec_empty && relay_empty {
        if let Ok(mut g) = VM.lock() {
            *g = None;
        }
    }
}

pub fn register(
    vm: jni::JavaVM,
    executor: &JObject,
    env: &mut Env,
) -> Result<(), String> {
    let gref = env
        .new_global_ref(executor)
        .map_err(|e| format!("new_global_ref: {e}"))?;
    *EXECUTOR.lock().map_err(|_| "executor lock poisoned")? = Some(Arc::new(gref));
    *VM.lock().map_err(|_| "vm lock poisoned")? = Some(vm);
    Ok(())
}

pub fn clear() {
    if let Ok(mut g) = EXECUTOR.lock() {
        *g = None;
    }
    clear_vm_if_idle();
}

pub fn clear_relay() {
    if let Ok(mut g) = RELAY_EXECUTOR.lock() {
        *g = None;
    }
    clear_vm_if_idle();
}

pub fn register_relay(
    vm: jni::JavaVM,
    executor: &JObject,
    env: &mut Env,
) -> Result<(), String> {
    let gref = env
        .new_global_ref(executor)
        .map_err(|e| format!("new_global_ref: {e}"))?;
    *RELAY_EXECUTOR.lock().map_err(|_| "relay executor lock poisoned")? = Some(Arc::new(gref));
    *VM.lock().map_err(|_| "vm lock poisoned")? = Some(vm);
    Ok(())
}

fn with_attached<T>(
    f: impl FnOnce(&mut Env, &JObject) -> Result<T, jni::errors::Error>,
    relay: bool,
) -> Option<T> {
    let vm = {
        let holder = VM.lock().ok()?;
        holder.clone()?
    };
    // Clone the Arc<GlobalRef> and drop the mutex immediately so blocking JNI
    // upcalls never serialize each other or deadlock against register/clear.
    let executor = {
        let holder = if relay {
            RELAY_EXECUTOR.lock()
        } else {
            EXECUTOR.lock()
        }
        .ok()?;
        holder.as_ref().map(Arc::clone)?
    };
    vm.attach_current_thread(|env| {
        env.with_local_frame(16, |env| f(env, executor.as_ref()))
    })
    .ok()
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
    let parsed: Value = serde_json::from_str(&text).ok()?;
    let status = parsed.get("statusCode")?.as_u64()? as u16;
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
    let bytes = crate::b64_decode(body_b64).unwrap_or_default();
    Some((status, reason, ct, bytes))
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
