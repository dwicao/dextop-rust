package com.dextop.rust.adblock

import android.content.Context
import com.dextop.rust.RustCore
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Installs open-source subsetted desktop compatibility TrueType fonts into GeckoView's profile
 * `fonts/` directory before Gecko initializes `gfxFT2FontList` (`NS_APP_USER_PROFILE_LOCAL_50_DIR`).
 *
 * This exposes real FreeType/HarfBuzz font metrics for standard desktop font families natively in C++
 * with zero JavaScript prototype hooks.
 */
object DesktopFontInstaller {

    private const val ASSET_DIR = "desktop_fonts"
    private const val MANAGED_PREFIX = "dextop_"
    private const val FONT_EXTENSION = ".ttf"

    /**
     * Filters bundled desktop compatibility fonts by OS preset so Windows, macOS, and Linux
     * profiles expose realistic, distinct font inventories in FreeType/HarfBuzz.
     */
    fun fontsForPreset(preset: IdentityProfilePreset, availableAssets: List<String>): List<String> {
        if (RustCore.available) {
            val assets = JSONArray().apply { availableAssets.forEach { put(it) } }
            val args = JSONObject().apply {
                put("preset", preset.name)
                put("available", assets)
            }
            val result = RustCore.callOrNull("fonts.forPreset", args)
            if (result != null) {
                val arr = result.optJSONArray("fonts") ?: JSONArray()
                return (0 until arr.length()).map { arr.optString(it) }
            }
        }
        return availableAssets.sorted()
    }

    /**
     * Synchronizes bundled desktop compatibility fonts into every existing GeckoView profile dir
     * under `filesDir/mozilla` and returns the number of profile directories updated.
     */
    fun syncProfileFonts(
        context: Context,
        enabled: Boolean,
        identityPreset: IdentityProfilePreset = IdentityProfilePreset.NATIVE_STEALTH_LINUX
    ): Int {
        val mozillaDir = File(context.filesDir, "mozilla")
        val profileDirs = findGeckoProfileDirs(mozillaDir)
        if (profileDirs.isEmpty()) return 0

        val assetNames = if (enabled) {
            runCatching {
                val all = context.assets.list(ASSET_DIR)
                    ?.filter { it.startsWith(MANAGED_PREFIX) && it.endsWith(FONT_EXTENSION) }
                    ?.sorted()
                    .orEmpty()
                fontsForPreset(identityPreset, all)
            }.getOrDefault(emptyList())
        } else {
            emptyList()
        }

        // Load each asset's bytes at most once across all profile dirs, and use
        // openFd lengths to skip already-synced files without reading them at all.
        val assetSizes = assetNames.associateWith { name ->
            runCatching { context.assets.openFd("$ASSET_DIR/$name").use { it.length } }.getOrDefault(-1L)
        }
        val bytesCache = HashMap<String, ByteArray>()
        for (profileDir in profileDirs) {
            syncSingleProfileDir(
                fontsDir = File(profileDir, "fonts"),
                enabled = enabled,
                assetNames = assetNames,
                openAsset = { name -> context.assets.open("$ASSET_DIR/$name") },
                assetSizes = assetSizes,
                loadAssetBytes = { name ->
                    bytesCache.getOrPut(name) {
                        context.assets.open("$ASSET_DIR/$name").use { it.readBytes() }
                    }
                }
            )
        }
        return profileDirs.size
    }

    internal fun findGeckoProfileDirs(mozillaDir: File): List<File> {
        if (!mozillaDir.isDirectory) return emptyList()

        val found = linkedMapOf<String, File>()
        fun addIfProfile(dir: File) {
            if (!dir.isDirectory) return
            val canonical = runCatching { dir.canonicalFile }.getOrElse { dir }
            found.putIfAbsent(canonical.path, canonical)
        }

        val profilesIni = File(mozillaDir, "profiles.ini")
        if (profilesIni.isFile) {
            parseProfilesIniDirs(mozillaDir, profilesIni.readText()).forEach(::addIfProfile)
        }

        mozillaDir.listFiles()?.forEach { child ->
            if (!child.isDirectory) return@forEach
            val looksLikeProfile = child.name.contains(".default") ||
                File(child, "prefs.js").exists() ||
                File(child, "times.json").exists() ||
                File(child, "fonts").isDirectory
            if (looksLikeProfile) {
                addIfProfile(child)
            }
        }

        return found.values.toList()
    }

    internal fun parseProfilesIniDirs(mozillaDir: File, iniText: String): List<File> {
        if (RustCore.available) {
            val args = JSONObject().put("ini", iniText)
            val result = RustCore.callOrNull("fonts.profilesIniCandidates", args)
            if (result != null) {
                val arr = result.optJSONArray("candidates") ?: JSONArray()
                val found = mutableListOf<File>()
                for (i in 0 until arr.length()) {
                    val pair = arr.optJSONArray(i) ?: continue
                    val path = pair.optString(0)
                    val relative = pair.optBoolean(1, true)
                    val candidate = if (relative) File(mozillaDir, path) else File(path)
                    if (candidate.isDirectory) found += candidate
                }
                return found
            }
        }
        return emptyList()
    }

    internal inline fun syncSingleProfileDir(
        fontsDir: File,
        enabled: Boolean,
        assetNames: List<String>,
        openAsset: (String) -> java.io.InputStream,
        assetSizes: Map<String, Long> = emptyMap(),
        noinline loadAssetBytes: ((String) -> ByteArray?)? = null
    ) {
        if (!enabled) {
            if (!fontsDir.isDirectory) return
            fontsDir.listFiles()?.forEach { file ->
                if (file.isFile && file.name.startsWith(MANAGED_PREFIX) && file.name.endsWith(FONT_EXTENSION)) {
                    file.delete()
                }
            }
            return
        }

        if (!fontsDir.exists() && !fontsDir.mkdirs()) return
        val expectedSet = assetNames.toHashSet()

        fontsDir.listFiles()?.forEach { existing ->
            if (existing.isFile &&
                existing.name.startsWith(MANAGED_PREFIX) &&
                existing.name.endsWith(FONT_EXTENSION) &&
                existing.name !in expectedSet
            ) {
                existing.delete()
            }
        }

        for (name in assetNames) {
            val target = File(fontsDir, name)
            // Stat-first skip: when the asset size is known, an identical-size target
            // needs no read at all (and keeps its mtime so Gecko's FontNameCache stays warm).
            val expectedSize = assetSizes[name] ?: -1L
            if (expectedSize >= 0L && target.isFile && target.length() == expectedSize) {
                continue
            }
            val bytes = loadAssetBytes?.invoke(name)
                ?: runCatching { openAsset(name).use { it.readBytes() } }.getOrNull()
                ?: continue
            if (target.isFile && target.length() == bytes.size.toLong()) {
                continue
            }
            val tmp = File(fontsDir, "$name.tmp")
            runCatching {
                tmp.writeBytes(bytes)
                if (target.exists()) target.delete()
                if (!tmp.renameTo(target)) {
                    target.writeBytes(bytes)
                    tmp.delete()
                }
            }.onFailure {
                tmp.delete()
            }
        }
    }
}
