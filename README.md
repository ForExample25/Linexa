<p align="center">
  <a href="https://forexample25.github.io/Linexa/">
    <img src="docs/hero.webp" alt="Linexa — Linux workspaces on Android. Stable release 0.3.0, with Workspaces, Terminal and Desktop over VNC screens and highlights: no root required, real PTY terminal, 11 languages and local-first." width="100%">
  </a>
</p>

<h1 align="center"><img src="docs/icon.png" alt="Linexa icon" width="32" height="32"> Linexa</h1>

<p align="center">
  <strong>Linux workspaces on Android. No root required.</strong><br>
  <em>Install a Linux root filesystem, run a real terminal, manage files, packages and catalog apps, and open a graphical desktop — without root, an account, or a cloud service.</em>
</p>

<p align="center">
  <a href="https://github.com/ForExample25/Linexa/releases/tag/v0.3.0"><img src="https://img.shields.io/badge/release-0.3.0-2AD178?style=flat-square" alt="Release 0.3.0"></a>
  <img src="https://img.shields.io/badge/Android-9%2B-3DDC84?style=flat-square&logo=android&logoColor=white" alt="Android 9 or newer">
  <img src="https://img.shields.io/badge/Kotlin-2.2.21-7F52FF?style=flat-square&logo=kotlin&logoColor=white" alt="Kotlin 2.2.21">
  <a href="./LICENSE"><img src="https://img.shields.io/badge/license-GPL--3.0--only-blue?style=flat-square" alt="GPL-3.0-only"></a>
</p>

<p align="center">
  <a href="#english">English</a> ·
  <a href="#فارسی">فارسی</a> ·
  <a href="https://forexample25.github.io/Linexa/">Website</a> ·
  <a href="https://github.com/ForExample25/Linexa/releases/tag/v0.3.0">Download</a> ·
  <a href="./docs/README.md">Documentation</a>
</p>

---

## English

Linexa brings Linux environments to Android. It creates isolated Linux
workspaces on top of PRoot, so you can install a root filesystem, open a real
terminal, manage files and packages, run catalog applications, and connect to a
graphical desktop without root access or a separate Linux device.

### What's new in 0.3.0

- **Redesigned RootFS setup** — a remote distribution catalog with a 24-hour
  refresh, guided and manual install paths, multi-release entries, clearer
  download progress, and a fail-closed installability check.
- **Expanded app details** — catalog applications now show metadata,
  prerequisites, install/update progress, logs, version verification (including
  checks for self-updating tools), pending-operation recovery, and a security
  warning for AI-agent entries. App tiles have a compact long-press menu:
  Pin/Unpin for uninstalled apps, plus Uninstall for installed apps.
- **Two design styles** — Prompt Native (the new default: monospace,
  rectangular geometry, dashed hairlines, command-bar navigation) and Haven
  Evolved (the previous rounded Haven look), switchable independently from
  light/dark mode and accent color.
- **Eleven interface languages** — English, Persian, Simplified Chinese, Hindi,
  Russian, Arabic, German, French, Spanish, Portuguese and Japanese, with a
  per-app language selector. Persian and Arabic use right-to-left layouts;
  terminal, code, paths and remote desktops stay left-to-right.
- **Guided first-run introduction** — an onboarding flow that offers guided
  setup or manual RootFS import, shown on first launch and skippable.
- **Workspace access profiles and Permissions & Integrations** — choose
  Restricted, Recommended, or Extended defaults when installing a workspace,
  then review per-workspace toggles for shared storage, clipboard, audio
  output, notifications, URL opening and host system information. Profiles set
  defaults, explicit toggles override them, and profiles do not restrict
  networking.
- **Safer guest integration** — a validated `open-url` bridge (http/https only,
  bounded queue, per-workspace rate limit), per-app launch profiles with
  encrypted environment values, and a catalog install-command policy.
- **Reliability and background-work improvements** — more dependable update
  verification before install, reduced background persistence and polling work,
  Alpine package-detection fixes, and hardened workspace teardown and archive
  validation.
- **Desktop smooth mode and VNC improvements** — scale the VNC desktop
  uniformly to 100%, 75% or 67% (preserving aspect ratio and DPI) and
  optionally use 16-bit RGB565 frames; input writes are serialized, frames
  stream directly to the surface, Raw buffers are reused, update requests
  pause while the app is backgrounded, first-run XFCE starts disable
  compositing only when unset, and APT desktop presets install a lighter
  explicit package set. All defaults remain unchanged.
- **Root-first terminal** — every new terminal, restored session, shortcut,
  and app launch now starts as guest root inside PRoot (`proot -0`,
  `HOME=/root`, cwd `/root`) with no manual Root Shell step. The preserved
  `linexa` account stays available through the explicit **Normal user shell**
  action in Recent Sessions.
- **Microphone bridge (opt-in)** — a per-workspace `mic` feature with an
  explicit Android `RECORD_AUDIO` permission flow captures on demand through a
  guest FIFO only while a guest program is reading it, and records nothing on
  the host.
- **GPU capability bridge (gated)** — a per-workspace `gpu` feature is wired
  through capability policy and reports `UNAVAILABLE` while VirGL host
  binaries are not bundled, leaving guests on software rendering.
- **Toolchain and 16 KiB native alignment** — Gradle 8.14.9, AGP 8.13.2,
  Kotlin 2.2.21, compileSdk/targetSdk 36, build-tools 36.0.0 and NDK
  28.2.13676358; all bundled arm64 ELF segments and `libtermux.so` are built
  with 16 KiB alignment, and release checks use `zipalign -P 16`.

### Features

| 🐧 **Linux workspaces** | 📦 **RootFS installer** | 💻 **Real terminal** |
|:---|:---|:---|
| Create multiple isolated Linux workspaces and switch between them. Each workspace keeps its own root filesystem, sessions, and settings. | Install from a local `.tar.gz`, `.tar.xz`, or `.tar.zst` archive, or download Alpine, Ubuntu, Arch Linux ARM, Debian, or Fedora from the RootFS catalog. | A persistent PTY terminal with ANSI/cursor rendering, scrollback, selection, copy/paste, pinch-to-zoom, tabs, a window overview, and an extra-keys row. |

| 🖥️ **Desktop access** | 📦 **Package manager** | 📁 **File manager** |
|:---|:---|:---|
| Open a graphical desktop through the built-in VNC client or a WebView pointed at a guest web server. VNC mode needs an `Xvnc` binary in the guest; Debian and Ubuntu have a guided installer. | Search, install, update, and remove packages through apt, pacman, apk, dnf, or zypper, with a per-workspace operation queue. | Browse, copy, rename, delete, import, and edit files, with syntax highlighting and a Storage Access Framework provider. |

| 🚀 **App launcher** | 🎨 **Design styles** | 🌍 **Languages** |
|:---|:---|:---|
| Install and launch catalog applications from the workspace. Inspect app metadata, prerequisites, logs, and run settings; verify installed versions; and recover pending operations. | Prompt Native or Haven Evolved, combined freely with dark/light mode and four accent palettes. | Eleven languages, including right-to-left Persian and Arabic, with a per-app language selector and platform per-app language support on Android 13+. |

| 🔐 **Access profiles** | 🌐 **Workspace networking** | 🔒 **Local-first and transparent** |
|:---|:---|:---|
| Choose a Restricted, Recommended, or Extended default layer at install and manage Permissions & Integrations from the Features tab. Profiles do not restrict networking. | Configure per-workspace DNS, `/etc/hosts`, package mirrors, and a RootFS download mirror. Checksums still come from the official source. | Workspace metadata lives in Room on your device. No account, no cloud dependency, and no root. Bundled third-party programs stay under their own licenses in **Settings → About**. |

| 🧭 **Sessions and tasks** | 🔄 **In-app updates** | 🛡️ **Verified APKs** |
|:---|:---|:---|
| Manage multiple terminal sessions per workspace, keep long-running work in the background, and inspect or stop workspace processes with the task manager. | Check GitHub releases from Global Settings, read the notes, and install an update without leaving the app. Checks and downloads are user-initiated; no background update checks are performed. | Every downloaded update must publish a file size and SHA-256; Linexa also verifies package, signing certificate, version, size, and hash before Android's installer sees it. |

### Android integration and system bridges

Access profiles are chosen when a workspace is installed. Explicit workspace
toggles override profile defaults, Android permissions are app-wide and can
only subtract access, and profiles are not a jail or a kernel sandbox.
Profiles do not restrict networking: every workspace shares the host network
stack. A profile-switching UI for existing workspaces is not implemented yet.

| Integration | What works in 0.3.0 | Default |
|:---|:---|:---|
| **Notifications** | Guest `notify-send` posts real Android notifications. On Android 13+, notification permission is requested only from the explicit allow action. | On in Recommended and Extended |
| **Clipboard and audio output** | File-based bridges inside the workspace rootfs connect the guest clipboard and ALSA/PulseAudio playback to Android's clipboard and `AudioTrack`. | On in Recommended and Extended |
| **Open URL** | Guest `xdg-open` requests are validated host-side: HTTP/HTTPS only, bounded records and URLs, one-shot nonces, per-workspace rate limit, opened by the default browser. | On in Recommended and Extended |
| **Shared storage** | The app-owned folder is mounted at `/mnt/shared`. SAF folder grant records exist, but guest mirroring and sync are not implemented. | On in Recommended and Extended |
| **Host system info** | Device & System Information reads Android host facts. Guests receive selected facts through `LINEXA_HOST_*` variables, read-only `/proc` overlays, `/run/linexa/hostinfo.conf` and the read-only `linexa-hostinfo` helper. | Minimal facts by default; extra keys opt-in |
| **Microphone** | Off in every profile. Enabling requests Android's `RECORD_AUDIO` grant; capture runs only while a guest program reads the FIFO, and nothing is stored on the host. | Opt-in, off by default |
| **SSH and desktop** | Workspace services. VNC mode needs an X server and `Xvnc` in the guest; WebView mode is pinned to a guest-supplied loopback origin. | SSH off by default; desktop depends on the guest |
| **GPU acceleration** | The gated GPU capability exists but reports `UNAVAILABLE` because VirGL host binaries are not bundled. Guests use Mesa software rendering. | Off; no acceleration |
| **Bluetooth, location, camera, USB** | No capability bridge, working switch or permission request is available. | Not implemented |

See [`docs/features/SECURITY_AND_PERMISSIONS.md`](./docs/features/SECURITY_AND_PERMISSIONS.md),
[`docs/features/HOST_SYSTEM_INFO.md`](./docs/features/HOST_SYSTEM_INFO.md), and
[`docs/features/AUDIO_AND_MICROPHONE.md`](./docs/features/AUDIO_AND_MICROPHONE.md)
for details.

### Screenshots

Real captures from Linexa on Android, shown unmodified.

<table width="100%">
  <tr>
    <td width="25%" align="center" valign="top">
      <a href="docs/screenshots/workspaces.webp"><img src="docs/screenshots/workspaces.webp" width="100%" alt="Linexa Workspaces screen listing Alpine and Debian workspaces with Ready status"></a><br>
      <sub><b>Workspaces</b><br>Installed environments with type, size and status at a glance.</sub>
    </td>
    <td width="25%" align="center" valign="top">
      <a href="docs/screenshots/rootfs-catalog.webp"><img src="docs/screenshots/rootfs-catalog.webp" width="100%" alt="Linexa RootFS catalog showing Debian releases, Alpine Linux, Ubuntu and Arch Linux ARM"></a><br>
      <sub><b>RootFS catalog</b><br>Pick a distribution, release and architecture before installing.</sub>
    </td>
    <td width="25%" align="center" valign="top">
      <a href="docs/screenshots/access-profiles.webp"><img src="docs/screenshots/access-profiles.webp" width="100%" alt="Linexa install review screen with access profiles and Permissions and Integrations status"></a><br>
      <sub><b>Access profiles</b><br>Set integration defaults and review permissions before install.</sub>
    </td>
    <td width="25%" align="center" valign="top">
      <a href="docs/screenshots/workspace-apps.webp"><img src="docs/screenshots/workspace-apps.webp" width="100%" alt="Linexa workspace apps tab showing LibreOffice, GIMP, Krita, Visual Studio Code, VLC and other catalog apps"></a><br>
      <sub><b>Workspace apps</b><br>Browse, install and manage catalog applications per workspace.</sub>
    </td>
  </tr>
  <tr>
    <td width="25%" align="center" valign="top">
      <a href="docs/screenshots/terminal.webp"><img src="docs/screenshots/terminal.webp" width="100%" alt="Linexa terminal running fastfetch in a Debian 13 workspace as guest root with extra keys at the bottom"></a><br>
      <sub><b>Terminal</b><br>Guest-root shell with a real PTY, tabs and extra keys.</sub>
    </td>
    <td width="25%" align="center" valign="top">
      <a href="docs/screenshots/package-manager.webp"><img src="docs/screenshots/package-manager.webp" width="100%" alt="Linexa Package Manager showing installed apt packages with delete and upgrade controls"></a><br>
      <sub><b>Package manager</b><br>Installed packages, updates and removals across supported package managers.</sub>
    </td>
    <td width="25%" align="center" valign="top">
      <a href="docs/screenshots/files.webp"><img src="docs/screenshots/files.webp" width="100%" alt="Linexa Files screen showing Linux filesystem, Android storage and folder shortcuts"></a><br>
      <sub><b>Files</b><br>Browse the Linux filesystem, shortcuts and Android storage.</sub>
    </td>
    <td width="25%" align="center" valign="top">
      <a href="docs/screenshots/settings.webp"><img src="docs/screenshots/settings.webp" width="100%" alt="Linexa Settings screen showing theme, accent color and design style controls"></a><br>
      <sub><b>Settings</b><br>Theme, accent color, design style and language.</sub>
    </td>
  </tr>
</table>

<p align="center">
  <a href="docs/screenshots/desktop-vnc.webp"><img src="docs/screenshots/desktop-vnc.webp" width="100%" alt="Linexa embedded VNC viewer showing an XFCE desktop with a terminal window"></a><br>
  <sub><b>Desktop over VNC</b><br>A live XFCE session viewed through Linexa's built-in VNC client. Guest desktop support and device validation are partial — see <a href="#known-limitations">Known limitations</a>.</sub>
</p>

### Installation and upgrade

1. Download the signed `app-release.apk` from the
   [v0.3.0 release](https://github.com/ForExample25/Linexa/releases/tag/v0.3.0).
   The release page also publishes `SHA256SUMS` and the signing certificate
   fingerprint.
2. Allow installation from your browser or file manager when Android asks.
3. Open the APK and install it.
4. Launch Linexa. On a fresh install the introduction offers guided setup or
   manual RootFS import; afterwards choose **Add a Workspace**.

**Requirements:** Android 9 (API 28) or newer. The universal APK packages
native binaries for `arm64-v8a` and `armeabi-v7a`; `arm64-v8a` is the tested and
supported runtime architecture. `armeabi-v7a` binaries are included but remain
unverified on hardware. x86_64 devices and emulators are not supported because
no x86_64 PRoot binary is bundled. All bundled arm64 ELF segments and
`libtermux.so` are 16 KiB-page aligned. Plan for about 16 MB for the APK plus
several gigabytes for workspaces, depending on the distribution.

This build is signed with the same project key as earlier beta releases, so
existing beta installations upgrade in place; its `versionCode` (`1003`) is
greater than `0.2.0`'s (`1002`) and keeps existing workspaces. Back up important
workspace data before major upgrades. Settings, workspaces, and the new
design-style preference survive the upgrade; an existing installation is shown
the introduction once because it has not recorded that it was viewed.

Linexa does not require root. PRoot provides a user-space guest environment;
the Android app itself runs with ordinary app permissions.

### Verify the download

The v0.3.0 release publishes `app-release.apk` and `SHA256SUMS`. It is the only
release currently available for download; older releases and AAB bundles have
been removed. The signed APK is 15,834,811 bytes (15.1 MiB).

```text
APK SHA-256:                 682d71c4061d1fbc3b02264e8970b8711e29477c7339d7de2dd9004fe3351637
Certificate SHA-256 digest:  AA:AB:44:EC:CF:4D:B1:5C:88:16:BD:34:F6:08:64:D7:70:54:32:BF:4F:60:5D:52:0C:00:D5:73:EE:63:C5:20
```

```bash
sha256sum app-release.apk
apksigner verify --print-certs app-release.apk
```

`apksigner` prints the same certificate digest in lowercase without colons.
Never install a build with a different signing certificate over this one.
Future updates must use the same project key.

Linexa's in-app updater checks GitHub Releases from Global Settings only when
you ask it to. It validates package name, signing certificate, version, size
and SHA-256 before handing an update to Android's installer; every downloaded
update must publish a file size and SHA-256. Checks and downloads are
user-initiated, and no background update checks are performed.

### Known limitations

- **PRoot is not a sandbox.** Guest processes run as the Android app UID and
  are separated by path translation, not kernel namespaces or cgroups.
- **No app-death recovery yet.** A fresh app process inventories unresolved
  runtime state and isolates marked workspaces, but it does not signal or
  reattach to surviving guest processes. Durable ownership recovery is
  deferred.
- **Architecture scope.** Only `arm64-v8a` is tested; `armeabi-v7a` packaging is
  present but unverified. No x86_64 runtime exists.
- **16 KiB coverage.** All bundled arm64 ELF segments and `libtermux.so` are
  built with `p_align >= 0x4000` and release checks use `zipalign -P 16`, but no
  physical 16 KiB-page device was available for runtime validation.
- **Desktop support varies by guest.** VNC requires an X server and `Xvnc` in
  the guest; loopback-only binding and post-start verification depend on the
  installed Xvnc version and guest networking tools. Many minimal guests lack
  `ss`/`netstat`, so bind proof reports `Unverified` (fail-closed).
- **Desktop validation is partial.** On the Android 17 test device, Ubuntu +
  XFCE auth-gate, start, VNC connect/decode, clipboard (completed on
  2026-12-25), keyboard input, reconnect, resume, a second cycle and cleanup
  were exercised, but visible desktop painting was not robustly demonstrated
  (the 2026-12-25 frame stayed uniformly black; the 2026-12-26 frame had one
  non-black sample out of 20,035 with `painted_initially=false`), Ubuntu `xev`
  pointer press did not register on 2026-12-25, and bind proof stayed
  `Unverified`. The 2026-12-26 run lost foreground focus after clipboard
  reconcile and did not complete the remaining clipboard/input/reconnect/resume
  steps before timeout; `desktop-stop` still passed cleanly. Device frame-rate
  measurements were not recorded. Smooth scaling, RGB565, background pause,
  the first-run XFCE compositor guard, lightweight APT presets and the
  serialized VNC writer are covered by source/JVM tests. Removing
  `PROOT_NO_SECCOMP=1`, Baseline Profiles, VirGL (required native libraries are
  not bundled) and `-rfbunixpath` are deferred to 0.3.x.
- **GPU acceleration, audio playback and microphone.** VirGL acceleration is
  not bundled (the optional `gpu` bridge reports `UNAVAILABLE` and real GPU
  acceleration was not tested on device). Microphone capture is opt-in per
  workspace, requires the Android `RECORD_AUDIO` grant, and records only while
  a guest program reads the capture FIFO; on device, permission denial and
  granted capture passed, and the debug audio harness confirmed the playback
  sink, ALSA routing and guest FIFO write. Audible sound from the device
  speaker was not acoustically verified, and the real Android permission
  dialog, PulseAudio routing and other Android versions were not tested.
- **Download verification gaps.** Some catalog entries still download without a
  pinned digest, and RootFS downloads from some upstream mirrors rely on the
  upstream transport/checksum source rather than an app-side pinned digest.
  The catalog install policy reports these findings.
- **Translation review.** Arabic, German, French, Spanish, Portuguese and
  Japanese are machine-assisted drafts reviewed for terminology and format, not
  yet by native speakers. Persian, Chinese, Hindi and Russian had earlier
  translation review; a full native editorial and device-fit pass is still
  pending.
- **Shared-storage sync is not implemented.** SAF folder grant records exist,
  but guests do not yet receive a synchronized mirror of a selected folder.
- **No profile-switching UI yet.** Access profiles are chosen at install and
  only set integration defaults; existing workspaces use `Legacy`, and there is
  not yet a UI to change profiles. Profiles do not restrict networking and are
  not a kernel security boundary.
- **Device coverage is incomplete.** Release verification covers one arm64
  Android 17 device (API 37, 4 KiB pages) plus JVM/CI tests; Android 9–16,
  32-bit `armeabi-v7a` hardware, real 16 KiB-page hardware, and a full
  desktop/SSH teardown matrix still need device acceptance. Ten of thirteen WPL
  lifecycle scenarios passed; the long-idle scenarios were contaminated by
  device UI touches and OS background freezing and are recorded as blocked, not
  passes. Two UI smoke tests (navigation and settings) fail on API 37 inside
  `espresso-core 3.6.1` (`InputManager.getInstance` reflection), a
  test-framework incompatibility rather than an app crash. The production
  release APK was verified statically and was not installed over the existing
  production package.

See [`docs/engineering/TROUBLESHOOTING.md`](./docs/engineering/TROUBLESHOOTING.md),
[`docs/engineering/DEVICE_COMPATIBILITY.md`](./docs/engineering/DEVICE_COMPATIBILITY.md),
and [`docs/features/SECURITY_AND_PERMISSIONS.md`](./docs/features/SECURITY_AND_PERMISSIONS.md)
for details and follow-up work.

### Build from source

The Gradle wrapper is committed. You need JDK 17, Android SDK platform 36,
build-tools 36.0.0, and NDK 28.2.13676358. Offline hosts can add `--offline` to
the Gradle commands.

```bash
printf 'sdk.dir=%s\n' "$ANDROID_HOME" > local.properties
./gradlew :app:testDebugUnitTest :terminal-emulator:testDebugUnitTest
./gradlew :app:assembleDebug
./gradlew :app:lintDebug
./gradlew :app:assembleRelease   # requires signing properties in local.properties
```

Release builds read `signing.storeFile`, `signing.storePassword`,
`signing.keyAlias`, and `signing.keyPassword` from `local.properties`. The task
fails when signing material is missing; it never silently emits an unsigned
release APK. See [`docs/engineering/BUILD_AND_DEVELOPMENT.md`](./docs/engineering/BUILD_AND_DEVELOPMENT.md)
for the full toolchain notes and [`docs/engineering/TESTING_STRATEGY.md`](./docs/engineering/TESTING_STRATEGY.md)
for test layers.

### License

Copyright (C) 2026 ForExample25

Linexa is free software: you can redistribute it and/or modify it under the
terms of the **GNU General Public License, version 3 only**
(`GPL-3.0-only`). The full license text is in [`LICENSE`](./LICENSE), a
verbatim copy of <https://www.gnu.org/licenses/gpl-3.0.txt>.

This program is distributed in the hope that it will be useful, but WITHOUT
ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS
FOR A PARTICULAR PURPOSE. See the GNU General Public License for more details.

**Why GPL-3.0-only.** The license was compelled by the code Linexa was built
from when the choice was made: the terminal emulator Linexa linked against
([`terminal-lib`](https://github.com/tiny-computer/terminal-lib)) was
`GPL-3.0-only`, which made a GPLv3-compatible license binding rather than
optional. On **2026-08-29 that dependency was removed** — the terminal stack is
now the vendored **Apache-2.0 Termux terminal modules**
(`terminal-emulator` and `terminal-view` from termux/termux-app, see
[`terminal-emulator/PROVENANCE.md`](./terminal-emulator/PROVENANCE.md)) — but
Linexa remains copyleft: the grant was already published, and the still-bundled
runtime includes copyleft components (PRoot `GPL-2.0-or-later`, BusyBox
`GPL-2.0-only`, GNU tar `GPL-3.0-or-later`), so a combined distribution is
**effectively** GPLv3 regardless. Relicensing a work back out of the GPL is not
something its own history can undo.

Linexa's `GPL-3.0-only` covers Linexa's own source, not the vendored programs.
Each third-party component remains under its **own** license. The complete
inventory — versions, copyright notices, license texts, and the written offer
for corresponding source — is in
[`THIRD_PARTY_NOTICES.md`](./THIRD_PARTY_NOTICES.md). The same information is
available in the app under **Settings → About → Open source licenses**, where
every bundled program is listed with its license and a source link.

Copies published before 2026-11-14 were offered under `GPL-3.0-or-later`; that
grant remains available for those copies. This release and all later releases
state `GPL-3.0-only` for Linexa's own source.

### Documentation and links

- [GitHub repository](https://github.com/ForExample25/Linexa)
- [Project website](https://forexample25.github.io/Linexa/)
- [Releases](https://github.com/ForExample25/Linexa/releases)
- [Release changelog](./CHANGELOG.md)
- [Issue tracker](https://github.com/ForExample25/Linexa/issues)
- [Documentation index](./docs/README.md)
- [System architecture](./docs/architecture/SYSTEM_ARCHITECTURE.md)
- [Third-party notices](./THIRD_PARTY_NOTICES.md)
- [Native binary manifest](./app/src/main/jniLibs/BINARY-MANIFEST.md)
- [PRoot build notes](./third_party/proot/BUILD-NOTES.md)

### Security and contributing

No signing credentials, keystores, or API keys are committed.
`local.properties` and `keystore/` are gitignored and must stay that way. To
report a vulnerability, open a private security advisory on GitHub; do not put
secrets or personal data in a public issue.

Before opening a change, run
`./gradlew :app:testDebugUnitTest :terminal-emulator:testDebugUnitTest` and
`./gradlew :app:lintDebug`. If you add or remove a native binary or dependency,
update `AttributionCatalog.kt`, `THIRD_PARTY_NOTICES.md`, and
`app/src/main/jniLibs/BINARY-MANIFEST.md`. Room schema changes must follow
[`docs/ROOM_MIGRATIONS.md`](./docs/ROOM_MIGRATIONS.md) and include the exported
schema JSON.

---

## فارسی

<p dir="rtl" align="right">
Linexa محیط‌های لینوکس را به اندروید می‌آورد. این برنامه با استفاده از PRoot محیط‌های کاری لینوکس را به‌صورت ایزوله روی دستگاه شما ایجاد می‌کند؛ بنابراین می‌توانید بدون دسترسی روت یا نیاز به یک دستگاه لینوکس جداگانه، یک سیستم‌فایل ریشه نصب کنید، ترمینال واقعی باز کنید، فایل‌ها، بسته‌ها و برنامه‌های فهرست را مدیریت و اجرا کنید و به یک میزکار گرافیکی متصل شوید.
</p>

### چه چیزی در ۰.۳.۰ تازه است

<div dir="rtl" align="right">

- **راه‌اندازی بازطراحی‌شده RootFS** — فهرست توزیع‌های راه‌دور با بازتازه‌سازی ۲۴ساعته، مسیرهای نصب راهنما و دستی، پشتیبانی از چند انتشار برای یک خانواده، نمایش روشن‌تر پیشرفت دانلود و بررسی سخت‌گیرانه قابلیت نصب.
- **جزئیات کامل‌تر برنامه‌ها** — فراداده، پیش‌نیازها، پیشرفت نصب/به‌روزرسانی، گزارش‌ها، بررسی نسخه نصب‌شده (از جمله ابزارهای خودبه‌روزرسان)، بازیابی عملیات معلق و هشدار امنیتی برای عامل‌های هوش مصنوعی. منوی فشردهٔ فشار طولانی برنامه‌ها برای برنامه‌های نصب‌شده سنجاق/جداکردن و حذف و برای برنامه‌های نصب‌نشده فقط سنجاق/جداکردن را نشان می‌دهد.
- **دو سبک طراحی** — Prompt Native (پیش‌فرض جدید: تک‌فاصله، گوشه‌های مستطیلی، خط‌چین‌ها و ناوبری نوار فرمان) و Haven Evolved (ظاهر گرد پیشین)، قابل تغییر مستقل از حالت روشن/تاریک و رنگ تأکید.
- **یازده زبان رابط** — انگلیسی، فارسی، چینی ساده‌شده، هندی، روسی، عربی، آلمانی، فرانسوی، اسپانیایی، پرتغالی و ژاپنی، با انتخاب زبان مستقل برای برنامه. فارسی و عربی راست‌به‌چپ هستند؛ ترمینال، کد، مسیرها و میزکارهای راه‌دور چپ‌به‌راست می‌مانند.
- **معرفی راهنمای نخستین اجرا** — جریان آشنایی که راه‌اندازی راهنما یا ورود دستی RootFS را پیشنهاد می‌دهد و در اجرای اول نمایش داده می‌شود و قابل ردشدن است.
- **نمایه‌های دسترسی فضای کاری و مجوزها و یکپارچه‌سازی‌ها** — هنگام نصب فضا، نمایهٔ پیش‌فرض محدود، پیشنهادی یا گسترده را انتخاب کنید و سپس کلیدهای هر فضا را برای حافظه مشترک، کلیپ‌بورد، خروجی صدا، اعلان‌ها، بازکردن نشانی و اطلاعات سیستم میزبان بررسی کنید. نمایه‌ها فقط لایهٔ پیش‌فرض‌اند، کلیدهای صریح بر آن‌ها اولویت دارند و شبکه را محدود نمی‌کنند.
- **یکپارچه‌سازی امن‌تر مهمان** — پل بررسی‌شده `open-url` (فقط http/https، صف محدود و محدودیت نرخ برای هر فضای کاری)، نمایه‌های اجرای هر برنامه با مقدارهای محیطی رمزگذاری‌شده و سیاست فرمان‌های نصب فهرست.
- **بهبود پایداری و کار پس‌زمینه** — بررسی مطمئن‌تر به‌روزرسانی پیش از نصب، کاهش نوشتن و نمونه‌برداری پس‌زمینه، اصلاح تشخیص بسته‌های Alpine و سخت‌گیری بیشتر در پایان‌دادن فضای کاری و اعتبارسنجی آرشیو.
- **حالت روان میزکار و بهبودهای VNC** — مقیاس یکنواخت میزکار VNC روی ۱۰۰٪، ۷۵٪ یا ۶۷٪ (با حفظ نسبت ابعاد و DPI) و امکان استفاده از فریم‌های ۱۶بیتی RGB565؛ نوشتن ورودی‌ها سریال‌شده، ارسال مستقیم فریم‌ها به سطح، بازاستفاده از بافرهای Raw، توقف درخواست‌های به‌روزرسانی در پس‌زمینه بدون قطع اتصال، غیرفعال‌سازی ترکیب‌گر XFCE فقط در اجرای اول در صورت نبود تنظیم کاربر و نصب سبک‌تر پیش‌تنظیم‌های APT با فهرست صریح بسته‌ها. پیش‌فرض‌ها تغییری نکرده‌اند.
- **ترمینال با هویت ریشه پیش‌فرض** — هر ترمینال تازه، نشست بازیابی‌شده، میان‌بر و اجرای برنامه اکنون به‌صورت کاربر ریشه مهمان در PRoot (`proot -0`، `HOME=/root`، پوشه جاری `/root`) آغاز می‌شود و به گام دستی Root Shell نیاز ندارد. حساب حفظ‌شده `linexa` از مسیر صریح **Normal user shell** در نشست‌های اخیر در دسترس می‌ماند.
- **پل میکروفون (اختیاری)** — قابلیت `mic` برای هر فضای کاری با جریان مجوز صریح `RECORD_AUDIO`؛ ضبط فقط بر اساس تقاضا و تا زمانی که برنامه مهمان در حال خواندن FIFO باشد انجام می‌شود و چیزی روی میزبان ذخیره نمی‌شود.
- **پل قابلیت GPU (کنترل‌شده)** — قابلیت `gpu` برای هر فضای کاری از سیاست قابلیت‌ها عبور می‌کند و تا زمانی که کتابخانه‌های میزبان VirGL همراه نشده‌اند `UNAVAILABLE` گزارش می‌دهد؛ مهمان‌ها با رندر نرم‌افزاری کار می‌کنند.
- **ابزار ساخت و هم‌ترازی ۱۶ کیلوبایتی بومی** — Gradle 8.14.9، AGP 8.13.2، Kotlin 2.2.21، compileSdk/targetSdk 36، build-tools 36.0.0 و NDK 28.2.13676358؛ همه بخش‌های ELF بومی arm64 و `libtermux.so` با هم‌ترازی ۱۶ کیلوبایت ساخته شده‌اند و بررسی انتشار از `zipalign -P 16` استفاده می‌کند.

</div>

### ویژگی‌ها

| 🐧 **فضاهای کاری لینوکس** | 📦 **نصب‌کننده RootFS** | 💻 **ترمینال واقعی** |
|:---|:---|:---|
| چند فضای کاری لینوکس ایزوله بسازید و بین آن‌ها جابه‌جا شوید. هر فضا سیستم‌فایل ریشه، نشست‌ها و تنظیمات مستقل خود را دارد. | از آرشیو محلی `.tar.gz`، `.tar.xz` یا `.tar.zst` نصب کنید، یا Alpine، Ubuntu، Arch Linux ARM، Debian یا Fedora را از فهرست RootFS دانلود کنید. | ترمینال PTY پایدار با رندر ANSI و مکان‌نما، اسکرول‌بک، انتخاب متن، کپی/چسباندن، بزرگ‌نمایی با دو انگشت، زبانه‌ها، نمای کلی پنجره‌ها و ردیف کلیدهای اضافی. |

| 🖥️ **دسترسی به میزکار** | 📦 **مدیر بسته** | 📁 **مدیر فایل** |
|:---|:---|:---|
| میزکار گرافیکی را از طریق کلاینت VNC داخلی یا WebView متصل به سرور وب مهمان باز کنید. حالت VNC به فایل اجرایی `Xvnc` در مهمان نیاز دارد؛ Debian و Ubuntu نصب‌کننده راهنما دارند. | بسته‌ها را با apt، pacman، apk، dnf یا zypper جست‌وجو، نصب، به‌روزرسانی و حذف کنید؛ هر فضا صف عملیات مستقل دارد. | فایل‌ها را مرور، کپی، تغییر نام، حذف، وارد و ویرایش کنید؛ با برجسته‌سازی نحو و ارائه‌دهنده Storage Access Framework. |

| 🚀 **اجراکننده برنامه‌ها** | 🎨 **سبک‌های طراحی** | 🌍 **زبان‌ها** |
|:---|:---|:---|
| برنامه‌های فهرست را در فضای کاری نصب و اجرا کنید. فراداده، پیش‌نیازها، گزارش‌ها و تنظیمات اجرا را ببینید؛ نسخه نصب‌شده را بررسی کنید و عملیات معلق را بازیابی کنید. منوی فشردهٔ فشار طولانی برای برنامه‌های نصب‌شده سنجاق/جداکردن و حذف و برای برنامه‌های نصب‌نشده فقط سنجاق/جداکردن را نشان می‌دهد. | Prompt Native یا Haven Evolved، همراه با حالت تاریک/روشن و چهار رنگ تأکید. | یازده زبان از جمله فارسی و عربی راست‌به‌چپ، با انتخاب زبان مستقل برای برنامه و پشتیبانی زبان برنامه در اندروید ۱۳+. |

| 🔐 **نمایه‌های دسترسی** | 🌐 **شبکه فضای کاری** | 🔒 **محلی و شفاف** |
|:---|:---|:---|
| هنگام نصب، لایهٔ پیش‌فرض محدود، پیشنهادی یا گسترده را انتخاب کنید و مجوزها و یکپارچه‌سازی‌ها را از زبانه امکانات مدیریت کنید. نمایه‌ها شبکه را محدود نمی‌کنند. | DNS، فایل `/etc/hosts`، آینه‌های بسته و آینه دانلود RootFS را برای هر فضا تنظیم کنید. checksum همچنان از منبع رسمی گرفته می‌شود. | فراداده فضاها در Room روی دستگاه شما ذخیره می‌شود. بدون حساب کاربری، بدون وابستگی ابری و بدون روت. برنامه‌های شخص ثالث تحت پروانه‌های خودشان در **Settings → About** فهرست شده‌اند. |

| 🧭 **نشست‌ها و فرایندها** | 🔄 **به‌روزرسانی درون‌برنامه‌ای** | 🛡️ **APK تأییدشده** |
|:---|:---|:---|
| چند نشست ترمینال برای هر فضا مدیریت کنید، کارهای طولانی را در پس‌زمینه نگه دارید و فرایندهای فضا را با مدیر وظایف بررسی یا متوقف کنید. | انتشارهای GitHub را از تنظیمات کلی بررسی کنید، یادداشت‌ها را بخوانید و بدون خروج از برنامه به‌روزرسانی را نصب کنید. بررسی و دانلود به‌درخواست شماست و بررسی پس‌زمینه انجام نمی‌شود. | هر به‌روزرسانی دانلودشده باید حجم و SHA-256 منتشرشده داشته باشد؛ Linexa بسته، گواهی امضا، نسخه، حجم و هش را پیش از رسیدن به نصب‌کننده اندروید بررسی می‌کند. |

### یکپارچگی اندروید و پل‌های سیستمی

نمایه‌های دسترسی هنگام نصب فضای کاری انتخاب می‌شوند. کلیدهای صریح هر فضا بر پیش‌فرض نمایه اولویت دارند، مجوزهای اندروید سراسری‌اند و فقط می‌توانند دسترسی را کم کنند، و نمایه‌ها زندان یا مرز امنیتی کرنل نیستند. نمایه‌ها شبکه را محدود نمی‌کنند: همهٔ فضاهای کاری پشتهٔ شبکهٔ میزبان را به اشتراک می‌گذارند. رابط تغییر نمایه برای فضاهای موجود هنوز پیاده‌سازی نشده است.

| یکپارچه‌سازی | آنچه در ۰.۳.۰ کار می‌کند | پیش‌فرض |
|:---|:---|:---|
| **اعلان‌ها** | `notify-send` مهمان اعلان‌های واقعی اندروید را نمایش می‌دهد. در اندروید ۱۳+ مجوز اعلان فقط با اقدام صریح «اجازه» درخواست می‌شود. | در پیشنهادی و گسترده روشن |
| **کلیپ‌بورد و خروجی صدا** | پل‌های فایل‌محور داخل RootFS فضای کاری، کلیپ‌بورد مهمان و پخش ALSA/PulseAudio را به کلیپ‌بورد اندروید و `AudioTrack` متصل می‌کنند. | در پیشنهادی و گسترده روشن |
| **بازکردن نشانی** | درخواست‌های `xdg-open` مهمان در میزبان بررسی می‌شوند: فقط HTTP/HTTPS، رکوردها و نشانی‌های کران‌دار، nonce یک‌بارمصرف، محدودیت نرخ برای هر فضای کاری و بازشدن با مرورگر پیش‌فرض. | در پیشنهادی و گسترده روشن |
| **حافظهٔ مشترک** | پوشهٔ متعلق به برنامه در `/mnt/shared` سوار می‌شود. رکوردهای مجوز پوشهٔ SAF وجود دارند اما آینه‌سازی و همگام‌سازی برای مهمان پیاده‌سازی نشده است. | در پیشنهادی و گسترده روشن |
| **اطلاعات سیستم میزبان** | Device & System Information حقایق میزبان اندروید را می‌خواند. مهمان‌ها موارد انتخابی را از طریق متغیرهای `LINEXA_HOST_*`، لایه‌های فقط‌خواندنی `/proc`، فایل `/run/linexa/hostinfo.conf` و ابزار فقط‌خواندنی `linexa-hostinfo` دریافت می‌کنند. | حداقل حقایق به‌صورت پیش‌فرض؛ کلیدهای بیشتر اختیاری |
| **میکروفون** | در همهٔ نمایه‌ها خاموش است. فعال‌سازی، مجوز `RECORD_AUDIO` اندروید را درخواست می‌کند و ضبط فقط تا زمانی که برنامهٔ مهمان FIFO را می‌خواند انجام می‌شود؛ چیزی روی میزبان ذخیره نمی‌شود. | اختیاری؛ پیش‌فرض خاموش |
| **SSH و میزکار** | سرویس‌های فضای کاری. حالت VNC به سرور X و `Xvnc` در مهمان نیاز دارد؛ حالت WebView فقط به نشانی loopback ارائه‌شده توسط مهمان محدود است. | SSH پیش‌فرض خاموش؛ میزکار وابسته به مهمان |
| **شتاب GPU** | قابلیت کنترل‌شدهٔ GPU وجود دارد اما چون کتابخانه‌های میزبان VirGL همراه نیستند `UNAVAILABLE` گزارش می‌دهد. مهمان‌ها از رندر نرم‌افزاری Mesa استفاده می‌کنند. | خاموش؛ بدون شتاب |
| **بلوتوث، موقعیت مکانی، دوربین، USB** | در ۰.۳.۰ پل قابلیت، کلید عملیاتی یا درخواست مجوزی موجود نیست. | پیاده‌سازی نشده |

جزئیات در
[`docs/features/SECURITY_AND_PERMISSIONS.md`](./docs/features/SECURITY_AND_PERMISSIONS.md)،
[`docs/features/HOST_SYSTEM_INFO.md`](./docs/features/HOST_SYSTEM_INFO.md)
و [`docs/features/AUDIO_AND_MICROPHONE.md`](./docs/features/AUDIO_AND_MICROPHONE.md)
آمده است.

### تصاویر برنامه

تصاویر واقعی از Linexa روی اندروید، بدون تغییر.

<table width="100%">
  <tr>
    <td width="25%" align="center" valign="top">
      <a href="docs/screenshots/workspaces.webp"><img src="docs/screenshots/workspaces.webp" width="100%" alt="صفحه فضاهای کاری Linexa با فهرست فضاهای Alpine و Debian و وضعیت آماده"></a><br>
      <sub><b>فضاهای کاری</b><br>محیط‌های نصب‌شده با نوع، اندازه و وضعیت در یک نگاه.</sub>
    </td>
    <td width="25%" align="center" valign="top">
      <a href="docs/screenshots/rootfs-catalog.webp"><img src="docs/screenshots/rootfs-catalog.webp" width="100%" alt="فهرست RootFS Linexa با انتشارهای Debian، Alpine Linux، Ubuntu و Arch Linux ARM"></a><br>
      <sub><b>فهرست RootFS</b><br>انتخاب توزیع، انتشار و معماری پیش از نصب.</sub>
    </td>
    <td width="25%" align="center" valign="top">
      <a href="docs/screenshots/access-profiles.webp"><img src="docs/screenshots/access-profiles.webp" width="100%" alt="صفحه بازبینی نصب Linexa با نمایه‌های دسترسی و وضعیت مجوزها و یکپارچه‌سازی‌ها"></a><br>
      <sub><b>نمایه‌های دسترسی</b><br>تنظیم پیش‌فرض‌های یکپارچه‌سازی و بررسی مجوزها پیش از نصب.</sub>
    </td>
    <td width="25%" align="center" valign="top">
      <a href="docs/screenshots/workspace-apps.webp"><img src="docs/screenshots/workspace-apps.webp" width="100%" alt="زبانه برنامه‌های فضای کاری Linexa با LibreOffice، GIMP، Krita، Visual Studio Code، VLC و برنامه‌های دیگر فهرست"></a><br>
      <sub><b>برنامه‌های فضای کاری</b><br>مرور، نصب و مدیریت برنامه‌های فهرست برای هر فضا.</sub>
    </td>
  </tr>
  <tr>
    <td width="25%" align="center" valign="top">
      <a href="docs/screenshots/terminal.webp"><img src="docs/screenshots/terminal.webp" width="100%" alt="ترمینال Linexa در حال اجرای fastfetch در فضای کاری Debian 13 با هویت ریشه مهمان و کلیدهای اضافی"></a><br>
      <sub><b>ترمینال</b><br>پوستهٔ ریشهٔ مهمان با PTY واقعی، زبانه‌ها و کلیدهای اضافی.</sub>
    </td>
    <td width="25%" align="center" valign="top">
      <a href="docs/screenshots/package-manager.webp"><img src="docs/screenshots/package-manager.webp" width="100%" alt="مدیر بسته Linexa با نمایش بسته‌های نصب‌شده apt و کنترل‌های حذف و به‌روزرسانی"></a><br>
      <sub><b>مدیر بسته</b><br>بسته‌های نصب‌شده، به‌روزرسانی‌ها و حذف در مدیرهای بستهٔ پشتیبانی‌شده.</sub>
    </td>
    <td width="25%" align="center" valign="top">
      <a href="docs/screenshots/files.webp"><img src="docs/screenshots/files.webp" width="100%" alt="صفحه فایل‌های Linexa با نمایش سیستم‌فایل لینوکس، حافظه اندروید و میان‌برهای پوشه"></a><br>
      <sub><b>فایل‌ها</b><br>مرور سیستم‌فایل لینوکس، میان‌برها و حافظهٔ اندروید.</sub>
    </td>
    <td width="25%" align="center" valign="top">
      <a href="docs/screenshots/settings.webp"><img src="docs/screenshots/settings.webp" width="100%" alt="صفحه تنظیمات Linexa با کنترل‌های پوسته، رنگ تأکید و سبک طراحی"></a><br>
      <sub><b>تنظیمات</b><br>پوسته، رنگ تأکید، سبک طراحی و زبان.</sub>
    </td>
  </tr>
</table>

<p align="center">
  <a href="docs/screenshots/desktop-vnc.webp"><img src="docs/screenshots/desktop-vnc.webp" width="100%" alt="نمایشگر VNC داخلی Linexa با میزکار XFCE و پنجره ترمینال"></a><br>
  <sub><b>میزکار روی VNC</b><br>نشست زندهٔ XFCE در کلاینت VNC داخلی Linexa. پشتیبانی میزکار مهمان و اعتبارسنجی دستگاه جزئی است — بخش محدودیت‌های شناخته‌شده را ببینید.</sub>
</p>

### نصب و به‌روزرسانی

۱. فایل امضاشده `app-release.apk` را از
[صفحه انتشار v0.3.0](https://github.com/ForExample25/Linexa/releases/tag/v0.3.0)
دانلود کنید. صفحه انتشار همچنین `SHA256SUMS` و اثر انگشت گواهی امضا را منتشر می‌کند.

۲. وقتی اندروید درخواست کرد، نصب از مرورگر یا مدیر فایل را مجاز کنید.

۳. فایل APK را باز و نصب کنید.

۴. Linexa را اجرا کنید. در نصب تازه، معرفی نخستین اجرا راه‌اندازی راهنما یا ورود دستی RootFS را پیشنهاد می‌دهد؛ سپس **Add a Workspace** را بزنید.

**پیش‌نیازها:** اندروید ۹ (API 28) یا جدیدتر. APK همگانی کتابخانه‌های بومی را برای `arm64-v8a` و `armeabi-v7a` دارد؛ `arm64-v8a` معماری آزموده‌شده و پشتیبانی‌شده است. کتابخانه‌های `armeabi-v7a` همراه بسته‌اند اما روی دستگاه واقعی تأیید نشده‌اند. دستگاه‌ها و شبیه‌سازهای x86_64 پشتیبانی نمی‌شوند چون PRoot برای x86_64 همراه نیست. همه بخش‌های ELF بومی arm64 و `libtermux.so` برای صفحه‌های ۱۶ کیلوبایتی هم‌تراز شده‌اند. حدود ۱۶ مگابایت برای APK و چند گیگابایت برای فضاهای کاری (بسته به توزیع) در نظر بگیرید.

این نسخه با همان کلید پروژهٔ نسخه‌های بتای قبلی امضا شده است؛ بنابراین نصب‌های بتای موجود به‌صورت درجا به‌روزرسانی می‌شوند. `versionCode` آن (۱۰۰۳) از نسخه ۰.۲.۰ (۱۰۰۲) بزرگ‌تر است و فضاهای کاری موجود را حفظ می‌کند. پیش از به‌روزرسانی‌های مهم از داده‌های مهم فضای کاری نسخه پشتیبان بگیرید. تنظیمات، فضاهای کاری و ترجیح جدید سبک طراحی پس از به‌روزرسانی حفظ می‌شوند؛ نصب موجود یک‌بار معرفی را می‌بیند زیرا هنوز مشاهدهٔ آن ثبت نشده است.

Linexa به روت نیاز ندارد. PRoot یک محیط مهمان در فضای کاربر فراهم می‌کند و خود برنامه اندروید با مجوزهای معمول برنامه اجرا می‌شود.

### بررسی دانلود

نسخهٔ ۰.۳.۰ فایل‌های `app-release.apk` و `SHA256SUMS` را منتشر می‌کند. این تنها نسخهٔ در دسترس برای دانلود است؛ نسخه‌های قدیمی و بسته‌های AAB حذف شده‌اند. اندازهٔ APK امضاشده ۱۵٬۸۳۴٬۸۱۱ بایت (حدود ۱۵.۱ مگابایت) است.

```text
APK SHA-256:                 682d71c4061d1fbc3b02264e8970b8711e29477c7339d7de2dd9004fe3351637
Certificate SHA-256 digest:  AA:AB:44:EC:CF:4D:B1:5C:88:16:BD:34:F6:08:64:D7:70:54:32:BF:4F:60:5D:52:0C:00:D5:73:EE:63:C5:20
```

```bash
sha256sum app-release.apk
apksigner verify --print-certs app-release.apk
```

`apksigner` همان اثر انگشت گواهی را با حروف کوچک و بدون دونقطه چاپ می‌کند. هرگز نسخه‌ای با گواهی امضای متفاوت را روی این نسخه نصب نکنید؛ به‌روزرسانی‌های بعدی باید از همان کلید پروژه استفاده کنند.

به‌روزرسان درون‌برنامه‌ای Linexa فقط زمانی که از تنظیمات کلی درخواست کنید GitHub Releases را بررسی می‌کند. پیش از تحویل به نصب‌کنندهٔ اندروید، نام بسته، گواهی امضا، نسخه، اندازه و SHA-256 را بررسی می‌کند؛ هر به‌روزرسانی دانلودشده باید اندازهٔ فایل و SHA-256 منتشرشده داشته باشد. بررسی و دانلود به‌درخواست شماست و بررسی پس‌زمینه انجام نمی‌شود.

### محدودیت‌های شناخته‌شده

- **PRoot جعبه شنی نیست.** فرایندهای مهمان با UID برنامه اندروید اجرا می‌شوند و جداسازی آن‌ها ترجمه مسیر است، نه namespace یا cgroup کرنل.
- **بازیابی پس از مرگ برنامه هنوز نیست.** فرایند تازه برنامه وضعیت حل‌نشده را فهرست و فضاهای علامت‌خورده را ایزوله می‌کند، اما به فرایندهای مهمان زنده سیگنال نمی‌دهد و دوباره متصل نمی‌شود. بازیابی مالکیت پایدار به نسخه ۰.۳.x موکول شده است.
- **دامنه معماری.** فقط `arm64-v8a` آزموده شده است؛ بسته‌بندی `armeabi-v7a` وجود دارد اما تأیید نشده است و runtime برای x86_64 وجود ندارد.
- **پوشش ۱۶ کیلوبایت.** همه بخش‌های ELF بومی arm64 و `libtermux.so` با `p_align >= 0x4000` ساخته شده‌اند و بررسی انتشار از `zipalign -P 16` استفاده می‌کند، اما هیچ دستگاه فیزیکی با صفحه‌های ۱۶ کیلوبایتی برای اعتبارسنجی زمان اجرا در دسترس نبود.
- **پشتیبانی میزکار به مهمان وابسته است.** VNC به سرور X و `Xvnc` در مهمان نیاز دارد؛ اتصال فقط به loopback و بررسی پس از شروع به نسخه Xvnc و ابزارهای شبکه مهمان وابسته است. بسیاری از مهمان‌های کمینه `ss`/`netstat` ندارند و بررسی اتصال `Unverified` (fail-closed) گزارش می‌شود.
- **اعتبارسنجی میزکار جزئی است.** روی دستگاه آزمایشی اندروید ۱۷، دروازهٔ احراز هویت Ubuntu + XFCE، شروع، اتصال/رمزگشایی VNC، کلیپ‌بورد (تکمیل‌شده در ۲۰۲۶-۱۲-۲۵)، ورودی صفحه‌کلید، اتصال مجدد، ادامه، چرخهٔ دوم و پاک‌سازی اجرا شد؛ اما نمایش بصری میزکار به‌طور مطمئن اثبات نشد (فریم ۲۰۲۶-۱۲-۲۵ یکنواخت سیاه ماند؛ فریم ۲۰۲۶-۱۲-۲۶ فقط یک نمونهٔ غیرسیاه از ۲۰٬۰۳۵ نمونه با `painted_initially=false` داشت)، رویداد اشاره‌گر `xev` در اوبونتو در ۲۰۲۶-۱۲-۲۵ ثبت نشد و بررسی اتصال `Unverified` ماند. اجرای ۲۰۲۶-۱۲-۲۶ پس از همگام‌سازی کلیپ‌بورد فوکوس پیش‌زمینه را از دست داد و گام‌های باقی‌ماندهٔ کلیپ‌بورد/ورودی/اتصال مجدد/ادامه پیش از timeout کامل نشدند؛ با این حال `desktop-stop` تمیز موفق شد. اندازه‌گیری نرخ فریم دستگاه ثبت نشد. حالت روان، RGB565، توقف در پس‌زمینه، ترکیب‌گر XFCE، پیش‌تنظیم‌های سبک APT و نویسندهٔ سریال VNC با آزمون‌های کد/JVM پوشش داده شده‌اند. حذف `PROOT_NO_SECCOMP=1`، Baseline Profile، VirGL (کتابخانه‌های بومی لازم همراه نیستند) و `-rfbunixpath` به ۰.۳.x موکول شده‌اند.
- **شتاب GPU، پخش صدا و میکروفون.** شتاب VirGL همراه نیست (پل اختیاری `gpu` مقدار `UNAVAILABLE` می‌دهد و شتاب واقعی GPU روی دستگاه آزمایش نشد). ضبط میکروفون برای هر فضای کاری اختیاری است، به مجوز اندروید `RECORD_AUDIO` نیاز دارد و فقط زمانی که برنامه مهمان FIFO ضبط را می‌خواند انجام می‌شود؛ روی دستگاه، رد مجوز و ضبط با مجوز موفق بودند و harness صوتی اشکال‌زدایی، بازشدن sink پخش، مسیر ALSA و نوشتن FIFO توسط مهمان را تأیید کرد. شنیدن صدای واقعی از بلندگوی دستگاه به‌صورت آکوستیک بررسی نشد و دیالوگ واقعی مجوز اندروید، مسیر PulseAudio و سایر نسخه‌های اندروید آزمایش نشدند.
- **شکاف‌های بررسی دانلود.** برخی ورودی‌های فهرست هنوز بدون digest ثابت دانلود می‌شوند و دانلود RootFS از برخی آینه‌های بالادستی به انتقال/منبع checksum بالادست تکیه دارد. سیاست نصب فهرست این موارد را گزارش می‌کند.
- **بازبینی ترجمه‌ها.** عربی، آلمانی، فرانسوی، اسپانیایی، پرتغالی و ژاپنی پیش‌نویس‌های ماشینی بازبینی‌شده از نظر اصطلاحات و قالب هستند، نه بازبینی گویشور بومی؛ فارسی، چینی، هندی و روسی بازبینی پیشین داشته‌اند اما بازبینی کامل بومی و بررسی نمایش روی دستگاه هنوز مانده است.
- **همگام‌سازی حافظه مشترک پیاده‌سازی نشده است.** رکوردهای مجوز پوشه SAF وجود دارند اما مهمان‌ها هنوز نسخه همگام‌شده‌ای از پوشه انتخاب‌شده دریافت نمی‌کنند.
- **رابط تغییر نمایه هنوز وجود ندارد.** نمایه‌های دسترسی هنگام نصب انتخاب می‌شوند و فقط پیش‌فرض‌های یکپارچه‌سازی را تعیین می‌کنند؛ فضاهای موجود `Legacy` هستند و هنوز رابطی برای تغییر نمایه نیست. نمایه‌ها شبکه را محدود نمی‌کنند و مرز امنیتی کرنل نیستند.
- **پوشش دستگاه ناقص است.** تأیید نسخه شامل یک دستگاه arm64 با اندروید ۱۷ (API 37، صفحه‌های ۴ کیلوبایتی) و آزمون‌های JVM/CI است؛ اندروید ۹ تا ۱۶، دستگاه ۳۲بیتی `armeabi-v7a`، سخت‌افزار واقعی ۱۶ کیلوبایتی و ماتریس کامل پایان‌دادن میزکار/SSH هنوز به تأیید دستگاهی نیاز دارند. ده از سیزده سناریوی چرخهٔ عمر WPL موفق شدند؛ سناریوهای طولانی idle به‌دلیل لمس‌های رابط کاربری دستگاه و freeze شدن برنامه در پس‌زمینه آلوده شدند و به‌عنوان مسدود ثبت شدند، نه موفق. آزمون‌های `RuntimeDeviceTest`، `InstallProbeThrottleAuditTest` و `TerminalLatencyAuditTest` پس از اصلاح‌های فقط-آزمونی harness موفق شدند. دو آزمون smoke رابط کاربری (ناوبری و تنظیمات) روی API 37 در `espresso-core 3.6.1` (`InputManager.getInstance`) شکست می‌خورند که ناسازگاری چارچوب آزمون است، نه کرش برنامه. APK انتشار تولیدی به‌صورت ایستا بررسی شد و روی بسته تولیدی موجود نصب نشد.

جزئیات و کارهای بعدی در
[`docs/engineering/TROUBLESHOOTING.md`](./docs/engineering/TROUBLESHOOTING.md)،
[`docs/engineering/DEVICE_COMPATIBILITY.md`](./docs/engineering/DEVICE_COMPATIBILITY.md)
و [`docs/features/SECURITY_AND_PERMISSIONS.md`](./docs/features/SECURITY_AND_PERMISSIONS.md)
آمده است.

### ساخت از کد منبع

Gradle Wrapper در مخزن قرار دارد. به JDK 17، Android SDK platform 36،
build-tools 36.0.0 و NDK 28.2.13676358 نیاز دارید. میزبان‌های آفلاین می‌توانند
به فرمان‌های Gradle گزینه `--offline` را اضافه کنند.

```bash
printf 'sdk.dir=%s\n' "$ANDROID_HOME" > local.properties
./gradlew :app:testDebugUnitTest :terminal-emulator:testDebugUnitTest
./gradlew :app:assembleDebug
./gradlew :app:lintDebug
./gradlew :app:assembleRelease   # نیازمند ویژگی‌های امضا در local.properties
```

فرایند ساخت نسخه release مقادیر `signing.storeFile`، `signing.storePassword`،
`signing.keyAlias` و `signing.keyPassword` را از `local.properties` می‌خواند.
اگر مواد امضا موجود نباشد، وظیفه ساخت با خطا متوقف می‌شود و هرگز APK بدون امضا
تولید نمی‌کند. راهنمای کامل ابزارها در
[`docs/engineering/BUILD_AND_DEVELOPMENT.md`](./docs/engineering/BUILD_AND_DEVELOPMENT.md)
و لایه‌های آزمون در
[`docs/engineering/TESTING_STRATEGY.md`](./docs/engineering/TESTING_STRATEGY.md)
آمده است.

### پروانه

Copyright (C) 2026 ForExample25

Linexa نرم‌افزار آزاد است: می‌توانید آن را تحت شرایط **پروانه عمومی همگانی
گنو، نسخه ۳ تنها** (`GPL-3.0-only`) بازتوزیع کنید و/یا تغییر دهید. متن کامل
پروانه در [`LICENSE`](./LICENSE) قرار دارد؛ این فایل رونوشت عین‌به‌عین
<https://www.gnu.org/licenses/gpl-3.0.txt> است.

این برنامه به امید مفید بودن توزیع می‌شود، اما **بدون هیچ ضمانتی**؛ حتی بدون
ضمانت ضمنی قابلیت تجاری یا تناسب برای هدفی خاص. برای جزئیات بیشتر پروانه عمومی
همگانی گنو را ببینید.

**دلیل انتخاب GPL-3.0-only.** این پروانه به‌دلیل کدی انتخاب شد که Linexa در
زمان انتخاب پروانه بر پایه آن ساخته شده بود: شبیه‌ساز ترمینالی که Linexa به آن
لینک می‌شد ([`terminal-lib`](https://github.com/tiny-computer/terminal-lib)) تحت
`GPL-3.0-only` بود و این امر یک پروانه سازگار با GPLv3 را الزامی می‌کرد. در
**۲۰۲۶-۰۸-۲۹ این وابستگی حذف شد** و اکنون پشته ترمینال، ماژول‌های واگذارشده
**Apache-2.0 Termux terminal modules** (`terminal-emulator` و `terminal-view`
از termux/termux-app) است. با این حال Linexa همچنان copyleft می‌ماند: پروانه
پیش‌تر منتشر شده بود و زمان اجرای همراه برنامه هنوز مؤلفه‌های copyleft دارد
(PRoot با `GPL-2.0-or-later`، BusyBox با `GPL-2.0-only` و GNU tar با
`GPL-3.0-or-later`)؛ بنابراین توزیع ترکیبی **effectively** GPLv3 است. خارج
کردن یک اثر از GPL چیزی نیست که تاریخچه خودش بتواند بی‌اثر کند.

پروانه `GPL-3.0-only` Linexa فقط شامل کد اصلی Linexa است، نه برنامه‌های
واگذارشده. هر مؤلفه شخص ثالث تحت پروانه **خودش** باقی می‌ماند. فهرست کامل
نسخه‌ها، اعلان‌های حق تکثیر، متن پروانه‌ها و پیشنهاد کتبی برای دریافت کد منبع
متناظر در [`THIRD_PARTY_NOTICES.md`](./THIRD_PARTY_NOTICES.md) آمده است. همین
اطلاعات در برنامه زیر **Settings → About → Open source licenses** نیز نمایش
داده می‌شود؛ هر برنامه همراه با پروانه و پیوند منبع فهرست شده است.

نسخه‌هایی که پیش از ۲۰۲۶-۱۱-۱۴ منتشر شده‌اند تحت `GPL-3.0-or-later` ارائه
شده‌اند و آن اجازه برای همان نسخه‌ها معتبر می‌ماند. این انتشار و انتشارهای بعدی
برای کد اصلی Linexa پروانه `GPL-3.0-only` را اعلام می‌کنند.

### مستندات و پیوندها

- [مخزن GitHub](https://github.com/ForExample25/Linexa)
- [وب‌سایت پروژه](https://forexample25.github.io/Linexa/)
- [انتشارها](https://github.com/ForExample25/Linexa/releases)
- [تغییرات نسخه](./CHANGELOG.md)
- [پیگیری مشکلات](https://github.com/ForExample25/Linexa/issues)
- [فهرست مستندات](./docs/README.md)
- [معماری سیستم](./docs/architecture/SYSTEM_ARCHITECTURE.md)
- [اعلان‌های شخص ثالث](./THIRD_PARTY_NOTICES.md)
- [فهرست کتابخانه‌های بومی](./app/src/main/jniLibs/BINARY-MANIFEST.md)
- [یادداشت‌های ساخت PRoot](./third_party/proot/BUILD-NOTES.md)

### امنیت و مشارکت

هیچ اعتبارنامه امضا، keystore یا کلید API در مخزن ثبت نمی‌شود.
`local.properties` و `keystore/` در gitignore هستند و باید همین‌طور بمانند.
برای گزارش آسیب‌پذیری، یک security advisory خصوصی در GitHub باز کنید؛
اطلاعات محرمانه یا داده شخصی را در گزارش عمومی قرار ندهید.

پیش از ارسال تغییر،
`./gradlew :app:testDebugUnitTest :terminal-emulator:testDebugUnitTest` و
`./gradlew :app:lintDebug` را اجرا کنید. اگر کتابخانه یا فایل اجرایی بومی اضافه
یا حذف می‌کنید، `AttributionCatalog.kt`، `THIRD_PARTY_NOTICES.md` و
`app/src/main/jniLibs/BINARY-MANIFEST.md` را به‌روزرسانی کنید. تغییرات
اسکیمای Room باید مطابق [`docs/ROOM_MIGRATIONS.md`](./docs/ROOM_MIGRATIONS.md)
باشد و فایل JSON اسکیمای صادرشده را همراه داشته باشد.

---

<p align="center">
  <sub>Linexa is an independent open-source project. Android is a trademark of Google LLC.</sub>
</p>
