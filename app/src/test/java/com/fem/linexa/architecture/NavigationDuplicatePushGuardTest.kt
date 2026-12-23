package com.fem.linexa.architecture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 *  (LNX038-NAV-01) regression guard — a double tap must not push the
 * same destination twice.
 *
 * Navigation-Compose does not de-duplicate `navigate(route)`: a second tap that
 * lands before the first transition finishes pushes a second entry. On the
 * workspace-inner graph that also meant a second `hiltViewModel()` (the tool
 * ViewModels are scoped to the inner `NavBackStackEntry`) and a second
 * `attachBinder`, and it took two Back presses to leave.
 *
 * Like [TabTransitionGuardTest], this asserts a *wiring fact* from source: the
 * calls live inside private lambdas of a `NavHost`, and the project has no
 * Compose UI harness (Robolectric/Compose tests do not run on every host; see
 * ). It is a guard against regression, NOT evidence that the
 * behaviour works on a device.
 *
 * Every `.navigate(` call in the two graph files must either set
 * `launchSingleTop` or be a `popUpTo` navigation (the install →
 * diagnostics hand-off, which replaces the install entry).
 */
class NavigationDuplicatePushGuardTest {

    private val graphFiles = listOf(
        "com/fem/linexa/navigation/NavGraph.kt",
        "com/fem/linexa/ui/screens/workspace/WorkspaceNavGraph.kt"
    )

    @Test
    fun everyNavigateCallIsSingleTopOrPopUpTo() {
        val offenders = mutableListOf<String>()
        var inspected = 0
        for (path in graphFiles) {
            val lines = source(path).lines()
            lines.forEachIndexed { index, line ->
                if (!line.contains(".navigate(") && !Regex("""^\s*navigate\(""").containsMatchIn(line)) return@forEachIndexed
                val trimmed = line.trimStart()
                if (trimmed.startsWith("//") || trimmed.startsWith("*")) return@forEachIndexed
                inspected++
                // The option block opens on the call line or within the next few lines.
                val window = lines.subList(index, minOf(index + 5, lines.size)).joinToString("\n")
                if (!window.contains("launchSingleTop") && !window.contains("popUpTo")) {
                    offenders += "$path:${index + 1}: ${line.trim()}"
                }
            }
        }
        assertTrue("expected to inspect navigate() calls, found none", inspected > 0)
        assertTrue(
            "These navigate() calls can push a duplicate entry on a double tap; add " +
                "`{ launchSingleTop = true }` (LNX038-NAV-01):\n" + offenders.joinToString("\n"),
            offenders.isEmpty()
        )
    }

    @Test
    fun workspaceInnerToolDestinationsAreSingleTop() {
        val inner = source("com/fem/linexa/ui/screens/workspace/WorkspaceNavGraph.kt")
        for (route in listOf("DESKTOP", "PACKAGE_MANAGER", "FILE_MANAGER")) {
            val calls = Regex("""navigate\(WorkspaceRoutes\.$route\)""")
                .findAll(inner).count()
            val singleTopCalls =
                Regex("""navigate\(WorkspaceRoutes\.$route\)\s*\{\s*launchSingleTop = true\s*\}""")
                    .findAll(inner).count()
            assertTrue(
                "WorkspaceRoutes.$route must be pushed at least once",
                calls > 0
            )
            assertEquals(
                "every WorkspaceRoutes.$route push must set launchSingleTop " +
                    "(the workspace chrome and the G-3 command palette are both entry points)",
                calls,
                singleTopCalls
            )
        }
    }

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
