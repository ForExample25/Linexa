package com.fem.linexa.domain.packagemanager

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** the lifecycle of one Linexa-initiated package operation. */
enum class PackageOperationState {
    WAITING,
    ACQUIRING_LOCK,
    RUNNING,
    CANCELLING,
    COMPLETED,
    FAILED,
    CANCELLED,
    TIMED_OUT,
    INTERRUPTED;

    val isActive: Boolean
        get() = this == WAITING || this == ACQUIRING_LOCK || this == RUNNING || this == CANCELLING

    val isTerminal: Boolean get() = !isActive
}

/** The terminal result the runtime records for a package operation. */
enum class PackageOperationOutcome {
    COMPLETED,
    FAILED,
    CANCELLED,
    TIMED_OUT,
    INTERRUPTED
}

/**
 * One operation's cancellation handle and observable state.
 *
 * Created either by the UI before it launches a provider
 * ([PackageOperationCoordinator.registerPending]) or by the coordinator when
 * a non-UI surface (shortcut, feature provisioner) starts an operation. The
 * same instance flows through the queue, the runtime's process wait and the
 * journal.
 *
 * Cancellation is cooperative: [requestCancel] flips a flag; the runtime's
 * process wait polls it and terminates the recorded process tree. Nothing
 * here signals a process by name.
 */
class PackageOperationControl(
    val operationId: String,
    val workspaceId: String,
    val commandLabel: String
) {

    /** Set by the runtime when the canonical rootfs is known. */
    @Volatile
    var rootfsKey: String = ""
        internal set

    private val _state = MutableStateFlow(PackageOperationState.WAITING)
    val state: StateFlow<PackageOperationState> = _state.asStateFlow()

    private val cancelRequested = AtomicBoolean(false)
    private val outcomeRef = AtomicReference<PackageOperationOutcome?>(null)

    val outcome: PackageOperationOutcome? get() = outcomeRef.get()
    val isCancelRequested: Boolean get() = cancelRequested.get()

    /**
     * Requests cancellation. Returns true when this call changed the state
     * from active to cancelling (or from waiting to cancelled by the queue);
     * false when the operation already reached a terminal state.
     */
    fun requestCancel(): Boolean {
        if (outcomeRef.get() != null) return false
        if (!cancelRequested.compareAndSet(false, true)) return true
        _state.update { current ->
            if (current.isActive) PackageOperationState.CANCELLING else current
        }
        return true
    }

    internal fun markAcquiringLock() {
        _state.update { current ->
            if (current == PackageOperationState.WAITING) {
                PackageOperationState.ACQUIRING_LOCK
            } else {
                current
            }
        }
    }

    internal fun markRunning() {
        _state.update { current ->
            // A cancel that arrived just before the process starts must not be
            // overwritten by RUNNING; the runtime checks the flag immediately.
            if (current == PackageOperationState.WAITING ||
                current == PackageOperationState.ACQUIRING_LOCK
            ) {
                if (cancelRequested.get()) PackageOperationState.CANCELLING
                else PackageOperationState.RUNNING
            } else {
                current
            }
        }
    }

    internal fun markCancelling() {
        _state.update { current ->
            if (current.isActive) PackageOperationState.CANCELLING else current
        }
    }

    /**
     * Records the terminal outcome exactly once. A duplicate finish is
     * ignored, so a late completion can never overwrite a cancellation.
     */
    internal fun finish(outcome: PackageOperationOutcome): Boolean {
        if (!outcomeRef.compareAndSet(null, outcome)) return false
        _state.value = when (outcome) {
            PackageOperationOutcome.COMPLETED -> PackageOperationState.COMPLETED
            PackageOperationOutcome.FAILED -> PackageOperationState.FAILED
            PackageOperationOutcome.CANCELLED -> PackageOperationState.CANCELLED
            PackageOperationOutcome.TIMED_OUT -> PackageOperationState.TIMED_OUT
            PackageOperationOutcome.INTERRUPTED -> PackageOperationState.INTERRUPTED
        }
        return true
    }
}
