package com.dextop.rust.torrent

import com.dextop.rust.RustCore
import org.json.JSONArray
import org.json.JSONObject
import java.util.Base64

/** One file inside a torrent (path segments relative to the torrent root). */
data class TorrentFileEntry(
    val path: List<String>,
    val length: Long,
    /** Cumulative offset of this file's first byte within the torrent data. */
    val offset: Long
) {
    val displayPath: String get() = path.joinToString("/")
}

/**
 * Parsed torrent metainfo (from a `.torrent` file or from BEP9 metadata
 * fetched for a magnet link). [infoDict] is retained so the metainfo can be
 * re-encoded/persisted; its canonical encoding hashes to [infoHash].
 *
 * Parsing/validation lives in Rust (`dextop-core::torrent`); this class is
 * the Kotlin model the session engine already speaks to.
 */
class TorrentMetainfo(
    val infoHash: ByteArray,
    val name: String,
    val pieceLength: Long,
    val pieceHashes: List<ByteArray>,
    val files: List<TorrentFileEntry>,
    val announce: String?,
    val announceList: List<List<String>>,
    val infoDict: Map<String, Any>
) {
    val totalLength: Long = files.sumOf { it.length }
    val pieceCount: Int get() = pieceHashes.size

    /** All trackers flattened, de-duplicated, announce first. */
    val trackers: List<String> = buildList {
        announce?.takeIf { it.isNotBlank() }?.let { add(it) }
        for (tier in announceList) {
            for (tracker in tier) {
                if (tracker.isNotBlank() && tracker !in this) add(tracker)
            }
        }
    }

    fun pieceByteCount(pieceIndex: Int): Long {
        val start = pieceIndex.toLong() * pieceLength
        return minOf(pieceLength, totalLength - start).coerceAtLeast(0L)
    }

    /** First/last piece indices covering file [fileIndex] (empty file -> -1..-2). */
    fun filePieceRange(fileIndex: Int): IntRange {
        if (!RustCore.available) {
            val file = files[fileIndex]
            if (file.length <= 0L) return -1..-2
            val first = (file.offset / pieceLength).toInt()
            val last = ((file.offset + file.length - 1L) / pieceLength).toInt()
            return first..last
        }
        val file = files[fileIndex]
        val result = RustCore.call(
            "torrent.filePieceRange",
            JSONObject()
                .put("pieceLength", pieceLength)
                .put("offset", file.offset)
                .put("length", file.length)
        )
        return result.optInt("first")..result.optInt("last")
    }

    /** Full metainfo dict (info + trackers) re-encoded for persistence. */
    fun encodeMetainfoBytes(): ByteArray {
        val top = mutableMapOf<String, Any>("info" to infoDict)
        announce?.let { top["announce"] = it }
        if (announceList.isNotEmpty()) {
            top["announce-list"] = announceList.map { tier ->
                tier.map { it.toByteArray(Charsets.UTF_8) }
            }
        }
        return Bencode.encode(top)
    }

    override fun equals(other: Any?): Boolean =
        other is TorrentMetainfo && infoHash.contentEquals(other.infoHash) && name == other.name

    override fun hashCode(): Int = infoHash.contentHashCode()

    companion object {
        const val MAX_PIECE_LENGTH = 64L * 1024 * 1024
        const val MAX_PIECES = 250_000

        fun parse(bytes: ByteArray): TorrentMetainfo {
            check(RustCore.available) { "Rust core unavailable" }
            val result = runCatching {
                RustCore.call(
                    "torrent.metainfoParse",
                    JSONObject().put("dataB64", Base64.getEncoder().encodeToString(bytes))
                )
            }.getOrElse { throw IllegalArgumentException(it.message) }
            return metainfoFromJson(result.getJSONObject("metainfo"))
        }

        /** Builds metainfo from an info dict (e.g. fetched via BEP9 for magnet links). */
        fun fromInfoDict(
            info: Map<String, Any>,
            infoHash: ByteArray,
            announce: String?,
            announceList: List<List<String>>
        ): TorrentMetainfo {
            check(RustCore.available) { "Rust core unavailable" }
            val announceListJson = JSONArray().apply {
                announceList.forEach { tier -> put(JSONArray(tier)) }
            }
            val result = runCatching {
                RustCore.call(
                    "torrent.metainfoFromInfo",
                    JSONObject()
                        .put("infoTree", Bencode.valueToTree(info))
                        .put("infoHashHex", infoHash.toHex())
                        .put("announce", announce ?: JSONObject.NULL)
                        .put("announceList", announceListJson)
                )
            }.getOrElse { throw IllegalArgumentException(it.message) }
            return metainfoFromJson(result.getJSONObject("metainfo"))
        }

        private fun metainfoFromJson(obj: JSONObject): TorrentMetainfo {
            val hashesArr = obj.optJSONArray("pieceHashesHex")
            val pieceHashes = if (hashesArr == null) emptyList()
                else List(hashesArr.length()) { i ->
                    hexToBytes(hashesArr.optString(i)) ?: ByteArray(0)
                }
            val filesArr = obj.optJSONArray("files")
            val files = if (filesArr == null) emptyList()
                else List(filesArr.length()) { i ->
                    val f = filesArr.getJSONObject(i)
                    val pathArr = f.optJSONArray("path")
                    TorrentFileEntry(
                        path = if (pathArr == null) emptyList()
                            else List(pathArr.length()) { j -> pathArr.optString(j) },
                        length = f.optLong("length"),
                        offset = f.optLong("offset")
                    )
                }
            val trackerArr = obj.optJSONArray("announceList")
            val announceList = if (trackerArr == null) emptyList()
                else List(trackerArr.length()) { i ->
                    val tier = trackerArr.getJSONArray(i)
                    List(tier.length()) { j -> tier.optString(j) }
                }
            @Suppress("UNCHECKED_CAST")
            val infoDict = Bencode.treeToValue(obj.getJSONObject("infoTree")) as? Map<String, Any>
                ?: emptyMap()
            return TorrentMetainfo(
                infoHash = hexToBytes(obj.optString("infoHashHex")) ?: ByteArray(0),
                name = obj.optString("name"),
                pieceLength = obj.optLong("pieceLength"),
                pieceHashes = pieceHashes,
                files = files,
                announce = if (obj.isNull("announce")) null else obj.optString("announce"),
                announceList = announceList,
                infoDict = infoDict
            )
        }

        internal fun sanitizeSegment(raw: String): String {
            if (!RustCore.available) return raw.replace(Regex("[\\\\/:*?\"<>|\\u0000-\\u001F]"), "_").trim().ifBlank { "torrent" }
            return RustCore.callString(
                "torrent.sanitizeSegment",
                JSONObject().put("raw", raw),
                "result"
            )
        }
    }
}
