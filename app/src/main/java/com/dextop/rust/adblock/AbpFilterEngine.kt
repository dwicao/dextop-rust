package com.dextop.rust.adblock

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
    );

    companion object {
        fun byId(id: String): BuiltinFilterList? = entries.firstOrNull { it.id == id }
    }
}

/**
 * Pure Kotlin parser & compiler for standard EasyList / Adblock Plus filter syntax.
 *
 * Compiles enabled filter lists into:
 * 1) A compact TSV network rule payload (`compiledNetworkTsv`) indexed by pure-host buckets,
 *    host+path buckets, and longest-token substring/regex buckets for <1ms JS lookup.
 * 2) Global generic cosmetic CSS selectors (`genericSelectorsText`).
 * 3) Domain-indexed site-specific cosmetic & `#@#` exception maps resolved on demand per host.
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

    // Modifiers whose semantics modify responses/headers/CSP rather than purely blocking requests;
    // skipping them prevents false breakage on pages that only expect redirect/removeparam/csp.
    private val UNSUPPORTED_BLOCK_OPTIONS = setOf(
        "badfilter",
        "csp",
        "redirect",
        "redirect-rule",
        "rewrite",
        "removeparam",
        "header",
        "replace",
        "permissions",
        "uritransform",
        "generichide",
        "genericblock",
        "specifichide",
        "elemhide",
        "webrtc",
        "popup" // handled carefully only when explicitly standalone? see parseOptions
    )

    private val COMMON_NOISE_TOKENS = setOf("http", "https", "www", "com", "net", "org", "html", "php")
    private val SIMPLE_HOST_REGEX = Regex("^[a-z0-9](?:[a-z0-9.-]*[a-z0-9])?$")
    private val TOKEN_REGEX = Regex("[a-z0-9]{3,}")
    private val NON_STANDARD_COSMETIC_REGEX = Regex(
        """:-(?:abp|ext)-|:has-text\(|:xpath\(|:matches-(?:css|path)\(|:style\(|:upward\(|:remove\(|:min-text-length\(|^\+js\(""",
        RegexOption.IGNORE_CASE
    )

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
        private val globalCosmeticExceptions: Set<String>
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

            val css = buildChunkedCosmeticCss(included)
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

    private data class ParsedNetworkOptions(
        val thirdParty: Int, // -1 = any, 0 = first-party only, 1 = third-party only
        val important: Boolean,
        val typeIncludeMask: Int,
        val typeExcludeMask: Int,
        val domainInclude: String,
        val domainExclude: String,
        val supported: Boolean
    )

    fun parseAndCompile(
        sources: List<FilterListSource>,
        revision: String = System.currentTimeMillis().toString()
    ): CompiledFilterSnapshot {
        val h1Hosts = LinkedHashSet<String>()
        val h3Hosts = LinkedHashSet<String>()
        val hxHosts = LinkedHashSet<String>()
        val hoLines = ArrayList<String>()
        val hpLines = ArrayList<String>()
        val tkLines = ArrayList<String>()

        val genericCosmetic = LinkedHashSet<String>()
        val globalCosmeticExc = LinkedHashSet<String>()
        val specificRulesByDomain = HashMap<String, LinkedHashSet<String>>()
        val specificExceptionsByDomain = HashMap<String, LinkedHashSet<String>>()
        val excludedRulesByDomain = HashMap<String, LinkedHashSet<String>>()
        var specificCosmeticCount = 0
        var networkRuleCount = 0

        for (src in sources) {
            if (src.rawText.isBlank()) continue
            val lines = src.rawText.lineSequence()
            for (rawLine in lines) {
                val line = rawLine.trim()
                if (line.isEmpty() || line.startsWith('!') || line.startsWith('[')) continue

                // Ignore extended procedural / scriptlet / CSS injection rules
                if (line.contains("#?#") || line.contains("#$#") || line.contains("#@?#") || line.contains("#@$#")) {
                    continue
                }

                val excCosmeticIdx = line.indexOf("#@#")
                if (excCosmeticIdx >= 0) {
                    val domainsRaw = line.substring(0, excCosmeticIdx).trim()
                    val selector = line.substring(excCosmeticIdx + 3).trim()
                    if (isValidStandardCssSelector(selector)) {
                        if (domainsRaw.isEmpty()) {
                            globalCosmeticExc.add(selector)
                        } else {
                            for (rawDom in domainsRaw.split(',')) {
                                val d = normalizeRuleDomain(rawDom.trimStart('~'))
                                if (d.isNotEmpty()) {
                                    specificExceptionsByDomain.getOrPut(d) { LinkedHashSet() }.add(selector)
                                }
                            }
                        }
                    }
                    continue
                }

                val cosmeticIdx = line.indexOf("##")
                if (cosmeticIdx >= 0) {
                    val domainsRaw = line.substring(0, cosmeticIdx).trim()
                    val selector = line.substring(cosmeticIdx + 2).trim()
                    if (!isValidStandardCssSelector(selector)) continue

                    if (domainsRaw.isEmpty()) {
                        genericCosmetic.add(selector)
                    } else {
                        var hasInclude = false
                        for (rawDom in domainsRaw.split(',')) {
                            val trimmed = rawDom.trim()
                            if (trimmed.isEmpty()) continue
                            val negated = trimmed.startsWith('~')
                            val cleanDom = normalizeRuleDomain(if (negated) trimmed.substring(1) else trimmed)
                            if (cleanDom.isEmpty()) continue
                            if (negated) {
                                excludedRulesByDomain.getOrPut(cleanDom) { LinkedHashSet() }.add(selector)
                            } else {
                                hasInclude = true
                                if (specificRulesByDomain.getOrPut(cleanDom) { LinkedHashSet() }.add(selector)) {
                                    specificCosmeticCount++
                                }
                            }
                        }
                        // e.g. "~example.com##.ad": generic rule everywhere except example.com
                        if (!hasInclude) {
                            genericCosmetic.add(selector)
                        }
                    }
                    continue
                }

                // Network filter rule
                val isException = line.startsWith("@@")
                val body = if (isException) line.substring(2) else line
                if (body.isEmpty()) continue

                val (rawPattern, rawOpts) = splitPatternAndOptions(body)
                if (rawPattern.isEmpty() || rawPattern == "*" || rawPattern == "^") continue

                val opts = parseNetworkOptions(rawOpts)
                if (!opts.supported) continue

                val excFlag = if (isException) "1" else "0"
                val impFlag = if (opts.important) "1" else "0"
                val hasComplexOpts =
                    opts.important ||
                        opts.typeIncludeMask != 0 ||
                        opts.typeExcludeMask != 0 ||
                        opts.domainInclude.isNotEmpty() ||
                        opts.domainExclude.isNotEmpty()

                val lowerPattern = rawPattern.lowercase(Locale.ROOT)
                if (lowerPattern.startsWith("||")) {
                    val afterAnchor = lowerPattern.substring(2)
                    val sepIdx = indexOfFirstHostTerminator(afterAnchor)
                    val hostCandidate = if (sepIdx >= 0) afterAnchor.substring(0, sepIdx) else afterAnchor
                    val remainder = if (sepIdx >= 0) afterAnchor.substring(sepIdx) else ""
                    if (hostCandidate.isNotEmpty() && SIMPLE_HOST_REGEX.matches(hostCandidate)) {
                        val isPureHost = remainder.isEmpty() || remainder == "^" || remainder == "^*"
                        if (isPureHost) {
                            if (!hasComplexOpts) {
                                if (isException && opts.thirdParty == -1) {
                                    if (hxHosts.add(hostCandidate)) networkRuleCount++
                                    continue
                                } else if (!isException && opts.thirdParty == -1) {
                                    if (h1Hosts.add(hostCandidate)) networkRuleCount++
                                    continue
                                } else if (!isException && opts.thirdParty == 1) {
                                    if (h3Hosts.add(hostCandidate)) networkRuleCount++
                                    continue
                                }
                            }
                            hoLines.add(
                                "$hostCandidate\t$excFlag\t$impFlag\t${opts.thirdParty}\t${opts.typeIncludeMask}\t${opts.typeExcludeMask}\t${opts.domainInclude}\t${opts.domainExclude}"
                            )
                            networkRuleCount++
                            continue
                        } else {
                            hpLines.add(
                                "$hostCandidate\t${sanitizeTsv(lowerPattern)}\t$excFlag\t$impFlag\t${opts.thirdParty}\t${opts.typeIncludeMask}\t${opts.typeExcludeMask}\t${opts.domainInclude}\t${opts.domainExclude}"
                            )
                            networkRuleCount++
                            continue
                        }
                    }
                }

                val isRegex = rawPattern.length > 2 && rawPattern.startsWith('/') && rawPattern.endsWith('/')
                if (isRegex) {
                    val regexBody = rawPattern.substring(1, rawPattern.length - 1)
                    if (!regexBody.contains('\t') && !regexBody.contains('\n')) {
                        tkLines.add(
                            "\t$regexBody\t1\t$excFlag\t$impFlag\t${opts.thirdParty}\t${opts.typeIncludeMask}\t${opts.typeExcludeMask}\t${opts.domainInclude}\t${opts.domainExclude}"
                        )
                        networkRuleCount++
                    }
                } else {
                    val token = pickBestToken(lowerPattern)
                    tkLines.add(
                        "$token\t${sanitizeTsv(lowerPattern)}\t0\t$excFlag\t$impFlag\t${opts.thirdParty}\t${opts.typeIncludeMask}\t${opts.typeExcludeMask}\t${opts.domainInclude}\t${opts.domainExclude}"
                    )
                    networkRuleCount++
                }
            }
        }

        if (globalCosmeticExc.isNotEmpty()) {
            genericCosmetic.removeAll(globalCosmeticExc)
        }

        val networkBuilder = StringBuilder(
            (h1Hosts.size + h3Hosts.size + hxHosts.size) * 24 +
                (hoLines.size + hpLines.size + tkLines.size) * 48
        )
        networkBuilder.append("@H1\n")
        for (h in h1Hosts) networkBuilder.append(h).append('\n')
        networkBuilder.append("@H3\n")
        for (h in h3Hosts) {
            if (!h1Hosts.contains(h)) networkBuilder.append(h).append('\n')
        }
        networkBuilder.append("@HX\n")
        for (h in hxHosts) networkBuilder.append(h).append('\n')
        networkBuilder.append("@HO\n")
        for (l in hoLines) networkBuilder.append(l).append('\n')
        networkBuilder.append("@HP\n")
        for (l in hpLines) networkBuilder.append(l).append('\n')
        networkBuilder.append("@TK\n")
        for (l in tkLines) networkBuilder.append(l).append('\n')

        val genericText = genericCosmetic.joinToString("\n")

        return CompiledFilterSnapshot(
            revision = revision,
            compiledNetworkTsv = networkBuilder.toString(),
            genericSelectorsText = genericText,
            networkRuleCount = networkRuleCount,
            genericCosmeticCount = genericCosmetic.size,
            specificCosmeticCount = specificCosmeticCount,
            specificRulesByDomain = specificRulesByDomain,
            specificExceptionsByDomain = specificExceptionsByDomain,
            excludedRulesByDomain = excludedRulesByDomain,
            globalCosmeticExceptions = globalCosmeticExc
        )
    }

    internal fun buildChunkedCosmeticCss(selectors: Collection<String>, chunkSize: Int = 150): String {
        if (selectors.isEmpty()) return ""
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

    private fun isValidStandardCssSelector(selector: String): Boolean {
        if (selector.isEmpty() || selector.length > 512) return false
        if (selector.indexOf('\n') >= 0 || selector.indexOf('\r') >= 0) return false
        if (NON_STANDARD_COSMETIC_REGEX.containsMatchIn(selector)) return false
        // Reject CSS injection attempts closing style blocks
        if (selector.indexOf('{') >= 0 || selector.indexOf('}') >= 0) return false
        return true
    }

    private fun normalizeRuleDomain(raw: String): String {
        val trimmed = raw.trim().lowercase(Locale.ROOT).trimEnd('.')
        if (trimmed.isEmpty() || trimmed.contains(' ') || !trimmed.contains('.')) return ""
        return trimmed
    }

    private fun splitPatternAndOptions(body: String): Pair<String, String> {
        if (body.startsWith('/') && body.lastIndexOf('/') > 0) {
            val lastSlash = body.lastIndexOf('/')
            val afterSlash = body.substring(lastSlash + 1)
            val dollarIdx = afterSlash.indexOf('$')
            return if (dollarIdx >= 0) {
                body.substring(0, lastSlash + 1 + dollarIdx) to afterSlash.substring(dollarIdx + 1)
            } else {
                body to ""
            }
        }
        val dollarIdx = body.lastIndexOf('$')
        if (dollarIdx <= 0) return body to ""
        return body.substring(0, dollarIdx) to body.substring(dollarIdx + 1)
    }

    private fun parseNetworkOptions(rawOpts: String): ParsedNetworkOptions {
        if (rawOpts.isEmpty()) {
            return ParsedNetworkOptions(-1, false, 0, 0, "", "", true)
        }
        var thirdParty = -1
        var important = false
        var typeInc = 0
        var typeExc = 0
        val domInc = ArrayList<String>()
        val domExc = ArrayList<String>()
        var hasOtherTypes = false
        var hasPopup = false

        for (rawOpt in rawOpts.split(',')) {
            val opt = rawOpt.trim().lowercase(Locale.ROOT)
            if (opt.isEmpty()) continue
            if (opt == "popup") {
                hasPopup = true
                typeInc = typeInc or TYPE_POPUP
                continue
            }
            if (opt == "~popup") {
                typeExc = typeExc or TYPE_POPUP
                continue
            }
            val eqIdx = opt.indexOf('=')
            val key = if (eqIdx >= 0) opt.substring(0, eqIdx) else opt
            if (key != "domain" && key in UNSUPPORTED_BLOCK_OPTIONS) {
                return ParsedNetworkOptions(-1, false, 0, 0, "", "", false)
            }
            when (opt) {
                "third-party", "3p" -> thirdParty = 1
                "~third-party", "~3p", "first-party", "1p" -> thirdParty = 0
                "important" -> important = true
                "match-case", "all" -> Unit
                else -> if (opt.startsWith("domain=")) {
                    val rawDoms = opt.substring("domain=".length)
                    for (d in rawDoms.split('|')) {
                        val trimmed = d.trim()
                        if (trimmed.isEmpty()) continue
                        if (trimmed.startsWith('~')) {
                            val clean = normalizeRuleDomain(trimmed.substring(1))
                            if (clean.isNotEmpty()) domExc.add(clean)
                        } else {
                            val clean = normalizeRuleDomain(trimmed)
                            if (clean.isNotEmpty()) domInc.add(clean)
                        }
                    }
                } else {
                    val negated = opt.startsWith('~')
                    val typeName = if (negated) opt.substring(1) else opt
                    val bit = when (typeName) {
                        "script" -> TYPE_SCRIPT
                        "image" -> TYPE_IMAGE
                        "stylesheet", "css" -> TYPE_STYLESHEET
                        "xmlhttprequest", "xhr" -> TYPE_XHR
                        "subdocument", "frame" -> TYPE_SUBDOCUMENT
                        "font" -> TYPE_FONT
                        "media" -> TYPE_MEDIA
                        "websocket" -> TYPE_WEBSOCKET
                        "ping", "beacon" -> TYPE_PING
                        "document", "doc" -> TYPE_DOCUMENT
                        "other", "object", "object-subrequest" -> TYPE_OTHER
                        else -> 0
                    }
                    if (bit != 0) {
                        if (negated) {
                            typeExc = typeExc or bit
                        } else {
                            hasOtherTypes = true
                            typeInc = typeInc or bit
                        }
                    } else if (eqIdx >= 0 || !opt.startsWith('~')) {
                        // Unknown positive option: skip conservatively to avoid over-blocking
                        return ParsedNetworkOptions(-1, false, 0, 0, "", "", false)
                    }
                }
            }
        }

        // Pure `$popup` rules should only apply to popup checks unless other resource types are present
        if (hasPopup && !hasOtherTypes && (typeInc and TYPE_POPUP.inv()) == 0) {
            typeInc = TYPE_POPUP
        }

        return ParsedNetworkOptions(
            thirdParty = thirdParty,
            important = important,
            typeIncludeMask = typeInc,
            typeExcludeMask = typeExc,
            domainInclude = domInc.joinToString("|"),
            domainExclude = domExc.joinToString("|"),
            supported = true
        )
    }

    private fun indexOfFirstHostTerminator(s: String): Int {
        for (i in s.indices) {
            when (s[i]) {
                '^', '/', '*', '?', ':', '&', '=' -> return i
            }
        }
        return -1
    }

    private fun pickBestToken(lowerPattern: String): String {
        var best = ""
        for (m in TOKEN_REGEX.findAll(lowerPattern)) {
            val tok = m.value
            if (tok in COMMON_NOISE_TOKENS) continue
            if (tok.length > best.length) {
                best = tok
            }
        }
        return best
    }

    private fun sanitizeTsv(raw: String): String =
        raw.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ')
}
