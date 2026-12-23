package com.fem.linexa.domain.launcher

import com.fem.linexa.service.commands.QuickAppKind
import com.fem.linexa.service.commands.QuickAppRequirement
import com.fem.linexa.service.commands.QuickCommandMeta
import com.fem.linexa.service.commands.QuickLibc
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * the metadata panel must render declared facts and measured checks,
 * never invented ones.
 *
 * These tests pin the mapping only: absent fields stay absent, the size is the
 * catalog's number (positive and formatted once), compatibility reasons carry
 * the required and actual values, and a v1 entry makes no metadata claim.
 */
class AppMetadataTest {

    private fun app(
        meta: QuickCommandMeta? = null,
        prerequisites: List<String> = emptyList()
    ) = LauncherApp(
        id = "builtin:claude-code",
        name = "Claude Code",
        description = null,
        iconKey = null,
        category = null,
        launchCommand = "claude",
        installCommand = "npm install -g @anthropic-ai/claude-code",
        removeCommand = null,
        verificationPackages = emptyList(),
        verificationExecutables = listOf("claude"),
        launchAsRoot = false,
        meta = meta,
        prerequisites = prerequisites
    )

    @Test
    fun `a v1 entry has no declared facts and no compatibility claim`() {
        val facts = AppMetadataFacts.of(app())
        assertFalse(facts.hasDeclaredFacts)
        assertFalse(facts.hasCompatibilityDeclaration)
        assertNull(facts.kind)
        assertNull(facts.publisher)
        assertNull(facts.license)
        assertNull(facts.sizeLabel)
        assertTrue(facts.prerequisites.isEmpty())
        assertTrue(facts.requires.isEmpty())
        assertTrue(facts.architectures.isEmpty())
        assertTrue(facts.libcs.isEmpty())
        assertTrue(facts.compatibility.issues.isEmpty())
        assertFalse(facts.compatibility.hasBlockingIssue)
    }

    @Test
    fun `every declared field is carried unchanged`() {
        val facts = AppMetadataFacts.of(
            app(
                meta = QuickCommandMeta(
                    kind = QuickAppKind.CLI,
                    publisher = "Anthropic",
                    license = "Proprietary",
                    sizeEstimateMb = 12.5,
                    requires = listOf(
                        QuickAppRequirement.NETWORK,
                        QuickAppRequirement.ACCOUNT
                    ),
                    libc = listOf(QuickLibc.GLIBC),
                    arch = listOf("aarch64")
                ),
                prerequisites = listOf("nodejs>=18", "npm")
            )
        )
        assertEquals(QuickAppKind.CLI, facts.kind)
        assertEquals("Anthropic", facts.publisher)
        assertEquals("Proprietary", facts.license)
        assertEquals("12.5 MB", facts.sizeLabel)
        assertEquals(listOf("nodejs>=18", "npm"), facts.prerequisites)
        assertEquals(
            listOf(QuickAppRequirement.NETWORK, QuickAppRequirement.ACCOUNT),
            facts.requires
        )
        assertEquals(listOf("aarch64"), facts.architectures)
        assertEquals(listOf(QuickLibc.GLIBC), facts.libcs)
        assertTrue(facts.hasDeclaredFacts)
        assertTrue(facts.hasCompatibilityDeclaration)
    }

    @Test
    fun `absent optional fields stay absent rather than becoming placeholders`() {
        val facts = AppMetadataFacts.of(
            app(meta = QuickCommandMeta(publisher = "Example"))
        )
        assertEquals("Example", facts.publisher)
        assertNull(facts.kind)
        assertNull(facts.license)
        assertNull(facts.sizeLabel)
        assertTrue(facts.prerequisites.isEmpty())
        assertTrue(facts.requires.isEmpty())
        assertTrue(facts.architectures.isEmpty())
        assertTrue(facts.libcs.isEmpty())
        assertTrue(facts.hasDeclaredFacts)
    }

    @Test
    fun `a non-positive size is never rendered`() {
        assertNull(
            AppMetadataFacts.of(
                app(meta = QuickCommandMeta(sizeEstimateMb = 0.0))
            ).sizeLabel
        )
        assertNull(
            AppMetadataFacts.of(
                app(meta = QuickCommandMeta(sizeEstimateMb = -1.0))
            ).sizeLabel
        )
    }

    @Test
    fun `size labels keep one decimal and drop a trailing zero`() {
        assertEquals("12 MB", formatMegabytes(12.0))
        assertEquals("12.3 MB", formatMegabytes(12.34))
        assertEquals("0.5 MB", formatMegabytes(0.5))
        assertEquals("40 MB", formatMegabytes(39.98))
    }

    @Test
    fun `an arch mismatch carries the required and measured values`() {
        val facts = AppMetadataFacts.of(
            app(meta = QuickCommandMeta(arch = listOf("x86_64"))),
            AppEnvironment(arch = "aarch64")
        )
        val issue = facts.compatibility.issues.single()
        assertTrue(issue is AppCompatibilityIssue.UnsupportedArch)
        issue as AppCompatibilityIssue.UnsupportedArch
        assertEquals(listOf("x86_64"), issue.required)
        assertEquals("aarch64", issue.actual)
        assertTrue(facts.compatibility.hasBlockingIssue)
    }

    @Test
    fun `a libc mismatch carries the required and actual families`() {
        val facts = AppMetadataFacts.of(
            app(meta = QuickCommandMeta(libc = listOf(QuickLibc.GLIBC))),
            AppEnvironment(libc = QuickLibc.MUSL)
        )
        val issue = facts.compatibility.issues.single()
        assertTrue(issue is AppCompatibilityIssue.UnsupportedLibc)
        issue as AppCompatibilityIssue.UnsupportedLibc
        assertEquals(listOf(QuickLibc.GLIBC), issue.required)
        assertEquals(QuickLibc.MUSL, issue.actual)
        assertTrue(facts.compatibility.hasBlockingIssue)
    }

    @Test
    fun `an unavailable desktop requirement is a soft reason, not a block`() {
        val facts = AppMetadataFacts.of(
            app(meta = QuickCommandMeta(requires = listOf(QuickAppRequirement.DESKTOP))),
            AppEnvironment(desktopAvailable = false)
        )
        val issue = facts.compatibility.issues.single()
        assertTrue(issue is AppCompatibilityIssue.UnavailableCapability)
        assertEquals(
            "desktop",
            (issue as AppCompatibilityIssue.UnavailableCapability).capability.key
        )
        assertFalse(facts.compatibility.hasBlockingIssue)
    }

    @Test
    fun `an unmeasured capability stays silent`() {
        val facts = AppMetadataFacts.of(
            app(
                meta = QuickCommandMeta(
                    requires = listOf(
                        QuickAppRequirement.DESKTOP,
                        QuickAppRequirement.GPU,
                        QuickAppRequirement.STORAGE
                    )
                )
            ),
            AppEnvironment(
                desktopAvailable = null,
                gpuEnabled = null,
                sharedStorageEnabled = null
            )
        )
        assertTrue(facts.compatibility.issues.isEmpty())
        assertFalse(facts.hasCompatibilityDeclaration)
    }

    @Test
    fun `a matching declaration is not turned into a fabricated positive badge`() {
        val facts = AppMetadataFacts.of(
            app(
                meta = QuickCommandMeta(
                    arch = listOf("aarch64"),
                    libc = listOf(QuickLibc.GLIBC)
                )
            ),
            AppEnvironment(arch = "aarch64", libc = QuickLibc.GLIBC)
        )
        // The declaration is displayable; "nothing disproved" is not a claim
        // that the app was proven compatible.
        assertTrue(facts.hasCompatibilityDeclaration)
        assertTrue(facts.compatibility.issues.isEmpty())
    }
}
