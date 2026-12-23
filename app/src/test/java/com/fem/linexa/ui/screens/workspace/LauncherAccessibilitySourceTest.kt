package com.fem.linexa.ui.screens.workspace

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Source pins — the launcher tile must remain reachable without touch:
 *
 *  - every menu item is also a TalkBack custom action, built from the same
 *  matrix (never a second hand-written list);
 *  - Enter/Space activate, Menu and Shift+F10 open the menu (decisions in
 *    [LauncherTileKeys], tested separately);
 *  - a mouse/trackpad secondary click opens the menu on the initial pass and
 *    consumes the event so it cannot become a primary click;
 *  - the tile is one merged node with a role/state and a >=48dp target.
 *
 * These guard wiring only. TalkBack/keyboard/right-click behavior still
 * requires device verification.
 */
class LauncherAccessibilitySourceTest {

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

    private val launcher: String
        get() = File(
            root,
            "src/main/java/com/fem/linexa/ui/screens/workspace/AppLauncherSegment.kt"
        ).readText()

    private val en: String
        get() = File(root, "src/main/res/values/strings.xml").readText()

    @Test
    fun everyMenuActionIsAlsoATalkBackCustomAction() {
        val src = launcher
        assertTrue(src.contains("hasLaunchCommand = AppStatePolicy.hasLaunchCommand(app)"))
        assertTrue(src.contains("menuActions = menuItems"))
        // a disabled menu row (Uninstall under a live session) cannot be
        // invoked, so it is the one deliberate exception to the custom-action
        // list; every enabled row still comes from the same matrix.
        assertTrue(src.contains(".filterNot { item ->"))
        assertTrue(src.contains("item == LauncherMenuPolicy.Item.UNINSTALL"))
        assertTrue(src.contains(".map { item ->"))
        assertTrue(src.contains("CustomAccessibilityAction("))
        assertTrue(src.contains("customActions = menuActions"))
        assertTrue(src.contains("role = Role.Button"))
        assertTrue(src.contains("stateDescription = subtitle"))
        // The installation state is now carried by the badge itself; it must
        // still be announced through stateDescription, but it is no longer a
        // second visible line under every name.
        assertTrue(src.contains("LauncherBadge("))
        assertFalse(src.contains("text = subtitle"))
        assertTrue(src.contains(".heightIn(min = 48.dp)"))
    }

    @Test
    fun keyboardActivationAndMenuKeysAreWiredThroughThePurePolicy() {
        val src = launcher
        assertTrue(src.contains(".onPreviewKeyEvent"))
        assertTrue(src.contains("LauncherTileKeys.command(event.key, event.isShiftPressed)"))
        assertTrue(src.contains("LauncherTileKeyCommand.ACTIVATE -> onClick()"))
        assertTrue(src.contains("LauncherTileKeyCommand.OPEN_MENU -> onLongPress()"))
        // Key-up is consumed as well; otherwise combinedClickable could
        // deliver a second click for Enter/Space.
        assertTrue(src.contains("event.nativeKeyEvent.repeatCount == 0"))
        // combinedClickable supplies the non-touch focus target; the preview
        // handler above must remain on the same chain.
        assertTrue(src.contains(".combinedClickable("))
    }

    @Test
    fun secondaryClickOpensTheMenuWithoutBecomingAPrimaryClick() {
        val src = launcher
        assertTrue(src.contains("PointerEventPass.Initial"))
        assertTrue(src.contains("event.buttons.isSecondaryPressed"))
        assertTrue(src.contains("event.changes.forEach { it.consume() }"))
        // Right-click uses the same toggle as long-press, not a parallel menu.
        assertTrue(src.contains("onLongPress()"))
        assertFalse(src.contains("onSecondaryClick"))
    }

    @Test
    fun pinnedAndFavoriteBadgesKeepTheirLabels() {
        val src = launcher
        assertTrue(src.contains("contentDescription = if (pinned)"))
        assertTrue(src.contains("R.string.grid_badge_pinned"))
        assertTrue(src.contains("R.string.grid_badge_favorite"))
        assertTrue(en.contains("name=\"grid_badge_pinned\""))
        assertTrue(en.contains("name=\"grid_badge_favorite\""))
    }
}
