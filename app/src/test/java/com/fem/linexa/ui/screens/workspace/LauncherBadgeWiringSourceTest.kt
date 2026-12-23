package com.fem.linexa.ui.screens.workspace

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Wiring pins for the Apps launcher badge.
 *
 * These complement [LauncherIconCatalogTest] (the pure identity/state/sizing
 * rules) by asserting the tile actually USES them:
 *
 *  - the grid derives its columns and badge side from the measured width;
 *  - press feedback comes from the same [MutableInteractionSource] as
 *    `combinedClickable`, not from a second pointer detector;
 *  - installation state is painted by the badge, not printed as a subtitle;
 *  - the Commands grid keeps its own `AppBlobIcon` language.
 */
class LauncherBadgeWiringSourceTest {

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

    private fun src(relative: String): String =
        File(root, "src/main/java/com/fem/linexa/ui/screens/workspace/$relative").readText()

    private val launcher get() = src("AppLauncherSegment.kt")

    @Test
    fun theGridSizesItselfFromTheWidthItActuallyHas() {
        val src = launcher
        assertTrue(src.contains("BoxWithConstraints("))
        assertTrue(src.contains("LauncherGridSizing.metricsFor(maxWidth.value)"))
        assertTrue(src.contains("columns = GridCells.Fixed(metrics.columns)"))
        assertTrue(src.contains("LauncherGridSizing.HORIZONTAL_GAP_DP.dp"))
        assertTrue(src.contains("badgeSize = metrics.badgeSizeDp.dp"))
        // The old device-bucket sizing must not come back.
        assertFalse(src.contains("GridCells.Adaptive(minSize = 96.dp)"))
    }

    @Test
    fun theTileDrawsTheCatalogBadgeWithTheGridBadgeSize() {
        val src = launcher
        assertTrue(src.contains("LauncherBadge("))
        assertTrue(src.contains("spec = LauncherIconCatalog.resolve(app)"))
        assertTrue(src.contains("size = badgeSize"))
        assertTrue(src.contains("interactionSource = interaction"))
        assertTrue(src.contains("forceProgress = launchState is AppLaunchState.Opening"))
        // One press animation: the badge's. The tile must not scale as well.
        assertFalse(src.contains(".havenPressScale(interaction)"))
    }

    @Test
    fun installationStateIsVisualNotASecondLineOfText() {
        val src = launcher
        // Still announced…
        assertTrue(src.contains("stateDescription = subtitle"))
        // …but no longer printed under every name.
        assertFalse(src.contains("text = subtitle"))
        assertFalse(src.contains(".clearAndSetSemantics {}"))
    }

    @Test
    fun theInstallSheetReusesTheSameBadge() {
        val src = launcher
        val sheet = src.substringAfter("internal fun AppInstallSheet(")
        assertTrue(sheet.contains("LauncherBadge("))
        assertTrue(sheet.contains("spec = LauncherIconCatalog.resolve(app)"))
        assertFalse(sheet.contains("AppBlobIcon("))
    }

    @Test
    fun theWindowTitleUsesTheSameIconResolutionAsTheTile() {
        val viewModel = src("AppLauncherViewModel.kt")
        assertTrue(viewModel.contains("iconRes = LauncherIconCatalog.resolve(app).drawableRes"))
        assertFalse(viewModel.contains("iconRes = WorkspaceShortcuts.iconFor(app.iconKey)"))
    }

    @Test
    fun theCommandsGridKeepsItsOwnBlobLanguage() {
        val commands = src("CommandsAppGrid.kt")
        // The Commands grid uses the shared blob primitive…
        assertTrue(commands.contains("AppBlobIcon("))
        assertTrue(commands.contains("BLOB_SHAPE_COUNT = 5"))
        // …whose definition lives in the shared Haven icon set (it moved out of
        // this file; see HavenAppIcons.kt).
        val shared = File(
            root,
            "src/main/java/com/fem/linexa/ui/components/haven/HavenAppIcons.kt"
        ).readText()
        assertTrue(shared.contains("fun AppBlobIcon("))
        // The launcher-only badge must not leak into the Commands grid.
        assertFalse(commands.contains("LauncherBadge("))
    }

    @Test
    fun theBadgeRespectsReducedMotion() {
        val badge = src("LauncherBadge.kt")
        assertTrue(badge.contains("LocalHavenMotions.current"))
        assertTrue(badge.contains("motions.animationsEnabled"))
        assertTrue(badge.contains("snap()"))
        // No idle animation: the wobble only exists while pressed.
        assertTrue(badge.contains("if (pressed && animate)"))
    }

    @Test
    fun theBadgeIsAFlatTonalPlateWithNoGradientOrOutline() {
        val badge = src("LauncherBadge.kt")
        assertTrue(badge.contains("LauncherBadgePalette.toneAt("))
        assertTrue(badge.contains("tone.container"))
        assertTrue(badge.contains("tone.onContainer"))
        // The old muddy treatment must not come back.
        assertFalse(badge.contains("Brush."))
        assertFalse(badge.contains("sheen"))
        assertFalse(badge.contains("color = h.border"))
    }

    @Test
    fun theBadgeTakesItsLookFromTheApplicationType() {
        val badge = src("LauncherBadge.kt")
        assertTrue(badge.contains("LauncherBadgeIdentity.shapeFor(appId, spec.brandKey)"))
        assertTrue(badge.contains("LauncherBadgeIdentity.toneIndexFor(appId, spec.brandKey)"))
        assertFalse(badge.contains("shapeIndex("))
    }

    @Test
    fun notInstalledIsMarkedByAChipNotByFadingTheColour() {
        val badge = src("LauncherBadge.kt")
        assertTrue(badge.contains("visual.showInstallCue"))
        assertTrue(badge.contains("R.drawable.ic_haven_download"))
        assertTrue(badge.contains("Alignment.BottomEnd"))
    }

    @Test
    fun everyApplicationGlyphUsesOneStrokeWeightAndAWhiteTintableInk() {
        val dir = File(root, "src/main/res/drawable")
        val files = dir.listFiles { f -> f.name.startsWith("ic_app_") && f.name.endsWith(".xml") }
            ?.sortedBy { it.name }
            ?: emptyList()
        assertTrue("expected the full glyph set, found ${files.size}", files.size >= 40)
        files.forEach { file ->
            val xml = file.readText()
            assertTrue("${file.name}: 48-unit grid", xml.contains("android:viewportWidth=\"48\""))
            val widths = Regex("android:strokeWidth=\"([0-9.]+)\"")
                .findAll(xml).map { it.groupValues[1] }.toSet()
            assertTrue("${file.name}: one stroke weight, found $widths", widths.size <= 1)
            if (widths.isNotEmpty()) {
                assertTrue("${file.name}: stroke weight 3", widths.single() == "3")
            }
            val colours = Regex("#[0-9A-Fa-f]{8}").findAll(xml).map { it.value.uppercase() }.toSet()
            assertTrue(
                "${file.name}: only white ink (tinted at draw time), found $colours",
                colours.all { it == "#FFFFFFFF" || it == "#00000000" }
            )
        }
    }
}
