package com.fem.linexa.ui.screens.workspace

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 *  source pins — ADR-32: an app has no separate "Stop" action.
 *
 * An app runs inside a terminal; the only supported stop is the terminal
 * window's own **Close terminal**, which terminates that PTY's PRoot component
 * tree. A future **Restart app** must be close-then-launch, never a
 * pid/name signal. These pins fail the moment a Stop/Restart item or launcher
 * string is added without confronting that decision:
 *
 *  - [LauncherMenuPolicy] exposes no stop/restart/kill item and never reaches
 *    for `closeTerminal` itself;
 *  - no `launcher_*` string promises a stop or restart;
 *  - the ADR and the terminal feature doc state the same meaning as the UI's
 *    actual "Close terminal" label.
 */
class AppStopSemanticsSourceTest {

    private lateinit var root: File

    @Before
    fun locate() {
        val marker = "src/main/java/com/fem/linexa/ui/screens/workspace/WorkspaceScreen.kt"
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            if (File(dir, marker).exists()) {
                root = dir
                return
            }
            dir = dir.parentFile
        }
        root = File(".")
    }

    private fun src(p: String) = File(root, "src/main/java/com/fem/linexa/$p").readText()
    private fun res(p: String) = File(root, "src/main/res/$p").readText()

    /**
     * Tests run with the module directory (`.../app`) as `user.dir`, while the
     * ADR register lives at the repository root. Walk up until the requested
     * repo-relative path exists instead of assuming one level.
     */
    private fun repoFile(path: String): File {
        var dir: File? = root
        while (dir != null) {
            val candidate = File(dir, path)
            if (candidate.exists()) return candidate
            dir = dir.parentFile
        }
        return File(root, path)
    }

    @Test
    fun `the launcher menu has no app-level stop or restart action`() {
        val policy = src("ui/screens/workspace/LauncherMenuPolicy.kt")
        val items = policy.substringAfter("enum class Item {").substringBefore("}")

        listOf("STOP", "RESTART", "KILL", "TERMINATE", "FORCE_STOP").forEach { forbidden ->
            assertFalse(
                "ADR-32: $forbidden must not exist before close-then-launch is designed (P6-03)",
                Regex("\\b$forbidden\\b").containsMatchIn(items)
            )
        }
        assertFalse(
            "the launcher menu must not borrow the terminal's close affordance",
            policy.contains("closeTerminal")
        )
    }

    @Test
    fun `no launcher string promises an app stop or restart`() {
        val en = res("values/strings.xml")
        val names = Regex("""<string name="([^"]+)"""")
            .findAll(en)
            .map { it.groupValues[1] }
            .toList()

        val offenders = names.filter { name ->
            name.startsWith("launcher_") &&
                Regex("(stop|restart|kill|terminate)", RegexOption.IGNORE_CASE)
                    .containsMatchIn(name)
        }
        assertTrue(
            "ADR-32 forbids an app-level Stop/Restart label until P6-03: $offenders",
            offenders.isEmpty()
        )
    }

    @Test
    fun `the close affordance and the decision use the same words`() {
        val adr = repoFile("docs/decisions/ADR_REGISTER.md").readText()
        assertTrue(adr.contains("ADR-32 — \"Stop app\" means closing its terminal"))
        assertTrue(adr.contains("close the app's representative terminal"))
        assertTrue(
            "Restart must be defined as close-then-launch",
            adr.contains("close-then-launch")
        )

        val doc = repoFile("docs/features/TERMINAL_AND_LINUX_RUNTIME.md").readText()
        assertTrue(doc.contains("There is no app-level \"Stop\" action"))
        assertTrue(doc.contains("**Close terminal** is the only stop affordance"))

        val en = res("values/strings.xml")
        assertTrue(
            "the app's only close affordance must keep naming itself Close",
            en.contains("<string name=\"workspace_close_terminal\">Close terminal</string>")
        )
        assertTrue(en.contains("<string name=\"terminal_window_close_title\">Close terminal window?</string>"))
    }
}
