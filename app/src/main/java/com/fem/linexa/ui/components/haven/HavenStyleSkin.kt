package com.fem.linexa.ui.components.haven

import androidx.compose.foundation.shape.CornerSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.fem.linexa.ui.theme.haven.HavenStyle
import com.fem.linexa.ui.theme.haven.StrokeSpec

/**
 * Shared skin helpers of the dual design system (phase P3).
 *
 * Primitives never branch on the style themselves: they read a token
 * ([com.fem.linexa.ui.theme.haven.HavenStyle.tokens]) and hand it to one of
 * the helpers here. A token that says "no stroke" makes every helper return
 * the receiver unchanged, so Haven Evolved's modifier chains stay identical to
 * the pre-dual-style code (pixel parity, D5).
 */

/** Dash and gap of a dashed 1dp border (the browser's default `1px dashed`). */
private val DashOn = 3.dp
private val DashOff = 3.dp

/**
 * Draws [spec] as an inset border following [shape] in [color]. No-op when the
 * spec is invisible. Drawn behind the content so it never covers it; call it
 * after `clip` / `background` so the stroke sits on top of the fill.
 */
fun Modifier.havenStroke(spec: StrokeSpec, shape: Shape, color: Color): Modifier {
    if (!spec.visible) return this
    return this.drawBehindStroke(spec, shape, color)
}

private fun Modifier.drawBehindStroke(spec: StrokeSpec, shape: Shape, color: Color): Modifier =
    this.then(
        Modifier.drawBehind {
            val width = spec.width.toPx()
            val half = width / 2f
            val inner = Size(
                (size.width - width).coerceAtLeast(0f),
                (size.height - width).coerceAtLeast(0f)
            )
            val outline = shape.createOutline(inner, layoutDirection, this)
            val effect = if (spec.dashed) {
                PathEffect.dashPathEffect(floatArrayOf(DashOn.toPx(), DashOff.toPx()))
            } else {
                null
            }
            // Translate by half the stroke so the border sits fully inside bounds.
            translate(half, half) {
                drawOutline(outline, color, style = Stroke(width = width, pathEffect = effect))
            }
        }
    )

/**
 * Same border as [havenStroke], but drawn **over** the node's content. Use this
 * on stock Material surfaces (`Card`, `Surface`, `AlertDialog`) whose own
 * background is applied after an outer `drawBehind` modifier and would hide it.
 * No-op when the spec is invisible, so Haven stays byte-identical.
 */
fun Modifier.havenStrokeOver(spec: StrokeSpec, shape: Shape, color: Color): Modifier {
    if (!spec.visible) return this
    return this.drawWithContent {
        drawContent()
        val width = spec.width.toPx()
        val half = width / 2f
        val inner = Size(
            (size.width - width).coerceAtLeast(0f),
            (size.height - width).coerceAtLeast(0f)
        )
        val outline = shape.createOutline(inner, layoutDirection, this)
        val effect = if (spec.dashed) {
            PathEffect.dashPathEffect(floatArrayOf(DashOn.toPx(), DashOff.toPx()))
        } else {
            null
        }
        translate(half, half) {
            drawOutline(outline, color, style = Stroke(width = width, pathEffect = effect))
        }
    }
}

/**
 * Standalone-card border drawn over a stock M3 surface (notice, dialog) in the
 * active style. Screens outside the primitive package call this instead of
 * reading [HavenStyle.tokens] themselves (pinned by
 * `StyleSwitchStatePreservationTest`).
 */
fun Modifier.havenCardStrokeOver(shape: Shape, color: Color): Modifier =
    havenStrokeOver(HavenStyle.tokens.strokes.card, shape, color)

/** `RoundedCornerShape` for a token pill/role ([CornerSize]). */
fun havenShape(corner: CornerSize): RoundedCornerShape = RoundedCornerShape(corner)

/** `RoundedCornerShape` for a token radius. */
fun havenShape(radius: Dp): RoundedCornerShape = RoundedCornerShape(radius)

/** True when the active style draws bracketed `[ label ]` chips (visual only, D7). */
val havenBracketedChips: Boolean get() = HavenStyle.tokens.type.bracketedChips

/** Heading decoration (`# `) of the active style; empty for Haven and for Arabic-script text (D7). Visual only. */
val havenHeadingPrefix: String
    get() = if (com.fem.linexa.ui.theme.haven.HavenScript.isArabicScript) "" else HavenStyle.tokens.type.headingPrefix

/**
 * Block-segmented bar fill: [on] px of fill then [off] px of gap, repeated
 * (concept `.rl`: 6 on / 2 off), clipped to [fraction] of the width. Drawn
 * with `drawBehind` so progress animation stays draw-phase only.
 */
fun Modifier.blockSegmentedBar(
    fraction: Float,
    trackColor: Color,
    fillColor: Color,
    on: Dp = 6.dp,
    off: Dp = 2.dp
): Modifier = this.drawBehind {
    val step = (on + off).toPx()
    val onPx = on.toPx()
    if (step <= 0f) return@drawBehind
    val f = fraction.coerceIn(0f, 1f)
    var x = 0f
    while (x < size.width) {
        val w = minOf(onPx, size.width - x)
        drawRect(trackColor, topLeft = Offset(x, 0f), size = Size(w, size.height))
        x += step
    }
    if (f > 0f) {
        clipRect(left = 0f, top = 0f, right = size.width * f, bottom = size.height) {
            var fx = 0f
            while (fx < size.width) {
                val w = minOf(onPx, size.width - fx)
                drawRect(fillColor, topLeft = Offset(fx, 0f), size = Size(w, size.height))
                fx += step
            }
        }
    }
}

/** Shape of chips, status pills, toasts and other small labelled surfaces (token role `chip`). */
fun havenChipShape(): RoundedCornerShape = havenShape(HavenStyle.tokens.shapes.chip)

/** Shape of header icon buttons and floating action buttons (token role `iconButton`). */
fun havenIconButtonShape(): RoundedCornerShape = havenShape(HavenStyle.tokens.shapes.iconButton)
