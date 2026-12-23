package com.fem.linexa.ui.screens.workspace

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 *  wiring pins — the four-state GPU model must actually reach the row:
 *
 *  - the tab probes the shipped APK (`VirglHostServer.probe`), not a guess;
 *  - the registry degradation (same key the supervisor writes) is handed in
 *    from the runtime state;
 *  - the switch is disabled when the build cannot provide the feature;
 *  - the unavailable/degraded reasons are rendered in both locales.
 *
 * The state rules themselves are covered by [GpuFeatureDisplayTest]; these
 * pins exist because a correct model that nothing calls would compile.
 */
class GpuFeatureWiringSourceTest {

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

    private fun src(p: String) = File(root, "src/main/java/com/fem/linexa/$p").readText()
    private fun res(p: String) = File(root, "src/main/res/$p").readText()

    @Test
    fun theTabProbesTheShippedApkAndResolvesTheDisplayState() {
        val tab = src("ui/screens/workspace/FeaturesTab.kt")
        assertTrue(
            "the tab must probe the shipped APK's native libraries",
            Regex("""VirglHostServer\.probe\(context\.applicationInfo\.nativeLibraryDir(?:\.orEmpty\(\))?""")
                .containsMatchIn(tab)
        )
        assertTrue(tab.contains("GpuFeatureDisplay.resolve("))
        // `gpuDisplay` is resolved once at the top of the tab and is non-null
        // from there on, so the row reads its state directly (the old
        // `gpuDisplay?.state` was a redundant null-safe access).
        assertTrue(tab.contains("isGpu -> when (gpuDisplay.state)"))
        assertTrue(tab.contains("feature_gpu_status_unavailable"))
        assertTrue(tab.contains("feature_gpu_status_degraded"))
    }

    @Test
    fun theSwitchIsDisabledForAnUnavailableFeature() {
        val tab = src("ui/screens/workspace/FeaturesTab.kt")
        assertTrue(
            "the GPU row's switch follows the resolved display state",
            tab.contains("if (isGpu) gpuDisplay.toggleEnabled else true")
        )
        val item = src("ui/components/FeatureItem.kt")
        assertTrue(item.contains("toggleEnabled: Boolean = true"))
        assertTrue(item.contains("enabled = toggleEnabled"))
    }

    @Test
    fun theDegradationComesFromTheRegistryComponentTheSupervisorWrites() {
        val screen = src("ui/screens/workspace/WorkspaceScreen.kt")
        assertTrue(screen.contains("gpuDegradedReason = runtimeState.degradations()"))
        assertTrue(screen.contains("it.component == VirglHostServer.HEALTH_COMPONENT"))

        val server = src("service/runtime/graphics/VirglHostServer.kt")
        assertTrue(server.contains("const val HEALTH_COMPONENT: String = \"gpu\""))

        val supervisor = src("service/runtime/graphics/WorkspaceGpuSupervisor.kt")
        assertTrue(supervisor.contains("VirglHostServer.HEALTH_COMPONENT"))
    }

    @Test
    fun bothLocalesExplainWhyTheFeatureIsUnavailable() {
        val en = res("values/strings.xml")
        val fa = res("values-fa/strings.xml")
        assertTrue(en.contains("Unavailable in this build (missing: %1\$s)"))
        assertTrue(en.contains("On — degraded: %1\$s"))
        assertTrue(fa.contains("در این نسخه در دسترس نیست (فایل‌های غایب: %1\$s)"))
        assertTrue(fa.contains("روشن — دچار اختلال: %1\$s"))
    }
}
