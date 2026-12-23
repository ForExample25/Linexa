package com.fem.linexa.ui.screens.workspace

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 *  source pins — accessibility and input on the app-details page.
 *
 * The details page renders the action matrix as explicit buttons, so
 * TalkBack does not have to discover a hidden long-press gesture. These pins
 * guard the rest of the contract:
 *
 *  - every button exposes [androidx.compose.ui.semantics.Role.Button] and a
 *    visible keyboard-focus ring;
 *  - section titles are headings, so TalkBack can navigate by heading;
 *  - a dialog takes focus, closes on Escape, carries a pane title, and returns
 *    focus to the control that opened it;
 *  - Escape on the page mirrors the header's Back action;
 *  - progress, failures, save results and log reasons announce politely;
 *  - details-page controls keep a >= 48dp target (no `SMALL` button);
 *  - no new user-facing string was introduced: reuses existing copy.
 */
class AppDetailAccessibilitySourceTest {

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
    private fun metadata() = src("ui/screens/workspace/AppMetadataCard.kt")
    private fun runSettings() = src("ui/screens/workspace/AppRunSettingsEditor.kt")
    private fun logs() = src("ui/screens/workspace/AppLogViewer.kt")
    private fun controls() = src("ui/components/haven/HavenControls.kt")
    private fun surfaces() = src("ui/components/haven/HavenSurfaces.kt")

    @Test
    fun buttonsExposeButtonRoleAndAVisibleKeyboardFocusRing() {
        val source = controls()
        assertTrue(
            "HButton must identify itself as a button, not an unlabelled clickable",
            source.contains("role = Role.Button")
        )
        assertTrue(
            "a custom button with indication = null needs a focus ring",
            source.contains("collectIsFocusedAsState()")
        )
        assertTrue(source.contains(".border(2.dp, focusRing, buttonShape)"))
        assertTrue(source.contains("val focusRing"))
    }

    @Test
    fun theSectionTitlesAreTalkBackHeadings() {
        assertTrue(
            "the app name is the page heading",
            detail().contains("style = HavenType.h2") &&
                detail().contains("heading()")
        )
        assertTrue(metadata().contains("R.string.app_detail_metadata_title"))
        assertTrue(metadata().contains("heading()"))
        assertTrue(runSettings().contains("R.string.app_detail_run_settings"))
        assertTrue(runSettings().contains("heading()"))
        assertTrue(logs().contains("R.string.app_detail_logs"))
        assertTrue(logs().contains("heading()"))
    }

    @Test
    fun aDialogTakesFocusClosesOnEscapeAndCarriesAPaneTitle() {
        val source = surfaces()
        assertTrue(source.contains("FocusRequester()"))
        assertTrue(source.contains("dialogFocus.requestFocus()"))
        assertTrue(source.contains("event.key == Key.Escape"))
        assertTrue(source.contains("onDismiss()"))
        assertTrue(source.contains("paneTitle = title"))
        assertTrue(source.contains(".focusable()"))
    }

    @Test
    fun focusRestoreWaitsForTheDialogWindowToGoAway() {
        val source = surfaces()
        assertTrue(
            "the shared helper must exist",
            source.contains("fun RestoreFocusAfterDialog(")
        )
        assertTrue(
            "a same-frame request loses the dialog-window teardown race",
            source.contains("while (!view.hasWindowFocus() && waited < 60)")
        )
        assertTrue(
            "the dismiss animation can outlast the window-focus return",
            source.contains("delay(200)")
        )
        val request = source.indexOf("runCatching { focus.requestFocus() }")
        val done = source.indexOf("onRestored()")
        assertTrue(request >= 0)
        assertTrue(
            "the caller's pending flag clears only after the focus request",
            done > request
        )
    }

    @Test
    fun theDetailsPageRestoresFocusAfterCancellingUninstall() {
        val source = detail()
        assertTrue(source.contains("val uninstallFocus = remember { FocusRequester() }"))
        assertTrue(source.contains("RestoreFocusAfterDialog("))
        assertTrue(source.contains("focus = uninstallFocus"))
        assertTrue(source.contains("restore = restoreUninstallFocus"))
        assertTrue(source.contains("uninstallFocus = uninstallFocus"))
        assertTrue(source.contains(".focusRequester(uninstallFocus)"))
        assertTrue(
            "the trigger is focused before the dialog takes window focus",
            source.contains("runCatching { uninstallFocus.requestFocus() }")
        )
        assertTrue(
            "both dismiss paths set the restore flag",
            2 == Regex("restoreUninstallFocus = true").findAll(source).count()
        )
        assertTrue(
            "confirming removal must not restore focus to a button that disappears",
            source.contains(
                "onClick = {\n                        confirmUninstall = false\n                        onUninstall()\n                    }"
            )
        )
    }

    @Test
    fun theRunSettingsDialogAlsoRestoresFocus() {
        val source = runSettings()
        assertTrue(source.contains("val resetFocus = remember { FocusRequester() }"))
        assertTrue(source.contains(".focusRequester(resetFocus)"))
        assertTrue(source.contains("RestoreFocusAfterDialog("))
        assertTrue(source.contains("focus = resetFocus"))
        assertTrue(source.contains("restore = restoreResetFocus"))
        assertTrue(
            "the trigger is focused before the dialog takes window focus",
            source.contains("runCatching { resetFocus.requestFocus() }")
        )
        assertTrue(
            "both dismiss paths set the restore flag",
            2 == Regex("restoreResetFocus = true").findAll(source).count()
        )
    }

    @Test
    fun escapeOnThePageGoesBackWithoutClosingADialogFirst() {
        val source = detail()
        assertTrue(source.contains("event.type == KeyEventType.KeyUp && event.key == Key.Escape"))
        assertTrue(source.contains("onBack()"))
        assertTrue(
            "the dialog is a separate window and handles its own Escape",
            source.contains(
                "onDismiss = {\n                confirmUninstall = false\n                restoreUninstallFocus = true\n            }"
            )
        )
    }

    @Test
    fun progressAndFailuresAreAnnouncedPolitely() {
        val source = detail()
        assertTrue(source.contains("LiveRegionMode.Polite"))
        assertTrue(source.contains("progressBarRangeInfo = ProgressBarRangeInfo.Indeterminate"))
        assertTrue(source.contains("contentDescription = waiting"))
        assertTrue(source.contains("liveRegion = LiveRegionMode.Polite"))
        assertTrue(runSettings().contains("liveRegion = LiveRegionMode.Polite"))
        assertTrue(logs().contains("liveRegion = LiveRegionMode.Polite"))
    }

    @Test
    fun detailsPageControlsKeepA48dpTarget() {
        assertFalse(
            "SMALL is 40dp; every details-page action must stay at >= 48dp",
            detail().contains("HavenButtonSize.SMALL")
        )
        assertFalse(logs().contains("HavenButtonSize.SMALL"))
        assertFalse(runSettings().contains("HavenButtonSize.SMALL"))
        assertTrue(
            "the dialog buttons use the default 48dp height",
            detail().contains("variant = HavenButtonVariant.DANGER\n                )")
        )
    }

    @Test
    fun noNewUserFacingStringsWereNeeded() {
        val source = detail() + metadata() + runSettings() + logs()
        assertFalse(
            "P6-07 is semantics/input only; it must not invent copy",
            Regex("""R\.string\.app_detail_(a11y|accessibility)""").containsMatchIn(source)
        )
        assertFalse(
            "no hard-coded English accessibility label",
            source.contains("contentDescription = \"")
        )
    }
}
