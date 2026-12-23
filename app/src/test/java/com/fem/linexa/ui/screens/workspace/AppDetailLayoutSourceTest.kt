package com.fem.linexa.ui.screens.workspace

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 *  source pins — the detail page's layout contract.
 *
 * The project's recorded crash class is a `LazyColumn` nested inside a
 * scrollable `Column` (`WorkspaceSegmentsCrashReproTest`). This task replaces
 * the detail body with ONE keyed LazyColumn; these pins make the dangerous
 * shape impossible to reintroduce silently:
 *
 *  - exactly one LazyColumn, no verticalScroll/rememberScrollState;
 *  - stable item keys for the header, overview and status sections;
 *  - Checking/Error are explicit and recoverable (Refresh), never a guessed
 *    Install/Uninstall;
 *  - motion comes from LocalHavenMotions, with no local duration literal;
 *  - the page inherits layout direction (start/end padding only, no forced
 *    LTR and no absolute alignment).
 */
class AppDetailLayoutSourceTest {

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

    private fun detail() =
        File(root, "src/main/java/com/fem/linexa/ui/screens/workspace/AppDetailScreen.kt")
            .readText()

    @Test
    fun theBodyIsOneLazyColumnAndNeverANestedScrollContainer() {
        val source = detail()
        assertEquals(
            "the detail body must have exactly one LazyColumn",
            1,
            Regex("""\bLazyColumn\s*\(""").findAll(source).count()
        )
        assertFalse("verticalScroll would nest the LazyColumn", source.contains("verticalScroll"))
        assertFalse(source.contains("rememberScrollState"))
    }

    @Test
    fun sectionsUseStableKeysSoFutureEditorsCannotReshuffleThem() {
        val source = detail()
        assertTrue(source.contains("item(key = \"header\")"))
        assertTrue(source.contains("item(key = \"actions\")"))
        assertTrue(source.contains("item(key = \"overview\")"))
        assertTrue(source.contains("item(key = \"status-action\")"))
        // // append keyed items between these; the screen owns
        // no second list widget.
        assertTrue(source.contains("contentPadding = PaddingValues("))
        assertTrue(source.contains("start = HavenDim.screenH"))
        assertTrue(source.contains("end = HavenDim.screenH"))
    }

    @Test
    fun unknownAndFailureStatesAreExplicitAndRecoverable() {
        val source = detail()
        assertTrue(source.contains("AppDetailStatus.of(mapped)"))
        assertTrue(source.contains("status.needsRefresh"))
        assertTrue(source.contains("AppDetailStatus.CHECKING"))
        assertTrue(source.contains("AppDetailStatus.INTERRUPTED"))
        assertTrue(source.contains("status.isFailure"))
        assertTrue(source.contains("AppDetailStatus.messageOf(mapped)"))
        assertTrue(source.contains("R.string.app_detail_checking"))
        assertTrue(source.contains("R.string.app_detail_refresh_status"))
        assertTrue(source.contains("installTracker.refresh(force = true)"))
        // the page renders the one policy matrix instead of carrying a
        // hand-written action list of its own.
        assertTrue(source.contains("AppStatePolicy.actions("))
        assertTrue(source.contains("matrix.primary"))
        assertTrue(source.contains("R.string.launcher_sheet_install_button"))
        assertTrue(source.contains("R.string.launcher_sheet_open_button"))
        assertTrue(source.contains("launcherViewModel.install("))
        assertTrue(source.contains("launcherViewModel.launch("))
    }

    @Test
    fun measuredStateComesFromTheSharedTracker() {
        val source = detail()
        assertTrue(source.contains("installTracker.attach(workspace.id, binder)"))
        assertTrue(source.contains("installTracker.observeJobs()"))
        assertTrue(source.contains("installTracker.setApps("))
        assertTrue(source.contains("installTracker.states.collectAsState()"))
        assertTrue(source.contains("measured[target.row.app.id] ?: target.row.installed"))
    }

    @Test
    fun motionIsCentralisedAndReducedMotionIsInherited() {
        val source = detail()
        assertTrue(source.contains("LocalHavenMotions.current"))
        assertTrue(source.contains("motions.fade"))
        assertTrue(source.contains("motions.selection"))
        assertFalse(
            "local duration literals bypass the system animator scale",
            source.contains("tween(")
        )
        assertFalse(source.contains("animateFloatAsState("))
        assertFalse(source.contains("rememberInfiniteTransition"))
    }

    @Test
    fun layoutDirectionIsInheritedAndTechnicalContentIsNotForcedLtr() {
        val source = detail()
        assertFalse(source.contains("padding(left"))
        assertFalse(source.contains("padding(right"))
        assertFalse(source.contains("AbsoluteAlignment"))
        assertFalse(
            "the page must not override the locale-driven direction",
            source.contains("LocalLayoutDirection provides")
        )
        assertTrue(source.contains("start = HavenDim.screenH"))
        assertTrue(source.contains("end = HavenDim.screenH"))
    }
}
