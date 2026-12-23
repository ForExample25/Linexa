package com.fem.linexa.ui.screens.terminal

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.fem.linexa.core.logging.Logger
import com.fem.linexa.domain.runtime.TerminalLimitReachedException
import com.fem.linexa.domain.runtime.TerminalLimits
import com.fem.linexa.domain.runtime.TerminalState
import com.fem.linexa.domain.terminal.IdleTerminalCandidate
import com.fem.linexa.domain.terminal.IdleTerminalPicker
import com.fem.linexa.domain.terminal.TerminalChromePolicy
import com.fem.linexa.domain.terminal.TerminalCloseDecision
import com.fem.linexa.domain.terminal.TerminalClosePolicy
import com.fem.linexa.domain.terminal.TerminalClosePrompt
import com.fem.linexa.domain.terminal.TerminalDesktopState
import com.fem.linexa.domain.terminal.TerminalWindowIdentityRegistry
import com.fem.linexa.domain.terminal.TerminalWindowManager
import com.fem.linexa.domain.terminal.TerminalWindowSession
import com.fem.linexa.service.runtime.RuntimeBinder
import com.fem.linexa.service.runtime.pty.PtyEvent
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

/**
 * The workspace terminal selector (audit W3): shows every open terminal
 * of a workspace (keyed by the authoritative runtime terminal id), exposes
 * the per-terminal process state, and offers a single "new terminal" action.
 *
 * It consumes the graph-scoped [RuntimeBinder] (the workspace's one service
 * bind,) via [attachBinder]; it never binds the service itself.
 *
 * **Duplicate-create protection (matrix):** [createTerminal] is guarded
 * by an in-flight [createJob] + [isCreating] flag, so a repeated tap on
 * "New Terminal" cannot launch more than one pty for one logical user
 * action. The created terminal's id is surfaced once through
 * [createdTerminal] (consumed by the screen via [consumeCreatedTerminal]),
 * never re-emitted.
 *
 * **Zero terminals is a valid state (Part 15):** a running workspace owns no
 * terminal until one is explicitly created, and closing the last terminal
 * leaves none — [closeTerminal] never publishes a replacement and [items] may
 * simply be empty (the panel shows its empty state, not a spinner).
 *
 * **Limit (Part 17):** the runtime rejects an open beyond
 * [maxTerminals] terminals; the typed failure is surfaced once through
 * [createFailure] so the panel can explain it, and the previous sessions and
 * selection are left untouched.
 */
@HiltViewModel
class TerminalsViewModel @Inject constructor(
    private val windowIdentities: TerminalWindowIdentityRegistry
) : ViewModel() {

    /**
     * One open terminal of the workspace, for the list UI.
     *
     * 2026-08-31 (compact session numbering): [terminalId] is the
     * STABLE internal runtime identity — a never-reuse allocator id
     * used as map key, TerminalKey, PROOT_TMP_DIR path scope, tmux session
     * name and notification deep-link arg — and is NEVER displayed as the
     * session number. [displayLabel] is the derived compact position
     * (T1..TN) over the sorted live list, re-derived on every emission, so
     * closing a first/middle/last session never leaves numbering gaps.
     */
    data class TerminalItem(
        val terminalId: String,
        val state: TerminalState,
        val displayLabel: String = ""
    )

    /**
     * one-shot notification that a close finished. [lastOpenWindow]
     * is true only when the closed window was the last one left, so the
     * surface can navigate home without re-deriving the rule in Compose.
     */
    data class ClosedWindow(
        val terminalId: String,
        val lastOpenWindow: Boolean
    )

    private val _items = MutableStateFlow<List<TerminalItem>>(emptyList())
    val items: StateFlow<List<TerminalItem>> = _items.asStateFlow()

    private val _isCreating = MutableStateFlow(false)
    val isCreating: StateFlow<Boolean> = _isCreating.asStateFlow()

    /**
     * a restart the manager refused (not Error / no launch rootfs) or
     * an open that failed must be visible. The terminal's own state carries
     * Error reasons, but a refusal leaves the state untouched, so the user saw
     * "nothing happens". The panel renders this one-shot reason in a dialog.
     */
    private val _restartFailure = MutableStateFlow<String?>(null)
    val restartFailure: StateFlow<String?> = _restartFailure.asStateFlow()

    fun clearRestartFailure() {
        _restartFailure.value = null
    }

    /**
     * Part 17.5: why the last [createTerminal] was refused or failed (typically
     * [com.fem.linexa.domain.runtime.TerminalLimitReachedException]), one-shot.
     * Held as the typed throwable so the screen resolves a *localized* message
     * ([terminalCreateFailureMessage]) instead of showing exception text.
     */
    private val _createFailure = MutableStateFlow<Throwable?>(null)
    val createFailure: StateFlow<Throwable?> = _createFailure.asStateFlow()

    /**
     * shells that can be closed to free a slot after a cap refusal.
     * Only populated for a [TerminalLimitReachedException]; each entry was
     * classified by the shared [IdleTerminalPicker] from a fresh probe.
     */
    private val _idleTerminals = MutableStateFlow<List<IdleTerminalCandidate>>(emptyList())
    val idleTerminals: StateFlow<List<IdleTerminalCandidate>> = _idleTerminals.asStateFlow()

    /** True while the cap dialog is asking every live pty for its foreground. */
    private val _probingIdleTerminals = MutableStateFlow(false)
    val probingIdleTerminals: StateFlow<Boolean> = _probingIdleTerminals.asStateFlow()

    private var idleProbeJob: Job? = null
    private var idleProbeSerial: Long = 0L

    fun clearCreateFailure() {
        idleProbeJob?.cancel()
        idleProbeJob = null
        idleProbeSerial++
        _probingIdleTerminals.value = false
        _idleTerminals.value = emptyList()
        _createFailure.value = null
    }

    /**
     * ask every live window for its current foreground process and
     * publish the idle ones. This is deliberately a fresh off-main probe: the
     * window's cached `foregroundProcess` comes from the overview preview poll
     * and can be absent exactly when the cap is hit from the Apps screen.
     */
    fun refreshIdleTerminals() {
        val wsId = workspaceId ?: return
        val b = binder ?: return
        idleProbeJob?.cancel()
        val serial = ++idleProbeSerial
        val windows = windowManager.state.windows.filter {
            it.processState is TerminalState.Running && !it.isClosing
        }
        _probingIdleTerminals.value = true
        idleProbeJob = viewModelScope.launch {
            try {
                val candidates = withContext(ioDispatcher) {
                    windows.map { window ->
                        val pty = b.getPtySession(wsId, window.terminalId)
                        val foreground = if (pty != null && pty.isAlive) {
                            runCatching { pty.foregroundProcessName() }.getOrNull()
                        } else {
                            null
                        }
                        IdleTerminalCandidate(
                            terminalId = window.terminalId,
                            title = window.title,
                            processState = window.processState,
                            foregroundProcess = foreground
                        )
                    }
                }
                if (serial != idleProbeSerial) return@launch
                _idleTerminals.value = IdleTerminalPicker.pick(candidates)
            } finally {
                if (serial == idleProbeSerial) _probingIdleTerminals.value = false
            }
        }
    }

    /**
     * close one terminal chosen from the cap dialog. The id is removed
     * from the suggestion list immediately; the actual close goes through the
     * same [requestClose] path as the window X, so the close policy is applied
     * again and a now-busy terminal still gets its confirmation.
     */
    fun closeIdleTerminal(terminalId: String) {
        _idleTerminals.update { list -> list.filterNot { it.terminalId == terminalId } }
        requestClose(terminalId)
    }

    /**
     * the single confirmation prompt shared by the window X and the
     * overview X. The UI only renders this snapshot; it never recomputes the
     * close policy or reads a stale [TerminalWindow.foregroundProcess].
     */
    private val _closePrompt = MutableStateFlow<TerminalClosePrompt?>(null)
    val closePrompt: StateFlow<TerminalClosePrompt?> = _closePrompt.asStateFlow()

    /** One-shot completion of a single-window close (see [ClosedWindow]). */
    private val _closedWindow = MutableStateFlow<ClosedWindow?>(null)
    val closedWindow: StateFlow<ClosedWindow?> = _closedWindow.asStateFlow()

    fun consumeClosedWindow() {
        _closedWindow.value = null
    }

    /**
     * the runtime's settings-backed per-workspace terminal cap, mirrored
     * for display only. The manager remains the sole enforcer. Kept as an Int
     * getter for existing callers and tests; Compose collects
     * [maxTerminalsFlow] so a setting changed in another screen updates `n/N`
     * without recreating this ViewModel.
     */
    private val _maxTerminals = MutableStateFlow(TerminalLimits.DEFAULT_PER_WORKSPACE)
    val maxTerminals: Int get() = _maxTerminals.value
    val maxTerminalsFlow: StateFlow<Int> = _maxTerminals.asStateFlow()

    /**
     * One-shot: the id of the terminal the screen should switch to. Set only by
     * [createTerminal] when the user explicitly created a terminal. (Until
     * Part 15 [closeTerminal] also published a replacement here; that no longer
     * exists.)
     */
    private val _createdTerminal = MutableStateFlow<String?>(null)
    val createdTerminal: StateFlow<String?> = _createdTerminal.asStateFlow()

    /**
     * Desktop presentation state: one window per live terminal, the focused
     * window, its maximize/minimize state and each window's real preview.
     * Separate from [items]' [TerminalState] because window UI state and Linux
     * process state must never be conflated.
     */
    private var windowManager = TerminalWindowManager()
    private val _desktop = MutableStateFlow(TerminalDesktopState())
    val desktop: StateFlow<TerminalDesktopState> = _desktop.asStateFlow()

    private var workspaceId: String? = null
    private var binder: RuntimeBinder? = null
    private var observeJob: Job? = null
    private var limitJob: Job? = null
    private var identityJob: Job? = null
    private var createJob: Job? = null
    private var closeAllJob: Job? = null
    private var closeIdleJob: Job? = null
    private var previewJob: Job? = null
    private var closeProbeJob: Job? = null

    /**
     * Foreground `/proc` probes run here (never on Main). JVM tests replace
     * this with their controlled dispatcher so the async decision is
     * deterministic; production keeps [Dispatchers.IO].
     */
    internal var ioDispatcher: CoroutineDispatcher = Dispatchers.IO

    /**
     * Monotonic request token: a second close request on any window invalidates
     * the first probe. Only the latest request may publish a prompt or close.
     */
    private var closeRequestSerial: Long = 0L

    /** Finding 011: one in-flight restart per terminal; a double tap is a no-op. */
    private val restartJobs = mutableMapOf<String, Job>()

    /** Per-terminal title observers; cancelled when a terminal disappears. */
    private val titleJobs = mutableMapOf<String, Job>()

    /**
     * Active id requested before the window list caught up (a create/open can
     * publish its id before the manager's state emission arrives). Applied by
     * [syncWindows] once that id appears — a create tap must not strand the
     * desktop on an empty/idle surface.
     *
     * This is the **pending-selection protection** for the first Root Shell
     * launch: while it is set, a lower-priority restore (a stale hoisted
     * desktop id or a process-death restore) cannot erase it. The request is
     * cleared only when its window syncs or the runtime explicitly reports
     * terminals without it.
     */
    private var pendingActiveTerminalId: String? = null

    /** Where [pendingActiveTerminalId] came from, for the TerminalChain trace. */
    private var pendingSelectionSource: TerminalSelectionSource? = null

    /**
     * Terminal ids that have actually appeared in a published window list.
     * Identity pruning is driven by this set, never by the current live ids:
     * a launcher records an app/Root identity immediately after the runtime
     * allocates an id, which can be one emission before that id reaches
     * [items]. Pruning against [items] deleted that identity (losing the
     * "Root shell" title) and then the late window sat on its fallback title.
     */
    private var knownTerminalIds: Set<String> = emptySet()

    private val _pendingActiveTerminal = MutableStateFlow<String?>(null)

    /**
     * The terminal id a selection is waiting for, or null. Exposed for the
     * regression tests and diagnostics; the desktop itself keeps rendering
     * the last consistent window until the pending id syncs.
     */
    val pendingActiveTerminal: StateFlow<String?> = _pendingActiveTerminal.asStateFlow()

    private var overviewVisible = false

    /**
     * the screen-activation half of the preview gate. The overview can
     * be "open" while the app is backgrounded or while the workspace entry is
     * covered; the preview loop must not read PTYs then. Kept separate from
     * [overviewVisible] because the two signals have different owners (overlay
     * state vs. lifecycle/visibility) and either can change first.
     */
    private var previewScreenActive = false

    /**  test/diagnostic hook: whether the 900 ms loop currently owns a job. */
    internal val isPreviewPollingForTest: Boolean
        get() = previewJob?.isActive == true

    /**  test/diagnostic hook: loop iterations entered (refresh attempts). */
    internal var previewRefreshesForTest: Long = 0L
        private set

    fun attachBinder(workspaceId: String, binder: RuntimeBinder) {
        if (this.workspaceId == workspaceId && this.binder === binder) return
        Logger.d(TAG, "TerminalsViewModel attaching workspaceId=$workspaceId")
        if (this.workspaceId != workspaceId) {
            val previousWorkspace = this.workspaceId
            previewJob?.cancel()
            previewJob = null
            titleJobs.values.forEach { it.cancel() }
            titleJobs.clear()
            restartJobs.values.forEach { it.cancel() }
            restartJobs.clear()
            // A first attach (previousWorkspace == null) may carry a focus
            // request made before the binder existed; keep it. Switching to a
            // different workspace must not leak the other workspace's request.
            if (previousWorkspace != null) clearPendingSelection()
            knownTerminalIds = emptySet()
            windowManager = TerminalWindowManager()
            _desktop.value = TerminalDesktopState()
        }
        this.workspaceId = workspaceId
        this.binder = binder
        // mirror the settings-backed cap live. The initial value is read
        // synchronously so the first frame never shows the wrong denominator.
        _maxTerminals.value = binder.maxTerminalsPerWorkspace
        limitJob?.cancel()
        limitJob = viewModelScope.launch {
            binder.terminalLimit.collect { limit ->
                _maxTerminals.value = TerminalLimits.clampPerWorkspace(limit)
            }
        }
        observeJob?.cancel()
        observeJob = viewModelScope.launch {
            binder.terminalStates.collect { states ->
                val terminals = states[workspaceId].orEmpty()
                // 2026-08-31: display labels re-derived here and on
                // the immediate sync below, so both paths emit identical items.
                publishItems(terminals)
                Logger.d(TAG, "terminal list for $workspaceId: ${_items.value.map { it.terminalId }}")
            }
        }
        // App/shortcut identities are recorded right AFTER the runtime allocates
        // a terminal id, which can be later than the state emission that created
        // the window. Reconcile on every identity change so a new window never
        // sits on its fallback title until an unrelated terminal event.
        identityJob?.cancel()
        identityJob = viewModelScope.launch {
            // Collect the CURRENT revision too: an identity may have been
            // recorded between `publishItems` and this collector starting, and
            // dropping the first emission would strand that window on its
            // fallback title. Re-syncing identical state is a harmless no-op.
            windowIdentities.revision.collect {
                if (this@TerminalsViewModel.workspaceId != null) {
                    syncWindows(_items.value)
                }
            }
        }
        // Immediate sync from the current value (StateFlow always holds it).
        val terminals = binder.terminalStates.value[workspaceId].orEmpty()
        publishItems(terminals)
        startPreviewPollingIfAllowed()
    }

    /**
     * Publishes one terminal-state emission to both the session list and the
     * desktop. The desktop is reconciled from the same ordered items, so the
     * overview can never show a session the list does not have (or vice
     * versa).
     */
    private fun publishItems(terminals: Map<String, TerminalState>) {
        val items = toItems(terminals)
        _items.value = items
        syncWindows(items)
    }

    private fun syncWindows(items: List<TerminalItem>) {
        val wsId = workspaceId ?: return
        val b = binder
        val liveIds = items.map { it.terminalId }.toSet()

        // Prune identities only for terminals that actually appeared in a
        // previous window list and are now gone. A launcher records the
        // app/Root identity immediately after allocation, which can be one
        // emission before the terminal reaches `items`; pruning against
        // `liveIds` deleted that fresh identity and lost the window title.
        val removedIds = knownTerminalIds - liveIds
        knownTerminalIds = liveIds
        removedIds.forEach { deadId ->
            windowIdentities.remove(wsId, deadId)
            Logger.i(
                CHAIN_TAG,
                "CHAIN: terminal removed ws=$wsId tid=$deadId " +
                    "source=${TerminalSelectionSource.TerminalRemoval}"
            )
        }

        // Title observers follow the live list; a closed terminal's collector
        // must not keep a dead pty's shared flow alive.
        titleJobs.keys.filter { it !in liveIds }.forEach { deadId ->
            titleJobs.remove(deadId)?.cancel()
        }
        val sessions = items.map { item ->
            val pty = b?.getPtySession(wsId, item.terminalId)
            TerminalWindowSession(
                terminalId = item.terminalId,
                displayLabel = item.displayLabel,
                processState = item.state,
                runtimeTitle = pty?.title,
                // Foreground /proc probes are intentionally NOT read here: this
                // runs on the main thread for every terminal-state emission.
                // The overview's preview poll (off-main via ioDispatcher) refreshes it.
                foregroundProcess = null
            )
        }
        val activeBefore = windowManager.state.activeTerminalId
        windowManager.syncSessions(sessions, windowIdentities.snapshot(wsId))
        val pendingApplied = resolvePendingSelection(wsId)
        if (!pendingApplied) {
            val activeAfter = windowManager.state.activeTerminalId
            if (activeAfter != null && activeAfter != activeBefore) {
                Logger.i(
                    CHAIN_TAG,
                    "CHAIN: fallback selected ws=$wsId tid=$activeAfter " +
                        "previous=${activeBefore ?: "none"} " +
                        "source=${TerminalSelectionSource.FallbackSelection}"
                )
            }
        }
        _desktop.value = windowManager.state
        pruneClosePrompt()
        items.forEach { item ->
            if (titleJobs[item.terminalId]?.isActive == true) return@forEach
            val pty = b?.getPtySession(wsId, item.terminalId) ?: return@forEach
            titleJobs[item.terminalId] = viewModelScope.launch {
                pty.events.collect { event ->
                    if (event is PtyEvent.TitleChanged) {
                        windowManager.updateRuntimeTitle(item.terminalId, event.title)
                        _desktop.value = windowManager.state
                    }
                }
            }
        }
    }

    /**
     * Applies a pending focus request once its window has synced, or drops it
     * when the runtime explicitly reports that the requested terminal does not
     * exist. Kept pending while the runtime has no terminal list yet: a Root
     * Shell request can legitimately arrive before the first state emission.
     *
     * @return true when a pending request was applied.
     */
    private fun resolvePendingSelection(wsId: String): Boolean {
        val pending = pendingActiveTerminalId ?: return false
        val pendingWindow = windowManager.state.window(pending)
        if (pendingWindow != null && !pendingWindow.isClosing) {
            val requestedBy = pendingSelectionSource
            windowManager.restore(pending)
            clearPendingSelection()
            Logger.i(
                CHAIN_TAG,
                "CHAIN: pending resolved ws=$wsId tid=$pending " +
                    "requestedBy=$requestedBy " +
                    "source=${TerminalSelectionSource.PendingTerminalResolution}"
            )
            return true
        }
        val runtimeIds = binder?.terminalStates?.value?.get(wsId)?.keys.orEmpty()
        if (runtimeIds.isNotEmpty() && pending !in runtimeIds) {
            Logger.w(
                CHAIN_TAG,
                "CHAIN: pending invalid ws=$wsId tid=$pending " +
                    "requestedBy=$pendingSelectionSource runtime=${runtimeIds.sorted()} " +
                    "source=${TerminalSelectionSource.FallbackSelection}"
            )
            clearPendingSelection()
        } else {
            Logger.d(
                CHAIN_TAG,
                "CHAIN: pending waiting ws=$wsId tid=$pending runtime=${runtimeIds.sorted()}"
            )
        }
        return false
    }

    // ── Desktop window actions (presentation only; ptys stay runtime-owned) ──

    /**
     * The single authority for every focus intent. The panel no longer calls
     * `restoreTerminal` from a mirror effect, so two Compose effects cannot
     * feed stale active ids back into the desktop and oscillate.
     *
     * A request for a window that is not in the desktop yet is remembered and
     * applied by [resolvePendingSelection] when its runtime emission arrives.
     * A lower-priority restore (process-death/hoisted restore) cannot erase a
     * pending Root Shell selection.
     *
     * @return true when applied or remembered; false when it cannot resolve.
     */
    fun requestActiveTerminal(
        terminalId: String,
        source: TerminalSelectionSource,
        canReplacePending: Boolean = true
    ): Boolean {
        val wsId = workspaceId
        val pending = pendingActiveTerminalId
        val staleRestore = source == TerminalSelectionSource.DesktopActiveWindowUpdate
        if (pending != null && pending != terminalId && (!canReplacePending || staleRestore)) {
            Logger.i(
                CHAIN_TAG,
                "CHAIN: ignored stale selection ws=$wsId tid=$terminalId " +
                    "pending=$pending requestedBy=$pendingSelectionSource source=$source"
            )
            return false
        }
        val target = windowManager.state.window(terminalId)
        if (target != null && !target.isClosing) {
            val previous = _desktop.value.activeTerminalId
            clearPendingSelection()
            windowManager.restore(terminalId)
            _desktop.value = windowManager.state
            Logger.i(
                CHAIN_TAG,
                "CHAIN: selection applied ws=$wsId tid=$terminalId source=$source " +
                    "previous=${previous ?: "none"}"
            )
            return true
        }
        if (target?.isClosing == true) {
            Logger.i(CHAIN_TAG, "CHAIN: selection ignored ws=$wsId tid=$terminalId closing source=$source")
            return false
        }
        pendingActiveTerminalId = terminalId
        pendingSelectionSource = source
        _pendingActiveTerminal.value = terminalId
        Logger.i(
            CHAIN_TAG,
            "CHAIN: selection pending ws=$wsId tid=$terminalId source=$source " +
                "desktop=${_desktop.value.activeTerminalId ?: "none"}"
        )
        val runtimeIds = binder?.terminalStates?.value?.get(wsId)?.keys.orEmpty()
        if (runtimeIds.isNotEmpty() && terminalId !in runtimeIds) {
            Logger.w(
                CHAIN_TAG,
                "CHAIN: selection invalid ws=$wsId tid=$terminalId requestSource=$source " +
                    "runtime=${runtimeIds.sorted()} " +
                    "fallback=${_desktop.value.activeTerminalId ?: "none"} " +
                    "source=${TerminalSelectionSource.FallbackSelection}"
            )
            clearPendingSelection()
            return false
        }
        return true
    }

    private fun clearPendingSelection() {
        pendingActiveTerminalId = null
        pendingSelectionSource = null
        _pendingActiveTerminal.value = null
    }

    /**
     * Explicit user restore/focus (overview card tap, dock tap). Kept as the
     * public presentation verb; all focus routes go through
     * [requestActiveTerminal]'s single pending/authority path.
     */
    fun restoreTerminal(terminalId: String, canReplacePending: Boolean = true): Boolean =
        requestActiveTerminal(
            terminalId,
            TerminalSelectionSource.WindowRestore,
            canReplacePending = canReplacePending
        )

    /** Focus [terminalId] if it exists; same authoritative path as [restoreTerminal]. */
    fun activateTerminal(terminalId: String): Boolean =
        requestActiveTerminal(terminalId, TerminalSelectionSource.WindowRestore)

    /** Hide a window; the pty keeps running and output keeps accumulating. */
    fun minimizeTerminal(terminalId: String) {
        windowManager.minimize(terminalId)
        _desktop.value = windowManager.state
        // The overview is the minimized window's home. If it is already open,
        // keep it open; the caller may also choose to open it.
        startPreviewPollingIfAllowed()
    }

    fun toggleMaximizeTerminal(terminalId: String) {
        windowManager.toggleMaximize(terminalId)
        _desktop.value = windowManager.state
    }

    /**
     * the single user-facing close entry for the desktop. It takes a
     * fresh off-main foreground probe for exactly this terminal, applies
     * [TerminalClosePolicy], and either closes immediately or publishes
     * [closePrompt]. A second request replaces the first prompt/probe.
     *
     * The probe is deliberately not read from [TerminalWindow.foregroundProcess]
     * (that value is only refreshed by the overview preview poll and can be
     * stale or null when the user closes from the live terminal surface).
     */
    fun requestClose(terminalId: String) {
        val wsId = workspaceId ?: return
        val b = binder ?: return
        val requested = windowManager.state.window(terminalId) ?: return
        if (requested.isClosing) return

        closeProbeJob?.cancel()
        _closePrompt.value = null
        val serial = ++closeRequestSerial
        closeProbeJob = viewModelScope.launch {
            val pty = withContext(ioDispatcher) {
                b.getPtySession(wsId, terminalId)
            }
            if (serial != closeRequestSerial) return@launch
            val foreground = if (pty != null && pty.isAlive) {
                withContext(ioDispatcher) {
                    runCatching { pty.foregroundProcessName() }.getOrNull()
                }
            } else {
                null
            }
            if (serial != closeRequestSerial) return@launch

            // The terminal may have exited, closed or been replaced while the
            // probe ran. Only the id captured at request time may be acted on.
            val current = windowManager.state.window(terminalId) ?: return@launch
            if (current.isClosing) return@launch

            when (val decision = TerminalClosePolicy.decide(current.processState, foreground)) {
                TerminalCloseDecision.CloseImmediately -> closeTerminal(terminalId)
                is TerminalCloseDecision.RequiresConfirmation -> {
                    _closePrompt.value = TerminalClosePrompt(
                        terminalId = terminalId,
                        title = current.title,
                        foregroundProcess = decision.foregroundProcess
                    )
                }
            }
        }
    }

    /** Confirms the current prompt; closes only the id captured in it. */
    fun confirmClose() {
        val prompt = _closePrompt.value ?: return
        _closePrompt.value = null
        val window = windowManager.state.window(prompt.terminalId) ?: return
        // A terminal that stopped or started closing while the dialog was open
        // must not be closed again, and no other id may be substituted.
        if (window.isClosing || !window.hasLiveProcess) return
        closeTerminal(prompt.terminalId)
    }

    fun dismissClosePrompt() {
        _closePrompt.value = null
    }

    /**
     * Drops a prompt whose terminal disappeared or stopped while the dialog
     * was open. Mirrors the confirmation guard so the UI cannot keep showing a
     * prompt for a session that no longer exists.
     */
    private fun pruneClosePrompt() {
        val prompt = _closePrompt.value ?: return
        val window = windowManager.state.window(prompt.terminalId)
        if (window == null || window.isClosing || !window.hasLiveProcess) {
            _closePrompt.value = null
        }
    }

    /**
     * Starts/cancels preview polling. The overview is the only surface that
     * needs every session's preview, so polling is tied to its visibility
     * rather than running for the workspace screen's whole lifetime.
     *
     * Visibility alone is not enough: the overview can remain open
     * while the app is backgrounded or the workspace entry is covered. The
     * actual loop requires both this flag and [setScreenActive].
     */
    fun setOverviewVisible(visible: Boolean) {
        if (overviewVisible == visible) return
        overviewVisible = visible
        if (visible) {
            startPreviewPollingIfAllowed()
        } else {
            stopPreviewPolling()
        }
    }

    /**
     *  screen-activation gate. Fed by `ScreenEffect`
     * `rememberScreenActive` from the terminal panel: true only while the host
     * lifecycle is STARTED and the terminal surface is actually visible.
     *
     * This never touches a terminal session. Stopping the preview loop only
     * stops reading preview snapshots; the PTYs, their processes and their
     * output buffers continue exactly as before.
     */
    fun setScreenActive(active: Boolean) {
        if (previewScreenActive == active) return
        previewScreenActive = active
        if (active) {
            // Resume with one immediate refresh so the cards are not stale for
            // a full 900 ms after returning, then continue the loop.
            startPreviewPollingIfAllowed()
        } else {
            stopPreviewPolling()
        }
    }

    private fun startPreviewPollingIfAllowed() {
        if (!overviewVisible || !previewScreenActive) return
        startPreviewPolling()
    }

    private fun stopPreviewPolling() {
        previewJob?.cancel()
        previewJob = null
    }

    private fun startPreviewPolling() {
        if (previewJob?.isActive == true) return
        if (workspaceId == null || binder == null) return
        previewJob = viewModelScope.launch {
            while (isActive) {
                previewRefreshesForTest++
                refreshPreviews()
                delay(PREVIEW_POLL_MS)
            }
        }
    }

    private suspend fun refreshPreviews() {
        val wsId = workspaceId ?: return
        val b = binder ?: return
        val items = _items.value
        if (items.isEmpty()) return
        val ptys = withContext(ioDispatcher) {
            items.mapNotNull { item ->
                b.getPtySession(wsId, item.terminalId)?.let { item.terminalId to it }
            }
        }
        // TS-002/CC-003: emulator buffers are unsynchronised and their writer
        // is the main-looper Handler; reading them from IO raced resize/append.
        // Snapshot the screen and title on Main (the owning thread); only the
        // /proc foreground probe stays on IO.
        val snapshots = withContext(Dispatchers.Main.immediate) {
            ptys.map { (terminalId, pty) ->
                PreviewRead(
                    terminalId = terminalId,
                    preview = runCatching {
                        pty.previewText(
                            maxLines = PREVIEW_MAX_LINES,
                            maxChars = PREVIEW_MAX_CHARS
                        )
                    }.getOrDefault(""),
                    foregroundProcess = null,
                    runtimeTitle = runCatching { pty.title }.getOrNull()
                )
            }
        }
        val foreground = withContext(ioDispatcher) {
            ptys.associate { (terminalId, pty) ->
                terminalId to runCatching { pty.foregroundProcessName() }.getOrNull()
            }
        }
        val before = windowManager.state
        snapshots.forEach { read ->
            windowManager.updatePreview(read.terminalId, read.preview, foreground[read.terminalId])
            if (read.runtimeTitle != null) {
                windowManager.updateRuntimeTitle(read.terminalId, read.runtimeTitle)
            }
        }
        if (snapshots.isNotEmpty() && windowManager.state != before) {
            _desktop.value = windowManager.state
        }
    }

    private data class PreviewRead(
        val terminalId: String,
        val preview: String,
        val foregroundProcess: String?,
        val runtimeTitle: String?
    )

    /**
     * Opens a fresh terminal in the workspace. Idempotent per user action:
     * a second call while one create is in flight is ignored (no duplicate
     * pty). On success the new terminal id is published once to
     * [createdTerminal] so the screen can navigate straight into it.
     */
    fun createTerminal() {
        val wsId = workspaceId ?: return
        if (_isCreating.value) return
        if (createJob?.isActive == true) return
        Logger.i(TAG, "Creating terminal for $wsId")
        _isCreating.value = true
        createJob = viewModelScope.launch {
            try {
                val createdId = binder?.openTerminal(wsId) ?: return@launch
                Logger.i(TAG, "Terminal $wsId/$createdId created")
                requestActiveTerminal(createdId, TerminalSelectionSource.ExternalOpenRequest)
                _createdTerminal.value = createdId
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Logger.e(TAG, "Failed to create terminal for $wsId: ${e.message}", e)
                // Part 18: the previous sessions and the current selection are
                // untouched; the user is told why.: at the cap, also
                // offer the idle shells that can free a slot.
                _createFailure.value = e
                if (e is TerminalLimitReachedException) refreshIdleTerminals()
            } finally {
                _isCreating.value = false
            }
        }
    }

    /**
     * The workspace Terminal action's single entry point.
     *
     * A live window is restored in place (the active one first, otherwise the
     * first non-closing window); only an empty desktop creates a terminal,
     * through [createTerminal]'s in-flight guard. This is deliberately not a
     * "toggle": tapping the action twice cannot open two ptys, and a minimized
     * session is reused instead of being replaced.
     *
     * @return true when an existing window was selected, false when a create
     *   started (or the runtime is not attached yet).
     */
    fun openTerminalOrCreate(): Boolean {
        val target = windowManager.state.activeWindow
            ?: windowManager.state.windows.firstOrNull { !it.isClosing }
        if (target != null && !target.isClosing) {
            requestActiveTerminal(target.terminalId, TerminalSelectionSource.WindowRestore)
            return true
        }
        createTerminal()
        return false
    }

    /** Consumes the one-shot [createdTerminal] id after the screen navigated. */
    fun consumeCreatedTerminal() {
        _createdTerminal.value = null
    }

    /**
     * Finding 011/019 — restart the terminal the user is looking at.
     *
     * The id does not change, so the window keeps its position, title and
     * focus: only the pty behind it is replaced. The manager enforces "Error
     * only" by default; [allowRunning] is the no-output banner's explicit
     * opt-in for replacing a live-but-silent pty. This method adds the per-id
     * in-flight guard the audit's "restart invokes the ViewModel once" row asks
     * for, so a double tap (or a recomposition-driven repeat) cannot open two
     * shells.
     *
     * No automatic retry: the only callers are the error card's and the
     * no-output banner's explicit Restart buttons.
     */
    fun restartTerminal(terminalId: String, allowRunning: Boolean = false) {
        val wsId = workspaceId ?: return
        val b = binder ?: return
        if (restartJobs[terminalId]?.isActive == true) return
        Logger.i(TAG, "Restarting terminal $wsId/$terminalId allowRunning=$allowRunning")
        restartJobs[terminalId] = viewModelScope.launch {
            try {
                b.restartTerminal(wsId, terminalId, allowRunning = allowRunning)
                Logger.i(TAG, "Terminal $wsId/$terminalId restarted")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // The manager refused (not Error / no launch rootfs) or the
                // open failed. The terminal's own state carries the failure;
                // a restart must not replace that with a UI-side error.
                Logger.e(TAG, "Failed to restart terminal $wsId/$terminalId: ${e.message}", e)
                // …but it must be visible. The reason is shown by the
                // panel; a refusal would otherwise look like a no-op tap.
                _restartFailure.value = e.message ?: e::class.java.simpleName
            } finally {
                restartJobs.remove(terminalId)
            }
        }
    }

    /**
     * Closes exactly one terminal of the workspace. Leaves siblings running.
     *
     * this is the internal verb, reached only after
     * [requestClose]/[confirmClose] applied [TerminalClosePolicy]. The UI must
     * call [requestClose], never this method.
     *
     * Part 15: if this was the workspace's LAST terminal the workspace simply
     * has zero terminals afterwards — nothing is opened in its place and
     * nothing is published through [createdTerminal]. The panel's empty state
     * (with an explicit "Open terminal" action) takes over.
     */
    private fun closeTerminal(terminalId: String) {
        val wsId = workspaceId ?: return
        val window = windowManager.state.window(terminalId) ?: return
        if (window.isClosing) return
        val lastOpenWindow = TerminalChromePolicy.returnsHomeAfterClose(
            openWindowCount = windowManager.state.windows.count { !it.isClosing },
            closingIsOpen = !window.isClosing
        )
        Logger.i(TAG, "Closing terminal $wsId/$terminalId")
        windowManager.beginClose(terminalId)
        _desktop.value = windowManager.state
        viewModelScope.launch {
            try {
                binder?.closeTerminal(wsId, terminalId)
            } finally {
                // The backend close is complete; drop the card immediately so a
                // missing state emission can never leave a CLOSING tombstone.
                windowManager.finishClose(terminalId)
                _desktop.value = windowManager.state
                _closedWindow.value = ClosedWindow(
                    terminalId = terminalId,
                    // Re-check the live list: a create during the close must not
                    // send the user home just because the old window was last.
                    lastOpenWindow = lastOpenWindow && windowManager.state.windows.isEmpty()
                )
            }
        }
    }

    /**
     * Closes EVERY open terminal (App-grid redesign: the Sessions overview's
     * task-manager card's "Close all").
     *
     * Each close goes through the same [binder.closeTerminal] hop the single
     * close uses. Part 15: closing the final session leaves the workspace
     * running with zero terminals — "close all" really closes all, and the
     * panel shows its empty state.
     *
     * Serialized into one job (a second tap while draining is ignored), and
     * the item list is snapshotted up front: terminals that exit on their own
     * mid-drain are skipped by the manager's idempotent close anyway.
     */
    fun closeAll() {
        val wsId = workspaceId ?: return
        if (closeAllJob?.isActive == true) return
        val targets = _items.value.map { it.terminalId }
        if (targets.isEmpty()) return
        Logger.i(TAG, "Closing ALL ${targets.size} terminals of $wsId")
        targets.forEach { terminalId ->
            windowManager.beginClose(terminalId)
        }
        _desktop.value = windowManager.state
        closeAllJob = viewModelScope.launch {
            targets.forEach { terminalId ->
                try {
                    binder?.closeTerminal(wsId, terminalId)
                } catch (e: Exception) {
                    Logger.w(TAG, "closeAll: closing $wsId/$terminalId failed: ${e.message}")
                } finally {
                    windowManager.finishClose(terminalId)
                    _desktop.value = windowManager.state
                }
            }
        }
    }

    /**
     * The overview's round "close idle" action. The ids come from the shared
     * [IdleTerminalPicker] classification the screen rendered, but every close
     * is re-probed here before it happens: a shell that started `vim` between
     * the tap and the probe raises the normal confirmation instead of being
     * killed. The loop is one job, because [requestClose] deliberately keeps a
     * single probe in flight and would cancel its own predecessors.
     */
    fun closeIdleWindows(terminalIds: List<String>) {
        val wsId = workspaceId ?: return
        val b = binder ?: return
        if (closeIdleJob?.isActive == true) return
        val targets = terminalIds.distinct().filter { id ->
            windowManager.state.window(id)?.isClosing == false
        }
        if (targets.isEmpty()) return
        Logger.i(TAG, "Closing ${targets.size} idle terminal(s) of $wsId")
        closeIdleJob = viewModelScope.launch {
            for (terminalId in targets) {
                val before = windowManager.state.window(terminalId) ?: continue
                if (before.isClosing) continue
                val pty = withContext(ioDispatcher) {
                    b.getPtySession(wsId, terminalId)
                }
                val foreground = if (pty != null && pty.isAlive) {
                    withContext(ioDispatcher) {
                        runCatching { pty.foregroundProcessName() }.getOrNull()
                    }
                } else {
                    null
                }
                val current = windowManager.state.window(terminalId) ?: continue
                if (current.isClosing) continue
                when (val decision = TerminalClosePolicy.decide(current.processState, foreground)) {
                    TerminalCloseDecision.CloseImmediately -> closeTerminal(terminalId)
                    is TerminalCloseDecision.RequiresConfirmation -> {
                        // A user program appeared after the card classified the
                        // session as idle. Ask now, and leave the remaining
                        // idle sessions for the next tap.
                        _closePrompt.value = TerminalClosePrompt(
                            terminalId = terminalId,
                            title = current.title,
                            foregroundProcess = decision.foregroundProcess
                        )
                        return@launch
                    }
                }
            }
        }
    }

    /** Drops the binder observation; the terminals themselves stay alive. */
    fun detachBinder() {
        workspaceId = null
        binder = null
        observeJob?.cancel()
        observeJob = null
        limitJob?.cancel()
        limitJob = null
        _maxTerminals.value = TerminalLimits.DEFAULT_PER_WORKSPACE
        identityJob?.cancel()
        identityJob = null
        previewJob?.cancel()
        previewJob = null
        overviewVisible = false
        previewScreenActive = false
        titleJobs.values.forEach { it.cancel() }
        titleJobs.clear()
        closeIdleJob?.cancel()
        closeIdleJob = null
        closeProbeJob?.cancel()
        closeProbeJob = null
        closeRequestSerial++
        _closePrompt.value = null
        _closedWindow.value = null
        clearPendingSelection()
        knownTerminalIds = emptySet()
        windowManager = TerminalWindowManager()
        _desktop.value = TerminalDesktopState()
        _items.value = emptyList()
        _isCreating.value = false
        clearCreateFailure()
    }

    override fun onCleared() {
        super.onCleared()
        detachBinder()
    }

    private companion object {
        const val TAG = "TerminalsViewModel"

        /** Targeted selection/identity trace; one line per state change, not per frame. */
        const val CHAIN_TAG = "TerminalChain"

        /** Overview preview cadence; fast enough to feel live, slow enough for /proc. */
        const val PREVIEW_POLL_MS = 900L
        const val PREVIEW_MAX_LINES = 14
        const val PREVIEW_MAX_CHARS = 2_400

        /**  ids: "T0" < "T1" < … < "T10" (numeric suffix, then lexicographic). */
        private val TERMINAL_ORDER: Comparator<TerminalItem> =
            compareBy<TerminalItem> { terminalNumber(it.terminalId) }.thenBy { it.terminalId }

        private fun terminalNumber(id: String): Int {
            val suffix = id.trimStart('T')
            val n = suffix.toIntOrNull()
            return n ?: Int.MAX_VALUE
        }

        // 2026-08-31 (compact session numbering): one shared build
        // path — sort by TERMINAL_ORDER, then derive the compact visible
        // label from the list position, so labels are always 1..N with no
        // gaps regardless of which internal ids are still alive.
        private fun toItems(terminals: Map<String, TerminalState>): List<TerminalItem> =
            terminals.map { (id, state) -> TerminalItem(id, state) }
                .sortedWith(TERMINAL_ORDER)
                .mapIndexed { index, item -> item.copy(displayLabel = compactLabel(index)) }

        private fun compactLabel(index: Int): String = "T${index + 1}"
    }
}
