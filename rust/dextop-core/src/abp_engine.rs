//! Port of Kotlin `AbpFilterEngine.parseAndCompile`: EasyList/ABP filter
//! syntax parser & compiler producing the same outputs as the original:
//! 1) compact TSV network payload with pure-host (@H1/@H3/@HX), optioned-host
//!    (@HO), host+path (@HP), and token/regex (@TK) buckets for JS lookup,
//! 2) generic cosmetic selectors text,
//! 3) domain-indexed specific/exception/excluded cosmetic maps.
//!
//! LinkedHashSet insertion-order semantics of the Kotlin original are
//! preserved with an ordered-set helper.

use rustc_hash::{FxHashMap, FxHashSet, FxHasher};
use serde::{Deserialize, Serialize};
use std::borrow::Cow;
use std::hash::Hasher;
use std::sync::{Mutex, OnceLock, RwLock};

pub const TYPE_SCRIPT: i64 = 1 << 0;
pub const TYPE_IMAGE: i64 = 1 << 1;
pub const TYPE_STYLESHEET: i64 = 1 << 2;
pub const TYPE_XHR: i64 = 1 << 3;
pub const TYPE_SUBDOCUMENT: i64 = 1 << 4;
pub const TYPE_FONT: i64 = 1 << 5;
pub const TYPE_MEDIA: i64 = 1 << 6;
pub const TYPE_WEBSOCKET: i64 = 1 << 7;
pub const TYPE_PING: i64 = 1 << 8;
pub const TYPE_DOCUMENT: i64 = 1 << 9;
pub const TYPE_OTHER: i64 = 1 << 10;
pub const TYPE_POPUP: i64 = 1 << 11;

pub const BUNDLED_EXTRA_GLOBAL_RULES: &str = "\
||velvetloom.net^\n\
||clickcandy2.com^\n\
||spicybox-generations.b-cdn.net^\n\
/^https?:\\/\\/[^\\/]+\\.googlevideo\\.com\\/videoplayback\\?[^#]*[&?](oad|adformat)=/$domain=youtube.com|youtube-nocookie.com\n\
/^https?:\\/\\/[^\\/]+\\.googlevideo\\.com\\/videoplayback\\?[^#]*[&?]ctier=L(&|$)/$domain=youtube.com|youtube-nocookie.com\n\
##.ad-event\n\
##.banner-ad\n\
##.banner-ad-container\n\
##div:has(> a[rel~=\"sponsored\"])\n\
##aside:has(> a[rel~=\"sponsored\"])\n\
youtube.com,youtube-nocookie.com##ytd-enforcement-message-view-model\n\
youtube.com,youtube-nocookie.com##.ytp-ad-overlay-container\n\
youtube.com,youtube-nocookie.com##.ytp-ad-text-overlay\n\
youtube.com,youtube-nocookie.com##.ytp-ad-module";

pub const BUNDLED_EXTRA_ABPINDO_RULES: &str = "\
||ads.desustream.com^\n\
##.bloxkln\n\
otakudesu.*##.box_item_ads\n\
otakudesu.*##.box_item_ads_popup\n\
otakudesu.*##.ads-460\n\
otakudesu.*##.ads-720";

const UNSUPPORTED_BLOCK_OPTIONS: &[&str] = &[
    "csp",
    "redirect",
    "redirect-rule",
    "rewrite",
    "removeparam",
    "header",
    "replace",
    "permissions",
    "uritransform",
    "generichide",
    "genericblock",
    "specifichide",
    "elemhide",
    "webrtc",
    "popup", // handled carefully only when explicitly standalone (see parse)
];

const COMMON_NOISE_TOKENS: &[&str] = &[
    "http", "https", "www", "com", "net", "org", "html", "php", "js", "css", "api", "cdn", "img",
];

/// Bump whenever `CompiledSnapshot`'s serialized shape changes; cached
/// blobs with any other version are treated as a miss.
pub const SNAPSHOT_FORMAT_VERSION: u32 = 2;

const MAX_SNAPSHOT_CACHE_BYTES: u64 = 24 * 1024 * 1024;

#[inline]
fn hash_str(s: &str) -> u64 {
    let mut h = FxHasher::default();
    h.write(s.as_bytes());
    h.finish()
}

/// Contiguous single-copy string interner preserving insertion order.
/// Eliminates the duplicate `Vec<String>` + `FxHashSet<String>` heap copies.
#[derive(Default)]
struct StringArena {
    buf: String,
    spans: Vec<(u32, u32)>,
    index: FxHashMap<u64, u32>,
    overflow: Vec<(u64, u32)>,
}

impl StringArena {
    #[inline]
    fn get(&self, id: u32) -> &str {
        let (start, len) = self.spans[id as usize];
        &self.buf[start as usize..(start + len) as usize]
    }
    #[inline]
    fn find(&self, value: &str, h: u64) -> Option<u32> {
        if let Some(&id) = self.index.get(&h) {
            if self.get(id) == value {
                return Some(id);
            }
            for &(oh, oid) in &self.overflow {
                if oh == h && self.get(oid) == value {
                    return Some(oid);
                }
            }
        }
        None
    }
    fn intern(&mut self, value: &str) -> (u32, bool) {
        let h = hash_str(value);
        if let Some(id) = self.find(value, h) {
            return (id, false);
        }
        let start = self.buf.len() as u32;
        self.buf.push_str(value);
        let len = value.len() as u32;
        let id = self.spans.len() as u32;
        self.spans.push((start, len));
        if self.index.contains_key(&h) {
            self.overflow.push((h, id));
        } else {
            self.index.insert(h, id);
        }
        (id, true)
    }
    fn contains(&self, value: &str) -> bool {
        self.find(value, hash_str(value)).is_some()
    }
    fn len(&self) -> usize {
        self.spans.len()
    }
    fn is_empty(&self) -> bool {
        self.spans.is_empty()
    }
    fn iter(&self) -> impl Iterator<Item = &str> {
        self.spans
            .iter()
            .map(|&(s, l)| &self.buf[s as usize..(s + l) as usize])
    }
    fn into_vec(self) -> Vec<String> {
        self.spans
            .into_iter()
            .map(|(s, l)| self.buf[s as usize..(s + l) as usize].to_string())
            .collect()
    }
    fn retain_excluding(&mut self, others: &StringArena) -> Vec<String> {
        self.spans
            .iter()
            .filter_map(|&(s, l)| {
                let slice = &self.buf[s as usize..(s + l) as usize];
                if others.contains(slice) {
                    None
                } else {
                    Some(slice.to_string())
                }
            })
            .collect()
    }
}

/// Ordered deduplicated set of strings backed by a single `StringArena`.
#[derive(Default)]
struct OrderedSet {
    arena: StringArena,
}

impl OrderedSet {
    fn insert(&mut self, value: &str) -> bool {
        self.arena.intern(value).1
    }
    fn contains(&self, value: &str) -> bool {
        self.arena.contains(value)
    }
    fn len(&self) -> usize {
        self.arena.len()
    }
    fn is_empty(&self) -> bool {
        self.arena.is_empty()
    }
    fn iter(&self) -> impl Iterator<Item = &str> {
        self.arena.iter()
    }
    fn into_vec(self) -> Vec<String> {
        self.arena.into_vec()
    }
    fn into_vec_excluding(mut self, others: &OrderedSet) -> Vec<String> {
        if others.is_empty() {
            return self.arena.into_vec();
        }
        self.arena.retain_excluding(&others.arena)
    }
}

/// Domain -> ordered selector set, preserving first-encounter domain order
/// without duplicating domain key strings.
#[derive(Default)]
struct DomainMap {
    entries: Vec<(String, OrderedSet)>,
    index: FxHashMap<u64, u32>,
    overflow: Vec<(u64, u32)>,
}

impl DomainMap {
    fn get_or_insert(&mut self, domain: &str) -> &mut OrderedSet {
        let h = hash_str(domain);
        if let Some(&idx) = self.index.get(&h) {
            if self.entries[idx as usize].0 == domain {
                return &mut self.entries[idx as usize].1;
            }
            for &(oh, oidx) in &self.overflow {
                if oh == h && self.entries[oidx as usize].0 == domain {
                    return &mut self.entries[oidx as usize].1;
                }
            }
            let new_idx = self.entries.len() as u32;
            self.overflow.push((h, new_idx));
            self.entries.push((domain.to_string(), OrderedSet::default()));
            return &mut self.entries[new_idx as usize].1;
        }
        let idx = self.entries.len() as u32;
        self.index.insert(h, idx);
        self.entries.push((domain.to_string(), OrderedSet::default()));
        &mut self.entries[idx as usize].1
    }
}

#[derive(Default, Serialize, Deserialize)]
pub struct CompiledSnapshot {
    pub compiled_network_tsv: String,
    pub generic_selectors_text: String,
    pub network_rule_count: i64,
    pub generic_cosmetic_count: i64,
    pub specific_cosmetic_count: i64,
    pub specific_rules_by_domain: Vec<(String, Vec<String>)>,
    pub specific_exceptions_by_domain: Vec<(String, Vec<String>)>,
    pub excluded_rules_by_domain: Vec<(String, Vec<String>)>,
    pub global_cosmetic_exceptions: Vec<String>,
    pub format_version: u32,
    /// Accepted network entries before badfilter/dedup passes.
    pub raw_network_rules: i64,
    /// @TK entries keyed by the empty token (regex + tokenless plain).
    pub fallback_count: i64,
    /// Plain (non-regex) subset of `fallback_count`.
    pub plain_fallback_count: i64,
}

struct ParsedNetworkOptionsOwned {
    third_party: i64,
    important: bool,
    badfilter: bool,
    type_include_mask: i64,
    type_exclude_mask: i64,
    domain_include: String,
    domain_exclude: String,
    supported: bool,
}

/// One accepted network rule collected by the parse loop. `suffix_id` points
/// into the shared `StringArena` (90%+ of rules share ~10–50 option suffixes).
struct NetEntry {
    pattern: String,
    host: String,
    kind: NetKind,
    is_regex: bool,
    candidates: Vec<String>,
    suffix_id: u32,
    exc: bool,
    imp: bool,
    badfilter: bool,
    third_party: i64,
    type_inc: i64,
    type_exc: i64,
    has_domains: bool,
}

#[derive(Clone, Copy, PartialEq, Eq)]
enum NetKind {
    PureHost,
    HostPath,
    General,
}

/// One `@TK` bucket entry collected during parsing.
struct TkEntry {
    pattern: String,
    is_regex: bool,
    candidates: Vec<String>,
    suffix_id: u32,
}

pub fn parse_and_compile(sources: &[(String, String)], revision: &str) -> CompiledSnapshot {
    let _ = revision; // revision is carried by the Kotlin snapshot wrapper
    let mut h1_hosts = OrderedSet::default();
    let mut h3_hosts = OrderedSet::default();
    let mut hx_hosts = OrderedSet::default();
    let mut entries: Vec<NetEntry> = Vec::new();
    let mut suffix_arena = StringArena::default();

    let mut generic_cosmetic = OrderedSet::default();
    let mut global_cosmetic_exc = OrderedSet::default();
    let mut specific_rules = DomainMap::default();
    let mut specific_exceptions = DomainMap::default();
    let mut excluded_rules = DomainMap::default();
    let mut specific_cosmetic_count: i64 = 0;
    let mut has_badfilter = false;
    let mut opts_suffix_buf = String::with_capacity(64);

    for (_id, raw_text) in sources {
        if raw_text.trim().is_empty() {
            continue;
        }
        for raw_line in raw_text.lines() {
            let line = raw_line.trim();
            if line.is_empty() || line.starts_with('!') || line.starts_with('[') {
                continue;
            }
            // Ignore extended procedural / scriptlet / CSS injection rules
            if line.contains("#?#")
                || line.contains("#$#")
                || line.contains("#@?#")
                || line.contains("#@$#")
                || line.contains("#%#")
                || line.contains("#@%#")
                || line.contains("#$?#")
                || line.contains("#@$?#")
            {
                continue;
            }

            if let Some(exc_cosmetic_idx) = line.find("#@#") {
                let domains_raw = line[..exc_cosmetic_idx].trim();
                let selector = line[exc_cosmetic_idx + 3..].trim();
                if is_valid_standard_css_selector(selector) {
                    if domains_raw.is_empty() {
                        global_cosmetic_exc.insert(selector);
                    } else {
                        for raw_dom in domains_raw.split(',') {
                            let trimmed = raw_dom.trim();
                            // Skip negated `#@#` rules conservatively rather than inverting them.
                            if trimmed.starts_with('~') {
                                continue;
                            }
                            let d = normalize_rule_domain(trimmed);
                            if !d.is_empty() {
                                specific_exceptions.get_or_insert(&d).insert(selector);
                            }
                        }
                    }
                }
                continue;
            }

            if let Some(cosmetic_idx) = line.find("##") {
                let domains_raw = line[..cosmetic_idx].trim();
                let selector = line[cosmetic_idx + 2..].trim();
                if !is_valid_standard_css_selector(selector) {
                    continue;
                }
                if domains_raw.is_empty() {
                    generic_cosmetic.insert(selector);
                } else {
                    let mut has_include = false;
                    for raw_dom in domains_raw.split(',') {
                        let trimmed = raw_dom.trim();
                        if trimmed.is_empty() {
                            continue;
                        }
                        let negated = trimmed.starts_with('~');
                        let clean_dom = normalize_rule_domain(
                            if negated { &trimmed[1..] } else { trimmed },
                        );
                        if clean_dom.is_empty() {
                            continue;
                        }
                        if negated {
                            excluded_rules.get_or_insert(&clean_dom).insert(selector);
                        } else {
                            has_include = true;
                            if specific_rules.get_or_insert(&clean_dom).insert(selector) {
                                specific_cosmetic_count += 1;
                            }
                        }
                    }
                    // e.g. "~example.com##.ad": generic rule everywhere except example.com
                    if !has_include {
                        generic_cosmetic.insert(selector);
                    }
                }
                continue;
            }

            // Network filter rule
            let is_exception = line.starts_with("@@");
            let body = if is_exception { &line[2..] } else { line };
            if body.is_empty() {
                continue;
            }

            let (raw_pattern, raw_opts) = split_pattern_and_options(body);
            if raw_pattern.is_empty() || raw_pattern == "*" || raw_pattern == "^" {
                continue;
            }

            let opts = parse_network_options(raw_opts);
            if !opts.supported {
                continue;
            }
            if opts.badfilter {
                has_badfilter = true;
            }

            let exc_flag = if is_exception { '1' } else { '0' };
            let imp_flag = if opts.important { '1' } else { '0' };
            let has_domains = !opts.domain_include.is_empty() || !opts.domain_exclude.is_empty();

            {
                use std::fmt::Write as _;
                opts_suffix_buf.clear();
                let _ = write!(
                    opts_suffix_buf,
                    "{exc_flag}\t{imp_flag}\t{}\t{}\t{}\t{}\t{}",
                    opts.third_party,
                    opts.type_include_mask,
                    opts.type_exclude_mask,
                    opts.domain_include,
                    opts.domain_exclude
                );
            }
            let (suffix_id, _) = suffix_arena.intern(&opts_suffix_buf);

            let is_regex = raw_pattern.len() > 2 && raw_pattern.starts_with('/') && raw_pattern.ends_with('/');
            if is_regex {
                let regex_body = &raw_pattern[1..raw_pattern.len() - 1];
                if !regex_body.contains('\t') && !regex_body.contains('\n') {
                    entries.push(NetEntry {
                        pattern: regex_body.to_string(),
                        host: String::new(),
                        kind: NetKind::General,
                        is_regex: true,
                        candidates: Vec::new(),
                        suffix_id,
                        exc: is_exception,
                        imp: opts.important,
                        badfilter: opts.badfilter,
                        third_party: opts.third_party,
                        type_inc: opts.type_include_mask,
                        type_exc: opts.type_exclude_mask,
                        has_domains,
                    });
                }
                continue;
            }

            let lower_pattern = fold_wildcards(&raw_pattern.to_lowercase());
            if let Some(after_anchor) = lower_pattern.strip_prefix("||") {
                let sep_idx = index_of_first_host_terminator(after_anchor);
                let (host_candidate, remainder) = match sep_idx {
                    Some(i) => (&after_anchor[..i], &after_anchor[i..]),
                    None => (after_anchor, ""),
                };
                let host_boundary_ok = remainder.is_empty()
                    || matches!(
                        remainder.as_bytes().first(),
                        Some(b'^' | b'/' | b':' | b'?')
                    );
                if !host_candidate.is_empty() && is_simple_host(host_candidate) && host_boundary_ok {
                    let is_pure_host = remainder.is_empty() || remainder == "^" || remainder == "^*";
                    let host = host_candidate.to_string();
                    entries.push(NetEntry {
                        pattern: if is_pure_host { String::new() } else { lower_pattern },
                        host,
                        kind: if is_pure_host {
                            NetKind::PureHost
                        } else {
                            NetKind::HostPath
                        },
                        is_regex: false,
                        candidates: Vec::new(),
                        suffix_id,
                        exc: is_exception,
                        imp: opts.important,
                        badfilter: opts.badfilter,
                        third_party: opts.third_party,
                        type_inc: opts.type_include_mask,
                        type_exc: opts.type_exclude_mask,
                        has_domains,
                    });
                    continue;
                }
            }

            let candidates = extract_tokens(&lower_pattern);
            entries.push(NetEntry {
                pattern: lower_pattern,
                host: String::new(),
                kind: NetKind::General,
                is_regex: false,
                candidates,
                suffix_id,
                exc: is_exception,
                imp: opts.important,
                badfilter: opts.badfilter,
                third_party: opts.third_party,
                type_inc: opts.type_include_mask,
                type_exc: opts.type_exclude_mask,
                has_domains,
            });
        }
    }

    let raw_network_rules = entries.len() as i64;

    // Pass 3: $badfilter resolution (in-place retain; skipped entirely if no carriers exist).
    if has_badfilter {
        let mut badfilter_keys: FxHashMap<(bool, u32), FxHashSet<String>> = FxHashMap::default();
        let mut key_buf = String::new();
        for e in &entries {
            if !e.badfilter {
                continue;
            }
            let pat = if e.kind == NetKind::PureHost {
                key_buf.clear();
                key_buf.push_str("||");
                key_buf.push_str(&e.host);
                key_buf.as_str()
            } else {
                e.pattern.as_str()
            };
            badfilter_keys
                .entry((e.exc, e.suffix_id))
                .or_default()
                .insert(pat.to_string());
        }
        entries.retain(|e| {
            if e.badfilter {
                return false;
            }
            let Some(pats) = badfilter_keys.get(&(e.exc, e.suffix_id)) else {
                return true;
            };
            let pat = if e.kind == NetKind::PureHost {
                key_buf.clear();
                key_buf.push_str("||");
                key_buf.push_str(&e.host);
                key_buf.as_str()
            } else {
                e.pattern.as_str()
            };
            !pats.contains(pat)
        });
    }

    // Pass 6 (narrow): drop host-path entries covered by an unconditional pure-host block.
    // Populate `h1_hosts` (arena-backed OrderedSet) before `retain` so we zero-clone host Strings.
    for e in &entries {
        if e.kind == NetKind::PureHost
            && !e.exc
            && e.third_party == -1
            && !e.imp
            && e.type_inc == 0
            && e.type_exc == 0
            && !e.has_domains
        {
            h1_hosts.insert(&e.host);
        }
    }
    if !h1_hosts.is_empty() {
        entries.retain(|e| {
            if !(e.kind == NetKind::HostPath
                && !e.exc
                && !e.imp
                && e.third_party == -1
                && e.type_inc == 0
                && e.type_exc == 0
                && !e.has_domains)
            {
                return true;
            }
            let mut cand = e.host.as_str();
            loop {
                if h1_hosts.contains(cand) {
                    return false;
                }
                match cand.find('.') {
                    Some(i) => cand = &cand[i + 1..],
                    None => return true,
                }
            }
        });
    }

    // Consume `entries` by value so NetEntry heap memory frees as we emit into buckets.
    let mut ho_lines = OrderedSet::default();
    let mut hp_lines = OrderedSet::default();
    let mut line_buf = String::new();
    let mut tk_entries: Vec<TkEntry> = Vec::new();
    let mut seen_tk: FxHashSet<(String, bool, u32)> = FxHashSet::default();
    for e in entries {
        let suffix = suffix_arena.get(e.suffix_id);
        match e.kind {
            NetKind::PureHost => {
                let complex = e.imp || e.type_inc != 0 || e.type_exc != 0 || e.has_domains;
                if !complex && e.third_party == -1 && !e.exc {
                    // Already inserted into h1_hosts in Pass 6.
                } else if !complex && e.third_party == -1 && e.exc {
                    hx_hosts.insert(&e.host);
                } else if !complex && !e.exc && e.third_party == 1 {
                    h3_hosts.insert(&e.host);
                } else {
                    line_buf.clear();
                    line_buf.push_str(&e.host);
                    line_buf.push('\t');
                    line_buf.push_str(suffix);
                    ho_lines.insert(&line_buf);
                }
            }
            NetKind::HostPath => {
                let pat = sanitize_tsv(&e.pattern);
                line_buf.clear();
                line_buf.push_str(&e.host);
                line_buf.push('\t');
                line_buf.push_str(pat.as_ref());
                line_buf.push('\t');
                line_buf.push_str(suffix);
                hp_lines.insert(&line_buf);
            }
            NetKind::General => {
                // Pass 4: exact dedup inline while consuming entries.
                let key = (e.pattern, e.is_regex, e.suffix_id);
                if seen_tk.insert(key.clone()) {
                    tk_entries.push(TkEntry {
                        pattern: key.0,
                        is_regex: key.1,
                        candidates: e.candidates,
                        suffix_id: key.2,
                    });
                }
            }
        }
    }
    drop(seen_tk);

    // Rarest-token bucket keys for @TK.
    let mut token_freq: FxHashMap<&str, u32> = FxHashMap::default();
    for entry in &tk_entries {
        for tok in &entry.candidates {
            *token_freq.entry(tok.as_str()).or_insert(0) += 1;
        }
    }
    let tk_count = tk_entries.len() as i64;
    let mut tk_lines: Vec<String> = Vec::with_capacity(tk_entries.len());
    let mut fallback_count: i64 = 0;
    let mut plain_fallback_count: i64 = 0;
    for entry in &tk_entries {
        let suffix = suffix_arena.get(entry.suffix_id);
        if entry.is_regex {
            fallback_count += 1;
            tk_lines.push(format!("\t{}\t1\t{suffix}", entry.pattern));
            continue;
        }
        let token = entry
            .candidates
            .iter()
            .min_by_key(|tok| {
                (
                    token_freq.get(tok.as_str()).copied().unwrap_or(0),
                    std::cmp::Reverse(tok.len()),
                    tok.as_str(),
                )
            })
            .map(|tok| tok.as_str())
            .unwrap_or("");
        if token.is_empty() {
            fallback_count += 1;
            plain_fallback_count += 1;
        }
        let pat = sanitize_tsv(&entry.pattern);
        tk_lines.push(format!("{token}\t{pat}\t0\t{suffix}"));
    }
    drop(token_freq);
    drop(tk_entries);
    drop(suffix_arena);

    let mut generic_cosmetic_count: i64 = 0;
    let mut generic_selectors_text = String::with_capacity(generic_cosmetic.arena.buf.len());
    for sel in generic_cosmetic.iter() {
        if global_cosmetic_exc.contains(sel) {
            continue;
        }
        if generic_cosmetic_count > 0 {
            generic_selectors_text.push('\n');
        }
        generic_selectors_text.push_str(sel);
        generic_cosmetic_count += 1;
    }
    generic_selectors_text.shrink_to_fit();

    let h1_count = h1_hosts.len() as i64;
    let hx_count = hx_hosts.len() as i64;
    let ho_count = ho_lines.len() as i64;
    let hp_count = hp_lines.len() as i64;
    let est_net_bytes = h1_hosts.arena.buf.len()
        + h3_hosts.arena.buf.len()
        + hx_hosts.arena.buf.len()
        + ho_lines.arena.buf.len()
        + hp_lines.arena.buf.len()
        + tk_lines.iter().map(|s| s.len() + 1).sum::<usize>()
        + 64;
    let mut network = String::with_capacity(est_net_bytes);
    network.push_str("@H1\n");
    for h in h1_hosts.iter() {
        network.push_str(h);
        network.push('\n');
    }
    network.push_str("@H3\n");
    let mut h3_emitted: i64 = 0;
    for h in h3_hosts.iter() {
        if !h1_hosts.contains(h) {
            network.push_str(h);
            network.push('\n');
            h3_emitted += 1;
        }
    }
    drop(h1_hosts);
    drop(h3_hosts);
    network.push_str("@HX\n");
    for h in hx_hosts.iter() {
        network.push_str(h);
        network.push('\n');
    }
    drop(hx_hosts);
    network.push_str("@HO\n");
    for l in ho_lines.iter() {
        network.push_str(l);
        network.push('\n');
    }
    drop(ho_lines);
    network.push_str("@HP\n");
    for l in hp_lines.iter() {
        network.push_str(l);
        network.push('\n');
    }
    drop(hp_lines);
    network.push_str("@TK\n");
    for l in tk_lines {
        network.push_str(&l);
        network.push('\n');
    }
    network.shrink_to_fit();

    let to_pairs = |map: DomainMap| -> Vec<(String, Vec<String>)> {
        let mut out: Vec<(String, Vec<String>)> = map
            .entries
            .into_iter()
            .map(|(mut d, set)| {
                d.shrink_to_fit();
                let mut v = set.into_vec();
                v.shrink_to_fit();
                (d, v)
            })
            .collect();
        out.shrink_to_fit();
        out
    };

    let specific_rules_by_domain = to_pairs(specific_rules);
    let specific_exceptions_by_domain = to_pairs(specific_exceptions);
    let excluded_rules_by_domain = to_pairs(excluded_rules);
    let mut global_cosmetic_exceptions = global_cosmetic_exc.into_vec();
    global_cosmetic_exceptions.shrink_to_fit();

    let network_rule_count = h1_count + hx_count + h3_emitted + ho_count + hp_count + tk_count;

    CompiledSnapshot {
        compiled_network_tsv: network,
        generic_selectors_text,
        network_rule_count,
        generic_cosmetic_count,
        specific_cosmetic_count,
        specific_rules_by_domain,
        specific_exceptions_by_domain,
        excluded_rules_by_domain,
        global_cosmetic_exceptions,
        format_version: SNAPSHOT_FORMAT_VERSION,
        raw_network_rules,
        fallback_count,
        plain_fallback_count,
    }
}

fn is_valid_standard_css_selector(selector: &str) -> bool {
    if selector.is_empty() || (selector.len() > 512 && selector.chars().count() > 512) {
        return false;
    }
    if selector.contains('\n') || selector.contains('\r') {
        return false;
    }
    if is_non_standard_cosmetic(selector) {
        return false;
    }
    // Reject CSS injection attempts closing style blocks
    if selector.contains('{') || selector.contains('}') {
        return false;
    }
    true
}

fn is_non_standard_cosmetic(selector: &str) -> bool {
    const NEEDLES: &[&[u8]] = &[
        b":-abp-",
        b":-ext-",
        b":has-text(",
        b":xpath(",
        b":matches-css(",
        b":matches-path(",
        b":style(",
        b":upward(",
        b":remove(",
        b":min-text-length(",
    ];
    let bytes = selector.as_bytes();
    if bytes.len() >= 4 && bytes[..4].eq_ignore_ascii_case(b"+js(") {
        return true;
    }
    if !bytes.contains(&b':') {
        return false;
    }
    NEEDLES.iter().any(|needle| {
        bytes.len() >= needle.len()
            && bytes
                .windows(needle.len())
                .any(|w| w.eq_ignore_ascii_case(needle))
    })
}

fn normalize_rule_domain(raw: &str) -> String {
    let trimmed = raw.trim().trim_end_matches('.');
    if trimmed.is_empty() || trimmed.contains(' ') || !trimmed.contains('.') {
        return String::new();
    }
    trimmed.to_lowercase()
}

fn split_pattern_and_options(body: &str) -> (&str, &str) {
    if body.starts_with('/') {
        if let Some(last_slash) = body.rfind('/') {
            if last_slash > 0 {
                let after_slash = &body[last_slash + 1..];
                match after_slash.find('$') {
                    Some(dollar_idx) => {
                        return (
                            &body[..last_slash + 1 + dollar_idx],
                            &after_slash[dollar_idx + 1..],
                        );
                    }
                    None => return (body, ""),
                }
            }
        }
    }
    match body.rfind('$') {
        Some(dollar_idx) if dollar_idx > 0 => (&body[..dollar_idx], &body[dollar_idx + 1..]),
        _ => (body, ""),
    }
}

fn parse_network_options(raw_opts: &str) -> ParsedNetworkOptionsOwned {
    if raw_opts.is_empty() {
        return ParsedNetworkOptionsOwned {
            third_party: -1,
            important: false,
            badfilter: false,
            type_include_mask: 0,
            type_exclude_mask: 0,
            domain_include: String::new(),
            domain_exclude: String::new(),
            supported: true,
        };
    }
    let mut third_party: i64 = -1;
    let mut important = false;
    let mut badfilter = false;
    let mut type_inc: i64 = 0;
    let mut type_exc: i64 = 0;
    let mut dom_inc: Vec<String> = Vec::new();
    let mut dom_exc: Vec<String> = Vec::new();
    let mut has_other_types = false;
    let mut has_popup = false;

    for raw_opt in raw_opts.split(',') {
        let opt = raw_opt.trim().to_lowercase();
        if opt.is_empty() {
            continue;
        }
        if opt == "popup" {
            has_popup = true;
            type_inc |= TYPE_POPUP;
            continue;
        }
        if opt == "~popup" {
            type_exc |= TYPE_POPUP;
            continue;
        }
        let eq_idx = opt.find('=');
        let key = match eq_idx {
            Some(i) => &opt[..i],
            None => opt.as_str(),
        };
        if key != "domain" && key != "badfilter" && UNSUPPORTED_BLOCK_OPTIONS.contains(&key) {
            return ParsedNetworkOptionsOwned {
                domain_include: String::new(),
                domain_exclude: String::new(),
                ..unsupported()
            };
        }
        match opt.as_str() {
            "third-party" | "3p" => third_party = 1,
            "~third-party" | "~3p" | "first-party" | "1p" => third_party = 0,
            "important" => important = true,
            "badfilter" => badfilter = true,
            "match-case" | "all" => {}
            _ => {
                if let Some(raw_doms) = opt.strip_prefix("domain=") {
                    for d in raw_doms.split('|') {
                        let trimmed = d.trim();
                        if trimmed.is_empty() {
                            continue;
                        }
                        if let Some(rest) = trimmed.strip_prefix('~') {
                            let clean = normalize_rule_domain(rest);
                            if !clean.is_empty() {
                                dom_exc.push(clean);
                            }
                        } else {
                            let clean = normalize_rule_domain(trimmed);
                            if !clean.is_empty() {
                                dom_inc.push(clean);
                            }
                        }
                    }
                } else {
                    let negated = opt.starts_with('~');
                    let type_name = if negated { &opt[1..] } else { opt.as_str() };
                    let bit = match type_name {
                        "script" => TYPE_SCRIPT,
                        "image" => TYPE_IMAGE,
                        "stylesheet" | "css" => TYPE_STYLESHEET,
                        "xmlhttprequest" | "xhr" => TYPE_XHR,
                        "subdocument" | "frame" => TYPE_SUBDOCUMENT,
                        "font" => TYPE_FONT,
                        "media" => TYPE_MEDIA,
                        "websocket" => TYPE_WEBSOCKET,
                        "ping" | "beacon" => TYPE_PING,
                        "document" | "doc" => TYPE_DOCUMENT,
                        "other" | "object" | "object-subrequest" => TYPE_OTHER,
                        _ => 0,
                    };
                    if bit != 0 {
                        if negated {
                            type_exc |= bit;
                        } else {
                            has_other_types = true;
                            type_inc |= bit;
                        }
                    } else if eq_idx.is_some() || !opt.starts_with('~') {
                        // Unknown positive option: skip conservatively to avoid over-blocking
                        return ParsedNetworkOptionsOwned {
                            domain_include: String::new(),
                            domain_exclude: String::new(),
                            ..unsupported()
                        };
                    }
                }
            }
        }
    }

    // Pure `$popup` rules should only apply to popup checks unless other resource types are present
    if has_popup && !has_other_types && (type_inc & !TYPE_POPUP) == 0 {
        type_inc = TYPE_POPUP;
    }

    // Canonical domain lists: sorted + deduplicated so options written
    // in different orders produce identical rules (dedup/badfilter keys).
    dom_inc.sort();
    dom_inc.dedup();
    dom_exc.sort();
    dom_exc.dedup();

    ParsedNetworkOptionsOwned {
        third_party,
        important,
        badfilter,
        type_include_mask: type_inc,
        type_exclude_mask: type_exc,
        domain_include: dom_inc.join("|"),
        domain_exclude: dom_exc.join("|"),
        supported: true,
    }
}

fn unsupported() -> ParsedNetworkOptionsOwned {
    ParsedNetworkOptionsOwned {
        third_party: -1,
        important: false,
        badfilter: false,
        type_include_mask: 0,
        type_exclude_mask: 0,
        domain_include: String::new(),
        domain_exclude: String::new(),
        supported: false,
    }
}

fn index_of_first_host_terminator(s: &str) -> Option<usize> {
    s.bytes()
        .position(|b| matches!(b, b'^' | b'/' | b'*' | b'?' | b':' | b'&' | b'='))
}

fn is_simple_host(s: &str) -> bool {
    // ^[a-z0-9](?:[a-z0-9.-]*[a-z0-9])?$
    let bytes = s.as_bytes();
    if bytes.is_empty() {
        return false;
    }
    let alnum = |b: u8| b.is_ascii_lowercase() || b.is_ascii_digit();
    if !alnum(bytes[0]) {
        return false;
    }
    if bytes.len() == 1 {
        return true;
    }
    alnum(bytes[bytes.len() - 1])
        && bytes[1..bytes.len() - 1]
            .iter()
            .all(|&b| alnum(b) || b == b'.' || b == b'-')
}

/// All candidate bucket tokens (len >= 3, non-noise) of a lowercased
/// pattern, de-duplicated in first-encounter order.
fn extract_tokens(lower_pattern: &str) -> Vec<String> {
    let mut out: Vec<String> = Vec::new();
    let bytes = lower_pattern.as_bytes();
    let mut i = 0;
    while i < bytes.len() {
        if bytes[i].is_ascii_lowercase() || bytes[i].is_ascii_digit() {
            let start = i;
            while i < bytes.len() && (bytes[i].is_ascii_lowercase() || bytes[i].is_ascii_digit()) {
                i += 1;
            }
            if i - start >= 3 {
                let tok = &lower_pattern[start..i];
                if !COMMON_NOISE_TOKENS.contains(&tok) && !out.iter().any(|t| t == tok) {
                    out.push(tok.to_string());
                }
            }
        } else {
            i += 1;
        }
    }
    out
}

/// Expands a normalized hostname into exact + parent + EasyList `.*` TLD wildcard keys.
pub fn domain_candidates(host: &str) -> Vec<String> {
    let mut result = Vec::with_capacity(6);
    let mut candidate = host.trim().to_ascii_lowercase();
    while candidate.ends_with('.') {
        candidate.pop();
    }
    let mut slice = candidate.as_str();
    while !slice.is_empty() {
        result.push(slice.to_string());
        if let Some(first_dot) = slice.find('.') {
            if first_dot > 0 {
                let mut wildcard = String::with_capacity(first_dot + 2);
                wildcard.push_str(&slice[..first_dot]);
                wildcard.push_str(".*");
                result.push(wildcard);
            }
            slice = &slice[first_dot + 1..];
        } else {
            break;
        }
    }
    result
}

/// Joins selectors into chunked cosmetic CSS without allocating intermediate `batch.join` strings.
pub fn build_chunked_cosmetic_css(selectors: &[String], chunk_size: usize) -> String {
    const RULE_SUFFIX: &str = " {\n  display: none !important;\n  visibility: hidden !important;\n  height: 0 !important;\n  min-height: 0 !important;\n  pointer-events: none !important;\n}\n";
    if selectors.is_empty() {
        return String::new();
    }
    let size = chunk_size.max(1);
    let est = selectors.iter().map(|s| s.len() + 2).sum::<usize>()
        + selectors.len().div_ceil(size) * RULE_SUFFIX.len();
    let mut out = String::with_capacity(est);
    for batch in selectors.chunks(size) {
        for (i, sel) in batch.iter().enumerate() {
            if i > 0 {
                out.push_str(",\n");
            }
            out.push_str(sel);
        }
        out.push_str(RULE_SUFFIX);
    }
    out
}

fn snapshot_cache_name(revision: &str) -> Option<String> {
    if revision.is_empty() || revision.len() > 180 {
        return None;
    }
    Some(format!("abpcache_{revision}"))
}

/// Persists a compiled snapshot (postcard blob) in the Rust store and prunes
/// older `abpcache_*` revisions so disk usage never grows unboundedly.
pub fn save_snapshot_cache(revision: &str, snapshot: &CompiledSnapshot) {
    let Some(name) = snapshot_cache_name(revision) else {
        return;
    };
    if let Ok(bytes) = postcard::to_allocvec(snapshot) {
        if bytes.len() as u64 > MAX_SNAPSHOT_CACHE_BYTES {
            return;
        }
        if crate::store::bytes_write(&name, &bytes).unwrap_or(false) {
            if let Ok(entries) = crate::store::list_prefix("abpcache_") {
                for entry in entries {
                    if entry != name {
                        let _ = crate::store::delete(&entry);
                    }
                }
            }
        }
    }
}

/// Loads a cached snapshot for `revision`; None on miss, oversize, or corrupt blob.
pub fn load_snapshot_cache(revision: &str) -> Option<CompiledSnapshot> {
    let name = snapshot_cache_name(revision)?;
    let bytes = crate::store::bytes_read_capped(&name, MAX_SNAPSHOT_CACHE_BYTES).ok()??;
    let mut snapshot: CompiledSnapshot = postcard::from_bytes(&bytes).ok()?;
    if snapshot.format_version != SNAPSHOT_FORMAT_VERSION {
        return None;
    }
    snapshot.generic_selectors_text.shrink_to_fit();
    snapshot.specific_rules_by_domain.shrink_to_fit();
    snapshot.specific_exceptions_by_domain.shrink_to_fit();
    snapshot.excluded_rules_by_domain.shrink_to_fit();
    snapshot.global_cosmetic_exceptions.shrink_to_fit();
    Some(snapshot)
}

// --- Process-wide held snapshot (eliminates Kotlin JVM duplicate copy) -------

pub struct HeldMeta {
    pub revision: String,
    pub network_rule_count: i64,
    pub generic_cosmetic_count: i64,
    pub specific_cosmetic_count: i64,
    pub format_version: u32,
    pub raw_network_rules: i64,
    pub fallback_count: i64,
    pub plain_fallback_count: i64,
    pub css_validated: bool,
}

const CSS_REJ_PREFIX: &str = "abpcssrej_";
const MAX_CSS_REJ_BYTES: u64 = 1024 * 1024;

fn css_rej_name(revision: &str) -> Option<String> {
    if revision.is_empty() || revision.len() > 180 {
        return None;
    }
    Some(format!("{CSS_REJ_PREFIX}{revision}"))
}

fn load_rejected_generic(revision: &str) -> Option<FxHashSet<String>> {
    let name = css_rej_name(revision)?;
    let bytes = crate::store::bytes_read_capped(&name, MAX_CSS_REJ_BYTES).ok()??;
    let text = std::str::from_utf8(&bytes).ok()?;
    let mut set = FxHashSet::default();
    for line in text.lines() {
        let s = line.trim();
        if !s.is_empty() {
            set.insert(s.to_string());
        }
    }
    Some(set)
}

fn save_rejected_generic(revision: &str, rejected: &[String]) {
    let Some(name) = css_rej_name(revision) else {
        return;
    };
    let mut buf = String::new();
    for sel in rejected {
        let trimmed = sel.trim();
        if !trimmed.is_empty() {
            buf.push_str(trimmed);
            buf.push('\n');
        }
    }
    if crate::store::bytes_write(&name, buf.as_bytes()).unwrap_or(false) {
        if let Ok(entries) = crate::store::list_prefix(CSS_REJ_PREFIX) {
            for entry in entries {
                if entry != name {
                    let _ = crate::store::delete(&entry);
                }
            }
        }
    }
}

fn build_generic_css_filtered(
    generic_selectors_text: &str,
    rejected: &FxHashSet<String>,
    excluded: &FxHashSet<String>,
    chunk_size: usize,
) -> String {
    const RULE_SUFFIX: &str = " {\n  display: none !important;\n  visibility: hidden !important;\n  height: 0 !important;\n  min-height: 0 !important;\n  pointer-events: none !important;\n}\n";
    if generic_selectors_text.is_empty() {
        return String::new();
    }
    let size = chunk_size.max(1);
    let mut out = String::with_capacity(generic_selectors_text.len() + 2048);
    let mut in_batch = 0usize;
    for raw in generic_selectors_text.lines() {
        let sel = raw.trim();
        if sel.is_empty() {
            continue;
        }
        if !rejected.is_empty() && rejected.contains(sel) {
            continue;
        }
        if !excluded.is_empty() && excluded.contains(sel) {
            continue;
        }
        if in_batch > 0 {
            out.push_str(",\n");
        }
        out.push_str(sel);
        in_batch += 1;
        if in_batch >= size {
            out.push_str(RULE_SUFFIX);
            in_batch = 0;
        }
    }
    if in_batch > 0 {
        out.push_str(RULE_SUFFIX);
    }
    out.shrink_to_fit();
    out
}

struct HeldSnapshot {
    revision: String,
    net_matcher: crate::abp_matcher::NetMatcher,
    generic_selectors_text: String,
    generic_is_ascii: bool,
    generic_utf16_len: OnceLock<usize>,
    cached_generic_css: OnceLock<String>,
    chunk_cursor: Mutex<(usize, usize)>,
    rejected_generic: FxHashSet<String>,
    css_validated: bool,
    network_rule_count: i64,
    generic_cosmetic_count: i64,
    specific_cosmetic_count: i64,
    format_version: u32,
    raw_network_rules: i64,
    fallback_count: i64,
    plain_fallback_count: i64,
    /// Sorted by domain for O(log N) binary lookup with zero HashMap bucket overhead.
    specific_rules: Vec<(String, Vec<String>)>,
    specific_exceptions: Vec<(String, Vec<String>)>,
    excluded_rules: Vec<(String, Vec<String>)>,
    global_exceptions: Vec<String>,
}

impl HeldSnapshot {
    fn from_compiled(revision: String, mut s: CompiledSnapshot) -> Self {
        let net_matcher = crate::abp_matcher::NetMatcher::from_tsv(&s.compiled_network_tsv);
        drop(s.compiled_network_tsv);
        let generic_is_ascii = s.generic_selectors_text.is_ascii();
        let (rejected_generic, css_validated) = match load_rejected_generic(&revision) {
            Some(set) => (set, true),
            None => (FxHashSet::default(), false),
        };
        if !s.specific_rules_by_domain.windows(2).all(|w| w[0].0 <= w[1].0) {
            s.specific_rules_by_domain.sort_by(|a, b| a.0.cmp(&b.0));
        }
        if !s.specific_exceptions_by_domain.windows(2).all(|w| w[0].0 <= w[1].0) {
            s.specific_exceptions_by_domain.sort_by(|a, b| a.0.cmp(&b.0));
        }
        if !s.excluded_rules_by_domain.windows(2).all(|w| w[0].0 <= w[1].0) {
            s.excluded_rules_by_domain.sort_by(|a, b| a.0.cmp(&b.0));
        }
        Self {
            revision,
            net_matcher,
            generic_selectors_text: s.generic_selectors_text,
            generic_is_ascii,
            generic_utf16_len: OnceLock::new(),
            cached_generic_css: OnceLock::new(),
            chunk_cursor: Mutex::new((0, 0)),
            rejected_generic,
            css_validated,
            network_rule_count: s.network_rule_count,
            generic_cosmetic_count: s.generic_cosmetic_count,
            specific_cosmetic_count: s.specific_cosmetic_count,
            format_version: s.format_version,
            raw_network_rules: s.raw_network_rules,
            fallback_count: s.fallback_count,
            plain_fallback_count: s.plain_fallback_count,
            specific_rules: s.specific_rules_by_domain,
            specific_exceptions: s.specific_exceptions_by_domain,
            excluded_rules: s.excluded_rules_by_domain,
            global_exceptions: s.global_cosmetic_exceptions,
        }
    }

    fn meta(&self) -> HeldMeta {
        HeldMeta {
            revision: self.revision.clone(),
            network_rule_count: self.network_rule_count,
            generic_cosmetic_count: self.generic_cosmetic_count,
            specific_cosmetic_count: self.specific_cosmetic_count,
            format_version: self.format_version,
            raw_network_rules: self.raw_network_rules,
            fallback_count: self.fallback_count,
            plain_fallback_count: self.plain_fallback_count,
            css_validated: self.css_validated,
        }
    }

    fn lookup_domain<'a>(sorted: &'a [(String, Vec<String>)], domain: &str) -> Option<&'a [String]> {
        sorted
            .binary_search_by(|(d, _)| d.as_str().cmp(domain))
            .ok()
            .map(|idx| sorted[idx].1.as_slice())
    }

    fn resolve_site_cosmetic_full(
        &self,
        raw_host: &str,
        include_filtered_generic: bool,
    ) -> (String, String, Vec<String>) {
        let Some(host) = crate::adblock::normalize_host(Some(raw_host)) else {
            let gen = if include_filtered_generic {
                build_generic_css_filtered(
                    &self.generic_selectors_text,
                    &self.rejected_generic,
                    &FxHashSet::default(),
                    200,
                )
            } else {
                String::new()
            };
            return (String::new(), gen, Vec::new());
        };
        let candidates = domain_candidates(&host);
        let mut included: Vec<String> = Vec::new();
        let mut included_set: FxHashSet<String> = FxHashSet::default();
        let mut excluded: Vec<String> = self.global_exceptions.clone();
        let mut excluded_set: FxHashSet<String> = excluded.iter().cloned().collect();

        for key in &candidates {
            if let Some(sels) = Self::lookup_domain(&self.specific_rules, key) {
                for sel in sels {
                    if included_set.insert(sel.clone()) {
                        included.push(sel.clone());
                    }
                }
            }
            if let Some(sels) = Self::lookup_domain(&self.specific_exceptions, key) {
                for sel in sels {
                    if excluded_set.insert(sel.clone()) {
                        excluded.push(sel.clone());
                    }
                }
            }
            if let Some(sels) = Self::lookup_domain(&self.excluded_rules, key) {
                for sel in sels {
                    if excluded_set.insert(sel.clone()) {
                        excluded.push(sel.clone());
                    }
                }
            }
        }
        if !excluded_set.is_empty() {
            included.retain(|s| !excluded_set.contains(s));
        }
        let site_css = build_chunked_cosmetic_css(&included, 150);
        let filtered_generic_css = if include_filtered_generic {
            build_generic_css_filtered(
                &self.generic_selectors_text,
                &self.rejected_generic,
                &excluded_set,
                200,
            )
        } else {
            String::new()
        };
        (site_css, filtered_generic_css, excluded)
    }

    fn excluded_generic_domains(&self) -> Vec<String> {
        let mut seen: FxHashSet<&str> = FxHashSet::default();
        let mut out: Vec<String> = Vec::new();
        for (d, _) in self.specific_exceptions.iter().chain(self.excluded_rules.iter()) {
            if seen.insert(d.as_str()) {
                out.push(d.clone());
            }
        }
        out
    }
}

static HELD_SNAPSHOT: RwLock<Option<HeldSnapshot>> = RwLock::new(None);

pub fn hold_snapshot(revision: &str, snapshot: CompiledSnapshot) -> HeldMeta {
    let held = HeldSnapshot::from_compiled(revision.to_string(), snapshot);
    let meta = held.meta();
    if let Ok(mut g) = HELD_SNAPSHOT.write() {
        *g = Some(held);
    }
    meta
}

pub fn load_and_hold(revision: &str) -> Option<HeldMeta> {
    if revision.is_empty() {
        return None;
    }
    // Single-engine primary path: load Brave FlatBuffer directly without requiring abpcache_.
    if let Some(bm) = crate::brave_engine::load_and_hold(revision) {
        return Some(HeldMeta {
            revision: bm.revision,
            network_rule_count: bm.network_rule_count,
            generic_cosmetic_count: bm.generic_cosmetic_count,
            specific_cosmetic_count: bm.specific_cosmetic_count,
            format_version: SNAPSHOT_FORMAT_VERSION,
            raw_network_rules: bm.network_rule_count,
            fallback_count: 0,
            plain_fallback_count: 0,
            css_validated: true,
        });
    }
    if let Ok(g) = HELD_SNAPSHOT.read() {
        if let Some(h) = g.as_ref() {
            if h.revision == revision {
                return Some(h.meta());
            }
        }
    }
    let compiled = load_snapshot_cache(revision)?;
    let meta = hold_snapshot(revision, compiled);
    Some(meta)
}

pub fn release_held() {
    if let Ok(mut g) = HELD_SNAPSHOT.write() {
        *g = None;
    }
    crate::brave_engine::release();
}

/// Slices the held generic selector string by UTF-16 code units so
/// offsets match Kotlin/JS `String.length` cleanly. Network TSV is no
/// longer retained in `HeldSnapshot` (matching runs natively in Rust).
pub fn held_chunk(kind: &str, offset: usize, max_chars: usize) -> Option<(String, String, usize, usize, bool)> {
    if kind != "css" {
        return None;
    }
    let g = HELD_SNAPSHOT.read().ok()?;
    let h = g.as_ref()?;
    let source = h.generic_selectors_text.as_str();
    let step = max_chars.max(1024);
    let (data, safe_offset, total_units, done) = if h.generic_is_ascii {
        let total = source.len();
        let start = offset.min(total);
        let end = start.saturating_add(step).min(total);
        (source[start..end].to_string(), start, total, end >= total)
    } else {
        let total_units = *h
            .generic_utf16_len
            .get_or_init(|| source.encode_utf16().count());
        let (mut cur_off, mut cur_byte) = *h
            .chunk_cursor
            .lock()
            .unwrap_or_else(|e| e.into_inner());
        if offset < cur_off || cur_byte > source.len() {
            cur_off = 0;
            cur_byte = 0;
        }
        let mut total = cur_off;
        let mut start_byte = source.len();
        let mut end_byte = source.len();
        let mut found_start = false;
        let mut found_end = false;
        for (rel_idx, ch) in source[cur_byte..].char_indices() {
            let byte_idx = cur_byte + rel_idx;
            if !found_start && total >= offset {
                start_byte = byte_idx;
                found_start = true;
            }
            if found_start && !found_end && total >= offset.saturating_add(step) {
                end_byte = byte_idx;
                found_end = true;
                *h.chunk_cursor.lock().unwrap_or_else(|e| e.into_inner()) = (total, byte_idx);
                break;
            }
            total += ch.len_utf16();
        }
        let safe_off = offset.min(total_units);
        let slice = if found_start {
            &source[start_byte..end_byte]
        } else {
            ""
        };
        (slice.to_string(), safe_off, total_units, !found_end)
    };
    Some((h.revision.clone(), data, safe_offset, total_units, done))
}

pub fn held_match_request(
    raw_url: &str,
    req_host: &str,
    origin_host: &str,
    req_type: &str,
) -> u8 {
    // If a legacy snapshot is explicitly held (unit tests), respect its revision boundary.
    if let Ok(g) = HELD_SNAPSHOT.read() {
        if let Some(h) = g.as_ref() {
            if let Some(code) = crate::brave_engine::match_for_revision(
                &h.revision,
                raw_url,
                origin_host,
                req_type,
            ) {
                return code;
            }
            return h.net_matcher.match_request(raw_url, req_host, origin_host, req_type);
        }
    }
    // Production single-engine path: Brave adblock-rust is the sole held engine.
    if let Some(code) = crate::brave_engine::match_for_held(raw_url, origin_host, req_type) {
        return code;
    }
    crate::abp_matcher::MATCH_EMPTY
}

/// Rich network decision (action code + Brave redirect/rewrite detail).
/// Prefers Brave engine directly in production; respects HELD_SNAPSHOT in legacy unit tests.
pub fn held_match_detail(
    raw_url: &str,
    req_host: &str,
    origin_host: &str,
    req_type: &str,
) -> crate::brave_engine::DetailDecision {
    held_match_detail_full(raw_url, "", req_host, origin_host, req_type, "")
}

pub fn held_match_detail_full(
    raw_url: &str,
    source_url: &str,
    req_host: &str,
    origin_host: &str,
    req_type: &str,
    http_method: &str,
) -> crate::brave_engine::DetailDecision {
    if let Ok(g) = HELD_SNAPSHOT.read() {
        if let Some(h) = g.as_ref() {
            if let Some(d) = crate::brave_engine::match_detail_for_revision(
                &h.revision,
                raw_url,
                origin_host,
                req_type,
            ) {
                return d;
            }
            return crate::brave_engine::DetailDecision::legacy(
                h.net_matcher
                    .match_request(raw_url, req_host, origin_host, req_type),
            );
        }
    }
    if let Some(d) = crate::brave_engine::match_detail_for_held_full(
        raw_url,
        source_url,
        origin_host,
        req_type,
        http_method,
    ) {
        return d;
    }
    crate::brave_engine::DetailDecision::legacy(crate::abp_matcher::MATCH_EMPTY)
}

pub fn held_generic_css() -> Option<(String, String)> {
    let g = HELD_SNAPSHOT.read().ok()?;
    let h = g.as_ref()?;
    let css = h.cached_generic_css.get_or_init(|| {
        build_generic_css_filtered(
            &h.generic_selectors_text,
            &h.rejected_generic,
            &FxHashSet::default(),
            200,
        )
    });
    Some((h.revision.clone(), css.clone()))
}

pub fn held_set_rejected_generic(revision: &str, rejected: Vec<String>) -> bool {
    if revision.is_empty() {
        return false;
    }
    let matched = if let Ok(mut g) = HELD_SNAPSHOT.write() {
        if let Some(h) = g.as_mut() {
            if h.revision == revision {
                h.rejected_generic = rejected
                    .iter()
                    .map(|s| s.trim().to_string())
                    .filter(|s| !s.is_empty())
                    .collect();
                h.cached_generic_css = OnceLock::new();
                h.css_validated = true;
                true
            } else {
                false
            }
        } else {
            false
        }
    } else {
        false
    };
    if matched {
        save_rejected_generic(revision, &rejected);
    }
    matched
}

pub fn held_resolve_site_cosmetic_full(
    host: &str,
    include_filtered_generic: bool,
) -> (String, String, Vec<String>) {
    if let Ok(g) = HELD_SNAPSHOT.read() {
        if let Some(h) = g.as_ref() {
            return h.resolve_site_cosmetic_full(host, include_filtered_generic);
        }
    }
    (String::new(), String::new(), Vec::new())
}

pub fn held_resolve_site_cosmetic(host: &str) -> (String, Vec<String>) {
    let (site_css, _gen_css, excluded) = held_resolve_site_cosmetic_full(host, false);
    (site_css, excluded)
}

pub fn held_excluded_generic_domains() -> Vec<String> {
    if let Ok(g) = HELD_SNAPSHOT.read() {
        if let Some(h) = g.as_ref() {
            return h.excluded_generic_domains();
        }
    }
    Vec::new()
}

pub fn held_meta() -> Option<HeldMeta> {
    HELD_SNAPSHOT.read().ok()?.as_ref().map(HeldSnapshot::meta)
}

/// Compiles filter sources directly from `store` keys, raw/gzipped asset
/// byte blobs (decompressed natively with `flate2`), and optional inline
/// sources so Kotlin never inflates multi-MB filter lists into UTF-16 Strings
/// or JSON-escapes them across JNI.
pub fn compile_from_store_and_gz_and_hold(
    store_keys: &[String],
    raw_sources: &[(String, &[u8])],
    inline_sources: &[(String, String)],
    revision: &str,
) -> HeldMeta {
    use std::io::Read as _;
    const MAX_LIST_BYTES: u64 = 16 * 1024 * 1024;
    let mut sources: Vec<(String, String)> =
        Vec::with_capacity(store_keys.len() + raw_sources.len() + inline_sources.len());
    for key in store_keys {
        if let Ok(Some(text)) = crate::store::text_read(key) {
            if !text.trim().is_empty() {
                sources.push((key.clone(), text));
            }
        }
    }
    for (id, bytes) in raw_sources {
        if bytes.is_empty() {
            continue;
        }
        let text = if bytes.len() >= 2 && bytes[0] == 0x1F && bytes[1] == 0x8B {
            let decoder = flate2::read::GzDecoder::new(*bytes);
            let est = bytes.len().saturating_mul(4).min(MAX_LIST_BYTES as usize);
            let mut buf = Vec::with_capacity(est);
            match decoder.take(MAX_LIST_BYTES + 1).read_to_end(&mut buf) {
                Ok(_) if (buf.len() as u64) <= MAX_LIST_BYTES => match String::from_utf8(buf) {
                    Ok(s) => s,
                    Err(_) => continue,
                },
                _ => continue,
            }
        } else {
            match std::str::from_utf8(bytes) {
                Ok(s) => s.to_string(),
                Err(_) => continue,
            }
        };
        if !text.trim().is_empty() {
            sources.push((id.clone(), text));
        }
    }
    for (id, text) in inline_sources {
        if !text.trim().is_empty() {
            sources.push((id.clone(), text.clone()));
        }
    }
    // Single-engine cutover: compile ONLY Brave adblock-rust (MPL-2.0) and skip
    // legacy abp_engine::parse_and_compile + abpcache_ disk/RAM duplication.
    let brave_texts: Vec<String> = sources.iter().map(|(_, t)| t.clone()).collect();
    drop(sources);
    if let Some(bm) = crate::brave_engine::build_and_hold(revision, &brave_texts) {
        if let Ok(mut g) = HELD_SNAPSHOT.write() {
            *g = None;
        }
        return HeldMeta {
            revision: bm.revision,
            network_rule_count: bm.network_rule_count,
            generic_cosmetic_count: bm.generic_cosmetic_count,
            specific_cosmetic_count: bm.specific_cosmetic_count,
            format_version: SNAPSHOT_FORMAT_VERSION,
            raw_network_rules: bm.network_rule_count,
            fallback_count: 0,
            plain_fallback_count: 0,
            css_validated: true,
        };
    }
    let fallback_sources: Vec<(String, String)> = brave_texts
        .into_iter()
        .enumerate()
        .map(|(i, t)| (format!("list{i}"), t))
        .collect();
    let compiled = parse_and_compile(&fallback_sources, revision);
    save_snapshot_cache(revision, &compiled);
    hold_snapshot(revision, compiled)
}

/// Compiles filter sources directly from `store` keys (plus optional inline
/// sources) so Kotlin never has to JSON-escape 4 MB of raw filter lists across JNI.
pub fn compile_from_store_and_hold(
    store_keys: &[String],
    inline_sources: &[(String, String)],
    revision: &str,
) -> HeldMeta {
    compile_from_store_and_gz_and_hold(store_keys, &[], inline_sources, revision)
}

/// Collapse runs of `*` into one (ABP `*` already matches any sequence,
/// so `***` is semantically identical to `*` but canonicalizes dedup keys).
fn fold_wildcards(pattern: &str) -> String {
    if !pattern.contains("**") {
        return pattern.to_string();
    }
    let mut out = String::with_capacity(pattern.len());
    let mut prev_star = false;
    for ch in pattern.chars() {
        if ch == '*' {
            if prev_star {
                continue;
            }
            prev_star = true;
        } else {
            prev_star = false;
        }
        out.push(ch);
    }
    out
}

fn sanitize_tsv(raw: &str) -> Cow<'_, str> {
    if !raw.bytes().any(|b| matches!(b, b'\t' | b'\n' | b'\r')) {
        return Cow::Borrowed(raw);
    }
    Cow::Owned(raw.replace('\t', " ").replace('\n', " ").replace('\r', " "))
}

/// Validates and normalizes a user-created cosmetic selector from Element Zapper.
/// Rejects empty, overly broad (`*`, `html`, `body`, `:root`), or CSS-injection strings.
pub fn sanitize_custom_cosmetic_selector(raw: &str) -> Option<String> {
    let trimmed = raw.trim();
    if trimmed.is_empty() || trimmed.len() > 256 {
        return None;
    }
    if trimmed.contains('{') || trimmed.contains('}') || trimmed.contains(';') || trimmed.contains('\n') || trimmed.contains('\r') {
        return None;
    }
    let lowered = trimmed.to_ascii_lowercase();
    if matches!(lowered.as_str(), "*" | "html" | "body" | ":root" | "head" | "html > body" | "html>body") {
        return None;
    }
    Some(trimmed.to_string())
}

/// Parses a single `host##selector` custom cosmetic rule into `(normalized_host, selector)`.
pub fn parse_custom_cosmetic_rule(raw: &str) -> Option<(String, String)> {
    let (host_raw, sel_raw) = raw.split_once("##")?;
    let host = crate::adblock::normalize_host(Some(host_raw.trim()))?;
    let sel = sanitize_custom_cosmetic_selector(sel_raw)?;
    Some((host, sel))
}

/// Builds deterministic CSS hiding rules for a target host from per-profile custom `host##selector` entries.
pub fn build_custom_cosmetic_css(host_raw: &str, rules: &[String]) -> String {
    let host = match crate::adblock::normalize_host(Some(host_raw)) {
        Some(h) => h,
        None => return String::new(),
    };
    if rules.is_empty() {
        return String::new();
    }
    let candidates: FxHashSet<String> = domain_candidates(&host).into_iter().collect();
    let mut selectors = OrderedSet::default();
    for rule in rules {
        if let Some((rule_host, sel)) = parse_custom_cosmetic_rule(rule) {
            if candidates.contains(&rule_host) {
                selectors.insert(&sel);
            }
        }
    }
    let list = selectors.into_vec();
    if list.is_empty() {
        String::new()
    } else {
        build_chunked_cosmetic_css(&list, 64)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn src(text: &str) -> Vec<(String, String)> {
        vec![("test".to_string(), text.to_string())]
    }
    static HELD_TEST_LOCK: Mutex<()> = Mutex::new(());
    fn pairs(map: &[(String, Vec<String>)], domain: &str) -> Vec<String> {
        map.iter()
            .find(|(d, _)| d == domain)
            .map(|(_, v)| v.clone())
            .unwrap_or_default()
    }

    // Ported from AbpFilterEngineTest.kt compile cases (snapshot-side
    // resolveSiteCosmetic assertions remain covered by the Kotlin tests,
    // which now run against snapshots produced here).
    #[test]
    fn compiles_pure_host_third_party_exceptions_and_options() {
        let sample = "[Adblock Plus 2.0]\n\
            ! Comment line\n\
            ||ads.example.com^\n\
            ||tracker.example.net^$third-party\n\
            @@||allowed-ads.example.com^\n\
            ||media.site.com/delivery/js/abp/js1.js\n\
            ||cdn.site.com/ads/*$script,domain=pornhub.com|~trusted.org\n\
            /\\/ads\\/banner-\\d+\\.js/$script\n\
            ||redirected.com/ad.js$script,redirect=noopjs\n\
            ||paramstrip.com^$removeparam=utm_source\n\
            ||important-ad.com^$important\n";
        let compiled = parse_and_compile(&src(sample), "rev-1");
        assert!(!compiled.compiled_network_tsv.contains("redirected.com"));
        assert!(!compiled.compiled_network_tsv.contains("paramstrip.com"));
        assert!(compiled.compiled_network_tsv.contains("@H1\nads.example.com\n"));
        assert!(compiled.compiled_network_tsv.contains("@H3\ntracker.example.net\n"));
        assert!(compiled.compiled_network_tsv.contains("@HX\nallowed-ads.example.com\n"));
        assert!(compiled
            .compiled_network_tsv
            .contains("media.site.com\t||media.site.com/delivery/js/abp/js1.js"));
        assert!(compiled
            .compiled_network_tsv
            .contains("cdn.site.com\t||cdn.site.com/ads/*"));
        assert!(compiled.compiled_network_tsv.contains("\\/ads\\/banner-\\d+\\.js"));
        assert!(compiled.compiled_network_tsv.contains("important-ad.com\t0\t1\t-1"));
    }

    #[test]
    fn compiles_cosmetic_generic_and_exceptions() {
        let sample = "##.generic-banner-ad\n\
            ##.global-suppressed-ad\n\
            #@#.global-suppressed-ad\n\
            ~safe.org##.excluded-on-safe\n\
            pornhub.com,youporn.com##.adsbytrafficjunky\n\
            pornhub.com##.js_promoItem\n\
            pornhub.com#@#.js_promoItem\n\
            otakudesu.*###overplay\n\
            hanime.tv##.banner-ad-container\n\
            semprot.com##+js(abort-current-script, Math.random)\n\
            pornhub.com##:-abp-properties(width: 300px;)\n";
        let compiled = parse_and_compile(&src(sample), "rev-2");
        let generic: FxHashSet<&str> = compiled.generic_selectors_text.lines().collect();
        assert!(generic.contains(".generic-banner-ad"));
        assert!(generic.contains(".excluded-on-safe"));
        assert!(!generic.contains(".global-suppressed-ad"));
        assert!(!compiled.generic_selectors_text.contains("+js("));
        assert!(!compiled.generic_selectors_text.contains(":-abp-"));

        let ph = pairs(&compiled.specific_rules_by_domain, "pornhub.com");
        assert!(ph.contains(&".adsbytrafficjunky".to_string()));
        let ph_exc = pairs(&compiled.specific_exceptions_by_domain, "pornhub.com");
        assert!(ph_exc.contains(&".js_promoItem".to_string()));
        assert!(pairs(&compiled.specific_rules_by_domain, "otakudesu.*")
            .contains(&"#overplay".to_string()));
        assert!(pairs(&compiled.specific_rules_by_domain, "hanime.tv")
            .contains(&".banner-ad-container".to_string()));
        assert!(pairs(&compiled.excluded_rules_by_domain, "safe.org")
            .contains(&".excluded-on-safe".to_string()));
    }

    #[test]
    fn compiles_bundled_extras_and_shorts() {
        let shorts = "! Youtube Shorts\n\
            youtube.com##ytd-rich-section-renderer:has(a[href^=\"/shorts/\"])\n\
            youtube.com##ytm-reel-shelf-renderer\n\
            youtube.com#?#.ytGridShelfViewModelHost:has-text(Shorts)\n";
        let compiled = parse_and_compile(&src(shorts), "shorts-test");
        let yt = pairs(&compiled.specific_rules_by_domain, "youtube.com");
        assert!(yt.contains(&"ytd-rich-section-renderer:has(a[href^=\"/shorts/\"])".to_string()));
        assert!(yt.contains(&"ytm-reel-shelf-renderer".to_string()));
        assert!(!yt.iter().any(|s| s.contains(":has-text(")));

        let extra = "||velvetloom.net^\n\
            ||clickcandy2.com^\n\
            ##.ad-event\n\
            ##.bloxkln\n\
            otakudesu.*##.box_item_ads\n\
            youtube.com,youtube-nocookie.com##.ytp-ad-overlay-container\n";
        let compiled2 = parse_and_compile(&src(extra), "extra-test");
        assert!(compiled2.compiled_network_tsv.contains("velvetloom.net"));
        assert!(compiled2.compiled_network_tsv.contains("clickcandy2.com"));
        let generic: FxHashSet<&str> = compiled2.generic_selectors_text.lines().collect();
        assert!(generic.contains(".ad-event"));
        assert!(generic.contains(".bloxkln"));
        assert!(pairs(&compiled2.specific_rules_by_domain, "youtube.com")
            .contains(&".ytp-ad-overlay-container".to_string()));
        assert!(pairs(&compiled2.specific_rules_by_domain, "otakudesu.*")
            .contains(&".box_item_ads".to_string()));
    }

    #[test]
    fn tk_bucket_uses_rarest_token() {
        // Token frequencies: shared=3, alpha=2, beta=1. The old
        // longest-token heuristic would key every rule by "shared";
        // rarest-token keying must surface only alpha/beta buckets.
        let sample = "*shared*alpha*.js\n*shared*beta*.js\n*shared*alpha*.js\n";
        let compiled = parse_and_compile(&src(sample), "tk-test");
        let tsv = &compiled.compiled_network_tsv;
        assert!(tsv.contains("beta\t*shared*beta*.js"), "tsv: {tsv}");
        // The two identical alpha rules collapse via Pass 4 exact dedup.
        assert_eq!(tsv.matches("alpha\t*shared*alpha*.js").count(), 1, "tsv: {tsv}");
        assert!(!tsv.contains("shared\t"), "tsv: {tsv}");
    }

    #[test]
    fn held_snapshot_resolves_cosmetic_and_chunks() {
        let _guard = HELD_TEST_LOCK.lock().unwrap_or_else(|e| e.into_inner());
        let sample = "||ads.example.com^\nexample.com##.ad1\nexample.com##.ad2\n~safe.org##.gen\n##.gen\n##.bad-sel\n";
        let compiled = parse_and_compile(&src(sample), "held-test");
        let meta = hold_snapshot("held-test", compiled);
        assert_eq!(meta.revision, "held-test");
        assert_eq!(
            held_match_request("https://ads.example.com/a.js", "ads.example.com", "site.org", "script"),
            crate::abp_matcher::MATCH_BLOCK
        );
        assert!(held_chunk("net", 0, 1024).is_none());
        let (css, exc) = held_resolve_site_cosmetic("https://www.example.com/page");
        assert_eq!(
            css,
            ".ad1,\n.ad2 {\n  display: none !important;\n  visibility: hidden !important;\n  height: 0 !important;\n  min-height: 0 !important;\n  pointer-events: none !important;\n}\n"
        );
        assert!(exc.is_empty());
        let (_, safe_gen, safe_exc) = held_resolve_site_cosmetic_full("safe.org", true);
        assert!(safe_exc.contains(&".gen".to_string()));
        assert!(!safe_gen.contains(".gen"));
        assert!(held_excluded_generic_domains().contains(&"safe.org".to_string()));
        let (rev, chunk, off, total, done) = held_chunk("css", 0, 1024).unwrap();
        assert_eq!(rev, "held-test");
        assert_eq!(off, 0);
        assert_eq!(chunk.len(), total);
        assert!(done);
        let dir = std::env::temp_dir().join(format!("dextop-abp-test-{}", std::process::id()));
        let _ = crate::store::init(&dir.to_string_lossy());
        assert!(held_set_rejected_generic("held-test", vec![".bad-sel".to_string()]));
        let (_, gen_css) = held_generic_css().unwrap();
        assert!(gen_css.contains(".gen"));
        assert!(!gen_css.contains(".bad-sel"));
        release_held();
        assert!(held_meta().is_none());
        assert_eq!(
            held_match_request("https://ads.example.com/a.js", "ads.example.com", "site.org", "script"),
            crate::abp_matcher::MATCH_EMPTY
        );
        let _ = crate::store::delete("abpcssrej_held-test");
    }

    #[test]
    fn snapshot_cache_round_trip_and_corrupt_miss() {
        let _guard = HELD_TEST_LOCK.lock().unwrap_or_else(|e| e.into_inner());
        let dir = std::env::temp_dir().join(format!("dextop-abp-test-{}", std::process::id()));
        let dir_s = dir.to_string_lossy().into_owned();
        assert!(crate::store::init(&dir_s));
        let compiled = parse_and_compile(
            &src("||ads.example.com^\nexample.com##.ad1\n"),
            "rev-cache-test",
        );
        save_snapshot_cache("rev-cache-test", &compiled);
        let loaded = load_snapshot_cache("rev-cache-test").expect("cache hit");
        assert_eq!(loaded.compiled_network_tsv, compiled.compiled_network_tsv);
        assert_eq!(loaded.specific_rules_by_domain, compiled.specific_rules_by_domain);
        assert_eq!(loaded.network_rule_count, compiled.network_rule_count);
        assert_eq!(loaded.format_version, compiled.format_version);
        assert_eq!(loaded.raw_network_rules, compiled.raw_network_rules);
        assert!(crate::store::bytes_write("abpcache_rev-corrupt-test", b"not postcard").unwrap());
        assert!(load_snapshot_cache("rev-corrupt-test").is_none());
        // A blob from an incompatible format version is a clean miss.
        let mut future = parse_and_compile(&src("||ads.example.com^\n"), "rev-future-test");
        future.format_version = 999;
        save_snapshot_cache("rev-future-test", &future);
        assert!(load_snapshot_cache("rev-future-test").is_none());
        // Saving a newer cache prunes older abpcache_* entries.
        assert!(crate::store::stat("abpcache_rev-cache-test").unwrap().is_none());
        let _ = crate::store::delete("abpcache_rev-future-test");
        let _ = crate::store::delete("abpcache_rev-cache-test");
        let _ = crate::store::delete("abpcache_rev-corrupt-test");
    }

    #[test]
    fn compiles_large_synthetic_list() {
        let mut text = String::with_capacity(80_000 * 36);
        for i in 0..80_000 {
            text.push_str(&format!("||ads{i}.example.com/banner{i}/ad.js\n"));
        }
        let compiled = parse_and_compile(&src(&text), "big-test");
        assert_eq!(compiled.network_rule_count, 80_000);
    }

    #[test]
    fn badfilter_removes_only_exact_match() {
        let sample = "||ads.example.com/banner.js\n\
            ||ads.example.com/banner.js$badfilter\n\
            ||ads.example.com/banner.js$script\n\
            ||gone.example.com^$badfilter\n\
            ||keep.example.com^\n";
        let compiled = parse_and_compile(&src(sample), "badfilter-test");
        let tsv = &compiled.compiled_network_tsv;
        // Exact target and its carrier are gone; the $script twin survives.
        assert_eq!(tsv.matches("banner.js").count(), 1, "tsv: {tsv}");
        assert!(
            tsv.contains("ads.example.com\t||ads.example.com/banner.js\t0\t0\t-1\t1\t0\t\t"),
            "tsv: {tsv}"
        );
        assert!(tsv.contains("@H1\nkeep.example.com\n"), "tsv: {tsv}");
        assert!(!tsv.contains("gone.example.com"), "tsv: {tsv}");
        assert_eq!(compiled.raw_network_rules, 5);
        assert_eq!(compiled.network_rule_count, 2);
    }

    #[test]
    fn exact_duplicates_collapse_across_sources() {
        let a = "||ads.example.com/banner.js\n*trackpx*\n";
        let compiled = parse_and_compile(
            &[("a".to_string(), a.to_string()), ("b".to_string(), a.to_string())],
            "dedup-test",
        );
        let tsv = &compiled.compiled_network_tsv;
        assert_eq!(tsv.matches("banner.js").count(), 1, "tsv: {tsv}");
        assert_eq!(tsv.matches("*trackpx*").count(), 1, "tsv: {tsv}");
        assert_eq!(compiled.raw_network_rules, 4);
        assert_eq!(compiled.network_rule_count, 2);
    }

    #[test]
    fn domain_order_canonicalizes_for_dedup() {
        let sample = "||ads.example.com/x.js$domain=b.com|a.com|b.com\n\
            ||ads.example.com/x.js$domain=a.com|b.com\n";
        let compiled = parse_and_compile(&src(sample), "dom-test");
        let tsv = &compiled.compiled_network_tsv;
        assert_eq!(tsv.matches("x.js").count(), 1, "tsv: {tsv}");
        assert!(tsv.contains("a.com|b.com"), "tsv: {tsv}");
    }

    #[test]
    fn host_path_subsumption_keeps_guarded_rules() {
        let sample = "||ads.example.com^\n\
            ||ads.example.com/plain.js\n\
            ||sub.ads.example.com/sub.js\n\
            ||ads.example.com/imp.js$important\n\
            @@||ads.example.com/exc.js\n\
            ||ads.example.com/tp.js$third-party\n\
            ||ads.example.com/sc.js$script\n";
        let compiled = parse_and_compile(&src(sample), "subs-test");
        let tsv = &compiled.compiled_network_tsv;
        assert!(tsv.contains("@H1\nads.example.com\n"), "tsv: {tsv}");
        for gone in ["plain.js", "sub.js"] {
            assert!(!tsv.contains(gone), "tsv: {tsv}");
        }
        for kept in ["imp.js", "exc.js", "tp.js", "sc.js"] {
            assert!(tsv.contains(kept), "tsv: {tsv}");
        }
    }

    #[test]
    fn stop_tokens_land_in_fallback_with_metrics() {
        let sample = "*cdn*\n||ads.example.com/banner.js\n/\\/banner-\\d+\\.js/\n";
        let compiled = parse_and_compile(&src(sample), "metrics-test");
        // *cdn* has no candidate token now -> empty-token fallback line.
        assert!(
            compiled
                .compiled_network_tsv
                .contains("\t*cdn*\t0\t"),
            "tsv: {}",
            compiled.compiled_network_tsv
        );
        assert_eq!(compiled.plain_fallback_count, 1);
        assert_eq!(compiled.fallback_count, 2);
        assert_eq!(compiled.format_version, SNAPSHOT_FORMAT_VERSION);
    }

    #[test]
    fn domain_candidates_and_chunked_css() {
        let cands = domain_candidates("Sub.Otakudesu.Blog.");
        assert_eq!(
            cands,
            vec!["sub.otakudesu.blog", "sub.*", "otakudesu.blog", "otakudesu.*", "blog"]
        );
        assert!(domain_candidates("   ").is_empty());

        let css = build_chunked_cosmetic_css(&[".a".to_string(), ".b".to_string(), ".c".to_string()], 2);
        assert_eq!(css.matches("display: none !important;").count(), 2);
        assert!(css.contains(".a,\n.b {"));
        assert!(css.contains(".c {"));
        assert_eq!(build_chunked_cosmetic_css(&[], 150), "");
    }

    #[test]
    fn wildcard_after_host_goes_to_tk_and_survives_pass6() {
        let sample = "||ads.com^\n||ads.com*foo\n||ads.com&bar\n||ads.com=baz\n";
        let compiled = parse_and_compile(&src(sample), "wc-host-test");
        let tsv = &compiled.compiled_network_tsv;
        assert!(tsv.contains("||ads.com*foo"), "tsv: {tsv}");
        assert!(tsv.contains("||ads.com&bar"), "tsv: {tsv}");
        assert!(tsv.contains("||ads.com=baz"), "tsv: {tsv}");
        let m = crate::abp_matcher::NetMatcher::from_tsv(tsv);
        assert_eq!(
            m.match_request(
                "https://ads.company.com/foo",
                "ads.company.com",
                "site.org",
                "script"
            ),
            crate::abp_matcher::MATCH_BLOCK
        );
    }

    #[test]
    fn skips_extended_adguard_rules() {
        let sample = "example.com#%#//scriptlet('abort')\n\
            example.com#@%#//scriptlet('abort')\n\
            example.com#$?#.ad { display: none; }\n\
            example.com#@$?#.ad { display: none; }\n\
            example.com##.real-ad\n";
        let compiled = parse_and_compile(&src(sample), "ag-ext-test");
        assert!(compiled.compiled_network_tsv.trim().ends_with("@TK"));
        assert_eq!(pairs(&compiled.specific_rules_by_domain, "example.com"), vec![".real-ad"]);
    }

    #[test]
    fn oversized_gzip_list_is_rejected_cleanly() {
        let _guard = HELD_TEST_LOCK.lock().unwrap_or_else(|e| e.into_inner());
        use flate2::write::GzEncoder;
        use flate2::Compression;
        use std::io::Write as _;
        let dir = std::env::temp_dir().join(format!("dextop-abp-test-{}", std::process::id()));
        let _ = crate::store::init(&dir.to_string_lossy());
        let mut enc = GzEncoder::new(Vec::new(), Compression::fast());
        let chunk = vec![b'!'; 1024 * 1024];
        for _ in 0..17 {
            enc.write_all(&chunk).unwrap();
        }
        let gz = enc.finish().unwrap();
        let meta = compile_from_store_and_gz_and_hold(
            &[],
            &[("oversized".to_string(), &gz)],
            &[("ok".to_string(), "||keep.example.com^\n".to_string())],
            "rev-gz-limit-test",
        );
        assert_eq!(meta.network_rule_count, 1);
        let _ = crate::store::delete("abpcache_rev-gz-limit-test");
        release_held();
    }

    #[test]
    fn custom_cosmetic_rules_sanitize_and_match_subdomains() {
        assert!(sanitize_custom_cosmetic_selector("body").is_none());
        assert!(sanitize_custom_cosmetic_selector("*").is_none());
        assert!(sanitize_custom_cosmetic_selector("div{color:red}").is_none());
        assert_eq!(
            sanitize_custom_cosmetic_selector(".cookie-banner"),
            Some(".cookie-banner".to_string())
        );

        let rules = vec![
            "example.com##.promo-bar".to_string(),
            "other.com##.skip-me".to_string(),
            "example.com##body".to_string(),
            "sub.example.com###sticky-cta".to_string(),
        ];
        let css = build_custom_cosmetic_css("https://sub.example.com/article", &rules);
        assert!(css.contains(".promo-bar"));
        assert!(css.contains("#sticky-cta"));
        assert!(!css.contains(".skip-me"));
        assert!(!css.contains("body{"));
    }
}
