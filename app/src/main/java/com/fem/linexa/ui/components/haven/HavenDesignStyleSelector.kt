package com.fem.linexa.ui.components.haven

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.unit.dp
import com.fem.linexa.R
import com.fem.linexa.domain.settings.ColorTheme
import com.fem.linexa.domain.settings.DesignStyle
import com.fem.linexa.ui.theme.haven.DesignTokens
import com.fem.linexa.ui.theme.haven.HavenColors
import com.fem.linexa.ui.theme.haven.HavenDim
import com.fem.linexa.ui.theme.haven.HavenTheme
import com.fem.linexa.ui.theme.haven.HavenType
import com.fem.linexa.ui.theme.haven.NavKind
import com.fem.linexa.ui.theme.haven.paletteFor

/**
 * Settings → Appearance → **Design style** (phase P7).
 *
 * Two selectable cards. Each shows a Compose-drawn miniature rendered from
 * *that style's own* tokens and palette ([DesignTokens.of] / [paletteFor]),
 * independent of the style that is currently active, so the choice is shown
 * as it will look. Selecting calls [onSelect] only; the whole app restyles
 * through one recomposition (no recreate).
 */
@Composable
fun HDesignStyleSelector(
    selected: DesignStyle,
    colorTheme: ColorTheme,
    onSelect: (DesignStyle) -> Unit,
    modifier: Modifier = Modifier
) {
    val h = HavenTheme.colors
    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(
            text = stringResource(R.string.design_style_title),
            style = HavenType.body.copy(fontWeight = androidx.compose.ui.text.font.FontWeight.Medium),
            color = h.text
        )
        Text(
            text = stringResource(R.string.design_style_desc),
            style = HavenType.desc,
            color = h.text2
        )
        // Default first (Prompt Native), then Haven Evolved.
        listOf(DesignStyle.PROMPT_NATIVE, DesignStyle.HAVEN_EVOLVED).forEach { style ->
            DesignStyleCard(
                style = style,
                colorTheme = colorTheme,
                isSelected = style == selected,
                onClick = { onSelect(style) }
            )
        }
    }
}

@Composable
private fun DesignStyleCard(
    style: DesignStyle,
    colorTheme: ColorTheme,
    isSelected: Boolean,
    onClick: () -> Unit
) {
    val h = HavenTheme.colors
    val name = stringResource(
        if (style == DesignStyle.PROMPT_NATIVE) R.string.design_style_prompt_native_name
        else R.string.design_style_haven_name
    )
    val version = stringResource(
        if (style == DesignStyle.PROMPT_NATIVE) R.string.design_style_prompt_native_version
        else R.string.design_style_haven_version
    )
    val description = stringResource(
        if (style == DesignStyle.PROMPT_NATIVE) R.string.design_style_prompt_native_desc
        else R.string.design_style_haven_desc
    )
    // The selector chrome itself uses the ACTIVE style's radius; the
    // miniature inside uses the CARD'S style.
    val shape = RoundedCornerShape(HavenDim.rCard)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .border(
                width = if (isSelected) 2.dp else 1.dp,
                color = if (isSelected) h.primary else h.border,
                shape = shape
            )
            .selectable(selected = isSelected, role = Role.RadioButton, onClick = onClick)
            .semantics { this.selected = isSelected }
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        StyleMiniature(style = style, colorTheme = colorTheme, modifier = Modifier.fillMaxWidth().height(112.dp))
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Column(modifier = Modifier.weight(1f)) {
                Text(text = name, style = HavenType.rowTitle, color = h.text)
                Text(text = version, style = HavenType.small, color = h.muted)
                Text(
                    text = description,
                    style = HavenType.desc,
                    color = h.text2,
                    modifier = Modifier.padding(top = 3.dp)
                )
            }
            if (isSelected) {
                // Decorative: the selected state is carried by `semantics { selected }`.
                Icon(
                    painter = painterResource(R.drawable.ic_haven_check),
                    contentDescription = null,
                    tint = h.primary,
                    modifier = Modifier.size(20.dp)
                )
            }
        }
    }
}

/** Draws a tiny page in [style]: header, card, switch, rail and that style's navigation chrome. */
@Composable
private fun StyleMiniature(style: DesignStyle, colorTheme: ColorTheme, modifier: Modifier = Modifier) {
    val dark = HavenTheme.colors.isDark
    val tokens = DesignTokens.of(style)
    val p = HavenColors.paletteFor(style, dark, colorTheme)
    Canvas(modifier = modifier.clip(RoundedCornerShape(6.dp)).background(p.bg)) {
        val w = size.width
        val gx = 10.dp.toPx() * (tokens.spacing.screenH.value / 20f).coerceAtLeast(0.8f)
        // Header: a title bar, with the `#` marker for prefixed styles.
        var y = 10.dp.toPx()
        if (tokens.type.headingPrefix.isNotEmpty()) {
            drawRect(p.primary, Offset(gx, y), Size(6.dp.toPx(), 8.dp.toPx()))
            drawRect(p.text, Offset(gx + 10.dp.toPx(), y), Size(w * 0.30f, 8.dp.toPx()))
        } else {
            drawRoundRect(p.text, Offset(gx, y), Size(w * 0.34f, 8.dp.toPx()), CornerRadius(4.dp.toPx()))
        }
        y += 18.dp.toPx()

        // Card.
        val cardH = 38.dp.toPx()
        val cardRadius = minOf(tokens.shapes.card, 12.dp).toPx()
        val cardTopLeft = Offset(gx, y)
        val cardSize = Size(w - gx * 2, cardH)
        if (!tokens.strokes.transparentSurfaces) {
            drawRoundRect(p.surface, cardTopLeft, cardSize, CornerRadius(cardRadius))
        }
        strokeRound(tokens.strokes.card.visible, tokens.strokes.card.dashed, p.border, cardTopLeft, cardSize, cardRadius)
        drawRoundRect(p.text2, Offset(gx + 8.dp.toPx(), y + 8.dp.toPx()), Size(w * 0.40f, 5.dp.toPx()), CornerRadius(2.dp.toPx()))
        drawRoundRect(p.muted, Offset(gx + 8.dp.toPx(), y + 18.dp.toPx()), Size(w * 0.26f, 4.dp.toPx()), CornerRadius(2.dp.toPx()))
        // Switch (on) at the card's end.
        val toggleW = 22.dp.toPx()
        val toggleH = 12.dp.toPx()
        val tx = gx + cardSize.width - toggleW - 8.dp.toPx()
        val ty = y + (cardH - toggleH) / 2f
        val trackRadius = if (tokens.shapes.toggle.toPx(Size(toggleW, toggleH), this) >= toggleH / 2f) toggleH / 2f else 2.dp.toPx()
        if (tokens.strokes.control.visible) {
            drawRoundRect(p.tint, Offset(tx, ty), Size(toggleW, toggleH), CornerRadius(trackRadius))
            strokeRound(true, false, p.primary, Offset(tx, ty), Size(toggleW, toggleH), trackRadius)
            drawRect(p.primary, Offset(tx + toggleW - 9.dp.toPx(), ty + 2.dp.toPx()), Size(7.dp.toPx(), 8.dp.toPx()))
        } else {
            drawRoundRect(p.primary, Offset(tx, ty), Size(toggleW, toggleH), CornerRadius(trackRadius))
            drawCircle(p.onPrimary, 4.5.dp.toPx(), Offset(tx + toggleW - 6.5.dp.toPx(), ty + toggleH / 2f))
        }
        y += cardH + 8.dp.toPx()

        // Progress rail (blocks or rounded).
        val railH = if (tokens.controls.blockBars) 6.dp.toPx() else 4.dp.toPx()
        val railW = w - gx * 2
        if (tokens.controls.blockBars) {
            var x = gx
            val on = 4.dp.toPx(); val step = 6.dp.toPx()
            while (x < gx + railW) {
                val seg = minOf(on, gx + railW - x)
                drawRect(if (x < gx + railW * 0.6f) p.primary else p.surface3, Offset(x, y), Size(seg, railH))
                x += step
            }
        } else {
            drawRoundRect(p.surface2, Offset(gx, y), Size(railW, railH), CornerRadius(railH / 2f))
            drawRoundRect(p.primary, Offset(gx, y), Size(railW * 0.6f, railH), CornerRadius(railH / 2f))
        }

        // Navigation chrome of that style, pinned to the bottom edge.
        when (tokens.nav) {
            NavKind.BOTTOM_PILL_BAR -> {
                val barH = 20.dp.toPx()
                drawRect(p.bg, Offset(0f, size.height - barH), Size(w, barH))
                val cell = w / 3f
                drawRoundRect(
                    p.tint,
                    Offset(cell + 6.dp.toPx(), size.height - barH + 3.dp.toPx()),
                    Size(cell - 12.dp.toPx(), barH - 6.dp.toPx()),
                    CornerRadius(7.dp.toPx())
                )
            }
            NavKind.TAB_STRIP_COMMAND_BAR -> {
                val cmdH = 14.dp.toPx()
                val tabH = 12.dp.toPx()
                drawRect(p.term, Offset(0f, size.height - cmdH), Size(w, cmdH))
                drawRect(p.primary.copy(alpha = 0.5f), Offset(0f, size.height - cmdH), Size(w, 1.dp.toPx()))
                drawRect(p.surface, Offset(0f, size.height - cmdH - tabH), Size(w, tabH))
                drawRect(p.primary, Offset(8.dp.toPx(), size.height - cmdH - tabH), Size(w * 0.18f, 2.dp.toPx()))
                drawRect(p.termPrompt, Offset(8.dp.toPx(), size.height - cmdH + 5.dp.toPx()), Size(w * 0.12f, 3.dp.toPx()))
            }
        }
    }
}

private fun DrawScope.strokeRound(
    visible: Boolean,
    dashed: Boolean,
    color: androidx.compose.ui.graphics.Color,
    topLeft: Offset,
    size: Size,
    radius: Float
) {
    if (!visible) return
    drawRoundRect(
        color = color,
        topLeft = topLeft,
        size = size,
        cornerRadius = CornerRadius(radius),
        style = Stroke(
            width = 1.dp.toPx(),
            pathEffect = if (dashed) PathEffect.dashPathEffect(floatArrayOf(3.dp.toPx(), 3.dp.toPx())) else null
        )
    )
}

