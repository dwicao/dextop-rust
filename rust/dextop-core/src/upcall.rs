//! JNI upcalls from Rust-owned listener threads back into Kotlin.
//!
//! The MCP server listener runs in Rust, but tool execution drives the
//! Android UI and must happen in Kotlin. Kotlin registers its
//! `DextopMcpServer` instance once; Rust listener threads attach to the
//! JVM, invoke `executeToolBlockingJson(name, argumentsJson)`, and parse
//! the returned `{"content": ..., "isError": ...}` JSON.

use jni::objects::{GlobalRef, JString, JValue};
use jni::JNIEnv;
use serde_json::Value;
use std::sync::Mutex;

static VM: Mutex<Option<jni::JavaVM>> = Mutex::new(None);
static EXECUTOR: Mutex<Option<GlobalRef>> = Mutex::new(None);
static RELAY_EXECUTOR: Mutex<Option<GlobalRef>> = Mutex::new(None);

pub fn register(
    vm: jni::JavaVM,
    executor: &jni::objects::JObject,
    env: &mut JNIEnv,
) -> Result<(), String> {
    let gref = env
        .new_global_ref(executor)
        .map_err(|e| format!("new_global_ref: {e}"))?;
    *EXECUTOR.lock().map_err(|_| "executor lock poisoned")? = Some(gref);
    *VM.lock().map_err(|_| "vm lock poisoned")? = Some(vm);
    Ok(())
}

pub fn clear() {
    if let Ok(mut g) = EXECUTOR.lock() {
        *g = None;
    }
    if let Ok(mut g) = VM.lock() {
        *g = None;
    }
}

pub fn register_relay(
    vm: jni::JavaVM,
    executor: &jni::objects::JObject,
    env: &mut JNIEnv,
) -> Result<(), String> {
    let gref = env
        .new_global_ref(executor)
        .map_err(|e| format!("new_global_ref: {e}"))?;
    *RELAY_EXECUTOR.lock().map_err(|_| "relay executor lock poisoned")? = Some(gref);
    *VM.lock().map_err(|_| "vm lock poisoned")? = Some(vm);
    Ok(())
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
    let vm_holder = VM.lock().ok()?;
    let vm = vm_holder.as_ref()?;
    let mut guard = vm.attach_current_thread_guard().ok()?;
    let env = &mut *guard;
    let exec_holder = RELAY_EXECUTOR.lock().ok()?;
    let executor = exec_holder.as_ref()?;
    let j_url = env.new_string(url).ok()?;
    let j_method = env.new_string(method).ok()?;
    let j_ct = env.new_string(content_type).ok()?;
    let j_accept = env.new_string(accept).ok()?;
    let j_ua = env.new_string(user_agent).ok()?;
    let j_body = env.new_byte_array(body.len()).ok()?;
    if !body.is_empty() {
        let body_i8: Vec<i8> = body.iter().map(|&b| b as i8).collect();
        env.set_byte_array_region(&j_body, 0, &body_i8).ok()?;
    }
    let result = env
        .call_method(
            executor,
            "forwardUpstreamBlockingJson",
            "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;[B)Ljava/lang/String;",
            &[
                JValue::Object(&j_url),
                JValue::Object(&j_method),
                JValue::Object(&j_ct),
                JValue::Object(&j_accept),
                JValue::Object(&j_ua),
                JValue::Object(&j_body),
            ],
        )
        .ok()?;
    let obj = result.z().ok()?;
    let jstr = JString::from(obj);
    let text: String = env.get_string(&jstr).ok()?.into();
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
    let vm_holder = VM.lock().ok()?;
    let vm = vm_holder.as_ref()?;
    let mut guard = vm.attach_current_thread_guard().ok()?;
    let env = &mut *guard;
    let name_j = env.new_string(name).ok()?;
    let args_j = env.new_string(arguments.to_string()).ok()?;
    let exec_holder = EXECUTOR.lock().ok()?;
    let executor = exec_holder.as_ref()?;
    let result = env
        .call_method(
            executor,
            "executeToolBlockingJson",
            "(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;",
            &[JValue::Object(&name_j), JValue::Object(&args_j)],
        )
        .ok()?;
    let obj = result.z().ok()?;
    let jstr = JString::from(obj);
    let text: String = env.get_string(&jstr).ok()?.into();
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
