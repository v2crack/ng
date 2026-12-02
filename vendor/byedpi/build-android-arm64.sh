#!/usr/bin/env bash
# Build upstream ByeDPI v0.17.3 as an Android arm64 PIE executable.
set -euo pipefail
root="$(cd "$(dirname "$0")/../.." && pwd)"
ndk="${ANDROID_NDK_HOME:-/home/payhave/android-sdk/ndk/27.2.12479018}"
cc="$ndk/toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android24-clang"
test -x "$cc" || { echo "Android NDK compiler not found: $cc" >&2; exit 1; }
src="$root/vendor/byedpi"
out="$root/V2rayNG/app/libs/arm64-v8a/libbyedpi.so"
mkdir -p "$(dirname "$out")"
"$cc" -D_DEFAULT_SOURCE -I"$src" -std=c99 -O2 -Wall -Wno-unused -Wextra -Wno-unused-parameter -pedantic -fPIE -pie -Wl,-z,max-page-size=16384 \
  "$src/packets.c" "$src/main.c" "$src/conev.c" "$src/proxy.c" "$src/desync.c" "$src/mpool.c" "$src/extend.c" -o "$out"
echo "Built $out"
