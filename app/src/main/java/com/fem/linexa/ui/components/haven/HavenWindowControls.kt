package com.fem.linexa.ui.components.haven

import androidx.annotation.DrawableRes
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.fem.linexa.R
import com.fem.linexa.ui.theme.haven.HavenTheme
import com.fem.linexa.ui.theme.haven.HavenType

/**
 * Part 14 — the ONE window-control family for every window-like surface
 * (terminal windows, the Recent-terminals overview, and any future panel that
 * behaves like a window).
 *
 * ## Semantics (never mix them up)
 *
 * | Type          | Glyph  | Means                                                                      |
 * |---------------|--------|----------------------------------------------------------------------------|
 * | [Minimize]    | minus  | Hide the surface. Nothing it owns is stopped (PTY, shell state, operation). |
 * | [Overview]    | square | Open the task/session overview. **Not** maximize. Optional count badge.    |
 * | [Close]       | X      | Close *this* surface only. Destructive: red in the semantic tone, neutral in terminal chrome. |
 * | [MaximizeRestore] | box / restore | Resize the window, where the surface supports it. Never overview.  |
 *
 * The control itself is dumb on purpose: it renders and reports a tap. What
 * "close" means for a given surface (terminate one PTY, dismiss a panel, cancel
 * a Process-Manager operation) is decided by the caller — and a Close that would
 * kill something other than the surface it is drawn on is a caller bug.
 *
 * ## Visual language
 *
 * Original Linexa styling, not a copy of any console's glyphs or logos: a soft
 * circular disc with a hairline ring, each type carrying one semantic hue
 * (cool cyan / violet / coral / teal) at a *low* fill so the icon, not the
 * colour block, carries the meaning. Pressed, hovered, focused and disabled
 * are distinct. The visible disc is [HavenWindowControlTokens.Disc] but the
 * touch target is [HavenWindowControlTokens.TouchTarget] (48dp) so tightly
 * packed controls cannot cause accidental taps.
 */
enum class WindowControlType(@DrawableRes val iconRes: Int) {
    Minimize(R.drawable.ic_haven_minus),
    Overview(R.drawable.ic_haven_maximize),
    Close(R.drawable.ic_haven_close),
    MaximizeRestore(R.drawable.ic_haven_restore);

    /** Close is the only destructive control. */
    val isDestructive: Boolean get() = this == Close
}

/** Centralised dimensions for the window-control family. */
object HavenWindowControlTokens {
    /** Minimum touch target (accessibility: ≥ 48dp). */
    val TouchTarget: Dp = 48.dp

    /** The visible disc inside the touch target. */
    val Disc: Dp = 32.dp

    /** Hairline ring around the disc — identical for every type. */
    val Border: Dp = 1.dp

    /** Glyph size inside the disc — identical for every type. */
    val Icon: Dp = 16.dp

    /** Count-badge diameter (minimum). */
    val Badge: Dp = 16.dp

    /** Compact variant (dense card headers whose card is itself the large tap target). */
    val CompactTouchTarget: Dp = 40.dp
    val CompactDisc: Dp = 26.dp
    val CompactIcon: Dp = 13.dp

    /** Opacity of a disabled control. */
    const val DisabledAlpha: Float = 0.38f

    /** Badge counts above this render as "9+" so the badge never grows into the glyph. */
    const val BadgeMax: Int = 9
}

/** The resolved colours of one control in one theme. */
@Immutable
data class WindowControlPalette(
    /** Glyph + ring colour. */
    val accent: Color,
    val container: Color,
    val containerHovered: Color,
    val containerPressed: Color,
    val ring: Color,
    val ringFocused: Color
)

/**
 * Colour tokens for the window controls. Pure (no composition) so light and
 * dark rendering — and their contrast — can be unit-tested directly.
 *
 * The accents are chosen per theme rather than alpha-faded from one colour so
 * each clears the 3:1 non-text contrast minimum against both surfaces:
 * deeper, more saturated hues on the light surface; lighter ones on dark.
 */
object HavenWindowControlColors {

    private val MinimizeLight = Color(0xFF0A6E96)
    private val MinimizeDark = Color(0xFF5CCBEF)
    private val OverviewLight = Color(0xFF6A3FD0)
    private val OverviewDark = Color(0xFFB39BFF)
    private val CloseLight = Color(0xFFC93A3A)
    private val CloseDark = Color(0xFFFF7A7A)
    private val RestoreLight = Color(0xFF0B8A7A)
    private val RestoreDark = Color(0xFF4FD6C2)

    /** Neutral terminal-chrome glyphs — light on the always-dark terminal bar. */
    private val NeutralDark = Color(0xFFD5DADC)
    private val NeutralLight = Color(0xFF2B3335)

    /** The accent (glyph) colour of [type] in a light or dark theme. */
    fun accent(type: WindowControlType, dark: Boolean): Color = when (type) {
        WindowControlType.Minimize -> if (dark) MinimizeDark else MinimizeLight
        WindowControlType.Overview -> if (dark) OverviewDark else OverviewLight
        WindowControlType.Close -> if (dark) CloseDark else CloseLight
        WindowControlType.MaximizeRestore -> if (dark) RestoreDark else RestoreLight
    }

    fun palette(type: WindowControlType, dark: Boolean): WindowControlPalette {
        val accent = accent(type, dark)
        // Subtle fills: the disc must read as "tinted", never as a coloured button.
        val rest = if (dark) 0.16f else 0.10f
        return WindowControlPalette(
            accent = accent,
            container = accent.copy(alpha = rest),
            containerHovered = accent.copy(alpha = rest + 0.08f),
            containerPressed = accent.copy(alpha = rest + 0.18f),
            ring = accent.copy(alpha = if (dark) 0.50f else 0.42f),
            ringFocused = accent
        )
    }

    /**
     * The neutral terminal-chrome tone: one grey disc for every control, with
     * the glyph — not the colour — carrying the meaning. The terminal bar is
     * dark in both app themes, so its call sites pass `onDarkSurface = true`;
     * the light variant exists so both tones stay testable.
     */
    fun neutralPalette(dark: Boolean): WindowControlPalette {
        val glyph = if (dark) NeutralDark else NeutralLight
        val base = if (dark) Color.White else Color.Black
        return WindowControlPalette(
            accent = glyph,
            container = base.copy(alpha = if (dark) 0.10f else 0.06f),
            containerHovered = base.copy(alpha = if (dark) 0.16f else 0.10f),
            containerPressed = base.copy(alpha = if (dark) 0.24f else 0.16f),
            ring = base.copy(alpha = if (dark) 0.18f else 0.14f),
            ringFocused = glyph
        )
    }
}

/**
 * One window control. Reports a tap; owns no window semantics.
 *
 * @param contentDescription the TalkBack label. For [WindowControlType.Overview]
 *   with a [badge], pass the *combined* description (e.g. "Recent terminals,
 *   3 open") — the badge itself is hidden from accessibility so the count is
 *   announced once, as part of the control's name.
 * @param badge the count shown on the corner; hidden when null or ≤ 0.
 * @param compact the dense variant for card headers (40dp target, 26dp disc).
 *   Use it only where the surrounding card is already the large tap surface and
 *   a 48dp control would not fit; everywhere else keep the default.
 * @param onDarkSurface the control sits on a surface that is dark in *both*
 *   themes (the terminal surface), so the dark palette is used regardless of
 *   the app theme.
 * @param neutral use the neutral terminal-chrome tone — one grey disc for every
 *   type — instead of the per-type semantic accent. The glyph still differs, so
 *   the controls stay distinguishable; Close keeps its destructive meaning
 *   through the X and the caller's confirmation, not through colour.
 * @param circular draw the disc as a circle regardless of the active style's
 *   window-control radius. Terminal chrome uses this because its always-dark
 *   bar is a cross-style window metaphor.
 */
@Composable
fun HavenWindowControl(
    type: WindowControlType,
    contentDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    badge: Int? = null,
    compact: Boolean = false,
    onDarkSurface: Boolean = false,
    neutral: Boolean = false,
    circular: Boolean = false
) {
    val h = HavenTheme.colors
    val motions = LocalHavenMotions.current
    val dark = onDarkSurface || h.isDark
    val palette = remember(type, dark, neutral) {
        if (neutral) {
            HavenWindowControlColors.neutralPalette(dark)
        } else {
            HavenWindowControlColors.palette(type, dark)
        }
    }
    val discShape = if (circular) {
        CircleShape
    } else {
        havenShape(com.fem.linexa.ui.theme.haven.HavenStyle.tokens.shapes.windowControl)
    }
    val target = if (compact) HavenWindowControlTokens.CompactTouchTarget else HavenWindowControlTokens.TouchTarget
    val disc = if (compact) HavenWindowControlTokens.CompactDisc else HavenWindowControlTokens.Disc
    val glyph = if (compact) HavenWindowControlTokens.CompactIcon else HavenWindowControlTokens.Icon
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val hovered by interaction.collectIsHoveredAsState()
    val focused by interaction.collectIsFocusedAsState()

    val fill by animateColorAsState(
        targetValue = when {
            pressed -> palette.containerPressed
            hovered -> palette.containerHovered
            else -> palette.container
        },
        animationSpec = motions.quickSpec(),
        label = "window-control-fill"
    )
    val ring by animateColorAsState(
        targetValue = if (focused) palette.ringFocused else palette.ring,
        animationSpec = motions.quickSpec(),
        label = "window-control-ring"
    )

    Box(
        modifier = modifier
            .size(target)
            .alpha(if (enabled) 1f else HavenWindowControlTokens.DisabledAlpha)
            .hoverable(interaction, enabled = enabled)
            .clickable(
                interactionSource = interaction,
                indication = null,
                enabled = enabled,
                role = Role.Button,
                onClick = onClick
            )
            .semantics { this.contentDescription = contentDescription },
        contentAlignment = Alignment.Center
    ) {
        Box(
            modifier = Modifier
                .size(disc)
                .clip(discShape)
                .background(fill)
                .border(
                    BorderStroke(
                        // The focused ring is one step heavier so keyboard / switch
                        // focus is visible without relying on colour.
                        if (focused) HavenWindowControlTokens.Border * 2 else HavenWindowControlTokens.Border,
                        ring
                    ),
                    discShape
                ),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                painter = painterResource(type.iconRes),
                // The label lives on the clickable container (one node for
                // TalkBack); the glyph itself is decorative.
                contentDescription = null,
                tint = palette.accent,
                modifier = Modifier.size(glyph)
            )
        }
        if (badge != null && badge > 0) {
            WindowControlBadge(
                count = badge,
                accent = palette.accent,
                dark = dark,
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    // Sits on the disc's outer corner, clear of the glyph (which
                    // occupies the centre 16dp of the 32dp disc).
                    .padding(top = 1.dp, end = 1.dp)
            )
        }
    }
}

/**
 * The numbered corner badge. Purely visual: its text is merged away from
 * accessibility because the count is already part of the owning control's
 * combined [HavenWindowControl] description.
 */
@Composable
private fun WindowControlBadge(count: Int, accent: Color, dark: Boolean, modifier: Modifier = Modifier) {
    val h = HavenTheme.colors
    Box(
        modifier = modifier
            .defaultMinSize(
                minWidth = HavenWindowControlTokens.Badge,
                minHeight = HavenWindowControlTokens.Badge
            )
            .clip(CircleShape)
            .background(accent)
            .border(BorderStroke(1.dp, h.surface), CircleShape)
            .clearAndSetSemantics { },
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = windowControlBadgeText(count),
            style = HavenType.desc.copy(fontSize = 9.sp, fontWeight = FontWeight.Bold),
            // Dark text on the light dark-theme accents, white on the deeper light-theme ones.
            color = if (dark) Color(0xFF101418) else Color.White,
            modifier = Modifier.padding(horizontal = 3.dp)
        )
    }
}

/** "1".."9", then "9+" — a badge must never grow into the glyph next to it. */
fun windowControlBadgeText(count: Int): String =
    if (count > HavenWindowControlTokens.BadgeMax) "${HavenWindowControlTokens.BadgeMax}+" else count.toString()

/**
 * Lays window controls out as a group: no extra padding of its own (each
 * control already carries its 48dp target), start-to-end in the reading order
 * of the current layout direction so RTL mirrors automatically. Conventional
 * order is Minimize, Overview, Close.
 */
@Composable
fun HavenWindowControlGroup(
    modifier: Modifier = Modifier,
    content: @Composable RowScope.() -> Unit
) {
    Row(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(0.dp),
        verticalAlignment = Alignment.CenterVertically,
        content = content
    )
}
