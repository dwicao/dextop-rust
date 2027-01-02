//! Live token-bucket speed limiter — clean-room 1:1 port of
//! `anefzaoui/misterdownloadmanager` `crates/engine/src/limiter.rs` (GPL-3.0).
//!
//! Uses `std::sync::{Mutex, Condvar}` (no async runtime). Changing or clearing
//! the limit wakes all waiting workers immediately via `Condvar` so the new
//! rate applies to in-flight debt right away.

use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Condvar, Mutex};
use std::time::{Duration, Instant};

const BURST_SECS: f64 = 1.0;

#[derive(Debug)]
struct Bucket {
    tokens: f64,
    last: Instant,
    earned: f64,
    era: u64,
}

impl Bucket {
    fn refill(&mut self, rate: u64, now: Instant) {
        let earned = now.saturating_duration_since(self.last).as_secs_f64() * rate as f64;
        self.last = now;
        if rate > 0 {
            self.earned += earned;
            self.tokens = (self.tokens + earned).min(rate as f64 * BURST_SECS);
        }
    }
}

#[derive(Debug, Clone, Copy)]
pub struct Mark {
    at: f64,
    era: u64,
}

pub struct Limiter {
    rate: AtomicU64,
    bucket: Mutex<Bucket>,
    taken: AtomicU64,
    changed: Condvar,
}

impl Limiter {
    pub fn new(rate: Option<u64>) -> Self {
        Limiter {
            rate: AtomicU64::new(rate.unwrap_or(0)),
            bucket: Mutex::new(Bucket {
                tokens: 0.0,
                last: Instant::now(),
                earned: 0.0,
                era: 0,
            }),
            taken: AtomicU64::new(0),
            changed: Condvar::new(),
        }
    }

    pub fn taken(&self) -> u64 {
        self.taken.load(Ordering::Relaxed)
    }

    pub fn get(&self) -> Option<u64> {
        Some(self.rate.load(Ordering::Relaxed)).filter(|&r| r > 0)
    }

    /// Update speed limit live (None / 0 = unlimited). All active waits wake
    /// and recalculate against the new rate; clearing forgives existing debt.
    pub fn set(&self, rate: Option<u64>) {
        let next = rate.unwrap_or(0);
        {
            let mut b = self.bucket.lock().unwrap_or_else(|e| e.into_inner());
            let old = self.rate.load(Ordering::Relaxed);
            if old == next {
                return;
            }
            b.refill(old, Instant::now());
            if next == 0 {
                b.tokens = 0.0;
                b.era = b.era.wrapping_add(1);
            }
            self.rate.store(next, Ordering::Relaxed);
        }
        self.changed.notify_all();
    }

    pub fn take(&self, bytes: u64) -> Option<Mark> {
        self.taken.fetch_add(bytes, Ordering::Relaxed);
        if self.rate.load(Ordering::Relaxed) == 0 || bytes == 0 {
            return None;
        }
        let mut b = self.bucket.lock().unwrap_or_else(|e| e.into_inner());
        let rate = self.rate.load(Ordering::Relaxed);
        if rate == 0 {
            return None;
        }
        b.refill(rate, Instant::now());
        b.tokens -= bytes as f64;
        (b.tokens < 0.0).then_some(Mark {
            at: b.earned - b.tokens,
            era: b.era,
        })
    }

    /// Wait until `mark` clears or `is_running()` turns false. Returns quickly
    /// whenever `set()` raises/clears the rate mid-wait.
    pub fn wait_mark(&self, mark: Mark, is_running: &impl Fn() -> bool) {
        let mut b = self.bucket.lock().unwrap_or_else(|e| e.into_inner());
        loop {
            if !is_running() {
                return;
            }
            let rate = self.rate.load(Ordering::Relaxed);
            if rate == 0 || b.era != mark.era {
                return;
            }
            b.refill(rate, Instant::now());
            let remaining = mark.at - b.earned;
            if remaining <= 0.0 {
                return;
            }
            let wait = Duration::from_secs_f64((remaining / rate as f64).min(0.05));
            let (guard, _) = self
                .changed
                .wait_timeout(b, wait)
                .unwrap_or_else(|e| e.into_inner());
            b = guard;
        }
    }

    /// Account bytes and wait on this limiter if rate-limited.
    pub fn acquire(&self, bytes: u64, is_running: &impl Fn() -> bool) {
        if let Some(mark) = self.take(bytes) {
            self.wait_mark(mark, is_running);
        }
    }

    /// Wake sleeping workers (e.g. on pause/cancel).
    pub fn wake_all(&self) {
        self.changed.notify_all();
    }
}

/// Apply both global and per-download limiters concurrently so the worker waits
/// for `max(global_debt, per_dl_debt)` rather than summing both waits sequentially.
pub fn wait_combined(
    global: &Limiter,
    per_dl: &Limiter,
    bytes: u64,
    is_running: &impl Fn() -> bool,
) {
    let mg = global.take(bytes);
    let mp = per_dl.take(bytes);
    if mg.is_none() && mp.is_none() {
        return;
    }
    loop {
        if !is_running() {
            return;
        }
        let mut done = true;
        if let Some(m) = mg {
            let mut b = global.bucket.lock().unwrap_or_else(|e| e.into_inner());
            let rate = global.rate.load(Ordering::Relaxed);
            if rate > 0 && b.era == m.era {
                b.refill(rate, Instant::now());
                if m.at > b.earned {
                    let wait = Duration::from_secs_f64(((m.at - b.earned) / rate as f64).min(0.025));
                    let _ = global.changed.wait_timeout(b, wait);
                    done = false;
                }
            }
        }
        if !is_running() {
            return;
        }
        if let Some(m) = mp {
            let mut b = per_dl.bucket.lock().unwrap_or_else(|e| e.into_inner());
            let rate = per_dl.rate.load(Ordering::Relaxed);
            if rate > 0 && b.era == m.era {
                b.refill(rate, Instant::now());
                if m.at > b.earned {
                    let wait = Duration::from_secs_f64(((m.at - b.earned) / rate as f64).min(0.025));
                    let _ = per_dl.changed.wait_timeout(b, wait);
                    done = false;
                }
            }
        }
        if done {
            return;
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::Arc;

    #[test]
    fn clearing_limit_unblocks_waiting_worker_immediately() {
        let lim = Arc::new(Limiter::new(Some(1024)));
        let _ = lim.take(1024 * 60); // 60 seconds of debt
        let lim_t = lim.clone();
        let started = Instant::now();
        let h = std::thread::spawn(move || {
            if let Some(m) = lim_t.take(1024) {
                lim_t.wait_mark(m, &|| true);
            }
        });
        std::thread::sleep(Duration::from_millis(30));
        lim.set(None); // unlimited forgives debt immediately
        h.join().unwrap();
        assert!(started.elapsed() < Duration::from_secs(2));
        assert!(lim.taken() >= 1024 * 61);
    }

    #[test]
    fn raising_limit_shortens_wait_live() {
        let lim = Arc::new(Limiter::new(Some(1000)));
        let m = lim.take(10_000).unwrap(); // 10s debt at 1 KB/s
        let started = Instant::now();
        let lim_t = lim.clone();
        let h = std::thread::spawn(move || {
            lim_t.wait_mark(m, &|| true);
        });
        std::thread::sleep(Duration::from_millis(25));
        lim.set(Some(100_000_000)); // clear debt quickly
        h.join().unwrap();
        assert!(started.elapsed() < Duration::from_secs(2));
    }

    #[test]
    fn combined_tracks_bytes_even_when_unlimited() {
        let g = Limiter::new(None);
        let p = Limiter::new(None);
        wait_combined(&g, &p, 4096, &|| true);
        assert_eq!(g.taken(), 4096);
        assert_eq!(p.taken(), 4096);
    }
}
