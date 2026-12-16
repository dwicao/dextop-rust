#!/usr/bin/env bash
# Reports Rust vs Kotlin vs JS line counts for Dextop Rust.
# Categories:
#   rust_logic   - rust/dextop-core/src/*.rs
#   kotlin_main  - app/src/main/**/*.kt (includes thin JNI facades)
#   kotlin_glue  - Android UI + GeckoView delegate bodies that cannot move to Rust
#   js_main      - extension JavaScript that must run inside Gecko
# portable_logic_coverage approximates: rust / (rust + kotlin_main - kotlin_glue)
set -euo pipefail
cd "$(dirname "$0")/.."

count() { find "$@" -type f -name "$1" 2>/dev/null | head -n 0; }
lines() { find "$@" $2 -type f 2>/dev/null | xargs wc -l 2>/dev/null | tail -1 | awk '{print $1}'; }

rust_lines=$(find rust/dextop-core/src -name '*.rs' | xargs wc -l | tail -1 | awk '{print $1}')
kotlin_lines=$(find app/src/main -name '*.kt' | xargs wc -l | tail -1 | awk '{print $1}')
js_lines=$(find app/src/main -name '*.js' | xargs wc -l | tail -1 | awk '{print $1}')

glue_files="
app/src/main/java/com/dextop/rust/ui
app/src/main/java/com/dextop/rust/tabs/TabManager.kt
app/src/main/java/com/dextop/rust/adblock/AdblockManager.kt
app/src/main/java/com/dextop/rust/extensions/ExtensionManager.kt
app/src/main/java/com/dextop/rust/tabs/FaviconLoader.kt
"
glue_lines=0
for f in $glue_files; do
  if [ -d "$f" ]; then n=$(find "$f" -name '*.kt' | xargs wc -l | tail -1 | awk '{print $1}');
  else n=$(wc -l < "$f"); fi
  glue_lines=$((glue_lines + n))
done

portable_kotlin=$((kotlin_lines - glue_lines))
rust_share=$(( rust_lines * 100 / (rust_lines + kotlin_lines) ))
logic_cov=$(( rust_lines * 100 / (rust_lines + portable_kotlin) ))

echo "Rust logic lines:        $rust_lines"
echo "Kotlin main lines:       $kotlin_lines"
echo "Kotlin glue/UI lines:    $glue_lines"
echo "Kotlin portable lines:   $portable_kotlin"
echo "JS lines:                $js_lines"
echo "Rust share of Kt+Rust:   ${rust_share}%"
echo "Portable-logic coverage: ${logic_cov}%"
