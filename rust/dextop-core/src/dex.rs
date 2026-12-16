//! Port of Kotlin `ShortcutDispatcher` + `DexEnvironment.computeState`:
//! pure decisions behind Samsung DeX desktop keyboard handling. Android
//! sensors (key events, display/input queries) stay in the Kotlin shell,
//! which passes raw values in.

/// Android KeyEvent codes (android.view.KeyEvent constants).
pub mod keycode {
    pub const ESCAPE: i32 = 111;
    pub const F11: i32 = 141;
    pub const F5: i32 = 135;
    pub const F6: i32 = 136;
    pub const F4: i32 = 134;
    pub const DPAD_LEFT: i32 = 21;
    pub const DPAD_RIGHT: i32 = 22;
    pub const A: i32 = 29;
    pub const B: i32 = 30;
    pub const D: i32 = 32;
    pub const F: i32 = 34;
    pub const H: i32 = 36;
    pub const J: i32 = 38;
    pub const L: i32 = 40;
    pub const N: i32 = 42;
    pub const R: i32 = 46;
    pub const T: i32 = 48;
    pub const W: i32 = 51;
    pub const TAB: i32 = 61;
    pub const EQUALS: i32 = 70;
    pub const MINUS: i32 = 69;
    pub const ZERO: i32 = 7;
    pub const ONE: i32 = 8;
    pub const TWO: i32 = 9;
    pub const THREE: i32 = 10;
    pub const FOUR: i32 = 11;
    pub const FIVE: i32 = 12;
    pub const SIX: i32 = 13;
    pub const SEVEN: i32 = 14;
    pub const EIGHT: i32 = 15;
    pub const NINE: i32 = 16;
    pub const PAGE_UP: i32 = 92;
    pub const PAGE_DOWN: i32 = 93;
    pub const PLUS: i32 = 81;
    pub const NUMPAD_0: i32 = 144;
    pub const NUMPAD_ADD: i32 = 157;
    pub const NUMPAD_SUBTRACT: i32 = 156;
}

pub fn resolve_shortcut(key_code: i32, is_ctrl: bool, is_shift: bool, is_alt: bool) -> Option<&'static str> {
    use keycode::*;
    if key_code == ESCAPE && !is_ctrl && !is_alt && !is_shift {
        return Some("ESCAPE");
    }
    if key_code == F11 && !is_ctrl && !is_alt && !is_shift {
        return Some("TOGGLE_FULLSCREEN");
    }
    if key_code == F5 && !is_alt {
        return Some(if is_ctrl || is_shift { "HARD_RELOAD" } else { "RELOAD" });
    }
    if key_code == F6 && !is_ctrl && !is_alt && !is_shift {
        return Some("FOCUS_OMNIBOX");
    }

    if is_alt && !is_ctrl && !is_shift {
        return match key_code {
            DPAD_LEFT => Some("BACK"),
            DPAD_RIGHT => Some("FORWARD"),
            D => Some("FOCUS_OMNIBOX"),
            _ => None,
        };
    }

    // Ignore Ctrl+Alt (AltGr) so international typing is never hijacked.
    if !is_ctrl || is_alt {
        return None;
    }

    let no_shift = |v: &'static str| if is_shift { None } else { Some(v) };
    match key_code {
        T => Some(if is_shift { "REOPEN_CLOSED_TAB" } else { "NEW_TAB" }),
        N => Some(if is_shift { "NEW_PRIVATE_TAB" } else { "NEW_WINDOW" }),
        W | F4 => no_shift("CLOSE_TAB"),
        TAB => Some(if is_shift { "PREV_TAB" } else { "NEXT_TAB" }),
        PAGE_DOWN => no_shift("NEXT_TAB"),
        PAGE_UP => no_shift("PREV_TAB"),
        L => no_shift("FOCUS_OMNIBOX"),
        R => Some(if is_shift { "HARD_RELOAD" } else { "RELOAD" }),
        F => no_shift("FIND_IN_PAGE"),
        D => no_shift("BOOKMARK_PAGE"),
        H => no_shift("OPEN_HISTORY"),
        J => no_shift("OPEN_DOWNLOADS"),
        B => if is_shift { Some("TOGGLE_BOOKMARKS_BAR") } else { None },
        A => if is_shift { Some("SEARCH_TABS") } else { None },
        EQUALS | PLUS | NUMPAD_ADD => Some("ZOOM_IN"),
        MINUS | NUMPAD_SUBTRACT => no_shift("ZOOM_OUT"),
        ZERO | NUMPAD_0 => no_shift("ZOOM_RESET"),
        ONE => no_shift("SWITCH_TAB_1"),
        TWO => no_shift("SWITCH_TAB_2"),
        THREE => no_shift("SWITCH_TAB_3"),
        FOUR => no_shift("SWITCH_TAB_4"),
        FIVE => no_shift("SWITCH_TAB_5"),
        SIX => no_shift("SWITCH_TAB_6"),
        SEVEN => no_shift("SWITCH_TAB_7"),
        EIGHT => no_shift("SWITCH_TAB_8"),
        NINE => no_shift("SWITCH_TAB_LAST"),
        _ => None,
    }
}

// --- DexEnvironment.computeState -------------------------------------------

pub const WIDE_VIEWPORT_DP: i64 = 600;

#[derive(Debug, Clone, PartialEq)]
pub struct DexState {
    pub is_samsung_dex: bool,
    pub is_desk_ui_mode: bool,
    pub has_external_display: bool,
    pub has_hardware_keyboard_or_mouse: bool,
    pub is_wide_viewport: bool,
    pub effective_desktop_layout: bool,
    pub effective_desktop_user_agent: bool,
}

pub fn compute_dex_state(
    samsung_dex: bool,
    desk_ui_mode: bool,
    has_external_display: bool,
    has_hardware_input: bool,
    in_desktop_window: bool,
    screen_width_dp: i64,
    preference: &str, // AUTO_DEX | ALWAYS_DESKTOP | MOBILE
) -> DexState {
    let is_wide = screen_width_dp >= WIDE_VIEWPORT_DP;
    let is_desktop_env =
        samsung_dex || desk_ui_mode || has_external_display || in_desktop_window || has_hardware_input;
    let effective = match preference {
        "ALWAYS_DESKTOP" => true,
        "MOBILE" => false,
        _ => is_desktop_env || is_wide,
    };
    DexState {
        is_samsung_dex: samsung_dex,
        is_desk_ui_mode: desk_ui_mode || in_desktop_window,
        has_external_display,
        has_hardware_keyboard_or_mouse: has_hardware_input,
        is_wide_viewport: is_wide,
        effective_desktop_layout: effective,
        effective_desktop_user_agent: effective,
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use keycode::*;

    // Ported from ShortcutDispatcherTest.kt
    #[test]
    fn resolve_maps_desktop_shortcuts() {
        assert_eq!(resolve_shortcut(T, true, false, false), Some("NEW_TAB"));
        assert_eq!(resolve_shortcut(T, true, true, false), Some("REOPEN_CLOSED_TAB"));
        assert_eq!(resolve_shortcut(N, true, true, false), Some("NEW_PRIVATE_TAB"));
        assert_eq!(resolve_shortcut(N, true, false, false), Some("NEW_WINDOW"));
        assert_eq!(resolve_shortcut(W, true, false, false), Some("CLOSE_TAB"));
        assert_eq!(resolve_shortcut(L, true, false, false), Some("FOCUS_OMNIBOX"));
        assert_eq!(resolve_shortcut(D, false, false, true), Some("FOCUS_OMNIBOX"));
        assert_eq!(resolve_shortcut(F, true, false, false), Some("FIND_IN_PAGE"));
        assert_eq!(resolve_shortcut(B, true, true, false), Some("TOGGLE_BOOKMARKS_BAR"));
        assert_eq!(resolve_shortcut(A, true, true, false), Some("SEARCH_TABS"));
        assert_eq!(resolve_shortcut(DPAD_LEFT, false, false, true), Some("BACK"));
        assert_eq!(resolve_shortcut(F11, false, false, false), Some("TOGGLE_FULLSCREEN"));
        assert_eq!(resolve_shortcut(A, false, false, false), None);
        assert_eq!(resolve_shortcut(D, true, false, true), None);
        assert_eq!(resolve_shortcut(L, true, false, true), None);
        assert_eq!(resolve_shortcut(W, true, true, false), None);
        assert_eq!(resolve_shortcut(D, true, true, false), None);
        assert_eq!(resolve_shortcut(F11, false, true, false), None);
        assert_eq!(resolve_shortcut(DPAD_LEFT, false, true, true), None);
    }

    // Ported from DexEnvironmentAndDefaultModeTest.kt (computeState cases)
    #[test]
    fn always_desktop_stays_desktop_on_compact_phone() {
        let s = compute_dex_state(false, false, false, false, false, 384, "ALWAYS_DESKTOP");
        assert!(s.effective_desktop_layout && s.effective_desktop_user_agent);
    }

    #[test]
    fn auto_dex_recognizes_windowing_and_hardware() {
        let caption = compute_dex_state(false, false, false, false, true, 520, "AUTO_DEX");
        assert!(caption.effective_desktop_layout && caption.effective_desktop_user_agent && caption.is_desk_ui_mode);

        let mouse = compute_dex_state(false, false, false, true, false, 412, "AUTO_DEX");
        assert!(mouse.effective_desktop_layout);

        let phone = compute_dex_state(false, false, false, false, false, 412, "AUTO_DEX");
        assert!(!phone.effective_desktop_layout && !phone.effective_desktop_user_agent);

        let forced_mobile = compute_dex_state(true, true, true, true, true, 1920, "MOBILE");
        assert!(!forced_mobile.effective_desktop_layout && !forced_mobile.effective_desktop_user_agent);
    }
}
