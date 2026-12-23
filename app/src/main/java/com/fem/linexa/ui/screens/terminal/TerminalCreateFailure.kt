package com.fem.linexa.ui.screens.terminal

import android.content.Context
import com.fem.linexa.R
import com.fem.linexa.core.i18n.linexaString
import com.fem.linexa.domain.runtime.GlobalTerminalLimitReachedException
import com.fem.linexa.domain.runtime.TerminalLimitReachedException
import com.fem.linexa.domain.runtime.WorkspaceNotRunningException

/**
 * The one place a failed "open terminal" is turned into user-facing text
 * (Part 17.2 — the limit message must be localized, so the runtime throws a
 * typed exception carrying the limit and the UI resolves the string).
 *
 * Every create surface (Terminal screen, Sessions, App launcher, shortcut
 * cards) routes its failure through this so the limit is explained the same
 * way everywhere instead of leaking an English exception message.
 */
fun Context.terminalCreateFailureMessage(error: Throwable): String = when (error) {
    is TerminalLimitReachedException ->
        linexaString(R.string.terminal_limit_reached, error.limit)
    is GlobalTerminalLimitReachedException ->
        linexaString(R.string.terminal_global_limit_reached, error.limit)
    is WorkspaceNotRunningException ->
        linexaString(R.string.terminal_create_workspace_not_running)
    else ->
        linexaString(R.string.terminal_create_failed, error.message ?: error.javaClass.simpleName)
}
