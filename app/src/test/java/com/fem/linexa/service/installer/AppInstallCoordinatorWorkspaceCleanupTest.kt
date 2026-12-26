package com.fem.linexa.service.installer

import com.fem.linexa.domain.launcher.LauncherApp
import com.fem.linexa.domain.runtime.CommandResult
import com.fem.linexa.service.runtime.RuntimeBinder
import com.fem.linexa.service.runtime.RuntimeTrace
import com.fem.linexa.service.runtime.SessionManager
import com.fem.linexa.service.runtime.WorkspaceFileManager
import com.fem.linexa.service.runtime.WorkspaceHealthRegistry
import com.fem.linexa.service.runtime.WorkspaceTerminalManager
import com.fem.linexa.service.runtime.container.ContainerRuntime
import com.fem.linexa.service.runtime.container.RecoverySweepReport
import com.fem.linexa.service.runtime.features.RecordingGuestFeatureHost
import com.fem.linexa.service.runtime.pty.PtySession
import com.fem.linexa.test.support.FakeAppPendingMarkerStore
import com.fem.linexa.test.support.FakeSettingsRepository
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito

/**
 * workspace deletion must not leave launcher install state behind.
 *
 * `WorkspaceDeleter` already stops the runtime before removing the rootfs;
 * this test pins the second half of that contract: `clearWorkspace` removes
 * every `workspaceId::*` entry from both the published [AppInstallCoordinator]
 * state and the active-job registry, cancels the guest coroutines, and clears
 * the durable pending markers — without touching any other workspace.
 *
 * The runtime fake keeps the guest command suspended until cancelled, so the
 * "job is active" and "cancellation really reached the exec" assertions are
 * deterministic rather than timing guesses.
 */
class AppInstallCoordinatorWorkspaceCleanupTest {

    private lateinit var pendingStore: FakeAppPendingMarkerStore
    private lateinit var coordinator: AppInstallCoordinator

    @Before
    fun setUp() {
        pendingStore = FakeAppPendingMarkerStore()
        coordinator = AppInstallCoordinator(
            Mockito.mock(AppInstallProbe::class.java),
            pendingStore,
            AppPrerequisiteManager(Mockito.mock(AppInstallProbe::class.java)),
            //  constructor: cleanup never runs an update, so these are inert.
            Mockito.mock(AppUpdateManager::class.java),
            Mockito.mock(AppVersionVerifier::class.java)
        )
    }

    @Test
    fun `clearWorkspace cancels only that workspace's jobs and markers`() = runBlocking {
        val runtime = HangingRuntime()
        coordinator.attachBinder(binder(runtime))

        coordinator.install(VICTIM, app("python"))
        await("the victim's marker to be persisted") {
            pendingStore.markers(VICTIM).containsKey("python")
        }
        coordinator.install(SURVIVOR, app("git"))
        await("the survivor's marker to be persisted") {
            pendingStore.markers(SURVIVOR).containsKey("git")
        }
        await("both guest commands to start") { runtime.started.get() == 2 }

        assertTrue(coordinator.isJobActive(VICTIM, "python"))
        assertTrue(coordinator.isJobActive(SURVIVOR, "git"))
        assertTrue(coordinator.jobs.value.containsKey("$VICTIM::python"))
        assertTrue(coordinator.jobs.value.containsKey("$SURVIVOR::git"))

        coordinator.clearWorkspace(VICTIM)

        assertFalse(
            "no job state may survive its workspace",
            coordinator.jobs.value.keys.any { it.startsWith("$VICTIM::") }
        )
        assertFalse(coordinator.isJobActive(VICTIM, "python"))
        assertTrue("pending markers must be gone", pendingStore.markers(VICTIM).isEmpty())

        assertTrue("another workspace's job must survive", coordinator.isJobActive(SURVIVOR, "git"))
        assertTrue(
            "another workspace's marker must survive",
            pendingStore.markers(SURVIVOR).containsKey("git")
        )

        // The cancellation must reach the exec that was really in flight.
        assertEquals(
            "apt-get install -y python",
            withTimeout(5_000) { runtime.cancelled.await() }
        )

        // Tidy up the survivor so no coroutine outlives this test.
        coordinator.clearWorkspace(SURVIVOR)
        assertTrue(coordinator.jobs.value.isEmpty())
    }

    @Test
    fun `clearWorkspace also drops terminal job states`() = runBlocking {
        val runtime = HangingRuntime()
        coordinator.attachBinder(binder(runtime))
        coordinator.install(VICTIM, app("python"))
        await("the job to write its marker") {
            pendingStore.markers(VICTIM).containsKey("python")
        }

        // No output has been produced, so the safe-cancel path is available.
        // It publishes a terminal CANCELLED state and deliberately LEAVES it
        // in `jobs` for the indicator — the state a workspace delete must
        // still clean up.
        assertTrue(coordinator.cancelIfSafe(VICTIM, "python"))
        await("the cancellation to be published") {
            coordinator.jobs.value["$VICTIM::python"]?.result ==
                AppInstallCoordinator.JobState.Result.CANCELLED
        }
        assertTrue(coordinator.jobs.value.containsKey("$VICTIM::python"))

        coordinator.clearWorkspace(VICTIM)

        assertTrue(coordinator.jobs.value.isEmpty())
        assertTrue(pendingStore.markers(VICTIM).isEmpty())
        assertEquals(
            "apt-get install -y python",
            withTimeout(5_000) { runtime.cancelled.await() }
        )
    }

    @Test
    fun `a marker store failure does not abort workspace cleanup`() = runBlocking {
        val exploding = object : AppPendingMarkerStore {
            override fun observe(workspaceId: String) = emptyFlow<Map<String, PendingAppOperation>>()

            override suspend fun snapshot(workspaceId: String): Map<String, PendingAppOperation> =
                emptyMap()

            override suspend fun put(workspaceId: String, marker: PendingAppOperation) = Unit

            override suspend fun clear(
                workspaceId: String,
                appIds: Collection<String>,
                beforeEpochMs: Long?
            ) = Unit

            override suspend fun rewrite(
                workspaceId: String,
                markers: Map<String, PendingAppOperation>
            ) {
                throw IllegalStateException("storage unavailable")
            }
        }
        val resilient = AppInstallCoordinator(
            Mockito.mock(AppInstallProbe::class.java),
            exploding,
            AppPrerequisiteManager(Mockito.mock(AppInstallProbe::class.java)),
            //  constructor: cleanup never runs an update, so these are inert.
            Mockito.mock(AppUpdateManager::class.java),
            Mockito.mock(AppVersionVerifier::class.java)
        )

        // The row is normally already deleted by the time cleanup runs; a
        // storage failure must never turn a completed delete into an error.
        resilient.clearWorkspace("ws-any")
    }

    private fun binder(runtime: ContainerRuntime): RuntimeBinder {
        val fileManager = Mockito.mock(WorkspaceFileManager::class.java)
        Mockito.`when`(fileManager.getRootfsPath(anyString())).thenReturn(File("/tmp/rootfs"))
        return RuntimeBinder(
            sessionManager = Mockito.mock(SessionManager::class.java),
            containerRuntime = runtime,
            fileManager = fileManager,
            workspaceTerminalManager = WorkspaceTerminalManager(
                runtime,
                RuntimeTrace(),
                FakeSettingsRepository()
            ),
            guestFeatureHost = RecordingGuestFeatureHost(),
            events = MutableSharedFlow(),
            healthRegistry = WorkspaceHealthRegistry()
        )
    }

    private fun app(id: String) = LauncherApp(
        id = id,
        name = id,
        description = null,
        iconKey = null,
        category = null,
        launchCommand = null,
        installCommand = "apt-get install -y $id",
        removeCommand = null,
        verificationPackages = emptyList(),
        verificationExecutables = emptyList(),
        launchAsRoot = false
    )

    private fun await(what: String, timeoutMs: Long = 10_000, condition: () -> Boolean) {
        val deadlineNanos = System.nanoTime() + timeoutMs * 1_000_000L
        while (!condition()) {
            if (System.nanoTime() > deadlineNanos) fail("timed out waiting for $what")
            Thread.sleep(10)
        }
    }

    /**
     * A runtime whose one-shot exec suspends until the coordinator cancels
     * the coroutine. [cancelled] records the command that was interrupted, so
     * a passing assertion proves cleanup reached the in-flight guest work.
     */
    private class HangingRuntime : ContainerRuntime {
        val started = AtomicInteger()
        val cancelled = CompletableDeferred<String>()

        override suspend fun execStreaming(
            workspaceId: String,
            rootfsPath: String,
            command: String,
            timeoutSeconds: Long,
            onLine: (String) -> Unit
        ): CommandResult {
            started.incrementAndGet()
            return try {
                CompletableDeferred<Unit>().await()
                error("unreachable")
            } catch (e: CancellationException) {
                cancelled.complete(command)
                throw e
            }
        }

        override suspend fun openTerminal(
            workspaceId: String,
            rootfsPath: String,
            terminalId: String,
            asRoot: Boolean
        ): PtySession = error("not used")

        override fun getTerminal(workspaceId: String, terminalId: String): PtySession? = null

        override fun isTerminalAlive(workspaceId: String, terminalId: String): Boolean = false

        override suspend fun closeTerminal(workspaceId: String, terminalId: String) = Unit

        override suspend fun closeWorkspaceSessions(workspaceId: String) = Unit

        override suspend fun exec(
            workspaceId: String,
            rootfsPath: String,
            command: String
        ): CommandResult = CommandResult(exitCode = 0, output = "")

        override suspend fun execWithInput(
            workspaceId: String,
            rootfsPath: String,
            command: String,
            stdin: String
        ): CommandResult = exec(workspaceId, rootfsPath, command)

        override suspend fun startDaemon(
            workspaceId: String,
            rootfsPath: String,
            name: String,
            command: String
        ): Boolean = false

        override suspend fun stopDaemon(workspaceId: String, name: String) = Unit

        override fun isDaemonAlive(workspaceId: String, name: String): Boolean = false

        override suspend fun stopAllDaemons(workspaceId: String) = Unit

        override suspend fun startupRecoverySweep(): RecoverySweepReport =
            RecoverySweepReport(0, 0, 0)
    }

    private companion object {
        const val VICTIM = "ws-victim"
        const val SURVIVOR = "ws-survivor"
    }
}
