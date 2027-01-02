//! Targeted damaged-range repair + pure-Rust ZIP CRC32 checker — clean-room
//! 1:1 port of `anefzaoui/misterdownloadmanager` `crates/engine/src/repair.rs`
//! and ZIP portion of `crates/extract/src/check.rs` (GPL-3.0).

use crate::dl_planner::SavedSegment;
use crate::dl_state::OVERLAP_BYTES;
use crate::dl_verify::Crc32;
use flate2::read::DeflateDecoder;
use serde::Serialize;
use std::fs::File;
use std::io::{self, Read, Seek, SeekFrom};
use std::path::Path;

#[derive(Clone, Debug, Serialize)]
pub struct ZipDamage {
    pub name: String,
    pub start: u64,
    pub end: u64,
}

#[derive(Clone, Debug, Serialize)]
pub struct ZipCheckReport {
    pub entries: usize,
    pub damaged: Vec<ZipDamage>,
    pub valid: bool,
}

pub fn merge_ranges(mut ranges: Vec<(u64, u64)>) -> Vec<(u64, u64)> {
    ranges.sort_unstable();
    let mut out: Vec<(u64, u64)> = Vec::with_capacity(ranges.len());
    for (s, e) in ranges {
        if s >= e {
            continue;
        }
        match out.last_mut() {
            Some(last) if s <= last.1 => last.1 = last.1.max(e),
            _ => out.push((s, e)),
        }
    }
    out
}

/// Build segments covering `[0, size)` where only `bad` ranges (+ `overlap`
/// prefix bytes on disk for verification) remain unfinished.
pub fn segments_for(size: u64, bad: &[(u64, u64)], overlap: u64) -> Option<Vec<SavedSegment>> {
    let clamped: Vec<(u64, u64)> = bad
        .iter()
        .map(|&(s, e)| (s.min(size), e.min(size)))
        .collect();
    let merged = merge_ranges(clamped);
    if merged.is_empty() {
        return None;
    }
    let mut segments = Vec::with_capacity(merged.len() * 2 + 1);
    let mut at = 0u64;
    for (s, e) in merged {
        let start = s.saturating_sub(overlap).max(at);
        if start > at {
            segments.push(SavedSegment {
                start: at,
                cursor: start,
                end: start,
            });
        }
        segments.push(SavedSegment {
            start,
            cursor: s,
            end: e,
        });
        at = e;
    }
    if at < size {
        segments.push(SavedSegment {
            start: at,
            cursor: size,
            end: size,
        });
    }
    Some(segments)
}

/// Mark `bad` ranges missing inside an existing partial `SavedSegment` list.
pub fn segments_repaired(
    size: u64,
    segments: &[SavedSegment],
    bad: &[(u64, u64)],
) -> Option<Vec<SavedSegment>> {
    let merged = merge_ranges(
        bad.iter()
            .map(|&(s, e)| (s.min(size), e.min(size)))
            .collect(),
    );
    if merged.is_empty() {
        return None;
    }
    let mut out = Vec::new();
    let mut changed = false;
    for &seg in segments {
        let mut cursor = seg.start;
        for &(bs, be) in &merged {
            if be <= seg.start || bs >= seg.cursor {
                continue;
            }
            let cut_s = bs.max(seg.start);
            let cut_e = be.min(seg.cursor);
            if cut_s > cursor {
                out.push(SavedSegment {
                    start: cursor,
                    cursor: cut_s,
                    end: cut_s,
                });
            }
            out.push(SavedSegment {
                start: cut_s,
                cursor: cut_s,
                end: cut_e,
            });
            cursor = cut_e;
            changed = true;
        }
        if cursor < seg.cursor {
            out.push(SavedSegment {
                start: cursor,
                cursor: seg.cursor,
                end: seg.cursor,
            });
        }
        if seg.cursor < seg.end {
            out.push(SavedSegment {
                start: seg.cursor,
                cursor: seg.cursor,
                end: seg.end,
            });
        }
    }
    changed.then_some(out)
}

fn read_u16_le(b: &[u8], o: usize) -> u16 {
    u16::from_le_bytes([b[o], b[o + 1]])
}
fn read_u32_le(b: &[u8], o: usize) -> u32 {
    u32::from_le_bytes([b[o], b[o + 1], b[o + 2], b[o + 3]])
}

/// Inspect a ZIP archive's Central Directory and validate Store (0) and
/// Deflate (8) entry CRC32 checksums, reporting exact `[start, end)` byte
/// ranges of any corrupted entry for targeted re-download.
pub fn check_zip_entries(path: &Path) -> io::Result<ZipCheckReport> {
    let mut f = File::open(path)?;
    let file_len = f.metadata()?.len();
    if file_len < 22 {
        return Err(io::Error::new(io::ErrorKind::InvalidData, "file too small for ZIP"));
    }
    let tail_len = file_len.min(65_557);
    f.seek(SeekFrom::Start(file_len - tail_len))?;
    let mut tail = vec![0u8; tail_len as usize];
    f.read_exact(&mut tail)?;

    let eocd_pos = (0..=tail.len().saturating_sub(22))
        .rev()
        .find(|&i| &tail[i..i + 4] == b"PK\x05\x06")
        .ok_or_else(|| io::Error::new(io::ErrorKind::InvalidData, "ZIP EOCD signature not found"))?;
    let total_entries = read_u16_le(&tail, eocd_pos + 10) as usize;
    let cd_size = read_u32_le(&tail, eocd_pos + 12) as u64;
    let cd_offset = read_u32_le(&tail, eocd_pos + 16) as u64;
    if cd_offset.saturating_add(cd_size) > file_len {
        return Err(io::Error::new(io::ErrorKind::InvalidData, "ZIP central directory out of bounds"));
    }

    f.seek(SeekFrom::Start(cd_offset))?;
    let mut cd = vec![0u8; cd_size as usize];
    f.read_exact(&mut cd)?;

    let mut pos = 0usize;
    let mut checked = 0usize;
    let mut damaged = Vec::new();
    while pos + 46 <= cd.len() && checked < total_entries {
        if &cd[pos..pos + 4] != b"PK\x01\x02" {
            break;
        }
        let method = read_u16_le(&cd, pos + 10);
        let expected_crc = read_u32_le(&cd, pos + 16);
        let comp_size = read_u32_le(&cd, pos + 20) as u64;
        let name_len = read_u16_le(&cd, pos + 28) as usize;
        let extra_len = read_u16_le(&cd, pos + 30) as usize;
        let comment_len = read_u16_le(&cd, pos + 32) as usize;
        let lfh_offset = read_u32_le(&cd, pos + 42) as u64;
        let name_end = pos + 46 + name_len;
        if name_end > cd.len() {
            break;
        }
        let name = String::from_utf8_lossy(&cd[pos + 46..name_end]).into_owned();
        pos = name_end + extra_len + comment_len;
        checked += 1;

        if name.ends_with('/') && comp_size == 0 {
            continue;
        }
        if lfh_offset + 30 > file_len {
            damaged.push(ZipDamage {
                name,
                start: lfh_offset.min(file_len),
                end: file_len,
            });
            continue;
        }
        let mut lfh = [0u8; 30];
        f.seek(SeekFrom::Start(lfh_offset))?;
        f.read_exact(&mut lfh)?;
        if &lfh[..4] != b"PK\x03\x04" {
            damaged.push(ZipDamage {
                name,
                start: lfh_offset,
                end: (lfh_offset + 30 + comp_size).min(file_len),
            });
            continue;
        }
        let lfh_name_len = read_u16_le(&lfh, 26) as u64;
        let lfh_extra_len = read_u16_le(&lfh, 28) as u64;
        let data_start = lfh_offset + 30 + lfh_name_len + lfh_extra_len;
        let data_end = data_start.saturating_add(comp_size).min(file_len);
        if data_end > file_len || data_start > data_end {
            damaged.push(ZipDamage {
                name,
                start: lfh_offset,
                end: file_len,
            });
            continue;
        }
        f.seek(SeekFrom::Start(data_start))?;
        let limited = f.by_ref().take(data_end - data_start);
        let mut hasher = Crc32::new();
        let mut buf = [0u8; 64 * 1024];
        let ok = match method {
            0 => {
                let mut r = limited;
                loop {
                    match r.read(&mut buf) {
                        Ok(0) => break true,
                        Ok(n) => hasher.update(&buf[..n]),
                        Err(_) => break false,
                    }
                }
            }
            8 => {
                let mut dec = DeflateDecoder::new(limited);
                loop {
                    match dec.read(&mut buf) {
                        Ok(0) => break true,
                        Ok(n) => hasher.update(&buf[..n]),
                        Err(_) => break false,
                    }
                }
            }
            _ => true,
        };
        if !ok || hasher.finalize() != expected_crc {
            damaged.push(ZipDamage {
                name,
                start: data_start,
                end: data_end,
            });
        }
    }
    let valid = damaged.is_empty();
    Ok(ZipCheckReport {
        entries: checked,
        damaged,
        valid,
    })
}

pub fn default_repair_segments(size: u64, bad: &[(u64, u64)]) -> Option<Vec<SavedSegment>> {
    segments_for(size, bad, OVERLAP_BYTES)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn segments_for_merges_and_keeps_overlap() {
        let segs = segments_for(1000, &[(200, 300), (250, 350)], 64).unwrap();
        assert_eq!(
            segs,
            vec![
                SavedSegment { start: 0, cursor: 136, end: 136 },
                SavedSegment { start: 136, cursor: 200, end: 350 },
                SavedSegment { start: 350, cursor: 1000, end: 1000 },
            ]
        );
    }

    #[test]
    fn segments_repaired_punches_holes_in_completed_prefix() {
        let saved = vec![SavedSegment { start: 0, cursor: 500, end: 1000 }];
        let out = segments_repaired(1000, &saved, &[(100, 200)]).unwrap();
        assert_eq!(
            out,
            vec![
                SavedSegment { start: 0, cursor: 100, end: 100 },
                SavedSegment { start: 100, cursor: 100, end: 200 },
                SavedSegment { start: 200, cursor: 500, end: 500 },
                SavedSegment { start: 500, cursor: 500, end: 1000 },
            ]
        );
    }

    #[test]
    fn check_zip_detects_corrupted_entry() {
        let dir = std::env::temp_dir().join("dextop_dl_repair_zip_test");
        let _ = std::fs::create_dir_all(&dir);
        let p = dir.join("test.zip");
        // Build a minimal valid stored ZIP with one entry "a.txt" = "hello".
        let data = b"hello";
        let crc = crate::dl_verify::crc32(data);
        let name = b"a.txt";
        let mut z = Vec::new();
        // Local file header
        z.extend_from_slice(b"PK\x03\x04");
        z.extend_from_slice(&20u16.to_le_bytes());
        z.extend_from_slice(&0u16.to_le_bytes());
        z.extend_from_slice(&0u16.to_le_bytes());
        z.extend_from_slice(&0u16.to_le_bytes());
        z.extend_from_slice(&0u16.to_le_bytes());
        z.extend_from_slice(&crc.to_le_bytes());
        z.extend_from_slice(&(data.len() as u32).to_le_bytes());
        z.extend_from_slice(&(data.len() as u32).to_le_bytes());
        z.extend_from_slice(&(name.len() as u16).to_le_bytes());
        z.extend_from_slice(&0u16.to_le_bytes());
        z.extend_from_slice(name);
        let data_off = z.len();
        z.extend_from_slice(data);
        // Central directory
        let cd_off = z.len() as u32;
        z.extend_from_slice(b"PK\x01\x02");
        z.extend_from_slice(&20u16.to_le_bytes());
        z.extend_from_slice(&20u16.to_le_bytes());
        z.extend_from_slice(&0u16.to_le_bytes());
        z.extend_from_slice(&0u16.to_le_bytes());
        z.extend_from_slice(&0u16.to_le_bytes());
        z.extend_from_slice(&0u16.to_le_bytes());
        z.extend_from_slice(&crc.to_le_bytes());
        z.extend_from_slice(&(data.len() as u32).to_le_bytes());
        z.extend_from_slice(&(data.len() as u32).to_le_bytes());
        z.extend_from_slice(&(name.len() as u16).to_le_bytes());
        z.extend_from_slice(&0u16.to_le_bytes());
        z.extend_from_slice(&0u16.to_le_bytes());
        z.extend_from_slice(&0u16.to_le_bytes());
        z.extend_from_slice(&0u16.to_le_bytes());
        z.extend_from_slice(&0u32.to_le_bytes());
        z.extend_from_slice(&0u32.to_le_bytes());
        z.extend_from_slice(name);
        let cd_size = (z.len() as u32) - cd_off;
        // EOCD
        z.extend_from_slice(b"PK\x05\x06");
        z.extend_from_slice(&0u16.to_le_bytes());
        z.extend_from_slice(&0u16.to_le_bytes());
        z.extend_from_slice(&1u16.to_le_bytes());
        z.extend_from_slice(&1u16.to_le_bytes());
        z.extend_from_slice(&cd_size.to_le_bytes());
        z.extend_from_slice(&cd_off.to_le_bytes());
        z.extend_from_slice(&0u16.to_le_bytes());

        std::fs::write(&p, &z).unwrap();
        let good = check_zip_entries(&p).unwrap();
        assert!(good.valid && good.entries == 1);

        // Flip one payload byte -> should report exact damaged range!
        z[data_off] ^= 0xff;
        std::fs::write(&p, &z).unwrap();
        let bad = check_zip_entries(&p).unwrap();
        assert!(!bad.valid && bad.damaged.len() == 1);
        assert_eq!(bad.damaged[0].start, data_off as u64);
        assert_eq!(bad.damaged[0].end, (data_off + data.len()) as u64);
        let _ = std::fs::remove_dir_all(&dir);
    }
}
