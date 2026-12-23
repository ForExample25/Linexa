package com.fem.linexa.domain.launcher

import com.fem.linexa.domain.workspace.WorkspaceCapabilities
import com.fem.linexa.service.commands.QuickAppRequirement
import com.fem.linexa.service.commands.QuickCommandMeta
import com.fem.linexa.service.commands.QuickLibc
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * catalog metadata must be compared against measured facts only. These
 * tests pin that an unknown libc/capability never becomes a warning, and that
 * arch/libc mismatches are blocking while capability gaps are soft.
 */
class LauncherCompatibilityTest {

    private fun meta(
        arch: List<String> = emptyList(),
        libc: List<QuickLibc> = emptyList(),
        requires: List<QuickAppRequirement> = emptyList()
    ) = QuickCommandMeta(arch = arch, libc = libc, requires = requires)

    @Test
    fun `null metadata is compatible and issues nothing`() {
        val compatibility = LauncherCompatibility.evaluate(null, AppEnvironment())
        assertTrue(compatibility.issues.isEmpty())
        assertFalse(compatibility.hasBlockingIssue)
    }

    @Test
    fun `aarch64 metadata passes and any other claimed arch blocks`() {
        val supported = meta(arch = listOf("aarch64"))
        assertFalse(
            LauncherCompatibility.evaluate(supported, AppEnvironment()).hasBlockingIssue
        )

        val issue = LauncherCompatibility.evaluate(
            meta(arch = listOf("x86_64")),
            AppEnvironment()
        ).issues.single()
        assertTrue(issue is AppCompatibilityIssue.UnsupportedArch)
        assertEquals(listOf("x86_64"), (issue as AppCompatibilityIssue.UnsupportedArch).required)
        assertEquals("aarch64", issue.actual)

        // A mixed claim that includes this device is still runnable here.
        assertFalse(
            LauncherCompatibility.evaluate(
                meta(arch = listOf("x86_64", "AARCH64")),
                AppEnvironment()
            ).hasBlockingIssue
        )
    }

    @Test
    fun `libc mismatch blocks only when the workspace libc is known`() {
        val glibcApp = meta(libc = listOf(QuickLibc.GLIBC))
        assertFalse(
            LauncherCompatibility.evaluate(
                glibcApp,
                AppEnvironment(libc = QuickLibc.GLIBC)
            ).hasBlockingIssue
        )

        val issue = LauncherCompatibility.evaluate(
            glibcApp,
            AppEnvironment(libc = QuickLibc.MUSL)
        ).issues.single()
        assertTrue(issue is AppCompatibilityIssue.UnsupportedLibc)
        assertEquals(QuickLibc.GLIBC, (issue as AppCompatibilityIssue.UnsupportedLibc).required.single())
        assertEquals(QuickLibc.MUSL, issue.actual)

        // Unknown distro / portable branch: no libc was measured, so no claim.
        assertTrue(
            LauncherCompatibility.evaluate(glibcApp, AppEnvironment(libc = null)).issues.isEmpty()
        )
    }

    @Test
    fun `libcForDistribution maps the supported families and leaves unknowns null`() {
        assertEquals(QuickLibc.GLIBC, LauncherCompatibility.libcForDistribution("ubuntu"))
        assertEquals(QuickLibc.GLIBC, LauncherCompatibility.libcForDistribution("debian"))
        assertEquals(QuickLibc.GLIBC, LauncherCompatibility.libcForDistribution("fedora"))
        assertEquals(QuickLibc.GLIBC, LauncherCompatibility.libcForDistribution("arch"))
        assertEquals(QuickLibc.MUSL, LauncherCompatibility.libcForDistribution("alpine"))
        assertEquals(QuickLibc.MUSL, LauncherCompatibility.libcForDistribution("  ALPINE "))
        assertNull(LauncherCompatibility.libcForDistribution("common"))
        assertNull(LauncherCompatibility.libcForDistribution("gentoo"))
        assertNull(LauncherCompatibility.libcForDistribution(null))
    }

    @Test
    fun `every catalog requirement maps to the shared capability vocabulary`() {
        assertEquals(
            WorkspaceCapabilities.Capability.NETWORK,
            LauncherCompatibility.capabilityFor(QuickAppRequirement.NETWORK)
        )
        assertEquals(
            WorkspaceCapabilities.Capability.ACCOUNT,
            LauncherCompatibility.capabilityFor(QuickAppRequirement.ACCOUNT)
        )
        assertEquals(
            WorkspaceCapabilities.Capability.DESKTOP,
            LauncherCompatibility.capabilityFor(QuickAppRequirement.DESKTOP)
        )
        assertEquals(
            WorkspaceCapabilities.Capability.GPU,
            LauncherCompatibility.capabilityFor(QuickAppRequirement.GPU)
        )
        assertEquals(
            WorkspaceCapabilities.Capability.STORAGE,
            LauncherCompatibility.capabilityFor(QuickAppRequirement.STORAGE)
        )
    }

    @Test
    fun `desktop requirement warns only when desktop is known unavailable`() {
        val app = meta(requires = listOf(QuickAppRequirement.DESKTOP))
        val missing = LauncherCompatibility.evaluate(
            app,
            AppEnvironment(desktopAvailable = false)
        ).issues.single()
        assertTrue(missing is AppCompatibilityIssue.UnavailableCapability)
        assertEquals(
            WorkspaceCapabilities.Capability.DESKTOP,
            (missing as AppCompatibilityIssue.UnavailableCapability).capability
        )

        assertTrue(
            LauncherCompatibility.evaluate(
                app,
                AppEnvironment(desktopAvailable = true)
            ).issues.isEmpty()
        )
        assertTrue(
            LauncherCompatibility.evaluate(
                app,
                AppEnvironment(desktopAvailable = null)
            ).issues.isEmpty()
        )
    }

    @Test
    fun `gpu and shared storage warn only on an explicit off`() {
        val app = meta(
            requires = listOf(QuickAppRequirement.GPU, QuickAppRequirement.STORAGE)
        )
        val issues = LauncherCompatibility.evaluate(
            app,
            AppEnvironment(gpuEnabled = false, sharedStorageEnabled = false)
        ).issues
        assertEquals(2, issues.size)
        assertEquals(
            listOf(
                WorkspaceCapabilities.Capability.GPU,
                WorkspaceCapabilities.Capability.STORAGE
            ),
            issues.map { (it as AppCompatibilityIssue.UnavailableCapability).capability }
        )

        assertTrue(
            LauncherCompatibility.evaluate(
                app,
                AppEnvironment(gpuEnabled = true, sharedStorageEnabled = true)
            ).issues.isEmpty()
        )
        assertTrue(
            LauncherCompatibility.evaluate(
                app,
                AppEnvironment(gpuEnabled = null, sharedStorageEnabled = null)
            ).issues.isEmpty()
        )
    }

    @Test
    fun `network and account requirements never invent availability`() {
        val app = meta(
            requires = listOf(QuickAppRequirement.NETWORK, QuickAppRequirement.ACCOUNT)
        )
        assertTrue(
            LauncherCompatibility.evaluate(
                app,
                AppEnvironment(
                    desktopAvailable = false,
                    gpuEnabled = false,
                    sharedStorageEnabled = false
                )
            ).issues.isEmpty()
        )
    }

    @Test
    fun `capability warnings are soft while arch and libc are blocking`() {
        val capability = LauncherCompatibility.evaluate(
            meta(requires = listOf(QuickAppRequirement.GPU)),
            AppEnvironment(gpuEnabled = false)
        )
        assertFalse(capability.hasBlockingIssue)

        val arch = LauncherCompatibility.evaluate(
            meta(arch = listOf("x86_64")),
            AppEnvironment()
        )
        assertTrue(arch.hasBlockingIssue)
    }

    @Test
    fun `environmentFor derives libc and flags from persisted facts`() {
        val alpine = LauncherCompatibility.environmentFor(
            distroKey = "alpine",
            featureToggles = mapOf("gpu" to true, "storage" to false),
            desktopAvailable = true
        )
        assertEquals(QuickLibc.MUSL, alpine.libc)
        assertTrue(alpine.gpuEnabled == true)
        assertTrue(alpine.sharedStorageEnabled == false)
        assertTrue(alpine.desktopAvailable == true)

        val unknown = LauncherCompatibility.environmentFor(distroKey = null)
        assertNull(unknown.libc)
        assertNull(unknown.gpuEnabled)
        assertNull(unknown.sharedStorageEnabled)
        assertNull(unknown.desktopAvailable)
    }

    @Test
    fun `environmentFor carries clipboard and notification toggles and keeps absent keys unknown`() {
        val measured = LauncherCompatibility.environmentFor(
            distroKey = "debian",
            featureToggles = mapOf(
                "storage" to true,
                "clipboard" to false,
                "notifications" to true
            )
        )
        assertTrue(measured.sharedStorageEnabled == true)
        assertEquals(false, measured.clipboardEnabled)
        assertEquals(true, measured.notificationsEnabled)

        val unknown = LauncherCompatibility.environmentFor("debian")
        assertNull(unknown.clipboardEnabled)
        assertNull(unknown.notificationsEnabled)
    }

    @Test
    fun `duplicate requirements produce one warning`() {
        val issues = LauncherCompatibility.evaluate(
            meta(requires = listOf(QuickAppRequirement.GPU, QuickAppRequirement.GPU)),
            AppEnvironment(gpuEnabled = false)
        ).issues
        assertEquals(1, issues.size)
    }
}
