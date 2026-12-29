package com.dextop.rust

import org.json.JSONArray
import org.json.JSONObject

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Thrown when the Rust core reports an error (`{"error": ...}`). */
class RustCoreException(message: String) : IllegalStateException(message)

/**
 * Sequential decoder for the packed little-endian payloads returned by the
 * typed native fast paths. Strings are u32 byte-length-prefixed UTF-8.
 * Throws on truncated/corrupt input; callers runCatching to their fallback.
 */
class PackedReader(bytes: ByteArray) {
    private val buf: ByteBuffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)

    fun readU8(): Int = buf.get().toInt() and 0xFF

    fun readU32(): Long = buf.int.toLong() and 0xFFFF_FFFFL

    fun readLong(): Long = buf.long

    fun readStr(): String {
        val n = buf.int
        require(n >= 0 && n <= buf.remaining()) { "bad packed string length $n" }
        val arr = ByteArray(n)
        buf.get(arr)
        return String(arr, Charsets.UTF_8)
    }
}

/** Encoder twin of [PackedReader] for packed payloads sent to Rust. */
class PackedWriter {
    private val out = ByteArrayOutputStream()
    private val scratch = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)

    fun putU32(v: Int) {
        scratch.clear()
        scratch.putInt(v)
        out.write(scratch.array(), 0, 4)
    }

    fun putStr(s: String) {
        val b = s.toByteArray(Charsets.UTF_8)
        putU32(b.size)
        out.write(b)
    }

    fun putRawBytes(bytes: ByteArray) {
        out.write(bytes)
    }

    fun toByteArray(): ByteArray = out.toByteArray()
}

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

    /**
     * Binary companion entry (`Java_com_dextop_rust_RustCore_nativeCallBinary`):
     * bulk bytes travel as a raw [ByteArray] instead of base64 inside the JSON
     * args/result. Returns null when Rust reports an error.
     */
    external fun nativeCallBinary(method: String, argsJson: String, payload: ByteArray?): ByteArray?

    // Typed fast paths (v1.15.0): single-string hot calls that skip the
    // JSON envelope entirely. Implementations in Rust are the same pure
    // functions behind the corresponding JSON dispatch methods.
    external fun nativeUrlRewriteDesktop(url: String): String
    external fun nativeNormalizeHost(input: String): String?
    external fun nativeIsYoutubeHost(host: String): Boolean
    external fun nativeIsGoogleSignInHost(host: String): Boolean
    external fun nativeExtractYoutubeShortsVideoId(url: String): String?
    external fun nativeIsYoutubeShortsFeedUrl(url: String): Boolean
    external fun nativeFaviconOriginKey(url: String): String?
    external fun nativeFaviconHostOf(url: String): String?
    external fun nativeComputeTabWidthDp(stripWidthDp: Int, regularCount: Int): Int
    external fun nativeViewportIsDesktop(desktop: Boolean): Boolean

    // Packed-binary fast paths (v1.15.4): fixed-layout little-endian
    // payloads (strings are u32-length-prefixed UTF-8) instead of JSON
    // envelopes. Layouts are documented per call site and pinned by Rust
    // unit tests; decoders below mirror them exactly.
    external fun nativeBlockedEvent(
        pageUrl: String,
        pageHost: String,
        blockedHost: String,
        normalizeBlocked: Boolean,
        resourceType: String
    ): ByteArray?

    external fun nativeSetSuggestionCache(payload: ByteArray): Boolean

    external fun nativeBuildSuggestions(query: String, maxResults: Int): ByteArray?

    external fun nativeTorrentSnapshot(id: String): ByteArray?

    /**
     * Evaluates a network request directly against the Rust-held ABP `NetMatcher`.
     * Returns: 0=none, 1=allow, 2=block, 3=block_important, 4=empty.
     */
    external fun nativeAbpMatch(
        url: String,
        reqHost: String,
        originHost: String,
        reqType: String
    ): Int

    // Wave 1 typed fast paths (zero JSON envelope for hot UI / adblock calls)
    external fun nativeEstimateBytesSaved(resourceType: String): Long
    external fun nativeEstimateTimeSavedMs(resourceType: String): Long
    external fun nativeSetAllowlistedHosts(payload: ByteArray): Boolean
    external fun nativeIsSiteProtected(url: String, globalEnabled: Boolean): Boolean
    external fun nativeShouldAutoSyncTab(
        hasManualOverride: Boolean,
        tabDesktopMode: Boolean,
        targetDesktopMode: Boolean
    ): Boolean
    external fun nativeResolveEffectiveDesktopMode(
        preference: String,
        isDesktopEnv: Boolean,
        hasScoped: Boolean,
        scopedChoice: Boolean,
        hasRecord: Boolean,
        recordIsDesktop: Boolean,
        hasSite: Boolean,
        siteOverride: Boolean
    ): Boolean

    /**
     * Registers the Kotlin MCP tool executor object for Rust listener
     * upcalls (`executeToolBlockingJson`). Pass null to clear.
     */
    external fun nativeRegisterMcpExecutor(executor: Any?)

    /** Registers the Kotlin OHTTP relay connector for Rust relay upcalls. */
    external fun nativeRegisterRelayExecutor(executor: Any?)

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

    /**
     * Binary call returning raw bytes; throws [RustCoreException] on error.
     * Rust results carry a 1-byte tag: 1 = payload follows, 0 = UTF-8 error
     * message follows (mirrors the JSON channel's `{"error": ...}`).
     */
    fun callBinary(method: String, args: JSONObject = JSONObject(), payload: ByteArray? = null): ByteArray {
        val raw = nativeCallBinary(method, args.toString(), payload)
            ?: throw RustCoreException("Binary Rust call failed: $method")
        if (raw.isEmpty()) throw RustCoreException("Empty binary result for $method")
        return if (raw[0].toInt() == 0) {
            throw RustCoreException(String(raw, 1, raw.size - 1, Charsets.UTF_8))
        } else {
            raw.copyOfRange(1, raw.size)
        }
    }

    fun callBinaryOrNull(method: String, args: JSONObject = JSONObject(), payload: ByteArray? = null): ByteArray? =
        runCatching { callBinary(method, args, payload) }.getOrNull()

    /** Binary call whose result is a JSON document encoded as UTF-8 bytes. */
    fun callBinaryJson(method: String, args: JSONObject = JSONObject(), payload: ByteArray? = null): JSONObject? =
        callBinaryOrNull(method, args, payload)?.let { bytes ->
            runCatching { JSONObject(String(bytes, Charsets.UTF_8)) }.getOrNull()
        }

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

    /** Typed raw-byte store write (skips JSON envelope + Rust DOM parse/clone). */
    external fun nativeWriteDocRaw(name: String, jsonUtf8: ByteArray): Boolean

    /** Typed raw-byte store read (skips JSON envelope + tag-byte copy). */
    external fun nativeReadDocRaw(name: String): ByteArray?

    /** Core version string from Rust, or null when unavailable. */
    fun coreVersion(): String? =
        if (!available) null else callOrNull("core.version")?.optString("version")
}
