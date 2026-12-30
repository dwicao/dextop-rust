package com.dextop.rust.torrent

import java.io.File

/**
 * Path facade for one torrent's on-disk layout:
 * `<root>/<torrent name>/<file path...>`.
 *
 * Piece IO itself lives in Rust (`torrent_session::FileStorage`); this
 * class only resolves paths so the manager can copy completed files into
 * public Downloads. [close] is a no-op kept for API compatibility.
 */
class TorrentStorage(
    val rootDir: File,
    val metainfo: TorrentMetainfo
) {
    val torrentDir: File = File(rootDir, metainfo.name).also { candidate ->
        val rootPath = rootDir.canonicalPath
        val candPath = candidate.canonicalPath
        require(candPath == rootPath || candPath.startsWith(rootPath + File.separator)) {
            "Torrent directory escapes root"
        }
        candidate.mkdirs()
    }

    fun fileForIndex(index: Int): File {
        val entry = metainfo.files[index]
        val candidate = File(torrentDir, entry.path.joinToString(File.separator))
        val dirPath = torrentDir.canonicalPath
        val candPath = candidate.canonicalPath
        require(candPath == dirPath || candPath.startsWith(dirPath + File.separator)) {
            "Torrent file path escapes torrent directory"
        }
        return candidate
    }

    fun allFiles(): List<File> = metainfo.files.indices.map { fileForIndex(it) }

    fun close() = Unit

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
