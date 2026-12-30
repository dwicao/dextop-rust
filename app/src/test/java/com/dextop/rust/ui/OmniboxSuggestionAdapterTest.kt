package com.dextop.rust.ui

import com.dextop.rust.data.OmniboxSuggestion
import com.dextop.rust.data.SuggestionSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class OmniboxSuggestionAdapterTest {

    private fun s(id: String) = OmniboxSuggestion(
        title = "Title $id",
        url = "https://example.com/$id",
        source = SuggestionSource.HISTORY
    )

    @Test
    fun submitMoveSelectionAndClearBehaveCleanly() {
        val adapter = OmniboxSuggestionAdapter(onSelect = {}).apply {
            skipObserverNotifyForTests = true
        }
        assertNull(adapter.moveSelection(1))

        adapter.submit(listOf(s("a"), s("b"), s("c")))
        assertEquals(3, adapter.itemCount)
        assertNull(adapter.currentSelected())

        assertEquals("https://example.com/a", adapter.moveSelection(1)?.url)
        assertEquals("https://example.com/b", adapter.moveSelection(1)?.url)
        assertEquals("https://example.com/c", adapter.moveSelection(5)?.url)
        assertEquals("https://example.com/b", adapter.moveSelection(-1)?.url)
        assertEquals("https://example.com/a", adapter.moveSelection(-1)?.url)
        assertNull(adapter.moveSelection(-1))
        assertEquals("https://example.com/c", adapter.moveSelection(-1)?.url)

        adapter.clearSelection()
        assertNull(adapter.currentSelected())
    }
}
