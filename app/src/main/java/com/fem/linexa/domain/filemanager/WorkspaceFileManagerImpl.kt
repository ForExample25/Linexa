package com.fem.linexa.domain.filemanager

import com.fem.linexa.core.filesystem.AtomicTreeWriter
import com.fem.linexa.domain.runtime.CommandResult
import com.fem.linexa.domain.runtime.CommandExecutor
import java.io.IOException
import java.util.Base64
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Guest-side file operations, executed as one-shot commands inside the
 * workspace's PRoot rootfs.
 *
 *  changed two things about every method here:
 *
 * 1. **Failures are returned, not disguised.** Each operation used to map a
 *    non-zero exit to a plausible success value (`emptyList()`, `""`,
 *    `false`), so a broken runtime looked like an empty directory and a
 *    blank file. Now every method returns [FileOpResult] carrying the guest's
 *    own error text.
 * 2. **Listing is parsed by [LsLongFormatParser]**, a pure function, instead
 *    of by fixed field index inline (which read the filename from the *time*
 *    column — see that class's KDoc).
 *
 * Every path is still single-quoted for the guest shell ([sh]), and every
 * command that takes a path now also passes `--` so a name beginning with `-`
 * cannot be read as an option (`rm -rf '-rf'` is a quoted operand, but
 * `rm -rf -- '-rf'` is unambiguous, and busybox and coreutils both honour it).
 */
@Singleton
class WorkspaceFileManagerImpl @Inject constructor(
    private val rootfsLocator: WorkspaceRootfsLocator
) : FileManager {

    /**
     * the host-side fast path, or null when the workspace has no live
     * rootfs (or the caller is a JVM test). Every read-only operation tries
     * it first and falls back to the guest command on null.
     */
    private fun hostAccess(workspaceId: String): HostFileAccess? =
        rootfsLocator.viewFor(workspaceId)
            ?.let(::HostFileAccess)
            ?.takeIf { it.available }

    /**
     *  (LNX037-): runs a host-side fast-path [block] on
     * [Dispatchers.IO], including the locator lookup.
     *
     * The callers of this class (e.g. `FileManagerViewModel`) launch on
     * `viewModelScope`, i.e. Main. [hostAccess] itself touches the disk
     * (`rootfs.isDirectory`, two `lastModified()` stamps, a possible
     * `config.yaml` parse) and every [HostFileAccess] call does a directory
     * stream plus several attribute reads per entry — all of it was running on
     * the main thread, in the one place (large guest directories) where the
     * work grows with the data. Only the guest-command fallback ran off-Main.
     *
     * Behaviour is otherwise identical: same null-means-fall-back contract,
     * same exceptions, same cancellation (`withContext` is cooperative).
     */
    private suspend fun <T : Any> onHost(
        workspaceId: String,
        block: (HostFileAccess) -> T?
    ): T? = withContext(Dispatchers.IO) { hostAccess(workspaceId)?.let(block) }

    /**
     * Single-quote a path for safe interpolation into a shell command.
     * Fixes a shell-injection gap found in the security audit: paths
     * coming from file-manager navigation were previously interpolated
     * unescaped into `ls`/`cat`/`rm`/`mv`/`cp` commands.
     */
    private fun sh(path: String): String = "'" + path.replace("'", "'\\''") + "'"

    override suspend fun listFiles(
        runtimeBinder: CommandExecutor,
        workspaceId: String,
        path: String
    ): FileOpResult<List<FileInfo>> {
        // an app-private rootfs needs no PRoot process to be listed.
        onHost(workspaceId) { it.list(path) }?.let { return FileOpResult.Ok(it) }
        // -A: include dotfiles but not `.`/`..`. The parser drops those two
        // anyway; asking `ls` not to emit them keeps the output honest.
        // LC_ALL=C: pins the date columns the parser matches to the POSIX
        // month names regardless of the guest's locale.
        val result = runtimeBinder.execCommand(workspaceId, "LC_ALL=C ls -lA -- ${sh(path)}")
        if (result.exitCode != 0) {
            return failure(result.exitCode, result, "Cannot open $path")
        }
        return FileOpResult.Ok(LsLongFormatParser.parse(path, result.output))
    }

    /**
     * Read [path]'s bytes exactly.
     *
     * The exec bridge captures one-shot output as a TRIMMED string
     * (`PRootContainerRuntime.runProcess` calls `readText().trim()`), so a
     * plain `cat` cannot round-trip the file's own trailing whitespace: a
     * saved file ending in one or more blank lines came back without them,
     * the editor rendered a file that differed from what was just written,
     * and the next save persisted that loss to disk.
     *
     * base64 has no significant trailing whitespace, so the host-side trim
     * cannot cost payload: the body travels base64-encoded and is decoded on
     * the host for a byte-exact string. Decoding (line wraps included) is
     * whitespace-insensitive; an empty file reads as "" both ways. If the
     * captured output is not valid base64 (stderr merged into stdout is the
     * only realistic route here), the read FAILS loudly instead of returning
     * corrupted content — a corrupt cell must never render as a blank file.
     */
    override suspend fun readFile(
        runtimeBinder: CommandExecutor,
        workspaceId: String,
        path: String
    ): FileOpResult<String> =
        when (val result = readBytes(runtimeBinder, workspaceId, path)) {
            is FileOpResult.Ok -> FileOpResult.Ok(result.value.decodeToString())
            is FileOpResult.Failure -> result
        }

    override suspend fun readTextForEditing(
        runtimeBinder: CommandExecutor,
        workspaceId: String,
        path: String
    ): FileOpResult<String> =
        when (val result = readBytes(runtimeBinder, workspaceId, path)) {
            is FileOpResult.Ok -> StrictUtf8.decodeOrNull(result.value)
                ?.let { FileOpResult.Ok(it) }
                ?: FileOpResult.Failure(FileManager.EXIT_NOT_UTF8, "Not a UTF-8 text file: $path")
            is FileOpResult.Failure -> result
        }

    private suspend fun readBytes(
        runtimeBinder: CommandExecutor,
        workspaceId: String,
        path: String
    ): FileOpResult<ByteArray> {
        // byte-exact host read; no base64 round-trip needed.
        onHost(workspaceId) { it.readBytes(path) }?.let { return FileOpResult.Ok(it) }
        val result = runtimeBinder.execCommand(workspaceId, "base64 -- ${sh(path)}")
        if (result.exitCode != 0) {
            return failure(result.exitCode, result, "Cannot read $path")
        }
        val compact = result.output.filterNot { it == '\n' || it == '\r' }.trim()
        val bytes = try {
            Base64.getDecoder().decode(compact)
        } catch (_: IllegalArgumentException) {
            return FileOpResult.Failure(-2, "Cannot read $path: unreadable command output")
        }
        return FileOpResult.Ok(bytes)
    }

    /**
     * Write [content] to [path] byte-exactly, replacing the file atomically.
     *
     * The content never becomes part of a shell *word the runtime reads*: the
     * previous heredoc put the whole buffer into one `sh -c` argument, so it
     * failed above Linux's 128 KiB per-argument limit, added a newline to
     * content that had none, truncated the destination before writing, and let
     * text such as `apt update` inside a file push the save into the package
     * queue (LIN-AUD-001..004).
     *
     * Two routes:
     *  - **host**: a regular file (or a new one) inside the rootfs is staged
     *    and renamed by [AtomicTreeWriter]; permissions are preserved and
     *    symlinks are followed, so the link itself survives;
     *  - **guest**: bind-mounted paths, hard-linked, read-only or special
     *    files are written by [guestWriteScript] in bounded base64 chunks.
     */
    override suspend fun writeFile(
        runtimeBinder: CommandExecutor,
        workspaceId: String,
        path: String,
        content: String
    ): FileOpResult<Unit> {
        val bytes = content.toByteArray(Charsets.UTF_8)
        onHost(workspaceId) { hostWrite(it, path, bytes) }?.let { return it }
        return guestWrite(runtimeBinder, workspaceId, path, bytes)
    }

    /** Null when this write has to go through the guest instead. */
    private fun hostWrite(access: HostFileAccess, path: String, bytes: ByteArray): FileOpResult<Unit>? {
        val target = access.atomicWriteTarget(path) ?: return null
        val pending = AtomicTreeWriter.open(target.root, target.guestPath) ?: return null
        return pending.use { write ->
            try {
                write.stream.write(bytes)
                when (val committed = write.commit()) {
                    is AtomicTreeWriter.Result.Committed -> FileOpResult.Ok(Unit)
                    is AtomicTreeWriter.Result.Failed ->
                        FileOpResult.Failure(-2, "Cannot write $path: ${committed.reason}")
                    AtomicTreeWriter.Result.Cancelled ->
                        FileOpResult.Failure(-2, "Cannot write $path: cancelled")
                }
            } catch (e: IOException) {
                // The destination is untouched; `use` removes the staging file.
                FileOpResult.Failure(-2, "Cannot write $path: ${e.message}")
            }
        }
    }

    private suspend fun guestWrite(
        runtimeBinder: CommandExecutor,
        workspaceId: String,
        path: String,
        bytes: ByteArray
    ): FileOpResult<Unit> {
        // The staging name matches AtomicTreeWriter's, so a file left behind by
        // a killed command is hidden and swept like any other staging file.
        val temp = "${AtomicTreeWriter.TEMP_PREFIX}${UUID.randomUUID()}.tmp"
        val encoder = Base64.getEncoder()
        val pathArg = encoder.encodeToString(path.toByteArray(Charsets.UTF_8))
        var offset = 0
        do {
            val end = minOf(offset + GUEST_WRITE_CHUNK_BYTES, bytes.size)
            val command = guestWriteScript(
                pathArg = pathArg,
                tempName = temp,
                chunk = encoder.encodeToString(bytes.copyOfRange(offset, end)),
                first = offset == 0,
                last = end == bytes.size,
                totalBytes = bytes.size
            )
            val result = runtimeBinder.execCommand(workspaceId, command)
            if (result.exitCode != 0) return failure(result.exitCode, result, "Cannot write $path")
            offset = end
        } while (offset < bytes.size)
        return FileOpResult.Ok(Unit)
    }

    /**
     * One POSIX-sh step of a staged write. The path and the data are only ever
     * present as single-quoted base64, so neither can be expanded by the shell
     * or recognised as a command by `PackageOperationClassifier`.
     */
    private fun guestWriteScript(
        pathArg: String,
        tempName: String,
        chunk: String,
        first: Boolean,
        last: Boolean,
        totalBytes: Int
    ): String = buildString {
        appendLine("p=\$(printf %s '$pathArg' | base64 -d; echo x); p=\${p%x}")
        appendLine("if [ -L \"\$p\" ]; then p=\$(readlink -f -- \"\$p\") || exit 1; fi")
        appendLine("[ -d \"\$p\" ] && { echo 'Is a directory' >&2; exit 1; }")
        appendLine("d=\${p%/*}; t=\$d/$tempName")
        if (first) {
            appendLine("[ -e \"\$p\" ] && [ ! -w \"\$p\" ] && { echo 'Permission denied' >&2; exit 1; }")
            // /tmp is the fallback when the folder itself cannot take a file
            // (for example /proc/sys), where only an in-place write can work.
            appendLine("( : > \"\$t\" ) 2>/dev/null || t=/tmp/$tempName")
            // Copy first so that `>` below keeps the original mode and owner.
            appendLine("if [ -f \"\$p\" ]; then cp -p -- \"\$p\" \"\$t\" 2>/dev/null; fi")
            appendLine("printf %s '$chunk' | base64 -d > \"\$t\" || { rm -f -- \"\$t\"; exit 1; }")
        } else {
            appendLine("[ -f \"\$t\" ] || t=/tmp/$tempName")
            appendLine("[ -f \"\$t\" ] || { echo 'Staging file is missing' >&2; exit 1; }")
            appendLine("printf %s '$chunk' | base64 -d >> \"\$t\" || { rm -f -- \"\$t\"; exit 1; }")
        }
        if (last) {
            appendLine("s=\$(wc -c < \"\$t\")")
            appendLine("[ \$((s)) -eq $totalBytes ] || { rm -f -- \"\$t\"; echo 'Incomplete write' >&2; exit 1; }")
            // Devices, hard-linked files and unwritable folders are written in
            // place, as a shell redirect would; everything else is renamed.
            appendLine(
                "if [ -e \"\$p\" ] && { [ ! -f \"\$p\" ] || " +
                    "[ \"\$(stat -c %h -- \"\$p\" 2>/dev/null || echo 1)\" -gt 1 ] || " +
                    "[ \"\${t%/*}\" != \"\$d\" ]; }; then cat \"\$t\" > \"\$p\"; " +
                    "else mv -f -- \"\$t\" \"\$p\"; fi"
            )
            appendLine("r=\$?; rm -f -- \"\$t\"; exit \$r")
        }
    }

    override suspend fun createDirectory(
        runtimeBinder: CommandExecutor,
        workspaceId: String,
        path: String
    ): FileOpResult<Unit> {
        // No `-p`: silently succeeding on an existing directory would report
        // "Created folder" for a folder the user did not create.
        val result = runtimeBinder.execCommand(workspaceId, "mkdir -- ${sh(path)}")
        return unit(result, "Cannot create $path")
    }

    override suspend fun createFile(
        runtimeBinder: CommandExecutor,
        workspaceId: String,
        path: String
    ): FileOpResult<Unit> {
        // Existence is asserted first so "Created file" means a NEW file —
        // a plain `touch` would exit 0 on an existing path and silently
        // rewrite only its mtime while the UI claimed success.
        if (exists(runtimeBinder, workspaceId, path)) {
            return FileOpResult.Failure(-5, "Already exists: $path")
        }
        val result = runtimeBinder.execCommand(workspaceId, "touch -- ${sh(path)}")
        return unit(result, "Cannot create $path")
    }

    override suspend fun statFile(
        runtimeBinder: CommandExecutor,
        workspaceId: String,
        path: String
    ): FileOpResult<FileInfo> {
        // `ls -ld` without a guest process.
        onHost(workspaceId) { it.stat(path) }?.let { return FileOpResult.Ok(it) }
        // Same listing machinery as [listFiles] with `-d` (the entry itself,
        // not its children) — one parser, one truth about the columns.
        val result = runtimeBinder.execCommand(workspaceId, "LC_ALL=C ls -ld -- ${sh(path)}")
        if (result.exitCode != 0) {
            return failure(result.exitCode, result, "Cannot inspect $path")
        }
        val parsed = LsLongFormatParser.parse(parentDirOf(path), result.output)
        val entry = parsed.firstOrNull()
            ?: return FileOpResult.Failure(result.exitCode, "Cannot inspect $path")
        return FileOpResult.Ok(entry)
    }

    /** The displayed parent directory for a stat path (only used for joinPath). */
    private fun parentDirOf(path: String): String {
        val trimmed = path.trimEnd('/')
        val idx = trimmed.lastIndexOf('/')
        return when {
            idx <= 0 -> "/"
            else -> trimmed.substring(0, idx)
        }
    }

    override suspend fun delete(
        runtimeBinder: CommandExecutor,
        workspaceId: String,
        path: String
    ): FileOpResult<Unit> {
        // `rm -rf` exits 0 on a path that does not exist, so a wrong path
        // reported a successful delete (the listing bug made every path
        // wrong). Existence is asserted first so "Deleted" means it was there.
        if (!exists(runtimeBinder, workspaceId, path)) {
            return FileOpResult.Failure(-3, "No longer exists: $path")
        }
        val result = runtimeBinder.execCommand(workspaceId, "rm -rf -- ${sh(path)}")
        return unit(result, "Cannot delete $path")
    }

    override suspend fun rename(
        runtimeBinder: CommandExecutor,
        workspaceId: String,
        oldPath: String,
        newPath: String
    ): FileOpResult<Unit> {
        // -n: never overwrite an existing destination. A rename that silently
        // clobbers another file is data loss the user did not ask for.
        val result = runtimeBinder.execCommand(workspaceId, "mv -n -- ${sh(oldPath)} ${sh(newPath)}")
        if (result.exitCode != 0) {
            return failure(result.exitCode, result, "Cannot rename to $newPath")
        }
        // busybox `mv -n` exits 0 when it refuses, so confirm the move happened.
        if (exists(runtimeBinder, workspaceId, oldPath)) {
            return FileOpResult.Failure(-4, "Already exists: $newPath")
        }
        return FileOpResult.Ok(Unit)
    }

    override suspend fun copy(
        runtimeBinder: CommandExecutor,
        workspaceId: String,
        source: String,
        dest: String
    ): FileOpResult<Unit> {
        val result = runtimeBinder.execCommand(workspaceId, "cp -r -- ${sh(source)} ${sh(dest)}")
        return unit(result, "Cannot copy to $dest")
    }

    override suspend fun exists(runtimeBinder: CommandExecutor, workspaceId: String, path: String): Boolean {
        // host existence is authoritative for non-bind-mounted paths.
        onHost(workspaceId) { it.exists(path) }?.let { return it }
        // -e follows symlinks, so a dangling link would read as absent; -L
        // catches the link itself, which for delete/rename purposes exists.
        val result = runtimeBinder.execCommand(workspaceId, "test -e ${sh(path)} -o -L ${sh(path)}")
        return result.exitCode == 0
    }

    override suspend fun getSize(
        runtimeBinder: CommandExecutor,
        workspaceId: String,
        path: String
    ): FileOpResult<Long> {
        // regular files have an exact byte size on the host. Directories
        // keep `du -sk` (guest block accounting) via the fallback below.
        onHost(workspaceId) { it.size(path) }?.let { return FileOpResult.Ok(it) }
        // `du -sb` is GNU-only; busybox du has no -b. `du -sk` is POSIX and
        // present in both, and KiB * 1024 is an apparent-size approximation
        // that is at least correct about magnitude on every rootfs.
        val result = runtimeBinder.execCommand(workspaceId, "du -sk -- ${sh(path)}")
        if (result.exitCode != 0) {
            return failure(result.exitCode, result, "Cannot measure $path")
        }
        val kib = result.output.trim().split(Regex("\\s+")).firstOrNull()?.toLongOrNull()
            ?: return FileOpResult.Failure(result.exitCode, "Cannot measure $path")
        return FileOpResult.Ok(kib * 1024)
    }

    // ── helpers ─────────────────────────────────────────────────────────────

    private fun unit(
        result: CommandResult,
        fallback: String
    ): FileOpResult<Unit> =
        if (result.exitCode == 0) FileOpResult.Ok(Unit) else failure(result.exitCode, result, fallback)

    /**
     * Build a user-facing failure. The guest's own message is far more useful
     * than a generic string ("Permission denied", "No such file or
     * directory"), so it is preferred when present, bounded, and stripped of
     * the `ls: ` / `rm: ` tool prefix that duplicates context the UI has.
     */
    private fun failure(
        exitCode: Int,
        result: CommandResult,
        fallback: String
    ): FileOpResult.Failure {
        if (exitCode == TIMEOUT_EXIT_CODE) {
            return FileOpResult.Failure(exitCode, "$fallback: timed out")
        }
        val guestMessage = (result.error.ifBlank { result.output })
            .lines()
            .firstOrNull { it.isNotBlank() }
            ?.trim()
            ?.take(MAX_ERROR_CHARS)
        return FileOpResult.Failure(
            exitCode,
            if (guestMessage.isNullOrEmpty()) fallback else "$fallback: $guestMessage"
        )
    }

    private companion object {
        /** `PRootContainerRuntime` reports a timed-out command as -1. */
        const val TIMEOUT_EXIT_CODE = -1
        const val MAX_ERROR_CHARS = 200

        /** 64 KiB of base64 per step, half of Linux's per-argument limit. */
        const val GUEST_WRITE_CHUNK_BYTES = 48 * 1024
    }
}
