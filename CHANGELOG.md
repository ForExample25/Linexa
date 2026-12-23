# Changelog

All notable changes to Linexa are recorded here. Release notes shown inside the
app live in `ReleaseNotesCatalog.kt` and cover the same changes for the running
version. Versions use [Semantic Versioning](https://semver.org/) with the
Android `versionCode` listed for upgrade ordering.

## 0.3.0 — 2026-12-23

**Stable release · `versionCode` 1003**

The first stable release. It redesigns RootFS setup and the app launcher, adds
two complete design styles, expands the interface to eleven languages, and
introduces guided onboarding and workspace access profiles.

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
  tested and supported runtime architecture.
- No Room migration is required for this release; existing databases remain
  compatible.

### Known limitations and 0.3.x follow-up

- **App-death recovery**: the ownership-journal contract is dormant and has no
  production caller; process-death recovery is not implemented. A background
  `InstallCoordinator` race remains open.
- **Native library alignment**: `libtermux.so` is still 4 KB-aligned rather
  than 16 KB-aligned; the rebuild script was updated but the binary was not
  rebuilt in this release.
- **Download verification**: some Arch catalog entries and upstream RootFS
  mirrors do not yet have app-side digest verification; the install policy
  reports these as findings.
- **Pacman provisioning**: some provisioning flows still run `pacman -Sy`
  before installing a package, which can produce a partial upgrade; a full
  upgrade flow is deferred.
- **SSH and clipboard**: SSH networking/LAN exposure remains disclosed and
  unhardened by default; clipboard bridging defaults are unchanged and only the
  URL bridge gained a rate limit.
- **CI supply chain**: GitHub Actions are not commit-SHA pinned, and the release
  workflow does not produce an SBOM or verify a signed artifact beyond signing
  and checksum creation.
- **Localization**: Arabic, German, French, Spanish, Portuguese and Japanese are
  machine-assisted drafts without native-speaker review; Arabic device RTL
  checks and long-string fit reviews remain pending.
- **Shared storage**: SAF grant records exist but guest sync mirrors are not
  implemented.
- **Architecture scope**: only `arm64-v8a` is tested and supported at runtime;
  `armeabi-v7a` packaging is present but unverified on hardware, and x86_64
  devices and emulators remain unsupported.
- **Desktop performance validation and deferred optimizations**: smooth mode,
  RGB565, background pause/resume, the first-run XFCE compositor guard, the
  lightweight APT preset flow and the serialized VNC writer are
  source/JVM-verified only; live XFCE, `apt` and VNC validation on a device is
  still pending, and no new desktop device measurements (`VncRenderStats`,
  startup/frame timings) were recorded. Removing `PROOT_NO_SECCOMP=1` for
  privileged launches, Baseline Profiles (blocked by dependency-verification
  metadata and the offline module cache), GPU VirGL (required native
  `virgl_test_server`, `libvirglrenderer` and `libepoxy` libraries are not
  bundled), `-rfbunixpath`, and VNC input coalescing are deferred to 0.3.x.
- **Device acceptance**: verification covers one arm64 Android 17 device
  (API 37) plus JVM/CI tests; Android 9–16, `armeabi-v7a`, and a full
  desktop/SSH teardown matrix remain untested on hardware.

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
