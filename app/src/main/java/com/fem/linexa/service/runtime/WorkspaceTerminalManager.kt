package com.fem.linexa.service.runtime

import com.fem.linexa.core.logging.Logger
import com.fem.linexa.domain.runtime.DEFAULT_TERMINAL_ID
import com.fem.linexa.domain.runtime.GlobalTerminalLimitReachedException
import com.fem.linexa.domain.runtime.TerminalExitDescription
import com.fem.linexa.domain.runtime.TerminalLimitReachedException
import com.fem.linexa.domain.runtime.TerminalLimits
import com.fem.linexa.domain.runtime.TerminalState
import com.fem.linexa.domain.runtime.WorkspaceNotRunningException
import com.fem.linexa.domain.settings.SettingsRepository
import com.fem.linexa.service.runtime.container.ContainerRuntime
import com.fem.linexa.service.runtime.container.RecoverySweepReport
import com.fem.linexa.service.runtime.container.ShutdownIncompleteException
import com.fem.linexa.service.runtime.pty.PtySession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * runtime-owned per-terminal bookkeeping for a Workspace, layered
 * above [ContainerRuntime] (which keeps all proot/pty execution — this class
 * never launches a process itself).
 *
 * Owns `Map<workspaceId, Map<terminalId, TerminalSession>>` (audit):
 * one [TerminalSession] per open terminal, a [TerminalState] per terminal
 * (`Starting`/`Running`/`Stopping`/`Stopped`/`Error`) observable through
 * [terminalStates], per-terminal lifecycle isolation ([closeTerminal] tears
 * down exactly one terminal, leaving siblings running) and a workspace-wide
 * teardown primitive ([closeWorkspace]) that closes every terminal and then
 * delegates the workspace-level teardown (tmux hygiene + guest daemons) to
 * [ContainerRuntime.closeWorkspaceSessions].
 *
 * Terminal ids follow audit: charset `[A-Za-z0-9_-]`, per-workspace
 * unique, allocated monotonically (first = [DEFAULT_TERMINAL_ID]), never reused
 * after close within a workspace session (the per-workspace counter is reset
 * only when the workspace closes).
 *
 * ## Part 15–17 (optional, bounded terminals)
 *
 * **A Workspace session and its terminals have independent lifecycles.** The
 * session is begun explicitly ([beginWorkspaceSession], called by
 * [RuntimeLifecycleManager.requestStart]) and ended explicitly
 * ([closeWorkspace]). Starting a Workspace opens **no** terminal; a terminal
 * exists only because somebody asked for one ([openNewTerminal]) and goes away
 * only because somebody closed it or its shell exited. Closing or losing the
 * last terminal leaves zero terminals — the former never-zero-terminals
 * replacement is gone, and no hidden/dummy shell stands in for it.
 *
 * **Per-Workspace limit + global ceiling.** At most
 * [maxTerminalsPerWorkspace] terminal *slots* exist per Workspace — a
 * [SettingsRepository]-backed value (default
 * [TerminalLimits.DEFAULT_PER_WORKSPACE], clamped 3..8) read at check time, so
 * changing the setting applies to the next open without restarting anything.
 * Independently, at most [TerminalLimits.GLOBAL_CEILING] slots may be occupied
 * across **all** workspaces; multiple workspaces must not multiply the
 * OS-level cost.
 *
 * A slot is any id present in [terminalStates] — [TerminalState.Starting] (an
 * in-flight create *is* its reservation), Running, Stopping (still closing) and
 * Error (dead but not yet closed). Both checks and the `Starting` registration
 * happen inside one critical section on [mutex], so N concurrent creates can
 * never pass either check together. A slot is released only when the
 * terminal's state entry is removed: after a completed close, after a clean
 * exit, or after a failed/cancelled create. There is no queue — an over-limit
 * request is rejected immediately with [TerminalLimitReachedException]
 * (workspace) or [GlobalTerminalLimitReachedException] (all workspaces) before
 * any PTY exists.
 *
 * Exit observation: the manager launches one observer per terminal that awaits
 * [PtySession.awaitExit] and transitions the terminal to [TerminalState.Error]
 * (unexpected death) / [TerminalState.Stopped] (clean exit) — the per-terminal
 * counterpart of RuntimeService's workspace-level exit handling. An intentional
 * close cancels the observer *before* destroying the pty, so a requested close
 * can never be misread as an unexpected death. Observers only ever update
 * terminal state — the workspace-level [com.fem.linexa.domain.runtime.RuntimeState]
 * stays with [SessionManager] (/ audit).
 */
@Singleton
class WorkspaceTerminalManager @Inject constructor(
    private val containerRuntime: ContainerRuntime,
    private val runtimeTrace: RuntimeTrace,
    private val settingsRepository: SettingsRepository
) {

    private val mutex = Mutex()

    /** Clock for exit classification; replaceable in tests (not injected: Hilt cannot provide it). */
    internal var nowProvider: () -> Instant = { Instant.now() }

    /** workspaceId → terminalId → live session record. Only mutated under [mutex]. */
    private val _terminalSessions = MutableStateFlow<Map<String, Map<String, TerminalSession>>>(emptyMap())

    /** workspaceId → terminalId → current TerminalState. Only mutated under [mutex]. */
    private val _terminalStates = MutableStateFlow<Map<String, Map<String, TerminalState>>>(emptyMap())

    /**
     * workspaceId → terminalId of the most recently *viewed*
     * terminal, kept so the runtime notification's Open action can restore
     * the last-active session. Set by [openTerminal] (a freshly opened
     * terminal is the active one) and [markTerminalActive] (the Terminal
     * screen records which terminal it renders). A StateFlow (not a plain
     * map) so it is safe to read from any thread — the notification is built
     * on the service's Main dispatcher while this is mutated under [mutex].
     * Only mutated under [mutex].
     */
    private val _lastActiveTerminals = MutableStateFlow<Map<String, String>>(emptyMap())

    /** Per-terminal exit observers, cancelled on intentional close. Under [mutex]. */
    private val observers = mutableMapOf<String, MutableMap<String, Job>>()

    /** Per-workspace monotonic id counter. Under [mutex]. Reset on workspace close. */
    private val nextTerminalCounters = mutableMapOf<String, Int>()

    /**
     * every terminal id that has been opened during the workspace's
     * current session, including already-closed ones. [nextTerminalId] skips
     * these, which is what makes "never reused after close" hold even for
     * terminals opened with an explicit id (which leave the counter untouched —
     * the launch path and every test that opens a specific id). Without it,
     * closing a workspace's only terminal freed its id again and the next
     * allocation was handed back the id it had just closed. Cleared with the
     * rest of the session state on [closeWorkspace]. Under [mutex].
     */
    private val usedTerminalIds = mutableMapOf<String, MutableSet<String>>()

    /**
     * The rootfs path each workspace's terminals were opened with, remembered
     * so [restartTerminal] can re-open an errored terminal under the same id
     * without the caller supplying it again. Recorded when a terminal is
     * registered, dropped on [closeWorkspace]. Under [mutex].
     *
     * (Until Part 15 this also fed the never-zero-terminals replacement
     * open; that rule no longer exists.)
     *
     * The shell is not remembered because it is not this layer's to know:
     * [ContainerRuntime.openTerminal] resolves the launch shell itself from the
     * rootfs + `config.yaml` (`PRootContainerRuntime.resolveLaunchShell`).
     */
    private val rootfsPaths = mutableMapOf<String, String>()

    /**
     * Finding 011 — terminal ids opened with `asRoot = true` in the current
     * workspace session, so a restart keeps the elevation the user asked for.
     *
     * The elevation cannot be re-derived from the pty: a dead session has no
     * inspectable credentials, and the error state carries no privilege bit.
     * It is tracked from the moment the open is attempted (not just on success)
     * so a root shell that failed to open can still be restarted as root.
     * Cleared with the rest of the session state on [closeWorkspace]; a normal
     * open of the same id clears a stale entry. Under [mutex].
     */
    private val rootTerminals = mutableMapOf<String, MutableSet<String>>()

    /**
     * Explicit OPTIONAL normal-user (`linexa`) terminals opened via
     * [openNormalUserTerminal] / [RuntimeBinder.openNormalUserTerminal].
     * Default/root terminals never appear here. Remembered per id so a restart
     * keeps the explicit normal-user choice instead of silently turning root
     * (or vice versa). Cleared with the rest of the session state.
     */
    private val normalUserTerminals = mutableMapOf<String, MutableSet<String>>()

    /**
     * Workspaces whose *runtime session* is live: [beginWorkspaceSession] (or a
     * trusted direct [openTerminal]) ran and no [closeWorkspace] has run since.
     *
     * This is the runtime-level "this Workspace is running" identity that
     * replaced "the last-active terminal's PTY is alive" (Part 16.1): it does
     * not depend on any terminal existing. It is NOT a third state machine —
     * the workspace [com.fem.linexa.domain.runtime.RuntimeState] stays in
     * [SessionManager] — it is the predicate that decides whether a terminal
     * may still be created in a workspace, so a create racing a teardown can
     * never resurrect a terminal in a workspace that is going away.
     *
     * Mutated only under [mutex]; a concurrent set because
     * [isWorkspaceSessionLive] is read without the lock by the (non-suspending)
     * re-entrancy predicate of [RuntimeLifecycleManager].
     */
    private val liveWorkspaces: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /**
     * workspaces whose teardown has been requested and not yet
     * confirmed. Live terminals/session bookkeeping stays in place until
     * [ContainerRuntime.closeWorkspaceSessions] confirms the whole tree is
     * gone; while this gate is set, new/refresh opens are refused so a create
     * cannot resurrect a terminal in a workspace that is going away. Retained
     * on failed/unconfirmed teardown so the close can be retried, and cleared
     * only in the confirmed-success bookkeeping block.
     */
    private val stoppingWorkspaces: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /**
     * Monotonic per-workspace session epoch, bumped by every [beginWorkspaceSession].
     * A create request captures it ([sessionEpoch]) before it suspends and
     * passes it back to [openNewTerminal]; if the workspace was stopped and
     * restarted in between, the epochs differ and the stale request is refused
     * instead of silently creating a terminal in the replacement session.
     * Never reset (survives [closeWorkspace]) so a stale value can never match
     * a later session. Written only under [mutex].
     */
    private val sessionEpochs = ConcurrentHashMap<String, Long>()

    /**
     * Terminals closed while their open was still in flight (record-less, still
     * [TerminalState.Starting]). A late-arriving open consults this and destroys
     * the pty it just created instead of registering it in a closed workspace
     * (close-race hygiene — audit matrix). Persists until that id is next
     * opened, so an in-flight open can never leak a terminal into a closed
     * workspace.
     */
    private val closedDuringStart = mutableSetOf<Pair<String, String>>()

    /**
     * the workspace-level "session over" signal, decoupled from any
     * one terminal's pty. Completes with `null` when the workspace is closed
     * intentionally ([closeWorkspace] / teardown — stop/close/leave/restart/
     * gate eviction) — that is its ONLY completion. NO terminal exit completes
     * it — not any terminal exiting on its own, not [closeTerminal] — so the
     * workspace runtime and every sibling terminal outlive any individual
     * terminal (terminal lifecycle ≠ workspace lifecycle). Under [mutex]; ONE
     * deferred per session. It is never removed on completion — a completed
     * signal is kept so any (even late) [awaitSessionEnd] waiter observes the
     * ended session instead of minting a fresh never-completing one — and it is
     * replaced with a fresh uncompleted deferred when the NEXT session begins
     * ([beginWorkspaceSession]). Opening a terminal no longer creates or
     * replaces it: with optional terminals, "the first terminal opened" is not
     * a session boundary.
     */
    private val workspaceEnd = mutableMapOf<String, CompletableDeferred<Int?>>()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** Per-terminal state, keyed workspace then terminal id. */
    val terminalStates: StateFlow<Map<String, Map<String, TerminalState>>> = _terminalStates.asStateFlow()

    /**
     * The live terminal records, keyed workspace then terminal id.
     *
     * The Sessions segment reads this to enumerate real sessions (id, pty pid,
     * state, creation time) instead of inferring them from terminal state.
     * Emitted under [mutex] like every other mutation of the session map.
     */
    val terminalSessions: StateFlow<Map<String, Map<String, TerminalSession>>> =
        _terminalSessions.asStateFlow()

    /**
     * 2026-08-30 (Issues 4+7 — the notification's Open target must never go
     * stale): the same map [lastActiveTerminalId] reads, as a flow. The
     * foreground service collects this so the notification's Open deep link
     * is rebuilt whenever the user switches the terminal they are viewing —
     * previously the Open action kept the terminal id it was built with
     * (usually T0) until some unrelated content change happened to repost,
     * so tapping the notification while already viewing T1 retargeted the
     * overlay back to T0: a session switch (detach/attach flash) on what
     * must be a same-destination no-op. StateFlow conflation keeps this
     * honest: re-recording the SAME terminal emits nothing, so repeated
     * attaches cannot churn the notification.
     */
    val lastActiveTerminals: StateFlow<Map<String, String>> = _lastActiveTerminals.asStateFlow()

    /**
     * the startup recovery sweep entry (audit): called once per
     * fresh process, on first bind, BEFORE any workspace opens. Scans for
     * stale per-workspace runtime scratch (PROOT_TMP_DIR scopes, tmux sockets)
     * left by a process that died abnormally and releases it — the runtime
     * analog of [com.fem.linexa.service.installer.InstallRecoveryManager]'s
     * interrupted-install sweep. A fresh process has no live sessions, so
     * nothing the sweep deletes can belong to a running workspace; the actual
     * reclamation is delegated to [ContainerRuntime.startupRecoverySweep]
     * (this layer never launches processes or owns the tmp/socket primitives).
     *
     * Serialization is the lifecycle manager's job ([RuntimeLifecycleManager]
     * runs this under its transition mutex, once per process, before the first
     * START/RESTART). Best-effort: partial failures are reported, never thrown.
     */
    suspend fun initialize(): RecoverySweepReport {
        val report = containerRuntime.startupRecoverySweep()
        Logger.i(TAG, "initialize (startup recovery sweep): $report")
        return report
    }

    /**
     * Begin [workspaceId]'s runtime session — the explicit, terminal-independent
     * "this Workspace is now running" marker (Part 16.1). Called by
     * [RuntimeLifecycleManager.requestStart] under its transition mutex after
     * the gate is taken and **instead of** the old unconditional "open T0".
     *
     * Idempotent for an already-live session (no epoch bump, no new end
     * signal). For a new session it (a) installs a fresh, uncompleted
     * [workspaceEnd] signal so [awaitSessionEnd] blocks until the *next*
     * explicit teardown rather than returning the previous session's completed
     * signal, (b) bumps the session epoch so create requests issued against an
     * earlier session are refused, and (c) marks the session live so terminals
     * may be created.
     *
     * Opens no PTY, spawns no process and allocates no terminal id.
     */
    suspend fun beginWorkspaceSession(workspaceId: String): Long = mutex.withLock {
        beginSessionLocked(workspaceId)
    }

    private fun beginSessionLocked(workspaceId: String): Long {
        val existing = workspaceEnd[workspaceId]
        if (workspaceId in liveWorkspaces && existing != null && !existing.isCompleted) {
            return sessionEpochs[workspaceId] ?: 0L
        }
        if (existing == null || existing.isCompleted) {
            workspaceEnd[workspaceId] = CompletableDeferred()
        }
        liveWorkspaces += workspaceId
        val epoch = (sessionEpochs[workspaceId] ?: 0L) + 1L
        sessionEpochs[workspaceId] = epoch
        Logger.i(TAG, "beginWorkspaceSession $workspaceId epoch=$epoch (no terminal opened)")
        runtimeTrace.record(workspaceId, "WorkspaceTerminalManager.beginWorkspaceSession epoch=$epoch")
        return epoch
    }

    /**
     * Whether [workspaceId] has a live runtime session in this manager — the
     * terminal-independent re-entrancy evidence for
     * [RuntimeLifecycleManager.requestStart]. True from [beginWorkspaceSession]
     * until [closeWorkspace], with or without any terminal. Lock-free read.
     */
    fun isWorkspaceSessionLive(workspaceId: String): Boolean = workspaceId in liveWorkspaces

    /**
     * The workspace's current session epoch (0 when it never had a session).
     * Capture this *before* suspending and hand it to [openNewTerminal] so a
     * create that outlives a stop/start cycle is rejected as stale.
     */
    fun sessionEpoch(workspaceId: String): Long = sessionEpochs[workspaceId] ?: 0L

    /**
     * How many terminal slots [workspaceId] currently occupies — every id in
     * [terminalStates] (starting, running, stopping, errored). This is exactly
     * the quantity the limit is enforced against; the UI mirrors it.
     */
    fun terminalCount(workspaceId: String): Int =
        (_terminalStates.value[workspaceId].orEmpty().keys + _terminalSessions.value[workspaceId].orEmpty().keys).size

    /**
     * The per-workspace terminal cap **right now**. Reads the settings-backed
     * value synchronously (in-memory, no disk I/O) and clamps defensively, so a
     * setting changed while terminals are open applies to the next create.
     */
    val maxTerminalsPerWorkspace: Int
        get() = TerminalLimits.clampPerWorkspace(settingsRepository.currentTerminalLimit())

    /** The setting as a flow, so UI mirrors update without recreating anything. */
    val terminalLimit: Flow<Int> =
        settingsRepository.observeTerminalLimit().map { TerminalLimits.clampPerWorkspace(it) }

    /** The fixed all-workspace ceiling the runtime enforces alongside the setting. */
    val globalTerminalLimit: Int get() = TerminalLimits.GLOBAL_CEILING

    /**
     * Terminal slots occupied across every workspace — the quantity the global
     * ceiling is enforced against. Reads immutable StateFlow snapshots; called
     * under [mutex] by the capacity check and lock-free by diagnostics/tests.
     */
    fun globalTerminalCount(): Int = totalOccupiedLocked()

    private fun totalOccupiedLocked(): Int {
        val workspaceIds = _terminalStates.value.keys + _terminalSessions.value.keys
        return workspaceIds.sumOf { workspaceId ->
            (_terminalStates.value[workspaceId].orEmpty().keys +
                _terminalSessions.value[workspaceId].orEmpty().keys).size
        }
    }

    /**
     * next terminal id for [workspaceId], allocated monotonically within
     * the workspace session (first = `"T0"`), never reused after close. Resets
     * when the workspace closes, so a fresh workspace session starts at `"T0"`.
     *
     * Part 15: nothing allocates "T0" at launch any more — the first id is
     * handed to whichever terminal the user opens first. Ids already in use
     * for the workspace are skipped and the counter advanced past them, and a
     * used id stays out of the allocator for the rest of the workspace session
     * ([usedTerminalIds] remembers already-closed ids too).
     *
     * Production create paths use [openNewTerminal], which allocates *inside*
     * the same critical section as the limit check so a rejected request does
     * not burn an id; this standalone allocator remains for trusted callers
     * and tests that open a specific id through [openTerminal].
     */
    suspend fun nextTerminalId(workspaceId: String): String = mutex.withLock {
        allocateTerminalIdLocked(workspaceId)
    }

    private fun allocateTerminalIdLocked(workspaceId: String): String {
        val inUse = _terminalSessions.value[workspaceId].orEmpty().keys +
            _terminalStates.value[workspaceId].orEmpty().keys +
            usedTerminalIds[workspaceId].orEmpty()
        var n = nextTerminalCounters[workspaceId] ?: 0
        while ("T$n" in inUse) {
            n++
        }
        nextTerminalCounters[workspaceId] = n + 1
        return "T$n"
    }

    /**
     * Create a brand-new terminal for the user — the one production create
     * path (Terminal screen, App launcher, shortcut cards, Root Shell).
     *
     * Everything that must be atomic is done in ONE critical section on
     * [mutex] before any PTY exists, in this order: the session is live → the
     * request is not from an earlier session ([expectedEpoch]) → a slot is
     * free → an id is allocated → the slot is claimed by registering
     * [TerminalState.Starting]. Only then is the (slow, unlocked) container
     * launch run. Consequently:
     *
     * - N concurrent calls can never exceed the limit — each sees the others'
     *   `Starting` entries (no queue; the over-limit call fails at once);
     * - a rejected call allocates no id and starts no process;
     * - a failed or cancelled launch removes its `Starting` entry in a
     *   `finally`-equivalent, so the slot is released exactly when the attempt
     *   is truly over. Unlike a restart, a failed *create* leaves no Error
     *   terminal behind: the user asked for a new terminal, did not get one, and
     *   is told why by the exception, while the previous sessions are untouched;
     * - a [closeWorkspace] that lands mid-launch tombstones the id, so the late
     *   PTY is destroyed instead of registered in a closed workspace.
     *
     * @return the new terminal's id.
     * @throws WorkspaceNotRunningException the workspace has no live session, or
     *   [expectedEpoch] is from an earlier session.
     * @throws TerminalLimitReachedException the workspace already holds its
     *   configured maximum number of terminal slots.
     * @throws GlobalTerminalLimitReachedException all workspaces together hold
     *   [TerminalLimits.GLOBAL_CEILING] slots (this workspace may still have
     *   room under its own setting).
     */
    suspend fun openNewTerminal(
        workspaceId: String,
        rootfsPath: String,
        asRoot: Boolean = false,
        expectedEpoch: Long? = null,
        persistenceRequest: Boolean = false,
        /**
         * Root-first (2026-12-23): explicit optional normal-user (`linexa`)
         * request. Never defaulted on; default creation paths leave it false
         * and open as root.
         */
        normalUser: Boolean = false
    ): String {
        val terminalId = mutex.withLock {
            if (workspaceId in stoppingWorkspaces) {
                runtimeTrace.record(workspaceId, "openNewTerminal REJECTED: workspace teardown is stopping")
                throw WorkspaceNotRunningException(workspaceId, "The workspace is stopping.")
            }
            if (workspaceId !in liveWorkspaces) {
                runtimeTrace.record(workspaceId, "openNewTerminal REJECTED: workspace session is not live")
                throw WorkspaceNotRunningException(workspaceId)
            }
            if (expectedEpoch != null && expectedEpoch != (sessionEpochs[workspaceId] ?: 0L)) {
                runtimeTrace.record(workspaceId, "openNewTerminal REJECTED: stale request (epoch $expectedEpoch)")
                throw WorkspaceNotRunningException(
                    workspaceId,
                    "This request belongs to an earlier session of the workspace."
                )
            }
            checkCapacityLocked(workspaceId, terminalId = null)
            val id = allocateTerminalIdLocked(workspaceId)
            claimSlotLocked(workspaceId, id, asRoot, normalUser)
            id
        }
        launchClaimedTerminal(
            workspaceId,
            rootfsPath,
            terminalId,
            asRoot,
            normalUser = normalUser,
            removeFailedSlot = true,
            persistenceRequest = persistenceRequest
        )
        return terminalId
    }

    /**
     * Open a terminal under an explicit [terminalId] — the **trusted primitive**
     * (restart of an errored terminal, tests, direct runtime callers). User-facing
     * creation must use [openNewTerminal]; this one deliberately keeps the
     * historical semantics so [restartTerminal] still preserves window identity:
     *
     * - reopening an id that already holds a slot replaces its session in place
     *   (W1 replace-on-open) and does not count as an additional terminal;
     * - a launch failure leaves the terminal in [TerminalState.Error] (a
     *   restartable card), not removed;
     * - if the workspace has no session yet it is begun implicitly. It never
     *   revives a session that [closeWorkspace] ended *unless* nothing begins
     *   one explicitly — which is why production never calls it for creation.
     *
     * The per-workspace setting and the global ceiling apply here too (a *new*
     * id beyond either is rejected before launch).
     *
     * State sequence: [TerminalState.Starting] → [TerminalState.Running].
     */
    suspend fun openTerminal(
        workspaceId: String,
        rootfsPath: String,
        terminalId: String = DEFAULT_TERMINAL_ID,
        asRoot: Boolean = false,
        persistenceRequest: Boolean = false,
        normalUser: Boolean = false
    ): PtySession {
        require(isValidTerminalId(terminalId)) {
            "invalid terminal id '$terminalId' (§9.1: [A-Za-z0-9_-])"
        }
        mutex.withLock {
            if (workspaceId in stoppingWorkspaces) {
                runtimeTrace.record(workspaceId, "openTerminal REJECTED: workspace teardown is stopping")
                throw WorkspaceNotRunningException(workspaceId, "The workspace is stopping.")
            }
            if (workspaceId !in liveWorkspaces) beginSessionLocked(workspaceId)
            checkCapacityLocked(workspaceId, terminalId)
            // A fresh open supersedes a prior close of this id.
            claimSlotLocked(workspaceId, terminalId, asRoot, normalUser)
        }
        return launchClaimedTerminal(
            workspaceId,
            rootfsPath,
            terminalId,
            asRoot,
            normalUser = normalUser,
            removeFailedSlot = false,
            persistenceRequest = persistenceRequest
        )
    }

    /**
     * Enforces both budgets under [mutex], in order:
     *
     *  1. a replace-on-open ([terminalId] already holds a slot) is always
     *     allowed and consumes no new slot — restart must not need a spare;
     *  2. the workspace's settings-backed cap;
     *  3. [TerminalLimits.GLOBAL_CEILING] across every workspace.
     *
     * The workspace check comes first because it is the more specific advice
     * ("close a terminal here"); the global error is only surfaced when this
     * workspace still has room. Caller must hold [mutex].
     */
    private fun checkCapacityLocked(workspaceId: String, terminalId: String?) {
        val occupied = _terminalStates.value[workspaceId].orEmpty().keys +
            _terminalSessions.value[workspaceId].orEmpty().keys
        if (terminalId != null && terminalId in occupied) return
        val limit = maxTerminalsPerWorkspace
        if (occupied.size >= limit) {
            Logger.w(TAG, "terminal limit reached for $workspaceId (${occupied.size}/$limit): $occupied")
            runtimeTrace.record(workspaceId, "terminal open REJECTED: limit $limit reached (${occupied.size} slots)")
            throw TerminalLimitReachedException(workspaceId, limit)
        }
        val globalLimit = TerminalLimits.GLOBAL_CEILING
        val globalOccupied = totalOccupiedLocked()
        if (globalOccupied >= globalLimit) {
            Logger.w(TAG, "global terminal limit reached ($globalOccupied/$globalLimit) while opening in $workspaceId")
            runtimeTrace.record(
                workspaceId,
                "terminal open REJECTED: global limit $globalLimit reached ($globalOccupied slots across workspaces)"
            )
            throw GlobalTerminalLimitReachedException(globalLimit)
        }
    }

    /**
     * Claim the slot for [terminalId]: remember elevation, drop any previous
     * record/observer of the id and publish [TerminalState.Starting]. This is
     * the reservation — it is what [checkCapacityLocked] counts. Caller must
     * hold [mutex].
     */
    private fun claimSlotLocked(
        workspaceId: String,
        terminalId: String,
        asRoot: Boolean,
        normalUser: Boolean = false
    ) {
        closedDuringStart.remove(workspaceId to terminalId)
        // Finding 011: remember elevation from the attempt itself, so a
        // root shell that fails before registration can be restarted as
        // root. Root-first (2026-12-23): the default non-normalUser session
        // is root, so only the explicit normal-user choice needs its own set.
        if (normalUser) {
            normalUserTerminals.getOrPut(workspaceId) { mutableSetOf() } += terminalId
            rootTerminals[workspaceId]?.remove(terminalId)
        } else {
            normalUserTerminals[workspaceId]?.remove(terminalId)
            if (asRoot) {
                rootTerminals.getOrPut(workspaceId) { mutableSetOf() } += terminalId
            } else {
                rootTerminals[workspaceId]?.remove(terminalId)
            }
        }
        // Replacing an existing terminal: drop its record + cancel its
        // observer so the old pty's exit can't transition state after the
        // replacement. ContainerRuntime.openTerminal destroys the old pty.
        cancelObserverLocked(workspaceId, terminalId)
        removeSessionLocked(workspaceId, terminalId)
        setStateLocked(workspaceId, terminalId, TerminalState.Starting)
        Logger.i(TAG, "openTerminal $workspaceId/$terminalId → Starting")
        runtimeTrace.record(workspaceId, "WorkspaceTerminalManager.openTerminal ENTER terminalId=$terminalId")
    }

    /**
     * The unlocked half of every open: launch through [ContainerRuntime], then
     * register (ownership handoff) or release the claimed slot.
     *
     * [removeFailedSlot] — true for brand-new creates: a failed launch removes
     * the `Starting` entry (and the elevation record) so the slot is free and
     * no phantom terminal remains; false for restarts, which keep the Error
     * card.
     */
    private suspend fun launchClaimedTerminal(
        workspaceId: String,
        rootfsPath: String,
        terminalId: String,
        asRoot: Boolean,
        removeFailedSlot: Boolean,
        persistenceRequest: Boolean = false,
        normalUser: Boolean = false
    ): PtySession {
        val pty = try {
            if (normalUser) {
                containerRuntime.openNormalUserTerminal(
                    workspaceId,
                    rootfsPath,
                    terminalId,
                    persistenceRequest = persistenceRequest
                )
            } else {
                containerRuntime.openTerminal(
                    workspaceId,
                    rootfsPath,
                    terminalId,
                    asRoot = asRoot,
                    persistenceRequest = persistenceRequest
                )
            }
        } catch (e: ShutdownIncompleteException) {
            // an unconfirmed open rollback leaves a live/unresolved
            // process tree (and possibly its PTY slot) behind. Keep the
            // Starting reservation and elevation record so a retry / workspace
            // stop still accounts for it; never mark the slot free.
            Logger.w(
                TAG,
                "openTerminal $workspaceId/$terminalId rollback unconfirmed — retaining slot: ${e.message}"
            )
            throw e
        } catch (e: CancellationException) {
            // CC-001: the opener was cancelled before the runtime handed back a
            // pty (the runtime destroys anything it created on that path). This
            // is not an error the user should see: drop the transient Starting
            // record instead of leaving a phantom terminal behind.
            withContext(NonCancellable) {
                mutex.withLock {
                    if (!closedDuringStart.contains(workspaceId to terminalId)) {
                        removeStateLocked(workspaceId, terminalId)
                        if (removeFailedSlot) {
                            rootTerminals[workspaceId]?.remove(terminalId)
                            normalUserTerminals[workspaceId]?.remove(terminalId)
                        }
                    }
                }
            }
            throw e
        } catch (e: Exception) {
            mutex.withLock {
                if (!closedDuringStart.contains(workspaceId to terminalId)) {
                    if (removeFailedSlot) {
                        // A failed create releases its reservation: no Error
                        // terminal is left behind to hold a slot.
                        removeStateLocked(workspaceId, terminalId)
                        rootTerminals[workspaceId]?.remove(terminalId)
                        normalUserTerminals[workspaceId]?.remove(terminalId)
                        runtimeTrace.record(
                            workspaceId,
                            "terminal create FAILED terminalId=$terminalId (slot released): ${e.message}"
                        )
                    } else {
                        setStateLocked(workspaceId, terminalId, TerminalState.Error(e.message ?: "Failed to open terminal"))
                    }
                }
            }
            throw e
        }

        var abort = false
        // CC-001: once the runtime has returned a live pty, registration is
        // the ownership handoff and must not be interrupted. If the caller's
        // job was cancelled in the gap, a suspending `mutex.withLock` would
        // throw before recording the session and strand the pty. The block is
        // short and non-suspending apart from the lock, so making it
        // NonCancellable preserves cancellation semantics everywhere else.
        withContext(NonCancellable) {
            mutex.withLock {
            if (closedDuringStart.contains(workspaceId to terminalId) ||
                workspaceId in stoppingWorkspaces ||
                workspaceId !in liveWorkspaces
            ) {
                // The terminal was closed while this open was in flight (or the
                // workspace session ended): destroy the pty we just created and
                // leave the terminal closed rather than registering it in a
                // closed workspace. Do not drop the Stopping reservation until
                // the confirmed-only close below succeeds.
                setStateLocked(workspaceId, terminalId, TerminalState.Stopping)
                abort = true
            } else {
                val session = TerminalSession(
                    workspaceId = workspaceId,
                    terminalId = terminalId,
                    ptySession = pty,
                    state = TerminalState.Running,
                    createdAt = Instant.now()
                )
                _terminalSessions.value = _terminalSessions.value + (
                    workspaceId to (_terminalSessions.value[workspaceId].orEmpty() + (terminalId to session))
                )
                setStateLocked(workspaceId, terminalId, TerminalState.Running)
                // Remember the launch rootfs for restartTerminal.
                rootfsPaths[workspaceId] = rootfsPath
                // this id is spent for the rest of the session, even
                // after it closes.
                usedTerminalIds.getOrPut(workspaceId) { mutableSetOf() } += terminalId
                // a freshly opened terminal is the one the user is
                // looking at — it becomes the workspace's last-active terminal
                // (the notification Open action restores it).
                _lastActiveTerminals.value = _lastActiveTerminals.value + (workspaceId to terminalId)
                observers.getOrPut(workspaceId) { mutableMapOf() }[terminalId] = scope.launch {
                    observeExit(workspaceId, terminalId, pty)
                }
                Logger.i(TAG, "openTerminal $workspaceId/$terminalId → Running pid=${pty.pid}")
                runtimeTrace.record(workspaceId, "WorkspaceTerminalManager.openTerminal EXIT terminalId=$terminalId pid=${pty.pid}")
            }
        }
        }

        if (abort) {
            // Destroy only the pty THIS open created; a concurrent reopen may
            // already have replaced it in the container (W1 replace-on-open).
            val current = containerRuntime.getTerminal(workspaceId, terminalId)
            if (current == null || current.id == pty.id) {
                try {
                    containerRuntime.closeTerminal(workspaceId, terminalId)
                } catch (e: ShutdownIncompleteException) {
                    // Keep the Stopping state/reservation so the unresolved
                    // pty slot can still be retried/stopped; never report the
                    // closed-while-starting terminal as freed.
                    Logger.w(
                        TAG,
                        "abort close for $workspaceId/$terminalId unconfirmed — retaining slot: ${e.message}"
                    )
                    throw e
                }
            }
            withContext(NonCancellable) {
                mutex.withLock {
                    closedDuringStart.remove(workspaceId to terminalId)
                    removeStateLocked(workspaceId, terminalId)
                }
            }
            throw IllegalStateException("Terminal $workspaceId/$terminalId was closed while starting")
        }
        return pty
    }

    /**
     * Part 16.2 — a **PTY-less** runtime health probe: one bounded, non-interactive
     * `true` through [ContainerRuntime.exec]. It proves what "the Workspace
     * runtime is usable" actually means in the PRoot architecture — the bootstrap
     * binaries are in place, PRoot can launch against this rootfs, the guest's
     * loader/shell resolve, and the host-side guest repair pipeline (`/tmp`,
     * `/run`, user account, dpkg state) converged — without creating a
     * terminal, a hidden shell or any process that outlives the call.
     *
     * Returns a failure (never throws, except for cancellation) when the exec
     * fails, exits non-zero, or exceeds [RUNTIME_PROBE_TIMEOUT_MS].
     */
    suspend fun probeRuntime(workspaceId: String, rootfsPath: String): RuntimeProbeResult {
        val result = try {
            withTimeoutOrNull(RUNTIME_PROBE_TIMEOUT_MS) {
                containerRuntime.exec(workspaceId, rootfsPath, "true")
            }
        } catch (e: ShutdownIncompleteException) {
            // an unconfirmed probe must propagate rather than being
            // converted into a generic "probe failed" result that would hide
            // a retained/unresolved process tree or scratch resource.
            throw e
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return RuntimeProbeResult(false, "probe threw ${e.javaClass.simpleName}: ${e.message}")
        } ?: return RuntimeProbeResult(false, "probe timed out after ${RUNTIME_PROBE_TIMEOUT_MS / 1000}s")
        return if (result.exitCode == 0) {
            RuntimeProbeResult(true, "ok")
        } else {
            val detail = (result.error.ifBlank { result.output }).trim().takeLast(600)
            RuntimeProbeResult(false, "probe exited ${result.exitCode}" + if (detail.isNotEmpty()) ": $detail" else "")
        }
    }

    /**
     * suspend until the workspace session is over, then return how
     * it ended — always `null`, because the signal completes ONLY on an
     * explicit [closeWorkspace] / teardown. NO terminal exit completes it —
     * not [closeTerminal], not T0 (or any terminal) exiting on its own — so
     * the workspace runtime outlives its terminals, and this is the signal
     * RuntimeService's session watcher awaits instead of any terminal pty's
     * `awaitExit`. Safe to call before anything is open (the signal is created
     * on demand) and idempotent for concurrent waiters of the same workspace.
     */
    suspend fun awaitSessionEnd(workspaceId: String): Int? {
        val deferred = mutex.withLock {
            workspaceEnd.getOrPut(workspaceId) { CompletableDeferred() }
        }
        return deferred.await()
    }

    /**
     * Tear down exactly one terminal of a workspace. Cancels its exit observer
     * first (so the intentional close can't be misread as an unexpected death),
     * marks [TerminalState.Stopping], destroys the pty via
     * [ContainerRuntime.closeTerminal], then forgets the terminal (its id is
     * not reused within the workspace session —). Leaves sibling terminals
     * and the workspace runtime untouched. Idempotent.
     *
     * **Part 15 — closing never replaces.** Closing the LAST terminal leaves the
     * workspace with zero terminals: the workspace session stays live, runtime
     * state, services and ownership are untouched, and no replacement terminal
     * is opened (the old never-zero-terminals rule,, was removed). Only
     * this terminal's pty/tmux/observer/state are released, which frees its
     * slot under the per-workspace limit.
     */
    suspend fun closeTerminal(workspaceId: String, terminalId: String) {
        var ptyToDestroy: PtySession? = null
        mutex.withLock {
            cancelObserverLocked(workspaceId, terminalId)
            val existing = _terminalSessions.value[workspaceId]?.get(terminalId)
            ptyToDestroy = existing?.ptySession
            if (existing != null) {
                // Keep the record in place until the container confirms the
                // component tree is gone; only the state advances to Stopping.
                setSessionStateLocked(workspaceId, terminalId, TerminalState.Stopping)
            } else {
                // Still Starting (open in flight): tombstone it so the late
                // open destroys its pty instead of registering.
                closedDuringStart += (workspaceId to terminalId)
            }
            setStateLocked(workspaceId, terminalId, TerminalState.Stopping)
            Logger.i(TAG, "closeTerminal $workspaceId/$terminalId → Stopping")
            runtimeTrace.record(workspaceId, "WorkspaceTerminalManager.closeTerminal terminalId=$terminalId → Stopping")
        }
        try {
            if (ptyToDestroy != null) {
                containerRuntime.closeTerminal(workspaceId, terminalId)
            }
        } catch (e: ShutdownIncompleteException) {
            // Unconfirmed teardown: retain the session record, Stopping state,
            // elevation and last-active bookkeeping so a retry can re-address
            // the same PTY/slot/scratch.
            Logger.w(
                TAG,
                "closeTerminal $workspaceId/$terminalId unconfirmed — retaining record/state: ${e.message}"
            )
            throw e
        } catch (t: Throwable) {
            // A cancellation or backend failure is not a confirmed close either:
            // retain the bookkeeping rather than freeing a slot whose process
            // tree may still be alive.
            Logger.w(
                TAG,
                "closeTerminal $workspaceId/$terminalId failed — retaining record/state: ${t.message}"
            )
            throw t
        }
        withContext(NonCancellable) {
            mutex.withLock {
                removeSessionLocked(workspaceId, terminalId)
                // Finding 011: the id is spent; its elevation record goes with it.
                rootTerminals[workspaceId]?.remove(terminalId)
                normalUserTerminals[workspaceId]?.remove(terminalId)
                // if the closed terminal was the last-active one, the
                // notification target falls back to the most recently opened
                // remaining terminal (or is dropped when none remain).
                recomputeLastActiveLocked(workspaceId)
                removeStateLocked(workspaceId, terminalId)
                Logger.i(TAG, "closeTerminal $workspaceId/$terminalId closed")
                runtimeTrace.record(
                    workspaceId,
                    "WorkspaceTerminalManager.closeTerminal terminalId=$terminalId closed"
                )
            }
        }
    }

    /**
     * Close every terminal of a workspace and tear the workspace down — the
     * workspace-wide teardown primitive (stop/restart/leave all terminate the
     * whole workspace, not one terminal). Cancels each observer, marks each
     * [TerminalState.Stopping], destroys every pty, then delegates the
     * workspace-level teardown (tmux hygiene + guest daemons) to
     * [ContainerRuntime.closeWorkspaceSessions]. Forgets the whole workspace
     * (records, states, id counter), so a fresh session starts clean at `"T0"`.
     * Idempotent and safe when nothing is open.
     */
    suspend fun closeWorkspace(workspaceId: String) {
        mutex.withLock {
            stoppingWorkspaces += workspaceId
            val sessions = _terminalSessions.value[workspaceId].orEmpty()
            sessions.keys.forEach { terminalId ->
                cancelObserverLocked(workspaceId, terminalId)
                setSessionStateLocked(workspaceId, terminalId, TerminalState.Stopping)
                setStateLocked(workspaceId, terminalId, TerminalState.Stopping)
            }
            // Terminals still Starting (record-less) must not let a late-arriving
            // open register into the closed workspace.
            (_terminalStates.value[workspaceId].orEmpty().keys - sessions.keys).forEach { terminalId ->
                closedDuringStart += (workspaceId to terminalId)
            }
            // an explicit teardown ends the workspace session — the ONLY
            // completion of the end signal (always null; a terminal exit never
            // completes it), so any awaitSessionEnd waiter unblocks as
            // "Stopped", never as a crash.: completion is deferred to the
            // confirmed-success block below; an unconfirmed teardown must not
            // wake the session watcher as if the workspace had actually ended.
            Logger.i(TAG, "closeWorkspace $workspaceId ENTER terminals=${sessions.keys.sorted()}")
            runtimeTrace.record(workspaceId, "WorkspaceTerminalManager.closeWorkspace ENTER terminals=${sessions.keys.sorted()}")
        }
        // Destroy every pty through the container, then the workspace-wide
        // teardown (tmux + daemons). Outside the manager mutex: this suspends
        // into ContainerRuntime and must not hold the manager lock across it.
        try {
            containerRuntime.closeWorkspaceSessions(workspaceId)
        } catch (e: ShutdownIncompleteException) {
            // Unconfirmed workspace teardown: retain terminal records/Stopping
            // states, counters, rootfs/elevation bookkeeping, stopping gate and
            // live marker so the stop can be retried against the same slots.
            Logger.w(
                TAG,
                "closeWorkspace $workspaceId unconfirmed — retaining terminal state: ${e.message}"
            )
            throw e
        } catch (t: Throwable) {
            // Any other failure/cancellation is also not a confirmed shutdown:
            // retain state rather than freeing slots whose trees may live.
            Logger.w(
                TAG,
                "closeWorkspace $workspaceId failed — retaining terminal state: ${t.message}"
            )
            throw t
        }
        withContext(NonCancellable) {
            mutex.withLock {
                // only confirmed teardown ends the session and releases
                // the launch/stopping gates. A failed attempt keeps the lived
                // marker + gate so a retry remains possible.
                workspaceEnd.getOrPut(workspaceId) { CompletableDeferred() }.complete(null)
                liveWorkspaces -= workspaceId
                stoppingWorkspaces -= workspaceId
                _terminalSessions.value = _terminalSessions.value - workspaceId
                _terminalStates.value = _terminalStates.value - workspaceId
                _lastActiveTerminals.value = _lastActiveTerminals.value - workspaceId
                observers.remove(workspaceId)
                nextTerminalCounters.remove(workspaceId)
                usedTerminalIds.remove(workspaceId)
                // forget the workspace's launch rootfs with the rest
                // of its session state — a fresh session records its own on
                // open.
                rootfsPaths.remove(workspaceId)
                // Finding 011: elevation is session state too.
                rootTerminals.remove(workspaceId)
                normalUserTerminals.remove(workspaceId)
                Logger.i(TAG, "closeWorkspace $workspaceId complete")
                runtimeTrace.record(workspaceId, "WorkspaceTerminalManager.closeWorkspace complete")
            }
        }
    }

    /**
     * The live pty for one terminal of a workspace, or null if the terminal is
     * not open (unknown, closed, stopped or errored). The provisioning seam the
     * Terminal UI (and [RuntimeBinder]) uses to resolve a terminal's session.
     */
    fun getPtySession(workspaceId: String, terminalId: String): PtySession? {
        val session = _terminalSessions.value[workspaceId]?.get(terminalId) ?: return null
        return when (session.state) {
            is TerminalState.Starting, is TerminalState.Running -> session.ptySession
            else -> null
        }
    }

    /**
     * Finding 011 — the pty record retained for a terminal, including one that
     * is no longer live (Error/Stopped), or null when there is none.
     *
     * [getPtySession] is deliberately live-only: an errored terminal must not
     * resolve a session for rendering or input. Diagnostics still need the dead
     * emulator's screen, which the record keeps until the terminal is closed or
     * replaced, so this is a separate reach. Callers must treat the result as
     * evidence, never as a session they may write to or restart.
     */
    fun getRetainedPtySession(workspaceId: String, terminalId: String): PtySession? =
        _terminalSessions.value[workspaceId]?.get(terminalId)?.ptySession

    /**
     * Finding 011 — restart a terminal that is in [TerminalState.Error] under
     * the **same id**, preserving its window/tab identity.
     *
     * The re-open goes through the trusted [openTerminal] primitive (same id,
     * replace-on-open, does not consume an extra slot): the old pty is destroyed
     * by the container's replace-on-open, the old exit observer is cancelled,
     * and the terminal transitions Starting → Running. Because the id does not
     * change, the UI's window list keeps its position and title, and no
     * `createdTerminal` navigation is needed.
     *
     * Deliberately narrow:
     *  - by default only an **Error** terminal can be restarted. Restarting a
     *    Running shell would be a remote kill with no confirmation, and a
     *    Stopped or closed terminal has no recovery card to act from.
     *  - [allowRunning] is the one explicit opt-in: Finding 019's no-output
     *    banner restarts a live-but-silent pty after the user presses its
     *    Restart button. The button *is* the confirmation, so the default
     *    refusal below still protects every other caller.
     *  - it does not auto-retry. The audit's "do not auto-restart" is honoured
     *    at the only two callers (both explicit buttons).
     *  - elevation is preserved via [rootTerminals], so a Root Shell restarts
     *    as root and a normal shell never gains privilege.
     *
     * @param allowRunning when true, a live [TerminalState.Running] terminal may
     *   be replaced. Only the no-output banner passes this; all other callers
     *   keep the strict Error-only behaviour.
     * @throws IllegalStateException when the terminal is not in Error (or
     *   Running with [allowRunning]) or the workspace has no recorded launch
     *   rootfs (nothing to restart into).
     */
    suspend fun restartTerminal(
        workspaceId: String,
        terminalId: String,
        rootfsPathOverride: String? = null,
        allowRunning: Boolean = false
    ): PtySession {
        val rootfsPath: String
        val asRoot: Boolean
        val normalUser: Boolean
        mutex.withLock {
            val state = _terminalStates.value[workspaceId]?.get(terminalId)
            check(state is TerminalState.Error || (allowRunning && state is TerminalState.Running)) {
                // this text is shown verbatim in the restart-failure
                // dialog, so it must read as an explanation, not an internal
                // diagnostic. The state itself is logged by the caller.
                if (state is TerminalState.Running) {
                    "This terminal is still running."
                } else {
                    "This terminal cannot be restarted right now."
                }
            }
            // The override lets a first terminal that failed before any
            // successful open (so no launch path was ever recorded) still be
            // restarted; the binder resolves it from the workspace layout.
            rootfsPath = rootfsPathOverride ?: rootfsPaths[workspaceId]
                ?: error("This workspace has no installed root filesystem to open.")
            asRoot = rootTerminals[workspaceId]?.contains(terminalId) == true
            normalUser = normalUserTerminals[workspaceId]?.contains(terminalId) == true
        }
        Logger.i(TAG, "restartTerminal $workspaceId/$terminalId allowRunning=$allowRunning asRoot=$asRoot normalUser=$normalUser")
        runtimeTrace.record(
            workspaceId,
            "WorkspaceTerminalManager.restartTerminal terminalId=$terminalId allowRunning=$allowRunning asRoot=$asRoot normalUser=$normalUser"
        )
        return openTerminal(
            workspaceId,
            rootfsPath,
            terminalId,
            asRoot = asRoot,
            normalUser = normalUser
        )
    }

    /**
     * the terminal the runtime notification's Open action should
     * restore for [workspaceId]: the most recently *viewed* open terminal
     * (recorded by [openTerminal] / [markTerminalActive]); if that one was
     * closed, the most recently *opened* open terminal ([TerminalSession.createdAt],
     * the W3 activity ordering); if no terminal is open (e.g. the workspace
     * is still Starting, or — Part 15 — the workspace legitimately has none), the
     * workspace default [DEFAULT_TERMINAL_ID] as an inert *hint* for the
     * notification deep link: a link to an id that is not open lands on the
     * Terminal screen's empty state. When any terminal is open it never returns
     * a closed/unknown id. Thread-safe (reads immutable
     * StateFlow snapshots).
     */
    fun lastActiveTerminalId(workspaceId: String): String {
        val sessions = _terminalSessions.value[workspaceId].orEmpty()
        val recorded = _lastActiveTerminals.value[workspaceId]
        if (recorded != null && sessions.containsKey(recorded)) return recorded
        return sessions.maxByOrNull { it.value.createdAt }?.key ?: DEFAULT_TERMINAL_ID
    }

    /**
     * record the terminal the user is currently viewing in
     * [workspaceId] (called by the Terminal screen when it attaches/renders a
     * terminal). This is what makes the notification's Open action restore
     * the "last active session" instead of always the default T0. Best-effort
     * and idempotent: a terminal id that is not currently open is ignored
     * (never a fallback to another terminal).
     */
    suspend fun markTerminalActive(workspaceId: String, terminalId: String) {
        mutex.withLock {
            if (_terminalSessions.value[workspaceId]?.containsKey(terminalId) == true) {
                _lastActiveTerminals.value = _lastActiveTerminals.value + (workspaceId to terminalId)
                Logger.i(TAG, "markTerminalActive $workspaceId/$terminalId")
            }
        }
    }

    /**
     * after a terminal was removed from [workspaceId], keep the
     * last-active record pointing at a real open terminal: if the recorded
     * last-active was the closed one, fall back to the most recently opened
     * remaining terminal; with nothing left, drop the record. Caller must
     * hold [mutex].
     */
    private fun recomputeLastActiveLocked(workspaceId: String) {
        val sessions = _terminalSessions.value[workspaceId].orEmpty()
        if (sessions.isEmpty()) {
            _lastActiveTerminals.value = _lastActiveTerminals.value - workspaceId
            return
        }
        val recorded = _lastActiveTerminals.value[workspaceId]
        if (recorded != null && sessions.containsKey(recorded)) return
        val fallback = sessions.maxByOrNull { it.value.createdAt }?.key ?: return
        _lastActiveTerminals.value = _lastActiveTerminals.value + (workspaceId to fallback)
    }

    /**
     * Per-terminal exit observer: suspends on [PtySession.awaitExit] and
     * transitions the terminal to [TerminalState.Error] (unexpected death) or
     * [TerminalState.Stopped] (clean exit). Only acts when [pty] is still the
     * manager's live session for the id — a reopen/close cancels this observer
     * and must never let a stale pty transition the current session.
     *
     *  bug-fix — **post-exit bookkeeping mirrors [closeTerminal]'s,
     * but ONLY for a clean exit (`exitCode == 0`):** when the pty exits with
     * status 0 (user typed `exit`), the dead terminal is removed from BOTH
     * [_terminalStates] and [_terminalSessions] (so `TerminalsViewModel.items`
     * reflects its absence — the screen's existing sibling-fallback at
     * `WorkspaceTerminalPanel.LaunchedEffect(terminalItems, activeTerminalId)`
     * then switches to a live sibling in place), [_lastActiveTerminals] is
     * recomputed so the next notification-tap restores a *live* terminal
     * rather than the dead one, and — because `_terminalSessions` is now
     * genuinely empty when this was the workspace's last terminal —
     * the workspace is left with zero terminals — a valid state (Part 15): no
     * replacement is opened, the panel shows its empty state with an explicit
     * "Open terminal" action, and the freed slot can be re-used.
     *
     * **An unexpected exit (`exitCode != 0` — a crash or SIGKILL) does NONE
     * of the above.** It stays in both `_terminalStates` and
     * `_terminalSessions`, exactly like the pre-Phase-6b behavior. This is
     * deliberate, not an oversight: built [TerminalState.Error]'s
     * `killedBySigkill` flag and the [com.fem.linexa.ui.screens.terminal.TerminalKilledNotice]
     * footer specifically so a SIGKILLed terminal's placeholder is *seen* by
     * the user, with actionable content, rather than silently disappearing.
     * An earlier version of this fix pruned and auto-switched away from
     * *every* exit, including `Error` — which meant a SIGKILLed terminal was
     * replaced by a sibling (or a fresh replacement) before the user ever
     * saw the notice, undoing that entire feature. Auto-fallback is a
     * correct UX for "nothing to show" (`Stopped`); it is the wrong UX for
     * "something failed and you should know why" (`Error`). A crashed
     * terminal stays visible — in the panel if it was active, and in the
     * session overview either way — until the user acts on it explicitly
     * (switches away, or closes it via the overview's X, which goes through
     * [closeTerminal] and prunes it the same way an explicit close always
     * has).
     *
     * **Why the clean-exit case was a bug before this fix:** the original
     * version only transitioned state to `Stopped`/`Error` and stopped
     * there. The dead terminal stayed in `_terminalSessions` (so
     * `terminalItems` still contained it), the sibling-fallback effect did
     * NOT fire (its predicate `terminalItems.none { it.terminalId ==
     * activeTerminalId }` was false because the dead terminal was still in
     * the list), no replacement fired (none exists any more) (it was
     * only wired into [closeTerminal], and even if called here would have
     * seen a non-empty `_terminalSessions` because of the same stale entry),
     * and the panel sat on the dead id painting `LinexaBlobProgress` +
     * "Stopped" until the user manually picked another session. The user's
     * complaint — "exiting a terminal shows a loading page with progress,
     * whereas it should go back to the previous terminal if one exists, or
     * open a new terminal if not" — is exactly this gap, and is fixed for
     * `exitCode == 0` only.
     */
    private suspend fun observeExit(workspaceId: String, terminalId: String, pty: PtySession) {
        // Finding 027: null means "no status was obtained". The previous `-1`
        // sentinel was indistinguishable from a genuine SIGHUP (waitpid reports
        // signal deaths as -N), so it would have been rendered as a signal death
        // by TerminalExitDescription. An unobserved exit is reported as exactly
        // that, below.
        val exitCode: Int? = try {
            pty.awaitExit()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
        var wasCleanExit = false
        mutex.withLock {
            val current = _terminalSessions.value[workspaceId]?.get(terminalId)
            if (current?.ptySession !== pty) return@withLock
            // A shell the user left with `exit` returns the status of their LAST
            // command (e.g. 130 after a Ctrl+C'd `apt list`); that is a deliberate
            // exit, not a crash. Launch failures (126/127, or anything that dies
            // within seconds) and signal deaths still land in Error below.
            val uptimeMillis = java.time.Duration.between(current.createdAt, nowProvider()).toMillis()
            if (TerminalExitDescription.isDeliberateShellExit(exitCode, uptimeMillis)) {
                wasCleanExit = true
                setStateLocked(workspaceId, terminalId, TerminalState.Stopped)
                setSessionStateLocked(workspaceId, terminalId, TerminalState.Stopped)
                Logger.i(TAG, "terminal $workspaceId/$terminalId exited deliberately (code $exitCode, up ${uptimeMillis}ms) → Stopped")
                runtimeTrace.record(workspaceId, "Terminal $terminalId exited code=$exitCode (deliberate) → Stopped")
                // do NOT prune the record/state yet. The clean exit must
                // still be confirmed by the container (slot/scratch/process
                // tree gone); pruning waits for that confirmation below.
            } else {
                // Finding 027: one pure table owns the vocabulary. The raw
                // status stays on the state and in the reason; the hint adds the
                // next step without asserting a cause the status cannot prove.
                val description = exitCode?.let(TerminalExitDescription::of)
                val reason = description?.reason(terminalId)
                    ?: "Terminal $terminalId exited unexpectedly (exit status unavailable)"
                // carry the raw exit status alongside the reason so the
                // UI can tell a SIGKILL (-9, almost always the OS reclaiming
                // memory) apart from an ordinary crash. This is additive
                // *diagnosis* only — the transition itself is unchanged, and
                // still per-terminal: a killed terminal never drives the
                // workspace or its siblings anywhere (see the note below).
                //
                // Deliberately NOT pruned and NOT auto-switched away from —
                // see this function's doc comment. An Error terminal (crash
                // or SIGKILL) stays in both _terminalStates and
                // _terminalSessions exactly as before, so its
                // message (and, for SIGKILL, the TerminalKilledNotice
                // footer) stays visible until the user explicitly moves away
                // from or closes it.
                val error = TerminalState.Error(
                    reason = reason,
                    exitCode = exitCode,
                    hint = description?.hint,
                    exitKind = description?.kind,
                    signalNumber = description?.signalNumber
                )
                setStateLocked(workspaceId, terminalId, error)
                setSessionStateLocked(workspaceId, terminalId, error)
                val status = exitCode?.toString() ?: "unavailable"
                Logger.w(TAG, "terminal $workspaceId/$terminalId exited code=$status → Error (kept visible, not pruned)")
                runtimeTrace.record(workspaceId, "Terminal $terminalId exited code=$status → Error (kept visible, not pruned)")
            }
            // terminal lifecycle ≠ workspace lifecycle. A terminal's
            // natural exit transitions ONLY that terminal's state — it never
            // completes the workspace session signal, so the workspace and its
            // sibling terminals stay alive. The workspace session ends only on
            // an explicit closeWorkspace (stop/close/leave). Genuine failures
            // stay observable here — the Error state above is surfaced through
            // terminalStates and logged/traced — just without destroying the
            // workspace.
            Logger.i(TAG, "workspace $workspaceId terminal $terminalId exited code=${exitCode ?: "unavailable"} → workspace session continues (terminal/workspace independence)")
            runtimeTrace.record(workspaceId, "Terminal $terminalId exited code=${exitCode ?: "unavailable"}; workspace session continues")
        }
        if (wasCleanExit) {
            // Newly found while fixing the above: a clean exit reaching this
            // point had never called containerRuntime.closeTerminal, unlike
            // the explicit-X-button path (closeTerminal() above), which
            // means the terminal's PROOT_TMP_DIR scope
            // (bootstrapManager.releaseProotTmpDir, allocated per-terminal —
            // see PRootContainerRuntime.closeTerminal's own
            // comment) was never released on a natural exit, only on an
            // explicit close.: prune only after the container confirms
            // the slot/scratch/process tree is gone; an unconfirmed close
            // retains the Stopped record/state for a retry.
            val current = containerRuntime.getTerminal(workspaceId, terminalId)
            if (current != null && current.id != pty.id) return
            try {
                containerRuntime.closeTerminal(workspaceId, terminalId)
            } catch (e: ShutdownIncompleteException) {
                Logger.w(
                    TAG,
                    "clean exit cleanup for $workspaceId/$terminalId unconfirmed — retaining record/state: ${e.message}"
                )
                return
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                Logger.w(
                    TAG,
                    "clean exit cleanup for $workspaceId/$terminalId failed — retaining record/state: ${t.message}"
                )
                return
            }
            withContext(NonCancellable) {
                mutex.withLock {
                    val record = _terminalSessions.value[workspaceId]?.get(terminalId)
                    if (record?.ptySession !== pty) return@withLock
                    //  bug-fix (corrected) — a clean exit is "nothing
                    // left to show", so drop the dead terminal from BOTH the
                    // public state map (_terminalStates, which the UI's
                    // sibling-fallback keys on) AND the dispatch map
                    // (_terminalSessions, which the dispatch lookups read) and
                    // recompute last-active.
                    removeSessionLocked(workspaceId, terminalId)
                    removeStateLocked(workspaceId, terminalId)
                    recomputeLastActiveLocked(workspaceId)
                    Logger.i(TAG, "terminal $workspaceId/$terminalId pruned after clean exit — UI sibling-fallback will take over")
                    runtimeTrace.record(workspaceId, "Terminal $terminalId pruned after clean exit — sibling-fallback takes over")
                }
            }
            // Part 15: NO replacement. If the exited terminal was the
            // workspace's last, the workspace now has zero terminals — a valid,
            // stable state. The terminal's slot was freed above.
        }
    }

    private fun cancelObserverLocked(workspaceId: String, terminalId: String) {
        observers[workspaceId]?.remove(terminalId)?.cancel()
    }

    private fun setStateLocked(workspaceId: String, terminalId: String, state: TerminalState) {
        _terminalStates.value = _terminalStates.value + (
            workspaceId to (_terminalStates.value[workspaceId].orEmpty() + (terminalId to state))
        )
    }

    /**
     * Keeps the [TerminalSession] record's state in sync with [_terminalStates]
     * — without this the record can outlive the pty it references with a stale
     * `Running` and [getPtySession] would keep resolving a dead pty (a
     * stopped/errored terminal must not resolve a session).
     */
    private fun setSessionStateLocked(workspaceId: String, terminalId: String, state: TerminalState) {
        val session = _terminalSessions.value[workspaceId]?.get(terminalId) ?: return
        val updated = session.copy(state = state)
        _terminalSessions.value = _terminalSessions.value + (
            workspaceId to (_terminalSessions.value[workspaceId].orEmpty() + (terminalId to updated))
        )
    }

    private fun removeStateLocked(workspaceId: String, terminalId: String) {
        val ws = _terminalStates.value[workspaceId] ?: return
        val next = ws - terminalId
        _terminalStates.value = if (next.isEmpty()) {
            _terminalStates.value - workspaceId
        } else {
            _terminalStates.value + (workspaceId to next)
        }
    }

    private fun removeSessionLocked(workspaceId: String, terminalId: String) {
        val ws = _terminalSessions.value[workspaceId] ?: return
        val next = ws - terminalId
        _terminalSessions.value = if (next.isEmpty()) {
            _terminalSessions.value - workspaceId
        } else {
            _terminalSessions.value + (workspaceId to next)
        }
    }

    private companion object {
        const val TAG = "WorkspaceTerminalManager"

        /** Upper bound for the PTY-less runtime probe; a hung probe must not wedge startup. */
        const val RUNTIME_PROBE_TIMEOUT_MS = 30_000L

        /** terminal ids must stay charset-safe for paths/logs/tmux names. */
        val VALID_TERMINAL_ID = Regex("^[A-Za-z0-9_-]+$")

        fun isValidTerminalId(id: String): Boolean = VALID_TERMINAL_ID.matches(id)
    }
}

/** Outcome of [WorkspaceTerminalManager.probeRuntime]. [detail] is for logs/diagnostics. */
data class RuntimeProbeResult(val ok: Boolean, val detail: String)
