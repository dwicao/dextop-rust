package com.dextop.rust.torrent

import com.dextop.rust.RustCore
import org.json.JSONObject

/** Parsed magnet link (BitTorrent v1 / btih only).
 *
 * Parsing lives in Rust (`dextop-core::torrent::parse_magnet`).
 */
data class MagnetLink(
    val infoHash: ByteArray,
    val displayName: String?,
    val trackers: List<String>,
    val rawUri: String
) {
    val infoHashHex: String get() = infoHash.toHex()

    override fun equals(other: Any?): Boolean =
        other is MagnetLink && infoHash.contentEquals(other.infoHash)

    override fun hashCode(): Int = infoHash.contentHashCode()

    companion object {
        fun isMagnetUri(raw: String?): Boolean =
            raw?.trim()?.startsWith("magnet:", ignoreCase = true) == true

        fun parse(rawUri: String): MagnetLink {
            check(RustCore.available) { "Rust core unavailable" }
            val result = runCatching {
                RustCore.call(
                    "torrent.magnetParse",
                    JSONObject().put("uri", rawUri)
                )
            }.getOrElse { throw IllegalArgumentException(it.message) }
            val trackersArr = result.optJSONArray("trackers")
            return MagnetLink(
                infoHash = hexToBytes(result.optString("infoHashHex")) ?: ByteArray(0),
                displayName = if (result.isNull("displayName")) null else result.optString("displayName"),
                trackers = if (trackersArr == null) emptyList()
                    else List(trackersArr.length()) { trackersArr.optString(it) },
                rawUri = result.optString("rawUri")
            )
        }

        /** btih payload: 40-char hex or 32-char base32 (RFC 4648, no padding). */
        internal fun parseBtih(payload: String): ByteArray? {
            // Kept for internal callers; implemented via the Rust magnet
            // parser by round-tripping a synthetic magnet URI.
            if (!RustCore.available) return null
            val clean = payload.trim()
            val hex = runCatching {
                RustCore.call(
                    "torrent.magnetParse",
                    JSONObject().put("uri", "magnet:?xt=urn:btih:$clean")
                ).optString("infoHashHex")
            }.getOrNull()
            return hex?.let { hexToBytes(it) }
        }
    }
}
