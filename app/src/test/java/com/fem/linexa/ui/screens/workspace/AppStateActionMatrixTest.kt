package com.fem.linexa.ui.screens.workspace

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * / — the complete state × action matrix.
 *
 * Every state (the three Updating phases, both Installing phases, and both
 * launch-command variants) must expose exactly one primary action, any
 * secondary actions, an explicit disabled-with-reason map, and an explicit
 * complement of hidden actions. The tests also prove the matrix cannot contain
 * contradictory combinations and that the public predicates, the context menu
 * and the sheet never widen it.
 */
class AppStateActionMatrixTest {

    private val installingQueued =
        AppState.Installing(AppState.Phase.QUEUED, canCancel = true)
    private val installingQueuedWithOutput =
        AppState.Installing(AppState.Phase.QUEUED, canCancel = false)
    private val installingRunning =
        AppState.Installing(AppState.Phase.INSTALLING, canCancel = false)

    private val allStates: List<AppState> = listOf(
        AppState.Unknown,
        AppState.NotInstalled,
        installingQueued,
        installingQueuedWithOutput,
        installingRunning,
        AppState.Verifying,
        AppState.Installed,
        AppState.Running("T1"),
        AppState.Failed("boom"),
        AppState.Cancelled("cancelled"),
        AppState.Interrupted,
        AppState.Updating(AppState.Phase.QUEUED),
        AppState.Updating(AppState.Phase.INSTALLING),
        AppState.Updating(AppState.Phase.VERIFYING),
        AppState.Uninstalling
    )

    /** Every state × launch-command cell, for exhaustive checks. */
    private fun everyCell(
        block: (AppState, Boolean, AppStatePolicy.ActionMatrix) -> Unit
    ) {
        allStates.forEach { state ->
            listOf(false, true).forEach { hasLaunchCommand ->
                block(
                    state,
                    hasLaunchCommand,
                    AppStatePolicy.actions(
                        state = state,
                        hasLaunchCommand = hasLaunchCommand
                    )
                )
            }
        }
    }

    @Test
    fun `every state has one primary action and a complete hidden complement`() {
        everyCell { state, hasLaunchCommand, matrix ->
            val cell = "$state command=$hasLaunchCommand"
            assertTrue("$cell has a primary action", matrix.primary in matrix.visible)
            assertFalse("$cell primary is not hidden", matrix.primary in matrix.hidden)
            assertFalse("$cell primary is not disabled", matrix.primary in matrix.disabled)
            assertEquals(
                "$cell secondary actions are unique",
                matrix.secondary.size,
                matrix.secondary.distinct().size
            )
            assertTrue(
                "$cell visible and hidden are disjoint",
                matrix.visible.toSet().intersect(matrix.hidden).isEmpty()
            )
            assertTrue(
                "$cell disabled actions are visible secondary actions",
                matrix.disabled.keys.all { it in matrix.secondary }
            )
            assertEquals(
                "$cell every action is classified",
                AppStatePolicy.Action.entries.toSet(),
                matrix.visible.toSet() + matrix.hidden
            )
        }
    }

    @Test
    fun `primary actions follow the state semantics`() {
        val expected = mapOf(
            // no measurement means Checking, never a guessed Install.
            AppState.Unknown to AppStatePolicy.Action.CHECKING,
            AppState.NotInstalled to AppStatePolicy.Action.INSTALL,
            installingQueued to AppStatePolicy.Action.VIEW_PROGRESS,
            installingQueuedWithOutput to AppStatePolicy.Action.VIEW_PROGRESS,
            installingRunning to AppStatePolicy.Action.VIEW_PROGRESS,
            AppState.Verifying to AppStatePolicy.Action.VIEW_PROGRESS,
            AppState.Installed to AppStatePolicy.Action.OPEN,
            AppState.Running("T1") to AppStatePolicy.Action.OPEN,
            AppState.Failed("boom") to AppStatePolicy.Action.RETRY,
            AppState.Cancelled(null) to AppStatePolicy.Action.RETRY,
            AppState.Interrupted to AppStatePolicy.Action.CHECKING,
            AppState.Updating(AppState.Phase.QUEUED) to AppStatePolicy.Action.VIEW_PROGRESS,
            AppState.Updating(AppState.Phase.INSTALLING) to AppStatePolicy.Action.VIEW_PROGRESS,
            AppState.Updating(AppState.Phase.VERIFYING) to AppStatePolicy.Action.VIEW_PROGRESS,
            AppState.Uninstalling to AppStatePolicy.Action.VIEW_PROGRESS
        )
        expected.forEach { (state, primary) ->
            assertEquals("primary for $state", primary, AppStatePolicy.actions(state).primary)
        }
    }

    @Test
    fun `secondary actions match the audit table`() {
        assertEquals(
            listOf(AppStatePolicy.Action.VIEW_DETAILS),
            AppStatePolicy.actions(AppState.NotInstalled).secondary
        )
        assertEquals(
            listOf(AppStatePolicy.Action.VIEW_DETAILS),
            AppStatePolicy.actions(AppState.Unknown).secondary
        )
        assertEquals(
            listOf(AppStatePolicy.Action.VIEW_DETAILS, AppStatePolicy.Action.CANCEL),
            AppStatePolicy.actions(installingQueued).secondary
        )
        assertEquals(
            listOf(AppStatePolicy.Action.VIEW_DETAILS),
            AppStatePolicy.actions(installingRunning).secondary
        )
        assertEquals(
            listOf(AppStatePolicy.Action.VIEW_DETAILS, AppStatePolicy.Action.UNINSTALL),
            AppStatePolicy.actions(AppState.Installed).secondary
        )
        assertEquals(
            listOf(AppStatePolicy.Action.VIEW_DETAILS, AppStatePolicy.Action.UNINSTALL),
            AppStatePolicy.actions(AppState.Running("T1")).secondary
        )
        listOf(
            AppState.Verifying,
            AppState.Failed("boom"),
            AppState.Cancelled("cancelled"),
            AppState.Interrupted,
            AppState.Updating(AppState.Phase.INSTALLING),
            AppState.Uninstalling
        ).forEach { state ->
            assertEquals(
                "secondary for $state",
                listOf(AppStatePolicy.Action.VIEW_DETAILS),
                AppStatePolicy.actions(state).secondary
            )
        }
    }

    @Test
    fun `no state can offer contradictory mutating actions`() {
        everyCell { state, hasLaunchCommand, matrix ->
            val cell = "$state command=$hasLaunchCommand"
            val visible = matrix.visible.toSet()
            assertFalse(
                "$cell install and uninstall",
                AppStatePolicy.Action.INSTALL in visible &&
                    AppStatePolicy.Action.UNINSTALL in visible
            )
            assertFalse(
                "$cell retry and uninstall",
                AppStatePolicy.Action.RETRY in visible &&
                    AppStatePolicy.Action.UNINSTALL in visible
            )
            assertFalse(
                "$cell install or retry with open",
                visible.any {
                    it == AppStatePolicy.Action.INSTALL || it == AppStatePolicy.Action.RETRY
                } && AppStatePolicy.Action.OPEN in visible
            )
            if (AppStatePolicy.Action.CANCEL in visible) {
                assertEquals(
                    "$cell cancel only beside progress",
                    AppStatePolicy.Action.VIEW_PROGRESS,
                    matrix.primary
                )
                assertTrue(
                    "$cell cancel only for a cancellable install",
                    state is AppState.Installing && state.canCancel
                )
            }
            if (AppStatePolicy.Action.CHECKING in visible) {
                assertTrue(
                    "$cell checking is the only non-details action",
                    visible.toSet() - AppStatePolicy.Action.VIEW_DETAILS ==
                        setOf(AppStatePolicy.Action.CHECKING)
                )
            }
            if (AppStatePolicy.Action.OPEN in visible) {
                assertTrue("$cell open implies installed", AppStatePolicy.isInstalled(state))
            }
            if (AppStatePolicy.Action.UNINSTALL in visible) {
                assertTrue("$cell uninstall implies installed", AppStatePolicy.isInstalled(state))
            }
            if (AppStatePolicy.Action.UNINSTALL in matrix.disabled) {
                assertEquals(
                    "$cell only Running disables uninstall",
                    AppStatePolicy.DisabledReason.SESSION_RUNNING,
                    matrix.disabled.getValue(AppStatePolicy.Action.UNINSTALL)
                )
                assertTrue("$cell disabled uninstall implies Running", state is AppState.Running)
            }
        }
    }

    @Test
    fun `unmeasured and interrupted apps never offer a mutating action`() {
        listOf(AppState.Unknown, AppState.Interrupted).forEach { state ->
            val matrix = AppStatePolicy.actions(state)
            assertEquals("primary for $state", AppStatePolicy.Action.CHECKING, matrix.primary)
            setOf(
                AppStatePolicy.Action.INSTALL,
                AppStatePolicy.Action.RETRY,
                AppStatePolicy.Action.UNINSTALL,
                AppStatePolicy.Action.OPEN,
                AppStatePolicy.Action.CANCEL
            ).forEach { action ->
                assertFalse("$state must hide $action", action in matrix.visible)
            }
        }
    }

    @Test
    fun `running uninstall stays visible but disabled with the session reason`() {
        val matrix = AppStatePolicy.actions(AppState.Running("T1"))
        assertTrue(
            "the action stays visible so its reason can be read",
            AppStatePolicy.Action.UNINSTALL in matrix.visible
        )
        assertEquals(
            AppStatePolicy.DisabledReason.SESSION_RUNNING,
            matrix.disabledReason(AppStatePolicy.Action.UNINSTALL)
        )
        assertFalse(
            "the disabled action is not actionable",
            matrix.isEnabled(AppStatePolicy.Action.UNINSTALL)
        )
        assertFalse(AppStatePolicy.canUninstall(AppState.Running("T1")))
        // The settled installed state has no session, so the same action is
        // enabled there; disabling must never be a blanket rule.
        assertTrue(AppStatePolicy.actions(AppState.Installed).isEnabled(AppStatePolicy.Action.UNINSTALL))
    }

    @Test
    fun `failed and cancelled retry without masquerading as a first install`() {
        listOf(AppState.Failed("boom"), AppState.Cancelled("cancelled")).forEach { state ->
            val matrix = AppStatePolicy.actions(state)
            assertEquals("primary for $state", AppStatePolicy.Action.RETRY, matrix.primary)
            assertFalse("no fresh install for $state", AppStatePolicy.Action.INSTALL in matrix.visible)
            assertTrue("retry is allowed for $state", AppStatePolicy.canStartInstall(state))
        }
    }

    @Test
    fun `an app without a launch command opens details instead of an empty terminal`() {
        listOf(AppState.Installed, AppState.Running("T1")).forEach { state ->
            val withCommand = AppStatePolicy.actions(state, hasLaunchCommand = true)
            assertEquals(AppStatePolicy.Action.OPEN, withCommand.primary)
            assertTrue(AppStatePolicy.canLaunch(state, hasLaunchCommand = true))

            val withoutCommand = AppStatePolicy.actions(state, hasLaunchCommand = false)
            assertEquals(AppStatePolicy.Action.VIEW_DETAILS, withoutCommand.primary)
            assertFalse(
                "no dead Open for $state",
                AppStatePolicy.Action.OPEN in withoutCommand.visible
            )
            assertTrue(
                "uninstall stays visible for $state",
                AppStatePolicy.Action.UNINSTALL in withoutCommand.visible
            )
            assertEquals(
                "uninstall is enabled exactly when no session runs for $state",
                state !is AppState.Running,
                withoutCommand.isEnabled(AppStatePolicy.Action.UNINSTALL)
            )
            assertFalse(AppStatePolicy.canLaunch(state, hasLaunchCommand = false))
        }
    }

    @Test
    fun `cancel is visible exactly for a safely cancellable queued install`() {
        allStates.forEach { state ->
            val expected = state is AppState.Installing && state.canCancel
            assertEquals(
                "cancel visibility for $state",
                expected,
                AppStatePolicy.Action.CANCEL in AppStatePolicy.actions(state).visible
            )
            assertEquals(
                "cancel actionability for $state",
                expected,
                AppStatePolicy.canCancel(state)
            )
        }
    }

    @Test
    fun `every action is reachable and every hidden action is deliberate`() {
        val seen = allStates.flatMap { AppStatePolicy.actions(it).visible }.toSet()
        assertEquals(AppStatePolicy.Action.entries.toSet(), seen)
        allStates.forEach { state ->
            val matrix = AppStatePolicy.actions(state)
            assertEquals(
                "hidden complement for $state",
                AppStatePolicy.Action.entries.toSet() - matrix.visible.toSet(),
                matrix.hidden
            )
            assertTrue(
                "hidden and disabled never overlap for $state",
                matrix.hidden.intersect(matrix.disabled.keys).isEmpty()
            )
        }
    }

    @Test
    fun `public predicates agree with the matrix`() {
        everyCell { state, hasLaunchCommand, matrix ->
            assertEquals(
                "uninstall for $state",
                matrix.isEnabled(AppStatePolicy.Action.UNINSTALL),
                AppStatePolicy.canUninstall(state)
            )
            assertEquals(
                "cancel for $state",
                matrix.isEnabled(AppStatePolicy.Action.CANCEL),
                AppStatePolicy.canCancel(state)
            )
            assertEquals(
                "launch for $state command=$hasLaunchCommand",
                matrix.isEnabled(AppStatePolicy.Action.OPEN),
                AppStatePolicy.canLaunch(state, hasLaunchCommand)
            )
            assertEquals(
                "install/retry for $state",
                matrix.primary == AppStatePolicy.Action.INSTALL ||
                    matrix.primary == AppStatePolicy.Action.RETRY,
                AppStatePolicy.canStartInstall(state)
            )
        }
    }

    @Test
    fun `the sheet primary action agrees with the matrix`() {
        everyCell { state, hasLaunchCommand, matrix ->
            val sheet = AppStatePolicy.sheetAction(state, hasLaunchCommand)
            val expected = when (matrix.primary) {
                AppStatePolicy.Action.OPEN -> AppStatePolicy.SheetAction.OPEN
                AppStatePolicy.Action.INSTALL -> AppStatePolicy.SheetAction.INSTALL
                AppStatePolicy.Action.RETRY -> AppStatePolicy.SheetAction.RETRY
                AppStatePolicy.Action.CHECKING -> AppStatePolicy.SheetAction.CHECKING
                AppStatePolicy.Action.VIEW_PROGRESS -> AppStatePolicy.SheetAction.PROGRESS
                AppStatePolicy.Action.VIEW_DETAILS -> AppStatePolicy.SheetAction.DETAILS
                AppStatePolicy.Action.CANCEL,
                AppStatePolicy.Action.UNINSTALL -> error("not a sheet primary: $matrix")
            }
            assertEquals(
                "sheet action for $state command=$hasLaunchCommand",
                expected,
                sheet
            )
        }
    }

    @Test
    fun `the launcher menu never widens the matrix`() {
        val actionFor = mapOf(
            LauncherMenuPolicy.Item.LAUNCH to AppStatePolicy.Action.OPEN,
            LauncherMenuPolicy.Item.INSTALL to AppStatePolicy.Action.INSTALL,
            LauncherMenuPolicy.Item.UNINSTALL to AppStatePolicy.Action.UNINSTALL
        )
        allStates.forEach { state ->
            val menu = LauncherMenuPolicy.items(state, pinned = false)
            val matrix = AppStatePolicy.actions(state)
            actionFor.forEach { (item, action) ->
                if (item == LauncherMenuPolicy.Item.INSTALL) {
                    if (item in menu) {
                        assertTrue(
                            "menu install for $state must be a first install or retry",
                            matrix.primary == AppStatePolicy.Action.INSTALL ||
                                matrix.primary == AppStatePolicy.Action.RETRY
                        )
                    }
                } else if (item in menu) {
                    assertTrue(
                        "menu ${item.name} for $state must be visible in the matrix",
                        action in matrix.visible
                    )
                }
            }
            if (LauncherMenuPolicy.Item.VIEW_PROGRESS in menu) {
                assertEquals(
                    "menu progress for $state",
                    AppStatePolicy.Action.VIEW_PROGRESS,
                    matrix.primary
                )
                assertEquals(
                    "progress-only menu for $state",
                    listOf(LauncherMenuPolicy.Item.VIEW_PROGRESS),
                    menu
                )
            }
            if (LauncherMenuPolicy.Item.UNINSTALL in menu) {
                assertEquals(
                    "menu uninstall actionability for $state",
                    matrix.isEnabled(AppStatePolicy.Action.UNINSTALL),
                    state !is AppState.Running
                )
            }
        }
    }

    @Test
    fun `all updating phases share one progress matrix`() {
        val matrices = AppState.Phase.entries.map {
            AppStatePolicy.actions(AppState.Updating(it))
        }.toSet()
        assertEquals(1, matrices.size)
    }
}
