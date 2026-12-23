package com.fem.linexa.ui.screens.workspace

import com.fem.linexa.domain.launcher.LauncherApp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * the complete state × action matrix.
 *
 * Every action the launcher can offer (Open, Install, Cancel, Uninstall,
 * progress, menu) is decided from [AppState] by [AppStatePolicy]. These tests
 * pin each cell, plus the cross-cutting invariants that make contradictory
 * combinations impossible.
 */
class AppStatePolicyTest {

    private fun app(launchCommand: String? = "python3") = LauncherApp(
        id = "builtin:python",
        name = "Python",
        description = null,
        iconKey = null,
        category = null,
        launchCommand = launchCommand,
        installCommand = "apt-get install -y python3",
        removeCommand = "apt-get remove -y python3",
        verificationPackages = listOf("python3"),
        verificationExecutables = emptyList(),
        launchAsRoot = false
    )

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

    @Test
    fun `tile status maps every state to its honest label`() {
        val expected = mapOf(
            AppState.Unknown to AppStatePolicy.TileStatus.UNKNOWN,
            AppState.NotInstalled to AppStatePolicy.TileStatus.NOT_INSTALLED,
            installingQueued to AppStatePolicy.TileStatus.INSTALLING,
            installingRunning to AppStatePolicy.TileStatus.INSTALLING,
            AppState.Verifying to AppStatePolicy.TileStatus.VERIFYING,
            AppState.Installed to AppStatePolicy.TileStatus.INSTALLED,
            AppState.Running("T1") to AppStatePolicy.TileStatus.RUNNING,
            AppState.Failed("boom") to AppStatePolicy.TileStatus.FAILED,
            AppState.Cancelled(null) to AppStatePolicy.TileStatus.CANCELLED,
            AppState.Interrupted to AppStatePolicy.TileStatus.INTERRUPTED,
            AppState.Updating(AppState.Phase.INSTALLING) to AppStatePolicy.TileStatus.UPDATING,
            AppState.Uninstalling to AppStatePolicy.TileStatus.REMOVING
        )
        expected.forEach { (state, status) ->
            assertEquals("tile status for $state", status, AppStatePolicy.tileStatus(state))
        }
    }

    @Test
    fun `only installed and running count as installed`() {
        allStates.forEach { state ->
            val expected = state is AppState.Installed || state is AppState.Running
            assertEquals("isInstalled for $state", expected, AppStatePolicy.isInstalled(state))
        }
    }

    @Test
    fun `install is allowed only from a settled not-installed state`() {
        // Unknown/Interrupted mean "not measured", not "not installed".
        // They reconcile first; only a measured absence or a terminal failure
        // may start (or retry) a package operation.
        val allowed = setOf(
            AppState.NotInstalled,
            AppState.Failed(null),
            AppState.Cancelled(null)
        )
        allStates.forEach { state ->
            val expected = when (state) {
                is AppState.Failed -> true
                is AppState.Cancelled -> true
                else -> state in allowed
            }
            assertEquals("canStartInstall for $state", expected, AppStatePolicy.canStartInstall(state))
        }
        assertFalse(
            "an unmeasured app is never assumed installable",
            AppStatePolicy.canStartInstall(AppState.Unknown)
        )
    }

    @Test
    fun `an installed or running app never starts a second install`() {
        assertFalse(AppStatePolicy.canStartInstall(AppState.Installed))
        assertFalse(AppStatePolicy.canStartInstall(AppState.Running("T1")))
        assertFalse(AppStatePolicy.canStartInstall(installingRunning))
        assertFalse(AppStatePolicy.canStartInstall(AppState.Verifying))
        assertFalse(AppStatePolicy.canStartInstall(AppState.Uninstalling))
        assertFalse(AppStatePolicy.canStartInstall(AppState.Updating(AppState.Phase.QUEUED)))
        assertFalse(AppStatePolicy.canStartInstall(AppState.Interrupted))
    }

    @Test
    fun `the sheet action matrix has exactly one action per state`() {
        val expected = mapOf(
            // an unmeasured app reconciles; it is never guessed as
            // installable just because no probe happens to be in flight.
            AppState.Unknown to AppStatePolicy.SheetAction.CHECKING,
            AppState.NotInstalled to AppStatePolicy.SheetAction.INSTALL,
            AppState.Failed("boom") to AppStatePolicy.SheetAction.RETRY,
            AppState.Cancelled(null) to AppStatePolicy.SheetAction.RETRY,
            AppState.Installed to AppStatePolicy.SheetAction.OPEN,
            AppState.Running("T1") to AppStatePolicy.SheetAction.OPEN,
            installingQueued to AppStatePolicy.SheetAction.PROGRESS,
            installingRunning to AppStatePolicy.SheetAction.PROGRESS,
            AppState.Verifying to AppStatePolicy.SheetAction.PROGRESS,
            AppState.Uninstalling to AppStatePolicy.SheetAction.PROGRESS,
            AppState.Updating(AppState.Phase.INSTALLING) to AppStatePolicy.SheetAction.PROGRESS,
            AppState.Interrupted to AppStatePolicy.SheetAction.CHECKING
        )
        expected.forEach { (state, action) ->
            assertEquals("sheet action for $state", action, AppStatePolicy.sheetAction(state))
        }
        assertEquals(
            "a commandless installed app's sheet primary is Details",
            AppStatePolicy.SheetAction.DETAILS,
            AppStatePolicy.sheetAction(AppState.Installed, hasLaunchCommand = false)
        )
    }

    @Test
    fun `cancel is offered only while a queued install has no output`() {
        assertTrue(AppStatePolicy.canCancel(installingQueued))
        assertFalse(AppStatePolicy.canCancel(installingQueuedWithOutput))
        assertFalse(AppStatePolicy.canCancel(installingRunning))
        assertFalse(AppStatePolicy.canCancel(AppState.Verifying))
        assertFalse(AppStatePolicy.canCancel(AppState.Uninstalling))
        assertFalse(AppStatePolicy.canCancel(AppState.Updating(AppState.Phase.QUEUED)))
        assertFalse(AppStatePolicy.canCancel(AppState.Installed))
        assertFalse(AppStatePolicy.canCancel(AppState.Interrupted))
    }

    @Test
    fun `progress is shown only while the state can still change`() {
        val progressStates = setOf(
            AppState.Installing(AppState.Phase.QUEUED, canCancel = true),
            AppState.Installing(AppState.Phase.QUEUED, canCancel = false),
            AppState.Installing(AppState.Phase.INSTALLING, canCancel = false),
            AppState.Verifying,
            AppState.Uninstalling,
            AppState.Updating(AppState.Phase.QUEUED),
            AppState.Updating(AppState.Phase.INSTALLING),
            AppState.Updating(AppState.Phase.VERIFYING)
        )
        allStates.forEach { state ->
            assertEquals(
                "showsProgress for $state",
                state in progressStates,
                AppStatePolicy.showsProgress(state)
            )
        }
    }

    @Test
    fun `uninstall is actionable only for a present app with no live session`() {
        assertTrue(AppStatePolicy.canUninstall(AppState.Installed))
        // Running keeps the action visible with "Close the session
        // first", but it is not actionable.
        assertFalse(
            "a live session blocks uninstall",
            AppStatePolicy.canUninstall(AppState.Running("T1"))
        )
        val running = AppStatePolicy.actions(AppState.Running("T1"))
        assertTrue(
            "the blocked action stays visible for its reason",
            AppStatePolicy.Action.UNINSTALL in running.visible
        )
        assertEquals(
            "the blocked action owns the reason",
            AppStatePolicy.DisabledReason.SESSION_RUNNING,
            running.disabledReason(AppStatePolicy.Action.UNINSTALL)
        )
        allStates.filterNot { it is AppState.Installed }.forEach { state ->
            assertFalse("uninstall for $state", AppStatePolicy.canUninstall(state))
        }
    }

    @Test
    fun `launch requires an installed app with a real command`() {
        assertTrue(AppStatePolicy.canLaunch(AppState.Installed, hasLaunchCommand = true))
        assertTrue(AppStatePolicy.canLaunch(AppState.Running("T1"), hasLaunchCommand = true))
        assertFalse(AppStatePolicy.canLaunch(AppState.Installed, hasLaunchCommand = false))
        assertFalse(AppStatePolicy.canLaunch(AppState.NotInstalled, hasLaunchCommand = true))
        assertFalse(AppStatePolicy.canLaunch(AppState.Interrupted, hasLaunchCommand = true))
        assertFalse(AppStatePolicy.canLaunch(AppState.Installing(AppState.Phase.INSTALLING, false), true))
    }

    @Test
    fun `a blank or absent launch command is not launchable`() {
        assertTrue(AppStatePolicy.hasLaunchCommand(app("python3")))
        assertFalse(AppStatePolicy.hasLaunchCommand(app("   ")))
        assertFalse(AppStatePolicy.hasLaunchCommand(app(null)))
    }

    @Test
    fun `the full matrix cannot offer contradictory actions`() {
        allStates.forEach { state ->
            val installed = AppStatePolicy.isInstalled(state)
            val installable = AppStatePolicy.canStartInstall(state)
            val progress = AppStatePolicy.showsProgress(state)
            val action = AppStatePolicy.sheetAction(state)

            assertEquals("Open iff installed for $state", installed, action == AppStatePolicy.SheetAction.OPEN)
            assertEquals("progress iff the sheet progresses for $state", progress, action == AppStatePolicy.SheetAction.PROGRESS)
            assertFalse("installed and installable are exclusive for $state", installed && installable)
            assertFalse("progress and installable are exclusive for $state", progress && installable)
            assertFalse("installed and progress are exclusive for $state", installed && progress)
            if (state is AppState.Installed) {
                assertTrue("a settled installed app can be uninstalled: $state", AppStatePolicy.canUninstall(state))
            }
            if (state is AppState.Running) {
                assertFalse("a running app's uninstall is disabled: $state", AppStatePolicy.canUninstall(state))
            }
            if (progress) {
                assertFalse("an in-flight state is not uninstallable: $state", AppStatePolicy.canUninstall(state))
            }
        }
    }

    @Test
    fun `interrupted never offers a mutating action before reconciliation`() {
        assertFalse(AppStatePolicy.canStartInstall(AppState.Interrupted))
        assertFalse(AppStatePolicy.canUninstall(AppState.Interrupted))
        assertFalse(AppStatePolicy.canCancel(AppState.Interrupted))
        assertFalse(AppStatePolicy.showsProgress(AppState.Interrupted))
        assertFalse(AppStatePolicy.isInstalled(AppState.Interrupted))
        assertEquals(
            AppStatePolicy.SheetAction.CHECKING,
            AppStatePolicy.sheetAction(AppState.Interrupted)
        )
    }

    @Test
    fun `updating is progress without an install or cancel affordance`() {
        val updating = AppState.Updating(AppState.Phase.INSTALLING)
        assertTrue(AppStatePolicy.showsProgress(updating))
        assertFalse(AppStatePolicy.canStartInstall(updating))
        assertFalse(AppStatePolicy.canCancel(updating))
        assertFalse(AppStatePolicy.canUninstall(updating))
        assertEquals(AppStatePolicy.TileStatus.UPDATING, AppStatePolicy.tileStatus(updating))
    }

    @Test
    fun `cancel matrix covers every state and never widens past a queued clean install`() {
        // Cancel is a UI decision made from AppState alone. The only
        // true cell is a QUEUED install whose mapper still allows it; every
        // other state -- including INSTALLING with no output yet -- stays
        // non-cancellable so the label can never promise a coordinator refusal.
        allStates.forEach { state ->
            val expected = state is AppState.Installing && state.canCancel
            assertEquals("canCancel for $state", expected, AppStatePolicy.canCancel(state))
            if (!(state is AppState.Installing && state.canCancel)) {
                assertFalse("no non-queued state may cancel: $state", AppStatePolicy.canCancel(state))
            }
        }
    }
}
