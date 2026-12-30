//! Port of Kotlin `DesktopUrlRewriter`: rewrites mobile-only hosts and the
//! `?m=1` query flag to desktop URLs when Desktop Mode is on.

/// Minimal URL splitter mirroring `java.net.URI` fields used by the Kotlin
/// original (scheme, rawUserInfo, host, port, rawPath, rawQuery, rawFragment).
#[derive(Debug, PartialEq)]
pub struct ParsedUrl {
    pub scheme: String,
    pub user_info: Option<String>,
    pub host: String,
    pub port: i32,
    pub raw_path: String,
    pub raw_query: Option<String>,
    pub raw_fragment: Option<String>,
}

/// Parses `scheme://[userinfo@]host[:port][/path][?query][#fragment]`.
/// Returns None for anything else (caller falls back to the raw URL, exactly
/// like the Kotlin `runCatching { URI(rawUrl) }.getOrNull() ?: return rawUrl`).
pub fn parse_url(raw: &str) -> Option<ParsedUrl> {
    let (scheme, rest) = raw.split_once("://")?;
    if scheme.is_empty()
        || !scheme
            .chars()
            .all(|c| c.is_ascii_alphanumeric() || matches!(c, '+' | '-' | '.'))
        || !scheme.chars().next().is_some_and(|c| c.is_ascii_alphabetic())
    {
        return None;
    }
    // Authority ends at first '/', '?' or '#'.
    let auth_end = rest
        .find(|c| c == '/' || c == '?' || c == '#')
        .unwrap_or(rest.len());
    let authority = &rest[..auth_end];
    let tail = &rest[auth_end..];

    let (user_info, hostport) = match authority.rfind('@') {
        Some(at) => (Some(authority[..at].to_string()), &authority[at + 1..]),
        None => (None, authority),
    };
    if hostport.is_empty() {
        return None;
    }

    let (host, port) = if let Some(stripped) = hostport.strip_prefix('[') {
        // IPv6 literal [::1]:8080
        let close = stripped.find(']')?;
        let host = &stripped[..close];
        let after = &stripped[close + 1..];
        let port = if let Some(p) = after.strip_prefix(':') {
            let n = p.parse::<u16>().ok()?;
            if n == 0 { return None; }
            n as i32
        } else if after.is_empty() {
            -1
        } else {
            return None;
        };
        (host.to_string(), port)
    } else {
        match hostport.rfind(':') {
            Some(colon) => {
                let n = hostport[colon + 1..].parse::<u16>().ok()?;
                if n == 0 { return None; }
                (hostport[..colon].to_string(), n as i32)
            }
            None => (hostport.to_string(), -1),
        }
    };
    if host.is_empty()
        || host.contains('/')
        || host.chars().any(|c| c.is_control() || c.is_ascii_whitespace())
    {
        return None;
    }

    // Split tail into path / query / fragment (raw, never decoded).
    let (before_frag, fragment) = match tail.find('#') {
        Some(i) => (&tail[..i], Some(tail[i + 1..].to_string())),
        None => (tail, None),
    };
    let (path, query) = match before_frag.find('?') {
        Some(i) => (
            before_frag[..i].to_string(),
            Some(before_frag[i + 1..].to_string()),
        ),
        None => (before_frag.to_string(), None),
    };

    Some(ParsedUrl {
        scheme: scheme.to_string(),
        user_info,
        host,
        port,
        raw_path: path,
        raw_query: query,
        raw_fragment: fragment,
    })
}

const HOST_OVERRIDES: &[(&str, &str)] = &[
    ("m.youtube.com", "www.youtube.com"),
    ("m.facebook.com", "www.facebook.com"),
    ("mobile.facebook.com", "www.facebook.com"),
    ("touch.facebook.com", "www.facebook.com"),
    ("mobile.twitter.com", "x.com"),
    ("mobile.x.com", "x.com"),
    ("m.imdb.com", "www.imdb.com"),
    ("m.reddit.com", "www.reddit.com"),
    ("m.vk.com", "vk.com"),
    ("m.tokopedia.com", "www.tokopedia.com"),
    ("m.bukalapak.com", "www.bukalapak.com"),
    ("m.detik.com", "www.detik.com"),
    ("m.kompas.com", "www.kompas.com"),
    ("m.liputan6.com", "www.liputan6.com"),
    ("m.tribunnews.com", "www.tribunnews.com"),
    ("m.okezone.com", "www.okezone.com"),
    ("m.kapanlagi.com", "www.kapanlagi.com"),
    ("m.viva.co.id", "www.viva.co.id"),
    ("m.suara.com", "www.suara.com"),
    ("m.merdeka.com", "www.merdeka.com"),
    ("m.bola.net", "www.bola.net"),
    ("m.bola.com", "www.bola.com"),
    ("m.cnnindonesia.com", "www.cnnindonesia.com"),
    ("m.cnbcindonesia.com", "www.cnbcindonesia.com"),
    ("m.vidio.com", "www.vidio.com"),
];

const WIKIMEDIA_PROJECTS: &[&str] = &[
    "wikipedia",
    "wikibooks",
    "wiktionary",
    "wikiquote",
    "wikisource",
    "wikinews",
    "wikiversity",
    "wikivoyage",
];

const NON_MOBILE_M_PREFIXES: &[&str] = &[
    "m.media-amazon.com",
    "m.ssl-images-amazon.com",
    "m.stripe.network",
    "m.imgur.com",
];

fn wikimedia_desktop_host(host: &str) -> Option<String> {
    // ^([a-z0-9-]+)\.m\.(project)\.org$
    let labels: Vec<&str> = host.split('.').collect();
    if labels.len() != 4 {
        return None;
    }
    let lang = labels[0];
    if lang.is_empty()
        || !lang
            .chars()
            .all(|c| c.is_ascii_lowercase() || c.is_ascii_digit() || c == '-')
    {
        return None;
    }
    if labels[1] != "m" || labels[3] != "org" || !WIKIMEDIA_PROJECTS.contains(&labels[2]) {
        return None;
    }
    Some(host.replacen(".m.", ".", 1))
}

pub fn rewrite_to_desktop_if_needed(raw_url: &str) -> String {
    // Cheap prefix gate without lowercasing (and allocating a copy of)
    // the whole URL on every navigation.
    let is_http = raw_url
        .get(..7)
        .is_some_and(|p| p.eq_ignore_ascii_case("http://"));
    let is_https = raw_url
        .get(..8)
        .is_some_and(|p| p.eq_ignore_ascii_case("https://"));
    if !is_http && !is_https {
        return raw_url.to_string();
    }
    let Some(parsed) = parse_url(raw_url) else {
        return raw_url.to_string();
    };
    let host = parsed.host.to_lowercase();

    let new_host: Option<String> =
        if let Some((_, mapped)) = HOST_OVERRIDES.iter().find(|(k, _)| *k == host) {
            Some(mapped.to_string())
        } else if let Some(mapped) = wikimedia_desktop_host(&host) {
            Some(mapped)
        } else if host.starts_with("m.")
            && host.matches('.').count() >= 2
            && !NON_MOBILE_M_PREFIXES.contains(&host.as_str())
            && !host.starts_with("m.cdn.")
            && !host.starts_with("m.static.")
            && !host.starts_with("m.assets.")
            && !host.starts_with("m.api.")
        {
            Some(format!("www.{}", &host[2..]))
        } else {
            None
        };

    let query = parsed.raw_query.clone();
    let cleaned_query: Option<String> = match &query {
        Some(q) if !q.is_empty() && (q == "m=1" || q.contains("&m=1") || q.contains("m=1&")) => {
            let joined = q
                .split('&')
                .filter(|part| *part != "m=1")
                .collect::<Vec<_>>()
                .join("&");
            if joined.is_empty() {
                None
            } else {
                Some(joined)
            }
        }
        other => other.clone(),
    };

    if new_host.is_none() && cleaned_query == query {
        return raw_url.to_string();
    }

    let mut out = String::with_capacity(raw_url.len() + 4);
    out.push_str(&parsed.scheme);
    out.push_str("://");
    if let Some(ui) = &parsed.user_info {
        if !ui.is_empty() {
            out.push_str(ui);
            out.push('@');
        }
    }
    let effective_host = new_host.unwrap_or_else(|| parsed.host.clone());
    if effective_host.contains(':') && !effective_host.starts_with('[') {
        out.push('[');
        out.push_str(&effective_host);
        out.push(']');
    } else {
        out.push_str(&effective_host);
    }
    if parsed.port > 0 {
        out.push(':');
        out.push_str(&parsed.port.to_string());
    }
    out.push_str(&parsed.raw_path);
    if let Some(q) = &cleaned_query {
        if !q.is_empty() {
            out.push('?');
            out.push_str(q);
        }
    }
    if let Some(f) = &parsed.raw_fragment {
        out.push('#');
        out.push_str(f);
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    // Ported from DesktopUrlRewriterTest.kt
    #[test]
    fn upgrades_mobile_hosts_and_queries() {
        assert_eq!(
            rewrite_to_desktop_if_needed("https://m.youtube.com/watch?v=dQw4w9WgXcQ"),
            "https://www.youtube.com/watch?v=dQw4w9WgXcQ"
        );
        assert_eq!(
            rewrite_to_desktop_if_needed("https://mobile.twitter.com/mozilla"),
            "https://x.com/mozilla"
        );
        assert_eq!(
            rewrite_to_desktop_if_needed("https://id.m.wikipedia.org/wiki/Samsung_DeX"),
            "https://id.wikipedia.org/wiki/Samsung_DeX"
        );
        assert_eq!(
            rewrite_to_desktop_if_needed("https://m.kompas.com/tren/read/artikel"),
            "https://www.kompas.com/tren/read/artikel"
        );
        assert_eq!(
            rewrite_to_desktop_if_needed("https://example.blogspot.com/2026/post.html?m=1"),
            "https://example.blogspot.com/2026/post.html"
        );
        assert_eq!(
            rewrite_to_desktop_if_needed("https://github.com/dwicao/dextop"),
            "https://github.com/dwicao/dextop"
        );
        assert_eq!(
            rewrite_to_desktop_if_needed(
                "https://m.youtube.com/results?search_query=hello%20world%2Ftest"
            ),
            "https://www.youtube.com/results?search_query=hello%20world%2Ftest"
        );
        assert_eq!(
            rewrite_to_desktop_if_needed("https://m.media-amazon.com/images/I/foo%20bar.jpg"),
            "https://m.media-amazon.com/images/I/foo%20bar.jpg"
        );
    }
}
