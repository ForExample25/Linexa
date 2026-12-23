package com.fem.linexa.ui.screens.workspace

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 *  source pins — an app with no launch command must never open a pty.
 *
 * The behavioral guarantee is covered by [AppLauncherViewModelTest]; these pins
 * keep the wiring from silently regressing to the old "plain shell fallback":
 *
 *  - `launch()` refuses a null/blank command before any session is allocated;
 *  - the tile routes a commandless installed app to its details/actions surface;
 *  - the menu stops advertising LAUNCH when no executable path exists;
 *  - the explanation exists in EN and FA.
 */
class LauncherNoLaunchSourceTest {

    private lateinit var root: File

    @Before
    fun locate() {
        val marker = "src/main/java/com/fem/linexa/ui/screens/workspace/WorkspaceScreen.kt"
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
    private fun res(p: String) = File(root, "src/main/res/$p").readText()

    @Test
    fun theViewModelRefusesACommandlessLaunchBeforeAllocatingATerminal() {
        val vm = src("ui/screens/workspace/AppLauncherViewModel.kt")
        val profile = src("domain/launcher/AppLaunchProfile.kt")
        val launchBody = vm
            .substringAfter("fun launch(")
            .substringBefore("fun launchRootShell")

        assertTrue(
            "the explicit state must be published",
            launchBody.contains("AppLaunchState.NoLaunchAction")
        )
        assertTrue(
            "P5-04 moved the null/blank rule into the one profile resolver",
            profile.contains("app.launchCommand?.trim()?.takeIf { it.isNotEmpty() }")
        )
        assertTrue(
            "the launcher must handle the typed no-command outcome",
            launchBody.contains("AppLaunchProfile.Resolution.NoCommand")
        )
        val guard = launchBody.indexOf("AppLaunchState.NoLaunchAction")
        val open = launchBody.indexOf("openTerminalForLaunch(")
        assertTrue("the guard must precede the terminal open", guard in 0 until open)
        assertFalse(
            "the old plain-shell fallback must not come back",
            launchBody.contains("plain shell")
        )
    }

    @Test
    fun theTileOpensDetailsInsteadOfATerminalForCommandlessApps() {
        val launcher = src("ui/screens/workspace/AppLauncherSegment.kt")
        assertTrue(launcher.contains("!AppStatePolicy.hasLaunchCommand(app)"))
        assertTrue(launcher.contains("installTarget = app.id"))
        assertTrue("the sheet must explain the missing command", launcher.contains("R.string.launcher_no_launch_message"))
        assertTrue("the sheet must gate Open on a real command", launcher.contains("if (canLaunch)"))
    }

    @Test
    fun theSimplifiedMenuNeverAdvertisesLaunch() {
        val policy = src("ui/screens/workspace/LauncherMenuPolicy.kt")
        assertFalse(
            "the simplified context menu never offers Launch",
            policy.contains("Item.LAUNCH")
        )
        assertFalse(
            "the simplified context menu never offers Install",
            policy.contains("Item.INSTALL")
        )
        assertTrue(policy.contains("listOf(pin, Item.UNINSTALL)"))
        assertTrue(policy.contains("listOf(pin)"))
    }

    @Test
    fun theExplanationIsLocalizedInEnglishAndPersian() {
        val en = res("values/strings.xml")
        val fa = res("values-fa/strings.xml")
        assertTrue(en.contains("name=\"launcher_no_launch_message\""))
        assertTrue(fa.contains("name=\"launcher_no_launch_message\""))
        assertTrue(en.contains("no automatic launch command"))
        assertTrue(fa.contains("فرمان اجرای خودکار ندارد"))
    }
}
