package com.fem.linexa.service.runtime.features

import com.fem.linexa.core.logging.Logger
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * the host half of the `open-url` workspace feature: a guest's
 * `xdg-open <url>` becomes an Android browser open.
 *
 * **Reconciliation, not event handling** — the same contract as
 * [WorkspaceNotificationSupervisor]. [reconcileOpenUrl] takes the
 * *desired* state (the persisted toggle) and converges to it, so it is correct
 * on a toggle tap, on workspace launch, and after a `config.yaml`
 * import; calling it twice is harmless.
 *
 * **A spool poll, not a daemon.** The guest half is a one-shot script written
 * by [XdgOpenProvisioner]; it writes one record and exits. There is no guest
 * process to supervise and no cost for a workspace that never calls
 * `xdg-open`. The host polls a normally empty directory once a second — a
 * single `list()` — because a `FileObserver` on a PRoot-managed path is
 * unreliable (the guest writes through proot's syscall interception) and the
 * shim's write-then-rename means a visible record is always complete.
 *
 * **The guest is untrusted.** Every record passes through
 * [XdgOpenProvisioner.decodeRecord] and
 * [XdgOpenProvisioner.validateUrl] before [UrlOpener] sees it; a rejected
 * record is deleted, logged without its payload, and never retried. Nonces are
 * deduped per workspace so a copied record cannot open the same URL twice.
 *
 * **Fail-open.** Every failure becomes an [OpenUrlFeatureState] or a log line;
 * nothing throws except [CancellationException]. A guest whose shim could not
 * be installed keeps its session, and a malformed record never stops the
 * poller.
 */
class WorkspaceXdgOpenSupervisor(
    private val host: GuestFeatureHost,
    private val opener: UrlOpener,
    private val scope: CoroutineScope,
    /**
     * Resolves the HOST view of a workspace's spool directory
     * (`{workspace}/rootfs/var/spool/linexa-open-url`). Injected rather than
     * derived so this class needs no Android `Application` and stays
     * JVM-testable against a temp folder.
     */
    private val spoolDirFor: (String) -> File,
    private val pollIntervalMillis: Long = DEFAULT_POLL_INTERVAL_MS,
    /**
     * Shared app visibility signal. Foreground keeps the 1 s spool
     * cadence; background backs off to [DEFAULT_BACKGROUND_POLL_INTERVAL_MS]
     * or wakes immediately when a screen returns, matching [SpoolWatcher].
     * Null keeps the old fixed cadence for tests/direct constructors.
     */
    private val foreground: StateFlow<Boolean>? = null,
    private val backgroundIntervalMillis: Long = DEFAULT_BACKGROUND_POLL_INTERVAL_MS
) {

    /** Live spool watchers, keyed by workspace. Guarded by [watcherLock]. */
    private val watchers = mutableMapOf<String, Job>()
    private val watcherLock = Any()

    /**
     * Per-workspace drain locks. Two drains of one spool must never overlap:
     * [consumeRecord] reads a record before deleting it, so concurrent
     * drainers could both read the same file and open the URL twice. There are
     * genuinely two drainers — the poll tick and the explicit drain [disable]
     * performs — so this is a real interleaving, not a test artifact.
     */
    private val drainLocks = mutableMapOf<String, Any>()

    private fun drainLockFor(workspaceId: String): Any =
        synchronized(watcherLock) { drainLocks.getOrPut(workspaceId) { Any() } }

    /**
     * Nonces already consumed per workspace, oldest first. Bounded: replay
     * protection must not become an unbounded guest-controlled allocation.
     * Guarded by [nonceLock].
     */
    private val seenNonces = mutableMapOf<String, LinkedHashSet<String>>()
    private val nonceLock = Any()

    /**
     * Claim [nonce] for [workspaceId]; false when it was already consumed.
     * The check and the insert are one atomic step so two drainers cannot both
     * decide a nonce is new.
     */
    private fun claimNonce(workspaceId: String, nonce: String): Boolean =
        synchronized(nonceLock) {
            val set = seenNonces.getOrPut(workspaceId) { LinkedHashSet() }
            if (!set.add(nonce)) return false
            while (set.size > MAX_NONCES_PER_WORKSPACE) {
                val oldest = set.iterator()
                oldest.next()
                oldest.remove()
            }
            true
        }

    private fun clearNonces(workspaceId: String) {
        synchronized(nonceLock) { seenNonces.remove(workspaceId) }
    }

    /**
     * Converge [workspaceId]'s URL bridge to [enabled].
     *
     * Enabling installs (or refreshes) the guest shim and starts the spool
     * watcher; disabling removes the shim, stops the watcher and drops the
     * workspace's nonce memory.
     */
    suspend fun reconcileOpenUrl(
        workspaceId: String,
        enabled: Boolean
    ): OpenUrlFeatureState = try {
        if (!enabled) disable(workspaceId) else enable(workspaceId)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Logger.e(TAG, "Open-URL reconcile failed for $workspaceId (enabled=$enabled)", e)
        OpenUrlFeatureState.Failed(e.message ?: "Unknown error")
    }

    private suspend fun enable(workspaceId: String): OpenUrlFeatureState {
        if (!host.hasActiveSession(workspaceId)) {
            // Not a failure — the toggle stays on and the launch-path
            // reconcile installs the shim once a guest exists.
            return OpenUrlFeatureState.Unavailable
        }

        val install = host.execCommand(workspaceId, XdgOpenProvisioner.installCommand())
        if (install.exitCode != 0) {
            val detail = install.error.ifBlank { install.output }.trim().take(DETAIL_CHARS)
            Logger.e(TAG, "xdg-open shim install failed for $workspaceId (rc=${install.exitCode}): $detail")
            return OpenUrlFeatureState.Failed("Could not install the xdg-open shim: $detail")
        }

        startWatcher(workspaceId)
        Logger.i(TAG, "Open-URL enabled for $workspaceId (shim at ${XdgOpenProvisioner.SHIM_GUEST_PATH})")
        return OpenUrlFeatureState.Active
    }

    /**
     * Remove the guest shim, stop watching and forget the workspace's nonces.
     * Idempotent — correct for "already off", which is what makes it safe to
     * call on every teardown and what reaps a shim left behind by a toggle
     * flipped off while the app was dead.
     */
    private suspend fun disable(workspaceId: String): OpenUrlFeatureState {
        stopWatcher(workspaceId)
        // Drain what the guest already produced before tearing the shim out, so
        // a URL emitted moments before the toggle flipped is not lost.
        drainOnce(workspaceId)
        if (host.hasActiveSession(workspaceId)) {
            host.execCommand(workspaceId, XdgOpenProvisioner.uninstallCommand())
        }
        clearNonces(workspaceId)
        Logger.i(TAG, "Open-URL disabled for $workspaceId (shim removed)")
        return OpenUrlFeatureState.Disabled
    }

    /**
     * Release [workspaceId]'s host-side state without touching the guest.
     *
     * Called from the launch path's teardown: by then the guest may already be
     * gone, so running the uninstall would just log a failure. The watcher must
     * stop regardless, and the nonce set is dropped so a new session's
     * pid-derived nonces cannot collide with a previous session's. The shim
     * deliberately stays in the rootfs: the toggle is still on, so the next
     * session should have it, and [enable] refreshes it anyway.
     */
    fun releaseHostState(workspaceId: String) {
        stopWatcher(workspaceId)
        clearNonces(workspaceId)
    }

    /**
     * Start (or keep) the spool watcher for [workspaceId]. Idempotent: an
     * already-running watcher is left alone rather than replaced, so a repeated
     * enable cannot end up with two pollers draining the same directory.
     */
    private fun startWatcher(workspaceId: String) {
        synchronized(watcherLock) {
            val existing = watchers[workspaceId]
            if (existing != null && existing.isActive) return
            watchers[workspaceId] = scope.launch(Dispatchers.IO) {
                Logger.i(TAG, "Watching open-url spool for $workspaceId")
                while (isActive) {
                    drainOnce(workspaceId)
                    awaitNextTick()
                }
            }
        }
    }

    private suspend fun awaitNextTick() {
        val visible = foreground
        if (visible == null || visible.value) {
            delay(pollIntervalMillis)
            return
        }
        withTimeoutOrNull(backgroundIntervalMillis) {
            visible.first { it }
        }
    }

    private fun stopWatcher(workspaceId: String) {
        synchronized(watcherLock) { watchers.remove(workspaceId) }?.cancel()
    }

    /**
     * Number of live spool watchers for [workspaceId] — 0 or 1, never more.
     * Visible for tests: "enabling twice does not start a second poller" is a
     * resource invariant that cannot be observed through opened URLs (the
     * per-workspace nonce claim would hide a duplicate poll too), so it is
     * asserted directly.
     */
    internal fun activeWatcherCount(workspaceId: String): Int =
        synchronized(watcherLock) { watchers[workspaceId]?.takeIf { it.isActive } }?.let { 1 } ?: 0

    /**
     * Read every complete record in [workspaceId]'s spool, open the acceptable
     * ones, and delete all of them. Visible for tests — this is the whole host
     * half of the feature, and driving it directly is what makes the
     * decode → validate → open → delete contract assertable without a live
     * poller.
     *
     * Records are deleted whether or not they parsed: an undecodable record
     * will never become decodable, so keeping it would make the poll leak and
     * log forever. Deletion is also what bounds the spool.
     */
    fun drainOnce(workspaceId: String) {
        val dir = try {
            spoolDirFor(workspaceId)
        } catch (e: Exception) {
            Logger.w(TAG, "$workspaceId: could not resolve the open-url spool: ${e.message}")
            return
        }
        if (!dir.isDirectory) return

        synchronized(drainLockFor(workspaceId)) {
            val records = dir.listFiles { file ->
                file.isFile && file.name.endsWith(XdgOpenProvisioner.RECORD_EXTENSION)
            } ?: return

            // Oldest first so URLs are opened in the order the guest emitted
            // them; bounded per drain so one runaway producer cannot monopolize
            // the poll (the remainder is picked up by the next tick).
            records.sortedBy { it.lastModified() }
                .take(MAX_RECORDS_PER_DRAIN)
                .forEach { file -> consumeRecord(workspaceId, file) }
        }
    }

    private fun consumeRecord(workspaceId: String, file: File) {
        try {
            // Read before delete so a failure can't open the same record twice;
            // delete before opening so a throwing opener can't make it loop.
            val bytes = if (file.length() > XdgOpenProvisioner.MAX_RECORD_BYTES) {
                Logger.w(TAG, "$workspaceId: dropping oversized open-url record (${file.length()} bytes)")
                null
            } else {
                file.readBytes()
            }
            file.delete()

            val request = bytes
                ?.let { XdgOpenProvisioner.decodeRecord(it) }
                ?: run {
                    if (bytes != null) Logger.w(TAG, "$workspaceId: dropping unusable open-url record")
                    return
                }

            if (!claimNonce(workspaceId, request.nonce)) {
                Logger.w(TAG, "$workspaceId: dropping replayed open-url record (nonce already consumed)")
                return
            }

            val url = XdgOpenProvisioner.validateUrl(request.url)
            if (url == null) {
                Logger.w(TAG, "$workspaceId: refused an open-url request — scheme/length/host not allowed")
                return
            }

            when (val result = opener.open(workspaceId, url)) {
                is OpenUrlResult.Opened -> Logger.i(TAG, "$workspaceId: opened ${describe(url)}")
                is OpenUrlResult.NoHandler -> Logger.w(TAG, "$workspaceId: no browser can open ${describe(url)}")
                is OpenUrlResult.Failed -> Logger.w(TAG, "$workspaceId: opening ${describe(url)} failed: ${result.reason}")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Never let one bad record stop the drain (or the workspace).
            Logger.w(TAG, "$workspaceId: open-url record ${file.name} failed: ${e.message}")
            runCatching { file.delete() }
        }
    }

    /**
     * Log-safe rendering: scheme + host only. OAuth URLs carry codes, states
     * and sometimes tokens in the query string; those must not reach logcat.
     */
    private fun describe(url: String): String = try {
        val uri = java.net.URI(url)
        "${uri.scheme}://${uri.host}"
    } catch (e: Exception) {
        "the URL"
    }

    private companion object {
        const val TAG = "OpenUrlSupervisor"

        /** Bounded length of a guest error tail carried into a UI reason. */
        const val DETAIL_CHARS = 300

        /**
         * Spool poll interval. The directory is empty in the normal case, so a
         * tick is one `list()`; 1s keeps `xdg-open` feeling immediate without a
         * measurable idle cost.
         */
        const val DEFAULT_POLL_INTERVAL_MS = 1_000L

        /** Background cadence, aligned with [SpoolWatcher]'s 1s → 5s backoff. */
        const val DEFAULT_BACKGROUND_POLL_INTERVAL_MS = 5_000L

        /**
         * Records consumed per tick. A guest that emits thousands of URLs is
         * misbehaving; draining a bounded slice per tick keeps the poll's worst
         * case bounded instead of blocking on one burst.
         */
        const val MAX_RECORDS_PER_DRAIN = 32

        /** Nonces remembered per workspace for replay protection. */
        const val MAX_NONCES_PER_WORKSPACE = 256
    }
}

/**
 * observable state of a workspace's Open URL feature. Separate from
 * the persisted toggle for the same reason [NotificationFeatureState] is: the
 * toggle is the user's *intent*, this is the actual condition, so a shim that
 * could not be installed is visible instead of silently swallowed.
 */
sealed interface OpenUrlFeatureState {

    /** The toggle is off; no shim in the guest, nothing watching. */
    data object Disabled : OpenUrlFeatureState

    /**
     * The toggle is on but the workspace session isn't running, so there is no
     * guest to install the shim into. Not an error — the launch-path reconcile
     * handles it once a session exists.
     */
    data object Unavailable : OpenUrlFeatureState

    /** Shim installed and the spool is watched. */
    data object Active : OpenUrlFeatureState

    /** Enabling failed; [reason] is user-facing. */
    data class Failed(val reason: String) : OpenUrlFeatureState
}
