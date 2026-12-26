package com.fem.linexa.ui.screens.workspace

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.fem.linexa.R
import com.fem.linexa.domain.commands.ShortcutPins
import com.fem.linexa.domain.commands.ShortcutPinsOrdering
import com.fem.linexa.domain.launcher.AppCompatibilityIssue
import com.fem.linexa.domain.launcher.AppEnvironment
import com.fem.linexa.domain.launcher.LauncherApp
import com.fem.linexa.domain.launcher.LauncherCompatibility
import com.fem.linexa.domain.launcher.LauncherSecurity
import com.fem.linexa.domain.launcher.formatMegabytes
import com.fem.linexa.service.installer.AppInstallCoordinator
import com.fem.linexa.service.installer.PendingAppOperation
import com.fem.linexa.ui.screens.terminal.TerminalSelectionSource
import com.fem.linexa.ui.components.haven.AppBlobIcon
import com.fem.linexa.ui.components.haven.HButton
import com.fem.linexa.ui.components.haven.HavenMotion
import com.fem.linexa.ui.components.haven.ItemPhase
import com.fem.linexa.ui.components.haven.LocalHavenMotions
import com.fem.linexa.ui.components.haven.motionItem
import com.fem.linexa.ui.components.haven.rememberMotionItems
import com.fem.linexa.ui.components.haven.HavenButtonSize
import com.fem.linexa.ui.components.haven.HavenButtonVariant
import com.fem.linexa.ui.components.haven.HCard
import com.fem.linexa.ui.components.haven.HChip
import com.fem.linexa.ui.components.haven.HIconGhost
import com.fem.linexa.ui.components.haven.HMenu
import com.fem.linexa.ui.components.haven.HMenuItem
import com.fem.linexa.ui.components.haven.HSpinner
import com.fem.linexa.ui.components.haven.HSheet
import com.fem.linexa.ui.components.haven.HProgress
import com.fem.linexa.ui.components.haven.HToggle
import com.fem.linexa.ui.theme.haven.HavenDim
import com.fem.linexa.ui.theme.haven.ShapeRole
import com.fem.linexa.ui.theme.haven.HavenTheme
import com.fem.linexa.ui.theme.haven.HavenType

/**
 * The App Launcher grid — the Apps tab's presentation (App Launcher redesign).
 *
 * ## What this screen is
 *
 * An icon grid of the workspace's installable/launchable APPLICATIONS — the
 * catalog's `application` nodes — each with its organic badge, line-art brand
 * mark, name, category and MEASURED install state. Tapping an installed app launches it (CLI tools open
 * the integrated terminal and run there; apps without a launch command get a
 * shell); tapping a not-installed app confirms and installs it IN THE
 * BACKGROUND through the [AppInstallCoordinator] — the user stays here, a
 * compact indicator shows live progress, and the tile's state updates when the
 * guest verifies it. Long-press opens the management menu (Pin / Favorite /
 * Home screen / Edit command / Uninstall), adapting to the app's measured
 * state.
 *
 * ## What is deliberately reused
 *
 *  - [LauncherBadge]/[LauncherIconCatalog] — the launcher's own badge. The
 *    Commands grid keeps [AppBlobIcon] and its tonal language: an application
 *    brand and a command glyph are different identities, so they stay
 *    visually distinct on purpose.
 *  - [ShortcutPinsViewModel] — the same per-workspace pins store the Commands
 *    grid persists (an app id is `builtin:`-namespaced exactly like a command
 *    leaf's, so both surfaces can pin the same entity without collision).
 *  - [ShortcutPinsOrdering] — the same "pinned lifts to the top" rule.
 *
 * Pure arrangement logic lives in [LauncherGridModel] (JVM-testable).
 */
@Composable
fun AppLauncherSegment(
    workspaceId: String,
    launcherViewModel: AppLauncherViewModel,
    installTracker: AppInstallTracker,
    pinsViewModel: ShortcutPinsViewModel,
    onOpenTerminal: (String, TerminalSelectionSource) -> Unit,
    onAddCustomCommand: (name: String, command: String) -> Unit,
    // 2026-11 UI pass: the two workspace-tool entries (Packages / Files) were
    // moved from the Settings tab's Tools card to right above this segment's
    // search field. They push the SAME destinations the old rows navigated to
    // (WorkspaceRoutes.PACKAGE_MANAGER / FILE_MANAGER), so no screen, route or
    // ViewModel is duplicated — only the launcher's entry point changed.
    onOpenPackageManager: () -> Unit,
    onOpenFileManager: () -> Unit,
    // the agent warning's "Turn off shared storage" entry point. The
    // screen owns segment selection; this surface only asks to go there.
    onOpenFeatures: () -> Unit = {},
    // 2026-12: the peek sheet is the app's only details surface. The full
    // details page is retired for now, so the grid reports no navigation
    // intent — every "Details" entry opens the measured-state sheet instead.
    modifier: Modifier = Modifier,
    // Hoisted by WorkspaceScreen so the grid's scroll position survives
    // segment switches (and the terminal overlay blinking over the page).
    gridState: LazyGridState = rememberLazyGridState(),
    // MOT-4: bounded first-composition reveal. WorkspaceScreen owns the
    // saveable "already played" flag, so re-entering the segment never
    // replays it; this segment consumes the flag after the first frame.
    staggerReveal: Boolean = false,
    onStaggerConsumed: () -> Unit = {},
    /**
     * the workspace facts catalog metadata is checked against. The
     * default is "nothing measured", so previews/tests never acquire a fake
     * capability; WorkspaceScreen supplies the real one.
     */
    appEnvironment: AppEnvironment = AppEnvironment()
) {
    val h = HavenTheme.colors
    val state by launcherViewModel.state.collectAsState()
    val launchStates by launcherViewModel.launchStates.collectAsState()
    val launchedTerminal by launcherViewModel.launchedTerminal.collectAsState()
    val rootShellState by launcherViewModel.rootShellState.collectAsState()
    val normalShellState by launcherViewModel.normalShellState.collectAsState()
    val installStates by installTracker.states.collectAsState()
    val probing by installTracker.probing.collectAsState()
    val pins by pinsViewModel.pins.collectAsState()
    // hidden apps stay persisted but out of the grid unless the user
    // explicitly asks to see them (the chip appears only when N > 0).
    var showHidden by rememberSaveable { mutableStateOf(false) }

    // The confirmation dialogs (install/uninstall) and the context menu's
    // target — rememberSaveable so a rotation does not lose an open dialog.
    var installTarget by rememberSaveable { mutableStateOf<String?>(null) }
    var uninstallTarget by rememberSaveable { mutableStateOf<String?>(null) }
    var menuTargetId by remember { mutableStateOf<String?>(null) }
    // The context menu's platform-owning requests (dialog state, not saveable —
    // a rotation mid-dialog re-asks rather than resurrecting stale text).
    var homeShortcutRequest by remember { mutableStateOf<AppLauncherViewModel.HomeShortcutRequest?>(null) }
    var editRequest by remember { mutableStateOf<AppLauncherViewModel.LauncherEditRequest?>(null) }

    // The first frame composes the visible tiles with their reveal state; only
    // then is the flag consumed, so tiles that scroll in later (including
    // during the reveal window) compose at their final value and never replay
    // the stagger. Reduced motion makes the whole window zero-length.
    LaunchedEffect(workspaceId, staggerReveal) {
        if (staggerReveal) {
            withFrameNanos { }
            onStaggerConsumed()
        }
    }

    // The home-screen shortcut deep-link target (set per workspace attach).
    LaunchedEffect(workspaceId) { currentWorkspaceIdForShortcuts = workspaceId }

    // Adopt re-measured install states into the launcher's rows.
    LaunchedEffect(installStates) { launcherViewModel.adoptStates(installStates) }

    // The Apps tab is the moment a package may have changed outside this app
    // (another terminal, Package Manager, an apt run). Re-measure on every
    // entry so an externally installed app stops showing "Unknown state".
    LaunchedEffect(workspaceId) { installTracker.refresh() }

    // Open + focus the terminal an app launch opened. Root shell is opened
    // from the terminal's Recent Sessions menu instead; that surface
    // owns its own focus, so this effect must never consume or re-select it.
    LaunchedEffect(launchedTerminal, rootShellState, normalShellState) {
        val terminalId = launchedTerminal ?: return@LaunchedEffect
        if ((rootShellState as? AppLaunchState.Launched)?.terminalId == terminalId) {
            return@LaunchedEffect
        }
        if ((normalShellState as? AppLaunchState.Launched)?.terminalId == terminalId) {
            return@LaunchedEffect
        }
        launcherViewModel.consumeLaunchedTerminal()
        onOpenTerminal(terminalId, TerminalSelectionSource.ExternalOpenRequest)
    }

    Column(modifier = modifier) {
        // ── Compact install indicators (near the top of the app, as required) ──
        if (state.jobs.isNotEmpty()) {
            val active = state.jobs.filter { it.isActive }
            val finished = state.jobs.filter { !it.isActive }
            if (active.isNotEmpty()) {
                AppInstallIndicatorList(jobs = active)
                Spacer(modifier = Modifier.height(10.dp))
            } else if (finished.isNotEmpty()) {
                AppInstallIndicatorList(
                    jobs = finished.take(1),
                    onDismiss = { job -> launcherViewModel.dismissJob(job.app) }
                )
                Spacer(modifier = Modifier.height(10.dp))
            }
        }

        // ── Toolbar: Packages · Files, with the search ICON docked at its end ──
        // Tapping the icon morphs it into the search field across the toolbar
        // (the pair fades out underneath); closing restores the toolbar. The
        // query is cleared on close — the launcher's "no query = full list".
        var categoryFilter by rememberSaveable { mutableStateOf<String?>(null) }
        var searchQuery by rememberSaveable { mutableStateOf("") }
        var searchActive by rememberSaveable { mutableStateOf(false) }
        com.fem.linexa.ui.components.haven.HSearchMorphBar(
            active = searchActive,
            onActiveChange = { searchActive = it },
            query = searchQuery,
            onQueryChange = {
                searchQuery = it
                if (it.isNotBlank()) categoryFilter = null
            },
            placeholder = stringResource(R.string.launcher_search_hint, state.apps.size),
            barHeight = HavenDim.btnH
        ) {
            LauncherToolButtons(
                onOpenPackageManager = onOpenPackageManager,
                onOpenFileManager = onOpenFileManager,
                bottomPadding = 0.dp
            )
        }
        // Root shell moved to Recent Sessions' terminal menu: the
        // full-width button competed with the whole catalog and never said
        // that the root is emulated, not Android root.
        Spacer(modifier = Modifier.height(2.dp))

        val rows = remember(state.apps, searchQuery, categoryFilter, pins, showHidden) {
            LauncherGridModel.arrange(
                state.apps,
                searchQuery,
                categoryFilter,
                pins,
                showHidden = showHidden
            )
        }
        val categoryOptions = remember(state.apps, pins, showHidden) {
            LauncherGridModel.categoryOptionsOf(state.apps, pins, showHidden = showHidden)
        }
        val hiddenCount = remember(state.apps, pins) {
            state.apps.count { pins.isHidden(it.app.id) }
        }

        LauncherSearchAndChips(
            apps = state.apps,
            categories = categoryOptions,
            searchQuery = searchQuery,
            // Chips step aside while the search field owns the toolbar.
            searchActive = searchActive,
            onSearchQueryChange = {
                searchQuery = it
                if (it.isNotBlank()) categoryFilter = null
            },
            categoryFilter = categoryFilter,
            onCategorySelect = {
                // Selection is idempotent: the tapped chip always becomes the
                // filter ("All" is represented by null). The old toggle made
                // re-tapping "All" install an empty-string filter, which
                // matched no category and blanked the grid.
                searchQuery = ""
                categoryFilter = it
            },
            hiddenCount = hiddenCount,
            showHidden = showHidden,
            onToggleShowHidden = { showHidden = !showHidden }
        )

        // ── The grid ──
        if (state.apps.isEmpty()) {
            EmptyAppsHint(text = stringResource(R.string.launcher_empty))
        } else {
            ColumnScopeGrid(
                rows = rows,
                launchStates = launchStates,
                jobs = state.jobs.associateBy { it.app.id },
                pending = state.pending,
                running = state.running,
                pins = pins,
                onLaunch = { app ->
                    val row = state.apps.firstOrNull { it.app.id == app.id }
                    val job = state.jobs.firstOrNull { it.app.id == app.id }
                    val appState = row?.let {
                        AppStates.map(
                            installed = it.installed,
                            job = job,
                            runningTerminal = state.running[app.id]?.let(::RunningTerminal),
                            pending = state.pending[app.id]
                        )
                    }
                    if (appState is AppState.Running) {
                        // the audit's Running primary is "Open session",
                        // not "spawn a second session". Focus the live terminal
                        // the registry already knows about.
                        onOpenTerminal(
                            appState.terminalId,
                            TerminalSelectionSource.ExternalOpenRequest
                        )
                    } else if (appState != null && AppStatePolicy.isInstalled(appState)) {
                        if (LauncherSecurity.isAiAgent(app)) {
                            // the security warning must be seen BEFORE
                            // an agent runs. An installed agent tap therefore
                            // opens the detail sheet (warning + isolated-cwd
                            // choice + Open) instead of launching directly.
                            installTarget = app.id
                        } else {
                            // a commandless app must never open an empty
                            // pty. Record the explicit state, then open the
                            // details/actions sheet so the user can choose a real
                            // path (Commands or a terminal) deliberately.
                            launcherViewModel.launch(app)
                            if (!AppStatePolicy.hasLaunchCommand(app)) {
                                installTarget = app.id
                            }
                        }
                    } else {
                        // Not installed, or a job is genuinely running: the
                        // sheet is the honest surface (progress, no second
                        // install).
                        installTarget = app.id
                    }
                },
                onMenuToggle = { appId ->
                    // long-press is one gesture for every tile. The
                    // menu (not the install sheet) opens; its items adapt to
                    // the measured state, and an active job shows progress.
                    menuTargetId = if (menuTargetId == appId) null else appId
                },
                // 2026-12: "View details" is the same peek sheet now — there
                // is no details destination to navigate to.
                onViewDetails = { installTarget = it.id },
                onOpenSheet = { installTarget = it.id },
                menuTargetId = menuTargetId,
                onUninstall = { uninstallTarget = it.id },
                onTogglePinned = { pinsViewModel.togglePinned(it.id) },
                onToggleFavorite = { pinsViewModel.toggleFavorite(it.id) },
                onToggleHidden = { pinsViewModel.toggleHidden(it.id) },
                onAddToHomeScreen = { app ->
                    homeShortcutRequest = launcherViewModel.requestHomeShortcut(app)
                },
                onEditCommand = { app ->
                    editRequest = launcherViewModel.editCommandFor(app)
                },
                gridState = gridState,
                staggerReveal = staggerReveal,
                modifier = Modifier.weight(1f).fillMaxWidth()
            )
        }
    }

    // ── The install sheet (not-installed / unverified apps only) ──
    val installRow = state.apps.firstOrNull { it.app.id == installTarget }
    if (installRow != null) {
        val job = state.jobs.firstOrNull { it.app.id == installRow.app.id }
        AppInstallSheet(
            row = installRow,
            job = job,
            pending = state.pending[installRow.app.id],
            runningTerminalId = state.running[installRow.app.id],
            probing = probing,
            onInstall = { launcherViewModel.install(installRow.app) },
            onOpen = { isolated, keepAlive ->
                launcherViewModel.launch(
                    installRow.app,
                    isolatedWorkingDirectory = isolated,
                    // Only an agent's sheet renders the experimental toggle;
                    // every other app passes null so a stored preference is
                    // never silently overwritten.
                    keepSessionAlive = if (LauncherSecurity.isAiAgent(installRow.app)) {
                        keepAlive
                    } else {
                        null
                    }
                )
                installTarget = null
            },
            onCancelJob = { launcherViewModel.cancelJob(installRow.app) },
            onDismiss = { installTarget = null },
            // The installed version is the one fact the sheet cannot take from
            // the catalog, so it comes from the same verifier the retired
            // details page used.
            probeVersion = { launcherViewModel.measureInstalledVersion(installRow.app) },
            onRefreshStatus = { installTracker.refresh(force = true) },
            environment = appEnvironment,
            onOpenFeatures = onOpenFeatures
        )
    }

    // a launch refused by the workspace terminal cap ──
    val capEntry = launchStates.entries.firstOrNull { it.value is AppLaunchState.CapReached }
    if (capEntry != null) {
        val cap = capEntry.value as AppLaunchState.CapReached
        val appName = state.apps.firstOrNull { it.app.id == capEntry.key }?.app?.name ?: capEntry.key
        com.fem.linexa.ui.components.LinexaMessageDialog(
            title = stringResource(R.string.terminal_limit_title),
            message = if (cap.global) {
                stringResource(R.string.launcher_global_cap_reached_message, appName, cap.limit)
            } else {
                stringResource(R.string.launcher_cap_reached_message, appName, cap.limit)
            },
            onDismiss = { launcherViewModel.clearLaunchState(capEntry.key) }
        )
    }

    // ── The uninstall confirmation dialog (always required) ──
    val uninstallApp = state.apps.firstOrNull { it.app.id == uninstallTarget }?.app
    if (uninstallApp != null) {
        // removing packages under a live session can fail or leave that
        // session broken. The warning is based on a live pty identity, not on
        // the last remembered launch state.
        val hasLiveSession = launcherViewModel.hasLiveSession(uninstallApp.id)
        AppConfirmDialog(
            title = stringResource(R.string.launcher_uninstall_title, uninstallApp.name),
            message = if (hasLiveSession) {
                stringResource(R.string.launcher_uninstall_running_message, uninstallApp.name)
            } else {
                stringResource(R.string.launcher_uninstall_message, uninstallApp.name)
            },
            confirmLabel = stringResource(R.string.launcher_uninstall_action),
            danger = true,
            onConfirm = {
                launcherViewModel.uninstall(uninstallApp)
                uninstallTarget = null
            },
            onDismiss = { uninstallTarget = null }
        )
    }

    // ── The context menu's "Add to home screen" platform request ──
    homeShortcutRequest?.let { request ->
        // The ShortcutManager call is screen-owned (needs a Context); the
        // request object keeps this composable's logic testable.
        val context = androidx.compose.ui.platform.LocalContext.current
        androidx.compose.runtime.LaunchedEffect(request) {
            requestHomeScreenShortcut(context, request)
            homeShortcutRequest = null
        }
    }

    // ── The context menu's "Duplicate as custom command" dialog ──
    editRequest?.let { request ->
        var command by remember(request.appId) { mutableStateOf(request.initialCommand) }
        val editedName = stringResource(R.string.launcher_duplicated_name, request.appName)
        com.fem.linexa.ui.components.haven.HDialog(
            title = stringResource(R.string.launcher_duplicate_command_title, request.appName),
            onDismiss = { editRequest = null },
            actions = {
                HButton(
                    label = stringResource(R.string.common_cancel),
                    onClick = { editRequest = null },
                    variant = HavenButtonVariant.SECONDARY,
                    size = HavenButtonSize.SMALL
                )
                HButton(
                    label = stringResource(R.string.common_save),
                    onClick = {
                        onAddCustomCommand(
                            editedName,
                            command
                        )
                        editRequest = null
                    },
                    variant = HavenButtonVariant.PRIMARY,
                    size = HavenButtonSize.SMALL,
                    enabled = command.isNotBlank()
                )
            },
            content = {
                com.fem.linexa.ui.components.haven.HField(
                    value = command,
                    onValueChange = { command = it },
                    placeholder = stringResource(R.string.launcher_duplicate_command_hint)
                )
            }
        )
    }
}

/**
 * Pure arrangement for the launcher grid (JVM-tested).
 *
 * Rules:
 *  - Search matches name, description and category (case-insensitive).
 *  - A category filter and a search query never combine — a chip tap clears
 *    the query and a keystroke clears the chip, so "what am I looking at" is
 *    always one honest answer.
 *  - Pinned apps lift to the TOP band regardless of category (the same rule
 *    the Commands grid uses); everything else stays in catalog order.
 *  - Rows are chunked 3-across for the grid composable.
 */
object LauncherGridModel {

    fun matches(app: LauncherApp, query: String): Boolean {
        val q = query.trim()
        if (q.isEmpty()) return true
        return app.name.contains(q, ignoreCase = true) ||
            (app.description?.contains(q, ignoreCase = true) == true) ||
            (app.category?.contains(q, ignoreCase = true) == true)
    }

    fun arrange(
        rows: List<AppLauncherViewModel.AppRow>,
        query: String,
        category: String?,
        pins: ShortcutPins,
        showHidden: Boolean = false
    ): List<AppLauncherViewModel.AppRow> {
        val filtered = rows.filter { row ->
            (showHidden || !pins.isHidden(row.app.id)) &&
                (category == null || row.app.category == category) &&
                matches(row.app, query)
        }
        return ShortcutPinsOrdering.orderedBy(filtered, { it.app.id }, pins)
    }

    /**
     * A category chip: the stable catalog id used to translate the label, and
     * the catalog's own name as the fallback for ids this build does not know.
     */
    data class CategoryOption(val id: String, val name: String)

    /**
     * The distinct categories present in [rows], in catalog order. Hidden apps
     * are excluded unless [showHidden], so a category cannot outlive every
     * visible app it contained.
     *
     * the id is the translation key ([LauncherCategoryLabels]); an app
     * built without one (tests, a root-level entry) falls back to its name, so
     * a chip is never dropped merely because a fixture predates the id.
     */
    fun categoryOptionsOf(
        rows: List<AppLauncherViewModel.AppRow>,
        pins: ShortcutPins = ShortcutPins(),
        showHidden: Boolean = true
    ): List<CategoryOption> =
        rows.filter { showHidden || !pins.isHidden(it.app.id) }
            .mapNotNull { row ->
                val name = row.app.category ?: return@mapNotNull null
                CategoryOption(row.app.categoryId ?: name, name)
            }
            .distinctBy { it.id }

    /** The distinct category names (kept for callers that only need the text). */
    fun categoriesOf(
        rows: List<AppLauncherViewModel.AppRow>,
        pins: ShortcutPins = ShortcutPins(),
        showHidden: Boolean = true
    ): List<String> =
        categoryOptionsOf(rows, pins, showHidden).map { it.name }
}

/**
 * The launcher's two workspace-tool entries — Packages and Files, side by side
 * above the search field. They are the entry points the Settings tab used to
 * carry (its Tools card was retired when this pair shipped): equal 48dp
 * buttons, one icon + label each, pushing the SAME destinations the old rows
 * opened, so which section you are in is always named by the destination's own
 * header. Icon accents follow the colors the rest of the app already speaks —
 * amber for package boxes, blue for folder surfaces.
 */
@Composable
private fun LauncherToolButtons(
    onOpenPackageManager: () -> Unit,
    onOpenFileManager: () -> Unit,
    bottomPadding: androidx.compose.ui.unit.Dp = 10.dp
) {
    val h = HavenTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(bottom = bottomPadding),
        horizontalArrangement = Arrangement.spacedBy(HavenDim.cardGap)
    ) {
        HButton(
            label = stringResource(R.string.haven_packages),
            onClick = onOpenPackageManager,
            variant = HavenButtonVariant.SECONDARY,
            icon = {
                Icon(
                    painter = painterResource(R.drawable.ic_haven_box),
                    contentDescription = null,
                    tint = h.amber,
                    modifier = Modifier.size(18.dp)
                )
            },
            modifier = Modifier.weight(1f)
        )
        HButton(
            label = stringResource(R.string.haven_files),
            onClick = onOpenFileManager,
            variant = HavenButtonVariant.SECONDARY,
            icon = {
                Icon(
                    painter = painterResource(R.drawable.ic_haven_folder),
                    contentDescription = null,
                    tint = h.blue,
                    modifier = Modifier.size(18.dp)
                )
            },
            modifier = Modifier.weight(1f)
        )
    }
}

/** The launcher's category chips (the search field lives in the morph bar above). */
@Composable
private fun LauncherSearchAndChips(
    apps: List<AppLauncherViewModel.AppRow>,
    categories: List<LauncherGridModel.CategoryOption>,
    searchQuery: String,
    searchActive: Boolean,
    onSearchQueryChange: (String) -> Unit,
    categoryFilter: String?,
    onCategorySelect: (String?) -> Unit,
    hiddenCount: Int,
    showHidden: Boolean,
    onToggleShowHidden: () -> Unit
) {
    val h = HavenTheme.colors
    val chipMotions = LocalHavenMotions.current
    AnimatedVisibility(
        visible = (categories.isNotEmpty() || hiddenCount > 0) && !searchActive,
        enter = fadeIn(chipMotions.enter) + expandVertically(chipMotions.enterSpec()),
        exit = fadeOut(chipMotions.exit) + shrinkVertically(chipMotions.exitSpec())
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(top = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            HChip(
                label = stringResource(R.string.grid_chip_all),
                selected = searchQuery.isBlank() && categoryFilter == null,
                onClick = {
                    onSearchQueryChange("")
                    onCategorySelect(null)
                }
            )
            categories.forEach { category ->
                HChip(
                    // the chip shows the translated label; the filter
                    // still uses the catalog name, so a saved selection
                    // survives an app update that predates the id mapping.
                    label = launcherCategoryLabel(category.id, category.name),
                    selected = searchQuery.isBlank() && categoryFilter == category.name,
                    onClick = { onCategorySelect(category.name) }
                )
            }
            // hiding is reversible. The control only exists while at
            // least one app is hidden, so it cannot become permanent clutter.
            if (hiddenCount > 0) {
                HChip(
                    label = stringResource(R.string.launcher_show_hidden, hiddenCount),
                    selected = showHidden,
                    onClick = onToggleShowHidden
                )
            }
        }
    }
}

/**
 * The launcher grid. A [LazyVerticalGrid] that fills the remaining height of
 * the Apps tab (the tool pair, search field and chips above it stay put),
 * adapting its column count to the screen width; its state comes from the
 * caller so the scroll position survives leaving and re-entering the tab.
 */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun ColumnScopeGrid(
    rows: List<AppLauncherViewModel.AppRow>,
    launchStates: Map<String, AppLaunchState>,
    jobs: Map<String, AppInstallCoordinator.JobState>,
    pending: Map<String, PendingAppOperation>,
    running: Map<String, String>,
    pins: ShortcutPins,
    onLaunch: (LauncherApp) -> Unit,
    onMenuToggle: (String) -> Unit,
    onViewDetails: (LauncherApp) -> Unit,
    onOpenSheet: (LauncherApp) -> Unit,
    menuTargetId: String?,
    onUninstall: (LauncherApp) -> Unit,
    onTogglePinned: (LauncherApp) -> Unit,
    onToggleFavorite: (LauncherApp) -> Unit,
    onToggleHidden: (LauncherApp) -> Unit,
    onAddToHomeScreen: (LauncherApp) -> Unit,
    onEditCommand: (LauncherApp) -> Unit,
    gridState: LazyGridState,
    staggerReveal: Boolean,
    modifier: Modifier = Modifier
) {
    val gridMotions = LocalHavenMotions.current
    val motionRows = rememberMotionItems(rows) { it.app.id }
    // Column count and badge side come from the width the grid ACTUALLY has
    // (it is already inside the workspace gutter), not from a device bucket:
    // one rule serves 320dp phones, foldables, tablets and desktop windows.
    androidx.compose.foundation.layout.BoxWithConstraints(modifier = modifier) {
        val metrics = LauncherGridSizing.metricsFor(maxWidth.value)
        LazyVerticalGrid(
            state = gridState,
            columns = GridCells.Fixed(metrics.columns),
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(top = 8.dp, bottom = 24.dp),
            horizontalArrangement = Arrangement.spacedBy(LauncherGridSizing.HORIZONTAL_GAP_DP.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            itemsIndexed(motionRows, key = { _, mi -> mi.key }) { index, mi ->
                val row = mi.value
                val firstPageReveal = index.takeIf {
                    staggerReveal && it < HavenMotion.STAGGER_MAX_ITEMS
                }
                LauncherAppTile(
                    row = row,
                    badgeSize = metrics.badgeSizeDp.dp,
                    // Stable keys (app.id) + placement animation: surviving tiles
                    // glide to their new cells. Entering tiles fade/scale/lift in,
                    // leaving tiles fade out before their cell closes (see
                    // HavenCollectionMotion.kt for why this is retained, not
                    // animateItem()). The very first page keeps its own bounded
                    // stagger reveal below, so it is excluded from ENTERING here.
                    modifier = Modifier
                        .animateItemPlacement(animationSpec = gridMotions.enterSpec())
                        .motionItem(
                            phase = if (firstPageReveal != null && mi.phase == ItemPhase.ENTERING) {
                                ItemPhase.PRESENT
                            } else {
                                mi.phase
                            },
                            enterOrdinal = mi.enterOrdinal
                        ),
                    // Only the first bounded page animates
                    revealIndex = firstPageReveal,
                    launchState = launchStates[row.app.id],
                    installed = row.installed,
                    job = jobs[row.app.id],
                    pending = pending[row.app.id],
                    runningTerminalId = running[row.app.id],
                    pinned = pins.isPinned(row.app.id),
                    favorite = pins.isFavorite(row.app.id),
                    hidden = pins.isHidden(row.app.id),
                    menuOpen = menuTargetId == row.app.id,
                    onClick = { onLaunch(row.app) },
                    onLongPress = { onMenuToggle(row.app.id) },
                    onViewDetails = { onViewDetails(row.app) },
                    onOpenSheet = { onOpenSheet(row.app) },
                    onUninstall = { onUninstall(row.app) },
                    onTogglePinned = { onTogglePinned(row.app) },
                    onToggleFavorite = { onToggleFavorite(row.app) },
                    onToggleHidden = { onToggleHidden(row.app) },
                    onAddToHomeScreen = { onAddToHomeScreen(row.app) },
                    onEditCommand = { onEditCommand(row.app) }
                )
            }
        }
    }
}

/**
 * One tile: the organic badge (brand line mark + measured install state),
 * name, and — anchored in the tile — the long-press context menu. The menu is
 * intentionally small and measured-state driven: installed/running apps offer
 * Pin/Unpin and Uninstall, settled non-installed states offer Pin/Unpin only,
 * and an in-flight operation exposes only its progress. Installing, retrying
 * and details remain on the tile tap / install sheet.
 */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
internal fun LauncherAppTile(
    row: AppLauncherViewModel.AppRow,
    modifier: Modifier = Modifier,
    /** The badge side the grid computed for its current width. */
    badgeSize: Dp = 88.dp,
    revealIndex: Int?,
    launchState: AppLaunchState?,
    installed: AppInstallTracker.InstalledState,
    job: AppInstallCoordinator.JobState?,
    pending: PendingAppOperation? = null,
    runningTerminalId: String? = null,
    pinned: Boolean,
    favorite: Boolean,
    hidden: Boolean,
    menuOpen: Boolean,
    onClick: () -> Unit,
    onLongPress: () -> Unit,
    onViewDetails: () -> Unit,
    onOpenSheet: () -> Unit = {},
    onUninstall: () -> Unit,
    onTogglePinned: () -> Unit,
    onToggleFavorite: () -> Unit,
    onToggleHidden: () -> Unit,
    onAddToHomeScreen: () -> Unit,
    onEditCommand: () -> Unit
) {
    val h = HavenTheme.colors
    val motions = LocalHavenMotions.current
    // Capture the reveal decision ONCE. When the parent consumes the stagger
    // flag this tile may recompose with revealIndex = null; the remembered
    // Animatable must keep running, and a tile that first appears later must
    // start settled (no reveal on scroll).
    val animateIn = remember { revealIndex != null }
    val reveal = remember { Animatable(if (animateIn) 0f else 1f) }
    LaunchedEffect(reveal) {
        if (animateIn) {
            reveal.animateTo(
                targetValue = 1f,
                animationSpec = motions.staggerSpec(revealIndex ?: 0)
            )
        }
    }
    val interaction = remember { MutableInteractionSource() }
    val app = row.app
    val appState = AppStates.map(
        installed = installed,
        job = job,
        runningTerminal = runningTerminalId?.let(::RunningTerminal),
        pending = pending
    )
    val status = AppStatePolicy.tileStatus(appState)
    val subtitle = when (status) {
        AppStatePolicy.TileStatus.INSTALLED ->
            stringResource(R.string.launcher_status_installed)
        AppStatePolicy.TileStatus.RUNNING ->
            stringResource(R.string.launcher_status_running)
        AppStatePolicy.TileStatus.NOT_INSTALLED ->
            stringResource(R.string.launcher_status_not_installed)
        AppStatePolicy.TileStatus.UNKNOWN ->
            stringResource(R.string.launcher_status_unknown)
        AppStatePolicy.TileStatus.INSTALLING ->
            stringResource(R.string.launcher_status_installing)
        AppStatePolicy.TileStatus.REMOVING ->
            stringResource(R.string.launcher_status_removing)
        AppStatePolicy.TileStatus.VERIFYING ->
            stringResource(R.string.launcher_status_verifying)
        AppStatePolicy.TileStatus.UPDATING ->
            stringResource(R.string.launcher_status_updating)
        AppStatePolicy.TileStatus.FAILED ->
            stringResource(R.string.launcher_status_failed)
        AppStatePolicy.TileStatus.CANCELLED ->
            stringResource(R.string.launcher_status_cancelled)
        AppStatePolicy.TileStatus.INTERRUPTED ->
            stringResource(R.string.launcher_status_interrupted)
    }
    val isInstalled = AppStatePolicy.isInstalled(appState)
    val jobRunning = AppStatePolicy.showsProgress(appState)
    // the menu matrix is also the TalkBack custom-action matrix. Both
    // surfaces are built from this one list, so a future item cannot appear
    // visually but be unreachable without a keyboard.
    val hasLaunchCommand = AppStatePolicy.hasLaunchCommand(app)
    val menuItems = LauncherMenuPolicy.items(
        state = appState,
        pinned = pinned
    )
    // the same state matrix decides whether the Uninstall row is
    // actionable. Running keeps the row with its reason; a hidden action never
    // reaches the menu at all.
    val actionMatrix = AppStatePolicy.actions(
        state = appState,
        hasLaunchCommand = hasLaunchCommand
    )
    val uninstallDisabledReason = actionMatrix.disabledReason(AppStatePolicy.Action.UNINSTALL)
    val menuActions = menuItems
        .filterNot { item ->
            item == LauncherMenuPolicy.Item.UNINSTALL && uninstallDisabledReason != null
        }
        .map { item ->
        CustomAccessibilityAction(
            label = when (item) {
                LauncherMenuPolicy.Item.LAUNCH -> stringResource(R.string.launcher_menu_launch)
                LauncherMenuPolicy.Item.VIEW_DETAILS -> stringResource(R.string.launcher_menu_view_details)
                LauncherMenuPolicy.Item.INSTALL -> stringResource(R.string.launcher_install_action)
                LauncherMenuPolicy.Item.PIN,
                LauncherMenuPolicy.Item.UNPIN -> if (pinned) {
                    stringResource(R.string.grid_menu_unpin)
                } else {
                    stringResource(R.string.grid_menu_pin)
                }
                LauncherMenuPolicy.Item.FAVORITE,
                LauncherMenuPolicy.Item.UNFAVORITE -> if (favorite) {
                    stringResource(R.string.grid_menu_unfavorite)
                } else {
                    stringResource(R.string.grid_menu_favorite)
                }
                LauncherMenuPolicy.Item.HIDE -> stringResource(R.string.launcher_menu_hide)
                LauncherMenuPolicy.Item.UNHIDE -> stringResource(R.string.launcher_menu_unhide)
                LauncherMenuPolicy.Item.WORKSPACE_SHORTCUT ->
                    stringResource(R.string.launcher_menu_workspace_shortcut)
                LauncherMenuPolicy.Item.DUPLICATE_COMMAND ->
                    stringResource(R.string.launcher_menu_duplicate_command)
                LauncherMenuPolicy.Item.UNINSTALL -> stringResource(R.string.launcher_menu_uninstall)
                LauncherMenuPolicy.Item.VIEW_PROGRESS ->
                    stringResource(R.string.launcher_menu_view_progress)
            },
            action = {
                when (item) {
                    LauncherMenuPolicy.Item.LAUNCH -> onClick()
                    LauncherMenuPolicy.Item.VIEW_DETAILS -> onViewDetails()
                    LauncherMenuPolicy.Item.INSTALL,
                    LauncherMenuPolicy.Item.VIEW_PROGRESS -> onOpenSheet()
                    LauncherMenuPolicy.Item.PIN,
                    LauncherMenuPolicy.Item.UNPIN -> onTogglePinned()
                    LauncherMenuPolicy.Item.FAVORITE,
                    LauncherMenuPolicy.Item.UNFAVORITE -> onToggleFavorite()
                    LauncherMenuPolicy.Item.HIDE,
                    LauncherMenuPolicy.Item.UNHIDE -> onToggleHidden()
                    LauncherMenuPolicy.Item.WORKSPACE_SHORTCUT -> onAddToHomeScreen()
                    LauncherMenuPolicy.Item.DUPLICATE_COMMAND -> onEditCommand()
                    LauncherMenuPolicy.Item.UNINSTALL -> onUninstall()
                }
                true
            }
        )
    }
    // The tile that owns an open context menu gets a quiet raised surface
    // (reference video: the pressed tile is highlighted while its menu is up).
    // every tile opens its own menu on long-press; the matrix decides
    // which items are honest for the measured state.
    val menuShown = menuOpen
    val highlight by androidx.compose.animation.animateColorAsState(
        targetValue = if (menuShown) h.surface2 else androidx.compose.ui.graphics.Color.Transparent,
        animationSpec = motions.selection,
        label = "tile-menu-highlight"
    )
    Column(modifier = modifier) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .then(
                    if (animateIn) {
                        Modifier.graphicsLayer {
                            alpha = reveal.value
                            // Concept `.li` lifts 14dp; the tile keeps no
                            // scale, so the cascade reads as a list settling
                            // rather than a grid popping.
                            translationY = (1f - reveal.value) * 14.dp.toPx()
                        }
                    } else {
                        Modifier
                    }
                )
                .clip(RoundedCornerShape(HavenDim.radius(ShapeRole.CARD, 20.dp)))
                .background(highlight)
                // a 48dp minimum hit target even at the smallest grid.
                .heightIn(min = 48.dp)
                // Keyboard: Enter/Space activate, Menu or Shift+F10 open the
                // management menu. Consume key-up too so the tile's own
                // clickable handler cannot fire a second time.
                .onPreviewKeyEvent { event ->
                    val command = LauncherTileKeys.command(event.key, event.isShiftPressed)
                        ?: return@onPreviewKeyEvent false
                    // Compose's KeyEvent wraps Android's; repeatCount==0
                    // prevents a held Enter/Menu from firing repeatedly.
                    if (event.type == KeyEventType.KeyDown &&
                        event.nativeKeyEvent.repeatCount == 0
                    ) {
                        when (command) {
                            LauncherTileKeyCommand.ACTIVATE -> onClick()
                            LauncherTileKeyCommand.OPEN_MENU -> onLongPress()
                        }
                    }
                    true
                }
                // Mouse/trackpad right-click opens the same menu on press.
                // Initial pass + consume keeps combinedClickable from also
                // treating the secondary button as a primary click.
                .pointerInput(app.id) {
                    awaitPointerEventScope {
                        while (true) {
                            val event = awaitPointerEvent(PointerEventPass.Initial)
                            if (event.type == PointerEventType.Press &&
                                event.buttons.isSecondaryPressed
                            ) {
                                event.changes.forEach { it.consume() }
                                onLongPress()
                            }
                        }
                    }
                }
                // One merged TalkBack node: name + state + every menu action.
                .semantics(mergeDescendants = true) {
                    role = Role.Button
                    stateDescription = subtitle
                    customActions = menuActions
                }
                // combinedClickable also supplies the non-touch focus target
                // and tap/long-press semantics; the preview key handler above
                // runs before its built-in Enter/Space handling.
                .combinedClickable(
                    interactionSource = interaction,
                    indication = LocalIndication.current,
                    onClick = onClick,
                    onLongClick = onLongPress
                )
                .padding(vertical = 10.dp, horizontal = 4.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
        Box {
            LauncherBadge(
                appId = app.id,
                spec = LauncherIconCatalog.resolve(app),
                status = status,
                size = badgeSize,
                interactionSource = interaction,
                forceProgress = launchState is AppLaunchState.Opening
            )
            if (pinned || favorite) {
                // A small surface-backed marker: readable on any plate colour,
                // and RTL-safe because it is anchored to TopEnd rather than
                // nudged with a direction-dependent offset.
                Box(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .offset(y = badgeSize * 0.04f)
                        .size(18.dp)
                        .clip(CircleShape)
                        .background(h.surface),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        painter = painterResource(
                            if (pinned) R.drawable.ic_haven_pin else R.drawable.ic_haven_star
                        ),
                        contentDescription = if (pinned) {
                            stringResource(R.string.grid_badge_pinned)
                        } else {
                            stringResource(R.string.grid_badge_favorite)
                        },
                        tint = h.primary,
                        modifier = Modifier.size(12.dp)
                    )
                }
            }
        }
        Text(
            text = app.name,
            style = HavenType.rowTitle.copy(fontSize = 13.sp),
            color = if (!isInstalled && !jobRunning) {
                h.text2
            } else {
                h.text
            },
            // Grid tiles are deliberately compact: two lines hold even a long
            // Persian app name, and the grid row takes the tallest cell.
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(top = 9.dp)
        )
        }

        // The tile's own context menu — anchored here so it opens at the tile.
        // one gesture, one predictable matrix. The items come from
        // LauncherMenuPolicy, which reads the MEASURED state and never guesses
        // from the app name/icon. An active job exposes only its progress.
        HMenu(
            expanded = menuOpen,
            onDismiss = onLongPress,
            items = menuItems.map { item ->
                when (item) {
                    LauncherMenuPolicy.Item.LAUNCH -> HMenuItem(
                        label = stringResource(R.string.launcher_menu_launch),
                        iconRes = R.drawable.ic_haven_play,
                        onClick = onClick
                    )
                    LauncherMenuPolicy.Item.VIEW_DETAILS -> HMenuItem(
                        label = stringResource(R.string.launcher_menu_view_details),
                        iconRes = R.drawable.ic_haven_info,
                        onClick = onViewDetails
                    )
                    LauncherMenuPolicy.Item.INSTALL -> HMenuItem(
                        label = stringResource(R.string.launcher_install_action),
                        iconRes = R.drawable.ic_haven_download,
                        onClick = onOpenSheet
                    )
                    LauncherMenuPolicy.Item.PIN,
                    LauncherMenuPolicy.Item.UNPIN -> HMenuItem(
                        label = if (pinned) stringResource(R.string.grid_menu_unpin)
                        else stringResource(R.string.grid_menu_pin),
                        iconRes = R.drawable.ic_haven_pin,
                        onClick = onTogglePinned
                    )
                    LauncherMenuPolicy.Item.FAVORITE,
                    LauncherMenuPolicy.Item.UNFAVORITE -> HMenuItem(
                        label = if (favorite) stringResource(R.string.grid_menu_unfavorite)
                        else stringResource(R.string.grid_menu_favorite),
                        iconRes = R.drawable.ic_haven_star,
                        onClick = onToggleFavorite
                    )
                    LauncherMenuPolicy.Item.HIDE -> HMenuItem(
                        label = stringResource(R.string.launcher_menu_hide),
                        iconRes = R.drawable.ic_haven_eye,
                        onClick = onToggleHidden
                    )
                    LauncherMenuPolicy.Item.UNHIDE -> HMenuItem(
                        label = stringResource(R.string.launcher_menu_unhide),
                        iconRes = R.drawable.ic_haven_eye,
                        onClick = onToggleHidden
                    )
                    LauncherMenuPolicy.Item.WORKSPACE_SHORTCUT -> HMenuItem(
                        label = stringResource(R.string.launcher_menu_workspace_shortcut),
                        iconRes = R.drawable.ic_haven_home,
                        onClick = onAddToHomeScreen
                    )
                    LauncherMenuPolicy.Item.DUPLICATE_COMMAND -> HMenuItem(
                        label = stringResource(R.string.launcher_menu_duplicate_command),
                        iconRes = R.drawable.ic_haven_edit,
                        onClick = onEditCommand
                    )
                    LauncherMenuPolicy.Item.UNINSTALL -> HMenuItem(
                        label = stringResource(R.string.launcher_menu_uninstall),
                        iconRes = R.drawable.ic_haven_trash,
                        danger = true,
                        enabled = uninstallDisabledReason == null,
                        description = uninstallDisabledReason?.let { disabledReasonText(it) },
                        onClick = onUninstall
                    )
                    LauncherMenuPolicy.Item.VIEW_PROGRESS -> HMenuItem(
                        label = stringResource(R.string.launcher_menu_view_progress),
                        iconRes = R.drawable.ic_haven_clock,
                        onClick = onOpenSheet
                    )
                }
            },
            alignEnd = true
        )
    }
}

/** The compact per-job install indicator row (top of the app). */
@Composable
private fun AppInstallIndicatorList(
    jobs: List<AppInstallCoordinator.JobState>,
    onDismiss: (AppInstallCoordinator.JobState) -> Unit = {}
) {
    val h = HavenTheme.colors
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        jobs.forEach { job ->
            HCard(tight = true) {
                Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        val title = if (job.isActive) {
                            when (job.phase) {
                                AppInstallCoordinator.JobState.Phase.QUEUED ->
                                    stringResource(R.string.launcher_phase_queued, job.app.name)
                                AppInstallCoordinator.JobState.Phase.INSTALLING ->
                                    stringResource(R.string.launcher_phase_installing, job.app.name)
                                AppInstallCoordinator.JobState.Phase.UPDATING ->
                                    stringResource(R.string.launcher_phase_updating, job.app.name)
                                AppInstallCoordinator.JobState.Phase.VERIFYING ->
                                    stringResource(R.string.launcher_phase_verifying, job.app.name)
                                AppInstallCoordinator.JobState.Phase.REMOVING ->
                                    stringResource(R.string.launcher_phase_removing, job.app.name)
                            }
                        } else {
                            when (job.result) {
                                AppInstallCoordinator.JobState.Result.INSTALLED ->
                                    stringResource(R.string.launcher_phase_installed, job.app.name)
                                AppInstallCoordinator.JobState.Result.UPDATED ->
                                    stringResource(R.string.launcher_phase_updated, job.app.name)
                                AppInstallCoordinator.JobState.Result.REMOVED ->
                                    stringResource(R.string.launcher_phase_removed, job.app.name)
                                AppInstallCoordinator.JobState.Result.CANCELLED ->
                                    stringResource(R.string.launcher_phase_cancelled, job.app.name)
                                else ->
                                    stringResource(R.string.launcher_phase_failed, job.app.name)
                            }
                        }
                        Text(
                            text = title,
                            style = HavenType.body,
                            color = h.text,
                            maxLines = 2,
                            modifier = Modifier.weight(1f)
                        )
                        if (job.isActive) {
                            HSpinner(small = true)
                        } else {
                            val resultIcon = when (job.result) {
                                AppInstallCoordinator.JobState.Result.INSTALLED,
                                AppInstallCoordinator.JobState.Result.UPDATED,
                                AppInstallCoordinator.JobState.Result.REMOVED ->
                                    R.drawable.ic_haven_checkc
                                else -> R.drawable.ic_haven_warning
                            }
                            Icon(
                                painter = painterResource(resultIcon),
                                contentDescription = null,
                                tint = when (job.result) {
                                    AppInstallCoordinator.JobState.Result.FAILED -> h.red
                                    AppInstallCoordinator.JobState.Result.CANCELLED -> h.muted
                                    else -> h.primary
                                },
                                modifier = Modifier.size(18.dp)
                            )
                            HIconGhost(
                                iconRes = R.drawable.ic_haven_close,
                                contentDescription = stringResource(R.string.launcher_dismiss_indicator),
                                onClick = { onDismiss(job) },
                                small = true
                            )
                        }
                    }
                    val detail = if (job.isActive) {
                        job.output.lineSequence().lastOrNull { it.isNotBlank() }
                    } else {
                        job.message?.takeIf { it.isNotBlank() }
                            ?: job.output.lineSequence().lastOrNull { it.isNotBlank() }
                    }
                    if (detail != null) {
                        Text(
                            text = detail,
                            style = HavenType.mono12,
                            color = if (job.result == AppInstallCoordinator.JobState.Result.FAILED) h.red else h.muted,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(top = 4.dp)
                        )
                    }
                    // ONLY a live job gets the animated bar. A terminal job's
                    // output must never keep a progress animation running —
                    // that was the "indicator never stops" defect.
                    if (job.isActive) {
                        HProgress(fraction = null, modifier = Modifier.padding(top = 8.dp))
                    }
                }
            }
        }
    }
}

/** The launcher's empty state. */
@Composable
private fun EmptyAppsHint(text: String) {
    HCard(tight = true) {
        Text(
            text = text,
            style = HavenType.desc,
            color = HavenTheme.colors.muted,
            modifier = Modifier.padding(horizontal = 20.dp, vertical = 18.dp)
        )
    }
}

/**
 * Publishes the app's home-screen shortcut through Android's
 * [android.content.pm.ShortcutManager].
 *
 * The shortcut deep-links into the workspace (the app's existing
 * `linexa://workspace/{id}` link — the same one the runtime notification
 * uses), so a home-screen tap opens the workspace the app belongs to. The
 * label carries the app name; an icon-less request is honest (the system
 * renders the app's icon). Failures (OEM limits, API gates) log quietly — the
 * action is a convenience, never a workflow the user depends on.
 */
private fun requestHomeScreenShortcut(
    context: android.content.Context,
    request: AppLauncherViewModel.HomeShortcutRequest
) {
    val wsId = currentWorkspaceIdForShortcuts ?: return
    try {
        val manager = context.getSystemService(android.content.pm.ShortcutManager::class.java)
        if (manager == null || !manager.isRequestPinShortcutSupported) {
            com.fem.linexa.core.logging.Logger.w(
                "AppLauncher",
                "Home-screen shortcuts not supported on this launcher"
            )
            return
        }
        val deepLink = android.net.Uri.parse("linexa://workspace/$wsId")
        val intent = android.content.Intent(
            android.content.Intent.ACTION_VIEW,
            deepLink
        ).setPackage(context.packageName)
        val shortcut = android.content.pm.ShortcutInfo.Builder(
            context,
            "launcher-${request.appId.substringAfter(':')}"
        )
            .setShortLabel(request.appName.take(10))
            .setLongLabel(request.appName)
            .setIntent(intent)
            .build()
        manager.requestPinShortcut(shortcut, null)
    } catch (e: Exception) {
        com.fem.linexa.core.logging.Logger.w(
            "AppLauncher",
            "Home-screen shortcut request failed: ${e.message}"
        )
    }
}

/** The workspace id the home-screen shortcut deep-links into (set by the screen on attach). */
internal var currentWorkspaceIdForShortcuts: String? = null

/** One launcher confirmation dialog (install / uninstall). */
@Composable
private fun AppConfirmDialog(
    title: String,
    message: String,
    confirmLabel: String,
    danger: Boolean,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit
) {
    com.fem.linexa.ui.components.haven.HDialog(
        title = title,
        body = message,
        onDismiss = onDismiss,
        actions = {
            HButton(
                label = stringResource(R.string.common_cancel),
                onClick = onDismiss,
                variant = HavenButtonVariant.SECONDARY,
                size = HavenButtonSize.SMALL
            )
            HButton(
                label = confirmLabel,
                onClick = onConfirm,
                variant = if (danger) HavenButtonVariant.DANGER else HavenButtonVariant.PRIMARY,
                size = HavenButtonSize.SMALL
            )
        }
    )
}

/**
 * The details/install sheet. It is the ONLY surface a not-installed (or
 * not-yet-verified) app opens, and — since — the surface an AI agent
 * opens even when installed, so its warning is always seen before a run. It
 * shows the app, its measured status, an explicit Install/Open button, live
 * job progress, and the catalog's own metadata.
 */
@Composable
internal fun AppInstallSheet(
    row: AppLauncherViewModel.AppRow,
    job: AppInstallCoordinator.JobState?,
    pending: PendingAppOperation? = null,
    runningTerminalId: String? = null,
    probing: Boolean,
    onInstall: () -> Unit,
    onOpen: (isolatedWorkingDirectory: Boolean, keepSessionAlive: Boolean) -> Unit,
    onCancelJob: () -> Unit,
    onDismiss: () -> Unit,
    // 2026-12: the sheet is the app's only details surface. Its version row is
    // the one fact that needs a measurement, so the caller passes the probe
    // in; the default answers "not measured" (the honest Unknown state) for
    // previews and tests that never touch a runtime.
    probeVersion: suspend () -> String? = { null },
    // an unmeasured app must be probed, never guessed as installable.
    // The sheet starts this probe itself when it opens on Unknown.
    onRefreshStatus: () -> Unit = {},
    environment: AppEnvironment = AppEnvironment(),
    onOpenFeatures: () -> Unit = {}
) {
    val h = HavenTheme.colors
    val motions = LocalHavenMotions.current
    val app = row.app
    // the warning and isolated-cwd choice are driven by the catalog
    // tag, and the toggle defaults ON for agents (the safer cwd) and OFF for
    // every other app, whose sheet does not render the control at all.
    val agent = LauncherSecurity.isAiAgent(app)
    var isolatedWorkingDirectory by rememberSaveable(app.id) {
        mutableStateOf(agent)
    }
    // the stored choice is the initial value (the ViewModel derives it
    // from the profile). It stays OFF by default: the experimental tmux
    // wrapper cannot survive the Android app process being killed, so it is
    // opt-in, never silently applied to every agent.
    var keepSessionAlive by rememberSaveable(app.id, row.keepSessionAlive) {
        mutableStateOf(row.keepSessionAlive)
    }
    val appState = AppStates.map(
        installed = row.installed,
        job = job,
        runningTerminal = runningTerminalId?.let(::RunningTerminal),
        pending = pending
    )
    val action = AppStatePolicy.sheetAction(
        state = appState,
        hasLaunchCommand = AppStatePolicy.hasLaunchCommand(app)
    )
    // Unknown means "not measured", not "not installed". Probe once
    // when this sheet opens on such a row; the explicit Refresh control in the
    // Checking branch remains available if that probe did not answer.
    var probeRequested by rememberSaveable(app.id) { mutableStateOf(false) }
    LaunchedEffect(app.id, probing) {
        if (appState is AppState.Unknown && !probing && !probeRequested) {
            probeRequested = true
            onRefreshStatus()
        }
    }
    // the peek sheet can reveal the same bounded, redacted recent output
    // the details page shows. Collapsed by default so the short sheet stays
    // short; the sheet's own scroll carries the expanded card.
    var showLog by rememberSaveable(app.id) { mutableStateOf(false) }
    val running = AppStatePolicy.showsProgress(appState)
    val installed = AppStatePolicy.isInstalled(appState)
    // installed but no executable entry point. The sheet must explain
    // that nothing ran and must not offer an "Open" that would open an empty
    // shell (or nothing at all).
    val canLaunch = AppStatePolicy.hasLaunchCommand(app)
    val failed = appState is AppState.Failed
    // The sheet is install-only: only an Installing state (an INSTALL job
    // before its first output) is cancellable; removal states never are.
    val canCancelInstall = AppStatePolicy.canCancel(appState)
    val statusText = when (appState) {
        AppState.Installed -> stringResource(R.string.launcher_status_installed)
        is AppState.Running -> stringResource(R.string.launcher_status_running)
        is AppState.Installing -> when (appState.phase) {
            AppState.Phase.QUEUED -> stringResource(R.string.launcher_phase_queued, app.name)
            else -> stringResource(R.string.launcher_phase_installing, app.name)
        }
        AppState.Verifying -> stringResource(R.string.launcher_phase_verifying, app.name)
        AppState.Uninstalling -> stringResource(R.string.launcher_phase_removing, app.name)
        is AppState.Updating -> stringResource(R.string.launcher_phase_updating, app.name)
        is AppState.Failed -> stringResource(R.string.launcher_status_failed)
        is AppState.Cancelled -> stringResource(R.string.launcher_status_cancelled)
        AppState.Interrupted -> stringResource(R.string.launcher_status_interrupted)
        AppState.Unknown -> if (probing) {
            stringResource(R.string.launcher_sheet_checking)
        } else {
            stringResource(R.string.launcher_status_unknown)
        }
        AppState.NotInstalled -> stringResource(R.string.launcher_status_not_installed)
    }
    HSheet(onDismiss = onDismiss, skipPartiallyExpanded = false) {
        Column(modifier = Modifier.padding(horizontal = 24.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                LauncherBadge(
                    appId = app.id,
                    spec = LauncherIconCatalog.resolve(app),
                    status = AppStatePolicy.tileStatus(appState),
                    size = 60.dp
                )
                Spacer(modifier = Modifier.width(16.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = app.name,
                        style = HavenType.rowTitle.copy(fontSize = 20.sp),
                        color = h.text,
                        maxLines = 2
                    )
                    Text(
                        text = statusText,
                        style = HavenType.small,
                        color = when {
                            installed -> h.primary
                            failed -> h.red
                            else -> h.muted
                        },
                        modifier = Modifier.padding(top = 2.dp)
                    )
                }
            }
            app.description?.takeIf { it.isNotBlank() }?.let {
                Text(
                    text = it,
                    style = HavenType.desc,
                    color = h.text2,
                    modifier = Modifier.padding(top = 14.dp)
                )
            }
            // 2026-12: the installed version, rendered only for a measured
            // INSTALLED app. The catalog declares no version, so a missing
            // measurement gets the explicit Unknown line instead of a guess,
            // and a not-installed app gets no row at all.
            if (installed) {
                AppVersionLine(
                    appId = app.id,
                    reportedVersion = job?.versionAfter?.toString(),
                    probeVersion = probeVersion,
                    modifier = Modifier.padding(top = 10.dp)
                )
            }
            // catalog metadata is rendered as data, never inferred.
            // Facts appear only when the catalog declared them; an unmeasured
            // capability stays silent (no warning, no fake "available").
            val meta = app.meta
            if (meta != null) {
                val facts = buildList {
                    meta.kind?.let { add(it.name) }
                    meta.publisher?.let(::add)
                    meta.sizeEstimateMb?.let { add(formatMegabytes(it)) }
                    meta.license?.let(::add)
                }
                if (facts.isNotEmpty()) {
                    Text(
                        text = facts.joinToString(" · "),
                        style = HavenType.small,
                        color = h.muted,
                        modifier = Modifier.padding(top = 8.dp)
                    )
                }
                if (meta.requires.isNotEmpty()) {
                    Text(
                        text = stringResource(
                            R.string.launcher_meta_requires,
                            meta.requires.joinToString(", ") { displayToken(it.yaml) }
                        ),
                        style = HavenType.small,
                        color = h.muted,
                        modifier = Modifier.padding(top = 4.dp)
                    )
                }
                for (issue in LauncherCompatibility.evaluate(meta, environment).issues) {
                    val message = when (issue) {
                        is AppCompatibilityIssue.UnsupportedArch -> stringResource(
                            R.string.launcher_compat_arch,
                            issue.required.joinToString(", "),
                            issue.actual
                        )
                        is AppCompatibilityIssue.UnsupportedLibc -> stringResource(
                            R.string.launcher_compat_libc,
                            issue.required.joinToString(", ") { it.yaml },
                            issue.actual.yaml
                        )
                        is AppCompatibilityIssue.UnavailableCapability -> stringResource(
                            R.string.launcher_compat_capability,
                            displayToken(issue.capability.key)
                        )
                    }
                    Text(
                        text = message,
                        style = HavenType.desc,
                        color = if (issue is AppCompatibilityIssue.UnavailableCapability) {
                            h.amber
                        } else {
                            h.red
                        },
                        modifier = Modifier.padding(top = 8.dp)
                    )
                }
            }

            // for every app the catalog says needs shared storage, show
            // the RESOLVED toggle instead of repeating the requirement as if it
            // were satisfied. Agent apps get the full warning below, which
            // already carries this line.
            if (!agent && LauncherSecurity.requiresSharedStorage(app)) {
                SharedStorageStatusLine(environment.sharedStorageEnabled)
            }

            if (agent) {
                AgentSecuritySection(
                    app = app,
                    environment = environment,
                    isolatedWorkingDirectory = isolatedWorkingDirectory,
                    onIsolatedWorkingDirectoryChange = { isolatedWorkingDirectory = it },
                    keepSessionAlive = keepSessionAlive,
                    onKeepSessionAliveChange = { keepSessionAlive = it },
                    onOpenFeatures = {
                        onDismiss()
                        onOpenFeatures()
                    },
                    canLaunch = canLaunch
                )
            }

            // Live progress: the coordinator's phase + the manager's own last
            // line. The bar exists ONLY while the job is active.
            AnimatedVisibility(
                visible = running,
                enter = fadeIn(motions.enter) + expandVertically(motions.enterSpec()),
                exit = fadeOut(motions.exit) + shrinkVertically(motions.exitSpec())
            ) {
                Column(modifier = Modifier.padding(top = 16.dp)) {
                    val phaseLabel = when (appState) {
                        is AppState.Installing -> if (appState.phase == AppState.Phase.QUEUED) {
                            stringResource(R.string.launcher_phase_queued, app.name)
                        } else {
                            stringResource(R.string.launcher_phase_installing, app.name)
                        }
                        AppState.Verifying ->
                            stringResource(R.string.launcher_phase_verifying, app.name)
                        AppState.Uninstalling ->
                            stringResource(R.string.launcher_phase_removing, app.name)
                        is AppState.Updating ->
                            stringResource(R.string.launcher_phase_updating, app.name)
                        else -> stringResource(R.string.launcher_phase_installing, app.name)
                    }
                    Text(text = phaseLabel, style = HavenType.body, color = h.text)
                    val tail = job?.output?.lineSequence()?.lastOrNull { it.isNotBlank() }
                    if (tail != null) {
                        Text(
                            text = tail,
                            style = HavenType.mono12,
                            color = h.muted,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(top = 4.dp)
                        )
                    }
                    // The coordinator reports phases and output, not a byte
                    // fraction — so this bar is honestly indeterminate.
                    HProgress(fraction = null, modifier = Modifier.padding(top = 10.dp))
                }
            }
            if (appState is AppState.Failed && !running) {
                Text(
                    text = appState.message?.takeIf { it.isNotBlank() }
                        ?: stringResource(R.string.launcher_sheet_failed),
                    style = HavenType.desc,
                    color = h.red,
                    modifier = Modifier.padding(top = 14.dp)
                )
            }
            if (appState is AppState.Cancelled && !running) {
                Text(
                    text = appState.message?.takeIf { it.isNotBlank() }
                        ?: stringResource(R.string.launcher_sheet_cancelled),
                    style = HavenType.desc,
                    color = h.muted,
                    modifier = Modifier.padding(top = 14.dp)
                )
            }

            // "View log" from the peek sheet, for an active job as well
            // as a finished one. The card carries the manager's message and the
            // selectable/copyable recent output; the sheet's body scrolls.
            if (job != null) {
                HButton(
                    label = stringResource(
                        if (showLog) R.string.app_detail_hide_log
                        else R.string.app_detail_view_log
                    ),
                    onClick = { showLog = !showLog },
                    variant = HavenButtonVariant.GHOST,
                    block = true,
                    size = HavenButtonSize.SMALL,
                    modifier = Modifier.padding(top = 14.dp)
                )
                if (showLog) {
                    AppLogsCard(
                        job = job,
                        modifier = Modifier.padding(top = 8.dp)
                    )
                }
            }

            if (installed && !canLaunch) {
                Text(
                    text = stringResource(R.string.launcher_no_launch_message, app.name),
                    style = HavenType.desc,
                    color = h.text2,
                    modifier = Modifier.padding(top = 14.dp)
                )
            }

            Spacer(modifier = Modifier.height(20.dp))
            when (action) {
                AppStatePolicy.SheetAction.OPEN -> {
                    // Only an app with a real command gets the Open CTA.
                    if (canLaunch) {
                        HButton(
                            label = stringResource(R.string.launcher_sheet_open_button, app.name),
                            onClick = {
                                onOpen(
                                    agent && isolatedWorkingDirectory,
                                    agent && keepSessionAlive
                                )
                            },
                            variant = HavenButtonVariant.PRIMARY,
                            block = true
                        )
                    }
                }
                AppStatePolicy.SheetAction.INSTALL,
                AppStatePolicy.SheetAction.RETRY -> {
                    HButton(
                        label = if (action == AppStatePolicy.SheetAction.RETRY) {
                            stringResource(R.string.common_retry)
                        } else {
                            stringResource(R.string.launcher_sheet_install_button, app.name)
                        },
                        onClick = onInstall,
                        variant = HavenButtonVariant.PRIMARY,
                        block = true,
                        icon = {
                            Icon(
                                painter = painterResource(R.drawable.ic_haven_download),
                                contentDescription = null,
                                tint = h.onPrimary,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    )
                    Text(
                        text = stringResource(R.string.launcher_sheet_hint),
                        style = HavenType.small,
                        color = h.muted,
                        modifier = Modifier.padding(top = 10.dp)
                    )
                }
                // an unmeasured app has no Install CTA. Show the honest
                // checking state and an explicit re-probe instead of a
                // disabled button that can never become enabled on its own.
                AppStatePolicy.SheetAction.CHECKING -> {
                    HProgress(fraction = null)
                    Text(
                        text = stringResource(R.string.launcher_sheet_checking),
                        style = HavenType.small,
                        color = h.muted,
                        modifier = Modifier.padding(top = 10.dp)
                    )
                    HButton(
                        label = stringResource(R.string.app_detail_refresh_status),
                        onClick = onRefreshStatus,
                        variant = HavenButtonVariant.SECONDARY,
                        block = true,
                        modifier = Modifier.padding(top = 10.dp)
                    )
                }
                // A commandless installed app has no executable entry point.
                // The sheet already says so with launcher_no_launch_message;
                // no Open CTA may pretend otherwise.
                AppStatePolicy.SheetAction.DETAILS -> Unit
                AppStatePolicy.SheetAction.PROGRESS -> {
                    // No Install CTA while a job is genuinely running. The hint
                    // must not promise a cancel the coordinator will refuse.
                    Text(
                        text = if (canCancelInstall) {
                            stringResource(R.string.launcher_sheet_cancel_hint)
                        } else {
                            stringResource(R.string.launcher_sheet_continues)
                        },
                        style = HavenType.small,
                        color = h.muted
                    )
                }
            }
            HButton(
                label = stringResource(
                    if (canCancelInstall) R.string.launcher_sheet_cancel_install
                    else R.string.common_close
                ),
                onClick = if (canCancelInstall) onCancelJob else onDismiss,
                variant = HavenButtonVariant.GHOST,
                block = true,
                modifier = Modifier.padding(top = 6.dp)
            )
        }
    }
}

/**
 * 2026-12 — one measured version line for the peek sheet.
 *
 * The value is either the coordinator's post-install/update measurement
 * ([reportedVersion]) or the app's own `--version` through [probeVersion].
 * A catalog version is never substituted: while the probe runs the line reads
 * "Measuring…", and a probe that cannot answer reads "Unknown" — the same two
 * honest states the retired details page used. The row is only composed while
 * the app is measured installed.
 */
@Composable
private fun AppVersionLine(
    appId: String,
    reportedVersion: String?,
    probeVersion: suspend () -> String?,
    modifier: Modifier = Modifier
) {
    val h = HavenTheme.colors
    var version by remember(appId) {
        mutableStateOf<SheetVersion>(SheetVersion.Measuring)
    }
    LaunchedEffect(appId, reportedVersion) {
        version = reportedVersion
            ?.let(SheetVersion::Measured)
            ?: (probeVersion()?.let(SheetVersion::Measured) ?: SheetVersion.Unknown)
    }
    Row(
        modifier = modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = stringResource(R.string.app_detail_metadata_version),
            style = HavenType.small,
            color = h.muted
        )
        Spacer(modifier = Modifier.width(10.dp))
        Text(
            text = when (val current = version) {
                SheetVersion.Measuring ->
                    stringResource(R.string.app_detail_metadata_version_measuring)
                SheetVersion.Unknown ->
                    stringResource(R.string.app_detail_metadata_version_unknown)
                is SheetVersion.Measured -> current.value
            },
            style = if (version is SheetVersion.Measured) HavenType.mono12 else HavenType.small,
            color = if (version is SheetVersion.Measured) h.text else h.muted,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
        )
    }
}

/** The version line's states; Hidden does not exist because the row is gated. */
private sealed interface SheetVersion {
    data object Measuring : SheetVersion
    data object Unknown : SheetVersion
    data class Measured(val value: String) : SheetVersion
}

/**
 * the AI-agent warning card.
 *
 * Every claim is read from [environment] (the workspace's resolved feature
 * toggles), never assumed: an unmeasured bridge reads "Unknown". The isolated
 * cwd is presented as a suggestion with its exact path, and the text says the
 * agent still runs with the workspace's permissions — it is a separate folder,
 * not a sandbox. The "Turn off shared storage" action leaves this sheet and
 * opens the Features tab, where the actual toggle lives.
 */
@Composable
private fun AgentSecuritySection(
    app: LauncherApp,
    environment: AppEnvironment,
    isolatedWorkingDirectory: Boolean,
    onIsolatedWorkingDirectoryChange: (Boolean) -> Unit,
    keepSessionAlive: Boolean,
    onKeepSessionAliveChange: (Boolean) -> Unit,
    onOpenFeatures: () -> Unit,
    canLaunch: Boolean
) {
    val h = HavenTheme.colors
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 16.dp)
            .clip(RoundedCornerShape(HavenDim.radius(ShapeRole.CARD, 20.dp)))
            .background(h.amber.copy(alpha = 0.10f))
            .padding(14.dp)
    ) {
        Text(
            text = stringResource(R.string.launcher_agent_warning_title),
            style = HavenType.rowTitle,
            color = h.amber
        )
        Text(
            text = stringResource(R.string.launcher_agent_warning_body, app.name),
            style = HavenType.desc,
            color = h.text2,
            modifier = Modifier.padding(top = 6.dp)
        )
        Spacer(modifier = Modifier.height(8.dp))
        LauncherSecurity.bridgeStatuses(environment).forEach { status ->
            Text(
                text = stringResource(
                    R.string.launcher_agent_bridge_line,
                    stringResource(bridgeLabelRes(status.bridge)),
                    stringResource(bridgeStateRes(status.enabled))
                ),
                style = HavenType.small,
                color = h.text2,
                modifier = Modifier.padding(top = 2.dp)
            )
        }
        if (environment.sharedStorageEnabled == true) {
            Text(
                text = stringResource(R.string.launcher_agent_storage_on_warning),
                style = HavenType.small,
                color = h.amber,
                modifier = Modifier.padding(top = 8.dp)
            )
            HButton(
                label = stringResource(R.string.launcher_agent_disable_storage),
                onClick = onOpenFeatures,
                variant = HavenButtonVariant.SECONDARY,
                size = HavenButtonSize.SMALL,
                modifier = Modifier.padding(top = 8.dp)
            )
        }
        if (canLaunch) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 12.dp)
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.launcher_agent_isolated_cwd),
                        style = HavenType.body,
                        color = h.text
                    )
                    Text(
                        text = stringResource(
                            R.string.launcher_agent_isolated_cwd_hint,
                            LauncherSecurity.isolatedWorkingDirectory(app)
                        ),
                        style = HavenType.small,
                        color = h.muted,
                        modifier = Modifier.padding(top = 2.dp)
                    )
                }
                Spacer(modifier = Modifier.width(12.dp))
                HToggle(
                    checked = isolatedWorkingDirectory,
                    onCheckedChange = onIsolatedWorkingDirectoryChange
                )
            }
            // experimental, OFF by default. The hint states the
            // measured limit — tmux keeps the guest session while the
            // workspace runtime is alive; Android killing the app process
            // still ends it. No durable-reattach claim is made.
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 12.dp)
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.launcher_agent_keep_alive),
                        style = HavenType.body,
                        color = h.text
                    )
                    Text(
                        text = stringResource(R.string.launcher_agent_keep_alive_hint),
                        style = HavenType.small,
                        color = h.muted,
                        modifier = Modifier.padding(top = 2.dp)
                    )
                }
                Spacer(modifier = Modifier.width(12.dp))
                HToggle(
                    checked = keepSessionAlive,
                    onCheckedChange = onKeepSessionAliveChange
                )
            }
        }
        Text(
            text = stringResource(R.string.launcher_agent_permission_hint),
            style = HavenType.small,
            color = h.muted,
            modifier = Modifier.padding(top = 10.dp)
        )
    }
}

/** the resolved `/mnt/shared` state for an app that requires storage. */
@Composable
private fun SharedStorageStatusLine(enabled: Boolean?) {
    val h = HavenTheme.colors
    Text(
        text = stringResource(
            R.string.launcher_storage_status,
            stringResource(bridgeStateRes(enabled))
        ),
        style = HavenType.small,
        color = if (enabled == false) h.amber else h.muted,
        modifier = Modifier.padding(top = 6.dp)
    )
}

/**
 * the one localized reason for a disabled action. Kept next to the
 * menu that first renders it; the details page calls the same helper so the
 * wording can never drift between surfaces.
 */
@Composable
internal fun disabledReasonText(reason: AppStatePolicy.DisabledReason): String = when (reason) {
    AppStatePolicy.DisabledReason.SESSION_RUNNING ->
        stringResource(R.string.app_detail_uninstall_running_reason)
}

private fun bridgeLabelRes(bridge: LauncherSecurity.Bridge): Int = when (bridge) {
    LauncherSecurity.Bridge.SHARED_STORAGE -> R.string.launcher_agent_bridge_shared_storage
    LauncherSecurity.Bridge.CLIPBOARD -> R.string.launcher_agent_bridge_clipboard
    LauncherSecurity.Bridge.NOTIFICATIONS -> R.string.launcher_agent_bridge_notifications
}

private fun bridgeStateRes(enabled: Boolean?): Int = when (enabled) {
    true -> R.string.launcher_agent_state_on
    false -> R.string.launcher_agent_state_off
    null -> R.string.launcher_agent_state_unknown
}

/** `network` → `Network`; catalog tokens are ASCII by schema. */
private fun displayToken(token: String): String =
    token.replaceFirstChar { it.uppercaseChar() }
