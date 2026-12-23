package com.fem.linexa.ui.components.haven

import androidx.compose.ui.graphics.Color
import com.fem.linexa.ui.theme.haven.HavenColors
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * Part 14 — pure-JVM guards for the window-control design tokens: distinct
 * semantic colours per type, light/dark variants, WCAG non-text contrast for
 * the glyph against the surface it sits on, the state ladder
 * (rest < hover < pressed) and the badge text rule.
 *
 * No composition: [HavenWindowControlColors] is pure on purpose so this runs
 * as an ordinary unit test (like HavenContrastTest).
 */
class HavenWindowControlColorsTest {

    private val light = HavenColors.lightPalette()
    private val dark = HavenColors.darkPalette()

    @Test
    fun everyTypeHasADistinctAccentInBothThemes() {
        for (isDark in listOf(false, true)) {
            val accents = WindowControlType.entries.map { HavenWindowControlColors.accent(it, isDark) }
            assertEquals("accents must be pairwise distinct (dark=$isDark)", accents.size, accents.toSet().size)
        }
    }

    @Test
    fun lightAndDarkVariantsDiffer() {
        WindowControlType.entries.forEach {
            assertNotEquals(
                "$it must have separate light and dark accents",
                HavenWindowControlColors.accent(it, false),
                HavenWindowControlColors.accent(it, true)
            )
        }
    }

    @Test
    fun closeIsTheRedFamilyAndMinimizeIsCool() {
        // Semantic hue check without depending on exact values.
        fun Color.isReddish() = red > green * 1.4f && red > blue * 1.4f
        fun Color.isCool() = blue > red * 1.2f
        for (isDark in listOf(false, true)) {
            assertTrue("Close must be red/coral (dark=$isDark)", HavenWindowControlColors.accent(WindowControlType.Close, isDark).isReddish())
            assertTrue("Minimize must be cool (dark=$isDark)", HavenWindowControlColors.accent(WindowControlType.Minimize, isDark).isCool())
            assertTrue("Overview must be violet/cool (dark=$isDark)", HavenWindowControlColors.accent(WindowControlType.Overview, isDark).isCool())
        }
    }

    @Test
    fun glyphMeetsNonTextContrastOnTheSurfaceInBothThemes() {
        for ((name, palette, isDark) in listOf(Triple("light", light, false), Triple("dark", dark, true))) {
            WindowControlType.entries.forEach { type ->
                val pal = HavenWindowControlColors.palette(type, isDark)
                // The glyph sits on its own translucent fill, over the surface.
                val fill = over(pal.container, palette.surface)
                val ratio = contrast(pal.accent, fill)
                assertTrue("$name $type glyph on its disc is %.2f:1, needs >= 3:1".format(ratio), ratio >= 3.0)
            }
        }
    }

    @Test
    fun closeAndMinimizeGlyphsReadOnTheAlwaysDarkTerminalSurfaceWithTheDarkPalette() {
        // Overview cards sit on the terminal surface (dark in BOTH themes), so
        // they request the dark palette even in the light theme.
        for (palette in listOf(light, dark)) {
            WindowControlType.entries.forEach { type ->
                val pal = HavenWindowControlColors.palette(type, dark = true)
                val ratio = contrast(pal.accent, over(pal.container, palette.term))
                assertTrue("$type on the terminal surface is %.2f:1, needs >= 3:1".format(ratio), ratio >= 3.0)
            }
        }
    }

    @Test
    fun stateLadderStrengthensFromRestToHoverToPressed() {
        for (isDark in listOf(false, true)) {
            WindowControlType.entries.forEach {
                val p = HavenWindowControlColors.palette(it, isDark)
                assertTrue(p.container.alpha < p.containerHovered.alpha)
                assertTrue(p.containerHovered.alpha < p.containerPressed.alpha)
                assertEquals("focus ring is the full-strength accent", p.accent, p.ringFocused)
                assertTrue("the resting ring is subtler than the focus ring", p.ring.alpha < p.ringFocused.alpha)
                // Subtle fills: never a solid colour block.
                assertTrue("rest fill must stay subtle", p.container.alpha <= 0.2f)
            }
        }
    }

    @Test
    fun badgeTextCapsAtNinePlusSoItNeverGrowsIntoTheGlyph() {
        assertEquals("1", windowControlBadgeText(1))
        assertEquals("5", windowControlBadgeText(5))
        assertEquals("9", windowControlBadgeText(9))
        assertEquals("9+", windowControlBadgeText(10))
        assertEquals("9+", windowControlBadgeText(250))
    }

    @Test
    fun onlyCloseIsDestructive() {
        assertTrue(WindowControlType.Close.isDestructive)
        assertFalse(WindowControlType.Minimize.isDestructive)
        assertFalse(WindowControlType.Overview.isDestructive)
        assertFalse(WindowControlType.MaximizeRestore.isDestructive)
    }

    @Test
    fun touchTargetsAreAtLeast48dpOnTheDefaultVariant() {
        assertTrue(HavenWindowControlTokens.TouchTarget.value >= 48f)
        assertTrue("the visible disc is smaller than its target", HavenWindowControlTokens.Disc < HavenWindowControlTokens.TouchTarget)
        assertTrue(
            "the badge must fit in the margin outside the 16dp glyph",
            HavenWindowControlTokens.Badge.value <= (HavenWindowControlTokens.TouchTarget.value - HavenWindowControlTokens.Icon.value) / 2f
        )
    }

    // ── WCAG helpers (JVM-only, mirrors HavenContrastTest) ──────────────────

    private fun over(fg: Color, bg: Color): Color {
        val a = fg.alpha
        return Color(
            red = fg.red * a + bg.red * (1 - a),
            green = fg.green * a + bg.green * (1 - a),
            blue = fg.blue * a + bg.blue * (1 - a),
            alpha = 1f
        )
    }

    private fun luminance(c: Color): Double {
        fun ch(v: Float): Double {
            val d = v.toDouble()
            return if (d <= 0.03928) d / 12.92 else ((d + 0.055) / 1.055).pow(2.4)
        }
        return 0.2126 * ch(c.red) + 0.7152 * ch(c.green) + 0.0722 * ch(c.blue)
    }

    private fun contrast(a: Color, b: Color): Double {
        val la = luminance(a)
        val lb = luminance(b)
        return (max(la, lb) + 0.05) / (min(la, lb) + 0.05)
    }
}
