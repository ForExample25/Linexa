package com.fem.linexa.ui.screens.activity

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import com.fem.linexa.R
import com.fem.linexa.core.format.FileSizeFormatter
import com.fem.linexa.domain.process.OperationRegistry
import com.fem.linexa.domain.resource.HostProcessSample
import com.fem.linexa.ui.components.DistroIdentity
import com.fem.linexa.ui.components.rememberIsForeground
import com.fem.linexa.ui.components.haven.HavenDestination
import com.fem.linexa.ui.components.haven.HavenScreen
import com.fem.linexa.ui.components.haven.HBottomNav
import com.fem.linexa.ui.components.haven.havenTabSwipe
import com.fem.linexa.ui.theme.haven.HavenDim
import com.fem.linexa.ui.components.haven.HTopBar
import com.fem.linexa.ui.components.haven.HPageHeader
import com.fem.linexa.ui.theme.haven.HavenTheme
import com.fem.linexa.ui.components.haven.HCard
import com.fem.linexa.ui.components.haven.HChevron
import com.fem.linexa.ui.components.haven.HDot
import com.fem.linexa.ui.components.haven.HIconCircle
import com.fem.linexa.ui.components.haven.HButton
import com.fem.linexa.ui.components.haven.HChip
import com.fem.linexa.ui.components.haven.HChipRow
import com.fem.linexa.ui.components.haven.HDialog
import com.fem.linexa.ui.components.haven.HHairline
import com.fem.linexa.ui.components.haven.HMetricPair
import com.fem.linexa.ui.components.haven.HProgress
import com.fem.linexa.ui.components.haven.HResourceCard
import com.fem.linexa.ui.components.haven.HResourceMetric
import com.fem.linexa.ui.components.haven.HSegmented
import com.fem.linexa.ui.components.haven.HSpinner
import com.fem.linexa.ui.components.haven.ResourceText
import com.fem.linexa.ui.theme.haven.HavenType

/**
 * The Activity tab — HAVEN (concept section 01, `fr-activity`).
 *
 * "Activity replaces a notifications drawer": one hero card answers "is
 * anything running?" (tap = open that workspace), three metric tiles carry the
 * host telemetry, the terminal-session rows list every open session of every
 * running workspace (tap = open that session), and the recent-activity feed
 * keeps an honest audit trail derived from persisted workspace facts.
 */
@Composable
fun ActivityScreen(
    onOpenWorkspace: (workspaceId: String, terminalId: String?) -> Unit,
    onSelectTab: (HavenDestination) -> Unit,
    onOpenOperation: (OperationRegistry.OperationSnapshot) -> Unit = {},
    viewModel: ActivityViewModel = hiltViewModel(),
    terminalViewModel: com.fem.linexa.ui.screens.terminal.ManagementTerminalViewModel = hiltViewModel()
) {
    val h = HavenTheme.colors
    val state by viewModel.uiState.collectAsState()
    val operations by viewModel.operations.collectAsState()
    val operationHistory by viewModel.operationHistory.collectAsState()
    val terminalSession by terminalViewModel.session.collectAsState()
    // Elapsed-time labels tick once a second while something is actually active.
    var operationNow by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(operations.isNotEmpty()) {
        while (operations.isNotEmpty()) {
            operationNow = System.currentTimeMillis()
            kotlinx.coroutines.delay(1_000)
        }
    }
    var hostEndTarget by remember { mutableStateOf<HostProcessSample?>(null) }
    var terminalOpen by androidx.compose.runtime.saveable.rememberSaveable {
        androidx.compose.runtime.mutableStateOf(false)
    }
    // Task 3: live info (operations, host process table, terminal sessions) is
    // ONE bounded card with three always-visible tabs. The selection is saved
    // across rotation/process death like the old expansion flag was.
    var liveTab by rememberSaveable { mutableIntStateOf(LIVE_TAB_OPERATIONS) }
    val hostTabSelected = liveTab == LIVE_TAB_HOST
    // One scroll state per tab, so switching tabs never re-scrolls another
    // tab's list and the card's content never grows the screen.
    val operationsListState = rememberLazyListState()
    val hostListState = rememberLazyListState()
    val sessionsListState = rememberLazyListState()
    //  (phase 8): the process list is ordered and its PSS
    // page-table walk is paid for only while the Host tab is visible. The raw
    // sample still feeds the tab's count, and the sort (with its per-comparison
    // name lowercasing) is deferred until the tab can actually show rows.
    val hostProcessCount = state.hostProcesses?.processes?.size ?: 0
    val hostRows = remember(state.hostProcesses?.processes, hostTabSelected) {
        if (hostTabSelected) {
            HostProcessPresentation.ordered(state.hostProcesses?.processes.orEmpty())
        } else {
            emptyList()
        }
    }
    val hostVisible = HostProcessPresentation.visible(hostRows, hostTabSelected)
    // The card is bounded to a share of the window so the page keeps scrolling
    // as one surface while each tab scrolls internally. Clamped so a short
    // phone still gets a usable list and a tall tablet/foldable does not turn
    // the card into a second full screen.
    val configuration = androidx.compose.ui.platform.LocalConfiguration.current
    val liveMaxHeight = remember(configuration.screenHeightDp) {
        (configuration.screenHeightDp.dp * 0.58f).coerceIn(240.dp, 520.dp)
    }

    androidx.compose.runtime.LaunchedEffect(terminalOpen) {
        if (terminalOpen) terminalViewModel.start()
    }

    androidx.activity.compose.BackHandler(enabled = terminalOpen) { terminalOpen = false }

    // Sampling + the read-only runtime bind live only while the screen is on
    // display: leaving the tab OR sending the app to the background stops the
    // poll loop (the composable stays composed in the background, so keying on
    // composition alone would keep reading /proc for nobody).
    val foreground by rememberIsForeground()
    // start after the destination's first frame. `withFrameNanos` is
    // the real frame signal, not a sleep — the effect resumes at the next
    // frame, so the first /proc scan can never race first composition (it used
    // to fire in the same frame, while ~1 000 pid entries were being probed).
    androidx.compose.runtime.LaunchedEffect(viewModel, foreground) {
        if (foreground) {
            androidx.compose.runtime.withFrameNanos { }
            viewModel.start()
        }
    }
    DisposableEffect(viewModel, foreground) {
        if (!foreground) viewModel.pause()
        onDispose { viewModel.pause() }
    }
    // only the visible Host tab renders process rows, so only then is
    // the PSS page-table walk worth paying for.
    androidx.compose.runtime.LaunchedEffect(hostTabSelected) {
        viewModel.setHostProcessesExpanded(hostTabSelected)
    }

    Scaffold(
        containerColor = h.bg,
        bottomBar = {
            HBottomNav(
                selected = HavenDestination.ACTIVITY,
                onSelect = onSelectTab,
                modifier = Modifier.graphicsLayer { alpha = if (terminalOpen) 0f else 1f },
                enabled = !terminalOpen
            )
        }
    ) { padding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .havenTabSwipe(
                    current = HavenDestination.ACTIVITY,
                    enabled = !terminalOpen,
                    onSelectTab = onSelectTab
                )
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding)
            ) {
                HavenScreen(statusBarInsets = false) {
            Column(modifier = Modifier.fillMaxSize()) {
                HPageHeader(
                    eyebrow = "LINEXA",
                    title = stringResource(R.string.haven_nav_activity),
                    trailing = {
                        HIconCircle(
                            iconRes = R.drawable.ic_haven_terminal,
                            contentDescription = stringResource(R.string.activity_management_terminal),
                            onClick = { terminalOpen = !terminalOpen }
                        )
                    }
                )

                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(
                        start = HavenDim.screenH,
                        end = HavenDim.screenH,
                        top = 12.dp,
                        bottom = 40.dp
                    ),
                    verticalArrangement = Arrangement.spacedBy(HavenDim.cardGap)
                ) {
                    // ── Resources: three scopes, never mixed ──
                    item(key = "resources-header") {
                        SectionHeader(
                            title = stringResource(R.string.activity_section_resources),
                            topPadding = 4.dp
                        )
                    }
                    item(key = "device") { DeviceCard(state.device) }
                    item(key = "app") { AppCard(state.app) }

                    // ── Active workspace ──
                    if (state.choices.isNotEmpty()) {
                        item(key = "workspace-picker") {
                            WorkspacePicker(
                                choices = state.choices,
                                selectedId = state.workspace?.workspaceId,
                                onSelect = viewModel::selectWorkspace
                            )
                        }
                    }
                    item(key = "workspace") {
                        val workspace = state.workspace
                        if (workspace != null) {
                            WorkspaceCard(
                                workspace = workspace,
                                onOpen = { onOpenWorkspace(workspace.workspaceId, null) }
                            )
                        } else {
                            HCard {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                                ) {
                                    HDot(color = h.muted, size = 6.5f)
                                    Text(
                                        text = stringResource(R.string.activity_nothing_running),
                                        style = HavenType.title,
                                        color = h.text2
                                    )
                                }
                                Text(
                                    text = stringResource(R.string.activity_nothing_running_body),
                                    style = HavenType.desc,
                                    color = h.text2,
                                    modifier = Modifier.padding(top = 8.dp)
                                )
                            }
                        }
                    }

                    // ── Live activity: ONE bounded card with three tabs ──
                    // Operations, host processes and terminal sessions used to
                    // be three stacked sections; they are now three
                    // always-visible tabs of a single card, so the page keeps
                    // one stable height and every list scrolls inside it.
                    item(key = "live-header") {
                        SectionHeader(
                            title = stringResource(R.string.activity_section_live),
                            topPadding = 4.dp
                        )
                    }
                    item(key = "live") {
                        LiveActivityCard(
                            operations = operations,
                            operationNow = operationNow,
                            host = state.hostProcesses,
                            hostProcessCount = hostProcessCount,
                            hostVisible = hostVisible,
                            sessions = state.sessions,
                            selectedTab = liveTab,
                            onSelectTab = { liveTab = it },
                            operationsListState = operationsListState,
                            hostListState = hostListState,
                            sessionsListState = sessionsListState,
                            maxHeight = liveMaxHeight,
                            onOpenOperation = onOpenOperation,
                            onCancelOperation = viewModel::cancelOperation,
                            onEndProcess = { hostEndTarget = it },
                            onOpenSession = onOpenWorkspace
                        )
                    }

                    // ── Recent operations: history, never mixed into live rows ──
                    if (operationHistory.isNotEmpty()) {
                        item(key = "history-header") {
                            SectionHeader(
                                title = stringResource(R.string.activity_section_recent_operations),
                                trailing = stringResource(
                                    R.string.operations_history_count,
                                    operationHistory.size
                                )
                            )
                        }
                        items(
                            count = operationHistory.take(MAX_HISTORY_ROWS).size,
                            key = { index -> "hist-${operationHistory[index].id}" }
                        ) { index ->
                            OperationHistoryCard(
                                operation = operationHistory[index],
                                onDismiss = { viewModel.dismissHistory(operationHistory[index].id) }
                            )
                        }
                    }

                    // ── Recent activity ──
                    item(key = "events-header") {
                        SectionHeader(title = stringResource(R.string.activity_section_recent))
                    }
                    if (state.events.isEmpty()) {
                        item(key = "events-empty") {
                            HCard {
                                Text(
                                    text = stringResource(R.string.activity_nothing_yet),
                                    style = HavenType.rowTitle,
                                    color = h.text2
                                )
                            }
                        }
                    } else {
                        item(key = "events") {
                            HCard(tight = true) {
                                Column(modifier = Modifier.padding(vertical = 6.dp)) {
                                    state.events.forEachIndexed { index, event ->
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(horizontal = 20.dp, vertical = 10.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                                        ) {
                                            HDot(
                                                color = when (event.kind) {
                                                    ActivityViewModel.EventKind.PRIMARY -> h.primary
                                                    ActivityViewModel.EventKind.BLUE -> h.blue
                                                    ActivityViewModel.EventKind.AMBER -> h.amber
                                                    ActivityViewModel.EventKind.RED -> h.red
                                                    ActivityViewModel.EventKind.MUTED -> h.muted
                                                },
                                                size = 7f
                                            )
                                            Text(
                                                text = event.label,
                                                style = HavenType.body.copy(fontSize = androidx.compose.ui.unit.TextUnit(14f, androidx.compose.ui.unit.TextUnitType.Sp)),
                                                color = h.text,
                                                modifier = Modifier.weight(1f),
                                                maxLines = 2
                                            )
                                            Text(
                                                text = event.relativeTime,
                                                style = HavenType.descMono,
                                                color = h.muted
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                    }
                }
            }
            }

            // Management terminal overlay — FULLSCREEN takeover.
            // 2026-08-31: a SIBLING of the Scaffold-padded box, not
            // a child — inside it the Scaffold padding (status-bar top inset +
            // the bottom-bar band under alpha 0) left blank strips above and
            // below the terminal. At this level the overlay spans the whole
            // window; the panel owns its own insets (bar statusBarsPadding,
            // extra keys navigationBarsPadding, surface imePadding).
            com.fem.linexa.ui.components.TerminalOverlay(
                visible = terminalOpen,
                modifier = Modifier.fillMaxSize()
            ) {
                com.fem.linexa.ui.screens.terminal.HavenManagementTerminalPanel(
                    session = terminalSession,
                    onDismiss = { terminalOpen = false },
                    onClose = {
                        terminalOpen = false
                        terminalViewModel.close()
                    },
                    modifier = Modifier.fillMaxSize()
                )
            }
        }
    }

    hostEndTarget?.let { target ->
        HDialog(
            title = stringResource(R.string.tm_end_confirm_title, target.name),
            body = stringResource(R.string.tm_end_confirm_message, target.name, target.pid),
            onDismiss = { hostEndTarget = null },
            actions = {
                HButton(
                    label = stringResource(R.string.common_cancel),
                    onClick = { hostEndTarget = null },
                    variant = com.fem.linexa.ui.components.haven.HavenButtonVariant.SECONDARY,
                    size = com.fem.linexa.ui.components.haven.HavenButtonSize.SMALL
                )
                HButton(
                    label = stringResource(R.string.tm_end_task),
                    onClick = {
                        viewModel.terminateHost(target)
                        hostEndTarget = null
                    },
                    variant = com.fem.linexa.ui.components.haven.HavenButtonVariant.DANGER,
                    size = com.fem.linexa.ui.components.haven.HavenButtonSize.SMALL
                )
            }
        )
    }
}

/** One readable host process; expands to the identity details the scan actually read. */
@Composable
private fun HostProcessCard(process: HostProcessSample, onEnd: () -> Unit) {
    val h = HavenTheme.colors
    var expanded by remember { mutableStateOf(false) }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { expanded = !expanded }
            .padding(horizontal = 16.dp, vertical = 11.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            HDot(
                color = when (process.stateChar) {
                    'R' -> h.primary
                    'S', 'I' -> h.text2
                    'D', 'Z', 'T', 't' -> h.amber
                    else -> h.red
                }
            )
            Column(
                modifier = Modifier
                    .weight(1f)
                    .padding(start = 10.dp)
            ) {
                Text(
                    text = process.name,
                    style = HavenType.body.copy(fontWeight = FontWeight.SemiBold),
                    color = h.text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = buildString {
                        append("PID ${process.pid}")
                        append(" · ${ResourceText.percent(process.cpuPercentOfDevice)}")
                        append(
                            " · " + (process.memKb
                                ?.let { FileSizeFormatter.format(it * 1024L) }
                                ?: "—")
                        )
                        append(" · ${processStateLabel(process.stateChar)}")
                    },
                    style = HavenType.mono12,
                    color = h.muted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 2.dp)
                )
            }
            HChevron(expanded = expanded)
        }
        if (expanded) {
            Column(modifier = Modifier.padding(top = 8.dp, start = 17.dp)) {
                process.command?.let {
                    Text(
                        text = it,
                        style = HavenType.mono12,
                        color = h.text2,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                val details = buildList {
                    process.uid?.let { add(stringResource(R.string.activity_host_uid, it)) }
                    process.parentPid?.let { add(stringResource(R.string.tm_process_parent, it)) }
                    process.threads?.let { add(stringResource(R.string.activity_host_threads, it)) }
                    process.lastCore?.let { add(stringResource(R.string.activity_host_core, it)) }
                    if (process.isSelf) add(stringResource(R.string.activity_host_self))
                }
                if (details.isNotEmpty()) {
                    Text(
                        text = details.joinToString(" · "),
                        style = HavenType.mono12,
                        color = h.muted,
                        modifier = Modifier.padding(top = 4.dp)
                    )
                }
                if (process.canSignal && !process.isProtected) {
                    HButton(
                        label = stringResource(R.string.processes_terminate),
                        onClick = onEnd,
                        variant = com.fem.linexa.ui.components.haven.HavenButtonVariant.DANGER,
                        size = com.fem.linexa.ui.components.haven.HavenButtonSize.SMALL,
                        modifier = Modifier.padding(top = 8.dp)
                    )
                } else {
                    Text(
                        text = stringResource(
                            if (process.isProtected) {
                                R.string.activity_host_protected
                            } else {
                                R.string.activity_host_not_signalable
                            }
                        ),
                        style = HavenType.small,
                        color = h.muted,
                        modifier = Modifier.padding(top = 8.dp)
                    )
                }
            }
        }
    }
}

// ── Live card tabs ─────────────────────────────────────────────────────────

/** Tab order is fixed: operations, host processes, terminal sessions. */
private const val LIVE_TAB_OPERATIONS = 0
private const val LIVE_TAB_HOST = 1
private const val LIVE_TAB_SESSIONS = 2

/** One live terminal session row; tapping opens that session's workspace. */
@Composable
private fun SessionRow(
    session: ActivityViewModel.SessionRow,
    onClick: () -> Unit
) {
    val h = HavenTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 20.dp, vertical = 10.dp)
            .heightIn(min = HavenDim.rowMin),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Box(
            modifier = Modifier
                .size(HavenDim.ric)
                .clip(RoundedCornerShape(HavenDim.rRic))
                .background(h.tint),
            contentAlignment = Alignment.Center
        ) {
            Text(
                // 2026-08-31: compact display label; the row click
                // stays on the internal id.
                text = session.displayId,
                style = HavenType.small.copy(
                    fontFamily = HavenType.mono,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = androidx.compose.ui.unit.TextUnit(
                        13f,
                        androidx.compose.ui.unit.TextUnitType.Sp
                    )
                ),
                color = h.primary
            )
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = "${session.displayId} · ${session.workspaceName}",
                style = HavenType.rowTitle,
                color = h.text,
                maxLines = 2
            )
        }
        val sessionStatus = if (session.isRunning) {
            stringResource(R.string.terminal_state_running)
        } else {
            stringResource(R.string.terminal_state_starting)
        }
        // One quiet dot carries the state; the old row printed "Running" twice
        // (once as a subtitle and once in HStatus).
        HDot(
            color = if (session.isRunning) h.primary else h.blue,
            size = 6.5f,
            modifier = Modifier.semantics {
                contentDescription = sessionStatus
            }
        )
    }
}

/**
 * Task 3 — the single bounded card that carries every live Activity list.
 *
 * One card, three always-visible tabs (operations, host processes, terminal
 * sessions), each with its live count. The tab bodies scroll inside a
 * window-relative max height, so the Activity page itself never grows with the
 * process table and every row stays reachable. Tab selection is hoisted by the
 * screen (saved across recreation); this composable only renders it.
 *
 * It reads the SAME ViewModel flows as before — no second poller, model or
 * lifecycle. The Host tab is the only one that orders rows and turns on PSS
 * sampling (the screen keys [ActivityViewModel.setHostProcessesExpanded] on
 * the selection).
 */
@Composable
private fun LiveActivityCard(
    operations: List<OperationRegistry.OperationSnapshot>,
    operationNow: Long,
    host: ActivityViewModel.HostProcessState?,
    hostProcessCount: Int,
    hostVisible: List<HostProcessSample>,
    sessions: List<ActivityViewModel.SessionRow>,
    selectedTab: Int,
    onSelectTab: (Int) -> Unit,
    operationsListState: androidx.compose.foundation.lazy.LazyListState,
    hostListState: androidx.compose.foundation.lazy.LazyListState,
    sessionsListState: androidx.compose.foundation.lazy.LazyListState,
    maxHeight: androidx.compose.ui.unit.Dp,
    onOpenOperation: (OperationRegistry.OperationSnapshot) -> Unit,
    onCancelOperation: (String) -> Unit,
    onEndProcess: (HostProcessSample) -> Unit,
    onOpenSession: (String, String?) -> Unit
) {
    val h = HavenTheme.colors
    val labels = listOf(
        stringResource(
            R.string.activity_tab_count,
            stringResource(R.string.activity_tab_operations),
            operations.size
        ),
        stringResource(
            R.string.activity_tab_count,
            stringResource(R.string.activity_tab_host),
            hostProcessCount
        ),
        stringResource(
            R.string.activity_tab_count,
            stringResource(R.string.activity_tab_sessions),
            sessions.size
        )
    )
    HCard(tight = true) {
        HSegmented(
            options = labels,
            selected = selectedTab,
            onSelect = onSelectTab,
            modifier = Modifier.padding(
                start = HavenDim.cardPad,
                end = HavenDim.cardPad,
                top = HavenDim.cardPad,
                bottom = 10.dp
            )
        )
        val listModifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 132.dp, max = maxHeight)
        when (selectedTab) {
            LIVE_TAB_HOST -> LazyColumn(
                state = hostListState,
                modifier = listModifier,
                contentPadding = PaddingValues(bottom = 12.dp)
            ) {
                item(key = "host-scope") {
                    Text(
                        text = when {
                            host == null -> stringResource(R.string.activity_measuring)
                            !host.scopeLimited -> stringResource(
                                R.string.activity_host_scope_complete,
                                host.readableProcesses
                            )
                            else -> stringResource(
                                R.string.activity_host_scope_limited,
                                host.readableProcesses,
                                host.inaccessibleProcesses
                            )
                        },
                        style = HavenType.desc,
                        color = h.muted,
                        modifier = Modifier.padding(
                            start = HavenDim.cardPad,
                            end = HavenDim.cardPad,
                            top = 2.dp,
                            bottom = 10.dp
                        )
                    )
                }
                if (host != null && hostProcessCount == 0) {
                    item(key = "host-empty") {
                        LiveTabEmpty(title = stringResource(R.string.processes_empty))
                    }
                }
                items(
                    count = hostVisible.size,
                    key = { index -> HostProcessPresentation.key(hostVisible[index]) }
                ) { index ->
                    HostProcessCard(
                        process = hostVisible[index],
                        onEnd = { onEndProcess(hostVisible[index]) }
                    )
                    if (index < hostVisible.size - 1) {
                        HHairline(modifier = Modifier.padding(horizontal = HavenDim.cardPad))
                    }
                }
            }

            LIVE_TAB_SESSIONS -> LazyColumn(
                state = sessionsListState,
                modifier = listModifier,
                contentPadding = PaddingValues(bottom = 12.dp)
            ) {
                if (sessions.isEmpty()) {
                    item(key = "sessions-empty") {
                        LiveTabEmpty(
                            title = stringResource(R.string.activity_no_open_sessions),
                            body = stringResource(R.string.activity_no_open_sessions_desc)
                        )
                    }
                }
                items(
                    count = sessions.size,
                    key = { index ->
                        val row = sessions[index]
                        "session-${row.workspaceId}-${row.terminalId}"
                    }
                ) { index ->
                    val session = sessions[index]
                    SessionRow(
                        session = session,
                        onClick = { onOpenSession(session.workspaceId, session.terminalId) }
                    )
                    if (index < sessions.size - 1) {
                        HHairline(modifier = Modifier.padding(horizontal = HavenDim.cardPad))
                    }
                }
            }

            else -> LazyColumn(
                state = operationsListState,
                modifier = listModifier,
                contentPadding = PaddingValues(bottom = 12.dp)
            ) {
                if (operations.isEmpty()) {
                    item(key = "operations-empty") {
                        LiveTabEmpty(
                            title = stringResource(R.string.operations_empty),
                            body = stringResource(R.string.operations_empty_desc)
                        )
                    }
                }
                items(
                    count = operations.size,
                    key = { index -> "op-${operations[index].id}" }
                ) { index ->
                    val operation = operations[index]
                    ActiveOperationCard(
                        operation = operation,
                        nowMillis = operationNow,
                        onOpen = { onOpenOperation(operation) },
                        onCancel = { onCancelOperation(operation.id) }
                    )
                    if (index < operations.size - 1) {
                        HHairline(modifier = Modifier.padding(horizontal = HavenDim.cardPad))
                    }
                }
            }
        }
    }
}

/** Per-tab empty state: plain text on the card surface, never a nested card. */
@Composable
private fun LiveTabEmpty(title: String, body: String? = null) {
    val h = HavenTheme.colors
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = HavenDim.cardPad, vertical = 18.dp)
    ) {
        Text(text = title, style = HavenType.rowTitle, color = h.text2)
        if (body != null) {
            Text(
                text = body,
                style = HavenType.desc,
                color = h.muted,
                modifier = Modifier.padding(top = 4.dp)
            )
        }
    }
}

private const val MAX_HISTORY_ROWS = 5

/**
 * One live Linexa operation. Every value comes from [OperationRegistry]; the
 * card never invents a fraction, a total or a success state. Tapping returns
 * to the owning workflow (install screen or workspace), and Cancel is offered
 * only when the owner declared the operation cancellable.
 */
@Composable
private fun ActiveOperationCard(
    operation: OperationRegistry.OperationSnapshot,
    nowMillis: Long,
    onOpen: () -> Unit,
    onCancel: () -> Unit
) {
    val h = HavenTheme.colors
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(role = Role.Button) { onOpen() }
            .padding(horizontal = 16.dp, vertical = 12.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            HDot(
                color = when (operation.state) {
                    OperationRegistry.State.PAUSED -> h.amber
                    OperationRegistry.State.CANCELLING -> h.amber
                    OperationRegistry.State.FAILED -> h.red
                    else -> h.primary
                }
            )
            Column(
                modifier = Modifier
                    .weight(1f)
                    .padding(start = 10.dp)
            ) {
                Text(
                    text = operation.title,
                    style = HavenType.body.copy(fontWeight = FontWeight.SemiBold),
                    color = h.text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = buildString {
                        append(operationTypeLabel(operation.type))
                        operation.workspaceName?.takeIf { it.isNotBlank() }?.let {
                            append(" · ")
                            append(it)
                        }
                        append(" · ")
                        append(operationPhaseLabel(operation.phase))
                    },
                    style = HavenType.desc,
                    color = h.text2,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 2.dp)
                )
            }
            if (operation.progress == null &&
                (operation.state == OperationRegistry.State.RUNNING ||
                    operation.state == OperationRegistry.State.QUEUED)
            ) {
                HSpinner(small = true)
            } else {
                Text(
                    text = operationStateLabel(operation.state),
                    style = HavenType.descMono,
                    color = if (operation.state == OperationRegistry.State.PAUSED) h.amber else h.text2
                )
            }
        }

        operation.progress?.let { fraction ->
            HProgress(
                fraction = fraction,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 10.dp)
            )
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = buildString {
                    if (operation.bytesDone != null) {
                        append(FileSizeFormatter.format(operation.bytesDone))
                        operation.bytesTotal?.takeIf { it > 0 }?.let {
                            append(" / ")
                            append(FileSizeFormatter.format(it))
                        }
                        append(" · ")
                    }
                    operation.progress?.let {
                        append("${(it * 100).toInt()}% · ")
                    }
                    append(elapsedLabel(nowMillis - operation.startedAtMillis))
                },
                style = HavenType.mono12,
                color = h.muted
            )
            Spacer(modifier = Modifier.weight(1f))
            if (operation.cancellable) {
                HButton(
                    label = stringResource(R.string.operations_cancel),
                    onClick = onCancel,
                    variant = com.fem.linexa.ui.components.haven.HavenButtonVariant.GHOST,
                    size = com.fem.linexa.ui.components.haven.HavenButtonSize.SMALL
                )
            } else {
                Text(
                    text = stringResource(R.string.operations_not_cancellable),
                    style = HavenType.small,
                    color = h.muted
                )
            }
        }
    }
}

@Composable
private fun OperationHistoryCard(
    operation: OperationRegistry.OperationSnapshot,
    onDismiss: () -> Unit
) {
    val h = HavenTheme.colors
    HCard(tight = true) {
        Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 11.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                HDot(
                    if (operation.state == OperationRegistry.State.COMPLETED) h.primary else h.red
                )
                Column(modifier = Modifier
                    .weight(1f)
                    .padding(start = 10.dp)) {
                    Text(
                        text = operation.title,
                        style = HavenType.body.copy(fontWeight = FontWeight.SemiBold),
                        color = h.text,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = operationTypeLabel(operation.type) + " · " +
                            operationStateLabel(operation.state),
                        style = HavenType.desc,
                        color = h.text2
                    )
                }
                HButton(
                    label = stringResource(R.string.operations_dismiss),
                    onClick = onDismiss,
                    variant = com.fem.linexa.ui.components.haven.HavenButtonVariant.GHOST,
                    size = com.fem.linexa.ui.components.haven.HavenButtonSize.SMALL
                )
            }
            operation.error?.takeIf { it.isNotBlank() }?.let { error ->
                Text(
                    text = error.take(240),
                    style = HavenType.small,
                    color = h.red,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 6.dp)
                )
            }
        }
    }
}

@Composable
private fun operationTypeLabel(type: OperationRegistry.Type): String = stringResource(
    when (type) {
        OperationRegistry.Type.ROOTFS_DOWNLOAD -> R.string.operation_type_rootfs_download
        OperationRegistry.Type.ROOTFS_ANALYZE -> R.string.operation_type_rootfs_analyze
        OperationRegistry.Type.ROOTFS_INSTALL -> R.string.operation_type_rootfs_install
        OperationRegistry.Type.ROOTFS_IMPORT -> R.string.operation_type_rootfs_import
        OperationRegistry.Type.PACKAGE_INSTALL -> R.string.operation_type_package_install
        OperationRegistry.Type.PACKAGE_REMOVE -> R.string.operation_type_package_remove
        OperationRegistry.Type.PACKAGE_UPDATE -> R.string.operation_type_package_update
        OperationRegistry.Type.PACKAGE_UPGRADE -> R.string.operation_type_package_upgrade
        OperationRegistry.Type.PACKAGE_REFRESH -> R.string.operation_type_package_refresh
        OperationRegistry.Type.APP_INSTALL -> R.string.operation_type_app_install
        OperationRegistry.Type.WORKSPACE_FEATURE -> R.string.operation_type_feature
    }
)

@Composable
private fun operationStateLabel(state: OperationRegistry.State): String = stringResource(
    when (state) {
        OperationRegistry.State.QUEUED -> R.string.operation_state_queued
        OperationRegistry.State.RUNNING -> R.string.operation_state_running
        OperationRegistry.State.PAUSED -> R.string.operation_state_paused
        OperationRegistry.State.CANCELLING -> R.string.operation_state_cancelling
        OperationRegistry.State.COMPLETED -> R.string.operation_state_completed
        OperationRegistry.State.FAILED -> R.string.operation_state_failed
        OperationRegistry.State.CANCELLED -> R.string.operation_state_cancelled
    }
)

@Composable
private fun operationPhaseLabel(phase: OperationRegistry.Phase): String = stringResource(
    when (phase) {
        OperationRegistry.Phase.QUEUED -> R.string.operation_phase_queued
        OperationRegistry.Phase.DOWNLOADING -> R.string.operation_phase_downloading
        OperationRegistry.Phase.ANALYZING -> R.string.operation_phase_analyzing
        OperationRegistry.Phase.WAITING_CONFIRMATION -> R.string.operation_phase_waiting_confirmation
        OperationRegistry.Phase.EXTRACTING -> R.string.operation_phase_extracting
        OperationRegistry.Phase.FIXING -> R.string.operation_phase_fixing
        OperationRegistry.Phase.FINALIZING -> R.string.operation_phase_finalizing
        OperationRegistry.Phase.VERIFYING -> R.string.operation_phase_verifying
        OperationRegistry.Phase.INSTALLING -> R.string.operation_phase_installing
        OperationRegistry.Phase.REMOVING -> R.string.operation_phase_removing
        OperationRegistry.Phase.REFRESHING -> R.string.operation_phase_refreshing
        OperationRegistry.Phase.UPGRADING -> R.string.operation_phase_upgrading
        OperationRegistry.Phase.PROVISIONING -> R.string.operation_phase_provisioning
        OperationRegistry.Phase.WAITING_FOR_LOCK -> R.string.operation_phase_waiting_for_lock
    }
)

/** mm:ss under an hour, h:mm:ss above — no locale-dependent unit names. */
private fun elapsedLabel(elapsedMs: Long): String {
    val totalSeconds = (elapsedMs.coerceAtLeast(0L) / 1000L)
    val hours = totalSeconds / 3600
    val minutes = (totalSeconds % 3600) / 60
    val seconds = totalSeconds % 60
    return if (hours > 0) {
        "%d:%02d:%02d".format(hours, minutes, seconds)
    } else {
        "%02d:%02d".format(minutes, seconds)
    }
}

@Composable
private fun SectionHeader(
    title: String,
    trailing: String? = null,
    topPadding: androidx.compose.ui.unit.Dp = HavenDim.sectionTop
) {
    val h = HavenTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = topPadding, bottom = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = title,
            style = HavenType.section,
            color = h.muted
        )
        Spacer(modifier = Modifier.weight(1f))
        if (trailing != null) {
            Text(
                text = trailing,
                style = HavenType.desc.copy(fontWeight = FontWeight.SemiBold),
                color = h.primary
            )
        }
    }
}

// ── Resource scopes ──────────────────────────────────────────────────────

private const val RAM_HIGH = 0.75f
private const val RAM_CRITICAL = 0.90f

/** Device scope: the whole phone. Nothing here comes from the app or the workspace. */
@Composable
private fun DeviceCard(device: ActivityViewModel.DeviceMetrics?) {
    val h = HavenTheme.colors
    val fraction = device?.ramFraction
    val pressure: Pair<String?, Color> = when {
        fraction == null -> null to h.muted
        fraction >= RAM_CRITICAL -> stringResource(R.string.activity_pressure_critical) to h.red
        fraction >= RAM_HIGH -> stringResource(R.string.activity_pressure_high) to h.amber
        else -> stringResource(R.string.activity_pressure_normal) to h.primary
    }
    val statusText = pressure.first
    val statusColor = pressure.second
    HResourceCard(
        title = stringResource(R.string.activity_device_title),
        caption = stringResource(R.string.activity_device_caption),
        iconRes = R.drawable.ic_haven_cpu,
        accent = h.primary,
        status = statusText,
        statusColor = statusColor
    ) {
        HMetricPair(
            start = {
                HResourceMetric(
                    label = stringResource(R.string.activity_cpu),
                    value = ResourceText.percent(device?.cpuPercent),
                    fraction = device?.cpuPercent?.let { it / 100f },
                    accent = h.primary,
                    detail = cpuDetail(
                        availability = device?.cpuAvailability,
                        availableDetail = device?.let {
                            stringResource(R.string.activity_cores, it.cores)
                        },
                        unavailableDetail = stringResource(R.string.activity_cpu_device_unavailable)
                    )
                )
            },
            end = {
                HResourceMetric(
                    label = stringResource(R.string.activity_ram),
                    value = ResourceText.bytes(device?.ramUsedBytes),
                    fraction = fraction,
                    accent = statusColor.takeIf { fraction != null } ?: h.primary,
                    detail = device?.ramTotalBytes?.let {
                        stringResource(R.string.activity_ram_of, ResourceText.bytes(it))
                    } ?: stringResource(R.string.activity_measuring)
                )
            }
        )
    }
}

/** App scope: the Linexa process itself — the Linux workspace is a different set of pids. */
@Composable
private fun AppCard(app: ActivityViewModel.AppMetrics?) {
    val h = HavenTheme.colors
    HResourceCard(
        title = stringResource(R.string.activity_app_title),
        caption = stringResource(R.string.activity_app_caption),
        iconRes = R.drawable.ic_haven_box,
        accent = h.blue
    ) {
        HMetricPair(
            start = {
                HResourceMetric(
                    label = stringResource(R.string.activity_cpu),
                    value = ResourceText.percent(app?.cpuPercent),
                    fraction = app?.cpuPercent?.let { it / 100f },
                    accent = h.blue,
                    detail = cpuDetail(
                        availability = app?.cpuAvailability,
                        availableDetail = stringResource(R.string.activity_of_device_cpu),
                        unavailableDetail = stringResource(R.string.activity_cpu_unavailable)
                    )
                )
            },
            end = {
                HResourceMetric(
                    label = stringResource(R.string.activity_ram),
                    value = ResourceText.bytes(app?.ramBytes, approximate = app?.ramIsProportional == false),
                    fraction = app?.ramFraction,
                    accent = h.blue,
                    detail = app?.ramFraction?.let {
                        stringResource(R.string.activity_of_device_ram, ResourceText.percent(it * 100f))
                    } ?: stringResource(R.string.activity_measuring)
                )
            }
        )
    }
}

/** Workspace scope: the monitored workspace's own process tree. Tap opens it. */
@Composable
private fun WorkspaceCard(
    workspace: ActivityViewModel.WorkspaceMetrics,
    onOpen: () -> Unit
) {
    val h = HavenTheme.colors
    val footer = buildList {
        add(stringResource(R.string.sessions_processes_count, workspace.processCount))
        if (workspace.terminalCount > 0) {
            add(
                if (workspace.terminalCount == 1) {
                    stringResource(R.string.activity_terminal_one)
                } else {
                    stringResource(R.string.activity_terminals_n, workspace.terminalCount)
                }
            )
        }
        workspace.uptimeLabel?.let { add(stringResource(R.string.activity_uptime, it)) }
    }.joinToString(" · ")

    HResourceCard(
        title = workspace.name,
        caption = stringResource(R.string.activity_workspace_caption),
        iconRes = R.drawable.ic_linexa_container,
        accent = h.amber,
        status = stringResource(
            if (workspace.isStarting) R.string.activity_status_starting else R.string.activity_status_running
        ),
        statusColor = if (workspace.isStarting) h.blue else h.primary,
        leading = {
            DistroIdentity(
                distroId = workspace.distroId,
                letter = workspace.avatarLetter,
                color = h.primary.copy(alpha = 0.85f),
                size = HavenDim.glyph
            )
        },
        onClick = onOpen
    ) {
        HMetricPair(
            start = {
                HResourceMetric(
                    label = stringResource(R.string.activity_cpu),
                    value = ResourceText.percent(workspace.cpuPercent),
                    fraction = workspace.cpuPercent?.let { it / 100f },
                    accent = h.amber,
                    detail = cpuDetail(
                        availability = workspace.cpuAvailability,
                        availableDetail = stringResource(R.string.activity_of_device_cpu),
                        unavailableDetail = stringResource(R.string.activity_workspace_unreadable)
                    ),
                    prominent = true
                )
            },
            end = {
                HResourceMetric(
                    label = stringResource(R.string.activity_ram),
                    value = ResourceText.kb(workspace.ramKb, approximate = !workspace.ramIsProportional),
                    fraction = workspace.ramFraction,
                    accent = h.amber,
                    detail = when {
                        workspace.ramKb == null -> stringResource(R.string.activity_measuring)
                        !workspace.ramIsProportional -> stringResource(R.string.activity_ram_upper_bound)
                        else -> workspace.ramFraction?.let {
                            stringResource(R.string.activity_of_device_ram, ResourceText.percent(it * 100f))
                        }
                    },
                    prominent = true
                )
            }
        )
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 16.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = footer,
                style = HavenType.mono12,
                color = h.muted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            HChevron()
        }
    }
}

/** Shown only while several workspaces run: which one the Workspace card describes. */
@Composable
private fun WorkspacePicker(
    choices: List<ActivityViewModel.MonitorChoice>,
    selectedId: String?,
    onSelect: (String) -> Unit
) {
    HChipRow(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
    ) {
        choices.forEach { choice ->
            HChip(
                label = choice.name,
                selected = choice.workspaceId == selectedId,
                onClick = { onSelect(choice.workspaceId) }
            )
        }
    }
}

/**
 * The line under a CPU value: the qualifier when there is a number, otherwise
 * *why* there is not — still measuring (CPU is a delta; the first sample has no
 * answer) versus not measurable on this device. A bare dash would not say which.
 */
@Composable
private fun cpuDetail(
    availability: ActivityViewModel.Availability?,
    availableDetail: String?,
    unavailableDetail: String
): String? = when (availability) {
    ActivityViewModel.Availability.AVAILABLE -> availableDetail
    ActivityViewModel.Availability.UNAVAILABLE -> unavailableDetail
    ActivityViewModel.Availability.MEASURING, null -> stringResource(R.string.activity_measuring)
}
