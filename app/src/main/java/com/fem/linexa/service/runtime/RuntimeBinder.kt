package com.fem.linexa.service.runtime

import android.os.Binder
import com.fem.linexa.core.logging.Logger
import com.fem.linexa.domain.runtime.CommandExecutor
import com.fem.linexa.domain.runtime.CommandResult
import com.fem.linexa.domain.runtime.DEFAULT_TERMINAL_ID
import com.fem.linexa.domain.runtime.RuntimeDegradation
import com.fem.linexa.domain.runtime.RuntimeState
import com.fem.linexa.domain.runtime.TerminalErrorReport
import com.fem.linexa.domain.runtime.TerminalState
import com.fem.linexa.service.runtime.container.ContainerRuntime
import com.fem.linexa.service.runtime.features.GuestFeatureHost
import com.fem.linexa.service.runtime.pty.PtySession
import com.fem.linexa.service.runtime.pty.PtySessionSource
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Binder for RuntimeService.
 * ViewModels bind to the service through this and expose operations.
 *
 * this class' public surface (method names/signatures) is
 * deliberately unchanged from the pre- version even though the
 * implementation now goes through [ContainerRuntime]/[PtySession] instead
 * of the old `PRootBridge` — every existing ViewModel/Feature/PackageManager
 * caller (18+ call sites) keeps working without modification. removed
 * the line-oriented `writeInput` bridge: the Terminal writes to the pty
 * through the emulator's own session (see [getPtySession], used by
 * `TerminalScreen`/`RealTerminalView`).
 *
 * per-terminal operations (open/close/resolve, [terminalStates])
 * route through [WorkspaceTerminalManager].
 *
 * [PtySessionSource] now also exposes the per-terminal resolution
 * ([terminalStates], [getPtySession] (workspaceId, terminalId)); the
 * workspace-keyed [getPtySession] stays as the single-terminal "T0" compat
 * seam (audit W3 rollback).
 *
 * also implements [GuestFeatureHost] — the narrow exec + guest-daemon
 * subset the workspace feature layer
 * ([com.fem.linexa.service.runtime.features.WorkspaceFeatureSupervisor]) needs.
 * No new capability is added; the interface exists so the feature supervisor
 * can be JVM-tested against a fake instead of this `android.os.Binder`.
 *
 * that implementation is now *delegated* to the injected
 * [com.fem.linexa.service.runtime.features.RuntimeGuestFeatureHost] singleton
 * instead of being duplicated here, so the Features tab (which reaches the
 * feature layer through this binder) and the workspace launch path (which has
 * no binder) act on exactly the same host.
 *
 * also implements the domain port
 * [CommandExecutor] — the two exec methods the domain layer actually calls
 * (the package-manager detector + six providers, the file-manager interface +
 * impl). This is an interface refinement, not a new capability: the same
 * method bodies serve both the service callers (this class) and the domain
 * callers (the port), so the `domain → service` import cycle is broken
 * without touching a single call site anywhere.
 */
class RuntimeBinder internal constructor(
    private val sessionManager: SessionManager,
    private val containerRuntime: ContainerRuntime,
    private val fileManager: WorkspaceFileManager,
    private val workspaceTerminalManager: WorkspaceTerminalManager,
    private val guestFeatureHost: GuestFeatureHost,
    val events: SharedFlow<RuntimeEvent>,
    /** Transformation spec: component degradations, per workspace. */
    private val healthRegistry: WorkspaceHealthRegistry,
) : Binder(), PtySessionSource, GuestFeatureHost by guestFeatureHost, CommandExecutor {

    /** Observe all session states. */
    override val sessionStates: StateFlow<Map<String, RuntimeState>>
        get() = sessionManager.sessionStates

    /**
     * Transformation spec: observe every workspace's component
     * degradations (feature failures, unexpected daemon exits). Empty map
     * entries mean healthy — a non-empty entry is a "running but degraded"
     * fact the UI must render (no logcat-diving for basic state).
     */
    val workspaceHealth: StateFlow<Map<String, Map<String, RuntimeDegradation>>>
        get() = healthRegistry.health

    /** The degradation list currently recorded for one workspace. */
    fun degradations(workspaceId: String): List<RuntimeDegradation> =
        healthRegistry.degradations(workspaceId)

    /** Get the current state for a specific workspace. */
    fun getState(workspaceId: String): RuntimeState {
        return sessionManager.getState(workspaceId)
    }

    /** Get all active sessions. */
    fun getActiveSessions(): List<RuntimeSession> {
        return sessionManager.getActiveSessions()
    }

    /**
     * like [execCommand], but streams each output line to [onLine] as
     * it is produced. Used by the Package Manager for long-running
     * operations (install/remove/update/upgrade/refresh) so the UI can show
     * live progress. Uses the generous operation timeout by default.
     *
     * overrides the [CommandExecutor] port — the default timeout is
     * inherited from the port's declaration
     * ([CommandExecutor.DEFAULT_OPERATION_TIMEOUT_SECONDS], pinned equal to
     * the container seam's `OPERATION_TIMEOUT_SECONDS` by `DomainPortsTest`),
     * so this override declares none. Same method, same default, same
     * callers; the only change is that the domain now names the port, not
     * this class.
     */
    override suspend fun execCommandStreaming(
        workspaceId: String,
        command: String,
        timeoutSeconds: Long,
        onLine: (String) -> Unit
    ): CommandResult {
        val rootfsPath = fileManager.getRootfsPath(workspaceId).absolutePath
        return containerRuntime.execStreaming(workspaceId, rootfsPath, command, timeoutSeconds, onLine)
    }

    /**
     *  guest-daemon host + one-shot [GuestFeatureHost.execCommand] +
     * [GuestFeatureHost.hasActiveSession] are supplied by the delegated
     * [guestFeatureHost] — the same singleton the workspace launch path
     * reconciles features through. Nothing is reimplemented here; this comment
     * exists so the missing method bodies read as deliberate.
     */

    /** Check if a workspace's session is running.
     *
     *  (audit G8): this used to answer on T0 alone, which lied after
     * T0 was closed and replaced — a perfectly running workspace
     * reported "not running". The truthful answer is the workspace's own
     * lifecycle state: the runtime is running exactly when the session state
     * says Starting/Running (the state that is only ever set after the pty
     * child was verified alive,).
     */
    fun isProcessRunning(workspaceId: String): Boolean {
        return when (sessionManager.getState(workspaceId)) {
            is RuntimeState.Running, is RuntimeState.Starting -> true
            else -> false
        }
    }

    // ── per-terminal operations (multi-terminal UI lands in W3) ──

    /**
     * observe per-terminal process state, keyed workspace → terminal
     * id ([TerminalState] — separate from workspace [RuntimeState]).
     */
    override val terminalStates: StateFlow<Map<String, Map<String, TerminalState>>>
        get() = workspaceTerminalManager.terminalStates

    /**
     * The live terminal records, keyed workspace then terminal id. The Sessions
     * segment uses this to show the real sessions — their ids, pty pids,
     * creation times and states — rather than a synthesized list.
     */
    val terminalSessions: StateFlow<Map<String, Map<String, TerminalSession>>>
        get() = workspaceTerminalManager.terminalSessions

    /**
     * Explicitly open a fresh terminal in [workspaceId] and return its id.
     *
     * Root-first (2026-12-23): every newly created default terminal opens as
     * guest root (`-0`, `/root`). [openRootTerminal] is retained for explicit
     * root callers, and [openNormalUserTerminal] is the explicit optional
     * normal-user (`linexa`) path.
     *
     * Part 15–17: the workspace has no terminal until somebody calls this (or
     * [openRootTerminal]). The request is captured against the workspace's
     * current session epoch *before* any suspension, then validated, limited
     * and slot-reserved atomically inside
     * [WorkspaceTerminalManager.openNewTerminal].
     *
     * @throws com.fem.linexa.domain.runtime.TerminalLimitReachedException the
     *   workspace already holds the maximum number of terminals.
     * @throws com.fem.linexa.domain.runtime.WorkspaceNotRunningException the
     *   workspace is stopped/stopping, or the request is stale.
     */
    suspend fun openTerminal(
        workspaceId: String,
        persistenceRequest: Boolean = false
    ): String {
        val epoch = workspaceTerminalManager.sessionEpoch(workspaceId)
        val rootfsPath = fileManager.getRootfsPath(workspaceId).absolutePath
        return workspaceTerminalManager.openNewTerminal(
            workspaceId,
            rootfsPath,
            expectedEpoch = epoch,
            persistenceRequest = persistenceRequest
        )
    }

    /**
     * Root-first (2026-12-23): opens an explicit OPTIONAL normal-user
     * (`linexa` / `--change-id`) terminal. Default terminals, launchers,
     * shortcuts and restores never select this implicitly; root is the
     * default identity. Same limit/session rules as [openTerminal].
     */
    suspend fun openNormalUserTerminal(
        workspaceId: String,
        persistenceRequest: Boolean = false
    ): String {
        val epoch = workspaceTerminalManager.sessionEpoch(workspaceId)
        val rootfsPath = fileManager.getRootfsPath(workspaceId).absolutePath
        return workspaceTerminalManager.openNewTerminal(
            workspaceId,
            rootfsPath,
            expectedEpoch = epoch,
            persistenceRequest = persistenceRequest,
            normalUser = true
        )
    }

    /**
     * Root-first (2026-12-23): opens a root terminal session. Retained for
     * the explicit Root Shell / `as_root` shortcuts; it produces the same
     * guest-root identity as the default [openTerminal]. Same limit/session
     * rules as [openTerminal]; a root terminal occupies an ordinary slot.
     */
    suspend fun openRootTerminal(
        workspaceId: String,
        persistenceRequest: Boolean = false
    ): String {
        val epoch = workspaceTerminalManager.sessionEpoch(workspaceId)
        val rootfsPath = fileManager.getRootfsPath(workspaceId).absolutePath
        return workspaceTerminalManager.openNewTerminal(
            workspaceId,
            rootfsPath,
            asRoot = true,
            expectedEpoch = epoch,
            persistenceRequest = persistenceRequest
        )
    }

    /**
     * The per-workspace terminal cap the runtime enforces right now (Part 17,
     * ). Backed by settings, so the value changes without a restart.
     */
    val maxTerminalsPerWorkspace: Int get() = workspaceTerminalManager.maxTerminalsPerWorkspace

    /**
     * The same cap as a flow, for UI mirrors (`n/N`) that must update while a
     * screen is open. The manager remains the only enforcer; this is display
     * data.
     */
    val terminalLimit: Flow<Int> get() = workspaceTerminalManager.terminalLimit

    /**
     * close exactly one terminal of [workspaceId]. Idempotent.
     *
     * Part 15: closing the last terminal leaves the workspace running with zero
     * terminals; nothing is opened in its place and no id is returned.
     */
    suspend fun closeTerminal(workspaceId: String, terminalId: String) {
        workspaceTerminalManager.closeTerminal(workspaceId, terminalId)
    }

    /**
     * Finding 011: restart an errored terminal under the same id. The
     * manager's [WorkspaceTerminalManager.restartTerminal] is authoritative —
     * it replaces the dead pty and preserves the terminal's elevation. The UI
     * calls this from the error card's Restart action; nothing auto-restarts.
     *
     * [allowRunning] is forwarded only by Finding 019's no-output banner, whose
     * explicit Restart button is the confirmation for replacing a live but
     * silent pty. Every other caller keeps the manager's Error-only default.
     */
    suspend fun restartTerminal(
        workspaceId: String,
        terminalId: String,
        allowRunning: Boolean = false
    ): PtySession =
        workspaceTerminalManager.restartTerminal(
            workspaceId = workspaceId,
            terminalId = terminalId,
            rootfsPathOverride = fileManager.getRootfsPath(workspaceId).absolutePath,
            allowRunning = allowRunning
        )

    /**
     * Finding 011: the dead terminal's retained screen, for the Copy error /
     * Diagnostics payloads. Returns "" when there is no record or the backend
     * cannot read the screen — a diagnostic must never fail because its
     * evidence is missing.
     */
    fun terminalLastOutput(
        workspaceId: String,
        terminalId: String,
        maxChars: Int = TerminalErrorReport.DEFAULT_OUTPUT_CHARS
    ): String {
        val pty = workspaceTerminalManager.getRetainedPtySession(workspaceId, terminalId) ?: return ""
        return runCatching { pty.recentOutput(maxChars) }.getOrDefault("")
    }

    /**
     * the terminal the runtime notification's Open action should
     * restore for [workspaceId] — the last-active (most recently viewed /
     * opened) open terminal. See [WorkspaceTerminalManager.lastActiveTerminalId].
     */
    fun lastActiveTerminalId(workspaceId: String): String =
        workspaceTerminalManager.lastActiveTerminalId(workspaceId)

    /**
     * record that the user is currently viewing [terminalId] of
     * [workspaceId], so the notification's Open action restores the
     * last-active session. Called by the Terminal screen on attach/switch.
     */
    suspend fun markTerminalActive(workspaceId: String, terminalId: String) {
        workspaceTerminalManager.markTerminalActive(workspaceId, terminalId)
    }

    /** the live pty for one terminal of [workspaceId], if open. */
    override fun getPtySession(workspaceId: String, terminalId: String): PtySession? =
        workspaceTerminalManager.getPtySession(workspaceId, terminalId)

    /**
     * The live pty session for a workspace, if any. The Terminal
     * screen hosts a real `TerminalView` attached to this session — this is
     * the authoritative rendering path since (the line-oriented
     * events bridge is gone).
     *
     * the UI seam stays workspace-keyed; this resolves the
     * workspace's default terminal id (T0) and is therefore null when the
     * workspace has no such terminal (Part 15: terminals are optional — callers
     * must use the per-terminal overload).
     */
    override fun getPtySession(workspaceId: String): PtySession? {
        val s = containerRuntime.getTerminal(workspaceId, DEFAULT_TERMINAL_ID)
        Logger.d(
            "TerminalChain",
            "CHAIN: getPtySession($workspaceId) -> ${if (s == null) "null" else "pid=${s.pid} alive=${s.isAlive}"}"
        )
        return s
    }
}
