package com.fem.linexa.ui.screens.workspace

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Structural guard for the Desktop settings card.
 *
 * The card renders the Desktop controls as their own surface, below the
 * feature rows, with exactly three primary controls — Run mode, Framebuffer
 * resolution, Touch input — and a mode-specific hint. The same card also owns
 * every pre-existing Desktop setting (VNC security, backend, preset, the
 * guided installer, the Web fields), so this test pins both halves: the
 * chosen shape **and** the fact that nothing was dropped to achieve it. The
 * superseded feature row (switch + mode summary) is gone, so this card is the
 * tab's only Desktop surface.
 *
 * Like the rest of the `*SourceTest` family, this asserts against module source:
 * the project has no Compose UI harness ((a)), so a screenshot cannot be
 * captured in CI and a layout topology change has to be pinned where it lives.
 */
class DesktopCardConceptSourceTest {

    private lateinit var moduleRoot: File

    @Before
    fun locateModuleRoot() {
        val marker = File("src/main/java/com/fem/linexa/ui/screens/workspace/FeaturesTab.kt")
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

    private val featuresTab: String
        get() = source("src/main/java/com/fem/linexa/ui/screens/workspace/FeaturesTab.kt")

    private val panels: String
        get() = source("src/main/java/com/fem/linexa/ui/screens/workspace/FeatureSettingsPanels.kt")

    @Test
    fun theDesktopCardIsItsOwnCardBelowTheFeatureRows() {
        // Concept frame `fr-feat`: the controls are a `card dsk` of their own,
        // rendered whenever the workspace exposes the feature. The old
        // switch-bearing row is no longer rendered anywhere in this tab.
        assertTrue(
            "FeaturesTab must resolve the Desktop feature before placing its card",
            featuresTab.contains("val desktopFeature = features.firstOrNull { it.id == FEATURE_DESKTOP }")
        )
        val card = featuresTab.substringAfter("if (desktopFeature != null) {")
            .substringBefore("val platformRows")
        assertTrue(
            "the Desktop controls must live in their own HCard",
            card.contains("HCard {") && card.contains("DesktopSettingsPanel(")
        )
        assertTrue(
            "the card carries the feature's own title",
            card.contains("stringResource(R.string.feature_desktop_title)")
        )
    }

    @Test
    fun theLegacyDesktopRowIsNotRendered() {
        // The old row (switch, "VNC desktop" summary, "Off by default" detail
        // lines) was superseded by the standalone card below. It must not come
        // back as a second Desktop surface in the grouped feature rows.
        assertTrue(
            "the grouped feature rows must filter the legacy Desktop feature out",
            featuresTab.contains("features.filterNot { it.id == FEATURE_DESKTOP }")
        )
        val rows = featuresTab.substringAfter("val featureRows = features.filterNot")
            .substringBefore("if (desktopFeature != null) {")
        assertFalse(
            "no Desktop-specific row branch may survive in the grouped card",
            rows.contains("isDesktop")
        )
        assertFalse(
            "the old `isDesktop ->` disclosure branch must not come back",
            rows.contains("isDesktop ->")
        )
    }

    @Test
    fun theThreePrimaryControlsAppearInConceptOrder() {
        val panel = panels.substringAfter("fun DesktopSettingsPanel(")
            .substringBefore("private fun DesktopFieldLabel(")
        val vnc = panels.substringAfter("private fun VncModeSettings(")
            .substringBefore("private fun WebModeSettings(")
        assertTrue(
            "Run mode is the card's first control and a segmented one, not chips",
            panel.contains("R.string.feature_settings_desktop_mode_label") &&
                panel.contains("HSegmented(")
        )
        val resolution = vnc.indexOf("R.string.feature_settings_desktop_resolution_label")
        val touch = vnc.indexOf("R.string.feature_settings_desktop_touch_label")
        assertTrue("resolution label must exist", resolution >= 0)
        assertTrue("Touch input label must exist", touch >= 0)
        assertTrue(
            "concept order is Framebuffer resolution → Touch input",
            resolution < touch
        )
        assertTrue(
            "resolution is a horizontally scrolling chip row (four labels do not fit)",
            vnc.contains("horizontalScroll(rememberScrollState())") && vnc.contains("HChip(")
        )
    }

    @Test
    fun webModeOwnsAnExplicitActivationSwitch() {
        val panel = panels.substringAfter("fun DesktopSettingsPanel(")
            .substringBefore("private fun DesktopFieldLabel(")
        val web = panels.substringAfter("private fun WebModeSettings(")
            .substringBefore("private fun desktopResolutionLabel(")
        val vnc = panels.substringAfter("private fun VncModeSettings(")
            .substringBefore("private fun WebModeSettings(")
        assertTrue(
            "the card must receive the persisted Web activation state",
            panel.contains("webEnabled = webEnabled")
        )
        assertTrue(
            "Web mode shows an explicit enable/disable switch",
            web.contains("R.string.feature_settings_desktop_web_enable_label") &&
                web.contains("HSwitch(") &&
                web.contains("checked = webEnabled")
        )
        assertFalse(
            "VNC mode keeps its own capability-driven activation",
            vnc.contains("feature_settings_desktop_web_enable_label")
        )
    }

    @Test
    fun theTouchHintFollowsTheSelectedMode() {
        assertTrue(
            "the hint must switch with the mode instead of describing only one",
            panels.contains("R.string.feature_settings_desktop_touch_relative_help") &&
                panels.contains("R.string.feature_settings_desktop_touch_direct_help")
        )
    }

    @Test
    fun everyPreservedDesktopSettingStaysReachable() {
        val vnc = panels.substringAfter("private fun VncModeSettings(")
            .substringBefore("private fun WebModeSettings(")
        listOf(
            "feature_settings_desktop_zrle_label",
            "feature_settings_desktop_password_label",
            "feature_settings_desktop_allow_unauth_label",
            "feature_settings_desktop_backend_label",
            "feature_settings_desktop_preset_label"
        ).forEach { key ->
            assertTrue("$key must remain in the VNC panel", vnc.contains("R.string.$key"))
        }
        assertTrue(
            "the guided installer must stay reachable",
            vnc.contains("DesktopInstallSection(")
        )
        assertTrue(
            "the advanced controls sit behind the concept's disclosure",
            vnc.contains("R.string.feature_settings_more") &&
                vnc.contains("R.string.feature_settings_collapse")
        )
        val web = panels.substringAfter("private fun WebModeSettings(")
            .substringBefore("private fun desktopResolutionLabel(")
        assertTrue(
            "the Web run mode keeps its port and command fields",
            web.contains("feature_settings_desktop_web_port_label") &&
                web.contains("feature_settings_desktop_web_command_label")
        )
    }

    @Test
    fun thePanelReadsHavenTokensRatherThanMaterialOnes() {
        // The card lives inside a Haven surface; `MaterialTheme.colorScheme`
        // here would resolve against the app-level M3 scheme and read as a
        // foreign palette (and be plainly wrong under Prompt Native). The
        // pre-existing install sub-cards are out of scope: they are their own
        // progress surface, not part of the concept's three controls.
        val panel = panels.substringAfter("fun DesktopSettingsPanel(")
            .substringBefore("private fun DesktopInstallSection(")
        val vnc = panels.substringAfter("private fun VncModeSettings(")
            .substringBefore("private fun WebModeSettings(")
        assertFalse(
            "the Desktop panel must not mix Material colour roles into a Haven card",
            panel.contains("MaterialTheme.colorScheme")
        )
        assertFalse(
            "the VNC controls must not mix Material colour roles into a Haven card",
            vnc.contains("MaterialTheme.colorScheme")
        )
    }
}
