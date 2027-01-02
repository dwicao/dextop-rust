//! Mirror verification, credential isolation, and fault state machine —
//! clean-room 1:1 port of `anefzaoui/misterdownloadmanager`
//! `crates/engine/src/mirrors.rs` (GPL-3.0).

use serde::Serialize;

/// Consecutive failures before dropping a mirror (no completed part in between).
pub const TRIES: u32 = 3;

/// Size of each byte sample compared between mirror and primary.
pub const SAMPLE: u64 = 16 * 1024;

#[derive(Clone, Debug, PartialEq, Eq)]
pub enum MirrorProblem {
    Unsupported,
    NotTheFile,
    NoRanges,
    Failed(String),
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub enum MirrorState {
    Waiting,
    Checking,
    InUse,
    Dropped(MirrorProblem),
}

impl MirrorState {
    pub fn label(&self) -> String {
        match self {
            MirrorState::Waiting => "waiting".to_string(),
            MirrorState::Checking => "checking".to_string(),
            MirrorState::InUse => "in_use".to_string(),
            MirrorState::Dropped(MirrorProblem::Unsupported) => "dropped: unsupported".to_string(),
            MirrorState::Dropped(MirrorProblem::NotTheFile) => "dropped: not the same file".to_string(),
            MirrorState::Dropped(MirrorProblem::NoRanges) => "dropped: no range support".to_string(),
            MirrorState::Dropped(MirrorProblem::Failed(msg)) => format!("dropped: {msg}"),
        }
    }
}

#[derive(Clone, Debug)]
pub struct Slot {
    pub url: String,
    pub headers: Vec<(String, String)>,
    pub state: MirrorState,
    pub bytes: u64,
    pub failures: u32,
}

#[derive(Clone, Debug, Serialize)]
pub struct MirrorView {
    pub url: String,
    pub state: String,
    pub bytes: u64,
    pub failures: u32,
}

impl Slot {
    pub fn in_use(&self) -> bool {
        matches!(self.state, MirrorState::InUse)
    }

    pub fn view(&self) -> MirrorView {
        MirrorView {
            url: self.url.clone(),
            state: self.state.label(),
            bytes: self.bytes,
            failures: self.failures,
        }
    }
}

/// Only safe non-credential headers may be forwarded to mirrors.
/// `Cookie`, `Authorization`, `Referer`, `Origin`, and all custom headers stay
/// strictly on the download's primary origin.
pub fn mirror_headers(own: &[(String, String)]) -> Vec<(String, String)> {
    own.iter()
        .filter(|(k, _)| {
            k.eq_ignore_ascii_case("user-agent") || k.eq_ignore_ascii_case("accept-language")
        })
        .cloned()
        .collect()
}

/// Build deduplicated http(s) mirror slots excluding `own_url`.
pub fn slots(mirrors: &[String], own_url: &str, own_headers: &[(String, String)]) -> Vec<Slot> {
    let hdrs = mirror_headers(own_headers);
    let mut out: Vec<Slot> = Vec::new();
    for raw in mirrors {
        let u = raw.trim();
        let lower = u.to_ascii_lowercase();
        if !(lower.starts_with("http://") || lower.starts_with("https://")) {
            continue;
        }
        if u == own_url || out.iter().any(|s| s.url == u) {
            continue;
        }
        out.push(Slot {
            url: u.to_string(),
            headers: hdrs.clone(),
            state: MirrorState::Waiting,
            bytes: 0,
            failures: 0,
        });
    }
    out
}

/// Sample byte ranges `[start, end)` compared against the primary: start,
/// middle, and end (16 KiB each), or the whole file if `<= 48 KiB`.
pub fn sample_ranges(size: u64) -> Vec<(u64, u64)> {
    if size == 0 {
        return Vec::new();
    }
    if size <= 3 * SAMPLE {
        return vec![(0, size)];
    }
    let mid = (size / 2) / SAMPLE * SAMPLE;
    vec![(0, SAMPLE), (mid, mid + SAMPLE), (size - SAMPLE, size)]
}

/// Determine whether a mirror error should immediately drop the mirror instead
/// of incrementing the retry counter.
pub fn drops_at_once(status: Option<u16>, message: &str) -> Option<MirrorProblem> {
    if let Some(code) = status {
        if (400..=499).contains(&code) && code != 429 {
            return Some(MirrorProblem::Failed(format!("HTTP {code}")));
        }
    }
    let low = message.to_ascii_lowercase();
    if low.contains("not the same file") || low.contains("invalid content-range") || low.contains("changed") {
        return Some(MirrorProblem::NotTheFile);
    }
    if low.contains("ignored range") || low.contains("no range") {
        return Some(MirrorProblem::NoRanges);
    }
    if low.contains("html instead of") || low.contains("tls") || low.contains("certificate") {
        return Some(MirrorProblem::Failed(message.to_string()));
    }
    None
}

/// Worker 0 always fetches from the primary (`None`); other workers round-robin
/// across the primary and all `InUse` mirrors.
pub fn source_for(worker_id: u32, in_use_indices: &[usize]) -> Option<usize> {
    if worker_id == 0 || in_use_indices.is_empty() {
        return None;
    }
    match (worker_id as usize) % (in_use_indices.len() + 1) {
        0 => None,
        k => Some(in_use_indices[k - 1]),
    }
}

/// Record a failed part attempt on a mirror slot; drops when fatal or `TRIES` hit.
pub fn record_failure(slot: &mut Slot, status: Option<u16>, message: &str) {
    if let Some(problem) = drops_at_once(status, message) {
        slot.state = MirrorState::Dropped(problem);
        return;
    }
    slot.failures = slot.failures.saturating_add(1);
    if slot.failures >= TRIES {
        slot.state = MirrorState::Dropped(MirrorProblem::Failed(message.to_string()));
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn mirror_headers_strips_all_credentials() {
        let own = vec![
            ("Cookie".into(), "sid=secret".into()),
            ("Authorization".into(), "Bearer tok".into()),
            ("Referer".into(), "https://origin.test/page".into()),
            ("Origin".into(), "https://origin.test".into()),
            ("X-Custom".into(), "1".into()),
            ("User-Agent".into(), "Dextop/1".into()),
            ("Accept-Language".into(), "en-US".into()),
        ];
        let m = mirror_headers(&own);
        assert_eq!(m.len(), 2);
        assert!(m.iter().any(|(k, v)| k == "User-Agent" && v == "Dextop/1"));
        assert!(m.iter().any(|(k, v)| k == "Accept-Language" && v == "en-US"));
    }

    #[test]
    fn sample_ranges_small_and_large() {
        assert_eq!(sample_ranges(0), vec![]);
        assert_eq!(sample_ranges(100), vec![(0, 100)]);
        assert_eq!(sample_ranges(3 * SAMPLE), vec![(0, 3 * SAMPLE)]);
        let big = 1024 * 1024;
        let r = sample_ranges(big);
        assert_eq!(r.len(), 3);
        assert_eq!(r[0], (0, SAMPLE));
        assert_eq!(r[2], (big - SAMPLE, big));
        assert!(r[0].1 <= r[1].0 && r[1].1 <= r[2].0);
    }

    #[test]
    fn drops_after_tries_or_immediately_on_404_and_mismatch() {
        let mut s = slots(
            &["https://m1.test/f".into(), "https://m1.test/f".into(), "ftp://bad".into()],
            "https://primary.test/f",
            &[],
        );
        assert_eq!(s.len(), 1);
        record_failure(&mut s[0], Some(503), "HTTP 503");
        assert!(!matches!(s[0].state, MirrorState::Dropped(_)));
        record_failure(&mut s[0], Some(503), "HTTP 503");
        assert!(!matches!(s[0].state, MirrorState::Dropped(_)));
        record_failure(&mut s[0], Some(503), "HTTP 503");
        assert!(matches!(s[0].state, MirrorState::Dropped(_)));

        let mut s2 = slots(&["https://m2.test/f".into()], "https://primary.test/f", &[]);
        record_failure(&mut s2[0], Some(404), "HTTP 404");
        assert!(matches!(s2[0].state, MirrorState::Dropped(MirrorProblem::Failed(_))));
        assert_eq!(source_for(0, &[0, 1]), None);
        assert_eq!(source_for(1, &[0, 1]), Some(0));
        assert_eq!(source_for(2, &[0, 1]), Some(1));
        assert_eq!(source_for(3, &[0, 1]), None);
    }
}
