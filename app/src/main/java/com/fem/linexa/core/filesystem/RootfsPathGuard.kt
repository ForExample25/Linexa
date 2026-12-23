package com.fem.linexa.core.filesystem

import java.io.File
import java.io.IOException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.util.ArrayDeque

/**
 * one canonical containment check for paths that
 * cross the host ↔ guest boundary.
 *
 * ## Why a lexical check is not enough
 *
 * `File(rootfs, identity.home).startsWith(rootfs)` is a STRING prefix check.
 * It accepts `/rootfs/../../outside` because the `..` segments are never
 * resolved, and it accepts a symlink inside the rootfs that points at the
 * Android host filesystem. Both are host-side write paths: `mkdirs()` and a
 * skeleton copy then land outside the intended tree.
 *
 * This guard resolves a guest-absolute path one component at a time. A
 * symlink is expanded manually, never followed by the filesystem:
 *
 *  - an absolute link target is interpreted as **guest-absolute** (relative to
 *    the rootfs, as it is inside PRoot), not as a host-absolute path;
 *  - a relative link target is resolved against the link's parent;
 *  - every expanded component must remain inside the canonical rootfs;
 *  - `..` is rejected in the caller-supplied path (for guest home/account
 *    paths) and is bounded by the rootfs inside link targets;
 *  - a missing tail is returned lexically so the caller can create it with
 *    [createDirectoriesNoFollow].
 *
 * The guard deliberately does NOT call `toRealPath()` on the target before
 * checking each component: that would follow exactly the untrusted links this
 * class exists to inspect. The rootfs boundary itself is canonicalized once.
 *
 * ## Remaining TOCTOU limitation
 *
 * Android's public Java/NIO API exposes no `openat2(RESOLVE_BENEATH)` and no
 * directory-fd-relative rename. A guest that can rewrite the tree between the
 * final check and the actual `mkdir`/`rename` can still win a narrow race.
 * Every caller therefore re-resolves immediately before the write, and the
 * account writer opens the final component with `NOFOLLOW_LINKS`; the residual
 * window is documented in `/FILESYSTEM_BOUNDARY_REVIEW.md`.
 */
object RootfsPathGuard {

    /** Maximum link expansions before a chain is treated as a cycle. */
    const val MAX_SYMLINK_HOPS = 40

    /** Result of resolving one guest-absolute path against a rootfs. */
    sealed interface Resolution {
        /**
         * @param requestedPath the lexical host path the guest path names
         *   (for a final symlink this is the link itself).
         * @param resolvedPath the path after every safe link expansion.
         * @param existed whether [resolvedPath] exists without following a
         *   final link.
         * @param isDirectory whether [resolvedPath] is a real directory.
         * @param finalIsSymlink whether the last caller-supplied component was
         *   a symlink (its target is [resolvedPath]).
         * @param followedSymlink whether any component was a symlink.
         */
        data class Inside(
            val requestedPath: Path,
            val resolvedPath: Path,
            val existed: Boolean,
            val isDirectory: Boolean,
            val finalIsSymlink: Boolean,
            val followedSymlink: Boolean
        ) : Resolution

        data class Rejected(val reason: String) : Resolution
    }

    /** Result of creating the directory chain for a resolved path. */
    sealed interface DirectoryResult {
        data class Ready(val path: Path, val created: Boolean) : DirectoryResult
        data class Rejected(val reason: String) : DirectoryResult
    }

    /**
     * Resolves [guestPath] (must start with `/`) inside [rootfs].
     *
     * @param rejectDotDot reject an explicit `..` in the caller-supplied path.
     *   Guest home and account paths must set this; link targets are still
     *   allowed to use `..` as long as they stay below the rootfs.
     * @param allowFinalSymlink when false, a symlink in the final component is
     *   rejected even when it resolves inside the rootfs.
     */
    fun resolveGuestPath(
        rootfs: File,
        guestPath: String,
        rejectDotDot: Boolean = true,
        allowFinalSymlink: Boolean = true
    ): Resolution {
        if (guestPath.indexOf('\u0000') >= 0) {
            return Resolution.Rejected("guest path contains a NUL byte")
        }
        if (!guestPath.startsWith("/")) {
            return Resolution.Rejected("guest path '$guestPath' is not absolute")
        }

        val root = canonicalRoot(rootfs)
            ?: return Resolution.Rejected("rootfs '${rootfs.absolutePath}' is not a readable real directory")

        val rawSegments = guestPath.split('/').filter { it.isNotEmpty() }
        if (rejectDotDot && rawSegments.any { it == ".." }) {
            return Resolution.Rejected("guest path '$guestPath' contains a '..' traversal segment")
        }

        val requested = try {
            root.resolve(guestPath.trimStart('/')).normalize()
        } catch (_: Exception) {
            return Resolution.Rejected("guest path '$guestPath' cannot be normalized")
        }
        if (!requested.startsWith(root)) {
            return Resolution.Rejected("guest path '$guestPath' normalizes outside the rootfs")
        }

        val pending = ArrayDeque<String>()
        rawSegments.forEach { pending.addLast(it) }

        var current = root
        var hops = 0
        var followed = false
        var finalIsSymlink = false

        while (pending.isNotEmpty()) {
            val segment = pending.removeFirst()
            when (segment) {
                "", "." -> Unit
                ".." -> {
                    if (current == root) {
                        return Resolution.Rejected("path climbs above the rootfs boundary")
                    }
                    current = current.parent
                        ?: return Resolution.Rejected("path climbs above the filesystem root")
                }
                else -> {
                    val next = current.resolve(segment)
                    if (!next.normalize().startsWith(root)) {
                        return Resolution.Rejected("component '$segment' escapes the rootfs")
                    }
                    if (Files.isSymbolicLink(next)) {
                        if (pending.isEmpty()) finalIsSymlink = true
                        if (!allowFinalSymlink && pending.isEmpty()) {
                            return Resolution.Rejected("final component '$segment' is a symlink")
                        }
                        hops++
                        if (hops > MAX_SYMLINK_HOPS) {
                            return Resolution.Rejected("symlink chain exceeds $MAX_SYMLINK_HOPS hops")
                        }
                        val target = try {
                            Files.readSymbolicLink(next)
                        } catch (e: Exception) {
                            return Resolution.Rejected("could not read symlink '$segment': ${e.message}")
                        }
                        val targetText = target.toString()
                        if (targetText.isEmpty()) {
                            return Resolution.Rejected("symlink '$segment' has an empty target")
                        }
                        if (targetText.indexOf('\u0000') >= 0) {
                            return Resolution.Rejected("symlink '$segment' target contains a NUL byte")
                        }
                        followed = true
                        if (target.isAbsolute) {
                            // Inside PRoot an absolute target is guest-absolute.
                            current = root
                        }
                        // Relative targets resolve against the link's parent,
                        // which is still `current`.
                        targetText.split('/').filter { it.isNotEmpty() }.asReversed()
                            .forEach { pending.addFirst(it) }
                    } else {
                        if (Files.exists(next, LinkOption.NOFOLLOW_LINKS)) {
                            if (pending.isNotEmpty() && !Files.isDirectory(next, LinkOption.NOFOLLOW_LINKS)) {
                                return Resolution.Rejected("component '$segment' is not a directory")
                            }
                            current = next
                        } else {
                            // Missing tail: every remaining segment is created
                            // later by createDirectoriesNoFollow. It cannot be a
                            // symlink now, and `..` would already have been
                            // rejected by the caller or bounded above.
                            var missing = next
                            while (pending.isNotEmpty()) {
                                val tail = pending.removeFirst()
                                when (tail) {
                                    "", "." -> Unit
                                    ".." -> {
                                        if (missing == root) {
                                            return Resolution.Rejected("path climbs above the rootfs boundary")
                                        }
                                        missing = missing.parent
                                            ?: return Resolution.Rejected("path climbs above the filesystem root")
                                    }
                                    else -> missing = missing.resolve(tail)
                                }
                                if (!missing.normalize().startsWith(root)) {
                                    return Resolution.Rejected("missing path tail escapes the rootfs")
                                }
                            }
                            current = missing.normalize()
                            return finish(requested, current, finalIsSymlink, followed)
                        }
                    }
                }
            }
        }
        return finish(requested, current, finalIsSymlink, followed)
    }

    private fun finish(
        requested: Path,
        resolved: Path,
        finalIsSymlink: Boolean,
        followed: Boolean
    ): Resolution {
        // Every component was checked against the canonical root above; this
        // only reports the final state.
        val existed = Files.exists(resolved, LinkOption.NOFOLLOW_LINKS)
        val isDirectory = existed && Files.isDirectory(resolved, LinkOption.NOFOLLOW_LINKS)
        return Resolution.Inside(
            requestedPath = requested,
            resolvedPath = resolved,
            existed = existed,
            isDirectory = isDirectory,
            finalIsSymlink = finalIsSymlink,
            followedSymlink = followed
        )
    }

    /**
     * Canonical host path for [target] inside [rootfs], accepting **both**
     * host spellings of the root: the lexical path the caller stored
     * (`/data/user/0/<pkg>/...`) and the canonical `toRealPath()` form
     * (`/data/data/<pkg>/...`).
     *
     * Android exposes the same app-private directory through both prefixes;
     * `toRealPath()` always returns `/data/data/...`, while persisted
     * `rootfsPath` values and `File(rootfs, ...)` targets keep
     * `/data/user/0/...`. Comparing one side against the other lexically is
     * the I4-01 bug: a target that is inside the rootfs is rejected as
     * "outside".
     *
     * ## Contract
     *
     *  - The canonical root is resolved once by [canonicalRoot].
     *  - A target expressed through either root spelling is rebased onto the
     *    canonical root lexically. After that the nearest existing ancestor
     *    is resolved with `toRealPath()` and the missing tail is appended
     *    lexically. A symlink ancestor whose real target is outside the
     *    canonical root is therefore rejected — even when the lexical path
     *    starts with the right prefix.
     *  - An unknown spelling of the root (for example `rootfs` is canonical
     *    but the caller holds the alias) uses the same ancestor resolution,
     *    so it is accepted only when the real ancestor is inside the root.
     *  - With [followFinalSymlink] `false`, the final component is kept as a
     *    name: this is what lets a managed write replace a symlink instead
     *    of following it. The parent is canonicalized and verified.
     *
     * Returns null when the target cannot be proven to belong to the rootfs.
     */
    fun canonicalHostTarget(
        rootfs: File,
        target: Path,
        followFinalSymlink: Boolean = true
    ): Path? {
        val root = canonicalRoot(rootfs) ?: return null
        val lexicalRoot = try {
            rootfs.toPath().toAbsolutePath().normalize()
        } catch (_: Exception) {
            return null
        }
        val normalized = try {
            target.toAbsolutePath().normalize()
        } catch (_: Exception) {
            return null
        }

        if (followFinalSymlink || normalized == root || normalized == lexicalRoot) {
            return canonicalizeUnderRoot(root, lexicalRoot, normalized)
        }

        // Keep the caller's final name (a symlink or a missing file) but
        // canonicalize and verify the directory that will contain it.
        val fileName = normalized.fileName ?: return null
        val parent = normalized.parent ?: return null
        val canonicalParent = canonicalizeUnderRoot(root, lexicalRoot, parent) ?: return null
        return canonicalParent.resolve(fileName).normalize().takeIf { it.startsWith(root) }
    }

    /** [File]-typed overload of [canonicalHostTarget]. */
    fun canonicalHostTarget(
        rootfs: File,
        target: File,
        followFinalSymlink: Boolean = true
    ): Path? = canonicalHostTarget(rootfs, target.toPath(), followFinalSymlink)

    /**
     * Guest-absolute path for a host [target] inside [rootfs].
     *
     * The target may be expressed through the lexical root or its canonical
     * form (see [canonicalHostTarget]). The final component is kept as a
     * name so [RootfsSafeWriter] can apply its `replaceSymlink` policy.
     */
    fun guestPathForHostTarget(rootfs: File, target: File): String? {
        val root = canonicalRoot(rootfs) ?: return null
        val canonical = canonicalHostTarget(rootfs, target.toPath(), followFinalSymlink = false)
            ?: return null
        if (!canonical.startsWith(root)) return null
        val relative = root.relativize(canonical).joinToString("/")
        return if (relative.isEmpty()) "/" else "/$relative"
    }

    private fun canonicalizeUnderRoot(
        root: Path,
        lexicalRoot: Path,
        normalized: Path
    ): Path? {
        val rebased = when {
            normalized.startsWith(root) -> normalized
            normalized.startsWith(lexicalRoot) -> {
                val candidate = try {
                    root.resolve(lexicalRoot.relativize(normalized)).normalize()
                } catch (_: Exception) {
                    return null
                }
                if (!candidate.startsWith(root)) return null
                candidate
            }
            // Unknown root spelling: the nearest existing ancestor carries
            // the identity, and the requires-inside check below decides.
            else -> normalized
        }

        var existing: Path? = rebased
        while (existing != null && !Files.exists(existing, LinkOption.NOFOLLOW_LINKS)) {
            existing = existing.parent
        }
        val anchor = existing ?: return null
        val anchorReal = try {
            anchor.toRealPath()
        } catch (_: Exception) {
            return null
        }
        val resolved = try {
            anchorReal.resolve(anchor.relativize(rebased)).normalize()
        } catch (_: Exception) {
            return null
        }
        return if (resolved.startsWith(root)) resolved else null
    }

    /**
     * Creates every missing directory of [target] one component at a time.
     *
     * Unlike `File.mkdirs()` this never follows a symlink: an existing
     * component that is a link is rejected, and a raced `FileAlreadyExists`
     * is re-checked as a real directory. The caller usually passes the
     * *resolved* path returned by [resolveGuestPath], so legitimate internal
     * links have already been expanded. A lexical alias of the root is
     * rebased first, so `/data/user/0/...` and `/data/data/...` name the
     * same tree.
     */
    fun createDirectoriesNoFollow(rootfs: File, target: Path): DirectoryResult {
        val root = canonicalRoot(rootfs)
            ?: return DirectoryResult.Rejected("rootfs '${rootfs.absolutePath}' is not a readable real directory")
        val normalized = canonicalHostTarget(rootfs, target, followFinalSymlink = false)
            ?: return DirectoryResult.Rejected("directory '$target' is outside the rootfs")
        if (normalized == root) return DirectoryResult.Ready(root, created = false)

        var current = root
        var created = false
        for (part in root.relativize(normalized)) {
            val next = current.resolve(part)
            if (Files.exists(next, LinkOption.NOFOLLOW_LINKS)) {
                if (Files.isSymbolicLink(next)) {
                    return DirectoryResult.Rejected("refusing symlinked directory component '$part'")
                }
                if (!Files.isDirectory(next, LinkOption.NOFOLLOW_LINKS)) {
                    return DirectoryResult.Rejected("'$part' exists and is not a directory")
                }
            } else {
                try {
                    Files.createDirectory(next)
                    created = true
                } catch (_: FileAlreadyExistsException) {
                    if (Files.isSymbolicLink(next) ||
                        !Files.isDirectory(next, LinkOption.NOFOLLOW_LINKS)
                    ) {
                        return DirectoryResult.Rejected("raced component '$part' is not a real directory")
                    }
                } catch (e: IOException) {
                    return DirectoryResult.Rejected("could not create '$part': ${e.message}")
                } catch (e: SecurityException) {
                    return DirectoryResult.Rejected("could not create '$part': ${e.message}")
                }
            }
            current = next
        }
        return DirectoryResult.Ready(current, created)
    }

    /**
     * True when [candidate] is inside the canonical [rootfs] and every
     * existing ancestor resolves inside it. Component-wise `Path.startsWith`
     * avoids the `/rootfs` vs `/rootfs-evil` prefix collision, and the
     * lexical/canonical root aliases are rebased before comparing.
     */
    fun isHostPathContained(rootfs: File, candidate: File): Boolean {
        val root = canonicalRoot(rootfs) ?: return false
        val normalized = canonicalHostTarget(rootfs, candidate.toPath(), followFinalSymlink = true)
            ?: return false

        var existing: Path? = normalized
        while (existing != null && !Files.exists(existing, LinkOption.NOFOLLOW_LINKS)) {
            existing = existing.parent
        }
        val anchor = existing ?: return false
        val real = try {
            anchor.toRealPath()
        } catch (_: Exception) {
            return false
        }
        return real.startsWith(root)
    }

    /** Canonical rootfs path, or null when it is missing/not a directory. */
    fun canonicalRoot(rootfs: File): Path? = try {
        val real = rootfs.toPath().toRealPath()
        if (Files.isDirectory(real, LinkOption.NOFOLLOW_LINKS)) real else null
    } catch (_: Exception) {
        null
    }

    /** Normalizes a guest-absolute path for logging without resolving links. */
    fun displayGuestPath(guestPath: String): String =
        guestPath.split('/').filter { it.isNotEmpty() && it != "." }.joinToString("/", prefix = "/")
}
