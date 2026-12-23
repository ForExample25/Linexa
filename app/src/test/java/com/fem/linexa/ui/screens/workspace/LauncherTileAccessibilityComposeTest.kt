package com.fem.linexa.ui.screens.workspace

import android.app.Application
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.fem.linexa.domain.launcher.LauncherApp
import com.fem.linexa.ui.screens.workspace.AppInstallTracker.InstalledState
import com.fem.linexa.ui.theme.LinexaTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode

/**
 * Compose semantics for one installed launcher tile.
 *
 * The tile is reachable as a single merged node with a click action, role
 * Button, the measured state as its state description, and the simplified
 * menu items as custom accessibility actions in the same order.
 *
 * This is a Robolectric/Compose test. `@ConscryptMode(OFF)` keeps it off
 * Robolectric's Conscrypt provider, whose aarch64 Linux native is not shipped
 * here, so the default JVM suite runs it on this host. Device TalkBack
 * verification is recorded separately.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], application = Application::class)
@ConscryptMode(ConscryptMode.Mode.OFF)
class LauncherTileAccessibilityComposeTest {

    @get:Rule
    val composeRule = createComposeRule()

    private fun app() = LauncherApp(
        id = "builtin:python",
        name = "Python 3",
        description = null,
        iconKey = null,
        category = "Dev Tools",
        launchCommand = "python3",
        installCommand = "apt-get install -y python3",
        removeCommand = null,
        verificationPackages = listOf("python3"),
        verificationExecutables = listOf("python3"),
        launchAsRoot = false
    )

    @Test
    fun installedTileIsOneNodeWithStateAndOnlyPinAndUninstallActions() {
        composeRule.setContent {
            LinexaTheme(darkTheme = false) {
                LauncherAppTile(
                    row = AppLauncherViewModel.AppRow(app(), InstalledState.INSTALLED),
                    revealIndex = null,
                    launchState = null,
                    installed = InstalledState.INSTALLED,
                    job = null,
                    pinned = false,
                    favorite = false,
                    hidden = false,
                    menuOpen = false,
                    onClick = {},
                    onLongPress = {},
                    onViewDetails = {},
                    onUninstall = {},
                    onTogglePinned = {},
                    onToggleFavorite = {},
                    onToggleHidden = {},
                    onAddToHomeScreen = {},
                    onEditCommand = {}
                )
            }
        }

        val node = composeRule.onNodeWithText("Python 3")
        node.assertHasClickAction()
        val config = node.fetchSemanticsNode().config

        assertEquals(Role.Button, config[SemanticsProperties.Role])
        assertEquals("Installed", config[SemanticsProperties.StateDescription])
        assertEquals(
            listOf(
                "Pin to top",
                "Uninstall"
            ),
            config[SemanticsActions.CustomActions].map { it.label }
        )
    }

    @Test
    fun notInstalledTileOffersOnlyPinAsItsMenuAction() {
        composeRule.setContent {
            LinexaTheme(darkTheme = false) {
                LauncherAppTile(
                    row = AppLauncherViewModel.AppRow(app(), InstalledState.NOT_INSTALLED),
                    revealIndex = null,
                    launchState = null,
                    installed = InstalledState.NOT_INSTALLED,
                    job = null,
                    pinned = false,
                    favorite = false,
                    hidden = false,
                    menuOpen = false,
                    onClick = {},
                    onLongPress = {},
                    onViewDetails = {},
                    onUninstall = {},
                    onTogglePinned = {},
                    onToggleFavorite = {},
                    onToggleHidden = {},
                    onAddToHomeScreen = {},
                    onEditCommand = {}
                )
            }
        }

        val node = composeRule.onNodeWithText("Python 3")
        node.assertHasClickAction()
        val config = node.fetchSemanticsNode().config

        assertEquals(Role.Button, config[SemanticsProperties.Role])
        assertEquals("Not installed", config[SemanticsProperties.StateDescription])
        assertEquals(
            listOf("Pin to top"),
            config[SemanticsActions.CustomActions].map { it.label }
        )
    }
}
