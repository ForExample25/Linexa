# Performance

**Source locations:** `app/src/main/java/com/fem/linexa/ui/screens/taskmanager/`,
`app/src/main/java/com/fem/linexa/ui/screens/desktop/`,
`app/src/main/java/com/fem/linexa/domain/resource/`,
`app/src/main/java/com/fem/linexa/data/resource/`,
`app/src/main/java/com/fem/linexa/service/runtime/`

---

## 1. Purpose

This document describes Linexa's performance architecture: what is measured,
where polling happens, how memory and CPU are attributed, and which parts of
the runtime and desktop are inherently expensive. Device and end-to-end
timings are not asserted here; use the in-app diagnostics and Android profiling
tools for those. The one reproducible measured benchmark is the host-JVM VNC
render-path harness in §8.1, clearly scoped to JVM decode and bookkeeping.

---

## 2. Measurement scopes

Three scopes are reported separately and never mixed:

| Scope | CPU | RAM | Owner |
|---|---|---|---|
| Device | `/proc/stat` delta | `ActivityManager.MemoryInfo` (total − available) | `HostResourceSampler` |
| Linexa app | `/proc/<own pid>/stat` delta | `Debug.getMemoryInfo` PSS | `HostResourceSampler` |
| Workspace | sum over attributable processes | PSS, else `VmRSS` (approximate) | `ProcResourceMonitor` + `WorkspaceAggregator` |

The app process and PRoot guest processes are different PIDs. Neither figure
contains the other. Device memory is used only as the denominator for the
workspace RAM bar.

CPU percentages mean percent of total device capacity, normalized by the
online core count. Per-core values are keyed by kernel core number. Values
below 1% keep one decimal; unknown is distinct from zero. Formatting is shared
through `CpuPercentFormatter`.

---

## 3. Startup and launch

### 3.1 Workspace start

```
RuntimeViewModel.bindService()
  → RuntimeService
  → WorkspaceSessionSupervisor.run()
  → launch validation
  → RuntimeLifecycleManager.requestStart()
  → WorkspaceTerminalManager.openTerminal()
  → PRootContainerRuntime.openTerminal()
```

`openTerminal` performs bootstrap self-heal, per-terminal `PROOT_TMP_DIR`
setup, guest `/tmp` repair, dpkg health check (with optional
`dpkg --configure -a`), `config.yaml` overrides, the seccomp probe/fallback,
and PTY creation. PTY creation is dispatched to the main Looper because the
terminal session captures the constructing thread's Looper.

Every launch also refreshes `/proc` overlays and the host-info feed. These are
small file writes, but they are additional I/O on the launch path.

### 3.2 Desktop start

VNC mode performs several sequential one-shot execs (Xvnc/session discovery,
authentication provisioning) and starts one or two supervised daemons. Port
and socket readiness are polled at 150 ms granularity. The steps are
sequential by design; there is no parallel preflight or cached probe.

WebView mode starts one guest web server and polls its TCP port.

---

## 4. Memory

- PSS is preferred. If `smaps_rollup` is unreadable, `VmRSS` is shown and
  marked approximate.
- `ActivityManager.MemoryInfo` describes the Android process budget before
  LMK; `/proc/meminfo` describes the Linux memory view. Both are shown
  separately.
- `memoryClass`/`largeMemoryClass` describe the app heap budget, not device
  RAM.
- Workspace storage is measured separately from device storage. Nothing merges
  the two.

---

## 5. Polling and background work

- Screens that show live metrics poll only while visible
  (`rememberIsForeground`, `start`/`pause`, `DisposableEffect`).
- Shared sampling intervals live in `ProcessPolling.INTERVAL_MS` (2 s).
  Task Manager, Activity, Sessions, Device Info, and the workspace performance
  panel use the same cadence.
- Ticks are serialized and coalesced. A slow tick does not queue another.
- Delta baselines are dropped for process trees that are no longer sampled.
- The provider layer is pull-based; its TTLs prevent duplicate collection when
  several screens ask within the same window.
- The `/proc` overlay ticker runs only while at least one workspace is running
  and stops in `RuntimeService.onDestroy`.

`collectAsState()` is used throughout the UI. `collectAsStateWithLifecycle()`
appears only in a comment because the pinned lifecycle/Compose/Navigation
versions have a documented interaction; migration requires a coordinated
dependency bump. Flows remain hot while a screen is backgrounded unless the
producer is start/stop gated, which is why the gating above matters.

---

## 6. Process attribution

`ProcessTree.descendantsOf` walks parent PIDs from `/proc/*/stat`;
`ProcessAttribution` adds rootfs-path matching for processes outside the
parent tree. `WorkspaceAggregator` merges rows by PID so a process reachable
from two roots is counted once. Unknown CPU stays null rather than becoming
zero.

Termination uses SIGTERM plus three verification reads 500 ms apart. Root
supervisors and the app's own PID are protected.

---

## 7. Compose

- The UI is a single-activity Compose tree. Tab switches use a 90 ms crossfade.
- Haven components use tone-step surfaces and hairlines; there are no blur or
  glass effects.
- Several screens and view models are large, which makes recomposition scoping
  harder. Split state holders when a screen's state changes independently of
  the whole screen.
- Many screens still use inline `.dp` values and direct Material 3 colors.
  This is a consistency cost, not a runtime cost.
- There are no baseline profiles or macrobenchmarks in the repository. A
  `:baselineprofile` module is deferred: dependency verification metadata has
  no `androidx.benchmark`/`androidx.baselineprofile` entries and the local
  offline cache lacks those modules, so adding them requires a verified
  dependency/toolchain update rather than weakening verification.

---

## 8. Desktop and VNC

- The RFB receive loop and handshake writes run on `Dispatchers.IO`. Keyboard,
  pointer and wheel writes share one serialized
  `Dispatchers.IO.limitedParallelism(1)` lane; input-write coalescing is
  deferred.
- `VncViewer` streams frames directly into `VncSurfaceView`; `VncFrame` is not
  composition state. Only a distinct boolean `hasFrame` is collected for the
  viewer chrome, avoiding per-frame recomposition of the viewer tree.
- Raw rectangle payloads reuse a growable wire buffer (grown only when a larger
  rectangle arrives and reset on disconnect), use length-aware exact reads,
  and decode in batches into the shared framebuffer.
- Dirty regions are tracked per published generation. An acknowledgement
  retires every generation it covers, which prevents the previous
  full-frame-upload ratchet.
- Uploads are coalesced with `uploadInFlight`; there is no Choreographer hop.
- `DesktopScreen` pauses framebuffer update requests on `ON_STOP` and resumes
  with one request on `ON_START`; the socket and server stay connected.
- Optional smooth mode scales geometry uniformly to 75% or 67%
  (`DesktopScale`, aspect ratio preserved, DPI scaled with it) and RGB565
  halves wire and bitmap size; both default off (1:1 / 32-bit ARGB_8888).
  RGB565 suppresses the ZRLE offer and rejects ZRLE rectangles loudly.
- First-time XFCE starts create `xfwm4` `use_compositing=false` only when the
  user has no existing setting; existing choices are never overwritten.
- APT desktop presets install explicit package lists with
  `--no-install-recommends`, suppressed translation indexes, and
  `--force-unsafe-io` only for the initial install; the size simulation
  mirrors the same options and packages.
- ZRLE is available but not offered by default. On loopback, the bandwidth
  saving is small relative to decode cost; it can be enabled per workspace.
- No cursor pseudo-encoding is negotiated, so cursor updates ride the normal
  framebuffer path.
- Framebuffer geometry is fixed at start. Presets (720p/900p/1080p) and smooth
  scaling reduce per-frame pixel work on slow devices.

`VncRenderStats` exposes frame, upload, and dirty-region counters through the
diagnostics surface for measuring changes.

### 8.1 Measured VNC render-path evidence (2026-12-26)

`VncPerformanceHarnessTest`
(`app/src/test/java/com/fem/linexa/ui/screens/desktop/VncPerformanceHarnessTest.kt`)
drives the production pure-JVM components (`VncPixels`, `VncZrle`, `VncDirtyRegion`,
`VncRenderStats`) after a shared 10-round warm-up and writes its report to
`build/reports/vnc-performance-harness.txt` on every run. Recorded run
(final offline gate, 2026-12-26):

- **Environment:** aarch64 Termux, OpenJDK 17.0.21.1 (64-Bit Server VM), 4 CPUs.
- **Scope:** **host-JVM CPU only** — decode, zlib inflate, dirty-region
  bookkeeping, and render-stat arithmetic. It does **not** measure Android
  `Bitmap` upload, `Canvas`, ART JIT, the RFB socket, the guest `Xvnc`, or
  end-to-end device FPS. Device desktop validation covers connect/decode and a
  live guest `Xvnc` on Android 17, but takes no end-to-end frame-rate
  measurement; see [`DEVICE_COMPATIBILITY.md`](./DEVICE_COMPATIBILITY.md).
- **Stability:** the harness asserts correctness (pixel values, rectangle
  counts/generations, snapshot arithmetic) and never asserts a timing threshold,
  so it is not hardware-sensitive; absolute milliseconds vary per machine.

| Scenario | Workload | Measured (host JVM) |
|---|---|---|
| Raw decode | 1280×720, 3.69 MB wire frame | 0.815 ms/frame (1131.29 Mpix/s) |
| ZRLE solid decode | 1280×720, 1.0 KB inflated payload | 0.339 ms/frame (2716.32 Mpix/s) |
| ZRLE RLE decode | 1280×720, 4.8 KB inflated payload | 2.188 ms/frame (421.25 Mpix/s) |
| ZRLE raw-tile decode | 1280×720, 2765.0 KB inflated payload | 2.151 ms/frame (428.44 Mpix/s) |
| ZRLE solid inflate + decode | 1280×720, 0.9 KB compressed wire | 0.367 ms/frame (2514.51 Mpix/s) |
| ZRLE raw-tile inflate + decode | 1280×720, 204.5 KB compressed wire | 5.477 ms/frame (168.27 Mpix/s) |
| Dirty region, ack every frame | 1920×1080, one 64×64 window per publish | 1.37 µs/update; mean uploaded fraction 0.00198 |
| Dirty region, ack lags one generation | 1920×1080, 60 publishes | mean uploaded fraction 0.00235; max union 0.0024 of frame; max pending 2 |
| Dirty region, 10-update burst then late ack | 1920×1080, 3 bursts × 10 generations | pending=10 during burst, 0 after late ack, next publish is a single 64×64 window |
| Render stats (fake clock) | 120 updates at 60 Hz, 5 no-op acks | mean interval 16.667 ms, 60.000 updates/s, uploaded fraction 0.00198, full-frame rate 0.00, released 115 / stale 5 over 2000.0 ms |

What the numbers support: on the host JVM, Raw decode is fast relative to
ZRLE (whose raw-tile inflate cost dominates the worst-case ZRLE path, 5.477 ms
vs 0.815 ms per frame), matching the product decision to keep ZRLE opt-in; and
per-generation dirty-region release keeps uploaded area bounded at roughly
0.2% of a 1080p frame under immediate, lagging, and burst acknowledgements.
They do **not** support any device FPS claim.

---

## 9. Resource lifecycle

- A foreground service keeps a running workspace alive with a notification
  that shows the workspace name, live terminal count, and status.
- The wake lock is opt-in, uses `PARTIAL_WAKE_LOCK`, and has a 60-minute
  ceiling enforced by both the platform timeout and an internal timer. It is
  never acquired automatically.
- `onTaskRemoved` keeps the foreground service for an active workspace and
  stops an idle one.
- A fresh app process runs a non-destructive startup recovery inventory: unverified
  `PROOT_TMP_DIR` scopes, tmux sockets, and `.shutdown-pending` markers are counted and
  retained, never deleted or signaled. GPU host processes are not stopped here; marked
  workspaces are isolated until an explicit stop confirms teardown, and app-death recovery
  remains deferred.
- RootFS overlays are refreshed only for running workspaces.

---

## 10. Known costs

| Area | Cost | Mitigation |
|---|---|---|
| RootFS install | Extraction and validation are I/O- and CPU-heavy | Staged install, progress reporting, no activation before verification |
| Workspace start | Multiple sequential PRoot execs and daemon starts | Steps are ordered and fail-fast; no parallel preflight |
| Desktop start | Sequential probes plus 150 ms port polling; APT preset installs | Fixed presets, smooth scaling, explicit lightweight APT lists, and first-run compositor default |
| VNC Raw decode | Wire reads, pixel copies and per-frame work; measured 0.815 ms/frame at 1280×720 on host JVM (§8.1) | Reusable wire buffer, length-aware reads, batched decode, dirty-region generations, upload coalescing; optional smooth mode and RGB565 |
| VNC input writes | Serialized on one IO lane to preserve ordering | Coalescing is deferred; write ordering is preserved |
| VNC ZRLE | Inflate cost on loopback; measured 5.477 ms/frame raw-tile inflate+decode vs 0.367 ms solid on host JVM (§8.1) | Not offered by default; suppressed for RGB565 |
| Process sampling | Reads `/proc` for each visible process | Shared 2 s cadence, one snapshot per scope |
| Large Compose screens | Broad recomposition scope | Split state holders when changing a screen |

These are structural costs. Measure before changing a transport or polling
cadence.

---

## 11. Limitations

- No macrobenchmark, baseline profile, or startup-time measurement is checked
  in. Baseline Profiles are deferred until verified benchmark dependencies can
  be added to dependency verification and the offline cache.
- GPU VirGL acceleration is not bundled: the required native VirGL binaries
  and libraries are absent, so the optional path reports unavailable; the GPU
  panel remains limited to vendor sysfs readings.
- Device frame-rate, upload-area, XFCE/APT install timing, and cold-start/frame
  timing measurements have not been collected on a physical device; the
  host-JVM harness in §8.1 cannot substitute for them. Device desktop
  validation on Android 17/arm64 is partial; see
  [`DEVICE_COMPATIBILITY.md`](./DEVICE_COMPATIBILITY.md).
- Removing `PROOT_NO_SECCOMP=1` for privileged launches (guest root `-0`, root
  daemons, sudo bridge) is deferred pending on-device measurement and a
  reproducer; the workaround remains in place.
- GPU busy/clock values depend on vendor sysfs nodes. Adreno devices may
  expose them; other GPUs report unknown.
- `/proc/stat` may be restricted on modern Android, so device CPU can be
  unavailable rather than zero.
- Release builds run R8 shrinking and resource shrinking
  (`isMinifyEnabled = true`, `isShrinkResources = true`) with the keep rules
  in `app/proguard-rules.pro`. Minified release builds are the production
  configuration, but no startup or frame-time macrobenchmark is checked in.
- Performance work is hardware-dependent; emulator results are not
  representative for PRoot or VNC.

---

## 12. Related documentation

- [`features/TASK_MANAGER.md`](../features/TASK_MANAGER.md) — process sampling and termination
- [`features/DESKTOP_AND_VNC.md`](../features/DESKTOP_AND_VNC.md) — VNC client and geometry
- [`architecture/RUNTIME_ARCHITECTURE.md`](../architecture/RUNTIME_ARCHITECTURE.md) — launch path
- [`engineering/BUILD_AND_DEVELOPMENT.md`](./BUILD_AND_DEVELOPMENT.md) — build settings
