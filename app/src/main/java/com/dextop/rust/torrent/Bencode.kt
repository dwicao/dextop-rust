package com.dextop.rust.torrent

import com.dextop.rust.RustCore
import org.json.JSONArray
import org.json.JSONObject
import java.util.Base64

/**
 * Minimal bencode parser/encoder for BitTorrent metainfo and peer messages.
 * Parsed values: Long (integers), ByteArray (byte strings), List<Any>,
 * LinkedHashMap<String, Any> (dictionaries, keys decoded as UTF-8).
 *
 * The codec lives in Rust (`dextop-core::torrent`); values cross JNI as a
 * tagged JSON tree with byte strings base64-encoded.
 */
object Bencode {

    fun parse(data: ByteArray): Any {
        check(RustCore.available) { "Rust core unavailable" }
        val result = runCatching {
            RustCore.call(
                "torrent.bencodeParse",
                JSONObject().put("dataB64", Base64.getEncoder().encodeToString(data))
            )
        }.getOrElse { throw IllegalArgumentException(it.message) }
        return treeToValue(result.getJSONObject("tree"))
    }

    /**
     * Parses one value starting at [offset] without requiring end-of-input.
     * Returns the value and the absolute offset just past it (used for
     * BEP9 metadata messages: bencoded header dict + raw data payload).
     */
    fun parsePrefix(data: ByteArray, offset: Int = 0): Pair<Any, Int> {
        check(RustCore.available) { "Rust core unavailable" }
        val result = runCatching {
            RustCore.call(
                "torrent.bencodeParsePrefix",
                JSONObject()
                    .put("dataB64", Base64.getEncoder().encodeToString(data))
                    .put("offset", offset)
            )
        }.getOrElse { throw IllegalArgumentException(it.message) }
        return treeToValue(result.getJSONObject("tree")) to result.optInt("consumed")
    }

    fun encode(value: Any): ByteArray {
        check(RustCore.available) { "Rust core unavailable" }
        val result = RustCore.call(
            "torrent.bencodeEncode",
            JSONObject().put("tree", valueToTree(value))
        )
        return Base64.getDecoder().decode(result.optString("dataB64"))
    }

    internal fun valueToTree(value: Any?): JSONObject = when (value) {
        is Long -> JSONObject().put("t", "i").put("v", value)
        is Int -> JSONObject().put("t", "i").put("v", value.toLong())
        is ByteArray -> JSONObject().put("t", "b")
            .put("b64", Base64.getEncoder().encodeToString(value))
        is String -> JSONObject().put("t", "s").put("v", value)
        is List<*> -> JSONObject().put("t", "l").put(
            "v",
            JSONArray().apply { value.forEach { put(valueToTree(it)) } }
        )
        is Map<*, *> -> JSONObject().put("t", "d").put(
            "v",
            JSONObject().apply {
                value.forEach { (key, v) -> put(key as String, valueToTree(v)) }
            }
        )
        null -> JSONObject().put("t", "b").put("b64", "")
        else -> throw IllegalArgumentException("Unencodable bencode value: ${value.javaClass}")
    }

    internal fun treeToValue(tree: JSONObject): Any = when (tree.optString("t")) {
        "i" -> tree.optLong("v")
        "b" -> Base64.getDecoder().decode(tree.optString("b64"))
        "s" -> tree.optString("v").toByteArray(Charsets.UTF_8)
        "l" -> {
            val arr = tree.getJSONArray("v")
            List(arr.length()) { i -> treeToValue(arr.getJSONObject(i)) }
        }
        "d" -> {
            val obj = tree.getJSONObject("v")
            val out = LinkedHashMap<String, Any>()
            for (key in obj.keys()) {
                out[key] = treeToValue(obj.getJSONObject(key))
            }
            out
        }
        else -> throw IllegalArgumentException("Bad bencode tree from Rust core: $tree")
    }

    internal fun compareBytes(a: ByteArray, b: ByteArray): Int {
        val len = minOf(a.size, b.size)
        for (i in 0 until len) {
            val diff = (a[i].toInt() and 0xFF) - (b[i].toInt() and 0xFF)
            if (diff != 0) return diff
        }
        return a.size - b.size
    }
}

/** Convenience accessors over parsed bencode dictionaries. */
@Suppress("UNCHECKED_CAST")
internal fun Any?.asBencodeMap(): Map<String, Any>? = this as? Map<String, Any>

internal fun Map<String, Any>?.bString(key: String): ByteArray? = this?.get(key) as? ByteArray

internal fun Map<String, Any>?.bLong(key: String): Long? = (this?.get(key) as? Number)?.toLong()

internal fun Map<String, Any>?.bMap(key: String): Map<String, Any>? = this?.get(key).asBencodeMap()

internal fun Map<String, Any>?.bList(key: String): List<*>? = this?.get(key) as? List<*>

internal fun ByteArray?.utf8OrNull(): String? =
    this?.let { String(it, Charsets.UTF_8).takeIf { s -> s.isNotBlank() } }

/** SHA-1 digest, computed by the Rust core. */
internal fun sha1(data: ByteArray): ByteArray {
    check(RustCore.available) { "Rust core unavailable" }
    val result = RustCore.call(
        "torrent.sha1Hex",
        JSONObject().put("dataB64", Base64.getEncoder().encodeToString(data))
    )
    return hexToBytes(result.optString("hex")) ?: ByteArray(0)
}

internal fun ByteArray.toHex(): String {
    val sb = StringBuilder(size * 2)
    for (b in this) sb.append("%02x".format(b.toInt() and 0xFF))
    return sb.toString()
}

internal fun hexToBytes(hex: String): ByteArray? {
    val clean = hex.trim().lowercase()
    if (clean.length % 2 != 0 || clean.any { it !in '0'..'9' && it !in 'a'..'f' }) return null
    val out = ByteArray(clean.length / 2)
    for (i in out.indices) {
        val hi = Character.digit(clean[i * 2], 16)
        val lo = Character.digit(clean[i * 2 + 1], 16)
        if (hi < 0 || lo < 0) return null
        out[i] = ((hi shl 4) or lo).toByte()
    }
    return out
}
