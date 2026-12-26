# Provenance — :terminal-emulator

- **Upstream:** https://github.com/termux/termux-app
- **Tag:** `v0.118.3`
- **Exact commit:** `5b657c6adf4304e5198951ce815fe0205dcac29c`
- **License:** Apache-2.0 (the upstream tree's LICENSE.md names
  `terminal-emulator` as the Apache-2.0 component of its GPLv3 tree —
  the Jackpal Android-Terminal-Emulator lineage).
- **Vendored:** 2026-08-29, replacing the GPL-3.0-only
  `com.github.tiny-computer:terminal-lib` (and its JitPack repository),
  which were removed in the same change.

## What was copied

| Upstream path (terminal-emulator module) | Here |
|---|---|
| `src/main/java/com/termux/terminal/**` (emulator, PTY/JNI interface, session, styles, key handling) | `src/main/java/com/termux/terminal/` — verbatim |
| `src/main/jni/**` (`termux.c`, Android.mk — the `forkpty` JNI layer) | `src/main/jni/` — verbatim |
| `src/main/jniLibs/**` (prebuilt `libtermux.so` for arm64-v8a + armeabi-v7a) | `src/main/jniLibs/` — originally verbatim; now rebuilt from the vendored JNI source for 16 KiB alignment (see below) |
| `src/test/java/com/termux/terminal/**` (upstream JVM emulator suite) | `src/test/java/com/termux/terminal/` — verbatim, and still run by this project's checks |

## Local changes (kept minimal, recorded here)

- Added this repo's Gradle build file (`build.gradle.kts`): plain Java
  Android library, `minSdk 28` (the app's floor since the real-PTY phase;
  upstream's own floor is 24), Java 17 toolchain, `androidx.annotation`
  dependency, JUnit test dependency.
- Added `consumer-rules.pro` (empty placeholder, upstream parity).
- License/provenance records: `LICENSE` (Apache-2.0 verbatim), `NOTICE`, this file.
- Rebuilt `src/main/jniLibs/**/libtermux.so` from the vendored JNI source with
  16 KiB ELF alignment; `scripts/rebuild-libtermux.sh` documents the build
  (see “Native binary pin and rebuild” below). The emulator Java sources and
  test suite remain byte-identical to the pinned commit. Bumping the vendored
  sources without updating the commit hash above is caught by
  `TerminalStackLicenseGuardTest`.

## Native binary pin and rebuild

`src/main/jniLibs/{arm64-v8a,armeabi-v7a}/libtermux.so` are pinned by
`src/main/jniLibs/SHA256SUMS`:

```
7aee1e5cbd03a3b27161d743d685a2658a785f788b0ead61f3c68d1a83f0577e  arm64-v8a/libtermux.so
de42260a59d01d71439d14494f0b05fce600c0c8b97a4f8c194133cf444bf136  armeabi-v7a/libtermux.so
```

`PrebuiltLibraryPinTest` recomputes both hashes on every `:terminal-emulator`
test run, so a silently replaced binary fails the build.

The upstream v0.118.3 prebuilt binaries were 4 KiB-aligned, which Android's
16 KiB-page devices reject for the arm64 library. Both ABIs are therefore
rebuilt from the vendored `src/main/jni/termux.c` and `Android.mk` with the
Android NDK r28c (28.2.13676358), `APP_PLATFORM=android-28`, and
`-Wl,-z,max-page-size=16384`; the 32-bit binary is also 0x4000-aligned. On
native aarch64 Termux, where the official NDK's prebuilt host clang is x86_64
and cannot execute, `scripts/rebuild-libtermux.sh` compiles and links with
Termux clang/lld against the NDK r28c sysroot and resource directory; the ELF
still records `built by NDK r28c (13676358)` and standard Android APIs. The
JNI entry points (`createSubprocess`, `setPtyWindowSize`, `setPtyUTF8Mode`,
`waitFor`, `close`) are verified by the script before copying. Dynamic
dependencies are `libc.so` and `libdl.so` (bionic).

To reproduce with Android NDK r28c available (`ANDROID_NDK_HOME` set, or
installed under `ANDROID_HOME/ndk`):

```sh
terminal-emulator/scripts/rebuild-libtermux.sh
# update SHA256SUMS + PROVENANCE.md if the bytes/toolchain changed
```

`NativePageAlignmentTest` requires every arm64 library in `app` and this
module to have PT_LOAD p_align >= 0x4000; `libtermux.so` is no longer excepted.
