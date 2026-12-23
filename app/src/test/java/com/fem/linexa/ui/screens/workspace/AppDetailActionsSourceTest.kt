package com.fem.linexa.ui.screens.workspace

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 *  source pins — one action matrix, every surface.
 *
 * These pins guard the wiring that a JVM matrix test cannot see:
 *
 *  - the details page renders `AppStatePolicy.actions` instead of a second,
 *    hand-written CTA list;
 *  - Uninstall stays a two-step action and the disabled reason is localized;
 *  - progress is indeterminate and shows the manager's last line, never a
 *    fabricated percentage;
 *  - the context menu disables (does not silently drop) Uninstall under a live
 *    session, using the same reason;
 *  - the sheet derives its primary from the matrix, probes an unmeasured app,
 *    and has no dead disabled Install button;
 *  - tapping a running tile focuses the live session rather than spawning a
 *    second one.
 */
class AppDetailActionsSourceTest {

    private lateinit var root: File

    @Before
    fun locate() {
        val marker = "src/main/java/com/fem/linexa/ui/screens/workspace/AppDetailScreen.kt"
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

    private fun src(path: String) =
        File(root, "src/main/java/com/fem/linexa/$path").readText()

    private fun detail() = src("ui/screens/workspace/AppDetailScreen.kt")
    private fun launcher() = src("ui/screens/workspace/AppLauncherSegment.kt")
    private fun haven() = src("ui/components/haven/HavenSurfaces.kt")

    @Test
    fun theDetailsPageRendersThePolicyMatrixInsteadOfItsOwnRules() {
        val source = detail()
        assertTrue(source.contains("AppStatePolicy.actions("))
        assertTrue(source.contains("matrix.primary"))
        assertTrue(source.contains("matrix.secondary"))
        assertTrue(source.contains("matrix.isEnabled("))
        assertTrue(source.contains("matrix.disabledReason("))
        assertTrue(source.contains("disabledReasonText("))
        assertTrue(
            "the current page is already Details; the redundant entry is dropped",
            source.contains("filter { it != AppStatePolicy.Action.VIEW_DETAILS }")
        )
    }

    @Test
    fun everyPrimaryLifecycleActionHasOneControl() {
        val source = detail()
        assertTrue(source.contains("AppStatePolicy.Action.INSTALL"))
        assertTrue(source.contains("AppStatePolicy.Action.RETRY"))
        assertTrue(source.contains("R.string.common_retry"))
        assertTrue(source.contains("R.string.launcher_sheet_install_button"))
        assertTrue(source.contains("AppStatePolicy.Action.OPEN"))
        assertTrue(source.contains("R.string.app_detail_open_session"))
        assertTrue(source.contains("onOpenSession(state.terminalId)"))
        assertTrue(source.contains("R.string.launcher_sheet_open_button"))
        assertTrue(source.contains("launcherViewModel.install("))
        assertTrue(source.contains("launcherViewModel.launch("))
        assertTrue(source.contains("launcherViewModel.uninstall("))
        assertTrue(source.contains("launcherViewModel.cancelJob("))
        // No action may be invented by the screen's own state checks.
        assertFalse(source.contains("if (status == AppDetailStatus.INSTALLED) HButton"))
        assertFalse(source.contains("appState is AppState.Installed -> HButton"))
    }

    @Test
    fun uninstallIsATwoStepDangerousAction() {
        val source = detail()
        assertTrue(source.contains("var confirmUninstall"))
        assertTrue(source.contains("confirmUninstall = true"))
        assertTrue(source.contains("HDialog("))
        assertTrue(source.contains("R.string.launcher_uninstall_title"))
        assertTrue(source.contains("R.string.launcher_uninstall_action"))
        assertTrue(source.contains("HavenButtonVariant.DANGER"))
        assertTrue(source.contains("R.string.common_cancel"))
    }

    @Test
    fun theDisabledReasonIsReadableAndLocalized() {
        assertTrue(
            "the reason text is resolved from a resource, not a hard-coded sentence",
            launcher().contains("R.string.app_detail_uninstall_running_reason")
        )
        assertTrue(launcher().contains("@Composable\ninternal fun disabledReasonText("))
        for (locale in listOf("values", "values-fa", "values-hi", "values-ru", "values-zh")) {
            val strings = File(root, "src/main/res/$locale/strings.xml").readText()
            assertTrue(
                "$locale is missing app_detail_uninstall_running_reason",
                strings.contains("name=\"app_detail_uninstall_running_reason\"")
            )
        }
    }

    @Test
    fun progressIsIndeterminateAndShowsTheManagersLastLine() {
        val source = detail()
        assertTrue(source.contains("HProgress("))
        assertTrue(source.contains("fraction = null"))
        assertTrue(source.contains("job?.output"))
        assertTrue(source.contains("lastOrNull"))
        assertTrue(source.contains("R.string.app_detail_progress_waiting"))
        assertFalse(
            "apt/npm do not report a real fraction, so none may be rendered",
            source.contains("fraction = 0.")
        )
    }

    @Test
    fun theContextMenuDisablesUninstallWithTheSameReason() {
        val source = launcher()
        assertTrue(source.contains("val actionMatrix = AppStatePolicy.actions("))
        assertTrue(source.contains("uninstallDisabledReason"))
        assertTrue(source.contains("enabled = uninstallDisabledReason == null"))
        assertTrue(source.contains("description = uninstallDisabledReason?.let"))
        assertTrue(source.contains("disabledReasonText(it)"))
        // Disabled actions cannot be invoked through the TalkBack action list.
        assertTrue(source.contains("filterNot { item ->"))
        assertTrue(source.contains("item == LauncherMenuPolicy.Item.UNINSTALL"))
        // The Haven row actually honours the flag and mutes the label.
        assertTrue(haven().contains("val enabled: Boolean = true"))
        assertTrue(haven().contains(".clickable(enabled = item.enabled)"))
        assertTrue(haven().contains("!item.enabled -> h.muted"))
    }

    @Test
    fun theSheetUsesTheMatrixAndNeverShowsADeadInstallButton() {
        val source = launcher()
        assertTrue(source.contains("AppStatePolicy.sheetAction("))
        assertTrue(source.contains("hasLaunchCommand = AppStatePolicy.hasLaunchCommand(app)"))
        assertTrue(source.contains("AppStatePolicy.SheetAction.RETRY"))
        assertTrue(source.contains("AppStatePolicy.SheetAction.CHECKING"))
        assertTrue(source.contains("onRefreshStatus"))
        assertTrue(source.contains("R.string.app_detail_refresh_status"))
        assertTrue(source.contains("R.string.launcher_sheet_checking"))
        assertFalse(
            "Checking must not render a disabled Install as its primary",
            source.contains("enabled = action == AppStatePolicy.SheetAction.INSTALL")
        )
    }

    @Test
    fun tappingARunningTileFocusesTheLiveSession() {
        val source = launcher()
        assertTrue(source.contains("if (appState is AppState.Running)"))
        assertTrue(source.contains("onOpenTerminal("))
        assertTrue(source.contains("appState.terminalId"))
        assertTrue(
            "the Running branch must run before the installed/launch branch",
            source.indexOf("if (appState is AppState.Running)") <
                source.indexOf("} else if (appState != null && AppStatePolicy.isInstalled(appState))")
        )
    }
}
