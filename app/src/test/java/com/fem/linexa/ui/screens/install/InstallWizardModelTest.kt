package com.fem.linexa.ui.screens.install

import com.fem.linexa.service.installer.InstallFlowState
import com.fem.linexa.service.installer.InstallStep
import com.fem.linexa.service.installer.InstallSummary
import com.fem.linexa.service.installer.RootFsProbe
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The wizard's presentation rules, tested on the JVM.
 *
 * Two properties matter more than the rest and are pinned first:
 * finishing analysis must never advance the user past review on its own, and
 * the completion stage must be unreachable before the coordinator reports
 * [InstallFlowState.Completed]. Everything else here maps the six real
 * pipeline steps onto dashboard rows without inventing ones that did not run.
 */
class InstallWizardModelTest {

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
        overwritesExisting = false
    )

    private fun state(
        phase: InstallFlowPhase,
        summary: InstallSummary? = null,
        failedWorkspaceId: String? = null
    ) = InstallFlowUiState(
        phase = phase,
        summary = summary,
        failedWorkspaceId = failedWorkspaceId
    )

    // ── Stage resolution ──────────────────────────────────────────────────

    @Test
    fun analysisFinishingDoesNotAdvancePastReviewByItself() {
        // The coordinator reports CONFIRM as soon as the archive is analyzed.
        // That is still stage 1 until the user taps Continue.
        assertEquals(
            InstallWizardStage.REVIEW,
            InstallWizardModel.resolveStage(InstallWizardStage.REVIEW, InstallFlowPhase.CONFIRM)
        )
    }

    @Test
    fun onlyAnExplicitAccessRequestShowsTheAccessStage() {
        assertEquals(
            InstallWizardStage.ACCESS,
            InstallWizardModel.resolveStage(InstallWizardStage.ACCESS, InstallFlowPhase.CONFIRM)
        )
    }

    @Test
    fun anUnanalyzedFlowCannotBeShownInAccessEvenWhenRequested() {
        // A restored SavedStateHandle could hold ACCESS while the flow is still
        // analyzing; the ready phase must win, not the request.
        listOf(
            InstallFlowPhase.IDLE,
            InstallFlowPhase.ANALYZING,
            InstallFlowPhase.REUSE,
            InstallFlowPhase.BUSY
        ).forEach { phase ->
            assertEquals(
                "$phase is review-stage work",
                InstallWizardStage.REVIEW,
                InstallWizardModel.resolveStage(InstallWizardStage.ACCESS, phase)
            )
        }
    }

    @Test
    fun anInstallingFlowIsAlwaysShownInstalling() {
        listOf(InstallWizardStage.REVIEW, InstallWizardStage.ACCESS, InstallWizardStage.COMPLETE)
            .forEach { requested ->
                assertEquals(
                    InstallWizardStage.INSTALLING,
                    InstallWizardModel.resolveStage(requested, InstallFlowPhase.INSTALLING)
                )
            }
    }

    @Test
    fun completionIsOnlyReachableFromTheCompletedPhase() {
        assertEquals(
            InstallWizardStage.COMPLETE,
            InstallWizardModel.resolveStage(InstallWizardStage.COMPLETE, InstallFlowPhase.COMPLETED)
        )
        // Requesting completion while the real flow is anywhere else must fall
        // back to the phase's stage. Nothing may fake a finished install.
        listOf(
            InstallFlowPhase.IDLE to InstallWizardStage.REVIEW,
            InstallFlowPhase.ANALYZING to InstallWizardStage.REVIEW,
            InstallFlowPhase.REUSE to InstallWizardStage.REVIEW,
            InstallFlowPhase.CONFIRM to InstallWizardStage.REVIEW,
            InstallFlowPhase.INSTALLING to InstallWizardStage.INSTALLING,
            InstallFlowPhase.FAILED to InstallWizardStage.INSTALLING,
            InstallFlowPhase.BUSY to InstallWizardStage.REVIEW
        ).forEach { (phase, expected) ->
            assertEquals(
                "$phase must not render completion",
                expected,
                InstallWizardModel.resolveStage(InstallWizardStage.COMPLETE, phase)
            )
        }
    }

    @Test
    fun aFailureKeepsTheProgressStageSoRecoveryStaysVisible() {
        assertEquals(
            InstallWizardStage.INSTALLING,
            InstallWizardModel.resolveStage(InstallWizardStage.REVIEW, InstallFlowPhase.FAILED)
        )
    }

    @Test
    fun fourStagesAreNumberedOneThroughFour() {
        assertEquals(4, InstallWizardModel.STAGE_COUNT)
        InstallWizardStage.entries.forEachIndexed { index, stage ->
            assertEquals(index + 1, InstallWizardModel.stageNumber(stage))
        }
    }

    // ── Review gating ─────────────────────────────────────────────────────

    @Test
    fun reviewOnlyContinuesWithRealAnalyzedFacts() {
        assertFalse(InstallWizardModel.canContinueFromReview(state(InstallFlowPhase.ANALYZING)))
        assertFalse(
            "CONFIRM without facts must not continue",
            InstallWizardModel.canContinueFromReview(state(InstallFlowPhase.CONFIRM))
        )
        assertTrue(InstallWizardModel.canContinueFromReview(state(InstallFlowPhase.CONFIRM, summary())))
        assertFalse(
            "an active install is past review",
            InstallWizardModel.canContinueFromReview(state(InstallFlowPhase.INSTALLING, summary()))
        )
    }

    @Test
    fun aPreCommitFailureOffersRetryButAPostCommitOneDoesNot() {
        assertTrue(InstallWizardModel.canRetry(state(InstallFlowPhase.FAILED)))
        assertFalse(
            "a persisted Broken workspace is recovered through diagnostics",
            InstallWizardModel.canRetry(state(InstallFlowPhase.FAILED, failedWorkspaceId = "ws-9"))
        )
        assertFalse(InstallWizardModel.canRetry(state(InstallFlowPhase.CONFIRM, summary())))
        assertFalse(InstallWizardModel.canRetry(state(InstallFlowPhase.COMPLETED)))
    }

    // ── Readiness ─────────────────────────────────────────────────────────

    @Test
    fun readinessMirrorsTheRealPhase() {
        assertEquals(InstallReadiness.IDLE, InstallWizardModel.readinessOf(state(InstallFlowPhase.IDLE)))
        assertEquals(InstallReadiness.ANALYZING, InstallWizardModel.readinessOf(state(InstallFlowPhase.ANALYZING)))
        assertEquals(InstallReadiness.REUSE, InstallWizardModel.readinessOf(state(InstallFlowPhase.REUSE)))
        assertEquals(InstallReadiness.READY, InstallWizardModel.readinessOf(state(InstallFlowPhase.CONFIRM, summary())))
        assertEquals(InstallReadiness.INSTALLING, InstallWizardModel.readinessOf(state(InstallFlowPhase.INSTALLING, summary())))
        assertEquals(InstallReadiness.COMPLETE, InstallWizardModel.readinessOf(state(InstallFlowPhase.COMPLETED, summary())))
        assertEquals(InstallReadiness.FAILED, InstallWizardModel.readinessOf(state(InstallFlowPhase.FAILED)))
        assertEquals(InstallReadiness.BUSY, InstallWizardModel.readinessOf(state(InstallFlowPhase.BUSY)))
    }

    // ── Pipeline rows ─────────────────────────────────────────────────────

    @Test
    fun everyRealStepAppearsInOrder() {
        val steps = InstallWizardModel.pipelineStages(currentStep = null).map { it.step }
        assertEquals(
            listOf(
                InstallStep.DOWNLOADING,
                InstallStep.ANALYZING,
                InstallStep.EXTRACTING,
                InstallStep.FIXING,
                InstallStep.FINALIZING,
                InstallStep.VERIFYING
            ),
            steps
        )
    }

    @Test
    fun theCurrentStepIsActiveAndEarlierStepsAreDone() {
        val rows = InstallWizardModel.pipelineStages(currentStep = InstallStep.EXTRACTING)
        assertEquals(PipelineStageStatus.DONE, rows.first { it.step == InstallStep.DOWNLOADING }.status)
        assertEquals(PipelineStageStatus.DONE, rows.first { it.step == InstallStep.ANALYZING }.status)
        assertEquals(PipelineStageStatus.ACTIVE, rows.first { it.step == InstallStep.EXTRACTING }.status)
        assertEquals(PipelineStageStatus.WAITING, rows.first { it.step == InstallStep.FIXING }.status)
        assertEquals(PipelineStageStatus.WAITING, rows.first { it.step == InstallStep.VERIFYING }.status)
    }

    @Test
    fun aFailureMarksTheLastObservedStep() {
        val rows = InstallWizardModel.pipelineStages(
            currentStep = null,
            lastKnownStep = InstallStep.FIXING,
            failed = true
        )
        assertEquals(PipelineStageStatus.FAILED, rows.first { it.step == InstallStep.FIXING }.status)
        assertEquals(PipelineStageStatus.DONE, rows.first { it.step == InstallStep.EXTRACTING }.status)
    }

    @Test
    fun aFailureWithNoObservedStepInventsNoFailedRow() {
        // The coordinator's Failed carries no step. Rather than guessing that
        // the first row failed, the dashboard stays neutral.
        val rows = InstallWizardModel.pipelineStages(
            currentStep = null,
            lastKnownStep = null,
            failed = true
        )
        assertTrue(rows.all { it.status == PipelineStageStatus.WAITING })
    }

    @Test
    fun aLocalOrReusedArchiveHasNoDownloadRow() {
        // Those flows never transfer bytes, so a "Download done" row would
        // claim work that did not happen.
        val local = InstallWizardModel.pipelineStages(
            currentStep = InstallStep.ANALYZING,
            includeDownload = false
        )
        assertTrue(local.none { it.step == InstallStep.DOWNLOADING })
        assertEquals(InstallStep.ANALYZING, local.first().step)
    }

    @Test
    fun aDownloadFailureInAReusedPipelineIsNotMislabelled() {
        val rows = InstallWizardModel.pipelineStages(
            currentStep = InstallStep.DOWNLOADING,
            lastKnownStep = null,
            failed = true,
            includeDownload = false
        )
        assertTrue(rows.none { it.status == PipelineStageStatus.FAILED })
    }

    @Test
    fun completionMarksEveryRenderedRowDone() {
        val rows = InstallWizardModel.pipelineStages(
            currentStep = null,
            complete = true,
            includeDownload = false
        )
        assertTrue(rows.isNotEmpty())
        assertTrue(rows.all { it.status == PipelineStageStatus.DONE })
    }
}
