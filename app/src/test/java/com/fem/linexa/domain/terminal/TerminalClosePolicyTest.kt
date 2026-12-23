package com.fem.linexa.domain.terminal

import com.fem.linexa.domain.runtime.TerminalState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 *  / pure policy tests.
 *
 * The dialog must appear only when a *meaningful* foreground program can be
 * interrupted. An idle shell, an unobservable foreground, or a terminal that
 * is no longer running must close immediately.
 */
class TerminalClosePolicyTest {

    @Test
    fun anIdleShellAtThePromptClosesImmediately() {
        val shells = listOf(
            "sh", "bash", "zsh", "dash", "ash", "fish", "ksh", "mksh",
            "tcsh", "csh", "busybox", "login"
        )
        shells.forEach { shell ->
            assertEquals(
                "$shell is an idle terminal shell",
                TerminalCloseDecision.CloseImmediately,
                TerminalClosePolicy.decide(TerminalState.Running, shell)
            )
        }
    }

    @Test
    fun blankOrUnobservableForegroundClosesImmediately() {
        assertEquals(
            TerminalCloseDecision.CloseImmediately,
            TerminalClosePolicy.decide(TerminalState.Running, null)
        )
        assertEquals(
            TerminalCloseDecision.CloseImmediately,
            TerminalClosePolicy.decide(TerminalState.Running, "")
        )
        assertEquals(
            TerminalCloseDecision.CloseImmediately,
            TerminalClosePolicy.decide(TerminalState.Running, "   ")
        )
        assertEquals(
            TerminalCloseDecision.CloseImmediately,
            TerminalClosePolicy.decide(TerminalState.Running, "/")
        )
    }

    @Test
    fun startingWithoutAForegroundProgramClosesImmediately() {
        assertEquals(
            TerminalCloseDecision.CloseImmediately,
            TerminalClosePolicy.decide(TerminalState.Starting, null)
        )
    }

    @Test
    fun everyNonLiveProcessStateClosesImmediatelyEvenWithAMeaningfulName() {
        val states = listOf(
            TerminalState.Stopping,
            TerminalState.Stopped,
            TerminalState.Error("boom")
        )
        states.forEach { state ->
            assertEquals(
                "state $state has no process to confirm",
                TerminalCloseDecision.CloseImmediately,
                TerminalClosePolicy.decide(state, "vim")
            )
        }
    }

    @Test
    fun meaningfulForegroundProgramsRequireConfirmationAndKeepTheirName() {
        listOf("vim", "python3", "node", "htop", "ssh", "sudo", "top", "less").forEach { name ->
            assertEquals(
                TerminalCloseDecision.RequiresConfirmation(name),
                TerminalClosePolicy.decide(TerminalState.Running, name)
            )
        }
    }

    @Test
    fun pathsLeadingDashesAndCaseAreNormalizedBeforeTheDecision() {
        assertEquals(
            TerminalCloseDecision.RequiresConfirmation("python3"),
            TerminalClosePolicy.decide(TerminalState.Running, "/usr/bin/python3")
        )
        assertEquals(
            TerminalCloseDecision.CloseImmediately,
            TerminalClosePolicy.decide(TerminalState.Running, "-bash")
        )
        assertEquals(
            TerminalCloseDecision.RequiresConfirmation("vim"),
            TerminalClosePolicy.decide(TerminalState.Running, "VIM")
        )
        assertEquals(
            TerminalCloseDecision.RequiresConfirmation("htop"),
            TerminalClosePolicy.decide(TerminalState.Running, " /usr/bin/HTOP ")
        )
    }

    @Test
    fun anUnknownNameIsNeverAssumedToBeAShell() {
        assertEquals(
            TerminalCloseDecision.RequiresConfirmation("mytool"),
            TerminalClosePolicy.decide(TerminalState.Running, "mytool")
        )
    }

    @Test
    fun normalizeDropsPathsDashesAndBlankInput() {
        assertEquals("bash", TerminalClosePolicy.normalize("/bin/-bash"))
        assertEquals("dpkg", TerminalClosePolicy.normalize("/usr/bin/dpkg"))
        assertEquals("node", TerminalClosePolicy.normalize(" NODE "))
        assertNull(TerminalClosePolicy.normalize(null))
        assertNull(TerminalClosePolicy.normalize("   "))
    }

    @Test
    fun packageManagerDetectionUsesTheSameNormalization() {
        assertTrue(TerminalClosePolicy.isPackageManager("apt-get"))
        assertTrue(TerminalClosePolicy.isPackageManager("/usr/bin/dpkg"))
        assertTrue(TerminalClosePolicy.isPackageManager("APK"))
        assertFalse(TerminalClosePolicy.isPackageManager("bash"))
        assertFalse(TerminalClosePolicy.isPackageManager(null))
        assertFalse(TerminalClosePolicy.isPackageManager("npm"))
    }

    @Test
    fun aPackageManagerRequiresConfirmationLikeAnyOtherProgram() {
        assertEquals(
            TerminalCloseDecision.RequiresConfirmation("apt-get"),
            TerminalClosePolicy.decide(TerminalState.Running, "apt-get")
        )
        val prompt = TerminalClosePrompt(
            terminalId = "T0",
            title = "Root shell",
            foregroundProcess = "apt-get"
        )
        assertTrue(prompt.isPackageManager)
    }
}
