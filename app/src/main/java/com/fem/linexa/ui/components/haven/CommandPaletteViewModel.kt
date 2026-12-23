package com.fem.linexa.ui.components.haven

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.fem.linexa.domain.workspace.WorkspaceRepository
import com.fem.linexa.domain.workspace.WorkspaceStatus
import com.fem.linexa.service.runtime.RuntimeLifecycleManager
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

/** One row the command bar may target, reduced to the two fields the rule reads. */
internal data class CommandWorkspaceCandidate(
    val id: String,
    val status: WorkspaceStatus
)

/**
 * Picks the workspace for the Prompt Native command bar's `files`, `pkg` and
 * `term` verbs (decision D1 / G-3).
 *
 * Order of preference, newest-first as the DAO returns rows:
 *  1. the workspace whose runtime is active, if it still exists;
 *  2. the newest launchable workspace ([WorkspaceStatus.Ready] or
 *     [WorkspaceStatus.Installed]) — a just-imported or broken row must not
 *     shadow a usable one;
 *  3. the newest row of any state, so the screen can show its own blocked or
 *     loading state rather than the bar pretending nothing exists.
 *
 * A bar verb is navigation, never execution: this class only names an existing
 * workspace row, and [CommandHost.onOpenWorkspaceArea] navigates the workspace
 * graph at that row's existing Files / Packages / Terminal destination.
 */
@HiltViewModel
class CommandPaletteViewModel @Inject constructor(
    workspaceRepository: WorkspaceRepository,
    runtimeLifecycleManager: RuntimeLifecycleManager,
) : ViewModel() {

    val targetWorkspaceId: StateFlow<String?> = combine(
        workspaceRepository.observeAll().map { rows ->
            rows.map { CommandWorkspaceCandidate(it.id, it.status) }
        },
        runtimeLifecycleManager.activeWorkspaceId
    ) { candidates, activeWorkspaceId ->
        resolveCommandWorkspace(activeWorkspaceId, candidates)
    }
        .distinctUntilChanged()
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = null
        )
}

/**
 * Pure selection rule, kept out of the ViewModel so the precedence is pinned
 * without a Room database or Hilt graph.
 */
internal fun resolveCommandWorkspace(
    activeWorkspaceId: String?,
    candidates: List<CommandWorkspaceCandidate>
): String? {
    if (activeWorkspaceId != null && candidates.any { it.id == activeWorkspaceId }) {
        return activeWorkspaceId
    }
    return candidates
        .firstOrNull {
            it.status == WorkspaceStatus.Ready || it.status == WorkspaceStatus.Installed
        }
        ?.id
        ?: candidates.firstOrNull()?.id
}
