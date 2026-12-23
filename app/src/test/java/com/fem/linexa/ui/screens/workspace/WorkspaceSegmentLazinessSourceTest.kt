package com.fem.linexa.ui.screens.workspace

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * lazy per-segment Workspace ViewModels.
 *
 * The behaviour this pins is compositional: a ViewModel is only built when the
 * segment that renders it first composes. Compose/Robolectric cannot run on the
 * aarch64 development host (Conscrypt native), so the invariant is pinned
 * structurally instead of by composing the screen:
 *
 *  - every segment ViewModel parameter is NULLABLE with a `null` default, so
 *    the `hiltViewModel()` call is not evaluated at the `WorkspaceScreen(...)`
 *    call site,
 *  - each segment resolves its own `?: hiltViewModel()` inside the
 *    `AnimatedContent` branch,
 *  - the terminal desktop stays eagerly screen-scoped (the overlay and the
 *    external deep-link path both need it before any segment paints), and
 *  - the launcher/tracker attach work moved into the Apps host, so it no
 *    longer runs for a workspace visit that never opens Apps.
 *
 * A `= hiltViewModel()` default anywhere in the parameter list is the exact
 * regression this test exists to catch: parameters are evaluated when the
 * function is called, so that form re-creates every segment VM at entry no
 * matter where the `when (segment)` sits.
 */
class WorkspaceSegmentLazinessSourceTest {

    private val screen: String by lazy {
        var dir: File? = File(".").absoluteFile
        while (dir != null && !File(dir, "src/main/java/com/fem/linexa/ui/screens/workspace/WorkspaceScreen.kt").isFile) {
            dir = dir.parentFile
        }
        requireNotNull(dir) { "WorkspaceScreen.kt not found from ${File(".").absoluteFile}" }
        File(dir, "src/main/java/com/fem/linexa/ui/screens/workspace/WorkspaceScreen.kt").readText()
    }

    /** The `WorkspaceScreen` parameter list, from the declaration to its body. */
    private val parameters: String by lazy {
        screen.substringAfter("fun WorkspaceScreen(").substringBefore("\n) {")
    }

    /** The `when (segment)` dispatch inside the segment `AnimatedContent`. */
    private val segmentDispatch: String by lazy {
        screen.substringAfter("when (segment) {").substringBefore("TerminalOverlay(")
    }

    /** The body of [AppsSegmentHost] only (up to the next top-level function). */
    private val appsHost: String by lazy {
        screen.substringAfter("private fun AppsSegmentHost(")
            .substringAfter(") {")
            .substringBefore("private fun SegmentScrollPage(")
    }

    @Test
    fun segmentViewModelsAreResolvedOnlyInsideTheirSegment() {
        listOf(
            "pinsViewModel: ShortcutPinsViewModel? = null",
            "featuresViewModel: FeaturesViewModel? = null",
            "launcherViewModel: AppLauncherViewModel? = null",
            "installTracker: AppInstallTracker? = null",
            "sessionsViewModel: SessionsViewModel? = null"
        ).forEach { declaration ->
            assertTrue(
                "segment VMs must be nullable overrides so Hilt resolves them lazily, missing: $declaration",
                parameters.contains(declaration)
            )
        }

        listOf(
            "pinsViewModel ?: hiltViewModel<ShortcutPinsViewModel>()",
            "featuresViewModel ?: hiltViewModel<FeaturesViewModel>()",
            "launcherViewModel ?: hiltViewModel<AppLauncherViewModel>()",
            "installTracker ?: hiltViewModel<AppInstallTracker>()",
            "sessionsViewModel ?: hiltViewModel<SessionsViewModel>()"
        ).forEach { resolution ->
            assertTrue(
                "each segment must resolve its own VM at composition time, missing: $resolution",
                segmentDispatch.contains(resolution)
            )
        }
    }

    @Test
    fun noSegmentViewModelIsEagerlyBuiltAtTheCallSite() {
        assertFalse(
            "an eager `= hiltViewModel()` default on a segment VM re-creates it at workspace entry",
            Regex("""(pinsViewModel|featuresViewModel|launcherViewModel|installTracker|sessionsViewModel):\s*\w+\s*=\s*hiltViewModel\(\)""")
                .containsMatchIn(parameters)
        )
        assertFalse(
            "shortcutsViewModel was unused by every segment; resolving it at entry was pure construction cost",
            parameters.contains("shortcutsViewModel")
        )
    }

    @Test
    fun theTerminalDesktopStaysScreenScoped() {
        assertTrue(
            "the terminal desktop is shared by the overlay and the external deep-link path, so it must still be resolved before any segment composes",
            parameters.contains("terminalsViewModel: TerminalsViewModel = hiltViewModel()")
        )
        assertTrue(
            "the desktop must still be attached once at screen level",
            screen.contains("terminalsViewModel.attachBinder(workspace.id, binder)")
        )
    }

    @Test
    fun launcherAttachWorkLivesInTheAppsHostNotAtWorkspaceEntry() {
        assertTrue(
            "the Apps host must own the launcher attach",
            appsHost.contains("launcherViewModel.attachWorkspace(workspace, binder)")
        )
        assertTrue(
            "the Apps host must own the install tracker attach",
            appsHost.contains("installTracker.attach(workspace.id, binder)")
        )
        assertTrue(
            "the Apps host must own install-job observation",
            appsHost.contains("installTracker.observeJobs()")
        )
        assertTrue(
            "the Apps host must own the app-corpus publication",
            appsHost.contains("installTracker.setApps(")
        )
        assertTrue(
            "segment 0 must render the host, not the raw launcher",
            segmentDispatch.contains("AppsSegmentHost(")
        )
    }
}
