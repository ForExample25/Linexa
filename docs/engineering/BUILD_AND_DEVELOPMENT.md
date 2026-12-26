# Build and Development

**Status:** Current — describes the implemented build configuration and development workflow, verified against source for `0.3.0` stable (2026-12-26).

**Project:** Linexa Linux Workspace (`com.fem.linexa`)

**Source locations:** `app/build.gradle.kts`, `build.gradle.kts`, `settings.gradle.kts`, `gradle.properties`, `gradle/wrapper/`, `AGENTS.md`, `app/src/main/AndroidManifest.xml`, `app/src/main/jniLibs/`

---

## 1. Purpose

This document is the reference for Linexa's build configuration, toolchain, SDK settings, jniLibs, signing, and development workflow.

---

## 2. Scope

In scope:

- Toolchain versions (Gradle, JDK, Kotlin, AGP, Compose BOM, Hilt, Room, KSP, Navigation)
- SDK settings (compileSdk, targetSdk, minSdk, ABI filters)
- Gradle modules (`:app`, `:terminal-emulator`, `:terminal-view`)
- jniLibs packaging (`lib__*__.so` naming, `useLegacyPackaging`)
- Signing (`local.properties`, fail-loud behavior)
- Build commands
- Toolchain constraints

Out of scope:

- Runtime architecture: [`architecture/`](../architecture/)
- Feature documentation: [`features/`](../features/)

---

## 3. Current implementation status

| Area | Status | Evidence |
|---|---|---|
| Gradle wrapper 8.14.9 | Implemented | `gradle/wrapper/gradle-wrapper.properties` |
| JDK 17 | Implemented | `build.gradle.kts`, `app/build.gradle.kts` |
| Kotlin 2.2.21 | Implemented | `build.gradle.kts` |
| AGP 8.13.2 | Implemented | `build.gradle.kts` |
| Compose BOM 2024.06.00 (runtime 1.6.8) + compiler plugin 2.2.21 | Implemented | `app/build.gradle.kts`, `build.gradle.kts` |
| Hilt 2.57.2 via KSP | Implemented | `app/build.gradle.kts` |
| Room 2.7.2 | Implemented | `app/build.gradle.kts` |
| Navigation 2.7.7 | Implemented | `app/build.gradle.kts` |
| KSP 2.2.21-2.0.5 | Implemented | `build.gradle.kts` |
| compileSdk/targetSdk 36, minSdk 28 | Implemented | `app/build.gradle.kts` |
| buildToolsVersion 36.0.0, NDK 28.2.13676358 | Implemented | `app/build.gradle.kts` |
| JVM target 17 | Implemented | `app/build.gradle.kts` |
| ABI filters arm64-v8a + armeabi-v7a | Implemented | `app/build.gradle.kts` ndk block |
| R8 code shrinking, optimization, resource shrinking (release) | Implemented | `app/build.gradle.kts` `isMinifyEnabled`/`isShrinkResources` |
| Pinned per-release `versionCode`, `BuildConfig.IS_BETA` (0.3.0: 1003, stable, `IS_BETA=false`) | Implemented | `app/build.gradle.kts` |
| Signing from `local.properties`, fail-loud | Implemented | `app/build.gradle.kts` `signingConfigs` |
| APK signing-certificate continuity check | Implemented | `ReleaseSigningIdentity`, `ApkValidator` |
| 16 KiB native alignment (`libtermux.so` both ABIs, `zipalign -P 16`) | Implemented | `terminal-emulator/PROVENANCE.md`, `scripts/rebuild-libtermux.sh` |
| CI workflow (`assembleDebug`, JVM tests, lint, terminal-emulator tests, hard-link gate) | Implemented | `.github/workflows/ci.yml` |
| Release workflow (tag build, manual publish) | Implemented | `.github/workflows/release.yml` |
| Lint gate | Implemented | `app/build.gradle.kts` `lint` block |

---

## 4. Technical overview

### 4.1 Toolchain

Use a full JDK 17 and an Android SDK with platform 36, build-tools 36.0.0
and NDK 28.2.13676358. Point Gradle at the SDK with `sdk.dir` in
`local.properties` or with `ANDROID_HOME`/`ANDROID_SDK_ROOT`. The committed
Gradle wrapper downloads the pinned Gradle distribution.

| Item | Version | Source |
|---|---|---|
| Gradle wrapper | 8.14.9 | `gradle/wrapper/gradle-wrapper.properties` |
| Java/JDK | 17 | toolchain |
| Kotlin | 2.2.21 | `build.gradle.kts` |
| AGP | 8.13.2 | `build.gradle.kts` |
| Compose BOM | 2024.06.00 (runtime 1.6.8) | `app/build.gradle.kts` |
| Compose compiler plugin | 2.2.21 | `build.gradle.kts` |
| Hilt | 2.57.2 | `app/build.gradle.kts` |
| Room | 2.7.2 | `app/build.gradle.kts` |
| Navigation | 2.7.7 | `app/build.gradle.kts` |
| KSP | 2.2.21-2.0.5 | `build.gradle.kts` |
| compileSdk/targetSdk | 36 | `app/build.gradle.kts` |
| minSdk | 28 | `app/build.gradle.kts` |
| buildToolsVersion | 36.0.0 | `app/build.gradle.kts` |
| NDK | 28.2.13676358 | `app/build.gradle.kts` |
| JVM target | 17 | `app/build.gradle.kts` |

Toolchain and AGP/Kotlin/SDK version settings are **frozen by `AGENTS.md`** and must not be changed for feature work. JitPack is not used; repositories are `google()` and `mavenCentral()` only. The toolchain upgrade keeps `gradle/verification-metadata.xml` in sync for dependency verification.

### 4.2 Gradle modules

`settings.gradle.kts` declares three modules: `:app`, `:terminal-emulator`, `:terminal-view`. The two terminal modules are vendored Apache-2.0 Termux libraries (see `terminal-emulator/PROVENANCE.md`, `terminal-view/PROVENANCE.md`).

### 4.3 jniLibs packaging

Native binaries (PRoot, BusyBox, GNU tar, Zstandard, tmux, loader, dependency libraries) are vendored in `app/src/main/jniLibs/` for `arm64-v8a` and `armeabi-v7a` only. The `lib__*__.so` naming is required because AGP auto-packages only `lib*.so` jniLibs entries; `BootstrapManager` re-maps them to friendly names under `{filesDir}/bootstrap/{bin,lib}` at runtime. The `packaging { jniLibs }` block in `app/build.gradle.kts` sets `useLegacyPackaging = true`, so the `.so` entries remain compressed in the APK (required by the release packaging/alignment setup).

All bundled arm64 ELF `PT_LOAD` segments and the vendored `terminal-emulator` JNI layer (`libtermux.so`) for both ABIs are built with `p_align >= 0x4000` (16 KiB). `terminal-emulator/PROVENANCE.md`, `terminal-emulator/src/main/jniLibs/SHA256SUMS`, and `terminal-emulator/scripts/rebuild-libtermux.sh` record the rebuild; release verification checks APK alignment with `zipalign -P 16`.

No x86_64 `libproot.so` exists; x86_64 emulators cannot launch workspaces (install-time refusal via `abiFilters`).

### 4.4 Versioning and signing

`versionName` and `versionCode` are pinned per release in `app/build.gradle.kts`.
`0.3.0` ships `versionCode = 1003`, strictly greater than `0.2.0` (`1002`) and
`0.1.0-beta` (`1`). The value can be overridden for a CI hotfix with
`LINEXA_VERSION_CODE` or `-Plinexa.versionCode=…`, but the artifact and the
`ReleaseNotesCatalog` entry must agree. `BuildConfig.IS_BETA` records whether
the release is a beta; `0.3.0` is the first stable release and defaults to
`false`.

Release signing reads four properties from `local.properties` (gitignored): `signing.storeFile`, `signing.storePassword`, `signing.keyAlias`, and `signing.keyPassword`. The release build fails loudly when the credentials or the keystore file are missing; it does not silently produce an unsigned release APK.

`local.properties` and the keystore are machine-local secrets. Do not commit either, and back up the release keystore separately: losing it makes future in-place updates signed with that key impossible. The update checker verifies that a downloaded APK is signed by the existing release certificate before handing it to Android's installer; changing the key would break both in-place updates and that check.

### 4.5 Build commands

```bash
# 1. JDK 17+ (a full JDK — AGP's JdkImageTransform needs jlink; a JRE fails)
# 2. Point the build at your SDK in local.properties (gitignored):
#        sdk.dir=/path/to/android-sdk
# 3. Build:
./gradlew :app:assembleDebug          # debug APK
./gradlew :app:assembleRelease        # signed release APK
./gradlew :app:testDebugUnitTest      # JVM unit-test suite
./gradlew :terminal-emulator:testDebugUnitTest  # vendored terminal tests
./gradlew :app:testReleaseUnitTest --tests 'com.fem.linexa.domain.whatsnew.ReleaseNotesCatalogTest'
./gradlew :app:verifyUnitTestReport   # zero-test / failing-suite gate
./gradlew :app:lintDebug              # lint gate (errors fail the build)
```

For an offline host add `--offline` to every Gradle command; all required
artifacts must already be in the Gradle cache or local repositories, and
dependency verification stays enabled.

Release builds run R8 code shrinking, optimization, and resource shrinking.
The keep rules are static-verified by `TerminalJniShrinkerRuleTest`; a
physical-device release smoke is part of the publication checklist.

Record the exact command and full result on every verification run. Do not report a partial or filtered run as a full-suite pass.

### 4.6 CI and release automation

`.github/workflows/ci.yml` runs on pushes to `main` and on pull requests. It
sets up Temurin JDK 17 and Android SDK platform 36 / build-tools 36.0.0 with
read-only repository permissions, runs
`./gradlew :app:assembleDebug :app:testDebugUnitTest :app:lintDebug
:terminal-emulator:testDebugUnitTest`, requires the workspace hard-link JVM
test to run and pass on Linux (it may skip only on Android hosts whose SELinux
policy denies `link(2)`), and uploads the lint report, unit-test reports and
debug APK. Actions are pinned to commit SHAs with the tag kept as a comment.

`.github/workflows/release.yml` builds and verifies a tagged release but does
not publish automatically: a tag push builds and tests only. A manual
`workflow_dispatch` with `publish: true` creates the GitHub Release, refusing
to overwrite an existing release. The build job runs the JVM and
terminal-emulator tests, `lintRelease`, the running-build
`ReleaseNotesCatalogTest`, builds the signed APK and AAB, verifies APK
signature and `zipalign -P 16`, and writes `SHA256SUMS`; a separate publish job
with write permission attaches the assets with GitHub's generated release
notes. Signing material is supplied only through repository secrets and
decoded into the runner's temporary directory; it is never committed. If the
repository secrets are not configured, publishing can still be done manually
with local verified artifacts.

### 4.7 Termux/Bionic hosts

On an aarch64 Bionic JVM (Termux), the JVM test suite can fail at KSP worker
initialization with `UnsatisfiedLinkError: libm.so.6 not found`, because the
default SQLite JDBC native is glibc-linked. This is an environment issue, not a
project defect. Use a glibc Linux host or a Bionic-compatible SQLite JDBC
native when running the suite on Termux. Do not commit machine-specific native
paths.

Termux-specific build notes (machine-local, not committed):
- AGP's Maven `aapt2` and build-tools 36 `aapt2` are x86_64 ELF binaries that
  cannot execute on aarch64 Android. Point
  `android.aapt2FromMavenOverride` in `~/.gradle/gradle.properties` at the
  host's native `aapt2`.
- Build-tools `zipalign` is x86_64; use the aarch64 glibc helper with `-P 16`
  through the glibc runner (for example
  `grun <sdk>/extras/glibc-tools/zipalign -P 16 -c -v 4 <apk>`). Invoking the
  helper directly fails with `libc.so: invalid ELF header`.
- NDK r28c's prebuilt host compiler is x86_64; `rebuild-libtermux.sh` detects
  that it cannot execute and links with the host's native clang against the NDK
  sysroot. See `terminal-emulator/PROVENANCE.md`.
- Offline builds may use pinned local fallback repositories for a few modules;
  CI uses normal repositories and dependency verification. Do not disable
  dependency verification.

---

## 5. Limitations and known issues

- CI does not run instrumentation tests or sign a release; those are verified
  locally or on the publication runner.
- Instrumentation smoke tests live in `app/src/androidTest/`; they require a
  connected device or emulator.
- Target SDK 36. Store-policy target requirements are external; keep the
  committed toolchain versions unchanged for feature work.
- Offline Compose BOM 2024.06.00 (runtime 1.6.8) ships a lint jar that cannot
  read Kotlin 2.2 stdlib metadata; the three affected Compose detectors
  (`StateFlowValueCalledInComposition`, `CoroutineCreationDuringComposition`,
  `FlowOperatorInvokedInComposition`) are disabled in `app/build.gradle.kts`
  until Compose is upgraded. All other lint checks stay active.
- No version catalog; dependency guard tests key on coordinates in
  `build.gradle.kts`. Adopting a version catalog is deferred.
- Seven Robolectric/Compose classes cannot run on an aarch64 Linux/Termux JVM
  because of missing Conscrypt natives; the default task excludes only those
  classes on `aarch64`, and CI covers them on x86_64. See
  [`TESTING_STRATEGY.md`](./TESTING_STRATEGY.md).
- No SBOM or artifact-signing publication beyond APK signing is produced yet.
  The release workflow requires repository signing secrets that are not
  committed to the repository.

---

## 6. Related documentation

- [`AGENTS.md`](../../AGENTS.md) — build environment instructions, toolchain constraints
- [`architecture/SYSTEM_ARCHITECTURE.md`](../architecture/SYSTEM_ARCHITECTURE.md) — module layout
- [`architecture/DATA_AND_PERSISTENCE.md`](../architecture/DATA_AND_PERSISTENCE.md) — Room schema, migrations
- [`engineering/TESTING_STRATEGY.md`](./TESTING_STRATEGY.md) — test layers and commands
- [`app/src/main/jniLibs/BINARY-MANIFEST.md`](../../app/src/main/jniLibs/BINARY-MANIFEST.md) — native binary provenance
- [`third_party/proot/BUILD-NOTES.md`](../../third_party/proot/BUILD-NOTES.md) — PRoot rebuild notes
