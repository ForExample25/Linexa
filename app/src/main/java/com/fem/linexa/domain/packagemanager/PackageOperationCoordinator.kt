package com.fem.linexa.domain.packagemanager

import com.fem.linexa.core.logging.Logger
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex

/**
 * The ONE package-operation queue (issue #2, 2026-09-03 rework;
 * canonical-rootfs extension).
 *
 * ## Identity
 *
 * The queue used to be keyed by `workspaceId`. keys it by the
 * **canonical rootfs path** ([RootfsOperationIdentity]) because the package
 * manager mutates a directory, not a UI row. Two workspace IDs that resolve
 * to the same real rootfs now serialize; two genuinely independent rootfs
 * directories still run concurrently.
 *
 * ## Layers
 *
 *  - [runExclusive] is the compatibility entry point: in-process mutex only,
 *  exactly the pre- semantics.
 *  - [runExclusiveControlled] adds operation identity, cancellation, and an
 *    optional cross-process [RootfsPackageLock]. It is what the runtime uses.
 *
 * The cross-process lock is acquired **after** the in-process mutex. That
 * ordering is deliberate: queued in-process callers stay visible to the UI
 * (WAITING), and only the elected owner can contend for the rootfs lock
 * (ACQUIRING_LOCK). Both are leaves: nothing holds either while taking an
 * integrity lock.
 *
 * ## Cancellation
 *
 * [PackageOperationControl] is the handle. A waiting operation is cancelled
 * before it starts; a running operation is signalled and the runtime's
 * process wait terminates the recorded process tree. This class never kills a
 * process by name and never deletes a native package-manager lock.
 *
 * ## Restart
 *
 * The queue is in-process state; a restart drops it by design. The durable
 * record is the package-operation journal (`PackageOperationJournal`), which
 * reconciliation consumes on the next start/operation.
 *
 * Pure coroutines + JDK, no Android imports, so the serialization behavior is
 * unit-testable on the JVM.
 */
@Singleton
class PackageOperationCoordinator @Inject constructor() {

    /** One rootfs scope's queue state, published for UI + diagnostics. */
    data class Snapshot(
        val workspaceId: String,
        /** [PackageOperationClassifier.shortLabel] of the running command, or null when idle. */
        val activeCommand: String? = null,
        val activeOperationId: String? = null,
        val activeState: PackageOperationState? = null,
        val activeSinceElapsedMs: Long? = null,
        val waiting: Int = 0,
        val waitingOperationIds: List<String> = emptyList(),
        val completedOk: Long = 0,
        val completedFailed: Long = 0
    ) {
        val isBusy: Boolean get() = activeCommand != null
    }

    /** Result of [runExclusiveControlled]. */
    sealed interface ControlledResult<out T> {
        data class Completed<T>(val value: T, val control: PackageOperationControl) : ControlledResult<T>
        data class Cancelled(val control: PackageOperationControl) : ControlledResult<Nothing>
        data class LockFailed(val control: PackageOperationControl, val reason: String) : ControlledResult<Nothing>
        data class Rejected(val control: PackageOperationControl?, val reason: String) : ControlledResult<Nothing>
        data class Failed(val control: PackageOperationControl, val error: Throwable) : ControlledResult<Nothing>
    }

    private val locks = ConcurrentHashMap<String, Mutex>()
    private val snapshots = ConcurrentHashMap<String, MutableStateFlow<Snapshot>>()
    private val scopeWorkspaceId = ConcurrentHashMap<String, String>()
    private val active = ConcurrentHashMap<String, PackageOperationControl>()
    private val waiting = ConcurrentHashMap<String, ConcurrentHashMap<String, PackageOperationControl>>()
    private val pending = ConcurrentHashMap<String, PackageOperationControl>()
    private val byId = ConcurrentHashMap<String, PackageOperationControl>()
    private val ownerSince = ConcurrentHashMap<String, Long>()
    private val ownerWatchers = ConcurrentHashMap<String, kotlinx.coroutines.Job>()

    private val watchScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** Monotonic clock source — JDK-only so JVM unit tests run this class as-is. */
    internal var clock: () -> Long = { System.nanoTime() / 1_000_000L }

    /** Poll interval for mutex acquisition; tests can shorten it. */
    internal var waitPollMs: Long = WAIT_POLL_MS

    /**
     * bounded wait for the cross-process rootfs lock. Tests shorten
     * it to exercise LockFailed deterministically; production keeps the
     * operation-length default.
     */
    internal var packageLockWaitMs: Long = RootfsPackageLock.DEFAULT_WAIT_MS
    internal var packageLockPollMs: Long = RootfsPackageLock.DEFAULT_POLL_MS

    /**
     * Registers an operation before the UI launches its provider. This is
     * what makes an early cancel (before the runtime is reached) effective.
     */
    fun registerPending(
        operationId: String,
        workspaceId: String,
        command: String
    ): PackageOperationControl {
        val label = PackageOperationClassifier.shortLabel(command)
        val created = PackageOperationControl(operationId, workspaceId, label)
        val existing = byId.putIfAbsent(operationId, created)
        if (existing != null) return existing
        pending[operationId] = created
        return created
    }

    /**
     * Requests cancellation by operation id. Works for a pending, waiting,
     * acquiring, or running operation; a terminal operation is a no-op.
     */
    fun cancelOperation(operationId: String): Boolean {
        val control = byId[operationId] ?: pending[operationId] ?: return false
        val accepted = control.requestCancel()
        if (accepted) {
            Logger.i(TAG, "package operation $operationId cancel requested (${control.state.value})")
        }
        return accepted
    }

    /** Drops the operation from the in-process maps after its owner is done. */
    fun forgetOperation(operationId: String) {
        val control = byId.remove(operationId)
        pending.remove(operationId)
        if (control != null && control.state.value.isActive) {
            control.finish(PackageOperationOutcome.CANCELLED)
        }
    }

    /**
     * Runs [block] as the exclusive package operation of [scopeKey].
     *
     * Compatibility overload: no cross-process lock, no cancellation handle,
     * and a generated operation id. It preserves the exact pre-
     * contract for existing callers and tests.
     */
    suspend fun <T> runExclusive(
        scopeKey: String,
        command: String,
        block: suspend () -> T
    ): T {
        val result = runExclusiveControlled(
            workspaceId = scopeKey,
            scopeKey = scopeKey,
            operationId = "local-${UUID.randomUUID()}",
            command = command,
            lockFile = null
        ) { block() }
        return when (result) {
            is ControlledResult.Completed -> result.value
            is ControlledResult.Failed -> throw result.error
            is ControlledResult.Cancelled -> throw CancellationException(
                "package operation ${result.control.operationId} was cancelled"
            )
            is ControlledResult.LockFailed -> throw IllegalStateException(result.reason)
            is ControlledResult.Rejected -> throw IllegalStateException(result.reason)
        }
    }

    /**
     * The entry point. [scopeKey] is the canonical rootfs path;
     * [workspaceId] is retained for diagnostics and journal facts.
     */
    suspend fun <T> runExclusiveControlled(
        workspaceId: String,
        scopeKey: String,
        operationId: String,
        command: String,
        lockFile: File?,
        block: suspend (PackageOperationControl) -> T
    ): ControlledResult<T> {
        val label = PackageOperationClassifier.shortLabel(command)
        val existing = byId[operationId]
        if (existing != null && existing.state.value.isActive &&
            existing.rootfsKey.isNotEmpty() && existing.rootfsKey != scopeKey
        ) {
            return ControlledResult.Rejected(
                existing,
                "operation $operationId is already active for another rootfs"
            )
        }
        val control = existing ?: pending.remove(operationId)
            ?: PackageOperationControl(operationId, workspaceId, label)
        if (control.rootfsKey.isEmpty()) control.rootfsKey = scopeKey
        byId[operationId] = control
        pending.remove(operationId)
        scopeWorkspaceId[scopeKey] = workspaceId

        if (control.isCancelRequested) {
            control.finish(PackageOperationOutcome.CANCELLED)
            byId.remove(operationId, control)
            return ControlledResult.Cancelled(control)
        }

        addWaiter(scopeKey, control)
        publish(scopeKey)
        val mutex = lockFor(scopeKey)
        try {
            while (!mutex.tryLock()) {
                if (control.isCancelRequested) {
                    control.finish(PackageOperationOutcome.CANCELLED)
                    byId.remove(operationId, control)
                    return ControlledResult.Cancelled(control)
                }
                delay(waitPollMs)
            }
        } catch (e: CancellationException) {
            control.finish(PackageOperationOutcome.CANCELLED)
            byId.remove(operationId, control)
            throw e
        } finally {
            removeWaiter(scopeKey, control)
            publish(scopeKey)
        }

        var packageLock: RootfsPackageLock? = null
        try {
            if (control.isCancelRequested) {
                control.finish(PackageOperationOutcome.CANCELLED)
                return ControlledResult.Cancelled(control)
            }
            control.markAcquiringLock()
            active[scopeKey] = control
            publish(scopeKey)

            if (lockFile != null) {
                val candidate = RootfsPackageLock(lockFile)
                when (candidate.acquireBounded(
                    timeoutMs = packageLockWaitMs,
                    pollMs = packageLockPollMs,
                    isCancelled = control::isCancelRequested
                )) {
                    RootfsPackageLock.AcquireResult.ACQUIRED -> {
                        packageLock = candidate
                        candidate.writeOwner(ownerMetadata(control, scopeKey))
                    }
                    RootfsPackageLock.AcquireResult.CANCELLED -> {
                        candidate.close()
                        control.finish(PackageOperationOutcome.CANCELLED)
                        return ControlledResult.Cancelled(control)
                    }
                    RootfsPackageLock.AcquireResult.TIMEOUT,
                    RootfsPackageLock.AcquireResult.ERROR -> {
                        candidate.close()
                        control.finish(PackageOperationOutcome.FAILED)
                        return ControlledResult.LockFailed(
                            control,
                            "another Linexa package operation holds this rootfs (bounded wait expired)"
                        )
                    }
                }
            }

            if (control.isCancelRequested) {
                control.finish(PackageOperationOutcome.CANCELLED)
                return ControlledResult.Cancelled(control)
            }

            control.markRunning()
            val startedAt = clock()
            ownerSince[scopeKey] = startedAt
            watchActive(scopeKey, startedAt)
            publish(scopeKey)

            val value = try {
                block(control)
            } catch (e: CancellationException) {
                control.finish(PackageOperationOutcome.CANCELLED)
                throw e
            } catch (e: Throwable) {
                control.finish(PackageOperationOutcome.FAILED)
                return ControlledResult.Failed(control, e)
            }

            if (control.outcome == null) {
                control.finish(
                    if (control.isCancelRequested) PackageOperationOutcome.CANCELLED
                    else PackageOperationOutcome.COMPLETED
                )
            }
            return ControlledResult.Completed(value, control)
        } finally {
            packageLock?.close()
            ownerSince.remove(scopeKey)
            ownerWatchers.remove(scopeKey)?.cancel()
            active.remove(scopeKey, control)
            byId.remove(operationId, control)
            publish(scopeKey)
            mutex.unlock()
        }
    }

    /** The scope's queue snapshot as a cold-start-safe [StateFlow]. */
    fun snapshotOf(scopeKey: String): StateFlow<Snapshot> = states(scopeKey).asStateFlow()

    /** Current snapshot value without installing a flow (diagnostics path). */
    fun currentOf(scopeKey: String): Snapshot = states(scopeKey).value

    fun lockFor(scopeKey: String): Mutex = locks.computeIfAbsent(scopeKey) { Mutex() }

    /**
     * Cold-start-safe flow for one scope. Installing a flow is also what
     * registers the scope's workspace id for diagnostics before an operation
     * has published its first snapshot.
     */
    private fun states(scopeKey: String): MutableStateFlow<Snapshot> =
        snapshots.computeIfAbsent(scopeKey) {
            MutableStateFlow(Snapshot(workspaceId = scopeWorkspaceId[scopeKey] ?: scopeKey))
        }

    private fun addWaiter(scopeKey: String, control: PackageOperationControl) {
        waiting.computeIfAbsent(scopeKey) { ConcurrentHashMap() }[control.operationId] = control
    }

    private fun removeWaiter(scopeKey: String, control: PackageOperationControl) {
        waiting[scopeKey]?.remove(control.operationId)
    }

    private fun publish(scopeKey: String) {
        val workspaceId = scopeWorkspaceId[scopeKey] ?: scopeKey
        val activeControl = active[scopeKey]
        val waiterMap = waiting[scopeKey]
        val since = ownerSince[scopeKey]
        states(scopeKey).value = Snapshot(
            workspaceId = workspaceId,
            activeCommand = activeControl?.commandLabel,
            activeOperationId = activeControl?.operationId,
            activeState = activeControl?.state?.value,
            activeSinceElapsedMs = since?.let { clock() - it },
            waiting = waiterMap?.size ?: 0,
            waitingOperationIds = waiterMap?.keys?.toList().orEmpty()
        )
    }

    /**
     * Starts the elapsed-time ticker for the active owner (kept out of the
     * hot path: one coroutine per BUSY scope, cancelled on release).
     */
    private fun watchActive(scopeKey: String, startedAt: Long) {
        val job = watchScope.launch {
            while (true) {
                delay(SNAPSHOT_TICK_MS)
                if (ownerSince[scopeKey] == null) break
                publish(scopeKey)
            }
        }
        ownerWatchers[scopeKey]?.cancel()
        ownerWatchers[scopeKey] = job
    }

    private fun ownerMetadata(control: PackageOperationControl, scopeKey: String): String =
        buildString {
            append("operationId=").append(control.operationId).append('\n')
            append("workspaceId=").append(control.workspaceId).append('\n')
            append("rootfs=").append(scopeKey).append('\n')
            append("command=").append(control.commandLabel).append('\n')
            append("startedAt=").append(System.currentTimeMillis()).append('\n')
        }

    companion object {
        private const val TAG = "PkgOpQueue"

        /** Wait/hold duration at which diagnostics are logged. */
        const val CONTENDED_LOG_MS = 10_000L

        /** Snapshot elapsed-time tick while an owner is active. */
        const val SNAPSHOT_TICK_MS = 1_000L

        /** In-process mutex poll while waiting (cancellable, no busy spin). */
        internal const val WAIT_POLL_MS = 25L
    }
}
