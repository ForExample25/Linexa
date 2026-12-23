package com.fem.linexa.ui.theme

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Dual design system, P3 / P4 / P5 / P7 structural pins. Source-text tests, in
 * the same spirit as the repo's other `*SourceTest`s: they pin ownership and
 * intent that a JVM-only harness cannot observe at runtime.
 */
class DesignSkinSourceTest {

    private lateinit var module: File

    @Before
    fun locate() {
        var dir: File? = File(System.getProperty("user.dir"))
        while (dir != null) {
            if (File(dir, "src/main/java/com/fem/linexa").isDirectory) { module = dir; return }
            if (File(dir, "app/src/main/java/com/fem/linexa").isDirectory) { module = File(dir, "app"); return }
            dir = dir.parentFile
        }
        error("module root not found")
    }

    private fun main(path: String) = File(module, "src/main/java/com/fem/linexa/$path").readText()
    private fun res(path: String) = File(module, "src/main/res/$path").readText()

    private fun code(text: String) = text.lineSequence()
        .filterNot { it.trimStart().startsWith("*") || it.trimStart().startsWith("//") || it.trimStart().startsWith("/*") }
        .joinToString("\n")

    @Test
    fun theHavenNavBranchKeepsItsPinnedPressScaleCall() {
        val chrome = main("ui/components/haven/HavenChrome.kt")
        assertTrue(chrome.contains("havenPressScale(interactionSource, pressedScale = 0.96f)"))
        assertTrue("HBottomNav must delegate by nav kind", chrome.contains("NavKind.TAB_STRIP_COMMAND_BAR"))
        // The three call sites and the destination enum are unchanged.
        listOf("home/WorkspacesScreen.kt", "activity/ActivityScreen.kt", "settings/SettingsScreen.kt").forEach {
            assertTrue("$it must still call HBottomNav", main("ui/screens/$it").contains("HBottomNav("))
        }
        assertTrue(chrome.contains("WORKSPACES(\"workspaces\")") && chrome.contains("SETTINGS(\"settings\")"))
    }

    @Test
    fun theCommandBarNeverTouchesTheTerminalOrAnyRuntime() {
        val nav = code(main("ui/components/haven/HavenPromptNav.kt"))
        listOf(
            "TerminalViewModel", "TerminalSession", "PRoot", "ProcessBuilder", "Runtime.getRuntime",
            "RuntimeService", "ContainerRuntime", "PtySession", "com.termux", "Runtime.exec", ".exec("
        ).forEach { assertFalse("command bar must not reference $it", nav.contains(it)) }
        // The only side-effecting host services are the theme setter, the
        // existing-workspace navigator and filter hooks.
        assertTrue(nav.contains("onDarkTheme") && nav.contains("onOpenWorkspaceArea"))
        val activity = main("MainActivity.kt")
        assertTrue(activity.contains("setThemeMode(") && activity.contains("LocalCommandHost provides commandHost"))
    }

    @Test
    fun workspaceVerbsOpenTheExistingWorkspaceDestinations() {
        val nav = main("ui/components/haven/HavenPromptNav.kt")
        assertTrue(nav.contains("enum class WorkspaceArea"))
        listOf("FILES(\"files\")", "PACKAGES(\"pkg\")", "TERMINAL(\"term\")").forEach {
            assertTrue("the bar must map $it", nav.contains(it))
        }
        val activity = main("MainActivity.kt")
        assertTrue(
            "the host must navigate the existing workspace route",
            activity.contains("Routes.workspace(workspaceId, openTarget = area.verb)")
        )
        val navGraph = main("navigation/NavGraph.kt")
        assertTrue(navGraph.contains("navArgument(\"open\")"))
        assertTrue(navGraph.contains("openTarget: String? = null"))
        val workspaceGraph = main("ui/screens/workspace/WorkspaceNavGraph.kt")
        assertTrue(workspaceGraph.contains("WorkspaceArea.fromVerb(requestedOpen)"))
        assertTrue(workspaceGraph.contains("WorkspaceRoutes.FILE_MANAGER"))
        assertTrue(workspaceGraph.contains("WorkspaceRoutes.PACKAGE_MANAGER"))
        assertTrue(
            "the terminal verb opens the existing overlay state",
            workspaceGraph.contains("WorkspaceArea.TERMINAL") &&
                workspaceGraph.contains("terminalOpen = true")
        )
    }

    @Test
    fun decorationIsVisualOnly_D7() {
        val data = main("ui/components/haven/HavenData.kt")
        assertTrue("chip brackets must be cleared from semantics", data.contains("clearAndSetSemantics { }"))
        assertTrue(data.contains("!HavenScript.isArabicScript"))
        val chrome = main("ui/components/haven/HavenChrome.kt")
        assertTrue("heading prefix must be cleared from semantics", chrome.contains("clearAndSetSemantics { }"))
        val skin = main("ui/components/haven/HavenStyleSkin.kt")
        assertTrue("prefix is omitted for Arabic-script text", skin.contains("isArabicScript"))
    }

    @Test
    fun theSelectorRendersEachCardFromItsOwnStyleTokens() {
        val selector = main("ui/components/haven/HavenDesignStyleSelector.kt")
        assertTrue(selector.contains("DesignTokens.of(style)"))
        assertTrue(selector.contains("paletteFor(style"))
        val miniature = selector.substringAfter("private fun StyleMiniature")
        assertFalse("the miniature must not read the active style", miniature.contains("HavenStyle."))
        assertTrue(selector.contains("Role.RadioButton") && selector.contains("this.selected = isSelected"))
        val settings = main("ui/screens/settings/SettingsScreen.kt")
        assertTrue(settings.indexOf("ThemeSegment(") < settings.indexOf("ColorThemeGrid("))
        assertTrue(
            "Linexa's design-style selector follows the concept's swatch grid",
            settings.indexOf("ColorThemeGrid(") < settings.indexOf("HDesignStyleSelector(")
        )
        assertTrue(settings.contains("appSettings::setDesignStyle"))
    }

    @Test
    fun theDebugGalleryCoversBothStylesThemesAndLanguages() {
        val gallery = File(
            module,
            "src/debug/java/com/fem/linexa/design/PrimitiveGalleryActivity.kt"
        ).readText()
        assertTrue(gallery.contains("DesignStyle.PROMPT_NATIVE"))
        assertTrue(gallery.contains("DesignStyle.HAVEN_EVOLVED"))
        assertTrue("dark/light selector", gallery.contains("onDarkChange"))
        assertTrue("English/Persian selector", gallery.contains("AppLanguage.PERSIAN"))
        assertTrue("locale must be provided outside the theme", gallery.indexOf("LocalContext provides") < gallery.indexOf("LinexaTheme("))
        val manifest = File(module, "src/debug/AndroidManifest.xml").readText()
        assertTrue(
            "the gallery must be registered in the debug manifest",
            manifest.contains(".design.PrimitiveGalleryActivity")
        )
        val controls = main("ui/components/haven/HavenControls.kt")
        assertTrue("HTextButton is the D6 text action", controls.contains("fun HTextButton("))
        assertTrue("HCheckbox is the D6 checkbox", controls.contains("fun HCheckbox("))
        assertTrue(
            "the checkbox owns its checked semantics for row-owned use",
            controls.contains("toggleableState = if (checked)")
        )
    }

    @Test
    fun newStringsExistInEveryLocale() {
        val keys = listOf(
            "cmd_bar_placeholder", "cmd_bar_a11y", "cmd_bar_help", "cmd_bar_hint_unknown",
            "cmd_bar_needs_workspace", "cmd_bar_no_filter", "cmd_bar_theme_set",
            "design_style_title", "design_style_desc",
            "design_style_prompt_native_name", "design_style_prompt_native_version", "design_style_prompt_native_desc",
            "design_style_haven_name", "design_style_haven_version", "design_style_haven_desc",
            "design_style_selected_a11y"
        )
        listOf("values/strings.xml", "values-fa/strings.xml").forEach { file ->
            val xml = res(file)
            keys.forEach { assertTrue("$file must define $it", xml.contains("name=\"$it\"")) }
        }
    }

    @Test
    fun noPillOrCircleShapeLiteralsRemainOutsideThePrimitivesAndTheme() {
        val ui = File(module, "src/main/java/com/fem/linexa/ui")
        val offenders = ui.walkTopDown().filter { it.isFile && it.extension == "kt" }
            .filter {
                val p = it.path.replace('\\', '/')
                !p.contains("/ui/components/haven/") && !p.contains("/ui/theme/")
            }
            .filter { Regex("RoundedCornerShape\\(50\\)").containsMatchIn(it.readText()) }
            .map { it.name }.toList()
        assertTrue("pills must come from shape tokens: $offenders", offenders.isEmpty())
    }

    @Test
    fun literalRadiiOutsideTheTokenLayerAreRoutedThroughHavenDimRadius() {
        val ui = File(module, "src/main/java/com/fem/linexa/ui")
        val styleBearing = Regex("RoundedCornerShape\\((1[0-9]|2[0-9]|3[0-9])\\.dp\\)")
        val offenders = ui.walkTopDown().filter { it.isFile && it.extension == "kt" }
            .filter {
                val p = it.path.replace('\\', '/')
                !p.contains("/ui/theme/") && !p.contains("TerminalLayoutSettingsScreen") // drawn illustration
            }
            .filter { styleBearing.containsMatchIn(it.readText()) }
            .map { it.name }.toList()
        assertTrue("style-bearing radii must use HavenDim.radius/tokens: $offenders", offenders.isEmpty())
    }

    @Test
    fun motionAccessStaysSingleProviderAndStyleAware() {
        val motion = main("ui/components/haven/Motion.kt")
        assertTrue(motion.contains("HavenStyle.tokens.motion"))
        assertTrue(motion.contains("class SteppedEasing"))
        assertFalse("no second animator system", Regex("object\\s+\\w*Animator").containsMatchIn(motion))
    }
}
