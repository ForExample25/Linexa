package com.fem.linexa.service.rootfs.integrity

import com.fem.linexa.core.logging.Logger
import com.fem.linexa.domain.packagemanager.PackageOperationClassifier
import com.fem.linexa.domain.packagemanager.PackageOperationOutcome
import java.io.Closeable
import java.io.File
import java.time.Instant
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/**
 * the durable record of a Linexa-initiated package operation.
 *
 * The journal is deliberately **not** a repair engine. It records intent and
 * outcome so the next start can tell "this operation was abandoned" from
 * "this operation is still owned by a live writer". Repair remains the
 * existing idle-gated `dpkg --configure -a` preflight, which consults native
 * locks and live guest activity.
 *
 * The writer returned by [begin] holds the journal's per-operation lock for
 * the operation's whole lifetime. That is what makes
 * [TransactionJournal.recoverInterrupted] safe: a live operation's entry
 * cannot be marked INTERRUPTED because the recovery path cannot acquire the
 * lock. If the process dies, the OS releases the lock and the next
 * reconciliation marks the entry.
 *
 * Journal failure never blocks the package operation. A rootfs whose
 * `.linexa` layout cannot be written still runs the user's command; it simply
 * has no durable record, and that fact is logged.
 */
@Singleton
class PackageOperationJournal @Inject constructor() {

    /** One live package-operation journal record. */
    class Handle internal constructor(
        val operationId: String,
        private val writer: TransactionJournal.JournalWriter
    ) : Closeable {

        @Volatile
        private var finished = false

        /**
         * Records the terminal outcome exactly once. A duplicate finish is
         * ignored, so a late success cannot overwrite a cancellation.
         */
        fun finish(
            outcome: PackageOperationOutcome,
            exitCode: Int,
            detail: String? = null
        ): JournalState? {
            if (finished) return null
            finished = true
            val (state, failure) = when (outcome) {
                PackageOperationOutcome.COMPLETED ->
                    JournalState.COMPLETED to null
                PackageOperationOutcome.FAILED ->
                    JournalState.FAILED to JournalFailure(
                        code = "PACKAGE_MANAGER_EXIT",
                        message = "package manager exited with code $exitCode",
                        detail = detail
                    )
                PackageOperationOutcome.CANCELLED ->
                    JournalState.ABORTED to JournalFailure(
                        code = "CANCELLED_BY_USER",
                        message = "package operation was cancelled",
                        detail = detail
                    )
                PackageOperationOutcome.TIMED_OUT ->
                    JournalState.ABORTED to JournalFailure(
                        code = "TIMEOUT",
                        message = "package operation exceeded its timeout",
                        detail = detail
                    )
                PackageOperationOutcome.INTERRUPTED ->
                    JournalState.INTERRUPTED to JournalFailure(
                        code = "PROCESS_TERMINATED",
                        message = "package operation was interrupted",
                        detail = detail
                    )
            }
            val result = writer.transition(state, failure = failure)
            if (result !is TransactionJournal.TransitionResult.Success) {
                Logger.w(TAG, "package journal $operationId could not record $state: $result")
            }
            close()
            return (result as? TransactionJournal.TransitionResult.Success)?.entry?.state
        }

        override fun close() {
            writer.close()
        }
    }

    /**
     * Opens a RUNNING journal entry and its writer lock. Returns `null` when
     * the journal cannot be opened; the caller must continue without it.
     */
    fun begin(
        workspaceBase: File,
        workspaceId: String,
        rootfsKey: String,
        uiOperationId: String,
        command: String
    ): Handle? {
        val store = RootfsIntegrityStore(workspaceBase)
        store.ensureLayout()?.let { reason ->
            Logger.w(TAG, "package journal unavailable for $workspaceId: $reason")
            return null
        }
        val operationId = "pkg-${UUID.randomUUID()}"
        val now = Instant.now().toString()
        // record the rootfs generation the operation started against.
        // A later generation replacement leaves this entry pointing at the
        // generation it actually mutated; recovery still only marks it
        // INTERRUPTED and never replays it against a different tree.
        val generationId = (store.readGeneration() as? GenerationRead.Valid)
            ?.record
            ?.generationId
        val entry = JournalEntry(
            operationId = operationId,
            workspaceId = workspaceId,
            generationId = generationId,
            operationType = JournalOperationType.PACKAGE_OPERATION,
            state = JournalState.RUNNING,
            startedAt = now,
            updatedAt = now,
            facts = listOf(
                JournalFact("rootfs", rootfsKey),
                JournalFact("ui_operation_id", uiOperationId),
                JournalFact("package_manager", packageManagerOf(command)),
                JournalFact("command", command.take(MAX_COMMAND_CHARS))
            )
        )
        return when (val opened = TransactionJournal(store).openWriter(entry)) {
            is TransactionJournal.WriterResult.Opened ->
                Handle(operationId, opened.writer)
            is TransactionJournal.WriterResult.Failure -> {
                Logger.w(TAG, "package journal could not open for $workspaceId: ${opened.reason}")
                null
            }
        }
    }

    /**
     * Marks abandoned package operations INTERRUPTED. This only reads and
     * transitions journal entries; it never runs a guest command and never
     * deletes a native lock.
     */
    fun reconcile(workspaceBase: File, workspaceId: String): List<JournalEntry> {
        val store = RootfsIntegrityStore(workspaceBase)
        if (!store.journalDir.isDirectory) return emptyList()
        val recovered = TransactionJournal(store)
            .recoverInterrupted(workspaceId, JournalOperationType.PACKAGE_OPERATION)
        if (recovered.isNotEmpty()) {
            Logger.w(
                TAG,
                "package journal: marked ${recovered.size} abandoned operation(s) INTERRUPTED for $workspaceId"
            )
        }
        return recovered
    }

    private fun packageManagerOf(command: String): String {
        val token = command.split(WHITESPACE)
            .firstOrNull { it.substringAfterLast('/') in PackageOperationClassifier.PACKAGE_MANAGER_COMMANDS }
        return token?.substringAfterLast('/') ?: "unknown"
    }

    companion object {
        private const val TAG = "PkgJournal"
        private const val MAX_COMMAND_CHARS = 2_048
        private val WHITESPACE = Regex("\\s+")
    }
}
