package com.fem.linexa.ui.components.haven

import androidx.compose.animation.core.tween
import com.fem.linexa.domain.settings.DesignStyle
import com.fem.linexa.ui.theme.haven.DesignTokens
import com.fem.linexa.ui.theme.haven.MotionFeel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** P6 — the style motion profile on the shared [HavenMotions] set (no second animator system). */
class StyleMotionTest {

    private fun set(feel: MotionFeel, steps: Int, scale: Float = 1f): HavenMotions {
        fun ms(base: Int) = (base * scale).toInt()
        return HavenMotions(
            push = tween(ms(HavenMotion.NAV_PUSH_MS)),
            segment = tween(ms(HavenMotion.SEGMENT_CHANGE_MS)),
            fade = tween(ms(HavenMotion.FADE_MS)),
            selection = tween(ms(HavenMotion.SELECTION_MS)),
            press = tween(ms(HavenMotion.PRESS_MS)),
            enter = tween(ms(HavenMotion.ENTER_MS)),
            exit = tween(ms(HavenMotion.EXIT_MS)),
            listEnter = tween(ms(HavenMotion.LIST_ITEM_ENTER_MS)),
            listExit = tween(ms(HavenMotion.LIST_ITEM_EXIT_MS)),
            container = tween(ms(HavenMotion.CONTAINER_MS)),
            progress = tween(ms(HavenMotion.PROGRESS_MS)),
            animationsEnabled = scale > 0f,
            scale = scale,
            staggerStepMs = ms(HavenMotion.STAGGER_MS),
            feel = feel,
            switchSteps = steps
        )
    }

    @Test
    fun steppedEasingHoldsPlateausAndEndsAtOne() {
        val one = SteppedEasing(1)
        assertEquals(0f, one.transform(0f), 0f)
        assertEquals(0f, one.transform(0.5f), 0f)
        assertEquals(0f, one.transform(0.999f), 0f)
        assertEquals(1f, one.transform(1f), 0f)

        val two = SteppedEasing(2)
        assertEquals(0f, two.transform(0.49f), 0f)
        assertEquals(0.5f, two.transform(0.5f), 0f)
        assertEquals(0.5f, two.transform(0.99f), 0f)
        assertEquals(1f, two.transform(1f), 0f)
    }

    @Test
    fun havenKeepsTheEasedSpecsAndThePromptNativeProfileSteps() {
        val haven = set(MotionFeel.SPRING, 0)
        val pn = set(MotionFeel.STEPPED, 2)
        // Haven: the concept's `--spring` is a *deliberate overshoot*
        // (`cubic-bezier(.34,1.35,.64,1)`), so a mid-way sample is past 1 —
        // that is the settle the sliding pill is supposed to show, not a bug.
        val havenMid = haven.segmentSpec<Float>().easing.transform(0.5f)
        assertTrue(
            "Haven's segment curve must overshoot the target, was $havenMid",
            havenMid > 1f
        )
        assertTrue(
            "the overshoot must stay small enough to read as a settle, was $havenMid",
            havenMid < 1.2f
        )
        // The curve still starts at 0 and lands exactly on 1.
        assertEquals(0f, haven.segmentSpec<Float>().easing.transform(0f), 0f)
        assertEquals(1f, haven.segmentSpec<Float>().easing.transform(1f), 0.001f)
        // Prompt Native: the sliding indicator holds, then jumps at the end.
        assertEquals(0f, pn.segmentSpec<Float>().easing.transform(0.5f), 0f)
        // The switch steps twice.
        assertEquals(0.5f, pn.selectionSpec<Float>().easing.transform(0.6f), 0f)
    }

    @Test
    fun durationsAreIdenticalInBothStyles() {
        val haven = set(MotionFeel.SPRING, 0)
        val pn = set(MotionFeel.STEPPED, 2)
        assertEquals(haven.segmentSpec<Float>().durationMillis, pn.segmentSpec<Float>().durationMillis)
        assertEquals(haven.selectionSpec<Float>().durationMillis, pn.selectionSpec<Float>().durationMillis)
        assertEquals(haven.enterMs, pn.enterMs)
        assertEquals(haven.listEnterMs, pn.listEnterMs)
    }

    @Test
    fun reducedMotionCollapsesBothProfiles() {
        listOf(MotionFeel.SPRING, MotionFeel.STEPPED).forEach { feel ->
            val m = set(feel, 2, scale = 0f)
            assertEquals(0, m.segmentSpec<Float>().durationMillis)
            assertEquals(0, m.selectionSpec<Float>().durationMillis)
            assertTrue(!m.animationsEnabled)
        }
    }

    @Test
    fun theTokensCarryTheProfileThePrimitivesConsume() {
        assertEquals(MotionFeel.SPRING, DesignTokens.of(DesignStyle.HAVEN_EVOLVED).motion.feel)
        assertEquals(MotionFeel.STEPPED, DesignTokens.of(DesignStyle.PROMPT_NATIVE).motion.feel)
        assertEquals(2, DesignTokens.of(DesignStyle.PROMPT_NATIVE).motion.switchSteps)
    }
}
