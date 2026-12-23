package com.fem.linexa.domain.packagemanager

import java.io.File
import java.nio.file.Files
import java.nio.file.Paths

/**
 * the canonical identity of the rootfs a package operation mutates.
 *
 * The pre- queue keyed everything by `workspaceId`. That is a UI
 * identity: two workspace rows can point at the same real rootfs (symlink,
 * restored copy, future aliasing), and a package operation on one would not
 * serialize with an operation on the other. The native package manager only
 * sees the directory, so the coordinator must too.
 *
 * [canonicalRootfs] deliberately returns `null` instead of falling back to the
 * workspace id. A fallback would silently reintroduce the aliasing bug this
 * class exists to remove; the caller reports a clear failure instead.
 */
object RootfsOperationIdentity {

    /**
     * Resolves [rootfsPath] to its real, absolute directory path.
     *
     * Returns `null` when the path does not exist, is not a directory, or
     * cannot be resolved. No workspace id fallback — see the class kdoc.
     */
    fun canonicalRootfs(rootfsPath: String): String? {
        val path = runCatching { Paths.get(rootfsPath) }.getOrNull() ?: return null
        val real = runCatching { path.toRealPath() }.getOrNull() ?: return null
        if (!Files.isDirectory(real)) return null
        return real.toString()
    }

    /**
     * The cross-process package lock for a canonical rootfs.
     *
     * It lives beside the canonical rootfs (`<canonical-parent>/.linexa/`),
     * not inside it: a file inside the guest tree would be visible to the
     * package manager and would perturb the manifest. Two aliases of
     * the same real rootfs resolve to the same parent, so they converge on
     * this one lock file.
     */
    fun packageLockFile(canonicalRootfs: String): File? {
        val root = File(canonicalRootfs)
        val parent = root.parentFile ?: return null
        return File(File(parent, ".linexa"), "package.lock")
    }
}
