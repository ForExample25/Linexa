package com.fem.linexa.ui.screens.workspace

import com.fem.linexa.domain.launcher.LauncherApp
import com.fem.linexa.ui.screens.workspace.AppInstallTracker.InstalledState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * the detail page's pure presentation matrix.
 *
 * The screen must never render Unknown as "not installed", must offer a
 * re-measure from Unknown/Interrupted/Failed/Cancelled, and must echo the
 * manager's failure reason instead of inventing one. Those are data rules, so
 * they are tested here without a Compose host.
 */
class AppDetailPresentationTest {

    private fun app(id: String) = LauncherApp(
        id = id,
        name = id.substringAfter(':'),
        description = null,
        iconKey = null,
        category = null,
        launchCommand = null,
        installCommand = null,
        removeCommand = null,
        verificationPackages = emptyList(),
        verificationExecutables = emptyList(),
        launchAsRoot = false
    )

    private fun row(id: String, installed: InstalledState = InstalledState.INSTALLED) =
        AppLauncherViewModel.AppRow(app(id), installed)

    @Test
    fun everyLifecycleStateMapsToExactlyOnePresentationBucket() {
        val cases = listOf(
            AppState.Unknown to AppDetailStatus.CHECKING,
            AppState.NotInstalled to AppDetailStatus.NOT_INSTALLED,
            AppState.Installing(AppState.Phase.QUEUED, canCancel = true) to
                AppDetailStatus.INSTALLING,
            AppState.Verifying to AppDetailStatus.VERIFYING,
            AppState.Installed to AppDetailStatus.INSTALLED,
            AppState.Running("t1") to AppDetailStatus.RUNNING,
            AppState.Updating(AppState.Phase.INSTALLING) to AppDetailStatus.UPDATING,
            AppState.Uninstalling to AppDetailStatus.UNINSTALLING,
            AppState.Failed("boom") to AppDetailStatus.FAILED,
            AppState.Cancelled("stopped") to AppDetailStatus.CANCELLED,
            AppState.Interrupted to AppDetailStatus.INTERRUPTED
        )

        for ((state, expected) in cases) {
            assertEquals("wrong bucket for $state", expected, AppDetailStatus.of(state))
        }
    }

    @Test
    fun onlyUnmeasuredOrFailedStatesOfferRefresh() {
        assertTrue(AppDetailStatus.CHECKING.needsRefresh)
        assertTrue(AppDetailStatus.INTERRUPTED.needsRefresh)
        assertTrue(AppDetailStatus.FAILED.needsRefresh)
        assertTrue(AppDetailStatus.CANCELLED.needsRefresh)

        assertFalse(AppDetailStatus.INSTALLED.needsRefresh)
        assertFalse(AppDetailStatus.NOT_INSTALLED.needsRefresh)
        assertFalse(AppDetailStatus.RUNNING.needsRefresh)
        assertFalse(AppDetailStatus.INSTALLING.needsRefresh)
        assertFalse(AppDetailStatus.VERIFYING.needsRefresh)
        assertFalse(AppDetailStatus.UPDATING.needsRefresh)
        assertFalse(AppDetailStatus.UNINSTALLING.needsRefresh)
    }

    @Test
    fun onlyTerminalFailuresAreFailureBuckets() {
        assertTrue(AppDetailStatus.FAILED.isFailure)
        assertTrue(AppDetailStatus.CANCELLED.isFailure)
        assertFalse(AppDetailStatus.INTERRUPTED.isFailure)
        assertFalse(AppDetailStatus.CHECKING.isFailure)
        assertFalse(AppDetailStatus.INSTALLED.isFailure)
    }

    @Test
    fun theManagerReasonIsEchoedOnlyWhenItExists() {
        assertEquals("boom", AppDetailStatus.messageOf(AppState.Failed("boom")))
        assertEquals("stopped", AppDetailStatus.messageOf(AppState.Cancelled("stopped")))
        assertNull(AppDetailStatus.messageOf(AppState.Failed(null)))
        assertNull(AppDetailStatus.messageOf(AppState.Failed("   ")))
        assertNull(AppDetailStatus.messageOf(AppState.Installed))
        assertNull(AppDetailStatus.messageOf(AppState.Unknown))
    }

    @Test
    fun pageContainersAreDistinct() {
        assertEquals(AppDetailPage.LOADING, AppDetailModel.Loading.page())
        assertEquals(AppDetailPage.CONTENT, AppDetailModel.Found(row("builtin:gimp")).page())
        assertEquals(AppDetailPage.NOT_FOUND, AppDetailModel.NotFound("gone").page())
    }

    @Test
    fun installStateChangesDoNotChangeTheFoundPageKey() {
        val installed = AppDetailModel.Found(row("builtin:gimp", InstalledState.INSTALLED))
        val unknown = AppDetailModel.Found(row("builtin:gimp", InstalledState.UNKNOWN))

        assertEquals(installed.contentKey, unknown.contentKey)
        assertNotEquals(installed.contentKey, AppDetailModel.Loading.contentKey)
        assertNotEquals(
            installed.contentKey,
            AppDetailModel.Found(row("builtin:firefox")).contentKey
        )
        assertNotEquals(
            AppDetailModel.Loading.contentKey,
            AppDetailModel.NotFound("gone").contentKey
        )
    }
}
