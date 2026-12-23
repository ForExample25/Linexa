package com.fem.linexa.ui.screens.workspace

import com.fem.linexa.service.runtime.graphics.VirglHostServer

/**
 * the GPU row's displayed state, as a pure value.
 *
 * The GPU toggle used to be a plain boolean: in a build without the VirGL
 * binaries it could be switched on while the supervisor quietly reported a
 * degradation, so the UI claimed "on" for a feature that could not work. The
 * row now renders one of four honest states, and the rules live here (not in a
 * Composable) so they are JVM-testable:
 *
 *  - **Unavailable** — the shipped APK does not contain the binary triplet.
 *    Checked first and regardless of the persisted toggle: the user must not
 *    be able to turn on a bridge this build cannot start. The switch is
 *    disabled and the missing files are named.
 *  - **Off** — binaries exist but the persisted toggle is off. A stale
 *    degradation from a previous run must not defeat the user's choice.
 *  - **Degraded** — the toggle is on and [com.fem.linexa.service.runtime.WorkspaceHealthRegistry]
 *    reports a failure for [VirglHostServer.HEALTH_COMPONENT]; the reason is
 *    shown, and the toggle stays at the user's setting (the repo's standard
 *    "failed enable keeps intent and shows the failure" rule).
 *  - **On** — binaries exist, the toggle is on, and no degradation is
 *    recorded.
 *
 * [detail] is the raw technical text (missing file names or the supervisor's
 * failure detail); localization/formatting stays in the row.
 */
data class GpuFeatureDisplay(
    val state: State,
    val detail: String?,
    val toggleEnabled: Boolean
) {

    enum class State { OFF, ON, DEGRADED, UNAVAILABLE }

    /**
     * The switch position. Unavailable is deliberately rendered OFF even when
     * the persisted value is on, because this build cannot honour it; the row's
     * status line explains why and the switch is disabled.
     */
    val checked: Boolean get() = state == State.ON || state == State.DEGRADED

    companion object {
        fun resolve(
            enabled: Boolean,
            availability: VirglHostServer.Availability,
            degradedReason: String? = null
        ): GpuFeatureDisplay {
            if (!availability.isAvailable) {
                return GpuFeatureDisplay(
                    state = State.UNAVAILABLE,
                    detail = availability.missing.joinToString(", "),
                    toggleEnabled = false
                )
            }
            if (!enabled) {
                return GpuFeatureDisplay(
                    state = State.OFF,
                    detail = null,
                    toggleEnabled = true
                )
            }
            if (!degradedReason.isNullOrBlank()) {
                return GpuFeatureDisplay(
                    state = State.DEGRADED,
                    detail = degradedReason,
                    toggleEnabled = true
                )
            }
            return GpuFeatureDisplay(
                state = State.ON,
                detail = null,
                toggleEnabled = true
            )
        }
    }
}
