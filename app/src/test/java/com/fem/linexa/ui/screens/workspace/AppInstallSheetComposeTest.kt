package com.fem.linexa.ui.screens.workspace

import android.app.Application
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.fem.linexa.domain.launcher.AppEnvironment
import com.fem.linexa.domain.launcher.LauncherApp
import com.fem.linexa.service.commands.QuickCommandMeta
import com.fem.linexa.service.installer.AppInstallCoordinator
import com.fem.linexa.service.installer.AppInstallJobLifecycle
import com.fem.linexa.ui.theme.LinexaTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * the install sheet's bottom action must tell the truth:
 *
 *  - QUEUED (no output yet) offers **Cancel install** and calls the cancel
 *    callback, because `cancelIfSafe` can still cancel;
 *  - INSTALLING/VERIFYING offers **Close** and says the install continues in
 *    the background; it must never promise a cancel the coordinator refuses;
 *  - a terminal job also offers **Close**.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], application = Application::class)
class AppInstallSheetComposeTest {

    @get:Rule
    val composeRule = createComposeRule()

    private fun app() = LauncherApp(
        id = "builtin:python",
        name = "Python",
        description = null,
        iconKey = null,
        category = null,
        launchCommand = "python3",
        installCommand = "apt-get install -y python3",
        removeCommand = "apt-get remove -y python3",
        verificationPackages = listOf("python3"),
        verificationExecutables = emptyList(),
        launchAsRoot = false
    )

    private fun agentApp() = LauncherApp(
        id = "builtin:claude-code",
        name = "Claude Code",
        description = null,
        iconKey = null,
        category = null,
        launchCommand = "claude",
        installCommand = "npm install -g @anthropic-ai/claude-code",
        removeCommand = "npm uninstall -g @anthropic-ai/claude-code",
        verificationPackages = emptyList(),
        verificationExecutables = listOf("claude"),
        launchAsRoot = false,
        meta = QuickCommandMeta(categoryTags = listOf("ai-agent"))
    )

    private fun row() = AppLauncherViewModel.AppRow(
        app = app(),
        installed = AppInstallTracker.InstalledState.NOT_INSTALLED
    )

    private fun queuedJob(): AppInstallCoordinator.JobState =
        AppInstallJobLifecycle.started(
            "job-1",
            app(),
            AppInstallCoordinator.JobState.Operation.INSTALL
        )

    private fun runningJob(): AppInstallCoordinator.JobState =
        AppInstallJobLifecycle.withOutput(
            AppInstallJobLifecycle.withPhase(
                queuedJob(),
                AppInstallCoordinator.JobState.Phase.INSTALLING
            ),
            "Reading package lists…"
        )

    private fun terminalJob(): AppInstallCoordinator.JobState =
        AppInstallJobLifecycle.finished(
            queuedJob(),
            AppInstallCoordinator.JobState.Result.CANCELLED
        )

    private fun setSheet(
        job: AppInstallCoordinator.JobState?,
        sheetRow: AppLauncherViewModel.AppRow = row(),
        environment: AppEnvironment = AppEnvironment(),
        onOpen: (Boolean, Boolean) -> Unit = { _, _ -> },
        onCancelJob: () -> Unit = {},
        onDismiss: () -> Unit = {},
        probeVersion: suspend () -> String? = { null }
    ) {
        composeRule.setContent {
            LinexaTheme(darkTheme = false) {
                AppInstallSheet(
                    row = sheetRow,
                    job = job,
                    probing = false,
                    onInstall = {},
                    onOpen = onOpen,
                    onCancelJob = onCancelJob,
                    onDismiss = onDismiss,
                    probeVersion = probeVersion,
                    environment = environment
                )
            }
        }
    }

    @Test
    fun queuedJobOffersCancelInstallAndCancels() {
        var cancels = 0
        var dismisses = 0
        setSheet(queuedJob(), onCancelJob = { cancels++ }, onDismiss = { dismisses++ })

        composeRule.onNodeWithText("Cancel install").assertExists().performClick()

        assertEquals(1, cancels)
        assertEquals(0, dismisses)
    }

    @Test
    fun runningJobOffersCloseAndSaysInstallContinues() {
        var cancels = 0
        var dismisses = 0
        setSheet(runningJob(), onCancelJob = { cancels++ }, onDismiss = { dismisses++ })

        composeRule.onNodeWithText("Install continues in the background.").assertExists()
        composeRule.onNodeWithText("Cancel install").assertDoesNotExist()
        composeRule.onNodeWithText("Close").assertExists().performClick()

        assertEquals(1, dismisses)
        assertEquals(0, cancels)
    }

    @Test
    fun terminalJobOffersClose() {
        var dismisses = 0
        setSheet(terminalJob(), onDismiss = { dismisses++ })

        composeRule.onNodeWithText("Close").assertExists().performClick()

        assertEquals(1, dismisses)
    }

    // the AI-agent warning ──

    private fun installedAgentRow() = AppLauncherViewModel.AppRow(
        app = agentApp(),
        installed = AppInstallTracker.InstalledState.INSTALLED
    )

    @Test
    fun anAgentSheetShowsTheWarningAndRunsIsolatedByDefault() {
        var openedWith: Boolean? = null
        setSheet(
            job = null,
            sheetRow = installedAgentRow(),
            environment = AppEnvironment(
                sharedStorageEnabled = true,
                clipboardEnabled = true,
                notificationsEnabled = false
            ),
            onOpen = { isolated, _ -> openedWith = isolated }
        )

        composeRule.onNodeWithText("AI agent security").assertExists()
        composeRule.onNodeWithText("Run in an isolated folder").assertExists()
        composeRule.onNodeWithText("Turn off shared storage").assertExists()
        composeRule.onNodeWithText("Open Claude Code").assertExists().performClick()

        assertEquals(true, openedWith)
    }

    @Test
    fun theIsolatedFolderChoiceIsSelectable() {
        var openedWith: Boolean? = null
        setSheet(
            job = null,
            sheetRow = installedAgentRow(),
            environment = AppEnvironment(sharedStorageEnabled = false),
            onOpen = { isolated, _ -> openedWith = isolated }
        )

        composeRule.onNode(isToggleable()).performClick()
        composeRule.onNodeWithText("Open Claude Code").performClick()

        assertEquals(false, openedWith)
    }

    @Test
    fun anUnmeasuredBridgeIsReportedAsUnknownNotOff() {
        setSheet(
            job = null,
            sheetRow = installedAgentRow(),
            environment = AppEnvironment()
        )

        // No toggle was measured, so all three bridge lines say "unknown".
        composeRule.onAllNodesWithText("unknown", substring = true)
            .fetchSemanticsNodes().let {
                assertEquals(3, it.size)
            }
    }

    // ── 2026-12: the sheet is the app's only details surface ──

    @Test
    fun anInstalledSheetShowsTheMeasuredVersion() {
        setSheet(
            job = null,
            sheetRow = installedAgentRow(),
            probeVersion = { "1.2.3" }
        )

        composeRule.onNodeWithText("Installed version").assertExists()
        composeRule.onNodeWithText("1.2.3").assertExists()
    }

    @Test
    fun aNotInstalledSheetHasNoVersionRow() {
        setSheet(job = null)

        composeRule.onNodeWithText("Installed version").assertDoesNotExist()
    }

    @Test
    fun anInstalledSheetWithoutAProbeAnswerSaysUnknownInsteadOfGuessing() {
        setSheet(
            job = null,
            sheetRow = installedAgentRow(),
            probeVersion = { null }
        )

        composeRule.onNodeWithText(
            "Unknown — the app did not report a version."
        ).assertExists()
    }
}
