package com.fem.linexa.ui.screens.terminal

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 *  structural pins. Compose has no UI-test harness in this repo,
 * so the wiring between the cap dialog, the shared picker and the Sessions
 * header is asserted against the source. The behavioural halves are covered by
 * [IdleTerminalPickerTest] and the cap test in [TerminalsViewModelTest].
 */
class TerminalCapUxSourceTest {

    private lateinit var moduleRoot: File

    @Before
    fun locateModuleRoot() {
        val marker = File("src/main/java/com/fem/linexa/domain/terminal/IdleTerminalPicker.kt")
        var dir: File? = File(System.getProperty("user.dir"))
        while (dir != null) {
            if (File(dir, marker.path).exists()) {
                moduleRoot = dir
                return
            }
            dir = dir.parentFile
        }
        moduleRoot = File(".")
    }

    private fun source(relative: String): String = File(moduleRoot, relative).readText()

    private val panel get() = source("src/main/java/com/fem/linexa/ui/screens/terminal/WorkspaceTerminalPanel.kt")
    private val viewModel get() = source("src/main/java/com/fem/linexa/ui/screens/terminal/TerminalsViewModel.kt")

    @Test
    fun theCapDialogListsProbedIdleShellsAndClosesThroughTheViewModel() {
        assertTrue(panel.contains("TerminalLimitDialog("))
        assertTrue(panel.contains("idleTerminals = idleTerminals"))
        assertTrue(panel.contains("probing = probingIdleTerminals"))
        assertTrue(panel.contains("onCloseIdle = terminalsViewModel::closeIdleTerminal"))
        assertTrue(panel.contains("terminal_limit_none_idle"))
        assertTrue(panel.contains("terminal_limit_check_again"))
        assertTrue("no automatic close path may be added", !panel.contains("LaunchedEffect(idleTerminals)"))
    }

    @Test
    fun thePickerIsPureAndReusesTheSharedClosePolicy() {
        val picker = source("src/main/java/com/fem/linexa/domain/terminal/IdleTerminalPicker.kt")
        assertTrue(picker.contains("TerminalClosePolicy.decide("))
        assertTrue(picker.contains("TerminalState.Running"))
        assertTrue(picker.contains("fun pick("))
    }

    @Test
    fun theViewModelProbesOffMainAndOnlyClosesTheChosenId() {
        assertTrue(viewModel.contains("fun refreshIdleTerminals()"))
        assertTrue(viewModel.contains("withContext(ioDispatcher)"))
        assertTrue(viewModel.contains("IdleTerminalPicker.pick(candidates)"))
        assertTrue(viewModel.contains("fun closeIdleTerminal(terminalId: String)"))
        assertTrue(viewModel.contains("requestClose(terminalId)"))
        assertTrue(viewModel.contains("e is TerminalLimitReachedException"))
    }

    @Test
    fun theLauncherSurfacesTheTypedCapFailureWithALocalizedPath() {
        val launcherVm = source("src/main/java/com/fem/linexa/ui/screens/workspace/AppLauncherViewModel.kt")
        val launcherUi = source("src/main/java/com/fem/linexa/ui/screens/workspace/AppLauncherSegment.kt")
        assertTrue(launcherVm.contains("data class CapReached(val limit: Int"))
        assertTrue(launcherVm.contains("AppLaunchState.CapReached(e.limit)"))
        assertTrue(launcherVm.contains("GlobalTerminalLimitReachedException"))
        assertTrue(launcherUi.contains("launcher_cap_reached_message"))
        assertTrue(launcherUi.contains("launcher_global_cap_reached_message"))
        assertTrue(launcherUi.contains("clearLaunchState"))
    }

    @Test
    fun sessionsShowsCapacityFromTheRuntimeAndLiveProcessCount() {
        val sessionsVm = source("src/main/java/com/fem/linexa/ui/screens/workspace/SessionsViewModel.kt")
        val sessionsUi = source("src/main/java/com/fem/linexa/ui/screens/workspace/SessionsSegment.kt")
        assertTrue(sessionsVm.contains("terminalSlotsMax"))
        assertTrue(sessionsVm.contains("maxTerminalsPerWorkspace"))
        assertTrue(sessionsUi.contains("sessions_terminal_capacity"))
        assertTrue(sessionsUi.contains("sessions_processes_count"))
    }

    @Test
    fun bothLocalesCarryEveryNewString() {
        val en = source("src/main/res/values/strings.xml")
        val fa = source("src/main/res/values-fa/strings.xml")
        listOf(
            "terminal_limit_title",
            "terminal_global_limit_reached",
            "terminal_limit_cap_message",
            "terminal_limit_checking",
            "terminal_limit_none_idle",
            "terminal_limit_idle_hint",
            "terminal_limit_close_idle",
            "terminal_limit_close_idle_description",
            "terminal_limit_check_again",
            "launcher_cap_reached_message",
            "launcher_global_cap_reached_message",
            "sessions_terminal_capacity"
        ).forEach { key ->
            assertTrue("EN missing $key", en.contains("name=\"$key\""))
            assertTrue("FA missing $key", fa.contains("name=\"$key\""))
        }
    }

    /**
     * the cap message must interpolate the *actual* limit the runtime
     * enforced, not a baked-in 5. Both the per-workspace and the global string
     * therefore keep exactly one `%1$d` argument in each locale.
     */
    @Test
    fun capMessagesKeepTheirLimitPlaceholderInBothLocales() {
        val locales = mapOf(
            "EN" to source("src/main/res/values/strings.xml"),
            "FA" to source("src/main/res/values-fa/strings.xml")
        )
        listOf("terminal_limit_reached", "terminal_global_limit_reached").forEach { key ->
            locales.forEach { (locale, xml) ->
                val value = Regex("<string name=\"$key\">(.*?)</string>")
                    .find(xml)?.groupValues?.get(1)
                assertTrue("$locale $key is missing", value != null)
                assertTrue("$locale $key must keep %1\$d: $value", value!!.contains("%1\$d"))
            }
        }
    }
}
