package com.fem.linexa.ui.screens.install

import com.fem.linexa.service.installer.InstallStep

/**
 * The four user-visible stages of the RootFS wizard.
 *
 * [REVIEW] and [ACCESS] are pre-commit stages; nothing is extracted until the
 * user confirms from [ACCESS]. [INSTALLING] and [COMPLETE] mirror the
 * coordinator's committed flow, and [COMPLETE] is only ever reachable from
 * [com.fem.linexa.service.installer.InstallFlowState.Completed] — a state the
 * coordinator emits after the workspace has been finalized and verified.
 */
enum class InstallWizardStage {
    REVIEW,
    ACCESS,
    INSTALLING,
    COMPLETE
}

/** What the review stage's readiness summary says, derived from the live flow. */
enum class InstallReadiness {
    IDLE,
    ANALYZING,
    REUSE,
    READY,
    INSTALLING,
    COMPLETE,
    FAILED,
    BUSY
}

/** One row of the install pipeline dashboard. */
enum class PipelineStageStatus {
    WAITING,
    ACTIVE,
    DONE,
    FAILED
}

data class PipelineStageUi(
    val step: InstallStep,
    val status: PipelineStageStatus
)

/**
 * Pure presentation rules for the RootFS wizard.
 *
 * The coordinator remains the only state machine; this object only decides
 * which wizard stage a live [InstallFlowPhase] may be shown in, and how the
 * six real pipeline steps map onto waiting/active/done/failed rows. Keeping
 * these rules Compose-free makes the two safety properties testable:
 *
 *  - finishing analysis never silently advances the user past review;
 *  - the completion stage is unreachable before [InstallFlowPhase.COMPLETED].
 */
object InstallWizardModel {

    const val STAGE_COUNT: Int = 4

    fun stageNumber(stage: InstallWizardStage): Int = stage.ordinal + 1

    /**
     * Resolves the stage to render from the user's requested stage and the
     * authoritative flow phase.
     *
     * The requested stage is intentionally subordinate to the phase:
     * `CONFIRM` (analysis finished) still renders [REVIEW] until the user taps
     * Continue, and `INSTALLING`/`COMPLETED` can never be shown before the
     * coordinator actually reaches them. `FAILED` keeps the progress stage so
     * the failed pipeline and its recovery action stay visible.
     */
    fun resolveStage(
        requested: InstallWizardStage,
        phase: InstallFlowPhase
    ): InstallWizardStage = when (phase) {
        InstallFlowPhase.COMPLETED -> InstallWizardStage.COMPLETE
        InstallFlowPhase.INSTALLING, InstallFlowPhase.FAILED -> InstallWizardStage.INSTALLING
        InstallFlowPhase.CONFIRM ->
            if (requested == InstallWizardStage.ACCESS) InstallWizardStage.ACCESS
            else InstallWizardStage.REVIEW
        // Analysis and archive reuse are review-stage work. The flow keeps
        // running when the user goes Back to review from access.
        InstallFlowPhase.IDLE,
        InstallFlowPhase.ANALYZING,
        InstallFlowPhase.REUSE,
        InstallFlowPhase.BUSY -> InstallWizardStage.REVIEW
    }

    /** True only when the analyzed facts exist and the user may move on. */
    fun canContinueFromReview(state: InstallFlowUiState): Boolean =
        state.phase == InstallFlowPhase.CONFIRM && state.summary != null

    /** A pre-commit failure can be retried without a persisted workspace row. */
    fun canRetry(state: InstallFlowUiState): Boolean =
        state.phase == InstallFlowPhase.FAILED && state.failedWorkspaceId == null

    fun readinessOf(state: InstallFlowUiState): InstallReadiness = when (state.phase) {
        InstallFlowPhase.IDLE -> InstallReadiness.IDLE
        InstallFlowPhase.ANALYZING -> InstallReadiness.ANALYZING
        InstallFlowPhase.REUSE -> InstallReadiness.REUSE
        InstallFlowPhase.CONFIRM ->
            if (state.summary != null) InstallReadiness.READY else InstallReadiness.ANALYZING
        InstallFlowPhase.INSTALLING -> InstallReadiness.INSTALLING
        InstallFlowPhase.COMPLETED -> InstallReadiness.COMPLETE
        InstallFlowPhase.FAILED -> InstallReadiness.FAILED
        InstallFlowPhase.BUSY -> InstallReadiness.BUSY
    }

    /**
     * Maps the real coordinator pipeline onto dashboard rows.
     *
     * [includeDownload] is false for a local archive and for a reused
     * completed archive: those flows never transfer bytes, so showing a
     * completed "Download" row would claim work that did not happen.
     *
     * [lastKnownStep] is the last step observed before a failure. The
     * coordinator's `Failed` state deliberately carries no step, so without it
     * the dashboard could not point at the stage that failed.
     */
    fun pipelineStages(
        currentStep: InstallStep?,
        lastKnownStep: InstallStep? = null,
        failed: Boolean = false,
        complete: Boolean = false,
        includeDownload: Boolean = true
    ): List<PipelineStageUi> {
        val steps = buildList {
            if (includeDownload) add(InstallStep.DOWNLOADING)
            add(InstallStep.ANALYZING)
            add(InstallStep.EXTRACTING)
            add(InstallStep.FIXING)
            add(InstallStep.FINALIZING)
            add(InstallStep.VERIFYING)
        }
        if (complete) return steps.map { PipelineStageUi(it, PipelineStageStatus.DONE) }

        val effective = lastKnownStep ?: currentStep
        // A download-only step is not part of a local/reused pipeline. Do not
        // invent a later stage as failed when the pipeline never reported one.
        if (failed && effective == null) {
            return steps.map { PipelineStageUi(it, PipelineStageStatus.WAITING) }
        }
        val activeIndex = effective?.let { step ->
            val index = steps.indexOf(step)
            if (index >= 0) index else if (failed) -1 else 0
        } ?: -1

        return steps.mapIndexed { index, step ->
            val status = when {
                activeIndex < 0 -> PipelineStageStatus.WAITING
                index < activeIndex -> PipelineStageStatus.DONE
                index == activeIndex ->
                    if (failed) PipelineStageStatus.FAILED else PipelineStageStatus.ACTIVE
                else -> PipelineStageStatus.WAITING
            }
            PipelineStageUi(step, status)
        }
    }
}
