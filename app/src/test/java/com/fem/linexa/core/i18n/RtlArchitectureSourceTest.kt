package com.fem.linexa.core.i18n

import com.fem.linexa.domain.settings.AppLanguage
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Structural guard for the 2026-12-06 RTL decision.
 *
 * Persian and Arabic are the shipped right-to-left languages, so the app
 * layout must mirror for `fa`/`ar` and stay left-to-right for `en`/`zh`/`hi`/
 * `ru`/`de`/`fr`/`es`/`pt`/`ja`. Embedded-Linux
 * content is the deliberate exception: terminal, shell, code, paths, VNC and
 * remote web desktops re-provide LTR for their own subtree only. This test pins
 * the decision at the places that can silently regress it: the direction
 * mapping, the composition root, every required LTR island, mirroring of
 * direction-bearing icons, mirrored navigation geometry and reading-order
 * transitions.
 *
 * Source guards are the established idiom in this module because the pinned
 * Conscrypt stack cannot run Robolectric on this host. Pure mapping behaviour is
 * additionally asserted directly against `AppLocale`.
 */
class RtlArchitectureSourceTest {

    private lateinit var moduleRoot: File

    @Before
    fun locateModuleRoot() {
        val marker = "src/main/res/values/strings.xml"
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            if (File(dir, marker).exists()) {
                moduleRoot = dir
                return
            }
            dir = dir.parentFile
        }
        error("Could not locate the app module from ${File(".").absolutePath}")
    }

    private fun source(relative: String): String =
        File(moduleRoot, "src/main/$relative").readText()

    @Test
    fun `every shipped language has the expected direction`() {
        for (language in listOf(AppLanguage.PERSIAN, AppLanguage.ARABIC)) {
            assertEquals(language.name, AppLayoutDirection.RTL, AppLocale.layoutDirectionFor(language))
        }
        val ltr = listOf(
            AppLanguage.ENGLISH,
            AppLanguage.CHINESE,
            AppLanguage.HINDI,
            AppLanguage.RUSSIAN,
            AppLanguage.GERMAN,
            AppLanguage.FRENCH,
            AppLanguage.SPANISH,
            AppLanguage.PORTUGUESE,
            AppLanguage.JAPANESE,
            AppLanguage.SYSTEM
        )
        for (language in ltr) {
            assertEquals(language.name, AppLayoutDirection.LTR, AppLocale.layoutDirectionFor(language))
        }
    }

    @Test
    fun `arabic is in the authoritative RTL language set`() {
        val appLocale = source("java/com/fem/linexa/core/i18n/AppLocale.kt")
        assertTrue(
            "AppLocale.layoutDirectionFor is the single authoritative mapping",
            appLocale.contains(
                "fun layoutDirectionFor(language: AppLanguage): AppLayoutDirection"
            )
        )
        assertTrue(
            "Arabic must join Persian in the RTL tag set",
            appLocale.contains("setOf(PERSIAN_TAG, ARABIC_TAG)")
        )
        assertFalse(
            "no per-screen direction flags may be introduced",
            Regex("fun isRtl\\(").containsMatchIn(appLocale)
        )
    }

    @Test
    fun `persian locale carries the RTL configuration bit and manifest enables RTL`() {
        val appLocale = source("java/com/fem/linexa/core/i18n/AppLocale.kt")
        assertTrue(
            "localizedContext must derive the configuration direction from the locale",
            Regex("""setLayoutDirection\(locale\)""").containsMatchIn(appLocale)
        )
        assertTrue(
            "the direction mapping must stay centralized in AppLocale",
            appLocale.contains("fun layoutDirectionFor(language: AppLanguage): AppLayoutDirection")
        )
        assertFalse(
            "the former global LTR opt-out must not return",
            appLocale.contains("setLayoutDirection(Locale.ROOT)")
        )
        assertTrue(
            "the manifest must declare RTL support",
            source("AndroidManifest.xml").contains("""android:supportsRtl="true"""")
        )
    }

    @Test
    fun `root provides the resolved direction once`() {
        val main = source("java/com/fem/linexa/MainActivity.kt")
        for (required in listOf(
            "AppLocale.effectiveLanguage(baseContext, appLanguage)",
            "AppLocale.layoutDirectionFor(effectiveLanguage)",
            "AppLayoutDirection.RTL -> LayoutDirection.Rtl",
            "AppLayoutDirection.LTR -> LayoutDirection.Ltr",
            "LocalLayoutDirection provides layoutDirection"
        )) {
            assertTrue("MainActivity must contain $required", main.contains(required))
        }
        assertFalse(
            "a global LTR pin would disable Persian RTL",
            main.contains("LocalLayoutDirection provides LayoutDirection.Ltr")
        )
    }

    @Test
    fun `every embedded-Linux surface is wrapped in a scoped LTR island`() {
        val islands = mapOf(
            "terminal emulator" to "java/com/fem/linexa/ui/screens/terminal/RealTerminalView.kt",
            "VNC viewer" to "java/com/fem/linexa/ui/screens/desktop/VncViewer.kt",
            "remote web desktop" to "java/com/fem/linexa/ui/screens/desktop/DesktopWebPanel.kt",
            "file editor" to "java/com/fem/linexa/ui/screens/filemanager/FileManagerScreen.kt",
            "diagnostic/code viewer" to "java/com/fem/linexa/ui/screens/workspace/DiagnosticViewerScreen.kt",
            "terminal session preview" to "java/com/fem/linexa/ui/screens/terminal/TerminalSessionOverview.kt"
        )
        for ((label, path) in islands) {
            assertTrue(
                "$label must use EmbeddedLinuxSurface",
                source(path).contains("EmbeddedLinuxSurface")
            )
        }

        // 2026-12: the `linexa <ctx> ❯ …` command bar is retired; HavenPromptNav
        // is now the app's text-tab strip, not embedded-Linux content, so it
        // must not carry an LTR island.
        val promptNav = source("java/com/fem/linexa/ui/components/haven/HavenPromptNav.kt")
        assertFalse(
            "the retired command bar is app chrome, not an embedded-Linux surface",
            promptNav.contains("EmbeddedLinuxSurface")
        )

        val terminal = source("java/com/fem/linexa/ui/screens/terminal/RealTerminalView.kt")
        assertTrue(
            "the raw TerminalView must also resolve LTR (IME, selection, a11y)",
            terminal.contains("layoutDirection = android.view.View.LAYOUT_DIRECTION_LTR")
        )
    }

    @Test
    fun `LTR override exists only inside the island helper`() {
        val mainRoot = File(moduleRoot, "src/main")
        val providers = File(mainRoot, "java").walkTopDown()
            .filter { it.isFile && it.extension in setOf("kt", "java") }
            .filter { it.readText().contains("LocalLayoutDirection provides") }
            .map { it.relativeTo(mainRoot).path }
            .toSet()
        assertEquals(
            "Only the root and the scoped island helper may provide a layout direction",
            setOf(
                "java/com/fem/linexa/MainActivity.kt",
                "java/com/fem/linexa/ui/i18n/EmbeddedLinuxSurface.kt"
            ),
            providers
        )
    }

    @Test
    fun `navigation geometry follows layout direction instead of drawing left`() {
        val chrome = source("java/com/fem/linexa/ui/components/haven/HavenChrome.kt")
        assertTrue(
            "bottom-nav pill origin must mirror in RTL",
            chrome.contains("layoutDirection == androidx.compose.ui.unit.LayoutDirection.Rtl")
        )
        val controls = source("java/com/fem/linexa/ui/components/haven/HavenControls.kt")
        assertTrue(
            "segmented-control pill origin must mirror in RTL",
            controls.contains("layoutDirection == androidx.compose.ui.unit.LayoutDirection.Rtl")
        )
        assertTrue(
            "toggle knob offset must flip in RTL",
            controls.contains(".offset(x = if (isRtl) -knobX else knobX)")
        )
        assertTrue(
            "both bottom-nav and segmented draw phases read the resolved direction",
            // Both pills clamp the spring's overshoot into a local (`travel`),
            // so the mirrored origin is `size.width - travel * cell`; the rule
            // is the subtraction from the track width, not the name of the
            // animated float.
            Regex("""size\.width - \w+ \* cell""").containsMatchIn(chrome) &&
                Regex("""size\.width - \w+ \* cell""").containsMatchIn(controls)
        )
    }

    @Test
    fun `tablet sidebar mirrors through logical row placement`() {
        val navGraph = source("java/com/fem/linexa/navigation/NavGraph.kt")
        assertTrue(
            "the tablet shell must place the sidebar and content in a logical Row",
            navGraph.contains("Row(modifier = Modifier.fillMaxSize())") &&
                navGraph.contains("HavenSidebar(")
        )
        assertTrue(
            "the content pane must take the remaining inline space",
            navGraph.contains("Box(modifier = Modifier.weight(1f))")
        )

        val sidebar = source("java/com/fem/linexa/ui/components/haven/HavenSidebar.kt")
        assertTrue(
            "sidebar padding must use logical start/end",
            sidebar.contains("start = 14.dp") && sidebar.contains("end = 14.dp")
        )
        assertFalse(
            "sidebar padding must not pin a physical left/right edge",
            sidebar.contains("padding(left") || sidebar.contains("padding(right")
        )
        assertFalse(
            "sidebar rows must not use absolute x offsets",
            sidebar.contains("offset(x =") || sidebar.contains("absoluteOffset")
        )
    }

    @Test
    fun `direction-bearing icons mirror while semantic icons do not`() {
        val surfaces = source("java/com/fem/linexa/ui/components/haven/HavenSurfaces.kt")
        assertTrue("row chevron mirrors", surfaces.contains(".mirrorInRtl()"))

        val controls = source("java/com/fem/linexa/ui/components/haven/HavenControls.kt")
        assertTrue(
            "back arrows are detected by resource and mirrored",
            controls.contains("ic_custom_arrow_back") &&
                controls.contains("ic_haven_arrow_back") &&
                controls.contains("Modifier.mirrorInRtl()")
        )
        assertTrue(
            "horizontal chevrons mirror, other ghost icons do not",
            controls.contains("ic_haven_chevron_left") &&
                controls.contains("ic_haven_chevron_right")
        )

        val searchMorph = source("java/com/fem/linexa/ui/components/haven/HavenSearchMorph.kt")
        assertTrue(
            "search-morph back arrow mirrors; magnifier stays a magnifier",
            searchMorph.contains("if (isActive) Modifier.mirrorInRtl() else Modifier")
        )

        val shortcut = source("java/com/fem/linexa/ui/components/ShortcutCard.kt")
        assertTrue("shortcut chevron mirrors", shortcut.contains("Modifier.mirrorInRtl()"))

        val island = source("java/com/fem/linexa/ui/i18n/EmbeddedLinuxSurface.kt")
        assertTrue(
            "mirroring is centralized and RTL-only",
            island.contains("fun Modifier.mirrorInRtl()") &&
                island.contains("graphicsLayer { scaleX = -1f }")
        )
    }

    @Test
    fun `swipes and navigation transitions use reading order`() {
        val swipes = source("java/com/fem/linexa/ui/components/haven/SwipeNavigation.kt")
        assertTrue(
            "forward/backward swipes flip in RTL",
            swipes.contains("if (isRtl) onBackward() else onForward()") &&
                swipes.contains("if (isRtl) onForward() else onBackward()")
        )
        assertTrue(
            "primary tabs map physical swipes through direction",
            swipes.contains("HavenDestination.entries.getOrNull(if (isRtl) previous else next)")
        )

        val workspace = source("java/com/fem/linexa/ui/screens/workspace/WorkspaceScreen.kt")
        assertTrue(workspace.contains("forwardBackwardSwipe("))
        assertTrue(workspace.contains("val sign = if (isRtl) -1 else 1"))

        val packages = source("java/com/fem/linexa/ui/screens/packagemanager/PackageManagerScreen.kt")
        assertTrue(packages.contains("forwardBackwardSwipe("))
        assertTrue(packages.contains("val sign = if (isRtl) -1 else 1"))

        val navGraph = source("java/com/fem/linexa/ui/screens/workspace/WorkspaceNavGraph.kt")
        // The concept's page frames travel a fixed 28dp (`pageEdge`), not the
        // old full-width `it`. A forward push enters from the trailing edge
        // (`+pageEdge` in LTR, `-pageEdge` in RTL); a pop is its mirror, so the
        // revealed page enters from the opposite edge. Pinning the sign flip —
        // rather than the name of the offset float — is the direction rule.
        assertTrue(
            "push/pop slides enter from the trailing edge",
            Regex("""if \(isRtl\) -\w+ else \w+""").containsMatchIn(navGraph) &&
                Regex("""if \(isRtl\) \w+ else -\w+""").containsMatchIn(navGraph)
        )
    }

    @Test
    fun `no stale global-LTR or physical-direction leftovers remain`() {
        val mainRoot = File(moduleRoot, "src/main")
        val stale = listOf(
            "setLayoutDirection(Locale.ROOT)",
            "android:supportsRtl=\"false\"",
            "textAlign = TextAlign.Right",
            "LocalLayoutDirection provides LayoutDirection.Ltr"
        )
        val offenders = File(mainRoot, "java").walkTopDown()
            .filter { it.isFile && it.extension in setOf("kt", "java") }
            .flatMap { file ->
                val text = file.readText()
                stale.filter { marker ->
                    // The island helper is the one legitimate hardcoded LTR provider.
                    marker != "LocalLayoutDirection provides LayoutDirection.Ltr" ||
                        !file.path.endsWith("EmbeddedLinuxSurface.kt")
                }.filter { marker -> text.contains(marker) }
                    .map { marker -> "${file.relativeTo(mainRoot).path}: $marker" }
            }
            .toList()
        assertTrue("Stale direction policy found: $offenders", offenders.isEmpty())

        assertFalse(
            "The manifest must not disable RTL",
            source("AndroidManifest.xml").contains("""android:supportsRtl="false"""")
        )
    }

    @Test
    fun `technical rendering stays LTR inside the mirrored shell`() {
        val renderer = File(
            moduleRoot,
            "../terminal-view/src/main/java/com/termux/view/TerminalRenderer.java"
        )
        if (renderer.isFile) {
            assertTrue(
                "terminal glyph runs must keep isRtl=false",
                renderer.readText().contains("false, mTextPaint")
            )
        }
        val colors = source("java/com/fem/linexa/ui/theme/haven/HavenColors.kt")
        val ltrStyles = Regex("""textDirection\s*=\s*TextDirection\.Ltr""")
            .findAll(colors)
            .count()
        assertTrue("mono/numeric/terminal styles must pin LTR; found $ltrStyles", ltrStyles >= 6)
    }
}
