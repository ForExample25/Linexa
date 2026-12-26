# Audio Output and Microphone Capture

**Source locations:** `app/src/main/java/com/fem/linexa/service/runtime/features/`
(`AudioBridgeProvisioner.kt`, `WorkspaceAudioSupervisor.kt`, `AudioSink.kt`,
`AudioSource.kt`, `AudioCapture.kt`, `AndroidAudioCapture.kt`, `MicSink.kt`,
`MicBridgeProvisioner.kt`, `WorkspaceMicSupervisor.kt`)

---

## 1. Purpose

Two independent, default-configurable workspace integrations:

| Feature id | Direction | Default | Android permission | Backing API |
|---|---|---|---|---|
| `audio` | Guest → Android playback | On (Recommended/Extended; Off Restricted) | None | `AudioTrack` |
| `mic` | Android → Guest capture | **Off in every profile** | `RECORD_AUDIO` (runtime) | `AudioRecord` |

Each feature has its own FIFO, its own supervisor, its own feature state and
its own toggle. Enabling, disabling, or failing one never starts or stops the
other. They share only `/etc/asound.conf` through a marker-aware writer that
preserves the other direction's FIFO and never overwrites a user-written
configuration.

---

## 2. Wire format and transport

- **Format (pinned once in `AudioBridgeProvisioner`):** signed 16-bit
  little-endian PCM, 48 000 Hz, 2 channels (s16le stereo). It is interpolated
  into both guest configs and read by both Android endpoints, so a mismatch
  cannot silently produce wrong pitch.
- **Transport:** a FIFO inside the workspace rootfs under
  `/var/spool/linexa-audio/`:
  - playback: guest writes `/var/spool/linexa-audio/sink`, host reads;
  - capture: host writes `/var/spool/linexa-audio/source`, guest reads.
  FIFOs provide blocking rendezvous and backpressure, and open no socket or
  port — no other app on the device can connect to either path.
- **Host view:** the same files are resolved relative to the workspace rootfs
  (`var/spool/linexa-audio/{sink,source}`) by the provisioner constants; a test
  pins the two views equal.

---

## 3. Guest routing

### 3.1 ALSA (primary, no package install)

`/etc/asound.conf` is generated with the marker `Linexa audio` and selects a
configuration based on which FIFOs exist at install time:

- **both FIFOs** → `pcm.!default { type asym ... }` with a playback `plug` →
  `file` path writing the sink FIFO and a capture `plug` → `file` path reading
  the capture FIFO via `infile` (ALSA's file plugin capture support), both
  timing against `slave.pcm null`;
- **playback only** → default `plug` → `file` sink device;
- **capture only** → default `plug` → `file` capture device;
- **neither** → Linexa removes its own config.

Rules:

- A pre-existing `/etc/asound.conf` **without** the Linexa marker is never
  overwritten; the installer exits without changes. ALSA then fails
  verification and the feature reports `Conflict` unless PulseAudio is running.
- Uninstalling either direction rewrites the shared config for the direction
  still enabled, or removes the file only when it carries the marker.
- Commands are shell-quoted and idempotent; no command installs packages.

### 3.2 PulseAudio (additive, runtime only)

When a PulseAudio server is already running in the guest (`pactl info`
succeeds), the supervisor wires it at runtime with `pactl` and never edits the
guest's `default.pa` or installs `pulseaudio`:

- playback: `module-pipe-sink` named `linexa`, set as default sink;
- capture: `module-pipe-source` named `linexa_mic`, set as default source.

Unload commands match only Linexa's own module name and argument, and are safe
when `pactl` is absent. The reported mechanisms are the ones actually verified
(`ALSA`, `PulseAudio`).

---

## 4. Android endpoints

### 4.1 Playback (`AudioSink` / `AndroidAudioSink`)

`WorkspaceAudioSupervisor` runs a per-workspace pump that blocks opening the
FIFO reader until a guest writer appears, then streams PCM to `AudioTrack`.
The microphone work did not change the playback path or its state machine.

### 4.2 Capture (`AudioCapture` / `AndroidAudioCapture`)

- `availability()` checks `PackageManager.FEATURE_MICROPHONE` and the
  `RECORD_AUDIO` grant **without** opening the microphone:
  - no hardware → `UNSUPPORTED` (`MicFeatureState.Unsupported`);
  - no grant → `PERMISSION_DENIED` (`MicFeatureState.PermissionDenied`);
  - otherwise → `AVAILABLE`.
- `open()` re-checks permission and hardware and returns `null` rather than
  throwing when refused. The microphone configuration is mono
  `MediaRecorder.AudioSource.MIC`, 48 kHz, `ENCODING_PCM_16BIT`, because most
  Android devices do not guarantee stereo capture from the MIC source.
- `AndroidAudioCaptureStream.read` expands each 16-bit mono sample into
  interleaved left/right samples (`expandMonoToStereo`, pure JVM function) so
  the guest always receives the pinned stereo wire format.
- Closing the stream stops and releases `AudioRecord`; it is never held open
  while no guest reader exists.

---

## 5. Capture lifecycle (`WorkspaceMicSupervisor`)

1. `reconcileMic(ws, enabled = true)`:
   - no active session → `Unavailable`, no guest command;
   - availability not `AVAILABLE` → `PermissionDenied` / `Unsupported`, no
     guest command, no capture opened;
   - creates the FIFO (`prepareCommand`); failure → `Failed`, nothing else
     installed;
   - starts the host pump **before** installing guest routing, then installs
     and verifies ALSA and (if running) PulseAudio;
   - at least one verified mechanism → `Active(mechanisms)`; none → `Conflict`
     (with the FIFO still present);
   - `releaseHostState(ws)` on session stop unblocks a blocked FIFO open by
     opening the read end non-blocking, stops the pump, and closes any live
     capture stream and writer.
2. Pump behavior:
   - blocks opening the FIFO write end until a guest program opens the reader;
   - then opens `AudioRecord`; if capture returns `null`, it closes the writer
     immediately so the guest sees EOF/failure instead of hanging;
   - copies captured PCM into the FIFO; when the reader closes or a write
     fails, both stream and writer are closed and the pump loops to wait for
     the next reader (still enabled), with a short reopen delay;
   - only one pump exists per workspace; repeated enable calls do not create a
     second one; disable removes guest routing, unloads the Pulse source,
     removes the FIFO and stops the pump.

State type: `MicFeatureState` — `Disabled`, `Unavailable`, `Unsupported`,
`PermissionDenied`, `Conflict`, `Active(mechanisms)`, `Failed(reason)`.

The reconciler reports the `mic` component in `WorkspaceHealthRegistry`
(`Active`/`Conflict` → healthy; failures/degradation → degraded) and calls
`releaseHostState` during session teardown.

---

## 6. Permissions and privacy

- Manifest: `RECORD_AUDIO` plus an optional, non-required
  `android.hardware.microphone` feature.
- Off by default in Restricted, Recommended and Extended. Enabling is an
  explicit user action in Workspace → Features; the tab requests
  `RECORD_AUDIO` before persisting the toggle. Denial is classified as not
  granted / denied / permanently denied (settings action) by
  `ui/permissions/MicrophonePermissions.kt`, without a crash or retry loop.
- Entering a workspace or opening the Features tab never asks for permission.
- No recording is persisted on the host; the microphone is open only while a
  guest reader has the FIFO open. The guest controls when recording starts.
- Revoking `RECORD_AUDIO` in Android settings while the feature is enabled
  makes availability report `PERMISSION_DENIED`; the next reconcile removes
  routing without touching the microphone.

---

## 7. Validation status

| Area | Status | Notes |
|---|---|---|
| Provisioner commands/configs, quoting, user-config preservation, shared ALSA coordination | PASS (JVM) | `AudioBridgeProvisionerTest`, `MicBridgeProvisionerTest` |
| Supervisor gating/lifecycle/pump/teardown | PASS (JVM) | `WorkspaceMicSupervisorTest`, `WorkspaceAudioSupervisorTest` |
| Permission/hardware gating and mono→stereo expansion | PASS (Robolectric/JVM) | `AndroidAudioCaptureTest`, `MicrophonePermissionTest` |
| UI permission flow and catalog/policy wiring | PASS (JVM/Compose-lite tests) | `FeaturesTab` tests, `WorkspaceAccessResolverTest`, `CapabilityPolicyRegistryTest`, `FeatureToggleResolutionTest` |
| Real microphone capture on a physical device | **PASS** (device, 2026-12-25 and 2026-12-26) | Lab `com.fem.linexa.lab` `0.3.0-lab` on Xiaomi `2412DPC0AG` (Android 17/SDK 37/arm64), Alpine 3.24.1 workspace. `RECORD_AUDIO` revoked: `PERMISSION_DENIED`, `open()==null`, no FIFO/config created, guest unchanged; granted: `Active(ALSA)`, routing installed, real `AudioRecord` PCM delivered to guest (16,384 bytes, 4-byte stereo aligned, non-zero sample), disable removed FIFO/config. Re-verified on 2026-12-26 (`mic_routing result=PASS`, `mic_guest_capture result=PASS`, `mic_permission_gate result=PASS`). |
| Real playback bridge on a physical device (`AudioSink` → `AudioTrack`, guest FIFO → ALSA) | **PASS (bridge; not acoustically verified)** (device, 2026-12-26) | Debug-only `audio` harness ran on the same Lab build and Alpine workspace: `sink_available=true`, production `AudioSink` accepted a 4,096-byte probe write, `Active(ALSA)` with `/etc/asound.conf` playback `file "/var/spool/linexa-audio/sink"` and no microphone FIFO, guest `dd` wrote 32,768 bytes to the FIFO, disable removed FIFO/config cleanly (`audio_disable result=PASS`). This proves the host sink opened and routed data; audible sound from the physical speaker was not acoustically checked. |
| Audible output from the device speaker | NOT TESTED | No acoustic recording/listening check was performed; the harness verifies `AudioSink`/`AudioTrack` creation and FIFO bytes only. |
| Guest `mkfifo`, ALSA routing and teardown on a real RootFS | **PASS (mic and playback ALSA paths)** | `mkfifo` on app-private rootfs, `/etc/asound.conf` marker, `infile` capture routing, playback `file` routing, guest read/write through the FIFOs, and cleanup all passed on the Alpine workspace above. PulseAudio routing was not exercised on a device (no running PulseAudio server). |
| Android runtime-permission dialog UI | NOT TESTED (device) | Device grant state was toggled with `pm revoke`/`pm grant`; the in-app request/dialog flow is covered by JVM/Robolectric tests only. |

**Device-found bug fixed (2026-12-25):** `PACTL_UNLOAD_SOURCE_COMMAND` and
`PACTL_UNLOAD_SINK_COMMAND` previously ended in `exit 0`, which terminated
`sh -c <uninstallCommand>` before the FIFO and `/etc/asound.conf` cleanup when
`pactl` was absent (observed on the Alpine guest during the first mic test).
Both now use an `if command -v pactl …; fi; true` guard without `exit`.
`PACTL_UNLOAD_SINK_COMMAND` also now unloads only Linexa's own
`module-pipe-sink` whose arguments contain `sink_name=linexa`, instead of
calling `pactl unload-module module-pipe-sink` (which would unload every pipe
sink, including one the user loaded). Shell-execution regression tests
(`uninstallCleanupStillRunsOnAGuestWithoutPactl`) and module-targeting tests
cover both provisioners.

---

## 8. Limitations

- ALSA capture depends on `alsa-lib`'s `file` plugin (built into alsa-lib, no
  package install) and on `mkfifo` working on app-private storage in PRoot;
  if `mkfifo` fails the feature reports `Failed` rather than half-working.
- User-written `/etc/asound.conf` is respected; when the guest has one and
  PulseAudio is not running, capture reports `Conflict` even though the FIFO
  exists.
- PulseAudio integration only activates for an already-running server; Linexa
  never starts or installs PulseAudio.
- Capture is mono at the Android boundary and duplicated to stereo; the right
  channel is a copy of the left, not an independent microphone channel.
- Audio output and microphone are not routed through Android audio focus or
  call/communication modes; they use the default media/mic routes.

---

## 9. Related documentation

- [`features/SECURITY_AND_PERMISSIONS.md`](./SECURITY_AND_PERMISSIONS.md) — workspace access profiles, permission and privacy model
- [`engineering/PERFORMANCE.md`](../engineering/PERFORMANCE.md) — runtime cost notes
