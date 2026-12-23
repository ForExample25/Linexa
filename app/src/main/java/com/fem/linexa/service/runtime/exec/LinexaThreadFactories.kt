package com.fem.linexa.service.runtime.exec

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ThreadFactory
import java.util.concurrent.atomic.AtomicInteger

/**
 *  / TH-02: the one place runtime executors get a readable thread name.
 *
 * Before this, T10 (per-exec output readers) and T11 (the extractor's two
 * drain threads) used `Executors.newSingleThreadExecutor()` /
 * `newFixedThreadPool(2)` with the default factory, so a thread dump showed
 * `pool-N-thread-1` — useless when diagnosing a leak. Every runtime executor
 * that owns a thread must now be created through [named].
 *
 * Names are `<prefix>-<n>` with **one sequence per prefix for the whole
 * process**, so two short-lived executors for the same purpose still produce
 * distinct names (`linexa-exec-reader-1`, then `-2`) instead of both claiming
 * `-1` in a dump.
 *
 * [daemon] preserves the caller's previous lifetime contract: Java's
 * `newSingleThreadExecutor()` / `newFixedThreadPool(n)` default to non-daemon
 * threads, so that is the default here. Pass `daemon = true` only where the
 * old executor explicitly used a daemon thread; a daemon thread never keeps
 * the process alive.
 */
object LinexaThreadFactories {

    private val sequences = ConcurrentHashMap<String, AtomicInteger>()

    /**
     * A factory for `<prefix>-<sequence>` threads.
     *
     * @param prefix lowercase ASCII words separated by `-`; it appears verbatim
     *   in thread dumps and in `linexa-proc-*` diagnostics.
     * @param daemon whether the created threads are daemon threads. Defaults
     *   to `false`, matching the JDK executors these replace.
     */
    fun named(prefix: String, daemon: Boolean = false): ThreadFactory {
        require(PREFIX_PATTERN.matches(prefix)) {
            "thread name prefix must match ${PREFIX_PATTERN.pattern}: '$prefix'"
        }
        val sequence = sequences.getOrPut(prefix) { AtomicInteger() }
        return ThreadFactory { runnable ->
            Thread(runnable, "$prefix-${sequence.incrementAndGet()}").apply {
                isDaemon = daemon
            }
        }
    }

    /** Keep thread names printable, short and grep-able. */
    private val PREFIX_PATTERN = Regex("[a-z0-9][a-z0-9-]*")
}
