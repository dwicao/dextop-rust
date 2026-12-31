package com.dextop.rust.ui

import com.dextop.rust.data.TabGroup
import com.dextop.rust.dex.DexEnvironment
import com.dextop.rust.dex.SidebarTabMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class SidebarTabAdapterTest {

    private fun tabItem(
        id: String,
        active: Boolean = false,
        group: TabGroup? = null,
    ) = TabStripAdapter.TabUiItem(
        id = id,
        title = "Tab $id",
        favicon = null,
        isPrivate = false,
        isPinned = false,
        isActive = active,
        url = "https://example.com/$id",
        groupColorHex = group?.colorHex,
        groupName = group?.name,
    )

    private fun newAdapter() = SidebarTabAdapter(
        isPinnedGrid = false,
        onSelectTab = {},
        onCloseTab = {},
        onTabContextMenu = { _, _ -> },
    ).apply { skipObserverNotifyForTests = true }

    @Test
    fun buildRowsEmitsGroupHeadersAndKeepsActiveTabWhenCollapsed() {
        val gOpen = TabGroup(id = "g1", name = "Work", colorHex = "#2563EB", collapsed = false)
        val gClosed = TabGroup(id = "g2", name = "Research", colorHex = "#16A34A", collapsed = true)

        val items = listOf(
            tabItem("a"),
            tabItem("b", group = gOpen),
            tabItem("c", group = gOpen),
            tabItem("d", group = gClosed),
            tabItem("e", active = true, group = gClosed),
            tabItem("f"),
        )
        val groupIds = mapOf(
            "a" to null,
            "b" to "g1",
            "c" to "g1",
            "d" to "g2",
            "e" to "g2",
            "f" to null,
        )

        val rows = SidebarTabAdapter.buildRowsFromItems(items, listOf(gOpen, gClosed), groupIds)
        assertEquals(
            listOf(
                "tab:a",
                "group:g1",
                "tab:b",
                "tab:c",
                "group:g2",
                "tab:e",
                "tab:f",
            ),
            rows.map { it.stableKey }
        )

        val closedHeader = rows[4] as SidebarTabAdapter.SidebarRow.GroupHeader
        assertEquals(2, closedHeader.memberCount)
        assertTrue(closedHeader.hasActiveTab)

        val openHeader = rows[1] as SidebarTabAdapter.SidebarRow.GroupHeader
        assertEquals(2, openHeader.memberCount)
        assertFalse(openHeader.hasActiveTab)
    }

    @Test
    fun dragReorderSkipsGroupHeadersAndPreservesShiftSemantics() {
        val gOpen = TabGroup(id = "g1", name = "Docs", colorHex = "#2563EB", collapsed = false)
        val rows = SidebarTabAdapter.buildRowsFromItems(
            items = listOf(
                tabItem("a", group = gOpen),
                tabItem("b", group = gOpen),
                tabItem("c"),
            ),
            groups = listOf(gOpen),
            groupIdsByTabId = mapOf("a" to "g1", "b" to "g1", "c" to null)
        )
        val adapter = newAdapter()
        adapter.submitList(rows)

        adapter.beginDragSession()
        // Cannot drag or target the GroupHeader at index 0.
        assertFalse(adapter.isTabRow(0))
        assertFalse(adapter.swapDuringDrag(0, 2))
        assertFalse(adapter.swapDuringDrag(2, 0))

        // Reorder tabs [a, b, c] -> [c, a, b] across positions 1..3.
        assertTrue(adapter.swapDuringDrag(3, 1))
        val dropped = adapter.endDragSession()
        assertEquals(listOf("c", "a", "b"), dropped)
    }

    @Test
    fun sidebarPolicyFallbackIsStrictlyDexOnly() {
        assertFalse(
            DexEnvironment.shouldUseSidebarTabs(
                mode = SidebarTabMode.SIDEBAR,
                isSamsungDex = false,
                isDeskUiMode = false,
                isInCaptionBarMode = false,
                hideAllChrome = false,
                bottomOmniboxMode = false
            )
        )
        assertTrue(
            DexEnvironment.shouldUseSidebarTabs(
                mode = SidebarTabMode.COMPACT,
                isSamsungDex = false,
                isDeskUiMode = false,
                isInCaptionBarMode = true,
                hideAllChrome = false,
                bottomOmniboxMode = false
            )
        )
        assertFalse(
            DexEnvironment.shouldUseSidebarTabs(
                mode = SidebarTabMode.SIDEBAR,
                isSamsungDex = true,
                isDeskUiMode = true,
                isInCaptionBarMode = true,
                hideAllChrome = true,
                bottomOmniboxMode = false
            )
        )
        assertEquals(180, DexEnvironment.clampSidebarWidthDp(100))
        assertEquals(236, DexEnvironment.clampSidebarWidthDp(0))
        assertEquals(340, DexEnvironment.clampSidebarWidthDp(900))
        assertEquals(5, DexEnvironment.computePinnedGridSpan(236))
    }

    @Test
    fun browserActivityWiresSidebarCaptionGeometryAndSinglePanel() {
        val layoutFile = listOf(
            File("src/main/res/layout/activity_browser.xml"),
            File("app/src/main/res/layout/activity_browser.xml")
        ).firstOrNull { it.isFile } ?: error("Could not locate activity_browser.xml")
        val xml = layoutFile.readText()
        assertTrue(xml.contains("android:id=\"@+id/btnSidebarToggle\""))
        assertTrue(xml.contains("android:id=\"@+id/tabSidebarPanel\""))
        assertTrue(xml.contains("android:id=\"@+id/sidebarLayoutSpacerStart\""))
        assertTrue(xml.contains("android:id=\"@+id/sidebarLayoutSpacerEnd\""))

        val browserActivityFile = listOf(
            File("src/main/java/com/dextop/rust/ui/BrowserActivity.kt"),
            File("app/src/main/java/com/dextop/rust/ui/BrowserActivity.kt")
        ).firstOrNull { it.isFile } ?: error("Could not locate BrowserActivity.kt")
        val kt = browserActivityFile.readText()
        assertTrue(kt.contains("navCaptionActionButtons"))
        assertTrue(kt.contains("applyCaptionBarGeometry()"))
        assertTrue(kt.contains("sidebarUiController.handleScrollEvent(ev)"))
        assertTrue(kt.contains("sidebarUiController.handlePointerMotion(ev)"))
        val scrollIdx = kt.indexOf("sidebarUiController.handleScrollEvent(ev)")
        val superIdx = kt.indexOf("super.dispatchGenericMotionEvent(ev)")
        assertTrue("handleScrollEvent must run before super.dispatchGenericMotionEvent", scrollIdx in 0 until superIdx)
    }

    @Test
    fun scrollRoutingAndPinnedHeightCapBehaveCorrectly() {
        assertTrue(SidebarUiController.containsPoint(10, 20, 200, 400, 10f, 20f))
        assertTrue(SidebarUiController.containsPoint(10, 20, 200, 400, 209.9f, 419.9f))
        assertFalse(SidebarUiController.containsPoint(10, 20, 200, 400, 210f, 50f))
        assertFalse(SidebarUiController.containsPoint(10, 20, 0, 400, 10f, 20f))

        // Wheel down (negative AXIS_VSCROLL) yields positive dy; wheel up yields negative dy.
        assertEquals(64, SidebarUiController.computeWheelScrollDy(-1f, 64))
        assertEquals(-64, SidebarUiController.computeWheelScrollDy(1f, 64))
        assertEquals(1, SidebarUiController.computeWheelScrollDy(-0.005f, 64))
        assertEquals(-1, SidebarUiController.computeWheelScrollDy(0.005f, 64))
        assertEquals(0, SidebarUiController.computeWheelScrollDy(0f, 64))

        assertEquals(
            SidebarUiController.ScrollTarget.NONE,
            SidebarUiController.resolveScrollTarget(insidePanel = false, insidePinned = false, pinnedVisible = true)
        )
        assertEquals(
            SidebarUiController.ScrollTarget.PINNED,
            SidebarUiController.resolveScrollTarget(insidePanel = true, insidePinned = true, pinnedVisible = true)
        )
        assertEquals(
            SidebarUiController.ScrollTarget.TABS,
            SidebarUiController.resolveScrollTarget(insidePanel = true, insidePinned = true, pinnedVisible = false)
        )
        assertEquals(
            SidebarUiController.ScrollTarget.TABS,
            SidebarUiController.resolveScrollTarget(insidePanel = true, insidePinned = false, pinnedVisible = true)
        )

        // Small pinned list stays WRAP_CONTENT.
        assertEquals(
            SidebarUiController.WRAP_CONTENT_PX,
            SidebarUiController.computePinnedSectionHeightPx(
                panelHeightPx = 900,
                chromeHeightPx = 90,
                pinnedCount = 4,
                spanCount = 4,
                rowHeightPx = 38,
                unpinnedCount = 12,
                minTabsHeightPx = 96,
                minPinnedHeightPx = 76
            )
        )
        // Large compact pinned stack is capped (~38% of panel) so open tabs keep scrolling space.
        assertEquals(
            342,
            SidebarUiController.computePinnedSectionHeightPx(
                panelHeightPx = 900,
                chromeHeightPx = 120,
                pinnedCount = 20,
                spanCount = 1,
                rowHeightPx = 38,
                unpinnedCount = 15,
                minTabsHeightPx = 96,
                minPinnedHeightPx = 76
            )
        )
    }

    @Test
    fun hoverCloseButtonPreWheelSyncAndCompactAlignment() {
        assertFalse(SidebarTabAdapter.shouldShowCloseButton(isActive = false, isHovered = false))
        assertTrue(SidebarTabAdapter.shouldShowCloseButton(isActive = true, isHovered = false))
        assertTrue(SidebarTabAdapter.shouldShowCloseButton(isActive = false, isHovered = true))

        val adapter = newAdapter()
        adapter.submitList(
            SidebarTabAdapter.buildRowsFromItems(
                items = listOf(tabItem("a"), tabItem("b")),
                groups = emptyList(),
                groupIdsByTabId = emptyMap()
            )
        )
        assertEquals(null, adapter.currentHoveredTabId())
        adapter.setHoveredTabId("a")
        assertEquals("a", adapter.currentHoveredTabId())
        adapter.setHoveredTabId("a") // idempotent no-op
        assertEquals("a", adapter.currentHoveredTabId())
        adapter.setHoveredTabId("b")
        assertEquals("b", adapter.currentHoveredTabId())
        adapter.setHoveredTabId(null)
        assertEquals(null, adapter.currentHoveredTabId())

        // Pre-wheel hover sync triggers on first wheel or >= threshold jump, skips tiny jitter.
        assertTrue(BrowserActivity.shouldSyncHoverBeforeWheel(false, 0f, 0f, 100f, 200f, 8f))
        assertFalse(BrowserActivity.shouldSyncHoverBeforeWheel(true, 100f, 200f, 103f, 204f, 8f))
        assertTrue(BrowserActivity.shouldSyncHoverBeforeWheel(true, 100f, 200f, 108f, 200f, 8f))
        assertTrue(BrowserActivity.shouldSyncHoverBeforeWheel(true, 900f, 400f, 150f, 400f, 8f))

        // Static guards: no child-fighting root.setOnHoverListener, and compact tiles match pinned width/padding.
        val adapterFile = listOf(
            File("src/main/java/com/dextop/rust/ui/SidebarTabAdapter.kt"),
            File("app/src/main/java/com/dextop/rust/ui/SidebarTabAdapter.kt")
        ).firstOrNull { it.isFile } ?: error("Could not locate SidebarTabAdapter.kt")
        assertFalse(
            "SidebarTabAdapter must not use root.setOnHoverListener (causes close button flicker)",
            adapterFile.readText().contains("root.setOnHoverListener")
        )

        val compactFile = listOf(
            File("src/main/res/layout/item_sidebar_tab_compact.xml"),
            File("app/src/main/res/layout/item_sidebar_tab_compact.xml")
        ).firstOrNull { it.isFile } ?: error("Could not locate item_sidebar_tab_compact.xml")
        val compactXml = compactFile.readText()
        assertTrue(compactXml.contains("android:layout_width=\"match_parent\""))
        assertTrue(compactXml.contains("android:layout_width=\"18dp\""))
        assertTrue(compactXml.contains("android:scaleType=\"fitCenter\""))
    }
}
