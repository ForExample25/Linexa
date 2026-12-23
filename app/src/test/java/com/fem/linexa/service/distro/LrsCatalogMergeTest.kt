package com.fem.linexa.service.distro

import com.fem.linexa.domain.distro.DistroCatalog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins how a verified catalog document combines with the bundled catalog:
 * the catalog owns the families it publishes, and the bundled entries stay
 * for every family the catalog is silent about.
 */
class LrsCatalogMergeTest {

    private fun catalogDebian(release: String) = DistroCatalog.installable
        .single { it.id == "debian" }
        .copy(
            catalogId = "debian-$release-trixie",
            releaseVersion = release,
            version = "$release (Trixie)"
        )

    @Test
    fun catalogFamiliesReplaceTheBundledEntryAndEveryOtherFamilyStays() {
        val merged = mergeWithBundled(listOf(catalogDebian("13"), catalogDebian("12")))

        assertEquals(
            listOf("debian-13-trixie", "debian-12-trixie", "alpine", "ubuntu", "archlinux", "fedora"),
            merged.map { it.selectionId }
        )
    }

    @Test
    fun aCatalogFamilyIsNeverAlsoOfferedAsItsBundledEntry() {
        val merged = mergeWithBundled(listOf(catalogDebian("13")))

        assertEquals(1, merged.count { it.id == "debian" })
        assertTrue(merged.none { it.selectionId == "debian" })
    }

    @Test
    fun noCatalogKeepsTheBundledCatalogIntact() {
        assertEquals(DistroCatalog.installable, mergeWithBundled(emptyList()))
    }
}
