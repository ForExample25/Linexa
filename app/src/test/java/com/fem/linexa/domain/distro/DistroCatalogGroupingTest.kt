package com.fem.linexa.domain.distro

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Family grouping is presentation-only, so the one property worth pinning is
 * that it cannot hide a release: every catalog entry must survive, in the
 * order the repository supplied it. The second property is the label: two
 * Debian releases read as one "Debian" family, while a single entry keeps its
 * full published name.
 */
class DistroCatalogGroupingTest {

    private fun manifest(
        id: String,
        displayName: String,
        version: String = "1",
        catalogId: String? = null,
        enabled: Boolean = true
    ) = DistroManifest(
        id = id,
        displayName = displayName,
        version = version,
        avatarLetter = displayName.take(1).uppercase(),
        avatarColorHex = "#123456",
        source = DistroSource.Direct(downloadUrl = "https://example.invalid/$id.tar.gz"),
        approxDownloadSizeLabel = "~1 MB",
        catalogId = catalogId,
        enabled = enabled
    )

    private fun catalog() = listOf(
        manifest("alpine", "Alpine Linux"),
        manifest("ubuntu", "Ubuntu"),
        manifest("debian", "Debian 12", version = "12", catalogId = "debian-12"),
        manifest("fedora", "Fedora"),
        manifest("debian", "Debian 13", version = "13", catalogId = "debian-13"),
        manifest("archlinux", "Arch Linux ARM"),
        manifest("debian", "Debian 14", version = "14", catalogId = "debian-14", enabled = false)
    )

    @Test
    fun releasesOfOneFamilyShareAGroup() {
        val groups = groupDistrosByFamily(catalog())
        val debian = groups.single { it.familyId == "debian" }

        assertEquals("Debian", debian.displayName)
        assertTrue(debian.isMultiRelease)
        assertEquals(
            listOf("Debian 12", "Debian 13", "Debian 14"),
            debian.entries.map { it.displayName }
        )
    }

    @Test
    fun everyEntrySurvivesGroupingExactlyOnce() {
        val source = catalog()
        val flattened = groupDistrosByFamily(source)
            .flatMap { group -> group.entries.map { it.selectionId } }

        // Grouping pulls non-adjacent releases of one family together, so the
        // global order can change; what must not change is the set of
        // selectable entries. Sort both sides to compare membership only.
        assertEquals(
            "grouping must not drop or duplicate a selectable entry",
            source.map { it.selectionId }.sorted(),
            flattened.sorted()
        )
    }

    @Test
    fun aSingleEntryFamilyKeepsItsFullPublishedName() {
        val groups = groupDistrosByFamily(listOf(manifest("ubuntu", "Ubuntu 24.04 LTS")))
        val group = groups.single()

        assertEquals("Ubuntu 24.04 LTS", group.displayName)
        assertFalse(group.isMultiRelease)
    }

    @Test
    fun familyOrderFollowsFirstOccurrence() {
        val groups = groupDistrosByFamily(catalog())
        assertEquals(
            listOf("alpine", "ubuntu", "debian", "fedora", "archlinux"),
            groups.map { it.familyId }
        )
    }

    @Test
    fun lockedEntriesStayInTheirFamily() {
        val debian = groupDistrosByFamily(catalog()).single { it.familyId == "debian" }
        assertTrue(debian.entries.any { !it.enabled })

        // And the full installable list still renders all of its entries.
        val installable = DistroCatalog.installable
        val flattened = groupDistrosByFamily(installable).flatMap { it.entries }
        assertEquals(installable.size, flattened.size)
    }

    @Test
    fun releasesWithNoSharedWordFallBackToTheFirstReleaseName() {
        val groups = groupDistrosByFamily(
            listOf(
                manifest("debian", "Debian GNU/Linux", "12"),
                manifest("debian", "Bookworm", "13")
            )
        )

        assertEquals("Debian GNU/Linux", groups.single().displayName)
    }

    @Test
    fun theSharedPrefixStopsAtTheFirstDifferingWord() {
        val groups = groupDistrosByFamily(
            listOf(
                manifest("ubuntu", "Ubuntu 22.04 LTS", "22.04"),
                manifest("ubuntu", "Ubuntu 24.04 LTS", "24.04")
            )
        )

        assertEquals("Ubuntu", groups.single().displayName)
    }

    @Test
    fun anEmptyCatalogGroupsToNothing() {
        assertTrue(groupDistrosByFamily(emptyList()).isEmpty())
    }
}
