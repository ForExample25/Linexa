package com.fem.linexa.service.runtime

import com.fem.linexa.domain.runtime.TerminalState
import com.fem.linexa.service.runtime.pty.PtySession
import java.time.Instant

/**
 * The runtime-owned record of one open terminal in a Workspace (
 * audit).
 *
 * Owned by [WorkspaceTerminalManager]; keyed by `(workspaceId, terminalId)`.
 * [state] is the terminal's process state ([TerminalState]), deliberately
 * distinct from the workspace-level [com.fem.linexa.domain.runtime.RuntimeState]
 * tracked by [RuntimeSession] — two separate state machines. UI
 * attachment is not modelled here.
 */
data class TerminalSession(
    val workspaceId: String,
    val terminalId: String,
    val ptySession: PtySession,
    val state: TerminalState,
    val createdAt: Instant
)
