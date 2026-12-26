# Root Shell and sudo

**Source locations:**
`app/src/main/java/com/fem/linexa/service/runtime/container/PRootContainerRuntime.kt`,
`app/src/main/java/com/fem/linexa/service/runtime/container/root/RootExecProtocol.kt`,
`app/src/main/java/com/fem/linexa/service/runtime/container/root/RootExecBridge.kt`,
`app/src/main/java/com/fem/linexa/service/installer/GuestRootfsInitializer.kt`,
`app/src/main/java/com/fem/linexa/service/runtime/RuntimeBinder.kt`,
`app/src/main/java/com/fem/linexa/ui/screens/workspace/AppLauncherViewModel.kt`,
`app/src/main/java/com/fem/linexa/ui/screens/workspace/AppLauncherSegment.kt`

---

## 1. Purpose

Root-first terminal policy (2026-12-23): **every newly created interactive
terminal starts as the guest's emulated root identity** — `proot -0`, UID 0,
`HOME=/root`, working directory `/root` — with no Root Shell selection, sudo,
or su required. The same guest root is also used by `sudo` one-shot commands.

Linexa retains:

1. **The default root terminal** — every workspace terminal, app launcher,
   shortcut-created terminal, restart, and restored session launches with `-0`.
2. **Root Shell** — an explicit menu action that opens the same guest-root
   PTY (kept for discoverability and compatibility).
3. **Optional normal-user shell** — an explicit Recent Sessions menu action
   that runs the preserved `linexa` account via `--change-id=<uid>:<gid>`
   (`/home/linexa`). It is never selected implicitly.
4. **`sudo`** — a non-interactive command helper executed by the app in a
   separate `-0` PRoot process, still available from the optional normal-user
   shell.

This document explains the identity model, both surfaces, the mailbox
protocol behind `sudo`, its options and failure modes, and the limits of
root emulation.

---

## 2. Identity model

| Property | Default terminal (root-first) | Optional normal user (`linexa`) | sudo bridge |
|---|---|---|---|
| Kernel UID | Android app UID | Android app UID | Android app UID |
| PRoot identity flag | `-0` | `--change-id=<uid>:<gid>` | `-0` |
| `id -u` / `whoami` | `0` / `root` | `1000` (or first free) / `linexa` | `0` / `root` |
| `HOME` / cwd | `/root` | `/home/<user>` | `/home/<user>` (one-shot default) |
| Filesystem owner on Android | app UID | app UID | app UID |
| Host privilege | none | none | none |

Root emulation means the process reports UID 0 and can write anywhere the app
itself can write. It does not grant Android root, SELinux exemptions, or
access to another app's data. No setuid bit or host privilege change is used.
The guest root is the maximum practical privilege inside the existing PRoot
architecture; it does not create kernel capabilities.

`GuestIdentity.root(...)` produces `-0` and is now the default terminal
identity (`TerminalIdentityPolicy.defaultTerminalIdentity`). A normal account
produces `--change-id=<uid>:<gid>` through the explicit optional path.
`GuestRootfsInitializer.ensureGuestUser` guarantees the `linexa` account and
its `/home/linexa` data remain provisioned even when a rootfs/profile is newly
created; existing workspaces adopt the root-first default without resetting or
recreating the rootfs.

### 2.1 Permission profile gate

Root-first terminal policy makes guest root emulation available in **every**
workspace permission profile (Restricted, Recommended, Extended, Legacy), so
there is no profile that blocks opening the default terminal. This is guest
UID 0 inside PRoot, not Android root: profiles still gate integrations such as
shared storage, clipboard, audio, notifications, SSH, GPU and custom bind
mounts. `WorkspaceAccessPolicy.rootEmulationAllowed` remains the single
operation-layer gate and returns true for root-first; any future policy change
is still enforced before launch. The sudo mailbox follows the same gate and is
started alongside the root terminal. The profile gate is independent of
Android permissions: it never grants host root, SELinux exemptions, or access
to other apps' data.

---

## 3. Root Shell and optional normal-user shell

### 3.1 Entry point

Every newly created terminal is root by default; no menu action is required.
For explicit identity selection, open **Recent Sessions** (the terminal
overview) and use the header's `⋯` menu:

- **Root shell** — explicit guest root (`-0`, `/root`), title **“Emulated root
  — no Android privileges”**.
- **Normal user shell (linexa)** — explicit optional normal user
  (`--change-id`, `/home/linexa`), preserved for the existing account.

The menu entries are explicit identity choices; default terminals, launchers,
shortcuts, restarts and restored sessions never silently select the UID-1000
account.

```
Recent Sessions menu
  → WorkspaceScreen (terminal overlay)
    → AppLauncherViewModel.launchRootShell(title) or launchNormalUserShell(title)
      → RuntimeBinder.openRootTerminal / openNormalUserTerminal(workspaceId)
        → WorkspaceTerminalManager.openNewTerminal(..., normalUser = true)
          → PRootContainerRuntime.openNormalUserTerminal(...)
            → PRootLauncher.buildLaunchSpec(identity = GuestIdentity(name=linexa...))
              → proot --change-id=<uid>:<gid> …
```

The terminal overlay, not the Apps segment, consumes the successful launch
and focuses the new window, so the entry works even when the Apps segment is
not composed. The window is registered with a `TerminalWindowIdentity`
(`appId = linexa:root-shell` / `linexa:normal-user-shell`) so the window
overlay titles it correctly from the first frame. A launch failure is reported
in a dialog on the terminal surface; a launch that produces no PTY closes the
provisional session and reports that the terminal did not start.

The default terminal launch path is simpler:

```
openTerminal / app launcher / shortcut / restart
  → PRootContainerRuntime.openTerminal(asRoot = false or true)
    → resolveLaunchIdentity(...) = TerminalIdentityPolicy.defaultTerminalIdentity(...)
      → proot -0 -w /root … (HOME=/root, USER=LOGNAME=root)
```

### 3.2 Relationship to sudo

Root Shell is interactive: it has a real PTY, stdin, job control, and a shell
prompt. Because the default terminal is already root, the helper sees
`id -u = 0` and executes commands directly; the mailbox is not used. `sudo -i`
and `sudo -s` are refused from the optional normal-user shell with guidance to
use Root Shell, because the mailbox has no stdin forwarding.

---

## 4. The sudo bridge

### 4.1 Installed files

`GuestRootfsInitializer.ensureGuestPrivilegeBridge` writes two idempotent
scripts into `/usr/local/bin` with explicit mode `0755`:

| File | Role |
|---|---|
| `sudo` | Validates that the helper exists and `exec`s it. Shadows `/usr/bin/sudo` because `/usr/local/bin` precedes `/usr/bin` in the guest `PATH`. |
| `linexa-root-exec` | Option parsing, command quoting, mailbox client, output streaming, and exit-status translation. |

Files are compared byte-for-byte before writing, written through a temporary
file and renamed, and never follow a symlink. Deleting them restores the
distribution's own `sudo`.

### 4.2 Why not a setuid binary

A setuid-root `sudo` requires the kernel to honor the setuid bit. A direct
`setuid(0)` from an emulated non-root identity returns `EPERM`, which is why
the bridge uses a separate app-owned `-0` PRoot process rather than a setuid
`sudo`.

**Important correction (2026-12-12):** the EPERM result does **not** cover every
setuid binary. A host-PRoot test with the app's normal-user launch shape showed
that util-linux `su` with a known root password reaches `uid=0(root)` — and a
**copied** `su` with mode `4755` does the same. Therefore:

- a profile gate in the app cannot stop a guest from running a setuid `su`
  binary, and wrapping or deleting `/usr/bin/su` is not an authorization
  boundary;
- `/etc/shadow` is not profile-aware authorization — a root password set in
  one profile remains usable after a downgrade;
- profile-gated passwordless `su` is **BLOCKED** until UID-changing syscalls
  and setuid-binary exec are denied at the kernel/seccomp boundary for
  non-Profile-3 sessions.

Guest UID 0 here is still not Android host root; no host privilege is gained.

### 4.3 Mailbox layout

The app owns a liveness directory inside the rootfs:

```
<rootfs>/run/linexa-root/
  bridge       first line: "linexa-root-bridge v1"
  heartbeat    timestamp refreshed every 2 s by the app poller
```

A request is a directory under the guest's already-1777 `/tmp` (host path
`<rootfs>/tmp`), so no new writable directory or permission relaxation is
needed:

```
/tmp/.linexa-root-req.<random>/
  token     guest → host: the current bridge session token from the marker
  cmd       guest → host: exact command string (UTF-8, no NUL)
  claimed   host → guest: created atomically before execution
  out       host → guest: append-only streamed stdout+stderr
  status    host → guest: final exit code, written atomically last
```

### 4.4 Request sequence

1. The helper verifies the bridge marker and protocol banner, then reads the
   `token=` line the bridge generated for this session.
2. It creates the request directory with `mktemp -d`, `umask 077`.
3. It writes `token`, then `cmd`, then waits up to 15 s for `claimed`.
4. `RootExecBridge` polls `<rootfs>/tmp` at 500 ms in steady state (100 ms for
   a short burst after a request was served).
5. It rejects symlinked request directories, commands larger than 64 KiB, and
   requests whose token does not match the current session.
6. It claims the request with an atomic `createNewFile()` before reading the
   command or executing anything, so a bridge restart or a second bridge
   cannot replay a request that may already have mutated the guest.
7. It runs the command through `PRootContainerRuntime.execInternal(...)`, the
   same root-emulated one-shot path used by the Package Manager, with the
   normal operation timeout, `DEBIAN_FRONTEND=noninteractive`, dpkg health
   recovery, and the per-workspace package-operation queue.
8. It appends every output line to `out`, flushes, then atomically renames a
   temporary `status` file into place.
9. The helper streams `out` with `tail -c +N`, waits for `status`, drains the
   final bytes, and exits with the command's code.

`status` is authoritative. If it is absent, the command is still running or
the app died; the heartbeat distinguishes those cases.

### 4.4.1 Threat model

The guest and the app run as the **same Android uid**, and PRoot does not
create a kernel privilege boundary. The mailbox is therefore not an
authorization boundary against a hostile process inside the workspace: such a
process can read the marker token, the helper script and the app's own files.
What the mailbox does guarantee is:

- only the app executes the command, in a separate `-0` PRoot process;
- a request is claimed atomically before execution (no replay);
- the request directory must be a real child of `<rootfs>/tmp` (no symlink
  escape), the command is bounded, and a token from the current session is
  required (no stale-session request);
- the control directory is 0700 and the marker/heartbeat are 0600, keeping the
  mailbox out of group/other reach.

The honest boundary is the app sandbox plus the user's decision to enable the
workspace. A hard boundary would need a different uid or a kernel primitive
that PRoot cannot provide; see ADR-25 in
[`../decisions/ADR_REGISTER.md`](../decisions/ADR_REGISTER.md).

### 4.5 Quoting

`linexa-root-exec` quotes each argv element with the POSIX single-quote rule.
Safe shell words (`[A-Za-z0-9_./:=+@%,^-]+`) stay bare; everything else is
wrapped in `'…'` with embedded quotes escaped as `'\''`.

The safe-word exception is required because the runtime classifies package
operations by whitespace tokens. `sudo apt install -y htop` must produce
`apt install -y htop` so `PackageOperationClassifier` routes it through the
package queue and dpkg recovery. The helper also prefixes the caller's `pwd`
(`cd -- <dir> && …`) unless `-D <dir>` was supplied.

### 4.6 Heartbeat and failure handling

The app rewrites `heartbeat` every 2 s while the bridge is alive. A guest that
has been claimed but sees no heartbeat change for 30 s prints:

```
linexa: the root bridge stopped responding (the Linexa app may have been restarted)
linexa: open Recent Sessions → Root shell to run privileged commands, or restart the workspace and retry
```

and exits `125`. The marker check covers a workspace closed while a request
was in flight. The 15 s claim timeout covers a stopped or missing bridge.

Exit codes:

| Code | Meaning |
|---|---|
| `0–255` | The root-emulated command's own exit code |
| `124` | App-side operation timeout (`timeout(1)` convention) |
| `125` | Bridge, protocol, or unavailable failure (`sudo` convention) |

### 4.7 Supported options

| Option | Behavior |
|---|---|
| `-E`, `--preserve-env` | Accepted no-op; the environment is already the user's. |
| `-u root`, `-g root` | Accepted; the command runs root-emulated. |
| `-u <other>`, `-g <other>` | Rejected; PRoot only offers the emulated root context. |
| `-i`, `--login`, `-s`, `--shell` | Rejected from a user session with guidance to Root Shell. Already-root sessions open a login shell. |
| `-k`, `-K`, `-v` | Accepted no-ops; there is no timestamp cache. |
| `-D`, `--chdir` | Changes the command's working directory. |
| `-p`, `-C`, `-T`, `-r`, `-t` | Arguments consumed; behavior not emulated. |
| `-l`, `-h`, `-V` | Local help/list/version output. |
| Unknown option | Explicit error plus the Root Shell alternative. |
| `--` | Ends option parsing. |

`sudo` with no arguments in a normal session prints usage and exits 1; in a
Root Shell it opens the login shell.

---

## 5. Rootfs permission envelope

RootFS archives do not all use the same directory modes. Arch Linux ARM
restores `/` and `/proc` as `0555`; Fedora restores `/` and `/usr/bin` as
`0555`. PRoot's fake UID 0 does not change the kernel's DAC check: every
guest process is still the Android app UID at the syscall boundary, so a
`0555` directory owned by that UID rejects a new entry.

`GuestRootfsInitializer` and `HostInfoRuntimeBridge` share
`RootfsWriteWindow` (`core/filesystem/RootfsWriteWindow.kt`):

| Location | Repair | Lifetime |
|---|---|---|
| RootFS `/` | Add owner `rwx` when the archive restored it without owner-write | Permanent, logged once per repair; root-emulated processes need a root-writable `/` |
| `/proc` snapshots | Add owner-write around overlay writes | Restored in `finally`; restore failure is a hard failure |
| `/proc` host-info overlays | Same window around `.meminfo` and `.net/*` writes | Restored in `finally`; shares `RootfsWriteLock` with the installer |
| Symlinked `/proc` | Refused; never followed, widened, or written through | Skipped |

The window is narrow: it touches only the named directory, never recurses,
never adds group or other write bits, and refuses a symbolic link. It is not
a `chmod 777` and grants nothing beyond the app UID's existing access.

---

## 6. Fake-root seccomp policy

PRoot's seccomp acceleration can run an intercepted
`open(O_CREAT|O_EXCL)` twice if the app process is stopped between
interception and resume. The first run creates the file; the guest receives
`EEXIST` from the second. `mktemp` retries, but pacman's `db.lck` probe treats
the false `EEXIST` as a live lock.

Every fake-root (`-0`) launch — including the default terminal, sudo
one-shots, Root Shell, the in-app package path, and root daemons — carries
`PROOT_NO_SECCOMP=1`. The optional explicit normal-user (`--change-id`)
terminal keeps PRoot's acceleration. The one-time seccomp probe strips the
variable before probing, so it still tests the kernel rather than its own
workaround. `PROOT_NO_SECCOMP` is in the guest environment filter and is not
visible to guest programs.

This is a performance trade-off confined to privileged operations and is
distro-neutral because the corruption is in PRoot's fake-root interception.

---

## 7. Arch pacman sandbox

pacman 7 enables an `alpm`/Landlock sandbox and switches to an `alpm` user.
PRoot does not implement a Landlock domain, so the stock Arch configuration
fails before it reaches a repository:

```
error: restricting filesystem access failed because Landlock is not supported by the kernel!
error: switching to sandbox user 'alpm' failed!
```

The supported workaround is the distribution's own configuration surface, for
example:

```ini
DownloadUser = root
DisableSandboxFilesystem
DisableSandboxSyscalls
```

Linexa does not rewrite pacman's stock configuration and does not special-case
pacman in the shared bridge. The opt-out belongs to the workspace's
distribution configuration, as it would on a real Arch system whose kernel
lacks Landlock.

### 7.1 Debian/Ubuntu apt sandbox under PRoot

apt drops download methods to the `_apt` user with `setresuid`. PRoot's
guest root is emulated (the kernel still sees the Android app UID), so the
privilege drop fails with `setresuid (1: Operation not permitted)` and
`apt update` / `apt install` abort with `Method http has died unexpectedly`.
Linexa's managed `/etc/apt/apt.conf.d/99linexa-lock-wait` drop-in therefore
also sets:

```conf
APT::Sandbox::User "root";
```

The package remains confined to the PRoot guest; this is not Android root and
adds no host privilege. Existing apt workspaces adopt the drop-in on their
next launch without a rootfs reset.

---

## 8. Lifecycle

| Event | Bridge action |
|---|---|
| First terminal (default root or optional normal user) opens | `start()`: create marker and heartbeat, sweep abandoned requests, start polling. Idempotent. |
| Last terminal of the workspace closes | `stop()`: stop accepting requests, delete marker and heartbeat. Claimed handlers keep running and still write `status`. |
| Workspace stops | Same stop, before PTYs are destroyed. |
| App process dies | Marker remains stale but heartbeat stops; a waiting guest fails after 30 s with guidance. |
| Workspace rootfs path changes | The stale bridge is stopped and recreated against the new path. |
| App restart | A new bridge is created on the next terminal open; unclaimed stale requests are swept after 1 h, claimed abandoned ones after 24 h. |

`RootExecBridge` is Android-free (`java.io`/`java.nio` and coroutines), so its
claim, stream, and status state machine is covered by JVM tests.

---

## 9. Security properties and limits

The bridge does **not**:

- Change the caller's UID, environment, working directory, or process
  identity.
- Bypass Android's UID/SELinux model or grant host root.
- Read commands outside the workspace's own `/tmp`. Symlinked request
  directories are rejected, and `cmd` must be a regular, non-symlink file.
- Add world-writable directories. Guest `/tmp` and `/run` are already
  `1777`/workspace-owned.
- Accept NUL bytes or commands over 64 KiB.
- Fall back to executing a command as the caller when the bridge is
  unavailable.

Observable limits:

| Limit | Consequence | Alternative |
|---|---|---|
| No stdin/TTY forwarding | Interactive programs (`passwd`, editors, debconf prompts) cannot be answered; package installs need `-y`. | Root Shell; use noninteractive package operations |
| No Ctrl-C propagation | The helper can be interrupted, but the root-emulated command may continue until its timeout. | Root Shell, where job control is real |
| Runtime hardlink families | A hardlink family created after extraction can get an absolute host-path symlink target from PRoot. Emulated root resolves it; UID 1000 gets `ENOENT`. | `sudo <command>` or Root Shell until the rootfs is repaired |
| No sudo timestamp or password cache | `sudo -v`/`-k` are no-ops; every command runs directly. | — |
| Root is emulated | A workspace "root" has exactly the app's filesystem access. | — |
| Workspace-level trust | Root-first makes guest root the default in every profile; any process that can execute `/usr/local/bin/sudo` can run root-emulated commands (inherent to PRoot, where the app UID already owns the entire rootfs). | — |

---

## 10. Related documentation

- [`features/TERMINAL_AND_LINUX_RUNTIME.md`](./TERMINAL_AND_LINUX_RUNTIME.md) — PRoot launch paths, PTY, exec identities
- [`features/SECURITY_AND_PERMISSIONS.md`](./SECURITY_AND_PERMISSIONS.md) — security boundaries and the same-UID model
- [`decisions/ADR_REGISTER.md`](../decisions/ADR_REGISTER.md) — root-shell decision record
