package com.fem.linexa.service.distro

import com.fem.linexa.core.logging.Logger
import com.fem.linexa.domain.distro.ChecksumFormat
import java.io.File
import java.security.MessageDigest
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Durable, app-managed storage for RootFS archives.
 *
 * The download cache that used to live inside a transient workspace
 * (`{workspace}/.download-cache`) was deleted with the workspace when the
 * user left the install flow or started over. A completed archive is a
 * reusable artifact, not scratch space, so it now lives under
 * `filesDir/rootfs-downloads/`:
 *
 * ```
 * rootfs-downloads/
 *   active/<identity>.part          in-flight bytes (Range-resumable)
 *   active/<identity>.part.meta     HttpDistroDownloader's validator sidecar
 *   completed/<identity>-<name>     validated, install-ready archive
 *   metadata/<identity>.json        source identity + validation state
 * ```
 *
 * Identity is a digest of distribution/version/architecture/source URL, not
 * the file name: two catalogs entries that happen to share a filename can
 * never be mistaken for one another. Records are written atomically so a
 * process death cannot leave a half-serialized metadata file.
 */
class RootFsDownloadStore(internal val rootDir: File) {

    private val activeDir = File(rootDir, ACTIVE_DIR)
    private val completedDir = File(rootDir, COMPLETED_DIR)
    private val metadataDir = File(rootDir, METADATA_DIR)
    private val lock = Any()

    init {
        activeDir.mkdirs()
        completedDir.mkdirs()
        metadataDir.mkdirs()
        // A crash between writing `<identity>.json.tmp` and renaming it leaves
        // an unreadable draft. It is never authoritative; drop it on startup.
        metadataDir.listFiles { file -> file.isFile && file.name.endsWith(".tmp") }
            ?.forEach { it.delete() }
        // A crash during the copy fallback leaves a staged archive that never
        // replaced its target. The original artifact is still authoritative.
        completedDir.listFiles { file -> file.isFile && file.name.endsWith(".new") }
            ?.forEach { it.delete() }
    }

    /** Stable identity for one catalog archive. Never derived from a file name. */
    fun identityFor(
        distroId: String,
        version: String,
        architecture: String,
        sourceUrl: String
    ): String = sha256Hex(
        listOf(distroId, version, architecture, sourceUrl.trim()).joinToString("\n")
    ).take(IDENTITY_LENGTH)

    fun identityFor(request: RootFsArchiveRequest): String = identityFor(
        distroId = request.distroId,
        version = request.version,
        architecture = request.architecture,
        sourceUrl = request.downloadUrl
    )

    /** The partial file a downloader appends to. Stable across process death. */
    fun activeFile(identity: String): File {
        activeDir.mkdirs()
        return File(activeDir, "$identity.part")
    }

    /** The downloader-owned `ETag`/`Last-Modified` sidecar. */
    fun sidecarFile(identity: String): File = File(activeDir, "$identity.part${HttpDistroDownloader.SIDECAR_SUFFIX}")

    /**
     * Begins (or resumes) the active-download record for [request]. Existing
     * partial bytes are deliberately retained: [HttpDistroDownloader] will
     * validate them against the persisted sidecar and continue with a Range
     * request when the representation still matches.
     */
    fun begin(request: RootFsArchiveRequest): RootFsArchiveRecord = synchronized(lock) {
        val identity = identityFor(request)
        val now = System.currentTimeMillis()
        val previous = readRecord(identity)
        val active = activeFile(identity)
        val completed = completedFile(identity, archiveFileName(request))
        val record = (previous ?: RootFsArchiveRecord(
            identity = identity,
            distroId = request.distroId,
            displayName = request.displayName,
            version = request.version,
            architecture = request.architecture,
            sourceUrl = request.downloadUrl,
            fileName = completed.name,
            createdAtMillis = now,
            updatedAtMillis = now,
            state = RootFsArchiveState.QUEUED
        )).copy(
            displayName = request.displayName,
            version = request.version,
            architecture = request.architecture,
            sourceUrl = request.downloadUrl,
            fileName = completed.name,
            bytesDownloaded = active.length().coerceAtLeast(0L),
            // The catalog size is the transfer's total even when the server
            // offers no Content-Length, so progress is real instead of
            // unknown.
            expectedBytes = request.expectedSizeBytes ?: previous?.expectedBytes,
            state = RootFsArchiveState.DOWNLOADING,
            updatedAtMillis = now,
            error = null
        )
        writeRecord(record)
        Logger.i(TAG, "RootFS download record $identity -> ${record.state} (${record.bytesDownloaded} bytes on disk)")
        record
    }

    /** Persisted progress, throttled by the caller; safe to call often. */
    fun recordProgress(
        identity: String,
        bytesDownloaded: Long,
        totalBytes: Long?
    ) {
        synchronized(lock) {
            val record = readRecord(identity) ?: return
            writeRecord(
                record.copy(
                    bytesDownloaded = bytesDownloaded.coerceAtLeast(0L),
                    expectedBytes = totalBytes ?: record.expectedBytes,
                    updatedAtMillis = System.currentTimeMillis()
                )
            )
        }
    }

    fun markState(identity: String, state: RootFsArchiveState, error: String? = null) = synchronized(lock) {
        val record = readRecord(identity) ?: return
        val activeBytes = activeFile(identity).length().coerceAtLeast(0L)
        writeRecord(
            record.copy(
                state = state,
                bytesDownloaded = if (state == RootFsArchiveState.DOWNLOADING) activeBytes else record.bytesDownloaded,
                error = error,
                updatedAtMillis = System.currentTimeMillis()
            )
        )
        Logger.i(TAG, "RootFS download $identity -> $state${error?.let { ": $it" } ?: ""}")
    }

    /**
     * Returns a completed archive only when the file is present, its recorded
     * size still matches, and any published checksum was actually verified.
     * Anything else is not a reusable download.
     */
    fun findReady(identity: String): RootFsArchiveRecord? = synchronized(lock) {
        val record = readRecord(identity) ?: return null
        // The completed artifact is independent of the latest transfer state:
        // a failed/paused "download again" must not hide yesterday's verified
        // archive. A record that never produced an archive has no
        // completedAtMillis and is still rejected.
        val hasCommittedArtifact = record.state == RootFsArchiveState.READY_TO_INSTALL ||
            record.state == RootFsArchiveState.COMPLETED ||
            record.completedAtMillis != null
        if (!hasCommittedArtifact) return null
        val file = completedFileFor(record) ?: return null
        if (!file.isFile || file.length() <= 0L) {
            Logger.w(TAG, "Completed RootFS record $identity has no file — ignoring it")
            return null
        }
        // The completed size is tracked separately from the size the latest
        // transfer expects: a failed "download again" may have updated the
        // latter from a changed upstream total without touching the archive.
        val completedBytes = record.completedBytes ?: record.expectedBytes
        if (completedBytes != null && completedBytes > 0 &&
            file.length() != completedBytes
        ) {
            Logger.w(
                TAG,
                "Completed RootFS record $identity has ${file.length()} bytes, expected " +
                    "$completedBytes — ignoring it"
            )
            return null
        }
        if (record.expectedSha256 != null) {
            if (!record.checksumVerified || !record.actualSha256.equals(record.expectedSha256, ignoreCase = true)) {
                Logger.w(TAG, "Completed RootFS record $identity failed checksum validation — ignoring it")
                return null
            }
        }
        record
    }

    fun readRecord(identity: String): RootFsArchiveRecord? {
        val file = metadataFile(identity)
        if (!file.isFile) return null
        return runCatching {
            json.decodeFromString<RootFsArchiveRecord>(file.readText())
        }.onFailure {
            Logger.w(TAG, "Unreadable RootFS metadata $identity: ${it.message}")
        }.getOrNull()
    }

    fun listRecords(): List<RootFsArchiveRecord> =
        metadataDir.listFiles { file -> file.isFile && file.name.endsWith(".json") }
            .orEmpty()
            .mapNotNull { runCatching { json.decodeFromString<RootFsArchiveRecord>(it.readText()) }.getOrNull() }
            .sortedByDescending { it.updatedAtMillis }

    /**
     * Moves validated bytes into the completed store. The previous archive for
     * the same identity is replaced only after the new file has landed, so a
     * failed "download again" never destroys a usable archive.
     *
     * @return the committed record, or null when the checksum/size validation
     *   failed (the active bytes are then discarded).
     */
    fun commit(
        identity: String,
        activeFile: File,
        sha256: String,
        expectedSha256: String?,
        totalBytes: Long?
    ): RootFsArchiveRecord? = synchronized(lock) {
        val record = readRecord(identity) ?: return null
        val previousArtifact = completedFileFor(record)
        if (expectedSha256 != null && !expectedSha256.equals(sha256, ignoreCase = true)) {
            Logger.w(TAG, "Checksum mismatch for $identity — refusing to publish the archive")
            discardActive(identity)
            writeRecord(
                if (previousArtifact != null) {
                    // "Download again" fetched bad bytes. Keep the earlier
                    // validated artifact's checksum facts intact so it stays
                    // reusable; only the transfer's error is recorded.
                    record.copy(
                        state = RootFsArchiveState.FAILED,
                        error = "Downloaded archive failed SHA-256 validation",
                        updatedAtMillis = System.currentTimeMillis()
                    )
                } else {
                    record.copy(
                        state = RootFsArchiveState.FAILED,
                        actualSha256 = sha256,
                        checksumVerified = false,
                        expectedSha256 = expectedSha256,
                        error = "Downloaded archive failed SHA-256 validation",
                        updatedAtMillis = System.currentTimeMillis()
                    )
                }
            )
            return null
        }
        val target = previousArtifact ?: File(completedDir, record.fileName)
        target.parentFile?.mkdirs()
        val staged = File(target.parentFile, "${target.name}.new")
        val moved = when {
            // POSIX rename replaces the old artifact atomically.
            activeFile.renameTo(target) -> true
            else -> runCatching {
                // Copy beside the target first: a failed copy must never
                // truncate a previously validated archive being replaced by
                // "download again".
                activeFile.copyTo(staged, overwrite = true)
                if (staged.renameTo(target)) {
                    activeFile.delete()
                    true
                } else {
                    staged.delete()
                    false
                }
            }.onFailure { staged.delete() }.getOrDefault(false)
        }
        if (!moved) {
            Logger.w(TAG, "Could not move completed archive $identity to ${target.absolutePath}")
            return null
        }
        sidecarFile(identity).delete()
        val now = System.currentTimeMillis()
        val committed = record.copy(
            state = RootFsArchiveState.READY_TO_INSTALL,
            expectedBytes = totalBytes ?: target.length(),
            completedBytes = target.length(),
            bytesDownloaded = target.length(),
            expectedSha256 = expectedSha256,
            actualSha256 = sha256,
            checksumVerified = expectedSha256 != null,
            fileName = target.name,
            localPath = target.absolutePath,
            completedAtMillis = now,
            updatedAtMillis = now,
            error = null
        )
        writeRecord(committed)
        Logger.i(
            TAG,
            "RootFS archive ready: $identity (${target.length()} bytes, verified=${committed.checksumVerified}) at ${target.absolutePath}"
        )
        committed
    }

    /** Delete a completed archive and its metadata (explicit user action only). */
    fun deleteArchive(identity: String): Boolean = synchronized(lock) {
        val record = readRecord(identity)
        if (record != null) completedFileFor(record)?.delete()
        discardActive(identity)
        val removed = metadataFile(identity).delete()
        Logger.i(TAG, "Deleted RootFS archive $identity (metadataRemoved=$removed)")
        true
    }

    /**
     * A downloaded archive that failed validation/analysis must not be offered
     * for reuse. Only the completed artifact is removed; an unrelated active
     * partial (from "download again") is left alone.
     */
    fun invalidate(identity: String, reason: String) = synchronized(lock) {
        val record = readRecord(identity)
        if (record != null) completedFileFor(record)?.delete()
        writeRecord(
            (record ?: RootFsArchiveRecord(
                identity = identity,
                distroId = "",
                displayName = "",
                version = "",
                architecture = "",
                sourceUrl = "",
                fileName = "$identity.invalid",
                createdAtMillis = System.currentTimeMillis(),
                updatedAtMillis = System.currentTimeMillis(),
                state = RootFsArchiveState.FAILED
            )).copy(
                state = RootFsArchiveState.FAILED,
                checksumVerified = false,
                completedBytes = null,
                completedAtMillis = null,
                localPath = null,
                error = reason,
                updatedAtMillis = System.currentTimeMillis()
            )
        )
        Logger.w(TAG, "Invalidated RootFS archive $identity: $reason")
    }

    /** Cancel stops the transfer and discards only the unfinished bytes. */
    fun cancelActive(identity: String) = synchronized(lock) {
        discardActive(identity)
        readRecord(identity)?.let { record ->
            writeRecord(
                record.copy(
                    state = RootFsArchiveState.CANCELLED,
                    updatedAtMillis = System.currentTimeMillis(),
                    error = null
                )
            )
        }
    }

    fun discardActive(identity: String) {
        val partial = activeFile(identity)
        if (partial.exists() && !partial.delete()) {
            Logger.w(TAG, "Could not delete partial ${partial.absolutePath}")
        }
        sidecarFile(identity).delete()
    }

    /** Absolute path recorded for the completed file, when it still exists. */
    fun completedFileFor(record: RootFsArchiveRecord): File? {
        record.localPath?.let { path -> File(path).takeIf { it.isFile } }?.let { return it }
        return File(completedDir, record.fileName).takeIf { it.isFile }
    }

    private fun completedFile(identity: String, name: String): File =
        File(completedDir, "${identity}-${sanitize(name)}")

    private fun metadataFile(identity: String): File = File(metadataDir, "$identity.json")

    private fun writeRecord(record: RootFsArchiveRecord): Boolean = runCatching {
        metadataDir.mkdirs()
        val target = metadataFile(record.identity)
        val tmp = File(target.parentFile, target.name + ".tmp")
        tmp.writeText(json.encodeToString(record))
        if (tmp.renameTo(target)) {
            true
        } else {
            // Cross-device rename can fail even on the same tree; copy is the
            // fallback and throws on a real I/O failure, which runCatching
            // turns into `false`.
            tmp.copyTo(target, overwrite = true)
            tmp.delete()
            true
        }
    }.onFailure {
        Logger.w(TAG, "Could not persist RootFS metadata ${record.identity}: ${it.message}")
    }.getOrDefault(false)

    private fun archiveFileName(request: RootFsArchiveRequest): String {
        val raw = request.downloadUrl.substringAfterLast('/').substringBefore('?').ifBlank {
            "${request.distroId}-${request.version}.tar.gz"
        }
        return sanitize(raw)
    }

    private fun sanitize(name: String): String {
        val cleaned = name.replace(Regex("[^A-Za-z0-9._-]"), "_").trim('_')
        return cleaned.ifBlank { "rootfs.tar.gz" }
    }

    private fun sha256Hex(value: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    companion object {
        private const val TAG = "RootFsDownloadStore"
        private const val ACTIVE_DIR = "active"
        private const val COMPLETED_DIR = "completed"
        private const val METADATA_DIR = "metadata"
        private const val IDENTITY_LENGTH = 32

        val json = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
        }

        /** Production location: persistent internal app storage, never cacheDir. */
        const val ROOT_DIR_NAME = "rootfs-downloads"
    }
}

/** Everything needed to identify, download, and validate one catalog archive. */
data class RootFsArchiveRequest(
    val distroId: String,
    val displayName: String,
    val version: String,
    val architecture: String = "arm64-v8a",
    val downloadUrl: String,
    val checksumUrl: String? = null,
    val checksumFormat: ChecksumFormat = ChecksumFormat.NONE,
    /** The upstream archive name used to pick the right line from a SHA256SUMS list. */
    val checksumLookupName: String = downloadUrl.substringAfterLast('/'),
    /**
     * Expected digest published inline by the catalog. When present it is
     * authoritative and [checksumUrl] is ignored; a malformed value fails the
     * transfer instead of silently falling back to "unverified".
     */
    val sha256: String? = null,
    /**
     * Exact artifact size the catalog publishes. Enforced by the downloader:
     * a transfer that grows past it is aborted, and a completed file of any
     * other size is rejected before it can be installed. Null for sources that
     * publish no size, where the HTTP total (when one is offered) is all the
     * pipeline can know.
     */
    val expectedSizeBytes: Long? = null
)

/** Durable state machine for one archive. */
@Serializable
enum class RootFsArchiveState {
    QUEUED,
    DOWNLOADING,
    PAUSED,
    INTERRUPTED,
    VALIDATING,
    COMPLETED,
    READY_TO_INSTALL,
    FAILED,
    CANCELLED
}

@Serializable
data class RootFsArchiveRecord(
    val identity: String,
    val distroId: String,
    val displayName: String,
    val version: String,
    val architecture: String,
    val sourceUrl: String,
    val fileName: String,
    val createdAtMillis: Long,
    val updatedAtMillis: Long,
    val state: RootFsArchiveState,
    val expectedBytes: Long? = null,
    val bytesDownloaded: Long = 0L,
    /** Size of the published completed artifact, independent of a newer transfer. */
    val completedBytes: Long? = null,
    val expectedSha256: String? = null,
    val actualSha256: String? = null,
    val checksumVerified: Boolean = false,
    val localPath: String? = null,
    val completedAtMillis: Long? = null,
    val error: String? = null
) {
    /**
     * Whether the completed bytes were verified against [digest]. A null
     * digest means the source published none, so legacy reuse behavior is
     * unchanged; a non-null digest must match the recorded expected value and
     * that value must actually have been verified.
     */
    fun isVerifiedFor(digest: String?): Boolean =
        digest == null || (checksumVerified && expectedSha256?.equals(digest, ignoreCase = true) == true)
}
