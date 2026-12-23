package com.fem.linexa.ui.screens.workspace

import com.fem.linexa.domain.runtime.TerminalState
import com.fem.linexa.domain.terminal.TerminalWindowIdentity
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * the join between "which app opened this terminal" (the identity
 * registry) and "is that terminal's process alive" (the runtime's per-terminal
 * [TerminalState]).
 *
 * The contract is deliberately optimistic-free: only `Starting` and `Running`
 * count. A closed, stopping, stopped or errored terminal must drop the app back
 * to its measured state, never leave a stale Running tile.
 */
class AppRunningTrackerTest {

    private fun identity(appId: String?, title: String = "App") =
        TerminalWindowIdentity(title = title, appId = appId)

    @Test
    fun `no identities and no states map to no running app`() {
        assertEquals(emptyMap<String, String>(), AppRunningTracker.map(emptyMap(), emptyMap()))
    }

    @Test
    fun `only starting and running terminals count`() {
        val identities = mapOf(
            "T0" to identity("app:starting"),
            "T1" to identity("app:running"),
            "T2" to identity("app:stopping"),
            "T3" to identity("app:stopped"),
            "T4" to identity("app:error")
        )
        val states = mapOf(
            "T0" to TerminalState.Starting,
            "T1" to TerminalState.Running,
            "T2" to TerminalState.Stopping,
            "T3" to TerminalState.Stopped,
            "T4" to TerminalState.Error("boom")
        )

        assertEquals(
            mapOf("app:starting" to "T0", "app:running" to "T1"),
            AppRunningTracker.map(identities, states)
        )
    }

    @Test
    fun `a terminal with no runtime state is not running`() {
        val identities = mapOf("T0" to identity("app:python"))

        assertEquals(emptyMap<String, String>(), AppRunningTracker.map(identities, emptyMap()))
    }

    @Test
    fun `an identity without an app id is ignored`() {
        val identities = mapOf(
            "T0" to identity(null),
            "T1" to identity(""),
            "T2" to identity("   "),
            "T3" to identity("app:python")
        )
        val states = mapOf(
            "T0" to TerminalState.Running,
            "T1" to TerminalState.Running,
            "T2" to TerminalState.Running,
            "T3" to TerminalState.Running
        )

        assertEquals(mapOf("app:python" to "T3"), AppRunningTracker.map(identities, states))
    }

    @Test
    fun `a running terminal wins over a starting sibling for the same app`() {
        val identities = mapOf(
            "T0" to identity("app:python"),
            "T1" to identity("app:python")
        )
        val states = mapOf(
            "T0" to TerminalState.Starting,
            "T1" to TerminalState.Running
        )

        assertEquals(mapOf("app:python" to "T1"), AppRunningTracker.map(identities, states))
    }

    @Test
    fun `multiple running terminals keep the smallest id as representative`() {
        val identities = mapOf(
            "T7" to identity("app:python"),
            "T2" to identity("app:python")
        )
        val states = mapOf(
            "T7" to TerminalState.Running,
            "T2" to TerminalState.Running
        )

        assertEquals(mapOf("app:python" to "T2"), AppRunningTracker.map(identities, states))
    }

    @Test
    fun `independent apps keep their own live terminal`() {
        val identities = mapOf(
            "T0" to identity("app:python"),
            "T1" to identity("app:node")
        )
        val states = mapOf(
            "T0" to TerminalState.Running,
            "T1" to TerminalState.Starting
        )

        assertEquals(
            mapOf("app:python" to "T0", "app:node" to "T1"),
            AppRunningTracker.map(identities, states)
        )
    }
}
