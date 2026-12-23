package com.fem.linexa.ui.screens.install

import androidx.lifecycle.SavedStateHandle
import com.fem.linexa.domain.distro.DistroCatalog
import com.fem.linexa.domain.workspace.access.WorkspaceAccessProfile
import com.fem.linexa.service.distro.LrsCatalogRepository
import com.fem.linexa.service.installer.InstallCoordinator
import com.fem.linexa.service.installer.InstallFlowState
import com.fem.linexa.service.installer.InstallStep
import com.fem.linexa.service.installer.InstallSummary
import com.fem.linexa.service.installer.RootFsProbe
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.mockito.Mockito
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * The four-stage transitions as the screen's ViewModel drives them.
 *
 * These are plain JVM tests so they run even where Robolectric's aarch64
 * Conscrypt native is unavailable. They pin the behaviour the wizard promises:
 *
 *  - analysis finishing does not move the user off Review;
 *  - Continue and Back are pure stage changes (no second `prepare`, no
 *    `confirm`, so no download restart and no discarded archive);
 *  - Confirm is the only commit, and it records the edited name/profile once;
 *  - Completed renders only from [InstallFlowState.Completed] and keeps the
 *    real workspace id;
 *  - a pre-commit failure retries the same selection; a post-commit failure
 *    keeps its diagnostics route instead.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class InstallWizardTransitionsTest {

    private val dispatcher = StandardTestDispatcher()
    private lateinit var coordinator: InstallCoordinator
    private lateinit var catalog: LrsCatalogRepository
    private lateinit var flow: MutableStateFlow<InstallFlowState>
    private val activeFlowId = AtomicReference("flow-1")
    private val prepareCalls = AtomicInteger(0)

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        flow = MutableStateFlow(InstallFlowState.Idle)
        coordinator = Mockito.mock(InstallCoordinator::class.java)
        Mockito.`when`(coordinator.state).thenReturn(flow)
        Mockito.`when`(coordinator.flowId()).thenAnswer { activeFlowId.get() }
        InstallCoordinatorTestStubs.stubPrepare(coordinator, prepareCalls, activeFlowId)
        val debian = DistroCatalog.all.first { it.id == "debian" }
        catalog = Mockito.mock(LrsCatalogRepository::class.java)
        Mockito.`when`(catalog.findById("debian")).thenReturn(debian)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun summary() = InstallSummary(
        workspaceId = "ws-1",
        containerCode = "debian-12",
        distroLabel = "Debian 12",
        distroName = "Debian",
        version = "12",
        archAbi = "arm64-v8a",
        identity = RootFsProbe.Identity(
            distroId = RootFsProbe.DistroId.DEBIAN,
            distroName = "Debian",
            version = "12",
            arch = RootFsProbe.RootFsArch.ARM64_V8A,
            detected = true
        ),
        detected = true,
        requiredStorageBytes = 400L * 1024 * 1024,
        requiredFreeBytes = 900L * 1024 * 1024,
        archiveBytes = 120L * 1024 * 1024,
        totalEntries = 12_345L,
        availableBytes = 8L * 1024 * 1024 * 1024,
        overwritesExisting = false,
        archiveVerified = true
    )

    private fun viewModel(): InstallFlowViewModel {
        val vm = InstallFlowViewModel(
            coordinator,
            SavedStateHandle(mapOf(InstallFlowViewModel.ARG_DISTRO_ID to "debian")),
            catalog
        )
        dispatcher.scheduler.advanceUntilIdle()
        return vm
    }

    @Test
    fun analysisCompletionStaysOnReviewUntilTheUserContinues() {
        val vm = viewModel()
        assertEquals(InstallWizardStage.REVIEW, vm.uiState.value.wizardStage)

        flow.value = InstallFlowState.Ready(summary())
        dispatcher.scheduler.advanceUntilIdle()

        assertEquals(InstallFlowPhase.CONFIRM, vm.uiState.value.phase)
        assertEquals(
            "CONFIRM is facts-ready, not permission to leave review",
            InstallWizardStage.REVIEW,
            vm.uiState.value.wizardStage
        )
        assertEquals(1, prepareCalls.get())
    }

    @Test
    fun continueAndBackChangeStagesWithoutPreparingOrConfirmingAgain() {
        val vm = viewModel()
        flow.value = InstallFlowState.Ready(summary())
        dispatcher.scheduler.advanceUntilIdle()

        vm.continueFromReview()
        dispatcher.scheduler.advanceUntilIdle()
        assertEquals(InstallWizardStage.ACCESS, vm.uiState.value.wizardStage)

        vm.backToReview()
        dispatcher.scheduler.advanceUntilIdle()
        assertEquals(InstallWizardStage.REVIEW, vm.uiState.value.wizardStage)

        assertEquals("stage changes never prepare again", 1, prepareCalls.get())
        // Confirm was never called, so concrete arguments keep Mockito's
        // null-returning matchers out of the Kotlin non-null call site.
        Mockito.verify(coordinator, Mockito.never()).confirm(
            "debian-custom",
            WorkspaceAccessProfile.RECOMMENDED
        )
    }

    @Test
    fun confirmCommitsOnceWithTheEditedNameAndSelectedProfile() {
        val vm = viewModel()
        flow.value = InstallFlowState.Ready(summary())
        dispatcher.scheduler.advanceUntilIdle()

        vm.continueFromReview()
        vm.selectProfile(WorkspaceAccessProfile.RESTRICTED)
        vm.confirm("  debian-custom  ")
        dispatcher.scheduler.advanceUntilIdle()

        Mockito.verify(coordinator, Mockito.times(1)).confirm(
            "debian-custom",
            WorkspaceAccessProfile.RESTRICTED
        )
        assertEquals("debian-custom", vm.uiState.value.workspaceName)
        assertEquals(
            "confirm must not prepare a new flow",
            1,
            prepareCalls.get()
        )
    }

    @Test
    fun completionOnlyComesFromTheCompletedStateAndKeepsItsWorkspaceId() {
        val vm = viewModel()
        flow.value = InstallFlowState.Installing(
            step = InstallStep.VERIFYING,
            progress = 0.99f
        )
        dispatcher.scheduler.advanceUntilIdle()
        assertEquals(InstallWizardStage.INSTALLING, vm.uiState.value.wizardStage)

        flow.value = InstallFlowState.Completed("ws-7")
        dispatcher.scheduler.advanceUntilIdle()

        val state = vm.uiState.value
        assertEquals(InstallWizardStage.COMPLETE, state.wizardStage)
        assertEquals(InstallFlowPhase.COMPLETED, state.phase)
        assertEquals("ws-7", state.completedWorkspaceId)
    }

    @Test
    fun aRestoredCompletionRequestCannotSkipTheRealPhase() {
        // A stale SavedStateHandle says COMPLETE, but this screen owns no
        // completed flow. The stage must resolve to Review, never completion.
        val vm = InstallFlowViewModel(
            coordinator,
            SavedStateHandle(
                mapOf(InstallFlowViewModel.ARG_WIZARD_STAGE to InstallWizardStage.COMPLETE.name)
            ),
            catalog
        )
        dispatcher.scheduler.advanceUntilIdle()

        assertEquals(InstallWizardStage.REVIEW, vm.uiState.value.wizardStage)
        assertNull(vm.uiState.value.completedWorkspaceId)
    }

    @Test
    fun aPreCommitFailureRetriesTheSameSelectionAndReturnsToReview() {
        val vm = viewModel()
        flow.value = InstallFlowState.Failed("extract failed", workspaceId = null)
        dispatcher.scheduler.advanceUntilIdle()

        assertEquals(InstallWizardStage.INSTALLING, vm.uiState.value.wizardStage)
        assertTrue(InstallWizardModel.canRetry(vm.uiState.value))

        vm.retry()
        dispatcher.scheduler.advanceUntilIdle()

        assertEquals("retry prepares the retained selection once", 2, prepareCalls.get())
        // Once the replacement flow reports its first real step, the screen is
        // back at review and the old failure no longer owns it.
        flow.value = InstallFlowState.Preparing(InstallStep.DOWNLOADING, null)
        dispatcher.scheduler.advanceUntilIdle()
        assertEquals(InstallWizardStage.REVIEW, vm.uiState.value.wizardStage)
    }

    @Test
    fun aPostCommitFailureKeepsDiagnosticsInsteadOfOfferingRetry() {
        val vm = viewModel()
        flow.value = InstallFlowState.Failed("verify failed", workspaceId = "ws-9")
        dispatcher.scheduler.advanceUntilIdle()

        val state = vm.uiState.value
        assertEquals(InstallFlowPhase.FAILED, state.phase)
        assertEquals("ws-9", state.failedWorkspaceId)
        assertFalse(InstallWizardModel.canRetry(state))

        vm.retry()
        dispatcher.scheduler.advanceUntilIdle()
        assertEquals("post-commit failures are not retried here", 1, prepareCalls.get())
    }
}
