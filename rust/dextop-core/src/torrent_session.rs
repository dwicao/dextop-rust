//! Torrent session core owned by Rust (moved from TorrentSession.kt +
//! PeerConnection.kt + TorrentStorage.kt).
//!
//! One session per infohash: tracker announce loop (UDP/HTTP), outbound
//! peer threads (handshake, block assembly, BEP9 metadata fetch, piece
//! upload serving), positional piece storage under the app-private data
//! root, resume-bitfield restore/persist, and snapshot polling for the
//! Kotlin TorrentManager adapter (which keeps UI, persistence of the
//! session list, and completion finalization into public Downloads).

use crate::torrent::{
    build_http_announce_query, build_peer_handshake, build_udp_announce_request,
    build_udp_connect_request, effective_wanted_indices, extended_handshake_frame,
    extended_message_frame, frame_peer_message, have_message, keep_alive_frame,
    metainfo_from_info_dict, parse_http_announce_response, parse_peer_handshake,
    parse_udp_announce_response, parse_udp_connect_response, verify_piece_single,
    wanted_pieces_for_files, AnnounceResult, BencodeValue, PiecePicker, TorrentMetainfo,
    EVENT_COMPLETED, EVENT_NONE, EVENT_STARTED, MAX_PIECES,
};
use rustc_hash::FxHashMap;
use std::collections::{HashMap, HashSet, VecDeque};
use std::io::{Read, Write};
use std::net::{TcpStream, ToSocketAddrs};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, AtomicI64, AtomicU64, AtomicUsize, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

pub const LISTEN_PORT: u16 = 6881;
const MAX_PEERS: usize = 50;
const MAX_DIALING: usize = 16;
const MAX_OPEN_FILES: usize = 24;
const MAX_TRACKER_BODY_BYTES: usize = 2 * 1024 * 1024;
const DEFAULT_ANNOUNCE_INTERVAL_SEC: i64 = 1800;
const UPLOAD_LIMIT_BPS: i64 = 512 * 1024;
const MAX_METADATA_BYTES: i64 = 10 * 1024 * 1024;
const BLOCK_SIZE: usize = 16 * 1024;
const MAX_REQUEST_LENGTH: usize = 128 * 1024;
const MAX_MESSAGE_SIZE: usize = 2 * 1024 * 1024;
const METADATA_PIECE_SIZE: usize = 16 * 1024;
const MAX_OUTSTANDING_REQUESTS: usize = 32;
const CONNECT_TIMEOUT: Duration = Duration::from_secs(10);
const WRITE_TIMEOUT: Duration = Duration::from_secs(10);
/// Disconnect a peer that has sent nothing (not even a keepalive) for
/// this long; a merely slow peer keeps resetting its own clock.
const PEER_IDLE_TIMEOUT: Duration = Duration::from_secs(180);
/// No piece block arrives within this window while requests are
/// outstanding: reset the unfulfilled blocks for another try and
/// count a stall (disconnect once the stall budget is spent).
const BLOCK_REQUEST_TIMEOUT: Duration = Duration::from_secs(60);
const MAX_STALL_RESETS: usize = 2;
/// Metadata piece requests get the same treatment, shorter.
const METADATA_REQUEST_TIMEOUT: Duration = Duration::from_secs(30);
/// fsync of touched files is throttled to this cadence (was: every
/// piece, every handle). The resume path re-verifies pieces on disk,
/// so a crash inside the window loses at most the un-synced tail,
/// never marks corrupt data complete.
const SYNC_INTERVAL: Duration = Duration::from_secs(5);
/// Full bitfield rewrite+rename is throttled to this cadence and
/// always forced on pause/complete/dispose.
const BITFIELD_PERSIST_INTERVAL: Duration = Duration::from_secs(10);
const MAX_KNOWN_ENDPOINTS: usize = 512;
const ENDPOINT_MAX_FAILURES: usize = 20;
/// Total bytes held in per-peer piece assembly buffers. Each peer
/// allocates a full piece before hash verification, so without a
/// budget 50 peers × a multi-MB piece length could exhaust memory;
/// peers simply pick their next piece once the budget frees up.
const ASSEMBLY_BUDGET_BYTES: u64 = 32 * 1024 * 1024;
const READ_POLL_TIMEOUT: Duration = Duration::from_secs(2);
const KEEP_ALIVE_INTERVAL: Duration = Duration::from_secs(90);

const MSG_CHOKE: u8 = 0;
const MSG_UNCHOKE: u8 = 1;
const MSG_INTERESTED: u8 = 2;
const MSG_HAVE: u8 = 4;
const MSG_BITFIELD: u8 = 5;
const MSG_REQUEST: u8 = 6;
const MSG_PIECE: u8 = 7;
const MSG_EXTENDED: u8 = 20;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum SessionState {
    FetchingMetadata,
    AwaitingFiles,
    Downloading,
    Seeding,
    Paused,
    Completed,
    Error,
}

impl SessionState {
    pub fn name(&self) -> &'static str {
        match self {
            SessionState::FetchingMetadata => "FETCHING_METADATA",
            SessionState::AwaitingFiles => "AWAITING_FILES",
            SessionState::Downloading => "DOWNLOADING",
            SessionState::Seeding => "SEEDING",
            SessionState::Paused => "PAUSED",
            SessionState::Completed => "COMPLETED",
            SessionState::Error => "ERROR",
        }
    }
}

/// True when at least `window` has elapsed since `last` — the shared
/// gate for throttled fsync and throttled bitfield persistence.
fn throttle_elapsed(last: &Instant, window: Duration) -> bool {
    last.elapsed() >= window
}

/// Bounded pool of assembly bytes across all peers of a session.
struct AssemblyBudget {
    limit: u64,
    used: AtomicU64,
}

impl AssemblyBudget {
    fn new(limit: u64) -> Self {
        AssemblyBudget {
            limit,
            used: AtomicU64::new(0),
        }
    }

    fn try_reserve(&self, n: u64) -> bool {
        let mut cur = self.used.load(Ordering::SeqCst);
        loop {
            // A single piece larger than the whole budget may still
            // assemble alone; it just cannot run concurrently.
            if cur + n > self.limit && cur > 0 {
                return false;
            }
            match self.used.compare_exchange_weak(
                cur,
                cur + n,
                Ordering::SeqCst,
                Ordering::SeqCst,
            ) {
                Ok(_) => return true,
                Err(actual) => cur = actual,
            }
        }
    }

    fn release(&self, n: u64) {
        if n == 0 {
            return;
        }
        let mut cur = self.used.load(Ordering::SeqCst);
        loop {
            let next = cur.saturating_sub(n);
            match self.used.compare_exchange_weak(
                cur,
                next,
                Ordering::SeqCst,
                Ordering::SeqCst,
            ) {
                Ok(_) => return,
                Err(actual) => cur = actual,
            }
        }
    }

    #[cfg(test)]
    fn used(&self) -> u64 {
        self.used.load(Ordering::SeqCst)
    }
}

// --- rate limiter (port of the Kotlin token scheduler) ---------------------

struct RateLimiter {
    bps: AtomicI64,
    next_free_nanos: Mutex<i128>,
    origin: Instant,
}

impl RateLimiter {
    fn new(bps: i64) -> Self {
        RateLimiter {
            bps: AtomicI64::new(bps),
            next_free_nanos: Mutex::new(0),
            origin: Instant::now(),
        }
    }
    fn acquire(&self, byte_count: usize) {
        let rate = self.bps.load(Ordering::SeqCst);
        if rate <= 0 || byte_count == 0 {
            return;
        }
        let wait: Duration = {
            let mut next = self.next_free_nanos.lock().unwrap();
            let now = self.origin.elapsed().as_nanos() as i128;
            let start = now.max(*next);
            let duration = (byte_count as i128 * 1_000_000_000i128) / rate as i128;
            *next = start + duration;
            if *next < now - 1_000_000_000i128 {
                *next = now;
            }
            let wait_ns = (start - now).max(0) as u64;
            Duration::from_nanos(wait_ns)
        };
        if wait > Duration::ZERO {
            std::thread::sleep(wait);
        }
    }
}

// --- positional piece storage (port of TorrentStorage) ---------------------

struct HandleCache {
    map: FxHashMap<usize, Arc<std::fs::File>>,
    order: VecDeque<usize>,
}

impl HandleCache {
    fn new() -> Self {
        Self {
            map: FxHashMap::default(),
            order: VecDeque::new(),
        }
    }
    fn get_arc(&mut self, index: usize) -> Option<Arc<std::fs::File>> {
        let cloned = Arc::clone(self.map.get(&index)?);
        if let Some(pos) = self.order.iter().position(|&k| k == index) {
            self.order.remove(pos);
        }
        self.order.push_back(index);
        Some(cloned)
    }
    fn insert(&mut self, index: usize, file: Arc<std::fs::File>) {
        if let Some(pos) = self.order.iter().position(|&k| k == index) {
            self.order.remove(pos);
        }
        while self.map.len() >= MAX_OPEN_FILES {
            if let Some(evict) = self.order.pop_front() {
                self.map.remove(&evict);
            } else {
                break;
            }
        }
        self.map.insert(index, file);
        self.order.push_back(index);
    }
    fn remove(&mut self, index: usize) {
        self.map.remove(&index);
        if let Some(pos) = self.order.iter().position(|&k| k == index) {
            self.order.remove(pos);
        }
    }
    fn clear(&mut self) {
        self.map.clear();
        self.map.shrink_to_fit();
        self.order.clear();
        self.order.shrink_to_fit();
    }
}

pub struct FileStorage {
    torrent_dir: PathBuf,
    // Shared with the session: cloning the whole metainfo (all piece
    // hashes) per piece/request was pure allocation churn.
    metainfo: Arc<TorrentMetainfo>,
    handles: Mutex<HandleCache>,
    last_sync: Mutex<Instant>,
}

impl FileStorage {
    pub fn new(root_dir: &Path, metainfo: Arc<TorrentMetainfo>) -> Self {
        let torrent_dir = root_dir.join(&metainfo.name);
        let _ = std::fs::create_dir_all(&torrent_dir);
        FileStorage {
            torrent_dir,
            metainfo,
            handles: Mutex::new(HandleCache::new()),
            last_sync: Mutex::new(Instant::now()),
        }
    }

    pub fn torrent_dir(&self) -> &Path {
        &self.torrent_dir
    }

    fn file_for_index(&self, index: usize) -> PathBuf {
        let mut p = self.torrent_dir.clone();
        for seg in &self.metainfo.files[index].path {
            p.push(seg);
        }
        p
    }

    pub fn ensure_files(&self) {
        for (index, entry) in self.metainfo.files.iter().enumerate() {
            let file = self.file_for_index(index);
            if let Some(parent) = file.parent() {
                let _ = std::fs::create_dir_all(parent);
            }
            if let Ok(f) = std::fs::OpenOptions::new()
                .read(true)
                .write(true)
                .create(true)
                .open(&file)
            {
                let current_len = f.metadata().map(|m| m.len()).unwrap_or(0);
                if entry.length > 0 && current_len < entry.length as u64 {
                    let _ = f.set_len(entry.length as u64);
                }
                // Drop handle immediately instead of keeping hundreds/thousands of FDs open.
            }
        }
    }

    fn handle_for(&self, index: usize) -> Option<Arc<std::fs::File>> {
        {
            let mut cache = self.handles.lock().unwrap();
            if let Some(arc) = cache.get_arc(index) {
                return Some(arc);
            }
        }
        let file = self.file_for_index(index);
        if let Some(parent) = file.parent() {
            let _ = std::fs::create_dir_all(parent);
        }
        let f = std::fs::OpenOptions::new()
            .read(true)
            .write(true)
            .create(true)
            .open(&file)
            .ok()?;
        let arc = Arc::new(f);
        self.handles.lock().unwrap().insert(index, Arc::clone(&arc));
        Some(arc)
    }

    pub fn write_piece(&self, piece_index: i64, data: &[u8]) -> Result<(), String> {
        use std::os::unix::fs::FileExt;
        let piece_start = piece_index * self.metainfo.piece_length;
        let piece_end = piece_start + data.len() as i64;
        let expected = self.metainfo.piece_byte_count(piece_index);
        if data.len() as i64 != expected {
            return Err(format!(
                "Piece {piece_index} size mismatch: {} != {expected}",
                data.len()
            ));
        }
        let first_idx = self
            .metainfo
            .files
            .partition_point(|e| e.offset + e.length <= piece_start);
        let mut written: i64 = 0;
        let mut touched: Vec<Arc<std::fs::File>> = Vec::with_capacity(2);
        for (rel, entry) in self.metainfo.files[first_idx..].iter().enumerate() {
            let index = first_idx + rel;
            let file_start = entry.offset;
            if file_start >= piece_end {
                break;
            }
            let file_end = entry.offset + entry.length;
            let overlap_start = piece_start.max(file_start);
            let overlap_end = piece_end.min(file_end);
            if overlap_end <= overlap_start {
                continue;
            }
            let src_offset = (overlap_start - piece_start) as usize;
            let length = (overlap_end - overlap_start) as usize;
            let handle = self
                .handle_for(index)
                .ok_or_else(|| format!("cannot open file {index}"))?;
            let mut slice = &data[src_offset..src_offset + length];
            let mut pos = (overlap_start - file_start) as u64;
            while !slice.is_empty() {
                let w = handle
                    .write_at(slice, pos)
                    .map_err(|e| format!("write failed: {e}"))?;
                if w == 0 {
                    return Err("write returned 0 bytes".to_string());
                }
                pos += w as u64;
                slice = &slice[w..];
            }
            written += length as i64;
            touched.push(handle);
        }
        if written != data.len() as i64 {
            return Err(format!("Piece write covered {written} bytes"));
        }
        let due = {
            let mut last = self.last_sync.lock().unwrap();
            if throttle_elapsed(&last, SYNC_INTERVAL) {
                *last = Instant::now();
                true
            } else {
                false
            }
        };
        if due {
            for h in touched {
                let _ = h.sync_data();
            }
        }
        Ok(())
    }

    pub fn read_range(&self, offset: i64, length: usize) -> Result<Vec<u8>, String> {
        use std::os::unix::fs::FileExt;
        let range_end = offset + length as i64;
        let first_idx = self
            .metainfo
            .files
            .partition_point(|e| e.offset + e.length <= offset);
        let mut out = vec![0u8; length];
        let mut copied: usize = 0;
        for (rel, entry) in self.metainfo.files[first_idx..].iter().enumerate() {
            let index = first_idx + rel;
            if copied >= length {
                break;
            }
            let file_start = entry.offset;
            if file_start >= range_end {
                break;
            }
            let file_end = entry.offset + entry.length;
            let overlap_start = offset.max(file_start);
            let overlap_end = range_end.min(file_end);
            if overlap_end <= overlap_start {
                continue;
            }
            let mut file_pos = (overlap_start - file_start) as u64;
            let count = (overlap_end - overlap_start) as usize;
            let handle = self
                .handle_for(index)
                .ok_or_else(|| format!("cannot open file {index}"))?;
            let mut read_total = 0;
            while read_total < count {
                match handle.read_at(&mut out[copied + read_total..copied + count], file_pos) {
                    Ok(0) => break,
                    Ok(n) => {
                        read_total += n;
                        file_pos += n as u64;
                    }
                    Err(e) if e.kind() == std::io::ErrorKind::Interrupted => continue,
                    Err(e) => return Err(format!("read failed: {e}")),
                }
            }
            copied += read_total;
        }
        if copied < length {
            return Err(format!("Short read at torrent offset {offset} ({copied}/{length})"));
        }
        Ok(out)
    }

    pub fn read_piece(&self, piece_index: i64) -> Result<Vec<u8>, String> {
        let start = piece_index * self.metainfo.piece_length;
        self.read_range(start, self.metainfo.piece_byte_count(piece_index) as usize)
    }

    pub fn verify_piece_on_disk(&self, piece_index: i64) -> bool {
        if piece_index < 0 || piece_index as usize >= self.metainfo.piece_hashes.len() {
            return false;
        }
        match self.read_piece(piece_index) {
            Ok(data) => verify_piece_single(&self.metainfo.piece_hashes[piece_index as usize], &data),
            Err(_) => false,
        }
    }

    pub fn prune_unwanted(&self, wanted_files: &HashSet<i64>) {
        let mut cache = self.handles.lock().unwrap();
        for (index, _) in self.metainfo.files.iter().enumerate() {
            if !wanted_files.contains(&(index as i64)) {
                cache.remove(index);
                let _ = std::fs::remove_file(self.file_for_index(index));
            }
        }
        drop(cache);
        self.prune_empty_dirs(&self.torrent_dir.clone());
    }

    fn prune_empty_dirs(&self, dir: &Path) {
        let entries = match std::fs::read_dir(dir) {
            Ok(e) => e,
            Err(_) => return,
        };
        for entry in entries.flatten() {
            if entry.file_type().is_ok_and(|ft| ft.is_dir()) {
                self.prune_empty_dirs(&entry.path());
            }
        }
        if dir != self.torrent_dir {
            let _ = std::fs::remove_dir(dir);
        }
    }

    pub fn close(&self) {
        self.handles.lock().unwrap().clear();
    }
}

// --- session core -----------------------------------------------------------

struct MetadataState {
    pieces: HashMap<i64, Vec<u8>>,
    total_size: Option<i64>,
    rejected_sizes: HashSet<i64>,
}

struct SpeedSample {
    at: Option<Instant>,
    downloaded: i64,
    uploaded: i64,
    down_speed: i64,
    up_speed: i64,
}

#[inline]
fn bit_get_peer(bits: &[u8], piece: usize) -> bool {
    bits.get(piece / 8)
        .is_some_and(|&b| (b & (0x80u8 >> (piece % 8))) != 0)
}

#[inline]
fn bit_set_peer(bits: &mut Vec<u8>, piece: usize, max_pieces: usize) {
    if piece >= max_pieces {
        return;
    }
    let byte_idx = piece / 8;
    if byte_idx >= bits.len() {
        bits.resize(byte_idx + 1, 0);
    }
    bits[byte_idx] |= 0x80u8 >> (piece % 8);
}

pub struct PeerConn {
    pub key: String,
    pub have: Mutex<Vec<u8>>,
    pub uploaded: AtomicI64,
    pub downloaded: AtomicI64,
    pub closed: AtomicBool,
    pub write_sock: Mutex<Option<TcpStream>>,
    pub last_sent_at: Mutex<Instant>,
    pub remote_peer_id_text: Mutex<String>,
}

impl PeerConn {
    fn new(key: String, write_sock: TcpStream) -> Self {
        PeerConn {
            key,
            have: Mutex::new(Vec::new()),
            uploaded: AtomicI64::new(0),
            downloaded: AtomicI64::new(0),
            closed: AtomicBool::new(false),
            write_sock: Mutex::new(Some(write_sock)),
            last_sent_at: Mutex::new(Instant::now()),
            remote_peer_id_text: Mutex::new(String::new()),
        }
    }

    fn send_frame(&self, frame: &[u8]) -> bool {
        let mut guard = match self.write_sock.lock() {
            Ok(g) => g,
            Err(_) => return false,
        };
        if let Some(sock) = guard.as_mut() {
            if sock.write_all(frame).is_err() {
                return false;
            }
            let _ = sock.flush();
            *self.last_sent_at.lock().unwrap() = Instant::now();
            true
        } else {
            false
        }
    }

    fn send_have(&self, piece: i64) {
        if self.closed.load(Ordering::SeqCst) {
            return;
        }
        let frame = have_message(piece as i32);
        let _ = self.send_frame(&frame);
    }

    fn close(&self) {
        self.closed.store(true, Ordering::SeqCst);
        if let Ok(mut g) = self.write_sock.lock() {
            if let Some(sock) = g.take() {
                let _ = sock.shutdown(std::net::Shutdown::Both);
            }
        }
    }
}

pub struct SessionInner {
    pub id: String,
    info_hash: Vec<u8>,
    peer_id: Vec<u8>,
    root_dir: PathBuf,
    listen_port: u16,
    magnet_display_name: Option<String>,
    trackers_override: Vec<String>,

    pub state: Mutex<SessionState>,
    pub error_message: Mutex<String>,
    pub metainfo: Mutex<Option<Arc<TorrentMetainfo>>>,
    pub storage: Mutex<Option<Arc<FileStorage>>>,
    pub picker: Mutex<Option<Arc<PiecePicker>>>,
    pub wanted_files: Mutex<HashSet<i64>>,
    /// Cached sum of wanted file lengths. Refreshed whenever the metainfo
    /// or wanted set changes, so the 500ms snapshot poll never re-iterates
    /// the file list just to build a status payload.
    total_selected: AtomicI64,
    pub files_confirmed: AtomicBool,
    pub seed_after_complete: AtomicBool,

    generation: AtomicU64,
    disposed: AtomicBool,
    dialing: AtomicUsize,
    downloaded_confirmed: AtomicI64,
    uploaded_total: AtomicI64,
    peers: Mutex<HashMap<String, Arc<PeerConn>>>,
    connecting: Mutex<FxHashMap<String, u64>>,
    known_endpoints: Mutex<HashMap<String, (String, u16)>>,
    metadata: Mutex<MetadataState>,
    download_limiter: RateLimiter,
    upload_limiter: RateLimiter,
    speed: Mutex<SpeedSample>,
    completed_event_announced: AtomicBool,
    completion_events: AtomicU64,
    metadata_ready_events: AtomicU64,
    last_tracker_error: Mutex<String>,
    last_bitfield_persist: Mutex<Instant>,
    assembly: AssemblyBudget,
}

static SESSIONS: Mutex<Option<HashMap<String, Arc<SessionInner>>>> = Mutex::new(None);

fn with_sessions<R>(f: impl FnOnce(&mut HashMap<String, Arc<SessionInner>>) -> R) -> R {
    let mut g = SESSIONS.lock().unwrap();
    if g.is_none() {
        *g = Some(HashMap::new());
    }
    f(g.as_mut().unwrap())
}

pub fn get_session(id: &str) -> Option<Arc<SessionInner>> {
    with_sessions(|m| m.get(id).cloned())
}

fn hex_decode_local(s: &str) -> Option<Vec<u8>> {
    let clean = s.trim();
    if clean.len() % 2 != 0 {
        return None;
    }
    let b = clean.as_bytes();
    let mut out = Vec::with_capacity(b.len() / 2);
    for i in (0..b.len()).step_by(2) {
        out.push(u8::from_str_radix(std::str::from_utf8(&b[i..i + 2]).ok()?, 16).ok()?);
    }
    Some(out)
}

fn generate_peer_id() -> Vec<u8> {
    static COUNTER: AtomicU64 = AtomicU64::new(0);
    let seed = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_nanos() as u64)
        .unwrap_or(0)
        ^ (COUNTER.fetch_add(1, Ordering::SeqCst).wrapping_mul(0x9E3779B97F4A7C15));
    let mut state = seed | 1;
    let charset: &[u8] = b"0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ";
    let mut id = b"-DX0001-".to_vec();
    for _ in 0..12 {
        // xorshift64*
        state ^= state >> 12;
        state ^= state << 25;
        state ^= state >> 27;
        let v = state.wrapping_mul(0x2545F4914F6CDD1D);
        id.push(charset[(v >> 59) as usize % 36]);
    }
    id
}

/// Flat snapshot of session status shared by the JSON and packed encoders,
/// so the two representations can never drift apart field-by-field.
pub struct SnapshotData {
    pub state: &'static str,
    pub name: String,
    pub total_selected: i64,
    pub downloaded: i64,
    pub uploaded: i64,
    pub down_speed: i64,
    pub up_speed: i64,
    pub peer_count: i64,
    pub files_confirmed: bool,
    pub wanted_files: Vec<i64>,
    pub error_message: String,
    pub metainfo_ready: bool,
    pub completion_events: u64,
    pub metadata_ready_events: u64,
}

pub struct CreateArgs {
    pub info_hash_hex: String,
    pub peer_id_hex: Option<String>,
    pub root_dir: String,
    pub listen_port: u16,
    pub magnet_display_name: Option<String>,
    pub trackers: Vec<String>,
    pub wanted_files: Vec<i64>,
    pub files_confirmed: bool,
    pub seed_after_complete: bool,
    pub metainfo_bytes: Option<Vec<u8>>,
}

pub fn create_session(args: CreateArgs) -> Result<String, String> {
    let info_hash = hex_decode_local(&args.info_hash_hex)
        .ok_or_else(|| "bad infoHashHex".to_string())?;
    if info_hash.len() != 20 {
        return Err("Invalid infohash length".to_string());
    }
    let peer_id = match &args.peer_id_hex {
        Some(hex) => hex_decode_local(hex).ok_or_else(|| "bad peerIdHex".to_string())?,
        None => generate_peer_id(),
    };
    if peer_id.len() != 20 {
        return Err("Invalid peer id length".to_string());
    }
    let metainfo = match &args.metainfo_bytes {
        Some(bytes) => {
            let m = crate::torrent::parse_metainfo(bytes)?;
            if m.info_hash != info_hash {
                return Err("Metainfo infohash mismatch".to_string());
            }
            Some(Arc::new(m))
        }
        None => None,
    };
    let total_selected = match &metainfo {
        Some(m) => {
            let lengths: Vec<i64> = m.files.iter().map(|f| f.length).collect();
            crate::torrent::total_selected_bytes(&lengths, &args.wanted_files)
        }
        None => 0,
    };
    let id = args.info_hash_hex.to_lowercase();
    if let Some(old) = get_session(&id) {
        old.dispose();
    }
    let session = Arc::new(SessionInner {
        id,
        info_hash,
        peer_id,
        root_dir: PathBuf::from(&args.root_dir),
        listen_port: args.listen_port,
        magnet_display_name: args.magnet_display_name,
        trackers_override: args.trackers,
        state: Mutex::new(SessionState::Paused),
        error_message: Mutex::new(String::new()),
        metainfo: Mutex::new(metainfo),
        storage: Mutex::new(None),
        picker: Mutex::new(None),
        wanted_files: Mutex::new(args.wanted_files.iter().copied().collect()),
        total_selected: AtomicI64::new(total_selected),
        files_confirmed: AtomicBool::new(args.files_confirmed),
        seed_after_complete: AtomicBool::new(args.seed_after_complete),
        generation: AtomicU64::new(0),
        disposed: AtomicBool::new(false),
        dialing: AtomicUsize::new(0),
        downloaded_confirmed: AtomicI64::new(0),
        uploaded_total: AtomicI64::new(0),
        peers: Mutex::new(HashMap::new()),
        connecting: Mutex::new(FxHashMap::default()),
        known_endpoints: Mutex::new(HashMap::new()),
        metadata: Mutex::new(MetadataState {
            pieces: HashMap::new(),
            total_size: None,
            rejected_sizes: HashSet::new(),
        }),
        download_limiter: RateLimiter::new(0),
        upload_limiter: RateLimiter::new(UPLOAD_LIMIT_BPS),
        speed: Mutex::new(SpeedSample {
            at: None,
            downloaded: 0,
            uploaded: 0,
            down_speed: 0,
            up_speed: 0,
        }),
        completed_event_announced: AtomicBool::new(false),
        completion_events: AtomicU64::new(0),
        metadata_ready_events: AtomicU64::new(0),
        last_tracker_error: Mutex::new(String::new()),
        last_bitfield_persist: Mutex::new(Instant::now()),
        assembly: AssemblyBudget::new(ASSEMBLY_BUDGET_BYTES),
    });
    let _ = std::fs::create_dir_all(&session.root_dir);
    let holder = session.clone();
    with_sessions(|m| {
        m.insert(session.id.clone(), holder);
    });
    Ok(session.id.clone())
}

impl SessionInner {
    fn generation(&self) -> u64 {
        self.generation.load(Ordering::SeqCst)
    }
    fn bump_generation(&self) {
        self.generation.fetch_add(1, Ordering::SeqCst);
    }
    fn is_active_downloading(&self) -> bool {
        crate::torrent::is_active_downloading_state(&self.state.lock().unwrap().name())
    }
    fn is_generation_active(&self, gen: u64) -> bool {
        gen == self.generation() && !self.disposed.load(Ordering::SeqCst) && self.is_active_downloading()
    }
    fn set_state(&self, s: SessionState) {
        *self.state.lock().unwrap() = s;
    }
    fn set_error(&self, msg: &str) {
        *self.error_message.lock().unwrap() = msg.to_string();
    }

    pub fn trackers(&self) -> Vec<String> {
        if let Some(meta) = self.metainfo.lock().unwrap().as_ref() {
            let t = meta.trackers();
            if !t.is_empty() {
                return t;
            }
        }
        self.trackers_override.clone()
    }

    fn effective_wanted(&self, meta: &TorrentMetainfo) -> HashSet<i64> {
        let wanted: Vec<i64> = self.wanted_files.lock().unwrap().iter().copied().collect();
        effective_wanted_indices(meta.files.len(), &wanted)
            .into_iter()
            .collect()
    }

    fn ensure_storage_and_picker(&self) {
        let meta = match self.metainfo.lock().unwrap().clone() {
            Some(m) => m,
            None => return,
        };
        {
            let mut storage_guard = self.storage.lock().unwrap();
            if storage_guard.is_none() {
                let storage = Arc::new(FileStorage::new(&self.root_dir, meta.clone()));
                storage.ensure_files();
                *storage_guard = Some(storage);
            }
        }
        let wanted_set = self.effective_wanted(&meta);
        let wanted_pieces = wanted_pieces_for_files(
            &meta,
            &wanted_set.iter().map(|&i| i as usize).collect(),
        );
        let mut picker_guard = self.picker.lock().unwrap();
        if picker_guard.is_none() {
            let picker = match PiecePicker::new(meta.piece_count(), wanted_pieces) {
                Ok(p) => Arc::new(p),
                Err(_) => return,
            };
            *picker_guard = Some(picker.clone());
            drop(picker_guard);
            self.restore_resume_bitfield(&meta);
            let picker = self.picker.lock().unwrap().clone().unwrap();
            self.downloaded_confirmed
                .store(self.confirmed_bytes(&meta, &picker), Ordering::SeqCst);
        } else {
            let picker = picker_guard.as_ref().unwrap().clone();
            let _ = picker.set_wanted_pieces(wanted_pieces);
        }
    }

    fn confirmed_bytes(&self, meta: &TorrentMetainfo, picker: &PiecePicker) -> i64 {
        picker.completed_wanted_bytes(meta)
    }

    fn bitfield_path(&self) -> PathBuf {
        self.root_dir.join("bitfield.bin")
    }

    fn restore_resume_bitfield(&self, meta: &TorrentMetainfo) {
        let path = self.bitfield_path();
        let max_len = meta.piece_count().div_ceil(8) as u64;
        if std::fs::metadata(&path).map(|m| m.len() > max_len + 64).unwrap_or(true) {
            return;
        }
        let bytes = match std::fs::read(&path) {
            Ok(b) => b,
            Err(_) => return,
        };
        let storage = match self.storage.lock().unwrap().clone() {
            Some(s) => s,
            None => return,
        };
        let picker = match self.picker.lock().unwrap().clone() {
            Some(p) => p,
            None => return,
        };
        for piece in 0..meta.piece_count() {
            let byte_pos = piece / 8;
            if byte_pos >= bytes.len() {
                break;
            }
            let marked = bytes[byte_pos] & (0x80u8 >> (piece % 8)) != 0;
            if marked && storage.verify_piece_on_disk(piece as i64) {
                picker.mark_completed(piece as i64);
            }
        }
    }

    fn persist_bitfield(&self, force: bool) {
        // Non-forced persists (per completed piece) are throttled:
        // rewriting the whole bitfield file + rename for every piece
        // was O(pieces^2) bytes of IO over a large torrent. Forced
        // persists (pause/complete/dispose) always go through.
        let mut last = self.last_bitfield_persist.lock().unwrap();
        if !force && !throttle_elapsed(&last, BITFIELD_PERSIST_INTERVAL) {
            return;
        }
        *last = Instant::now();
        let picker = match self.picker.lock().unwrap().clone() {
            Some(p) => p,
            None => return,
        };
        let (_piece_count, bytes) = picker.completed_bitset_snapshot();
        let target = self.bitfield_path();
        let tmp = self.root_dir.join(format!("bitfield.bin.{}.tmp", std::process::id()));
        let write_ok = std::fs::File::create(&tmp).and_then(|mut f| {
            f.write_all(&bytes)?;
            f.sync_data()
        });
        if write_ok.is_ok() && std::fs::rename(&tmp, &target).is_ok() {
            return;
        }
        let _ = std::fs::remove_file(&tmp);
    }

    fn close_all_peers(&self) {
        let conns: Vec<Arc<PeerConn>> = {
            let mut peers = self.peers.lock().unwrap();
            let v: Vec<_> = peers.values().cloned().collect();
            peers.clear();
            v
        };
        for c in conns {
            c.close();
        }
    }

    // --- lifecycle ---------------------------------------------------------

    pub fn start(self: &Arc<Self>) {
        if self.disposed.load(Ordering::SeqCst) {
            return;
        }
        {
            let state = *self.state.lock().unwrap();
            if matches!(
                state,
                SessionState::Downloading | SessionState::Seeding | SessionState::FetchingMetadata
            ) {
                return;
            }
            self.bump_generation();
        }
        let gen = self.generation();
        let meta_present = self.metainfo.lock().unwrap().is_some();
        if !meta_present {
            self.set_state(SessionState::FetchingMetadata);
            self.set_error("");
            self.start_loops(gen);
        } else if !self.files_confirmed.load(Ordering::SeqCst) {
            self.set_state(SessionState::AwaitingFiles);
            self.ensure_storage_and_picker();
        } else {
            self.ensure_storage_and_picker();
            let all_complete = self
                .picker
                .lock()
                .unwrap()
                .as_ref()
                .map(|p| p.all_wanted_complete())
                .unwrap_or(false);
            if all_complete {
                self.on_all_pieces_complete();
            } else {
                self.set_state(SessionState::Downloading);
                self.set_error("");
                self.start_loops(gen);
            }
        }
    }

    pub fn pause(&self) {
        let was_seeding = *self.state.lock().unwrap() == SessionState::Seeding;
        let all_complete = self
            .picker
            .lock()
            .unwrap()
            .as_ref()
            .map(|p| p.all_wanted_complete())
            .unwrap_or(false)
            && self.files_confirmed.load(Ordering::SeqCst);
        self.bump_generation();
        self.close_all_peers();
        self.persist_bitfield(true);
        let meta_present = self.metainfo.lock().unwrap().is_some();
        let new_state = if !meta_present {
            SessionState::Paused
        } else if !self.files_confirmed.load(Ordering::SeqCst) {
            SessionState::AwaitingFiles
        } else if all_complete {
            SessionState::Completed
        } else {
            SessionState::Paused
        };
        self.set_state(new_state);
        if was_seeding && new_state == SessionState::Completed {
            self.completion_events.fetch_add(1, Ordering::SeqCst);
        }
    }

    pub fn dispose(&self) {
        self.disposed.store(true, Ordering::SeqCst);
        self.bump_generation();
        self.close_all_peers();
        self.persist_bitfield(true);
        if let Some(storage) = self.storage.lock().unwrap().take() {
            storage.close();
        }
        {
            let mut md = self.metadata.lock().unwrap();
            md.pieces.clear();
            md.pieces.shrink_to_fit();
        }
        {
            let mut ep = self.known_endpoints.lock().unwrap();
            ep.clear();
            ep.shrink_to_fit();
        }
        self.connecting.lock().unwrap().clear();
        *self.metainfo.lock().unwrap() = None;
        *self.picker.lock().unwrap() = None;
        with_sessions(|m| {
            m.remove(&self.id);
            if m.is_empty() && m.capacity() > 8 {
                m.shrink_to_fit();
            }
        });
    }

    pub fn set_wanted_files(self: &Arc<Self>, files: HashSet<i64>, seed_after_complete: bool) {
        if self.disposed.load(Ordering::SeqCst) {
            return;
        }
        self.seed_after_complete.store(seed_after_complete, Ordering::SeqCst);
        let meta = match self.metainfo.lock().unwrap().clone() {
            Some(m) => m,
            None => return,
        };
        let filtered: HashSet<i64> = if files.is_empty() {
            HashSet::new()
        } else {
            files
                .into_iter()
                .filter(|&i| i >= 0 && (i as usize) < meta.files.len())
                .collect()
        };
        if !meta.files.is_empty() && filtered.is_empty() {
            return;
        }
        *self.wanted_files.lock().unwrap() = filtered;
        self.refresh_total_selected(&meta);
        self.files_confirmed.store(true, Ordering::SeqCst);
        self.metadata.lock().unwrap().pieces.clear();
        self.ensure_storage_and_picker();
        let picker = match self.picker.lock().unwrap().clone() {
            Some(p) => p,
            None => return,
        };
        let confirmed = self.confirmed_bytes(&meta, &picker);
        self.downloaded_confirmed.store(confirmed, Ordering::SeqCst);
        {
            let mut sample = self.speed.lock().unwrap();
            sample.at = Some(Instant::now());
            sample.downloaded = confirmed;
            sample.down_speed = 0;
        }
        if picker.all_wanted_complete() {
            self.on_all_pieces_complete();
        } else {
            let state = *self.state.lock().unwrap();
            if matches!(state, SessionState::AwaitingFiles | SessionState::Paused) {
                self.start();
                return;
            } else if matches!(state, SessionState::Seeding | SessionState::Completed) {
                self.bump_generation();
                self.set_state(SessionState::Downloading);
                let gen = self.generation();
                self.start_loops(gen);
            }
        }
    }

    pub fn add_peer_endpoint(self: &Arc<Self>, host: String, port: u16) {
        let key = format!("{host}:{port}");
        {
            let mut known = self.known_endpoints.lock().unwrap();
            if !known.contains_key(&key) {
                if known.len() >= MAX_KNOWN_ENDPOINTS {
                    return;
                }
                known.insert(key.clone(), (host.clone(), port));
            }
        }
        if !self.is_active_downloading() {
            return;
        }
        let gen = self.generation();
        self.launch_connect_task(gen, key, host, port);
    }

    fn start_loops(self: &Arc<Self>, gen: u64) {
        let me = self.clone();
        std::thread::Builder::new()
            .name("dextop-torrent-tracker".to_string())
            .spawn(move || me.tracker_loop(gen))
            .ok();
        let endpoints: Vec<(String, String, u16)> = self
            .known_endpoints
            .lock()
            .unwrap()
            .iter()
            .map(|(k, (h, p))| (k.clone(), h.clone(), *p))
            .collect();
        for (key, host, port) in endpoints {
            self.launch_connect_task(gen, key, host, port);
        }
    }

    fn sleep_interruptibly(&self, ms: u64, gen: u64) {
        let mut remaining = ms;
        while remaining > 0 && self.is_generation_active(gen) {
            let chunk = remaining.min(1_000);
            std::thread::sleep(Duration::from_millis(chunk));
            remaining -= chunk;
        }
    }

    fn tracker_loop(self: &Arc<Self>, gen: u64) {
        let mut announce_interval_sec: i64 = DEFAULT_ANNOUNCE_INTERVAL_SEC;
        let mut first_announce = true;
        while self.is_generation_active(gen) {
            let trackers = self.trackers();
            if trackers.is_empty() {
                *self.last_tracker_error.lock().unwrap() =
                    "No trackers available for this torrent".to_string();
                self.sleep_interruptibly(30_000, gen);
                continue;
            }
            let meta = self.metainfo.lock().unwrap().clone();
            let wanted_total: i64 = match &meta {
                Some(m) => self
                    .effective_wanted(m)
                    .iter()
                    .filter_map(|&i| {
                        usize::try_from(i)
                            .ok()
                            .and_then(|idx| m.files.get(idx))
                            .map(|f| f.length)
                    })
                    .sum(),
                None => 0,
            };
            let downloaded = self.downloaded_confirmed.load(Ordering::SeqCst);
            let left = (wanted_total - downloaded).max(0);
            let state = *self.state.lock().unwrap();
            let event: i64 = if self.completed_event_announced.load(Ordering::SeqCst) {
                EVENT_NONE
            } else if first_announce && state == SessionState::FetchingMetadata {
                EVENT_STARTED
            } else if first_announce {
                EVENT_STARTED
            } else if state == SessionState::Seeding {
                EVENT_COMPLETED
            } else {
                EVENT_NONE
            };
            let mut any_success = false;
            let mut min_interval: i64 = i64::MAX;
            // Rotate the starting tracker per cycle: a dead tracker
            // listed first otherwise delays every discovery round by
            // its full timeout stack before peers are even attempted.
            let rotate_by = if trackers.is_empty() {
                0
            } else {
                (std::time::SystemTime::now()
                    .duration_since(std::time::UNIX_EPOCH)
                    .map(|d| d.as_secs() as usize)
                    .unwrap_or(0))
                    % trackers.len()
            };
            for tracker_url in trackers.iter().cycle().skip(rotate_by).take(trackers.len()) {
                if !self.is_generation_active(gen) {
                    break;
                }
                match tracker_announce(
                    tracker_url,
                    &self.info_hash,
                    &self.peer_id,
                    self.listen_port,
                    self.uploaded_total.load(Ordering::SeqCst),
                    downloaded,
                    if meta.is_none() { 0 } else { left },
                    event,
                ) {
                    Ok(result) => {
                        any_success = true;
                        if result.interval_sec < min_interval {
                            min_interval = result.interval_sec;
                        }
                        for (ip, port) in result.peers {
                            self.add_peer_endpoint(ip, port);
                        }
                    }
                    Err(msg) => {
                        *self.last_tracker_error.lock().unwrap() =
                            format!("{}: {}", tracker_host(tracker_url), truncate80(&msg));
                    }
                }
            }
            if event == EVENT_COMPLETED && any_success {
                self.completed_event_announced.store(true, Ordering::SeqCst);
            }
            first_announce = false;
            if any_success {
                *self.last_tracker_error.lock().unwrap() = String::new();
                if min_interval != i64::MAX {
                    announce_interval_sec = min_interval;
                }
            }
            let sleep_ms = if any_success {
                (announce_interval_sec * 1000).clamp(30_000, 3_600_000) as u64
            } else {
                30_000
            };
            self.sleep_interruptibly(sleep_ms, gen);
        }
    }

    fn launch_connect_task(self: &Arc<Self>, gen: u64, key: String, host: String, port: u16) {
        {
            let peers = self.peers.lock().unwrap();
            if peers.contains_key(&key) || peers.len() >= MAX_PEERS {
                return;
            }
        }
        // Only hold DialGuard around TCP connect + handshake (not across the
        // entire connected peer lifetime or retry backoff sleeps).
        {
            let mut connecting = self.connecting.lock().unwrap();
            if let Some(&prev_gen) = connecting.get(&key) {
                if prev_gen == gen {
                    return;
                }
            }
            if connecting.len() >= MAX_PEERS * 2 {
                return;
            }
            connecting.insert(key.clone(), gen);
        }
        let me = self.clone();
        let key_task = key.clone();
        if std::thread::Builder::new()
            .name("dextop-torrent-peer".to_string())
            .spawn(move || {
                let session = me;
                let mut failures: usize = 0;
                while session.is_generation_active(gen) {
                    if session.peers.lock().unwrap().len() >= MAX_PEERS {
                        session.sleep_interruptibly(5_000, gen);
                        continue;
                    }
                    let started_at = Instant::now();
                    let conn = run_peer_connection(&session, gen, &key_task, &host, port);
                    if let Some(c) = &conn {
                        let mut peers = session.peers.lock().unwrap();
                        if peers.get(&c.key).is_some_and(|cur| Arc::ptr_eq(cur, c)) {
                            peers.remove(&c.key);
                        }
                    }
                    if !session.is_generation_active(gen) {
                        break;
                    }
                    // A connection that lived a while proved the
                    // endpoint reachable; quick failures accrue toward
                    // pruning so dead endpoints stop spawning retries.
                    if started_at.elapsed() >= Duration::from_secs(60) {
                        failures = 0;
                    } else {
                        failures += 1;
                    }
                    if failures >= ENDPOINT_MAX_FAILURES {
                        session.known_endpoints.lock().unwrap().remove(&key_task);
                        break;
                    }
                    let backoff_ms = (5_000u64 << failures.min(4)).min(60_000);
                    let jitter_ms = (std::time::SystemTime::now()
                        .duration_since(std::time::UNIX_EPOCH)
                        .map(|d| d.subsec_millis() as u64)
                        .unwrap_or(0))
                        % 1_000;
                    session.sleep_interruptibly(backoff_ms + jitter_ms, gen);
                }
                let mut connecting = session.connecting.lock().unwrap();
                if connecting.get(&key_task).copied() == Some(gen) {
                    connecting.remove(&key_task);
                }
            })
            .is_err()
        {
            self.dialing.fetch_sub(1, Ordering::AcqRel);
            let mut connecting = self.connecting.lock().unwrap();
            if connecting.get(&key).copied() == Some(gen) {
                connecting.remove(&key);
            }
        }
    }

    fn refresh_total_selected(&self, meta: &TorrentMetainfo) {
        let lengths: Vec<i64> = meta.files.iter().map(|f| f.length).collect();
        let wanted: Vec<i64> = self.wanted_files.lock().unwrap().iter().copied().collect();
        let total = crate::torrent::total_selected_bytes(&lengths, &wanted);
        self.total_selected.store(total, Ordering::SeqCst);
    }

    fn snapshot_data(&self) -> SnapshotData {
        let meta = self.metainfo.lock().unwrap().clone();
        let name = match &meta {
            Some(m) => m.name.clone(),
            None => self
                .magnet_display_name
                .clone()
                .unwrap_or_else(|| format!("Torrent {}", self.id)),
        };
        let (down_speed, up_speed) = self.update_speeds();
        let peer_count = self.peers.lock().unwrap().len() as i64;
        let state = *self.state.lock().unwrap();
        let error_text = crate::torrent::snapshot_error_text(
            state.name(),
            &self.error_message.lock().unwrap(),
            peer_count,
            &self.last_tracker_error.lock().unwrap(),
        );
        SnapshotData {
            state: state.name(),
            name,
            total_selected: self.total_selected.load(Ordering::SeqCst),
            downloaded: self.downloaded_confirmed.load(Ordering::SeqCst),
            uploaded: self.uploaded_total.load(Ordering::SeqCst),
            down_speed,
            up_speed,
            peer_count,
            files_confirmed: self.files_confirmed.load(Ordering::SeqCst),
            wanted_files: self.wanted_files.lock().unwrap().iter().copied().collect(),
            error_message: error_text,
            metainfo_ready: meta.is_some(),
            completion_events: self.completion_events.load(Ordering::SeqCst),
            metadata_ready_events: self.metadata_ready_events.load(Ordering::SeqCst),
        }
    }

    pub fn snapshot_json(&self) -> serde_json::Value {
        let d = self.snapshot_data();
        serde_json::json!({
            "state": d.state,
            "name": d.name,
            "totalSelectedBytes": d.total_selected,
            "downloadedBytes": d.downloaded,
            "uploadedBytes": d.uploaded,
            "downloadSpeedBytesPerSec": d.down_speed,
            "uploadSpeedBytesPerSec": d.up_speed,
            "peerCount": d.peer_count,
            "filesConfirmed": d.files_confirmed,
            "wantedFiles": d.wanted_files,
            "errorMessage": d.error_message,
            "metainfoReady": d.metainfo_ready,
            "completionEvents": d.completion_events,
            "metadataReadyEvents": d.metadata_ready_events,
        })
    }

    /// Packed twin of `snapshot_json` for the 500ms watcher poll:
    /// [str state][str name][str error]
    /// [i64 totalSelected][i64 downloaded][i64 uploaded][i64 downSpeed]
    /// [i64 upSpeed][i64 peerCount][i64 completionEvents][i64 metadataEvents]
    /// [u8 flags: bit0 filesConfirmed, bit1 metainfoReady]
    /// [u32 wantedCount][i64 wanted...]
    /// Kotlin mirrors this layout in TorrentSession.fetchSnapshotPacked.
    pub fn snapshot_bytes(&self) -> Vec<u8> {
        let d = self.snapshot_data();
        let mut out = Vec::with_capacity(256);
        crate::pack_str(&mut out, d.state);
        crate::pack_str(&mut out, &d.name);
        crate::pack_str(&mut out, &d.error_message);
        crate::pack_i64(&mut out, d.total_selected);
        crate::pack_i64(&mut out, d.downloaded);
        crate::pack_i64(&mut out, d.uploaded);
        crate::pack_i64(&mut out, d.down_speed);
        crate::pack_i64(&mut out, d.up_speed);
        crate::pack_i64(&mut out, d.peer_count);
        crate::pack_i64(&mut out, d.completion_events as i64);
        crate::pack_i64(&mut out, d.metadata_ready_events as i64);
        let mut flags: u8 = 0;
        if d.files_confirmed {
            flags |= 1;
        }
        if d.metainfo_ready {
            flags |= 2;
        }
        out.push(flags);
        crate::pack_u32(&mut out, d.wanted_files.len() as u32);
        for w in &d.wanted_files {
            crate::pack_i64(&mut out, *w);
        }
        out
    }

    fn update_speeds(&self) -> (i64, i64) {
        let mut sample = self.speed.lock().unwrap();
        let now = Instant::now();
        let downloaded = self.downloaded_confirmed.load(Ordering::SeqCst);
        let uploaded = self.uploaded_total.load(Ordering::SeqCst);
        match sample.at {
            None => {
                sample.at = Some(now);
                sample.downloaded = downloaded;
                sample.uploaded = uploaded;
                sample.down_speed = 0;
                sample.up_speed = 0;
                (0, 0)
            }
            Some(t) => {
                let elapsed_ms = now.duration_since(t).as_millis() as i64;
                if elapsed_ms >= 500 {
                    sample.down_speed = (downloaded - sample.downloaded).max(0) * 1000 / elapsed_ms.max(1);
                    sample.up_speed = (uploaded - sample.uploaded).max(0) * 1000 / elapsed_ms.max(1);
                    sample.at = Some(now);
                    sample.downloaded = downloaded;
                    sample.uploaded = uploaded;
                }
                (sample.down_speed, sample.up_speed)
            }
        }
    }

    pub fn metainfo_json(&self) -> Option<serde_json::Value> {
        let meta = self.metainfo.lock().unwrap().clone()?;
        Some(crate::metainfo_to_json(&meta))
    }
}

fn truncate80(s: &str) -> String {
    s.chars().take(80).collect()
}

fn tracker_host(url: &str) -> String {
    match crate::http_io::parse_url(url) {
        Ok(p) => p.host,
        Err(_) => "tracker".to_string(),
    }
}

fn tracker_announce(
    tracker_url: &str,
    info_hash: &[u8],
    peer_id: &[u8],
    listen_port: u16,
    uploaded: i64,
    downloaded: i64,
    left: i64,
    event: i64,
) -> Result<AnnounceResult, String> {
    let lower = tracker_url.to_lowercase();
    if lower.starts_with("udp://") {
        announce_udp(tracker_url, info_hash, peer_id, listen_port, uploaded, downloaded, left, event)
    } else if lower.starts_with("http://") || lower.starts_with("https://") {
        let base = tracker_url.split('#').next().unwrap_or(tracker_url);
        let query = build_http_announce_query(
            info_hash, peer_id, listen_port as i64, uploaded, downloaded, left, event,
        );
        let url = if base.contains('?') {
            format!("{base}&{}", query.trim_start_matches('?'))
        } else {
            format!("{base}{query}")
        };
        let resp = crate::http_io::http_request(
            "GET",
            &url,
            &[("User-Agent".to_string(), "DextopTorrent/1.0".to_string())],
            &[],
            Duration::from_secs(10),
            Duration::from_secs(10),
            true,
            MAX_TRACKER_BODY_BYTES,
        )?;
        parse_http_announce_response(&resp.body)
    } else {
        Err(format!("Unsupported tracker scheme: {tracker_url}"))
    }
}

fn parse_udp_tracker_url(raw: &str) -> Result<(String, u16), String> {
    let trimmed = raw.trim();
    let lower = trimmed.to_ascii_lowercase();
    if !lower.starts_with("udp://") {
        return Err(format!("Unsupported UDP tracker scheme: {raw}"));
    }
    let rest = &trimmed[6..];
    let authority = rest.split(['/', '?', '#']).next().unwrap_or("");
    let authority = authority.rsplit_once('@').map(|(_, h)| h).unwrap_or(authority);
    if authority.is_empty() {
        return Err(format!("Empty UDP tracker host: {raw}"));
    }
    if let Some(after_bracket) = authority.strip_prefix('[') {
        let (host, tail) = after_bracket
            .split_once(']')
            .ok_or_else(|| format!("Malformed IPv6 UDP tracker host: {raw}"))?;
        let port = if let Some(p_str) = tail.strip_prefix(':') {
            p_str.parse::<u16>().map_err(|_| format!("Invalid UDP tracker port: {raw}"))?
        } else {
            6969
        };
        if host.is_empty() || port == 0 {
            return Err(format!("Invalid UDP tracker endpoint: {raw}"));
        }
        return Ok((host.to_string(), port));
    }
    let (host, port) = match authority.rsplit_once(':') {
        Some((h, p_str)) => {
            let p = p_str.parse::<u16>().map_err(|_| format!("Invalid UDP tracker port: {raw}"))?;
            (h, p)
        }
        None => (authority, 6969),
    };
    if host.is_empty() || port == 0 {
        return Err(format!("Invalid UDP tracker endpoint: {raw}"));
    }
    Ok((host.to_string(), port))
}

fn announce_udp(
    tracker_url: &str,
    info_hash: &[u8],
    peer_id: &[u8],
    listen_port: u16,
    uploaded: i64,
    downloaded: i64,
    left: i64,
    event: i64,
) -> Result<AnnounceResult, String> {
    let (host, port) = parse_udp_tracker_url(tracker_url)?;
    let addrs: Vec<std::net::SocketAddr> = (host.as_str(), port)
        .to_socket_addrs()
        .map_err(|e| format!("resolve tracker: {e}"))?
        .collect();
    if addrs.is_empty() {
        return Err("no tracker address".to_string());
    }
    let mut ordered = addrs;
    ordered.sort_by_key(|a| if a.is_ipv4() { 0u8 } else { 1u8 });
    let mut last_err = String::from("no tracker address");
    for addr in ordered {
        let bind_addr = if addr.is_ipv6() { "[::]:0" } else { "0.0.0.0:0" };
        let socket = match std::net::UdpSocket::bind(bind_addr) {
            Ok(s) => s,
            Err(e) => {
                last_err = e.to_string();
                continue;
            }
        };
        let _ = socket.set_read_timeout(Some(Duration::from_secs(6)));
        let _ = socket.set_write_timeout(Some(Duration::from_secs(6)));
        let rand_id = |salt: u32| -> i32 {
            let nanos = std::time::SystemTime::now()
                .duration_since(std::time::UNIX_EPOCH)
                .map(|d| d.as_nanos() as u64)
                .unwrap_or(0x9e37_79b9_7f4a_7c15);
            let mut x = nanos ^ ((salt as u64).wrapping_mul(0x517c_c1b7_2722_0a95)) ^ ((&socket as *const _) as u64);
            x ^= x >> 33;
            x = x.wrapping_mul(0xff51_afd7_ed55_8ccd);
            x ^= x >> 33;
            (x as i32).max(1)
        };
        let tx_connect = rand_id(1);
        let connect_req = build_udp_connect_request(tx_connect);
        if let Err(e) = socket.send_to(&connect_req, addr) {
            last_err = format!("udp connect send: {e}");
            continue;
        }
        let mut buf = vec![0u8; 2048];
        let (n, from) = match socket.recv_from(&mut buf) {
            Ok(r) => r,
            Err(e) => {
                last_err = format!("udp connect recv: {e}");
                continue;
            }
        };
        if from != addr {
            last_err = "udp connect unexpected source".to_string();
            continue;
        }
        let connection_id = match parse_udp_connect_response(&buf[..n], tx_connect) {
            Ok(c) => c,
            Err(e) => {
                last_err = e;
                continue;
            }
        };
        let tx_announce = rand_id(2);
        let key_val = rand_id(3);
        let announce_req = build_udp_announce_request(
            connection_id,
            tx_announce,
            info_hash,
            peer_id,
            downloaded,
            left,
            uploaded,
            event,
            0,
            key_val,
            listen_port as i64,
        )?;
        if let Err(e) = socket.send_to(&announce_req, addr) {
            last_err = format!("udp announce send: {e}");
            continue;
        }
        let mut buf2 = vec![0u8; 64 * 1024];
        let (n2, from2) = match socket.recv_from(&mut buf2) {
            Ok(r) => r,
            Err(e) => {
                last_err = format!("udp announce recv: {e}");
                continue;
            }
        };
        if from2 != addr {
            last_err = "udp announce unexpected source".to_string();
            continue;
        }
        return parse_udp_announce_response(&buf2[..n2], tx_announce);
    }
    Err(last_err)
}

// --- peer connection loop (port of PeerConnection.kt) ----------------------

const MSG_NOT_INTERESTED: u8 = 3;
const MSG_CANCEL: u8 = 8;

struct PeerState {
    remote_supports_extensions: bool,
    remote_ut_metadata_id: Option<i64>,
    remote_metadata_size: Option<i64>,
    remote_choking_me: bool,
    current_piece: Option<i64>,
    current_buffer: Vec<u8>,
    block_received: Vec<bool>,
    block_requested: Vec<bool>,
    received_blocks: usize,
    outstanding_requests: usize,
    metadata_next_piece: i64,
    metadata_in_flight_piece: Option<i64>,
    last_recv_at: Instant,
    last_block_at: Instant,
    stall_resets: usize,
    metadata_requested_at: Option<Instant>,
    /// Assembly-budget reservation held for `current_piece` (0 = none).
    piece_reserved: u64,
}

fn read_exact_from<R: Read>(stream: &mut R, buf: &mut [u8]) -> Result<(), String> {
    let mut filled = 0usize;
    while filled < buf.len() {
        match stream.read(&mut buf[filled..]) {
            Ok(0) => return Err("EOF".to_string()),
            Ok(n) => filled += n,
            Err(e) if e.kind() == std::io::ErrorKind::Interrupted => continue,
            Err(e) => return Err(e.to_string()),
        }
    }
    Ok(())
}

/// Ok(None) = poll timeout before the length prefix or a keep-alive frame;
/// Err = disconnect. Uses a buffered reader + reused scratch buffer to avoid
/// 1-byte/3-byte syscalls and 16 KiB zero-fill heap allocs per `MSG_PIECE`.
#[derive(Default)]
struct FrameReader {
    len_buf: [u8; 4],
    len_filled: usize,
    msg_len: usize,
    id: Option<u8>,
    body_filled: usize,
}

fn read_message_poll<R: Read>(
    stream: &mut R,
    fr: &mut FrameReader,
    scratch: &mut Vec<u8>,
) -> Result<Option<u8>, String> {
    while fr.len_filled < 4 {
        match stream.read(&mut fr.len_buf[fr.len_filled..]) {
            Ok(0) => return Err("Peer closed connection".to_string()),
            Ok(n) => fr.len_filled += n,
            Err(e) if e.kind() == std::io::ErrorKind::Interrupted => continue,
            Err(e)
                if e.kind() == std::io::ErrorKind::WouldBlock
                    || e.kind() == std::io::ErrorKind::TimedOut =>
            {
                return Ok(None);
            }
            Err(e) => return Err(e.to_string()),
        }
    }
    if fr.id.is_none() {
        let len = u32::from_be_bytes(fr.len_buf) as usize;
        if len == 0 {
            fr.len_filled = 0;
            scratch.clear();
            return Ok(None);
        }
        if len > MAX_MESSAGE_SIZE {
            return Err(format!("Invalid peer message length: {len}"));
        }
        let mut id_buf = [0u8; 1];
        match stream.read(&mut id_buf) {
            Ok(0) => return Err("Peer closed connection".to_string()),
            Ok(_) => {
                fr.msg_len = len;
                fr.id = Some(id_buf[0]);
                fr.body_filled = 0;
                scratch.resize(len - 1, 0);
            }
            Err(e) if e.kind() == std::io::ErrorKind::Interrupted => return Ok(None),
            Err(e)
                if e.kind() == std::io::ErrorKind::WouldBlock
                    || e.kind() == std::io::ErrorKind::TimedOut =>
            {
                return Ok(None);
            }
            Err(e) => return Err(e.to_string()),
        }
    }
    let body_len = fr.msg_len - 1;
    while fr.body_filled < body_len {
        match stream.read(&mut scratch[fr.body_filled..body_len]) {
            Ok(0) => return Err("Peer closed connection".to_string()),
            Ok(n) => fr.body_filled += n,
            Err(e) if e.kind() == std::io::ErrorKind::Interrupted => continue,
            Err(e)
                if e.kind() == std::io::ErrorKind::WouldBlock
                    || e.kind() == std::io::ErrorKind::TimedOut =>
            {
                return Ok(None);
            }
            Err(e) => return Err(e.to_string()),
        }
    }
    let id = fr.id.take().unwrap();
    fr.len_filled = 0;
    fr.msg_len = 0;
    fr.body_filled = 0;
    Ok(Some(id))
}

fn run_peer_connection(
    session: &Arc<SessionInner>,
    gen: u64,
    key: &str,
    host: &str,
    port: u16,
) -> Option<Arc<PeerConn>> {
    struct DialGuard<'a>(&'a AtomicUsize);
    impl Drop for DialGuard<'_> {
        fn drop(&mut self) {
            self.0.fetch_sub(1, Ordering::AcqRel);
        }
    }
    if session.dialing.fetch_add(1, Ordering::AcqRel) >= MAX_DIALING {
        session.dialing.fetch_sub(1, Ordering::AcqRel);
        return None;
    }
    let dial_guard = DialGuard(&session.dialing);
    let addr = (host, port)
        .to_socket_addrs()
        .ok()
        .and_then(|mut it| it.next())?;
    let mut stream = TcpStream::connect_timeout(&addr, CONNECT_TIMEOUT).ok()?;
    let _ = stream.set_nodelay(true);
    let _ = stream.set_write_timeout(Some(WRITE_TIMEOUT));
    let write_sock = stream.try_clone().ok()?;
    let conn = Arc::new(PeerConn::new(key.to_string(), write_sock));
    {
        let mut peers = session.peers.lock().unwrap();
        if peers.contains_key(key) {
            return None;
        }
        peers.insert(key.to_string(), conn.clone());
    }
    // From here on the connection is registered; every exit path runs the
    // Kotlin onPeerDisconnected equivalent (unregister picker availability).
    let _ = stream.set_read_timeout(Some(CONNECT_TIMEOUT));
    let handshake = build_peer_handshake(&session.info_hash, &session.peer_id);
    let mut failed = !conn.send_frame(&handshake);
    let mut remote = None;
    if !failed {
        let mut header = [0u8; 68];
        match read_exact_from(&mut stream, &mut header)
            .and_then(|_| parse_peer_handshake(&header, &session.info_hash))
        {
            Ok(parsed) => {
                *conn.remote_peer_id_text.lock().unwrap() = parsed.peer_id_text;
                remote = Some(parsed.supports_extensions);
            }
            Err(_) => failed = true,
        }
    }
    let _ = stream.set_read_timeout(Some(READ_POLL_TIMEOUT));
    // Release dialing slot right after TCP connect + handshake complete!
    drop(dial_guard);
    if failed {
        finish_peer_disconnect(session, &conn, None, 0);
        return Some(conn);
    }
    let supports_extensions = remote.unwrap_or(false);
    let mut st = PeerState {
        remote_supports_extensions: supports_extensions,
        remote_ut_metadata_id: None,
        remote_metadata_size: None,
        remote_choking_me: true,
        current_piece: None,
        current_buffer: Vec::new(),
        block_received: Vec::new(),
        block_requested: Vec::new(),
        received_blocks: 0,
        outstanding_requests: 0,
        metadata_next_piece: 0,
        metadata_in_flight_piece: None,
        last_recv_at: Instant::now(),
        last_block_at: Instant::now(),
        stall_resets: 0,
        metadata_requested_at: None,
        piece_reserved: 0,
    };
    if supports_extensions {
        conn.send_frame(&extended_handshake_frame());
    }
    conn.send_frame(&frame_peer_message(MSG_INTERESTED, &[]));
    let mut read_buf = std::io::BufReader::with_capacity(64 * 1024, stream);
    let mut frame_reader = FrameReader::default();
    let mut msg_scratch = Vec::with_capacity(16 * 1024 + 16);
    while session.is_generation_active(gen) && !conn.closed.load(Ordering::SeqCst) {
        if drive_requests(session, &conn, &mut st) {
            break;
        }
        drive_metadata_request(session, &conn, &mut st);
        match read_message_poll(&mut read_buf, &mut frame_reader, &mut msg_scratch) {
            Ok(Some(id)) => {
                st.last_recv_at = Instant::now();
                handle_peer_message(session, &conn, &mut st, id, &msg_scratch)
            }
            Ok(None) => {
                // Silent peer (not even keepalives): free its slot and
                // its in-flight piece instead of holding them forever.
                if st.last_recv_at.elapsed() >= PEER_IDLE_TIMEOUT {
                    break;
                }
                continue;
            }
            Err(_) => break,
        }
    }
    finish_peer_disconnect(session, &conn, st.current_piece, st.piece_reserved);
    Some(conn)
}

fn release_peer_piece_buffer(session: &SessionInner, st: &mut PeerState) {
    let reserved = std::mem::take(&mut st.piece_reserved);
    session.assembly.release(reserved);
    if let Some(piece) = st.current_piece.take() {
        if let Some(picker) = session.picker.lock().unwrap().clone() {
            picker.release_in_flight(piece);
        }
    }
    st.current_buffer = Vec::new();
    st.block_received.clear();
    st.block_requested.clear();
    st.received_blocks = 0;
    st.outstanding_requests = 0;
}

fn finish_peer_disconnect(
    session: &SessionInner,
    conn: &PeerConn,
    current_piece: Option<i64>,
    piece_reserved: u64,
) {
    session.assembly.release(piece_reserved);
    conn.close();
    if let Some(picker) = session.picker.lock().unwrap().clone() {
        let have = conn.have.lock().unwrap();
        picker.on_peer_bitset_gone(&have);
        // The piece this peer was assembling must become pickable as a
        // fresh piece again, not stay marked in-flight forever.
        if let Some(piece) = current_piece {
            picker.release_in_flight(piece);
        }
    }
    let mut have = conn.have.lock().unwrap();
    have.clear();
    have.shrink_to_fit();
}

fn be_i32(payload: &[u8], offset: usize) -> i64 {
    i32::from_be_bytes([
        payload[offset],
        payload[offset + 1],
        payload[offset + 2],
        payload[offset + 3],
    ]) as i64
}

fn handle_peer_message(
    session: &Arc<SessionInner>,
    conn: &PeerConn,
    st: &mut PeerState,
    id: u8,
    payload: &[u8],
) {
    match id {
        MSG_CHOKE => {
            st.remote_choking_me = true;
            release_peer_piece_buffer(session, st);
        }
        MSG_UNCHOKE => {
            st.remote_choking_me = false;
        }
        MSG_INTERESTED => {
            conn.send_frame(&frame_peer_message(MSG_UNCHOKE, &[]));
        }
        MSG_NOT_INTERESTED | MSG_CANCEL => {}
        MSG_HAVE => {
            if payload.len() >= 4 {
                let piece = be_i32(payload, 0);
                let max_pieces = session
                    .metainfo
                    .lock()
                    .unwrap()
                    .as_ref()
                    .map(|m| m.piece_count())
                    .unwrap_or(MAX_PIECES);
                if piece >= 0 && (piece as usize) < max_pieces {
                    let newly_set = {
                        let mut have = conn.have.lock().unwrap();
                        let had = bit_get_peer(&have, piece as usize);
                        bit_set_peer(&mut have, piece as usize, max_pieces);
                        !had
                    };
                    if newly_set {
                        if let Some(picker) = session.picker.lock().unwrap().clone() {
                            picker.on_have(piece);
                        }
                    }
                }
            }
        }
        MSG_BITFIELD => {
            let max_bytes = session
                .metainfo
                .lock()
                .unwrap()
                .as_ref()
                .map(|m| m.piece_count().div_ceil(8))
                .unwrap_or_else(|| MAX_PIECES.div_ceil(8));
            let capped_len = payload.len().min(max_bytes);
            let old_have = {
                let mut have = conn.have.lock().unwrap();
                let prev = have.clone();
                have.clear();
                have.extend_from_slice(&payload[..capped_len]);
                have.shrink_to_fit();
                prev
            };
            if let Some(picker) = session.picker.lock().unwrap().clone() {
                if !old_have.is_empty() {
                    picker.on_peer_bitset_gone(&old_have);
                }
                let have = conn.have.lock().unwrap();
                picker.on_peer_bitset(&have);
            }
        }
        MSG_REQUEST => handle_upload_request(session, conn, payload),
        MSG_PIECE => handle_piece_block(session, conn, st, payload),
        MSG_EXTENDED => handle_extended_message(session, st, payload),
        _ => {}
    }
}

/// Returns true when the caller should drop this peer (stall budget spent).
fn drive_requests(session: &Arc<SessionInner>, conn: &PeerConn, st: &mut PeerState) -> bool {
    // Keepalive first, unconditionally: while choked or still fetching
    // metadata we cannot request anything, and staying silent is
    // exactly what makes the remote end drop a healthy connection.
    if conn.last_sent_at.lock().unwrap().elapsed() >= KEEP_ALIVE_INTERVAL {
        conn.send_frame(&keep_alive_frame());
    }
    // Request stall: outstanding blocks but nothing arrived for a
    // whole timeout window. Un-mark them for re-request (from this
    // peer again first); disconnect only after repeated stalls.
    if st.outstanding_requests > 0
        && st.current_piece.is_some()
        && st.last_block_at.elapsed() >= BLOCK_REQUEST_TIMEOUT
    {
        st.stall_resets += 1;
        if st.stall_resets > MAX_STALL_RESETS {
            return true;
        }
        for i in 0..st.block_requested.len() {
            if !st.block_received[i] {
                st.block_requested[i] = false;
            }
        }
        st.outstanding_requests = 0;
        st.last_block_at = Instant::now();
    }
    if st.remote_choking_me {
        return false;
    }
    if !session.files_confirmed.load(Ordering::SeqCst) {
        return false;
    }
    if *session.state.lock().unwrap() != SessionState::Downloading {
        return false;
    }
    let picker = match session.picker.lock().unwrap().clone() {
        Some(p) => p,
        None => return false,
    };
    while st.outstanding_requests < MAX_OUTSTANDING_REQUESTS {
        if st.current_piece.is_none() {
            let piece = {
                let have = conn.have.lock().unwrap();
                match picker.pick_bitset_acquire(&have) {
                    Some(p) => p,
                    None => return false,
                }
            };
            let piece_size = session
                .metainfo
                .lock()
                .unwrap()
                .as_ref()
                .map(|m| m.piece_byte_count(piece).max(0) as usize)
                .unwrap_or(0);
            if piece_size == 0 {
                picker.release_in_flight(piece);
                return false;
            }
            st.last_block_at = Instant::now();
            if !session.assembly.try_reserve(piece_size as u64) {
                picker.release_in_flight(piece);
                return false;
            }
            st.piece_reserved = piece_size as u64;
            st.current_piece = Some(piece);
            st.current_buffer = vec![0u8; piece_size];
            let blocks = (piece_size + BLOCK_SIZE - 1) / BLOCK_SIZE;
            st.block_received = vec![false; blocks];
            st.block_requested = vec![false; blocks];
            st.received_blocks = 0;
        }
        let piece = st.current_piece.unwrap();
        let next_block = (0..st.block_received.len())
            .find(|&i| !st.block_requested[i] && !st.block_received[i]);
        let block_index = match next_block {
            Some(i) => i,
            None => return false,
        };
        st.block_requested[block_index] = true;
        let begin = (block_index * BLOCK_SIZE) as i32;
        let length = (BLOCK_SIZE.min(st.current_buffer.len() - block_index * BLOCK_SIZE)) as i32;
        let mut payload = Vec::with_capacity(12);
        payload.extend_from_slice(&(piece as i32).to_be_bytes());
        payload.extend_from_slice(&begin.to_be_bytes());
        payload.extend_from_slice(&length.to_be_bytes());
        if conn.send_frame(&frame_peer_message(MSG_REQUEST, &payload)) {
            st.outstanding_requests += 1;
        } else {
            st.block_requested[block_index] = false;
            return false;
        }
    }
    false
}

fn handle_piece_block(session: &Arc<SessionInner>, conn: &PeerConn, st: &mut PeerState, payload: &[u8]) {
    if payload.len() < 8 {
        return;
    }
    let index = be_i32(payload, 0);
    let begin = be_i32(payload, 4);
    let data = &payload[8..];
    if st.current_piece != Some(index) {
        return;
    }
    if begin < 0 || (begin as usize) % BLOCK_SIZE != 0 {
        return;
    }
    let start = begin as usize;
    if start >= st.current_buffer.len() || data.len() > st.current_buffer.len() - start {
        return;
    }
    let block_index = start / BLOCK_SIZE;
    let expected_len = (st.current_buffer.len() - start).min(BLOCK_SIZE);
    if data.len() != expected_len || block_index >= st.block_received.len() || st.block_received[block_index] {
        return;
    }
    session.download_limiter.acquire(data.len());
    conn.downloaded.fetch_add(data.len() as i64, Ordering::SeqCst);
    if st.outstanding_requests > 0 {
        st.outstanding_requests -= 1;
    }
    // Only valid, new, aligned blocks count as progress and reset the stall clock.
    st.last_block_at = Instant::now();
    st.stall_resets = 0;
    st.current_buffer[start..start + data.len()].copy_from_slice(data);
    st.block_received[block_index] = true;
    st.block_requested[block_index] = true;
    st.received_blocks += 1;
    if st.received_blocks >= st.block_received.len() && !st.block_received.is_empty() {
        // Reset local assembly before handing off (completion may
        // broadcast HAVE messages re-entering this connection).
        let piece = st.current_piece.take().unwrap();
        let reserved = std::mem::take(&mut st.piece_reserved);
        session.assembly.release(reserved);
        let buffer = std::mem::take(&mut st.current_buffer);
        st.block_received.clear();
        st.block_requested.clear();
        st.received_blocks = 0;
        st.outstanding_requests = 0;
        session.handle_piece_data(piece, &buffer);
        drop(buffer);
    }
}

fn handle_upload_request(session: &SessionInner, conn: &PeerConn, payload: &[u8]) {
    if payload.len() < 12 {
        return;
    }
    let index = be_i32(payload, 0);
    let begin = be_i32(payload, 4);
    let length = be_i32(payload, 8);
    if index < 0 || begin < 0 || length <= 0 || length > MAX_REQUEST_LENGTH as i64 {
        return;
    }
    let data = match session.read_piece_block(index, begin, length as usize) {
        Some(d) => d,
        None => return,
    };
    session.upload_limiter.acquire(data.len());
    if conn.closed.load(Ordering::SeqCst) {
        return;
    }
    let mut framed = Vec::with_capacity(8 + data.len());
    framed.extend_from_slice(&(index as i32).to_be_bytes());
    framed.extend_from_slice(&(begin as i32).to_be_bytes());
    framed.extend_from_slice(&data);
    if conn.send_frame(&frame_peer_message(MSG_PIECE, &framed)) {
        conn.uploaded.fetch_add(data.len() as i64, Ordering::SeqCst);
    }
}

fn drive_metadata_request(session: &Arc<SessionInner>, conn: &PeerConn, st: &mut PeerState) {
    if session.metainfo.lock().unwrap().is_some() {
        return;
    }
    let ut_id = match st.remote_ut_metadata_id {
        Some(v) => v,
        None => return,
    };
    let metadata_size = match st.remote_metadata_size {
        Some(v) if (1..=MAX_METADATA_BYTES).contains(&v) => v,
        _ => return,
    };
    if let Some(expected) = session.metadata.lock().unwrap().total_size {
        if metadata_size != expected {
            return;
        }
    }
    if let (Some(in_flight), Some(at)) = (st.metadata_in_flight_piece, st.metadata_requested_at) {
        if at.elapsed() >= METADATA_REQUEST_TIMEOUT {
            // Peer never answered: retry this metadata piece (here or
            // via another peer) instead of waiting on it forever.
            st.metadata_next_piece = in_flight;
            st.metadata_in_flight_piece = None;
            st.metadata_requested_at = None;
        }
    }
    if st.metadata_in_flight_piece.is_some() {
        return;
    }
    let total_pieces =
        (metadata_size + METADATA_PIECE_SIZE as i64 - 1) / METADATA_PIECE_SIZE as i64;
    if st.metadata_next_piece >= total_pieces {
        return;
    }
    let piece_index = st.metadata_next_piece;
    let dict = BencodeValue::Dict(vec![
        ("msg_type".to_string(), BencodeValue::Int(0)),
        ("piece".to_string(), BencodeValue::Int(piece_index)),
    ]);
    let request = crate::torrent::bencode_encode(&dict);
    if conn.send_frame(&extended_message_frame(ut_id as u8, &request)) {
        st.metadata_in_flight_piece = Some(piece_index);
        st.metadata_requested_at = Some(Instant::now());
        st.metadata_next_piece += 1;
    }
}

fn handle_extended_message(session: &SessionInner, st: &mut PeerState, payload: &[u8]) {
    if payload.is_empty() {
        return;
    }
    let extended_id = payload[0];
    if extended_id == 0 {
        let dict = match crate::torrent::bencode_parse(&payload[1..]) {
            Ok(v) => v,
            Err(_) => return,
        };
        if let Some(m) = dict.b_map("m") {
            st.remote_ut_metadata_id = m.b_long("ut_metadata");
        }
        st.remote_metadata_size = dict.b_long("metadata_size");
        if let Some(size) = st.remote_metadata_size {
            let mut md = session.metadata.lock().unwrap();
            if md.total_size.is_none()
                && (1..=MAX_METADATA_BYTES).contains(&size)
                && !md.rejected_sizes.contains(&size)
            {
                md.total_size = Some(size);
            }
        }
        return;
    }
    let (header, consumed) = match crate::torrent::bencode_parse_prefix(payload, 1) {
        Ok(pair) => pair,
        Err(_) => return,
    };
    let msg_type = match header.b_long("msg_type") {
        Some(v) => v,
        None => return,
    };
    let piece_index = match header.b_long("piece") {
        Some(v) => v,
        None => return,
    };
    if msg_type == 1 && st.metadata_in_flight_piece == Some(piece_index) {
        st.metadata_in_flight_piece = None;
        st.metadata_requested_at = None;
        let data = payload[consumed..].to_vec();
        session.handle_metadata_piece(piece_index, data);
    } else if msg_type == 2 && st.metadata_in_flight_piece == Some(piece_index) {
        st.metadata_in_flight_piece = None;
        st.metadata_requested_at = None;
        if st.metadata_next_piece > piece_index {
            st.metadata_next_piece = piece_index;
        }
    }
}

impl SessionInner {
    pub fn read_piece_block(&self, piece: i64, begin: i64, length: usize) -> Option<Vec<u8>> {
        let meta = self.metainfo.lock().unwrap().clone()?;
        let storage = self.storage.lock().unwrap().clone()?;
        if piece < 0 || piece as usize >= meta.piece_count() {
            return None;
        }
        let picker = self.picker.lock().unwrap().clone()?;
        if !picker.is_complete(piece as usize) {
            return None;
        }
        let piece_len = meta.piece_byte_count(piece);
        if begin < 0 || begin.saturating_add(length as i64) > piece_len {
            return None;
        }
        let offset = piece * meta.piece_length + begin;
        let bytes = storage.read_range(offset, length).ok()?;
        self.uploaded_total
            .fetch_add(bytes.len() as i64, Ordering::SeqCst);
        Some(bytes)
    }

    pub fn handle_piece_data(&self, piece: i64, data: &[u8]) {
        let meta = match self.metainfo.lock().unwrap().clone() {
            Some(m) => m,
            None => return,
        };
        let storage = match self.storage.lock().unwrap().clone() {
            Some(s) => s,
            None => return,
        };
        let picker = match self.picker.lock().unwrap().clone() {
            Some(p) => p,
            None => return,
        };
        if piece < 0 || piece as usize >= meta.piece_count() {
            return;
        }
        if picker.is_complete(piece as usize) {
            picker.release_in_flight(piece);
            return;
        }
        if !verify_piece_single(&meta.piece_hashes[piece as usize], data) {
            picker.release_in_flight(piece);
            return;
        }
        if storage.write_piece(piece, data).is_err() {
            picker.release_in_flight(piece);
            return;
        }
        let (newly_completed, was_wanted) = picker.mark_completed_returning(piece);
        if newly_completed && was_wanted {
            self.downloaded_confirmed
                .fetch_add(meta.piece_byte_count(piece), Ordering::SeqCst);
        }
        if newly_completed {
            self.persist_bitfield(false);
        }
        if newly_completed && was_wanted {
            let peers: Vec<Arc<PeerConn>> =
                self.peers.lock().unwrap().values().cloned().collect();
            for conn in peers {
                conn.send_have(piece);
            }
        }
        if picker.all_wanted_complete() {
            self.on_all_pieces_complete();
        }
    }

    pub fn handle_metadata_piece(&self, piece_index: i64, data: Vec<u8>) {
        if self.metainfo.lock().unwrap().is_some() {
            return;
        }
        if piece_index < 0 || data.len() > METADATA_PIECE_SIZE {
            return;
        }
        let assembled: Vec<u8> = {
            let mut md = self.metadata.lock().unwrap();
            let total_size = match md.total_size {
                Some(v) if (1..=MAX_METADATA_BYTES).contains(&v) => v,
                _ => return,
            };
            let total_pieces =
                (total_size + METADATA_PIECE_SIZE as i64 - 1) / METADATA_PIECE_SIZE as i64;
            if piece_index >= total_pieces {
                return;
            }
            let expected_len = if piece_index + 1 == total_pieces {
                let rem = (total_size as usize) % METADATA_PIECE_SIZE;
                if rem == 0 { METADATA_PIECE_SIZE } else { rem }
            } else {
                METADATA_PIECE_SIZE
            };
            if data.len() != expected_len {
                return;
            }
            md.pieces.insert(piece_index, data);
            if (md.pieces.len() as i64) < total_pieces {
                return;
            }
            if (0..total_pieces).any(|i| !md.pieces.contains_key(&i)) {
                return;
            }
            let mut joined = Vec::with_capacity(total_size.max(0) as usize);
            for i in 0..total_pieces {
                if let Some(chunk) = md.pieces.remove(&i) {
                    joined.extend_from_slice(&chunk);
                }
            }
            md.pieces.shrink_to_fit();
            joined
        };
        let total_expected = self.metadata.lock().unwrap().total_size.unwrap_or(-1);
        let fail = |session: &SessionInner| {
            let mut md = session.metadata.lock().unwrap();
            md.pieces.clear();
            if let Some(bad) = md.total_size.take() {
                md.rejected_sizes.insert(bad);
            }
        };
        if assembled.len() as i64 != total_expected {
            fail(self);
            return;
        }
        let digest = crate::sha1::sha1(&assembled);
        if digest.as_slice() != self.info_hash.as_slice() {
            fail(self);
            return;
        }
        let info_entries = match crate::torrent::bencode_parse(&assembled)
            .ok()
            .and_then(|v| v.as_dict().cloned())
        {
            Some(entries) => entries,
            None => {
                fail(self);
                return;
            }
        };
        let magnet_trackers = self.trackers();
        let announce_list = if magnet_trackers.is_empty() {
            Vec::new()
        } else {
            vec![magnet_trackers.clone()]
        };
        match metainfo_from_info_dict(
            info_entries,
            self.info_hash.clone(),
            magnet_trackers.first().cloned(),
            announce_list,
        ) {
            Ok(meta) => self.on_metainfo_ready(meta),
            Err(_) => fail(self),
        }
    }

    fn on_metainfo_ready(&self, meta: TorrentMetainfo) {
        {
            let mut md = self.metadata.lock().unwrap();
            md.pieces.clear();
            md.pieces.shrink_to_fit();
        }
        let meta = Arc::new(meta);
        *self.metainfo.lock().unwrap() = Some(meta.clone());
        self.refresh_total_selected(&meta);
        self.ensure_storage_and_picker();
        if let Some(picker) = self.picker.lock().unwrap().clone() {
            let peers: Vec<Arc<PeerConn>> =
                self.peers.lock().unwrap().values().cloned().collect();
            for conn in peers {
                let have = conn.have.lock().unwrap();
                picker.on_peer_bitset(&have);
            }
        }
        let all_complete = self
            .picker
            .lock()
            .unwrap()
            .as_ref()
            .map(|p| p.all_wanted_complete())
            .unwrap_or(false);
        let new_state = if self.files_confirmed.load(Ordering::SeqCst) {
            if all_complete {
                SessionState::Completed
            } else {
                SessionState::Downloading
            }
        } else {
            SessionState::AwaitingFiles
        };
        self.set_state(new_state);
        self.metadata_ready_events.fetch_add(1, Ordering::SeqCst);
        if new_state == SessionState::Completed {
            self.on_all_pieces_complete();
        }
    }

    pub fn on_all_pieces_complete(&self) {
        let meta_present = self.metainfo.lock().unwrap().is_some();
        let storage = self.storage.lock().unwrap().clone();
        if !meta_present || storage.is_none() {
            return;
        }
        let storage = storage.unwrap();
        self.persist_bitfield(true);
        if self.seed_after_complete.load(Ordering::SeqCst) {
            let mut state = self.state.lock().unwrap();
            if *state != SessionState::Seeding {
                *state = SessionState::Seeding;
                *self.error_message.lock().unwrap() = String::new();
                self.completed_event_announced.store(false, Ordering::SeqCst);
            }
            return;
        }
        {
            let mut state = self.state.lock().unwrap();
            if *state == SessionState::Completed {
                return;
            }
            *state = SessionState::Completed;
        }
        self.bump_generation();
        self.close_all_peers();
        if let Some(meta) = self.metainfo.lock().unwrap().clone() {
            let wanted = self.effective_wanted(&meta);
            storage.prune_unwanted(&wanted);
        }
        self.completion_events.fetch_add(1, Ordering::SeqCst);
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::torrent::TorrentFileEntry;

    fn temp_root(tag: &str) -> PathBuf {
        let nanos = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .map(|d| d.as_nanos())
            .unwrap_or(0);
        let dir = std::env::temp_dir().join(format!(
            "dextop-ts-{tag}-{}-{nanos}",
            std::process::id()
        ));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();
        dir
    }

    fn two_file_meta() -> (TorrentMetainfo, Vec<u8>) {
        let data: Vec<u8> = (0..12u8).collect();
        let hashes: Vec<[u8; 20]> = data
            .chunks(4)
            .map(crate::sha1::sha1)
            .collect();
        let meta = TorrentMetainfo {
            info_hash: vec![7u8; 20],
            name: "bundle".to_string(),
            piece_length: 4,
            piece_hashes: hashes,
            files: vec![
                TorrentFileEntry {
                    path: vec!["a.bin".to_string()],
                    length: 6,
                    offset: 0,
                },
                TorrentFileEntry {
                    path: vec!["sub".to_string(), "b.bin".to_string()],
                    length: 6,
                    offset: 6,
                },
            ],
            announce: None,
            announce_list: Vec::new(),
            info_dict: Vec::new(),
        };
        (meta, data)
    }

    #[test]
    fn storage_round_trip_across_files() {
        let (meta, data) = two_file_meta();
        let root = temp_root("storage");
        let storage = FileStorage::new(&root, Arc::new(meta));
        storage.ensure_files();
        storage.write_piece(0, &data[0..4]).unwrap();
        // Piece 1 spans the a.bin/b.bin boundary.
        storage.write_piece(1, &data[4..8]).unwrap();
        storage.write_piece(2, &data[8..12]).unwrap();
        assert!(storage.verify_piece_on_disk(0));
        assert!(storage.verify_piece_on_disk(1));
        assert!(storage.verify_piece_on_disk(2));
        assert_eq!(storage.read_range(0, 12).unwrap(), data);
        assert_eq!(storage.read_piece(1).unwrap(), data[4..8].to_vec());
        assert!(storage.write_piece(0, &data[0..3]).is_err());
        storage.prune_unwanted(&HashSet::from([0i64]));
        assert!(root.join("bundle/a.bin").exists());
        assert!(!root.join("bundle/sub/b.bin").exists());
        storage.close();
        let _ = std::fs::remove_dir_all(&root);
    }

    #[test]
    fn session_create_snapshot_start_pause_dispose() {
        let (meta, data) = two_file_meta();
        let mut pieces_raw = Vec::new();
        for h in &meta.piece_hashes {
            pieces_raw.extend_from_slice(h);
        }
        let info_info = BencodeValue::Dict(vec![
            ("length".to_string(), BencodeValue::Int(12)),
            ("name".to_string(), BencodeValue::Bytes(meta.files[0].path[0].as_bytes().to_vec())),
            ("piece length".to_string(), BencodeValue::Int(4)),
            ("pieces".to_string(), BencodeValue::Bytes(pieces_raw)),
        ]);
        let info_entries = info_info.as_dict().unwrap().clone();
        let built = metainfo_from_info_dict(info_entries, vec![7u8; 20], None, vec![]).unwrap();
        let bytes = built.encode_metainfo_bytes();
        let real_hash = crate::torrent::parse_metainfo(&bytes).unwrap().info_hash;
        let info_hash_hex: String = real_hash.iter().map(|b| format!("{b:02x}")).collect();
        let root = temp_root("session");
        let id = create_session(CreateArgs {
            info_hash_hex: info_hash_hex.clone(),
            peer_id_hex: None,
            root_dir: root.to_string_lossy().into_owned(),
            listen_port: LISTEN_PORT,
            magnet_display_name: None,
            trackers: Vec::new(),
            wanted_files: vec![0],
            files_confirmed: true,
            seed_after_complete: false,
            metainfo_bytes: Some(bytes),
        })
        .unwrap();
        assert_eq!(id, info_hash_hex);
        let session = get_session(&id).unwrap();
        let snap = session.snapshot_json();
        assert_eq!(snap["metainfoReady"], serde_json::json!(true));
        assert_eq!(snap["totalSelectedBytes"], serde_json::json!(12));
        assert_eq!(snap["state"], serde_json::json!("PAUSED"));
        session.start();
        assert_eq!(
            *session.state.lock().unwrap(),
            SessionState::Downloading
        );
        session.pause();
        assert_eq!(*session.state.lock().unwrap(), SessionState::Paused);
        session.dispose();
        assert!(get_session(&id).is_none());
        let _ = std::fs::remove_dir_all(&root);
        let _ = data;
    }

    #[test]
    fn throttle_window_gates_sync_and_persist() {
        let now = Instant::now();
        assert!(throttle_elapsed(&now, Duration::ZERO));
        assert!(!throttle_elapsed(&now, Duration::from_secs(3600)));
        // The production windows are on the order of seconds: a
        // just-stamped action is never due again immediately.
        assert!(!throttle_elapsed(&now, SYNC_INTERVAL));
        assert!(!throttle_elapsed(&now, BITFIELD_PERSIST_INTERVAL));
    }

    fn decode_snapshot_bytes(bytes: &[u8]) -> (String, String, String, [i64; 8], u8, Vec<i64>) {
        let mut r = crate::PackReader::new(bytes);
        let state = r.str().unwrap();
        let name = r.str().unwrap();
        let error = r.str().unwrap();
        let mut nums = [0i64; 8];
        for n in &mut nums {
            *n = r.i64().unwrap();
        }
        let flags = r.u8().unwrap();
        let wanted_count = r.u32().unwrap() as usize;
        let mut wanted = Vec::with_capacity(wanted_count);
        for _ in 0..wanted_count {
            wanted.push(r.i64().unwrap());
        }
        assert!(r.done(), "packed snapshot must be fully consumed");
        (state, name, error, nums, flags, wanted)
    }

    #[test]
    fn snapshot_bytes_matches_json_and_tracks_wanted_changes() {
        let (meta, _data) = two_file_meta();
        let mut pieces_raw = Vec::new();
        for h in &meta.piece_hashes {
            pieces_raw.extend_from_slice(h);
        }
        let info_info = BencodeValue::Dict(vec![
            ("length".to_string(), BencodeValue::Int(12)),
            (
                "name".to_string(),
                BencodeValue::Bytes(b"snapbytes.bin".to_vec()),
            ),
            ("piece length".to_string(), BencodeValue::Int(4)),
            ("pieces".to_string(), BencodeValue::Bytes(pieces_raw)),
        ]);
        let built = metainfo_from_info_dict(
            info_info.as_dict().unwrap().clone(),
            vec![7u8; 20],
            None,
            vec![],
        )
        .unwrap();
        let built_bytes = built.encode_metainfo_bytes();
        let real_hash = crate::torrent::parse_metainfo(&built_bytes).unwrap().info_hash;
        let real_hex: String = real_hash.iter().map(|b| format!("{b:02x}")).collect();
        let root = temp_root("snapbytes");
        let id = create_session(CreateArgs {
            info_hash_hex: real_hex,
            peer_id_hex: None,
            root_dir: root.to_string_lossy().into_owned(),
            listen_port: LISTEN_PORT,
            magnet_display_name: None,
            trackers: Vec::new(),
            wanted_files: vec![0],
            files_confirmed: true,
            seed_after_complete: false,
            metainfo_bytes: Some(built_bytes),
        })
        .unwrap();
        let session = get_session(&id).unwrap();

        let assert_parity = |session: &SessionInner| {
            let json = session.snapshot_json();
            let (state, name, error, nums, flags, wanted) =
                decode_snapshot_bytes(&session.snapshot_bytes());
            assert_eq!(state, json["state"].as_str().unwrap());
            assert_eq!(name, json["name"].as_str().unwrap());
            assert_eq!(error, json["errorMessage"].as_str().unwrap());
            assert_eq!(nums[0], json["totalSelectedBytes"].as_i64().unwrap());
            assert_eq!(nums[1], json["downloadedBytes"].as_i64().unwrap());
            assert_eq!(nums[2], json["uploadedBytes"].as_i64().unwrap());
            assert_eq!(nums[3], json["downloadSpeedBytesPerSec"].as_i64().unwrap());
            assert_eq!(nums[4], json["uploadSpeedBytesPerSec"].as_i64().unwrap());
            assert_eq!(nums[5], json["peerCount"].as_i64().unwrap());
            assert_eq!(nums[6], json["completionEvents"].as_i64().unwrap());
            assert_eq!(nums[7], json["metadataReadyEvents"].as_i64().unwrap());
            assert_eq!(flags & 1 != 0, json["filesConfirmed"].as_bool().unwrap());
            assert_eq!(flags & 2 != 0, json["metainfoReady"].as_bool().unwrap());
            let mut json_wanted: Vec<i64> = json["wantedFiles"]
                .as_array()
                .unwrap()
                .iter()
                .map(|v| v.as_i64().unwrap())
                .collect();
            let mut packed_wanted = wanted;
            json_wanted.sort_unstable();
            packed_wanted.sort_unstable();
            assert_eq!(packed_wanted, json_wanted);
            nums[0]
        };

        // Single-file metainfo (12 bytes), wanted {0}: cached total = 12.
        assert_eq!(assert_parity(&session), 12);

        // Wanted change flows through the cache refresh used by
        // set_wanted_files/on_metainfo_ready; encoders stay in parity.
        {
            *session.wanted_files.lock().unwrap() = HashSet::new();
        }
        let meta_arc = session.metainfo.lock().unwrap().clone().unwrap();
        session.refresh_total_selected(&meta_arc);
        let _ = assert_parity(&session);

        session.dispose();
        let _ = std::fs::remove_dir_all(&root);
    }

    #[test]
    fn assembly_budget_bounds_concurrent_pieces() {
        let budget = AssemblyBudget::new(100);
        assert!(budget.try_reserve(60));
        assert!(!budget.try_reserve(60));
        assert!(budget.try_reserve(40));
        assert_eq!(budget.used(), 100);
        budget.release(60);
        assert!(budget.try_reserve(60));
        // A single piece larger than the budget may assemble alone.
        budget.release(100);
        assert_eq!(budget.used(), 0);
        assert!(budget.try_reserve(150));
        assert!(!budget.try_reserve(1));
        budget.release(150);
        assert_eq!(budget.used(), 0);
    }

    #[test]
    fn zero_rate_limiter_is_immediate() {
        let limiter = RateLimiter::new(0);
        let started = Instant::now();
        limiter.acquire(1_000_000);
        assert!(started.elapsed() < Duration::from_secs(1));
    }

    #[test]
    fn parse_udp_tracker_url_supports_ipv4_ipv6_and_default_port() {
        assert_eq!(
            parse_udp_tracker_url("udp://tracker.opentrackr.org:1337/announce").unwrap(),
            ("tracker.opentrackr.org".to_string(), 1337)
        );
        assert_eq!(
            parse_udp_tracker_url("udp://tracker.example.com/announce").unwrap(),
            ("tracker.example.com".to_string(), 6969)
        );
        assert_eq!(
            parse_udp_tracker_url("udp://[2001:db8::1]:8080/announce").unwrap(),
            ("2001:db8::1".to_string(), 8080)
        );
        assert!(parse_udp_tracker_url("http://example.com").is_err());
    }
}
