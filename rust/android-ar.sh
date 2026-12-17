#!/bin/sh
# Archiver wrapper for cargo/cc (ring on aarch64-linux-android):
# use the NDK llvm-ar when it can execute on this host, else host llvm-ar.
set -eu

NDK="${ANDROID_NDK_HOME:-}"
if [ -z "$NDK" ]; then
  for base in "${ANDROID_SDK_ROOT:-}" "${ANDROID_HOME:-}" "$HOME/android-sdk"; do
    [ -n "$base" ] || continue
    for d in "$base"/ndk/*; do
      [ -d "$d/toolchains" ] && NDK="$d"
    done
  done
fi

if [ -n "$NDK" ]; then
  LLVM_AR="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-ar"
  if [ -x "$LLVM_AR" ] && "$LLVM_AR" --version >/dev/null 2>&1; then
    exec "$LLVM_AR" "$@"
  fi
fi
exec llvm-ar "$@"
