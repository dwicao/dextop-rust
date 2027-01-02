# Third-party notices

Dextop Rust is licensed under GPL-3.0-or-later (see `LICENSE` where
present). The third-party components below are distributed with Dextop
under their own licenses.

## Brave adblock-rust (`adblock` crate)

- Component: the `adblock` Rust crate, consumed as a Cargo dependency
  by `rust/dextop-core` (not vendored into this repository).
- License: Mozilla Public License, Version 2.0 (MPL-2.0). The upstream
  license carries Exhibit B ("Incompatible With Secondary Licenses"),
  so the crate's files are distributed under the MPL-2.0 itself, not
  under Secondary Licenses. Dextop combines it as a separate module in
  a Larger Work under MPL-2.0 §3.3: the covered files remain under
  MPL-2.0 and their Source Code Form stays available from upstream.
- Source: <https://github.com/brave/adblock-rust> (also published on
  crates.io as `adblock`, which is how the build fetches it).
- Use in Dextop: network request matching (`rust/dextop-core/src/brave_engine.rs`
  is Dextop's own integration glue, part of the Larger Work).
- Text of the MPL-2.0: <https://mozilla.org/MPL/2.0/>

> This Source Code Form is subject to the terms of the Mozilla Public
> License, v. 2.0. If a copy of the MPL was not distributed with this
> file, You can obtain one at https://mozilla.org/MPL/2.0/.

## Brave adblock-resources (`resources.json`)

- Component: official redirect and scriptlet resource bundle fetched at
  runtime from <https://github.com/brave/adblock-resources> (`dist/resources.json`,
  not vendored into this repository).
- License: Mozilla Public License, Version 2.0 (MPL-2.0).
- Use in Dextop: loaded into `brave/adblock-rust` via `Engine::use_resources(...)`
  for `$redirect` shims and `##+js(...)` scriptlet injection.

## Mister Download Manager (`anefzaoui/misterdownloadmanager`)

- Component: clean-room 1:1 Rust ports of download engine algorithms
  (`dl_planner.rs`, `dl_limiter.rs`, `dl_mirrors.rs`, `dl_state.rs`,
  `dl_verify.rs`, `dl_coding.rs`, `dl_naming.rs`, `dl_repair.rs`) and
  associated UI patterns in `rust/dextop-core` and `app/`.
- License: GNU General Public License, Version 3 (GPL-3.0), compatible
  with Dextop Rust's `GPL-3.0-or-later`.
- Source: <https://github.com/anefzaoui/misterdownloadmanager>

## ClearURLs (`ClearURLs/Rules`)
- License: LGPL-3.0 · Source: <https://github.com/ClearURLs/Rules>
- Use: runtime-synced `data.minify.json` provider rules parsed by `rust/dextop-core/src/clearurls.rs`.

## DuckDuckGo Autoconsent (`duckduckgo/autoconsent`)
- License: MPL-2.0 · Source: <https://github.com/duckduckgo/autoconsent>
- Use: opt-in CMP reject-all patterns in `app/src/main/assets/extensions/dextop_adblock/autoconsent.js`.

## Mozilla Readability (`mozilla/readability`)
- License: Apache-2.0 · Source: <https://github.com/mozilla/readability>
- Use: official `Readability.js` bundled at `app/src/main/assets/reader/Readability.js`.

## uBlock Origin uAssets & AdGuard Filters
- Licenses: GPL-3.0 · Sources: <https://github.com/uBlockOrigin/uAssets>, <https://github.com/AdguardTeam/AdguardFilters>
- Use: opt-in filter subscriptions fetched at runtime by `FilterListRepository.kt`.

## Dark Reader (`darkreader/darkreader`)
- License: MIT · Source: <https://github.com/darkreader/darkreader>
- Use: runtime-synced `dark-sites.config` and `dynamic-theme-fixes.config` parsed by `rust/dextop-core/src/dark_fixes.rs`.

## Return YouTube Dislike & DeArrow
- Licenses: GPL-3.0 · Sources: <https://github.com/Anarios/return-youtube-dislike>, <https://github.com/ajayyy/DeArrow>
- Use: opt-in K-anonymous/API lookups in `rust/dextop-core/src/yt_enhance.rs`.

## BitTorrent DHT (`equalitie/btdht`) & `rqbit` (`ikatson/rqbit`)
- Licenses: Apache-2.0 · Sources: <https://github.com/equalitie/btdht>, <https://github.com/ikatson/rqbit>
- Use: clean-room BEP-5 DHT (`torrent_dht.rs`), BEP-11 PEX, BEP-19 WebSeed, IP blocklist, and RSS parser (`torrent_extras.rs`).

## KeePass-rs (`sseemayer/keepass-rs` / `keepass` crate)
- License: MIT · Source: <https://github.com/sseemayer/keepass-rs>
- Use: Cargo dependency (`default-features = false`) for `.kdbx` vault parsing in `rust/dextop-core/src/vault.rs`.

## rqrr (`WanzenBug/rqrr` / `rqrr` crate)
- License: Apache-2.0 OR MIT · Source: <https://github.com/WanzenBug/rqrr>
- Use: Cargo dependency for QR code decoding in `rust/dextop-core/src/qr.rs`.

## YouTube & Media Extraction (`NewPipeExtractor`, `yt-dlp`, `vsd`, `dash-mpd-cli`)
- Clean-room pure-Rust InnerTube client profiles (`media_yt.rs`), HLS `.m3u8` parser (`media_hls.rs`), and DASH `.mpd` parser (`media_dash.rs`).
- Licenses: GPL-3.0 / Unlicense / Apache-2.0 / MIT. Zero external `ffmpeg` or `python` binaries bundled (adaptive MP4+AAC muxing uses Android's built-in `MediaMuxer`).

## HaGeZi DNS Blocklists, URLhaus Filter & Phishing Army
- Licenses: GPL-3.0 (`hagezi/dns-blocklists`, `drego85/PhishingArmyCore`), MIT (`curbengh/urlhaus-filter`).
- Use: opt-in subscriptions fetched at runtime by `FilterListRepository.kt` and evaluated natively by `brave/adblock-rust`.

## Single-HTML Offline Archiver (`Y2Z/monolith`)
- License: 0BSD · Source: <https://github.com/Y2Z/monolith>
- Use: clean-room pure-Rust single-file HTML archiver in `rust/dextop-core/src/archiver.rs`.

## Search Result Blocker (`iorate/ublacklist`)
- License: MIT · Source: <https://github.com/iorate/ublacklist>
- Use: clean-room pattern parser/matcher in `rust/dextop-core/src/search_filter.rs` + SERP content script `app/src/main/assets/extensions/dextop_adblock/serp_filter.js`.

## Helix Nucleo Fuzzy Matcher (`nucleo-matcher` crate)
- License: MPL-2.0 · Source: <https://github.com/helix-editor/nucleo>
- Use: Cargo dependency (depends only on `memchr`) powering Command Palette fuzzy scoring in `rust/dextop-core/src/tabs.rs`.

## Indie Wiki Buddy (`IndieWikiBuddy/indie-wiki-buddy`)
- License: MIT · Source: <https://github.com/IndieWikiBuddy/indie-wiki-buddy>
- Use: clean-room Fandom-to-independent-wiki mapping in `rust/dextop-core/src/indie_wiki.rs`.

## Rust crates (general)

Additional crates are pulled in by Cargo as declared in
`rust/dextop-core/Cargo.toml` (serde, rustls, ring, jni, flate2, etc.).
Each ships with its own license inside its crate package; consult the
crate's package page on <https://crates.io> for details.
