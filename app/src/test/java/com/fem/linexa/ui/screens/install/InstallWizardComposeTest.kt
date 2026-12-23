package com.fem.linexa.ui.screens.install

import android.app.Application
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.fem.linexa.domain.workspace.access.WorkspaceAccessProfile
import com.fem.linexa.service.installer.InstallStep
import com.fem.linexa.service.installer.InstallSummary
import com.fem.linexa.service.installer.ReusableArchive
import com.fem.linexa.service.installer.RootFsProbe
import com.fem.linexa.ui.theme.LinexaTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * The four-stage RootFS wizard, rendered with real coordinator projections.
 *
 * These tests exercise the stage bodies and the fixed action bar directly —
 * the same composables `InstallFlowScreen` renders — so they cover the
 * user-visible promises without a coordinator:
 *
 *  - Continue waits for analyzed facts and never installs;
 *  - the access stage shows the real profile/permission policy and Back is a
 *    stage change, not a new prepare;
 *  - the progress dashboard prints only real fractions and real steps;
 *  - completion is rendered only for a `COMPLETED` projection, and its primary
 *    action carries the installed workspace id;
 *  - an existing archive leads with Install, not Download again;
 *  - RTL and a large font scale keep the controls present and tappable.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], application = Application::class)
class InstallWizardComposeTest {

    @get:Rule
    val composeRule = createComposeRule()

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

    private fun archive() = ReusableArchive(
        identity = "identity-1",
        distroLabel = "Debian 12",
        version = "12",
        fileName = "debian-12-rootfs.tar.gz",
        bytes = 120L * 1024 * 1024,
        verified = true,
        completedAtMillis = 1_700_000_000_000L
    )

    private fun state(
        phase: InstallFlowPhase,
        stage: InstallWizardStage,
        summary: InstallSummary? = null,
        step: InstallStep? = null,
        progress: Float? = null,
        currentEntryName: String? = null,
        failureReason: String? = null,
        failedWorkspaceId: String? = null,
        completedWorkspaceId: String? = null,
        reusableArchive: ReusableArchive? = null,
        profile: WorkspaceAccessProfile = WorkspaceAccessProfile.RECOMMENDED,
        workspaceName: String = "debian-12"
    ) = InstallFlowUiState(
        phase = phase,
        summary = summary,
        step = step,
        progress = progress,
        currentEntryName = currentEntryName,
        failureReason = failureReason,
        failedWorkspaceId = failedWorkspaceId,
        completedWorkspaceId = completedWorkspaceId,
        reusableArchive = reusableArchive,
        selectedProfile = profile,
        wizardStage = stage,
        lastStep = step,
        lastProgress = progress,
        workspaceName = workspaceName
    )

    private class Counters {
        var continues = 0
        var backs = 0
        var confirms = 0
        var uses = 0
        var redownloads = 0
        var retries = 0
        var opens = 0
        var finishes = 0
        var leaves = 0
        var openedWorkspace: String? = null
        var profile: WorkspaceAccessProfile? = null
        var name: String? = null
    }

    private fun setWizard(
        state: InstallFlowUiState,
        dark: Boolean = false,
        rtl: Boolean = false,
        fontScale: Float = 1f,
        isLocalFile: Boolean = false,
        pauseClock: Boolean = false
    ): Counters {
        val counters = Counters()
        if (pauseClock) composeRule.mainClock.autoAdvance = false
        composeRule.setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(
                LocalLayoutDirection provides if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr,
                LocalDensity provides Density(density.density, fontScale)
            ) {
                LinexaTheme(darkTheme = dark) {
                    Column(modifier = Modifier.fillMaxSize()) {
                        InstallNavHeader(
                            state = state,
                            onBack = {},
                            onClose = {}
                        )
                        InstallWizardStageContent(
                            state = state,
                            stage = state.wizardStage,
                            sourceLabel = "Debian 13",
                            isLocalFile = isLocalFile,
                            catalogManifest = null,
                            onWorkspaceNameChange = { counters.name = it },
                            onProfileChange = { counters.profile = it },
                            modifier = Modifier.weight(1f)
                        )
                        InstallWizardActions(
                            state = state,
                            onContinue = { counters.continues++ },
                            onBackToReview = { counters.backs++ },
                            onConfirm = { counters.confirms++ },
                            onUseExisting = { counters.uses++ },
                            onDownloadAgain = { counters.redownloads++ },
                            onRetry = { counters.retries++ },
                            onOpenWorkspace = {
                                counters.opens++
                                counters.openedWorkspace = it
                            },
                            onFinish = { counters.finishes++ },
                            onRequestLeave = { counters.leaves++ }
                        )
                    }
                }
            }
        }
        if (pauseClock) composeRule.mainClock.advanceTimeBy(1_000)
        return counters
    }

    // ── Stage 1 — review ──────────────────────────────────────────────────

    @Test
    fun reviewShowsTheSelectedSourceAndWaitsForRealFacts() {
        setWizard(
            state(
                phase = InstallFlowPhase.IDLE,
                stage = InstallWizardStage.REVIEW
            )
        )

        composeRule.onNodeWithText("Review installation").assertExists()
        composeRule.onNodeWithText("Debian 13").assertExists()
        composeRule.onNodeWithText("Readiness").assertExists()
        composeRule.onNodeWithText("Continue").assertExists().assertIsNotEnabled()
    }

    @Test
    fun reviewContinueIsEnabledByAnalyzedFactsAndNeverInstalls() {
        val counters = setWizard(
            state(
                phase = InstallFlowPhase.CONFIRM,
                stage = InstallWizardStage.REVIEW,
                summary = summary()
            )
        )

        // The facts card names the distro in its header and in its fact row.
        assertTrue(
            composeRule.onAllNodesWithText("Debian 12").fetchSemanticsNodes().isNotEmpty()
        )
        composeRule.onNodeWithText("Continue").assertIsEnabled().performClick()

        assertEquals(1, counters.continues)
        assertEquals("Continue must never commit the install", 0, counters.confirms)
    }

    @Test
    fun readinessUsesTheRealStorageAndIntegrityFacts() {
        setWizard(
            state(
                phase = InstallFlowPhase.CONFIRM,
                stage = InstallWizardStage.REVIEW,
                summary = summary()
            )
        )

        // summary.availableBytes = 8 GiB and requiredFreeBytes < available.
        composeRule.onNodeWithText("Enough free space (8.0 GB available)").assertExists()
        composeRule.onNodeWithText(
            "No checksum published; archive structure and size were validated"
        ).assertExists()
    }

    @Test
    fun anExistingArchiveLeadsWithInstallAndKeepsDownloadAgainSecondary() {
        val counters = setWizard(
            state(
                phase = InstallFlowPhase.REUSE,
                stage = InstallWizardStage.REVIEW,
                reusableArchive = archive()
            )
        )

        composeRule.onNodeWithText("Debian 12 RootFS has already been downloaded").assertExists()
        composeRule.onNodeWithText("debian-12-rootfs.tar.gz").assertExists()
        composeRule.onNodeWithText("Install from this archive").assertIsEnabled().performClick()
        assertEquals(1, counters.uses)

        composeRule.onNodeWithText("Download again").performClick()
        assertEquals(1, counters.redownloads)
    }

    // ── Stage 2 — access ──────────────────────────────────────────────────

    @Test
    fun accessShowsTheSelectedProfileAndItsRealStartingPermissions() {
        val counters = setWizard(
            state(
                phase = InstallFlowPhase.CONFIRM,
                stage = InstallWizardStage.ACCESS,
                summary = summary(),
                profile = WorkspaceAccessProfile.RECOMMENDED
            )
        )

        composeRule.onNodeWithText("Access and configuration").assertExists()
        composeRule.onNodeWithText("Recommended").assertExists()
        composeRule.onNodeWithText("Workspace name").assertExists()
        // profileDefaults(RECOMMENDED): audio on, root emulation off.
        composeRule.onNodeWithText("Audio").assertExists()
        composeRule.onNodeWithText("Root emulation").assertExists()
        composeRule.onNodeWithText("Custom bind mounts").assertExists()

        composeRule.onNodeWithText("Confirm install").assertIsEnabled().performClick()
        assertEquals(1, counters.confirms)
    }

    @Test
    fun accessBackIsAStageChangeRatherThanANewInstall() {
        val counters = setWizard(
            state(
                phase = InstallFlowPhase.CONFIRM,
                stage = InstallWizardStage.ACCESS,
                summary = summary()
            )
        )

        composeRule.onNodeWithText("Back").performClick()

        assertEquals(1, counters.backs)
        assertEquals("Back must never commit or restart", 0, counters.confirms)
        assertEquals(0, counters.uses)
        assertEquals(0, counters.redownloads)
    }

    @Test
    fun switchingProfileReportsTheRealProfileChoice() {
        val counters = setWizard(
            state(
                phase = InstallFlowPhase.CONFIRM,
                stage = InstallWizardStage.ACCESS,
                summary = summary()
            )
        )

        composeRule.onNodeWithText("Restricted").performClick()

        assertEquals(WorkspaceAccessProfile.RESTRICTED, counters.profile)
    }

    // ── Stage 3 — real progress ───────────────────────────────────────────

    @Test
    fun installingPrintsTheRealFractionAndTheCurrentPipelineStep() {
        setWizard(
            state(
                phase = InstallFlowPhase.INSTALLING,
                stage = InstallWizardStage.INSTALLING,
                summary = summary(),
                step = InstallStep.EXTRACTING,
                progress = 0.42f,
                currentEntryName = "./usr/bin/env"
            ),
            pauseClock = true
        )

        composeRule.onNodeWithText("Installing RootFS").assertExists()
        composeRule.onNodeWithText("42%").assertExists()
        // The progress card's current step and the pipeline row share a label.
        assertTrue(
            composeRule.onAllNodesWithText("Extracting files…").fetchSemanticsNodes().size >= 1
        )
        composeRule.onNodeWithText("Now processing: ./usr/bin/env").assertExists()
        composeRule.onNodeWithText("Installation stages").assertExists()
        // Download and analysis are done; the remaining three rows wait.
        assertEquals(2, composeRule.onAllNodesWithText("Done").fetchSemanticsNodes().size)
        assertEquals(3, composeRule.onAllNodesWithText("Waiting").fetchSemanticsNodes().size)
    }

    @Test
    fun anUnknownFractionNeverBecomesAFakePercentage() {
        setWizard(
            state(
                phase = InstallFlowPhase.INSTALLING,
                stage = InstallWizardStage.INSTALLING,
                summary = summary(),
                step = InstallStep.ANALYZING,
                progress = null
            ),
            pauseClock = true
        )

        composeRule.onNodeWithText("—").assertExists()
        composeRule.onAllNodesWithText("%", substring = true).fetchSemanticsNodes().let {
            assertTrue("no percentage may be synthesized", it.isEmpty())
        }
    }

    @Test
    fun aFailureExplainsTheRealStageAndOffersRetry() {
        val counters = setWizard(
            state(
                phase = InstallFlowPhase.FAILED,
                stage = InstallWizardStage.INSTALLING,
                summary = summary(),
                step = InstallStep.FIXING,
                failureReason = "fixup stage failed: /etc/resolv.conf",
                failedWorkspaceId = null
            )
        )

        // The heading and the failure card both name the failure.
        assertEquals(
            2,
            composeRule.onAllNodesWithText("Installation failed").fetchSemanticsNodes().size
        )
        composeRule.onNodeWithText("fixup stage failed: /etc/resolv.conf").assertExists()
        assertTrue(
            "the failed pipeline row must be visible",
            composeRule.onAllNodesWithText("Failed", substring = true)
                .fetchSemanticsNodes().isNotEmpty()
        )
        composeRule.onNodeWithText("Retry").assertIsEnabled().performClick()

        assertEquals(1, counters.retries)
        composeRule.onNodeWithText("Open workspace").assertDoesNotExist()
    }

    @Test
    fun aPostCommitFailureOffersCloseButNoSecondInstall() {
        setWizard(
            state(
                phase = InstallFlowPhase.FAILED,
                stage = InstallWizardStage.INSTALLING,
                summary = summary(),
                step = InstallStep.VERIFYING,
                failureReason = "verification failed",
                failedWorkspaceId = "ws-9"
            )
        )

        composeRule.onNodeWithText("Retry").assertDoesNotExist()
        composeRule.onNodeWithText("Close").assertExists()
    }

    // ── Stage 4 — verified completion ─────────────────────────────────────

    @Test
    fun completionShowsTheEnvironmentAndOpensTheInstalledWorkspace() {
        val counters = setWizard(
            state(
                phase = InstallFlowPhase.COMPLETED,
                stage = InstallWizardStage.COMPLETE,
                summary = summary(),
                completedWorkspaceId = "ws-7"
            )
        )

        composeRule.onNodeWithText("Installation complete").assertExists()
        composeRule.onNodeWithText("Installed environment").assertExists()
        composeRule.onNodeWithText("Finalized and integrity-verified").assertExists()

        composeRule.onNodeWithText("Open workspace").assertIsEnabled().performClick()
        assertEquals(1, counters.opens)
        assertEquals("ws-7", counters.openedWorkspace)

        composeRule.onNodeWithText("Back to workspaces").performClick()
        assertEquals(1, counters.finishes)
    }

    @Test
    fun completionCannotBeRenderedForAnUnfinishedInstall() {
        // The screen resolves the stage through the model; an install that is
        // still running resolves to the progress stage even if completion was
        // requested (e.g. a stale saved-state value).
        val resolved = InstallWizardModel.resolveStage(
            InstallWizardStage.COMPLETE,
            InstallFlowPhase.INSTALLING
        )
        setWizard(
            state(
                phase = InstallFlowPhase.INSTALLING,
                stage = resolved,
                summary = summary(),
                step = InstallStep.FINALIZING,
                progress = 0.8f
            ),
            pauseClock = true
        )

        composeRule.onNodeWithText("Open workspace").assertDoesNotExist()
        composeRule.onNodeWithText("Installation complete").assertDoesNotExist()
        composeRule.onNodeWithText("Installing RootFS").assertExists()
    }

    // ── Adaptivity and accessibility ──────────────────────────────────────

    @Test
    fun theAccessStageStaysUsableInRtlAtALargeFontScale() {
        setWizard(
            state(
                phase = InstallFlowPhase.CONFIRM,
                stage = InstallWizardStage.ACCESS,
                summary = summary()
            ),
            rtl = true,
            fontScale = 1.3f,
            dark = true
        )

        composeRule.onNodeWithText("Access and configuration").assertExists()
        composeRule.onNodeWithText("Recommended").assertExists()
        composeRule.onNodeWithText("Confirm install").assertIsEnabled()
    }

    @Test
    fun theCompletionStageStaysUsableInRtlAtALargeFontScale() {
        setWizard(
            state(
                phase = InstallFlowPhase.COMPLETED,
                stage = InstallWizardStage.COMPLETE,
                summary = summary(),
                completedWorkspaceId = "ws-7"
            ),
            rtl = true,
            fontScale = 1.5f
        )

        composeRule.onNodeWithText("Open workspace").assertIsEnabled()
        composeRule.onNodeWithText("Back to workspaces").assertExists()
        composeRule.onNodeWithText("Debian 12").assertExists()
        composeRule.onNodeWithText("Installed and verified").assertExists()
        val titleBounds = composeRule.onNodeWithText("Debian 12")
            .fetchSemanticsNode().boundsInRoot
        val pillBounds = composeRule.onNodeWithText("Installed and verified")
            .fetchSemanticsNode().boundsInRoot
        assertTrue(
            "the status pill must sit below the distro title, not squeeze it",
            pillBounds.top >= titleBounds.bottom
        )
    }
}
