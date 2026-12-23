package com.fem.linexa.ui.screens.workspace

/**
 * The launcher tile's context-menu matrix, as a pure value.
 *
 * The menu is intentionally small and state-driven:
 *
 *  - a settled installed/running app offers Pin/Unpin and Uninstall;
 *  - a settled non-installed state (also failed, cancelled, unknown or
 *    interrupted) offers only Pin/Unpin — installing or retrying stays on the
 *    tile tap / install sheet, never in this menu;
 *  - an in-flight operation owns the tile and exposes only View progress.
 *
 * The enum keeps the historical item names so the existing visual and TalkBack
 * renderers stay exhaustive, but [items] is the single source of truth for
 * what can appear in the menu.
 */
object LauncherMenuPolicy {

    enum class Item {
        LAUNCH,
        VIEW_DETAILS,
        INSTALL,
        PIN,
        UNPIN,
        FAVORITE,
        UNFAVORITE,
        WORKSPACE_SHORTCUT,
        DUPLICATE_COMMAND,
        HIDE,
        UNHIDE,
        UNINSTALL,
        VIEW_PROGRESS
    }

    fun items(
        state: AppState,
        pinned: Boolean
    ): List<Item> {
        // An in-flight operation owns the tile; the only honest next action is
        // to look at its progress. This also prevents a second Install tap.
        if (AppStatePolicy.showsProgress(state)) return listOf(Item.VIEW_PROGRESS)

        val pin = if (pinned) Item.UNPIN else Item.PIN
        return if (AppStatePolicy.isInstalled(state)) {
            listOf(pin, Item.UNINSTALL)
        } else {
            listOf(pin)
        }
    }
}
