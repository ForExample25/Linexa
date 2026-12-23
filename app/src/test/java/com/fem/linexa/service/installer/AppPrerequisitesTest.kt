package com.fem.linexa.service.installer

import com.fem.linexa.domain.packagemanager.PackageManagerDetector
import com.fem.linexa.domain.packagemanager.PackageShell
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * the pure prerequisite vocabulary: parsing, the reviewed per-family
 * package tables, version recovery/comparison, and the present/absent/low
 * verdicts the install gate is built on.
 */
class AppPrerequisitesTest {

    // ── parsing ─────────────────────────────────────────────────────────────

    @Test
    fun `a bare logical name needs presence only`() {
        val parsed = AppPrerequisites.parse("npm")
        assertNotNull(parsed)
        assertEquals("npm", parsed!!.name)
        assertNull(parsed.minimumVersion)
        assertEquals("npm", parsed.label)
    }

    @Test
    fun `a minimum version is parsed with its original text`() {
        val major = AppPrerequisites.parse("nodejs>=18")!!
        assertEquals("nodejs", major.name)
        assertEquals(AppPrerequisites.Version(18), major.minimumVersion)
        assertEquals("18", major.minimumText)
        assertEquals("Node.js 18+", major.label)

        val patch = AppPrerequisites.parse("nodejs>=18.19.1")!!
        assertEquals(AppPrerequisites.Version(18, 19, 1), patch.minimumVersion)
        assertEquals("18.19.1", patch.minimumText)
    }

    @Test
    fun `logical names are normalized to lower case`() {
        val parsed = AppPrerequisites.parse("NodeJS>=18")!!
        assertEquals("nodejs", parsed.name)
        assertEquals("npm", AppPrerequisites.parse("NPM")!!.name)
    }

    @Test
    fun `shell text and malformed bounds are rejected`() {
        val rejected = listOf(
            "",
            " nodejs>=18",
            "nodejs>=18 ",
            "nodejs >=18",
            "nodejs>= 18",
            "nodejs>=18.19.1.2",
            "nodejs>18",
            "nodejs; rm -rf /",
            "nodejs&&npm",
            "\$(id)",
            "nodejs>=18;reboot",
            "nodejs>=v18"
        )
        for (raw in rejected) {
            assertNull("'$raw' must be rejected", AppPrerequisites.parse(raw))
        }
        assertEquals("nodejs>=18.19.1.2", AppPrerequisites.firstInvalid(listOf("npm", "nodejs>=18.19.1.2")))
        assertNull(AppPrerequisites.firstInvalid(listOf("nodejs>=18", "npm")))
    }

    // ── package mapping ─────────────────────────────────────────────────────

    @Test
    fun `logical names map to each family's own package names`() {
        assertEquals("nodejs", AppPrerequisites.packageNameFor(PackageManagerDetector.KEY_APT, "nodejs"))
        assertEquals("npm", AppPrerequisites.packageNameFor(PackageManagerDetector.KEY_APT, "npm"))
        assertEquals("libgcc-s1", AppPrerequisites.packageNameFor(PackageManagerDetector.KEY_APT, "libgcc"))
        assertEquals("libstdc++6", AppPrerequisites.packageNameFor(PackageManagerDetector.KEY_APT, "libstdc++"))

        assertEquals("libgcc", AppPrerequisites.packageNameFor(PackageManagerDetector.KEY_APK, "libgcc"))
        assertEquals("libstdc++", AppPrerequisites.packageNameFor(PackageManagerDetector.KEY_APK, "libstdc++"))
        assertEquals("nodejs", AppPrerequisites.packageNameFor(PackageManagerDetector.KEY_APK, "nodejs"))

        assertEquals("libgcc", AppPrerequisites.packageNameFor(PackageManagerDetector.KEY_DNF, "libgcc"))
        assertEquals("libstdc++", AppPrerequisites.packageNameFor(PackageManagerDetector.KEY_DNF, "libstdc++"))

        assertEquals("gcc-libs", AppPrerequisites.packageNameFor(PackageManagerDetector.KEY_PACMAN, "libgcc"))
        assertEquals("gcc-libs", AppPrerequisites.packageNameFor(PackageManagerDetector.KEY_PACMAN, "libstdc++"))
        assertEquals("ripgrep", AppPrerequisites.packageNameFor(PackageManagerDetector.KEY_PACMAN, "ripgrep"))
    }

    @Test
    fun `unsupported managers and names are not guessed`() {
        assertNull(AppPrerequisites.packageNameFor(PackageManagerDetector.KEY_ZYPPER, "nodejs"))
        assertNull(AppPrerequisites.packageNameFor("unknown", "nodejs"))
        assertNull(AppPrerequisites.packageNameFor(PackageManagerDetector.KEY_APT, "docker"))
        assertNull(AppPrerequisites.packageNameFor(PackageManagerDetector.KEY_APT, ""))
    }

    @Test
    fun `every mapped package name is shell safe`() {
        val names = listOf("nodejs", "npm", "ripgrep", "bash", "curl", "libgcc", "libstdc++")
        for (provider in listOf(
            PackageManagerDetector.KEY_APT,
            PackageManagerDetector.KEY_APK,
            PackageManagerDetector.KEY_DNF,
            PackageManagerDetector.KEY_PACMAN
        )) {
            for (name in names) {
                val packageName = AppPrerequisites.packageNameFor(provider, name)
                assertNotNull("$provider/$name must be mapped", packageName)
                assertTrue(
                    "$provider/$name -> $packageName must pass the package-name guard",
                    PackageShell.isSafePackageName(packageName!!)
                )
            }
        }
    }

    // ── version measurement ─────────────────────────────────────────────────

    @Test
    fun `real version banners yield the dotted version`() {
        assertEquals(
            AppPrerequisites.Version(20, 11, 1),
            AppPrerequisites.parseVersionOutput("v20.11.1")
        )
        assertEquals(
            AppPrerequisites.Version(10, 2, 4),
            AppPrerequisites.parseVersionOutput("10.2.4\n")
        )
        assertEquals(
            AppPrerequisites.Version(5, 2, 15),
            AppPrerequisites.parseVersionOutput("GNU bash, version 5.2.15(1)-release (aarch64-unknown-linux-gnu)")
        )
        assertEquals(
            AppPrerequisites.Version(14, 1, 0),
            AppPrerequisites.parseVersionOutput("ripgrep 14.1.0 (rev af6b6be5d)\n")
        )
    }

    @Test
    fun `output without a version is not measured`() {
        assertNull(AppPrerequisites.parseVersionOutput("command not found"))
        assertNull(AppPrerequisites.parseVersionOutput(""))
        assertNull(AppPrerequisites.parseVersionOutput("node v18"))
    }

    @Test
    fun `missing components compare as zero`() {
        assertEquals(AppPrerequisites.Version(18), AppPrerequisites.Version(18, 0, 0))
        assertTrue(AppPrerequisites.Version(18, 19, 0) > AppPrerequisites.Version(18))
        assertTrue(AppPrerequisites.Version(20) > AppPrerequisites.Version(18, 19, 9))
        assertTrue(AppPrerequisites.Version(18, 19, 0) >= AppPrerequisites.Version(18, 19))
    }

    @Test
    fun `the probe is built from the logical name's executable`() {
        assertEquals("node --version 2>&1", AppPrerequisites.versionProbeCommand("nodejs"))
        assertEquals("npm --version 2>&1", AppPrerequisites.versionProbeCommand("npm"))
        assertEquals("rg --version 2>&1", AppPrerequisites.versionProbeCommand("ripgrep"))
        assertNull("libgcc has no version probe", AppPrerequisites.versionProbeCommand("libgcc"))
        assertNull(AppPrerequisites.versionProbeCommand("libstdc++"))
    }

    // ── verdicts: present / absent / low ────────────────────────────────────

    @Test
    fun `present prerequisite at a satisfying version is ready`() {
        val evaluation = AppPrerequisites.evaluate(
            requirement = AppPrerequisites.parse("nodejs>=18")!!,
            providerKey = PackageManagerDetector.KEY_APT,
            installedNames = setOf("nodejs", "npm"),
            versionOutput = "v20.11.1"
        )
        assertEquals(AppPrerequisites.Status.READY, evaluation.status)
        assertEquals("nodejs", evaluation.packageName)
        assertEquals(AppPrerequisites.Version(20, 11, 1), evaluation.measuredVersion)
    }

    @Test
    fun `missing prerequisite needs installation`() {
        val evaluation = AppPrerequisites.evaluate(
            requirement = AppPrerequisites.parse("nodejs>=18")!!,
            providerKey = PackageManagerDetector.KEY_APT,
            installedNames = setOf("bash"),
            versionOutput = null
        )
        assertEquals(AppPrerequisites.Status.NEEDS_INSTALL, evaluation.status)
        assertEquals("nodejs", evaluation.packageName)
        assertNull(evaluation.measuredVersion)
    }

    @Test
    fun `present prerequisite below the minimum reports the measured version`() {
        val evaluation = AppPrerequisites.evaluate(
            requirement = AppPrerequisites.parse("nodejs>=18")!!,
            providerKey = PackageManagerDetector.KEY_APT,
            installedNames = setOf("nodejs"),
            versionOutput = "v12.22.9"
        )
        assertEquals(AppPrerequisites.Status.VERSION_TOO_LOW, evaluation.status)
        assertEquals(AppPrerequisites.Version(12, 22, 9), evaluation.measuredVersion)
    }

    @Test
    fun `presence-only prerequisite is ready without a version probe`() {
        val evaluation = AppPrerequisites.evaluate(
            requirement = AppPrerequisites.parse("npm")!!,
            providerKey = PackageManagerDetector.KEY_APT,
            installedNames = setOf("npm"),
            versionOutput = null
        )
        assertEquals(AppPrerequisites.Status.READY, evaluation.status)
    }

    @Test
    fun `an unmeasured version is not a pass`() {
        val evaluation = AppPrerequisites.evaluate(
            requirement = AppPrerequisites.parse("nodejs>=18")!!,
            providerKey = PackageManagerDetector.KEY_APT,
            installedNames = setOf("nodejs"),
            versionOutput = null
        )
        assertEquals(AppPrerequisites.Status.VERSION_UNMEASURED, evaluation.status)
    }

    @Test
    fun `an unmapped prerequisite is unsupported, not installed under another name`() {
        val evaluation = AppPrerequisites.evaluate(
            requirement = AppPrerequisites.parse("docker")!!,
            providerKey = PackageManagerDetector.KEY_APT,
            installedNames = setOf("docker"),
            versionOutput = null
        )
        assertEquals(AppPrerequisites.Status.UNSUPPORTED, evaluation.status)
        assertNull(evaluation.packageName)
    }

    @Test
    fun `the display label never invents a publisher or product name`() {
        assertEquals("Node.js", AppPrerequisites.displayNameOf("nodejs"))
        assertEquals("npm", AppPrerequisites.displayNameOf("npm"))
        assertEquals("some-tool", AppPrerequisites.displayNameOf("some-tool"))
        assertFalse(AppPrerequisites.displayNameOf("docker").contains("Docker"))
    }
}
