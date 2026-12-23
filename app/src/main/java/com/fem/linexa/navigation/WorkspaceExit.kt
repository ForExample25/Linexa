package com.fem.linexa.navigation

import androidx.navigation.NavHostController

/**
 *  (LNX038-NAV-02): what "leave the workspace" means for the OUTER
 * back stack.
 *
 * Before this change the `workspace/{id}` destination exited with
 * `popBackStack(Routes.WORKSPACES, inclusive = false)` — a hardcoded target.
 * A workspace opened from the Activity tab (`[workspaces, activity, workspace]`)
 * therefore landed on Workspaces, skipping the entry the user actually came
 * from. The back stack already records the real origin, so the correction is
 * to pop ONE entry and let the stack decide where that lands, instead of
 * naming a destination or keeping a second, parallel history.
 *
 * The decision is a pure function of two route strings so that it can be
 * tested on the JVM without a `NavController` (which needs Android).
 */
internal sealed interface WorkspaceExit {

    /** The current destination is not a workspace (already left, or a nested screen): do nothing. */
    data object Ignore : WorkspaceExit

    /** A previous destination exists: pop the workspace and let the stack pick the origin. */
    data object PopToPrevious : WorkspaceExit

    /**
     * No previous destination exists (the workspace is the only entry — an
     * invalid or missing history). Popping would empty the stack and leave a
     * blank screen, so replace the workspace with the Workspaces tab instead.
     */
    data object ReplaceWithWorkspaces : WorkspaceExit
}

internal object WorkspaceExitPolicy {

    /**
     * @param currentRoute route of the top destination (`NavDestination.route`)
     * @param previousRoute route of the entry beneath it, or null if none
     *
     * Idempotent by construction: once the workspace has been popped the top
     * destination is no longer [Routes.WORKSPACE], so a second call (double tap
     * on the exit dialog, dialog + back press) is [WorkspaceExit.Ignore] and
     * can never pop the origin entry or leave the app.
     */
    fun decide(currentRoute: String?, previousRoute: String?): WorkspaceExit = when {
        currentRoute != Routes.WORKSPACE -> WorkspaceExit.Ignore
        previousRoute == null -> WorkspaceExit.ReplaceWithWorkspaces
        else -> WorkspaceExit.PopToPrevious
    }
}

/**
 * Leaves the current workspace destination, returning to whatever entry is
 * actually beneath it on the outer back stack.
 *
 * `previousBackStackEntry` skips nested-graph entries, so it is the previous
 * real destination. Nested workspace screens (desktop, files, packages …) live
 * on the workspace's own inner controller and never appear here.
 */
internal fun NavHostController.leaveWorkspace() {
    val current = currentBackStackEntry ?: return
    when (
        WorkspaceExitPolicy.decide(
            currentRoute = current.destination.route,
            previousRoute = previousBackStackEntry?.destination?.route
        )
    ) {
        WorkspaceExit.Ignore -> Unit
        WorkspaceExit.PopToPrevious -> popBackStack()
        WorkspaceExit.ReplaceWithWorkspaces -> navigate(Routes.WORKSPACES) {
            popUpTo(current.destination.id) { inclusive = true }
            launchSingleTop = true
        }
    }
}
