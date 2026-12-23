package com.fem.linexa.ui.screens.workspace

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Source pins — Root shell lives outside the Apps grid in the
 * terminal's Recent Sessions menu:
 *
 *  - Apps no longer renders the full-width Root shell button;
 *  - the terminal menu owns the only entry point and says the root is
 *    emulated (no Android privileges);
 *  - the launcher ViewModel keeps its existing launch/identity logic and the
 *    terminal surface — not the Apps effect — focuses the new root window.
 *
 * Source pins guard wiring only; device behavior (`id -u == 0`, slot/limit)
 * still requires device verification.
 */
class RootShellEntrySourceTest {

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
    fun appsGridHasNoFullWidthRootShellButton() {
        val launcher = src("ui/screens/workspace/AppLauncherSegment.kt")
        assertFalse(
            "the Root shell CTA must not be rendered by the Apps grid",
            launcher.contains("launcherViewModel.launchRootShell(")
        )
        assertFalse(
            "the Apps grid must not resolve the Root shell title anymore",
            launcher.contains("R.string.haven_root_shell")
        )
        // A root launch belongs to the terminal surface; the Apps effect must
        // skip it instead of consuming/focusing it with a second request.
        assertTrue(launcher.contains("rootShellState as? AppLaunchState.Launched"))
    }

    @Test
    fun terminalMenuOwnsTheRootShellEntryAndSaysItIsEmulated() {
        val overview = src("ui/screens/terminal/TerminalSessionOverview.kt")
        assertTrue(overview.contains("onCreateRootShell"))
        assertTrue(overview.contains("R.string.haven_root_shell"))
        assertTrue(overview.contains("R.string.terminal_root_shell_desc"))
        assertTrue(overview.contains("HMenuItem("))

        val en = res("values/strings.xml")
        val fa = res("values-fa/strings.xml")
        assertTrue(en.contains("Emulated root — no Android privileges"))
        assertTrue(fa.contains("ریشه شبیه‌سازی‌شده — بدون دسترسی‌های Android"))
    }

    @Test
    fun terminalSurfaceLaunchesAndFocusesTheRootWindow() {
        val screen = src("ui/screens/workspace/WorkspaceScreen.kt")
        assertTrue(screen.contains("rootLauncher.launchRootShell(rootShellTitle)"))
        assertTrue(screen.contains("TerminalSelectionSource.RootShellLaunch"))
        assertTrue(screen.contains("rootLauncher.consumeRootShellState()"))
        assertTrue(screen.contains("rootLauncher::dismissRootShellError"))
        assertTrue(screen.contains("onRootShell ="))

        val panel = src("ui/screens/terminal/WorkspaceTerminalPanel.kt")
        assertTrue(panel.contains("onCreateRootShell = onRootShell"))
        assertTrue(panel.contains("onCreateRootShell"))
        assertTrue(panel.contains("rootShellError"))
    }

    @Test
    fun launcherViewModelKeepsTheExistingRootLaunchMechanism() {
        val vm = src("ui/screens/workspace/AppLauncherViewModel.kt")
        assertTrue(vm.contains("const val ROOT_SHELL_APP_ID = \"linexa:root-shell\""))
        assertTrue(vm.contains("fun launchRootShell(title: String)"))
        assertTrue(vm.contains("binder.openRootTerminal(ws"))
        assertTrue(vm.contains("fun consumeRootShellState()"))
        assertTrue(vm.contains("fun dismissRootShellError()"))
    }
}
