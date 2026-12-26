# Runtime Architecture

**Source locations:** `app/src/main/java/com/fem/linexa/service/runtime/`,
`app/src/main/java/com/fem/linexa/domain/runtime/`,
`app/src/main/java/com/fem/linexa/service/installer/`

This document describes the PRoot runtime: process launch paths, PTY integration, session
lifecycle, environment construction, the guest compatibility surface, and the RootFS
installation pipeline. Feature-level behavior is covered in [`../features/`](../features/).

## 1. Module map

| Package | Role | Key classes |
|---|---|---|
| `service.runtime` | Session and process orchestration | `RuntimeService`, `RuntimeBinder`, `SessionManager`, `WorkspaceTerminalManager`, `WorkspaceSessionSupervisor`, `RuntimeLifecycleManager`, `TerminalSession`, `RuntimeTrace` |
| `service.runtime.pty` | PTY abstraction over the vendored terminal-emulator | `PtySession`, `PtySessionFactory`, `TermuxPtySession`, `TermuxPtySessionFactory`, `TermuxTerminalSessionProvider` |
| `service.runtime.container` | PRoot process construction and lifecycle | `PRootLauncher` (argv/environment builder), `PRootContainerRuntime` (sessions, exec, daemons), `ContainerRuntime`, `TmuxPersist`, root-exec bridge |
| `service.runtime.bootstrap` | Bundled-binary layout and environment | `BootstrapManager`, `BootstrapManifest`, `BusyboxAppletLayer` |
| `service.runtime.features` | Guest feature provisioners | SSH, Xvnc, notify-send, clipboard/audio bridges, feature supervisors and reconciler |
| `service.runtime.hostinfo` | Host-information bridge | `HostInfoRuntimeBridge`, `ProcSnapshotContentFactory` |
| `service.runtime.wakelock` | Wake-lock policy | `WorkspaceWakeLockManager`, `WakeLockPolicy`, `HostWakeLock`, `AndroidWakeLock` |
| `service.installer` | Staged RootFS install | `InstallCoordinator`, `StagedRootFsInstaller`, `RootfsExtractor`, `L2sLinkRewriter`, `RootfsFixupService`, `GuestRootfsInitializer`, `OciLayerUnwrapper`, `InstallRecoveryManager`, `RootFsProbe` |
| `domain.runtime` | Pure runtime models | `RuntimeState`, `TerminalState`, `CommandResult`, `FeatureIds` |
| `service.rootfs(.profile)` | Archive, metadata, and profile machinery | `RootFsDescriptor`, `CompressedArchiveStream`, `ArchiveSignalCollector`, `RootFsProfileCatalog` |

## 2. Process launch paths

| Path | Spawns | stdio | TTY | Used by |
|---|---|---|---|---|
| `openTerminal` → `TermuxPtySession` → `libtermux.so` | PRoot directly (no tmux) | PTY master/slave (`/dev/ptmx` + `/dev/pts/N`) | Yes (setsid + controlling terminal) | Workspace terminals, Root Shell, management terminal |
| `execInternal` → `runProcess` | PRoot `/bin/sh -c <command>` through `ProcessBuilder` | Pipes; stdin is a never-written pipe | No | Package Manager, File Manager, provisioners, dpkg preflight, probes |
| `startDaemon` → `launchDaemonProcess` | PRoot `/bin/sh -c 'exec <daemon>'` through `ProcessBuilder` | File-backed stdout | No | Xvnc, sshd, managed guest daemons |

tmux is vendored but is not the core PTY child. `feature.terminal.persistence` (default
off) uses `TmuxPersist` to wrap launches with an opt-in tmux session. Closing a terminal
does not stop the workspace; workspace lifecycle is entered/left explicitly.

### 2.1 Process ownership and termination

A process is identified by **PID + `/proc/<pid>/stat` start time (field 22) + UID**, not by
PID alone. Android recycles PIDs aggressively, so a signal is only safe while the start time
still matches the value captured at launch. The process group is recorded as well, but only
used when `/proc` proves the host is its leader (`pgid == pid`); the bundled busybox has no
`setsid`, so a new group cannot be imposed on every launch.

Every daemon, one-shot exec, and native extraction captures its host identity immediately
after `ProcessBuilder.start()` (`captureProcessIdentity()`). The identity is **never
re-derived at stop time**: by then the child may be reaped and its PID reused, and
`/proc/<pid>/stat` would describe a stranger. The one exception is the terminal pty child's
process group: the child calls `setsid()` just after `fork()`, so the launch-time read can
race it. `closeTerminal` re-reads the group from the same PID **only while the captured start
time still matches**, which fixes the race without weakening the identity pin.

Closing a terminal is therefore a component teardown, not just a pty kill:

1. Remove the session from the map (no new attach can find it).
2. Run `ProcessTreeTerminator` over the pty child's captured identity — PRoot ignores
   SIGHUP/SIGTERM, and SIGKILLing only the tracer orphans its tracees to init.
3. `destroy()` the pty session, wait up to `TERMINAL_EXIT_GRACE_MS` for the exit, and release
   the terminal's `PROOT_TMP_DIR` scope **only if** termination was confirmed. An unconfirmed
   survivor keeps its slot and scratch tree, blocks replacement of that terminal, and requires
   retry through its owning cleanup path; a later open does not assume the prior owner is gone.

Component termination (`ProcessTreeTerminator`, used by daemon stop, exec timeout, and the
extraction timeout) works in this order:

1. Snapshot the own-UID `/proc` table **before** signalling. PRoot tracees are children of
   the PRoot host; after the host dies they reparent to init and the PPID chain is gone.
2. Build the target set from the snapshot: the rooted host, its live descendants, and — when
   the host is a group leader — every live member of that group. This covers a member that
   double-forked and left the PPID chain while remaining in the group. The set is then closed
   over the kernel tracer relation (`TracerPid` in `/proc/<pid>/status`) to a fixed point:
   PRoot is the tracer of every guest process, so a `setsid`-detached tracee that reparented
   to init and owns its own group is still identified by its tracer.
3. Refuse incomplete identities and foreign UIDs. Send SIGTERM to each still-identical
   member, wait a bounded grace window, re-snapshot descendants and tracees of the survivors,
   then send SIGKILL and verify every target is gone (row vanished, start time changed, or
   zombie).
4. Report `confirmed` only when no survivor remains. An unconfirmed result is logged and the
   caller must not treat the tree as dead.

The tracer source is not a guarantee: if the PRoot host is killed **before** the snapshot,
the kernel clears its tracees' `TracerPid`, and user-space attribution cannot find them. That
residual case remains unresolved; startup recovery is non-destructive inventory only and does
not recover it by scanning or signaling command-line matches.

No component or whole-workspace operation performs a workspace-wide cmdline sweep;
`killRootfsProcesses()` has been removed. `closeWorkspaceSessions()` tears down only
the workspace's owned component slots and helpers, with confirmed-only cleanup and retention on
failure.

Startup recovery is strictly **non-destructive inventory** (`startupRecoverySweep()`): it
counts and preserves unverified `PROOT_TMP_DIR` scopes, workspace `.tmux.sock` files and
`.shutdown-pending` markers, logs inspection failures, and returns
`RecoverySweepReport(releasedScopes = 0, staleSocketsCleaned = 0, ...)`. It does not signal
processes, delete scratch scopes, remove stale tmux sockets, or terminate GPU host processes.
Marked workspaces are isolated and refused for start until an explicit stop confirms teardown;
unrelated workspaces remain startable. Unknown or ambiguous ownership is retained rather than
automatically terminated, and there is no automatic reattach path after app-process death.
A durable ownership journal (`RuntimeOwnershipJournal`, schema v1) exists only as a dormant
contract with no production caller; automatic process-death recovery is not implemented.

For the GPU host, the only production teardown is
`WorkspaceGpuSupervisor.stopFor(workspaceId)` on the confirmed-success path of
`closeWorkspaceSessions()`: it cancels the runtime's watcher, calls `destroy()` on the
in-memory process handle without confirming process exit, removes the socket file/directory
where possible, and forgets the in-memory runtime. The process handle, identity and socket are
not durably journaled, so GPU host recovery after app-process death is deferred and unknown
hosts are retained. The existing `WorkspaceGpuSupervisor.killStaleServers()` has no production
caller; it scans numeric `/proc` entries for a binary-name substring in `cmdline` and sends
`SIGKILL` without exact identity/ownership confirmation. It is unsafe and must remain
uncalled; it is not startup recovery, no command-line-based or global `/proc` cleanup is
permitted, and the GPU host is not covered by the dormant ownership journal.

A dead daemon host contributes no targets, so stopping it sends **zero signals**; if the host
identity was never captured, termination degrades to the recorded `Process` object only and
logs that guest-tree containment was unavailable. It never falls back to the workspace sweep.
`stopAllDaemons()` removes all requested daemons first and runs one termination pass for the
whole batch, so `N` daemons do not cause `N` `/proc` scans.

#### Whole-workspace stop guarantees

`closeWorkspaceSessions()` runs the **entire** owned teardown — terminal trees, confirmed
PTY destroy/exit and scratch release, `stopAllDaemons`, `stopRootExecBridge`,
`killTmuxServer`, and `gpuSupervisor.stopFor(workspaceId)` — inside one cancellation-insulated
region. There is no final `/proc` sweep. The phases retain their existing bounds, so the region
is finite, and a caller's time budget (the lifecycle manager's stop guard, the service's
`onDestroy` bound) cannot cut the sequence short between phases. The teardown is also a **launch gate**: for its duration the workspace is marked stopping and
`openTerminal`, one-shot `exec` and `startDaemon` refuse to fork a new PRoot host for it, so a
create that races a committed stop cannot leave a freshly forked tree outside the teardown's
snapshot. If teardown cannot be confirmed, the runtime retains the gate, terminal/daemon records and
scratch, and isolates the workspace for retry; the gate is cleared only after successful
confirmation, so an unresolved stop cannot be mistaken for a clean `Stopped` state.

The manager's own bookkeeping (`WorkspaceTerminalManager.closeWorkspace` / `closeTerminal`)
runs non-cancellably on the confirmed-success path: only then does it release session slots,
complete `workspaceEnd`, and clear `Stopping` state/gates. A failed or cancelled teardown
retains those records and isolation state for retry rather than leaving phantom state or
reporting success.

Because the container teardown ignores the caller's cancellation, `RuntimeLifecycleManager`'s
stop budget cannot truncate it. The manager therefore tracks whether the teardown actually
completed: a cleanup that finishes after the budget fired is reported as a successful stop
(`Stopped`), while a genuinely unconfirmed or wedged teardown retains `Stopping` state,
records, scratch and isolation, and returns failure rather than reporting `Stopped`. A
completed teardown is never downgraded merely because it was slow.

Replacing an existing terminal id (replace-on-open / an explicit restart) retires the
previous session with the same component-scoped termination, never a bare `destroy()`: the
old session is out of the session map, so nothing else could ever find its tracees.

### 2.2 Package operations share one queue per canonical rootfs

A one-shot exec whose command `PackageOperationClassifier` classifies as a package
operation does not start immediately. `execInternal` resolves the canonical rootfs and
enters `PackageOperationCoordinator.runExclusiveControlled`, which owns an in-process
mutex per rootfs plus a cross-process `package.lock`. The Apps path is:

`AppInstallCoordinator.install/remove` → `runPackageCommand` →
`RuntimeBinder.execCommandStreaming` → `PRootContainerRuntime.execStreaming` →
`execInternal` → classifier → coordinator.

The Package Manager reaches the same `execInternal` through the same
`execCommandStreaming`; `PackageOperationSession` launches its providers with
`PackageOperationContext(operationId)`, so the coordinator can publish the operation's
owner/waiting/cancel state. Queue identity is the canonical rootfs path, not the
workspace id: two workspace ids that alias one rootfs serialize, while two genuine rootfs
run concurrently. Non-package exec and user-typed terminal commands are not queued;
`execRecoveryCommand` skips the queue because the recovery service already owns
`package.lock`.

## 3. Session lifecycle

1. `RuntimeViewModel.bindService()` starts and binds `RuntimeService` with
   `BIND_AUTO_CREATE`. The workspace graph requests `startWorkspace()`.
2. `RuntimeService.onCreate` builds `RuntimeBinder` and `WorkspaceSessionSupervisor`.
   `onStartCommand` starts the foreground notification and launches the session.
3. `WorkspaceSessionSupervisor.run()` evaluates `WorkspaceLaunchValidator`, requests a
   start through `RuntimeLifecycleManager`, evicts any other active workspace, and calls
   `WorkspaceTerminalManager.openTerminal(...)`.
4. `PRootContainerRuntime.openTerminal()` performs bootstrap self-healing, per-terminal
   `PROOT_TMP_DIR` setup, guest `/tmp` repair, dpkg health checks and optional
   `dpkg --configure -a`, config overrides, the seccomp probe, and PTY creation.
5. PTY creation is dispatched to the main-Looper dispatcher. The vendored
   `TerminalSession` captures the constructing thread's Looper and routes emulator writes
   through it, so construction must not happen on an arbitrary worker thread.
6. The supervisor waits for session end. Only `closeWorkspace` completes that wait; a
   terminal exiting does not itself stop the workspace.

### 3.1 Terminal exit statuses and 127 diagnosis

The PTY reports one status per terminal. `PtySession.awaitExit` returns
`waitpid(2)`'s value: a normal exit is `WEXITSTATUS` in `0..255`, a signal death is
`-WTERMSIG`. `domain/runtime/TerminalExitDescription` is the single table that turns that
number into the reason and hint the panel shows; the raw code is always preserved. An
unobtainable status is `null` and is rendered as "unavailable" — it is never coerced to
`-1`, which the table would read as a real SIGHUP.

| Status | Meaning | Hint |
|---|---|---|
| `126` | Command found but not executable | Check the executable bit and the shebang interpreter. |
| `127` | Command or shell not found | Check `launch.shell` / `environment.shell` and that the command exists in the image. |
| `137` | Exited **as if** killed by SIGKILL | A guest process may have been killed; Android may have reclaimed memory. |
| `139` | Exited **as if** killed by SIGSEGV | A guest binary or interpreter crashed; check the image and the command. |
| `-9` | Kernel wait status: killed by SIGKILL | Android may have reclaimed the terminal. Also gates the SIGKILL battery notice. |
| `-11` / `-15` | Kernel wait status: SIGSEGV / SIGTERM | Named directly. |
| other | Generic "exited unexpectedly", raw code kept | Open the session diagnostics. |

`137`/`139` are **hedged**: they are the shell convention `128 + signal`, but a guest can
also `exit 137` itself, and an OOM kill arrives as `137` rather than `-9`. Only a negative
wait status is kernel evidence of a signal. The terminal's SIGKILL battery notice is
therefore shown only for the direct `-9` status, never for `137`.

A **live** pty with no output is a separate case from an exit. `TerminalViewModel` starts a
first-output watchdog when it resolves the session; if no output arrives within eight
seconds and the pty is still alive, the panel overlays a non-blocking "No output yet" banner
with Diagnostics and Restart. The terminal view stays mounted, the pty is never destroyed,
and a prompt captured before the screen attached counts as output. A child that actually
exits takes the normal `TerminalState.Error` path and its error card instead.

To diagnose a `127`:

1. Run `command -v <name>` in the guest. `127` is the shell's "not found" status, so a typo
   or a package that is not installed is the first check. (`command -v` is used throughout
   the runtime; `which` is not assumed to exist.)
2. If the command exists, check the launch shell. A `launch.shell` or `environment.shell`
   that is missing or not executable makes every command exit `127`. The profile validator
   rejects such a path and falls through to the next source before launch, so a persisted
   bad override is logged rather than silently used.
3. Use **Diagnostics** on the terminal error card. It reports the terminal id, raw status
   (or `unavailable`), reason, hint, bounded tail of the session output, and the workspace
   runtime trace.
4. If the status is `137`, check logcat for `lmkd`/Android memory pressure before assuming
   the guest's own command was killed.

## 4. Environment construction

`BootstrapManager.bootstrapEnv()` supplies the host-side bootstrap layout:

```
PATH={filesDir}/bootstrap/bin
LD_LIBRARY_PATH={filesDir}/bootstrap/lib
PROOT_LOADER={filesDir}/bootstrap/bin/loader
TERMINFO={filesDir}/terminfo   (when usable)
```

`PRootLauncher.buildLaunchSpec` layers the guest environment on top.
Root-first terminal policy (2026-12-23): every newly created interactive
terminal resolves through `TerminalIdentityPolicy.defaultTerminalIdentity` to
the guest's `/etc/passwd` root record (`-0`, UID/GID 0, `HOME=/root`, cwd
`/root`, `USER=LOGNAME=root`), regardless of the caller's historical `asRoot`
flag or an older workspace's persisted `linexa` declaration. There is no
manual Root Shell selection or sudo/su step. Privileged one-shot operations
and root daemons also use `-0` with `HOME=/root` and `USER=root`. The optional
normal-user identity (`linexa`, `--change-id=<uid>:<gid>`, `/home/linexa`) is
available only through the explicit Recent Sessions → Normal user shell path;
its account and home remain provisioned on existing and fresh workspaces.
Every launch sets `TERM=xterm-256color`, `COLORTERM=truecolor`,
`LANG=C.UTF-8`, `SHELL`, and a guest `PATH`. Per-workspace `config.yaml`
values are filtered against the host-key allowlist by `applyConfigEnv`.

The interactive shell precedence is `launch.shell` → `environment.shell` → probe.
Both declared values are validated by `GuestShellValidator` against the rootfs before
use: the path must be absolute, resolve without escaping the rootfs (symlinks are
followed inside it, with bounded hops), and name a regular executable file. A script's
shebang interpreter, or an ELF binary's `PT_INTERP` loader, must also exist and be
executable inside the rootfs. A rejected declaration is logged with its reason and falls
through to the next source; it never reaches `exec`.

`PROOT_GUEST_ENV_FILTER` scrubs host-only variables at the exec boundary, including
`LD_LIBRARY_PATH`, `PROOT_TMP_DIR`, `PROOT_LOADER`, `TERMINFO`, and the filter variable
itself. Guest-authored values are preserved. The rootfs extractor deliberately does not set
the filter because its bundled bionic `tar` needs the host library path.

## 5. Seccomp fallback

On the first terminal open, `resolveSeccompFallback` runs one bounded probe
(`/bin/sh -c "exit 0"`, 30 s). If the known seccomp failure marker is observed,
`BootstrapManager.needsNoSeccomp` is set and every subsequent launch pre-applies
`PROOT_NO_SECCOMP=1`. `execInternal` also retries once when it sees the failure signature.
The installer uses the same flag. Root-emulated launches always set the flag, as described
in [`../features/ROOT_SHELL_AND_SUDO.md`](../features/ROOT_SHELL_AND_SUDO.md).
Removing or narrowing this workaround is deferred until on-device measurement
and a reproducer are available; no blind removal is made.

## 6. Guest compatibility surface

PRoot binds the host `/proc`, `/sys`, and `/dev` into the guest. Android's
`untrusted_app` SELinux domain and `hidepid` restrictions make several `/proc` files
unreadable or incomplete, so Linexa overlays selected files with a stable guest-facing view.

- Baseline snapshot files are written by
  `GuestRootfsInitializer.ensureProcSnapshots()` under `{rootfs}/proc/.<name>`.
- At every launch, `HostInfoRuntimeBridge.refreshProcOverlays()` rewrites those files from
  the host-information provider. While a workspace is running, `RuntimeService` drives a
  2-second overlay ticker for running workspaces.
- `PRootLauncher.procBindOvers()` binds each present snapshot over the corresponding guest
  path. The set includes `cpuinfo`, `loadavg`, `meminfo`, `stat`, `swaps`, `uptime`,
  `version`, and `vmstat`, plus the `/proc/net` files `dev`, `route`, and `if_inet6`.
- If a snapshot cannot be written, the bind is skipped and the guest sees the underlying
  PRoot/Android view. Baseline synthetic values are the fallback when the host cannot
  provide a real value.

Values that Android exposes are used directly; values that are genuinely unavailable are
reported as unavailable rather than fabricated as zero. `/dev/shm` is created inside the
rootfs with mode `1777` and bound over `/dev/shm`; `/run` is created with mode `1777` and
bound over `/run`. `/sys` is bound whole, but `/sys/class/power_supply` is masked with an
empty rootfs-owned directory (`{rootfs}/run/.linexa/sys-empty/power_supply`): the app UID
cannot read the host's power-supply entries, and btop 1.2.3 aborts when that read fails. The
guest therefore reports "no battery" instead of failing to start.

The kernel release is spoofed with `--kernel-release=6.1.0-linexa` so guest software does
not see the Android kernel string. `--sysvipc` is emitted so guest IPC syscalls use the host
IPC namespace. `/proc/self/fd` is bound to `/dev/fd`, `/dev/stdin`, `/dev/stdout`, and
`/dev/stderr` so guest TTY detection sees the expected symlink shape.

## 7. RootFS installation pipeline

```
DownloadService / ImportService -> StagedRootFsInstaller
  Pass 1 (JVM)   analyze(): SHA-256, archive validation, profile resolution, OCI layout
  Pass 2 (native) RootfsExtractor.extract(): proot --link2symlink tar -xf ... -C staging
  Pass 2.5       L2sLinkRewriter.rewrite(staging): relative .l2s.* targets
  Pass 3         validateExtractedRootfs(): profile-required directories and shell
  Pass 3.5       runInstallSteps(): ENSURE_TMP, ENSURE_DEV_SHM, ANDROID_ACCOUNT_FIXUP,
                 SEED_RESOLV_CONF; RootfsFixupService and GuestRootfsInitializer
  Pass 4         writeWorkspaceConfig(): captured config.yaml
  Activation     WorkspaceFileManager.activateStagedRootfs(): live -> rootfs.previous-<ts>,
                 staging -> rootfs, with restore on failure
```

`InstallRecoveryManager` handles crashes between phases at application startup. Before every
session, exec, or daemon launch, the runtime self-heals the guest `/tmp`, `/dev/shm`,
`/run`, `/proc` snapshots, and dpkg state.

## 8. Session lifecycle diagram

```mermaid
graph TD
    subgraph UI["Compose UI"]
        WTP[Workspace terminal panel]
        RTV[RealTerminalView]
    end

    subgraph VM["View models"]
        TVM[TerminalViewModel]
        RVM[RuntimeViewModel]
    end

    subgraph Service["RuntimeService"]
        RB[RuntimeBinder]
        WSS[WorkspaceSessionSupervisor]
        RLM[RuntimeLifecycleManager]
    end

    subgraph Container["PRootContainerRuntime"]
        OT[openTerminal]
        BS[Bootstrap self-heal]
        DH[tmp, shm, run, proc, dpkg checks]
        PS[PTY creation on main Looper]
    end

    subgraph PTY["PTY"]
        TPS[TermuxPtySession]
        NL[libtermux.so: /dev/ptmx + /dev/pts/N]
    end

    subgraph Guest["Guest rootfs"]
        SH[/bin/bash --login]
    end

    WTP --> TVM
    TVM --> RB
    RTV -->|attachSession| RB
    RB -->|getPtySession| WSS
    WSS --> RLM
    RLM -->|launchSession| OT
    OT --> BS
    OT --> DH
    OT --> PS
    PS --> TPS
    TPS --> NL
    NL -->|exec proot| SH
```

## 9. Dependencies and interactions

- `PRootContainerRuntime` depends on `PRootLauncher`, `PtySessionFactory`,
  `WorkspaceFileManager`, `WorkspaceConfigParser`, `BootstrapManager`, `RuntimeTrace`,
  `GuestRootfsInitializer`, `WorkspaceRepository`, and `WorkspaceRootFsMetadata`.
- `StagedRootFsInstaller` depends on `WorkspaceFileManager`, `ArchiveValidator`,
  `BootstrapManager`, `RootfsExtractor`, `L2sLinkRewriter`, `RootfsFixupService`,
  `GuestRootfsInitializer`, `OciLayerUnwrapper`, and `RootFsProfileCatalog`.
- `TermuxPtySessionFactory` is the default `PtySessionFactory`. The terminal-emulator
  internals are consumed by `TermuxPtySession`, `TermuxTerminalSessionProvider`, and the
  terminal view.

## 10. Runtime characteristics and limits

- The one-shot exec path has no TTY by design. `DEBIAN_FRONTEND=noninteractive` is layered
  in to prevent debconf stalls.
- Android `/proc` visibility limits what the guest and the host process list can observe.
  Linexa overlays the files it can answer and leaves the rest to PRoot.
- After app-process death there is no reattach path. Runtime state resets, while the startup
  recovery sweep is inventory-only: it preserves unverified scratch scopes, tmux sockets and
  shutdown markers, and isolates marked workspaces without signaling processes or cleaning
  artifacts. Per-component stops never use a workspace-wide sweep; they terminate their
  launch's recorded process tree (see §2.1). Unknown or ambiguous ownership is retained, and
  GPU host app-death recovery is deferred because durable ownership is not established.
- x86_64 hosts are not supported because no x86_64 PRoot binary is packaged.
- The guest `/proc` overlay is a compatibility view, not a full kernel emulation. Tools that
  depend on kernel-specific counters may see reduced detail when Android denies the source.

## 11. Related documentation

- [`SYSTEM_ARCHITECTURE.md`](./SYSTEM_ARCHITECTURE.md) — modules, entry points, native packaging
- [`APPLICATION_ARCHITECTURE.md`](./APPLICATION_ARCHITECTURE.md) — package layering and DI
- [`DATA_AND_PERSISTENCE.md`](./DATA_AND_PERSISTENCE.md) — Room, RootFS metadata, install pipeline
- [`../features/TERMINAL_AND_LINUX_RUNTIME.md`](../features/TERMINAL_AND_LINUX_RUNTIME.md) — terminal UI and PTY feature behavior
- [`../features/HOST_SYSTEM_INFO.md`](../features/HOST_SYSTEM_INFO.md) — host facts and guest pass-through
- [`../features/ROOT_SHELL_AND_SUDO.md`](../features/ROOT_SHELL_AND_SUDO.md) — root-emulated execution
- [`app/src/main/jniLibs/BINARY-MANIFEST.md`](../../app/src/main/jniLibs/BINARY-MANIFEST.md) — native binary provenance
