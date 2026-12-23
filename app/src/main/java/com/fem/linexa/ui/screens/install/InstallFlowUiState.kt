package com.fem.linexa.ui.screens.install

import com.fem.linexa.domain.workspace.access.WorkspaceAccessProfile
import com.fem.linexa.service.installer.InstallFlowState
import com.fem.linexa.service.installer.InstallStep
import com.fem.linexa.service.installer.InstallSummary
import com.fem.linexa.service.installer.ReusableArchive

/**
 * UI/UX — the single-screen install flow's presentation state.
 *
 * The installation *logic* still lives entirely in
 * [com.fem.linexa.service.installer.InstallCoordinator]; this is the pure
 * mapping from that state machine onto what the one screen renders. It exists
 * as a separate, Compose-free type for two reasons:
 *
 *  1. split the flow across three nav destinations so each screen could
 *  read one state. collapses them into one screen, which therefore
 *     has to render *every* state — a mapping worth testing on the JVM rather
 *     than asserting by eye inside a composable.
 *  2. [InstallFlowState.Installing] deliberately carries no [InstallSummary]
 *     (the coordinator flips `Ready → Installing` synchronously at confirm,
 * ). The facts the Root Filesystem card shows must survive that
 *     flip, so they come from a snapshot taken at confirm time. Making that
 *     an explicit parameter of a pure function is what makes "the card keeps
 *     its facts while installing" a testable property instead of a hope.
 */
enum class InstallFlowPhase {
    /** Nothing prepared (also the post-cancel state). */
    IDLE,

    /** Download/analysis running — facts not known yet. */
    ANALYZING,

    /** A validated archive from an earlier download is waiting for a choice. */
    REUSE,

    /** Analysis finished: facts + the confirm action are on screen. */
    CONFIRM,

    /** Committed: real extraction/fixup/finalize progress. */
    INSTALLING,

    /** Terminal success. */
    COMPLETED,

    /** Terminal failure. */
    FAILED,

    /**
     * Another RootFS workflow owns the global slot. This screen is a read-only
     * explanation; leaving it is always allowed.
     */
    BUSY
}

data class InstallFlowUiState(
    val phase: InstallFlowPhase,
    /**
     * The analyzed facts, when they are known. Null while [ANALYZING] (nothing
     * has been read yet) and — only after a process death mid-install — while
     * [INSTALLING], which is why the screen must render that card's absence
     * rather than assume it.
     */
    val summary: InstallSummary? = null,
    /** Populated only in [InstallFlowPhase.REUSE]. */
    val reusableArchive: ReusableArchive? = null,
    val step: InstallStep? = null,
    val progress: Float? = null,
    val currentEntryName: String? = null,
    val failureReason: String? = null,
    /**
     * Non-null when the failure happened *after* the workspace row was created:
     * a `Broken` record exists, so the screen hands off to the existing
     * workspace diagnostics route instead of showing the reason in place.
     */
    val failedWorkspaceId: String? = null,
    val completedWorkspaceId: String? = null,
    /** Populated only in [InstallFlowPhase.BUSY]. */
    val busyReason: String? = null,
    val busyTitle: String? = null,
    val busyPhase: String? = null,
    /**
     * Workspace Permission Profiles,: the access profile the user
     * chose on the confirmation card. [WorkspaceAccessProfile.RECOMMENDED] is
     * the initial value for every new Workspace; it is carried through
     * [com.fem.linexa.service.installer.InstallCoordinator.confirm] and
     * persisted in the same row insert as the rest of the workspace metadata.
     */
    val selectedProfile: WorkspaceAccessProfile = WorkspaceAccessProfile.RECOMMENDED,
    /**
     * The wizard stage the screen is showing. The ViewModel resolves this
     * through [InstallWizardModel.resolveStage] so a requested stage can never
     * skip the coordinator's real phase (review cannot be skipped while
     * analysis is still running, and completion cannot appear before
     * [InstallFlowState.Completed]).
     */
    val wizardStage: InstallWizardStage = InstallWizardStage.REVIEW,
    /**
     * Last pipeline step observed while [phase] was installing. The
     * coordinator's `Failed` state carries no step, so the dashboard needs
     * this to point at the stage that actually failed.
     */
    val lastStep: InstallStep? = null,
    /** Last real overall fraction observed before a failure, if any. */
    val lastProgress: Float? = null,
    /** Last real archive entry reported while extracting, if any. */
    val lastEntryName: String? = null,
    /** The editable workspace name, kept across wizard stages. */
    val workspaceName: String = ""
) {
    /**
     * True while cancellation is both meaningful and safe at this instant.
     *
     * Verification is the atomic post-extraction consistency boundary: the
     * flow is still active, but it is not interruptible. [isActive] remains
     * true so Back is still intercepted and explains why.
     */
    val cancellable: Boolean
        get() = phase == InstallFlowPhase.ANALYZING ||
            phase == InstallFlowPhase.REUSE ||
            phase == InstallFlowPhase.CONFIRM ||
            // extraction is cancellable end-to-end.
            (phase == InstallFlowPhase.INSTALLING && !criticalSection)

    /** The post-extraction verification/commit boundary — never interrupted. */
    val criticalSection: Boolean
        get() = phase == InstallFlowPhase.INSTALLING && step == InstallStep.VERIFYING

    /** True while a RootFS operation owns this screen and Back must be guarded. */
    val isActive: Boolean
        get() = phase == InstallFlowPhase.ANALYZING ||
            phase == InstallFlowPhase.REUSE ||
            phase == InstallFlowPhase.CONFIRM ||
            phase == InstallFlowPhase.INSTALLING

    /** True when leaving needs no confirmation (nothing active is owned here). */
    val leavesImmediately: Boolean
        get() = !isActive

    /** True when the failure has no workspace row and must be shown on this screen. */
    val showsFailureInPlace: Boolean
        get() = phase == InstallFlowPhase.FAILED && failedWorkspaceId == null

    companion object {
        fun from(
            state: InstallFlowState,
            snapshot: InstallSummary?,
            selectedProfile: WorkspaceAccessProfile = WorkspaceAccessProfile.RECOMMENDED
        ): InstallFlowUiState =
            when (state) {
                is InstallFlowState.Idle -> InstallFlowUiState(
                    phase = InstallFlowPhase.IDLE,
                    selectedProfile = selectedProfile
                )

                is InstallFlowState.Preparing -> InstallFlowUiState(
                    phase = InstallFlowPhase.ANALYZING,
                    step = state.step,
                    progress = state.progress,
                    currentEntryName = state.currentEntryName,
                    selectedProfile = selectedProfile
                )

                is InstallFlowState.ReuseAvailable -> InstallFlowUiState(
                    phase = InstallFlowPhase.REUSE,
                    reusableArchive = state.archive,
                    selectedProfile = selectedProfile
                )

                is InstallFlowState.Ready -> InstallFlowUiState(
                    phase = InstallFlowPhase.CONFIRM,
                    // Straight from the live state, never the snapshot: this is
                    // the authoritative analysis result.
                    summary = state.summary,
                    selectedProfile = selectedProfile
                )

                is InstallFlowState.Installing -> InstallFlowUiState(
                    phase = InstallFlowPhase.INSTALLING,
                    summary = snapshot,
                    step = state.step,
                    progress = state.progress,
                    currentEntryName = state.currentEntryName,
                    selectedProfile = selectedProfile
                )

                is InstallFlowState.Completed -> InstallFlowUiState(
                    phase = InstallFlowPhase.COMPLETED,
                    summary = snapshot,
                    completedWorkspaceId = state.workspaceId,
                    selectedProfile = selectedProfile
                )

                is InstallFlowState.Failed -> InstallFlowUiState(
                    phase = InstallFlowPhase.FAILED,
                    summary = snapshot,
                    failureReason = state.reason,
                    failedWorkspaceId = state.workspaceId,
                    selectedProfile = selectedProfile
                )

                is InstallFlowState.Busy -> InstallFlowUiState(
                    phase = InstallFlowPhase.BUSY,
                    busyReason = state.reason,
                    busyTitle = state.activeTitle,
                    busyPhase = state.activePhase,
                    selectedProfile = selectedProfile
                )
            }
    }
}

/**
 * UI/UX — how the Root Filesystem card names its source *before*
 * analysis has produced any facts.
 *
 * Pure so it is JVM-testable, and deliberately returning null rather than a
 * hardcoded English fallback: the caller substitutes a string resource, so a
 * missing label is localized like everything else on the screen.
 */
object InstallSourceLabel {

    /** A catalog distro: display name plus its pinned version, when useful. */
    fun forDistro(displayName: String, version: String?): String? {
        val name = displayName.trim()
        if (name.isEmpty()) return null
        val v = version?.trim().orEmpty()
        return if (v.isEmpty() || name.contains(v, ignoreCase = true)) name else "$name $v"
    }

    /**
     * A user-picked archive. [derivedName] is what Home derived from the
     * document's display name (extension already stripped); blank/unknown
     * values yield null so the screen shows its own generic label.
     */
    fun forFile(derivedName: String?): String? {
        val name = derivedName?.trim().orEmpty()
        if (name.isEmpty() || name.equals("workspace", ignoreCase = true)) return null
        return name
    }
}
