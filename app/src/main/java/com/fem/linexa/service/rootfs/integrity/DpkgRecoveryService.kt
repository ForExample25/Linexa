package com.fem.linexa.service.rootfs.integrity

import com.fem.linexa.core.logging.Logger
import com.fem.linexa.domain.packagemanager.PackageOperationCoordinator
import com.fem.linexa.domain.packagemanager.RootfsOperationIdentity
import com.fem.linexa.domain.packagemanager.RootfsPackageLock
import com.fem.linexa.service.installer.DpkgLockSafety
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext

/**
 * the lifecycle adapter that connects the existing
 * [DpkgRecoveryCoordinator] to the real application.
 *
 * It adds exactly the things the coordinator intentionally does not own:
 *
 *  1. workspace + canonical rootfs resolution from the app's path authority;
 *  2. the canonical `package.lock` for the whole recovery operation;
 *  3. the active `PACKAGE_OPERATION` / in-process queue gate;
 *  4. a host-only inspection that runs no guest command;
 *  5. a UI projection ([DpkgRecoveryPhase]) with explicit check/repair actions.
 *
 * It does **not** create a second recovery engine, journal, or lock. All
 * decisions after the preconditions are delegated to
 * [DpkgRecoveryCoordinator], and every repair still requires
 * `allowRepair = true` plus the coordinator's audit/precondition checks.
 *
 * ## Lock order
 *
 * `package.lock` (this class) → recovery/generation lock (coordinator) →
 * per-operation journal lock (coordinator). Never the reverse.
 */
@Singleton
class DpkgRecoveryService @Inject constructor(
    private val paths: DpkgRecoveryWorkspacePaths,
    private val commands: DpkgRecoveryCommandPort,
    private val lockSafety: DpkgLockSafety,
    private val packageJournal: PackageOperationJournal,
    private val packageQueue: PackageOperationCoordinator
) {

    private val workspaceLocks = ConcurrentHashMap<String, Mutex>()

    /**
     * Host-only inspection. It may reconcile journal records (which is pure
     * record-keeping) but never runs a guest command and never deletes a
     * native lock.
     */
    suspend fun inspect(workspaceId: String): DpkgRecoverySnapshot =
        withContext(Dispatchers.IO) { inspectInternal(workspaceId).snapshot }

    /**
     * Runs the coordinator's read-only audit when [allowRepair] is false, and
     * the audit plus the single permitted `dpkg --configure -a` when true.
     * Repair always also requires the coordinator's own preconditions and a
     * clean second lock probe.
     */
    suspend fun recover(workspaceId: String, allowRepair: Boolean): DpkgRecoverySnapshot =
        withContext(Dispatchers.IO) {
            val mutex = workspaceLocks.computeIfAbsent(workspaceId) { Mutex() }
            if (!mutex.tryLock()) {
                return@withContext DpkgRecoverySnapshot(
                    phase = DpkgRecoveryPhase.RUNNING,
                    reason = "a recovery check is already running for this workspace",
                    canCheck = false,
                    canRepair = false
                )
            }
            try {
                val prepared = inspectInternal(workspaceId)
                val snapshot = prepared.snapshot
                if (snapshot.phase in NON_ACTIONABLE_PHASES) return@withContext snapshot
                val context = prepared.context
                    ?: return@withContext snapshot.copy(
                        phase = DpkgRecoveryPhase.BLOCKED_IDENTITY,
                        reason = "recovery context could not be resolved",
                        canCheck = false,
                        canRepair = false
                    )

                val lockFile = RootfsOperationIdentity.packageLockFile(context.canonicalRootfs)
                    ?: return@withContext snapshot.copy(
                        phase = DpkgRecoveryPhase.BLOCKED_IDENTITY,
                        reason = "cannot resolve the canonical package lock path",
                        canCheck = false,
                        canRepair = false
                    )
                val lock = RootfsPackageLock(lockFile)
                if (!lock.tryAcquire()) {
                    lock.close()
                    return@withContext snapshot.copy(
                        phase = DpkgRecoveryPhase.BLOCKED_LIVE,
                        reason = "another package operation owns this rootfs (package.lock is held)",
                        canCheck = false,
                        canRepair = false
                    )
                }
                try {
                    lock.writeOwner(
                        "recovery ${Instant.now()} workspace=$workspaceId repair=$allowRepair"
                    )
                    val coordinator = DpkgRecoveryCoordinator(
                        store = context.store,
                        journal = context.journal,
                        lockSafety = lockSafety,
                        runner = DpkgCommandRunner { ws, rootfs, command, timeout ->
                            commands.run(ws, rootfs, command, timeout)
                        }
                    )
                    val result = coordinator.recover(
                        DpkgRecoveryCoordinator.Request(
                            workspaceId = workspaceId,
                            rootfs = context.rootfs,
                            expectedGenerationId = context.generationId,
                            allowRepair = allowRepair,
                            resumeInterrupted = true
                        )
                    )
                    mapResult(result, context)
                } finally {
                    lock.close()
                }
            } finally {
                mutex.unlock()
            }
        }

    /**
     * Startup projection: log candidates and blockers without running any
     * command. This is what `LinexaApplication` calls after the existing
     * package-operation reconciliation.
     */
    suspend fun logStartupCandidates() = withContext(Dispatchers.IO) {
        for (workspaceId in paths.listWorkspaceIds()) {
            runCatching {
                val snapshot = inspectInternal(workspaceId).snapshot
                when (snapshot.phase) {
                    DpkgRecoveryPhase.INTERRUPTED,
                    DpkgRecoveryPhase.READY -> Logger.w(
                        TAG,
                        "recovery candidate for $workspaceId: ${snapshot.phase} — ${snapshot.reason}"
                    )
                    DpkgRecoveryPhase.BLOCKED_LIVE,
                    DpkgRecoveryPhase.BLOCKED_UNKNOWN,
                    DpkgRecoveryPhase.BLOCKED_IDENTITY,
                    DpkgRecoveryPhase.MANUAL_INTERVENTION_REQUIRED,
                    DpkgRecoveryPhase.FAILED -> Logger.i(
                        TAG,
                        "recovery not eligible for $workspaceId: ${snapshot.phase} — ${snapshot.reason}"
                    )
                    else -> Unit
                }
            }.onFailure { error ->
                Logger.w(TAG, "recovery startup inspection failed for $workspaceId: ${error.message}")
            }
        }
    }

    private fun inspectInternal(workspaceId: String): Prepared {
        if (!RootfsManifestCodec.isSafeWorkspaceId(workspaceId)) {
            return blockedIdentity("workspace id is not safe")
        }
        val base = paths.workspaceBase(workspaceId)
        val rootfs = paths.rootfs(workspaceId)
        if (base == null || rootfs == null ||
            Files.isSymbolicLink(base.toPath()) ||
            !Files.isDirectory(base.toPath(), LinkOption.NOFOLLOW_LINKS)
        ) {
            return blockedIdentity("workspace does not exist")
        }
        val canonicalBase = canonicalPath(base)
            ?: return blockedIdentity("workspace path cannot be resolved")
        val canonicalRootfs = canonicalPath(rootfs)
            ?: return blockedIdentity("workspace rootfs does not exist")
        val expectedRootfs = canonicalPath(File(base, "rootfs"))
        if (expectedRootfs == null ||
            expectedRootfs != canonicalRootfs ||
            !isContained(canonicalBase, canonicalRootfs)
        ) {
            return blockedIdentity("workspace rootfs is not the canonical rootfs directory")
        }

        // Backend gate: the coordinator is a DPKG engine. An APK/Alpine tree
        // must be reported as unsupported instead of running `dpkg` inside it.
        if (!DpkgDatabaseInspector.hasDpkgDatabase(rootfs)) {
            return Prepared(
                DpkgRecoverySnapshot(
                    phase = DpkgRecoveryPhase.UNSUPPORTED,
                    reason = "this rootfs has no dpkg database; use the package manager's own repair",
                    canCheck = false,
                    canRepair = false
                )
            )
        }

        val store = RootfsIntegrityStore(base)
        val generation = RootfsGenerationManager(store).read(workspaceId)
        val record = (generation as? GenerationRead.Valid)?.record
            ?: return blockedIdentity(generationReason(generation))
        if (record.status != GenerationStatus.ACTIVE &&
            record.status != GenerationStatus.LEGACY_UNVERIFIED
        ) {
            return blockedIdentity(
                "generation is ${record.status}; recovery requires an active generation"
            )
        }
        val manifest = store.readManifest()
        if (manifest !is RootfsIntegrityStore.ManifestRead.Valid ||
            manifest.manifest.generationId != record.generationId ||
            record.manifestSha256 != manifest.sha256
        ) {
            return blockedIdentity("manifest and generation identity do not bind")
        }

        val journal = TransactionJournal(store)
        val context = Context(
            workspaceBase = base,
            rootfs = rootfs,
            canonicalRootfs = canonicalRootfs,
            store = store,
            journal = journal,
            generationId = record.generationId
        )
        // Record-keeping only: a dead writer's entries become INTERRUPTED; a
        // live writer keeps its lock and stays RUNNING.
        packageJournal.reconcile(base, workspaceId)
        journal.recoverInterrupted(workspaceId, JournalOperationType.DPKG_RECOVERY)

        val packageOperations = journal.activeOperations(
            workspaceId,
            record.generationId,
            JournalOperationType.PACKAGE_OPERATION
        )
        val livePackage = packageOperations.firstOrNull { it.state !in RESUMABLE_STATES }
        if (livePackage != null) {
            return Prepared(
                snapshot(
                    phase = DpkgRecoveryPhase.BLOCKED_LIVE,
                    reason = "a package operation for this rootfs is ${livePackage.state}",
                    canCheck = false,
                    operationId = livePackage.operationId,
                    generationId = record.generationId
                ),
                context
            )
        }
        val recoveryOperations = journal.activeOperations(
            workspaceId,
            record.generationId,
            JournalOperationType.DPKG_RECOVERY
        )
        val liveRecovery = recoveryOperations.firstOrNull { it.state !in RESUMABLE_STATES }
        if (liveRecovery != null) {
            return Prepared(
                snapshot(
                    phase = DpkgRecoveryPhase.RUNNING,
                    reason = "a recovery operation is ${liveRecovery.state}",
                    canCheck = false,
                    operationId = liveRecovery.operationId,
                    generationId = record.generationId,
                    journalState = liveRecovery.state
                ),
                context
            )
        }

        if (packageQueue.snapshotOf(canonicalRootfs).value.isBusy) {
            return Prepared(
                snapshot(
                    phase = DpkgRecoveryPhase.BLOCKED_LIVE,
                    reason = "the package operation queue is busy for this rootfs",
                    canCheck = false,
                    generationId = record.generationId
                ),
                context
            )
        }

        val lockReport = lockSafety.probe(rootfs, DpkgRecoveryCoordinator.LOCK_PATHS)
        val lockSummary = lockReport.probes.joinToString(", ") {
            "${it.relativePath}=${it.state}"
        }
        if (lockReport.hasLiveHolder) {
            return Prepared(
                snapshot(
                    phase = DpkgRecoveryPhase.BLOCKED_LIVE,
                    reason = "a live package-manager writer owns a native lock: $lockSummary",
                    canCheck = false,
                    generationId = record.generationId,
                    lockSummary = lockSummary
                ),
                context
            )
        }
        if (lockReport.hasUnknown) {
            return Prepared(
                snapshot(
                    phase = DpkgRecoveryPhase.BLOCKED_UNKNOWN,
                    reason = "native lock ownership could not be proven; nothing was changed: $lockSummary",
                    canCheck = false,
                    generationId = record.generationId,
                    lockSummary = lockSummary
                ),
                context
            )
        }

        val lockFile = RootfsOperationIdentity.packageLockFile(canonicalRootfs)
        if (lockFile != null) {
            val packageLock = RootfsPackageLock(lockFile)
            val acquired = packageLock.tryAcquire()
            packageLock.close()
            if (!acquired) {
                return Prepared(
                    snapshot(
                        phase = DpkgRecoveryPhase.BLOCKED_LIVE,
                        reason = "another package operation holds package.lock",
                        canCheck = false,
                        generationId = record.generationId
                    ),
                    context
                )
            }
        }

        val interrupted = packageOperations.firstOrNull { it.state in RESUMABLE_STATES }
            ?: recoveryOperations.firstOrNull { it.state in RESUMABLE_STATES }
        val inspection = DpkgDatabaseInspector.inspect(rootfs)
        return when {
            interrupted != null -> Prepared(
                snapshot(
                    phase = DpkgRecoveryPhase.INTERRUPTED,
                    reason = "an interrupted operation was detected (${interrupted.state}); explicit recovery is safe",
                    canCheck = true,
                    operationId = interrupted.operationId,
                    generationId = record.generationId,
                    journalState = interrupted.state,
                    findings = inspection.findings,
                    proposedCommands = DpkgDatabaseInspector.proposedCommands(inspection),
                    lockSummary = lockSummary
                ),
                context
            )
            !inspection.healthy -> Prepared(
                snapshot(
                    phase = DpkgRecoveryPhase.READY,
                    reason = "the dpkg database needs attention; a check will run dpkg --audit",
                    canCheck = true,
                    generationId = record.generationId,
                    findings = inspection.findings,
                    proposedCommands = DpkgDatabaseInspector.proposedCommands(inspection),
                    lockSummary = lockSummary
                ),
                context
            )
            else -> Prepared(
                snapshot(
                    phase = DpkgRecoveryPhase.CLEAN,
                    reason = "no interrupted operation and the dpkg database looks clean",
                    canCheck = true,
                    generationId = record.generationId,
                    lockSummary = lockSummary
                ),
                context
            )
        }
    }

    private fun mapResult(
        result: DpkgRecoveryResult,
        context: Context
    ): DpkgRecoverySnapshot {
        val phase = when (result.status) {
            DpkgRecoveryStatus.HEALTHY -> DpkgRecoveryPhase.CLEAN
            DpkgRecoveryStatus.RECOVERED -> DpkgRecoveryPhase.COMPLETED
            DpkgRecoveryStatus.DEFERRED_LOCK_LIVE,
            DpkgRecoveryStatus.PACKAGE_OPERATION_ACTIVE -> DpkgRecoveryPhase.BLOCKED_LIVE
            DpkgRecoveryStatus.DEFERRED_LOCK_UNKNOWN -> DpkgRecoveryPhase.BLOCKED_UNKNOWN
            DpkgRecoveryStatus.DEFERRED_LEGACY,
            DpkgRecoveryStatus.DEFERRED_MANIFEST_MISSING,
            DpkgRecoveryStatus.GENERATION_MISMATCH,
            DpkgRecoveryStatus.ROOTFS_MISMATCH -> DpkgRecoveryPhase.BLOCKED_IDENTITY
            DpkgRecoveryStatus.CONCURRENT_RECOVERY -> DpkgRecoveryPhase.RUNNING
            DpkgRecoveryStatus.INTERRUPTED_PREVIOUS -> DpkgRecoveryPhase.INTERRUPTED
            DpkgRecoveryStatus.DUPLICATE_TERMINAL -> when (result.journalState) {
                JournalState.RECOVERED,
                JournalState.COMPLETED -> DpkgRecoveryPhase.COMPLETED
                JournalState.FAILED -> DpkgRecoveryPhase.FAILED
                else -> DpkgRecoveryPhase.CLEAN
            }
            DpkgRecoveryStatus.PACKAGE_DATABASE_CORRUPT,
            DpkgRecoveryStatus.MANUAL_INTERVENTION_REQUIRED ->
                DpkgRecoveryPhase.MANUAL_INTERVENTION_REQUIRED
            DpkgRecoveryStatus.FAILED,
            DpkgRecoveryStatus.UNAVAILABLE -> DpkgRecoveryPhase.FAILED
        }
        // A repair may only be offered when the coordinator's own audit
        // actually completed. A failed or timed-out audit leaves the database
        // state unknown, and "unknown" must never present a repair button as
        // if it were a diagnosis.
        val auditProved = result.commands.lastOrNull()?.let { last ->
            last.command == DpkgRecoveryCoordinator.AUDIT &&
                last.exitCode == 0 &&
                !last.timedOut
        } ?: false
        val repairable = auditProved &&
            phase == DpkgRecoveryPhase.MANUAL_INTERVENTION_REQUIRED &&
            result.proposedCommands.contains(CONFIGURE_PENDING_TEXT) &&
            DpkgDatabaseInspector.repairPrecondition(
                DpkgDatabaseInspector.inspect(context.rootfs),
                DpkgRecoveryCoordinator.CONFIGURE_PENDING,
                DpkgRecoveryCoordinator.CONFIGURE_PENDING
            ) == null
        return DpkgRecoverySnapshot(
            phase = phase,
            reason = result.reason,
            canCheck = phase !in NON_ACTIONABLE_PHASES,
            canRepair = repairable,
            operationId = result.operationId,
            generationId = result.generationId,
            findings = result.findings,
            proposedCommands = result.proposedCommands,
            evidenceDir = result.evidenceDir,
            journalState = result.journalState,
            lockSummary = result.lockSummary
        )
    }

    private fun snapshot(
        phase: DpkgRecoveryPhase,
        reason: String,
        canCheck: Boolean,
        canRepair: Boolean = false,
        operationId: String? = null,
        generationId: String? = null,
        journalState: JournalState? = null,
        findings: List<String> = emptyList(),
        proposedCommands: List<String> = emptyList(),
        evidenceDir: String? = null,
        lockSummary: String? = null
    ) = DpkgRecoverySnapshot(
        phase = phase,
        reason = reason,
        canCheck = canCheck,
        canRepair = canRepair,
        operationId = operationId,
        generationId = generationId,
        journalState = journalState,
        findings = findings,
        proposedCommands = proposedCommands,
        evidenceDir = evidenceDir,
        lockSummary = lockSummary
    )

    private fun blockedIdentity(reason: String) = Prepared(
        DpkgRecoverySnapshot(
            phase = DpkgRecoveryPhase.BLOCKED_IDENTITY,
            reason = reason,
            canCheck = false,
            canRepair = false
        )
    )

    private fun generationReason(generation: GenerationRead): String = when (generation) {
        is GenerationRead.Missing ->
            "workspace has no generation identity; legacy/imported workspaces require explicit migration"
        is GenerationRead.Corrupt -> "generation record is corrupt: ${generation.reason}"
        is GenerationRead.Mismatch -> "generation record belongs to another workspace"
        is GenerationRead.Valid -> "generation is not usable"
    }

    private fun canonicalPath(file: File): String? =
        runCatching { file.toPath().toRealPath().toString() }.getOrNull()

    private fun isContained(base: String, child: String): Boolean =
        child == base || child.startsWith(base + File.separator)

    private data class Context(
        val workspaceBase: File,
        val rootfs: File,
        val canonicalRootfs: String,
        val store: RootfsIntegrityStore,
        val journal: TransactionJournal,
        val generationId: String
    )

    private data class Prepared(
        val snapshot: DpkgRecoverySnapshot,
        val context: Context? = null
    )

    companion object {
        private const val TAG = "DpkgRecoveryService"
        private val RESUMABLE_STATES = DpkgRecoveryCoordinator.RESUMABLE_STATES
        private val CONFIGURE_PENDING_TEXT =
            DpkgRecoveryCoordinator.CONFIGURE_PENDING.joinToString(" ")

        private val NON_ACTIONABLE_PHASES = setOf(
            DpkgRecoveryPhase.BLOCKED_LIVE,
            DpkgRecoveryPhase.BLOCKED_UNKNOWN,
            DpkgRecoveryPhase.BLOCKED_IDENTITY,
            DpkgRecoveryPhase.RUNNING,
            DpkgRecoveryPhase.UNSUPPORTED
        )
    }
}

/** the exact phases the Package Manager card renders. */
enum class DpkgRecoveryPhase {
    CLEAN,
    INTERRUPTED,
    BLOCKED_LIVE,
    BLOCKED_UNKNOWN,
    BLOCKED_IDENTITY,
    READY,
    RUNNING,
    COMPLETED,
    FAILED,
    MANUAL_INTERVENTION_REQUIRED,
    UNSUPPORTED
}

data class DpkgRecoverySnapshot(
    val phase: DpkgRecoveryPhase,
    val reason: String,
    /** True when `recover(allowRepair = false)` is allowed. */
    val canCheck: Boolean,
    /** True when `recover(allowRepair = true)` is allowed and needs consent. */
    val canRepair: Boolean,
    val operationId: String? = null,
    val generationId: String? = null,
    val journalState: JournalState? = null,
    val findings: List<String> = emptyList(),
    val proposedCommands: List<String> = emptyList(),
    val evidenceDir: String? = null,
    val lockSummary: String? = null,
    val checkedAt: String = Instant.now().toString()
)
