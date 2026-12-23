package com.fem.linexa.ui.theme

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Dual design system — "switching style is one recomposition".
 *
 * A JVM harness cannot drive a device, so these pin the structural reasons a
 * switch cannot lose state. The on-device checks (open terminal / running
 * install / download / file-manager selection survive a switch) are not
 * claimed as run.
 */
class StyleSwitchStatePreservationTest {

    private lateinit var main: File

    @Before
    fun locate() {
        var dir: File? = File(System.getProperty("user.dir"))
        while (dir != null) {
            if (File(dir, "src/main/java/com/fem/linexa").isDirectory) { main = File(dir, "src/main/java/com/fem/linexa"); return }
            if (File(dir, "app/src/main/java/com/fem/linexa").isDirectory) { main = File(dir, "app/src/main/java/com/fem/linexa"); return }
            dir = dir.parentFile
        }
        error("module root not found")
    }

    private fun code(path: String) = File(main, path).readText().lineSequence()
        .filterNot { val t = it.trimStart(); t.startsWith("*") || t.startsWith("/*") || t.startsWith("//") }
        .joinToString("\n")

    @Test
    fun theThemeNeverKeysTheContentOnTheStyle() {
        val theme = code("ui/theme/Theme.kt")
        assertFalse("key(designStyle) would reset every remembered state", Regex("""\bkey\s*\(""").containsMatchIn(theme))
        assertFalse(theme.contains("rememberSaveable"))
        // remember() may key the palette on the style, never the content.
        assertTrue(theme.contains("remember(designStyle, darkTheme, colorTheme)"))
    }

    @Test
    fun theRootNeverRecreatesOrRestartsAnything() {
        listOf("MainActivity.kt", "ui/settings/AppSettingsState.kt", "ui/components/haven/HavenDesignStyleSelector.kt").forEach {
            val text = code(it)
            assertFalse("$it recreate()", text.contains("recreate()"))
            assertFalse("$it startActivity", text.contains("startActivity("))
            assertFalse("$it restart", Regex("""(?i)restartApp|Process\.killProcess""").containsMatchIn(text))
        }
    }

    @Test
    fun theStyleSetterOnlyWritesTheSetting() {
        val state = code("ui/settings/AppSettingsState.kt")
        val body = state.substringAfter("fun setDesignStyle").substringBefore("\n    }")
        assertTrue(body.contains("settingsRepository.setDesignStyle") || body.contains("repository.setDesignStyle") || body.contains("setDesignStyle("))
        listOf("Service", "Runtime", "Terminal", "Installer", "Download").forEach {
            assertFalse("setDesignStyle must not touch $it", body.contains(it))
        }
    }

    @Test
    fun noBusinessLogicLayerKnowsAboutTheStyle() {
        // Services, runtime, installer, data layers are style-agnostic. The only
        // legitimate data-layer reference is the settings persistence itself.
        val layers = listOf("service", "core", "domain/workspace", "data")
        val offenders = layers.map { File(main, it) }.filter { it.isDirectory }
            .flatMap { dir -> dir.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList() }
            .filter {
                val p = it.path.replace('\\', '/')
                !p.contains("/data/settings/") && !p.contains("/domain/settings/")
            }
            .filter { Regex("""\b(DesignStyle|HavenStyle|DesignTokens)\b""").containsMatchIn(it.readText()) }
            .map { it.name }
        assertTrue("business layers must stay style-agnostic: $offenders", offenders.isEmpty())
    }

    @Test
    fun theTerminalHostAndEmulatorNeverReadTheStyle() {
        val terminalFiles = File(main, "ui/screens/terminal").walkTopDown()
            .filter { it.isFile && it.extension == "kt" }.toList()
        val offenders = terminalFiles.filter {
            Regex("""\b(DesignStyle|HavenStyle|DesignTokens|LocalDesignTokens)\b""").containsMatchIn(it.readText())
        }.map { it.name }
        assertTrue("terminal screens consume primitives only: $offenders", offenders.isEmpty())
    }
}
