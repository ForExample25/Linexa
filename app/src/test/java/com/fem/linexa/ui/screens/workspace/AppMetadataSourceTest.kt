package com.fem.linexa.ui.screens.workspace

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 *  source pins — the metadata panel's wiring and its honesty rules.
 *
 * The domain tests prove the mapping (absent stays absent, reasons carry
 * required/actual). These pins cover what only the composition can show:
 *
 *  - the panel is one keyed item of the page's single list, between the
 *    overview and run settings;
 *  - the installed version is probed only while the app is measured installed,
 *    and the coordinator's own post-install measurement wins over a new probe;
 *  - the details route receives the same resolved environment as the Apps tab;
 *  - all five locales carry every new string.
 */
class AppMetadataSourceTest {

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
    fun `the details page appends metadata between overview and run settings`() {
        val detail = main("AppDetailScreen.kt")
        assertTrue(detail.contains("item(key = \"metadata\")"))
        assertTrue(detail.contains("AppMetadataCard("))
        assertTrue(
            "metadata comes after the overview",
            detail.indexOf("item(key = \"metadata\")") >
                detail.indexOf("item(key = \"overview\")")
        )
        assertTrue(
            "metadata comes before the run-settings editor",
            detail.indexOf("item(key = \"metadata\")") <
                detail.indexOf("item(key = \"run-settings\")")
        )
        assertEquals(
            "the page still has exactly one LazyColumn",
            1,
            Regex("""\bLazyColumn\(""").findAll(detail).count()
        )
        assertFalse("no nested vertical scroller", detail.contains("verticalScroll("))
    }

    @Test
    fun `the card hides undeclared fields instead of inventing placeholders`() {
        val card = main("AppMetadataCard.kt")
        assertTrue(card.contains("AppMetadataFacts.of(app, environment)"))
        assertTrue(
            "an empty v1 entry renders no card at all",
            card.contains("if (!facts.hasDeclaredFacts && version == VersionDisplay.Hidden) return")
        )
        // Every declared row is guarded by a non-empty/non-null check.
        assertTrue(card.contains("facts.kind?.let"))
        assertTrue(card.contains("facts.publisher?.let"))
        assertTrue(card.contains("facts.license?.let"))
        assertTrue(card.contains("facts.sizeLabel?.let"))
        assertTrue(card.contains("if (facts.prerequisites.isNotEmpty())"))
        assertTrue(card.contains("if (facts.architectures.isNotEmpty())"))
        assertTrue(card.contains("if (facts.libcs.isNotEmpty())"))
        // No fabricated version or compatibility claim.
        assertFalse(card.contains("Not provided"))
        assertFalse(card.contains("version = \"1.0\""))
        // The labelled row must not repeat the tile's "Requires: …" wrapper.
        assertFalse(card.contains("R.string.launcher_meta_requires"))
        assertTrue(
            "an empty issue list is not rendered as a green compatible badge",
            card.contains("for (issue in facts.compatibility.issues)")
        )
    }

    @Test
    fun `the installed version is probed only for an installed app`() {
        val card = main("AppMetadataCard.kt")
        assertTrue(card.contains("measuredInstalled == AppInstallTracker.InstalledState.INSTALLED"))
        assertTrue(card.contains("if (!installed)"))
        assertTrue(card.contains("VersionDisplay.Hidden"))
        assertTrue(card.contains("version = VersionDisplay.Measuring"))
        assertTrue(card.contains("probeVersion()"))
        assertTrue(card.contains("VersionDisplay.Unknown"))
        assertTrue(card.contains("app_detail_metadata_version_unknown"))
        // A failed probe never falls back to a catalog value.
        assertTrue(card.contains("measured?.let(VersionDisplay::Measured) ?: VersionDisplay.Unknown"))

        val detail = main("AppDetailScreen.kt")
        assertTrue(
            "the coordinator's real post-install measurement is preferred",
            detail.contains("reportedVersion = job?.versionAfter?.toString()")
        )
        assertTrue(
            detail.contains("probeVersion = { launcherViewModel.measureInstalledVersion(app) }")
        )
    }

    @Test
    fun `compatibility reasons reuse the tile's localized strings`() {
        val card = main("AppMetadataCard.kt")
        assertTrue(card.contains("R.string.launcher_compat_arch"))
        assertTrue(card.contains("R.string.launcher_compat_libc"))
        assertTrue(card.contains("R.string.launcher_compat_capability"))
        assertTrue(card.contains("issue.required"))
        assertTrue(card.contains("issue.actual"))
        assertTrue(card.contains("issue.capability.key"))
    }

    @Test
    fun `the details route receives the same resolved environment as the apps tab`() {
        val nav = File(root, "src/main/java/com/fem/linexa/ui/screens/workspace/WorkspaceNavGraph.kt")
            .readText()
        val detailCall = nav
            .substringAfter("AppDetailScreen(")
            .substringBefore("onBack = { navController.popBackStack() }")
        assertTrue(detailCall.contains("featureToggles = state.featureToggles"))
        assertTrue(detailCall.contains("desktopEnabled = state.desktopEnabled"))
        assertTrue(
            "the environment is built from the workspace identity, not a guess",
            main("AppDetailScreen.kt").contains("LauncherCompatibility.environmentFor(")
        )
    }

    @Test
    fun `every metadata string exists in all five locales`() {
        val english = strings("values")
        val keys = Regex("""<string name="(app_detail_metadata_[a-z_]+)">""")
            .findAll(english)
            .map { it.groupValues[1] }
            .toList()
        assertEquals("unexpected number of P6-06 keys", 14, keys.size)
        for (locale in listOf("values-fa", "values-hi", "values-ru", "values-zh")) {
            val localized = strings(locale)
            keys.forEach { key ->
                assertTrue("$locale is missing $key", localized.contains("name=\"$key\""))
            }
        }
    }
}
