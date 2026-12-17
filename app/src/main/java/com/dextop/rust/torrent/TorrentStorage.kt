package com.dextop.rust.torrent

import android.util.Base64
import com.dextop.rust.RustCore
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.security.MessageDigest

/**
 * On-disk layout for one torrent: `<root>/<torrent name>/<file path...>`.
 * Pieces are written positionally across file boundaries; all files
 * (including currently-unwanted ones, needed for shared pieces) are
 * preallocated sparsely and unwanted files are pruned at completion.
 */
class TorrentStorage(
    val rootDir: File,
    val metainfo: TorrentMetainfo
) {
    val torrentDir: File = File(rootDir, metainfo.name).apply { mkdirs() }

    private val fileHandles = HashMap<Int, RandomAccessFile>()
    private val ioLock = Any()

    fun fileForIndex(index: Int): File {
        val entry = metainfo.files[index]
        return File(torrentDir, entry.path.joinToString(File.separator))
    }

    fun allFiles(): List<File> = metainfo.files.indices.map { fileForIndex(it) }

    /** Creates directories and preallocates every file (existing data preserved). */
    fun ensureFiles() {
        synchronized(ioLock) {
            for ((index, entry) in metainfo.files.withIndex()) {
                val file = fileForIndex(index)
                file.parentFile?.mkdirs()
                if (!file.exists()) {
                    file.createNewFile()
                    if (entry.length > 0L) {
                        RandomAccessFile(file, "rw").use { it.setLength(entry.length) }
                    }
                } else if (file.length() < entry.length) {
                    RandomAccessFile(file, "rw").use { it.setLength(entry.length) }
                }
            }
        }
    }

    private fun handleFor(index: Int): RandomAccessFile {
        return fileHandles.getOrPut(index) {
            val file = fileForIndex(index)
            file.parentFile?.mkdirs()
            RandomAccessFile(file, "rw")
        }
    }

    /** Writes a full verified piece across whichever files it overlaps. */
    fun writePiece(pieceIndex: Int, data: ByteArray) {
        val pieceStart = pieceIndex.toLong() * metainfo.pieceLength
        val expected = metainfo.pieceByteCount(pieceIndex).toInt()
        require(data.size == expected) {
            "Piece $pieceIndex size mismatch: ${data.size} != $expected"
        }
        synchronized(ioLock) {
            var written = 0L
            for ((index, entry) in metainfo.files.withIndex()) {
                val fileStart = entry.offset
                val fileEnd = entry.offset + entry.length // exclusive
                val overlapStart = maxOf(pieceStart, fileStart)
                val overlapEnd = minOf(pieceStart + data.size.toLong(), fileEnd)
                if (overlapEnd <= overlapStart) continue
                val srcOffset = (overlapStart - pieceStart).toInt()
                val length = (overlapEnd - overlapStart).toInt()
                val handle = handleFor(index)
                handle.seek(overlapStart - fileStart)
                handle.write(data, srcOffset, length)
                written += length
            }
            check(written == data.size.toLong()) { "Piece write covered $written bytes" }
            // Flush channel to disk on piece boundaries: torrent data must
            // survive process death for resume verification to trust it.
            for (handle in fileHandles.values) {
                runCatching { handle.channel.force(false) }
            }
        }
    }

    /** Reads a byte range starting at torrent-global [offset] (upload/seeding + verify). */
    fun readRange(offset: Long, length: Int): ByteArray {
        val out = ByteArray(length)
        synchronized(ioLock) {
            var copied = 0
            for ((index, entry) in metainfo.files.withIndex()) {
                if (copied >= length) break
                val fileStart = entry.offset
                val fileEnd = entry.offset + entry.length
                val overlapStart = maxOf(offset, fileStart)
                val overlapEnd = minOf(offset + length.toLong(), fileEnd)
                if (overlapEnd <= overlapStart) continue
                val filePos = overlapStart - fileStart
                val count = (overlapEnd - overlapStart).toInt()
                val handle = handleFor(index)
                // Files may not exist yet for unwanteds on a fresh storage;
                // handleFor created them empty via RandomAccessFile, and
                // ensureFiles() normally preallocated sizes.
                handle.seek(filePos)
                var read = 0
                while (read < count) {
                    val n = handle.read(out, copied + read, count - read)
                    if (n < 0) break
                    read += n
                }
                copied += read
            }
            if (copied < length) {
                throw IOException("Short read at torrent offset $offset ($copied/$length)")
            }
        }
        return out
    }

    fun readPiece(pieceIndex: Int): ByteArray {
        val start = pieceIndex.toLong() * metainfo.pieceLength
        return readRange(start, metainfo.pieceByteCount(pieceIndex).toInt())
    }

    fun verifyPiece(pieceIndex: Int, data: ByteArray): Boolean {
        if (RustCore.available) {
            val hashes = JSONArray().apply {
                metainfo.pieceHashes.forEach { put(Base64.encodeToString(it, Base64.NO_WRAP)) }
            }
            val args = JSONObject().apply {
                put("hashes", hashes)
                put("index", pieceIndex)
                put("data", Base64.encodeToString(data, Base64.NO_WRAP))
            }
            val result = RustCore.callOrNull("torrent.verifyPiece", args)
            if (result != null) return result.optBoolean("result")
        }
        return false
    }

    fun verifyPieceOnDisk(pieceIndex: Int): Boolean = runCatching {
        verifyPiece(pieceIndex, readPiece(pieceIndex))
    }.getOrDefault(false)

    /** Deletes files that are not in [wantedFiles] (called once, at completion). */
    fun pruneUnwanted(wantedFiles: Set<Int>) {
        synchronized(ioLock) {
            for ((index, _) in metainfo.files.withIndex()) {
                if (index !in wantedFiles) {
                    runCatching { fileForIndex(index).delete() }
                }
            }
            pruneEmptyDirs(torrentDir)
        }
    }

    private fun pruneEmptyDirs(dir: File) {
        val children = dir.listFiles() ?: return
        for (child in children) {
            if (child.isDirectory) pruneEmptyDirs(child)
        }
        if (dir != torrentDir) {
            runCatching { dir.delete() } // only succeeds when empty
        }
    }

    fun close() {
        synchronized(ioLock) {
            for (handle in fileHandles.values) {
                runCatching { handle.close() }
            }
            fileHandles.clear()
        }
    }

    companion object {
        /** Reads a capped stream fully (torrent metainfo persistence / picker parse). */
        fun readAllCapped(input: java.io.InputStream, capBytes: Int): ByteArray {
            val out = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(64 * 1024)
            var total = 0
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                total += n
                require(total <= capBytes) { "File too large for a torrent metainfo" }
                out.write(buffer, 0, n)
            }
            return out.toByteArray()
        }
    }
}
