package com.fem.linexa.domain.distro

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Provenance recorded on a workspace must describe what was actually installed,
 * without changing how anything is looked up.
 *
 * The workspace's `distroId` attribute stays the canonical family so existing
 * icon mapping, retry, and declaration resolution keep working; the catalog
 * entry id is recorded alongside it.
 */
class LrsProvenanceTest {

    private val sha = "8bdd9fb0937e7b0dc8f79b4a83e035119c14d802ad22ae2843036a41e17e6dd5"

    private val debian13 = DistroManifest(
        id = "debian",
        catalogId = "debian-13-trixie",
        displayName = "Debian GNU/Linux",
        version = "13 (Trixie)",
        avatarLetter = "D",
        avatarColorHex = "#A80030",
        source = DistroSource.LrsArtifact(
            downloadUrl = "https://github.com/ForExample25/linexa-rootfs/releases/download/" +
                "lrs-2026.12.15/debian-13-trixie-arm64.tar.xz",
            sha256 = sha,
            sizeBytes = 36_655_644L,
            artifactId = "debian-13-trixie-arm64-20261211-debian13-repro-10"
        ),
        approxDownloadSizeLabel = "~37 MB",
        description = "Debian 13 ARM64 base system.",
        releaseVersion = "13",
        codename = "trixie",
        downloadSizeBytes = 36_655_644L,
        buildId = "20261211-debian13-repro-10",
        publisher = "Linexa",
        product = "Linexa Linux Workspace",
        rootfsStandard = "LRS 1.0",
        compatibility = "linexa-compatible",
        compatibilityNotes = "Build- and PRoot-validated. Not device-verified."
    )

    @Test
    fun aCatalogInstallRecordsWhatWasInstalled() {
        val attributes = LrsProvenance.attributesFor(debian13, sha256 = sha.uppercase())

        assertEquals("debian-13-trixie", attributes[LrsProvenance.ATTR_ENTRY_ID])
        assertEquals("debian", attributes[LrsProvenance.ATTR_FAMILY_ID])
        assertEquals(
            "debian-13-trixie-arm64-20261211-debian13-repro-10",
            attributes[LrsProvenance.ATTR_ARTIFACT_ID]
        )
        assertEquals("20261211-debian13-repro-10", attributes[LrsProvenance.ATTR_BUILD_ID])
        assertEquals("13", attributes[LrsProvenance.ATTR_RELEASE])
        assertEquals("trixie", attributes[LrsProvenance.ATTR_CODENAME])
        assertEquals("LRS 1.0", attributes[LrsProvenance.ATTR_ROOTFS_STANDARD])
        assertEquals("linexa-compatible", attributes[LrsProvenance.ATTR_COMPATIBILITY])
        assertEquals("Linexa", attributes[LrsProvenance.ATTR_PUBLISHER])
        assertEquals("Linexa Linux Workspace", attributes[LrsProvenance.ATTR_PRODUCT])
        assertEquals("github.com/ForExample25/linexa-rootfs", attributes[LrsProvenance.ATTR_SOURCE_REPO])
        assertEquals(sha, attributes[LrsProvenance.ATTR_CATALOG_SHA256])
        assertEquals("the verified digest is recorded lowercase", sha, attributes["sha256"])
    }

    @Test
    fun aBundledInstallInventsNoCatalogProvenance() {
        val bundled = DistroCatalog.findById("ubuntu")!!
        assertTrue(LrsProvenance.attributesFor(bundled, sha256 = sha).isEmpty())
    }

    @Test
    fun aWorkspaceLookupKeyStaysTheCanonicalFamily() {
        // 2026-12-15: the workspace attribute every existing consumer reads is
        // the family id; the entry id rides along separately.
        val family = debian13.id
        assertEquals("debian", family)
        assertEquals("debian-13-trixie", debian13.selectionId)
    }

    @Test
    fun aReleaseAssetUrlYieldsItsRepository() {
        assertEquals(
            "github.com/ForExample25/linexa-rootfs",
            LrsProvenance.sourceRepoFor(
                "https://github.com/ForExample25/linexa-rootfs/releases/download/t/a.tar.xz"
            )
        )
        assertNull(LrsProvenance.sourceRepoFor("https://example.invalid/a.tar.xz"))
        assertNull(LrsProvenance.sourceRepoFor("not a url"))
    }

    @Test
    fun theInlineCatalogDownloadCarriesThePublishedSize() {
        val download = debian13.source.staticDownload()!!
        assertEquals(36_655_644L, download.sizeBytes)
        assertEquals(sha, download.sha256)
    }
}
