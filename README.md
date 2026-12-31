# Dextop Rust

A desktop-class Android web browser built on **Mozilla GeckoView**
(`geckoview-omni`), tailored for **Samsung DeX** and Android desktop
windowing, with **default-on AdShield adblocking**, **Ultimate Smart Dark
Mode**, **multi-profile proxy isolation**, **built-in BitTorrent**, and a
**local MCP server** — with its core logic, matching, IO, and protocol
engines implemented in **Rust**.

| Property | Value |
|---|---|
| **Application ID** | `com.dextop.rust` *(installs side-by-side with `com.dextop.browser`)* |
| **Current Version** | `v1.25.3` (`versionCode = 65`) |
| **GeckoView Engine** | `162.0.20261204170453` (`geckoview-omni`) |
| **Built-in AdShield** | `adblock@dextop.browser` (`1.0.100`) |
| **Android SDK / ABI** | `minSdk 26` · `compileSdk 37` · `targetSdk 37` · `arm64-v8a` only |
| **Signing** | Standard AOSP `testkey` (V2 + V3, no V1) · `16 KB` ELF page aligned |
| **Toolchain** | JDK 21 · AGP `9.4.1` · Kotlin `2.4.10` · NDK `27.0.12077973` · Rust 2021 |

---

## Architecture

GeckoView only exposes Java/Kotlin APIs, so Dextop Rust uses a deliberate
3-layer hybrid architecture:

```mermaid
flowchart LR
    UI["Kotlin Shell (64 files)\nGeckoView · Views · Dialogs · Services · SAF"] -->|"JSON-in/JSON-out + Packed Binary JNI"| RUST["Rust Core (33 modules, libdextop_core.so)\nABP · Dark Mode · Downloads · Torrent · HTTP/TLS\nProxy/OHTTP · MCP · Store · DeX · Updater"]
    UI <-->|"WebExtension Native Messaging\n(String JSON replies for GeckoView 162)"| EXT["AdShield WebExtension (10 JS files)\nOKLab Smart Dark · CSS Stream Rewriting\nYouTube Prune & SponsorBlock · Privacy Shield"]
    EXT <-->|"DOM / MAIN World / webRequest"| WEB["Web Pages (Isolated Content Processes)"]
```

### Rust Core (`rust/dextop-core`, 33 modules)

Compiled via NDK with `-O3`, fat LTO, `codegen-units = 1`, `strip = true`,
`mimalloc`, `rustls`/`ring`, and `16 KB` `PT_LOAD` alignment:

| Area | Modules |
|---|---|
| **JNI & Codecs** | `lib.rs` (343+ JSON dispatch arms + binary dispatch + mimalloc), `upcall.rs` (listener→Kotlin upcalls), `sha1.rs`, `sha256.rs`, `qr.rs` (ISO/IEC 18004 QR encoder) |
| **AdShield & Smart Dark** | `abp_engine.rs` (EasyList/ABP parser, compiler, `$badfilter`, postcard cache, chunked CSS), `abp_matcher.rs` (arena-backed `@H1`/`@H3`/`@HX`/`@HO`/`@HP`/`@TK` + `ByteAc` Aho-Corasick matcher), `adblock.rs` (host/allowlist/YT Shorts/Google sign-in/OHTTP prefs/stats), `sponsorblock.rs` (SHA-256 prefix4, segment dedup, TTL cache, fetch), `dark_mode.rs` (policy & stylesheet rewrite gate) |
| **Networking & Listeners** | `http_io.rs` (`LineReader`, `rustls` TLS, HTTP/1.1 + proxied client), `proxy_listener.rs` (loopback SOCKS5 + HTTP proxy), `relay_listener.rs` (loopback OHTTP relay), `fingerprint.rs` (13-vector presets & Gecko prefs), `profile.rs` (proxy parsing, wire builders, geo-IP/locale, GPU catalog) |
| **Downloads & BitTorrent** | `download_planner.rs` (Range chunking, resume/HTML/Content-Range guards, RFC 5987 `Content-Disposition`), `downloader.rs` (multi-connection HTTP(S) engine + atomic chunk meta), `torrent.rs` (bencode, magnet/btih, metainfo, rarest-first `PiecePicker`, UDP/HTTP trackers, peer wire codec), `torrent_session.rs` (full session engine, BEP9 metadata, `AssemblyBudget`, `RateLimiter`, `HandleCache`, resume bitfield) |
| **URL, Tabs, DeX & Perf** | `url_resolver.rs` (omnibox, suggestions, tracking-param stripper), `url_rewriter.rs` (mobile→desktop rewriting), `tabs.rs` (hibernation LRU, adaptive RAM trim, bulk close, pin/reorder, ContentBlocking spec, error HTML), `dex.rs` (DeX/desktop detection, keyboard shortcuts, caption reserves, tab widths, PiP ratio), `perf.rs` (heavy AI-chat/YT live-chat containment & RAM-tiered prefs) |
| **Storage, Files, MCP & Updates** | `store.rs` (atomic flat-namespace 16 MiB doc store), `repo.rs` (bookmarks/Netscape import-export, AMO slug/API, favicon ICO/PNG, fonts, proxy upsert), `files.rs` (MIME filtering, sorting/paging, staging cache cleanup), `mcp.rs` (JSON-RPC 2.0, `<mcp_call>` parser, Host/Origin/Bearer guards), `mcp_listener.rs` (loopback HTTP MCP server + 23 canonical tools), `workspace.rs` (file/dir/search/edit/shell tools, destructive-command & endpoint guards, bearer redaction), `update.rs` (trusted URL policy, `version.json`/GitHub API, semver/GeckoView/Maven compare, SHA-256 verify), `logging.rs` (token redaction, ring buffer, crash/debug reports), `timezones.rs` (sorted IANA TZ table) |

### Kotlin Shell (`app/src/main/java`, 64 files)

Owns only Android/GeckoView integration: `BrowserActivity`, `TabManager`,
`AdblockManager`, `FilterListRepository`, `BrowserRepository`, `RustStore`,
`ProfileManager`, `LocalProxyBridge`, `ExtensionManager`, `TorrentManager`,
`MultiConnectionDownloader`, `DextopMcpServer`, `MediaPlaybackService`,
`UpdateChecker`, `GeckoEngineUpdater`, `FaviconLoader`, `CrashLogger`,
`WebDebugLogger`, adapters, and Material 3 dialogs/controllers.

### AdShield WebExtension (`app/src/main/assets/extensions/dextop_adblock`, 10 JS files)

- **Background:** `noise_builder.js` → `dark_engine.js` → `background.js`
- **Content scripts (MAIN world):** `desktop_spoof.js`, `privacy_shield.js`, `yt_scriptlets.js` (excl. live chat), `bg_play_fix.js` (excl. live chat)
- **Content scripts (isolated world):** `dark_engine.js`, `dark_mode.js`, `cosmetic.js`, `dex_interactions.js`

---

## Full Features

### Browsing, Tabs & Adaptive Mobile / Samsung DeX UI

- **Adaptive Chrome:** Full desktop tab strip, inline `+` New Tab button, double-click empty strip to open tab, and bookmarks bar on Samsung DeX / wide windows; compact bottom navigation bar and portrait bottom omnibox on phones.
- **Samsung DeX Sidebar & Compact Sidebar Tabs (`Ctrl+Shift+,`):** DeX/Desktop-Windowing-only vertical tab layouts (Expanded resizable `180–340dp` sidebar or `48dp` icon-only rail with hover-to-expand overlay that never reflows GeckoView). Moves the URL bar and toolbar controls into the single top window/caption bar (~`42dp`, reclaiming ~`44dp` vertical space), supports Left/Right placement, multi-column pinned grid, collapsible tab group headers, drag-to-reorder, and live dark/light theming.
- **Favicon-Only Pinned Tabs:** Compact `36dp` pinned tabs with centered `16dp` favicons (no pin icon clutter) and a slim `2dp` bottom group color bar when grouped.
- **Native Tab Groups:** Named, colored, collapsible groups persisted per profile alongside open tabs, with group accent bars, Tab Search labels, and batched group closing with Undo.
- **Drag-to-Reorder & Context Menus:** Single-source-of-truth `TabStripAdapter` (`RecyclerView.Adapter` + `DiffUtil`, shift via `removeAt` + `add`), stationary long-press menus, mouse middle-click close, and right-click menus.
- **Tab Hibernation & RAM Trim:** LRU background-tab sleeping with grace windows and RAM-adaptive caps computed in Rust (`tabs.rs`).
- **Decluttered Material Menus & Dialogs:** Compact rounded overflow popup (`5`-icon quick-action bar + grouped rows), Page Tools / Tabs & Windows / Settings sheets, `ResponsiveDialog` (`maxWidth` + `ESC` dismiss), and Undo Snackbars anchored above the mobile bottom bar.
- **Bookmarks, History & Speed-Dial NTP:** Desktop bookmarks bar, Netscape HTML import/export via SAF, Speed-Dial quick-access chips, Quick Search, Reading List shortcut, and live Shield impact dashboard on blank/new tabs.
- **Dedicated Site Info & Permissions Sheet:** Tap the omnibox security icon for HTTPS status, blocked count, saved permissions, AdShield / Smart Dark / Desktop Override toggles, Copy Clean URL, QR Code, Translate Page, and Clear Site Data.
- **Realtime Live Dark/Light Theme Switching (Mobile & Samsung DeX):** Flips `mobileBottomBar`, dividers, icons, tab badge, top tab strip, `TabStripAdapter`, `BookmarksBarAdapter`, omnibox, find bar, blank-tab shield card, speed-dial chips, `geckoView` backdrop, and system bars **in-place** via `ContextThemeWrapper(createConfigurationContext(...), R.style.Theme_Dextop)` and Application-level `ComponentCallbacks2` — zero Activity recreation, zero tab reloads, and phone theme toggles propagate immediately to Samsung DeX windows.
- **Update-Heal Safeguards:** Post-APK-update session restore clears stale zoom matrices and protects the active tab's real URL from GeckoView's initial `about:blank` callback.

### Ultimate Smart Dark Mode

- **Perceptual OKLab + WCAG 2.1 Engine (`dark_engine.js`):** Zero `filter: invert()` double-inversion! Remaps backgrounds, text, borders, shadows, and CSS custom properties monotonically in OKLab while locking foreground/background readability to **≥ 4.5:1** contrast (alpha-composited against `#14171d`, including `-webkit-text-fill-color`). Leaves images, videos, canvas, `@keyframes`, `@font-face`, `@media (prefers-color-scheme: dark)`, and native-dark selectors untouched.
- **UltimaDark-Style CSS Stream Rewriting:** `background.js` rewrites external stylesheets via `browser.webRequest.filterResponseData` (`≤ 2 MB`) before Gecko parses them, with a cache-backed CORS fallback.
- **Zero-Flash Same-Site Navigation:** Registers a compact `document_start` `user` prepaint stylesheet in `background.js` (excluding user-`OFF` and cached native-dark hosts while honoring explicit `ON` overrides), applies a synchronous same-origin `sessionStorage` hint (`__dextop_dm_hint`) before async IPC resolves, re-syncs on bfcache `pageshow`, and matches `geckoView`'s compositor backdrop.
- **Smart Auto-Detection (`dark_mode.js` + `dark_mode.rs`):** Multi-signal detection (`meta color-scheme`, root/body dark attributes/classes, 6-point backdrop + text luminance sampling), bounded non-private `nativeDarkHosts` TTL cache, root + body `MutationObserver`, one-shot idle contrast safety net, and instant revert via backed-up inline styles.
- **Live Phone Theme + Quick Toggle:** Defaults to `AUTO` (follows Android `UI_MODE_NIGHT_YES` live), with `ALWAYS_ON` / `OFF` global modes, per-site tri-state overrides (`Auto` / `Force On` / `Off`), and a **URL-bar moon button** immediately left of Desktop/Mobile (tap to toggle, long-press for picker).

### AdShield & Privacy Suite

- **Rust-Held ABP Engine & Aho-Corasick Matcher:** Compiles filter lists directly into Rust (`abp_engine.rs` / `abp_matcher.rs`) with `$badfilter`, dedup/subsumption, postcard snapshot caching, shared `contentScripts.register` generic CSS, and chunked site cosmetic CSS — eliminating the heavy JS matcher copy.
- **Built-in Filter Lists (+ Custom Lists):**

| List | Default | Purpose |
|---|---|---|
| **EasyList** | On | Global ads, banners & video ads |
| **EasyPrivacy** | On | Trackers, analytics & beacons |
| **ABPindo (Indonesian)** | On | Indonesian ads, popups & streaming banners |
| **Peter Lowe's Ad & Tracking List** | Off | Compact curated ad & tracker host list |
| **YouTube Shorts Blocker** | Off | Hide Shorts shelves, tabs & feeds + redirect |
| **EasyList Cookie Notices** | Off | Opt-in cookie consent banner hiding |

- **YouTube Ad Pruning & Rust SponsorBlock:** JSON-prunes ad keys (including counted `playbackTracking` tracking URLs) in both `background.js` and `yt_scriptlets.js` while skipping livestream chat payloads. Rust `sponsorblock.rs` implements all **9 SponsorBlock categories** with k-anonymous SHA-256 `prefix4` lookups, overlap dedup, TTL caching, skip/undo toast, and full-width `.ytp-progress-bar` seek-bar markers.
- **13-Vector Fingerprint Shield:** Defaults to **Zero-Tamper Native Stealth Mode** (zero JS prototype patching when noise is off), with optional deterministic per-seed/per-origin noise (`noise_builder.js`) covering Canvas, WebGL, Audio, DOMRect, Navigator, Screen, `matchMedia`, Locale, Timezone, and GPU presets.
- **Multi-Profile Isolation, Proxies & Cookies:** Isolated GeckoView contexts per profile, per-profile bookmarks/history/reading list/dark overrides/tabs, built-in loopback proxy bridge (`SOCKS5` / `SOCKS4a` / `HTTP` / `HTTPS`) with fail-closed blocking, bulk proxy import/geo-check, and per-profile Cookie Manager (JSON import/export).
- **Network & Navigation Privacy:** **HTTPS-Only Mode** (`Off` / `Private Only` default / `All Sites`), **DoH & OHTTP relay DNS** (`Fastly/Cloudflare`, etc.), **Strict Gecko ETP**, **Total Cookie Protection**, query-parameter stripping, GPC, Safe Browsing, **Copy Clean URL** (`url_resolver.rs`), and optional **Private-Tab Device Lock** (`KeyguardManager`).

### Reading, Media & Utilities

- **Zero-RAM Reader Mode:** On-demand article extraction via the WebExtension with Light / Sepia / Dark / OLED themes, Serif / Sans fonts, font size controls, reading time, Copy Text, and Save to Reading List.
- **Reading List:** Per-profile saved articles with All / Unread / Read filters, read toggle, and Delete with Undo.
- **Background Play & Picture-in-Picture:** Keeps YouTube/Vimeo/Dailymotion playing in the background (`bg_play_fix.js`, excl. live chat), isolates `<video>` edge-to-edge in PiP, supports Android 12+ `setAutoEnterEnabled`, and provides a live play/pause PiP action.
- **Video Playback Speed:** `0.5x`–`3.0x` controller with `preservesPitch = true`.
- **Pure-Rust QR Code Generator:** ISO/IEC 18004 Byte mode / ECC-L (Versions 1–8) rendered directly to `Bitmap`.
- **Translate Page & Firefox `.xpi` Extensions:** Explicit opt-in Translate Page action and `.xpi` WebExtension installation (including AMO slug resolution with strict host validation).

### Downloads & Built-in BitTorrent

- **Multi-Connection `Range` Downloader (`downloader.rs` + `download_planner.rs`):** Parallel byte-range chunks, atomic metadata persistence, pause/resume, HTML error-page & `Content-Range` guards, RFC 5987 `Content-Disposition` decoding (preserving literal `+`), retry backoff, and MediaStore output.
- **Built-in BitTorrent Engine (`torrent.rs` + `torrent_session.rs`):** `magnet:` and `.torrent` downloads, BEP9 metadata exchange, rarest-first `PiecePicker` with SHA-1 verification, UDP/HTTP trackers, `AssemblyBudget`, `RateLimiter`, LRU `HandleCache`, resume bitfield persistence, and strict path sanitization. Refused while a proxy profile is active or in Private tabs.

### Local MCP Server (`http://127.0.0.1:38901/mcp`)

JSON-RPC 2.0 loopback HTTP server (`mcp.rs` + `mcp_listener.rs` + `workspace.rs`) with Host/Origin/Bearer auth guards, destructive-command blocking, private-endpoint IPv4 validation, and bearer-token redaction across **23 tools**:

- **Browser tools (17):** `browser_list_tabs`, `browser_open_tab`, `browser_select_tab`, `browser_close_tab`, `browser_navigate`, `browser_back`, `browser_forward`, `browser_reload`, `browser_get_page_snapshot`, `browser_eval_js`, `browser_click`, `browser_type`, `browser_scroll`, `browser_wait_for`, `browser_screenshot`, `browser_adshield_status`, `browser_extensions_list`
- **Workspace tools (6):** `workspace_list_dir`, `workspace_read_file`, `workspace_edit_file`, `workspace_write_file`, `workspace_search_files`, `workspace_run_command`

---

## Samsung DeX Optimizations & Keyboard Shortcuts

- Automatic DeX/desktop detection (`semDesktopModeEnabled`, `UI_MODE_TYPE_DESK`, external displays, wide freeform windows, physical mouse/keyboard) computed in Rust (`dex.rs`).
- `resizeableActivity`, PiP, `adjustResize`, and wide `configChanges` (`density|uiMode|screenLayout|…`) so Activity and GeckoView survive DeX ↔ phone transitions and live Dark/Light flips without recreation.
- Samsung keepalive metadata (`com.samsung.android.keepalive.density`, `com.samsung.android.multidisplay.keep_process_alive`), short-edges cutout layout, and transparent light/dark caption-bar appearance (Android 15+).
- Single ABI (`arm64-v8a`), `largeHeap`, baseline profile, R8 + resource shrinking, V2+V3-only signing, and `16 KB` aligned native library.

**Hardware keyboard shortcuts** (`ShortcutDispatcher.kt` → `dex.rs`; `Ctrl+Alt` / AltGr passes through for international layouts):

| Shortcut | Action |
|---|---|
| `Ctrl+T` / `Ctrl+Shift+N` / `Ctrl+N` | New tab / New private tab / New window |
| `Ctrl+W` (`Ctrl+F4`) / `Ctrl+Shift+T` | Close tab / Reopen closed tab |
| `Ctrl+Tab` / `Ctrl+Shift+Tab` | Next / Previous tab |
| `Ctrl+1..8` / `Ctrl+9` | Switch to tab 1–8 / Last tab |
| `Ctrl+L` / `Alt+D` / `F6` | Focus omnibox |
| `Ctrl+R` / `F5` / `Ctrl+Shift+R` | Reload / Hard reload |
| `Alt+Left` / `Alt+Right` / `Alt+Home` | Back / Forward / Home |
| `Ctrl+F` / `Esc` | Find in page / Exit or close overlay |
| `Ctrl+D` / `Ctrl+Shift+B` | Bookmark page / Toggle bookmarks bar |
| `Ctrl+H` / `Ctrl+J` / `Ctrl+Shift+A` | History / Downloads / Tab search |
| `Ctrl++` / `Ctrl+-` / `Ctrl+0` | Zoom in / Zoom out / Reset zoom |
| `F11` | Toggle fullscreen |

---

## Testing & CI Pipeline

All three layers are covered with zero heavy test dependencies (no Robolectric, Mockito, or npm packages):

| Layer | Suite | Tests | Typical CI Time |
|---|---|---:|---:|
| **WebExtension JS** | `node --check` + `node --test app/src/test/js/*.test.mjs` | **30** (`5` files) | `~0.2–0.6s` (fail-fast before JDK/SDK/Rust) |
| **Rust Core** | `cargo test` (`CARGO_TARGET_DIR=build/rust-host`) | **186** (`33` modules) | `~0.3s` |
| **Kotlin Pure JVM** | `./gradlew testDebugUnitTest` (`junit:4.13.2` + `org.json` + host `.so`) | **139** (`32` files) | Included in single Gradle step |

- **`.github/workflows/build.yml`:** Single `build` job for CI + release. Runs JS checks fail-fast right after checkout, caches Cargo registry separately from target dirs (`build/rust-host`, `build/rust-android`), runs `cargo test`, then runs **one** Gradle invocation (`./gradlew testDebugUnitTest lintDebug assembleRelease`), verifies AOSP `testkey` signature + `16 KB` PT_LOAD alignment, and on `v*` tags publishes `APK`, `.sha256`, `mapping.txt`, and `version.json` to GitHub Releases. Ignores `*.md` and `docs/**`.
- **`.github/workflows/update-geckoview.yml`:** Weekly scheduled + manual GeckoView updater with shared `CARGO_TARGET_DIR`, Cargo/Gradle build caches, `chmod +x rust/android-ar.sh`, JS verification, `cargo test`, and `lintDebug`.

---

## In-App Updater & Signing

- Checks `version.json` and GitHub Releases for `dwicao/dextop-rust` with strict HTTPS exact-host validation (`github.com`, `api.github.com`, `raw.githubusercontent.com`, `objects.githubusercontent.com`, `release-assets.githubusercontent.com`), SHA-256 verification, and `FileProvider` install.
- Releases are signed with the standard **AOSP `testkey`** (`keystore/testkey.p12`, V2 + V3, SHA-256 `a40da80a59d170caa950cf15c18c454d47a39b26989d8b640ecd745ba71bf5dc`) — sideloadable and updatable in place.

---

## Building & Project Layout

Prerequisites: JDK 21, Android SDK (`compileSdk 37` / `minSdk 26`), NDK `27.0.12077973`, Rust with `aarch64-linux-android`, and Node.js LTS (for JS tests).

```bash
# Fast JS syntax + unit tests (zero npm install)
for f in app/src/main/assets/extensions/dextop_adblock/*.js; do node --check "$f"; done
node --test app/src/test/js/*.test.mjs

# Rust core tests + Android build (CI reference)
CARGO_TARGET_DIR=build/rust-host cargo test --manifest-path rust/dextop-core/Cargo.toml
./gradlew testDebugUnitTest lintDebug assembleRelease --parallel --build-cache
```

```text
.github/workflows/          build.yml (CI + release), update-geckoview.yml
app/src/main/java/          64 Kotlin files (Android shell, GeckoView, UI, services)
app/src/main/assets/        extensions/dextop_adblock/ (10 JS files + manifest.json)
app/src/test/java/          32 pure JVM JUnit test files
app/src/test/js/            5 zero-dependency node --test suites (*.test.mjs)
rust/dextop-core/src/       33 Rust modules (libdextop_core.so)
rust/                       android-clang.sh, android-ar.sh NDK wrappers
keystore/                   testkey.p12 (standard AOSP testkey)
version.json                In-app updater metadata
AGENTS.md                   Agent workflow & architecture guardrails
```

---

## Key Design Decisions

- **JNI hybrid instead of pure-Rust UI:** GeckoView has no Rust binding; keeping Android/UI/WebExtensions in Kotlin while pushing pure logic, matching, IO, and protocols into Rust preserves full GeckoView capabilities.
- **Side-by-side application ID (`com.dextop.rust`):** Installs alongside `com.dextop.browser` with its own updater feed (`dwicao/dextop-rust`).
- **Zero-Tamper Native Stealth default:** Fingerprint Shield relies on Gecko native hardening first and avoids patching JS prototypes unless deterministic noise or compat spoofing is explicitly enabled.
- **OKLab Smart Dark (zero `filter: invert()`):** Eliminates double-inversion unreadable text and same-site white flashes while preserving native-dark sites automatically.
- **Zero heavy test deps & 100% CI reference builds:** `node --test`, `cargo test`, and pure JVM JUnit keep CI fast without Robolectric, Mockito, or npm installs.
- **AOSP `testkey` (V2+V3):** Matches upstream Dextop for consistent sideloading and in-place upgrades.
