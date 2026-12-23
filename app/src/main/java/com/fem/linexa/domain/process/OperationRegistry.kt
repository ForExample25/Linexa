package com.fem.linexa.domain.process

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Process-lifecycle model shared by every long-running Linexa operation.
 *
 * This is deliberately a small registry, not a workflow framework: it answers
 * three questions and nothing else.
 *
 *  1. Which long-running operations exist right now, with honest state?
 *  2. Which operation owns a mutually-exclusive resource slot (the RootFS
 *     workflow slot, a workspace's package queue)?
 *  3. May this caller mutate or release that operation?
 *
 * Ownership is a (operationId, ownerToken) pair. The id identifies the
 * *operation*; the token identifies the *actor* that reserved it. Every write
 * is token-checked, so a stale ViewModel, a cancelled service generation or a
 * late progress callback can never overwrite or release a newer operation.
 *
 * The registry is in-process state. It survives navigation and Activity
 * recreation (the singleton lives in the application container), but it is
 * rebuilt empty after process death. Durable recovery stays where it already
 * is: [com.fem.linexa.service.installer.InstallRecoveryManager],
 * [com.fem.linexa.service.rootfs.integrity.PackageOperationJournal] and the
 * download sidecar next to a partial archive.
 */
@Singleton
class OperationRegistry @Inject constructor() {

    /** What the operation is doing, independent of whether it is progressing. */
    enum class Type {
        ROOTFS_DOWNLOAD,
        ROOTFS_ANALYZE,
        ROOTFS_INSTALL,
        ROOTFS_IMPORT,
        PACKAGE_INSTALL,
        PACKAGE_REMOVE,
        PACKAGE_UPDATE,
        PACKAGE_UPGRADE,
        PACKAGE_REFRESH,
        APP_INSTALL,
        WORKSPACE_FEATURE
    }

    /**
     * The operation's navigation/execution policy. The policy is descriptive
     * metadata + the source of [OperationSnapshot.cancellable] defaults; the
     * actual enforcement remains in the owning component (the install screen's
     * BackHandler, the package queue, the download service).
     */
    enum class Policy {
        /** Must stay on its dedicated in-app screen; no background hand-off. */
        FOREGROUND_ONLY,
        /** May continue while the user navigates; hosted by a foreground service. */
        BACKGROUND_ALLOWED,
        /** Serialized against other mutations of the same workspace resource. */
        SERIALIZED_PER_WORKSPACE,
        /** A short atomic section that must not be interrupted. */
        NON_CANCELLABLE_CRITICAL
    }

    enum class State {
        QUEUED,
        RUNNING,
        PAUSED,
        CANCELLING,
        COMPLETED,
        FAILED,
        CANCELLED
    }

    enum class Phase {
        QUEUED,
        DOWNLOADING,
        ANALYZING,
        WAITING_CONFIRMATION,
        EXTRACTING,
        FIXING,
        FINALIZING,
        VERIFYING,
        INSTALLING,
        REMOVING,
        REFRESHING,
        UPGRADING,
        PROVISIONING,
        WAITING_FOR_LOCK
    }

    /**
     * An immutable observation of one operation. Every field is something the
     * UI can honestly render; nothing here is fabricated when the owner did not
     * report it (unknown totals stay null, unknown progress stays null).
     */
    data class OperationSnapshot(
        val id: String,
        val type: Type,
        val policy: Policy,
        val title: String,
        val description: String? = null,
        val workspaceId: String? = null,
        val workspaceName: String? = null,
        val phase: Phase = Phase.QUEUED,
        val state: State = State.QUEUED,
        val startedAtMillis: Long = 0L,
        val updatedAtMillis: Long = 0L,
        /** 0..1, null when the owner cannot measure a fraction honestly. */
        val progress: Float? = null,
        val bytesDone: Long? = null,
        val bytesTotal: Long? = null,
        /** Short, user-facing description of the current step. */
        val currentActivity: String? = null,
        val cancellable: Boolean = true,
        val background: Boolean = false,
        /** Terminal explanation; never a stack trace. */
        val error: String? = null,
        /** Terminal result summary (e.g. the created workspace id). */
        val result: String? = null,
        /** Bounded diagnostic tail. */
        val outputTail: String = ""
    ) {
        val isActive: Boolean
            get() = state == State.QUEUED || state == State.RUNNING ||
                state == State.PAUSED || state == State.CANCELLING

        val isTerminal: Boolean get() = !isActive
    }

    /** The caller's request to own [spec.id] / [spec.slot]. */
    data class OperationSpec(
        val id: String,
        val ownerToken: String,
        val type: Type,
        val policy: Policy,
        val title: String,
        val description: String? = null,
        val workspaceId: String? = null,
        val workspaceName: String? = null,
        /** Mutually-exclusive slot key (e.g. [ROOTFS_SLOT]); null = no slot. */
        val slot: String? = null,
        val phase: Phase = Phase.QUEUED,
        val cancellable: Boolean = policy != Policy.NON_CANCELLABLE_CRITICAL,
        val background: Boolean = policy == Policy.BACKGROUND_ALLOWED,
        val progress: Float? = null,
        val bytesDone: Long? = null,
        val bytesTotal: Long? = null,
        val currentActivity: String? = null
    )

    sealed interface Claim {
        /** This caller created the operation and now owns it. */
        data class Acquired(val operation: OperationSnapshot) : Claim

        /** The same operation id/token was already registered; observation only. */
        data class Existing(val operation: OperationSnapshot) : Claim

        /**
         * A different operation owns the requested slot. The request is
         * rejected — never queued — so the caller can show a stable busy state.
         */
        data class Busy(val active: OperationSnapshot) : Claim
    }

    private val lock = Any()

    private val operations = LinkedHashMap<String, OperationSnapshot>()
    private val ownerTokens = HashMap<String, String>()
    private val slots = HashMap<String, String>()
    private val cancelHandlers = HashMap<String, () -> Boolean>()

    private val _active = MutableStateFlow<List<OperationSnapshot>>(emptyList())
    /** Newest-first, bounded; terminal operations only. */
    val active: StateFlow<List<OperationSnapshot>> = _active.asStateFlow()

    private val _history = MutableStateFlow<List<OperationSnapshot>>(emptyList())
    val history: StateFlow<List<OperationSnapshot>> = _history.asStateFlow()

    /** Monotonic clock for elapsed-time display and deterministic tests. */
    internal var clock: () -> Long = { System.currentTimeMillis() }

    /**
     * Reserves [spec.slot] for [spec.id] when free. Atomic: concurrent calls
     * for the same slot cannot both succeed.
     */
    fun claim(spec: OperationSpec): Claim {
        return synchronized(lock) {
        val now = clock()
        val existing = operations[spec.id]
        if (existing != null) {
            if (ownerTokens[spec.id] == spec.ownerToken) {
                return Claim.Existing(existing)
            }
            // A duplicate id with a foreign token is a programming error, not a
            // queue request; reject it without disturbing the real owner.
            return Claim.Busy(existing)
        }
        spec.slot?.let { key ->
            val holderId = slots[key]
            val holder = holderId?.let { operations[it] }
            if (holder != null) return Claim.Busy(holder)
            // A stale slot whose operation disappeared must not wedge the app.
            if (holderId != null && holder == null) slots.remove(key)
        }

        val snapshot = OperationSnapshot(
            id = spec.id,
            type = spec.type,
            policy = spec.policy,
            title = spec.title,
            description = spec.description,
            workspaceId = spec.workspaceId,
            workspaceName = spec.workspaceName,
            phase = spec.phase,
            state = State.QUEUED,
            startedAtMillis = now,
            updatedAtMillis = now,
            progress = spec.progress,
            bytesDone = spec.bytesDone,
            bytesTotal = spec.bytesTotal,
            currentActivity = spec.currentActivity,
            cancellable = spec.cancellable,
            background = spec.background
        )
        operations[spec.id] = snapshot
        ownerTokens[spec.id] = spec.ownerToken
        spec.slot?.let { slots[it] = spec.id }
        publishActive()
        Claim.Acquired(snapshot)
        }
    }

    /**
     * Updates an operation only when [ownerToken] is the registered owner.
     * Returns false for a stale token, a finished operation or an unknown id.
     */
    fun update(
        id: String,
        ownerToken: String,
        transform: (OperationSnapshot) -> OperationSnapshot
    ): Boolean {
        return synchronized(lock) {
            if (ownerTokens[id] != ownerToken) return false
            val current = operations[id] ?: return false
            if (current.isTerminal) return false
            val next = transform(current).copy(
                id = id,
                startedAtMillis = current.startedAtMillis,
                updatedAtMillis = clock()
            )
            operations[id] = next
            publishActive()
            true
        }
    }

    /** Convenience for phase/state/progress-only updates. */
    fun publish(
        id: String,
        ownerToken: String,
        state: State? = null,
        phase: Phase? = null,
        progress: Float? = null,
        bytesDone: Long? = null,
        bytesTotal: Long? = null,
        currentActivity: String? = null,
        cancellable: Boolean? = null,
        outputTail: String? = null
    ): Boolean = update(id, ownerToken) { current ->
        current.copy(
            state = state ?: current.state,
            phase = phase ?: current.phase,
            // A null progress argument means "no update", not "clear": callers
            // without a measurable fraction keep the last real value.
            progress = progress ?: current.progress,
            bytesDone = bytesDone ?: current.bytesDone,
            bytesTotal = bytesTotal ?: current.bytesTotal,
            currentActivity = currentActivity ?: current.currentActivity,
            cancellable = cancellable ?: current.cancellable,
            outputTail = outputTail?.let { tail ->
                if (tail.length <= MAX_OUTPUT_CHARS) tail else tail.takeLast(MAX_OUTPUT_CHARS)
            } ?: current.outputTail
        )
    }

    /**
     * Atomically marks the operation terminal and releases its slot. Only the
     * owner may finish; a late worker after cancellation therefore cannot
     * resurrect or release a newer operation.
     */
    fun finish(
        id: String,
        ownerToken: String,
        state: State,
        error: String? = null,
        result: String? = null
    ): OperationSnapshot? {
        return synchronized(lock) {
            require(state == State.COMPLETED || state == State.FAILED || state == State.CANCELLED) {
                "finish() requires a terminal state, was $state"
            }
            if (ownerTokens[id] != ownerToken) return null
            val current = operations.remove(id) ?: return null
            ownerTokens.remove(id)
            slots.values.remove(id)
            cancelHandlers.remove(id)
            val terminal = current.copy(
                state = state,
                error = error,
                result = result,
                updatedAtMillis = clock(),
                cancellable = false,
                currentActivity = null
            )
            _history.value = (listOf(terminal) + _history.value).take(HISTORY_LIMIT)
            publishActive()
            terminal
        }
    }

    /**
     * Registers the owner's cancellation hook. [handler] returns true when the
     * request was accepted; false means the operation is already past its last
     * safe cancellation boundary. The hook runs outside the registry lock.
     */
    fun registerCancelHandler(
        id: String,
        ownerToken: String,
        handler: () -> Boolean
    ): Boolean {
        return synchronized(lock) {
            if (ownerTokens[id] != ownerToken) return false
            cancelHandlers[id] = handler
            true
        }
    }

    /** Routes a UI/notification cancel request to the current owner only. */
    fun requestCancel(id: String): Boolean {
        val handler = synchronized(lock) {
            val snapshot = operations[id] ?: return false
            if (!snapshot.cancellable) return false
            if (snapshot.state == State.CANCELLING) return false
            cancelHandlers[id]
        } ?: return false
        return handler()
    }

    /** Active snapshot for [id], or null when finished/unknown. */
    fun snapshot(id: String): OperationSnapshot? {
        return synchronized(lock) { operations[id] }
    }

    /** The operation currently holding [slot], or null. */
    fun activeForSlot(slot: String): OperationSnapshot? {
        return synchronized(lock) { slots[slot]?.let { operations[it] } }
    }

    /**
     * Startup-maintenance claim (R2 hardening).
     *
     * Recovery is not a user-initiated operation, so it must not appear in
     * [active] or [history]. It still has to be mutually exclusive with every
     * install path — the audit found a check-then-act race where recovery read
     * [activeForSlot] once and then deleted staging, rewrote a status, or
     * finalized a live tree while an install was starting.
     *
     * This reserves the slot atomically through the same [slots] map as
     * [claim]. A concurrent [claim] therefore sees [Claim.Busy] with the
     * internal snapshot, and a concurrent maintenance claim is rejected the
     * same way. Nothing is published, so no maintenance task appears in the
     * Activity feed or history. The holder must call [releaseMaintenance];
     * [finish] is intentionally not used because it would append history.
     *
     * [spec.slot] is required; a maintenance holder without a slot would not
     * exclude anything.
     */
    fun claimMaintenance(spec: OperationSpec): Claim {
        val key = requireNotNull(spec.slot) { "a maintenance claim requires a slot" }
        return synchronized(lock) {
            val now = clock()
            val existing = operations[spec.id]
            if (existing != null) {
                return if (ownerTokens[spec.id] == spec.ownerToken) {
                    Claim.Existing(existing)
                } else {
                    Claim.Busy(existing)
                }
            }
            val holderId = slots[key]
            if (holderId != null) {
                val holder = operations[holderId]
                if (holder != null) return Claim.Busy(holder)
                // A slot left behind by a vanished operation must not wedge
                // startup recovery (same rule as claim()).
                slots.remove(key)
            }

            val snapshot = OperationSnapshot(
                id = spec.id,
                type = spec.type,
                policy = spec.policy,
                title = spec.title,
                description = spec.description,
                workspaceId = spec.workspaceId,
                workspaceName = spec.workspaceName,
                phase = spec.phase,
                state = State.RUNNING,
                startedAtMillis = now,
                updatedAtMillis = now,
                progress = spec.progress,
                bytesDone = spec.bytesDone,
                bytesTotal = spec.bytesTotal,
                currentActivity = spec.currentActivity,
                cancellable = false,
                background = spec.background
            )
            operations[spec.id] = snapshot
            ownerTokens[spec.id] = spec.ownerToken
            slots[key] = spec.id
            // Deliberately no publishActive(): maintenance is not a task the
            // user started, and it must not appear in the Activity feed.
            Claim.Acquired(snapshot)
        }
    }

    /**
     * Releases a [claimMaintenance] reservation. Owner-checked like every
     * other registry write; returns false for a stale token or unknown id.
     * Nothing was published, so nothing is removed from [active] or
     * [history].
     */
    fun releaseMaintenance(id: String, ownerToken: String): Boolean {
        return synchronized(lock) {
            if (ownerTokens[id] != ownerToken) return false
            operations.remove(id) ?: return false
            ownerTokens.remove(id)
            slots.values.remove(id)
            cancelHandlers.remove(id)
            true
        }
    }

    fun dismissHistory(id: String) {
        _history.value = _history.value.filterNot { it.id == id }
    }

    fun clearHistory() {
        _history.value = emptyList()
    }

    private fun publishActive() {
        _active.value = operations.values.sortedBy { it.startedAtMillis }
    }

    companion object {
        /** The single global RootFS workflow slot. */
        const val ROOTFS_SLOT = "rootfs"

        /** Bounded history: enough to explain what just happened, not a log store. */
        const val HISTORY_LIMIT = 20

        /** Bounded output tail per operation. */
        const val MAX_OUTPUT_CHARS = 12_000
    }
}
