package com.fem.linexa.service.runtime.features

import com.fem.linexa.core.logging.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * the one poll loop behind the workspace spool consumers.
 *
 * The Notification (`.notify`) and Clipboard (`.clip`) supervisors each used to
 * own a copy of this loop: a `while (isActive) { drain(); delay(1_000) }`
 * coroutine per workspace, created in the supervisor, gated only by that
 * supervisor's own map. That duplicated the cadence policy, the idempotence
 * rule ("enabling twice must not start two pollers") and the resource
 * bookkeeping, and it had no notion of the app being backgrounded.
 *
 * This class owns those three concerns for every key:
 *
 * - **One live loop per key.** [watch] is idempotent: a key that already has an
 *   active job is left alone. Keys are namespaced by the caller
 *   (`clipboard:<workspace>`, `notifications:<workspace>`) so two features can
 *   share one watcher instance without colliding.
 * - **Configurable cadence.** [intervalMillis] is the foreground period (1 s,
 *   matching both features' old contract) and can be set per instance. The
 *   shared singleton uses the defaults.
 * - **Background backoff.** While [foreground] is `false` a tick waits
 *   [backgroundIntervalMillis] instead of [intervalMillis]. The wait is
 *   interruptible by the foreground flow, so returning to a Linexa screen wakes
 *   the loop immediately rather than after the long interval — the clipboard
 *   mirror in particular must be fresh as soon as the user can paste again.
 *
 * It deliberately does **not** know what a tick does. Draining a spool,
 * decoding records and deciding what "newest wins" means stay in the feature:
 * the notification spool posts every record, the clipboard spool keeps only the
 * last copy, and that difference is the contract, not duplication.
 *
 * **Fail-open.** One throwing tick is logged and the loop continues, so a bug
 * in a drain cannot silently disable a feature for the rest of the process.
 * Cancellation is never swallowed. The loop stops when its owner calls [stop]
 * (feature disabled, session released) or the host scope dies.
 *
 * The first tick runs immediately, preserving the old behavior: turning a
 * feature on drains what the guest already produced without waiting one period.
 */
class SpoolWatcher(
    private val scope: CoroutineScope,
    private val intervalMillis: Long = DEFAULT_INTERVAL_MS,
    private val backgroundIntervalMillis: Long = DEFAULT_BACKGROUND_INTERVAL_MS,
    /**
     * The process-wide visibility signal. A plain `StateFlow` rather than an
     * Android lifecycle type keeps this class JVM-testable and independent of
     * the supervisors; production passes `HostForegroundState.isForeground`.
     */
    val foreground: StateFlow<Boolean> = MutableStateFlow(true),
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO
) {

    init {
        require(intervalMillis > 0L) { "intervalMillis must be positive, was $intervalMillis" }
        require(backgroundIntervalMillis >= intervalMillis) {
            "backgroundIntervalMillis ($backgroundIntervalMillis) must not be shorter than " +
                "intervalMillis ($intervalMillis)"
        }
    }

    private val lock = Any()
    private val watchers = mutableMapOf<String, Job>()

    /** True when the app currently has a visible activity. */
    fun isForegroundNow(): Boolean = foreground.value

    /**
     * Start (or keep) the loop for [key].
     *
     * Idempotent by design: every caller is a reconcile path that may run on a
     * toggle tap, a workspace launch and a config import, and a second poller
     * draining one spool would be a real duplicate-consumption bug (both
     * supervisors also lock their drains, but the resource leak would remain).
     */
    fun watch(key: String, onTick: suspend () -> Unit) {
        synchronized(lock) {
            val existing = watchers[key]
            if (existing != null && existing.isActive) return
            watchers[key] = scope.launch(dispatcher) {
                Logger.i(TAG, "watching spool '$key'")
                while (isActive) {
                    runTick(key, onTick)
                    awaitNextTick()
                }
            }
        }
    }

    /** Stop [key]'s loop. Safe when nothing is running. */
    fun stop(key: String) {
        synchronized(lock) { watchers.remove(key) }?.cancel()
    }

    /**
     * Number of live loops for [key] — 0 or 1, never more. Visible for tests:
     * "enabling twice does not start a second poller" cannot be observed through
     * posted notifications or clipboard writes once the per-workspace drain lock
     * makes any number of drainers idempotent.
     */
    internal fun activeWatcherCount(key: String): Int =
        synchronized(lock) { watchers[key]?.takeIf { it.isActive } }?.let { 1 } ?: 0

    private suspend fun runTick(key: String, onTick: suspend () -> Unit) {
        try {
            onTick()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // A tick is a whole drain; its feature already handles per-record
            // failures. This catches the unexpected (a resolver, a lock, a
            // pathological filesystem) so the watcher survives it.
            Logger.w(TAG, "spool tick '$key' failed: ${e.message}")
        }
    }

    private suspend fun awaitNextTick() {
        if (foreground.value) {
            delay(intervalMillis)
            return
        }
        // Wait for the backoff period OR for the app to become visible again,
        // whichever happens first. Without the flow wait, a return to the UI
        // could sit behind a five-second sleep — and the clipboard mirror is
        // only refreshed by this loop.
        withTimeoutOrNull(backgroundIntervalMillis) {
            foreground.first { it }
        }
    }

    companion object {
        const val DEFAULT_INTERVAL_MS = 1_000L

        /**
         * Five seconds while no Linexa activity is visible. The spools are
         * normally empty, and the guest producer is the only thing that can add
         * work; this keeps a backgrounded app from waking for a `list()` every
         * second while staying responsive enough for a build-finished
         * notification or a copy made moments before switching back.
         */
        const val DEFAULT_BACKGROUND_INTERVAL_MS = 5_000L

        private const val TAG = "SpoolWatcher"
    }
}
