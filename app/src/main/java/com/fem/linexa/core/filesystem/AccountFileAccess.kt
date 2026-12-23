package com.fem.linexa.core.filesystem

import java.io.File
import java.io.IOException
import java.nio.channels.Channels
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermission

/**
 * one no-follow accessor for the guest account
 * database (`/etc/passwd`, `/etc/group`, `/etc/shadow`, `/etc/gshadow`).
 *
 * ## Threat
 *
 * The launch-time account writers used `File.isFile`, `readText()` and a fixed
 * `.name.linexa-tmp` sibling. All three follow symlinks. A guest (or a package
 * postinst) can replace `/etc/passwd` with a link to a host file and make the
 * app read it into the guest, or replace `/etc` with a link and redirect the
 * temp-file + rename outside the rootfs.
 *
 * ## Policy
 *
 *  - `/etc` must be a real directory, never a symlink.
 *  - An account file must be a regular file directly inside `/etc`.
 *  - A *final* symlink is allowed only when it resolves to a regular file
 *    inside the same rootfs; the link is preserved and its target is updated.
 *    External, broken, cyclic and non-regular targets are rejected.
 *  - Reads use `NOFOLLOW_LINKS`; writes go through [RootfsSafeWriter]'s
 *    validated temp-file + atomic rename, with permissions preserved.
 *  - A missing file is reported, never silently created through a link.
 *
 * The install-time fixup (`RootfsFixupService`) keeps its stricter
 * reject-all-account-symlinks policy; this accessor is the launch-time
 * counterpart and the shared read path for [GuestIdentity].
 */
object AccountFileAccess {

    val ACCOUNT_FILE_NAMES: Set<String> = setOf("passwd", "group", "shadow", "gshadow")

    sealed interface Inspection {
        data class Regular(val file: File, val realPath: Path) : Inspection
        data class InternalSymlink(
            val link: File,
            val target: File,
            val realPath: Path
        ) : Inspection
        data class Missing(val file: File) : Inspection
        data class Unsafe(val file: File, val reason: String) : Inspection
    }

    sealed interface RewriteResult {
        data class Written(val file: File) : RewriteResult
        data class Failed(val reason: String) : RewriteResult
    }

    /** Whether [file] exists as a usable account file (regular or safe link). */
    fun exists(rootfs: File, file: File): Boolean = when (inspect(rootfs, file)) {
        is Inspection.Regular, is Inspection.InternalSymlink -> true
        else -> false
    }

    /**
     * Reads the account file without following a final symlink. Returns null
     * for missing/unsafe files; callers treat that as "no account database"
     * and fall back to the root identity rather than reading a host file.
     */
    fun readTextOrNull(rootfs: File, file: File): String? {
        val inspected = inspect(rootfs, file)
        val target = when (inspected) {
            is Inspection.Regular -> inspected.file
            is Inspection.InternalSymlink -> inspected.target
            else -> return null
        }
        return try {
            val options = setOf(StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)
            Files.newByteChannel(target.toPath(), options).use { channel ->
                Channels.newInputStream(channel)
                    .bufferedReader(StandardCharsets.UTF_8)
                    .readText()
            }
        } catch (_: Exception) {
            null
        }
    }

    /** Applies [edit] to the current content and atomically replaces the file. */
    fun rewrite(
        rootfs: File,
        file: File,
        edit: (String) -> String
    ): RewriteResult {
        val inspected = inspect(rootfs, file)
        // Write through the canonical identity of the account file. The
        // lexical `File(rootfs, "etc/passwd")` may use `/data/user/0/...`
        // while the canonical root is `/data/data/...`; the inspection's
        // real path is the same inode and lets the writer compare
        // like-for-like.
        val target = when (inspected) {
            is Inspection.Regular -> inspected.realPath
            is Inspection.InternalSymlink -> inspected.realPath
            is Inspection.Missing -> return RewriteResult.Failed(
                "account file '${file.absolutePath}' does not exist"
            )
            is Inspection.Unsafe -> return RewriteResult.Failed(inspected.reason)
        }

        val current = readTextOrNull(rootfs, file)
            ?: return RewriteResult.Failed("account file '${file.absolutePath}' cannot be read safely")
        val updated = try {
            edit(current)
        } catch (e: Exception) {
            return RewriteResult.Failed("account edit failed for '${file.absolutePath}': ${e.message}")
        }
        val bytes = updated.toByteArray(StandardCharsets.UTF_8)
        val permissions = existingPermissions(target)
            ?: if (file.name == "shadow" || file.name == "gshadow") {
                RootfsSafeWriter.SECRET_ACCOUNT_FILE_PERMISSIONS
            } else {
                RootfsSafeWriter.ACCOUNT_FILE_PERMISSIONS
            }

        val targetReal = runCatching { target.toRealPath() }.getOrNull()
        val written = RootfsSafeWriter.writeToValidatedTarget(
            rootfs = rootfs,
            target = target,
            bytes = bytes,
            permissions = permissions,
            revalidate = {
                val again = inspect(rootfs, file)
                when {
                    again is Inspection.Unsafe -> again.reason
                    again is Inspection.Missing -> "account file disappeared before replacement"
                    again is Inspection.Regular && again.realPath != targetReal ->
                        "account file changed before replacement"
                    again is Inspection.InternalSymlink && again.realPath != targetReal ->
                        "account symlink target changed before replacement"
                    else -> null
                }
            }
        )
        return when (written) {
            is RootfsSafeWriter.WriteResult.Written -> RewriteResult.Written(file)
            is RootfsSafeWriter.WriteResult.Failed -> RewriteResult.Failed(written.reason)
            is RootfsSafeWriter.WriteResult.Unchanged -> RewriteResult.Written(file)
        }
    }

    /**
     * Launch-time security subset for the account database ( partial):
     * reports unsafe account files without implementing the Phase-2 manifest.
     * A caller logs the returned issues and refuses to write through them.
     */
    fun launchSecurityIssues(rootfs: File): List<String> {
        val issues = mutableListOf<String>()
        val etc = File(rootfs, "etc")
        val etcPath = etc.toPath()
        if (!Files.exists(etcPath, LinkOption.NOFOLLOW_LINKS)) {
            return issues
        }
        if (Files.isSymbolicLink(etcPath)) {
            issues += "ACCOUNT_FILE_ETC_SYMLINK: ${etc.absolutePath} is a symlink"
            return issues
        }
        if (!Files.isDirectory(etcPath, LinkOption.NOFOLLOW_LINKS)) {
            issues += "ACCOUNT_FILE_ETC_NOT_DIRECTORY: ${etc.absolutePath} is not a real directory"
            return issues
        }
        ACCOUNT_FILE_NAMES.forEach { name ->
            val file = File(etc, name)
            when (val inspected = inspect(rootfs, file)) {
                is Inspection.Unsafe -> issues += "ACCOUNT_FILE_UNSAFE: ${inspected.reason}"
                is Inspection.InternalSymlink -> issues +=
                    "ACCOUNT_FILE_INTERNAL_SYMLINK: ${file.absolutePath} -> ${inspected.target.absolutePath}"
                else -> Unit
            }
        }
        return issues
    }

    fun inspect(rootfs: File, file: File): Inspection {
        if (file.name !in ACCOUNT_FILE_NAMES) {
            return Inspection.Unsafe(file, "'${file.name}' is not a known account database file")
        }
        val root = RootfsPathGuard.canonicalRoot(rootfs)
            ?: return Inspection.Unsafe(file, "rootfs '${rootfs.absolutePath}' is not a readable real directory")
        val etc = File(rootfs, "etc")
        val etcPath = etc.toPath()
        if (Files.isSymbolicLink(etcPath)) {
            return Inspection.Unsafe(file, "/etc is a symlink; refusing to resolve ${file.name} through it")
        }
        if (!Files.isDirectory(etcPath, LinkOption.NOFOLLOW_LINKS)) {
            return Inspection.Unsafe(file, "/etc is not a real directory")
        }
        val etcReal = try {
            etcPath.toRealPath()
        } catch (e: Exception) {
            return Inspection.Unsafe(file, "/etc cannot be resolved: ${e.message}")
        }
        if (!etcReal.startsWith(root)) {
            return Inspection.Unsafe(file, "/etc resolves outside the rootfs")
        }
        val parentReal = try {
            file.parentFile?.toPath()?.toRealPath()
        } catch (e: Exception) {
            return Inspection.Unsafe(file, "parent of ${file.name} cannot be resolved: ${e.message}")
        }
        if (parentReal != etcReal) {
            return Inspection.Unsafe(file, "${file.name} is not directly inside /etc")
        }

        val path = file.toPath()
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            return Inspection.Missing(file)
        }
        if (Files.isSymbolicLink(path)) {
            val resolution = RootfsPathGuard.resolveGuestPath(
                rootfs = rootfs,
                guestPath = "/etc/${file.name}",
                rejectDotDot = true,
                allowFinalSymlink = true
            )
            if (resolution !is RootfsPathGuard.Resolution.Inside) {
                val reason = (resolution as RootfsPathGuard.Resolution.Rejected).reason
                return Inspection.Unsafe(file, "/etc/${file.name} symlink rejected: $reason")
            }
            if (!resolution.existed) {
                return Inspection.Unsafe(file, "/etc/${file.name} is a broken symlink")
            }
            val targetPath = resolution.resolvedPath
            if (!Files.isRegularFile(targetPath, LinkOption.NOFOLLOW_LINKS)) {
                return Inspection.Unsafe(file, "/etc/${file.name} symlink target is not a regular file")
            }
            val real = try {
                targetPath.toRealPath()
            } catch (e: Exception) {
                return Inspection.Unsafe(file, "/etc/${file.name} symlink target cannot be resolved: ${e.message}")
            }
            if (!real.startsWith(root)) {
                return Inspection.Unsafe(file, "/etc/${file.name} symlink target is outside the rootfs")
            }
            return Inspection.InternalSymlink(file, targetPath.toFile(), real)
        }
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
            return Inspection.Unsafe(file, "/etc/${file.name} is not a regular file")
        }
        val real = try {
            path.toRealPath()
        } catch (e: Exception) {
            return Inspection.Unsafe(file, "/etc/${file.name} cannot be resolved: ${e.message}")
        }
        if (!real.startsWith(root)) {
            return Inspection.Unsafe(file, "/etc/${file.name} resolves outside the rootfs")
        }
        return Inspection.Regular(file, real)
    }

    private fun existingPermissions(target: Path): Set<PosixFilePermission>? = try {
        if (Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) {
            Files.getPosixFilePermissions(target)
        } else {
            null
        }
    } catch (_: Exception) {
        null
    }

    /** Reads an account file for diagnostics, never throwing. */
    fun readPrefixOrNull(rootfs: File, file: File, maxBytes: Int): String? {
        val inspected = inspect(rootfs, file)
        val target = when (inspected) {
            is Inspection.Regular -> inspected.file
            is Inspection.InternalSymlink -> inspected.target
            else -> return null
        }
        return try {
            val options = setOf(StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)
            Files.newByteChannel(target.toPath(), options).use { channel ->
                val buffer = java.nio.ByteBuffer.allocate(maxBytes.coerceAtLeast(0))
                var total = 0
                while (buffer.hasRemaining()) {
                    val read = channel.read(buffer)
                    if (read <= 0) break
                    total += read
                }
                String(buffer.array(), 0, total, StandardCharsets.UTF_8)
            }
        } catch (_: IOException) {
            null
        }
    }
}
