package com.fem.linexa.ui.theme

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Dual design system — the structural pins (phase P2 onward).
 *
 *  1. No screen branches on the style. Style branching lives only in the token
 *     layer (`ui/theme/haven`) and the skin-aware primitives
 *     (`ui/components/haven`). A screen that needs a branch is missing a
 *     primitive parameter.
 *  2. The style layer never reaches the terminal host or the emulator
 *     (`HavenTerminalColorSeparationSourceTest` intent).
 *  3. No WebView / HTML asset / mock shell crept in from the concept files.
 *  4. Switching style never recreates the Activity.
 */
class DesignStyleSourceTest {

    private lateinit var main: File

    @Before
    fun locate() {
        var dir: File? = File(System.getProperty("user.dir"))
        while (dir != null) {
            val candidate = File(dir, "src/main/java/com/fem/linexa")
            if (candidate.isDirectory) {
                main = candidate
                return
            }
            val nested = File(dir, "app/src/main/java/com/fem/linexa")
            if (nested.isDirectory) {
                main = nested
                return
            }
            dir = dir.parentFile
        }
        error("module root not found")
    }

    private fun kotlinFilesUnder(rel: String): List<File> =
        File(main, rel).walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()

    private val styleBranch = Regex(
        """(designStyle\s*==|designStyle\s*!=|DesignStyle\.(PROMPT_NATIVE|HAVEN_EVOLVED)|HavenStyle\.isPromptNative|LocalDesignStyle\.current|tokens\.isPromptNative|NavKind\.|MotionFeel\.)"""
    )

    @Test
    fun noScreenBranchesOnTheDesignStyle() {
        val offenders = kotlinFilesUnder("ui/screens").filter { styleBranch.containsMatchIn(it.readText()) }
        assertTrue(
            "screens must not branch on the style (add a primitive parameter instead): " +
                offenders.joinToString { it.name },
            offenders.isEmpty()
        )
    }

    @Test
    fun theStyleLayerNeverReachesTheTerminalHostOrEmulator() {
        val forbidden = listOf("com.termux", "TerminalColors", "mCurrentColors", "COLOR_INDEX_")
        listOf("ui/theme/haven/DesignTokens.kt", "ui/components/haven/HavenStyleSkin.kt")
            .map { File(main, it) }
            .filter { it.isFile }
            .forEach { file ->
                forbidden.forEach {
                    assertTrue("${file.name} must not reference $it", !file.readText().contains(it))
                }
            }
    }

    @Test
    fun noWebViewOrHtmlPrototypeIsEmbedded() {
        val offenders = kotlinFilesUnder("ui").filter {
            val t = it.readText()
            t.contains("android.webkit.WebView") && t.contains("linexa-05-prompt-native") ||
                t.contains("file:///android_asset/linexa-")
        }
        assertTrue("concept HTML must never ship in the app: ${offenders.map { it.name }}", offenders.isEmpty())
        val assets = File(main, "../../../../assets")
        assertTrue(
            "no concept HTML in assets",
            !assets.isDirectory || assets.walkTopDown().none { it.name.startsWith("linexa-0") && it.extension == "html" }
        )
    }

    @Test
    fun theStyleSwitchPathNeverRecreatesTheActivity() {
        val files = listOf(
            File(main, "ui/settings/AppSettingsState.kt"),
            File(main, "ui/theme/Theme.kt"),
            File(main, "ui/theme/haven/DesignTokens.kt"),
            File(main, "data/settings/SettingsRepositoryImpl.kt")
        )
        files.forEach { f ->
            val text = f.readText().lineSequence().filterNot { it.trimStart().startsWith("*") || it.trimStart().startsWith("//") }.joinToString("\n")
            assertTrue("${f.name} must not call recreate()", !text.contains("recreate()"))
            assertTrue("${f.name} must not call finish()", !Regex("""\bfinish\(\)""").containsMatchIn(text))
        }
    }

    @Test
    fun theTokenLayerPublishesTheStyleFromLinexaThemeBeforeContent() {
        val theme = File(main, "ui/theme/Theme.kt").readText()
        val publish = theme.indexOf("HavenStyle.publish(designStyle)")
        val provider = theme.indexOf("CompositionLocalProvider(")
        assertTrue("LinexaTheme must publish HavenStyle", publish >= 0)
        assertTrue("publish must precede the provider so the first frame is right", publish < provider)
        assertTrue(theme.contains("LocalDesignTokens provides tokens"))
        assertTrue(theme.contains("appShapesFor(tokens)"))
    }
}
