//! Dynamic segmentation planner — clean-room 1:1 port of
//! `anefzaoui/misterdownloadmanager` `crates/engine/src/planner.rs` (GPL-3.0).
//!
//! Pure logic, zero I/O. When a worker becomes free it:
//! 1. takes an unassigned, unfinished segment (resume or failed worker);
//! 2. else preempts the segment immediately following the one it finished if
//!    that segment's worker has not started receiving yet and waited at least
//!    `preempt_after`;
//! 3. else splits the segment that would finish last (proportional to worker
//!    speeds so both finish together), aligned down to `ALIGN` (4 KiB), never
//!    leaving a share smaller than `min_split`, and skipping splits that can't
//!    beat `2 * preempt_after`.
//!
//! Workers must `claim` bytes before writing and `commit` after. Splits are
//! always measured from `reserved`, never cutting into bytes in flight.

use rustc_hash::FxHashMap;
use serde::{Deserialize, Serialize};
use std::time::{Duration, Instant};

pub type WorkerId = u32;

/// Split points are rounded down to this boundary when possible.
pub const ALIGN: u64 = 4096;

/// In sequential order (Preview), minimum chunk before next worker takes what follows.
pub const SEQ_CHUNK: u64 = 4 << 20;
const SEQ_SECS: f64 = 4.0;
const SEQ_CHUNK_MAX: u64 = 64 << 20;

/// Connection considered stalled after silence >= max(stall_after, STALL_GAPS * longest_gap).
const STALL_GAPS: u32 = 4;

/// Threshold before an assignment's own throughput is trusted for splitting.
const SHOWN: u64 = 64 * 1024;
const SHOWN_IN: Duration = Duration::from_millis(250);

/// One contiguous half-open byte range `[start, end)`.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Segment {
    pub start: u64,
    /// `[start, cursor)` is written to disk.
    pub cursor: u64,
    /// `[cursor, reserved)` is claimed by worker and in flight.
    pub reserved: u64,
    /// Exclusive end; shrinks when split.
    pub end: u64,
    pub worker: Option<WorkerId>,
    /// Worker has received at least one byte (cannot be preempted).
    pub receiving: bool,
    pub given_at: Option<Instant>,
    pub heard_at: Option<Instant>,
    /// None while worker waits on disk so slow disk is never misclassified as stalled.
    pub listening_since: Option<Instant>,
    pub longest_gap: Duration,
    pub since: Option<Instant>,
    pub got: u64,
    pub given_from: u64,
}

impl Segment {
    pub fn unclaimed(&self) -> u64 {
        self.end.saturating_sub(self.reserved)
    }
}

/// Persisted form of a segment for resume state.
#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize, Deserialize)]
pub struct SavedSegment {
    pub start: u64,
    pub cursor: u64,
    pub end: u64,
}

/// Snapshot returned in `download.status` for the live SegmentProgressView.
#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize, Deserialize)]
pub struct SegmentSnapshot {
    pub start: u64,
    pub cursor: u64,
    pub reserved: u64,
    pub end: u64,
    pub active: bool,
    pub receiving: bool,
}

/// Work assignment `[from, to)` handed to a worker.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Assignment {
    pub from: u64,
    pub to: u64,
    /// Bytes directly before `from` already on disk (for resume overlap check).
    pub written: u64,
    /// Worker whose unreceiving segment was preempted (its next claim gets `Lost`).
    pub preempted: Option<WorkerId>,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Claim {
    Granted(u64),
    Lost,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct InvalidState;

#[derive(Clone, Debug)]
pub struct Planner {
    size: u64,
    min_split: u64,
    preempt_after: Duration,
    stall_after: Duration,
    last_claim: Option<Instant>,
    reconnected_at: Option<Instant>,
    pace: Option<f64>,
    speeds: FxHashMap<WorkerId, f64>,
    sequential: bool,
    segs: Vec<Segment>,
}

fn fresh(start: u64, end: u64, worker: Option<WorkerId>) -> Segment {
    let now = worker.map(|_| Instant::now());
    Segment {
        start,
        cursor: start,
        reserved: start,
        end,
        worker,
        receiving: false,
        given_at: now,
        heard_at: now,
        listening_since: now,
        longest_gap: Duration::ZERO,
        since: None,
        got: 0,
        given_from: start,
    }
}

fn shown_speed(s: &Segment, now: Instant) -> Option<f64> {
    let since = s.since?;
    let dt = now.saturating_duration_since(since);
    if s.got < SHOWN || dt < SHOWN_IN {
        return None;
    }
    let secs = dt.as_secs_f64();
    (secs > 0.0).then_some(s.got as f64 / secs)
}

fn seq_chunk(s: &Segment, base: u64) -> u64 {
    let speed = s.since.and_then(|t| {
        let dt = Instant::now().saturating_duration_since(t).as_secs_f64();
        (s.got >= SHOWN && dt > 0.0).then_some(s.got as f64 / dt)
    });
    match speed {
        Some(bps) => ((bps * SEQ_SECS) as u64).clamp(base, SEQ_CHUNK_MAX),
        None => base,
    }
}

fn cuts(from: u64, to: u64, k: u64) -> Vec<u64> {
    if k <= 1 || to <= from {
        return Vec::new();
    }
    let total = to - from;
    let step = total / k;
    let mut out = Vec::with_capacity((k - 1) as usize);
    for j in 1..k {
        let raw = from + step * j;
        let aligned = raw - raw % ALIGN;
        let pos = if aligned > from && aligned < to {
            aligned
        } else {
            raw
        };
        if out.last().copied().map_or(pos > from, |prev| pos > prev) && pos < to {
            out.push(pos);
        }
    }
    out
}

impl Planner {
    pub fn new(size: u64, min_split: u64) -> Self {
        let segs = if size == 0 {
            Vec::new()
        } else {
            vec![fresh(0, size, None)]
        };
        Planner {
            size,
            min_split: min_split.max(1),
            preempt_after: Duration::ZERO,
            stall_after: Duration::MAX,
            last_claim: None,
            reconnected_at: None,
            pace: None,
            speeds: FxHashMap::default(),
            sequential: false,
            segs,
        }
    }

    pub fn set_preempt_after(&mut self, d: Duration) {
        self.preempt_after = d;
    }

    pub fn set_stall_after(&mut self, d: Duration) {
        self.stall_after = d;
    }

    pub fn is_sequential(&self) -> bool {
        self.sequential
    }

    /// Fetch from the start onward so media can preview while downloading.
    pub fn set_sequential(&mut self, on: bool) {
        self.sequential = on;
        if !on {
            return;
        }
        let chunk = SEQ_CHUNK.max(self.min_split);
        let Some(front) = self
            .segs
            .iter()
            .find(|s| s.unclaimed() > 0)
            .map(|s| s.reserved)
        else {
            return;
        };
        let window = front.saturating_add((self.active_workers() as u64).max(1) * chunk);
        let mut i = 0;
        while i < self.segs.len() {
            let s = self.segs[i];
            let cut = (s.reserved / ALIGN + 1).saturating_mul(ALIGN);
            if s.worker.is_some() && s.reserved > window && cut < s.end {
                self.segs[i].end = cut;
                self.segs.insert(i + 1, fresh(cut, s.end, None));
                i += 1;
            }
            i += 1;
        }
    }

    /// Restore saved progress; rejects gaps, overlaps, or mismatched total size.
    pub fn resume(size: u64, min_split: u64, saved: &[SavedSegment]) -> Result<Self, InvalidState> {
        let mut expect = 0u64;
        for s in saved {
            if s.start != expect || s.cursor < s.start || s.cursor > s.end || s.end <= s.start {
                return Err(InvalidState);
            }
            expect = s.end;
        }
        if expect != size {
            return Err(InvalidState);
        }
        let segs = saved
            .iter()
            .map(|s| Segment {
                start: s.start,
                cursor: s.cursor,
                reserved: s.cursor,
                end: s.end,
                worker: None,
                receiving: false,
                given_at: None,
                heard_at: None,
                listening_since: None,
                longest_gap: Duration::ZERO,
                since: None,
                got: 0,
                given_from: s.cursor,
            })
            .collect();
        Ok(Planner {
            size,
            min_split: min_split.max(1),
            preempt_after: Duration::ZERO,
            stall_after: Duration::MAX,
            last_claim: None,
            reconnected_at: None,
            pace: None,
            speeds: FxHashMap::default(),
            sequential: false,
            segs,
        })
    }

    pub fn save(&self) -> Vec<SavedSegment> {
        self.segs
            .iter()
            .map(|s| SavedSegment {
                start: s.start,
                cursor: s.cursor,
                end: s.end,
            })
            .collect()
    }

    pub fn snapshot(&self) -> Vec<SegmentSnapshot> {
        self.segs
            .iter()
            .map(|s| SegmentSnapshot {
                start: s.start,
                cursor: s.cursor,
                reserved: s.reserved,
                end: s.end,
                active: s.worker.is_some(),
                receiving: s.receiving,
            })
            .collect()
    }

    pub fn size(&self) -> u64 {
        self.size
    }

    pub fn segments(&self) -> &[Segment] {
        &self.segs
    }

    pub fn downloaded(&self) -> u64 {
        self.segs.iter().map(|s| s.cursor.saturating_sub(s.start)).sum()
    }

    pub fn is_complete(&self) -> bool {
        self.segs.iter().all(|s| s.cursor == s.end)
    }

    pub fn active_workers(&self) -> usize {
        self.segs.iter().filter(|s| s.worker.is_some()).count()
    }

    pub fn receiving_workers(&self) -> usize {
        self.segs
            .iter()
            .filter(|s| s.worker.is_some() && s.receiving)
            .count()
    }

    /// Pre-divide unclaimed ranges across `n` connections so early requests
    /// never ask the server/proxy for 2.5x the file size.
    pub fn spread(&mut self, n: u32) {
        if self.segs.iter().filter(|s| s.worker.is_some()).count() > 1 {
            return;
        }
        let mut pieces: Vec<u64> = self
            .segs
            .iter()
            .map(|s| u64::from(s.unclaimed() > 0))
            .collect();
        let mut given: u64 = pieces.iter().sum();
        if given >= u64::from(n) {
            return;
        }
        while given < u64::from(n) {
            let next = self
                .segs
                .iter()
                .zip(&pieces)
                .enumerate()
                .filter(|(_, (_, k))| **k > 0)
                .map(|(i, (s, k))| (i, s.unclaimed() / (k + 1)))
                .max_by_key(|&(i, piece)| (piece, std::cmp::Reverse(i)));
            match next {
                Some((i, piece)) if piece >= self.min_split => pieces[i] += 1,
                _ => break,
            }
            given += 1;
        }
        let mut segs = Vec::with_capacity(given as usize + self.segs.len());
        for (s, &k) in self.segs.iter().zip(&pieces) {
            let cs = cuts(s.reserved, s.end, k);
            let Some(&first_end) = cs.first() else {
                segs.push(*s);
                continue;
            };
            segs.push(Segment {
                end: first_end,
                ..*s
            });
            for (j, &start) in cs.iter().enumerate() {
                let end = cs.get(j + 1).copied().unwrap_or(s.end);
                segs.push(fresh(start, end, None));
            }
        }
        self.segs = segs;
    }

    /// Assign next work to worker `w`. `after` is the exclusive end of the
    /// segment `w` just completed, if any.
    pub fn assign(&mut self, w: WorkerId, after: Option<u64>) -> Option<Assignment> {
        self.release(w);
        let now = Instant::now();

        if self.sequential {
            let base = SEQ_CHUNK.max(self.min_split);
            let open = self
                .segs
                .iter()
                .position(|s| s.worker.is_none() && s.unclaimed() > 0);
            let split = self
                .segs
                .iter()
                .enumerate()
                .filter(|(_, s)| s.worker.is_some())
                .find_map(|(i, s)| {
                    let chunk = seq_chunk(s, base);
                    (s.unclaimed() >= chunk.saturating_add(base)).then_some((i, s.reserved + chunk))
                })
                .or_else(|| {
                    self.segs
                        .iter()
                        .enumerate()
                        .filter(|(_, s)| s.worker.is_some() && s.unclaimed() >= base.saturating_mul(2))
                        .map(|(i, s)| {
                            let mid = s.reserved + s.unclaimed() / 2;
                            let aligned = mid - mid % ALIGN;
                            let cut = if aligned > s.reserved && aligned < s.end {
                                aligned
                            } else {
                                mid
                            };
                            (i, cut)
                        })
                        .next()
                });
            match (open, split) {
                (Some(o), Some((sp, mid))) if self.segs[o].cursor > mid => {
                    return Some(self.split_at(sp, mid, w));
                }
                (Some(o), _) => return Some(self.give(o, w, None)),
                (None, Some((sp, mid))) => return Some(self.split_at(sp, mid, w)),
                (None, None) => {}
            }
        }

        // 1. Unassigned, unfinished segment.
        if let Some(i) = self
            .segs
            .iter()
            .position(|s| s.worker.is_none() && s.unclaimed() > 0)
        {
            return Some(self.give(i, w, None));
        }

        // 2. Preempt the next segment if its worker hasn't received data yet past preempt_after.
        if let Some(after_pos) = after {
            if let Some(i) = self.segs.iter().position(|s| s.start == after_pos) {
                let s = self.segs[i];
                let waited = s
                    .given_at
                    .map(|t| now.saturating_duration_since(t))
                    .unwrap_or(Duration::ZERO);
                if s.worker.is_some()
                    && !s.receiving
                    && s.unclaimed() > 0
                    && waited >= self.preempt_after
                {
                    let prev = s.worker;
                    return Some(self.give(i, w, prev));
                }
            }
        }

        // 3. Split the segment that would finish last so both connections finish together.
        let usual = self.pace.or_else(|| {
            let shown: Vec<f64> = self
                .segs
                .iter()
                .filter_map(|s| shown_speed(s, now))
                .collect();
            (!shown.is_empty()).then(|| shown.iter().sum::<f64>() / shown.len() as f64)
        });
        let speed_of = |s: &Segment| shown_speed(s, now).or(usual).filter(|v| *v > 0.0);
        let time_left = |s: &Segment| s.unclaimed() as f64 / speed_of(s).unwrap_or(1.0);
        let (i, seg) = self
            .segs
            .iter()
            .enumerate()
            .filter(|(_, s)| s.unclaimed() / 2 >= self.min_split && self.worth_splitting(s, now))
            .max_by(|(i, a), (j, b)| time_left(a).total_cmp(&time_left(b)).then(j.cmp(i)))?;
        let left = seg.unclaimed();
        let mine = self.speeds.get(&w).copied().or(self.pace);
        let keep = match (speed_of(seg), mine) {
            (Some(theirs), Some(mine)) => (left as f64 * theirs / (theirs + mine)) as u64,
            _ => left / 2,
        };
        let keep = keep.clamp(self.min_split, left - self.min_split);
        let mut mid = seg.reserved + keep;
        let aligned = mid - mid % ALIGN;
        if aligned >= seg.reserved + self.min_split {
            mid = aligned;
        }
        Some(self.split_at(i, mid, w))
    }

    fn give(&mut self, i: usize, w: WorkerId, preempted: Option<WorkerId>) -> Assignment {
        let now = Instant::now();
        let s = &mut self.segs[i];
        s.worker = Some(w);
        s.receiving = false;
        s.reserved = s.cursor;
        s.given_at = Some(now);
        s.heard_at = Some(now);
        s.listening_since = Some(now);
        s.longest_gap = Duration::ZERO;
        s.since = None;
        s.got = 0;
        s.given_from = s.cursor;
        Assignment {
            from: s.cursor,
            to: s.end,
            written: s.cursor.saturating_sub(s.start),
            preempted,
        }
    }

    fn split_at(&mut self, i: usize, mid: u64, w: WorkerId) -> Assignment {
        let end = self.segs[i].end;
        self.segs[i].end = mid;
        self.segs.insert(i + 1, fresh(mid, end, Some(w)));
        Assignment {
            from: mid,
            to: end,
            written: 0,
            preempted: None,
        }
    }

    fn worth_splitting(&self, s: &Segment, now: Instant) -> bool {
        let Some(speed) = shown_speed(s, now).or(self.pace).filter(|v| *v > 0.0) else {
            return true;
        };
        let left = Duration::from_secs_f64(s.unclaimed() as f64 / speed);
        left >= self.preempt_after.saturating_mul(2)
    }

    pub fn end_of(&self, w: WorkerId) -> Option<u64> {
        self.segs.iter().find(|s| s.worker == Some(w)).map(|s| s.end)
    }

    pub fn room(&self, w: WorkerId, at: u64) -> Option<u64> {
        let s = self.segs.iter().find(|s| s.worker == Some(w))?;
        Some(s.end.saturating_sub(at))
    }

    pub fn holds(&self, w: WorkerId) -> bool {
        self.segs.iter().any(|s| s.worker == Some(w))
    }

    pub fn claim(&mut self, w: WorkerId, pos: u64, len: u64) -> Claim {
        let Some(s) = self.segs.iter_mut().find(|s| s.worker == Some(w)) else {
            return Claim::Lost;
        };
        if pos != s.reserved {
            return Claim::Lost;
        }
        let n = len.min(s.unclaimed());
        s.reserved += n;
        if n > 0 {
            let now = Instant::now();
            if s.receiving {
                if let Some(listening) = s.listening_since {
                    s.longest_gap = s.longest_gap.max(now.saturating_duration_since(listening));
                }
            }
            s.since.get_or_insert(now);
            s.got += n;
            s.heard_at = Some(now);
            s.listening_since = Some(now);
            s.receiving = true;
            self.last_claim = Some(now);
        }
        Claim::Granted(n)
    }

    /// Commit `[pos, pos + len)` as durably written to disk.
    pub fn commit(&mut self, w: WorkerId, pos: u64, len: u64) {
        if let Some(s) = self.segs.iter_mut().find(|s| s.worker == Some(w)) {
            if pos == s.cursor && pos.saturating_add(len) <= s.reserved {
                s.cursor = pos + len;
            }
        }
    }

    /// Release worker `w`'s segment (recording its achieved speed for future splits).
    pub fn release(&mut self, w: WorkerId) {
        let now = Instant::now();
        if let Some(s) = self.segs.iter_mut().find(|s| s.worker == Some(w)) {
            if let Some(speed) = shown_speed(s, now) {
                self.speeds.insert(w, speed);
                self.pace = Some(match self.pace {
                    Some(prev) => prev * 0.7 + speed * 0.3,
                    None => speed,
                });
            }
            s.worker = None;
            s.reserved = s.cursor;
            s.receiving = false;
            s.listening_since = None;
        }
    }

    /// Pause/resume stall timer while worker waits on disk I/O.
    pub fn disk_wait(&mut self, w: WorkerId, waiting: bool) {
        if let Some(s) = self.segs.iter_mut().find(|s| s.worker == Some(w)) {
            s.listening_since = (!waiting).then(Instant::now);
        }
    }

    fn quiet(&self, i: usize, now: Instant) -> Option<(Instant, Duration)> {
        let s = &self.segs[i];
        let heard = s
            .listening_since
            .filter(|_| s.worker.is_some() && s.cursor < s.end)?;
        let limit = self.stall_after.max(s.longest_gap.saturating_mul(STALL_GAPS));
        (now.saturating_duration_since(heard) >= limit).then_some((heard, limit))
    }

    /// True if `w` is stalled while other connections are still receiving data,
    /// paced so only one connection reconnects per `limit / 2`.
    pub fn stalled(&mut self, w: WorkerId) -> bool {
        let now = Instant::now();
        let Some((heard, limit)) = self
            .segs
            .iter()
            .position(|s| s.worker == Some(w))
            .and_then(|i| self.quiet(i, now))
        else {
            return false;
        };
        if self.stall_after == Duration::MAX {
            return false;
        }
        let later = match heard.checked_add(limit / 4) {
            Some(t) => t,
            None => return false,
        };
        let others_received = self.last_claim.is_some_and(|t| t >= later);
        let turn = self
            .reconnected_at
            .is_none_or(|t| now.saturating_duration_since(t) >= limit / 2);
        if others_received && turn {
            self.reconnected_at = Some(now);
            return true;
        }
        false
    }

    /// Merge the next unreceiving segment into `w`'s segment so an active
    /// plain-GET stream keeps flowing without starting a redundant Range request.
    pub fn absorb_next(&mut self, w: WorkerId) -> bool {
        let Some(i) = self.segs.iter().position(|s| s.worker == Some(w)) else {
            return false;
        };
        let Some(next) = self.segs.get(i + 1).copied() else {
            return false;
        };
        if next.receiving || next.cursor > next.start {
            return false;
        }
        self.segs[i].end = next.end;
        self.segs.remove(i + 1);
        true
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn spread_creates_equal_aligned_pieces_without_exceeding_size() {
        let mut p = Planner::new(100 * 1024 * 1024, 256 * 1024);
        p.spread(8);
        assert_eq!(p.segments().len(), 8);
        let mut expect = 0u64;
        for s in p.segments() {
            assert_eq!(s.start, expect);
            assert!(s.end > s.start);
            expect = s.end;
        }
        assert_eq!(expect, 100 * 1024 * 1024);
    }

    #[test]
    fn assign_claim_commit_and_dynamic_split() {
        let total = 10 * 1024 * 1024;
        let mut p = Planner::new(total, 256 * 1024);
        let a1 = p.assign(1, None).unwrap();
        assert_eq!((a1.from, a1.to), (0, total));
        assert_eq!(p.claim(1, 0, 64 * 1024), Claim::Granted(64 * 1024));
        p.commit(1, 0, 64 * 1024);

        // Worker 2 splits worker 1's remaining segment in half (4 KiB aligned).
        let a2 = p.assign(2, None).unwrap();
        assert!(a2.from >= 64 * 1024 && a2.to == total);
        assert_eq!(a2.from % ALIGN, 0);
        assert_eq!(p.segments().len(), 2);
        assert_eq!(p.end_of(1), Some(a2.from));
        assert_eq!(p.downloaded(), 64 * 1024);
    }

    #[test]
    fn preempt_after_and_lost_claim() {
        let mut p = Planner::new(4 * 1024 * 1024, 256 * 1024);
        p.set_preempt_after(Duration::ZERO);
        p.spread(2);
        let a1 = p.assign(1, None).unwrap();
        let a2 = p.assign(2, None).unwrap();
        assert_eq!(a1.to, a2.from);
        // Worker 1 finishes seg 0 immediately and preempts unreceiving worker 2.
        assert_eq!(p.claim(1, 0, a1.to), Claim::Granted(a1.to));
        p.commit(1, 0, a1.to);
        let taken = p.assign(1, Some(a1.to)).unwrap();
        assert_eq!(taken.preempted, Some(2));
        assert_eq!(taken.from, a2.from);
        assert_eq!(p.claim(2, a2.from, 1024), Claim::Lost);
    }

    #[test]
    fn resume_validation_and_absorb_next() {
        let saved = vec![
            SavedSegment { start: 0, cursor: 100, end: 500 },
            SavedSegment { start: 500, cursor: 500, end: 1000 },
        ];
        assert!(Planner::resume(999, 64, &saved).is_err());
        let mut p = Planner::resume(1000, 64, &saved).unwrap();
        let a1 = p.assign(1, None).unwrap();
        assert_eq!(a1.written, 100);
        assert!(p.absorb_next(1));
        assert_eq!(p.end_of(1), Some(1000));
        assert_eq!(p.segments().len(), 1);
    }

    #[test]
    fn disk_wait_prevents_false_stall() {
        let mut p = Planner::new(1024 * 1024, 64 * 1024);
        p.set_stall_after(Duration::from_millis(1));
        p.spread(2);
        let _ = p.assign(1, None).unwrap();
        let _ = p.assign(2, None).unwrap();
        assert_eq!(p.claim(1, 0, 1024), Claim::Granted(1024));
        p.disk_wait(2, true);
        std::thread::sleep(Duration::from_millis(5));
        assert!(!p.stalled(2));
        p.disk_wait(2, false);
    }

    #[test]
    fn sequential_prioritizes_head() {
        let total = 32 * 1024 * 1024;
        let mut p = Planner::new(total, 256 * 1024);
        p.set_sequential(true);
        let a1 = p.assign(1, None).unwrap();
        assert_eq!(a1.from, 0);
        let a2 = p.assign(2, None).unwrap();
        assert_eq!(a2.from, SEQ_CHUNK);
        assert_eq!(a2.to, total);
    }
}
