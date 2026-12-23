package com.fem.linexa.ui.components.haven

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Shape
import com.fem.linexa.ui.theme.haven.HavenStyle

/**
 * Decision D6 — raw Material 3 widgets that live outside the Haven primitives.
 *
 * Shapes that Material reads from `MaterialTheme.shapes` (dialogs, cards,
 * text fields, filter chips) already follow the style through
 * `appShapesFor(tokens)`. The widgets below ignore that scale (their default
 * shape is a fixed pill), so call sites route through these helpers instead.
 * Haven keeps the stock widget, so its output is unchanged.
 */

/** Shape for `Button` / `TextButton` / `OutlinedButton`: stock pill in Haven, token radius otherwise. */
@Composable
fun m3ButtonShape(): Shape {
    val tokens = HavenStyle.tokens
    return if (tokens.shapes.materialPillControls) ButtonDefaults.shape else RoundedCornerShape(tokens.shapes.button)
}

/**
 * Selection chip used by the settings panels: stock M3 `FilterChip` in Haven,
 * the style's own [HChip] otherwise (Prompt Native draws `[ label ]` and no
 * selected fill). Haven's output is unchanged (D5).
 */
@Composable
fun HFilterChip(
    selected: Boolean,
    onClick: () -> Unit,
    label: String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true
) {
    if (HavenStyle.tokens.shapes.materialPillControls) {
        FilterChip(
            selected = selected,
            onClick = onClick,
            label = { Text(label) },
            modifier = modifier,
            enabled = enabled
        )
    } else {
        HChip(
            label = label,
            selected = selected,
            modifier = modifier,
            enabled = enabled,
            onClick = onClick
        )
    }
}

/** Switch used by the settings panels: stock M3 switch in Haven, [HToggle] otherwise. */
@Composable
fun HSwitch(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true
) {
    if (HavenStyle.tokens.shapes.materialPillControls) {
        Switch(checked = checked, onCheckedChange = onCheckedChange, modifier = modifier, enabled = enabled)
    } else {
        HToggle(checked = checked, onCheckedChange = onCheckedChange, modifier = modifier, enabled = enabled)
    }
}
