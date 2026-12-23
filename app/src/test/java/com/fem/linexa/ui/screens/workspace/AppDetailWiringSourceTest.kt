package com.fem.linexa.ui.screens.workspace

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * 2026-12 source pins — the retired App details page and the sheet that
 * replaces it.
 *
 * The full details destination is no longer part of the product: the
 * launcher's bottom sheet carries the app's identity, description, measured
 * install state, measured installed version and its one lifecycle action.
 * These pins guard the wiring that a JVM matrix test cannot see:
 *
 *  - nothing navigates to the retired route, and the route drains rather than
 *    rendering the page if a back stack restored from an older build still
 *    contains it;
 *  - the context menu's "View details" entry opens the same measured-state
 *    sheet as Install/View progress, so no entry point reaches the page;
 *  - the sheet has no second "Details" button and only shows a version it can
 *    measure — never a catalog guess;
 *  - the preserved page source still compiles for a later return.
 */
class AppDetailWiringSourceTest {

    private lateinit var root: File

    @Before
    fun locate() {
        val marker = "src/main/java/com/fem/linexa/ui/screens/workspace/WorkspaceNavGraph.kt"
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

    private fun src(p: String) = File(root, "src/main/java/com/fem/linexa/$p").readText()

    private fun navGraph() = src("ui/screens/workspace/WorkspaceNavGraph.kt")
    private fun screen() = src("ui/screens/workspace/WorkspaceScreen.kt")
    private fun launcher() = src("ui/screens/workspace/AppLauncherSegment.kt")
    private fun detail() = src("ui/screens/workspace/AppDetailScreen.kt")

    @Test
    fun theRetiredRouteIsDrainedAndNeverRendered() {
        val nav = navGraph()
        assertTrue(nav.contains("const val APP_DETAIL_ARG = \"appId\""))
        assertTrue(nav.contains("const val APP_DETAIL = \"app/{\$APP_DETAIL_ARG}\""))
        assertFalse(
            "nothing may build a details route any more",
            nav.contains("fun appDetail(appId: String)")
        )
        assertFalse(
            "the details page must not be rendered by the graph",
            nav.contains("AppDetailScreen(")
        )
        val block = nav
            .substringAfter("route = WorkspaceRoutes.APP_DETAIL")
            .substringBefore("composable(WorkspaceRoutes.DESKTOP)")
        assertTrue(
            "a restored legacy entry must drain instead of failing",
            block.contains("navController.popBackStack()")
        )
        assertFalse(
            "the drain destination must not resolve a launcher ViewModel",
            block.contains("AppLauncherViewModel")
        )
    }

    @Test
    fun everyDetailsEntryPointOpensTheMeasuredStateSheet() {
        val screen = screen()
        assertFalse(
            "the screen no longer owns an app-details destination",
            screen.contains("onOpenAppDetails")
        )

        val launcher = launcher()
        assertFalse(
            "the segment no longer reports a navigation intent",
            launcher.contains("onOpenAppDetails")
        )
        assertTrue(
            "the installed menu's Details entry opens the sheet, not a page",
            launcher.contains("onViewDetails = { installTarget = it.id }")
        )
        assertTrue(
            "Install/View progress opens the same sheet",
            launcher.contains("onOpenSheet = { installTarget = it.id }")
        )
        assertTrue(
            launcher.contains("LauncherMenuPolicy.Item.VIEW_DETAILS -> onViewDetails()")
        )
        assertTrue(
            launcher.contains("LauncherMenuPolicy.Item.INSTALL,") &&
                launcher.contains("LauncherMenuPolicy.Item.VIEW_PROGRESS -> onOpenSheet()")
        )
        assertTrue(
            "a tile tap still launches; the sheet is a separate entry point",
            launcher.contains("onClick = { onLaunch(row.app) }")
        )
    }

    @Test
    fun theSheetHasNoSecondDetailsButton() {
        val launcher = launcher()
        assertFalse(
            "the retired page's Details button must not remain in the sheet",
            launcher.contains("onDetails")
        )
        assertFalse(launcher.contains("R.string.app_detail_open,"))
        assertTrue(
            "the sheet still derives its primary from the one policy matrix",
            launcher.contains("AppStatePolicy.sheetAction(")
        )
    }

    @Test
    fun theSheetShowsOnlyAMeasuredInstalledVersion() {
        val launcher = launcher()
        assertTrue(
            "the version row exists only behind the measured-installed gate",
            launcher.contains("if (installed) {")
        )
        assertTrue(launcher.contains("AppVersionLine("))
        assertTrue(
            "a coordinator measurement wins over a second probe",
            launcher.contains("reportedVersion = job?.versionAfter?.toString()")
        )
        assertTrue(
            "the probe is the same verifier the retired page used",
            launcher.contains("launcherViewModel.measureInstalledVersion(installRow.app)")
        )
        assertTrue(launcher.contains("R.string.app_detail_metadata_version)"))
        assertTrue(launcher.contains("R.string.app_detail_metadata_version_measuring"))
        assertTrue(launcher.contains("R.string.app_detail_metadata_version_unknown"))
    }

    @Test
    fun theRetiredPageSourceIsKeptForALaterReturn() {
        val detail = detail()
        assertTrue(detail.contains("AppDetailModel.resolve(appId, state)"))
        assertTrue(detail.contains("AppDetailModel.Loading"))
        assertTrue(detail.contains("is AppDetailModel.NotFound"))
        assertTrue(detail.contains("R.string.app_detail_not_found_title"))
    }

    @Test
    fun theCatalogIsSharedThroughOneIdempotentAttach() {
        val screen = screen()
        assertTrue(
            "the Apps tab must use the same attach/resolve helper",
            screen.contains("launcherViewModel.attachWorkspace(workspace, binder)")
        )
        assertFalse(
            "the duplicate QuickDistroKeys resolution must not return to the screen",
            screen.contains("launcherViewModel.setDistro(")
        )
        val viewModel = src("ui/screens/workspace/AppLauncherViewModel.kt")
        assertTrue(viewModel.contains("fun attachWorkspace(workspace: Workspace, runtimeBinder: RuntimeBinder)"))
        assertTrue(viewModel.contains("if (!_state.value.catalogReady) reloadApps()"))
        assertTrue(viewModel.contains("catalogReady = true"))
    }

    @Test
    fun everyLocaleDefinesTheDetailStrings() {
        val keys = listOf(
            "app_detail_title",
            "app_detail_open",
            "app_detail_loading",
            "app_detail_not_found_title",
            "app_detail_not_found_message",
            "app_detail_overview",
            "app_detail_no_description",
            "app_detail_checking",
            "app_detail_checking_hint",
            "app_detail_refresh_status",
            "app_detail_actions",
            "app_detail_open_session",
            "app_detail_progress_waiting",
            "app_detail_uninstall_running_reason",
            "app_detail_failed_title",
            "app_detail_failed_hint",
            "app_detail_interrupted_title",
            "app_detail_interrupted_message"
        )
        for (locale in listOf("values", "values-fa", "values-hi", "values-ru", "values-zh")) {
            val strings = File(root, "src/main/res/$locale/strings.xml").readText()
            for (key in keys) {
                assertTrue("$locale is missing <string name=\"$key\">", strings.contains("name=\"$key\""))
            }
        }
    }
}
