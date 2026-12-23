package com.fem.linexa.ui.screens.workspace

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 *  source pins — Cancel is decided from [AppState], never from a raw
 * [com.fem.linexa.service.installer.AppInstallCoordinator.JobState].
 *
 * The mapper is the only place allowed to turn `job.output` into
 * `Installing.canCancel`; the sheet then trusts that value through
 * [AppStatePolicy.canCancel]. A remaining `job.output` read may only render a
 * log tail, never gate the button.
 *
 * Compose behavior on a device is still covered by the task's pending device
 * acceptance; these pins guard the wiring that makes it testable on the JVM.
 */
class AppStateCancelSourceTest {

    private lateinit var root: File

    @Before
    fun locate() {
        val marker = "src/main/java/com/fem/linexa/ui/screens/workspace/WorkspaceScreen.kt"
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
    fun theInstallSheetReadsTheCancelDecisionFromTheCombinedState() {
        val launcher = src("ui/screens/workspace/AppLauncherSegment.kt")

        assertTrue(
            "the sheet must ask the state policy",
            launcher.contains("val canCancelInstall = AppStatePolicy.canCancel(appState)")
        )
        assertTrue(
            "Cancel must invoke the cancel command, while Close dismisses",
            launcher.contains("onClick = if (canCancelInstall) onCancelJob else onDismiss")
        )

        val decision = launcher
            .substringAfter("val canCancelInstall")
            .substringBefore("val statusText")
        assertFalse(
            "cancel must not be re-derived from raw job output",
            decision.contains("job.output") || decision.contains("output.isBlank")
        )
    }

    @Test
    fun theMapperIsTheOnlyLayerThatTurnsOutputIntoCancellability() {
        val state = src("ui/screens/workspace/AppState.kt")

        assertTrue(
            "a queued, silent install keeps the mapper's cancel flag",
            state.contains("canCancel = job.output.isBlank()")
        )
        assertTrue(
            "once the install is running the mapper withdraws cancel",
            state.contains("canCancel = false")
        )
    }

    @Test
    fun theCoordinatorStillRefusesToCancelAfterOutput() {
        val coordinator = src("service/installer/AppInstallCoordinator.kt")

        // The policy is a UI rule; the coordinator is the safety boundary and
        // must keep its own active-job + blank-output check (acceptance).
        assertTrue(coordinator.contains("if (!state.isActive) return false"))
        assertTrue(coordinator.contains("if (state.output.isNotBlank()) return false"))
    }
}
