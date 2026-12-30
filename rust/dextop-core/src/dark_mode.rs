//! Smart Dark Mode policy engine: combines global policy (`AUTO`, `ALWAYS_ON`,
//! `OFF`), Android system theme (`system_is_dark`), per-site override (`AUTO`,
//! `ON`, `OFF`), and detected site theme (`dark`, `light`, `unknown`).

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum GlobalDarkModePolicy {
    Auto,
    AlwaysOn,
    Off,
}

impl GlobalDarkModePolicy {
    pub fn from_str_lossy(raw: &str) -> Self {
        match raw.trim().to_ascii_uppercase().as_str() {
            "ALWAYS_ON" | "ON" | "TRUE" => Self::AlwaysOn,
            "OFF" | "FALSE" | "DISABLED" => Self::Off,
            _ => Self::Auto,
        }
    }

    pub fn as_str(self) -> &'static str {
        match self {
            Self::Auto => "AUTO",
            Self::AlwaysOn => "ALWAYS_ON",
            Self::Off => "OFF",
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum SiteDarkOverride {
    Auto,
    On,
    Off,
}

impl SiteDarkOverride {
    pub fn from_str_lossy(raw: &str) -> Self {
        match raw.trim().to_ascii_uppercase().as_str() {
            "ON" | "FORCE_ON" | "DARK" | "TRUE" => Self::On,
            "OFF" | "FORCE_OFF" | "LIGHT" | "FALSE" => Self::Off,
            _ => Self::Auto,
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum DetectedSiteTheme {
    Dark,
    Light,
    Unknown,
}

impl DetectedSiteTheme {
    pub fn from_str_lossy(raw: &str) -> Self {
        match raw.trim().to_ascii_lowercase().as_str() {
            "dark" | "native_dark" => Self::Dark,
            "light" => Self::Light,
            _ => Self::Unknown,
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum EffectiveDarkState {
    ForceDarkActive,
    NativeDark,
    UserOff,
    AutoOff,
}

impl EffectiveDarkState {
    pub fn as_str(self) -> &'static str {
        match self {
            Self::ForceDarkActive => "FORCE_DARK_ACTIVE",
            Self::NativeDark => "NATIVE_DARK",
            Self::UserOff => "USER_OFF",
            Self::AutoOff => "AUTO_OFF",
        }
    }

    pub fn is_force_dark_active(self) -> bool {
        matches!(self, Self::ForceDarkActive)
    }
}

/// Resolves whether Smart Dark Mode should actively transform the current page.
/// Native dark sites are always preserved untouched (`NativeDark`) so we never
/// double-darken or invert already-dark sites.
pub fn resolve_effective_dark_mode(
    global_policy: GlobalDarkModePolicy,
    system_is_dark: bool,
    site_override: SiteDarkOverride,
    detected_theme: DetectedSiteTheme,
) -> EffectiveDarkState {
    if site_override == SiteDarkOverride::Off {
        return EffectiveDarkState::UserOff;
    }
    let wants_dark = match site_override {
        SiteDarkOverride::On => true,
        SiteDarkOverride::Off => false,
        SiteDarkOverride::Auto => match global_policy {
            GlobalDarkModePolicy::AlwaysOn => true,
            GlobalDarkModePolicy::Off => false,
            GlobalDarkModePolicy::Auto => system_is_dark,
        },
    };
    if !wants_dark {
        return if detected_theme == DetectedSiteTheme::Dark {
            EffectiveDarkState::NativeDark
        } else {
            EffectiveDarkState::AutoOff
        };
    }
    if detected_theme == DetectedSiteTheme::Dark {
        EffectiveDarkState::NativeDark
    } else {
        EffectiveDarkState::ForceDarkActive
    }
}

/// Returns whether `background.js` should attach `filterResponseData` to a
/// stylesheet request for a tab host before the DOM is parsed.
pub fn should_rewrite_stylesheet(
    global_policy: GlobalDarkModePolicy,
    system_is_dark: bool,
    site_override: SiteDarkOverride,
    cached_native_dark: bool,
) -> bool {
    if cached_native_dark || site_override == SiteDarkOverride::Off {
        return false;
    }
    match site_override {
        SiteDarkOverride::On => true,
        SiteDarkOverride::Off => false,
        SiteDarkOverride::Auto => match global_policy {
            GlobalDarkModePolicy::AlwaysOn => true,
            GlobalDarkModePolicy::Off => false,
            GlobalDarkModePolicy::Auto => system_is_dark,
        },
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn auto_policy_follows_phone_and_respects_native_dark() {
        assert_eq!(
            resolve_effective_dark_mode(
                GlobalDarkModePolicy::Auto,
                false,
                SiteDarkOverride::Auto,
                DetectedSiteTheme::Light,
            ),
            EffectiveDarkState::AutoOff
        );
        assert_eq!(
            resolve_effective_dark_mode(
                GlobalDarkModePolicy::Auto,
                true,
                SiteDarkOverride::Auto,
                DetectedSiteTheme::Light,
            ),
            EffectiveDarkState::ForceDarkActive
        );
        assert_eq!(
            resolve_effective_dark_mode(
                GlobalDarkModePolicy::Auto,
                true,
                SiteDarkOverride::Auto,
                DetectedSiteTheme::Dark,
            ),
            EffectiveDarkState::NativeDark
        );
        assert_eq!(
            resolve_effective_dark_mode(
                GlobalDarkModePolicy::Auto,
                false,
                SiteDarkOverride::Auto,
                DetectedSiteTheme::Dark,
            ),
            EffectiveDarkState::NativeDark
        );
    }

    #[test]
    fn per_site_overrides_win_cleanly() {
        assert_eq!(
            resolve_effective_dark_mode(
                GlobalDarkModePolicy::AlwaysOn,
                true,
                SiteDarkOverride::Off,
                DetectedSiteTheme::Light,
            ),
            EffectiveDarkState::UserOff
        );
        assert_eq!(
            resolve_effective_dark_mode(
                GlobalDarkModePolicy::Off,
                false,
                SiteDarkOverride::On,
                DetectedSiteTheme::Light,
            ),
            EffectiveDarkState::ForceDarkActive
        );
        assert_eq!(
            resolve_effective_dark_mode(
                GlobalDarkModePolicy::Off,
                false,
                SiteDarkOverride::On,
                DetectedSiteTheme::Unknown,
            ),
            EffectiveDarkState::ForceDarkActive
        );
        // Never double-darken a confirmed native dark site.
        assert_eq!(
            resolve_effective_dark_mode(
                GlobalDarkModePolicy::Auto,
                false,
                SiteDarkOverride::On,
                DetectedSiteTheme::Dark,
            ),
            EffectiveDarkState::NativeDark
        );
    }

    #[test]
    fn always_on_and_off_policies_behave_as_expected() {
        assert_eq!(
            resolve_effective_dark_mode(
                GlobalDarkModePolicy::AlwaysOn,
                false,
                SiteDarkOverride::Auto,
                DetectedSiteTheme::Light,
            ),
            EffectiveDarkState::ForceDarkActive
        );
        assert_eq!(
            resolve_effective_dark_mode(
                GlobalDarkModePolicy::AlwaysOn,
                false,
                SiteDarkOverride::Auto,
                DetectedSiteTheme::Dark,
            ),
            EffectiveDarkState::NativeDark
        );
        assert_eq!(
            resolve_effective_dark_mode(
                GlobalDarkModePolicy::Off,
                true,
                SiteDarkOverride::Auto,
                DetectedSiteTheme::Light,
            ),
            EffectiveDarkState::AutoOff
        );
    }

    #[test]
    fn stylesheet_rewrite_skips_cached_native_dark_and_user_off() {
        assert!(should_rewrite_stylesheet(
            GlobalDarkModePolicy::Auto,
            true,
            SiteDarkOverride::Auto,
            false
        ));
        assert!(!should_rewrite_stylesheet(
            GlobalDarkModePolicy::Auto,
            true,
            SiteDarkOverride::Auto,
            true
        ));
        assert!(!should_rewrite_stylesheet(
            GlobalDarkModePolicy::AlwaysOn,
            true,
            SiteDarkOverride::Off,
            false
        ));
        assert!(!should_rewrite_stylesheet(
            GlobalDarkModePolicy::Auto,
            false,
            SiteDarkOverride::Auto,
            false
        ));
        assert!(should_rewrite_stylesheet(
            GlobalDarkModePolicy::Off,
            false,
            SiteDarkOverride::On,
            false
        ));
    }

    #[test]
    fn lossy_enums_and_user_off_beats_native_dark() {
        assert_eq!(GlobalDarkModePolicy::from_str_lossy("always_on"), GlobalDarkModePolicy::AlwaysOn);
        assert_eq!(GlobalDarkModePolicy::from_str_lossy("bogus"), GlobalDarkModePolicy::Auto);
        assert_eq!(GlobalDarkModePolicy::from_str_lossy("off"), GlobalDarkModePolicy::Off);
        assert_eq!(SiteDarkOverride::from_str_lossy("ON"), SiteDarkOverride::On);
        assert_eq!(SiteDarkOverride::from_str_lossy("weird"), SiteDarkOverride::Auto);
        assert_eq!(DetectedSiteTheme::from_str_lossy("dark"), DetectedSiteTheme::Dark);
        assert_eq!(
            resolve_effective_dark_mode(
                GlobalDarkModePolicy::AlwaysOn,
                true,
                SiteDarkOverride::Off,
                DetectedSiteTheme::Dark
            ),
            EffectiveDarkState::UserOff
        );
    }
}
