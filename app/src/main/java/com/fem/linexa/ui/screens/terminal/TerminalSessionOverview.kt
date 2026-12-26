package com.fem.linexa.ui.screens.terminal

import androidx.activity.compose.BackHandler
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items as gridItems
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PageSize
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.fem.linexa.R
import com.fem.linexa.domain.runtime.TerminalState
import com.fem.linexa.domain.settings.RecentSessionsLayout
import com.fem.linexa.domain.terminal.IdleTerminalCandidate
import com.fem.linexa.domain.terminal.IdleTerminalPicker
import com.fem.linexa.domain.terminal.TerminalOverviewMetrics
import com.fem.linexa.domain.terminal.TerminalWindow
import com.fem.linexa.ui.components.haven.HMenu
import com.fem.linexa.ui.components.haven.HMenuItem
import com.fem.linexa.ui.components.haven.HSpinner
import com.fem.linexa.ui.components.haven.HavenWindowControl
import com.fem.linexa.ui.components.haven.LocalHavenMotions
import com.fem.linexa.ui.components.haven.WindowControlType
import com.fem.linexa.ui.components.haven.motionItem
import com.fem.linexa.ui.components.haven.rememberMotionItems
import com.fem.linexa.ui.i18n.EmbeddedLinuxSurface
import com.fem.linexa.ui.theme.haven.HavenDim
import com.fem.linexa.ui.theme.haven.HavenTheme
import com.fem.linexa.ui.theme.haven.HavenType
import com.fem.linexa.ui.theme.haven.ShapeRole
import kotlin.math.abs
import kotlinx.coroutines.launch

/**
 * Recent Sessions — the terminal desktop's task switcher, laid out after the
 * Xiaomi Recents pattern in `linexa-recent-sessions.html`.
 *
 * Two genuinely different arrangements, both selected in
 * `Settings → Terminal → Recent Sessions Layout`:
 *
 *  - [RecentSessionsLayout.VERTICAL] — a two-column (phone) grid of tall
 *    terminal previews with the identity bar *outside* the preview, a × on
 *    each card, and a dashed New Session tile. More rows scroll.
 *  - [RecentSessionsLayout.HORIZONTAL] — a centered carousel: the focused card
 *    is full size, neighbours are scaled and dimmed, and a vertical swipe on a
 *    card closes that session (the × is hidden, as in the concept).
 *
 * Both variants share one card body, stable terminal-id keys and the trailing
 * New Session action. Card width (and therefore preview height, from the shared
 * ratio) comes from the available WIDTH, never from the IME-reduced height:
 * the overview is deliberately not IME-padded and dismisses the keyboard on
 * entry, so opening the keyboard cannot resize a card.
 *
 * The overview does not create, restart or duplicate a pty. Previews are the
 * caller's bounded, off-main-thread snapshots; selecting or closing a card
 * only calls the caller's existing desktop actions.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun TerminalSessionOverview(
    windows: List<TerminalWindow>,
    activeTerminalId: String?,
    isCreating: Boolean,
    slotsUsed: Int,
    slotsMax: Int,
    gridState: LazyGridState,
    pagerState: PagerState,
    layout: RecentSessionsLayout,
    onSelectWindow: (String) -> Unit,
    onCreateTerminal: () -> Unit,
    onCloseWindow: (String) -> Unit,
    onCloseIdleWindows: (List<String>) -> Unit,
    onDismiss: () -> Unit,
    onCreateRootShell: () -> Unit,
    onCreateNormalUserShell: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    val h = HavenTheme.colors
    BackHandler(onBack = onDismiss)
    // Part 17.5: at the cap every "new" affordance is disabled (not hidden) and
    // the New Session tile explains why.
    val atCapacity = slotsUsed >= slotsMax
    // The overflow stays closed by default; the root emulation is a menu
    // action, not a second full-width CTA on the launcher.
    var menuOpen by remember { mutableStateOf(false) }
    // The concept's footer action is about shells sitting at their prompt. The
    // shared picker (not a local guess) owns that definition, so the count and
    // the action can never disagree with the close policy.
    val idleTerminalIds = windows
        .filter { it.isIdleShell() }
        .map { it.terminalId }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(h.bg)
            .drawBehind {
                // The concept's top wash: a wide green glow behind the header
                // that fades into the page background before the first card.
                drawRect(
                    brush = Brush.radialGradient(
                        colorStops = arrayOf(
                            0f to h.primary.copy(alpha = 0.26f).compositeOver(h.bg),
                            0.72f to h.bg,
                            1f to h.bg
                        ),
                        center = Offset(size.width / 2f, -size.height * 0.05f),
                        radius = size.width * 1.2f
                    )
                )
            }
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            OverviewHeader(
                menuOpen = menuOpen,
                onMenuOpenChange = { menuOpen = it },
                onCreateRootShell = onCreateRootShell,
                onCreateNormalUserShell = onCreateNormalUserShell
            )

            BoxWithConstraints(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
            ) {
                when (layout) {
                    RecentSessionsLayout.VERTICAL -> VerticalSessions(
                        windows = windows,
                        activeTerminalId = activeTerminalId,
                        isCreating = isCreating,
                        atCapacity = atCapacity,
                        gridState = gridState,
                        columns = TerminalOverviewMetrics.columnsForWidth(maxWidth.value),
                        onSelectWindow = onSelectWindow,
                        onCreateTerminal = onCreateTerminal,
                        onCloseWindow = onCloseWindow
                    )

                    RecentSessionsLayout.HORIZONTAL -> HorizontalSessions(
                        windows = windows,
                        activeTerminalId = activeTerminalId,
                        isCreating = isCreating,
                        atCapacity = atCapacity,
                        pagerState = pagerState,
                        onSelectWindow = onSelectWindow,
                        onCreateTerminal = onCreateTerminal,
                        onCloseWindow = onCloseWindow
                    )
                }
            }

            OverviewFooter(
                layout = layout,
                slotsUsed = slotsUsed,
                slotsMax = slotsMax,
                idleCount = idleTerminalIds.size,
                pageCount = windows.size + 1,
                currentPage = pagerState.currentPage,
                onCloseIdle = { onCloseIdleWindows(idleTerminalIds) }
            )
        }
    }
}

/**
 * The concept header is exactly the screen title and one round terminal-menu
 * button. Back remains a system gesture (the overlay installs [BackHandler]);
 * creating a session lives on the New Session tile so the header stays calm.
 */
@Composable
private fun OverviewHeader(
    menuOpen: Boolean,
    onMenuOpenChange: (Boolean) -> Unit,
    onCreateRootShell: () -> Unit,
    onCreateNormalUserShell: () -> Unit
) {
    val h = HavenTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 20.dp, end = 20.dp, top = 18.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Text(
            text = stringResource(R.string.terminals_overview_title),
            style = HavenType.h2.copy(fontSize = 20.sp, fontWeight = FontWeight.Bold),
            color = h.text,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
        )
        Box {
            CircleIconButton(
                iconRes = R.drawable.ic_haven_terminal,
                contentDescription = stringResource(R.string.terminal_overview_more),
                onClick = { onMenuOpenChange(true) }
            )
            HMenu(
                expanded = menuOpen,
                onDismiss = { onMenuOpenChange(false) },
                items = listOf(
                    HMenuItem(
                        label = stringResource(R.string.haven_root_shell),
                        iconRes = R.drawable.ic_haven_terminal,
                        description = stringResource(R.string.terminal_root_shell_desc),
                        onClick = onCreateRootShell
                    ),
                    HMenuItem(
                        label = stringResource(R.string.haven_normal_user_shell),
                        iconRes = R.drawable.ic_haven_terminal,
                        description = stringResource(R.string.terminal_normal_user_shell_desc),
                        onClick = onCreateNormalUserShell
                    )
                )
            )
        }
    }
}

/**
 * The concept's 44dp round chrome button: a calm surface disc with a hairline
 * ring, never a filled accent (the accent belongs to the session ring).
 */
@Composable
private fun CircleIconButton(
    iconRes: Int,
    contentDescription: String,
    onClick: () -> Unit
) {
    val h = HavenTheme.colors
    Box(
        modifier = Modifier
            .size(44.dp)
            .clip(CircleShape)
            .background(h.surface)
            .border(1.dp, h.border, CircleShape)
            .clickable(role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Icon(
            painter = painterResource(iconRes),
            contentDescription = contentDescription,
            tint = h.text,
            modifier = Modifier.size(20.dp)
        )
    }
}

/**
 * Vertically — the two-column (phone) grid. Column count comes from width;
 * every card is the shared portrait preview ratio. The New Session tile is the
 * last grid item, so it participates in the same scroll and uses the same size.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun VerticalSessions(
    windows: List<TerminalWindow>,
    activeTerminalId: String?,
    isCreating: Boolean,
    atCapacity: Boolean,
    gridState: LazyGridState,
    columns: Int,
    onSelectWindow: (String) -> Unit,
    onCreateTerminal: () -> Unit,
    onCloseWindow: (String) -> Unit
) {
    val motions = LocalHavenMotions.current
    // Stable terminal-id keys: creating/closing slides a card in or out,
    // surviving cards glide to their new cell. Identity is never tied to the
    // preview text.
    val motionWindows = rememberMotionItems(windows) { it.terminalId }

    // Position the current session once per panel session, but keep a
    // previously chosen overview scroll position on later re-entries.
    LaunchedEffect(Unit) {
        val atTop = gridState.firstVisibleItemIndex == 0 &&
            gridState.firstVisibleItemScrollOffset == 0
        val activeIndex = windows.indexOfFirst { it.terminalId == activeTerminalId }
        if (atTop && activeIndex > 0) gridState.scrollToItem(activeIndex)
    }

    LazyVerticalGrid(
        columns = GridCells.Fixed(columns),
        state = gridState,
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(
            start = TerminalOverviewMetrics.SCREEN_PADDING_DP.dp,
            end = TerminalOverviewMetrics.SCREEN_PADDING_DP.dp,
            top = 8.dp,
            bottom = 12.dp
        ),
        horizontalArrangement = Arrangement.spacedBy(
            TerminalOverviewMetrics.COLUMN_GAP_DP.dp
        ),
        verticalArrangement = Arrangement.spacedBy(
            TerminalOverviewMetrics.GRID_ROW_GAP_DP.dp
        )
    ) {
        gridItems(motionWindows, key = { it.key }) { mi ->
            val window = mi.value
            TerminalWindowCard(
                window = window,
                selected = window.terminalId == activeTerminalId,
                horizontal = false,
                onClick = { onSelectWindow(window.terminalId) },
                onClose = { onCloseWindow(window.terminalId) },
                modifier = Modifier
                    .animateItemPlacement(animationSpec = motions.enterSpec())
                    .motionItem(mi.phase, mi.enterOrdinal)
                    .fillMaxWidth()
            )
        }
        item(key = NEW_SESSION_KEY) {
            NewSessionCard(
                isCreating = isCreating,
                atCapacity = atCapacity,
                horizontal = false,
                emptyHint = windows.isEmpty(),
                onClick = onCreateTerminal,
                modifier = Modifier
                    .animateItemPlacement(animationSpec = motions.enterSpec())
                    .fillMaxWidth()
            )
        }
    }
}

/**
 * Horizontally — the centered, snapping carousel. A fixed 232dp page keeps the
 * neighbouring cards visible at both edges; scale and opacity fall off with
 * the page distance, exactly like the concept. A vertical drag on a preview
 * closes that session, with a spring-back when the drag does not pass the
 * threshold.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun HorizontalSessions(
    windows: List<TerminalWindow>,
    activeTerminalId: String?,
    isCreating: Boolean,
    atCapacity: Boolean,
    pagerState: PagerState,
    onSelectWindow: (String) -> Unit,
    onCreateTerminal: () -> Unit,
    onCloseWindow: (String) -> Unit
) {
    val scope = rememberCoroutineScope()
    val cardWidth = TerminalOverviewMetrics.HORIZONTAL_CARD_WIDTH_DP.dp

    LaunchedEffect(Unit) {
        if (pagerState.currentPage == 0) {
            val activeIndex = windows.indexOfFirst { it.terminalId == activeTerminalId }
            if (activeIndex > 0) pagerState.scrollToPage(activeIndex)
        }
    }

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        // Center the fixed page: the concept leaves exactly the neighbours'
        // shoulders visible on both sides, rather than a full-width card.
        val sidePadding = ((maxWidth - cardWidth) / 2).coerceAtLeast(0.dp)
        HorizontalPager(
            state = pagerState,
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(horizontal = sidePadding),
            pageSize = PageSize.Fixed(cardWidth),
            pageSpacing = TerminalOverviewMetrics.HORIZONTAL_CARD_GAP_DP.dp,
            beyondBoundsPageCount = 1,
            key = { page ->
                windows.getOrNull(page)?.terminalId ?: NEW_SESSION_KEY
            }
        ) { page ->
            val window = windows.getOrNull(page)
            // The page offset is fractional while a drag is in flight, so the
            // scale follows the finger rather than jumping at the snap point.
            val distance = abs(
                (pagerState.currentPage - page) + pagerState.currentPageOffsetFraction
            )
            val t = (distance / 1f).coerceIn(0f, 1f)
            val centered = distance < 0.001f
            val open = {
                if (window != null) onSelectWindow(window.terminalId) else onCreateTerminal()
            }
            val centerOrOpen: () -> Unit = {
                if (centered) {
                    open()
                } else {
                    scope.launch { pagerState.animateScrollToPage(page) }
                }
            }

            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer {
                        val scale = 1f - t * 0.12f
                        scaleX = scale
                        scaleY = scale
                        alpha = 1f - t * 0.5f
                    },
                contentAlignment = Alignment.Center
            ) {
                if (window != null) {
                    TerminalWindowCard(
                        window = window,
                        selected = window.terminalId == activeTerminalId,
                        horizontal = true,
                        onClick = centerOrOpen,
                        onClose = { onCloseWindow(window.terminalId) }
                    )
                } else {
                    NewSessionCard(
                        isCreating = isCreating,
                        atCapacity = atCapacity,
                        horizontal = true,
                        emptyHint = windows.isEmpty(),
                        onClick = centerOrOpen
                    )
                }
            }
        }
    }
}

/**
 * Footer: the capacity counter, the round "close idle" action and the gesture
 * hint, with the carousel dots above them in horizontal mode. Everything is
 * centered, as in the concept; the capacity is never a fake "5" — it is the
 * runtime's live used/max pair.
 */
@Composable
private fun OverviewFooter(
    layout: RecentSessionsLayout,
    slotsUsed: Int,
    slotsMax: Int,
    idleCount: Int,
    pageCount: Int,
    currentPage: Int,
    onCloseIdle: () -> Unit
) {
    val h = HavenTheme.colors
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 20.dp, end = 20.dp, top = 6.dp, bottom = 22.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        if (layout == RecentSessionsLayout.HORIZONTAL) {
            CarouselDots(pageCount = pageCount, currentPage = currentPage)
        }
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Text(
                text = stringResource(
                    R.string.terminal_overview_capacity,
                    slotsUsed,
                    slotsMax
                ),
                style = HavenType.mono12.copy(fontSize = 13.sp),
                color = h.text2,
                maxLines = 1
            )
            HavenWindowControl(
                type = WindowControlType.Close,
                contentDescription = stringResource(R.string.terminal_overview_close_idle),
                onClick = onCloseIdle,
                enabled = idleCount > 0,
                neutral = true,
                circular = true
            )
            Text(
                text = stringResource(
                    if (layout == RecentSessionsLayout.HORIZONTAL) {
                        R.string.terminal_overview_swipe_hint
                    } else {
                        R.string.terminal_overview_tap_hint
                    }
                ),
                style = HavenType.small.copy(fontSize = 13.sp),
                color = h.text2,
                maxLines = 1
            )
        }
    }
}

/** The concept's pill dots: a 6dp dot grows to 18dp when it is the center page. */
@Composable
private fun CarouselDots(
    pageCount: Int,
    currentPage: Int
) {
    val h = HavenTheme.colors
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        repeat(pageCount.coerceAtMost(12)) { index ->
            val selected = index == currentPage
            val width by animateDpAsState(
                targetValue = if (selected) 18.dp else 6.dp,
                animationSpec = tween(220),
                label = "session-dot-$index"
            )
            Box(
                modifier = Modifier
                    .width(width)
                    .height(6.dp)
                    .clip(CircleShape)
                    .background(if (selected) h.primary else h.surface3)
            )
        }
    }
}

/**
 * One miniature terminal window: the identity bar sits *outside* the preview
 * (as in the concept), the preview carries the overlay state footer, and the
 * × exists only in the vertical grid. The selected session gets a 2.5dp
 * primary ring and an ACTIVE tag; geometry never changes when selection moves.
 *
 * In horizontal mode a vertical drag on the preview moves the whole card and
 * closes it past the conversation threshold; a shorter drag springs back.
 * The close action is also exposed as a custom accessibility action because
 * the visible × is intentionally hidden in that mode.
 */
@Composable
private fun TerminalWindowCard(
    window: TerminalWindow,
    selected: Boolean,
    horizontal: Boolean,
    onClick: () -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier
) {
    val h = HavenTheme.colors
    val motions = LocalHavenMotions.current
    val shape = RoundedCornerShape(HavenDim.radius(ShapeRole.CARD, 24.dp))
    val outline by animateColorAsState(
        targetValue = if (selected) h.primary else Color.Transparent,
        animationSpec = motions.emphasisSpec(),
        label = "session-card-outline"
    )
    val statusLabel = sessionStatusLabel(window)
    val statusColor = sessionStatusColor(window)
    val activeDescription = stringResource(R.string.terminal_overview_active)
    val closeLabel = stringResource(R.string.terminal_window_close)
    val idle = window.isIdleShell()

    val density = LocalDensity.current
    val scope = rememberCoroutineScope()
    var swipeOffset by remember(window.terminalId) { mutableFloatStateOf(0f) }
    val closeThreshold = with(density) { 90.dp.toPx() }

    Column(modifier = modifier) {
        SessionIdentityBar(
            window = window,
            idle = idle,
            selected = selected
        )

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(
                    if (horizontal) {
                        TerminalOverviewMetrics.HORIZONTAL_PREVIEW_ASPECT_RATIO
                    } else {
                        TerminalOverviewMetrics.PREVIEW_ASPECT_RATIO
                    }
                )
                .clip(shape)
                .background(h.term)
                .border(width = 2.5.dp, color = outline, shape = shape)
                .clickable(
                    onClickLabel = stringResource(R.string.terminal_overview_open),
                    onClick = onClick
                )
                .semantics {
                    this.selected = selected
                    stateDescription = if (selected) activeDescription else statusLabel
                    if (horizontal) {
                        customActions = listOf(
                            CustomAccessibilityAction(closeLabel) {
                                onClose()
                                true
                            }
                        )
                    }
                }
                .then(
                    if (horizontal) {
                        Modifier.pointerInput(window.terminalId) {
                            detectVerticalDragGestures(
                                onDragStart = { swipeOffset = 0f },
                                onVerticalDrag = { change, dy ->
                                    change.consume()
                                    swipeOffset = (swipeOffset + dy).coerceAtMost(0f)
                                },
                                onDragEnd = {
                                    if (swipeOffset <= -closeThreshold) {
                                        val start = swipeOffset
                                        val travel = size.height * 1.2f
                                        scope.launch {
                                            animate(
                                                initialValue = start,
                                                targetValue = -travel,
                                                animationSpec = tween(190)
                                            ) { value, _ -> swipeOffset = value }
                                            onClose()
                                            // If the close needs confirmation the
                                            // card is still here: bring it back.
                                            animate(
                                                initialValue = swipeOffset,
                                                targetValue = 0f,
                                                animationSpec = spring(
                                                    dampingRatio = 0.76f,
                                                    stiffness = 380f
                                                )
                                            ) { value, _ -> swipeOffset = value }
                                        }
                                    } else {
                                        val start = swipeOffset
                                        scope.launch {
                                            animate(
                                                initialValue = start,
                                                targetValue = 0f,
                                                animationSpec = spring(
                                                    dampingRatio = 0.76f,
                                                    stiffness = 380f
                                                )
                                            ) { value, _ -> swipeOffset = value }
                                        }
                                    }
                                },
                                onDragCancel = {
                                    val start = swipeOffset
                                    scope.launch {
                                        animate(
                                            initialValue = start,
                                            targetValue = 0f,
                                            animationSpec = spring(
                                                dampingRatio = 0.76f,
                                                stiffness = 380f
                                            )
                                        ) { value, _ -> swipeOffset = value }
                                    }
                                }
                            )
                        }
                    } else {
                        Modifier
                    }
                )
                .graphicsLayer {
                    translationY = swipeOffset
                    alpha = (1f + swipeOffset / (size.height * 1.4f))
                        .coerceIn(0f, 1f)
                }
        ) {
            if (window.preview.isBlank()) {
                PromptPreview(window = window, statusLabel = statusLabel)
            } else {
                // LTR island: this is a captured terminal screen — shell
                // output, not localized prose. The card chrome (session name,
                // close control, status footer) mirrors with the app.
                EmbeddedLinuxSurface(modifier = Modifier.fillMaxSize()) {
                    Text(
                        text = window.preview,
                        style = TextStyle(
                            fontFamily = HavenType.mono,
                            fontSize = if (horizontal) 11.5.sp else 10.5.sp,
                            lineHeight = if (horizontal) 18.sp else 16.5.sp
                        ),
                        color = h.termText,
                        maxLines = if (horizontal) 20 else 17,
                        overflow = TextOverflow.Clip,
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(horizontal = 12.dp, vertical = 14.dp)
                    )
                }
            }

            // The bottom gradient keeps the state readable over arbitrary
            // terminal output, exactly like the concept's .ov layer.
            Box(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .background(
                        Brush.verticalGradient(
                            listOf(Color.Transparent, Color.Black.copy(alpha = 0.70f))
                        )
                    )
                    .padding(start = 12.dp, end = 12.dp, top = 26.dp, bottom = 12.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = statusLabel,
                        style = HavenType.mono12.copy(fontSize = 10.5.sp),
                        color = statusColor,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                    // The concept's "up 12m" needs a real session start time;
                    // the window model has none, so the stable desktop label
                    // (T1, T2 …) is shown instead of inventing a duration.
                    Text(
                        text = window.displayLabel,
                        style = HavenType.mono12.copy(fontSize = 10.5.sp),
                        color = h.termText.copy(alpha = 0.45f),
                        maxLines = 1,
                        modifier = Modifier.padding(start = 8.dp)
                    )
                }
            }

            if (!horizontal) {
                // Vertical mode's only close affordance. It is the shared
                // window-control family (compact), so the glyph, target size
                // and semantics can never drift from the desktop chrome.
                HavenWindowControl(
                    type = WindowControlType.Close,
                    contentDescription = closeLabel,
                    onClick = onClose,
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(2.dp),
                    compact = true,
                    onDarkSurface = true,
                    neutral = true,
                    circular = true
                )
            }
        }
    }
}

/** The identity bar outside the preview: icon tile, title, optional ACTIVE tag. */
@Composable
private fun SessionIdentityBar(
    window: TerminalWindow,
    idle: Boolean,
    selected: Boolean
) {
    val h = HavenTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(30.dp)
            .padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(7.dp)
    ) {
        Box(
            modifier = Modifier
                .size(24.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(if (idle) h.surface3 else h.tint),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                painter = painterResource(
                    window.iconRes ?: R.drawable.ic_haven_terminal
                ),
                contentDescription = null,
                tint = if (idle) h.muted else h.primary,
                modifier = Modifier.size(14.dp)
            )
        }
        Text(
            text = window.title,
            style = HavenType.small.copy(
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold
            ),
            color = h.text,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
        )
        if (selected) {
            Text(
                text = stringResource(R.string.terminal_overview_active_short),
                style = HavenType.mono12.copy(
                    fontSize = 10.5.sp,
                    fontWeight = FontWeight.SemiBold
                ),
                color = h.primary,
                maxLines = 1
            )
        }
    }
}

/**
 * The trailing New Session action. It uses the same identity bar + preview
 * geometry as a session, so the dashed tile aligns with the grid. At the cap it
 * is disabled and states the reason; while creating it shows the in-flight
 * spinner (the ViewModel's guard is the authoritative duplicate protection).
 */
@Composable
private fun NewSessionCard(
    isCreating: Boolean,
    atCapacity: Boolean,
    horizontal: Boolean,
    emptyHint: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val h = HavenTheme.colors
    val label = stringResource(R.string.terminal_overview_new_session)
    val shape = RoundedCornerShape(HavenDim.radius(ShapeRole.CARD, 24.dp))
    val enabled = !isCreating && !atCapacity
    val reason = when {
        atCapacity -> stringResource(R.string.terminal_overview_capacity_reason)
        emptyHint -> stringResource(R.string.terminal_overview_empty_body)
        else -> null
    }

    Column(
        modifier = modifier
            .graphicsLayer { alpha = if (atCapacity && !isCreating) 0.6f else 1f }
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(30.dp)
                .padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(7.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(24.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(h.tint),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_haven_add),
                    contentDescription = null,
                    tint = h.primary,
                    modifier = Modifier.size(14.dp)
                )
            }
            Text(
                text = label,
                style = HavenType.small.copy(
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold
                ),
                color = h.text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(
                    if (horizontal) {
                        TerminalOverviewMetrics.HORIZONTAL_PREVIEW_ASPECT_RATIO
                    } else {
                        TerminalOverviewMetrics.PREVIEW_ASPECT_RATIO
                    }
                )
                .clip(shape)
                .drawBehind {
                    drawRoundRect(
                        color = h.muted.copy(alpha = 0.60f),
                        cornerRadius = CornerRadius(24.dp.toPx()),
                        style = Stroke(
                            width = 1.8.dp.toPx(),
                            pathEffect = PathEffect.dashPathEffect(
                                floatArrayOf(8.dp.toPx(), 6.dp.toPx())
                            )
                        )
                    )
                }
                .clickable(
                    enabled = enabled,
                    role = Role.Button,
                    onClickLabel = label,
                    onClick = onClick
                )
                .semantics {
                    contentDescription = label
                    if (reason != null) stateDescription = reason
                },
            contentAlignment = Alignment.Center
        ) {
            Column(
                modifier = Modifier.padding(horizontal = 12.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center
            ) {
                if (isCreating) {
                    HSpinner(small = true, color = h.primary)
                } else {
                    Icon(
                        painter = painterResource(R.drawable.ic_haven_add),
                        contentDescription = null,
                        tint = h.text2,
                        modifier = Modifier.size(28.dp)
                    )
                }
                Text(
                    text = label,
                    style = HavenType.small.copy(
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold
                    ),
                    color = h.text2,
                    textAlign = TextAlign.Center,
                    maxLines = 2,
                    modifier = Modifier.padding(top = 8.dp)
                )
                if (reason != null) {
                    Text(
                        text = reason,
                        style = HavenType.desc.copy(fontSize = 11.5.sp),
                        color = h.muted,
                        textAlign = TextAlign.Center,
                        maxLines = 3,
                        modifier = Modifier.padding(top = 4.dp)
                    )
                }
            }
        }
    }
}

/**
 * The honest no-snapshot state: a prompt, not a spinner. It is stable across
 * every poll until the first real output arrives.
 */
@Composable
private fun PromptPreview(window: TerminalWindow, statusLabel: String) {
    val h = HavenTheme.colors
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 12.dp, vertical = 14.dp)
    ) {
        Text(
            text = stringResource(R.string.terminal_overview_prompt),
            style = TextStyle(
                fontFamily = HavenType.mono,
                fontSize = 10.5.sp,
                lineHeight = 16.5.sp
            ),
            color = h.termPrompt,
            maxLines = 1
        )
        Spacer(modifier = Modifier.height(5.dp))
        Text(
            text = if (window.hasLiveProcess) {
                stringResource(R.string.terminal_overview_waiting)
            } else {
                statusLabel
            },
            style = TextStyle(
                fontFamily = HavenType.mono,
                fontSize = 8.5.sp,
                lineHeight = 11.sp
            ),
            color = h.termDim
        )
    }
}

/** The footer state: Idle only for a live shell at its prompt, never a guess. */
@Composable
private fun sessionStatusLabel(window: TerminalWindow): String = when (window.processState) {
    is TerminalState.Running -> when {
        window.isIdleShell() -> stringResource(R.string.terminal_overview_idle)
        !window.foregroundProcess.isNullOrBlank() -> stringResource(
            R.string.terminal_overview_running_process,
            window.foregroundProcess
        )
        else -> stringResource(R.string.terminal_state_running)
    }
    is TerminalState.Starting -> stringResource(R.string.terminal_state_starting)
    is TerminalState.Stopping -> stringResource(R.string.terminal_state_stopping)
    is TerminalState.Stopped -> stringResource(R.string.terminal_state_stopped)
    is TerminalState.Error -> stringResource(R.string.terminal_state_error)
}

@Composable
private fun sessionStatusColor(window: TerminalWindow): Color {
    val h = HavenTheme.colors
    return when {
        window.processState is TerminalState.Error -> h.red
        window.processState is TerminalState.Starting ||
            window.processState is TerminalState.Stopping -> h.amber
        window.processState is TerminalState.Running && !window.isIdleShell() ->
            h.termText.copy(alpha = 0.72f)
        else -> h.termText.copy(alpha = 0.50f)
    }
}

/**
 * 's shared idle definition, applied to the window list the overview
 * already has. The action re-probes in the ViewModel before closing, so this
 * is a presentation classification, not a close decision.
 */
private fun TerminalWindow.isIdleShell(): Boolean = IdleTerminalPicker.isIdle(
    IdleTerminalCandidate(
        terminalId = terminalId,
        title = title,
        processState = processState,
        foregroundProcess = foregroundProcess
    )
)

/** Stable pager/grid key for the trailing action (terminal ids are never this). */
private const val NEW_SESSION_KEY = "__linexa_new_session__"
