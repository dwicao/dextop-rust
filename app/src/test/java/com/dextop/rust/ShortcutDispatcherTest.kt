package com.dextop.rust

import android.view.KeyEvent
import com.dextop.rust.dex.BrowserShortcut
import com.dextop.rust.dex.ShortcutDispatcher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ShortcutDispatcherTest {

    @Test
    fun resolve_mapsDesktopBrowserShortcuts() {
        assertEquals(BrowserShortcut.NEW_TAB, ShortcutDispatcher.resolve(KeyEvent.KEYCODE_T, true, false, false))
        assertEquals(BrowserShortcut.REOPEN_CLOSED_TAB, ShortcutDispatcher.resolve(KeyEvent.KEYCODE_T, true, true, false))
        assertEquals(BrowserShortcut.NEW_PRIVATE_TAB, ShortcutDispatcher.resolve(KeyEvent.KEYCODE_N, true, true, false))
        assertEquals(BrowserShortcut.NEW_WINDOW, ShortcutDispatcher.resolve(KeyEvent.KEYCODE_N, true, false, false))
        assertEquals(BrowserShortcut.CLOSE_TAB, ShortcutDispatcher.resolve(KeyEvent.KEYCODE_W, true, false, false))
        assertEquals(BrowserShortcut.FOCUS_OMNIBOX, ShortcutDispatcher.resolve(KeyEvent.KEYCODE_L, true, false, false))
        assertEquals(BrowserShortcut.FOCUS_OMNIBOX, ShortcutDispatcher.resolve(KeyEvent.KEYCODE_D, false, false, true))
        assertEquals(BrowserShortcut.FIND_IN_PAGE, ShortcutDispatcher.resolve(KeyEvent.KEYCODE_F, true, false, false))
        assertEquals(BrowserShortcut.TOGGLE_BOOKMARKS_BAR, ShortcutDispatcher.resolve(KeyEvent.KEYCODE_B, true, true, false))
        assertEquals(BrowserShortcut.SEARCH_TABS, ShortcutDispatcher.resolve(KeyEvent.KEYCODE_A, true, true, false))
        assertEquals(BrowserShortcut.BACK, ShortcutDispatcher.resolve(KeyEvent.KEYCODE_DPAD_LEFT, false, false, true))
        assertEquals(BrowserShortcut.TOGGLE_FULLSCREEN, ShortcutDispatcher.resolve(KeyEvent.KEYCODE_F11, false, false, false))
        assertNull(ShortcutDispatcher.resolve(KeyEvent.KEYCODE_A, false, false, false))
        // AltGr (Ctrl+Alt) must pass through for international keyboard layouts
        assertNull(ShortcutDispatcher.resolve(KeyEvent.KEYCODE_D, true, false, true))
        assertNull(ShortcutDispatcher.resolve(KeyEvent.KEYCODE_L, true, false, true))
        // Unintended Shift combinations must not trigger non-shifted shortcuts
        assertNull(ShortcutDispatcher.resolve(KeyEvent.KEYCODE_W, true, true, false))
        assertNull(ShortcutDispatcher.resolve(KeyEvent.KEYCODE_D, true, true, false))
        assertNull(ShortcutDispatcher.resolve(KeyEvent.KEYCODE_F11, false, true, false))
        assertNull(ShortcutDispatcher.resolve(KeyEvent.KEYCODE_DPAD_LEFT, false, true, true))

        // Additional browser shortcuts + plain-key fast-exit
        assertEquals(BrowserShortcut.RELOAD, ShortcutDispatcher.resolve(KeyEvent.KEYCODE_F5, false, false, false))
        assertEquals(BrowserShortcut.FOCUS_OMNIBOX, ShortcutDispatcher.resolve(KeyEvent.KEYCODE_F6, false, false, false))
        assertEquals(BrowserShortcut.ESCAPE, ShortcutDispatcher.resolve(KeyEvent.KEYCODE_ESCAPE, false, false, false))
        assertEquals(BrowserShortcut.NEXT_TAB, ShortcutDispatcher.resolve(KeyEvent.KEYCODE_TAB, true, false, false))
        assertEquals(BrowserShortcut.PREV_TAB, ShortcutDispatcher.resolve(KeyEvent.KEYCODE_TAB, true, true, false))
        assertEquals(BrowserShortcut.RELOAD, ShortcutDispatcher.resolve(KeyEvent.KEYCODE_R, true, false, false))
        assertEquals(BrowserShortcut.OPEN_HISTORY, ShortcutDispatcher.resolve(KeyEvent.KEYCODE_H, true, false, false))
        assertEquals(BrowserShortcut.OPEN_DOWNLOADS, ShortcutDispatcher.resolve(KeyEvent.KEYCODE_J, true, false, false))
        assertEquals(BrowserShortcut.ZOOM_RESET, ShortcutDispatcher.resolve(KeyEvent.KEYCODE_0, true, false, false))
        assertEquals(BrowserShortcut.FORWARD, ShortcutDispatcher.resolve(KeyEvent.KEYCODE_DPAD_RIGHT, false, false, true))
        assertEquals(BrowserShortcut.COMMAND_PALETTE, ShortcutDispatcher.resolve(KeyEvent.KEYCODE_SPACE, true, false, false))
        assertEquals(BrowserShortcut.COMMAND_PALETTE, ShortcutDispatcher.resolve(KeyEvent.KEYCODE_K, true, true, false))
        assertEquals(BrowserShortcut.TOGGLE_SPLIT_VIEW, ShortcutDispatcher.resolve(KeyEvent.KEYCODE_L, true, true, false))
        assertEquals(BrowserShortcut.LINK_HINTS, ShortcutDispatcher.resolve(KeyEvent.KEYCODE_F, true, true, false))
        assertNull(ShortcutDispatcher.resolve(KeyEvent.KEYCODE_A, false, false, false))
    }
}
