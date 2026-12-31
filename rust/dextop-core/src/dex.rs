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
    pub const MOVE_HOME: i32 = 122;
    pub const A: i32 = 29;
    pub const B: i32 = 30;
    pub const D: i32 = 32;
    pub const E: i32 = 33;
    pub const F: i32 = 34;
    pub const H: i32 = 36;
    pub const J: i32 = 38;
    pub const K: i32 = 39;
    pub const L: i32 = 40;
    pub const M: i32 = 41;
    pub const N: i32 = 42;
    pub const P: i32 = 44;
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
    pub const COMMA: i32 = 55;
    pub const SPACE: i32 = 62;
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
            MOVE_HOME => Some("GO_HOME"),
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
        P => if is_shift { Some("NEW_PRIVATE_TAB") } else { None },
        M => if is_shift { Some("TOGGLE_DESKTOP_MODE") } else { None },
        W | F4 => no_shift("CLOSE_TAB"),
        TAB => Some(if is_shift { "PREV_TAB" } else { "NEXT_TAB" }),
        PAGE_DOWN => no_shift("NEXT_TAB"),
        PAGE_UP => no_shift("PREV_TAB"),
        L => Some(if is_shift { "TOGGLE_SPLIT_VIEW" } else { "FOCUS_OMNIBOX" }),
        K => Some(if is_shift { "COMMAND_PALETTE" } else { "FOCUS_OMNIBOX" }),
        E => no_shift("FOCUS_OMNIBOX"),
        SPACE => no_shift("COMMAND_PALETTE"),
        R => Some(if is_shift { "HARD_RELOAD" } else { "RELOAD" }),
        F => Some(if is_shift { "LINK_HINTS" } else { "FIND_IN_PAGE" }),
        D => no_shift("BOOKMARK_PAGE"),
        H => no_shift("OPEN_HISTORY"),
        J => no_shift("OPEN_DOWNLOADS"),
        B => if is_shift { Some("TOGGLE_BOOKMARKS_BAR") } else { None },
        A => if is_shift { Some("SEARCH_TABS") } else { None },
        COMMA => if is_shift { Some("TOGGLE_SIDEBAR_TABS") } else { None },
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

/// Bottom-anchored omnibox decision (ported from Kotlin `DexEnvironment.shouldUseBottomOmnibox`).
pub fn should_use_bottom_omnibox(
    forced: bool,
    hide_all_chrome: bool,
    is_in_caption_bar_mode: bool,
    effective_desktop_layout: bool,
    is_portrait: bool,
) -> bool {
    if hide_all_chrome || is_in_caption_bar_mode {
        return false;
    }
    forced || (!effective_desktop_layout && is_portrait)
}

pub const SIDEBAR_WIDTH_MIN_DP: i64 = 180;
pub const SIDEBAR_WIDTH_MAX_DP: i64 = 340;
pub const SIDEBAR_WIDTH_DEFAULT_DP: i64 = 236;
pub const SIDEBAR_COMPACT_WIDTH_DP: i64 = 48;

/// Sidebar/compact vertical tabs are strictly gated to Samsung DeX / Desktop Windowing.
pub fn should_use_sidebar_tabs(
    mode: &str, // TOP | SIDEBAR | COMPACT
    samsung_dex: bool,
    desk_ui_mode: bool,
    in_caption_bar_mode: bool,
    hide_all_chrome: bool,
    bottom_omnibox_mode: bool,
) -> bool {
    if hide_all_chrome || bottom_omnibox_mode {
        return false;
    }
    if !(samsung_dex || desk_ui_mode || in_caption_bar_mode) {
        return false;
    }
    matches!(mode, "SIDEBAR" | "COMPACT")
}

/// Clamps the expanded vertical tab sidebar width (dp).
pub fn clamp_sidebar_width_dp(width_dp: i64) -> i64 {
    if width_dp <= 0 {
        SIDEBAR_WIDTH_DEFAULT_DP
    } else {
        width_dp.clamp(SIDEBAR_WIDTH_MIN_DP, SIDEBAR_WIDTH_MAX_DP)
    }
}

/// Computes how many favicon-only pinned tab tiles fit per row inside the expanded sidebar.
pub fn compute_pinned_grid_span(sidebar_width_dp: i64) -> i64 {
    let clamped = clamp_sidebar_width_dp(sidebar_width_dp);
    ((clamped - 16) / 44).clamp(1, 7)
}

/// Computes left/right horizontal reserves (px) to keep tabs clear of Samsung
/// DeX / Desktop Windowing caption buttons (Minimize / Maximize / Close).
pub fn compute_caption_reserves(
    view_width: i64,
    cutout_left: i64,
    cutout_right: i64,
    rects: &[(i64, i64, i64, i64)], // (left, top, right, bottom)
    fallback_right_px: i64,
) -> (i64, i64) {
    let mut left_reserve = cutout_left.max(0);
    let mut right_reserve = cutout_right.max(0);
    if view_width > 0 {
        for &(left, _top, right, bottom) in rects {
            let w = right - left;
            let h = bottom - _top;
            if w <= 0 || h <= 0 {
                continue;
            }
            // Ignore malformed full-width/central caption rects that would squeeze the tab strip to 0 width.
            if w >= (view_width as f64 * 0.65) as i64 {
                continue;
            }
            if left <= (view_width as f64 * 0.25) as i64 && right < view_width / 2 {
                left_reserve = left_reserve.max(right);
            } else if right >= (view_width as f64 * 0.75) as i64 && left > view_width / 2 {
                right_reserve = right_reserve.max(view_width - left);
            }
        }
    }
    if rects.is_empty() || right_reserve == 0 {
        right_reserve = right_reserve.max(fallback_right_px.max(0));
    }
    (left_reserve, right_reserve)
}

/// Dynamic desktop tab width (dp) so few tabs feel generous while many tabs
/// compress smoothly before scrolling (Chrome/Firefox-style DeX tab strip).
pub fn compute_tab_width_dp(strip_width_dp: i64, regular_count: i64) -> i64 {
    const MIN_DP: i64 = 112;
    const MAX_DP: i64 = 208;
    const DEFAULT_DP: i64 = 172;
    if strip_width_dp <= 0 || regular_count <= 0 {
        return DEFAULT_DP;
    }
    // Account for 4dp horizontal margin per tab.
    let usable = strip_width_dp.saturating_sub(regular_count.saturating_mul(4)).max(0);
    let ideal = usable / regular_count;
    ideal.clamp(MIN_DP, MAX_DP)
}

/// Width cap (px) for the pinned tab strip so huge pinned counts never starve
/// the regular tab strip on narrow windows.
pub fn compute_pinned_strip_width_px(row_width_px: i64, pinned_count: i64, per_tab_px: i64) -> i64 {
    if row_width_px <= 0 || pinned_count <= 0 || per_tab_px <= 0 {
        return 0;
    }
    let content = pinned_count.saturating_mul(per_tab_px);
    content.min((row_width_px as f64 * 0.5) as i64)
}

/// Extracts an http/https URL from an Android VIEW intent.
pub fn extract_http_intent_url(action: Option<&str>, data_string: Option<&str>) -> Option<String> {
    if action != Some("android.intent.action.VIEW") {
        return None;
    }
    let raw = data_string?.trim();
    if raw.is_empty() {
        return None;
    }
    let lower = raw.to_ascii_lowercase();
    if lower.starts_with("http://") || lower.starts_with("https://") {
        Some(raw.to_string())
    } else {
        None
    }
}

/// Single source of truth for the Samsung DeX keyboard shortcuts help dialog.
pub fn format_shortcuts_help() -> &'static str {
    "\
Tabs & Windows
• Ctrl + T : New tab
• Ctrl + Shift + N / P : New private tab
• Ctrl + N : New DeX window
• Ctrl + W / Ctrl + F4 : Close tab
• Ctrl + Shift + T : Reopen closed tab
• Ctrl + Shift + A : Search open tabs
• Ctrl + Space / Ctrl + Shift + K : Command Palette
• Ctrl + Tab / Ctrl + Shift + Tab : Switch tabs
• Ctrl + PageUp / Ctrl + PageDown : Previous / Next tab
• Ctrl + 1..9 : Jump to tab
• Middle-click tab : Close tab
• Right-click / Long-press tab : Pin & close left/right tabs

Navigation & View
• Ctrl + L / K / E / Alt + D / F6 : Focus address bar
• Ctrl + R / F5 : Reload (Shift for hard reload)
• Alt + Left / Alt + Right : Back / Forward
• Alt + Home : Home page
• Ctrl + Shift + M : Toggle Desktop / Mobile site
• Ctrl + F : Find in page
• Ctrl + + / Ctrl + - / Ctrl + 0 : Zoom
• Ctrl + D : Bookmark page
• Ctrl + Shift + B : Toggle Bookmarks Bar
• Ctrl + Shift + , : Toggle Sidebar / Compact tabs
• Ctrl + Shift + L : Toggle Split View (DeX)
• Ctrl + Shift + F : Vim-style link hints
• Ctrl + H : History  |  Ctrl + J : Downloads
• F11 : Fullscreen  |  Esc : Exit / Dismiss"
}

/// Reduces and clamps video dimensions into a valid Android PiP rational (0.5..=2.39).
pub fn pip_aspect_rational(raw_w: i64, raw_h: i64) -> (i64, i64) {
    if raw_w <= 0 || raw_h <= 0 {
        return (16, 9);
    }
    let ratio = raw_w as f64 / raw_h as f64;
    let (mut w, mut h) = if ratio > 2.39 {
        (239i64, 100i64)
    } else if ratio < 0.5 {
        (1i64, 2i64)
    } else {
        (raw_w, raw_h)
    };
    let (mut a, mut b) = (w.abs(), h.abs());
    while b != 0 {
        let t = a % b;
        a = b;
        b = t;
    }
    if a > 1 {
        w /= a;
        h /= a;
    }
    (w.max(1), h.max(1))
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
    fn pip_aspect_rational_reduces_and_clamps() {
        assert_eq!(pip_aspect_rational(1920, 1080), (16, 9));
        assert_eq!(pip_aspect_rational(0, 100), (16, 9));
        assert_eq!(pip_aspect_rational(3000, 1000), (239, 100));
        assert_eq!(pip_aspect_rational(400, 1000), (1, 2));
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

    #[test]
    fn new_dex_shortcuts_and_helpers() {
        assert_eq!(resolve_shortcut(K, true, false, false), Some("FOCUS_OMNIBOX"));
        assert_eq!(resolve_shortcut(E, true, false, false), Some("FOCUS_OMNIBOX"));
        assert_eq!(resolve_shortcut(P, true, true, false), Some("NEW_PRIVATE_TAB"));
        assert_eq!(resolve_shortcut(M, true, true, false), Some("TOGGLE_DESKTOP_MODE"));
        assert_eq!(resolve_shortcut(MOVE_HOME, false, false, true), Some("GO_HOME"));

        assert!(should_use_bottom_omnibox(true, false, false, true, false));
        assert!(!should_use_bottom_omnibox(true, false, true, false, true));

        assert_eq!(compute_tab_width_dp(1200, 2), 208);
        assert_eq!(compute_tab_width_dp(1200, 10), 116);
        assert_eq!(compute_tab_width_dp(1200, 20), 112);

        let (l, r) = compute_caption_reserves(1920, 0, 0, &[(1700, 0, 1920, 48)], 136);
        assert_eq!((l, r), (0, 220));
        let (l2, r2) = compute_caption_reserves(1920, 0, 0, &[(0, 0, 1920, 48)], 136);
        assert_eq!((l2, r2), (0, 136));

        assert_eq!(
            extract_http_intent_url(Some("android.intent.action.VIEW"), Some("https://example.com")),
            Some("https://example.com".to_string())
        );
        assert_eq!(
            extract_http_intent_url(Some("android.intent.action.VIEW"), Some("magnet:?xt=urn:btih:1")),
            None
        );
        assert!(format_shortcuts_help().contains("Ctrl + Shift + M"));
        assert!(format_shortcuts_help().contains("Ctrl + Shift + ,"));
        assert!(format_shortcuts_help().contains("Ctrl + Space"));
        assert_eq!(resolve_shortcut(SPACE, true, false, false), Some("COMMAND_PALETTE"));
        assert_eq!(resolve_shortcut(K, true, true, false), Some("COMMAND_PALETTE"));
        assert_eq!(resolve_shortcut(L, true, true, false), Some("TOGGLE_SPLIT_VIEW"));
        assert_eq!(resolve_shortcut(F, true, true, false), Some("LINK_HINTS"));
    }

    #[test]
    fn sidebar_tabs_policy_and_geometry() {
        assert_eq!(resolve_shortcut(COMMA, true, true, false), Some("TOGGLE_SIDEBAR_TABS"));
        assert_eq!(resolve_shortcut(COMMA, true, false, false), None);

        // Strictly gated to Samsung DeX / Desktop Windowing.
        assert!(!should_use_sidebar_tabs("SIDEBAR", false, false, false, false, false));
        assert!(!should_use_sidebar_tabs("COMPACT", false, false, false, false, false));
        assert!(!should_use_sidebar_tabs("TOP", true, true, true, false, false));
        assert!(!should_use_sidebar_tabs("SIDEBAR", true, true, true, true, false));
        assert!(!should_use_sidebar_tabs("SIDEBAR", true, true, true, false, true));

        assert!(should_use_sidebar_tabs("SIDEBAR", true, false, false, false, false));
        assert!(should_use_sidebar_tabs("COMPACT", false, true, false, false, false));
        assert!(should_use_sidebar_tabs("SIDEBAR", false, false, true, false, false));

        assert_eq!(clamp_sidebar_width_dp(0), 236);
        assert_eq!(clamp_sidebar_width_dp(100), 180);
        assert_eq!(clamp_sidebar_width_dp(260), 260);
        assert_eq!(clamp_sidebar_width_dp(500), 340);

        assert_eq!(compute_pinned_grid_span(180), 3);
        assert_eq!(compute_pinned_grid_span(236), 5);
        assert_eq!(compute_pinned_grid_span(340), 7);
    }
}
