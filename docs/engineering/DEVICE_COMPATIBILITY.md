# Device and kernel compatibility

Linexa's PRoot runtime is ptrace-based and therefore sensitive to Android's
SELinux policy, seccomp filters and vendor kernel hardening. This page records
what has actually been exercised, so "supported" is a claim with evidence
rather than an assumption.

## Evidence levels

| Level | Meaning |
|---|---|
| Verified | Full install, terminal, package manager, file manager and desktop operations were exercised on the device. |
| Smoke | App installed, a workspace launched to a shell prompt, and one command ran. |
| Build-only | The APK builds and JVM tests pass; no device run was recorded. |

## Recorded matrix

| Device / OS | ABI | Level | Notes |
|---|---|---|---|
| Xiaomi `2412DPC0AG`, Android 17 (API 37) | arm64-v8a | Smoke | Debug and lab builds installed; workspace shell and one-shot exec verified on the lab build. Release APK verified separately by static checks, not installed on this device. |
| GitHub Actions `ubuntu-latest` (JVM) | x86_64 host | Build-only | Full JVM unit suite, terminal-emulator tests and lint. This is not an Android device and does not exercise PRoot. |

No Android 9–16, armeabi-v7a, Chromebook, or x86_64-emulator run is recorded.
Those rows are deliberately absent rather than inferred.

## Known constraints

- **Architecture scope.** The universal APK packages native binaries for
  `arm64-v8a` and `armeabi-v7a`. `arm64-v8a` is the tested and supported
  runtime architecture; `armeabi-v7a` is packaged but unverified on hardware.
  No x86_64 PRoot/BusyBox binary is bundled (ADR-17), so x86_64 devices and
  emulators cannot launch a workspace.
- **16 KB page alignment.** The bundled `libtermux.so` is not yet aligned for
  16 KB memory pages. Very recent devices that require 16 KB-aligned native
  libraries may be affected until the native library is rebuilt in a 0.3.x
  release.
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
- **Desktop optimization validation.** VNC smooth mode (100/75/67), RGB565,
  background pause/resume, the first-run XFCE compositor guard, lightweight
  APT preset installs and the serialized VNC writer are source/JVM-verified
  only; no live XFCE/Xvnc/apt session or desktop performance measurement is
  recorded. Removing `PROOT_NO_SECCOMP=1`, Baseline Profiles and GPU VirGL
  remain deferred.

## When adding a device row

Record the exact model, Android release and API level, ABI, build variant
(debug/release), and which flows were exercised. Do not record a device that
was only used to install the APK as "verified". Update this table in the same
change as the test evidence.
