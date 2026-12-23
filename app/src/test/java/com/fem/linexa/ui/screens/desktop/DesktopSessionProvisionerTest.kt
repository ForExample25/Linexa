package com.fem.linexa.ui.screens.desktop

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM tests for [DesktopSessionProvisioner].
 *
 * The behaviour under test is exactly the kind that "compiles and looks right"
 * while being useless on a device: an ordering bug in the candidate preference
 * hands the user `xterm` when they have XFCE installed, and a lax path filter
 * hands a whitespace-containing string to the guest daemon host as a command.
 */
class DesktopSessionProvisionerTest {

    // ---- probe command ----

    @Test
    fun probeAsksForEveryCandidateInOneExec() {
        val command = DesktopSessionProvisioner.DETECT_SESSION_COMMAND
        assertTrue(command.startsWith("for "))
        assertTrue("must use the POSIX builtin, not which", command.contains("command -v "))
        assertFalse("which may be absent on minimal images", command.contains("which "))
        DesktopSessionProvisioner.SESSION_CANDIDATES.forEach { candidate ->
            assertTrue("probe is missing $candidate", command.contains("'$candidate'"))
        }
    }

    @Test
    fun probeDoesNotHeadOneBecausePreferenceIsAppliedInKotlin() {
        // The probe emits every hit in candidate order; truncating to the first
        // line would move the preference decision into the guest's shell where
        // it cannot be tested.
        assertFalse(DesktopSessionProvisioner.DETECT_SESSION_COMMAND.contains("head"))
    }

    @Test
    fun probeInstallsNothing() {
        // A desktop environment is the user's choice (unlike Xvnc,).
        val command = DesktopSessionProvisioner.DETECT_SESSION_COMMAND
        listOf("apt", "apk", "pacman", "dnf", "zypper", "install").forEach {
            assertFalse("probe must not install: $it", command.contains(it))
        }
    }

    // ---- parseSessionPath ----

    @Test
    fun findsTheOnlyAvailableSession() {
        assertEquals(
            "/usr/bin/openbox",
            DesktopSessionProvisioner.parseSessionPath("/usr/bin/openbox\n")
        )
    }

    @Test
    fun prefersAFullSessionOverAWindowManager() {
        // A session manager brings a panel and a WM, so it is strictly better.
        val output = "/usr/bin/twm\n/usr/bin/startxfce4\n/usr/bin/openbox\n"
        assertEquals("/usr/bin/startxfce4", DesktopSessionProvisioner.parseSessionPath(output))
    }

    @Test
    fun prefersAWindowManagerOverABareXterm() {
        val output = "/usr/bin/xterm\n/usr/bin/openbox\n"
        assertEquals("/usr/bin/openbox", DesktopSessionProvisioner.parseSessionPath(output))
    }

    @Test
    fun fallsBackToXtermSoAVisibleWindowStillProvesThePipeline() {
        assertEquals("/usr/bin/xterm", DesktopSessionProvisioner.parseSessionPath("/usr/bin/xterm\n"))
    }

    @Test
    fun prefersTheDebianAlternativesSymlinkOverAConcreteWm() {
        // x-session-manager is whatever the guest's admin selected.
        val output = "/usr/bin/openbox\n/usr/bin/x-session-manager\n"
        assertEquals("/usr/bin/x-session-manager", DesktopSessionProvisioner.parseSessionPath(output))
    }

    @Test
    fun ignoresTheOrderWhichHappenedToPrint() {
        val forward = DesktopSessionProvisioner.parseSessionPath("/usr/bin/startxfce4\n/usr/bin/twm\n")
        val reversed = DesktopSessionProvisioner.parseSessionPath("/usr/bin/twm\n/usr/bin/startxfce4\n")
        assertEquals(forward, reversed)
    }

    @Test
    fun returnsNullWhenTheGuestHasNoXClientAtAll() {
        assertNull(DesktopSessionProvisioner.parseSessionPath(""))
        assertNull(DesktopSessionProvisioner.parseSessionPath("\n\n"))
    }

    @Test
    fun returnsNullRatherThanAnUnrelatedBinary() {
        assertNull(DesktopSessionProvisioner.parseSessionPath("/usr/bin/bash\n/usr/bin/vim\n"))
    }

    @Test
    fun rejectsARelativePath() {
        // A relative path would resolve against the guest's PATH inside the
        // daemon host — the ambiguity the absolute probe exists to remove.
        assertNull(DesktopSessionProvisioner.parseSessionPath("openbox\n"))
    }

    @Test
    fun rejectsAPathContainingWhitespace() {
        // It becomes a daemon command; a space would split it into arguments.
        assertNull(DesktopSessionProvisioner.parseSessionPath("/opt/my wm/openbox\n"))
    }

    @Test
    fun ignoresAnErrorLineMixedIntoTheProbeOutput() {
        val output = "which: no startxfce4 in (/usr/bin)\n/usr/bin/openbox\n"
        assertEquals("/usr/bin/openbox", DesktopSessionProvisioner.parseSessionPath(output))
    }

    @Test
    fun toleratesDuplicatePathsFromAPathWithRepeats() {
        val output = "/usr/bin/openbox\n/usr/local/bin/openbox\n"
        assertEquals("/usr/bin/openbox", DesktopSessionProvisioner.parseSessionPath(output))
    }

    // ---- daemon command ----

    @Test
    fun daemonCommandExportsTheDisplayXvncServes() {
        assertEquals(
            "env DISPLAY=:1 /usr/bin/openbox",
            DesktopSessionProvisioner.daemonCommand("/usr/bin/openbox")
        )
    }

    @Test
    fun daemonCommandDoesNotBackgroundTheSession() {
        // the session must remain the initial tracee of its PRoot host;
        // a self-backgrounding command would exit the tracee and, with
        // --kill-on-exit, tear the host down immediately.
        val command = DesktopSessionProvisioner.daemonCommand("/usr/bin/openbox")
        assertFalse(command.trimEnd().endsWith("&"))
        assertFalse(command.contains("nohup"))
        assertFalse(command.contains("setsid"))
    }

    @Test
    fun daemonCommandUsesTheSameDisplayAsTheExportPrefix() {
        // A mismatch would leave one-shot commands talking to a display nothing
        // is serving — silent, since both "succeed".
        assertTrue(
            DesktopSessionProvisioner.daemonCommand("/usr/bin/openbox")
                .contains(DesktopSessionProvisioner.exportDisplayPrefix())
        )
    }

    @Test
    fun theDaemonNameIsDistinctFromTheXServerDaemon() {
        // Both run concurrently under the daemon host; one name would
        // make the second start replace the first.
        assertFalse(DesktopSessionProvisioner.DAEMON_NAME.equals("xvnc", ignoreCase = true))
    }

    // ---- display name ----

    @Test
    fun displayNameIsTheBasename() {
        assertEquals("startxfce4", DesktopSessionProvisioner.sessionDisplayName("/usr/bin/startxfce4"))
        assertEquals("xterm", DesktopSessionProvisioner.sessionDisplayName("/usr/bin/xterm"))
    }

    @Test
    fun displayNameDistinguishesAFallbackFromARealDesktop() {
        // The status line has to be able to say "xterm", not just "running".
        assertFalse(
            DesktopSessionProvisioner.sessionDisplayName("/usr/bin/xterm") ==
                DesktopSessionProvisioner.sessionDisplayName("/usr/bin/startxfce4")
        )
    }

    // ---- XFCE compositor guard (first launch only) ----

    @Test
    fun compositorSetupQueriesBeforeSettingAndOnlyCreatesTheAbsentDefault() {
        val command = DesktopSessionProvisioner.xfceCompositorSetupCommand(":3")
        assertTrue("must export the display xfconf's D-Bus autolaunch needs: $command",
            command.startsWith("export DISPLAY=:3; "))
        val guardAt = command.indexOf("command -v xfconf-query")
        val queryAt = command.indexOf(
            "xfconf-query -c xfwm4 -p /general/use_compositing >/dev/null 2>&1"
        )
        val setAt = command.indexOf(
            "xfconf-query -c xfwm4 -p /general/use_compositing -n -t bool -s false"
        )
        assertTrue("missing xfconf-query must be a silent no-op: $command",
            guardAt in 0 until queryAt)
        assertTrue("the existing property must be queried first: $command",
            queryAt >= 0 && setAt > queryAt)
        assertTrue("the write must only run when the query failed: $command",
            command.contains("if ! xfconf-query -c xfwm4 -p /general/use_compositing >/dev/null 2>&1; then"))
        assertTrue("the boolean value must be created explicitly: $command",
            command.contains("-n -t bool -s false"))
        assertTrue("the setter failure must not block the desktop start: $command",
            command.contains("-s false >/dev/null 2>&1 || true"))
        // Never an unconditional write or a rewrite of an existing value: the
        // setter is the only `-s` and appears exactly once.
        assertEquals("only one property write exists: $command",
            1, Regex("-s ").findAll(command).count())
        assertTrue("it must be guarded by the absence check: $command",
            command.indexOf("-s false") > command.indexOf("if ! xfconf-query"))
    }

    @Test
    fun theViewModelRunsTheCompositorGuardBeforeEachSessionStart() {
        var dir: File? = File(System.getProperty("user.dir"))
        var root: File? = null
        while (dir != null) {
            if (File(dir, "src/main/java/com/fem/linexa/ui/screens/desktop/DesktopViewModel.kt").exists()) {
                root = dir; break
            }
            dir = dir.parentFile
        }
        val vm = File(root!!, "src/main/java/com/fem/linexa/ui/screens/desktop/DesktopViewModel.kt").readText()
        val calls = Regex("DesktopSessionProvisioner\\.xfceCompositorSetupCommand\\(display\\)")
            .findAll(vm).map { it.range.first }.toList()
        assertEquals("both VNC and X11 start paths must run the guard", 2, calls.size)
        calls.forEach { at ->
            val around = vm.substring(maxOf(0, at - 180), minOf(vm.length, at + 260))
            assertTrue("the guard must be fail-open via runCatching: $around",
                around.contains("runCatching {"))
            assertTrue("and executed through the workspace runtime binder: $around",
                around.contains("runtimeBinder.execCommand("))
            val nextStart = vm.indexOf("runtimeBinder.startDaemon(", at)
            assertTrue("the session must start after the guard: ${vm.substring(at, nextStart)}",
                nextStart > at && vm.substring(at, nextStart)
                    .contains("DesktopSessionProvisioner.DAEMON_NAME"))
        }
    }
}
