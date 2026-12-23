package com.fem.linexa.ui.screens.workspace

import com.fem.linexa.domain.launcher.LauncherApp

/**
 * the one pure policy that turns an [AppState] into presentation and
 * allowed actions.
 *
 * It replaces the state half of the old `LauncherInstallPolicy`: the tile
 * subtitle, the install sheet's primary action, the progress/cancel rules and
 * the install guard all read [AppState], so no surface has to interpret a raw
 * [com.fem.linexa.service.installer.AppInstallCoordinator.JobState] again.
 *
 * Invariants pinned by `AppStatePolicyTest`/`AppStateActionMatrixTest`:
 *  - an installed app (measured, verified by a job, or [AppState.Running])
 *    never starts a second install and always offers Open;
 *  - FAILED/CANCELLED are retryable only when the app is not measured
 *    installed;
 *  - progress is shown only for states that can still change;
 *  - cancellation is offered only before a queued install produced output;
 *  - [AppState.Interrupted] is never treated as installed or installable
 *    while reconciliation is pending.
 */
object AppStatePolicy {

    enum class TileStatus {
        INSTALLED,
        RUNNING,
        NOT_INSTALLED,
        UNKNOWN,
        INSTALLING,
        REMOVING,
        VERIFYING,
        UPDATING,
        FAILED,
        CANCELLED,
        INTERRUPTED
    }

    enum class SheetAction { OPEN, INSTALL, RETRY, CHECKING, PROGRESS, DETAILS }

    /**
     * why a visible action cannot be tapped right now.
     *
     * A disabled action stays on screen (with this reason) instead of being
     * hidden, because the reason is the actionable information: the user must
     * close the live session before the package can be removed. The enum is
     * presentation-free; the screen maps it to a localized string.
     */
    enum class DisabledReason {
        /** A live terminal session owns this app; uninstall would break it. */
        SESSION_RUNNING
    }

    /**
     * every app-level action a details/menu surface may show.
     *
     * These are lifecycle and navigation actions only; per-workspace pin state
     * (and the launcher menu's remaining Pin/Unpin entry) stays in
     * [LauncherMenuPolicy] because it depends on per-workspace preferences, not
     * on [AppState].
     */
    enum class Action {
        /** Probe or reconcile before any mutating action. */
        CHECKING,

        /** Launch the app (the sheet calls this Open). */
        OPEN,

        /** First install from a measured-not-installed state. */
        INSTALL,

        /** Install again after a terminal failure or cancellation. */
        RETRY,

        /** Cancel a queued install that has not produced output. */
        CANCEL,

        /** Remove the packages; a live session is warned about, not hidden. */
        UNINSTALL,

        /** Open the in-flight operation's progress/log surface. */
        VIEW_PROGRESS,

        /** Open the app's details/actions surface. */
        VIEW_DETAILS
    }

    /**
     * / — one row of the state × action audit: exactly one primary
     * action, zero or more secondary actions, an optional disabled-with-reason
     * map, and the explicit complement of hidden actions. No action can be
     * both visible and hidden, and every state has a primary action
     * (progress/checking included), so no state is undefined.
     *
     * A disabled action is still [visible] (the user needs to see why it is
     * unavailable) but is not actionable. Hiding and disabling are mutually
     * exclusive: an action that is in [hidden] never appears, and a disabled
     * action is never silently omitted from a surface that renders it.
     */
    data class ActionMatrix(
        val primary: Action,
        val secondary: List<Action> = emptyList(),
        val disabled: Map<Action, DisabledReason> = emptyMap()
    ) {
        init {
            require(primary !in secondary) { "primary action $primary cannot also be secondary" }
            require(primary !in disabled) { "primary action $primary cannot be disabled" }
            require(secondary.size == secondary.distinct().size) {
                "secondary actions must be unique: $secondary"
            }
            require(disabled.keys.all { it in secondary }) {
                "disabled actions must be visible secondary actions: $disabled"
            }
        }

        /** Primary first, then secondary, without duplicates. */
        val visible: List<Action> = listOf(primary) + secondary

        /** Every action that this state deliberately does not offer. */
        val hidden: Set<Action> = Action.entries.toSet() - visible.toSet()

        /** True when [action] is offered and may be invoked right now. */
        fun isEnabled(action: Action): Boolean = action in visible && action !in disabled

        /** The localized-reason key for a visible but disabled action. */
        fun disabledReason(action: Action): DisabledReason? = disabled[action]
    }

    /**
     * / — the complete primary/secondary/disabled/hidden matrix for
     * [state].
     *
     * [AppState.Unknown] and [AppState.Interrupted] never offer a guessed
     * Install: both mean the install state has not been measured, so the only
     * honest primary is Checking. The screen pairs Checking with an explicit
     * Refresh; the sheet starts a probe when it opens on an unmeasured app.
     *
     * [hasLaunchCommand] only affects Installed/Running: an app that declares
     * no command opens its details/actions surface instead of an empty terminal
     * .
     *
     * Contradictions are impossible by construction: a state never has both
     * Install and Uninstall, never Install and Open, and Cancel appears only
     * beside progress for a queued install whose mapper still permits it.
     * Running is the one disabled cell: Uninstall stays visible (the user must
     * understand why) but cannot be invoked until the live session closes.
     *
     * A surface may narrow this matrix (the details page drops the redundant
     * View details entry; the context menu hides Install while [AppState.Unknown]
     * because it has no place to show reconciliation), but must never widen it.
     */
    fun actions(
        state: AppState,
        hasLaunchCommand: Boolean = true
    ): ActionMatrix = when (state) {
        // No measurement yet: install is a guess, not an action.
        AppState.Unknown ->
            ActionMatrix(primary = Action.CHECKING, secondary = listOf(Action.VIEW_DETAILS))

        AppState.NotInstalled ->
            ActionMatrix(primary = Action.INSTALL, secondary = listOf(Action.VIEW_DETAILS))

        is AppState.Installing -> ActionMatrix(
            primary = Action.VIEW_PROGRESS,
            secondary = buildList {
                add(Action.VIEW_DETAILS)
                if (state.canCancel) add(Action.CANCEL)
            }
        )

        AppState.Verifying,
        is AppState.Updating,
        AppState.Uninstalling ->
            ActionMatrix(primary = Action.VIEW_PROGRESS, secondary = listOf(Action.VIEW_DETAILS))

        AppState.Installed ->
            installedActions(hasLaunchCommand, running = false)

        is AppState.Running ->
            installedActions(hasLaunchCommand, running = true)

        is AppState.Failed ->
            ActionMatrix(primary = Action.RETRY, secondary = listOf(Action.VIEW_DETAILS))

        is AppState.Cancelled ->
            ActionMatrix(primary = Action.RETRY, secondary = listOf(Action.VIEW_DETAILS))

        AppState.Interrupted ->
            ActionMatrix(primary = Action.CHECKING, secondary = listOf(Action.VIEW_DETAILS))
    }

    private fun installedActions(
        hasLaunchCommand: Boolean,
        running: Boolean
    ): ActionMatrix {
        // removing packages under a live session can break that session.
        // The action stays visible with a reason instead of disappearing, so
        // the rule is the same on the details page and in the context menu.
        val disabled = if (running) {
            mapOf(Action.UNINSTALL to DisabledReason.SESSION_RUNNING)
        } else {
            emptyMap()
        }
        return if (hasLaunchCommand) {
            ActionMatrix(
                primary = Action.OPEN,
                secondary = listOf(Action.VIEW_DETAILS, Action.UNINSTALL),
                disabled = disabled
            )
        } else {
            // The sheet itself is the details surface; there is deliberately no
            // dead "Open" button for an app with no executable entry point.
            ActionMatrix(
                primary = Action.VIEW_DETAILS,
                secondary = listOf(Action.UNINSTALL),
                disabled = disabled
            )
        }
    }

    /** The status line the tile and the sheet render for [state]. */
    fun tileStatus(state: AppState): TileStatus = when (state) {
        AppState.Unknown -> TileStatus.UNKNOWN
        AppState.NotInstalled -> TileStatus.NOT_INSTALLED
        is AppState.Installing -> TileStatus.INSTALLING
        AppState.Verifying -> TileStatus.VERIFYING
        AppState.Installed -> TileStatus.INSTALLED
        is AppState.Running -> TileStatus.RUNNING
        is AppState.Failed -> TileStatus.FAILED
        is AppState.Cancelled -> TileStatus.CANCELLED
        AppState.Interrupted -> TileStatus.INTERRUPTED
        is AppState.Updating -> TileStatus.UPDATING
        AppState.Uninstalling -> TileStatus.REMOVING
    }

    /**
     * whether tapping "Open" can actually launch the app.
     *
     * A catalog app without a launch command has no executable entry point.
     * Treating a blank/whitespace command as launchable is what produced a
     * contentless shell on the old code path; the launcher must instead open
     * the app's details/actions surface. The rule lives here so the tile, the
     * menu and the install sheet cannot disagree.
     */
    fun hasLaunchCommand(app: LauncherApp): Boolean =
        !app.launchCommand.isNullOrBlank()

    /** True when the app is installed by measurement, a verified job, or a live session. */
    fun isInstalled(state: AppState): Boolean =
        state is AppState.Installed || state is AppState.Running

    /** Open is offered only for an installed app that declares a real command. */
    fun canLaunch(state: AppState, hasLaunchCommand: Boolean): Boolean =
        hasLaunchCommand &&
            actions(state, hasLaunchCommand = hasLaunchCommand).isEnabled(Action.OPEN)

    /**
     * The install sheet's one primary action, derived from the same matrix the
     * details page and the context menu use. A running job always wins (the
     * sheet shows its progress; no second Install button), a verified install
     * flips to Open, an unmeasured/interrupted app shows Checking, and a
     * terminal failure keeps the audit's Retry vocabulary.
     */
    fun sheetAction(
        state: AppState,
        hasLaunchCommand: Boolean = true
    ): SheetAction =
        when (actions(state, hasLaunchCommand = hasLaunchCommand).primary) {
            Action.OPEN -> SheetAction.OPEN
            Action.INSTALL -> SheetAction.INSTALL
            Action.RETRY -> SheetAction.RETRY
            Action.CHECKING -> SheetAction.CHECKING
            Action.VIEW_PROGRESS -> SheetAction.PROGRESS
            Action.VIEW_DETAILS -> SheetAction.DETAILS
            Action.CANCEL,
            Action.UNINSTALL ->
                error("not a sheet primary: ${actions(state, hasLaunchCommand)}")
        }

    /**
     * Whether a new install may start. This is the repeated-tap guard: an
     * installed/running app, any in-flight operation, and a pending
     * reconciliation all reject the request.
     */
    fun canStartInstall(state: AppState): Boolean = when (actions(state).primary) {
        Action.INSTALL,
        Action.RETRY -> true
        else -> false
    }

    /**
     * Uninstall is actionable only for a present app with no live session.
     * Running keeps the action visible (with a reason) but rejects it here, so
     * a stale dialog cannot remove packages under a live terminal.
     */
    fun canUninstall(state: AppState): Boolean = actions(state).isEnabled(Action.UNINSTALL)

    /** Progress animations are allowed only while the state can still change. */
    fun showsProgress(state: AppState): Boolean =
        state is AppState.Installing ||
            state is AppState.Verifying ||
            state is AppState.Uninstalling ||
            state is AppState.Updating

    /**
     * Whether the install sheet may offer a real "Cancel install".
     *
     * The visible rule is deliberately stricter than the coordinator's safety
     * check: only a QUEUED install that has not produced output is offered.
     * [AppStates.map] bakes that into [AppState.Installing.canCancel]; an
     * INSTALLING phase is never cancellable here even when no output line has
     * arrived yet, because the guest command has already started moving.
     *
     * [com.fem.linexa.service.installer.AppInstallCoordinator.cancelIfSafe]
     * remains the independent safety boundary: it refuses an inactive job or
     * any job that has already produced output, so a stale tap cannot tear
     * down a running package operation.
     */
    fun canCancel(state: AppState): Boolean = actions(state).isEnabled(Action.CANCEL)
}
