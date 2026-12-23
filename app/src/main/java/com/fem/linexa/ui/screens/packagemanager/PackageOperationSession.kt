package com.fem.linexa.ui.screens.packagemanager

import com.fem.linexa.core.logging.Logger
import com.fem.linexa.domain.packagemanager.OperationEvent
import com.fem.linexa.domain.packagemanager.PackageLockDiagnostics
import com.fem.linexa.domain.packagemanager.PackageOperation
import com.fem.linexa.domain.packagemanager.PackageOperationContext
import com.fem.linexa.domain.packagemanager.PackageOperationControl
import com.fem.linexa.domain.packagemanager.PackageOperationCoordinator
import com.fem.linexa.domain.packagemanager.PackageOperationState
import com.fem.linexa.domain.process.OperationRegistry
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * the package operation the user started from a screen, kept
 * OUTSIDE that screen's `ViewModel`.
 *
 * Before this class the operation flow was collected by `viewModelScope`.
 * Closing the Package Manager screen (or any ViewModel clear) cancelled that
 * coroutine while the guest package manager was still running: the runtime
 * process was not stopped, but the collector disappeared, so the operation
 * lost its UI state and the coordinator could observe the cancelled coroutine
 * rather than the real command result. Package operations must survive
 * navigation; only an explicit Cancel, the operation timeout, process death,
 * or the package manager exiting may end one.
 *
 * This is a process-wide singleton with its own [SupervisorJob]. It owns the
 * operation id, registers it with [PackageOperationCoordinator] before the
 * first guest command, and publishes one [Snapshot] per workspace. It never
 * kills a process itself: [cancel] delegates to the coordinator's cooperative
 * handle.
 *
 * ## One slot per workspace, not one slot per process
 *
 * The session used to keep a single process-wide slot. That made an operation
 * in workspace A silently refuse a start in workspace B, even though the two
 * rootfs are independent and the coordinator would run them concurrently.
 * [stateFor] and [start] are therefore keyed by workspace; two workspaces can
 * have active operations at the same time. If two workspace IDs alias the
 * same canonical rootfs, the coordinator still serializes them and the second
 * operation shows WAITING — the lock, not the session, decides.
 */
@Singleton
class PackageOperationSession @Inject constructor(
    private val coordinator: PackageOperationCoordinator,
    /**
     * Process-wide visibility. The package queue remains the execution owner;
     * this only mirrors its real state into the Activity Process Manager so a
     * running apt/dpkg operation stays observable after the screen closes.
     */
    private val operations: OperationRegistry
) {

    /** One operation as a screen renders it. */
    data class Snapshot(
        val operationId: String,
        val workspaceId: String,
        val operation: PackageOperation,
        val packageName: String?,
        val output: String,
        val status: OperationStatus,
        val lockContention: PackageLockDiagnostics.Holder? = null
    )

    /** Emitted once when an operation reaches a successful terminal state. */
    data class Completion(
        val operationId: String,
        val workspaceId: String,
        val operation: PackageOperation
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** Per-workspace latest operation; independent workspaces never share a slot. */
    private val states = ConcurrentHashMap<String, MutableStateFlow<Snapshot?>>()

    /**
     * Compatibility projection: the most recently started operation. Existing
     * single-operation callers can keep observing this; screens use
     * [stateFor] so two workspaces never overwrite each other's panel.
     */
    private val _state = MutableStateFlow<Snapshot?>(null)
    val state: StateFlow<Snapshot?> = _state.asStateFlow()

    private val _completions = MutableSharedFlow<Completion>(
        replay = 1,
        extraBufferCapacity = 8
    )
    val completions: SharedFlow<Completion> = _completions.asSharedFlow()

    private val workspaceByOperation = ConcurrentHashMap<String, String>()

    /** Registry owner token per operation, so a stale operation cannot release a newer one. */
    private val registryTokens = ConcurrentHashMap<String, String>()

    /** Last active-state registry mirror per operation (throttles per-line progress). */
    private val lastRegistrySyncAt = ConcurrentHashMap<String, Long>()

    /** Serializes start/cancel/dismiss against the state machine. */
    private val gate = Any()

    /** The latest operation for [workspaceId], or null when it has none. */
    fun stateFor(workspaceId: String): StateFlow<Snapshot?> =
        states.computeIfAbsent(workspaceId) { MutableStateFlow(null) }.asStateFlow()

    /**
     * Starts [operation] for [workspaceId] and returns its id, or `null` when
     * that workspace already has an active operation. Another workspace is
     * never refused. The provider flow is created lazily inside the session's
     * scope, so nothing about its lifetime is tied to the caller's ViewModel.
     */
    fun start(
        workspaceId: String,
        operation: PackageOperation,
        packageName: String?,
        commandLabel: String,
        flowFactory: suspend () -> Flow<OperationEvent>
    ): String? = synchronized(gate) {
        val workspaceState = states.computeIfAbsent(workspaceId) { MutableStateFlow(null) }
        val current = workspaceState.value
        if (current != null && current.status.isActive) return null

        val operationId = "ui-${UUID.randomUUID()}"
        val registryToken = UUID.randomUUID().toString()
        registryTokens[operationId] = registryToken
        operations.claim(
            OperationRegistry.OperationSpec(
                id = operationId,
                ownerToken = registryToken,
                type = registryType(operation),
                policy = OperationRegistry.Policy.SERIALIZED_PER_WORKSPACE,
                title = commandLabel,
                description = "Package manager operation",
                workspaceId = workspaceId,
                phase = OperationRegistry.Phase.QUEUED,
                cancellable = true
            )
        )
        operations.registerCancelHandler(operationId, registryToken) {
            cancel(operationId)
        }
        val control = coordinator.registerPending(operationId, workspaceId, commandLabel)
        val snapshot = Snapshot(
            operationId = operationId,
            workspaceId = workspaceId,
            operation = operation,
            packageName = packageName,
            output = "",
            status = OperationStatus.WAITING
        )
        workspaceState.value = snapshot
        _state.value = snapshot
        workspaceByOperation[operationId] = workspaceId
        syncRegistry(snapshot)
        scope.launch(PackageOperationContext(operationId)) {
            val statusJob = launch { observeControl(workspaceId, operationId, control) }
            try {
                flowFactory().collect { event ->
                    onEvent(workspaceId, operationId, operation, event)
                }
            } catch (e: CancellationException) {
                // Only the session itself cancels this job (a replacement or
                // process shutdown); an operation cancel is a control flag,
                // never a coroutine cancel.
                throw e
            } catch (e: Exception) {
                Logger.e(TAG, "package operation $operationId failed", e)
                update(workspaceId, operationId) {
                    it.copy(
                        status = OperationStatus.FAILED,
                        output = e.message.orEmpty()
                    )
                }
            } finally {
                statusJob.cancel()
                workspaceByOperation.remove(operationId)
            }
        }
        operationId
    }

    /**
     * Requests a cooperative cancel. Returns false when the operation already
     * settled or the id is unknown.
     */
    fun cancel(operationId: String): Boolean {
        val workspaceId = workspaceByOperation[operationId] ?: workspaceOf(operationId)
            ?: return false
        val accepted = coordinator.cancelOperation(operationId)
        if (accepted) {
            update(workspaceId, operationId) {
                it.copy(status = OperationStatus.CANCELLING)
            }
        }
        return accepted
    }

    /** Clears a settled operation. An active operation cannot be dismissed. */
    fun dismiss(operationId: String) {
        synchronized(gate) {
            val workspaceId = workspaceByOperation[operationId] ?: workspaceOf(operationId)
                ?: return
            val flow = states[workspaceId] ?: return
            val current = flow.value ?: return
            if (current.operationId != operationId || current.status.isActive) return
            flow.value = null
            if (_state.value?.operationId == operationId) _state.value = null
            workspaceByOperation.remove(operationId)
            lastRegistrySyncAt.remove(operationId)
            coordinator.forgetOperation(operationId)
        }
    }

    /** The active operation for [workspaceId], or null. */
    fun activeFor(workspaceId: String): Snapshot? =
        states[workspaceId]?.value?.takeIf { it.status.isActive }

    private suspend fun observeControl(
        workspaceId: String,
        operationId: String,
        control: PackageOperationControl
    ) {
        control.state.collect { state ->
            val mapped = statusOf(state) ?: return@collect
            update(workspaceId, operationId) { current ->
                // The provider's terminal event is authoritative and carries
                // the full output. A control emission — including its initial
                // WAITING replay — must never downgrade a settled row.
                if (!current.status.isActive) current else current.copy(status = mapped)
            }
        }
    }

    private fun onEvent(
        workspaceId: String,
        operationId: String,
        operation: PackageOperation,
        event: OperationEvent
    ) {
        when (event) {
            is OperationEvent.Progress -> {
                if (event.outputTail.isEmpty()) return
                update(workspaceId, operationId, throttleRegistry = true) { current ->
                    if (!current.status.isActive) return@update current
                    current.copy(
                        output = appendBoundedTail(current.output, event.outputTail, MAX_OUTPUT_CHARS)
                    )
                }
            }
            is OperationEvent.Success -> {
                update(workspaceId, operationId) {
                    it.copy(
                        status = OperationStatus.SUCCESS,
                        output = event.output.takeLast(MAX_OUTPUT_CHARS)
                    )
                }
                _completions.tryEmit(
                    Completion(operationId, workspaceId, operation)
                )
            }
            is OperationEvent.Failure -> update(workspaceId, operationId) {
                it.copy(
                    status = OperationStatus.FAILED,
                    output = event.output.takeLast(MAX_OUTPUT_CHARS),
                    // Finding 021: name the holder when apt/dpkg did; never
                    // kill it. Same diagnostic the pre- panel used.
                    lockContention = PackageLockDiagnostics.detect(event.output)
                )
            }
            is OperationEvent.Cancelled -> update(workspaceId, operationId) {
                it.copy(
                    status = OperationStatus.CANCELLED,
                    output = event.output.takeLast(MAX_OUTPUT_CHARS)
                )
            }
            is OperationEvent.TimedOut -> update(workspaceId, operationId) {
                it.copy(
                    status = OperationStatus.TIMED_OUT,
                    output = event.output.takeLast(MAX_OUTPUT_CHARS)
                )
            }
        }
    }

    private fun update(
        workspaceId: String,
        operationId: String,
        throttleRegistry: Boolean = false,
        transform: (Snapshot) -> Snapshot
    ) {
        val flow = states[workspaceId] ?: return
        val before = flow.value
        flow.update { current ->
            if (current == null || current.operationId != operationId) current
            else transform(current)
        }
        val updated = flow.value
        if (updated != null && _state.value?.operationId == operationId) {
            _state.value = updated
        }
        if (updated != null) {
            val shouldSync = !throttleRegistry ||
                updated.status != before?.status ||
                !updated.status.isActive ||
                registrySyncDue(updated.operationId)
            if (shouldSync) syncRegistry(updated)
        }
    }

    private fun registrySyncDue(operationId: String): Boolean {
        val now = System.nanoTime() / 1_000_000L
        val last = lastRegistrySyncAt[operationId] ?: 0L
        if (last != 0L && now - last < REGISTRY_SYNC_INTERVAL_MS) return false
        lastRegistrySyncAt[operationId] = now
        return true
    }

    /**
     * Mirrors the session's real state into [OperationRegistry]. Terminal
     * transitions release the package operation's registry entry into bounded
     * history; the coordinator queue remains the execution owner throughout.
     */
    private fun syncRegistry(snapshot: Snapshot) {
        val token = registryTokens[snapshot.operationId] ?: return
        if (snapshot.status.isActive) {
            operations.publish(
                id = snapshot.operationId,
                ownerToken = token,
                state = when (snapshot.status) {
                    OperationStatus.WAITING,
                    OperationStatus.ACQUIRING_LOCK -> OperationRegistry.State.QUEUED
                    OperationStatus.RUNNING -> OperationRegistry.State.RUNNING
                    OperationStatus.CANCELLING -> OperationRegistry.State.CANCELLING
                    else -> OperationRegistry.State.RUNNING
                },
                phase = phaseOf(snapshot.operation),
                currentActivity = snapshot.packageName,
                cancellable = snapshot.status != OperationStatus.CANCELLING,
                outputTail = snapshot.output
            )
        } else {
            operations.finish(
                snapshot.operationId,
                token,
                when (snapshot.status) {
                    OperationStatus.SUCCESS -> OperationRegistry.State.COMPLETED
                    OperationStatus.CANCELLED -> OperationRegistry.State.CANCELLED
                    else -> OperationRegistry.State.FAILED
                },
                error = when (snapshot.status) {
                    OperationStatus.FAILED -> snapshot.lockContention?.let { holder ->
                        "Package lock held by ${holder.process ?: "another process"}" +
                            (holder.pid?.let { " (pid $it)" } ?: "")
                    } ?: snapshot.output.takeIf { it.isNotBlank() }
                    OperationStatus.TIMED_OUT -> "Operation timed out"
                    else -> null
                }
            )
            registryTokens.remove(snapshot.operationId)
            lastRegistrySyncAt.remove(snapshot.operationId)
        }
    }

    private fun phaseOf(operation: PackageOperation): OperationRegistry.Phase = when (operation) {
        PackageOperation.INSTALL -> OperationRegistry.Phase.INSTALLING
        PackageOperation.REMOVE -> OperationRegistry.Phase.REMOVING
        PackageOperation.UPDATE -> OperationRegistry.Phase.INSTALLING
        PackageOperation.UPGRADE -> OperationRegistry.Phase.UPGRADING
        PackageOperation.REFRESH -> OperationRegistry.Phase.REFRESHING
    }

    private fun registryType(operation: PackageOperation): OperationRegistry.Type = when (operation) {
        PackageOperation.INSTALL -> OperationRegistry.Type.PACKAGE_INSTALL
        PackageOperation.REMOVE -> OperationRegistry.Type.PACKAGE_REMOVE
        PackageOperation.UPDATE -> OperationRegistry.Type.PACKAGE_UPDATE
        PackageOperation.UPGRADE -> OperationRegistry.Type.PACKAGE_UPGRADE
        PackageOperation.REFRESH -> OperationRegistry.Type.PACKAGE_REFRESH
    }

    private fun workspaceOf(operationId: String): String? {
        for ((workspaceId, flow) in states) {
            if (flow.value?.operationId == operationId) return workspaceId
        }
        return null
    }

    private fun statusOf(state: PackageOperationState): OperationStatus? = when (state) {
        PackageOperationState.WAITING -> OperationStatus.WAITING
        PackageOperationState.ACQUIRING_LOCK -> OperationStatus.ACQUIRING_LOCK
        PackageOperationState.RUNNING -> OperationStatus.RUNNING
        PackageOperationState.CANCELLING -> OperationStatus.CANCELLING
        PackageOperationState.COMPLETED -> OperationStatus.SUCCESS
        PackageOperationState.FAILED -> OperationStatus.FAILED
        PackageOperationState.CANCELLED -> OperationStatus.CANCELLED
        PackageOperationState.TIMED_OUT -> OperationStatus.TIMED_OUT
        PackageOperationState.INTERRUPTED -> OperationStatus.FAILED
    }

    private companion object {
        private const val TAG = "PkgOperationSession"
        private const val MAX_OUTPUT_CHARS = 12_000

        /**
         * Upper bound on how often the process-wide OperationRegistry mirror
         * is republished from a stream of per-line progress events. Terminal
         * transitions and status changes are never throttled.
         */
        private const val REGISTRY_SYNC_INTERVAL_MS = 250L
    }
}

/**
 * Append [addition] to [current] as a new line and keep the last [limit]
 * characters — the exact semantics of
 * `(current + "\n" + addition).takeLast(limit)` without building the
 * oversized intermediate string on every output line.
 */
internal fun appendBoundedTail(current: String, addition: String, limit: Int): String {
    if (limit <= 0) return ""
    if (current.isEmpty()) return addition.takeLast(limit)
    if (addition.isEmpty()) return current.takeLast(limit)
    if (addition.length >= limit) return addition.takeLast(limit)
    val tailLength = addition.length + 1 // newline + addition
    val keepFromCurrent = limit - tailLength
    val head = if (current.length > keepFromCurrent) {
        current.takeLast(keepFromCurrent)
    } else {
        current
    }
    return buildString(head.length + tailLength) {
        append(head)
        append('\n')
        append(addition)
    }
}
