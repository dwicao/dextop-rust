package com.dextop.rust

import org.json.JSONArray
import org.json.JSONObject

/** Thrown when the Rust core reports an error (`{"error": ...}`). */
class RustCoreException(message: String) : IllegalStateException(message)

/**
 * JNI bridge to the Rust core (`libdextop_core.so`, crate `dextop-core`).
 *
 * All ported logic lives in Rust and is reached through the single
 * [nativeCall] dispatcher: `method` + JSON args -> JSON result. Wrappers in
 * the ported Kotlin objects keep their original public APIs and translate
 * JSON here. If the native library cannot be loaded (e.g. a JVM unit test
 * running without the host build on `java.library.path`), [available] is
 * false and callers fall back to conservative defaults so the shell can
 * still start; the Gradle test wiring puts the host-built library on the
 * path so unit tests exercise the real Rust code.
 */
object RustCore {

    val available: Boolean

    init {
        available = try {
            System.loadLibrary("dextop_core")
            true
        } catch (t: Throwable) {
            false
        }
    }

    /** JNI entry point implemented in Rust (`Java_com_dextop_rust_RustCore_nativeCall`). */
    external fun nativeCall(method: String, argsJson: String): String

    /** Calls [method] with [args] and returns the result object. */
    fun call(method: String, args: JSONObject = JSONObject()): JSONObject {
        val raw = nativeCall(method, args.toString())
        val result = runCatching { JSONObject(raw) }
            .getOrElse { throw RustCoreException("Bad Rust result for $method: $raw") }
        result.optString("error").takeIf { it.isNotEmpty() }?.let { throw RustCoreException(it) }
        return result
    }

    fun callOrNull(method: String, args: JSONObject = JSONObject()): JSONObject? =
        runCatching { call(method, args) }.getOrNull()

    fun callString(method: String, args: JSONObject, key: String): String =
        call(method, args).optString(key)

    fun callNullableString(method: String, args: JSONObject, key: String): String? {
        val value = call(method, args).opt(key)
        return if (value == null || value === JSONObject.NULL) null else value.toString()
    }

    fun callBool(method: String, args: JSONObject, key: String = "result"): Boolean =
        call(method, args).optBoolean(key)

    fun callLong(method: String, args: JSONObject, key: String = "result"): Long =
        call(method, args).optLong(key)

    fun callInt(method: String, args: JSONObject, key: String = "result"): Int =
        call(method, args).optInt(key)

    fun callArray(method: String, args: JSONObject, key: String): JSONArray =
        call(method, args).optJSONArray(key) ?: JSONArray()

    /** Core version string from Rust, or null when unavailable. */
    fun coreVersion(): String? =
        if (!available) null else callOrNull("core.version")?.optString("version")
}
