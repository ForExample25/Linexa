package com.fem.linexa.service.runtime.container

import com.fem.linexa.domain.runtime.CommandResult
import com.fem.linexa.domain.runtime.DEFAULT_TERMINAL_ID
import com.fem.linexa.service.runtime.pty.PtySession

/**
 * The internal seam between [com.fem.linexa.service.runtime.RuntimeService]
 * and the concrete container backend (evolving).
 *
 * This is **not** a reintroduction of the pluggable `RuntimeEngine`
 * abstraction deliberately rejected for v1 — there is exactly one
 * implementation ([PRootContainerRuntime]), it is PRoot-only, and nothing
 * here is designed around swapping in Docker/VM/chroot backends. What
 * changed is that the "small internal contract" already called for is
 * now a named, documented interface instead of `RuntimeService` calling
 * `ProcessBuilder`/PRoot argv-building directly — see for the full
 * rationale.
 */
interface ContainerRuntime {

    /**
     * Open a persistent, interactive session inside [rootfsPath] for
     * [workspaceId] and [terminalId], backed by a real pseudo-terminal
     *  rather than a line-buffered process pipe (sessions
     * are keyed by `(workspaceId, terminalId)`; each terminal is its own
     * independent proot process).
     *
     * Closes and replaces any existing session for the same
     * `(workspaceId, terminalId)` key first.: the terminal id has
     * NO default — a terminal only ever opens under an explicit id, so the
     * workspace's default terminal must be named as [DEFAULT_TERMINAL_ID]
     * ("T0") by the caller (the launch path does; behavior is identical to
     * the pre-W1 `openSession`).
     *
     * **The shell is not a parameter, deliberately**. It is resolved
     * by the implementation from the workspace itself:
     * `config.yaml`'s `launch.shell` → the rootfs's declared
     * `linexa.environment.shell` → a probe of the image
     * (`PRootContainerRuntime.resolveLaunchShell`). This interface used to
     * declare `shellPath: String = "/bin/bash"`, which no implementation ever
     * read — a parameter that appeared to select the shell and could not. It
     * was removed rather than honoured: a caller-supplied value would have to
     * outrank all three of those tiers to mean anything, and its `/bin/bash`
     * default would then be a hardcoded shell on images that ship only
     * busybox ash — the precise failure the probe exists to avoid. Callers
     * that need to choose a shell set `launch.shell`, which is the supported,
     * per-workspace, persisted way to do it.
     */
    suspend fun openTerminal(
        workspaceId: String,
        rootfsPath: String,
        terminalId: String,
        /**
         * Root-first (2026-12-23): every interactive terminal launch now uses
         * the guest root identity (`-0`). The boolean is kept on the interface
         * for API/source compatibility (callers and tests still declare the
         * request) and both values resolve to root; the optional normal user
         * (`linexa`) remains an explicit, non-default identity. Deliberately NO
         * default value on the interface: every caller states its request —
         * the same no-silent-default discipline the shell parameter ban
         * enforces — and it keeps the `$default` bridge out of the API, which
         * ContainerRuntimeShellOwnershipTest pins.
         */
        asRoot: Boolean
    ): PtySession

    /**
     * open the same terminal with an explicit per-launch persistence
     * request. A request is additive to the workspace's
     * `feature.terminal.persistence` opt-in and can never turn it off.
     *
     * The default body delegates to the four-argument method so existing
     * implementations (including test doubles) keep compiling and behave
     * exactly as before. Implementations that can honour the request override
     * this method.
     */
    suspend fun openTerminal(
        workspaceId: String,
        rootfsPath: String,
        terminalId: String,
        asRoot: Boolean,
        persistenceRequest: Boolean
    ): PtySession = openTerminal(workspaceId, rootfsPath, terminalId, asRoot)

    /**
     * Root-first (2026-12-23): explicit OPTIONAL normal-user terminal path
     * (`linexa` / `--change-id=<uid>:<gid>`). Default terminals never use
     * this — they resolve to guest root through `openTerminal(..., asRoot)`.
     * It keeps the existing normal account genuinely available without making
     * it the default identity.
     *
     * The default body preserves test doubles/fakes by delegating to the
     * existing method; [PRootContainerRuntime] overrides it with the explicit
     * normal-user launch identity. No default value on [persistenceRequest] to
     * match the interface's no-hidden-default convention.
     */
    suspend fun openNormalUserTerminal(
        workspaceId: String,
        rootfsPath: String,
        terminalId: String,
        persistenceRequest: Boolean
    ): PtySession = openTerminal(
        workspaceId = workspaceId,
        rootfsPath = rootfsPath,
        terminalId = terminalId,
        asRoot = false,
        persistenceRequest = persistenceRequest
    )

    /** The current session for a workspace's terminal, if one is open. */
    fun getTerminal(workspaceId: String, terminalId: String = DEFAULT_TERMINAL_ID): PtySession?

    /** Whether a workspace's terminal currently has a live session. */
    fun isTerminalAlive(workspaceId: String, terminalId: String = DEFAULT_TERMINAL_ID): Boolean

    /** Destroy and forget one workspace terminal's session, if any. Idempotent. */
    suspend fun closeTerminal(workspaceId: String, terminalId: String = DEFAULT_TERMINAL_ID)

    /**
     * Destroy and forget every session for a workspace — the workspace-wide
     * teardown primitive (stop/restart/leave all terminate the whole
     * workspace, not one terminal). Idempotent.
     */
    suspend fun closeWorkspaceSessions(workspaceId: String)

    /**
     * Run a one-shot, non-interactive command inside [rootfsPath] and wait
     * for it to finish. Used by Package Manager / File Manager / Feature
     * toggles, which don't need an interactive, stateful shell — a fresh
     * PRoot invocation per call is the right tool here, not the PTY.
     */
    suspend fun exec(workspaceId: String, rootfsPath: String, command: String): CommandResult

    /**
     * Run a one-shot, non-interactive command with [stdin] written to the
     * guest process's standard input, then closed. Used by VNC password
     * provisioning (finding 031): `vncpasswd -f` reads the secret from stdin,
     * so it is never part of the command string that becomes PRoot's argv and
     * cannot be read back from `/proc/<pid>/cmdline`.
     *
     * [stdin] must not be logged. An implementation that cannot deliver it
     * must fail the exec (non-zero/[-1] exit), never silently run the command
     * with an empty stdin: for the provisioning caller that would mean an
     * unknown or empty password rather than the configured one.
     */
    suspend fun execWithInput(
        workspaceId: String,
        rootfsPath: String,
        command: String,
        stdin: String
    ): CommandResult

    /**
     * like [exec], but streams each output line to [onLine] as it is
     * produced. Used by the Package Manager for long-running operations
     * (install/remove/update/upgrade/refresh) so the UI can show live
     * progress. [timeoutSeconds] defaults to a generous operation bound
     * (e.g. a big `apt-get install`), unlike [exec]'s query-oriented 120s.
     */
    suspend fun execStreaming(
        workspaceId: String,
        rootfsPath: String,
        command: String,
        timeoutSeconds: Long = OPERATION_TIMEOUT_SECONDS,
        onLine: (String) -> Unit
    ): CommandResult

    /**
     * the package-operation-aware variant. [operationId] ties this
     * run to the coordinator control the UI may cancel.
     *
     * The default body preserves every existing implementation (including
     * JVM fakes): a runtime that does not override it simply runs the command
     * without a cancellation handle.
     */
    suspend fun execStreamingControlled(
        workspaceId: String,
        rootfsPath: String,
        command: String,
        operationId: String,
        timeoutSeconds: Long = OPERATION_TIMEOUT_SECONDS,
        onLine: (String) -> Unit
    ): CommandResult = execStreaming(workspaceId, rootfsPath, command, timeoutSeconds, onLine)

    /**
     * run a recovery-owned one-shot command.
     *
     * The caller ([com.fem.linexa.service.rootfs.integrity.DpkgRecoveryService])
     * already holds the canonical `.linexa/package.lock`, so the
     * implementation must NOT:
     *
     *  - re-enter the package-operation queue or its journal (that
     *    would self-deadlock on the lock the caller owns and create a second
     *    `PACKAGE_OPERATION` record for one recovery);
     *  - prepend the automatic idle-gated `dpkg --configure -a` preflight
     *    (it would turn the read-only `dpkg --audit` into a repair and
     *    bypass the coordinator's consent/precondition rules).
     *
     * The normal process launch, timeout, output capture, and guest repairs
     * still apply.
     *
     * The default body preserves every existing implementation (including
     * JVM fakes): a runtime that does not override it delegates to [exec].
     */
    suspend fun execRecoveryCommand(
        workspaceId: String,
        rootfsPath: String,
        command: String,
        timeoutSeconds: Long = 120L
    ): CommandResult = exec(workspaceId, rootfsPath, command)

    /**
     * start a long-lived guest daemon ([command]) for [workspaceId].
     *
     * Unlike [exec] (a bounded one-shot PRoot invocation whose
     * `--kill-on-exit` reaps any backgrounded child the moment the command
     * shell exits — the mechanism that used to kill Xvnc the instant a
     * `Xvnc ... &` exec finished), a daemon is the **foreground** command
     * of its own dedicated, persistent PRoot process
     * (`/bin/sh -c 'exec <command>'`), so the process lives exactly as long
     * as the daemon does and the VNC port stays bound across the launching
     * call. `--kill-on-exit` is still correct here: when the daemon exits,
     * PRoot tears down its own process.
     *
     * @param name stable identifier (e.g. `xvnc`, later `sshd`) used to
     *   [stopDaemon]/[isDaemonAlive] the same daemon. Restarting a name that
     *   is already alive stops the old one first (idempotent restart).
     * @return true once the daemon process has been launched and is alive.
     */
    suspend fun startDaemon(
        workspaceId: String,
        rootfsPath: String,
        name: String,
        command: String
    ): Boolean

    /** stop a named guest daemon (SIGTERM via its PRoot host, then forced kill if needed). Idempotent. */
    suspend fun stopDaemon(workspaceId: String, name: String)

    /** whether a named guest daemon is currently alive for [workspaceId]. */
    fun isDaemonAlive(workspaceId: String, name: String): Boolean

    /** stop every guest daemon for a workspace (used on session teardown). */
    suspend fun stopAllDaemons(workspaceId: String)

    /**
     * startup recovery sweep: report runtime artifacts left by a
     * previous process that died abnormally (force-kill, LMK, process death).
     *
     * A fresh process has NO live in-memory state (RuntimeState
     * and per-terminal state reset to empty) and therefore cannot prove that
     * any on-disk `PROOT_TMP_DIR` scope, tmux socket, or `.shutdown-pending`
     * marker is safe to remove: the old process may still be alive or its
     * scratch may still be in use. This sweep is consequently
     * **non-destructive**: it never deletes scopes, kills processes/socket
     * servers, or consumes markers. It only inventories them and reports
     * retained/unresolved counts so marked workspaces stay isolated while
     * unrelated workspaces remain startable.
     *
     * Must only be called on a fresh process BEFORE any workspace/exec/daemon
     * opens (the lifecycle manager serializes this against START/STOP/RESTART);
     * it must never run while a session is live. Best-effort and bounded: a
     * partial failure is counted in the returned [RecoverySweepReport], never
     * thrown, and never blocks a start.
     */
    suspend fun startupRecoverySweep(): RecoverySweepReport
}

/**
 * Thrown when a shutdown/close operation could not confirm that every
 * component process is gone (unreadable `/proc`, missing/incomplete identity,
 * UID mismatch, surviving processes, or an incomplete scan).
 *
 * Callers must treat this as "not stopped": keep the workspace/terminal
 * records, active cleanup gate, lifecycle marker, and scratch resources so a
 * retry can resume containment. Never report `Stopped`, clear the marker, or
 * release scratch on this outcome.
 */
class ShutdownIncompleteException(
    message: String,
    cause: Throwable? = null
) : RuntimeException(message, cause)

/** deterministic outcome of a [ContainerRuntime.startupRecoverySweep]. */
data class RecoverySweepReport(
    val releasedScopes: Int,
    val staleSocketsCleaned: Int,
    val failures: Int,
    /** Scopes preserved because a fresh process cannot prove ownership. */
    val retainedScopes: Int = 0,
    /** Tmux/control socket artifacts preserved for the same reason. */
    val retainedSockets: Int = 0,
    /** Startup-shutdown markers (`.shutdown-pending`) left for resolution. */
    val unresolvedMarkers: Int = 0
)

// CommandResult moved to com.fem.linexa.domain.runtime.CommandResult.
// It is a carrier-only DTO (exitCode/output/error) with no service-layer-specific
// fields, so it lives in the domain layer alongside DEFAULT_TERMINAL_ID, RuntimeState
// and TerminalState — the same precedent that moved the terminal-id constant
// out of this package. Imported above. The previous in-seam declaration made every
// domain consumer of RuntimeBinder.execCommand() a frozen Rule-1 violator; this file's
// `data class` body is now just the seam-specific RecoverySweepReport/TerminalKey.

/**
 * composite key identifying one interactive session — the PRoot
 * runtime addresses sessions by `(workspaceId, terminalId)` rather than by
 * workspace alone. A typed key class (preferred over a raw `Pair` so the
 * shape is discoverable and can carry semantics later).
 */
data class TerminalKey(
    val workspaceId: String,
    val terminalId: String
)

// the default terminal of a workspace is
// [com.fem.linexa.domain.runtime.DEFAULT_TERMINAL_ID], declared in
// `domain.runtime` next to RuntimeState/TerminalState rather than here.
//  moved it so `ui.screens.workspace` (WorkspaceNavGraph resolves a
// requested terminal id against the workspace default) can name it without
// importing from this package — the internal container seam. It is imported
// above and used as the default argument of getTerminal/isTerminalAlive/
// closeTerminal, exactly as before.

/** default timeout for streaming package-manager operations (30 min). */
const val OPERATION_TIMEOUT_SECONDS = 1800L
