package com.dextop.rust.tabs

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import android.util.LruCache
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URI
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import com.dextop.rust.profiles.ProxyConfig
import kotlin.math.roundToInt

/**
 * Fetches, decodes (including PNG-in-ICO), and caches website favicons in memory per host/icon URL.
 */
object FaviconLoader {

    private const val MAX_CACHED_ICONS = 96
    private const val TARGET_ICON_PX = 64
    private const val MAX_ICON_BYTES = 512 * 1024
    private const val TIMEOUT_MS = 5_000
    private const val FAILED_TTL_MS = 30 * 60 * 1000L
    private const val DISK_CACHE_DIR = "favicons"
    private val PNG_MAGIC = byteArrayOf(
        0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A
    )
    // Full 12-byte PNG IEND chunk: length(0) + "IEND" + CRC32(AE 42 60 82)
    private val PNG_IEND_CHUNK = byteArrayOf(
        0x00, 0x00, 0x00, 0x00,
        0x49, 0x45, 0x4E, 0x44,
        0xAE.toByte(), 0x42, 0x60, 0x82.toByte()
    )

    private val bitmapCache = object : LruCache<String, Bitmap>(MAX_CACHED_ICONS) {}
    private val failedUrlTimestamps = ConcurrentHashMap<String, Long>()
    private val inFlightFetches = ConcurrentHashMap<String, CompletableDeferred<Bitmap?>>()

    @Volatile
    var cacheDirProvider: (() -> java.io.File?)? = null

    /**
     * Provides the active profile's proxy config and local loopback bridge port so favicon fetches
     * never leak the real IP address when a profile proxy is active.
     */
    @Volatile
    var localProxyProvider: (() -> Pair<ProxyConfig, Int>)? = null

    fun normalizeOriginKey(rawUrl: String?): String? {
        if (rawUrl.isNullOrBlank()) return null
        return runCatching {
            val uri = URI(rawUrl)
            val scheme = uri.scheme?.lowercase() ?: return null
            if (scheme != "http" && scheme != "https") return null
            val host = uri.host?.lowercase() ?: return null
            val port = if (uri.port > 0) ":${uri.port}" else ""
            "$scheme://$host$port"
        }.getOrNull()
    }

    fun hostOf(rawUrl: String?): String? {
        if (rawUrl.isNullOrBlank()) return null
        return runCatching { URI(rawUrl).host?.lowercase() }.getOrNull()
    }

    fun getCachedForPage(pageUrl: String?, isPrivate: Boolean = false): Bitmap? {
        if (isPrivate) return null
        val origin = normalizeOriginKey(pageUrl) ?: return null
        return bitmapCache.get(origin)
    }

    fun clearMemoryCache() {
        bitmapCache.evictAll()
        failedUrlTimestamps.clear()
    }

    private fun readDiskCache(originKey: String): Bitmap? {
        val f = diskCacheFile(originKey) ?: return null
        if (!f.exists()) return null
        return runCatching { BitmapFactory.decodeFile(f.absolutePath) }.getOrNull()
    }

    private fun writeDiskCache(originKey: String, bmp: Bitmap, isPrivate: Boolean) {
        if (isPrivate) return
        val f = diskCacheFile(originKey) ?: return
        runCatching { FileOutputStream(f).use { out -> bmp.compress(Bitmap.CompressFormat.PNG, 100, out) } }
    }

    private fun diskCacheFile(originKey: String): java.io.File? {
        val dir = cacheDirProvider?.invoke() ?: return null
        val cacheDir = java.io.File(dir, DISK_CACHE_DIR)
        if (!cacheDir.exists()) cacheDir.mkdirs()
        return java.io.File(cacheDir, "${originKey.hashCode()}.png")
    }

    suspend fun loadFavicon(
        pageUrl: String?,
        iconHintUrl: String?,
        isPrivate: Boolean,
        allowThirdPartyFallback: Boolean = false
    ): Bitmap? = withContext(Dispatchers.IO) {
        val originKey = normalizeOriginKey(pageUrl) ?: return@withContext null
        val host = hostOf(pageUrl)

        if (!iconHintUrl.isNullOrBlank()) {
            if (!isPrivate) {
                bitmapCache.get(iconHintUrl)?.let { cached ->
                    bitmapCache.put(originKey, cached)
                    return@withContext cached
                }
            }
            val fromHint = decodeIconFromUrlDedup(iconHintUrl, isPrivate)
            if (fromHint != null) {
                if (!isPrivate) {
                    bitmapCache.put(iconHintUrl, fromHint)
                    bitmapCache.put(originKey, fromHint)
                    writeDiskCache(originKey, fromHint, false)
                }
                return@withContext fromHint
            }
        }

        if (!isPrivate) {
            bitmapCache.get(originKey)?.let { return@withContext it }
            readDiskCache(originKey)?.let { cached ->
                bitmapCache.put(originKey, cached)
                return@withContext cached
            }
        }

        val defaultIcoUrl = "$originKey/favicon.ico"
        val directIco = decodeIconFromUrlDedup(defaultIcoUrl, isPrivate)
        if (directIco != null) {
            if (!isPrivate) {
                bitmapCache.put(originKey, directIco)
                writeDiskCache(originKey, directIco, false)
            }
            return@withContext directIco
        }

        val proxyPair = localProxyProvider?.invoke()
        val isProxied = proxyPair?.first?.isEnabled == true
        if (!isPrivate && !isProxied && allowThirdPartyFallback && !host.isNullOrBlank()) {
            val fallbackCandidates = listOf(
                "https://icons.duckduckgo.com/ip3/$host.ico",
                "https://www.google.com/s2/favicons?domain=$host&sz=64"
            )
            for (candidate in fallbackCandidates) {
                val bmp = decodeIconFromUrlDedup(candidate, isPrivate = false)
                if (bmp != null) {
                    bitmapCache.put(originKey, bmp)
                    writeDiskCache(originKey, bmp, false)
                    return@withContext bmp
                }
            }
        }
        null
    }

    private suspend fun decodeIconFromUrlDedup(rawUrl: String, isPrivate: Boolean): Bitmap? {
        if (!isPrivate) {
            val failedAt = failedUrlTimestamps[rawUrl]
            if (failedAt != null && (System.currentTimeMillis() - failedAt) < FAILED_TTL_MS) {
                return null
            }
        }
        val inflightKey = if (isPrivate) "priv:$rawUrl" else rawUrl
        inFlightFetches[inflightKey]?.let { existing ->
            return runCatching { existing.await() }.getOrNull()
        }
        val deferred = CompletableDeferred<Bitmap?>()
        val prev = inFlightFetches.putIfAbsent(inflightKey, deferred)
        if (prev != null) {
            return runCatching { prev.await() }.getOrNull()
        }
        return try {
            val bmp = decodeIconFromUrl(rawUrl)
            if (bmp == null && !isPrivate) {
                failedUrlTimestamps[rawUrl] = System.currentTimeMillis()
                if (failedUrlTimestamps.size > 256) {
                    failedUrlTimestamps.clear()
                }
            }
            deferred.complete(bmp)
            bmp
        } catch (err: Throwable) {
            deferred.complete(null)
            null
        } finally {
            inFlightFetches.remove(inflightKey, deferred)
        }
    }

    private fun decodeIconFromUrl(rawUrl: String): Bitmap? {
        if (rawUrl.startsWith("data:image/", ignoreCase = true)) {
            if (rawUrl.contains("svg", ignoreCase = true)) return null
            val b64 = rawUrl.substringAfter("base64,", "")
            if (b64.isBlank()) return null
            val bytes = runCatching { Base64.decode(b64, Base64.DEFAULT) }.getOrNull() ?: return null
            return decodeIconBytes(bytes)
        }
        if (!rawUrl.startsWith("http://", ignoreCase = true) &&
            !rawUrl.startsWith("https://", ignoreCase = true)
        ) {
            return null
        }
        if (rawUrl.substringBefore('?').endsWith(".svg", ignoreCase = true)) {
            return null
        }

        var conn: HttpURLConnection? = null
        return try {
            val proxyPair = localProxyProvider?.invoke()
            val activeProxy = proxyPair?.first
            val localPort = proxyPair?.second ?: 0
            val urlObj = URL(rawUrl)
            val rawConn = if (activeProxy?.isEnabled == true) {
                if (localPort !in 1..65535) return null // Fail-closed: never leak real IP
                val jProxyType = if (activeProxy.type.isSocks) Proxy.Type.SOCKS else Proxy.Type.HTTP
                val jProxy = Proxy(jProxyType, InetSocketAddress("127.0.0.1", localPort))
                urlObj.openConnection(jProxy)
            } else {
                urlObj.openConnection()
            }
            conn = (rawConn as HttpURLConnection).apply {
                instanceFollowRedirects = true
                connectTimeout = TIMEOUT_MS
                readTimeout = TIMEOUT_MS
                setRequestProperty(
                    "User-Agent",
                    "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:${com.dextop.rust.BuildConfig.FIREFOX_VERSION}) Gecko/20100101 Firefox/${com.dextop.rust.BuildConfig.FIREFOX_VERSION}"
                )
            }
            if (conn.responseCode !in 200..299) return null
            val ct = conn.contentType.orEmpty()
            if (ct.contains("svg", ignoreCase = true) || ct.contains("html", ignoreCase = true)) {
                return null
            }
            val bytes = conn.inputStream.use { input ->
                val raw = ByteArray(minOf(conn.contentLength.takeIf { it > 0 } ?: MAX_ICON_BYTES, MAX_ICON_BYTES))
                var total = 0
                while (total < raw.size) {
                    val read = input.read(raw, total, raw.size - total)
                    if (read <= 0) break
                    total += read
                }
                raw.copyOf(total)
            }
            decodeIconBytes(bytes)
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { conn?.disconnect() }
        }
    }

    fun decodeIconBytes(bytes: ByteArray): Bitmap? {
        if (bytes.isEmpty()) return null
        val direct = decodeSampled(bytes, 0, bytes.size)
        val decoded = direct ?: decodeEmbeddedPngFromIco(bytes) ?: return null
        return scaleDownIfNeeded(decoded)
    }

    /**
     * Bounds-first decode with power-of-two sampling toward [TARGET_ICON_PX], so a
     * large compressed icon never transiently expands to a multi-MB full-size bitmap
     * before [scaleDownIfNeeded] shrinks it. Formats the bounds pass cannot parse
     * fall back to the previous unsampled decode.
     */
    private fun decodeSampled(bytes: ByteArray, offset: Int, length: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        runCatching { BitmapFactory.decodeByteArray(bytes, offset, length, bounds) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
            return runCatching { BitmapFactory.decodeByteArray(bytes, offset, length) }.getOrNull()
        }
        var sampleSize = 1
        while (bounds.outWidth / (sampleSize * 2) >= TARGET_ICON_PX &&
            bounds.outHeight / (sampleSize * 2) >= TARGET_ICON_PX
        ) {
            sampleSize *= 2
        }
        if (sampleSize == 1) {
            return runCatching { BitmapFactory.decodeByteArray(bytes, offset, length) }.getOrNull()
        }
        val opts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
        return runCatching { BitmapFactory.decodeByteArray(bytes, offset, length, opts) }.getOrNull()
    }

    private fun decodeEmbeddedPngFromIco(bytes: ByteArray): Bitmap? {
        // First parse ICO directory entries cleanly (header 6B + N * 16B entries)
        if (bytes.size >= 22 && bytes[0] == 0.toByte() && bytes[1] == 0.toByte() &&
            (bytes[2] == 1.toByte() || bytes[2] == 2.toByte()) && bytes[3] == 0.toByte()
        ) {
            val count = ((bytes[5].toInt() and 0xFF) shl 8) or (bytes[4].toInt() and 0xFF)
            if (count in 1..64 && bytes.size >= 6 + count * 16) {
                var bestOffset = -1
                var bestSize = -1
                for (i in 0 until count) {
                    val base = 6 + i * 16
                    val size = (bytes[base + 8].toInt() and 0xFF) or
                        ((bytes[base + 9].toInt() and 0xFF) shl 8) or
                        ((bytes[base + 10].toInt() and 0xFF) shl 16) or
                        ((bytes[base + 11].toInt() and 0xFF) shl 24)
                    val offset = (bytes[base + 12].toInt() and 0xFF) or
                        ((bytes[base + 13].toInt() and 0xFF) shl 8) or
                        ((bytes[base + 14].toInt() and 0xFF) shl 16) or
                        ((bytes[base + 15].toInt() and 0xFF) shl 24)
                    if (offset >= 0 && size > PNG_MAGIC.size && offset.toLong() + size.toLong() <= bytes.size) {
                        var matchesPng = true
                        for (j in PNG_MAGIC.indices) {
                            if (bytes[offset + j] != PNG_MAGIC[j]) {
                                matchesPng = false
                                break
                            }
                        }
                        if (matchesPng && size > bestSize) {
                            bestSize = size
                            bestOffset = offset
                        }
                    }
                }
                if (bestOffset >= 0 && bestSize > 0) {
                    val bmp = decodeSampled(bytes, bestOffset, bestSize)
                    if (bmp != null) return bmp
                }
            }
        }

        val start = indexOfSequence(bytes, PNG_MAGIC, 0)
        if (start < 0) return null
        val iendPos = indexOfSequence(bytes, PNG_IEND_CHUNK, start + PNG_MAGIC.size)
        val end = if (iendPos > start && iendPos + PNG_IEND_CHUNK.size <= bytes.size) {
            iendPos + PNG_IEND_CHUNK.size
        } else {
            bytes.size
        }
        return decodeSampled(bytes, start, end - start)
    }

    private fun indexOfSequence(haystack: ByteArray, needle: ByteArray, fromIndex: Int): Int {
        if (needle.isEmpty() || haystack.size - fromIndex < needle.size) return -1
        outer@ for (i in fromIndex..haystack.size - needle.size) {
            for (j in needle.indices) {
                if (haystack[i + j] != needle[j]) continue@outer
            }
            return i
        }
        return -1
    }

    private fun scaleDownIfNeeded(bmp: Bitmap): Bitmap {
        if (bmp.width <= TARGET_ICON_PX && bmp.height <= TARGET_ICON_PX) return bmp
        val ratio = minOf(
            TARGET_ICON_PX.toFloat() / bmp.width.coerceAtLeast(1),
            TARGET_ICON_PX.toFloat() / bmp.height.coerceAtLeast(1)
        )
        val outW = (bmp.width * ratio).roundToInt().coerceIn(1, TARGET_ICON_PX)
        val outH = (bmp.height * ratio).roundToInt().coerceIn(1, TARGET_ICON_PX)
        return runCatching {
            val scaled = Bitmap.createScaledBitmap(bmp, outW, outH, true)
            if (scaled !== bmp) {
                bmp.recycle()
            }
            scaled
        }.getOrDefault(bmp)
    }
}
