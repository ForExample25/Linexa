package com.fem.linexa.domain.runtime

/**
 * Part 17 — the per-Workspace terminal session budget.
 *
 * The limit is a *runtime* rule, not a UI rule: [com.fem.linexa.service.runtime.WorkspaceTerminalManager]
 * enforces it while holding its own mutex, before any PTY is started, so no
 * caller (Terminal screen, App launcher, shortcut cards, a rapid double tap)
 * can bypass it. The UI only mirrors it ("3 / 5 terminals open") and disables
 * the action with an explanation.
 *
 * ## Why 5
 *
 * Every terminal is an independent PRoot process tree with its own pty, its own
 * `PROOT_TMP_DIR` scope, an emulator screen/scrollback buffer, an exit observer
 * and (while the Sessions overview is open) a preview collector. None of that
 * has been measured on a low-memory device in this repository, so the starting
 * value is deliberately conservative. **It is a design default, not a measured
 * optimum**: raising it to 7 or 10 requires on-device RSS/PSS measurements for
 * N idle and N busy terminals, which have not been performed.
 */
object TerminalLimits {

    /** The product default while the P2 measurement work has not chosen otherwise. */
    const val DEFAULT_PER_WORKSPACE = 5

    /** User-selectable range. Values outside it are clamped on write. */
    const val MIN_PER_WORKSPACE = 3
    const val MAX_PER_WORKSPACE = 8

    /**
     * the ceiling across **all** workspaces, independent of the
     * per-workspace setting. Eight terminals in each of several workspaces
     * would otherwise multiply the OS-level cost (phantom-process limits,
     * RAM), so the runtime also enforces one global budget.
     *
     * Twelve is provisional: / measure idle/busy terminal cost on the
     * target device and may revise it. Keeping it here (rather than in the
     * manager) means the UI can explain the same number the runtime enforces.
     */
    const val GLOBAL_CEILING = 12

    /**
     * / compatibility alias for the product default. Runtime readers
     * now use the settings-backed value via
     * [com.fem.linexa.service.runtime.WorkspaceTerminalManager.maxTerminalsPerWorkspace];
     * this remains only for callers that need the built-in default.
     */
    const val MAX_TERMINALS_PER_WORKSPACE = DEFAULT_PER_WORKSPACE

    /** The previous name for [MAX_PER_WORKSPACE], kept for source compatibility. */
    const val MAX_TERMINALS_PER_WORKSPACE_CEILING = MAX_PER_WORKSPACE

    /** Clamps a user-supplied per-workspace limit into the supported range. */
    fun clampPerWorkspace(value: Int): Int =
        value.coerceIn(MIN_PER_WORKSPACE, MAX_PER_WORKSPACE)
}

/**
 * A terminal open was refused because the Workspace already holds
 * [limit] terminal slots (live, starting, still closing or errored-and-not-yet-closed).
 *
 * The [message] is an English diagnostic for logs only. User-facing text is
 * resolved from `R.string.terminal_limit_reached` with [limit] so it is
 * localized; do not display [message] verbatim.
 */
class TerminalLimitReachedException(
    val workspaceId: String,
    val limit: Int
) : IllegalStateException(
    "Maximum number of terminal sessions reached ($limit). " +
        "Close an existing terminal before opening another."
)

/**
 * A terminal open was refused because [limit] terminal slots are already
 * occupied across **all** workspaces ([TerminalLimits.GLOBAL_CEILING]) — even
 * though the requested workspace may still have room under its own setting.
 *
 * Kept distinct from [TerminalLimitReachedException] so the UI explains the
 * right limit: freeing a slot in *any* workspace helps here, whereas a
 * per-workspace refusal requires closing a terminal in that workspace (or
 * raising its setting). The [message] is an English diagnostic for logs only;
 * user-facing text is resolved from `R.string.terminal_global_limit_reached`.
 */
class GlobalTerminalLimitReachedException(
    val limit: Int
) : IllegalStateException(
    "Maximum number of terminal sessions across all workspaces reached ($limit). " +
        "Close a terminal in any workspace before opening another."
)

/**
 * A terminal open was refused because the Workspace has no live runtime
 * session to attach a terminal to — it was stopped, is stopping, or the request
 * belongs to an earlier session (a stale create from a previous generation).
 *
 * This is *not* a failure of the terminal subsystem and must never flip the
 * Workspace state; it only means "nothing to open a terminal in right now".
 */
class WorkspaceNotRunningException(
    val workspaceId: String,
    detail: String = "The workspace is not running."
) : IllegalStateException(detail)
