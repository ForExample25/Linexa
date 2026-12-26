package com.fem.linexa.ui.screens.desktop

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Desktop Backends structural wiring guard (2026-12-25).
 *
 * The pure selection/persistence contracts are pinned by
 * [com.fem.linexa.service.runtime.features.DesktopBackendsAndPresetsTest] and
 * [com.fem.linexa.service.runtime.features.DesktopModesTest]. What those tests
 * cannot see is the actual dispatch in `DesktopViewModel`: that the user can
 * select both backends, that an X11 failure is reported explicitly and never
 * silently replaced by the VNC path, and that provider selection is
 * feature-detected rather than hardcoded to a device. Those are ordering and
 * call-site invariants in an `AndroidViewModel`, so they are pinned at the
 * source level using the same idiom as
 * [DesktopStartupProbeWiringSourceTest].
 */
class DesktopBackendSelectionWiringSourceTest {

    private lateinit var moduleRoot: File

    @Before
    fun locateModuleRoot() {
        val marker = File("src/main/java/com/fem/linexa/MainActivity.kt")
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            if (File(dir, marker.path).exists()) {
                moduleRoot = dir
                return
            }
            dir = dir.parentFile
        }
        moduleRoot = File(".")
    }

    private fun source(path: String): String =
        File(moduleRoot, "src/main/java/com/fem/linexa/$path").readText()

    private fun codeOnly(source: String): String = source
        .lines()
        .filterNot { line ->
            val t = line.trimStart()
            t.startsWith("//") || t.startsWith("*") || t.startsWith("/**") || t.startsWith("/*")
        }
        .joinToString("\n")

    private val viewModel: String get() = source("ui/screens/desktop/DesktopViewModel.kt")
    private val screen: String get() = source("ui/screens/desktop/DesktopScreen.kt")
    private val settingsPanels: String get() = source("ui/screens/workspace/FeatureSettingsPanels.kt")

    private val startDesktopCode: String
        get() = codeOnly(
            viewModel
                .substringAfter("fun startDesktop(workspaceId: String, backendOverride: GuiBackend? = null)")
                .substringBefore("private suspend fun startVncDesktop(")
        )

    private val startX11Code: String
        get() = codeOnly(
            viewModel
                .substringAfter("private suspend fun startX11Desktop(")
                .substringBefore("private suspend fun startWebDesktop(")
        )

    // ── selection ──────────────────────────────────────────────────────────

    @Test
    fun startDesktopDispatchesByRunModeThenBackendWithAnExplicitOverride() {
        val code = startDesktopCode
        assertTrue(
            "WebView run mode must keep its own start path",
            code.contains("DesktopRunMode.WEBVIEW -> startWebDesktop(")
        )
        assertTrue(
            "VNC run mode must resolve the persisted backend with the fallback override first",
            code.contains("DesktopRunMode.VNC -> when (backendOverride ?: desktopConfig.desktopBackend)")
        )
        assertTrue("X11 backend must call the X11 start path", code.contains("GuiBackend.X11 -> startX11Desktop("))
        assertTrue("VNC backend must call the VNC start path", code.contains("GuiBackend.VNC -> startVncDesktop("))
    }

    @Test
    fun theSettingsPanelOffersBothBackendsAndPersistsTheChoice() {
        val code = codeOnly(settingsPanels)
        assertTrue(
            "the settings UI must enumerate the backend enum rather than hardcoding one option",
            code.contains("GuiBackend.entries.forEach { backend ->")
        )
        assertTrue(
            "selecting a backend chip must update the persisted desktopBackend field",
            code.contains("settings.copy(desktopBackend = backend)")
        )
        assertTrue(
            "the selected chip must reflect the persisted setting",
            code.contains("selected = settings.desktopBackend == backend")
        )
    }

    // ── explicit failure, never a silent switch ───────────────────────────

    @Test
    fun x11FailureIsReportedAndNeverCallsTheVncStartPath() {
        val code = startX11Code
        assertTrue(
            "X11 failures must surface as the explicit X11Failed state",
            code.contains("DesktopUiState.X11Failed(reason)")
        )
        assertTrue(
            "the catch path must also surface X11Failed rather than a generic error or a silent fallback",
            code.contains("_desktopState.value = DesktopUiState.X11Failed(")
        )
        assertFalse(
            "startX11Desktop must never silently start the VNC backend",
            code.contains("startVncDesktop(")
        )
        assertFalse(
            "startX11Desktop must never re-enter startDesktop with another backend",
            code.contains("startDesktop(")
        )
    }

    @Test
    fun theScreenOffersVncAsAVisibleFallbackFromX11Failed() {
        val block = codeOnly(
            screen
                .substringAfter("is DesktopUiState.X11Failed ->")
                .substringBefore("is DesktopUiState.NoSession ->")
        )
        assertTrue(
            "the X11Failed panel must pass a VNC fallback action: $block",
            block.contains("onFallback = { viewModel.startDesktop(workspaceId, GuiBackend.VNC) }")
        )
        assertTrue(
            "the fallback needs a visible label (never an unnamed or automatic switch)",
            block.contains("fallbackLabel = stringResource(")
        )
    }

    // ── provider detection is feature-based, not device-based ─────────────

    @Test
    fun x11ProviderSelectionIsFeatureDetected() {
        val code = startX11Code
        assertTrue("must probe the external app", code.contains("val appInstalled = isTermuxX11AppInstalled()"))
        assertTrue(
            "must probe the guest helper",
            code.contains("TermuxX11.HELPER_PROBE_COMMAND")
        )
        assertTrue(
            "TERMUX_X11 only when BOTH app and guest helper exist; otherwise the Xvnc provider",
            code.contains("if (appInstalled && helperFound) X11Provider.TERMUX_X11 else X11Provider.XVNC")
        )
        assertTrue(
            "the selected provider must be recorded for the user/diagnostics",
            code.contains("X11 provider=\${provider.label}")
        )
    }

    @Test
    fun noDesktopCodeBranchesOnTheDeviceModelOrVendor() {
        val pattern = Regex("""Build\.(MODEL|MANUFACTURER|BRAND|DEVICE|PRODUCT|HARDWARE|FINGERPRINT)\b""")
        val dirs = listOf(
            "ui/screens/desktop",
            "service/runtime/desktop"
        )
        dirs.forEach { dir ->
            val files = File(moduleRoot, "src/main/java/com/fem/linexa/$dir")
                .listFiles { f -> f.isFile && f.extension == "kt" }
                .orEmpty()
            assertTrue("expected Kotlin sources in $dir", files.isNotEmpty())
            files.forEach { file ->
                val code = codeOnly(file.readText())
                assertFalse(
                    "${file.name} must not branch on device identity",
                    pattern.containsMatchIn(code)
                )
            }
        }
    }
}
