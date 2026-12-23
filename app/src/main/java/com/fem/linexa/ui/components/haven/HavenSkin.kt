package com.fem.linexa.ui.components.haven

import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * Draws a style-token border inside the measured bounds. Haven passes a zero
 * width (the call is a no-op); Prompt Native passes 1dp and, for cards and
 * app glyphs, `dashed = true`.
 *
 * The stroke is inset by half its width so it never clips at the edge, and the
 * radius is the same token the surface was clipped with.
 */
fun Modifier.havenBorder(
    width: Dp,
    color: Color,
    radius: Dp,
    dashed: Boolean = false
): Modifier {
    if (width <= 0.dp) return this
    return drawBehind {
        val stroke = width.toPx()
        val inset = stroke / 2f
        val corner = radius.toPx()
        val style = if (dashed) {
            Stroke(
                width = stroke,
                pathEffect = PathEffect.dashPathEffect(
                    floatArrayOf(4.dp.toPx(), 3.dp.toPx()),
                    0f
                )
            )
        } else {
            Stroke(width = stroke)
        }
        drawRoundRect(
            color = color,
            topLeft = Offset(inset, inset),
            size = Size(size.width - stroke, size.height - stroke),
            cornerRadius = CornerRadius(corner, corner),
            style = style
        )
    }
}

/** A single token-width top hairline, used by the Prompt Native sheet. */
fun Modifier.havenTopBorder(width: Dp, color: Color): Modifier {
    if (width <= 0.dp) return this
    return drawBehind {
        val stroke = width.toPx()
        drawRect(
            color = color,
            topLeft = Offset(0f, 0f),
            size = Size(size.width, stroke)
        )
    }
}
