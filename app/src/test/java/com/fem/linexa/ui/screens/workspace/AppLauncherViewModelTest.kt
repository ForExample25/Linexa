package com.fem.linexa.ui.screens.workspace

import com.fem.linexa.test.support.FakeSettingsRepository
import com.fem.linexa.test.support.FakeAppPendingMarkerStore
import com.fem.linexa.test.support.InMemoryWorkspaceRepository
import com.fem.linexa.test.support.buildWorkspaceMetadata
import com.fem.linexa.domain.launcher.AppLaunchProfile
import com.fem.linexa.domain.launcher.AppRunSettingsDraft
import com.fem.linexa.domain.launcher.LauncherApp
import com.fem.linexa.domain.runtime.CommandResult
import com.fem.linexa.domain.runtime.TerminalState
import com.fem.linexa.domain.terminal.TerminalWindowIdentityRegistry
import com.fem.linexa.service.commands.QuickCommandsCatalogLoader
import com.fem.linexa.service.commands.QuickCommandsResolver
import com.fem.linexa.service.installer.AppInstallCoordinator
import com.fem.linexa.service.installer.AppVersionVerifier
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
import com.fem.linexa.test.support.ControllableStubPtySession
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito

/**
 * App Launcher → terminal desktop integration.
 *
 * Every launch must allocate through the real runtime allocator, open its OWN
 * window, record the app's catalog identity, and write that app's launch
 * command into that window's pty — never into a sibling.: an app with
 * no launch command opens NO terminal at all and reports `NoLaunchAction`;
 * a startup failure is reported instead of leaving a half-open window.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AppLauncherViewModelTest {

    private lateinit var dispatcher: TestDispatcher
    private lateinit var fakeRuntime: RecordingContainerRuntime
    private lateinit var manager: WorkspaceTerminalManager
    private lateinit var binder: RuntimeBinder
    private lateinit var identities: TerminalWindowIdentityRegistry
    private lateinit var coordinator: AppInstallCoordinator
    private lateinit var workspaceRepository: InMemoryWorkspaceRepository
    private lateinit var featureHost: RecordingGuestFeatureHost
    private val pendingStore = FakeAppPendingMarkerStore()

    @Before
    fun setUp() {
        dispatcher = StandardTestDispatcher()
        Dispatchers.setMain(dispatcher)
        fakeRuntime = RecordingContainerRuntime()
        manager = WorkspaceTerminalManager(fakeRuntime, RuntimeTrace(), FakeSettingsRepository())
        // Part 15/16: creating a terminal requires a live workspace session.
        runBlocking { manager.beginWorkspaceSession("ws-1") }
        val fileManager = Mockito.mock(WorkspaceFileManager::class.java)
        Mockito.`when`(fileManager.getRootfsPath(anyString())).thenReturn(File("/tmp/rootfs"))
        featureHost = RecordingGuestFeatureHost()
        binder = RuntimeBinder(
            sessionManager = Mockito.mock(SessionManager::class.java),
            containerRuntime = fakeRuntime,
            fileManager = fileManager,
            workspaceTerminalManager = manager,
            guestFeatureHost = featureHost,
            events = MutableSharedFlow(),
            healthRegistry = WorkspaceHealthRegistry()
        )
        identities = TerminalWindowIdentityRegistry()
        coordinator = Mockito.mock(AppInstallCoordinator::class.java)
        Mockito.`when`(coordinator.jobs)
            .thenReturn(MutableStateFlow<Map<String, AppInstallCoordinator.JobState>>(emptyMap()))
        workspaceRepository = InMemoryWorkspaceRepository()
        workspaceRepository.add(buildWorkspaceMetadata("ws-1"))
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun viewModel(): AppLauncherViewModel = AppLauncherViewModel(
        quickCommandsResolver = QuickCommandsResolver(QuickCommandsCatalogLoader { null }),
        coordinator = coordinator,
        windowIdentities = identities,
        pendingMarkers = pendingStore,
        workspaceRepository = workspaceRepository,
        versionVerifier = AppVersionVerifier()
    )

    private fun app(
        id: String = "builtin:python",
        name: String = "Python 3",
        launchCommand: String? = "python3",
        iconKey: String? = "terminal",
        launchAsRoot: Boolean = false,
        verificationExecutables: List<String> = emptyList()
    ) = LauncherApp(
        id = id,
        name = name,
        description = null,
        iconKey = iconKey,
        category = null,
        launchCommand = launchCommand,
        installCommand = "apt-get install -y python3",
        removeCommand = null,
        verificationPackages = emptyList(),
        verificationExecutables = verificationExecutables,
        launchAsRoot = launchAsRoot
    )

    @Test
    fun anAppLaunchOpensItsOwnWindowAndWritesItsOwnCommand() = runBlocking {
        val vm = viewModel()
        vm.attach("ws-1", binder)

        vm.launch(app())
        dispatcher.scheduler.advanceUntilIdle()

        val state = vm.launchStates.value.getValue("builtin:python")
        assertTrue("expected Launched, got $state", state is AppLaunchState.Launched)
        assertEquals("T0", (state as AppLaunchState.Launched).terminalId)
        assertEquals("T0", vm.launchedTerminal.value)

        val pty = manager.getPtySession("ws-1", "T0") as ControllableStubPtySession
        assertEquals(listOf("python3\n"), pty.writes)

        val identity = identities.get("ws-1", "T0")!!
        assertEquals("Python 3", identity.title)
        assertEquals("builtin:python", identity.appId)
        assertEquals("python3", identity.command)
        assertEquals(1, fakeRuntime.openTerminalCalls)
    }

    @Test
    fun aRapidDoubleTapOnTheSameAppOpensOnlyOneWindow() = runBlocking {
        val vm = viewModel()
        vm.attach("ws-1", binder)

        vm.launch(app())
        vm.launch(app())
        vm.launch(app())
        dispatcher.scheduler.advanceUntilIdle()

        assertEquals(1, fakeRuntime.openTerminalCalls)
        assertEquals(1, manager.terminalSessions.value["ws-1"]?.size)
        val pty = manager.getPtySession("ws-1", "T0") as ControllableStubPtySession
        assertEquals("exactly one command write", listOf("python3\n"), pty.writes)
    }

    @Test
    fun differentAppsOpenIndependentWindowsWithIsolatedCommands() = runBlocking {
        val vm = viewModel()
        vm.attach("ws-1", binder)

        vm.launch(app(id = "builtin:python", name = "Python", launchCommand = "python3"))
        vm.launch(app(id = "builtin:node", name = "Node.js", launchCommand = "node"))
        dispatcher.scheduler.advanceUntilIdle()

        assertEquals(2, fakeRuntime.openTerminalCalls)
        assertEquals(listOf("T0", "T1"), manager.terminalSessions.value["ws-1"]?.keys?.sorted())

        val python = manager.getPtySession("ws-1", "T0") as ControllableStubPtySession
        val node = manager.getPtySession("ws-1", "T1") as ControllableStubPtySession
        assertEquals(listOf("python3\n"), python.writes)
        assertEquals(listOf("node\n"), node.writes)
        assertEquals("Python", identities.get("ws-1", "T0")?.title)
        assertEquals("Node.js", identities.get("ws-1", "T1")?.title)
    }

    @Test
    fun anAppWithoutALaunchCommandNeverOpensATerminal() = runBlocking {
        val vm = viewModel()
        vm.attach("ws-1", binder)

        vm.launch(app(launchCommand = null))
        dispatcher.scheduler.advanceUntilIdle()

        assertEquals("no pty may be allocated", 0, fakeRuntime.openTerminalCalls)
        assertNull("no terminal may exist", manager.getPtySession("ws-1", "T0"))
        assertEquals(
            AppLaunchState.NoLaunchAction,
            vm.launchStates.value["builtin:python"]
        )
        assertNull("nothing to focus", vm.launchedTerminal.value)
        assertTrue(
            "no app identity may outlive a refused launch",
            identities.snapshot("ws-1").isEmpty()
        )
    }

    @Test
    fun anIsolatedLaunchCreatesTheProjectFolderAndStartsThere() = runBlocking {
        val vm = viewModel()
        vm.attach("ws-1", binder)
        val command = "mkdir -p \"\$HOME/projects/claude-code\" && " +
            "cd \"\$HOME/projects/claude-code\" && claude"

        vm.launch(
            app(id = "builtin:claude-code", name = "Claude Code", launchCommand = "claude"),
            isolatedWorkingDirectory = true
        )
        dispatcher.scheduler.advanceUntilIdle()

        val pty = manager.getPtySession("ws-1", "T0") as ControllableStubPtySession
        assertEquals(listOf("$command\n"), pty.writes)
        assertEquals(command, identities.get("ws-1", "T0")?.command)
        assertTrue(
            vm.launchStates.value.getValue("builtin:claude-code") is AppLaunchState.Launched
        )
    }

    @Test
    fun anIsolatedLaunchWithoutALaunchCommandStillOpensNothing() = runBlocking {
        val vm = viewModel()
        vm.attach("ws-1", binder)

        vm.launch(app(launchCommand = null), isolatedWorkingDirectory = true)
        dispatcher.scheduler.advanceUntilIdle()

        assertEquals(0, fakeRuntime.openTerminalCalls)
        assertEquals(
            AppLaunchState.NoLaunchAction,
            vm.launchStates.value["builtin:python"]
        )
    }

    @Test
    fun aLaunchProfileAddsCwdEnvAndArgsToTheCatalogCommand() = runBlocking {
        val vm = viewModel()
        vm.attach("ws-1", binder)
        workspaceRepository.updateAttributes(
            "ws-1",
            mapOf(
                "app.builtin:python.launch.cwd" to "~/work",
                "app.builtin:python.launch.args" to "[\"--flag\",\"a b\"]",
                "app.builtin:python.env.TOKEN" to "s3cret"
            )
        )
        val command = "cd \"\$HOME/work\" && export TOKEN='s3cret' && " +
            "python3 '--flag' 'a b'"

        vm.launch(app())
        dispatcher.scheduler.advanceUntilIdle()

        val pty = manager.getPtySession("ws-1", "T0") as ControllableStubPtySession
        assertEquals(listOf("$command\n"), pty.writes)
        assertEquals(command, identities.get("ws-1", "T0")?.command)
        assertEquals(1, fakeRuntime.openTerminalCalls)
    }

    @Test
    fun anExplicitKeepSessionAliveChoiceIsPersistedAndForwarded() = runBlocking {
        val vm = viewModel()
        vm.attach("ws-1", binder)
        val appId = "builtin:claude-code"
        val key = AppLaunchProfile.launchAttributeKey(appId, "keepSessionAlive")

        vm.launch(
            app(id = appId, name = "Claude Code", launchCommand = "claude"),
            keepSessionAlive = true
        )
        dispatcher.scheduler.advanceUntilIdle()

        assertEquals(listOf(true), fakeRuntime.persistenceRequests)
        assertEquals("true", workspaceRepository.getById("ws-1")?.attributes?.get(key))
    }

    @Test
    fun aStoredKeepSessionAliveAppliesWhenTheSheetDoesNotOverrideIt() = runBlocking {
        val appId = "builtin:claude-code"
        workspaceRepository.updateAttributes(
            "ws-1",
            mapOf(AppLaunchProfile.launchAttributeKey(appId, "keepSessionAlive") to "true")
        )
        val vm = viewModel()
        vm.attach("ws-1", binder)

        vm.launch(app(id = appId, name = "Claude Code", launchCommand = "claude"))
        dispatcher.scheduler.advanceUntilIdle()

        assertEquals(
            "null is 'no explicit choice'; the stored profile still applies",
            listOf(true),
            fakeRuntime.persistenceRequests
        )
    }

    @Test
    fun turningKeepSessionAliveOffRemovesTheStoredKeyAndForwardsFalse() = runBlocking {
        val appId = "builtin:claude-code"
        val key = AppLaunchProfile.launchAttributeKey(appId, "keepSessionAlive")
        workspaceRepository.updateAttributes("ws-1", mapOf(key to "true"))
        val vm = viewModel()
        vm.attach("ws-1", binder)

        vm.launch(
            app(id = appId, name = "Claude Code", launchCommand = "claude"),
            keepSessionAlive = false
        )
        dispatcher.scheduler.advanceUntilIdle()

        assertEquals(listOf(false), fakeRuntime.persistenceRequests)
        assertFalse(
            "turning the experimental option off must remove the stored key, not just ignore it",
            workspaceRepository.getById("ws-1")!!.attributes.containsKey(key)
        )
    }

    @Test
    fun anInvalidProfileRefusesTheLaunchWithoutOpeningATerminal() = runBlocking {
        val vm = viewModel()
        vm.attach("ws-1", binder)
        workspaceRepository.updateAttributes(
            "ws-1",
            mapOf("app.builtin:python.launch.cwd" to "../../etc")
        )

        vm.launch(app())
        dispatcher.scheduler.advanceUntilIdle()

        assertEquals("no pty may be allocated", 0, fakeRuntime.openTerminalCalls)
        assertTrue(
            vm.launchStates.value.getValue("builtin:python") is AppLaunchState.Failed
        )
    }

    @Test
    fun aProfileCanRequestRoot() = runBlocking {
        val vm = viewModel()
        vm.attach("ws-1", binder)
        workspaceRepository.updateAttributes(
            "ws-1",
            mapOf("app.builtin:python.launch.asRoot" to "true")
        )

        vm.launch(app())
        dispatcher.scheduler.advanceUntilIdle()

        assertEquals(listOf(true), fakeRuntime.asRootOpens)
        assertTrue(
            vm.launchStates.value.getValue("builtin:python") is AppLaunchState.Launched
        )
    }

    @Test
    fun protectedEnvironmentNamesNeverReachTheGuestCommand() = runBlocking {
        val vm = viewModel()
        vm.attach("ws-1", binder)
        workspaceRepository.updateAttributes(
            "ws-1",
            mapOf(
                "app.builtin:python.env.PATH" to "/evil",
                "app.builtin:python.env.HOME" to "/evil",
                "app.builtin:python.env.SAFE" to "ok"
            )
        )

        vm.launch(app())
        dispatcher.scheduler.advanceUntilIdle()

        val pty = manager.getPtySession("ws-1", "T0") as ControllableStubPtySession
        assertEquals(listOf("export SAFE='ok' && python3\n"), pty.writes)
    }

    @Test
    fun aBlankLaunchCommandIsTreatedAsNoLaunchCommand() = runBlocking {
        val vm = viewModel()
        vm.attach("ws-1", binder)

        vm.launch(app(launchCommand = "   "))
        dispatcher.scheduler.advanceUntilIdle()

        assertEquals(0, fakeRuntime.openTerminalCalls)
        assertEquals(
            AppLaunchState.NoLaunchAction,
            vm.launchStates.value["builtin:python"]
        )
    }

    @Test
    fun launchAsRootOpensARootTerminal() = runBlocking {
        val vm = viewModel()
        vm.attach("ws-1", binder)

        vm.launch(app(launchAsRoot = true))
        dispatcher.scheduler.advanceUntilIdle()

        assertEquals(listOf(true), fakeRuntime.asRootOpens)
        assertTrue(vm.launchStates.value.getValue("builtin:python") is AppLaunchState.Launched)
    }

    @Test
    fun theExplicitRootShellActionOpensARootTerminalWithItsOwnIdentity() = runBlocking {
        val vm = viewModel()
        vm.attach("ws-1", binder)

        vm.launchRootShell(title = "Root shell")
        dispatcher.scheduler.advanceUntilIdle()

        val state = vm.rootShellState.value
        assertTrue("expected Launched, got $state", state is AppLaunchState.Launched)
        assertEquals("T0", (state as AppLaunchState.Launched).terminalId)
        assertEquals("T0", vm.launchedTerminal.value)
        // Root emulation is the runtime's `-0` launch, never a fake uid change.
        assertEquals(listOf(true), fakeRuntime.asRootOpens)

        val identity = identities.get("ws-1", "T0")!!
        assertEquals("Root shell", identity.title)
        assertEquals(AppLauncherViewModel.ROOT_SHELL_APP_ID, identity.appId)
    }

    @Test
    fun theExplicitNormalUserShellActionUsesTheOptionalNormalUserPath() = runBlocking {
        val vm = viewModel()
        vm.attach("ws-1", binder)

        vm.launchNormalUserShell(title = "Normal user shell (linexa)")
        dispatcher.scheduler.advanceUntilIdle()

        val state = vm.normalShellState.value
        assertTrue("expected Launched, got $state", state is AppLaunchState.Launched)
        assertEquals("T0", (state as AppLaunchState.Launched).terminalId)
        assertEquals(1, fakeRuntime.normalUserOpens)
        assertEquals(emptyList<Boolean>(), fakeRuntime.asRootOpens)

        val identity = identities.get("ws-1", "T0")!!
        assertEquals("Normal user shell (linexa)", identity.title)
        assertEquals(AppLauncherViewModel.NORMAL_USER_SHELL_APP_ID, identity.appId)
    }

    @Test
    fun multipleRootShellLaunchesOpenIndependentWindows() = runBlocking {
        val vm = viewModel()
        vm.attach("ws-1", binder)

        vm.launchRootShell(title = "Root shell")
        dispatcher.scheduler.advanceUntilIdle()
        val first = vm.launchedTerminal.value
        assertEquals("T0", first)
        vm.consumeLaunchedTerminal()

        vm.launchRootShell(title = "Root shell")
        dispatcher.scheduler.advanceUntilIdle()

        val second = vm.launchedTerminal.value
        assertEquals("T1", second)
        assertEquals(listOf(true, true), fakeRuntime.asRootOpens)
        assertTrue(manager.getPtySession("ws-1", "T0")!!.isAlive)
        assertTrue(manager.getPtySession("ws-1", "T1")!!.isAlive)
        assertEquals("Root shell", identities.get("ws-1", "T0")?.title)
        assertEquals("Root shell", identities.get("ws-1", "T1")?.title)
        assertEquals(2, fakeRuntime.openTerminalCalls)
    }

    @Test
    fun aFailedStartupIsReportedAndLeavesNoWindowIdentity() = runBlocking {
        fakeRuntime.failNextOpen = true
        val vm = viewModel()
        vm.attach("ws-1", binder)

        vm.launch(app())
        dispatcher.scheduler.advanceUntilIdle()

        val state = vm.launchStates.value.getValue("builtin:python")
        assertTrue("expected Failed, got $state", state is AppLaunchState.Failed)
        assertNull("nothing to focus when no session opened", vm.launchedTerminal.value)
        assertTrue(
            "no app identity may outlive a failed open",
            identities.snapshot("ws-1").isEmpty()
        )
        assertNull(manager.getPtySession("ws-1", "T0"))
    }

    @Test
    fun launchingWithoutABinderIsIgnored() = runBlocking {
        val vm = viewModel()

        vm.launch(app())
        dispatcher.scheduler.advanceUntilIdle()

        assertEquals(0, fakeRuntime.openTerminalCalls)
        assertTrue(vm.launchStates.value.isEmpty())
    }

    @Test
    fun aLaunchedAppIsRunningUntilItsTerminalCloses() = runBlocking {
        val vm = viewModel()
        vm.attach("ws-1", binder)

        vm.launch(app())
        dispatcher.scheduler.advanceUntilIdle()

        assertEquals(mapOf("builtin:python" to "T0"), vm.state.value.running)
        assertEquals(
            AppState.Running("T0"),
            AppStates.map(
                installed = AppInstallTracker.InstalledState.INSTALLED,
                runningTerminal = vm.state.value.running["builtin:python"]?.let(::RunningTerminal)
            )
        )

        binder.closeTerminal("ws-1", "T0")
        dispatcher.scheduler.advanceUntilIdle()

        assertTrue("a closed terminal must not stay running", vm.state.value.running.isEmpty())
        assertEquals(
            "with no live terminal the measured state wins again",
            AppState.Installed,
            AppStates.map(
                installed = AppInstallTracker.InstalledState.INSTALLED,
                runningTerminal = vm.state.value.running["builtin:python"]?.let(::RunningTerminal)
            )
        )
    }

    @Test
    fun multipleSessionsOfOneAppChooseTheSmallestRunningTerminal() = runBlocking {
        val vm = viewModel()
        vm.attach("ws-1", binder)

        vm.launch(app())
        dispatcher.scheduler.advanceUntilIdle()
        vm.launch(app())
        dispatcher.scheduler.advanceUntilIdle()

        assertEquals(listOf("T0", "T1"), manager.terminalStates.value["ws-1"]?.keys?.sorted())
        assertEquals(mapOf("builtin:python" to "T0"), vm.state.value.running)

        binder.closeTerminal("ws-1", "T0")
        dispatcher.scheduler.advanceUntilIdle()

        assertEquals(mapOf("builtin:python" to "T1"), vm.state.value.running)
    }

    @Test
    fun closingTheWorkspaceClearsEveryRunningApp() = runBlocking {
        val vm = viewModel()
        vm.attach("ws-1", binder)

        vm.launch(app(id = "builtin:python", name = "Python", launchCommand = "python3"))
        vm.launch(app(id = "builtin:node", name = "Node.js", launchCommand = "node"))
        dispatcher.scheduler.advanceUntilIdle()
        assertEquals(
            setOf("builtin:python", "builtin:node"),
            vm.state.value.running.keys
        )

        manager.closeWorkspace("ws-1")
        dispatcher.scheduler.advanceUntilIdle()

        assertTrue("workspace teardown must not leave a false Running", vm.state.value.running.isEmpty())
        assertEquals(
            AppState.Installed,
            AppStates.map(
                installed = AppInstallTracker.InstalledState.INSTALLED,
                runningTerminal = vm.state.value.running["builtin:python"]?.let(::RunningTerminal)
            )
        )
    }

    @Test
    fun detachingClearsRunningState() = runBlocking {
        val vm = viewModel()
        vm.attach("ws-1", binder)
        vm.launch(app())
        dispatcher.scheduler.advanceUntilIdle()
        assertEquals(mapOf("builtin:python" to "T0"), vm.state.value.running)

        vm.detach()

        assertTrue(vm.state.value.running.isEmpty())
    }

    /**
     * Records every open and hands out controllable ptys; can fail the next
     * open or fail every open to simulate a workspace that cannot start a pty.
     */
    @Test
    fun hasLiveSessionFollowsThePtyNotTheRememberedLaunchState() = runBlocking {
        val vm = viewModel()
        vm.attach("ws-1", binder)

        vm.launch(app())
        dispatcher.scheduler.advanceUntilIdle()
        assertTrue(vm.hasLiveSession("builtin:python"))
        assertFalse(vm.hasLiveSession("builtin:node"))

        // Closing the pty must clear the warning source even though the
        // one-shot launch state still records that this app was launched.
        binder.closeTerminal("ws-1", "T0")
        dispatcher.scheduler.advanceUntilIdle()
        assertFalse(vm.hasLiveSession("builtin:python"))
    }

    @Test
    fun cancellingAJobDelegatesToTheCoordinatorForTheAttachedWorkspace() {
        val vm = viewModel()
        vm.attach("ws-1", binder)
        val target = app()

        vm.cancelJob(target)

        // the ViewModel is a command hop. The UI has already decided
        // from AppStatePolicy; the coordinator independently re-checks that the
        // job is active and has produced no output before it cancels.
        Mockito.verify(coordinator).cancelIfSafe("ws-1", target.id)
    }

    @Test
    fun cancellingWithoutAWorkspaceNeverTouchesTheCoordinator() {
        val vm = viewModel()

        vm.cancelJob(app())

        Mockito.verify(coordinator, Mockito.never()).cancelIfSafe(anyString(), anyString())
    }

    // run settings ────────────────────────────────────────────────

    @Test
    fun saveRunSettingsPersistsEveryNonSecretField() = runBlocking {
        val vm = viewModel()
        vm.attach("ws-1", binder)

        val outcome = vm.saveRunSettings(
            app(),
            AppRunSettingsDraft(
                cwd = "~/projects/python",
                argsText = "--flag\nhello world",
                asRoot = true,
                envWrites = mapOf("API_TOKEN" to "s3cr3t")
            )
        )

        assertEquals(RunSettingsOutcome.SAVED, outcome)
        val attrs = workspaceRepository.getById("ws-1")!!.attributes
        assertEquals("~/projects/python", attrs["app.builtin:python.launch.cwd"])
        assertEquals("true", attrs["app.builtin:python.launch.asRoot"])
        assertEquals("terminal", attrs["app.builtin:python.launch.mode"])
        assertEquals(
            listOf("--flag", "hello world"),
            AppLaunchProfile.fromAttributes(attrs, "builtin:python").args
        )
        assertEquals("s3cr3t", attrs["app.builtin:python.env.API_TOKEN"])
    }

    @Test
    fun readRunSettingsExposesNamesButNeverValues() = runBlocking {
        workspaceRepository.add(
            buildWorkspaceMetadata(
                "ws-1",
                attributes = mapOf(
                    "app.builtin:python.env.API_TOKEN" to "s3cr3t",
                    "app.builtin:python.env.OLD" to "",
                    "app.builtin:python.env.OLD.unreadable" to "true"
                )
            )
        )
        val vm = viewModel()
        vm.attach("ws-1", binder)

        val snapshot = vm.readRunSettings(app())

        assertEquals(listOf("API_TOKEN", "OLD"), snapshot.envNames)
        assertEquals(setOf("OLD"), snapshot.unreadableEnvNames)
        assertFalse(snapshot.toString().contains("s3cr3t"))
    }

    @Test
    fun aRunSettingsSavePreservesUnreadableEnvCiphertext() = runBlocking {
        workspaceRepository.add(
            buildWorkspaceMetadata(
                "ws-1",
                attributes = mapOf(
                    "app.builtin:python.env.OLD" to "",
                    "app.builtin:python.env.OLD.unreadable" to "true",
                    "app.builtin:python.env.KEEP" to "value"
                )
            )
        )
        val vm = viewModel()
        vm.attach("ws-1", binder)

        assertEquals(
            RunSettingsOutcome.SAVED,
            vm.saveRunSettings(app(), AppRunSettingsDraft(cwd = "~/work"))
        )

        val attrs = workspaceRepository.getById("ws-1")!!.attributes
        assertEquals("", attrs["app.builtin:python.env.OLD"])
        assertEquals("true", attrs["app.builtin:python.env.OLD.unreadable"])
        assertEquals("value", attrs["app.builtin:python.env.KEEP"])
        assertEquals("~/work", attrs["app.builtin:python.launch.cwd"])
    }

    @Test
    fun runSettingsRejectAEscapingCwdAndAProtectedEnvName() = runBlocking {
        val vm = viewModel()
        vm.attach("ws-1", binder)

        assertEquals(
            RunSettingsOutcome.INVALID,
            vm.saveRunSettings(app(), AppRunSettingsDraft(cwd = "../../etc"))
        )
        assertEquals(
            RunSettingsOutcome.INVALID,
            vm.saveRunSettings(
                app(),
                AppRunSettingsDraft(envWrites = mapOf("PATH" to "/evil"))
            )
        )

        assertTrue(workspaceRepository.getById("ws-1")!!.attributes.isEmpty())
    }

    @Test
    fun resetRunSettingsRemovesOnlyThisAppsProfile() = runBlocking {
        workspaceRepository.add(
            buildWorkspaceMetadata(
                "ws-1",
                attributes = mapOf(
                    "app.builtin:python.launch.cwd" to "~/work",
                    "app.builtin:python.launch.keepSessionAlive" to "true",
                    "app.builtin:python.env.API_TOKEN" to "s3cr3t",
                    "app.other.launch.cwd" to "/kept"
                )
            )
        )
        val vm = viewModel()
        vm.attach("ws-1", binder)

        assertEquals(RunSettingsOutcome.SAVED, vm.resetRunSettings(app()))

        val attrs = workspaceRepository.getById("ws-1")!!.attributes
        assertTrue(attrs.keys.none { it.startsWith("app.builtin:python.launch.") })
        assertTrue(attrs.keys.none { it.startsWith("app.builtin:python.env.") })
        assertEquals("/kept", attrs["app.other.launch.cwd"])
    }

    @Test
    fun aSavedRunProfileIsAppliedByTheNextLaunch() = runBlocking {
        val vm = viewModel()
        vm.attach("ws-1", binder)
        assertEquals(
            RunSettingsOutcome.SAVED,
            vm.saveRunSettings(
                app(),
                AppRunSettingsDraft(
                    cwd = "~/work",
                    argsText = "hello world",
                    envWrites = mapOf("API_TOKEN" to "a b")
                )
            )
        )

        vm.launch(app())
        dispatcher.scheduler.advanceUntilIdle()

        val state = vm.launchStates.value.getValue("builtin:python")
        assertTrue("expected Launched, got $state", state is AppLaunchState.Launched)
        val pty = manager.getPtySession(
            "ws-1",
            (state as AppLaunchState.Launched).terminalId
        ) as ControllableStubPtySession
        val write = pty.writes.single()
        assertTrue(write, write.contains("cd \"\$HOME/work\""))
        assertTrue(write, write.contains("export API_TOKEN='a b'"))
        assertTrue(write, write.contains("python3 'hello world'"))
    }

    @Test
    fun anUnrelatedTmuxToggleCannotDropAnUnreadableEnvValue() = runBlocking {
        workspaceRepository.add(
            buildWorkspaceMetadata(
                "ws-1",
                attributes = mapOf(
                    "app.builtin:python.env.OLD" to "",
                    "app.builtin:python.env.OLD.unreadable" to "true"
                )
            )
        )
        val vm = viewModel()
        vm.attach("ws-1", binder)

        vm.launch(app(), keepSessionAlive = true)
        dispatcher.scheduler.advanceUntilIdle()

        val attrs = workspaceRepository.getById("ws-1")!!.attributes
        assertEquals("true", attrs["app.builtin:python.launch.keepSessionAlive"])
        assertEquals("", attrs["app.builtin:python.env.OLD"])
        assertEquals("true", attrs["app.builtin:python.env.OLD.unreadable"])
    }

    // installed version ───────────────────────────────────────────

    @Test
    fun measureInstalledVersionReportsTheExecutablesOwnVersion() = runBlocking {
        featureHost.responses["command -v python3"] =
            CommandResult(0, "/usr/bin/python3\n", "")
        featureHost.responses["python3 --version"] =
            CommandResult(0, "Python 3.11.2\n", "")
        val vm = viewModel()
        vm.attach("ws-1", binder)

        val version = vm.measureInstalledVersion(
            app(verificationExecutables = listOf("python3"))
        )

        assertEquals("3.11.2", version)
        assertTrue(featureHost.execCalls.any { it.startsWith("command -v python3") })
        assertTrue(featureHost.execCalls.any { it.contains("python3 --version") })
    }

    @Test
    fun measureInstalledVersionIsNullWhenTheExecutableIsMissing() = runBlocking {
        featureHost.responses["command -v python3"] =
            CommandResult(1, "", "not found")
        val vm = viewModel()
        vm.attach("ws-1", binder)

        assertNull(
            vm.measureInstalledVersion(app(verificationExecutables = listOf("python3")))
        )
        // The version command must not run after presence failed: a missing
        // executable is the honest reason, not an empty version banner.
        assertTrue(featureHost.execCalls.none { it.contains("--version") })
    }

    @Test
    fun measureInstalledVersionIsNullWhenTheOutputHasNoVersion() = runBlocking {
        featureHost.responses["command -v python3"] =
            CommandResult(0, "/usr/bin/python3\n", "")
        featureHost.responses["python3 --version"] =
            CommandResult(0, "no digits here", "")
        val vm = viewModel()
        vm.attach("ws-1", binder)

        assertNull(
            vm.measureInstalledVersion(app(verificationExecutables = listOf("python3")))
        )
    }

    @Test
    fun measureInstalledVersionIsNullWithoutAnAttachedWorkspace() = runBlocking {
        assertNull(
            viewModel().measureInstalledVersion(
                app(verificationExecutables = listOf("python3"))
            )
        )
    }

    private class RecordingContainerRuntime : ContainerRuntime {
        var openTerminalCalls = 0
        var normalUserOpens = 0
        var failNextOpen = false
        var asRootOpens = mutableListOf<Boolean>()
        val persistenceRequests = mutableListOf<Boolean>()
        private val sessions = mutableMapOf<Pair<String, String>, PtySession>()

        override suspend fun openNormalUserTerminal(
            workspaceId: String,
            rootfsPath: String,
            terminalId: String,
            persistenceRequest: Boolean
        ): PtySession {
            normalUserOpens++
            persistenceRequests += persistenceRequest
            if (failNextOpen) {
                failNextOpen = false
                throw IllegalStateException("pty start failed")
            }
            openTerminalCalls++
            val pty = ControllableStubPtySession(
                id = "pty-$openTerminalCalls",
                workspaceId = workspaceId,
                pid = 1000 + openTerminalCalls
            )
            sessions[workspaceId to terminalId] = pty
            return pty
        }

        override suspend fun openTerminal(
            workspaceId: String,
            rootfsPath: String,
            terminalId: String,
            asRoot: Boolean,
            persistenceRequest: Boolean
        ): PtySession {
            persistenceRequests += persistenceRequest
            return openTerminal(workspaceId, rootfsPath, terminalId, asRoot)
        }

        override suspend fun openTerminal(
            workspaceId: String,
            rootfsPath: String,
            terminalId: String,
            asRoot: Boolean
        ): PtySession {
            if (failNextOpen) {
                failNextOpen = false
                throw IllegalStateException("pty start failed")
            }
            openTerminalCalls++
            asRootOpens += asRoot
            val pty = ControllableStubPtySession(
                id = "pty-$openTerminalCalls",
                workspaceId = workspaceId,
                pid = 1000 + openTerminalCalls
            )
            sessions[workspaceId to terminalId] = pty
            return pty
        }

        override fun getTerminal(workspaceId: String, terminalId: String): PtySession? =
            sessions[workspaceId to terminalId]

        override fun isTerminalAlive(workspaceId: String, terminalId: String): Boolean =
            sessions.containsKey(workspaceId to terminalId)

        override suspend fun closeTerminal(workspaceId: String, terminalId: String) {
            sessions.remove(workspaceId to terminalId)
        }

        override suspend fun closeWorkspaceSessions(workspaceId: String) {
            sessions.keys.removeAll { it.first == workspaceId }
        }

        override suspend fun exec(workspaceId: String, rootfsPath: String, command: String): CommandResult =
            CommandResult(exitCode = 0, output = "")

        override suspend fun execWithInput(
            workspaceId: String,
            rootfsPath: String,
            command: String,
            stdin: String
        ): CommandResult = exec(workspaceId, rootfsPath, command)

        override suspend fun execStreaming(
            workspaceId: String,
            rootfsPath: String,
            command: String,
            timeoutSeconds: Long,
            onLine: (String) -> Unit
        ): CommandResult = CommandResult(exitCode = 0, output = "")

        override suspend fun startDaemon(
            workspaceId: String,
            rootfsPath: String,
            name: String,
            command: String
        ): Boolean = false

        override suspend fun stopDaemon(workspaceId: String, name: String) = Unit

        override fun isDaemonAlive(workspaceId: String, name: String): Boolean = false

        override suspend fun stopAllDaemons(workspaceId: String) = Unit

        override suspend fun startupRecoverySweep(): RecoverySweepReport = RecoverySweepReport(0, 0, 0)
    }
}
