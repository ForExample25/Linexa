package com.fem.linexa.domain.runtime

import java.time.Instant

/**
 * Ephemeral process state for a running Workspace's PRoot process.
 * Lives only inside SessionManager while the app process is alive.
 * Resets to [Stopped] on a fresh process.
 *
 * Transformation spec: `Running` now carries the workspace's component
 * [health] so "running" is never a mere "some process exists" — a workspace
 * whose ssh/audio/network/desktop component failed stays [Running] (its
 * terminals keep working) but reports `Degraded` health, which the UI and
 * diagnostics surface. See [RuntimeHealth] for the model.
 */
sealed interface RuntimeState {
    data object Stopped : RuntimeState
    data object Starting : RuntimeState

    /**
     * @param pid the host pid of a process that *represents* the runtime, or
     *   [NO_PROCESS]. A Workspace no longer owns a persistent shell (Part 16 —
     *   terminals are optional), so a healthy Running workspace normally has
     *   **no** process of its own: PRoot is launched per terminal, per one-shot
     *   exec and per guest daemon. Consumers that need a pid (resource
     *   sampling) must read [processId], which is null in that case, instead
     *   of treating `0` as a real process.
     */
    data class Running(
        val pid: Int,
        val since: Instant,
        val health: RuntimeHealth = RuntimeHealth.Healthy,
    ) : RuntimeState {

        /** The pid when one exists, otherwise null (never a fake `0`). */
        val processId: Int? get() = pid.takeIf { it > 0 }

        companion object {
            /** The workspace runtime is up but is not itself backed by a host process. */
            const val NO_PROCESS = 0
        }
    }

    data object Stopping : RuntimeState
    data class Error(val reason: String) : RuntimeState
}
