//! Clean-room pure-Rust `iorate/ublacklist` (MIT) rule parser & matcher.
//!
//! Supports:
//! - Match patterns: `*://*.example.com/*`, `https://spam.io/path*`, `example.com`
//! - Allowlist rules prefixed with `@` (e.g. `@*://docs.example.com/*`)
//! - Regex rules `/pattern/`
//! - `#` comments and blank lines
//!
//! Compiled rules live in a small process-wide snapshot updated from Kotlin/RustStore.

use crate::url_rewriter::parse_url;
use regex_lite::Regex;
use serde::Serialize;

#[derive(Clone, Debug)]
enum RuleMatcher {
    DomainExactOrSub(String),
    MatchPattern(Regex),
    Regex(Regex),
}

impl RuleMatcher {
    fn matches(&self, url: &str, host: &str) -> bool {
        match self {
            RuleMatcher::DomainExactOrSub(d) => {
                host == d.as_str() || host.ends_with(&format!(".{d}"))
            }
            RuleMatcher::MatchPattern(re) | RuleMatcher::Regex(re) => re.is_match(url),
        }
    }
}

#[derive(Clone, Debug)]
pub struct SearchRule {
    pub raw: String,
    pub allow: bool,
    matcher: RuleMatcher,
}

#[derive(Clone, Debug, Default)]
pub struct SearchRuleSet {
    rules: Vec<SearchRule>,
}

#[derive(Clone, Debug, Serialize)]
pub struct FilterDecision {
    pub url: String,
    pub blocked: bool,
    pub matched_rule: Option<String>,
}

fn compile_match_pattern(pattern: &str) -> Option<Regex> {
    // Convert Chrome/uBlacklist match pattern (`scheme://host/path`) into regex.
    let (scheme_pat, rest) = pattern.split_once("://")?;
    let (host_pat, path_pat) = match rest.find('/') {
        Some(i) => (&rest[..i], &rest[i..]),
        None => (rest, "/*"),
    };
    let scheme_re = if scheme_pat == "*" {
        "https?"
    } else {
        let s = scheme_pat.to_ascii_lowercase();
        if s != "http" && s != "https" {
            return None;
        }
        return compile_match_pattern_with_scheme(scheme_pat, host_pat, path_pat);
    };
    compile_match_pattern_with_scheme(scheme_re, host_pat, path_pat)
}

fn compile_match_pattern_with_scheme(scheme_re: &str, host_pat: &str, path_pat: &str) -> Option<Regex> {
    let host_re = if host_pat == "*" {
        "[^/]+".to_string()
    } else if let Some(sub) = host_pat.strip_prefix("*.") {
        format!(r"(?:[^/]+\.)?{}", regex_escape_literals(sub))
    } else {
        regex_escape_literals(host_pat)
    };
    let path_re = path_pat
        .chars()
        .map(|c| match c {
            '*' => ".*".to_string(),
            '.' | '+' | '?' | '(' | ')' | '[' | ']' | '{' | '}' | '^' | '$' | '|' | '\\' => {
                format!("\\{c}")
            }
            _ => c.to_string(),
        })
        .collect::<String>();
    let full = format!("^(?i){scheme_re}://{host_re}(?::\\d+)?{path_re}$");
    Regex::new(&full).ok()
}

fn regex_escape_literals(s: &str) -> String {
    let mut out = String::with_capacity(s.len());
    for c in s.chars() {
        if matches!(c, '.' | '+' | '?' | '(' | ')' | '[' | ']' | '{' | '}' | '^' | '$' | '|' | '\\' | '*') {
            out.push('\\');
        }
        out.push(c);
    }
    out
}

pub fn parse_rules(text: &str) -> SearchRuleSet {
    let mut rules = Vec::new();
    for line in text.lines() {
        let trimmed = line.trim();
        if trimmed.is_empty() || trimmed.starts_with('#') {
            continue;
        }
        let (allow, body) = match trimmed.strip_prefix('@') {
            Some(rest) => (true, rest.trim()),
            None => (false, trimmed),
        };
        if body.is_empty() {
            continue;
        }
        let matcher = if body.starts_with('/') && body.ends_with('/') && body.len() > 2 {
            match Regex::new(&body[1..body.len() - 1]) {
                Ok(re) => RuleMatcher::Regex(re),
                Err(_) => continue,
            }
        } else if body.contains("://") {
            match compile_match_pattern(body) {
                Some(re) => RuleMatcher::MatchPattern(re),
                None => continue,
            }
        } else {
            let domain = body
                .trim_start_matches("*.")
                .trim_end_matches('/')
                .to_ascii_lowercase();
            if domain.is_empty() || !domain.contains('.') {
                continue;
            }
            RuleMatcher::DomainExactOrSub(domain)
        };
        rules.push(SearchRule {
            raw: trimmed.to_string(),
            allow,
            matcher,
        });
    }
    SearchRuleSet { rules }
}

impl SearchRuleSet {
    pub fn len(&self) -> usize {
        self.rules.len()
    }

    pub fn is_empty(&self) -> bool {
        self.rules.is_empty()
    }

    pub fn evaluate(&self, url: &str) -> FilterDecision {
        let host = parse_url(url)
            .map(|p| p.host.to_ascii_lowercase())
            .unwrap_or_default();
        let mut matched_block: Option<String> = None;
        for rule in &self.rules {
            if rule.matcher.matches(url, &host) {
                if rule.allow {
                    return FilterDecision {
                        url: url.to_string(),
                        blocked: false,
                        matched_rule: Some(rule.raw.clone()),
                    };
                }
                if matched_block.is_none() {
                    matched_block = Some(rule.raw.clone());
                }
            }
        }
        FilterDecision {
            url: url.to_string(),
            blocked: matched_block.is_some(),
            matched_rule: matched_block,
        }
    }

    pub fn evaluate_batch(&self, urls: &[String]) -> Vec<FilterDecision> {
        urls.iter().map(|u| self.evaluate(u)).collect()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_ublacklist_patterns_allowlist_and_regex() {
        let rules = parse_rules(
            r#"
            # SEO spam list
            *://*.content-farm.test/*
            @*://docs.content-farm.test/*
            bad-wiki.example
            /^https:\/\/spam\d+\.test\//
            "#,
        );
        assert_eq!(rules.len(), 4);
        assert!(rules.evaluate("https://www.content-farm.test/post").blocked);
        assert!(!rules.evaluate("https://docs.content-farm.test/guide").blocked);
        assert!(rules.evaluate("https://sub.bad-wiki.example/article").blocked);
        assert!(rules.evaluate("https://spam42.test/ai-slop").blocked);
        assert!(!rules.evaluate("https://rust-lang.org/learn").blocked);
    }
}
