package com.fem.linexa.ui.screens.terminal

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Structural pins for the Recent Sessions overview.
 *
 * The behavioural half is `TerminalWindowManagerTest` + `TerminalsViewModelTest`
 * + `TerminalOverviewMetricsTest`; this one pins the Compose topology that only
 * exists in source: the two genuinely different arrangements, width-only card
 * geometry, the trailing New Session action, the honest preview fallback and
 * the stable identity keys that make layout switches lossless.
 */
class TerminalOverviewSourceTest {

    private lateinit var moduleRoot: File

    @Before
    fun locateModuleRoot() {
        val marker = File("src/main/java/com/fem/linexa/ui/screens/terminal/TerminalSessionOverview.kt")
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

    private val overview: String
        get() = File(
            moduleRoot,
            "src/main/java/com/fem/linexa/ui/screens/terminal/TerminalSessionOverview.kt"
        ).readText()

    private val panel: String
        get() = File(
            moduleRoot,
            "src/main/java/com/fem/linexa/ui/screens/terminal/WorkspaceTerminalPanel.kt"
        ).readText()

    private val grid: String
        get() = overview.substringAfter("LazyVerticalGrid(").substringBefore("gridItems(")

    private val pager: String
        get() = overview.substringAfter("HorizontalPager(")
            .substringBefore("private fun OverviewFooter(")

    private val card: String
        get() = overview.substringAfter("private fun TerminalWindowCard(")
            .substringBefore("private fun NewSessionCard(")

    @Test
    fun theOverviewOffersExactlyTwoLayouts() {
        assertTrue(
            "the overview receives the selected layout instead of owning one",
            overview.contains("layout: RecentSessionsLayout")
        )
        assertTrue(
            "both arrangements are branches on the same screen",
            overview.contains("RecentSessionsLayout.VERTICAL -> VerticalSessions(") &&
                overview.contains("RecentSessionsLayout.HORIZONTAL -> HorizontalSessions(")
        )
        assertTrue(
            "vertically is a fixed-column grid",
            overview.contains("GridCells.Fixed(columns)") &&
                overview.contains("LazyVerticalGrid(")
        )
        assertTrue(
            "horizontally is a fixed-page pager, one page per session",
            overview.contains("HorizontalPager(") &&
                overview.contains("PageSize.Fixed(cardWidth)")
        )
        assertTrue(
            "the carousel composes the neighbours that peek at both edges",
            overview.contains("beyondBoundsPageCount = 1")
        )
    }

    @Test
    fun bothLayoutsShareOnePortraitPreviewShape() {
        assertTrue(
            "every card derives its preview height from a shared portrait ratio",
            overview.contains("TerminalOverviewMetrics.PREVIEW_ASPECT_RATIO") &&
                overview.contains("TerminalOverviewMetrics.HORIZONTAL_PREVIEW_ASPECT_RATIO")
        )
        assertTrue(
            "the grid column count is chosen from available width",
            overview.contains("TerminalOverviewMetrics.columnsForWidth(maxWidth.value)")
        )
        assertTrue(
            "the horizontal card uses the concept's fixed width",
            overview.contains("TerminalOverviewMetrics.HORIZONTAL_CARD_WIDTH_DP")
        )
        assertTrue("cards fill the page or cell width", overview.contains(".fillMaxWidth()"))
    }

    @Test
    fun cardSizingNeverConsultsHeightOrTheIme() {
        val constraints = overview
            .substringAfter("BoxWithConstraints(")
            .substringBefore("LazyVerticalGrid(")
        assertFalse(
            "card columns must not depend on the IME-reduced height",
            constraints.contains("maxHeight")
        )
        assertFalse(
            "the overview itself must not apply imePadding",
            overview.contains("imePadding")
        )
        assertFalse(
            "the overview must not observe IME insets",
            overview.contains("WindowInsets.ime")
        )
        // The panel isolates IME padding to the terminal column; the overview
        // is its sibling, so the keyboard cannot resize a card.
        assertTrue(
            "the bottom (nav ∪ IME) inset is applied to the terminal column, not the layer",
            panel.contains(".windowInsetsPadding(WindowInsets.navigationBars.union(WindowInsets.ime))")
        )
        val layerCall = panel.substringAfter("TerminalOverviewLayer(")
            .substringBefore("val pendingClose")
        assertFalse(
            "the overview layer is outside every IME-padded wrapper",
            layerCall.contains("imePadding")
        )
    }

    @Test
    fun previewsAreTheSessionsOwnStateAndNeverASpinner() {
        assertTrue(
            "a session with output shows its own snapshot",
            card.contains("text = window.preview")
        )
        assertTrue(
            "a blank session falls back to a terminal prompt",
            card.contains("if (window.preview.isBlank())") &&
                overview.contains("R.string.terminal_overview_prompt")
        )
        assertFalse(
            "a session card must never show an indefinite progress indicator",
            card.contains("HSpinner") ||
                card.contains("HProgress") ||
                card.contains("CircularProgressIndicator") ||
                card.contains("LinearProgressIndicator")
        )
    }

    @Test
    fun cardsCloseAndSelectThroughTheCallerCallbacks() {
        assertTrue(
            "the card exposes the window's close action",
            overview.contains("onClose = { onCloseWindow(window.terminalId) }")
        )
        assertTrue(
            "the card opens that exact window",
            overview.contains("onClick = { onSelectWindow(window.terminalId) }") &&
                overview.contains("onClick = centerOrOpen")
        )
        assertTrue(
            "the selected window is distinguishable",
            overview.contains("selected = window.terminalId == activeTerminalId")
        )
        assertTrue(
            "close is labelled for accessibility",
            card.contains("R.string.terminal_window_close")
        )
        assertTrue(
            "horizontal swipe-to-close cannot be the only accessible close path",
            card.contains("CustomAccessibilityAction(closeLabel)")
        )
    }

    @Test
    fun theNewActionIsTrailingInBothLayouts() {
        val vertical = overview.substringAfter("private fun VerticalSessions(")
            .substringBefore("private fun HorizontalSessions(")
        assertTrue(
            "the vertical grid ends with a New Session tile",
            vertical.contains("item(key = NEW_SESSION_KEY)") &&
                vertical.contains("NewSessionCard(")
        )
        assertTrue(
            "the horizontal pager reserves one trailing New Session page",
            pager.contains("NewSessionCard(")
        )
        assertTrue(
            "the pager indicator counts the New Session page",
            overview.contains("pageCount = windows.size + 1")
        )
        val newSession = overview.substringAfter("private fun NewSessionCard(")
        assertTrue(
            "the New Session action gates rapid taps and the cap",
            newSession.contains("enabled = !isCreating && !atCapacity")
        )
        assertTrue(
            "an empty overview still explains what the tile is for",
            overview.contains("R.string.terminal_overview_empty_body") &&
                overview.contains("emptyHint = windows.isEmpty()")
        )
    }

    @Test
    fun layoutSwitchAndReentryKeepStableIdentity() {
        assertTrue(
            "grid scroll is hoisted so re-entering keeps the position",
            overview.contains("gridState: LazyGridState") &&
                grid.contains("state = gridState")
        )
        assertTrue(
            "pager position is hoisted alongside the grid",
            overview.contains("pagerState: PagerState") &&
                pager.contains("state = pagerState")
        )
        assertTrue(
            "grid cards are keyed by terminal identity, not preview text",
            overview.contains("rememberMotionItems(windows) { it.terminalId }") &&
                overview.contains("key = { it.key }")
        )
        assertTrue(
            "pager pages are keyed by terminal identity",
            overview.contains("windows.getOrNull(page)?.terminalId ?: NEW_SESSION_KEY")
        )
        assertTrue(
            "the panel remembers one pager across layout switches",
            panel.contains("rememberPagerState(")
        )
    }

    @Test
    fun selectionChangesChromeNotGeometry() {
        assertFalse("no card scale animation on select", card.contains(".scale("))
        assertTrue(
            "selection is an animated border colour only",
            card.contains("animateColorAsState(") &&
                card.contains("border(width = 2.5.dp, color = outline, shape = shape)")
        )
    }

    @Test
    fun chromeUsesOnDarkTerminalTokensInsideThePreview() {
        // The preview is always the terminal surface in both themes. The
        // header sits on the themed page background, so its title uses h.text.
        assertTrue(
            "the preview base is the terminal surface",
            card.contains(".background(h.term)")
        )
        assertTrue(
            "preview text uses the on-dark token",
            card.contains("color = h.termText")
        )
        assertFalse(
            "no light surface may sit behind on-dark preview text",
            card.contains(".background(h.surface)") ||
                card.contains(".background(h.surface2)")
        )
    }

    @Test
    fun redundantFooterTextIsGone() {
        // The card title is already the session identity; the overlay is only
        // the honest state label and the stable desktop label.
        assertFalse(
            "the footer must not repeat the window title",
            card.contains("footer = window.displayLabel") ||
                card.contains("text = window.title,\n                    style = HavenType.desc")
        )
        assertTrue(
            "the state label comes from the shared process/idle classifier",
            card.contains("sessionStatusLabel(window)") &&
                overview.contains("R.string.terminal_overview_idle")
        )
        assertTrue(
            "the footer action uses the shared idle picker",
            overview.contains("IdleTerminalPicker.isIdle(")
        )
    }

    @Test
    fun theOverviewIsNotTheOldTaskManager() {
        assertFalse(
            "the overview no longer embeds a CPU/task-manager card",
            overview.contains("TaskManager") || overview.contains("processCpuTracker")
        )
        assertFalse(
            "no square icon tile remains as the window representation",
            card.contains(".size(64.dp)")
        )
    }
}
