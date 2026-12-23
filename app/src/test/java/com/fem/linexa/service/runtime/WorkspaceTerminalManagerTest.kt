package com.fem.linexa.service.runtime

import com.fem.linexa.test.support.FakeSettingsRepository
import com.fem.linexa.core.logging.DebugCapture
import com.fem.linexa.domain.runtime.DEFAULT_TERMINAL_ID
import com.fem.linexa.domain.runtime.GlobalTerminalLimitReachedException
import com.fem.linexa.domain.runtime.TerminalLimitReachedException
import com.fem.linexa.domain.runtime.TerminalLimits
import com.fem.linexa.domain.runtime.TerminalState
import com.fem.linexa.domain.runtime.WorkspaceNotRunningException
import com.fem.linexa.test.support.ControllableStubPtySession
import com.fem.linexa.test.support.FakeProot
import com.fem.linexa.test.support.ProotRuntimeTestHarness
import com.fem.linexa.service.runtime.container.ContainerRuntime
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * [WorkspaceTerminalManager] unit tests, exercised against the REAL
 * [com.fem.linexa.service.runtime.container.PRootContainerRuntime] through the
 * fake-PRoot harness. The harness factory is flipped to controllable stubs so
 * each test drives a terminal's exit explicitly (unexpected death → Error,
 * clean exit → Stopped, intentional close → gone).
 *
 * Covered:
 *  - create (Starting → Running) + state flow observability;
 *  - multiple terminals coexist per workspace;
 *  - terminal Error is isolated (siblings + workspace unaffected);
 *  - explicit close tears down exactly one terminal;
 *  - workspace close cascades to all terminals of that workspace only;
 *  - reopening an id replaces the previous session (no stale observer effect);
 *  - default terminal stays "T0" with a workspace-scoped PROOT_TMP_DIR;
 *  - close-race hygiene (close during start never leaks a terminal);
 *  - id allocator: monotonic, per-workspace, never reused after close;
 *  - invalid ids rejected; PtySessionSource seam (getPtySession);
 *  - workspace-end signal: closing T0 does NOT end the workspace
 *    session (the P0 SIGKILL "-9" regression), a natural T0 exit does NOT end
 *    it either (terminal lifecycle ≠ workspace lifecycle — a terminal exits,
 *    the workspace and its siblings stay alive), closeWorkspace ends it with
 *    null, per-session fresh signal, per-workspace isolation, safe to await
 *    before anything opens.
 */
class WorkspaceTerminalManagerTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var prootDir: File
    private lateinit var harness: ProotRuntimeTestHarness
    private lateinit var settings: FakeSettingsRepository
    private lateinit var manager: WorkspaceTerminalManager

    @Before
    fun setUp() {
        ProotRuntimeTestHarness.resetSeccompMemo()
        val root = tmp.newFolder("fake-proot-root")
        prootDir = FakeProot.install(root, FakeProot.Scenario.CLEAN_ALWAYS)
        harness = ProotRuntimeTestHarness(
            prootDir = prootDir,
            filesDir = tmp.newFolder("files"),
            cacheDir = tmp.newFolder("cache")
        )
        harness.create()
        // W2: manager tests drive pty exits deterministically.
        harness.ptyFactory.controllable = true
        settings = FakeSettingsRepository()
        manager = WorkspaceTerminalManager(harness.runtime, RuntimeTrace(), settings)
    }

    private fun open(
        workspaceId: String = "ws-1",
        terminalId: String = "T0"
    ): ControllableStubPtySession = runBlocking {
        manager.openTerminal(workspaceId, harness.fakeRootfs().absolutePath, terminalId, asRoot = false) as ControllableStubPtySession
    }

    private suspend fun awaitTerminalState(
        workspaceId: String,
        terminalId: String,
        predicate: (TerminalState?) -> Boolean
    ) {
        withTimeout(2_000) {
            manager.terminalStates.first { states -> predicate(states[workspaceId]?.get(terminalId)) }
        }
    }

    /**
     * CC-001: a cancelled open is not an error and must not leave a phantom
     * terminal. The runtime destroys any pty it created before propagating the
     * cancellation; the manager's job is to drop the transient Starting record
     * instead of marking Error (which the old `catch (Exception)` did).
     */
    @Test
    fun cancellationDuringOpenLeavesNoPhantomTerminalOrError() = runBlocking {
        harness.ptyFactory.beforeCreate = {
            throw kotlinx.coroutines.CancellationException("screen left during open")
        }

        val thrown = runCatching {
            manager.openTerminal("ws-1", harness.fakeRootfs().absolutePath, "T1", asRoot = false)
        }.exceptionOrNull()

        assertTrue("cancellation must propagate unchanged", thrown is kotlinx.coroutines.CancellationException)
        assertNull(
            "a cancelled open must not keep a Starting/Error record",
            manager.terminalStates.value["ws-1"]?.get("T1")
        )
        assertNull("no pty may remain registered", harness.runtime.getTerminal("ws-1", "T1"))
        assertFalse(harness.runtime.isTerminalAlive("ws-1", "T1"))
    }

    @Test
    fun openTerminalRegistersRunningSession() = runBlocking {
        val pty = open("ws-1", "T1")

        assertEquals(TerminalState.Running, manager.terminalStates.value["ws-1"]?.get("T1"))
        assertEquals(pty.pid, harness.runtime.getTerminal("ws-1", "T1")?.pid)
        assertTrue(harness.runtime.isTerminalAlive("ws-1", "T1"))
        assertEquals("manager must hand back the same pty it registered", pty, manager.getPtySession("ws-1", "T1"))
    }

    @Test
    fun openTerminalEmitsStartingThenRunning() = runBlocking {
        // Collect before opening so the transient Starting emission is observed
        // while the container launch is in flight (the open suspends on IO).
        // Inlined (not the open() helper) so the collector shares this event
        // loop; yield() lets it subscribe before the open emits Starting.
        val seenStarting = async {
            manager.terminalStates.first { states -> states["ws-1"]?.get("T1") == TerminalState.Starting }
        }
        yield()
        manager.openTerminal("ws-1", harness.fakeRootfs().absolutePath, "T1", asRoot = false)
        seenStarting.await()
        assertEquals(TerminalState.Running, manager.terminalStates.value["ws-1"]?.get("T1"))
    }

    @Test
    fun distinctTerminalsCoexistInSameWorkspace() = runBlocking {
        val t0 = open("ws-1", "T0")
        val t1 = open("ws-1", "T1")

        assertNotEquals("distinct terminals must be distinct sessions", t0.pid, t1.pid)
        assertEquals(2, manager.terminalStates.value["ws-1"]?.size)
        assertEquals(TerminalState.Running, manager.terminalStates.value["ws-1"]?.get("T0"))
        assertEquals(TerminalState.Running, manager.terminalStates.value["ws-1"]?.get("T1"))
        assertTrue(harness.runtime.isTerminalAlive("ws-1", "T0"))
        assertTrue(harness.runtime.isTerminalAlive("ws-1", "T1"))
    }

    /**
     * RN-003: the full host-side repair pipeline runs once per workspace
     * SESSION. A second terminal of the same live session reuses the
     * converged rootfs; when the workspace session is closed and a new one
     * opens, the pass runs again (the per-session self-heal guarantee).
     */
    @Test
    fun secondTerminalSkipsRepairsButANewSessionRunsThemAgain() = runBlocking {
        // One rootfs for both terminals: the `open()` helper would create a
        // distinct fake rootfs per call, which correctly forces a repair pass
        // for each path and would not exercise per-session convergence.
        val rootfs = harness.fakeRootfs().absolutePath
        val previousCapture = DebugCapture.isEnabled()
        DebugCapture.setEnabled(true)
        try {
            manager.openTerminal("ws-1", rootfs, "T0", asRoot = false)
            manager.openTerminal("ws-1", rootfs, "T1", asRoot = false)
            val trace = harness.runtimeTrace.render("ws-1")
            assertEquals(
                "the second terminal must reuse the first terminal's converged repair pass\n$trace",
                1,
                Regex("guest repair pipeline SKIP").findAll(trace).count()
            )

            // closeWorkspace ends the session and clears the converged stamp;
            // a new session over the SAME rootfs must run the full pass again,
            // then converge its own second terminal.
            manager.closeWorkspace("ws-1")
            manager.openTerminal("ws-1", rootfs, "T0", asRoot = false)
            manager.openTerminal("ws-1", rootfs, "T1", asRoot = false)
            val afterNewSession = harness.runtimeTrace.render("ws-1")
            assertEquals(
                "a new workspace session must repair again and skip only for its second terminal\n$afterNewSession",
                2,
                Regex("guest repair pipeline SKIP").findAll(afterNewSession).count()
            )
            assertEquals(
                "both terminals of the new session must be live",
                setOf(TerminalState.Running, TerminalState.Running),
                manager.terminalStates.value["ws-1"]?.values?.toSet()
            )
        } finally {
            DebugCapture.setEnabled(previousCapture)
        }
    }

    @Test
    fun terminalErrorIsIsolatedFromSiblingsAndWorkspace() = runBlocking {
        val t0 = open("ws-1", "T0")
        val t1 = open("ws-1", "T1")

        t0.completeExit(1)
        awaitTerminalState("ws-1", "T0") { it is TerminalState.Error }

        // The crashed terminal surfaces Error; the sibling is untouched.
        assertTrue(manager.terminalStates.value["ws-1"]?.get("T0") is TerminalState.Error)
        assertEquals(TerminalState.Running, manager.terminalStates.value["ws-1"]?.get("T1"))
        assertTrue("sibling must stay alive after another terminal crashed", harness.runtime.isTerminalAlive("ws-1", "T1"))
        assertFalse("crashed terminal's pty must read dead", harness.runtime.isTerminalAlive("ws-1", "T0"))
        // The workspace was NOT torn down by a terminal Error.
        assertEquals(2, manager.terminalStates.value["ws-1"]?.size)
    }

    @Test
    fun closeTerminalTearsDownOnlyThatTerminal() = runBlocking {
        val t0 = open("ws-1", "T0")
        val t1 = open("ws-1", "T1")

        manager.closeTerminal("ws-1", "T1")
        assertEquals("only the sibling remains", listOf("T0"), manager.terminalStates.value["ws-1"]?.keys?.toList())

        assertFalse(harness.runtime.isTerminalAlive("ws-1", "T1"))
        assertNull(harness.runtime.getTerminal("ws-1", "T1"))
        assertNull(manager.getPtySession("ws-1", "T1"))
        assertNull("closed terminal must vanish from the state flow", manager.terminalStates.value["ws-1"]?.get("T1"))
        // Sibling survives.
        assertTrue(harness.runtime.isTerminalAlive("ws-1", "T0"))
        assertEquals(TerminalState.Running, manager.terminalStates.value["ws-1"]?.get("T0"))
        assertEquals(t0.pid, manager.getPtySession("ws-1", "T0")?.pid)
        // Idempotent.
        manager.closeTerminal("ws-1", "T1")
        assertEquals(1, manager.terminalStates.value["ws-1"]?.size)
    }

    @Test
    fun closeWorkspaceCascadesToAllTerminalsOfThatWorkspaceOnly() = runBlocking {
        open("ws-1", "T0")
        open("ws-1", "T1")
        val other = open("ws-2", "T0")

        manager.closeWorkspace("ws-1")

        assertFalse(harness.runtime.isTerminalAlive("ws-1", "T0"))
        assertFalse(harness.runtime.isTerminalAlive("ws-1", "T1"))
        assertNull(manager.getPtySession("ws-1", "T0"))
        assertNull("closed workspace must be forgotten entirely", manager.terminalStates.value["ws-1"])
        // Unrelated workspace untouched.
        assertTrue(harness.runtime.isTerminalAlive("ws-2", "T0"))
        assertEquals(TerminalState.Running, manager.terminalStates.value["ws-2"]?.get("T0"))
        assertEquals(other.pid, manager.getPtySession("ws-2", "T0")?.pid)
        // Idempotent + safe on never-opened workspaces.
        manager.closeWorkspace("ws-1")
        manager.closeWorkspace("never-opened")
    }

    @Test
    fun reopeningSameTerminalIdReplacesPreviousSession() = runBlocking {
        val first = open("ws-1", "T1")
        val second = open("ws-1", "T1")

        assertNotEquals("replacement must be a fresh pty", first.pid, second.pid)
        assertEquals(TerminalState.Running, manager.terminalStates.value["ws-1"]?.get("T1"))
        assertEquals(second.pid, manager.getPtySession("ws-1", "T1")?.pid)
        assertEquals(second.pid, harness.runtime.getTerminal("ws-1", "T1")?.pid)

        // The replaced session's exit must not disturb the replacement (its
        // observer was cancelled on reopen).
        first.completeExit(1)
        awaitTerminalState("ws-1", "T1") { it == TerminalState.Running }

        // The replacement's own exit does transition the terminal.
        second.completeExit(2)
        awaitTerminalState("ws-1", "T1") { it is TerminalState.Error }
    }

    // ── finding 011: restart, not a dead end ────────────────────────────────

    /**
     * The audit's runtime row: restart closes the old session and creates a new
     * PTY under the same id. Same id is what preserves the tab index/title in
     * the UI; a fresh pty is what proves the dead one was replaced, not revived.
     */
    @Test
    fun restartReplacesTheDeadSessionUnderTheSameId() = runBlocking {
        val first = open("ws-1", "T1")
        first.completeExit(127)
        awaitTerminalState("ws-1", "T1") { it is TerminalState.Error }

        val restarted = manager.restartTerminal("ws-1", "T1") as ControllableStubPtySession

        assertNotEquals("restart must fork a fresh pty", first.pid, restarted.pid)
        assertEquals(TerminalState.Running, manager.terminalStates.value["ws-1"]?.get("T1"))
        assertEquals(restarted.pid, manager.getPtySession("ws-1", "T1")?.pid)
        assertEquals(restarted.pid, harness.runtime.getTerminal("ws-1", "T1")?.pid)
        assertTrue(harness.runtime.isTerminalAlive("ws-1", "T1"))
        assertEquals("the terminal id is unchanged", "T1", manager.terminalSessions.value["ws-1"]?.get("T1")?.terminalId)

        // The old session cannot be resurrected by its already-completed exit.
        first.completeExit(1)
        awaitTerminalState("ws-1", "T1") { it == TerminalState.Running }
        assertEquals(restarted.pid, manager.getPtySession("ws-1", "T1")?.pid)
    }

    /**
     * A live shell must not be killed by a stray/duplicate restart. Only the
     * Error state has a recovery card; the manager enforces that below the UI.
     */
    @Test
    fun restartRefusesALiveTerminalInsteadOfKillingIt() = runBlocking {
        val live = open("ws-1", "T1")

        val refused = runCatching { manager.restartTerminal("ws-1", "T1") }

        assertTrue("a Running terminal must be refused", refused.isFailure)
        assertTrue(refused.exceptionOrNull() is IllegalStateException)
        assertTrue("the live pty must be untouched", live.isAlive)
        assertTrue(harness.runtime.isTerminalAlive("ws-1", "T1"))
        assertEquals(live.pid, manager.getPtySession("ws-1", "T1")?.pid)
    }

    /**
     * Closing removes the error card's subject; a later restart must not
     * resurrect an id the user explicitly closed (never-reuse).
     */
    /**
     * Finding 019: the no-output banner may replace a live-but-silent pty when
     * the user explicitly presses Restart. The opt-in must fork a fresh session
     * under the same id, kill the silent one, and leave the terminal Running.
     */
    @Test
    fun restartWithAllowRunningReplacesALiveSilentSessionUnderTheSameId() = runBlocking {
        val silent = open("ws-1", "T1")

        val restarted = manager.restartTerminal("ws-1", "T1", allowRunning = true) as ControllableStubPtySession

        assertNotEquals("the silent pty must be replaced", silent.pid, restarted.pid)
        assertFalse("the replaced silent pty must be dead", silent.isAlive)
        assertTrue("the replacement must be live", harness.runtime.isTerminalAlive("ws-1", "T1"))
        assertEquals(restarted.pid, manager.getPtySession("ws-1", "T1")?.pid)
        assertEquals(TerminalState.Running, manager.terminalStates.value["ws-1"]?.get("T1"))
        assertEquals(
            "the terminal id is unchanged",
            "T1",
            manager.terminalSessions.value["ws-1"]?.get("T1")?.terminalId
        )
    }

    @Test
    fun restartOfAClosedTerminalIsRefused() = runBlocking {
        open("ws-1", "T1")
        manager.closeTerminal("ws-1", "T1")

        val refused = runCatching { manager.restartTerminal("ws-1", "T1") }

        assertTrue("a closed terminal has no error state to restart", refused.isFailure)
        assertTrue(refused.exceptionOrNull() is IllegalStateException)
        assertNull(manager.getPtySession("ws-1", "T1"))
        assertNull(manager.terminalStates.value["ws-1"]?.get("T1"))
    }

    @Test
    fun defaultTerminalIsT0WithWorkspaceScopedTmpDir() = runBlocking {
        val pty = open("ws-1", "T0")

        assertEquals("W1 default terminal id", "T0", DEFAULT_TERMINAL_ID)
        assertEquals(TerminalState.Running, manager.terminalStates.value["ws-1"]?.get(DEFAULT_TERMINAL_ID))
        assertEquals(pty.pid, manager.getPtySession("ws-1", DEFAULT_TERMINAL_ID)?.pid)
        val scope = harness.createCalls.last().env["PROOT_TMP_DIR"]
        assertTrue("launch scope must be keyed ws-1/T0, was $scope", scope?.endsWith("ws-1/T0") == true)
    }

    @Test
    fun closingWhileStartingNeverRegistersALeakedTerminal() = runBlocking {
        val rootfs = harness.fakeRootfs().absolutePath
        val openJob = launch {
            runCatching { manager.openTerminal("ws-1", rootfs, "T1", asRoot = false) }
        }
        // Run the open up to its first suspension (the container launch hops to
        // IO), then close while it is still Starting.
        yield()
        manager.closeTerminal("ws-1", "T1")
        openJob.join()

        assertNull("terminal closed during start must not be registered", manager.getPtySession("ws-1", "T1"))
        assertNull(manager.terminalStates.value["ws-1"]?.get("T1"))
        assertFalse("the late-arriving pty must have been destroyed", harness.runtime.isTerminalAlive("ws-1", "T1"))
    }

    /**
     *  validation gap: the close-during-start abort path is also
     * confirmed-only. If its own terminal close cannot confirm teardown, the
     * manager must retain the Stopping reservation/session and propagate the
     * failure instead of reporting the slot free.
     */
    @Test
    fun closingWhileStartingRetainsStoppingSlotWhenAbortCloseIsUnconfirmed() = runBlocking {
        val enteredCreate = CountDownLatch(1)
        val releaseCreate = CountDownLatch(1)
        harness.ptyFactory.beforeCreate = {
            enteredCreate.countDown()
            releaseCreate.await(5, TimeUnit.SECONDS)
        }
        val abortFails = object : ContainerRuntime by harness.runtime {
            override suspend fun closeTerminal(workspaceId: String, terminalId: String) {
                throw com.fem.linexa.service.runtime.container.ShutdownIncompleteException(
                    "abort close unconfirmed for $workspaceId/$terminalId"
                )
            }
        }
        val aborting = WorkspaceTerminalManager(abortFails, RuntimeTrace(), settings)
        val openResult = async(Dispatchers.Default) {
            runCatching {
                aborting.openTerminal(
                    "ws-1",
                    harness.fakeRootfs().absolutePath,
                    "T1",
                    asRoot = false
                )
            }
        }

        assertTrue(
            "the open must reach pty creation before the close",
            enteredCreate.await(5, TimeUnit.SECONDS)
        )
        try {
            aborting.closeTerminal("ws-1", "T1")
        } finally {
            releaseCreate.countDown()
        }

        val failure = openResult.await().exceptionOrNull()
        assertTrue(
            "an unconfirmed abort close must propagate ShutdownIncompleteException, got $failure",
            failure is com.fem.linexa.service.runtime.container.ShutdownIncompleteException
        )
        assertEquals(
            "the abort close must retain its Stopping slot",
            1,
            aborting.terminalCount("ws-1")
        )
        assertTrue(
            "the terminal state must remain Stopping",
            aborting.terminalStates.value["ws-1"]?.get("T1") is TerminalState.Stopping
        )
        assertNull("the aborted open must not register a live record", aborting.getRetainedPtySession("ws-1", "T1"))
        assertTrue("the workspace session must remain live", aborting.isWorkspaceSessionLive("ws-1"))
        assertTrue(
            "the runtime pty must remain alive until confirmed",
            harness.runtime.isTerminalAlive("ws-1", "T1")
        )

        // The retained runtime session is the owner of that pty; a confirmed
        // workspace close releases both the pty and the Stopping slot.
        aborting.closeWorkspace("ws-1")
        assertEquals("a confirmed retry releases the slot", 0, aborting.terminalCount("ws-1"))
        assertNull("no terminal state survives confirmation", aborting.terminalStates.value["ws-1"])
        assertFalse("the workspace session must be closed", aborting.isWorkspaceSessionLive("ws-1"))
        assertFalse(
            "the retained runtime pty must be destroyed after confirmation",
            harness.runtime.isTerminalAlive("ws-1", "T1")
        )
    }

    @Test
    fun nextTerminalIdSkipsLiveLaunchTerminalAndDoesNotReplaceIt() = runBlocking {
        //  bug regression: a terminal opened WITHOUT the allocator (the
        // pre-fix launch path opened "T0" directly via openTerminal's default
        // id; explicit-id opens do the same) leaves the counter untouched
        // while "T0" is live. Allocating "T0" again used to make the next
        // openTerminal REPLACE the running launch terminal (destroy → SIGKILL
        // -9 → Error → whole workspace torn down). The allocator must skip
        // the in-use terminal and hand out the next free id instead.
        val launch = open("ws-1", DEFAULT_TERMINAL_ID)

        val next = manager.nextTerminalId("ws-1")
        assertEquals("first UI-created terminal after launch must be T1 (T0 is live)", "T1", next)
        assertEquals("T2", manager.nextTerminalId("ws-1"))

        // Opening the allocated id must NOT touch the live launch terminal.
        val second = manager.openTerminal("ws-1", harness.fakeRootfs().absolutePath, next, asRoot = false)
        assertNotEquals("new terminal must be a distinct session", launch.pid, second.pid)
        assertTrue("launch terminal T0 must still be alive", harness.runtime.isTerminalAlive("ws-1", DEFAULT_TERMINAL_ID))
        assertEquals("T0 must still resolve its original pty", launch.pid, manager.getPtySession("ws-1", DEFAULT_TERMINAL_ID)?.pid)
        assertEquals(TerminalState.Running, manager.terminalStates.value["ws-1"]?.get(DEFAULT_TERMINAL_ID))
        assertEquals(2, manager.terminalStates.value["ws-1"]?.size)
    }

    @Test
    fun nextTerminalIdIsMonotonicPerWorkspaceAndNeverReusedAfterClose() = runBlocking {
        assertEquals("T0", manager.nextTerminalId("ws-1"))
        assertEquals("T1", manager.nextTerminalId("ws-1"))
        // Closing a terminal does not free its id for reuse.
        manager.closeTerminal("ws-1", "T1")
        assertEquals("T2", manager.nextTerminalId("ws-1"))
        // A different workspace has its own independent counter.
        assertEquals("T0", manager.nextTerminalId("ws-2"))
        // Workspace close resets the counter (fresh session starts at T0).
        manager.closeWorkspace("ws-1")
        assertEquals("T0", manager.nextTerminalId("ws-1"))
    }

    @Test
    fun openTerminalRejectsIdsOutsideAllowedCharset() {
        val error = runCatching {
            runBlocking { manager.openTerminal("ws-1", harness.fakeRootfs().absolutePath, "bad/../id", asRoot = false) }
        }.exceptionOrNull()
        assertTrue("expected IllegalArgumentException for an unsafe id, got $error", error is IllegalArgumentException)
    }

    @Test
    fun getPtySessionIsNullForClosedAndErroredTerminals() = runBlocking {
        val t0 = open("ws-1", "T0")

        assertEquals("running terminal resolves its pty", t0, manager.getPtySession("ws-1", "T0"))
        assertNull("unknown terminal must not resolve", manager.getPtySession("ws-1", "T9"))

        t0.completeExit(1)
        awaitTerminalState("ws-1", "T0") { it is TerminalState.Error }
        assertNull("errored terminal must not resolve a pty", manager.getPtySession("ws-1", "T0"))
    }

    // last-active terminal (notification Open restore target) ──

    @Test
    fun openTerminalMarksNewTerminalLastActive() = runBlocking {
        open("ws-1", "T0")
        open("ws-1", "T1")

        // A freshly opened terminal is the active one — the notification
        // should restore it.
        assertEquals("T1", manager.lastActiveTerminalId("ws-1"))
    }

    @Test
    fun markTerminalActiveTracksTheMostRecentlyViewedTerminal() = runBlocking {
        open("ws-1", "T0")
        open("ws-1", "T1")

        // User switches back to T0 → T0 becomes the last-active session.
        manager.markTerminalActive("ws-1", "T0")
        assertEquals("T0", manager.lastActiveTerminalId("ws-1"))

        manager.markTerminalActive("ws-1", "T1")
        assertEquals("T1", manager.lastActiveTerminalId("ws-1"))
    }

    @Test
    fun markTerminalActiveIgnoresUnknownOrClosedTerminal() = runBlocking {
        open("ws-1", "T0")
        open("ws-1", "T1")

        manager.markTerminalActive("ws-1", "T9")
        // The recorded last-active must not be poisoned by an id that isn't open.
        assertEquals("T1", manager.lastActiveTerminalId("ws-1"))

        manager.markTerminalActive("ws-1", "T0")
        manager.closeTerminal("ws-1", "T0")
        manager.markTerminalActive("ws-1", "T0")
        // Closed terminal can't be the restore target — the remaining sibling is.
        assertEquals("T1", manager.lastActiveTerminalId("ws-1"))
    }

    @Test
    fun closingLastActiveFallsBackToMostRecentlyOpenedRemainingTerminal() = runBlocking {
        open("ws-1", "T0")
        open("ws-1", "T1")
        manager.markTerminalActive("ws-1", "T0")

        manager.closeTerminal("ws-1", "T0")

        // T0 was last-active but closed → restore falls back to the remaining
        // open terminal (most recently opened = T1).
        assertEquals("T1", manager.lastActiveTerminalId("ws-1"))
        assertTrue(harness.runtime.isTerminalAlive("ws-1", "T1"))
    }

    @Test
    fun lastActiveFallsBackToDefaultWhenNothingIsOpen() = runBlocking {
        // No terminals open (e.g. workspace still Starting): T0 is the target.
        assertEquals(DEFAULT_TERMINAL_ID, manager.lastActiveTerminalId("ws-1"))

        open("ws-1", "T1")
        manager.closeWorkspace("ws-1")
        // Workspace close forgets the whole workspace → T0 fallback again.
        assertEquals(DEFAULT_TERMINAL_ID, manager.lastActiveTerminalId("ws-1"))
    }

    @Test
    fun lastActiveIsIsolatedPerWorkspace() = runBlocking {
        open("ws-1", "T0")
        open("ws-1", "T1")
        open("ws-2", "T0")

        manager.markTerminalActive("ws-1", "T0")
        manager.markTerminalActive("ws-2", "T0")
        assertEquals("T0", manager.lastActiveTerminalId("ws-1"))
        assertEquals("T0", manager.lastActiveTerminalId("ws-2"))

        manager.closeTerminal("ws-1", "T0")
        assertEquals("T1", manager.lastActiveTerminalId("ws-1"))
        assertEquals("ws-2's last-active must be unaffected", "T0", manager.lastActiveTerminalId("ws-2"))
    }

    // workspace-end signal (P0 SIGKILL "-9" regression) ──

    @Test
    fun closingT0DoesNotEndWorkspaceSessionAndSiblingsSurvive() = runBlocking {
        val t0 = open("ws-1", DEFAULT_TERMINAL_ID)
        open("ws-1", "T1")

        val ended = async { manager.awaitSessionEnd("ws-1") }
        manager.closeTerminal("ws-1", DEFAULT_TERMINAL_ID)
        yield()
        yield()

        // The P0 regression: closing the T0 tab destroyed the pty RuntimeService
        // awaited, ending the whole workspace in SIGKILL -9. The workspace-end
        // signal must NOT fire on a T0 close — the workspace stays Running.
        assertFalse("closing T0 must not end the workspace session", ended.isCompleted)
        assertTrue("sibling T1 must survive the T0 close", harness.runtime.isTerminalAlive("ws-1", "T1"))
        assertEquals(TerminalState.Running, manager.terminalStates.value["ws-1"]?.get("T1"))
        assertFalse("T0's pty is gone", harness.runtime.isTerminalAlive("ws-1", DEFAULT_TERMINAL_ID))

        // A genuine teardown still ends it — with null (intentional), never a crash.
        manager.closeWorkspace("ws-1")
        assertNull(withTimeout(2_000) { ended.await() })
    }

    @Test
    fun closingOnlyTerminalKeepsWorkspaceRunningUntilTeardown() = runBlocking {
        open("ws-1", DEFAULT_TERMINAL_ID)

        val ended = async { manager.awaitSessionEnd("ws-1") }
        // Part 15: closing the ONLY terminal leaves zero terminals; the
        // workspace session is untouched and nothing is opened in its place.
        manager.closeTerminal("ws-1", DEFAULT_TERMINAL_ID)
        yield()
        yield()
        assertFalse("closing the only terminal must not end the workspace", ended.isCompleted)
        assertTrue("the workspace session stays live with zero terminals", manager.isWorkspaceSessionLive("ws-1"))
        assertNull("no replacement may exist", manager.terminalStates.value["ws-1"])

        manager.closeWorkspace("ws-1")
        assertNull(withTimeout(2_000) { ended.await() })
        assertFalse(manager.isWorkspaceSessionLive("ws-1"))
    }

    // ── Part 15: optional terminals (the never-zero-terminals rule is gone) ──

    @Test
    fun closingLastTerminalLeavesZeroTerminalsAndOpensNoReplacement() = runBlocking {
        open("ws-1", DEFAULT_TERMINAL_ID)
        val before = harness.createCalls.size

        manager.closeTerminal("ws-1", DEFAULT_TERMINAL_ID)

        assertNull("the workspace must have zero terminal states", manager.terminalStates.value["ws-1"])
        assertNull("the workspace must have zero terminal records", manager.terminalSessions.value["ws-1"])
        assertNull(manager.getPtySession("ws-1", DEFAULT_TERMINAL_ID))
        assertNull(manager.getPtySession("ws-1", "T1"))
        assertEquals("no pty may be created by the close", before, harness.createCalls.size)
        assertEquals(0, manager.terminalCount("ws-1"))
        assertTrue("the workspace session survives", manager.isWorkspaceSessionLive("ws-1"))
    }

    @Test
    fun closingLastTerminalRepeatedlyNeverAccumulatesOrReplaces() = runBlocking {
        manager.beginWorkspaceSession("ws-1")
        val rootfs = harness.fakeRootfs().absolutePath
        repeat(3) {
            val id = manager.openNewTerminal("ws-1", rootfs)
            assertEquals(1, manager.terminalCount("ws-1"))
            manager.closeTerminal("ws-1", id)
            assertEquals("each close must leave zero terminals", 0, manager.terminalCount("ws-1"))
        }
        assertTrue(manager.isWorkspaceSessionLive("ws-1"))
        assertEquals("exactly the three explicit opens created ptys", 3, harness.createCalls.size)
    }

    @Test
    fun closingTerminalWithSiblingsLeavesSiblings() = runBlocking {
        open("ws-1", DEFAULT_TERMINAL_ID)
        open("ws-1", "T1")

        manager.closeTerminal("ws-1", "T1")
        manager.closeTerminal("ws-1", "T1")
        assertEquals(listOf(DEFAULT_TERMINAL_ID), manager.terminalStates.value["ws-1"]?.keys?.toList())
    }

    @Test
    fun closingTerminalOfNonLiveWorkspaceIsANoOp() = runBlocking {
        // Never opened: a close must not conjure a terminal (or a session).
        manager.closeTerminal("never-opened", DEFAULT_TERMINAL_ID)
        assertNull(manager.terminalStates.value["never-opened"])
        assertFalse(manager.isWorkspaceSessionLive("never-opened"))

        // Already torn down: nothing is resurrected.
        open("ws-1", DEFAULT_TERMINAL_ID)
        manager.closeWorkspace("ws-1")
        manager.closeTerminal("ws-1", DEFAULT_TERMINAL_ID)
        assertNull(manager.terminalStates.value["ws-1"])
        assertFalse(manager.isWorkspaceSessionLive("ws-1"))
    }

    @Test
    fun cleanShellExitOfLastTerminalLeavesZeroTerminalsAndNoReplacement() = runBlocking {
        val t0 = open("ws-1", DEFAULT_TERMINAL_ID)
        val before = harness.createCalls.size

        t0.completeExit(0)
        withTimeout(2_000) { manager.terminalStates.first { it["ws-1"].isNullOrEmpty() } }
        yield()

        assertEquals("a shell that exits must not be replaced", before, harness.createCalls.size)
        assertEquals(0, manager.terminalCount("ws-1"))
        assertTrue("the workspace session survives a shell exit", manager.isWorkspaceSessionLive("ws-1"))
    }

    @Test
    fun typingExitAfterAnInterruptedCommandClosesTheTerminalWithoutAnError() = runBlocking {
        // Reported: `exit` after a Ctrl+C'd command ends the shell with 130 and
        // used to show "Terminal exited unexpectedly (code 130)".
        val t0 = open("ws-1", DEFAULT_TERMINAL_ID)
        val later = java.time.Instant.now().plusSeconds(120)
        manager.nowProvider = { later }

        t0.completeExit(130)
        withTimeout(2_000) { manager.terminalStates.first { it["ws-1"].isNullOrEmpty() } }

        assertEquals(0, manager.terminalCount("ws-1"))
        assertTrue("the workspace is unaffected", manager.isWorkspaceSessionLive("ws-1"))
    }

    @Test
    fun aNonZeroExitRightAfterLaunchStaysAVisibleError() = runBlocking {
        val t0 = open("ws-1", DEFAULT_TERMINAL_ID)

        t0.completeExit(1)
        awaitTerminalState("ws-1", DEFAULT_TERMINAL_ID) { it is TerminalState.Error }

        assertEquals(1, manager.terminalCount("ws-1"))
    }

    @Test
    fun aLongLivedShellKilledOrNotFoundStillReportsAnError() = runBlocking {
        val t0 = open("ws-1", DEFAULT_TERMINAL_ID)
        val later = java.time.Instant.now().plusSeconds(120)
        manager.nowProvider = { later }

        t0.completeExit(137)
        awaitTerminalState("ws-1", DEFAULT_TERMINAL_ID) { it is TerminalState.Error }
    }

    @Test
    fun beginWorkspaceSessionOpensNoTerminalAndIsIdempotent() = runBlocking {
        val first = manager.beginWorkspaceSession("ws-1")
        val again = manager.beginWorkspaceSession("ws-1")

        assertTrue(manager.isWorkspaceSessionLive("ws-1"))
        assertEquals("re-beginning a live session must not bump the epoch", first, again)
        assertEquals(first, manager.sessionEpoch("ws-1"))
        assertEquals("starting a workspace must create no pty", 0, harness.createCalls.size)
        assertNull(manager.terminalStates.value["ws-1"])

        manager.closeWorkspace("ws-1")
        assertFalse(manager.isWorkspaceSessionLive("ws-1"))
        val next = manager.beginWorkspaceSession("ws-1")
        assertTrue("a new session has a newer epoch", next > first)
    }

    @Test
    fun newSessionGetsAFreshEndSignalWithoutAnyTerminal() = runBlocking {
        manager.beginWorkspaceSession("ws-1")
        manager.closeWorkspace("ws-1")
        manager.beginWorkspaceSession("ws-1")

        // A waiter of the NEW session must block until the NEW session ends,
        // even though no terminal was ever opened (previously the T0 open was
        // what replaced the completed signal).
        val ended = async { manager.awaitSessionEnd("ws-1") }
        yield()
        yield()
        assertFalse("the previous session's completed signal must not leak", ended.isCompleted)
        manager.closeWorkspace("ws-1")
        assertNull(withTimeout(2_000) { ended.await() })
    }

    // ── Part 16/17: explicit creation, session gate and per-workspace limit ──

    @Test
    fun openNewTerminalRequiresALiveWorkspaceSession() = runBlocking {
        val rootfs = harness.fakeRootfs().absolutePath

        val neverStarted = runCatching { manager.openNewTerminal("ws-1", rootfs) }.exceptionOrNull()
        assertTrue("a never-started workspace has no session: $neverStarted", neverStarted is WorkspaceNotRunningException)

        manager.beginWorkspaceSession("ws-1")
        manager.closeWorkspace("ws-1")
        val afterStop = runCatching { manager.openNewTerminal("ws-1", rootfs) }.exceptionOrNull()
        assertTrue("a stopped workspace must refuse a create: $afterStop", afterStop is WorkspaceNotRunningException)

        assertEquals("a refused create must not start any pty", 0, harness.createCalls.size)
        assertNull(manager.terminalStates.value["ws-1"])
    }

    @Test
    fun openNewTerminalRejectsARequestFromAnEarlierSession() = runBlocking {
        val rootfs = harness.fakeRootfs().absolutePath
        manager.beginWorkspaceSession("ws-1")
        val staleEpoch = manager.sessionEpoch("ws-1")
        manager.closeWorkspace("ws-1")
        manager.beginWorkspaceSession("ws-1")

        val thrown = runCatching { manager.openNewTerminal("ws-1", rootfs, expectedEpoch = staleEpoch) }.exceptionOrNull()

        assertTrue("a create from a previous generation must be refused: $thrown", thrown is WorkspaceNotRunningException)
        assertEquals(0, harness.createCalls.size)
        // The current epoch is accepted.
        val id = manager.openNewTerminal("ws-1", rootfs, expectedEpoch = manager.sessionEpoch("ws-1"))
        assertEquals(DEFAULT_TERMINAL_ID, id)
    }

    @Test
    fun explicitCreatesAreIndependentAndTheNewestBecomesActive() = runBlocking {
        manager.beginWorkspaceSession("ws-1")
        val rootfs = harness.fakeRootfs().absolutePath

        val a = manager.openNewTerminal("ws-1", rootfs)
        val b = manager.openNewTerminal("ws-1", rootfs)

        assertEquals(listOf("T0", "T1"), listOf(a, b))
        assertEquals(b, manager.lastActiveTerminalId("ws-1"))
        assertNotEquals(manager.getPtySession("ws-1", a)?.pid, manager.getPtySession("ws-1", b)?.pid)
        manager.markTerminalActive("ws-1", a)
        assertEquals("switching preserves identity", a, manager.lastActiveTerminalId("ws-1"))
        assertEquals(setOf(TerminalState.Running), manager.terminalStates.value["ws-1"]?.values?.toSet())
    }

    @Test
    fun limitAllowsExactlyTheConfiguredNumberOfTerminalsAndRejectsTheNextBeforeAnyPty() = runBlocking {
        manager.beginWorkspaceSession("ws-1")
        val rootfs = harness.fakeRootfs().absolutePath
        val max = manager.maxTerminalsPerWorkspace
        assertEquals("the conservative default", TerminalLimits.DEFAULT_PER_WORKSPACE, max)

        val ids = (1..max).map { manager.openNewTerminal("ws-1", rootfs) }
        assertEquals(max, ids.size)
        assertEquals(max, manager.terminalCount("ws-1"))
        val ptysBefore = harness.createCalls.size

        val thrown = runCatching { manager.openNewTerminal("ws-1", rootfs) }.exceptionOrNull()

        assertTrue("the next create must be rejected: $thrown", thrown is TerminalLimitReachedException)
        assertEquals(max, (thrown as TerminalLimitReachedException).limit)
        assertTrue("the diagnostic names the limit", thrown.message!!.contains("($max)"))
        assertEquals("rejection happens BEFORE any pty is started", ptysBefore, harness.createCalls.size)
        assertEquals(max, manager.terminalCount("ws-1"))
        assertEquals("existing sessions are untouched", setOf(TerminalState.Running), manager.terminalStates.value["ws-1"]?.values?.toSet())
        // The rejected request must not have burned an id.
        manager.closeTerminal("ws-1", ids.last())
        assertEquals("T$max", manager.openNewTerminal("ws-1", rootfs))
    }

    @Test
    fun closingOneTerminalFreesExactlyOneSlot() = runBlocking {
        manager.beginWorkspaceSession("ws-1")
        val rootfs = harness.fakeRootfs().absolutePath
        val max = manager.maxTerminalsPerWorkspace
        val ids = (1..max).map { manager.openNewTerminal("ws-1", rootfs) }

        manager.closeTerminal("ws-1", ids[2])
        assertEquals(max - 1, manager.terminalCount("ws-1"))
        manager.openNewTerminal("ws-1", rootfs)
        assertEquals(max, manager.terminalCount("ws-1"))
        assertTrue(runCatching { manager.openNewTerminal("ws-1", rootfs) }.exceptionOrNull() is TerminalLimitReachedException)
    }

    @Test
    fun limitIsPerWorkspace() = runBlocking {
        val rootfs = harness.fakeRootfs().absolutePath
        manager.beginWorkspaceSession("ws-1")
        manager.beginWorkspaceSession("ws-2")
        val max = manager.maxTerminalsPerWorkspace
        repeat(max) { manager.openNewTerminal("ws-1", rootfs) }

        // ws-1 is full; ws-2 is unaffected.
        manager.openNewTerminal("ws-2", rootfs)
        assertEquals(1, manager.terminalCount("ws-2"))
        assertEquals(max, manager.terminalCount("ws-1"))
    }

    // settings-backed per-workspace cap + global ceiling ───────────

    @Test
    fun everySelectablePerWorkspaceLimitIsEnforcedExactly() = runBlocking {
        val rootfs = harness.fakeRootfs().absolutePath
        val ptysBefore = harness.createCalls.size

        for (limit in 3..8) {
            settings.setTerminalLimit(limit)
            assertEquals("the runtime reads the configured value", limit, manager.maxTerminalsPerWorkspace)
            val workspaceId = "ws-limit-$limit"
            manager.beginWorkspaceSession(workspaceId)
            repeat(limit) { manager.openNewTerminal(workspaceId, rootfs) }
            assertEquals(limit, manager.terminalCount(workspaceId))

            val thrown = runCatching { manager.openNewTerminal(workspaceId, rootfs) }.exceptionOrNull()
            assertTrue("$limit+1 must be refused: $thrown", thrown is TerminalLimitReachedException)
            assertEquals(limit, (thrown as TerminalLimitReachedException).limit)
            assertEquals("the refusal starts no pty", limit, manager.terminalCount(workspaceId))
            manager.closeWorkspace(workspaceId)
            assertEquals("workspace teardown releases its slots", 0, manager.globalTerminalCount())
        }

        assertEquals(
            "one pty per allowed terminal, none for the refusals",
            (3..8).sum(),
            harness.createCalls.size - ptysBefore
        )
    }

    @Test
    fun changingTheSettingAppliesToTheNextCreateWithoutRestart() = runBlocking {
        manager.beginWorkspaceSession("ws-1")
        val rootfs = harness.fakeRootfs().absolutePath
        val initialMax = manager.maxTerminalsPerWorkspace
        repeat(initialMax) { manager.openNewTerminal("ws-1", rootfs) }
        assertTrue(runCatching { manager.openNewTerminal("ws-1", rootfs) }.exceptionOrNull() is TerminalLimitReachedException)

        // Raising the cap takes effect immediately: no workspace restart.
        settings.setTerminalLimit(7)
        assertEquals(7, manager.terminalLimit.first())
        assertEquals(7, manager.maxTerminalsPerWorkspace)
        manager.openNewTerminal("ws-1", rootfs)
        manager.openNewTerminal("ws-1", rootfs)
        assertEquals(7, manager.terminalCount("ws-1"))
        val atSeven = runCatching { manager.openNewTerminal("ws-1", rootfs) }.exceptionOrNull()
        assertTrue("the raised cap is the enforced one: $atSeven", atSeven is TerminalLimitReachedException)
        assertEquals(7, (atSeven as TerminalLimitReachedException).limit)

        // Lowering the cap does not kill existing sessions, but the next open
        // is refused against the new, smaller value.
        settings.setTerminalLimit(3)
        assertEquals(3, manager.maxTerminalsPerWorkspace)
        assertEquals("existing terminals are untouched", 7, manager.terminalCount("ws-1"))
        val atThree = runCatching { manager.openNewTerminal("ws-1", rootfs) }.exceptionOrNull()
        assertTrue("the lowered cap is the enforced one: $atThree", atThree is TerminalLimitReachedException)
        assertEquals(3, (atThree as TerminalLimitReachedException).limit)
        assertEquals(7, manager.terminalCount("ws-1"))
    }

    @Test
    fun globalCeilingRejectsAcrossWorkspacesAndReleasesOnCloseAndTeardown() = runBlocking {
        settings.setTerminalLimit(8)
        val rootfs = harness.fakeRootfs().absolutePath
        val ceiling = manager.globalTerminalLimit
        assertEquals("the provisional global ceiling", TerminalLimits.GLOBAL_CEILING, ceiling)
        manager.beginWorkspaceSession("ws-1")
        manager.beginWorkspaceSession("ws-2")
        manager.beginWorkspaceSession("ws-3")

        repeat(8) { manager.openNewTerminal("ws-1", rootfs) }
        repeat(4) { manager.openNewTerminal("ws-2", rootfs) }
        assertEquals(ceiling, manager.globalTerminalCount())
        val ptysBefore = harness.createCalls.size

        // ws-2 is below its own 8-terminal setting; the global budget is what
        // refuses this open, so the typed error must be the global one.
        val globalRefusal = runCatching { manager.openNewTerminal("ws-2", rootfs) }.exceptionOrNull()
        assertTrue("expected the global ceiling: $globalRefusal", globalRefusal is GlobalTerminalLimitReachedException)
        assertEquals(ceiling, (globalRefusal as GlobalTerminalLimitReachedException).limit)
        assertEquals("no pty may start for a global refusal", ptysBefore, harness.createCalls.size)
        assertTrue(
            "a third workspace is refused too",
            runCatching { manager.openNewTerminal("ws-3", rootfs) }.exceptionOrNull() is GlobalTerminalLimitReachedException
        )
        assertEquals(ceiling, manager.globalTerminalCount())

        // Closing any terminal frees exactly one global slot.
        manager.closeTerminal("ws-1", "T0")
        assertEquals(ceiling - 1, manager.globalTerminalCount())
        manager.openNewTerminal("ws-2", rootfs)
        assertEquals(ceiling, manager.globalTerminalCount())
        assertEquals("ws-2 holds its four plus the freed slot", 4 + 1, manager.terminalCount("ws-2"))

        // Workspace teardown releases every slot it held, not just the pty it
        // happened to be closing last.
        manager.closeWorkspace("ws-2")
        assertEquals("ws-1 keeps its eight minus the one closed", 8 - 1, manager.globalTerminalCount())
        assertEquals(8 - 1, manager.terminalCount("ws-1"))
        assertEquals(
            "workspace teardown must not leak global slots",
            8 - 1,
            manager.globalTerminalCount()
        )
    }

    @Test
    fun replaceOnOpenAndRestartConsumeNoGlobalSlotEvenAtTheCeiling() = runBlocking {
        settings.setTerminalLimit(8)
        val rootfs = harness.fakeRootfs().absolutePath
        val ceiling = manager.globalTerminalLimit
        manager.beginWorkspaceSession("ws-1")
        manager.beginWorkspaceSession("ws-2")
        repeat(8) { manager.openNewTerminal("ws-1", rootfs) }
        repeat(4) { manager.openNewTerminal("ws-2", rootfs) }
        assertEquals(ceiling, manager.globalTerminalCount())

        // W1 replace-on-open: the same id may be reopened while the global
        // budget is full; it re-uses its own slot.
        manager.openTerminal("ws-1", rootfs, "T0", asRoot = false)
        assertEquals(ceiling, manager.globalTerminalCount())
        assertEquals(8, manager.terminalCount("ws-1"))

        // A *new* id in ws-2 (below its local cap) is still refused globally.
        val refusal = runCatching { manager.openTerminal("ws-2", rootfs, "T9", asRoot = false) }.exceptionOrNull()
        assertTrue("expected the global ceiling: $refusal", refusal is GlobalTerminalLimitReachedException)

        // Restarting an errored terminal is also a replace, not a new slot.
        (manager.getPtySession("ws-1", "T1") as ControllableStubPtySession).completeExit(137)
        awaitTerminalState("ws-1", "T1") { it is TerminalState.Error }
        manager.restartTerminal("ws-1", "T1", rootfsPathOverride = rootfs)
        assertEquals(TerminalState.Running, manager.terminalStates.value["ws-1"]?.get("T1"))
        assertEquals("a restart needs no spare global slot", ceiling, manager.globalTerminalCount())
    }

    @Test
    fun concurrentCloseAndOpenAtTheGlobalCeilingNeverOvershootsOrLeaks() = runBlocking {
        settings.setTerminalLimit(8)
        val rootfs = harness.fakeRootfs().absolutePath
        val ceiling = manager.globalTerminalLimit
        manager.beginWorkspaceSession("ws-1")
        manager.beginWorkspaceSession("ws-2")
        repeat(8) { manager.openNewTerminal("ws-1", rootfs) }
        repeat(4) { manager.openNewTerminal("ws-2", rootfs) }
        assertEquals(ceiling, manager.globalTerminalCount())

        val closeJob = async(Dispatchers.Default) { manager.closeTerminal("ws-1", "T0") }
        val openResults = (1..6).map {
            async(Dispatchers.Default) { runCatching { manager.openNewTerminal("ws-2", rootfs) } }
        }
        closeJob.await()
        val results = openResults.map { it.await() }

        val successes = results.count { it.isSuccess }
        assertTrue("only the one freed slot can be taken, got $successes", successes <= 1)
        results.filter { it.isFailure }.forEach { result ->
            assertTrue(
                "a refusal at the ceiling must be the global typed error: ${result.exceptionOrNull()}",
                result.exceptionOrNull() is GlobalTerminalLimitReachedException
            )
        }
        assertEquals("the closed terminal is gone", 8 - 1, manager.terminalCount("ws-1"))
        assertEquals(4 + successes, manager.terminalCount("ws-2"))
        assertEquals(ceiling - 1 + successes, manager.globalTerminalCount())
        assertTrue("never above the ceiling", manager.globalTerminalCount() <= ceiling)
    }

    @Test
    fun concurrentCloseTerminalAndCloseWorkspaceDoNotLoseOrDoubleCountSlots() = runBlocking {
        settings.setTerminalLimit(8)
        val rootfs = harness.fakeRootfs().absolutePath
        manager.beginWorkspaceSession("ws-1")
        manager.beginWorkspaceSession("ws-2")
        repeat(8) { manager.openNewTerminal("ws-1", rootfs) }
        repeat(4) { manager.openNewTerminal("ws-2", rootfs) }

        val closeTerminal = async(Dispatchers.Default) { manager.closeTerminal("ws-1", "T0") }
        val closeWorkspace = async(Dispatchers.Default) { manager.closeWorkspace("ws-1") }
        closeTerminal.await()
        closeWorkspace.await()

        assertNull("the workspace is gone", manager.terminalStates.value["ws-1"])
        assertEquals(0, manager.terminalCount("ws-1"))
        assertEquals("the sibling workspace is untouched", 4, manager.terminalCount("ws-2"))
        assertEquals("no slot leaked or double-counted", 4, manager.globalTerminalCount())
    }

    @Test
    fun concurrentCreatesNeverExceedTheLimit() = runBlocking {
        manager.beginWorkspaceSession("ws-1")
        val rootfs = harness.fakeRootfs().absolutePath

        // A rapid-tap storm: 20 simultaneous Open Terminal requests.
        val results = (1..20).map {
            async(kotlinx.coroutines.Dispatchers.Default) { runCatching { manager.openNewTerminal("ws-1", rootfs) } }
        }.map { it.await() }

        val ok = results.count { it.isSuccess }
        val limited = results.count { it.exceptionOrNull() is TerminalLimitReachedException }
        val max = manager.maxTerminalsPerWorkspace
        assertEquals("exactly the limit may succeed", max, ok)
        assertEquals("everything else is rejected by the limit, not by chance", 20 - max, limited)
        assertEquals(max, manager.terminalCount("ws-1"))
        assertEquals("never more than the limit of ptys ever started", max, harness.createCalls.size)
        assertEquals("allocated ids are unique", max, results.filter { it.isSuccess }.map { it.getOrThrow() }.toSet().size)
    }

    @Test
    fun failedCreateReleasesItsSlotAndLeavesNoPhantomTerminal() = runBlocking {
        manager.beginWorkspaceSession("ws-1")
        val rootfs = harness.fakeRootfs().absolutePath
        val existing = manager.openNewTerminal("ws-1", rootfs)

        harness.ptyFactory.beforeCreate = { throw IllegalStateException("boom") }
        val thrown = runCatching { manager.openNewTerminal("ws-1", rootfs) }.exceptionOrNull()
        harness.ptyFactory.beforeCreate = null

        assertTrue("the original failure surfaces: $thrown", thrown is IllegalStateException && thrown.message == "boom")
        assertEquals("the failed create must not hold a slot", 1, manager.terminalCount("ws-1"))
        assertEquals(
            "previous sessions are retained and no Error terminal was added",
            mapOf(existing to TerminalState.Running),
            manager.terminalStates.value["ws-1"]
        )
        // The slot is genuinely reusable: fill to the limit afterwards.
        val max = manager.maxTerminalsPerWorkspace
        repeat(max - 1) { manager.openNewTerminal("ws-1", rootfs) }
        assertEquals(max, manager.terminalCount("ws-1"))
    }

    @Test
    fun failedCreatesNeverLeakSlotsEvenWhenRepeated() = runBlocking {
        manager.beginWorkspaceSession("ws-1")
        val rootfs = harness.fakeRootfs().absolutePath
        harness.ptyFactory.beforeCreate = { throw IllegalStateException("boom") }
        repeat(10) { runCatching { manager.openNewTerminal("ws-1", rootfs) } }
        harness.ptyFactory.beforeCreate = null

        assertEquals(0, manager.terminalCount("ws-1"))
        val max = manager.maxTerminalsPerWorkspace
        repeat(max) { manager.openNewTerminal("ws-1", rootfs) }
        assertEquals(max, manager.terminalCount("ws-1"))
    }

    @Test
    fun cancelledCreateReleasesItsSlot() = runBlocking {
        manager.beginWorkspaceSession("ws-1")
        val rootfs = harness.fakeRootfs().absolutePath
        harness.ptyFactory.beforeCreate = { throw kotlinx.coroutines.CancellationException("screen left") }
        val thrown = runCatching { manager.openNewTerminal("ws-1", rootfs) }.exceptionOrNull()
        harness.ptyFactory.beforeCreate = null

        assertTrue(thrown is kotlinx.coroutines.CancellationException)
        assertEquals("a cancelled create must free its reservation", 0, manager.terminalCount("ws-1"))
        assertNull(manager.terminalStates.value["ws-1"])
        val max = manager.maxTerminalsPerWorkspace
        repeat(max) { manager.openNewTerminal("ws-1", rootfs) }
        assertEquals(max, manager.terminalCount("ws-1"))
    }

    @Test
    fun anErroredTerminalHoldsItsSlotUntilItIsClosed() = runBlocking {
        manager.beginWorkspaceSession("ws-1")
        val rootfs = harness.fakeRootfs().absolutePath
        val max = manager.maxTerminalsPerWorkspace
        repeat(max) { manager.openNewTerminal("ws-1", rootfs) }
        (manager.getPtySession("ws-1", "T0") as ControllableStubPtySession).completeExit(137)
        awaitTerminalState("ws-1", "T0") { it is TerminalState.Error }

        assertEquals("a dead-but-visible terminal still occupies a slot", max, manager.terminalCount("ws-1"))
        assertTrue(runCatching { manager.openNewTerminal("ws-1", rootfs) }.exceptionOrNull() is TerminalLimitReachedException)

        // Restarting it re-uses ITS slot (same id) — it needs no spare one.
        manager.restartTerminal("ws-1", "T0", rootfsPathOverride = rootfs)
        assertEquals(TerminalState.Running, manager.terminalStates.value["ws-1"]?.get("T0"))
        assertEquals(max, manager.terminalCount("ws-1"))

        // Closing frees it.
        manager.closeTerminal("ws-1", "T0")
        assertEquals(max - 1, manager.terminalCount("ws-1"))
    }

    @Test
    fun trustedOpenOfANewIdBeyondTheLimitIsAlsoRejected() = runBlocking {
        val rootfs = harness.fakeRootfs().absolutePath
        val max = manager.maxTerminalsPerWorkspace
        repeat(max) { open("ws-1", "T$it") }

        val thrown = runCatching { manager.openTerminal("ws-1", rootfs, "T9", asRoot = false) }.exceptionOrNull()
        assertTrue("the runtime enforces the limit on the primitive too: $thrown", thrown is TerminalLimitReachedException)
        // Replacing an id that already holds a slot is not an extra terminal.
        manager.openTerminal("ws-1", rootfs, "T0", asRoot = false)
        assertEquals(max, manager.terminalCount("ws-1"))
    }

    @Test
    fun openAfterWorkspaceStopIsRefusedAndStopIsCompleteWithZeroTerminals() = runBlocking {
        manager.beginWorkspaceSession("ws-1")
        val ended = async { manager.awaitSessionEnd("ws-1") }

        // Stop with zero terminals: complete cleanup, signal fires.
        manager.closeWorkspace("ws-1")
        assertNull(withTimeout(2_000) { ended.await() })
        assertFalse(manager.isWorkspaceSessionLive("ws-1"))
        assertTrue(
            runCatching { manager.openNewTerminal("ws-1", harness.fakeRootfs().absolutePath) }.exceptionOrNull()
                is WorkspaceNotRunningException
        )
    }

    @Test
    fun replacementOpenedForARestartedTerminalUsesTheWorkspaceLaunchRootfs() = runBlocking {
        val rootfs = harness.fakeRootfs().absolutePath
        manager.openTerminal("ws-1", rootfs, DEFAULT_TERMINAL_ID, asRoot = false)
        (manager.getPtySession("ws-1", DEFAULT_TERMINAL_ID) as ControllableStubPtySession).completeExit(1)
        awaitTerminalState("ws-1", DEFAULT_TERMINAL_ID) { it is TerminalState.Error }

        manager.restartTerminal("ws-1", DEFAULT_TERMINAL_ID)

        val scope = harness.createCalls.last().env["PROOT_TMP_DIR"]
        assertTrue("restart scope must stay keyed ws-1/T0, was $scope", scope?.endsWith("ws-1/T0") == true)
    }

    @Test
    fun closingSiblingTerminalDoesNotEndWorkspaceSession() = runBlocking {
        open("ws-1", DEFAULT_TERMINAL_ID)
        open("ws-1", "T1")

        val ended = async { manager.awaitSessionEnd("ws-1") }
        manager.closeTerminal("ws-1", "T1")
        yield()
        yield()

        assertFalse("closing a sibling must not end the workspace", ended.isCompleted)
        assertTrue("T0 stays alive when only T1 closes", harness.runtime.isTerminalAlive("ws-1", DEFAULT_TERMINAL_ID))
        assertEquals(TerminalState.Running, manager.terminalStates.value["ws-1"]?.get(DEFAULT_TERMINAL_ID))

        // Tear down so the awaitSessionEnd waiter completes: runBlocking waits
        // for ALL its children before returning, so an uncompleted waiter would
        // hang the JVM test worker forever (a genuine workspace end must release
        // it — teardown with null, never a crash code).
        manager.closeWorkspace("ws-1")
        assertNull(withTimeout(2_000) { ended.await() })
    }

    @Test
    fun siblingNaturalExitKeepsWorkspaceAliveAndT0Survives() = runBlocking {
        open("ws-1", DEFAULT_TERMINAL_ID)
        val t1 = open("ws-1", "T1")

        val ended = async { manager.awaitSessionEnd("ws-1") }
        t1.completeExit(3)
        awaitTerminalState("ws-1", "T1") { it is TerminalState.Error }

        // a sibling (T1) natural exit is a terminal event only.
        assertFalse("T1 natural exit must not end the workspace session", ended.isCompleted)
        assertTrue("T0 must survive T1's natural exit", harness.runtime.isTerminalAlive("ws-1", DEFAULT_TERMINAL_ID))
        assertEquals(TerminalState.Running, manager.terminalStates.value["ws-1"]?.get(DEFAULT_TERMINAL_ID))
        assertFalse("T1's pty is gone after its natural exit", harness.runtime.isTerminalAlive("ws-1", "T1"))
        assertTrue(
            "T1's failure must remain observable as TerminalState.Error",
            manager.terminalStates.value["ws-1"]?.get("T1") is TerminalState.Error
        )

        manager.closeWorkspace("ws-1")
        assertNull("explicit close ends the session with null", withTimeout(2_000) { ended.await() })
    }

    @Test
    fun t0CleanNaturalExitKeepsWorkspaceAliveAndSiblingsSurvive() = runBlocking {
        val t0 = open("ws-1", DEFAULT_TERMINAL_ID)
        open("ws-1", "T1")

        val ended = async { manager.awaitSessionEnd("ws-1") }
        t0.completeExit(0)
        // A clean exit surfaces as Stopped and is then PRUNED from the state map
        // (bookkeeping) — a conflated StateFlow may never show the
        // transient Stopped to a late subscriber, so synchronize on the durable
        // outcome instead: T0 is no longer Running (Stopped or already removed).
        awaitTerminalState("ws-1", DEFAULT_TERMINAL_ID) { it != TerminalState.Running }

        // a natural T0 exit is a TERMINAL event, not a workspace event.
        // The workspace session and its siblings must survive it.
        assertFalse("T0 clean exit must not end the workspace session", ended.isCompleted)
        assertTrue("sibling T1 must survive T0's natural exit", harness.runtime.isTerminalAlive("ws-1", "T1"))
        assertEquals(TerminalState.Running, manager.terminalStates.value["ws-1"]?.get("T1"))
        assertFalse("T0's pty is gone after its natural exit", harness.runtime.isTerminalAlive("ws-1", DEFAULT_TERMINAL_ID))

        // Only an explicit workspace close ends the session — with null.
        manager.closeWorkspace("ws-1")
        assertNull("explicit close ends the session with null", withTimeout(2_000) { ended.await() })
    }

    @Test
    fun t0NonZeroNaturalExitKeepsWorkspaceAliveButSurfacesTerminalError() = runBlocking {
        open("ws-1", DEFAULT_TERMINAL_ID)
        open("ws-1", "T1")

        val ended = async { manager.awaitSessionEnd("ws-1") }
        (manager.getPtySession("ws-1", DEFAULT_TERMINAL_ID) as ControllableStubPtySession).completeExit(7)
        awaitTerminalState("ws-1", DEFAULT_TERMINAL_ID) { it is TerminalState.Error }

        // even a non-zero T0 exit is a TERMINAL failure — it surfaces on
        // the terminal (observable), but must NOT end the workspace or touch
        // siblings. Genuine failures are visible, not destructive.
        assertFalse("T0 crash must not end the workspace session", ended.isCompleted)
        assertTrue("sibling T1 must survive T0's crash", harness.runtime.isTerminalAlive("ws-1", "T1"))
        assertEquals(TerminalState.Running, manager.terminalStates.value["ws-1"]?.get("T1"))
        assertTrue(
            "T0's failure must remain observable as TerminalState.Error",
            manager.terminalStates.value["ws-1"]?.get(DEFAULT_TERMINAL_ID) is TerminalState.Error
        )

        manager.closeWorkspace("ws-1")
        assertNull(withTimeout(2_000) { ended.await() })
    }

    @Test
    fun closeWorkspaceCompletesWorkspaceEndWithNull() = runBlocking {
        open("ws-1", DEFAULT_TERMINAL_ID)

        val ended = async { manager.awaitSessionEnd("ws-1") }
        manager.closeWorkspace("ws-1")

        assertNull("intentional teardown must read as null (not a crash code)", withTimeout(2_000) { ended.await() })
    }

    @Test
    fun workspaceEndSignalIsFreshPerSession() = runBlocking {
        open("ws-1", DEFAULT_TERMINAL_ID)
        manager.closeWorkspace("ws-1")

        val t0 = open("ws-1", DEFAULT_TERMINAL_ID)
        val ended = async { manager.awaitSessionEnd("ws-1") }
        t0.completeExit(0)
        // Same pruning-conflation caveat as the T0-sibling test: wait for the
        // durable "no longer Running" outcome, not the transient Stopped value.
        awaitTerminalState("ws-1", DEFAULT_TERMINAL_ID) { it != TerminalState.Running }

        // A fresh session must NOT inherit session 1's completed signal: a
        // stale completed (null) signal from closeWorkspace would make this
        // already-completed. It must be uncompleted — and a T0 exit must not
        // complete it either (terminal lifecycle ≠ workspace lifecycle).
        assertFalse(
            "fresh session must get a fresh (uncompleted) end signal; a stale completed signal from session 1 would make this already-completed",
            ended.isCompleted
        )

        manager.closeWorkspace("ws-1")
        assertNull("the fresh session ends with null on explicit close", withTimeout(2_000) { ended.await() })
    }

    @Test
    fun workspaceSessionsAreIsolatedPerWorkspace() = runBlocking {
        open("ws-1", DEFAULT_TERMINAL_ID)
        open("ws-1", "T1")
        open("ws-2", DEFAULT_TERMINAL_ID)

        val ws1Ended = async { manager.awaitSessionEnd("ws-1") }
        val ws2Ended = async { manager.awaitSessionEnd("ws-2") }

        // A natural ws-1 T0 exit must not end EITHER session (terminal event).
        (manager.getPtySession("ws-1", DEFAULT_TERMINAL_ID) as ControllableStubPtySession).completeExit(1)
        awaitTerminalState("ws-1", DEFAULT_TERMINAL_ID) { it is TerminalState.Error }
        assertFalse("ws-1's session must survive its own T0 exit", ws1Ended.isCompleted)
        assertTrue("ws-1's sibling T1 survives the T0 exit", harness.runtime.isTerminalAlive("ws-1", "T1"))
        assertFalse("ws-2's session must be unaffected by ws-1's T0 exit", ws2Ended.isCompleted)
        assertTrue("ws-2's T0 stays alive", harness.runtime.isTerminalAlive("ws-2", DEFAULT_TERMINAL_ID))

        // Closing ws-1 completes ONLY ws-1's signal; ws-2 stays live.
        manager.closeWorkspace("ws-1")
        assertNull("ws-1 ends with null on explicit close", withTimeout(2_000) { ws1Ended.await() })
        assertFalse("closing ws-1 must not complete ws-2's signal", ws2Ended.isCompleted)
        assertTrue("ws-2 still alive after ws-1 closed", harness.runtime.isTerminalAlive("ws-2", DEFAULT_TERMINAL_ID))

        // Tear ws-2 down so the runBlocking scope's ws2Ended waiter completes
        // (runBlocking waits for ALL children; an uncompleted waiter would hang
        // the JVM test worker forever).
        manager.closeWorkspace("ws-2")
        assertNull(withTimeout(2_000) { ws2Ended.await() })
    }

    @Test
    fun awaitSessionEndBeforeAnythingOpenCompletesOnTeardown() = runBlocking {
        val ended = async { manager.awaitSessionEnd("never-opened") }
        manager.closeWorkspace("never-opened")

        assertNull("awaiting before anything opens must still complete on teardown", withTimeout(2_000) { ended.await() })
    }

    // SIGKILL diagnosis carried on the Error state ────────────────

    /**
     * A -9 exit must be *identifiable* as a SIGKILL, so the UI can offer the
     * OOM/background-restriction guidance instead of a bare "exited
     * unexpectedly". Pins the exit status onto the state, not just into the log.
     */
    @Test
    fun sigkillExitIsIdentifiableOnTheTerminalErrorState() = runBlocking {
        val t0 = open("ws-1", DEFAULT_TERMINAL_ID)

        t0.completeExit(TerminalState.SIGKILL_EXIT_STATUS)
        awaitTerminalState("ws-1", DEFAULT_TERMINAL_ID) { it is TerminalState.Error }

        val error = manager.terminalStates.value["ws-1"]?.get(DEFAULT_TERMINAL_ID) as TerminalState.Error
        assertEquals("the raw exit status must reach the UI", -9, error.exitCode)
        assertTrue("a -9 exit must be identifiable as a SIGKILL", error.killedBySigkill)
    }

    /**
     * The distinction the feature rests on: an ordinary non-zero crash must NOT
     * claim to be an OS kill. Without this, the guidance would be shown for
     * every terminal failure and stop meaning anything.
     */
    @Test
    fun ordinaryNonZeroExitIsNotReportedAsSigkill() = runBlocking {
        val t0 = open("ws-1", DEFAULT_TERMINAL_ID)

        t0.completeExit(1)
        awaitTerminalState("ws-1", DEFAULT_TERMINAL_ID) { it is TerminalState.Error }

        val error = manager.terminalStates.value["ws-1"]?.get(DEFAULT_TERMINAL_ID) as TerminalState.Error
        assertEquals(1, error.exitCode)
        assertFalse("an ordinary crash must not be attributed to Android's memory manager", error.killedBySigkill)
    }

    // ── finding 027: actionable exit descriptions ────────────────────────────

    /**
     * 127 is the status terminal-audit finding 005 investigates. The state must
     * carry the conventional meaning, the concrete place to look, and the raw
     * status — the hint names the two declared shells, because a 127 from the
     * PTY child is more likely a launcher/exec failure than a user typo.
     */
    @Test
    fun exit127CarriesTheCommandOrShellNotFoundDiagnosis() = runBlocking {
        val t0 = open("ws-1", DEFAULT_TERMINAL_ID)

        t0.completeExit(127)
        awaitTerminalState("ws-1", DEFAULT_TERMINAL_ID) { it is TerminalState.Error }

        val error = manager.terminalStates.value["ws-1"]?.get(DEFAULT_TERMINAL_ID) as TerminalState.Error
        assertEquals(127, error.exitCode)
        assertEquals("Terminal T0 exited: command or shell not found (code 127)", error.reason)
        val hint = error.hint.orEmpty()
        assertTrue("the hint must name launch.shell: $hint", hint.contains("launch.shell"))
        assertTrue("the hint must name environment.shell: $hint", hint.contains("environment.shell"))
        assertFalse("127 is an exit status, not kernel evidence of a signal death", error.killedBySigkill)
    }

    /**
     * 137 is the conventional shell spelling of 128 + SIGKILL. It gets the
     * SIGKILL *meaning* and the memory hint, but not `killedBySigkill`: only
     * waitpid's negated `-9` is kernel evidence, and borrowing the battery
     * notice for a guest's own `exit 137` would assert a cause the app cannot
     * prove.
     */
    @Test
    fun exit137KeepsTheConventionalMeaningWithoutClaimingTheBatteryNotice() = runBlocking {
        val t0 = open("ws-1", DEFAULT_TERMINAL_ID)

        t0.completeExit(137)
        awaitTerminalState("ws-1", DEFAULT_TERMINAL_ID) { it is TerminalState.Error }

        val error = manager.terminalStates.value["ws-1"]?.get(DEFAULT_TERMINAL_ID) as TerminalState.Error
        assertEquals(137, error.exitCode)
        assertTrue(
            "the conventional SIGKILL meaning must be visible: ${error.reason}",
            error.reason.contains("SIGKILL")
        )
        assertTrue("the raw code must stay visible: ${error.reason}", error.reason.contains("(code 137)"))
        assertTrue("137 must carry the memory hint", error.hint.orEmpty().contains("Android"))
        assertFalse(
            "137 is an ordinary exit status; only waitpid's -9 may drive the SIGKILL notice",
            error.killedBySigkill
        )
    }

    /**
     * The observer's defensive catch used to substitute `-1`, which the new
     * description table would read as SIGHUP. "No status" must stay distinct
     * from a real signal, so the state carries null and says so in the reason.
     */
    @Test
    fun anUnobtainableExitStatusIsReportedAsUnknownNotAsSignalOne() = runBlocking {
        val t0 = open("ws-1", DEFAULT_TERMINAL_ID)

        t0.failExit(IllegalStateException("status unavailable"))
        awaitTerminalState("ws-1", DEFAULT_TERMINAL_ID) { it is TerminalState.Error }

        val error = manager.terminalStates.value["ws-1"]?.get(DEFAULT_TERMINAL_ID) as TerminalState.Error
        assertNull("an unobserved exit has no status to report", error.exitCode)
        assertNull("and therefore no exit-code hint", error.hint)
        assertTrue(
            "the reason must state the absence instead of inventing a signal: ${error.reason}",
            error.reason.contains("exit status unavailable")
        )
        assertFalse("must not fabricate code -1", error.reason.contains("(code -1)"))
    }

    /**
     *  guard, restated for: adding SIGKILL *diagnosis* must not turn a
     * killed terminal into a workspace-level event. The workspace session, its
     * sibling terminals, and the sibling's own state all stay untouched — this
     * is why the notice can be inline per-terminal rather than a takeover.
     */
    @Test
    fun sigkillStaysAPerTerminalEventAndNeverEndsTheWorkspace() = runBlocking {

        val t0 = open("ws-1", DEFAULT_TERMINAL_ID)
        open("ws-1", "T1")
        val ended = async { manager.awaitSessionEnd("ws-1") }

        t0.completeExit(TerminalState.SIGKILL_EXIT_STATUS)
        awaitTerminalState("ws-1", DEFAULT_TERMINAL_ID) { it is TerminalState.Error }

        assertFalse("a SIGKILLed terminal must not end the workspace session", ended.isCompleted)
        assertTrue("the sibling terminal must stay alive", harness.runtime.isTerminalAlive("ws-1", "T1"))
        assertEquals(
            "the sibling's state must be untouched by its neighbour's death",
            TerminalState.Running,
            manager.terminalStates.value["ws-1"]?.get("T1")
        )

        manager.closeWorkspace("ws-1")
        assertNull(withTimeout(2_000) { ended.await() })
    }

    /**
     * An intentional close SIGKILLs the child too (terminal-lib's
     * `finishIfRunning` sends SIGKILL), so the observer-cancel-before-destroy
     * ordering in `closeTerminal` is what keeps a user close from being
     * misreported as an OS kill. depends on that ordering, so it is
     * pinned here: after closing the only terminal no Error state exists
     * anywhere in the workspace (and, Part 15, no replacement either).
     */
    @Test
    fun intentionalCloseIsNeverMisreportedAsAnOsKill() = runBlocking {
        open("ws-1", DEFAULT_TERMINAL_ID)

        manager.closeTerminal("ws-1", DEFAULT_TERMINAL_ID)

        yield()
        val states = manager.terminalStates.value["ws-1"].orEmpty()
        assertTrue(
            "an intentional close must not surface as an Error (its observer is cancelled first), " +
                "otherwise every close would show the SIGKILL notice — states=$states",
            states.values.none { it is TerminalState.Error }
        )
        assertTrue("and nothing replaced it", states.isEmpty())
    }

    /**
     * 2026-12-07 (workspace stop lifecycle) — the manager's own bookkeeping is
     * the last phase of a stop and must never be skipped by an interrupted
     * teardown.
     *
     * `closeWorkspace` removes every session/state record and clears the live
     * marker *after* the container teardown. If the caller's stop budget fires
     * mid-teardown (or the backend throws), the old code left those records
     * behind: `terminalCount` kept counting terminals that no longer exist, so
     * the next start could hit the per-workspace limit with nothing open, and
     * `liveWorkspaces` could still claim a session that the runtime had already
     * torn down.
     */
    @Test
    fun workspaceCloseRetainsItsBookkeepingWhenTheContainerTeardownFails() = runBlocking {
        var failTeardown = true
        val failingRuntime = object : ContainerRuntime by harness.runtime {
            override suspend fun closeWorkspaceSessions(workspaceId: String) {
                if (failTeardown) {
                    throw com.fem.linexa.service.runtime.container.ShutdownIncompleteException(
                        "teardown unconfirmed for $workspaceId"
                    )
                }
                harness.runtime.closeWorkspaceSessions(workspaceId)
            }
        }
        val failing = WorkspaceTerminalManager(failingRuntime, RuntimeTrace(), FakeSettingsRepository())
        failing.openTerminal("ws-1", harness.fakeRootfs().absolutePath, "T0", asRoot = false)
        assertEquals(1, failing.terminalCount("ws-1"))

        val failure = runCatching { failing.closeWorkspace("ws-1") }.exceptionOrNull()

        assertTrue(
            "the unconfirmed teardown must propagate ShutdownIncompleteException: $failure",
            failure is com.fem.linexa.service.runtime.container.ShutdownIncompleteException
        )
        assertEquals("an unconfirmed teardown must retain its terminal slot", 1, failing.terminalCount("ws-1"))
        assertNotNull("the terminal state record must be retained", failing.terminalStates.value["ws-1"]?.get("T0"))
        assertTrue(
            "the terminal must still be Stopping until confirmed",
            failing.terminalStates.value["ws-1"]?.get("T0") is TerminalState.Stopping
        )
        assertNull("stopping resolves no live pty", failing.getPtySession("ws-1", "T0"))
        assertNotNull("the retained session record must survive", failing.getRetainedPtySession("ws-1", "T0"))
        assertTrue("the session must stay live until confirmed", failing.isWorkspaceSessionLive("ws-1"))
        assertTrue(
            "the stopping gate must remain closed",
            runCatching {
                failing.openNewTerminal("ws-1", harness.fakeRootfs().absolutePath)
            }.exceptionOrNull() is WorkspaceNotRunningException
        )

        // A confirmed retry tears everything down and clears the gate.
        failTeardown = false
        failing.closeWorkspace("ws-1")
        assertEquals("a confirmed retry releases the slot", 0, failing.terminalCount("ws-1"))
        assertNull("no terminal state survives confirmation", failing.terminalStates.value["ws-1"])
        assertNull("no pty record survives confirmation", failing.getRetainedPtySession("ws-1", "T0"))
        assertFalse("the session must not stay live after confirmation", failing.isWorkspaceSessionLive("ws-1"))
        assertTrue(
            "a confirmed close reopens the workspace session for a new open",
            failing.openTerminal("ws-1", harness.fakeRootfs().absolutePath, "T1", asRoot = false).pid > 0
        )
    }

    /**
     * 2026-12-07 — a terminal close whose caller is cancelled (the Terminal
     * screen leaving while the backend is still reaping) must still release the
     * terminal's slot.
     *
     * The record is removed in the first phase, so the state entry is the only
     * thing that can still remove itself. The old final phase was a plain
     * suspending `mutex.withLock`, which a cancelled caller never reached: the
     * terminal stayed `Stopping` forever and kept occupying a limit slot.
     */
    @Test
    fun aCancelledTerminalCloseRetainsItsStoppingRecordUntilConfirmed() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val slowRuntime = object : ContainerRuntime by harness.runtime {
            override suspend fun closeTerminal(workspaceId: String, terminalId: String) {
                gate.await()
            }
        }
        val slow = WorkspaceTerminalManager(slowRuntime, RuntimeTrace(), FakeSettingsRepository())
        slow.openTerminal("ws-1", harness.fakeRootfs().absolutePath, "T0", asRoot = false)
        assertEquals(1, slow.terminalCount("ws-1"))

        val closeJob = launch(Dispatchers.Default) { slow.closeTerminal("ws-1", "T0") }
        try {
            withTimeout(2_000) {
                while (slow.terminalStates.value["ws-1"]?.get("T0") !is TerminalState.Stopping) delay(10)
            }
            closeJob.cancelAndJoin()

            // cancellation is not a confirmed shutdown — retain the
            // Stopping reservation and session record for an explicit retry.
            assertEquals(
                "a cancelled close must retain its Stopping slot",
                1,
                slow.terminalCount("ws-1")
            )
            assertNotNull("the terminal state must remain Stopping", slow.terminalStates.value["ws-1"]?.get("T0"))
            assertNotNull("the retained pty record must survive cancellation", slow.getRetainedPtySession("ws-1", "T0"))
        } finally {
            gate.complete(Unit)
        }
    }


    /**
     * while a workspace teardown is in progress or unconfirmed, both
     * create paths reject with the explicit stopping reason and do not mutate
     * terminal bookkeeping.
     */
    @Test
    fun openPathsAreRejectedWhileTheWorkspaceIsStopping() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val slowRuntime = object : ContainerRuntime by harness.runtime {
            override suspend fun closeWorkspaceSessions(workspaceId: String) {
                gate.await()
                harness.runtime.closeWorkspaceSessions(workspaceId)
            }
        }
        val slow = WorkspaceTerminalManager(slowRuntime, RuntimeTrace(), FakeSettingsRepository())
        val rootfs = harness.fakeRootfs().absolutePath
        slow.openTerminal("ws-1", rootfs, "T0", asRoot = false)
        val close = async(Dispatchers.Default) { slow.closeWorkspace("ws-1") }
        withTimeout(2_000) {
            while (slow.terminalStates.value["ws-1"]?.get("T0") !is TerminalState.Stopping) delay(10)
        }

        val newFailure = runCatching {
            slow.openNewTerminal("ws-1", rootfs)
        }.exceptionOrNull()
        assertTrue("openNewTerminal must reject during teardown: $newFailure", newFailure is WorkspaceNotRunningException)
        assertTrue(
            "the refusal must name stopping: ${newFailure?.message}",
            newFailure?.message?.contains("stopping") == true
        )
        val explicitFailure = runCatching {
            slow.openTerminal("ws-1", rootfs, "T1", asRoot = false)
        }.exceptionOrNull()
        assertTrue("openTerminal must reject during teardown: $explicitFailure", explicitFailure is WorkspaceNotRunningException)
        assertTrue(
            "the refusal must name stopping: ${explicitFailure?.message}",
            explicitFailure?.message?.contains("stopping") == true
        )
        assertEquals("rejections must not add terminal slots", listOf("T0"), slow.terminalStates.value["ws-1"]?.keys?.toList())

        gate.complete(Unit)
        close.await()
        assertEquals("the confirmed close releases the stopping slot", 0, slow.terminalCount("ws-1"))
        assertTrue("the workspace session ended after confirmation", !slow.isWorkspaceSessionLive("ws-1"))
    }

    /**
     * a terminal open that races a failed/unconfirmed workspace close
     * cannot register into a stopped workspace and must retain/throw rather
     * than claim success.
     */
    @Test
    fun closeTerminalRetainsRecordOnUnconfirmedRuntimeFailure() = runBlocking {
        var failClose = true
        val failingRuntime = object : ContainerRuntime by harness.runtime {
            override suspend fun closeTerminal(workspaceId: String, terminalId: String) {
                if (failClose) {
                    throw com.fem.linexa.service.runtime.container.ShutdownIncompleteException(
                        "close unconfirmed for $workspaceId/$terminalId"
                    )
                }
                harness.runtime.closeTerminal(workspaceId, terminalId)
            }
        }
        val manager = WorkspaceTerminalManager(failingRuntime, RuntimeTrace(), FakeSettingsRepository())
        manager.openTerminal("ws-1", harness.fakeRootfs().absolutePath, "T0", asRoot = false)

        val failure = runCatching { manager.closeTerminal("ws-1", "T0") }.exceptionOrNull()

        assertTrue(
            "closeTerminal must propagate ShutdownIncompleteException: $failure",
            failure is com.fem.linexa.service.runtime.container.ShutdownIncompleteException
        )
        assertEquals("the unconfirmed terminal slot must be retained", 1, manager.terminalCount("ws-1"))
        assertTrue(
            "the terminal state must remain Stopping",
            manager.terminalStates.value["ws-1"]?.get("T0") is TerminalState.Stopping
        )
        assertNotNull("the retained record must still exist", manager.getRetainedPtySession("ws-1", "T0"))

        failClose = false
        manager.closeTerminal("ws-1", "T0")
        assertEquals("a confirmed retry releases the slot", 0, manager.terminalCount("ws-1"))
        assertNull("the record is removed after confirmation", manager.getRetainedPtySession("ws-1", "T0"))
    }
}
