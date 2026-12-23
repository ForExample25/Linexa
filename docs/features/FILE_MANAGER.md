# File Manager

**Source locations:** `app/src/main/java/com/fem/linexa/ui/screens/filemanager/`,
`app/src/main/java/com/fem/linexa/domain/filemanager/`,
`app/src/main/java/com/fem/linexa/ui/misc/LinexaDocumentsProvider.kt`,
`app/src/main/java/com/fem/linexa/service/runtime/WorkspaceFileManager.kt`

---

## 1. Purpose

The file manager browses and edits files inside a workspace's RootFS, browses
shared Android storage through the Storage Access Framework (SAF), and exposes
installed workspace rootfs trees and the shared storage mount as SAF document
providers. The same
`FileManager` interface also provides the guest-side primitives used by the
installer and other features.

---

## 2. Scope

In scope:

- File manager screen, selection, copy/cut/paste, rename, delete, search, sort
- File creation from templates and folder creation
- Text editor with syntax highlighting and dirty-state tracking
- Binary-safe streaming import/export (multiple files and whole folders)
- Collision policy, transfer progress/cancellation, read-only viewer
- SAF document provider (`LinexaDocumentsProvider`)
- Guest-side file operations (`FileManager`, `WorkspaceFileManagerImpl`)

Out of scope:

- RootFS installation: [`architecture/DATA_AND_PERSISTENCE.md`](../architecture/DATA_AND_PERSISTENCE.md)
- Storage summary panels: [`features/WORKSPACE_AND_SESSIONS.md`](./WORKSPACE_AND_SESSIONS.md)

---

## 3. Architecture

| Component | Responsibility |
|---|---|
| `FileManagerScreen` | Compose UI: breadcrumbs, list, create/rename/delete actions, editor and viewer overlays |
| `FileManagerViewModel` | Navigation state, selection, search/sort, transfer clipboard, import/export, editor state |
| `FileTransferEngine` | Application-scoped streaming import/export: one transfer at a time, progress, collision policy, cancellation |
| `WorkspaceBinaryIo` / `WorkspaceBinaryIoImpl` | Byte-oriented rootfs I/O, `/mnt/shared` mapping, free-space and staging sweeps |
| `AtomicTreeWriter` | Confined staging file, fsync, atomic rename, stale-temp sweep |
| `FileManager` / `WorkspaceFileManagerImpl` | One-shot guest commands for list/read/write/create/delete/rename/copy/stat |
| `WorkspaceFileManager` | RootFS path resolution, storage measurement, and guest filesystem helpers |
| `LinexaDocumentsProvider` | SAF `DocumentsProvider` for installed workspace rootfs trees and the shared mount |
| `SyntaxHighlighter` | Token coloring for the text editor |

`FileManager` is bound to `WorkspaceFileManagerImpl` in `di/AppModule.kt`.
`WorkspaceFileManager` is a service-level type used by the runtime supervisor
and installer; it is exposed to the domain through narrow interfaces such as
`WorkspaceDiskStore` and `RootfsInspector`.

### 3.1 File listing

When the workspace rootfs is known and the path is not under a PRoot bind
mount, `listFiles` reads the directory directly from the host rootfs through
`HostFileAccess` and returns sorted entries with metadata. This avoids a PRoot
launch per navigation (ADR-19).

Otherwise it runs `LC_ALL=C ls -lA -- '<path>'` in the guest and parses the
result with `LsLongFormatParser`. Paths are single-quoted and passed after
`--`, so names beginning with `-` are treated as operands. A non-zero exit
returns `FileOpResult.Failure` with the guest's own error text rather than an
empty list.

The `FileManager` host fast path covers `list`, `read`, `stat`, `exists` and
regular-file `size` only; binary transfer and SAF writes use
`WorkspaceBinaryIo`/`AtomicTreeWriter` under the same containment rules. The
fast path resolves guest paths component-by-component with `NOFOLLOW`:
an absolute symlink target is re-anchored at the rootfs, a relative target is
resolved in the same stack, `..` never climbs above `/`, and expansion is
bounded at 40 hops. A cycle, a relative input path, an unknown rootfs, or any
path under a bind mount falls back to the guest. `FileManager` mutation
methods never use the host path; the separate binary/SAF write paths apply the
same containment and symlink rules.

Bind-mounted guest prefixes are excluded because their host directory is not
what PRoot shows the guest: `/dev`, `/proc`, `/sys`, `/run`, `/mnt/shared`,
and every `linexa.launch.bindMounts` destination from `config.yaml`.

### 3.2 Reading and writing

- **Read:** on the host fast path, the file is read as bytes and decoded as
  UTF-8. On the guest fallback, `base64 -- '<path>'` is decoded host-side,
  which keeps trailing whitespace and empty files byte-exact even though the
  one-shot exec bridge trims captured output. Invalid base64 fails the read
  instead of returning corrupted text.
- **Write:** a quoted heredoc (`cat > '<path>' <<'LINEXA_EOF'`) whose
  delimiter is chosen so it cannot occur in the content. The body is passed
  verbatim: no variable, backtick, or backslash expansion. Empty content
  produces a truly empty file; content that does not end in a newline gets
  exactly one added because the heredoc terminator must start a line.
- **Other operations:** `mkdir`, `touch`, `rm -rf`, `mv -n`, `cp -r`, and
  `du -sk` follow the same rule: assert the expected preconditions, pass the
  guest's failure through, and report success only on exit code 0.

### 3.3 Editor and save pipeline

The editor keeps one authoritative buffer in `FileEditorState.text`. The
Compose text field owns IME and selection state and reports changes through
`onTextChange`; it is initialized once when asynchronous content arrives.

Saving:

```
save tap
  → saving = true synchronously
  → snapshot textToWrite = current text
  → FileManager.writeFile(..., textToWrite)
  → guest heredoc runs to completion; exit code becomes FileOpResult
  → success: current (path-guarded) state gets original = textToWrite
             and saving = false; text typed during the write stays dirty
  → failure: saving = false, buffer intact, guest reason shown
```

Reopening a file reads the bytes on disk; no cached buffer is reused. Read
completions are path-guarded so a late result cannot populate a different
file's editor or reopen a closed one.

### 3.4 Import, export, viewing

Import and export run through the application-scoped `FileTransferEngine`
(`service/transfer/`), not the ViewModel. The engine accepts any `content://`
URI from `OpenMultipleDocuments`, or a tree walked from `OpenDocumentTree`,
and copies with a fixed 64 KiB buffer. Unknown provider sizes, zero-byte
files, NUL-containing payloads and arbitrary binary data are supported; no
payload byte is ever decoded as text or placed in a shell argument.

Writes are staged in the destination directory by `AtomicTreeWriter`
(`core/filesystem/`): the stream is flushed and `fsync`ed, the destination is
re-resolved through `RootfsPathGuard`, and the staging file is atomically
renamed over the target. Failure or cancellation deletes the staging file, so
the destination is either untouched or complete. Stale
`.linexa-import-<uuid>.tmp` files are swept from the destination and from each
imported folder; SAF listings hide them.

Collisions are explicit (`REPLACE`, `KEEP_BOTH`, `SKIP`) and apply to the
whole batch. A same-name race fails that item instead of overwriting it; a
`KEEP_BOTH` result is reported, and skipped files are counted separately from
imported and failed ones. The transfer card shows the current file, bytes,
speed, completed/failed/skipped counts, and a cancel action. A failed or
cancelled SAF export deletes the destination document (or truncates it when
the provider refuses deletion) so an incomplete export never appears as an
empty success.

The viewer classifies by extension before reading. Text is size-capped,
images are downsampled from a stream, and audio, video, PDF, archives,
executables and unknown binaries get an information screen rather than a
decoded-text view.

### 3.5 SAF document provider

`LinexaDocumentsProvider` exposes two roots: `Linexa`, with one entry per
installed workspace whose status is `Ready` and whose rootfs passes the launch
validator, and `Public`, the shared mount bound into every guest at
`/mnt/shared`. Directories advertise create support; files advertise write,
delete, and rename. `openDocument` supports read and write modes.
`isChildDocument` lets clients test containment.

Document IDs are validated by `LinexaDocumentsMapping`: no `..`, no absolute
paths, and no empty segments. Every resolved `File` is checked canonically
against its root before use, and create/rename names are validated before any
filesystem call.

Every mutation goes through `WorkspaceMutationPolicy`. While a workspace is
`Starting`, `Running` or `Stopping`, user data (`/home`, `/root`, `/tmp`,
`/var/tmp`, `/mnt/shared`) remains writable, because the rootfs integrity
classifier does not verify those subtrees live and PRoot maps app-owned files
to the guest identity. `SYSTEM` paths and every PRoot bind-mount prefix are
refused while running. The rootfs root itself is never deletable or renameable
through SAF; creating directly in it is allowed only while stopped. The
`Public` root stays writable because it is the shared mount rather than
workspace state. Liveness and bind-mount lookup failures fail closed.

Writable documents are staged by `AtomicDocumentWriteSession`. The final name
is installed only on a clean release with no callback I/O error; a failed
write discards the staging file. Staging names are hidden from listings,
refused as create/rename names, and stale ones are swept while listing.
Document flags (`DIR_SUPPORTS_CREATE`, `SUPPORTS_WRITE/DELETE/RENAME`) are
computed from the same policy, so a destination the provider would refuse is
not advertised as writable.

### 3.6 Create menu

The "+" control is a sibling of the file list inside the screen's root `Box`,
anchored to the bottom center with navigation-bar padding. It is not a child
of the scrolling list, so it does not scroll away. A transparent scrim closes
the menu on an outside tap and blocks taps to rows and header actions while
the menu is open.

---

## 4. Limitations

- **Editor write size ceiling.** A text-editor save still travels through
  `sh -c` as one argv element, heredoc included. The kernel limits a single
  argument to roughly 128 KiB (`MAX_ARG_STRLEN`), so very large editor buffers
  fail at exec with `E2BIG`. The UI reports the failure; it never truncates
  silently. This ceiling applies to `FileManager.writeFile` only — binary
  imports and exports stream through `WorkspaceBinaryIo` and are not capped by
  it.
- **Process death during a transfer.** The engine is application-scoped but
  not a foreground service, so Android may kill a long transfer when the
  process is backgrounded. The destination is untouched in that case; the
  staging file is reclaimed by the next import sweep (or a SAF listing).
- **UTF-8 decoding for text.** Editor and text-viewer reads are decoded as
  UTF-8 host-side, so files in other encodings may not round-trip. Binary
  import/export and the image preview path do not decode payload bytes.
- **Android storage browsing.** Shared-storage access depends on the SAF tree
  grant the user selected; without it only app-private locations are visible.
  The overview's all-files path (`MANAGE_EXTERNAL_STORAGE`) exists only on
  Android 11+; on Android 9/10 the app declares no legacy broad-storage
  permission, so the Android-storage section reports access as not granted and
  SAF import/export remains the supported route.

---

## 5. Related documentation

- [`architecture/DATA_AND_PERSISTENCE.md`](../architecture/DATA_AND_PERSISTENCE.md) — RootFS layout and installation
- [`architecture/RUNTIME_ARCHITECTURE.md`](../architecture/RUNTIME_ARCHITECTURE.md) — runtime and the one-shot exec bridge still used for mutations and bind-mounted paths
- [`decisions/ADR_REGISTER.md`](../decisions/ADR_REGISTER.md) — ADR-19, the host fast path and its exclusions
- [`features/WORKSPACE_AND_SESSIONS.md`](./WORKSPACE_AND_SESSIONS.md) — workspace storage summary
