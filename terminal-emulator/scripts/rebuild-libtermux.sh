#!/usr/bin/env bash
# Rebuild the vendored JNI layer (libtermux.so).
#
# The module ships prebuilt binaries copied from termux/termux-app v0.118.3
# (see PROVENANCE.md). This script is the documented, reproducible way to
# rebuild them from the vendored `src/main/jni/termux.c` instead of trusting
# an undocumented binary.
#
# Requirements:
#   * Android NDK r25+ (set ANDROID_NDK_HOME, or resolve under
#     $ANDROID_HOME/ndk/<version>).
#   * On x86_64 hosts the NDK's own ndk-build/clang is used.
#   * On native aarch64 Termux the official NDK's prebuilt host compiler is
#     x86_64 (cannot execute on Android). The script therefore uses the
#     Termux native clang/lld with the NDK r28c sysroot and NDK resource dir
#     (compiler-rt builtins/libunwind for both ABIs). The resulting binaries
#     still identify as built by NDK r28c because they compile/link against
#     its headers, CRT objects, sysroot libraries and builtins.
#
# Usage (from anywhere):
#   terminal-emulator/scripts/rebuild-libtermux.sh
#
# After a rebuild: update src/main/jniLibs/SHA256SUMS and PROVENANCE.md in the
# same commit. `PrebuiltLibraryPinTest` fails until both agree with the new
# binaries.
set -euo pipefail

cd "$(dirname "$0")/.."

NDK="${ANDROID_NDK_HOME:-${ANDROID_NDK_ROOT:-}}"
if [[ -z "${NDK}" && -n "${ANDROID_HOME:-}" ]]; then
  NDK="$(find "$ANDROID_HOME/ndk" -maxdepth 1 -mindepth 1 -type d 2>/dev/null | sort -V | tail -1 || true)"
fi
if [[ -z "${NDK}" || ! -d "$NDK" ]]; then
  echo "error: Android NDK not found. Set ANDROID_NDK_HOME." >&2
  exit 1
fi

OUT="build/ndk-libtermux"
rm -rf "$OUT"
mkdir -p "$OUT"

HOST_PREBUILT="$(find "$NDK/toolchains/llvm/prebuilt" -maxdepth 1 -mindepth 1 -type d 2>/dev/null | head -1 || true)"
HOST_CLANG="$HOST_PREBUILT/bin/clang"
USE_NDK_BUILD=0
if [[ -x "$NDK/ndk-build" && -x "$HOST_CLANG" ]]; then
  # Probe that the NDK host compiler can actually execute here (x86_64 NDK
  # binaries fail with ENOEXEC on aarch64 Android).
  if "$HOST_CLANG" --version >/dev/null 2>&1; then
    USE_NDK_BUILD=1
  fi
fi

if [[ "$USE_NDK_BUILD" == "1" ]]; then
  "$NDK/ndk-build" \
    NDK_PROJECT_PATH="$OUT" \
    APP_BUILD_SCRIPT="$PWD/src/main/jni/Android.mk" \
    APP_ABI="arm64-v8a armeabi-v7a" \
    APP_PLATFORM="android-28" \
    APP_SUPPORT_FLEXIBLE_PAGE_SIZES=true \
    APP_LDFLAGS="-Wl,-z,max-page-size=16384" \
    NDK_OUT="$OUT/obj" \
    NDK_LIBS_OUT="$OUT/libs"
  for abi in arm64-v8a armeabi-v7a; do
    mkdir -p "$OUT/$abi"
    mv "$OUT/libs/$abi/libtermux.so" "$OUT/$abi/libtermux.so"
  done
else
  # Native-host fallback: Termux clang/lld + the NDK sysroot and runtime.
  CLANG="${CLANG:-$(command -v clang || true)}"
  if [[ -z "$CLANG" || ! -x "$CLANG" ]]; then
    echo "error: NDK host clang cannot run here and no native clang found." >&2
    exit 1
  fi
  SYSROOT="$HOST_PREBUILT/sysroot"
  RESOURCE_DIR="$(find "$HOST_PREBUILT/lib/clang" -maxdepth 1 -mindepth 1 -type d 2>/dev/null | sort -V | tail -1 || true)"
  if [[ ! -d "$SYSROOT/usr/include" || -z "$RESOURCE_DIR" || ! -d "$RESOURCE_DIR/lib/linux" ]]; then
    echo "error: NDK sysroot/resource dir incomplete under $HOST_PREBUILT" >&2
    exit 1
  fi
  echo "info: NDK host prebuilt cannot execute here; using $CLANG with NDK sysroot $SYSROOT"
  build_abi() {
    local target="$1" abi="$2"
    mkdir -p "$OUT/$abi"
    "$CLANG" \
      --target="$target" \
      --sysroot="$SYSROOT" \
      -resource-dir "$RESOURCE_DIR" \
      -fPIC -O2 -DANDROID \
      -shared \
      -Wl,-soname,libtermux.so \
      -Wl,-z,max-page-size=16384 \
      -Wl,--build-id=sha1 \
      src/main/jni/termux.c \
      -o "$OUT/$abi/libtermux.so"
  }
  build_abi "aarch64-linux-android28" "arm64-v8a"
  build_abi "armv7a-linux-androideabi28" "armeabi-v7a"
fi

# 16 KiB-page devices refuse a 4 KiB-aligned arm64 library: check before copying.
READELF="$HOST_PREBUILT/bin/llvm-readelf"
if [[ ! -x "$READELF" ]] || ! "$READELF" --version >/dev/null 2>&1; then
  READELF="$(command -v llvm-readelf || command -v readelf || true)"
fi
if [[ -z "$READELF" ]]; then
  echo "error: no readelf/llvm-readelf available to verify ELF alignment" >&2
  exit 1
fi
for abi in arm64-v8a armeabi-v7a; do
  "$READELF" -lW "$OUT/$abi/libtermux.so" |
    awk '$1 == "LOAD" { n++; if ($NF != "0x4000" && $NF != "0x10000") bad = 1 } END { exit (bad || !n) }' ||
    { echo "error: $abi libtermux.so is not 16 KiB aligned" >&2; exit 1; }
done

# Preserve the JNI entry points the Java layer binds; a stripped/miscompiled
# rebuild must not silently lose a method.
NM="$(command -v nm || true)"
if [[ -n "$NM" ]]; then
  for abi in arm64-v8a armeabi-v7a; do
    symbols="$("$NM" -D --defined-only "$OUT/$abi/libtermux.so")"
    for required in createSubprocess setPtyWindowSize setPtyUTF8Mode waitFor close; do
      grep -q "Java_com_termux_terminal_JNI_${required}$" <<<"$symbols" ||
        { echo "error: $abi libtermux.so is missing Java_com_termux_terminal_JNI_${required}" >&2; exit 1; }
    done
  done
fi

for abi in arm64-v8a armeabi-v7a; do
  src="$OUT/$abi/libtermux.so"
  dst="src/main/jniLibs/$abi/libtermux.so"
  test -f "$src" || { echo "error: missing $src" >&2; exit 1; }
  cp "$src" "$dst"
  chmod 644 "$dst"
  echo "updated $dst"
done

echo
echo "New hashes (update src/main/jniLibs/SHA256SUMS and PROVENANCE.md, and drop"
echo "libtermux.so from NativePageAlignmentTest's known exceptions):"
sha256sum src/main/jniLibs/*/libtermux.so
