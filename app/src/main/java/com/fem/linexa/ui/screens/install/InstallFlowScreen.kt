package com.fem.linexa.ui.screens.install

import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.core.app.NotificationManagerCompat
import androidx.hilt.navigation.compose.hiltViewModel
import com.fem.linexa.R
import com.fem.linexa.core.format.FileSizeFormatter
import com.fem.linexa.domain.distro.DistroManifest
import com.fem.linexa.domain.workspace.access.WorkspaceAccessPolicy
import com.fem.linexa.domain.workspace.access.WorkspaceAccessProfile
import com.fem.linexa.service.installer.InstallStep
import com.fem.linexa.service.installer.InstallSummary
import com.fem.linexa.service.installer.ReusableArchive
import com.fem.linexa.service.installer.RootFsProbe
import com.fem.linexa.ui.components.DistroLogo
import com.fem.linexa.ui.components.haven.HButton
import com.fem.linexa.ui.components.haven.HCard
import com.fem.linexa.ui.components.haven.HChevron
import com.fem.linexa.ui.components.haven.HDialog
import com.fem.linexa.ui.components.haven.HExpandablePanel
import com.fem.linexa.ui.components.haven.HFactRow
import com.fem.linexa.ui.components.haven.HField
import com.fem.linexa.ui.components.haven.HHairline
import com.fem.linexa.ui.components.haven.HIconCircle
import com.fem.linexa.ui.components.haven.HMonoBlock
import com.fem.linexa.ui.components.haven.HPill
import com.fem.linexa.ui.components.haven.HProgress
import com.fem.linexa.ui.components.haven.HRic
import com.fem.linexa.ui.components.haven.HSpinner
import com.fem.linexa.ui.components.haven.HTextButton
import com.fem.linexa.ui.components.haven.HavenButtonSize
import com.fem.linexa.ui.components.haven.HavenButtonVariant
import com.fem.linexa.ui.components.haven.HavenScreen
import com.fem.linexa.ui.components.haven.LocalHavenMotions
import com.fem.linexa.ui.theme.haven.HavenDim
import com.fem.linexa.ui.theme.haven.HavenTheme
import com.fem.linexa.ui.theme.haven.HavenType

/**
 * The RootFS install wizard — HAVEN.
 *
 * Four user-visible stages:
 *
 *  1. **Review** — the existing `RootFilesystemCard` is the primary card,
 *     unchanged, followed by a readiness summary built only from the analyzed
 *     `InstallSummary`/`ReusableArchive` facts. Continue does not install.
 *  2. **Access** — workspace name and a real, explicit access profile with the
 *     profile's real starting permissions. Back returns to review without
 *     restarting the download or discarding the archive.
 *  3. **Install** — the real coordinator pipeline: overall progress, the
 *     current step, and per-step waiting/active/done/failed rows. No timer and
 *     no invented percentage: a missing fraction renders indeterminate.
 *  4. **Complete** — reachable only from [InstallFlowPhase.COMPLETED], which
 *     the coordinator emits after finalization and verification. The primary
 *     action opens the new workspace.
 *
 * The install *logic* is still entirely in
 * [com.fem.linexa.service.installer.InstallCoordinator]; this file renders the
 * ViewModel's projection of it.
 */
@Composable
fun InstallFlowScreen(
    onBack: () -> Unit,
    onOpenWorkspace: (String) -> Unit,
    onFinish: () -> Unit,
    onViewDiagnostics: (String) -> Unit,
    viewModel: InstallFlowViewModel = hiltViewModel()
) {
    val state by viewModel.uiState.collectAsState()
    var confirmLeave by rememberSaveable { mutableStateOf(false) }

    // Back inside the access stage is a stage change, never a flow change.
    fun navigateBack() {
        when {
            state.wizardStage == InstallWizardStage.ACCESS -> viewModel.backToReview()
            state.leavesImmediately -> onBack()
            else -> confirmLeave = true
        }
    }

    // Leaving the final screen is always immediate — nothing is running.
    fun leaveFlow() {
        if (state.leavesImmediately) onBack() else confirmLeave = true
    }

    BackHandler { navigateBack() }

    // A post-commit failure already persisted a Broken workspace row: hand off
    // to the existing diagnostics route rather than inventing a second error
    // surface here. Completion is deliberately NOT auto-navigated: the user
    // sees the finished environment and chooses Open workspace.
    LaunchedEffect(state.failedWorkspaceId) {
        state.failedWorkspaceId?.let(onViewDiagnostics)
    }

    HavenScreen {
        Column(modifier = Modifier.fillMaxSize()) {
            InstallNavHeader(
                state = state,
                onBack = ::navigateBack,
                onClose = ::leaveFlow
            )

            if (state.phase == InstallFlowPhase.BUSY) {
                BusyRootFsBody(
                    reason = state.busyReason.orEmpty(),
                    activeTitle = state.busyTitle,
                    onClose = onBack,
                    modifier = Modifier.fillMaxSize()
                )
                return@Column
            }

            WizardStepper(
                currentStage = state.wizardStage,
                failed = state.phase == InstallFlowPhase.FAILED,
                modifier = Modifier.padding(
                    start = HavenDim.screenH,
                    end = HavenDim.screenH,
                    top = 2.dp,
                    bottom = 10.dp
                )
            )

            val motions = LocalHavenMotions.current
            val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
            AnimatedContent(
                targetState = state.wizardStage,
                transitionSpec = {
                    val forward = targetState.ordinal >= initialState.ordinal
                    val direction = if (forward) 1 else -1
                    val signed = if (rtl) -direction else direction
                    (fadeIn(motions.enter) +
                        slideInHorizontally(motions.enterSpec()) { it / 8 * signed }) togetherWith
                        (fadeOut(motions.exit) +
                            slideOutHorizontally(motions.exitSpec()) { -it / 8 * signed }) using
                        SizeTransform(clip = false)
                },
                label = "installWizardStage",
                modifier = Modifier.weight(1f)
            ) { stage ->
                InstallWizardStageContent(
                    state = state,
                    stage = stage,
                    sourceLabel = viewModel.sourceLabel,
                    isLocalFile = viewModel.isLocalFile,
                    catalogManifest = viewModel.catalogManifest,
                    onWorkspaceNameChange = viewModel::updateWorkspaceName,
                    onProfileChange = viewModel::selectProfile,
                    modifier = Modifier.fillMaxSize()
                )
            }

            InstallWizardActions(
                state = state,
                onContinue = viewModel::continueFromReview,
                onBackToReview = viewModel::backToReview,
                onConfirm = { viewModel.confirm(state.workspaceName) },
                onUseExisting = viewModel::useExistingArchive,
                onDownloadAgain = viewModel::downloadAgain,
                onRetry = viewModel::retry,
                onOpenWorkspace = onOpenWorkspace,
                onFinish = onFinish,
                onRequestLeave = { confirmLeave = true }
            )
        }
    }

    if (confirmLeave) {
        val downloading = state.phase == InstallFlowPhase.ANALYZING &&
            state.step == InstallStep.DOWNLOADING
        // Before the commit nothing has touched a workspace, and a completed
        // archive is durable. Say so instead of warning about cleanup that
        // will not happen to a reusable download.
        val setupOnly = !downloading && when (state.phase) {
            InstallFlowPhase.ANALYZING,
            InstallFlowPhase.REUSE,
            InstallFlowPhase.CONFIRM -> true
            else -> false
        }
        HDialog(
            title = stringResource(
                when {
                    downloading -> R.string.install_leave_downloading_title
                    setupOnly -> R.string.install_leave_setup_title
                    state.cancellable -> R.string.install_leave_title
                    else -> R.string.install_cannot_cancel_title
                }
            ),
            body = stringResource(
                when {
                    downloading -> R.string.install_leave_downloading_body
                    setupOnly -> R.string.install_leave_setup_body
                    state.cancellable -> R.string.install_leave_body
                    else -> R.string.install_cannot_cancel_body
                }
            ),
            onDismiss = { confirmLeave = false },
            actions = {
                HButton(
                    label = stringResource(R.string.install_leave_stay),
                    onClick = { confirmLeave = false },
                    variant = HavenButtonVariant.SECONDARY,
                    size = HavenButtonSize.SMALL
                )
                if (downloading) {
                    // Leaving does NOT cancel: the coordinator stops observing
                    // an in-flight transfer instead of aborting it, and the
                    // foreground service keeps downloading.
                    HButton(
                        label = stringResource(R.string.install_leave_downloading_keep),
                        onClick = {
                            confirmLeave = false
                            onBack()
                        },
                        variant = HavenButtonVariant.PRIMARY,
                        size = HavenButtonSize.SMALL
                    )
                }
                if (state.cancellable) {
                    HButton(
                        label = stringResource(
                            if (downloading) R.string.install_leave_downloading_cancel
                            else R.string.install_leave_cancel
                        ),
                        onClick = {
                            confirmLeave = false
                            // Explicit confirmation: only now may the flow be
                            // cancelled. Cleanup and slot release happen inside
                            // the coordinator after the worker has stopped.
                            viewModel.cancel()
                            onBack()
                        },
                        variant = HavenButtonVariant.DANGER,
                        size = HavenButtonSize.SMALL
                    )
                }
            }
        )
    }
}

@Composable
internal fun InstallNavHeader(
    state: InstallFlowUiState,
    onBack: () -> Unit,
    onClose: () -> Unit
) {
    val h = HavenTheme.colors
    val title = when (state.wizardStage) {
        InstallWizardStage.REVIEW -> stringResource(R.string.install_review_title)
        InstallWizardStage.ACCESS -> stringResource(R.string.install_access_title)
        InstallWizardStage.INSTALLING -> stringResource(
            if (state.phase == InstallFlowPhase.FAILED) R.string.install_failed_title
            else R.string.install_installing_title
        )
        InstallWizardStage.COMPLETE -> stringResource(R.string.install_complete_title)
    }
    val subtitle = when (state.wizardStage) {
        InstallWizardStage.REVIEW -> stringResource(R.string.install_subtitle_confirm)
        InstallWizardStage.ACCESS -> stringResource(R.string.install_access_subtitle)
        InstallWizardStage.INSTALLING -> stringResource(
            if (state.phase == InstallFlowPhase.FAILED) R.string.install_retry_body
            else R.string.install_subtitle_installing
        )
        InstallWizardStage.COMPLETE -> state.summary?.distroLabel?.let {
            stringResource(R.string.install_complete_subtitle, it)
        } ?: stringResource(R.string.install_readiness_complete)
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(
                start = HavenDim.hdrH,
                end = HavenDim.hdrH,
                top = HavenDim.hdrV,
                bottom = 8.dp
            ),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        HIconCircle(
            iconRes = R.drawable.ic_haven_arrow_back,
            contentDescription = stringResource(R.string.common_back),
            onClick = onBack
        )
        Column(
            modifier = Modifier.weight(1f),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(
                text = title,
                style = HavenType.title,
                color = h.text,
                textAlign = TextAlign.Center,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = subtitle,
                style = HavenType.small,
                color = h.text2,
                textAlign = TextAlign.Center,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 2.dp)
            )
        }
        if (state.wizardStage != InstallWizardStage.COMPLETE) {
            HIconCircle(
                iconRes = R.drawable.ic_haven_close,
                contentDescription = stringResource(R.string.install_close),
                onClick = onClose
            )
        } else {
            // Keep the title optically centred when the close circle is absent.
            Spacer(modifier = Modifier.size(44.dp))
        }
    }
}

/**
 * The four-step indicator. It is a status display, not a tab bar: completed
 * steps are filled, the current step is outlined in the accent colour, and the
 * remaining steps stay quiet. Reduced motion is respected automatically because
 * no state is animated forward on a timer.
 */
@Composable
private fun WizardStepper(
    currentStage: InstallWizardStage,
    failed: Boolean,
    modifier: Modifier = Modifier
) {
    val h = HavenTheme.colors
    val stages = InstallWizardStage.entries
    val current = currentStage.ordinal
    Row(modifier = modifier.fillMaxWidth()) {
        stages.forEachIndexed { index, stage ->
            val done = index < current
            val active = index == current
            val label = stringResource(stage.labelRes())
            val description = stringResource(
                R.string.install_wizard_step_description,
                index + 1,
                stages.size,
                label
            )
            val failedLabel = stringResource(R.string.install_stage_failed)
            Column(
                modifier = Modifier
                    .weight(1f)
                    .clearAndSetSemantics {
                        contentDescription = if (failed && active) {
                            "$description — $failedLabel"
                        } else {
                            description
                        }
                    },
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    StepConnector(
                        visible = index > 0,
                        lit = done || (active && index > 0),
                        modifier = Modifier.weight(1f)
                    )
                    StepCircle(
                        number = index + 1,
                        done = done,
                        active = active,
                        failed = failed && active,
                        modifier = Modifier.padding(horizontal = 4.dp)
                    )
                    StepConnector(
                        visible = index < stages.lastIndex,
                        lit = done,
                        modifier = Modifier.weight(1f)
                    )
                }
                Text(
                    text = label,
                    style = HavenType.small,
                    color = when {
                        failed && active -> h.red
                        active -> h.text
                        done -> h.text2
                        else -> h.muted
                    },
                    textAlign = TextAlign.Center,
                    maxLines = 2,
                    modifier = Modifier.padding(top = 5.dp)
                )
            }
        }
    }
}

@Composable
private fun StepConnector(
    visible: Boolean,
    lit: Boolean,
    modifier: Modifier = Modifier
) {
    val h = HavenTheme.colors
    Box(
        modifier = modifier
            .height(1.dp)
            .background(
                when {
                    !visible -> Color.Transparent
                    lit -> h.primary.copy(alpha = 0.45f)
                    else -> h.border
                }
            )
    )
}

@Composable
private fun StepCircle(
    number: Int,
    done: Boolean,
    active: Boolean,
    failed: Boolean,
    modifier: Modifier = Modifier
) {
    val h = HavenTheme.colors
    val fill = when {
        failed -> h.redTint
        done -> h.tint
        active -> h.primary
        else -> h.surface2
    }
    val fg = when {
        failed -> h.red
        done -> h.primary
        active -> h.onPrimary
        else -> h.muted
    }
    Box(
        modifier = modifier
            .size(26.dp)
            .clip(CircleShape)
            .background(fill)
            .border(
                width = if (active || failed) 1.5.dp else 1.dp,
                color = when {
                    failed -> h.red
                    active -> h.primary
                    done -> h.primary.copy(alpha = 0.35f)
                    else -> h.border
                },
                shape = CircleShape
            ),
        contentAlignment = Alignment.Center
    ) {
        if (done) {
            Icon(
                painter = painterResource(R.drawable.ic_haven_check),
                contentDescription = null,
                tint = fg,
                modifier = Modifier.size(14.dp)
            )
        } else {
            Text(
                text = number.toString(),
                style = HavenType.mono12,
                color = fg
            )
        }
    }
}

private fun InstallWizardStage.labelRes(): Int = when (this) {
    InstallWizardStage.REVIEW -> R.string.install_wizard_step_review
    InstallWizardStage.ACCESS -> R.string.install_wizard_step_access
    InstallWizardStage.INSTALLING -> R.string.install_wizard_step_install
    InstallWizardStage.COMPLETE -> R.string.install_wizard_step_complete
}

/** The stage body, separated from the ViewModel so it can be rendered in tests. */
@Composable
internal fun InstallWizardStageContent(
    state: InstallFlowUiState,
    stage: InstallWizardStage,
    sourceLabel: String?,
    isLocalFile: Boolean,
    catalogManifest: DistroManifest?,
    onWorkspaceNameChange: (String) -> Unit,
    onProfileChange: (WorkspaceAccessProfile) -> Unit,
    modifier: Modifier = Modifier
) {
    when (stage) {
        InstallWizardStage.REVIEW -> ReviewStage(
            state = state,
            sourceLabel = sourceLabel,
            isLocalFile = isLocalFile,
            catalogManifest = catalogManifest,
            modifier = modifier
        )

        InstallWizardStage.ACCESS -> AccessStage(
            state = state,
            onWorkspaceNameChange = onWorkspaceNameChange,
            onProfileChange = onProfileChange,
            modifier = modifier
        )

        InstallWizardStage.INSTALLING -> InstallingStage(
            state = state,
            isLocalFile = isLocalFile,
            modifier = modifier
        )

        InstallWizardStage.COMPLETE -> CompleteStage(
            state = state,
            isLocalFile = isLocalFile,
            modifier = modifier
        )
    }
}

/** Fixed bottom action bar; the primary action is always the rightmost one. */
@Composable
internal fun InstallWizardActions(
    state: InstallFlowUiState,
    onContinue: () -> Unit,
    onBackToReview: () -> Unit,
    onConfirm: () -> Unit,
    onUseExisting: () -> Unit,
    onDownloadAgain: () -> Unit,
    onRetry: () -> Unit,
    onOpenWorkspace: (String) -> Unit,
    onFinish: () -> Unit,
    onRequestLeave: () -> Unit,
    modifier: Modifier = Modifier
) {
    val h = HavenTheme.colors
    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(h.bg)
    ) {
        HHairline()
        Column(
            modifier = Modifier
                .fillMaxWidth()
                // The access stage has a text field: keep the fixed actions
                // reachable above the keyboard instead of behind it.
                .imePadding()
                .navigationBarsPadding()
                .padding(horizontal = HavenDim.screenH, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            when (state.wizardStage) {
                InstallWizardStage.REVIEW -> {
                    if (state.phase == InstallFlowPhase.REUSE) {
                        HButton(
                            label = stringResource(R.string.install_reuse_use),
                            onClick = onUseExisting,
                            variant = HavenButtonVariant.PRIMARY,
                            block = true
                        )
                        HTextButton(
                            label = stringResource(R.string.install_reuse_again),
                            onClick = onDownloadAgain,
                            modifier = Modifier.fillMaxWidth()
                        )
                    } else {
                        HButton(
                            label = stringResource(R.string.install_continue),
                            onClick = onContinue,
                            enabled = InstallWizardModel.canContinueFromReview(state),
                            block = true
                        )
                    }
                }

                InstallWizardStage.ACCESS -> Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    HButton(
                        label = stringResource(R.string.common_back),
                        onClick = onBackToReview,
                        variant = HavenButtonVariant.SECONDARY,
                        size = HavenButtonSize.SMALL
                    )
                    HButton(
                        label = stringResource(R.string.install_confirm_button),
                        onClick = onConfirm,
                        enabled = state.summary != null,
                        variant = HavenButtonVariant.PRIMARY,
                        modifier = Modifier.weight(1f)
                    )
                }

                InstallWizardStage.INSTALLING -> if (state.phase == InstallFlowPhase.FAILED) {
                    if (InstallWizardModel.canRetry(state)) {
                        HButton(
                            label = stringResource(R.string.common_retry),
                            onClick = onRetry,
                            block = true
                        )
                    }
                    HTextButton(
                        label = stringResource(R.string.common_close),
                        onClick = onFinish,
                        modifier = Modifier.fillMaxWidth()
                    )
                } else {
                    // The current step is already shown, once, by the progress
                    // card above; repeating it here only added a third spinner.
                    HButton(
                        label = stringResource(R.string.install_stop_button),
                        onClick = onRequestLeave,
                        enabled = state.cancellable,
                        variant = HavenButtonVariant.SECONDARY,
                        block = true
                    )
                }

                InstallWizardStage.COMPLETE -> {
                    HButton(
                        label = stringResource(R.string.install_open_workspace),
                        onClick = {
                            state.completedWorkspaceId?.let(onOpenWorkspace)
                        },
                        enabled = state.completedWorkspaceId != null,
                        block = true
                    )
                    HTextButton(
                        label = stringResource(R.string.install_back_to_workspaces),
                        onClick = onFinish,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }
        }
    }
}

// ── Stage 1 — review ────────────────────────────────────────────────────────

@Composable
private fun ReviewStage(
    state: InstallFlowUiState,
    sourceLabel: String?,
    isLocalFile: Boolean,
    catalogManifest: DistroManifest?,
    modifier: Modifier = Modifier
) {
    val scroll = rememberScrollState()
    val scrolled by remember { derivedStateOf { scroll.value > 0 } }
    Column(modifier = modifier.fillMaxSize()) {
        HHairline(modifier = Modifier.alpha(if (scrolled) 1f else 0f))
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(scroll)
                .padding(horizontal = HavenDim.screenH)
        ) {
            RootFilesystemCard(
                summary = state.summary,
                sourceLabel = sourceLabel,
                isLocalFile = isLocalFile,
                analyzing = state.phase == InstallFlowPhase.ANALYZING,
                step = state.step,
                progress = state.progress
            )

            ReadinessCard(
                state = state,
                catalogManifest = catalogManifest
            )

            if (state.phase == InstallFlowPhase.REUSE) {
                state.reusableArchive?.let { archive ->
                    ReuseArchiveCard(archive = archive)
                }
            }

            catalogManifest?.let { manifest ->
                DistroDetailsCard(manifest)
            }

            if (state.phase == InstallFlowPhase.ANALYZING &&
                state.step == InstallStep.DOWNLOADING
            ) {
                DownloadNotificationNotice()
            }

            Spacer(modifier = Modifier.height(20.dp))
        }
    }
}

@Composable
private fun ReadinessCard(
    state: InstallFlowUiState,
    catalogManifest: DistroManifest?
) {
    val h = HavenTheme.colors
    val readiness = InstallWizardModel.readinessOf(state)
    val summary = state.summary
    val archive = state.reusableArchive
    val status = when (readiness) {
        InstallReadiness.IDLE -> stringResource(R.string.install_readiness_idle)
        InstallReadiness.ANALYZING -> stringResource(R.string.install_step_analyzing)
        InstallReadiness.REUSE -> stringResource(R.string.install_readiness_reuse)
        InstallReadiness.READY -> stringResource(R.string.common_ready)
        InstallReadiness.INSTALLING -> stringResource(R.string.install_subtitle_installing)
        InstallReadiness.COMPLETE -> stringResource(R.string.install_readiness_complete)
        InstallReadiness.FAILED -> stringResource(R.string.install_failed_title)
        InstallReadiness.BUSY -> stringResource(R.string.install_busy_title)
    }
    val busy = readiness == InstallReadiness.ANALYZING ||
        readiness == InstallReadiness.INSTALLING
    // A found archive without a verified checksum is reported, but never in the
    // "good" colour: only a verified archive reads as vouched for.
    val reuseTrusted = readiness == InstallReadiness.REUSE && archive?.verified == true
    val positive = readiness == InstallReadiness.READY || reuseTrusted

    HCard(modifier = Modifier.padding(top = 12.dp)) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            if (busy) {
                HSpinner(small = true)
            } else {
                HRic(
                    iconRes = when {
                        positive -> R.drawable.ic_haven_check
                        readiness == InstallReadiness.FAILED -> R.drawable.ic_haven_warning
                        else -> R.drawable.ic_haven_info
                    },
                    tinted = positive,
                    danger = readiness == InstallReadiness.FAILED
                )
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.install_readiness_title),
                    style = HavenType.h3,
                    color = h.text
                )
                Text(
                    text = status,
                    style = HavenType.desc,
                    color = when {
                        readiness == InstallReadiness.FAILED -> h.red
                        positive -> h.primary
                        else -> h.text2
                    },
                    modifier = Modifier.padding(top = 3.dp)
                )
            }
        }

        if (summary != null) {
            HHairline(modifier = Modifier.padding(top = 14.dp))
            val manifestCompatibility = catalogManifest?.compatibility
                ?.takeIf { it.isNotBlank() }
            val compatibilityNotes = catalogManifest?.compatibilityNotes
                ?.takeIf { it.isNotBlank() }
            if (manifestCompatibility != null) {
                ReadinessFactRow(
                    iconRes = R.drawable.ic_haven_globe,
                    label = stringResource(R.string.install_readiness_compatibility),
                    value = listOfNotNull(manifestCompatibility, compatibilityNotes)
                        .joinToString(" — "),
                    good = true
                )
            } else {
                val abi = summary.identity.arch.abi
                val supported = Build.SUPPORTED_ABIS.orEmpty().isEmpty() ||
                    Build.SUPPORTED_ABIS.any { it == abi }
                ReadinessFactRow(
                    iconRes = R.drawable.ic_haven_cpu,
                    label = stringResource(R.string.install_readiness_compatibility),
                    value = stringResource(
                        if (supported) R.string.install_readiness_compat_supported
                        else R.string.install_readiness_compat_unsupported,
                        abi
                    ),
                    good = supported,
                    warn = !supported
                )
            }

            val enoughSpace = summary.requiredFreeBytes <= summary.availableBytes
            ReadinessFactRow(
                iconRes = R.drawable.ic_haven_storage,
                label = stringResource(R.string.install_readiness_storage),
                value = if (enoughSpace) {
                    stringResource(
                        R.string.install_readiness_storage_ok,
                        FileSizeFormatter.format(summary.availableBytes)
                    )
                } else {
                    stringResource(
                        R.string.install_readiness_storage_low,
                        FileSizeFormatter.format(summary.requiredFreeBytes),
                        FileSizeFormatter.format(summary.availableBytes)
                    )
                },
                good = enoughSpace,
                warn = !enoughSpace
            )

            ReadinessFactRow(
                iconRes = R.drawable.ic_haven_check,
                label = stringResource(R.string.install_readiness_integrity),
                value = stringResource(
                    if (summary.archiveVerified) R.string.install_readiness_integrity_verified
                    else R.string.install_readiness_integrity_none
                ),
                good = summary.archiveVerified
            )
        } else if (archive != null) {
            HHairline(modifier = Modifier.padding(top = 14.dp))
            ReadinessFactRow(
                iconRes = R.drawable.ic_haven_box,
                label = stringResource(R.string.install_archive_size),
                value = FileSizeFormatter.format(archive.bytes)
            )
        }
    }
}

@Composable
private fun ReadinessFactRow(
    iconRes: Int,
    label: String,
    value: String,
    good: Boolean = false,
    warn: Boolean = false
) {
    val h = HavenTheme.colors
    Row(
        modifier = Modifier.padding(top = 12.dp),
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Icon18(
            iconRes,
            tint = when {
                warn -> h.amber
                good -> h.primary
                else -> h.text2
            }
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = label,
                style = HavenType.small,
                color = h.muted
            )
            Text(
                text = value,
                style = HavenType.desc,
                color = when {
                    warn -> h.amber
                    good -> h.primary
                    else -> h.text2
                },
                modifier = Modifier.padding(top = 2.dp)
            )
        }
    }
}

/**
 * "Already downloaded": the durable archive exists for this exact
 * distro/version/architecture/source. The card explains and verifies it; the
 * action bar carries the Install primary action and the Download-again
 * secondary, so the choice is explicit and the primary action is not "download
 * again".
 */
@Composable
private fun ReuseArchiveCard(archive: ReusableArchive) {
    val h = HavenTheme.colors
    HCard(modifier = Modifier.padding(top = 12.dp)) {
        Text(
            text = stringResource(R.string.install_reuse_title, archive.distroLabel),
            style = HavenType.h3,
            color = h.text
        )
        // "Ready" is only claimed for an archive whose published checksum
        // was verified; an archive without one is never shown as vouched for.
        if (archive.verified) {
            HPill(
                text = stringResource(R.string.common_ready),
                color = h.primary,
                container = h.tint,
                withDot = true,
                compact = true,
                modifier = Modifier.padding(top = 8.dp)
            )
        }
        Text(
            text = stringResource(R.string.install_reuse_body),
            style = HavenType.desc,
            color = h.text2,
            modifier = Modifier.padding(top = 8.dp, bottom = 12.dp)
        )
        HHairline()
        // Archive size lives in the Readiness card above; this row carries the
        // integrity statement and the file it applies to, so neither repeats.
        FactRow(
            if (archive.verified) R.drawable.ic_haven_check else R.drawable.ic_haven_warning,
            stringResource(
                if (archive.verified) R.string.install_reuse_verified
                else R.string.install_reuse_unverified
            ),
            archive.fileName,
            mono = true,
            tinted = archive.verified
        )
    }
}

/**
 * The catalog entry's published record, in structured rows. The description is
 * visible; the longer record expands in place. Nothing is invented for a
 * bundled entry beyond the fact that it is bundled.
 */
@Composable
private fun DistroDetailsCard(manifest: DistroManifest) {
    val h = HavenTheme.colors
    val hasAnything = manifest.catalogId != null ||
        !manifest.description.isNullOrBlank()
    if (!hasAnything) return
    var expanded by rememberSaveable(manifest.selectionId) { mutableStateOf(false) }

    HCard(modifier = Modifier.padding(top = 12.dp)) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            HRic(iconRes = R.drawable.ic_haven_info)
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.install_catalog_details),
                    style = HavenType.h3,
                    color = h.text
                )
                Text(
                    text = manifest.displayName,
                    style = HavenType.desc,
                    color = h.text2,
                    modifier = Modifier.padding(top = 2.dp)
                )
            }
            HChevron(expanded = expanded)
        }

        manifest.description?.takeIf { it.isNotBlank() }?.let { description ->
            Text(
                text = description,
                style = HavenType.desc,
                color = h.text2,
                maxLines = if (expanded) Int.MAX_VALUE else 3,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 10.dp)
            )
        }

        if (manifest.catalogId == null) {
            Text(
                text = stringResource(R.string.install_details_bundled),
                style = HavenType.small,
                color = h.muted,
                modifier = Modifier.padding(top = 8.dp)
            )
        }

        HTextButton(
            label = stringResource(
                if (expanded) R.string.install_details_hide
                else R.string.install_details_show
            ),
            onClick = { expanded = !expanded },
            modifier = Modifier.padding(top = 8.dp)
        )

        HExpandablePanel(expanded = expanded) {
            HHairline(modifier = Modifier.padding(top = 4.dp))
            DistroDetailRow(
                R.string.install_distribution,
                listOfNotNull(
                    manifest.displayName,
                    manifest.version.takeIf { it.isNotBlank() }
                ).distinct().joinToString(" · ")
            )
            manifest.architecture.takeIf { it.isNotBlank() }?.let {
                DistroDetailRow(R.string.install_architecture, it)
            }
            listOfNotNull(
                manifest.downloadSizeBytes?.let(FileSizeFormatter::format),
                manifest.approxDownloadSizeLabel.takeIf { it.isNotBlank() }
            ).firstOrNull()?.let {
                DistroDetailRow(R.string.install_archive_size, it)
            }
            manifest.buildId?.takeIf { it.isNotBlank() }?.let {
                DistroDetailRow(R.string.install_details_build, it)
            }
            manifest.publisher?.takeIf { it.isNotBlank() }?.let { issuer ->
                DistroDetailRow(
                    R.string.install_details_publisher,
                    listOfNotNull(issuer, manifest.product?.takeIf { it.isNotBlank() })
                        .joinToString(" · ")
                )
            }
            manifest.compatibility?.takeIf { it.isNotBlank() }?.let { compatibility ->
                DistroDetailRow(
                    R.string.install_readiness_compatibility,
                    listOfNotNull(
                        compatibility,
                        manifest.compatibilityNotes?.takeIf { it.isNotBlank() }
                    ).joinToString(" — ")
                )
            }
            manifest.releaseNotes?.takeIf { it.isNotBlank() }?.let {
                DistroDetailRow(R.string.install_details_notes, it)
            }
        }
    }
}

@Composable
private fun DistroDetailRow(labelRes: Int, value: String) {
    val h = HavenTheme.colors
    Column(modifier = Modifier.padding(top = 10.dp)) {
        Text(
            text = stringResource(labelRes),
            style = HavenType.small,
            color = h.muted
        )
        Text(
            text = value,
            style = HavenType.desc,
            color = h.text2,
            modifier = Modifier.padding(top = 2.dp)
        )
    }
}

// ── Stage 2 — access and configuration ──────────────────────────────────────

@Composable
private fun AccessStage(
    state: InstallFlowUiState,
    onWorkspaceNameChange: (String) -> Unit,
    onProfileChange: (WorkspaceAccessProfile) -> Unit,
    modifier: Modifier = Modifier
) {
    val h = HavenTheme.colors
    val scroll = rememberScrollState()
    val summary = state.summary

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(scroll)
            .padding(horizontal = HavenDim.screenH)
    ) {
        HCard {
            Text(
                text = stringResource(R.string.install_workspace_name).uppercase(),
                style = HavenType.tileLabel,
                color = h.muted,
                modifier = Modifier.padding(bottom = 8.dp)
            )
            HField(
                value = state.workspaceName,
                onValueChange = onWorkspaceNameChange,
                placeholder = summary?.containerCode.orEmpty(),
                mono = true,
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )

            Text(
                text = stringResource(R.string.install_access_profile_section).uppercase(),
                style = HavenType.tileLabel,
                color = h.muted,
                modifier = Modifier.padding(top = 18.dp, bottom = 4.dp)
            )
            Text(
                text = stringResource(R.string.install_access_profile_hint),
                style = HavenType.desc,
                color = h.text2,
                modifier = Modifier.padding(bottom = 10.dp)
            )
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                WorkspaceAccessProfile.entries
                    .filter { it.offeredForNewInstalls }
                    .forEach { profile ->
                        AccessProfileOption(
                            profile = profile,
                            selected = profile == state.selectedProfile,
                            onSelect = { onProfileChange(profile) }
                        )
                    }
            }
        }

        PermissionsCard(profile = state.selectedProfile)

        NoteRow(
            R.drawable.ic_haven_info,
            stringResource(R.string.install_access_profile_config_note)
        )
        NoteRow(
            R.drawable.ic_haven_info,
            stringResource(R.string.install_access_profile_network_note)
        )
        NoteRow(
            R.drawable.ic_haven_warning,
            stringResource(R.string.install_access_profile_sandbox_note),
            warning = true
        )

        if (summary?.reusedArchive == true && !summary.archiveVerified) {
            NoteRow(
                R.drawable.ic_haven_warning,
                stringResource(R.string.install_reuse_unverified),
                warning = true
            )
        }

        if (summary?.overwritesExisting == true) {
            NoteRow(
                R.drawable.ic_haven_warning,
                stringResource(R.string.install_overwrite_warning),
                warning = true
            )
        }

        Spacer(modifier = Modifier.height(20.dp))
    }
}

/**
 * The real starting permissions for the selected profile. These come from
 * [WorkspaceAccessPolicy.profileDefaults] plus the two profile-policy rules
 * (root emulation and custom bind mounts), so the screen cannot drift from the
 * permissions the coordinator actually persists.
 */
@Composable
private fun PermissionsCard(profile: WorkspaceAccessProfile) {
    val h = HavenTheme.colors
    HCard(modifier = Modifier.padding(top = 12.dp)) {
        Text(
            text = stringResource(R.string.workspace_permissions_title),
            style = HavenType.h3,
            color = h.text
        )
        Text(
            text = stringResource(profile.descriptionRes()),
            style = HavenType.desc,
            color = h.text2,
            modifier = Modifier.padding(top = 4.dp)
        )
        HHairline(modifier = Modifier.padding(top = 12.dp))

        val defaults = WorkspaceAccessPolicy.profileDefaults(profile)
        defaults.forEach { (featureId, enabled) ->
            featureTitleRes(featureId)?.let { titleRes ->
                PermissionRow(label = stringResource(titleRes), enabled = enabled)
            }
        }
        PermissionRow(
            label = stringResource(R.string.capability_root_emulation_title),
            enabled = WorkspaceAccessPolicy.rootEmulationAllowed(profile)
        )
        PermissionRow(
            label = stringResource(R.string.capability_custom_bind_mounts_title),
            enabled = WorkspaceAccessPolicy.customBindMountsAllowed(profile)
        )
    }
}

@Composable
private fun PermissionRow(label: String, enabled: Boolean) {
    val h = HavenTheme.colors
    Row(
        modifier = Modifier.padding(top = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Icon18(
            if (enabled) R.drawable.ic_haven_check else R.drawable.ic_haven_close,
            tint = if (enabled) h.primary else h.muted
        )
        Text(
            text = label,
            style = HavenType.desc,
            color = if (enabled) h.text else h.text2,
            modifier = Modifier.weight(1f)
        )
        Text(
            text = stringResource(
                if (enabled) R.string.workspace_permissions_profile_default_on
                else R.string.workspace_permissions_profile_default_off
            ),
            style = HavenType.small,
            color = if (enabled) h.primary else h.muted
        )
    }
}

private fun featureTitleRes(featureId: String): Int? = when (featureId) {
    "audio" -> R.string.feature_audio_title
    "clipboard" -> R.string.feature_clipboard_title
    "notifications" -> R.string.feature_notifications_title
    "open-url" -> R.string.feature_open_url_title
    "storage" -> R.string.feature_storage_title
    "ssh" -> R.string.feature_ssh_title
    "gpu" -> R.string.feature_gpu_title
    else -> null
}

/**
 * One access-profile choice. A real radio-style selection (role + selected
 * semantics, not a colour-only cue) with a plain-language description of the
 * practical difference.
 */
@Composable
private fun AccessProfileOption(
    profile: WorkspaceAccessProfile,
    selected: Boolean,
    onSelect: () -> Unit
) {
    val h = HavenTheme.colors
    val shape = RoundedCornerShape(HavenDim.rField)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(if (selected) h.tint else Color.Transparent)
            .border(
                width = if (selected) 2.dp else 1.dp,
                color = if (selected) h.primary else h.border,
                shape = shape
            )
            .selectable(
                selected = selected,
                role = Role.RadioButton,
                onClick = onSelect
            )
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Box(
            modifier = Modifier
                .padding(top = 2.dp)
                .size(18.dp)
                .clip(CircleShape)
                .border(
                    width = 1.5.dp,
                    color = if (selected) h.primary else h.border,
                    shape = CircleShape
                ),
            contentAlignment = Alignment.Center
        ) {
            if (selected) {
                Box(
                    modifier = Modifier
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(h.primary)
                )
            }
        }
        Column(modifier = Modifier.weight(1f)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = stringResource(profile.titleRes()),
                    style = HavenType.rowTitle,
                    color = h.text
                )
                if (profile == WorkspaceAccessProfile.RECOMMENDED) {
                    Text(
                        text = stringResource(R.string.install_access_profile_default).uppercase(),
                        style = HavenType.tileLabel,
                        color = h.primary
                    )
                }
            }
            Text(
                text = stringResource(profile.descriptionRes()),
                style = HavenType.desc,
                color = h.text2,
                modifier = Modifier.padding(top = 2.dp)
            )
        }
    }
}

private fun WorkspaceAccessProfile.titleRes(): Int = when (this) {
    WorkspaceAccessProfile.RESTRICTED -> R.string.install_access_profile_restricted_title
    WorkspaceAccessProfile.RECOMMENDED -> R.string.install_access_profile_recommended_title
    WorkspaceAccessProfile.EXTENDED -> R.string.install_access_profile_extended_title
    WorkspaceAccessProfile.LEGACY -> R.string.install_access_profile_legacy_title
}

private fun WorkspaceAccessProfile.descriptionRes(): Int = when (this) {
    WorkspaceAccessProfile.RESTRICTED -> R.string.install_access_profile_restricted_desc
    WorkspaceAccessProfile.RECOMMENDED -> R.string.install_access_profile_recommended_desc
    WorkspaceAccessProfile.EXTENDED -> R.string.install_access_profile_extended_desc
    WorkspaceAccessProfile.LEGACY -> R.string.install_access_profile_legacy_desc
}

// ── Stage 3 — real installation progress ────────────────────────────────────

@Composable
private fun InstallingStage(
    state: InstallFlowUiState,
    isLocalFile: Boolean,
    modifier: Modifier = Modifier
) {
    val scroll = rememberScrollState()
    val failed = state.phase == InstallFlowPhase.FAILED
    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(scroll)
            .padding(horizontal = HavenDim.screenH)
    ) {
        if (failed) {
            FailureCard(state = state)
        }

        ProgressCard(state = state, failed = failed)

        PipelineCard(
            state = state,
            isLocalFile = isLocalFile,
            failed = failed
        )

        Spacer(modifier = Modifier.height(20.dp))
    }
}

@Composable
private fun FailureCard(state: InstallFlowUiState) {
    val h = HavenTheme.colors
    HCard(
        modifier = Modifier.padding(top = 4.dp),
        color = h.redTint
    ) {
        Row(
            verticalAlignment = Alignment.Top,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            HRic(iconRes = R.drawable.ic_haven_warning, danger = true)
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.install_failed_title),
                    style = HavenType.h3,
                    color = h.red
                )
                Text(
                    text = state.failureReason.orEmpty(),
                    style = HavenType.desc,
                    color = h.text,
                    modifier = Modifier.padding(top = 4.dp)
                )
                state.lastStep?.let { step ->
                    Text(
                        text = stringResource(R.string.install_failed_step, stepLabel(step)),
                        style = HavenType.small,
                        color = h.text2,
                        modifier = Modifier.padding(top = 8.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun ProgressCard(state: InstallFlowUiState, failed: Boolean) {
    val h = HavenTheme.colors
    val step = state.step ?: state.lastStep
    val liveFraction = state.progress ?: state.lastProgress
    // A failed chart is never left sweeping: if no real fraction was ever
    // emitted, the bar is parked at zero while the failed row explains why.
    val fraction = when {
        failed -> liveFraction ?: 0f
        else -> state.progress
    }

    HCard(modifier = Modifier.padding(top = 12.dp)) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            if (failed) {
                HRic(iconRes = R.drawable.ic_haven_warning, danger = true)
            } else {
                HSpinner()
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.install_progress_overall),
                    style = HavenType.small,
                    color = h.muted
                )
                Text(
                    text = step?.let { stepLabel(it) }
                        ?: stringResource(R.string.install_step_analyzing),
                    style = HavenType.h3,
                    color = h.text,
                    modifier = Modifier.padding(top = 2.dp)
                )
            }
            Text(
                // The percentage always comes from a real fraction. A failed
                // flow whose bar was parked at zero must still print an em
                // dash rather than claim a measured 0%.
                text = liveFraction?.let { "${(it.coerceIn(0f, 1f) * 100).toInt()}%" } ?: "—",
                style = HavenType.num22,
                color = if (failed) h.red else h.text
            )
        }

        HProgress(
            fraction = fraction,
            big = true,
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 16.dp)
        )

        AnimatedVisibility(
            visible = !failed && state.currentEntryName != null,
            enter = fadeIn() + expandVertically(),
            exit = fadeOut() + shrinkVertically()
        ) {
            HMonoBlock(
                text = stringResource(R.string.install_processing_label) + " " +
                    state.currentEntryName.orEmpty(),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 14.dp),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }

        if (!failed) {
            Text(
                text = stringResource(R.string.install_keep_open_hint),
                style = HavenType.small,
                color = h.muted,
                modifier = Modifier.padding(top = 12.dp)
            )
        }
    }
}

@Composable
private fun PipelineCard(
    state: InstallFlowUiState,
    isLocalFile: Boolean,
    failed: Boolean
) {
    val h = HavenTheme.colors
    val reused = state.summary?.reusedArchive == true
    val stages = InstallWizardModel.pipelineStages(
        currentStep = state.step,
        lastKnownStep = state.lastStep,
        failed = failed,
        complete = false,
        includeDownload = !isLocalFile && !reused
    )

    HCard(modifier = Modifier.padding(top = 12.dp)) {
        Text(
            text = stringResource(R.string.install_progress_stages),
            style = HavenType.h3,
            color = h.text
        )
        stages.forEachIndexed { index, stage ->
            if (index == 0) {
                Spacer(modifier = Modifier.height(6.dp))
            } else {
                HHairline(modifier = Modifier.padding(vertical = 2.dp))
            }
            PipelineRow(
                index = index,
                step = stage.step,
                status = stage.status
            )
        }
    }
}

@Composable
private fun PipelineRow(
    index: Int,
    step: InstallStep,
    status: PipelineStageStatus
) {
    val h = HavenTheme.colors
    val label = stepLabel(step)
    val statusText = when (status) {
        PipelineStageStatus.WAITING -> stringResource(R.string.install_stage_waiting)
        PipelineStageStatus.ACTIVE -> stringResource(R.string.haven_status_running)
        PipelineStageStatus.DONE -> stringResource(R.string.common_done)
        PipelineStageStatus.FAILED -> stringResource(R.string.install_stage_failed)
    }
    Row(
        modifier = Modifier.padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        when (status) {
            PipelineStageStatus.ACTIVE -> HSpinner(small = true)
            PipelineStageStatus.DONE -> HRic(
                iconRes = R.drawable.ic_haven_check,
                tinted = true,
                size = 30.dp,
                iconSize = 15.dp
            )
            PipelineStageStatus.FAILED -> HRic(
                iconRes = R.drawable.ic_haven_warning,
                danger = true,
                size = 30.dp,
                iconSize = 15.dp
            )
            PipelineStageStatus.WAITING -> Box(
                modifier = Modifier
                    .size(30.dp)
                    .clip(CircleShape)
                    .background(h.surface2),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = (index + 1).toString(),
                    style = HavenType.mono12,
                    color = h.muted
                )
            }
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = label,
                style = HavenType.rowTitle,
                color = when (status) {
                    PipelineStageStatus.FAILED -> h.red
                    PipelineStageStatus.WAITING -> h.muted
                    else -> h.text
                }
            )
            if (status == PipelineStageStatus.ACTIVE || status == PipelineStageStatus.FAILED) {
                Text(
                    text = stepDescription(step),
                    style = HavenType.small,
                    color = h.text2,
                    modifier = Modifier.padding(top = 2.dp)
                )
            }
        }
        Text(
            text = statusText,
            style = HavenType.small,
            color = when (status) {
                PipelineStageStatus.FAILED -> h.red
                PipelineStageStatus.ACTIVE -> h.primary
                PipelineStageStatus.DONE -> h.text2
                PipelineStageStatus.WAITING -> h.muted
            }
        )
    }
}

// ── Stage 4 — verified completion ───────────────────────────────────────────

@Composable
private fun CompleteStage(
    state: InstallFlowUiState,
    isLocalFile: Boolean,
    modifier: Modifier = Modifier
) {
    val h = HavenTheme.colors
    val summary = state.summary
    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = HavenDim.screenH)
    ) {
        HCard {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                DistroGlyph(
                    distroId = summary?.identity?.distroId,
                    isLocalFile = isLocalFile
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = summary?.distroLabel
                            ?: stringResource(R.string.install_source_unknown),
                        style = HavenType.h3,
                        color = h.text
                    )
                    Text(
                        text = listOfNotNull(
                            summary?.version?.takeIf { it.isNotBlank() },
                            summary?.identity?.arch?.abi?.takeIf { it.isNotBlank() }
                        ).joinToString(" · "),
                        style = HavenType.desc,
                        color = h.text2,
                        modifier = Modifier.padding(top = 2.dp)
                    )
                }
            }
            HPill(
                text = stringResource(R.string.install_readiness_complete),
                color = h.primary,
                container = h.tint,
                withDot = true,
                compact = true,
                modifier = Modifier.padding(top = 12.dp)
            )
        }

        HCard(modifier = Modifier.padding(top = 12.dp)) {
            Text(
                text = stringResource(R.string.install_complete_environment),
                style = HavenType.h3,
                color = h.text
            )
            HHairline(modifier = Modifier.padding(top = 12.dp))

            CompletionRow(
                R.string.install_workspace_name,
                state.workspaceName.ifBlank { summary?.containerCode.orEmpty() }
            )
            CompletionRow(
                R.string.install_access_profile_section,
                stringResource(state.selectedProfile.titleRes())
            )
            summary?.let { facts ->
                CompletionRow(R.string.install_architecture, facts.identity.arch.abi)
                CompletionRow(
                    R.string.install_archive_size,
                    FileSizeFormatter.format(facts.archiveBytes)
                )
                CompletionRow(
                    R.string.install_entries,
                    stringResource(R.string.install_entries_value, facts.totalEntries)
                )
                CompletionRow(
                    R.string.install_required_storage,
                    FileSizeFormatter.format(facts.requiredStorageBytes)
                )
                CompletionRow(
                    R.string.install_readiness_integrity,
                    stringResource(
                        if (facts.archiveVerified) R.string.install_readiness_integrity_verified
                        else R.string.install_readiness_integrity_none
                    )
                )
            }
            CompletionRow(
                R.string.install_complete_validation,
                stringResource(R.string.install_complete_validated)
            )
        }

        if (summary?.reusedArchive == true) {
            NoteRow(
                R.drawable.ic_haven_check,
                stringResource(R.string.install_reuse_note)
            )
        }
        // The same limitation the access stage states, so the final screen
        // does not read as a stronger security promise than the selection.
        NoteRow(
            R.drawable.ic_haven_warning,
            stringResource(R.string.install_access_profile_sandbox_note),
            warning = true
        )

        Spacer(modifier = Modifier.height(20.dp))
    }
}

@Composable
private fun CompletionRow(labelRes: Int, value: String) {
    val h = HavenTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 10.dp),
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text(
            text = stringResource(labelRes),
            style = HavenType.small,
            color = h.muted,
            modifier = Modifier.weight(1f)
        )
        Text(
            text = value,
            style = HavenType.desc,
            color = h.text2,
            textAlign = TextAlign.End
        )
    }
}

// ── Shared pieces ───────────────────────────────────────────────────────────

@Composable
private fun BusyRootFsBody(
    reason: String,
    activeTitle: String?,
    onClose: () -> Unit,
    modifier: Modifier = Modifier
) {
    val h = HavenTheme.colors
    Column(
        modifier = modifier
            .verticalScroll(rememberScrollState())
            .padding(horizontal = HavenDim.screenH),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        HCard {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                HSpinner()
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.install_busy_title),
                        style = HavenType.h3,
                        color = h.text
                    )
                    Text(
                        text = reason.ifBlank { stringResource(R.string.install_busy_body) },
                        style = HavenType.desc,
                        color = h.text2,
                        modifier = Modifier.padding(top = 4.dp)
                    )
                }
            }
            activeTitle?.takeIf { it.isNotBlank() }?.let { title ->
                Text(
                    text = title,
                    style = HavenType.mono12,
                    color = h.muted,
                    modifier = Modifier.padding(top = 12.dp)
                )
            }
            Text(
                text = stringResource(R.string.install_busy_hint),
                style = HavenType.small,
                color = h.muted,
                modifier = Modifier.padding(top = 14.dp)
            )
        }
        HButton(
            label = stringResource(R.string.common_back),
            onClick = onClose,
            variant = HavenButtonVariant.SECONDARY,
            modifier = Modifier.padding(top = 18.dp)
        )
    }
}

/**
 * What is about to be installed — the concept's identity card: glyph + name +
 * source line, a hairline, then the six icon-labeled facts. Rendered in every
 * stage, with the fact rows appearing as analysis produces them; it never
 * collapses or moves once analysis finishes.
 *
 * Kept visually and structurally unchanged from the original install screen.
 */
@Composable
private fun RootFilesystemCard(
    summary: InstallSummary?,
    sourceLabel: String?,
    isLocalFile: Boolean,
    analyzing: Boolean,
    step: InstallStep?,
    progress: Float?
) {
    val h = HavenTheme.colors
    val motions = LocalHavenMotions.current
    HCard {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            DistroGlyph(
                distroId = summary?.identity?.distroId,
                isLocalFile = isLocalFile
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = summary?.distroLabel
                        ?: sourceLabel
                        ?: stringResource(R.string.install_source_unknown),
                    style = HavenType.h3,
                    color = h.text,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = stringResource(
                        if (isLocalFile) R.string.install_source_local else R.string.install_source_catalog
                    ),
                    style = HavenType.desc,
                    color = h.text2,
                    modifier = Modifier.padding(top = 3.dp)
                )
            }
        }

        // Analysis in flight: the real step + the real percentage, or an
        // explicit em dash when the source reported no size.
        AnimatedVisibility(
            visible = analyzing,
            enter = fadeIn(motions.enter) + expandVertically(motions.enterSpec()),
            exit = fadeOut(motions.exit) + shrinkVertically(motions.exitSpec())
        ) {
            Row(
                modifier = Modifier.padding(top = 18.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                HSpinner(small = true)
                Text(
                    text = stepLabel(step ?: InstallStep.ANALYZING),
                    style = HavenType.desc,
                    color = h.text2,
                    modifier = Modifier.weight(1f)
                )
                Text(
                    text = progress?.let { "${(it * 100).toInt()}%" } ?: "—",
                    style = HavenType.descMono,
                    color = h.text2
                )
            }
        }

        AnimatedVisibility(
            visible = summary != null,
            enter = fadeIn(motions.enter) + expandVertically(motions.enterSpec()),
            exit = fadeOut(motions.exit) + shrinkVertically(motions.exitSpec())
        ) {
            if (summary != null) RootFilesystemFacts(summary)
        }
    }
}

@Composable
private fun RootFilesystemFacts(summary: InstallSummary) {
    val h = HavenTheme.colors
    Column {
        HHairline(modifier = Modifier.padding(top = 16.dp))
        // The facts unique to this card — each with its own `.ric` icon tile.
        // Distribution and free storage already appear above (source header
        // and readiness card), so this card does not repeat them.
        FactRow(R.drawable.ic_haven_cpu, stringResource(R.string.install_architecture), summary.identity.arch.abi, mono = true)
        FactRow(R.drawable.ic_haven_box, stringResource(R.string.install_archive_size), FileSizeFormatter.format(summary.archiveBytes))
        FactRow(R.drawable.ic_haven_file, stringResource(R.string.install_entries), stringResource(R.string.install_entries_value, summary.totalEntries))
        FactRow(R.drawable.ic_haven_storage, stringResource(R.string.install_required_storage), FileSizeFormatter.format(summary.requiredStorageBytes))

        // the author's own description, when the image declared one.
        summary.description?.takeIf { it.isNotBlank() }?.let { description ->
            Text(
                text = stringResource(R.string.install_description_label),
                style = HavenType.small,
                color = h.muted,
                modifier = Modifier.padding(top = 14.dp)
            )
            Text(
                text = description,
                style = HavenType.desc,
                color = h.text2,
                modifier = Modifier.padding(top = 4.dp)
            )
        }

        // whether the facts above were READ from the image or
        // inferred — kept verbatim, including the native/legacy distinction.
        if (summary.declaredMetadata != null) {
            NoteRow(R.drawable.ic_haven_info, stringResource(R.string.install_declared_note))
        } else if (summary.metadataSource != null) {
            NoteRow(R.drawable.ic_haven_info, stringResource(R.string.install_legacy_declared_note))
        }
        if (!summary.detected) {
            NoteRow(R.drawable.ic_haven_warning, stringResource(R.string.install_undetected_note), warning = true)
        }
        summary.declarationWarnings.forEach { warning ->
            NoteRow(R.drawable.ic_haven_warning, warning, warning = true)
        }
    }
}

/**
 * Explains the two facts a user needs while a foreground download is running:
 * leaving the screen does not stop it, and a disabled notification permission
 * hides (but does not stop) the progress notification.
 */
@Composable
private fun DownloadNotificationNotice() {
    val context = LocalContext.current
    if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) {
        NoteRow(
            R.drawable.ic_haven_warning,
            stringResource(R.string.install_download_notifications_blocked),
            warning = true
        )
    }
    NoteRow(
        R.drawable.ic_haven_info,
        stringResource(R.string.install_download_background_hint)
    )
}

/**
 * The distro identity when the analysis identified one: the distribution's
 * official logo, drawn directly on the card surface — no tile, no tint (see
 * [DistroLogo]). An unidentified image keeps the neutral source icon tile; no
 * generic "Linux" glyph for an image we can't name, the same rule
 * [com.fem.linexa.ui.components.DistroIcons] encodes.
 */
@Composable
private fun DistroGlyph(
    distroId: RootFsProbe.DistroId?,
    isLocalFile: Boolean
) {
    val catalogId = catalogIdOf(distroId)
    if (catalogId != null) {
        DistroLogo(distroId = catalogId, size = HavenDim.glyph)
    } else {
        val iconRes = if (isLocalFile) R.drawable.ic_haven_file else R.drawable.ic_haven_download
        HRic(iconRes = iconRes, size = HavenDim.glyph)
    }
}

@Composable
private fun FactRow(
    iconRes: Int,
    label: String,
    value: String,
    modifier: Modifier = Modifier,
    mono: Boolean = false,
    tinted: Boolean = false
) {
    HFactRow(
        icon = { HRic(iconRes = iconRes, tinted = tinted) },
        label = label,
        value = value,
        modifier = modifier
    )
}

@Composable
private fun NoteRow(
    iconRes: Int,
    text: String,
    warning: Boolean = false
) {
    val h = HavenTheme.colors
    Row(
        modifier = Modifier.padding(top = 14.dp),
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Icon18(iconRes, tint = if (warning) h.amber else h.text2)
        Text(
            text = text,
            style = HavenType.small,
            color = if (warning) h.amber else h.text2
        )
    }
}

@Composable
private fun Icon18(iconRes: Int, tint: Color) {
    Icon(
        painter = painterResource(iconRes),
        contentDescription = null,
        tint = tint,
        modifier = Modifier.size(18.dp)
    )
}

/** Catalog id for a probed distro — the key [DistroIcons]/[havenDistroColor] index by. */
private fun catalogIdOf(distroId: RootFsProbe.DistroId?): String? = when (distroId) {
    RootFsProbe.DistroId.DEBIAN -> "debian"
    RootFsProbe.DistroId.UBUNTU -> "ubuntu"
    RootFsProbe.DistroId.ALPINE -> "alpine"
    RootFsProbe.DistroId.ARCH -> "archlinux"
    RootFsProbe.DistroId.FEDORA -> "fedora"
    RootFsProbe.DistroId.OTHER, null -> null
}

@Composable
private fun stepLabel(step: InstallStep): String = stringResource(
    when (step) {
        InstallStep.DOWNLOADING -> R.string.install_step_downloading
        InstallStep.ANALYZING -> R.string.install_step_analyzing
        InstallStep.EXTRACTING -> R.string.install_step_extracting
        InstallStep.FIXING -> R.string.install_step_fixing
        InstallStep.FINALIZING -> R.string.install_step_finalizing
        InstallStep.VERIFYING -> R.string.install_step_verifying
    }
)

@Composable
private fun stepDescription(step: InstallStep): String = stringResource(
    when (step) {
        InstallStep.DOWNLOADING -> R.string.install_step_desc_downloading
        InstallStep.ANALYZING -> R.string.install_step_desc_analyzing
        InstallStep.EXTRACTING -> R.string.install_step_desc_extracting
        InstallStep.FIXING -> R.string.install_step_desc_fixing
        InstallStep.FINALIZING -> R.string.install_step_desc_finalizing
        InstallStep.VERIFYING -> R.string.install_step_desc_verifying
    }
)
