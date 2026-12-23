package com.fem.linexa.service.rootfs.integrity

import com.fem.linexa.core.logging.Logger
import com.fem.linexa.service.runtime.WorkspaceFileManager
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * startup reconciliation of abandoned package operations.
 *
 * Runs once after the install-recovery sweep. It is intentionally cheap and
 * read-mostly: it walks known workspace bases, skips those without a journal
 * directory, and asks [PackageOperationJournal] to mark non-terminal
 * PACKAGE_OPERATION entries INTERRUPTED.
 *
 * It never runs `dpkg --configure -a` and never deletes a native lock. The
 * existing runtime preflight remains the only automatic repair, gated by
 * native-lock and live-activity probes.
 */
@Singleton
class PackageOperationRecoveryManager @Inject constructor(
    private val fileManager: WorkspaceFileManager,
    private val journal: PackageOperationJournal
) {

    suspend fun reconcileAll() = withContext(Dispatchers.IO) {
        for (workspaceId in fileManager.listWorkspaceIds()) {
            runCatching {
                val base = fileManager.getWorkspaceBasePath(workspaceId)
                journal.reconcile(base, workspaceId)
            }.onFailure { e ->
                Logger.w(TAG, "package journal reconciliation failed for $workspaceId: ${e.message}")
            }
        }
    }

    private companion object {
        const val TAG = "PkgRecovery"
    }
}
