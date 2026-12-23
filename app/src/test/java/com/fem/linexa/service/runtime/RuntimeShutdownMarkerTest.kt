package com.fem.linexa.service.runtime

import com.fem.linexa.test.support.FakeSettingsRepository
import android.app.Application
import com.fem.linexa.domain.runtime.DEFAULT_TERMINAL_ID
import com.fem.linexa.domain.runtime.RuntimeState
import com.fem.linexa.service.runtime.wakelock.RecordingWakeLock
import com.fem.linexa.service.runtime.wakelock.WorkspaceWakeLockManager
import com.fem.linexa.test.support.FakeProot
import com.fem.linexa.test.support.ProotRuntimeTestHarness
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.Mockito

/**
 * the shutdown-marker lifecycle that makes the
 * off-Main service teardown crash-safe.
 *
 * `RuntimeService.onDestroy` writes one marker per still-active workspace
 * SYNCHRONOUSLY before it returns (Android may kill the process the moment it
 * does), then runs teardown off Main. The marker is a RESERVATION: a clean
 * teardown clears it ([RuntimeLifecycleManager.stopWorkspaceLocked]'s success
 * path); only a death or teardown failure between write and clear leaves it
 * behind — and the next process's startup sweep must then run the pending
 * teardown and consume it.
 *
 * Same harness as [RuntimeLifecycleManagerTest]: the fake-PRoot runtime, a
 * tmp-dir-backed [WorkspaceFileManager] (harness.create() stubs `filesDir`),
 * and the real [WorkspaceTerminalManager] so the sweep's `closeWorkspace`
 * has a real terminal to close.
 */
class RuntimeShutdownMarkerTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var prootDir: File
    private lateinit var harness: ProotRuntimeTestHarness
    private lateinit var runtimeTrace: RuntimeTrace
    private lateinit var healthRegistry: WorkspaceHealthRegistry
    private lateinit var sessionManager: SessionManager
    private lateinit var fileManager: WorkspaceFileManager
    private lateinit var terminals: WorkspaceTerminalManager
    private lateinit var wakeLock: RecordingWakeLock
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
        healthRegistry = WorkspaceHealthRegistry()
        sessionManager = SessionManager(runtimeTrace, healthRegistry)
        val app = Mockito.mock(Application::class.java)
        Mockito.`when`(app.filesDir).thenReturn(harness.filesDir)
        fileManager = WorkspaceFileManager(app)
        terminals = WorkspaceTerminalManager(harness.runtime, runtimeTrace, FakeSettingsRepository())
        wakeLock = RecordingWakeLock()
        manager = RuntimeLifecycleManager(
            sessionManager,
            terminals,
            fileManager,
            runtimeTrace,
            healthRegistry,
            newWakeLockManager()
        )
    }

    /** Mirrors production: the wake-lock expiry timer outlives any single caller. */
    private fun newWakeLockManager(): WorkspaceWakeLockManager =
        WorkspaceWakeLockManager(
            wakeLock = wakeLock,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        )

    private fun markerFor(workspaceId: String): File =
        File(fileManager.getWorkspaceBasePath(workspaceId), RuntimeLifecycleManager.SHUTDOWN_MARKER)

    private suspend fun start(workspaceId: String): StartOutcome =
        manager.requestStart(workspaceId, harness.fakeRootfs().absolutePath)

    @Test
    fun anActiveWorkspaceGetsAMarkerWhenShutdownIsPending() = runBlocking {
        assertTrue("workspace must start", start("ws-a") is StartOutcome.Started)

        manager.writeShutdownMarkers()

        assertTrue("the pending teardown must be recorded on disk", markerFor("ws-a").exists())
        assertTrue(
            "the marker names the workspace it reserves",
            markerFor("ws-a").readText().startsWith("ws-a ")
        )
    }

    @Test
    fun aWorkspaceWithoutAnActiveSessionGetsNoMarker() = runBlocking {
        manager.writeShutdownMarkers()
        assertFalse("no active session — nothing to reserve", markerFor("ws-a").exists())
    }

    @Test
    fun aCleanStopClearsTheMarkerTheTeardownReserved() = runBlocking {
        assertTrue(start("ws-a") is StartOutcome.Started)
        manager.writeShutdownMarkers()
        assertTrue(markerFor("ws-a").exists())

        assertTrue(manager.requestStop("ws-a"))

        assertFalse("the completed teardown must release the reservation", markerFor("ws-a").exists())
    }

    @Test
    fun aStoppedWorkspaceGetsNoNewMarker() = runBlocking {
        assertTrue(start("ws-a") is StartOutcome.Started)
        assertTrue(manager.requestStop("ws-a"))

        manager.writeShutdownMarkers()

        assertFalse(markerFor("ws-a").exists())
    }

    @Test
    fun aCrashedShutdownsMarkerIsRetainedAndIsolatesTheWorkspaceOnTheNextStartupSweep() = runBlocking {
        assertTrue(start("ws-a") is StartOutcome.Started)
        // Part 15: a started workspace has no terminal; open the one the dead
        // process "left behind".
        val leftoverRootfs = harness.fakeRootfs().absolutePath
        terminals.openNewTerminal("ws-a", leftoverRootfs)
        manager.writeShutdownMarkers()
        assertTrue(markerFor("ws-a").exists())

        // The process dies right after onDestroy returned: the session records
        // (in-memory) are gone, the marker survived, and the terminal the dead
        // process left behind is still tracked by the terminal manager. The
        // next process reconstructs the manager over the same on-disk state —
        // a FRESH SessionManager over the SAME file/terminal managers.
        val nextSessionManager = SessionManager(RuntimeTrace(), WorkspaceHealthRegistry())
        val nextProcessManager = RuntimeLifecycleManager(
            nextSessionManager,
            terminals,
            fileManager,
            RuntimeTrace(),
            WorkspaceHealthRegistry(),
            newWakeLockManager()
        )

        nextProcessManager.startupSweep()

        assertTrue(
            "the unresolved marker must be preserved — a fresh process cannot confirm teardown",
            markerFor("ws-a").exists()
        )
        assertTrue(
            "the sweep must not close the terminal left behind",
            harness.runtime.isTerminalAlive("ws-a", DEFAULT_TERMINAL_ID)
        )

        val blocked = nextProcessManager.requestStart("ws-a", leftoverRootfs)
        assertTrue("an unresolved marked workspace must be blocked, was $blocked", blocked is StartOutcome.Blocked)
        assertNull("the isolated workspace must not take the active gate", nextProcessManager.activeWorkspaceId.value)
        assertEquals("the isolated workspace's session state must be untouched", RuntimeState.Stopped, nextSessionManager.getState("ws-a"))
        assertTrue("the marker must still exist after the blocked start", markerFor("ws-a").exists())

        // Unrelated workspaces stay startable while the marked one is isolated.
        val unrelatedRootfs = harness.fakeRootfs().absolutePath
        val startedB = nextProcessManager.requestStart("ws-b", unrelatedRootfs)
        assertTrue("an unrelated workspace must remain startable, was $startedB", startedB is StartOutcome.Started)
        assertEquals("ws-b", nextProcessManager.activeWorkspaceId.value)

        // An explicit confirmed stop completes the pending teardown, clears
        // the marker, and un-isolates the workspace for a later start.
        assertTrue("stopping ws-b must succeed", nextProcessManager.requestStop("ws-b"))
        assertTrue("stopping the marked workspace must confirm its teardown", nextProcessManager.requestStop("ws-a"))
        assertFalse("a confirmed stop must clear the marker", markerFor("ws-a").exists())
        assertTrue(
            "a confirmed stop must close the leftover terminal",
            !harness.runtime.isTerminalAlive("ws-a", DEFAULT_TERMINAL_ID)
        )
        val restarted = nextProcessManager.requestStart("ws-a", leftoverRootfs)
        assertTrue("a resolved workspace must be startable again, was $restarted", restarted is StartOutcome.Started)
    }
}
