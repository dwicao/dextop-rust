package com.dextop.rust.torrent

import com.dextop.rust.RustCore
import org.json.JSONArray
import org.json.JSONObject

/**
 * Rarest-first piece selection with endgame support.
 *
 * State lives in the Rust core (`dextop-core::torrent::PiecePicker`, behind
 * a Mutex mirroring the old `@Synchronized` contract); this class holds the
 * opaque JNI handle and forwards every operation. Call [close] when the
 * owning session is disposed to free the native picker promptly.
 */
class PiecePicker(
    val pieceCount: Int,
    wantedPieces: BooleanArray
) : AutoCloseable {

    @Volatile
    private var handle: Long = 0

    init {
        require(wantedPieces.size == pieceCount) { "Wanted bitmap size mismatch" }
        check(RustCore.available) { "Rust core unavailable" }
        handle = RustCore.call(
            "picker.create",
            JSONObject()
                .put("pieceCount", pieceCount)
                .put("wanted", wantedPieces.toJsonArray())
        ).optLong("handle")
        require(handle != 0L) { "Rust picker create returned no handle" }
    }

    @Volatile
    private var closed = false

    // HAVE batching: availability updates are applied in Rust in batches
    // (flushed at 64 entries and before every pick/counts decision) instead
    // of one JNI round-trip per HAVE message.
    private val batchLock = Any()
    private val pendingHaves = ArrayList<Int>()
    // Pieces already acquired atomically by pickSetAcquire; the session's
    // acquirePiece callback for these must not double-acquire in Rust.
    private val preAcquired = HashSet<Int>()

    private fun activeHandle(): Long = synchronized(batchLock) {
        check(!closed && handle != 0L) { "PiecePicker closed" }
        handle
    }

    private fun flushPendingHaves() {
        val h: Long
        val batch: List<Int>
        synchronized(batchLock) {
            if (closed || handle == 0L || pendingHaves.isEmpty()) return
            h = handle
            batch = ArrayList(pendingHaves)
            pendingHaves.clear()
        }
        RustCore.call(
            "picker.onHaveBatch",
            JSONObject().put("handle", h).put("pieces", JSONArray(batch))
        )
    }

    private fun counts(): JSONObject {
        val h = activeHandle()
        flushPendingHaves()
        return RustCore.call("picker.counts", JSONObject().put("handle", h))
    }

    val completedWantedCount: Int
        get() = counts().optInt("completedWantedCount")

    val wantedCount: Int
        get() = counts().optInt("wantedCount")

    fun isWanted(piece: Int): Boolean =
        RustCore.callBool("picker.isWanted", JSONObject().put("handle", activeHandle()).put("piece", piece))

    fun isComplete(piece: Int): Boolean =
        RustCore.callBool("picker.isComplete", JSONObject().put("handle", activeHandle()).put("piece", piece))

    fun allWantedComplete(): Boolean = counts().optBoolean("allWantedComplete")

    fun setWantedPieces(newWanted: BooleanArray) {
        require(newWanted.size == pieceCount) { "Wanted bitmap size mismatch" }
        val h = activeHandle()
        runCatching {
            RustCore.call(
                "picker.setWanted",
                JSONObject().put("handle", h).put("wanted", newWanted.toJsonArray())
            )
        }.getOrElse { throw IllegalArgumentException(it.message) }
    }

    fun markCompleted(piece: Int) {
        RustCore.call("picker.markCompleted", JSONObject().put("handle", activeHandle()).put("piece", piece))
    }

    fun onPeerBitfield(bitfield: BooleanArray) {
        RustCore.call(
            "picker.onPeerBitfield",
            JSONObject().put("handle", activeHandle()).put("bitfield", bitfield.toJsonArray())
        )
    }

    fun onHave(piece: Int) {
        val shouldFlush: Boolean
        synchronized(batchLock) {
            if (closed || handle == 0L) return
            pendingHaves.add(piece)
            shouldFlush = pendingHaves.size >= HAVE_BATCH_FLUSH_THRESHOLD
        }
        if (shouldFlush) flushPendingHaves()
    }

    fun onPeerPiecesGone(pieces: Set<Int>) {
        RustCore.call(
            "picker.onPeerPiecesGone",
            JSONObject().put("handle", activeHandle()).put("pieces", JSONArray(pieces.toList()))
        )
    }

    fun onPeerGone(bitfield: BooleanArray?) {
        RustCore.call(
            "picker.onPeerGone",
            JSONObject()
                .put("handle", activeHandle())
                .put("bitfield", bitfield?.toJsonArray() ?: JSONObject.NULL)
        )
    }

    fun acquireInFlight(piece: Int) {
        val h: Long
        val alreadyAcquired = synchronized(batchLock) {
            if (closed || handle == 0L) return
            h = handle
            preAcquired.remove(piece)
        }
        if (alreadyAcquired) return
        RustCore.call("picker.acquireInFlight", JSONObject().put("handle", h).put("piece", piece))
    }

    fun releaseInFlight(piece: Int) {
        val h = synchronized(batchLock) {
            if (closed || handle == 0L) return
            preAcquired.remove(piece)
            handle
        }
        RustCore.call("picker.releaseInFlight", JSONObject().put("handle", h).put("piece", piece))
    }

    fun clearInFlight(piece: Int) {
        val h = synchronized(batchLock) {
            if (closed || handle == 0L) return
            preAcquired.remove(piece)
            handle
        }
        RustCore.call("picker.clearInFlight", JSONObject().put("handle", h).put("piece", piece))
    }

    /**
     * Set-based variant of [pick] used by the peer wire protocol. Picks and
     * acquires atomically in Rust (one JNI call instead of pick+acquire);
     * the matching [acquireInFlight] call from the session becomes a no-op
     * for pieces returned here.
     */
    fun pick(havePieces: Set<Int>): Int? {
        val h = activeHandle()
        flushPendingHaves()
        val piece = RustCore.call(
            "picker.pickSetAcquire",
            JSONObject().put("handle", h).put("pieces", JSONArray(havePieces.toList()))
        ).optInt("piece", -1)
        if (piece < 0) return null
        synchronized(batchLock) {
            if (!closed) preAcquired.add(piece)
        }
        return piece
    }

    /**
     * Picks the next piece for a peer holding [peerHas]: rarest available
     * wanted piece first; pieces already in-flight elsewhere are only
     * duplicated in endgame (when nothing else is available).
     */
    fun pick(peerHas: BooleanArray): Int? {
        val h = activeHandle()
        flushPendingHaves()
        val piece = RustCore.call(
            "picker.pickBitfield",
            JSONObject().put("handle", h).put("peerHas", peerHas.toJsonArray())
        ).optInt("piece", -1)
        return piece.takeIf { it >= 0 }
    }

    /** Snapshot of completed flags (for resume persistence). */
    fun completedSnapshot(): BooleanArray {
        val arr = RustCore.callArray(
            "picker.completedSnapshot",
            JSONObject().put("handle", activeHandle()),
            "completed"
        )
        return BooleanArray(arr.length()) { arr.optBoolean(it) }
    }

    override fun close() {
        val h: Long
        synchronized(batchLock) {
            if (closed) return
            closed = true
            h = handle
            handle = 0
            pendingHaves.clear()
            preAcquired.clear()
        }
        if (h != 0L && RustCore.available) {
            runCatching { RustCore.call("picker.free", JSONObject().put("handle", h)) }
        }
    }

    protected fun finalize() {
        runCatching { close() }
    }

    companion object {
        private const val HAVE_BATCH_FLUSH_THRESHOLD = 64

        /** Wanted-piece bitmap for the given wanted file indices. */
        fun wantedPiecesForFiles(metainfo: TorrentMetainfo, wantedFiles: Set<Int>): BooleanArray {
            check(RustCore.available) { "Rust core unavailable" }
            val metaJson = JSONObject()
                .put("pieceLength", metainfo.pieceLength)
                .put("files", JSONArray().apply {
                    metainfo.files.forEach { f ->
                        put(
                            JSONObject()
                                .put("path", JSONArray(f.path))
                                .put("length", f.length)
                                .put("offset", f.offset)
                        )
                    }
                })
                .put("pieceHashesHex", JSONArray().apply {
                    metainfo.pieceHashes.forEach { put(it.toHex()) }
                })
            val arr = RustCore.callArray(
                "picker.wantedForFiles",
                JSONObject()
                    .put("metainfo", metaJson)
                    .put("wantedFiles", JSONArray(wantedFiles.toList())),
                "wanted"
            )
            return BooleanArray(arr.length()) { arr.optBoolean(it) }
        }
    }
}

private fun BooleanArray.toJsonArray(): JSONArray = JSONArray().apply {
    forEach { put(it) }
}

/** Tiny synchronized rate limiter shared by all peers of one torrent session. */
class RateLimiter(@Volatile var bytesPerSecond: Long) {
    private var nextFreeNanos = System.nanoTime()

    /** Blocks until [byteCount] may be transferred at the configured rate. */
    fun acquire(byteCount: Int) {
        val rate = bytesPerSecond
        if (rate <= 0L || byteCount <= 0) return
        val waitNanos: Long
        synchronized(this) {
            val now = System.nanoTime()
            // Prevent unbounded credit accumulation while idle (subtraction is wrap/sign-safe).
            if (now - nextFreeNanos > 1_000_000_000L) nextFreeNanos = now
            val start = if (nextFreeNanos - now > 0L) nextFreeNanos else now
            val duration = (byteCount.toDouble() * 1_000_000_000.0 / rate.toDouble()).toLong()
            nextFreeNanos = start + duration
            waitNanos = (start - now).coerceAtLeast(0L)
        }
        if (waitNanos > 0L) {
            try {
                Thread.sleep(waitNanos / 1_000_000L, (waitNanos % 1_000_000L).toInt())
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
    }
}
