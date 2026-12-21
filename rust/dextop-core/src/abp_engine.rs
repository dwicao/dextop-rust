//! Port of Kotlin `AbpFilterEngine.parseAndCompile`: EasyList/ABP filter
//! syntax parser & compiler producing the same outputs as the original:
//! 1) compact TSV network payload with pure-host (@H1/@H3/@HX), optioned-host
//!    (@HO), host+path (@HP), and token/regex (@TK) buckets for JS lookup,
//! 2) generic cosmetic selectors text,
//! 3) domain-indexed specific/exception/excluded cosmetic maps.
//!
//! LinkedHashSet insertion-order semantics of the Kotlin original are
//! preserved with an ordered-set helper.

use rustc_hash::{FxHashMap, FxHashSet};
use serde::{Deserialize, Serialize};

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
pub const SNAPSHOT_FORMAT_VERSION: u32 = 1;

#[derive(Default)]
struct OrderedSet {
    vec: Vec<String>,
    set: FxHashSet<String>,
}

impl OrderedSet {
    fn insert(&mut self, value: &str) -> bool {
        // Check membership before allocating: duplicates (common in
        // filter lists) used to pay for two throwaway Strings.
        if self.set.contains(value) {
            return false;
        }
        let owned = value.to_string();
        self.set.insert(owned.clone());
        self.vec.push(owned);
        true
    }
    fn contains(&self, value: &str) -> bool {
        self.set.contains(value)
    }
    fn remove_all(&mut self, others: &OrderedSet) {
        if others.vec.is_empty() {
            return;
        }
        self.vec.retain(|v| !others.set.contains(v));
        self.set = self.vec.iter().cloned().collect();
    }
    fn len(&self) -> usize {
        self.vec.len()
    }
    fn iter(&self) -> impl Iterator<Item = &String> {
        self.vec.iter()
    }
}

/// Domain -> ordered selector set, preserving first-encounter domain order.
#[derive(Default)]
struct DomainMap {
    entries: Vec<(String, OrderedSet)>,
    index: FxHashMap<String, usize>,
}

impl DomainMap {
    fn get_or_insert(&mut self, domain: &str) -> &mut OrderedSet {
        if let Some(&idx) = self.index.get(domain) {
            return &mut self.entries[idx].1;
        }
        let idx = self.entries.len();
        self.index.insert(domain.to_string(), idx);
        self.entries.push((domain.to_string(), OrderedSet::default()));
        &mut self.entries[idx].1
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
    /// Per-domain pre-joined cosmetic CSS (same rendering the Kotlin
    /// `buildChunkedCosmeticCss` produced from `specific_rules_by_domain`).
    pub specific_css_by_domain: Vec<(String, String)>,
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

/// One accepted network rule collected by the parse loop. The multi-pass
/// optimization pipeline (badfilter resolution, exact dedup, host
/// subsumption) operates on this list before anything is emitted into
/// the TSV buckets.
struct NetEntry {
    pattern: String,
    host: String,
    kind: NetKind,
    is_regex: bool,
    candidates: Vec<String>,
    suffix: String,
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

/// One `@TK` bucket entry collected during parsing. The bucket key token
/// is chosen only after all rules are seen (rarest-token selection), so
/// entries carry every candidate literal token extracted from the pattern.
struct TkEntry {
    pattern: String,
    is_regex: bool,
    candidates: Vec<String>,
    opts_suffix: String,
}

pub fn parse_and_compile(sources: &[(String, String)], revision: &str) -> CompiledSnapshot {
    let _ = revision; // revision is carried by the Kotlin snapshot wrapper
    let mut h1_hosts = OrderedSet::default();
    let mut h3_hosts = OrderedSet::default();
    let mut hx_hosts = OrderedSet::default();
    let mut entries: Vec<NetEntry> = Vec::new();

    let mut generic_cosmetic = OrderedSet::default();
    let mut global_cosmetic_exc = OrderedSet::default();
    let mut specific_rules = DomainMap::default();
    let mut specific_exceptions = DomainMap::default();
    let mut excluded_rules = DomainMap::default();
    let mut specific_cosmetic_count: i64 = 0;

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
            if line.contains("#?#") || line.contains("#$#") || line.contains("#@?#") || line.contains("#@$#") {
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
                            let d = normalize_rule_domain(raw_dom.trim_start_matches('~'));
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

            let opts = parse_network_options(&raw_opts);
            if !opts.supported {
                continue;
            }

            let exc_flag = if is_exception { "1" } else { "0" };
            let imp_flag = if opts.important { "1" } else { "0" };
            let has_domains = !opts.domain_include.is_empty() || !opts.domain_exclude.is_empty();

            let opts_suffix = format!(
                "{exc_flag}\t{imp_flag}\t{}\t{}\t{}\t{}\t{}",
                opts.third_party,
                opts.type_include_mask,
                opts.type_exclude_mask,
                opts.domain_include,
                opts.domain_exclude
            );

            let lower_pattern = fold_wildcards(&raw_pattern.to_lowercase());
            if let Some(after_anchor) = lower_pattern.strip_prefix("||") {
                let sep_idx = index_of_first_host_terminator(after_anchor);
                let (host_candidate, remainder) = match sep_idx {
                    Some(i) => (&after_anchor[..i], &after_anchor[i..]),
                    None => (after_anchor, ""),
                };
                if !host_candidate.is_empty() && is_simple_host(host_candidate) {
                    let is_pure_host = remainder.is_empty() || remainder == "^" || remainder == "^*";
                    entries.push(NetEntry {
                        pattern: lower_pattern.clone(),
                        host: host_candidate.to_string(),
                        kind: if is_pure_host {
                            NetKind::PureHost
                        } else {
                            NetKind::HostPath
                        },
                        is_regex: false,
                        candidates: Vec::new(),
                        suffix: opts_suffix.clone(),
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

            let is_regex = raw_pattern.len() > 2 && raw_pattern.starts_with('/') && raw_pattern.ends_with('/');
            if is_regex {
                let regex_body = &raw_pattern[1..raw_pattern.len() - 1];
                if !regex_body.contains('\t') && !regex_body.contains('\n') {
                    // Regex rules keep the empty bucket key (JS fallback
                    // scan): a literal token from the regex source is not
                    // guaranteed to appear in every matching URL.
                    entries.push(NetEntry {
                        pattern: regex_body.to_string(),
                        host: String::new(),
                        kind: NetKind::General,
                        is_regex: true,
                        candidates: Vec::new(),
                        suffix: opts_suffix.clone(),
                        exc: is_exception,
                        imp: opts.important,
                        badfilter: opts.badfilter,
                        third_party: opts.third_party,
                        type_inc: opts.type_include_mask,
                        type_exc: opts.type_exclude_mask,
                        has_domains,
                    });
                }
            } else {
                entries.push(NetEntry {
                    pattern: lower_pattern.clone(),
                    host: String::new(),
                    kind: NetKind::General,
                    is_regex: false,
                    candidates: extract_tokens(&lower_pattern),
                    suffix: opts_suffix.clone(),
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
    }

    let raw_network_rules = entries.len() as i64;

    // Pass 3: $badfilter resolution. A carrier disables the entry with
    // the identical canonical key (exception flag + pattern + options
    // suffix, which is already canonical via bitmasks and sorted domain
    // lists); carriers themselves never reach the snapshot.
    let entry_key = |e: &NetEntry| -> String {
        format!(
            "{}\t{}\t{}",
            if e.exc { "1" } else { "0" },
            e.pattern,
            e.suffix
        )
    };
    let badfilter_keys: FxHashSet<String> = entries
        .iter()
        .filter(|e| e.badfilter)
        .map(&entry_key)
        .collect();
    let entries: Vec<NetEntry> = entries
        .into_iter()
        .filter(|e| !e.badfilter && !badfilter_keys.contains(&entry_key(e)))
        .collect();

    // Pass 6 (narrow): drop host-path entries already covered by an
    // unconditional pure-host block (same host or a subdomain). Guards:
    // the subsumed entry must be a plain block with no options at all,
    // and the covering host rule must be unconditional.
    let h1_set: FxHashSet<String> = entries
        .iter()
        .filter(|e| {
            e.kind == NetKind::PureHost
                && !e.exc
                && e.third_party == -1
                && !e.imp
                && e.type_inc == 0
                && e.type_exc == 0
                && !e.has_domains
        })
        .map(|e| e.host.clone())
        .collect();
    let covered_by_h1 = |host: &str| -> bool {
        let mut cand = host;
        loop {
            if h1_set.contains(cand) {
                return true;
            }
            match cand.find('.') {
                Some(i) => cand = &cand[i + 1..],
                None => return false,
            }
        }
    };
    let entries: Vec<NetEntry> = entries
        .into_iter()
        .filter(|e| {
            !(e.kind == NetKind::HostPath
                && !e.exc
                && !e.imp
                && e.third_party == -1
                && e.type_inc == 0
                && e.type_exc == 0
                && !e.has_domains
                && covered_by_h1(&e.host))
        })
        .collect();

    // Emission into buckets, with Pass 4 exact dedup for HO/HP lines.
    let mut ho_lines: Vec<String> = Vec::new();
    let mut hp_lines: Vec<String> = Vec::new();
    let mut tk_entries: Vec<TkEntry> = Vec::new();
    let mut seen_lines: FxHashSet<String> = FxHashSet::default();
    for e in &entries {
        match e.kind {
            NetKind::PureHost => {
                let complex = e.imp || e.type_inc != 0 || e.type_exc != 0 || e.has_domains;
                if !complex && e.third_party == -1 && !e.exc {
                    h1_hosts.insert(&e.host);
                } else if !complex && e.third_party == -1 && e.exc {
                    hx_hosts.insert(&e.host);
                } else if !complex && !e.exc && e.third_party == 1 {
                    h3_hosts.insert(&e.host);
                } else {
                    let line = format!("{}\t{}", e.host, e.suffix);
                    if seen_lines.insert(line.clone()) {
                        ho_lines.push(line);
                    }
                }
            }
            NetKind::HostPath => {
                let line = format!("{}\t{}\t{}", e.host, sanitize_tsv(&e.pattern), e.suffix);
                if seen_lines.insert(line.clone()) {
                    hp_lines.push(line);
                }
            }
            NetKind::General => {
                tk_entries.push(TkEntry {
                    pattern: e.pattern.clone(),
                    is_regex: e.is_regex,
                    candidates: e.candidates.clone(),
                    opts_suffix: e.suffix.clone(),
                });
            }
        }
    }
    // Pass 4: exact dedup for token-bucket entries.
    let mut seen_tk: FxHashSet<(String, bool, String)> = FxHashSet::default();
    tk_entries.retain(|t| seen_tk.insert((t.pattern.clone(), t.is_regex, t.opts_suffix.clone())));

    // Rarest-token bucket keys for @TK: count each candidate token once
    // per rule, then key every rule by its least frequent candidate
    // (ties: longest token, then lexicographic) so JS token lookup only
    // surfaces a handful of candidates per request URL.
    let mut token_freq: FxHashMap<&str, u32> = FxHashMap::default();
    for entry in &tk_entries {
        for tok in &entry.candidates {
            *token_freq.entry(tok.as_str()).or_insert(0) += 1;
        }
    }
    let mut tk_lines: Vec<String> = Vec::with_capacity(tk_entries.len());
    let mut fallback_count: i64 = 0;
    let mut plain_fallback_count: i64 = 0;
    for entry in &tk_entries {
        if entry.is_regex {
            fallback_count += 1;
            tk_lines.push(format!(
                "\t{}\t1\t{}",
                entry.pattern, entry.opts_suffix
            ));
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
        tk_lines.push(format!(
            "{token}\t{}\t0\t{}",
            sanitize_tsv(&entry.pattern),
            entry.opts_suffix
        ));
    }

    if !global_cosmetic_exc.vec.is_empty() {
        generic_cosmetic.remove_all(&global_cosmetic_exc);
    }

    let mut network = String::new();
    network.push_str("@H1\n");
    for h in h1_hosts.iter() {
        network.push_str(h);
        network.push('\n');
    }
    network.push_str("@H3\n");
    for h in h3_hosts.iter() {
        if !h1_hosts.contains(h) {
            network.push_str(h);
            network.push('\n');
        }
    }
    network.push_str("@HX\n");
    for h in hx_hosts.iter() {
        network.push_str(h);
        network.push('\n');
    }
    network.push_str("@HO\n");
    for l in &ho_lines {
        network.push_str(l);
        network.push('\n');
    }
    network.push_str("@HP\n");
    for l in &hp_lines {
        network.push_str(l);
        network.push('\n');
    }
    network.push_str("@TK\n");
    for l in &tk_lines {
        network.push_str(l);
        network.push('\n');
    }

    let to_pairs = |map: DomainMap| -> Vec<(String, Vec<String>)> {
        map.entries
            .into_iter()
            .map(|(d, set)| (d, set.vec))
            .collect()
    };

    let specific_pairs = to_pairs(specific_rules);
    let specific_css_by_domain: Vec<(String, String)> = specific_pairs
        .iter()
        .map(|(domain, selectors)| (domain.clone(), build_cosmetic_css(selectors)))
        .collect();

    let h3_emitted = h3_hosts.iter().filter(|h| !h1_hosts.contains(h)).count() as i64;
    let network_rule_count = h1_hosts.len() as i64
        + hx_hosts.len() as i64
        + h3_emitted
        + ho_lines.len() as i64
        + hp_lines.len() as i64
        + tk_entries.len() as i64;

    CompiledSnapshot {
        compiled_network_tsv: network,
        generic_selectors_text: generic_cosmetic.vec.join("\n"),
        network_rule_count,
        generic_cosmetic_count: generic_cosmetic.len() as i64,
        specific_cosmetic_count,
        specific_rules_by_domain: specific_pairs,
        specific_exceptions_by_domain: to_pairs(specific_exceptions),
        excluded_rules_by_domain: to_pairs(excluded_rules),
        global_cosmetic_exceptions: global_cosmetic_exc.vec,
        specific_css_by_domain,
        format_version: SNAPSHOT_FORMAT_VERSION,
        raw_network_rules,
        fallback_count,
        plain_fallback_count,
    }
}

fn is_valid_standard_css_selector(selector: &str) -> bool {
    if selector.is_empty() || selector.chars().count() > 512 {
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
    // Regex (ignore case):
    // :-(?:abp|ext)-|:has-text\(|:xpath\(|:matches-(?:css|path)\(|:style\(|:upward\(|:remove\(|:min-text-length\(|^\+js\(
    let lower = selector.to_lowercase();
    const NEEDLES: &[&str] = &[
        ":-abp-",
        ":-ext-",
        ":has-text(",
        ":xpath(",
        ":matches-css(",
        ":matches-path(",
        ":style(",
        ":upward(",
        ":remove(",
        ":min-text-length(",
    ];
    if NEEDLES.iter().any(|n| lower.contains(n)) {
        return true;
    }
    lower.starts_with("+js(")
}

fn normalize_rule_domain(raw: &str) -> String {
    let trimmed = raw.trim().to_lowercase().trim_end_matches('.').to_string();
    if trimmed.is_empty() || trimmed.contains(' ') || !trimmed.contains('.') {
        return String::new();
    }
    trimmed
}

fn split_pattern_and_options(body: &str) -> (String, String) {
    if body.starts_with('/') {
        if let Some(last_slash) = body.rfind('/') {
            if last_slash > 0 {
                let after_slash = &body[last_slash + 1..];
                match after_slash.find('$') {
                    Some(dollar_idx) => {
                        return (
                            body[..last_slash + 1 + dollar_idx].to_string(),
                            after_slash[dollar_idx + 1..].to_string(),
                        );
                    }
                    None => return (body.to_string(), String::new()),
                }
            }
        }
    }
    match body.rfind('$') {
        Some(dollar_idx) if dollar_idx > 0 => (
            body[..dollar_idx].to_string(),
            body[dollar_idx + 1..].to_string(),
        ),
        _ => (body.to_string(), String::new()),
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

/// Joins selectors into chunked cosmetic CSS (same rule template used across Rust & Kotlin).
pub fn build_chunked_cosmetic_css(selectors: &[String], chunk_size: usize) -> String {
    const RULE_SUFFIX: &str = " {\n  display: none !important;\n  visibility: hidden !important;\n  height: 0 !important;\n  min-height: 0 !important;\n  pointer-events: none !important;\n}\n";
    if selectors.is_empty() {
        return String::new();
    }
    let size = chunk_size.max(1);
    let mut out = String::with_capacity(selectors.len() * 24);
    for batch in selectors.chunks(size) {
        out.push_str(&batch.join(",\n"));
        out.push_str(RULE_SUFFIX);
    }
    out
}

/// Joins selectors into cosmetic CSS exactly like the Kotlin
/// `buildChunkedCosmeticCss` (batches of 150, same rule template).
fn build_cosmetic_css(selectors: &[String]) -> String {
    build_chunked_cosmetic_css(selectors, 150)
}

fn snapshot_cache_name(revision: &str) -> Option<String> {
    if revision.is_empty() || revision.len() > 180 {
        return None;
    }
    Some(format!("abpcache_{revision}"))
}

/// Persists a compiled snapshot (postcard blob) in the Rust store under
/// the compile revision's fingerprint so cold starts can skip re-parsing
/// every filter list. Best-effort: any failure just recompiles next time.
pub fn save_snapshot_cache(revision: &str, snapshot: &CompiledSnapshot) {
    let Some(name) = snapshot_cache_name(revision) else {
        return;
    };
    if let Ok(bytes) = postcard::to_allocvec(snapshot) {
        let _ = crate::store::bytes_write(&name, &bytes);
    }
}

/// Loads a cached snapshot for `revision`; None on miss or corrupt blob.
pub fn load_snapshot_cache(revision: &str) -> Option<CompiledSnapshot> {
    let name = snapshot_cache_name(revision)?;
    let bytes = crate::store::bytes_read(&name).ok()??;
    let snapshot: CompiledSnapshot = postcard::from_bytes(&bytes).ok()?;
    if snapshot.format_version != SNAPSHOT_FORMAT_VERSION {
        return None;
    }
    Some(snapshot)
}

/// Collapse runs of `*` into one (ABP `*` already matches any sequence,
/// so `***` is semantically identical to `*` but canonicalizes dedup keys).
fn fold_wildcards(pattern: &str) -> String {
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

fn sanitize_tsv(raw: &str) -> String {
    raw.replace('\t', " ").replace('\n', " ").replace('\r', " ")
}

#[cfg(test)]
mod tests {
    use super::*;

    fn src(text: &str) -> Vec<(String, String)> {
        vec![("test".to_string(), text.to_string())]
    }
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
    fn specific_css_prejoined_matches_kotlin_rendering() {
        let sample = "example.com##.ad1\nexample.com##.ad2\n";
        let compiled = parse_and_compile(&src(sample), "css-test");
        let css = compiled
            .specific_css_by_domain
            .iter()
            .find(|(d, _)| d == "example.com")
            .map(|(_, c)| c.clone())
            .expect("example.com css");
        assert_eq!(
            css,
            ".ad1,\n.ad2 {\n  display: none !important;\n  visibility: hidden !important;\n  height: 0 !important;\n  min-height: 0 !important;\n  pointer-events: none !important;\n}\n"
        );
    }

    #[test]
    fn snapshot_cache_round_trip_and_corrupt_miss() {
        let dir = std::env::temp_dir().join(format!("dextop-store-test-{}", std::process::id()));
        let dir_s = dir.to_string_lossy().into_owned();
        assert!(crate::store::init(&dir_s));
        let compiled = parse_and_compile(
            &src("||ads.example.com^\nexample.com##.ad1\n"),
            "rev-cache-test",
        );
        save_snapshot_cache("rev-cache-test", &compiled);
        let loaded = load_snapshot_cache("rev-cache-test").expect("cache hit");
        assert_eq!(loaded.compiled_network_tsv, compiled.compiled_network_tsv);
        assert_eq!(loaded.specific_css_by_domain, compiled.specific_css_by_domain);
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
}
