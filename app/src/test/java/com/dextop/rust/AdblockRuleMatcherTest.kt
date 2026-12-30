package com.dextop.rust

import com.dextop.rust.adblock.AdblockManager
import com.dextop.rust.adblock.AdblockRuleMatcher
import com.dextop.rust.adblock.AdblockStatus
import com.dextop.rust.adblock.FingerprintingMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mozilla.geckoview.ContentBlocking

class AdblockRuleMatcherTest {

    @Test
    fun normalizeHost_extractsLowercaseHostFromUrlsAndRawDomains() {
        assertEquals("ads.example.com", AdblockRuleMatcher.normalizeHost("https://Ads.Example.com/banner.js?x=1"))
        assertEquals("doubleclick.net", AdblockRuleMatcher.normalizeHost("  doubleclick.net:443/pixel "))
        assertEquals("example.com", AdblockRuleMatcher.normalizeHost("https://user:pass@example.com/path?q=hello world"))
        assertNull(AdblockRuleMatcher.normalizeHost("not a host"))
        assertNull(AdblockRuleMatcher.normalizeHost("localhost"))
        assertNull(AdblockRuleMatcher.normalizeHost(""))
    }

    @Test
    fun matchesDomainSet_matchesExactAndSubdomainsOnly() {
        val rules = setOf("doubleclick.net", "taboola.com")
        assertTrue(AdblockRuleMatcher.matchesDomainSet("doubleclick.net", rules))
        assertTrue(AdblockRuleMatcher.matchesDomainSet("securepubads.g.doubleclick.net", rules))
        assertTrue(AdblockRuleMatcher.matchesDomainSet("cdn.taboola.com", rules))
        assertFalse(AdblockRuleMatcher.matchesDomainSet("notdoubleclick.net", rules))
        assertFalse(AdblockRuleMatcher.matchesDomainSet("example.org", rules))
    }

    @Test
    fun isSiteProtected_respectsGlobalToggleAndAllowlist() {
        val allowlist = setOf("example.com")
        assertTrue(AdblockRuleMatcher.isSiteProtected("https://news.ycombinator.com", true, allowlist))
        assertFalse(AdblockRuleMatcher.isSiteProtected("https://sub.example.com/article", true, allowlist))
        assertFalse(AdblockRuleMatcher.isSiteProtected("https://news.ycombinator.com", false, allowlist))
    }

    @Test
    fun youtubeShortsHelpers_detectShortsFeedsAndVideoIds() {
        assertTrue(AdblockRuleMatcher.isYoutubeHost("https://www.youtube.com/shorts/abc123DEF45"))
        assertTrue(AdblockRuleMatcher.isYoutubeHost("m.youtube.com"))
        assertFalse(AdblockRuleMatcher.isYoutubeHost("notyoutube.com"))

        assertEquals(
            "abc123DEF45",
            AdblockRuleMatcher.extractYoutubeShortsVideoId("https://www.youtube.com/shorts/abc123DEF45?feature=share")
        )
        assertNull(AdblockRuleMatcher.extractYoutubeShortsVideoId("https://www.youtube.com/watch?v=abc123DEF45"))

        assertTrue(AdblockRuleMatcher.isYoutubeShortsFeedUrl("https://m.youtube.com/shorts"))
        assertTrue(AdblockRuleMatcher.isYoutubeShortsFeedUrl("https://www.youtube.com/shorts/"))
        assertFalse(AdblockRuleMatcher.isYoutubeShortsFeedUrl("https://www.youtube.com/feed/subscriptions"))
    }

    @Test
    fun privacyStatsAndLanguageReduction_formatAndNormalizeCorrectly() {
        assertEquals("512 B", AdblockRuleMatcher.formatDataSaved(512L))
        assertEquals("45.0 KB", AdblockRuleMatcher.formatDataSaved(45L * 1024L))
        assertEquals("2.5 MB", AdblockRuleMatcher.formatDataSaved((2.5 * 1024 * 1024).toLong()))
        assertEquals("45 sec", AdblockRuleMatcher.formatTimeSaved(45_000L))
        assertEquals("3.0 min", AdblockRuleMatcher.formatTimeSaved(180_000L))
        assertEquals("1.5 hrs", AdblockRuleMatcher.formatTimeSaved(5_400_000L))

        assertEquals(
            "id-ID,id;q=0.9",
            AdblockRuleMatcher.buildReducedAcceptLanguage("id-ID,id;q=0.9,en-US;q=0.8,en;q=0.7")
        )
        assertEquals(
            "en-US,en;q=0.9",
            AdblockRuleMatcher.buildReducedAcceptLanguage("id-ID,en-US;q=0.8", strictEnglishOnly = true)
        )
        assertEquals(
            "en-US, en",
            AdblockRuleMatcher.buildIntlAcceptLanguagesPref("en-US")
        )
        assertEquals(
            "id-ID, id",
            AdblockRuleMatcher.buildIntlAcceptLanguagesPref("id-ID,id;q=0.9,en-US;q=0.8")
        )
        assertEquals(
            "en-US, en",
            AdblockRuleMatcher.buildIntlAcceptLanguagesPref("id-ID", strictEnglishOnly = true)
        )
    }

    @Test
    fun stealthMode_isEnabledByDefaultInAdblockStatus() {
        val defaults = AdblockStatus()
        assertTrue(defaults.stealthModeEnabled)
        assertTrue(defaults.preventLanguageFingerprinting)
        assertFalse(defaults.strictEtpEnabled)
    }

    @Test
    fun googleSignInHost_matchesOnlyRealGoogleSignInEndpoints() {
        assertTrue(AdblockRuleMatcher.isGoogleSignInHost("accounts.google.com"))
        assertTrue(AdblockRuleMatcher.isGoogleSignInHost("ACCOUNTS.GOOGLE.COM"))
        assertTrue(AdblockRuleMatcher.isGoogleSignInHost("https://accounts.google.com/o/oauth2/v2/auth?client_id=x"))
        assertTrue(AdblockRuleMatcher.isGoogleSignInHost("accounts.google.co.uk"))
        assertTrue(AdblockRuleMatcher.isGoogleSignInHost("apis.google.com"))
        assertFalse(AdblockRuleMatcher.isGoogleSignInHost("www.google.com"))
        assertFalse(AdblockRuleMatcher.isGoogleSignInHost("accounts.google.com.evil.com"))
        assertFalse(AdblockRuleMatcher.isGoogleSignInHost("accounts.google.evil.com"))
        assertFalse(AdblockRuleMatcher.isGoogleSignInHost("evilaccounts.google.com"))
        assertFalse(AdblockRuleMatcher.isGoogleSignInHost("example.com"))
        assertFalse(AdblockRuleMatcher.isGoogleSignInHost(null))
        assertFalse(AdblockRuleMatcher.isGoogleSignInHost(""))
    }

    @Test
    fun resolveContentBlockingSpec_excludesContentTrackerListToAvoidBreakingVideoPlayers() {
        val standard = AdblockManager.resolveContentBlockingSpec(
            AdblockStatus(strictEtpEnabled = false, fingerprintingMode = FingerprintingMode.STANDARD)
        )
        assertEquals(0, standard.antiTracking and ContentBlocking.AntiTracking.CONTENT)
        assertTrue((standard.antiTracking and ContentBlocking.AntiTracking.DEFAULT) == ContentBlocking.AntiTracking.DEFAULT)
        assertTrue((standard.antiTracking and ContentBlocking.AntiTracking.FINGERPRINTING) != 0)
        assertEquals(ContentBlocking.EtpLevel.DEFAULT, standard.etpLevel)
        assertEquals(ContentBlocking.EtpCategory.STANDARD, standard.etpCategory)

        val strict = AdblockManager.resolveContentBlockingSpec(
            AdblockStatus(strictEtpEnabled = true, fingerprintingMode = FingerprintingMode.STANDARD)
        )
        assertEquals(0, strict.antiTracking and ContentBlocking.AntiTracking.CONTENT)
        assertTrue((strict.antiTracking and ContentBlocking.AntiTracking.AD) != 0)
        assertTrue((strict.antiTracking and ContentBlocking.AntiTracking.ANALYTIC) != 0)
        assertTrue((strict.antiTracking and ContentBlocking.AntiTracking.SOCIAL) != 0)
        assertTrue((strict.antiTracking and ContentBlocking.AntiTracking.CRYPTOMINING) != 0)
        assertTrue((strict.antiTracking and ContentBlocking.AntiTracking.FINGERPRINTING) != 0)
        assertTrue((strict.antiTracking and ContentBlocking.AntiTracking.EMAIL) != 0)
        assertTrue((strict.antiTracking and ContentBlocking.AntiTracking.STP) != 0)
        assertEquals(ContentBlocking.EtpLevel.STRICT, strict.etpLevel)
        assertEquals(ContentBlocking.EtpCategory.CUSTOM, strict.etpCategory)
        assertTrue(strict.strictSocialTrackingProtection)
        assertTrue(strict.cookiePurging)
        assertTrue(strict.queryParameterStrippingEnabled)
    }

    @Test
    fun serializeMessageReplyReturnsJsonStringNotRawJsonObject() {
        val raw = org.json.JSONObject().put("ok", true).put("css", ".ad{display:none}")
        val reply: Any = com.dextop.rust.adblock.AdblockManager.serializeMessageReply(raw)
        assertTrue("GeckoView 162 requires String replies, not JSONObject", reply is String)
        val reparsed = org.json.JSONObject(reply as String)
        assertTrue(reparsed.getBoolean("ok"))
        assertEquals(".ad{display:none}", reparsed.getString("css"))
    }

    @Test
    fun isSiteProtected_isThreadSafeUnderConcurrentAllowlistSync() {
        val allowA = setOf("alpha.example")
        val allowB = setOf("beta.example")
        val errors = java.util.concurrent.CopyOnWriteArrayList<Throwable>()
        val threads = (0 until 4).map { idx ->
            Thread {
                try {
                    repeat(100) { iter ->
                        val active = if ((idx + iter) % 2 == 0) allowA else allowB
                        AdblockRuleMatcher.syncAllowlistedHosts(active)
                        val protectedSelf = AdblockRuleMatcher.isSiteProtected(
                            if (active === allowA) "https://sub.alpha.example/page" else "https://sub.beta.example/page",
                            globalEnabled = true,
                            allowlistedHosts = active
                        )
                        assertFalse(protectedSelf)
                        val protectedOther = AdblockRuleMatcher.isSiteProtected(
                            "https://unlisted.example.org/",
                            globalEnabled = true,
                            allowlistedHosts = active
                        )
                        assertTrue(protectedOther)
                    }
                } catch (t: Throwable) {
                    errors.add(t)
                }
            }
        }
        threads.forEach { it.start() }
        threads.forEach { it.join(5_000L) }
        assertTrue("Concurrent allowlist sync failed: $errors", errors.isEmpty())
    }
}
