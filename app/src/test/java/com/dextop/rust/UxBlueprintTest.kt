package com.dextop.rust

import com.dextop.rust.adblock.AdblockManager
import com.dextop.rust.data.BoostTintPreset
import com.dextop.rust.data.CollectionItem
import com.dextop.rust.data.QuickNote
import com.dextop.rust.data.ResearchCollection
import com.dextop.rust.data.SiteBoostConfig
import com.dextop.rust.data.SwipeGestureAction
import com.dextop.rust.data.ThemeStylePreset
import com.dextop.rust.ui.CommandPaletteDialog
import com.dextop.rust.ui.CommandPaletteEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class UxBlueprintTest {

    @Test
    fun customCosmeticRuleKeyIsStrictlyIsolatedFromBlockedDomainsKey() {
        assertNotEquals(AdblockManager.KEY_CUSTOM_RULES, AdblockManager.KEY_CUSTOM_COSMETIC_RULES)
        assertEquals("custom_blocked_domains", AdblockManager.KEY_CUSTOM_RULES)
        assertEquals("custom_cosmetic_rules", AdblockManager.KEY_CUSTOM_COSMETIC_RULES)
    }

    @Test
    fun themeAndSwipeEnumsFallBackSafely() {
        assertEquals(ThemeStylePreset.CLASSIC, ThemeStylePreset.fromStored("unknown"))
        assertEquals(ThemeStylePreset.OLED_BLACK, ThemeStylePreset.fromStored("oled_black"))
        assertEquals(ThemeStylePreset.SOFT_GLASSY, ThemeStylePreset.fromStored("SOFT_GLASSY"))

        assertEquals(
            SwipeGestureAction.TAB_HUB,
            SwipeGestureAction.fromStored("nope", SwipeGestureAction.TAB_HUB)
        )
        assertEquals(
            SwipeGestureAction.COMMAND_PALETTE,
            SwipeGestureAction.fromStored("COMMAND_PALETTE", SwipeGestureAction.DISABLED)
        )
    }

    @Test
    fun siteBoostConfigNormalizesCapsAndRoundTripsJson() {
        assertTrue(SiteBoostConfig().isDefault)
        val raw = SiteBoostConfig(
            fontZoomPct = 999,
            tintPreset = BoostTintPreset.SEPIA,
            hideBanners = true,
            customCss = "x".repeat(12_000)
        )
        val norm = raw.normalized()
        assertFalse(norm.isDefault)
        assertEquals(150, norm.fontZoomPct)
        assertEquals(SiteBoostConfig.MAX_CUSTOM_CSS_LEN, norm.customCss.length)

        val decoded = SiteBoostConfig.fromJson(norm.toJson())
        assertEquals(150, decoded.fontZoomPct)
        assertEquals(BoostTintPreset.SEPIA, decoded.tintPreset)
        assertTrue(decoded.hideBanners)
        assertEquals(SiteBoostConfig.MAX_CUSTOM_CSS_LEN, decoded.customCss.length)
    }

    @Test
    fun quickNoteAndCollectionRoundTripJson() {
        val note = QuickNote(id = "n1", text = "Check docs", url = "https://example.com", createdAtMs = 42L)
        val decodedNote = QuickNote.fromJson(note.toJson())
        assertEquals(note, decodedNote)

        val col = ResearchCollection(
            id = "c1",
            name = "Reading",
            items = listOf(CollectionItem(id = "i1", title = "Home", url = "https://example.com", note = "ref"))
        )
        assertEquals(col, ResearchCollection.fromJson(col.toJson()))
    }

    @Test
    fun commandPaletteRanksEntriesCorrectly() {
        val entries = listOf(
            CommandPaletteEntry("ACTION", "History", "Ctrl+H") {},
            CommandPaletteEntry("ACTION", "Fire Burn Tabs & Data", "Wipe active profile") {},
            CommandPaletteEntry("ACTION", "Hide Distracting Items", "Element Zapper") {}
        )
        assertEquals(listOf(0, 1), CommandPaletteDialog.rankIndices(entries, "", maxResults = 2))
        assertEquals(listOf(1), CommandPaletteDialog.rankIndices(entries, "fire"))
        assertEquals(listOf(2), CommandPaletteDialog.rankIndices(entries, "zapper"))
        assertTrue(CommandPaletteDialog.rankIndices(entries, "nonexistentxyz").isEmpty())
    }
}
