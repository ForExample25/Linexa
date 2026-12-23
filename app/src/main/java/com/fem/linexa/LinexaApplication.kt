package com.fem.linexa

import android.app.Activity
import android.app.Application
import android.os.Bundle
import com.fem.linexa.core.logging.DebugCaptureGate
import com.fem.linexa.core.perf.PerfTrace
import com.fem.linexa.service.installer.AppInstallRecoveryManager
import com.fem.linexa.service.installer.InstallRecoveryManager
import com.fem.linexa.service.installer.WorkspaceMetadataBackfillManager
import com.fem.linexa.service.runtime.HostForegroundState
import dagger.hilt.android.HiltAndroidApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltAndroidApp
class LinexaApplication : Application() {

    // Hilt injects @HiltAndroidApp Application fields before onCreate() runs.
    @Inject lateinit var installRecoveryManager: InstallRecoveryManager
    @Inject lateinit var metadataBackfillManager: WorkspaceMetadataBackfillManager
    /**
     * reads the durable `app.pending` markers after a process death and
     * logs every operation that has no live job. It never repairs the guest;
     * the launcher's next probe resolves the marker and the real state.
     */
    @Inject lateinit var appInstallRecoveryManager: AppInstallRecoveryManager
    /**
     * marks package-operation journal entries abandoned by a previous
     * process INTERRUPTED. It never repairs the guest and never deletes a
     * native package-manager lock — the runtime's idle-gated preflight is the
     * only automatic repair.
     */
    @Inject lateinit var packageOperationRecoveryManager: com.fem.linexa.service.rootfs.integrity.PackageOperationRecoveryManager

    // P11: encrypts any legacy plaintext workspace secret still on disk.
    @Inject lateinit var vncPasswordMigrationManager: com.fem.linexa.service.workspace.VncPasswordMigrationManager

    /**
     * the recovery lifecycle adapter. Startup uses it only to log
     * eligible/blocked recovery candidates after the reconciliation;
     * it never runs a guest command on this path.
     */
    @Inject lateinit var dpkgRecoveryService: com.fem.linexa.service.rootfs.integrity.DpkgRecoveryService

    /**
     * UI/UX: mirrors the persisted "Enable debug info" setting into
     * `DebugCapture`, which is what the log sink and the runtime trace check
     * before recording anything. See [DebugCaptureGate] — capture is fail-closed,
     * so if this is not started the app collects nothing at all.
     */
    @Inject lateinit var debugCaptureGate: DebugCaptureGate

    /**
     *  live-run fix (Run 0 finding): [Logger.init] previously ran only via
     * the lazy `provideAppLogStore` provider, so until something injected
     * [com.fem.linexa.core.logging.AppLogStore] the sink list was empty and EVERY
     * `Logger.*` call app-wide — including the DesktopTiming markers
     * was a silent no-op on logcat. Injecting it here forces `provideLogger` at
     * every process start, restoring the facade's documented unconditional-logcat
     * contract. Logging-only change; no behavioral logic touched.
     */
    @Inject lateinit var logger: com.fem.linexa.core.logging.Logger

    /**
     * the process-wide "a screen is visible" signal. Registered here,
     * before any activity can start, so the spool watchers and the runtime
     * overlay ticker share one accurate answer instead of each counting
     * activity callbacks for as long as their owner happens to live.
     */
    @Inject lateinit var hostForegroundState: HostForegroundState

    private val applicationScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate() {
        super.onCreate()

        registerActivityLifecycleCallbacks(ForegroundActivityCallbacks(hostForegroundState))

        // Phase M0-A: startup instrumentation uses the Android monotonic clock
        // (elapsedRealtimeNanos), not wall time. Installing here only selects
        // the clock; capture remains gated on DebugCapture below.
        PerfTrace.installAndroidClock()

        // UI/UX: FIRST, before anything else here can log. The gate only
        // starts a collector (the first value arrives on the application scope), but
        // starting it before the recovery/backfill work below is what makes a
        // cold-start capture possible at all when the user has debug enabled.
        debugCaptureGate.start(applicationScope)

        // 2026-08-29: the old `TerminalSession.setResources(resources)` call is
        // gone with the GPL terminal-lib it configured — the vendored
        // Apache-2.0 terminal modules need no application-level wiring.

        // clean up/mark-Broken any workspace whose staged install was
        // interrupted by the app or process dying — see InstallRecoveryManager.
        applicationScope.launch {
            // this sweep probes every workspace's rootfs
            // (recoverInterruptedInstalls → backfillReadyWorkspaces →
            // capability stats) on IO. It used to begin in the same breath as
            // the first composition, adding storage-queue and CPU contention to
            // exactly the three frames the cold-start audit measured at
            // 250–350 ms. None of it is needed for the first usable frame; the
            // markers it consumes are durable and the next launch retries, so
            // one short grace period is safe.
            kotlinx.coroutines.delay(STARTUP_SWEEP_GRACE_MS)
            installRecoveryManager.recoverInterruptedInstalls()
            // after install recovery has settled the workspace set,
            // mark package operations abandoned by a previous process as
            // INTERRUPTED. Read-mostly and per-workspace fail-open.
            packageOperationRecoveryManager.reconcileAll()
            // validate the durable app-install markers left by a
            // process death. This only logs them (the UI flow publishes
            // Interrupted); the launcher's probe performs the reconciliation
            // and clears them.
            appInstallRecoveryManager.reconcileAll()
            // project recovery candidates/blockers into the log.
            // Host-only: no guest command runs here; explicit recovery stays
            // a user action in the Package Manager screen.
            dpkgRecoveryService.logStartupCandidates()

            // After recovery, backfill metadata attributes for Ready
            // workspaces that predate attribute persistence (distroId for
            // branded icons, desktop capability for the Desktop button) —
            // see WorkspaceMetadataBackfillManager.
            metadataBackfillManager.backfillReadyWorkspaces()
            // P11: after the backfill so both see a settled row; idempotent, every start.
            vncPasswordMigrationManager.migrate()
        }
    }

    private companion object {
        /** see the sweep comment in [onCreate]. */
        const val STARTUP_SWEEP_GRACE_MS = 1_200L
    }
}

/**
 * forwards activity visibility to [HostForegroundState].
 *
 * Only START/STOP matter: a configuration change fires STOP/START but the app
 * never becomes invisible in practice because the next activity starts in the
 * same task, and the counter only drops to zero when the last one stops.
 */
private class ForegroundActivityCallbacks(
    private val state: HostForegroundState
) : Application.ActivityLifecycleCallbacks {

    override fun onActivityStarted(activity: Activity) = state.onActivityStarted()

    override fun onActivityStopped(activity: Activity) = state.onActivityStopped()

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit

    override fun onActivityResumed(activity: Activity) = Unit

    override fun onActivityPaused(activity: Activity) = Unit

    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit

    override fun onActivityDestroyed(activity: Activity) = Unit
}
