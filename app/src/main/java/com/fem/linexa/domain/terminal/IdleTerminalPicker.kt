package com.fem.linexa.domain.terminal

import com.fem.linexa.domain.runtime.TerminalState

/**
 * one live terminal that the cap dialog may offer to close.
 *
 * [processState] and [foregroundProcess] are the inputs of the shared
 * [TerminalClosePolicy]; [title] is the current presentation title so the
 * user recognizes the window. The candidate is a *suggestion only*: closing
 * it still goes through [com.fem.linexa.ui.screens.terminal.TerminalsViewModel.requestClose],
 * which re-probes the foreground and applies the same policy again.
 */
data class IdleTerminalCandidate(
    val terminalId: String,
    val title: String,
    val processState: TerminalState,
    val foregroundProcess: String?
)

/**
 * pure selection of terminals that are safe to close to free a slot.
 *
 * "Idle" means a **Running** terminal whose foreground is the shell prompt
 * (or unobservable). A terminal running `vim`, a build, or any other user
 * program is never offered, even when the cap is reached. Dead/Starting
 * terminals are also excluded: they are not the idle shells this action is
 * about (and closing a Starting terminal is handled by the normal close path).
 *
 * The shell list itself is owned by [TerminalClosePolicy] so this picker can
 * never drift from the close confirmation rules.
 */
object IdleTerminalPicker {

    /** True when [candidate] is a live shell sitting at its prompt. */
    fun isIdle(candidate: IdleTerminalCandidate): Boolean {
        if (candidate.processState !is TerminalState.Running) return false
        return TerminalClosePolicy.decide(
            processState = candidate.processState,
            foregroundProcess = candidate.foregroundProcess
        ) is TerminalCloseDecision.CloseImmediately
    }

    /**
     * Preserves the caller's window order; never invents or re-orders
     * terminals, so the list the user sees matches the desktop.
     */
    fun pick(candidates: List<IdleTerminalCandidate>): List<IdleTerminalCandidate> =
        candidates.filter(::isIdle)
}
