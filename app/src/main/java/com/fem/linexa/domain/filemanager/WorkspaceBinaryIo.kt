package com.fem.linexa.domain.filemanager

import java.io.File
import java.io.InputStream
import java.io.OutputStream
import com.fem.linexa.domain.filemanager.transfer.CollisionPolicy

/**
 * Binary-safe I/O against a workspace's on-disk tree.
 *
 * ## Why a separate port from [FileManager]
 *
 * [FileManager] is the guest-command surface: every method is a PRoot `exec`
 * (or a read-only host fast path) and none of it is byte-oriented. Import and
 * export cannot be expressed there without smuggling the payload through a
 * shell argument or a command's stdout, which is exactly the 512 KiB /
 * text-only limitation this replaces. This port is the streaming half:
 *
 *  - destinations are resolved through the same containment and symlink rules
 *    as [HostFileAccess] (the app-private rootfs is not a trust boundary the
 *    caller may cross);
 *  - every write is staged in the destination directory and installed with an
 *    atomic rename ([com.fem.linexa.core.filesystem.AtomicTreeWriter]), so a
 *    cancelled or failed transfer never appears as a complete file;
 *  - reads are `InputStream`s: the caller decides how much to buffer.
 *
 * ## The `/mnt/shared` mapping
 *
 * PRoot bind-mounts `{externalFilesDir}/shared` over the guest's
 * `/mnt/shared`, so the host directory inside the rootfs is NOT what the
 * guest sees. [resolveTarget] maps that one prefix to the real host folder
 * (the same folder the SAF "Public" root exposes). Every other bind-mounted
 * prefix (`/proc`, `/sys`, `/dev`, `/run`, and `launch.bindMounts` targets)
 * is refused: writing to its host-side shadow directory would silently write
 * somewhere the guest never reads.
 */
interface WorkspaceBinaryIo {

    /** Where a guest path's bytes actually live on the host. */
    sealed interface Target {
        /**
         * @param hostRoot the real host directory the guest prefix is backed by.
         * @param guestPrefix the guest path that maps to [hostRoot] ("" for the
         *   rootfs itself, "/mnt/shared" for shared storage).
         */
        data class Ready(val hostRoot: File, val guestPrefix: String) : Target

        /** The guest path is served by a bind mount this layer cannot write. */
        data class Refused(val reason: String) : Target

        /** The workspace has no installed rootfs. */
        data object Unavailable : Target
    }

    /** Resolves the host backing for [guestPath] (a file or directory). */
    fun resolveTarget(workspaceId: String, guestPath: String): Target

    /**
     * Whether [guestPath] already exists (any type, links not followed).
     * Returns null when the workspace or the path cannot be resolved.
     */
    fun exists(workspaceId: String, guestPath: String): Boolean?

    /** The next free name in [guestDir] for [name], honouring [CollisionPolicy]. */
    fun availableName(
        workspaceId: String,
        guestDir: String,
        name: String,
        policy: CollisionPolicy
    ): String?

    /**
     * Streams [input] into [guestPath] atomically.
     *
     * @param expectedSize advisory payload length (progress + short-read check).
     * @param replaceExisting false makes the write fail if the destination
     *   exists (the KEEP_BOTH path re-checks under the same name it resolved).
     */
    suspend fun importStream(
        workspaceId: String,
        guestPath: String,
        input: InputStream,
        expectedSize: Long? = null,
        replaceExisting: Boolean = true,
        isCancelled: () -> Boolean = { false },
        onBytes: (Long) -> Unit = {}
    ): FileOpResult<ImportOutcome>

    /** Creates [guestDir] and any missing ancestors. */
    suspend fun createDirectory(workspaceId: String, guestDir: String): FileOpResult<Unit>

    /** Opens [guestPath] for streaming reads, or fails with the real reason. */
    suspend fun openRead(workspaceId: String, guestPath: String): FileOpResult<InputStream>

    /** Exact byte length of a regular file, or null when unknown/not a file. */
    fun sizeOf(workspaceId: String, guestPath: String): Long?

    /** Free bytes on the volume backing [guestPath], or null when unknown. */
    fun availableBytes(workspaceId: String, guestPath: String): Long?

    /**
     * Streams [guestPath] into [output]. Returns the byte count written.
     * The caller owns [output] and must close it.
     */
    suspend fun exportStream(
        workspaceId: String,
        guestPath: String,
        output: OutputStream,
        isCancelled: () -> Boolean = { false },
        onBytes: (Long) -> Unit = {}
    ): FileOpResult<Long>

    /** Reclaims staging debris left by a previous process in [guestDir]. */
    fun sweepStaleTemporaries(workspaceId: String, guestDir: String)
}

/** Outcome of one installed file. */
data class ImportOutcome(
    val guestPath: String,
    val bytes: Long
)

/** Shared exit statuses of [WorkspaceBinaryIo] results. */
object BinaryIoExit {
    /** The destination is unavailable / not writable. */
    const val UNAVAILABLE = -3

    /** The transfer was cancelled by the caller; nothing was installed. */
    const val CANCELLED = -5
}
