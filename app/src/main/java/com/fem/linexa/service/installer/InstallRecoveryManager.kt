package com.fem.linexa.service.installer

import com.fem.linexa.core.logging.Logger
import com.fem.linexa.domain.process.OperationRegistry
import com.fem.linexa.domain.workspace.RootfsCheck
import com.fem.linexa.domain.workspace.WorkspaceRepository
import com.fem.linexa.domain.workspace.WorkspaceStatus
import com.fem.linexa.service.runtime.WorkspaceFileManager
import java.io.File
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Detects and cleans up installs interrupted by the app/process dying
 * mid-extraction ('s "crash recovery" — see the roadmap for why this
 * is *detection and safe cleanup*, not true byte-level resume: the source
 * is a fully-local `content://` archive already fully readable at call
 * time, not a network download, so there's nothing to resume from a byte
 * offset — the honest recovery contract is "never leave debris, never
 * leave a workspace claiming a status it doesn't have."
 *
 * ## R2: recovery no longer promotes from structure
 *
 * The crash signal is still cheap (a staging directory or a DB status), but
 * the one case that used to be promoted — `Importing` with a structurally
 * `Ready` live rootfs — now goes through the shared [RootFsFinalizer]. That
 * means recovery executes a guest boot proof for exactly that workspace,
 * rediscovers its declaration with [RootFsDeclarationResolver], and may also
 * run a declared health check. A structural check alone never writes `Ready`.
 *
 * ## R2 hardening: recovery owns the RootFS slot while it works
 *
 * The first R2 implementation observed the slot once per workspace and then
 * performed destructive work. That was check-then-act: a retry registering
 * the slot after the read could race staging deletion, a status rewrite, or
 * finalization of a tree the retry had already replaced. Recovery now claims
 * the same [OperationRegistry.ROOTFS_SLOT] through
 * [OperationRegistry.claimMaintenance] for the duration of each workspace,
 * and re-checks ownership before every destructive phase. The claim is
 * atomic with [OperationRegistry.claim], so an install either wins and
 * recovery skips the workspace, or recovery wins and the install is rejected
 * with the existing busy contract. Maintenance is not published to the
 * Activity feed.
 *
 * Signal used, deliberately without a separate state file: a workspace
 * whose staging directory exists but whose persisted status isn't `Ready`
 * can only mean [StagedRootFsInstaller.install] was interrupted before
 * finishing — a completed install always deletes its own staging directory
 * (success) or already discarded it (`failAndCleanUp` on failure/exception).
 * If both signals are ever inconsistent, that itself means something died
 * mid-write; treat it exactly the same as an interrupted install.
 */
@Singleton
class InstallRecoveryManager @Inject constructor(
    private val fileManager: WorkspaceFileManager,
    private val repository: WorkspaceRepository,
    private val rootFsFinalizer: RootFsFinalizer,
    private val declarationResolver: RootFsDeclarationResolver,
    /**
     * Optional only for plain JVM construction; production injects the
     * singleton. Recovery claims the RootFS slot for each workspace it
     * processes, so it is mutually exclusive with an active install rather
     * than merely observing that one exists.
     */
    private val operationRegistry: OperationRegistry? = null
) {
    /**
     * Call once, early in app startup (see `LinexaApplication.onCreate`).
     * Cheap: directory-existence + one DB row per workspace, never reads
     * rootfs contents.
     *
     * Pre-release audit extension (2026-09-02, finding F4): the staging
     * directory was the only interrupt signal, which leaked two more
     * interrupted-state classes forever:
     *  (a) a row stuck in `Importing` with NO staging — killed during the
     *      download, or between activation and the Ready write. It is now
     *      marked Broken and its partial download cache removed, so the
     *      Retry/Delete UI can act on it;
     *  (b) a workspace directory with NO DB row that carries only scratch
     *      (`.import-cache` / `.download-cache`) — killed mid-scan/mid-
     *      download before the row was inserted. The scratch is now deleted;
     *      a directory with any real content (rootfs/staging) is still left
     *      alone for manual inspection rather than guessed at.
     */
    suspend fun recoverInterruptedInstalls() {
        val workspaceIds = fileManager.listWorkspaceIds()
        for (workspaceId in workspaceIds) {
            // R2 hardening: an active install is the authority on its
            // workspace. Acquiring the slot is atomic, so there is no window
            // between "is it busy?" and the first destructive step. A busy
            // slot skips the workspace; recovery is idempotent and the next
            // app start retries it.
            val lease = acquireRootFsLease(workspaceId) ?: continue
            try {
                recoverWorkspace(workspaceId, lease)
            } finally {
                releaseRootFsLease(lease)
            }
        }
    }

    /**
     * One workspace's recovery pass. The caller holds [lease] for the whole
     * method; each destructive phase re-checks that the pass still owns the
     * slot before touching disk or status, so a lost lease fails closed.
     */
    private suspend fun recoverWorkspace(workspaceId: String, lease: RootFsLease) {
        // if the process died inside activateStagedRootfs's
        // live→`rootfs.previous-*` swap, the workspace can be left with
        // no live rootfs at all. Restore the newest previous tree BEFORE
        // any status decision, so recovery judges the tree the user
        // actually has instead of declaring the workspace empty.
        if (!guardRootFsSlot(workspaceId, "restoring the previous rootfs", lease)) return
        val restored = fileManager.restorePreviousRootfsIfMissing(workspaceId)
        if (restored != null) {
            Logger.w(
                "InstallRecovery",
                "Restored prior rootfs for $workspaceId after an interrupted activation"
            )
        }

        // a staged config only becomes `config.yaml` once the
        // staging rename has completed. The config is therefore promoted
        // in the `!stagingExists` branch below; while staging exists,
        // activation did not happen and the staged bytes describe a tree
        // that recovery is about to discard.
        val stagingExists = fileManager.getStagingRootfsPath(workspaceId).exists()
        if (!stagingExists) {
            if (!guardRootFsSlot(workspaceId, "promoting a staged config", lease)) return
            if (fileManager.promoteStagedConfigIfPresent(workspaceId)) {
                Logger.w("InstallRecovery", "Promoted staged config.yaml for $workspaceId")
            }
            // F4(a): no staging — but a row that still claims to be
            // mid-install can only mean the process died mid-download or
            // mid-activation.: distinguish those two cases by
            // validating the live rootfs instead of always blaming the
            // download.
            val metadata = repository.getById(workspaceId)
            if (metadata?.status is WorkspaceStatus.Importing) {
                recoverInterruptedActivation(workspaceId, lease)
            }
            if (!guardRootFsSlot(workspaceId, "sweeping install debris", lease)) return
            sweepDebris(workspaceId)
            return
        }

        if (!guardRootFsSlot(workspaceId, "discarding a staged config", lease)) return
        if (fileManager.discardStagedConfigIfPresent(workspaceId)) {
            Logger.w(
                "InstallRecovery",
                "Discarded staged config.yaml for $workspaceId (activation never completed)"
            )
        }

        val metadata = repository.getById(workspaceId)
        if (metadata == null) {
            // Staging exists but there's no DB record at all for this ID —
            // debris from an install that died before its own DB insert
            // committed. Nothing references it; just remove it.
            if (!guardRootFsSlot(workspaceId, "removing an orphaned staging tree", lease)) return
            Logger.w("InstallRecovery", "Orphaned staging dir with no workspace record: $workspaceId")
            fileManager.deleteStagingIfExists(workspaceId)
            // F4(b): the same killed-before-insert install also leaves its
            // tee'd import cache behind; clear it along with the staging.
            File(fileManager.getWorkspaceBasePath(workspaceId), ".import-cache").deleteRecursively()
            File(fileManager.getWorkspaceBasePath(workspaceId), ".download-cache").deleteRecursively()
            sweepDebris(workspaceId)
            return
        }

        if (metadata.status !is WorkspaceStatus.Ready) {
            if (!guardRootFsSlot(workspaceId, "marking an interrupted install Broken", lease)) return
            Logger.w(
                "InstallRecovery",
                "Interrupted install detected for $workspaceId (status was ${metadata.status}); marking Broken"
            )
            fileManager.deleteStagingIfExists(workspaceId)
            // the native installer also tees the archive into
            // {workspace}/.import-cache during its scan pass — that is
            // scratch too, and a crash mid-scan leaves a partial copy.
            File(fileManager.getWorkspaceBasePath(workspaceId), ".import-cache").deleteRecursively()
            repository.updateStatus(
                workspaceId,
                WorkspaceStatus.Broken("Installation was interrupted. Tap Retry to reinstall, or delete this workspace.")
            )
        }
        // If status IS Ready with leftover staging present, that's an
        // installer bug (staging should already be gone on success) —
        // logged, but left alone rather than touching a workspace that
        // claims to be fine; deleting stale staging debris under a Ready
        // workspace is still safe and worth doing.
        else {
            if (!guardRootFsSlot(workspaceId, "removing stale staging debris", lease)) return
            Logger.w("InstallRecovery", "Ready workspace $workspaceId had stale staging debris; removing it")
            fileManager.deleteStagingIfExists(workspaceId)
        }
        if (!guardRootFsSlot(workspaceId, "sweeping install debris", lease)) return
        sweepDebris(workspaceId)
    }

    /**
     * a row still `Importing` with no staging is either a killed
     * download or a killed post-activation install. Validate the live tree
     * first:
     *
     *  - structurally `Ready` → R2: this is NOT a promotion. The shared
     *    finalizer rediscovers the workspace's declaration, runs a guest boot
     *    proof, then the declared health check, and only then writes `Ready`.
     *    A failed proof/check leaves the finalizer's `Broken(reason)`.
     *  - `Damaged` → say so, instead of claiming the download was interrupted.
     *  - `Missing` → the original download-interrupted diagnosis applies.
     */
    private suspend fun recoverInterruptedActivation(workspaceId: String, lease: RootFsLease) {
        if (!guardRootFsSlot(workspaceId, "inspecting an interrupted activation", lease)) return
        val check = fileManager.checkRootfs(workspaceId)
        val base = fileManager.getWorkspaceBasePath(workspaceId)
        when (check) {
            RootfsCheck.Ready -> {
                val metadata = repository.getById(workspaceId)
                if (metadata == null) {
                    Logger.w(
                        "InstallRecovery",
                        "Interrupted workspace $workspaceId has no row anymore; nothing to finalize"
                    )
                    return
                }
                val declaration = declarationResolver.resolve(metadata)
                val plan = RootFsVerificationPlan.forRecovery(
                    workspaceId = workspaceId,
                    metadata = metadata,
                    declaration = declaration
                )
                // The lease is what prevents a retry from replacing the live
                // tree between the declaration resolution above and the
                // finalizer's boot proof/health check below. Re-check anyway:
                // a lost lease fails closed rather than verifying a tree this
                // pass no longer owns.
                if (!guardRootFsSlot(workspaceId, "finalizing an interrupted install", lease)) return
                when (val outcome = rootFsFinalizer.finalize(plan)) {
                    is RootFsFinalizationResult.Ready -> {
                        if (!guardRootFsSlot(workspaceId, "cleaning a finalized workspace", lease)) return
                        File(base, ".import-cache").deleteRecursively()
                        File(base, ".download-cache").deleteRecursively()
                        Logger.i(
                            "InstallRecovery",
                            "Interrupted install $workspaceId verified and finalized Ready"
                        )
                    }
                    is RootFsFinalizationResult.Failed -> Logger.w(
                        "InstallRecovery",
                        "Interrupted install $workspaceId failed finalization: ${outcome.reason}"
                    )
                    RootFsFinalizationResult.WorkspaceMissing -> Logger.w(
                        "InstallRecovery",
                        "Workspace row for $workspaceId vanished during finalization"
                    )
                    is RootFsFinalizationResult.StatusConflict -> Logger.w(
                        "InstallRecovery",
                        "Workspace $workspaceId moved to ${outcome.current} during finalization; leaving it"
                    )
                }
            }
            is RootfsCheck.Damaged -> {
                if (!guardRootFsSlot(workspaceId, "reporting a damaged rootfs", lease)) return
                Logger.w(
                    "InstallRecovery",
                    "Rootfs for $workspaceId is installed but damaged: ${check.reason}"
                )
                File(base, ".import-cache").deleteRecursively()
                File(base, ".download-cache").deleteRecursively()
                repository.updateStatus(
                    workspaceId,
                    WorkspaceStatus.Broken(
                        "The rootfs was installed but is damaged: ${check.reason} " +
                            "Reinstall or repair this workspace."
                    )
                )
            }
            is RootfsCheck.Missing -> {
                if (!guardRootFsSlot(workspaceId, "reporting an interrupted download", lease)) return
                Logger.w(
                    "InstallRecovery",
                    "Interrupted DOWNLOAD detected for $workspaceId (status Importing, no staging, no rootfs); marking Broken"
                )
                File(base, ".import-cache").deleteRecursively()
                File(base, ".download-cache").deleteRecursively()
                repository.updateStatus(
                    workspaceId,
                    WorkspaceStatus.Broken("Download was interrupted. Tap Retry to download again, or delete this workspace.")
                )
            }
        }
    }

    /**
     * startup is the one point where no install can be writing in
     * this process, so crash-swap trees (`rootfs.previous-*`) and extraction
     * quarantines (`.staging-rootfs.quarantine-*`) are safe to reclaim.
     * Failures are logged, never fatal.
     */
    private fun sweepDebris(workspaceId: String) {
        val sweep = fileManager.sweepInstallDebris(workspaceId)
        if (sweep.restoredPrevious != null || sweep.deletedCount > 0) {
            Logger.i(
                "InstallRecovery",
                "Workspace $workspaceId debris sweep: restoredPrevious=${sweep.restoredPrevious != null} " +
                    "deletedPrevious=${sweep.deletedPrevious.size} " +
                    "deletedQuarantine=${sweep.deletedStagingQuarantine.size}"
            )
        }
    }

    /**
     * Atomically reserves the RootFS workflow slot for one workspace.
     *
     * Returns a sentinel lease when no registry is injected (plain JVM
     * construction), or null when a real operation already owns the slot.
     * The title is deliberately fixed: recovery must not read (and therefore
     * classify) the row before it owns the slot, and a per-workspace read here
     * would be a check-then-act step. The busy card still gets a stable,
     * honest label, and the log names the workspace id.
     */
    private fun acquireRootFsLease(workspaceId: String): RootFsLease? {
        val registry = operationRegistry ?: return RootFsLease("", "", coordinated = false)
        val id = "rootfs-recovery-${UUID.randomUUID()}"
        val ownerToken = UUID.randomUUID().toString()
        val claim = registry.claimMaintenance(
            OperationRegistry.OperationSpec(
                id = id,
                ownerToken = ownerToken,
                type = OperationRegistry.Type.ROOTFS_INSTALL,
                policy = OperationRegistry.Policy.NON_CANCELLABLE_CRITICAL,
                title = "RootFS recovery",
                description = "Interrupted-install recovery",
                workspaceId = workspaceId,
                slot = OperationRegistry.ROOTFS_SLOT,
                phase = OperationRegistry.Phase.VERIFYING,
                cancellable = false
            )
        )
        return when (claim) {
            is OperationRegistry.Claim.Acquired -> RootFsLease(id, ownerToken, coordinated = true)
            is OperationRegistry.Claim.Busy -> {
                Logger.i(
                    "InstallRecovery",
                    "Skipping $workspaceId: its RootFS slot is owned by " +
                        "'${claim.active.id}' (workspace=${claim.active.workspaceId})"
                )
                null
            }
            is OperationRegistry.Claim.Existing -> null
        }
    }

    private fun releaseRootFsLease(lease: RootFsLease) {
        if (!lease.coordinated) return
        val released = operationRegistry?.releaseMaintenance(lease.id, lease.ownerToken) ?: false
        if (!released) {
            Logger.w(
                "InstallRecovery",
                "Could not release recovery lease ${lease.id}; it will not outlive this process"
            )
        }
    }

    /**
     * True when this pass still owns the slot. A foreign holder means the
     * lease was lost and the pass must stop before touching the tree. With
     * no registry there is no coordination to lose, so the pass proceeds.
     */
    private fun ownsRootFsSlot(lease: RootFsLease): Boolean {
        if (!lease.coordinated) return true
        val holder = operationRegistry?.activeForSlot(OperationRegistry.ROOTFS_SLOT) ?: return false
        return holder.id == lease.id
    }

    /**
     * Defence-in-depth check before a destructive phase. The lease normally
     * makes this impossible to fail; it exists so a future writer that
     * bypasses the slot still cannot be raced by recovery.
     */
    private fun guardRootFsSlot(workspaceId: String, step: String, lease: RootFsLease): Boolean {
        if (ownsRootFsSlot(lease)) return true
        Logger.w(
            "InstallRecovery",
            "Aborting '$step' for $workspaceId: the RootFS slot is no longer owned by this recovery pass"
        )
        return false
    }

    /**
     * A per-workspace recovery reservation. [coordinated] is false for plain
     * JVM construction (no registry), where the pass still runs but has no
     * in-process installs to exclude.
     */
    private data class RootFsLease(
        val id: String,
        val ownerToken: String,
        val coordinated: Boolean
    )
}
