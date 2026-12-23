package com.fem.linexa.ui.screens.workspace

import com.fem.linexa.service.installer.AppInstallCoordinator
import com.fem.linexa.service.installer.PendingAppOperation

/**
 * one combined, presentation-facing state per catalog app.
 *
 * Before this model the launcher had three unrelated layers: the measured
 * [AppInstallTracker.InstalledState], the in-memory
 * [AppInstallCoordinator.JobState] and the launch-only [AppLaunchState]. Each
 * surface re-derived its own rules from them, which is how contradictory
 * actions (Install on an installed app, Launch while a job runs) could appear.
 *
 * [AppStates.map] is the single, pure translation from those layers into this
 * state. Every action decision (tile status, sheet CTA, menu items, install
 * guard) is then made from [AppState] by [AppStatePolicy] and
 * [LauncherMenuPolicy] — never from a raw job.
 *
 * The model is deliberately UI-free (no Compose types), so the full matrix is
 * JVM-testable. wires [Interrupted] from the durable `app.pending`
 * marker; wires [Running] from the terminal identity registry and the
 * runtime's live [com.fem.linexa.domain.runtime.TerminalState].
 */
sealed interface AppState {

    /** No measurement has landed yet (first probe pending). */
    data object Unknown : AppState

    /** The probe (or a verified removal) says the app is absent. */
    data object NotInstalled : AppState

    /** An install is queued or running; [canCancel] is true only while safe. */
    data class Installing(
        val phase: Phase,
        val canCancel: Boolean,
        val message: String? = null
    ) : AppState

    /** The install command finished and its declared packages are being probed. */
    data object Verifying : AppState

    /** Measured installed, or a terminal install job verified it. */
    data object Installed : AppState

    /** The app is executing in a live terminal session. */
    data class Running(val terminalId: String) : AppState

    /** A terminal install/uninstall failed; [message] is the manager's reason. */
    data class Failed(val message: String?) : AppState

    /** A terminal cancellation of an install. Retry is honest from here. */
    data class Cancelled(val message: String?) : AppState

    /**
     * A durable "operation was in flight" marker survived process death.
     * The app must be re-probed before any mutating action is offered.
     */
    data object Interrupted : AppState

    /** An update is queued/running (producer: the update flow in +). */
    data class Updating(val phase: Phase) : AppState

    /** A removal is queued or running. */
    data object Uninstalling : AppState

    /** The honest stages a package operation can be in. */
    enum class Phase { QUEUED, INSTALLING, VERIFYING }
}

/** A live terminal that currently executes the app (wired from the registry in). */
data class RunningTerminal(val terminalId: String)

/**
 * Pure mapper from the existing layers to [AppState].
 *
 * Precedence, highest first:
 *  1. an active job (install → Installing/Verifying, remove → Uninstalling);
 *  2. a durable pending marker → [AppState.Interrupted];
 *  3. a live terminal → [AppState.Running] (counts as installed);
 *  4. a terminal job result (INSTALLED/REMOVED win over the measurement;
 *     FAILED/CANCELLED only surface when the app is not measured installed);
 *  5. the measured installed state.
 *
 * A live terminal deliberately outranks a finished job result: after an
 * in-session install succeeds, the app can already be running, and the stale
 * "Install finished" state must not mask it. A failed *uninstall* therefore
 * keeps the app [AppState.Installed], and a cancelled install is never
 * rendered as installed.
 */
object AppStates {

    fun map(
        installed: AppInstallTracker.InstalledState,
        job: AppInstallCoordinator.JobState? = null,
        runningTerminal: RunningTerminal? = null,
        pending: PendingAppOperation? = null
    ): AppState {
        if (job != null && job.isActive) {
            return when (job.operation) {
                AppInstallCoordinator.JobState.Operation.REMOVE -> AppState.Uninstalling
                AppInstallCoordinator.JobState.Operation.INSTALL -> when (job.phase) {
                    AppInstallCoordinator.JobState.Phase.VERIFYING -> AppState.Verifying
                    AppInstallCoordinator.JobState.Phase.REMOVING -> AppState.Uninstalling
                    AppInstallCoordinator.JobState.Phase.QUEUED -> AppState.Installing(
                        phase = AppState.Phase.QUEUED,
                        canCancel = job.output.isBlank(),
                        message = job.message
                    )
                    AppInstallCoordinator.JobState.Phase.INSTALLING,
                    AppInstallCoordinator.JobState.Phase.UPDATING -> AppState.Installing(
                        phase = AppState.Phase.INSTALLING,
                        canCancel = false,
                        message = job.message
                    )
                }
                // an update is its own state, never "Installing" — the
                // app is already installed and the label must say so. The
                // job's UPDATING stage is the running stage of an update, which
                // is [AppState.Phase.INSTALLING] in the shared phase vocabulary.
                AppInstallCoordinator.JobState.Operation.UPDATE -> AppState.Updating(
                    phase = when (job.phase) {
                        AppInstallCoordinator.JobState.Phase.QUEUED -> AppState.Phase.QUEUED
                        AppInstallCoordinator.JobState.Phase.VERIFYING -> AppState.Phase.VERIFYING
                        AppInstallCoordinator.JobState.Phase.UPDATING,
                        AppInstallCoordinator.JobState.Phase.INSTALLING,
                        AppInstallCoordinator.JobState.Phase.REMOVING -> AppState.Phase.INSTALLING
                    }
                )
            }
        }

        if (pending != null) return AppState.Interrupted
        if (runningTerminal != null) return AppState.Running(runningTerminal.terminalId)

        if (job != null) {
            when (job.result) {
                AppInstallCoordinator.JobState.Result.INSTALLED -> return AppState.Installed
                AppInstallCoordinator.JobState.Result.REMOVED -> return AppState.NotInstalled
                // a verified update leaves the app installed (and at a
                // measured version), so it resolves to the same state an
                // install does — never to "not installed".
                AppInstallCoordinator.JobState.Result.UPDATED -> return AppState.Installed
                AppInstallCoordinator.JobState.Result.FAILED ->
                    return if (installed == AppInstallTracker.InstalledState.INSTALLED) {
                        AppState.Installed
                    } else {
                        AppState.Failed(job.message)
                    }
                AppInstallCoordinator.JobState.Result.CANCELLED ->
                    return if (installed == AppInstallTracker.InstalledState.INSTALLED) {
                        AppState.Installed
                    } else {
                        AppState.Cancelled(job.message)
                    }
                null -> Unit
            }
        }

        return when (installed) {
            AppInstallTracker.InstalledState.INSTALLED -> AppState.Installed
            AppInstallTracker.InstalledState.NOT_INSTALLED -> AppState.NotInstalled
            AppInstallTracker.InstalledState.UNKNOWN -> AppState.Unknown
        }
    }
}
