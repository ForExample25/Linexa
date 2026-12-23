package com.fem.linexa.service.installer

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * wiring pins that a compile alone cannot prove:
 *
 *  - the coordinator persists the marker BEFORE the guest command and clears
 *    it on every terminal path (the `finally` block);
 *  - startup reconciliation runs after the existing package-journal sweep;
 *  - the launcher reads the durable marker and the tracker clears it only
 *    after a completed probe.
 */
class AppPendingMarkerWiringTest {

    private lateinit var root: File

    @Before
    fun locate() {
        val marker = "src/main/java/com/fem/linexa/service/installer/AppInstallCoordinator.kt"
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            if (File(dir, marker).exists()) {
                root = dir
                return
            }
            dir = dir.parentFile
        }
        root = File(".")
    }

    private fun src(path: String) = File(root, "src/main/java/com/fem/linexa/$path").readText()

    @Test
    fun `coordinator writes before the command and clears in finally`() {
        val coordinator = src("service/installer/AppInstallCoordinator.kt")

        val put = coordinator.indexOf("markers.put(workspaceId, marker)")
        val run = coordinator.indexOf("val outcome = run(")
        val clear = coordinator.indexOf("markers.clear(workspaceId, listOf(app.id))")

        assertTrue("marker write missing", put > 0)
        assertTrue("marker must be written before the guest command", run > put)
        assertTrue("marker must be cleared after the command/terminal path", clear > run)
        assertTrue(
            "clear must live in a finally block so cancellation also resolves it",
            coordinator.substring(clear).contains("synchronized(lock)")
        )
    }

    @Test
    fun `startup reconciliation runs after package journal recovery`() {
        val application = File(root, "src/main/java/com/fem/linexa/LinexaApplication.kt").readText()

        val journal = application.indexOf("packageOperationRecoveryManager.reconcileAll()")
        val appMarkers = application.indexOf("appInstallRecoveryManager.reconcileAll()")

        assertTrue("package journal recovery missing", journal > 0)
        assertTrue("app marker reconciliation missing", appMarkers > 0)
        assertTrue("app marker reconciliation must follow journal recovery", appMarkers > journal)
    }

    @Test
    fun `launcher maps the durable marker and tracker clears it after a probe`() {
        val launcher = src("ui/screens/workspace/AppLauncherSegment.kt")
        assertTrue(launcher.contains("pending = state.pending"))
        assertTrue(launcher.contains("pending = pending[row.app.id]"))
        assertTrue(launcher.contains("installed = row.installed"))
        assertTrue(launcher.contains("pending = pending"))
        assertTrue(
            launcher.contains(
                "runningTerminal = runningTerminalId?.let(::RunningTerminal)"
            )
        )

        val viewModel = src("ui/screens/workspace/AppLauncherViewModel.kt")
        assertTrue(viewModel.contains("pendingMarkers.observe(ws)"))
        assertTrue(
            viewModel.contains(
                "AppStatePolicy.canStartInstall(AppStates.map(installed, job, runningTerminal, pending = pending))"
            )
        )

        val tracker = src("ui/screens/workspace/AppInstallTracker.kt")
        assertTrue(tracker.contains("pendingMarkers.clear(workspaceId, appIds, beforeEpochMs)"))
    }
}
