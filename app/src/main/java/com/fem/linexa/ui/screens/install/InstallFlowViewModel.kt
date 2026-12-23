package com.fem.linexa.ui.screens.install

import android.net.Uri
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.fem.linexa.core.logging.Logger
import com.fem.linexa.service.distro.LrsCatalogRepository
import com.fem.linexa.domain.distro.DistroManifest
import com.fem.linexa.domain.workspace.access.WorkspaceAccessProfile
import com.fem.linexa.service.installer.InstallCoordinator
import com.fem.linexa.service.installer.InstallFlowState
import com.fem.linexa.service.installer.InstallSelection
import com.fem.linexa.service.installer.InstallStep
import com.fem.linexa.service.installer.InstallSummary
import com.fem.linexa.service.installer.PrepareOutcome
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.util.UUID
import javax.inject.Inject

/**
 * UI/UX — the ONE install-flow ViewModel, replacing 's
 * `AnalyzeViewModel` + `InstallConfirmationViewModel` + `InstallViewModel`.
 *
 * ## Ownership (process-lifecycle rework)
 *
 * The ViewModel is an observer, never an executor. It registers an observer
 * token with [InstallCoordinator] and remembers the flow id it attached to.
 * Two consequences:
 *
 *  - clearing this screen (rotation, navigation, Activity recreation) no
 *    longer calls `cancel()` directly; the coordinator waits briefly for a
 *    reattached observer before abandoning an *uncommitted* flow, and never
 *    abandons a committed install;
 *  - a stale ViewModel cannot cancel a newer operation: [cancel] is routed
 *    through [InstallCoordinator.cancelOwned] with this screen's flow id.
 *
 * A rejected request (another RootFS workflow owns the global slot) is kept in
 * a ViewModel-local [PrepareOutcome.Busy] state. It never overwrites the
 * coordinator's active flow and it never retries automatically.
 */
@HiltViewModel
class InstallFlowViewModel @Inject constructor(
    private val coordinator: InstallCoordinator,
    private val savedStateHandle: SavedStateHandle,
    private val lrsCatalog: LrsCatalogRepository
) : ViewModel() {

    val sourceLabel: String?
    val isLocalFile: Boolean
    val sourceFileName: String?

    /**
     * The catalog entry this flow was opened for, when it came from the picker
     * rather than a local file. The install screen renders its published
     * metadata (build id, description, compatibility, attribution, release
     * notes) so the picker can stay a one-line list.
     */
    var catalogManifest: DistroManifest? = null
        private set

    private val observerToken = "vm-${UUID.randomUUID()}"
    private var ownedFlowId: String? = null

    private val _summarySnapshot = MutableStateFlow<InstallSummary?>(null)
    private val _busy = MutableStateFlow<InstallFlowState.Busy?>(null)

    /**
     * Workspace Permission Profiles,: the profile choice made on the
     * confirmation card.
     *
     * `Recommended` is the initial value for a new Workspace. The choice is
     * mirrored into [SavedStateHandle] so a configuration change keeps it;
     * after process death the flow restarts its analysis from scratch, but the
     * restored choice still applies to the eventual confirm. Only profiles
     * that are offered for new installs can be selected — `Legacy` exists for
     * pre-profile workspaces and is never something the UI assigns silently.
     */
    private val selectedProfile = MutableStateFlow(
        savedStateHandle.get<String>(ARG_ACCESS_PROFILE)
            ?.let(WorkspaceAccessProfile::fromStoredId)
            ?.takeIf { it.offeredForNewInstalls }
            ?: WorkspaceAccessProfile.RECOMMENDED
    )

    /**
     * The wizard stage the user has asked to see. Persisted so a rotation or a
     * process-death restore does not throw the user out of the access step.
     * It is intentionally only a request: [InstallWizardModel.resolveStage]
     * keeps it subordinate to the coordinator's real phase.
     */
    private val requestedStage = MutableStateFlow(
        savedStateHandle.get<String>(ARG_WIZARD_STAGE)
            ?.let { saved -> InstallWizardStage.entries.firstOrNull { it.name == saved } }
            ?: InstallWizardStage.REVIEW
    )

    /**
     * The last real install activity observed. Kept separately from the live
     * coordinator state because `Failed` carries no step/progress, while the
     * dashboard still has to show which stage failed and where the bar stopped.
     */
    private val activity = MutableStateFlow(InstallActivity())

    /**
     * The workspace name, hoisted out of the composable so moving between the
     * review and access stages (or rotating) does not reset an edited value.
     */
    private val workspaceName = MutableStateFlow(
        savedStateHandle.get<String>(ARG_WORKSPACE_NAME).orEmpty()
    )

    /** The selection this ViewModel started, retained for an explicit retry. */
    private var selection: InstallSelection? = null

    private data class InstallActivity(
        val step: InstallStep? = null,
        val progress: Float? = null,
        val entryName: String? = null
    )

    private data class FlowProjection(
        val state: InstallFlowState,
        val snapshot: InstallSummary?,
        val profile: WorkspaceAccessProfile
    )

    val uiState: StateFlow<InstallFlowUiState> =
        combine(
            combine(coordinator.state, _summarySnapshot, _busy, selectedProfile) { state, snapshot, busy, profile ->
                val effective = when {
                    busy != null -> busy
                    ownedFlowId != null && coordinator.flowId() == ownedFlowId -> state
                    // A different flow is active elsewhere: this screen owns
                    // nothing to render. Its Busy card (when rejected) is above.
                    else -> InstallFlowState.Idle
                }
                FlowProjection(effective, snapshot, profile)
            },
            requestedStage,
            activity,
            workspaceName
        ) { projection, requested, lastActivity, name ->
            val base = InstallFlowUiState.from(
                projection.state,
                projection.snapshot,
                projection.profile
            )
            base.copy(
                wizardStage = InstallWizardModel.resolveStage(requested, base.phase),
                lastStep = lastActivity.step,
                lastProgress = lastActivity.progress,
                lastEntryName = lastActivity.entryName,
                workspaceName = name
            )
        }.stateIn(
            scope = viewModelScope,
            started = SharingStarted.Eagerly,
            // Never seed from the shared coordinator: it may belong to another
            // screen's active flow. The combine above publishes only what this
            // ViewModel owns (or its Busy projection). The stage is resolved
            // against IDLE — a restored "access"/"complete" request must not
            // render a stage whose phase this screen has not observed.
            initialValue = InstallFlowUiState.from(
                InstallFlowState.Idle,
                null,
                selectedProfile.value
            ).copy(
                wizardStage = InstallWizardModel.resolveStage(
                    requestedStage.value,
                    InstallFlowPhase.IDLE
                ),
                workspaceName = workspaceName.value
            )
        )

    init {
        // Keep the last REAL activity for the progress dashboard. This is a
        // projection only — the coordinator remains the state machine — and it
        // is guarded by the flow id this ViewModel owns, so another screen's
        // operation can never leak into this one.
        viewModelScope.launch {
            coordinator.state.collect { state ->
                if (ownedFlowId == null || coordinator.flowId() != ownedFlowId) return@collect
                when (state) {
                    is InstallFlowState.Installing -> activity.value = InstallActivity(
                        step = state.step,
                        progress = state.progress,
                        entryName = state.currentEntryName
                    )

                    is InstallFlowState.Completed -> activity.value = InstallActivity(
                        step = InstallStep.VERIFYING,
                        progress = 1f,
                        entryName = null
                    )

                    is InstallFlowState.Ready -> {
                        // Prefill once the analysis knows the stable code. An
                        // edited value is never overwritten.
                        if (workspaceName.value.isBlank()) {
                            setWorkspaceName(state.summary.containerCode)
                        }
                    }

                    else -> Unit
                }
            }
        }

        val distroId = savedStateHandle.get<String>(ARG_DISTRO_ID)
        if (distroId != null) {
            val manifest = lrsCatalog.findById(distroId)
            catalogManifest = manifest
            isLocalFile = false
            sourceFileName = null
            sourceLabel = manifest?.let { InstallSourceLabel.forDistro(it.displayName, it.version) }
            if (manifest != null) {
                if (manifest.enabled) {
                    start(InstallSelection.Distro(manifest))
                } else {
                    Logger.w(TAG, "Distro '$distroId' is locked (not installable) — flow aborted")
                    _summarySnapshot.value = null
                }
            }
        } else {
            val uri = savedStateHandle.get<String>(ARG_URI)
            val name = savedStateHandle.get<String>(ARG_NAME)
            isLocalFile = true
            sourceFileName = name?.takeIf { it.isNotBlank() }
            sourceLabel = InstallSourceLabel.forFile(name)
            if (uri != null) {
                start(
                    InstallSelection.File(
                        uri = Uri.parse(uri),
                        distroName = name ?: "workspace",
                        distroVersion = savedStateHandle.get<String>(ARG_VERSION) ?: "unknown"
                    )
                )
            } else {
                // Opened from the Activity Process Manager: attach to the one
                // active RootFS flow instead of starting a new request.
                ownedFlowId = coordinator.attachObservedFlow(observerToken)
                _busy.value = null
            }
        }
    }

    private fun start(selection: InstallSelection) {
        this.selection = selection
        when (val outcome = coordinator.prepare(selection, observerToken)) {
            is PrepareOutcome.Started -> {
                ownedFlowId = outcome.flowId
                _busy.value = null
                // A NEW flow always begins at review. An Attached flow keeps
                // the stage the (possibly recreated) screen was already on.
                activity.value = InstallActivity()
                setStage(InstallWizardStage.REVIEW)
            }
            is PrepareOutcome.Attached -> {
                ownedFlowId = outcome.flowId
                _busy.value = null
            }
            is PrepareOutcome.Busy -> {
                ownedFlowId = null
                _busy.value = outcome.state
            }
        }
    }

    private fun setStage(stage: InstallWizardStage) {
        requestedStage.value = stage
        savedStateHandle[ARG_WIZARD_STAGE] = stage.name
    }

    private fun setWorkspaceName(name: String) {
        workspaceName.value = name
        savedStateHandle[ARG_WORKSPACE_NAME] = name
    }

    /**
     * Review → access. Deliberately does nothing unless the coordinator has a
     * real, analyzed [InstallFlowState.Ready] summary: Continue can never skip
     * analysis or invent facts. It does not start the install.
     */
    fun continueFromReview() {
        if (ownedFlowId == null || coordinator.flowId() != ownedFlowId) return
        if (coordinator.state.value !is InstallFlowState.Ready) return
        setStage(InstallWizardStage.ACCESS)
    }

    /**
     * Access → review. The flow keeps running in the background: going back is
     * a navigation change, never a new prepare() or a discarded archive.
     */
    fun backToReview() {
        if (ownedFlowId == null || coordinator.flowId() != ownedFlowId) return
        if (coordinator.state.value is InstallFlowState.Installing) return
        setStage(InstallWizardStage.REVIEW)
    }

    /** Records the workspace name edits so they survive stage changes/rotation. */
    fun updateWorkspaceName(name: String) {
        setWorkspaceName(name)
    }

    /**
     * Explicit recovery for a pre-commit failure. The coordinator can start a
     * new flow once it is `Failed`; the same selection is prepared again, which
     * re-validates the archive and re-runs the real pipeline. A post-commit
     * failure is not retried here: it has a persisted Broken workspace and is
     * routed to the diagnostics/recovery surface instead.
     */
    fun retry() {
        val failed = coordinator.state.value as? InstallFlowState.Failed ?: return
        if (failed.workspaceId != null) return
        val request = selection ?: return
        _summarySnapshot.value = null
        activity.value = InstallActivity()
        setStage(InstallWizardStage.REVIEW)
        start(request)
    }

    /**
     * Workspace Permission Profiles,: records the user's profile
     * choice for the confirmation card. Mirrored into [SavedStateHandle] so a
     * rotation keeps it. A profile that is not offered for new installs is
     * ignored rather than persisted (the UI never renders one).
     */
    fun selectProfile(profile: WorkspaceAccessProfile) {
        if (!profile.offeredForNewInstalls) return
        savedStateHandle[ARG_ACCESS_PROFILE] = profile.id
        selectedProfile.value = profile
    }

    /**
     * Commits the install with the (possibly edited) workspace name and the
     * selected access profile, pinning the analyzed summary first so the
     * screen keeps its facts across the synchronous `Ready → Installing` flip.
     */
    fun confirm(workspaceName: String) {
        if (ownedFlowId == null || coordinator.flowId() != ownedFlowId) return
        val trimmed = workspaceName.trim()
        setWorkspaceName(trimmed)
        (coordinator.state.value as? InstallFlowState.Ready)?.let { ready ->
            _summarySnapshot.value = ready.summary
        }
        coordinator.confirm(trimmed, selectedProfile.value)
    }

    /** Explicit cancellation of the flow this screen owns. */
    fun cancel() {
        val flowId = ownedFlowId ?: return
        coordinator.cancelOwned(flowId)
    }

    /**
     * "Use existing download": skips the network transfer and analyzes the
     * validated archive already on disk.
     */
    fun useExistingArchive() {
        if (ownedFlowId == null || coordinator.flowId() != ownedFlowId) return
        coordinator.useExistingArchive()
    }

    /** "Download again": replaces the reusable archive with a fresh transfer. */
    fun downloadAgain() {
        if (ownedFlowId == null || coordinator.flowId() != ownedFlowId) return
        coordinator.downloadAgain()
    }

    override fun onCleared() {
        // Detach, do not cancel. The coordinator decides whether an uncommitted
        // flow has lost its last observer; a committed install is never
        // cancelled because a screen went away.
        coordinator.detach(observerToken)
    }

    companion object {
        private const val TAG = "InstallFlowViewModel"
        const val ARG_DISTRO_ID = "distroId"
        const val ARG_URI = "uri"
        const val ARG_NAME = "name"
        const val ARG_VERSION = "version"
        const val ARG_ACCESS_PROFILE = "accessProfile"
        const val ARG_WIZARD_STAGE = "installWizardStage"
        const val ARG_WORKSPACE_NAME = "installWorkspaceName"
    }
}
