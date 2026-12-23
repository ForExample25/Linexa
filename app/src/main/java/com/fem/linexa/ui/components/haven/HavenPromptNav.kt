package com.fem.linexa.ui.components.haven

import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.fem.linexa.R
import com.fem.linexa.ui.theme.haven.HavenDim
import com.fem.linexa.ui.theme.haven.HavenTheme
import com.fem.linexa.ui.theme.haven.HavenType

/**
 * Prompt Native navigation chrome (phase P4, decision D1).
 *
 * As of 2026-12 this is a **tab strip** with the same footprint as the Haven
 * bottom bar: a 34dp icon slot holding a 22dp icon over a 12sp semibold label,
 * 8dp above the icon and 14dp below the label, with a 2dp primary line on the
 * active tab. Each destination occupies an equal third of the row, so no label
 * is crowded to one edge with dead space at the other.
 *
 * The 50dp command bar (`linexa <ctx> ❯ …`) that used to sit underneath is
 * **retired**: the same three destinations are one tap away in the strip, and
 * the bar made every screen pay for a second, competing chrome. The palette's
 * pure parser ([CommandPalette]), its result type and its host contract
 * ([CommandHost], [WorkspaceArea], [CommandFilterEffect]) are kept — they are
 * unit-tested, they are the only vocabulary the product ever agreed on for
 * "type a destination", and a future command surface should reuse them instead
 * of inventing a second one. Nothing in the chrome renders an input field now.
 *
 * The three call sites and [HavenDestination] are unchanged; [HBottomNav]
 * delegates here when the active style's nav kind asks for it. The concept's
 * window-mode status panel is out of scope (matrix).
 *
 * Layout direction: the app chrome follows the app's own direction policy
 * (`MainActivity`), and the strip is built from weighted cells, so LTR and RTL
 * both fill the row evenly.
 */

/** What a line typed into the command bar means. Pure data — see [CommandPalette.parse]. */
sealed interface PaletteResult {
    data object Empty : PaletteResult
    data class Navigate(val destination: HavenDestination) : PaletteResult
    data class SetDarkTheme(val dark: Boolean) : PaletteResult
    /**
     * `files` / `pkg` / `term`: workspace-scoped verbs. The bar routes them
     * through [CommandHost.onOpenWorkspaceArea] when a workspace exists and
     * shows the "open a workspace first" hint otherwise.
     */
    data class NeedsWorkspace(val verb: String) : PaletteResult
    data object Help : PaletteResult
    data class UnknownArguments(val input: String) : PaletteResult
    /** Any text that is not a verb filters the current screen's list. */
    data class Filter(val text: String) : PaletteResult
}

/**
 * The existing workspace destination a workspace-scoped command verb opens.
 *
 * These are the same actions the workspace screen already exposes; the bar
 * only chooses one and asks the host to navigate there. Nothing in this enum
 * executes a command, starts a process, or reaches the terminal engine.
 */
enum class WorkspaceArea(val verb: String) {
    FILES("files"),
    PACKAGES("pkg"),
    TERMINAL("term");

    companion object {
        fun fromVerb(value: String?): WorkspaceArea? =
            entries.firstOrNull { it.verb == value?.lowercase() }
    }
}

object CommandPalette {
    /** The fixed prompt word (`linexa`). */
    const val PROMPT = "linexa"

    /** Context word shown after the prompt: the current destination. */
    fun contextWord(destination: HavenDestination): String = when (destination) {
        HavenDestination.WORKSPACES -> "ws"
        HavenDestination.ACTIVITY -> "act"
        HavenDestination.SETTINGS -> "cfg"
    }

    fun parse(raw: String): PaletteResult {
        val input = raw.trim()
        if (input.isEmpty()) return PaletteResult.Empty
        val tokens = input.split(Regex("\\s+"))
        val verb = tokens[0].lowercase()
        if (tokens.size == 1) {
            when (verb) {
                "ws" -> return PaletteResult.Navigate(HavenDestination.WORKSPACES)
                "act" -> return PaletteResult.Navigate(HavenDestination.ACTIVITY)
                "cfg", "set" -> return PaletteResult.Navigate(HavenDestination.SETTINGS)
                "files", "pkg", "term" -> return PaletteResult.NeedsWorkspace(verb)
                "help" -> return PaletteResult.Help
            }
        }
        if (verb == "theme") {
            return when (tokens.getOrNull(1)?.lowercase()) {
                "dark" -> if (tokens.size == 2) PaletteResult.SetDarkTheme(true) else PaletteResult.UnknownArguments(input)
                "light" -> if (tokens.size == 2) PaletteResult.SetDarkTheme(false) else PaletteResult.UnknownArguments(input)
                else -> PaletteResult.UnknownArguments(input)
            }
        }
        return PaletteResult.Filter(input)
    }
}

/**
 * The one place a screen could receive the retired command bar's filter text.
 * A screen that owns a search/filter state still calls [CommandFilterEffect];
 * a future command surface forwards typed text into that existing state
 * instead of keeping its own. With the bar gone the consumer is registered but
 * never invoked — the wiring is kept so that adding an input back is a
 * one-call change, not a re-plumb.
 */
class CommandFilter {
    internal var consumer: ((String) -> Unit)? by mutableStateOf<((String) -> Unit)?>(null)
    val hasConsumer: Boolean get() = consumer != null
}

@Composable
fun CommandFilterEffect(onFilter: (String) -> Unit) {
    val filter = LocalCommandHost.current.filter
    DisposableEffect(filter, onFilter) {
        filter.consumer = onFilter
        onDispose { if (filter.consumer === onFilter) filter.consumer = null }
    }
}

/**
 * Services a command surface may use. Provided once at the root; defaults are
 * inert. Retained after the command bar's retirement so the palette contract
 * (and its tests) keep one owner.
 */
@Immutable
class CommandHost(
    val onDarkTheme: (Boolean) -> Unit = {},
    /**
     * Workspace a `files` / `pkg` / `term` verb opens: the running workspace
     * when there is one, otherwise the newest launchable one. Null means no
     * workspace exists.
     */
    val workspaceId: String? = null,
    /**
     * Opens [area] through the existing workspace navigation. It must not
     * touch the terminal engine or execute a command.
     */
    val onOpenWorkspaceArea: (workspaceId: String, area: WorkspaceArea) -> Unit = { _, _ -> },
    val filter: CommandFilter = CommandFilter()
)

val LocalCommandHost = staticCompositionLocalOf { CommandHost() }

@Composable
internal fun PromptNativeNav(
    selected: HavenDestination,
    onSelect: (HavenDestination) -> Unit,
    modifier: Modifier = Modifier,
    workspaceCount: Int? = null,
    enabled: Boolean = true
) {
    val h = HavenTheme.colors
    val items = navItems(workspaceCount)

    // 2026-12: the command bar (`linexa ws ❯ type: help`) is retired. It was a
    // navigation palette at the bottom of every screen, and the tab strip above
    // it already exposes the same three destinations. The palette's pure parser
    // and host contract stay in this file (and keep their JVM tests) so a future
    // entry point — a real command surface, a deep link — has one place to plug
    // into; nothing in the chrome renders them now.
    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(h.surface)
            .drawBehind {
                val stroke = HavenDim.hairline.toPx()
                drawRect(
                    color = h.border,
                    topLeft = androidx.compose.ui.geometry.Offset.Zero,
                    size = androidx.compose.ui.geometry.Size(size.width, stroke)
                )
            }
            // The strip is the bottom-most chrome now, so it owns the inset the
            // command bar used to absorb.
            .navigationBarsPadding()
            .then(if (enabled) Modifier else Modifier.clearAndSetSemantics { })
    ) {
        // ── Tab strip ──
        // Equal thirds: every destination gets the same cell, so the row never
        // crowds the labels to one edge and leaves dead space at the other. The
        // cell geometry mirrors HBottomNav (10dp side margins, 8dp above the
        // 34dp icon slot, 4dp gap, 12sp semibold label, 14dp below the label).
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 10.dp, end = 10.dp)
        ) {
            items.forEach { item ->
                val isOn = item.destination == selected
                val label = stringResource(item.labelRes)
                val source = remember { MutableInteractionSource() }
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .selectable(
                            selected = isOn,
                            interactionSource = source,
                            indication = null,
                            enabled = enabled,
                            role = Role.Tab,
                            onClick = { onSelect(item.destination) }
                        )
                        .drawBehind {
                            if (isOn) {
                                val line = 2.dp.toPx()
                                val inset = 8.dp.toPx()
                                drawRect(
                                    color = h.primary,
                                    topLeft = androidx.compose.ui.geometry.Offset(inset, 0f),
                                    size = androidx.compose.ui.geometry.Size(
                                        (size.width - inset * 2f).coerceAtLeast(0f),
                                        line
                                    )
                                )
                            }
                        }
                        .padding(top = 8.dp, bottom = 14.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(34.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            painter = painterResource(item.iconRes),
                            contentDescription = null,
                            tint = if (isOn) h.primary else h.muted,
                            modifier = Modifier.size(22.dp)
                        )
                    }
                    Text(
                        text = label,
                        style = HavenType.navLabel.copy(
                            fontSize = androidx.compose.ui.unit.TextUnit(12f, androidx.compose.ui.unit.TextUnitType.Sp),
                            fontWeight = FontWeight.SemiBold
                        ),
                        color = if (isOn) h.primary else h.muted,
                        textAlign = TextAlign.Center,
                        maxLines = 2,
                        // A long translation ellipsizes inside its own third
                        // instead of pushing the neighbouring tabs.
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
    }
}
