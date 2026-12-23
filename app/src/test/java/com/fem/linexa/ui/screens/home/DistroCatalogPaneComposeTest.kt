package com.fem.linexa.ui.screens.home

import android.app.Application
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.fem.linexa.domain.distro.DistroManifest
import com.fem.linexa.domain.distro.DistroSource
import com.fem.linexa.ui.theme.LinexaTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * The redesigned distribution catalog.
 *
 * The catalog is the only place a user can start an install, so the property
 * that matters most is completeness: every published entry must render, keep
 * its published metadata, and expose exactly one explicit Install action. A
 * locked entry stays in place, dimmed and disabled, rather than disappearing.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], application = Application::class)
class DistroCatalogPaneComposeTest {

    @get:Rule
    val composeRule = createComposeRule()

    private fun bundled(
        id: String,
        name: String,
        version: String,
        size: String
    ) = DistroManifest(
        id = id,
        displayName = name,
        version = version,
        avatarLetter = name.take(1).uppercase(),
        avatarColorHex = "#123456",
        source = DistroSource.Direct(downloadUrl = "https://example.invalid/$id.tar.gz"),
        approxDownloadSizeLabel = size
    )

    private fun catalogEntry(
        id: String,
        name: String,
        version: String,
        catalogId: String,
        size: String,
        description: String,
        architecture: String = "arm64",
        enabled: Boolean = true
    ) = DistroManifest(
        id = id,
        displayName = name,
        version = version,
        avatarLetter = name.take(1).uppercase(),
        avatarColorHex = "#A80030",
        source = DistroSource.LrsArtifact(
            downloadUrl = "https://example.invalid/$catalogId.tar.gz",
            sha256 = "0".repeat(64),
            sizeBytes = 120L * 1024 * 1024,
            artifactId = catalogId
        ),
        approxDownloadSizeLabel = size,
        catalogId = catalogId,
        description = description,
        architecture = architecture,
        downloadSizeBytes = 120L * 1024 * 1024,
        enabled = enabled
    )

    /** Mirrors the seven selectable entries the picker can receive today. */
    private fun catalog() = listOf(
        bundled("alpine", "Alpine Linux", "3.24.1", "~4 MB"),
        bundled("ubuntu", "Ubuntu", "22.04.5 LTS (Jammy)", "~26 MB"),
        bundled("archlinux", "Arch Linux ARM", "latest (rolling)", "~500 MB"),
        bundled("debian", "Debian", "12 (Bookworm)", "~95 MB"),
        bundled("fedora", "Fedora", "42", "~180 MB"),
        catalogEntry(
            id = "debian",
            name = "Debian 13",
            version = "13 (Trixie)",
            catalogId = "lrs-debian-13",
            size = "~118 MB",
            description = "A minimal Debian 13 root filesystem for arm64."
        ),
        catalogEntry(
            id = "ubuntu",
            name = "Ubuntu 24.04 LTS",
            version = "24.04 LTS (Noble)",
            catalogId = "lrs-ubuntu-2404",
            size = "~30 MB",
            description = "Ubuntu Base 24.04 for arm64."
        )
    )

    private fun setPane(
        distros: List<DistroManifest>,
        onSelected: (DistroManifest) -> Unit = {},
        onBack: () -> Unit = {}
    ) {
        composeRule.setContent {
            LinexaTheme(darkTheme = false) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState())
                ) {
                    DistroCatalogPane(
                        distros = distros,
                        onDistroSelected = onSelected,
                        onBack = onBack
                    )
                }
            }
        }
    }

    @Test
    fun everyPublishedDistributionRendersWithExactlyOneInstallAction() {
        setPane(catalog())

        listOf(
            "Alpine Linux",
            "Ubuntu",
            "Arch Linux ARM",
            "Debian",
            "Fedora",
            "Debian 13",
            "Ubuntu 24.04 LTS"
        ).forEach { name ->
            // A family header and a bundled release can share a name
            // ("Ubuntu"), so presence is what matters here.
            assertTrue(
                "$name must remain in the catalog",
                composeRule.onAllNodesWithText(name).fetchSemanticsNodes().isNotEmpty()
            )
        }

        val installs = composeRule.onAllNodesWithText("Install").fetchSemanticsNodes()
        assertEquals("one Install action per selectable entry", 7, installs.size)
        composeRule.onNodeWithText("7 distributions").assertExists()
    }

    @Test
    fun multiReleaseFamiliesAreGroupedWithoutLosingTheirReleases() {
        setPane(catalog())

        // "Debian" is both the family header and the bundled release's own
        // name, so both nodes are expected.
        assertEquals(
            2,
            composeRule.onAllNodesWithText("Debian").fetchSemanticsNodes().size
        )
        composeRule.onNodeWithText("Debian 13").assertExists()
        composeRule.onNodeWithText("Ubuntu 24.04 LTS").assertExists()
        // Both Debian and Ubuntu now have two releases.
        assertEquals(
            2,
            composeRule.onAllNodesWithText("2 releases").fetchSemanticsNodes().size
        )
    }

    @Test
    fun bundledEntriesSaySoWhileCatalogEntriesCarryTheirPublishedDetails() {
        setPane(catalog())

        assertEquals(
            "the five bundled entries keep their Bundled badge",
            5,
            composeRule.onAllNodesWithText("Bundled").fetchSemanticsNodes().size
        )
        composeRule.onNodeWithText("A minimal Debian 13 root filesystem for arm64.")
            .assertExists()
        composeRule.onNodeWithText("13 (Trixie) · arm64 · ~118 MB").assertExists()
    }

    @Test
    fun anInstallActionReportsTheEntryItBelongsTo() {
        var selected: DistroManifest? = null
        setPane(catalog(), onSelected = { selected = it })

        // Multi-release families render first, in first-occurrence order, so
        // the first Install button belongs to the bundled Ubuntu release.
        composeRule.onAllNodesWithText("Install")[0].assertIsEnabled().performClick()

        assertEquals("Ubuntu", selected?.displayName)
        assertEquals("22.04.5 LTS (Jammy)", selected?.version)
    }

    @Test
    fun aLockedEntryStaysVisibleWithADisabledInstallAction() {
        val locked = catalogEntry(
            id = "fedora",
            name = "Fedora 43",
            version = "43",
            catalogId = "lrs-fedora-43",
            size = "~190 MB",
            description = "Not yet open for install.",
            enabled = false
        )
        setPane(listOf(locked))

        composeRule.onNodeWithText("Fedora 43").assertExists()
        composeRule.onNodeWithText("Locked").assertExists()
        composeRule.onAllNodesWithText("Install")[0].assertIsNotEnabled()
    }

    @Test
    fun theCatalogHeaderCountsEveryEntryAndOffersAWayBack() {
        var backs = 0
        setPane(distros = catalog(), onBack = { backs++ })

        composeRule.onNodeWithText("7 distributions").assertExists()
        composeRule.onNodeWithContentDescription("Back").performClick()
        assertEquals(1, backs)
    }
}
