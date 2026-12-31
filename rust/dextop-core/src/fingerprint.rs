//! Fingerprint identity engine: coherent OS/browser presets and the full
//! GeckoView native preference list. Mirrors `FingerprintProfileConfig.kt`
//! (`FingerprintProfileEngine`) exactly; enum identity is carried as the
//! Kotlin enum names.

pub const FIREFOX_STANDARD_BUILD_ID: &str = "20181001000000";
pub const DEFAULT_STORAGE_QUOTA_KB: i64 = 10_485_760;
pub const DESKTOP_VIEWPORT_WIDTH_PX: i64 = 1280;
pub const DESKTOP_POINTER_CAPABILITIES_FINE_HOVER: i64 = 6;
pub const POINTING_DEVICE_MOUSE: i64 = 1;

/// Effective `browser.viewport.desktopWidth` floor for forced-desktop
/// viewport pages: Gecko lays them out at
/// `max(window CSS width, this floor)`. Capping the floor at the current
/// window width keeps narrow freeform (DeX) windows from rendering a
/// 1280px desktop layout scaled down into a smaller window, while wide
/// windows keep the classic >=1280px desktop layout. A non-positive
/// width means "unknown window" (pre-activity sync) and keeps 1280.
pub fn desktop_viewport_width_px(window_css_width: i64) -> i64 {
    if window_css_width <= 0 {
        DESKTOP_VIEWPORT_WIDTH_PX
    } else {
        window_css_width.min(DESKTOP_VIEWPORT_WIDTH_PX)
    }
}

#[derive(Debug, Clone, PartialEq)]
pub enum PrefValue {
    Str(String),
    Bool(bool),
    Int(i64),
}

#[derive(Debug, Clone, PartialEq)]
pub struct PrefSpec {
    pub name: String,
    pub value: Option<PrefValue>,
}

pub fn spec_pub(name: &str, value: Option<PrefValue>) -> PrefSpec {
    PrefSpec {
        name: name.to_string(),
        value,
    }
}

fn spec(name: &str, value: Option<PrefValue>) -> PrefSpec {
    spec_pub(name, value)
}
fn s(v: &str) -> Option<PrefValue> {
    Some(PrefValue::Str(v.to_string()))
}
fn b(v: bool) -> Option<PrefValue> {
    Some(PrefValue::Bool(v))
}
fn i(v: i64) -> Option<PrefValue> {
    Some(PrefValue::Int(v))
}

pub fn resolve_build_id_from_gecko_view_version(gecko_view_version: &str) -> String {
    let timestamp = gecko_view_version.rsplit('.').next().unwrap_or("").trim();
    if timestamp.len() == 14 && timestamp.bytes().all(|c| c.is_ascii_digit()) {
        timestamp.to_string()
    } else {
        FIREFOX_STANDARD_BUILD_ID.to_string()
    }
}

pub fn is_valid_seed(seed: Option<&str>) -> bool {
    match seed {
        None => false,
        Some(s) => {
            !s.trim().is_empty()
                && s.chars().count() >= 16
                && s.bytes()
                    .all(|c| c.is_ascii_digit() || (b'a'..=b'f').contains(&c) || (b'A'..=b'F').contains(&c))
        }
    }
}

/// Normalizes against the embedded IANA list (`crate::timezones`) instead of
/// a caller-supplied ID array: previously every call serialized Android's
/// ~600 `TimeZone.getAvailableIDs()` over JNI just to match one string.
pub fn normalize_timezone_id(raw: Option<&str>) -> String {
    let trimmed = raw.unwrap_or("").trim();
    if trimmed.is_empty() {
        return String::new();
    }
    crate::timezones::AVAILABLE_TIMEZONE_IDS
        .iter()
        .find(|id| id.eq_ignore_ascii_case(trimmed))
        .map(|id| id.to_string())
        .unwrap_or_default()
}

pub fn normalize_locale_tag(raw: Option<&str>) -> String {
    let trimmed = raw.unwrap_or("").trim().replace('_', "-");
    if trimmed.is_empty() {
        return String::new();
    }
    let parts: Vec<&str> = trimmed.split('-').filter(|p| !p.is_empty()).collect();
    if parts.is_empty() {
        return String::new();
    }
    let lang = parts[0].to_lowercase();
    if lang.len() < 2 || lang.len() > 3 || !lang.bytes().all(|c| c.is_ascii_lowercase()) {
        return String::new();
    }
    if parts.len() == 1 {
        return lang;
    }
    let region = parts[1].to_uppercase();
    if region.len() < 2
        || region.len() > 3
        || !region.bytes().all(|c| c.is_ascii_uppercase() || c.is_ascii_digit())
    {
        return lang;
    }
    format!("{lang}-{region}")
}

/// fingerprinting_mode: "OFF" | "STANDARD" | "NATIVE_HARDENED" | "STRICT"
pub fn resolve_effective_locale_tag(
    fingerprinting_mode: &str,
    locale_override: &str,
    system_locale_tag: &str,
) -> String {
    if fingerprinting_mode == "STRICT" {
        return "en-US".to_string();
    }
    let explicit = normalize_locale_tag(Some(locale_override));
    if !explicit.is_empty() {
        return explicit;
    }
    let normalized = normalize_locale_tag(Some(system_locale_tag));
    if normalized.is_empty() {
        "en-US".to_string()
    } else {
        normalized
    }
}

pub fn resolve_effective_preset(
    desktop_mode: bool,
    stealth_mode_enabled: bool,
    requested_preset: &str,
    fingerprinting_mode: &str,
) -> Option<String> {
    if !desktop_mode || fingerprinting_mode == "OFF" {
        return None;
    }
    if !stealth_mode_enabled && requested_preset == "NATIVE_STEALTH_LINUX" {
        return Some("DESKTOP_WINDOWS_11".to_string());
    }
    Some(requested_preset.to_string())
}

#[derive(Debug, Clone)]
pub struct ResolvedIdentity {
    pub preset: String,
    pub user_agent: String,
    pub app_version: String,
    pub platform: String,
    pub oscpu: String,
    pub build_id: String,
    pub webgl_vendor: Option<String>,
    pub webgl_renderer: Option<String>,
    pub hardware_concurrency: i64,
    pub storage_quota_kb: i64,
    pub max_touch_points: i64,
}

pub fn resolve_desktop_identity(
    desktop_mode: bool,
    stealth_mode_enabled: bool,
    requested_preset: &str,
    firefox_version: &str,
    gecko_view_version: &str,
    fingerprinting_mode: &str,
    custom_user_agent: &str,
) -> Option<ResolvedIdentity> {
    let effective_preset = resolve_effective_preset(
        desktop_mode,
        stealth_mode_enabled,
        requested_preset,
        fingerprinting_mode,
    )?;
    let build_id = resolve_build_id_from_gecko_view_version(gecko_view_version);
    let fv = firefox_version;
    let mut base = match effective_preset.as_str() {
        "DESKTOP_WINDOWS_11" => ResolvedIdentity {
            preset: effective_preset.clone(),
            user_agent: format!(
                "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:{fv}) Gecko/20100101 Firefox/{fv}"
            ),
            app_version: "5.0 (Windows)".to_string(),
            platform: "Win32".to_string(),
            oscpu: "Windows NT 10.0; Win64; x64".to_string(),
            build_id: build_id.clone(),
            webgl_vendor: Some("Mozilla".to_string()),
            webgl_renderer: Some(
                "ANGLE (NVIDIA, NVIDIA GeForce RTX 3060 Direct3D11 vs_5_0 ps_5_0, D3D11)"
                    .to_string(),
            ),
            hardware_concurrency: 8,
            storage_quota_kb: DEFAULT_STORAGE_QUOTA_KB,
            max_touch_points: 0,
        },
        "DESKTOP_MACOS" => ResolvedIdentity {
            preset: effective_preset.clone(),
            user_agent: format!(
                "Mozilla/5.0 (Macintosh; Intel Mac OS X 10.15; rv:{fv}) Gecko/20100101 Firefox/{fv}"
            ),
            app_version: "5.0 (Macintosh)".to_string(),
            platform: "MacIntel".to_string(),
            oscpu: "Intel Mac OS X 10.15".to_string(),
            build_id: build_id.clone(),
            webgl_vendor: Some("Mozilla".to_string()),
            webgl_renderer: Some("Apple M2".to_string()),
            hardware_concurrency: 8,
            storage_quota_kb: DEFAULT_STORAGE_QUOTA_KB,
            max_touch_points: 0,
        },
        _ => ResolvedIdentity {
            preset: effective_preset.clone(),
            user_agent: format!(
                "Mozilla/5.0 (X11; Linux x86_64; rv:{fv}) Gecko/20100101 Firefox/{fv}"
            ),
            app_version: "5.0 (X11)".to_string(),
            platform: "Linux x86_64".to_string(),
            oscpu: "Linux x86_64".to_string(),
            build_id: build_id.clone(),
            webgl_vendor: Some("Mozilla".to_string()),
            webgl_renderer: Some("Mesa Intel(R) UHD Graphics 630 (CFL GT2)".to_string()),
            hardware_concurrency: 8,
            storage_quota_kb: DEFAULT_STORAGE_QUOTA_KB,
            max_touch_points: 0,
        },
    };
    let clean_custom = custom_user_agent.trim();
    if !clean_custom.is_empty() {
        base.user_agent = clean_custom.to_string();
    }
    Some(base)
}

pub fn build_rfp_overrides(mode: &str) -> String {
    match mode {
        "NATIVE_HARDENED" => [
            "+CanvasRandomization",
            "+EfficientCanvasRandomization",
            "+AudioContext",
            "+AudioSampleRate",
            "+WebGLRenderCapability",
            "+WebGLRenderInfo",
            "+WebGLVendorSanitize",
            "+WebGPULimits",
            "+WebGPUSubgroupSizes",
            "+DiskStorageLimit",
            "+MediaDevices",
            "+NetworkConnection",
            "+MaxTouchPointsCollapse",
            "+ScreenAvailToResolution",
            "+NavigatorHWConcurrencyTiered",
            "+FontVisibilityLangPack",
            "+FontVisibilityBaseSystem",
            "+ReduceTimerPrecision",
            "-CSSPrefersColorScheme",
            "-JSDateTimeUTC",
        ]
        .join(","),
        "STRICT" => "+AllTargets,-CSSPrefersColorScheme".to_string(),
        _ => String::new(),
    }
}

#[derive(Debug, Clone)]
pub struct ShieldConfig {
    pub desktop_mode: bool,
    pub stealth_mode_enabled: bool,
    pub fingerprinting_mode: String,
    pub identity_preset: String,
    pub screen_preset: String,
    pub color_scheme_override: String,
    pub web_rtc_policy: String,
    pub locale_override: String,
    pub prevent_language_fingerprinting: bool,
    pub spoof_web_gl_enabled: bool,
    pub webgl_renderer_override: String,
    pub spoof_device_specs_enabled: bool,
    pub hardware_concurrency_override: i64,
    pub block_sensors_and_battery: bool,
    pub geolocation_enabled: bool,
    pub geolocation_lat: f64,
    pub geolocation_lon: f64,
    pub geolocation_accuracy_meters: f64,
    pub proxy_active: bool,
    pub custom_user_agent: String,
    /// Current activity window width in dp (≈ CSS px); 0 = unknown.
    pub window_width_dp: i64,
}

fn color_scheme_value(override_name: &str) -> i64 {
    match override_name {
        "LIGHT" => 1,
        "DARK" => 0,
        _ => 2,
    }
}

pub fn build_native_gecko_prefs(
    config: &ShieldConfig,
    firefox_version: &str,
    gecko_view_version: &str,
    system_locale_tag: &str,
) -> Vec<PrefSpec> {
    let identity = resolve_desktop_identity(
        config.desktop_mode,
        config.stealth_mode_enabled,
        &config.identity_preset,
        firefox_version,
        gecko_view_version,
        &config.fingerprinting_mode,
        &config.custom_user_agent,
    );
    let mut prefs: Vec<PrefSpec> = Vec::new();
    let is_off = config.fingerprinting_mode == "OFF";

    // 01. Browser fingerprint identity
    match &identity {
        None => {
            for name in [
                "general.useragent.override",
                "general.appversion.override",
                "general.platform.override",
                "general.oscpu.override",
                "general.buildID.override",
                "general.useragent.compatMode.firefox",
            ] {
                prefs.push(spec(name, None));
            }
        }
        Some(id) => {
            prefs.push(spec("general.useragent.override", s(&id.user_agent)));
            prefs.push(spec("general.appversion.override", s(&id.app_version)));
            prefs.push(spec("general.platform.override", s(&id.platform)));
            prefs.push(spec("general.oscpu.override", s(&id.oscpu)));
            prefs.push(spec("general.buildID.override", s(&id.build_id)));
            prefs.push(spec(
                "general.useragent.compatMode.firefox",
                b(false),
            ));
        }
    }

    // 02. Screen & window
    prefs.push(spec(
        "layout.css.prefers-color-scheme.content-override",
        i(color_scheme_value(&config.color_scheme_override)),
    ));
    // Always clear stale layout.css.devPixelsPerPx from older prefs.js:
    // DextopApp owns DPR via GeckoRuntimeSettings.Builder.displayDensityOverride(),
    // and setting devPixelsPerPx asynchronously fights it (causing mid-load zoom jumps
    // and double-scaling on UHD_4K / post-update cold starts).
    prefs.push(spec("layout.css.devPixelsPerPx", None));
    // Cap the desktop floor at the current window width so a narrow
    // freeform (DeX) window fits its layout instead of scaling down 1280px.
    prefs.push(spec(
        "browser.viewport.desktopWidth",
        i(desktop_viewport_width_px(config.window_width_dp)),
    ));

    // 03. WebGL
    let effective_renderer = {
        let ov = config.webgl_renderer_override.trim();
        if ov.is_empty() {
            identity
                .as_ref()
                .and_then(|id| id.webgl_renderer.clone())
                .unwrap_or_default()
        } else {
            ov.to_string()
        }
    };
    let apply_webgl = config.spoof_web_gl_enabled
        && identity
            .as_ref()
            .map(|id| id.webgl_vendor.is_some())
            .unwrap_or(false)
        && !effective_renderer.is_empty()
        && config.fingerprinting_mode != "STRICT";
    if apply_webgl {
        let id = identity.as_ref().unwrap();
        prefs.push(spec(
            "webgl.override-unmasked-vendor",
            s(id.webgl_vendor.as_deref().unwrap_or("")),
        ));
        prefs.push(spec(
            "webgl.override-unmasked-renderer",
            s(&effective_renderer),
        ));
    } else {
        prefs.push(spec("webgl.override-unmasked-vendor", None));
        prefs.push(spec("webgl.override-unmasked-renderer", None));
    }
    prefs.push(spec(
        "webgl.sanitize-unmasked-renderer",
        if is_off { None } else { b(true) },
    ));

    // 04/05/10/11. RFP randomization stability
    if is_off {
        prefs.push(spec(
            "privacy.resistFingerprinting.randomization.daily_reset.enabled",
            None,
        ));
        prefs.push(spec(
            "privacy.resistFingerprinting.randomization.daily_reset.private.enabled",
            None,
        ));
    } else {
        let persist = config.fingerprinting_mode == "NATIVE_HARDENED";
        prefs.push(spec(
            "privacy.resistFingerprinting.randomization.daily_reset.enabled",
            b(!persist),
        ));
        prefs.push(spec(
            "privacy.resistFingerprinting.randomization.daily_reset.private.enabled",
            b(!persist),
        ));
    }

    // 06. Device specs & storage
    let is_spoofed_desktop = identity.is_some();
    let apply_device_spoof = config.spoof_device_specs_enabled
        && !is_off
        && (is_spoofed_desktop
            || config.fingerprinting_mode == "NATIVE_HARDENED"
            || config.fingerprinting_mode == "STRICT");
    if apply_device_spoof {
        let default_cores = if (2..=32).contains(&config.hardware_concurrency_override) {
            config.hardware_concurrency_override
        } else {
            identity
                .as_ref()
                .map(|id| id.hardware_concurrency)
                .unwrap_or(8)
        };
        let cores = if config.fingerprinting_mode == "STRICT" {
            2
        } else {
            default_cores
        };
        prefs.push(spec("dom.maxHardwareConcurrency", i(cores)));
        prefs.push(spec(
            "dom.quotaManager.temporaryStorage.fixedLimit",
            i(identity
                .as_ref()
                .map(|id| id.storage_quota_kb)
                .unwrap_or(DEFAULT_STORAGE_QUOTA_KB)),
        ));
    } else {
        prefs.push(spec("dom.maxHardwareConcurrency", None));
        prefs.push(spec("dom.quotaManager.temporaryStorage.fixedLimit", None));
    }

    // Touch / pointer alignment
    if is_spoofed_desktop {
        let id = identity.as_ref().unwrap();
        prefs.push(spec("dom.maxtouchpoints.testing.value", i(id.max_touch_points)));
        prefs.push(spec("dom.w3c_touch_events.enabled", i(0)));
        prefs.push(spec("dom.w3c_touch_events.legacy_apis.enabled", b(false)));
        prefs.push(spec(
            "ui.primaryPointerCapabilities",
            i(DESKTOP_POINTER_CAPABILITIES_FINE_HOVER),
        ));
        prefs.push(spec(
            "ui.allPointerCapabilities",
            i(DESKTOP_POINTER_CAPABILITIES_FINE_HOVER),
        ));
        prefs.push(spec("ui.touchDeviceSupportPresent", i(0)));
        prefs.push(spec("ui.pointingDeviceKinds", i(POINTING_DEVICE_MOUSE)));
        prefs.push(spec("media.webspeech.synth.enabled", b(false)));
    } else {
        for name in [
            "dom.maxtouchpoints.testing.value",
            "dom.w3c_touch_events.enabled",
            "dom.w3c_touch_events.legacy_apis.enabled",
            "ui.primaryPointerCapabilities",
            "ui.allPointerCapabilities",
            "ui.touchDeviceSupportPresent",
            "ui.pointingDeviceKinds",
            "media.webspeech.synth.enabled",
        ] {
            prefs.push(spec(name, None));
        }
    }

    // 07. Network info, sensors/battery, gamepad
    let suppress_mobile = !is_off && (config.desktop_mode || config.block_sensors_and_battery);
    if is_off {
        prefs.push(spec("dom.netinfo.enabled", None));
    } else {
        prefs.push(spec("dom.netinfo.enabled", b(!suppress_mobile)));
    }
    if !is_off && config.block_sensors_and_battery {
        prefs.push(spec("dom.battery.enabled", b(false)));
        prefs.push(spec("device.sensors.enabled", b(false)));
        prefs.push(spec("device.sensors.motion.enabled", b(false)));
        prefs.push(spec("device.sensors.orientation.enabled", b(false)));
        prefs.push(spec("device.sensors.ambientLight.enabled", b(false)));
        let disable_gamepad = config.fingerprinting_mode == "NATIVE_HARDENED"
            || config.fingerprinting_mode == "STRICT";
        prefs.push(spec(
            "dom.gamepad.enabled",
            if disable_gamepad { b(false) } else { None },
        ));
    } else {
        for name in [
            "dom.battery.enabled",
            "device.sensors.enabled",
            "device.sensors.motion.enabled",
            "device.sensors.orientation.enabled",
            "device.sensors.ambientLight.enabled",
            "dom.gamepad.enabled",
        ] {
            prefs.push(spec(name, None));
        }
    }

    // WebRTC
    if is_off && !config.proxy_active {
        for name in [
            "media.peerconnection.enabled",
            "media.peerconnection.ice.default_address_only",
            "media.peerconnection.ice.no_host",
            "media.peerconnection.ice.obfuscate_host_addresses",
            "media.peerconnection.ice.proxy_only",
            "media.peerconnection.ice.proxy_only_if_behind_proxy",
        ] {
            prefs.push(spec(name, None));
        }
    } else {
        let effective_policy = if config.proxy_active
            && config.web_rtc_policy != "DISABLED"
        {
            "DISABLE_NON_PROXIED_UDP"
        } else {
            config.web_rtc_policy.as_str()
        };
        let enabled = "media.peerconnection.enabled";
        let dao = "media.peerconnection.ice.default_address_only";
        let no_host = "media.peerconnection.ice.no_host";
        let obfuscate = "media.peerconnection.ice.obfuscate_host_addresses";
        let proxy_only = "media.peerconnection.ice.proxy_only";
        let proxy_behind = "media.peerconnection.ice.proxy_only_if_behind_proxy";
        match effective_policy {
            "DISABLED" => {
                prefs.push(spec(enabled, b(false)));
                prefs.push(spec(dao, b(true)));
                prefs.push(spec(no_host, b(true)));
                prefs.push(spec(proxy_only, b(true)));
            }
            "DISABLE_NON_PROXIED_UDP" => {
                prefs.push(spec(enabled, b(true)));
                prefs.push(spec(dao, b(true)));
                prefs.push(spec(no_host, b(true)));
                prefs.push(spec(obfuscate, b(true)));
                prefs.push(spec(proxy_only, b(true)));
            }
            "DEFAULT_OBFUSCATED" => {
                prefs.push(spec(enabled, b(true)));
                prefs.push(spec(dao, b(false)));
                prefs.push(spec(no_host, b(false)));
                prefs.push(spec(obfuscate, b(true)));
                prefs.push(spec(proxy_only, b(false)));
                prefs.push(spec(proxy_behind, b(false)));
            }
            _ => {
                // PUBLIC_INTERFACE_ONLY
                prefs.push(spec(enabled, b(true)));
                prefs.push(spec(dao, b(true)));
                prefs.push(spec(no_host, b(true)));
                prefs.push(spec(obfuscate, b(true)));
                prefs.push(spec(proxy_only, b(false)));
                prefs.push(spec(proxy_behind, b(true)));
            }
        }
    }

    // 07b. Geolocation provider
    let geo_valid = config.geolocation_enabled
        && !config.geolocation_lat.is_nan()
        && !config.geolocation_lon.is_nan()
        && (-90.0..=90.0).contains(&config.geolocation_lat)
        && (-180.0..=180.0).contains(&config.geolocation_lon);
    if geo_valid {
        let acc = if config.geolocation_accuracy_meters.is_finite() {
            config.geolocation_accuracy_meters
        } else {
            100.0
        }
        .clamp(10.0, 50_000.0);
        let data_uri = format!(
            "data:application/json,{{\"location\":{{\"lat\":{:.6},\"lng\":{:.6}}},\"accuracy\":{:.1}}}",
            config.geolocation_lat, config.geolocation_lon, acc
        );
        prefs.push(spec("geo.enabled", b(true)));
        prefs.push(spec("geo.provider.testing", b(true)));
        prefs.push(spec("geo.provider.network.url", s(&data_uri)));
    } else {
        prefs.push(spec("geo.provider.testing", None));
        prefs.push(spec("geo.provider.network.url", None));
    }

    // 08. Locale & language
    let locale_applies = !config.locale_override.trim().is_empty()
        || config.fingerprinting_mode == "STRICT"
        || (!is_off && config.prevent_language_fingerprinting);
    if locale_applies {
        let tag = resolve_effective_locale_tag(
            &config.fingerprinting_mode,
            &config.locale_override,
            system_locale_tag,
        );
        let strict_only = config.fingerprinting_mode == "STRICT";
        let intl = crate::adblock::build_intl_accept_languages_pref(Some(&tag), strict_only);
        prefs.push(spec("intl.accept_languages", s(&intl)));
        prefs.push(spec("intl.locale.requested", s(&tag)));
        prefs.push(spec(
            "privacy.spoof_english",
            i(if tag.to_lowercase().starts_with("en") {
                2
            } else {
                1
            }),
        ));
    } else {
        prefs.push(spec("intl.accept_languages", None));
        prefs.push(spec("intl.locale.requested", None));
        prefs.push(spec("privacy.spoof_english", None));
    }

    // 09. Headers & tracking hygiene
    prefs.push(spec("browser.send_pings", if is_off { None } else { b(false) }));
    prefs.push(spec(
        "network.http.referer.XOriginTrimmingPolicy",
        if is_off { None } else { i(2) },
    ));
    prefs.push(spec(
        "dom.security.https_only_mode_pbm",
        None,
    ));

    prefs
}

#[cfg(test)]
mod tests {
    use super::*;

    fn pref<'a>(prefs: &'a [PrefSpec], name: &str) -> Option<&'a PrefValue> {
        prefs
            .iter()
            .find(|p| p.name == name)
            .and_then(|p| p.value.as_ref())
    }

    #[test]
    fn build_id_derivation() {
        assert_eq!(
            resolve_build_id_from_gecko_view_version("162.0.20261204170453"),
            "20261204170453"
        );
        assert_eq!(
            resolve_build_id_from_gecko_view_version("162.0"),
            FIREFOX_STANDARD_BUILD_ID
        );
        assert_eq!(
            resolve_build_id_from_gecko_view_version("garbage"),
            FIREFOX_STANDARD_BUILD_ID
        );
    }

    #[test]
    fn identity_coherence_and_off() {
        let win = resolve_desktop_identity(
            true,
            true,
            "DESKTOP_WINDOWS_11",
            "161.0",
            "162.0.20261204170453",
            "STANDARD",
            "",
        )
        .unwrap();
        assert_eq!(win.platform, "Win32");
        assert!(win.user_agent.contains("rv:161.0"));
        assert!(resolve_desktop_identity(
            true,
            true,
            "DESKTOP_WINDOWS_11",
            "161.0",
            "162.0.20261204170453",
            "OFF",
            ""
        )
        .is_none());
        let linux = resolve_desktop_identity(
            true,
            false,
            "NATIVE_STEALTH_LINUX",
            "161.0",
            "162.0.20261204170453",
            "STANDARD",
            "",
        )
        .unwrap();
        assert_eq!(linux.preset, "DESKTOP_WINDOWS_11");
    }

    fn base_config() -> ShieldConfig {
        ShieldConfig {
            desktop_mode: true,
            stealth_mode_enabled: true,
            fingerprinting_mode: "STANDARD".to_string(),
            identity_preset: "DESKTOP_WINDOWS_11".to_string(),
            screen_preset: "FHD_1080P".to_string(),
            color_scheme_override: "DARK".to_string(),
            web_rtc_policy: "DISABLE_NON_PROXIED_UDP".to_string(),
            locale_override: "en-US".to_string(),
            prevent_language_fingerprinting: true,
            spoof_web_gl_enabled: true,
            webgl_renderer_override: String::new(),
            spoof_device_specs_enabled: true,
            hardware_concurrency_override: 0,
            block_sensors_and_battery: true,
            geolocation_enabled: false,
            geolocation_lat: 0.0,
            geolocation_lon: 0.0,
            geolocation_accuracy_meters: 100.0,
            proxy_active: false,
            custom_user_agent: String::new(),
            window_width_dp: 0,
        }
    }

    #[test]
    fn desktop_viewport_width_caps_floor_at_window() {
        assert_eq!(desktop_viewport_width_px(0), 1280);
        assert_eq!(desktop_viewport_width_px(-1), 1280);
        assert_eq!(desktop_viewport_width_px(360), 360);
        assert_eq!(desktop_viewport_width_px(768), 768);
        assert_eq!(desktop_viewport_width_px(1280), 1280);
        assert_eq!(desktop_viewport_width_px(1920), 1280);

        let mut cfg = base_config();
        cfg.window_width_dp = 768;
        let prefs = build_native_gecko_prefs(&cfg, "161.0", "162.0.20261204170453", "en-US");
        assert_eq!(
            pref(&prefs, "browser.viewport.desktopWidth"),
            Some(&PrefValue::Int(768))
        );
    }

    #[test]
    fn prefs_align_vectors() {
        let prefs = build_native_gecko_prefs(&base_config(), "161.0", "162.0.20261204170453", "id-ID");
        assert_eq!(pref(&prefs, "general.platform.override"), Some(&PrefValue::Str("Win32".into())));
        assert_eq!(pref(&prefs, "dom.maxHardwareConcurrency"), Some(&PrefValue::Int(8)));
        assert_eq!(pref(&prefs, "layout.css.devPixelsPerPx"), None);
        assert_eq!(
            pref(&prefs, "intl.accept_languages"),
            Some(&PrefValue::Str("en-US, en".into()))
        );
        assert_eq!(pref(&prefs, "dom.gamepad.enabled"), None);
    }

    #[test]
    fn prefs_off_cleans_but_keeps_viewport() {
        let mut cfg = base_config();
        cfg.fingerprinting_mode = "OFF".to_string();
        let prefs = build_native_gecko_prefs(&cfg, "161.0", "162.0.20261204170453", "en-US");
        assert_eq!(pref(&prefs, "general.useragent.override"), None);
        assert_eq!(
            pref(&prefs, "browser.viewport.desktopWidth"),
            Some(&PrefValue::Int(1280))
        );
        assert_eq!(pref(&prefs, "browser.send_pings"), None);
    }

    #[test]
    fn rfp_and_seed_and_locale() {
        assert_eq!(build_rfp_overrides("STRICT"), "+AllTargets,-CSSPrefersColorScheme");
        assert!(build_rfp_overrides("NATIVE_HARDENED").contains("+CanvasRandomization"));
        assert!(is_valid_seed(Some("0123456789abcdef0123456789abcdef")));
        assert!(!is_valid_seed(Some("bad-seed")));
        assert_eq!(normalize_locale_tag(Some("en_us")), "en-US");
        assert_eq!(normalize_locale_tag(Some("12345")), "");
        assert_eq!(
            normalize_timezone_id(Some("america/new_york")),
            "America/New_York"
        );
        assert_eq!(normalize_timezone_id(Some("Not/AZone")), "");
        assert_eq!(normalize_timezone_id(Some("  Asia/Jakarta ")), "Asia/Jakarta");
    }
}
