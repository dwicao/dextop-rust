//! Clean-room pure-Rust `IndieWikiBuddy/indie-wiki-buddy` (MIT) redirector.
//!
//! Redirects ad-heavy wiki farms (Fandom / Fextralife) to clean independent
//! community wikis (`wiki.gg`, `*.wiki`, official wikis) or BreezeWiki fallback
//! when opted in by the user.

use crate::url_rewriter::parse_url;
use serde::Serialize;

#[derive(Clone, Debug, PartialEq, Serialize)]
pub struct IndieWikiMatch {
    pub target_url: String,
    pub target_name: String,
    pub original_host: String,
}

struct WikiMapping {
    from_host: &'static str,
    to_host: &'static str,
    name: &'static str,
    from_prefix: &'static str,
    to_prefix: &'static str,
}

const WIKI_MAPPINGS: &[WikiMapping] = &[
    WikiMapping { from_host: "minecraft.fandom.com", to_host: "minecraft.wiki", name: "Minecraft Wiki", from_prefix: "/wiki/", to_prefix: "/w/" },
    WikiMapping { from_host: "terraria.fandom.com", to_host: "terraria.wiki.gg", name: "Terraria Wiki (wiki.gg)", from_prefix: "/wiki/", to_prefix: "/wiki/" },
    WikiMapping { from_host: "stardewvalley.fandom.com", to_host: "stardewvalleywiki.com", name: "Stardew Valley Wiki", from_prefix: "/wiki/", to_prefix: "/" },
    WikiMapping { from_host: "runescape.fandom.com", to_host: "runescape.wiki", name: "RuneScape Wiki", from_prefix: "/wiki/", to_prefix: "/w/" },
    WikiMapping { from_host: "oldschoolrunescape.fandom.com", to_host: "oldschool.runescape.wiki", name: "OSRS Wiki", from_prefix: "/wiki/", to_prefix: "/w/" },
    WikiMapping { from_host: "pathofexile.fandom.com", to_host: "www.poewiki.net", name: "PoE Wiki", from_prefix: "/wiki/", to_prefix: "/wiki/" },
    WikiMapping { from_host: "warframe.fandom.com", to_host: "wiki.warframe.com", name: "Warframe Wiki", from_prefix: "/wiki/", to_prefix: "/w/" },
    WikiMapping { from_host: "ark.fandom.com", to_host: "ark.wiki.gg", name: "ARK Wiki (wiki.gg)", from_prefix: "/wiki/", to_prefix: "/wiki/" },
    WikiMapping { from_host: "riskofrain2.fandom.com", to_host: "riskofrain2.wiki.gg", name: "Risk of Rain 2 Wiki", from_prefix: "/wiki/", to_prefix: "/wiki/" },
    WikiMapping { from_host: "dontstarve.fandom.com", to_host: "dontstarve.wiki.gg", name: "Don't Starve Wiki", from_prefix: "/wiki/", to_prefix: "/wiki/" },
    WikiMapping { from_host: "satisfactory.fandom.com", to_host: "satisfactory.wiki.gg", name: "Satisfactory Wiki", from_prefix: "/wiki/", to_prefix: "/wiki/" },
    WikiMapping { from_host: "balatrogame.fandom.com", to_host: "balatrowiki.org", name: "Balatro Wiki", from_prefix: "/wiki/", to_prefix: "/w/" },
    WikiMapping { from_host: "hollowknight.fandom.com", to_host: "hollowknight.wiki", name: "Hollow Knight Wiki", from_prefix: "/wiki/", to_prefix: "/w/" },
    WikiMapping { from_host: "elderscrolls.fandom.com", to_host: "en.uesp.net", name: "UESP Wiki", from_prefix: "/wiki/", to_prefix: "/wiki/" },
    WikiMapping { from_host: "fallout.fandom.com", to_host: "fallout.wiki", name: "Independent Fallout Wiki", from_prefix: "/wiki/", to_prefix: "/wiki/" },
    WikiMapping { from_host: "noita.fandom.com", to_host: "noita.wiki.gg", name: "Noita Wiki", from_prefix: "/wiki/", to_prefix: "/wiki/" },
    WikiMapping { from_host: "deep-rock-galactic.fandom.com", to_host: "deeprockgalactic.wiki.gg", name: "DRG Wiki", from_prefix: "/wiki/", to_prefix: "/wiki/" },
    WikiMapping { from_host: "deeprockgalactic.fandom.com", to_host: "deeprockgalactic.wiki.gg", name: "DRG Wiki", from_prefix: "/wiki/", to_prefix: "/wiki/" },
    WikiMapping { from_host: "calamitymod.fandom.com", to_host: "calamitymod.wiki.gg", name: "Calamity Mod Wiki", from_prefix: "/wiki/", to_prefix: "/wiki/" },
];

/// Look up an independent wiki redirect for `raw_url`.
/// When `breezewiki_host` is provided (e.g. `"breezewiki.com"`), unmapped
/// `*.fandom.com/wiki/...` pages rewrite to the clean BreezeWiki frontend.
pub fn resolve_indie_wiki(raw_url: &str, breezewiki_host: Option<&str>) -> Option<IndieWikiMatch> {
    let parsed = parse_url(raw_url)?;
    if parsed.scheme != "http" && parsed.scheme != "https" {
        return None;
    }
    let host = parsed.host.to_ascii_lowercase();
    let suffix = match (&parsed.raw_query, &parsed.raw_fragment) {
        (Some(q), Some(f)) => format!("?{q}#{f}"),
        (Some(q), None) => format!("?{q}"),
        (None, Some(f)) => format!("#{f}"),
        (None, None) => String::new(),
    };

    for m in WIKI_MAPPINGS {
        if host == m.from_host && m.to_host != m.from_host {
            let new_path = if let Some(rest) = parsed.raw_path.strip_prefix(m.from_prefix) {
                format!("{}{}", m.to_prefix, rest)
            } else {
                parsed.raw_path.clone()
            };
            return Some(IndieWikiMatch {
                target_url: format!("https://{}{new_path}{suffix}", m.to_host),
                target_name: m.name.to_string(),
                original_host: host,
            });
        }
    }

    if let Some(bw) = breezewiki_host.map(str::trim).filter(|s| !s.is_empty()) {
        if let Some(sub) = host.strip_suffix(".fandom.com") {
            if !sub.is_empty() && !sub.contains('.') && sub != "www" && parsed.raw_path.starts_with("/wiki/") {
                return Some(IndieWikiMatch {
                    target_url: format!("https://{bw}/{sub}{}{suffix}", parsed.raw_path),
                    target_name: format!("BreezeWiki ({sub})"),
                    original_host: host,
                });
            }
        }
    }
    None
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn redirects_known_fandom_wikis_and_breezewiki_fallback() {
        let mc = resolve_indie_wiki("https://minecraft.fandom.com/wiki/Diamond", None).unwrap();
        assert_eq!(mc.target_url, "https://minecraft.wiki/w/Diamond");
        assert_eq!(mc.target_name, "Minecraft Wiki");

        let tr = resolve_indie_wiki("https://terraria.fandom.com/wiki/Zenith?so=search", None).unwrap();
        assert_eq!(tr.target_url, "https://terraria.wiki.gg/wiki/Zenith?so=search");

        let bw = resolve_indie_wiki("https://randomgame.fandom.com/wiki/Boss", Some("breezewiki.com")).unwrap();
        assert_eq!(bw.target_url, "https://breezewiki.com/randomgame/wiki/Boss");

        assert!(resolve_indie_wiki("https://minecraft.wiki/w/Diamond", None).is_none());
    }
}
