package com.fem.linexa.service.installer

import com.fem.linexa.domain.launcher.LauncherApp
import com.fem.linexa.domain.packagemanager.AvailablePkg
import com.fem.linexa.domain.packagemanager.InstalledPkg
import com.fem.linexa.domain.packagemanager.OperationEvent
import com.fem.linexa.domain.packagemanager.PackageManagerDetector
import com.fem.linexa.domain.packagemanager.PackageManagerRegistry
import com.fem.linexa.domain.packagemanager.PackageProvider
import com.fem.linexa.domain.packagemanager.PackageSearchPage
import com.fem.linexa.domain.packagemanager.PkgManagerInfo
import com.fem.linexa.domain.runtime.CommandExecutor
import com.fem.linexa.domain.runtime.CommandResult
import com.fem.linexa.service.rootfs.WorkspaceRootFsMetadata
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito

/**
 * the update flow at the manager boundary, with a scripted guest.
 *
 * The tests prove behaviour, not implementation: a zero exit code succeeds
 * only when the post-update version is measured and not older than the
 * pre-update version (or the caller's minimum); every other path is a failure
 * with an actionable message. Retry, prerequisite ordering, downgrade refusal
 * and unparseable banners are covered explicitly.
 */
class AppUpdateManagerTest {

    @Test
    fun `a successful update measures before and after and reports both versions`() = runBlocking {
        val executor = executor(
            claudeVersions = listOf("2.0.36 (Claude Code)", "2.0.37 (Claude Code)")
        )
        val (outcome, stages) = runUpdate(executor)

        assertEquals(
            AppUpdateManager.Outcome.Updated(
                versionBefore = AppPrerequisites.Version(2, 0, 36),
                versionAfter = AppPrerequisites.Version(2, 0, 37)
            ),
            outcome
        )
        assertEquals(
            listOf(AppUpdateManager.Stage.UPDATING, AppUpdateManager.Stage.VERIFYING),
            stages
        )
        assertEquals("the update command runs exactly once", 1, executor.updateRuns)
        assertEquals("the version is measured before and after", 2, executor.claudeVersionProbes)
    }

    @Test
    fun `an already current app is updated without inventing a version`() = runBlocking {
        val executor = executor(claudeVersions = listOf("2.0.36", "2.0.36"))
        val outcome = runUpdate(executor).first

        assertEquals(
            AppUpdateManager.Outcome.Updated(
                versionBefore = AppPrerequisites.Version(2, 0, 36),
                versionAfter = AppPrerequisites.Version(2, 0, 36)
            ),
            outcome
        )
    }

    @Test
    fun `a non-zero update exit is never reported as updated`() = runBlocking {
        val executor = executor(
            claudeVersions = listOf("2.0.36"),
            updateResults = listOf(CommandResult(7, "npm ERR!"))
        )
        val (outcome, stages) = runUpdate(executor)

        val failed = outcome as AppUpdateManager.Outcome.Failed
        assertTrue("must name the exit code: ${failed.message}", failed.message.contains("code 7"))
        assertEquals("no post-update probe may run", 1, executor.claudeVersionProbes)
        assertEquals(listOf(AppUpdateManager.Stage.UPDATING), stages)
    }

    @Test
    fun `an unparseable post-update version fails verification`() = runBlocking {
        val executor = executor(claudeVersions = listOf("2.0.36", "Claude Code (unknown build)"))
        val (outcome, stages) = runUpdate(executor)

        val failed = outcome as AppUpdateManager.Outcome.Failed
        assertTrue(
            "must explain that the new version is unreadable: ${failed.message}",
            failed.message.contains("no recognisable version")
        )
        assertEquals(
            listOf(AppUpdateManager.Stage.UPDATING, AppUpdateManager.Stage.VERIFYING),
            stages
        )
    }

    @Test
    fun `a downgrade is refused even when the update command exits zero`() = runBlocking {
        val executor = executor(claudeVersions = listOf("2.0.36", "1.9.0"))
        val failed = runUpdate(executor).first as AppUpdateManager.Outcome.Failed

        assertTrue("must name the downgraded version: ${failed.message}", failed.message.contains("1.9"))
        assertTrue("must name the required floor: ${failed.message}", failed.message.contains("2.0.36"))
        assertTrue(
            "must not claim the update is safe: ${failed.message}",
            failed.message.contains("partially updated")
        )
    }

    @Test
    fun `a caller minimum above the current version is enforced`() = runBlocking {
        val executor = executor(claudeVersions = listOf("1.5.0", "1.8.0"))
        val failed = runUpdate(
            executor,
            minimum = AppPrerequisites.Version(2, 0)
        ).first as AppUpdateManager.Outcome.Failed

        assertTrue(
            "must name the caller's minimum: ${failed.message}",
            failed.message.contains("2 or newer")
        )
    }

    @Test
    fun `a caller minimum is satisfied by a newer version`() = runBlocking {
        val executor = executor(claudeVersions = listOf("1.5.0", "2.1.0"))
        val outcome = runUpdate(
            executor,
            minimum = AppPrerequisites.Version(2, 0)
        ).first

        assertEquals(
            AppUpdateManager.Outcome.Updated(
                versionBefore = AppPrerequisites.Version(1, 5, 0),
                versionAfter = AppPrerequisites.Version(2, 1, 0)
            ),
            outcome
        )
    }

    @Test
    fun `an app whose executable is missing is not updated`() = runBlocking {
        val executor = executor(claudeVersions = listOf("2.0.36"), presence = false)
        val (outcome, stages) = runUpdate(executor)

        val failed = outcome as AppUpdateManager.Outcome.Failed
        assertTrue("must say the executable is missing: ${failed.message}", failed.message.contains("not found"))
        assertTrue("must offer a next step: ${failed.message}", failed.message.contains("Install it first"))
        assertEquals("the update command must not run", 0, executor.updateRuns)
        assertTrue("no stage may claim an update started", stages.isEmpty())
    }

    @Test
    fun `an unparseable version before the update refuses to start`() = runBlocking {
        val executor = executor(claudeVersions = listOf("Claude Code"))
        val failed = runUpdate(executor).first as AppUpdateManager.Outcome.Failed

        assertTrue(
            "must explain why the baseline is unusable: ${failed.message}",
            failed.message.contains("no recognisable version")
        )
        assertEquals(0, executor.updateRuns)
    }

    @Test
    fun `a missing update command is refused without touching the guest`() = runBlocking {
        val executor = executor(claudeVersions = emptyList())
        val outcome = runUpdate(executor, app = app(updateCommand = null)).first

        assertTrue(outcome is AppUpdateManager.Outcome.Failed)
        assertTrue(
            "the refusal must name the missing catalog action",
            (outcome as AppUpdateManager.Outcome.Failed).message.contains("no update command")
        )
        assertTrue("no guest command may run", executor.guestCommands.isEmpty())
    }

    @Test
    fun `retry after a failed update succeeds`() = runBlocking {
        val executor = executor(
            claudeVersions = listOf("2.0.36", "2.0.36", "2.0.37"),
            updateResults = listOf(CommandResult(1, "network"), CommandResult(0, ""))
        )
        val manager = managerFor()

        val first = runUpdate(executor, manager = manager).first
        val second = runUpdate(executor, manager = manager).first

        assertTrue("the first attempt must fail", first is AppUpdateManager.Outcome.Failed)
        assertEquals(
            AppUpdateManager.Outcome.Updated(
                versionBefore = AppPrerequisites.Version(2, 0, 36),
                versionAfter = AppPrerequisites.Version(2, 0, 37)
            ),
            second
        )
        assertEquals("both attempts ran the command", 2, executor.updateRuns)
    }

    @Test
    fun `a prerequisite is installed through the package manager before the update`() = runBlocking {
        val provider = FakeProvider()
        val executor = executor(claudeVersions = listOf("2.0.36", "2.0.37"))
        val outcome = runUpdate(
            executor,
            app = app(prerequisites = listOf("nodejs>=18")),
            manager = managerFor(provider)
        ).first

        assertTrue("the update must succeed after its prerequisite", outcome is AppUpdateManager.Outcome.Updated)
        assertEquals("the declared prerequisite is installed once", listOf("nodejs"), provider.installRequests)
        assertEquals(1, executor.updateRuns)
    }

    @Test
    fun `an unavailable prerequisite stops the update before any probe or command`() = runBlocking {
        val executor = executor(
            claudeVersions = listOf("2.0.36"),
            detectedManager = null
        )
        val failed = runUpdate(
            executor,
            app = app(prerequisites = listOf("nodejs>=18")),
            manager = managerFor()
        ).first as AppUpdateManager.Outcome.Failed

        assertTrue(
            "must name the missing prerequisite support: ${failed.message}",
            failed.message.contains("no supported package manager")
        )
        assertEquals("no version may be probed", 0, executor.claudeVersionProbes)
        assertEquals("the update command must not run", 0, executor.updateRuns)
    }

    @Test
    fun `a streaming failure is reported, not converted into success`() = runBlocking {
        val executor = executor(
            claudeVersions = listOf("2.0.36"),
            failStreaming = true
        )
        val failed = runUpdate(executor).first as AppUpdateManager.Outcome.Failed

        assertTrue(
            "must report the failed launch: ${failed.message}",
            failed.message.contains("could not run")
        )
        assertEquals("no post-update probe may run", 1, executor.claudeVersionProbes)
    }

    // ── fixtures ────────────────────────────────────────────────────────────

    private suspend fun runUpdate(
        executor: FakeExecutor,
        app: LauncherApp = app(),
        minimum: AppPrerequisites.Version? = null,
        manager: AppUpdateManager = managerFor()
    ): Pair<AppUpdateManager.Outcome, List<AppUpdateManager.Stage>> {
        val stages = mutableListOf<AppUpdateManager.Stage>()
        val outcome = manager.update(executor, WS, app, minimum, onLine = {}) { stages += it }
        return outcome to stages
    }

    private fun app(
        updateCommand: String? = UPDATE_COMMAND,
        prerequisites: List<String> = emptyList()
    ) = LauncherApp(
        id = "builtin:claude-code",
        name = "Claude Code",
        description = null,
        iconKey = "terminal",
        category = "AI Agents",
        launchCommand = "claude",
        installCommand = "npm install -g @anthropic-ai/claude-code",
        removeCommand = "npm uninstall -g @anthropic-ai/claude-code",
        verificationPackages = emptyList(),
        verificationExecutables = listOf("claude"),
        launchAsRoot = false,
        prerequisites = prerequisites,
        updateCommand = updateCommand
    )

    private fun managerFor(provider: PackageProvider? = null): AppUpdateManager {
        val registry = Mockito.mock(PackageManagerRegistry::class.java)
        if (provider != null) {
            Mockito.`when`(registry.providerFor(provider.key)).thenReturn(provider)
        }
        val metadata = Mockito.mock(WorkspaceRootFsMetadata::class.java)
        Mockito.`when`(metadata.of(WS)).thenReturn(null)
        val probe = AppInstallProbe(registry, metadata)
        return AppUpdateManager(AppPrerequisiteManager(probe), AppVersionVerifier())
    }

    private fun executor(
        claudeVersions: List<String>,
        updateResults: List<CommandResult> = emptyList(),
        presence: Boolean = true,
        detectedManager: String? = PackageManagerDetector.KEY_APT,
        failStreaming: Boolean = false
    ) = FakeExecutor(
        claudeVersions = ArrayDeque(claudeVersions),
        updateResults = ArrayDeque(updateResults),
        presence = presence,
        detectedManager = detectedManager,
        failStreaming = failStreaming
    )

    private class FakeExecutor(
        private val claudeVersions: ArrayDeque<String>,
        private val updateResults: ArrayDeque<CommandResult>,
        private val presence: Boolean,
        private val detectedManager: String?,
        private val failStreaming: Boolean
    ) : CommandExecutor {
        val guestCommands = mutableListOf<String>()
        var claudeVersionProbes = 0
            private set
        var updateRuns = 0
            private set

        override suspend fun execCommand(workspaceId: String, command: String): CommandResult {
            guestCommands += command
            return when {
                command == PackageManagerDetector.PROBE_COMMAND -> CommandResult(
                    0,
                    detectedManager?.let { "/usr/bin/apt-get\n" }.orEmpty()
                )
                command == PackageManagerDetector.OS_RELEASE_COMMAND -> CommandResult(0, "ID=debian\n")
                command.startsWith("command -v ") -> CommandResult(if (presence) 0 else 1, "")
                command == "node --version 2>&1" -> CommandResult(0, "v20.11.1")
                command == "claude --version 2>&1" -> {
                    claudeVersionProbes++
                    val output = claudeVersions.removeFirstOrNull()
                        ?: error("unexpected claude version probe")
                    if (output == MISSING) CommandResult(127, "not found") else CommandResult(0, output)
                }
                else -> error("unexpected guest command: $command")
            }
        }

        override suspend fun execCommandStreaming(
            workspaceId: String,
            command: String,
            timeoutSeconds: Long,
            onLine: (String) -> Unit
        ): CommandResult {
            guestCommands += command
            updateRuns++
            check(command == UPDATE_COMMAND) { "unexpected streaming command: $command" }
            onLine("updating claude…")
            if (failStreaming) throw IllegalStateException("guest bridge unavailable")
            return updateResults.removeFirstOrNull() ?: CommandResult(0, "")
        }
    }

    private class FakeProvider(
        override val key: String = PackageManagerDetector.KEY_APT,
        private val installed: MutableSet<String> = linkedSetOf()
    ) : PackageProvider {
        val installRequests = mutableListOf<String>()

        override suspend fun metadata(
            runtimeBinder: CommandExecutor,
            workspaceId: String
        ): PkgManagerInfo = PkgManagerInfo("apt", "2.6.1")

        override suspend fun listInstalled(
            runtimeBinder: CommandExecutor,
            workspaceId: String
        ): List<InstalledPkg> = emptyList()

        override suspend fun installedNames(
            runtimeBinder: CommandExecutor,
            workspaceId: String
        ): Set<String> = installed.toSet()

        override suspend fun search(
            runtimeBinder: CommandExecutor,
            workspaceId: String,
            query: String,
            limit: Int,
            offset: Int
        ): PackageSearchPage = PackageSearchPage(0, emptyList<AvailablePkg>())

        override suspend fun refreshSources(
            runtimeBinder: CommandExecutor,
            workspaceId: String
        ): Flow<OperationEvent> = listOf<OperationEvent>(OperationEvent.Success("")).asFlow()

        override suspend fun install(
            runtimeBinder: CommandExecutor,
            workspaceId: String,
            packageName: String
        ): Flow<OperationEvent> {
            installRequests += packageName
            return flow {
                emit(OperationEvent.Success(""))
                installed += packageName
            }
        }

        override suspend fun remove(
            runtimeBinder: CommandExecutor,
            workspaceId: String,
            packageName: String
        ): Flow<OperationEvent> = emptyFlow()

        override suspend fun upgrade(
            runtimeBinder: CommandExecutor,
            workspaceId: String
        ): Flow<OperationEvent> = emptyFlow()

        override suspend fun isInstalled(
            runtimeBinder: CommandExecutor,
            workspaceId: String,
            packageName: String
        ): Boolean = packageName in installed
    }

    private companion object {
        const val WS = "ws-update-test"
        const val UPDATE_COMMAND = "npm install -g @anthropic-ai/claude-code@latest"
        const val MISSING = "MISSING"
    }
}
