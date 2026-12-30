//! Port of the pure logic in Kotlin `UpdateChecker` and
//! `GeckoEngineUpdater`: trusted-update URL policy, version.json and
//! GitHub-release parsing, semver/GeckoView comparison, Maven metadata
//! parsing, and expected-SHA-256 extraction. HTTP fetching, prefs, and
//! APK install stay in the Kotlin shell.

use serde_json::Value;

#[derive(Debug, Clone, PartialEq)]
pub struct RemoteVersionInfo {
    pub version_name: String,
    pub version_code: i64,
    pub tag: String,
    pub apk_url: String,
    pub sha256_url: String,
    pub release_notes: String,
    pub published_at: String,
    pub geckoview_version: String,
}

const ALLOWED_UPDATE_HOSTS: &[&str] = &[
    "github.com",
    "api.github.com",
    "raw.githubusercontent.com",
    "objects.githubusercontent.com",
    "release-assets.githubusercontent.com",
];

pub fn is_trusted_update_url(raw_url: Option<&str>) -> bool {
    let Some(raw_url) = raw_url else { return false };
    let trimmed = raw_url.trim();
    if trimmed.is_empty() || trimmed.chars().any(|c| c <= ' ' || c.is_control()) {
        return false;
    }
    let Some((scheme, rest)) = trimmed.split_once("://") else {
        return false;
    };
    if !scheme.eq_ignore_ascii_case("https") {
        return false;
    }
    let authority = rest.split(['/', '?', '#', '\\']).next().unwrap_or("");
    if authority.contains('@') {
        return false;
    }
    let valid_port = |p: &str| {
        !p.is_empty()
            && p.bytes().all(|b| b.is_ascii_digit())
            && p.parse::<u16>().is_ok_and(|n| n > 0)
    };
    // Strip :port (not for IPv6 literals, which never match allowlist).
    let host = if let Some(stripped) = authority.strip_prefix('[') {
        let Some(end) = stripped.find(']') else {
            return false;
        };
        let after = &stripped[end + 1..];
        if !after.is_empty() {
            let Some(p) = after.strip_prefix(':') else {
                return false;
            };
            if !valid_port(p) {
                return false;
            }
        }
        &stripped[..end]
    } else {
        match authority.split_once(':') {
            Some((h, p)) => {
                if !valid_port(p) {
                    return false;
                }
                h
            }
            None => authority,
        }
    };
    let host = host.to_lowercase();
    if host.is_empty() {
        return false;
    }
    ALLOWED_UPDATE_HOSTS.iter().any(|allowed| host == *allowed)
}

fn opt_str(obj: &Value, key: &str) -> String {
    obj.get(key)
        .and_then(|v| v.as_str())
        .unwrap_or("")
        .trim()
        .to_string()
}
fn opt_str_default(obj: &Value, key: &str, default: &str) -> String {
    let v = opt_str(obj, key);
    if v.is_empty() {
        default.to_string()
    } else {
        v
    }
}

pub fn parse_version_json(json_text: &str) -> Option<RemoteVersionInfo> {
    let obj: Value = serde_json::from_str(json_text).ok()?;
    let version_name = opt_str(&obj, "versionName");
    let version_code = obj.get("versionCode").and_then(|v| v.as_i64()).unwrap_or(-1);
    let apk_url = opt_str(&obj, "apkUrl");
    let sha256_url = opt_str(&obj, "sha256Url");
    if version_name.is_empty() || version_code <= 0 || !is_trusted_update_url(Some(&apk_url)) {
        return None;
    }
    if !sha256_url.is_empty() && !is_trusted_update_url(Some(&sha256_url)) {
        return None;
    }
    Some(RemoteVersionInfo {
        tag: opt_str_default(&obj, "tag", &format!("v{version_name}")),
        version_name,
        version_code,
        apk_url,
        sha256_url,
        release_notes: opt_str(&obj, "releaseNotes"),
        published_at: opt_str(&obj, "publishedAt"),
        geckoview_version: opt_str(&obj, "geckoviewVersion"),
    })
}

pub fn parse_github_release_api_json(json_text: &str) -> Option<RemoteVersionInfo> {
    let obj: Value = serde_json::from_str(json_text).ok()?;
    if obj.get("draft").and_then(|v| v.as_bool()).unwrap_or(false)
        || obj.get("prerelease").and_then(|v| v.as_bool()).unwrap_or(false)
    {
        return None;
    }
    let tag = opt_str(&obj, "tag_name");
    let version_name = tag.strip_prefix('v').unwrap_or(&tag).trim().to_string();
    if tag.is_empty() || version_name.is_empty() {
        return None;
    }
    let assets = obj.get("assets")?.as_array()?;
    let mut apk_url = String::new();
    let mut sha256_url = String::new();
    let mut version_json_asset_url = String::new();
    for asset in assets {
        let name = opt_str(asset, "name");
        let url = opt_str(asset, "browser_download_url");
        if !is_trusted_update_url(Some(&url)) {
            continue;
        }
        if name.to_lowercase().ends_with(".apk") && apk_url.is_empty() {
            apk_url = url;
        } else if name.to_lowercase().ends_with(".sha256") && sha256_url.is_empty() {
            sha256_url = url;
        } else if name.eq_ignore_ascii_case("version.json") {
            version_json_asset_url = url;
        }
    }
    if apk_url.is_empty() {
        return None;
    }
    let body = opt_str(&obj, "body");
    let published_at: String = opt_str(&obj, "published_at").chars().take(10).collect();
    Some(RemoteVersionInfo {
        version_name,
        version_code: 0,
        tag,
        apk_url,
        sha256_url,
        release_notes: if body.is_empty() {
            version_json_asset_url
        } else {
            body
        },
        published_at,
        geckoview_version: String::new(),
    })
}

pub fn compare_semver(a: &str, b: &str) -> i64 {
    let split_pre = |s: &str| -> (Vec<i64>, Option<String>) {
        let stripped = s.strip_prefix('v').unwrap_or(s);
        let (core, pre) = match stripped.split_once('-') {
            Some((c, p)) => (c, Some(p.split('+').next().unwrap_or(p).to_string())),
            None => (stripped.split('+').next().unwrap_or(stripped), None),
        };
        let nums = core
            .split('.')
            .map(|part| part.parse::<i64>().unwrap_or(0))
            .collect();
        (nums, pre)
    };
    let (parts_a, pre_a) = split_pre(a);
    let (parts_b, pre_b) = split_pre(b);
    let max_len = parts_a.len().max(parts_b.len());
    for i in 0..max_len {
        let va = parts_a.get(i).copied().unwrap_or(0);
        let vb = parts_b.get(i).copied().unwrap_or(0);
        if va != vb {
            return va.cmp(&vb) as i64;
        }
    }
    match (pre_a, pre_b) {
        (None, None) => 0,
        (Some(_), None) => -1,
        (None, Some(_)) => 1,
        (Some(pa), Some(pb)) => compare_prerelease(&pa, &pb) as i64,
    }
}

fn compare_prerelease(a: &str, b: &str) -> std::cmp::Ordering {
    use std::cmp::Ordering;
    let ids_a: Vec<&str> = a.split('.').collect();
    let ids_b: Vec<&str> = b.split('.').collect();
    let is_numeric = |s: &str| !s.is_empty() && s.bytes().all(|b| b.is_ascii_digit());
    for (ia, ib) in ids_a.iter().zip(ids_b.iter()) {
        if ia == ib {
            continue;
        }
        let na = is_numeric(ia);
        let nb = is_numeric(ib);
        let ord = match (na, nb) {
            (true, true) => {
                let sa = ia.trim_start_matches('0');
                let sb = ib.trim_start_matches('0');
                sa.len().cmp(&sb.len()).then_with(|| sa.cmp(sb))
            }
            (true, false) => Ordering::Less,
            (false, true) => Ordering::Greater,
            (false, false) => ia.cmp(ib),
        };
        if ord != Ordering::Equal {
            return ord;
        }
    }
    ids_a.len().cmp(&ids_b.len())
}

pub fn pick_newest_remote_version(candidates: &[RemoteVersionInfo]) -> Option<RemoteVersionInfo> {
    candidates.iter().max_by(|a, b| {
        let semver_cmp = compare_semver(&a.version_name, &b.version_name);
        if semver_cmp != 0 {
            semver_cmp.cmp(&0)
        } else {
            a.version_code.cmp(&b.version_code)
        }
    }).cloned()
}

pub fn is_update_available(
    current_version_code: i64,
    current_version_name: &str,
    remote: &RemoteVersionInfo,
) -> bool {
    let semver_cmp = compare_semver(&remote.version_name, current_version_name);
    if remote.version_code > 0 {
        if remote.version_code > current_version_code {
            return true;
        }
        if remote.version_code < current_version_code {
            return false;
        }
    }
    semver_cmp > 0
}

/// Streams a local file through `ring`-backed SHA-256 and compares against
/// `expected_text` (parsed with `parse_expected_sha256`).
pub fn verify_file_sha256(path: &str, expected_text: &str) -> Result<(bool, String), String> {
    let expected = parse_expected_sha256(expected_text)
        .ok_or_else(|| "Invalid expected SHA-256 checksum".to_string())?;
    let actual = crate::sha256::sha256_file_hex(path)?;
    Ok((actual.eq_ignore_ascii_case(&expected), actual))
}

/// `\b([a-fA-F0-9]{64})\b`: a maximal hex run of exactly 64 chars.
pub fn parse_expected_sha256(raw_text: &str) -> Option<String> {
    let bytes = raw_text.as_bytes();
    let mut i = 0;
    while i < bytes.len() {
        if bytes[i].is_ascii_hexdigit() {
            let start = i;
            while i < bytes.len() && bytes[i].is_ascii_hexdigit() {
                i += 1;
            }
            if i - start == 64 {
                return Some(raw_text[start..i].to_lowercase());
            }
        } else {
            i += 1;
        }
    }
    None
}

// --- GeckoEngineUpdater pure helpers ----------------------------------------

fn extract_tag(xml: &str, tag: &str, last: bool) -> Option<String> {
    let open = format!("<{tag}>");
    let close = format!("</{tag}>");
    let mut result: Option<String> = None;
    let mut from = 0;
    while let Some(pos) = xml[from..].find(&open) {
        let abs = from + pos;
        let content_start = abs + open.len();
        if let Some(end_rel) = xml[content_start..].find(&close) {
            let content = xml[content_start..content_start + end_rel].trim().to_string();
            if !last {
                return Some(content);
            }
            result = Some(content);
            from = content_start + end_rel + close.len();
        } else {
            break;
        }
    }
    result
}

pub fn parse_maven_latest_version(xml_text: &str) -> Option<String> {
    if let Some(release) = extract_tag(xml_text, "release", false) {
        if !release.is_empty() {
            return Some(release);
        }
    }
    if let Some(latest) = extract_tag(xml_text, "latest", false) {
        if !latest.is_empty() {
            return Some(latest);
        }
    }
    extract_tag(xml_text, "version", true).filter(|v| !v.trim().is_empty())
}

pub fn compare_gecko_view_versions(a: Option<&str>, b: Option<&str>) -> i64 {
    let a_blank = a.map(|s| s.trim().is_empty()).unwrap_or(true);
    let b_blank = b.map(|s| s.trim().is_empty()).unwrap_or(true);
    if a_blank && b_blank {
        return 0;
    }
    if a_blank {
        return -1;
    }
    if b_blank {
        return 1;
    }
    let a = a.unwrap();
    let b = b.unwrap();
    let parse = |s: &str| -> Vec<i64> {
        s.trim()
            .split('.')
            .map(|p| p.parse::<i64>().unwrap_or(0))
            .collect()
    };
    let parts_a = parse(a);
    let parts_b = parse(b);
    let max_len = parts_a.len().max(parts_b.len());
    for i in 0..max_len {
        let va = parts_a.get(i).copied().unwrap_or(0);
        let vb = parts_b.get(i).copied().unwrap_or(0);
        if va != vb {
            return va.cmp(&vb) as i64;
        }
    }
    0
}

#[cfg(test)]
mod tests {
    use super::*;

    // Ported from UpdateCheckerTest.kt
    #[test]
    fn parse_version_json_and_compare() {
        let json = r#"{
          "versionName": "1.0.3",
          "versionCode": 4,
          "tag": "v1.0.3",
          "apkUrl": "https://github.com/dwicao/dextop/releases/download/v1.0.3/Dextop-v1.0.3-release.apk",
          "sha256Url": "https://github.com/dwicao/dextop/releases/download/v1.0.3/Dextop-v1.0.3-release.apk.sha256",
          "releaseNotes": "SponsorBlock + Indonesian filters + Desktop + Multi-connection DL",
          "geckoviewVersion": "161.0.20261118180411"
        }"#;
        let remote = parse_version_json(json).expect("remote");
        assert_eq!(remote.version_name, "1.0.3");
        assert_eq!(remote.version_code, 4);
        assert_eq!(remote.geckoview_version, "161.0.20261118180411");
        assert!(is_update_available(3, "1.0.2", &remote));
        assert!(!is_update_available(4, "1.0.3", &remote));
        assert!(!is_update_available(5, "1.0.4", &remote));

        assert_eq!(
            parse_expected_sha256("A40DA80A59D170CAA950CF15C18C6454D47A39B26989D8B640ECD745BA71BF5D  Dextop-v1.0.3-release.apk").as_deref(),
            Some("a40da80a59d170caa950cf15c18c6454d47a39b26989d8b640ecd745ba71bf5d")
        );
    }

    #[test]
    fn gecko_maven_parse_and_compare() {
        let xml = r#"<metadata>
              <groupId>org.mozilla.geckoview</groupId>
              <artifactId>geckoview-omni</artifactId>
              <versioning>
                <latest>162.0.20261201120000</latest>
                <release>162.0.20261201120000</release>
                <versions>
                  <version>161.0.20261118180411</version>
                  <version>162.0.20261201120000</version>
                </versions>
              </versioning>
            </metadata>"#;
        let latest = parse_maven_latest_version(xml).expect("latest");
        assert_eq!(latest, "162.0.20261201120000");
        assert!(compare_gecko_view_versions(Some(&latest), Some("161.0.20261118180411")) > 0);
        assert_eq!(
            compare_gecko_view_versions(Some("161.0.20261118180411"), Some("161.0.20261118180411")),
            0
        );
        assert!(compare_gecko_view_versions(Some("160.0.20261104181552"), Some("161.0.20261118180411")) < 0);
    }

    #[test]
    fn github_release_api_fallback() {
        let json = r#"{
              "tag_name": "v1.0.15",
              "draft": false,
              "published_at": "2026-11-28T09:45:00Z",
              "body": "Updater fix release",
              "assets": [
                {"name": "Dextop-v1.0.15-release.apk", "browser_download_url": "https://github.com/dwicao/dextop/releases/download/v1.0.15/Dextop-v1.0.15-release.apk"},
                {"name": "Dextop-v1.0.15-release.apk.sha256", "browser_download_url": "https://github.com/dwicao/dextop/releases/download/v1.0.15/Dextop-v1.0.15-release.apk.sha256"}
              ]
            }"#;
        let parsed = parse_github_release_api_json(json).expect("parsed");
        assert_eq!(parsed.version_name, "1.0.15");
        assert_eq!(parsed.version_code, 0);
        assert!(is_update_available(14, "1.0.13", &parsed));
        assert!(is_update_available(15, "1.0.14", &parsed));
        assert!(!is_update_available(16, "1.0.15", &parsed));

        let stale = parse_version_json(
            r#"{"versionName":"1.0.13","versionCode":14,"tag":"v1.0.13","apkUrl":"https://github.com/dwicao/dextop/releases/download/v1.0.13/Dextop-v1.0.13-release.apk"}"#,
        )
        .expect("stale");
        let newest = pick_newest_remote_version(&[stale, parsed]).expect("newest");
        assert_eq!(newest.version_name, "1.0.15");
    }

    #[test]
    fn rejects_untrusted_or_cleartext() {
        assert!(parse_version_json(
            r#"{"versionName":"1.0.99","versionCode":99,"apkUrl":"https://evil.example.com/fake.apk"}"#
        )
        .is_none());
        assert!(parse_version_json(
            r#"{"versionName":"1.0.99","versionCode":99,"apkUrl":"http://github.com/dwicao/dextop/releases/download/v1.0.99/Dextop.apk"}"#
        )
        .is_none());
    }

    #[test]
    fn trusted_update_url_blocks_spoofing_and_subdomains() {
        assert!(is_trusted_update_url(Some("https://github.com/dwicao/dextop-rust/releases/download/v1.24.1/a.apk")));
        assert!(is_trusted_update_url(Some("https://objects.githubusercontent.com/a.apk")));
        assert!(!is_trusted_update_url(Some("https://evil.com?@github.com/a.apk")));
        assert!(!is_trusted_update_url(Some("https://evil.com#@github.com/a.apk")));
        assert!(!is_trusted_update_url(Some("https://evil.com\\@github.com/a.apk")));
        assert!(!is_trusted_update_url(Some("https://user@github.com/a.apk")));
        assert!(!is_trusted_update_url(Some("https://evil.github.com/a.apk")));
        assert!(!is_trusted_update_url(Some("https://notgithub.com/a.apk")));
        assert!(!is_trusted_update_url(Some("http://github.com/a.apk")));
        assert!(!is_trusted_update_url(Some("https://github.com:99999/a.apk")));
        assert!(!is_trusted_update_url(Some("https://github.com:0/a.apk")));
        assert!(!is_trusted_update_url(Some("https://github.com:+443/a.apk")));
        assert!(!is_trusted_update_url(Some("https://github.com:443:80/a.apk")));
        assert!(!is_trusted_update_url(Some("https://github.com/a\nb.apk")));
        assert!(!is_trusted_update_url(Some("https://github.com/a b.apk")));
        assert!(is_trusted_update_url(Some("https://github.com:443/a.apk")));
        assert!(!is_trusted_update_url(None));
        assert!(!is_trusted_update_url(Some("   ")));
    }

    #[test]
    fn semver_prerelease_follows_spec_and_skips_github_prerelease() {
        assert_eq!(compare_semver("1.0.0-alpha.2", "1.0.0-alpha.10"), -1);
        assert_eq!(compare_semver("1.0.0-alpha.10", "1.0.0-alpha.2"), 1);
        assert_eq!(compare_semver("1.0.0-1", "1.0.0-alpha"), -1);
        assert_eq!(compare_semver("1.0.0-alpha", "1.0.0-alpha.1"), -1);
        assert_eq!(compare_semver("1.0.0-rc.1", "1.0.0"), -1);
        assert_eq!(compare_semver("1.0.0-alpha.02", "1.0.0-alpha.2"), 0);
        let pre = r#"{
              "tag_name": "v2.0.0-beta.1",
              "draft": false,
              "prerelease": true,
              "assets": [
                {"name": "Dextop-v2.0.0-beta.1.apk", "browser_download_url": "https://github.com/dwicao/dextop/releases/download/v2.0.0-beta.1/Dextop-v2.0.0-beta.1.apk"}
              ]
            }"#;
        assert!(parse_github_release_api_json(pre).is_none());
    }

    #[test]
    fn verify_file_sha256_and_expected_hex_edges() {
        let dir = std::env::temp_dir().join(format!("dextop_upd_test_{}", std::process::id()));
        let _ = std::fs::create_dir_all(&dir);
        let f = dir.join("payload.bin");
        std::fs::write(&f, b"abc").expect("write");
        let f_s = f.to_string_lossy().into_owned();
        let expected = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad";
        assert_eq!(verify_file_sha256(&f_s, expected).unwrap().0, true);
        assert_eq!(
            verify_file_sha256(&f_s, "0000000000000000000000000000000000000000000000000000000000000000").unwrap().0,
            false
        );
        let missing_s = dir.join("missing.bin").to_string_lossy().into_owned();
        assert!(verify_file_sha256(&missing_s, expected).is_err());
        let _ = std::fs::remove_dir_all(&dir);

        assert!(parse_expected_sha256("not-a-sha").is_none());
        assert!(parse_expected_sha256("").is_none());
    }
}
