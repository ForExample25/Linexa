package com.fem.linexa.ui.screens.desktop

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import com.fem.linexa.ui.components.haven.HBadge
import com.fem.linexa.ui.components.haven.HIconGhost
import com.fem.linexa.ui.components.haven.HavenBadgeKind
import com.fem.linexa.ui.icons.LinexaIcons
import com.fem.linexa.ui.i18n.EmbeddedLinuxSurface
import com.fem.linexa.ui.theme.haven.HavenTheme
import com.fem.linexa.ui.theme.haven.HavenType
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.fem.linexa.R
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

/**
 * The VNC viewer surface.
 *
 *  established the coordinate translation and key forwarding; fixed
 * the four silent decode defects and made the viewer consume a whole [VncFrame]
 * rather than one rectangle's bytes.
 *
 *  replaced the Compose `Canvas` + `pointerInput` + `focusable` surface
 * with a real [VncSurfaceView] (`AndroidView`), because the Compose version could
 * never accept typed input:
 *
 * - Its `FocusRequester` was created and attached but **never requested**, so the
 *   Box was not focused and `onKeyEvent` received nothing.
 * - Even focused, a Compose `Box` has no `InputConnection`, so a soft keyboard has
 *   nowhere to deliver text and `showSoftInput` is a no-op. On a phone with no
 *   physical keyboard — every target device — the desktop could be *looked at and
 *   touched* but not typed into, and there was no way to summon a keyboard at all.
 * - Touch offered left-button only, so the root-window menu (the launcher in
 *  openbox/fluxbox/jwm/twm, 's preferred window managers) and every context
 *   menu were unreachable.
 *
 * Rendering moved into the same view deliberately: with input owned by a `View`,
 * leaving drawing in Compose would give one surface two coordinate systems, which
 * is precisely the drift removed between the screen's hardcoded port and
 * the ViewModel's.
 *
 * **UI/UX ** adds the keyboard control and removes
 * tap-to-show-keyboard. Raising the IME on tap meant every left click on the
 * remote desktop threw a keyboard over the window that had just been clicked, and
 * it was still not a way to *dismiss* one. The control is a single small toggle
 * pinned to the corner, which is also the only visible affordance a fullscreen
 * surface with no app bar can offer.
 *
 * **Desktop Zoom / Touch work (2026-08)** adds the zoom affordance — a reset
 * control that appears only while the viewer is zoomed in (pinch to zoom,
 * two-finger drag to pan; [VncSurfaceView] owns the maths) — and forwards the
 * workspace's touch mode to the surface, so the RELATIVE/DIRECT setting takes
 * effect on the next touch without recreating the view.
 */
@Composable
fun VncViewer(
    vncClient: VncClient,
    touchMode: com.fem.linexa.service.runtime.features.DesktopTouchMode =
        com.fem.linexa.service.runtime.features.DesktopTouchMode.RELATIVE,
    modifier: Modifier = Modifier
) {
    val isConnected by vncClient.isConnected.collectAsState()
    val error by vncClient.error.collectAsState()

    // The full frame is deliberately NOT a composition state: a new VncFrame is
    // published for every RFB update, and reading it in composition recomposed
    // the whole viewer (and its AndroidView parent) on every frame. Only whether
    // a frame exists is UI state — the viewer chrome depends on that boolean —
    // while the frame itself is streamed straight to the view in the effect
    // below.
    val hasFrame by remember(vncClient) {
        vncClient.frame.map { it != null }.distinctUntilChanged()
    }.collectAsState(initial = vncClient.frame.value != null)

    // Desktop Clipboard work (2026-08): a remote copy becomes an Android copy.
    // The client publishes every RFB ServerCutText here; this effect mirrors it
    // onto the platform clipboard. One-directional (remote → Android) by
    // design, so there is no loop and no echo: the Android side never sends
    // ClientCutText, and the host→guest direction is the file-spool
    // bridge, which reaches the desktop's own X selection through real `xclip`.
    // Set-on-change semantics: RFB has no "clipboard cleared" event, so null
    // simply leaves the last copy in place.
    val context = LocalContext.current
    val remoteClipboard by vncClient.remoteClipboard.collectAsState()
    LaunchedEffect(remoteClipboard) {
        val text = remoteClipboard ?: return@LaunchedEffect
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE)
            as? android.content.ClipboardManager ?: return@LaunchedEffect
        clipboard.setPrimaryClip(android.content.ClipData.newPlainText("linexa-remote", text))
    }

    val surfaceRef = remember { mutableStateOf<VncSurfaceView?>(null) }

    // Desktop Zoom: track "is the user zoomed in" for the reset affordance.
    // The surface reports the multiplier; a zoom of exactly 1 is the fit view.
    var isZoomed by remember { mutableStateOf(false) }

    Box(
        modifier = modifier.background(Color.Black),
        contentAlignment = Alignment.Center
    ) {
        // LTR island: the remote framebuffer is a foreign desktop. Its pixel
        // grid, pointer coordinates and text input are not application layout,
        // so the surface subtree stays LTR even while the surrounding screen
        // and its corner controls mirror. The keyboard/zoom overlays sit
        // outside this provider on purpose.
        EmbeddedLinuxSurface(modifier = Modifier.fillMaxSize()) {
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { ctx ->
                    VncSurfaceView(
                        context = ctx,
                        // Typed text: one press/release pair per character keysym.
                        onKeysym = { keysym -> vncClient.sendKeysymPress(keysym) },
                        onPointer = { x, y, mask -> vncClient.sendPointerEvent(x, y, mask) },
                        onWheel = { x, y, deltaY -> vncClient.sendWheel(x, y, deltaY) }
                    ).apply {
                        // Desktop Zoom: the reset pill reads this.
                        onZoomChanged = { userZoom -> isZoomed = userZoom > VncZoom.MIN_ZOOM }
                        // `this.` disambiguates: the unqualified name is the viewer's
                        // parameter, and assigning to it would be a val reassignment.
                        this.touchMode = touchMode
                        // Hardware keys stay press/release-separate so a held key
                        // repeats and a held modifier modifies.
                        onKeyDownKeysym = { keysym -> vncClient.sendKeysym(keysym, pressed = true) }
                        onKeyUpKeysym = { keysym -> vncClient.sendKeysym(keysym, pressed = false) }
                        // closes the coalescing loop. The view reports which
                        // generation reached its bitmap and the client then releases that
                        // dirty region. Without this the region only grows and every
                        // upload stays full-framebuffer — slower, never wrong.
                        onFrameUploaded = { generation -> vncClient.acknowledgeFrame(generation) }
                        // the measurement half. The view is the only thing that
                        // knows how many pixels were actually copied — the region is the
                        // published one union'd with the back buffer's debt — and
                        // the client is where the other two counters live, so the three
                        // can be read together. A no-op unless debug capture is on.
                        onFrameUploadedArea = { uploaded, total ->
                            vncClient.recordUploadedArea(uploaded, total)
                        }
                        surfaceRef.value = this
                        requestFocus()
                    }
                },
                // Desktop Touch work: the touch mode is read per gesture by the
                // surface, so a settings change only needs to reach the property —
                // no view recreation, no lost session state.
                update = { surface -> surface.touchMode = touchMode },
                onRelease = { surfaceRef.value = null }
            )
        }

        // Push each new frame into the view without touching composition state.
        // Keyed on the client and the surface rather than on the frame: an
        // unrelated recomposition cannot re-upload the same megabytes, and a new
        // frame does not recompose the viewer at all. `submitFrame` coalesces a
        // burst through the view's single in-flight copy, and the view's dirty
        // region is cumulative precisely because frames can be conflated (see
        // VncDirtyRegion). Disconnection maps to clearFrame so a stale desktop is
        // never left on screen.
        val surface = surfaceRef.value
        LaunchedEffect(vncClient, surface) {
            if (surface == null) return@LaunchedEffect
            combine(vncClient.frame, vncClient.isConnected) { f, connected ->
                if (connected) f else null
            }.collect { frame ->
                if (frame != null) {
                    surface.submitFrame(frame)
                } else {
                    surface.clearFrame()
                }
            }
        }

        if (!isConnected || !hasFrame) {
            val h = HavenTheme.colors
            Text(
                // a failed connection is reported instead of an
                // indistinguishable, permanent "Connecting…".
                text = error?.let { stringResource(R.string.desktop_vnc_error, it) }
                    ?: if (isConnected) {
                        stringResource(R.string.desktop_connecting)
                    } else {
                        stringResource(R.string.desktop_not_connected)
                    },
                color = h.text,
                style = HavenType.body,
                textAlign = TextAlign.Center
            )
        }

        // the keyboard toggle. Small, corner-pinned and translucent
        // because it sits on top of a remote desktop whose pixels belong to the
        // user — and shown only once there is something to type into, so it does
        // not decorate a "Connecting…" screen.
        if (isConnected && hasFrame) {
            HIconGhost(
                imageVector = LinexaIcons.Keyboard,
                contentDescription = stringResource(R.string.desktop_keyboard_toggle),
                onClick = { surfaceRef.value?.toggleSoftKeyboard() },
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(12.dp)
                    .size(44.dp)
                    .background(
                        color = Color.Black.copy(alpha = 0.45f),
                        shape = CircleShape
                    ),
                tint = Color.White
            )

            // Desktop Zoom: the reset affordance, shown only while actually
            // zoomed — at the fit view there is nothing to reset, and the
            // desktop's pixels belong to the user, so this stays out of the way
            // (same translucent corner style as the keyboard toggle, opposite
            // corner so the two never stack).
            if (isZoomed) {
                HBadge(
                    label = stringResource(R.string.desktop_zoom_reset),
                    kind = HavenBadgeKind.PRIMARY,
                    onClick = { surfaceRef.value?.resetZoom() },
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .padding(12.dp)
                        .background(
                            color = Color.Black.copy(alpha = 0.45f),
                            shape = CircleShape
                        )
                )
            }
        }
    }
}
