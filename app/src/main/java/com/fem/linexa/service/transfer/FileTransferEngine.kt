package com.fem.linexa.service.transfer

import android.app.Application
import android.content.ContentResolver
import android.net.Uri
import com.fem.linexa.core.logging.Logger
import com.fem.linexa.domain.filemanager.BinaryIoExit
import com.fem.linexa.domain.filemanager.FileOpResult
import com.fem.linexa.domain.filemanager.WorkspaceBinaryIo
import com.fem.linexa.domain.filemanager.transfer.CollisionPolicy
import com.fem.linexa.domain.filemanager.transfer.StorageBudget
import com.fem.linexa.domain.filemanager.transfer.TransferCancelledException
import com.fem.linexa.domain.filemanager.transfer.TransferFailure
import com.fem.linexa.domain.filemanager.transfer.TransferNaming
import com.fem.linexa.domain.filemanager.transfer.TransferProgress
import com.fem.linexa.domain.filemanager.transfer.TransferSummary
import java.io.FileNotFoundException
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Application-scoped binary transfer coordinator for the File Manager.
 *
 * ## Why not the ViewModel
 *
 * A transfer is a long, user-visible operation whose lifetime is not the
 * screen's: rotating the device, opening a preview, switching to Android
 * storage or navigating back to the workspace list must not abort an import.
 * This object owns its own [CoroutineScope] on [Dispatchers.IO] and keeps
 * publishing progress after the screen that started it is gone (the screen
 * re-collects the same [state] when it returns).
 *
 * ## What it guarantees
 *
 *  - byte-exact streaming with a fixed 64 KiB buffer (no whole-file buffering);
 *  - the destination is written through [WorkspaceBinaryIo]'s staging +
 *    atomic-rename path, so a cancel/failure never leaves a truncated file
 *    visible under the requested name;
 *  - a clear per-item collision policy (default KEEP_BOTH) and never a silent
 *    overwrite;
 *  - per-item failures do not abort the rest of a multi-file import;
 *  - exactly one transfer at a time, with cooperative cancellation that is
 *    honoured inside the stream loop.
 *
 * ## Known limitation
 *
 * A transfer lives in the app process. It survives configuration changes and
 * navigation (which is what the requirement is about), but not process death
 * (force-stop, low-memory kill). Long cloud-backed imports therefore keep
 * running while the app is in the background only as long as Android keeps
 * the process; the staging-file sweep makes a killed transfer harmless (the
 * destination is untouched and the debris is reclaimed on the next import).
 */
@Singleton
class FileTransferEngine @Inject constructor(
    private val application: Application,
    private val binaryIo: WorkspaceBinaryIo
) {

    enum class Kind { IMPORT, EXPORT }

    /** A transfer's complete observable snapshot. */
    data class State(
        val id: Long,
        val kind: Kind,
        val workspaceId: String,
        /** Localized-by-caller destination description (workspace · folder). */
        val destinationLabel: String,
        val progress: TransferProgress,
        val running: Boolean,
        val summary: TransferSummary? = null,
        val error: TransferError? = null,
        val errorDetail: String? = null,
        /** Populated for INSUFFICIENT_STORAGE so the UI can format real sizes. */
        val requiredBytes: Long? = null,
        val availableBytes: Long? = null
    )

    enum class TransferError {
        /** Free space is known to be smaller than the incoming payload. */
        INSUFFICIENT_STORAGE,

        /** The chosen destination cannot accept writes (bind mount, no rootfs). */
        DESTINATION_UNAVAILABLE,

        /** A picked folder contained nothing importable. */
        NOTHING_TO_IMPORT,

        /** No import source was supplied. */
        NO_SOURCES,

        /** The export destination could not be opened. */
        EXPORT_DESTINATION_UNAVAILABLE,

        /** The transfer failed before/around the stream (see [State.errorDetail]). */
        TRANSFER_FAILED
    }

    private val _state = MutableStateFlow<State?>(null)
    val state: StateFlow<State?> = _state.asStateFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()

    private var job: Job? = null

    @Volatile
    private var cancelRequested = false

    @Volatile
    private var activeId: Long = 0L

    private var nextId: Long = 0L

    /** True while any transfer (import or export) is running. */
    val isRunning: Boolean get() = job?.isActive == true

    // ── public entry points ─────────────────────────────────────────────────

    /**
     * Imports [sources] (one content URI per file) into [destinationGuestDir].
     *
     * @return false when a transfer is already running.
     */
    fun importFiles(
        workspaceId: String,
        destinationGuestDir: String,
        destinationLabel: String,
        sources: List<Uri>,
        policy: CollisionPolicy
    ): Boolean {
        if (sources.isEmpty()) {
            publishError(TransferError.NO_SOURCES, "no source documents selected")
            return true
        }
        return start(Kind.IMPORT, workspaceId, destinationLabel) { reporter ->
            val resolver = application.contentResolver
            val items = sources.mapNotNull { uri ->
                val meta = SafDocuments.meta(resolver, uri)
                val name = meta?.displayName
                if (name == null) {
                    reporter.recordFailure(uri.toString(), "the provider did not return a name")
                    null
                } else {
                    ImportItem(
                        uri = uri,
                        name = name,
                        size = meta.sizeBytes,
                        isDirectory = meta.isDirectory,
                        relativeSegments = listOf(name)
                    )
                }
            }
            importResolved(workspaceId, destinationGuestDir, items, policy, reporter)
        }
    }

    /**
     * Whether importing [sources] into [destinationGuestDir] would collide
     * with an item that already exists there.
     *
     * The collision dialog is only warranted when this is true; a clean import
     * goes straight to [importFiles] with the default safe policy. The check
     * mirrors the resolution [importResolved] performs (sanitized final
     * segment, same destination join) so it can never disagree with the
     * actual write.
     */
    suspend fun hasFileImportCollision(
        workspaceId: String,
        destinationGuestDir: String,
        sources: List<Uri>
    ): Boolean = withContext(Dispatchers.IO) {
        val resolver = application.contentResolver
        sources.any { uri ->
            val name = SafDocuments.meta(resolver, uri)?.displayName ?: return@any false
            val segments = safeSegments(listOf(name)) ?: return@any false
            binaryIo.exists(workspaceId, joinGuest(destinationGuestDir, segments)) == true
        }
    }

    /**
     * Whether any file in the picked SAF tree would collide with an existing
     * item under [destinationGuestDir]. Existing directories are merged by
     * the import itself, so only file entries count as collisions.
     */
    suspend fun hasTreeImportCollision(
        workspaceId: String,
        destinationGuestDir: String,
        treeUri: Uri
    ): Boolean = withContext(Dispatchers.IO) {
        val resolver = application.contentResolver
        SafDocuments.walk(resolver, treeUri).any { child ->
            if (child.entry.isDirectory) return@any false
            val segments = safeSegments(child.relativeSegments) ?: return@any false
            binaryIo.exists(workspaceId, joinGuest(destinationGuestDir, segments)) == true
        }
    }

    /**
     * Imports a picked SAF tree, preserving its directory structure.
     *
     * @return false when a transfer is already running.
     */
    fun importTree(
        workspaceId: String,
        destinationGuestDir: String,
        destinationLabel: String,
        treeUri: Uri,
        policy: CollisionPolicy
    ): Boolean = start(Kind.IMPORT, workspaceId, destinationLabel) { reporter ->
        val resolver = application.contentResolver
        val walked = SafDocuments.walk(resolver, treeUri)
        if (walked.isEmpty()) {
            publishError(
                TransferError.NOTHING_TO_IMPORT,
                "the selected folder is empty or its provider refused access"
            )
            reporter.summary(0)
        } else {
            val items = walked.map { child ->
                ImportItem(
                    uri = child.entry.uri,
                    name = child.entry.displayName ?: "",
                    size = child.entry.sizeBytes,
                    isDirectory = child.entry.isDirectory,
                    relativeSegments = child.relativeSegments
                )
            }
            importResolved(workspaceId, destinationGuestDir, items, policy, reporter)
        }
    }

    /** Exports one workspace file to a SAF destination URI. */
    fun exportFile(
        workspaceId: String,
        guestPath: String,
        destinationLabel: String,
        destinationUri: Uri
    ): Boolean = start(Kind.EXPORT, workspaceId, destinationLabel) { reporter ->
        val name = guestPath.substringAfterLast('/')
        val size = binaryIo.sizeOf(workspaceId, guestPath)
        reporter.configure(totalFiles = 1, totalBytes = size)
        reporter.beginFile(name, size)
        // A `CreateDocument` target is a real, empty document the provider has
        // already published. If the stream fails or the user cancels, leaving
        // that empty/partial document behind looks like a successful export of
        // an empty file, so it is deleted (or truncated when delete is not
        // supported). Success is latched only after the output stream closes
        // cleanly, so a failing close takes the cleanup path too.
        var destinationComplete = false
        try {
            val output = try {
                application.contentResolver.openOutputStream(destinationUri, "wt")
            } catch (e: IOException) {
                Logger.w(TAG, "cannot open export destination $destinationUri: ${e.message}")
                null
            } catch (e: SecurityException) {
                Logger.w(TAG, "export destination refused $destinationUri: ${e.message}")
                null
            }
            if (output == null) {
                reporter.failWith(
                    TransferError.EXPORT_DESTINATION_UNAVAILABLE,
                    "cannot open the selected destination"
                )
            } else {
                val exported = output.use { stream ->
                    when (
                        val result = binaryIo.exportStream(
                            workspaceId = workspaceId,
                            guestPath = guestPath,
                            output = stream,
                            isCancelled = ::isCancelRequested,
                            onBytes = reporter::addBytes
                        )
                    ) {
                        is FileOpResult.Ok -> {
                            val written = result.value
                            if (size != null && size >= 0L && written != size) {
                                reporter.recordFailure(
                                    name,
                                    "the file changed during export: expected $size bytes, sent $written"
                                )
                                false
                            } else {
                                true
                            }
                        }
                        is FileOpResult.Failure -> {
                            reporter.recordFailure(name, result.message)
                            false
                        }
                    }
                }
                if (exported) {
                    reporter.completeFile()
                    reporter.publish(force = true)
                    destinationComplete = true
                    TransferSummary(
                        completedFiles = 1,
                        bytesTransferred = reporter.bytesTransferred
                    )
                } else {
                    reporter.summary(0)
                }
            }
        } catch (_: TransferCancelledException) {
            reporter.summary(0, cancelled = true)
        } catch (e: IOException) {
            reporter.recordFailure(name, e.message ?: "write failed")
            reporter.summary(0)
        } catch (e: SecurityException) {
            reporter.recordFailure(name, e.message ?: "write refused")
            reporter.summary(0)
        } finally {
            if (!destinationComplete) discardExportDestination(destinationUri)
        }
    }

    /**
     * Best-effort removal of a SAF export target that was not completed.
     *
     * `ContentResolver.delete` is the only cross-provider primitive; some
     * providers refuse it. In that case reopening with `"wt"` truncates the
     * document so a failed export never masquerades as an empty success. A
     * cleanup failure is logged, never reported as a transfer success.
     */
    private fun discardExportDestination(uri: Uri) {
        val resolver = application.contentResolver
        val deleted = runCatching { resolver.delete(uri, null, null) }.getOrDefault(0)
        if (deleted > 0) return
        runCatching {
            resolver.openOutputStream(uri, "wt")?.use { }
        }.onFailure {
            Logger.w(TAG, "cannot discard failed export target $uri: ${it.message}")
        }
    }

    /** Requests cancellation of the running transfer; returns immediately. */
    fun cancel() {
        cancelRequested = true
    }

    /** Drops a completed transfer's state (the screen is done showing it). */
    fun dismiss() {
        if (isRunning) return
        _state.value = null
    }

    // ── the shared run loop ─────────────────────────────────────────────────

    private class ImportItem(
        val uri: Uri,
        val name: String,
        val size: Long?,
        val isDirectory: Boolean,
        val relativeSegments: List<String>
    )

    private fun start(
        kind: Kind,
        workspaceId: String,
        destinationLabel: String,
        body: suspend (Reporter) -> TransferSummary
    ): Boolean {
        synchronized(lock) {
            if (job?.isActive == true) return false
            cancelRequested = false
            val id = ++nextId
            activeId = id
            val reporter = Reporter(id, kind, workspaceId, destinationLabel)
            _state.value = reporter.snapshot(running = true)
            job = scope.launch {
                val summary = try {
                    body(reporter)
                } catch (_: CancellationException) {
                    reporter.summary(reporter.filesCompleted, cancelled = true)
                } catch (e: Exception) {
                    Logger.e(TAG, "transfer $id failed", e)
                    reporter.recordFailure(
                        reporter.currentName,
                        e.message ?: e.javaClass.simpleName
                    )
                    reporter.summary(reporter.filesCompleted)
                }
                if (activeId == id) {
                    val previous = _state.value
                    _state.value = reporter.snapshot(running = false, summary = summary)
                        .copy(
                            error = previous?.error,
                            errorDetail = previous?.errorDetail,
                            requiredBytes = previous?.requiredBytes,
                            availableBytes = previous?.availableBytes
                        )
                }
            }
            return true
        }
    }

    private suspend fun importResolved(
        workspaceId: String,
        destinationGuestDir: String,
        items: List<ImportItem>,
        policy: CollisionPolicy,
        reporter: Reporter
    ): TransferSummary {
        if (items.isEmpty()) {
            return reporter.summary(0)
        }
        // The destination must accept writes before the first byte is read.
        val destinationCheck = binaryIo.resolveTarget(workspaceId, destinationGuestDir)
        when (destinationCheck) {
            is WorkspaceBinaryIo.Target.Refused -> {
                publishError(TransferError.DESTINATION_UNAVAILABLE, destinationCheck.reason)
                return reporter.summary(0)
            }
            WorkspaceBinaryIo.Target.Unavailable -> {
                publishError(
                    TransferError.DESTINATION_UNAVAILABLE,
                    "the workspace has no installed root filesystem"
                )
                return reporter.summary(0)
            }
            is WorkspaceBinaryIo.Target.Ready -> Unit
        }
        binaryIo.sweepStaleTemporaries(workspaceId, destinationGuestDir)

        val fileItems = items.filter { !it.isDirectory }
        val required = StorageBudget.requiredBytes(fileItems.map { it.size })
        val available = binaryIo.availableBytes(workspaceId, destinationGuestDir)
        if (StorageBudget.isInsufficient(required, available)) {
            publishError(
                TransferError.INSUFFICIENT_STORAGE,
                "need $required bytes, only $available available"
            )
            _state.value = _state.value?.copy(
                requiredBytes = required,
                availableBytes = available
            )
            return reporter.summary(0)
        }

        reporter.configure(
            totalFiles = fileItems.size,
            totalBytes = required
        )

        var completed = 0
        val resolver = application.contentResolver
        // The destination root was swept before the loop; a folder import can
        // also leave debris in nested directories if a previous process died.
        // Sweep each distinct parent once, not once per file.
        val sweptParents = HashSet<String>()

        // Directories first: parents (BFS level order) precede their children.
        for (item in items) {
            if (isCancelRequested()) {
                return reporter.summary(completed, cancelled = true)
            }
            if (item.isDirectory) {
                val segments = safeSegments(item.relativeSegments)
                if (segments == null) {
                    reporter.recordFailure(item.name, "the folder name is not usable")
                    continue
                }
                val target = joinGuest(destinationGuestDir, segments)
                when (val created = binaryIo.createDirectory(workspaceId, target)) {
                    is FileOpResult.Failure -> reporter.recordFailure(
                        segments.joinToString("/"),
                        created.message
                    )
                    is FileOpResult.Ok -> Unit
                }
                continue
            }

            val segments = safeSegments(item.relativeSegments)
            if (segments == null) {
                reporter.recordFailure(item.name, "the file name is not usable")
                continue
            }
            val parentDir = joinGuest(destinationGuestDir, segments.dropLast(1))
            if (sweptParents.add(parentDir)) {
                binaryIo.sweepStaleTemporaries(workspaceId, parentDir)
            }
            val requestedName = segments.last()
            val chosen = binaryIo.availableName(
                workspaceId = workspaceId,
                guestDir = parentDir,
                name = requestedName,
                policy = policy
            )
            if (chosen == null) {
                reporter.skip()
                continue
            }
            val target = joinGuest(parentDir, listOf(chosen))
            reporter.beginFile(chosen, item.size)
            val stream = try {
                resolver.openInputStream(item.uri)
            } catch (e: FileNotFoundException) {
                null
            } catch (e: SecurityException) {
                null
            } catch (e: IOException) {
                null
            }
            if (stream == null) {
                reporter.recordFailure(
                    segments.joinToString("/"),
                    "the source document could not be opened"
                )
                continue
            }
            stream.use { input ->
                when (
                    val result = binaryIo.importStream(
                        workspaceId = workspaceId,
                        guestPath = target,
                        input = input,
                        expectedSize = item.size,
                        replaceExisting = policy == CollisionPolicy.REPLACE,
                        isCancelled = ::isCancelRequested,
                        onBytes = reporter::addBytes
                    )
                ) {
                    is FileOpResult.Ok -> {
                        completed++
                        reporter.completeFile()
                    }
                    is FileOpResult.Failure -> {
                        if (result.exitCode == BinaryIoExit.CANCELLED) {
                            return reporter.summary(completed, cancelled = true)
                        }
                        reporter.recordFailure(segments.joinToString("/"), result.message)
                    }
                }
            }
        }
        reporter.publish(force = true)
        return reporter.summary(completed, cancelled = isCancelRequested())
    }

    /** Sanitizes every provider-supplied segment, or returns null if one is unusable. */
    private fun safeSegments(raw: List<String>): List<String>? {
        if (raw.isEmpty()) return null
        return raw.map { TransferNaming.sanitize(it) ?: return null }
    }

    private fun joinGuest(base: String, segments: List<String>): String {
        if (segments.isEmpty()) return base
        val prefix = base.trimEnd('/')
        return if (prefix.isEmpty()) "/" + segments.joinToString("/")
        else prefix + "/" + segments.joinToString("/")
    }

    private fun isCancelRequested(): Boolean = cancelRequested

    private fun publishError(error: TransferError, detail: String?) {
        val current = _state.value ?: return
        _state.value = current.copy(running = false, error = error, errorDetail = detail)
    }

    // ── progress ────────────────────────────────────────────────────────────

    /**
     * Mutable counters + throttled publication. A progress state is published
     * at most every [PROGRESS_THROTTLE_MS] (plus on every file boundary) so a
     * 64 KiB chunk loop does not allocate thousands of Compose states.
     */
    private inner class Reporter(
        private val id: Long,
        private val kind: Kind,
        private val workspaceId: String,
        private val destinationLabel: String
    ) {
        private val startedAt = System.currentTimeMillis()
        private var lastPublishAt = 0L

        private var totalFiles: Int? = null
        private var totalBytes: Long? = null

        var filesCompleted = 0
            private set
        var skippedFiles = 0
            private set
        var bytesTransferred = 0L
            private set
        var currentName: String = ""
            private set
        private var currentFileBytes = 0L
        private var currentFileSize: Long? = null

        /** Every item that could not be transferred, in encounter order. */
        val failures = ArrayList<TransferFailure>()

        fun configure(totalFiles: Int?, totalBytes: Long?) {
            this.totalFiles = totalFiles
            this.totalBytes = totalBytes
            publish(force = true)
        }

        fun beginFile(name: String, size: Long?) {
            currentName = name
            currentFileBytes = 0L
            currentFileSize = size
            publish(force = true)
        }

        fun addBytes(chunk: Long) {
            currentFileBytes += chunk
            bytesTransferred += chunk
            maybePublish()
        }

        fun completeFile() {
            filesCompleted++
            currentFileBytes = 0L
            currentFileSize = null
            publish(force = true)
        }

        fun skip() {
            skippedFiles++
            publish(force = true)
        }

        fun recordFailure(name: String, reason: String) {
            failures += TransferFailure(name, reason)
            Logger.w(TAG, "transfer item failed: $name: $reason")
            publish(force = true)
        }

        fun failWith(error: TransferError, detail: String?): TransferSummary {
            publishError(error, detail)
            return summary(filesCompleted)
        }

        fun summary(completed: Int, cancelled: Boolean = false): TransferSummary =
            TransferSummary(
                completedFiles = completed,
                skippedFiles = skippedFiles,
                bytesTransferred = bytesTransferred,
                failures = failures.toList(),
                cancelled = cancelled
            )

        private fun maybePublish() {
            val now = System.currentTimeMillis()
            if (now - lastPublishAt < PROGRESS_THROTTLE_MS) return
            publish(force = false)
        }

        fun publish(force: Boolean) {
            val now = System.currentTimeMillis()
            if (!force && now - lastPublishAt < PROGRESS_THROTTLE_MS) return
            lastPublishAt = now
            if (activeId != id) return
            _state.value = snapshot(running = true)
        }

        fun snapshot(running: Boolean, summary: TransferSummary? = null): State = State(
            id = id,
            kind = kind,
            workspaceId = workspaceId,
            destinationLabel = destinationLabel,
            progress = TransferProgress(
                currentName = currentName,
                filesCompleted = filesCompleted,
                totalFiles = totalFiles,
                bytesTransferred = bytesTransferred,
                totalBytes = totalBytes,
                currentFileBytes = currentFileBytes,
                currentFileSize = currentFileSize,
                startedAtMillis = startedAt,
                updatedAtMillis = System.currentTimeMillis()
            ),
            running = running,
            summary = summary
        )
    }

    private companion object {
        const val TAG = "FileTransferEngine"

        /** 100 ms: fast enough to feel live, slow enough to keep recomposition cheap. */
        const val PROGRESS_THROTTLE_MS = 100L
    }
}
