package com.fem.linexa.ui.components.haven

import com.fem.linexa.ui.theme.haven.ShapeRole
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.fem.linexa.R
import com.fem.linexa.ui.theme.haven.HavenDim
import com.fem.linexa.ui.theme.haven.HavenStyle
import com.fem.linexa.ui.theme.haven.NavKind
import com.fem.linexa.ui.theme.haven.HavenType
import com.fem.linexa.ui.theme.haven.HavenTheme
import androidx.compose.foundation.selection.selectable
import androidx.compose.ui.semantics.Role

/**
 * HAVEN chrome — page headers, screen scaffold, bottom navigation.
 *
 * The concept has no Material app bar: headers are content. Two shapes:
 *
 *  - [HPageHeader] — eyebrow + h1 (+ optional count) + trailing hbtn actions
 *    (Workspaces / Activity / Settings);
 *  - [HTopBar] — back circle + centered title block + trailing actions
 *    (pushed screens: Files, Packages, viewer, About…).
 *
 * [HavenScreen] paints the bg + status-bar inset + optional toast host.
 * [HBottomNav] is the 3-destination bar: a `bg` strip with a sliding 68x34
 * capsule behind the selected destination, 22dp icon + 12sp semibold label,
 * and primary/muted selection tints. Concept `#nav` has no divider and no
 * elevation — the bar is separated by its own 8dp/14dp rhythm alone.
 */

/** The Workspaces/Activity/Settings header. */
@Composable
fun HPageHeader(
    eyebrow: String?,
    title: String,
    modifier: Modifier = Modifier,
    count: String? = null,
    trailing: (@Composable androidx.compose.foundation.layout.RowScope.() -> Unit)? = null,
    subtitle: String? = null
) {
    val h = HavenTheme.colors
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(start = HavenDim.hdrH, end = HavenDim.hdrH, top = HavenDim.hdrV, bottom = 10.dp),
        verticalAlignment = Alignment.Top
    ) {
        Column(modifier = Modifier.weight(1f, fill = true)) {
            if (eyebrow != null) {
                Text(
                    text = eyebrow,
                    style = HavenType.eyebrow,
                    color = h.muted,
                    modifier = Modifier.padding(bottom = 9.dp)
                )
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                // Page titles carry the screen's identity: let a longer Persian
                // translation wrap and grow the header instead of cutting it
                // off with an ellipsis. The weight keeps a trailing count
                // visible even when the title spans the available width.
                val prefix = havenHeadingPrefix
                if (prefix.isEmpty()) {
                    Text(
                        text = title,
                        style = HavenType.h1,
                        color = h.text,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                } else {
                    // Prompt Native `# ` — decoration only: its own text node,
                    // cleared from semantics, so the title (and TalkBack)
                    // never sees it.
                    Row(modifier = Modifier.weight(1f, fill = false)) {
                        Text(
                            text = prefix,
                            style = HavenType.h1,
                            color = h.primary,
                            modifier = Modifier.clearAndSetSemantics { }
                        )
                        Text(
                            text = title,
                            style = HavenType.h1,
                            color = h.text,
                            modifier = Modifier.weight(1f, fill = false)
                        )
                    }
                }
                if (count != null) {
                    Text(
                        text = count,
                        style = HavenType.body.copy(
                            fontFamily = HavenType.mono,
                            fontWeight = FontWeight.SemiBold,
                            fontSize = androidx.compose.ui.unit.TextUnit(15f, androidx.compose.ui.unit.TextUnitType.Sp)
                        ),
                        color = h.muted
                    )
                }
            }
            if (subtitle != null) {
                Text(
                    text = subtitle,
                    style = HavenType.desc,
                    color = h.text2,
                    modifier = Modifier.padding(top = 4.dp)
                )
            }
        }
        if (trailing != null) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(HavenDim.headerActionGap)
            ) {
                trailing()
            }
        }
    }
}

/** Pushed-screen top bar: back circle + title + subtitle + actions. */
@Composable
fun HTopBar(
    title: String,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    subtitleMono: Boolean = false,
    onBack: (() -> Unit)? = null,
    backContentDescription: String? = null,
    trailing: (@Composable androidx.compose.foundation.layout.RowScope.() -> Unit)? = null
) {
    val h = HavenTheme.colors
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(start = HavenDim.hdrH, end = HavenDim.hdrH, top = HavenDim.hdrV, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        if (onBack != null) {
            HIconCircle(
                iconRes = com.fem.linexa.R.drawable.ic_custom_arrow_back,
                contentDescription = backContentDescription,
                onClick = onBack
            )
        }
        Column(
            modifier = Modifier
                .weight(1f, fill = true)
                .padding(horizontal = 4.dp)
        ) {
            Text(
                text = title,
                style = HavenType.h3.copy(fontSize = androidx.compose.ui.unit.TextUnit(20f, androidx.compose.ui.unit.TextUnitType.Sp)),
                color = h.text
            )
            if (subtitle != null) {
                Text(
                    text = subtitle,
                    style = if (subtitleMono) HavenType.descMono else HavenType.small.copy(
                        fontSize = androidx.compose.ui.unit.TextUnit(12.5f, androidx.compose.ui.unit.TextUnitType.Sp)
                    ),
                    color = if (subtitleMono) h.muted else h.text2,
                    modifier = Modifier.padding(top = 2.dp),
                    // Mono subtitles are paths/IDs: one line with an ellipsis is
                    // correct for technical content. Prose wraps in full.
                    maxLines = if (subtitleMono) 1 else Int.MAX_VALUE,
                    overflow = if (subtitleMono) TextOverflow.Ellipsis else TextOverflow.Clip
                )
            }
        }
        if (trailing != null) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                trailing()
            }
        }
    }
}

/**
 * Pushed sub-screen header: back circle, weighted title block, flex-zero
 * trailing actions. No divider — Haven separates by tone, not rules.
 */
@Composable
fun HSubHeader(
    title: String,
    subtitle: String? = null,
    subtitleMono: Boolean = false,
    onBack: () -> Unit,
    backContentDescription: String?,
    trailing: (@Composable androidx.compose.foundation.layout.RowScope.() -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    val h = HavenTheme.colors
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(start = HavenDim.screenH, end = HavenDim.screenH, top = 8.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        HIconCircle(
            iconRes = com.fem.linexa.R.drawable.ic_haven_arrow_back,
            contentDescription = backContentDescription,
            onClick = onBack
        )
        Column(
            modifier = Modifier
                .weight(1f, fill = true)
                .padding(horizontal = 4.dp)
        ) {
            Text(
                text = title,
                style = HavenType.h3,
                color = h.text
            )
            if (subtitle != null) {
                Text(
                    text = subtitle,
                    style = if (subtitleMono) HavenType.descMono else HavenType.desc,
                    color = if (subtitleMono) h.muted else h.text2,
                    modifier = Modifier.padding(top = 2.dp),
                    maxLines = if (subtitleMono) 1 else Int.MAX_VALUE,
                    overflow = if (subtitleMono) TextOverflow.Ellipsis else TextOverflow.Clip
                )
            }
        }
        if (trailing != null) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(HavenDim.headerActionGap),
                content = trailing
            )
        }
    }
}

/** Base Haven screen: bg fill + status bar inset. */
@Composable
fun HavenScreen(
    modifier: Modifier = Modifier,
    statusBarInsets: Boolean = true,
    content: @Composable () -> Unit
) {
    Box(
        modifier = modifier
            .fillMaxSize()
            .background(HavenTheme.colors.bg)
            .then(if (statusBarInsets) Modifier.statusBarsPadding() else Modifier)
    ) {
        content()
    }
}

/** Bottom nav destinations. */
enum class HavenDestination(val route: String) {
    WORKSPACES("workspaces"),
    ACTIVITY("activity"),
    SETTINGS("settings")
}

/** The 3-destination bottom navigation. */
@Composable
fun HBottomNav(
    selected: HavenDestination,
    onSelect: (HavenDestination) -> Unit,
    modifier: Modifier = Modifier,
    workspaceCount: Int? = null,
    /**
     * `false` keeps the bar composed (so the scaffold never re-measures while a
     * fullscreen terminal covers it) but removes every semantic, focus target
     * and click handler. Alpha alone would still let TalkBack and a hardware
     * keyboard reach the invisible destinations.
     */
    enabled: Boolean = true
) {
    // Style-driven chrome (P4): same three call sites, same destinations.
    // Haven keeps the sliding-pill bar below, byte-for-byte; the other nav
    // kind is the tab strip + command bar in HavenPromptNav.kt.
    if (HavenStyle.tokens.nav == NavKind.TAB_STRIP_COMMAND_BAR) {
        PromptNativeNav(
            selected = selected,
            onSelect = onSelect,
            modifier = modifier,
            workspaceCount = workspaceCount,
            enabled = enabled
        )
        return
    }
    val h = HavenTheme.colors
    // 2026-11 motion pass: the selected item's tint fades between states on
    // the shared selection token (Motion.kt) instead of snapping; reduced
    // motion collapses the tween to an instant switch.
    val motions = LocalHavenMotions.current
    val items = navItems(workspaceCount)
    // One selection pill that SLIDES between destinations (reference video:
    // the indicator travels; it never disappears and reappears). The index is
    // animated as a float on the shared segment token — the concept's `.nb`
    // `transition: all var(--d3) var(--spring)` — so rapid taps simply retarget
    // the running animation and reduced motion snaps it.
    val selectedIndex = items.indexOfFirst { it.destination == selected }.coerceAtLeast(0)
    val indicatorIndex by androidx.compose.animation.core.animateFloatAsState(
        targetValue = selectedIndex.toFloat(),
        animationSpec = motions.segmentSpec(),
        label = "nav-indicator"
    )
    val pillColor = h.tint
    val pillRadius = HavenDim.rNav
    Row(
        modifier = modifier
            .fillMaxWidth()
            .then(if (enabled) Modifier else Modifier.clearAndSetSemantics { })
            .background(h.bg)
            // Concept `#nav`: no divider and no elevation — the bar sits on
            // the page background and is separated by the nav's own rhythm
            // (8dp above the icon pill, 14dp below the label).
            .navigationBarsPadding()
            .padding(start = 10.dp, end = 10.dp, top = 8.dp, bottom = 14.dp)
            .navSelectionPill(items.size, indicatorIndex, pillColor, pillRadius)
    ) {
        items.forEach { item ->
            val isOn = item.destination == selected
            // Resolved per item in composition: a language switch re-renders the
            // whole bar immediately because the root provides the localized
            // context (and the same source drives the tablet sidebar labels).
            val label = stringResource(item.labelRes)
            val tint by androidx.compose.animation.animateColorAsState(
                targetValue = if (isOn) h.primary else h.muted,
                animationSpec = motions.selection,
                label = "nav-tint"
            )
            // The selected icon lifts a touch (6%) while the tint settles;
            // reduced motion collapses this to an instant switch. The scale is
            // a draw-phase transform, so the label never reflows.
            val iconScale by androidx.compose.animation.core.animateFloatAsState(
                targetValue = if (isOn) 1.06f else 1f,
                animationSpec = motions.selectionSpec(),
                label = "nav-icon-scale"
            )
            val interactionSource = remember { MutableInteractionSource() }
            Column(
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(HavenDim.rNav))
                    .havenPressScale(interactionSource, pressedScale = 0.96f)
                    // selectable (not a bare clickable): TalkBack announces each
                    // destination as a tab and reports which one is selected.
                    .selectable(
                        selected = isOn,
                        interactionSource = interactionSource,
                        indication = null,
                        enabled = enabled,
                        role = Role.Tab,
                        onClick = { onSelect(item.destination) }
                    ),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                // Concept `.nb`: a 34dp-tall slot centered in the tab. The
                // selection capsule is drawn at exactly this slot's geometry,
                // so the icon always sits in the middle of the pill instead of
                // riding 8dp below its top edge.
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(34.dp),
                    contentAlignment = Alignment.Center
                ) {
                    // Decorative: the label below names the tab, so the icon
                    // must not be announced a second time.
                    Icon(
                        painter = painterResource(item.iconRes),
                        contentDescription = null,
                        tint = tint,
                        modifier = Modifier
                            .size(22.dp)
                            .graphicsLayer {
                                scaleX = iconScale
                                scaleY = iconScale
                            }
                    )
                }
                Text(
                    text = label,
                    // Concept `.ni`: 12sp, semibold. The token's 10sp label is
                    // the sidebar/compact size; the phone bar has room for the
                    // designed 12 and needs it for Persian descenders.
                    style = HavenType.navLabel.copy(
                        fontSize = androidx.compose.ui.unit.TextUnit(
                            12f,
                            androidx.compose.ui.unit.TextUnitType.Sp
                        ),
                        fontWeight = FontWeight.SemiBold
                    ),
                    color = tint,
                    textAlign = TextAlign.Center,
                    maxLines = 2
                )
            }
        }
    }
}

/**
 * Draws the sliding selection pill behind the nav items. Draw-phase only: the
 * animated index is read inside [drawBehind], so the slide never re-composes
 * or re-measures the bar.
 *
 * Concept `.nb`: a 68×34dp capsule, radius 17dp, centered inside its tab and
 * pinned to the top of the bar (the label sits under it). Earlier revisions
 * stretched the capsule across the whole cell, which made a three-tab bar read
 * as one continuous highlighted block instead of an icon chip.
 */
private fun Modifier.navSelectionPill(
    count: Int,
    index: Float,
    color: androidx.compose.ui.graphics.Color,
    radius: androidx.compose.ui.unit.Dp
): Modifier = this.drawBehind {
    if (count <= 0) return@drawBehind
    val cell = size.width / count
    val r = radius.toPx()
    // Spring overshoot is clamped at the two ends so the capsule never
    // travels outside its track; interior moves keep the settle.
    val travel = index.coerceIn(0f, (count - 1).toFloat())
    // Concept geometry, capped on very narrow bars (five destinations on a
    // small phone) so two neighbouring capsules can never touch.
    val pillWidth = 68.dp.toPx().coerceAtMost(cell - 8.dp.toPx())
    val pillHeight = 34.dp.toPx().coerceAtMost(size.height)
    // Row lays items out from the start edge, so in RTL item 0 sits at the
    // physical right. Mirror the pill's draw-phase origin to match; otherwise
    // the indicator travels to the opposite tab.
    val x = if (layoutDirection == androidx.compose.ui.unit.LayoutDirection.Rtl) {
        size.width - travel * cell - cell + (cell - pillWidth) / 2f
    } else {
        travel * cell + (cell - pillWidth) / 2f
    }
    drawRoundRect(
        color = color,
        topLeft = androidx.compose.ui.geometry.Offset(x, 0f),
        size = androidx.compose.ui.geometry.Size(pillWidth, pillHeight),
        cornerRadius = androidx.compose.ui.geometry.CornerRadius(r, r)
    )
}

internal data class NavItem(
    val destination: HavenDestination,
    val iconRes: Int,
    @androidx.annotation.StringRes val labelRes: Int
)

internal fun navItems(workspaceCount: Int?): List<NavItem> = listOf(
    NavItem(HavenDestination.WORKSPACES, R.drawable.ic_haven_grid, R.string.haven_nav_workspaces),
    NavItem(HavenDestination.ACTIVITY, R.drawable.ic_haven_activity, R.string.haven_nav_activity),
    NavItem(HavenDestination.SETTINGS, R.drawable.ic_haven_settings, R.string.haven_nav_settings)
)

/** `.footbrand` — the quiet version footer. */
@Composable
fun HFootBrand(versionLine: String, modifier: Modifier = Modifier) {
    val h = HavenTheme.colors
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(top = 40.dp, bottom = 10.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Box(
            modifier = Modifier
                .size(44.dp)
                .clip(RoundedCornerShape(HavenDim.radius(ShapeRole.CONTROL, 13.dp)))
                .background(colorResource(com.fem.linexa.R.color.ic_launcher_background)),
            contentAlignment = Alignment.Center
        ) {
            Image(
                painter = painterResource(com.fem.linexa.R.drawable.ic_linexa_logo),
                contentDescription = null,
                modifier = Modifier.fillMaxSize()
            )
        }
        Text(
            text = versionLine,
            style = HavenType.small,
            color = h.muted,
            maxLines = 1
        )
    }
}
