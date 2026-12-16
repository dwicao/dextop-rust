#!/bin/sh
# Android linker wrapper for cargo (aarch64-linux-android, API 26).
#
# - On x86_64 hosts (CI): use the NDK's own clang driver, which runs natively.
# - On ARM hosts (Termux): the NDK clang binaries are x86_64 and cannot exec,
#   so drive the host clang with --target + the NDK sysroot, adding the NDK
#   clang runtime lib dir (libunwind.a) to the search path.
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
: "${NDK:?ANDROID_NDK_HOME unset and no NDK found under ~/android-sdk/ndk or \$ANDROID_SDK_ROOT/ndk}"

PREBUILT="$NDK/toolchains/llvm/prebuilt/linux-x86_64"
TARGET_CLANG="$PREBUILT/bin/aarch64-linux-android26-clang"

if [ -x "$TARGET_CLANG" ] && "$TARGET_CLANG" --version >/dev/null 2>&1; then
  exec "$TARGET_CLANG" "$@"
fi

CLANGLIB=$(ls -d "$PREBUILT"/lib/clang/*/lib/linux/aarch64 2>/dev/null | tail -1)
if [ -n "$CLANGLIB" ]; then
  exec clang --target=aarch64-linux-android26 --sysroot="$PREBUILT/sysroot" -L"$CLANGLIB" "$@"
fi
exec clang --target=aarch64-linux-android26 --sysroot="$PREBUILT/sysroot" "$@"
