# GPU Acceleration (Workspace VirGL Bridge)

**Source locations:** `app/src/main/java/com/fem/linexa/service/runtime/graphics/`,
`app/src/main/java/com/fem/linexa/domain/hostinfo/HostGpuInfo.kt`,
`app/src/main/java/com/fem/linexa/data/hostinfo/`,
`app/src/main/java/com/fem/linexa/ui/screens/workspace/GpuFeatureDisplay.kt`

---

## 1. Purpose

This document records the workspace GPU feature: what is detected, how the
feature is gated, what the runtime does when the host binary triplet exists or
is absent, and how the guest falls back to software rendering.

---

## 2. Architecture

| Side | Component | Responsibility |
|---|---|---|
| Host binary probe | `VirglHostServer.probe(nativeLibraryDir)` | Stats the three shipped `lib__*__.so` names (`virgl_test_server_android`, `libvirglrenderer`, `libepoxy`). Pure, deterministic, no subprocess. |
| Host lifecycle | `WorkspaceGpuSupervisor` | One host server per workspace, started on the launch path only when the `gpu` toggle is on and all three files exist. No auto-restart. Term → kill teardown on workspace stop. |
| Guest environment | `VirglHostServer.guestLaunchEnv()` | `GALLIUM_DRIVER=virpipe` and `VTEST_SOCKET_NAME=/run/linexa-gpu/virgl.sock`, returned **only** after the host socket is observed. The socket sits under the rootfs `run/` directory, which is already bind-mounted as `/run`; no new bind mount is added. |
| Feature row | `GpuFeatureDisplay.resolve(...)` | Four honest UI states: `UNAVAILABLE`, `OFF`, `DEGRADED`, `ON`; a missing binary triplet disables the switch and names the missing files. |
| Host hardware info | `HostGpuInfo` / `AndroidHostInfoSources` | Best-effort EGL renderer string plus vendor sysfs reads for the Device Info screen; never fabricated (`null` means not knowable). It is informational and does **not** gate the GPU bridge. |

The VirGL test server creates an EGL/GLES context through the device's own
Android GPU driver stack and serves the vtest protocol over a Unix socket.
The guest uses stock Mesa's `virpipe` driver to reach it. This avoids requiring
root, a DRM render node, or a device-specific GPU kernel driver.

### 2.1 No device-specific assumptions

- The feature is gated only by the presence of the three binaries in the
  installed APK's `nativeLibraryDir` — not by device model, SoC, or renderer
  string. Engine selection (if a future build resolves ANGLE differently) is
  the host binary's concern.
- `HostGpuInfo.vendorFamilyOf` is a display-only string classifier
  (`mali`/`adreno`/`powervr`/`xclipse`/`videocore`); unknown renderers return
  `null` rather than a guess, and nothing in the launch path branches on it.
- The supervisor never assumes a fixed GPU driver path or device node.

---

## 3. Capability and toggle policy

- Workspace capability: `gpu_acceleration` (`gpu`), `FEATURE_TOGGLE`,
  default **off** in every profile (`restricted`, `recommended`, `extended`).
- Android permission: none. The feature does not require a runtime permission.
- The row's switch is interactive only when `VirglHostServer.probe` finds the
  full triplet. Otherwise the row is `UNAVAILABLE` and the switch is disabled;
  the persisted toggle is ignored rather than claiming a working feature.
- When the toggle is on and the triplet is available, a health entry under
  component `"gpu"` (`VirglHostServer.HEALTH_COMPONENT`) reports `ON` or
  `DEGRADED` with the supervisor's reason.

---

## 4. Software fallback

Every failure path in `WorkspaceGpuSupervisor.provisionForLaunch` returns an
**empty environment map**, so the workspace launches normally and the guest
keeps Mesa's software renderer (llvmpipe):

| Condition | Result |
|---|---|
| Toggle off | Empty env; no server started, no health entry. |
| Any of the three binaries missing | Empty env; one `DEGRADED` entry naming the missing files; trace line `GPU: binaries absent — software rendering`. |
| Server exec fails | Empty env; `DEGRADED` with the exception message. |
| Server exits before binding, or socket not bound within 5 s | Process terminated; empty env; `DEGRADED`. |
| Server crashes later | Watcher reports `DEGRADED` once; no restart loop. |
| Provision throws | Caught (except cancellation); `DEGRADED`; empty env. |

`GALLIUM_DRIVER=virpipe` is never handed to a guest before the server socket
exists, so a failed bring-up cannot leave the guest pointing at a dead socket.
One-shot execs only inherit the GPU environment while a server for that
workspace is confirmed alive (`envIfRunning`).

---

## 5. Binary provenance, license, and checksums

**This build does not ship the VirGL host binaries.** The three files
(`lib__bin__virgl_test_server__.so`, `lib__lib__libvirglrenderer.so__.so`,
`lib__lib__libepoxy.so__.so`) are absent from `app/src/main/jniLibs/` and from
`app/src/main/jniLibs/BINARY-MANIFEST.md`, so the row renders `UNAVAILABLE`
on every device until a future build bundles them. Consequences:

- No unverified binary is packaged, and no new third-party license or checksum
  entry is introduced by this feature.
- The recorded reason (from the feature's 2026-09 investigation): the Termux
  `virglrenderer-android` build resolved its ANGLE backend through a
  compiled-in Termux path rather than plain soname resolution and could not
  load inside the Linexa app sandbox. Bundling unverifiable-at-runtime
  binaries was rejected rather than weakened.
- A future change that bundles the triplet must add, before merging:
  1. a row in `app/src/main/jniLibs/BINARY-MANIFEST.md` with source package,
     version, build recipe, and full SHA-256 per ABI;
  2. license and corresponding-source entries in `THIRD_PARTY_NOTICES.md`;
  3. a **full** `VirglHostServer.probe` hit in a release APK and an on-device
     render check (guest renderer string) recorded as DEVICE evidence.

The existing bundled native set (PRoot, loader, BusyBox, tar, zstd, tmux, and
their dependency libraries) is unchanged by this feature; its checksums and
16 KiB alignment are recorded in `BINARY-MANIFEST.md` and
`app/src/main/assets/bootstrap-manifest.json`.

---

## 6. Validation status

| Check | Status | Evidence |
|---|---|---|
| Binary probe, command, env, socket path | PASS (JVM) | `VirglHostServerTest` (8 tests) |
| Supervisor lifecycle, fallback, teardown, crash, isolation | PASS (JVM) | `WorkspaceGpuSupervisorTest` (15 tests) |
| Four-state UI display model and wiring | PASS (JVM/source) | `GpuFeatureDisplayTest`, `GpuFeatureWiringSourceTest` |
| Real GPU acceleration on a physical device | NOT TESTED | The 2026-12-24–26 Lab-device validation windows (Xiaomi `2412DPC0AG`, Android 17) did not include a GPU lane; binaries are not bundled, so the shipped configuration correctly reports `UNAVAILABLE` and leaves guests on llvmpipe. The historical 2026-09-01 MT6899/Mali-G720 device verification noted in `VirglHostServer` KDoc predates this build and is not re-claimed here. |

---

## 7. Limitations

- No GPU acceleration ships in this build; the feature is a gated bridge with
  an honest unavailable state.
- No automatic stale-process sweep runs in production: `killStaleServers`
  exists but is intentionally uncalled (matching by argv is not proof of
  ownership).
- There is no Turnip/Zink or direct DRM path; it would require a device-specific
  driver and privileged device access that the app does not have.
- GPU acceleration is independent of Desktop/VNC, which renders on the CPU.

---

## 8. Related documentation

- [`engineering/DEVICE_COMPATIBILITY.md`](../engineering/DEVICE_COMPATIBILITY.md) — tested devices and ABIs
- [`features/HOST_SYSTEM_INFO.md`](./HOST_SYSTEM_INFO.md) — host hardware info surface
- [`features/SECURITY_AND_PERMISSIONS.md`](./SECURITY_AND_PERMISSIONS.md) — workspace access profiles and capability policy
- [`THIRD_PARTY_NOTICES.md`](../../THIRD_PARTY_NOTICES.md) — bundled binary licenses
