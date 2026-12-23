package com.fem.linexa.ui.i18n

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection

/**
 * The one local opt-out from the app's locale-driven layout direction.
 *
 * Persian uses a genuine right-to-left application layout. Embedded Linux
 * surfaces are not application chrome, though: terminal emulators, root/host
 * shells, command output, code editors, file paths, VNC sessions and remote
 * desktops are left-to-right content, and mirroring them would reverse columns,
 * cursor columns, path segments and remote pixel coordinates. Their surrounding
 * screen still mirrors; only the content subtree re-provides LTR.
 *
 * Use this at the smallest subtree that is genuinely technical content. Do not
 * wrap a whole screen that also contains ordinary navigation or settings.
 */
@Composable
fun EmbeddedLinuxSurface(
    modifier: Modifier = Modifier,
    content: @Composable BoxScope.() -> Unit
) {
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
        Box(modifier = modifier, content = content)
    }
}

/** True when the current subtree resolves right-to-left. */
@Composable
fun rememberIsRtlLayout(): Boolean = LocalLayoutDirection.current == LayoutDirection.Rtl

/**
 * Mirrors a *direction-bearing* icon in RTL, and only in RTL.
 *
 * Apply to back/forward arrows and chevrons that mean "ahead/behind in reading
 * order". Never apply to search, close, check, settings, playback transport,
 * terminal controls or other symbols whose meaning is independent of layout.
 */
@Composable
fun Modifier.mirrorInRtl(): Modifier =
    if (rememberIsRtlLayout()) {
        graphicsLayer { scaleX = -1f }
    } else {
        this
    }
