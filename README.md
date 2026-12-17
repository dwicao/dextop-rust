# Dextop Rust

A desktop-class Android web browser built on **Mozilla GeckoView**
(`geckoview-omni`), tailored for **Samsung DeX** and Android desktop
windowing, with **AdShield adblocking enabled by default** — and its core
logic implemented in **Rust**.

This is the Rust conversion of [Dextop](https://github.com/dwicao/dextop).
It is a separate app (`com.dextop.rust`, v1.5.1) that installs side-by-side
with the original Kotlin build.

## Architecture

GeckoView only ships Java/Kotlin APIs — there is no Rust binding — so the
app is a deliberate hybrid:

- **Rust core (`rust/dextop-core`, `libdextop_core.so`)** owns all pure
  logic, exposed to Kotlin over JNI as one JSON-in/JSON-out dispatcher
  (`RustCore.nativeCall(method, argsJson)`):
  - URL handling: mobile→desktop host/query rewriting, omnibox resolution,
    new-tab page resolution, display hosts, ranked address suggestions
  - Downloads: multi-connection `Range` chunk planning, resume-set
    validation, Content-Range/HTML guards, retry policy, formatting,
    Content-Disposition filename extraction, torrent MIME detection
  - AdShield matching helpers: host normalization, domain-set matching,
    site-protection decisions, YouTube Shorts detection, Google sign-in
    host classification, privacy-stat estimates, Accept-Language reduction
  - SponsorBlock: SHA-256 privacy prefix, segment-response parsing, skip
    targeting (SHA-1/SHA-256 implemented in-crate)
  - BitTorrent: bencode codec, magnet/btih parsing, metainfo parsing and
    validation, rarest-first piece picker (stateful, behind JNI handles,
    mutex-guarded like the original `@Synchronized` Kotlin picker),
    tracker UDP/HTTP wire formats and compact-peer parsing
  - MCP: JSON-RPC 2.0 builders/parsers, `<mcp_call>` extraction
    (balanced-brace, string/escape aware), read-only tool classification,
    Gemini agent system prompt
  - Updater: trusted-update URL policy, `version.json` and GitHub-release
    parsing, semver/GeckoView comparison, Maven metadata parsing,
    expected-SHA-256 extraction
  - Samsung DeX: desktop-environment state decision and the full hardware
    keyboard shortcut map (raw Android key codes in, decision out)
- **Kotlin shell** keeps only what must touch Android: GeckoView driving
  and prompts, Activities/views/adapters, the built-in AdShield
  WebExtension orchestration, ABP filter-list loading/matching engine,
  multi-connection download and torrent *transports* (sockets, storage,
  services), profile/proxy management UI, the local MCP HTTP server, and
  the Gemini bridge transports. Each ported Kotlin object is now a thin
  facade over `RustCore` with its original public API unchanged.

Every Kotlin unit test ported with its module now exercises the Rust
implementation through JNI (Gradle builds the host `.so` and puts it on
`java.library.path` for tests); the Rust crate carries its own tests
(`cargo test`) mirroring the original Kotlin assertions.

## Samsung DeX optimizations

Inherited from Dextop and kept verified in this port:

- Automatic DeX/desktop detection (`semDesktopModeEnabled`,
  `UI_MODE_TYPE_DESK`, external displays, wide freeform windows,
  physical mouse/keyboard) with the decision computed in Rust
- `resizeableActivity`, PiP support, `adjustResize`, and a wide
  `configChanges` set (`density|uiMode|screenLayout|…`) so the activity
  and GeckoView process state survive DeX ↔ phone display transitions
  without recreation
- Samsung keepalive metadata (`com.samsung.android.keepalive.density`,
  `com.samsung.android.multidisplay.keep_process_alive`)
- Unspecified orientation + short-edges cutout layout for external
  displays, desktop tab strip (middle-click close, drag reorder,
  pinned-tab strip), bookmarks bar, multi-window (`Ctrl+N`),
  find-in-page, zoom shortcuts, right-click context menus
- Single ABI (`arm64-v8a`), `largeHeap`, baseline profile, R8 +
  resource shrinking, V2/V3-only signing (no V1 dead weight at minSdk 26)

## Features (unchanged from Dextop)

- **GeckoView engine** with isolated content processes, WebExtensions,
  hardware compositing, strict Enhanced Tracking Protection, Total
  Cookie Protection, query-parameter stripping, GPC, Safe Browsing.
- **AdShield**: built-in `adblock@dextop.browser` WebExtension (global +
  Indonesian ABPindo-inspired filters, cosmetic rules, YouTube ad
  pruning, SponsorBlock auto-skip), native Gecko content blocking,
  per-site shield controls.
- **Downloads**: multi-threaded Range downloader with pause/resume,
  plus a built-in BitTorrent engine (`magnet:`/`.torrent`, BEP9
  metadata, rarest-first pieces with SHA-1 verification; refused while a
  proxy profile is active or in Private tabs).
- **Gemini Web agentic coding + local MCP server**
  (`http://127.0.0.1:38901/mcp`, `browser_*` + `workspace_*` tools).
- **In-app updater** backed by `version.json` + GitHub Releases of this
  repository (SHA-256 verified, FileProvider install).

## Building

Requires JDK 21, Android SDK (compileSdk 37 / minSdk 26), Android NDK 27,
and a Rust toolchain with the `aarch64-linux-android` target.

CI (`.github/workflows/build.yml`) is the reference build: it installs
JDK 21 + SDK/NDK + Rust, runs `cargo test`, then
`./gradlew testDebugUnitTest lintDebug assembleRelease`. Gradle builds
the Rust core automatically — host `.so` for unit tests, Android `.so`
into `app/src/main/jniLibs/arm64-v8a/` for the APK
(`rust/android-clang.sh` locates the NDK clang; on ARM hosts without an
executable NDK clang it drives the host clang against the NDK sysroot).

Local equivalent:

```bash
cargo test --manifest-path rust/dextop-core/Cargo.toml
./gradlew testDebugUnitTest assembleRelease
```

Releases are signed with the standard **AOSP `testkey`** (the public
Android test key in `keystore/testkey.p12`, V2+V3) — sideloadable and
updatable in place, matching upstream Dextop.

## Decisions recorded

- JNI hybrid (not pure-Rust UI): GeckoView has no Rust binding; a
  pure-Rust shell would lose GeckoView, WebExtensions, and most features.
- New application ID `com.dextop.rust` (v1.0.0/1): installs side-by-side
  with `com.dextop.browser` for comparison; updater points at
  `dwicao/dextop-rust` releases.
- Project lives at `Projects/Dextop-rust` (sibling of the original
  `Projects/Dextop` checkout).
