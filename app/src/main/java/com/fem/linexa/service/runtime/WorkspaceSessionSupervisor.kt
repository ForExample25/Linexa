package com.fem.linexa.service.runtime

import com.fem.linexa.core.logging.DiagnosticLogManager
import com.fem.linexa.core.logging.Logger
import com.fem.linexa.domain.runtime.RuntimeState
import com.fem.linexa.domain.workspace.WorkspaceCapabilities
import com.fem.linexa.domain.workspace.WorkspaceLaunchValidator
import com.fem.linexa.domain.workspace.WorkspaceMetadata
import com.fem.linexa.domain.workspace.WorkspaceReadiness
import com.fem.linexa.domain.workspace.WorkspaceRepository
import com.fem.linexa.service.runtime.desktop.X11SessionManager
import com.fem.linexa.service.runtime.desktop.X11SessionState
import com.fem.linexa.service.runtime.features.WorkspaceFeatureReconciler
import java.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The workspace-session launch choreography that used to live inline in
 * `RuntimeService.launchSession`.
 *
 * extracted so the stale-coroutine race fix is JVM-testable — the race
 * regression test drives THIS class (the real choreography) against the real
 * [com.fem.linexa.service.runtime.container.PRootContainerRuntime] through the
 * fake-PRoot harness, instead of RuntimeService (an Android Service that a JVM
 * unit test cannot instantiate).
 *
 * The lifecycle *transition* (readiness gate → single-active eviction →
 * first-terminal open) is delegated to [RuntimeLifecycleManager]; the long-lived
 * workspace-session end wait ([WorkspaceTerminalManager.awaitSessionEnd], which
 * completes only on an explicit workspace close) and the launch-error
 * surfacing stay here.: the wait is followed by a generation-guarded unwind
 * — if a newer session opened for the same workspace while this coroutine was
 * waiting (stop-then-immediate-start, double-start), this coroutine is stale
 * and must not close the replacement's terminals, remove its session, clobber
 * its [RuntimeState], or tear the service down.
 *
 * Android-owned side effects (notification, display-name cache, foreground
 * teardown) are supplied through [Host] so this class stays pure Kotlin.
 *
 * the workspace's persisted *feature toggles* are applied here too
 * [WorkspaceFeatureReconciler.onSessionStarted] runs once the session is
 * Running (a guest must exist before a daemon can start in it) and
 * [WorkspaceFeatureReconciler.onSessionStopping] runs in the guarded unwind.
 * This is the launch-path counterpart of 's Shared Storage gate: without
 * it, a daemon-backed toggle was only honored while the Features tab was open.
 * Both calls are fail-open — a feature can never keep a workspace from running
 * or block its teardown.
 *
 * the application is two-phase. Network provisioning stays
 * awaited inline (the desktop start path consumes `/etc/resolv.conf`); the
 * four daemon-backed features (ssh → notifications → clipboard → audio) run
 * on a CHILD coroutine of the session coroutine — it dies with the session,
 * and its execs no longer compete with a desktop start for the cgroup's CPU
 * (measured the T0→T4 window degrade with every provisioning exec
 * inside it). The child waits for the desktop start to settle — observed
 * through the service-side [X11SessionManager] state machine, which
 * `DesktopViewModel.startX11Desktop` flips STARTING → READY/FAILED for both
 * backends — or for a bounded fallback, whichever comes first; a start that
 * never begins therefore still converges. The final [SessionManager.refreshHealth]
 * after the deferred phase leaves the registry aggregate identical to the
 * pre-split single-pass reconcile.
 *
 * the generation this coroutine owns is taken from
 * [StartOutcome.generation] rather than re-read from the manager after
 * [RuntimeLifecycleManager.requestStart] returns, and a
 * [StartOutcome.AlreadyStarted] (a re-entrant duplicate start) returns
 * immediately without entering the try/finally — so a duplicate launch can never
 * reach the teardown path of the session it duplicated.
 */
class WorkspaceSessionSupervisor(
    private val workspaceRepository: WorkspaceRepository,
    private val launchValidator: WorkspaceLaunchValidator,
    private val sessionManager: SessionManager,
    private val workspaceTerminalManager: WorkspaceTerminalManager,
    private val lifecycleManager: RuntimeLifecycleManager,
    private val runtimeTrace: RuntimeTrace,
    private val diagnosticLogManager: DiagnosticLogManager,
    private val events: MutableSharedFlow<RuntimeEvent>,
    private val featureReconciler: WorkspaceFeatureReconciler,
    /**
     * the service-side X11 state machine the deferred reconcile
     * phase observes. A desktop start flips the workspace's entry
     * STARTING → READY/FAILED (`DesktopViewModel.startX11Desktop`, both
     * backends); a workspace whose desktop never starts keeps IDLE. Nullable
     * so the JVM tests (which pass no X11 manager) exercise the fallback.
     */
    private val x11SessionManager: X11SessionManager?,
    private val host: Host,
    /**
     * the bounded fallback for the deferred phase — how long it
     * may keep waiting for a desktop start to settle before running anyway.
     * Defaults to the production bound; JVM tests shrink it to keep the
     * never-settles branch deterministic without real-time waits.
     */
    private val deferredReconcileFallbackMillis: Long = DEFERRED_FALLBACK_TIMEOUT_MS,
) {

    /**
     * Android-owned side effects of the session choreography, implemented by
     * `RuntimeService`. Kept behind callbacks so the supervisor (and its
     * race regression tests) stays JVM-testable.
     */
    interface Host {
        /** Remember the workspace display name for the foreground notification. */
        fun onDisplayName(workspaceId: String, displayName: String)

        /** The workspace display name is no longer needed (session truly over). */
        fun onDisplayNameForgotten(workspaceId: String)

        /** The session is Running — refresh the foreground notification. */
        fun onSessionRunning(workspaceId: String)

        /** No workspace is active anymore — tear the foreground service down. */
        fun onForegroundIdle()
    }

    /**
     * Run the launch choreography for [workspaceId] on [scope]. Returns the
     * [Job] (which completes when the workspace session ends and this
     * coroutine unwinds) so tests can `join()` it after driving a stop/start.
     */
    fun launch(scope: CoroutineScope, workspaceId: String, rootfsPath: String): Job {
        return scope.launch { run(this, workspaceId, rootfsPath) }
    }

    /**
     * when the deferred feature-reconcile phase may run.
     *
     * Desktop-start-observing (c): if the workspace's X11 lifecycle is in
     * flight (STARTING), wait until it settles (READY or FAILED — both mean
     * the desktop path's exec storm is over); if none is in flight (IDLE,
     * including a disabled desktop feature), the phase may run immediately.
     * A start requested AFTER that first observation races only until the
     * [DEFERRED_FALLBACK_TIMEOUT_MS] budget expires, which is also the
     * never-starts converging branch (b) — so the phase always runs, at most
     * one fallback window late. Cancellation (session stop) propagates
     * through the checks and [delay]; nothing here throws anything else.
     */
    private suspend fun awaitDeferredPhaseStart(workspaceId: String, metadata: WorkspaceMetadata?) {
        val x11 = x11SessionManager ?: return
        // the X11 state is an in-process StateFlow, so waiting
        // for it needs no polling at all — one collector transition wakes us.
        //
        // an IDLE state only means "a desktop *may* start".
        // For a workspace that cannot offer a desktop (no capability/intent)
        // that will never happen, and the old 250 ms × 20 s wait delayed the
        // whole deferred reconcile by ~19.6 s for no benefit (the audited
        // terminal-open workspace was exactly this case). Only genuinely
        // desktop-usable workspaces hold the IDLE window.
        val settled = setOf(X11SessionState.X11_READY, X11SessionState.X11_FAILED)
        val state = x11.stateFor(workspaceId)
        if (state in settled) return
        if (state == X11SessionState.IDLE) {
            val desktopCanStart = metadata != null &&
                WorkspaceCapabilities.desktopUsable(
                    metadata.featureToggles,
                    metadata.attributes
                )
            if (!desktopCanStart) {
                // No desktop exists to wait for. Still let the terminal's
                // own first paint + prompt land before three guest exec
                // batches start, but once — not 80 polls over 20 s.
                delay(LAUNCH_SETTLE_MS)
                return
            }
        }
        withTimeoutOrNull(deferredReconcileFallbackMillis) {
            x11.states
                .map { states -> states[workspaceId] ?: X11SessionState.IDLE }
                .first { it in settled }
        }
    }

    /**
     * Launch the deferred reconcile phase on a child of the session
     * coroutine's Job: it dies with the session (no leaks), never crashes the
     * session scope (the reconciler's own per-feature catches are fail-open;
     * anything else is caught here and logged — a thrown CancellationException
     * is normal teardown and is ignored), and stops before
     * [WorkspaceFeatureReconciler.onSessionStopping] releases host state.
     */
    private fun launchDeferredReconcile(
        sessionScope: CoroutineScope,
        workspaceId: String,
        metadata: WorkspaceMetadata?,
        t0: Long
    ): Job {
        return sessionScope.launch {
            runtimeTrace.record(workspaceId, "Feature reconcile DEFERRED phase scheduled (Phase 2E-1)")
            awaitDeferredPhaseStart(workspaceId, metadata)
            if (!isActive) return@launch
            runtimeTrace.record(workspaceId, "Applying deferred feature toggles (Phase 2E-1)")
            try {
                featureReconciler.onSessionStartedDeferred(workspaceId)
                // Same aggregate as the pre-split single-pass reconcile: the
                // deferred phase re-reads the registry after every component
                // outcome has been reported.
                sessionManager.refreshHealth(workspaceId)
                Logger.i(
                    "TerminalChain",
                    "CHAIN: DEFERRED feature reconcile done elapsed=${elapsedMs(t0)}"
                )
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Logger.e(
                    "RuntimeService",
                    "Deferred feature reconcile failed for $workspaceId (workspace keeps running): ${e.message}",
                    e
                )
            }
        }
    }

    private suspend fun run(
        sessionScope: CoroutineScope,
        workspaceId: String,
        rootfsPath: String
    ) {
        val t0 = System.currentTimeMillis()
        Logger.i("TerminalChain", "CHAIN: ENTER launchSession workspaceId=$workspaceId rootfs=$rootfsPath")
        runtimeTrace.record(workspaceId, "RuntimeService.launchSession ENTER")
        // the deferred feature-reconcile phase, launched (in the
        // Started branch) on [sessionScope] — the launch coroutine's own scope,
        // whose Job is this session coroutine — so it dies with the session.
        // Cancelled in the finally below before teardown releases the feature
        // halves, so a stopping session never races a starting one.
        var deferredReconcile: Job? = null

        val metadata = workspaceRepository.getById(workspaceId)
        // the validator checks the rootfs layout and probes for one
        // real file (hasValidRootfs + hasAnyRegularFile — no size walk);
        // this coroutine otherwise runs on the main dispatcher (the service
        // scope is Dispatchers.Main), so run the filesystem checks off the
        // main thread.
        val readiness = metadata?.let { meta ->
            withContext(Dispatchers.IO) { launchValidator.evaluate(meta) }
        }
        if (metadata == null || readiness !is WorkspaceReadiness.Ready) {
            val reason = describeRefusal(workspaceId, readiness)
            Logger.w("RuntimeService", "Refusing to start workspace $workspaceId: $reason")
            runtimeTrace.record(workspaceId, "RuntimeService.launchSession REFUSED: $reason")
            sessionManager.updateState(workspaceId, RuntimeState.Error(reason))
            events.emit(RuntimeEvent.Crashed(workspaceId, reason))
            host.onForegroundIdle()
            Logger.i("TerminalChain", "CHAIN: launchSession REFUSED reason=$reason elapsed=${elapsedMs(t0)}")
            runtimeTrace.persist(workspaceId, diagnosticLogManager)
            return
        }
        Logger.i("TerminalChain", "CHAIN: readiness gate PASSED elapsed=${elapsedMs(t0)}")
        runtimeTrace.record(workspaceId, "Readiness gate PASSED")
        host.onDisplayName(workspaceId, metadata.displayName)

        val outcome = lifecycleManager.requestStart(workspaceId, rootfsPath)
        // the session generation for THIS start. A later start for the same
        // workspace bumps it; if it moves while we wait on awaitSessionEnd, we
        // are the stale coroutine and must not unwind the replacement session.
        //
        // taken from the outcome rather than re-read with a separate
        // currentGeneration() call. The old read happened after requestStart had
        // released the transition mutex, so a second start that slipped in
        // between handed BOTH coroutines the same, newer generation — and both
        // then passed isCurrentSession and ran the destructive unwind. The value
        // is now minted under the same lock that performed the start.
        val generation = outcome.generation

        // a re-entrant duplicate start owns nothing. It opened no
        // terminal, changed no state, and its `generation` is the *incumbent's*.
        // Returning before the try/finally is what keeps it out of the teardown
        // path entirely: if it fell through, it would await the incumbent's end
        // signal and then — passing the generation guard, because the generation
        // legitimately is the current one — run closeWorkspace and removeSession
        // against a session it never started. That is the SIGKILL: the incumbent
        // is still mid-flight (or running perfectly well) when a duplicate's
        // unwind kills its process group.
        if (outcome is StartOutcome.AlreadyStarted) {
            Logger.w(
                "RuntimeService",
                "Duplicate launchSession for $workspaceId ignored: generation $generation already owns the " +
                    "runtime; this coroutine performs no teardown"
            )
            runtimeTrace.record(workspaceId, "launchSession DUPLICATE (incumbent generation $generation owns the runtime)")
            return
        }

        // BLOCKED means nothing of this workspace started (either its
        // eviction target could not be confirmed stopped, or this workspace is
        // isolated by unresolved shutdown state). It owns no session and must
        // not touch feature host state, closeWorkspace, removeSession,
        // sessionEnded, or host notifications — those belong to the incumbent
        // or to a later confirmed stop.
        if (outcome is StartOutcome.Blocked) {
            val reason = outcome.reason
            Logger.w("RuntimeService", "Workspace $workspaceId start BLOCKED: $reason")
            runtimeTrace.record(workspaceId, "launchSession BLOCKED: $reason")
            events.emit(RuntimeEvent.Crashed(workspaceId, reason))
            return
        }

        // only a real Started outcome owns a workspace session whose
        // destructive teardown this coroutine may perform. Failed/Blocked must
        // never run `onSessionStopping`/`closeWorkspace` against a session they
        // do not own (a Failed start's own cleanup is requestStart's job).
        val ownsStartedSession = outcome is StartOutcome.Started
        var sessionEndedByClose = false

        try {
            when (outcome) {
                is StartOutcome.AlreadyStarted -> {
                    // Handled by the early return above; kept for exhaustiveness.
                    Logger.e("RuntimeService", "AlreadyStarted reached the launch body for $workspaceId — early return lost")
                    return
                }
                is StartOutcome.Blocked -> {
                    // Handled by the early return above; kept for exhaustiveness.
                    return
                }
                is StartOutcome.Failed -> {
                    val reason = outcome.reason
                    Logger.w("RuntimeService", "Workspace $workspaceId start FAILED: $reason")
                    runtimeTrace.record(workspaceId, "launchSession FAILED: $reason")
                    events.emit(RuntimeEvent.Crashed(workspaceId, reason))
                    return
                }
                is StartOutcome.Started -> {
                    Logger.i(
                        "TerminalChain",
                        "CHAIN: runtime session begun (no terminal) elapsed=${elapsedMs(t0)}"
                    )
                    runtimeTrace.record(workspaceId, "runtime session begun; no terminal opened (Part 16)")
                    //  / Part 16.2: never report Running on an unverified
                    // start. The old evidence — "the T0 pty child is alive" —
                    // no longer exists because starting a workspace opens no
                    // terminal. The replacement is a PTY-less probe: one bounded
                    // `true` through ContainerRuntime.exec, which proves the
                    // bootstrap binaries, PRoot launch against this rootfs and
                    // the guest's loader/shell without creating a terminal,
                    // a hidden shell or any process that outlives the probe.
                    val probe = workspaceTerminalManager.probeRuntime(workspaceId, rootfsPath)
                    Logger.i(
                        "TerminalChain",
                        "CHAIN: runtime probe ok=${probe.ok} detail=${probe.detail.take(200)} elapsed=${elapsedMs(t0)}"
                    )
                    runtimeTrace.record(workspaceId, "runtime probe ok=${probe.ok}: ${probe.detail.take(300)}")
                    if (!probe.ok) {
                        val reason = "Workspace runtime failed its startup check (${probe.detail})"
                        Logger.w("RuntimeService", "Workspace $workspaceId runtime probe FAILED: ${probe.detail.take(600)}")
                        sessionManager.updateState(workspaceId, RuntimeState.Error(reason))
                        events.emit(RuntimeEvent.Crashed(workspaceId, reason))
                        return
                    }
                    // No workspace-owned process exists any more (terminals are
                    // optional and PRoot is launched per terminal/exec), so
                    // Running carries NO_PROCESS rather than a fabricated pid.
                    sessionManager.updateState(
                        workspaceId,
                        RuntimeState.Running(RuntimeState.Running.NO_PROCESS, Instant.now())
                    )
                    host.onSessionRunning(workspaceId)
                    Logger.i("RuntimeService", "TERMINAL_CHAIN: workspace $workspaceId state=Running (no terminal, no workspace pid)")
                    events.emit(RuntimeEvent.Started(workspaceId, RuntimeState.Running.NO_PROCESS))

                    // apply the workspace's persisted network settings
                    // now that a guest exists — the ONLY reconcile work still
                    // awaited inline (the desktop start path's Xvnc
                    // install consumes /etc/resolv.conf). Fail-open by
                    // construction (the reconciler swallows and logs every
                    // failure), so a feature that can't come up never costs the
                    // user their session. Sequenced BEFORE awaitSessionEnd
                    // deliberately: the wait only completes on an explicit
                    // teardown, so anything after it would never run for a live
                    // workspace.
                    runtimeTrace.record(workspaceId, "Applying persisted network provisioning (§1.110)")
                    featureReconciler.onSessionStarted(workspaceId)
                    // Transformation spec: the reconciler just reported the
                    // network component outcome to the health registry —
                    // aggregate it into the Running state so a fail-open
                    // feature failure is observable as Degraded health instead
                    // of only a log line. (Refreshed again after the deferred
                    // phase, which reports the other four components — the
                    // final aggregate is identical to the pre-split reconcile.)
                    sessionManager.refreshHealth(workspaceId)

                    // the four daemon-backed features (ssh →
                    // notifications → clipboard → audio) leave the launch
                    // path. They are fail-open, consumed by nothing on the
                    // desktop path, and re-runnable at will — deferring their
                    // execs keeps them out of the desktop start's CPU window
                    // (0–11 provisioning execs measured inside
                    // T0→T4). The child waits for the desktop start to settle
                    // (X11 READY/FAILED) or the bounded fallback; a session
                    // stop cancels it before teardown releases host state.
                    launchDeferredReconcile(sessionScope, workspaceId, metadata, t0)
                        .also { deferredReconcile = it }

                    Logger.i("TerminalChain", "CHAIN: ENTER awaitSessionEnd elapsed=${elapsedMs(t0)}")
                    runtimeTrace.record(workspaceId, "awaitSessionEnd start")
                    // await the WORKSPACE-level end signal, not any terminal
                    // pty's awaitExit. It completes ONLY on an explicit workspace
                    // teardown ([WorkspaceTerminalManager.closeWorkspace] —
                    // stop/close/leave/restart/gate eviction), always with null.
                    // No terminal exit completes it — not closing any terminal
                    // (closeTerminal), not a shell exiting on its own, not the
                    // last terminal going away — so the workspace runtime and its sibling
                    // terminals stay alive regardless of what any individual
                    // terminal does (terminal lifecycle ≠ workspace lifecycle).
                    workspaceTerminalManager.awaitSessionEnd(workspaceId)
                    Logger.i(
                        "TerminalChain",
                        "CHAIN: awaitSessionEnd RETURNED (workspace closed) totalElapsed=${elapsedMs(t0)}"
                    )
                    runtimeTrace.record(workspaceId, "awaitSessionEnd end (workspace closed)")
                    //  (race fix): if a NEWER session opened for this same
                    // workspace while we waited (stop-then-immediate-start,
                    // double-start), we are the stale coroutine — the replacement
                    // session owns the runtime. Do NOT clobber its state or emit a
                    // spurious Stopped; the guarded finally below then also skips
                    // closeWorkspace/removeSession.
                    if (!lifecycleManager.isCurrentSession(workspaceId, generation)) {
                        Logger.w(
                            "RuntimeService",
                            "Stale launchSession coroutine for $workspaceId (gen $generation, current " +
                                "${lifecycleManager.currentGeneration(workspaceId)}); replacement session owns the runtime — skipping stop unwind"
                        )
                        runtimeTrace.record(workspaceId, "launchSession STALE (replacement owns runtime)")
                        return
                    }
                    Logger.i("RuntimeService", "Workspace $workspaceId session ended (workspace closed)")
                    // no state/event update here. The session is only
                    // reported Stopped after the teardown below is positively
                    // confirmed by feature release + closeWorkspace.
                    sessionEndedByClose = true
                }
            }
        } catch (e: CancellationException) {
            // Pre-release audit fix (2026-09-02, finding RT-8): a cancelled
            // session coroutine (service-scope cancel, shutdown timeout) is
            // NOT a workspace crash. The old generic catch recorded
            // RuntimeState.Error + a Crashed event for a normal cancellation
            // AND completed normally instead of propagating the cancellation.
            Logger.i("RuntimeService", "TERMINAL_CHAIN: workspace $workspaceId session cancelled (state stays as teardown left it)")
            throw e
        } catch (e: com.fem.linexa.service.runtime.container.ShutdownIncompleteException) {
            // unconfirmed shutdown/containment must propagate, never be
            // downgraded to a generic Error/Crashed that hides retained state.
            Logger.e("RuntimeService", "TERMINAL_CHAIN: workspace $workspaceId shutdown incomplete: ${e.message}", e)
            throw e
        } catch (e: Exception) {
            Logger.e("RuntimeService", "TERMINAL_CHAIN: workspace $workspaceId crashed (state=Error): ${e.message}", e)
            Logger.i("TerminalChain", "CHAIN: launchSession FAILURE ${e::class.simpleName}: ${e.message} elapsed=${elapsedMs(t0)}")
            sessionManager.updateState(workspaceId, RuntimeState.Error(e.message ?: "Unknown error"))
            events.emit(RuntimeEvent.Crashed(workspaceId, e.message ?: "Unknown error"))
        } finally {
            Logger.i("TerminalChain", "CHAIN: EXIT launchSession (finally) elapsed=${elapsedMs(t0)}")
            runtimeTrace.record(workspaceId, "RuntimeService.launchSession EXIT (finally)")
            // the deferred reconcile phase must not run against a
            // session being torn down — cancel it before the stop unwind
            // releases the feature halves (releaseHostState / stopDaemon).
            // cancel() returns immediately; the child dies at its next
            // suspension (the readiness poll, delay, or a guest exec).
            deferredReconcile?.cancel()
            //  (race fix): only the CURRENT generation performs the destructive
            // teardown. A stale coroutine must not close the replacement's
            // terminals or remove its session. This also preserves the
            // Error-state retention (removeSession skipped while Error) and the
            // refusal/failure safety-net close (no newer start has replaced the
            // workspace, so isCurrentSession is still true).
            //
            // this guard is only sound because `generation` now comes from
            // the [StartOutcome] — minted under the transition mutex by the very
            // call that performed the start — and because a re-entrant duplicate
            // never reaches this block at all.
            //
            // only a Started session owns workspace teardown. Both steps
            // (feature release and closeWorkspace) must be attempted; any
            // failure/cancellation means teardown is UNCONFIRMED, so propagate
            // ShutdownIncompleteException and retain session/gate/marker/host
            // state (no Stopped event, no removeSession, no host notifications).
            val currentGenerationOwned =
                ownsStartedSession && lifecycleManager.isCurrentSession(workspaceId, generation)
            var finalizeHostState = false
            if (currentGenerationOwned) {
                val teardownFailures = mutableListOf<Throwable>()
                withContext(NonCancellable) {
                    try {
                        featureReconciler.onSessionStopping(workspaceId)
                    } catch (e: CancellationException) {
                        teardownFailures += e
                    } catch (e: com.fem.linexa.service.runtime.container.ShutdownIncompleteException) {
                        teardownFailures += e
                    } catch (e: Exception) {
                        teardownFailures += e
                    }
                    try {
                        workspaceTerminalManager.closeWorkspace(workspaceId)
                    } catch (e: CancellationException) {
                        teardownFailures += e
                    } catch (e: com.fem.linexa.service.runtime.container.ShutdownIncompleteException) {
                        teardownFailures += e
                    } catch (e: Exception) {
                        teardownFailures += e
                    }
                }
                if (teardownFailures.isNotEmpty()) {
                    val summary = teardownFailures.joinToString("; ") {
                        "${it.javaClass.simpleName}: ${it.message}"
                    }
                    Logger.w(
                        "RuntimeService",
                        "Workspace $workspaceId teardown UNCONFIRMED — retaining session/gate/marker/host state: $summary"
                    )
                    runtimeTrace.record(
                        workspaceId,
                        "launchSession teardown UNCONFIRMED — retained session/gate/marker: $summary"
                    )
                    val firstShutdownIncomplete = teardownFailures
                        .filterIsInstance<com.fem.linexa.service.runtime.container.ShutdownIncompleteException>()
                        .firstOrNull()
                    if (teardownFailures.size == 1 && firstShutdownIncomplete != null) {
                        throw firstShutdownIncomplete
                    }
                    throw com.fem.linexa.service.runtime.container.ShutdownIncompleteException(
                        "Workspace $workspaceId teardown unconfirmed: $summary",
                        firstShutdownIncomplete ?: teardownFailures.first()
                    )
                }
                // Confirmed teardown: now — and only now — publish Stopped.
                if (sessionEndedByClose) {
                    sessionManager.updateState(workspaceId, RuntimeState.Stopped)
                    events.emit(RuntimeEvent.Stopped(workspaceId))
                }
                //  fix: when the session ends with Error, preserve the
                // state in sessionStates so the UI (the TerminalScreen error
                // reason) can display it. removeSession deletes the entry
                // entirely → null → the failure reason flashes for one frame
                // and vanishes (the reported bug).
                val isError = sessionManager.getState(workspaceId) is RuntimeState.Error
                if (!isError) {
                    sessionManager.removeSession(workspaceId)
                }
                finalizeHostState = true
            } else if (outcome is StartOutcome.Failed) {
                // A Failed start owns no session to tear down, but its failed
                // attempt may have announced a display name/gate; finalize only
                // the host/trace tail (no destructive workspace teardown).
                finalizeHostState = true
            }
            if (finalizeHostState) {
                runtimeTrace.persist(workspaceId, diagnosticLogManager)
                // tell the gate this session unwound — but only clear
                // the active reference if THIS workspace is genuinely over, so a
                // replacement's session can't have the gate cleared out from under it.
                lifecycleManager.sessionEnded(workspaceId)
                if (lifecycleManager.sessionTrulyOver(workspaceId)) {
                    host.onDisplayNameForgotten(workspaceId)
                }
                // only stop the service when no workspace is active
                // anymore. A session evicted by START(B) must not stopSelf out
                // from under B; a stop/refusal leaves the gate empty, so the
                // service tears its foreground notification down here.
                if (lifecycleManager.activeWorkspaceId.value == null) {
                    host.onForegroundIdle()
                }
            }
        }
    }

    /** Turns a failed/absent [WorkspaceReadiness] into a message suitable for [RuntimeEvent.Crashed]. */
    private fun describeRefusal(workspaceId: String, readiness: WorkspaceReadiness?): String {
        return when (readiness) {
            null -> "No workspace record found for $workspaceId"
            is WorkspaceReadiness.Blocked -> readiness.reason
            is WorkspaceReadiness.Installing -> "Installation is still in progress (${(readiness.progress * 100).toInt()}%)"
            is WorkspaceReadiness.Busy -> "Workspace is currently ${readiness.operation.lowercase()}"
            is WorkspaceReadiness.Ready -> "Workspace is ready" // unreachable here, satisfies exhaustiveness
        }
    }

    private companion object {
        /**  chain diagnostic: ms since [t0]. */
        fun elapsedMs(t0: Long): String = "${System.currentTimeMillis() - t0}ms"

        /**
         * how long the deferred reconcile phase will keep waiting
         * for a desktop start (X11 STARTING) to settle before running anyway.
         * The bound is the "features present within a bounded window" reading
         * of the contract — a workspace whose desktop never starts
         * (feature disabled, user on the terminal) converges at most this
         * late. Same scale as X11SessionManager's own socket timeout.
         */
        const val DEFERRED_FALLBACK_TIMEOUT_MS = 15_000L

        /**
         * the deferred phase no longer polls. It awaits the
         * X11 state transition on the in-process `StateFlow` and wakes on the
         * settling emission (READY/FAILED), so there is no poll cadence to
         * tune and no wake-up that does no work.
         */

        /**
         * for a workspace that cannot offer a desktop there
         * is nothing to wait for, but the feature provisioning execs should
         * still follow the terminal's first prompt rather than compete with
         * it. One bounded delay replaces the former ~20 s (80 × 250 ms) wait.
         */
        private const val LAUNCH_SETTLE_MS = 2_000L
    }
}
