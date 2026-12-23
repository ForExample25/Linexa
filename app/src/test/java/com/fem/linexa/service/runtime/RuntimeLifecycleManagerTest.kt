package com.fem.linexa.service.runtime

import com.fem.linexa.test.support.FakeSettingsRepository
import android.app.Application
import com.fem.linexa.core.filesystem.ProcessIdentity
import com.fem.linexa.core.filesystem.ProcessSignalSender
import com.fem.linexa.core.filesystem.ProcessTreeTerminator
import com.fem.linexa.domain.runtime.DEFAULT_TERMINAL_ID
import com.fem.linexa.domain.runtime.RuntimeState
import com.fem.linexa.service.runtime.container.ContainerRuntime
import com.fem.linexa.service.runtime.container.RecoverySweepReport
import com.fem.linexa.service.runtime.container.ShutdownIncompleteException
import com.fem.linexa.service.runtime.wakelock.RecordingWakeLock
import com.fem.linexa.service.runtime.wakelock.WorkspaceWakeLockManager
import com.fem.linexa.test.support.FakeProot
import com.fem.linexa.test.support.ProotRuntimeTestHarness
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.Mockito

/**
 * [RuntimeLifecycleManager] unit tests: the service-side
 * single-active-workspace backstop, exercised against the REAL
 * [com.fem.linexa.service.runtime.container.PRootContainerRuntime] through the
 * fake-PRoot harness (controllable stub ptys).
 *
 * Covered:
 *  - start B while A is active ⇒ A fully stopped (no terminals, no session)
 *    before B's first terminal opens;
 *  - A with T0+T1+T2 ⇒ all closed before B starts;
 *  - a stray stop of the evicted A never touches B's terminals;
 *  - idempotent STOP (active, idle, never-started);
 *  - serialized START/STOP/START and START(B)-during-STOP(A) races;
 *  - failed/timed-out A teardown deterministically blocks B
 *    ([StartOutcome.Blocked], B never opens).
 *
 *  adds the re-entrancy set: two (and ten) concurrent starts of the SAME
 * workspace collapse to one session with no phantom second terminal, a duplicate
 * carries the incumbent's pty and generation without bumping it, and every state
 * a start must still recover from (Stopped, Error, dead guest) still starts.
 *
 *  additionally pins the wake-lock release side here rather than in
 * [com.fem.linexa.service.runtime.wakelock.WorkspaceWakeLockManagerTest], because
 * the property is about *this* class: `stopWorkspaceLocked` is the one teardown
 * path every stop trigger funnels through, so "no stop trigger can leave a hold
 * behind" is only true if it is true here.
 */
class RuntimeLifecycleManagerTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var prootDir: File
    private lateinit var harness: ProotRuntimeTestHarness
    private lateinit var runtimeTrace: RuntimeTrace
    private lateinit var sessionManager: SessionManager
    private lateinit var healthRegistry: com.fem.linexa.service.runtime.WorkspaceHealthRegistry
    private lateinit var fileManager: WorkspaceFileManager
    private lateinit var terminals: WorkspaceTerminalManager
    private lateinit var wakeLock: RecordingWakeLock
    private lateinit var wakeLockManager: WorkspaceWakeLockManager
    private lateinit var manager: RuntimeLifecycleManager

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
        harness.ptyFactory.controllable = true
        runtimeTrace = RuntimeTrace()
        healthRegistry = com.fem.linexa.service.runtime.WorkspaceHealthRegistry()
        sessionManager = SessionManager(runtimeTrace, healthRegistry)
        val app = Mockito.mock(Application::class.java)
        Mockito.`when`(app.filesDir).thenReturn(harness.filesDir)
        fileManager = WorkspaceFileManager(app)
        terminals = WorkspaceTerminalManager(harness.runtime, runtimeTrace, FakeSettingsRepository())
        wakeLock = RecordingWakeLock()
        wakeLockManager = newWakeLockManager()
        manager = RuntimeLifecycleManager(sessionManager, terminals, fileManager, runtimeTrace, healthRegistry, wakeLockManager)
    }

    /**
     * a real manager over the recording lock. Its own scope (not the
     * test's) mirrors production — the expiry timer must outlive any single
     * caller's scope — and no test here advances an hour, so the timer never
     * fires; these cases are about the *explicit* release paths.
     */
    private fun newWakeLockManager(): WorkspaceWakeLockManager =
        WorkspaceWakeLockManager(
            wakeLock = wakeLock,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        )

    private suspend fun start(workspaceId: String): StartOutcome =
        manager.requestStart(workspaceId, harness.fakeRootfs().absolutePath)

    private fun rootfs(): String = harness.fakeRootfs().absolutePath

    /** Part 15: terminals exist only because somebody explicitly opened one. */
    private suspend fun openTerminal(workspaceId: String): String =
        terminals.openNewTerminal(workspaceId, rootfs())

    /** Part 16: a started workspace is live with zero terminals and zero ptys. */
    private fun assertLiveWithoutTerminals(workspaceId: String) {
        assertTrue("workspace $workspaceId must have a live runtime session", terminals.isWorkspaceSessionLive(workspaceId))
        assertTrue("workspace $workspaceId must have no terminal", terminals.terminalStates.value[workspaceId].isNullOrEmpty())
        assertFalse("starting must not open T0", harness.runtime.isTerminalAlive(workspaceId, DEFAULT_TERMINAL_ID))
    }

    private suspend fun assertStopped(workspaceId: String) {
        assertFalse("workspace $workspaceId must have no live runtime session", terminals.isWorkspaceSessionLive(workspaceId))
        assertFalse("workspace $workspaceId must have no live T0", harness.runtime.isTerminalAlive(workspaceId, DEFAULT_TERMINAL_ID))
        assertNull("workspace $workspaceId must resolve no pty", terminals.getPtySession(workspaceId, DEFAULT_TERMINAL_ID))
        assertTrue("workspace $workspaceId must be forgotten by the manager", terminals.terminalStates.value[workspaceId].isNullOrEmpty())
        assertEquals("workspace $workspaceId state must be Stopped", RuntimeState.Stopped, sessionManager.getState(workspaceId))
        assertNull("workspace $workspaceId session must be removed", sessionManager.getSession(workspaceId))
    }

    @Test
    fun startingWorkspaceBStopsActiveWorkspaceA() = runBlocking {
        assertTrue("A must start", start("ws-a") is StartOutcome.Started)
        assertLiveWithoutTerminals("ws-a")
        val aTerminal = openTerminal("ws-a")
        assertTrue(harness.runtime.isTerminalAlive("ws-a", aTerminal))

        val b = start("ws-b")
        assertTrue("B must start", b is StartOutcome.Started)

        // A fully stopped (terminal included) before B's session began.
        assertStopped("ws-a")
        assertFalse(harness.runtime.isTerminalAlive("ws-a", aTerminal))
        assertEquals("B becomes the active workspace", "ws-b", manager.activeWorkspaceId.value)
        assertLiveWithoutTerminals("ws-b")
    }

    @Test
    fun startingAWorkspaceOpensNoTerminalAndTheFirstExplicitOneIsT0() = runBlocking {
        // Part 15/16: the launch path used to open T0 itself. It must now create
        // no pty at all; the first terminal is whatever the user explicitly opens.
        assertTrue("A must start", start("ws-a") is StartOutcome.Started)
        assertLiveWithoutTerminals("ws-a")
        assertEquals("starting a workspace must not create any pty", 0, harness.createCalls.size)

        assertEquals("the first explicit terminal is T0", DEFAULT_TERMINAL_ID, openTerminal("ws-a"))
        assertEquals("T1", openTerminal("ws-a"))
        assertTrue(harness.runtime.isTerminalAlive("ws-a", DEFAULT_TERMINAL_ID))
    }

    @Test
    fun startingBClosesAllTerminalsOfA() = runBlocking {
        assertTrue(start("ws-a") is StartOutcome.Started)
        openTerminal("ws-a")
        openTerminal("ws-a")
        openTerminal("ws-a")
        assertEquals("A must have T0+T1+T2", 3, terminals.terminalStates.value["ws-a"]?.size)

        assertTrue(start("ws-b") is StartOutcome.Started)

        assertFalse("A T0 must be closed", harness.runtime.isTerminalAlive("ws-a", "T0"))
        assertFalse("A T1 must be closed", harness.runtime.isTerminalAlive("ws-a", "T1"))
        assertFalse("A T2 must be closed", harness.runtime.isTerminalAlive("ws-a", "T2"))
        assertNull(terminals.getPtySession("ws-a", "T1"))
        assertTrue("A must be forgotten entirely", terminals.terminalStates.value["ws-a"].isNullOrEmpty())
        assertLiveWithoutTerminals("ws-b")
    }

    @Test
    fun stoppingEvictedWorkspaceDoesNotTouchActiveWorkspace() = runBlocking {
        assertTrue(start("ws-a") is StartOutcome.Started)
        assertTrue(start("ws-b") is StartOutcome.Started)
        openTerminal("ws-b")
        openTerminal("ws-b")
        openTerminal("ws-b")

        // A stray STOP for the evicted A must not disturb B's terminals.
        assertTrue(manager.requestStop("ws-a"))

        assertEquals("ws-b", manager.activeWorkspaceId.value)
        assertTrue(harness.runtime.isTerminalAlive("ws-b", DEFAULT_TERMINAL_ID))
        assertTrue(harness.runtime.isTerminalAlive("ws-b", "T1"))
        assertTrue(harness.runtime.isTerminalAlive("ws-b", "T2"))
    }

    @Test
    fun stopIsIdempotent() = runBlocking {
        assertTrue(start("ws-a") is StartOutcome.Started)
        assertTrue(manager.requestStop("ws-a"))
        assertTrue("second stop must succeed idempotently", manager.requestStop("ws-a"))
        assertNull(manager.activeWorkspaceId.value)
        assertStopped("ws-a")
    }

    @Test
    fun stopOfNeverStartedWorkspaceIsSafe() = runBlocking {
        assertTrue(manager.requestStop("never-started"))
        assertNull(manager.activeWorkspaceId.value)
    }

    @Test
    fun serializedStartStopStartRace() = runBlocking {
        assertTrue(start("ws-a") is StartOutcome.Started)

        val stopJob = async { manager.requestStop("ws-a") }
        yield()
        val startJob = async { start("ws-b") }
        val stopRes = stopJob.await()
        val startRes = startJob.await()

        assertTrue("stop must succeed in either order", stopRes)
        assertTrue("B must start after A's stop settles (either order)", startRes is StartOutcome.Started)
        assertEquals("final active workspace is B", "ws-b", manager.activeWorkspaceId.value)
        assertLiveWithoutTerminals("ws-b")
    }

    @Test
    fun startDuringStopIsSerialized() = runBlocking {
        // A is running; issue STOP(A) and START(B) "concurrently". The manager's
        // single transition mutex serializes them, so B can never open while A
        // is still active.
        assertTrue(start("ws-a") is StartOutcome.Started)
        val stopJob = async { manager.requestStop("ws-a") }
        yield()
        val startJob = async { start("ws-b") }
        startJob.await()
        stopJob.await()

        assertEquals("B settles as the active workspace", "ws-b", manager.activeWorkspaceId.value)
        assertLiveWithoutTerminals("ws-b")
        assertFalse("A must be fully stopped", terminals.isWorkspaceSessionLive("ws-a"))
        assertFalse("A must be fully stopped", harness.runtime.isTerminalAlive("ws-a", DEFAULT_TERMINAL_ID))
    }

    @Test
    fun failedTeardownBlocksNewStart() {
        runBlocking {
            // A teardown that hangs past the timeout must deterministically block B.
            val hang = CompletableDeferred<Unit>()
            val hangingRuntime = object : ContainerRuntime by harness.runtime {
                override suspend fun closeWorkspaceSessions(workspaceId: String) {
                    hang.await()
                }
            }
            val hangingTerminals = WorkspaceTerminalManager(hangingRuntime, runtimeTrace, FakeSettingsRepository())
            val blockingManager = RuntimeLifecycleManager(
                sessionManager,
                hangingTerminals,
                fileManager,
                runtimeTrace,
                healthRegistry,
                wakeLockManager,
                teardownTimeoutMs = 100L
            )

            assertTrue(blockingManager.requestStart("ws-a", rootfs()) is StartOutcome.Started)
            assertTrue("A's runtime session must be live", hangingTerminals.isWorkspaceSessionLive("ws-a"))

            val b = blockingManager.requestStart("ws-b", rootfs())

            assertTrue("B must be blocked by the failed A teardown", b is StartOutcome.Blocked)
            assertNull("B must not become active", blockingManager.activeWorkspaceId.value.takeIf { it == "ws-b" })
            assertTrue("B must not have begun a session", !hangingTerminals.isWorkspaceSessionLive("ws-b"))
            assertTrue("B must not have opened a terminal", hangingTerminals.terminalStates.value["ws-b"].isNullOrEmpty())
            // The gate stays on the failed workspace so a later start/stop retries its teardown.
            assertEquals("ws-a", blockingManager.activeWorkspaceId.value)

            // Release the hang so the (already cancelled) teardown coroutine unwinds.
            hang.complete(Unit)
        }
    }

    // ── startup recovery sweep (serialized once-per-process) ──

    private fun seedStaleScope(scope: String) {
        val dir = File(harness.bootstrapManager.prootTmpDir, scope)
        require(dir.mkdirs()) { "could not seed stale scope $scope" }
        File(dir, "marker").writeText("stale")
    }

    @Test
    fun startupSweepRunsBeforeFirstStart() = runBlocking {
        // Stale scratch from a "dead previous process"; no explicit sweep call —
        // the first START must run the sweep itself before opening a workspace.
        seedStaleScope("ws-stale/T0")
        seedStaleScope("ws-stale/T1")

        val a = start("ws-a")

        assertTrue("workspace must start normally", a is StartOutcome.Started)
        assertTrue("a fresh process cannot confirm stale scope ws-stale/T0 is gone — it must be retained", File(harness.bootstrapManager.prootTmpDir, "ws-stale/T0").exists())
        assertTrue("a fresh process cannot confirm stale scope ws-stale/T1 is gone — it must be retained", File(harness.bootstrapManager.prootTmpDir, "ws-stale/T1").exists())
        assertLiveWithoutTerminals("ws-a")
        assertEquals("ws-a", manager.activeWorkspaceId.value)
    }

    @Test
    fun startupSweepIsOncePerProcess() = runBlocking {
        // Two DISTINCT top-level scopes → both released on the first sweep.
        seedStaleScope("ws-stale/T0")
        seedStaleScope("ws-other/T0")

        val first = manager.startupSweep()
        val second = manager.startupSweep()

        assertEquals("the non-destructive sweep must not release any scope", 0, first.releasedScopes)
        assertEquals("both unverified scopes must be reported as retained", 2, first.retainedScopes)
        assertEquals(0, first.failures)
        assertEquals("second sweep is a no-op (once per process)", 0, second.releasedScopes)
        assertEquals(0, second.retainedScopes)
        assertEquals(0, second.staleSocketsCleaned)
    }

    @Test
    fun sweepFailureDoesNotBlockStart() = runBlocking {
        // A sweep that throws must be reported, not thrown, and must not stop a
        // later START (best-effort recovery — never fatal to the lifecycle).
        val failingRuntime = object : ContainerRuntime by harness.runtime {
            override suspend fun startupRecoverySweep(): RecoverySweepReport {
                throw IllegalStateException("sweep exploded")
            }
        }
        val failingTerminals = WorkspaceTerminalManager(failingRuntime, runtimeTrace, FakeSettingsRepository())
        val failingManager = RuntimeLifecycleManager(sessionManager, failingTerminals, fileManager, runtimeTrace, healthRegistry, wakeLockManager)

        val report = failingManager.startupSweep()

        assertEquals("failure must be represented deterministically", 1, report.failures)
        val a = failingManager.requestStart("ws-a", rootfs())
        assertTrue("a failed sweep must not block a start", a is StartOutcome.Started)
        assertTrue(failingTerminals.isWorkspaceSessionLive("ws-a"))
        assertEquals("ws-a", failingManager.activeWorkspaceId.value)
    }

    @Test
    fun sweepCannotKillActiveWorkspace() = runBlocking {
        // Once a workspace is up, the sweep is already done (it ran before the
        // start) — a later sweep call is a no-op that cannot touch the active
        // workspace's live terminal or its fresh PROOT_TMP_DIR scope.
        assertTrue(start("ws-a") is StartOutcome.Started)
        val terminalId = openTerminal("ws-a")
        val pid = harness.runtime.getTerminal("ws-a", terminalId)?.pid

        val report = manager.startupSweep()

        assertEquals(0, report.releasedScopes)
        assertTrue("active workspace terminal must survive", harness.runtime.isTerminalAlive("ws-a", terminalId))
        assertTrue("fresh scope must survive the no-op sweep", File(harness.bootstrapManager.prootTmpDir, "ws-a/$terminalId").exists())
        assertEquals(pid, harness.runtime.getTerminal("ws-a", terminalId)?.pid)
    }

    @Test
    fun startupSweepIsSerializedWithConcurrentStart() = runBlocking {
        seedStaleScope("ws-stale/T0")
        val sweepJob = async { manager.startupSweep() }
        yield()
        val startJob = async { start("ws-b") }

        val report = sweepJob.await()
        val b = startJob.await()

        assertTrue("concurrent START must succeed", b is StartOutcome.Started)
        assertTrue("stale scope must be retained (never destroyed unverified)", File(harness.bootstrapManager.prootTmpDir, "ws-stale/T0").exists())
        assertEquals(0, report.releasedScopes)
        assertEquals(1, report.retainedScopes)
        assertLiveWithoutTerminals("ws-b")
        assertEquals("ws-b", manager.activeWorkspaceId.value)
    }

    // the wake lock cannot outlive the workspace ──────────────────

    @Test
    fun stoppingAWorkspaceReleasesItsWakeLock() = runBlocking {
        start("ws-a")
        wakeLockManager.toggle("ws-a")
        assertTrue(wakeLock.isHeld())

        assertTrue(manager.requestStop("ws-a"))

        assertFalse("a stopped workspace must not keep the CPU awake", wakeLock.isHeld())
        assertNull(wakeLockManager.hold.value)
    }

    @Test
    fun startingAnotherWorkspaceReleasesTheEvictedWorkspacesWakeLock() = runBlocking {
        start("ws-a")
        wakeLockManager.toggle("ws-a")

        // The eviction path ('s backstop) is a stop the user never asked
        // for, so it is the easiest one to forget — A's hold must go with A.
        assertTrue(start("ws-b") is StartOutcome.Started)

        assertFalse("the evicted workspace's hold must be gone", wakeLock.isHeld())
        assertFalse(wakeLockManager.isHeldBy("ws-a"))
        assertFalse("B must not inherit a hold it never asked for", wakeLockManager.isHeldBy("ws-b"))
    }

    @Test
    fun shutdownReleasesTheWakeLock() = runBlocking {
        start("ws-a")
        wakeLockManager.toggle("ws-a")

        manager.shutdown()

        assertFalse("service teardown must release the lock", wakeLock.isHeld())
        assertNull(wakeLockManager.hold.value)
    }

    @Test
    fun shutdownReleasesAHoldWhoseWorkspaceHasNoSessionLeft() = runBlocking {
        start("ws-a")
        wakeLockManager.toggle("ws-a")
        // The workspace is already stopped by another path, then the hold is
        // re-taken (a stale notification tap): shutdown()'s per-session loop
        // iterates past it, so only the unconditional releaseAll can let go.
        manager.requestStop("ws-a")
        wakeLockManager.toggle("ws-a")
        assertTrue(wakeLock.isHeld())

        manager.shutdown()

        assertFalse("shutdown must release a hold with no session behind it", wakeLock.isHeld())
    }

    @Test
    fun aWedgedTeardownStillReleasesTheWakeLock() {
        runBlocking {
            // The worst case for this feature: the workspace is unusable AND the
            // phone never sleeps. The release is in a `finally`, so the timed-out
            // path lets go too.
            val hang = CompletableDeferred<Unit>()
            val hangingRuntime = object : ContainerRuntime by harness.runtime {
                override suspend fun closeWorkspaceSessions(workspaceId: String) {
                    hang.await()
                }
            }
            val hangingTerminals = WorkspaceTerminalManager(hangingRuntime, runtimeTrace, FakeSettingsRepository())
            val blockingManager = RuntimeLifecycleManager(
                sessionManager,
                hangingTerminals,
                fileManager,
                runtimeTrace,
                healthRegistry,
                wakeLockManager,
                teardownTimeoutMs = 100L
            )
            blockingManager.requestStart("ws-a", rootfs())
            wakeLockManager.toggle("ws-a")

            assertFalse("a wedged teardown must report failure", blockingManager.requestStop("ws-a"))

            assertFalse("a wedged teardown must still release the lock", wakeLock.isHeld())
            hang.complete(Unit)
        }
    }

    @Test
    fun aStopWhoseBudgetFiresDuringACancellationInsulatedTeardownStillSucceeds() {
        runBlocking {
            // The real runtime's workspace teardown is cancellation-insulated:
            // when the lifecycle budget fires mid-teardown, the cleanup still
            // runs to completion. The stop must report success in that case —
            // reporting Error would leave a fully cleaned workspace unusable and
            // block WorkspaceDeleter. A genuinely wedged teardown (previous
            // test) still fails because it never reaches completion.
            val slowRuntime = object : ContainerRuntime by harness.runtime {
                override suspend fun closeWorkspaceSessions(workspaceId: String) {
                    withContext(NonCancellable) { delay(400) }
                }
            }
            val slowTerminals = WorkspaceTerminalManager(slowRuntime, runtimeTrace, FakeSettingsRepository())
            val slowManager = RuntimeLifecycleManager(
                sessionManager,
                slowTerminals,
                fileManager,
                runtimeTrace,
                healthRegistry,
                wakeLockManager,
                teardownTimeoutMs = 100L
            )
            assertTrue(slowManager.requestStart("ws-a", rootfs()) is StartOutcome.Started)

            assertTrue(
                "cleanup that completes after the budget fired must still be a successful stop",
                slowManager.requestStop("ws-a")
            )
            assertEquals(
                "the workspace must be Stopped, not Error",
                RuntimeState.Stopped,
                sessionManager.getState("ws-a")
            )
            assertNull("the gate must be released", slowManager.activeWorkspaceId.value)
        }
    }

    @Test
    fun anAlreadyStoppedWorkspaceStillReleasesAStaleHold() = runBlocking {
        start("ws-a")
        manager.requestStop("ws-a")
        // A stale notification action could take a lock for a workspace with no
        // guest left; the next stop of that workspace must clear it.
        wakeLockManager.toggle("ws-a")
        assertTrue(wakeLock.isHeld())

        assertTrue("stopping an already-stopped workspace is a no-op success", manager.requestStop("ws-a"))

        assertFalse(wakeLock.isHeld())
    }

    @Test
    fun stoppingAWorkspaceThatNeverHeldALockLeavesTheHolderAlone() = runBlocking {
        start("ws-a")
        wakeLockManager.toggle("ws-a")

        // requestStop on a never-started workspace is idempotent, and must not
        // reach past its own workspace into the live holder's lock.
        assertTrue(manager.requestStop("ws-never"))

        assertTrue("ws-a's hold must survive an unrelated stop", wakeLock.isHeld())
        assertTrue(wakeLockManager.isHeldBy("ws-a"))
    }

    @Test
    fun noWakeLockIsTakenJustByRunningAWorkspace() = runBlocking {
        start("ws-a")

        // Opt-in per hold: a Running workspace is not a reason to keep the CPU
        // awake, or Linexa becomes a background cost nobody asked for.
        assertFalse(wakeLock.isHeld())
        assertEquals(0, wakeLock.acquireAttempts)
        assertNull(wakeLockManager.hold.value)
    }

    // ── / Part 16.1: requestStart re-entrancy, with no terminal as evidence ──

    /**
     * Two rapid starts for the SAME workspace. The transition mutex makes them
     * sequential; the second must be recognised as re-entrant from *runtime*
     * state alone — there is no terminal whose PTY could prove the workspace is
     * running, because starting opens none.
     */
    @Test
    fun twoConcurrentStartsOfTheSameWorkspaceBeginExactlyOneSession() = runBlocking {
        val first = async { start("ws-a") }
        val second = async { start("ws-a") }
        val outcomes = listOf(first.await(), second.await())

        assertEquals("exactly one real start: $outcomes", 1, outcomes.count { it is StartOutcome.Started })
        assertEquals("the other is re-entrant: $outcomes", 1, outcomes.count { it is StartOutcome.AlreadyStarted })
        assertLiveWithoutTerminals("ws-a")
        assertEquals("a re-entrant start must not mint a second epoch", 1L, terminals.sessionEpoch("ws-a"))
        assertEquals("no pty at all", 0, harness.createCalls.size)
    }

    /** The duplicate must carry the *incumbent's* generation and not bump it. */
    @Test
    fun aReEntrantStartReturnsTheIncumbentGenerationWithoutBumpingIt() = runBlocking {
        val started = start("ws-a") as StartOutcome.Started
        val generationAfterFirst = manager.currentGeneration("ws-a")

        val duplicate = start("ws-a")

        assertTrue("a duplicate start must be AlreadyStarted, was $duplicate", duplicate is StartOutcome.AlreadyStarted)
        duplicate as StartOutcome.AlreadyStarted
        assertEquals("the duplicate must carry the incumbent's generation", started.generation, duplicate.generation)
        assertEquals(
            "a duplicate must NOT bump the generation — that would invalidate the live session's own unwind",
            generationAfterFirst,
            manager.currentGeneration("ws-a")
        )
        assertTrue("the incumbent must still own the generation guard", manager.isCurrentSession("ws-a", started.generation))
    }

    /** A duplicate start must not disturb the session — or any terminal — in any way. */
    @Test
    fun aReEntrantStartLeavesTheLiveSessionUntouchedAndCreatesNoTerminal() = runBlocking {
        start("ws-a")
        // Promote to Running like the supervisor does (no workspace pid any more).
        sessionManager.updateState("ws-a", RuntimeState.Running(RuntimeState.Running.NO_PROCESS, java.time.Instant.now()))
        val sessionBefore = sessionManager.getSession("ws-a")

        assertTrue(start("ws-a") is StartOutcome.AlreadyStarted)
        assertTrue("re-entering a running workspace must not create a terminal", terminals.terminalStates.value["ws-a"].isNullOrEmpty())
        assertEquals(0, harness.createCalls.size)
        assertTrue(
            "a duplicate must not reset Running back to Starting",
            sessionManager.getState("ws-a") is RuntimeState.Running
        )
        assertEquals("the session record must not be re-created", sessionBefore, sessionManager.getSession("ws-a"))
        assertEquals("the gate must be unchanged", "ws-a", manager.activeWorkspaceId.value)
        assertEquals("the allocator must not have been consumed", "T0", terminals.nextTerminalId("ws-a"))
    }

    /**
     * The guard must not become a lock-out. Every state a start legitimately
     * recovers from — Stopped, Error and a session that was torn down — must
     * still start.
     */
    @Test
    fun aStoppedWorkspaceStillStarts() = runBlocking {
        assertTrue(start("ws-a") is StartOutcome.Started)
        assertTrue(manager.requestStop("ws-a"))

        val restarted = start("ws-a")

        assertTrue("a stopped workspace must be startable again, was $restarted", restarted is StartOutcome.Started)
        assertLiveWithoutTerminals("ws-a")
        assertEquals("a new session has a new epoch", 2L, terminals.sessionEpoch("ws-a"))
    }

    @Test
    fun anErroredWorkspaceStillStarts() = runBlocking {
        assertTrue(start("ws-a") is StartOutcome.Started)
        sessionManager.updateState("ws-a", RuntimeState.Error("previous launch blew up"))

        val restarted = start("ws-a")

        assertTrue("an errored workspace must be startable again, was $restarted", restarted is StartOutcome.Started)
    }

    /**
     * Replaces "a workspace whose guest died still starts": with no persistent
     * guest process, the runtime-level equivalent of a dead session is one whose
     * end signal fired (intentional teardown) while the state record lingers.
     */
    @Test
    fun aWorkspaceWhoseRuntimeSessionEndedStillStarts() = runBlocking {
        val started = start("ws-a") as StartOutcome.Started
        sessionManager.updateState("ws-a", RuntimeState.Running(RuntimeState.Running.NO_PROCESS, java.time.Instant.now()))
        // The state still says Running and the session record exists, but the
        // runtime session was closed underneath it. That is not "already started".
        terminals.closeWorkspace("ws-a")

        val restarted = start("ws-a")

        assertTrue("an ended session must not lock the workspace out, was $restarted", restarted is StartOutcome.Started)
        assertTrue(
            "the restart must mint a NEW generation",
            restarted is StartOutcome.Started && restarted.generation > started.generation
        )
        assertLiveWithoutTerminals("ws-a")
    }

    /** The guard is per-workspace: starting B while A is live is eviction, not a duplicate. */
    @Test
    fun theReEntrancyGuardDoesNotAffectADifferentWorkspace() = runBlocking {
        assertTrue(start("ws-a") is StartOutcome.Started)

        val b = start("ws-b")

        assertTrue("starting a DIFFERENT workspace is never re-entrant, was $b", b is StartOutcome.Started)
        assertStopped("ws-a")
        assertEquals("ws-b", manager.activeWorkspaceId.value)
        assertLiveWithoutTerminals("ws-b")
    }

    /** Explicit terminals open after a re-entrant start was refused, up to the limit. */
    @Test
    fun explicitTerminalsStillOpenAfterAReEntrantStartIsRefused() = runBlocking {
        assertTrue(start("ws-a") is StartOutcome.Started)
        assertTrue(start("ws-a") is StartOutcome.AlreadyStarted)

        val ids = (1..3).map { openTerminal("ws-a") }

        assertEquals("the user's own terminals open from T0", listOf("T0", "T1", "T2"), ids)
        assertEquals(3, terminals.terminalStates.value["ws-a"]?.size)
        ids.forEach { assertTrue(harness.runtime.isTerminalAlive("ws-a", it)) }
    }

    /**
     * Part 16.1 / 19.5: closing EVERY terminal must not look like "the
     * workspace is gone". A re-entrant start still recognises the session, no
     * duplicate start happens and generation tracking is untouched.
     */
    @Test
    fun closingEveryTerminalDoesNotAffectRecognitionOfARunningWorkspace() = runBlocking {
        val started = start("ws-a") as StartOutcome.Started
        sessionManager.updateState("ws-a", RuntimeState.Running(RuntimeState.Running.NO_PROCESS, java.time.Instant.now()))
        val t0 = openTerminal("ws-a")
        val t1 = openTerminal("ws-a")
        terminals.closeTerminal("ws-a", t0)
        terminals.closeTerminal("ws-a", t1)
        assertEquals(0, terminals.terminalCount("ws-a"))

        val duplicate = start("ws-a")

        assertTrue("zero terminals is still a running workspace, was $duplicate", duplicate is StartOutcome.AlreadyStarted)
        assertEquals("ws-a", manager.activeWorkspaceId.value)
        assertEquals("generation tracking is untouched", started.generation, manager.currentGeneration("ws-a"))
        assertTrue(manager.isCurrentSession("ws-a", started.generation))
        assertTrue(sessionManager.getState("ws-a") is RuntimeState.Running)
        assertTrue("no terminal was conjured", terminals.terminalStates.value["ws-a"].isNullOrEmpty())
        assertTrue(terminals.isWorkspaceSessionLive("ws-a"))
    }

    /** Stopping a workspace that has zero terminals performs the complete teardown. */
    @Test
    fun stoppingAWorkspaceWithZeroTerminalsTearsItDownCompletely() = runBlocking {
        start("ws-a")
        assertLiveWithoutTerminals("ws-a")

        assertTrue(manager.requestStop("ws-a"))

        assertNull(manager.activeWorkspaceId.value)
        assertStopped("ws-a")
    }

    /** Many simultaneous starts collapse to one session, not N. */
    @Test
    fun tenConcurrentStartsOfTheSameWorkspaceBeginOneSession() = runBlocking {
        val outcomes = (1..10).map { async { start("ws-a") } }.map { it.await() }

        assertEquals("exactly one real start out of ten: $outcomes", 1, outcomes.count { it is StartOutcome.Started })
        assertEquals(9, outcomes.count { it is StartOutcome.AlreadyStarted })
        assertLiveWithoutTerminals("ws-a")
        assertEquals(
            "all duplicates must report the one real generation",
            setOf(manager.currentGeneration("ws-a")),
            outcomes.map { it.generation }.toSet()
        )
    }

    /**
     * 2026-12-07 (workspace stop lifecycle) — the stop budget must exceed the
     * bounded teardown, so a healthy stop is never reported as a failure.
     *
     * The old 3 s budget was smaller than the teardown's own per-phase bounds
     * (daemon grace + hard limit alone is 5 s), so a workspace with a desktop
     * daemon deterministically ended in `RuntimeState.Error` even though the
     * stop was healthy. That also made `WorkspaceDeleter` refuse a perfectly
     * safe delete.
     */
    @Test
    fun aHealthyStopThatOutlivesTheOldThreeSecondBoundStillSucceeds() = runBlocking {
        val slowRuntime = object : ContainerRuntime by harness.runtime {
            override suspend fun closeWorkspaceSessions(workspaceId: String) {
                delay(3_200)
            }
        }
        val slowTerminals = WorkspaceTerminalManager(slowRuntime, runtimeTrace, FakeSettingsRepository())
        val slowManager = RuntimeLifecycleManager(
            sessionManager,
            slowTerminals,
            fileManager,
            runtimeTrace,
            healthRegistry,
            wakeLockManager
        )

        assertTrue(slowManager.requestStart("ws-a", rootfs()) is StartOutcome.Started)

        assertTrue(
            "a healthy 3.2 s teardown must not be treated as a failed stop",
            slowManager.requestStop("ws-a")
        )
        assertEquals("a completed teardown must report Stopped", RuntimeState.Stopped, sessionManager.getState("ws-a"))
        assertNull("the gate must be released", slowManager.activeWorkspaceId.value)
    }


    /**
     * an unconfirmed stop must fail closed — retain Stopping, session,
     * terminal records, marker and active gate, isolate the workspace and
     * refuse later starts until an explicit retry confirms teardown.
     */
    @Test
    fun aFailedStopRetainsStoppingSessionMarkerAndGateUntilAConfirmedRetry() = runBlocking {
        var failTeardown = true
        val toggleRuntime = object : ContainerRuntime by harness.runtime {
            override suspend fun closeWorkspaceSessions(workspaceId: String) {
                if (failTeardown) {
                    throw com.fem.linexa.service.runtime.container.ShutdownIncompleteException(
                        "simulated unconfirmed teardown for $workspaceId"
                    )
                }
                harness.runtime.closeWorkspaceSessions(workspaceId)
            }
        }
        val terminals = WorkspaceTerminalManager(toggleRuntime, runtimeTrace, FakeSettingsRepository())
        val manager = RuntimeLifecycleManager(
            sessionManager, terminals, fileManager, runtimeTrace, healthRegistry, wakeLockManager
        )
        assertTrue(manager.requestStart("ws-a", rootfs()) is StartOutcome.Started)
        val terminalId = terminals.openNewTerminal("ws-a", rootfs())
        File(fileManager.getWorkspaceBasePath("ws-a"), RuntimeLifecycleManager.SHUTDOWN_MARKER).writeText("ws-a pending")

        assertFalse("an unconfirmed stop must report failure", manager.requestStop("ws-a"))

        assertEquals("an unconfirmed stop must keep Stopping", RuntimeState.Stopping, sessionManager.getState("ws-a"))
        assertNotNull("the session record must be retained", sessionManager.getSession("ws-a"))
        assertTrue("the session must remain live", terminals.isWorkspaceSessionLive("ws-a"))
        assertEquals("the terminal record must be retained", 1, terminals.terminalCount("ws-a"))
        assertTrue(
            "the marker must be retained until teardown is confirmed",
            File(fileManager.getWorkspaceBasePath("ws-a"), RuntimeLifecycleManager.SHUTDOWN_MARKER).exists()
        )
        assertEquals("the active gate must be retained", "ws-a", manager.activeWorkspaceId.value)

        // A start for an unrelated workspace is blocked because the active
        // workspace's teardown could not be confirmed (and is isolated).
        val blocked = manager.requestStart("ws-b", rootfs())
        assertTrue("start must be blocked by the unconfirmed teardown, was $blocked", blocked is StartOutcome.Blocked)
        assertFalse("ws-b must not have started", terminals.isWorkspaceSessionLive("ws-b"))

        // A confirmed retry completes the teardown and releases all state.
        failTeardown = false
        assertTrue("a confirmed retry must succeed", manager.requestStop("ws-a"))
        assertEquals(RuntimeState.Stopped, sessionManager.getState("ws-a"))
        assertNull("the session must be removed after confirmation", sessionManager.getSession("ws-a"))
        assertFalse("the session must not stay live", terminals.isWorkspaceSessionLive("ws-a"))
        assertEquals("the terminal slot must be released", 0, terminals.terminalCount("ws-a"))
        assertFalse(
            "a confirmed stop must clear the marker",
            File(fileManager.getWorkspaceBasePath("ws-a"), RuntimeLifecycleManager.SHUTDOWN_MARKER).exists()
        )
        assertNull("the gate must clear", manager.activeWorkspaceId.value)
        assertTrue("the isolated workspace must be startable again", manager.requestStart("ws-a", rootfs()) is StartOutcome.Started)
        assertTrue("the fresh terminal slot is available", terminals.terminalCount("ws-a") == 0)
        assertEquals("cleanup for terminal $terminalId", 0, terminals.terminalCount("ws-a"))
    }

    /**
     * shutdown must propagate unconfirmed workspace teardown rather than
     * reporting a clean service stop; the gate is retained for retry and the
     * wake lock is still released in `finally`.
     */
    @Test
    fun shutdownPropagatesUnconfirmedTeardownAndRetainsGateButReleasesWakeLock() = runBlocking {
        val failingRuntime = object : ContainerRuntime by harness.runtime {
            override suspend fun closeWorkspaceSessions(workspaceId: String) {
                throw com.fem.linexa.service.runtime.container.ShutdownIncompleteException(
                    "simulated unconfirmed service teardown for $workspaceId"
                )
            }
        }
        val terminals = WorkspaceTerminalManager(failingRuntime, runtimeTrace, FakeSettingsRepository())
        val manager = RuntimeLifecycleManager(
            sessionManager, terminals, fileManager, runtimeTrace, healthRegistry, wakeLockManager
        )
        assertTrue(manager.requestStart("ws-a", rootfs()) is StartOutcome.Started)
        wakeLockManager.toggle("ws-a")
        assertTrue(wakeLock.isHeld())

        val failure = runCatching { manager.shutdown() }.exceptionOrNull()

        assertTrue(
            "shutdown must propagate ShutdownIncompleteException, got $failure",
            failure is com.fem.linexa.service.runtime.container.ShutdownIncompleteException
        )
        assertEquals("the unconfirmed workspace must stay Stopping", RuntimeState.Stopping, sessionManager.getState("ws-a"))
        assertNotNull("its session record must be retained", sessionManager.getSession("ws-a"))
        assertEquals("the active gate must be retained for a retry", "ws-a", manager.activeWorkspaceId.value)
        assertFalse("shutdown must still release the wake lock in finally", wakeLock.isHeld())
    }

    /**
     * an unconfirmed startup marker isolates only the marked workspace;
     * an unrelated workspace remains startable and a failed stop of the active
     * workspace retains its gate.
     */
    @Test
    fun aPendingMarkerWorkspaceIsIsolatedWhileAnUnrelatedWorkspaceStarts() = runBlocking {
        // Complete the once-per-process sweep before seeding a marker so the
        // marker represents a previous process's crash (discovered at startup).
        manager.startupSweep()
        val markedDir = fileManager.getWorkspaceBasePath("ws-marked")
        markedDir.mkdirs()
        File(markedDir, RuntimeLifecycleManager.SHUTDOWN_MARKER).writeText("ws-marked pending")

        // A fresh manager over the same files discovers/isolates the marker.
        val fresh = RuntimeLifecycleManager(
            sessionManager, terminals, fileManager, runtimeTrace, healthRegistry, wakeLockManager
        )
        fresh.startupSweep()

        val blocked = fresh.requestStart("ws-marked", rootfs())
        assertTrue("the unresolved marked workspace must be blocked, was $blocked", blocked is StartOutcome.Blocked)
        assertNull("it must not take the gate", fresh.activeWorkspaceId.value)
        assertTrue(
            "its marker must be preserved",
            File(fileManager.getWorkspaceBasePath("ws-marked"), RuntimeLifecycleManager.SHUTDOWN_MARKER).exists()
        )

        val started = fresh.requestStart("ws-b", rootfs())
        assertTrue("an unrelated workspace must remain startable, was $started", started is StartOutcome.Started)
        assertEquals("ws-b", fresh.activeWorkspaceId.value)

        // Explicit confirmed stop of the marked workspace clears it and allows a
        // later start; ws-b stays alive because it is the active workspace.
        assertTrue("stopping the marked workspace must confirm its teardown", fresh.requestStop("ws-marked"))
        assertFalse(
            "the confirmed stop must clear the marker",
            File(fileManager.getWorkspaceBasePath("ws-marked"), RuntimeLifecycleManager.SHUTDOWN_MARKER).exists()
        )
        assertEquals("the unrelated active workspace must be untouched", "ws-b", fresh.activeWorkspaceId.value)
        assertTrue("ws-b must still be live", terminals.isWorkspaceSessionLive("ws-b"))
    }

    private fun addFakeProcProcess(
        procRoot: File,
        pid: Int,
        ppid: Int = 1,
        pgrp: Int = pid,
        startTimeTicks: Long = 100L
    ) {
        val dir = File(procRoot, pid.toString())
        require(dir.mkdirs()) { "could not create fake /proc row $dir" }
        val stat = listOf(
            pid, "(proot)", 'S', ppid, pgrp, pid, 0, 4194304, 0, 0, 0, 0, 0, 0, 0, 0, 0,
            20, 0, 1, 0, startTimeTicks, 0
        ).joinToString(" ")
        File(dir, "stat").writeText(stat)
        File(dir, "status").writeText("Name:\tproot\nUid:\t1000\t1000\t1000\t1000\nTracerPid:\t0\n")
    }

    /**
     *  validation gap: service teardown against a REAL unresolved runtime
     * cleanup (an unkillable fake `/proc` tree) must retain `Stopping`, the
     * session, terminal slot, scratch scope and active gate; it must never
     * report `Stopped` until a retry confirms teardown.
     */
    @Test
    fun shutdownWithRealUnresolvedRuntimeCleanupRetainsStoppingUntilConfirmedRetry() = runBlocking {
        val procRoot = tmp.newFolder("proc-shutdown")
        addFakeProcProcess(procRoot, 4000)
        harness.ptyFactory.identityForPid = {
            ProcessIdentity(pid = 4000, startTimeTicks = 100, processGroupId = 4000)
        }
        var nowMs = 0L
        harness.runtime.processTerminatorForTest = ProcessTreeTerminator(
            expectedUid = null,
            sender = ProcessSignalSender { _, _ -> true },
            procRoot = procRoot,
            clockMs = { nowMs },
            sleep = { nowMs += 100 },
            selfPid = 999_999
        )
        val rootfs = rootfs()
        assertTrue(manager.requestStart("ws-a", rootfs) is StartOutcome.Started)
        val terminalId = terminals.openNewTerminal("ws-a", rootfs)
        val scratch = File(harness.bootstrapManager.prootTmpDir, "ws-a/$terminalId")
        val sentinel = File(scratch, "shutdown-sentinel")
        sentinel.writeText("retained")
        wakeLockManager.toggle("ws-a")
        assertTrue(wakeLock.isHeld())

        val failure = runCatching { manager.shutdown() }.exceptionOrNull()

        assertTrue(
            "shutdown must propagate the unresolved runtime cleanup, got $failure",
            failure is ShutdownIncompleteException
        )
        assertEquals(
            "an unconfirmed service shutdown must not report Stopped",
            RuntimeState.Stopping,
            sessionManager.getState("ws-a")
        )
        assertNotNull("the session record must be retained", sessionManager.getSession("ws-a"))
        assertTrue("the workspace session must stay live", terminals.isWorkspaceSessionLive("ws-a"))
        assertEquals("the terminal slot must be retained", 1, terminals.terminalCount("ws-a"))
        assertTrue(
            "the runtime PTY must remain alive",
            harness.runtime.isTerminalAlive("ws-a", terminalId)
        )
        assertEquals("the active gate must be retained", "ws-a", manager.activeWorkspaceId.value)
        assertTrue("the scratch scope must be retained", scratch.exists())
        assertTrue("the scratch sentinel must be retained", sentinel.exists())
        assertFalse("shutdown must still release the wake lock in finally", wakeLock.isHeld())

        // Confirm the tree is gone and retry the same service shutdown.
        File(procRoot, "4000").deleteRecursively()
        runCatching { manager.shutdown() }.getOrThrow()

        assertEquals(RuntimeState.Stopped, sessionManager.getState("ws-a"))
        assertNull("the session must be removed after confirmation", sessionManager.getSession("ws-a"))
        assertFalse("the workspace session must not stay live", terminals.isWorkspaceSessionLive("ws-a"))
        assertEquals("the terminal slot must be released", 0, terminals.terminalCount("ws-a"))
        assertFalse(
            "the runtime PTY must be destroyed after confirmation",
            harness.runtime.isTerminalAlive("ws-a", terminalId)
        )
        assertNull("the gate must clear", manager.activeWorkspaceId.value)
        assertFalse("the confirmed retry must release the scratch scope", scratch.exists())
    }
}
