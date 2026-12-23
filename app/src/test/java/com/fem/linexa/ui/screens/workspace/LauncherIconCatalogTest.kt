package com.fem.linexa.ui.screens.workspace

import com.fem.linexa.R
import com.fem.linexa.domain.launcher.LauncherApp
import com.fem.linexa.ui.screens.workspace.AppStatePolicy.TileStatus
import androidx.compose.ui.graphics.toArgb
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The Apps launcher's icon identity layer.
 *
 * These are JVM tests on purpose: resolution, determinism, installation-state
 * painting and responsive sizing are all pure data, so the "an unknown app is
 * never branded as the terminal", "installed is full colour / not-installed is
 * softened and carries the download cue / unknown is neutral" and "twenty
 * silhouettes, stable per id" contracts are asserted without a screenshot or a
 * device.
 *
 * The tonal redesign (2026-12-07) widened the silhouette set to twenty and
 * made both silhouette and colour follow the application's type/family.
 */
class LauncherIconCatalogTest {

    private fun app(
        id: String,
        iconKey: String? = null,
        category: String? = null,
        name: String = id.substringAfter(':')
    ) = LauncherApp(
        id = id,
        name = name,
        description = null,
        iconKey = iconKey,
        category = category,
        launchCommand = null,
        installCommand = null,
        removeCommand = null,
        verificationPackages = emptyList(),
        verificationExecutables = emptyList(),
        launchAsRoot = false
    )

    /** The shipped catalog's application ids, in catalog order. */
    private val shippedIds = listOf(
        "onlyoffice", "libreoffice", "gimp", "krita", "octave", "kdenlive",
        "visual-studio-code", "vlc", "thunderbird", "chromium-browser",
        "firefox-esr", "firefox", "pycharm", "build-essential", "build-tools",
        "base-devel", "build-base", "cmake", "python3", "nodejs", "openjdk",
        "golang", "rust", "git", "claude-code", "wine", "net-tools",
        "curl-wget", "openssh-client", "core-tools", "htop", "vim", "btop"
    ).map { "builtin:$it" }

    @Test
    fun everyShippedBrandResolvesToItsOwnVector() {
        val expected = mapOf(
            "builtin:firefox-esr" to R.drawable.ic_app_firefox,
            "builtin:firefox" to R.drawable.ic_app_firefox,
            "builtin:chromium-browser" to R.drawable.ic_app_chromium,
            "builtin:visual-studio-code" to R.drawable.ic_app_vscode,
            "builtin:vlc" to R.drawable.ic_app_vlc,
            "builtin:libreoffice" to R.drawable.ic_app_libreoffice,
            "builtin:onlyoffice" to R.drawable.ic_app_onlyoffice,
            "builtin:gimp" to R.drawable.ic_app_gimp,
            "builtin:krita" to R.drawable.ic_app_krita,
            "builtin:thunderbird" to R.drawable.ic_app_thunderbird,
            "builtin:claude-code" to R.drawable.ic_app_claude,
            "builtin:kdenlive" to R.drawable.ic_app_kdenlive,
            "builtin:octave" to R.drawable.ic_app_octave,
            "builtin:pycharm" to R.drawable.ic_app_pycharm,
            "builtin:python3" to R.drawable.ic_app_python,
            "builtin:nodejs" to R.drawable.ic_app_node,
            "builtin:openjdk" to R.drawable.ic_app_java,
            "builtin:golang" to R.drawable.ic_app_go,
            "builtin:rust" to R.drawable.ic_app_rust,
            "builtin:git" to R.drawable.ic_app_git,
            "builtin:wine" to R.drawable.ic_app_wine,
            "builtin:vim" to R.drawable.ic_app_vim,
            "builtin:build-essential" to R.drawable.ic_app_gcc,
            "builtin:cmake" to R.drawable.ic_app_cmake,
            "builtin:htop" to R.drawable.ic_app_htop,
            "builtin:btop" to R.drawable.ic_app_btop,
            "builtin:openssh-client" to R.drawable.ic_app_ssh,
            "builtin:curl-wget" to R.drawable.ic_app_curl,
            "builtin:net-tools" to R.drawable.ic_app_network,
            "builtin:core-tools" to R.drawable.ic_app_tools
        )
        expected.forEach { (id, drawable) ->
            assertEquals(
                "wrong brand mark for $id",
                drawable,
                LauncherIconCatalog.resolve(id, null, null).drawableRes
            )
        }
    }

    @Test
    fun unknownApplicationUsesTheGenericApplicationMarkNeverTheTerminal() {
        val spec = LauncherIconCatalog.resolve("builtin:some-future-tool", null, null)
        assertEquals(R.drawable.ic_app_generic, spec.drawableRes)
        assertEquals(LauncherIconCatalog.GENERIC_BRAND, spec.brandKey)
        // The Commands grid's fallback is the terminal glyph (honest for a
        // command card); an application must not inherit it.
        assertNotEquals(WorkspaceShortcuts.iconFor(null), spec.drawableRes)
    }

    @Test
    fun anActionIconKeyNeverBrandsAnApplication() {
        // `terminal` is a COMMAND key. It must not turn an app into a terminal
        // tile; the category fallback wins instead.
        val spec = LauncherIconCatalog.resolve("builtin:custom", "terminal", "Development")
        assertEquals(R.drawable.ic_app_cat_dev, spec.drawableRes)
        assertEquals("cat_dev", spec.brandKey)
    }

    @Test
    fun applicationLevelIconKeyWinsOverTheId() {
        val spec = LauncherIconCatalog.resolve("builtin:unknown", "vlc", null)
        assertEquals(R.drawable.ic_app_vlc, spec.drawableRes)
    }

    @Test
    fun categoryFallbacksCoverTheShippedCategories() {
        val expected = mapOf(
            "Browsers" to R.drawable.ic_app_cat_browser,
            "Development" to R.drawable.ic_app_cat_dev,
            "Software Management" to R.drawable.ic_app_cat_software,
            "Windows Software" to R.drawable.ic_app_cat_windows,
            "Networking" to R.drawable.ic_app_cat_network,
            "Shell & Utilities" to R.drawable.ic_app_cat_tools,
            "System Tools" to R.drawable.ic_app_cat_system,
            "System" to R.drawable.ic_app_cat_system,
            "Graphics" to R.drawable.ic_app_cat_graphics,
            "Media" to R.drawable.ic_app_cat_media,
            "Science" to R.drawable.ic_app_cat_science
        )
        expected.forEach { (category, drawable) ->
            assertEquals(
                "wrong category fallback for $category",
                drawable,
                LauncherIconCatalog.resolve("builtin:unknown", null, category).drawableRes
            )
        }
    }

    @Test
    fun everyBundledVectorIsDistinctAndTheCatalogIsNotEmpty() {
        val vectors = LauncherIconCatalog.brandKeys().map {
            LauncherIconCatalog.specOf(it).drawableRes
        }
        assertTrue("the catalog should ship the full brand set", vectors.size >= 38)
        // Only the generic mark may repeat (specOf() falls back to it).
        val duplicates = vectors.groupingBy { it }.eachCount().filterValues { it > 1 }
        assertTrue("unexpected duplicate vectors: $duplicates", duplicates.isEmpty())
    }

    private fun brandOf(id: String): String =
        LauncherIconCatalog.resolve(id, null, null).brandKey

    @Test
    fun identityIsStableAndStaysInsideTheApplicationTypesPool() {
        shippedIds.forEach { id ->
            val brand = brandOf(id)
            val family = LauncherBadgeIdentity.familyOf(brand)
            val shape = LauncherBadgeIdentity.shapeFor(id, brand)
            val tone = LauncherBadgeIdentity.toneIndexFor(id, brand)
            // Deterministic: the same id always gets the same look.
            assertEquals(shape, LauncherBadgeIdentity.shapeFor(id, brand))
            assertEquals(tone, LauncherBadgeIdentity.toneIndexFor(id, brand))
            // Typed: the look comes from the family's own pools.
            assertTrue("$id: $shape is not in ${family.name}'s pool", shape in family.shapes)
            assertTrue("$id: tone $tone is not in ${family.name}'s tones", tone in family.tones)
            assertTrue("tone $tone must exist in the palette", tone in 0 until LauncherBadgePalette.size)
        }
        val shapes = shippedIds.map { LauncherBadgeIdentity.shapeFor(it, brandOf(it)) }.toSet()
        assertTrue("expected at least 8 silhouettes, got ${shapes.size}", shapes.size >= 8)
    }

    @Test
    fun applicationsOfTheSameTypeShareTheirFamilyAndDifferentTypesDoNot() {
        fun family(id: String) = LauncherBadgeIdentity.familyOf(brandOf("builtin:$id"))
        assertEquals(LauncherBadgeFamily.BROWSER, family("firefox-esr"))
        assertEquals(LauncherBadgeFamily.BROWSER, family("chromium-browser"))
        assertEquals(LauncherBadgeFamily.MEDIA, family("vlc"))
        assertEquals(LauncherBadgeFamily.MEDIA, family("kdenlive"))
        assertEquals(LauncherBadgeFamily.GRAPHICS, family("gimp"))
        assertEquals(LauncherBadgeFamily.GRAPHICS, family("krita"))
        assertEquals(LauncherBadgeFamily.OFFICE, family("libreoffice"))
        assertEquals(LauncherBadgeFamily.OFFICE, family("thunderbird"))
        assertEquals(LauncherBadgeFamily.SCIENCE, family("octave"))
        assertEquals(LauncherBadgeFamily.WINDOWS, family("wine"))
        listOf(
            "visual-studio-code", "pycharm", "vim", "python3", "nodejs", "openjdk",
            "golang", "rust", "git", "cmake", "build-essential", "claude-code"
        ).forEach { assertEquals(it, LauncherBadgeFamily.DEVELOPMENT, family(it)) }
        listOf("net-tools", "curl-wget", "openssh-client")
            .forEach { assertEquals(it, LauncherBadgeFamily.NETWORK, family(it)) }
        listOf("htop", "btop", "core-tools")
            .forEach { assertEquals(it, LauncherBadgeFamily.SYSTEM, family(it)) }
    }

    @Test
    fun everyKnownBrandHasARealFamilyAndOnlyTheGenericMarkIsGeneric() {
        LauncherIconCatalog.brandKeys().forEach { key ->
            val family = LauncherBadgeFamily.ofBrand(key)
            if (key == "app") {
                assertEquals(LauncherBadgeFamily.GENERIC, family)
            } else {
                assertTrue("$key must not fall into GENERIC", family != LauncherBadgeFamily.GENERIC)
            }
        }
        assertEquals(LauncherBadgeFamily.GENERIC, LauncherBadgeFamily.ofBrand("something-unknown"))
    }

    @Test
    fun categoryFallbacksLookLikeTheBrandsOfTheirCategory() {
        assertEquals(LauncherBadgeFamily.BROWSER, LauncherBadgeFamily.ofBrand("cat_browser"))
        assertEquals(LauncherBadgeFamily.DEVELOPMENT, LauncherBadgeFamily.ofBrand("cat_dev"))
        assertEquals(LauncherBadgeFamily.OFFICE, LauncherBadgeFamily.ofBrand("cat_software"))
        assertEquals(LauncherBadgeFamily.MEDIA, LauncherBadgeFamily.ofBrand("cat_media"))
        assertEquals(LauncherBadgeFamily.GRAPHICS, LauncherBadgeFamily.ofBrand("cat_graphics"))
        assertEquals(LauncherBadgeFamily.SCIENCE, LauncherBadgeFamily.ofBrand("cat_science"))
        assertEquals(LauncherBadgeFamily.NETWORK, LauncherBadgeFamily.ofBrand("cat_network"))
        assertEquals(LauncherBadgeFamily.SYSTEM, LauncherBadgeFamily.ofBrand("cat_system"))
        assertEquals(LauncherBadgeFamily.SYSTEM, LauncherBadgeFamily.ofBrand("cat_tools"))
        assertEquals(LauncherBadgeFamily.WINDOWS, LauncherBadgeFamily.ofBrand("cat_windows"))
    }

    @Test
    fun everyFamilyOwnsADistinctMainColourAndEverySilhouetteIsUsed() {
        val primaries = LauncherBadgeFamily.entries.map { it.tones.first() }
        assertEquals("primary colours must be unique", primaries.size, primaries.toSet().size)
        LauncherBadgeFamily.entries.forEach { family ->
            assertTrue("${family.name} needs a pool of silhouettes", family.shapes.size >= 3)
            assertEquals(
                "${family.name} pool has duplicates",
                family.shapes.size,
                family.shapes.toSet().size
            )
        }
        val used = LauncherBadgeFamily.entries.flatMap { it.shapes }.toSet()
        assertEquals(
            "every picked silhouette must belong to some family",
            LauncherShapeKind.entries.toSet(),
            used
        )
    }

    @Test
    fun installedIsBrightNotInstalledIsGhostedAndUnknownIsNeutral() {
        val installed = LauncherInstallVisual.of(TileStatus.INSTALLED)
        assertEquals(1f, installed.badgeAlpha, 0.001f)
        assertTrue(!installed.neutralPlate)
        assertTrue(!installed.showProgress)

        val absent = LauncherInstallVisual.of(TileStatus.NOT_INSTALLED)
        // Softened, NOT faded out: a fresh workspace shows every app as
        // not-installed, and a 45% fade made the whole grid muddy.
        assertTrue("not-installed must be softened", absent.badgeAlpha in 0.70f..0.85f)
        assertTrue("not-installed must carry the download cue", absent.showInstallCue)
        assertTrue(!installed.showInstallCue)
        assertTrue(!absent.neutralPlate)
        assertTrue(!absent.showProgress)

        val unknown = LauncherInstallVisual.of(TileStatus.UNKNOWN)
        assertTrue("unknown must stay visible, never look absent", unknown.badgeAlpha >= 0.85f)
        assertTrue("unknown needs a distinct neutral plate", unknown.neutralPlate)
        assertTrue("unknown must not fabricate progress", !unknown.showProgress)
        assertTrue("unknown must not claim the app is absent", !unknown.showInstallCue)
    }

    @Test
    fun onlyGenuinelyRunningWorkShowsProgress() {
        listOf(
            TileStatus.INSTALLING,
            TileStatus.VERIFYING,
            TileStatus.UPDATING,
            TileStatus.REMOVING
        ).forEach { status ->
            assertTrue("$status should show progress", LauncherInstallVisual.of(status).showProgress)
        }
        listOf(
            TileStatus.INSTALLED,
            TileStatus.RUNNING,
            TileStatus.NOT_INSTALLED,
            TileStatus.FAILED,
            TileStatus.CANCELLED,
            TileStatus.UNKNOWN,
            TileStatus.INTERRUPTED
        ).forEach { status ->
            assertTrue("$status must not show progress", !LauncherInstallVisual.of(status).showProgress)
        }
    }

    @Test
    fun failedAndCancelledReadAsAbsentNotAsInstalled() {
        listOf(TileStatus.FAILED, TileStatus.CANCELLED).forEach { status ->
            val visual = LauncherInstallVisual.of(status)
            assertTrue("$status must be softened", visual.badgeAlpha < 0.9f)
            assertTrue("$status must carry the download cue", visual.showInstallCue)
        }
    }

    @Test
    fun columnsAndBadgeFollowTheAvailableWidth() {
        // phone → tablet → desktop, with the exact column the width fits.
        val cases = listOf(
            320f to 3,
            360f to 3,
            480f to 4,
            600f to 5,
            840f to 6
        )
        cases.forEach { (width, columns) ->
            val metrics = LauncherGridSizing.metricsFor(width)
            assertEquals("columns at ${width}dp", columns, metrics.columns)
            assertTrue(
                "badge must fit the cell at ${width}dp",
                metrics.badgeSizeDp <= metrics.cellWidthDp
            )
            val band = if (width >= LauncherGridSizing.TABLET_WIDTH_DP) {
                84f..104f
            } else {
                76f..96f
            }
            assertTrue(
                "badge ${metrics.badgeSizeDp}dp outside $band at ${width}dp",
                metrics.badgeSizeDp in band
            )
        }
    }

    @Test
    fun theGridNeverDropsBelowTwoOrExceedsSixColumns() {
        assertEquals(2, LauncherGridSizing.columnsFor(0f))
        assertEquals(2, LauncherGridSizing.columnsFor(120f))
        assertEquals(6, LauncherGridSizing.columnsFor(2000f))
        assertTrue(LauncherGridSizing.MAX_COLUMNS <= 6)
    }

    @Test
    fun theBadgeGrowsWithTheCellButStaysBounded() {
        val narrow = LauncherGridSizing.metricsFor(320f).badgeSizeDp
        val wide = LauncherGridSizing.metricsFor(840f).badgeSizeDp
        assertTrue("the wide window should use a larger badge", wide > narrow)
        assertTrue(wide <= LauncherGridSizing.MAX_TABLET_BADGE_DP.toFloat())
    }

    @Test
    fun pressFeedbackIsVisibleAndControlled() {
        assertTrue(LauncherPress.PRESSED_SCALE in 0.90f..0.95f)
        assertTrue(LauncherPress.PRESSED_ROTATION_DEG != 0f)
        assertTrue(kotlin.math.abs(LauncherPress.PRESSED_ROTATION_DEG) <= 4f)
        assertTrue(LauncherPress.PRESSED_LIFT.value > 0f)
        assertTrue(LauncherPress.HELD_WOBBLE_DEG in 0.1f..1.5f)
    }

    // --- Tonal redesign (reference-matched badge) ---------------------------------

    private fun luminance(c: androidx.compose.ui.graphics.Color): Double {
        fun lin(v: Float): Double {
            val x = v.toDouble()
            return if (x <= 0.03928) x / 12.92 else Math.pow((x + 0.055) / 1.055, 2.4)
        }
        return 0.2126 * lin(c.red) + 0.7152 * lin(c.green) + 0.0722 * lin(c.blue)
    }

    private fun contrast(
        a: androidx.compose.ui.graphics.Color,
        b: androidx.compose.ui.graphics.Color
    ): Double {
        val hi = maxOf(luminance(a), luminance(b))
        val lo = minOf(luminance(a), luminance(b))
        return (hi + 0.05) / (lo + 0.05)
    }

    @Test
    fun everyTonePairKeepsTheGlyphReadableOnItsPlateInBothThemes() {
        assertEquals(12, LauncherBadgePalette.size)
        for (index in 0 until LauncherBadgePalette.size) {
            listOf(false, true).forEach { dark ->
                val tone = LauncherBadgePalette.toneAt(index, dark)
                val ratio = contrast(tone.container, tone.onContainer)
                assertTrue(
                    "tone $index (dark=$dark) contrast $ratio is below 4.5:1",
                    ratio >= 4.5
                )
            }
        }
    }

    @Test
    fun lightPlatesArePastelAndDarkPlatesAreDeep() {
        for (index in 0 until LauncherBadgePalette.size) {
            val light = LauncherBadgePalette.toneAt(index, dark = false)
            val dark = LauncherBadgePalette.toneAt(index, dark = true)
            assertTrue("light plate $index should be pale", luminance(light.container) > 0.55)
            assertTrue("dark plate $index should be deep", luminance(dark.container) < 0.15)
            assertTrue(
                "the dark theme glyph must be lighter than its plate",
                luminance(dark.onContainer) > luminance(dark.container)
            )
        }
    }

    @Test
    fun theFirstThreeTonesAreTheApprovedReferenceColours() {
        val expected = listOf(
            0xFFC4F1F7.toInt() to 0xFF335C62.toInt(),
            0xFFBDEED1.toInt() to 0xFF315B45.toInt(),
            0xFFD3E8D9.toInt() to 0xFF3C5B4A.toInt()
        )
        expected.forEachIndexed { index, (container, glyph) ->
            val tone = LauncherBadgePalette.toneAt(index, dark = false)
            assertEquals(container, tone.container.toArgb())
            assertEquals(glyph, tone.onContainer.toArgb())
        }
    }

    @Test
    fun theBadgeNoLongerTiltsThePlate() {
        shippedIds.forEach { id ->
            assertEquals(0f, LauncherBadgeIdentity.rotationDegrees(id), 0f)
        }
    }

    @Test
    fun theSilhouetteSetIsTheTwentyPickedShapes() {
        assertEquals(
            listOf(
                "PILL_RISING", "COOKIE7", "COOKIE12", "COOKIE6", "COOKIE4", "GEM",
                "HEXAGON_FLAT", "PENTAGON", "GHOST", "CLOVER4", "CLOVER8", "FLOWER8",
                "SOFT_BURST12", "SUNNY8", "SOFT_DIAMOND", "PEBBLE", "LEAF", "BUBBLE",
                "TEARDROP", "MIXED"
            ),
            LauncherShapeKind.entries.map { it.name }
        )
    }

    @Test
    fun everyBrandGlyphFillsAboutAThirdOfThePlate() {
        LauncherIconCatalog.brandKeys().forEach { key ->
            val fraction = LauncherIconCatalog.specOf(key).glyphFraction
            assertTrue("glyph $key fraction $fraction", fraction in 0.46f..0.54f)
        }
    }
}
