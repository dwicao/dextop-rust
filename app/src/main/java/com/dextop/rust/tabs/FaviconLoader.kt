package com.dextop.rust.tabs

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import android.util.LruCache
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.FileOutputStream
import java.util.concurrent.ConcurrentHashMap
import com.dextop.rust.RustCore
import com.dextop.rust.profiles.ProxyConfig
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.roundToInt

/**
 * Fetches, decodes (including PNG-in-ICO), and caches website favicons in memory per host/icon URL.
 */
object FaviconLoader {

    private const val MAX_CACHED_ICONS = 96
    private const val TARGET_ICON_PX = 64
    private const val MAX_ICON_BYTES = 512 * 1024
    internal const val MAX_DATA_BASE64_LENGTH = (MAX_ICON_BYTES * 4) / 3 + 4
    private const val TIMEOUT_MS = 5_000
    private const val FAILED_TTL_MS = 30 * 60 * 1000L
    private const val DISK_CACHE_DIR = "favicons"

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
        if (rawUrl.isNullOrBlank() || !RustCore.available) return null
        return RustCore.nativeFaviconOriginKey(rawUrl)
    }

    fun hostOf(rawUrl: String?): String? {
        if (rawUrl.isNullOrBlank() || !RustCore.available) return null
        return RustCore.nativeFaviconHostOf(rawUrl)
    }

    internal fun sanitizeCacheSegment(contextId: String): String {
        val cleaned = contextId.trim().replace(Regex("[^a-zA-Z0-9._-]"), "_")
        return if (cleaned.isEmpty() || cleaned == "." || cleaned == "..") "default" else cleaned.take(64)
    }

    internal fun buildProxyKey(proxy: ProxyConfig?): String {
        if (proxy == null || !proxy.isEnabled) return "direct"
        return "${proxy.type.name}:${proxy.host}:${proxy.port}:${proxy.username}"
    }

    internal fun buildMemoryCacheKey(contextId: String, key: String): String =
        "${sanitizeCacheSegment(contextId)}::$key"

    internal fun buildInFlightKey(
        isPrivate: Boolean,
        contextId: String,
        proxyKey: String,
        rawUrl: String
    ): String = if (isPrivate) {
        "priv:${sanitizeCacheSegment(contextId)}|$proxyKey|$rawUrl"
    } else {
        "norm:${sanitizeCacheSegment(contextId)}|$proxyKey|$rawUrl"
    }

    internal fun isDataUriWithinSizeCap(rawUrl: String): Boolean {
        if (!rawUrl.startsWith("data:image/", ignoreCase = true)) return false
        val b64 = rawUrl.substringAfter("base64,", "")
        return b64.isNotBlank() && b64.length <= MAX_DATA_BASE64_LENGTH
    }

    internal fun isSvgIconUrl(rawUrl: String): Boolean =
        rawUrl.substringBefore('#').substringBefore('?').endsWith(".svg", ignoreCase = true)

    fun getCachedForPage(
        pageUrl: String?,
        isPrivate: Boolean = false,
        contextId: String = "default"
    ): Bitmap? {
        if (isPrivate) return null
        val origin = normalizeOriginKey(pageUrl) ?: return null
        return bitmapCache.get(buildMemoryCacheKey(contextId, origin))
    }

    @Volatile
    private var cacheGeneration: Long = 0L

    fun clearMemoryCache() {
        cacheGeneration++
        bitmapCache.evictAll()
        failedUrlTimestamps.clear()
        inFlightFetches.values.forEach { it.cancel() }
        inFlightFetches.clear()
    }

    private fun readDiskCache(originKey: String, contextId: String): Bitmap? {
        val f = diskCacheFile(originKey, contextId) ?: return null
        if (!f.exists()) return null
        return runCatching { BitmapFactory.decodeFile(f.absolutePath) }.getOrNull()
    }

    private fun writeDiskCache(originKey: String, contextId: String, bmp: Bitmap, isPrivate: Boolean, expectedGen: Long) {
        if (isPrivate || cacheGeneration != expectedGen) return
        val f = diskCacheFile(originKey, contextId) ?: return
        val tmp = java.io.File(f.parentFile, "${f.name}.${System.nanoTime()}.tmp")
        runCatching {
            FileOutputStream(tmp).use { out -> bmp.compress(Bitmap.CompressFormat.PNG, 100, out) }
            if (cacheGeneration != expectedGen || !tmp.renameTo(f)) {
                tmp.delete()
            }
        }.onFailure { tmp.delete() }
    }

    private fun diskCacheFile(originKey: String, contextId: String): java.io.File? {
        val dir = cacheDirProvider?.invoke() ?: return null
        val cacheDir = java.io.File(java.io.File(dir, DISK_CACHE_DIR), sanitizeCacheSegment(contextId))
        if (!cacheDir.exists()) cacheDir.mkdirs()
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest(originKey.toByteArray(Charsets.UTF_8))
        val hex = buildString(24) {
            for (i in 0 until 12) append("%02x".format(digest[i]))
        }
        return java.io.File(cacheDir, "$hex.png")
    }

    suspend fun loadFavicon(
        pageUrl: String?,
        iconHintUrl: String?,
        isPrivate: Boolean,
        allowThirdPartyFallback: Boolean = false,
        contextId: String = "default"
    ): Bitmap? = withContext(Dispatchers.IO) {
        val gen = cacheGeneration
        val originKey = normalizeOriginKey(pageUrl) ?: return@withContext null
        val host = hostOf(pageUrl)
        val memOriginKey = buildMemoryCacheKey(contextId, originKey)

        if (!iconHintUrl.isNullOrBlank()) {
            val memHintKey = buildMemoryCacheKey(contextId, iconHintUrl)
            if (!isPrivate) {
                bitmapCache.get(memHintKey)?.let { cached ->
                    if (cacheGeneration == gen) {
                        bitmapCache.put(memOriginKey, cached)
                    }
                    return@withContext cached
                }
            }
            val fromHint = decodeIconFromUrlDedup(iconHintUrl, isPrivate, contextId, gen)
            if (fromHint != null) {
                if (!isPrivate && cacheGeneration == gen) {
                    bitmapCache.put(memHintKey, fromHint)
                    bitmapCache.put(memOriginKey, fromHint)
                    writeDiskCache(originKey, contextId, fromHint, false, gen)
                }
                return@withContext fromHint
            }
        }

        if (!isPrivate) {
            bitmapCache.get(memOriginKey)?.let { return@withContext it }
            readDiskCache(originKey, contextId)?.let { cached ->
                if (cacheGeneration == gen) {
                    bitmapCache.put(memOriginKey, cached)
                }
                return@withContext cached
            }
        }

        val defaultIcoUrl = "$originKey/favicon.ico"
        val directIco = decodeIconFromUrlDedup(defaultIcoUrl, isPrivate, contextId, gen)
        if (directIco != null) {
            if (!isPrivate && cacheGeneration == gen) {
                bitmapCache.put(memOriginKey, directIco)
                writeDiskCache(originKey, contextId, directIco, false, gen)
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
                val bmp = decodeIconFromUrlDedup(candidate, isPrivate = false, contextId = contextId, expectedGen = gen)
                if (bmp != null) {
                    if (cacheGeneration == gen) {
                        bitmapCache.put(memOriginKey, bmp)
                        writeDiskCache(originKey, contextId, bmp, false, gen)
                    }
                    return@withContext bmp
                }
            }
        }
        null
    }

    private suspend fun decodeIconFromUrlDedup(
        rawUrl: String,
        isPrivate: Boolean,
        contextId: String,
        expectedGen: Long
    ): Bitmap? {
        val proxyKey = buildProxyKey(localProxyProvider?.invoke()?.first)
        val inflightKey = buildInFlightKey(isPrivate, contextId, proxyKey, rawUrl)
        if (!isPrivate) {
            val failedAt = failedUrlTimestamps[inflightKey]
            if (failedAt != null && (System.currentTimeMillis() - failedAt) < FAILED_TTL_MS) {
                return null
            }
        }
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
            if (bmp == null && !isPrivate && cacheGeneration == expectedGen) {
                failedUrlTimestamps[inflightKey] = System.currentTimeMillis()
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
            if (!isDataUriWithinSizeCap(rawUrl)) return null
            val b64 = rawUrl.substringAfter("base64,", "")
            val bytes = runCatching { Base64.decode(b64, Base64.DEFAULT) }.getOrNull() ?: return null
            return decodeIconBytes(bytes)
        }
        if (!rawUrl.startsWith("http://", ignoreCase = true) &&
            !rawUrl.startsWith("https://", ignoreCase = true)
        ) {
            return null
        }
        if (isSvgIconUrl(rawUrl)) {
            return null
        }

        if (RustCore.available) {
            val proxyPair = localProxyProvider?.invoke()
            val activeProxy = proxyPair?.first
            val args = JSONObject()
                .put("url", rawUrl)
                .put("connectTimeoutMs", TIMEOUT_MS)
                .put("readTimeoutMs", TIMEOUT_MS)
                .put("maxRedirects", 4)
                .put("maxBytes", MAX_ICON_BYTES)
                .put("rejectContentTypes", JSONArray().put("svg").put("html"))
                .put(
                    "headers",
                    JSONObject().put(
                        "User-Agent",
                        "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:${com.dextop.rust.BuildConfig.FIREFOX_VERSION}) Gecko/20100101 Firefox/${com.dextop.rust.BuildConfig.FIREFOX_VERSION}"
                    )
                )
            if (activeProxy?.isEnabled == true) {
                if (activeProxy.host.isBlank() || activeProxy.port !in 1..65535) return null
                args.put(
                    "proxy",
                    JSONObject()
                        .put("type", activeProxy.type.name)
                        .put("host", activeProxy.host)
                        .put("port", activeProxy.port)
                        .put("username", activeProxy.username)
                        .put("password", activeProxy.password)
                )
            }
            val bytes = RustCore.callBinaryOrNull("http.fetchBytes", args) ?: return null
            return decodeIconBytes(bytes)
        }
        return null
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
        if (RustCore.available) {
            val result = RustCore.callBinaryJson("favicon.icoPngRange", JSONObject(), bytes)
            if (result != null) {
                val range = result.optJSONArray("range")
                if (range != null && range.length() >= 2) {
                    val bmp = decodeSampled(bytes, range.optInt(0), range.optInt(1))
                    if (bmp != null) return bmp
                }
                return null
            }
        }
        return null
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
