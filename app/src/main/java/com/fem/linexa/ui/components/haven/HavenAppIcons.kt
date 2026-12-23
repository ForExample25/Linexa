package com.fem.linexa.ui.components.haven

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import com.fem.linexa.ui.theme.haven.HavenColors
import com.fem.linexa.ui.theme.haven.HavenStyle
import com.fem.linexa.ui.theme.haven.HavenTheme
import kotlin.math.cos
import kotlin.math.sin

/**
 * Shape/palette table sizes for [AppBlobIcon]. The launcher grid model keeps
 * the same two values (`CommandGridModel.BLOB_SHAPE_COUNT` /
 * `BLOB_PALETTE_COUNT`); a command's stable variant index must stay inside
 * both tables.
 */
private const val BLOB_SHAPE_COUNT = 5
private const val BLOB_PALETTE_COUNT = 5

/**
 * One Haven-palette blob container with a centered glyph — the grid's icon.
 *
 * Five shapes (organic pebble, squircle, rounded hexagon, six-scallop flower,
 * tilted pebble) drawn as vector paths on a Canvas; five container/tint pairs
 * taken verbatim from [HavenColors]. [shape] and [palette] come from the grid
 * model's `blobVariant`/`blobPalette` so the combination is stable per
 * command.
 *
 * @param blobSize the container's diameter-equivalent; the glyph draws at
 *   [glyphSize].
 */
@Composable
fun AppBlobIcon(
    iconRes: Int,
    shape: Int,
    palette: Int,
    contentDescription: String?,
    modifier: Modifier = Modifier,
    blobSize: Int = 64,
    glyphSize: Int = 30,
    /**
     * Launcher-brand rendering: a saturated fill from [BrandFills] with a
     * near-white glyph and the 12-scallop "splash" silhouette, instead of the
     * quiet theme wash. Used by the workspace Apps grid and its detail sheet;
     * the Commands grid keeps the tonal blobs. Prompt Native ignores it: its
     * monochrome identity is the point of that skin.
     */
    brand: Boolean = false
) {
    val h = HavenTheme.colors
    val useBrand = brand && !HavenStyle.isPromptNative
    val (container, tint) = if (useBrand) {
        brandPaletteOf(palette)
    } else {
        blobPaletteOf(h, palette)
    }
    Box(
        modifier = modifier.size(blobSize.dp),
        contentAlignment = Alignment.Center
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            if (useBrand) {
                // 12 scallops: the reference's compact splash. The glyph has
                // enough room because the petals only reach ~0.41 of the box.
                drawPath(
                    scallopPath(size.minDimension, scallops = 12, baseRadius = 0.335f, bulge = 1.22f),
                    container
                )
            } else {
                drawBlobShape(shape, size.minDimension, container)
            }
        }
        Icon(
            painter = painterResource(iconRes),
            contentDescription = contentDescription,
            tint = tint,
            modifier = Modifier.size(glyphSize.dp)
        )
    }
}

/**
 * The launcher's saturated brand fills — six hues, assigned deterministically
 * by the same stable palette index the tonal blobs use. They are intentionally
 * outside the theme's semantic accents: an app icon is an identity, not a
 * status colour, so it must not read as "error" or "warning".
 */
private val BrandFills = listOf(
    Color(0xFFF4511E), // tangerine
    Color(0xFF7C4DFF), // violet
    Color(0xFF039BE5), // azure
    Color(0xFFFFB300), // amber
    Color(0xFF43A047), // leaf
    Color(0xFFE53935)  // coral red
)

/** The glyph stays near-white on every fill, exactly like the reference set. */
private val BrandGlyph = Color(0xFFF4F4F2)

private fun brandPaletteOf(palette: Int): Pair<Color, Color> =
    BrandFills[palette.mod(BrandFills.size)] to BrandGlyph

/** The palette table — container wash + glyph tint, both from the theme. */
private fun blobPaletteOf(h: HavenColors, palette: Int): Pair<Color, Color> = when (
    palette.mod(BLOB_PALETTE_COUNT)
) {
    0 -> h.tint to h.primary
    1 -> h.blueTint to h.blue
    2 -> h.amberTint to h.amber
    3 -> h.redTint to h.red
    else -> h.surface2 to h.text2
}

/** The five blob shapes, drawn in normalized (0..size) coordinates. */
private fun DrawScope.drawBlobShape(shape: Int, side: Float, color: Color) {
    when (shape.mod(BLOB_SHAPE_COUNT)) {
        // 0 — organic pebble: a circle pulled slightly out of round, the
        // reference launcher's most common container.
        0 -> drawPath(pebblePath(side), color)
        // 1 — squircle: the calm geometry for the tiles that should recede.
        1 -> drawPath(
            Path().apply {
                addRoundRect(
                    androidx.compose.ui.geometry.RoundRect(
                        rect = Rect(0.03f * side, 0.03f * side, 0.97f * side, 0.97f * side),
                        cornerRadius = CornerRadius(0.42f * side, 0.42f * side)
                    )
                )
            },
            color
        )
        // 2 — rounded hexagon (pointy-top).
        2 -> drawPath(
            roundedPolygonPath(side, sides = 6, cornerPull = 0.24f, rotationDegrees = -90f),
            color
        )
        // 3 — six-scallop flower: the most playful container, for the tiles
        // that carry a brand-like glyph.
        3 -> drawPath(scallopPath(side, scallops = 6, baseRadius = 0.335f, bulge = 1.62f), color)
        // 4 — tilted pebble: the pebble rotated, so the same shape never
        // reads as a mistake when it neighbors the straight one. Rotated at
        // draw time around the canvas center — the path itself stays the
        // untilted normalized pebble.
        else -> rotate(degrees = 24f, pivot = Offset(side / 2f, side / 2f)) {
            drawPath(pebblePath(side), color)
        }
    }
}

/**
 * The organic pebble — four cubic segments around the center. The normalized
 * (0..1) control points are scaled by [side]; no tilt here, the tilted
 * variant is [DrawScope.drawBlobShape]'s rotated draw of this same path.
 */
private fun pebblePath(side: Float): Path {
    fun px(f: Float) = f * side
    return Path().apply {
        moveTo(px(0.50f), px(0.045f))
        cubicTo(px(0.76f), px(0.025f), px(0.965f), px(0.23f), px(0.955f), px(0.50f))
        cubicTo(px(0.945f), px(0.77f), px(0.745f), px(0.965f), px(0.475f), px(0.955f))
        cubicTo(px(0.21f), px(0.945f), px(0.035f), px(0.74f), px(0.05f), px(0.47f))
        cubicTo(px(0.065f), px(0.215f), px(0.27f), px(0.062f), px(0.50f), px(0.045f))
        close()
    }
}

/**
 * A regular [sides]-gon with rounded corners: vertices on the circle, each
 * corner pulled [cornerPull] of the way toward the arc between its
 * neighboring edge midpoints via quadratic curves. [rotationDegrees] orients
 * the first vertex (−90° puts it at the top).
 */
private fun roundedPolygonPath(
    side: Float,
    sides: Int,
    cornerPull: Float,
    rotationDegrees: Float
): Path {
    val center = Offset(side / 2f, side / 2f)
    val radius = side * 0.47f
    fun vertex(i: Int): Offset {
        val angle = Math.toRadians((rotationDegrees + i * 360.0 / sides))
        return Offset(
            center.x + radius * cos(angle).toFloat(),
            center.y + radius * sin(angle).toFloat()
        )
    }
    val vertices = (0 until sides).map { vertex(it) }
    val midpoints = (0 until sides).map { i ->
        val a = vertices[i]
        val b = vertices[(i + 1) % sides]
        Offset((a.x + b.x) / 2f, (a.y + b.y) / 2f)
    }
    val path = Path()
    val first = midpoints[0]
    path.moveTo(first.x, first.y)
    for (i in 0 until sides) {
        val corner = vertices[(i + 1) % sides]
        val nextMid = midpoints[(i + 1) % sides]
        // Pull the control point back toward the centroid to round the corner.
        val control = Offset(
            corner.x + (center.x - corner.x) * cornerPull,
            corner.y + (center.y - corner.y) * cornerPull
        )
        path.quadraticBezierTo(control.x, control.y, nextMid.x, nextMid.y)
    }
    path.close()
    return path
}

/**
 * [scallops] outward bulges around [baseRadius]: each edge between adjacent
 * points bows out through a control point pushed to [bulge]× the radius at
 * the edge's mid-angle — the flower/flower-petal silhouette of the reference
 * launcher, here drawn with the theme's restraint (no per-petal fill).
 */
private fun scallopPath(side: Float, scallops: Int, baseRadius: Float, bulge: Float): Path {
    val center = Offset(side / 2f, side / 2f)
    val r = side * baseRadius
    fun point(i: Int): Offset {
        val angle = Math.toRadians((-90.0 + i * 360.0 / scallops))
        return Offset(
            center.x + r * cos(angle).toFloat(),
            center.y + r * sin(angle).toFloat()
        )
    }
    val path = Path()
    val first = point(0)
    path.moveTo(first.x, first.y)
    for (i in 0 until scallops) {
        val start = point(i)
        val end = point(i + 1)
        val midAngle = Math.toRadians((-90.0 + (i + 0.5) * 360.0 / scallops))
        val control = Offset(
            center.x + r * bulge * cos(midAngle).toFloat(),
            center.y + r * bulge * sin(midAngle).toFloat()
        )
        path.quadraticBezierTo(control.x, control.y, end.x, end.y)
    }
    path.close()
    return path
}
