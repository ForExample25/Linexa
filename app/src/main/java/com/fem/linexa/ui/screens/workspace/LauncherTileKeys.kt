package com.fem.linexa.ui.screens.workspace

import androidx.compose.ui.input.key.Key

/**
 * the launcher tile's keyboard contract, as a pure value.
 *
 * The tile is already focusable through `combinedClickable`'s non-touch
 * focus modifier. This object only decides which key means what, so the
 * decision is JVM-testable without a Compose runtime:
 *
 *  - `Enter` / `Space` activate the tile (launch, or open the install sheet
 *    for a not-installed/unknown app — the same action as a tap);
 *  - `Menu`, or `Shift+F10`, open the same management menu as a long-press;
 *  - everything else is left to the platform.
 *
 * Do not add bare `F10`: it is a menu key only with Shift, matching desktop
 * conventions; alone it is left for future shortcuts.
 */
enum class LauncherTileKeyCommand {
    ACTIVATE,
    OPEN_MENU
}

object LauncherTileKeys {

    fun command(key: Key, shiftPressed: Boolean): LauncherTileKeyCommand? = when {
        key == Key.Menu -> LauncherTileKeyCommand.OPEN_MENU
        key == Key.F10 && shiftPressed -> LauncherTileKeyCommand.OPEN_MENU
        key == Key.Enter || key == Key.Spacebar -> LauncherTileKeyCommand.ACTIVATE
        else -> null
    }
}
