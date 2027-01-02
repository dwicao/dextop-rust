//! Local KeePass `.kdbx` 3/4 vault reader (`sseemayer/keepass-rs`, MIT) plus
//! zero-dependency RFC 6238 TOTP code generation via `ring::hmac`.
//!
//! Designed strictly for on-demand biometric-unlocked reads in Android:
//! secrets are never persisted in plaintext or exposed to Private tabs.

use keepass::{db::fields, Database, DatabaseKey};
use ring::hmac;
use serde::Serialize;
use std::fs::File;
use std::time::{SystemTime, UNIX_EPOCH};

#[derive(Clone, Debug, Serialize)]
pub struct VaultEntry {
    pub title: String,
    pub username: String,
    pub password: String,
    pub url: String,
    pub notes: String,
    pub otp_code: String,
    pub otp_remaining_sec: u64,
}

fn decode_base32(input: &str) -> Option<Vec<u8>> {
    let mut bits = 0u32;
    let mut bit_count = 0u32;
    let mut out = Vec::new();
    for ch in input.bytes() {
        let c = ch.to_ascii_uppercase();
        if c == b' ' || c == b'-' || c == b'=' {
            continue;
        }
        let val = match c {
            b'A'..=b'Z' => (c - b'A') as u32,
            b'2'..=b'7' => (c - b'2' + 26) as u32,
            _ => return None,
        };
        bits = (bits << 5) | val;
        bit_count += 5;
        if bit_count >= 8 {
            bit_count -= 8;
            out.push(((bits >> bit_count) & 0xFF) as u8);
        }
    }
    (!out.is_empty()).then_some(out)
}

/// Generate a 6-digit RFC 6238 TOTP code from an `otpauth://` URI or raw Base32 secret.
pub fn totp_from_otp_field(raw: &str, unix_secs: u64) -> Option<(String, u64)> {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return None;
    }
    let secret_str = if let Some(q_pos) = trimmed.find('?') {
        trimmed[q_pos + 1..].split('&').find_map(|p| {
            let (k, v) = p.split_once('=')?;
            k.eq_ignore_ascii_case("secret").then_some(v)
        })?
    } else {
        trimmed
    };
    let secret = decode_base32(secret_str)?;
    let period = 30u64;
    let counter = unix_secs / period;
    let remaining = period - (unix_secs % period);
    let key = hmac::Key::new(hmac::HMAC_SHA1_FOR_LEGACY_USE_ONLY, &secret);
    let sig = hmac::sign(&key, &counter.to_be_bytes());
    let h = sig.as_ref();
    let offset = (h[h.len() - 1] & 0x0F) as usize;
    let bin = ((u32::from(h[offset]) & 0x7F) << 24)
        | (u32::from(h[offset + 1]) << 16)
        | (u32::from(h[offset + 2]) << 8)
        | u32::from(h[offset + 3]);
    let code = format!("{:06}", bin % 1_000_000);
    Some((code, remaining))
}

/// Open a `.kdbx` vault and return entries matching optional host/query filter.
pub fn open_and_query(path: &str, password: &str, query: &str) -> Result<Vec<VaultEntry>, String> {
    let mut file = File::open(path).map_err(|e| format!("vault open failed: {e}"))?;
    let key = DatabaseKey::new().with_password(password);
    let db = Database::open(&mut file, key).map_err(|e| format!("vault unlock failed: {e}"))?;
    let q = query.trim().to_ascii_lowercase();
    let now = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_secs())
        .unwrap_or(0);
    let mut out = Vec::new();
    for entry in db.iter_all_entries() {
        let title = entry.get(fields::TITLE).unwrap_or("").to_string();
        let username = entry.get(fields::USERNAME).unwrap_or("").to_string();
        let pass = entry.get(fields::PASSWORD).unwrap_or("").to_string();
        let url = entry.get(fields::URL).unwrap_or("").to_string();
        let notes = entry.get(fields::NOTES).unwrap_or("").to_string();
        let otp_raw = entry.get(fields::OTP).unwrap_or("");
        if !q.is_empty()
            && !title.to_ascii_lowercase().contains(&q)
            && !url.to_ascii_lowercase().contains(&q)
            && !username.to_ascii_lowercase().contains(&q)
        {
            continue;
        }
        let (otp_code, otp_remaining_sec) =
            totp_from_otp_field(otp_raw, now).unwrap_or_else(|| (String::new(), 0));
        out.push(VaultEntry {
            title,
            username,
            password: pass,
            url,
            notes,
            otp_code,
            otp_remaining_sec,
        });
        if out.len() >= 100 {
            break;
        }
    }
    Ok(out)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn totp_rfc6238_vector() {
        // RFC 6238 test secret "12345678901234567890" base32 = GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ
        // At t = 59s, SHA-1 TOTP 6-digit code = 287082.
        let (code, rem) =
            totp_from_otp_field("GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ", 59).unwrap();
        assert_eq!(code, "287082");
        assert_eq!(rem, 1);

        let (uri_code, _) = totp_from_otp_field(
            "otpauth://totp/Test:user?secret=GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ&issuer=Test",
            59,
        )
        .unwrap();
        assert_eq!(uri_code, "287082");
    }
}
