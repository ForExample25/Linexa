package com.fem.linexa.ui.screens.settings

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 *  structural pins. Compose has no UI-test harness in this repo, so
 * the wiring of the terminal-limit stepper is asserted against the source; the
 * pure warning boundary is covered by [PhantomLimitPresentationTest] and the
 * read/write behaviour by [com.fem.linexa.ui.settings.AppSettingsStateTest].
 *
 * The defect class this guards against: a settings control that persists
 * a value nobody reads, or a pure policy that compiles but is never called.
 */
class TerminalLimitSettingsSourceTest {

    private lateinit var moduleRoot: File

    @Before
    fun locateModuleRoot() {
        val marker = File("src/main/java/com/fem/linexa/MainActivity.kt")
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

    private val screen get() =
        source("src/main/java/com/fem/linexa/ui/screens/settings/SettingsScreen.kt")
    private val state get() =
        source("src/main/java/com/fem/linexa/ui/settings/AppSettingsState.kt")
    private val controls get() =
        source("src/main/java/com/fem/linexa/ui/components/haven/HavenControls.kt")

    @Test
    fun theSettingsRowReadsAndWritesTheRepositoryBackedLimit() {
        assertTrue(screen.contains("appSettings.terminalLimit.collectAsState()"))
        assertTrue(screen.contains("TerminalLimitRow("))
        assertTrue(screen.contains("onValueChange = appSettings::setTerminalLimit"))
        assertTrue(screen.contains("value = terminalLimit"))
        assertTrue(state.contains("settingsRepository.observeTerminalLimit()"))
        assertTrue(state.contains("settingsRepository.setTerminalLimit(clamped)"))
        assertTrue(state.contains("TerminalLimits.clampPerWorkspace"))
    }

    @Test
    fun theStepperIsBoundedByTheSameConstantsTheRuntimeUses() {
        assertTrue(screen.contains("canIncrement = value < TerminalLimits.MAX_PER_WORKSPACE"))
        assertTrue(screen.contains("canDecrement = value > TerminalLimits.MIN_PER_WORKSPACE"))
        assertTrue(
            "the description must state the real range, not hard-code one",
            screen.contains("R.string.terminal_limit_settings_desc")
        )
    }

    @Test
    fun theWarningUsesThePurePolicyAndLinksToTheExistingGuidance() {
        assertTrue(screen.contains("showsTerminalLimitPhantomWarning(Build.VERSION.SDK_INT, terminalLimit)"))
        assertTrue(screen.contains("R.string.terminal_limit_phantom_title"))
        assertTrue(screen.contains("R.string.terminal_limit_phantom_message"))
        assertTrue(screen.contains("animateScrollToItem(ACCESS_SETTINGS_ITEM_INDEX)"))
        assertTrue(
            "the warning must link to Access, where the existing guidance lives",
            screen.contains("private const val ACCESS_SETTINGS_ITEM_INDEX = 3")
        )
    }

    @Test
    fun theStepperExposesAccessibleIncrementAndDecrementActions() {
        assertTrue(screen.contains("decrementContentDescription = stringResource(R.string.terminal_limit_decrease)"))
        assertTrue(screen.contains("incrementContentDescription = stringResource(R.string.terminal_limit_increase)"))
        assertTrue(controls.contains("contentDescription = decrementContentDescription"))
        assertTrue(controls.contains("contentDescription = incrementContentDescription"))
    }

    @Test
    fun bothLocalesCarryEverySettingsString() {
        val en = source("src/main/res/values/strings.xml")
        val fa = source("src/main/res/values-fa/strings.xml")
        listOf(
            "terminal_limit_settings_title",
            "terminal_limit_settings_desc",
            "terminal_limit_decrease",
            "terminal_limit_increase",
            "terminal_limit_phantom_title",
            "terminal_limit_phantom_message"
        ).forEach { key ->
            assertTrue("EN missing $key", en.contains("name=\"$key\""))
            assertTrue("FA missing $key", fa.contains("name=\"$key\""))
        }
    }
}
