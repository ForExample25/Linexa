package com.fem.linexa.core.perf

/**
 * Throttles persisted progress-status writes for long-running import/download
 * operations.
 *
 * Every persisted status change emits Room table updates to all
 * `observeAll()` collectors (and, for workspace rows with secrets, a Keystore
 * reveal pass). Stream progress callbacks arrive far faster than the UI needs
 * a durable status snapshot, so callers keep the live OperationRegistry/event
 * stream unthrottled and consult this gate only around `repository.updateStatus`.
 *
 * A phase change, the first call, or an explicit `force` always persists;
 * within one phase at most one write happens per [minIntervalMs].
 */
internal class ProgressPersistThrottle(
    private val minIntervalMs: Long = DEFAULT_MIN_INTERVAL_MS,
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000L }
) {
    private var lastPersistAtMs = 0L
    private var lastPhase: Any? = null
    private var persistedOnce = false

    fun shouldPersist(phase: Any?, force: Boolean = false): Boolean {
        val now = nowMs()
        if (force || !persistedOnce || phase != lastPhase || now - lastPersistAtMs >= minIntervalMs) {
            persistedOnce = true
            lastPhase = phase
            lastPersistAtMs = now
            return true
        }
        return false
    }

    companion object {
        const val DEFAULT_MIN_INTERVAL_MS = 250L
    }
}
