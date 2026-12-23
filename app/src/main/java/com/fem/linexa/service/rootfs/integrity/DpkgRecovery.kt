package com.fem.linexa.service.rootfs.integrity

import com.fem.linexa.service.installer.DpkgLockSafety
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.time.Instant

/**
 * conservative DPKG recovery foundation.
 *
 * What this class will do automatically:
 *  - identify the workspace/generation;
 *  - probe every dpkg/apt lock through [DpkgLockSafety];
 *  - defer on `LIVE` and `UNKNOWN` without deleting anything;
 *  - record intent in the transaction journal;
 *  - preserve the package database as evidence;
 *  - run the read-only `dpkg --audit` inspection.
 *
 * What it will not do:
 *  - delete lock files;
 *  - run `dpkg --force-*`, broad removals, `apt-get -f install`, or replace
 *    repositories;
 *  - run any repair command unless the caller explicitly opts in and every
 *    precondition below is proven.
 *
 * The only repair command this phase can execute is `dpkg --configure -a`.
 * Every other case is reported as [DpkgRecoveryStatus.MANUAL_INTERVENTION_REQUIRED]
 * with the exact proposed command.
 */
class DpkgRecoveryCoordinator(
    private val store: RootfsIntegrityStore,
    private val journal: TransactionJournal,
    private val lockSafety: DpkgLockSafety,
    private val clock: () -> Long = System::currentTimeMillis,
    private val runner: DpkgCommandRunner? = null
) {

    data class Request(
        val workspaceId: String,
        val rootfs: File,
        val expectedGenerationId: String? = null,
        val operationId: String? = null,
        val allowRepair: Boolean = false,
        val repairCommand: List<String> = CONFIGURE_PENDING,
        val resumeInterrupted: Boolean = false
    )

    fun recover(request: Request): DpkgRecoveryResult {
        val startedAt = Instant.ofEpochMilli(clock()).toString()
        //  precondition 1/2: the caller-supplied rootfs must be THIS
        // workspace's canonical rootfs. Without this check the coordinator
        // would probe and read whatever tree the caller named while the
        // journal/generation record describes a different one.
        val expectedRootfs = canonicalPath(File(store.workspaceBase, "rootfs"))
        val requestedRootfs = canonicalPath(request.rootfs)
        if (expectedRootfs == null || requestedRootfs == null || expectedRootfs != requestedRootfs) {
            return result(
                status = DpkgRecoveryStatus.ROOTFS_MISMATCH,
                request = request,
                generationId = null,
                operationId = null,
                reason = "workspace rootfs is missing or does not match the requested rootfs; recovery is blocked",
                startedAt = startedAt
            )
        }
        val generationManager = RootfsGenerationManager(store, clock)
        val generation = generationManager.read(request.workspaceId)
        val generationRecord = (generation as? GenerationRead.Valid)?.record
        if (generationRecord == null) {
            val legacy = generation is GenerationRead.Missing
            return result(
                status = if (legacy) {
                    DpkgRecoveryStatus.DEFERRED_LEGACY
                } else {
                    DpkgRecoveryStatus.GENERATION_MISMATCH
                },
                request = request,
                generationId = null,
                operationId = null,
                reason = when (generation) {
                    is GenerationRead.Missing -> "workspace has no generation identity; legacy workspaces require explicit migration"
                    is GenerationRead.Corrupt -> "generation record is corrupt: ${generation.reason}"
                    is GenerationRead.Mismatch -> "generation record belongs to another workspace"
                    is GenerationRead.Valid -> "generation is not usable"
                },
                startedAt = startedAt
            )
        }
        if (request.expectedGenerationId != null &&
            request.expectedGenerationId != generationRecord.generationId
        ) {
            return result(
                status = DpkgRecoveryStatus.GENERATION_MISMATCH,
                request = request,
                generationId = generationRecord.generationId,
                operationId = null,
                reason = "request generation '${request.expectedGenerationId}' does not match active generation '${generationRecord.generationId}'",
                startedAt = startedAt
            )
        }
        if (generationRecord.status != GenerationStatus.ACTIVE &&
            generationRecord.status != GenerationStatus.LEGACY_UNVERIFIED
        ) {
            return result(
                status = DpkgRecoveryStatus.GENERATION_MISMATCH,
                request = request,
                generationId = generationRecord.generationId,
                operationId = null,
                reason = "generation is ${generationRecord.status}; recovery requires an active generation",
                startedAt = startedAt
            )
        }

        val manifestRead = store.readManifest()
        if (manifestRead is RootfsIntegrityStore.ManifestRead.Missing) {
            return result(
                status = DpkgRecoveryStatus.DEFERRED_MANIFEST_MISSING,
                request = request,
                generationId = generationRecord.generationId,
                operationId = null,
                reason = "generation exists but the manifest is missing; recovery requires a verified generation",
                startedAt = startedAt
            )
        }
        if (manifestRead !is RootfsIntegrityStore.ManifestRead.Valid ||
            manifestRead.manifest.generationId != generationRecord.generationId ||
            generationRecord.manifestSha256 != manifestRead.sha256
        ) {
            return result(
                status = DpkgRecoveryStatus.GENERATION_MISMATCH,
                request = request,
                generationId = generationRecord.generationId,
                operationId = null,
                reason = "manifest and generation identity do not bind",
                startedAt = startedAt
            )
        }

        // Mark abandoned operations INTERRUPTED before the concurrency check:
        // a RUNNING entry whose writer is gone must not look like a live
        // concurrent recovery.
        journal.recoverInterrupted(request.workspaceId)

        //  precondition 4: a live PACKAGE_OPERATION owns this rootfs.
        // The native lock probe alone is not enough: the operation may be in
        // its own journal/queue window (or about to start) without holding a
        // dpkg lock yet. An INTERRUPTED/RECOVERY_PENDING entry is a recovery
        // trigger, not a blocker; anything else non-terminal is live.
        val packageOperations = journal.activeOperations(
            request.workspaceId,
            generationRecord.generationId,
            JournalOperationType.PACKAGE_OPERATION
        )
        val foreignRootfs = packageOperations.firstOrNull { entry ->
            val fact = entry.facts.firstOrNull { it.key == "rootfs" }?.value
            fact != null && fact != requestedRootfs
        }
        if (foreignRootfs != null) {
            return result(
                status = DpkgRecoveryStatus.ROOTFS_MISMATCH,
                request = request,
                generationId = generationRecord.generationId,
                operationId = foreignRootfs.operationId,
                reason = "package operation '${foreignRootfs.operationId}' records a different rootfs identity",
                startedAt = startedAt,
                journalState = foreignRootfs.state
            )
        }
        val livePackageOperation = packageOperations.firstOrNull {
            it.state !in RESUMABLE_STATES
        }
        if (livePackageOperation != null) {
            return result(
                status = DpkgRecoveryStatus.PACKAGE_OPERATION_ACTIVE,
                request = request,
                generationId = generationRecord.generationId,
                operationId = livePackageOperation.operationId,
                reason = "a package operation for this rootfs is ${livePackageOperation.state}",
                startedAt = startedAt,
                journalState = livePackageOperation.state
            )
        }

        val existing = request.operationId?.let { journal.read(it) }
        if (existing is TransactionJournal.ReadResult.Valid) {
            val entry = existing.entry
            if (entry.workspaceId != request.workspaceId ||
                (entry.generationId != null && entry.generationId != generationRecord.generationId)
            ) {
                return result(
                    status = DpkgRecoveryStatus.GENERATION_MISMATCH,
                    request = request,
                    generationId = generationRecord.generationId,
                    operationId = entry.operationId,
                    reason = "journal operation '${entry.operationId}' belongs to another workspace or generation",
                    startedAt = startedAt,
                    journalState = entry.state
                )
            }
            if (JournalTransitions.isTerminal(entry.state)) {
                return result(
                    status = DpkgRecoveryStatus.DUPLICATE_TERMINAL,
                    request = request,
                    generationId = generationRecord.generationId,
                    operationId = entry.operationId,
                    reason = "operation '${entry.operationId}' already finished in state ${entry.state}",
                    startedAt = startedAt,
                    journalState = entry.state
                )
            }
            if (entry.state in RESUMABLE_STATES) {
                if (!request.resumeInterrupted) {
                    return result(
                        status = DpkgRecoveryStatus.INTERRUPTED_PREVIOUS,
                        request = request,
                        generationId = generationRecord.generationId,
                        operationId = entry.operationId,
                        reason = "a previous recovery is ${entry.state}; explicit resume is required",
                        startedAt = startedAt,
                        journalState = entry.state
                    )
                }
            } else {
                return result(
                    status = DpkgRecoveryStatus.CONCURRENT_RECOVERY,
                    request = request,
                    generationId = generationRecord.generationId,
                    operationId = entry.operationId,
                    reason = "operation '${entry.operationId}' is still ${entry.state}",
                    startedAt = startedAt,
                    journalState = entry.state
                )
            }
        }
        if (existing is TransactionJournal.ReadResult.Corrupt) {
            return result(
                status = DpkgRecoveryStatus.UNAVAILABLE,
                request = request,
                generationId = generationRecord.generationId,
                operationId = request.operationId,
                reason = "recovery journal is corrupt: ${existing.reason}",
                startedAt = startedAt
            )
        }

        val active = journal.activeOperations(
            request.workspaceId,
            generationRecord.generationId,
            JournalOperationType.DPKG_RECOVERY
        ).filter {
            it.operationId != request.operationId && it.state !in RESUMABLE_STATES
        }
        if (active.isNotEmpty()) {
            return result(
                status = DpkgRecoveryStatus.CONCURRENT_RECOVERY,
                request = request,
                generationId = generationRecord.generationId,
                operationId = active.first().operationId,
                reason = "another recovery operation is ${active.first().state}",
                startedAt = startedAt,
                journalState = active.first().state
            )
        }

        val recoveryLock = store.recoveryLock(generationRecord.generationId)
            ?: return result(
                status = DpkgRecoveryStatus.UNAVAILABLE,
                request = request,
                generationId = generationRecord.generationId,
                operationId = null,
                reason = "recovery lock path is not safe",
                startedAt = startedAt
            )
        if (!recoveryLock.tryAcquire()) {
            recoveryLock.close()
            return result(
                status = DpkgRecoveryStatus.CONCURRENT_RECOVERY,
                request = request,
                generationId = generationRecord.generationId,
                operationId = null,
                reason = "another process holds the generation recovery lock",
                startedAt = startedAt
            )
        }

        try {
            val interrupted = journal.activeOperations(
                request.workspaceId,
                generationRecord.generationId,
                JournalOperationType.DPKG_RECOVERY
            ).firstOrNull { it.state in RESUMABLE_STATES }
            if (interrupted != null && !request.resumeInterrupted) {
                return result(
                    status = DpkgRecoveryStatus.INTERRUPTED_PREVIOUS,
                    request = request,
                    generationId = generationRecord.generationId,
                    operationId = interrupted.operationId,
                    reason = "a previous recovery is ${interrupted.state}; explicit resume is required",
                    startedAt = startedAt,
                    journalState = interrupted.state
                )
            }

            val operationId = request.operationId
                ?: interrupted?.operationId
                ?: ("rec-" + secureRandomHex())
            val entry = when {
                existing is TransactionJournal.ReadResult.Valid -> existing.entry
                interrupted != null && request.operationId == null -> interrupted
                else -> {
                    val created = journal.create(
                        JournalEntry(
                            operationId = operationId,
                            workspaceId = request.workspaceId,
                            generationId = generationRecord.generationId,
                            operationType = JournalOperationType.DPKG_RECOVERY,
                            state = JournalState.PLANNED,
                            startedAt = startedAt,
                            updatedAt = startedAt,
                            recoveryEligible = true,
                            facts = listOf(
                                JournalFact("allowRepair", request.allowRepair.toString()),
                                JournalFact("repairCommand", request.repairCommand.joinToString(" "))
                            )
                        )
                    )
                    when (created) {
                        is TransactionJournal.CreateResult.Created -> created.entry
                        is TransactionJournal.CreateResult.Duplicate -> created.entry
                        is TransactionJournal.CreateResult.Conflict -> return result(
                            DpkgRecoveryStatus.CONCURRENT_RECOVERY,
                            request,
                            generationRecord.generationId,
                            operationId,
                            created.reason,
                            startedAt
                        )
                        is TransactionJournal.CreateResult.Failure -> return result(
                            DpkgRecoveryStatus.UNAVAILABLE,
                            request,
                            generationRecord.generationId,
                            operationId,
                            created.reason,
                            startedAt
                        )
                    }
                }
            }

            val lockReport = lockSafety.probe(request.rootfs, LOCK_PATHS)
            val lockSummary = lockReport.probes.joinToString(", ") { "${it.relativePath}=${it.state}" }
            if (lockReport.hasLiveHolder) {
                val deferredState = finishDeferred(
                    entry,
                    DpkgRecoveryStatus.DEFERRED_LOCK_LIVE,
                    "a live package-manager process or fcntl holder owns a lock: $lockSummary"
                )
                return result(
                    status = DpkgRecoveryStatus.DEFERRED_LOCK_LIVE,
                    request = request,
                    generationId = generationRecord.generationId,
                    operationId = entry.operationId,
                    reason = "a live package-manager process or fcntl holder owns a lock: $lockSummary",
                    startedAt = startedAt,
                    journalState = deferredState,
                    lockSummary = lockSummary
                )
            }
            if (lockReport.hasUnknown) {
                val deferredState = finishDeferred(
                    entry,
                    DpkgRecoveryStatus.DEFERRED_LOCK_UNKNOWN,
                    "lock ownership could not be proven; preserving every lock: $lockSummary"
                )
                return result(
                    status = DpkgRecoveryStatus.DEFERRED_LOCK_UNKNOWN,
                    request = request,
                    generationId = generationRecord.generationId,
                    operationId = entry.operationId,
                    reason = "lock ownership could not be proven; preserving every lock: $lockSummary",
                    startedAt = startedAt,
                    journalState = deferredState,
                    lockSummary = lockSummary
                )
            }

            val running = transition(
                entry,
                if (entry.state in RESUMABLE_STATES) {
                    JournalState.RECOVERING
                } else {
                    JournalState.RUNNING
                },
                facts = listOf(JournalFact("lockSummary", lockSummary))
            ) ?: return result(
                DpkgRecoveryStatus.UNAVAILABLE,
                request,
                generationRecord.generationId,
                entry.operationId,
                "journal could not enter RUNNING",
                startedAt
            )

            val evidence = preserveEvidence(running.operationId, request.rootfs)
            val evidenceFacts = evidence.map { JournalFact("evidence.${it.first}", it.second) }
            val afterEvidence = journal.updateFacts(
                running.operationId,
                running.revision,
                evidenceFacts
            )
            val current = (afterEvidence as? TransactionJournal.TransitionResult.Success)?.entry ?: running

            val runner = this.runner
            if (runner == null) {
                val manual = transition(
                    current,
                    JournalState.MANUAL_INTERVENTION_REQUIRED,
                    failure = JournalFailure(
                        "INSPECTION_UNAVAILABLE",
                        "no guest command runner is wired; dpkg --audit cannot run"
                    ),
                    facts = listOf(JournalFact("proposed", "dpkg --audit")),
                    recoveryEligible = false
                ) ?: current
                return result(
                    DpkgRecoveryStatus.UNAVAILABLE,
                    request,
                    generationRecord.generationId,
                    entry.operationId,
                    "no guest command runner is wired; dpkg --audit cannot run",
                    startedAt,
                    journalState = manual.state,
                    evidenceDir = store.recoveryEvidenceDir(entry.operationId)?.absolutePath
                )
            }

            val audit = runCommand(runner, request, AUDIT)
            writeEvidence(entry.operationId, "dpkg-audit.txt", audit.output)
            val afterAudit = recordCommand(current, "dpkg-audit", audit)
            val hostInspection = DpkgDatabaseInspector.inspect(request.rootfs)
            val auditIssues = audit.output.lineSequence()
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .toList()
            val findings = buildList {
                if (audit.timedOut) {
                    add("dpkg --audit timed out after ${COMMAND_TIMEOUT_SECONDS}s; the database state is unknown")
                }
                addAll(auditIssues.map { "dpkg --audit: $it" })
                addAll(hostInspection.findings)
            }
            // a timed-out audit is not a clean audit. It produced no
            // proof, and "unknown" must never be treated as healthy — the same
            // rule the lock probe already follows.
            val badAudit = audit.timedOut || audit.exitCode != 0 || auditIssues.isNotEmpty()
            if (!badAudit && hostInspection.healthy) {
                val done = transition(
                    afterAudit,
                    JournalState.COMPLETED
                ) ?: afterAudit
                return result(
                    DpkgRecoveryStatus.HEALTHY,
                    request,
                    generationRecord.generationId,
                    entry.operationId,
                    "dpkg audit is clean",
                    startedAt,
                    commands = listOf(audit),
                    auditOutput = audit.output,
                    findings = findings,
                    journalState = done.state,
                    evidenceDir = store.recoveryEvidenceDir(entry.operationId)?.absolutePath,
                    lockSummary = lockSummary
                )
            }

            val proposed = DpkgDatabaseInspector.proposedCommands(hostInspection)
            if (!request.allowRepair) {
                val manual = transition(
                    afterAudit,
                    JournalState.MANUAL_INTERVENTION_REQUIRED,
                    failure = JournalFailure(
                        "REPAIR_REQUIRES_CONSENT",
                        "package database needs attention; automatic repair is disabled"
                    ),
                    facts = listOf(JournalFact("proposed", proposed.joinToString(" ; "))),
                    recoveryEligible = false
                ) ?: afterAudit
                return result(
                    DpkgRecoveryStatus.MANUAL_INTERVENTION_REQUIRED,
                    request,
                    generationRecord.generationId,
                    entry.operationId,
                    "package database needs attention; automatic repair is disabled",
                    startedAt,
                    commands = listOf(audit),
                    auditOutput = audit.output,
                    findings = findings,
                    proposedCommands = proposed,
                    journalState = manual.state,
                    evidenceDir = store.recoveryEvidenceDir(entry.operationId)?.absolutePath,
                    lockSummary = lockSummary
                )
            }

            val repairPrecondition = when {
                // Never repair on the back of an audit that produced no proof:
                // a timeout or a non-zero exit means the database state is
                // still unknown, even when the host inspection looks clean.
                audit.timedOut ->
                    "dpkg --audit timed out; repair requires a completed audit"
                audit.exitCode != 0 ->
                    "dpkg --audit exited ${audit.exitCode}; repair requires a completed audit"
                else -> DpkgDatabaseInspector.repairPrecondition(
                    hostInspection,
                    request.repairCommand,
                    CONFIGURE_PENDING
                )
            }
            if (repairPrecondition != null) {
                val manual = transition(
                    afterAudit,
                    JournalState.MANUAL_INTERVENTION_REQUIRED,
                    failure = JournalFailure("REPAIR_PRECONDITION_FAILED", repairPrecondition),
                    facts = listOf(JournalFact("proposed", proposed.joinToString(" ; "))),
                    recoveryEligible = false
                ) ?: afterAudit
                return result(
                    DpkgRecoveryStatus.MANUAL_INTERVENTION_REQUIRED,
                    request,
                    generationRecord.generationId,
                    entry.operationId,
                    repairPrecondition,
                    startedAt,
                    commands = listOf(audit),
                    auditOutput = audit.output,
                    findings = findings,
                    proposedCommands = proposed,
                    journalState = manual.state,
                    evidenceDir = store.recoveryEvidenceDir(entry.operationId)?.absolutePath,
                    lockSummary = lockSummary
                )
            }

            // Re-probe immediately before the only permitted repair. The
            // initial probe may be minutes old by now (audit + evidence
            // copies); a live holder that appeared since then must win.
            val repairLockReport = lockSafety.probe(request.rootfs, LOCK_PATHS)
            val repairLockSummary = repairLockReport.probes.joinToString(", ") {
                "${it.relativePath}=${it.state}"
            }
            if (repairLockReport.hasLiveHolder || repairLockReport.hasUnknown) {
                val status = if (repairLockReport.hasLiveHolder) {
                    DpkgRecoveryStatus.DEFERRED_LOCK_LIVE
                } else {
                    DpkgRecoveryStatus.DEFERRED_LOCK_UNKNOWN
                }
                val reason = "lock state changed before repair; no command was run: " +
                    repairLockSummary
                val manual = transition(
                    afterAudit,
                    JournalState.MANUAL_INTERVENTION_REQUIRED,
                    failure = JournalFailure(status.name, reason),
                    facts = listOf(
                        JournalFact("repairLockSummary", repairLockSummary),
                        JournalFact("proposed", proposed.joinToString(" ; "))
                    ),
                    recoveryEligible = false
                ) ?: afterAudit
                return result(
                    status,
                    request,
                    generationRecord.generationId,
                    entry.operationId,
                    reason,
                    startedAt,
                    commands = listOf(audit),
                    auditOutput = audit.output,
                    findings = findings,
                    proposedCommands = proposed,
                    journalState = manual.state,
                    evidenceDir = store.recoveryEvidenceDir(entry.operationId)?.absolutePath,
                    lockSummary = repairLockSummary
                )
            }

            val repairing = transition(
                afterAudit,
                JournalState.RECOVERING,
                facts = listOf(
                    JournalFact("repair", request.repairCommand.joinToString(" ")),
                    JournalFact("repairLockSummary", repairLockSummary)
                )
            ) ?: afterAudit
            val repair = runCommand(runner, request, request.repairCommand)
            writeEvidence(entry.operationId, "repair-command.txt", repair.output)
            val afterRepair = recordCommand(repairing, "dpkg-repair", repair)
            val reaudit = runCommand(runner, request, AUDIT)
            writeEvidence(entry.operationId, "dpkg-audit-after-repair.txt", reaudit.output)
            val afterReaudit = recordCommand(afterRepair, "dpkg-audit-after-repair", reaudit)
            val repaired = repair.exitCode == 0 &&
                reaudit.exitCode == 0 &&
                reaudit.output.isBlank()
            if (repaired) {
                val done = transition(
                    afterReaudit,
                    JournalState.RECOVERED
                ) ?: afterReaudit
                return result(
                    DpkgRecoveryStatus.RECOVERED,
                    request,
                    generationRecord.generationId,
                    entry.operationId,
                    "dpkg --configure -a completed and the follow-up audit is clean",
                    startedAt,
                    commands = listOf(audit, repair, reaudit),
                    auditOutput = audit.output,
                    findings = findings,
                    journalState = done.state,
                    evidenceDir = store.recoveryEvidenceDir(entry.operationId)?.absolutePath,
                    lockSummary = lockSummary
                )
            }
            val failed = transition(
                afterReaudit,
                JournalState.FAILED,
                failure = JournalFailure(
                    "REPAIR_FAILED",
                    "repair or follow-up audit did not complete cleanly",
                    "repairExit=${repair.exitCode} auditExit=${reaudit.exitCode}"
                ),
                recoveryEligible = false
            ) ?: afterReaudit
            return result(
                DpkgRecoveryStatus.FAILED,
                request,
                generationRecord.generationId,
                entry.operationId,
                "repair did not complete cleanly; manual intervention required",
                startedAt,
                commands = listOf(audit, repair, reaudit),
                auditOutput = audit.output,
                findings = findings,
                proposedCommands = proposed,
                journalState = failed.state,
                evidenceDir = store.recoveryEvidenceDir(entry.operationId)?.absolutePath,
                lockSummary = lockSummary
            )
        } finally {
            recoveryLock.close()
        }
    }

    private fun finishDeferred(
        entry: JournalEntry,
        status: DpkgRecoveryStatus,
        reason: String
    ): JournalState {
        val failure = JournalFailure(status.name, reason)
        val facts = listOf(JournalFact("deferred", reason))
        val deferred = journal.transition(
            entry.operationId,
            entry.revision,
            JournalState.DEFERRED,
            failure = failure,
            facts = facts,
            recoveryEligible = true
        )
        if (deferred is TransactionJournal.TransitionResult.Success) {
            val aborted = journal.transition(
                deferred.entry.operationId,
                deferred.entry.revision,
                JournalState.ABORTED,
                failure = failure,
                recoveryEligible = true
            )
            return (aborted as? TransactionJournal.TransitionResult.Success)?.entry?.state
                ?: deferred.entry.state
        }
        // An INTERRUPTED entry cannot move to DEFERRED; aborting directly is
        // the correct terminal record for a deferred recovery attempt.
        val aborted = journal.transition(
            entry.operationId,
            entry.revision,
            JournalState.ABORTED,
            failure = failure,
            facts = facts,
            recoveryEligible = true
        )
        return (aborted as? TransactionJournal.TransitionResult.Success)?.entry?.state
            ?: entry.state
    }

    private fun transition(
        entry: JournalEntry,
        to: JournalState,
        failure: JournalFailure? = null,
        facts: List<JournalFact> = emptyList(),
        recoveryEligible: Boolean? = null
    ): JournalEntry? {
        val result = journal.transition(
            entry.operationId,
            entry.revision,
            to,
            failure = failure,
            facts = facts,
            recoveryEligible = recoveryEligible
        )
        return (result as? TransactionJournal.TransitionResult.Success)?.entry
    }

    /**
     * Records every command's argv, exit status, timeout flag, and output
     * digest in the journal. The output itself is kept in the recovery
     * evidence directory; the journal stays small.
     */
    private fun recordCommand(
        entry: JournalEntry,
        label: String,
        command: DpkgCommandRecord
    ): JournalEntry {
        val facts = listOf(
            JournalFact("$label.argv", command.command.joinToString(" ")),
            JournalFact("$label.exit", command.exitCode?.toString() ?: "unavailable"),
            JournalFact("$label.timedOut", command.timedOut.toString()),
            JournalFact(
                "$label.outputSha256",
                RootfsManifestCodec.sha256(command.output.toByteArray(Charsets.UTF_8))
            ),
            JournalFact("$label.startedAt", command.startedAt),
            JournalFact("$label.finishedAt", command.finishedAt)
        )
        val updated = journal.updateFacts(entry.operationId, entry.revision, facts)
        return (updated as? TransactionJournal.TransitionResult.Success)?.entry ?: entry
    }

    private fun runCommand(
        runner: DpkgCommandRunner,
        request: Request,
        command: List<String>
    ): DpkgCommandRecord {
        val start = Instant.ofEpochMilli(clock()).toString()
        return try {
            runner.run(request.workspaceId, request.rootfs, command, COMMAND_TIMEOUT_SECONDS)
        } catch (e: Exception) {
            DpkgCommandRecord(
                command = command,
                exitCode = null,
                output = "command failed to start: ${e.message}",
                startedAt = start,
                finishedAt = Instant.ofEpochMilli(clock()).toString(),
                timedOut = false
            )
        }
    }

    private fun canonicalPath(file: File): String? =
        runCatching { file.toPath().toRealPath().toString() }.getOrNull()

    private fun preserveEvidence(operationId: String, rootfs: File): List<Pair<String, String>> {
        val dir = store.recoveryEvidenceDir(operationId) ?: return emptyList()
        val facts = mutableListOf<Pair<String, String>>()
        copyEvidence(
            RootfsFileObserver.resolveHostPath(rootfs, "var/lib/dpkg/status"),
            File(dir, "status.before"),
            facts,
            "status"
        )
        val updates = RootfsFileObserver.resolveHostPath(rootfs, "var/lib/dpkg/updates")
        val updateNames = if (updates != null &&
            !Files.isSymbolicLink(updates) &&
            Files.isDirectory(updates, LinkOption.NOFOLLOW_LINKS)
        ) {
            updates.toFile().listFiles().orEmpty().map { it.name }.sorted()
        } else {
            emptyList()
        }
        store.atomicWrite(
            File(dir, "updates-index.txt"),
            (updateNames.joinToString("\n") + if (updateNames.isEmpty()) "" else "\n")
                .toByteArray(Charsets.UTF_8)
        )
        facts += "updatesCount" to updateNames.size.toString()
        val info = RootfsFileObserver.resolveHostPath(rootfs, DpkgOwnershipIndex.INFO_PATH)
        val infoNames = if (info != null &&
            !Files.isSymbolicLink(info) &&
            Files.isDirectory(info, LinkOption.NOFOLLOW_LINKS)
        ) {
            info.toFile().listFiles().orEmpty()
                .filter { it.isFile }
                .map { "${it.name}\t${it.length()}" }
                .sorted()
        } else {
            emptyList()
        }
        store.atomicWrite(
            File(dir, "info-index.txt"),
            (infoNames.joinToString("\n") + if (infoNames.isEmpty()) "" else "\n")
                .toByteArray(Charsets.UTF_8)
        )
        facts += "infoFiles" to infoNames.size.toString()
        return facts
    }

    private fun copyEvidence(
        source: java.nio.file.Path?,
        target: File,
        facts: MutableList<Pair<String, String>>,
        label: String
    ) {
        if (source == null || !Files.isRegularFile(source, LinkOption.NOFOLLOW_LINKS)) {
            facts += "$label.present" to "false"
            return
        }
        val bytes = runCatching { Files.readAllBytes(source) }.getOrNull()
        if (bytes == null) {
            facts += "$label.present" to "false"
            return
        }
        val error = store.atomicWrite(target, bytes)
        facts += "$label.present" to "true"
        facts += "$label.sha256" to RootfsManifestCodec.sha256(bytes)
        if (error != null) facts += "$label.copyError" to error
    }

    private fun writeEvidence(operationId: String, name: String, text: String) {
        val dir = store.recoveryEvidenceDir(operationId) ?: return
        store.atomicWrite(
            File(dir, name),
            text.take(MAX_EVIDENCE_CHARS).toByteArray(Charsets.UTF_8)
        )
    }

    private fun result(
        status: DpkgRecoveryStatus,
        request: Request,
        generationId: String?,
        operationId: String?,
        reason: String,
        startedAt: String,
        commands: List<DpkgCommandRecord> = emptyList(),
        auditOutput: String = "",
        findings: List<String> = emptyList(),
        proposedCommands: List<String> = emptyList(),
        journalState: JournalState? = null,
        evidenceDir: String? = null,
        lockSummary: String? = null
    ) = DpkgRecoveryResult(
        status = status,
        workspaceId = request.workspaceId,
        generationId = generationId,
        operationId = operationId,
        reason = reason,
        startedAt = startedAt,
        finishedAt = Instant.ofEpochMilli(clock()).toString(),
        commands = commands,
        auditOutput = auditOutput,
        findings = findings,
        proposedCommands = proposedCommands,
        journalState = journalState,
        evidenceDir = evidenceDir,
        lockSummary = lockSummary,
        recoveryPerformed = commands.any { it.command == request.repairCommand }
    )

    companion object {
        val AUDIT = listOf("dpkg", "--audit")
        val CONFIGURE_PENDING = listOf("dpkg", "--configure", "-a")
        val LOCK_PATHS = listOf(
            "var/lib/dpkg/lock",
            "var/lib/dpkg/lock-frontend",
            "var/lib/apt/lists/lock",
            "var/cache/apt/archives/lock"
        )
        /** States a new attempt may resume with explicit consent. */
        val RESUMABLE_STATES = setOf(
            JournalState.INTERRUPTED,
            JournalState.RECOVERY_PENDING
        )
        const val COMMAND_TIMEOUT_SECONDS = 120L
        const val MAX_EVIDENCE_CHARS = 256 * 1024
    }
}

fun interface DpkgCommandRunner {
    fun run(
        workspaceId: String,
        rootfs: File,
        command: List<String>,
        timeoutSeconds: Long
    ): DpkgCommandRecord
}

data class DpkgCommandRecord(
    val command: List<String>,
    val exitCode: Int?,
    val output: String,
    val startedAt: String,
    val finishedAt: String,
    val timedOut: Boolean
)

enum class DpkgRecoveryStatus {
    HEALTHY,
    DEFERRED_LOCK_LIVE,
    DEFERRED_LOCK_UNKNOWN,
    DEFERRED_LEGACY,
    DEFERRED_MANIFEST_MISSING,
    GENERATION_MISMATCH,
    /** the requested rootfs is not this workspace's canonical tree. */
    ROOTFS_MISMATCH,
    /** a live package operation owns this rootfs. */
    PACKAGE_OPERATION_ACTIVE,
    CONCURRENT_RECOVERY,
    INTERRUPTED_PREVIOUS,
    DUPLICATE_TERMINAL,
    PACKAGE_DATABASE_CORRUPT,
    MANUAL_INTERVENTION_REQUIRED,
    RECOVERED,
    FAILED,
    UNAVAILABLE
}

data class DpkgRecoveryResult(
    val status: DpkgRecoveryStatus,
    val workspaceId: String,
    val generationId: String?,
    val operationId: String?,
    val reason: String,
    val startedAt: String,
    val finishedAt: String,
    val commands: List<DpkgCommandRecord>,
    val auditOutput: String,
    val findings: List<String>,
    val proposedCommands: List<String>,
    val journalState: JournalState?,
    val evidenceDir: String?,
    val lockSummary: String?,
    val recoveryPerformed: Boolean
)
