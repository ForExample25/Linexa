package com.fem.linexa.core.filesystem

import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermission
import java.util.UUID

/**
 * atomic host-side writes that are confined to a rootfs.
 *
 * Every write is resolved through [RootfsPathGuard] first. The temporary file
 * is created with `CREATE_NEW` in the already-validated parent (never a fixed
 * `.name.linexa-tmp` path a guest could pre-plant as a symlink), the
 * destination is re-validated immediately before the atomic rename, and the
 * existing permission bits are restored on the replacement.
 *
 * This is the shared writer for the launch-time fixups that write into a
 * guest-writable tree (account files use [AccountFileAccess], which delegates
 * here). It is not a general filesystem abstraction and does not decide
 * *which* paths are legitimate; callers pass guest-absolute paths and the
 * guard enforces the boundary.
 */
object RootfsSafeWriter {

    sealed interface WriteResult {
        data class Written(val path: Path) : WriteResult
        data class Unchanged(val path: Path) : WriteResult
        data class Failed(val reason: String) : WriteResult
    }

    /**
     * Writes [bytes] to [guestPath] inside [rootfs].
     *
     * @param replaceSymlink when true (managed config/script files), a final
     *   symlink is replaced by the new regular file. When false, an internal
     *   symlink is followed and its target is replaced, preserving the link;
     *   an external/broken link is rejected.
     * @param onlyIfAbsent leave an existing target untouched.
     */
    fun writeAtomically(
        rootfs: File,
        guestPath: String,
        bytes: ByteArray,
        permissions: Set<PosixFilePermission>? = null,
        onlyIfAbsent: Boolean = false,
        replaceSymlink: Boolean = true
    ): WriteResult {
        val resolution = RootfsPathGuard.resolveGuestPath(
            rootfs = rootfs,
            guestPath = guestPath,
            rejectDotDot = true,
            allowFinalSymlink = true
        )
        if (resolution !is RootfsPathGuard.Resolution.Inside) {
            return WriteResult.Failed((resolution as RootfsPathGuard.Resolution.Rejected).reason)
        }

        val target = when {
            resolution.finalIsSymlink && replaceSymlink -> resolution.requestedPath
            resolution.finalIsSymlink -> {
                if (!resolution.existed) {
                    return WriteResult.Failed("'$guestPath' is a broken symlink")
                }
                resolution.resolvedPath
            }
            else -> resolution.resolvedPath
        }

        if (onlyIfAbsent) {
            val existsNoFollow = Files.exists(target, LinkOption.NOFOLLOW_LINKS)
            // A symlink is never "the file": with replaceSymlink the managed
            // write replaces the link instead of treating it as an existing
            // user file (and never writes through it).
            if (existsNoFollow && !(replaceSymlink && Files.isSymbolicLink(target))) {
                return WriteResult.Unchanged(target)
            }
        }

        val parent = target.parent
            ?: return WriteResult.Failed("'$guestPath' has no parent directory")
        val parentReady = RootfsPathGuard.createDirectoriesNoFollow(rootfs, parent)
        if (parentReady is RootfsPathGuard.DirectoryResult.Rejected) {
            return WriteResult.Failed(parentReady.reason)
        }

        val targetExisted = Files.exists(target, LinkOption.NOFOLLOW_LINKS) &&
            !Files.isSymbolicLink(target)
        val existingPermissions = if (permissions == null && targetExisted) {
            runCatching { Files.getPosixFilePermissions(target) }.getOrNull()
        } else {
            null
        }

        return writeToValidatedTarget(
            rootfs = rootfs,
            target = target,
            bytes = bytes,
            permissions = permissions ?: existingPermissions ?: DEFAULT_FILE_PERMISSIONS,
            revalidate = {
                val again = RootfsPathGuard.resolveGuestPath(
                    rootfs = rootfs,
                    guestPath = guestPath,
                    rejectDotDot = true,
                    allowFinalSymlink = true
                )
                when {
                    again !is RootfsPathGuard.Resolution.Inside ->
                        (again as RootfsPathGuard.Resolution.Rejected).reason
                    replaceSymlink && again.finalIsSymlink ->
                        // The link path itself is the target; replacing it is
                        // safe, but the parent must still be inside.
                        if (!RootfsPathGuard.isHostPathContained(rootfs, parent.toFile())) {
                            "parent escaped the rootfs before replacement"
                        } else {
                            null
                        }
                    !replaceSymlink && targetExisted &&
                        (!again.existed || again.resolvedPath != target) ->
                        "destination changed between validation and replacement"
                    !replaceSymlink && !targetExisted && again.finalIsSymlink ->
                        // A link planted in the write window must not be
                        // followed; replacing it is safe, but the caller asked
                        // to preserve links, so abort instead.
                        "destination appeared as a symlink before replacement"
                    else -> null
                }
            }
        )
    }

    /**
     * Writes [bytes] to a host [target] path inside [rootfs].
     *
     * The target may be expressed through either host spelling of the root
     * (`/data/user/0/...` or the canonical `/data/data/...`); both map to
     * the same guest path through
     * [RootfsPathGuard.guestPathForHostTarget]. All containment, temporary
     * file and revalidation guarantees of [writeAtomically] apply.
     */
    fun writeAtomicallyToHostTarget(
        rootfs: File,
        target: File,
        bytes: ByteArray,
        permissions: Set<PosixFilePermission>? = null,
        onlyIfAbsent: Boolean = false,
        replaceSymlink: Boolean = true
    ): WriteResult {
        val guestPath = RootfsPathGuard.guestPathForHostTarget(rootfs, target)
            ?: return WriteResult.Failed("target '${target.absolutePath}' is outside the rootfs")
        return writeAtomically(
            rootfs = rootfs,
            guestPath = guestPath,
            bytes = bytes,
            permissions = permissions,
            onlyIfAbsent = onlyIfAbsent,
            replaceSymlink = replaceSymlink
        )
    }

    /** Creates [guestPath] as a real directory chain inside [rootfs]. */
    fun ensureDirectory(rootfs: File, guestPath: String): RootfsPathGuard.DirectoryResult {
        val resolution = RootfsPathGuard.resolveGuestPath(
            rootfs = rootfs,
            guestPath = guestPath,
            rejectDotDot = true,
            allowFinalSymlink = true
        )
        if (resolution !is RootfsPathGuard.Resolution.Inside) {
            return RootfsPathGuard.DirectoryResult.Rejected(
                (resolution as RootfsPathGuard.Resolution.Rejected).reason
            )
        }
        return RootfsPathGuard.createDirectoriesNoFollow(rootfs, resolution.resolvedPath)
    }

    /**
     * Shared temp-file + atomic-rename mechanics. [target] must already be a
     * validated path inside [rootfs]; [revalidate] runs immediately before the
     * rename and returns an error message to abort, or null.
     *
     * [target] may use either host spelling of the root (`/data/user/0/...`
     * or `/data/data/...`); it is rebased onto the canonical root before the
     * containment checks. A final symlink is kept as a name here: the
     * caller has already decided whether to replace the link or its target.
     */
    internal fun writeToValidatedTarget(
        rootfs: File,
        target: Path,
        bytes: ByteArray,
        permissions: Set<PosixFilePermission>,
        revalidate: () -> String?
    ): WriteResult {
        val root = RootfsPathGuard.canonicalRoot(rootfs)
            ?: return WriteResult.Failed("rootfs '${rootfs.absolutePath}' is not a readable real directory")
        val normalizedTarget = RootfsPathGuard.canonicalHostTarget(
            rootfs = rootfs,
            target = target,
            followFinalSymlink = false
        ) ?: return WriteResult.Failed("target '$target' is outside the rootfs")
        if (!normalizedTarget.startsWith(root)) {
            return WriteResult.Failed("target '$normalizedTarget' is outside the rootfs")
        }
        val parent = normalizedTarget.parent
            ?: return WriteResult.Failed("target '$normalizedTarget' has no parent")
        if (!RootfsPathGuard.isHostPathContained(rootfs, parent.toFile())) {
            return WriteResult.Failed("parent '$parent' is outside the rootfs")
        }

        val tmp = parent.resolve(
            ".${normalizedTarget.fileName}.linexa-${UUID.randomUUID()}.tmp"
        )
        try {
            val channel = Files.newByteChannel(
                tmp,
                StandardOpenOption.CREATE_NEW,
                StandardOpenOption.WRITE
            )
            channel.use { open ->
                val buffer = ByteBuffer.wrap(bytes)
                while (buffer.hasRemaining()) open.write(buffer)
                (open as? FileChannel)?.force(true)
            }
            runCatching { Files.setPosixFilePermissions(tmp, permissions) }

            // The temp file itself must still be inside the canonical root.
            val tmpReal = runCatching { tmp.toRealPath() }.getOrNull()
                ?: return WriteResult.Failed("temporary file disappeared before replacement")
            if (!tmpReal.startsWith(root)) {
                return WriteResult.Failed("temporary file resolved outside the rootfs")
            }

            revalidate()?.let { reason ->
                return WriteResult.Failed(reason)
            }

            try {
                Files.move(
                    tmp,
                    normalizedTarget,
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(tmp, normalizedTarget, StandardCopyOption.REPLACE_EXISTING)
            }
            forceDirectory(parent)
            return WriteResult.Written(normalizedTarget)
        } catch (e: IOException) {
            return WriteResult.Failed("write failed for '$normalizedTarget': ${e.message}")
        } catch (e: SecurityException) {
            return WriteResult.Failed("write refused for '$normalizedTarget': ${e.message}")
        } finally {
            runCatching { Files.deleteIfExists(tmp) }
        }
    }

    /** Best-effort directory fsync so the rename survives a power loss. */
    private fun forceDirectory(directory: Path) {
        runCatching {
            FileChannel.open(directory, StandardOpenOption.READ).use { it.force(true) }
        }
    }

    val DEFAULT_FILE_PERMISSIONS: Set<PosixFilePermission> = setOf(
        PosixFilePermission.OWNER_READ,
        PosixFilePermission.OWNER_WRITE,
        PosixFilePermission.GROUP_READ,
        PosixFilePermission.OTHERS_READ
    )

    val EXECUTABLE_PERMISSIONS: Set<PosixFilePermission> = setOf(
        PosixFilePermission.OWNER_READ,
        PosixFilePermission.OWNER_WRITE,
        PosixFilePermission.OWNER_EXECUTE,
        PosixFilePermission.GROUP_READ,
        PosixFilePermission.GROUP_EXECUTE,
        PosixFilePermission.OTHERS_READ,
        PosixFilePermission.OTHERS_EXECUTE
    )

    val ACCOUNT_FILE_PERMISSIONS: Set<PosixFilePermission> = setOf(
        PosixFilePermission.OWNER_READ,
        PosixFilePermission.OWNER_WRITE,
        PosixFilePermission.GROUP_READ,
        PosixFilePermission.OTHERS_READ
    )

    val SECRET_ACCOUNT_FILE_PERMISSIONS: Set<PosixFilePermission> = setOf(
        PosixFilePermission.OWNER_READ,
        PosixFilePermission.OWNER_WRITE,
        PosixFilePermission.GROUP_READ
    )
}
