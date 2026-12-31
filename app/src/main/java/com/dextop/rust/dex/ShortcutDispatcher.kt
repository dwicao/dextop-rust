package com.dextop.rust.dex

import com.dextop.rust.RustCore
import org.json.JSONObject

enum class BrowserShortcut {
    NEW_TAB,
    NEW_PRIVATE_TAB,
    REOPEN_CLOSED_TAB,
    CLOSE_TAB,
    NEXT_TAB,
    PREV_TAB,
    FOCUS_OMNIBOX,
    RELOAD,
    HARD_RELOAD,
    FIND_IN_PAGE,
    BOOKMARK_PAGE,
    OPEN_HISTORY,
    OPEN_DOWNLOADS,
    TOGGLE_BOOKMARKS_BAR,
    TOGGLE_SIDEBAR_TABS,
    BACK,
    FORWARD,
    ZOOM_IN,
    ZOOM_OUT,
    ZOOM_RESET,
    TOGGLE_FULLSCREEN,
    SEARCH_TABS,
    COMMAND_PALETTE,
    TOGGLE_SPLIT_VIEW,
    LINK_HINTS,
    NEW_WINDOW,
    TOGGLE_DESKTOP_MODE,
    GO_HOME,
    ESCAPE,
    SWITCH_TAB_1,
    SWITCH_TAB_2,
    SWITCH_TAB_3,
    SWITCH_TAB_4,
    SWITCH_TAB_5,
    SWITCH_TAB_6,
    SWITCH_TAB_7,
    SWITCH_TAB_8,
    SWITCH_TAB_LAST
}

/**
 * Pure desktop keyboard shortcut resolver for Samsung DeX physical keyboards.
 *
 * The mapping itself lives in Rust (`dextop-core::dex`); Android key codes
 * are passed through unchanged. Unmapped combinations return null so the
 * system/IME still sees them (including Ctrl+Alt/AltGr typing).
 */
object ShortcutDispatcher {

    fun resolve(keyCode: Int, isCtrl: Boolean, isShift: Boolean, isAlt: Boolean): BrowserShortcut? {
        // Fast-exit plain typing keys without crossing JSON-over-JNI (matches dex.rs::resolve_shortcut).
        if (!isCtrl && !isAlt &&
            keyCode != android.view.KeyEvent.KEYCODE_ESCAPE &&
            keyCode != android.view.KeyEvent.KEYCODE_F5 &&
            keyCode != android.view.KeyEvent.KEYCODE_F6 &&
            keyCode != android.view.KeyEvent.KEYCODE_F11
        ) {
            return null
        }
        if (!RustCore.available) return null
        val name = RustCore.callNullableString(
            "shortcut.resolve",
            JSONObject()
                .put("keyCode", keyCode)
                .put("ctrl", isCtrl)
                .put("shift", isShift)
                .put("alt", isAlt),
            "shortcut"
        ) ?: return null
        return runCatching { BrowserShortcut.valueOf(name) }.getOrNull()
    }
}
