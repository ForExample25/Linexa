package com.fem.linexa.navigation

import com.fem.linexa.ui.screens.workspace.WorkspaceRoutes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Leaving a workspace follows the real back-stack history instead of a
 * hardcoded destination.
 *
 * WHAT THIS PROVES, AND WHAT IT DOES NOT.
 * [WorkspaceExitPolicy.decide] is production code and is tested directly. The
 * back stacks below are built by a deliberately small model of the outer graph
 * ([tabSwitch], [pushSingleTop], [leave]); the model encodes how
 * `navigateHavenTab` (`popUpTo(start){saveState}` + `launchSingleTop`) and
 * `launchSingleTop` shape the stack, as read from `NavGraph.kt`. It is NOT
 * `NavController`: nothing here executes Navigation-Compose, so these tests pin
 * the decision logic and the "pop one entry, land on the origin" contract, not
 * Navigation's runtime behaviour. Device verification is still required.
 *
 * The app has no "Dashboard" route; its three top-level destinations are
 * Workspaces, Activity and Settings, and the "Dashboard" case in the task
 * is covered for every one of them (see [everyTopLevelOriginIsRestoredExactly]).
 */
class WorkspaceExitPolicyTest {

    private val workspaces = Routes.WORKSPACES
    private val activity = Routes.ACTIVITY
    private val settings = Routes.SETTINGS
    private val workspace = Routes.WORKSPACE

    // --- model of the outer back stack -------------------------------------

    /** `navigateHavenTab`: the start destination is always the bottom entry; a tab sits directly above it. */
    private fun tabSwitch(target: String): List<String> =
        if (target == workspaces) listOf(workspaces) else listOf(workspaces, target)

    /** `navigate(route) { launchSingleTop = true }` — a repeat of the top route does not stack. */
    private fun pushSingleTop(stack: List<String>, route: String): List<String> =
        if (stack.lastOrNull() == route) stack else stack + route

    /** Applies one `leaveWorkspace()` to [stack] exactly as the adapter does. */
    private fun leave(stack: List<String>): List<String> {
        val action = WorkspaceExitPolicy.decide(
            currentRoute = stack.lastOrNull(),
            previousRoute = stack.getOrNull(stack.size - 2)
        )
        return when (action) {
            WorkspaceExit.Ignore -> stack
            WorkspaceExit.PopToPrevious -> stack.dropLast(1)
            WorkspaceExit.ReplaceWithWorkspaces -> listOf(workspaces)
        }
    }

    // --- the three required journeys ----------------------------------------

    @Test
    fun `Workspaces to workspace and back returns to Workspaces`() {
        val before = tabSwitch(workspaces)
        val inside = pushSingleTop(before, workspace)

        assertEquals(listOf(workspaces, workspace), inside)
        assertEquals(before, leave(inside))
    }

    @Test
    fun `Activity to workspace and back returns to Activity not Workspaces`() {
        val before = tabSwitch(activity)
        val inside = pushSingleTop(before, workspace)

        assertEquals(listOf(workspaces, activity, workspace), inside)
        val after = leave(inside)
        assertEquals(before, after)
        assertEquals(activity, after.last())
        assertNotEquals("the old hardcoded target", listOf(workspaces), after)
    }

    @Test
    fun `Settings to workspace and back returns to Settings`() {
        val before = tabSwitch(settings)
        val after = leave(pushSingleTop(before, workspace))

        assertEquals(before, after)
        assertEquals(settings, after.last())
    }

    @Test
    fun `every top-level origin is restored exactly`() {
        for (origin in listOf(workspaces, activity, settings)) {
            val before = tabSwitch(origin)
            assertEquals("origin $origin", before, leave(pushSingleTop(before, workspace)))
        }
    }

    @Test
    fun `leaving never lands on a destination that was not in the history`() {
        for (origin in listOf(workspaces, activity, settings)) {
            val inside = pushSingleTop(tabSwitch(origin), workspace)
            val after = leave(inside)
            assertTrue("origin $origin: $after must be a prefix of $inside", inside.take(after.size) == after)
            if (origin != workspaces) {
                assertFalse("origin $origin must not jump to Workspaces", after.last() == workspaces)
            }
        }
    }

    // --- direct entry ---------------------------------------------------------

    @Test
    fun `direct entry with a start destination beneath returns to it`() {
        // Shape of a deep link whose synthesized stack contains the start destination.
        assertEquals(listOf(workspaces), leave(listOf(workspaces, workspace)))
    }

    @Test
    fun `direct entry with no previous destination is replaced by Workspaces`() {
        assertEquals(
            WorkspaceExit.ReplaceWithWorkspaces,
            WorkspaceExitPolicy.decide(currentRoute = workspace, previousRoute = null)
        )
        val after = leave(listOf(workspace))
        assertEquals(listOf(workspaces), after)
        assertTrue("the stack must never be left empty", after.isNotEmpty())
    }

    // --- repeated entry -------------------------------------------------------

    @Test
    fun `repeated workspace entry does not stack and needs a single exit`() {
        val once = pushSingleTop(tabSwitch(activity), workspace)
        val twice = pushSingleTop(once, workspace)

        assertEquals("NAV-01 singleTop keeps one entry", once, twice)
        assertEquals(tabSwitch(activity), leave(twice))
    }

    @Test
    fun `a second exit is a no-op and cannot pop the origin or empty the stack`() {
        val inside = listOf(workspaces, activity, workspace)
        val first = leave(inside)
        val second = leave(first)
        val third = leave(second)

        assertEquals(listOf(workspaces, activity), first)
        assertEquals("double tap / dialog + back must not pop Activity", first, second)
        assertEquals(first, third)
        assertEquals(WorkspaceExit.Ignore, WorkspaceExitPolicy.decide(first.last(), first.getOrNull(first.size - 2)))
    }

    @Test
    fun `repeated exits always terminate outside a workspace with a non-empty stack`() {
        val stacks = listOf(
            listOf(workspaces, workspace),
            listOf(workspaces, activity, workspace),
            listOf(workspaces, settings, workspace),
            listOf(workspace),
            // pathological: a workspace beneath a workspace must still terminate
            listOf(workspaces, workspace, workspace)
        )
        for (start in stacks) {
            var stack = start
            var steps = 0
            while (stack.last() == workspace) {
                stack = leave(stack)
                steps++
                assertTrue("exit loop on $start", steps <= start.size)
            }
            assertTrue("empty stack from $start", stack.isNotEmpty())
        }
    }

    // --- nested workspace destinations ---------------------------------------

    @Test
    fun `nested workspace destinations never pop the outer stack`() {
        // Desktop / packages / files / tasks live on the workspace's own inner
        // controller; if one of their routes ever reached the outer policy it
        // must be ignored rather than popping the workspace entry.
        val nested = listOf(
            WorkspaceRoutes.SHORTCUTS,
            WorkspaceRoutes.DESKTOP,
            WorkspaceRoutes.PACKAGE_MANAGER,
            WorkspaceRoutes.FILE_MANAGER
        )
        for (route in nested) {
            assertEquals(route, WorkspaceExit.Ignore, WorkspaceExitPolicy.decide(route, workspace))
        }
    }

    @Test
    fun `non-workspace destinations are ignored`() {
        for (route in listOf(workspaces, activity, settings, Routes.ABOUT, Routes.DEVICE_INFO, Routes.INSTALL)) {
            assertEquals(route, WorkspaceExit.Ignore, WorkspaceExitPolicy.decide(route, workspaces))
        }
    }

    // --- invalid or missing history ------------------------------------------

    @Test
    fun `missing or blank current route is ignored`() {
        assertEquals(WorkspaceExit.Ignore, WorkspaceExitPolicy.decide(null, null))
        assertEquals(WorkspaceExit.Ignore, WorkspaceExitPolicy.decide(null, workspaces))
        assertEquals(WorkspaceExit.Ignore, WorkspaceExitPolicy.decide("", workspaces))
        assertEquals(emptyList<String>(), leave(emptyList()))
    }

    @Test
    fun `any non-null previous route pops to it`() {
        // The policy trusts the stack. It does not special-case which tab is
        // beneath; that is exactly what "follow the actual history" means.
        for (previous in listOf(workspaces, activity, settings)) {
            assertEquals(
                previous,
                WorkspaceExit.PopToPrevious,
                WorkspaceExitPolicy.decide(workspace, previous)
            )
        }
    }

    // --- restoration -----------------------------------------------------------

    @Test
    fun `a restored stack behaves identically because the policy is stateless`() {
        // After process death or a configuration change Navigation restores the
        // back stack and nothing else is remembered here. The decision is a pure
        // function of (current, previous), so an equal stack gives an equal result.
        val original = listOf(workspaces, activity, workspace)
        val restored = original.toList()
        assertEquals(leave(original), leave(restored))
        assertEquals(tabSwitch(activity), leave(restored))
    }
}
