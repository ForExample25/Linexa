package com.fem.linexa.service.installer

import com.fem.linexa.core.logging.Logger
import com.fem.linexa.service.runtime.WorkspaceFileManager
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * startup reconciliation of app package operations abandoned by a
 * previous process.
 *
 * Runs after [InstallRecoveryManager] (workspace installs) and
 * `PackageOperationRecoveryManager` (rootfs journal), exactly where
 * `LinexaApplication` starts its recovery sweep. It is deliberately
 * **read-only with respect to the guest**:
 *
 *  - it never runs `dpkg --configure -a`, never repairs a package database and
 *    never deletes a native lock;
 *  - it marks no workspace Broken — an interrupted app install is not a broken
 *    workspace, and the app's own probe decides what is actually installed;
 *  - it only validates the durable markers, logs each one that has no live
 *    job, and leaves the probe to clear it.
 *
 * The UI already observes the same markers through
 * [AppPendingMarkerStore.observe], so "publishing Interrupted" is the Room
 * flow emitting the marker into [com.fem.linexa.ui.screens.workspace.AppStates]
 * (`pending` precedence). When the launcher's authoritative probe completes,
 * [AppInstallTracker] clears the markers it covered; if the guest cannot be
 * probed the marker survives to the next launch rather than guessing.
 */
@Singleton
class AppInstallRecoveryManager @Inject constructor(
    private val fileManager: WorkspaceFileManager,
    private val markers: AppPendingMarkerStore,
    private val coordinator: AppInstallCoordinator
) {

    /**
     * Validates every workspace's `app.pending` attribute and logs each
     * interrupted operation. Returns the number of interrupted markers seen
     * (for tests/observability); zero is the normal case.
     *
     * [isJobActive] is injectable so the JVM tests can exercise the
     * live-job guard without constructing a coordinator.
     */
    suspend fun reconcileAll(
        isJobActive: (workspaceId: String, appId: String) -> Boolean = coordinator::isJobActive
    ): Int = withContext(Dispatchers.IO) {
        var interrupted = 0
        for (workspaceId in fileManager.listWorkspaceIds()) {
            val markersForWorkspace = try {
                // First drop malformed entries so a corrupt value cannot keep
                // an app Interrupted forever; rewrite() removes the key when
                // nothing valid remains.
                val parsed = markers.snapshot(workspaceId)
                markers.rewrite(workspaceId, parsed)
                parsed
            } catch (e: Exception) {
                Logger.w(TAG, "marker reconciliation failed for $workspaceId: ${e.message}")
                continue
            }
            if (markersForWorkspace.isEmpty()) continue
            for ((appId, marker) in markersForWorkspace) {
                if (isJobActive(workspaceId, appId)) continue
                interrupted++
                Logger.w(
                    TAG,
                    "interrupted ${marker.operation.name.lowercase()} for app $appId " +
                        "in $workspaceId (since ${marker.sinceEpochMs}); awaiting probe"
                )
            }
        }
        interrupted
    }

    private companion object {
        const val TAG = "AppInstallRecovery"
    }
}
