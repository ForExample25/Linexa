package com.fem.linexa.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState

/**
 * The single activation rule for screen-scoped work.
 *
 * `active = host lifecycle >= STARTED && visible`
 *
 * [rememberIsForeground] supplies the lifecycle half. Inside a Navigation-Compose
 * destination the compose-ui `LocalLifecycleOwner` is the destination's
 * `NavBackStackEntry`, whose lifecycle is at most `STARTED` only while the
 * destination is on screen (it drops to `CREATED` when covered by another
 * destination, and `STOPPED` when the app is backgrounded). The [visible]
 * argument supplies the half the lifecycle cannot see:
 *
 *  - a workspace **segment** that is still composed during the 220 ms
 *    `AnimatedContent` swap but is no longer the selected body;
 *  - the workspace body while the **terminal overlay** covers it;
 *  - any other sibling surface that remains composed while another surface is
 *    actually on top.
 *
 * The result is a snapshot [State] derived from both inputs, so recomposition
 * happens only when the combined answer changes — not on every lifecycle event.
 *
 * This gate applies to screen work only: collectors, UI pollers, preview loops
 * and other work whose product is pixels. It must never gate the runtime
 * service, PTYs, package installs, recovery or the desktop server.
 *
 * Typical use:
 * ```
 * val active by rememberScreenActive(visible = selectedSegment == 1 && !terminalOpen)
 * ScreenEffect(
 *     active = active,
 *     onStart = viewModel::start,
 *     onStop = viewModel::pause
 * )
 * ```
 */
@Composable
fun rememberScreenActive(visible: Boolean = true): State<Boolean> {
    val foreground = rememberIsForeground()
    val visibleState = rememberUpdatedState(visible)
    return remember(foreground) {
        derivedStateOf { screenIsActive(foreground.value, visibleState.value) }
    }
}

/**
 * The activation rule as a pure function, so the four combinations are
 * JVM-testable without a Compose host.
 */
internal fun screenIsActive(lifecycleStarted: Boolean, visible: Boolean): Boolean =
    lifecycleStarted && visible

/**
 * Runs [onStart] when [active] becomes true and [onStop] when it becomes false,
 * in the same ordered way an effect's start/dispose pair does.
 *
 * Guarantees:
 *  - [onStart] runs once per activation, never twice for a recomposition that
 *    leaves [active] true;
 *  - [onStop] runs once per deactivation, including the composable leaving;
 *  - callbacks are read through [rememberUpdatedState], so a changing lambda
 *    identity does not restart work or call the stale instance;
 *  - the callback pair executes on the composition's applier/main thread, so a
 *    ViewModel's `start()`/`pause()` cannot race itself.
 *
 * This is deliberately small: it is the copy-pasted
 * `LaunchedEffect(foreground) { if (foreground) start() else pause() }` +
 * `DisposableEffect { onDispose { pause() } }` pattern made single and
 * auditable. It is not a scheduler; production owners still decide what
 * starting and stopping mean.
 */
@Composable
fun ScreenEffect(
    active: Boolean,
    onStart: () -> Unit,
    onStop: () -> Unit
) {
    val startState = rememberUpdatedState(onStart)
    val stopState = rememberUpdatedState(onStop)
    val runner = remember { ScreenEffectRunner() }
    DisposableEffect(active) {
        runner.update(active, startState.value, stopState.value)
        onDispose { runner.dispose(stopState.value) }
    }
}

/**
 * The edge-triggered start/stop state machine behind [ScreenEffect].
 *
 * It is a plain class (not snapshot state) because flipping the flag inside an
 * effect must not schedule a recomposition. Separating it keeps the dedup rule
 * testable on the JVM; the composable only supplies the lifecycle and the
 * current callbacks.
 */
internal class ScreenEffectRunner {
    private var running: Boolean = false

    internal val isRunning: Boolean get() = running

    fun update(active: Boolean, onStart: () -> Unit, onStop: () -> Unit) {
        if (active) {
            if (!running) {
                running = true
                onStart()
            }
        } else if (running) {
            running = false
            onStop()
        }
    }

    fun dispose(onStop: () -> Unit) {
        if (running) {
            running = false
            onStop()
        }
    }
}
