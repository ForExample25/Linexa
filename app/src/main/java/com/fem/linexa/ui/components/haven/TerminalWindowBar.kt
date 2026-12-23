package com.fem.linexa.ui.components.haven

import android.app.Activity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import com.fem.linexa.R
import com.fem.linexa.core.i18n.findActivity
import com.fem.linexa.ui.theme.haven.HavenDim
import com.fem.linexa.ui.theme.haven.HavenTheme
import com.fem.linexa.ui.theme.haven.HavenType

/**
 * The shared terminal window bar:
 *
 * ```text
 *   ( − )            T1 · ubuntu-22-04            ( □ ) ( × )
 * ```
 *
 * Always dark (the terminal surface is dark in both app themes), with neutral
 * grey discs and light glyphs rather than the semantic window-control accents.
 * The title is a centred mono identity line: the workspace host derives it from
 * the window's compact label plus the workspace name; the single-session home
 * host passes its own label.
 *
 * The square ([onOverview]) is optional on purpose. The workspace desktop has
 * multiple sessions and shows it; the home management terminal has exactly one
 * session and omits it, so its right side is [actions] followed by Close.
 *
 * Controls come from the shared [HavenWindowControl] family (48dp targets,
 * TalkBack labels, hover/pressed/focus states, RTL mirroring); this composable
 * only owns the bar's surface, height and title layout.
 *
 * @param title centred identity line, already assembled by the caller.
 * @param titleStateDescription optional live state announced with the title
 *   (Running, Exited, …). The screenshot-style bar has no visual status dot, so
 *   TalkBack still gets the state here.
 * @param onMinimize hides the surface. Nothing it owns is stopped — the pty and
 *   its scrollback keep running.
 * @param onOverview opens the session overview. Null removes the square
 *   entirely (the home terminal has no multi-session).
 * @param overviewCount open-terminal count folded into the square's label and
 *   corner badge.
 * @param onClose closes this terminal surface. Null omits the X (the workspace
 *   desktop is idle, so there is no window to close). The caller owns the
 *   confirmation policy.
 * @param applyStatusBarPadding true for full-screen overlays; false when the bar
 *   already sits inside the screen's inset-aware content.
 * @param actions optional trailing actions placed before the window controls
 *   (the home terminal's keyboard and menu).
 */
@Composable
fun TerminalWindowBar(
    title: String,
    onMinimize: () -> Unit,
    modifier: Modifier = Modifier,
    titleStateDescription: String? = null,
    onOverview: (() -> Unit)? = null,
    overviewCount: Int = 0,
    onClose: (() -> Unit)? = null,
    applyStatusBarPadding: Boolean = false,
    actions: (@Composable RowScope.() -> Unit)? = null
) {
    val h = HavenTheme.colors
    val stateText = titleStateDescription
    // Only the full-screen hosts paint behind the system status bar; the
    // workspace bar already sits inside the screen's inset-aware content.
    if (applyStatusBarPadding) DarkStatusBarIcons()
    Row(
        modifier = modifier
            .fillMaxWidth()
            .background(h.term)
            .then(if (applyStatusBarPadding) Modifier.statusBarsPadding() else Modifier)
            .height(HavenDim.termWindowBarH)
            .drawBehind {
                // A hairline keeps the bar readable as chrome without lightening
                // the terminal surface itself.
                val stroke = HavenDim.hairline.toPx()
                drawLine(
                    color = h.termText.copy(alpha = 0.08f),
                    start = Offset(0f, size.height - stroke / 2f),
                    end = Offset(size.width, size.height - stroke / 2f),
                    strokeWidth = stroke
                )
            }
            .padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        HavenWindowControl(
            type = WindowControlType.Minimize,
            contentDescription = stringResource(R.string.terminal_window_minimize),
            onClick = onMinimize,
            neutral = true,
            circular = true,
            onDarkSurface = true
        )
        Text(
            text = title,
            style = HavenType.descMono.copy(fontSize = 12.sp, fontWeight = FontWeight.Medium),
            color = h.termText.copy(alpha = 0.82f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
            modifier = Modifier
                .weight(1f)
                .padding(horizontal = 4.dp)
                .then(
                    if (stateText != null) {
                        Modifier.semantics { stateDescription = stateText }
                    } else {
                        Modifier
                    }
                )
        )
        actions?.invoke(this)
        if (onOverview != null) {
            val overviewLabel = stringResource(R.string.terminals_recent_title)
            HavenWindowControl(
                type = WindowControlType.Overview,
                contentDescription = if (overviewCount > 0) {
                    stringResource(
                        R.string.terminal_overview_a11y_count,
                        overviewLabel,
                        overviewCount
                    )
                } else {
                    overviewLabel
                },
                onClick = onOverview,
                badge = overviewCount,
                neutral = true,
                circular = true,
                onDarkSurface = true
            )
        }
        if (onClose != null) {
            HavenWindowControl(
                type = WindowControlType.Close,
                contentDescription = stringResource(R.string.terminal_window_close),
                onClick = onClose,
                neutral = true,
                circular = true,
                onDarkSurface = true
            )
        }
    }
}

/**
 * The shared soft-keyboard toggle used by both terminal hosts.
 *
 * The glyph is the keyboard icon: the control toggles the terminal's soft
 * keyboard. A single tap shows the IME when it is down and hides it when it is
 * up; hiding also clears focus so a mouse-reporting terminal cannot immediately
 * re-open it. TalkBack gets both the action ("Show/Hide keyboard") and the
 * current state ("Keyboard shown/hidden").
 */
@Composable
fun TerminalImeControl(
    onShowKeyboard: () -> Unit,
    modifier: Modifier = Modifier,
    tint: Color? = null,
    enabled: Boolean = true
) {
    val density = LocalDensity.current
    val keyboard = LocalSoftwareKeyboardController.current
    val focusManager = LocalFocusManager.current
    // The IME inset is the real visibility signal: it follows the system back
    // gesture, a hardware keyboard, and the terminal view's own input
    // connection, not just this button's last tap.
    val imeVisible = WindowInsets.ime.getBottom(density) > 0
    val actionLabel = stringResource(
        if (imeVisible) R.string.terminal_ime_hide else R.string.terminal_ime_show
    )
    val stateLabel = stringResource(
        if (imeVisible) R.string.terminal_ime_shown else R.string.terminal_ime_hidden
    )
    HIconGhost(
        iconRes = R.drawable.ic_haven_keyboard,
        contentDescription = actionLabel,
        onClick = {
            if (imeVisible) {
                focusManager.clearFocus(force = true)
                keyboard?.hide()
            } else {
                onShowKeyboard()
            }
        },
        modifier = modifier.semantics(mergeDescendants = true) {
            stateDescription = stateLabel
        },
        tint = tint,
        enabled = enabled
    )
}

/**
 * Keeps the system status-bar icons legible on the always-dark bar.
 *
 * `Theme.kt` requests dark status icons (`isAppearanceLightStatusBars = true`)
 * in the light app theme. A full-screen host paints this bar's dark surface
 * behind the status bar, so those icons would disappear. While the bar is
 * composed we force light icons and restore the theme's choice when it leaves.
 *
 * The effect is keyed on the theme so a live theme switch re-captures the value
 * to restore, and the [SideEffect] re-asserts light icons after every
 * composition in the same pass — `Theme.kt` also uses a [SideEffect], and this
 * one is composed deeper, so it runs later and wins.
 */
@Composable
private fun DarkStatusBarIcons() {
    val view = LocalView.current
    val themeIsDark = HavenTheme.colors.isDark
    if (view.isInEditMode) return
    val activity = view.context.findActivity() ?: return
    // Theme.kt's contract: light icons in the dark theme, dark icons in the
    // light theme.
    val themeIconsAreLight = themeIsDark

    DisposableEffect(activity, view, themeIconsAreLight) {
        val controller = WindowCompat.getInsetsController(activity.window, view)
        controller.isAppearanceLightStatusBars = false
        onDispose {
            controller.isAppearanceLightStatusBars = !themeIconsAreLight
        }
    }
    SideEffect {
        WindowCompat.getInsetsController(activity.window, view)
            .isAppearanceLightStatusBars = false
    }
}
