# Device and kernel compatibility

Linexa's PRoot runtime is ptrace-based and therefore sensitive to Android's
SELinux policy, seccomp filters and vendor kernel hardening. This page records
what has actually been exercised, so "supported" is a claim with evidence
rather than an assumption.

## Evidence levels

| Level | Meaning |
|---|---|
| Verified | Full install, terminal, package manager, file manager and desktop operations were exercised on the device. |
| Partial | Selected hardware flows passed and the remaining failures, blocked checks and gaps are recorded explicitly. |
| Smoke | App installed, a workspace launched to a shell prompt, and one command ran. |
| Build-only | The APK builds and JVM tests pass; no device run was recorded. |

## Recorded matrix

| Device / OS | ABI | Level | Notes |
|---|---|---|---|
| Xiaomi `2412DPC0AG` (POCO `rodin`), Android 17 (API 37), 4 KiB pages | arm64-v8a | Partial | Isolated Lab debug build `com.fem.linexa.lab` (`0.3.0-lab`) exercised 2026-12-24–26: local RootFS import/delete/restart, WPL lifecycle/process scenarios, microphone capture and permission gate, desktop/VNC subset, APT offline repair/reinstall and online update/install. Failures and untested flows are listed below. Production release APK verified statically; it was not installed over the existing production package. |
| GitHub Actions `ubuntu-latest` (JVM) | x86_64 host | Build-only | JVM unit suite, terminal-emulator tests and lint configuration. This is not an Android device and does not exercise PRoot; the workflow was not executed in this offline validation session. |

No Android 9–16, armeabi-v7a, Chromebook, or x86_64-emulator run is recorded.
Those rows are deliberately absent rather than inferred.

### Recorded validation notes (2026-12-24–26, Android 17 / API 37)

- **Workspace lifecycle**: disposable local RootFS archives (Alpine 3.24.1,
  Ubuntu 22.04, XFCE) imported through the production path; workspace deletion
  via `WorkspaceDeleter` left siblings intact; force-stop and relaunch kept
  workspaces usable. Cloud catalog install, backup restore, interrupted RootFS
  install recovery, and low-storage behavior were not tested.
- **Terminal and process cleanup**: WPL scenarios cover empty-terminal close,
  foreground-command tree kill, background job kill, sibling survival, workspace
  stop killing child processes, stop during a package operation, second
  workspace stopping the first (single-active-workspace product gate), detached
  process cleanup, stop idempotence, sustained active CPU, idle resource and
  idle-CPU attribution. Ten of the thirteen scenarios passed on 2026-12-26
  (`s01`–`s07`, `s09`, `s10`, `s12`). Long idle runs require the app to remain
  foregrounded; when the device owner switched apps or touched the UI, Android
  froze the backgrounded process and contaminated the remaining scenarios
  (`s08`, `s11`, `s13`) -- for example `s08` saw file-descriptor churn during
  idle and a busy-CPU window stretched to 49.3 s measuring 11.72%, while `s11`
  and `s13` discarded measurements after the activity left `RESUMED`. Those
  runs are recorded as blocked, not reported as passes or product failures.
- **Instrumentation smoke and audit reruns**: after test-only harness fixes in
  the release tree (fixture workspace start/stop, portable distro-branch
  resolution, and capacity-sized terminal latency waves), `RuntimeDeviceTest`
  (2 tests), `InstallProbeThrottleAuditTest` (23 apps/states, 11
  package-verified app checks, throttle audit PASS) and
  `TerminalLatencyAuditTest` (10 normal terminals across two waves, open p50
  87 ms / p90 140 ms, close p50 361 ms / p90 384 ms, main-looper heartbeat gap
  max 51 ms) all passed on the Android 17 device. `AppLaunchSmokeTest`,
  `SafRootsSmokeTest`, `ServiceStopSmokeTest`, `ProotSmokeTest` and
  `LinuxRuntimeCapabilityProbeDeviceTest` also passed.
- **Desktop/VNC**: Ubuntu 22.04 + XFCE with TigerVNC/Xvnc in a disposable
  workspace. Across the 2026-12-24–26 runs, auth-gate refusal, start, VNC
  connect/decode, host↔guest clipboard (completed on 2026-12-25), xterm
  keyboard input, reconnect, resume, a second start/VNC/stop cycle, and final
  daemon/port/display cleanup were exercised. Visible desktop painting was not
  robustly demonstrated (uniformly black initial frame on 2026-12-25; one
  non-black sample out of 20,035 and `painted_initially=false` on 2026-12-26),
  Ubuntu `xev` pointer press did not register on 2026-12-25, and loopback bind
  proof stayed `Unverified` because Android 17 denies guest `ss` netlink and
  `/proc/net/tcp` access. The 2026-12-26 run lost foreground focus after
  clipboard reconcile and did not complete the remaining clipboard/input/
  reconnect/resume steps before timeout; `desktop-stop` still passed cleanly.
- **Audio and microphone**: on an Alpine 3.24.1 workspace, `RECORD_AUDIO`
  `pm revoke` made capture report `PERMISSION_DENIED`/`open()==null` with no
  FIFO or config created; `pm grant` made it `Active(ALSA)`, delivered 16,384
  bytes of aligned stereo non-zero PCM to the guest, and disable removed the
  FIFO/config. The debug audio harness opened the production `AudioSink`
  (`sink_available=true`), installed `Active(ALSA)` playback routing, accepted
  a 4,096-byte sink probe and 32,768-byte guest FIFO write, and cleaned up.
  Audible speaker output was not acoustically verified; the real Android
  permission dialog, PulseAudio routing, and playback/microphone on other
  Android versions were not tested.
- **APT/dpkg**: on Ubuntu 22.04, offline repository/keyring baseline, repair
  failure on deliberately corrupted dpkg state, offline `build-essential`
  reinstall, offline `libssh2-1` remove/reinstall with clean `dpkg --audit` and
  `apt-get check`, and clean recovery inspection passed. Online
  `apt-get update` and installation of XFCE/xterm/X11/iproute2 from Ubuntu
  ports repositories passed. Interrupted-package-operation recovery and package
  manager behavior after workspace restart were not tested; DNS/TLS product
  download paths were not tested end-to-end.
- **Test-framework limits**: `NavigationSmokeTest` and `SettingsSmokeTest` fail
  inside `espresso-core 3.6.1` on API 37 (`InputManager.getInstance` reflection
  method removed); this is recorded as a test-framework failure, not an app
  crash.

## Known constraints

- **Architecture scope.** The universal APK packages native binaries for
  `arm64-v8a` and `armeabi-v7a`. `arm64-v8a` is the tested and supported
  runtime architecture; `armeabi-v7a` is packaged but unverified on hardware.
  No x86_64 PRoot/BusyBox binary is bundled (ADR-17), so x86_64 devices and
  emulators cannot launch a workspace.
- **16 KB page alignment.** All bundled `arm64-v8a` ELF segments and both
  `libtermux.so` binaries (`arm64-v8a` and `armeabi-v7a`) have
  `p_align >= 0x4000`; `armeabi-v7a` vendored ELF segments remain 4 KiB-page
  aligned (`p_align >= 0x1000`). Release APK verification uses
  `zipalign -P 16`. No physical 16 KiB-page device was available, so runtime
  execution on such a device is unverified.
- **Root is emulated.** PRoot's `-0` is a fake identity, not Android root.
  `sudo` is the app-side root-exec bridge, not a setuid binary.
- **Same-uid boundary.** Guest processes run as the app uid; workspace
  isolation is path translation, not a kernel namespace (ADR-01, ADR-25).
- **Vendor hardening.** A kernel that blocks `ptrace` for app processes, or an
  SELinux policy that denies `exec` from the app's native library directory,
  will prevent PRoot from starting. The runtime reports the failing probe;
  there is no fallback backend.
- **Shared-storage sync is not implemented.** SAF folder grant records exist,
  but guests do not receive a synchronized mirror of a selected folder.
- **Desktop optimization validation.** A live XFCE/Xvnc session and `apt`
  install were exercised on the Android 17 device, but visible desktop
  painting was not robustly demonstrated and bind proof stayed `Unverified`.
  VNC smooth mode (100/75/67), RGB565, background pause/resume, the first-run
  XFCE compositor guard, lightweight APT preset installs and the serialized
  VNC writer remain source/JVM-verified only; no device frame-rate or
  `VncRenderStats` measurement is recorded. Removing `PROOT_NO_SECCOMP=1`,
  Baseline Profiles and GPU VirGL remain deferred; no VirGL host binaries are
  bundled.
- **Foreground requirement.** Android can freeze a backgrounded app process.
  Long WPL idle measurements require the app activity to stay resumed and the
  screen awake; harness code discards measurements when the activity leaves
  `RESUMED` instead of reporting contaminated data.

## When adding a device row

Record the exact model, Android release and API level, ABI, build variant
(debug/release), and which flows were exercised. Do not record a device that
was only used to install the APK as "verified". Update this table in the same
change as the test evidence.
