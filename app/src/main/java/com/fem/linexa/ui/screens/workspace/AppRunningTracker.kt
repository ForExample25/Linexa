package com.fem.linexa.ui.screens.workspace

import com.fem.linexa.domain.runtime.TerminalState
import com.fem.linexa.domain.terminal.TerminalWindowIdentity

/**
 * derives "which catalog app is executing in which terminal" from the
 * two runtime-owned sources:
 *
 *  - [TerminalWindowIdentity] records which app/shortcut opened a terminal
 *    (the runtime itself only knows terminal ids);
 *  - [TerminalState] is the terminal's real process lifecycle, owned by
 *    `WorkspaceTerminalManager`.
 *
 * Only `Starting` and `Running` count. `Stopping`, `Stopped`, `Error` and an
 * absent state never produce a Running app: a closed or dead terminal must
 * return the app to its measured Installed/NotInstalled state rather than
 * leaving a stale "Running".
 *
 * When one app owns several live terminals, the representative is stable:
 * a `Running` terminal wins over `Starting`, then the lexicographically
 * smallest terminal id. The UI shows one `Running(terminalId)` state today;
 * the full session count is intentionally out of scope for.
 */
object AppRunningTracker {

    fun map(
        identities: Map<String, TerminalWindowIdentity>,
        terminalStates: Map<String, TerminalState>
    ): Map<String, String> {
        val candidates = identities.mapNotNull { (terminalId, identity) ->
            val appId = identity.appId?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            when (terminalStates[terminalId]) {
                TerminalState.Running -> RunningCandidate(appId, terminalId, running = true)
                TerminalState.Starting -> RunningCandidate(appId, terminalId, running = false)
                else -> null
            }
        }

        return candidates
            .sortedWith(
                compareByDescending<RunningCandidate> { it.running }
                    .thenBy { it.terminalId }
            )
            .distinctBy { it.appId }
            .associate { it.appId to it.terminalId }
    }

    private data class RunningCandidate(
        val appId: String,
        val terminalId: String,
        val running: Boolean
    )
}
