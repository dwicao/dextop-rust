package com.dextop.rust.adblock

import com.dextop.rust.RustCore
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/**
 * Supported built-in Adblock Plus / EasyList-compatible filter subscriptions.
 */
enum class BuiltinFilterList(
    val id: String,
    val label: String,
    val description: String,
    val url: String,
    val defaultEnabled: Boolean
) {
    EASYLIST(
        id = "easylist",
        label = "EasyList",
        description = "Global ads, banners & video ads",
        url = "https://easylist.to/easylist/easylist.txt",
        defaultEnabled = true
    ),
    EASYPRIVACY(
        id = "easyprivacy",
        label = "EasyPrivacy",
        description = "Trackers, analytics & beacons",
        url = "https://easylist.to/easylist/easyprivacy.txt",
        defaultEnabled = true
    ),
    ABPINDO(
        id = "abpindo",
        label = "ABPindo (Indonesian)",
        description = "Indonesian ads, popups & streaming banners",
        url = "https://raw.githubusercontent.com/ABPindo/indonesianadblockrules/master/subscriptions/abpindo.txt",
        defaultEnabled = true
    ),
    PETER_LOWE(
        id = "peter_lowe",
        label = "Peter Lowe's Ad & Tracking List",
        description = "Compact curated ad & tracker host list",
        url = "https://pgl.yoyo.org/adservers/serverlist.php?hostformat=adblockplus&showintro=0&mimetype=plaintext",
        defaultEnabled = false
    ),
    YOUTUBE_SHORTS(
        id = "yt_shorts",
        label = "YouTube Shorts Blocker",
        description = "Brave yt-shorts rules (hide Shorts shelves, tabs & feeds)",
        url = "https://raw.githubusercontent.com/brave/adblock-lists/master/brave-lists/yt-shorts.txt",
        defaultEnabled = false
    ),
    EASYLIST_COOKIE(
        id = "easylist_cookie",
        label = "EasyList Cookie Notices",
        description = "Opt-in: hide cookie consent banners (may break scroll-locked sites)",
        url = "https://secure.fanboy.co.nz/fanboy-cookiemonster.txt",
        defaultEnabled = false
    ),
    UBLOCK_FILTERS(
        id = "ublock_filters",
        label = "uBlock Origin Filters",
        description = "uAssets core anti-adblock & web annoyance fixes (GPL-3.0)",
        url = "https://raw.githubusercontent.com/uBlockOrigin/uAssets/master/filters/filters.txt",
        defaultEnabled = false
    ),
    UBLOCK_QUICK_FIXES(
        id = "ublock_quick_fixes",
        label = "uBlock Quick Fixes",
        description = "uAssets rapid site-breakage patches (GPL-3.0)",
        url = "https://raw.githubusercontent.com/uBlockOrigin/uAssets/master/filters/quick-fixes.txt",
        defaultEnabled = false
    ),
    UBLOCK_ANNOYANCES(
        id = "ublock_annoyances",
        label = "uBlock Annoyances",
        description = "uAssets overlays, popups & nags (GPL-3.0)",
        url = "https://raw.githubusercontent.com/uBlockOrigin/uAssets/master/filters/annoyances-others.txt",
        defaultEnabled = false
    ),
    ADGUARD_MOBILE_ADS(
        id = "adguard_mobile",
        label = "AdGuard Mobile Ads",
        description = "Mobile web ads & floating banners (GPL-3.0)",
        url = "https://filters.adtidy.org/extension/ublock/filters/11.txt",
        defaultEnabled = false
    ),
    ADGUARD_ANNOYANCES(
        id = "adguard_annoyances",
        label = "AdGuard Annoyances",
        description = "Cookie notices, app-install nags & widgets (GPL-3.0)",
        url = "https://filters.adtidy.org/extension/ublock/filters/14.txt",
        defaultEnabled = false
    ),
    HAGEZI_PRO(
        id = "hagezi_pro",
        label = "HaGeZi Multi Pro",
        description = "Broad ad, tracker & native telemetry protection (GPL-3.0)",
        url = "https://raw.githubusercontent.com/hagezi/dns-blocklists/main/adblock/pro.txt",
        defaultEnabled = false
    ),
    HAGEZI_TIF(
        id = "hagezi_tif",
        label = "HaGeZi Threat Intelligence",
        description = "Phishing, malware, scam & cryptojacking domains (GPL-3.0)",
        url = "https://raw.githubusercontent.com/hagezi/dns-blocklists/main/adblock/tif.txt",
        defaultEnabled = false
    ),
    URLHAUS_MALWARE(
        id = "urlhaus_malware",
        label = "URLhaus Malware Filter",
        description = "Active malware distribution URLs from abuse.ch (MIT)",
        url = "https://malware-filter.gitlab.io/malware-filter/urlhaus-filter-online.txt",
        defaultEnabled = false
    ),
    PHISHING_ARMY(
        id = "phishing_army",
        label = "Phishing Army",
        description = "Low-FP community phishing blocklist (GPL-3.0)",
        url = "https://phishing.army/download/phishing_army_blocklist.txt",
        defaultEnabled = false
    );

    companion object {
        fun byId(id: String): BuiltinFilterList? = entries.firstOrNull { it.id == id }
    }
}

/**
 * Parser & compiler for standard EasyList / Adblock Plus filter syntax.
 *
 * Compiles enabled filter lists into:
 * 1) A compact TSV network rule payload (`compiledNetworkTsv`) indexed by pure-host buckets,
 *    host+path buckets, and longest-token substring/regex buckets for <1ms JS lookup.
 * 2) Global generic cosmetic CSS selectors (`genericSelectorsText`).
 * 3) Domain-indexed site-specific cosmetic & `#@#` exception maps resolved on demand per host.
 *
 * Compilation lives in Rust (`dextop-core::abp_engine`); the snapshot type
 * and its per-host resolution stay here because they serve the JS
 * extension chunk-by-chunk over the existing Gecko bridge.
 */
object AbpFilterEngine {

    const val TYPE_SCRIPT = 1 shl 0
    const val TYPE_IMAGE = 1 shl 1
    const val TYPE_STYLESHEET = 1 shl 2
    const val TYPE_XHR = 1 shl 3
    const val TYPE_SUBDOCUMENT = 1 shl 4
    const val TYPE_FONT = 1 shl 5
    const val TYPE_MEDIA = 1 shl 6
    const val TYPE_WEBSOCKET = 1 shl 7
    const val TYPE_PING = 1 shl 8
    const val TYPE_DOCUMENT = 1 shl 9
    const val TYPE_OTHER = 1 shl 10
    const val TYPE_POPUP = 1 shl 11

    // Compact ABP supplement rules not yet present upstream in EasyList / ABPindo
    val BUNDLED_EXTRA_GLOBAL_RULES = """
        ||velvetloom.net^
        ||clickcandy2.com^
        ||spicybox-generations.b-cdn.net^
        /^https?:\/\/[^\/]+\.googlevideo\.com\/videoplayback\?[^#]*[&?](oad|adformat)=/${'$'}domain=youtube.com|youtube-nocookie.com
        /^https?:\/\/[^\/]+\.googlevideo\.com\/videoplayback\?[^#]*[&?]ctier=L(&|$)/${'$'}domain=youtube.com|youtube-nocookie.com
        ##.ad-event
        ##.banner-ad
        ##.banner-ad-container
        ##div:has(> a[rel~="sponsored"])
        ##aside:has(> a[rel~="sponsored"])
        youtube.com,youtube-nocookie.com##ytd-enforcement-message-view-model
        youtube.com,youtube-nocookie.com##.ytp-ad-overlay-container
        youtube.com,youtube-nocookie.com##.ytp-ad-text-overlay
        youtube.com,youtube-nocookie.com##.ytp-ad-module
    """.trimIndent()

    val BUNDLED_EXTRA_ABPINDO_RULES = """
        ||ads.desustream.com^
        ##.bloxkln
        otakudesu.*##.box_item_ads
        otakudesu.*##.box_item_ads_popup
        otakudesu.*##.ads-460
        otakudesu.*##.ads-720
    """.trimIndent()

    data class FilterListSource(
        val id: String,
        val rawText: String
    )

    data class ParseStats(
        val networkRuleCount: Int,
        val cosmeticRuleCount: Int,
        val exceptionRuleCount: Int
    )

    data class SiteCosmeticResult(
        val siteCss: String,
        val excludedGenericSelectors: List<String>
    )

    data class CompiledFilterSnapshot(
        val revision: String,
        val compiledNetworkTsv: String,
        val genericSelectorsText: String,
        val networkRuleCount: Int,
        val genericCosmeticCount: Int,
        val specificCosmeticCount: Int,
        private val specificRulesByDomain: Map<String, LinkedHashSet<String>>,
        private val specificExceptionsByDomain: Map<String, LinkedHashSet<String>>,
        private val excludedRulesByDomain: Map<String, LinkedHashSet<String>>,
        private val globalCosmeticExceptions: Set<String>,
        private val specificCssByDomain: Map<String, String> = emptyMap()
    ) {
        val totalRuleCount: Int
            get() = networkRuleCount + genericCosmeticCount + specificCosmeticCount

        /**
         * Resolves site-specific CSS rules and `#@#` generic selector exclusions for [rawHost].
         */
        fun resolveSiteCosmetic(rawHost: String?): SiteCosmeticResult {
            val host = AdblockRuleMatcher.normalizeHost(rawHost)
                ?: return SiteCosmeticResult("", emptyList())

            val candidates = domainCandidates(host)
            val included = LinkedHashSet<String>()
            val excluded = LinkedHashSet<String>(globalCosmeticExceptions)

            for (key in candidates) {
                specificRulesByDomain[key]?.let { included.addAll(it) }
                specificExceptionsByDomain[key]?.let { excluded.addAll(it) }
                excludedRulesByDomain[key]?.let { excluded.addAll(it) }
            }

            if (excluded.isNotEmpty()) {
                included.removeAll(excluded)
            }

            val css = if (excluded.isEmpty() && specificCssByDomain.isNotEmpty() &&
                candidates.all { key ->
                    specificCssByDomain.containsKey(key) || specificRulesByDomain[key].isNullOrEmpty()
                }
            ) {
                // Fast path: per-domain CSS was pre-joined in Rust; only
                // used when no exclusions need selector-level removal and
                // every contributing candidate is covered.
                candidates.joinToString("") { specificCssByDomain[it].orEmpty() }
            } else {
                buildChunkedCosmeticCss(included)
            }
            val excludedList = if (excluded.isEmpty()) emptyList() else excluded.toList()
            return SiteCosmeticResult(siteCss = css, excludedGenericSelectors = excludedList)
        }

        fun getChunk(kind: String, offset: Int, maxChars: Int): ChunkSlice {
            val source = if (kind == "css") genericSelectorsText else compiledNetworkTsv
            val safeOffset = offset.coerceIn(0, source.length)
            val end = (safeOffset + maxChars.coerceAtLeast(1024)).coerceAtMost(source.length)
            return ChunkSlice(
                kind = kind,
                revision = revision,
                offset = safeOffset,
                totalLength = source.length,
                data = source.substring(safeOffset, end),
                done = end >= source.length
            )
        }

        companion object {
            fun empty(revision: String = "empty"): CompiledFilterSnapshot = CompiledFilterSnapshot(
                revision = revision,
                compiledNetworkTsv = "",
                genericSelectorsText = "",
                networkRuleCount = 0,
                genericCosmeticCount = 0,
                specificCosmeticCount = 0,
                specificRulesByDomain = emptyMap(),
                specificExceptionsByDomain = emptyMap(),
                excludedRulesByDomain = emptyMap(),
                globalCosmeticExceptions = emptySet()
            )
        }
    }

    data class ChunkSlice(
        val kind: String,
        val revision: String,
        val offset: Int,
        val totalLength: Int,
        val data: String,
        val done: Boolean
    )

    /**
     * Compiles [sources] into a snapshot via the Rust core. Compilation is
     * infrequent (list load/refresh), so the JSON transfer of full list
     * texts is acceptable. When the Rust core is unavailable the empty
     * snapshot is returned (browser still works; no compiled rules).
     */
    fun parseAndCompile(
        sources: List<FilterListSource>,
        revision: String = System.currentTimeMillis().toString()
    ): CompiledFilterSnapshot {
        if (!RustCore.available) return CompiledFilterSnapshot.empty(revision)
        val sourcesJson = JSONArray().apply {
            sources.forEach { src ->
                put(JSONObject().put("id", src.id).put("rawText", src.rawText))
            }
        }
        val snap = RustCore.call(
            "abp.parseAndCompile",
            JSONObject().put("sources", sourcesJson).put("revision", revision)
        ).getJSONObject("snapshot")
        return snapshotFromJson(snap, revision)
    }

    /**
     * Loads a previously compiled snapshot from the Rust-side binary cache
     * (keyed by the compile revision fingerprint), skipping list re-parse
     * on cold starts. Returns null on miss or unavailable Rust core.
     */
    fun loadCachedSnapshot(revision: String): CompiledFilterSnapshot? {
        if (!RustCore.available) return null
        val result = RustCore.callOrNull(
            "abp.loadCachedSnapshot",
            JSONObject().put("revision", revision)
        ) ?: return null
        if (!result.optBoolean("hit")) return null
        val snap = result.optJSONObject("snapshot") ?: return null
        return runCatching { snapshotFromJson(snap, revision) }.getOrNull()
    }

    internal fun snapshotFromJson(snap: JSONObject, revision: String): CompiledFilterSnapshot {
        fun pairs(key: String): Map<String, LinkedHashSet<String>> {
            val arr = snap.optJSONArray(key) ?: return emptyMap()
            val out = LinkedHashMap<String, LinkedHashSet<String>>()
            for (i in 0 until arr.length()) {
                val pair = arr.getJSONArray(i)
                val domain = pair.optString(0)
                val sels = pair.optJSONArray(1) ?: JSONArray()
                out[domain] = LinkedHashSet(List(sels.length()) { j -> sels.optString(j) })
            }
            return out
        }

        val globalExcArr = snap.optJSONArray("globalCosmeticExceptions") ?: JSONArray()
        val cssArr = snap.optJSONArray("specificCssByDomain") ?: JSONArray()
        val cssByDomain = LinkedHashMap<String, String>()
        for (i in 0 until cssArr.length()) {
            val pair = cssArr.optJSONArray(i) ?: continue
            cssByDomain[pair.optString(0)] = pair.optString(1)
        }
        return CompiledFilterSnapshot(
            revision = revision,
            compiledNetworkTsv = snap.optString("compiledNetworkTsv"),
            genericSelectorsText = snap.optString("genericSelectorsText"),
            networkRuleCount = snap.optInt("networkRuleCount"),
            genericCosmeticCount = snap.optInt("genericCosmeticCount"),
            specificCosmeticCount = snap.optInt("specificCosmeticCount"),
            specificRulesByDomain = pairs("specificRulesByDomain"),
            specificExceptionsByDomain = pairs("specificExceptionsByDomain"),
            excludedRulesByDomain = pairs("excludedRulesByDomain"),
            globalCosmeticExceptions = LinkedHashSet(
                List(globalExcArr.length()) { i -> globalExcArr.optString(i) }
            ),
            specificCssByDomain = cssByDomain
        )
    }

    internal fun buildChunkedCosmeticCss(selectors: Collection<String>, chunkSize: Int = 150): String {
        if (selectors.isEmpty()) return ""
        if (RustCore.available) {
            val args = JSONObject()
                .put("selectors", JSONArray(selectors.toList()))
                .put("chunkSize", chunkSize.coerceAtLeast(1))
            val res = RustCore.callOrNull("abp.buildChunkedCosmeticCss", args)
            if (res != null) return res.optString("css")
        }
        val sb = StringBuilder(selectors.size * 24)
        val batch = ArrayList<String>(chunkSize)
        fun flushBatch() {
            if (batch.isEmpty()) return
            sb.append(batch.joinToString(",\n"))
                .append(
                    " {\n  display: none !important;\n  visibility: hidden !important;\n  height: 0 !important;\n  min-height: 0 !important;\n  pointer-events: none !important;\n}\n"
                )
            batch.clear()
        }
        for (sel in selectors) {
            batch.add(sel)
            if (batch.size >= chunkSize) flushBatch()
        }
        flushBatch()
        return sb.toString()
    }

    internal fun domainCandidates(host: String): List<String> {
        if (RustCore.available) {
            val res = RustCore.callOrNull("abp.domainCandidates", JSONObject().put("host", host))
            val arr = res?.optJSONArray("candidates")
            if (arr != null) {
                return List(arr.length()) { i -> arr.optString(i) }
            }
        }
        val result = ArrayList<String>(6)
        var candidate = host.lowercase(Locale.ROOT).trimEnd('.')
        while (candidate.isNotEmpty()) {
            result.add(candidate)
            val firstDot = candidate.indexOf('.')
            if (firstDot > 0) {
                // Support EasyList/ABPindo TLD wildcard keys like `otakudesu.*`
                result.add(candidate.substring(0, firstDot) + ".*")
            }
            if (firstDot == -1) break
            candidate = candidate.substring(firstDot + 1)
        }
        return result
    }
}
