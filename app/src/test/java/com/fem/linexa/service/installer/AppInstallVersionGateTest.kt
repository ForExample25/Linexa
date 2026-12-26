package com.fem.linexa.service.installer

import com.fem.linexa.domain.launcher.LauncherApp
import com.fem.linexa.domain.packagemanager.PackageManagerRegistry
import com.fem.linexa.domain.runtime.CommandResult
import com.fem.linexa.service.rootfs.WorkspaceRootFsMetadata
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
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito

/**
 * the install-side half of version verification.
 *
 * An install command exiting zero is not proof of an installed version. For an
 * app that declares its own update command (i.e. one npm/dpkg cannot verify),
 * the coordinator must run the app's executable and publish a measured
 * version; an unreadable banner is a failed install, never "installed,
 * version unknown".
 *
 * The guest is a scripted [RecordingGuestFeatureHost] behind the real
 * [RuntimeBinder], so the test exercises the coordinator, probe, verifier and
 * command plumbing together without a device.
 */
class AppInstallVersionGateTest {

    @Test
    fun `a successful install records the measured version`() = runBlocking {
        val host = hostWithVersion("2.0.36 (Claude Code)")
        val runtime = ScriptedRuntime()
        val job = installAndAwait(runtime, host, app())

        assertEquals(AppInstallCoordinator.JobState.Result.INSTALLED, job.result)
        assertNull("install has no before-version", job.versionBefore)
        assertEquals(AppPrerequisites.Version(2, 0, 36), job.versionAfter)
        assertEquals(listOf(INSTALL_COMMAND), runtime.streamed)
        assertTrue(
            "the version must come from the app's executable",
            host.execCalls.any { it == "claude --version 2>&1" }
        )
    }

    @Test
    fun `an install whose version cannot be read fails instead of succeeding`() = runBlocking {
        val host = hostWithVersion("Claude Code (unknown build)")
        val job = installAndAwait(ScriptedRuntime(), host, app())

        assertEquals(AppInstallCoordinator.JobState.Result.FAILED, job.result)
        assertTrue(
            "must explain that the installed version is unreadable: ${job.message}",
            job.message.orEmpty().contains("no recognisable version")
        )
        assertNull("no version may be fabricated", job.versionAfter)
    }

    @Test
    fun `a package-managed app keeps the P4-04 behaviour without a version gate`() = runBlocking {
        val host = hostWithVersion("not even parsed")
        val job = installAndAwait(ScriptedRuntime(), host, app(updateCommand = null))

        assertEquals(AppInstallCoordinator.JobState.Result.INSTALLED, job.result)
        assertNull(job.versionAfter)
        assertTrue(
            "an app without an update command must not be probed for --version",
            host.execCalls.none { it.contains("--version") }
        )
    }

    // ── fixtures ────────────────────────────────────────────────────────────

    private suspend fun installAndAwait(
        runtime: ContainerRuntime,
        host: RecordingGuestFeatureHost,
        app: LauncherApp
    ): AppInstallCoordinator.JobState {
        val coordinator = coordinator(runtime, host)
        coordinator.install(WS, app)
        val deadlineNanos = System.nanoTime() + 10_000 * 1_000_000L
        while (true) {
            val job = coordinator.jobs.value.values
                .firstOrNull { it.app.id == app.id && it.isTerminal }
            if (job != null) return job
            if (System.nanoTime() > deadlineNanos) {
                fail("timed out waiting for the install job")
            }
            Thread.sleep(10)
        }
    }

    private fun coordinator(
        runtime: ContainerRuntime,
        host: RecordingGuestFeatureHost
    ): AppInstallCoordinator {
        val metadata = Mockito.mock(WorkspaceRootFsMetadata::class.java)
        Mockito.`when`(metadata.of(WS)).thenReturn(null)
        val probe = AppInstallProbe(Mockito.mock(PackageManagerRegistry::class.java), metadata)
        val prerequisites = AppPrerequisiteManager(probe)
        val verifier = AppVersionVerifier()
        return AppInstallCoordinator(
            probe = probe,
            markers = FakeAppPendingMarkerStore(),
            prerequisites = prerequisites,
            updates = AppUpdateManager(prerequisites, verifier),
            verifier = verifier
        ).also { it.attachBinder(binder(runtime, host)) }
    }

    private fun binder(
        runtime: ContainerRuntime,
        host: RecordingGuestFeatureHost
    ): RuntimeBinder {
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
            guestFeatureHost = host,
            events = MutableSharedFlow(),
            healthRegistry = WorkspaceHealthRegistry()
        )
    }

    private fun hostWithVersion(output: String) = RecordingGuestFeatureHost().apply {
        responses["claude --version"] = CommandResult(0, output)
    }

    private fun app(updateCommand: String? = UPDATE_COMMAND) = LauncherApp(
        id = APP_ID,
        name = "Claude Code",
        description = null,
        iconKey = null,
        category = null,
        launchCommand = "claude",
        installCommand = INSTALL_COMMAND,
        removeCommand = "npm uninstall -g @anthropic-ai/claude-code",
        verificationPackages = emptyList(),
        verificationExecutables = listOf("claude"),
        launchAsRoot = false,
        updateCommand = updateCommand
    )

    /** The streaming install succeeds; probes go through the feature host. */
    private class ScriptedRuntime : ContainerRuntime {
        val streamed = mutableListOf<String>()

        override suspend fun execStreaming(
            workspaceId: String,
            rootfsPath: String,
            command: String,
            timeoutSeconds: Long,
            onLine: (String) -> Unit
        ): CommandResult {
            streamed += command
            onLine("installed")
            return CommandResult(0, "installed")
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
        ): CommandResult = error("one-shot commands must go through the feature host")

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
        const val WS = "ws-install-version"
        const val APP_ID = "builtin:claude-code"
        const val INSTALL_COMMAND = "npm install -g @anthropic-ai/claude-code"
        const val UPDATE_COMMAND = "npm install -g @anthropic-ai/claude-code@latest"
    }
}
