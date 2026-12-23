package com.fem.linexa.ui.components.haven

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.fem.linexa.ui.theme.haven.HavenDim
import com.fem.linexa.ui.i18n.mirrorInRtl
import com.fem.linexa.ui.theme.haven.HavenStyle
import com.fem.linexa.ui.theme.haven.ShapeRole
import com.fem.linexa.ui.theme.haven.StrokeSpec
import com.fem.linexa.ui.theme.haven.HavenType
import com.fem.linexa.ui.theme.haven.HavenTheme

/**
 * HAVEN controls — buttons, icon buttons, toggles, segmented pills, chips
 * rows, stepper, fields (concept `.btn/.hbtn/.ibtn/.tog/.segwrap/.chip/
 * .stepper/.field/.search`).
 */

/** `.btn` — 48px (`.sm` 40px) rounded-14 button. */
enum class HavenButtonVariant { PRIMARY, SECONDARY, GHOST, DANGER }
enum class HavenButtonSize { DEFAULT, SMALL }

@Composable
fun HButton(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    variant: HavenButtonVariant = HavenButtonVariant.PRIMARY,
    size: HavenButtonSize = HavenButtonSize.DEFAULT,
    enabled: Boolean = true,
    icon: (@Composable () -> Unit)? = null,
    block: Boolean = false
) {
    val h = HavenTheme.colors
    val skin = HavenStyle.tokens
    // Outlined skin (Prompt Native `.btn`): transparent fill + 1dp border; only
    // the primary variant stays filled. The token decides, not the style name.
    val outlined = skin.strokes.control.visible
    val (bg, fg) = when (variant) {
        HavenButtonVariant.PRIMARY -> h.primary to h.onPrimary
        HavenButtonVariant.SECONDARY -> (if (outlined) Color.Transparent else h.surface2) to h.text
        HavenButtonVariant.GHOST -> Color.Transparent to h.text2
        HavenButtonVariant.DANGER -> (if (outlined) Color.Transparent else h.redTint) to h.red
    }
    val buttonStroke = when {
        variant == HavenButtonVariant.GHOST -> StrokeSpec.None
        else -> skin.strokes.control
    }
    val buttonStrokeColor = when (variant) {
        HavenButtonVariant.PRIMARY -> h.primary
        HavenButtonVariant.DANGER -> h.red
        else -> h.border
    }
    val buttonShape = RoundedCornerShape(
        if (size == HavenButtonSize.DEFAULT) HavenDim.rBtn else HavenDim.radius(ShapeRole.CONTROL, 12.dp)
    )
    val height = if (size == HavenButtonSize.DEFAULT) HavenDim.btnH else HavenDim.btnSmH
    val interaction = remember { MutableInteractionSource() }
    // keyboard focus must be visible; the custom button draws no ripple
    // (indication = null), so a focused control gets a contrasting inner ring.
    val focused by interaction.collectIsFocusedAsState()
    val focusRing = if (variant == HavenButtonVariant.PRIMARY) h.onPrimary else h.primary
    Row(
        modifier = modifier
            .then(if (block) Modifier.fillMaxWidth() else Modifier)
            .havenPressScale(interaction, enabled)
            // The height is a minimum, not a cap: a longer Persian label wraps
            // and the button grows while keeping the minimum touch target.
            .heightIn(min = height)
            .clip(buttonShape)
            .background(bg)
            .havenStroke(buttonStroke, buttonShape, buttonStrokeColor)
            .then(
                if (focused) Modifier.border(2.dp, focusRing, buttonShape) else Modifier
            )
            .clickable(
                enabled = enabled,
                interactionSource = interaction,
                indication = null,
                role = Role.Button,
                onClick = onClick
            )
            .padding(
                horizontal = if (size == HavenButtonSize.DEFAULT) 22.dp else 16.dp,
                vertical = 8.dp
            ),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(9.dp, Alignment.CenterHorizontally)
    ) {
        if (icon != null) icon()
        Text(
            text = label,
            style = if (size == HavenButtonSize.DEFAULT) {
                HavenType.body.copy(fontWeight = FontWeight.SemiBold)
            } else {
                HavenType.desc.copy(fontWeight = FontWeight.SemiBold, fontSize = androidx.compose.ui.unit.TextUnit(14f, androidx.compose.ui.unit.TextUnitType.Sp))
            },
            color = if (enabled) fg else fg.copy(alpha = 0.45f),
            textAlign = TextAlign.Center
        )
    }
}

/**
 * `.tbtn` — the text-only action (dialog dismiss, inline card actions).
 *
 * The M3 `TextButton` it replaces carried the stock 40dp pill padding and the
 * default M3 label style, which is exactly the chrome decision D6 removes:
 * in Prompt Native the label is mono/small-caps-like and sits on the same
 * baseline as the dialog's primary button; in Haven it keeps the existing
 * quiet primary label. Only the colour family changes — the height, touch
 * target, disabled alpha and press feedback are shared.
 */
@Composable
fun HTextButton(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    /** Error-coloured destructive label (delete actions). */
    danger: Boolean = false,
    /** Tighter padding for dense cards; still 36dp tall. */
    compact: Boolean = false,
    icon: (@Composable () -> Unit)? = null
) {
    val h = HavenTheme.colors
    val interaction = remember { MutableInteractionSource() }
    val fg = if (danger) h.red else h.primary
    Row(
        modifier = modifier
            .havenPressScale(interaction, enabled)
            .heightIn(min = if (compact) 36.dp else HavenDim.btnSmH)
            .clip(RoundedCornerShape(HavenDim.radius(ShapeRole.CONTROL, 8.dp)))
            .clickable(
                enabled = enabled,
                interactionSource = interaction,
                indication = null,
                role = Role.Button,
                onClick = onClick
            )
            .padding(
                horizontal = if (compact) 12.dp else 14.dp,
                vertical = if (compact) 4.dp else 8.dp
            ),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally)
    ) {
        if (icon != null) icon()
        Text(
            text = label,
            style = HavenType.desc.copy(
                fontWeight = FontWeight.SemiBold,
                fontSize = androidx.compose.ui.unit.TextUnit(14f, androidx.compose.ui.unit.TextUnitType.Sp)
            ),
            color = if (enabled) fg else fg.copy(alpha = 0.45f),
            textAlign = TextAlign.Center
        )
    }
}

/**
 * `.ck` — the checkbox. Prompt Native draws a 4dp square with a hairline;
 * Haven keeps its 6dp rounded filled box. The check glyph is the shared
 * `ic_haven_check` so both styles use the same mark.
 *
 * A null [onCheckedChange] is the row-owned variant: the box still exposes its
 * checked state to accessibility (the clipboard alias row is one Button that
 * toggles), but it never installs a second click handler that would fire the
 * change twice.
 */
@Composable
fun HCheckbox(
    checked: Boolean,
    onCheckedChange: ((Boolean) -> Unit)?,
    modifier: Modifier = Modifier,
    enabled: Boolean = true
) {
    val h = HavenTheme.colors
    val skin = HavenStyle.tokens
    val outlined = skin.strokes.control.visible
    val shape = RoundedCornerShape(HavenDim.radius(ShapeRole.CONTROL, 6.dp))
    val interaction = remember { MutableInteractionSource() }
    val base = modifier
        .havenPressScale(interaction, enabled)
        .size(20.dp)
        .clip(shape)
        .background(
            when {
                checked -> h.primary
                outlined -> Color.Transparent
                else -> h.surface2
            }
        )
        .havenStroke(
            if (outlined) skin.strokes.control else StrokeSpec.None,
            shape,
            if (checked) h.primary else h.border
        )
    val toggle = if (onCheckedChange != null) {
        base.toggleable(
            value = checked,
            enabled = enabled,
            role = Role.Checkbox,
            interactionSource = interaction,
            indication = null,
            onValueChange = onCheckedChange
        )
    } else {
        base.semantics {
            toggleableState = if (checked) ToggleableState.On else ToggleableState.Off
        }
    }
    Box(modifier = toggle, contentAlignment = Alignment.Center) {
        if (checked) {
            Icon(
                painter = painterResource(com.fem.linexa.R.drawable.ic_haven_check),
                contentDescription = null,
                tint = h.onPrimary,
                modifier = Modifier.size(14.dp)
            )
        }
    }
}

/** `.hbtn` — the 44px circular header action (concept `--ab`). */
@Composable
fun HIconCircle(
    iconRes: Int,
    contentDescription: String?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    accent: Boolean = false,
    enabled: Boolean = true,
    size: Int = 44
) {
    val h = HavenTheme.colors
    val skin = HavenStyle.tokens
    val outlined = skin.strokes.control.visible
    val bg = if (outlined) Color.Transparent else if (accent) h.tint else h.surface
    val fg = if (accent) h.primary else h.text2
    val buttonShape = havenShape(skin.shapes.iconButton)
    val interaction = remember { MutableInteractionSource() }
    // Back arrows are the one icon family whose meaning is "behind in reading
    // order"; they mirror in RTL. Close/search/check/settings do not. The
    // default auto-detects the two shipped back vectors so no call site can
    // forget the policy; a caller may opt in explicitly for a new one.
    val directional = iconRes == com.fem.linexa.R.drawable.ic_custom_arrow_back ||
        iconRes == com.fem.linexa.R.drawable.ic_haven_arrow_back
    Box(
        modifier = modifier
            .havenPressScale(interaction, enabled)
            .size(size.dp)
            .clip(buttonShape)
            .background(bg)
            .havenStroke(skin.strokes.control, buttonShape, if (accent) h.primary else h.border)
            .clickable(
                enabled = enabled,
                interactionSource = interaction,
                indication = null,
                onClick = onClick
            ),
        contentAlignment = Alignment.Center
    ) {
        Icon(
            painter = painterResource(iconRes),
            contentDescription = contentDescription,
            tint = if (enabled) fg else fg.copy(alpha = 0.4f),
            modifier = Modifier
                .size((size * 0.5f).dp)
                .then(if (directional) Modifier.mirrorInRtl() else Modifier)
        )
    }
}

/** `.ibtn` — the 34px (sm 28px) quiet icon button.
 *
 *  The regular variant's hit box is the project's 40dp compact touch target
 *  (HavenDim.ibtnHit) while its visual footprint stays 34dp — the button is
 *  transparent, so only the tappable area grows, never the row it sits in.
 *  The `small` variant keeps its own geometry: it lives inside dense pinned
 *  controls (the stepper pill, HavenDim.stepBtn) where a 40dp box would
 *  inflate the parent. */
@Composable
fun HIconGhost(
    iconRes: Int,
    contentDescription: String?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    tint: Color? = null,
    small: Boolean = false,
    enabled: Boolean = true
) {
    val h = HavenTheme.colors
    val interaction = remember { MutableInteractionSource() }
    // Only the two chevrons that mean a horizontal move are direction-bearing;
    // the minus/plus/close/settings/terminal glyphs are not.
    val directional = iconRes == com.fem.linexa.R.drawable.ic_haven_chevron_left ||
        iconRes == com.fem.linexa.R.drawable.ic_haven_chevron_right
    Box(
        modifier = modifier
            .havenPressScale(interaction, enabled)
            .size(if (small) HavenDim.ibtnSm else HavenDim.ibtnHit)
            .clip(havenShape(HavenStyle.tokens.shapes.iconButton))
            .clickable(
                enabled = enabled,
                interactionSource = interaction,
                indication = null,
                onClick = onClick
            ),
        contentAlignment = Alignment.Center
    ) {
        Icon(
            painter = painterResource(iconRes),
            contentDescription = contentDescription,
            tint = tint ?: h.muted,
            modifier = Modifier
                .size(if (small) 16.dp else 20.dp)
                .then(if (directional) Modifier.mirrorInRtl() else Modifier)
        )
    }
}

/**
 * Compatibility overload for call sites that still own an [ImageVector]
 * (desktop/VNC toolbar buttons). Renders the same ghost chip with the vector
 * icon instead of a resource id, so both icon sources share one interaction
 * and sizing contract.
 */
@Composable
fun HIconGhost(
    imageVector: ImageVector,
    contentDescription: String?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    tint: Color? = null,
    small: Boolean = false,
    enabled: Boolean = true
) {
    val h = HavenTheme.colors
    val interaction = remember { MutableInteractionSource() }
    Box(
        modifier = modifier
            .havenPressScale(interaction, enabled)
            .size(if (small) HavenDim.ibtnSm else HavenDim.ibtnHit)
            .clip(havenShape(HavenStyle.tokens.shapes.iconButton))
            .clickable(
                enabled = enabled,
                interactionSource = interaction,
                indication = null,
                onClick = onClick
            ),
        contentAlignment = Alignment.Center
    ) {
        Icon(
            imageVector = imageVector,
            contentDescription = contentDescription,
            tint = tint ?: h.muted,
            modifier = Modifier.size(if (small) 16.dp else 20.dp)
        )
    }
}

/** `.tog` — the 46×28 toggle. */
@Composable
fun HToggle(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true
) {
    val h = HavenTheme.colors
    val motions = LocalHavenMotions.current
    val skin = HavenStyle.tokens
    val isRtl = androidx.compose.ui.platform.LocalLayoutDirection.current ==
        androidx.compose.ui.unit.LayoutDirection.Rtl
    // Outlined skin (Prompt Native `.sw`): transparent track with an inset
    // ring, a square knob that turns primary when on. Geometry comes from the
    // control tokens, so Haven keeps its 46x28 pill with the 22dp knob.
    val outlined = skin.strokes.control.visible
    val trackShape = havenShape(skin.shapes.toggle)
    val knobShape = havenShape(skin.shapes.toggleThumb)
    val knob = skin.controls.toggleKnob
    val inset = skin.controls.toggleInset
    val travel = skin.controls.toggleW - knob - inset * 2
    val bg by androidx.compose.animation.animateColorAsState(
        targetValue = when {
            outlined -> if (checked) h.tint else Color.Transparent
            else -> if (checked) h.primary else h.surface2
        },
        animationSpec = motions.selection,
        label = "tog-bg"
    )
    val knobX by androidx.compose.animation.core.animateDpAsState(
        targetValue = if (checked) travel else 0.dp,
        animationSpec = motions.selectionSpec(),
        label = "tog-knob"
    )
    val knobTint = when {
        outlined -> if (checked) h.primary else h.muted
        else -> if (checked) h.onPrimary else Color.White
    }
    Box(
        modifier = modifier
            // The drawn track is 46x28, but the *interactive* box must stay at
            // least 48dp so the switch is reliably hittable; the track is
            // centered inside it and keeps its exact visual size.
            .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
            // A switch, not a button: Role.Switch + ToggleableState give
            // TalkBack/switch-access the on/off value, and the shared matcher
            // (`isToggleable`) sees exactly the features that have a switch.
            .toggleable(
                value = checked,
                enabled = enabled,
                role = Role.Switch,
                onValueChange = onCheckedChange
            ),
        contentAlignment = Alignment.Center
    ) {
        Box(
            modifier = Modifier
                .size(width = skin.controls.toggleW, height = skin.controls.toggleH)
                .clip(trackShape)
                .background(if (enabled) bg else bg.copy(alpha = 0.5f))
                .havenStroke(
                    if (outlined) skin.strokes.control else StrokeSpec.None,
                    trackShape,
                    if (checked) h.primary else h.border
                ),
            contentAlignment = Alignment.CenterStart
        ) {
            Box(
                modifier = Modifier
                    .padding(start = inset)
                    .offset(x = if (isRtl) -knobX else knobX)
                    .size(knob)
                    .clip(knobShape)
                    .background(knobTint)
            )
        }
    }
}

/** `.segwrap` — the pill segmented control.
 *
 *  The selected pill is one shared surface that SLIDES between options — the
 *  same indicator language as [HBottomNav] — instead of a per-option colour
 *  that fades in and out. Each cell keeps the design minimum height and a
 *  longer translation wraps to two lines; the row takes the tallest cell, so
 *  the indicator still spans the full control without clipping a label.
 */
@Composable
fun HSegmented(
    options: List<String>,
    selected: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
    mini: Boolean = false
) {
    val h = HavenTheme.colors
    val skin = HavenStyle.tokens
    val outlined = skin.strokes.control.visible
    val trackShape = havenShape(skin.shapes.segment)
    val thumbCorner = skin.shapes.segmentThumb
    val motions = LocalHavenMotions.current
    val selectedIndex by androidx.compose.animation.core.animateFloatAsState(
        targetValue = selected.coerceIn(0, (options.size - 1).coerceAtLeast(0)).toFloat(),
        animationSpec = motions.segmentSpec(),
        label = "seg-indicator"
    )
    Row(
        modifier = modifier
            .fillMaxWidth()
            // The row takes the tallest label's height. Each cell keeps the
            // familiar minimum pill height; a longer translation wraps to two
            // lines and the control grows instead of clipping. No fixed row
            // height is imposed, so intrinsic measurement can never undercount
            // a wrapped Persian label.
            .clip(trackShape)
            .background(if (outlined) Color.Transparent else h.surface2)
            .havenStroke(skin.strokes.control, trackShape, h.border)
            .padding(skin.controls.segInset)
            .segSelectionPill(options.size, selectedIndex, if (outlined) h.primary else h.surface, thumbCorner),
        verticalAlignment = Alignment.CenterVertically
    ) {
        options.forEachIndexed { index, option ->
            val isOn = index == selected
            val fg by androidx.compose.animation.animateColorAsState(
                targetValue = if (isOn) (if (outlined) h.onPrimary else h.text) else h.text2,
                animationSpec = motions.selection,
                label = "seg-fg"
            )
            Box(
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = if (mini) HavenDim.segMiniH else HavenDim.segH)
                    .clip(havenShape(thumbCorner))
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null
                    ) { onSelect(index) }
                    .semantics { this.selected = isOn },
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = option,
                    style = if (mini) HavenType.desc.copy(fontWeight = FontWeight.SemiBold) else HavenType.body.copy(fontWeight = FontWeight.SemiBold),
                    color = fg,
                    modifier = Modifier.padding(horizontal = 4.dp, vertical = 4.dp),
                    textAlign = TextAlign.Center,
                    maxLines = 2
                )
            }
        }
    }
}

/**
 * Draws the sliding segmented-control pill behind the labels. Draw-phase only:
 * the animated index is read inside [drawBehind], so sliding never re-composes
 * or re-measures the control.
 */
private fun Modifier.segSelectionPill(
    count: Int,
    index: Float,
    color: Color,
    corner: androidx.compose.foundation.shape.CornerSize
): Modifier = this.drawBehind {
    if (count <= 0) return@drawBehind
    val cell = size.width / count
    // The spring curve overshoots on purpose; at the two ends that would
    // carry the pill outside its track, so the travel is clamped to the
    // valid cell range while the interior still settles with a slight bounce.
    val travel = index.coerceIn(0f, (count - 1).toFloat())
    // Percent corners (Haven's 50 %) resolve against the control's height,
    // exactly the old `size.height / 2f`; Prompt Native's dp corners are fixed.
    val radius = corner.toPx(size, this)
    // The segmented Row is start-aligned; in RTL option 0 is physically right.
    val x = if (layoutDirection == androidx.compose.ui.unit.LayoutDirection.Rtl) {
        size.width - travel * cell - cell
    } else {
        travel * cell
    }
    drawRoundRect(
        color = color,
        topLeft = androidx.compose.ui.geometry.Offset(x, 0f),
        size = androidx.compose.ui.geometry.Size(cell, size.height),
        cornerRadius = androidx.compose.ui.geometry.CornerRadius(radius, radius)
    )
}

/** Horizontal `.chips` row with single-select convenience. */
@Composable
fun HChipRow(
    modifier: Modifier = Modifier,
    content: @Composable androidx.compose.foundation.layout.RowScope.() -> Unit
) {
    Row(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
        content = content
    )
}

/** `.stepper` — the mono −/value/+ control. */
@Composable
fun HStepper(
    value: Int,
    onIncrement: () -> Unit,
    onDecrement: () -> Unit,
    modifier: Modifier = Modifier,
    canIncrement: Boolean = true,
    canDecrement: Boolean = true,
    valueLabel: String = value.toString(),
    //  accessibility: the two ± icons are glyph buttons, so TalkBack must
    // be told what they do. Null keeps the existing decorative-only behaviour
    // for callers (e.g. the terminal font sheet) that label the control by
    // their surrounding row.
    decrementContentDescription: String? = null,
    incrementContentDescription: String? = null
) {
    val h = HavenTheme.colors
    Row(
        modifier = modifier
            .clip(havenShape(HavenStyle.tokens.shapes.segment))
            .background(if (HavenStyle.tokens.strokes.control.visible) Color.Transparent else h.surface2)
            .havenStroke(HavenStyle.tokens.strokes.control, havenShape(HavenStyle.tokens.shapes.segment), h.border)
            .padding(4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        HIconGhost(
            iconRes = com.fem.linexa.R.drawable.ic_haven_minus,
            contentDescription = decrementContentDescription,
            onClick = onDecrement,
            enabled = canDecrement,
            small = true,
            tint = if (canDecrement) h.text2 else h.text2.copy(alpha = 0.4f)
        )
        Text(
            text = valueLabel,
            style = HavenType.body.copy(
                fontFamily = HavenType.mono,
                fontWeight = FontWeight.SemiBold
            ),
            color = h.text,
            modifier = Modifier
                .width(62.dp)
                .padding(horizontal = 4.dp),
            textAlign = TextAlign.Center,
            maxLines = 1
        )
        HIconGhost(
            iconRes = com.fem.linexa.R.drawable.ic_custom_add,
            contentDescription = incrementContentDescription,
            onClick = onIncrement,
            enabled = canIncrement,
            small = true,
            tint = if (canIncrement) h.text2 else h.text2.copy(alpha = 0.4f)
        )
    }
}

/** `.field` — the 50px rounded-14 input. */
@Composable
fun HField(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    placeholder: String = "",
    mono: Boolean = false,
    singleLine: Boolean = true,
    keyboardOptions: androidx.compose.foundation.text.KeyboardOptions = androidx.compose.foundation.text.KeyboardOptions.Default,
    keyboardActions: KeyboardActions = KeyboardActions.Default,
    visualTransformation: VisualTransformation = VisualTransformation.None,
    label: String? = null,
    isError: Boolean = false,
    supportingText: String? = null,
    /** Raised for multi-line values (one argument per line); default is the 50px field. */
    height: androidx.compose.ui.unit.Dp = HavenDim.fieldH,
    /** Attaches a requester to the text target itself, not the label column. */
    focusRequester: FocusRequester? = null
) {
    val h = HavenTheme.colors
    Column(modifier = modifier) {
        if (!label.isNullOrEmpty()) {
            Text(
                text = label,
                style = HavenType.small,
                color = if (isError) h.red else h.text2,
                modifier = Modifier.padding(bottom = 4.dp)
            )
        }
        BasicTextField(
            value = value,
            onValueChange = onValueChange,
            singleLine = singleLine,
            textStyle = (if (mono) HavenType.mono12 else HavenType.body).copy(color = h.text),
            keyboardOptions = keyboardOptions,
            keyboardActions = keyboardActions,
            visualTransformation = visualTransformation,
            cursorBrush = androidx.compose.ui.graphics.SolidColor(h.primary),
            modifier = Modifier
                .fillMaxWidth()
                .height(height)
                .then(if (focusRequester != null) Modifier.focusRequester(focusRequester) else Modifier)
                .clip(RoundedCornerShape(HavenDim.rField))
                .background(if (HavenStyle.tokens.strokes.control.visible) Color.Transparent else h.surface2)
                .havenStroke(HavenStyle.tokens.strokes.control, RoundedCornerShape(HavenDim.rField), if (isError) h.red else h.border)
                .padding(horizontal = 16.dp),
            decorationBox = { inner ->
                Box(contentAlignment = Alignment.CenterStart) {
                    if (value.isEmpty() && placeholder.isNotEmpty()) {
                        Text(
                            text = placeholder,
                            style = if (mono) HavenType.mono12 else HavenType.body,
                            color = h.muted,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    inner()
                }
            }
        )
        if (!supportingText.isNullOrEmpty()) {
            Text(
                text = supportingText,
                style = HavenType.small,
                color = if (isError) h.red else h.text2,
                modifier = Modifier.padding(top = 4.dp)
            )
        }
    }
}

/** `.search` — the field with a leading magnifier. */
@Composable
fun HSearchField(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    placeholder: String = ""
) {
    val h = HavenTheme.colors
    Box(modifier = modifier) {
        BasicTextField(
            value = value,
            onValueChange = onValueChange,
            singleLine = true,
            textStyle = HavenType.body.copy(color = h.text),
            cursorBrush = androidx.compose.ui.graphics.SolidColor(h.primary),
            modifier = Modifier
                .fillMaxWidth()
                .height(HavenDim.searchH)
                .clip(RoundedCornerShape(HavenDim.rField))
                .background(if (HavenStyle.tokens.strokes.control.visible) Color.Transparent else h.surface2)
                .havenStroke(HavenStyle.tokens.strokes.control, RoundedCornerShape(HavenDim.rField), h.border)
                .padding(start = 44.dp, end = 16.dp),
            decorationBox = { inner ->
                Box(contentAlignment = Alignment.CenterStart) {
                    if (value.isEmpty() && placeholder.isNotEmpty()) {
                        Text(
                            text = placeholder,
                            style = HavenType.body,
                            color = h.muted,
                            maxLines = 1
                        )
                    }
                    inner()
                }
            }
        )
        Icon(
            painter = painterResource(com.fem.linexa.R.drawable.ic_haven_search),
            contentDescription = null,
            tint = h.muted,
            modifier = Modifier
                .align(Alignment.CenterStart)
                .padding(start = 15.dp)
                .size(18.dp)
        )
    }
}
