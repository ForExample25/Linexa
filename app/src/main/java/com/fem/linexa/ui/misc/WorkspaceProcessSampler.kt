package com.fem.linexa.ui.misc

import com.fem.linexa.domain.resource.ResourceMonitor
import com.fem.linexa.domain.resource.WorkspaceSnapshot
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.stateIn

/**
 *  / CC-04: the ONE `/proc` poll stream per root set.
 *
 * Before this, `SessionTaskManagerViewModel`, `WorkspacePerformanceViewModel`,
 * `SessionsViewModel` and `ActivityViewModel` each owned a two-second loop and
 * called [ResourceMonitor.snapshot] themselves. When two screens observed the
 * same workspace at once (the task-manager card and the performance panel are
 * the normal case) the monitor walked `/proc` twice per interval; its
 * 250 ms snapshot cache only merged calls that happened to overlap.
 *
 * [snapshots] returns a shared [StateFlow] keyed by the exact set of positive
 * root pids. Every consumer of that set subscribes to the SAME stream, so one
 * [ResourceMonitor.snapshot] runs per [ProcessPolling.INTERVAL_MS] no matter how
 * many consumers there are. Different root sets are genuinely different
 * queries and get independent streams.
 *
 * Lifetime follows the screen contract: [SharingStarted.WhileSubscribed] with a
 * five-second grace. When the last consumer cancels (the screen called
 * `pause()`/`stop()`), reading stops after the grace period — long enough that
 * a configuration change or a quick return does not restart the series and
 * throw away the monitor's CPU delta baseline. A ViewModel therefore keeps its
 * own collection job; this class only guarantees the underlying read is shared.
 *
 * The emitted value is typed ([WorkspaceSnapshot]), never a formatted string.
 * The initial `null` means "no reading yet": consumers keep their loading state
 * instead of presenting [WorkspaceSnapshot.unavailable] as a real answer.
 * Tests can drive the cadence with a `TestCoroutineScheduler` because the
 * sampling [scope] and [intervalMs] are constructor parameters.
 *
 * The registry is bounded ([maxStreams], default 8): session pids churn over
 * the app's lifetime, and an unbounded map would retain a state flow per
 * historical root set. Eviction removes only entries with no live subscriber;
 * the cap is therefore soft while more than [maxStreams] root sets are being
 * watched at once — correctness (one read for one set) wins over the bound.
 */
class WorkspaceProcessSampler internal constructor(
    private val resourceMonitor: ResourceMonitor,
    private val scope: CoroutineScope,
    private val intervalMs: Long = ProcessPolling.INTERVAL_MS,
    private val maxStreams: Int = DEFAULT_MAX_STREAMS
) {

    init {
        require(intervalMs > 0L) { "intervalMs must be positive, was $intervalMs" }
        require(maxStreams >= 1) { "maxStreams must be at least 1, was $maxStreams" }
    }

    private val lock = Any()
    private val streams = LinkedHashMap<Set<Int>, Entry>()

    /**
     * One registered root set. [subscribers] is updated by [tracked] so the
     * registry can evict only streams nobody is watching; a stream with a live
     * consumer must never be replaced (that would double the `/proc` reads the
     * class exists to prevent).
     */
    private inner class Entry(roots: Set<Int>) {
        var subscribers = 0
        private val shared = streamFor(roots)
        val tracked: StateFlow<WorkspaceSnapshot?> = TrackedStateFlow(
            delegate = shared,
            onSubscribed = {
                synchronized(lock) { subscribers++ }
            },
            onUnsubscribed = {
                synchronized(lock) { subscribers-- }
            }
        )
    }

    /**
     * The shared stream for [rootPids]. Repeated calls with the same positive
     * root set return the same [StateFlow] instance.
     *
     * An empty set is a valid "nothing to sample" answer: it yields one
     * unavailable snapshot and never reads `/proc`.
     */
    fun snapshots(rootPids: Collection<Int>): StateFlow<WorkspaceSnapshot?> {
        val roots = rootPids.asSequence().filter { it > 0 }.toSet()
        if (roots.isEmpty()) return EMPTY

        synchronized(lock) {
            streams[roots]?.let { return it.tracked }
            val entry = Entry(roots)
            streams[roots] = entry
            trimLocked(keep = roots)
            return entry.tracked
        }
    }

    private fun streamFor(roots: Set<Int>): StateFlow<WorkspaceSnapshot?> =
        flow {
            while (true) {
                emit(resourceMonitor.snapshot(roots))
                delay(intervalMs)
            }
        }.stateIn(
            scope = scope,
            started = SharingStarted.WhileSubscribed(STOP_GRACE_MS),
            initialValue = null
        )

    /**
     * Keep the registry bounded without touching the stream being created or a
     * stream that currently has a subscriber.
     */
    private fun trimLocked(keep: Set<Int>) {
        if (streams.size <= maxStreams) return
        val iterator = streams.entries.iterator()
        while (streams.size > maxStreams && iterator.hasNext()) {
            val entry = iterator.next()
            if (entry.key != keep && entry.value.subscribers == 0) iterator.remove()
        }
    }

    /**
     * Exposed for tests and diagnostics: the number of registered root sets.
     * The value is a snapshot; concurrent calls may change it immediately.
     */
    internal fun registeredStreamCount(): Int = synchronized(lock) { streams.size }

    companion object {
        /**
         * Five seconds, per the contract: stop reading after the last
         * consumer leaves, but survive a fast screen recreation.
         */
        const val STOP_GRACE_MS = 5_000L

        internal const val DEFAULT_MAX_STREAMS = 8

        /** Empty root set: one honest "unavailable" answer, no `/proc` read. */
        private val EMPTY: StateFlow<WorkspaceSnapshot?> =
            MutableStateFlow<WorkspaceSnapshot?>(WorkspaceSnapshot.unavailable()).asStateFlow()
    }
}

/**
 * A [StateFlow] that reports each actual collector to the sampler.
 *
 * `StateFlow`/`stateIn` exposes no subscriber-count API, and evicting a stream
 * with a live consumer would break the one-read-per-root-set guarantee. This
 * wrapper counts collections (not references) so the registry only removes
 * entries nobody is watching.
 */
private class TrackedStateFlow<T>(
    private val delegate: StateFlow<T>,
    private val onSubscribed: () -> Unit,
    private val onUnsubscribed: () -> Unit
) : StateFlow<T> {

    override val value: T get() = delegate.value

    override val replayCache: List<T> get() = delegate.replayCache

    override suspend fun collect(collector: FlowCollector<T>): Nothing {
        onSubscribed()
        try {
            delegate.collect(collector)
        } finally {
            onUnsubscribed()
        }
    }
}
