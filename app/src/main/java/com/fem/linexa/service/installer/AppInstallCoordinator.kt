package com.fem.linexa.service.installer

import com.fem.linexa.core.logging.Logger
import com.fem.linexa.domain.launcher.LauncherApp
import com.fem.linexa.domain.runtime.CommandExecutor
import com.fem.linexa.service.runtime.RuntimeBinder
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * The ONE screen-independent install/uninstall orchestrator for the App
 * Launcher (App Launcher redesign).
 *
 * ## Why a Singleton, not the screen's ViewModel
 *
 * The Package Manager screen's `runOperation` lives in a back-stack-scoped
 * ViewModel — leaving the screen cancels the job. A launcher install must
 * survive navigation (the user taps Install and keeps browsing): this
 * coordinator owns its own [SupervisorJob] scope, so an install started on the
 * Launcher continues while the user opens the terminal, the file manager, or
 * another tab, and its progress is published to whoever is observing.
 *
 * ## Explicit lifecycle
 *
 * Every job moves through [JobState.Phase.QUEUED] → INSTALLING/UPDATING/
 * REMOVING → VERIFYING and ends in exactly one terminal [JobState.Result] —
 * INSTALLED, UPDATED, REMOVED, FAILED or CANCELLED. [AppInstallJobLifecycle]
 * owns those transitions, so a late exception cannot overwrite a verified
 * result and a terminal job can never write another progress line. The UI's
 * progress bar is gated on [JobState.isActive], which is false for every
 * terminal result.
 *
 * ## What it does NOT do
 *
 *  - It never builds package commands itself: the catalog's own install
 *    command runs through the runtime's exec bridge, exactly as the Commands
 *    grid's tier-2 package lane runs it — which means the operation funnels
 *    through the runtime's [PackageOperationCoordinator] queue and cannot
 *    race a dpkg lock with any other surface. Declared prerequisites are the
 *    one extra step: [AppPrerequisiteManager] resolves them to the
 *    workspace's own [com.fem.linexa.domain.packagemanager.PackageProvider]
 *    and installs missing packages through that same queue before the app
 *    command is allowed to run.
 *  - It never fabricates progress: the published state carries the manager's
 *    own live output lines (a bounded tail), and the honest phase
 *    (queued → installing → verifying → done/failed). No numeric percentage
 *    exists to fake — apt does not report one, so the UI shows real streamed
 *    output instead.
 *  - It never claims success without verification: after the install command
 *    exits 0, [AppInstallProbe] confirms EVERY declared package is present
 *    (or all declared executables resolve) before publishing
 *    [JobState.Result.INSTALLED]. A self-updating app (one that declares an
 *    update command) must additionally report a parseable version through its
 *    own executable — see [AppVersionVerifier]. Removal requires every
 *    package/executable to measure absent.
 *
 * ## Concurrency rules
 *
 *  - One job per app: a second request while the app's job is active is
 *    ignored (the duplicate-install requirement). The check and insertion are
 *    atomic.
 *  - Jobs are keyed by `workspaceId::appId` and carry a unique [JobState.jobId],
 *    so two apps never overwrite each other and a finishing old job cannot
 *    publish into a newer job for the same app.
 *  - Cross-surface safety: actual mutual exclusion against every other
 *    package surface is the runtime exec bridge's job (the coordinator queue);
 *    this class adds the launcher's own per-app de-dup on top.
 *  - Binder swaps: a replaced RuntimeService binder is adopted via
 *    [attachBinder]'s identity check.
 *  - Workspace deletion: [clearWorkspace] removes and cancels every job for a
 *    workspace that no longer exists. It is the only path that drops terminal
 *    job states wholesale — [dismiss] intentionally refuses active jobs and
 *    only drops one finished app at a time.
 *
 * Failure handling: network failures, guest errors and timeouts arrive as the
 * provider/exec failure path — the manager's own message is published, never
 * a generic "failed" alone.
 */
@Singleton
class AppInstallCoordinator @Inject constructor(
    private val probe: AppInstallProbe,
    private val markers: AppPendingMarkerStore,
    private val prerequisites: AppPrerequisiteManager,
    private val updates: AppUpdateManager,
    private val verifier: AppVersionVerifier
) {

    /**
     * The live state of one app's install/uninstall, keyed by
     * `workspaceId + app.id`.
     *
     * [output] is a bounded tail of the package manager's real output — what
     * the compact progress indicator shows while the job is active. [phase]
     * orders the operation's honest stages; [result] is null until the one
     * terminal transition, and [message] carries a human-readable terminal
     * explanation (verification failure, cancellation, thrown error).
     */
    data class JobState(
        val jobId: String,
        val app: LauncherApp,
        val operation: Operation,
        val phase: Phase,
        /** Bounded tail of live output lines (the manager's own text). */
        val output: String = "",
        /** Terminal result of the whole job — null while it runs. */
        val result: Result? = null,
        /** Terminal explanation, when one exists. */
        val message: String? = null,
        /**
         * the measured version before an update (null for install
         * remove and for an update that never measured one). Never fabricated:
         * it is exactly what the app's executable reported.
         */
        val versionBefore: AppPrerequisites.Version? = null,
        /** the measured version after install/update, when verified. */
        val versionAfter: AppPrerequisites.Version? = null
    ) {
        enum class Operation { INSTALL, UPDATE, REMOVE }

        enum class Phase { QUEUED, INSTALLING, UPDATING, VERIFYING, REMOVING }

        enum class Result { INSTALLED, UPDATED, REMOVED, FAILED, CANCELLED }

        val isActive: Boolean get() = result == null

        val isTerminal: Boolean get() = result != null
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val _jobs = MutableStateFlow<Map<String, JobState>>(emptyMap())
    val jobs: StateFlow<Map<String, JobState>> = _jobs.asStateFlow()

    /** In-flight jobs for [workspaceId], for the screen's compact indicator area. */
    fun activeJobs(workspaceId: String): List<JobState> =
        _jobs.value.filterKeys { it.startsWith("$workspaceId::") }
            .map { it.value }
            .filter { it.isActive }

    private var binder: RuntimeBinder? = null

    /** The active coroutine per key, with the job id it belongs to. */
    private val jobsByKey = HashMap<String, ActiveJob>()
    private val lock = Any()
    private val nextJobNumber = AtomicLong(0)

    private data class ActiveJob(val jobId: String, val job: Job)

    /** Adopts the graph's runtime binder (identity-checked, replacement-safe). */
    fun attachBinder(runtimeBinder: RuntimeBinder) {
        if (runtimeBinder === binder) return
        binder = runtimeBinder
    }

    /**
     * Starts installing [app] into [workspaceId] in the background.
     *
     * Declared prerequisites are checked first by [AppPrerequisiteManager];
     * missing ones are installed through the workspace's own package manager.
     * A prerequisite that cannot be provided or is too old stops the job with
     * that specific message — the app's install command never runs.
     *
     * The app's own catalog install command then runs through the exec bridge
     * (the package queue serializes it against every other surface). When the
     * command succeeds, the result is re-verified by probing the app's
     * declared packages/executables before publishing
     * [JobState.Result.INSTALLED].
     */
    fun install(workspaceId: String, app: LauncherApp) {
        startJob(workspaceId, app, JobState.Operation.INSTALL) { b, ws, onLine, onPhase ->
            val command = app.installCommand
                ?: return@startJob JobOutcome(
                    JobState.Result.FAILED,
                    "The catalog declares no install command for this app"
                )
            onPhase(JobState.Phase.INSTALLING)
            if (app.prerequisites.isNotEmpty()) {
                when (val outcome = prerequisites.prepare(b, ws, app, onLine)) {
                    is AppPrerequisiteManager.Outcome.Failed ->
                        return@startJob JobOutcome(JobState.Result.FAILED, outcome.message)
                    is AppPrerequisiteManager.Outcome.Ready -> Unit
                }
            }
            val exit = runPackageCommand(b, ws, command, onLine)
            if (exit != 0) {
                JobOutcome(JobState.Result.FAILED)
            } else {
                onPhase(JobState.Phase.VERIFYING)
                when (probe.measure(b, ws, app)) {
                    AppInstallProbe.State.INSTALLED -> verifyInstalledVersion(b, ws, app)
                    AppInstallProbe.State.NOT_INSTALLED -> JobOutcome(
                        JobState.Result.FAILED,
                        "The install command finished, but the app is incomplete — one or more " +
                            "declared packages are missing. Check the output and try again."
                    )
                    AppInstallProbe.State.UNKNOWN -> JobOutcome(
                        JobState.Result.FAILED,
                        "The install command finished, but the app could not be verified in this workspace."
                    )
                }
            }
        }
    }

    /**
     * updates [app] in [workspaceId] through [AppUpdateManager].
     *
     * The job records the measured versions before and after the update and
     * only publishes [JobState.Result.UPDATED] when the post-update version is
     * readable and not older than the pre-update version (or [minimumVersion]).
     *
     * No durable `app.pending` marker is written for an update: the app stays
     * installed, so after a process death the install-state probe — not a
     * marker — is the authoritative answer. A failed/cancelled update leaves
     * the measured installed state intact.
     */
    fun update(
        workspaceId: String,
        app: LauncherApp,
        minimumVersion: AppPrerequisites.Version? = null
    ) {
        startJob(workspaceId, app, JobState.Operation.UPDATE) { b, ws, onLine, onPhase ->
            val outcome = updates.update(b, ws, app, minimumVersion, onLine) { stage ->
                onPhase(
                    when (stage) {
                        AppUpdateManager.Stage.UPDATING -> JobState.Phase.UPDATING
                        AppUpdateManager.Stage.VERIFYING -> JobState.Phase.VERIFYING
                    }
                )
            }
            when (outcome) {
                is AppUpdateManager.Outcome.Updated -> JobOutcome(
                    result = JobState.Result.UPDATED,
                    message = if (outcome.versionAfter == outcome.versionBefore) {
                        "${app.name} is already up to date (${outcome.versionAfter})."
                    } else {
                        "Updated ${app.name} from ${outcome.versionBefore} to ${outcome.versionAfter}."
                    },
                    versionBefore = outcome.versionBefore,
                    versionAfter = outcome.versionAfter
                )
                is AppUpdateManager.Outcome.Failed ->
                    JobOutcome(JobState.Result.FAILED, outcome.message)
            }
        }
    }

    /**
     * Uninstalls [app] from [workspaceId] using the catalog's own remove
     * command. Verification mirrors [install]: every declared package (or
     * executable) must measure absent before [JobState.Result.REMOVED] is
     * published.
     */
    fun remove(workspaceId: String, app: LauncherApp) {
        startJob(workspaceId, app, JobState.Operation.REMOVE) { b, ws, onLine, onPhase ->
            val command = app.removeCommand
                ?: return@startJob JobOutcome(
                    JobState.Result.FAILED,
                    "The catalog declares no uninstall command for this app"
                )
            onPhase(JobState.Phase.REMOVING)
            val exit = runPackageCommand(b, ws, command, onLine)
            if (exit != 0) {
                JobOutcome(JobState.Result.FAILED)
            } else {
                onPhase(JobState.Phase.VERIFYING)
                when (probe.measure(b, ws, app)) {
                    AppInstallProbe.State.NOT_INSTALLED -> JobOutcome(JobState.Result.REMOVED)
                    AppInstallProbe.State.INSTALLED -> JobOutcome(
                        JobState.Result.FAILED,
                        "The uninstall command finished, but the app still measures as present."
                    )
                    AppInstallProbe.State.UNKNOWN -> JobOutcome(
                        JobState.Result.FAILED,
                        "The uninstall command finished, but the removal could not be verified in this workspace."
                    )
                }
            }
        }
    }

    /**
     * forgets every job and pending marker that belongs to
     * [workspaceId].
     *
     * Called by `WorkspaceDeleter` once the workspace is genuinely gone. A
     * deleted workspace must not leave rows behind in [jobs] (the launcher's
     * progress indicator filters by workspace prefix) or in the durable
     * `app.pending` attribute; without this, a job whose runtime just died
     * would linger as an "active" spinner for a workspace that no longer
     * exists.
     *
     * Ordering: state is removed under [lock] first, then the active jobs are
     * cancelled **outside** the lock. That ordering is deliberate — a job's
     * `finally` republishes into [jobs] and [jobsByKey], so removing first
     * means a cancelled job can never resurrect its entry. Cancellation is
     * best-effort and not joined: the runtime has already been stopped by the
     * deletion path, so this is a signal to a coroutine that can no longer
     * deliver a meaningful result.
     *
     * Terminal job states are removed too. They are intentionally kept in
     * [jobs] after a normal run (so the UI can show the result), which is
     * exactly why a workspace delete, rather than [dismiss], is the only
     * correct cleanup for them.
     *
     * Marker cleanup is fail-open, matching [AppPendingMarkerStore]: the row
     * is normally already deleted, and a storage failure must never turn a
     * completed workspace delete into an error.
     */
    suspend fun clearWorkspace(workspaceId: String) {
        val prefix = "$workspaceId::"
        val cancelled: List<Job>
        synchronized(lock) {
            cancelled = jobsByKey
                .filterKeys { it.startsWith(prefix) }
                .values
                .map { it.job }
            jobsByKey.keys.removeAll { it.startsWith(prefix) }
            _jobs.update { current -> current.filterKeys { !it.startsWith(prefix) } }
        }
        cancelled.forEach { it.cancel() }
        try {
            markers.rewrite(workspaceId, emptyMap())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logger.w(TAG, "could not clear pending markers for $workspaceId: ${e.message}")
        }
    }

    /** Whether an install/uninstall job is currently active for this app. */
    fun isJobActive(workspaceId: String, appId: String): Boolean =
        _jobs.value[keyOf(workspaceId, appId)]?.isActive == true

    /** Drops a finished job's state (the indicator's dismiss action). Active jobs are never dropped. */
    fun dismiss(workspaceId: String, appId: String) {
        val key = keyOf(workspaceId, appId)
        _jobs.update { current ->
            val state = current[key] ?: return@update current
            if (state.isActive) current else current - key
        }
    }

    /**
     * Cancels the active job for this app where technically safe.
     *
     * A package operation mid-flight cannot be safely torn down from outside
     * the guest (a cancelled coroutine leaves dpkg half-configured; the
     * runtime's own `dpkg --configure -a` recovery preflight exists precisely
     * for that). So cancellation is only offered BEFORE the guest command has
     * produced output — once real work started, the job must run to its
     * verified end. A successful cancel publishes the explicit terminal
     * [JobState.Result.CANCELLED] state (never silently deletes the job), so
     * the UI stops immediately and can dismiss the card.
     *
     * Returns whether the job was actually cancelled.
     */
    fun cancelIfSafe(workspaceId: String, appId: String): Boolean {
        val key = keyOf(workspaceId, appId)
        val active: ActiveJob
        val state: JobState
        synchronized(lock) {
            active = jobsByKey[key] ?: return false
            state = _jobs.value[key] ?: return false
        }
        if (!state.isActive) return false
        if (state.output.isNotBlank()) return false
        publish(key, active.jobId) { AppInstallJobLifecycle.cancelled(it) }
        active.job.cancel()
        return true
    }

    // ── implementation ──────────────────────────────────────────────────────

    /**
     * install-time version verification for a self-updating app.
     *
     * Package-managed apps are verified by [AppInstallProbe] alone. An app that
     * declares an update command must also report a measured version: its own
     * executable is the only honest source, and an unmeasurable version is a
     * failed install (not a success with an unknown version).
     */
    private suspend fun verifyInstalledVersion(
        executor: CommandExecutor,
        workspaceId: String,
        app: LauncherApp
    ): JobOutcome {
        if (app.updateCommand == null) {
            return JobOutcome(JobState.Result.INSTALLED)
        }
        return when (
            val verdict = AppVersionRules.verdict(
                app.name,
                verifier.measure(executor, workspaceId, app),
                minimum = null
            )
        ) {
            is AppVersionVerifier.Verdict.Verified -> JobOutcome(
                JobState.Result.INSTALLED,
                versionAfter = verdict.version
            )
            is AppVersionVerifier.Verdict.Failed -> JobOutcome(
                JobState.Result.FAILED,
                "The install command finished, but ${verdict.message}"
            )
        }
    }

    /** One job's terminal data; versions are recorded only when measured. */
    private data class JobOutcome(
        val result: JobState.Result,
        val message: String? = null,
        val versionBefore: AppPrerequisites.Version? = null,
        val versionAfter: AppPrerequisites.Version? = null
    )

    private fun startJob(
        workspaceId: String,
        app: LauncherApp,
        operation: JobState.Operation,
        run: suspend (
            binder: RuntimeBinder,
            workspaceId: String,
            onLine: (String) -> Unit,
            onPhase: (JobState.Phase) -> Unit
        ) -> JobOutcome
    ) {
        val b = binder ?: run {
            Logger.w(TAG, "install(${app.id}) ignored: no binder attached")
            return
        }
        val key = keyOf(workspaceId, app.id)
        val jobId = "job-${nextJobNumber.incrementAndGet()}"
        val startedJob: Job
        synchronized(lock) {
            if (_jobs.value[key]?.isActive == true) {
                Logger.d(TAG, "job for ${app.id} already active — request ignored")
                return
            }
            _jobs.update {
                it + (key to AppInstallJobLifecycle.started(jobId, app, operation))
            }
            startedJob = scope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
                // persist intent BEFORE the guest command runs. If the
                // process dies after this write, the next start finds the
                // marker and reports Interrupted until a probe resolves it.
                // an update writes no marker — the app remains
                // installed and the probe is authoritative (see ADR-30).
                val pendingOperation = operation.toPendingOperation()
                try {
                    if (pendingOperation != null) {
                        val marker = PendingAppOperation(
                            appId = app.id,
                            operation = pendingOperation,
                            sinceEpochMs = System.currentTimeMillis()
                        )
                        try {
                            markers.put(workspaceId, marker)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            // Marker persistence is fail-open: a workspace whose
                            // row cannot be written still runs the operation.
                            Logger.w(TAG, "could not persist pending marker for ${app.id}: ${e.message}")
                        }
                    }
                    try {
                        val outcome = run(
                            b,
                            workspaceId,
                            { line -> publish(key, jobId) { AppInstallJobLifecycle.withOutput(it, line) } },
                            { phase -> publish(key, jobId) { AppInstallJobLifecycle.withPhase(it, phase) } }
                        )
                        publish(key, jobId) {
                            AppInstallJobLifecycle.finished(
                                it,
                                outcome.result,
                                outcome.message,
                                outcome.versionBefore,
                                outcome.versionAfter
                            )
                        }
                    } catch (e: CancellationException) {
                        publish(key, jobId) { AppInstallJobLifecycle.cancelled(it) }
                        throw e
                    } catch (e: Exception) {
                        Logger.e(TAG, "job for ${app.id} failed", e)
                        publish(key, jobId) {
                            AppInstallJobLifecycle.finished(
                                it,
                                JobState.Result.FAILED,
                                e.message ?: "Operation failed"
                            )
                        }
                    }
                } finally {
                    // The job reached a terminal transition (or was cancelled):
                    // the durable marker must not outlive it. A process death
                    // skips this block, which is exactly what makes the marker
                    // an interruption signal.
                    if (pendingOperation != null) {
                        try {
                            markers.clear(workspaceId, listOf(app.id))
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            Logger.w(TAG, "could not clear pending marker for ${app.id}: ${e.message}")
                        }
                    }
                    synchronized(lock) {
                        if (jobsByKey[key]?.jobId == jobId) jobsByKey.remove(key)
                    }
                }
            }
            jobsByKey[key] = ActiveJob(jobId, startedJob)
        }
        startedJob.start()
    }

    /**
     * Runs one catalog package command, streaming each output line into the
     * job's state. Returns the exit code (0 = success). Cancellation is never
     * converted into an exit code.
     */
    private suspend fun runPackageCommand(
        b: RuntimeBinder,
        workspaceId: String,
        command: String,
        onLine: (String) -> Unit
    ): Int = try {
        b.execCommandStreaming(workspaceId, command, onLine = onLine).exitCode
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        onLine(e.message ?: "Operation failed")
        -1
    }

    /**
     * Applies [transform] only to the job identified by [jobId]. This is the
     * guard that keeps a finishing old job from writing into a newer job for
     * the same app.
     */
    private fun publish(
        key: String,
        jobId: String,
        transform: (JobState) -> JobState
    ) {
        _jobs.update { current ->
            val existing = current[key] ?: return@update current
            if (existing.jobId != jobId) return@update current
            val next = transform(existing)
            if (next == existing) current else current + (key to next)
        }
    }

    private fun keyOf(workspaceId: String, appId: String) = "$workspaceId::$appId"

    /**
     * The durable marker an operation writes, or null for operations that must
     * not write one. An update deliberately returns null (ADR-30): the app stays
     * installed throughout, so after a process death the install-state probe —
     * not a marker — is the authoritative answer.
     */
    private fun JobState.Operation.toPendingOperation(): PendingOperation? = when (this) {
        JobState.Operation.INSTALL -> PendingOperation.INSTALL
        JobState.Operation.REMOVE -> PendingOperation.REMOVE
        JobState.Operation.UPDATE -> null
    }

    private companion object {
        const val TAG = "AppInstallCoordinator"
    }
}
