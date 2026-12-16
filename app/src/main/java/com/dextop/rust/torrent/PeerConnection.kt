package com.dextop.rust.torrent

import com.dextop.rust.RustCore
import org.json.JSONObject
import java.io.DataInputStream
import java.io.EOFException
import java.io.OutputStream
import java.util.Base64
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * One peer connection: handshake, bitfield/have tracking, piece download
 * (16 KiB blocks, pipelined), BEP10 extension handshake, BEP9 metadata
 * fetch, and piece upload serving. Runs on its own thread; the session
 * stops it by calling [close] (which closes the socket and unblocks reads).
 */
class PeerConnection(
    val remote: InetSocketAddress,
    private val infoHash: ByteArray,
    private val peerId: ByteArray,
    private val callbacks: Callbacks
) {
    interface Callbacks {
        fun isActive(): Boolean
        fun metainfo(): TorrentMetainfo?
        fun pickPiece(havePieces: Set<Int>): Int?
        fun acquirePiece(piece: Int)
        fun releasePiece(piece: Int)
        fun onPieceData(peer: PeerConnection, piece: Int, data: ByteArray)
        fun onMetadataPiece(peer: PeerConnection, pieceIndex: Int, data: ByteArray)
        fun onPeerDisconnected(peer: PeerConnection)
        fun readPieceBlock(piece: Int, begin: Int, length: Int): ByteArray?
        fun downloadLimiter(): RateLimiter
        fun uploadLimiter(): RateLimiter
        fun log(message: String)
        fun onMetadataSize(peer: PeerConnection, size: Long) {}
        fun onBitfield(peer: PeerConnection) {}
        fun onHave(peer: PeerConnection, piece: Int) {}
    }

    val havePieces: MutableSet<Int> = HashSet()
    @Volatile var remotePeerIdText: String = ""
    @Volatile var peerChokingMe: Boolean = true
    @Volatile var uploadedBytes: Long = 0
    @Volatile var downloadedBytes: Long = 0

    @Volatile private var closed = false
    private var socket: Socket? = null
    private var input: DataInputStream? = null
    private var output: OutputStream? = null
    private val writeLock = Any()

    private var remoteSupportsExtensions = false
    private var remoteUtMetadataId: Int? = null
    private var remoteMetadataSize: Long? = null

    private var interestedSent = false
    private var loggedFirstRequest = false
    private var loggedFirstBlock = false
    private var lastSentNanos = System.nanoTime()
    private var outstandingRequests = 0

    // Current downloading piece assembly.
    private var currentPiece = -1
    private var currentBuffer: ByteArray? = null
    private var currentBlockReceived: BooleanArray? = null
    private var currentBlockRequested: BooleanArray? = null
    private var currentReceivedBlocks = 0

    // BEP9 metadata fetch state.
    private var metadataNextPiece = 0
    private var metadataInFlightPiece = -1

    fun close() {
        if (closed) return
        closed = true
        runCatching { socket?.close() }
        socket = null
    }

    fun isClosed(): Boolean = closed

    fun run() {
        try {
            val newSocket = Socket()
            socket = newSocket
            newSocket.tcpNoDelay = true
            newSocket.connect(remote, CONNECT_TIMEOUT_MS)
            newSocket.soTimeout = READ_POLL_TIMEOUT_MS
            val out = newSocket.getOutputStream()
            val inp = DataInputStream(newSocket.getInputStream())
            output = out
            input = inp

            writeRaw(buildHandshake())
            newSocket.soTimeout = CONNECT_TIMEOUT_MS
            readHandshake(inp)
            newSocket.soTimeout = READ_POLL_TIMEOUT_MS
            if (closed || !callbacks.isActive()) return

            callbacks.log("peer $remote handshake ok ext=$remoteSupportsExtensions")
            if (remoteSupportsExtensions) {
                sendExtendedHandshake()
            }
            sendMessage(MSG_INTERESTED, ByteArray(0))
            interestedSent = true

            while (!closed && callbacks.isActive()) {
                driveRequests()
                driveMetadataRequest()
                val msg = readMessage(inp) ?: continue // poll timeout: re-drive/keepalive
                if (msg.id != MSG_KEEP_ALIVE) {
                    handleMessage(msg)
                }
            }
        } catch (err: Throwable) {
            if (!closed) callbacks.log("peer $remote disconnect: ${err.message}")
        } finally {
            callbacks.onPeerDisconnected(this)
            close()
        }
    }

    // --- handshake -------------------------------------------------------

    private fun rustBytes(method: String, args: JSONObject): ByteArray =
        Base64.getDecoder().decode(RustCore.callString(method, args, "bytes"))

    private fun buildHandshake(): ByteArray {
        if (RustCore.available) {
            return rustBytes(
                "peer.buildHandshake",
                JSONObject()
                    .put("infoHash", Base64.getEncoder().encodeToString(infoHash))
                    .put("peerId", Base64.getEncoder().encodeToString(peerId))
            )
        }
        val reserved = ByteArray(8)
        reserved[5] = 0x10 // BEP10 extension protocol bit
        val out = ByteArray(68)
        out[0] = 19
        val proto = "BitTorrent protocol".toByteArray(Charsets.US_ASCII)
        System.arraycopy(proto, 0, out, 1, proto.size)
        System.arraycopy(reserved, 0, out, 20, 8)
        System.arraycopy(infoHash, 0, out, 28, 20)
        System.arraycopy(peerId, 0, out, 48, 20)
        return out
    }

    private fun readHandshake(inp: DataInputStream) {
        val header = ByteArray(68)
        inp.readFully(header)
        if (RustCore.available) {
            val result = RustCore.call(
                "peer.parseHandshake",
                JSONObject()
                    .put("header", Base64.getEncoder().encodeToString(header))
                    .put("infoHash", Base64.getEncoder().encodeToString(infoHash))
            )
            remotePeerIdText = result.optString("peerIdText")
            remoteSupportsExtensions = result.optBoolean("supportsExtensions")
            return
        }
        require(header[0].toInt() == 19) { "Bad peer handshake" }
        val proto = String(header, 1, 19, Charsets.US_ASCII)
        require(proto == "BitTorrent protocol") { "Bad peer protocol string" }
        val theirHash = header.copyOfRange(28, 48)
        require(theirHash.contentEquals(infoHash)) { "Infohash mismatch with peer" }
        remotePeerIdText = header.copyOfRange(48, 68).toString(Charsets.US_ASCII)
            .filter { !it.isISOControl() }
        remoteSupportsExtensions = (header[25].toInt() and 0x10) != 0
    }

    // --- sending ---------------------------------------------------------

    private fun writeRaw(bytes: ByteArray) {
        val stream = output ?: throw IllegalStateException("Socket not connected")
        synchronized(writeLock) {
            stream.write(bytes)
            stream.flush()
        }
        lastSentNanos = System.nanoTime()
    }

    private fun sendMessage(id: Int, payload: ByteArray) {
        if (RustCore.available) {
            writeRaw(
                rustBytes(
                    "peer.frameMessage",
                    JSONObject()
                        .put("id", id)
                        .put("payload", Base64.getEncoder().encodeToString(payload))
                )
            )
            return
        }
        val buffer = ByteBuffer.allocate(5 + payload.size).order(ByteOrder.BIG_ENDIAN)
        buffer.putInt(1 + payload.size)
        buffer.put(id.toByte())
        buffer.put(payload)
        writeRaw(buffer.array())
    }

    private fun sendKeepAlive() {
        if (RustCore.available) {
            writeRaw(rustBytes("peer.keepAlive", JSONObject()))
            return
        }
        writeRaw(byteArrayOf(0, 0, 0, 0))
    }

    fun sendHave(piece: Int) {
        if (closed) return
        runCatching {
            if (RustCore.available) {
                writeRaw(
                    rustBytes(
                        "peer.haveMessage",
                        JSONObject().put("piece", piece)
                    )
                )
                return@runCatching
            }
            val payload = ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(piece).array()
            sendMessage(MSG_HAVE, payload)
        }
    }

    private fun sendExtendedHandshake() {
        if (RustCore.available) {
            writeRaw(rustBytes("peer.extendedHandshake", JSONObject()))
            return
        }
        val dict = mapOf<String, Any>(
            "m" to mapOf<String, Any>("ut_metadata" to 1L)
        )
        val payload = byteArrayOf(0) + Bencode.encode(dict)
        val framed = ByteArray(1 + payload.size)
        framed[0] = MSG_EXTENDED.toByte()
        System.arraycopy(payload, 0, framed, 1, payload.size)
        val buffer = ByteBuffer.allocate(4 + framed.size).order(ByteOrder.BIG_ENDIAN)
        buffer.putInt(framed.size)
        buffer.put(framed)
        writeRaw(buffer.array())
    }

    private fun sendExtendedMessage(extendedId: Int, payloadAfterId: ByteArray) {
        if (RustCore.available) {
            writeRaw(
                rustBytes(
                    "peer.extendedMessage",
                    JSONObject()
                        .put("id", extendedId)
                        .put("payload", Base64.getEncoder().encodeToString(payloadAfterId))
                )
            )
            return
        }
        val framed = ByteArray(2 + payloadAfterId.size)
        framed[0] = MSG_EXTENDED.toByte()
        framed[1] = extendedId.toByte()
        System.arraycopy(payloadAfterId, 0, framed, 2, payloadAfterId.size)
        val buffer = ByteBuffer.allocate(4 + framed.size).order(ByteOrder.BIG_ENDIAN)
        buffer.putInt(framed.size)
        buffer.put(framed)
        writeRaw(buffer.array())
    }

    // --- driving downloads / metadata ------------------------------------

    private fun driveMetadataRequest() {
        if (callbacks.metainfo() != null) return
        val utId = remoteUtMetadataId ?: return
        val metadataSize = remoteMetadataSize ?: return
        if (metadataInFlightPiece >= 0) return
        val totalPieces = ((metadataSize + METADATA_PIECE_SIZE - 1) / METADATA_PIECE_SIZE).toInt()
        if (metadataNextPiece >= totalPieces) return
        val pieceIndex = metadataNextPiece
        val request = mapOf<String, Any>(
            "msg_type" to 0L,
            "piece" to pieceIndex.toLong()
        )
        runCatching {
            sendExtendedMessage(utId, Bencode.encode(request))
            metadataInFlightPiece = pieceIndex
            metadataNextPiece++
        }
    }

    private fun driveRequests() {
        val metainfo = callbacks.metainfo() ?: return
        if (peerChokingMe) return
        if (System.nanoTime() - lastSentNanos > KEEP_ALIVE_INTERVAL_NANOS) {
            runCatching { sendKeepAlive() }
        }
        while (outstandingRequests < MAX_OUTSTANDING_REQUESTS) {
            if (currentPiece < 0) {
                val picked = callbacks.pickPiece(havePieces) ?: return
                currentPiece = picked
                callbacks.acquirePiece(picked)
                val pieceSize = metainfo.pieceByteCount(picked).toInt()
                currentBuffer = ByteArray(pieceSize)
                val blocks = (pieceSize + BLOCK_SIZE - 1) / BLOCK_SIZE
                currentBlockReceived = BooleanArray(blocks)
                currentBlockRequested = BooleanArray(blocks)
                currentReceivedBlocks = 0
            }
            val buffer = currentBuffer ?: return
            val received = currentBlockReceived ?: return
            val requested = currentBlockRequested ?: return
            val nextBlock = received.indices.firstOrNull { !requested[it] && !received[it] }
                ?: return
            requested[nextBlock] = true
            val begin = nextBlock * BLOCK_SIZE
            val length = minOf(BLOCK_SIZE, buffer.size - begin)
            val payload = ByteBuffer.allocate(12).order(ByteOrder.BIG_ENDIAN)
                .putInt(currentPiece).putInt(begin).putInt(length).array()
            runCatching {
                sendMessage(MSG_REQUEST, payload)
                outstandingRequests++
                if (!loggedFirstRequest) {
                    loggedFirstRequest = true
                    callbacks.log("peer $remote first request piece=$currentPiece block=$nextBlock len=$length")
                }
            }.onFailure {
                requested[nextBlock] = false
                return
            }
        }
    }

    private fun finishCurrentPieceIfReady() {
        val piece = currentPiece
        val buffer = currentBuffer ?: return
        val received = currentBlockReceived ?: return
        if (currentReceivedBlocks < received.size) return
        // Reset local assembly state before handing off (session may
        // broadcast have-messages re-entering this connection).
        currentPiece = -1
        currentBuffer = null
        currentBlockReceived = null
        currentBlockRequested = null
        currentReceivedBlocks = 0
        outstandingRequests = 0
        callbacks.onPieceData(this, piece, buffer)
    }

    // --- receiving ---------------------------------------------------------

    private data class RawMessage(val id: Int, val payload: ByteArray)

    /**
     * Reads one message. Returns null on poll timeout *before* the length
     * prefix starts (safe point); once a prefix byte is consumed the rest
     * of the frame is read blocking (session teardown closes the socket).
     */
    private fun readMessage(inp: DataInputStream): RawMessage? {
        val firstLengthByte = try {
            inp.read()
        } catch (timeout: SocketTimeoutException) {
            return null
        }
        if (firstLengthByte < 0) throw EOFException("Peer closed connection")
        val lengthBytes = ByteArray(4)
        lengthBytes[0] = firstLengthByte.toByte()
        inp.readFully(lengthBytes, 1, 3)
        val length = ByteBuffer.wrap(lengthBytes).order(ByteOrder.BIG_ENDIAN).int
        if (length == 0) return RawMessage(MSG_KEEP_ALIVE, ByteArray(0))
        require(length in 1..MAX_MESSAGE_SIZE) { "Invalid peer message length: $length" }
        val body = ByteArray(length)
        inp.readFully(body)
        val messageId = body[0].toInt() and 0xFF
        if (length > 1024 && !loggedFirstBlock) {
            callbacks.log("peer $remote frame len=$length id=$messageId")
        }
        return RawMessage(messageId, body.copyOfRange(1, body.size))
    }

    private fun handleMessage(msg: RawMessage) {
        when (msg.id) {
            MSG_CHOKE -> {
                callbacks.log("peer $remote choked us")
                peerChokingMe = true
                // The peer cancels our outstanding block requests when it
                // chokes us; forget them (keep received blocks) so they
                // are re-requested after the next unchoke.
                currentBlockRequested?.fill(false)
                outstandingRequests = 0
            }
            MSG_UNCHOKE -> {
                peerChokingMe = false
                callbacks.log("peer $remote unchoked us")
            }
            MSG_INTERESTED -> runCatching {
                sendMessage(MSG_UNCHOKE, ByteArray(0))
            }
            MSG_NOT_INTERESTED -> Unit
            MSG_HAVE -> {
                if (msg.payload.size >= 4) {
                    val piece = ByteBuffer.wrap(msg.payload).order(ByteOrder.BIG_ENDIAN).int
                    havePieces.add(piece)
                    callbacks.onHave(this, piece)
                }
            }
            MSG_BITFIELD -> {
                havePieces.clear()
                for ((byteIndex, byte) in msg.payload.withIndex()) {
                    val value = byte.toInt() and 0xFF
                    for (bit in 0..7) {
                        if (value and (0x80 shr bit) != 0) {
                            havePieces.add(byteIndex * 8 + bit)
                        }
                    }
                }
                callbacks.onBitfield(this)
                callbacks.log("peer $remote bitfield pieces=${havePieces.size}")
            }
            MSG_REQUEST -> handleRequest(msg.payload)
            MSG_PIECE -> handlePieceBlock(msg.payload)
            MSG_CANCEL -> Unit
            MSG_KEEP_ALIVE -> Unit
            MSG_EXTENDED -> handleExtended(msg.payload)
            else -> Unit // unknown message: ignore (forward-compatible)
        }
    }

    private fun handleRequest(payload: ByteArray) {
        if (payload.size < 12) return
        val buffer = ByteBuffer.wrap(payload).order(ByteOrder.BIG_ENDIAN)
        val index = buffer.int
        val begin = buffer.int
        val length = buffer.int
        if (index < 0 || begin < 0 || length <= 0 || length > MAX_REQUEST_LENGTH) return
        val data = callbacks.readPieceBlock(index, begin, length) ?: return
        if (data.size != length) return
        callbacks.uploadLimiter().acquire(data.size)
        if (closed) return
        val framed = ByteBuffer.allocate(8 + data.size).order(ByteOrder.BIG_ENDIAN)
            .putInt(index).putInt(begin).put(data).array()
        runCatching {
            sendMessage(MSG_PIECE, framed)
            uploadedBytes += data.size.toLong()
        }
    }

    private fun handlePieceBlock(payload: ByteArray) {
        if (payload.size < 8) return
        val header = ByteBuffer.wrap(payload, 0, 8).order(ByteOrder.BIG_ENDIAN)
        val index = header.int
        val begin = header.int
        val data = payload.copyOfRange(8, payload.size)
        if (!loggedFirstBlock) {
            callbacks.log(
                "peer $remote piece msg idx=$index begin=$begin len=${data.size} current=$currentPiece"
            )
        }
        callbacks.downloadLimiter().acquire(data.size)
        downloadedBytes += data.size.toLong()
        if (outstandingRequests > 0) outstandingRequests--
        if (index != currentPiece) return // stale/duplicate block from a previous piece
        val buffer = currentBuffer ?: return
        val received = currentBlockReceived ?: return
        val requested = currentBlockRequested ?: return
        if (begin < 0 || begin + data.size > buffer.size) return
        val blockIndex = begin / BLOCK_SIZE
        if (blockIndex !in received.indices || received[blockIndex]) return
        if (!loggedFirstBlock) {
            loggedFirstBlock = true
            callbacks.log("peer $remote first block piece=$index begin=$begin len=${data.size}")
        }
        System.arraycopy(data, 0, buffer, begin, data.size)
        received[blockIndex] = true
        requested[blockIndex] = true
        currentReceivedBlocks++
        finishCurrentPieceIfReady()
    }

    private fun handleExtended(payload: ByteArray) {
        if (payload.isEmpty()) return
        val extendedId = payload[0].toInt() and 0xFF
        val rest = payload.copyOfRange(1, payload.size)
        if (extendedId == 0) {
            // Extended handshake dict.
            val dict = runCatching { Bencode.parse(rest).asBencodeMap() }.getOrNull() ?: return
            val m = dict.bMap("m")
            remoteUtMetadataId = (m?.get("ut_metadata") as? Number)?.toInt()
            remoteMetadataSize = (dict.get("metadata_size") as? Number)?.toLong()
            remoteMetadataSize?.let { callbacks.onMetadataSize(this, it) }
            return
        }
        // Data message: bencoded header dict followed by raw data.
        val (headerValue, consumed) = runCatching {
            Bencode.parsePrefix(payload, 1)
        }.getOrNull() ?: return
        val header = headerValue.asBencodeMap() ?: return
        val msgType = header.bLong("msg_type")?.toInt() ?: return
        val pieceIndex = header.bLong("piece")?.toInt() ?: return
        if (msgType == 1 && pieceIndex == metadataInFlightPiece) {
            metadataInFlightPiece = -1
            val data = payload.copyOfRange(consumed, payload.size)
            callbacks.onMetadataPiece(this, pieceIndex, data)
        } else if (msgType == 2) {
            // Reject: allow retry of this metadata piece from another peer.
            if (pieceIndex == metadataInFlightPiece) {
                metadataInFlightPiece = -1
                if (metadataNextPiece > pieceIndex) metadataNextPiece = pieceIndex
            }
        }
    }

    companion object {
        const val BLOCK_SIZE = 16 * 1024
        const val MAX_REQUEST_LENGTH = 128 * 1024
        const val MAX_MESSAGE_SIZE = 2 * 1024 * 1024
        const val METADATA_PIECE_SIZE = 16 * 1024
        private const val MAX_OUTSTANDING_REQUESTS = 8
        private const val CONNECT_TIMEOUT_MS = 10_000
        private const val READ_POLL_TIMEOUT_MS = 2_000
        private val KEEP_ALIVE_INTERVAL_NANOS = 90_000_000_000L

        const val MSG_CHOKE = 0
        const val MSG_UNCHOKE = 1
        const val MSG_INTERESTED = 2
        const val MSG_NOT_INTERESTED = 3
        const val MSG_HAVE = 4
        const val MSG_BITFIELD = 5
        const val MSG_REQUEST = 6
        const val MSG_PIECE = 7
        const val MSG_CANCEL = 8
        const val MSG_KEEP_ALIVE = -1
        const val MSG_EXTENDED = 20

        fun generatePeerId(): ByteArray {
            val randomPart = (1..12).map {
                ('0'..'9').plus('A'..'Z').random()
            }.joinToString("")
            return ("-DX0001-" + randomPart).toByteArray(Charsets.US_ASCII)
        }
    }
}
