package com.fem.linexa.ui.screens.workspace

import com.fem.linexa.domain.resource.WorkspaceProcessSample
import com.fem.linexa.domain.runtime.TerminalState
import com.fem.linexa.domain.terminal.TerminalWindowIdentity
import com.fem.linexa.ui.screens.workspace.SessionsViewModel.SessionKind
import com.fem.linexa.ui.screens.workspace.SessionsViewModel.SessionUi
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * a session's kind comes from the launcher registry when an `appId`
 * exists (Root shell or a catalog app), and only falls back to process-name
 * guessing for an unidentified terminal. [SessionsViewModel.inferKind] is a
 * pure companion function, so this is a real JVM test, not a source pin.
 */
class SessionsKindTest {

    private val rootIdentity = TerminalWindowIdentity(
        title = "Root shell",
        appId = AppLauncherViewModel.ROOT_SHELL_APP_ID
    )
    private val appIdentity = TerminalWindowIdentity(title = "VS Code", appId = "code")

    private fun proc(name: String) = WorkspaceProcessSample(
        pid = 100,
        name = name,
        stateChar = 'S',
        cpuPercentOfDevice = null,
        memKb = null
    )

    private fun session(kind: SessionKind, identity: TerminalWindowIdentity?) = SessionUi(
        terminalId = "T1",
        label = "T1",
        kind = kind,
        state = TerminalState.Running,
        createdAt = Instant.EPOCH,
        endedAtMillis = null,
        pid = 100,
        cpuPercentOfDevice = null,
        memKb = null,
        memoryIsProportional = false,
        processCount = 0,
        processes = emptyList(),
        identity = identity
    )

    @Test
    fun `root app id wins over a bash process`() {
        assertEquals(
            SessionKind.ROOT,
            SessionsViewModel.inferKind(listOf(proc("bash")), rootIdentity)
        )
    }

    @Test
    fun `catalog app id wins over a process guess`() {
        assertEquals(
            SessionKind.APP,
            SessionsViewModel.inferKind(listOf(proc("python3")), appIdentity)
        )
    }

    @Test
    fun `identity without an app id falls back to process guessing`() {
        assertEquals(
            SessionKind.SHELL,
            SessionsViewModel.inferKind(
                listOf(proc("bash")),
                TerminalWindowIdentity(title = "plain terminal")
            )
        )
    }

    @Test
    fun `an unidentified terminal keeps the existing process inference`() {
        assertEquals(SessionKind.SHELL, SessionsViewModel.inferKind(listOf(proc("vim")), null))
        assertEquals(SessionKind.TERMINAL, SessionsViewModel.inferKind(emptyList(), null))
        assertEquals(SessionKind.CLAUDE, SessionsViewModel.inferKind(listOf(proc("claude")), null))
        assertEquals(SessionKind.PYTHON, SessionsViewModel.inferKind(listOf(proc("python3")), null))
        assertEquals(SessionKind.NODE, SessionsViewModel.inferKind(listOf(proc("node")), null))
        assertEquals(SessionKind.GIT, SessionsViewModel.inferKind(listOf(proc("git")), null))
        assertEquals(SessionKind.PACKAGE, SessionsViewModel.inferKind(listOf(proc("apt")), null))
    }

    @Test
    fun `recompute preserves a registry-derived root kind`() {
        val updated = session(SessionKind.ROOT, rootIdentity).recompute(listOf(proc("bash")))
        assertEquals(SessionKind.ROOT, updated.kind)
        assertEquals(rootIdentity, updated.identity)
    }

    @Test
    fun `recompute preserves a registry-derived app kind`() {
        val updated = session(SessionKind.APP, appIdentity).recompute(listOf(proc("bash")))
        assertEquals(SessionKind.APP, updated.kind)
        assertEquals(appIdentity, updated.identity)
    }
}
