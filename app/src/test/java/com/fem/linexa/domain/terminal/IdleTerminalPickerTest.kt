package com.fem.linexa.domain.terminal

import com.fem.linexa.domain.runtime.TerminalState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * the cap dialog may only offer terminals that are actually sitting at
 * a shell prompt. These tests are intentionally pure: no Android, no pty.
 */
class IdleTerminalPickerTest {

    private fun candidate(
        id: String,
        state: TerminalState = TerminalState.Running,
        foreground: String? = null
    ) = IdleTerminalCandidate(
        terminalId = id,
        title = "Terminal $id",
        processState = state,
        foregroundProcess = foreground
    )

    @Test
    fun onlyRunningShellsWithNoForegroundProgramAreIdle() {
        val candidates = listOf(
            candidate("bash", foreground = "bash"),
            candidate("vim", foreground = "vim"),
            candidate("null", foreground = null),
            candidate("python", foreground = "/usr/bin/python3"),
            candidate("login-shell", foreground = "-BASH"),
            candidate("zsh", foreground = "/bin/zsh"),
            candidate("htop", foreground = "htop"),
            candidate("starting", state = TerminalState.Starting, foreground = "bash"),
            candidate("stopped", state = TerminalState.Stopped, foreground = "bash")
        )

        assertEquals(
            listOf("bash", "null", "login-shell", "zsh"),
            IdleTerminalPicker.pick(candidates).map { it.terminalId }
        )
    }

    @Test
    fun anUnknownProgramIsNeverTreatedAsAnIdleShell() {
        val server = candidate("server", foreground = "my-dev-server")
        assertFalse(IdleTerminalPicker.isIdle(server))
        assertTrue(IdleTerminalPicker.pick(listOf(server)).isEmpty())
    }

    @Test
    fun aPackageManagerIsNotAnIdleShell() {
        val apt = candidate("apt", foreground = "apt")
        assertFalse(IdleTerminalPicker.isIdle(apt))
    }

    @Test
    fun theCallersWindowOrderIsPreserved() {
        val candidates = listOf(
            candidate("T4", foreground = "sh"),
            candidate("T1", foreground = "vim"),
            candidate("T0", foreground = null),
            candidate("T3", foreground = "fish")
        )
        assertEquals(
            listOf("T4", "T0", "T3"),
            IdleTerminalPicker.pick(candidates).map { it.terminalId }
        )
    }

    @Test
    fun everyShellInTheSharedPolicyIsIdle() {
        val shells = listOf(
            "sh", "bash", "zsh", "dash", "ash", "fish",
            "ksh", "mksh", "tcsh", "csh", "busybox", "login"
        )
        val candidates = shells.mapIndexed { index, shell ->
            candidate("T$index", foreground = shell)
        }
        assertEquals(shells.size, IdleTerminalPicker.pick(candidates).size)
    }
}
