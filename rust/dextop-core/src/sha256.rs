//! SHA-256 (FIPS 180-4) via the `ring` digest already linked for rustls.
//!
//! Previously a hand-written scalar implementation. Reusing `ring` gives
//! hardware-accelerated SHA-256 on ARMv8 Crypto devices with zero extra
//! supply-chain surface.

/// One-shot SHA-256 digest of `data`.
pub fn sha256(data: &[u8]) -> [u8; 32] {
    let digest = ring::digest::digest(&ring::digest::SHA256, data);
    let mut out = [0u8; 32];
    out.copy_from_slice(digest.as_ref());
    out
}

/// Streaming SHA-256 digest of a file on disk using hardware-accelerated `ring`.
pub fn sha256_file_hex(path: &str) -> Result<String, String> {
    use std::io::Read;
    let mut file = std::fs::File::open(path).map_err(|e| format!("open failed: {e}"))?;
    let mut ctx = ring::digest::Context::new(&ring::digest::SHA256);
    let mut buf = [0u8; 32 * 1024];
    loop {
        let n = file.read(&mut buf).map_err(|e| format!("read failed: {e}"))?;
        if n == 0 {
            break;
        }
        ctx.update(&buf[..n]);
    }
    let digest = ctx.finish();
    Ok(crate::sha1::to_hex(digest.as_ref()))
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::sha1::to_hex;

    #[test]
    fn sha256_known_vectors() {
        assert_eq!(
            to_hex(&sha256(b"")),
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
        );
        assert_eq!(
            to_hex(&sha256(b"abc")),
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
        );
        assert_eq!(
            to_hex(&sha256(
                b"abcdbcdecdefdefgefghfghighijhijkijkljklmklmnlmnomnopnopq"
            )),
            "248d6a61d20638b8e5c026930c3e6039a33ce45964ff2167f6ecedd419db06c1"
        );
    }

    #[test]
    fn sha256_file_hex_covers_empty_multichunk_and_missing() {
        let dir = std::env::temp_dir().join(format!("dextop_sha256_test_{}", std::process::id()));
        let _ = std::fs::create_dir_all(&dir);
        let empty = dir.join("empty.bin");
        std::fs::write(&empty, b"").expect("write");
        let empty_s = empty.to_string_lossy().into_owned();
        assert_eq!(
            sha256_file_hex(&empty_s).unwrap(),
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
        );
        let big = dir.join("big.bin");
        let data = vec![b'a'; 64 * 1024];
        std::fs::write(&big, &data).expect("write");
        let big_s = big.to_string_lossy().into_owned();
        assert_eq!(sha256_file_hex(&big_s).unwrap(), to_hex(&sha256(&data)));
        let missing_s = dir.join("missing.bin").to_string_lossy().into_owned();
        assert!(sha256_file_hex(&missing_s).is_err());
        let _ = std::fs::remove_dir_all(&dir);
    }
}
