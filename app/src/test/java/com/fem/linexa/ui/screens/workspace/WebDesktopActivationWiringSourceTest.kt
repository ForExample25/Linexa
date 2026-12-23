package com.fem.linexa.ui.screens.workspace

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Source pins for the Web Desktop activation path. The project has no Compose
 * harness for these state transitions ((a)), so the wiring is asserted
 * where it lives: card → ViewModel → repository, and the VNC/GPU paths that
 * must remain untouched.
 */
class WebDesktopActivationWiringSourceTest {

    private lateinit var root: File

    @Before
    fun locate() {
        val marker = "src/main/java/com/fem/linexa/ui/screens/workspace/FeaturesTab.kt"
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

    private fun src(path: String): String =
        File(root, "src/main/java/com/fem/linexa/$path").readText()

    private val tab: String get() = src("ui/screens/workspace/FeaturesTab.kt")
    private val panels: String get() = src("ui/screens/workspace/FeatureSettingsPanels.kt")
    private val screen: String get() = src("ui/screens/workspace/WorkspaceScreen.kt")
    private val graph: String get() = src("ui/screens/workspace/WorkspaceNavGraph.kt")
    private val vm: String get() = src("ui/screens/workspace/WorkspaceDetailViewModel.kt")

    @Test
    fun `the Web switch lives in the new card and writes the canonical toggle`() {
        assertTrue(
            "the card must receive the persisted Web activation state",
            tab.contains("webDesktopEnabled: Boolean = false") &&
                tab.contains("webEnabled = webDesktopEnabled")
        )
        assertTrue(
            "Web activation must write the canonical desktop toggle through the ViewModel",
            tab.contains("onWebEnabledChange = { enabled -> onToggleChange(FEATURE_DESKTOP, enabled) }")
        )
        assertTrue(
            "WorkspaceScreen must forward the resolved desktop state to the card",
            screen.contains("webDesktopEnabled = desktopEnabled,")
        )
        assertTrue(
            "the forwarded intent must be persisted by WorkspaceDetailViewModel",
            graph.contains("onFeatureToggle = { id, enabled ->") &&
                graph.contains("viewModel.setFeatureToggle(")
        )
        assertTrue(
            "the legacy Desktop row must stay removed",
            tab.contains("features.filterNot { it.id == FEATURE_DESKTOP }") &&
                !tab.contains("isDesktop")
        )
    }

    @Test
    fun `the activation switch is rendered only in Web mode`() {
        val panel = panels.substringAfter("fun DesktopSettingsPanel(")
            .substringBefore("private fun DesktopFieldLabel(")
        assertTrue(
            "the panel must accept state and a callback",
            panel.contains("webEnabled: Boolean = false") &&
                panel.contains("onWebEnabledChange: (Boolean) -> Unit = {}")
        )
        assertTrue(
            "only Web mode receives the activation switch",
            panel.contains("WEBVIEW -> WebModeSettings(") &&
                panel.contains("webEnabled = webEnabled")
        )
        val web = panels.substringAfter("private fun WebModeSettings(")
            .substringBefore("private fun desktopResolutionLabel(")
        assertTrue(
            "the Web switch reads persisted state and uses the Haven control",
            web.contains("checked = webEnabled") &&
                web.contains("HSwitch(") &&
                web.contains("R.string.feature_settings_desktop_web_enable_label")
        )
        val vnc = panels.substringAfter("private fun VncModeSettings(")
            .substringBefore("private fun WebModeSettings(")
        assertFalse(
            "VNC mode must not show the Web activation switch",
            vnc.contains("feature_settings_desktop_web_enable_label")
        )
    }

    @Test
    fun `mode resolution keeps Web intent-only and VNC capability-driven`() {
        assertTrue(
            "Web mode must use the canonical intent resolver",
            vm.contains("WorkspaceCapabilities.webDesktopEnabled(") &&
                vm.contains("persistedToggles = metadata.featureToggles,")
        )
        assertTrue(
            "VNC mode must keep the live RootFS probe",
            vm.contains("WorkspaceCapabilities.desktopAvailable(") &&
                vm.contains("RootFsCapabilityProbe.hasDesktopCapability(")
        )
    }

    @Test
    fun `enabling Web must not provision VNC credentials`() {
        val persist = vm.substringAfter("private suspend fun persistFeatureToggle")
            .substringBefore("repository.setFeatureToggle(workspaceId, featureId, enabled)")
        assertTrue(
            "the intent marker is written for every mode",
            persist.contains("ATTR_DESKTOP_INTENT to enabled.toString()")
        )
        assertTrue(
            "VNC password provisioning stays behind the needsDesktop guard",
            persist.contains("if (needsDesktop) {") &&
                persist.contains("passwordToGenerateOnEnable(") &&
                persist.substringBefore("if (needsDesktop) {")
                    .contains("passwordToGenerateOnEnable(").not()
        )
    }

    @Test
    fun `navigation entry follows the same persisted state`() {
        assertTrue(
            "the Desktop entry is gated on the derived desktopEnabled flag",
            screen.contains("if (desktopEnabled) {") &&
                screen.contains("onClick = onOpenDesktop,")
        )
    }

    @Test
    fun `obsolete blocked-toggle plumbing is gone`() {
        assertFalse(vm.contains("_desktopToggleBlocked"))
        assertFalse(vm.contains("clearDesktopToggleBlocked"))
        assertFalse(tab.contains("desktopToggleBlocked"))
        assertFalse(screen.contains("desktopToggleBlocked"))
        assertFalse(graph.contains("desktopToggleBlocked"))
    }

    @Test
    fun `GPU Acceleration wiring is unchanged`() {
        assertTrue(
            "the GPU row keeps its own probe, state and switch guard",
            tab.contains("VirglHostServer.probe(") &&
                tab.contains("val isGpu = feature.id == FEATURE_GPU") &&
                tab.contains("if (isGpu) gpuDisplay.toggleEnabled else true")
        )
        assertTrue(
            "only the Desktop feature is filtered from the grouped rows",
            tab.contains("features.filterNot { it.id == FEATURE_DESKTOP }")
        )
    }
}
