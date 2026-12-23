package com.fem.linexa.ui.screens.terminal

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Structural pins for the window-chrome pass: desktop control order, the
 * circular minimized-only dock, and the Recent Terminals motion/actions.
 * Compose has no UI-test harness in this repo, so (like the sibling
 * source tests) these assert against the source.
 */
class TerminalWindowChromeSourceTest {

    private lateinit var moduleRoot: File

    @Before
    fun locateModuleRoot() {
        val marker = File("src/main/java/com/fem/linexa/ui/screens/terminal/WorkspaceTerminalPanel.kt")
        var dir: File? = File(System.getProperty("user.dir"))
        while (dir != null) {
            if (File(dir, marker.path).exists()) {
                moduleRoot = dir
                return
            }
            dir = dir.parentFile
        }
        moduleRoot = File(".")
    }

    private fun source(name: String): String =
        File(moduleRoot, "src/main/java/com/fem/linexa/ui/screens/terminal/$name").readText()

    private val panel get() = source("WorkspaceTerminalPanel.kt")
    private val homePanel get() = source("ManagementTerminalPanel.kt")
    private val overview get() = source("TerminalSessionOverview.kt")

    private val windowBar get() = File(
        moduleRoot,
        "src/main/java/com/fem/linexa/ui/components/haven/TerminalWindowBar.kt"
    ).readText()

    private val controls get() = File(
        moduleRoot,
        "src/main/java/com/fem/linexa/ui/components/haven/HavenWindowControls.kt"
    ).readText()

    @Test
    fun sharedBarOrdersControlsMinimizeThenOverviewThenClose() {
        val minimize = windowBar.indexOf("WindowControlType.Minimize")
        val overviewControl = windowBar.indexOf("WindowControlType.Overview")
        val close = windowBar.indexOf("WindowControlType.Close")
        assertTrue("all three controls present", minimize >= 0 && overviewControl >= 0 && close >= 0)
        assertTrue("minimize < overview < close", minimize < overviewControl && overviewControl < close)
        assertTrue(
            "each control keeps its own accessibility label",
            windowBar.contains("terminal_window_minimize") &&
                windowBar.contains("terminals_recent_title") &&
                windowBar.contains("terminal_window_close")
        )
        assertTrue(
            "the overview control shows the open-terminal count badge",
            windowBar.contains("badge = overviewCount")
        )
        assertTrue(
            "the badge count is folded into the accessibility label",
            windowBar.contains("terminal_overview_a11y_count")
        )
        assertTrue(
            "the workspace title is the window label plus the workspace name",
            panel.contains("window?.displayLabel") && panel.contains("joinToString(\" · \")")
        )
        assertTrue(
            "the live window state is still announced without a visual dot",
            panel.contains("titleStateDescription = window?.let") &&
                windowBar.contains("stateDescription = stateText")
        )
    }

    @Test
    fun theTerminalBarUsesTheSharedWindowControlFamilyNotItsOwn() {
        assertTrue("the shared bar composes the shared family", windowBar.contains("HavenWindowControl("))
        assertTrue("the workspace host uses the shared bar", panel.contains("TerminalWindowBar("))
        assertTrue("the home host uses the same shared bar", homePanel.contains("TerminalWindowBar("))
        assertFalse("no private duplicate control may remain", panel.contains("private fun TerminalWindowControl("))
        assertTrue(
            "the overview's per-card close uses the same family",
            overview.contains("HavenWindowControl(") && overview.contains("WindowControlType.Close")
        )
        assertFalse("the overview must not hand-roll a close glyph", overview.contains("R.drawable.ic_haven_close"))
    }

    @Test
    fun theBarIsNeutralCircularTerminalChrome() {
        assertTrue("always-dark terminal surface", windowBar.contains(".background(h.term)"))
        assertTrue("neutral discs, not the semantic accents", windowBar.contains("neutral = true"))
        assertTrue("circular discs in every design style", windowBar.contains("circular = true"))
        assertTrue("dark-surface palette regardless of app theme", windowBar.contains("onDarkSurface = true"))
        assertTrue(
            "centred mono identity line",
            windowBar.contains("HavenType.descMono") && windowBar.contains("TextAlign.Center")
        )
        assertTrue(
            "the bar height is a token, not a magic literal",
            windowBar.contains("HavenDim.termWindowBarH")
        )
    }

    @Test
    fun theFullScreenBarKeepsStatusIconsLegibleOnItsDarkSurface() {
        assertTrue(
            "only the status-inset host forces the icon appearance",
            windowBar.contains("if (applyStatusBarPadding) DarkStatusBarIcons()")
        )
        assertTrue(
            "light status icons are forced while the always-dark bar is visible",
            windowBar.contains("isAppearanceLightStatusBars = false")
        )
        assertTrue(
            "the theme's previous icon appearance is restored on exit",
            windowBar.contains("onDispose {") &&
                windowBar.contains("isAppearanceLightStatusBars = !themeIconsAreLight")
        )
    }

    @Test
    fun homeBarOmitsTheSquareBecauseThereIsNoMultiSession() {
        val bar = homePanel.substringAfter("TerminalWindowBar(").substringBefore("val live = session")
        assertFalse("home must not pass an overview action", bar.contains("onOverview"))
        assertFalse("home must not compose the square", bar.contains("WindowControlType.Overview"))
        assertTrue("home keeps Minimize", bar.contains("onMinimize = onDismiss"))
        assertTrue("home Close ends the shell", bar.contains("onClose = onClose"))
        assertTrue(
            "the terminal IME toggle and the Terminal actions control stay reachable from the bar",
            bar.contains("TerminalImeControl(") && bar.contains("haven_terminal_tools")
        )
        assertTrue("the full-screen overlay owns the status inset", bar.contains("applyStatusBarPadding = true"))
    }

    @Test
    fun theWindowControlFamilyKeepsMinimizeOverviewAndCloseSemanticsDistinct() {
        assertTrue(controls.contains("Minimize(R.drawable.ic_haven_minus)"))
        assertTrue("overview is the square glyph, never maximize", controls.contains("Overview(R.drawable.ic_haven_maximize)"))
        assertTrue(controls.contains("Close(R.drawable.ic_haven_close)"))
        assertTrue("maximize/restore is its own separate type", controls.contains("MaximizeRestore(R.drawable.ic_haven_restore)"))
        assertTrue("only Close is destructive", controls.contains("this == Close"))
        assertTrue("48dp touch target", controls.contains("val TouchTarget: Dp = 48.dp"))
        assertTrue("the badge text is hidden from accessibility", controls.contains("clearAndSetSemantics"))
    }

    @Test
    fun minimizeGoesHomeWithoutTouchingTheSession() {
        assertTrue(panel.contains("onMinimize = onGoHome"))
        assertTrue(
            "the workspace wires go-home to closing both overview and terminal",
            File(moduleRoot, "src/main/java/com/fem/linexa/ui/screens/workspace/WorkspaceScreen.kt")
                .readText()
                .contains("onGoHome = {")
        )
    }

    @Test
    fun closingTheLastWindowUsesThePolicy() {
        assertTrue(
            source("TerminalsViewModel.kt")
                .contains("TerminalChromePolicy.returnsHomeAfterClose(")
        )
    }

    @Test
    fun controlsHaveHoverPressedFocusDisabledAndTransitionStates() {
        assertTrue(controls.contains("collectIsHoveredAsState()"))
        assertTrue(controls.contains("collectIsPressedAsState()"))
        assertTrue(controls.contains("collectIsFocusedAsState()"))
        assertTrue(controls.contains("animateColorAsState("))
        assertTrue("disabled state is visibly dimmed", controls.contains("DisabledAlpha"))
    }

    @Test
    fun noMinimizedDockOrWorkspaceBarRemains() {
        assertFalse(panel.contains("MinimizedDock("))
        assertFalse(panel.contains("TerminalDesktopTopBar("))
    }

    @Test
    fun overviewIsAPortraitGridWithOneCardDesignAndAnimatedSelection() {
        assertTrue("the overview is a fixed-column grid", overview.contains("LazyVerticalGrid("))
        assertTrue(
            "cards derive preview height from the shared ratio",
            overview.contains("TerminalOverviewMetrics.PREVIEW_ASPECT_RATIO") &&
                overview.contains("TerminalOverviewMetrics.HORIZONTAL_PREVIEW_ASPECT_RATIO")
        )
        assertTrue("one card design", overview.contains("private fun TerminalWindowCard("))
        assertFalse("the snapping carousel is gone", overview.contains("rememberSnapFlingBehavior("))
        assertFalse("the layout crossfade is gone", overview.contains("Crossfade("))
        assertFalse("the layout toggle is gone", overview.contains("TerminalOverviewLayout"))
        assertFalse("cards no longer carry min/max buttons", overview.contains("onToggleMaximize"))
        assertTrue("selection is an animated chrome change", overview.contains("animateColorAsState("))
    }
}
