# Security and Permissions

**Source locations:** `app/src/main/AndroidManifest.xml`,
`app/src/main/java/com/fem/linexa/domain/workspace/access/`,
`app/src/main/java/com/fem/linexa/domain/workspace/grants/`,
`app/src/main/java/com/fem/linexa/service/runtime/policy/`,
`app/src/main/java/com/fem/linexa/service/runtime/features/FeatureSettings.kt`,
`app/src/main/java/com/fem/linexa/service/commands/InstallCommandPolicy.kt`,
`app/src/main/java/com/fem/linexa/data/security/AndroidKeystoreSecretCipher.kt`,
`app/src/main/java/com/fem/linexa/data/repository/WorkspaceSecretAttributes.kt`,
`app/src/main/java/com/fem/linexa/service/workspace/VncPasswordMigrationManager.kt`,
`app/src/main/res/xml/backup_rules.xml`,
`app/src/main/res/xml/data_extraction_rules.xml`,
`app/src/main/res/xml/network_security_config.xml`

---

## 1. Purpose

This document describes Linexa's security boundaries, workspace permission
profiles, the permissions the app requests, how workspace secrets are stored,
what backups exclude, how archives are validated, and what the PRoot isolation
model does and does not provide.

---

## 2. Security boundaries

```
Android host (trusted computing base)
  ├── Android kernel and SELinux
  ├── Android permissions
  ├── Android Keystore
  └── App-private storage

Linexa app (single Android UID)
  ├── App process and in-memory secrets
  ├── Room database (workspace metadata)
  ├── SharedPreferences
  ├── App-private logs
  └── Bootstrap binaries in nativeLibraryDir

PRoot guest (same Android UID)
  ├── PRoot binary
  ├── Guest rootfs (app-private directory)
  └── Guest processes (shell, sshd, Xvnc, feature daemons)

Shared storage (opt-in app-owned folder: {externalFilesDir}/shared → /mnt/shared)
SAF folder grants (persisted grant records only; no guest mirror/sync yet)
Network (Android host stack, shared with the host)
```

PRoot is path translation, not kernel namespace or cgroup isolation. A guest
process runs as the app's Android UID. Workspace-to-workspace isolation is
therefore **advisory**: it prevents accidental cross-workspace file access
through the normal UI and runtime paths, but it is not a kernel security
boundary. The app does not claim otherwise.

---

## 3. Enforcement levels

| Area | Level | Mechanism |
|---|---|---|
| RootFS archive extraction | Enforced | Path and entry validation before extraction (`RealArchiveValidator`, `ArchiveEntryPath`) |
| Backup exclusion | Enforced (scoped) | `backup_rules.xml`, `data_extraction_rules.xml` |
| VNC password at rest | Enforced | AES-GCM envelope under an Android Keystore key |
| Shared storage at `/mnt/shared` | Enforced in argv (not a kernel boundary) | Feature toggle resolved by `WorkspaceLaunchPolicy`; `{externalFilesDir}/shared:/mnt/shared` only when on and the folder exists |
| SAF folder grants | Records only | Typed grants, persisted read+write permission, ancestry/overlap checks and grant lifecycle exist; no mirror, sync, PRoot bind or picker UI is wired yet |
| Guest network exposure | Advisory | Host network stack; no guest firewall by default |
| Workspace-to-workspace isolation | Advisory | PRoot path translation, same UID |
| Root-emulated sessions | Workspace trust (default terminal in every profile) | `WorkspaceAccessPolicy.rootEmulationAllowed`; separate `-0` PRoot process, no host privilege. Profiles still gate integrations and custom bind mounts |
| Custom launch mounts (`config.yaml` binds) | Enforced in argv (not a kernel boundary) | `WorkspaceLaunchPolicy` + `BindPathPolicy`: canonical allowlist, denied roots, symlink escape, typed diagnostic |
| Catalog install commands | Advisory (warning) / enforced in strict validation | `InstallCommandPolicy`: pipe-to-interpreter requires a pinned URL + digest; strict mode skips/rejects the offending catalog entry |
| SELinux execution of bundled binaries | Enforced | `nativeLibraryDir` is executable under the app's SELinux label |

### 3.1 Workspace access profiles

New workspaces choose an access profile on the install confirmation card; the
persisted block lives in workspace `attributes` (`linexa.access.schema` +
`linexa.access.profile`) with no Room schema change. An absent, blank or
unknown profile resolves fail-safe to `Legacy`; existing workspaces are never
silently migrated.

| Profile | Starting defaults |
|---|---|
| `Restricted` | All toggle-backed integrations off; custom bind mounts denied |
| `Recommended` (default for new installs) | Clipboard, notifications, audio, shared storage and `open-url` on; SSH, GPU and microphone off; custom bind mounts denied |
| `Extended` | Same toggle defaults as Recommended; custom bind mounts allowed (paths still validated) |
| `Legacy` | Pre-profile workspaces keep their historical feature defaults and custom bind mounts; never assigned to a new workspace |

Root-first terminal policy (2026-12-23): every newly created interactive
terminal launches as guest root inside PRoot (`proot -0`, `HOME=/root`, cwd
`/root`) in **every** profile. This is emulated guest UID 0, not Android root:
it adds no host privilege or Android permission. The `linexa` normal-user
account remains available only through the explicit Normal user shell action.
Profiles still gate the optional integrations, custom bind mounts and the
remaining capabilities listed below.

The profile is a default layer. For toggle-backed capabilities the explicit
per-workspace `featureToggles` value is the user's decision and wins over the
profile; a non-Legacy workspace stores only explicit overrides. A `Custom`
badge appears when an explicit choice differs from the profile default.
Android authorization and device support are subtract-only gates. Changing a
profile would require a restart, and a profile-switching UI for existing
workspaces is not implemented; individual feature toggles remain editable in
**Permissions & Integrations**.

Network access is **not** restricted by the profile: every workspace shares
the host network stack (ADR-39). The UI states this explicitly.

---

## 4. Permissions

Declared in `AndroidManifest.xml`:

| Permission | Use |
|---|---|
| `INTERNET` | RootFS downloads, update checks, guest network access |
| `ACCESS_NETWORK_STATE` | Network posture and DNS discovery |
| `FOREGROUND_SERVICE` | Foreground runtime service |
| `FOREGROUND_SERVICE_SPECIAL_USE` | `RuntimeService` (`workspace-runtime`) and `ImportService` (`rootfs-import`) |
| `FOREGROUND_SERVICE_DATA_SYNC` | `DownloadService` and download work |
| `POST_NOTIFICATIONS` | Runtime and download notifications (runtime permission on Android 13+) |
| `RECORD_AUDIO` | Workspace microphone bridge — requested only when the user enables the opt-in `mic` feature; capture runs only while a guest reader has the FIFO open |
| `MANAGE_EXTERNAL_STORAGE` | Opt-in all-files access for the file manager on Android 11+ |
| `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` | Opt-in request to keep long sessions alive |
| `WAKE_LOCK` | Opt-in partial wake lock with a time limit |
| `REQUEST_INSTALL_PACKAGES` | In-app update installation through Android's PackageInstaller confirmation |

The app does not request Android root. `MANAGE_EXTERNAL_STORAGE` is not required
for normal operation; the SAF file manager works with a user-selected tree. The
SAF `DocumentsProvider` is exported with the platform
`android.permission.MANAGE_DOCUMENTS` permission, so only the system document
picker can bind to it. The optional, non-required
`android.hardware.microphone` feature is also declared so devices without a
microphone report microphone support as unavailable instead of blocking
installation.

### 4.1 Per-capability permission state

**Permissions & Integrations** (inside a workspace's Features tab) distinguishes
the profile decision from the Android grant. Two capabilities have a real
runtime gate: `POST_NOTIFICATIONS` and `AUDIO_INPUT` (`RECORD_AUDIO`).

For notifications:

- the current state is read with `ContextCompat.checkSelfPermission`; below
  API 33 it is reported as "not required", not as "granted";
- the system dialog is launched only from the explicit **Allow notifications**
  action — entering the workspace or opening the tab never asks; the workspace
  entry graph holds no permission launcher, and the runtime's foreground
  service starts regardless (the notification is hidden while the grant is
  missing);
- after a request result plus `shouldShowRequestPermissionRationale() == false`
  the UI classifies the grant as permanently denied and offers the app's
  notification settings instead of a dialog that would not appear;
- returning from the dialog or from system settings re-resolves the access
  state; no workspace is restarted.

For the microphone (`mic`, added 2026-12-25):

- the feature is off by default in every profile; the manifest declares
  `RECORD_AUDIO` and an optional, non-required `android.hardware.microphone`
  feature (devices without a microphone report the capability as unsupported);
- `RECORD_AUDIO` is requested only from the explicit mic enable/allow action in
  the Features tab; entering the workspace or opening the tab never asks;
- the toggle is persisted only after the grant; the UI distinguishes not
  granted, denied and permanently denied (settings action) states;
- `WorkspaceMicSupervisor.reconcileMic` checks availability before any guest
  change: without the grant it reports `PermissionDenied` and runs **no** guest
  commands and opens **no** `AudioRecord`;
- recording is on-demand: the host capture pump opens the FIFO writer first,
  and `AudioRecord` starts only when a guest program opens the FIFO reader; it
  stops and is released when that reader closes, the toggle is turned off, or
  the session stops. Nothing is recorded or persisted on the host;
- revoking the grant while running is handled gracefully (state flips to
  permission denied / capture fails and the guest sees EOF instead of hanging).

No other manifest permission was added for the microphone work. Bluetooth,
location, camera and USB remain `Planned`/`Unsupported` rows with no switch
and no permission request. Launch diagnostics render localized explanations per
stable code without exposing raw host paths. See
[`AUDIO_AND_MICROPHONE.md`](./AUDIO_AND_MICROPHONE.md) for the full capture
lifecycle.

### 4.2 URL opening bridge (`open-url`)

`xdg-open <url>` inside a workspace is a bridge, not a shell-out to a desktop.
A POSIX shim writes a nonce-tagged record to `/var/spool/linexa-open-url`; the
host polls that directory and opens accepted URLs with the user's default
browser (ADR-47).

The guest is untrusted, so every record is hostile input until validated:

- **Scheme allowlist:** only `http` and `https`. `file:`, `javascript:`,
  `content:`, `data:`, `intent:`, `ftp:`, `mailto:` and every other scheme are
  rejected because they are not on the list. The host builds
  `Intent(ACTION_VIEW, Uri.parse(url))` itself; it never uses
  `Intent.parseUri`, and the guest cannot supply an action, component, extra or
  target package.
- **Bounded:** 8 KiB per record, 4096 characters per URL, 32 records per drain,
  256 remembered nonces per workspace.
- **Deception checks:** no embedded user-info (`https://trusted@evil.example`),
  no control characters, whitespace or backslashes, and a non-empty host is
  required.
- **One-shot:** every record is deleted, valid or not, so a malformed producer
  cannot make the spool grow or the host log forever. A URL is opened at most
  once per nonce; disabling the feature clears the nonce memory because the
  shim derives nonces from a reused guest pid.
- **No data read:** the bridge starts a browser. It does not read pages,
  cookies, history, accounts or other apps' data, and it does not expose a
  network listener.
- **Logging:** scheme + host only; OAuth query strings (codes, state, tokens)
  never reach logcat.

Residual risk: while the toggle is on, a malicious guest can ask the host to
open arbitrary http(s) URLs (phishing/spam). The user can turn `open-url` off,
which removes the shim and drains pending records. Device verification of the
actual browser launch remains outstanding.

### 4.3 AI-agent warning

The Apps launcher does not infer "AI agent" from an app's name, icon or launch
command. An application is an agent only when its schema-v2 catalog entry
carries the metadata tag `category_tags: [ai-agent]`; in the shipped catalog
that is `claude-code`. Future agents are added by tagging them, so an untagged
app never receives the warning.

An installed agent does **not** launch straight from its tile. The tap opens
the shared detail sheet, which always renders the warning before the Open
button. The warning states only measured facts:

- **Bridge state:** shared storage (`/mnt/shared`), clipboard and notifications
  are shown from the same resolved feature toggles the Features tab uses. An
  absent toggle is rendered as **unknown**, never as "off" and never as a
  guarantee that the bridge is closed.
- **Shared storage:** when the mount is on, the sheet says the agent can read
  and write files in `/mnt/shared` and offers **Turn off shared storage**,
  which closes the sheet and selects the Features tab. The toggle itself stays
  a user decision; the app does not silently change it.
- **Isolated cwd:** for agents with a launch command, an **Run in an isolated
  folder** switch defaults to on and starts the command in `~/projects/<slug>`.
  The slug is derived from the app id, restricted to `[a-z0-9._-]`, and never
  from the translated display name. The sheet says this is a separate working
  directory, **not a sandbox**: the process still runs as the workspace user
  and can `cd` elsewhere, read the environment and reach every bridge that is
  on.
- **Permission mode:** the sheet advises the tool's own ask/approval mode when
  the tool supports it. Linexa does not enforce a per-agent approval policy.

For a non-agent app whose catalog metadata declares `requires: [storage]`, the
sheet shows the resolved shared-storage state instead of repeating the
requirement as if it were satisfied. This is display-only; the launcher does
not enable storage on the app's behalf.

Scope limits: this is an advisory UI, not an enforcement boundary. It does not
filter what an agent reads or writes, does not run the agent as a different
Android UID, and does not replace the workspace permission profile. The
warning's presence is JVM-tested; the rendered sheet and the isolated-cwd
launch still need device visual verification.

### 4.4 Per-app launch profile (`AppLaunchProfile`)

The catalog's `launch` string is trusted project data. Everything a user adds on
top of it — cwd, extra argv, environment assignments, the emulated-root request
and the launch mode — lives in a per-app `AppLaunchProfile` on the workspace
row, not in the catalog YAML, and is composed into one command under the
launcher's control.

**Storage keys**

- `app.<id>.launch.cwd`, `app.<id>.launch.args`, `app.<id>.launch.asRoot`,
  `app.<id>.launch.mode` — non-secret fields.
- `app.<id>.env.<KEY>` — every environment value, regardless of its name, is
  encrypted at rest by `WorkspaceSecretAttributes` (AES-GCM via the Android
  Keystore). The profile has no "this one is secret" flag, so the stricter rule
  is applied to all values instead of guessing from the key name. Above the
  repository boundary values are plaintext; the catalog YAML and the Room row
  never contain them.

**Launch-time rules**

- **Typed argv, not a shell string.** `args` is stored as a JSON array of
  strings; each element is single-quoted (`'…'`, embedded `'` becomes `'\''`)
  before it reaches the shell. A corrupt JSON value degrades to "no extra
  args" — never to raw shell text — and an argument containing NUL refuses the
  launch.
- **Host env is not injectable.** Env names must match
  `[A-Za-z_][A-Za-z0-9_]*`, and every name in
  `AppLaunchProfile.PROTECTED_ENV_KEYS` is dropped. That set is pinned equal to
  `BootstrapManager.HOST_ENV_KEYS` by test, so `PATH`, `HOME`, `LD_PRELOAD`,
  `LD_AUDIT`, `PROOT_LOADER`, `PROOT_TMP_DIR`, `PROOT_GUEST_ENV_FILTER`,
  `TERMINFO`, `PROOT_NO_SECCOMP` and `LD_LIBRARY_PATH` cannot be overridden by
  a profile.
- **cwd is lexical and guest-scoped.** Accepted: `~`, `~/...`, or an absolute
  guest path. Rejected: `..` segments, control characters, backslashes, and
  anything else (`relative/path`, `~other`). PRoot confines guest `/` to the
  workspace rootfs, so an absolute path cannot address the Android host.
  Symlinks inside the guest are the guest's own namespace; this guard is
  deliberately lexical and does not resolve them.
- **asRoot is additive.** A profile can request emulated root
  (`openRootTerminal`, the same `-0` PRoot launch as the guest `sudo` bridge),
  but it cannot turn off a catalog entry's `launchAsRoot`. Emulated root grants
  no Android privileges. Root-first policy makes guest root the default
  terminal identity in every profile; the profile gate still governs the other
  capabilities and custom bind mounts.
- **mode is TERMINAL-only.** `LaunchMode` has one implemented value; an unknown
  stored token falls back to TERMINAL rather than inventing a destination.
- **Unreadable secret = omitted.** If the Keystore cannot decrypt an env value,
  the repository blanks it and writes
  `app.<id>.env.<KEY>.unreadable=true`. The launcher omits that name entirely
  instead of exporting `KEY=''`, so a blank credential is never presented as a
  valid one. The option is not silently dropped from the stored row.
- **Failure before allocation.** The profile is read from the repository and
  validated inside the launch coroutine before `openTerminal` /
  `openRootTerminal`; an invalid profile publishes a typed failure and opens no
  pty. A repository read failure is also a refusal, not a launch with partial
  settings.

The details page's **Run settings** form edits the same profile. It never
reads a stored env value back into the UI: the list shows names with "Stored
securely" (or "Unreadable" for a ciphertext the Keystore could not open), and
the value field is cleared after save. A save replaces only the fields the form
owns and preserves every stored env entry the user did not remove, including an
unreadable ciphertext. "Reset to defaults" is the only action that removes the
whole profile, and it asks for confirmation first.

**Residual risk.** The profile shapes the command the host writes into the guest
shell; it is not an OS sandbox. Correctly quoted values cannot break out of an
argument, but the launched program still runs with the workspace user's guest
privileges and reaches every bridge the workspace has enabled.

### 4.5 Catalog install policy (`InstallCommandPolicy`)

Built-in install commands live in the APK-signed catalog asset
(`assets/commands/quick_commands.yaml`), never in user data.
`InstallCommandPolicy` inspects every executable command — action nodes,
version patches and all four variant slots — and records typed findings:

- **Pipe-to-interpreter** — `curl … | bash`, `wget -qO- … | sh`,
  `bash <(curl …)`, `eval "$(curl …)"`. Accepted only when the same command
  pins the URL and carries a sha256/sha512 digest literal. A checksum file
  alone does not count, because that file is another download.
- **Download without checksum** — any fetch with a URL and no digest literal.
- **Unpinned URL** — a known redirect/alias host (`aka.ms`, `bit.ly`, …), a
  `latest`/`stable`/`current` path segment, or a path without a version-like
  token or commit hash.

`QuickCommandsCatalogParser.parse` defaults to **lenient** mode: findings are
returned in `Result.Parsed.policyFindings`, the loader logs them, and the
command stays available. **Strict** mode (`InstallPolicyMode.STRICT`, intended
for catalog CI) skips the offending action; a finding in a variant rejects the
whole application rather than one manager's command, because dropping a single
variant could fall back to another manager's command.

**What is enforced, and what is not.** The acceptance property is enforced by
test: the shipped catalog contains no pipe-to-interpreter command
(`InstallCommandPolicyTest.theShippedCatalogNeverPipesAFetchIntoAnInterpreter`).
Known debt is surfaced, not hidden: the OnlyOffice, VS Code and PyCharm
downloads currently have no digest, and two use unpinned URLs; strict mode
rejects them until the download-dependent catalog work records real digests.
The policy is a guardrail over project-owned, signed data — not a sandbox. A
pinned URL and a digest still rely on the vendor's server and on the digest
being correct; this build claims only that the bytes match the digest recorded
in the signed asset.

---

## 5. Workspace secrets

### 5.1 VNC password

- Field: `FeatureSettings.desktopVncPassword`, default empty; enabling the
  desktop generates a password unless the user has explicitly allowed a
  no-password desktop (`feature.desktop.vnc.allowUnauthenticated`).
- Stored in `WorkspaceMetadata.attributes` under
  `feature.desktop.vnc.password` as an AES-GCM envelope
  (`iv:ciphertext`, `AES/GCM/NoPadding`) written by
  `WorkspaceSecretAttributes`. The repository decrypts on read.
- Legacy plaintext values are rewritten at app start by
  `VncPasswordMigrationManager`. The migration is idempotent.
- If the Keystore cannot decrypt a value (for example after a restore to a new
  device), the row is marked
  `feature.desktop.vnc.password.unreadable=true`. The desktop refuses to start
  rather than running with an empty password; the ciphertext is kept.
- An empty password is not, by itself, permission to run unauthenticated:
  the start gates require the explicit consent flag
  (`desktopVncAllowUnauthenticated`, default false) and otherwise fail closed
  before Xvnc starts. The consent panel warns that any app on the device can
  reach a loopback-bound desktop.
- Encryption failure never falls back to storing plaintext.
- `FeatureSettings.toString` redacts the password.

While a desktop runs, the password is also present in memory and in the guest
file `~/.vnc/linexa-vnc-passwd` (mode 600). A RootFS export warns about guest
credentials and removes that file by default; the user can explicitly choose to
include credentials.

### 5.2 Secret redaction

`VNC_PASSWD_SECRET_REGEX` masks a legacy `printf … | vncpasswd` payload in
forensic argv dumps as defence in depth. VNC provisioning no longer puts the
password in the command: it is written to the guest process's stdin
(`execWithInput`), so the current path has no argv secret to redact. Runtime
trace records state transitions, not secret values.

The install/update log card and its Copy action never read
`JobState.output`/`message` directly. They go through `AppLogRedactor`, which
masks PEM private-key blocks, URL userinfo, bearer headers, credential query
parameters/signatures, `*TOKEN*`/`*SECRET*`/`*PASSWORD*` environment
assignments, `password=`/`token:` forms, explicit `--password`-style flags, and
the GitHub/AWS/JWT token shapes. A normal package-manager transcript is left
unchanged. The guarantee is pattern-based, not a claim that arbitrary
unrecognised secrets are detected; raw output is still bounded to 2,000
characters and is never persisted by this UI.

---

## 6. Backup and device transfer

`allowBackup="true"` is scoped by `backup_rules.xml` (Android 11 and below) and
`data_extraction_rules.xml` (Android 12+). Both exclude:

- `linexa.db`, `linexa.db-wal`, `linexa.db-shm`
- `workspaces/`
- `logs/`
- `bootstrap/`
- `linexa_settings.xml`

The exclusions cover cloud backup and device-to-device transfer. They do not
cover a user-initiated RootFS export or a manual copy of app-private files.

---

## 7. Network policy

Cleartext HTTP is disabled by default and allowed only for `127.0.0.1` and
`localhost`, which supports the WebView desktop mode. WebView navigation is
pinned to the loopback origin it was opened with; file and content access are
disabled. The server behind that origin is user-supplied: Linexa does not
authenticate it or control which interface it binds, so its own access controls
and bind address remain the user's responsibility.

See [`features/NETWORKING.md`](./NETWORKING.md) for DNS, hosts, and mirror
provisioning.

---

## 8. Archive validation

RootFS archives are validated before extraction:

- Entry paths are normalized and checked for traversal (`..`, absolute paths,
  empty segments).
- Symlink and hardlink targets are checked so a link cannot escape the
  extraction root.
- Entry counts and expanded sizes are bounded to reject archive bombs.
- Extraction uses the bundled GNU tar under PRoot after the JVM-side
  format/validation pass.

Invalid archives fail installation; no partial archive is activated as a
workspace. Remote catalog RootFS downloads also carry declared size/SHA-256
checks where the catalog supplies them; catalog/digest gaps that remain are
tracked for 0.3.x (see [`../../CHANGELOG.md`](../../CHANGELOG.md)).

---

## 9. Root-emulated execution

The guest `sudo` is not a setuid binary. PRoot rejects `setuid(0)` from an
emulated non-root identity, so `/usr/local/bin/sudo` asks the app through a
workspace-local mailbox, and `RootExecBridge` runs the command in a separate
`-0` PRoot one-shot process. Under the root-first terminal policy every newly
created interactive terminal is already guest root; **Root shell** remains an
explicit `-0` PTY action in Recent Sessions, and **Normal user shell (linexa)**
explicitly selects the preserved UID-1000 account.

Properties:

- The caller's UID, environment, and working directory are unchanged.
- The bridge accepts only regular, non-symlinked request directories inside
  the workspace's own `/tmp`.
- Commands are capped at 64 KiB and claimed atomically before execution.
- No host privilege, setuid bit, or Android permission is added.
- A missing bridge or dead heartbeat fails explicitly with exit code 125; there
  is no silent fallback to running the command as the caller.
- Under root-first, `WorkspaceAccessPolicy.rootEmulationAllowed` allows guest
  root in every profile, so the default terminal, Root Shell and the sudo
  bridge are available in all profiles. This is guest UID 0 inside PRoot only;
  the profile decision is still enforced at the operation layer and remains
  independent of Android permissions.

Important caveat: a guest can still attempt a distribution-provided setuid
`su`/`sudo` binary through PRoot. Guest UID 0 remains an emulated identity with
no Android host privilege, and PRoot is not a kernel boundary; see
[`features/ROOT_SHELL_AND_SUDO.md`](./ROOT_SHELL_AND_SUDO.md).
Fake-root launches continue to carry `PROOT_NO_SECCOMP=1`; removing or
narrowing that workaround is deferred pending on-device measurement and a
reproducer.

---

## 10. Limitations

- **PRoot is not a sandbox.** It does not create a separate kernel UID,
  namespace, or cgroup. A guest process can reach any file the app can reach.
- **Guest password file.** The VNC password is plaintext in the guest while
  the desktop runs. A RootFS export offers to remove it (the default), along
  with SSH private keys and GnuPG; "export as-is" is the user's explicit
  choice.
- **Backup exclusion is not export protection.** A user-initiated "export
  as-is" contains the guest filesystem, including the VNC passwd file; the
  default export removes credential paths but other guest secrets may remain.
- **Loopback binding depends on Xvnc version, and is not authentication.**
  Android has no per-app loopback isolation, so a no-password desktop is
  reachable by every app on the device; it is refused unless the user grants
  explicit consent. On guests without `-localhost` support the server may also
  listen beyond loopback; the post-start tri-state bind check stops a routable
  listener, and an unverifiable bind cannot pass as loopback-only.
- **Profile enforcement is argv-level, not kernel-level.** A `Restricted`
  workspace has no Shared Storage mount and no custom bind in its PRoot
  arguments, but a guest process still runs as the app's Android UID and can
  reach whatever that UID can reach. Guest root is the default terminal
  identity in every profile under the root-first policy; custom binds remain
  profile-gated. Neither is an OS sandbox.
- **Custom-bind allowlist is one directory.** Only canonical paths under
  `{externalFilesDir}/shared` are accepted. A bind to a user-selected SAF tree
  is never made. A path outside the allowlist is dropped with a typed
  diagnostic, never a fallback.
- **SAF folder grants are records only.** Grant persistence, runtime provider
  authority, ancestry checks, overlap rules and the persisted read+write
  permission lifecycle exist, but no mirror is created, nothing is bound into
  PRoot, no file is synchronized and no picker is connected to the UI. There is
  no read-only grant. Real SAF provider behaviour across reboot and
  device-level grant flows remain unverified.
- **Legacy workspaces keep historical defaults but lose arbitrary host
  binds.** An existing workspace without a profile still resolves as `Legacy`
  and keeps its historical feature defaults. A `config.yaml` bind to `/sdcard`,
  `/data`, `/proc` or another workspace is rejected explicitly instead of
  being passed to PRoot; the rejection is reported as `DEGRADED`.
- **Launch diagnostics are typed and localized, not a log viewer.** The launch
  policy reports stable code names to `WorkspaceHealthRegistry` (component
  `launch-policy`). The UI parses that detail into typed references and renders
  a localized explanation per code plus a bind index; the raw detail, guest
  path, source reference and any host path are never shown. There is no
  free-form "why was this bind denied?" detail screen.
- **Phantom-process limit is not managed.** Android may kill the app when it
  holds too many child processes. Settings → Access reports whether the
  platform monitor is on, off, or unknown and shows copy-only `adb` guidance;
  Linexa does not change the setting or prevent the kill.
- **SSH server is exposed on the guest network by default when enabled.**
  The SSH feature starts `sshd` inside the workspace without Linexa-managed
  network restriction; treat it like any other LAN-exposed service and use
  key authentication.
- **Supply chain and release signing.** CI actions are pinned to commit SHAs
  and all bundled arm64 ELF segments plus `libtermux.so` are 16 KiB aligned,
  but no SBOM or signature verification of build dependencies is produced,
  and the publication workflow requires repository signing secrets that are
  not committed. See [`../engineering/BUILD_AND_DEVELOPMENT.md`](../engineering/BUILD_AND_DEVELOPMENT.md)
  and [`../engineering/DEVICE_COMPATIBILITY.md`](../engineering/DEVICE_COMPATIBILITY.md).
- **GPU acceleration is not bundled.** The optional `gpu` bridge reports
  `UNAVAILABLE` because the VirGL host binaries are not shipped; guests use
  software rendering. See [`GPU_ACCELERATION.md`](./GPU_ACCELERATION.md).
- **Microphone capture.** Recording starts only when the guest opens the
  capture FIFO; audio output and microphone use default Android media/mic
  routes without audio-focus management. See
  [`AUDIO_AND_MICROPHONE.md`](./AUDIO_AND_MICROPHONE.md).

---

## 11. Related documentation

- [`features/DESKTOP_AND_VNC.md`](./DESKTOP_AND_VNC.md) — VNC authentication and binding
- [`features/ROOT_SHELL_AND_SUDO.md`](./ROOT_SHELL_AND_SUDO.md) — root shell and bridge protocol
- [`features/NETWORKING.md`](./NETWORKING.md) — DNS, mirrors, cleartext policy
- [`architecture/DATA_AND_PERSISTENCE.md`](../architecture/DATA_AND_PERSISTENCE.md) — Room schema and `attributes`
