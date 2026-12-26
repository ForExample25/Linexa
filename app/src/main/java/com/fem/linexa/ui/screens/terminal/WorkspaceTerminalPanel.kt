package com.fem.linexa.ui.screens.terminal

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import com.fem.linexa.R
import com.fem.linexa.core.logging.Logger
import com.fem.linexa.domain.runtime.TerminalErrorReport
import com.fem.linexa.domain.runtime.TerminalLimitReachedException
import com.fem.linexa.domain.runtime.TerminalExitKind
import com.fem.linexa.domain.runtime.TerminalState
import com.fem.linexa.domain.settings.RecentSessionsLayout
import com.fem.linexa.domain.terminal.IdleTerminalCandidate
import com.fem.linexa.domain.terminal.TerminalChromePolicy
import com.fem.linexa.domain.terminal.TerminalWindow
import com.fem.linexa.domain.terminal.TerminalWindowUiState
import com.fem.linexa.service.runtime.RuntimeBinder
import com.fem.linexa.service.runtime.pty.PtySession
import com.fem.linexa.ui.components.LinexaAlertDialog
import com.fem.linexa.ui.components.ScreenEffect
import com.fem.linexa.ui.components.rememberScreenActive
import com.fem.linexa.ui.components.haven.HButton
import com.fem.linexa.ui.components.haven.HCard
import com.fem.linexa.ui.components.haven.HDialog
import com.fem.linexa.ui.components.haven.HIconGhost
import com.fem.linexa.ui.components.haven.HSpinner
import com.fem.linexa.ui.components.haven.HavenButtonSize
import com.fem.linexa.ui.components.haven.HavenButtonVariant
import com.fem.linexa.ui.components.haven.HavenExtraKeys
import com.fem.linexa.ui.components.haven.HavenTerminalModifiers
import com.fem.linexa.ui.components.haven.LocalHavenMotions
import com.fem.linexa.ui.components.haven.TerminalWindowBar
import com.fem.linexa.ui.components.haven.TerminalImeControl
import com.fem.linexa.ui.theme.haven.HavenDim
import com.fem.linexa.ui.theme.haven.HavenTheme
import com.fem.linexa.ui.settings.AppSettingsState
import com.fem.linexa.ui.settings.rememberAppSettingsState
import com.fem.linexa.ui.theme.haven.HavenType

/**
 * The workspace terminal as a small desktop window manager.
 *
 * Every open terminal is one window: the shared terminal window bar
 * (minimize, compact identity, Recent Sessions, close), its own pty-backed
 * [RealTerminalView], and its own entry in the Recent Sessions overview. The
 * desktop itself owns only presentation ([com.fem.linexa.domain.terminal.TerminalWindowManager]);
 * the pty/process lifetime stays with the runtime, so minimizing or switching
 * windows never recreates or closes a session.
 *
 * 2026-11 Settings pass — IME independence:
 * The bottom inset (`navigationBars ∪ ime`) applies to the TERMINAL column
 * only. The Recent Sessions layer is a sibling of that column, so it always
 * measures against the full window and a card's geometry can never change
 * when the keyboard opens or closes. The panel dismisses the keyboard on
 * entry anyway, but the layout no longer depends on that timing.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun WorkspaceTerminalPanel(
    workspaceId: String,
    workspaceName: String,
    onActiveTerminalIdChange: (String) -> Unit,
    showOverview: Boolean,
    onShowOverviewChange: (Boolean) -> Unit,
    binder: RuntimeBinder?,
    onDismiss: () -> Unit,
    onGoHome: () -> Unit = onDismiss,
    onRootShell: () -> Unit = {},
    rootShellError: String? = null,
    onDismissRootShellError: () -> Unit = {},
    onNormalUserShell: () -> Unit = {},
    normalUserShellError: String? = null,
    onDismissNormalUserShellError: () -> Unit = {},
    modifier: Modifier = Modifier,
    runtimeTraceText: String = "",
    viewModel: TerminalViewModel = hiltViewModel(),
    terminalsViewModel: TerminalsViewModel = hiltViewModel(),
    appSettings: AppSettingsState = rememberAppSettingsState()
) {
    val h = HavenTheme.colors
    val ptySession by viewModel.ptySession.collectAsState()
    val ptyTerminalId by viewModel.ptyTerminalId.collectAsState()
    val boundTerminalId by viewModel.boundTerminalId.collectAsState()
    val terminalState by viewModel.terminalState.collectAsState()
    val noOutputWarning by viewModel.noOutputWarning.collectAsState()
    val desktop by terminalsViewModel.desktop.collectAsState()
    val isCreating by terminalsViewModel.isCreating.collectAsState()
    val createdTerminalId by terminalsViewModel.createdTerminal.collectAsState()
    val restartFailure by terminalsViewModel.restartFailure.collectAsState()
    val createFailure by terminalsViewModel.createFailure.collectAsState()
    val idleTerminals by terminalsViewModel.idleTerminals.collectAsState()
    val probingIdleTerminals by terminalsViewModel.probingIdleTerminals.collectAsState()
    val terminalItems by terminalsViewModel.items.collectAsState()
    val context = androidx.compose.ui.platform.LocalContext.current
    // Part 17.5: slots in use (starting + running + closing + errored — exactly
    // what the runtime counts) against the runtime's cap.
    val slotsUsed = terminalItems.size
    val slotsMax by terminalsViewModel.maxTerminalsFlow.collectAsState()
    val recentSessionsLayout by appSettings.recentSessionsLayout.collectAsState()
    val toolbarSettings by appSettings.terminalToolbar.collectAsState()

    // Both overview positions survive leaving/re-entering the layer while the
    // terminal desktop stays mounted — and the pager is hoisted here so
    // switching the layout mode can never recreate the sessions it presents.
    val overviewGridState = rememberLazyGridState()
    val overviewPagerState = rememberPagerState(pageCount = { desktop.windows.size + 1 })
    val closePrompt by terminalsViewModel.closePrompt.collectAsState()
    val closedWindow by terminalsViewModel.closedWindow.collectAsState()

    val keyboard = LocalSoftwareKeyboardController.current
    val focusManager = LocalFocusManager.current
    val clipboard = LocalClipboardManager.current

    // Finding 011: the Diagnostics action is a read-only dialog fed from the
    // same report as Copy. It is deliberately not a screen or a modal error —
    // the terminal surface stays exactly where it was.
    var diagnosticsReport by remember { mutableStateOf<String?>(null) }

    val activeWindow = desktop.activeWindow
    // What the panel may actually paint: the window the per-terminal
    // ViewModel is bound to (so header and pty always share one identity),
    // falling back to the desktop's active window on the first frame.
    val rendered = TerminalRenderPolicy.select(desktop, boundTerminalId, ptyTerminalId, ptySession)
    val renderedWindow = rendered.window
    val renderedTerminalState = terminalState.takeIf { rendered.identityMatches }
    val renderedNoOutputWarning = noOutputWarning.takeIf { rendered.identityMatches }
    val terminalModifiers = remember { HavenTerminalModifiers() }
    val terminalHandleRef = remember { mutableStateOf<TerminalHandle?>(null) }
    val motions = LocalHavenMotions.current

    // The terminal window and Recent Terminals are two states of ONE surface.
    // The live terminal (its AndroidView, pty and scrollback untouched) shrinks
    // and fades toward the top while the overview scales up over it. Selecting
    // a card runs the same transform backwards, so the chosen session appears
    // to expand into the terminal instead of being swapped in. This is a
    // layer transform, NOT an AnimatedContent: the terminal view is never
    // removed from composition, re-measured into a new hierarchy or recreated.
    val overviewProgress by animateFloatAsState(
        targetValue = if (showOverview) 1f else 0f,
        animationSpec = motions.containerSpec(),
        label = "terminal-container"
    )

    // Attach the session list to the shared binder once live.
    LaunchedEffect(workspaceId, binder) {
        if (binder != null) {
            Logger.d("TerminalChain", "Terminal session list attaching binder for $workspaceId")
            terminalsViewModel.attachBinder(workspaceId, binder)
        }
    }

    // A create/replacement publishes its id: close the overview so it is
    // visible. The ViewModel already remembered it as the authoritative
    // selection; the panel must not write a second, competing focus here.
    LaunchedEffect(createdTerminalId) {
        val createdId = createdTerminalId
        if (createdId != null) {
            Logger.i(
                "TerminalChain",
                "CHAIN: created terminal surfaced ws=$workspaceId tid=$createdId " +
                    "source=ExternalOpenRequest"
            )
            terminalsViewModel.consumeCreatedTerminal()
            onShowOverviewChange(false)
        }
    }

    // the ViewModel owns the last-window rule; the panel only reacts
    // to its completion event. This keeps the async foreground probe from
    // forcing a second navigation predicate into Compose.
    LaunchedEffect(closedWindow) {
        val closed = closedWindow ?: return@LaunchedEffect
        if (closed.lastOpenWindow) onGoHome()
        terminalsViewModel.consumeClosedWindow()
    }

    // ONE-WAY save mirror: the window the panel is actually rendering is
    // written back to the hoisted id so notification deep links and
    // process-death restore point at it. This effect never calls back into the
    // ViewModel — the old bidirectional mirror restored a stale hoisted id
    // into the desktop and oscillated with this write (~2 frames forever).
    LaunchedEffect(workspaceId, renderedWindow?.terminalId) {
        val focused = renderedWindow?.terminalId
        if (focused != null) {
            Logger.i(
                "TerminalChain",
                "CHAIN: desktop active window ws=$workspaceId tid=$focused " +
                    "source=DesktopActiveWindowUpdate"
            )
            onActiveTerminalIdChange(focused)
        }
    }

    // Attach the one rendered TerminalView to exactly the active window.
    // The desktop (TerminalsViewModel) is the authority; this effect only
    // follows it.
    LaunchedEffect(workspaceId, activeWindow?.terminalId, binder) {
        val terminalId = activeWindow?.terminalId
        if (binder == null) {
            Logger.d("TerminalChain", "Terminal waiting for binder (workspaceId=$workspaceId)")
            viewModel.detachBinder()
            return@LaunchedEffect
        }
        if (terminalId == null) {
            // The desktop is idle (every window minimized) or the last window
            // closed. Detach the view only — the runtime's ptys keep running.
            viewModel.detachBinder()
            return@LaunchedEffect
        }
        Logger.i(
            "TerminalChain",
            "CHAIN: attach view ws=$workspaceId tid=$terminalId " +
                "rendered=${renderedWindow?.terminalId ?: "none"} " +
                "bound=${boundTerminalId ?: "none"} source=DesktopActiveWindowUpdate"
        )
        viewModel.attachBinder(workspaceId, terminalId, binder)
        binder.markTerminalActive(workspaceId, terminalId)
    }

    // Preview polling is overview-only: the live window already paints itself.
    LaunchedEffect(showOverview, workspaceId, binder) {
        terminalsViewModel.setOverviewVisible(showOverview && binder != null)
    }
    // visibility alone is not a lifecycle gate. `AnimatedVisibility`
    // keeps this panel composed while the app is backgrounded, so an open
    // overview used to keep reading every PTY every 900 ms with the screen
    // off. The effects below feed the real activation signal (STARTED + this
    // surface actually on top) into the ViewModel. Stopping the loop never
    // touches a session or its process.
    val screenActive by rememberScreenActive()
    ScreenEffect(
        active = screenActive,
        onStart = { terminalsViewModel.setScreenActive(true) },
        onStop = { terminalsViewModel.setScreenActive(false) }
    )
    // Leaving the terminal input context for Sessions must not leave the IME
    // over the grid. Hide it immediately (no artificial wait before the
    // transition) and clear the terminal's own focus so the overview opens at
    // its final size. Returning to a terminal deliberately does NOT raise the
    // keyboard again: the user taps the terminal when they want to type.
    LaunchedEffect(showOverview) {
        if (showOverview) {
            focusManager.clearFocus(force = true)
            keyboard?.hide()
        }
    }
    DisposableEffect(terminalsViewModel) {
        onDispose { terminalsViewModel.setOverviewVisible(false) }
    }

    // both the window X and the overview card X enter the same
    // ViewModel decision path. The panel no longer holds a local pending id,
    // reads process state, or computes the "last window" rule.
    val requestClose: (String) -> Unit = terminalsViewModel::requestClose

    Box(modifier = modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                // Paint the whole column, including the bottom inset band, in
                // the terminal color. The inset is consumed below, so without
                // this the navigation-bar strip would be transparent and the
                // light workspace behind the overlay would show through under
                // a dark terminal.
                .background(h.term)
                // Bottom inset belongs to the TERMINAL column only — never to
                // the overview sibling below. The keyboard re-flows the
                // terminal and its shortcut bar; it cannot change the size of
                // a Recent Sessions card. The navigationBars ∪ ime union is
                // consumed once here, so the extra-keys row's own
                // navigationBarsPadding resolves to zero while the IME is up
                // (applying both separately double-padded the shortcut bar).
                .windowInsetsPadding(WindowInsets.navigationBars.union(WindowInsets.ime))
                .graphicsLayer {
                    val progress = overviewProgress
                    val scale = 1f - 0.14f * progress
                    scaleX = scale
                    scaleY = scale
                    alpha = 1f - progress
                    transformOrigin = TransformOrigin(0.5f, 0f)
                    // Read the transform in the draw phase only: the terminal
                    // view keeps its own measure/layout pass while the layer
                    // shrinks, so a running shell never sees a reflow.
                }
        ) {
            // ONE merged bar: window identity + live state on the left,
            // Minimize / Recents / Close on the right.
            TerminalWindowTopBar(
                window = renderedWindow,
                workspaceName = workspaceName,
                windowCount = desktop.windows.count { !it.isClosing },
                // Minimize = go home. The window is deliberately left ACTIVE in
                // the desktop state, so reopening the terminal restores exactly
                // this window; the pty is never touched.
                onMinimize = onGoHome,
                onOpenOverview = {
                    // Hide the IME in the same frame the overview is requested;
                    // the transform runs immediately, not after a keyboard
                    // dismiss animation.
                    focusManager.clearFocus(force = true)
                    keyboard?.hide()
                    onShowOverviewChange(true)
                },
                // Same terminal-mark IME control as the main terminal: the
                // workspace desktop no longer relies only on tapping the view.
                onShowKeyboard = { terminalHandleRef.value?.focusAndShowKeyboard() },
                imeControlEnabled = renderedWindow != null,
                onClose = { renderedWindow?.let { requestClose(it.terminalId) } }
            )

            Box(modifier = Modifier.weight(1f)) {
                if (renderedWindow != null) {
                    val errorState = renderedTerminalState as? TerminalState.Error
                    val errorActions: (@Composable () -> Unit)? = if (errorState != null) {
                        {
                            val terminalId = renderedWindow.terminalId
                            TerminalErrorActions(
                                onRestart = { terminalsViewModel.restartTerminal(terminalId) },
                                onDiagnostics = {
                                    val error = renderedTerminalState as? TerminalState.Error
                                    if (error != null) {
                                        diagnosticsReport = TerminalErrorReport.diagnosticsText(
                                            workspaceId = workspaceId,
                                            terminalId = terminalId,
                                            error = error,
                                            lastOutput = binder
                                                ?.terminalLastOutput(workspaceId, terminalId)
                                                .orEmpty(),
                                            runtimeTrace = runtimeTraceText
                                        )
                                    }
                                },
                                onCopy = {
                                    val error = renderedTerminalState as? TerminalState.Error
                                    if (error != null) {
                                        clipboard.setText(
                                            AnnotatedString(
                                                TerminalErrorReport.copyText(
                                                    workspaceId = workspaceId,
                                                    terminalId = terminalId,
                                                    error = error,
                                                    lastOutput = binder
                                                        ?.terminalLastOutput(workspaceId, terminalId)
                                                        .orEmpty()
                                                )
                                            )
                                        )
                                    }
                                }
                            )
                        }
                    } else {
                        null
                    }
                    TerminalWindowSurface(
                        ptySession = rendered.ptySession,
                        terminalState = renderedTerminalState,
                        terminalModifiers = terminalModifiers,
                        onViewReady = { terminalHandleRef.value = it },
                        errorActions = errorActions,
                        noOutputWarning = renderedNoOutputWarning,
                        onNoOutputDiagnostics = {
                            val warning = renderedNoOutputWarning
                            if (warning != null) {
                                diagnosticsReport = TerminalErrorReport.noOutputDiagnostics(
                                    workspaceId = workspaceId,
                                    terminalId = renderedWindow.terminalId,
                                    pid = warning.pid,
                                    silentMs = warning.elapsedMs,
                                    runtimeTrace = runtimeTraceText
                                )
                            }
                        },
                        onNoOutputRestart = {
                            terminalsViewModel.restartTerminal(
                                renderedWindow.terminalId,
                                allowRunning = true
                            )
                        }
                    )
                } else {
                    TerminalDesktopIdle(
                        minimizedWindows = desktop.minimizedWindows,
                        isCreating = isCreating,
                        slotsUsed = slotsUsed,
                        slotsMax = slotsMax,
                        onCreateTerminal = terminalsViewModel::createTerminal,
                        onOpenOverview = { onShowOverviewChange(true) }
                    )
                }
            }

            if (renderedWindow != null) {
                HavenExtraKeys(
                    modifiers = terminalModifiers,
                    config = toolbarSettings.config,
                    onModifierTap = { key ->
                        key.modifier?.let { terminalModifiers.toggle(it) }
                    },
                    onKey = { key ->
                        val code = key.keyCode ?: return@HavenExtraKeys
                        // Keys dispatch only — the Keyboard control owns the IME.
                        terminalHandleRef.value?.dispatchTerminalKeyCode(
                            code,
                            key.dispatchMetaState()
                        )
                    }
                )
            }
        }

        // Recent Sessions rises over the desktop as one continuous layer. It
        // is deliberately OUTSIDE the IME-padded column above.
        TerminalOverviewLayer(
            visible = showOverview,
            windows = desktop.windows,
            activeTerminalId = renderedWindow?.terminalId,
            isCreating = isCreating,
            slotsUsed = slotsUsed,
            slotsMax = slotsMax,
            layout = recentSessionsLayout,
            gridState = overviewGridState,
            pagerState = overviewPagerState,
            onSelectWindow = { terminalId ->
                if (terminalsViewModel.requestActiveTerminal(
                        terminalId,
                        TerminalSelectionSource.WindowRestore
                    )
                ) {
                    onShowOverviewChange(false)
                }
            },
            onCreateTerminal = terminalsViewModel::createTerminal,
            onCreateRootShell = onRootShell,
            onCreateNormalUserShell = onNormalUserShell,
            onCloseWindow = requestClose,
            onCloseIdleWindows = terminalsViewModel::closeIdleWindows,
            onDismiss = {
                if (terminalItems.isEmpty()) {
                    // No terminal is underneath to return to: backing out of
                    // the empty Recent Sessions page must leave the terminal
                    // surface, never reveal the idle "No terminals running"
                    // desktop page.
                    onGoHome()
                } else {
                    onShowOverviewChange(false)
                }
            }
        )
    }

    when (val failure = createFailure) {
        is TerminalLimitReachedException -> {
            // the cap is not a dead end. Show the live idle shells as
            // directly closable suggestions; the actual close still runs the
            // shared close policy again.
            TerminalLimitDialog(
                limit = failure.limit,
                used = terminalItems.size,
                idleTerminals = idleTerminals,
                probing = probingIdleTerminals,
                onCloseIdle = terminalsViewModel::closeIdleTerminal,
                onCheckAgain = terminalsViewModel::refreshIdleTerminals,
                onDismiss = terminalsViewModel::clearCreateFailure
            )
        }
        null -> Unit
        else -> {
            // Part 18: a failed/refused create leaves every existing session as
            // it was. The terminal surface is already open (the Terminal action
            // no longer detours through Recent Sessions), so the failure is
            // recoverable in place: Retry runs the same guarded create again.
            HDialog(
                title = stringResource(R.string.terminal_create_failed_title),
                onDismiss = terminalsViewModel::clearCreateFailure,
                body = context.terminalCreateFailureMessage(failure),
                actions = {
                    HButton(
                        label = stringResource(R.string.common_dismiss),
                        onClick = terminalsViewModel::clearCreateFailure,
                        variant = HavenButtonVariant.SECONDARY,
                        size = HavenButtonSize.SMALL
                    )
                    HButton(
                        label = stringResource(R.string.common_retry),
                        onClick = {
                            terminalsViewModel.clearCreateFailure()
                            terminalsViewModel.createTerminal()
                        },
                        variant = HavenButtonVariant.PRIMARY,
                        size = HavenButtonSize.SMALL
                    )
                }
            )
        }
    }
    if (restartFailure != null) {
        LinexaAlertDialog(
            title = stringResource(R.string.sessions_restart),
            message = stringResource(R.string.sessions_restart_failed, restartFailure.orEmpty()),
            confirmLabel = stringResource(R.string.common_dismiss),
            onConfirm = terminalsViewModel::clearRestartFailure,
            onDismiss = terminalsViewModel::clearRestartFailure
        )
    }
    if (rootShellError != null) {
        // The old Apps button reported a failed root launch inline. The entry
        // moved into this terminal menu, so its failure is reported
        // here instead of disappearing with the removed button.
        LinexaAlertDialog(
            title = stringResource(R.string.haven_root_shell),
            message = rootShellError,
            confirmLabel = stringResource(R.string.common_dismiss),
            onConfirm = onDismissRootShellError,
            onDismiss = onDismissRootShellError
        )
    }
    if (normalUserShellError != null) {
        LinexaAlertDialog(
            title = stringResource(R.string.haven_normal_user_shell),
            message = normalUserShellError,
            confirmLabel = stringResource(R.string.common_dismiss),
            onConfirm = onDismissNormalUserShellError,
            onDismiss = onDismissNormalUserShellError
        )
    }
    closePrompt?.let { prompt ->
        // the ViewModel already applied the shared policy and captured
        // this process name at request time. keeps its package-manager
        // boundary wording; the title and process name are localized here only.
        LinexaAlertDialog(
            title = stringResource(R.string.terminal_window_close_title),
            message = if (prompt.isPackageManager) {
                stringResource(
                    R.string.terminal_window_close_message_package_manager,
                    prompt.title,
                    prompt.foregroundProcess
                )
            } else {
                stringResource(
                    R.string.terminal_window_close_message,
                    prompt.title,
                    prompt.foregroundProcess
                )
            },
            confirmLabel = stringResource(R.string.terminal_window_close),
            destructive = true,
            onConfirm = terminalsViewModel::confirmClose,
            onDismiss = terminalsViewModel::dismissClosePrompt
        )
    }

    // Finding 011 — terminal-scoped diagnostics. The existing
    // DiagnosticViewerScreen is a blocked-workspace screen (WorkspaceReadiness,
    // Retry, Delete); reusing it here would fake a readiness state and offer
    // actions that do not apply to a running workspace. This dialog carries the
    // same evidence the viewer would show — workspace id, terminal id, exit
    // status, reason, hint, retained output, and the workspace runtime trace —
    // scoped to exactly the terminal the user clicked.
    val report = diagnosticsReport
    if (report != null) {
        HDialog(
            title = stringResource(R.string.terminal_diagnostics_title),
            onDismiss = { diagnosticsReport = null },
            content = {
                Text(
                    text = report,
                    style = androidx.compose.ui.text.TextStyle(
                        fontFamily = HavenType.mono,
                        fontSize = 11.sp
                    ),
                    color = h.text2,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 320.dp)
                        .verticalScroll(rememberScrollState())
                )
            },
            actions = {
                HButton(
                    label = stringResource(R.string.common_copy),
                    onClick = { clipboard.setText(AnnotatedString(report)) },
                    variant = HavenButtonVariant.SECONDARY,
                    size = HavenButtonSize.SMALL
                )
                HButton(
                    label = stringResource(R.string.common_close),
                    onClick = { diagnosticsReport = null },
                    variant = HavenButtonVariant.PRIMARY,
                    size = HavenButtonSize.SMALL
                )
            }
        )
    }
}

/**
 * The overview layer as its own composable so it is NOT resolved as the
 * `ColumnScope.AnimatedVisibility` overload: the layer is painted as a
 * sibling over the whole terminal panel.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun TerminalOverviewLayer(
    visible: Boolean,
    windows: List<TerminalWindow>,
    activeTerminalId: String?,
    isCreating: Boolean,
    slotsUsed: Int,
    slotsMax: Int,
    layout: RecentSessionsLayout,
    gridState: androidx.compose.foundation.lazy.grid.LazyGridState,
    pagerState: PagerState,
    onSelectWindow: (String) -> Unit,
    onCreateTerminal: () -> Unit,
    onCreateRootShell: () -> Unit,
    onCreateNormalUserShell: () -> Unit,
    onCloseWindow: (String) -> Unit,
    onCloseIdleWindows: (List<String>) -> Unit,
    onDismiss: () -> Unit
) {
    val motions = LocalHavenMotions.current
    // The overview is the terminal's "container destination": it scales up
    // from a slightly smaller frame while the terminal layer shrinks toward
    // it. One transform plus one opacity per layer — no slide, no stacked
    // third effect. The exit grows a touch as it fades so a selected card
    // reads as opening into the terminal underneath.
    AnimatedVisibility(
        visible = visible,
        enter = scaleIn(
            animationSpec = motions.containerSpec(),
            initialScale = 0.96f,
            transformOrigin = TransformOrigin(0.5f, 0.35f)
        ) + fadeIn(animationSpec = motions.containerSpec()),
        exit = scaleOut(
            animationSpec = motions.containerSpec(),
            targetScale = 1.02f,
            transformOrigin = TransformOrigin(0.5f, 0.35f)
        ) + fadeOut(animationSpec = motions.containerSpec())
    ) {
        TerminalSessionOverview(
            windows = windows,
            activeTerminalId = activeTerminalId,
            isCreating = isCreating,
            slotsUsed = slotsUsed,
            slotsMax = slotsMax,
            gridState = gridState,
            pagerState = pagerState,
            layout = layout,
            onSelectWindow = onSelectWindow,
            onCreateTerminal = onCreateTerminal,
            onCloseWindow = onCloseWindow,
            onCloseIdleWindows = onCloseIdleWindows,
            onDismiss = onDismiss,
            onCreateRootShell = onCreateRootShell,
            onCreateNormalUserShell = onCreateNormalUserShell
        )
    }
}

/**
 * The desktop's merged top bar, rendered as the shared screenshot-style
 * terminal window bar: neutral circular Minimize on the left, the window
 * identity centred in mono, then Recent Sessions (with the live count) and
 * Close on the right.
 *
 * The title is the window's compact label plus the workspace name
 * (`T1 · ubuntu-22-04`), matching the rest of the session identity. There is no
 * overflow menu or session-chip strip in the workspace desktop; the bar carries
 * the shared terminal-mark IME toggle, the extra-keys row below the terminal
 * owns input, and Recent Sessions owns switching.
 */
@Composable
private fun TerminalWindowTopBar(
    window: TerminalWindow?,
    workspaceName: String,
    windowCount: Int,
    onMinimize: () -> Unit,
    onOpenOverview: () -> Unit,
    onShowKeyboard: () -> Unit,
    imeControlEnabled: Boolean,
    onClose: () -> Unit
) {
    val title = listOfNotNull(
        window?.displayLabel?.takeIf { it.isNotBlank() },
        workspaceName.takeIf { it.isNotBlank() }
    ).joinToString(" · ")
    TerminalWindowBar(
        title = title,
        onMinimize = onMinimize,
        // The screenshot-style bar has no status dot; the state stays in
        // TalkBack as the title's state description instead of disappearing.
        titleStateDescription = window?.let { terminalWindowStatusText(it) },
        onOverview = onOpenOverview,
        overviewCount = windowCount,
        // An idle desktop (every window minimized/closed) has no window to
        // close; Minimize still leaves the surface and Recents still restores.
        onClose = if (window != null) onClose else null,
        actions = {
            TerminalImeControl(
                onShowKeyboard = onShowKeyboard,
                enabled = imeControlEnabled
            )
        }
    )
}

/**
 * The window body: the real terminal surface, full-bleed under the merged top
 * bar. The pty itself is untouched by any chrome change.
 */
@Composable
private fun TerminalWindowSurface(
    ptySession: PtySession?,
    terminalState: TerminalState?,
    terminalModifiers: HavenTerminalModifiers,
    onViewReady: (TerminalHandle?) -> Unit,
    errorActions: (@Composable () -> Unit)? = null,
    noOutputWarning: TerminalViewModel.NoOutputWarning? = null,
    onNoOutputDiagnostics: () -> Unit = {},
    onNoOutputRestart: () -> Unit = {}
) {
    val h = HavenTheme.colors
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(h.term)
    ) {
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .background(h.term)
        ) {
            // Deliberately NOT keyed on window.terminalId: the AndroidView
            // factory must run once for this panel, and RealTerminalView's
            // update block re-attaches the new pty session to the SAME view.
            // Keying here used to destroy/recreate the terminal view on every
            // session switch — the exact expensive recreation the overview
            // transform is designed to avoid.
            val liveSession = ptySession
            if (liveSession != null) {
                var unavailable by remember(liveSession.id) { mutableStateOf(false) }
                if (!unavailable) {
                    RealTerminalView(
                        ptySession = liveSession,
                        modifiers = terminalModifiers,
                        onViewReady = onViewReady,
                        modifier = Modifier.fillMaxSize(),
                        onUnavailable = { unavailable = true }
                    )
                } else {
                    TerminalStatusPlaceholder(
                        message = stringResource(R.string.terminal_unavailable),
                        modifier = Modifier.fillMaxSize()
                    )
                }
                // Finding 019: an overlay, not a replacement. A slow shell keeps
                // the full-size terminal below it; the banner only explains why
                // the surface is still blank and offers diagnostics/restart.
                if (noOutputWarning != null) {
                    TerminalNoOutputBanner(
                        warning = noOutputWarning,
                        onDiagnostics = onNoOutputDiagnostics,
                        onRestart = onNoOutputRestart,
                        modifier = Modifier
                            .align(Alignment.TopCenter)
                            .padding(8.dp)
                    )
                }
            } else {
                val errorState = terminalState as? TerminalState.Error
                TerminalStatusPlaceholder(
                    message = placeholderMessage(terminalState),
                    modifier = Modifier.fillMaxSize(),
                    footer = if (errorState?.killedBySigkill == true) {
                        { TerminalKilledNotice() }
                    } else {
                        null
                    },
                    // Finding 027: the exit-code hint. Suppressed for SIGKILL,
                    // where TerminalKilledNotice already carries the same
                    // guidance plus the battery action.
                    hint = errorState?.takeUnless { it.killedBySigkill }
                        ?.let { localizedExitHint(it) },
                    // Finding 011: Restart / Diagnostics / Copy. Rendered for
                    // every Error, including SIGKILL, where it sits above the
                    // retained battery notice.
                    actions = errorActions,
                    showProgress = terminalState is TerminalState.Starting ||
                        terminalState is TerminalState.Running
                )
            }
        }
    }
}

/**
 * The idle desktop, shown when every window is minimized (or before the first
 * terminal sync). It offers the two honest exits: restore through Recent
 * Terminals, or open a fresh window.
 */
@Composable
private fun TerminalDesktopIdle(
    minimizedWindows: List<TerminalWindow>,
    isCreating: Boolean,
    slotsUsed: Int,
    slotsMax: Int,
    onCreateTerminal: () -> Unit,
    onOpenOverview: () -> Unit
) {
    val h = HavenTheme.colors
    val noTerminals = slotsUsed == 0
    val atCapacity = slotsUsed >= slotsMax
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(h.term)
            .padding(28.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Box(
            modifier = Modifier
                .size(64.dp)
                .clip(RoundedCornerShape(HavenDim.rTileSm))
                .background(h.surface2),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                painter = painterResource(R.drawable.ic_haven_terminal),
                contentDescription = null,
                tint = h.text2,
                modifier = Modifier.size(28.dp)
            )
        }
        // Part 16.4: zero terminals is a normal state, not an error and not a
        // loading state — say what is true and offer the explicit action.
        Text(
            text = when {
                noTerminals -> stringResource(R.string.terminal_empty_title)
                minimizedWindows.isEmpty() -> stringResource(R.string.terminal_desktop_idle_empty)
                else -> stringResource(R.string.terminal_desktop_idle_minimized, minimizedWindows.size)
            },
            style = HavenType.h2.copy(fontSize = 20.sp),
            color = h.text,
            modifier = Modifier.padding(top = 18.dp)
        )
        Text(
            text = if (noTerminals) {
                stringResource(R.string.terminal_empty_body)
            } else {
                stringResource(R.string.terminal_desktop_idle_body)
            },
            style = HavenType.desc,
            color = h.text2,
            modifier = Modifier.padding(top = 6.dp)
        )
        Row(
            modifier = Modifier.padding(top = 22.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (minimizedWindows.isNotEmpty()) {
                HButton(
                    label = stringResource(R.string.terminals_recent_title),
                    onClick = onOpenOverview,
                    variant = HavenButtonVariant.SECONDARY
                )
            }
            // At capacity the action stays visible but disabled, with the
            // reason printed under it — never silently hidden (Part 17.5).
            HButton(
                label = stringResource(R.string.terminals_new),
                onClick = onCreateTerminal,
                enabled = !isCreating && !atCapacity,
                variant = HavenButtonVariant.PRIMARY,
                icon = {
                    if (isCreating) {
                        HSpinner(small = true, color = h.onPrimary)
                    } else {
                        Icon(
                            painter = painterResource(R.drawable.ic_haven_add),
                            contentDescription = null,
                            tint = h.onPrimary,
                            modifier = Modifier.size(17.dp)
                        )
                    }
                }
            )
        }
        Text(
            text = stringResource(R.string.terminal_count_of_max, slotsUsed, slotsMax),
            style = HavenType.desc,
            color = if (atCapacity) h.amber else h.muted,
            modifier = Modifier.padding(top = 14.dp)
        )
        if (atCapacity) {
            Text(
                text = stringResource(R.string.terminal_at_capacity_hint),
                style = HavenType.desc,
                color = h.text2,
                modifier = Modifier.padding(top = 2.dp)
            )
        }
    }
}

/** App identity tile or the generic terminal glyph. */
@Composable
internal fun TerminalWindowIdentityIcon(
    window: TerminalWindow,
    size: androidx.compose.ui.unit.Dp,
    iconSize: androidx.compose.ui.unit.Dp
) {
    val h = HavenTheme.colors
    Box(
        modifier = Modifier
            .size(size)
            .clip(RoundedCornerShape(size * 0.32f))
            .background(h.tint),
        contentAlignment = Alignment.Center
    ) {
        Icon(
            painter = painterResource(window.iconRes ?: R.drawable.ic_haven_terminal),
            contentDescription = null,
            tint = h.primary,
            modifier = Modifier.size(iconSize)
        )
    }
}

/** Honest one-line UI/process status for a window title bar or overview card. */
@Composable
internal fun terminalWindowStatusText(window: TerminalWindow): String = when {
    window.uiState == TerminalWindowUiState.MINIMIZED ->
        stringResource(R.string.terminal_window_minimized)
    window.uiState == TerminalWindowUiState.CLOSING ->
        stringResource(R.string.terminal_window_closing)
    window.isMaximized ->
        stringResource(R.string.terminal_window_maximized)
    else -> processStateText(window.processState)
}

@Composable
private fun processStateText(state: TerminalState): String = when (state) {
    is TerminalState.Running -> stringResource(R.string.terminal_state_running)
    is TerminalState.Starting -> stringResource(R.string.terminal_state_starting)
    is TerminalState.Stopping -> stringResource(R.string.terminal_state_stopping)
    is TerminalState.Stopped -> stringResource(R.string.terminal_state_stopped)
    is TerminalState.Error -> stringResource(R.string.terminal_state_error)
}

@Composable
internal fun terminalWindowStatusColor(window: TerminalWindow): Color {
    val h = HavenTheme.colors
    return when (window.processState) {
        is TerminalState.Running -> h.primary
        is TerminalState.Starting -> h.blue
        is TerminalState.Stopping -> h.amber
        is TerminalState.Stopped -> h.muted
        is TerminalState.Error -> h.red
    }
}

@Composable
private fun placeholderMessage(terminalState: TerminalState?): String = when (terminalState) {
    is TerminalState.Error -> stringResource(
        R.string.terminal_session_error,
        localizedExitSummary(terminalState)
    )
    is TerminalState.Stopped -> stringResource(R.string.terminal_state_stopped)
    is TerminalState.Stopping -> stringResource(R.string.terminal_state_stopping)
    is TerminalState.Starting -> stringResource(R.string.terminal_state_starting)
    is TerminalState.Running -> stringResource(R.string.terminal_state_running)
    null -> stringResource(R.string.terminal_unavailable)
}

/**
 * Finding 027 localization: the domain keeps one English table for logs and as
 * a fallback, but the screen renders the same diagnosis in the selected app
 * language. [TerminalState.Error.reason] embeds a terminal id and English
 * prose, which is correct for the session log and wrong for a Persian UI.
 */
@Composable
private fun localizedExitSummary(error: TerminalState.Error): String {
    val kind = error.exitKind
    if (kind == null) return stringResource(R.string.terminal_exit_summary_unavailable)
    return when (kind) {
        TerminalExitKind.CLOSED -> stringResource(
            R.string.terminal_exit_summary_closed,
            error.exitCode ?: 0
        )
        TerminalExitKind.COMMAND_NOT_EXECUTABLE -> stringResource(
            R.string.terminal_exit_summary_not_executable,
            error.exitCode ?: 126
        )
        TerminalExitKind.COMMAND_NOT_FOUND -> stringResource(
            R.string.terminal_exit_summary_not_found,
            error.exitCode ?: 127
        )
        TerminalExitKind.EXITED_AS_SIGKILL -> stringResource(
            R.string.terminal_exit_summary_sigkill_shape,
            error.exitCode ?: 137
        )
        TerminalExitKind.EXITED_AS_SIGSEGV -> stringResource(
            R.string.terminal_exit_summary_sigsegv_shape,
            error.exitCode ?: 139
        )
        TerminalExitKind.EXITED_UNEXPECTEDLY -> stringResource(
            R.string.terminal_exit_summary_unexpected,
            error.exitCode ?: 0
        )
        TerminalExitKind.KILLED_BY_SIGKILL ->
            stringResource(R.string.terminal_exit_summary_killed_sigkill)
        TerminalExitKind.KILLED_BY_SIGSEGV ->
            stringResource(R.string.terminal_exit_summary_killed_sigsegv)
        TerminalExitKind.KILLED_BY_SIGTERM ->
            stringResource(R.string.terminal_exit_summary_killed_sigterm)
        TerminalExitKind.KILLED_BY_OTHER_SIGNAL -> stringResource(
            R.string.terminal_exit_summary_killed_signal,
            error.signalNumber ?: error.exitCode?.let { -it } ?: 0
        )
    }
}

@Composable
private fun localizedExitHint(error: TerminalState.Error): String? = when (error.exitKind) {
    TerminalExitKind.COMMAND_NOT_EXECUTABLE ->
        stringResource(R.string.terminal_exit_hint_not_executable)
    TerminalExitKind.COMMAND_NOT_FOUND ->
        stringResource(R.string.terminal_exit_hint_not_found)
    TerminalExitKind.EXITED_AS_SIGKILL ->
        stringResource(R.string.terminal_exit_hint_sigkill_shape)
    TerminalExitKind.EXITED_AS_SIGSEGV ->
        stringResource(R.string.terminal_exit_hint_sigsegv_shape)
    TerminalExitKind.EXITED_UNEXPECTEDLY ->
        stringResource(R.string.terminal_exit_hint_unexpected)
    TerminalExitKind.KILLED_BY_SIGKILL ->
        stringResource(R.string.terminal_exit_hint_killed_sigkill)
    TerminalExitKind.KILLED_BY_SIGSEGV ->
        stringResource(R.string.terminal_exit_hint_killed_sigsegv)
    TerminalExitKind.KILLED_BY_SIGTERM ->
        stringResource(R.string.terminal_exit_hint_killed_sigterm)
    TerminalExitKind.CLOSED,
    TerminalExitKind.KILLED_BY_OTHER_SIGNAL,
    null -> null
}

/**
 * The per-terminal state placeholder in Haven colors — honest state text,
 * a spinner only while the state is genuinely still resolving, and the
 * SIGKILL footer where it applies.
 */
@Composable
private fun TerminalStatusPlaceholder(
    message: String,
    modifier: Modifier,
    footer: (@Composable () -> Unit)? = null,
    hint: String? = null,
    actions: (@Composable () -> Unit)? = null,
    showProgress: Boolean = true
) {
    val h = HavenTheme.colors
    Column(
        modifier = modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        if (showProgress) {
            HSpinner(
                modifier = Modifier.padding(bottom = 16.dp),
                color = h.primary
            )
        } else {
            Spacer(modifier = Modifier.size(40.dp))
        }
        Text(
            text = message,
            style = androidx.compose.ui.text.TextStyle(
                fontFamily = HavenType.mono,
                fontSize = 13.sp
            ),
            color = h.termDim
        )
        // Finding 027: the actionable half of the exit diagnosis. Kept under
        // the reason so the raw code and the conventional meaning stay
        // together; nothing here claims a cause the status cannot prove.
        if (hint != null) {
            Spacer(modifier = Modifier.size(8.dp))
            Text(
                text = hint,
                style = androidx.compose.ui.text.TextStyle(
                    fontFamily = HavenType.mono,
                    fontSize = 12.sp
                ),
                color = h.termDim,
                textAlign = TextAlign.Center,
                modifier = Modifier
                    .widthIn(max = 420.dp)
                    .padding(horizontal = 24.dp)
            )
        }
        // Finding 011: recovery actions belong to the error card, between the
        // diagnosis and any footer guidance (the SIGKILL battery notice).
        if (actions != null) {
            Spacer(modifier = Modifier.size(14.dp))
            actions()
        }
        if (footer != null) {
            Spacer(modifier = Modifier.size(TerminalKilledNoticeSpacing))
            footer()
        }
    }
}

/**
 * Finding 019 — the non-blocking first-output warning.
 *
 * It floats over the top of a live terminal instead of replacing the terminal
 * view: a shell that is merely slow must still be able to paint its first
 * frame underneath. Both actions are user-initiated; the watchdog itself never
 * kills the pty.
 */
@Composable
private fun TerminalNoOutputBanner(
    warning: TerminalViewModel.NoOutputWarning,
    onDiagnostics: () -> Unit,
    onRestart: () -> Unit,
    modifier: Modifier = Modifier
) {
    val h = HavenTheme.colors
    HCard(tight = true, color = h.surface2, modifier = modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp)) {
            Text(
                text = stringResource(R.string.terminal_no_output_title),
                style = HavenType.desc.copy(fontWeight = FontWeight.SemiBold),
                color = h.text
            )
            Text(
                text = stringResource(
                    R.string.terminal_no_output_body,
                    (warning.elapsedMs / 1000L).toInt()
                ),
                style = HavenType.desc,
                color = h.muted,
                modifier = Modifier.padding(top = 2.dp)
            )
            Row(
                modifier = Modifier.padding(top = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                HButton(
                    label = stringResource(R.string.terminal_error_diagnostics),
                    onClick = onDiagnostics,
                    variant = HavenButtonVariant.SECONDARY,
                    size = HavenButtonSize.SMALL
                )
                HButton(
                    label = stringResource(R.string.terminal_error_restart),
                    onClick = onRestart,
                    variant = HavenButtonVariant.PRIMARY,
                    size = HavenButtonSize.SMALL
                )
            }
        }
    }
}

/**
 * the cap is explained together with a way out.
 *
 * The list contains only shells that are currently sitting at a prompt; every
 * entry was classified by the same `TerminalClosePolicy` used for confirmation.
 * Closing one calls back into the ViewModel, which re-probes before actually
 * closing, so a terminal that became busy between this list and the tap still
 * gets the normal confirmation. No terminal is ever closed automatically.
 */
@Composable
private fun TerminalLimitDialog(
    limit: Int,
    used: Int,
    idleTerminals: List<IdleTerminalCandidate>,
    probing: Boolean,
    onCloseIdle: (String) -> Unit,
    onCheckAgain: () -> Unit,
    onDismiss: () -> Unit
) {
    val h = HavenTheme.colors
    HDialog(
        title = stringResource(R.string.terminal_limit_title),
        onDismiss = onDismiss,
        body = stringResource(R.string.terminal_limit_cap_message, used, limit),
        actions = {
            HButton(
                label = stringResource(R.string.terminal_limit_check_again),
                onClick = onCheckAgain,
                variant = HavenButtonVariant.GHOST,
                size = HavenButtonSize.SMALL,
                enabled = !probing
            )
            HButton(
                label = stringResource(R.string.common_dismiss),
                onClick = onDismiss,
                variant = HavenButtonVariant.SECONDARY,
                size = HavenButtonSize.SMALL
            )
        },
        content = {
            when {
                probing && idleTerminals.isEmpty() -> {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 18.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        HSpinner(small = true)
                        Text(
                            text = stringResource(R.string.terminal_limit_checking),
                            style = HavenType.desc,
                            color = h.muted
                        )
                    }
                }
                idleTerminals.isEmpty() -> {
                    Text(
                        text = stringResource(R.string.terminal_limit_none_idle),
                        style = HavenType.desc,
                        color = h.muted,
                        modifier = Modifier.padding(top = 18.dp)
                    )
                }
                else -> {
                    Text(
                        text = stringResource(R.string.terminal_limit_idle_hint),
                        style = HavenType.desc,
                        color = h.text2,
                        modifier = Modifier.padding(top = 14.dp)
                    )
                    idleTerminals.forEach { candidate ->
                        val closeDescription = stringResource(
                            R.string.terminal_limit_close_idle_description,
                            candidate.title
                        )
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 10.dp)
                                .heightIn(min = 44.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Text(
                                text = candidate.title,
                                style = HavenType.desc.copy(fontWeight = FontWeight.SemiBold),
                                color = h.text,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f)
                            )
                            HButton(
                                label = stringResource(R.string.terminal_limit_close_idle),
                                onClick = { onCloseIdle(candidate.terminalId) },
                                modifier = Modifier.semantics {
                                    contentDescription = closeDescription
                                },
                                variant = HavenButtonVariant.GHOST,
                                size = HavenButtonSize.SMALL
                            )
                        }
                    }
                }
            }
        }
    )
}

/**
 * Finding 011 — the three recovery actions of a dead terminal.
 *
 * This is intentionally an inline row, not a modal: the workspace and its
 * siblings stay visible and running, matching the per-terminal error model
 * (a dead terminal is not a dead workspace). The actions never mutate terminal
 * state themselves beyond calling the supplied callbacks, so a failed restart
 * cannot be hidden by this layer.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TerminalErrorActions(
    onRestart: () -> Unit,
    onDiagnostics: () -> Unit,
    onCopy: () -> Unit
) {
    FlowRow(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 24.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        HButton(
            label = stringResource(R.string.terminal_error_restart),
            onClick = onRestart,
            variant = HavenButtonVariant.PRIMARY,
            size = HavenButtonSize.SMALL
        )
        HButton(
            label = stringResource(R.string.terminal_error_diagnostics),
            onClick = onDiagnostics,
            variant = HavenButtonVariant.SECONDARY,
            size = HavenButtonSize.SMALL
        )
        HButton(
            label = stringResource(R.string.terminal_error_copy),
            onClick = onCopy,
            variant = HavenButtonVariant.SECONDARY,
            size = HavenButtonSize.SMALL
        )
    }
}
