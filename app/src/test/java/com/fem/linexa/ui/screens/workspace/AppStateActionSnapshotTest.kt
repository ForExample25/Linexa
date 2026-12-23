package com.fem.linexa.ui.screens.workspace

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * an exact-text snapshot of every row in the state × action matrix.
 *
 * The matrix tests prove invariants; this snapshot proves the *content* did
 * not drift while those invariants stayed true. Each line is the deterministic
 * rendering of primary, secondary, disabled-with-reason, hidden and the sheet
 * primary, so adding, moving or silently disabling an action changes a line
 * and fails the test. Updating a line is a deliberate review of the UX audit.
 */
class AppStateActionSnapshotTest {

    private data class Case(
        val label: String,
        val state: AppState,
        val hasLaunchCommand: Boolean = true,
        val expected: String
    )

    private fun snapshot(state: AppState, hasLaunchCommand: Boolean): String {
        val matrix = AppStatePolicy.actions(state, hasLaunchCommand)
        val disabled = matrix.disabled.entries.joinToString(",") { "${it.key}=${it.value}" }
        return buildString {
            append(matrix.primary)
            append(" | ")
            append(matrix.secondary.joinToString(","))
            append(" | disabled=[")
            append(disabled)
            append("] | hidden=[")
            append(matrix.hidden.joinToString(","))
            append("] | sheet=")
            append(AppStatePolicy.sheetAction(state, hasLaunchCommand))
        }
    }

    @Test
    fun `every matrix row matches its audited snapshot`() {
        val queued = AppState.Installing(AppState.Phase.QUEUED, canCancel = true)
        val queuedWithOutput = AppState.Installing(AppState.Phase.QUEUED, canCancel = false)
        val installing = AppState.Installing(AppState.Phase.INSTALLING, canCancel = false)
        val retryHidden = "hidden=[CHECKING,OPEN,INSTALL,CANCEL,UNINSTALL,VIEW_PROGRESS]"
        val progressHidden =
            "hidden=[CHECKING,OPEN,INSTALL,RETRY,CANCEL,UNINSTALL]"

        val cases = listOf(
            Case(
                "Unknown",
                AppState.Unknown,
                expected = "CHECKING | VIEW_DETAILS | disabled=[] | " +
                    "hidden=[OPEN,INSTALL,RETRY,CANCEL,UNINSTALL,VIEW_PROGRESS] | " +
                    "sheet=CHECKING"
            ),
            Case(
                "NotInstalled",
                AppState.NotInstalled,
                expected = "INSTALL | VIEW_DETAILS | disabled=[] | " +
                    "hidden=[CHECKING,OPEN,RETRY,CANCEL,UNINSTALL,VIEW_PROGRESS] | " +
                    "sheet=INSTALL"
            ),
            Case(
                "Installing queued cancellable",
                queued,
                expected = "VIEW_PROGRESS | VIEW_DETAILS,CANCEL | disabled=[] | " +
                    "hidden=[CHECKING,OPEN,INSTALL,RETRY,UNINSTALL] | sheet=PROGRESS"
            ),
            Case(
                "Installing queued after output",
                queuedWithOutput,
                expected = "VIEW_PROGRESS | VIEW_DETAILS | disabled=[] | $progressHidden | " +
                    "sheet=PROGRESS"
            ),
            Case(
                "Installing running",
                installing,
                expected = "VIEW_PROGRESS | VIEW_DETAILS | disabled=[] | $progressHidden | " +
                    "sheet=PROGRESS"
            ),
            Case(
                "Verifying",
                AppState.Verifying,
                expected = "VIEW_PROGRESS | VIEW_DETAILS | disabled=[] | $progressHidden | " +
                    "sheet=PROGRESS"
            ),
            Case(
                "Installed",
                AppState.Installed,
                expected = "OPEN | VIEW_DETAILS,UNINSTALL | disabled=[] | " +
                    "hidden=[CHECKING,INSTALL,RETRY,CANCEL,VIEW_PROGRESS] | sheet=OPEN"
            ),
            Case(
                "Running",
                AppState.Running("T1"),
                expected = "OPEN | VIEW_DETAILS,UNINSTALL | " +
                    "disabled=[UNINSTALL=SESSION_RUNNING] | " +
                    "hidden=[CHECKING,INSTALL,RETRY,CANCEL,VIEW_PROGRESS] | sheet=OPEN"
            ),
            Case(
                "Failed",
                AppState.Failed("boom"),
                expected = "RETRY | VIEW_DETAILS | disabled=[] | $retryHidden | sheet=RETRY"
            ),
            Case(
                "Cancelled",
                AppState.Cancelled("cancelled"),
                expected = "RETRY | VIEW_DETAILS | disabled=[] | $retryHidden | sheet=RETRY"
            ),
            Case(
                "Interrupted",
                AppState.Interrupted,
                expected = "CHECKING | VIEW_DETAILS | disabled=[] | " +
                    "hidden=[OPEN,INSTALL,RETRY,CANCEL,UNINSTALL,VIEW_PROGRESS] | " +
                    "sheet=CHECKING"
            ),
            Case(
                "Updating queued",
                AppState.Updating(AppState.Phase.QUEUED),
                expected = "VIEW_PROGRESS | VIEW_DETAILS | disabled=[] | $progressHidden | " +
                    "sheet=PROGRESS"
            ),
            Case(
                "Updating installing",
                AppState.Updating(AppState.Phase.INSTALLING),
                expected = "VIEW_PROGRESS | VIEW_DETAILS | disabled=[] | $progressHidden | " +
                    "sheet=PROGRESS"
            ),
            Case(
                "Updating verifying",
                AppState.Updating(AppState.Phase.VERIFYING),
                expected = "VIEW_PROGRESS | VIEW_DETAILS | disabled=[] | $progressHidden | " +
                    "sheet=PROGRESS"
            ),
            Case(
                "Uninstalling",
                AppState.Uninstalling,
                expected = "VIEW_PROGRESS | VIEW_DETAILS | disabled=[] | $progressHidden | " +
                    "sheet=PROGRESS"
            ),
            Case(
                "Installed without a launch command",
                AppState.Installed,
                hasLaunchCommand = false,
                expected = "VIEW_DETAILS | UNINSTALL | disabled=[] | " +
                    "hidden=[CHECKING,OPEN,INSTALL,RETRY,CANCEL,VIEW_PROGRESS] | " +
                    "sheet=DETAILS"
            ),
            Case(
                "Running without a launch command",
                AppState.Running("T1"),
                hasLaunchCommand = false,
                expected = "VIEW_DETAILS | UNINSTALL | " +
                    "disabled=[UNINSTALL=SESSION_RUNNING] | " +
                    "hidden=[CHECKING,OPEN,INSTALL,RETRY,CANCEL,VIEW_PROGRESS] | " +
                    "sheet=DETAILS"
            )
        )

        cases.forEach { case ->
            assertEquals(
                "matrix snapshot for ${case.label}",
                case.expected,
                snapshot(case.state, case.hasLaunchCommand)
            )
        }
    }
}
