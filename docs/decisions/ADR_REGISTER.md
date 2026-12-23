# Architectural Decision Register

This register records the architectural decisions that shape the current
codebase. Each entry states the decision, why it was made, and what it costs.
It is a reference for maintainers, not a plan: implementation detail lives in
[`architecture/`](../architecture/) and [`features/`](../features/).

---

## 1. Runtime and platform

### ADR-01 — PRoot is the only container backend

**Decision.** Linux userlands run under the vendored PRoot binary through the
single `ContainerRuntime` implementation. There is no chroot, Droidspaces, or
other backend in the tree.

**Rationale.** PRoot performs path translation in userspace and needs no root,
so a stock Android device can install and run a distribution. Root-dependent
backends would introduce a different privilege model, a second lifecycle, and a
separate security and test matrix.

**Consequences.** Workspace isolation is path translation, not kernel namespace
or cgroup isolation: guest processes run as the app's Android UID. Root inside a
workspace is emulated (`-0`), never Android root. Binaries are built for
`arm64-v8a` and `armeabi-v7a` because no x86_64 PRoot is bundled (see ADR-17);
only `arm64-v8a` is the tested release architecture.

### ADR-02 — Vendored Termux terminal modules

**Decision.** The terminal stack is the vendored Apache-2.0
`terminal-emulator` and `terminal-view` modules from termux/termux-app at commit
`5b657c6adf4304e5198951ce815fe0205dcac29c`, including their JNI PTY code.

**Rationale.** A real PTY with full ANSI/VT emulation is central to the product.
The Termux modules provide that behavior under a permissive license, keep the
emulator and view testable in-tree, and avoid a runtime JitPack dependency.

**Consequences.** The modules are maintained in-tree and their Java tests run
through the module's own test task. Upgrading the terminal requires
re-vendoring and re-running the terminal suite.

### ADR-03 — Hilt with KSP

**Decision.** Dependency injection uses Hilt, with KSP for annotation
processing.

**Rationale.** Constructor injection keeps services, view models, and runtime
components testable without service locators. KSP avoids kapt's build cost and
its stability problems on the pinned Kotlin version, while Hilt test support
allows substituting fakes.

**Consequences.** The KSP version tracks Kotlin, and a DI graph change requires a
Hilt compilation pass. Generated code is not checked in.

---

## 2. Data and navigation

### ADR-04 — Room stores workspace metadata as one aggregate row

**Decision.** Room persists one `workspaces` row per workspace.
`WorkspaceMetadata` is both the Room entity and the domain model. The schema is
exported under `app/schemas/`.

**Rationale.** The workspace list and detail screens need typed, observable
state, and a workspace is naturally one metadata aggregate. A single row avoids
join-heavy tables for settings that are always read together. Exporting the
schema makes migrations reviewable and testable.

**Consequences.** Structured settings are stored through type converters and the
`attributes` map. A column change is a schema change and follows ADR-06. The
current database version is 1, so no migration exists yet.

### ADR-05 — Single-activity Navigation Compose shell

**Decision.** One `ComponentActivity` hosts a Navigation Compose graph with
three permanent top-level destinations — Workspaces, Activity, and Settings —
plus nested workspace and settings routes. Tablets at 840 dp width or wider use
a persistent sidebar instead of the bottom bar. The terminal is an overlay
managed by `TerminalDeepLinkBus`, not a navigation destination.

**Rationale.** A real back stack matches Android navigation expectations and
lets nested screens return to their parent. `saveState`/`restoreState`
preserves each tab's scroll position and nested destination. A terminal overlay
stays reachable from any screen without registering a route for every workspace
session.

**Consequences.** Back behavior comes from the navigation stack; there are no
"jump home" shortcuts. Terminal visibility is controlled outside the NavHost.

### ADR-06 — Schema changes require explicit migrations

**Decision.** Every `@Database(version = N)` bump ships a `Migration(N-1, N)`
registered with the database builder, plus the exported `N.json`. Destructive
fallback is never allowed. A schema file that has shipped is never edited or
regenerated.

**Rationale.** A user's database outlives any single build. A missing migration
crashes at open; a destructive fallback silently deletes workspaces. An
exported schema makes both failures visible before release.

**Consequences.** A schema change needs a version bump, a migration, and a
migration test. Adding a column for no functional gain is avoided because it
still costs a migration. The policy is documented in
[`ROOM_MIGRATIONS.md`](../ROOM_MIGRATIONS.md).

---

## 3. Desktop and input

### ADR-07 — Embedded RFB client, WebView mode, and external X11 providers

**Decision.** The Desktop screen has two run modes:

- **VNC** — an in-repo RFB 3.8 client renders a guest X server's framebuffer.
  VNC mode has two backends: X11 (Termux:X11 when both the Android app and the
  guest helper are present, otherwise the guest's own Xvnc) and VNC (direct
  Xvnc).
- **WebView** — an in-app WebView renders a user-configured guest HTTP service.

No X server or VNC client is forked into this repository.

**Rationale.** The RFB client and platform WebView cover framebuffer and
web-based desktops without bundling a large native X server or a remote-desktop
SDK. Using the user's Termux:X11 app when present keeps the preferred X11 path
optional, and Xvnc remains a compatibility path the guest already provides.

**Consequences.** Termux:X11 is an external dependency, not a bundled feature.
VNC geometry is fixed when Xvnc starts; a guest-side resize is followed only
when the server announces it. The client negotiates no cursor pseudo-encoding,
so cursor latency follows frame latency. ZRLE is implemented but offered only
when the workspace opts in.

### ADR-08 — The phantom-process limit is reported, never changed

**Decision.** Settings → Access reads the platform's
`settings_enable_monitor_phantom_procs` value where the setting is readable
(API 34+) and shows monitoring on, off, or unknown. On affected API levels it
offers copy-only `adb` guidance. The app never executes that command or modifies
the setting.

**Rationale.** Android 12+ can kill an app that holds too many child processes.
The monitor is platform-global state that requires `adb` or root to change.
Silently altering it from the app is neither possible with ordinary permissions
nor appropriate without the user's decision. Showing the state and the exact
command keeps the user in control.

**Consequences.** Linexa does not prevent the limit. A desktop session with
Xvnc, sshd, audio, notification and clipboard bridges, a GPU supervisor, and
multiple terminals can approach it. The status is unknown on API 31–33 because
the global setting is not readable there.

---

## 4. Runtime behavior

### ADR-09 — Workspace process attribution uses the tree plus the rootfs path

**Decision.** A workspace's processes are the union of the `ppid` descendant
tree rooted at its known PIDs and every process whose `/proc/<pid>/cmdline`
contains the workspace's absolute rootfs path. PRoot supervisors whose argv
names the rootfs are marked `isRoot` and protected from termination.

**Rationale.** `CONFIG_PROC_CHILDREN` is not available on target kernels, so the
parent map is built from `/proc/*/stat`. A parent walk alone misses a daemon
started outside the tree, a reparented orphan, or a `setsid`-detached process.
PRoot writes the rootfs path into the host argv of every traced exec, which
recovers those processes without merging another workspace.

**Consequences.** A daemon that rewrites its argv may escape live attribution
until the startup sweep. Termination re-reads the PID and `starttime` before
signalling so a recycled PID is not killed.

**Addendum (2026-12-14).** Attribution gains a third source:
the kernel tracer. PRoot is the tracer of every guest process, so
`TracerPid` in `/proc/<pid>/status` still names the PRoot host after a
`setsid`-detached process has reparented to init and left its process group.
`ProcessTreeTerminator` now closes the target set over the tracer relation to
a fixed point before signalling, and again on escalation, while keeping the
same-UID, start-time and self-PID guards: a tracee that is gone, a recycled
PID or a foreign UID is still never signalled. The perimeter stays
conservative: if the PRoot host is killed **before** the membership snapshot,
the kernel clears `TracerPid` and no user-space attribution can find the
tracee. Such a process remains a documented residual risk, recoverable only
by the startup sweep when its argv still names the rootfs. Evidence:
`ProcessTreeTerminatorTest` (detached tracee, tracer cleared after host
death, nested tracers, foreign-UID tracee) and
`WorkspaceStopContainmentTest` (real stop path).

### ADR-10 — Wake locks are opt-in and time-bounded

**Decision.** A workspace may take a `PARTIAL_WAKE_LOCK` only on explicit user
action. A single hold has a hard 60-minute ceiling, enforced by both the
platform timeout and an internal timer. The lock is never acquired
automatically.

**Rationale.** A long guest operation (`apt full-upgrade`, a compile, a large
install) should survive the screen turning off. An unbounded lock would drain
the battery for as long as a session stays open, which can be hours. A hard
ceiling forces a deliberate re-arm instead of hiding that cost.

**Consequences.** Work that runs longer than 60 minutes can be suspended when
the device sleeps. The UI shows the remaining hold time.

### ADR-11 — Typed failures, no fabricated success

**Decision.** Operations that can fail return typed results — `CommandResult`,
`InstallResult`, `FileOpResult`, `WorkspaceStatus.Broken(reason)`. Guest stderr
is preserved when it is actionable. Fail-open applies to presentation state
(an unavailable metric renders as unknown), never to data integrity (a failed
write is a failure).

**Rationale.** A broken runtime must not look like an empty directory, a blank
file, or a successful save. Honest failure states are actionable and prevent
silent data loss.

**Consequences.** Callers handle explicit failure branches. Success is reported
only after the underlying process exits and its exit code is checked. Unknown
values are distinct from zero throughout the UI.

### ADR-12 — UI state uses `collectAsState()`

**Decision.** Compose screens collect view-model `StateFlow`s with
`collectAsState()`. `collectAsStateWithLifecycle()` is not used in production
code.

**Rationale.** With the pinned lifecycle-runtime-compose, Compose UI, and
Navigation versions, `collectAsStateWithLifecycle()` crashes through
`LocalLifecycleOwner` delegation. Plain collection is the app-wide,
reproducible pattern until those dependencies move together.

**Consequences.** A flow stays hot while its screen is backgrounded unless the
producer is gated. Pollers and samplers therefore use explicit
`start`/`stop` or `DisposableEffect` gating. Migrating to lifecycle-aware
collection requires a coordinated dependency bump and a re-test of the affected
screens.

### ADR-13 — Root shell and `sudo` use a separate root-emulated process

**Decision.** A guest `sudo` is a helper script that writes a request into a
workspace-local mailbox under `/tmp`. The app's `RootExecBridge` claims the
request and executes it in a separate PRoot `-0` one-shot process, streams
output, and writes the exit status. Apps → Root shell is an interactive `-0`
PTY rather than a mailbox client.

**Rationale.** PRoot cannot honor setuid from an emulated non-root identity:
`setuid(0)` returns `EPERM`. A setuid binary would either do nothing or lie
about the result, and running the command as the caller would break package
management while appearing to succeed. A separate root-emulated process is the
genuine elevation the runtime already supports.

**Consequences.** The bridge has no stdin or TTY forwarding, so interactive
programs and prompts need Root shell. Commands are capped at 64 KiB, a request
must be claimed within 15 s, and a stopped heartbeat fails after 30 s with exit
code 125. Any guest process that can execute the helper has workspace-level
root emulation; no host privilege is added.

### ADR-14 — PRoot is pinned upstream plus four patches

**Decision.** The vendored PRoot is `termux/proot` tag `v5.1.107.89` with four
patches applied in order:

1. `readlinkat` empty-pathname fix,
2. link2symlink relative-target resolution,
3. ashmem/memfd `<string.h>` include,
4. guest environment filter.

**Rationale.** The tag is the base recorded in the binary provenance. Each patch
fixes a reproduced failure or closes host-environment leakage into the guest.
The patch set is deliberately small and ordered so the corresponding source can
be reconstructed.

**Consequences.** Rebuilding requires the documented toolchain, patch order, and
`ARG_MAX=131072` define. Patch files and the rebuild recipe are part of the
provenance record in `third_party/proot/BUILD-NOTES.md`.

---

## 5. Security and storage

### ADR-15 — VNC passwords are encrypted at rest

**Decision.** A workspace's VNC password is stored in its `attributes` map as an
AES-256-GCM envelope under an Android Keystore key. Legacy plaintext values are
migrated at app start. If the Keystore cannot decrypt a value, the row is marked
unreadable and the desktop refuses to start unauthenticated.

**Rationale.** A password stored in a Room column or preferences would be
readable from a backup or a database dump. Keystore-backed encryption keeps the
key out of app storage and fails closed rather than silently dropping
authentication.

**Consequences.** A restore to a new device leaves the ciphertext unreadable
until the user sets a new password. Encryption failure never falls back to
plaintext. While a desktop runs, the password is also present in memory and in
the guest's `~/.vnc/linexa-vnc-passwd`; a RootFS export includes that file.

---

## 6. Packaging and presentation

### ADR-16 — `HavenDim` and `Spacing` are the active token scales

**Decision.** Haven components take radii, rhythm, and control sizes from
`HavenDim`; layout spacing uses the 4-dp `Dimens.Spacing` scale. New UI uses the
Haven component layer. `Dimens.Corners` and `Dimens.Elevation` remain declared
but have no call sites.

**Rationale.** Two shape vocabularies would drift. Haven components already
consume `HavenDim`, and HAVEN expresses depth with tone steps and hairlines, so
a separate elevation scale is unnecessary. The 4-dp spacing grid keeps dense
technical layouts consistent.

**Consequences.** `Dimens.Corners`/`Elevation` are unused and must not become a
third scale. Inline `.dp` values still exist in older screens.

### ADR-17 — Native programs are vendored jniLibs with remapped names

**Decision.** PRoot, BusyBox, GNU tar, Zstandard, tmux, the loader, and their
dependencies are vendored in `app/src/main/jniLibs/` for `arm64-v8a` and
`armeabi-v7a`. They use `lib__*__.so` file names, are packaged with
`useLegacyPackaging = true`, and are remapped to friendly names under
`{filesDir}/bootstrap/{bin,lib}` at runtime.

**Rationale.** AGP auto-packages only `lib*.so` entries. Static executables
therefore need the naming shim, and `nativeLibraryDir` is the only location the
app can execute from under its SELinux label. App-private bootstrap paths keep
the runtime writable and independent of external storage.

**Consequences.** No x86_64 PRoot exists, so x86_64 emulators cannot launch a
workspace. The APK carries every bundled binary. Adding a binary requires a
manifest entry, attribution, and a bootstrap mapping.

### ADR-18 — Layout is always LTR; only text is bidi (superseded)

**Status: superseded by ADR-38 (2026-12-06).** The historical decision is kept
below so the reversal and its reasons are auditable; it is not current policy.

**Decision (historical).** The application chrome is laid out left-to-right in every
language. `android:supportsRtl` is `false`, `AppLocale.localizedContext` applies
the selected locale and then forces `Configuration.setLayoutDirection(Locale.ROOT)`,
and the root composition provides `LocalLayoutDirection = LayoutDirection.Ltr`
unconditionally. Persian text direction is not overridden: prose styles leave
`TextDirection.Unspecified`, so Android's first-strong bidi heuristic renders
Persian runs RTL inside the LTR layout.

**Rationale.** The interface is designed as one LTR structure; mirroring rows,
toolbars, navigation, padding, and icons for Persian creates layout defects and
visual drift without improving Persian text. Locale should select resources and
text, not rearrange the workspace UI. Text bidi is a separate concern and must
remain correct for readability.

**Consequences.** No screen may derive `LocalLayoutDirection` from the selected
language or provide its own layout direction. Persian prose still aligns and
orders itself by its own bidi base direction inside LTR containers. Technical
styles continue to pin `TextDirection.Ltr`. Changing this policy requires
updating the manifest, `AppLocale.localizedContext`, the root provider, and the
source guards together; see
[`../design/ACCESSIBILITY_AND_LOCALIZATION.md`](../design/ACCESSIBILITY_AND_LOCALIZATION.md)
§4.2.1.

---

## 7. Security and reliability decisions (2026-11)

These decisions record the engineering choices made for file access,
packaging, security and reliability. Each entry states what was chosen, what
was rejected, and what remains open.

### ADR-19 — Read-only host fast path for the file manager

**Decision.** `WorkspaceFileManagerImpl` answers `list`, `read`, `stat`,
`exists` and regular-file `size` directly from the workspace rootfs through
`HostFileAccess`; every mutation and every path under a PRoot bind mount
(`/dev`, `/proc`, `/sys`, `/run`, `/mnt/shared`, `linexa.launch.bindMounts`)
still goes through the guest. Guest-absolute symlinks are re-anchored at the
rootfs, relative links and `..` are resolved component-by-component with
`NOFOLLOW`, and expansion is bounded at 40 hops.

**Rationale.** PRoot launches measured hundreds of milliseconds. A persistent guest
file agent was rejected: The
rootfs is app-private, so NIO is both faster and sufficient. it adds a protocol, a lifecycle and a second security surface for a read path
that does not need guest semantics.

**Consequences.** Host and guest can disagree under a bind mount, so those
prefixes are explicitly excluded and fall back to exec. The resolver is a
TOCTOU-sensitive read path; it never writes, and mutations remain on the guest.
Tests pin absolute/relative symlink escapes, cycles and `..` clamping.

### ADR-20 — CI overrides the constrained Gradle profile

**Decision.** `gradle.properties` keeps the 4 GB Termux profile (one worker, no
daemon, 1.5 GB heap). CI and the release workflow override it with
`--parallel --max-workers=4`, a daemon and `-Xmx3g`.

**Rationale.** The local constraint is real, but CI runners are larger.
Changing the committed profile would risk OOM on the maintainer's device;
overriding in the workflow keeps both environments honest.

**Consequences.** A CI failure caused by memory now points at the workflow
override, not at the local profile. Clean-build timing should be recorded when
the runner changes.

### ADR-21 — Keep MANAGE_EXTERNAL_STORAGE, document the Play declaration

**Decision.** The permission stays, gated behind the explicit "All files
access" opt-in. The app continues to expose SAF and the app-specific shared
folder for users who do not opt in.

**Rationale.** The direct-storage browser is a shipped feature that SAF
does not replace for arbitrary paths. Removing the permission would regress it.
The risk is a Play review requirement, not a runtime defect.

**Consequences.** Publishing to Play requires the All files access declaration
and review. If the feature is ever removed, the permission, the settings row,
the file-manager host mode and this ADR must be removed together.

### ADR-22 — Universal APK stays the default; ABI splits are opt-in

**Decision.** The release artifact remains `app-release.apk` (universal) and the
AAB remains the Play artifact. `-Plinexa.abiSplits=true` enables per-ABI APKs
with a universal fallback for GitHub distribution.

**Rationale.** Many docs and release steps name `app-release.apk`; the
AAB already gives Play per-ABI delivery. A property keeps the smaller artifacts
available without breaking the documented pipeline.

**Consequences.** The default GitHub APK still carries both ABIs. Maintainers
who enable splits must upload the per-ABI files and keep the universal one for
older devices.

### ADR-23 — No certificate pinning; rely on signatures and digests

**Decision.** Update and distro downloads keep the platform trust store. APK
updates are verified by Android's package signature check; archives use
published SHA-256 where available and the explicit unverified-import consent otherwise.

**Rationale.** Pinning GitHub or rotating distro CDNs without a backup
pin creates a self-inflicted outage, and the update path already has a stronger
end-to-end check (the signing certificate). A pin would only defend metadata
confidentiality, which is not sensitive here.

**Consequences.** A compromised CA can observe or block update metadata, but
cannot install an APK signed by a different key. Revisit only if a stable,
backup-pinned endpoint becomes a hard requirement.

### ADR-24 — Keep the existing release key identity

**Decision.** The `CN=Linexa, OU=Development` key remains the update key. Play
distribution, if it happens, enrolls Play App Signing and documents this key as
the upload key; it is never regenerated.

**Rationale.** Regenerating would break updates for every installed
beta. The organizational unit is cosmetic; continuity is not.

**Consequences.** Play Console must show the expected upload certificate. This
is a documentation/process task, not a code change.

### ADR-25 — Root bridge session token and tight control-directory modes

**Decision.** Every bridge start generates a UUID token, writes it in the
marker, and requires each request to echo it. The control directory is 0700 and
the marker/heartbeat are 0600.

**Rationale.** The guest runs as the app uid, so a token cannot stop
a hostile same-uid process that can read the marker. It does reject requests
from a previous bridge session, hand-crafted directories and stale mailboxes,
which is the replay/stranger case the mailbox actually exposes. The real
boundary remains: the app validates a real child of the rootfs `/tmp` and the
app — not the guest — executes the command.

**Consequences.** The guest helper must read the marker token; an old helper
without that step is rejected loudly. This is documented in
`docs/features/ROOT_SHELL_AND_SUDO.md`. A true authorization boundary would
require a different uid or a kernel primitive PRoot does not provide.

### ADR-26 — Vendored terminal modules stay Java

**Decision.** `terminal-emulator` and `terminal-view` remain the pinned
upstream Java sources. Security fixes are small patches against the pinned
commit; no Kotlin conversion.

**Rationale.** The JNI bindings depend on exact class names and the
upstream tests are the compatibility contract. A rewrite adds risk with no user
benefit.

**Consequences.** No Kotlin null-safety in that subsystem. Provenance, the
upstream commit and the library hash pin are the maintenance tools.

### ADR-27 — Seeded fuzz smoke tests in CI, Jazzer deferred

**Decision.** Archive entry classification, the symlink guard and the ZRLE
decoder run deterministic seeded fuzz smoke tests in the JVM suite. A
coverage-guided Jazzer campaign is not wired into CI.

**Rationale.** The property that matters for untrusted input is
"no unexpected throw, hang or out-of-bounds write", and a bounded seeded corpus
pins that in every existing test run. Jazzer needs a separate toolchain and a
time budget that the current single-runner CI does not have.

**Consequences.** The corpus is a regression net, not a discovery engine. A
future Jazzer job can reuse the same entry points and seeds.

### ADR-28 — Structural refactors and toolchain upgrades are staged, not rushed

**Decision.** Baseline profiling/macrobenchmarks, god-class and module splits,
single-pass extraction, a coverage gate, an AGP/Gradle upgrade and hardened PID
parsing remain open for a future release.

**Rationale.** Each is a multi-day structural change whose verification needs
benchmarks and a device matrix that are not yet in place. Doing them together
with the security fixes would make a regression impossible to attribute and
would risk the installable-app constraint.

**Consequences.** These items remain documented limitations; none is silently
dropped or claimed complete.

---

## 8. Feature decisions (2026-12)

### ADR-30 — Pending app operations live in the `app.pending` workspace attribute

**Decision.** A catalog install/uninstall writes a small JSON marker under the
workspace attribute `app.pending` before the guest package command starts:

```json
{"<appId>": {"op": "install|remove", "since": <epoch-ms>}}
```

The marker is removed on every terminal path (installed, removed, failed,
cancelled). A process death skips that removal, which is what makes the marker
an interruption signal: startup reconciliation reports it, the launcher maps it
to `AppState.Interrupted`, and the authoritative install probe clears it after
completing. Markers are never used to run a package command automatically.

**Rationale.** `PackageOperationJournal` is a rootfs file journal for package
manager invocations. It has no queryable app id, cannot clear one app's marker
after that app's probe resolves, and is tied to crash recovery of dpkg state
rather than per-app UI state. Workspace attributes, by contrast, are durable in
Room, transactional, observable through `observeById`, and merge atomically via
`WorkspaceRepository.mutate`; two jobs finishing at once therefore remove only
their own app's entry. The attribute key is non-secret, so the repository's
secret codec passes it through, and the JSON is small enough to rewrite on each
job transition.

**Consequences.** Each job start/end performs one workspace-row write, so marker
persistence is deliberately fail-open: a row that cannot be written is logged
but never blocks the package operation. Corrupt or unknown entries parse as no
marker instead of crashing startup. The probe's clear is guarded by the probe's
start timestamp so a job that begins while a probe is in flight keeps its
marker. Startup ordering places `AppInstallRecoveryManager.reconcileAll()` after
the package-journal recovery so both sources agree before the UI observes state.

Alternatives rejected: per-app keys (`app.<id>.pending`) would multiply keys and
make one atomic rewrite harder; extending the package journal would couple UI
state to a file format that has no app identity.

**Addendum — `Running` is derived, never persisted.** The terminal
identity registry records which app opened a terminal; `WorkspaceTerminalManager`
owns the terminal's real lifecycle. `AppRunningTracker` joins the two and counts
only `Starting`/`Running`; `Stopping`, `Stopped`, `Error` and an absent state drop
the app back to its measured state. When one app owns several live terminals the
representative is a `Running` terminal before a `Starting` one, then the smallest
terminal id. In `AppStates.map` a live terminal outranks a *finished* install or
uninstall job result: the finished job is history, the process is current. This
is also why an app restart cannot resurrect `Running` unless a terminal is
actually alive.

**Addendum — an update writes no pending marker.** `op` stays
`install|remove`: an update leaves the app installed, so after process death
the authoritative question is still "what does the install-state probe see?",
not "did an update finish?". Writing `install` would make startup report a
healthy app as interrupted; writing a new `update` operation would widen the
durable marker format for a state the probe already answers. The update job
records its measured versions only in `JobState`, and a failed or cancelled
update keeps the measured installed state intact for the same reason. If a
future update can leave the app uninstalled, it must reuse the existing
`install` marker rather than invent a third operation.

---

### ADR-31 — Catalog schema v2 is additive; v1 files keep their exact behavior

**Decision.** `linexa_quick_commands.schema_version` becomes `1 | 2`.
Schema v2 adds four optional, APPLICATION-only keys — `meta`,
`prerequisites`, `data_paths`, `variants` — and nothing else. A v2
application may omit `children` only when a non-empty `variants` mapping
supplies its commands. `QuickCommandsCatalog.SUPPORTED_SCHEMA_VERSIONS` is the
single set `{1, 2}`, and the parser selects stricter v1 or extended v2 rules
from the file's declared version.

v1 files are not migrated: they keep the same accepted keys, the same
messages for skipped nodes, and the same resolved tree. Any v2 key in a v1
file is an unknown key and rejects that node. The shipped catalog was v1 until
the variant migration deliberately rewrote it; since 2026-12-07 it is
schema v2, with standard applications variants-only and 7 custom-action apps
keeping explicit `children`.

Unknown keys are always rejected. The v2 sub-vocabularies are closed:
`kind` is `cli|gui|service`, `requires` is
`network|account|desktop|gpu|storage`, `libc` is `glibc|musl`, `arch` is
`aarch64` only (the tested release architecture), and variant managers are
`apt|apk|dnf|pacman`. `size_estimate_mb` is accepted only as a positive finite
number; `null` means "not measured", never zero or a guess.

**Rationale.** The 100 KB catalog and the App Launcher both consume this file;
a schema bump must not turn a v1 file into a partially understood tree. A
strict version switch keeps v1 byte-for-byte behavior while letting new
metadata be adopted entry by entry. Per-application failure remains local: a
malformed `meta`/variant skips that application (first failure wins) and its
siblings survive. A malformed variant rejects the whole application rather
than falling back to another package manager's command, because a silent
fallback would run the wrong install command.

**Backward compatibility.** An older build that understands only v1 rejects
the whole v2 file as an unsupported schema. That is the intended fail-soft
path: `QuickCommandsCatalogLoader` logs the reason and returns `null`, so the
Commands screen renders without built-ins and without a crash. The alternative
(ignore the version and try to parse) could run v2-shaped data through v1
rules and drop fields silently.

**Consequences.** Schema parsing, metadata wiring, variant resolution,
prerequisite checks and the catalog rewrite consume these fields. The
prerequisite manager is the first runtime consumer: `LauncherApp` carries `prerequisites`, and
`AppPrerequisiteManager` maps each logical name (`nodejs>=18`, `npm`) to a
reviewed package per manager family and installs missing ones before the
app's own command. The catalog text is never interpolated into a shell
command; an unmapped name or unknown manager refuses the install. `QuickCommandNode`
gains trailing defaults, so existing positional constructors and resolvers
keep compiling, and version-rule `copy` preserves the new fields. No new
required field exists for a v1 entry, and the loader remains the only reader.

---

### ADR-32 — "Stop app" means closing its terminal; there is no separate SIGTERM action

**Decision.** The App Launcher has no "Stop app" action, and one must not be
added. The only way to stop something an app started is the terminal window's
own **Close terminal** action (with confirmation when a foreground process is
running). A future **Restart app** action means, literally:
close the app's representative terminal, wait for the terminal to leave
`Starting`/`Running`, then run the ordinary launch path again. It is a
close-then-launch design. It never scans the process table and signals a pid or
a name.

**Context.** An app launch is a *terminal launch*: `AppLauncherViewModel.launch`
opens a PTY, records the catalog identity for that `(workspaceId, terminalId)`,
and writes the app's command into it. The process the user calls "the app" is a
PRoot tracee below that PTY child. There is no host-side handle addressed by
`appId`; the identity registry is UI metadata, not a process owner. A reliable
SIGTERM would have to find the right guest process among reparented children,
package-manager subprocesses, and optional tmux sessions — and a pid reused
after the fact would signal an unrelated process.

**Why closing the terminal is the honest boundary.** `WorkspaceTerminalManager.
closeTerminal` → `PRootContainerRuntime.closeTerminal` snapshots and terminates
the PTY component tree before destroying the pty (`ProcessTreeTerminator`), so
closing a normal terminal genuinely ends its guest command. `AppRunningTracker`
then drops the app from `Running` because no terminal is `Starting`/`Running`.
That is the whole stop mechanism; no extra state or shutdown protocol exists.

**The tmux caveat, stated rather than hidden.** With
`feature.terminal.persistence` enabled, the PTY child is a tmux client. Closing
the terminal window detaches that client while the guest tmux session may keep
the app running. Since "Close terminal" can therefore leave the process alive,
labeling the same action "Stop" would be a lie in exactly the configuration
where the distinction matters. Closing the workspace or ending the tmux session
is the actual stop in that mode.

**Consequences.**

- "Stop workspace" (runtime teardown), "Stop installation" (package job
  cancellation), and the notification's "Stop" (foreground service) keep their
  existing meanings; none of them is an app-level stop and none is renamed.
- The tile/menu must never grow a Stop/Restart item; any future Restart must be
  implemented as close-then-launch, not as a signal.
- A detached tmux session is not represented as `Running` (no live terminal),
  so the UI can under-report a persisted app. The fix is the honest close/
  restart affordance, not persisting a guessed "running" flag.

Alternatives rejected: `killall <app>` (name collisions, kills unrelated guest
work), signaling the PRoot host child by pid (the guest command is a tracee,
not the child), and keeping a hidden "Stop" that merely calls `closeTerminal`
(identical behavior, false label — and wrong under tmux persistence).

### ADR-38 — Locale-driven layout direction; embedded-Linux surfaces are scoped LTR islands

**Decision.** Layout direction follows the selected application language.
Persian (`fa`) and Arabic (`ar`) are the shipped right-to-left languages and
get a genuinely mirrored interface; English, Simplified Chinese, Hindi,
Russian, German, French, Spanish, Portuguese and Japanese stay LTR.
`android:supportsRtl` is `true`, `AppLocale.localizedContext` applies
`setLayoutDirection(locale)`, and the root composition derives
`LocalLayoutDirection` once from
`AppLocale.layoutDirectionFor(effectiveLanguage)`. Terminal, host shell/command
bar, code editor, diagnostics, path segments, VNC framebuffers and remote web
desktops re-provide `LocalLayoutDirection = Ltr` for their own subtree through
`EmbeddedLinuxSurface`; the raw `TerminalView` also pins
`View.LAYOUT_DIRECTION_LTR`. Direction-bearing icons mirror through
`Modifier.mirrorInRtl()`; semantic icons do not. Draw-phase geometry and
swipe/push transitions express themselves in reading order.

**Rationale.** Persian readers expect navigation, bars, forms, lists and
dialogs to start from the right; keeping only text bidi while pinning the
structure LTR makes the interface feel like an English app with Persian text.
Mirroring is safe because the layout is already built on logical `Start`/`End`.
Technical surfaces are the exception: reversing glyph columns, cursor columns,
path order, pointer coordinates or remote pixels would be wrong, not localized.
A subtree-scoped island keeps that exception local and testable.

**Consequences.**

- A new RTL language must be added to `AppLocale.layoutDirectionFor` and to
  `RtlArchitectureSourceTest`; screens must never invent their own direction.
- No screen or resource may add a global LTR override, `setLayoutDirection(Locale.ROOT)`,
  or `android:layoutDirection`/`android:textDirection`.
- New technical surfaces that need LTR must use `EmbeddedLinuxSurface` and be
  added to the regression test; a second hardcoded provider fails the suite.
- On-device Persian RTL review (including IME and VNC pointer input) remains a
  release gate; structural tests cannot prove visual quality.

See [`../design/ACCESSIBILITY_AND_LOCALIZATION.md`](../design/ACCESSIBILITY_AND_LOCALIZATION.md)
§4.2.1 for the full record.

---

## 8A. Workspace permission profiles and Android capability bridge (2026-12)

ADR-40, ADR-41 and ADR-42 are **accepted**: the install confirmation card
selects a profile, creation persists it through the codec in the same row
insert, and the existing feature readers (workspace UI, launch reconciler,
runtime Shared Storage/GPU) resolve through the profile-aware resolver. ADR-43
is **accepted**: one `WorkspaceLaunchPolicy` is built per launch and consumed
by all five PRoot launch paths, with a closed-allowlist bind validator. The
`Permissions & Integrations` UI and the notification permission adapter are
implemented. ADR-46 is **accepted for its grant-lifecycle scope**: grant
persistence, runtime authority, ancestry enforcement and the SAF grant
lifecycle are implementation-complete, but the mirror/sync engine, PRoot bind
integration, uploads and UI are not implemented, so the shared-folder
capability remains **partial**. A profile-editing UI is also not implemented,
so ADR-39, ADR-44 and ADR-45 remain **proposed** until implemented and
verified.

### ADR-39 — PRoot stays the only runtime; no per-workspace network isolation is claimed

**Status: Proposed.**

**Decision.** Workspace access profiles restrict Linexa's integrations. They do
not introduce a second runtime, a kernel boundary, or a network namespace. The
network is shared with the host, and the UI says so. `VpnService`, proxies and
APT proxy settings are not presented as per-workspace isolation.

**Rationale.** Every workspace shares the app's Android UID and the host network
stack. A per-workspace VPN cannot separate workspaces that share a UID, and a
proxy is advisory. PRoot needs no root or kernel change and already covers
every launch path; a second backend would double the lifecycle and security
matrix for no proven benefit.

**Consequences.** No `network` toggle. `Restricted` does not claim to block the
internet. Real per-workspace network control is out of scope unless a
genuinely enforceable mechanism is found and tested.

### ADR-40 — The profile is a default layer; the existing feature toggle is the explicit permission

**Status: Accepted.** The resolver, the non-destructive `planProfileChange`
model and profile-aware readers are implemented; a profile-change UI and
confirmation dialog are not implemented yet.

**Decision.** Capabilities split into two governance modes. A
**toggle-backed** capability uses the persisted `featureToggles[id]` as the
user's explicit decision; the profile supplies only the default, and an
explicit `false` or `true` wins. A **profile-policy** capability has no
per-workspace toggle and is gated by the profile itself (v1: only
`custom_bind_mounts`). Linexa does not add a second "allowed" switch beside the
existing "enabled" switch, and never renders an unsupported capability as a
switch.

**Rationale.** Two switches with near-identical meaning create two sources of
truth and an endless stream of "which one wins?" bugs. The existing toggle
already has a real backend, a persisted value and a supervisor. The resolver
distinguishes profile defaults from persisted overrides because they are two
input maps, not because they need two UI controls. Keeping the profile as a
live default (rather than copying it into the toggle map at creation) is what
lets a later profile change preserve the user's manual choices.

**Consequences.** `Custom` is derived (an explicit value differs from the
profile default), not stored. An explicit `false` always beats a profile
`true`; an explicit `true` beats a profile `false` for a toggle-backed
capability and is shown as `Custom`, not as a denial. A non-Legacy workspace
persists only explicit overrides; creating it does not copy profile defaults
into `featureToggles`. Changing the profile replaces the default layer only,
preserves explicit overrides, requires a diff-and-confirm dialog, and offers a
separate explicit reset-to-defaults action; declining changes nothing.
Android authorization and device support are gates that can only subtract.
Desktop remains capability-driven: the profile neither hides an existing
desktop nor creates one, and its toggle does not by itself make the workspace
`Custom`.

### ADR-41 — Access policy is stored versioned in `attributes`; no Room column

**Status: Accepted.** The codec, its pure tests, repository writes and profile
selection at creation are implemented.

**Decision.** Persist `linexa.access.schema` and `linexa.access.profile` in
`WorkspaceMetadata.attributes` through the merge-preserving repository API. No
schema version bump, migration, or new column.

**Rationale.** The database is version 1 with no migration; a column change
costs a migration and a frozen schema file for no functional gain. `attributes`
is the established extension surface for structured per-workspace facts
(`FeatureSettings`, `NetworkSettings`, `WorkspaceCapabilities`, install source).

**Consequences.** Reads are total and fail-safe: unknown/absent schema or
profile resolves to `Legacy`. Writes must use `updateAttributes`/`mutate`, not a
stale whole-row `update`. Secrets never go in these keys. A future schema change
is versioned under `linexa.access.schema`.

### ADR-42 — Existing workspaces resolve as `Legacy`; no implicit access change

**Status: Accepted.** The `Legacy` resolution path is implemented; no existing
workspace row is rewritten or migrated.

**Decision.** A workspace without a profile resolves to `Legacy`, which
reproduces the current built-in-defaults + persisted-toggle behaviour exactly.
No workspace is silently migrated to `Recommended` or `Extended`.

**Rationale.** A permission feature that changes the effective access of
existing workspaces on upgrade is a security and trust failure. The profile is
a new concept; it cannot retroactively claim a choice the user never made.

**Consequences.** `Legacy` is a first-class state with a UI badge and a path to
choose a profile. Background import/download paths also default to `Legacy`
unless a user chose otherwise. The first run of a new install may offer a
profile; old workspaces are never blocked.

### ADR-43 — One launch policy; required Runtime binds are not permissions

**Status: Accepted.**

**Decision.** All PRoot launch construction goes through one
`WorkspaceLaunchPolicy`. Required binds (`/dev`, `/proc`, `/sys`, fd binds,
`/dev/shm`, `/run`, `/proc` snapshots) stay unconditional. Optional binds
(shared storage, `config.yaml` mounts) are policy-gated, canonicalised and
allowlisted; a bind that resolves into a denied path is dropped and reported.

**Rationale.** Five independent launch sites let a policy be bypassed by
forgetting one. Removing required binds to look "restricted" breaks Debian,
package managers, PTYs and daemons. Previously, `config.yaml` bind mounts
were an unvalidated host-exposure vector (a rootfs archive could request the
app data dir).

**Consequences.** A new capability that affects argv is a
`WORKSPACE_RESTART` change. A denied bind is visible in diagnostics, never
silently replaced. Tests pin the required bind set and the deny-list. The
implementation is `service/runtime/policy/` (`WorkspaceLaunchPolicy`,
`WorkspaceLaunchPolicyFactory`, `BindPathPolicy`, `LaunchDiagnostic`); the
probe and installer smoke test consume the same policy, and the only host root
a custom bind may use is the app-owned shared subtree. This is argv-level
enforcement, not a kernel boundary.

**Addendum (2026-12-14).** One more required bind is
emitted, and it is a *mask*, not a new host exposure:
`{rootfs}/run/.linexa/sys-empty/power_supply:/sys/class/power_supply`,
placed after `-b /sys` so the longer guest path wins. jammy's btop 1.2.3
probes every power-supply entry and aborts when `opendir` is denied; the
`/sys` bind exposes the path, but the Android app UID cannot read it. The
empty rootfs-owned directory makes the guest answer "no battery" honestly
instead of failing to start. It grants no permission and exposes no host
data — it removes data from the guest view. Fail-open: if the mask directory
cannot be prepared (read-only rootfs, a file where the directory belongs),
the bind is omitted and the previous behavior is kept. Tests:
`PRootLauncherSysPowerSupplyMaskTest`.

### ADR-44 — Capability bridges use a per-workspace file mailbox, not a network port

**Status: Proposed.**

**Decision.** New capability bridges use a versioned, per-workspace mailbox
inside the rootfs (request/response files, a session token, a heartbeat, size
and rate limits), modelled on `RootExecProtocol`. An AF_UNIX socket inside the
rootfs remains an option only if a measured need proves the mailbox
insufficient.

**Rationale.** Three existing bridges are file-based and tested; the root-exec
mailbox already defines claim/heartbeat/status semantics. Nothing listens on a
network interface, and no loopback assumption is needed. The GPU path proves
AF_UNIX works, but it adds a listener lifecycle and cleanup races for no
required throughput.

**Consequences.** The token is a stale-session/replay guard, not an
authorization boundary against a hostile guest (the guest can read the marker).
Every workspace must delete its mailbox and token on stop; a crash leaves a
stale heartbeat that the guest treats as a dead bridge.

### ADR-45 — Bluetooth and Location are CLI-first and feasibility-gated; Camera and USB are unsupported

**Status: Proposed.**

**Decision.** Bluetooth and Location, if implemented, expose a small
Linexa-specific CLI to the guest. They do not promise native BlueZ/HCI, rfkill,
netlink, D-Bus Geoclue, or full Linux application compatibility. Camera and USB
are `UNSUPPORTED` unless a future feasibility check proves a userspace path.

**Rationale.** An Android app cannot provide kernel Bluetooth/netlink or a
camera device node without root/kernel support. A CLI that maps a narrow set of
Android APIs is honest and testable; a D-Bus compatibility claim would be a
large, unverifiable promise. Earlier proposals rejected Bluetooth/Camera
outright; this ADR keeps that outcome unless a feasibility gate passes.

**Consequences.** No toggle is shown before the gate passes. Scan, connect and
advertise are separate Android permissions and separate capability ids.
Background behavior may be restricted; foreground-only is the default.
Unsupported devices show `Unsupported`, not a broken switch.

### ADR-46 — SAF folders use sync-based access through an app-private mirror; no read-only mode and no Linux-facing RPC

**Status: Accepted for the grant-lifecycle scope; implementation partial.**
Grant persistence, runtime provider authority and ancestry enforcement, plus
the SAF grant lifecycle (picker contract, persisted read+write permission,
add/reconcile/revoke/remove), are implementation-complete and JVM-tested. The
mirror/sync engine, `/mnt/grants` PRoot binds, uploads, conflict execution,
picker UI connection and final UI are **not implemented**; device acceptance
is pending, so the shared-folder capability is **partial**.

**Decision.** Grant access uses an Android SAF tree
selected with `ACTION_OPEN_DOCUMENT_TREE` is persisted as a typed grant,
mirrored into `{filesDir}/grants/{workspaceId}/{grantId}/data`, and bound into
PRoot at `/mnt/grants/<slug>`. The capability is **sync-based folder access**,
not a read-only or transparent read-write filesystem. The SAF URI is never
treated as a filesystem path and is never bound.

The only mode requests read **and** write; a grant that returns only read is
rejected, with no silent downgrade and no read-only fallback. The guest may
read, create and modify files in the local copy. Guest deletions and renames
are **not propagated** to Android. Renames appear as new documents, and a
deleted file returns on the next pull. Uploads use staged documents, a
persisted journal and a three-way baseline so a newer Android version is never
silently overwritten; a conflict becomes a visible conflict copy. Uploads run
only on explicit **Upload changes**, after a stability check. Workspace stop,
backgrounding, process death, shutdown and every lifecycle transition preserve
pending changes and never upload; there is no implicit upload queue. Pulls run
on add, start, a 60-second tick and explicit **Get latest**. Pending changes
are derived from the durable mirror and shown on the next visit. Read-only
support is deferred entirely; a local mirror whose changes are
discarded is not read-only, and strict guest-write rejection would require a
PRoot read-only policy, FUSE or a different UID, all outside this phase and
not to be spiked here.

Folder grants are sub-resources of the existing `SHARED_STORAGE` capability:
there is no new capability-id registry, no profile-created grant, and
`custom_bind_mounts` remains a separate `PROFILE_POLICY` capability. Grants
live in the versioned `linexa.storage.grants.v1` workspace attribute; no Room
migration is made. A tree is identified canonically by
`(authority, treeDocumentId)`, never by a `content://` string prefix. Duplicate,
nested and overlapping trees are rejected across all workspaces in every
persisted state; provider ancestry that cannot prove disjointness fails closed
with `OVERLAP_UNVERIFIABLE`, and mixing provider authorities with existing
grants is rejected with `PROVIDER_MIX_UNSUPPORTED`, so v1 may use one provider
authority at a time. The provisional limits are 8 grants per workspace,
256 MiB per file, 2 GiB per grant and 20,000 entries, inside a **4 GiB
per-workspace mirror ledger** covering active mirrors, quarantine,
manifest/journal and local temporary files; both the ledger and actual free
space are preflighted, and nothing is evicted or deleted. Quarantined mirrors
are retained until explicit Remove, count toward the ledger, and never expire
automatically. Provider-side staged documents are journaled separately and not
counted in the app-private ledger. `BindPathPolicy` keeps its `config.yaml`
allowlist exactly as it is and gains a separate exact-root validator for grant
mirrors. No TCP/localhost bridge, FUSE daemon, generic filesystem server, new
runtime, broad storage permission or `MANAGE_EXTERNAL_STORAGE` request is
introduced. SAF URIs, document ids and host paths are redacted from logs,
diagnostics and health.

**Rationale.** A `DocumentsProvider`/on-demand RPC would need a guest-side
filesystem transport that PRoot cannot provide without FUSE or a custom
server; that is a larger, network-shaped surface with no proven benefit. The
project already has a proven pattern: an app-private directory bound into
PRoot, like the existing shared folder. Mirroring reuses that mechanism, makes
the SAF grant revocable independently, and keeps all provider access in the
app. The exact-root validator avoids widening the closed `config.yaml`
allowlist to the whole app-private tree. Naming the capability "sync access"
and refusing to propagate deletion or rename avoids promising POSIX behaviour
the SAF transport cannot deliver. Explicit-only upload prevents a stop or a
crash from silently replacing user documents; a shared 4 GiB ledger prevents
quarantine or several grants from overcommitting storage; strict overlap and
provider checks prevent the same documents from being exposed twice.

**Consequences.** The mirror is a copy, not the original; sync is not
real-time; guest deletions and renames do not reach Android; provider metadata
and large files are best-effort with explicit limits; uploads can leave a
reserved `.linexa-tmp-*` document and a journal after a crash until recovery.
Pending changes survive stop and process death but wait for an explicit
upload. The full design requires revocation to increment the grant generation
first, so no new bind, operation, pull or upload starts and a stale in-flight
result cannot commit; the mirror is then quarantined and retained until Remove,
consuming the 4 GiB budget. In the accepted grant-lifecycle scope the generation
guard exists in memory, revocation releases the persisted permission and marks
the record `REVOKED`, and the bind/sync consumers are deferred. Quarantine
cannot close a guest file descriptor or mapping that was
already open, so revocation guarantees no new access, not termination of an
existing handle; that PRoot limitation is stated in the security docs and must
be repeated in the UI when the deferred stage lands.
A workspace can be blocked from adding a grant when ancestry cannot be verified
or quarantine fills the budget; the UI explains why. The practical v1 result
may be one SAF provider authority at a time. The mirror, journal and quarantine
must be excluded from backup/device transfer. The guest can read its own mirror
(and, after a PRoot escape, anything the app UID can read); PRoot remains not a
sandbox. The sync-access UI and docs must say "Sync access", list supported and
unsupported operations, and state the conflict policy, explicit-upload rule,
budget, isolation limits and the exact revocation guarantee. Device
verification (picker, Settings revocation, provider uninstall, removable
storage, TalkBack, RTL) remains pending until a device is available.

**Implementation record (2026-12-09).** Accepted scope: versioned grant
records behind a reserved attribute key, runtime `<package>.docs` authority,
canonical document-id ancestry with fail-closed `OVERLAP_UNVERIFIABLE`, and the
SAF grant lifecycle. Verification: 176/176 targeted tests in 17 classes,
`ImportBoundaryTest` 8/8, successful `compileDebugKotlin`/`assembleDebug`, and
successful `lintDebug` with zero findings in changed files. Not implemented:
mirror/sync engine, `/mnt/grants` binds, pull/push, uploads, conflict
execution, picker UI connection and final UI. No full-suite or device
acceptance is claimed. Real SAF provider behaviour and permission persistence
across reboot, picker-to-UI wiring, and the no-immediate-termination revocation
limit remain outstanding risks.

### ADR-47 — `xdg-open` bridges guest URLs through a host-side allowlist, not an intent parser

**Status: Accepted (2026-12-10).**

**Decision.** A workspace gets a POSIX `sh` shim at `/usr/local/bin/xdg-open`.
It writes one NUL-separated `(nonce, url)` record to
`/var/spool/linexa-open-url`, renames it to a committed `.openurl` file, and
exits 0. `WorkspaceXdgOpenSupervisor` polls that directory, validates each
record, and opens accepted URLs with
`Intent(ACTION_VIEW, Uri.parse(url))` plus `FLAG_ACTIVITY_NEW_TASK`.

The feature is a normal toggle (`open-url`), **on by default**. Validation is
an allowlist, not a denylist:

- scheme must be `http` or `https` (case-insensitive); `mailto:` is excluded;
- the URL is at most 4096 characters and contains no control character,
  whitespace or backslash;
- it must be an absolute hierarchical URI with a non-empty host;
- embedded user-info is rejected (`https://trusted@evil.example`);
- the nonce must match a bounded filename-safe pattern and is deduped per
  workspace (bounded memory);
- every record is deleted after one drain attempt, valid or not.

The host never calls `Intent.parseUri`, never accepts an action/component/extra
from the guest, and never selects a target package. The user's default browser
is the handler; `ActivityNotFoundException` is reported as "no browser", not a
crash.

**Rationale.** OAuth and agent login flows require a real web URL to reach a
browser, and a rootfs has no desktop session to hand it to. The guest is
untrusted, so the smallest useful surface is "one http(s) URL, host-built
intent". An allowlist means a future scheme cannot become reachable just
because nobody blocklisted it. Building the intent on the host is what makes
`intent://`, explicit components and extras impossible rather than merely
filtered.

**Consequences.** While the toggle is on, any process in the workspace can ask
the host to open an arbitrary http(s) URL; this is a phishing/spam surface, and
the user can turn the feature off. No page content, cookies, credentials or
other apps' data are exposed to the guest — only the browser is started.
Records are deleted, so a malformed producer cannot make the spool grow or log
forever. The shim stays in the rootfs after stop (the toggle is still on) and
is refreshed on the next start; turning the toggle off removes it and drains
pending records. URLs are logged as scheme + host only, never with their query
string, because OAuth callbacks carry codes and state.

---

### ADR-48 — Haven Evolved follows the refined Haven specification; Prompt Native stays the default

**Status: Accepted.**

**Decision.** The `haven_evolved` design style is defined by the refined
Haven Evolved visual specification, not by the pre-2026-12 Haven code.
Its palette, 20/14/24dp radii and 20dp gutter still come from the historical
Haven tokens, but components, hierarchy and motion follow the refined design:
the 68×34dp bottom-nav capsule, 44dp header circles, the label/control
rhythm, the standalone Desktop card, the Settings order (Access → Language
sheet → Appearance), the four-column 44dp swatch grid, and the
`--ease`/`--spring`/`--d1`–`--d3` timings. Prompt Native remains the default
for fresh and existing installs and is not restyled by this decision. The
design reference's 13% primary tint is kept at Haven's 12% dark / 10% light
values because 13% drops `primary`-on-`tint` below the 3:1 contrast guard;
Prompt Native's separate profile still uses 13%.

**Rationale.** Keeping the "current Haven verbatim" rule protected existing
users from drift, but it also froze the components the refined design was
drawn to fix. The differences were structural (nav pill, header height,
Settings hierarchy), not a palette change; keeping the old literals would
have left the refined design unimplemented. The tokens already express both
styles, so following the refined specification is a token/primitive change,
not a screen fork.

**Consequences.**

- Existing Haven users see a deliberate refresh on upgrade.
- Deliberate deviations are limited to library motion for modal sheets, the
  segment radius identity, localized section-label typography and the tint
  alpha needed by the contrast guard; they must not silently grow.
- Structural guards (`SettingsHierarchySourceTest`, `MotionContractTest`,
  `DesignTokensTest`, `DesktopCardConceptSourceTest`) pin the new baseline;
  a future change to these values needs a new decision, not a test edit.
- Prompt Native regression coverage is unchanged: the style never reads the
  Haven-only brand/icon path and the default remains `PROMPT_NATIVE`.

See [`../design/DESIGN_SYSTEM.md`](../design/DESIGN_SYSTEM.md) for the current
token and component rules of both styles.

---

## 9. Alternatives not adopted

These alternatives were considered and are not part of the current design. They
are recorded so they are not revisited without new information.

| Alternative | Reason not adopted |
|---|---|
| General app-store integration (Flathub and similar) | Each distribution's catalog and packaging model differs; the guest's native package manager already covers software installation. |
| Bundled or forked X server for per-app Android windows | Adds a large native component and a GPL fork; the external Termux:X11 provider plus the embedded RFB client cover the supported desktop paths. |
| Turnip/Zink or direct DRM GPU stack | The validation target is ARM Mali, which Turnip does not support, and the DRM render node is not usable by an app under SELinux. The code retains an optional VirGL vtest path, but this build does not bundle its host binaries and reports a degraded state instead. |
| chroot or Droidspaces container backends | They require root, add a different security surface, and double the runtime and test matrix; PRoot is the supported backend. |
| USB/Bluetooth HID and Cast support | Out of scope for the current product, and each would add permissions plus a hardware-specific test matrix. |

---

## 10. Related documentation

- [`architecture/SYSTEM_ARCHITECTURE.md`](../architecture/SYSTEM_ARCHITECTURE.md) — subsystem layout
- [`architecture/RUNTIME_ARCHITECTURE.md`](../architecture/RUNTIME_ARCHITECTURE.md) — PRoot, PTY, sessions
- [`architecture/DATA_AND_PERSISTENCE.md`](../architecture/DATA_AND_PERSISTENCE.md) — Room and RootFS
- [`engineering/CODE_CONVENTIONS.md`](../engineering/CODE_CONVENTIONS.md) — layering and conventions
- [`ROOM_MIGRATIONS.md`](../ROOM_MIGRATIONS.md) — migration procedure
- [`features/ROOT_SHELL_AND_SUDO.md`](../features/ROOT_SHELL_AND_SUDO.md) — root shell protocol
