package com.fem.linexa.ui.screens.workspace

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Source pins — the launcher's long-press contract:
 *
 *  - every tile opens the menu; the install sheet is no longer a second
 *    long-press behavior for merely-uninstalled apps;
 *  - the menu is built from the pure [LauncherMenuPolicy], so names/actions
 *    cannot drift back into hand-written `if` chains;
 *  - the two misleading labels are gone (duplicate command / workspace
 *    shortcut), and uninstall under a live session gets its own warning.
 *
 * Compose runtime behavior still needs device verification; these pins
 * guard wiring only.
 */
class LauncherMenuWiringSourceTest {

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
    fun longPressAlwaysOpensTheMenu() {
        val launcher = src("ui/screens/workspace/AppLauncherSegment.kt")
        assertTrue(launcher.contains("onLongPress = { onMenuToggle(row.app.id) }"))
        assertTrue(launcher.contains("HMenu(\n            expanded = menuOpen,"))
        assertFalse(
            "installed-only gating must not come back",
            launcher.contains("expanded = menuOpen && isInstalled")
        )
        val handler = launcher
            .substringAfter("onMenuToggle = { appId ->")
            .substringBefore("menuTargetId = menuTargetId")
        assertTrue("long-press must toggle the menu", handler.contains("menuTargetId = if"))
        assertFalse(
            "long-press must not redirect an uninstalled tile to the install sheet",
            handler.contains("installTarget = appId")
        )
    }

    @Test
    fun menuIsBuiltFromThePurePolicy() {
        val launcher = src("ui/screens/workspace/AppLauncherSegment.kt")
        assertTrue(
            launcher.contains("hasLaunchCommand = AppStatePolicy.hasLaunchCommand(app)")
        )
        assertTrue(launcher.contains("LauncherMenuPolicy.Item.VIEW_DETAILS"))
        assertTrue(launcher.contains("LauncherMenuPolicy.Item.VIEW_PROGRESS"))
        assertTrue(launcher.contains("LauncherMenuPolicy.Item.DUPLICATE_COMMAND"))
        assertTrue(launcher.contains("LauncherMenuPolicy.Item.WORKSPACE_SHORTCUT"))
        assertTrue(launcher.contains("LauncherMenuPolicy.Item.HIDE"))
        assertTrue(launcher.contains("LauncherMenuPolicy.Item.UNHIDE"))
    }

    @Test
    fun hidingIsReversibleAndUsesLocalizedLabels() {
        val launcher = src("ui/screens/workspace/AppLauncherSegment.kt")
        assertTrue(launcher.contains("onToggleHidden = { pinsViewModel.toggleHidden(it.id) }"))
        assertTrue(launcher.contains("pins.isHidden(row.app.id)"))
        assertTrue(launcher.contains("R.string.launcher_show_hidden"))
        assertTrue(launcher.contains("R.string.launcher_menu_hide"))
        assertTrue(launcher.contains("R.string.launcher_menu_unhide"))

        val en = res("values/strings.xml")
        val fa = res("values-fa/strings.xml")
        listOf(
            "launcher_menu_hide",
            "launcher_menu_unhide",
            "launcher_show_hidden"
        ).forEach { key ->
            assertTrue("missing EN $key", en.contains("name=\"$key\""))
            assertTrue("missing FA $key", fa.contains("name=\"$key\""))
        }
        assertTrue(en.contains("Hide from catalog"))
        assertTrue(fa.contains("پنهان‌کردن از کاتالوگ"))
        assertFalse(en.contains("Remove from catalog"))
        assertFalse(fa.contains("حذف از کاتالوگ"))
    }

    @Test
    fun misleadingNamesAreGoneAndTheNewOnesAreLocalized() {
        val launcher = src("ui/screens/workspace/AppLauncherSegment.kt")
        assertFalse(launcher.contains("launcher_menu_edit_command"))
        assertFalse(launcher.contains("launcher_menu_home_screen"))
        assertFalse(launcher.contains("launcher_edit_command_title"))
        assertFalse(launcher.contains("launcher_edited_name"))

        val en = res("values/strings.xml")
        val fa = res("values-fa/strings.xml")
        listOf(
            "launcher_menu_duplicate_command",
            "launcher_menu_workspace_shortcut",
            "launcher_menu_view_details",
            "launcher_menu_view_progress",
            "launcher_uninstall_running_message"
        ).forEach { key ->
            assertTrue("missing EN $key", en.contains("name=\"$key\""))
            assertTrue("missing FA $key", fa.contains("name=\"$key\""))
        }
        assertTrue(en.contains("Duplicate as custom command"))
        assertTrue(en.contains("Workspace shortcut"))
        assertTrue(fa.contains("کپی به‌عنوان فرمان سفارشی"))
        assertTrue(fa.contains("میانبر فضای کار"))
    }

    @Test
    fun uninstallWarnsWhenTheAppOwnsALiveSession() {
        val launcher = src("ui/screens/workspace/AppLauncherSegment.kt")
        val vm = src("ui/screens/workspace/AppLauncherViewModel.kt")
        assertTrue(launcher.contains("launcherViewModel.hasLiveSession(uninstallApp.id)"))
        assertTrue(launcher.contains("R.string.launcher_uninstall_running_message"))
        assertTrue(vm.contains("fun hasLiveSession(appId: String): Boolean"))
        assertTrue(vm.contains("b.getPtySession(ws, terminalId)?.isAlive == true"))
    }
}
