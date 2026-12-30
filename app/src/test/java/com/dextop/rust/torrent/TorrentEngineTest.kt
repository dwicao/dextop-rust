package com.dextop.rust.torrent

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.DataInputStream
import java.io.File
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class TorrentEngineTest {

    // --- bencode -----------------------------------------------------------

    @Test
    fun bencode_roundTripsNestedValues() {
        val value = mapOf<String, Any>(
            "announce" to "udp://tracker.example.com:6969/announce",
            "info" to mapOf<String, Any>(
                "name" to "hello.txt",
                "piece length" to 16384L,
                "length" to 5L,
                "pieces" to byteArrayOf(1, 2, 3, 4, 5)
            ),
            "list" to listOf(1L, "two", byteArrayOf(9, 9))
        )
        val encoded = Bencode.encode(value)
        val parsed = Bencode.parse(encoded).asBencodeMap()!!
        assertEquals("hello.txt", parsed.bMap("info")!!.bString("name").utf8OrNull())
        assertEquals(16384L, parsed.bMap("info")!!.bLong("piece length"))
        assertArrayEquals(byteArrayOf(1, 2, 3, 4, 5), parsed.bMap("info")!!.bString("pieces"))
        assertEquals(3, parsed.bList("list")!!.size)
    }

    @Test
    fun bencode_parsePrefixLeavesTrailingData() {
        val dictBytes = Bencode.encode(mapOf("msg_type" to 1L, "piece" to 2L))
        val payload = byteArrayOf(7) + dictBytes + byteArrayOf(10, 20, 30, 40)
        val (value, consumed) = Bencode.parsePrefix(payload, 1)
        assertEquals(1L, value.asBencodeMap()!!.bLong("msg_type"))
        assertEquals(payload.size, consumed + 4)
        assertArrayEquals(byteArrayOf(10, 20, 30, 40), payload.copyOfRange(consumed, payload.size))
    }

    // --- magnet --------------------------------------------------------------

    @Test
    fun magnet_parsesHexBase32AndTrackers() {
        val fromHex = MagnetLink.parse(
            "magnet:?xt=urn:btih:da39a3ee5e6b4b0d3255bfef95601890afd80709" +
                "&dn=My%20Torrent&tr=udp%3A%2F%2Ftracker.example.com%3A6969%2Fannounce" +
                "&tr=https%3A%2F%2Ftracker2.example.com%2Fannounce"
        )
        assertEquals("da39a3ee5e6b4b0d3255bfef95601890afd80709", fromHex.infoHashHex)
        assertEquals("My Torrent", fromHex.displayName)
        assertEquals(2, fromHex.trackers.size)

        // Base32 encoding of the same (empty-string SHA1) infohash.
        val fromBase32 = MagnetLink.parse("magnet:?xt=urn:btih:3I42H3S6NNFQ2MSVX7XZKYAYSCX5QBYJ&dn=x")
        assertEquals("da39a3ee5e6b4b0d3255bfef95601890afd80709", fromBase32.infoHashHex)

        val range = MagnetLink.parse("magnet:?xt=urn:btih:AAAQEAYEAUDAOCAJBIFQYDIOB4IBCEQT")
        assertEquals("000102030405060708090a0b0c0d0e0f10111213", range.infoHashHex)
    }

    @Test
    fun magnet_rejectsMissingOrUnsupportedInfohash() {
        assertMagnetInvalid("https://example.com/file.torrent")
        assertMagnetInvalid("magnet:?dn=no-xt")
        assertMagnetInvalid("magnet:?xt=urn:btmh:1220da39a3ee5e6b4b0d3255bfef95601890afd80709")
        assertMagnetInvalid("magnet:?xt=urn:btih:not-valid!!")
    }

    private fun assertMagnetInvalid(uri: String) {
        try {
            MagnetLink.parse(uri)
            fail("Expected magnet parse failure for $uri")
        } catch (expected: IllegalArgumentException) {
            // expected
        }
    }

    // --- metainfo --------------------------------------------------------------

    @Test
    fun metainfo_parsesMultiFileTorrent() {
        val bytes = buildTorrentBytes(
            name = "album",
            files = listOf(
                listOf("disc1", "01.flac") to ByteArray(20_000) { 1 },
                listOf("disc1", "02.flac") to ByteArray(10_000) { 2 },
                listOf("cover.jpg") to ByteArray(5_000) { 3 }
            ),
            pieceLength = 16_384
        )
        val meta = TorrentMetainfo.parse(bytes)
        assertEquals("album", meta.name)
        assertEquals(3, meta.files.size)
        assertEquals(35_000L, meta.totalLength)
        assertEquals(20_000L, meta.files[0].length)
        assertEquals(20_000L, meta.files[1].offset)
        assertEquals(30_000L, meta.files[2].offset)
        assertEquals(3, meta.pieceCount) // ceil(35000/16384)
        assertEquals(16384L, meta.pieceByteCount(0))
        assertEquals(35000L - 2 * 16384L, meta.pieceByteCount(2))
        assertEquals(0..1, meta.filePieceRange(0))
        assertEquals(1..2, meta.filePieceRange(2))
        assertEquals(listOf("udp://tracker.example.com:6969/announce"), meta.trackers)
        // Infohash must be stable and re-encoding must round-trip.
        val reparsed = TorrentMetainfo.parse(meta.encodeMetainfoBytes())
        assertArrayEquals(meta.infoHash, reparsed.infoHash)
        assertEquals(meta.files.map { it.displayPath }, reparsed.files.map { it.displayPath })
    }

    @Test
    fun metainfo_parsesSingleFileTorrent() {
        val bytes = buildTorrentBytes(
            name = "movie.iso",
            files = listOf(listOf("movie.iso") to ByteArray(100) { 7 }),
            pieceLength = 16_384,
            singleFile = true
        )
        val meta = TorrentMetainfo.parse(bytes)
        assertEquals(1, meta.files.size)
        assertEquals(listOf("movie.iso"), meta.files[0].path)
        assertEquals(100L, meta.totalLength)
    }

    @Test
    fun metainfo_rejectsPieceCountMismatch() {
        val badInfo = mapOf<String, Any>(
            "name" to "x.bin",
            "piece length" to 16384L,
            "length" to 100L,
            "pieces" to ByteArray(40) // claims 2 pieces for a 100-byte file
        )
        val bytes = Bencode.encode(mapOf("info" to badInfo))
        try {
            TorrentMetainfo.parse(bytes)
            fail("Expected piece count mismatch failure")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message!!.contains("Piece hash count"))
        }
    }

    @Test
    fun metainfo_sanitizeSegment_rejectsDotSegmentsAndBlank() {
        assertEquals("_", TorrentMetainfo.sanitizeSegment("."))
        assertEquals("_", TorrentMetainfo.sanitizeSegment(".."))
        assertEquals("_", TorrentMetainfo.sanitizeSegment("   "))
        assertTrue(!TorrentMetainfo.sanitizeSegment("a/b\\c").contains('/'))
    }

    @Test
    fun torrentStorage_rejectsEscapingTorrentNameOrFilePath() {
        val dir = Files.createTempDirectory("dextop-storage-escape").toFile()
        try {
            val badMeta = TorrentMetainfo(
                infoHash = ByteArray(20),
                name = "../escape",
                pieceLength = 16_384L,
                pieceHashes = emptyList(),
                files = listOf(TorrentFileEntry(listOf("ok.bin"), 10L, 0L)),
                announce = null,
                announceList = emptyList(),
                infoDict = emptyMap()
            )
            try {
                TorrentStorage(dir, badMeta)
                fail("Expected TorrentStorage to reject escaping torrent name")
            } catch (expected: IllegalArgumentException) {
                // expected
            }

            val badFileMeta = TorrentMetainfo(
                infoHash = ByteArray(20),
                name = "valid_torrent",
                pieceLength = 16_384L,
                pieceHashes = emptyList(),
                files = listOf(TorrentFileEntry(listOf("..", "..", "evil.bin"), 10L, 0L)),
                announce = null,
                announceList = emptyList(),
                infoDict = emptyMap()
            )
            val storage = TorrentStorage(dir, badFileMeta)
            try {
                storage.fileForIndex(0)
                fail("Expected fileForIndex to reject escaping file path")
            } catch (expected: IllegalArgumentException) {
                // expected
            }
        } finally {
            runCatching { dir.deleteRecursively() }
        }
    }

    // --- piece picker ------------------------------------------------------------

    @Test
    fun piecePicker_rarestFirstEndgameAndWantedSet() {
        val picker = PiecePicker(4, booleanArrayOf(true, true, false, false))
        picker.onPeerBitfield(booleanArrayOf(true, true, false, true))
        picker.onPeerBitfield(booleanArrayOf(true, false, true, false))
        // Availability: p0=2, p1=1, p2=1, p3=1 (unwanted)
        assertEquals(2, picker.wantedCount)
        // Peer holding {0,1}: rarest fresh is piece 1.
        assertEquals(1, picker.pick(setOf(0, 1)))
        picker.acquireInFlight(1)
        // Next fresh for same peer: piece 0.
        assertEquals(0, picker.pick(setOf(0, 1)))
        picker.acquireInFlight(0)
        // Endgame: duplicates allowed when nothing fresh remains.
        assertEquals(1, picker.pick(setOf(0, 1)))
        // Completing pieces updates counts; unwanted piece 3 never picked.
        picker.markCompleted(1)
        assertEquals(1, picker.completedWantedCount)
        assertNull(picker.pick(setOf(1, 3)))
        picker.markCompleted(0)
        assertTrue(picker.allWantedComplete())

        // Changing wanted set recounts completion against the new set.
        val picker2 = PiecePicker(3, booleanArrayOf(true, false, false))
        picker2.markCompleted(0)
        picker2.markCompleted(1)
        assertEquals(1, picker2.completedWantedCount)
        picker2.setWantedPieces(booleanArrayOf(true, true, false))
        assertEquals(2, picker2.completedWantedCount)
    }

    // --- tracker wire formats ------------------------------------------------------

    @Test
    fun trackerUdp_packetsEncodeAndDecode() {
        val connect = TrackerClient.buildUdpConnectRequest(0x01020304)
        assertEquals(16, connect.size)
        val connectBuffer = ByteBuffer.wrap(connect).order(ByteOrder.BIG_ENDIAN)
        assertEquals(0x41727101980L, connectBuffer.long)
        assertEquals(0, connectBuffer.int)
        assertEquals(0x01020304, connectBuffer.int)

        val connectResponse = ByteBuffer.allocate(16).order(ByteOrder.BIG_ENDIAN)
            .putInt(0).putInt(0x01020304).putLong(0x1122334455667788L).array()
        assertEquals(
            0x1122334455667788L,
            TrackerClient.parseUdpConnectResponse(connectResponse, 0x01020304)
        )

        val infoHash = ByteArray(20) { it.toByte() }
        val peerId = ByteArray(20) { 65 }
        val announce = TrackerClient.buildUdpAnnounceRequest(
            connectionId = 42L,
            transactionId = 7,
            infoHash = infoHash,
            peerId = peerId,
            downloaded = 1000L,
            left = 2000L,
            uploaded = 3000L,
            event = 2,
            ip = 0,
            key = 99,
            listenPort = 6881
        )
        assertEquals(98, announce.size)
        val buf = ByteBuffer.wrap(announce).order(ByteOrder.BIG_ENDIAN)
        assertEquals(42L, buf.long)
        assertEquals(1, buf.int)
        assertEquals(7, buf.int)
        val ih = ByteArray(20); buf.get(ih); assertArrayEquals(infoHash, ih)
        val pid = ByteArray(20); buf.get(pid); assertArrayEquals(peerId, pid)
        assertEquals(1000L, buf.long)
        assertEquals(2000L, buf.long)
        assertEquals(3000L, buf.long)
        assertEquals(2, buf.int)
        assertEquals(0, buf.int)
        assertEquals(99, buf.int)
        assertEquals(-1, buf.int)
        assertEquals(6881, buf.short.toInt() and 0xFFFF)

        // Announce response with two compact peers.
        val peerBytes = byteArrayOf(127, 0, 0, 1, 0x1A, 0xE1.toByte(), 10, 0, 0, 2, 0x00, 0x50)
        val response = ByteBuffer.allocate(20 + peerBytes.size).order(ByteOrder.BIG_ENDIAN)
            .putInt(1).putInt(7).putInt(1800).putInt(3).putInt(4).put(peerBytes).array()
        val result = TrackerClient.parseUdpAnnounceResponse(response, 7)
        assertEquals(1800, result.intervalSec)
        assertEquals(2, result.peers.size)
        assertEquals("127.0.0.1", result.peers[0].address.hostAddress)
        assertEquals(6881, result.peers[0].port)
        assertEquals("10.0.0.2", result.peers[1].address.hostAddress)
        assertEquals(80, result.peers[1].port)
    }

    // --- loopback fake-peer download ------------------------------------------------

    @Test
    fun session_downloadsPiecesFromLoopbackPeerAndVerifies() {
        val globalData = ByteArray(50_000) { ((it * 31) % 251).toByte() }
        val torrentBytes = buildTorrentBytes(
            name = "data.bin",
            files = listOf(listOf("data.bin") to globalData),
            pieceLength = 16_384,
            singleFile = true,
            announce = "udp://127.0.0.1:1/announce"
        )
        val metainfo = TorrentMetainfo.parse(torrentBytes)
        val dir = Files.createTempDirectory("dextop-torrent-test").toFile()
        val dataRoot = File(dir, "session")
        val completedLatch = CountDownLatch(1)
        val listener = object : TorrentSession.Listener {
            override fun onSessionChanged(session: TorrentSession) = Unit
            override fun onMetadataReady(session: TorrentSession) = Unit
            override fun onCompleted(session: TorrentSession) {
                completedLatch.countDown()
            }
        }
        val sessionLogs = java.util.Collections.synchronizedList(mutableListOf<String>())
        val session = TorrentSession(
            infoHash = metainfo.infoHash,
            magnetUri = null,
            initialMetainfo = metainfo,
            dataRoot = dataRoot,
            initialWantedFiles = setOf(0),
            initialFilesConfirmed = true,
            seedAfterComplete = false,
            listener = listener,
            log = { sessionLogs.add(it) }
        )
        val fakePeer = FakePeer(metainfo, globalData)
        try {
            session.start()
            session.addPeerEndpoint(InetSocketAddress("127.0.0.1", fakePeer.port))
            val deadlineNs = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
            var completed = false
            while (!completed && System.nanoTime() < deadlineNs) {
                session.pollRefresh()
                completed = completedLatch.await(100, TimeUnit.MILLISECONDS)
            }
            System.err.println(
                "loopback-diag state=${session.state} err=${session.errorMessage} " +
                    "peers=${session.snapshot().peerCount} " +
                    "downloaded=${session.snapshot().downloadedBytes} " +
                    "fakeFailure=${fakePeer.failure} fakeEvents=${fakePeer.events} " +
                    "logs=${sessionLogs.takeLast(30)}"
            )
            assertTrue(
                "session did not complete in time (state=${session.state} " +
                    "err=${session.errorMessage} peers=${session.snapshot().peerCount} " +
                    "downloaded=${session.snapshot().downloadedBytes} " +
                    "fakeFailure=${fakePeer.failure} logs=${sessionLogs.takeLast(20)})",
                completed
            )
            val downloadedFile = File(File(dataRoot, "data.bin"), "data.bin")
            assertTrue("downloaded file missing: $downloadedFile", downloadedFile.exists())
            assertArrayEquals(globalData, downloadedFile.readBytes())
            assertEquals(TorrentState.COMPLETED, session.state)
            assertEquals(globalData.size.toLong(), session.snapshot().downloadedBytes)
        } finally {
            runCatching { session.dispose() }
            fakePeer.close()
            runCatching { dir.deleteRecursively() }
        }
    }

    // --- helpers ----------------------------------------------------------------------

    private fun buildTorrentBytes(
        name: String,
        files: List<Pair<List<String>, ByteArray>>,
        pieceLength: Int,
        singleFile: Boolean = false,
        announce: String = "udp://tracker.example.com:6969/announce"
    ): ByteArray {
        val global = ByteArrayOutputStreamConcat(files.map { it.second })
        val pieceHashes = ByteArrayOutputStreamConcat(
            global.toList().chunked(pieceLength).map { chunk ->
                sha1(chunk.toByteArray())
            }
        )
        val info = mutableMapOf<String, Any>(
            "name" to name.toByteArray(Charsets.UTF_8),
            "piece length" to pieceLength.toLong(),
            "pieces" to pieceHashes
        )
        if (singleFile) {
            info["length"] = files.single().second.size.toLong()
        } else {
            info["files"] = files.map { (path, data) ->
                mapOf<String, Any>(
                    "length" to data.size.toLong(),
                    "path" to path.map { it.toByteArray(Charsets.UTF_8) }
                )
            }
        }
        return Bencode.encode(
            mapOf<String, Any>(
                "announce" to announce.toByteArray(Charsets.UTF_8),
                "info" to info
            )
        )
    }

    private fun ByteArrayOutputStreamConcat(parts: List<ByteArray>): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        parts.forEach { out.write(it) }
        return out.toByteArray()
    }

    /** Minimal BitTorrent peer serving [globalData] over a loopback socket. */
    private class FakePeer(
        private val metainfo: TorrentMetainfo,
        private val globalData: ByteArray
    ) {
        private val server = ServerSocket(0)
        val port: Int = server.localPort
        @Volatile private var closed = false
        @Volatile var failure: String? = null
        val events = java.util.Collections.synchronizedList(mutableListOf<String>())
        private val thread: Thread

        init {
            thread = Thread({
                runCatching { serve() }.onFailure { err ->
                    if (!closed) failure = "${err.javaClass.simpleName}: ${err.message}"
                }
            }, "fake-peer").apply {
                isDaemon = true
                start()
            }
        }

        private fun serve() {
            val socket = server.accept()
            socket.use { client ->
                client.tcpNoDelay = true
                val input = DataInputStream(client.getInputStream())
                val output = client.getOutputStream()
                // Read client handshake (68 bytes).
                val theirHandshake = ByteArray(68)
                input.readFully(theirHandshake)
                events.add("handshake-read len=${theirHandshake[0].toInt()}")
                // Send our handshake (no extension bit: client skips BEP10 here).
                val handshake = ByteArray(68)
                handshake[0] = 19
                val proto = "BitTorrent protocol".toByteArray(Charsets.US_ASCII)
                System.arraycopy(proto, 0, handshake, 1, proto.size)
                System.arraycopy(metainfo.infoHash, 0, handshake, 28, 20)
                val fakePeerId = "-FP0001-fakepeer0001".toByteArray(Charsets.US_ASCII)
                System.arraycopy(fakePeerId, 0, handshake, 48, 20)
                output.write(handshake)
                output.flush()
                // Bitfield: all pieces.
                val bitfieldBytes = ByteArray((metainfo.pieceCount + 7) / 8)
                for (piece in 0 until metainfo.pieceCount) {
                    bitfieldBytes[piece / 8] =
                        (bitfieldBytes[piece / 8].toInt() or (0x80 shr (piece % 8))).toByte()
                }
                writeMessage(output, 5, bitfieldBytes)
                writeMessage(output, 1, ByteArray(0)) // unchoke
                events.add("handshake+bitfield+unchoke sent")
                // Serve requests until the client disconnects.
                while (!closed) {
                    val length = try {
                        input.readInt()
                    } catch (e: java.io.EOFException) {
                        break
                    }
                    if (length == 0) continue
                    val body = ByteArray(length)
                    input.readFully(body)
                    val id = body[0].toInt() and 0xFF
                    val payload = body.copyOfRange(1, body.size)
                    events.add("msg id=$id len=$length")
                    when (id) {
                        2 -> writeMessage(output, 1, ByteArray(0)) // interested -> unchoke
                        6 -> {
                            val buffer = ByteBuffer.wrap(payload).order(ByteOrder.BIG_ENDIAN)
                            val index = buffer.int
                            val begin = buffer.int
                            val len = buffer.int
                            val offset = index.toLong() * metainfo.pieceLength + begin
                            val data = globalData.copyOfRange(
                                offset.toInt(),
                                minOf(globalData.size, offset.toInt() + len)
                            )
                            val framed = ByteBuffer.allocate(8 + data.size)
                                .order(ByteOrder.BIG_ENDIAN)
                                .putInt(index).putInt(begin).put(data).array()
                            writeMessage(output, 7, framed)
                            events.add("piece sent idx=$index begin=$begin len=${data.size}")
                        }
                        else -> Unit
                    }
                }
            }
        }

        private fun writeMessage(output: java.io.OutputStream, id: Int, payload: ByteArray) {
            val buffer = ByteBuffer.allocate(5 + payload.size).order(ByteOrder.BIG_ENDIAN)
            buffer.putInt(1 + payload.size)
            buffer.put(id.toByte())
            buffer.put(payload)
            synchronized(output) {
                output.write(buffer.array())
                output.flush()
            }
        }

        fun close() {
            closed = true
            runCatching { server.close() }
            runCatching { thread.interrupt() }
        }
    }
}
