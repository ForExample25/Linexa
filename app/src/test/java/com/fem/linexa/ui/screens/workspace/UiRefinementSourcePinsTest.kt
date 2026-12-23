package com.fem.linexa.ui.screens.workspace

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Source pins for the UI/UX refinement pass (Apps interaction states, File
 * Manager navigation). These guard wiring that a compile cannot: which surface
 * a not-installed app opens, that the management menu is installed-only, and
 * that the Filesystem place is a real navigation.
 */
class UiRefinementSourcePinsTest {

    private lateinit var root: File

    @Before
    fun locate() {
        val marker = "src/main/java/com/fem/linexa/ui/screens/workspace/WorkspaceScreen.kt"
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            if (File(dir, marker).exists()) { root = dir; return }
            dir = dir.parentFile
        }
        root = File(".")
    }

    private fun src(p: String) = File(root, "src/main/java/com/fem/linexa/$p").readText()

    private val launcher get() = src("ui/screens/workspace/AppLauncherSegment.kt")
    private val workspace get() = src("ui/screens/workspace/WorkspaceScreen.kt")
    private val fmScreen get() = src("ui/screens/filemanager/FileManagerScreen.kt")
    private val fmVm get() = src("ui/screens/filemanager/FileManagerViewModel.kt")

    @Test
    fun longPressOpensOneMenuWhileTapStillUsesTheSheetForUninstalledApps() {
        assertTrue(launcher.contains("AppInstallSheet("))
        // long-press is no longer a second install-sheet gesture. The
        // menu opens for every measured state and its matrix decides items.
        assertTrue(launcher.contains("onLongPress = { onMenuToggle(row.app.id) }"))
        assertTrue(launcher.contains("hasLaunchCommand = AppStatePolicy.hasLaunchCommand(app)"))
        assertTrue(launcher.contains("expanded = menuOpen,"))
        val handler = launcher
            .substringAfter("onMenuToggle = { appId ->")
            .substringBefore("menuTargetId = menuTargetId")
        assertTrue("long-press must toggle the menu", handler.contains("menuTargetId = if"))
        assertFalse(
            "long-press must not route an uninstalled tile to the install sheet",
            handler.contains("installTarget = appId")
        )
    }

    @Test
    fun agentTapsShowTheWarningSheetBeforeLaunching() {
        // an installed agent must not launch straight from the tile.
        // The warning + isolated-cwd choice live on the detail sheet, and the
        // Open action passes the toggle state to the launcher.
        assertTrue(launcher.contains("LauncherSecurity.isAiAgent(app)"))
        assertTrue(launcher.contains("installTarget = app.id"))
        assertTrue(launcher.contains("launcher_agent_warning_title"))
        assertTrue(launcher.contains("LauncherSecurity.isolatedWorkingDirectory(app)"))
        assertTrue(
            "the Open action still passes the isolated-cwd choice",
            launcher.contains("agent && isolatedWorkingDirectory")
        )
        assertTrue(
            "P5-05: the Open action also passes the experimental tmux choice",
            launcher.contains("agent && keepSessionAlive")
        )
        assertTrue(launcher.contains("launcher_agent_keep_alive"))
        assertTrue(launcher.contains("launcher_agent_keep_alive_hint"))
        assertTrue(
            "the toggle starts from the stored profile value (OFF unless chosen)",
            launcher.contains("mutableStateOf(row.keepSessionAlive)")
        )
    }

    @Test
    fun uninstallStillRequiresConfirmation() {
        assertTrue(launcher.contains("AppConfirmDialog("))
        assertTrue(launcher.contains("onUninstall = { uninstallTarget = it.id }"))
    }

    @Test
    fun appsTabOwnsTheContentAreaWithoutNestingAScrollable() {
        assertTrue(launcher.contains("LazyVerticalGrid("))
        // 2026-11 motion pass, refined 2026-12: the four segments live inside
        // an AnimatedContent (28dp directional travel + fade, the concept's
        // `vf`/`vb`) whose container OWNS the content
        // region below the fixed header + selector. The old conditional
        // `if (selectedSegment == 0) Modifier … else verticalScroll(...)` share
        // is gone: the Apps branch renders the launcher's grid directly, and
        // the other three wrap themselves in SegmentScrollPage (a plain
        // vertical-scroll page) — so the lazy grid is never nested inside a
        // vertically scrollable Column.
        assertTrue(workspace.contains("targetState = selectedSegment"))
        assertFalse(
            "the old conditional scroll modifier must not come back",
            workspace.contains("verticalScroll(contentScrollState")
        )
        val segmentBody = workspace.substringAfter(") { segment ->")
            .substringBefore("/**\n * The three non-launcher segments")
        assertTrue(workspace.contains("0 -> AppsSegmentHost("))
        // The launcher branch itself must stay scroller-free.
        val appBranch = segmentBody.substringAfter("0 -> AppsSegmentHost(")
            .substringBefore("1 -> SegmentScrollPage(")
        assertFalse(
            "the Apps branch must render the grid directly, not wrapped in a vertical scroll",
            appBranch.contains("verticalScroll")
        )
        // the branch delegates to the segment host (which owns the
        // launcher's lazy attach work); the host still renders the grid
        // directly and never wraps it in a scrollable container.
        val appsHost = workspace.substringAfter("private fun AppsSegmentHost(")
            .substringBefore("private fun SegmentScrollPage(")
        assertTrue(appsHost.contains("AppLauncherSegment("))
        assertFalse(
            "the Apps host must not wrap the launcher grid in a vertical scroll",
            appsHost.contains("verticalScroll")
        )
    }

    @Test
    fun theToolPairSitsAboveTheSearchFieldAndPushesExistingDestinations() {
        // Priority-1 spec: Packages / Files come from the workspace's Apps
        // area, side by side, ABOVE the launcher search field; they push the
        // SAME WorkspaceRoutes destinations the old Settings-tab Tools rows
        // navigated to (no screen/ViewModel/implementation duplicates).
        val buttons = launcher.indexOf("LauncherToolButtons(")
        val search = launcher.indexOf("LauncherSearchAndChips(")
        assertTrue("the tool pair must exist in the launcher", buttons >= 0)
        assertTrue(
            "the Packages/Files buttons must be composed above the search field",
            buttons < search
        )
        // The destinations are the existing routes — pushed by the button
        // callbacks that WorkspaceScreen forwards to its graph.
        assertTrue(workspace.contains("onOpenPackageManager = onOpenPackageManager"))
        assertTrue(workspace.contains("onOpenFileManager = onOpenFileManager"))
        assertFalse(
            "the launcher must not duplicate actual package/file management — it only opens the existing screens",
            launcher.contains("PackageManagerViewModel") || launcher.contains("FileManagerViewModel")
        )
    }

    @Test
    fun theActivitySegmentDropsTheProcessListUiAndKeepsTheEngine() {
        // The in-card expandable process list (Show/Hide Processes, kill
        // dialogs, subprocess rows) is gone from session cards; the engine —
        // kinds, metrics, counts — stays, and Activity still renders the
        // full process list.
        val sessions = src("ui/screens/workspace/SessionsSegment.kt")
        assertFalse(
            "the expandable process-list UI must stay removed",
            sessions.contains("tm_processes_expanded") ||
                sessions.contains("tm_processes_collapsed") ||
                sessions.contains("processesExpanded")
        )
        assertTrue(
            "the session engine stays (per-session process counts are card metadata)",
            sessions.contains("processCount")
        )
        // The processes live in Activity's Host Process tab, not the session cards.
        val activity = src("ui/screens/activity/ActivityScreen.kt")
        assertTrue(
            "Activity keeps rendering the real readable-process list",
            activity.contains("HostProcessSample") &&
                activity.contains("HostProcessPresentation.ordered(")
        )
    }

    @Test
    fun filesystemPlaceIsARealNavigationNotAnOverviewRefresh() {
        assertTrue(fmVm.contains("val showOverview"))
        assertTrue(fmVm.contains("fun openLinuxPlace(path: String)"))
        assertTrue(fmVm.contains("navigateTo(path, force = true)"))
        assertTrue(fmScreen.contains("onOpenLinux = { viewModel.openLinuxPlace(it) }"))
        // The overview is gated by explicit state, not by `currentPath == "/"`.
        assertFalse(fmScreen.contains("val atRoot = currentPath == \"/\""))
    }

    @Test
    fun installSheetCancelIsWiredToTheCoordinatorAndNeverLies() {
        val policy = src("ui/screens/workspace/AppStatePolicy.kt")
        assertTrue(policy.contains("fun canCancel("))
        // The sheet must call the real coordinator path, not just dismiss.
        assertTrue(
            launcher.contains("onCancelJob = { launcherViewModel.cancelJob(installRow.app) }")
        )
        assertTrue(launcher.contains("AppStatePolicy.canCancel(appState)"))
        // Labels are state-dependent: Cancel install only when safe, Close otherwise.
        assertTrue(launcher.contains("R.string.launcher_sheet_cancel_install"))
        assertTrue(launcher.contains("R.string.common_close"))
        // Once output exists, the sheet says the install continues — never "cancel".
        assertTrue(launcher.contains("R.string.launcher_sheet_continues"))
    }
}
