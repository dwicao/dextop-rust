# AGENTS.md

Repository instructions and default execution/release workflow for coding agents working in `dwicao/dextop-rust`.

---

## 1. Default End-to-End Execution & Release Workflow

When the user approves a plan or says **"go"** (unless they explicitly ask for *docs-only*, *tests-only*, or *no release*), automatically follow this complete pipeline:

1. **Do NOT build locally — rely 100% on GitHub Actions CI.**
   - Never run `cargo build`, `cargo test`, or `./gradlew` locally.
   - Allowed lightweight local checks:
     - `for f in app/src/main/assets/extensions/dextop_adblock/*.js; do node --check "$f"; done`
     - `node --test app/src/test/js/*.test.mjs`
     - Python XML/JSON/version-parity checks, `grep`, `git status`, `git diff`.
2. **Push directly to `main` — do NOT create Pull Requests.**
3. **One big commit per task.** Bundle all phases/waves into a single cohesive commit on `main`. If a CI check fails on that un-released commit, fix it and `git commit --amend --no-edit && git push --force-with-lease origin main`.
4. **Version bump parity (for every feature/fix release).** Update all four files in sync before committing (`build.yml` enforces tag == `v<versionName>` and `version.json.versionCode == gradle.versionCode`):
   - `app/build.gradle.kts` (`versionCode` +1, `versionName`)
   - `app/src/main/assets/extensions/dextop_adblock/manifest.json` (`version`)
   - `version.json` (`versionName`, `versionCode`, `tag`, URLs, `releaseNotes`, `publishedAt`)
   - `README.md` (Current Version snapshot)
   - *Skip version bumping and tagging only for docs-only / non-releasing commits when explicitly requested (note `.github/workflows/build.yml` ignores `*.md` and `docs/**`).*
5. **Watch GitHub CI until 100% green.**
   - Monitor the `Build` workflow on `main` until completion (retry transient `api.github.com` / TCP blips).
   - Confirm all checks pass: `Verify JS extensions & manifests` (`node --check` + `node --test`), `Test Rust core` (`cargo test`), `Run tests, lint and assemble` (`testDebugUnitTest lintDebug assembleRelease`), `Verify AOSP testkey signature`, and `Verify Rust core ships in APK` (`OK: 16KB aligned`).
6. **Build & publish the AOSP-signed GitHub Release via tag push.**
   - Create annotated tag `v<versionName>` on the green `main` commit and push it (`git tag -a v<ver> -m "..." && git push origin v<ver>`).
   - Watch the tag `Build` workflow run to completion (signed with `keystore/testkey.p12`, V2+V3, AOSP `testkey` fingerprint `a40da80a59d170caa950cf15c18c454d47a39b26989d8b640ecd745ba71bf5dc`).
   - Verify **all 4** GitHub Release assets exist and are non-empty:
     - `DextopRust-v<ver>-release.apk`
     - `DextopRust-v<ver>-release.apk.sha256`
     - `DextopRust-v<ver>-mapping.txt`
     - `version.json`
7. **Never fabricate test, CI, or release results.** Report exact observed run IDs, test counts, durations, and asset sizes.
8. **Respect `/plan` mode.** When invoked with `/plan`, stop and wait for explicit user approval before modifying repository files.

---

## 2. Architecture & Regression Guardrails

- **Rust-first pure logic:** Put pure parsers, matchers, codecs, planners, and policy decisions in `rust/dextop-core` (exposed via `RustCore` JSON/binary JNI). Keep Kotlin (`app/src/main/java`) focused on GeckoView, Android UI/adapters/dialogs, foreground services, and SAF/MediaStore I/O.
- **GeckoView 162 `WebExtension.MessageDelegate.onMessage`:** Always return JSON replies as `String` (via `AdblockManager.serializeMessageReply`), **never** raw `org.json.JSONObject` (which triggers `Error: Invalid event data for callback`). Pair with `parseNativeJsonReply` / `sendNativeJsonWithTimeout` in `background.js`.
- **Live Mobile + Samsung DeX Theming:** `BrowserActivity` declares `uiMode` in `android:configChanges` (no Activity recreation). Resolve dynamic colors/drawables through `ContextThemeWrapper(createConfigurationContext(...), R.style.Theme_Dextop)` — never pass a raw `createConfigurationContext` to `MaterialButton` or `?attr` drawables. Keep Application-level `ComponentCallbacks2` in sync so phone Dark/Light changes update DeX windows immediately.
- **Smart Dark Mode invariants:** Zero `filter: invert()`. Keep:
  - `document_start` `user` prepaint CSS (`syncDarkModePrepaintScript` in `background.js`), with explicit `ON` beating `nativeDarkHosts` cache and `offHosts` always excluded (even when `!globallyEligible`).
  - Synchronous `sessionStorage` hint (`__dextop_dm_hint`) and `pageshow` bfcache restore in `dark_mode.js`.
  - `dextop-dm-off` class toggling + restoring previous `disabled` state of `dyn`/`ext` style tags in `detectSiteTheme()`'s `finally`.
  - `geckoView` compositor backdrop sync in `BrowserActivity.kt`.
- **SponsorBlock invariant:** Anchor `#dextop-sb-previewbar` on full-width `.ytp-progress-bar`, **never** `.ytp-progress-list`.
- **Tab drag-to-reorder invariant:** Keep `TabStripAdapter` single-source-of-truth (`RecyclerView.Adapter` + `DiffUtil`, shift via `removeAt` + `add`, buffer `submitList` during drag).
- **Kotlin JVM test gotchas:** `testOptions.unitTests.isReturnDefaultValues = true` with no Robolectric/Mockito. Use `skipObserverNotifyForTests` on `RecyclerView.Adapter` unit tests; avoid `Handler.post`, `URLUtil.guessFileName`, and `Uri.encode` in plain JVM tests; keep `RustCoreSmokeTest` asserting `RustCore.available == true`.
- **CI workflow invariants:** Keep `~/.cargo/registry` cache key decoupled from `.github/workflows/build.yml`; keep `Verify JS extensions & manifests` fail-fast immediately after `Checkout`; keep `chmod +x rust/android-ar.sh`, shared `CARGO_TARGET_DIR`, Cargo/Gradle caches, and `lintDebug` in both `build.yml` and `update-geckoview.yml`.
- **Security & privacy invariants:** Keep exact-host validation in `update::is_trusted_update_url` and `repo::extract_amo_slug`, explicit TLD checks in `adblock::is_google_sign_in_host`, `workspace::{is_destructive_command, is_safe_mcp_endpoint_url, redact_bearer_tokens}`, non-private-only caches (`nativeDarkHosts`, favicons), and refuse BitTorrent in Private tabs or while a proxy profile is active.
- **No heavy test dependencies:** Do not add Robolectric, Mockito/MockK, `kotlinx-coroutines-test`, npm packages, or `actions/setup-node`.

---

## 3. Verification & Release Commands

### Local (Static Checks Only — Zero Builds)
```bash
for f in app/src/main/assets/extensions/dextop_adblock/*.js; do node --check "$f"; done
node --test app/src/test/js/*.test.mjs
python3 -c "import json; json.load(open('app/src/main/assets/extensions/dextop_adblock/manifest.json')); json.load(open('version.json'))"
```

### GitHub CI & Release Monitoring
```bash
# On Android Termux/sandboxed Go binaries, prefix gh with GODEBUG=netdns=cgo
gh run list -R dwicao/dextop-rust --branch main --limit 3
gh run watch <RUN_ID> -R dwicao/dextop-rust --interval 20 --exit-status
gh run view <RUN_ID> -R dwicao/dextop-rust --log-failed

# After main CI is green:
git tag -a v<versionName> -m "Dextop Rust v<versionName>: <summary>"
git push origin v<versionName>
gh run list -R dwicao/dextop-rust --branch v<versionName> --limit 2
gh run watch <RELEASE_RUN_ID> -R dwicao/dextop-rust --interval 20 --exit-status
gh release view v<versionName> -R dwicao/dextop-rust --json tagName,url,assets
```
