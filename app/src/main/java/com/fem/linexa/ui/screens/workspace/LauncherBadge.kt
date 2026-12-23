package com.fem.linexa.ui.screens.workspace

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.fem.linexa.R
import com.fem.linexa.ui.components.haven.HSpinner
import com.fem.linexa.ui.components.haven.LocalHavenMotions
import com.fem.linexa.ui.theme.haven.HavenTheme
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin

/**
 * The Apps launcher's badge: a flat TONAL plate in one of twenty silhouettes,
 * a line-art application logo in the plate's own hue, and the measured
 * installation state expressed VISUALLY.
 *
 * The look follows the approved reference: a soft pastel plate (deep muted
 * plate in dark themes), a dark same-hue glyph at ~37% of the plate, no
 * outline, no gradient, no tilt. Variety comes from silhouette and colour,
 * both derived from the stable application id.
 *
 * This is intentionally a launcher-only component. The Commands grid keeps
 * [AppBlobIcon] and its quiet tonal language; application branding and
 * command glyphs are different identities and must not be conflated.
 *
 * The badge draws in a fixed 100×100 coordinate space and scales to [size], so
 * one path definition serves every screen density and every responsive size.
 */
@Composable
fun LauncherBadge(
    appId: String,
    spec: LauncherIconSpec,
    status: AppStatePolicy.TileStatus,
    size: Dp,
    modifier: Modifier = Modifier,
    interactionSource: MutableInteractionSource? = null,
    /**
     * An extra "work in flight" signal that is not part of the measured
     * install state — currently the launcher's own terminal-open handshake
     * ([AppLaunchState.Opening]). Installation jobs are already represented by
     * [status], so this never duplicates them.
     */
    forceProgress: Boolean = false
) {
    val h = HavenTheme.colors
    val visual = LauncherInstallVisual.of(status)
    val showProgress = visual.showProgress || forceProgress
    // Silhouette and colour come from the application's TYPE (its family), then
    // the stable id picks inside that family: same kind of app, same kind of look.
    val shape = remember(appId, spec.brandKey) {
        LauncherBadgeIdentity.shapeFor(appId, spec.brandKey)
    }
    val containerRotation = remember(appId) { LauncherBadgeIdentity.rotationDegrees(appId) }
    val tone = remember(appId, spec.brandKey, h.isDark) {
        LauncherBadgePalette.toneAt(
            LauncherBadgeIdentity.toneIndexFor(appId, spec.brandKey),
            h.isDark
        )
    }
    // The plate carries the identity colour. Only an unmeasured app gets the
    // neutral plate: it must not look installed OR absent.
    val plate = if (visual.neutralPlate) {
        if (h.isDark) Color(0xFF3A3D43) else Color(0xFFE7E3DC)
    } else {
        tone.container
    }
    val glyphTint = if (visual.neutralPlate) h.text2 else tone.onContainer
    val shapePath = remember(shape) { buildLauncherShapePath(shape) }
    val press = interactionSource?.let { rememberLauncherPressVisual(it) }

    Box(modifier = modifier.size(size)) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer {
                    alpha = visual.badgeAlpha
                    if (press != null) {
                        scaleX = press.scale.value
                        scaleY = press.scale.value
                        rotationZ = press.rotation.value + press.wobble.value
                        translationY = press.lift.value.toPx()
                    }
                }
        ) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val factor = this.size.minDimension / 100f
                withTransform({
                    scale(factor, factor, pivot = Offset.Zero)
                    if (containerRotation != 0f) {
                        rotate(containerRotation, pivot = Offset(50f, 50f))
                    }
                }) {
                    // Flat fill: the tonal plate IS the design.
                    drawPath(shapePath, plate)
                    if (visual.neutralPlate) {
                        // A quiet dashed contour is the "not measured yet"
                        // signal — distinct from bright installed and from
                        // the softened not-installed state.
                        drawPath(
                            shapePath,
                            color = h.muted.copy(alpha = 0.65f),
                            style = Stroke(
                                width = 1.5f,
                                pathEffect = PathEffect.dashPathEffect(floatArrayOf(4f, 4f))
                            )
                        )
                    }
                }
            }
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .offset(y = size * spec.opticalOffsetY),
                contentAlignment = Alignment.Center
            ) {
                // One line glyph, tinted: the plate is the only other colour.
                Icon(
                    painter = painterResource(spec.drawableRes),
                    contentDescription = null,
                    modifier = Modifier.fillMaxSize(spec.glyphFraction),
                    tint = glyphTint
                )
            }
        }
        if (visual.showInstallCue && !showProgress) {
            // "Not installed yet" without losing the colour: a small surface
            // chip with a download arrow, anchored to the end/bottom corner
            // (RTL-safe). Drawn outside the badge layer so it keeps full
            // contrast while the plate itself is softened.
            Box(
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .size(size * 0.30f)
                    .clip(CircleShape)
                    .background(h.surface),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_haven_download),
                    contentDescription = null,
                    tint = h.text2,
                    modifier = Modifier.size(size * 0.18f)
                )
            }
        }
        if (showProgress) {
            Box(
                modifier = Modifier
                    .align(Alignment.Center)
                    .size(size * 0.36f)
                    .clip(CircleShape)
                    .background(h.surface.copy(alpha = 0.86f)),
                contentAlignment = Alignment.Center
            ) {
                HSpinner(small = true)
            }
        }
    }
}

/**
 * Press choreography constants. Extracted so the values are asserted without
 * a screenshot, and so the tile, badge and tests cannot disagree.
 */
internal object LauncherPress {
    /** Noticeable but controlled: the old 0.97 was barely visible on a 64dp blob. */
    const val PRESSED_SCALE = 0.92f

    /** A 2.6° tilt — visible, still quiet next to neighbouring tiles. */
    const val PRESSED_ROTATION_DEG = -2.6f

    /** A small lift while held; released with the same spring. */
    val PRESSED_LIFT: Dp = 2.5.dp

    /** The gentle "alive" wobble while a long press is held. */
    const val HELD_WOBBLE_DEG = 0.7f

    /** One full wobble half-cycle. */
    const val HELD_WOBBLE_MS = 1500
}

/** The four animated values the badge's press feedback reads in the draw phase. */
internal class LauncherPressVisual(
    val scale: State<Float>,
    val rotation: State<Float>,
    val lift: State<Dp>,
    val wobble: State<Float>
)

/**
 * Press feedback derived from the SAME [MutableInteractionSource] the tile
 * hands to `combinedClickable`. It installs no pointer detector, so scrolling,
 * long-press detection and click dispatch are untouched.
 *
 * Reduced motion ("remove animations") collapses every transition to `snap()`
 * and suppresses the held wobble.
 */
@Composable
internal fun rememberLauncherPressVisual(
    interactionSource: MutableInteractionSource
): LauncherPressVisual {
    val pressed by interactionSource.collectIsPressedAsState()
    val motions = LocalHavenMotions.current
    val animate = motions.animationsEnabled

    val scale = animateFloatAsState(
        targetValue = if (pressed) LauncherPress.PRESSED_SCALE else 1f,
        animationSpec = if (animate) {
            spring(dampingRatio = 0.52f, stiffness = Spring.StiffnessMediumLow)
        } else {
            snap()
        },
        label = "launcher-badge-scale"
    )
    val rotation = animateFloatAsState(
        targetValue = if (pressed) LauncherPress.PRESSED_ROTATION_DEG else 0f,
        animationSpec = if (animate) {
            spring(dampingRatio = 0.55f, stiffness = Spring.StiffnessMediumLow)
        } else {
            snap()
        },
        label = "launcher-badge-rotation"
    )
    val lift = animateDpAsState(
        targetValue = if (pressed) LauncherPress.PRESSED_LIFT else 0.dp,
        animationSpec = if (animate) {
            spring(dampingRatio = 0.55f, stiffness = Spring.StiffnessMediumLow)
        } else {
            snap()
        },
        label = "launcher-badge-lift"
    )

    // Only composed while held: an idle grid runs no continuous animation.
    val wobble: State<Float> = if (pressed && animate) {
        val transition = rememberInfiniteTransition(label = "launcher-badge-hold")
        transition.animateFloat(
            initialValue = -LauncherPress.HELD_WOBBLE_DEG,
            targetValue = LauncherPress.HELD_WOBBLE_DEG,
            animationSpec = infiniteRepeatable(
                animation = tween(LauncherPress.HELD_WOBBLE_MS, easing = FastOutSlowInEasing),
                repeatMode = RepeatMode.Reverse
            ),
            label = "launcher-badge-wobble"
        )
    } else {
        remember { mutableFloatStateOf(0f) }
    }

    return LauncherPressVisual(scale, rotation, lift, wobble)
}

// ── Shape geometry ──────────────────────────────────────────────────────────

/**
 * The twenty silhouettes in the badge's 100×100 space. Every path stays inside
 * a 6-unit margin so the press scale can never clip at the cell edge. The
 * formulas are the ones used by the approved `linexa-shape-picker.html`
 * catalogue, so what was picked there is what is drawn here.
 */
private fun buildLauncherShapePath(kind: LauncherShapeKind): Path = when (kind) {
    LauncherShapeKind.PILL_RISING -> capsulePath(length = 96f, thickness = 68f, degrees = -45f)
    LauncherShapeKind.COOKIE7 -> radialPath { t -> 0.88f + 0.055f * cos(7f * t) }
    LauncherShapeKind.COOKIE12 -> radialPath { t -> 0.90f + 0.035f * cos(12f * t) }
    LauncherShapeKind.COOKIE6 -> radialPath { t -> 0.88f + 0.06f * cos(6f * t) }
    LauncherShapeKind.COOKIE4 -> radialPath { t -> 0.88f + 0.07f * cos(4f * t) }
    LauncherShapeKind.GEM -> roundedPolygonPath(
        sides = 6,
        radius = 1.0f,
        rotationRadians = -PI.toFloat() / 2f + 0.10f,
        cornerCut = 0.30f
    )
    LauncherShapeKind.HEXAGON_FLAT -> roundedPolygonPath(
        sides = 6,
        radius = 1.0f,
        rotationRadians = 0f,
        cornerCut = 0.26f
    )
    LauncherShapeKind.PENTAGON -> roundedPolygonPath(
        sides = 5,
        radius = 1.0f,
        rotationRadians = -PI.toFloat() / 2f,
        cornerCut = 0.30f
    )
    LauncherShapeKind.GHOST -> ghostPath()
    LauncherShapeKind.CLOVER4 -> cloverPath(lobes = 4, ringRadius = 18f * kotlin.math.sqrt(2f), lobeRadius = 26f, startDegrees = -45f)
    LauncherShapeKind.CLOVER8 -> cloverPath(lobes = 8, ringRadius = 24f, lobeRadius = 20f, startDegrees = 0f)
    LauncherShapeKind.FLOWER8 -> radialPath { t -> 0.84f + 0.075f * cos(8f * t) }
    LauncherShapeKind.SOFT_BURST12 -> radialPath { t ->
        0.70f + 0.28f * kotlin.math.abs(cos(6f * t)).pow(0.7f)
    }
    LauncherShapeKind.SUNNY8 -> radialPath { t ->
        0.72f + 0.26f * kotlin.math.abs(cos(4f * t)).pow(0.6f)
    }
    LauncherShapeKind.SOFT_DIAMOND -> softDiamondPath()
    LauncherShapeKind.PEBBLE -> radialPath { t ->
        0.90f + 0.06f * cos(2f * t + 0.6f) + 0.02f * cos(3f * t - 0.4f)
    }
    // Corner styles (top-left, top-right, bottom-right, bottom-left radii).
    LauncherShapeKind.LEAF -> cornerStylePath(40f, 8f, 40f, 8f)
    LauncherShapeKind.BUBBLE -> cornerStylePath(30f, 30f, 30f, 6f)
    LauncherShapeKind.TEARDROP -> cornerStylePath(44f, 44f, 44f, 4f)
    LauncherShapeKind.MIXED -> cornerStylePath(40f, 14f, 28f, 6f)
}

/** Samples [radiusAt] around the circle and closes the points with a Catmull-Rom spline. */
private fun radialPath(
    xScale: Float = 1f,
    yScale: Float = 1f,
    radiusAt: (Float) -> Float
): Path {
    val points = ArrayList<Offset>(SAMPLES)
    for (i in 0 until SAMPLES) {
        val t = 2f * PI.toFloat() * i / SAMPLES
        val r = 44f * radiusAt(t)
        points += Offset(50f + r * xScale * cos(t), 50f + r * yScale * sin(t))
    }
    return smoothClosedPath(points)
}

/**
 * A stadium (pill) of [length]×[thickness] whose long axis points along
 * [degrees] (screen angles: −45° rises to the right). Two straight edges and
 * two half-circle caps; the angle conventions are the same ones `arcTo` uses,
 * and both cap sweeps run −180° because the outline is walked from the +normal
 * side, over the +direction cap, back along the −normal side.
 */
private fun capsulePath(length: Float, thickness: Float, degrees: Float): Path {
    val r = thickness / 2f
    val half = (length - thickness) / 2f
    val theta = Math.toRadians(degrees.toDouble()).toFloat()
    val dx = cos(theta)
    val dy = sin(theta)
    // Normal = direction rotated +90°.
    val nx = -dy
    val ny = dx
    val c1 = Offset(50f - half * dx, 50f - half * dy)
    val c2 = Offset(50f + half * dx, 50f + half * dy)
    val path = Path()
    path.moveTo(c1.x + r * nx, c1.y + r * ny)
    path.lineTo(c2.x + r * nx, c2.y + r * ny)
    path.arcTo(Rect(c2.x - r, c2.y - r, c2.x + r, c2.y + r), degrees + 90f, -180f, false)
    path.lineTo(c1.x - r * nx, c1.y - r * ny)
    path.arcTo(Rect(c1.x - r, c1.y - r, c1.x + r, c1.y + r), degrees - 90f, -180f, false)
    path.close()
    return path
}

/** A semicircular head over a three-scallop hem. */
private fun ghostPath(): Path {
    val path = Path()
    path.moveTo(6f, 50f)
    path.arcTo(Rect(6f, 6f, 94f, 94f), 180f, 180f, false)
    path.lineTo(94f, 84f)
    val width = 88f / 3f
    for (i in 0 until 3) {
        val cx = 94f - width * (i + 0.5f)
        // Each scallop runs right → left through the bottom (clockwise, 0° → 180°).
        path.arcTo(Rect(cx - width / 2f, 74f, cx + width / 2f, 94f), 0f, 180f, false)
    }
    path.close()
    return path
}

/**
 * [lobes] overlapping circles of [lobeRadius] whose centres sit on a ring of
 * [ringRadius], joined along their outer arcs. Each lobe runs from the notch it
 * shares with the previous lobe to the one it shares with the next; the notch
 * points come from the circle-circle intersection, so no boolean path
 * operation is needed.
 */
private fun cloverPath(lobes: Int, ringRadius: Float, lobeRadius: Float, startDegrees: Float): Path {
    val half = PI.toFloat() / lobes
    val notchDistance = ringRadius * cos(half) +
        kotlin.math.sqrt(lobeRadius * lobeRadius - (ringRadius * sin(half)).let { it * it })
    val start = Math.toRadians(startDegrees.toDouble()).toFloat()
    val path = Path()
    for (k in 0 until lobes) {
        val a = start + 2f * PI.toFloat() * k / lobes
        val cx = 50f + ringRadius * cos(a)
        val cy = 50f + ringRadius * sin(a)
        val sx = 50f + notchDistance * cos(a - half)
        val sy = 50f + notchDistance * sin(a - half)
        val ex = 50f + notchDistance * cos(a + half)
        val ey = 50f + notchDistance * sin(a + half)
        val from = kotlin.math.atan2(sy - cy, sx - cx)
        val to = kotlin.math.atan2(ey - cy, ex - cx)
        var sweep = to - from
        val full = 2f * PI.toFloat()
        while (sweep < 0f) sweep += full
        while (sweep >= full) sweep -= full
        path.arcTo(
            Rect(cx - lobeRadius, cy - lobeRadius, cx + lobeRadius, cy + lobeRadius),
            Math.toDegrees(from.toDouble()).toFloat(),
            Math.toDegrees(sweep.toDouble()).toFloat(),
            forceMoveTo = k == 0
        )
    }
    path.close()
    return path
}

/**
 * A square (6..94) with an individual radius per corner: the "corner style"
 * silhouettes (leaf, bubble, teardrop, mixed). A radius of 0 is a sharp corner.
 */
private fun cornerStylePath(topLeft: Float, topRight: Float, bottomRight: Float, bottomLeft: Float): Path {
    val path = Path()
    path.moveTo(6f + topLeft, 6f)
    path.lineTo(94f - topRight, 6f)
    if (topRight > 0f) path.arcTo(Rect(94f - 2f * topRight, 6f, 94f, 6f + 2f * topRight), 270f, 90f, false)
    path.lineTo(94f, 94f - bottomRight)
    if (bottomRight > 0f) path.arcTo(Rect(94f - 2f * bottomRight, 94f - 2f * bottomRight, 94f, 94f), 0f, 90f, false)
    path.lineTo(6f + bottomLeft, 94f)
    if (bottomLeft > 0f) path.arcTo(Rect(6f, 94f - 2f * bottomLeft, 6f + 2f * bottomLeft, 94f), 90f, 90f, false)
    path.lineTo(6f, 6f + topLeft)
    if (topLeft > 0f) path.arcTo(Rect(6f, 6f, 6f + 2f * topLeft, 6f + 2f * topLeft), 180f, 90f, false)
    path.close()
    return path
}

/** A squircle (n = 2.6) turned 45°: flat-ish diagonal sides, soft corners on the axes. */
private fun softDiamondPath(): Path {
    val exponent = 2.6f
    val scale = 44f * 0.98f / (kotlin.math.sqrt(2f) * 0.5f.pow(1f / exponent))
    val turn = PI.toFloat() / 4f
    val points = ArrayList<Offset>(SAMPLES)
    for (i in 0 until SAMPLES) {
        val t = 2f * PI.toFloat() * i / SAMPLES
        val denominator = (
            kotlin.math.abs(cos(t)).pow(exponent) + kotlin.math.abs(sin(t)).pow(exponent)
            ).pow(1f / exponent)
        val r = scale / denominator
        val x = r * cos(t)
        val y = r * sin(t)
        points += Offset(
            50f + x * cos(turn) - y * sin(turn),
            50f + x * sin(turn) + y * cos(turn)
        )
    }
    return smoothClosedPath(points)
}

/**
 * A regular polygon with CONVEX rounded corners: each corner is cut back by
 * [cornerCut] of its adjacent edges and joined through the vertex with a
 * quadratic curve. Edges stay straight (a spline through the vertices, or a
 * control point pulled toward the centre, would pinch them into a star).
 */
private fun roundedPolygonPath(
    sides: Int,
    radius: Float,
    rotationRadians: Float,
    cornerCut: Float
): Path {
    val r = 44f * radius
    val vertices = List(sides) { i ->
        val angle = rotationRadians + 2f * PI.toFloat() * i / sides
        Offset(50f + r * cos(angle), 50f + r * sin(angle))
    }
    val path = Path()
    for (i in 0 until sides) {
        val previous = vertices[(i - 1 + sides) % sides]
        val corner = vertices[i]
        val next = vertices[(i + 1) % sides]
        val entry = Offset(
            corner.x + (previous.x - corner.x) * cornerCut,
            corner.y + (previous.y - corner.y) * cornerCut
        )
        val exit = Offset(
            corner.x + (next.x - corner.x) * cornerCut,
            corner.y + (next.y - corner.y) * cornerCut
        )
        if (i == 0) path.moveTo(entry.x, entry.y) else path.lineTo(entry.x, entry.y)
        path.quadraticBezierTo(corner.x, corner.y, exit.x, exit.y)
    }
    path.close()
    return path
}

/** Catmull-Rom → cubic Bézier, closed. Smooth, deterministic, cheap to build once. */
private fun smoothClosedPath(points: List<Offset>): Path {
    val n = points.size
    val path = Path()
    if (n < 3) return path
    path.moveTo(points[0].x, points[0].y)
    for (i in 0 until n) {
        val p0 = points[(i - 1 + n) % n]
        val p1 = points[i]
        val p2 = points[(i + 1) % n]
        val p3 = points[(i + 2) % n]
        val c1 = Offset(
            p1.x + (p2.x - p0.x) / 6f,
            p1.y + (p2.y - p0.y) / 6f
        )
        val c2 = Offset(
            p2.x - (p3.x - p1.x) / 6f,
            p2.y - (p3.y - p1.y) / 6f
        )
        path.cubicTo(c1.x, c1.y, c2.x, c2.y, p2.x, p2.y)
    }
    path.close()
    return path
}

private const val SAMPLES = 120
