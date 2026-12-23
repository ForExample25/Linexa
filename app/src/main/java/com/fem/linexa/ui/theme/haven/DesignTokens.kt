package com.fem.linexa.ui.theme.haven

import androidx.compose.foundation.shape.CornerSize
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.fem.linexa.domain.settings.ColorTheme
import com.fem.linexa.domain.settings.DesignStyle

/**
 * Dual design system — the style token layer (phase P2).
 *
 * One [DesignTokens] value exists per [DesignStyle]. Everything that differs
 * between **Haven Evolved** (concept 01 == today's Haven, D5) and **Prompt
 * Native** (concept 05) is expressed here and nowhere else:
 * shapes, strokes, spacing, control dimensions, type profile, motion profile
 * and navigation kind. Colours follow the same rule through
 * [HavenColors.paletteFor].
 *
 * ## How screens and primitives read it
 *
 * The existing accessors are kept as facades so call sites do not churn:
 *
 *  - [HavenTheme.colors] resolves the palette of the active style;
 *  - [HavenDim] and [HavenType] stay **non-composable** (plain JVM tests and
 *    source-text pins read them) and resolve through [HavenStyle], which is
 *    Compose snapshot state exactly like [HavenScript]. A read inside a
 *    composition therefore subscribes, and a style change recomposes the
 *    readers once. No `Activity.recreate()`, no service restart.
 *  - New style-bearing values (strokes, pill shapes, motion/nav kind) are read
 *    through [HavenStyle.tokens] or [LocalDesignTokens].
 *
 * Style branching (`if (style == …)`) lives ONLY in this file and in the
 * skin-aware primitives of `ui/components/haven`. A screen that needs a
 * branch is missing a primitive parameter (pinned by `DesignStyleSourceTest`).
 */

/** Border description for one surface role. [width] == 0 means "no border". */
@Immutable
data class StrokeSpec(val width: Dp, val dashed: Boolean = false) {
    val visible: Boolean get() = width.value > 0f

    companion object {
        val None = StrokeSpec(0.dp)
    }
}

/**
 * Corner radii. Rectangular roles are [Dp]; roles that are pills in Haven are
 * [CornerSize] so Haven keeps its exact 50 % pill while Prompt Native can
 * answer 0/2/4dp for the same role.
 */
@Immutable
data class DesignShapes(
    val card: Dp,
    val tile: Dp,
    val button: Dp,
    val field: Dp,
    val sheet: Dp,
    val dialog: Dp,
    val menu: Dp,
    val ric: Dp,
    val ricSm: Dp,
    val badge: Dp,
    val glyph: Dp,
    val glyphLg: Dp,
    val glyphSm: Dp,
    val glyphXs: Dp,
    val emptyIcon: Dp,
    val monoBlock: Dp,
    val preview: Dp,
    val nav: Dp,
    val sidebarRow: Dp,
    val sessionCard: Dp,
    // Pill roles.
    val chip: CornerSize,
    val status: CornerSize,
    val segment: CornerSize,
    val segmentThumb: CornerSize,
    val toggle: CornerSize,
    val toggleThumb: CornerSize,
    val rail: CornerSize,
    val search: CornerSize,
    val iconButton: CornerSize,
    val windowControl: CornerSize,
    /** M3 scale used for the few remaining `MaterialTheme.shapes` readers. */
    val materialExtraSmall: Dp,
    val materialSmall: Dp,
    val materialMedium: Dp,
    val materialLarge: Dp,
    val materialExtraLarge: Dp,
    /**
     * `true` keeps the stock Material 3 pill buttons / switch for the few raw
     * M3 widgets outside the Haven primitives (Haven parity, D5); `false`
     * routes them to the style's own button shape and toggle (decision D6).
     */
    val materialPillControls: Boolean
) {
    fun of(role: ShapeRole): Dp = when (role) {
        ShapeRole.CARD -> card
        ShapeRole.CONTROL -> field
        ShapeRole.GLYPH -> glyph
    }
}

/**
 * Roles for call sites that used a one-off literal radius in Haven. Haven keeps
 * that literal (pixel parity, D5); Prompt Native answers the role's token.
 * See [HavenDim.radius].
 */
enum class ShapeRole { CARD, CONTROL, GLYPH }

/** Borders per surface role. */
@Immutable
data class DesignStrokes(
    /** Standalone card / list container. Haven: none. Prompt Native: dashed. */
    val card: StrokeSpec,
    /** Grouped card (rows with dividers). Prompt Native: solid. */
    val grouped: StrokeSpec,
    /** Tint card — border drawn in the primary colour when visible. */
    val tint: StrokeSpec,
    /** Buttons, header icon buttons, search field, segmented box. */
    val control: StrokeSpec,
    /** Chips: Haven none; Prompt Native draws `[ label ]` text instead. */
    val chip: StrokeSpec,
    /** Status pill / badge. */
    val status: StrokeSpec,
    /** App glyph tile — drawn in the app colour; dashed unless "ok". */
    val glyph: StrokeSpec,
    /** Top border of a bottom sheet (primary colour). */
    val sheetTop: StrokeSpec,
    /** Dialog border (primary colour). */
    val dialog: StrokeSpec,
    /** Context menu. */
    val menu: StrokeSpec,
    /**
     * Prompt Native cards are transparent (`.card{background:transparent}`):
     * the border, not a tone step, separates them from the page.
     */
    val transparentSurfaces: Boolean = false
)

/** Screen rhythm. */
@Immutable
data class DesignSpacing(
    val screenH: Dp,
    val cardPad: Dp,
    val cardRowH: Dp,
    val cardRowV: Dp,
    val cardRowCompactV: Dp,
    val cardBlockV: Dp
)

/** Control and bar dimensions that differ between the styles. */
@Immutable
data class DesignControls(
    val toggleW: Dp,
    val toggleH: Dp,
    val progressH: Dp,
    val progressBigH: Dp,
    val storageBarH: Dp,
    val coreBarH: Dp,
    val segH: Dp,
    val segMiniH: Dp,
    /** Switch knob edge (Haven 22 circle, Prompt Native 16 square). */
    val toggleKnob: Dp,
    /** Gap between switch track and knob. */
    val toggleInset: Dp,
    /** Padding between the segmented track and its cells. */
    val segInset: Dp,
    /** Progress / storage / core bars draw 6-on / 2-off blocks instead of a rounded rail. */
    val blockBars: Boolean
)

/**
 * Type profile. Values are data, not text styles: [HavenType] applies them on
 * top of its Latin scale and then the Arabic-script calibration of
 * [HavenScript] (D2: Arabic-script text keeps the calibrated system face).
 */
@Immutable
data class DesignTypeProfile(
    /** All UI text in the system monospace face (Latin script only). */
    val monoUi: Boolean,
    /** Decoration placed before page titles. Visual only (D7). */
    val headingPrefix: String,
    /** Wrap chips as `[ label ]`. Visual only (D7). */
    val bracketedChips: Boolean,
    val eyebrowTrackingEm: Float,
    val h1SizeSp: Float,
    val h1TrackingEm: Float,
    val h1Bold: Boolean,
    val bodySizeSp: Float
)

/** Which animation family the motion tokens select (P6 consumes it). */
enum class MotionFeel {
    /** Haven: eased tweens with an overshooting selection spring. */
    SPRING,

    /** Prompt Native: same ease and durations, but selection steps instead of springing. */
    STEPPED
}

@Immutable
data class DesignMotion(
    val feel: MotionFeel,
    /** Cell count of a stepped selection/switch transition (concept `steps(2)`). */
    val switchSteps: Int
)

/** Navigation chrome of the active style (P4). */
enum class NavKind {
    /** Existing sliding-pill bottom bar. */
    BOTTOM_PILL_BAR,

    /** Scrollable text-tab strip with a primary underline + command bar (D1). */
    TAB_STRIP_COMMAND_BAR
}

@Immutable
data class DesignTokens(
    val style: DesignStyle,
    val shapes: DesignShapes,
    val strokes: DesignStrokes,
    val spacing: DesignSpacing,
    val controls: DesignControls,
    val type: DesignTypeProfile,
    val motion: DesignMotion,
    val nav: NavKind
) {
    val isPromptNative: Boolean get() = style == DesignStyle.PROMPT_NATIVE

    companion object {
        fun of(style: DesignStyle): DesignTokens = when (style) {
            DesignStyle.HAVEN_EVOLVED -> HavenStyleTokens
            DesignStyle.PROMPT_NATIVE -> PromptNativeTokens
        }
    }
}

private val Pill = CornerSize(50)
private val None = StrokeSpec.None

/**
 * Haven Evolved == today's Haven, **verbatim** (decision D5). Every number is
 * the value that used to be a `val` in [HavenDim] / the literal in the
 * component it replaces; do not "improve" any of them here.
 */
val HavenStyleTokens = DesignTokens(
    style = DesignStyle.HAVEN_EVOLVED,
    shapes = DesignShapes(
        card = 20.dp, tile = 20.dp, button = 14.dp, field = 14.dp,
        sheet = 24.dp, dialog = 24.dp, menu = 16.dp,
        ric = 12.dp, ricSm = 10.dp, badge = 9.dp,
        glyph = 13.dp, glyphLg = 15.dp, glyphSm = 10.dp, glyphXs = 8.dp,
        emptyIcon = 28.dp, monoBlock = 14.dp, preview = 12.dp,
        // Concept `#nav .nb` is a 68x34 capsule: radius 17 == half the height.
        // 14 left a visibly squarish chip on a 34dp pill.
        nav = 17.dp, sidebarRow = 12.dp, sessionCard = 20.dp,
        chip = Pill, status = Pill, segment = Pill, segmentThumb = Pill,
        toggle = Pill, toggleThumb = Pill, rail = Pill, search = Pill,
        iconButton = CornerSize(50), windowControl = CornerSize(50),
        materialExtraSmall = 8.dp, materialSmall = 12.dp, materialMedium = 14.dp,
        materialLarge = 20.dp, materialExtraLarge = 24.dp,
        materialPillControls = true
    ),
    strokes = DesignStrokes(
        card = None, grouped = None, tint = None, control = None, chip = None,
        status = None, glyph = None, sheetTop = None, dialog = None, menu = None
    ),
    spacing = DesignSpacing(
        screenH = 20.dp, cardPad = 20.dp, cardRowH = 20.dp,
        cardRowV = 14.dp, cardRowCompactV = 12.dp, cardBlockV = 16.dp
    ),
    controls = DesignControls(
        toggleW = 46.dp, toggleH = 28.dp, progressH = 6.dp, progressBigH = 8.dp,
        storageBarH = 3.dp, coreBarH = 4.dp, segH = 42.dp, segMiniH = 34.dp,
        toggleKnob = 22.dp, toggleInset = 3.dp, segInset = 4.dp,
        blockBars = false
    ),
    type = DesignTypeProfile(
        monoUi = false, headingPrefix = "", bracketedChips = false,
        eyebrowTrackingEm = 0.24f, h1SizeSp = 28f, h1TrackingEm = -0.02f,
        h1Bold = false, bodySizeSp = 15f
    ),
    motion = DesignMotion(feel = MotionFeel.SPRING, switchSteps = 0),
    nav = NavKind.BOTTOM_PILL_BAR
)

/**
 * Prompt Native — geometry, strokes and typography from the Prompt Native
 * design specification.
 *
 * Values marked *inferred* have no direct visual-spec counterpart (the design
 * has no storage/core bar); they follow the block-bar rule and must be
 * confirmed on a device.
 */
val PromptNativeTokens = DesignTokens(
    style = DesignStyle.PROMPT_NATIVE,
    shapes = DesignShapes(
        // --rc 4 / --rb 4 / --rs 6; menu 4; dialog 4 (+ border)
        card = 4.dp, tile = 4.dp, button = 4.dp, field = 4.dp,
        sheet = 6.dp, dialog = 4.dp, menu = 4.dp,
        // .ric,.sti 3px; .ai 4px; .ck 2px
        ric = 3.dp, ricSm = 3.dp, badge = 2.dp,
        glyph = 4.dp, glyphLg = 4.dp, glyphSm = 4.dp, glyphXs = 4.dp,
        emptyIcon = 4.dp, monoBlock = 4.dp, preview = 2.dp,
        nav = 2.dp, sidebarRow = 4.dp, sessionCard = 4.dp,
        // .chip 2px · .pl 2px · .seg 4px (thumb 2px) · .sw 2px (thumb 1px)
        // .rl 0 · .sm 4px · .cb 4px
        chip = CornerSize(2.dp), status = CornerSize(2.dp),
        segment = CornerSize(4.dp), segmentThumb = CornerSize(2.dp),
        toggle = CornerSize(2.dp), toggleThumb = CornerSize(1.dp),
        rail = CornerSize(0.dp), search = CornerSize(4.dp),
        iconButton = CornerSize(4.dp), windowControl = CornerSize(4.dp),
        materialExtraSmall = 2.dp, materialSmall = 4.dp, materialMedium = 4.dp,
        materialLarge = 4.dp, materialExtraLarge = 6.dp,
        materialPillControls = false
    ),
    strokes = DesignStrokes(
        card = StrokeSpec(1.dp, dashed = true),
        grouped = StrokeSpec(1.dp),
        tint = StrokeSpec(1.dp),
        control = StrokeSpec(1.dp),
        chip = None,
        status = StrokeSpec(1.dp),
        glyph = StrokeSpec(1.dp, dashed = true),
        sheetTop = StrokeSpec(1.dp),
        dialog = StrokeSpec(1.dp),
        menu = StrokeSpec(1.dp),
        transparentSurfaces = true
    ),
    spacing = DesignSpacing(
        // --gx 16 · .card/.ws padding 14 · .row padding 11px 12px
        screenH = 16.dp, cardPad = 14.dp, cardRowH = 12.dp,
        cardRowV = 11.dp, cardRowCompactV = 11.dp, cardBlockV = 14.dp
    ),
    controls = DesignControls(
        // .sw 44x24 · .rl 12 (inferred for storage/core bars)
        toggleW = 44.dp, toggleH = 24.dp, progressH = 12.dp, progressBigH = 12.dp,
        storageBarH = 6.dp, coreBarH = 8.dp,
        // .seg button 36 + 3dp inset on both sides
        segH = 42.dp, segMiniH = 34.dp,
        toggleKnob = 16.dp, toggleInset = 4.dp, segInset = 3.dp,
        blockBars = true
    ),
    type = DesignTypeProfile(
        monoUi = true, headingPrefix = "# ", bracketedChips = true,
        eyebrowTrackingEm = 0.30f, h1SizeSp = 22f, h1TrackingEm = 0f,
        h1Bold = true, bodySizeSp = 13f
    ),
    motion = DesignMotion(feel = MotionFeel.STEPPED, switchSteps = 2),
    nav = NavKind.TAB_STRIP_COMMAND_BAR
)

/**
 * The published active style — the non-composable bridge for [HavenDim] and
 * [HavenType], modelled on [HavenScript].
 *
 * The holder defaults to [DesignStyle.HAVEN_EVOLVED] (not [DesignStyle.DEFAULT]):
 * code that runs outside a [com.fem.linexa.ui.theme.LinexaTheme] (plain JVM
 * tests, previews) must keep seeing today's Haven numbers.
 */
object HavenStyle {
    private val active = mutableStateOf(DesignStyle.HAVEN_EVOLVED)

    /** The active style. Reading it inside a composition subscribes the reader. */
    val style: DesignStyle get() = active.value

    val tokens: DesignTokens get() = DesignTokens.of(active.value)

    val isPromptNative: Boolean get() = active.value == DesignStyle.PROMPT_NATIVE

    /** Publishes the active style. Called by `LinexaTheme` (and tests) only. */
    internal fun publish(style: DesignStyle) {
        if (active.value != style) active.value = style
    }
}

/** Tokens of the style provided by the enclosing `LinexaTheme`. */
val LocalDesignTokens = staticCompositionLocalOf { HavenStyleTokens }

// ───────────────────────── Prompt Native palettes ──────────────────────────

private val PnDarkBg = Color(0xFF0A0E0F)
private val PnDarkBorder = Color(0xFFC9CED4).copy(alpha = 0.17f)
private val PnLightBorder = Color(0xFF1A1C1E).copy(alpha = 0.20f)

/**
 * Prompt Native changes only `bg s1 s2 s3 bd tx t2 mu` and the primary tint
 * (13 %); semantic colours, accent and terminal colours are shared with Haven
 * (matrix, supports D3). Derived from the Haven palette with `copy` so the
 * pinned `darkPalette` / `lightPalette` factories stay untouched.
 */
internal fun HavenColors.asPromptNative(): HavenColors =
    if (isDark) {
        copy(
            bg = PnDarkBg,
            surface = Color(0xFF0F1415),
            surface2 = Color(0xFF161C1E),
            surface3 = Color(0xFF1E2528),
            border = PnDarkBorder,
            text = Color(0xFFD3D8DD),
            text2 = Color(0xFF9AA3AA),
            muted = Color(0xFF697077),
            tint = primary.copy(alpha = 0.13f)
        )
    } else {
        copy(
            bg = Color(0xFFF7F7F5),
            surface = Color(0xFFFFFFFF),
            surface2 = Color(0xFFEFEEEA),
            surface3 = Color(0xFFE4E3DE),
            border = PnLightBorder,
            text = Color(0xFF1A1C1E),
            text2 = Color(0xFF4E555B),
            muted = Color(0xFF8A9197),
            tint = primary.copy(alpha = 0.13f)
        )
    }

/** The palette for a `(style, dark, accent)` triple — the one resolver used by `LinexaTheme`. */
fun HavenColors.Companion.paletteFor(
    style: DesignStyle,
    dark: Boolean,
    colorTheme: ColorTheme
): HavenColors {
    val accent = accentFor(colorTheme, dark)
    val base = if (dark) darkPalette(accent) else lightPalette(accent)
    return when (style) {
        DesignStyle.HAVEN_EVOLVED -> base
        DesignStyle.PROMPT_NATIVE -> base.asPromptNative()
    }
}
