package com.fem.linexa.service.runtime.container

import com.fem.linexa.core.logging.DebugCapture
import com.fem.linexa.core.logging.Logger
import com.fem.linexa.core.filesystem.ProcessIdentity
import com.fem.linexa.core.filesystem.ProcessSignal
import com.fem.linexa.core.filesystem.ProcessSignalSender
import com.fem.linexa.core.filesystem.ProcessTreeTerminator
import com.fem.linexa.core.filesystem.captureProcessIdentity
import com.fem.linexa.core.perf.PerfCounters
import com.fem.linexa.core.perf.PerfTrace
import com.fem.linexa.core.perf.StartupEvent
import com.fem.linexa.core.security.SecretRedaction
import android.system.Os
import com.fem.linexa.domain.hostinfo.HostInfoKey
import com.fem.linexa.domain.packagemanager.PackageOperationContext
import com.fem.linexa.domain.packagemanager.PackageOperationControl
import com.fem.linexa.domain.packagemanager.PackageOperationOutcome
import com.fem.linexa.domain.packagemanager.ProcessWaitPolicy
import com.fem.linexa.domain.packagemanager.RootfsOperationIdentity
import com.fem.linexa.domain.runtime.CommandOutcome
import com.fem.linexa.domain.runtime.CommandResult
import com.fem.linexa.service.rootfs.integrity.GenerationRead
import com.fem.linexa.service.rootfs.integrity.GenerationStatus
import com.fem.linexa.service.rootfs.integrity.PackageOperationJournal
import com.fem.linexa.service.rootfs.integrity.RootfsGenerationManager
import com.fem.linexa.service.rootfs.integrity.RootfsIntegrityStore
import com.fem.linexa.domain.runtime.RuntimeDegradation
import com.fem.linexa.domain.workspace.WorkspaceRepository
import com.fem.linexa.domain.workspace.access.WorkspaceAccessPolicy
import com.fem.linexa.service.runtime.container.root.RootExecBridge
import com.fem.linexa.service.installer.GuestRootfsInitializer
import com.fem.linexa.service.runtime.SessionManager
import com.fem.linexa.service.runtime.WorkspaceHealthRegistry
import com.fem.linexa.service.rootfs.DeclaredInit
import com.fem.linexa.service.rootfs.RootFsMetadata
import com.fem.linexa.service.rootfs.WorkspaceRootFsMetadata
import com.fem.linexa.service.runtime.RuntimeTrace
import com.fem.linexa.service.runtime.WorkspaceFileManager
import com.fem.linexa.service.runtime.bootstrap.BootstrapManager
import com.fem.linexa.service.runtime.exec.LinexaThreadFactories
import com.fem.linexa.service.runtime.container.PRootLauncher.LaunchSpec
import com.fem.linexa.service.runtime.hostinfo.HostInfoRuntimeBridge
import com.fem.linexa.service.runtime.policy.LaunchDiagnosticSeverity
import com.fem.linexa.service.runtime.policy.WorkspaceLaunchPolicy
import com.fem.linexa.service.runtime.policy.WorkspaceLaunchPolicyFactory
import com.fem.linexa.service.runtime.pty.PtySession
import com.fem.linexa.service.runtime.pty.PtySessionFactory
import com.fem.linexa.service.workspaceconfig.WorkspaceConfig
import com.fem.linexa.service.workspaceconfig.WorkspaceConfigParser
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock as withLockBlocking
import javax.inject.Inject
import javax.inject.Singleton
import com.fem.linexa.di.SessionCreationDispatcher
import kotlinx.coroutines.CoroutineDispatcher

/**
 * PRoot-backed [ContainerRuntime]. Delegates argv/env construction
 * to [PRootLauncher] and pty allocation to [PtySessionFactory] — this class
 * only owns per-(workspace, terminal) session bookkeeping, per-workspace
 * config.yaml overrides (env, launch shell/args + extra binds
 * all routed through the same fail-open load and the same typed-argv
 * discipline, never shell-interpreted), the one-shot [exec] path, and making
 * sure the bootstrap layout is in place before anything is launched
 * (verification fix #1, 2026-08-02).
 *
 * sessions are keyed by [TerminalKey] (workspaceId, terminalId).
 * W1 keeps the single-terminal call path (default "T0"); each terminal is
 * an independent proot process with its own PROOT_TMP_DIR scope.
 */
@Singleton
class PRootContainerRuntime @Inject constructor(
    private val launcher: PRootLauncher,
    private val ptySessionFactory: PtySessionFactory,
    private val fileManager: WorkspaceFileManager,
    private val configParser: WorkspaceConfigParser,
    private val bootstrapManager: BootstrapManager,
    private val runtimeTrace: RuntimeTrace,
    private val guestRootfsInitializer: GuestRootfsInitializer,
    private val workspaceRepository: WorkspaceRepository,
    /**
     * /ADR-43: the ONE policy every PRoot launch path consumes. It reads
     * the workspace row once, delegates the profile/toggle decision to the
     * domain resolver, and validates `config.yaml` custom binds. This runtime
     * no longer resolves Shared Storage/GPU/persistence itself.
     */
    private val launchPolicyFactory: WorkspaceLaunchPolicyFactory,
    private val workspaceRootFsMetadata: WorkspaceRootFsMetadata,
    /**
     * Host System Information bridge (2026-08-26 track): the Android-host →
     * RootFS seam this runtime is the sole launch authority for. Owns (a) the
     * host-backed /proc overlay refresh layered after the initializer's
     * baseline snapshots and (b) the selective `LINEXA_HOST_*` env injection
     * honoring config.yaml allowlists. Kept OUT of [PRootLauncher] on purpose:
     * the launcher stays pure argv/env construction with its own pinned test
     * surface, and every path that needs host info already passes through here.
     */
    private val hostInfoBridge: HostInfoRuntimeBridge,
    /**
     * Transformation spec: the workspace component-health registry the
     * daemon exit watchers report unexpected daemon deaths to (the workspace
     * then surfaces as Degraded in RuntimeState.Running.health).
     */
    private val healthRegistry: WorkspaceHealthRegistry,
    /**
     * Transformation spec: session-state owner the watchers notify so a
     * daemon death re-aggregates the running workspace's health immediately
     * (not only at the next reconcile).
     */
    private val sessionManager: SessionManager,
    /**
     * 2026-08-30 (session-lifecycle fix): the dispatcher `ptySessionFactory.create`
     * is dispatched onto — the app's main-Looper dispatcher in production
     * ([com.fem.linexa.di.SessionCreationDispatcher]). The vendored
     * `TerminalSession` constructor captures the constructing thread's Looper
     * (no-arg `Handler()` → `mMainThreadHandler`) and drives every emulator
     * state write through it, so construction MUST happen on the main-Looper
     * thread no matter which dispatcher the CALLER arrived on (the exit-driven
     * replacement open arrived on a `Dispatchers.Default` worker and crashed
     * the constructor). Injected so JVM tests can substitute a plain dispatcher.
     */
    @SessionCreationDispatcher
    private val sessionCreationDispatcher: CoroutineDispatcher,
    /**
     * 2026-09 GPU work: the workspace GPU feature's host-side owner. Consulted
     * by the three launch sites (session/daemon/exec) for the guest env and
     * the host `virgl_test_server_android` process; torn down by
     * [closeWorkspaceSessions] and swept for stale processes by
     * [startupRecoverySweep]. Launch-path feature like Shared Storage — the
     * policy's GPU decision is read here, not by the post-launch reconciler,
     * because the guest env must be part of the PRoot argv/env itself.
     */
    private val gpuSupervisor: com.fem.linexa.service.runtime.graphics.WorkspaceGpuSupervisor,
    /**
     * Issue #2 (2026-09-03 rework): the ONE package-operation queue. Owns the
     * per-workspace mutexes (moved out of this class — there must be exactly
     * one lock implementation) plus the queue observability (current owner,
     * waiters, contended-wait logging) that surfaces as "queued behind X"
     * state. Classification lives in [com.fem.linexa.domain.packagemanager.PackageOperationClassifier]
     * so the Shortcuts tab and this runtime agree on what a package operation is.
     */
    private val packageOpCoordinator: com.fem.linexa.domain.packagemanager.PackageOperationCoordinator,
    /**
     * durable package-operation records. A journal failure is
     * logged and the operation still runs — the journal is evidence, not a
     * gate on the user's package manager.
     */
    private val packageOperationJournal: PackageOperationJournal = PackageOperationJournal(),
    /**
     *  (2026-11-23 performance remediation): the process-scoped
     * convergence stamp for the idempotent guest-repair battery. The
     * interactive session path keeps its own [repairConverged] (RN-003,
     * live-PTY gated), while this registry lets one-shot `exec` — the File
     * Manager, Package Manager, feature-provisioner and installer-verification
     * path — stop redoing work that has already succeeded for the same
     * rootfs. Defaulted so test harnesses that do not care about the stamp
     * keep their existing constructor calls.
     */
    private val guestConvergence: GuestConvergenceRegistry = GuestConvergenceRegistry(),
) : ContainerRuntime {

    // Transformation spec: concurrent maps so cross-thread readers
    // (isTerminalAlive/getTerminal/isDaemonAlive from UI-adjacent threads)
    // never read a HashMap mid-resize. Writers keep their mutexes for the
    // compound check-then-act sequences; plain reads are now lock-free and
    // race-free.
    private val sessions = ConcurrentHashMap<TerminalKey, PtySession>()
    private val sessionsLock = Mutex()

    /**
     * RN-001: serialization is PER WORKSPACE, not process-wide. The pre-launch
     * pipeline (bootstrap, guest repair, dpkg preflight, first boot, PTY
     * creation) can take tens of seconds; a single [sessionsLock] around it made
     * every other workspace's open/close wait for the slowest one. A terminal
     * open/close of the same workspace still needs ordering (replace-on-open,
     * tombstoned close-during-start), so each workspace owns one mutex. The
     * map itself is concurrent and only mutated inside that workspace's lock,
     * so cross-workspace map operations stay race-free without a global lock.
     */
    private val workspaceRuntimeLocks = ConcurrentHashMap<String, Mutex>()

    private fun workspaceRuntimeLock(workspaceId: String): Mutex =
        workspaceRuntimeLocks.computeIfAbsent(workspaceId) { Mutex() }

    /**
     * Shutdown gate (workspace stop lifecycle, 2026-12-07).
     *
     * Set for the whole duration of [closeWorkspaceSessions] — i.e. from the
     * moment a stop is committed until the teardown (terminals, tmux server,
     * guest daemons, GPU host, workspace sweep) has finished. While a workspace
     * is in this set, [openTerminal], [execInternal] and [startDaemon] refuse to
     * fork a new PRoot host for it.
     *
     * Without it, a stop that is already reaping processes could race a
     * concurrent "New terminal" / Package Manager command / feature reconcile
     * and leave a freshly forked PRoot tree that the teardown's snapshot never
     * saw — an orphan owned by a workspace the UI already reports as stopped.
     *
     * The gate is intentionally *only* a launch gate: it never waits, never
     * signals, and is cleared in a `finally` so a failed teardown cannot lock a
     * later start out. It does not replace the higher layers' state checks
     * (`WorkspaceTerminalManager.liveWorkspaces`, `RuntimeState`) — it closes
     * the window those layers cannot see, between their check and the fork.
     */
    private val stoppingWorkspaces: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** Test-only observation of the shutdown gate (never used in production). */
    internal fun isWorkspaceStoppingForTest(workspaceId: String): Boolean =
        workspaceId in stoppingWorkspaces

    // one cleanup slot per live component ──────────────────────
    //
    // Every PTY, one-shot Exec, daemon and diagnostic probe that forks a
    // PRoot host publishes a slot while holding the per-workspace launch
    // lock. A workspace stop takes the same lock to set the gate and
    // snapshot the slots, so a fork is either visible to the stop or
    // refused before it can start — never launched after the snapshot.
    //
    // The slot owns the launch identity, scratch scope and activity counter.
    // Cleanup removes the slot and releases resources only after the
    // terminator confirms the component tree is gone; an unconfirmed
    // cleanup leaves everything in place and is retryable. Concurrent
    // callers share one in-flight attempt.
    private enum class ComponentKind { PTY, EXEC, DAEMON }

    private class ComponentSlot(
        val workspaceId: String,
        val component: String,
        val kind: ComponentKind,
        @Volatile var process: Process? = null,
        @Volatile var identity: ProcessIdentity? = null,
        @Volatile var scope: String? = null,
        val activityCounter: AtomicInteger? = null,
        val stopping: AtomicBoolean = AtomicBoolean(false)
    ) {
        val cleanupLock = Any()
        var inFlight: CompletableFuture<Unit>? = null
        val activityReleased = AtomicBoolean(false)
        val scratchReleased = AtomicBoolean(false)
        @Volatile var ptySession: PtySession? = null
        @Volatile var terminalId: String? = null
        @Volatile var managedDaemon: ManagedDaemon? = null
    }

    private val componentSlots = ConcurrentHashMap<String, ConcurrentHashMap<String, ComponentSlot>>()
    private val workspaceLaunchLocks = ConcurrentHashMap<String, ReentrantLock>()

    private fun workspaceLaunchLock(workspaceId: String): ReentrantLock =
        workspaceLaunchLocks.computeIfAbsent(workspaceId) { ReentrantLock() }

    /** rootfs path → workspaceId for diagnostic probes that only receive the
     * launch spec's paths (the source-pinned 3-argument probe signature). */
    private val rootfsWorkspaceIds = ConcurrentHashMap<String, String>()

    private fun rememberRootfsWorkspace(workspaceId: String, rootfsPath: String) {
        val file = File(rootfsPath)
        rootfsWorkspaceIds[file.absolutePath] = workspaceId
        runCatching { file.canonicalPath }.getOrNull()?.let { canonical ->
            rootfsWorkspaceIds[canonical] = workspaceId
        }
    }

    private fun workspaceIdForRootfs(rootfsPath: String): String? {
        val file = File(rootfsPath)
        return rootfsWorkspaceIds[file.absolutePath]
            ?: runCatching { rootfsWorkspaceIds[file.canonicalPath] }.getOrNull()
    }

    private fun workspaceIdForSpec(spec: LaunchSpec): String? {
        val rootfsIndex = spec.args.indexOf("-r")
        val rootfsPath = rootfsIndex
            .takeIf { it >= 0 && it + 1 < spec.args.size }
            ?.let { spec.args[it + 1] }
            ?: return null
        return workspaceIdForRootfs(rootfsPath)
    }

    private fun publishSlot(slot: ComponentSlot) {
        val slots = componentSlots.computeIfAbsent(slot.workspaceId) { ConcurrentHashMap() }
        val existing = slots.putIfAbsent(slot.component, slot)
        check(existing == null) {
            "duplicate component slot '${slot.component}' for workspace ${slot.workspaceId}"
        }
    }

    private fun removeSlot(slot: ComponentSlot) {
        componentSlots[slot.workspaceId]?.remove(slot.component, slot)
    }

    private fun findSlotForSession(session: PtySession): ComponentSlot? =
        componentSlots[session.workspaceId]?.values?.firstOrNull { it.ptySession === session }

    private fun hasPtySlot(workspaceId: String, terminalId: String): Boolean =
        componentSlots[workspaceId]?.get("pty:$terminalId") != null

    private fun releaseSlotActivity(slot: ComponentSlot) {
        val counter = slot.activityCounter ?: return
        if (slot.activityReleased.compareAndSet(false, true)) {
            val remaining = counter.decrementAndGet()
            if (slot.kind == ComponentKind.PTY && remaining <= 0) {
                guestConvergence.invalidate(slot.workspaceId)
            }
        }
    }

    private fun releaseSlotScratch(slot: ComponentSlot) {
        val scope = slot.scope ?: return
        if (slot.scratchReleased.compareAndSet(false, true)) {
            runCatching { bootstrapManager.releaseProotTmpDir(scope) }
                .onFailure { Logger.w(TAG, "release scratch scope $scope failed: ${it.message}") }
        }
    }

    private fun claimSlotCleanup(slot: ComponentSlot): Pair<CompletableFuture<Unit>, Boolean> =
        synchronized(slot.cleanupLock) {
            val existing = slot.inFlight
            if (existing != null) {
                existing to false
            } else {
                val created = CompletableFuture<Unit>()
                slot.inFlight = created
                created to true
            }
        }

    private fun unwrapSlotCleanupFailure(t: Throwable): Throwable = when (t) {
        is CompletionException, is ExecutionException -> t.cause ?: t
        else -> t
    }

    private fun completeSlotCleanupSuccess(slot: ComponentSlot, attempt: CompletableFuture<Unit>) {
        releaseSlotActivity(slot)
        releaseSlotScratch(slot)
        removeSlot(slot)
        synchronized(slot.cleanupLock) {
            if (slot.inFlight === attempt) slot.inFlight = null
        }
        attempt.complete(Unit)
    }

    private fun completeSlotCleanupFailure(
        slot: ComponentSlot,
        attempt: CompletableFuture<Unit>,
        failure: Throwable
    ) {
        synchronized(slot.cleanupLock) {
            if (slot.inFlight === attempt) slot.inFlight = null
        }
        attempt.completeExceptionally(failure)
    }

    private suspend fun awaitSlotFuture(attempt: CompletableFuture<Unit>) {
        if (attempt.isDone) {
            try {
                attempt.get()
            } catch (e: ExecutionException) {
                throw unwrapSlotCleanupFailure(e)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                throw ShutdownIncompleteException("interrupted while awaiting slot cleanup confirmation", e)
            }
            return
        }
        suspendCancellableCoroutine<Unit> { continuation ->
            attempt.whenComplete { _, error ->
                if (!continuation.isActive) return@whenComplete
                if (error != null) {
                    continuation.resumeWithException(unwrapSlotCleanupFailure(error))
                } else {
                    continuation.resume(Unit)
                }
            }
        }
    }

    private fun awaitSlotFutureBlocking(attempt: CompletableFuture<Unit>) {
        try {
            attempt.get()
        } catch (e: ExecutionException) {
            throw unwrapSlotCleanupFailure(e)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw ShutdownIncompleteException("interrupted while awaiting slot cleanup confirmation", e)
        }
    }

    /**
     * Runs [cleanup] once for [slot]. One caller owns the attempt inside a
     * [NonCancellable] region; concurrent callers await the same future and
     * observe the same success or exception. A failure clears the in-flight
     * attempt so a later retry can run again, and resources/slot stay intact.
     */
    private suspend fun runSlotCleanup(slot: ComponentSlot, cleanup: suspend () -> Unit) {
        val (attempt, owner) = claimSlotCleanup(slot)
        if (!owner) {
            awaitSlotFuture(attempt)
            return
        }
        try {
            withContext(NonCancellable) { cleanup() }
            completeSlotCleanupSuccess(slot, attempt)
        } catch (t: Throwable) {
            completeSlotCleanupFailure(slot, attempt, t)
            throw t
        }
    }

    /**
     * Blocking counterpart of [runSlotCleanup] for synchronous process paths
     * (e.g. [runProcess]); both share the same in-flight future, success
     * release order and failure retention.
     */
    private fun runSlotCleanupBlocking(slot: ComponentSlot, cleanup: () -> Unit) {
        val (attempt, owner) = claimSlotCleanup(slot)
        if (!owner) {
            awaitSlotFutureBlocking(attempt)
            return
        }
        try {
            cleanup()
            completeSlotCleanupSuccess(slot, attempt)
        } catch (t: Throwable) {
            completeSlotCleanupFailure(slot, attempt, t)
            throw t
        }
    }

    /** Waits for a stop already in flight for [slot], if any (watcher join). */
    private suspend fun awaitSlotInFlight(slot: ComponentSlot) {
        val attempt = synchronized(slot.cleanupLock) { slot.inFlight } ?: return
        try {
            awaitSlotFuture(attempt)
        } catch (_: Throwable) {
            // The stop owner reports/logs the incomplete cleanup; a watcher
            // must never release state on its behalf.
        }
    }

    /**
     * one per-attempt one-shot host launch request. The request owns a
     * fresh scratch scope and activity reservation from creation until either
     * (a) ownership transfers to the published [slot] after fork, whose
     * confirmed-only cleanup releases them, or (b) an unstarted request is
     * released. [transferred] is set only after a process was actually forked;
     * [released] makes the non-transferred release idempotent.
     */
    private class ProcessSlotRequest(
        val workspaceId: String,
        val component: String,
        val kind: ComponentKind,
        val scope: String,
        val tmpDir: File,
        val activityCounter: AtomicInteger,
        val slot: ComponentSlot
    ) {
        val released = AtomicBoolean(false)
        val transferred = AtomicBoolean(false)
    }

    private fun createProcessSlotRequest(
        workspaceId: String,
        prefix: String,
        kind: ComponentKind = ComponentKind.EXEC
    ): ProcessSlotRequest {
        val scope = "$prefix-${UUID.randomUUID()}"
        val tmp = bootstrapManager.scopedProotTmpDir(scope)
        val counter = inflightExecs.computeIfAbsent(workspaceId) { AtomicInteger() }
        val slot = ComponentSlot(
            workspaceId = workspaceId,
            component = "$prefix:$scope",
            kind = kind,
            scope = scope,
            activityCounter = counter
        )
        dpkgHealthLock.withLockBlocking { counter.incrementAndGet() }
        return ProcessSlotRequest(
            workspaceId = workspaceId,
            component = slot.component,
            kind = kind,
            scope = scope,
            tmpDir = tmp,
            activityCounter = counter,
            slot = slot
        )
    }

    private fun specWithAttemptTmp(spec: LaunchSpec, request: ProcessSlotRequest): LaunchSpec =
        spec.copy(env = spec.env + ("PROOT_TMP_DIR" to request.tmpDir.absolutePath))

    private fun releaseUntransferredProcessRequest(request: ProcessSlotRequest) {
        if (request.transferred.get()) return
        if (!request.released.compareAndSet(false, true)) return
        releaseSlotActivity(request.slot)
        releaseSlotScratch(request.slot)
    }

    /**
     * Confirmed-only cleanup for a one-shot exec/probe slot. Missing or
     * incomplete launch identity fails closed; the terminator must report a
     * complete scan with no survivors and nothing unresolved. The JVM [Process]
     * host is reaped only after that confirmation.
     */
    private fun terminateProcessSlot(slot: ComponentSlot) {
        val identity = slot.identity
        if (identity == null || !identity.isComplete) {
            throw ShutdownIncompleteException(
                "exec cleanup: no complete host identity for ${slot.component} in workspace ${slot.workspaceId}"
            )
        }
        val report = terminator().terminate(
            roots = listOf(identity),
            graceMs = EXEC_TIMEOUT_STOP_GRACE_MS,
            hardLimitMs = EXEC_TIMEOUT_STOP_HARD_LIMIT_MS
        )
        Logger.i(
            TAG,
            "exec containment: component=${slot.component} pid=${identity.pid} targets=${report.targets} " +
                "term=${report.signalled} kill=${report.escalated} survivors=${report.survivors} " +
                "unresolved=${report.unresolved} scansComplete=${report.scansComplete}"
        )
        if (!report.confirmed) {
            throw ShutdownIncompleteException(
                "exec cleanup unconfirmed for ${slot.component} in workspace ${slot.workspaceId} " +
                    "(survivors=${report.survivors}, unresolved=${report.unresolved}, " +
                    "scansComplete=${report.scansComplete})"
            )
        }
        slot.process?.let { reapHost(it) }
    }

    /**
     * RN-003: workspaceId → rootfs path for which the full guest repair pass
     * has already succeeded in THIS process. A second terminal of the same
     * live workspace session does not need to repeat the idempotent host-side
     * repairs; the first terminal of every workspace session still runs them
     * (self-heal for imported/old rootfs images). Removed when the last
     * terminal closes, so the next session re-converges.
     */
    private val repairConverged = ConcurrentHashMap<String, String>()

    /** one-shot latch so the full bootstrap forensics dump runs only on
     * the first terminal open of the process, not on every "New terminal". */
    private val bootstrapDiagnosticsDumped = java.util.concurrent.atomic.AtomicBoolean(false)

    /** workspaces whose first-open exec forensics (incl. the blocking
     * guest proot probe) have already run this process. Keyed by workspace so
     * the first open of EACH workspace still captures the cold-start dump;
     * additional terminals of the same workspace skip it. An entry is removed
     * on [closeWorkspaceSessions] so a fresh session re-captures. */
    private val execForensicsDone = java.util.concurrent.ConcurrentHashMap<String, Boolean>()

    /**
     * one-shot exec signatures whose full argv has already
     * been dumped this process. A repeated command (a probe re-run, a feature
     * reconcile, a retry) logs a single summary line instead of the whole
     * block. Bounded: a guest that execs unbounded distinct commands must not
     * grow this map forever.
     */
    private val loggedLaunchSignatures = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /** the launcher env is identical per process — dump once. */
    private val launchEnvDumped = java.util.concurrent.atomic.AtomicBoolean(false)

    // named guest daemons (Xvnc now, sshd later), keyed by (workspace, name).
    // ConcurrentHashMap for the same cross-thread read guarantee as [sessions].
    private val daemons = ConcurrentHashMap<Pair<String, String>, ManagedDaemon>()
    private val daemonsLock = Mutex()

    // component-level process ownership ───────────
    //
    // Before this model, a daemon stop or an exec timeout called
    // killRootfsProcesses(), which signalled every own-UID process whose
    // cmdline referenced the workspace rootfs. That identifies a WORKSPACE,
    // not a COMPONENT: a terminal's bash/apt/vim was killed by an unrelated
    // daemon stop, and the dead-daemon branch had no exclusions at all.
    //
    // Every launch now records its host identity (pid + start time + process
    // group) and termination is scoped to that launch's process tree:
    // snapshot descendants BEFORE killing the host (PRoot tracees are its
    // children; after the host dies they reparent to init), signal by
    // identity (PID reuse is rejected), and verify the tree is gone.
    // The workspace-wide sweep is now used only where a whole workspace is
    // being stopped or recovered, never by a component operation.
    private val processTerminator: ProcessTreeTerminator by lazy {
        ProcessTreeTerminator(
            expectedUid = runCatching { android.os.Process.myUid() }.getOrNull(),
            sender = ProcessSignalSender { target, signal ->
                try {
                    Os.kill(
                        target,
                        if (signal == ProcessSignal.TERM) android.system.OsConstants.SIGTERM
                        else android.system.OsConstants.SIGKILL
                    )
                    true
                } catch (e: Exception) {
                    // ESRCH is normal after a race; let the poll decide.
                    Logger.w(TAG, "containment signal $signal to $target failed: ${e.message}")
                    false
                }
            },
            selfPid = runCatching { android.os.Process.myPid() }.getOrNull()
        )
    }

    /**
     * TEST-ONLY seam: JVM tests cannot call `android.system.Os.kill`, so they
     * inject a terminator whose sender records signals or shells out to the
     * host `kill`. Production never assigns it.
     */
    internal var processTerminatorForTest: ProcessTreeTerminator? = null

    private fun terminator(): ProcessTreeTerminator = processTerminatorForTest ?: processTerminator

    /** Captures a launch identity for later component-scoped termination. */
    private fun captureIdentity(process: Process): ProcessIdentity? =
        captureProcessIdentity(process).also { identity ->
            if (identity == null) {
                Logger.w(TAG, "containment: could not capture /proc identity for a launch — guest tree will not be addressable")
            }
        }

    // 2026-11-13: the guest `sudo` bridge. One per workspace, started when
    // the first terminal opens and stopped when the workspace's last terminal
    // closes / the workspace is stopped. It runs requests through
    // [execInternal] — the same privileged one-shot path Root Shell and the
    // package manager use — and never fakes a uid transition in the caller.
    private val rootExecBridges = ConcurrentHashMap<String, RootExecBridge>()

    // Transformation spec — process supervision: every daemon's exit is
    // observed. An *unexpected* exit (crash or clean death with no stop in
    // flight) is reported to the [WorkspaceHealthRegistry] (degrading the
    // workspace, observable via RuntimeBinder) and mirrored in the trace;
    // an intentional stop is silent. The daemon entry and its scratch scope
    // are always reclaimed either way — no daemon slot can leak.
    private fun watchDaemon(workspaceId: String, name: String, managed: ManagedDaemon) {
        activityWatchScope.launch {
            val exitCode = runCatching { managed.process.waitFor() }.getOrElse { -1 }
            if (managed.stopping.get()) {
                // An intentional stop owns map/scratch cleanup and only
                // releases after confirmation; join any in-flight attempt
                // instead of racing it with a duplicate release.
                awaitSlotInFlight(managed.slot)
                return@launch
            }
            // Unexpected exit: still confirm the component tree before
            // removing the daemon entry or releasing its scratch scope.
            managed.stopping.set(true)
            val slot = managed.slot
            val confirmed = try {
                runSlotCleanup(slot) {
                    withContext(Dispatchers.IO) { terminateDaemonSlot(slot, managed) }
                }
                true
            } catch (t: Throwable) {
                Logger.w(
                    TAG,
                    "§1.83 daemon '$name' unexpected-exit cleanup unconfirmed for $workspaceId: ${t.message}"
                )
                false
            }
            if (confirmed) {
                daemonsLock.withLock {
                    if (daemons[workspaceId to name] === managed) {
                        daemons.remove(workspaceId to name)
                    }
                }
            }
            val detail = if (confirmed) {
                "daemon '$name' exited unexpectedly (exit code $exitCode)"
            } else {
                "daemon '$name' exited unexpectedly (exit code $exitCode); cleanup unconfirmed — state retained"
            }
            Logger.w(TAG, "§1.83 $workspaceId: $detail — workspace degrades, keeps running")
            runtimeTrace.record(workspaceId, detail)
            healthRegistry.reportDegraded(
                workspaceId,
                RuntimeDegradation.DAEMON_COMPONENT_PREFIX + name,
                detail
            )
            sessionManager.refreshHealth(workspaceId)
        }
    }

    // ── (2026-08-25 audit): dpkg-lock safety registry ──────────────
    //
    // The audit proved `ensureDpkgHealthy` could delete `var/lib/dpkg/lock*`
    // while another live guest process for the SAME workspace was mid-dpkg:
    // `openTerminal(T1)` does not stop T0, and one-shot execs (Package
    // Manager UI) run while interactive terminals are alive. Deleting the
    // file a live dpkg holds fcntl-locked lets a second dpkg lock a fresh
    // inode and corrupt the dpkg database.
    //
    // The registry counts, per workspace, every guest process that could
    // legitimately be running dpkg/apt right now:
    //   - live interactive PTY sessions (registered when the pty child is
    //     spawned; released by an awaitExit watcher, so both natural exits
    //     and destroy() release the slot),
    //   - in-flight one-shot execs (registered under [dpkgHealthLock]
    //     BEFORE the process is spawned, released when it has exited).
    // Daemons (Xvnc/sshd) never run package managers, so they deliberately
    // do not gate lock cleanup — counting them would disable stale-lock
    // recovery for the whole lifetime of a desktop session while protecting
    // against nothing.
    //
    // [dpkgHealthLock] makes "consult the registry, then delete locks"
    // atomic against "register a new activity": a cleanup that starts before
    // an activity registers always FINISHES before that activity's process
    // can spawn (registration waits for the lock), so locks are never
    // deleted under a running dpkg. It is a leaf mutex — nothing acquires
    // sessionsLock/daemonsLock while holding it, and openTerminal only takes
    // it in short bounded sections, so terminal startup cannot deadlock.
    private val liveSessions = ConcurrentHashMap<String, AtomicInteger>()
    private val inflightExecs = ConcurrentHashMap<String, AtomicInteger>()
    private val dpkgHealthLock = ReentrantLock()

    // ── LX-2 (2026-08-29): single-owner workspace initialization ────────
    //
    // Every guest-rootfs repair (guest /tmp, /dev/shm, /run, /proc
    // snapshots, hostinfo helper, host /proc overlays, group-db
    // reconciliation, dpkg-health check) is read-modify-write state INSIDE
    // the workspace's rootfs. Multiple entry points mutate it concurrently
    // in practice: openTerminal (serialized by the workspace's runtime lock
    // against other opens of the same workspace, but not against execs), one-shot execs (Package Manager UI,
    // feature provisioners, desktop presets) and daemon starts (Xvnc/sshd)
    // can all run at the same moment for the SAME workspace. The individual
    // ensure* repairs are idempotent but not interleaving-safe (temp-file
    // paths are fixed, read-modify-write sections are not atomic), and the
    //  dpkg-health consult must be atomic with activity registration.
    //
    // This per-workspace mutex makes initialization single-owner: at most
    // one openTerminal/exec/startDaemon at a time performs rootfs repairs
    // for a given workspace, while different workspaces proceed in
    // parallel. It is held ONLY around the repair section — never across
    // process launches — so a long guest command cannot stall another
    // session's bookkeeping.
    //
    // Deliberately never removed (not even on workspace close): an entry is
    // a tiny object, and removing it while a slow in-flight exec still
    // holds the mutex would let a newly-computed mutex bypass the
    // serialization it exists to provide.
    private val workspaceInitLocks = ConcurrentHashMap<String, Mutex>()

    private fun workspaceInitLock(workspaceId: String): Mutex =
        workspaceInitLocks.computeIfAbsent(workspaceId) { Mutex() }

    // ── LX-2 / issue #2: Linexa-initiated package operations are single-owner ──
    //
    // The per-workspace package mutexes and their observability moved to
    // [com.fem.linexa.domain.packagemanager.PackageOperationCoordinator]
    // (2026-09-03): one lock implementation shared by every mutating
    // surface — this runtime's one-shot exec path, and (since the same
    // rework) the Commands tab's package commands, which now run through
    // execCommandStreaming instead of being typed into a terminal. See the
    // coordinator's kdoc for the full architecture.
    //
    // User-terminal apt is untouched (it never passes through this class),
    // so native locking remains the visible behavior for manual use; the
    // guest's APT::Lock::Timeout drop-in makes user-typed apt WAIT for a
    // queued Linexa operation rather than fail.


    /** watchers park on each session's awaitExit and release its slot. */
    private val activityWatchScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /**
     * whether any guest process for [workspaceId] that could be running
     * dpkg/apt is live right now (an alive interactive terminal, or an
     * in-flight one-shot exec).
     */
    private fun hasLiveGuestActivity(workspaceId: String): Boolean =
        (liveSessions[workspaceId]?.get() ?: 0) > 0 ||
            (inflightExecs[workspaceId]?.get() ?: 0) > 0

    /**
     * LX-2: whether a one-shot command is a package-manager operation, and
     * therefore must be serialized per workspace through
     * [packageOpCoordinator]. Delegates to the ONE classifier
     * ([com.fem.linexa.domain.packagemanager.PackageOperationClassifier]) —
     * the Shortcuts tab's routing decision and this runtime's queueing
     * decision must be the same decision.
     */
    private fun isPackageOperation(command: String): Boolean =
        com.fem.linexa.domain.packagemanager.PackageOperationClassifier.isPackageOperation(command)

    /**
     * identity gate for the automatic dpkg preflight.
     *
     * The idle-gated `dpkg --configure -a` preflight is a residual repair path
     * outside the explicit coordinator. It may only run against the
     * workspace's canonical rootfs and a verified active generation whose
     * manifest binds to it. Any uncertainty (missing workspace, symlinked or
     * foreign rootfs, legacy/corrupt generation, missing/mismatched manifest)
     * returns false and the caller defers — it never repairs.
     */
    private fun automaticRepairIdentityVerified(
        workspaceId: String,
        rootfsPath: String
    ): Boolean {
        val base = fileManager.getWorkspaceBasePath(workspaceId)
        val expectedRootfs = runCatching {
            java.io.File(base, "rootfs").toPath().toRealPath().toString()
        }.getOrNull() ?: return false
        val actualRootfs = com.fem.linexa.domain.packagemanager.RootfsOperationIdentity
            .canonicalRootfs(rootfsPath) ?: return false
        if (expectedRootfs != actualRootfs) return false
        val store = RootfsIntegrityStore(base)
        val record = (RootfsGenerationManager(store).read(workspaceId) as? GenerationRead.Valid)
            ?.record
            ?: return false
        if (record.status != GenerationStatus.ACTIVE &&
            record.status != GenerationStatus.LEGACY_UNVERIFIED
        ) {
            return false
        }
        val manifest = store.readManifest()
        return manifest is RootfsIntegrityStore.ManifestRead.Valid &&
            manifest.manifest.generationId == record.generationId &&
            record.manifestSha256 == manifest.sha256
    }

    /**
     * Root-first: every interactive terminal resolves to guest root, and
     * [WorkspaceAccessPolicy.rootEmulationAllowed] allows that baseline in every
     * profile. Keep this gate as the single operation-layer seam so a future
     * policy change is still enforced before launch.
     */
    private suspend fun enforceRootEmulation(
        workspaceId: String,
        asRoot: Boolean,
        identity: com.fem.linexa.service.runtime.container.GuestIdentity
    ) {
        if ((asRoot || identity.isRoot) && !rootEmulationAllowed(workspaceId)) {
            val reason =
                "Root emulation is disabled for workspace $workspaceId by its permission profile"
            Logger.w(TAG, reason)
            runtimeTrace.record(workspaceId, reason)
            throw SecurityException(reason)
        }
    }

    /**
     * Reads the workspace's current permission profile at the moment of use.
     * Root-first terminal policy makes guest root available in every profile;
     * this remains the one runtime lookup for the operation-layer gate.
     */
    private suspend fun rootEmulationAllowed(workspaceId: String): Boolean {
        val attributes = workspaceRepository.getById(workspaceId)?.attributes.orEmpty()
        return WorkspaceAccessPolicy.rootEmulationAllowed(
            WorkspaceAccessPolicy.fromAttributes(attributes).profile
        )
    }

    /**
     * 2026-11-13: starts (idempotently) the guest `sudo` mailbox for
     * [workspaceId]. The bridge itself is Android-free; the privileged
     * execution is this class's existing [execInternal] root-emulated path,
     * including its package-operation queue, dpkg-health preflight,
     * non-interactive environment and operation timeout.
     *
     * Failure is fail-open for the session (a workspace must open even if the
     * mailbox cannot be created) but the guest's helper then reports the
     * unavailable bridge with actionable guidance instead of pretending
     * `sudo` worked.
     */
    private suspend fun ensureRootExecBridge(workspaceId: String, rootfsPath: String) {
        try {
            // Root-first: the guest sudo mailbox uses the same root-emulated
            // execution context as the default terminal, which every profile
            // allows. Keep the operation-layer check so the policy remains the
            // single authority.
            if (!rootEmulationAllowed(workspaceId)) {
                rootExecBridges.remove(workspaceId)?.stop()
                Logger.i(TAG, "root-exec bridge withheld: root emulation disallowed for $workspaceId")
                runtimeTrace.record(
                    workspaceId,
                    "root-exec bridge withheld: permission profile does not allow root emulation"
                )
                return
            }
            // A workspace re-import can move the rootfs; never let a stale
            // bridge keep polling the old tree.
            val existing = rootExecBridges[workspaceId]
            if (existing != null && existing.rootfsPath != rootfsPath) {
                existing.stop()
                rootExecBridges.remove(workspaceId, existing)
            }
            val bridge = rootExecBridges.computeIfAbsent(workspaceId) { ws ->
                RootExecBridge(
                    workspaceId = ws,
                    rootfsPath = rootfsPath,
                    execute = { command, onLine ->
                        execInternal(
                            workspaceId = ws,
                            rootfsPath = rootfsPath,
                            command = command,
                            onLine = onLine,
                            timeoutSeconds = OPERATION_TIMEOUT_SECONDS
                        )
                    },
                    log = { message ->
                        Logger.i(TAG, message)
                        runtimeTrace.record(ws, message)
                    }
                )
            }
            bridge.start()
        } catch (e: ShutdownIncompleteException) {
            // teardown confirmation failures must never be swallowed
            // into an open-terminal "fail-open" diagnostic path.
            throw e
        } catch (e: Exception) {
            Logger.w(TAG, "root-exec bridge could not be started for $workspaceId: ${e.message}")
            runtimeTrace.record(workspaceId, "root-exec bridge start FAILED: ${e.message}")
        }
    }

    private fun stopRootExecBridge(workspaceId: String) {
        rootExecBridges.remove(workspaceId)?.stop()
    }

    /**
     * attaches the exit watcher that releases one live-session slot
     * when [session]'s child exits — for both natural exits and destroy().
     * The slot itself must already have been incremented by the caller
     * BEFORE the pty child was forked (see [openTerminal]): a slot registered
     * only after the fork would leave a window in which a concurrent
     * [execInternal] health check observes an empty registry while the
     * just-forked child is already able to run dpkg.
     */
    private fun watchSessionActivity(session: PtySession, slot: ComponentSlot) {
        activityWatchScope.launch {
            try {
                session.awaitExit()
            } catch (_: Exception) {
                // Session teardown raced us; the slot owns release below.
            } finally {
                // While a stop owns this component, only confirmed cleanup
                // may release the activity slot; a dead PRoot host can still
                // leave live tracees. A natural exit releases immediately.
                if (!slot.stopping.get() && slot.activityReleased.compareAndSet(false, true)) {
                    val remaining = liveSessions[session.workspaceId]?.decrementAndGet() ?: 0
                    // a natural exit ends the interactive session just
                    // like an explicit terminal close, and that session may
                    // have mutated guest state (dpkg/apt, package installs,
                    // doctored files). Invalidate the one-shot convergence
                    // stamp with the last session so the next exec runs the
                    // full repair battery again — including stale-lock
                    // recovery, which must return once every guest process
                    // has ended. Keeping the stamp here made the lock
                    // recovery unreachable.
                    if (remaining <= 0) {
                        guestConvergence.invalidate(session.workspaceId)
                    }
                }
            }
        }
    }

    /**
     * Called before every launch so stale bootstrap symlinks self-heal.
     *
     *  perf: [BootstrapManager.setup] runs the full layout self-heal +
     * binary/manifest validation + host-terminfo install. On the FIRST launch
     * of the process it also dumps the expensive [BootstrapManager.diagnoseAll]
     * forensics (stats/reads every binary, symlink, loader and manifest to build
     * a large string). That dump is a *diagnostic*, not a launch gate — the
     * launch gate is binary-access validation inside setup() itself. Re-running
     * the full dump on EVERY terminal open added real, serialized cost to each
     * "New terminal" (T1/T2/...) under the workspace runtime lock with zero correctness
     * benefit once the layout is known-good. So the dump is gated to the first
     * open of the process; subsequent opens still run setup()'s cheap self-heal
     * and validation, only the forensics string is skipped. Diagnostics remain
     * available on demand (Settings → Debug) via [diagnoseAll].
     *
     * **UI/UX:** the dump is additionally gated on [DebugCapture].
     * made it once-per-process; it was still built and stringified on that first
     * open for a user who has debug info off and can never read it — and building
     * it stats and reads every bundled binary, symlink, loader and manifest. The
     * latch is only consumed when capture is on, so enabling the toggle after a
     * launch still yields the dump on the next open rather than having silently
     * spent it.
     * ** `setup` itself is now memoised per `BootstrapManager`
     * instance (it is a `@Singleton`, so per process). The self-heal + validation
     * pass runs on the first call that converges cleanly and is skipped
     * afterwards, which matters here specifically: this function is reached from
     * `openTerminal`, `execInternal` **and** `startDaemon`, so a cold Desktop
     * start ran the whole pass several times before Xvnc was asked to start
     * (audit). Nothing about the *first* pass changed, and a pass
     * that reports any issue is not memoised, so a broken layout still self-heals
     * on the next launch. Callers that have themselves detected corruption use
     * `forceSetup()` instead; this one has not, so `setup()` is correct here.
     */
    private fun ensureBootstrap() {
        // Phase M0-A: same-thread synchronous section (setup() may hop to IO
        // inside, but this entry point does not suspend while the section is
        // open). Closed in finally.
        val traceSection = PerfTrace.beginSync("Linexa:bootstrap")
        try {
            bootstrapManager.setup()
            if (DebugCapture.isEnabled() && bootstrapDiagnosticsDumped.compareAndSet(false, true)) {
                // log full state once per process for device debugging.
                Logger.d("ContainerRuntime", bootstrapManager.diagnoseAll())
            }
        } finally {
            PerfTrace.endSync(traceSection)
        }
    }

    /**
     * loads the workspace's persisted config.yaml once per
     * launch (fail-open: a missing file is the default case, an unparseable
     * one is logged and ignored by [WorkspaceConfigParser.load]). Every
     * guest-authored override — env, launch shell/args, extra binds — is
     * read from here at launch; the overrides are applied by the
     * callers below.
     */
    private fun loadWorkspaceConfig(workspaceId: String): WorkspaceConfig? =
        configParser.load(File(fileManager.getWorkspaceBasePath(workspaceId), "config.yaml"))

    /**
     * publish the resolved policy's diagnostics through the same
     * component-health registry the daemon watchers use, so a denied custom
     * bind or a fail-closed policy is observable without logcat.
     *
     * Only non-INFO diagnostics degrade the workspace; Shared Storage being
     * off by profile is a normal state, not a failure. The health detail is a
     * comma-separated list of stable diagnostic code names plus the bind
     * index — never prose and never a raw host path.
     */
    private fun reportLaunchPolicy(workspaceId: String, policy: WorkspaceLaunchPolicy) {
        val degraded = policy.diagnostics.filter { it.severity != LaunchDiagnosticSeverity.INFO }
        if (degraded.isEmpty()) {
            healthRegistry.reportHealthy(workspaceId, WorkspaceHealthRegistry.COMPONENT_LAUNCH_POLICY)
        } else {
            healthRegistry.reportDegraded(
                workspaceId,
                WorkspaceHealthRegistry.COMPONENT_LAUNCH_POLICY,
                degraded.joinToString(",") { diagnostic ->
                    diagnostic.code.name + (diagnostic.bindIndex?.let { "#$it" } ?: "")
                }
            )
        }

        policy.diagnostics.forEach { diagnostic ->
            val line = buildString {
                append("launch-policy ").append(workspaceId)
                append(" profile=").append(policy.profile.id)
                append(" code=").append(diagnostic.code.name)
                diagnostic.detailCode?.let { append(" detail=").append(it) }
                diagnostic.bindIndex?.let { append(" bind=").append(it) }
                diagnostic.guestPath?.let { append(" guest=").append(it) }
                diagnostic.sourceRef?.let { append(" source=").append(it) }
            }
            when (diagnostic.severity) {
                LaunchDiagnosticSeverity.INFO -> Logger.i(TAG, line)
                LaunchDiagnosticSeverity.DEGRADED -> Logger.w(TAG, line)
                LaunchDiagnosticSeverity.ERROR -> Logger.e(TAG, line)
            }
        }
    }

    /**
     * Applies the workspace's persisted config.yaml env overrides.
     * Fail-open: a missing file is the default case (no overrides), an
     * unparseable one is logged and ignored by [WorkspaceConfigParser.load].
     *
     *  (Issue 3 fix): a workspace's `linexa.env` is guest-authored
     * content that can come from a user-imported rootfs archive, so it must
     * never be allowed to override host-infrastructure keys
     * ([BootstrapManager.HOST_ENV_KEYS]). Violating entries are dropped with
     * a clear per-key warning so the workspace author can see why their
     * override didn't take effect — enforcement is in code, not a comment.
     *
     * [config] is the same workspace config the launch shell/bind
     * overrides are read from, loaded once by the caller via
     * [loadWorkspaceConfig] — no second disk read.
     */
    private fun applyConfigEnv(workspaceId: String, spec: LaunchSpec, config: WorkspaceConfig?): LaunchSpec {
        if (config == null || config.env.isEmpty()) return spec
        val allowed = config.env.filterKeys { key ->
            if (key in BootstrapManager.HOST_ENV_KEYS) {
                Logger.w(
                    "ContainerRuntime",
                    "Dropping config.yaml env override '$key' for $workspaceId — it is host-launcher-owned (§1.49, " +
                        "protected: ${BootstrapManager.HOST_ENV_KEYS.sorted().joinToString(", ")})"
                )
                false
            } else true
        }
        if (allowed.isEmpty()) return spec
        Logger.d("ContainerRuntime", "Applying ${allowed.size} env override(s) from config.yaml for $workspaceId")
        return spec.copy(env = spec.env + allowed)
    }

    /**
     * Issue #3 (2026-09-03): runs the image's declared one-shot initialization
     * (`linexa.init.post_install` then `linexa.init.first_boot`) inside the
     * guest, once per rootfs, the first time a terminal opens.
     *
     * ## Discipline (why this cannot become a launch-time hazard)
     *
     *  - **Marker:** `{rootfs}/.linexa/first-boot.done` records completion;
     *    every later launch is a file-exists check (zero cost).
     *  - **Bounded attempts:** on failure the attempt counter
     *    (`first-boot.attempts`) increments and the commands retry on the
     *    next launch; after [DeclaredInit.MAX_ATTEMPTS] failures the marker
     *    is written anyway with a `gave-up` body and the failure stays in the
     *    trace — a permanently failing command must not slow every launch
     *    forever, and it must not silently vanish either.
     *  - **Sequential, stop-at-first-failure:** each command is its own
     *    one-shot exec (precise exit code + output per command, issue #12's
     *    diagnostics), and a failed command stops the sequence — declared
     *    init steps are conventionally dependent (later steps assume earlier
     *    ones). Retries re-run the whole list: the schema convention is
     *    idempotent commands (`mkdir -p`, byte-identical writes).
     *  - **Fail-open for the launch:** a failed first boot never blocks the
     *    terminal — the shell opens and the diagnostic lives in the trace
     *    and log. A first boot that cannot complete is a workspace-quality
     *    problem, not a reason to refuse the user a shell.
     *
     * Runs OUTSIDE [workspaceInitLock] (the dpkg preflight has just released
     * it): [execInternal] takes that lock itself, so calling this inside the
     * repair section would self-deadlock.
     */
    private suspend fun runDeclaredFirstBootIfNeeded(
        workspaceId: String,
        rootfsPath: String,
        terminalId: String,
        metadata: RootFsMetadata?
    ) {
        // Phase M0-A: E4 is marked at every exit below, including each skip.
        // The section is ASYNC because the declared commands suspend through
        // execInternal; a synchronous Trace section would cross dispatchers.
        val traceSection = PerfTrace.beginAsync("Linexa:firstBoot")
        try {
            fun markBoot(skipped: Boolean) {
                PerfTrace.markPhase(
                    workspaceId,
                    terminalId,
                    StartupEvent.E4,
                    skipped = skipped
                )
            }

            val init = metadata?.init
            if (init == null) {
                PerfCounters.firstBootSkipped()
                markBoot(skipped = true)
                return
            }
            val commands = init.postInstall + init.firstBoot
            if (commands.isEmpty()) {
                PerfCounters.firstBootSkipped()
                markBoot(skipped = true)
                return
            }
            val rootfs = File(rootfsPath)
            val markerDir = File(rootfs, FIRST_BOOT_MARKER_DIR)
            val marker = File(markerDir, FIRST_BOOT_MARKER_FILE)
            if (marker.isFile) {
                PerfCounters.firstBootSkipped()
                markBoot(skipped = true)
                return
            }
            val context = "distro=${metadata.distro.id} version=${metadata.distro.version ?: "?"} " +
                "arch=${metadata.architecture.abi}"

            try {
                if (!markerDir.isDirectory && !markerDir.mkdirs()) {
                    Logger.w(TAG, "first boot: could not create ${markerDir.absolutePath} — skipping declared init ($context)")
                    PerfCounters.firstBootSkipped()
                    markBoot(skipped = true)
                    return
                }
                val attempts = File(markerDir, FIRST_BOOT_ATTEMPTS_FILE)
                    .takeIf { it.isFile }?.readText()?.trim()?.toIntOrNull() ?: 0
                if (attempts >= DeclaredInit.MAX_ATTEMPTS) {
                    marker.writeText("gave-up after $attempts attempts\n")
                    Logger.w(
                        TAG,
                        "first boot gave up for $workspaceId after $attempts failed attempts — " +
                            "marker written; commands stay available as manual shortcuts ($context)"
                    )
                    runtimeTrace.record(workspaceId, "declaredFirstBoot GAVE-UP after $attempts attempts")
                    PerfCounters.firstBootSkipped()
                    markBoot(skipped = true)
                    return
                }

                Logger.i(TAG, "first boot for $workspaceId: ${commands.size} declared command(s), attempt ${attempts + 1} ($context)")
                runtimeTrace.record(workspaceId, "declaredFirstBoot ENTER commands=${commands.size} attempt=${attempts + 1}")
                PerfCounters.firstBootInvoked()
                for ((index, command) in commands.withIndex()) {
                    runtimeTrace.record(workspaceId, "declaredFirstBoot[$index] ENTER: $command")
                    PerfCounters.firstBootCommand()
                    val result = execInternal(
                        workspaceId,
                        rootfsPath,
                        command = command,
                        onLine = null,
                        timeoutSeconds = COMMAND_TIMEOUT_SECONDS
                    )
                    if (result.exitCode != 0) {
                        val tail = result.output.trim().takeLast(500).ifBlank { "<no output>" }
                        Logger.w(
                            TAG,
                            "declared init command $index FAILED for $workspaceId: cmd='$command' " +
                                "exit=${result.exitCode} output=$tail ($context)"
                        )
                        runtimeTrace.record(
                            workspaceId,
                            "declaredFirstBoot[$index] FAILED exit=${result.exitCode} out=${tail.take(256)}"
                        )
                        File(markerDir, FIRST_BOOT_ATTEMPTS_FILE).writeText((attempts + 1).toString())
                        // The phase ran; a non-zero exit is still "done", not
                        // skipped — the marker/attempt discipline decides retry.
                        markBoot(skipped = false)
                        return
                    }
                    Logger.i(TAG, "declared init command $index ok for $workspaceId ($context)")
                    runtimeTrace.record(workspaceId, "declaredFirstBoot[$index] OK")
                }
                marker.writeText("ok at ${java.time.Instant.now()}\n")
                File(markerDir, FIRST_BOOT_ATTEMPTS_FILE).delete()
                Logger.i(TAG, "first boot completed for $workspaceId ($context)")
                runtimeTrace.record(workspaceId, "declaredFirstBoot COMPLETE")
                markBoot(skipped = false)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: ShutdownIncompleteException) {
                // an unconfirmed command teardown is not a first-boot
                // failure to continue past — propagate it to the opener.
                throw e
            } catch (e: Exception) {
                // Fail-open: never block the terminal over declared init.
                Logger.e(TAG, "first boot threw for $workspaceId — continuing ($context): ${e.message}", e)
                runtimeTrace.record(workspaceId, "declaredFirstBoot THREW ${e.message}")
                markBoot(skipped = false)
            }
        } finally {
            PerfTrace.endAsync("Linexa:firstBoot", traceSection)
        }
    }

    /**
     * Issue #3 (2026-09-03): merges the image's DECLARED
     * `linexa.environment.variables` into the launch environment. Layered
     * BEFORE the config env so the workspace's own config.yaml still wins on
     * a collision ("config wins" semantics), and under the same
     * HOST_ENV_KEYS guard — a declaration can never override host launcher
     * plumbing (PATH/HOME/LD_LIBRARY_PATH/…). variables were validated at
     * import (name shape, single-line values); a fail-open read at launch
     * may still hand us whatever, so the guard re-runs here.
     */
    private fun applyDeclaredEnv(workspaceId: String, spec: LaunchSpec, metadata: RootFsMetadata?): LaunchSpec {
        val declared = metadata?.environment?.variables.orEmpty()
        if (declared.isEmpty()) return spec
        val allowed = declared.filterKeys { key ->
            if (key in BootstrapManager.HOST_ENV_KEYS) {
                Logger.w(
                    "ContainerRuntime",
                    "Dropping declared env variable '$key' for $workspaceId — it is host-launcher-owned (§1.49)"
                )
                false
            } else true
        }
        if (allowed.isEmpty()) return spec
        Logger.d("ContainerRuntime", "Applying ${allowed.size} declared env variable(s) for $workspaceId")
        return spec.copy(env = spec.env + allowed)
    }

    // ── Host System Information pass-through (2026-08-26 track) ────────────
    //
    // Two additive layers, both fail-open, both routed through the injected
    // [hostInfoBridge]. See docs/HOST_SYSTEM_INFO.md for the architecture.

    /**
     * Layer ONE — guest env: after config env so a host-info value can never
     * be overridden by anything except an explicit future decision (the
     * `LINEXA_HOST_` prefix makes collisions impossible today), before any
     * later launch-specific layer (noninteractive etc.).
     */
    private suspend fun applyHostInfoEnv(
        workspaceId: String,
        spec: LaunchSpec,
        config: WorkspaceConfig?
    ): LaunchSpec {
        val keys = hostInfoKeysFor(config)
        if (keys.isEmpty()) return spec
        val additions = runCatching { hostInfoBridge.buildGuestEnv(keys) }
            .getOrElse {
                Logger.w(
                    TAG,
                    "host-info env build failed for $workspaceId — launching without LINEXA_HOST_* vars: ${it.message}"
                )
                emptyMap()
            }
        if (additions.isEmpty()) return spec
        runtimeTrace.record(workspaceId, "hostInfoEnv applied (${additions.size} keys)")
        Logger.d(TAG, "Injecting ${additions.size} host-info env var(s) for $workspaceId: ${additions.keys}")
        return spec.copy(env = spec.env + additions)
    }

    /**
     * Which facts THIS workspace asked for: config allowlist when valid,
     * conservative default set otherwise, NOTHING when `enable: false`.
     */
    private fun hostInfoKeysFor(config: WorkspaceConfig?): Set<HostInfoKey> = when {
        config == null -> HostInfoRuntimeBridge.DEFAULT_GUEST_KEYS
        !config.hostInfo.isEnabledByDefault() -> emptySet()
        else -> config.hostInfo.effectiveKeys(HostInfoRuntimeBridge.DEFAULT_GUEST_KEYS)
    }

    /**
     * Layer TWO — /proc overlay refresh. Called AFTER the initializer's
     * baseline synthetic snapshots at every site that has them; on the
     * strict session path failures abort exactly like a failed baseline
     * snapshot would ([openTerminal]), elsewhere they downgrade to legacy
     * content with a log.
     *
     * Must run inside the IO contexts these sites already own: it is file I/O
     * plus one provider pull.
     */
    private suspend fun refreshHostProcOverlays(rootfs: File, workspaceId: String, strict: Boolean): String? {
        runtimeTrace.record(workspaceId, "hostProcOverlays ENTER")
        try {
            val failure = hostInfoBridge.refreshProcOverlays(rootfs, workspaceId)
            if (failure != null) {
                if (strict) throw IllegalStateException("Guest host /proc overlays failed for $workspaceId: $failure")
                Logger.w(TAG, "host /proc overlays degraded to baseline for $workspaceId: $failure")
            }
            runtimeTrace.record(workspaceId, "hostProcOverlays EXIT ok=${failure == null}")
            return failure
        } catch (e: IllegalStateException) {
            throw e
        } catch (t: Throwable) {
            if (strict) throw t
            Logger.w(TAG, "host /proc overlay refresh threw for $workspaceId — continuing with baseline: ${t.message}")
            runtimeTrace.record(workspaceId, "hostProcOverlays THREW ${t.message}")
            return t.message ?: t::class.java.simpleName
        }
    }

    /**
     *  / RootFS finding 018: resolves the launch shell for [rootfsPath]
     * after applying the workspace's `linexa.launch.shell` override. The
     * override is an absolute guest path used verbatim (single argv token,
     * never shell-interpreted); without one, the default [resolveShellPath]
     * fallback (`/bin/bash` → `/usr/bin/bash` → `/bin/sh`) is preserved.
     *
     *  inserts one step in the middle: the rootfs's declared
     * `linexa.environment.shell`. Precedence is
     * `launch.shell` → `environment.shell` → probe, because the two declared
     * values mean different things — `launch.shell` is an explicit *override
     * of launch behaviour* ('s whole purpose), while
     * `environment.shell` states what the image's login shell **is**. A
     * statement of fact must not beat an explicit override, but it must beat
     * a guess.
     *
     * RootFS finding 018: both declared paths are validated with
     * [GuestShellValidator] before use — existing regular file, executable,
     * and (for scripts/ELF) a resolvable interpreter. `launch.shell` used to
     * be returned unchecked, so a typo or a directory made every terminal
     * fail with exit 127. A rejected value is logged with the concrete reason
     * and resolution continues fail-open; the validator also surfaces the
     * fallback through [runtimeTrace] for diagnostics. UI health wiring is
     * part of the terminal-recovery work.
     */
    private fun resolveLaunchShell(rootfsPath: String, config: WorkspaceConfig?, workspaceId: String): String {
        val rootfs = File(rootfsPath)
        val override = config?.launch?.shell
        if (override != null) {
            val rejection = GuestShellValidator.validate(rootfs, override)
            if (rejection == null) {
                Logger.i("ContainerRuntime", "config.yaml launch.shell override for $workspaceId: $override (replaces resolveShellPath default)")
                runtimeTrace.record(workspaceId, "launchShell override accepted: $override")
                return override
            }
            Logger.w(
                "ContainerRuntime",
                "config.yaml launch.shell '$override' rejected for $workspaceId: $rejection — " +
                    "falling back to environment.shell/probe"
            )
            runtimeTrace.record(workspaceId, "launchShell override rejected: $override ($rejection)")
        }
        val declared = workspaceRootFsMetadata.of(workspaceId)?.environment?.shell
        if (declared != null) {
            val rejection = GuestShellValidator.validate(rootfs, declared)
            if (rejection == null) {
                Logger.i(
                    "ContainerRuntime",
                    "§1.118 using declared linexa.environment.shell for $workspaceId: $declared (skips the shell probe)"
                )
                runtimeTrace.record(workspaceId, "launchShell declared accepted: $declared")
                return declared
            }
            Logger.w(
                "ContainerRuntime",
                "§1.118 declared linexa.environment.shell '$declared' rejected for $workspaceId: $rejection — " +
                    "falling back to the probe"
            )
            runtimeTrace.record(workspaceId, "launchShell declared rejected: $declared ($rejection)")
        }
        val probed = resolveShellPath(rootfsPath)
        runtimeTrace.record(workspaceId, "launchShell probe: $probed")
        return probed
    }

    /**
     * Detect which shell exists inside [rootfsPath]. Checks common locations
     * in priority order: `/bin/bash` → `/usr/bin/bash` → `/bin/sh`.
     *
     * This avoids hardcoding `/bin/bash` (default) which fails on
     * Alpine, minimal Fedora, and other rootfs images that ship only
     * busybox ash. Every supported distro (— Debian/Ubuntu/Arch/Fedora/Alpine)
     * guarantees `/bin/sh`; bash is checked first for the full login
     * experience (bash history, prompt, profile), but `/bin/sh` is always
     * available as a fallback.
     */
    private fun resolveShellPath(rootfsPath: String): String {
        val rootfs = File(rootfsPath)
        for (candidate in SHELL_CANDIDATES) {
            if (File(rootfs, candidate).exists()) return candidate
        }
        // Final fallback — `/bin/sh` exists in every POSIX rootfs, but if
        // even that's missing the session will report a clear error from
        // proot itself rather than a silent "shell not found".
        return "/bin/sh"
    }

    /**
     * Resolves the identity a terminal launches as from the guest's passwd
     * database. This is launch work, not repair work: it must run for every
     * terminal, including one that opens while the workspace's host-side
     * repair pipeline is skipped as already converged (RN-003).
     *
     * @return identity, resolved HOME and resolved USER
     */
    private fun resolveLaunchIdentity(
        rootfs: File,
        guestEnv: GuestEnvironmentResolver.GuestEnvironment,
        asRoot: Boolean
    ): Triple<GuestIdentity, String, String> {
        // Root-first terminal policy (2026-12-23): EVERY newly created
        // interactive terminal launches as guest root (`-0`, /root). The
        // `asRoot`/`guestEnv` inputs stay in the signature for the existing
        // call/trace contract and optional normal-user account provisioning,
        // but neither can silently select the UID-1000 account for a default
        // session. `GuestIdentity.root()` still carries `-0`; the normal-user
        // identity (`--change-id`) remains available to explicit callers.
        @Suppress("UNUSED_VARIABLE")
        val requestedAsRoot = asRoot
        @Suppress("UNUSED_VARIABLE")
        val declaredNormalUser = guestEnv.user
        val identity = TerminalIdentityPolicy.defaultTerminalIdentity(rootfs)
        return Triple(identity, identity.home, identity.name)
    }

    /**
     * Root-first (2026-12-23): every newly created interactive terminal — the
     * historical `asRoot = false` default, Root Shell, shortcuts, app
     * launchers and restored/restarted sessions — resolves to guest root
     * (`-0`, `/root`). The optional normal-user identity is only reachable
     * through [openNormalUserTerminal], never implicitly.
     */
    private enum class TerminalIdentityMode {
        ROOT_DEFAULT,
        OPTIONAL_NORMAL_USER
    }

    /**
     * Resolves the OPTIONAL normal-user (`linexa` / `--change-id`) identity.
     * Only [TerminalIdentityMode.OPTIONAL_NORMAL_USER] calls this; default
     * terminals use [resolveLaunchIdentity] (root).
     */
    private fun resolveNormalUserLaunchIdentity(
        rootfs: File,
        guestEnv: GuestEnvironmentResolver.GuestEnvironment
    ): Triple<GuestIdentity, String, String> {
        val identity = TerminalIdentityPolicy.optionalNormalUserIdentity(
            rootfs = rootfs,
            declaredUser = guestEnv.user,
            declaredHome = guestEnv.home
        )
        return Triple(identity, identity.home, identity.name)
    }

    /**
     * Default interactive arguments for [shellPath].
     *
     * `--login` is a GNU long option. Bash, zsh and busybox ash accept it,
     * but Debian/Ubuntu's dash does not: it prints `Illegal option --` and
     * exits 2 before running anything. The shell probe deliberately falls
     * back to `/bin/sh` when a rootfs has no bash, so the default must use
     * the POSIX `-l` spelling for `sh`/`dash`. A user-declared shell keeps
     * its historical `--login` unless it is one of those POSIX shells; an
     * explicit `linexa.launch.shellArgs` still wins for every other shell.
     */
    internal fun defaultLoginArgs(shellPath: String): List<String> =
        if (shellPath.substringAfterLast('/') in POSIX_SH_SHELLS) {
            listOf("-l")
        } else {
            listOf("--login")
        }

    override suspend fun openTerminal(
        workspaceId: String,
        rootfsPath: String,
        terminalId: String,
        asRoot: Boolean
    ): PtySession = openTerminal(
        workspaceId = workspaceId,
        rootfsPath = rootfsPath,
        terminalId = terminalId,
        asRoot = asRoot,
        persistenceRequest = false
    )

    /**
     * the four-argument call above is the unchanged default (no
     * per-launch persistence request). This overload is the one the launcher
     * uses when an app's [com.fem.linexa.domain.launcher.AppLaunchProfile]
     * asks to keep its session alive. The request is passed to the policy
     * factory, which ORs it with the workspace's own opt-in; it can enable
     * the tmux backend for this launch but never disable the workspace one.
     */
    override suspend fun openTerminal(
        workspaceId: String,
        rootfsPath: String,
        terminalId: String,
        asRoot: Boolean,
        persistenceRequest: Boolean
    ): PtySession {
        // Fast-fail the shutdown gate BEFORE waiting on the per-workspace
        // runtime mutex: a teardown holds that mutex for its whole duration
        // (including bounded process containment), so a call arriving once the
        // stop has committed must be refused immediately instead of queueing
        // behind the teardown and racing it after the gate reopens.
        check(workspaceId !in stoppingWorkspaces) {
            "Workspace $workspaceId is stopping; refusing to open a new terminal"
        }
        return openTerminalLocked(
            workspaceId,
            rootfsPath,
            terminalId,
            asRoot,
            persistenceRequest,
            identityMode = TerminalIdentityMode.ROOT_DEFAULT
        )
    }

    /**
     * Explicit OPTIONAL normal-user (`linexa`) terminal path. See
     * [ContainerRuntime.openNormalUserTerminal]; default sessions never call
     * this. The same shutdown gate/lock/repair path runs, only the launch
     * identity mode differs (`--change-id` instead of `-0`).
     */
    override suspend fun openNormalUserTerminal(
        workspaceId: String,
        rootfsPath: String,
        terminalId: String,
        persistenceRequest: Boolean
    ): PtySession {
        check(workspaceId !in stoppingWorkspaces) {
            "Workspace $workspaceId is stopping; refusing to open a new terminal"
        }
        return openTerminalLocked(
            workspaceId,
            rootfsPath,
            terminalId,
            asRoot = false,
            persistenceRequest = persistenceRequest,
            identityMode = TerminalIdentityMode.OPTIONAL_NORMAL_USER
        )
    }

    private suspend fun openTerminalLocked(
        workspaceId: String,
        rootfsPath: String,
        terminalId: String,
        asRoot: Boolean,
        persistenceRequest: Boolean,
        identityMode: TerminalIdentityMode
    ): PtySession = workspaceRuntimeLock(workspaceId).withLock {
        // Shutdown gate: a stop that has already committed must never be raced
        // by a new pty. Checked under the per-workspace lock, i.e. before any
        // bootstrap/repair/fork work, so a create that lost the race to a stop
        // fails deterministically instead of forking a tree the teardown's
        // snapshot cannot see.
        check(workspaceId !in stoppingWorkspaces) {
            "Workspace $workspaceId is stopping; refusing to open a new terminal"
        }
        // Root-first: guest root emulation is allowed in every permission
        // profile because it is the default terminal identity. The
        // operation-layer check remains as the single policy gate.
        if (asRoot && !rootEmulationAllowed(workspaceId)) {
            val reason =
                "Root emulation is disabled for workspace $workspaceId by its permission profile"
            Logger.w(TAG, reason)
            runtimeTrace.record(workspaceId, reason)
            throw SecurityException(reason)
        }
        val key = TerminalKey(workspaceId, terminalId)
        val t0 = System.currentTimeMillis()
        // Diagnostic probes only receive the launch spec's rootfs path; keep
        // the workspace association so probe slots are owned per workspace.
        rememberRootfsWorkspace(workspaceId, rootfsPath)
        // Phase M0-A: bind this open to the workspace-start trace (or start a
        // terminal-open trace without E0 when this is an extra terminal).
        PerfTrace.beginTerminalOpen(workspaceId, terminalId)
        Logger.i(TAG, "CHAIN: ENTER openTerminal workspaceId=$workspaceId terminalId=$terminalId rootfs=$rootfsPath")
        runtimeTrace.record(workspaceId, "PRootContainerRuntime.openTerminal ENTER terminalId=$terminalId")
        // setup runs the busybox --install + applet layer + 34-binary
        // validation on the IO dispatcher, never on the RuntimeService Main
        // dispatcher this call arrives on — a slow/wedged busybox used to
        // block openTerminal before Running was ever set, keeping the Terminal
        // stuck on "Connecting to workspace session…".
        runtimeTrace.record(workspaceId, "ensureBootstrap ENTER")
        withContext(Dispatchers.IO) { ensureBootstrap() }
        runtimeTrace.record(workspaceId, "ensureBootstrap EXIT")
        PerfTrace.markPhase(workspaceId, terminalId, StartupEvent.E1)
        Logger.i(TAG, "CHAIN: ensureBootstrap done elapsed=${elapsed(t0)}")
        // replace any prior session for THIS (workspace, terminal)
        // key first (its scratch dir is released below), then create a fresh
        // per-session PROOT_TMP_DIR scope owned by this session. Each terminal
        // is an independent proot process with its own scratch scope, so a
        // second terminal in the same workspace cannot clobber the first's.
        // tmux is no longer part of the startup path (the pty executes
        // proot directly), so there is no stale detached tmux server to kill
        // on open; the kill-server helper stays only for close/future
        // persistence.
        //
        // 2026-12-07 (terminal replacement lifecycle): a replaced session is
        // retired through [retireSessionTree], not a bare `destroy()`. The old
        // session stays registered until its component tree is confirmed
        // gone: a failed retirement keeps the old terminal, its slot and its
        // scratch scope intact and aborts the replacement.
        val previous = sessions[key]
        if (previous != null) {
            runtimeTrace.record(workspaceId, "retiring replaced session for terminalId=$terminalId before reopen")
            retireSessionTree(previous)
            sessions.remove(key, previous)
        }
        if (hasPtySlot(workspaceId, terminalId)) {
            throw ShutdownIncompleteException(
                "terminal $terminalId in workspace $workspaceId still has an unresolved PTY component; " +
                    "refusing to open a replacement"
            )
        }
        runtimeTrace.record(workspaceId, "replaced prior session (if any) for terminalId=$terminalId")

        // the guest rootfs must have a usable /tmp (drwxrwxrwt)
        // BEFORE bash is launched. Distro tarballs (Debian/Ubuntu) omit
        // /tmp entirely — it is a tmpfs mount created at boot — so apt
        // failed with "unable to mkstemp /tmp/apt.sig: No such file or
        // directory" otherwise. This is an idempotent repair on every
        // launch (fresh and already-installed workspaces alike). A
        // failure aborts the session open the same way a missing rootfs
        // does, so a workspace with no usable /tmp never starts broken.
        //
        //  (terminal-freeze fix): the four steps below are all blocking
        // filesystem IO and every one of them used to run on the *caller's*
        // dispatcher, which is `Dispatchers.Main` for BOTH entry points into
        // this function (TerminalsViewModel.viewModelScope, and the workspace
        // launch path through RuntimeService.serviceScope). `releaseProotTmpDir`
        // and `scopedProotTmpDir` each `deleteRecursively()` a scratch tree,
        // `ensureGuestTmp` stats/creates inside the guest image, and the rootfs
        // existence check stats a path on app-private flash. The terminal module runs
        // ALL sessions' output emulation on the Handler its sessions were
        // constructed on (Main) — see the pty comment at the create call below —
        // so any stall here starves every *already-open* terminal's output and
        // input echo, not just this one. They are hoisted into a single IO
        // context: same order, same failure semantics (a throw here is still
        // *before* the try/catch, so no scratch scope needs releasing yet), only
        // a different thread.
        //
        // The block returns the scoped tmp dir, the dpkg health report AND
        // whether the workspace was guest-idle at consult time: the report's
        // consumer (the `dpkg --configure -a` preflight below) runs AFTER the
        // IO hop, and its recovery decision is only allowed to fire when no
        // live guest activity could own the package database (LX-2).
        //
        // LX-2: the whole repair section is single-owner per workspace
        // ([workspaceInitLock]) — concurrent opens (serialized here by the
        // workspace runtime lock) no longer race execs/daemons mutating the same
        // rootfs, and the dpkg-health consult below is atomic with the
        // registration it drives.
        //
        // Issue #4 (2026-09-03): the guest environment (HOME / startup
        // directory / USER) is resolved from the workspace's declared RootFS
        // metadata before the repair section, so the workspace-directory and
        // shell-config ensures below can act on it and the launch spec at the
        // end uses the SAME resolved values. Pure resolution + the
        // WorkspaceRootFsMetadata read (memoized) run here, off the lock.
        val declaredMetadata = workspaceRootFsMetadata.of(workspaceId)
        val guestEnv = GuestEnvironmentResolver.resolve(declaredMetadata)
        // Set inside the repair section below (the workspace ensure can fall
        // back to HOME when the declared directory cannot be created) and read
        // by the launch-spec build at the end — the spec and the ensures must
        // never disagree about where the terminal opens.
        var resolvedStartupDirectory = guestEnv.startupDirectory
        // Root-first: start from the guest root identity; the repair section
        // below resolves the real root passwd record and optional normal-user
        // account before the launch spec is built.
        var guestIdentity = GuestIdentity.root()
        // 2026-12-23 unified root-first architecture: an older workspace's
        // persisted declaration still identifies the optional normal account,
        // while every interactive terminal resolves to guest root below.
        var resolvedGuestHome = GuestIdentity.ROOT_HOME
        var resolvedGuestUser = GuestIdentity.ROOT_NAME
        var repairSkipped = false
        // Phase M0-A: this block contains suspend calls, so it is an ASYNC
        // trace section (a synchronous section would cross dispatcher hops).
        val repairTrace = PerfTrace.beginAsync("Linexa:guestRepairs")
        val (tmp, dpkgReport, guestIdle) = try {
            withContext(Dispatchers.IO) {
            bootstrapManager.releaseProotTmpDir(prootTmpScope(workspaceId, terminalId))

            val rootfs = File(rootfsPath)
            check(rootfs.exists()) { "Rootfs not found at $rootfsPath" }

            // RN-003: the host-side repair pipeline is once per workspace
            // SESSION, not once per terminal. A later terminal in a workspace
            // whose first terminal already converged the rootfs does not need
            // to repeat the idempotent ensure*/snapshot passes; the first
            // terminal of every session still runs them, so imported/old
            // workspaces keep healing on their next open. The skip requires a
            // LIVE pty of this workspace: if the first shell crashed or the
            // last terminal closed (which removes the stamp), the pass runs
            // again. Per-terminal work (tmp scope allocation, config/shell
            // resolution, env) stays outside this block.
            val repairAlreadyConverged = repairConverged[workspaceId] == rootfsPath &&
                sessionsLock.withLock {
                    sessions.values.any { it.workspaceId == workspaceId && it.isAlive }
                }
            val (dpkgReport, guestIdle) = if (repairAlreadyConverged) {
                repairSkipped = true
                PerfCounters.repairSkipped()
                runtimeTrace.record(
                    workspaceId,
                    "guest repair pipeline SKIP (workspace session already converged for $rootfsPath)"
                )
                GuestRootfsInitializer.DpkgHealthReport(
                    needsConfigure = false,
                    freedLocks = 0,
                    lowFreeSpace = false
                ) to false
            } else {
                PerfCounters.repairPipelineInvoked()
                workspaceInitLock(workspaceId).withLock {
                runtimeTrace.record(workspaceId, "ensureGuestTmp ENTER")
                PerfCounters.repairOperation()
                guestRootfsInitializer.ensureGuestTmp(rootfs, workspaceId)?.let { message ->
                    throw IllegalStateException("Guest /tmp could not be prepared for $workspaceId: $message")
                }
                runtimeTrace.record(workspaceId, "ensureGuestTmp EXIT")

                //  (2026-08-25 audit): the guest's POSIX shm surface. Same
                // self-heal-before-launch shape as /tmp: existing/imported
                // workspaces get /dev/shm on their next launch, fresh ones start
                // clean from the installer's ENSURE_DEV_SHM step. Strict gate —
                // a failed chmod here means something is deeply wrong with the
                // rootfs, and a session without working /tmp was already fatal.
                runtimeTrace.record(workspaceId, "ensureGuestDevShm ENTER")
                PerfCounters.repairOperation()
                guestRootfsInitializer.ensureGuestDevShm(rootfs, workspaceId)?.let { message ->
                    throw IllegalStateException("Guest /dev/shm could not be prepared for $workspaceId: $message")
                }
                runtimeTrace.record(workspaceId, "ensureGuestDevShm EXIT")

                //  (2026-08-26 runtime parity audit): the guest's /run
                // surface. Same shape as /dev/shm: existing/imported workspaces
                // self-heal at launch, fresh ones start clean from the
                // installer's ENSURE_RUN step. Fail-open is NOT appropriate
                // here — like /dev/shm, a missing /run would silently break
                // any package that writes a pidfile/socket to /run, so a
                // failure to prepare aborts the session.
                runtimeTrace.record(workspaceId, "ensureGuestRun ENTER")
                PerfCounters.repairOperation()
                guestRootfsInitializer.ensureGuestRun(rootfs, workspaceId)?.let { message ->
                    throw IllegalStateException("Guest /run could not be prepared for $workspaceId: $message")
                }
                runtimeTrace.record(workspaceId, "ensureGuestRun EXIT")

                //  (2026-08-26 runtime parity audit): the static
                // /proc/stat, /proc/uptime, /proc/loadavg, /proc/version,
                // /proc/vmstat snapshots are NOT written here anymore. The
                // strict host-overlay refresh below is the single owner of
                // those five bind-over names (it used to overwrite the static
                // files immediately), and the static set cannot help a rootfs
                // whose /proc directory is missing — neither writer creates
                // it. Fail-open exec/daemon paths keep the static set as
                // their fallback when the host pull fails.

                // 2026-08-27 expansion: the /usr/local/bin
                // linexa-hostinfo viewer. Idempotent byte-compare + explicit
                // 0755 — installed once per content change, self-heals on roots
                // imported before this step existed.
                runtimeTrace.record(workspaceId, "ensureGuestHostInfo ENTER")
                PerfCounters.repairOperation()
                guestRootfsInitializer.ensureGuestHostInfo(rootfs, workspaceId)?.let { message ->
                    throw IllegalStateException("Guest hostinfo helper could not be prepared for $workspaceId: $message")
                }
                runtimeTrace.record(workspaceId, "ensureGuestHostInfo EXIT")

                // Host System Information layer (2026-08-26 track): replaces the
                // synthetic content above with ANDROID-HOST-derived values
                // (real core count, real uptime, real counters where the host
                // reports them). Strict like the baseline: a workspace that cannot
                // get coherent /proc overlays is treated like one whose other
                // pre-launch guarantees failed.
                PerfCounters.repairOperation()
                refreshHostProcOverlays(rootfs, workspaceId, strict = true)

                // LX-1 (2026-08-29): guest supplementary-group reconciliation.
                // PRoot propagates the app process's LIVE kernel groups into
                // every guest process; the installer's account fixup mirrored
                // them into /etc/group only once at install time, so a drifted
                // Android group set (e.g. the runtime-granted ext_data_rw GID
                // 1077) left new GIDs unnamed — every shell opened with
                // "groups: cannot find name for group ID 1077". Re-run the
                // mirror here so every propagated GID resolves, on every
                // session, deterministically. Fail-open: a cosmetic group-name
                // gap must never block a session.
                runtimeTrace.record(workspaceId, "ensureGuestGroups ENTER")
                PerfCounters.repairOperation()
                guestRootfsInitializer.ensureGuestGroups(rootfs, workspaceId)?.let { message ->
                    Logger.w(TAG, "guest supplementary-group reconciliation failed for $workspaceId — continuing: $message")
                    runtimeTrace.record(workspaceId, "ensureGuestGroups FAILED $message")
                }
                runtimeTrace.record(workspaceId, "ensureGuestGroups EXIT")

                // Root-first (2026-12-23): every interactive terminal opens
                // as guest root (-0, /root) regardless of the caller flag.
                // Keep the optional normal-user account (and its data/home)
                // provisioned; existing workspaces declare `linexa`, while
                // newer root-declared profiles fall back to `linexa` there.
                runtimeTrace.record(workspaceId, "ensureGuestUser ENTER optionalUser=${guestEnv.user}")
                PerfCounters.repairOperation()
                val optionalNormalUser = TerminalIdentityPolicy.optionalNormalUserIdentity(
                    rootfs = rootfs,
                    declaredUser = guestEnv.user,
                    declaredHome = guestEnv.home
                )
                guestRootfsInitializer.ensureGuestUser(
                    rootfs,
                    workspaceId,
                    preferredUser = optionalNormalUser.name,
                    preferredHome = optionalNormalUser.home
                )
                val launchIdentity = if (identityMode == TerminalIdentityMode.OPTIONAL_NORMAL_USER) {
                    resolveNormalUserLaunchIdentity(rootfs, guestEnv)
                } else {
                    resolveLaunchIdentity(rootfs, guestEnv, asRoot)
                }
                enforceRootEmulation(workspaceId, asRoot, launchIdentity.first)
                guestIdentity = launchIdentity.first
                resolvedGuestHome = launchIdentity.second
                resolvedGuestUser = launchIdentity.third
                runtimeTrace.record(
                    workspaceId,
                    "ensureGuestUser EXIT user=${guestIdentity.name} uid=${guestIdentity.uid} " +
                        "gid=${guestIdentity.gid} home=$resolvedGuestHome root=${guestIdentity.isRoot} " +
                        "optionalUser=${optionalNormalUser.name} mode=$identityMode"
                )
                // The startup directory is ALWAYS the resolved home. The
                // declared `linexa.workspace.directory` has been ignored since
                // 2026-09-04; this additionally makes the passwd fact win over
                // a stale declaration.
                resolvedStartupDirectory = resolvedGuestHome

                // 2026-08-31 (terminal appearance): provision the guest's default
                // terminal color scheme (root/.termux/colors.properties) when the
                // workspace ships none. Without it every emulator started from the
                // vendored upstream default palette — background #000000 — so a
                // fresh shell rendered as an (almost) empty pure-black screen: the
                // on-device "new session is black" report. Terminal-owned config
                // file, never overwritten, fail-open — see
                // GuestRootfsInitializer.ensureGuestTerminalColors.
                runtimeTrace.record(workspaceId, "ensureGuestTerminalColors ENTER")
                PerfCounters.repairOperation()
                guestRootfsInitializer.ensureGuestTerminalColors(
                    rootfs,
                    workspaceId,
                    guestHomeDir = resolvedGuestHome
                )?.let { message ->
                    Logger.w(TAG, "guest terminal colors provisioning failed for $workspaceId — continuing: $message")
                    runtimeTrace.record(workspaceId, "ensureGuestTerminalColors FAILED $message")
                }
                runtimeTrace.record(workspaceId, "ensureGuestTerminalColors EXIT")

                // Root-first: make the startup directory real before anything
                // can `-w` into it. The resolved home is `/root` for the
                // default root terminal; the optional linexa home was already
                // ensured alongside the account above.
                runtimeTrace.record(workspaceId, "ensureGuestWorkspace ENTER dir=$resolvedStartupDirectory")
                PerfCounters.repairOperation()
                guestRootfsInitializer.ensureGuestWorkspace(rootfs, workspaceId, resolvedStartupDirectory)?.let { message ->
                    Logger.w(
                        TAG,
                        "guest workspace '$resolvedStartupDirectory' could not be prepared for $workspaceId — " +
                            "falling back to HOME ($resolvedGuestHome): $message"
                    )
                    runtimeTrace.record(workspaceId, "ensureGuestWorkspace FALLBACK to home: $message")
                    // The home itself is also ensured (same fail-open posture:
                    // a missing HOME breaks shell rc lookups and `cd ~`).
                    PerfCounters.repairOperation()
                    guestRootfsInitializer.ensureGuestWorkspace(rootfs, workspaceId, resolvedGuestHome)?.let {
                        Logger.w(TAG, "guest HOME $resolvedGuestHome also missing for $workspaceId: $it")
                    }
                    resolvedStartupDirectory = resolvedGuestHome
                }
                runtimeTrace.record(workspaceId, "ensureGuestWorkspace EXIT dir=$resolvedStartupDirectory")

                // Issue #7 (2026-09-03): Termux-like shell conveniences for
                // EVERY distribution — `la`/`ll`/`l` and colored listings,
                // declared aliases merged over the built-in baseline. Login
                // shells only; fail-open (the shell keeps the distribution's
                // own config on failure).
                runtimeTrace.record(workspaceId, "ensureGuestShellConfig ENTER")
                PerfCounters.repairOperation()
                val effectiveAliases = GuestRootfsInitializer.DEFAULT_SHELL_ALIASES +
                    (declaredMetadata?.shellConfig?.aliases.orEmpty())
                guestRootfsInitializer.ensureGuestShellConfig(rootfs, workspaceId, effectiveAliases)?.let { message ->
                    Logger.w(TAG, "guest shell config provisioning failed for $workspaceId — continuing: $message")
                    runtimeTrace.record(workspaceId, "ensureGuestShellConfig FAILED $message")
                }
                runtimeTrace.record(workspaceId, "ensureGuestShellConfig EXIT")

                //  bug-fix: clean stale dpkg locks + detect partial state
                // before the session opens, so the user's `apt install` does not
                // hit "Sub-process /usr/bin/dpkg returned an error code (1)" from
                // a transaction that was killed mid-flight on a previous launch.
                // The detection is host-side file ops only; if recovery needs a
                // `dpkg --configure -a` inside the guest, that runs as a one-shot
                // exec below (after the scope is allocated) rather than inside this
                // block, so the scratch dir is already in place.
                runtimeTrace.record(workspaceId, "ensureDpkgHealthy ENTER")
                PerfCounters.repairOperation()
                // lock cleanup is gated on the workspace having NO other live
                // guest activity — opening T1 must not delete dpkg locks under a
                // dpkg running in T0. LX-2: the consult + the caller's recovery
                // gate share the SAME idleness value, and both are computed under
                // [dpkgHealthLock] so they are atomic against concurrent
                // session/exec registration (see the /LX-2 blocks above).
                val (dpkgHealth, guestIdle) = dpkgHealthLock.withLockBlocking {
                    val idle = !hasLiveGuestActivity(workspaceId)
                    guestRootfsInitializer.ensureDpkgHealthy(
                        rootfs,
                        workspaceId,
                        allowLockCleanup = idle
                    ) to idle
                }
                runtimeTrace.record(workspaceId, "ensureDpkgHealthy EXIT needsConfigure=${dpkgHealth.needsConfigure} freedLocks=${dpkgHealth.freedLocks} lowFreeSpace=${dpkgHealth.lowFreeSpace} locksBusy=${dpkgHealth.locksBusy}")
                // LX-4 (2026-09-01): make apt in the guest WAIT for a live
                // apt/dpkg transaction instead of erroring with 'could not
                // get lock' — the multi-session `apt update` in terminal A
                // then terminal B / Package Manager report. Host-side file
                // op, idempotent, apt-only images; failure is logged there
                // and non-fatal (guest keeps native fail-fast behavior).
                PerfCounters.repairOperation()
                guestRootfsInitializer.ensureAptLockWait(rootfs, workspaceId)
                dpkgHealth to guestIdle
                }.also { (health, _) ->
                    repairConverged[workspaceId] = rootfsPath
                    // the same successful pass also satisfies the
                    // one-shot exec battery, so the first File Manager /
                    // Package Manager operation after opening a terminal does
                    // not repeat it. A partial dpkg state does NOT mark: the
                    // recovery may be deferred while activity is live, and
                    // the next exec must still examine dpkg itself.
                    if (!health.needsConfigure) {
                        guestConvergence.markConverged(workspaceId, rootfs)
                    }
                }
            }

            // RN-003: skipping the repair pipeline must never skip launch identity.
            // The account's passwd facts are per-terminal launch inputs, not a
            // repair; without this resolution a second terminal opened while the
            // first is live inherited the placeholder `GuestIdentity.root()` and
            // launched with `-0` (a root-owned shell in the user's home). This
            // runs inside the IO context because it reads the guest's passwd.
            // Root-first (2026-12-23): root may request the optional
            // normal-user linexa account; ensureGuestUser(root) creates it and
            // returns the root identity. This keeps linexa/data intact on all
            // fresh workspaces without making it the terminal default.
            if (repairSkipped) {
                val launchIdentity = if (identityMode == TerminalIdentityMode.OPTIONAL_NORMAL_USER) {
                    resolveNormalUserLaunchIdentity(rootfs, guestEnv)
                } else {
                    resolveLaunchIdentity(rootfs, guestEnv, asRoot)
                }
                enforceRootEmulation(workspaceId, asRoot, launchIdentity.first)
                guestIdentity = launchIdentity.first
                resolvedGuestHome = launchIdentity.second
                resolvedGuestUser = launchIdentity.third
                resolvedStartupDirectory = resolvedGuestHome
                runtimeTrace.record(
                    workspaceId,
                    "launchIdentity (repair skipped): user=$resolvedGuestUser " +
                        "uid=${guestIdentity.uid} home=$resolvedGuestHome root=${guestIdentity.isRoot}"
                )
                // The per-home pieces of the repair pass are still per-terminal:
                // a Root Shell opened after a normal terminal must get its own
                // colors file (the known pure-black first-screen case) and a
                // real startup directory. Both are write-once and fail-open.
                guestRootfsInitializer.ensureGuestTerminalColors(
                    rootfs,
                    workspaceId,
                    guestHomeDir = resolvedGuestHome
                )?.let { message ->
                    Logger.w(TAG, "guest terminal colors provisioning failed for $workspaceId — continuing: $message")
                    runtimeTrace.record(workspaceId, "ensureGuestTerminalColors FAILED $message")
                }
                guestRootfsInitializer.ensureGuestWorkspace(
                    rootfs,
                    workspaceId,
                    resolvedStartupDirectory
                )?.let { message ->
                    Logger.w(TAG, "guest workspace '$resolvedStartupDirectory' could not be prepared for $workspaceId — continuing: $message")
                    runtimeTrace.record(workspaceId, "ensureGuestWorkspace FAILED $message")
                }
            }

            // the tmp scope AND the health report (with its idleness
            // gate) travel out together.
            Triple(
                bootstrapManager.scopedProotTmpDir(prootTmpScope(workspaceId, terminalId)),
                dpkgReport,
                guestIdle
            )
            }
        } finally {
            PerfTrace.endAsync("Linexa:guestRepairs", repairTrace)
        }
        // Phase M0-A (E2): the repair phase completed — skipped when the
        // workspace session was already converged.
        PerfTrace.markPhase(workspaceId, terminalId, StartupEvent.E2, skipped = repairSkipped)
        try {
            //  bug-fix — pre-flight `dpkg --configure -a` when the
            // health report said the guest's dpkg database was in a partial
            // state. Runs as a one-shot PRoot exec (separate process from the
            // interactive bash session that is about to open) so the user
            // never sees the recovery output interleaved with their shell.
            // Bounded by COMMAND_TIMEOUT_SECONDS; failures are logged but
            // non-fatal — a terminal that opens into a still-broken dpkg is
            // strictly better than one that refuses to open at all.
            //
            // LX-2: the recovery fires ONLY when the workspace was guest-idle
            // at consult time. While any live guest process exists (an apt
            // running in another terminal, an in-flight Package-Manager-UI
            // exec, a provisioner install), the "partial state" evidence is
            // ambiguous — it is just as likely the LIVE transaction's own
            // artifacts (apt writes `archives/partial` while downloading,
            // dpkg writes `updates/` mid-transaction) — and starting a
            // package operation against a live one is the avoidable
            // "Waiting for cache lock … held by process NNNN (apt)"
            // contention this file must never create itself. In that case
            // recovery is DEFERRED to the next launch that observes an idle
            // workspace (dpkg's own fcntl locking keeps every intervening
            // user operation safe in the meantime).
            var dpkgPhaseSkipped = true
            // the automatic preflight is a residual repair path that
            // runs OUTSIDE the explicit recovery coordinator. It may only act
            // when the workspace, its canonical rootfs, its active generation
            // and its manifest all bind. Anything less is a deferral, never a
            // repair: the explicit recovery card remains the only place that
            // can act on an unverified identity, and it refuses it too.
            val automaticRepairTrusted =
                !dpkgReport.needsConfigure || automaticRepairIdentityVerified(workspaceId, rootfsPath)
            if (dpkgReport.needsConfigure && !automaticRepairTrusted) {
                PerfCounters.dpkgRecoveryDeferred()
                val notice = "dpkg --configure -a preflight BLOCKED for $workspaceId " +
                    "(terminal $terminalId): workspace/rootfs/generation/manifest identity is " +
                    "not verified — no automatic repair will run (LNX-034)"
                Logger.w(TAG, notice)
                runtimeTrace.record(workspaceId, "dpkg --configure -a preflight BLOCKED (unverified identity)")
            } else if (dpkgReport.needsConfigure && (!guestIdle || dpkgReport.locksBusy)) {
                PerfCounters.dpkgRecoveryDeferred()
                val reason = if (dpkgReport.locksBusy) {
                    "a live dpkg lock holder was detected (RFS-001)"
                } else {
                    "live guest activity may own the dpkg database"
                }
                val notice = "dpkg --configure -a preflight DEFERRED for $workspaceId (terminal $terminalId): " +
                    "$reason — recovery will run at the next idle launch (LX-2)"
                Logger.i(TAG, notice)
                runtimeTrace.record(
                    workspaceId,
                    "dpkg --configure -a preflight DEFERRED " +
                        (if (dpkgReport.locksBusy) "(live dpkg lock holder)" else "(live guest activity)")
                )
            } else if (dpkgReport.needsConfigure) {
                dpkgPhaseSkipped = false
                PerfCounters.dpkgRecoveryInvoked()
                runtimeTrace.record(workspaceId, "dpkg --configure -a preflight ENTER")
                Logger.i(TAG, "CHAIN: preflight dpkg --configure -a for $workspaceId (terminal $terminalId)")
                // Phase M0-A: suspend exec, so async trace section.
                val dpkgTrace = PerfTrace.beginAsync("Linexa:dpkgRecovery")
                try {
                    val recovery = try {
                        execInternal(
                            workspaceId,
                            rootfsPath,
                            command = "dpkg --configure -a",
                            onLine = null,
                            timeoutSeconds = COMMAND_TIMEOUT_SECONDS
                        )
                    } finally {
                        PerfTrace.endAsync("Linexa:dpkgRecovery", dpkgTrace)
                    }
                    if (recovery.exitCode != 0) {
                        Logger.w(
                            TAG,
                            "preflight dpkg --configure -a exit=${recovery.exitCode} for $workspaceId " +
                                "(continuing to open the session) — output: ${recovery.output.take(512)}"
                        )
                        runtimeTrace.record(
                            workspaceId,
                            "dpkg --configure -a preflight FAILED exit=${recovery.exitCode} output=${recovery.output.take(256)}"
                        )
                    } else {
                        Logger.i(TAG, "CHAIN: preflight dpkg --configure -a ok for $workspaceId")
                        runtimeTrace.record(workspaceId, "dpkg --configure -a preflight OK")
                    }
                } catch (e: ShutdownIncompleteException) {
                    throw e
                } catch (e: Exception) {
                    Logger.e(TAG, "preflight dpkg --configure -a threw for $workspaceId — continuing: ${e.message}", e)
                    runtimeTrace.record(workspaceId, "dpkg --configure -a preflight THREW ${e.message}")
                }
                runtimeTrace.record(workspaceId, "dpkg --configure -a preflight EXIT")
            } else {
                PerfCounters.dpkgRecoveryNotNeeded()
            }
            // Phase M0-A (E3): completed, or skipped when no recovery was
            // needed / it was deferred because the workspace was not idle.
            PerfTrace.markPhase(workspaceId, terminalId, StartupEvent.E3, skipped = dpkgPhaseSkipped)

            // Issue #3 (2026-09-03): declared first-boot initialization.
            // `linexa.init.post_install` + `linexa.init.first_boot` run inside
            // the guest ONCE per rootfs, before the first terminal opens, with
            // a marker file + bounded attempts so a permanently failing
            // command cannot slow every launch forever. Details in
            // [runDeclaredFirstBootIfNeeded]. Light commands only by schema
            // convention (bundled profiles keep these sub-second); the
            // marker/attempt discipline is what keeps heavier declared
            // commands from becoming a launch-time hazard.
            runDeclaredFirstBootIfNeeded(workspaceId, rootfsPath, terminalId, declaredMetadata)

            //  (terminal-freeze fix): argv/env construction is pure
            // computation, but everything it *reads* is blocking IO, and all of
            // it used to run on the caller's Main dispatcher:
            //   * `loadWorkspaceConfig` reads and parses `config.yaml` off flash;
            //   * `resolveLaunchShell` stats the declared shell inside the rootfs
            //     and, without a declaration, probes `/bin/bash` → `/usr/bin/bash`
            //     → `/bin/sh` (up to three guest-image stats);
            //   * `buildLaunchSpec` → `sharedStorageBindMount()` stats external
            //     files, and `prootEnv` resolves the loader binary path.
            // One IO hop covers the whole argv/env construction. `buildLaunchSpec`
            // itself is called with exactly the same arguments as before — no argv,
            // bind, env, ordering or shell-resolution change; only the thread it
            // runs on. replaces the old per-feature reads with ONE
            // [WorkspaceLaunchPolicyFactory.resolve] call inside this same hop,
            // so the terminal, exec, daemon and probe paths share one decision.
            // `config` is returned alongside the spec so the env merge below
            // still uses the SINGLE load this launch performed rather
            // than reading the file a second time.
            val (baseSpec, config, launchPolicy) = withContext(Dispatchers.IO) {
                // config.yaml is loaded ONCE for this launch and feeds
                // the shell override, the shell-args override and the extra
                // binds below — the same fail-open load the env merge uses.
                val loadedConfig = loadWorkspaceConfig(workspaceId)
                val resolvedShell = resolveLaunchShell(rootfsPath, loadedConfig, workspaceId)
                // non-empty `linexa.launch.shellArgs` replaces the
                // default; empty keeps the default behavior for the shell
                // that was actually resolved. RN-01: `--login` is a GNU long
                // option — Debian's dash rejects it and exits 2, so a bash-less
                // rootfs whose probe falls back to `/bin/sh` must use POSIX
                // `-l` instead.
                val shellArgs = loadedConfig?.launch?.shellArgs?.takeIf { it.isNotEmpty() }
                    ?: defaultLoginArgs(resolvedShell)
                val extraBinds = loadedConfig?.launch?.bindMounts.orEmpty()
                val policy = launchPolicyFactory.resolve(
                    workspaceId = workspaceId,
                    requestedBinds = extraBinds,
                    persistenceRequest = persistenceRequest
                )
                if (loadedConfig?.launch?.hasOverrides == true) {
                    Logger.i(
                        "ContainerRuntime",
                        "Applying config.yaml launch overrides for $workspaceId: shell=$resolvedShell args=$shellArgs extraBinds=${extraBinds.size}"
                    )
                }
                Logger.i(
                    "ContainerRuntime",
                    "TERMINAL_CHAIN: openTerminal start workspaceId=$workspaceId terminalId=$terminalId rootfs=$rootfsPath shell=$resolvedShell tmuxAvailable=${launcher.isTmuxAvailable}"
                )
                Triple(
                    launcher.buildLaunchSpec(
                        rootfsPath,
                        command = listOf(resolvedShell) + shellArgs,
                        // Issue #4 (2026-09-03): the terminal opens in the
                        // declared guest WORKSPACE (fallback-resolved inside the
                        // repair section above), while HOME stays the declared
                        // guest home. Previously both were the coupled `-w
                        // /root` + `HOME=/root` default.
                        workingDirectory = resolvedStartupDirectory,
                        homeDirectory = resolvedGuestHome,
                        userName = resolvedGuestUser,
                        prootTmpDir = tmp.absolutePath,
                        launchPolicy = policy,
                        // Root-first: the interactive session's real emulated
                        // identity is guest root (`-0`) for every terminal,
                        // so `id`, `whoami`, `$HOME`, `$SHELL` and the `\u`
                        // prompt all resolve to root@...:/root (~). The
                        // linexa account remains available to explicit normal
                        // user identity paths.
                        identity = guestIdentity,
                        shellPathForEnv = resolvedShell
                    ),
                    loadedConfig,
                    policy
                )
            }
            reportLaunchPolicy(workspaceId, launchPolicy)
            // one-time-per-process seccomp probe so affected OEM
            // kernels get the documented fallback pre-applied to the PTY.
            val seccompSafeSpec = resolveSeccompFallback(baseSpec, workspaceId)
            runtimeTrace.record(workspaceId, "seccomp fallback resolve done (needsNoSeccomp=${BootstrapManager.needsNoSeccomp})")
            Logger.i(TAG, "CHAIN: seccomp fallback resolved needsNoSeccomp=${BootstrapManager.needsNoSeccomp} elapsed=${elapsed(t0)}")
            // tmux removed from the critical startup path. The pty
            // used to be attached to the tmux *client* (`tmux new-session -A
            // -s linexa <proot…>`), and that client exits (code 0) once the
            // tmux server accepts the session — closing the pty with it, so
            // the terminal showed "[exited]" while the detached server kept
            // proot/bash alive invisibly. The pty child now IS proot (the
            // same direct-pty shape tiny_container uses with its shell), so
            // the pty stays alive exactly as long as the guest shell does.
            // tmux persistence remains available via
            // [PRootLauncher.wrapWithTmux]/[TmuxPersist] for a future
            // explicit persistence feature, but nothing calls it at launch.
            //
            // Session Persistence: that future feature is now wired — as an
            // EXPLICIT per-workspace opt-in (the launch policy's persistence
            // flag over `feature.terminal.persistence`, default OFF). Only a
            // workspace that chose persistence is wrapped; the core path below
            // still never sees tmux, and a corrupt metadata row resolving off
            // keeps the workspace on the proven path.
            val persistenceRequested = launchPolicy.persistence
            // 2026-09 GPU work: launch-path provisioning, before the PTY child
            // exists. Confirms (or starts) the workspace's host VirGL server
            // and returns the guest env — EMPTY unless the server is verified
            // running, so a failed bring-up leaves the guest on software
            // rendering (fail-open, file-bridge style). The env merge is
            // unconditional on purpose: an empty map changes nothing.
            val gpuEnv = gpuSupervisor.provisionForLaunch(
                workspaceId = workspaceId,
                rootfsPath = rootfsPath,
                enabled = launchPolicy.gpu
            )
            val envAppliedSpec = applyHostInfoEnv(
                workspaceId,
                applyConfigEnv(
                    workspaceId,
                    // Issue #3: declared image variables first — the user's
                    // config.yaml env (applied after) still wins on collision.
                    applyDeclaredEnv(workspaceId, seccompSafeSpec, declaredMetadata),
                    config
                ),
                config
            ).let { base ->
                if (gpuEnv.isEmpty()) base else base.copy(
                    env = base.env + gpuEnv
                )
            }
            val spec = if (persistenceRequested && launcher.isTmuxAvailable) {
                runtimeTrace.record(
                    workspaceId,
                    "Session persistence: wrapping launch with the per-workspace tmux backend (reattach-or-create, session ${TmuxPersist.sessionNameFor(terminalId)})"
                )
                launcher.wrapWithTmux(envAppliedSpec, workspaceId, terminalId)
            } else {
                if (persistenceRequested) {
                    // Persistence requested but the bundled tmux binary is
                    // unavailable (never observed in production — the binary
                    // ships in every APK). Degrade to the direct path and say
                    // so, rather than failing the launch over a diagnostic.
                    Logger.w(TAG, "$workspaceId: persistence enabled but tmux is unavailable — launching direct")
                    runtimeTrace.record(workspaceId, "Session persistence requested but tmux unavailable — direct launch")
                }
                envAppliedSpec
            }
            Logger.d(
                "ContainerRuntime",
                // same rule as the CHAIN line below — redact before the
                // length cut so a short proot argv cannot expose an export.
                "Opening PTY session for $workspaceId terminal=$terminalId: exec=${spec.executable} args=${SecretRedaction.redact(spec.args.joinToString(" ")).take(384)} envKeys=${spec.env.size} elapsed=${elapsed(t0)}"
            )
            // the pty path forks through terminal-library's native
            // forkpty and never reaches runProcess(), so runProcess's FORENSIC
            // dumps don't cover it. Dump the full child-startup fact set here:
            // final argv, env (PATH/HOME/TERM/TMPDIR/PROOT_*), every path
            // on the exec chain (rootfs, tmux, shell, guest home dirs).
            //
            //  (input-lag fix): this dump runs `probeGuestFilesystem`
            // a FULL second blocking PRoot boot (`/bin/sh -c …`, up to
            // PROBE_TIMEOUT_SECONDS) plus ~20 on-caller-thread fingerprintPath
            // syscall batches. openTerminal's caller-side work runs on
            // Dispatchers.Main and the open is serialized by the workspace
            // runtime lock, so running the probe on EVERY
            // terminal open blocked the main thread for seconds. the terminal module's
            // TerminalSession does ALL output emulation on the main thread
            // (mMainThreadHandler → emulator.append → notifyScreenUpdate), so a
            // wedged main thread starved T0's output AND the new session's
            // input echo — the reported "new session freezes / typing not
            // received / T0 stutters". The probe is a cold-start diagnostic for
            // a failing FIRST launch; re-running it for every additional
            // terminal (T1/T2/...) bought nothing and cost real main-thread
            // time. Gate it to the first open of each workspace per process
            // (when the diagnostic is actually valuable); later opens of the
            // same workspace skip it. The full dump remains available on demand
            // via Settings → Debug.
            //
            // UI/UX: also gated on DebugCapture. bounded this to
            // once per workspace per process; that first run is still a full
            // second blocking PRoot boot plus ~20 syscall batches, on IO,
            // under the workspace runtime lock — paid for a report a user with debug
            // info off cannot read. The latch is only consumed when capture is
            // on, so enabling the toggle later still yields the forensics on the
            // next terminal open instead of finding the latch already spent.
            //  (terminal-freeze fix): the ~20 `fingerprintPath` stat batches
            // that make up this dump ran on the caller's thread — only the nested
            // `probeGuestFilesystem` PRoot boot was already on IO. The whole dump
            // now runs on IO. It stays behind both existing gates (DebugCapture and
            // the once-per-workspace latch) and the latch is still only consumed
            // when capture is on, so gating behaviour is unchanged.
            if (DebugCapture.isEnabled() && execForensicsDone.putIfAbsent(workspaceId, true) == null) {
                withContext(Dispatchers.IO) { logExecForensics(workspaceId, rootfsPath, spec, launchPolicy) }
            }
            Logger.i(
                TAG,
                // redact BEFORE the 384-char cut so a secret cannot
                // survive as a truncated fragment at the boundary.
                "CHAIN: ENTER ptySessionFactory.create exec=${spec.executable} args=${SecretRedaction.redact(spec.args.joinToString(" ")).take(384)} elapsed=${elapsed(t0)}"
            )
            runtimeTrace.record(workspaceId, "PtySessionFactory.create ENTER (exec=${spec.executable}, tmux=${launcher.isTmuxAvailable})")
            //  gate: the pty child MUST be proot directly — never a
            // tmux wrapper. tmux-as-pty-child was the lifecycle
            // regression: the tmux *client* exits 0 once the server accepts
            // the session, closing the pty with it (terminal showed
            // "[exited]" while the detached server kept proot/bash alive
            // invisibly). tmux is an OPTIONAL, non-core backend
            // (PRootLauncher.wrapWithTmux is its only seam); if a change ever
            // routes a CORE launch through it by accident, fail fast and
            // loudly here instead of silently breaking the terminal
            // lifecycle.
            //
            // Session Persistence: the explicit opt-in is the one sanctioned
            // exception — a workspace whose metadata set
            // `feature.terminal.persistence` reaches this check with the
            // tmux executable BY DESIGN (the wrap above records it in the
            // trace), and the core path (persistence off) still refuses.
            check(spec.executable != launcher.tmuxBinaryPath || persistenceRequested) {
                "refusing to run tmux as the core PTY child (executable=${spec.executable}); " +
                    "tmux is optional/non-core — use PRootLauncher.wrapWithTmux explicitly for the persistence backend"
            }
            //  (terminal-freeze fix): this call — and ONLY this call — must
            // run on the app's MAIN Looper thread. It is not an oversight, and it
            // must not be moved to another dispatcher. Two independent properties
            // of the terminal module require the constructing thread to be the
            // Android UI thread:
            //
            //  1. Looper capture. `TermuxPtySession` builds its `TerminalSession`
            //     in a property initializer, and that constructor assigns
            //     `mMainThreadHandler` by instantiating an inner Handler subclass
            //     whose own constructor calls the NO-ARG `android.os.Handler()`
            //     super — which adopts the constructing thread's Looper. On a
            //     Dispatchers.IO/Default worker (no Looper) that throws
            //     "Can't create handler inside thread that has not called
            //     Looper.prepare()", so the session fails to open at all — and
            //     that failure IS the device-reported "Session error:
            //     Can't create handler inside thread
            //     Thread[DefaultDispatcher-worker-N,5,main] …": the
            //     never-zero-terminals replacement open runs from the exit
            //     observer's Dispatchers.Default scope.
            //
            //  2. Single-threaded emulator access. The Handler above is the WRITER
            //     of emulator state (MSG_NEW_INPUT → `mEmulator.append(...)` →
            //     `notifyScreenUpdate()`), while `TerminalView.onDraw`/
            //     `onScreenUpdated` are the READERS, on the UI thread. Across all
            //     19 terminal backend classes only `ByteQueue` (the pty byte
            //     handoff) and `TerminalSession.isRunning`/`getExitStatus` are
            //     synchronized: `TerminalEmulator` and `TerminalBuffer` have no
            //     synchronized members, no monitor blocks and no volatile fields,
            //     and `TerminalBuffer.resize` reallocates its `mLines` array. The
            //     library is safe only because writer and reader are the SAME
            //     thread. Constructing on a HandlerThread would keep the Looper
            //     happy and silently split them, turning every screen update into
            //     an unsynchronized race against the renderer — a correctness
            //     regression traded for a latency win, and a change to session
            //     semantics rather than to dispatch.
            //
            // 2026-08-30 (session-lifecycle fix): the Main requirement is now
            // ENFORCED here — `withContext(Dispatchers.Main.immediate)` — instead
            // of being trusted from every caller. The direct paths (RuntimeService
            // start, TerminalsViewModel create) already ran on Main, but the
            // exit-observer replacement open ran on the manager's
            // Dispatchers.Default scope and crashed the TerminalSession
            // constructor (symptom 1 above). Dispatching at the single choke
            // point every pty creation passes through makes the contract hold for
            // ALL callers — current and future — deterministically, and keeps the
            // blocking host work around it on Dispatchers.IO exactly as before.
            // count this terminal in the dpkg-lock safety registry
            // BEFORE the pty child is forked inside create() — the native
            // fork happens there, and a slot registered only afterwards
            // would leave a window in which a concurrent exec's health check
            // observes an empty registry while the child is already coming
            // up. Released by the awaitExit watcher attached below (natural
            // exit or destroy), or here if the open itself fails.
            val sessionCounter = liveSessions.computeIfAbsent(workspaceId) { AtomicInteger() }
            val sessionSlot = ComponentSlot(
                workspaceId = workspaceId,
                component = "pty:$terminalId",
                kind = ComponentKind.PTY,
                activityCounter = sessionCounter
            )
            sessionSlot.terminalId = terminalId
            var slotPublished = false
            var activityIncremented = false
            var createdSession: PtySession? = null
            var createFailure: Throwable? = null
            var gateClosedAfterCreate = false
            // CC-001: creation and registration are one ownership handoff.
            // `withContext` onto a different dispatcher honours prompt
            // cancellation: if the opener is cancelled while the pty child
            // is being forked, the result is discarded and the catch below
            // never sees the session — a live proot with four threads that
            // no map references. Making the create hop NonCancellable keeps
            // that window closed; the cancellation checkpoint after
            // registration tears the pty down again if the caller is gone.
            // Phase M0-A: async section (the create hop crosses dispatchers
            // and may fork the child). Bound pty id is attached inside
            // TermuxPtySession BEFORE this block runs.
            val ptyTrace = PerfTrace.beginAsync("Linexa:ptyCreation")
            try {
                withContext(sessionCreationDispatcher + NonCancellable) {
                    // Re-check the shutdown gate and publish the slot under the
                    // launch lock immediately before the fork, so a workspace
                    // stop either refuses this launch or snapshots this slot —
                    // it can never miss a fork that happens after its snapshot.
                    workspaceLaunchLock(workspaceId).withLockBlocking {
                        check(workspaceId !in stoppingWorkspaces) {
                            "Workspace $workspaceId is stopping; refusing to open a new terminal"
                        }
                        dpkgHealthLock.withLockBlocking {
                            sessionCounter.incrementAndGet()
                        }
                        activityIncremented = true
                        publishSlot(sessionSlot)
                        slotPublished = true
                    }
                    val session = ptySessionFactory.create(
                        workspaceId = workspaceId,
                        executable = spec.executable,
                        args = spec.args,
                        env = spec.env,
                        // HOST cwd for the forkpty child — deliberately NOT
                        // spec.workingDirectory. That value is the GUEST cwd in argv
                        // (`-w /root`, `HOME=/root`); the native forkpty chdirs on the
                        // HOST before proot/tmux exec, and `/root` does not exist on
                        // the Android host, so the guest path as host cwd killed the
                        // child with chdir("/root") before anything ran. filesDir is a
                        // guaranteed host directory; the guest still starts in /root
                        // once proot is live. See PRootLauncher.hostPtyWorkingDirectory.
                        workingDirectory = launcher.hostPtyWorkingDirectory,
                        // 2026-08-29 (appearance fix): the guest's actual HOME
                        // resolved to its HOST path (<rootfs><HOME>) — the terminal
                        // layer reads its own `.termux/colors.properties` and
                        // `.termux/font.ttf` from there. Only a String crosses this
                        // seam; the container layer stays free of terminal imports.
                        terminalConfigHome = spec.env["HOME"]?.let { home ->
                            File(rootfsPath, home.removePrefix("/")).absolutePath
                        }
                    )
                    createdSession = session
                    workspaceLaunchLock(workspaceId).withLockBlocking {
                        sessionSlot.identity = session.processIdentity
                        sessionSlot.ptySession = session
                        sessionSlot.terminalId = terminalId
                        sessionSlot.scope = prootTmpScope(workspaceId, terminalId)
                        sessions[key] = session
                        gateClosedAfterCreate =
                            workspaceId in stoppingWorkspaces || sessionSlot.stopping.get()
                    }
                }
            } catch (t: Throwable) {
                createFailure = t
            } finally {
                PerfTrace.endAsync("Linexa:ptyCreation", ptyTrace)
            }
            val created = createdSession
            if (created == null) {
                // Failure before a session was forked: remove the pre-fork
                // slot and release only its activity reservation. The scratch
                // scope is released by the outer catch.
                workspaceLaunchLock(workspaceId).withLockBlocking {
                    if (slotPublished && sessionSlot.ptySession == null) {
                        removeSlot(sessionSlot)
                        releaseSlotActivity(sessionSlot)
                    } else if (!slotPublished && activityIncremented) {
                        releaseSlotActivity(sessionSlot)
                    }
                }
                throw createFailure
                    ?: ShutdownIncompleteException("PTY factory returned no session for $workspaceId/$terminalId")
            }
            if (createFailure != null) {
                // A session exists even though the create hop threw (e.g.
                // cancellation on context exit). Restore the slot's ownership
                // data so the confirmed-only retirement below can address it.
                workspaceLaunchLock(workspaceId).withLockBlocking {
                    sessionSlot.identity = created.processIdentity
                    sessionSlot.ptySession = created
                    sessionSlot.terminalId = terminalId
                    sessionSlot.scope = prootTmpScope(workspaceId, terminalId)
                    sessions[key] = created
                }
            }
            val session = created
            // Phase M0-A (E5): the pty exists (the child was forked inside
            // create). Only the first E5 per workspace record is retained.
            PerfTrace.markPhase(workspaceId, terminalId, StartupEvent.E5, ptyId = session.id)
            runtimeTrace.record(workspaceId, "PtySessionFactory.create EXIT pid=${session.pid} isAlive=${session.isAlive}")
            Logger.i(TAG, "CHAIN: ptySessionFactory.create RETURNED pid=${session.pid} isAlive=${session.isAlive} elapsed=${elapsed(t0)}")
            // RN-004: everything after registration must either succeed or
            // hand the pty back. A failure here must retire the whole
            // component tree confirmed-only and remove the session record
            // only after confirmation; an unconfirmed retirement keeps the
            // session/slot/scratch intact and propagates.
            try {
                if (createFailure != null) throw createFailure
                if (gateClosedAfterCreate) {
                    throw IllegalStateException(
                        "Workspace $workspaceId is stopping; refusing to keep a terminal opened during teardown"
                    )
                }
                // CC-001: the pty now exists. If the caller was cancelled during
                // the (non-cancellable) create hop, it must not survive as an
                // unowned session: retire it confirmed-only, unregister it, and
                // propagate cancellation.
                if (!currentCoroutineContext().isActive) {
                    retireSessionTree(session)
                    sessions.remove(key, session)
                    currentCoroutineContext().ensureActive()
                }
                // 2026-11-13: the terminal's shell can now invoke the guest
                // `sudo` helper. Start the mailbox only after the pty is live so
                // the first prompt never races a request without a reader.
                ensureRootExecBridge(workspaceId, rootfsPath)
                // the pty child (a PRoot that could run dpkg at any moment)
                // is live — attach the watcher that releases its pre-registered
                // slot on natural exit or destroy().
                watchSessionActivity(session, sessionSlot)
            } catch (e: Exception) {
                if (e is ShutdownIncompleteException) throw e
                if (sessions[key] === session) {
                    // Confirmed-only retirement: throws and retains everything
                    // when the component tree could not be confirmed gone.
                    retireSessionTree(session)
                    sessions.remove(key, session)
                }
                throw e
            }
            runtimeTrace.record(workspaceId, "openTerminal EXIT (session registered) terminalId=$terminalId")
            Logger.i(
                "ContainerRuntime",
                "TERMINAL_CHAIN: openTerminal end workspaceId=$workspaceId terminalId=$terminalId ptyId=${session.id} pid=${session.pid} isAlive=${session.isAlive}"
            )
            session
        } catch (e: Exception) {
            // Phase M0-A: a failed extra terminal ends its own trace; the
            // workspace-start record (if any) is left for requestStart/stop.
            PerfTrace.abandonTerminalOpen(workspaceId, "terminal-open-failed")
            runtimeTrace.record(workspaceId, "openTerminal FAILURE ${e::class.simpleName}: ${e.message}")
            Logger.i(TAG, "CHAIN: openTerminal FAILURE ${e::class.simpleName}: ${e.message} elapsed=${elapsed(t0)}")
            // Nothing owns the scratch scope yet — drop it so a failed open
            // never leaves a stale PROOT_TMP_DIR behind. Never release scratch
            // when shutdown is unconfirmed or a live PTY slot still owns it:
            // that scratch may still be in use by the unresolved process tree.
            //
            //  (terminal-freeze fix): `releaseProotTmpDir` is a
            // `deleteRecursively()`, so it moves off Main with the rest of the
            // scratch-dir work. `NonCancellable` is load-bearing and not
            // defensive padding: `catch (e: Exception)` also catches
            // `CancellationException`, and a bare `withContext` in an already
            // cancelled coroutine throws before running its block — which would
            // turn "the user backed out mid-open" into a leaked PROOT_TMP_DIR.
            // The previous code was a plain blocking call and therefore always
            // ran; this keeps that guarantee exactly. It does not make anything
            // else uncancellable and does not touch the `throw e` below, so the
            // failure still propagates to the caller unchanged.
            if (e !is ShutdownIncompleteException && !hasPtySlot(workspaceId, terminalId)) {
                withContext(NonCancellable + Dispatchers.IO) {
                    bootstrapManager.releaseProotTmpDir(prootTmpScope(workspaceId, terminalId))
                }
            }
            throw e
        }
    }

    override fun getTerminal(workspaceId: String, terminalId: String): PtySession? =
        sessions[TerminalKey(workspaceId, terminalId)]

    /**
     * full child-startup forensics for the PTY launch path.
     *
     * `runProcess()` already dumps argv/env/path-metadata for one-shot execs,
     * but the pty path goes straight through `PtySessionFactory` →
     * `LibTerminalSession` (native forkpty) and never touches it. Everything
     * needed to diagnose "tmux / proot / shell exited 1 at startup" is logged
     * to logcat AND recorded into the [RuntimeTrace] (so it ships in the Copy
     * Error bundle without logcat): final argv, the complete final env, and a
     * file-metadata fingerprint of every HOST path on the exec chain.
     *
     * HOST and GUEST are reported separately and never mixed: host paths are
     * checked with `java.io.File` (which is HOST-truth), while guest paths are
     * probed INSIDE the rootfs by actually running them through proot (see
     * [probeGuestFilesystem]) — a host `File.exists("/root")` answers about
     * the Android host filesystem and always lies about guest content.
     */
    private suspend fun logExecForensics(
        workspaceId: String,
        rootfsPath: String,
        spec: LaunchSpec,
        launchPolicy: WorkspaceLaunchPolicy
    ) {
        val lines = mutableListOf<String>()
        val fullArgv = listOf(spec.executable) + spec.args
        lines += "=== FORENSIC: PTY child full argv (§1.68) ==="
        fullArgv.forEachIndexed { i, arg ->
            val redacted = redactSecretArgv(arg)
            val truncated = if (redacted.length > 192) " (${redacted.length} chars, truncated)" else ""
            lines += "  argv[$i] = ${redacted.take(192)}$truncated"
        }

        lines += "=== FORENSIC: PTY child env (§1.68) =="
        val highlightedKeys = setOf(
            "PATH", "LD_LIBRARY_PATH", "PROOT_LOADER", "PROOT_TMP_DIR",
            "TMPDIR", "HOME", "PWD", "LANG", "TERM", "USER", "TMUX", "TMUX_PANE"
        )
        spec.env.toSortedMap().forEach { (key, value) ->
            val mark = if (key in highlightedKeys) "   <--" else ""
            lines += "  $key = ${value.orEmpty()}$mark"
        }
        lines += "  unset in launch env: TMUX=${spec.env["TMUX"] ?: "<unset>"} TMUX_PANE=${spec.env["TMUX_PANE"] ?: "<unset>"} TMPDIR=${spec.env["TMPDIR"] ?: "<unset>"}"
        val ambient = System.getenv()
        lines += "  ambient app-process env: TMPDIR=${ambient["TMPDIR"] ?: "<unset>"} HOME=${ambient["HOME"] ?: "<unset>"} PATH=${ambient["PATH"] ?: "<unset>"}"

        lines += "=== FORENSIC: HOST filesystem (§1.68) — java.io.File is HOST-truth only ==="
        lines += "  exec chain: tmux-wrapped=${spec.executable == launcher.tmuxBinaryPath}"
        lines += fingerprintPath("executable(argv[0], host)", File(spec.executable))
        // Guest working directory (-w, HOME) is a GUEST path — never validated
        // with host java.io.File. The old line "workingDirectory(-w, guest cwd):
        // path=/root exists=false" probed a guest path with a host File and always
        // lied; the GUEST section below probes /root inside the rootfs via proot.
        lines += fingerprintPath("pty host workingDirectory (host, §1.75)", File(launcher.hostPtyWorkingDirectory))
        lines += "  host cwd is the GUEST -w /root only via argv: -w=${spec.args.getOrNull(spec.args.indexOf("-w") + 1)} HOME=${spec.env["HOME"] ?: "<unset>"} (guest, never chdir'd on host)"
        lines += fingerprintPath("rootfsPath (host staging dir)", File(rootfsPath))
        spec.env["PROOT_TMP_DIR"]?.let { lines += fingerprintPath("PROOT_TMP_DIR (host)", File(it)) }
        spec.env["PROOT_LOADER"]?.let { lines += fingerprintPath("PROOT_LOADER (host)", File(it)) }
        spec.env["LD_LIBRARY_PATH"]?.let { lines += fingerprintPath("LD_LIBRARY_PATH (host)", File(it)) }

        // The tmux binary path from PRootLauncher (nativeLibraryDir, not binDir).
        lines += fingerprintPath("tmuxBinary(nativeLibraryDir=${launcher.tmuxBinaryPath}, host)", File(launcher.tmuxBinaryPath))
        lines += if (launcher.isTmuxAvailable) "  tmux availability (host File.exists) = true" else "  tmux availability (host File.exists) = FALSE"
        lines += "  tmux managed-binary validation: ${bootstrapManager.validateBinary("tmux") ?: "OK"}"
        lines += "  tmux socket path: ${launcher.tmuxSocketPath(workspaceId)}"
        lines += fingerprintPath("tmux socket parent (host)", File(launcher.tmuxSocketPath(workspaceId)).parentFile ?: File("/"))
        lines += "  launch env TERMINFO=${spec.env["TERMINFO"] ?: "<unset>"} TERMINFO_DIRS=${spec.env["TERMINFO_DIRS"] ?: "<unset>"}"
        spec.env["TERMINFO"]?.takeIf { it.isNotEmpty() }?.let {
            lines += fingerprintPath("host terminfo vendored TERMINFO (§1.75, host)", File(it))
        }
        lines += fingerprintPath("host terminfo /usr/share/terminfo", File("/usr/share/terminfo"))
        lines += fingerprintPath("host terminfo /etc/terminfo", File("/etc/terminfo"))
        lines += fingerprintPath("host terminfo /lib/terminfo", File("/lib/terminfo"))
        hostTerminfoPaths(ambient).forEach { lines += fingerprintPath("host terminfo (from TERMINFO/TERMINFO_DIRS) $it", File(it)) }
        lines += fingerprintPath("host /tmp (tmux socket/lock dir)", File("/tmp"))

        lines += "=== FORENSIC: GUEST filesystem (§1.68) — probed inside the rootfs via proot, no host File.exists ==="
        lines += probeGuestFilesystem(rootfsPath, spec, launchPolicy)

        val report = lines.joinToString("\n")
        Logger.i(TAG, report)
        // Mirror a bounded preview into the copyable runtime trace.
        runtimeTrace.record(workspaceId, "exec forensics (${report.length} chars):\n${report.take(2400)}")
    }

    /** candidate host terminfo dirs from the ambient TERMINFO/TERMINFO_DIRS env (search order per terminfo(5)). */
    private fun hostTerminfoPaths(ambient: Map<String, String>): List<String> = buildList {
        ambient["TERMINFO"]?.takeIf { it.isNotEmpty() }?.let(::add)
        ambient["TERMINFO_DIRS"]?.takeIf { it.isNotEmpty() }?.split(":")?.forEach { if (it.isNotEmpty()) add(it) }
    }

    /**
     * probe guest paths INSIDE the rootfs by actually running them
     * through proot itself — never with host `java.io.File.exists`.
     *
     * Launches the same proot binary/argv builder as the real session
     * ([PRootLauncher.buildLaunchSpec], so binds, -0, loader and env are
     * identical to the failing launch) with the command replaced by a
     * `/bin/sh -c` probe that runs `test -e` on each guest path of interest.
     * The whole guest rootfs contents are reachable at `/` inside proot, so
     * a path resolves relative to the GUEST root — if the entry is missing we
     * see "MISSING", if it exists we see dir/file. If the rootfs is so broken
     * that even `/bin/sh` can't start, proot's own exec error becomes the
     * evidence. Bounded by [PROBE_TIMEOUT_SECONDS] and dispatched to IO so a
     * wedged proot can't stall a caller on the UI dispatcher.
     */
    private suspend fun probeGuestFilesystem(
        rootfsPath: String,
        spec: LaunchSpec,
        launchPolicy: WorkspaceLaunchPolicy
    ): String {
        val probeScript = """
            for p in /root /bin/bash /usr/bin/bash /bin/sh /etc/passwd /tmp /usr/share/terminfo /usr/share/terminfo/x/xterm-256color /etc/terminfo /lib/terminfo; do
              if [ -e "${'$'}p" ]; then
                if [ -d "${'$'}p" ]; then echo "guest OK dir   ${'$'}p"
                else                        echo "guest OK file  ${'$'}p"; fi
              else                          echo "guest MISSING ${'$'}p"; fi
            done
            echo "guest env: TERM=${'$'}TERM HOME=${'$'}HOME PWD=${'$'}(pwd)"
        """.trimIndent()
        val probeWorkspaceId = workspaceIdForRootfs(rootfsPath) ?: workspaceIdForSpec(spec)
        if (probeWorkspaceId == null) {
            // A diagnostic fork without a workspace owner could never be
            // addressed by shutdown; skip it rather than launch untracked.
            return "  guest probe skipped: workspace identity unavailable for rootfs"
        }
        // the probe is its own tracked PRoot component with fresh probe
        // scratch. It never reuses or releases the parent terminal's scope.
        val probeRequest = createProcessSlotRequest(probeWorkspaceId, "probe")
        val probeSpec = try {
            launcher.buildLaunchSpec(
                rootfsPath = rootfsPath,
                command = listOf("/bin/sh", "-c", probeScript),
                workingDirectory = "/",
                prootTmpDir = probeRequest.tmpDir.absolutePath,
                // the probe uses the SAME resolved policy as the
                // launch it diagnoses. A disabled Shared Storage toggle (or a
                // rejected custom bind) must not reappear in the probe, or the
                // probe would expose host paths the real guest never sees.
                launchPolicy = launchPolicy
            )
        } catch (e: Exception) {
            releaseUntransferredProcessRequest(probeRequest)
            return "  guest probe build failed: ${e::class.simpleName}: ${e.message}"
        }
        val seccompSafe = if (BootstrapManager.needsNoSeccomp) {
            probeSpec.copy(env = probeSpec.env + BootstrapManager.NO_SECCOMP_ENV)
        } else {
            probeSpec
        }
        val result = try {
            withContext(Dispatchers.IO) {
                runProcess(
                    probeRequest,
                    specWithAttemptTmp(seccompSafe, probeRequest),
                    timeoutSeconds = PROBE_TIMEOUT_SECONDS
                )
            }
        } catch (t: Throwable) {
            releaseUntransferredProcessRequest(probeRequest)
            throw t
        }
        val probeOut = result.output.trim().lines()
            .filter { it.isNotBlank() }
            .joinToString("\n") { "  $it" }
        // Strip the shell-copyable echo line so the guest answers stand alone.
        val cleanOut = probeOut.lines()
            .filterNot { it.startsWith("  shell-copyable: ") }
            .joinToString("\n")
        return "  guest probe rc=${result.exitCode} (timeout/exec-fail=-1) — run inside rootfs via proot ${launcher.binaryPath}:\n$cleanOut"
    }

    override fun isTerminalAlive(workspaceId: String, terminalId: String): Boolean =
        sessions[TerminalKey(workspaceId, terminalId)]?.isAlive == true

    override suspend fun closeTerminal(workspaceId: String, terminalId: String) {
        val key = TerminalKey(workspaceId, terminalId)
        workspaceRuntimeLock(workspaceId).withLock {
            // Do not remove the session record before retirement is confirmed:
            // an unconfirmed teardown must leave `sessions`, the component
            // slot, activity and scratch intact for a retry.
            val slot = componentSlots[workspaceId]?.get("pty:$terminalId")
            val session = sessions[key] ?: slot?.ptySession
            if (session != null) {
                // SS-001: PRoot is a tracer and its tracees are ordinary host
                // processes. SIGHUP/SIGTERM to the pty child are ignored by PRoot,
                // and killing only that child (destroy()'s escalation) reparents
                // the guest bash and every job it started to init. Snapshot and
                // terminate the component tree BEFORE destroy() can kill the
                // child — once it is gone the PPID chain no longer exists.
                retireSessionTree(session)
                sessions.remove(key, session)
            }
            if (hasPtySlot(workspaceId, terminalId)) {
                throw ShutdownIncompleteException(
                    "terminal $terminalId in workspace $workspaceId still has an unresolved PTY component"
                )
            }
            val noRemaining = sessions.keys.none { it.workspaceId == workspaceId }
            // SS-001: do not delete the terminal's scratch tree while its proot
            // may still be exiting; retireSessionTree() waited (bounded) for the
            // exit signal, so release only afterwards.
            withContext(NonCancellable + Dispatchers.IO) {
                // 2026-11-13: no shell remains that could issue a `sudo`, so stop
                // the mailbox and remove its marker. The manager may immediately
                // open a replacement terminal; that open starts it again.
                if (noRemaining) stopRootExecBridge(workspaceId)
                // RN-003: no live terminal remains in this workspace session,
                // so the next open must run the full self-healing pass again.
                if (noRemaining) {
                    repairConverged.remove(workspaceId)
                    // the interactive session is over and may have
                    // mutated guest state; the next exec re-converges.
                    guestConvergence.invalidate(workspaceId)
                }
                // this terminal owned its own PROOT_TMP_DIR scope
                // release it now that this terminal's process is gone. Other
                // terminals in the same workspace keep their scopes.
                if (!hasPtySlot(workspaceId, terminalId)) {
                    bootstrapManager.releaseProotTmpDir(prootTmpScope(workspaceId, terminalId))
                }
            }
        }
    }

    /**
     * Retire a pty this runtime is about to drop from its bookkeeping — a
     * replaced terminal (replace-on-open) or a session whose open is being
     * rolled back. Never a bare `destroy()`: PRoot's tracees are ordinary host
     * processes that reparent and keep running after the tracer dies, and once
     * the session is out of [sessions] nothing else can find them.
     *
     * Bounded (terminator grace + hard limit, then the bounded pty-exit wait)
     * and cancellation-insulated, like [closeTerminal]. Confirmed-only: any
     * missing/incomplete identity, non-confirmed termination report, destroy
     * failure or exit-wait timeout throws [ShutdownIncompleteException] and
     * leaves the session's slot/activity/scratch intact.
     */
    private suspend fun retireSessionTree(session: PtySession) {
        val retire: suspend () -> Unit = {
            withContext(NonCancellable + Dispatchers.IO) {
                terminatePtyTree(session)
                try {
                    session.destroy()
                } catch (e: ShutdownIncompleteException) {
                    throw e
                } catch (e: Throwable) {
                    throw ShutdownIncompleteException("destroying pty ${session.id} failed", e)
                }
                val exitCode = try {
                    withTimeoutOrNull(TERMINAL_EXIT_GRACE_MS) { session.awaitExit() }
                } catch (e: ShutdownIncompleteException) {
                    throw e
                } catch (e: Throwable) {
                    throw ShutdownIncompleteException("awaiting pty ${session.id} exit failed", e)
                }
                if (exitCode == null) {
                    throw ShutdownIncompleteException(
                        "pty ${session.id} did not confirm exit within ${TERMINAL_EXIT_GRACE_MS}ms"
                    )
                }
                Logger.i(TAG, "close: pty ${session.id} confirmed exited code=$exitCode")
            }
        }
        val slot = findSlotForSession(session)
        if (slot != null) {
            slot.stopping.set(true)
            runSlotCleanup(slot) { retire() }
        } else {
            retire()
        }
    }

    /**
     * SS-001: kills one terminal's whole PRoot component tree.
     *
     * The pty child is a session leader and PRoot's tracees (guest bash and
     * its jobs) are ordinary host processes below it. [ProcessTreeTerminator]
     * snapshots descendants and the leader's process group before signalling,
     * so nothing can reparent away between the snapshot and the kill. The
     * grace is short on purpose: PRoot and an interactive bash both ignore
     * SIGTERM, so the bounded escalation is what actually reaps them.
     *
     * Missing/incomplete identity or an unconfirmed report throws
     * [ShutdownIncompleteException] — the tree is never declared gone without
     * complete scans and an empty survivor/unresolved set.
     */
    private fun terminatePtyTree(session: PtySession) {
        val identity = session.processIdentity
        if (identity == null || !identity.isComplete) {
            throw ShutdownIncompleteException(
                "close: no complete host identity for ${session.id}; cannot confirm PTY tree teardown"
            )
        }
        val report = terminator().terminate(
            roots = listOf(identity),
            graceMs = PTY_CLOSE_GRACE_MS,
            hardLimitMs = PTY_CLOSE_HARD_LIMIT_MS
        )
        Logger.i(
            TAG,
            "close: pty tree pid=${identity.pid} targets=${report.targets} " +
                "term=${report.signalled} kill=${report.escalated} survivors=${report.survivors} " +
                "unresolved=${report.unresolved} scansComplete=${report.scansComplete}"
        )
        if (!report.confirmed) {
            throw ShutdownIncompleteException(
                "close: PTY ${session.id} tree teardown unconfirmed " +
                    "(survivors=${report.survivors}, unresolved=${report.unresolved}, " +
                    "scansComplete=${report.scansComplete})"
            )
        }
    }

    override suspend fun closeWorkspaceSessions(workspaceId: String) {
        // Shutdown gate: set the gate and snapshot this workspace's component
        // slots atomically under the launch lock. A launch either published its
        // slot before this snapshot or re-checks the gate under the same lock
        // and refuses to fork — a fork can never happen after the snapshot.
        val gateSlots: List<ComponentSlot>
        workspaceLaunchLock(workspaceId).withLockBlocking {
            stoppingWorkspaces += workspaceId
            gateSlots = componentSlots[workspaceId]?.values?.toList().orEmpty()
            gateSlots.forEach { it.stopping.set(true) }
        }
        // ONE cancellation-insulated region for the WHOLE teardown, including
        // failure reporting and latch/gate clearing. Every step inside has its
        // own bound; NonCancellable keeps a caller's stop budget from skipping
        // later phases mid-teardown, and throwing inside the region means an
        // outer timeout/cancellation cannot swallow the failure or skip cleanup.
        withContext(NonCancellable + Dispatchers.IO) {
            val failures = mutableListOf<Throwable>()
            workspaceRuntimeLock(workspaceId).withLock {
                val sessionEntries = sessions.entries
                    .filter { it.key.workspaceId == workspaceId }
                    .map { it.key to it.value }
                val closed = sessionEntries.map { it.second }
                val handledSlots = java.util.Collections.newSetFromMap(
                    java.util.IdentityHashMap<ComponentSlot, Boolean>()
                )
                val confirmedKeys = mutableListOf<TerminalKey>()
                // snapshot and terminate each PRoot
                // component tree BEFORE destroy() can kill the pty child.
                // Confirmed-only: a failed/unconfirmed retirement keeps the
                // session record, slot, activity and scratch intact.
                closed.forEach { session ->
                    val key = sessionEntries.firstOrNull { it.second === session }?.first
                    findSlotForSession(session)?.let { handledSlots += it }
                    try {
                        retireSessionTree(session)
                        if (key != null) {
                            sessions.remove(key, session)
                            confirmedKeys += key
                        }
                    } catch (t: Throwable) {
                        failures += t
                    }
                }
                // Remaining live slots from the gate-time snapshot: one-shot
                // exec/probe slots and any PTY slot whose session was not in
                // the sessions map (e.g. a fork whose registration failed).
                gateSlots.forEach { slot ->
                    if (slot in handledSlots) return@forEach
                    if (componentSlots[workspaceId]?.get(slot.component) !== slot) return@forEach
                    when (slot.kind) {
                        ComponentKind.PTY -> {
                            val pty = slot.ptySession
                            if (pty == null) {
                                failures += ShutdownIncompleteException(
                                    "PTY component ${slot.component} in workspace $workspaceId has no confirmed session/identity"
                                )
                            } else {
                                try {
                                    retireSessionTree(pty)
                                    val key = slot.terminalId?.let { TerminalKey(workspaceId, it) }
                                    if (key != null) sessions.remove(key, pty)
                                } catch (t: Throwable) {
                                    failures += t
                                }
                            }
                        }
                        ComponentKind.EXEC -> {
                            try {
                                runSlotCleanup(slot) {
                                    withContext(Dispatchers.IO) { terminateProcessSlot(slot) }
                                }
                            } catch (t: Throwable) {
                                failures += t
                            }
                        }
                        ComponentKind.DAEMON -> {
                            // Owned by stopAllDaemons below so daemon map
                            // entries and slots share one confirmed cleanup.
                        }
                    }
                }
                // Release scratch only for sessions whose retirement was
                // confirmed and whose PTY slot is gone.
                confirmedKeys.forEach { key ->
                    if (!hasPtySlot(key.workspaceId, key.terminalId)) {
                        try {
                            bootstrapManager.releaseProotTmpDir(prootTmpScope(key.workspaceId, key.terminalId))
                        } catch (t: Throwable) {
                            Logger.w(TAG, "close: releasing the scratch scope for ${key.terminalId} failed: ${t.message}")
                        }
                    }
                }
                // the workspace owns its guest daemons (Xvnc). Stop them
                // when the workspace stops so a stopped workspace doesn't leave
                // a daemon host bound to the VNC port. Idempotent — no-op when
                // none are running.
                try {
                    stopAllDaemonsLocked(workspaceId)
                } catch (t: Throwable) {
                    failures += t
                }
                // Any daemon slot from the gate-time snapshot that still
                // remains after the daemon stop is an unregistered in-flight
                // start (or a failed cleanup already counted above). It cannot
                // be confirmed gone, so teardown must fail closed and retain
                // the gate/records rather than report a clean stop.
                gateSlots.forEach { slot ->
                    if (slot.kind != ComponentKind.DAEMON) return@forEach
                    if (componentSlots[workspaceId]?.get(slot.component) !== slot) return@forEach
                    val managed = slot.managedDaemon
                    val countedByStop = managed != null &&
                        daemons[workspaceId to managed.name] === managed
                    if (!countedByStop) {
                        failures += ShutdownIncompleteException(
                            "daemon component ${slot.component} in workspace $workspaceId was not confirmed stopped"
                        )
                    }
                }
            }
            if (failures.isNotEmpty()) {
                // Something could not be confirmed gone: retain the gate,
                // records, latches, scratch, tmux server and GPU host for a retry.
                throw combineShutdownFailures(workspaceId, failures)
            }
            // Full success: now stop the remaining workspace-scoped helpers and
            // clear the session latches / gate.
            try {
                stopRootExecBridge(workspaceId)
            } catch (t: Throwable) {
                failures += t
            }
            try {
                killTmuxServer(workspaceId)
            } catch (t: Throwable) {
                failures += t
            }
            try {
                gpuSupervisor.stopFor(workspaceId)
            } catch (t: Throwable) {
                failures += t
            }
            if (failures.isNotEmpty()) {
                throw combineShutdownFailures(workspaceId, failures)
            }
            stoppingWorkspaces -= workspaceId
            // the workspace session is over — reset the first-open
            // forensics latch so the NEXT session's first terminal re-captures
            // the cold-start dump.
            execForensicsDone.remove(workspaceId)
            // RN-003: the workspace session is over — the next open re-runs the
            // full repair pass.
            repairConverged.remove(workspaceId)
            // a full workspace stop also drops the one-shot exec
            // convergence stamp.
            guestConvergence.invalidate(workspaceId)
        }
    }

    private fun combineShutdownFailures(
        workspaceId: String,
        failures: List<Throwable>
    ): ShutdownIncompleteException {
        if (failures.size == 1 && failures[0] is ShutdownIncompleteException) {
            return failures[0] as ShutdownIncompleteException
        }
        val summary = failures.joinToString("; ") {
            it.message ?: it::class.simpleName ?: "unknown failure"
        }
        return ShutdownIncompleteException(
            "workspace $workspaceId teardown could not be confirmed complete: $summary",
            failures.firstOrNull()
        )
    }

    /**
     * see [ContainerRuntime.startupRecoverySweep]. A fresh process
     * holds no live sessions/execs/daemons, so it cannot prove that a stale
     * `proot_tmp` scope, `.tmux.sock`, or `.shutdown-pending` marker is safe
     * to remove: the previous process (or its process tree) may still be alive
     * or its scratch may still be in use. This sweep is therefore strictly
     * **non-destructive**: it inventories and preserves everything, counting
     * retained scopes/sockets and unresolved markers so the lifecycle layer can
     * keep marked workspaces isolated while unrelated workspaces remain
     * startable. It never deletes, signals, or consumes anything - not even a
     * stale tmux socket or GPU host. Best-effort: inspection errors are counted
     * in [RecoverySweepReport.failures] and never abort the sweep.
     */
    override suspend fun startupRecoverySweep(): RecoverySweepReport {
        var failures = 0
        var retainedScopes = 0
        var retainedSockets = 0
        var unresolvedMarkers = 0
        withContext(Dispatchers.IO) {
            // 1. Inventory every PROOT_TMP_DIR scope. We cannot confirm that
            //    nothing references it, so it stays on disk.
            try {
                bootstrapManager.prootTmpDir.listFiles()?.forEach { child ->
                    retainedScopes++
                    Logger.w(TAG, "startup sweep: retained unverified PROOT_TMP_DIR scope ${child.name}")
                }
            } catch (e: Exception) {
                failures++
                Logger.w(TAG, "startup sweep: failed to inventory PROOT_TMP_DIR: ${e.message}")
            }
            // 2. Inventory tmux sockets and shutdown markers. Both are durable
            //    signals of a previous run whose teardown was never confirmed;
            //    preserve them for the owning workspace's own recovery/stop.
            val workspaceIds = try {
                fileManager.listWorkspaceIds()
            } catch (e: Exception) {
                failures++
                Logger.w(TAG, "startup sweep: failed to list workspaces: ${e.message}")
                emptyList()
            }
            workspaceIds.forEach { workspaceId ->
                try {
                    val base = fileManager.getWorkspaceBasePath(workspaceId)
                    if (TmuxPersist.socketFile(base).exists()) {
                        retainedSockets++
                        Logger.w(TAG, "startup sweep: retained unverified tmux socket for $workspaceId")
                    }
                    if (File(base, SHUTDOWN_MARKER_FILE).exists()) {
                        unresolvedMarkers++
                        Logger.w(TAG, "startup sweep: unresolved shutdown marker retained for $workspaceId")
                    }
                } catch (e: Exception) {
                    failures++
                    Logger.w(TAG, "startup sweep: failed to inspect runtime artifacts for $workspaceId: ${e.message}")
                }
            }
        }
        Logger.i(
            TAG,
            "startup recovery sweep complete: retainedScopes=$retainedScopes retainedSockets=$retainedSockets " +
                "unresolvedMarkers=$unresolvedMarkers failures=$failures"
        )
        return RecoverySweepReport(
            releasedScopes = 0,
            staleSocketsCleaned = 0,
            failures = failures,
            retainedScopes = retainedScopes,
            retainedSockets = retainedSockets,
            unresolvedMarkers = unresolvedMarkers
        )
    }

    /**
     * `tmux -S <sock> kill-server` for [workspaceId].
     * tmux is a host-side static binary, so this runs without proot and
     * needs no special environment; "no server running" is a normal outcome
     * (exit 1). Any other nonzero exit, a timeout, or an I/O failure means the
     * server termination was NOT confirmed and throws
     * [ShutdownIncompleteException] so teardown cannot proceed as if it were.
     */
    private suspend fun killTmuxServer(workspaceId: String) = withContext(Dispatchers.IO) {
        if (!launcher.isTmuxAvailable) return@withContext
        val command = listOf(launcher.tmuxBinaryPath) + launcher.tmuxKillServerArgs(workspaceId)
        try {
            val pb = ProcessBuilder(command).redirectErrorStream(true)
            // tmux is a dynamic binary (libevent/ncurses from bootstrap/lib) —
            // same full-replacement env shape the pty launch path uses.
            pb.environment().clear()
            pb.environment().putAll(bootstrapManager.processEnv())
            val process = pb.start()
            if (!process.waitFor(5, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                Logger.w("ContainerRuntime", "tmux kill-server for $workspaceId timed out")
                throw ShutdownIncompleteException(
                    "tmux kill-server for $workspaceId timed out; server termination unconfirmed"
                )
            }
            val exitCode = process.exitValue()
            if (exitCode != 0 && exitCode != 1) {
                throw ShutdownIncompleteException(
                    "tmux kill-server for $workspaceId failed with exit code $exitCode; server termination unconfirmed"
                )
            }
        } catch (e: IOException) {
            Logger.w("ContainerRuntime", "tmux kill-server failed for $workspaceId: ${e.message}")
            throw ShutdownIncompleteException(
                "tmux kill-server for $workspaceId failed: ${e.message}",
                e
            )
        }
    }

    override suspend fun exec(workspaceId: String, rootfsPath: String, command: String): CommandResult =
        execInternal(workspaceId, rootfsPath, command, onLine = null, timeoutSeconds = COMMAND_TIMEOUT_SECONDS)

    override suspend fun execWithInput(
        workspaceId: String,
        rootfsPath: String,
        command: String,
        stdin: String
    ): CommandResult =
        execInternal(
            workspaceId,
            rootfsPath,
            command,
            onLine = null,
            timeoutSeconds = COMMAND_TIMEOUT_SECONDS,
            stdin = stdin
        )

    override suspend fun execStreaming(
        workspaceId: String,
        rootfsPath: String,
        command: String,
        timeoutSeconds: Long,
        onLine: (String) -> Unit
    ): CommandResult = execInternal(workspaceId, rootfsPath, command, onLine = onLine, timeoutSeconds = timeoutSeconds)

    override suspend fun execStreamingControlled(
        workspaceId: String,
        rootfsPath: String,
        command: String,
        operationId: String,
        timeoutSeconds: Long,
        onLine: (String) -> Unit
    ): CommandResult = execInternal(
        workspaceId = workspaceId,
        rootfsPath = rootfsPath,
        command = command,
        onLine = onLine,
        timeoutSeconds = timeoutSeconds,
        operationId = operationId
    )

    /**
     * recovery-owned exec. `recoveryOwned = true` skips the package
     * queue (the recovery service already owns `package.lock`) and the
     * automatic dpkg preflight (audit must stay read-only), while keeping
     * the normal launch/timeout/output path.
     */
    override suspend fun execRecoveryCommand(
        workspaceId: String,
        rootfsPath: String,
        command: String,
        timeoutSeconds: Long
    ): CommandResult = execInternal(
        workspaceId = workspaceId,
        rootfsPath = rootfsPath,
        command = command,
        onLine = null,
        timeoutSeconds = timeoutSeconds,
        recoveryOwned = true
    )

    /**
     * shared implementation of [exec] and [execStreaming]. When
     * [onLine] is non-null, each output line is streamed to it live; the
     * captured [CommandResult] is identical either way. Streaming uses
     * [timeoutSeconds] (defaults to [OPERATION_TIMEOUT_SECONDS] for
     * long-running package operations) instead of the query-oriented 120s.
     */
    private suspend fun execInternal(
        workspaceId: String,
        rootfsPath: String,
        command: String,
        onLine: ((String) -> Unit)?,
        timeoutSeconds: Long = OPERATION_TIMEOUT_SECONDS,
        stdin: String? = null,
        operationId: String? = null,
        /**
         * the caller is the explicit recovery coordinator and
         * already holds the canonical package lock. Skip the package queue
         * and the automatic dpkg preflight; keep the rest of the exec path.
         */
        recoveryOwned: Boolean = false
    ): CommandResult =
        withContext(Dispatchers.IO) {
            // Shutdown gate: once a workspace's teardown has begun, a one-shot
            // command must not fork a new PRoot host in it. The teardown's
            // workspace sweep would otherwise race this launch and either miss
            // it (orphan) or SIGKILL it mid-transaction with no owner left to
            // report the failure.
            if (workspaceId in stoppingWorkspaces) {
                Logger.w(TAG, "exec refused for $workspaceId: the workspace is stopping")
                return@withContext CommandResult(
                    exitCode = -1,
                    output = "",
                    error = "The workspace is stopping; the command was not started."
                )
            }
            rememberRootfsWorkspace(workspaceId, rootfsPath)
            ensureBootstrap()
            val packageOperation = isPackageOperation(command)
            val requestedOperationId = operationId
                ?: coroutineContext[PackageOperationContext]?.operationId
            val canonicalRootfs = if (packageOperation) {
                RootfsOperationIdentity.canonicalRootfs(rootfsPath)
            } else {
                null
            }
            if (packageOperation && canonicalRootfs == null) {
                Logger.e(TAG, "package operation rejected: cannot resolve rootfs identity for $workspaceId")
                return@withContext CommandResult(
                    exitCode = -1,
                    output = "",
                    error = "Cannot resolve the workspace rootfs identity; package operation not started."
                )
            }
            // LX-2: single-owner repair section. All guest-rootfs guarantees
            // below (and their openTerminal/startDaemon counterparts) are
            // serialized per workspace, so concurrent execs can no longer
            // interleave read-modify-write repairs inside the same rootfs.
            // The section is bounded to repairs — the guest process launch
            // below happens OUTSIDE the init mutex.
            val (dpkgReport, guestIdle) = workspaceInitLock(workspaceId).withLock {
                val rootfs = File(rootfsPath)
                // the repair battery is idempotent, but it was running
                // on EVERY one-shot exec. The stamp records a fully successful
                // pass for this exact rootfs tree; a package operation always
                // invalidates it first, because the command about to run can
                // mutate dpkg/apt state the next exec must re-examine.
                if (packageOperation) guestConvergence.invalidate(workspaceId)
                val alreadyConverged = !packageOperation &&
                    guestConvergence.isConverged(workspaceId, rootfs)
                var repairsSucceeded = true

                // The cheap, lstat-gated liveness checks ALWAYS run: a stamp
                // must never suppress a required re-creation of /tmp,
                // /dev/shm or /run (a guest command or import can remove them
                // without touching dpkg state, and the check itself is one
                // no-follow stat in the healthy case).
                guestRootfsInitializer.ensureGuestTmp(rootfs, workspaceId)?.let { message ->
                    repairsSucceeded = false
                    Logger.w(TAG, "guest /tmp could not be prepared for $workspaceId — continuing exec: $message")
                }
                guestRootfsInitializer.ensureGuestDevShm(rootfs, workspaceId)?.let { message ->
                    repairsSucceeded = false
                    Logger.w(TAG, "guest /dev/shm could not be prepared for $workspaceId — continuing exec: $message")
                }
                guestRootfsInitializer.ensureGuestRun(rootfs, workspaceId)?.let { message ->
                    repairsSucceeded = false
                    Logger.w(TAG, "guest /run could not be prepared for $workspaceId — continuing exec: $message")
                }

                var report = GuestRootfsInitializer.DpkgHealthReport(
                    needsConfigure = false,
                    freedLocks = 0,
                    lowFreeSpace = false
                )
                var idle = false

                if (alreadyConverged) {
                    PerfCounters.repairSkipped()
                    runtimeTrace.record(
                        workspaceId,
                        "exec guest repair pipeline SKIP (convergence stamp valid for $rootfsPath)"
                    )
                } else {
                    // Host info layer is the SINGLE owner of the five
                    // bind-over /proc names on the normal path — the static
                    //  snapshots used to be written first and immediately
                    // overwritten by these same names. The static set remains
                    // the fail-open fallback only when the host pull cannot
                    // produce the files.
                    val overlayFailure = refreshHostProcOverlays(rootfs, workspaceId, strict = false)
                    val procDir = File(rootfs, "proc")
                    val procDirUsable = procDir.isDirectory &&
                        !runCatching { java.nio.file.Files.isSymbolicLink(procDir.toPath()) }.getOrDefault(true)
                    if (overlayFailure != null || !procDirUsable) {
                        guestRootfsInitializer.ensureProcSnapshots(rootfs, workspaceId)?.let { message ->
                            repairsSucceeded = false
                            Logger.w(
                                TAG,
                                "guest /proc snapshots could not be prepared for $workspaceId — continuing exec: $message"
                            )
                        }
                    }
                    // LX-1: same guest supplementary-group reconciliation as
                    // openTerminal — one-shot execs (package-manager processes,
                    // feature installers) inherit the same live host group set
                    // and must resolve it too. Fail-open like the exec path itself.
                    guestRootfsInitializer.ensureGuestGroups(rootfs, workspaceId)?.let { message ->
                        repairsSucceeded = false
                        Logger.w(TAG, "guest supplementary-group reconciliation failed for $workspaceId — continuing exec: $message")
                    }
                    // Issue #1 (2026-09-03): same normal-user account guarantee as
                    // openTerminal — one-shot execs (file-manager operations in
                    // the user's home, first-boot provisioning) must find the
                    // account and home even before the first terminal opened.
                    // The exec itself stays root-emulated: it IS one of the
                    // privileged operations the normal user delegates to Linexa.
                    runCatching {
                        val execMeta = workspaceRootFsMetadata.of(workspaceId)
                        val execGuestEnv = GuestEnvironmentResolver.resolve(execMeta)
                        guestRootfsInitializer.ensureGuestUser(
                            rootfs,
                            workspaceId,
                            preferredUser = execGuestEnv.user,
                            preferredHome = execGuestEnv.home
                        )
                    }.onFailure { e ->
                        repairsSucceeded = false
                        Logger.w(TAG, "guest user ensure failed for $workspaceId exec — continuing: ${e.message}")
                    }

                    //  bug-fix: same dpkg-health check as openTerminal, but
                    // for one-shot execs (Package Manager UI's apt invocations, File
                    // Manager ops, Feature toggles). When the guest's dpkg database is
                    // in a partial state from a previously-killed transaction, prepend
                    // `dpkg --configure -a &&` to the user's command so recovery
                    // happens *before* the user's command runs — otherwise apt would
                    // surface as the exact "Sub-process /usr/bin/dpkg returned an
                    // error code (1)" the user reported, even when the cause was an
                    // interrupted install on a previous launch. Lock cleanup is
                    // host-side file ops only; the auto-configure is the guest-side
                    // one-shot exec, which is what the user's command was going to be
                    // anyway, so the overhead is one extra PRoot startup only when
                    // recovery is needed.
                    //
                    // /LX-2: the idleness consult and THIS exec's activity
                    // registration are now ONE atomic section under [dpkgHealthLock]
                    // (they were two, leaving a window where a second caller could
                    // consult an empty registry and act on a stale "idle"). The
                    // registration happens BEFORE the process can spawn and is
                    // released when the process has exited — a concurrent caller can
                    // never delete dpkg locks under OUR running dpkg, nor act on a
                    // recovery decision that predates ours.
                    if (recoveryOwned) {
                        // the explicit recovery coordinator owns the
                        // decision and the package lock. Running the automatic
                        // preflight here would repair before `dpkg --audit`,
                        // and prepending `dpkg --configure -a` would make the
                        // read-only audit mutate state.
                        runtimeTrace.record(
                            workspaceId,
                            "exec automatic dpkg preflight SKIP (recovery-owned command)"
                        )
                    } else if (!automaticRepairIdentityVerified(workspaceId, rootfsPath)) {
                        // identity gate for the exec-time residual
                        // repair path. `allowLockCleanup` deletes stale native
                        // dpkg lock files, so it must only ever run against the
                        // workspace's own canonical, generation-verified tree.
                        // The guest tmp/dev/run repairs and the apt lock-wait
                        // below still run — they are idempotent host-side
                        // operations that do not touch package state.
                        runtimeTrace.record(
                            workspaceId,
                            "exec automatic dpkg preflight BLOCKED (unverified identity)"
                        )
                        report = GuestRootfsInitializer.DpkgHealthReport(
                            needsConfigure = false,
                            freedLocks = 0,
                            lowFreeSpace = false,
                            locksBusy = false
                        )
                    } else {
                        runCatching {
                            dpkgHealthLock.withLockBlocking {
                                val idleNow = !hasLiveGuestActivity(workspaceId)
                                idle = idleNow
                                report = guestRootfsInitializer.ensureDpkgHealthy(
                                    rootfs,
                                    workspaceId,
                                    allowLockCleanup = idleNow
                                )
                            }
                        }.onFailure { e ->
                            repairsSucceeded = false
                            Logger.w(TAG, "dpkg health check failed for $workspaceId exec — continuing: ${e.message}")
                        }
                    }
                    // LX-4 (2026-09-01): same queueing behavior for one-shot execs
                    // as for sessions — Package-Manager-UI apt commands wait for
                    // an apt running in a terminal instead of failing on the
                    // native lock. Idempotent host-side file op; see
                    // GuestRootfsInitializer.ensureAptLockWait.
                    guestRootfsInitializer.ensureAptLockWait(rootfs, workspaceId)?.let { message ->
                        repairsSucceeded = false
                        Logger.w(TAG, "apt lock wait failed for $workspaceId exec — continuing: $message")
                    }

                    // Only a fully successful pass marks the stamp. A package
                    // operation leaves NO stamp: the next exec must re-run the
                    // dpkg/apt checks, because the current command may have
                    // been interrupted or may have left a partial transaction.
                    // A detected partial dpkg state does not mark either: the
                    // command about to run is then prefixed with
                    // `dpkg --configure -a` (or deferred under live activity),
                    // so it is itself a package mutation and must be re-examined
                    // by the next exec.
                    if (repairsSucceeded && !packageOperation && !report.needsConfigure) {
                        guestConvergence.markConverged(workspaceId, rootfs)
                        runtimeTrace.record(
                            workspaceId,
                            "exec guest repair pipeline CONVERGED for $rootfsPath"
                        )
                    }
                }

                report to idle
            }
            // LX-2: `dpkg --configure -a` recovery is prepended only when the
            // workspace was guest-idle at consult time. While live activity
            // exists, the "partial state" evidence may be the LIVE transaction's
            // own artifacts — prepending recovery then would make Linexa fight
            // the very process that owns the lock (the reported "Waiting for
            // cache lock … held by process NNNN (apt)"). Deferred recovery is
            // safe: dpkg's own fcntl locking governs every intervening user
            // operation, and the next idle launch repairs genuinely-dead state.
            val effectiveCommand = when {
                dpkgReport.needsConfigure && guestIdle && !dpkgReport.locksBusy -> {
                    Logger.i(TAG, "CHAIN: prepending dpkg --configure -a to one-shot exec for $workspaceId")
                    // do NOT pipe the recovery through
                    // `tail` — a pipeline reports tail's status, so a failed
                    // dpkg recovery was invisible. The rc is captured and
                    // echoed with a stable marker; the user's command still
                    // runs (the previous `;` semantics), and the caller sees
                    // the failure in the exec output.
                    "dpkg --configure -a; __linexa_dpkg_rc=\$?; " +
                        "if [ \$__linexa_dpkg_rc -ne 0 ]; then " +
                        "echo \"linexa: dpkg --configure -a failed (exit \$__linexa_dpkg_rc)\" >&2; fi; " +
                        command
                }
                dpkgReport.needsConfigure -> {
                    val reason = if (dpkgReport.locksBusy) {
                        "a live dpkg lock holder was detected (RFS-001)"
                    } else {
                        "live guest activity may own the dpkg database (LX-2)"
                    }
                    val notice = "dpkg --configure -a recovery DEFERRED for $workspaceId exec: $reason — " +
                        "running the user's command under native dpkg locking"
                    Logger.i(TAG, notice)
                    runtimeTrace.record(
                        workspaceId,
                        "dpkg --configure -a exec DEFERRED " +
                            (if (dpkgReport.locksBusy) "(live dpkg lock holder)" else "(live guest activity)")
                    )
                    command
                }
                else -> command
            }
            // every one-shot attempt gets its own fresh throwaway scope
            // (UUID), so a long-running prompt in one workspace can't share
            // scratch with a concurrent command (Issue 2 — shared mutable tmp),
            // and a seccomp retry never reuses the previous attempt's scope.
            // The base spec carries a non-launched placeholder here;
            // [runGuestCommand] replaces PROOT_TMP_DIR with the attempt's tmp.
            val config = loadWorkspaceConfig(workspaceId)
            val launchPolicy = launchPolicyFactory.resolve(
                workspaceId,
                config?.launch?.bindMounts.orEmpty()
            )
            reportLaunchPolicy(workspaceId, launchPolicy)
            var spec = applyHostInfoEnv(
                workspaceId,
                applyConfigEnv(
                    workspaceId,
                    launcher.buildLaunchSpec(
                        rootfsPath,
                        command = listOf("/bin/sh", "-c", effectiveCommand),
                        prootTmpDir = File(bootstrapManager.prootTmpDir, "exec-pending").absolutePath,
                        launchPolicy = launchPolicy
                    ),
                    config
                ),
                config
            ).let { base ->
                    // 2026-09 GPU work: one-shot execs merge the GPU env ONLY
                    // when the workspace's server is already running — a
                    // package-manager exec must never silently spin up a GPU
                    // process. Sessions and daemons own that decision.
                    // and only when the resolved launch policy allows
                    // GPU at all; a profile/toggle that turned it off must not
                    // receive a stale server's env.
                    val gpuEnv = if (launchPolicy.gpu) {
                        gpuSupervisor.envIfRunning(workspaceId)
                    } else {
                        emptyMap()
                    }
                    if (gpuEnv.isEmpty()) base else base.copy(env = base.env + gpuEnv)
                }
            //  (2026-08-25 audit): the one-shot exec bridge has NO TTY
            // and its stdin is a pipe nobody will ever write to — any
            // debconf prompt above default priority would therefore stall
            // until the operation timeout instead of being answerable.
            // Layering DEBIAN_FRONTEND=noninteractive here makes apt/dpkg
            // take documented defaults instead of blocking: exactly the
            // semantics a headless bridge can honor.
            //
            // Scope is deliberate: THIS LAYER ONLY (every one-shot exec —
            // Package Manager UI operations, the dpkg --configure -a
            // preflight, and feature provisioners' apt-get installs, which
            // are the audit's stall cases). It is layered AFTER
            // applyConfigEnv and therefore WINS over a config.yaml
            // `linexa.env` DEBIAN_FRONTEND entry on purpose: a prompt on
            // this bridge can never be answered, so any config value that
            // would reintroduce one (readline/dialog) is the stall by
            // another route. Interactive terminal sessions are untouched —
            // this is never added to PRootLauncher.buildLaunchSpec or
            // BootstrapManager, whose base env feeds them.
            spec = spec.copy(env = spec.env + NONINTERACTIVE_EXEC_ENV)
            if (BootstrapManager.needsNoSeccomp) {
                spec = spec.copy(env = spec.env + BootstrapManager.NO_SECCOMP_ENV)
            }
            // LX-2 / issue #2: Linexa-initiated package operations of one
            // workspace are single-owner — a second one waits here instead
            // of starting and fighting the first for the dpkg locks.
            // scopes that ownership to the canonical rootfs and adds a
            // cross-process lock, an operation handle the UI can cancel,
            // and a durable journal record. Every other (non-package) exec
            // path, and every user-typed terminal command, is untouched:
            // native apt/dpkg locking remains the only authority for manual
            // use.
            val commandResult: CommandResult = if (!recoveryOwned && isPackageOperation(effectiveCommand)) {
                // The dpkg-recovery prepend can turn an originally
                // non-package command into a package operation, so the
                // canonical identity is resolved here as well — never
                // force-unwrapped from the earlier check.
                val scopeKey = canonicalRootfs
                    ?: RootfsOperationIdentity.canonicalRootfs(rootfsPath)
                val lockFile = scopeKey?.let(RootfsOperationIdentity::packageLockFile)
                if (scopeKey == null || lockFile == null) {
                    CommandResult(
                        exitCode = -1,
                        output = "",
                        error = "Cannot resolve a package-operation lock path for this rootfs."
                    )
                } else {
                    // Reconcile abandoned records before starting a new
                    // operation. This only reads/transitions journal
                    // entries; it never runs a guest command.
                    packageOperationJournal.reconcile(
                        fileManager.getWorkspaceBasePath(workspaceId),
                        workspaceId
                    )
                    val opId = requestedOperationId ?: "exec-${UUID.randomUUID()}"
                    when (val controlled = packageOpCoordinator.runExclusiveControlled(
                        workspaceId = workspaceId,
                        scopeKey = scopeKey,
                        operationId = opId,
                        command = effectiveCommand,
                        lockFile = lockFile
                    ) { control ->
                        val journal = packageOperationJournal.begin(
                            workspaceBase = fileManager.getWorkspaceBasePath(workspaceId),
                            workspaceId = workspaceId,
                            rootfsKey = scopeKey,
                            uiOperationId = control.operationId,
                            command = effectiveCommand
                        )
                        try {
                            val processResult = runGuestCommand(
                                workspaceId,
                                spec,
                                timeoutSeconds,
                                onLine,
                                stdin,
                                control
                            )
                            val outcome = when (processResult.outcome) {
                                CommandOutcome.CANCELLED -> PackageOperationOutcome.CANCELLED
                                CommandOutcome.TIMED_OUT -> PackageOperationOutcome.TIMED_OUT
                                CommandOutcome.COMPLETED ->
                                    if (processResult.exitCode == 0) {
                                        PackageOperationOutcome.COMPLETED
                                    } else {
                                        PackageOperationOutcome.FAILED
                                    }
                            }
                            control.finish(outcome)
                            journal?.finish(outcome, processResult.exitCode)
                            processResult
                        } catch (t: Throwable) {
                            control.finish(PackageOperationOutcome.FAILED)
                            journal?.finish(PackageOperationOutcome.FAILED, -1, t.message)
                            throw t
                        } finally {
                            journal?.close()
                        }
                    }) {
                        is com.fem.linexa.domain.packagemanager.PackageOperationCoordinator.ControlledResult.Completed -> {
                            val processResult = controlled.value
                            if (processResult.exitCode == -1) {
                                val message = when (processResult.outcome) {
                                    CommandOutcome.CANCELLED -> "Package operation cancelled."
                                    CommandOutcome.TIMED_OUT -> "Command timed out after $timeoutSeconds seconds"
                                    CommandOutcome.COMPLETED -> "Package operation did not start."
                                }
                                CommandResult(
                                    exitCode = -1,
                                    output = processResult.output,
                                    error = message,
                                    outcome = processResult.outcome
                                )
                            } else {
                                CommandResult(
                                    exitCode = processResult.exitCode,
                                    output = processResult.output,
                                    error = if (processResult.exitCode != 0) processResult.output else "",
                                    outcome = processResult.outcome
                                )
                            }
                        }
                        is com.fem.linexa.domain.packagemanager.PackageOperationCoordinator.ControlledResult.Cancelled -> {
                            CommandResult(
                                exitCode = -1,
                                output = "",
                                error = "Package operation cancelled.",
                                outcome = CommandOutcome.CANCELLED
                            )
                        }
                        is com.fem.linexa.domain.packagemanager.PackageOperationCoordinator.ControlledResult.LockFailed -> {
                            CommandResult(
                                exitCode = -1,
                                output = "",
                                error = controlled.reason
                            )
                        }
                        is com.fem.linexa.domain.packagemanager.PackageOperationCoordinator.ControlledResult.Rejected -> {
                            CommandResult(
                                exitCode = -1,
                                output = "",
                                error = controlled.reason
                            )
                        }
                        is com.fem.linexa.domain.packagemanager.PackageOperationCoordinator.ControlledResult.Failed -> {
                            throw controlled.error
                        }
                    }
                }
            } else {
                val result = runGuestCommand(workspaceId, spec, timeoutSeconds, onLine, stdin, null)
                if (result.exitCode == -1) {
                    // a cancelled/timed-out run is not a crash. A
                    // shutdown-gate refusal (2026-12-07) arrives here as
                    // CANCELLED too, so it must not be mislabeled a timeout.
                    val message = when (result.outcome) {
                        CommandOutcome.CANCELLED ->
                            if (workspaceId in stoppingWorkspaces) {
                                "The workspace is stopping; the command was not started."
                            } else {
                                "Command cancelled."
                            }
                        CommandOutcome.TIMED_OUT -> "Command timed out after $timeoutSeconds seconds"
                        CommandOutcome.COMPLETED -> "Command did not start."
                    }
                    CommandResult(
                        exitCode = -1,
                        output = result.output,
                        error = message,
                        outcome = result.outcome
                    )
                } else {
                    CommandResult(
                        exitCode = result.exitCode,
                        output = result.output,
                        error = if (result.exitCode != 0) result.output else "",
                        outcome = result.outcome
                    )
                }
            }
            commandResult
        }

    /**
     * LX-2: one bounded guest process run plus the seccomp fallback
     * retry, extracted verbatim from [execInternal] so the package-operation
     * mutex can wrap it without dragging the spec-construction noise along.
     * On the seccomp signature the memo flag is flipped and one fresh attempt
     * (new slot, scratch scope and activity reservation) is retried with
     * `PROOT_NO_SECCOMP=1`.
     */
    private fun runGuestCommand(
        workspaceId: String,
        spec: LaunchSpec,
        timeoutSeconds: Long,
        onLine: ((String) -> Unit)?,
        stdin: String? = null,
        control: PackageOperationControl? = null
    ): ProcessResult {
        // Shutdown gate, re-checked at the LAST possible moment. The entry
        // check in execInternal runs before bootstrap/guest repairs, which can
        // take seconds — long enough for a stop to commit and finish its sweep
        // in between. Checking here (immediately before the fork) leaves only
        // the check→fork window, so a command can never be launched into a
        // workspace whose teardown already reaped its processes.
        if (workspaceId in stoppingWorkspaces) {
            Logger.w(TAG, "exec launch refused for $workspaceId: the workspace started stopping during preparation")
            return ProcessResult(
                exitCode = -1,
                output = "",
                outcome = CommandOutcome.CANCELLED
            )
        }
        fun attempt(attemptSpec: LaunchSpec): ProcessResult {
            val request = createProcessSlotRequest(workspaceId, "exec")
            try {
                return runProcess(
                    request,
                    specWithAttemptTmp(attemptSpec, request),
                    timeoutSeconds = timeoutSeconds,
                    onLine = onLine,
                    stdin = stdin,
                    control = control
                )
            } catch (t: Throwable) {
                releaseUntransferredProcessRequest(request)
                throw t
            }
        }
        var result = attempt(spec)
        // detect the known seccomp/kernel-incompatibility
        // signature and retry once with PROOT_NO_SECCOMP=1. Only
        // fires on a genuine signature (verified against the shipped
        // binary), never on a generic non-zero exit.: a cancelled
        // or timed-out run is never retried — the user asked it to stop.
        if (result.outcome == CommandOutcome.COMPLETED &&
            result.exitCode != 0 &&
            bootstrapManager.isSeccompKernelBugFailure(result.output) &&
            !BootstrapManager.needsNoSeccomp
        ) {
            Logger.w(
                TAG,
                "Seccomp/kernel-incompatibility detected in $workspaceId exec — retrying once with PROOT_NO_SECCOMP=1 (§1.50)"
            )
            BootstrapManager.needsNoSeccomp = true
            result = attempt(spec.copy(env = spec.env + BootstrapManager.NO_SECCOMP_ENV))
        }
        return result
    }

    // ── guest-daemon host ───────────────────────────────────────────
    //
    // A guest daemon (Xvnc now, sshd later) must OUTLIVE the call that
    // launched it, which a one-shot exec can never do: exec's PRoot runs
    // with --kill-on-exit, so the moment its /bin/sh -c command finishes
    // (which it does the instant a `Xvnc ... &` background job is forked),
    // PRoot reaps every remaining tracee and the daemon dies before the
    // VNC port is ever probed (audit).
    //
    // The daemon host solves this by making the daemon the FOREGROUND
    // command of its own dedicated, persistent PRoot process:
    //   proot ... /bin/sh -c 'exec <command>'
    // `exec` replaces the shell, so the daemon IS the initial tracee. PRoot
    // stays alive exactly as long as the daemon does (the VNC port stays
    // bound across the launching call), and --kill-on-exit is still correct:
    // when the daemon exits, PRoot tears itself down. Stop sends SIGTERM to
    // the PRoot host, which PRoot forwards to the initial tracee (the
    // daemon), then force-kills the host if it doesn't exit in time.
    //
    // Each daemon gets its own throwaway PROOT_TMP_DIR scope (like a
    // one-shot exec), released on stop so a stopped daemon can't leak
    // scratch. The same seccomp fallback, config env and shared-storage
    // toggle resolution as sessions/exec are applied, so a daemon sees
    // exactly the mount/env set the workspace's interactive session does.

    /**
     * [ContainerRuntime.startDaemon]. Builds a dedicated PRoot host
     * running the daemon as its foreground command (see the block comment
     * above). If a daemon with the same name is already alive for the
     * workspace, it is stopped first — restart is idempotent.
     */
    override suspend fun startDaemon(
        workspaceId: String,
        rootfsPath: String,
        name: String,
        command: String
    ): Boolean {
        // Fast-fail the shutdown gate BEFORE waiting on the per-workspace
        // runtime mutex: a stop holds it for its whole teardown, so a daemon
        // start arriving after the stop committed must be refused immediately.
        if (workspaceId in stoppingWorkspaces) {
            Logger.w(TAG, "§1.83 daemon '$name' start refused for $workspaceId: the workspace is stopping")
            return false
        }
        return startDaemonLocked(workspaceId, rootfsPath, name, command)
    }

    private suspend fun startDaemonLocked(
        workspaceId: String,
        rootfsPath: String,
        name: String,
        command: String
    ): Boolean = workspaceRuntimeLock(workspaceId).withLock {
        // Shutdown gate: never fork a guest daemon into a workspace that is
        // already being torn down (same reasoning as openTerminal/exec).
        if (workspaceId in stoppingWorkspaces) {
            Logger.w(TAG, "§1.83 daemon '$name' start refused for $workspaceId: the workspace is stopping")
            return@withLock false
        }
        val key = workspaceId to name
        val existing = daemonsLock.withLock { daemons[key] }
        if (existing != null) {
            Logger.i(TAG, "§1.83 daemon '$name' already recorded for $workspaceId — restarting")
            // an idempotent restart is an intentional stop for the incumbent.
            // confirmed-only. The map entry, slot and scratch survive
            // an unconfirmed stop and the ShutdownIncompleteException
            // propagates; a replacement is never launched while unresolved
            // incumbent processes or scratch may exist.
            existing.stopping.set(true)
            val existingSlot = existing.slot
            runSlotCleanup(existingSlot) {
                withContext(Dispatchers.IO) { terminateDaemonSlot(existingSlot, existing) }
            }
            daemonsLock.withLock {
                if (daemons[key] === existing) daemons.remove(key)
            }
        }
        // Issue #1: resolved inside the repair section below; default root so
        // a resolution failure keeps the historical (root-emulated) behavior.
        var daemonIdentity = GuestIdentity.root()
        withContext(Dispatchers.IO) {
            rememberRootfsWorkspace(workspaceId, rootfsPath)
            ensureBootstrap()
            // LX-2: same single-owner repair section as openTerminal/exec —
            // a daemon start races the same rootfs repairs.
            workspaceInitLock(workspaceId).withLock {
                // same guest /tmp guarantee as openTerminal/exec, fail-open.
                guestRootfsInitializer.ensureGuestTmp(File(rootfsPath), workspaceId)?.let { message ->
                    Logger.w(TAG, "guest /tmp could not be prepared for $workspaceId daemon '$name' — continuing: $message")
                }
                // same fail-open /dev/shm guarantee for daemons.
                guestRootfsInitializer.ensureGuestDevShm(File(rootfsPath), workspaceId)?.let { message ->
                    Logger.w(TAG, "guest /dev/shm could not be prepared for $workspaceId daemon '$name' — continuing: $message")
                }
                // same fail-open /run guarantee for daemons (dbus, sshd,
                // pipewire all write pid files to /run).
                guestRootfsInitializer.ensureGuestRun(File(rootfsPath), workspaceId)?.let { message ->
                    Logger.w(TAG, "guest /run could not be prepared for $workspaceId daemon '$name' — continuing: $message")
                }
                // the five bind-over /proc names are owned by the host
                // overlay refresh below; the static snapshots are written only
                // when that layer cannot produce them (missing /proc dir or a
                // failed pull).
                // LX-1: guest daemons (Xvnc, sshd) inherit the same live host
                // supplementary-group set as terminals and execs — reconcile the
                // guest group db for them too. Fail-open like the daemon path.
                guestRootfsInitializer.ensureGuestGroups(File(rootfsPath), workspaceId)?.let { message ->
                    Logger.w(TAG, "guest supplementary-group reconciliation failed for $workspaceId daemon '$name' — continuing: $message")
                }
                // Issue #1 (2026-09-03): daemons that are part of the USER's
                // desktop environment (Xvnc, the X session) run as the
                // normal-user account — a desktop is not a privileged
                // operation. Root-listed daemons (sshd: port <1024 binding
                // semantics, host keys, /run/sshd) keep the root emulation.
                // Resolution lives with the account ensure so the identity is
                // always the on-disk account's.
                val declaredMeta = workspaceRootFsMetadata.of(workspaceId)
                val daemonGuestEnv = GuestEnvironmentResolver.resolve(declaredMeta)
                daemonIdentity = guestRootfsInitializer.ensureGuestUser(
                    File(rootfsPath),
                    workspaceId,
                    preferredUser = daemonGuestEnv.user,
                    preferredHome = daemonGuestEnv.home
                )
                // Host info layer for daemons, same fail-open posture. It is
                // the single owner of the five bind-over /proc names; the
                // static snapshot set covers only the fail-open fallback.
                val daemonRootfs = File(rootfsPath)
                val overlayFailure = refreshHostProcOverlays(daemonRootfs, workspaceId, strict = false)
                val daemonProcDir = File(daemonRootfs, "proc")
                val daemonProcDirUsable = daemonProcDir.isDirectory &&
                    !runCatching { java.nio.file.Files.isSymbolicLink(daemonProcDir.toPath()) }.getOrDefault(true)
                if (overlayFailure != null || !daemonProcDirUsable) {
                    guestRootfsInitializer.ensureProcSnapshots(daemonRootfs, workspaceId)?.let { message ->
                        Logger.w(TAG, "guest /proc snapshots could not be prepared for $workspaceId daemon '$name' — continuing: $message")
                    }
                }
            }
            val scope = "daemon-${UUID.randomUUID()}"
            val tmp = bootstrapManager.scopedProotTmpDir(scope)
            val slot = ComponentSlot(
                workspaceId = workspaceId,
                component = "daemon:$name",
                kind = ComponentKind.DAEMON,
                scope = scope
            )
            var published = false
            var transferred = false
            // Issue #1: the user-desktop daemons run as the normal-user
            // account; anything on the root list (sshd) keeps the root
            // emulation. HOME/cwd follow the identity either way.
            val identityForDaemon =
                if (name.substringAfterLast('/').lowercase() in ROOT_DAEMONS) GuestIdentity.root()
                else daemonIdentity
            try {
                val config = loadWorkspaceConfig(workspaceId)
                val launchPolicy = launchPolicyFactory.resolve(
                    workspaceId,
                    config?.launch?.bindMounts.orEmpty()
                )
                reportLaunchPolicy(workspaceId, launchPolicy)
                // `exec` so the daemon replaces the shell and becomes
                // the initial tracee — the process then lives as long as the
                // daemon, and --kill-on-exit maps to a clean teardown.
                val baseSpec = launcher.buildLaunchSpec(
                    rootfsPath,
                    command = listOf("/bin/sh", "-c", "exec $command"),
                    workingDirectory = identityForDaemon.home,
                    homeDirectory = identityForDaemon.home,
                    prootTmpDir = tmp.absolutePath,
                    launchPolicy = launchPolicy,
                    identity = identityForDaemon
                )
                val spec = applyHostInfoEnv(
                    workspaceId,
                    applyConfigEnv(
                        workspaceId,
                        resolveSeccompFallback(baseSpec, workspaceId),
                        config
                    ),
                    config
                ).let { base ->
                    // 2026-09 GPU work: daemons (Xvnc) are guest GL consumers
                    // too, so they provision the same way sessions do. The
                    // supervisor is per-workspace and idempotent — an
                    // already-running server returns its env without a second
                    // process.
                    val gpuEnv = gpuSupervisor.provisionForLaunch(
                        workspaceId = workspaceId,
                        rootfsPath = rootfsPath,
                        enabled = launchPolicy.gpu
                    )
                    if (gpuEnv.isEmpty()) base else base.copy(env = base.env + gpuEnv)
                }
                // Forensics mirror of runProcess — a daemon's argv/env is as
                // important to diagnose as a session's, and as of
                // it is gated the same way. See [logDaemonForensics].
                if (DebugCapture.isEnabled()) logDaemonForensics(spec, name)

                // Shutdown gate, re-checked immediately before the fork: the
                // entry check ran before the bootstrap/repair section above,
                // which can take seconds. A stop that committed in that window
                // must not see a fresh daemon host appear after its sweep.
                // publish the daemon slot under the same launch lock so
                // a workspace stop either refuses this launch or snapshots
                // the slot — it can never miss a host forked after its snapshot.
                var refused = false
                workspaceLaunchLock(workspaceId).withLockBlocking {
                    if (workspaceId in stoppingWorkspaces || slot.stopping.get()) {
                        refused = true
                    } else {
                        publishSlot(slot)
                        published = true
                    }
                }
                if (refused) {
                    Logger.w(TAG, "§1.83 daemon '$name' launch refused for $workspaceId: it started stopping during preparation")
                    bootstrapManager.releaseProotTmpDir(scope)
                    return@withContext false
                }

                val process = launchDaemonProcess(spec, workspaceId, name)
                transferred = true
                // capture the host identity (pid + start ticks + group)
                // BEFORE any stop path can see the daemon. Guest-tree
                // termination is scoped to this identity; never a workspace sweep.
                val identity = captureIdentity(process)
                val managed = ManagedDaemon(
                    workspaceId = workspaceId,
                    name = name,
                    process = process,
                    scope = scope,
                    stopping = slot.stopping,
                    rootfsPath = rootfsPath,
                    identity = identity,
                    slot = slot
                )
                var gateClosedAfterFork = false
                workspaceLaunchLock(workspaceId).withLockBlocking {
                    slot.process = process
                    slot.identity = identity
                    slot.managedDaemon = managed
                    gateClosedAfterFork =
                        workspaceId in stoppingWorkspaces || slot.stopping.get()
                }
                daemonsLock.withLock {
                    daemons[key] = managed
                }
                if (gateClosedAfterFork) {
                    managed.stopping.set(true)
                    runSlotCleanup(slot) {
                        withContext(Dispatchers.IO) { terminateDaemonSlot(slot, managed) }
                    }
                    daemonsLock.withLock {
                        if (daemons[key] === managed) daemons.remove(key)
                    }
                    return@withContext false
                }
                try {
                    //  process supervision: observe this daemon's exit. An
                    // unexpected death degrades the workspace (health registry →
                    // RuntimeState.Running.health) instead of going unnoticed.
                    watchDaemon(workspaceId, name, managed)
                    Logger.i(TAG, "§1.83 daemon '$name' started for $workspaceId alive=${process.isAlive}")
                    // Desktop Zoom work (2026-08): a successful (re)start clears any
                    // prior unexpected-exit degradation for this daemon, and the
                    // aggregate is re-published so consumers observe the recovery.
                    // Without this, a restarted desktop would inherit the dead
                    // predecessor's degradation forever — the health surface would
                    // contradict the live daemons it is meant to describe.
                    healthRegistry.reportHealthy(
                        workspaceId,
                        RuntimeDegradation.DAEMON_COMPONENT_PREFIX + name
                    )
                    sessionManager.refreshHealth(workspaceId)
                    process.isAlive
                } catch (t: Throwable) {
                    // A registered daemon must be retired confirmed-only before
                    // reporting the start failed; an unconfirmed cleanup keeps
                    // the slot/map entry and propagates ShutdownIncompleteException.
                    managed.stopping.set(true)
                    runSlotCleanup(slot) {
                        withContext(Dispatchers.IO) { terminateDaemonSlot(slot, managed) }
                    }
                    daemonsLock.withLock {
                        if (daemons[key] === managed) daemons.remove(key)
                    }
                    throw t
                }
            } catch (e: ShutdownIncompleteException) {
                if (!transferred) {
                    workspaceLaunchLock(workspaceId).withLockBlocking {
                        if (published) removeSlot(slot)
                    }
                    runCatching { bootstrapManager.releaseProotTmpDir(scope) }
                        .onFailure { Logger.w(TAG, "§1.83 daemon scratch release failed: ${it.message}") }
                }
                throw e
            } catch (e: kotlinx.coroutines.CancellationException) {
                // Pre-release audit fix (RT-9): a cancelled start must not
                // swallow the cancellation into `false` — rethrow so the
                // caller's scope unwinds properly.
                if (!transferred) {
                    workspaceLaunchLock(workspaceId).withLockBlocking {
                        if (published) removeSlot(slot)
                    }
                    runCatching { bootstrapManager.releaseProotTmpDir(scope) }
                }
                throw e
            } catch (e: Exception) {
                if (!transferred) {
                    workspaceLaunchLock(workspaceId).withLockBlocking {
                        if (published) removeSlot(slot)
                    }
                    runCatching { bootstrapManager.releaseProotTmpDir(scope) }
                        .onFailure { Logger.w(TAG, "§1.83 daemon scratch release failed: ${it.message}") }
                }
                Logger.e(TAG, "§1.83 daemon '$name' start failed for $workspaceId: ${e.message}", e)
                false
            }
        }
    }

    override suspend fun stopDaemon(workspaceId: String, name: String) {
        workspaceRuntimeLock(workspaceId).withLock {
            stopDaemonsLocked(workspaceId, listOf(name))
        }
        Logger.i(TAG, "§1.83 daemon '$name' stopped for $workspaceId")
    }

    override fun isDaemonAlive(workspaceId: String, name: String): Boolean {
        val managed = daemons[workspaceId to name] ?: return false
        return managed.process.isAlive
    }

    override suspend fun stopAllDaemons(workspaceId: String) {
        workspaceRuntimeLock(workspaceId).withLock {
            stopAllDaemonsLocked(workspaceId)
        }
    }

    /** Caller holds [workspaceRuntimeLock] for [workspaceId]. */
    private suspend fun stopAllDaemonsLocked(workspaceId: String) {
        val names = daemonsLock.withLock {
            daemons.keys.filter { it.first == workspaceId }.map { it.second }
        }
        if (names.isEmpty()) return
        stopDaemonsLocked(workspaceId, names)
        Logger.i(TAG, "§1.83 all daemons stopped for $workspaceId (${names.size})")
    }

    /**
     * component-scoped daemon stop with confirmed-only
     * bookkeeping.
     *
     * Each requested daemon is marked as an intentional stop and its slot is
     * retired through [terminateDaemonSlot] (DAEMON grace/hard limits). The
     * map entry, slot and scratch scope are removed/released only after the
     * terminator confirms the whole component tree gone; an unconfirmed stop
     * retains them for retry and propagates [ShutdownIncompleteException].
     *
     * There is deliberately **no workspace sweep** in this path: termination
     * is scoped to each daemon's captured launch identity, so a same-workspace
     * terminal workload is never signalled and PID reuse is inert. Missing
     * identity fails closed instead of degrading to a workspace sweep.
     */
    private suspend fun stopDaemonsLocked(workspaceId: String, names: Collection<String>) {
        val targets = daemonsLock.withLock {
            names.mapNotNull { name ->
                daemons[workspaceId to name]?.also { it.stopping.set(true) }
            }
        }
        if (targets.isEmpty()) return
        val failures = mutableListOf<Throwable>()
        withContext(NonCancellable + Dispatchers.IO) {
            targets.forEach { managed ->
                val slot = managed.slot
                try {
                    runSlotCleanup(slot) { terminateDaemonSlot(slot, managed) }
                    daemonsLock.withLock {
                        if (daemons[managed.workspaceId to managed.name] === managed) {
                            daemons.remove(managed.workspaceId to managed.name)
                        }
                    }
                } catch (t: Throwable) {
                    failures += t
                }
            }
        }
        if (failures.isNotEmpty()) {
            throw combineShutdownFailures(workspaceId, failures)
        }
    }

    /**
     * Reaps the JVM [Process] object after containment. `destroy()` is a
     * SIGTERM that PRoot forwards to the tracee (graceful daemon shutdown);
     * `destroyForcibly()` is the bounded fallback. This is bookkeeping for the
     * Java child — the guest tree was already addressed by identity.
     */
    private fun reapHost(process: Process) {
        if (!process.isAlive) return
        process.destroy()
        if (!process.waitFor(DAEMON_STOP_GRACE_MS, TimeUnit.MILLISECONDS)) {
            process.destroyForcibly()
            process.waitFor(DAEMON_STOP_HARD_LIMIT_MS, TimeUnit.MILLISECONDS)
        }
    }

    /**
     * launch one dedicated, long-lived PRoot host for a guest daemon.
     * Unlike [runProcess] (bounded, drains output) this redirects output to
     * a per-daemon log file so a daemon that writes to stdout/stderr can't
     * block on a full pipe, and returns immediately with the live Process.
     */
    private fun launchDaemonProcess(spec: LaunchSpec, workspaceId: String, name: String): Process {
        val logDir = File(fileManager.getWorkspaceBasePath(workspaceId), "logs")
        if (!logDir.exists()) logDir.mkdirs()
        val logFile = File(logDir, "daemon-$name.log")
        val pb = ProcessBuilder(listOf(spec.executable) + spec.args)
            .redirectErrorStream(true)
            .redirectOutput(logFile)
        // same full-replacement env shape as every other launch path.
        pb.environment().clear()
        pb.environment().putAll(spec.env)
        return pb.start()
    }

    /**
     * confirmed-only cleanup for one daemon component slot. Missing or
     * incomplete identity fails closed; the terminator must report complete
     * scans with no survivors/unresolved targets using the daemon grace/hard
     * limits (preserving the PRoot SIGTERM-forward path). The JVM [Process]
     * handle is reaped only after confirmation.
     */
    private fun terminateDaemonSlot(slot: ComponentSlot, managed: ManagedDaemon) {
        val identity = slot.identity ?: managed.identity
        if (identity == null || !identity.isComplete) {
            throw ShutdownIncompleteException(
                "§1.83 daemon cleanup: no complete host identity for '${managed.name}' in workspace ${managed.workspaceId}"
            )
        }
        val report = terminator().terminate(
            roots = listOf(identity),
            graceMs = DAEMON_STOP_GRACE_MS,
            hardLimitMs = DAEMON_STOP_HARD_LIMIT_MS
        )
        Logger.i(
            TAG,
            "§1.83 daemon containment: workspace=${managed.workspaceId} name='${managed.name}' " +
                "pid=${identity.pid} targets=${report.targets} term=${report.signalled} " +
                "kill=${report.escalated} survivors=${report.survivors} " +
                "unresolved=${report.unresolved} scansComplete=${report.scansComplete}"
        )
        if (!report.confirmed) {
            throw ShutdownIncompleteException(
                "§1.83 daemon '${managed.name}' stop unconfirmed for ${managed.workspaceId} " +
                    "(survivors=${report.survivors}, unresolved=${report.unresolved}, " +
                    "scansComplete=${report.scansComplete})"
            )
        }
        reapHost(slot.process ?: managed.process)
    }

    // ── seccomp/kernel-incompatibility fallback ─────────────────────
    //
    // PRoot on affected OEM/hardened kernels cannot install its seccomp
    // filter and aborts with a documented marker string (verified in the
    // shipped binary, 2026-08-03). The workaround is PROOT_NO_SECCOMP=1.
    //
    // Detection here is memoized AND real-time: [resolveSeccompFallback]
    // runs a single bounded probe per process the first time a PTY session
    // is opened (proot's syscall interception is what fails, so a
    // `true`-via-sh probe is a faithful canary), and [exec] retries on the
    // actual failure signature. Both write the same flag, so the first
    // detection — from either path — makes every later launch pre-apply the
    // fallback at zero probe cost. The flag lives in
    // [com.fem.linexa.service.runtime.bootstrap.BootstrapManager]'s
    // companion — shared with [com.fem.linexa.service.installer.RootfsExtractor],
    // so an extraction-time detection (Roadmap Item 3) also protects
    // every later launch.

    /**
     * 's launch forensics, extracted verbatim from [runProcess] and gated.
     *
     * ## Why this moved behind [DebugCapture] (audit finding 10.2)
     *
     * This dump was the last **unconditional** expensive diagnostic in the runtime.
     * The other two in this file are already gated — the bootstrap `diagnoseAll()`
     * (see [ensureBootstrap]) and the exec/`probeGuestFilesystem` report
     * and the reasoning that put them behind the flag applies here unchanged, only
     * more often: `runProcess` runs on **every one-shot exec**, so a single desktop
     * start paid this three times before Xvnc was even launched, plus once per
     * package-manager query, file operation and feature reconcile.
     *
     * What the dump costs, counted from the code rather than measured:
     *
     *  * ~20 `Logger.i` calls for argv (`PRootLauncher.buildLaunchSpec` emits
     *    `-r -w -0 --link2symlink --kill-on-exit` plus three-to-four `-b` pairs),
     *  * a `toSortedMap()` allocation and ~12 more `Logger.i` calls for the env,
     *    twice — once for the sorted listing, once for the shell-copyable line,
     *  * and **up to five [fingerprintPath] calls at nine filesystem operations
     *    each** (`isDirectory`, `isFile`, `readSymbolicLink`, `canonicalPath`,
     *    `normalize`, `exists`, `canRead`, `canWrite`, `canExecute`) — up to 45
     *    stat-class syscalls per launch.
     *
     * None of that was reachable by a user with debug info off: [Logger]'s file
     * sink is already `DebugCapture`-gated (`FileLogSink`), and its logcat half is
     * UID-restricted by the platform with no reader in the app. So the work was
     * performed, formatted and then effectively discarded — the exact condition
     *  were written to remove.
     *
     * ## What deliberately did **not** change
     *
     * The dump's content and format are byte-identical to the pre- version:
     * same headers, same order, same truncation at 192 chars, same `<--` markers,
     * same `fingerprintPath` output. This is a *reachability* change only, so a
     * reader who turns debug info on sees exactly what the audit's evidence
     * describes. Nothing about process execution moved: [runProcess] builds the
     * same `ProcessBuilder` from the same [LaunchSpec], with the same environment,
     * on the same thread, whether or not this function runs — the only statement
     * between the gate and `pb.start()` is the `ProcessBuilder` construction that
     * was always there.
     *
     * The gate is checked at the **call site**, not inside this function, so that a
     * disabled capture skips even the argument evaluation; and the call site's
     * `if` is the whole cost paid on the fast path (one `@Volatile` boolean read).
     */
    private fun logLaunchForensics(spec: LaunchSpec) {
        // this used to emit ~70–120 lines per exec (full argv,
        // complete environment, a multi-KB shell-copyable line, path
        // fingerprints). During idle that produced ~2 600 `ContainerRuntime`
        // lines per four minutes from 23 one-shot execs. The information that
        // actually diagnoses a failed launch is the exact argv; the launcher
        // environment is identical for every one-shot in a process, so it is
        // dumped once. A repeated command signature logs a single summary line,
        // and every exec still logs one compact, greppable line so the order of
        // launches stays reconstructable.
        val signature = spec.executable + '\u0000' + spec.args.joinToString("\u0000")
        if (loggedLaunchSignatures.size > MAX_LOGGED_LAUNCH_SIGNATURES) loggedLaunchSignatures.clear()
        val firstOfSignature = loggedLaunchSignatures.add(signature)
        Logger.i(
            TAG,
            "exec ${File(spec.executable).name} argv=${spec.args.size} envKeys=${spec.env.size}" +
                if (firstOfSignature) "" else " (repeat; argv already dumped this process)"
        )
        if (!firstOfSignature) return

        // ── FORENSIC: full argv (argv[0]..argv[n]) + shell-copyable ──
        val fullArgv = listOf(spec.executable) + spec.args
        Logger.i(TAG, "=== FORENSIC: full argv (§1.52) ===")
        fullArgv.forEachIndexed { i, arg ->
            val redacted = redactSecretArgv(arg)
            val truncated = if (redacted.length > 192) " (${redacted.length} chars, truncated)" else ""
            Logger.i(TAG, "  argv[$i] = ${redacted.take(192)}$truncated")
        }
        val shellCopyable = (spec.env.toSortedMap().map { (k, v) -> "$k=${shellQuote(v)}" } +
            fullArgv.map { shellQuote(redactSecretArgv(it)) }).joinToString(" ")
        Logger.i(TAG, "  shell-copyable: $shellCopyable")

        // ── FORENSIC: complete env passed to proot (sorted) ──────────
        // One dump per process is enough: openTerminal / execInternal /
        // startDaemon all build from BootstrapManager.prootEnv().
        if (launchEnvDumped.compareAndSet(false, true)) {
            Logger.i(TAG, "=== FORENSIC: complete env passed to proot (§1.52, sorted) ===")
            val highlightedKeys = setOf(
                "PATH", "LD_LIBRARY_PATH", "PROOT_LOADER", "PROOT_TMP_DIR",
                "TMPDIR", "HOME", "PWD", "LANG", "TERM", "USER"
            )
            spec.env.toSortedMap().forEach { (key, value) ->
                val mark = if (key in highlightedKeys) "   <--" else ""
                Logger.i(TAG, "  $key = ${value.orEmpty()}$mark")
            }
            Logger.i(TAG, "  keys=${spec.env.size}; unset in env: TMPDIR=${spec.env["TMPDIR"] ?: "<unset>"}, HOME=${spec.env["HOME"] ?: "<unset>"}, PWD=${spec.env["PWD"] ?: "<unset>"}, LANG=${spec.env["LANG"] ?: "<unset>"}, TERM=${spec.env["TERM"] ?: "<unset>"}, USER=${spec.env["USER"] ?: "<unset>"}")
        } else {
            Logger.i(TAG, "  env: ${spec.env.size} vars (launcher env already dumped once this process)")
        }

        // ── FORENSIC: pipeline path verification (file metadata) ─────
        Logger.i(TAG, "=== FORENSIC: pipeline path verification (§1.52) ===")
        val executableFile = File(spec.executable)
        Logger.i(TAG, fingerprintPath("executable", executableFile))
        val cwdFile = File(spec.workingDirectory)
        Logger.i(TAG, fingerprintPath("workingDirectory(guest cwd)", cwdFile))
        val rootfsArgIndex = spec.args.indexOf("-r")
        if (rootfsArgIndex >= 0 && rootfsArgIndex + 1 < spec.args.size) {
            Logger.i(TAG, fingerprintPath("rootfsPath", File(spec.args[rootfsArgIndex + 1])))
        }
        val prootTmpDir = spec.env["PROOT_TMP_DIR"]
        if (prootTmpDir != null) {
            Logger.i(TAG, fingerprintPath("prootTmpDir", File(prootTmpDir)))
        }
        val prootLoader = spec.env["PROOT_LOADER"]
        if (prootLoader != null) {
            Logger.i(TAG, fingerprintPath("prootLoader", File(prootLoader)))
        }
    }

    /**
     * 's daemon launch forensics, extracted from [startDaemon] and gated.
     *
     * The same reasoning as [logLaunchForensics] applies, with one
     * difference worth stating: this dump is **cheaper** than `runProcess`'s
     * because it has no [fingerprintPath] calls, so it costs allocations and
     * ~30 `Logger.i` calls rather than filesystem syscalls. It is gated anyway,
     * for two reasons. It is on the desktop start path — Xvnc is a daemon,
     * so every desktop launch paid it — and leaving one dump ungated would make
     * "is this diagnostic reachable with debug off?" a per-call-site question
     * again instead of a property of the file.
     *
     * Content and format are unchanged: same three headers with the daemon name
     * interpolated, same 192-char truncation, same sorted env, same
     * shell-copyable line. Daemon lifecycle is untouched — [launchDaemonProcess]
     * receives the identical [spec], the `daemons` map, `ManagedDaemon` scope and
     * the `daemonsLock`/`releaseProotTmpDir` error path are all as they were.
     */
    private fun logDaemonForensics(spec: LaunchSpec, name: String) {
        // a desktop restart re-runs Xvnc with the same argv;
        // dump it once per process/signature, then keep one summary line.
        val signature = "daemon:$name:" + spec.executable + '\u0000' + spec.args.joinToString("\u0000")
        if (loggedLaunchSignatures.size > MAX_LOGGED_LAUNCH_SIGNATURES) loggedLaunchSignatures.clear()
        if (!loggedLaunchSignatures.add(signature)) {
            Logger.i(TAG, "daemon '$name' argv=${spec.args.size} envKeys=${spec.env.size} (repeat; already dumped this process)")
            return
        }
        val fullArgv = listOf(spec.executable) + spec.args
        Logger.i(TAG, "=== FORENSIC: §1.83 daemon '$name' full argv (§1.52) ===")
        fullArgv.forEachIndexed { i, arg ->
            val redacted = redactSecretArgv(arg)
            val truncated = if (redacted.length > 192) " (${redacted.length} chars, truncated)" else ""
            Logger.i(TAG, "  argv[$i] = ${redacted.take(192)}$truncated")
        }
        Logger.i(TAG, "=== FORENSIC: §1.83 daemon '$name' env keys (§1.52) ===")
        spec.env.toSortedMap().forEach { (k, v) -> Logger.i(TAG, "  $k = ${v.orEmpty().take(192)}") }
        Logger.i(TAG, "=== FORENSIC: §1.83 daemon '$name' shell-copyable ===")
        val shellCopyable = (spec.env.toSortedMap().map { (k, v) -> "$k=${shellQuote(v)}" } +
            fullArgv.map { shellQuote(redactSecretArgv(it)) }).joinToString(" ")
        Logger.i(TAG, "  $shellCopyable")
    }

    /**
     * Finding 031: the VNC password no longer travels in guest argv — it is
     * written to `vncpasswd -f`'s stdin (see [execWithInput]) — so this
     * redaction is defence in depth for any legacy or future `printf … |
     * vncpasswd` payload that reaches a forensic dump. Forensic dumps are
     * DebugCapture-gated, but they land in `linexa.log` / runtime-trace files
     * that ship inside the user's "Copy error" report, so a secret must not
     * survive into them. Everything else passes through byte-identical.
     */
    private fun redactSecretArgv(arg: String): String {
        // an app launch embeds the profile's exported env values in the
        // shell command (`cd … && export TOKEN='…' && app`). The forensic argv
        // dump must show the command shape without turning the log into a
        // secret store. Non-assignment arguments pass through unchanged.
        val redactedAssignments = SecretRedaction.redact(arg)
        if (!redactedAssignments.contains("vncpasswd -f")) return redactedAssignments
        return VNC_PASSWD_SECRET_REGEX.replace(redactedAssignments) { _ ->
            "printf '%s\\n' <redacted> | vncpasswd"
        }
    }

    /**
     * Run a bounded one-shot [LaunchSpec] process and capture its
     * output. The timeout bounds e.g. the seccomp probe so a wedged guest
     * can't hang session-open forever. Output is drained on a background
     * thread while [Process.waitFor] enforces the timeout — reading inline
     * before `waitFor` would deadlock on a guest that fills the pipe and
     * then hangs.
     *
     * [onLine] (when supplied) is invoked for each output line as it
     * is read, enabling the Package Manager feature to surface live
     * progress from `apt-get`/`pacman`/`apk`/`dnf`/`zypper` operations
     * without waiting for the command to finish. The captured output is
     * identical whether or not [onLine] is supplied.
     */
    private fun runProcess(
        request: ProcessSlotRequest,
        spec: LaunchSpec,
        timeoutSeconds: Long = COMMAND_TIMEOUT_SECONDS,
        onLine: ((String) -> Unit)? = null,
        stdin: String? = null,
        control: PackageOperationControl? = null
    ): ProcessResult {
        // the forensic dump is now behind [DebugCapture],
        // exactly like the two dumps above it in this file. See
        // [logLaunchForensics] for why, and for what is and is not skipped.
        if (DebugCapture.isEnabled()) logLaunchForensics(spec)

        // a cancel that landed after the queue granted the slot but
        // before this process existed must not launch the package manager at
        // all. Returning the cancelled outcome here keeps the coordinator's
        // journal/state path identical to the mid-run cancel path.
        if (control?.isCancelRequested == true) {
            releaseUntransferredProcessRequest(request)
            return ProcessResult(
                exitCode = -1,
                output = "",
                outcome = CommandOutcome.CANCELLED
            )
        }

        // Finding 031: the input is written before `waitFor`, so it must fit in
        // the pipe buffer — otherwise a guest that never reads stdin could block
        // the writer past the caller's timeout. 4 KiB is far below Linux's
        // 64 KiB default and ~340× the longest password this app generates.
        if (stdin != null && stdin.length > MAX_EXEC_STDIN_CHARS) {
            Logger.e(TAG, "one-shot exec stdin rejected: ${stdin.length} chars exceeds $MAX_EXEC_STDIN_CHARS")
            releaseUntransferredProcessRequest(request)
            return ProcessResult(
                exitCode = -1,
                output = "stdin payload exceeds $MAX_EXEC_STDIN_CHARS characters"
            )
        }

        val pb = ProcessBuilder(listOf(spec.executable) + spec.args)
            .redirectErrorStream(true)
        //  (Issue 4 fix): explicit full-replacement environment, matching
        // the PTY path — no ambient app-process env is inherited. The complete
        // final env for a libproot.so invocation comes from the single source
        // (BootstrapManager.prootEnv + PRootLauncher + filtered config env),
        // identical for openTerminal/exec/extraction. ProcessBuilder's ambient
        //-merge default (putAll) is deliberately not used, so a variable
        // added to one launch path can't silently fail to reach the others.
        pb.environment().clear()
        pb.environment().putAll(spec.env)
        val slot = request.slot
        var gateRefused = false
        workspaceLaunchLock(request.workspaceId).withLockBlocking {
            if (request.workspaceId in stoppingWorkspaces || slot.stopping.get()) {
                gateRefused = true
            } else {
                // publish before the fork so a workspace stop either
                // refuses this launch or snapshots this slot — it can never
                // miss a host forked after its snapshot.
                publishSlot(slot)
            }
        }
        if (gateRefused) {
            Logger.w(
                TAG,
                "exec launch refused for ${request.workspaceId}: the workspace started stopping before fork"
            )
            releaseUntransferredProcessRequest(request)
            return ProcessResult(
                exitCode = -1,
                output = "",
                outcome = CommandOutcome.CANCELLED
            )
        }
        val process = try {
            pb.start()
        } catch (t: Throwable) {
            // Failure before a host exists: remove the pre-fork slot and
            // release the reservation/scratch (no process to confirm).
            workspaceLaunchLock(request.workspaceId).withLockBlocking {
                removeSlot(slot)
            }
            releaseUntransferredProcessRequest(request)
            throw t
        }
        // capture the guest host identity immediately. The timeout
        // and stop paths must address THIS launch's tree, never the workspace.
        val hostIdentity = captureIdentity(process)
        slot.process = process
        slot.identity = hostIdentity
        request.transferred.set(true)
        // the per-exec output reader is a temporary T10 thread. Name it
        // so a thread dump identifies the one-shot exec instead of
        // `pool-N-thread-1`; the executor's non-daemon lifetime is unchanged
        // and `shutdownNow()` still runs in the `finally` below.
        val reader = Executors.newSingleThreadExecutor(
            LinexaThreadFactories.named("linexa-exec-reader")
        )
        return try {
            // A stop may have committed between the pre-fork publish and the
            // identity capture. That attempt owns its own confirmed-only
            // retirement instead of running after the stop snapshot.
            if (request.workspaceId in stoppingWorkspaces || slot.stopping.get()) {
                runSlotCleanupBlocking(slot) { terminateProcessSlot(slot) }
                return ProcessResult(
                    exitCode = -1,
                    output = "",
                    outcome = CommandOutcome.CANCELLED
                )
            }
            val outputFuture = reader.submit<String> {
                try {
                    if (onLine != null) {
                        val sb = StringBuilder()
                        process.inputStream.bufferedReader().use { br ->
                            while (true) {
                                val line = br.readLine() ?: break
                                sb.append(line).append('\n')
                                onLine(line)
                            }
                        }
                        sb.toString().trim()
                    } else {
                        process.inputStream.bufferedReader().use { it.readText().trim() }
                    }
                } catch (_: Exception) {
                    ""
                }
            }
            // Finding 031: deliver the secret, then close stdin so the guest's
            // reader sees EOF. A failed write is a failed exec, never a command
            // that ran with an empty or partial stdin: provisioning treats a
            // non-zero exit as "do not start an unauthenticated server".
            if (stdin != null) {
                val delivered = try {
                    process.outputStream.bufferedWriter().use { writer ->
                        writer.write(stdin)
                        if (!stdin.endsWith("\n")) writer.newLine()
                    }
                    true
                } catch (e: IOException) {
                    Logger.w(TAG, "one-shot exec stdin delivery failed: ${e.message}")
                    false
                }
                if (!delivered) {
                    // no bare destroyForcibly before confirmation.
                    // Terminate and verify the component tree, then reap the
                    // host inside the confirmed-only cleanup.
                    runSlotCleanupBlocking(slot) { terminateProcessSlot(slot) }
                    val drained = try {
                        outputFuture.get(5, TimeUnit.SECONDS)
                    } catch (_: Exception) {
                        ""
                    }
                    return ProcessResult(exitCode = -1, output = drained)
                }
            }
            // wait in short slices so a cooperative cancel is acted
            // on within CANCEL_POLL_MS instead of after the full operation
            // timeout. The timeout remains the outer bound; process exit wins
            // the race against a simultaneous cancel (the command finished).
            val deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds)
            var completed = false
            var cancelled = false
            while (true) {
                val remainingNanos = deadlineNanos - System.nanoTime()
                val sliceMs = minOf(
                    TimeUnit.NANOSECONDS.toMillis(remainingNanos).coerceAtLeast(1L),
                    CANCEL_POLL_MS
                )
                val exited = process.waitFor(sliceMs, TimeUnit.MILLISECONDS)
                when (
                    ProcessWaitPolicy.decide(
                        exited = exited,
                        cancelRequested = control?.isCancelRequested == true,
                        remainingNanos = remainingNanos
                    )
                ) {
                    ProcessWaitPolicy.Decision.EXITED -> {
                        completed = true
                        break
                    }
                    ProcessWaitPolicy.Decision.CANCEL -> {
                        cancelled = true
                        break
                    }
                    ProcessWaitPolicy.Decision.TIMEOUT -> break
                    ProcessWaitPolicy.Decision.WAIT -> Unit
                }
            }
            if (!completed) {
                val reason = if (cancelled) "cancel" else "timeout"
                // a stopped exec terminates ONLY its
                // own process tree. The tree is snapshotted before the host is
                // killed (PRoot tracees reparent to init afterwards), and every
                // member is signalled by identity so PID reuse is inert.
                //
                // confirmed-only cleanup. Missing identity, incomplete
                // scans or survivors throw [ShutdownIncompleteException] and
                // retain the slot/activity/scratch for a retry.
                Logger.i(TAG, "exec $reason: terminating component tree ${request.component}")
                runSlotCleanupBlocking(slot) { terminateProcessSlot(slot) }
                val drained = try { outputFuture.get(5, TimeUnit.SECONDS) } catch (_: Exception) { "" }
                return ProcessResult(
                    exitCode = -1,
                    output = drained,
                    outcome = if (cancelled) CommandOutcome.CANCELLED else CommandOutcome.TIMED_OUT
                )
            }
            val output = try { outputFuture.get(10, TimeUnit.SECONDS) } catch (_: Exception) { "" }
            val exitCode = process.exitValue()
            // even a naturally-exited host must be confirmed gone via
            // a complete process-table scan before releasing its slot/scratch.
            runSlotCleanupBlocking(slot) { terminateProcessSlot(slot) }
            ProcessResult(exitCode = exitCode, output = output)
        } finally {
            reader.shutdownNow()
        }
    }

    /**
     * On the first openTerminal of the process, probe whether this
     * kernel is affected by the seccomp/ptrace incompatibility. Returns a
     * spec with `PROOT_NO_SECCOMP=1` pre-applied when needed; otherwise the
     * input spec unchanged. Memoized — one probe per process, then the
     * [BootstrapManager.needsNoSeccomp] flag short-circuits every later launch. The probe's
     * blocking process run is dispatched to [Dispatchers.IO] so it can't
     * stall an arbitrary calling thread (e.g. the UI dispatcher) up to the
     * probe timeout.
     */
    private suspend fun resolveSeccompFallback(
        spec: LaunchSpec,
        workspaceId: String? = null
    ): LaunchSpec {
        val t0 = System.currentTimeMillis()
        Logger.d(TAG, "CHAIN: ENTER resolveSeccompFallback needsNoSeccomp=${BootstrapManager.needsNoSeccomp} probeDone=${BootstrapManager.seccompProbeDone}")
        if (BootstrapManager.needsNoSeccomp) {
            Logger.d(TAG, "CHAIN: resolveSeccompFallback short-circuit needsNoSeccomp")
            return spec.copy(env = spec.env + BootstrapManager.NO_SECCOMP_ENV)
        }
        if (BootstrapManager.seccompProbeDone) {
            Logger.d(TAG, "CHAIN: resolveSeccompFallback short-circuit probeDone")
            return spec
        }
        BootstrapManager.seccompProbeDone = true
        val probeWorkspaceId = workspaceId ?: workspaceIdForSpec(spec)
        if (probeWorkspaceId == null) {
            // No workspace association: skip the fork rather than run an
            // untracked PRoot component that no workspace stop could address.
            Logger.w(TAG, "CHAIN: seccomp probe skipped — no workspace identity for launch spec")
            return spec
        }
        val probe = withContext(Dispatchers.IO) {
            // the diagnostic probe is a tracked component with its own
            // fresh probe scope/slot; it never shares or releases the caller's
            // scratch and carries its own activity reservation.
            val probeRequest = createProcessSlotRequest(probeWorkspaceId, "probe")
            try {
                runProcess(
                    probeRequest,
                    // the probe must test the KERNEL, not the launch's
                    // own workaround. A fake-root spec now always carries
                    // PROOT_NO_SECCOMP=1, so probing it verbatim would
                    // silently never detect the kernel bug for the
                    // normal-user sessions that still rely on this probe.
                    specWithAttemptTmp(
                        spec.copy(
                            args = listOf("/bin/sh", "-c", "exit 0"),
                            env = spec.env - BootstrapManager.NO_SECCOMP_ENV.keys
                        ),
                        probeRequest
                    ),
                    timeoutSeconds = PROBE_TIMEOUT_SECONDS
                )
            } catch (t: Throwable) {
                releaseUntransferredProcessRequest(probeRequest)
                throw t
            }
        }
        Logger.i(
            TAG,
            "CHAIN: seccomp probe exit=${probe.exitCode} outputBytes=${probe.output.length} " +
                "marker=${bootstrapManager.isSeccompKernelBugFailure(probe.output)} elapsed=${elapsed(t0)}"
        )
        if (bootstrapManager.isSeccompKernelBugFailure(probe.output)) {
            Logger.w(
                "ContainerRuntime",
                "Seccomp probe detected kernel-incompatibility — enabling PROOT_NO_SECCOMP=1 for all launches (§1.50)"
            )
            BootstrapManager.needsNoSeccomp = true
            return spec.copy(env = spec.env + BootstrapManager.NO_SECCOMP_ENV)
        }
        return spec
    }

    /**  chain diagnostic: ms since [t0]. */
    private fun elapsed(t0: Long): String = "${System.currentTimeMillis() - t0}ms"

    /**
     * the PROOT_TMP_DIR scratch scope owned by one terminal
     * keyed by BOTH workspace and terminal so independent terminals in the
     * same workspace get independent scratch dirs. The scope string is used
     * as a directory name under the shared proot_tmp parent, so it must be
     * filesystem-safe; terminal ids are charset-constrained (`[A-Za-z0-9_-]`,
     *  of the audit).
     */
    private fun prootTmpScope(workspaceId: String, terminalId: String): String =
        "$workspaceId/$terminalId"

    companion object {
        private const val TAG = "ContainerRuntime"

        /** Durable marker written by the lifecycle layer before service teardown. */
        private const val SHUTDOWN_MARKER_FILE = ".shutdown-pending"

        /** bound on remembered exec signatures (see fields). */
        private const val MAX_LOGGED_LAUNCH_SIGNATURES = 128

        /**
         * Finding 031: retained to mask a legacy `printf … | vncpasswd`
         * payload if one ever reaches a forensic dump. Current VNC
         * provisioning delivers the password on stdin instead, so no argv
         * contains it. The literal guest text was `printf '%s\n' <pw> |
         * vncpasswd`.
         */
        private val VNC_PASSWD_SECRET_REGEX =
            Regex("""printf '%s\\n' .*? \| vncpasswd""")

        // LX-2 / issue #2: the package-manager command set and its whitespace
        // tokenizer moved to
        // [com.fem.linexa.domain.packagemanager.PackageOperationClassifier]
        // (2026-09-03) — one classification authority shared by the runtime
        // queue and the Shortcuts tab routing.

        /**
         * Issue #1 (2026-09-03): daemon names that keep the ROOT emulation
         * when their workspace launches as the normal user. sshd needs the
         * root-shaped environment (privileged-port semantics, host keys,
         * /run/sshd); everything else (Xvnc, the X session, future desktop
         * helpers) is a USER-desktop component and runs as the normal
         * account.
         */
        val ROOT_DAEMONS: Set<String> = setOf("sshd", "ssh", "dropbear")

        /**
         * Shell candidates to try inside a rootfs, in priority order.
         * Checked by [resolveShellPath] for every new session.
         * Every supported distro guarantees `/bin/sh`; bash is tried
         * first for the full interactive experience (history, prompt, profile).
         */
        private val SHELL_CANDIDATES = listOf("/bin/bash", "/usr/bin/bash", "/bin/sh")

        /**
         * RN-01: shells whose login flag must be POSIX `-l`, not `--login`.
         * Both are supported by bash and busybox ash; dash rejects the long
         * option and exits 2.
         */
        private val POSIX_SH_SHELLS = setOf("sh", "dash")

        // FEATURE_STORAGE moved to com.fem.linexa.domain.runtime.FeatureIds.
        // It is a plain string constant with no PRoot-specific meaning, so it lives in
        // the domain layer alongside DEFAULT_TERMINAL_ID / CommandResult / RuntimeState /
        // TerminalState — the same precedent. Imported at the top of this file.
        // The previous in-companion declaration made every ui.* consumer of the constant
        // a frozen Rule-3 violator (the source-scan backstop that catches inlined
        // `const val` reads the bytecode-based Rule 2 cannot see).

        /**
         * Maximum time in seconds to wait for a one-shot command before force-killing.
         */
        private const val COMMAND_TIMEOUT_SECONDS = 120L

        /**
         * SS-001: bounded wait for a terminal's proot to exit after destroy()
         * sent SIGHUP. After this the session escalates to SIGKILL and the
         * scratch tree is released. Kept short so a stop remains responsive
         * while still giving the shell a chance to flush history/state.
         */
        private const val TERMINAL_EXIT_GRACE_MS = 1_500L

        /**
         * SS-001: close-time component teardown. PRoot and an interactive
         * bash ignore SIGTERM, so the grace only gives plain jobs (and any
         * trap that does honour TERM) a moment before the bounded SIGKILL.
         */
        private const val PTY_CLOSE_GRACE_MS = 250L
        private const val PTY_CLOSE_HARD_LIMIT_MS = 2_000L

        // ── Declared first boot (issue #3, 2026-09-03) ──────────────────────

        /** Rootfs-relative directory holding Linexa's first-boot markers. */
        const val FIRST_BOOT_MARKER_DIR = ".linexa"

        /** The completion marker inside [FIRST_BOOT_MARKER_DIR]. */
        const val FIRST_BOOT_MARKER_FILE = "first-boot.done"

        /** The bounded-attempt counter inside [FIRST_BOOT_MARKER_DIR]. */
        const val FIRST_BOOT_ATTEMPTS_FILE = "first-boot.attempts"

        /**
         *  (2026-08-25 audit): debconf frontend for the ONE-SHOT exec
         * bridge only — layered in [execInternal], never in the base launch
         * env (interactive terminal sessions keep full debconf
         * interactivity). The bridge has no TTY and an unwritable stdin, so
         * a prompt could never be answered; noninteractive takes documented
         * defaults instead of stalling to the operation timeout.
         */
        val NONINTERACTIVE_EXEC_ENV: Map<String, String> =
            mapOf("DEBIAN_FRONTEND" to "noninteractive")

        /** Bounded time for the one-time seccomp probe launch. */
        private const val PROBE_TIMEOUT_SECONDS = 30L

        /** grace period for a daemon's PRoot host to exit on SIGTERM before SIGKILL. */
        private const val DAEMON_STOP_GRACE_MS = 2_000L

        /** verification window after SIGKILL for a stopped daemon tree. */
        private const val DAEMON_STOP_HARD_LIMIT_MS = 3_000L

        /** post-SIGTERM grace for a timed-out exec's process tree. */
        private const val EXEC_TIMEOUT_STOP_GRACE_MS = 1_000L

        /** post-SIGKILL verification window for a timed-out exec tree. */
        private const val EXEC_TIMEOUT_STOP_HARD_LIMIT_MS = 3_000L

        /**
         * how often the one-shot wait loop re-checks the operation's
         * cooperative cancel flag. Bounds cancellation latency without a busy
         * spin; process exit is still observed by the same `waitFor` slice.
         */
        private const val CANCEL_POLL_MS = 100L

        /** sweep debug lines truncate a candidate's argv to this. */
        private const val CMDLINE_LOG_LIMIT = 200

        /**
         * Finding 031: largest stdin payload a one-shot exec accepts. Kept
         * comfortably below the kernel pipe buffer so the write before
         * `waitFor` cannot block past the exec timeout.
         */
        private const val MAX_EXEC_STDIN_CHARS = 4096

    }

    /** a live guest daemon and the scratch scope it owns.
     *
     *  supervision: [stopping] distinguishes an intentional stop
     * (stopDaemon / idempotent restart / workspace teardown) from an
     * unexpected daemon death — the exit watcher only reports the latter.
     * An [java.util.concurrent.atomic.AtomicBoolean] because the watcher
     * thread and the stopping caller race on opposite sides of process exit.
     */
    private data class ManagedDaemon(
        val workspaceId: String,
        val name: String,
        val process: Process,
        val scope: String,
        val stopping: java.util.concurrent.atomic.AtomicBoolean = java.util.concurrent.atomic.AtomicBoolean(false),
        /** Rootfs path of the workspace this daemon runs in — diagnostic context for containment logs. */
        val rootfsPath: String = "",
        /**
         * Host identity captured immediately after launch (pid + `/proc` start
         * time + process group). Termination is scoped to this identity's
         * process tree, so a same-workspace terminal can never be caught by a
         * daemon stop and PID reuse can never target a stranger.
         */
        val identity: ProcessIdentity? = null,
        /**  component slot owning identity/scope/cleanup confirmation. */
        val slot: ComponentSlot
    )

    /** Result of a bounded one-shot launch. */
    private data class ProcessResult(
        val exitCode: Int,
        val output: String,
        /** distinguishes a stop from an ordinary non-zero exit. */
        val outcome: CommandOutcome = CommandOutcome.COMPLETED
    )
}

/**
 * shellQuote for the diagnostics "shell-copyable" echo. The
 * real runner passes [ProcessBuilder] argv directly (no shell); this
 * only helps a human paste the exact same invocation into a shell.
 */
private fun shellQuote(s: String): String = "'" + s.replace("'", "'\\''") + "'"

/**
 * verbose file-metadata fingerprint for one pipeline path.
 * Reports every view the audit needs (original/absolute/canonical/
 * normalized, existence, kind, permission bits, and the symlink
 * target) without ever throwing — a metadata failure becomes a field,
 * not a crash.
 */
private fun fingerprintPath(label: String, file: File): String {
    val type = when {
        file.isDirectory -> "dir"
        file.isFile -> "file"
        else -> "-"
    }
    val symlinkTarget = try {
        java.nio.file.Files.readSymbolicLink(file.toPath()).toString()
    } catch (_: Exception) {
        ""
    }
    val canonical = try { file.canonicalPath } catch (_: Exception) { "<error>" }
    val normalized = try { file.normalize().path } catch (_: Exception) { "<error>" }
    val sym = if (symlinkTarget.isEmpty()) "<not-symlink>" else symlinkTarget
    return "  $label: path=${file.path} abs=${file.absolutePath} canonical=$canonical normalized=$normalized exists=${file.exists()} type=$type readable=${file.canRead()} writable=${file.canWrite()} executable=${file.canExecute()} symlinkTarget=$sym"
}
