package com.fem.linexa.ui.theme

import androidx.compose.foundation.shape.CornerSize
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.fem.linexa.domain.settings.ColorTheme
import com.fem.linexa.domain.settings.DesignStyle
import com.fem.linexa.ui.theme.haven.DesignTokens
import com.fem.linexa.ui.theme.haven.HavenColors
import com.fem.linexa.ui.theme.haven.HavenDim
import com.fem.linexa.ui.theme.haven.HavenStyle
import com.fem.linexa.ui.theme.haven.HavenStyleTokens
import com.fem.linexa.ui.theme.haven.HavenType
import com.fem.linexa.ui.theme.haven.MotionFeel
import com.fem.linexa.ui.theme.haven.NavKind
import com.fem.linexa.ui.theme.haven.PromptNativeTokens
import com.fem.linexa.ui.theme.haven.ShapeRole
import com.fem.linexa.ui.theme.haven.paletteFor
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * Dual design system, phase P2 — the token layer.
 *
 * Pure JVM: it publishes a style into [HavenStyle] (the same snapshot-state
 * bridge `LinexaTheme` uses) and reads the non-composable [HavenDim] /
 * [HavenType] facades, exactly like production code does inside a
 * composition. Each test restores the holder in [restore].
 */
class DesignTokensTest {

    @After
    fun restore() {
        HavenStyle.publish(DesignStyle.HAVEN_EVOLVED)
    }

    // ── Haven Evolved == today's Haven, verbatim (D5) ─────────────────────

    @Test
    fun theHolderDefaultsToHavenSoCodeOutsideTheThemeSeesTodaysNumbers() {
        assertEquals(DesignStyle.HAVEN_EVOLVED, HavenStyle.style)
        assertEquals(20.dp, HavenDim.rCard)
    }

    @Test
    fun havenTokensReproduceEveryFormerHavenDimConstant() {
        HavenStyle.publish(DesignStyle.HAVEN_EVOLVED)
        assertEquals(20.dp, HavenDim.rCard)
        assertEquals(20.dp, HavenDim.rTile)
        assertEquals(14.dp, HavenDim.rBtn)
        assertEquals(14.dp, HavenDim.rField)
        assertEquals(24.dp, HavenDim.rSheet)
        assertEquals(24.dp, HavenDim.rDialog)
        assertEquals(16.dp, HavenDim.rMenu)
        assertEquals(12.dp, HavenDim.rRic)
        assertEquals(10.dp, HavenDim.rRicSm)
        assertEquals(9.dp, HavenDim.rBadge)
        assertEquals(13.dp, HavenDim.rGlyph)
        assertEquals(15.dp, HavenDim.rGlyphLg)
        assertEquals(10.dp, HavenDim.rGlyphSm)
        assertEquals(8.dp, HavenDim.rGlyphXs)
        assertEquals(28.dp, HavenDim.rEmptyIcon)
        assertEquals(14.dp, HavenDim.rMonoBlock)
        assertEquals(12.dp, HavenDim.rPreview)
        // Concept `.nb`: the 68x34dp selection capsule is a 17dp-radius pill.
        assertEquals(17.dp, HavenDim.rNav)
        assertEquals(12.dp, HavenDim.rSidebarRow)
        assertEquals(20.dp, HavenDim.screenH)
        assertEquals(20.dp, HavenDim.cardPad)
        assertEquals(20.dp, HavenDim.cardRowH)
        assertEquals(14.dp, HavenDim.cardRowV)
        assertEquals(12.dp, HavenDim.cardRowCompactV)
        assertEquals(16.dp, HavenDim.cardBlockV)
        assertEquals(46.dp, HavenDim.toggleW)
        assertEquals(28.dp, HavenDim.toggleH)
        assertEquals(6.dp, HavenDim.progressH)
        assertEquals(8.dp, HavenDim.progressBigH)
        assertEquals(3.dp, HavenDim.storageBarH)
        assertEquals(4.dp, HavenDim.coreBarH)
        assertEquals(42.dp, HavenDim.segH)
        assertEquals(34.dp, HavenDim.segMiniH)
    }

    @Test
    fun havenPillRolesAreTheOriginalFiftyPercentPill() {
        val s = HavenStyleTokens.shapes
        listOf(
            s.chip, s.status, s.segment, s.segmentThumb, s.toggle, s.toggleThumb,
            s.rail, s.search, s.iconButton, s.windowControl
        ).forEach { assertEquals(CornerSize(50), it) }
    }

    @Test
    fun havenHasNoStrokesAndKeepsTheBottomPillBarAndSprings() {
        val t = HavenStyleTokens
        listOf(
            t.strokes.card, t.strokes.grouped, t.strokes.tint, t.strokes.control, t.strokes.chip,
            t.strokes.status, t.strokes.glyph, t.strokes.sheetTop, t.strokes.dialog, t.strokes.menu
        ).forEach { assertTrue("Haven draws no extra borders", !it.visible) }
        assertEquals(NavKind.BOTTOM_PILL_BAR, t.nav)
        assertEquals(MotionFeel.SPRING, t.motion.feel)
        assertTrue(!t.type.monoUi && t.type.headingPrefix.isEmpty() && !t.type.bracketedChips)
    }

    @Test
    fun havenPaletteIsByteForByteTheExistingFactories() {
        ColorTheme.entries.forEach { theme ->
            assertEquals(
                HavenColors.darkPalette(HavenColors.accentFor(theme, dark = true)),
                HavenColors.paletteFor(DesignStyle.HAVEN_EVOLVED, dark = true, colorTheme = theme)
            )
            assertEquals(
                HavenColors.lightPalette(HavenColors.accentFor(theme, dark = false)),
                HavenColors.paletteFor(DesignStyle.HAVEN_EVOLVED, dark = false, colorTheme = theme)
            )
        }
    }

    @Test
    fun havenTintStaysTwelvePercentDarkAndTenPercentLight() {
        val dark = HavenColors.paletteFor(DesignStyle.HAVEN_EVOLVED, true, ColorTheme.ALPINE_BLUE)
        val light = HavenColors.paletteFor(DesignStyle.HAVEN_EVOLVED, false, ColorTheme.ALPINE_BLUE)
        assertEquals(0.12f, dark.tint.alpha, 0.01f)
        assertEquals(0.10f, light.tint.alpha, 0.01f)
    }

    // ── Prompt Native == the P0 matrix ────────────────────────────────────

    @Test
    fun promptNativeGeometryMatchesTheMatrix() {
        HavenStyle.publish(DesignStyle.PROMPT_NATIVE)
        assertEquals(4.dp, HavenDim.rCard)
        assertEquals(4.dp, HavenDim.rBtn)
        assertEquals(4.dp, HavenDim.rField)
        assertEquals(6.dp, HavenDim.rSheet)
        assertEquals(4.dp, HavenDim.rDialog)
        assertEquals(4.dp, HavenDim.rMenu)
        assertEquals(16.dp, HavenDim.screenH)
        assertEquals(14.dp, HavenDim.cardPad)
        assertEquals(11.dp, HavenDim.cardRowV)
        assertEquals(12.dp, HavenDim.cardRowH)
        assertEquals(44.dp, HavenDim.toggleW)
        assertEquals(24.dp, HavenDim.toggleH)
        assertEquals(12.dp, HavenDim.progressH)
    }

    @Test
    fun promptNativePillRolesAreSquaredPerTheMatrix() {
        val s = PromptNativeTokens.shapes
        assertEquals(CornerSize(2.dp), s.chip)
        assertEquals(CornerSize(2.dp), s.status)
        assertEquals(CornerSize(4.dp), s.segment)
        assertEquals(CornerSize(2.dp), s.segmentThumb)
        assertEquals(CornerSize(2.dp), s.toggle)
        assertEquals(CornerSize(0.dp), s.rail)
        assertEquals(CornerSize(4.dp), s.iconButton)
    }

    @Test
    fun promptNativeStrokesAndProfiles() {
        val t = PromptNativeTokens
        assertTrue(t.strokes.card.visible && t.strokes.card.dashed)
        assertTrue(t.strokes.grouped.visible && !t.strokes.grouped.dashed)
        assertTrue(t.strokes.glyph.visible && t.strokes.glyph.dashed)
        assertTrue(t.strokes.dialog.visible && t.strokes.sheetTop.visible)
        assertEquals(NavKind.TAB_STRIP_COMMAND_BAR, t.nav)
        assertEquals(MotionFeel.STEPPED, t.motion.feel)
        assertEquals("# ", t.type.headingPrefix)
        assertTrue(t.type.monoUi && t.type.bracketedChips)
    }

    @Test
    fun promptNativePaletteMatchesTheMatrixHexValues() {
        val dark = HavenColors.paletteFor(DesignStyle.PROMPT_NATIVE, true, ColorTheme.ALPINE_BLUE)
        assertEquals(Color(0xFF0A0E0F), dark.bg)
        assertEquals(Color(0xFF0F1415), dark.surface)
        assertEquals(Color(0xFF161C1E), dark.surface2)
        assertEquals(Color(0xFF1E2528), dark.surface3)
        assertEquals(Color(0xFFD3D8DD), dark.text)
        assertEquals(Color(0xFF9AA3AA), dark.text2)
        assertEquals(Color(0xFF697077), dark.muted)
        assertEquals(0.17f, dark.border.alpha, 0.01f)

        val light = HavenColors.paletteFor(DesignStyle.PROMPT_NATIVE, false, ColorTheme.ALPINE_BLUE)
        assertEquals(Color(0xFFF7F7F5), light.bg)
        assertEquals(Color(0xFFFFFFFF), light.surface)
        assertEquals(Color(0xFFEFEEEA), light.surface2)
        assertEquals(Color(0xFFE4E3DE), light.surface3)
        assertEquals(Color(0xFF4E555B), light.text2)
        assertEquals(Color(0xFF8A9197), light.muted)
        assertEquals(0.20f, light.border.alpha, 0.01f)
        assertEquals(0.13f, light.tint.alpha, 0.01f)
    }

    @Test
    fun accentAndSemanticAndTerminalColoursAreSharedAcrossStyles_D3() {
        ColorTheme.entries.forEach { theme ->
            listOf(true, false).forEach { dark ->
                val haven = HavenColors.paletteFor(DesignStyle.HAVEN_EVOLVED, dark, theme)
                val pn = HavenColors.paletteFor(DesignStyle.PROMPT_NATIVE, dark, theme)
                assertEquals(haven.primary, pn.primary)
                assertEquals(haven.onPrimary, pn.onPrimary)
                assertEquals(haven.red, pn.red)
                assertEquals(haven.amber, pn.amber)
                assertEquals(haven.blue, pn.blue)
                assertEquals("terminal surface is style-independent", haven.term, pn.term)
                assertEquals(haven.termText, pn.termText)
                assertEquals(haven.isDark, pn.isDark)
            }
        }
    }

    @Test
    fun promptNativeTextMeetsAaOnEverySurfaceForEveryAccent() {
        ColorTheme.entries.forEach { theme ->
            listOf(true, false).forEach { dark ->
                val p = HavenColors.paletteFor(DesignStyle.PROMPT_NATIVE, dark, theme)
                listOf("bg" to p.bg, "surface" to p.surface, "surface2" to p.surface2, "surface3" to p.surface3)
                    .forEach { (name, bg) ->
                        assertAtLeast("text on $name ($theme dark=$dark)", 4.5, contrast(p.text, bg))
                        assertAtLeast("text2 on $name ($theme dark=$dark)", 4.5, contrast(p.text2, bg))
                    }
                assertAtLeast("primary on surface ($theme dark=$dark)", 3.0, contrast(p.primary, p.surface))
                assertAtLeast("onPrimary on primary ($theme dark=$dark)", 3.0, contrast(p.onPrimary, p.primary))
                // The dashed/solid border is the only boundary in Prompt Native
                // (cards are transparent), so it must be visible on the page.
                assertAtLeast("border on bg ($theme dark=$dark)", 1.3, contrast(over(p.border, p.bg), p.bg))
            }
        }
    }

    @Test
    fun everyAccentIsDistinguishableFromTheSurfaceInPromptNative() {
        ColorTheme.entries.forEach { theme ->
            listOf(true, false).forEach { dark ->
                val p = HavenColors.paletteFor(DesignStyle.PROMPT_NATIVE, dark, theme)
                assertNotEquals(p.primary, p.surface)
            }
        }
    }

    // ── Facade behaviour ──────────────────────────────────────────────────

    @Test
    fun theFacadesFollowThePublishedStyleAndBackAgain() {
        HavenStyle.publish(DesignStyle.PROMPT_NATIVE)
        assertEquals(DesignStyle.PROMPT_NATIVE, HavenStyle.style)
        assertEquals(4.dp, HavenDim.rCard)
        HavenStyle.publish(DesignStyle.HAVEN_EVOLVED)
        assertEquals(20.dp, HavenDim.rCard)
    }

    @Test
    fun radiusKeepsTheHavenLiteralAndAnswersTheRoleInPromptNative() {
        HavenStyle.publish(DesignStyle.HAVEN_EVOLVED)
        assertEquals(22.dp, HavenDim.radius(ShapeRole.CARD, 22.dp))
        assertEquals(11.dp, HavenDim.radius(ShapeRole.CONTROL, 11.dp))
        HavenStyle.publish(DesignStyle.PROMPT_NATIVE)
        assertEquals(4.dp, HavenDim.radius(ShapeRole.CARD, 22.dp))
        assertEquals(4.dp, HavenDim.radius(ShapeRole.CONTROL, 11.dp))
        assertEquals(4.dp, HavenDim.radius(ShapeRole.GLYPH, 16.dp))
    }

    @Test
    fun tokensResolveForEveryStyleAndCarryTheirOwnStyle() {
        DesignStyle.entries.forEach { assertEquals(it, DesignTokens.of(it).style) }
    }

    // ── Type ──────────────────────────────────────────────────────────────

    @Test
    fun havenProseStylesAreUntouchedAndPromptNativeSwitchesToMono() {
        HavenStyle.publish(DesignStyle.HAVEN_EVOLVED)
        assertEquals(28f, HavenType.h1.fontSize.value, 0f)
        assertEquals(null, HavenType.h1.fontFamily)
        assertEquals(15f, HavenType.body.fontSize.value, 0f)

        HavenStyle.publish(DesignStyle.PROMPT_NATIVE)
        assertEquals(22f, HavenType.h1.fontSize.value, 0f)
        assertEquals(HavenType.mono, HavenType.h1.fontFamily)
        assertEquals(13f, HavenType.body.fontSize.value, 0f)
        assertEquals(HavenType.mono, HavenType.body.fontFamily)
        assertEquals(HavenType.mono, HavenType.sans)
    }

    @Test
    fun promptNativeEyebrowTrackingIsPointThreeEm() {
        HavenStyle.publish(DesignStyle.PROMPT_NATIVE)
        assertEquals(0.30f, HavenType.eyebrow.letterSpacing.value, 0.0001f)
        HavenStyle.publish(DesignStyle.HAVEN_EVOLVED)
        assertEquals(0.24f, HavenType.eyebrow.letterSpacing.value, 0.0001f)
    }

    // ── WCAG helpers (JVM only; no android.graphics) ──────────────────────

    private fun assertAtLeast(label: String, floor: Double, actual: Double) {
        assertTrue("$label: $actual < $floor", actual >= floor)
    }

    private fun lin(c: Float): Double {
        val v = c.toDouble()
        return if (v <= 0.03928) v / 12.92 else ((v + 0.055) / 1.055).pow(2.4)
    }

    private fun luminance(c: Color) = 0.2126 * lin(c.red) + 0.7152 * lin(c.green) + 0.0722 * lin(c.blue)

    private fun contrast(a: Color, b: Color): Double {
        val la = luminance(a)
        val lb = luminance(b)
        return (max(la, lb) + 0.05) / (min(la, lb) + 0.05)
    }

    private fun over(fg: Color, bg: Color): Color {
        val a = fg.alpha
        return Color(
            red = fg.red * a + bg.red * (1 - a),
            green = fg.green * a + bg.green * (1 - a),
            blue = fg.blue * a + bg.blue * (1 - a),
            alpha = 1f
        )
    }
}
