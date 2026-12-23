package com.fem.linexa.ui.screens.terminal

import androidx.lifecycle.viewModelScope
import com.fem.linexa.test.support.FakeSettingsRepository
import com.fem.linexa.service.runtime.WorkspaceHealthRegistry
import com.fem.linexa.domain.runtime.TerminalLimitReachedException
import com.fem.linexa.domain.runtime.TerminalLimits
import com.fem.linexa.domain.runtime.TerminalState
import com.fem.linexa.domain.runtime.WorkspaceNotRunningException
import com.fem.linexa.domain.terminal.TerminalWindowIdentity
import com.fem.linexa.domain.terminal.TerminalWindowIdentityRegistry
import com.fem.linexa.domain.terminal.TerminalWindowUiState
import com.fem.linexa.service.runtime.RuntimeBinder
import com.fem.linexa.service.runtime.RuntimeTrace
import com.fem.linexa.service.runtime.SessionManager
import com.fem.linexa.service.runtime.WorkspaceFileManager
import com.fem.linexa.service.runtime.WorkspaceTerminalManager
import com.fem.linexa.domain.runtime.CommandResult
import com.fem.linexa.service.runtime.container.ContainerRuntime
import com.fem.linexa.service.runtime.features.RecordingGuestFeatureHost
import com.fem.linexa.service.runtime.container.RecoverySweepReport
import com.fem.linexa.service.runtime.pty.PtySession
import com.fem.linexa.test.support.ControllableStubPtySession
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito

/**
 * [TerminalsViewModel] (the workspace terminal selector) tests,
 * against a real [RuntimeBinder] + [WorkspaceTerminalManager] over a
 * recording [ContainerRuntime] fake (controllable stub ptys). The terminal
 * selector's surface is the per-terminal state the manager already exposes,
 * so these tests focus on the ViewModel's own behavior:
 *  - one logical "New Terminal" action never opens more than one terminal,
 *  - the created terminal id is surfaced once and consumed,
 *  - items follow the manager's per-terminal states (ordering + Error),
 *  - closing one terminal leaves the rest.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TerminalsViewModelTest {

    private lateinit var dispatcher: TestDispatcher
    private lateinit var fakeRuntime: RecordingContainerRuntime
    private lateinit var settings: FakeSettingsRepository
    private lateinit var manager: WorkspaceTerminalManager
    private lateinit var binder: RuntimeBinder

    /**
     * Every ViewModel built by [newViewModel]. Its collectors/probes are
     * cancelled before [Dispatchers.resetMain], so no viewModelScope coroutine
     * outlives the test that created it and races the next setMain/resetMain.
     */
    private val createdViewModels = mutableListOf<TerminalsViewModel>()

    @Before
    fun setUp() {
        dispatcher = StandardTestDispatcher()
        Dispatchers.setMain(dispatcher)
        fakeRuntime = RecordingContainerRuntime()
        settings = FakeSettingsRepository()
        manager = WorkspaceTerminalManager(fakeRuntime, RuntimeTrace(), settings)
        // Part 15/16: a workspace session is begun explicitly (by the lifecycle
        // manager in production); creating a terminal requires it.
        runBlocking { manager.beginWorkspaceSession("ws-1") }
        val fileManager = Mockito.mock(WorkspaceFileManager::class.java)
        Mockito.`when`(fileManager.getRootfsPath(anyString())).thenReturn(File("/tmp/rootfs"))
        binder = RuntimeBinder(
            sessionManager = Mockito.mock(SessionManager::class.java),
            containerRuntime = fakeRuntime,
            fileManager = fileManager,
            workspaceTerminalManager = manager,
            // feature methods are delegated; unused by this test.
            guestFeatureHost = RecordingGuestFeatureHost(),
            events = MutableSharedFlow(),
            healthRegistry = WorkspaceHealthRegistry()
        )
    }

    @After
    fun tearDown() {
        createdViewModels.forEach { vm ->
            vm.viewModelScope.cancel()
            vm.detachBinder()
        }
        createdViewModels.clear()
        dispatcher.scheduler.advanceUntilIdle()
        Dispatchers.resetMain()
    }

    /**
     * Builds a ViewModel wired to the test dispatcher's IO seam, so foreground
     * probes and preview refreshes run on the controlled scheduler instead of
     * a real Dispatchers.IO worker that can outlive the test and resume on
     * Main while tearDown resets it.
     */
    private fun newViewModel(
        identities: TerminalWindowIdentityRegistry = TerminalWindowIdentityRegistry()
    ): TerminalsViewModel = TerminalsViewModel(identities).also {
        it.ioDispatcher = dispatcher
        createdViewModels += it
    }

    @Test
    fun duplicateCreateOpensOnlyOneTerminal() = runBlocking {
        val vm = newViewModel()
        vm.attachBinder("ws-1", binder)

        vm.createTerminal()
        vm.createTerminal()
        vm.createTerminal()
        dispatcher.scheduler.advanceUntilIdle()

        // One logical action → exactly one openTerminal call, one terminal.
        assertEquals(1, fakeRuntime.openTerminalCalls)
        assertEquals(listOf("T0"), vm.items.value.map { it.terminalId })
        assertEquals(TerminalState.Running, vm.items.value.single().state)
        // The created id is surfaced once.
        assertEquals("T0", vm.createdTerminal.value)

        vm.consumeCreatedTerminal()
        assertNull(vm.createdTerminal.value)
    }

    @Test
    fun openTerminalOrCreateReusesTheLiveWindowInsteadOfCreating() = runBlocking {
        val vm = newViewModel()
        vm.attachBinder("ws-1", binder)
        vm.createTerminal()
        dispatcher.scheduler.advanceUntilIdle()
        assertEquals(1, fakeRuntime.openTerminalCalls)

        // Task 1: the Terminal action restores the active window. It must not
        // go through Recent Sessions and must not open a second pty.
        assertTrue(vm.openTerminalOrCreate())
        dispatcher.scheduler.advanceUntilIdle()
        assertEquals(1, fakeRuntime.openTerminalCalls)
        assertEquals(listOf("T0"), vm.items.value.map { it.terminalId })
    }

    @Test
    fun openTerminalOrCreateCreatesOnlyWhenTheDesktopIsEmpty() = runBlocking {
        val vm = newViewModel()
        vm.attachBinder("ws-1", binder)
        assertEquals(0, fakeRuntime.openTerminalCalls)

        assertFalse(vm.openTerminalOrCreate())
        dispatcher.scheduler.advanceUntilIdle()
        assertEquals(1, fakeRuntime.openTerminalCalls)
        assertEquals(listOf("T0"), vm.items.value.map { it.terminalId })
    }

    @Test
    fun newTerminalAllocatesNextIdPreservingT0() = runBlocking {
        // Real flow: RuntimeService opens T0 first; a "New terminal" from the
        // bottom bar must allocate the next id (T1) and leave T0 untouched.
        val t0 = openDirect("ws-1", "T0")
        assertEquals(1, fakeRuntime.openTerminalCalls)

        val vm = newViewModel()
        vm.attachBinder("ws-1", binder)
        dispatcher.scheduler.advanceUntilIdle()
        assertEquals(listOf("T0"), vm.items.value.map { it.terminalId })

        vm.createTerminal()
        dispatcher.scheduler.advanceUntilIdle()

        // The created id is the next allocator id, never a re-open of the
        // default T0 (allocator — T0 is the live launch session).
        assertEquals("T1", vm.createdTerminal.value)
        assertEquals(listOf("T0", "T1"), vm.items.value.map { it.terminalId })
        assertEquals(2, fakeRuntime.openTerminalCalls)
        // T0's session is untouched by the new-terminal allocation.
        assertSame(t0, manager.getPtySession("ws-1", "T0"))
    }

    @Test
    fun itemsFollowManagerPerTerminalStates() = runBlocking {
        val t0 = openDirect("ws-1", "T0")
        val t1 = openDirect("ws-1", "T1")

        val vm = newViewModel()
        vm.attachBinder("ws-1", binder)
        dispatcher.scheduler.advanceUntilIdle()

        assertEquals(listOf("T0", "T1"), vm.items.value.map { it.terminalId })
        assertEquals(listOf(TerminalState.Running, TerminalState.Running), vm.items.value.map { it.state })

        // A terminal that exits unexpectedly shows its Error state in the list.
        t0.completeExit(1)
        awaitManagerState("ws-1", "T0") { it is TerminalState.Error }
        dispatcher.scheduler.advanceUntilIdle()

        val t0State = vm.items.value.first { it.terminalId == "T0" }.state
        assertTrue("expected Error, got $t0State", t0State is TerminalState.Error)
        assertEquals(listOf("T0", "T1"), vm.items.value.map { it.terminalId })
    }

    @Test
    fun closeTerminalRemovesOnlyThatTerminal() = runBlocking {
        openDirect("ws-1", "T0")
        openDirect("ws-1", "T1")

        val vm = newViewModel()
        vm.attachBinder("ws-1", binder)
        dispatcher.scheduler.advanceUntilIdle()
        assertEquals(listOf("T0", "T1"), vm.items.value.map { it.terminalId })

        closeNow(vm, "T1")
        dispatcher.scheduler.advanceUntilIdle()

        // T1 is gone from the list; T0 (the sibling) stays.
        assertEquals(listOf("T0"), vm.items.value.map { it.terminalId })
        assertNull(manager.getPtySession("ws-1", "T1"))
        assertNotNull(manager.getPtySession("ws-1", "T0"))
        // A sibling remained, and nothing is ever announced for a close.
        assertNull(vm.createdTerminal.value)
    }

    @Test
    fun closingTheLastTerminalLeavesAStableEmptyStateAndOpensNoReplacement() = runBlocking {
        // Part 15: zero terminals is a valid, stable state. Closing the last
        // terminal opens nothing, announces nothing and does not stop the
        // workspace session.
        openDirect("ws-1", "T0")

        val vm = newViewModel()
        vm.attachBinder("ws-1", binder)
        dispatcher.scheduler.advanceUntilIdle()
        assertEquals(listOf("T0"), vm.items.value.map { it.terminalId })
        val opensBefore = fakeRuntime.openTerminalCalls

        closeNow(vm, "T0")
        dispatcher.scheduler.advanceUntilIdle()

        assertEquals("the list is simply empty", emptyList<String>(), vm.items.value.map { it.terminalId })
        assertNull("nothing is announced for a close", vm.createdTerminal.value)
        assertNull("the close is not a failure", vm.createFailure.value)
        assertEquals("no replacement pty was opened", opensBefore, fakeRuntime.openTerminalCalls)
        assertNull(manager.getPtySession("ws-1", "T0"))
        assertNull(manager.getPtySession("ws-1", "T1"))
        assertTrue("the workspace session stays live", manager.isWorkspaceSessionLive("ws-1"))
        assertNull("no window remains", vm.desktop.value.activeWindow)
        assertTrue(vm.desktop.value.windows.none { !it.isClosing })

        // The empty state is stable across further emissions and the user can
        // explicitly open a terminal again.
        dispatcher.scheduler.advanceUntilIdle()
        assertEquals(emptyList<String>(), vm.items.value.map { it.terminalId })
        vm.createTerminal()
        dispatcher.scheduler.advanceUntilIdle()
        assertEquals(1, vm.items.value.size)
        assertEquals(TerminalState.Running, vm.items.value.single().state)
    }

    @Test
    fun closeAllLeavesZeroTerminalsAndNoReplacement() = runBlocking {
        openDirect("ws-1", "T0")
        openDirect("ws-1", "T1")
        val vm = newViewModel()
        vm.attachBinder("ws-1", binder)
        dispatcher.scheduler.advanceUntilIdle()
        val opensBefore = fakeRuntime.openTerminalCalls

        vm.closeAll()
        dispatcher.scheduler.advanceUntilIdle()

        assertEquals(emptyList<String>(), vm.items.value.map { it.terminalId })
        assertNull(vm.createdTerminal.value)
        assertEquals(opensBefore, fakeRuntime.openTerminalCalls)
        assertTrue(manager.isWorkspaceSessionLive("ws-1"))
    }

    @Test
    fun createBeyondTheLimitIsRefusedAndExplainedWithoutDisturbingSessions() = runBlocking {
        val vm = newViewModel()
        vm.attachBinder("ws-1", binder)
        repeat(vm.maxTerminals) {
            vm.createTerminal()
            dispatcher.scheduler.advanceUntilIdle()
            vm.consumeCreatedTerminal()
        }
        assertEquals(TerminalLimits.DEFAULT_PER_WORKSPACE, vm.maxTerminals)
        assertEquals(vm.maxTerminals, vm.items.value.size)
        val opensBefore = fakeRuntime.openTerminalCalls
        val selectionBefore = vm.desktop.value.activeWindow?.terminalId

        vm.createTerminal()
        dispatcher.scheduler.advanceUntilIdle()

        val failure = vm.createFailure.value
        assertTrue("the typed limit failure is surfaced: $failure", failure is TerminalLimitReachedException)
        assertEquals(vm.maxTerminals, (failure as TerminalLimitReachedException).limit)
        assertEquals("no pty was started for the refused request", opensBefore, fakeRuntime.openTerminalCalls)
        assertEquals("the previous sessions are untouched", vm.maxTerminals, vm.items.value.size)
        assertEquals("the selection is untouched", selectionBefore, vm.desktop.value.activeWindow?.terminalId)
        assertNull("a refused create selects nothing", vm.createdTerminal.value)
        assertFalse(vm.isCreating.value)

        vm.clearCreateFailure()
        assertNull(vm.createFailure.value)
        // Closing one frees exactly one slot.
        closeNow(vm, vm.items.value.first().terminalId)
        dispatcher.scheduler.advanceUntilIdle()
        vm.createTerminal()
        dispatcher.scheduler.advanceUntilIdle()
        assertNull(vm.createFailure.value)
        assertEquals(vm.maxTerminals, vm.items.value.size)
    }

    @Test
    fun maxTerminalsMirrorsTheSettingWithoutRecreatingTheViewModel() = runBlocking {
        val vm = newViewModel()
        vm.attachBinder("ws-1", binder)
        dispatcher.scheduler.advanceUntilIdle()
        assertEquals(TerminalLimits.DEFAULT_PER_WORKSPACE, vm.maxTerminals)

        // raising the cap updates the display mirror live and the very
        // next create is allowed through to the new value.
        settings.setTerminalLimit(7)
        dispatcher.scheduler.advanceUntilIdle()
        assertEquals(7, vm.maxTerminals)
        assertEquals(7, vm.maxTerminalsFlow.value)

        repeat(7) {
            vm.createTerminal()
            dispatcher.scheduler.advanceUntilIdle()
            vm.consumeCreatedTerminal()
        }
        assertNull(vm.createFailure.value)
        assertEquals(7, vm.items.value.size)

        vm.createTerminal()
        dispatcher.scheduler.advanceUntilIdle()
        val failure = vm.createFailure.value
        assertTrue("the eighth create is refused at 7: $failure", failure is TerminalLimitReachedException)
        assertEquals(7, (failure as TerminalLimitReachedException).limit)
    }

    @Test
    fun atTheCapOnlyIdleShellsAreOfferedAndClosingOneFreesTheSlot() = runBlocking {
        val vm = newViewModel()
        vm.attachBinder("ws-1", binder)
        dispatcher.scheduler.advanceUntilIdle()
        repeat(vm.maxTerminals) { index ->
            val pty = openDirect("ws-1", "T$index")
            pty.foregroundProcess = when (index) {
                0 -> "bash"
                1 -> "/usr/bin/vim"
                2 -> null
                3 -> "python3"
                else -> "-ZSH"
            }
        }
        dispatcher.scheduler.advanceUntilIdle()
        assertEquals(vm.maxTerminals, vm.items.value.size)
        vm.ioDispatcher = dispatcher

        vm.createTerminal()
        dispatcher.scheduler.advanceUntilIdle()

        assertTrue(vm.createFailure.value is TerminalLimitReachedException)
        assertEquals(
            "busy terminals are never suggested",
            listOf("T0", "T2", "T4"),
            vm.idleTerminals.value.map { it.terminalId }
        )

        // Closing an idle suggestion uses the normal requestClose path; a
        // shell foreground closes immediately and frees exactly one slot.
        vm.closeIdleTerminal("T0")
        dispatcher.scheduler.advanceUntilIdle()
        assertEquals(4, vm.items.value.size)
        assertNull(vm.closePrompt.value)

        vm.clearCreateFailure()
        vm.createTerminal()
        dispatcher.scheduler.advanceUntilIdle()
        assertNull(vm.createFailure.value)
        assertEquals(vm.maxTerminals, vm.items.value.size)
    }

    @Test
    fun closeIdleWindowsClosesTheIdleBatchAndRepromptsForANowBusyShell() = runBlocking {
        val vm = newViewModel()
        vm.attachBinder("ws-1", binder)
        dispatcher.scheduler.advanceUntilIdle()
        openDirect("ws-1", "T0").foregroundProcess = "bash"
        openDirect("ws-1", "T1").foregroundProcess = "/usr/bin/vim"
        openDirect("ws-1", "T2").foregroundProcess = null
        dispatcher.scheduler.advanceUntilIdle()
        vm.ioDispatcher = dispatcher

        // The overview classified all three from cached previews; the bulk
        // action must still re-probe and prompt for the busy one instead of
        // killing vim with the idle batch.
        vm.closeIdleWindows(listOf("T0", "T2", "T1"))
        dispatcher.scheduler.advanceUntilIdle()

        assertEquals(listOf("T1"), vm.items.value.map { it.terminalId })
        assertEquals("T1", vm.closePrompt.value?.terminalId)
        assertEquals(2, fakeRuntime.closeTerminalCalls)
        assertTrue(fakeRuntime.isTerminalAlive("ws-1", "T1"))
    }

    @Test
    fun createAfterTheWorkspaceStoppedIsRefusedAsNotRunning() = runBlocking {
        val vm = newViewModel()
        vm.attachBinder("ws-1", binder)
        manager.closeWorkspace("ws-1")

        vm.createTerminal()
        dispatcher.scheduler.advanceUntilIdle()

        assertTrue(vm.createFailure.value is WorkspaceNotRunningException)
        assertEquals(0, fakeRuntime.openTerminalCalls)
        assertTrue(vm.items.value.isEmpty())
    }

    @Test
    fun aFailedCreateKeepsExistingTerminalsAndReleasesItsSlot() = runBlocking {
        openDirect("ws-1", "T0")
        val vm = newViewModel()
        vm.attachBinder("ws-1", binder)
        dispatcher.scheduler.advanceUntilIdle()
        fakeRuntime.failNextOpen = IllegalStateException("pty boom")

        vm.createTerminal()
        dispatcher.scheduler.advanceUntilIdle()

        assertTrue(vm.createFailure.value is IllegalStateException)
        assertEquals("the previous session is retained", listOf("T0"), vm.items.value.map { it.terminalId })
        assertEquals(TerminalState.Running, vm.items.value.single().state)
        assertEquals(1, manager.terminalCount("ws-1"))
        assertNull(vm.createdTerminal.value)
    }

    @Test
    fun minimizingAWindowKeepsItsPtyAliveAndLeavesTheDesktopIdle() = runBlocking {
        val t0 = openDirect("ws-1", "T0")
        val vm = newViewModel()
        vm.attachBinder("ws-1", binder)
        dispatcher.scheduler.advanceUntilIdle()

        assertEquals("T0", vm.desktop.value.activeWindow?.terminalId)
        assertEquals(TerminalWindowUiState.ACTIVE, vm.desktop.value.window("T0")?.uiState)

        vm.minimizeTerminal("T0")

        // Presentation hid the window; nothing about the session changed.
        assertNull("a minimized desktop has no focused window", vm.desktop.value.activeWindow)
        assertEquals(TerminalWindowUiState.MINIMIZED, vm.desktop.value.window("T0")?.uiState)
        assertEquals(listOf("T0"), vm.desktop.value.minimizedWindows.map { it.terminalId })
        assertSame("the same pty must still be the session", t0, manager.getPtySession("ws-1", "T0"))
        assertTrue("the process must still be alive", t0.isAlive)
        assertEquals(listOf("T0"), vm.items.value.map { it.terminalId })
    }

    @Test
    fun restoringAWindowReusesTheSamePtyInsteadOfRecreatingIt() = runBlocking {
        val t0 = openDirect("ws-1", "T0")
        val opensBefore = fakeRuntime.openTerminalCalls
        val vm = newViewModel()
        vm.attachBinder("ws-1", binder)
        dispatcher.scheduler.advanceUntilIdle()

        vm.minimizeTerminal("T0")
        vm.restoreTerminal("T0")

        assertEquals("T0", vm.desktop.value.activeWindow?.terminalId)
        assertEquals(TerminalWindowUiState.RESTORED, vm.desktop.value.window("T0")?.uiState)
        assertSame(t0, manager.getPtySession("ws-1", "T0"))
        assertEquals("restoring must not allocate a new terminal", opensBefore, fakeRuntime.openTerminalCalls)
        assertEquals("T0", vm.items.value.single().terminalId)
    }

    @Test
    fun maximizeAndRestoreOnlyChangePresentation() = runBlocking {
        val t0 = openDirect("ws-1", "T0")
        val vm = newViewModel()
        vm.attachBinder("ws-1", binder)
        dispatcher.scheduler.advanceUntilIdle()

        vm.toggleMaximizeTerminal("T0")
        assertEquals(TerminalWindowUiState.MAXIMIZED, vm.desktop.value.window("T0")?.uiState)
        assertEquals("T0", vm.desktop.value.maximizedTerminalId)
        assertEquals("T0", vm.desktop.value.activeWindow?.terminalId)

        vm.toggleMaximizeTerminal("T0")
        assertEquals(TerminalWindowUiState.ACTIVE, vm.desktop.value.window("T0")?.uiState)
        assertNull(vm.desktop.value.maximizedTerminalId)

        assertSame(t0, manager.getPtySession("ws-1", "T0"))
        assertTrue(t0.isAlive)
    }

    @Test
    fun anIdleShellClosesImmediatelyWithoutAPrompt() = runBlocking {
        val t0 = openDirect("ws-1", "T0")
        t0.foregroundProcess = "bash"
        val vm = newViewModel()
        vm.ioDispatcher = dispatcher
        vm.attachBinder("ws-1", binder)
        dispatcher.scheduler.advanceUntilIdle()

        vm.requestClose("T0")
        dispatcher.scheduler.advanceUntilIdle()

        assertNull("an idle shell is not a user program", vm.closePrompt.value)
        assertNull("the terminal closes immediately", manager.getPtySession("ws-1", "T0"))
    }

    @Test
    fun anUnobservableForegroundClosesImmediately() = runBlocking {
        val t0 = openDirect("ws-1", "T0")
        t0.foregroundProcess = null
        val vm = newViewModel()
        vm.ioDispatcher = dispatcher
        vm.attachBinder("ws-1", binder)
        dispatcher.scheduler.advanceUntilIdle()

        vm.requestClose("T0")
        dispatcher.scheduler.advanceUntilIdle()

        assertNull(vm.closePrompt.value)
        assertNull(manager.getPtySession("ws-1", "T0"))
    }

    @Test
    fun aMeaningfulForegroundRequiresConfirmationAndClosesOnlyOnConfirm() = runBlocking {
        val t0 = openDirect("ws-1", "T0")
        t0.foregroundProcess = "/usr/bin/vim"
        val vm = newViewModel()
        vm.ioDispatcher = dispatcher
        vm.attachBinder("ws-1", binder)
        dispatcher.scheduler.advanceUntilIdle()

        vm.requestClose("T0")
        dispatcher.scheduler.advanceUntilIdle()

        val prompt = vm.closePrompt.value
        assertNotNull("a real foreground program must prompt", prompt)
        assertEquals("T0", prompt!!.terminalId)
        assertEquals("vim", prompt.foregroundProcess)
        assertNotNull("nothing may be closed before confirmation", manager.getPtySession("ws-1", "T0"))

        vm.dismissClosePrompt()
        assertNull(vm.closePrompt.value)
        assertNotNull("dismiss must leave the terminal running", manager.getPtySession("ws-1", "T0"))

        vm.requestClose("T0")
        dispatcher.scheduler.advanceUntilIdle()
        vm.confirmClose()
        dispatcher.scheduler.advanceUntilIdle()

        assertNull("confirm closes exactly the captured terminal", manager.getPtySession("ws-1", "T0"))
    }

    @Test
    fun aTerminalThatDisappearsBeforeConfirmationIsNotClosedAgain() = runBlocking {
        val t0 = openDirect("ws-1", "T0")
        val t1 = openDirect("ws-1", "T1")
        t0.foregroundProcess = "vim"
        val vm = newViewModel()
        vm.ioDispatcher = dispatcher
        vm.attachBinder("ws-1", binder)
        dispatcher.scheduler.advanceUntilIdle()

        vm.requestClose("T0")
        dispatcher.scheduler.advanceUntilIdle()
        assertNotNull(vm.closePrompt.value)

        // The terminal exits while the dialog is open.
        t0.completeExit(0)
        withTimeout(2_000) {
            while (vm.closePrompt.value != null) {
                dispatcher.scheduler.advanceUntilIdle()
                delay(5)
            }
        }

        vm.confirmClose()
        dispatcher.scheduler.advanceUntilIdle()
        assertSame("the sibling must never be substituted", t1, manager.getPtySession("ws-1", "T1"))
    }

    @Test
    fun theLatestCloseRequestReplacesThePreviousPrompt() = runBlocking {
        val t0 = openDirect("ws-1", "T0")
        val t1 = openDirect("ws-1", "T1")
        t0.foregroundProcess = "vim"
        t1.foregroundProcess = "htop"
        val vm = newViewModel()
        vm.ioDispatcher = dispatcher
        vm.attachBinder("ws-1", binder)
        dispatcher.scheduler.advanceUntilIdle()

        vm.requestClose("T0")
        dispatcher.scheduler.advanceUntilIdle()
        assertEquals("T0", vm.closePrompt.value?.terminalId)

        vm.requestClose("T1")
        dispatcher.scheduler.advanceUntilIdle()
        assertEquals("T1", vm.closePrompt.value?.terminalId)

        vm.confirmClose()
        dispatcher.scheduler.advanceUntilIdle()
        assertNotNull("the superseded terminal stays open", manager.getPtySession("ws-1", "T0"))
        assertNull("only the latest prompt's terminal closes", manager.getPtySession("ws-1", "T1"))
    }

    @Test
    fun closingTheLastWindowReportsItForNavigation() = runBlocking {
        openDirect("ws-1", "T0")
        val vm = newViewModel()
        vm.ioDispatcher = dispatcher
        vm.attachBinder("ws-1", binder)
        dispatcher.scheduler.advanceUntilIdle()

        vm.requestClose("T0")
        dispatcher.scheduler.advanceUntilIdle()

        assertEquals("T0", vm.closedWindow.value?.terminalId)
        assertTrue(vm.closedWindow.value?.lastOpenWindow == true)
        vm.consumeClosedWindow()
        assertNull(vm.closedWindow.value)
    }

    @Test
    fun appIdentityTitlesAWindowAndIsPrunedWithTheSession() = runBlocking {
        val identities = TerminalWindowIdentityRegistry()
        identities.record(
            "ws-1",
            "T0",
            TerminalWindowIdentity(
                title = "Python 3 + venv",
                appId = "builtin:python",
                iconKey = "terminal",
                iconRes = 123,
                command = "python3"
            )
        )
        openDirect("ws-1", "T0")
        val vm = newViewModel(identities)
        vm.attachBinder("ws-1", binder)
        dispatcher.scheduler.advanceUntilIdle()

        val window = vm.desktop.value.window("T0")!!
        assertEquals("Python 3 + venv", window.title)
        assertEquals("builtin:python", window.appId)
        assertEquals("python3", window.launchCommand)
        assertEquals(123, window.iconRes)

        // A runtime OSC title never overrides the app identity.
        vm.restoreTerminal("T0")
        closeNow(vm, "T0")
        dispatcher.scheduler.advanceUntilIdle()

        assertNull("a closed id must not keep app metadata", identities.get("ws-1", "T0"))
    }

    @Test
    fun anIdentityRecordedAfterTheWindowAppearsUpdatesItsTitleImmediately() = runBlocking {
        val identities = TerminalWindowIdentityRegistry()
        openDirect("ws-1", "T0")
        val vm = newViewModel(identities)
        vm.attachBinder("ws-1", binder)
        dispatcher.scheduler.advanceUntilIdle()
        assertEquals("Terminal T1", vm.desktop.value.window("T0")?.title)

        // This is the real launch ordering: the runtime allocates/reports the
        // terminal first, then the launcher records the app identity.
        identities.record(
            "ws-1",
            "T0",
            TerminalWindowIdentity(title = "Node.js", appId = "builtin:node", command = "node")
        )
        dispatcher.scheduler.advanceUntilIdle()

        val window = vm.desktop.value.window("T0")!!
        assertEquals("Node.js", window.title)
        assertEquals("builtin:node", window.appId)
        assertEquals("node", window.launchCommand)
    }

    @Test
    fun closingTheFocusedWindowFocusesALiveSibling() = runBlocking {
        openDirect("ws-1", "T0")
        openDirect("ws-1", "T1")
        val vm = newViewModel()
        vm.attachBinder("ws-1", binder)
        dispatcher.scheduler.advanceUntilIdle()
        vm.restoreTerminal("T1")
        assertEquals("T1", vm.desktop.value.activeWindow?.terminalId)

        closeNow(vm, "T1")
        dispatcher.scheduler.advanceUntilIdle()

        assertEquals("T0", vm.desktop.value.activeWindow?.terminalId)
        assertEquals(listOf("T0"), vm.desktop.value.windows.map { it.terminalId })
    }

    @Test
    fun restartingADeadTerminalKeepsTheSameWindowAndOpensOneFreshPty() = runBlocking {
        val dead = openDirect("ws-1", "T0")
        val vm = newViewModel()
        vm.attachBinder("ws-1", binder)
        dispatcher.scheduler.advanceUntilIdle()

        val windowBefore = vm.desktop.value.window("T0")!!
        val indexBefore = vm.desktop.value.windows.indexOfFirst { it.terminalId == "T0" }

        dead.completeExit(127)
        awaitManagerState("ws-1", "T0") { it is TerminalState.Error }
        dispatcher.scheduler.advanceUntilIdle()

        vm.restartTerminal("T0")
        dispatcher.scheduler.advanceUntilIdle()

        val live = manager.getPtySession("ws-1", "T0")
        assertNotNull("restart must produce a live pty", live)
        assertTrue("the replacement must be a fresh pty", live !== dead)
        assertEquals("restart must not allocate a different terminal id", listOf("T0"), vm.items.value.map { it.terminalId })
        assertEquals(TerminalState.Running, vm.items.value.single().state)

        val windowAfter = vm.desktop.value.window("T0")!!
        assertEquals("the tab position must be preserved", indexBefore, vm.desktop.value.windows.indexOfFirst { it.terminalId == "T0" })
        assertEquals("the title must be preserved", windowBefore.title, windowAfter.title)
        assertEquals("the terminal id must be preserved", windowBefore.terminalId, windowAfter.terminalId)
    }

    @Test
    fun aDoubleRestartTapOpensOnlyOneReplacement() = runBlocking {
        val dead = openDirect("ws-1", "T0")
        val vm = newViewModel()
        vm.attachBinder("ws-1", binder)
        dispatcher.scheduler.advanceUntilIdle()

        dead.completeExit(1)
        awaitManagerState("ws-1", "T0") { it is TerminalState.Error }
        dispatcher.scheduler.advanceUntilIdle()
        val opensBefore = fakeRuntime.openTerminalCalls

        vm.restartTerminal("T0")
        vm.restartTerminal("T0")
        dispatcher.scheduler.advanceUntilIdle()

        assertEquals("one logical restart → one pty", opensBefore + 1, fakeRuntime.openTerminalCalls)
        assertNotNull(manager.getPtySession("ws-1", "T0"))
    }

    @Test
    fun restartingALiveTerminalIsRefusedAndLeavesItRunning() = runBlocking {
        val live = openDirect("ws-1", "T0")
        val vm = newViewModel()
        vm.attachBinder("ws-1", binder)
        dispatcher.scheduler.advanceUntilIdle()
        val opensBefore = fakeRuntime.openTerminalCalls

        vm.restartTerminal("T0")
        dispatcher.scheduler.advanceUntilIdle()

        assertEquals("a live shell must not be restarted", opensBefore, fakeRuntime.openTerminalCalls)
        assertSame("the live pty must be untouched", live, manager.getPtySession("ws-1", "T0"))
        assertTrue(live.isAlive)
        assertNotNull(
            "UX-002: a refused restart must surface its reason instead of only logging it",
            vm.restartFailure.value
        )
        vm.clearRestartFailure()
        assertNull("dismissing the failure clears the state", vm.restartFailure.value)
    }

    /**
     * Finding 019: the no-output banner's Restart is an explicit confirmation,
     * so the ViewModel forwards the opt-in and replaces the silent live pty.
     */
    @Test
    fun restartingALiveTerminalWithTheBannerOptInOpensOneReplacement() = runBlocking {
        val live = openDirect("ws-1", "T0")
        val vm = newViewModel()
        vm.attachBinder("ws-1", binder)
        dispatcher.scheduler.advanceUntilIdle()
        val opensBefore = fakeRuntime.openTerminalCalls

        vm.restartTerminal("T0", allowRunning = true)
        dispatcher.scheduler.advanceUntilIdle()

        val replacement = manager.getPtySession("ws-1", "T0")
        assertNotNull("the banner restart must produce a live pty", replacement)
        assertNotEquals("the silent pty must be replaced", live.id, replacement!!.id)
        // The old pty's death is a container-runtime fact pinned by
        // WorkspaceTerminalManagerTest against the real runtime; this suite's
        // recording fake overwrites its map without destroying the old stub.
        assertEquals("one explicit restart → one pty", opensBefore + 1, fakeRuntime.openTerminalCalls)
        assertEquals(TerminalState.Running, vm.items.value.single().state)
    }

    /**
     * P0 regression (first Root Shell launch): the runtime allocates T1 and
     * records its identity before the selector's own state emission is
     * processed. The focus request must stay pending across that gap, survive a
     * stale process-death restore of T0, and then land exactly once.
     */
    @Test
    fun aRootSelectionRequestedBeforeTheSelectorSyncsIsProtectedAndThenApplied() = runBlocking {
        val t0 = openDirect("ws-1", "T0")
        val vm = newViewModel()
        vm.attachBinder("ws-1", binder)
        dispatcher.scheduler.advanceUntilIdle()
        assertEquals("T0", vm.desktop.value.activeWindow?.terminalId)

        // Runtime opened T1 (its state is already the authoritative source),
        // but the selector coroutine has not processed that emission yet.
        openDirect("ws-1", "T1")
        assertTrue(vm.requestActiveTerminal("T1", TerminalSelectionSource.RootShellLaunch))
        assertEquals("T1", vm.pendingActiveTerminal.value)
        // The desktop may still show the last consistent window for this frame.
        assertEquals("T0", vm.desktop.value.activeWindow?.terminalId)

        // A stale restore of the old hoisted id must not erase the pending root.
        assertFalse(
            vm.requestActiveTerminal(
                "T0",
                TerminalSelectionSource.WindowRestore,
                canReplacePending = false
            )
        )
        assertEquals("T1", vm.pendingActiveTerminal.value)

        dispatcher.scheduler.advanceUntilIdle()

        assertEquals("T1", vm.desktop.value.activeWindow?.terminalId)
        assertNull(vm.pendingActiveTerminal.value)
        // Normal terminal isolation: focusing T1 never touched T0's pty.
        assertSame(t0, manager.getPtySession("ws-1", "T0"))
        assertTrue(t0.isAlive)
    }

    /**
     * The same pending rule when the request arrives before the runtime's very
     * first terminal emission (for example the selector attaches during Root
     * Shell startup and the StateFlow has not produced its first value).
     */
    @Test
    fun aSelectionMadeBeforeAnyTerminalListExistsIsAppliedWhenTheFirstWindowAppears() = runBlocking {
        val vm = newViewModel()
        vm.attachBinder("ws-1", binder)
        dispatcher.scheduler.advanceUntilIdle()
        assertTrue(vm.desktop.value.windows.isEmpty())

        assertTrue(vm.requestActiveTerminal("T1", TerminalSelectionSource.RootShellLaunch))
        assertEquals("T1", vm.pendingActiveTerminal.value)

        openDirect("ws-1", "T1")
        dispatcher.scheduler.advanceUntilIdle()

        assertEquals("T1", vm.desktop.value.activeWindow?.terminalId)
        assertNull(vm.pendingActiveTerminal.value)
    }

    /**
     * The old defect was a two-effect feedback loop: every sync mirrored one
     * id and restored the other. Once the Root window is selected, later
     * emissions and new siblings must never steal focus back.
     */
    @Test
    fun laterEmissionsAndNewSiblingsDoNotStealFocusFromTheSelectedWindow() = runBlocking {
        openDirect("ws-1", "T0")
        openDirect("ws-1", "T1")
        val identities = TerminalWindowIdentityRegistry()
        val vm = newViewModel(identities)
        vm.attachBinder("ws-1", binder)
        dispatcher.scheduler.advanceUntilIdle()

        assertTrue(vm.requestActiveTerminal("T1", TerminalSelectionSource.RootShellLaunch))
        assertEquals("T1", vm.desktop.value.activeWindow?.terminalId)

        // Out-of-order-looking updates: identities and later siblings arrive
        // while T1 stays the selected, rendered window.
        identities.record("ws-1", "T1", TerminalWindowIdentity(title = "Root shell"))
        dispatcher.scheduler.advanceUntilIdle()
        assertEquals("T1", vm.desktop.value.activeWindow?.terminalId)

        openDirect("ws-1", "T2")
        dispatcher.scheduler.advanceUntilIdle()
        assertEquals("T1", vm.desktop.value.activeWindow?.terminalId)

        openDirect("ws-1", "T3")
        dispatcher.scheduler.advanceUntilIdle()
        assertEquals("T1", vm.desktop.value.activeWindow?.terminalId)
        assertEquals(listOf("T0", "T1", "T2", "T3"), vm.desktop.value.windows.map { it.terminalId })
    }

    /** A request the runtime already disproved must not leave the desktop stuck. */
    @Test
    fun aStaleSelectionFallsBackToTheLiveWindowImmediately() = runBlocking {
        openDirect("ws-1", "T0")
        val vm = newViewModel()
        vm.attachBinder("ws-1", binder)
        dispatcher.scheduler.advanceUntilIdle()

        assertFalse(vm.requestActiveTerminal("T9", TerminalSelectionSource.RootShellLaunch))
        assertNull(vm.pendingActiveTerminal.value)
        assertEquals("T0", vm.desktop.value.activeWindow?.terminalId)
    }

    /**
     * Identity-before-window ordering: a launcher records "Root shell" right
     * after allocation, while the selector's list may still be one emission
     * behind. That identity must survive until the window syncs, or the root
     * window loses its title.
     */
    @Test
    fun anIdentityRecordedBeforeItsWindowSyncsSurvivesAndTitlesTheLateWindow() = runBlocking {
        openDirect("ws-1", "T0")
        val identities = TerminalWindowIdentityRegistry()
        val vm = newViewModel(identities)
        vm.attachBinder("ws-1", binder)
        dispatcher.scheduler.advanceUntilIdle()

        identities.record(
            "ws-1",
            "T1",
            TerminalWindowIdentity(
                title = "Root shell",
                appId = "linexa:root-shell",
                iconKey = "terminal"
            )
        )
        dispatcher.scheduler.advanceUntilIdle()

        assertEquals(
            "the pre-sync identity must not be pruned",
            "Root shell",
            identities.get("ws-1", "T1")?.title
        )

        openDirect("ws-1", "T1")
        dispatcher.scheduler.advanceUntilIdle()
        assertEquals("Root shell", vm.desktop.value.window("T1")?.title)

        closeNow(vm, "T1")
        dispatcher.scheduler.advanceUntilIdle()
        assertNull(
            "a terminal that really disappears must still drop its identity",
            identities.get("ws-1", "T1")
        )
    }

    /**
     * the 900 ms overview preview loop is a UI-only operation and
     * must follow the screen activation gate, not just the overview flag.
     *
     * The session itself is never touched: stopping the loop only stops
     * reading preview snapshots, so the pty and its process stay alive.
     */
    @Test
    fun previewPollingFollowsOverviewAndScreenActivation() = runBlocking {
        openDirect("ws-1", "T0")
        val vm = newViewModel()
        vm.attachBinder("ws-1", binder)
        dispatcher.scheduler.advanceUntilIdle()

        // Overview open, but the screen is not active yet (backgrounded).
        vm.setOverviewVisible(true)
        dispatcher.scheduler.advanceUntilIdle()
        assertFalse("an inactive screen must not start preview work", vm.isPreviewPollingForTest)
        assertEquals(0L, vm.previewRefreshesForTest)

        // Activation starts exactly one loop with one immediate refresh.
        //
        // `runCurrent()` — not `advanceUntilIdle()` — because this loop never
        // ends: advancing virtual time would replay iteration after iteration.
        // One iteration is exactly what a start-of-loop counter needs.
        vm.setScreenActive(true)
        dispatcher.scheduler.runCurrent()
        assertTrue(vm.isPreviewPollingForTest)
        assertEquals(1L, vm.previewRefreshesForTest)

        // Duplicate activation signals must not create a second job.
        vm.setScreenActive(true)
        vm.setOverviewVisible(true)
        dispatcher.scheduler.runCurrent()
        assertEquals(1L, vm.previewRefreshesForTest)

        // Backgrounding stops the loop; no refresh happens while inactive.
        vm.setScreenActive(false)
        dispatcher.scheduler.advanceUntilIdle()
        assertFalse(vm.isPreviewPollingForTest)
        val stoppedAt = vm.previewRefreshesForTest
        dispatcher.scheduler.advanceTimeBy(5_000)
        dispatcher.scheduler.advanceUntilIdle()
        assertEquals("inactive screens must not poll", stoppedAt, vm.previewRefreshesForTest)

        // Returning refreshes immediately, then resumes the loop.
        vm.setScreenActive(true)
        dispatcher.scheduler.runCurrent()
        assertTrue(vm.isPreviewPollingForTest)
        assertEquals(stoppedAt + 1, vm.previewRefreshesForTest)

        // Minimizing the overview stops it again.
        vm.setOverviewVisible(false)
        dispatcher.scheduler.advanceUntilIdle()
        assertFalse(vm.isPreviewPollingForTest)

        // Runtime safety: preview gating never closes or detaches a session.
        assertEquals(listOf("T0"), vm.items.value.map { it.terminalId })
        assertNotNull(manager.getPtySession("ws-1", "T0"))
        assertEquals("preview gating must not close terminals", 0, fakeRuntime.closeTerminalCalls)
    }

    /**
     * Drives the production close decision path in tests. The controlled
     * dispatcher keeps the foreground probe deterministic; a null/default
     * foreground makes the policy close immediately.
     */
    private fun closeNow(vm: TerminalsViewModel, terminalId: String) {
        vm.ioDispatcher = dispatcher
        vm.requestClose(terminalId)
        dispatcher.scheduler.advanceUntilIdle()
    }

    private fun openDirect(workspaceId: String, terminalId: String): ControllableStubPtySession = runBlocking {
        manager.openTerminal(workspaceId, "/tmp/rootfs", terminalId, asRoot = false) as ControllableStubPtySession
    }

    private suspend fun awaitManagerState(
        workspaceId: String,
        terminalId: String,
        predicate: (TerminalState?) -> Boolean
    ) {
        withTimeout(2_000) {
            manager.terminalStates.first { states -> predicate(states[workspaceId]?.get(terminalId)) }
        }
        // The exit observer publishes TerminalState.Error while it still holds
        // the manager mutex (it finishes bookkeeping, logging and the trace
        // afterwards). A restart launched right after this returns suspends on
        // that mutex, and its continuation is queued by the real
        // Dispatchers.Default — something the virtual-time test scheduler
        // cannot observe. advanceUntilIdle() would then return with the restart
        // still pending, which made aDoubleRestartTapOpensOnlyOneReplacement
        // flaky. Taking the same mutex through a harmless manager call is the
        // barrier: when it returns, the observer has released it.
        withTimeout(2_000) { manager.markTerminalActive(workspaceId, terminalId) }
    }

    /**
     * A [ContainerRuntime] that records every openTerminal call and hands out
     * controllable stub ptys — no real proot involved.
     */
    private class RecordingContainerRuntime : ContainerRuntime {
        var openTerminalCalls = 0
        var closeTerminalCalls = 0

        /** Makes the next open throw once (a failed pty launch). */
        var failNextOpen: Exception? = null
        private val sessions = mutableMapOf<Pair<String, String>, PtySession>()

        override suspend fun openTerminal(
        workspaceId: String,
        rootfsPath: String,
        terminalId: String,
        asRoot: Boolean
    ): PtySession {
            failNextOpen?.let { failure ->
                failNextOpen = null
                throw failure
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

        override fun getTerminal(workspaceId: String, terminalId: String): PtySession? =
            sessions[workspaceId to terminalId]

        override fun isTerminalAlive(workspaceId: String, terminalId: String): Boolean =
            sessions.containsKey(workspaceId to terminalId)

        override suspend fun closeTerminal(workspaceId: String, terminalId: String) {
            closeTerminalCalls++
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
