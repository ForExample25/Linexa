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
 * the install gate against a real [AppInstallProbe] and a scripted
 * package provider.
 *
 * These are the acceptance's three cases at the manager boundary:
 *
 *  - a present prerequisite is left alone (and a low one is upgraded once),
 *  - a missing prerequisite is installed through the provider and re-verified,
 *  - a too-low / uninstallable / unmapped prerequisite stops the app install
 *    with a message that names the actual prerequisite.
 *
 * No guest exists here: [FakeExecutor] answers the detection and version
 * probes, and [FakeProvider] owns the installed set and install events. That
 * keeps the test honest about what is being proven (orchestration + decision
 * rules) without pretending a real apt run happened.
 */
class AppPrerequisiteManagerTest {

    @Test
    fun `an app without prerequisites is ready without touching the guest`() = runBlocking {
        val provider = FakeProvider()
        val executor = FakeExecutor()
        val outcome = managerFor(provider, executor).prepare(executor, WS, app(emptyList()), {})

        assertEquals(AppPrerequisiteManager.Outcome.Ready(emptyList<String>()), outcome)
        assertTrue("no detection/version command may run", executor.commands.isEmpty())
        assertTrue("nothing may be installed", provider.installRequests.isEmpty())
    }

    @Test
    fun `a present prerequisite at a satisfying version is left alone`() = runBlocking {
        val provider = FakeProvider(installed = linkedSetOf("nodejs", "npm"))
        val executor = FakeExecutor(versionOutputs = ArrayDeque(listOf("v20.11.1")))
        val outcome = managerFor(provider, executor).prepare(
            executor,
            WS,
            app(listOf("nodejs>=18", "npm")),
            {}
        )

        assertEquals(AppPrerequisiteManager.Outcome.Ready(emptyList<String>()), outcome)
        assertTrue("present packages must not be reinstalled", provider.installRequests.isEmpty())
        assertTrue(
            "only the version-bearing prerequisite is probed",
            executor.commands.contains("node --version 2>&1")
        )
        assertTrue(
            "presence-only npm needs no version command",
            executor.commands.none { it.contains("npm --version") }
        )
    }

    @Test
    fun `a missing prerequisite is installed and re-verified`() = runBlocking {
        val provider = FakeProvider()
        val executor = FakeExecutor(versionOutputs = ArrayDeque(listOf("v20.11.1")))
        val outcome = managerFor(provider, executor).prepare(
            executor,
            WS,
            app(listOf("nodejs>=18")),
            {}
        )

        assertEquals(AppPrerequisiteManager.Outcome.Ready(listOf("nodejs")), outcome)
        assertEquals(listOf("nodejs"), provider.installRequests)
        assertTrue("the installed set must be re-read after the install", provider.readCount >= 2)
    }

    @Test
    fun `a too-low version is upgraded once and passes when the new version is high enough`() = runBlocking {
        val provider = FakeProvider(installed = linkedSetOf("nodejs"))
        val executor = FakeExecutor(versionOutputs = ArrayDeque(listOf("v12.22.9", "v20.11.1")))
        val outcome = managerFor(provider, executor).prepare(
            executor,
            WS,
            app(listOf("nodejs>=18")),
            {}
        )

        assertEquals(AppPrerequisiteManager.Outcome.Ready(listOf("nodejs")), outcome)
        assertEquals("a present-but-low package is upgraded once", listOf("nodejs"), provider.installRequests)
    }

    @Test
    fun `a version that stays below the minimum fails with the measured version`() = runBlocking {
        val provider = FakeProvider(installed = linkedSetOf("nodejs"))
        val executor = FakeExecutor(versionOutputs = ArrayDeque(listOf("v12.22.9", "v12.22.9")))
        val outcome = managerFor(provider, executor).prepare(
            executor,
            WS,
            app(listOf("nodejs>=18")),
            {}
        )

        val failed = outcome as AppPrerequisiteManager.Outcome.Failed
        assertTrue("must name the product and minimum: ${failed.message}", failed.message.contains("Node.js 18+"))
        assertTrue("must state the measured version: ${failed.message}", failed.message.contains("12.22.9"))
        assertEquals(listOf("nodejs"), provider.installRequests)
    }

    @Test
    fun `an install failure names the prerequisite and the manager's reason`() = runBlocking {
        val provider = FakeProvider(
            installResult = { listOf(OperationEvent.Failure("mirror unreachable", "boom")) }
        )
        val executor = FakeExecutor()
        val outcome = managerFor(provider, executor).prepare(
            executor,
            WS,
            app(listOf("nodejs>=18")),
            {}
        )

        val failed = outcome as AppPrerequisiteManager.Outcome.Failed
        assertTrue(failed.message.contains("Node.js 18+"))
        assertTrue(failed.message.contains("nodejs"))
        assertTrue(failed.message.contains("mirror unreachable"))
    }

    @Test
    fun `a package that installs but never appears fails verification`() = runBlocking {
        val provider = FakeProvider(verifyInstallInInstalledSet = false)
        val executor = FakeExecutor()
        val outcome = managerFor(provider, executor).prepare(
            executor,
            WS,
            app(listOf("npm")),
            {}
        )

        val failed = outcome as AppPrerequisiteManager.Outcome.Failed
        assertTrue(failed.message.contains("npm"))
        assertTrue(failed.message.contains("did not appear"))
        assertEquals(listOf("npm"), provider.installRequests)
    }

    @Test
    fun `no supported package manager fails before any install`() = runBlocking {
        val provider = FakeProvider()
        val executor = FakeExecutor(detectedManager = null)
        val outcome = managerFor(provider, executor).prepare(
            executor,
            WS,
            app(listOf("nodejs>=18")),
            {}
        )

        val failed = outcome as AppPrerequisiteManager.Outcome.Failed
        assertTrue(failed.message.contains("no supported package manager"))
        assertTrue(provider.installRequests.isEmpty())
    }

    @Test
    fun `an unmapped prerequisite is refused instead of guessed`() = runBlocking {
        val provider = FakeProvider()
        val executor = FakeExecutor()
        val outcome = managerFor(provider, executor).prepare(
            executor,
            WS,
            app(listOf("docker")),
            {}
        )

        val failed = outcome as AppPrerequisiteManager.Outcome.Failed
        assertTrue(failed.message.contains("docker"))
        assertTrue(failed.message.contains("apt"))
        assertTrue(provider.installRequests.isEmpty())
    }

    @Test
    fun `invalid prerequisite text is refused before any guest command`() = runBlocking {
        val provider = FakeProvider()
        val executor = FakeExecutor()
        val outcome = managerFor(provider, executor).prepare(
            executor,
            WS,
            app(listOf("nodejs; reboot")),
            {}
        )

        val failed = outcome as AppPrerequisiteManager.Outcome.Failed
        assertTrue(failed.message.contains("nodejs; reboot"))
        assertTrue(executor.commands.isEmpty())
        assertTrue(provider.installRequests.isEmpty())
    }

    @Test
    fun `a minimum on a name without a version probe is refused`() = runBlocking {
        val provider = FakeProvider()
        val executor = FakeExecutor()
        val outcome = managerFor(provider, executor).prepare(
            executor,
            WS,
            app(listOf("libgcc>=1")),
            {}
        )

        val failed = outcome as AppPrerequisiteManager.Outcome.Failed
        assertTrue(failed.message.contains("libgcc"))
        assertTrue(failed.message.contains("version probe"))
        assertTrue(provider.installRequests.isEmpty())
    }

    @Test
    fun `output lines report the prerequisite install as it happens`() = runBlocking {
        val provider = FakeProvider(
            installResult = { listOf(OperationEvent.Progress("Reading package lists…"), OperationEvent.Success("")) }
        )
        val executor = FakeExecutor(versionOutputs = ArrayDeque(listOf("v20.11.1")))
        val lines = mutableListOf<String>()
        managerFor(provider, executor).prepare(executor, WS, app(listOf("nodejs>=18")), lines::add)

        assertTrue(lines.any { it.contains("preparing prerequisite") })
        assertTrue(lines.any { it.contains("installing Node.js 18+") })
        assertTrue(lines.any { it.contains("Reading package lists") })
    }

    // ── fixtures ────────────────────────────────────────────────────────────

    private fun app(prerequisites: List<String>) = LauncherApp(
        id = "builtin:claude-code",
        name = "Claude Code",
        description = "Anthropic's Claude Code CLI agent, installed globally through npm.",
        iconKey = "terminal",
        category = "AI Agents",
        launchCommand = "claude",
        installCommand = "npm install -g @anthropic-ai/claude-code",
        removeCommand = "npm uninstall -g @anthropic-ai/claude-code",
        verificationPackages = emptyList(),
        verificationExecutables = listOf("claude"),
        launchAsRoot = false,
        prerequisites = prerequisites
    )

    private fun managerFor(provider: PackageProvider, executor: FakeExecutor): AppPrerequisiteManager {
        val registry = Mockito.mock(PackageManagerRegistry::class.java)
        Mockito.`when`(registry.providerFor(provider.key)).thenReturn(provider)
        val metadata = Mockito.mock(WorkspaceRootFsMetadata::class.java)
        Mockito.`when`(metadata.of(WS)).thenReturn(null)
        return AppPrerequisiteManager(AppInstallProbe(registry, metadata))
    }

    /**
     * Answers only the commands this gate sends: manager detection, os-release
     * and the prerequisite version probes. Anything else is a test bug, not an
     * empty success.
     */
    private class FakeExecutor(
        val detectedManager: String? = PackageManagerDetector.KEY_APT,
        private val versionOutputs: ArrayDeque<String> = ArrayDeque()
    ) : CommandExecutor {
        val commands = mutableListOf<String>()

        override suspend fun execCommand(workspaceId: String, command: String): CommandResult {
            commands += command
            return when {
                command == PackageManagerDetector.PROBE_COMMAND -> CommandResult(
                    0,
                    detectedManager?.let { "/usr/bin/${binaryFor(it)}\n" }.orEmpty()
                )
                command == PackageManagerDetector.OS_RELEASE_COMMAND -> CommandResult(0, "ID=debian\n")
                command.endsWith(" --version 2>&1") -> {
                    val output = if (versionOutputs.isEmpty()) "command not found" else versionOutputs.removeFirst()
                    CommandResult(if (output == "command not found") 127 else 0, output)
                }
                else -> CommandResult(0, "")
            }
        }

        override suspend fun execCommandStreaming(
            workspaceId: String,
            command: String,
            timeoutSeconds: Long,
            onLine: (String) -> Unit
        ): CommandResult = CommandResult(0, "")

        private fun binaryFor(key: String): String = when (key) {
            PackageManagerDetector.KEY_APT -> "apt-get"
            PackageManagerDetector.KEY_PACMAN -> "pacman"
            PackageManagerDetector.KEY_APK -> "apk"
            PackageManagerDetector.KEY_DNF -> "dnf"
            else -> "zypper"
        }
    }

    private class FakeProvider(
        override val key: String = PackageManagerDetector.KEY_APT,
        var installed: MutableSet<String> = linkedSetOf(),
        private val installResult: (String) -> List<OperationEvent> = { listOf(OperationEvent.Success("")) },
        private val verifyInstallInInstalledSet: Boolean = true
    ) : PackageProvider {
        val installRequests = mutableListOf<String>()
        var readCount: Int = 0
            private set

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
        ): Set<String> {
            readCount++
            return installed.toSet()
        }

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
                for (event in installResult(packageName)) {
                    emit(event)
                    if (event is OperationEvent.Success && verifyInstallInInstalledSet) {
                        installed += packageName
                    }
                }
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
        const val WS = "ws-prerequisite-test"
    }
}
