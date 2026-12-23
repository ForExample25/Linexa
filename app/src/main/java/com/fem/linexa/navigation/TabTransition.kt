package com.fem.linexa.navigation

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.TweenSpec
import androidx.compose.animation.core.tween

/**
 * The top-level tab crossfade.
 *
 * The concept switches between its three top-level destinations with a plain
 * `fade` — `@keyframes vx { from { opacity: 0 } }` at 160 ms, linear — never a
 * directional page slide. That is also the one shape this screen can afford:
 * each tab hosts its own Scaffold and bottom bar, so a *simultaneous* fade is
 * the only transition that neither leaves a background-coloured gap nor keeps
 * two full destination trees moving for a page-length window.
 *
 * History: the three destinations used to fall back to Navigation-Compose's
 * defaults (90 ms outgoing fade + a 90 ms enter delay + a 220 ms incoming
 * fade), which produced a visible blink and kept both trees composed for
 * ~310 ms. The fix was a simultaneous fade; this pass aligns its duration and
 * easing with the concept's 160 ms linear `vx`, still without an enter delay
 * and still far shorter than the library default window.
 *
 * `Motion.kt` deliberately does not own this value: the tab fade is a
 * measured navigation guard, not a component token, and wiring it to
 * `ENTER_MS`/`FADE_MS` would silently change established navigation
 * behaviour. `TabTransitionsSourceTest` pins both the value and the fact that
 * `NavGraph` routes both shared tab lambdas (enter and exit, including their
 * pop counterparts) through [spec]. Pushed destinations keep their own motion
 * (`HavenMotions.push`).
 */
internal object TabTransition {

    /** Concept `vx`: a 160 ms linear crossfade. */
    const val TAB_FADE_MS = 160

    /**
     * The one spec both the enter and exit lambdas use. Returning the spec
     * (rather than an `EnterTransition`) keeps the duration behaviourally
     * testable without mounting a Compose UI harness: `spec().durationMillis`
     * is a public property of `TweenSpec`.
     */
    fun spec(): TweenSpec<Float> =
        tween(durationMillis = TAB_FADE_MS, easing = LinearEasing)
}
