package com.fem.linexa.ui.screens.install

import androidx.lifecycle.SavedStateHandle
import com.fem.linexa.domain.workspace.access.WorkspaceAccessProfile
import com.fem.linexa.service.distro.LrsCatalogRepository
import com.fem.linexa.service.installer.InstallCoordinator
import com.fem.linexa.service.installer.InstallFlowState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.mockito.Mockito

/**
 * Workspace Permission Profiles, — the profile choice in
 * [InstallFlowViewModel].
 *
 * The card is rendered from [InstallFlowUiState]; this test covers the other
 * half of the contract: `Recommended` is the initial value, the user's choice
 * is mirrored into [SavedStateHandle] so a configuration change keeps it, and
 * `Legacy` can never be selected through the UI.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class InstallFlowViewModelProfileTest {

    private val dispatcher = StandardTestDispatcher()
    private lateinit var coordinator: InstallCoordinator
    private lateinit var catalog: LrsCatalogRepository

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        coordinator = Mockito.mock(InstallCoordinator::class.java)
        Mockito.`when`(coordinator.state)
            .thenReturn(MutableStateFlow<InstallFlowState>(InstallFlowState.Idle))
        Mockito.`when`(coordinator.flowId()).thenReturn(null)
        catalog = Mockito.mock(LrsCatalogRepository::class.java)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun aNewFlowStartsWithRecommended() {
        val viewModel = InstallFlowViewModel(coordinator, SavedStateHandle(), catalog)

        assertEquals(
            WorkspaceAccessProfile.RECOMMENDED,
            viewModel.uiState.value.selectedProfile
        )
    }

    @Test
    fun theSelectionIsMirroredAndSurvivesRecreation() {
        val handle = SavedStateHandle()
        val viewModel = InstallFlowViewModel(coordinator, handle, catalog)

        viewModel.selectProfile(WorkspaceAccessProfile.EXTENDED)
        dispatcher.scheduler.advanceUntilIdle()

        assertEquals(
            "extended",
            handle.get<String>(InstallFlowViewModel.ARG_ACCESS_PROFILE)
        )
        assertEquals(
            WorkspaceAccessProfile.EXTENDED,
            viewModel.uiState.value.selectedProfile
        )

        // A configuration change keeps the SavedStateHandle and builds a new
        // ViewModel: the restored choice still applies to the eventual confirm.
        val recreated = InstallFlowViewModel(coordinator, handle, catalog)
        assertEquals(
            WorkspaceAccessProfile.EXTENDED,
            recreated.uiState.value.selectedProfile
        )
    }

    @Test
    fun legacyCanNeverBeSelectedFromTheInstallUi() {
        val handle = SavedStateHandle()
        val viewModel = InstallFlowViewModel(coordinator, handle, catalog)

        viewModel.selectProfile(WorkspaceAccessProfile.LEGACY)

        assertEquals(
            WorkspaceAccessProfile.RECOMMENDED,
            viewModel.uiState.value.selectedProfile
        )
        assertNull(handle.get<String>(InstallFlowViewModel.ARG_ACCESS_PROFILE))
    }

    @Test
    fun anUnknownOrLegacyStoredChoiceFallsBackToRecommended() {
        listOf("legacy", "future-profile", "").forEach { stored ->
            val viewModel = InstallFlowViewModel(
                coordinator,
                SavedStateHandle(mapOf(InstallFlowViewModel.ARG_ACCESS_PROFILE to stored)),
                catalog
            )

            assertEquals(
                "stored '$stored' must not become a new install profile",
                WorkspaceAccessProfile.RECOMMENDED,
                viewModel.uiState.value.selectedProfile
            )
        }
    }
}
