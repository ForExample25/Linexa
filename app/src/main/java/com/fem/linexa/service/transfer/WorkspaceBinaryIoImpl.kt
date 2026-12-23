package com.fem.linexa.service.transfer

import android.app.Application
import android.os.StatFs
import com.fem.linexa.core.filesystem.AtomicTreeWriter
import com.fem.linexa.core.filesystem.RootfsPathGuard
import com.fem.linexa.domain.filemanager.BinaryIoExit
import com.fem.linexa.domain.filemanager.FileOpResult
import com.fem.linexa.domain.filemanager.ImportOutcome
import com.fem.linexa.domain.filemanager.WorkspaceBinaryIo
import com.fem.linexa.domain.filemanager.WorkspaceRootfsLocator
import com.fem.linexa.domain.filemanager.followLinks
import com.fem.linexa.domain.filemanager.transfer.CollisionPolicy
import com.fem.linexa.domain.filemanager.transfer.StreamCopy
import com.fem.linexa.domain.filemanager.transfer.TransferCancelledException
import com.fem.linexa.domain.filemanager.transfer.TransferNaming
import com.fem.linexa.service.runtime.WorkspaceFileManager
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Production [WorkspaceBinaryIo].
 *
 * The implementation deliberately contains **no** PRoot call: the rootfs is an
 * app-private directory, and the app uid owns every file in it. PRoot's
 * fake-id layer maps those host-owned files to the guest identity (see
 * `WorkspaceHomeLayout`'s ownership note), so a file created here appears to
 * the guest as a normal user file with 0644/0755 permissions — exactly what a
 * shell `cp` would produce.
 *
 * This is why the old "mutations must go through the guest" rule does not
 * apply to *content transfer*: ownership cannot diverge (the guest cannot
 * chown either), and atomicity is strictly better than a shell heredoc. The
 * operations that genuinely need the guest — package installs, rootfs
 * repairs, symlink-creating `cp -a` — stay on [com.fem.linexa.domain.filemanager.FileManager].
 */
@Singleton
class WorkspaceBinaryIoImpl @Inject constructor(
    private val application: Application,
    private val fileManager: WorkspaceFileManager,
    private val rootfsLocator: WorkspaceRootfsLocator
) : WorkspaceBinaryIo {

    override fun resolveTarget(workspaceId: String, guestPath: String): WorkspaceBinaryIo.Target {
        val normalized = normalizeGuest(guestPath)
            ?: return WorkspaceBinaryIo.Target.Refused("not an absolute workspace path: $guestPath")
        return targetFor(workspaceId, throughLinks(workspaceId, normalized, followFinal = true))
    }

    /** [guestPath] with rootfs symlinks followed, so bind rules see the real place. */
    private fun throughLinks(workspaceId: String, guestPath: String, followFinal: Boolean): String {
        val view = rootfsLocator.viewFor(workspaceId) ?: return guestPath
        // A path already under `/mnt/shared` is served by the shared folder.
        if (isUnder(guestPath, SHARED_GUEST_PATH)) return guestPath
        return view.followLinks(guestPath, followFinal)
    }

    /** The host backing of an already link-resolved guest path. */
    private fun targetFor(workspaceId: String, normalized: String): WorkspaceBinaryIo.Target {
        val view = rootfsLocator.viewFor(workspaceId)
            ?: return WorkspaceBinaryIo.Target.Unavailable

        // `/mnt/shared` is the one bind whose host side this app owns; map it
        // to the same folder the SAF "Public" root exposes.
        if (isUnder(normalized, SHARED_GUEST_PATH)) {
            val shared = application.getExternalFilesDir(null)
                ?: return WorkspaceBinaryIo.Target.Refused("external shared storage is unavailable")
            val root = File(shared, "shared")
            if (!root.isDirectory && !root.mkdirs()) {
                return WorkspaceBinaryIo.Target.Refused("cannot create the shared folder")
            }
            return WorkspaceBinaryIo.Target.Ready(root, SHARED_GUEST_PATH)
        }

        val boundPrefix = view.excludedGuestPrefixes
            .mapNotNull { normalizeGuest(it) }
            .firstOrNull { it != "/" && isUnder(normalized, it) }
        if (boundPrefix != null) {
            return WorkspaceBinaryIo.Target.Refused(
                "'$boundPrefix' is provided by the Linux runtime and cannot be written " +
                    "from Android storage."
            )
        }
        return WorkspaceBinaryIo.Target.Ready(view.rootfs, "")
    }

    override fun exists(workspaceId: String, guestPath: String): Boolean? {
        val host = hostPathFor(workspaceId, guestPath, followFinal = false) ?: return null
        return Files.exists(host, LinkOption.NOFOLLOW_LINKS)
    }

    override fun availableName(
        workspaceId: String,
        guestDir: String,
        name: String,
        policy: CollisionPolicy
    ): String? {
        val safe = TransferNaming.sanitize(name) ?: TransferNaming.FALLBACK_NAME
        val taken: (String) -> Boolean = { candidate ->
            exists(workspaceId, joinGuest(guestDir, candidate)) == true
        }
        return when (policy) {
            CollisionPolicy.REPLACE -> safe
            CollisionPolicy.SKIP -> if (taken(safe)) null else safe
            CollisionPolicy.KEEP_BOTH -> TransferNaming.uniqueName(safe, taken)
        }
    }

    override suspend fun importStream(
        workspaceId: String,
        guestPath: String,
        input: InputStream,
        expectedSize: Long?,
        replaceExisting: Boolean,
        isCancelled: () -> Boolean,
        onBytes: (Long) -> Unit
    ): FileOpResult<ImportOutcome> {
        val resolved = hostWriteTarget(workspaceId, guestPath)
            ?: return FileOpResult.Failure(-3, "Cannot write '$guestPath': destination is unavailable")
        val parent = resolved.hostFile.parentFile
        if (parent == null || !parent.isDirectory) {
            return FileOpResult.Failure(-2, "Cannot write '$guestPath': the folder does not exist")
        }

        return when (
            val result = AtomicTreeWriter.writeStream(
                root = resolved.root,
                guestPath = resolved.containerPath,
                input = input,
                expectedSize = expectedSize,
                replaceExisting = replaceExisting,
                isCancelled = isCancelled,
                onBytes = onBytes
            )
        ) {
            is AtomicTreeWriter.Result.Committed -> FileOpResult.Ok(
                ImportOutcome(guestPath = guestPath, bytes = result.bytes)
            )
            is AtomicTreeWriter.Result.Failed ->
                FileOpResult.Failure(-4, result.reason)
            AtomicTreeWriter.Result.Cancelled ->
                FileOpResult.Failure(BinaryIoExit.CANCELLED, "Import cancelled: $guestPath")
        }
    }

    override suspend fun createDirectory(
        workspaceId: String,
        guestDir: String
    ): FileOpResult<Unit> {
        val resolved = hostWriteTarget(workspaceId, guestDir)
            ?: return FileOpResult.Failure(-3, "Cannot create '$guestDir': destination is unavailable")
        return when (val failure = AtomicTreeWriter.ensureDirectory(resolved.root, resolved.containerPath)) {
            null -> FileOpResult.Ok(Unit)
            else -> FileOpResult.Failure(-4, failure.reason)
        }
    }

    override suspend fun openRead(
        workspaceId: String,
        guestPath: String
    ): FileOpResult<InputStream> {
        val host = hostPathFor(workspaceId, guestPath, followFinal = true)
            ?: return FileOpResult.Failure(-2, cannotResolveReason(workspaceId, guestPath))
        return try {
            if (!Files.isRegularFile(host) || !Files.isReadable(host)) {
                FileOpResult.Failure(-3, "Cannot read '$guestPath': not a readable file")
            } else {
                FileOpResult.Ok(Files.newInputStream(host))
            }
        } catch (e: IOException) {
            FileOpResult.Failure(-4, "Cannot read '$guestPath': ${e.message}")
        } catch (e: SecurityException) {
            FileOpResult.Failure(-4, "Cannot read '$guestPath': ${e.message}")
        }
    }

    override fun sizeOf(workspaceId: String, guestPath: String): Long? {
        val host = hostPathFor(workspaceId, guestPath, followFinal = true) ?: return null
        if (!Files.isRegularFile(host)) return null
        return runCatching { Files.size(host) }.getOrNull()
    }

    override fun availableBytes(workspaceId: String, guestPath: String): Long? {
        val root = when (val target = resolveTarget(workspaceId, guestPath)) {
            is WorkspaceBinaryIo.Target.Ready -> target.hostRoot
            else -> fileManager.getRootfsPath(workspaceId)
        }
        val path = if (root.exists()) root else fileManager.getWorkspaceBasePath(workspaceId)
        val target = if (path.exists()) path else application.filesDir
        return runCatching { StatFs(target.absolutePath).availableBytes }.getOrNull()
    }

    override suspend fun exportStream(
        workspaceId: String,
        guestPath: String,
        output: OutputStream,
        isCancelled: () -> Boolean,
        onBytes: (Long) -> Unit
    ): FileOpResult<Long> {
        return when (val opened = openRead(workspaceId, guestPath)) {
            is FileOpResult.Failure -> opened
            is FileOpResult.Ok -> {
                try {
                    opened.value.use { input ->
                        FileOpResult.Ok(
                            StreamCopy.copy(
                                input = input,
                                output = output,
                                isCancelled = isCancelled,
                                onBytes = onBytes
                            )
                        )
                    }
                } catch (e: TransferCancelledException) {
                    throw e
                } catch (e: IOException) {
                    FileOpResult.Failure(-4, "Cannot export '$guestPath': ${e.message}")
                }
            }
        }
    }

    override fun sweepStaleTemporaries(workspaceId: String, guestDir: String) {
        val resolved = hostWriteTarget(workspaceId, guestDir) ?: return
        AtomicTreeWriter.sweepStaleTemps(resolved.hostFile)
    }

    // ── resolution ──────────────────────────────────────────────────────────

    private data class HostWriteTarget(
        val root: File,
        /** Guest path relative to [root], always absolute ("/a/b"). */
        val containerPath: String,
        val hostFile: File
    )

    private fun hostWriteTarget(workspaceId: String, guestPath: String): HostWriteTarget? {
        val requested = normalizeGuest(guestPath) ?: return null
        val normalized = throughLinks(workspaceId, requested, followFinal = false)
        val target = targetFor(workspaceId, normalized)
        if (target !is WorkspaceBinaryIo.Target.Ready) return null
        val relative = relativeTo(normalized, target.guestPrefix) ?: return null
        val containerPath = "/" + relative
        val hostFile = if (relative.isEmpty()) target.hostRoot else File(target.hostRoot, relative)
        return HostWriteTarget(target.hostRoot, containerPath, hostFile)
    }

    /**
     * Resolves [guestPath] to a real host file. Uses the same component-wise,
     * symlink-aware guard as the write path, so a link inside the rootfs can
     * never redirect a read outside it.
     */
    private fun hostPathFor(
        workspaceId: String,
        guestPath: String,
        followFinal: Boolean
    ): Path? {
        val requested = normalizeGuest(guestPath) ?: return null
        val normalized = throughLinks(workspaceId, requested, followFinal)
        val target = targetFor(workspaceId, normalized)
        if (target !is WorkspaceBinaryIo.Target.Ready) return null
        val relative = relativeTo(normalized, target.guestPrefix) ?: return null
        val resolution = RootfsPathGuard.resolveGuestPath(
            rootfs = target.hostRoot,
            guestPath = "/" + relative,
            rejectDotDot = true,
            allowFinalSymlink = followFinal
        )
        if (resolution !is RootfsPathGuard.Resolution.Inside) return null
        return if (followFinal) resolution.resolvedPath else resolution.requestedPath
    }

    private fun cannotResolveReason(workspaceId: String, guestPath: String): String =
        when (val target = resolveTarget(workspaceId, guestPath)) {
            is WorkspaceBinaryIo.Target.Refused -> target.reason
            WorkspaceBinaryIo.Target.Unavailable -> "This workspace has no installed root filesystem"
            is WorkspaceBinaryIo.Target.Ready -> "Cannot resolve '$guestPath'"
        }

    // ── guest path helpers ──────────────────────────────────────────────────

    private fun normalizeGuest(path: String): String? {
        if (!path.startsWith("/")) return null
        if (path.indexOf('\u0000') >= 0) return null
        val parts = ArrayList<String>()
        path.split('/').forEach { part ->
            when (part) {
                "", "." -> Unit
                ".." -> if (parts.isNotEmpty()) parts.removeAt(parts.lastIndex)
                else -> parts.add(part)
            }
        }
        return "/" + parts.joinToString("/")
    }

    private fun isUnder(path: String, prefix: String): Boolean {
        if (prefix.isEmpty() || prefix == "/") return true
        return path == prefix || path.startsWith("$prefix/")
    }

    /** Guest path relative to [prefix], or null when it is not below it. */
    private fun relativeTo(path: String, prefix: String): String? {
        if (prefix.isEmpty() || prefix == "/") return path.trimStart('/')
        if (path == prefix) return ""
        if (!path.startsWith("$prefix/")) return null
        return path.removePrefix(prefix).trimStart('/')
    }

    private fun joinGuest(directory: String, name: String): String {
        val base = normalizeGuest(directory) ?: "/"
        return if (base == "/") "/$name" else "${base.trimEnd('/')}/$name"
    }

    private companion object {
        const val SHARED_GUEST_PATH = "/mnt/shared"
    }
}
