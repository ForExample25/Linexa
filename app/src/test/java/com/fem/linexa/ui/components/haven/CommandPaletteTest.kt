package com.fem.linexa.ui.components.haven

import com.fem.linexa.domain.workspace.WorkspaceStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P4 / decision D1 — the command bar is a navigation and filter palette, never
 * a shell. The parser is pure, so the whole contract is pinned here.
 */
class CommandPaletteTest {

    @Test
    fun navigationVerbsMapToExistingDestinations() {
        assertEquals(PaletteResult.Navigate(HavenDestination.WORKSPACES), CommandPalette.parse("ws"))
        assertEquals(PaletteResult.Navigate(HavenDestination.ACTIVITY), CommandPalette.parse("act"))
        assertEquals(PaletteResult.Navigate(HavenDestination.SETTINGS), CommandPalette.parse("cfg"))
        assertEquals(PaletteResult.Navigate(HavenDestination.SETTINGS), CommandPalette.parse("set"))
    }

    @Test
    fun verbsAreCaseAndWhitespaceTolerant() {
        assertEquals(PaletteResult.Navigate(HavenDestination.ACTIVITY), CommandPalette.parse("  ACT  "))
        assertEquals(PaletteResult.Help, CommandPalette.parse("Help"))
    }

    @Test
    fun themeVerbMapsToTheThemeModeSetterOnly() {
        assertEquals(PaletteResult.SetDarkTheme(true), CommandPalette.parse("theme dark"))
        assertEquals(PaletteResult.SetDarkTheme(false), CommandPalette.parse("theme light"))
        assertEquals(PaletteResult.UnknownArguments("theme purple"), CommandPalette.parse("theme purple"))
        assertEquals(PaletteResult.UnknownArguments("theme"), CommandPalette.parse("theme"))
        assertEquals(PaletteResult.UnknownArguments("theme dark now"), CommandPalette.parse("theme dark now"))
    }

    @Test
    fun workspaceScopedVerbsNeverNavigateFromTheTopLevel() {
        listOf("files", "pkg", "term").forEach {
            assertEquals(PaletteResult.NeedsWorkspace(it), CommandPalette.parse(it))
        }
    }

    @Test
    fun workspaceScopedVerbsResolveToExistingWorkspaceAreas() {
        assertEquals(WorkspaceArea.FILES, WorkspaceArea.fromVerb("files"))
        assertEquals(WorkspaceArea.PACKAGES, WorkspaceArea.fromVerb("PKG"))
        assertEquals(WorkspaceArea.TERMINAL, WorkspaceArea.fromVerb("term"))
        assertNull(WorkspaceArea.fromVerb("ls"))
        assertNull(WorkspaceArea.fromVerb(null))
    }

    @Test
    fun commandTargetPrefersTheActiveThenTheNewestLaunchableWorkspace() {
        val broken = CommandWorkspaceCandidate("broken", WorkspaceStatus.Broken("rootfs"))
        val ready = CommandWorkspaceCandidate("ready", WorkspaceStatus.Ready)
        val installed = CommandWorkspaceCandidate("older", WorkspaceStatus.Installed)
        val installing = CommandWorkspaceCandidate("installing", WorkspaceStatus.Importing(0.4f))

        assertEquals(
            "the newest launchable row wins over a newer broken or in-progress one",
            "ready",
            resolveCommandWorkspace(null, listOf(broken, ready, installed))
        )
        assertEquals(
            "Installed is launchable too",
            "older",
            resolveCommandWorkspace(null, listOf(broken, installing, installed))
        )
        assertEquals(
            "with nothing launchable, the newest row still opens its own state",
            "broken",
            resolveCommandWorkspace(null, listOf(broken, installing))
        )
        assertEquals(
            "the active runtime wins even when it is not the newest",
            "installing",
            resolveCommandWorkspace("installing", listOf(broken, installing))
        )
        assertNull(resolveCommandWorkspace(null, emptyList()))
        assertEquals(
            "a stale active id falls back to the list",
            "ready",
            resolveCommandWorkspace("gone", listOf(ready))
        )
    }

    @Test
    fun anythingElseIsAFilterNeverAShellCommand() {
        assertEquals(PaletteResult.Filter("ubuntu"), CommandPalette.parse("ubuntu"))
        // Typical shell input must not be interpreted: it is only ever filter text.
        listOf("ls -la", "rm -rf /", "apt update", "sh -c id", "ws foo").forEach {
            val result = CommandPalette.parse(it)
            assertTrue("'$it' must be a plain filter, was $result", result is PaletteResult.Filter)
            assertEquals(it, (result as PaletteResult.Filter).text)
        }
    }

    @Test
    fun emptyInputIsEmpty() {
        assertEquals(PaletteResult.Empty, CommandPalette.parse(""))
        assertEquals(PaletteResult.Empty, CommandPalette.parse("   "))
    }

    @Test
    fun contextWordFollowsTheDestination() {
        assertEquals("ws", CommandPalette.contextWord(HavenDestination.WORKSPACES))
        assertEquals("act", CommandPalette.contextWord(HavenDestination.ACTIVITY))
        assertEquals("cfg", CommandPalette.contextWord(HavenDestination.SETTINGS))
        assertEquals("linexa", CommandPalette.PROMPT)
    }
}
