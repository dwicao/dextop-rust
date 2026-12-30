//! Compact arena-backed ABP network rule matcher.
//!
//! Direct Rust port of the former WebExtension `abp_matcher.js` engine so
//! the JS process holds zero rule tables and zero `storage.local` filter
//! caches. All host, pattern, token, and domain strings live in a single
//! contiguous UTF-8 arena referenced by `(start, len)` spans.

use regex_lite::Regex;
use rustc_hash::FxHashMap;
use std::borrow::Cow;
use std::collections::VecDeque;
use std::sync::OnceLock;

// Match action codes returned across JNI (must match background.js).
pub const MATCH_NONE: u8 = 0;
pub const MATCH_ALLOW: u8 = 1;
pub const MATCH_BLOCK: u8 = 2;
pub const MATCH_BLOCK_IMPORTANT: u8 = 3;
pub const MATCH_EMPTY: u8 = 4;

const TYPE_SCRIPT: u16 = 1 << 0;
const TYPE_IMAGE: u16 = 1 << 1;
const TYPE_STYLESHEET: u16 = 1 << 2;
const TYPE_XHR: u16 = 1 << 3;
const TYPE_SUBDOCUMENT: u16 = 1 << 4;
const TYPE_FONT: u16 = 1 << 5;
const TYPE_MEDIA: u16 = 1 << 6;
const TYPE_WEBSOCKET: u16 = 1 << 7;
const TYPE_PING: u16 = 1 << 8;
const TYPE_DOCUMENT: u16 = 1 << 9;
const TYPE_OTHER: u16 = 1 << 10;
const TYPE_POPUP: u16 = 1 << 11;

const NON_POPUP_MASK: u16 = TYPE_SCRIPT
    | TYPE_IMAGE
    | TYPE_STYLESHEET
    | TYPE_XHR
    | TYPE_SUBDOCUMENT
    | TYPE_FONT
    | TYPE_MEDIA
    | TYPE_WEBSOCKET
    | TYPE_PING
    | TYPE_DOCUMENT
    | TYPE_OTHER;

const NO_SPAN: Span = Span { start: 0, len: 0 };

#[inline]
fn fx_hash_bytes(bytes: &[u8]) -> u64 {
    use std::hash::Hasher;
    let mut h = rustc_hash::FxHasher::default();
    h.write(bytes);
    h.finish()
}

/// Compact open-addressed hash index storing indices into an existing sorted
/// `Vec<Span>` / `Vec<(Span, u32, u32)>`. Eliminates O(log N) double-indirection
/// cache misses without duplicating any key strings.
struct HashIdx {
    slots: Vec<u32>,
    mask: usize,
}

impl HashIdx {
    fn empty() -> Self {
        Self {
            slots: Vec::new(),
            mask: 0,
        }
    }

    fn build<'a, F>(len: usize, key_at: F) -> Self
    where
        F: Fn(usize) -> &'a [u8],
    {
        if len == 0 {
            return Self::empty();
        }
        let cap = (len * 2).next_power_of_two().max(8);
        let mask = cap - 1;
        let mut slots = vec![u32::MAX; cap];
        for i in 0..len {
            let mut pos = (fx_hash_bytes(key_at(i)) as usize) & mask;
            while slots[pos] != u32::MAX {
                pos = (pos + 1) & mask;
            }
            slots[pos] = i as u32;
        }
        Self { slots, mask }
    }

    #[inline]
    fn get<'a, F>(&self, target: &[u8], key_at: F) -> Option<usize>
    where
        F: Fn(usize) -> &'a [u8],
    {
        if self.slots.is_empty() {
            return None;
        }
        let mut pos = (fx_hash_bytes(target) as usize) & self.mask;
        loop {
            let slot = self.slots[pos];
            if slot == u32::MAX {
                return None;
            }
            let idx = slot as usize;
            if key_at(idx) == target {
                return Some(idx);
            }
            pos = (pos + 1) & self.mask;
        }
    }
}

#[derive(Clone, Copy, PartialEq, Eq, Hash)]
struct Span {
    start: u32,
    len: u32,
}

#[inline]
fn span_slice<'a>(arena: &'a str, sp: Span) -> &'a str {
    let s = sp.start as usize;
    let e = s + sp.len as usize;
    &arena[s..e]
}

#[derive(Clone, Copy, PartialEq, Eq, Hash)]
struct RuleOpts {
    exc: bool,
    imp: bool,
    tp: i8,
    type_inc: u16,
    type_exc: u16,
    dom_inc: Span,
    dom_exc: Span,
}

#[repr(u8)]
#[derive(Clone, Copy, PartialEq, Eq)]
enum RuleKind {
    HostOnly = 0,
    PlainSubstr = 1,
    Wildcard = 2,
    Regex = 3,
}

#[derive(Clone, Copy)]
struct CompactRule {
    pat: Span,
    opts_id: u32,
    kind: RuleKind,
    regex_slot: u32,
}

struct AcNode {
    trans_start: u32,
    trans_len: u16,
    fail: u32,
    out_start: u32,
    out_len: u32,
}

struct ByteAc {
    nodes: Vec<AcNode>,
    trans: Vec<(u8, u32)>,
    outs: Vec<u32>,
    /// O(1) lookup table for AC root (node 0); 0 means no transition (root is never a child).
    root_lut: [u32; 256],
}

impl ByteAc {
    fn build(patterns: &[(&[u8], u32)]) -> Self {
        let mut raw_next: Vec<Vec<(u8, u32)>> = vec![Vec::new()];
        let mut raw_out: Vec<Vec<u32>> = vec![Vec::new()];

        for &(bytes, rule_idx) in patterns {
            let mut node = 0usize;
            for &b in bytes {
                if let Some(&(_, child)) = raw_next[node].iter().find(|&&(k, _)| k == b) {
                    node = child as usize;
                } else {
                    let child = raw_next.len() as u32;
                    raw_next[node].push((b, child));
                    raw_next.push(Vec::new());
                    raw_out.push(Vec::new());
                    node = child as usize;
                }
            }
            raw_out[node].push(rule_idx);
        }

        let mut fail: Vec<u32> = vec![0; raw_next.len()];
        let mut queue: VecDeque<usize> = VecDeque::new();
        let mut root_lut = [0u32; 256];
        for &(b, child) in &raw_next[0] {
            root_lut[b as usize] = child;
            fail[child as usize] = 0;
            queue.push_back(child as usize);
        }
        while let Some(u) = queue.pop_front() {
            let edge_count = raw_next[u].len();
            for ei in 0..edge_count {
                let (b, v) = raw_next[u][ei];
                let mut f = fail[u];
                let target = loop {
                    if f == 0 {
                        break root_lut[b as usize];
                    }
                    if let Some(&(_, nxt)) = raw_next[f as usize].iter().find(|&&(k, _)| k == b) {
                        break nxt;
                    }
                    f = fail[f as usize];
                };
                fail[v as usize] = target;
                let t_len = raw_out[target as usize].len();
                if t_len > 0 {
                    for oi in 0..t_len {
                        let r = raw_out[target as usize][oi];
                        raw_out[v as usize].push(r);
                    }
                }
                queue.push_back(v as usize);
            }
        }

        let mut nodes = Vec::with_capacity(raw_next.len());
        let mut trans = Vec::new();
        let mut outs = Vec::new();
        for i in 0..raw_next.len() {
            let mut edges = std::mem::take(&mut raw_next[i]);
            edges.sort_unstable_by_key(|&(b, _)| b);
            let trans_start = trans.len() as u32;
            let trans_len = edges.len().min(u16::MAX as usize) as u16;
            trans.extend_from_slice(&edges[..trans_len as usize]);

            let out_start = outs.len() as u32;
            let out_slice = &raw_out[i];
            let out_len = out_slice.len() as u32;
            outs.extend_from_slice(out_slice);

            nodes.push(AcNode {
                trans_start,
                trans_len,
                fail: fail[i],
                out_start,
                out_len,
            });
        }
        trans.shrink_to_fit();
        outs.shrink_to_fit();
        Self {
            nodes,
            trans,
            outs,
            root_lut,
        }
    }

    #[inline]
    fn step(&self, node_idx: u32, b: u8) -> Option<u32> {
        if node_idx == 0 {
            let nxt = self.root_lut[b as usize];
            return if nxt != 0 { Some(nxt) } else { None };
        }
        let node = &self.nodes[node_idx as usize];
        let s = node.trans_start as usize;
        let e = s + node.trans_len as usize;
        let slice = &self.trans[s..e];
        if slice.len() <= 8 {
            slice.iter().find(|&&(k, _)| k == b).map(|&(_, v)| v)
        } else {
            slice.binary_search_by_key(&b, |&(k, _)| k).ok().map(|i| slice[i].1)
        }
    }

    /// Zero-allocation Aho-Corasick scan. Calls `on_hit(rule_idx)` for each match;
    /// stops immediately if `on_hit` returns `true` (early exit).
    #[inline]
    fn scan_each<F: FnMut(u32) -> bool>(&self, text: &[u8], mut on_hit: F) -> bool {
        let mut node = 0u32;
        for &b in text {
            loop {
                if node == 0 {
                    node = self.root_lut[b as usize];
                    break;
                }
                if let Some(nxt) = self.step(node, b) {
                    node = nxt;
                    break;
                }
                node = self.nodes[node as usize].fail;
            }
            let n = &self.nodes[node as usize];
            if n.out_len > 0 {
                let s = n.out_start as usize;
                let e = s + n.out_len as usize;
                for &rule_idx in &self.outs[s..e] {
                    if on_hit(rule_idx) {
                        return true;
                    }
                }
            }
        }
        false
    }
}

pub struct NetMatcher {
    arena: String,
    h1_hosts: Vec<Span>,
    h1_idx: HashIdx,
    h3_hosts: Vec<Span>,
    h3_idx: HashIdx,
    hx_hosts: Vec<Span>,
    hx_idx: HashIdx,
    ho_map: Vec<(Span, u32, u32)>,
    ho_idx: HashIdx,
    hp_map: Vec<(Span, u32, u32)>,
    hp_idx: HashIdx,
    tk_map: Vec<(Span, u32, u32)>,
    tk_idx: HashIdx,
    min_tk_len: usize,
    max_tk_len: usize,
    rule_indices: Vec<u32>,
    fallback_rules: Vec<u32>,
    rules: Vec<CompactRule>,
    opts: Vec<RuleOpts>,
    regex_cache: Box<[OnceLock<Option<Regex>>]>,
    fallback_ac: Option<ByteAc>,
    has_token_exceptions: bool,
    has_token_important: bool,
    rule_count: usize,
}

impl Default for NetMatcher {
    fn default() -> Self {
        Self::empty()
    }
}

struct ArenaBuilder {
    buf: String,
    index: FxHashMap<String, Span>,
}

impl ArenaBuilder {
    fn new(cap: usize) -> Self {
        Self {
            buf: String::with_capacity(cap),
            index: FxHashMap::default(),
        }
    }

    fn intern(&mut self, s: &str) -> Span {
        if s.is_empty() {
            return NO_SPAN;
        }
        if let Some(&sp) = self.index.get(s) {
            return sp;
        }
        let start = self.buf.len() as u32;
        self.buf.push_str(s);
        let len = s.len() as u32;
        let sp = Span { start, len };
        self.index.insert(s.to_string(), sp);
        sp
    }

    fn finish(mut self) -> String {
        drop(self.index);
        self.buf.shrink_to_fit();
        self.buf
    }
}

fn pack_sorted_map(
    arena: &str,
    map: FxHashMap<Span, Vec<u32>>,
    rule_indices: &mut Vec<u32>,
) -> Vec<(Span, u32, u32)> {
    let mut entries: Vec<(Span, u32, u32)> = Vec::with_capacity(map.len());
    for (key, list) in map {
        let start = rule_indices.len() as u32;
        let len = list.len() as u32;
        rule_indices.extend_from_slice(&list);
        entries.push((key, start, len));
    }
    entries.sort_unstable_by(|a, b| span_slice(arena, a.0).cmp(span_slice(arena, b.0)));
    entries.shrink_to_fit();
    entries
}

fn sort_dedup_hosts(arena: &str, mut hosts: Vec<Span>) -> Vec<Span> {
    hosts.sort_unstable_by(|&a, &b| span_slice(arena, a).cmp(span_slice(arena, b)));
    hosts.dedup_by(|a, b| span_slice(arena, *a) == span_slice(arena, *b));
    hosts.shrink_to_fit();
    hosts
}

#[inline]
fn host_in_idx(arena: &str, hosts: &[Span], idx: &HashIdx, target: &str) -> bool {
    idx.get(target.as_bytes(), |i| span_slice(arena, hosts[i]).as_bytes())
        .is_some()
}

#[inline]
fn lookup_idx_rules<'a>(
    arena: &str,
    map: &[(Span, u32, u32)],
    idx: &HashIdx,
    rule_indices: &'a [u32],
    target: &str,
) -> Option<(usize, &'a [u32])> {
    let pos = idx.get(target.as_bytes(), |i| span_slice(arena, map[i].0).as_bytes())?;
    let (_, start, len) = map[pos];
    let s = start as usize;
    let e = s + len as usize;
    Some((pos, &rule_indices[s..e]))
}

#[inline]
fn map_resource_type_bit(type_str: &str) -> u16 {
    match type_str {
        "script" => TYPE_SCRIPT,
        "image" | "imageset" => TYPE_IMAGE,
        "stylesheet" => TYPE_STYLESHEET,
        "xmlhttprequest" | "fetch" => TYPE_XHR,
        "sub_frame" => TYPE_SUBDOCUMENT,
        "font" => TYPE_FONT,
        "media" => TYPE_MEDIA,
        "websocket" => TYPE_WEBSOCKET,
        "ping" | "beacon" => TYPE_PING,
        "main_frame" => TYPE_DOCUMENT,
        _ => TYPE_OTHER,
    }
}

fn base_domain(host: &str) -> &str {
    let host = host.trim_end_matches('.');
    let host = host
        .strip_prefix('[')
        .and_then(|s| s.strip_suffix(']'))
        .unwrap_or(host);
    if host.is_empty() {
        return "";
    }
    if host.parse::<std::net::IpAddr>().is_ok() {
        return host;
    }
    let Some(last_dot) = host.rfind('.') else {
        return host;
    };
    if last_dot == 0 {
        return host;
    }
    let Some(prev_dot) = host[..last_dot].rfind('.') else {
        return host;
    };
    let sld_start = prev_dot + 1;
    let tld = &host[last_dot + 1..];
    let is_two_level = matches!(
        &host[sld_start..last_dot],
        "co" | "com" | "org" | "net" | "ac" | "go" | "sch" | "or" | "my" | "edu" | "gov" | "web" | "biz"
    );
    if tld.len() == 2 && is_two_level {
        match host[..prev_dot].rfind('.') {
            Some(prev2_dot) => &host[prev2_dot + 1..],
            None => host,
        }
    } else {
        &host[sld_start..]
    }
}

fn host_matches_domain_field(origin_host: &str, pipe_list: &str) -> bool {
    if origin_host.is_empty() || pipe_list.is_empty() {
        return false;
    }
    let mut candidate = origin_host;
    while !candidate.is_empty() {
        let dot = candidate.find('.');
        let label = dot.map(|d| if d > 0 { Some(&candidate[..d]) } else { None }).flatten();
        for entry in pipe_list.split('|') {
            if entry.is_empty() {
                continue;
            }
            if entry == candidate {
                return true;
            }
            if let (Some(lbl), Some(prefix)) = (label, entry.strip_suffix(".*")) {
                if prefix == lbl {
                    return true;
                }
            }
        }
        match dot {
            Some(d) => candidate = &candidate[d + 1..],
            None => break,
        }
    }
    false
}

#[inline]
fn is_sep_byte(b: u8) -> bool {
    !(b.is_ascii_alphanumeric() || b == b'_' || b == b'-' || b == b'.' || b == b'%')
}

fn wildcard_match_at(pat: &[u8], text: &[u8], anchor_end: bool) -> bool {
    let mut pi = 0usize;
    let mut ti = 0usize;
    let mut star_pi: Option<usize> = None;
    let mut star_ti = 0usize;

    loop {
        if pi < pat.len() && pat[pi] == b'*' {
            while pi < pat.len() && pat[pi] == b'*' {
                pi += 1;
            }
            star_pi = Some(pi);
            star_ti = ti;
            continue;
        }
        if pi < pat.len() && ti < text.len() {
            let pb = pat[pi];
            if pb == b'^' {
                if is_sep_byte(text[ti]) {
                    pi += 1;
                    ti += 1;
                    continue;
                }
            } else if pb == text[ti] {
                pi += 1;
                ti += 1;
                continue;
            }
        } else if pi < pat.len() && pat[pi] == b'^' && ti == text.len() {
            // ABP `^` also matches end-of-input (`$`).
            pi += 1;
            continue;
        } else if pi == pat.len() && (!anchor_end || ti == text.len()) {
            return true;
        }

        if let Some(sp) = star_pi {
            if star_ti < text.len() {
                star_ti += 1;
                ti = star_ti;
                pi = sp;
                continue;
            }
        }
        return false;
    }
}

fn matches_abp_wildcard(pattern: &str, lower_url: &str) -> bool {
    let (anchor_domain, anchor_start, body) = if let Some(b) = pattern.strip_prefix("||") {
        (true, false, b)
    } else if let Some(b) = pattern.strip_prefix('|') {
        (false, true, b)
    } else {
        (false, false, pattern)
    };
    let (anchor_end, body) = if let Some(b) = body.strip_suffix('|') {
        (true, b)
    } else {
        (false, body)
    };

    let pat = body.as_bytes();
    let text = lower_url.as_bytes();

    if anchor_domain {
        let scheme_len = if text.starts_with(b"https://") {
            8
        } else if text.starts_with(b"http://") {
            7
        } else if text.starts_with(b"wss://") {
            6
        } else if text.starts_with(b"ws://") {
            5
        } else {
            return false;
        };
        let auth_end = text[scheme_len..]
            .iter()
            .position(|&b| b == b'/' || b == b'?' || b == b'#')
            .map(|i| scheme_len + i)
            .unwrap_or(text.len());
        if wildcard_match_at(pat, &text[scheme_len..], anchor_end) {
            return true;
        }
        for i in (scheme_len + 1)..auth_end {
            if text[i - 1] == b'.' && (i - 1) > scheme_len {
                if wildcard_match_at(pat, &text[i..], anchor_end) {
                    return true;
                }
            }
        }
        return false;
    }

    if anchor_start || pat.first() == Some(&b'*') {
        return wildcard_match_at(pat, text, anchor_end);
    }

    // Unanchored: find literal prefix before first `*`/`^` to skip non-matching offsets fast.
    let prefix_end = pat
        .iter()
        .position(|&b| b == b'*' || b == b'^')
        .unwrap_or(pat.len());
    if prefix_end == 0 {
        for start in 0..=text.len() {
            if wildcard_match_at(pat, &text[start..], anchor_end) {
                return true;
            }
        }
        return false;
    }
    let first = pat[0];
    let mut start = 0usize;
    while start + prefix_end <= text.len() {
        let Some(rel) = text[start..text.len() - prefix_end + 1]
            .iter()
            .position(|&b| b == first)
        else {
            break;
        };
        let pos = start + rel;
        if &text[pos..pos + prefix_end] == &pat[..prefix_end]
            && wildcard_match_at(pat, &text[pos..], anchor_end)
        {
            return true;
        }
        start = pos + 1;
    }
    false
}

#[inline]
fn to_lower_cow(s: &str) -> Cow<'_, str> {
    if !s.bytes().any(|b| b.is_ascii_uppercase()) {
        return Cow::Borrowed(s);
    }
    if s.is_ascii() {
        Cow::Owned(s.to_ascii_lowercase())
    } else {
        Cow::Owned(s.to_lowercase())
    }
}

impl NetMatcher {
    pub fn empty() -> Self {
        Self {
            arena: String::new(),
            h1_hosts: Vec::new(),
            h1_idx: HashIdx::empty(),
            h3_hosts: Vec::new(),
            h3_idx: HashIdx::empty(),
            hx_hosts: Vec::new(),
            hx_idx: HashIdx::empty(),
            ho_map: Vec::new(),
            ho_idx: HashIdx::empty(),
            hp_map: Vec::new(),
            hp_idx: HashIdx::empty(),
            tk_map: Vec::new(),
            tk_idx: HashIdx::empty(),
            min_tk_len: usize::MAX,
            max_tk_len: 0,
            rule_indices: Vec::new(),
            fallback_rules: Vec::new(),
            rules: Vec::new(),
            opts: Vec::new(),
            regex_cache: Vec::new().into_boxed_slice(),
            fallback_ac: None,
            has_token_exceptions: false,
            has_token_important: false,
            rule_count: 0,
        }
    }

    pub fn is_empty(&self) -> bool {
        self.rule_count == 0
    }

    pub fn rule_count(&self) -> usize {
        self.rule_count
    }

    pub fn from_tsv(tsv: &str) -> Self {
        if tsv.is_empty() {
            return Self::empty();
        }
        let mut arena_b = ArenaBuilder::new((tsv.len() / 2).max(1024));
        let mut h1_hosts = Vec::new();
        let mut h3_hosts = Vec::new();
        let mut hx_hosts = Vec::new();
        let mut ho_map: FxHashMap<Span, Vec<u32>> = FxHashMap::default();
        let mut hp_map: FxHashMap<Span, Vec<u32>> = FxHashMap::default();
        let mut tk_map: FxHashMap<Span, Vec<u32>> = FxHashMap::default();
        let mut fallback_rules: Vec<u32> = Vec::new();
        let mut rules: Vec<CompactRule> = Vec::new();
        let mut opts_vec: Vec<RuleOpts> = Vec::new();
        let mut opts_map: FxHashMap<RuleOpts, u32> = FxHashMap::default();
        let mut regex_count: u32 = 0;
        let mut has_token_exceptions = false;
        let mut has_token_important = false;
        let mut rule_count = 0usize;

        let mut intern_opts = |o: RuleOpts| -> u32 {
            if let Some(&id) = opts_map.get(&o) {
                return id;
            }
            let id = opts_vec.len() as u32;
            opts_vec.push(o);
            opts_map.insert(o, id);
            id
        };

        let mut section = "";
        for line in tsv.split('\n') {
            if line.is_empty() {
                continue;
            }
            if line.as_bytes()[0] == b'@' {
                section = line;
                continue;
            }
            match section {
                "@H1" => {
                    h1_hosts.push(arena_b.intern(line));
                    rule_count += 1;
                }
                "@H3" => {
                    h3_hosts.push(arena_b.intern(line));
                    rule_count += 1;
                }
                "@HX" => {
                    hx_hosts.push(arena_b.intern(line));
                    rule_count += 1;
                }
                "@HO" => {
                    let mut p = line.split('\t');
                    let (Some(host), Some(exc), Some(imp), Some(tp), Some(ti), Some(te), Some(di), Some(de)) = (
                        p.next(), p.next(), p.next(), p.next(), p.next(), p.next(), p.next(), p.next(),
                    ) else {
                        continue;
                    };
                    let o = RuleOpts {
                        exc: exc == "1",
                        imp: imp == "1",
                        tp: tp.parse::<i8>().unwrap_or(-1),
                        type_inc: ti.parse::<u16>().unwrap_or(0),
                        type_exc: te.parse::<u16>().unwrap_or(0),
                        dom_inc: arena_b.intern(di),
                        dom_exc: arena_b.intern(de),
                    };
                    let opts_id = intern_opts(o);
                    let host_sp = arena_b.intern(host);
                    let ridx = rules.len() as u32;
                    rules.push(CompactRule {
                        pat: NO_SPAN,
                        opts_id,
                        kind: RuleKind::HostOnly,
                        regex_slot: u32::MAX,
                    });
                    ho_map.entry(host_sp).or_default().push(ridx);
                    rule_count += 1;
                }
                "@HP" => {
                    let mut p = line.split('\t');
                    let (
                        Some(host),
                        Some(pat),
                        Some(exc),
                        Some(imp),
                        Some(tp),
                        Some(ti),
                        Some(te),
                        Some(di),
                        Some(de),
                    ) = (
                        p.next(), p.next(), p.next(), p.next(), p.next(), p.next(), p.next(), p.next(),
                        p.next(),
                    )
                    else {
                        continue;
                    };
                    let o = RuleOpts {
                        exc: exc == "1",
                        imp: imp == "1",
                        tp: tp.parse::<i8>().unwrap_or(-1),
                        type_inc: ti.parse::<u16>().unwrap_or(0),
                        type_exc: te.parse::<u16>().unwrap_or(0),
                        dom_inc: arena_b.intern(di),
                        dom_exc: arena_b.intern(de),
                    };
                    let opts_id = intern_opts(o);
                    let host_sp = arena_b.intern(host);
                    let pat_sp = arena_b.intern(pat);
                    let kind = if pat.contains('*') || pat.contains('^') || pat.contains('|') {
                        RuleKind::Wildcard
                    } else {
                        RuleKind::PlainSubstr
                    };
                    let ridx = rules.len() as u32;
                    rules.push(CompactRule {
                        pat: pat_sp,
                        opts_id,
                        kind,
                        regex_slot: u32::MAX,
                    });
                    hp_map.entry(host_sp).or_default().push(ridx);
                    rule_count += 1;
                }
                "@TK" => {
                    let mut p = line.split('\t');
                    let (
                        Some(token),
                        Some(pat),
                        Some(is_re),
                        Some(exc),
                        Some(imp),
                        Some(tp),
                        Some(ti),
                        Some(te),
                        Some(di),
                        Some(de),
                    ) = (
                        p.next(), p.next(), p.next(), p.next(), p.next(), p.next(), p.next(), p.next(),
                        p.next(), p.next(),
                    )
                    else {
                        continue;
                    };
                    let is_regex = is_re == "1";
                    let o = RuleOpts {
                        exc: exc == "1",
                        imp: imp == "1",
                        tp: tp.parse::<i8>().unwrap_or(-1),
                        type_inc: ti.parse::<u16>().unwrap_or(0),
                        type_exc: te.parse::<u16>().unwrap_or(0),
                        dom_inc: arena_b.intern(di),
                        dom_exc: arena_b.intern(de),
                    };
                    if o.exc {
                        has_token_exceptions = true;
                    }
                    if o.imp {
                        has_token_important = true;
                    }
                    let opts_id = intern_opts(o);
                    let pat_sp = arena_b.intern(pat);
                    let (kind, regex_slot) = if is_regex {
                        let slot = regex_count;
                        regex_count += 1;
                        (RuleKind::Regex, slot)
                    } else if pat.contains('*') || pat.contains('^') || pat.contains('|') {
                        (RuleKind::Wildcard, u32::MAX)
                    } else {
                        (RuleKind::PlainSubstr, u32::MAX)
                    };
                    let ridx = rules.len() as u32;
                    rules.push(CompactRule {
                        pat: pat_sp,
                        opts_id,
                        kind,
                        regex_slot,
                    });
                    if token.is_empty() {
                        fallback_rules.push(ridx);
                    } else {
                        let tok_sp = arena_b.intern(token);
                        tk_map.entry(tok_sp).or_default().push(ridx);
                    }
                    rule_count += 1;
                }
                _ => {}
            }
        }

        drop(opts_map);
        let arena = arena_b.finish();
        let h1_hosts = sort_dedup_hosts(&arena, h1_hosts);
        let h3_hosts = sort_dedup_hosts(&arena, h3_hosts);
        let hx_hosts = sort_dedup_hosts(&arena, hx_hosts);

        let mut rule_indices: Vec<u32> = Vec::new();
        let ho_map = pack_sorted_map(&arena, ho_map, &mut rule_indices);
        let hp_map = pack_sorted_map(&arena, hp_map, &mut rule_indices);
        let tk_map = pack_sorted_map(&arena, tk_map, &mut rule_indices);
        let h1_idx = HashIdx::build(h1_hosts.len(), |i| span_slice(&arena, h1_hosts[i]).as_bytes());
        let h3_idx = HashIdx::build(h3_hosts.len(), |i| span_slice(&arena, h3_hosts[i]).as_bytes());
        let hx_idx = HashIdx::build(hx_hosts.len(), |i| span_slice(&arena, hx_hosts[i]).as_bytes());
        let ho_idx = HashIdx::build(ho_map.len(), |i| span_slice(&arena, ho_map[i].0).as_bytes());
        let hp_idx = HashIdx::build(hp_map.len(), |i| span_slice(&arena, hp_map[i].0).as_bytes());
        let tk_idx = HashIdx::build(tk_map.len(), |i| span_slice(&arena, tk_map[i].0).as_bytes());
        let mut min_tk_len = usize::MAX;
        let mut max_tk_len = 0usize;
        for &(sp, _, _) in &tk_map {
            let l = sp.len as usize;
            if l < min_tk_len {
                min_tk_len = l;
            }
            if l > max_tk_len {
                max_tk_len = l;
            }
        }
        rule_indices.shrink_to_fit();
        rules.shrink_to_fit();
        opts_vec.shrink_to_fit();

        let plain_fallbacks: Vec<(&[u8], u32)> = fallback_rules
            .iter()
            .filter_map(|&ridx| {
                let r = &rules[ridx as usize];
                if r.kind == RuleKind::PlainSubstr && r.pat.len > 0 {
                    Some((span_slice(&arena, r.pat).as_bytes(), ridx))
                } else {
                    None
                }
            })
            .collect();
        let fallback_ac = if plain_fallbacks.len() >= 32 {
            // AC covers all non-empty PlainSubstr fallbacks; retain only non-AC rules in fallback_rules.
            fallback_rules.retain(|&ridx| {
                let r = &rules[ridx as usize];
                !(r.kind == RuleKind::PlainSubstr && r.pat.len > 0)
            });
            Some(ByteAc::build(&plain_fallbacks))
        } else {
            None
        };
        fallback_rules.shrink_to_fit();

        let regex_cache: Box<[OnceLock<Option<Regex>>]> = (0..regex_count as usize)
            .map(|_| OnceLock::new())
            .collect();

        Self {
            arena,
            h1_hosts,
            h1_idx,
            h3_hosts,
            h3_idx,
            hx_hosts,
            hx_idx,
            ho_map,
            ho_idx,
            hp_map,
            hp_idx,
            tk_map,
            tk_idx,
            min_tk_len,
            max_tk_len,
            rule_indices,
            fallback_rules,
            rules,
            opts: opts_vec,
            regex_cache,
            fallback_ac,
            has_token_exceptions,
            has_token_important,
            rule_count,
        }
    }

    #[inline]
    fn matches_rule_options(
        &self,
        o: &RuleOpts,
        req_type_bit: u16,
        is_main_frame: bool,
        is_third_party: bool,
        origin_host: &str,
    ) -> bool {
        if o.tp == 1 && !is_third_party {
            return false;
        }
        if o.tp == 0 && is_third_party {
            return false;
        }
        if is_main_frame {
            if o.exc {
                if (o.type_exc & TYPE_DOCUMENT) != 0 {
                    return false;
                }
                if o.type_inc != 0 && (o.type_inc & TYPE_DOCUMENT) == 0 {
                    return false;
                }
            } else {
                // On main_frame navigation, only evaluate explicit cross-origin $popup rules.
                if (o.type_inc & TYPE_POPUP) == 0 || !is_third_party || origin_host.is_empty() {
                    return false;
                }
            }
        } else {
            let eff_inc = o.type_inc & NON_POPUP_MASK;
            if eff_inc != 0 && (eff_inc & req_type_bit) == 0 {
                return false;
            }
            if o.type_inc != 0 && eff_inc == 0 && (o.type_inc & TYPE_POPUP) != 0 {
                return false;
            }
            if o.type_exc != 0 && (o.type_exc & req_type_bit) != 0 {
                return false;
            }
        }
        if o.dom_inc.len > 0 && !host_matches_domain_field(origin_host, span_slice(&self.arena, o.dom_inc)) {
            return false;
        }
        if o.dom_exc.len > 0 && host_matches_domain_field(origin_host, span_slice(&self.arena, o.dom_exc)) {
            return false;
        }
        true
    }

    fn matches_regex(&self, rule: &CompactRule, lower_url: &str) -> bool {
        let slot = rule.regex_slot as usize;
        let Some(cell) = self.regex_cache.get(slot) else {
            return false;
        };
        let compiled = cell.get_or_init(|| {
            let pat = span_slice(&self.arena, rule.pat);
            let mut expr = String::with_capacity(pat.len() + 4);
            expr.push_str("(?i)");
            expr.push_str(pat);
            Regex::new(&expr).ok()
        });
        compiled.as_ref().is_some_and(|re| re.is_match(lower_url))
    }

    #[inline]
    fn matches_rule_pattern(&self, rule: &CompactRule, lower_url: &str) -> bool {
        match rule.kind {
            RuleKind::HostOnly => true,
            RuleKind::PlainSubstr => lower_url.contains(span_slice(&self.arena, rule.pat)),
            RuleKind::Wildcard => matches_abp_wildcard(span_slice(&self.arena, rule.pat), lower_url),
            RuleKind::Regex => self.matches_regex(rule, lower_url),
        }
    }

    pub fn match_request(
        &self,
        raw_url: &str,
        req_host: &str,
        origin_host: &str,
        req_type: &str,
    ) -> u8 {
        if self.rule_count == 0 {
            return MATCH_EMPTY;
        }
        if req_host.is_empty() {
            return MATCH_NONE;
        }
        let req_host_l = to_lower_cow(req_host);
        let origin_host_l = to_lower_cow(origin_host);
        let req_host_s = req_host_l.as_ref();
        let origin_host_s = origin_host_l.as_ref();

        let req_type_bit = map_resource_type_bit(req_type);
        let is_main_frame = req_type == "main_frame";
        let is_third_party =
            !origin_host_s.is_empty() && base_domain(req_host_s) != base_domain(origin_host_s);

        let mut matched_block = false;
        let mut matched_exception = false;
        let mut lower_url: Option<Cow<'_, str>> = None;

        // 1. Walk host subdomains against H1 / H3 / HX / HO / HP
        let mut candidate = req_host_s;
        while !candidate.is_empty() {
            if !is_main_frame {
                if !matched_exception && host_in_idx(&self.arena, &self.hx_hosts, &self.hx_idx, candidate) {
                    matched_exception = true;
                }
                if !matched_block {
                    if host_in_idx(&self.arena, &self.h1_hosts, &self.h1_idx, candidate) {
                        matched_block = true;
                    } else if is_third_party
                        && host_in_idx(&self.arena, &self.h3_hosts, &self.h3_idx, candidate)
                    {
                        matched_block = true;
                    }
                }
            }

            if let Some((_, indices)) = lookup_idx_rules(
                &self.arena,
                &self.ho_map,
                &self.ho_idx,
                &self.rule_indices,
                candidate,
            ) {
                for &ridx in indices {
                    let r = &self.rules[ridx as usize];
                    let o = &self.opts[r.opts_id as usize];
                    if (o.exc && matched_exception) || (!o.exc && !o.imp && matched_block) {
                        continue;
                    }
                    if !self.matches_rule_options(
                        o,
                        req_type_bit,
                        is_main_frame,
                        is_third_party,
                        origin_host_s,
                    ) {
                        continue;
                    }
                    if o.exc {
                        matched_exception = true;
                    } else if o.imp {
                        return MATCH_BLOCK_IMPORTANT;
                    } else {
                        matched_block = true;
                    }
                }
            }

            if let Some((_, indices)) = lookup_idx_rules(
                &self.arena,
                &self.hp_map,
                &self.hp_idx,
                &self.rule_indices,
                candidate,
            ) {
                let lu = lower_url.get_or_insert_with(|| to_lower_cow(raw_url));
                let lu_s = lu.as_ref();
                for &ridx in indices {
                    let r = &self.rules[ridx as usize];
                    let o = &self.opts[r.opts_id as usize];
                    if (o.exc && matched_exception) || (!o.exc && !o.imp && matched_block) {
                        continue;
                    }
                    if !self.matches_rule_options(
                        o,
                        req_type_bit,
                        is_main_frame,
                        is_third_party,
                        origin_host_s,
                    ) {
                        continue;
                    }
                    if self.matches_rule_pattern(r, lu_s) {
                        if o.exc {
                            matched_exception = true;
                        } else if o.imp {
                            return MATCH_BLOCK_IMPORTANT;
                        } else {
                            matched_block = true;
                        }
                    }
                }
            }

            match candidate.find('.') {
                Some(dot) => candidate = &candidate[dot + 1..],
                None => break,
            }
        }

        if matched_block && !matched_exception && !self.has_token_exceptions {
            return MATCH_BLOCK;
        }
        if matched_exception && !self.has_token_important {
            return MATCH_ALLOW;
        }

        // 2. Token-indexed general rules (zero-alloc stack dedup on hitting buckets)
        if !self.tk_map.is_empty() {
            let lu = lower_url.get_or_insert_with(|| to_lower_cow(raw_url));
            let lu_s = lu.as_ref();
            let bytes = lu_s.as_bytes();
            let mut seen_stack = [u32::MAX; 8];
            let mut seen_stack_len = 0usize;
            let mut seen_overflow: Option<Vec<u32>> = None;
            let mut i = 0usize;
            while i < bytes.len() {
                if bytes[i].is_ascii_lowercase() || bytes[i].is_ascii_digit() {
                    let start = i;
                    while i < bytes.len()
                        && (bytes[i].is_ascii_lowercase() || bytes[i].is_ascii_digit())
                    {
                        i += 1;
                    }
                    let tlen = i - start;
                    if tlen >= self.min_tk_len && tlen <= self.max_tk_len {
                        let tok = &lu_s[start..i];
                        if let Some((bidx, indices)) = lookup_idx_rules(
                            &self.arena,
                            &self.tk_map,
                            &self.tk_idx,
                            &self.rule_indices,
                            tok,
                        ) {
                            let bidx_u32 = bidx as u32;
                            let already = seen_stack[..seen_stack_len].contains(&bidx_u32)
                                || seen_overflow.as_ref().is_some_and(|v| v.contains(&bidx_u32));
                            if !already {
                                if seen_stack_len < seen_stack.len() {
                                    seen_stack[seen_stack_len] = bidx_u32;
                                    seen_stack_len += 1;
                                } else {
                                    seen_overflow.get_or_insert_with(Vec::new).push(bidx_u32);
                                }
                                for &ridx in indices {
                                    let r = &self.rules[ridx as usize];
                                    let o = &self.opts[r.opts_id as usize];
                                    if (o.exc && matched_exception)
                                        || (!o.exc && !o.imp && matched_block)
                                    {
                                        continue;
                                    }
                                    if !self.matches_rule_options(
                                        o,
                                        req_type_bit,
                                        is_main_frame,
                                        is_third_party,
                                        origin_host_s,
                                    ) {
                                        continue;
                                    }
                                    if self.matches_rule_pattern(r, lu_s) {
                                        if o.exc {
                                            if !self.has_token_important {
                                                return MATCH_ALLOW;
                                            }
                                            matched_exception = true;
                                        } else if o.imp {
                                            return MATCH_BLOCK_IMPORTANT;
                                        } else {
                                            matched_block = true;
                                        }
                                    }
                                }
                            }
                        }
                    }
                } else {
                    i += 1;
                }
            }
        }

        // 3. Fallback rules (zero-alloc Aho-Corasick for plain substrings + non-AC rules)
        if self.fallback_ac.is_some() || !self.fallback_rules.is_empty() {
            let lu = lower_url.get_or_insert_with(|| to_lower_cow(raw_url));
            let lu_s = lu.as_ref();
            let bytes = lu_s.as_bytes();
            if let Some(ref ac) = self.fallback_ac {
                let mut early_result: Option<u8> = None;
                let exited = ac.scan_each(bytes, |ridx| {
                    let r = &self.rules[ridx as usize];
                    let o = &self.opts[r.opts_id as usize];
                    if (o.exc && matched_exception) || (!o.exc && !o.imp && matched_block) {
                        return false;
                    }
                    if !self.matches_rule_options(
                        o,
                        req_type_bit,
                        is_main_frame,
                        is_third_party,
                        origin_host_s,
                    ) {
                        return false;
                    }
                    if o.exc {
                        if !self.has_token_important {
                            early_result = Some(MATCH_ALLOW);
                            return true;
                        }
                        matched_exception = true;
                    } else if o.imp {
                        early_result = Some(MATCH_BLOCK_IMPORTANT);
                        return true;
                    } else {
                        matched_block = true;
                    }
                    false
                });
                if exited {
                    if let Some(code) = early_result {
                        return code;
                    }
                }
            }
            for &ridx in &self.fallback_rules {
                let r = &self.rules[ridx as usize];
                let o = &self.opts[r.opts_id as usize];
                if (o.exc && matched_exception) || (!o.exc && !o.imp && matched_block) {
                    continue;
                }
                if !self.matches_rule_options(
                    o,
                    req_type_bit,
                    is_main_frame,
                    is_third_party,
                    origin_host_s,
                ) {
                    continue;
                }
                if self.matches_rule_pattern(r, lu_s) {
                    if o.exc {
                        if !self.has_token_important {
                            return MATCH_ALLOW;
                        }
                        matched_exception = true;
                    } else if o.imp {
                        return MATCH_BLOCK_IMPORTANT;
                    } else {
                        matched_block = true;
                    }
                }
            }
        }

        if matched_exception {
            MATCH_ALLOW
        } else if matched_block {
            MATCH_BLOCK
        } else {
            MATCH_NONE
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::abp_engine::parse_and_compile;

    fn matcher_for(rules: &str) -> NetMatcher {
        let compiled = parse_and_compile(&[("test".to_string(), rules.to_string())], "t");
        NetMatcher::from_tsv(&compiled.compiled_network_tsv)
    }

    #[test]
    fn matches_h1_h3_hx_and_precedence() {
        let m = matcher_for(
            "||ads.example.com^\n\
             ||tracker.net^$third-party\n\
             @@||allowed.ads.example.com^\n\
             ||force.ads.example.com^$important\n",
        );
        assert_eq!(
            m.match_request("https://ads.example.com/a.js", "ads.example.com", "ads.example.com", "script"),
            MATCH_BLOCK
        );
        assert_eq!(
            m.match_request("https://sub.ads.example.com/a.js", "sub.ads.example.com", "site.org", "script"),
            MATCH_BLOCK
        );
        assert_eq!(
            m.match_request("https://tracker.net/p.gif", "tracker.net", "tracker.net", "image"),
            MATCH_NONE
        );
        assert_eq!(
            m.match_request("https://tracker.net/p.gif", "tracker.net", "site.org", "image"),
            MATCH_BLOCK
        );
        assert_eq!(
            m.match_request("https://allowed.ads.example.com/a.js", "allowed.ads.example.com", "site.org", "script"),
            MATCH_ALLOW
        );
        assert_eq!(
            m.match_request("https://force.ads.example.com/a.js", "force.ads.example.com", "site.org", "script"),
            MATCH_BLOCK_IMPORTANT
        );
        // Subresource exception must not apply to main_frame.
        assert_eq!(
            m.match_request("https://allowed.ads.example.com/", "allowed.ads.example.com", "site.org", "main_frame"),
            MATCH_NONE
        );
    }

    #[test]
    fn matches_ho_hp_tk_regex_and_domain_wildcards() {
        let m = matcher_for(
            "||cdn.site.com/ads/*$script,domain=otakudesu.*|~trusted.org\n\
             ||pop.evil.com^$popup\n\
             /\\/banner-\\d+\\.js/$script\n\
             *trackpx*\n",
        );
        assert_eq!(
            m.match_request("https://cdn.site.com/ads/v1.js", "cdn.site.com", "otakudesu.cloud", "script"),
            MATCH_BLOCK
        );
        assert_eq!(
            m.match_request("https://cdn.site.com/ads/v1.js", "cdn.site.com", "otakudesu.cloud", "image"),
            MATCH_NONE
        );
        assert_eq!(
            m.match_request("https://cdn.site.com/ads/v1.js", "cdn.site.com", "other.org", "script"),
            MATCH_NONE
        );
        // $popup blocks cross-origin main_frame only.
        assert_eq!(
            m.match_request("https://pop.evil.com/", "pop.evil.com", "site.org", "main_frame"),
            MATCH_BLOCK
        );
        assert_eq!(
            m.match_request("https://pop.evil.com/", "pop.evil.com", "pop.evil.com", "main_frame"),
            MATCH_NONE
        );
        assert_eq!(
            m.match_request("https://pop.evil.com/x.js", "pop.evil.com", "site.org", "script"),
            MATCH_NONE
        );
        assert_eq!(
            m.match_request("https://example.com/static/banner-42.js", "example.com", "site.org", "script"),
            MATCH_BLOCK
        );
        assert_eq!(
            m.match_request("https://example.com/a/TRACKPX/b", "example.com", "site.org", "image"),
            MATCH_BLOCK
        );
    }

    #[test]
    fn wildcard_and_two_level_tld_helpers() {
        assert!(matches_abp_wildcard("||ads.com^", "https://sub.ads.com/x"));
        assert!(matches_abp_wildcard("||ads.com^", "https://ads.com"));
        assert!(matches_abp_wildcard("||ads.com^", "wss://ws.ads.com/sock"));
        assert!(matches_abp_wildcard("||ads.com^", "ws://ads.com/sock"));
        assert!(!matches_abp_wildcard("||ads.com^", "https://ads.com.evil.com/"));
        assert!(matches_abp_wildcard("|https://foo.*/bar|", "https://foo.bar/bar"));
        assert!(!matches_abp_wildcard("|https://foo.*/bar|", "https://foo.bar/bar?x"));
        assert_eq!(base_domain("sub.example.co.id"), "example.co.id");
        assert_eq!(base_domain("a.b.example.com"), "example.com");
        assert_eq!(base_domain("a.b.example.com."), "example.com");
        assert_eq!(base_domain("[::1]"), "::1");
    }

    #[test]
    fn ac_fallback_matches_more_than_32_plain_rules() {
        let mut s = String::new();
        for i in 0..40 {
            s.push_str(&format!("cdn_{i:02}\n"));
        }
        let m = matcher_for(&s);
        assert!(m.fallback_ac.is_some());
        assert_eq!(
            m.match_request("https://example.com/x/cdn_17/a.js", "example.com", "site.org", "script"),
            MATCH_BLOCK
        );
        assert_eq!(
            m.match_request("https://example.com/x/clean/a.js", "example.com", "site.org", "script"),
            MATCH_NONE
        );
    }

    #[test]
    fn empty_matcher_reports_empty() {
        let m = NetMatcher::empty();
        assert_eq!(
            m.match_request("https://example.com/", "example.com", "site.org", "script"),
            MATCH_EMPTY
        );
    }
}
