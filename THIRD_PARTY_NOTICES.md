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

## Rust crates (general)

Additional crates are pulled in by Cargo as declared in
`rust/dextop-core/Cargo.toml` (serde, rustls, ring, jni, flate2, etc.).
Each ships with its own license inside its crate package; consult the
crate's package page on <https://crates.io> for details.
