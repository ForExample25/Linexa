package com.fem.linexa.service.installer

import com.fem.linexa.core.filesystem.RootfsPathGuard
import java.io.File
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardOpenOption

/**
 * live-holder probe for package-manager lock files.
 *
 * ## Why the activity registry is not enough
 *
 * `hasLiveGuestActivity` counts interactive ptys and one-shot execs. It does
 * not count `startDaemon` daemons (the SSH daemon exists so the user can run
 * `apt`), orphaned PRoot tracees, or a package operation started from a
 * process that outlived its terminal. Deleting `var/lib/dpkg/lock*` on
 * "registry says idle" therefore lets a second dpkg lock a fresh inode while
 * the first is still mutating the database.
 *
 * This probe observes the actual lock:
 *
 *  - `FileChannel.tryLock` (fcntl `F_SETLK` on Linux/Android) for dpkg/apt's
 *    advisory lock;
 *  - an open-file-descriptor scan for `O_EXCL`/open-but-not-yet-locked
 *    holders (dpkg opens the lock before locking it);
 *  - a same-UID process scan for live package-manager processes associated
 *    with the workspace (daemons, SSH children, orphans, shells);
 *  - `UNKNOWN` whenever `/proc`, a permission bit, or a race prevents a
 *    defensible determination. `UNKNOWN` never deletes.
 *
 * A lock file's existence is not evidence of an active operation; an absent
 * in-memory activity record is not evidence that none is active.
 *
 * ## Residual limitation
 *
 * A guest can create a holder after the probe and before `delete()`. The
 * runtime serializes Linexa's own health checks with `dpkgHealthLock` and the
 * probe is repeated immediately before deletion, but a guest process is not
 * part of that mutex. This is a narrow TOCTOU window inherent to the Android
 * public filesystem API; it is documented in
 * `/DPKG_LOCK_SAFETY.md` and is strictly safer than the previous
 * unconditional delete.
 */
class DpkgLockSafety(
    private val inventory: ProcessInventory = ProcProcessInventory(),
    private val currentUid: Int? = readCurrentUid()
) {

    enum class LockState { ABSENT, STALE, LIVE, UNKNOWN }

    data class LockProbe(
        val relativePath: String,
        val state: LockState,
        val detail: String
    )

    data class Report(
        val probes: List<LockProbe>,
        val livePackageProcesses: List<ProcessSnapshot>,
        val processInventoryAvailable: Boolean
    ) {
        val hasLiveHolder: Boolean
            get() = livePackageProcesses.isNotEmpty() || probes.any { it.state == LockState.LIVE }

        val hasUnknown: Boolean
            get() = !processInventoryAvailable || probes.any { it.state == LockState.UNKNOWN }

        /** Safe only when every existing lock is positively stale. */
        val allExistingLocksStale: Boolean
            get() = !hasLiveHolder && !hasUnknown &&
                probes.all { it.state == LockState.STALE || it.state == LockState.ABSENT }
    }

    /**
     * One `/proc` observation. The default inventory fills [isPackageManager]
     * and [associatedWithRootfs]; tests can construct snapshots directly.
     */
    data class ProcessSnapshot(
        val pid: Int,
        val uid: Int,
        val argv: List<String>,
        val cwd: String?,
        val exe: String?,
        val ppid: Int,
        val state: String,
        val isPackageManager: Boolean,
        val associatedWithRootfs: Boolean
    ) {
        val isLive: Boolean
            get() = state != "Z" && state != "X" && state != "x"
    }

    fun interface ProcessInventory {
        /**
         * Null means `/proc` could not be read: callers must treat it as
         * UNKNOWN. [rootfs] is the canonical rootfs the probe is about, used
         * to associate guest processes (argv/cwd/exe/ancestry).
         */
        fun snapshot(rootfs: Path): List<ProcessSnapshot>?

        /** PIDs holding [target] open; null when the scan is unavailable. */
        fun openFileHolders(target: Path): Set<Int>? = null
    }

    fun probe(rootfs: File, lockPaths: List<String>): Report {
        val root = RootfsPathGuard.canonicalRoot(rootfs)
        val snapshots = if (root == null) null else inventory.snapshot(root)
        val livePackageProcesses = snapshots
            ?.filter {
                it.isLive &&
                    (currentUid == null || it.uid == currentUid) &&
                    it.isPackageManager &&
                    it.associatedWithRootfs
            }
            .orEmpty()

        val probes = lockPaths.map { relative ->
            probeOne(rootfs, relative, snapshots, livePackageProcesses)
        }
        return Report(
            probes = probes,
            livePackageProcesses = livePackageProcesses,
            processInventoryAvailable = snapshots != null
        )
    }

    /**
     * Re-probes one lock immediately before deletion. Returns true only when
     * the file is still a regular, positively-stale lock.
     */
    fun deleteIfStale(rootfs: File, relativePath: String): Boolean {
        val report = probe(rootfs, listOf(relativePath))
        if (!report.allExistingLocksStale) return false
        val resolution = RootfsPathGuard.resolveGuestPath(
            rootfs = rootfs,
            guestPath = "/$relativePath",
            rejectDotDot = true,
            allowFinalSymlink = false
        )
        if (resolution !is RootfsPathGuard.Resolution.Inside) return false
        if (!resolution.existed) return true
        if (!Files.isRegularFile(resolution.resolvedPath, LinkOption.NOFOLLOW_LINKS)) return false
        return try {
            Files.deleteIfExists(resolution.resolvedPath)
        } catch (_: IOException) {
            false
        }
    }

    private fun probeOne(
        rootfs: File,
        relativePath: String,
        snapshots: List<ProcessSnapshot>?,
        livePackageProcesses: List<ProcessSnapshot>
    ): LockProbe {
        val resolution = RootfsPathGuard.resolveGuestPath(
            rootfs = rootfs,
            guestPath = "/$relativePath",
            rejectDotDot = true,
            allowFinalSymlink = false
        )
        if (resolution !is RootfsPathGuard.Resolution.Inside) {
            return LockProbe(
                relativePath,
                LockState.UNKNOWN,
                "lock path rejected: ${(resolution as RootfsPathGuard.Resolution.Rejected).reason}"
            )
        }
        if (!resolution.existed) {
            return LockProbe(relativePath, LockState.ABSENT, "lock file absent")
        }
        if (resolution.finalIsSymlink ||
            !Files.isRegularFile(resolution.resolvedPath, LinkOption.NOFOLLOW_LINKS)
        ) {
            return LockProbe(
                relativePath,
                LockState.UNKNOWN,
                "lock path is not a regular file (symlink/non-regular); preserving"
            )
        }

        if (livePackageProcesses.isNotEmpty()) {
            return LockProbe(
                relativePath,
                LockState.LIVE,
                "live package process(es): " +
                    livePackageProcesses.joinToString(",") { "${it.pid}:${it.argv.firstOrNull() ?: "?"}" }
            )
        }
        if (snapshots == null) {
            return LockProbe(
                relativePath,
                LockState.UNKNOWN,
                "/proc inventory unavailable; preserving lock"
            )
        }

        val fcntl = probeFcntl(resolution.resolvedPath)
        if (fcntl == FcntlState.LIVE) {
            return LockProbe(relativePath, LockState.LIVE, "fcntl lock is held")
        }
        if (fcntl == FcntlState.UNKNOWN) {
            return LockProbe(
                relativePath,
                LockState.UNKNOWN,
                "fcntl probe could not determine ownership; preserving lock"
            )
        }

        val holders = inventory.openFileHolders(resolution.resolvedPath)
        if (holders == null) {
            return LockProbe(
                relativePath,
                LockState.UNKNOWN,
                "open-file scan unavailable; preserving lock"
            )
        }
        if (holders.isNotEmpty()) {
            return LockProbe(
                relativePath,
                LockState.LIVE,
                "lock file open in pid(s) ${holders.joinToString(",")}"
            )
        }

        return LockProbe(relativePath, LockState.STALE, "no live holder found")
    }

    private enum class FcntlState { FREE, LIVE, UNKNOWN }

    private fun probeFcntl(path: Path): FcntlState {
        return try {
            FileChannel.open(
                path,
                StandardOpenOption.READ,
                StandardOpenOption.WRITE,
                LinkOption.NOFOLLOW_LINKS
            ).use { channel ->
                val lock = try {
                    channel.tryLock()
                } catch (_: OverlappingFileLockException) {
                    return FcntlState.LIVE
                } catch (_: IOException) {
                    return FcntlState.UNKNOWN
                }
                if (lock == null) {
                    FcntlState.LIVE
                } else {
                    runCatching { lock.release() }
                    FcntlState.FREE
                }
            }
        } catch (_: Exception) {
            FcntlState.UNKNOWN
        }
    }

    /** Default `/proc`-backed inventory. */
    class ProcProcessInventory(
        private val procRoot: File = File("/proc"),
        private val selfPid: Int = ProcessHandleCompat.selfPid()
    ) : ProcessInventory {

        override fun snapshot(rootfs: Path): List<ProcessSnapshot>? {
            val entries = procRoot.listFiles { file -> file.name.toIntOrNull() != null }
                ?: return null
            val snapshots = entries.mapNotNull { readSnapshot(it) }
            val associated = mutableSetOf<Int>()
            snapshots.forEach { snapshot ->
                if (referencesRootfs(snapshot, rootfs)) associated += snapshot.pid
            }
            // A child of an associated process (proot tracee, ssh session,
            // shell job) is associated even when its own argv is guest-only.
            var changed = true
            while (changed) {
                changed = false
                snapshots.forEach { snapshot ->
                    if (snapshot.pid !in associated && snapshot.ppid in associated) {
                        associated += snapshot.pid
                        changed = true
                    }
                }
            }
            return snapshots.map { it.copy(associatedWithRootfs = it.pid in associated) }
        }

        private fun referencesRootfs(snapshot: ProcessSnapshot, rootfs: Path): Boolean {
            val rootText = rootfs.toString()
            fun inside(value: String?): Boolean {
                if (value.isNullOrBlank()) return false
                val cleaned = value.removeSuffix(" (deleted)")
                if (cleaned.contains(rootText)) return true
                val path = runCatching { Paths.get(cleaned) }.getOrNull() ?: return false
                return path.toAbsolutePath().normalize().startsWith(rootfs)
            }
            return snapshot.argv.any { inside(it) } ||
                inside(snapshot.cwd) ||
                inside(snapshot.exe)
        }

        private fun readSnapshot(dir: File): ProcessSnapshot? {
            val pid = dir.name.toIntOrNull() ?: return null
            val status = runCatching { File(dir, "status").readText() }.getOrNull() ?: return null
            val uid = status.lineSequence()
                .firstOrNull { it.startsWith("Uid:") }
                ?.substringAfter("Uid:")
                ?.trim()
                ?.split(Regex("\\s+"))
                ?.firstOrNull()
                ?.toIntOrNull()
                ?: return null
            val stat = runCatching { File(dir, "stat").readText() }.getOrNull() ?: return null
            val close = stat.lastIndexOf(')')
            if (close < 0 || close + 2 > stat.length) return null
            val fields = stat.substring(close + 2).split(' ')
            val state = fields.getOrNull(0) ?: "?"
            val ppid = fields.getOrNull(1)?.toIntOrNull() ?: 0
            val argv = runCatching {
                File(dir, "cmdline").readBytes()
                    .toString(Charsets.UTF_8)
                    .split('\u0000')
                    .filter { it.isNotEmpty() }
            }.getOrDefault(emptyList())
            val cwd = runCatching { Files.readSymbolicLink(File(dir, "cwd").toPath()).toString() }
                .getOrNull()
            val exe = runCatching { Files.readSymbolicLink(File(dir, "exe").toPath()).toString() }
                .getOrNull()
            return ProcessSnapshot(
                pid = pid,
                uid = uid,
                argv = argv,
                cwd = cwd,
                exe = exe,
                ppid = ppid,
                state = state,
                isPackageManager = looksLikePackageManager(argv),
                associatedWithRootfs = false
            )
        }

        override fun openFileHolders(target: Path): Set<Int>? {
            val entries = procRoot.listFiles { file -> file.name.toIntOrNull() != null }
                ?: return null
            val targetReal = runCatching { target.toRealPath().toString() }.getOrNull()
                ?: target.toAbsolutePath().normalize().toString()
            val holders = mutableSetOf<Int>()
            entries.forEach { dir ->
                val pid = dir.name.toIntOrNull() ?: return@forEach
                if (pid == selfPid) return@forEach
                val status = runCatching { File(dir, "status").readText() }.getOrNull()
                    ?: return@forEach
                if (status.lineSequence().none { it.startsWith("Uid:") }) return@forEach
                val fds = File(dir, "fd").listFiles() ?: return@forEach
                fds.forEach { fd ->
                    val link = runCatching { Files.readSymbolicLink(fd.toPath()).toString() }
                        .getOrNull()
                        ?: return@forEach
                    val normalized = link.removeSuffix(" (deleted)")
                    if (normalized == targetReal ||
                        normalized == target.toAbsolutePath().normalize().toString()
                    ) {
                        holders += pid
                    }
                }
            }
            return holders
        }
    }

    companion object {
        val DPKG_LOCK_FILES: List<String> = listOf(
            "var/lib/dpkg/lock",
            "var/lib/dpkg/lock-frontend"
        )

        private val PACKAGE_MANAGER_NAMES = setOf(
            "apt", "apt-get", "aptitude", "dpkg", "dpkg-deb", "dpkg-query",
            "apk", "pacman", "dnf", "yum", "zypper", "rpm", "rpmkeys"
        )

        private fun looksLikePackageManager(argv: List<String>): Boolean =
            argv.any { token ->
                val base = token.substringAfterLast('/')
                    .substringBefore('=')
                    .trim('"', '\'', '\\', '`', '$', '(', ')', ';', '&', '|')
                base in PACKAGE_MANAGER_NAMES ||
                    PACKAGE_MANAGER_NAMES.any { name -> base == name || base.startsWith("$name.") }
            }

        private fun readCurrentUid(): Int? = try {
            File("/proc/self/status").readLines()
                .firstOrNull { it.startsWith("Uid:") }
                ?.substringAfter("Uid:")
                ?.trim()
                ?.split(Regex("\\s+"))
                ?.firstOrNull()
                ?.toIntOrNull()
        } catch (_: Exception) {
            null
        }
    }
}

/** Tiny compatibility seam so the inventory stays JVM-testable. */
internal object ProcessHandleCompat {
    fun selfPid(): Int = try {
        // `ProcessHandle` is a Java 9 API that Android's public runtime does
        // not expose at the project's minSdk. `/proc/self` is the same
        // identity and works on every supported device/JVM.
        File("/proc/self").canonicalFile.name.toIntOrNull() ?: -1
    } catch (_: Throwable) {
        -1
    }
}
