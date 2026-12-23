package com.fem.linexa.service.runtime

import com.fem.linexa.core.logging.Logger
import com.fem.linexa.core.perf.PerfCounters
import com.fem.linexa.core.perf.PerfTrace
import com.fem.linexa.domain.runtime.RuntimeState
import com.fem.linexa.service.runtime.container.RecoverySweepReport
import com.fem.linexa.service.runtime.container.ShutdownIncompleteException
import com.fem.linexa.service.runtime.wakelock.WorkspaceWakeLockManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * service-side single-active-workspace enforcement.
 *
 * Today the "at most ONE Workspace running at any time" invariant is only a
 * navigation property (pop A before push B, `NavGraph.kt`) plus
 * `RuntimeViewModel.onCleared` → `ACTION_STOP` — nothing in the service
 * refuses a second concurrent workspace (audit). This manager makes it a
 * service contract: `ACTION_START` for workspace B while A is active first
 * runs A's full stop sequence (all terminals + runtime) and only then begins
 * B's runtime session (no terminal). START/STOP/RESTART are serialized on a single mutex, so
 * a `START(B)` racing an in-flight `STOP(A)` can never let B open while A is
 * still being torn down (audit: "the manager's mutex + a Stopping
 * transition").
 *
 * The manager is deliberately pure (no Android dependencies) so the
 * serialization / single-active behavior is JVM-testable against the real
 * [com.fem.linexa.service.runtime.container.PRootContainerRuntime] through
 * the fake-PRoot harness. It does NOT own the workspace session coroutine
 * (readiness gate, `awaitExit`, error surfacing stay in [RuntimeService]) — it
 * owns the *transitions*: [requestStart] / [requestStop],
 * the [activeWorkspaceId] gate, and the ONE shared teardown path
 * ([stopWorkspaceLocked]) every stop trigger (ACTION_STOP, notification Stop,
 * workspace leave, restart, gate eviction) funnels through, so the "Stop"
 * notification action can never diverge from a programmatic stop.
 *
 * State discipline (/ audit): the workspace [RuntimeState] stays
 * in [SessionManager] and the per-terminal [com.fem.linexa.domain.runtime.TerminalState]
 * in [WorkspaceTerminalManager]. This class adds only the single-active
 * *reference* — which workspace owns the runtime right now — not a second
 * state machine.
 *
 *  (re-entrancy): [transitionMutex] serializes transitions but does not
 * make a *duplicate* one idempotent. Two starts for the SAME workspace used to
 * run the full start body twice in sequence — a second terminal for a workspace
 * that already had one (the reported phantom terminal), and a second launch
 * coroutine that could then run the destructive unwind against the first one's
 * live session (the reported SIGKILL). [requestStart] now short-circuits to
 * [StartOutcome.AlreadyStarted] when a live session already owns the workspace
 * (Part 16.1: "live" is a runtime-level fact — the gate, the state, the session
 * record and [WorkspaceTerminalManager.isWorkspaceSessionLive] — never the
 * existence of a terminal), and every outcome carries the generation it belongs to so the caller never
 * re-reads it across a suspension boundary. Per-workspace keying comes for free:
 * the guard is a per-workspace predicate, so unrelated workspaces are unaffected
 * beyond the brief serialization the mutex already imposed.
 */
@Singleton
class RuntimeLifecycleManager @Inject constructor(
    private val sessionManager: SessionManager,
    private val workspaceTerminalManager: WorkspaceTerminalManager,
    private val fileManager: WorkspaceFileManager,
    private val runtimeTrace: RuntimeTrace,
    /**
     * the component-health registry. Cleared on the ONE teardown path so
     * a stopped workspace never reports degradations from its last run.
     */
    private val healthRegistry: WorkspaceHealthRegistry,
    /**
     * the Workspace-runtime wake lock. Injected here, and released from
     * [stopWorkspaceLocked], because that method is already documented as the ONE
     * teardown path every stop trigger funnels through (ACTION_STOP, notification
     * Stop, workspace leave, gate eviction, delete). Releasing anywhere else would
     * mean one of those triggers could leave a hold behind, which is the single
     * failure mode this feature must not have.
     */
    private val wakeLockManager: WorkspaceWakeLockManager,
) {

    /**
     * Test-facing constructor: injects a custom teardown bound. The Hilt
     * graph can't provide `Long`, so the timeout is a plain class property
     * defaulted to [DEFAULT_TEARDOWN_TIMEOUT_MS]; production keeps that
     * default, tests shorten it to exercise the deterministic block path.
     */
    constructor(
        sessionManager: SessionManager,
        workspaceTerminalManager: WorkspaceTerminalManager,
        fileManager: WorkspaceFileManager,
        runtimeTrace: RuntimeTrace,
        healthRegistry: WorkspaceHealthRegistry,
        wakeLockManager: WorkspaceWakeLockManager,
        teardownTimeoutMs: Long,
    ) : this(sessionManager, workspaceTerminalManager, fileManager, runtimeTrace, healthRegistry, wakeLockManager) {
        this.teardownTimeoutMs = teardownTimeoutMs
    }

    private var teardownTimeoutMs: Long = DEFAULT_TEARDOWN_TIMEOUT_MS

    /**
     * Budget for the once-per-process startup recovery sweep and the
     * shutdown-marker consumption (filesystem work: stale PROOT_TMP_DIR scopes,
     * tmux sockets, `/proc` scans). Deliberately SMALLER than the stop budget
     * and unchanged from the pre-2026-12-07 value: this runs at the head of a
     * start, under the transition mutex, so a wedged filesystem must cost a
     * start seconds, not tens of seconds.
     */
    private var sweepTimeoutMs: Long = DEFAULT_SWEEP_TIMEOUT_MS

    private val transitionMutex = Mutex()

    /**
     * Phase M0-A: the single wrapper around every [transitionMutex] acquisition.
     * The mutex itself is unchanged — same instance, same acquisition order,
     * same cancellation behavior — this only records wait time before the lock
     * and hold time inside it when capture is enabled.
     */
    private suspend fun <T> withTransitionLock(block: suspend () -> T): T {
        val waitStart = PerfCounters.mutexWaitBegin()
        var acquired = false
        try {
            return transitionMutex.withLock {
                acquired = true
                PerfCounters.mutexWaitEnd(waitStart)
                val holdStart = PerfCounters.mutexHoldBegin()
                try {
                    block()
                } finally {
                    PerfCounters.mutexHoldEnd(holdStart)
                }
            }
        } finally {
            if (!acquired) PerfCounters.mutexWaitAbandoned(waitStart)
        }
    }

    /**
     * per-workspace session generation, bumped at the START of every
     * [requestStart] (inside the mutex, before any suspension). Guards the
     * stale-launchSession-coroutine race: a coroutine that was waiting on
     * [WorkspaceTerminalManager.awaitSessionEnd] when a stop/leave teardown
     * completed it may resume AFTER a replacement session has already opened
     * for the same workspace. Comparing the generation the coroutine captured
     * when its session started against [currentGeneration] tells it it is
     * stale, so it does not close the replacement's terminals, remove its
     * session, clobber its [RuntimeState], or tear the service down.
     */
    private val sessionGenerations = mutableMapOf<String, Long>()

    /**
     * workspaces with unresolved shutdown state (a `.shutdown-pending`
     * marker, unconfirmed stop, or unconfirmed start-failure cleanup). Guarded
     * by [transitionMutex]. These workspaces remain isolated — a start for one
     * is refused without touching its session/gate — while unrelated
     * workspaces stay startable. Cleared only by a confirmed teardown.
     */
    private val isolatedWorkspaces = mutableSetOf<String>()

    /**
     * whether the once-per-process startup recovery sweep has been
     * attempted. Guarded by [transitionMutex]; never reset — the singleton
     * outlives service recreation, so only a genuinely fresh process re-sweeps.
     */
    private var startupSweepDone = false

    private val _activeWorkspaceId = MutableStateFlow<String?>(null)

    /** The workspace whose runtime is currently active, or null. */
    val activeWorkspaceId: StateFlow<String?> = _activeWorkspaceId.asStateFlow()

    /**
     * Start [workspaceId]'s runtime. Serialized. If another workspace is
     * currently active it is stopped *fully* first (all terminals + runtime,
     * [stopWorkspaceLocked]); only when that teardown verifiably completes
     * does [workspaceId] become active and its session begin — the
     * "enter B while A runs ⇒ A fully stopped first" service backstop.
     *
     * On a failed/timed-out eviction teardown the call returns
     * [StartOutcome.Blocked] WITHOUT opening B and WITHOUT changing the gate:
     * the still-active workspace stays recorded so a later start/stop retries
     * its teardown (a deterministic block — never a hidden overlap).
     *
     * **Part 15/16: no terminal is opened here.** Starting a workspace begins its
     * runtime session ([WorkspaceTerminalManager.beginWorkspaceSession]) and
     * nothing else — zero PTYs, zero processes. The caller
     * ([WorkspaceSessionSupervisor]) promotes the session to
     * [RuntimeState.Running] only after its own PTY-less runtime probe succeeds
     * ([WorkspaceTerminalManager.probeRuntime]); the "never report
     * Running on an unverified start" discipline stays in the service. A
     * terminal exists only when the user explicitly opens one.
     *
     *  (re-entrancy): a second start for a workspace that already has a
     * live session returns [StartOutcome.AlreadyStarted] carrying the incumbent's
     * generation — it does NOT re-begin the session, re-create the session
     * record, reset the state to [RuntimeState.Starting] or bump the generation.
     * [transitionMutex] already made two starts *sequential*; what it could not
     * do is make the second one a *no-op*. See [liveStartLocked] for the
     * predicate.
     */
    suspend fun requestStart(workspaceId: String, rootfsPath: String): StartOutcome {
        // Phase M0-A (E0): the request is accepted here. A duplicate start for
        // a workspace that already has a live trace is ignored by the engine,
        // so the incumbent's timestamps are never reset.
        PerfTrace.beginWorkspaceStart(workspaceId)
        return withTransitionLock {
            // the re-entrancy guard runs BEFORE the generation bump, so a
            // redundant start leaves the incumbent's generation — and therefore
            // the incumbent launch coroutine's ownership of the teardown path —
            // completely untouched. Bumping first would invalidate a live,
            // correct session's own unwind on behalf of a call that then goes on
            // to do nothing.
            if (liveStartLocked(workspaceId)) {
                val generation = currentGeneration(workspaceId)
                Logger.w(
                    TAG,
                    "requestStart($workspaceId) IGNORED (re-entrant): a live session already owns this " +
                        "workspace (generation $generation); not starting it again"
                )
                runtimeTrace.record(
                    workspaceId,
                    "requestStart re-entrancy guard: returning the live session (generation $generation)"
                )
                return@withTransitionLock StartOutcome.AlreadyStarted(generation)
            }
            // bump the session generation FIRST — before any suspension
            // that could let a previous launchSession coroutine for THIS
            // workspace resume (its awaitSessionEnd was completed by an earlier
            // stop/leave teardown). The stale coroutine's unwind then sees
            // generation != currentGeneration and leaves the replacement alone.
            // Incrementing at the top also means a start that later fails still
            // invalidates any older coroutine that was waiting — correct, since
            // that coroutine's own teardown already ran and the workspace is
            // being re-owned.
            //
            // the value is captured and handed back in the outcome. The
            // caller used to read it back with a separate currentGeneration()
            // call *after* requestStart returned — a suspension boundary, so two
            // launch coroutines for the same workspace could both read the same
            // (newer) generation and both believe they owned the teardown path.
            val generation = (sessionGenerations[workspaceId] ?: 0L) + 1L
            sessionGenerations[workspaceId] = generation
            runStartupSweepLocked()
            // an unresolved workspace stays isolated. Refuse its start
            // without overwriting its state/session/gate or evicting the
            // current active workspace; unrelated workspaces remain startable.
            if (workspaceId in isolatedWorkspaces) {
                val reason = "Workspace $workspaceId has unresolved shutdown state from a previous run; " +
                    "teardown must be confirmed before it can start again"
                Logger.w(TAG, "requestStart($workspaceId) BLOCKED: unresolved shutdown state (isolated)")
                runtimeTrace.record(workspaceId, "requestStart BLOCKED: workspace isolated by unresolved shutdown state")
                PerfTrace.abandonWorkspace(workspaceId, "isolated-unresolved-shutdown")
                return@withTransitionLock StartOutcome.Blocked(reason, generation)
            }
            val active = _activeWorkspaceId.value
            if (active != null && active != workspaceId) {
                runtimeTrace.record(
                    workspaceId,
                    "RuntimeLifecycleManager gate: stopping active $active before starting $workspaceId"
                )
                val stopped = stopWorkspaceLocked(active)
                if (!stopped) {
                    val reason = "Could not stop active workspace $active (teardown failed/timed out); $workspaceId not started"
                    Logger.w(TAG, "requestStart($workspaceId) BLOCKED: $reason")
                    sessionManager.updateState(workspaceId, RuntimeState.Error(reason))
                    PerfTrace.abandonWorkspace(workspaceId, "blocked-by-active-teardown")
                    return@withTransitionLock StartOutcome.Blocked(active, generation)
                }
            }
            _activeWorkspaceId.value = workspaceId
            sessionManager.createSession(workspaceId, rootfsPath)
            sessionManager.updateState(workspaceId, RuntimeState.Starting)
            try {
                // Part 16.1: the runtime session begins WITHOUT a terminal. The
                // end-of-session signal, the live marker and the session epoch
                // are runtime-level state; no PTY, no hidden shell, no dummy
                // session stands in for the old "T0 is open" evidence.
                workspaceTerminalManager.beginWorkspaceSession(workspaceId)
                StartOutcome.Started(generation)
            } catch (e: CancellationException) {
                PerfTrace.abandonWorkspace(workspaceId, "start-cancelled")
                throw e
            } catch (e: Exception) {
                val reason = e.message ?: "Failed to open session"
                Logger.w(TAG, "requestStart($workspaceId) FAILED: $reason")
                sessionManager.updateState(workspaceId, RuntimeState.Error(reason))
                _activeWorkspaceId.value = null
                PerfTrace.abandonWorkspace(workspaceId, "start-failed")
                // this workspace-wide close is safe *because* of the
                // guard above — it is only reachable when the workspace had no
                // live session to begin with, so it can only be tearing down
                // this attempt's own residue.: cleanup is not swallowed
                // by runCatching — an unconfirmed close keeps the workspace
                // isolated/marked failed and propagates the failure.
                try {
                    workspaceTerminalManager.closeWorkspace(workspaceId)
                } catch (cleanup: ShutdownIncompleteException) {
                    isolatedWorkspaces += workspaceId
                    sessionManager.updateState(
                        workspaceId,
                        RuntimeState.Error("Failed to open session and cleanup is unconfirmed: $reason")
                    )
                    runtimeTrace.record(
                        workspaceId,
                        "requestStart cleanup UNCONFIRMED — workspace isolated: ${cleanup.message}"
                    )
                    Logger.w(TAG, "requestStart($workspaceId) cleanup unconfirmed — isolated: ${cleanup.message}")
                    throw cleanup
                } catch (cleanup: CancellationException) {
                    isolatedWorkspaces += workspaceId
                    sessionManager.updateState(
                        workspaceId,
                        RuntimeState.Error("Failed to open session and cleanup was cancelled before confirmation: $reason")
                    )
                    runtimeTrace.record(
                        workspaceId,
                        "requestStart cleanup CANCELLED before confirmation — workspace isolated"
                    )
                    throw cleanup
                } catch (cleanup: Exception) {
                    isolatedWorkspaces += workspaceId
                    sessionManager.updateState(
                        workspaceId,
                        RuntimeState.Error("Failed to open session and cleanup failed: $reason")
                    )
                    runtimeTrace.record(
                        workspaceId,
                        "requestStart cleanup FAILED — workspace isolated: ${cleanup.message}"
                    )
                    throw ShutdownIncompleteException(
                        "requestStart($workspaceId) cleanup could not confirm teardown",
                        cleanup
                    )
                }
                StartOutcome.Failed(reason, generation)
            }
        }
    }

    /**
     *  / Part 16.1 — the re-entrancy predicate: true when [workspaceId]
     * already has a live runtime session, i.e. a second start would be
     * redundant. Caller must hold [transitionMutex].
     *
     * It no longer asks "is the last-active terminal's PTY alive?" — a Running
     * workspace may legitimately have no terminal at all, so a terminal can
     * neither prove nor disprove that the workspace runs. All four conditions
     * are runtime-level and load-bearing:
     *
     * - **the gate** — a workspace that does not own the runtime is not started,
     *   whatever residue it has;
     * - **[RuntimeState.Starting] or [RuntimeState.Running]** — `Stopping`,
     *   `Stopped` and `Error` are exactly the states a start must be allowed to
     *   recover from (a failed probe lands in `Error`, so one bad start can
     *   never make the workspace permanently unstartable);
     * - **a session record** — the workspace-level bookkeeping must agree that a
     *   session exists;
     * - **a live runtime session** — [WorkspaceTerminalManager.isWorkspaceSessionLive]:
     *   begun by this manager's [requestStart] and not yet ended by
     *   [WorkspaceTerminalManager.closeWorkspace]. This is what a half-torn-down
     *   session fails, replacing the old dead-PTY escape hatch.
     */
    private fun liveStartLocked(workspaceId: String): Boolean {
        if (_activeWorkspaceId.value != workspaceId) return false
        val state = sessionManager.getState(workspaceId)
        if (state !is RuntimeState.Starting && state !is RuntimeState.Running) return false
        if (sessionManager.getSession(workspaceId) == null) return false
        return workspaceTerminalManager.isWorkspaceSessionLive(workspaceId)
    }

    /**
     * Stop [workspaceId]'s runtime. Serialized, idempotent. Stops the workspace
     * whether it is the active one (clearing the gate) or merely holds residual
     * terminals/session (post-eviction cleanup); a fully-stopped workspace is a
     * no-op returning true. Notification Stop, ACTION_STOP and
     * RuntimeViewModel.onCleared all reach this same teardown path.
     *
     * the already-stopped no-op is decided *inside*
     * [stopWorkspaceLocked] (which has always carried the identical check)
     * rather than short-circuited here. It used to be tested twice, and the copy
     * in this method returned before `stopWorkspaceLocked`'s `finally` could run
     * — so a stop of an already-stopped workspace was the one stop path that
     * could leave a wake lock held. Keeping a single gate keeps a single release.
     */
    suspend fun requestStop(workspaceId: String): Boolean {
        return withTransitionLock {
            val active = _activeWorkspaceId.value
            if (active == null || active != workspaceId) {
                val stopped = stopWorkspaceLocked(workspaceId)
                if (stopped) PerfTrace.abandonWorkspace(workspaceId, "stopped")
                return@withTransitionLock stopped
            }
            val stopped = stopWorkspaceLocked(workspaceId)
            if (stopped) {
                _activeWorkspaceId.value = null
                PerfTrace.abandonWorkspace(workspaceId, "stopped")
            }
            stopped
        }
    }

    /**
     * how many times a session has been opened for [workspaceId]
     * (0 = none). Bumped at the start of every [requestStart]. The
     * launchSession coroutine captures this right after a successful start and
     * uses [isCurrentSession] to detect that a newer session replaced it while
     * it was waiting on [WorkspaceTerminalManager.awaitSessionEnd].
     *
     * a launch path must NOT use this to learn its own generation
     * reading it after [requestStart] returns is a read after the transition
     * mutex was released, which is the race this note exists to prevent. Take
     * the value from [StartOutcome.generation] instead. This accessor remains
     * for *comparison* and diagnostics (what the current generation is now).
     */
    fun currentGeneration(workspaceId: String): Long = sessionGenerations[workspaceId] ?: 0L

    /**
     * whether the launchSession coroutine that captured [generation]
     * still owns [workspaceId]'s runtime. False when a newer session was
     * opened for the same workspace (stop-then-immediate-start, double-start)
     * — the stale coroutine must NOT close the replacement's terminals, remove
     * its session, or tear the service down.
     */
    fun isCurrentSession(workspaceId: String, generation: Long): Boolean =
        generation == currentGeneration(workspaceId)

    /**
     * Called by the service when a session coroutine unwinds (its `finally`).
     * Clears the gate ONLY if this workspace is genuinely over ([sessionTrulyOver]).
     * This protects a replacement session opened for the same workspace: the
     * OLD session's `finally` runs AFTER the new session already opened, so it
     * must not clear the gate out from under the replacement (which is still
     * Starting).
     */
    suspend fun sessionEnded(workspaceId: String) {
        withTransitionLock {
            if (_activeWorkspaceId.value == workspaceId && sessionTrulyOver(workspaceId)) {
                _activeWorkspaceId.value = null
            }
        }
    }

    /** Whether [workspaceId]'s runtime is genuinely over (stopped/errored/no session). */
    fun sessionTrulyOver(workspaceId: String): Boolean {
        return when (val state = sessionManager.getState(workspaceId)) {
            is RuntimeState.Stopped, is RuntimeState.Error -> true
            else -> sessionManager.getSession(workspaceId) == null
        }
    }

    /**
     * Tear down every active workspace and clear the gate — the bounded
     * service-teardown entry point used by [RuntimeService.onDestroy]
     * (/ ADR-0006).
     *
     * ends with an unconditional [WorkspaceWakeLockManager.releaseAll].
     * `stopWorkspaceLocked` already releases per workspace, but a hold whose
     * workspace has no session entry left (a state this loop iterates *past*)
     * would survive — and the process is going away, so there would be nothing
     * left to release it.
     */
    suspend fun shutdown() {
        try {
            withTransitionLock {
                // stop every active session AND every isolated workspace
                // (marker-only workspaces from a previous run have no session
                // record to enumerate). Never swallow failures: collect them and
                // propagate a ShutdownIncompleteException after the loop.
                val targets = LinkedHashSet<String>()
                sessionManager.getActiveSessions().forEach { targets += it.workspaceId }
                targets += isolatedWorkspaces
                val failures = LinkedHashMap<String, ShutdownIncompleteException>()
                targets.forEach { workspaceId ->
                    try {
                        val stopped = stopWorkspaceLocked(workspaceId)
                        if (stopped) {
                            PerfTrace.abandonWorkspace(workspaceId, "service-shutdown")
                        } else {
                            failures[workspaceId] = ShutdownIncompleteException(
                                "service shutdown could not confirm teardown of $workspaceId"
                            )
                        }
                    } catch (e: CancellationException) {
                        failures[workspaceId] = ShutdownIncompleteException(
                            "service shutdown of $workspaceId was cancelled before confirmation",
                            e
                        )
                    } catch (e: ShutdownIncompleteException) {
                        failures[workspaceId] = e
                    }
                    if (failures.containsKey(workspaceId)) {
                        // Retain the gate for a failed workspace; a later
                        // transition (stop retry/eviction) must still see it as
                        // the active blocking owner.
                        runtimeTrace.record(
                            workspaceId,
                            "RuntimeLifecycleManager.shutdown RETAINED failed workspace"
                        )
                    }
                }
                val active = _activeWorkspaceId.value
                if (active != null && !failures.containsKey(active)) {
                    _activeWorkspaceId.value = null
                }
                if (failures.isNotEmpty()) {
                    val first = failures.values.first()
                    val summary = failures.entries.joinToString("; ") { (id, e) ->
                        "$id: ${e.message ?: "unconfirmed"}"
                    }
                    if (failures.size == 1) throw first
                    throw ShutdownIncompleteException("service shutdown incomplete: $summary", first)
                }
            }
        } finally {
            wakeLockManager.releaseAll()
        }
    }

    /**
     * the durable record that a service teardown was
     * PENDING when the process went away.
     *
     * [RuntimeService.onDestroy] calls this SYNCHRONOUSLY, before it launches
     * the (now off-Main) teardown: Android may kill the process the moment
     * `onDestroy` returns, and an in-memory-only "what was running" list dies
     * with it. One marker file per still-active workspace —
     * `{workspaceBase}/.shutdown-pending` ([SHUTDOWN_MARKER], content: id,
     * state, timestamp) — survives that kill, and the next process's startup
     * sweep ([runStartupSweepLocked] → [consumeShutdownMarkers]) tears the
     * workspace down properly and removes it.
     *
     * A marker is therefore a *reservation*, not a claim that processes are
     * alive: the normal case is that the launched teardown completes moments
     * later and [stopWorkspaceLocked] clears the marker it is reserving. Only
     * a death (or teardown failure) between write and clear leaves it behind
     * for the sweep.
     *
     * Synchronous by contract (called from a lifecycle callback that must not
     * return before the record exists) and best-effort per workspace: a
     * single unwritable marker is logged, never thrown, so one bad directory
     * cannot prevent the other reservations — or the service teardown — from
     * proceeding.
     */
    fun writeShutdownMarkers() {
        sessionManager.getActiveSessions().forEach { session ->
            runCatching {
                val base = fileManager.getWorkspaceBasePath(session.workspaceId)
                base.mkdirs()
                File(base, SHUTDOWN_MARKER).writeText(
                    "${session.workspaceId} ${session.state::class.simpleName ?: "Unknown"} " +
                        java.time.Instant.now() + "\n"
                )
            }.onFailure {
                Logger.w(TAG, "shutdown marker for ${session.workspaceId} could not be written: ${it.message}")
            }
        }
    }

    /**
     * Clear [workspaceId]'s shutdown marker — called from
     * [stopWorkspaceLocked]'s success path, i.e. exactly when the teardown the
     * marker reserved has actually run. Absent marker → no-op (the normal
     * stop of a workspace that never needed a reservation).
     */
    private fun clearShutdownMarker(workspaceId: String) {
        runCatching { File(fileManager.getWorkspaceBasePath(workspaceId), SHUTDOWN_MARKER).delete() }
            .onFailure { Logger.w(TAG, "shutdown marker for $workspaceId could not be cleared: ${it.message}") }
    }

    /**
     * the startup recovery sweep entry point (audit),
     * serialized on the SAME mutex as every lifecycle transition. Runs once
     * per process (this is a singleton, so the flag survives service
     * recreation within a process — exactly the guard that keeps a later
     * service instance from re-sweeping a live workspace). The sweep is
     * ensured at the head of every start path ([runStartupSweepLocked]) — the
     * service no longer runs it eagerly in `onCreate` (that ran on
     * Main during Activity entry, for sessions that did not exist) — so a
     * START/STOP/RESTART can never race it and a workspace can never open
     * before the sweep finishes. Best-effort and bounded: a partial failure is
     * returned in the report, never thrown, and never blocks a start.
     */
    suspend fun startupSweep(): RecoverySweepReport = withTransitionLock {
        runStartupSweepLocked()
    }

    /**
     * Run the once-per-process recovery sweep, assuming the caller already
     * holds [transitionMutex] (callers: [startupSweep], [requestStart]). Bounded by [sweepTimeoutMs] so a wedged delete can
     * never hang a start transition; the flag is set before the attempt so a
     * failed sweep is never retried on every later start (it is best-effort,
     * and the next fresh process sweeps again).
     */
    private suspend fun runStartupSweepLocked(): RecoverySweepReport {
        if (startupSweepDone) return RecoverySweepReport(0, 0, 0)
        startupSweepDone = true
        val report = withTimeoutOrNull(sweepTimeoutMs) {
            // this is filesystem work (stale PROOT_TMP_DIR scopes,
            // tmux sockets). `requestStart` can run on a Main-dispatched
            // caller, so the sweep must not do its IO there.
            withContext(Dispatchers.IO) {
                runCatching { workspaceTerminalManager.initialize() }.getOrElse {
                    Logger.w(TAG, "startup recovery sweep threw: ${it.message}")
                    RecoverySweepReport(0, 0, 1)
                }
            }
        } ?: RecoverySweepReport(0, 0, 1)
        Logger.i(TAG, "startup recovery sweep: $report")
        consumeShutdownMarkers()
        return report
    }

    /**
     *  +: discover shutdown markers a previous
     * process left behind ([writeShutdownMarkers] wrote them in `onDestroy`).
     *
     *  makes this strictly non-destructive: a fresh process cannot prove
     * the marked workspace's previous process tree/scratch is gone, so it must
     * NOT close/consume the marker here. Instead each marked workspace is added
     * to [isolatedWorkspaces] (preserving its marker and resources) and its
     * start is refused until an explicit stop confirms teardown; unrelated
     * workspaces remain startable. Runs under [transitionMutex] from
     * [runStartupSweepLocked].
     */
    private suspend fun consumeShutdownMarkers() = withContext(Dispatchers.IO) {
        val base = fileManager.getWorkspaceBasePath("")
        val marked = try {
            base.listFiles()?.filter { it.isDirectory && File(it, SHUTDOWN_MARKER).exists() }.orEmpty()
        } catch (e: Exception) {
            Logger.w(TAG, "shutdown-marker discovery failed: ${e.message}")
            emptyList()
        }
        if (marked.isEmpty()) return@withContext
        Logger.w(TAG, "shutdown markers left by a previous process (isolated, preserved): ${marked.joinToString { it.name }}")
        marked.forEach { dir ->
            val workspaceId = dir.name
            isolatedWorkspaces += workspaceId
            runtimeTrace.record(
                workspaceId,
                "RuntimeLifecycleManager startup: unresolved shutdown marker retained — workspace isolated"
            )
        }
    }

    /**
     * The ONE teardown path every stop trigger funnels through. Bounded by
     * [teardownTimeoutMs]: a wedged close must deterministically fail (return
     * false) rather than hang the transition — and a failed teardown propagates
     * up to block any start that depends on it.
     *
     * the workspace's wake lock is released here, in a `finally`, so
     * **every** exit path lets go — including the already-stopped no-op and the
     * timed-out failure. A wedged teardown that kept the CPU awake would be the
     * worst case for this feature: the workspace is unusable *and* the phone
     * never sleeps. The release is after the teardown attempt rather than before
     * it so the lock still covers the (bounded) kill sequence itself.
     */
    private suspend fun stopWorkspaceLocked(workspaceId: String): Boolean {
        try {
            val state = sessionManager.getState(workspaceId)
            if ((state is RuntimeState.Stopped || state is RuntimeState.Error) &&
                _activeWorkspaceId.value != workspaceId &&
                workspaceId !in isolatedWorkspaces &&
                !hasPendingShutdownMarker(workspaceId)
            ) {
                return true
            }
            Logger.i(TAG, "stopWorkspaceLocked($workspaceId) ENTER")
            runtimeTrace.record(workspaceId, "RuntimeLifecycleManager.stopWorkspaceLocked ENTER")
            sessionManager.updateState(workspaceId, RuntimeState.Stopping)
            // 2026-12-07 (workspace stop lifecycle): `closeWorkspaceSessions` is
            // cancellation-insulated, so a budget that fires mid-teardown cannot
            // skip its phases — but it also means `withTimeoutOrNull` returns
            // null only after that teardown has actually finished (it waits for
            // the non-cancellable body). Reporting such a stop as a failure
            // would leave a fully cleaned workspace unusable and block
            // `WorkspaceDeleter`. Track completion explicitly and treat
            // "cleanup finished, budget had already fired" as success. A
            // genuinely wedged teardown never sets the flag and still fails.
            var teardownCompleted = false
            val stopped: Boolean = try {
                withTimeoutOrNull(teardownTimeoutMs) {
                    try {
                        workspaceTerminalManager.closeWorkspace(workspaceId)
                        // DEEP-AUDIT (2026-11-26): stopping the runtime does not
                        // change the workspace's size and is not a read request.
                        // Mark the in-memory generation stale only; the persisted
                        // value stays readable and the next screen revalidates it
                        // in the background. A full invalidate here forced the
                        // next entry's detail build into a blocking multi-GB tree
                        // walk (measured 3 927 ms: the re-entry slowdown).
                        fileManager.markRootfsSizeStale(workspaceId)
                        teardownCompleted = true
                        true
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Logger.w(TAG, "teardown of $workspaceId threw: ${e.message}")
                        false
                    }
                } ?: teardownCompleted
            } catch (e: CancellationException) {
                // Cancellation is never a confirmed shutdown: keep Stopping,
                // session, marker, health and gate, and isolate for retry.
                isolatedWorkspaces += workspaceId
                runtimeTrace.record(workspaceId, "stopWorkspaceLocked CANCELLED before confirmation — workspace isolated")
                throw e
            }
            if (!stopped) {
                val reason = "Teardown of $workspaceId failed or timed out (unconfirmed)"
                Logger.w(TAG, "stopWorkspaceLocked($workspaceId) FAILED — $reason")
                //  fail-closed: retain Stopping, session record, marker,
                // health and gate; isolate the workspace for explicit retry.
                isolatedWorkspaces += workspaceId
                runtimeTrace.record(workspaceId, "stopWorkspaceLocked FAILED (unconfirmed) — retained and isolated")
                return false
            }
            sessionManager.updateState(workspaceId, RuntimeState.Stopped)
            sessionManager.removeSession(workspaceId)
            // a stopped workspace has no components left to degrade
            // forget its health so the next session starts clean.
            healthRegistry.clear(workspaceId)
            // the teardown the marker reserved has now
            // actually run — release the reservation. A marker written by a
            // previous crashed process is consumed here too: an explicit stop
            // of a crash-recovered workspace completes the same teardown.
            clearShutdownMarker(workspaceId)
            isolatedWorkspaces -= workspaceId
            runtimeTrace.record(workspaceId, "stopWorkspaceLocked complete")
            return true
        } finally {
            // scoped to this workspace (a no-op when another workspace
            // holds the lock) and idempotent, so repeated stops are harmless.
            wakeLockManager.releaseFor(workspaceId)
        }
    }

    /** Fail-closed marker check: unreadable marker location is treated as present. */
    private fun hasPendingShutdownMarker(workspaceId: String): Boolean =
        try {
            File(fileManager.getWorkspaceBasePath(workspaceId), SHUTDOWN_MARKER).exists()
        } catch (e: Exception) {
            true
        }

    companion object {
        private const val TAG = "RuntimeLifecycleManager"

        /**
         * Hard upper bound for ONE workspace teardown, used as the last-resort
         * guard against a runtime that genuinely hangs (an unbounded suspension
         * in a backend), **not** as the normal stop duration.
         *
         * 2026-12-07 (workspace stop lifecycle): this was 3 000 ms. That value
         * was smaller than the sum of the teardown's own per-phase bounds, so a
         * completely healthy stop of a workspace with a desktop daemon (or more
         * than one terminal) deterministically hit the bound. Before the runtime
         * made its teardown cancellation-insulated, hitting the bound skipped
         * `killTmuxServer`, `stopAllDaemons` and the workspace `/proc` sweep —
         * leaving the tmux server, Xvnc/XFCE and leftover PRoot hosts alive
         * while the workspace was reported as failed.
         *
         * The phases are now each bounded (terminator grace+hard limits, bounded
         * pty-exit wait, `tmux kill-server`'s 5 s wait, the daemon stop's
         * grace+hard limits), and terminal trees are reaped in parallel, so the
         * worst-case finite teardown is ~19 s:
         * `3.75 s` (one terminal tree + pty exit, independent of terminal
         * count) + `5 s` (tmux) + `5 s` (daemons) + the `/proc` sweep. This
         * budget covers that worst case with room to spare while still making a
         * hung backend fail deterministically.
         *
         * `RuntimeService.TEARDOWN_TIMEOUT_MS` is a different, deliberately
         * smaller number: it is the *Android service-lifecycle* bound around
         * [shutdown] in `onDestroy` (the process is going away; the durable
         * `.shutdown-pending` marker recovers anything a process death
         * interrupts). It is not the user-facing stop budget and, because the
         * workspace teardown is cancellation-insulated, it cannot truncate a
         * committed teardown midway.
         */
        const val DEFAULT_TEARDOWN_TIMEOUT_MS = 20_000L

        /**
         * Bound for the startup recovery sweep / shutdown-marker consumption.
         * Kept at the historical 3 s: these run under the transition mutex at
         * the head of a start, and they are filesystem scans, not process
         * reaping.
         */
        const val DEFAULT_SWEEP_TIMEOUT_MS = 3_000L

        /**
         * the per-workspace file
         * ([WorkspaceFileManager.getWorkspaceBasePath] basis) that marks
         * "service teardown was pending when the previous process ended".
         * Written synchronously by [writeShutdownMarkers], cleared by
         * [stopWorkspaceLocked]'s success path, consumed by the startup sweep.
         */
        const val SHUTDOWN_MARKER = ".shutdown-pending"
    }
}

/**
 * Outcome of a [RuntimeLifecycleManager.requestStart].
 *
 * every variant carries the [generation] the call is associated with, so
 * the caller never has to re-read it with a second, separately-locked
 * [RuntimeLifecycleManager.currentGeneration] call across a suspension boundary.
 * For [Started]/[Failed]/[Blocked] it is the generation this call minted; for
 * [AlreadyStarted] it is the *incumbent's* generation, which this call did not
 * mint and does not own.
 */
sealed interface StartOutcome {

    /** The session generation this outcome belongs to. */
    val generation: Long

    /**
     * The workspace's runtime session has begun (Part 16.1) — with **no**
     * terminal. The caller verifies the runtime with a PTY-less probe and then
     * promotes it to Running.
     */
    data class Started(override val generation: Long) : StartOutcome

    /**
     * a live session already owns this workspace and this start was a
     * re-entrant duplicate (double-tap, a lifecycle callback firing twice, two
     * racing callers). Nothing was opened, nothing was torn down, no state was
     * touched, and [generation] belongs to the *incumbent* launch — so a caller
     * receiving this must NOT run the stop unwind: it does not own the session
     * whose end signal it would otherwise wait for and act on.
     */
    data class AlreadyStarted(override val generation: Long) : StartOutcome

    /** The start failed (the session open threw). */
    data class Failed(val reason: String, override val generation: Long) : StartOutcome

    /** Blocked because an eviction teardown failed/timed out — nothing started. */
    data class Blocked(val reason: String, override val generation: Long) : StartOutcome
}
