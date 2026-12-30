//! Profile & proxy pure logic: proxy URI/list parsing (`ProxyParser`),
//! proxy display formatting, geolocation data URIs, country→locale mapping,
//! geo-IP response parsing (`ProxyChecker.parseGeoJson`), the desktop GPU
//! catalog, profile context IDs, saved-proxy titles, proxy Gecko prefs, and
//! the OHTTP relay user-agent. Mirrors `BrowserProfileModels.kt`,
//! `ProxyChecker.kt`, `LocalProxyBridge.kt` (pure parts), and
//! `ObliviousHttpRelayBridge.kt`.

use crate::fingerprint::{spec_pub, PrefSpec, PrefValue};

#[derive(Debug, Clone, PartialEq)]
pub struct ParsedProxy {
    pub type_name: String,
    pub host: String,
    pub port: i64,
    pub username: String,
    pub password: String,
}

pub fn proxy_short_label(type_name: &str) -> &'static str {
    match type_name {
        "HTTP" => "HTTP",
        "HTTPS" => "HTTPS",
        "SOCKS5" => "SOCKS5",
        "SOCKS4A" => "SOCKS4a",
        _ => "Direct",
    }
}

pub fn proxy_is_enabled(type_name: &str, host: &str, port: i64) -> bool {
    type_name != "DIRECT" && !host.trim().is_empty() && (1..=65535).contains(&port)
}

pub fn proxy_display_summary(
    type_name: &str,
    host: &str,
    port: i64,
    country_code: &str,
    ip: &str,
    latency_ms: i64,
) -> String {
    if !proxy_is_enabled(type_name, host, port) {
        return "Direct".to_string();
    }
    let short = proxy_short_label(type_name);
    let mut loc_parts: Vec<String> = Vec::new();
    if !country_code.trim().is_empty() {
        loc_parts.push(country_code.to_uppercase());
    }
    if !ip.trim().is_empty() {
        loc_parts.push(ip.to_string());
    }
    let loc = loc_parts.join(" · ");
    let latency = if latency_ms >= 0 {
        format!(" ({latency_ms}ms)")
    } else {
        String::new()
    };
    if !loc.is_empty() {
        format!("{short} · {loc}{latency}")
    } else {
        format!("{short} · {host}:{port}{latency}")
    }
}

pub fn proxy_compact_badge(type_name: &str, host: &str, port: i64, country_code: &str) -> String {
    if !proxy_is_enabled(type_name, host, port) {
        return String::new();
    }
    let short = proxy_short_label(type_name);
    let cc = country_code.trim().to_uppercase();
    if !cc.is_empty() {
        format!("{short} {cc}")
    } else {
        short.to_string()
    }
}

pub fn saved_proxy_display_title(
    label: &str,
    type_name: &str,
    host: &str,
    port: i64,
    country_code: &str,
) -> String {
    let trimmed = label.trim();
    let base = if trimmed.is_empty() {
        format!("{} · {host}:{port}", proxy_short_label(type_name))
    } else {
        trimmed.to_string()
    };
    let cc = country_code.trim().to_uppercase();
    if !cc.is_empty() && !base.contains(&cc) {
        format!("{base} [{cc}]")
    } else {
        base
    }
}

fn parse_port(s: &str) -> Option<i64> {
    let p: i64 = s.trim().parse().ok()?;
    if (1..=65535).contains(&p) {
        Some(p)
    } else {
        None
    }
}

fn parse_host_port(raw: &str) -> Option<(String, i64)> {
    let clean = raw.trim();
    if let Some(rest) = clean.strip_prefix('[') {
        let close = rest.find(']')?;
        if close == 0 {
            return None;
        }
        let host = rest[..close].trim().to_string();
        let port_str = rest[close + 1..].strip_prefix(':')?;
        let port = parse_port(port_str)?;
        return Some((host, port));
    }
    let colon = clean.rfind(':')?;
    if colon == 0 {
        return None;
    }
    let host = clean[..colon].trim();
    if host.is_empty() {
        return None;
    }
    let port = parse_port(&clean[colon + 1..])?;
    Some((host.to_string(), port))
}

/// Percent-decode like `java.net.URI(...).userInfo`, falling back to the raw
/// string on any malformed escape or illegal character.
pub fn decode_uri_component(raw: &str) -> String {
    if raw.bytes().any(|b| b <= b' ' || matches!(b, b'<' | b'>' | b'"' | b'^' | b'`' | b'{' | b'}' | b'|' | b'\\')) {
        return raw.to_string();
    }
    let bytes = raw.as_bytes();
    let mut out: Vec<u8> = Vec::with_capacity(bytes.len());
    let mut i = 0;
    while i < bytes.len() {
        if bytes[i] == b'%' {
            if i + 2 >= bytes.len() {
                return raw.to_string();
            }
            let hex = |b: u8| -> Option<u8> {
                match b {
                    b'0'..=b'9' => Some(b - b'0'),
                    b'a'..=b'f' => Some(b - b'a' + 10),
                    b'A'..=b'F' => Some(b - b'A' + 10),
                    _ => None,
                }
            };
            match (hex(bytes[i + 1]), hex(bytes[i + 2])) {
                (Some(h), Some(l)) => out.push((h << 4) | l),
                _ => return raw.to_string(),
            }
            i += 3;
        } else {
            out.push(bytes[i]);
            i += 1;
        }
    }
    String::from_utf8(out).unwrap_or_else(|_| raw.to_string())
}

pub fn parse_proxy(raw_input: &str, default_type: &str) -> Option<ParsedProxy> {
    let raw = raw_input.trim();
    if raw.is_empty() {
        return None;
    }
    let (parsed_type, remainder): (String, String) =
        match parse_scheme(raw) {
            Some((scheme, rest)) => {
                let t = match scheme.as_str() {
                    "http" => "HTTP",
                    "https" => "HTTPS",
                    "socks" | "socks5" | "socks5h" => "SOCKS5",
                    "socks4" | "socks4a" => "SOCKS4A",
                    _ => return None,
                };
                let rem = rest.trim();
                let rem = rem.split('/').next().unwrap_or("");
                (t.to_string(), rem.to_string())
            }
            None => {
                let t = if default_type == "DIRECT" {
                    "HTTP"
                } else {
                    default_type
                };
                (
                    t.to_string(),
                    raw.split('/').next().unwrap_or("").to_string(),
                )
            }
        };
    let remainder = remainder.as_str();

    // Case 1: user:pass@host:port
    if let Some(at) = remainder.rfind('@') {
        if at == 0 {
            return None;
        }
        let creds = &remainder[..at];
        let host_port = &remainder[at + 1..];
        let (host, port) = parse_host_port(host_port)?;
        let (user_raw, pass_raw) = match creds.find(':') {
            Some(c) => (&creds[..c], &creds[c + 1..]),
            None => (creds, ""),
        };
        return Some(ParsedProxy {
            type_name: parsed_type,
            host,
            port,
            username: decode_uri_component(user_raw),
            password: decode_uri_component(pass_raw),
        });
    }

    // Case 2: [ipv6]:port[:user[:pass]]
    if let Some(rest) = remainder.strip_prefix('[') {
        let close = rest.find(']')?;
        if close == 0 {
            return None;
        }
        let host = rest[..close].trim().to_string();
        let after = &rest[close + 1..];
        if !after.starts_with(':') {
            return None;
        }
        let parts: Vec<&str> = after[1..].split(':').collect();
        let port = parts.first().and_then(|p| parse_port(p))?;
        let user = parts.get(1).copied().unwrap_or("").to_string();
        let pass = if parts.len() > 2 {
            parts[2..].join(":")
        } else {
            String::new()
        };
        return Some(ParsedProxy {
            type_name: parsed_type,
            host,
            port,
            username: user,
            password: pass,
        });
    }

    // Case 3: host:port[:user:pass]
    let parts: Vec<&str> = remainder.split(':').collect();
    match parts.len() {
        2 => {
            let host = parts[0].trim();
            let port = parse_port(parts[1])?;
            if host.is_empty() {
                return None;
            }
            Some(ParsedProxy {
                type_name: parsed_type,
                host: host.to_string(),
                port,
                username: String::new(),
                password: String::new(),
            })
        }
        n if n >= 4 => {
            let host = parts[0].trim();
            let port = parse_port(parts[1])?;
            if host.is_empty() {
                return None;
            }
            Some(ParsedProxy {
                type_name: parsed_type,
                host: host.to_string(),
                port,
                username: parts[2].to_string(),
                password: parts[3..].join(":"),
            })
        }
        _ => None,
    }
}

fn parse_scheme(raw: &str) -> Option<(String, String)> {
    let idx = raw.find("://")?;
    let scheme = &raw[..idx];
    if scheme.is_empty()
        || !scheme
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'+' | b'.' | b'-'))
    {
        return None;
    }
    let rest = &raw[idx + 3..];
    if rest.is_empty() || rest.contains('\n') {
        return None;
    }
    Some((scheme.to_lowercase(), rest.to_string()))
}

pub fn parse_proxy_bulk(raw_lines: &str, default_type: &str) -> Vec<ParsedProxy> {
    if raw_lines.trim().is_empty() {
        return Vec::new();
    }
    raw_lines
        .lines()
        .map(|l| l.trim())
        .filter(|l| !l.is_empty() && !l.starts_with('#') && !l.starts_with("//"))
        .filter_map(|line| parse_proxy(line, default_type))
        .collect()
}

pub fn geolocation_valid(enabled: bool, lat: f64, lon: f64) -> bool {
    enabled
        && !lat.is_nan()
        && !lon.is_nan()
        && (-90.0..=90.0).contains(&lat)
        && (-180.0..=180.0).contains(&lon)
}

pub fn geolocation_data_uri(lat: f64, lon: f64, accuracy_meters: f64) -> String {
    let acc = if accuracy_meters.is_finite() {
        accuracy_meters.clamp(10.0, 50_000.0)
    } else {
        50.0
    };
    format!(
        "data:application/json,{{\"location\":{{\"lat\":{lat:.6},\"lng\":{lon:.6}}},\"accuracy\":{acc:.1}}}"
    )
}

pub fn country_locale(country_code: Option<&str>) -> String {
    let code = country_code.unwrap_or("").trim().to_uppercase();
    if code.is_empty() {
        return String::new();
    }
    let mapped = match code.as_str() {
        "US" => "en-US",
        "GB" | "UK" => "en-GB",
        "CA" => "en-CA",
        "AU" => "en-AU",
        "NZ" => "en-NZ",
        "IE" => "en-IE",
        "SG" => "en-SG",
        "ID" => "id-ID",
        "MY" => "ms-MY",
        "PH" => "en-PH",
        "IN" => "en-IN",
        "DE" => "de-DE",
        "AT" => "de-AT",
        "CH" => "de-CH",
        "FR" => "fr-FR",
        "BE" => "fr-BE",
        "NL" => "nl-NL",
        "ES" => "es-ES",
        "MX" => "es-MX",
        "AR" => "es-AR",
        "IT" => "it-IT",
        "PT" => "pt-PT",
        "BR" => "pt-BR",
        "JP" => "ja-JP",
        "KR" => "ko-KR",
        "TW" => "zh-TW",
        "HK" => "zh-HK",
        "CN" => "zh-CN",
        "VN" => "vi-VN",
        "TH" => "th-TH",
        "PL" => "pl-PL",
        "SE" => "sv-SE",
        "NO" => "nb-NO",
        "DK" => "da-DK",
        "FI" => "fi-FI",
        "CZ" => "cs-CZ",
        "TR" => "tr-TR",
        "RU" => "ru-RU",
        "UA" => "uk-UA",
        "AE" => "en-AE",
        "SA" => "ar-SA",
        "ZA" => "en-ZA",
        _ => return "en-US".to_string(),
    };
    mapped.to_string()
}

#[derive(Debug, Clone)]
pub struct GeoResult {
    pub ok: bool,
    pub exit_ip: String,
    pub country: String,
    pub country_code: String,
    pub city: String,
    pub timezone: String,
    pub suggested_locale: String,
    pub isp: String,
    pub latitude: Option<f64>,
    pub longitude: Option<f64>,
    pub latency_ms: i64,
    pub error_message: String,
}

fn geo_error(msg: &str) -> GeoResult {
    GeoResult {
        ok: false,
        exit_ip: String::new(),
        country: String::new(),
        country_code: String::new(),
        city: String::new(),
        timezone: String::new(),
        suggested_locale: String::new(),
        isp: String::new(),
        latitude: None,
        longitude: None,
        latency_ms: -1,
        error_message: msg.to_string(),
    }
}

pub fn parse_geo_json(raw_json: &str, provider: &str, latency_ms: i64) -> GeoResult {
    let obj: serde_json::Value = match serde_json::from_str(raw_json) {
        Ok(v) => v,
        Err(e) => return geo_error(&format!("Invalid geo JSON: {e}")),
    };
    let get_str = |key: &str| -> String {
        obj.get(key)
            .and_then(|v| v.as_str())
            .unwrap_or("")
            .to_string()
    };
    let get_f64 = |key: &str| -> Option<f64> {
        obj.get(key)
            .and_then(|v| v.as_f64())
            .filter(|v| !v.is_nan())
    };
    if provider == "ipwho.is" {
        if obj.get("success").and_then(|v| v.as_bool()) == Some(false) {
            let msg = obj
                .get("message")
                .and_then(|v| v.as_str())
                .unwrap_or("Geo lookup rejected");
            return geo_error(msg);
        }
        let ip = get_str("ip");
        if ip.trim().is_empty() {
            return geo_error("Empty IP response");
        }
        let cc = get_str("country_code").to_uppercase();
        let tz = obj
            .get("timezone")
            .and_then(|t| t.get("id"))
            .and_then(|v| v.as_str())
            .unwrap_or("")
            .to_string();
        let conn = obj.get("connection").cloned().unwrap_or(serde_json::Value::Null);
        let isp_raw = conn
            .get("isp")
            .and_then(|v| v.as_str())
            .unwrap_or("")
            .to_string();
        let isp = if isp_raw.trim().is_empty() {
            conn.get("org")
                .and_then(|v| v.as_str())
                .unwrap_or("")
                .to_string()
        } else {
            isp_raw
        };
        let suggested = country_locale(Some(&cc));
        GeoResult {
            ok: true,
            exit_ip: ip,
            country: get_str("country"),
            country_code: cc,
            city: get_str("city"),
            timezone: tz,
            suggested_locale: suggested,
            isp,
            latitude: get_f64("latitude"),
            longitude: get_f64("longitude"),
            latency_ms,
            error_message: String::new(),
        }
    } else {
        if obj.get("error").and_then(|v| v.as_bool()) == Some(true) {
            let msg = obj
                .get("reason")
                .and_then(|v| v.as_str())
                .unwrap_or("Geo lookup error");
            return geo_error(msg);
        }
        let ip = get_str("ip");
        if ip.trim().is_empty() {
            return geo_error("Empty IP response");
        }
        let cc = get_str("country_code").to_uppercase();
        let suggested = country_locale(Some(&cc));
        GeoResult {
            ok: true,
            exit_ip: ip,
            country: get_str("country_name"),
            country_code: cc,
            city: get_str("city"),
            timezone: get_str("timezone"),
            suggested_locale: suggested,
            isp: get_str("org"),
            latitude: get_f64("latitude"),
            longitude: get_f64("longitude"),
            latency_ms,
            error_message: String::new(),
        }
    }
}

pub fn gpu_options_for_preset(preset: &str) -> Vec<(String, String)> {
    let raw: &[(&str, &str)] = match preset {
        "DESKTOP_WINDOWS_11" => &[
            ("RTX 3060 (D3D11)", "ANGLE (NVIDIA, NVIDIA GeForce RTX 3060 Direct3D11 vs_5_0 ps_5_0, D3D11)"),
            ("RTX 4070 (D3D11)", "ANGLE (NVIDIA, NVIDIA GeForce RTX 4070 Direct3D11 vs_5_0 ps_5_0, D3D11)"),
            ("RTX 4060 (D3D11)", "ANGLE (NVIDIA, NVIDIA GeForce RTX 4060 Direct3D11 vs_5_0 ps_5_0, D3D11)"),
            ("GTX 1660 SUPER", "ANGLE (NVIDIA, NVIDIA GeForce GTX 1660 SUPER Direct3D11 vs_5_0 ps_5_0, D3D11)"),
            ("Intel Iris Xe", "ANGLE (Intel, Intel(R) Iris(R) Xe Graphics Direct3D11 vs_5_0 ps_5_0, D3D11)"),
            ("Intel UHD 630", "ANGLE (Intel, Intel(R) UHD Graphics 630 Direct3D11 vs_5_0 ps_5_0, D3D11)"),
            ("AMD RX 6700 XT", "ANGLE (AMD, AMD Radeon RX 6700 XT Direct3D11 vs_5_0 ps_5_0, D3D11)"),
        ],
        "DESKTOP_MACOS" => &[
            ("Apple M2", "Apple M2"),
            ("Apple M3", "Apple M3"),
            ("Apple M1", "Apple M1"),
            ("Apple M1 Pro", "Apple M1 Pro"),
            ("Apple M2 Pro", "Apple M2 Pro"),
            ("Intel Iris Plus 645", "Intel(R) Iris(TM) Plus Graphics 645"),
        ],
        _ => &[
            ("Mesa Intel UHD 630", "Mesa Intel(R) UHD Graphics 630 (CFL GT2)"),
            ("Mesa Intel Iris Xe", "Mesa Intel(R) Xe Graphics (TGL GT2)"),
            ("Mesa Intel HD 620", "Mesa Intel(R) HD Graphics 620 (KBL GT2)"),
            ("AMD Radeon RX 6600", "AMD Radeon RX 6600 (radeonsi, navi23, LLVM 17.0.6, DRM 3.54)"),
            ("AMD Radeon Graphics", "AMD Radeon Graphics (radeonsi, renoir, LLVM 17.0.6, DRM 3.54)"),
        ],
    };
    raw.iter()
        .map(|(a, b)| (a.to_string(), b.to_string()))
        .collect()
}

pub fn gpu_short_label_for(preset: &str, renderer: &str) -> String {
    let opts = gpu_options_for_preset(preset);
    if renderer.trim().is_empty() {
        return opts.first().map(|o| o.0.clone()).unwrap_or_default();
    }
    opts.iter()
        .find(|o| o.1 == renderer)
        .map(|o| o.0.clone())
        .unwrap_or_else(|| renderer.chars().take(28).collect())
}

pub fn new_context_id(profile_id: &str) -> String {
    let stripped: String = profile_id.chars().filter(|&c| c != '-').take(16).collect();
    format!("dextop_profile_{stripped}")
}

pub fn effective_hardware_concurrency(override_value: i64) -> i64 {
    if (2..=32).contains(&override_value) {
        override_value
    } else {
        8
    }
}

pub fn hardware_summary(
    preset_short_label: &str,
    effective_gpu_label: &str,
    effective_cores: i64,
    screen_label: &str,
) -> String {
    format!("{preset_short_label} · {effective_gpu_label} · {effective_cores}c · {screen_label}")
}

pub fn basic_auth_header(username: &str, password: &str) -> String {
    format!(
        "Basic {}",
        crate::b64_encode(format!("{username}:{password}").as_bytes())
    )
}

pub fn format_authority(host: &str, port: i64) -> String {
    if host.contains(':') && !host.starts_with('[') {
        format!("[{host}]:{port}")
    } else {
        format!("{host}:{port}")
    }
}

pub fn is_numeric_ip_literal(host: &str) -> bool {
    let clean = host
        .strip_prefix('[')
        .map(|s| s.strip_suffix(']').unwrap_or(s))
        .unwrap_or(host);
    if clean.contains(':') {
        return true;
    }
    clean.bytes().all(|b| b.is_ascii_digit() || b == b'.')
}

pub fn relay_user_agent(firefox_version: &str, android_version: &str) -> String {
    let clean_android = {
        let t = android_version.trim();
        if t.is_empty() { "16".to_string() } else { t.to_string() }
    };
    let clean_ff = {
        let t = firefox_version.trim();
        if t.is_empty() {
            "161.0".to_string()
        } else {
            t.to_string()
        }
    };
    format!(
        "Mozilla/5.0 (Android {clean_android}; Mobile; rv:{clean_ff}) Gecko/{clean_ff} Firefox/{clean_ff}"
    )
}

fn ascii_bytes(s: &str) -> Vec<u8> {
    s.bytes()
        .map(|b| if b < 0x80 { b } else { b'?' })
        .collect()
}

pub fn socks5_greeting_bytes(has_auth: bool) -> Vec<u8> {
    if has_auth {
        vec![0x05, 0x02, 0x00, 0x02]
    } else {
        vec![0x05, 0x01, 0x00]
    }
}

/// RFC1929 username/password subnegotiation block; None if either
/// credential exceeds 255 UTF-8 bytes.
pub fn socks5_auth_bytes(username: &str, password: &str) -> Option<Vec<u8>> {
    let u = username.as_bytes();
    let p = password.as_bytes();
    if u.len() > 255 || p.len() > 255 {
        return None;
    }
    let mut out = Vec::with_capacity(3 + u.len() + p.len());
    out.push(0x01);
    out.push(u.len() as u8);
    out.extend_from_slice(u);
    out.push(p.len() as u8);
    out.extend_from_slice(p);
    Some(out)
}

/// CONNECT request with ATYP=0x03 (domain), so DNS resolves at the proxy.
/// None if the ASCII host exceeds 255 bytes.
pub fn socks5_connect_request(target_host: &str, target_port: i64) -> Option<Vec<u8>> {
    let host = ascii_bytes(target_host);
    if host.len() > 255 {
        return None;
    }
    let mut out = Vec::with_capacity(7 + host.len());
    out.push(0x05);
    out.push(0x01);
    out.push(0x00);
    out.push(0x03);
    out.push(host.len() as u8);
    out.extend_from_slice(&host);
    out.push(((target_port >> 8) & 0xFF) as u8);
    out.push((target_port & 0xFF) as u8);
    Some(out)
}

pub fn socks4a_request(target_host: &str, target_port: i64, username: &str) -> Vec<u8> {
    if target_host.is_empty()
        || target_host.contains('\0')
        || username.contains('\0')
        || !(1..=65535).contains(&target_port)
    {
        return Vec::new();
    }
    let user: &[u8] = username.as_bytes();
    let host: Vec<u8> = ascii_bytes(target_host);
    let mut out = Vec::with_capacity(10 + user.len() + host.len());
    out.push(0x04);
    out.push(0x01);
    out.push(((target_port >> 8) & 0xFF) as u8);
    out.push((target_port & 0xFF) as u8);
    out.extend_from_slice(&[0x00, 0x00, 0x00, 0x01]);
    out.extend_from_slice(user);
    out.push(0x00);
    out.extend_from_slice(&host);
    out.push(0x00);
    out
}

pub fn http_connect_request(
    target_host: &str,
    target_port: i64,
    auth_header_value: Option<&str>,
) -> Vec<u8> {
    let clean_host = target_host.replace(['\r', '\n', '\0'], "");
    let authority = format_authority(&clean_host, target_port);
    let mut text = format!(
        "CONNECT {authority} HTTP/1.1\r\nHost: {authority}\r\nProxy-Connection: keep-alive\r\n"
    );
    if let Some(auth) = auth_header_value {
        let clean_auth = auth.replace(['\r', '\n', '\0'], "");
        text.push_str(&format!("Proxy-Authorization: {clean_auth}\r\n"));
    }
    text.push_str("\r\n");
    ascii_bytes(&text)
}

pub fn build_proxy_gecko_prefs(
    type_name: &str,
    is_enabled: bool,
    local_bridge_port: i64,
) -> Vec<PrefSpec> {
    let mut prefs = Vec::new();
    if !is_enabled || !(1..=65535).contains(&local_bridge_port) {
        prefs.push(spec_pub("network.proxy.type", Some(PrefValue::Int(0))));
        for name in [
            "network.proxy.http",
            "network.proxy.http_port",
            "network.proxy.ssl",
            "network.proxy.ssl_port",
            "network.proxy.socks",
            "network.proxy.socks_port",
            "network.proxy.socks_version",
            "network.proxy.socks_remote_dns",
            "network.proxy.share_proxy_settings",
            "network.proxy.no_proxies_on",
            "network.http.http3.enable",
            "network.http.http3.enabled",
            "network.dns.disablePrefetch",
            "network.prefetch-next",
            "network.trr.mode",
        ] {
            prefs.push(spec_pub(name, None));
        }
        return prefs;
    }
    prefs.push(spec_pub("network.proxy.type", Some(PrefValue::Int(1))));
    prefs.push(spec_pub(
        "network.proxy.no_proxies_on",
        Some(PrefValue::Str("localhost, 127.0.0.1".to_string())),
    ));
    prefs.push(spec_pub(
        "network.proxy.allow_hijacking_localhost",
        Some(PrefValue::Bool(false)),
    ));
    prefs.push(spec_pub(
        "network.proxy.share_proxy_settings",
        Some(PrefValue::Bool(false)),
    ));
    let is_socks = type_name == "SOCKS5" || type_name == "SOCKS4A";
    if is_socks {
        prefs.push(spec_pub("network.proxy.socks", Some(PrefValue::Str("127.0.0.1".into()))));
        prefs.push(spec_pub(
            "network.proxy.socks_port",
            Some(PrefValue::Int(local_bridge_port)),
        ));
        prefs.push(spec_pub("network.proxy.socks_version", Some(PrefValue::Int(5))));
        prefs.push(spec_pub(
            "network.proxy.socks_remote_dns",
            Some(PrefValue::Bool(true)),
        ));
        prefs.push(spec_pub("network.proxy.http", Some(PrefValue::Str(String::new()))));
        prefs.push(spec_pub("network.proxy.http_port", Some(PrefValue::Int(0))));
        prefs.push(spec_pub("network.proxy.ssl", Some(PrefValue::Str(String::new()))));
        prefs.push(spec_pub("network.proxy.ssl_port", Some(PrefValue::Int(0))));
    } else {
        prefs.push(spec_pub("network.proxy.http", Some(PrefValue::Str("127.0.0.1".into()))));
        prefs.push(spec_pub(
            "network.proxy.http_port",
            Some(PrefValue::Int(local_bridge_port)),
        ));
        prefs.push(spec_pub("network.proxy.ssl", Some(PrefValue::Str("127.0.0.1".into()))));
        prefs.push(spec_pub(
            "network.proxy.ssl_port",
            Some(PrefValue::Int(local_bridge_port)),
        ));
        prefs.push(spec_pub("network.proxy.socks", Some(PrefValue::Str(String::new()))));
        prefs.push(spec_pub("network.proxy.socks_port", Some(PrefValue::Int(0))));
        prefs.push(spec_pub(
            "network.proxy.socks_remote_dns",
            Some(PrefValue::Bool(true)),
        ));
    }
    prefs.push(spec_pub("network.http.http3.enable", Some(PrefValue::Bool(false))));
    prefs.push(spec_pub("network.http.http3.enabled", Some(PrefValue::Bool(false))));
    prefs.push(spec_pub("network.trr.mode", Some(PrefValue::Int(0))));
    prefs.push(spec_pub("network.trr.use_ohttp", Some(PrefValue::Bool(false))));
    prefs.push(spec_pub("network.dns.disablePrefetch", Some(PrefValue::Bool(true))));
    prefs.push(spec_pub("network.prefetch-next", Some(PrefValue::Bool(false))));
    prefs
}

// --- Client-side proxy request parsing (Tier B) ---------------------------------

#[derive(Debug, Clone)]
pub struct ProxyRequestHead {
    pub parts_ok: bool,
    pub method: String,
    pub target: String,
    pub version: String,
    pub headers: Vec<(String, String)>,
}

/// Mirrors the request-line/header decisions in
/// `LocalProxyBridge.handleHttpProxyClient` (lines already read from stream).
pub fn parse_proxy_request_head(request_line: &str, header_lines: &[String]) -> ProxyRequestHead {
    let parts: Vec<&str> = request_line.split(' ').collect();
    let mut headers = Vec::new();
    for line in header_lines {
        if let Some(colon) = line.find(':') {
            if colon > 0 {
                headers.push((
                    line[..colon].trim().to_string(),
                    line[colon + 1..].trim().to_string(),
                ));
            }
        }
    }
    ProxyRequestHead {
        parts_ok: parts.len() >= 3,
        method: parts.first().copied().unwrap_or("").to_uppercase(),
        target: parts.get(1).copied().unwrap_or("").to_string(),
        version: parts.get(2).copied().unwrap_or("").to_string(),
        headers,
    }
}

pub fn parse_connect_target(raw: &str) -> Option<(String, i64)> {
    let clean = raw.trim();
    if clean.is_empty() || clean.chars().any(|c| c <= ' ' || c.is_control()) {
        return None;
    }
    if let Some(rest) = clean.strip_prefix('[') {
        let close = rest.find(']')?;
        if close == 0 {
            return None;
        }
        let host = rest[..close].to_string();
        if host.bytes().any(|b| matches!(b, b'\r' | b'\n' | b'\0')) {
            return None;
        }
        let after = &rest[close + 1..];
        let port: i64 = if after.is_empty() {
            443
        } else if let Some(p_str) = after.strip_prefix(':') {
            p_str.parse().ok()?
        } else {
            return None;
        };
        if (1..=65535).contains(&port) {
            return Some((host, port));
        }
        return None;
    }
    let colon = match clean.rfind(':') {
        Some(c) => c,
        None => return Some((clean.to_string(), 443)),
    };
    if colon == 0 {
        return None;
    }
    if clean[..colon].contains(':') {
        // Reject ambiguous unbracketed multi-colon targets (e.g. "a:b:c").
        return None;
    }
    let host = &clean[..colon];
    let port: i64 = clean[colon + 1..].parse().ok()?;
    if host.trim().is_empty() || !(1..=65535).contains(&port) {
        return None;
    }
    Some((host.to_string(), port))
}

pub fn http_error_response(code: i64, reason: &str) -> String {
    let body = format!("{code} {reason}\n");
    format!(
        "HTTP/1.1 {code} {reason}\r\nContent-Type: text/plain\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{body}",
        body.len()
    )
}

#[derive(Debug, Clone, Copy, PartialEq)]
pub enum Socks5ClientDecision {
    Close,
    CmdUnsupported,
    AddrUnsupported,
    NeedIpv4,
    NeedDomain,
    NeedIpv6,
}

pub fn socks5_client_request_decision(header: &[u8]) -> Socks5ClientDecision {
    if header.len() < 4 || header[0] != 0x05 {
        return Socks5ClientDecision::Close;
    }
    if header[1] != 0x01 {
        return Socks5ClientDecision::CmdUnsupported;
    }
    match header[3] {
        0x01 => Socks5ClientDecision::NeedIpv4,
        0x03 => Socks5ClientDecision::NeedDomain,
        0x04 => Socks5ClientDecision::NeedIpv6,
        _ => Socks5ClientDecision::AddrUnsupported,
    }
}

pub fn socks5_reply_bytes(code: u8) -> [u8; 10] {
    [0x05, code, 0x00, 0x01, 0, 0, 0, 0, 0, 0]
}

pub fn socks5_domain(bytes: &[u8]) -> String {
    // Java `String(bytes, US_ASCII)` replaces unmappable bytes with U+FFFD.
    bytes
        .iter()
        .map(|&b| if b < 0x80 { b as char } else { '\u{FFFD}' })
        .collect()
}

// --- Stealth profile generator assembly ------------------------------------------

pub const REALISTIC_DESKTOP_SCREENS: [&str; 6] = [
    "FHD_1080P",
    "FHD_1080P",
    "QHD_1440P",
    "LAPTOP_1536",
    "LAPTOP_1440",
    "LAPTOP_1366",
];
pub const REALISTIC_OS_POOL: [&str; 4] = [
    "DESKTOP_WINDOWS_11",
    "DESKTOP_WINDOWS_11",
    "DESKTOP_MACOS",
    "DESKTOP_LINUX_X64",
];
pub const CPU_CORE_OPTIONS: [i64; 5] = [4, 6, 8, 12, 16];
pub const PROFILE_COLOR_TAGS: [&str; 8] = [
    "BLUE", "EMERALD", "VIOLET", "AMBER", "ROSE", "CYAN", "INDIGO", "ORANGE",
];

#[derive(Debug, Clone)]
pub struct GeneratorAssembly {
    pub preset: String,
    pub gpu_renderer: String,
    pub gpu_short_label: String,
    pub cores: i64,
    pub screen_preset: String,
    pub color_tag: String,
    pub web_rtc_policy: String,
    pub timezone_override: String,
    pub locale_override: String,
    pub geolocation_enabled: bool,
    pub geolocation_lat: f64,
    pub geolocation_lon: f64,
}

/// Assembles the random stealth-profile field choices (indices picked by the
/// Kotlin facade's SecureRandom). Mirrors `BrowserProfileGenerator`.
pub fn generator_assembly(
    os_index: usize,
    gpu_index: usize,
    cores_index: usize,
    screen_index: usize,
    color_index: usize,
    proxy_enabled: bool,
    proxy_timezone: &str,
    proxy_country_code: &str,
    proxy_lat: Option<f64>,
    proxy_lon: Option<f64>,
) -> GeneratorAssembly {
    let preset = REALISTIC_OS_POOL[os_index % REALISTIC_OS_POOL.len()].to_string();
    let gpus = gpu_options_for_preset(&preset);
    let gpu = gpus[gpu_index % gpus.len()].clone();
    GeneratorAssembly {
        preset: preset.clone(),
        gpu_renderer: gpu.1.clone(),
        gpu_short_label: gpu.0.clone(),
        cores: CPU_CORE_OPTIONS[cores_index % CPU_CORE_OPTIONS.len()],
        screen_preset: REALISTIC_DESKTOP_SCREENS[screen_index % REALISTIC_DESKTOP_SCREENS.len()].to_string(),
        color_tag: PROFILE_COLOR_TAGS[color_index % PROFILE_COLOR_TAGS.len()].to_string(),
        web_rtc_policy: if proxy_enabled {
            "DISABLE_NON_PROXIED_UDP".to_string()
        } else {
            "PUBLIC_INTERFACE_ONLY".to_string()
        },
        timezone_override: proxy_timezone.to_string(),
        locale_override: country_locale(Some(proxy_country_code)),
        geolocation_enabled: proxy_lat.is_some() && proxy_lon.is_some(),
        geolocation_lat: proxy_lat.unwrap_or(0.0),
        geolocation_lon: proxy_lon.unwrap_or(0.0),
    }
}

#[cfg(test)]
mod tests {
    #[test]
    fn proxy_head_and_connect_parsing() {
        let head = super::parse_proxy_request_head(
            "CONNECT example.com:443 HTTP/1.1",
            &["Host: example.com:443".to_string(), "Proxy-Authorization: Basic x".to_string()],
        );
        assert!(head.parts_ok);
        assert_eq!(head.method, "CONNECT");
        assert_eq!(head.target, "example.com:443");
        assert_eq!(head.headers.len(), 2);
        let bad = super::parse_proxy_request_head("GET /only", &[]);
        assert!(!bad.parts_ok);
        assert_eq!(
            super::parse_connect_target("example.com:8443"),
            Some(("example.com".to_string(), 8443))
        );
        assert_eq!(
            super::parse_connect_target("example.com"),
            Some(("example.com".to_string(), 443))
        );
        assert_eq!(
            super::parse_connect_target("[::1]:1080"),
            Some(("::1".to_string(), 1080))
        );
        assert_eq!(super::parse_connect_target("example.com:99999"), None);
        assert!(super::http_error_response(400, "Bad Request").starts_with("HTTP/1.1 400 Bad Request\r\n"));
        assert!(super::socks5_reply_bytes(0x07)[1] == 0x07);
    }

    #[test]
    fn socks5_client_decisions() {
        use super::Socks5ClientDecision::*;
        assert_eq!(super::socks5_client_request_decision(&[0x05, 0x01, 0x00, 0x03]), NeedDomain);
        assert_eq!(super::socks5_client_request_decision(&[0x05, 0x02, 0x00, 0x01]), CmdUnsupported);
        assert_eq!(super::socks5_client_request_decision(&[0x04, 0x01, 0x00, 0x01]), Close);
        assert_eq!(super::socks5_client_request_decision(&[0x05, 0x01, 0x00, 0x09]), AddrUnsupported);
        assert_eq!(super::socks5_domain(b"example.com"), "example.com");
    }

    #[test]
    fn generator_assembly_pools() {
        let a = super::generator_assembly(0, 2, 3, 2, 1, true, "Europe/Berlin", "DE", Some(52.5), Some(13.4));
        assert_eq!(a.preset, "DESKTOP_WINDOWS_11");
        assert_eq!(a.gpu_short_label, "RTX 4060 (D3D11)");
        assert_eq!(a.cores, 12);
        assert_eq!(a.screen_preset, "QHD_1440P");
        assert_eq!(a.color_tag, "EMERALD");
        assert_eq!(a.web_rtc_policy, "DISABLE_NON_PROXIED_UDP");
        assert_eq!(a.locale_override, "de-DE");
        assert!(a.geolocation_enabled);
    }

    #[test]
    fn socks_builders() {
        assert_eq!(socks5_greeting_bytes(true), vec![0x05, 0x02, 0x00, 0x02]);
        assert_eq!(socks5_greeting_bytes(false), vec![0x05, 0x01, 0x00]);
        assert_eq!(
            socks5_auth_bytes("alice", "s3cr3t").unwrap(),
            vec![0x01, 5, b'a', b'l', b'i', b'c', b'e', 6, b's', b'3', b'c', b'r', b'3', b't']
        );
        assert!(socks5_auth_bytes(&"x".repeat(256), "").is_none());
        let req = socks5_connect_request("check.iphey.com", 443).unwrap();
        assert_eq!(&req[..5], &[0x05, 0x01, 0x00, 0x03, 15]);
        assert_eq!(&req[req.len() - 2..], &[0x01, 0xBB]);
        let s4 = socks4a_request("example.com", 1080, "bob");
        assert_eq!(&s4[..9], &[0x04, 0x01, 0x04, 0x38, 0, 0, 0, 1, b'b']);
        let http = http_connect_request("pixelscan.net", 443, None);
        let text = String::from_utf8(http).unwrap();
        assert!(text.starts_with("CONNECT pixelscan.net:443 HTTP/1.1\r\n"));
        assert!(text.ends_with("\r\n\r\n"));
    }

    use super::*;

    #[test]
    fn proxy_parser_formats() {
        let p = parse_proxy("socks5://alice:s3cr3t@198.51.100.10:1080", "HTTP").unwrap();
        assert_eq!(p.type_name, "SOCKS5");
        assert_eq!(p.username, "alice");
        assert_eq!(p.password, "s3cr3t");
        let r = parse_proxy("203.0.113.5:8000:user1:pass:with:colon", "HTTP").unwrap();
        assert_eq!(r.password, "pass:with:colon");
        let v6 = parse_proxy("socks5://[::1]:1080", "HTTP").unwrap();
        assert_eq!(v6.host, "::1");
        assert!(parse_proxy("invalid-no-port", "HTTP").is_none());
        assert!(parse_proxy("1.2.3.4:70000", "HTTP").is_none());
        assert!(parse_proxy("ftp://1.2.3.4:21", "HTTP").is_none());
        let bulk = parse_proxy_bulk(
            "# c\nsocks5://userA:passA@198.51.100.11:1080\n// x\n203.0.113.44:8080:userB:passB\ninvalid-line\nhttp://10.0.0.5:3128\n",
            "HTTP",
        );
        assert_eq!(bulk.len(), 3);
        assert_eq!(bulk[1].username, "userB");
    }

    #[test]
    fn geo_parsing_and_locale() {
        let raw = r#"{"ip":"185.22.10.4","success":true,"country":"Germany","country_code":"DE","city":"Frankfurt","latitude":50.1109,"longitude":8.6821,"connection":{"isp":"Hetzner Online GmbH"},"timezone":{"id":"Europe/Berlin"}}"#;
        let r = parse_geo_json(raw, "ipwho.is", 37);
        assert!(r.ok);
        assert_eq!(r.timezone, "Europe/Berlin");
        assert_eq!(r.suggested_locale, "de-DE");
        assert_eq!(country_locale(Some("id")), "id-ID");
        assert_eq!(country_locale(Some("")), "");
        assert_eq!(country_locale(Some("XX")), "en-US");
    }

    #[test]
    fn display_and_prefs() {
        assert_eq!(
            proxy_display_summary("SOCKS5", "1.2.3.4", 1080, "us", "9.9.9.9", 45),
            "SOCKS5 · US · 9.9.9.9 (45ms)"
        );
        assert_eq!(proxy_display_summary("DIRECT", "", 0, "", "", -1), "Direct");
        let prefs = build_proxy_gecko_prefs("SOCKS5", true, 43210);
        let socks = prefs.iter().find(|p| p.name == "network.proxy.socks_port").unwrap();
        assert_eq!(socks.value, Some(PrefValue::Int(43210)));
        let direct = build_proxy_gecko_prefs("DIRECT", false, 0);
        assert_eq!(
            direct.iter().find(|p| p.name == "network.proxy.type").unwrap().value,
            Some(PrefValue::Int(0))
        );
        assert!(direct.iter().any(|p| p.name == "network.trr.mode" && p.value.is_none()));
        assert_eq!(basic_auth_header("u1", "p1"), "Basic dTE6cDE=");
        assert_eq!(format_authority("::1", 1080), "[::1]:1080");
        assert!(is_numeric_ip_literal("192.168.0.1"));
        assert!(!is_numeric_ip_literal("proxy.example.com"));
    }

    #[test]
    fn geolocation_data_uri_guards_nan_accuracy() {
        let uri = geolocation_data_uri(37.7749, -122.4194, f64::NAN);
        assert!(uri.contains("\"accuracy\":50.0"), "got {uri}");
        assert!(!uri.contains("NaN"));
        let inf = geolocation_data_uri(0.0, 0.0, f64::INFINITY);
        assert!(inf.contains("\"accuracy\":50.0"));
    }
}
