package com.fem.linexa.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat
import com.fem.linexa.core.i18n.AppLocale
import com.fem.linexa.domain.settings.ColorTheme
import com.fem.linexa.domain.settings.DesignStyle
import com.fem.linexa.ui.components.haven.LocalHavenMotions
import com.fem.linexa.ui.components.haven.rememberHavenMotions
import com.fem.linexa.ui.theme.haven.DesignTokens
import com.fem.linexa.ui.theme.haven.HavenColors
import com.fem.linexa.ui.theme.haven.HavenStyle
import com.fem.linexa.ui.theme.haven.LocalDesignTokens
import com.fem.linexa.ui.theme.haven.paletteFor
import com.fem.linexa.ui.theme.haven.HavenScript
import com.fem.linexa.ui.theme.haven.LocalHavenColors

/**
 * The active [DesignStyle], published by [LinexaTheme]. Static because a style
 * change is rare and restyles the whole tree anyway. The default applies only
 * outside a [LinexaTheme] (previews, isolated tests).
 */
val LocalDesignStyle = staticCompositionLocalOf { DesignStyle.DEFAULT }

/**
 * HAVEN theme entry point (concept-2-haven.html rebuild).
 *
 * One call resolves the entire design system:
 *
 *  1. [HavenColors] for the (darkTheme, colorTheme) pair — the token layer
 *     every Haven component consumes via [LocalHavenColors];
 *  2. a Material 3 [androidx.compose.material3.ColorScheme] **projected from
 *     the same tokens**, so legacy M3 components (dialogs, sheets, text
 *     fields inside ViewModels' screens not yet migrated) inherit the Haven
 *     palette without per-screen edits.
 *
 * The token chain is: theme definition → Haven tokens → components → screens.
 * A future external theme format only has to produce a [HavenColors] to
 * re-skin the whole app.
 *
 * Motion is published here too — once, above `MaterialTheme`, through
 * [LocalHavenMotions]. Components read that CompositionLocal instead of
 * calling `rememberHavenMotions()` themselves, so the animator-scale resolver
 * read happens exactly once per scale change rather than once per animated
 * surface. The provider sits above `MaterialTheme` so a `MaterialTheme` content
 * lambda can observe the same tokens.
 *
 * [darkTheme] keeps defaulting to `isSystemInDarkTheme()`, [colorTheme]
 * to [ColorTheme.DEFAULT] and [designStyle] to [DesignStyle.DEFAULT] so
 * previews and non-Hilt entry points still work; **`LinexaApp` must pass all
 * three explicitly** (pinned by `SettingsWiringSourceTest` — the defect
 * class).
 *
 * [designStyle] is published three ways (dual-design-system phase P2):
 * [LocalDesignStyle] and [LocalDesignTokens] (static locals) and the
 * snapshot-state bridge [HavenStyle] that the non-composable [HavenDim] /
 * [HavenType] facades read. The palette comes from
 * [HavenColors.paletteFor] and the M3 shape scale from [appShapesFor], so
 * a style change restyles the whole tree in one recomposition — no
 * `Activity.recreate()`.
 */
@Composable
fun LinexaTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    colorTheme: ColorTheme = ColorTheme.DEFAULT,
    designStyle: DesignStyle = DesignStyle.DEFAULT,
    content: @Composable () -> Unit
) {
    val haven = remember(designStyle, darkTheme, colorTheme) {
        HavenColors.paletteFor(designStyle, darkTheme, colorTheme)
    }
    val tokens = DesignTokens.of(designStyle)

    // Publish the style BEFORE any content reads HavenDim/HavenType (same
    // contract as HavenScript below), so the very first frame is composed
    // with the right geometry. Snapshot state: a change recomposes readers.
    HavenStyle.publish(designStyle)

    // Window/system-bar mutations are side effects: they belong in SideEffect so
    // they run after a successful composition and never as a side effect of a
    // recomposition that is later discarded (OEM-specific flicker otherwise).
    val view = LocalView.current
    if (!view.isInEditMode) {
        SideEffect {
            val window = (view.context as? android.app.Activity)?.window
            window?.let {
                it.statusBarColor = Color.Transparent.toArgb()
                it.navigationBarColor = Color.Transparent.toArgb()
                WindowCompat.getInsetsController(it, view).isAppearanceLightStatusBars = !darkTheme
            }
        }
    }

    // Publish the script profile of the active UI language BEFORE any content
    // reads HavenType, so Persian text is composed with its calibrated metrics
    // on the very first frame (see HavenScript). The configuration is the
    // localized one provided by MainActivity's root wrapper.
    val locales = LocalConfiguration.current.locales
    HavenScript.publish(
        locales.size() > 0 && AppLocale.usesArabicScript(locales[0].language)
    )

    val motions = rememberHavenMotions()
    CompositionLocalProvider(
        LocalHavenColors provides haven,
        LocalHavenMotions provides motions,
        LocalDesignStyle provides designStyle,
        LocalDesignTokens provides tokens
    ) {
        MaterialTheme(
            colorScheme = haven.toMaterialScheme(),
            typography = appTypographyFor(tokens, HavenScript.isArabicScript),
            shapes = appShapesFor(tokens),
            content = content
        )
    }
}

/**
 * Projects the Haven tokens onto the M3 slots used by legacy components.
 * Tone steps map 1:1: background=bg, surface=surface, surfaceVariant=surface2;
 * primary/tint/error keep Haven's soft-green/red identity.
 */
fun HavenColors.toMaterialScheme() = if (isDark) {
    darkColorScheme(
        primary = primary,
        onPrimary = onPrimary,
        primaryContainer = tint,
        onPrimaryContainer = primary,
        secondary = blue,
        onSecondary = Color(0xFF07130C),
        secondaryContainer = blueTint,
        onSecondaryContainer = blue,
        tertiary = amber,
        onTertiary = Color(0xFF07130C),
        tertiaryContainer = amberTint,
        onTertiaryContainer = amber,
        background = bg,
        onBackground = text,
        surface = surface,
        onSurface = text,
        surfaceVariant = surface2,
        onSurfaceVariant = text2,
        surfaceTint = primary,
        inverseSurface = surface2,
        inverseOnSurface = text,
        error = red,
        onError = Color(0xFF07130C),
        errorContainer = redTint,
        onErrorContainer = red,
        outline = border,
        outlineVariant = border,
        scrim = Color.Black,
        surfaceContainerLowest = bg,
        surfaceContainerLow = surface,
        surfaceContainer = surface,
        surfaceContainerHigh = surface2,
        surfaceContainerHighest = surface2
    )
} else {
    lightColorScheme(
        primary = primary,
        onPrimary = onPrimary,
        primaryContainer = tint,
        onPrimaryContainer = primary,
        secondary = blue,
        onSecondary = Color.White,
        secondaryContainer = blueTint,
        onSecondaryContainer = blue,
        tertiary = amber,
        onTertiary = Color.White,
        tertiaryContainer = amberTint,
        onTertiaryContainer = amber,
        background = bg,
        onBackground = text,
        surface = surface,
        onSurface = text,
        surfaceVariant = surface2,
        onSurfaceVariant = text2,
        surfaceTint = primary,
        inverseSurface = surface2,
        inverseOnSurface = text,
        error = red,
        onError = Color.White,
        errorContainer = redTint,
        onErrorContainer = red,
        outline = border,
        outlineVariant = border,
        scrim = Color.Black,
        surfaceContainerLowest = bg,
        surfaceContainerLow = surface,
        surfaceContainer = surface,
        surfaceContainerHigh = surface2,
        surfaceContainerHighest = surface2
    )
}

/**
 * Haven corner language: 20 cards / 14 buttons / 24 sheets — carried here so
 * any remaining M3 component (ModalBottomSheet handles its own shape) lands
 * on the same visual rhythm. See [com.fem.linexa.ui.theme.haven.HavenDim].
 *
 * Kept as the Haven-style constant for callers that need it outside a theme;
 * [LinexaTheme] itself uses [appShapesFor] so the scale follows the style.
 */
val AppShapes = appShapesFor(com.fem.linexa.ui.theme.haven.HavenStyleTokens)

/** The Material 3 shape scale of one style's tokens (Haven: 8/12/14/20/24). */
fun appShapesFor(tokens: DesignTokens) = Shapes(
    extraSmall = RoundedCornerShape(tokens.shapes.materialExtraSmall),
    small = RoundedCornerShape(tokens.shapes.materialSmall),
    medium = RoundedCornerShape(tokens.shapes.materialMedium),
    large = RoundedCornerShape(tokens.shapes.materialLarge),
    extraLarge = RoundedCornerShape(tokens.shapes.materialExtraLarge)
)
