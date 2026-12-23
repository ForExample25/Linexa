package com.fem.linexa.ui.components.haven

import android.app.Application
import androidx.compose.runtime.Composable
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.fem.linexa.ui.theme.LinexaTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode

/**
 * Part 14.7 — Compose UI tests for the shared window-control family, run on the
 * JVM under Robolectric: every control renders in both themes, exposes its
 * accessibility label, honours enabled/disabled, keeps a >= 48dp target, and
 * the overview badge shows the right count while its text stays out of the
 * accessibility tree (the count is part of the control's combined label).
 *
 * Note: these verify composition and semantics. They are NOT pixel/screenshot
 * assertions — no screenshot-testing library (Paparazzi/Roborazzi) is configured
 * in this repository, so before/after screenshots were not produced.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], application = Application::class)
@ConscryptMode(ConscryptMode.Mode.OFF)
class HavenWindowControlComposeTest {

    @get:Rule
    val composeRule = createComposeRule()

    private fun themed(dark: Boolean, content: @Composable () -> Unit) {
        composeRule.setContent { LinexaTheme(darkTheme = dark) { content() } }
    }

    private fun assertEveryTypeRendersAndReportsClicks(dark: Boolean) {
        val clicks = mutableMapOf<WindowControlType, Int>()
        themed(dark) {
            HavenWindowControlGroup {
                WindowControlType.entries.forEach { type ->
                    HavenWindowControl(
                        type = type,
                        contentDescription = "label-${type.name}",
                        onClick = { clicks[type] = (clicks[type] ?: 0) + 1 }
                    )
                }
            }
        }
        WindowControlType.entries.forEach { type ->
            composeRule.onNodeWithContentDescription("label-${type.name}")
                .assertHasClickAction()
                .assertIsEnabled()
                .performClick()
            assertEquals("$type tap (dark=$dark)", 1, clicks[type])
        }
    }

    @Test
    fun everyTypeRendersAndReportsClicksInTheLightTheme() = assertEveryTypeRendersAndReportsClicks(dark = false)

    @Test
    fun everyTypeRendersAndReportsClicksInTheDarkTheme() = assertEveryTypeRendersAndReportsClicks(dark = true)

    @Test
    fun touchTargetIsAtLeast48dp() {
        themed(false) {
            HavenWindowControl(WindowControlType.Close, "close-it", onClick = {})
        }
        composeRule.onNodeWithContentDescription("close-it")
            .assertWidthIsAtLeast(48.dp)
            .assertHeightIsAtLeast(48.dp)
    }

    @Test
    fun aDisabledControlIsNotClickable() {
        var clicked = false
        themed(true) {
            HavenWindowControl(WindowControlType.Minimize, "min", onClick = { clicked = true }, enabled = false)
        }
        composeRule.onNodeWithContentDescription("min").assertIsNotEnabled().performClick()
        assertEquals("a disabled control must not report a tap", false, clicked)
    }

    @Test
    fun badgeShowsTheCountButItsTextIsNotAnAccessibilityNode() {
        themed(false) {
            HavenWindowControl(
                type = WindowControlType.Overview,
                contentDescription = "Recent Sessions, 3 open",
                onClick = {},
                badge = 3
            )
        }
        // The combined label is the one accessibility name…
        composeRule.onNodeWithContentDescription("Recent Sessions, 3 open").assertExists()
        // …and the badge digit is not a separately announced node.
        composeRule.onNodeWithText("3").assertDoesNotExist()
        // It is still drawn, so it is present in the *unmerged* tree.
        composeRule.onNodeWithText("3", useUnmergedTree = true).assertExists()
    }

    @Test
    fun badgeIsHiddenWhenThereAreNoTasks() {
        themed(true) {
            HavenWindowControl(WindowControlType.Overview, "overview", onClick = {}, badge = 0)
        }
        composeRule.onNodeWithContentDescription("overview").assertExists()
        composeRule.onNodeWithText("0", useUnmergedTree = true).assertDoesNotExist()
    }

    @Test
    fun badgeCapsAtNinePlus() {
        themed(true) {
            HavenWindowControl(WindowControlType.Overview, "overview-many", onClick = {}, badge = 12)
        }
        composeRule.onNodeWithText("9+", useUnmergedTree = true).assertExists()
    }

    @Test
    fun compactAndDarkSurfaceVariantsStillExposeTheirLabel() {
        themed(false) {
            HavenWindowControl(
                type = WindowControlType.Close,
                contentDescription = "close-card",
                onClick = {},
                compact = true,
                onDarkSurface = true
            )
        }
        composeRule.onNodeWithContentDescription("close-card").assertHasClickAction()
    }

    @Test
    fun neutralCircularTerminalChromeKeepsTheSharedTargetAndLabel() {
        themed(true) {
            HavenWindowControl(
                type = WindowControlType.Close,
                contentDescription = "terminal-close",
                onClick = {},
                neutral = true,
                circular = true,
                onDarkSurface = true
            )
        }
        composeRule.onNodeWithContentDescription("terminal-close")
            .assertHasClickAction()
            .assertWidthIsAtLeast(48.dp)
            .assertHeightIsAtLeast(48.dp)
    }
}
