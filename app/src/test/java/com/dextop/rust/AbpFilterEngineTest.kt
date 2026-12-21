package com.dextop.rust

import com.dextop.rust.adblock.AbpFilterEngine
import com.dextop.rust.adblock.BuiltinFilterList
import com.dextop.rust.adblock.FilterListRepository
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AbpFilterEngineTest {

    @Test
    fun parseAndCompile_handlesPureHostThirdPartyExceptionsAndOptions() {
        val sampleList = """
            [Adblock Plus 2.0]
            ! Comment line
            ||ads.example.com^
            ||tracker.example.net^${'$'}third-party
            @@||allowed-ads.example.com^
            ||media.site.com/delivery/js/abp/js1.js
            ||cdn.site.com/ads/*${'$'}script,domain=pornhub.com|~trusted.org
            /\/ads\/banner-\d+\.js/${'$'}script
            ||redirected.com/ad.js${'$'}script,redirect=noopjs
            ||paramstrip.com^${'$'}removeparam=utm_source
            ||important-ad.com^${'$'}important
        """.trimIndent()

        val compiled = AbpFilterEngine.parseAndCompile(
            listOf(AbpFilterEngine.FilterListSource("test", sampleList)),
            revision = "rev-1"
        )

        assertEquals("rev-1", compiled.revision)
        // redirect= and removeparam= rules are conservatively skipped
        assertFalse(compiled.compiledNetworkTsv.contains("redirected.com"))
        assertFalse(compiled.compiledNetworkTsv.contains("paramstrip.com"))

        // Pure host buckets
        assertTrue(compiled.compiledNetworkTsv.contains("@H1\nads.example.com\n"))
        assertTrue(compiled.compiledNetworkTsv.contains("@H3\ntracker.example.net\n"))
        assertTrue(compiled.compiledNetworkTsv.contains("@HX\nallowed-ads.example.com\n"))

        // Host+path, optioned host, and token/regex buckets
        assertTrue(compiled.compiledNetworkTsv.contains("media.site.com\t||media.site.com/delivery/js/abp/js1.js"))
        assertTrue(compiled.compiledNetworkTsv.contains("cdn.site.com\t||cdn.site.com/ads/*"))
        assertTrue(compiled.compiledNetworkTsv.contains("""\/ads\/banner-\d+\.js"""))
        assertTrue(compiled.compiledNetworkTsv.contains("important-ad.com\t0\t1\t-1"))
    }

    @Test
    fun parseAndCompile_resolvesSiteCosmeticGenericCssAndExceptions() {
        val sampleList = """
            ##.generic-banner-ad
            ##.global-suppressed-ad
            #@#.global-suppressed-ad
            ~safe.org##.excluded-on-safe
            pornhub.com,youporn.com##.adsbytrafficjunky
            pornhub.com##.js_promoItem
            pornhub.com#@#.js_promoItem
            otakudesu.*###overplay
            hanime.tv##.banner-ad-container
            semprot.com##+js(abort-current-script, Math.random)
            pornhub.com##:-abp-properties(width: 300px;)
        """.trimIndent()

        val compiled = AbpFilterEngine.parseAndCompile(
            listOf(AbpFilterEngine.FilterListSource("cosmetic", sampleList)),
            revision = "rev-2"
        )

        // Generic rules honor global #@#, keep valid CSS, and drop scriptlet/abp-properties
        val generic = compiled.genericSelectorsText.lines().toSet()
        assertTrue(generic.contains(".generic-banner-ad"))
        assertTrue(generic.contains(".excluded-on-safe"))
        assertFalse(generic.contains(".global-suppressed-ad"))
        assertFalse(compiled.genericSelectorsText.contains("+js("))
        assertFalse(compiled.genericSelectorsText.contains(":-abp-"))

        // Site-specific cosmetic for pornhub.com honors #@#.js_promoItem
        val ph = compiled.resolveSiteCosmetic("https://www.pornhub.com/view_video.php?viewkey=123")
        assertTrue(ph.siteCss.contains(".adsbytrafficjunky"))
        assertFalse(ph.siteCss.contains(".js_promoItem"))
        assertTrue(ph.excludedGenericSelectors.contains(".js_promoItem"))

        // Wildcard TLD rule otakudesu.* matches otakudesu.blog
        val od = compiled.resolveSiteCosmetic("otakudesu.blog")
        assertTrue(od.siteCss.contains("#overplay"))

        // Negated domain rule ~safe.org##.excluded-on-safe suppresses generic selector on sub.safe.org
        val safe = compiled.resolveSiteCosmetic("sub.safe.org")
        assertTrue(safe.excludedGenericSelectors.contains(".excluded-on-safe"))

        // Exact hanime.tv rule matches
        val hanime = compiled.resolveSiteCosmetic("hanime.tv")
        assertTrue(hanime.siteCss.contains(".banner-ad-container"))
    }

    @Test
    fun chunkingAndRepositoryHelpers_behaveSafely() {
        val raw = "a".repeat(250_000)
        val compiled = AbpFilterEngine.CompiledFilterSnapshot.empty("r").copy(
            compiledNetworkTsv = raw
        )
        val c1 = compiled.getChunk("net", 0, 120_000)
        assertEquals(120_000, c1.data.length)
        assertFalse(c1.done)

        val c2 = compiled.getChunk("net", 120_000, 120_000)
        assertEquals(120_000, c2.data.length)
        assertFalse(c2.done)

        val c3 = compiled.getChunk("net", 240_000, 120_000)
        assertEquals(10_000, c3.data.length)
        assertTrue(c3.done)

        assertTrue(FilterListRepository.looksLikeHtmlErrorPage("<!DOCTYPE html><html>blocked</html>"))
        assertFalse(FilterListRepository.looksLikeHtmlErrorPage("[Adblock Plus 2.0]\n||ads.com^"))
        assertTrue(BuiltinFilterList.EASYLIST.defaultEnabled)
        assertTrue(BuiltinFilterList.EASYPRIVACY.defaultEnabled)
        assertTrue(BuiltinFilterList.ABPINDO.defaultEnabled)
        assertFalse(BuiltinFilterList.PETER_LOWE.defaultEnabled)
        assertFalse(BuiltinFilterList.YOUTUBE_SHORTS.defaultEnabled)
    }

    @Test
    fun braveYtShortsList_compilesIntoYoutubeCosmeticRules() {
        val sampleShorts = """
            ! Youtube Shorts
            youtube.com##ytd-rich-section-renderer:has(a[href^="/shorts/"])
            youtube.com##ytm-reel-shelf-renderer
            youtube.com#?#.ytGridShelfViewModelHost:has-text(Shorts)
        """.trimIndent()
        val compiled = AbpFilterEngine.parseAndCompile(
            listOf(AbpFilterEngine.FilterListSource("yt_shorts", sampleShorts)),
            revision = "shorts-test"
        )
        val yt = compiled.resolveSiteCosmetic("https://m.youtube.com/watch?v=abc")
        assertTrue(yt.siteCss.contains("ytd-rich-section-renderer:has(a[href^=\"/shorts/\"])"))
        assertTrue(yt.siteCss.contains("ytm-reel-shelf-renderer"))
        assertFalse(yt.siteCss.contains(":has-text("))
    }

    @Test
    fun bundledExtraAbpRules_coverRecentGapDomainsAndYoutubeSelectors() {
        val compiled = AbpFilterEngine.parseAndCompile(
            listOf(
                AbpFilterEngine.FilterListSource("extra_global", AbpFilterEngine.BUNDLED_EXTRA_GLOBAL_RULES),
                AbpFilterEngine.FilterListSource("extra_abpindo", AbpFilterEngine.BUNDLED_EXTRA_ABPINDO_RULES)
            ),
            revision = "extra-test"
        )
        assertTrue(compiled.compiledNetworkTsv.contains("velvetloom.net"))
        assertTrue(compiled.compiledNetworkTsv.contains("clickcandy2.com"))
        assertTrue(compiled.compiledNetworkTsv.contains("spicybox-generations.b-cdn.net"))
        assertTrue(compiled.compiledNetworkTsv.contains("ads.desustream.com"))
        assertTrue(compiled.compiledNetworkTsv.contains("googlevideo"))

        val generic = compiled.genericSelectorsText.lines().toSet()
        assertTrue(generic.contains(".ad-event"))
        assertTrue(generic.contains(".bloxkln"))

        val yt = compiled.resolveSiteCosmetic("https://www.youtube.com/watch?v=123")
        assertTrue(yt.siteCss.contains("ytd-enforcement-message-view-model"))
        assertTrue(yt.siteCss.contains(".ytp-ad-overlay-container"))

        val od = compiled.resolveSiteCosmetic("otakudesu.blog")
        assertTrue(od.siteCss.contains(".box_item_ads"))
        assertTrue(od.siteCss.contains(".box_item_ads_popup"))
    }

    @Test
    fun domainCandidatesAndChunkedCosmeticCss_delegateCleanly() {
        val candidates = AbpFilterEngine.domainCandidates("Sub.Otakudesu.Blog.")
        assertEquals(
            listOf("sub.otakudesu.blog", "sub.*", "otakudesu.blog", "otakudesu.*", "blog"),
            candidates
        )
        val css = AbpFilterEngine.buildChunkedCosmeticCss(listOf(".a", ".b", ".c"), chunkSize = 2)
        assertTrue(css.contains(".a,\n.b {"))
        assertTrue(css.contains(".c {"))
        assertEquals("", AbpFilterEngine.buildChunkedCosmeticCss(emptyList(), chunkSize = 150))
    }
}
