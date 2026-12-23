package com.fem.linexa.ui.screens.workspace

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 *  source pins — the run-settings editor's wiring and its secret boundary.
 *
 * The domain tests prove the write path preserves values and quotes args; the
 * ViewModel tests prove persistence. These pins cover what a JVM unit test
 * cannot compose: the section is one keyed item of the page's single list, the
 * form shows validation errors and the fixed terminal mode, and no code path
 * in the editor ever reads a stored value back.
 */
class AppRunSettingsSourceTest {

    private lateinit var root: File

    @Before
    fun locate() {
        val marker = "src/main/java/com/fem/linexa/ui/screens/workspace/AppDetailScreen.kt"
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

    private fun main(name: String) =
        File(root, "src/main/java/com/fem/linexa/ui/screens/workspace/$name").readText()

    private fun strings(locale: String) =
        File(root, "src/main/res/$locale/strings.xml").readText()

    @Test
    fun `the details page appends run settings between overview and logs`() {
        val detail = main("AppDetailScreen.kt")
        assertTrue(detail.contains("item(key = \"run-settings\")"))
        assertTrue(detail.contains("AppRunSettingsCard(app = app, viewModel = launcherViewModel)"))
        assertTrue(
            "run settings come after the overview",
            detail.indexOf("item(key = \"run-settings\")") >
                detail.indexOf("item(key = \"overview\")")
        )
        assertTrue(
            "run settings come before the log card",
            detail.indexOf("item(key = \"run-settings\")") <
                detail.indexOf("item(key = \"logs\")")
        )
        assertEquals(
            "the page still has exactly one LazyColumn",
            1,
            Regex("""\bLazyColumn\(""").findAll(detail).count()
        )
        assertFalse("no nested vertical scroller", detail.contains("verticalScroll("))
    }

    @Test
    fun `the form edits cwd args env root and the fixed terminal mode`() {
        val editor = main("AppRunSettingsEditor.kt")
        // cwd + localized validation
        assertTrue(editor.contains("AppRunSettingsRules.cwdProblem"))
        assertTrue(editor.contains("cwdProblemText(cwdProblem)"))
        assertTrue(editor.contains("R.string.app_detail_run_cwd_relative"))
        assertTrue(editor.contains("R.string.app_detail_run_cwd_parent"))
        assertTrue(editor.contains("R.string.app_detail_run_cwd_control"))
        // args: one per line, multi-line field
        assertTrue(editor.contains("R.string.app_detail_run_args_hint"))
        assertTrue(editor.contains("singleLine = false"))
        assertTrue(editor.contains("height = 108.dp"))
        // env names + localized name/value problems
        assertTrue(editor.contains("AppRunSettingsRules.envNameProblem"))
        assertTrue(editor.contains("AppRunSettingsRules.envValueProblem"))
        assertTrue(editor.contains("R.string.app_detail_run_env_protected"))
        assertTrue(editor.contains("R.string.app_detail_run_env_duplicate"))
        // emulated root and terminal-only mode
        assertTrue(editor.contains("HToggle("))
        assertTrue(editor.contains("R.string.app_detail_run_root_note"))
        assertTrue(editor.contains("R.string.app_detail_run_mode_terminal"))
        assertTrue(editor.contains("R.string.app_detail_run_mode_note"))
        // save + confirmed reset
        assertTrue(editor.contains("viewModel.saveRunSettings"))
        assertTrue(editor.contains("HDialog("))
        assertTrue(editor.contains("R.string.app_detail_run_reset_title"))
        assertTrue(editor.contains("viewModel.resetRunSettings"))
    }

    @Test
    fun `the editor never reads a stored env value back`() {
        val editor = main("AppRunSettingsEditor.kt")
        // Only names are iterated and only labels/pending markers are shown.
        assertTrue(editor.contains("for (name in visibleStored)"))
        assertTrue(editor.contains("for (name in newEnv.keys)"))
        assertFalse("no value lookup", editor.contains("newEnv["))
        assertFalse("no value iteration", editor.contains("newEnv.values"))
        assertFalse("no stored value map", editor.contains("stored.env["))
        assertFalse("no stored value iteration", editor.contains("stored.envValues"))
        assertTrue("the snapshot supplies names only", editor.contains("stored.envNames"))
        assertFalse(
            "the editor does not read the profile at all; the ViewModel owns it",
            editor.contains("AppLaunchProfile.fromAttributes")
        )
        assertTrue(editor.contains("R.string.app_detail_run_env_stored"))
        assertTrue(editor.contains("R.string.app_detail_run_env_pending"))
        assertTrue(editor.contains("R.string.app_detail_run_env_unreadable"))
    }

    @Test
    fun `the view model owns a value-preserving save and a full reset`() {
        val vm = main("AppLauncherViewModel.kt")
        assertTrue(vm.contains("suspend fun readRunSettings"))
        assertTrue(vm.contains("AppRunSettings.fromAttributes(attributes, app.id)"))
        assertTrue(vm.contains("suspend fun saveRunSettings"))
        assertTrue(vm.contains("workspaceRepository.mutate(ws)"))
        assertTrue(vm.contains("AppLaunchProfile.applyEditorChanges("))
        assertTrue(vm.contains("suspend fun resetRunSettings"))
        assertTrue(vm.contains("AppLaunchProfile.clearProfile("))
        // 's toggle write must not re-serialize the profile's env map.
        assertTrue(vm.contains("AppLaunchProfile.withKeepSessionAlive("))
        assertFalse(
            "the toggle path no longer replaces the whole attribute map",
            vm.contains("AppLaunchProfile.applyTo(")
        )
    }

    @Test
    fun `every run settings string exists in all five locales`() {
        val english = strings("values")
        val keys = Regex("""<string name="(app_detail_run_[a-z_]+)">""")
            .findAll(english)
            .map { it.groupValues[1] }
            .toList()
        assertEquals("unexpected number of P6-05 keys", 44, keys.size)
        for (locale in listOf("values-fa", "values-hi", "values-ru", "values-zh")) {
            val localized = strings(locale)
            keys.forEach { key ->
                assertTrue("$locale is missing $key", localized.contains("name=\"$key\""))
            }
        }
        // The two keys with a placeholder keep the same one in every locale.
        val placeholder = "%1\u0024s"
        for (locale in listOf("values", "values-fa", "values-hi", "values-ru", "values-zh")) {
            val suggest = stringBody(locale, "app_detail_run_cwd_suggest")
            val remove = stringBody(locale, "app_detail_run_env_remove_named")
            assertTrue("$locale lost the suggestion placeholder", suggest?.contains(placeholder) == true)
            assertTrue("$locale lost the remove placeholder", remove?.contains(placeholder) == true)
        }
    }

    private fun stringBody(locale: String, key: String): String? =
        Regex("""<string name="$key">([^<]*)</string>""")
            .find(strings(locale))
            ?.groupValues
            ?.get(1)
}
