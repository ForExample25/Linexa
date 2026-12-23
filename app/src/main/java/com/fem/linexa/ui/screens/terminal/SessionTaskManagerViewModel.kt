package com.fem.linexa.ui.screens.terminal

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.fem.linexa.core.logging.Logger
import com.fem.linexa.data.resource.AndroidProcFsReader
import com.fem.linexa.data.resource.ProcFsReader
import com.fem.linexa.data.resource.ProcessSignals
import com.fem.linexa.data.resource.terminateIfSameProcess
import com.fem.linexa.domain.resource.WorkspaceProcessSample
import com.fem.linexa.ui.misc.ProcessPolling
import com.fem.linexa.ui.misc.WorkspaceProcessSampler
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * Drives the Sessions overview's task-manager card (App-grid redesign) — the
 * per-process half of the workspace's resource picture.
 *
 * The tree-level CPU/RAM numbers keep coming from the existing
 * [com.fem.linexa.ui.components.WorkspacePerformanceViewModel]; this VM owns
 * only what that one deliberately does not model: every workspace member,
 * including independently launched terminals and detached daemons
 * ([ResourceMonitor.snapshot]), and the per-row terminate action.
 *
 * Polling discipline is inherited from the performance VM's contract: the
 * sampler walks `/proc` and reads several files per process, so collection
 * runs ONLY while the overview is on screen — [start] from the composable's
 * LaunchedEffect, [stop] from its DisposableEffect. A kill does not need the
 * loop; it patches the state directly (the next tick overwrites it anyway).
 *
 * the read itself comes from the shared [WorkspaceProcessSampler], keyed
 * by this session's root pid. If the performance panel observes the same pid,
 * both screens share one `/proc` walk per interval instead of running two
 * independent loops.
 */
@HiltViewModel
class SessionTaskManagerViewModel @Inject constructor(
    private val sampler: WorkspaceProcessSampler,
    private val processSignals: ProcessSignals,
    private val procFs: ProcFsReader = AndroidProcFsReader()
) : ViewModel() {

    data class State(
        val processes: List<WorkspaceProcessSample> = emptyList(),
        /** True while the first sample is still in flight. */
        val loading: Boolean = false,
        /** Set when the last read answered nothing at all (unreadable /proc). */
        val unavailable: Boolean = false
    )

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    private var pollJob: Job? = null
    private var currentPid: Int? = null

    /**
     * Begin polling the tree rooted at [rootPid]. Safe to call repeatedly with
     * the same pid (recomposition does not restart the series — the CPU
     * baselines survive); a new pid resets the list.
     */
    fun start(rootPid: Int) {
        if (rootPid <= 0) {
            stop()
            _state.value = State()
            return
        }
        if (currentPid == rootPid && pollJob?.isActive == true) return
        if (currentPid != rootPid) {
            _state.value = State(loading = true)
        }
        currentPid = rootPid
        pollJob?.cancel()
        pollJob = viewModelScope.launch {
            sampler.snapshots(listOf(rootPid)).collect { snapshot ->
                // null is the sampler's "no reading yet" initial value; the
                // state stays loading instead of flashing an unavailable card.
                if (snapshot == null) return@collect
                val processes = snapshot.processes
                _state.update {
                    State(
                        processes = processes,
                        loading = false,
                        unavailable = processes.isEmpty()
                    )
                }
            }
        }
    }

    /** Stop polling (overview dismissed). The last reading stays for the return. */
    fun stop() {
        pollJob?.cancel()
        pollJob = null
    }

    /**
     * Sends SIGTERM to [pid] and reflects the intent in the list immediately —
     * the row is marked terminating rather than left looking alive until the
     * next tick proves otherwise. The workspace root is refused (its lifecycle
     * belongs to the session controls, not a process row).
     */
    fun terminate(sample: WorkspaceProcessSample) {
        if (sample.isRoot || currentPid == null) return
        if (!processSignals.terminateIfSameProcess(procFs, sample.pid, sample.startTimeTicks)) return
        _state.update { current ->
            current.copy(
                processes = current.processes.filterNot { it.pid == sample.pid }
            )
        }
    }

    override fun onCleared() {
        pollJob?.cancel()
        Logger.d(TAG, "cleared")
        super.onCleared()
    }

    companion object {
        private const val TAG = "SessionTaskManagerVm"

        /**
         * 2 s — the sampler's interval. The per-process read is one `stat` +
         * one memory read per member; at task-manager scale (a workspace tree,
         * not the whole device) that stays negligible.
         * the one shared [ProcessPolling] constant. Since
         *  [WorkspaceProcessSampler] owns the actual cadence; this
         * constant declares what that cadence is.
         */
        const val POLL_INTERVAL_MS = ProcessPolling.INTERVAL_MS
    }
}
