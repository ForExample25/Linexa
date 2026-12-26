# Changelog

All notable changes to Linexa are recorded here. Release notes shown inside the
app live in `ReleaseNotesCatalog.kt` and cover the same changes for the running
version. Versions use [Semantic Versioning](https://semver.org/) with the
Android `versionCode` listed for upgrade ordering.

## 0.3.0 — 2026-12-26

**Stable release · `versionCode` 1003**

The first stable release. It redesigns RootFS setup and the app launcher, adds
two complete design styles, expands the interface to eleven languages, and
introduces guided onboarding and workspace access profiles. The release also
adds a root-first terminal, opt-in microphone capture, a gated GPU capability
bridge, and 16 KiB-aligned native libraries.

### New features

- **Redesigned RootFS setup**: remote distribution catalog
  (`linexa-rootfs`, `lrs-catalog/1`) refreshed every 24 hours, bundled
  distribution families merged with catalog entries, `entry_id` support for
  multiple releases of one family, guided and manual install paths, download
  progress, and a fail-closed installability check.
- **Expanded app launcher and app details**: catalog metadata, architecture,
  libc and capability compatibility checks, guest prerequisites, install and
  update progress, log cards, installed-version verification (including
  self-updating tools), pending-operation recovery, and per-app launch
  settings (working directory, extra arguments, encrypted environment values,
  root emulation request).
- **AI-agent security warning**: apps tagged as AI agents show resolved bridge
  state, an isolated working-directory option that is explicitly not a sandbox,
  and guidance to use the tool's own permission mode.
- **Two design styles**: Prompt Native (new default) and Haven Evolved,
  independent of light/dark mode and accent color; switching is immediate and
  does not restart workspaces.
- **Eleven interface languages**: English, Persian, Simplified Chinese, Hindi,
  Russian, Arabic, German, French, Spanish, Portuguese and Japanese, with
  locale-driven layout direction (`fa` and `ar` RTL), per-app language
  selection, and Android 13+ per-app language entries.
- **Guided first-run introduction**: presents the workspace workflow and offers
  guided setup or manual RootFS import; skippable and shown once per
  installation.
- **Workspace access profiles and Permissions & Integrations**: Restricted,
  Recommended and Extended defaults; typed status for notifications, shared
  storage, clipboard, URL opening, networking, SSH and other optional
  capabilities.
- **Safer guest URL bridge** (`open-url`): validates `http`/`https` links
  host-side, removes guest-supplied intent details, bounds record and URL
  sizes, uses one-shot nonces, and applies a per-workspace rate limit.
- **Catalog install-command policy**: flags pipe-to-interpreter downloads
  without a pinned digest, downloads without a digest, and unpinned URLs;
  lenient by default, with a strict mode for catalog checks.
- **Root-first terminal**: every new terminal, restored session, shortcut and
  app launch starts as guest root inside PRoot (`proot -0`, `HOME=/root`,
  working directory `/root`) with no manual Root Shell step. The preserved
  `linexa` account remains available through the explicit **Normal user
  shell** action in Recent Sessions.
- **Microphone bridge (opt-in)**: a per-workspace `mic` feature, off in every
  access profile, asks for Android `RECORD_AUDIO` only when the user enables
  it and captures on demand through a guest FIFO only while a guest program is
  reading it. Android captures mono and delivers the documented stereo s16le
  48 kHz wire format; nothing is persisted on the host.
- **GPU capability bridge (gated)**: a per-workspace `gpu` feature is wired
  through capability policy and reports `UNAVAILABLE` while VirGL host
  binaries are not bundled, leaving guests on Mesa software rendering.

### Improvements

- **Simplified app tile menu**: long-press now offers only Pin/Unpin for
  uninstalled apps and Pin/Unpin plus Uninstall for installed apps; in-flight
  operations expose only View progress. The removed entries (favorites, hide,
  details, install, launch, workspace shortcut and duplicate command) no longer
  appear in the visual or TalkBack menu.
- **Completion and status headers**: the "Installed and verified" pill and
  other status pills no longer share a row with card titles, keeping distro
  names and totals readable on narrow screens and large font scales; pills use
  compact padding.
- **In-app update verification**: updates require a published file size and
  SHA-256 digest, then verify package name, signing certificate, size, hash and
  release version before handoff, and re-check the stored APK before install.
- **Lower background load**: download and import progress persist less often,
  file-watching backs off when idle, and workspace status collection repeats
  less work.
- **File manager**: collision prompts appear only when an import would actually
  collide, transfer staging is cleaner, and editor/archive checks are firmer.
- **Terminal**: clearer keyboard-toggle icon, bottom tab strip that matches the
  navigation style, and hardened terminal-window lifecycle and teardown.
- **Desktop smooth mode and VNC pipeline**: Desktop settings can scale the VNC
  framebuffer uniformly to 100%, 75% or 67% (preserving aspect ratio and
  scaling DPI to match) and optionally request 16-bit RGB565 frames to halve
  wire and bitmap size; 1:1 / 32-bit remains the default. Keyboard, pointer
  and wheel writes share a serialized IO lane, frames stream directly into
  the surface instead of recomposing for every frame, Raw wire buffers are
  reused with length-aware reads, pixel decoding is batched, and framebuffer
  update requests pause while the app is in the background and resume on
  return without closing the connection.
- **Desktop preset setup**: first-time XFCE starts disable the compositor
  only when no user setting exists (existing choices are never overwritten),
  and APT desktop preset installs use explicit package lists with
  `--no-install-recommends`, suppressed translation indexes, and unsafe-io
  limited to the initial install; the package-size simulation mirrors the
  same options and packages.
- **Install wizard**: the header shows the current step and failure state more
  clearly.
- **Alpine package management**: installs are detected correctly when the
  package is provided by another installed package, and installed-package
  listing no longer returns empty on older `apk-tools`.
- **Root shell and sudo**: profile-gated root emulation and a clearer
  root-emulated execution path.
- **File manager host fast path**: direct host reads for safe paths, reducing
  PRoot launches during navigation while preserving guest fallback for bind
  mounts and mutation paths.
- **Toolchain and 16 KiB native alignment**: Gradle 8.14.9, AGP 8.13.2,
  Kotlin 2.2.21, KSP 2.2.21-2.0.5, Hilt 2.57.2, compileSdk/targetSdk 36,
  build-tools 36.0.0 and NDK 28.2.13676358. `libtermux.so` was rebuilt for both
  ABIs with 16 KiB maximum page size, and all bundled `arm64-v8a` ELF
  segments have `p_align >= 0x4000`; release verification runs
  `zipalign -P 16`. No physical 16 KiB-page device was available for runtime
  validation.
- **Monotonic runtime deadlines**: process-tree termination grace, rootfs
  extraction timeouts, VNC port readiness waiting and X11 socket readiness now
  use monotonic time, so wall-clock steps cannot expire budgets early or
  shorten grace periods.
- **Pacman provisioning**: SSH, VNC and desktop preset provisioning on Arch
  use `pacman -Syu` instead of `-Sy`, avoiding unsupported partial upgrades.
- **Android 15+ download timeout handling**: `DownloadService.onTimeout`
  records a timeout failure/interrupted state, preserves resumable partial
  files and sidecars, and stops the foreground service promptly within the
  Android 15+ `dataSync` lifetime limit.
- **CI and release workflow hardening**: GitHub Actions are pinned to commit
  SHAs; the release workflow separates the read-only build job from a manual
  publish job, verifies the signature, `zipalign -P 16` and checksums, and
  refuses to overwrite an existing release.
- **Documentation**: added audio/microphone and GPU acceleration references and
  updated device compatibility, testing, build and troubleshooting notes for
  the 0.3.0 toolchain and device validation.

### Fixes

- Updated bundled `commons-lang3` to 3.18.0 to address GHSA-j288-q9x7-2f5v /
  CVE-2025-48924.
- Hardened runtime teardown, rootfs writes, archive validation, and temporary
  file cleanup so failures are reported instead of treated as success.
- Fixed file-watcher and progress persistence churn.
- Fixed thread leaks on workspace teardown and management terminal close: stopping
  a workspace now wakes an audio pump blocked in FIFO open, and the management
  terminal's Close action ends the host shell and releases its PTY while Minimize
  keeps it running. Workspaces and Activity share one activity-scoped management
  terminal ViewModel.
- Fixed handling of symlinked and invalid archive entries, and ensured failed
  teardown retains state instead of reporting a clean stop.
- Fixed PulseAudio unload commands so disabling audio or microphone still
  removes the FIFO and `/etc/asound.conf` when `pactl` is absent, and unloads
  only Linexa's own `module-pipe-sink`/`module-pipe-source` rather than other
  user-loaded modules.
- Replaced a `produceState` implementation flagged by Android lint with
  `remember` + `LaunchedEffect` for workspace rootfs previews, without
  suppressing the check.

### Security and reliability

- Workspace rootfs writes are confined by a canonical path guard; custom
  `config.yaml` bind mounts are restricted to an allowlist and rejected paths
  produce typed diagnostics.
- App launch environment values are encrypted at rest with Android Keystore
  AES-GCM; protected host variables cannot be overridden.
- Update APK verification fails closed and re-checks the stored artifact.
- Unverified shutdown markers isolate a workspace until an explicit stop
  confirms teardown; startup recovery is inventory-only and never signals
  processes.

### Compatibility and upgrade notes

- Signed with the same release key as `0.1.0-beta` and `0.2.0`.
  `versionCode` 1003 installs over 1002 and preserves workspaces, settings and
  the selected language.
- The default design style is Prompt Native. Existing installations can switch
  to Haven Evolved in Settings → Appearance at any time.
- The universal APK packages `arm64-v8a` and `armeabi-v7a`; `arm64-v8a` is the
  tested and supported runtime architecture. All bundled `arm64-v8a` ELF
  segments and both `libtermux.so` binaries are 16 KiB-page aligned
  (`p_align >= 0x4000`); `armeabi-v7a` ELF segments remain 4 KiB-page aligned
  (`p_align >= 0x1000`).
- No Room migration is required for this release; existing databases remain
  compatible.

### Known limitations and 0.3.x follow-up

- **App-death recovery**: the ownership-journal contract is dormant and has no
  production caller; process-death recovery is not implemented. A background
  `InstallCoordinator` race remains open.
- **Download verification**: some Arch catalog entries and upstream RootFS
  mirrors do not yet have app-side digest verification; the install policy
  reports these as findings.
- **SSH and clipboard**: SSH networking/LAN exposure remains disclosed and
  unhardened by default; clipboard bridging defaults are unchanged and only the
  URL bridge gained a rate limit.
- **CI publishing**: GitHub Actions are commit-SHA pinned and the release
  workflow verifies the signature, `zipalign -P 16`, and checksums, but it
  does not produce an SBOM. Publishing is a manual dispatch step and requires
  repository signing secrets; without them the workflow cannot produce a
  signed artifact.
- **Localization**: Arabic, German, French, Spanish, Portuguese and Japanese are
  machine-assisted drafts without native-speaker review; Arabic device RTL
  checks and long-string fit reviews remain pending.
- **Shared storage**: SAF grant records exist but guest sync mirrors are not
  implemented.
- **Architecture scope**: only `arm64-v8a` is tested and supported at runtime;
  `armeabi-v7a` packaging is present but unverified on hardware, and x86_64
  devices and emulators remain unsupported.
- **Audio and microphone device coverage**: microphone capture and the
  permission-denied gate passed on the Android 17 test device, and the debug
  audio harness opened the production `AudioSink`/`Active(ALSA)` path with a
  guest FIFO write and clean disable. Audible output from the device speaker
  was not acoustically verified, and the real Android permission dialog, the
  PulseAudio path, and playback/microphone across Android versions remain
  untested on hardware.
- **GPU acceleration**: no VirGL host binaries are bundled, so the gated `gpu`
  feature reports `UNAVAILABLE` and guests stay on software rendering. Real
  GPU acceleration is untested on device; historical verification predates
  this build and is not re-claimed.
- **Desktop validation is partial**: on the Android 17 test device, Ubuntu +
  XFCE desktop auth-gate, start, VNC connect/decode, clipboard, xterm keyboard
  input, reconnect, resume, a second start/VNC/stop cycle, and cleanup were
  exercised across 2026-12-24–26 runs. Visible desktop painting was not robustly
  demonstrated (the 2026-12-25 inspected frame was uniformly black; the
  2026-12-26 frame had only 1 non-black sample out of 20,035 and
  `painted_initially=false`), Ubuntu `xev` pointer press failed on 2026-12-25,
  and loopback bind proof stayed `Unverified` because Android 17 denies guest
  `ss` netlink and `/proc/net/tcp` access. On 2026-12-26 the run lost foreground
  focus after clipboard reconcile and did not complete clipboard/input/
  reconnect/resume before the harness timeout (the 2026-12-25 run completed
  those steps). Smooth mode, RGB565, background pause/resume, the first-run
  XFCE compositor guard, lightweight APT preset installs, and the serialized
  VNC writer are source/JVM-verified only; no device frame-rate measurement was
  recorded. Removing `PROOT_NO_SECCOMP=1` for privileged launches, Baseline
  Profiles (blocked by dependency-verification metadata and the offline module
  cache), GPU VirGL, `-rfbunixpath`, and VNC input coalescing are deferred to
  0.3.x.
- **Device acceptance**: verification covers one arm64 Android 17 device
  (API 37, 4 KiB pages) plus JVM/CI tests; Android 9–16, `armeabi-v7a`, a real
  16 KiB-page device, and a full desktop/SSH teardown matrix remain untested on
  hardware. There is no multi-device compatibility claim. Ten of thirteen WPL
  lifecycle scenarios passed; the long-idle scenarios (`s08`, `s11`, `s13`)
  were blocked by device UI touches and OS background freezing rather than
  accepted as passes. `RuntimeDeviceTest`, `InstallProbeThrottleAuditTest` and
  `TerminalLatencyAuditTest` passed after test-only harness fixes. Device UI
  smoke tests for navigation and settings currently fail on API 37 inside
  `espresso-core 3.6.1` (`InputManager.getInstance` reflection), which is a
  test-framework incompatibility rather than an app crash.

## 0.2.0 — 2026-11-28

**Beta release · `versionCode` 1002**

- Added in-app update checks and signed APK verification.
- Added Persian interface with RTL-aware typography and per-app language
  selection.
- Release builds use R8 shrinking and resource shrinking.
- Faster workspace re-entry after Stop, stable terminal first-frame layout,
  structured terminal exit explanations, and a silent-output watchdog.
- Hardened PTY cleanup and guarded workspace deletion/install cleanup against
  symlink traversal outside the workspace.
- Hardened install recovery and cancellation.
- Published consistently under `GPL-3.0-only` for Linexa's own source.

## 0.1.0-beta — 2026-11-14

**First public beta · `versionCode` 1**

- Initial public release with PRoot-based isolated Linux workspaces, staged
  RootFS import, a real PTY terminal, embedded VNC and WebView desktop modes,
  file manager, package manager, task manager, and workspace networking
  settings.
- Legacy `.tiny.yaml` import compatibility and attribution for bundled
  third-party programs.
