package com.fem.linexa.ui.screens.workspace

import androidx.compose.ui.input.key.Key
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * the tile's keyboard contract, independent of the Compose runtime.
 *
 * These run on the JVM; the actual focus/key delivery is device-verified
 * (keyboard + TalkBack) because Compose UI tests cannot run on the Termux
 * aarch64 host.
 */
class LauncherTileKeysTest {

    @Test
    fun enterActivatesTheTile() {
        assertEquals(
            LauncherTileKeyCommand.ACTIVATE,
            LauncherTileKeys.command(Key.Enter, shiftPressed = false)
        )
    }

    @Test
    fun spaceActivatesTheTile() {
        assertEquals(
            LauncherTileKeyCommand.ACTIVATE,
            LauncherTileKeys.command(Key.Spacebar, shiftPressed = false)
        )
    }

    @Test
    fun shiftEnterStillActivates() {
        assertEquals(
            LauncherTileKeyCommand.ACTIVATE,
            LauncherTileKeys.command(Key.Enter, shiftPressed = true)
        )
    }

    @Test
    fun menuKeyOpensTheManagementMenu() {
        assertEquals(
            LauncherTileKeyCommand.OPEN_MENU,
            LauncherTileKeys.command(Key.Menu, shiftPressed = false)
        )
    }

    @Test
    fun shiftF10OpensTheManagementMenu() {
        assertEquals(
            LauncherTileKeyCommand.OPEN_MENU,
            LauncherTileKeys.command(Key.F10, shiftPressed = true)
        )
    }

    @Test
    fun bareF10IsNotAMenuShortcut() {
        assertNull(LauncherTileKeys.command(Key.F10, shiftPressed = false))
    }

    @Test
    fun unrelatedKeysAreLeftToThePlatform() {
        assertNull(LauncherTileKeys.command(Key.A, shiftPressed = false))
        assertNull(LauncherTileKeys.command(Key.Backspace, shiftPressed = false))
    }
}
