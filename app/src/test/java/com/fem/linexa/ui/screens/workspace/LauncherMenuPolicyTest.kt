package com.fem.linexa.ui.screens.workspace

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * The launcher context-menu matrix is pure and state-driven.
 *
 * The simplified menu policy is pinned here: a settled installed/running app
 * gets only Pin/Unpin and Uninstall; every settled non-installed state gets
 * only Pin/Unpin; an in-flight operation shows only its progress. Installing,
 * retrying, details and removal of launcher extras never leak back into the
 * menu.
 */
class LauncherMenuPolicyTest {

    @Test
    fun `installed menu offers only pin and uninstall`() {
        assertEquals(
            listOf(
                LauncherMenuPolicy.Item.PIN,
                LauncherMenuPolicy.Item.UNINSTALL
            ),
            LauncherMenuPolicy.items(
                state = AppState.Installed,
                pinned = false
            )
        )
    }

    @Test
    fun `a running app gets the installed menu`() {
        assertEquals(
            LauncherMenuPolicy.items(
                state = AppState.Installed,
                pinned = false
            ),
            LauncherMenuPolicy.items(
                state = AppState.Running("T1"),
                pinned = false
            )
        )
    }

    @Test
    fun `installed pinned menu flips pin to unpin and keeps uninstall`() {
        val items = LauncherMenuPolicy.items(
            state = AppState.Installed,
            pinned = true
        )
        assertEquals(
            listOf(
                LauncherMenuPolicy.Item.UNPIN,
                LauncherMenuPolicy.Item.UNINSTALL
            ),
            items
        )
        assertFalse(LauncherMenuPolicy.Item.PIN in items)
    }

    @Test
    fun `not installed menu offers only pin and never launch install uninstall or details`() {
        val items = LauncherMenuPolicy.items(
            state = AppState.NotInstalled,
            pinned = false
        )
        assertEquals(listOf(LauncherMenuPolicy.Item.PIN), items)
        assertFalse(LauncherMenuPolicy.Item.LAUNCH in items)
        assertFalse(LauncherMenuPolicy.Item.INSTALL in items)
        assertFalse(LauncherMenuPolicy.Item.UNINSTALL in items)
        assertFalse(LauncherMenuPolicy.Item.VIEW_DETAILS in items)
        assertFalse(LauncherMenuPolicy.Item.FAVORITE in items)
        assertFalse(LauncherMenuPolicy.Item.HIDE in items)
    }

    @Test
    fun `uninstalled pinned app flips pin to unpin`() {
        assertEquals(
            listOf(LauncherMenuPolicy.Item.UNPIN),
            LauncherMenuPolicy.items(
                state = AppState.NotInstalled,
                pinned = true
            )
        )
    }

    @Test
    fun `unknown install state never gets a guessed install action`() {
        val items = LauncherMenuPolicy.items(
            state = AppState.Unknown,
            pinned = false
        )
        assertEquals(listOf(LauncherMenuPolicy.Item.PIN), items)
        assertFalse(LauncherMenuPolicy.Item.INSTALL in items)
        assertFalse(LauncherMenuPolicy.Item.VIEW_DETAILS in items)
    }

    @Test
    fun `an in-flight operation exposes only progress and no mutating action`() {
        listOf(
            AppState.Installing(AppState.Phase.INSTALLING, canCancel = false),
            AppState.Verifying,
            AppState.Uninstalling,
            AppState.Updating(AppState.Phase.INSTALLING)
        ).forEach { state ->
            assertEquals(
                "progress-only menu for $state",
                listOf(LauncherMenuPolicy.Item.VIEW_PROGRESS),
                LauncherMenuPolicy.items(state, pinned = false)
            )
        }
    }

    @Test
    fun `failed install menu offers only pin and no retry launch or uninstall`() {
        val items = LauncherMenuPolicy.items(
            state = AppState.Failed("partial install"),
            pinned = false
        )
        assertEquals(listOf(LauncherMenuPolicy.Item.PIN), items)
        assertFalse(LauncherMenuPolicy.Item.INSTALL in items)
        assertFalse(LauncherMenuPolicy.Item.LAUNCH in items)
        assertFalse(LauncherMenuPolicy.Item.UNINSTALL in items)
    }

    @Test
    fun `cancelled install menu offers only pin and no retry or launch`() {
        val items = LauncherMenuPolicy.items(
            state = AppState.Cancelled(null),
            pinned = false
        )
        assertEquals(listOf(LauncherMenuPolicy.Item.PIN), items)
        assertFalse(LauncherMenuPolicy.Item.INSTALL in items)
        assertFalse(LauncherMenuPolicy.Item.LAUNCH in items)
        assertFalse(LauncherMenuPolicy.Item.UNINSTALL in items)
    }

    @Test
    fun `interrupted menu offers only pin until reconciliation`() {
        val items = LauncherMenuPolicy.items(
            state = AppState.Interrupted,
            pinned = false
        )
        assertEquals(listOf(LauncherMenuPolicy.Item.PIN), items)
        assertFalse(LauncherMenuPolicy.Item.VIEW_DETAILS in items)
        assertFalse(LauncherMenuPolicy.Item.INSTALL in items)
        assertFalse(LauncherMenuPolicy.Item.LAUNCH in items)
        assertFalse(LauncherMenuPolicy.Item.UNINSTALL in items)
    }

    @Test
    fun `legacy favorite and hidden flags never widen the simplified menu`() {
        listOf(
            AppState.Installed,
            AppState.Running("T1"),
            AppState.NotInstalled,
            AppState.Unknown,
            AppState.Interrupted,
            AppState.Failed(null),
            AppState.Cancelled(null)
        ).forEach { state ->
            val expected = if (AppStatePolicy.isInstalled(state)) {
                listOf(LauncherMenuPolicy.Item.PIN, LauncherMenuPolicy.Item.UNINSTALL)
            } else {
                listOf(LauncherMenuPolicy.Item.PIN)
            }
            assertEquals(
                "favorite/hidden flags changed the menu for $state",
                expected,
                LauncherMenuPolicy.items(
                    state = state,
                    pinned = false
                )
            )
            assertFalse("UNFAVORITE leaked for $state", LauncherMenuPolicy.Item.UNFAVORITE in expected)
            assertFalse("FAVORITE leaked for $state", LauncherMenuPolicy.Item.FAVORITE in expected)
            assertFalse("HIDE leaked for $state", LauncherMenuPolicy.Item.HIDE in expected)
            assertFalse("UNHIDE leaked for $state", LauncherMenuPolicy.Item.UNHIDE in expected)
        }
    }

    @Test
    fun `an in-flight operation does not expose hide or unhide`() {
        val items = LauncherMenuPolicy.items(
            state = AppState.Installing(AppState.Phase.QUEUED, canCancel = true),
            pinned = false
        )
        assertEquals(listOf(LauncherMenuPolicy.Item.VIEW_PROGRESS), items)
    }

    @Test
    fun `installed app without a launch command keeps only pin and uninstall`() {
        val items = LauncherMenuPolicy.items(
            state = AppState.Installed,
            pinned = false
        )
        assertEquals(
            listOf(
                LauncherMenuPolicy.Item.PIN,
                LauncherMenuPolicy.Item.UNINSTALL
            ),
            items
        )
        assertFalse("no executable path may be advertised", LauncherMenuPolicy.Item.LAUNCH in items)
        assertFalse(LauncherMenuPolicy.Item.VIEW_DETAILS in items)
    }

    @Test
    fun `the menu never repeats an item`() {
        val states = listOf(
            AppState.Installed,
            AppState.Running("T1"),
            AppState.NotInstalled,
            AppState.Unknown,
            AppState.Interrupted,
            AppState.Failed(null),
            AppState.Cancelled(null),
            AppState.Installing(AppState.Phase.INSTALLING, canCancel = false),
            AppState.Verifying,
            AppState.Uninstalling,
            AppState.Updating(AppState.Phase.INSTALLING)
        )
        states.forEach { state ->
            val items = LauncherMenuPolicy.items(state, pinned = false)
            assertEquals("duplicate item for $state", items.size, items.toSet().size)
        }
    }
}
