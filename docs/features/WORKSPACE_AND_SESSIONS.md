# Workspaces and Sessions

**Source locations:** `app/src/main/java/com/fem/linexa/service/runtime/SessionManager.kt`,
`WorkspaceTerminalManager.kt`, `RuntimeService.kt`,
`app/src/main/java/com/fem/linexa/domain/runtime/RuntimeState.kt`, `TerminalState.kt`,
`app/src/main/java/com/fem/linexa/ui/screens/activity/`,
`app/src/main/java/com/fem/linexa/ui/screens/workspace/SessionsSegment.kt`,
`SessionsViewModel.kt`

This document describes the workspace and session model: lifecycle states, terminal
sessions, optional tmux persistence, wake-lock policy, process-death recovery, and the
resource-measurement scopes used by the Activity and Sessions screens. PRoot internals are
covered in [`../architecture/RUNTIME_ARCHITECTURE.md`](../architecture/RUNTIME_ARCHITECTURE.md).

## 1. Workspace lifecycle

A workspace is persisted as `WorkspaceMetadata` in Room with one of the following statuses:

`Created` → `Importing(progress)` → `Installed` → `Ready`, with `Broken(reason)`,
`Repairing`, and `Deleting` as side states. Multiple workspaces can coexist; each has its
own rootfs, configuration, feature toggles, and terminal sessions.

## 2. Session and terminal state

`SessionManager` is a singleton that tracks one `RuntimeSession` per workspace. Its
`RuntimeState` is `Stopped`, `Starting`, `Running`, `Stopping`, or `Error`.
`RuntimeState.Running` carries the process id, start time, and health (`Healthy` or
`Degraded`). Session state is ephemeral and resets to `Stopped` on a fresh app process.

`WorkspaceTerminalManager` owns a separate `TerminalState` per terminal: `Starting`,
`Running`, `Stopping`, `Stopped`, or `Error`. `TerminalState.Error` carries a reason and an
exit code; a negated signal number such as `-9` means `SIGKILL`. A terminal can be in
`Error` while its workspace remains `Running`. A terminal exit does not stop the
workspace.

## 3. Terminal allocation and numbering

Terminal ids are allocated from a monotonic per-workspace counter. The first terminal uses
`DEFAULT_TERMINAL_ID`, and ids are not reused after a terminal closes within the same
workspace session.

`TerminalNumbering` produces gap-free visible labels `T1..TN` for the terminal bar and the
Sessions screen. Navigation and runtime bookkeeping continue to use the internal ids.

## 4. Optional tmux persistence

`feature.terminal.persistence` is opt-in and disabled by default. When enabled, a closed
terminal can reattach to a host-side tmux server associated with the workspace while that
server and runtime remain alive. App-process death resets the app's runtime state and leaves
no reattach path; it is not a confirmed teardown of host-side processes. Startup recovery
does not remove tmux sockets or terminate tmux servers. Durable tmux-server ownership and
automatic app-death recovery are not implemented.

The tmux binary is vendored in `jniLibs/`. tmux runs outside PRoot on the host, using
`tmux -S <socket> new-session -A -s <name> <inner command>`. It is not on the critical
startup path: the PTY executes PRoot directly, and `PRootContainerRuntime` refuses to run
tmux as the core PTY child. `TmuxPersist` and `wrapWithTmux` provide the optional
persistence backend.

### 4.1 Per-app request (experimental)

`AppLaunchProfile.keepSessionAlive` adds a per-app request on top of the workspace
opt-in. It is stored at `app.<id>.launch.keepSessionAlive` and is passed to the same
`WorkspaceLaunchPolicy` as an **additive** flag: an app can ask for tmux for its own
terminal without turning the workspace default on, and the request can never turn a
workspace-wide opt-in off. The AI-agent detail sheet renders it as **Keep session alive
(experimental)**, off unless the stored profile says otherwise.

The limit is the same one stated above and is repeated in the UI: the tmux server is a
host-side process launched outside PRoot. A per-terminal close does not run
`tmux kill-server`; a confirmed workspace teardown does via `killTmuxServer`. Killing the
Android app process resets runtime state but does not confirm host-side server death: the
server/socket may survive as unverified state, startup recovery only inventories and
preserves the socket, and automatic app-death tmux recovery is not implemented. There is no
durable reattach after an app restart, and this build makes no automatic-reattach claim: the
tmux session name is tied to the terminal id (`linexa-T<n>`), and the user-facing create path
allocates a new id. All new terminals — including tmux-wrapped persistent sessions —
launch with the same root-first identity (`-0`, `/root`); the optional normal-user
(`linexa`) identity requires the explicit Normal user shell action and is not silently
restored in place of root. The kill-app → reopen behavior has not yet been device-verified,
so the setting is marked experimental and the UI states the limit rather than promising
persistence.

## 5. Wake lock

The runtime notification exposes an optional **Keep awake** action. It acquires a
`PARTIAL_WAKE_LOCK` with a hard 60-minute ceiling (`WakeLockPolicy.MAX_HOLD_MS`). The limit
is enforced by the platform timeout and by a generation-guarded internal timer. The action
label shows the remaining time; tapping it again releases the lock. Stopping, leaving, or
deleting the workspace releases it as well.

The lock is never acquired automatically. A running workspace with no user action holds no
wake lock.

## 6. Task removal behavior

- If a workspace is active, the foreground service keeps running and the runtime survives
  the user swiping the task away.
- If no workspace is active, the service stops itself.

## 7. Process-death recovery

Daemon liveness is tracked only in memory. When a fresh app process first runs startup
recovery, `startupRecoverySweep()` is strictly **inventory-only**:

- it counts and preserves unverified `PROOT_TMP_DIR` scopes, workspace `.tmux.sock` files,
  and `.shutdown-pending` markers;
- it returns `releasedScopes = 0` and `staleSocketsCleaned = 0`, reporting inspection
  failures rather than aborting;
- it does not signal processes, delete scratch scopes, remove stale tmux sockets, or
  terminate GPU host processes.

Startup recovery isolates workspaces with unresolved shutdown markers and refuses their
start until an explicit stop confirms teardown; unrelated workspaces remain startable.
There is no reattach path after process death, runtime state resets, and unknown or
ambiguous ownership is retained rather than automatically terminated. A durable ownership
journal is defined only as a dormant contract (`RuntimeOwnershipJournal`, schema v1) with no
production caller; automatic process-death recovery is not implemented.

For the GPU host, normal live workspace teardown reaches
`WorkspaceGpuSupervisor.stopFor(workspaceId)`: it cancels the watcher, calls `destroy()` on
the in-memory process handle without confirming exit, removes the socket file/directory
where possible, and forgets the in-memory runtime. It provides no durable ownership record or
app-death recovery, and the GPU host is not covered by the dormant ownership journal. `WorkspaceGpuSupervisor.killStaleServers()` has no
production caller; it scans `/proc/<pid>/cmdline` for a binary-name substring and sends
`SIGKILL` without exact identity/ownership confirmation. It is unsafe and must remain
uncalled; no command-line-based or global `/proc` cleanup is permitted.

A terminal dying inside a live app process does not stop the workspace.

## 8. Activity and Sessions measurement scopes

| Scope | CPU | RAM | Owner |
|---|---|---|---|
| Device | `/proc/stat` delta | `ActivityManager.MemoryInfo` (total minus available) | `HostResourceSampler` |
| Linexa app | `/proc/<own pid>/stat` delta | `Debug.getMemoryInfo` PSS of the app process | `HostResourceSampler` |
| Workspace | sum over the whole workspace (roots, descendants, and rootfs-path matches) | PSS, else `VmRSS` marked approximate, summed over members | `ResourceMonitor.snapshot` + `WorkspaceAggregator` |
| Android host (Activity) | per-pid delta over every readable `/proc` entry | PSS/RSS per readable pid | `HostProcessScanner` |

The app process and PRoot processes are different pids, so neither figure contains the
other. Device figures enter a workspace number only as the RAM-bar denominator. The
Activity host list is bounded by Android's `/proc` visibility; the UI reports readable and
inaccessible counts rather than claiming a complete device view.

Conventions shared by the screens:

- Device CPU may be unavailable because Android denies `/proc/stat`. `DeviceCpu.readable`
  distinguishes unavailable from measuring, and the UI says so instead of showing a bare
  dash. No substitute metric is invented.
- `WorkspaceAggregator` is the single pure roll-up used by every screen. A pid reachable
  from two roots is counted once; unknown CPU stays `null`; a `VmRSS` fallback marks the
  whole RAM sum approximate.
- CPU percentages are shares of total device capacity, normalized by online core capacity.
  Rows use `utime + stime` only. Per-core values are keyed by kernel core number.
- Workspace membership combines the ppid walk with rootfs-path matching, so independent
  terminals, detached daemons, and orphans are attributed to the selected workspace.
- Rows and the aggregate come from one snapshot. CPU state is keyed by `(pid, starttime)`
  so pid reuse starts pending rather than inheriting a dead process's counters.
- Ended sessions keep their duration frozen at the moment the UI first observes the end,
  are never sampled, and offer Details / Restart / Remove instead of Open.
- Polling runs once per screen, only while the screen is started (`rememberIsForeground`).
  Activity monitors one selected workspace; ticks are serialized and coalesced at the
  shared 2 s cadence.

## 9. Behavior notes and limits

- Session and terminal state are runtime-only. No Room entity persists them across process
  death.
- Device CPU is frequently unavailable on modern Android and is reported as unavailable.
- Workspace attribution uses the ppid tree and `/proc/<pid>/cmdline` rootfs-path matching.
  Reparented daemons and orphans are included when their command line exposes the rootfs
  path. That matching is for measurement attribution only; startup recovery is inventory-only
  and does not use cmdline matching to signal or delete processes.
- Android `/proc` visibility limits the Activity host list. Linexa does not use root,
  Shizuku, or ADB to widen it.
- Storage figures are owned by the File Manager. The Activity and Sessions screens do not
  display a second storage total.

## 10. Related documentation

- [`../architecture/RUNTIME_ARCHITECTURE.md`](../architecture/RUNTIME_ARCHITECTURE.md) — PRoot runtime, session launch, PTY
- [`../architecture/DATA_AND_PERSISTENCE.md`](../architecture/DATA_AND_PERSISTENCE.md) — Room, workspace status lifecycle
- [`TERMINAL_AND_LINUX_RUNTIME.md`](./TERMINAL_AND_LINUX_RUNTIME.md) — terminal UI and launch paths
- [`TASK_MANAGER.md`](./TASK_MANAGER.md) — process attribution and termination
- [`../engineering/TESTING_STRATEGY.md`](../engineering/TESTING_STRATEGY.md) — test layers and device checks
