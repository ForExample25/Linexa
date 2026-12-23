package com.fem.linexa.navigation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 *  (LNX038-NAV-02) wiring guard.
 *
 * [WorkspaceExitPolicyTest] proves the decision logic; this proves the policy is
 * what the `workspace/{id}` destination actually calls, and that the adapter
 * reads the real back stack instead of naming a destination. Like the other
 * `*SourceTest`s it is a structural check from source — the project has no
 * runnable Compose/NavController harness on every host — so it
 * guards against regression and is not evidence that Back works on a device.
 */
class WorkspaceExitWiringSourceTest {

    private val navGraph = source("com/fem/linexa/navigation/NavGraph.kt")
    private val workspaceExit = source("com/fem/linexa/navigation/WorkspaceExit.kt")

    /** Everything from the `workspace/{id}` composable's route literal to the end of the host. */
    private val workspaceDestination = navGraph.substringAfter("route = Routes.WORKSPACE,")

    @Test
    fun theWorkspaceDestinationLeavesThroughTheHistoryFollowingHelper() {
        assertTrue(
            "the workspace destination must be found",
            navGraph.contains("route = Routes.WORKSPACE,")
        )
        assertTrue(
            "onBack must call leaveWorkspace()",
            workspaceDestination.contains("onBack = { navController.leaveWorkspace() }")
        )
        assertFalse(
            "the workspace destination must not pop to a hardcoded tab",
            workspaceDestination.contains("popBackStack(Routes.WORKSPACES")
        )
        assertFalse(
            "the workspace destination must not pop to any hardcoded route",
            Regex("""popBackStack\(\s*Routes\.""").containsMatchIn(workspaceDestination)
        )
    }

    @Test
    fun theAdapterReadsTheRealBackStackAndPopsExactlyOneEntry() {
        assertTrue(workspaceExit.contains("currentBackStackEntry"))
        assertTrue(workspaceExit.contains("previousBackStackEntry"))
        assertEquals(
            "exactly one plain popBackStack() — the pop-to-previous branch",
            1,
            Regex("""popBackStack\(\)""").findAll(codeOnly(workspaceExit)).count()
        )
        assertFalse(
            "the adapter must not name a pop target",
            Regex("""popBackStack\(\s*[^)\s]""").containsMatchIn(codeOnly(workspaceExit))
        )
    }

    @Test
    fun theOnlyNavigateCallIsTheMissingHistoryFallback() {
        val code = codeOnly(workspaceExit)
        assertEquals(
            "navigate() is allowed only for the no-previous-destination fallback",
            1,
            Regex("""\bnavigate\(""").findAll(code).count()
        )
        val fallback = code.substringAfter("navigate(Routes.WORKSPACES)")
        assertTrue("fallback must replace the workspace entry", fallback.contains("inclusive = true"))
        assertTrue("fallback must stay singleTop (NAV-01)", fallback.contains("launchSingleTop = true"))
    }

    @Test
    fun theInstallFlowKeepsItsOwnRouteBasedReturn() {
        // Install is entered only from Workspaces; changing it is out of scope.
        val install = navGraph.substringAfter("route = Routes.INSTALL,").substringBefore("route = Routes.WORKSPACE,")
        assertTrue(install.contains("popBackStack(Routes.WORKSPACES, inclusive = false)"))
    }

    @Test
    fun nav01SingleTopIsPreservedOnEveryWorkspaceEntry() {
        val entries = Regex("""navigate\(Routes\.workspace\(""").findAll(navGraph).toList()
        assertEquals(
            "Workspaces, Activity, tablet sidebar, the Activity process-manager hand-off " +
                "and the install->diagnostics hand-off",
            5,
            entries.size
        )
        var singleTop = 0
        var popUpTo = 0
        for (entry in entries) {
            // The option block opens on the call line or the next one.
            val window = navGraph.substring(entry.range.first, minOf(entry.range.first + 160, navGraph.length))
            if (window.contains("launchSingleTop = true")) singleTop++
            else if (window.contains("popUpTo(Routes.WORKSPACES)")) popUpTo++
        }
        assertEquals("the four user/process-manager entry points keep NAV-01 singleTop", 4, singleTop)
        assertEquals("the install->diagnostics hand-off keeps its popUpTo", 1, popUpTo)
    }

    /** Strips `//` line comments and KDoc/block comments so assertions see code only. */
    private fun codeOnly(text: String): String =
        text.replace(Regex("""/\*[\s\S]*?\*/"""), "")
            .lines()
            .joinToString("\n") { it.substringBefore("//") }

    private fun source(relativePath: String): String =
        File(moduleRoot(), "src/main/java/$relativePath").readText()

    private fun moduleRoot(): File {
        val marker = "src/main/java/com/fem/linexa/MainActivity.kt"
        var dir: File? = File(requireNotNull(System.getProperty("user.dir")))
        while (dir != null) {
            if (File(dir, marker).exists()) return dir
            dir = dir.parentFile
        }
        error("module root not found from ${System.getProperty("user.dir")}")
    }
}
