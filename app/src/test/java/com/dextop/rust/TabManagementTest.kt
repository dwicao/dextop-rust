package com.dextop.rust

import android.view.KeyEvent
import com.dextop.rust.tabs.BulkCloseDirection
import com.dextop.rust.tabs.HistoryNavDirection
import com.dextop.rust.tabs.MouseBackForwardAction
import com.dextop.rust.tabs.TabManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mozilla.geckoview.GeckoSessionSettings
import org.mozilla.geckoview.WebRequestError

class TabManagementTest {

    private data class FakeTab(
        val id: String,
        val pinned: Boolean = false
    )

    @Test
    fun computeBulkCloseTargets_leftRightOthersRespectPinnedTabs() {
        val tabs = listOf(
            FakeTab("p1", pinned = true),
            FakeTab("u1", pinned = false),
            FakeTab("anchor", pinned = false),
            FakeTab("p2", pinned = true),
            FakeTab("u2", pinned = false),
            FakeTab("u3", pinned = false)
        )

        val leftTargets = TabManager.computeBulkCloseTargets(
            tabs, anchorIdx = 2, direction = BulkCloseDirection.LEFT
        ) { it.pinned }
        assertEquals(listOf("u1"), leftTargets.map { it.id })

        val rightTargets = TabManager.computeBulkCloseTargets(
            tabs, anchorIdx = 2, direction = BulkCloseDirection.RIGHT
        ) { it.pinned }
        assertEquals(listOf("u2", "u3"), rightTargets.map { it.id })

        val otherTargets = TabManager.computeBulkCloseTargets(
            tabs, anchorIdx = 2, direction = BulkCloseDirection.OTHERS
        ) { it.pinned }
        assertEquals(listOf("u1", "u2", "u3"), otherTargets.map { it.id })
    }

    @Test
    fun reorderTabsAfterPinToggle_keepsPinnedTabsGroupedAtFront() {
        val initial = listOf(
            FakeTab("p1", pinned = true),
            FakeTab("u1", pinned = false),
            FakeTab("u2", pinned = false)
        )
        val afterPinU2 = TabManager.reorderTabsAfterPinToggle(
            items = initial,
            toggledItem = FakeTab("u2", pinned = true),
            isPinned = { it.pinned },
            isMatch = { it.id == "u2" }
        )
        assertEquals(listOf("p1", "u2", "u1"), afterPinU2.map { it.id })

        val afterUnpinP1 = TabManager.reorderTabsAfterPinToggle(
            items = afterPinU2,
            toggledItem = FakeTab("p1", pinned = false),
            isPinned = { it.pinned },
            isMatch = { it.id == "p1" }
        )
        assertEquals(listOf("u2", "p1", "u1"), afterUnpinP1.map { it.id })
    }

    @Test
    fun reorderByIds_appliesDragOrderAndKeepsPinnedGrouped() {
        val tabs = listOf(
            FakeTab("p1", pinned = true),
            FakeTab("p2", pinned = true),
            FakeTab("u1"),
            FakeTab("u2"),
            FakeTab("u3")
        )
        val reordered = TabManager.reorderByIds(
            tabs,
            orderedIds = listOf("u3", "p2", "u1", "p1", "u2"),
            idOf = { it.id },
            isPinned = { it.pinned }
        )
        // Drag order preserved within each group; pinned stays a front prefix.
        assertEquals(listOf("p2", "p1", "u3", "u1", "u2"), reordered.map { it.id })
    }

    @Test
    fun reorderByIds_ignoresUnknownAndAppendsMissingTabs() {
        val tabs = listOf(FakeTab("a"), FakeTab("b"), FakeTab("c"))
        val reordered = TabManager.reorderByIds(
            tabs,
            orderedIds = listOf("c", "ghost", "a"),
            idOf = { it.id },
            isPinned = { it.pinned }
        )
        assertEquals(listOf("c", "a", "b"), reordered.map { it.id })
    }

    @Test
    fun desktopViewportAndUserAgentOverride_forceDesktopViewportAtAnyWidthAndNativeStealth() {
        assertEquals(
            GeckoSessionSettings.VIEWPORT_MODE_DESKTOP,
            TabManager.resolveDesktopViewportMode(desktopMode = true)
        )
        assertEquals(
            GeckoSessionSettings.VIEWPORT_MODE_MOBILE,
            TabManager.resolveDesktopViewportMode(desktopMode = false)
        )

        // NATIVE_STEALTH_LINUX enforces coherent Linux x86_64 C++ Navigator + WorkerNavigator prefs
        // so Dedicated WebWorkers never leak "Android; Mobile" while window reports Desktop Linux.
        val expectedLinuxProfile = TabManager.DesktopIdentityProfile(
            userAgent = "Mozilla/5.0 (X11; Linux x86_64; rv:161.0) Gecko/20100101 Firefox/161.0",
            appVersion = "5.0 (X11)",
            platform = "Linux x86_64",
            oscpu = "Linux x86_64"
        )
        assertEquals(
            expectedLinuxProfile,
            TabManager.resolveDesktopIdentityProfile(
                desktopMode = true,
                stealthModeEnabled = true,
                firefoxVersion = "161.0",
                primaryAbi = "x86_64"
            )
        )
        assertEquals(
            expectedLinuxProfile,
            TabManager.resolveDesktopIdentityProfile(
                desktopMode = true,
                stealthModeEnabled = true,
                firefoxVersion = "161.0",
                primaryAbi = "arm64-v8a"
            )
        )
        assertEquals(
            expectedLinuxProfile.userAgent,
            TabManager.resolveDesktopUserAgentOverride(
                desktopMode = true,
                stealthModeEnabled = true,
                firefoxVersion = "161.0",
                primaryAbi = "arm64-v8a"
            )
        )
        // Explicit Linux x86_64 Desktop preset provides coherent x86_64 desktop identity
        assertEquals(
            TabManager.DesktopIdentityProfile(
                userAgent = "Mozilla/5.0 (X11; Linux x86_64; rv:161.0) Gecko/20100101 Firefox/161.0",
                appVersion = "5.0 (X11)",
                platform = "Linux x86_64",
                oscpu = "Linux x86_64"
            ),
            TabManager.resolveDesktopIdentityProfile(
                desktopMode = true,
                stealthModeEnabled = true,
                firefoxVersion = "161.0",
                primaryAbi = "arm64-v8a",
                identityPreset = com.dextop.rust.adblock.IdentityProfilePreset.DESKTOP_LINUX_X64
            )
        )
        // FingerprintingMode.OFF clears even explicit desktop identity overrides
        org.junit.Assert.assertNull(
            TabManager.resolveDesktopUserAgentOverride(
                desktopMode = true,
                stealthModeEnabled = true,
                firefoxVersion = "161.0",
                primaryAbi = "arm64-v8a",
                identityPreset = com.dextop.rust.adblock.IdentityProfilePreset.DESKTOP_WINDOWS_11,
                fingerprintingMode = com.dextop.rust.adblock.FingerprintingMode.OFF
            )
        )
        assertNull(
            TabManager.resolveDesktopIdentityProfile(
                desktopMode = false,
                stealthModeEnabled = true,
                firefoxVersion = "161.0",
                primaryAbi = "arm64-v8a"
            )
        )
        assertNull(
            TabManager.resolveDesktopUserAgentOverride(
                desktopMode = false,
                stealthModeEnabled = false,
                firefoxVersion = "161.0",
                primaryAbi = "arm64-v8a"
            )
        )
        assertEquals(
            TabManager.DesktopIdentityProfile(
                userAgent = "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:161.0) Gecko/20100101 Firefox/161.0",
                appVersion = "5.0 (Windows)",
                platform = "Win32",
                oscpu = "Windows NT 10.0; Win64; x64"
            ),
            TabManager.resolveDesktopIdentityProfile(
                desktopMode = true,
                stealthModeEnabled = false,
                firefoxVersion = "161.0",
                primaryAbi = "arm64-v8a"
            )
        )
        assertEquals(
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:161.0) Gecko/20100101 Firefox/161.0",
            TabManager.resolveDesktopUserAgentOverride(
                desktopMode = true,
                stealthModeEnabled = false,
                firefoxVersion = "161.0",
                primaryAbi = "arm64-v8a"
            )
        )
    }

    @Test
    fun shouldAutoSyncTab_neverOverwritesManualDesktopOverride() {
        org.junit.Assert.assertFalse(
            TabManager.shouldAutoSyncTab(
                hasManualOverride = true,
                tabDesktopMode = true,
                targetDesktopMode = false
            )
        )
        org.junit.Assert.assertTrue(
            TabManager.shouldAutoSyncTab(
                hasManualOverride = false,
                tabDesktopMode = true,
                targetDesktopMode = false
            )
        )
        org.junit.Assert.assertFalse(
            TabManager.shouldAutoSyncTab(
                hasManualOverride = false,
                tabDesktopMode = true,
                targetDesktopMode = true
            )
        )
    }

    @Test
    fun crashRecoveryCircuitBreaker_tripsOnRapidRepeatCrash() {
        assertTrue(TabManager.shouldAutoRecoverCrash(previousCrashCountInWindow = 0, elapsedSinceLastCrashMs = Long.MAX_VALUE))
        assertFalse(TabManager.shouldAutoRecoverCrash(previousCrashCountInWindow = 1, elapsedSinceLastCrashMs = 2_000L))
        assertTrue(TabManager.shouldAutoRecoverCrash(previousCrashCountInWindow = 2, elapsedSinceLastCrashMs = 20_000L))
    }

    @Test
    fun popupBurstGuard_throttlesRapidWindowSpam() {
        val now = 10_000L
        assertFalse(TabManager.shouldThrottlePopupBurst(listOf(8_500L), now))
        assertTrue(TabManager.shouldThrottlePopupBurst(listOf(8_500L, 9_200L), now))
        assertFalse(TabManager.shouldThrottlePopupBurst(listOf(1_000L, 2_000L, 9_500L), now))
    }

    @Test
    fun newSessionPopupGuard_exemptsGoogleSignInPopups() {
        val now = 10_000L
        val burst = listOf(8_500L, 9_200L)
        // The user's explicit "Sign in with Google" popup must survive a
        // burst of ad popups from the same page...
        assertFalse(
            TabManager.shouldThrottleNewSessionPopup(
                "https://accounts.google.com/o/oauth2/v2/auth?client_id=x",
                burst,
                now
            )
        )
        // ...while ordinary script popups are still throttled in a burst.
        assertTrue(
            TabManager.shouldThrottleNewSessionPopup("https://ads.example.com/popup", burst, now)
        )
        // Lookalike hosts do not get the exemption.
        assertTrue(
            TabManager.shouldThrottleNewSessionPopup(
                "https://accounts.google.com.evil.com/auth",
                burst,
                now
            )
        )
        assertTrue(TabManager.shouldThrottleNewSessionPopup(null, burst, now))
    }

    @Test
    fun loadErrorHtml_escapesXssAndExplainsHttpsOnly() {
        val html = TabManager.buildLoadErrorHtml(
            uri = """https://example.com/?q="><script>alert(1)</script>""",
            errorCode = WebRequestError.ERROR_HTTPS_ONLY,
            errorCategory = WebRequestError.ERROR_CATEGORY_SECURITY
        )
        assertTrue(html.contains("HTTPS-Only Protection Blocked This Page"))
        assertFalse(html.contains("<script>alert(1)</script>"))
        assertTrue(html.contains("&lt;script&gt;alert(1)&lt;/script&gt;"))

        val unsafeJs = TabManager.buildLoadErrorHtml(
            uri = "javascript:alert(1)",
            errorCode = WebRequestError.ERROR_UNKNOWN_HOST,
            errorCategory = WebRequestError.ERROR_CATEGORY_NETWORK
        )
        assertFalse(unsafeJs.contains("""href="javascript:"""))
    }

    @Test
    fun resolveEffectiveDesktopMode_isolatesEnvironmentsAndHonorsSiteOverride() {
        val prefAuto = com.dextop.rust.dex.DesktopModePreference.AUTO_DEX
        val prefDesktop = com.dextop.rust.dex.DesktopModePreference.ALWAYS_DESKTOP
        val prefMobile = com.dextop.rust.dex.DesktopModePreference.MOBILE

        // DeX monitor with no DeX-specific override renders desktop even with stale mobile record.
        assertTrue(TabManager.resolveEffectiveDesktopMode(prefAuto, isDesktopEnv = true, scopedChoice = null, recordIsDesktop = false))
        assertTrue(TabManager.resolveEffectiveDesktopMode(prefDesktop, isDesktopEnv = true, scopedChoice = null, recordIsDesktop = false))
        // Explicit scoped choice overrides global pref in its own environment.
        assertFalse(TabManager.resolveEffectiveDesktopMode(prefDesktop, isDesktopEnv = false, scopedChoice = false, recordIsDesktop = true))
        assertFalse(TabManager.resolveEffectiveDesktopMode(prefAuto, isDesktopEnv = true, scopedChoice = false, recordIsDesktop = true))
        // Phone under AUTO_DEX ignores stale desktop record.
        assertFalse(TabManager.resolveEffectiveDesktopMode(prefAuto, isDesktopEnv = false, scopedChoice = null, recordIsDesktop = true))
        // Global MOBILE pref stays mobile without override.
        assertFalse(TabManager.resolveEffectiveDesktopMode(prefMobile, isDesktopEnv = true, scopedChoice = null, recordIsDesktop = true))
        // Per-site override takes highest precedence over both scoped and global choices.
        assertFalse(
            TabManager.resolveEffectiveDesktopMode(
                preference = prefDesktop,
                isDesktopEnv = true,
                scopedChoice = true,
                recordIsDesktop = true,
                siteOverride = false
            )
        )
        assertTrue(
            TabManager.resolveEffectiveDesktopMode(
                preference = prefMobile,
                isDesktopEnv = false,
                scopedChoice = false,
                recordIsDesktop = false,
                siteOverride = true
            )
        )
    }

    @Test
    fun updateHealBlankLocationGuardProtectsSavedUrlUntilRealNavigation() {
        assertTrue(TabManager.shouldArmUpdateHealBlankGuard(skipActiveStateRestore = true, savedUrl = "https://example.com"))
        assertFalse(TabManager.shouldArmUpdateHealBlankGuard(skipActiveStateRestore = false, savedUrl = "https://example.com"))
        assertFalse(TabManager.shouldArmUpdateHealBlankGuard(skipActiveStateRestore = true, savedUrl = "about:blank"))
        assertFalse(TabManager.shouldArmUpdateHealBlankGuard(skipActiveStateRestore = true, savedUrl = "  "))

        assertEquals(true to false, TabManager.evaluateBlankLocationGuard("t1", "t1", "about:blank"))
        assertEquals(true to false, TabManager.evaluateBlankLocationGuard("t1", "t1", ""))
        assertEquals(false to true, TabManager.evaluateBlankLocationGuard("t1", "t1", "https://example.com/loaded"))
        assertEquals(false to false, TabManager.evaluateBlankLocationGuard("t1", "other", "about:blank"))
        assertEquals(false to false, TabManager.evaluateBlankLocationGuard(null, "t1", "about:blank"))
    }

    @Test
    fun resolveMouseBackForwardAction_mouseKeysNavigateAndNeverFinish() {
        fun resolve(
            keyCode: Int = KeyEvent.KEYCODE_BACK,
            isMouseSource: Boolean = true,
            repeatCount: Int = 0,
            canGoBack: Boolean = false,
            canGoForward: Boolean = false,
            isLoading: Boolean = false,
            hasOverlayUi: Boolean = false,
            isKeyUp: Boolean = false
        ) = TabManager.resolveMouseBackForwardAction(
            keyCode = keyCode,
            isMouseSource = isMouseSource,
            repeatCount = repeatCount,
            canGoBack = canGoBack,
            canGoForward = canGoForward,
            isLoading = isLoading,
            hasOverlayUi = hasOverlayUi,
            isKeyUp = isKeyUp
        )

        // History available -> navigate.
        assertEquals(MouseBackForwardAction.NAVIGATE_BACK, resolve(canGoBack = true))
        assertEquals(
            MouseBackForwardAction.NAVIGATE_FORWARD,
            resolve(keyCode = KeyEvent.KEYCODE_FORWARD, canGoForward = true)
        )
        // Stack bottom, not loading -> consumed no-op (must never finish).
        assertEquals(MouseBackForwardAction.CONSUME_NOOP, resolve())
        assertEquals(
            MouseBackForwardAction.CONSUME_NOOP,
            resolve(keyCode = KeyEvent.KEYCODE_FORWARD)
        )
        // Stale mirror during load -> attempt navigation; Gecko no-ops at bottom.
        assertEquals(MouseBackForwardAction.NAVIGATE_BACK, resolve(isLoading = true))
        // Held button: repeats are swallowed even with history available.
        assertEquals(
            MouseBackForwardAction.CONSUME_NOOP,
            resolve(repeatCount = 3, canGoBack = true)
        )
        // Overlay UI takes precedence over navigation.
        assertEquals(
            MouseBackForwardAction.DISMISS_OVERLAY,
            resolve(hasOverlayUi = true, canGoBack = true)
        )
        // Repeats are consumed before overlay handling, so a held button
        // cannot repeatedly dismiss stacked overlays either.
        assertEquals(
            MouseBackForwardAction.CONSUME_NOOP,
            resolve(repeatCount = 1, hasOverlayUi = true, canGoBack = true)
        )
        // The key-up half of a handled mouse press is swallowed with its
        // key-down, whatever the history/overlay state, so the UP event can
        // never re-trigger navigation through the system-back callback.
        assertEquals(
            MouseBackForwardAction.CONSUME_NOOP,
            resolve(isKeyUp = true, canGoBack = true)
        )
        assertEquals(
            MouseBackForwardAction.CONSUME_NOOP,
            resolve(isKeyUp = true, hasOverlayUi = true, canGoBack = true)
        )
        assertEquals(
            MouseBackForwardAction.CONSUME_NOOP,
            resolve(keyCode = KeyEvent.KEYCODE_FORWARD, isKeyUp = true, canGoForward = true)
        )
        // Non-mouse key-ups still pass through (system back keeps working).
        assertEquals(
            MouseBackForwardAction.PASS_THROUGH,
            resolve(isKeyUp = true, isMouseSource = false, canGoBack = true)
        )
        // Non-mouse sources and unrelated keys pass through untouched.
        assertEquals(
            MouseBackForwardAction.PASS_THROUGH,
            resolve(isMouseSource = false, canGoBack = true)
        )
        assertEquals(
            MouseBackForwardAction.PASS_THROUGH,
            resolve(keyCode = KeyEvent.KEYCODE_A, canGoBack = true)
        )
    }

    @Test
    fun mouseNavCoalescingAndHistoryTraversalGuards() {
        // Same direction within bounce/dual-event window is coalesced.
        org.junit.Assert.assertTrue(
            TabManager.shouldCoalesceMouseNav(
                lastAtMs = 1_000L,
                nowMs = 1_080L,
                lastDir = HistoryNavDirection.BACK,
                dir = HistoryNavDirection.BACK
            )
        )
        // Same direction after window expires is allowed.
        assertFalse(
            TabManager.shouldCoalesceMouseNav(
                lastAtMs = 1_000L,
                nowMs = 1_250L,
                lastDir = HistoryNavDirection.BACK,
                dir = HistoryNavDirection.BACK
            )
        )
        // Reversing direction (BACK -> FORWARD) is never suppressed.
        assertFalse(
            TabManager.shouldCoalesceMouseNav(
                lastAtMs = 1_000L,
                nowMs = 1_020L,
                lastDir = HistoryNavDirection.BACK,
                dir = HistoryNavDirection.FORWARD
            )
        )

        // DesktopUrlRewriter skips during active Back/Forward traversal only.
        org.junit.Assert.assertTrue(
            TabManager.shouldSkipDesktopRewriteForHistoryNav(
                pendingDir = HistoryNavDirection.BACK,
                pendingAtMs = 2_000L,
                nowMs = 2_500L
            )
        )
        assertFalse(
            TabManager.shouldSkipDesktopRewriteForHistoryNav(
                pendingDir = HistoryNavDirection.BACK,
                pendingAtMs = 2_000L,
                nowMs = 6_000L
            )
        )
        assertFalse(
            TabManager.shouldSkipDesktopRewriteForHistoryNav(
                pendingDir = null,
                pendingAtMs = 0L,
                nowMs = 2_500L
            )
        )

        // Do not force canGoBack = true while traversing BACK.
        assertFalse(
            TabManager.shouldForceCanGoBackOnNav(
                pendingDir = HistoryNavDirection.BACK,
                pendingAtMs = 3_000L,
                nowMs = 3_400L
            )
        )
        org.junit.Assert.assertTrue(
            TabManager.shouldForceCanGoBackOnNav(
                pendingDir = HistoryNavDirection.FORWARD,
                pendingAtMs = 3_000L,
                nowMs = 3_400L
            )
        )
        org.junit.Assert.assertTrue(
            TabManager.shouldForceCanGoBackOnNav(
                pendingDir = null,
                pendingAtMs = 0L,
                nowMs = 3_400L
            )
        )

        // Sanitized log helper never exposes query strings or private URLs.
        assertEquals("[private]", TabManager.sanitizeNavUrlForLog("https://github.com/secret?token=abc", true))
        assertEquals("https://github.com", TabManager.sanitizeNavUrlForLog("https://github.com/owner/repo?tab=issues", false))
    }
}
