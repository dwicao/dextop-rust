package com.dextop.rust.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GeckoPromptHelperTest {

    private data class FakeChoice(
        val label: String,
        val items: List<FakeChoice>? = null,
        val disabled: Boolean = false,
        val separator: Boolean = false,
        val selected: Boolean = false
    )

    @Test
    fun flattenChoicesHandlesOptgroupsSeparatorsAndDisabledItems() {
        val tree = listOf(
            FakeChoice(label = "Top", selected = true),
            FakeChoice(label = "", separator = true),
            FakeChoice(
                label = "Group A",
                items = listOf(
                    FakeChoice(label = "Child 1"),
                    FakeChoice(label = "Child Disabled", disabled = true, selected = true),
                    FakeChoice(
                        label = "Nested Group",
                        items = listOf(
                            FakeChoice(label = "Deep", selected = true)
                        )
                    )
                )
            ),
            FakeChoice(label = "Tail")
        )

        val flat = GeckoPromptHelper.flattenChoices(
            choices = tree,
            labelOf = { it.label },
            childrenOf = { it.items },
            isDisabled = { it.disabled },
            isSeparator = { it.separator },
            isSelected = { it.selected }
        )

        assertEquals(8, flat.size)

        assertEquals("Top", flat[0].displayLabel)
        assertTrue(flat[0].isSelectable)
        assertTrue(flat[0].isSelected)
        assertEquals(0, flat[0].depth)

        assertTrue(flat[1].isSeparator)
        assertFalse(flat[1].isSelectable)
        assertNull(flat[1].item)

        assertEquals("Group A", flat[2].displayLabel)
        assertFalse(flat[2].isSelectable)
        assertNull(flat[2].item)

        assertEquals("    Child 1", flat[3].displayLabel)
        assertTrue(flat[3].isSelectable)
        assertEquals(1, flat[3].depth)

        assertEquals("    Child Disabled", flat[4].displayLabel)
        assertFalse(flat[4].isSelectable)
        assertFalse(flat[4].isSelected)

        assertEquals("    Nested Group", flat[5].displayLabel)
        assertFalse(flat[5].isSelectable)
        assertNull(flat[5].item)

        assertEquals("        Deep", flat[6].displayLabel)
        assertTrue(flat[6].isSelectable)
        assertTrue(flat[6].isSelected)
        assertEquals(2, flat[6].depth)

        assertEquals("Tail", flat.last().displayLabel)
    }

    @Test
    fun isBlockedAppSandboxPathUsesExactPrefixesWithoutFalsePositives() {
        val pkg = "com.dextop.rust"
        val dataDir = "/data/user/0/$pkg"

        // Blocked internal paths
        assertTrue(GeckoPromptHelper.isBlockedAppSandboxPath("/data/user/0/$pkg", dataDir, pkg))
        assertTrue(GeckoPromptHelper.isBlockedAppSandboxPath("/data/user/0/$pkg/shared_prefs/a.xml", dataDir, pkg))
        assertTrue(GeckoPromptHelper.isBlockedAppSandboxPath("/data/data/$pkg/databases/db", dataDir, pkg))
        assertTrue(GeckoPromptHelper.isBlockedAppSandboxPath("/data/user/10/$pkg/files/secret", dataDir, pkg))
        assertTrue(GeckoPromptHelper.isBlockedAppSandboxPath("/data/user_de/0/$pkg/cache/x", dataDir, pkg))

        // Allowed external paths mentioning the package name as a folder segment
        assertFalse(
            GeckoPromptHelper.isBlockedAppSandboxPath(
                "/storage/emulated/0/Download/$pkg/file.torrent",
                dataDir,
                pkg
            )
        )
        assertFalse(
            GeckoPromptHelper.isBlockedAppSandboxPath(
                "/data/user/0/$pkg.other/files/a.txt",
                dataDir,
                pkg
            )
        )
        assertFalse(
            GeckoPromptHelper.isBlockedAppSandboxPath(
                "/data/data/${pkg}_backup/files/a.txt",
                dataDir,
                pkg
            )
        )
    }
}
