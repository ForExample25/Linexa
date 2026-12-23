package com.fem.linexa.ui.screens.workspace

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.fem.linexa.R
import com.fem.linexa.data.Workspace
import com.fem.linexa.domain.launcher.AppEnvironment
import com.fem.linexa.domain.launcher.LauncherApp
import com.fem.linexa.domain.launcher.LauncherCompatibility
import com.fem.linexa.service.commands.QuickDistroKeys
import com.fem.linexa.service.installer.AppInstallCoordinator
import com.fem.linexa.service.runtime.RuntimeBinder
import com.fem.linexa.ui.components.haven.HButton
import com.fem.linexa.ui.components.haven.HDialog
import com.fem.linexa.ui.components.haven.HEmpty
import com.fem.linexa.ui.components.haven.HLoading
import com.fem.linexa.ui.components.haven.HProgress
import com.fem.linexa.ui.components.haven.HSubHeader
import com.fem.linexa.ui.components.haven.HavenButtonSize
import com.fem.linexa.ui.components.haven.HavenButtonVariant
import com.fem.linexa.ui.components.haven.HavenScreen
import com.fem.linexa.ui.components.haven.HCard
import com.fem.linexa.ui.components.haven.LocalHavenMotions
import com.fem.linexa.ui.components.haven.RestoreFocusAfterDialog
import com.fem.linexa.ui.theme.haven.HavenDim
import com.fem.linexa.ui.theme.haven.HavenTheme
import com.fem.linexa.ui.theme.haven.HavenType

/**
 * / — one catalog app's details destination.
 *
 *  delivered the route, the shared ViewModel and the two entry points.
 *  owns the information architecture: a single [LazyColumn] (never a
 * LazyColumn inside a scrollable Column — the recorded crash class), a fixed
 * back header, a keyed header/overview/status section, and explicit
 * Loading / Checking / Error / NotFound containers.
 *
 *  adds the lifecycle actions as a direct rendering of
 * [AppStatePolicy.actions]: one primary (Install/Retry/Open/progress), the
 * secondary Cancel and Uninstall controls, and a disabled Uninstall with its
 * localized reason while a live session exists. The screen owns no action
 * rule of its own; "Refresh status" remains the recovery control for an
 * unmeasured or failed state.
 *
 *  appends a keyed `logs` section with the coordinator's bounded recent
 * output (the buffer keeps only 2,000 characters, so the label says "recent"),
 * selectable text, Copy and the manager's exact failure message. The page's
 * one `LazyColumn` remains the only vertical scroller; new lines are followed
 * only while the user is already at the end.
 *
 * ## State truth
 *
 * The page reads the same [AppInstallTracker] instance the Apps tab uses, so a
 * refresh here updates the detail page without a second probe owner. On a
 * process-restored direct entry the tracker has no corpus yet; this screen
 * attaches and publishes the shared catalog itself, exactly like the Apps
 * host.
 *
 * ## RTL and motion
 *
 * Layout direction is inherited from `LinexaTheme` (Persian is RTL): the page
 * never forces a direction and uses start/end padding only, so the badge,
 * text and action mirror with the locale. 's version/architecture rows
 * use the mono style, which is deliberately LTR technical content.
 *
 * All motion comes from [LocalHavenMotions]: the page transition uses its
 * fade spec and the status colour uses its selection spec. Under the system
 * "remove animations" scale every duration is already zero, so no separate
 * reduced-motion branch is needed here.
 */
@Composable
fun AppDetailScreen(
    workspace: Workspace,
    appId: String,
    launcherViewModel: AppLauncherViewModel,
    installTracker: AppInstallTracker,
    binder: RuntimeBinder?,
    /**
     * the same resolved capabilities the Apps tab compares catalog
     * metadata against. Passed rather than re-read so the details page and the
     * tile cannot disagree about a libc/desktop warning.
     */
    featureToggles: Map<String, Boolean>,
    desktopEnabled: Boolean,
    onBack: () -> Unit,
    // focus the existing terminal a Running app owns. The graph owns
    // the terminal overlay state, so this screen reports the session id only.
    onOpenSession: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val state by launcherViewModel.state.collectAsState()
    val measured by installTracker.states.collectAsState()
    val probing by installTracker.probing.collectAsState()
    val launchedTerminal by launcherViewModel.launchedTerminal.collectAsState()
    val motions = LocalHavenMotions.current

    // measured comparison facts for the catalog metadata. libc comes
    // from the resolved distro branch; desktop/GPU/storage availability from
    // the same toggles the Features UI renders. Unknown stays null, so the
    // metadata panel cannot invent a warning (or a green "compatible").
    val appEnvironment = remember(
        workspace.id,
        workspace.distroId,
        workspace.distroCode,
        workspace.distroName,
        desktopEnabled,
        featureToggles
    ) {
        LauncherCompatibility.environmentFor(
            distroKey = QuickDistroKeys.distroKey(
                declaredDistroId = workspace.distroCode,
                catalogId = workspace.distroId,
                probedName = workspace.distroName
            ),
            featureToggles = featureToggles,
            desktopAvailable = desktopEnabled
        )
    }

    // An Install/Open tap launches asynchronously. The Apps grid normally
    // consumes this one-shot id; while Details is on top it must do so itself,
    // otherwise the launch would open a session the user cannot see.
    LaunchedEffect(launchedTerminal) {
        val terminalId = launchedTerminal ?: return@LaunchedEffect
        launcherViewModel.consumeLaunchedTerminal()
        onOpenSession(terminalId)
    }

    // The Apps grid is not composed while this destination is on top. On a
    // process-restored direct entry this is the only attach call, so it also
    // resolves the distro branch and the corpus — the same helper the grid
    // uses, never a second catalog path.
    LaunchedEffect(workspace.id, binder, installTracker) {
        if (binder != null) {
            launcherViewModel.attachWorkspace(workspace, binder)
            installTracker.attach(workspace.id, binder)
            installTracker.observeJobs()
        }
    }
    // The tracker measures only the corpus it was handed. When Details is
    // opened from the grid the list is already published (setApps is a no-op);
    // on a restored direct entry this is the publisher that lets Refresh work.
    LaunchedEffect(state.catalogReady, state.apps) {
        if (state.catalogReady) installTracker.setApps(state.apps.map { it.app })
    }

    val model = AppDetailModel.resolve(appId, state)

    HavenScreen(modifier = modifier) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .navigationBarsPadding()
        ) {
            HSubHeader(
                title = stringResource(R.string.app_detail_title),
                subtitle = workspace.name,
                subtitleMono = true,
                onBack = onBack,
                backContentDescription = stringResource(R.string.common_back)
            )
            AnimatedContent(
                targetState = model,
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                transitionSpec = {
                    fadeIn(motions.fade) togetherWith fadeOut(motions.fade)
                },
                contentKey = { it.contentKey },
                label = "app-detail-page"
            ) { target ->
                when (target) {
                    AppDetailModel.Loading -> HLoading(
                        label = stringResource(R.string.app_detail_loading)
                    )
                    is AppDetailModel.NotFound -> HEmpty(
                        title = stringResource(R.string.app_detail_not_found_title),
                        description = stringResource(R.string.app_detail_not_found_message),
                        iconRes = R.drawable.ic_haven_warning,
                        actionLabel = stringResource(R.string.common_back),
                        onAction = onBack
                    )
                    is AppDetailModel.Found -> AppDetailBody(
                        row = target.row,
                        launcherViewModel = launcherViewModel,
                        environment = appEnvironment,
                        appState = state,
                        // The tracker answers after a refresh even while the
                        // grid is gone; the adopted row is the fallback for a
                        // page opened before the tracker re-publishes.
                        measuredInstalled = measured[target.row.app.id] ?: target.row.installed,
                        probing = probing,
                        onBack = onBack,
                        onRefresh = { installTracker.refresh(force = true) },
                        onInstall = { launcherViewModel.install(target.row.app) },
                        onCancelInstall = { launcherViewModel.cancelJob(target.row.app) },
                        onLaunch = { launcherViewModel.launch(target.row.app) },
                        onUninstall = { launcherViewModel.uninstall(target.row.app) },
                        onOpenSession = onOpenSession
                    )
                }
            }
        }
    }
}

/**
 * The content container: ONE LazyColumn, with every section appended as a
 * keyed item (logs, run settings, metadata). Keeping the
 * status/error section inside the same list means no nested scroll container
 * can be introduced by a new section.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun AppDetailBody(
    row: AppLauncherViewModel.AppRow,
    launcherViewModel: AppLauncherViewModel,
    environment: AppEnvironment,
    appState: AppLauncherViewModel.LauncherState,
    measuredInstalled: AppInstallTracker.InstalledState,
    probing: Boolean,
    onBack: () -> Unit,
    onRefresh: () -> Unit,
    onInstall: () -> Unit,
    onCancelInstall: () -> Unit,
    onLaunch: () -> Unit,
    onUninstall: () -> Unit,
    onOpenSession: (String) -> Unit
) {
    val h = HavenTheme.colors
    val motions = LocalHavenMotions.current
    val app = row.app
    val job = appState.jobs.firstOrNull { it.app.id == app.id }
    // one list state powers the polite follow. `followLog` flips only
    // when a scroll ends: true only if the page is already at its end. Content
    // growth itself never flips it, so a user reading the header is not yanked
    // to the log by a new package-manager line.
    val listState = rememberLazyListState()
    val logAnchor = remember { BringIntoViewRequester() }
    var followLog by rememberSaveable(app.id) { mutableStateOf(false) }
    LaunchedEffect(listState) {
        snapshotFlow { listState.isScrollInProgress }.collect { scrolling ->
            if (!scrolling && listState.layoutInfo.totalItemsCount > 0) {
                followLog = !listState.canScrollForward
            }
        }
    }
    LaunchedEffect(job?.output) {
        if (followLog && !job?.output.isNullOrBlank()) {
            logAnchor.bringIntoView()
        }
    }
    val mapped = AppStates.map(
        installed = measuredInstalled,
        job = job,
        runningTerminal = appState.running[app.id]?.let(::RunningTerminal),
        pending = appState.pending[app.id]
    )
    val matrix = AppStatePolicy.actions(
        state = mapped,
        hasLaunchCommand = AppStatePolicy.hasLaunchCommand(app)
    )
    val status = AppDetailStatus.of(mapped)
    val statusLabel = detailStatusText(status)
    // Uninstall is always a two-step action; the dialog is the second step.
    // A stale open dialog is safe because the ViewModel re-checks the matrix.
    var confirmUninstall by rememberSaveable(app.id) { mutableStateOf(false) }
    // after Cancel/Back dismisses the dialog, focus returns to the
    // Uninstall control that opened it. Confirming the removal does not
    // restore focus to a button that is about to disappear.
    val uninstallFocus = remember { FocusRequester() }
    var restoreUninstallFocus by remember { mutableStateOf(false) }
    RestoreFocusAfterDialog(
        focus = uninstallFocus,
        restore = restoreUninstallFocus,
        onRestored = { restoreUninstallFocus = false }
    )
    val failureMessage = AppDetailStatus.messageOf(mapped)
    val statusColor by animateColorAsState(
        targetValue = when {
            status.isFailure -> h.red
            status == AppDetailStatus.CHECKING || status == AppDetailStatus.INTERRUPTED -> h.muted
            else -> h.text2
        },
        animationSpec = motions.selection,
        label = "app-detail-status-color"
    )
    // Checking and Interrupted render no button here: their recovery is the
    // status-action card's Refresh. Everything else that the matrix makes
    // visible gets its control in the actions card.
    val hasActionSection =
        matrix.primary == AppStatePolicy.Action.INSTALL ||
            matrix.primary == AppStatePolicy.Action.RETRY ||
            matrix.primary == AppStatePolicy.Action.OPEN ||
            AppStatePolicy.Action.UNINSTALL in matrix.secondary ||
            AppStatePolicy.Action.CANCEL in matrix.secondary ||
            AppStatePolicy.showsProgress(mapped)

    LazyColumn(
        state = listState,
        modifier = Modifier
            .fillMaxSize()
            // Escape goes back. A dialog is a separate window and
            // handles its own Escape; while the page has focus this mirrors
            // the header's Back action.
            .onPreviewKeyEvent { event ->
                if (event.type == KeyEventType.KeyUp && event.key == Key.Escape) {
                    onBack()
                    true
                } else {
                    false
                }
            },
        // start/end only: the list mirrors with the inherited layout direction.
        contentPadding = PaddingValues(
            start = HavenDim.screenH,
            end = HavenDim.screenH,
            top = 6.dp,
            bottom = 32.dp
        ),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        item(key = "header") {
            HCard(tight = true) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(18.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(16.dp)
                    ) {
                        LauncherBadge(
                            appId = app.id,
                            spec = LauncherIconCatalog.resolve(app),
                            status = AppStatePolicy.tileStatus(mapped),
                            size = 72.dp
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = app.name,
                                style = HavenType.h2,
                                color = h.text,
                                modifier = Modifier.semantics { heading() }
                            )
                            app.category?.let { category ->
                                Text(
                                    text = launcherCategoryLabel(app.categoryId, category),
                                    style = HavenType.desc,
                                    color = h.muted,
                                    modifier = Modifier.padding(top = 4.dp)
                                )
                            }
                            Text(
                                text = statusLabel,
                                style = HavenType.small,
                                color = statusColor,
                                modifier = Modifier
                                    .padding(top = 8.dp)
                                    // an install/check transition is
                                    // announced without stealing focus.
                                    .semantics { liveRegion = LiveRegionMode.Polite }
                            )
                        }
                    }
                    if (probing) {
                        HProgress(
                            fraction = null,
                            modifier = Modifier
                                .padding(top = 14.dp)
                                .semantics {
                                    contentDescription = statusLabel
                                    progressBarRangeInfo = ProgressBarRangeInfo.Indeterminate
                                    liveRegion = LiveRegionMode.Polite
                                }
                        )
                    }
                }
            }
        }

        if (hasActionSection) {
            item(key = "actions") {
                AppDetailActions(
                    app = app,
                    state = mapped,
                    job = job,
                    matrix = matrix,
                    onInstall = onInstall,
                    onCancelInstall = onCancelInstall,
                    onLaunch = onLaunch,
                    onOpenSession = onOpenSession,
                    uninstallFocus = uninstallFocus,
                    onUninstall = {
                        // focus the trigger while the page still owns
                        // window focus, so the page has a focused node to
                        // restore when the dialog window goes away.
                        runCatching { uninstallFocus.requestFocus() }
                        confirmUninstall = true
                    }
                )
            }
        }

        item(key = "overview") {
            HCard(tight = true) {
                Column(modifier = Modifier.padding(18.dp)) {
                    Text(
                        text = stringResource(R.string.app_detail_overview),
                        style = HavenType.title,
                        color = h.text,
                        modifier = Modifier.semantics { heading() }
                    )
                    val description = app.description?.takeIf { it.isNotBlank() }
                    Text(
                        text = description ?: stringResource(R.string.app_detail_no_description),
                        style = HavenType.body,
                        color = if (description == null) h.muted else h.text2,
                        modifier = Modifier.padding(top = 8.dp)
                    )
                }
            }
        }

        // declared catalog metadata (publisher, size, prerequisites,
        // arch/libc, requirements) and the measured installed version. Rows
        // with no declaration are absent; a mismatch carries its real reason.
        // The coordinator's post-install/update measurement is preferred so
        // the card does not repeat a probe it already ran.
        item(key = "metadata") {
            AppMetadataCard(
                app = app,
                environment = environment,
                measuredInstalled = measuredInstalled,
                reportedVersion = job?.versionAfter?.toString(),
                probeVersion = { launcherViewModel.measureInstalledVersion(app) }
            )
        }

        // the run-settings editor edits the non-secret half of the
        // app's launch profile (cwd, one-argument-per-line args, variable
        // names, emulated root and the fixed terminal mode). Env values are
        // never read back into this surface.
        item(key = "run-settings") {
            AppRunSettingsCard(app = app, viewModel = launcherViewModel)
        }

        // the coordinator's bounded tail, selectable and copyable. It is
        // an item of the same list — never a nested scroller. Shown for every
        // live/finished job so a failure's output is not lost after the
        // progress bar disappears.
        if (job != null) {
            item(key = "logs") {
                AppLogsCard(
                    job = job,
                    anchor = Modifier.bringIntoViewRequester(logAnchor)
                )
            }
        }

        // a measured state that cannot answer yet gets an explicit,
        // recoverable section. Unknown is never rendered as "not installed";
        // Failed/Cancelled keep the manager's own reason instead of a generic
        // one, and Interrupted asks for a re-measure before any future action.
        if (status.needsRefresh) {
            item(key = "status-action") {
                HCard(tight = true) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(18.dp)
                    ) {
                        Text(
                            text = statusActionTitle(status),
                            style = HavenType.title,
                            color = if (status.isFailure) h.red else h.text,
                            modifier = Modifier.semantics { heading() }
                        )
                        statusActionBody(status, failureMessage)?.let { body ->
                            Text(
                                text = body,
                                style = HavenType.body,
                                color = h.text2,
                                modifier = Modifier
                                    .padding(top = 8.dp)
                                    .semantics {
                                        if (status.isFailure) {
                                            liveRegion = LiveRegionMode.Polite
                                        }
                                    }
                            )
                        }
                        HButton(
                            label = stringResource(R.string.app_detail_refresh_status),
                            onClick = onRefresh,
                            variant = HavenButtonVariant.SECONDARY,
                            size = HavenButtonSize.DEFAULT,
                            modifier = Modifier.padding(top = 14.dp)
                        )
                    }
                }
            }
        }
    }

    // The second step of Uninstall. It is reachable only through the matrix,
    // and the ViewModel re-checks the same matrix before removing packages.
    if (confirmUninstall) {
        HDialog(
            title = stringResource(R.string.launcher_uninstall_title, app.name),
            body = if (mapped is AppState.Running) {
                stringResource(R.string.launcher_uninstall_running_message, app.name)
            } else {
                stringResource(R.string.launcher_uninstall_message, app.name)
            },
            onDismiss = {
                confirmUninstall = false
                restoreUninstallFocus = true
            },
            actions = {
                HButton(
                    label = stringResource(R.string.common_cancel),
                    onClick = {
                        confirmUninstall = false
                        restoreUninstallFocus = true
                    },
                    variant = HavenButtonVariant.SECONDARY
                )
                HButton(
                    label = stringResource(R.string.launcher_uninstall_action),
                    onClick = {
                        confirmUninstall = false
                        onUninstall()
                    },
                    variant = HavenButtonVariant.DANGER
                )
            }
        )
    }
}

/**
 * the actions card, rendered directly from [AppStatePolicy.ActionMatrix].
 *
 * The screen adds no lifecycle rule: the primary control is the matrix primary
 * (the two progress/checking primaries are represented by the progress line and
 * the status-action card instead of a dead button), and the secondary controls
 * are the matrix secondary actions. `VIEW_DETAILS` is dropped because this page
 * already is the details surface. A disabled action stays visible with the
 * policy's reason, localized by [disabledReasonText].
 */
@Composable
private fun AppDetailActions(
    app: LauncherApp,
    state: AppState,
    job: AppInstallCoordinator.JobState?,
    matrix: AppStatePolicy.ActionMatrix,
    onInstall: () -> Unit,
    onCancelInstall: () -> Unit,
    onLaunch: () -> Unit,
    onOpenSession: (String) -> Unit,
    uninstallFocus: FocusRequester,
    onUninstall: () -> Unit
) {
    val h = HavenTheme.colors
    HCard(tight = true) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(18.dp)
        ) {
            Text(
                text = stringResource(R.string.app_detail_actions),
                style = HavenType.title,
                color = h.text,
                modifier = Modifier.semantics { heading() }
            )
            when (matrix.primary) {
                AppStatePolicy.Action.INSTALL,
                AppStatePolicy.Action.RETRY -> {
                    HButton(
                        label = if (matrix.primary == AppStatePolicy.Action.RETRY) {
                            stringResource(R.string.common_retry)
                        } else {
                            stringResource(R.string.launcher_sheet_install_button, app.name)
                        },
                        onClick = onInstall,
                        variant = HavenButtonVariant.PRIMARY,
                        block = true,
                        modifier = Modifier.padding(top = 12.dp)
                    )
                }
                AppStatePolicy.Action.OPEN -> {
                    if (state is AppState.Running) {
                        HButton(
                            label = stringResource(R.string.app_detail_open_session),
                            onClick = { onOpenSession(state.terminalId) },
                            variant = HavenButtonVariant.PRIMARY,
                            block = true,
                            modifier = Modifier.padding(top = 12.dp)
                        )
                    } else {
                        HButton(
                            label = stringResource(R.string.launcher_sheet_open_button, app.name),
                            onClick = onLaunch,
                            variant = HavenButtonVariant.PRIMARY,
                            block = true,
                            modifier = Modifier.padding(top = 12.dp)
                        )
                    }
                }
                AppStatePolicy.Action.VIEW_PROGRESS -> {
                    // Indeterminate on purpose: apt/npm do not report a real
                    // fraction, and the manager's tail is the honest signal.
                    val waiting = stringResource(R.string.app_detail_progress_waiting)
                    HProgress(
                        fraction = null,
                        modifier = Modifier
                            .padding(top = 12.dp)
                            .semantics {
                                contentDescription = waiting
                                progressBarRangeInfo = ProgressBarRangeInfo.Indeterminate
                                liveRegion = LiveRegionMode.Polite
                            }
                    )
                    val lastLine = job?.output
                        ?.lineSequence()
                        ?.map { it.trim() }
                        ?.lastOrNull { it.isNotEmpty() }
                        ?: job?.message?.takeIf { it.isNotBlank() }
                    Text(
                        text = lastLine ?: waiting,
                        style = HavenType.small,
                        color = h.muted,
                        modifier = Modifier
                            .padding(top = 8.dp)
                            .semantics { liveRegion = LiveRegionMode.Polite }
                    )
                }
                // Checking is represented by the status-action Refresh card;
                // View details is this page; Cancel/Uninstall are secondary.
                AppStatePolicy.Action.CHECKING,
                AppStatePolicy.Action.VIEW_DETAILS,
                AppStatePolicy.Action.CANCEL,
                AppStatePolicy.Action.UNINSTALL -> Unit
            }
            matrix.secondary
                .filter { it != AppStatePolicy.Action.VIEW_DETAILS }
                .forEach { action ->
                    when (action) {
                        AppStatePolicy.Action.CANCEL -> HButton(
                            label = stringResource(R.string.launcher_sheet_cancel_install),
                            onClick = onCancelInstall,
                            variant = HavenButtonVariant.SECONDARY,
                            block = true,
                            enabled = matrix.isEnabled(action),
                            modifier = Modifier.padding(top = 10.dp)
                        )
                        AppStatePolicy.Action.UNINSTALL -> {
                            val reason = matrix.disabledReason(action)
                            HButton(
                                label = stringResource(R.string.launcher_menu_uninstall),
                                onClick = onUninstall,
                                variant = HavenButtonVariant.DANGER,
                                block = true,
                                enabled = matrix.isEnabled(action),
                                // the dialog restores focus here.
                                modifier = Modifier
                                    .padding(top = 10.dp)
                                    .focusRequester(uninstallFocus)
                            )
                            reason?.let {
                                Text(
                                    text = disabledReasonText(it),
                                    style = HavenType.small,
                                    color = h.muted,
                                    modifier = Modifier.padding(top = 6.dp)
                                )
                            }
                        }
                        else -> Unit
                    }
                }
        }
    }
}

@Composable
private fun statusActionTitle(status: AppDetailStatus): String = when {
    status.isFailure -> stringResource(R.string.app_detail_failed_title)
    status == AppDetailStatus.INTERRUPTED ->
        stringResource(R.string.app_detail_interrupted_title)
    else -> stringResource(R.string.app_detail_checking)
}

@Composable
private fun statusActionBody(status: AppDetailStatus, failureMessage: String?): String? = when {
    // The manager's exact reason is more useful than a generic sentence.
    status.isFailure && failureMessage != null -> failureMessage
    status.isFailure -> stringResource(R.string.app_detail_failed_hint)
    status == AppDetailStatus.INTERRUPTED ->
        stringResource(R.string.app_detail_interrupted_message)
    else -> stringResource(R.string.app_detail_checking_hint)
}

/**
 * One status line for the state the launcher has ALREADY measured. The
 * vocabulary is the launcher's existing strings, so a status never acquires a
 * second translation on this screen. [AppDetailStatus.CHECKING] is the one
 * exception: "unknown" would be a verdict before the probe has answered.
 */
@Composable
private fun detailStatusText(status: AppDetailStatus): String = when (status) {
    AppDetailStatus.CHECKING -> stringResource(R.string.app_detail_checking)
    AppDetailStatus.NOT_INSTALLED -> stringResource(R.string.launcher_status_not_installed)
    AppDetailStatus.RUNNING -> stringResource(R.string.launcher_status_running)
    AppDetailStatus.INSTALLING -> stringResource(R.string.launcher_status_installing)
    AppDetailStatus.VERIFYING -> stringResource(R.string.launcher_status_verifying)
    AppDetailStatus.UNINSTALLING -> stringResource(R.string.launcher_status_removing)
    AppDetailStatus.UPDATING -> stringResource(R.string.launcher_status_updating)
    AppDetailStatus.FAILED -> stringResource(R.string.launcher_status_failed)
    AppDetailStatus.CANCELLED -> stringResource(R.string.launcher_status_cancelled)
    AppDetailStatus.INTERRUPTED -> stringResource(R.string.launcher_status_interrupted)
    AppDetailStatus.INSTALLED -> stringResource(R.string.launcher_status_installed)
}
