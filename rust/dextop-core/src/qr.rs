//! Pure-Rust ISO/IEC 18004 QR Code encoder (Byte mode, ECC Level L, Versions 1..=8).
//!
//! Encodes URLs up to 192 UTF-8 bytes with zero external crate dependencies so
//! users can share the active page between Phone, Samsung DeX, and PC as a
//! crisp QR code without adding ZXing/MLKit APK weight.

#[derive(Clone, Copy)]
struct VersionSpec {
    version: u8,
    size: usize,
    total_data: usize,
    ec_per_block: usize,
    blocks: usize,
    align: &'static [usize],
    version_bits: u32,
}

// Verified against ISO/IEC 18004 Tables 1, 9, D.1, and E.1 (ECC Level L).
const SPECS: &[VersionSpec] = &[
    VersionSpec { version: 1, size: 21, total_data: 19,  ec_per_block: 7,  blocks: 1, align: &[],          version_bits: 0 },
    VersionSpec { version: 2, size: 25, total_data: 34,  ec_per_block: 10, blocks: 1, align: &[6, 18],     version_bits: 0 },
    VersionSpec { version: 3, size: 29, total_data: 55,  ec_per_block: 15, blocks: 1, align: &[6, 22],     version_bits: 0 },
    VersionSpec { version: 4, size: 33, total_data: 80,  ec_per_block: 20, blocks: 1, align: &[6, 26],     version_bits: 0 },
    VersionSpec { version: 5, size: 37, total_data: 108, ec_per_block: 26, blocks: 1, align: &[6, 30],     version_bits: 0 },
    VersionSpec { version: 6, size: 41, total_data: 136, ec_per_block: 18, blocks: 2, align: &[6, 34],     version_bits: 0 },
    VersionSpec { version: 7, size: 45, total_data: 156, ec_per_block: 20, blocks: 2, align: &[6, 22, 38], version_bits: 0x07C94 },
    VersionSpec { version: 8, size: 49, total_data: 194, ec_per_block: 24, blocks: 2, align: &[6, 24, 42], version_bits: 0x085BC },
];

// ECC Level L format info (BCH(15,5) XOR 0x5412) for mask patterns 0..=7.
const FORMAT_L: [u16; 8] = [
    0x77C4, 0x72F3, 0x7DAA, 0x789D, 0x662F, 0x6318, 0x6C41, 0x6976,
];

#[inline]
fn gf_mul(mut a: u8, mut b: u8) -> u8 {
    let mut res = 0u8;
    for _ in 0..8 {
        if (b & 1) != 0 {
            res ^= a;
        }
        let hi = a & 0x80;
        a <<= 1;
        if hi != 0 {
            a ^= 0x1D; // primitive poly x^8 + x^4 + x^3 + x^2 + 1 (0x11D)
        }
        b >>= 1;
    }
    res
}

fn rs_generator(degree: usize) -> Vec<u8> {
    let mut poly = vec![1u8];
    let mut root = 1u8;
    for _ in 0..degree {
        let mut next = vec![0u8; poly.len() + 1];
        for (i, &c) in poly.iter().enumerate() {
            next[i] ^= c;
            next[i + 1] ^= gf_mul(c, root);
        }
        poly = next;
        root = gf_mul(root, 2);
    }
    poly
}

fn rs_remainder(data: &[u8], degree: usize) -> Vec<u8> {
    let gen = rs_generator(degree);
    let mut rem = vec![0u8; degree];
    for &b in data {
        let factor = b ^ rem[0];
        rem.rotate_left(1);
        rem[degree - 1] = 0;
        for i in 0..degree {
            rem[i] ^= gf_mul(gen[i + 1], factor);
        }
    }
    rem
}

fn push_bits(bits: &mut Vec<u8>, val: u32, count: usize) {
    for i in (0..count).rev() {
        bits.push(((val >> i) & 1) as u8);
    }
}

fn build_codewords(payload: &[u8], spec: VersionSpec) -> Vec<u8> {
    let mut bits: Vec<u8> = Vec::with_capacity(spec.total_data * 8);
    // Byte mode indicator (0100) + 8-bit char count (all versions 1..=8 use 8 bits).
    push_bits(&mut bits, 0b0100, 4);
    push_bits(&mut bits, payload.len() as u32, 8);
    for &b in payload {
        push_bits(&mut bits, b as u32, 8);
    }
    let total_bits = spec.total_data * 8;
    let term = 4.min(total_bits.saturating_sub(bits.len()));
    push_bits(&mut bits, 0, term);
    while bits.len() % 8 != 0 {
        bits.push(0);
    }
    let mut data: Vec<u8> = bits
        .chunks_exact(8)
        .map(|c| {
            c.iter().fold(0u8, |acc, &bit| (acc << 1) | bit)
        })
        .collect();
    let pad = [0xECu8, 0x11u8];
    let mut pi = 0usize;
    while data.len() < spec.total_data {
        data.push(pad[pi & 1]);
        pi += 1;
    }

    let block_len = spec.total_data / spec.blocks;
    let mut data_blocks: Vec<&[u8]> = Vec::with_capacity(spec.blocks);
    let mut ec_blocks: Vec<Vec<u8>> = Vec::with_capacity(spec.blocks);
    for bi in 0..spec.blocks {
        let slice = &data[bi * block_len..(bi + 1) * block_len];
        data_blocks.push(slice);
        ec_blocks.push(rs_remainder(slice, spec.ec_per_block));
    }
    let mut out = Vec::with_capacity(spec.total_data + spec.ec_per_block * spec.blocks);
    for i in 0..block_len {
        for blk in &data_blocks {
            out.push(blk[i]);
        }
    }
    for i in 0..spec.ec_per_block {
        for ec in &ec_blocks {
            out.push(ec[i]);
        }
    }
    out
}

fn draw_finder(grid: &mut [u8], func: &mut [bool], size: usize, r0: isize, c0: isize) {
    for dr in -1..=7 {
        for dc in -1..=7 {
            let r = r0 + dr;
            let c = c0 + dc;
            if r < 0 || c < 0 || r >= size as isize || c >= size as isize {
                continue;
            }
            let idx = r as usize * size + c as usize;
            let on = (0..=6).contains(&dr)
                && (0..=6).contains(&dc)
                && (dr == 0 || dr == 6 || dc == 0 || dc == 6 || ((2..=4).contains(&dr) && (2..=4).contains(&dc)));
            grid[idx] = if on { 1 } else { 0 };
            func[idx] = true;
        }
    }
}

fn draw_alignment(grid: &mut [u8], func: &mut [bool], size: usize, cr: usize, cc: usize) {
    for dr in -2isize..=2 {
        for dc in -2isize..=2 {
            let r = (cr as isize + dr) as usize;
            let c = (cc as isize + dc) as usize;
            let idx = r * size + c;
            let dist = dr.abs().max(dc.abs());
            grid[idx] = if dist == 0 || dist == 2 { 1 } else { 0 };
            func[idx] = true;
        }
    }
}

fn draw_format_bits(grid: &mut [u8], func: &mut [bool], size: usize, mask: usize) {
    let bits = FORMAT_L[mask];
    let set = |grid: &mut [u8], func: &mut [bool], r: usize, c: usize, val: u8| {
        let idx = r * size + c;
        grid[idx] = val;
        func[idx] = true;
    };
    // Around top-left finder
    for i in 0..=5 {
        set(grid, func, 8, i, ((bits >> (14 - i)) & 1) as u8);
    }
    set(grid, func, 8, 7, ((bits >> 8) & 1) as u8);
    set(grid, func, 8, 8, ((bits >> 7) & 1) as u8);
    set(grid, func, 7, 8, ((bits >> 6) & 1) as u8);
    for i in 0..=5 {
        set(grid, func, 5 - i, 8, ((bits >> (5 - i)) & 1) as u8);
    }
    // Split bottom-left & top-right
    for i in 0..=6 {
        set(grid, func, size - 1 - i, 8, ((bits >> (14 - i)) & 1) as u8);
    }
    for i in 0..=7 {
        set(grid, func, 8, size - 8 + i, ((bits >> (7 - i)) & 1) as u8);
    }
    // Always-dark module
    set(grid, func, 4 * ((size - 17) / 4) + 9, 8, 1);
}

fn draw_version_bits(grid: &mut [u8], func: &mut [bool], size: usize, version_bits: u32) {
    if version_bits == 0 {
        return;
    }
    for i in 0..18 {
        let bit = ((version_bits >> i) & 1) as u8;
        let a = size - 11 + (i % 3);
        let b = i / 3;
        grid[a * size + b] = bit;
        func[a * size + b] = true;
        grid[b * size + a] = bit;
        func[b * size + a] = true;
    }
}

#[inline]
fn mask_bit(mask: usize, r: usize, c: usize) -> bool {
    match mask {
        0 => (r + c) % 2 == 0,
        1 => r % 2 == 0,
        2 => c % 3 == 0,
        3 => (r + c) % 3 == 0,
        4 => ((r / 2) + (c / 3)) % 2 == 0,
        5 => ((r * c) % 2) + ((r * c) % 3) == 0,
        6 => (((r * c) % 2) + ((r * c) % 3)) % 2 == 0,
        _ => (((r + c) % 2) + ((r * c) % 3)) % 2 == 0,
    }
}

/// Encodes `text` into a QR matrix (`size x size`, row-major `0`/`1` modules).
/// Returns `None` if empty or longer than Version 8 Byte-mode ECC-L (192 bytes).
pub fn encode_matrix(text: &str) -> Option<(usize, Vec<u8>)> {
    let payload = text.as_bytes();
    if payload.is_empty() || payload.len() > 192 {
        return None;
    }
    let spec = *SPECS.iter().find(|s| payload.len() + 2 <= s.total_data)?;
    let size = spec.size;
    let codewords = build_codewords(payload, spec);

    let mut grid = vec![0u8; size * size];
    let mut func = vec![false; size * size];

    draw_finder(&mut grid, &mut func, size, 0, 0);
    draw_finder(&mut grid, &mut func, size, 0, (size - 7) as isize);
    draw_finder(&mut grid, &mut func, size, (size - 7) as isize, 0);

    // Timing patterns
    for i in 8..size - 8 {
        let bit = if i % 2 == 0 { 1 } else { 0 };
        grid[6 * size + i] = bit;
        func[6 * size + i] = true;
        grid[i * size + 6] = bit;
        func[i * size + 6] = true;
    }

    // Alignment patterns
    for &r in spec.align {
        for &c in spec.align {
            let corner = (r == 6 && c == 6)
                || (r == 6 && c == size - 7)
                || (r == size - 7 && c == 6);
            if !corner {
                draw_alignment(&mut grid, &mut func, size, r, c);
            }
        }
    }

    // Reserve format + version modules before zig-zag data placement
    draw_format_bits(&mut grid, &mut func, size, 0);
    draw_version_bits(&mut grid, &mut func, size, spec.version_bits);

    // Zig-zag placement
    let mut bit_idx = 0usize;
    let total_bits = codewords.len() * 8;
    let mut right = (size - 1) as isize;
    let mut upward = true;
    while right >= 1 {
        if right == 6 {
            right -= 1; // skip vertical timing column
        }
        for vert in 0..size {
            let r = if upward { size - 1 - vert } else { vert };
            for dx in 0..=1 {
                let c = (right - dx) as usize;
                let idx = r * size + c;
                if !func[idx] && bit_idx < total_bits {
                    let b = (codewords[bit_idx >> 3] >> (7 - (bit_idx & 7))) & 1;
                    grid[idx] = b;
                    bit_idx += 1;
                }
            }
        }
        upward = !upward;
        right -= 2;
    }

    // Fixed mask 0 (xor only non-function modules); clean & fast for on-screen URL QR codes.
    let best_mask = 0usize;
    for r in 0..size {
        for c in 0..size {
            let idx = r * size + c;
            if !func[idx] && mask_bit(best_mask, r, c) {
                grid[idx] ^= 1;
            }
        }
    }
    draw_format_bits(&mut grid, &mut func, size, best_mask);
    Some((size, grid))
}

/// Packs the QR matrix as `[u8 size][packed row-major bits, MSB first]` for binary JNI.
pub fn encode_packed(text: &str) -> Option<Vec<u8>> {
    let (size, grid) = encode_matrix(text)?;
    let byte_len = (grid.len() + 7) / 8;
    let mut out = Vec::with_capacity(1 + byte_len);
    out.push(size as u8);
    let mut cur = 0u8;
    let mut count = 0u8;
    for m in grid {
        cur = (cur << 1) | (m & 1);
        count += 1;
        if count == 8 {
            out.push(cur);
            cur = 0;
            count = 0;
        }
    }
    if count > 0 {
        out.push(cur << (8 - count));
    }
    Some(out)
}

/// Decode one or more QR codes from an 8-bit greyscale image buffer using
/// pure-Rust `rqrr` (`WanzenBug/rqrr`, Apache-2.0 / MIT).
pub fn decode_luma(width: usize, height: usize, luma: &[u8]) -> Result<Vec<String>, String> {
    if width == 0 || height == 0 || width > 4096 || height > 4096 {
        return Err("invalid image dimensions".to_string());
    }
    let expected = width
        .checked_mul(height)
        .ok_or_else(|| "image dimension overflow".to_string())?;
    if luma.len() < expected {
        return Err("image buffer smaller than width * height".to_string());
    }
    let mut img = rqrr::PreparedImage::prepare_from_greyscale(width, height, |x, y| {
        luma[y * width + x]
    });
    let grids = img.detect_grids();
    let mut out = Vec::new();
    for grid in grids {
        if let Ok((_meta, content)) = grid.decode() {
            if !content.is_empty() {
                out.push(content);
            }
        }
    }
    Ok(out)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn rs_syndrome_is_zero() {
        let data = b"https://a.io";
        let spec = SPECS[0];
        let cw = build_codewords(data, spec);
        assert_eq!(cw.len(), spec.total_data + spec.ec_per_block);
        // Evaluate codeword polynomial at alpha^0..alpha^(ec-1); each must equal 0.
        let mut root = 1u8;
        for _ in 0..spec.ec_per_block {
            let mut eval = 0u8;
            for &b in &cw {
                eval = gf_mul(eval, root) ^ b;
            }
            assert_eq!(eval, 0);
            root = gf_mul(root, 2);
        }
    }

    #[test]
    fn encode_matrix_and_packed_basics() {
        let (size, grid) = encode_matrix("https://github.com/dwicao/dextop-rust").unwrap();
        assert!(size >= 25 && grid.len() == size * size);
        // Top-left finder corners dark
        assert_eq!(grid[0], 1);
        assert_eq!(grid[6], 1);
        assert_eq!(grid[3 * size + 3], 1);
        // Timing pattern alternates
        assert_eq!(grid[6 * size + 8], 1);
        assert_eq!(grid[6 * size + 9], 0);
        // Bounds
        assert!(encode_matrix("").is_none());
        assert!(encode_matrix(&"a".repeat(200)).is_none());
        // Packed round-trip
        let packed = encode_packed("https://example.com").unwrap();
        assert_eq!(packed[0] as usize, 25);
        assert_eq!(packed.len(), 1 + (25 * 25 + 7) / 8);
    }

    #[test]
    fn encode_matrix_versions_and_boundary_sizes() {
        for len in [17usize, 32, 53, 78, 106, 134, 154, 192] {
            let input = "x".repeat(len);
            let m = encode_matrix(&input);
            assert!(m.is_some(), "expected matrix for len={len}");
            let (size, grid) = m.unwrap();
            assert_eq!(grid.len(), size * size);
            assert!(size >= 21 && (size - 21) % 4 == 0);
        }
        assert!(encode_matrix(&"x".repeat(193)).is_none());
    }

    #[test]
    fn encode_then_decode_luma_round_trip() {
        let payload = "https://github.com/dwicao/dextop-rust";
        let (size, grid) = encode_matrix(payload).unwrap();
        let quiet = 4usize;
        let scale = 4usize;
        let dim = (size + quiet * 2) * scale;
        let mut luma = vec![255u8; dim * dim];
        for r in 0..size {
            for c in 0..size {
                if grid[r * size + c] != 0 {
                    for dy in 0..scale {
                        for dx in 0..scale {
                            let y = (r + quiet) * scale + dy;
                            let x = (c + quiet) * scale + dx;
                            luma[y * dim + x] = 0;
                        }
                    }
                }
            }
        }
        let decoded = decode_luma(dim, dim, &luma).unwrap();
        assert_eq!(decoded, vec![payload.to_string()]);
    }
}
