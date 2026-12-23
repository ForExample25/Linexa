package com.fem.linexa.ui.screens.settings

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Structural guard for the 2026-12 Settings hierarchy.
 *
 * The Settings hierarchy puts the theme controls after the language sheet —
 * Language, then
 * Appearance (a full-width Theme segment, a Color theme heading with its hint,
 * and a four-column `.swat` grid of 44dp circular swatches), then Access, then
 * Terminal, Diagnostics, Performance, Debug, Help/Community, Updates, What's New
 * and About.
 *
 * Two product decisions are pinned here because they are easy to undo by
 * accident: the six language options must live in the sheet (not back in the
 * scroll), and Terminal font size must not be duplicated in global Settings.
 */
class SettingsHierarchySourceTest {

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

    private val screen: String
        get() = File(
            moduleRoot,
            "src/main/java/com/fem/linexa/ui/screens/settings/SettingsScreen.kt"
        ).readText()

    @Test
    fun languageLeadsThenAppearanceThenAccess() {
        val header = screen.indexOf("HPageHeader(")
        val language = screen.indexOf("R.string.global_settings_language_group")
        val appearance = screen.indexOf("R.string.global_settings_appearance_group")
        val access = screen.indexOf("R.string.settings_access")
        val terminal = screen.indexOf("R.string.global_settings_terminal_group")
        assertTrue("Settings starts with the page header", header >= 0)
        assertTrue(
            "Language is the first group after the page header (Task 4 order)",
            language in (header + 1) until appearance
        )
        assertTrue("Appearance follows Language", appearance in (language + 1) until access)
        assertTrue("Access follows Appearance", access in (appearance + 1) until terminal)
        assertTrue(
            "the phantom-limit warning links to the Access item index",
            screen.contains("private const val ACCESS_SETTINGS_ITEM_INDEX = 3")
        )
    }

    @Test
    fun languageIsOneRowThatOpensASelectionSheet() {
        assertTrue(
            "the row shows the current language and opens the sheet",
            screen.contains("description = stringResource(languageLabelRes(appLanguage))") &&
                screen.contains("onClick = { languageSheetOpen = true }")
        )
        val sheet = screen.substringAfter("if (languageSheetOpen)")
        // 11 concrete languages + the SYSTEM default = 12 selector rows.
        assertEquals(
            "all twelve language choices live in the sheet",
            12,
            Regex("""(?m)^\s+LanguageOptionRow\(""").findAll(sheet).count()
        )
        assertEquals(
            "the inline scroll must not render a language option any more",
            12,
            Regex("""(?m)^\s+LanguageOptionRow\(""").findAll(screen).count()
        )
    }

    @Test
    fun appearanceFollowsTheConceptOrderAndShape() {
        val appearance = screen.substringAfter("R.string.global_settings_appearance_group")
            .substringBefore("// ── Terminal ──")
        val theme = appearance.indexOf("ThemeSegment(")
        val colorTitle = appearance.indexOf("R.string.global_settings_color_theme_title")
        val grid = appearance.indexOf("ColorThemeGrid(")
        val designStyle = appearance.indexOf("HDesignStyleSelector(")
        assertTrue("Theme must come first", theme >= 0)
        assertTrue("then the Color theme heading", colorTitle > theme)
        assertTrue("then the swatch grid", grid > colorTitle)
        assertTrue(
            "Linexa's design-style selector follows the concept hierarchy",
            designStyle > grid
        )
        assertTrue(
            "the theme control is full-width, not the old 62% mini pill",
            screen.contains("private fun ThemeSegment(") &&
                screen.substringAfter("private fun ThemeSegment(")
                    .substringBefore("private fun themeModeLabel(")
                    .contains("modifier = Modifier.fillMaxWidth()")
        )
        assertFalse(
            "the old 62%-width mini pill is gone",
            screen.contains("fillMaxWidth(0.62f)") || screen.contains("width230")
        )
        assertFalse(
            "the row-with-dots swatch layout is gone",
            appearance.contains("ColorSwatchRow(")
        )
    }

    @Test
    fun theSwatchGridIsFourEqualCircularColumns() {
        val grid = screen.substringAfter("private fun ColorThemeGrid(")
            .substringBefore("private fun ")
        assertTrue("the grid is a selectable group", grid.contains(".selectableGroup()"))
        assertTrue("four equal columns", grid.contains(".weight(1f)"))
        assertTrue("circular swatches", grid.contains("CircleShape"))
        assertTrue("the selected swatch animates", grid.contains("animateFloatAsState("))
    }

    @Test
    fun updatesPrecedeTheClosingHelpAndAboutBlocks() {
        val updates = screen.indexOf("AppUpdateGroup()")
        val whatsNew = screen.indexOf("onOpenWhatsNew", updates)
        val help = screen.indexOf("HelpSettingsGroups()")
        val about = screen.indexOf("R.string.global_settings_about_group")
        val footer = screen.indexOf("AppInfoFooter()")
        assertTrue("the update action group follows Debug", updates >= 0)
        assertTrue("the What's New row follows the update group", whatsNew > updates)
        assertTrue("What's New sits above Help/Community", whatsNew < help)
        assertTrue("updates sit above Help/Community", updates < help)
        assertTrue("Help/Community sits above About", help < about)
        assertTrue("the footer closes the scroll", about < footer)
    }

    @Test
    fun terminalFontSizeIsNotDuplicatedInGlobalSettings() {
        assertFalse(
            "font size stays at the terminal, not in Settings",
            screen.contains("TerminalFontPreference") ||
                screen.contains("setFontSize") ||
                screen.contains("terminal_font_size")
        )
        // The app-scoped Terminal group is still present and intact.
        assertTrue(screen.contains("onOpenTerminalLayout"))
        assertTrue(screen.contains("onOpenTerminalToolbar"))
        assertTrue(screen.contains("TerminalLimitRow("))
    }
}
