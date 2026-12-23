package com.fem.linexa.domain.distro

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the catalog contract the app relies on: only artifacts that are
 * installable, arm64, checksum-verified, and extractable by the existing
 * pipeline may become [DistroManifest] entries. Everything else is absent —
 * never silently substituted with a bundled URL.
 */
class LrsCatalogParserTest {

    private val sha = "889f53f0056e18c081bebc0c8a084de9c9153bd748ff408d4292e54ab4110a5b"

    @Test
    fun aCompleteLinexaCompatibleArtifactMapsToAManifest() {
        val result = parse(catalog(artifactJson()))
        assertTrue(result.problems.toString(), result.problems.isEmpty())

        val manifest = result.entries.single()
        assertEquals("debian", manifest.id)
        assertEquals("Debian GNU/Linux", manifest.displayName)
        assertEquals("12 (Bookworm)", manifest.version)
        assertEquals("~37 MB", manifest.approxDownloadSizeLabel)
        assertEquals("D", manifest.avatarLetter)
        assertTrue(manifest.enabled)

        val source = manifest.source as DistroSource.LrsArtifact
        assertEquals("https://example.invalid/debian-12-bookworm-arm64.tar.xz", source.downloadUrl)
        assertEquals(sha, source.sha256)
        assertEquals(36_906_212L, source.sizeBytes)
        assertEquals("debian-12-bookworm-arm64-20261210-debian12-poc-1", source.artifactId)
    }

    @Test
    fun draftsAreDeclaredButNeverInstallable() {
        val result = parse(catalog(artifactJson(draft = true)))
        assertTrue(result.entries.isEmpty())
        assertEquals(setOf("debian"), result.declaredIds)
    }

    @Test
    fun deprecatedArtifactsAreNotInstallable() {
        val result = parse(catalog(artifactJson(deprecated = true)))
        assertTrue(result.entries.isEmpty())
        assertEquals(setOf("debian"), result.declaredIds)
        assertTrue(result.problems.single().contains("deprecated"))
    }

    @Test
    fun underValidatedCompatibilityIsNotInstallable() {
        val result = parse(catalog(artifactJson(compatibility = "build-validated")))
        assertTrue(result.entries.isEmpty())
        assertTrue(result.problems.single().contains("below linexa-compatible"))
        assertEquals(setOf("debian"), result.declaredIds)
    }

    @Test
    fun deviceVerifiedIsInstallable() {
        val result = parse(catalog(artifactJson(compatibility = "device-verified")))
        assertEquals(1, result.entries.size)
    }

    @Test
    fun anotherArchitectureIsNotInstallable() {
        val result = parse(catalog(artifactJson(architecture = "x86_64")))
        assertTrue(result.entries.isEmpty())
        assertTrue(result.problems.single().contains("not arm64"))
    }

    @Test
    fun malformedShaAndNonHttpsUrlsAreRejected() {
        val badSha = parse(catalog(artifactJson(sha256 = "not-a-digest")))
        assertTrue(badSha.entries.isEmpty())
        val http = parse(catalog(artifactJson(url = "http://example.invalid/debian.tar.xz")))
        assertTrue(http.entries.isEmpty())
    }

    @Test
    fun archivesNeedingUndeclaredExtractionSemanticsAreRejected() {
        val stripped = parse(catalog(artifactJson(stripComponents = 1)))
        assertTrue(stripped.entries.isEmpty())
        assertTrue(stripped.problems.single().contains("strip_components"))

        val nested = parse(catalog(artifactJson(archiveRoot = "rootfs/")))
        assertTrue(nested.entries.isEmpty())
        assertTrue(nested.problems.single().contains("archive_root"))
    }

    @Test
    fun aNewerMinimumAppVersionIsSkippedInsteadOfGuessed() {
        val newer = parse(catalog(artifactJson(minAppVersion = "9.0.0")))
        assertTrue(newer.entries.isEmpty())
        assertTrue(newer.problems.single().contains("requires app 9.0.0"))

        val equal = parse(catalog(artifactJson(minAppVersion = "0.2.0")))
        assertEquals(1, equal.entries.size)
    }

    @Test
    fun multipleVersionsOfOneDistroOfferTheHighestVersion() {
        val result = parse(
            catalog(
                artifactJson(artifactId = "debian-12-a", releaseVersion = "12", codename = "bookworm"),
                artifactJson(artifactId = "debian-13-b", releaseVersion = "13", codename = "trixie")
            )
        )
        assertEquals(listOf("debian"), result.entries.map { it.id })
        assertEquals("13 (Trixie)", result.entries.single().version)
        assertEquals(setOf("debian"), result.declaredIds)
    }

    @Test
    fun stableChannelWinsOverANewerExperimentalVersion() {
        val result = parse(
            catalog(
                artifactJson(artifactId = "debian-12-stable", releaseVersion = "12", channel = "stable"),
                artifactJson(artifactId = "debian-13-experimental", releaseVersion = "13")
            )
        )
        assertEquals("12 (Bookworm)", result.entries.single().version)
    }

    @Test
    fun versionComparisonComparesNumericSegmentsNumerically() {
        val result = parse(
            catalog(
                artifactJson(artifactId = "debian-3-9", releaseVersion = "3.9", codename = ""),
                artifactJson(artifactId = "debian-3-20", releaseVersion = "3.20", codename = "")
            )
        )
        assertEquals("3.20", result.entries.single().version)
    }

    @Test
    fun aDraftVersionDoesNotBlockAPublishedVersionOfTheSameDistro() {
        val result = parse(
            catalog(
                artifactJson(artifactId = "debian-13-draft", releaseVersion = "13", draft = true),
                artifactJson(artifactId = "debian-12-published", releaseVersion = "12")
            )
        )
        assertEquals("12 (Bookworm)", result.entries.single().version)
        assertEquals(setOf("debian"), result.declaredIds)
    }

    @Test
    fun entryIdMakesTwoReleasesOfOneDistroIndependentlySelectable() {
        val result = parse(
            catalog(
                artifactJson(
                    artifactId = "debian-12-bookworm-arm64-20261211-debian12-repro-6",
                    entryId = "debian-12-bookworm",
                    releaseVersion = "12",
                    codename = "bookworm",
                    description = "Debian 12 ARM64 base system.",
                    publisher = "Linexa",
                    product = "Linexa Linux Workspace",
                    rootfsStandard = "LRS 1.0",
                    compatibilityNotes = "Build- and PRoot-validated. Not device-verified.",
                    buildId = "20261211-debian12-repro-6"
                ),
                artifactJson(
                    artifactId = "debian-13-trixie-arm64-20261211-debian13-repro-10",
                    entryId = "debian-13-trixie",
                    releaseVersion = "13",
                    codename = "trixie",
                    buildId = "20261211-debian13-repro-10"
                )
            )
        )
        assertTrue(result.problems.toString(), result.problems.isEmpty())

        // One family, two selectable rows; the family's preferred release
        // (highest version) sorts first for legacy family-id lookups.
        assertEquals(listOf("debian", "debian"), result.entries.map { it.id })
        assertEquals(
            listOf("debian-13-trixie", "debian-12-bookworm"),
            result.entries.map { it.selectionId }
        )
        assertEquals(
            mapOf(
                "debian-12-bookworm" to "12 (Bookworm)",
                "debian-13-trixie" to "13 (Trixie)"
            ),
            result.entries.associate { it.selectionId to it.version }
        )
        assertEquals(setOf("debian"), result.declaredIds)
    }

    @Test
    fun theFamilyPreferredReleaseSortsFirstForLegacyFamilyIds() {
        val result = parse(
            catalog(
                artifactJson(artifactId = "debian-12-a", entryId = "debian-12-bookworm", releaseVersion = "12"),
                artifactJson(artifactId = "debian-13-b", entryId = "debian-13-trixie", releaseVersion = "13", codename = "trixie")
            )
        )
        // A workspace that only records `debian` resolves to the newest entry.
        assertEquals("13 (Trixie)", result.entries.first().version)
    }

    @Test
    fun thePublishedLiveCatalogParsesIntoTwoIndependentEntries() {
        // The exact bytes served at
        // https://raw.githubusercontent.com/ForExample25/linexa-rootfs/main/catalog/catalog.json
        // on 2026-12-15 (7,322 bytes, sha256 0800a9e1…). Parsing the published
        // document is the app-side evidence that both entries are discovered;
        // it does not imply either was downloaded or installed on a device.
        val raw = javaClass.classLoader!!
            .getResourceAsStream("lrs/catalog-2026.12.15.json")!!
            .bufferedReader()
            .use { it.readText() }

        val result = parse(raw)

        assertTrue(result.problems.toString(), result.problems.isEmpty())
        assertEquals(
            listOf("debian-13-trixie", "debian-12-bookworm"),
            result.entries.map { it.selectionId }
        )
        assertEquals(listOf("debian", "debian"), result.entries.map { it.id })
        assertEquals(listOf("13 (Trixie)", "12 (Bookworm)"), result.entries.map { it.version })
        assertEquals(listOf(36_655_644L, 36_888_720L), result.entries.map { it.downloadSizeBytes })
        assertEquals(setOf("debian"), result.declaredIds)
        assertTrue(result.entries.all { it.compatibility == "linexa-compatible" })
        assertTrue(result.entries.all { it.publisher == "Linexa" })
        assertTrue(result.entries.all { it.product == "Linexa Linux Workspace" })
        assertTrue(
            result.entries.all {
                it.catalogSubtitle()!!.contains("Built by Linexa for Linexa Linux Workspace.")
            }
        )
        // The picker shows one scannable line; the prose stays in the details
        // text the install screen renders.
        assertEquals("13 (Trixie) · arm64 · ~37 MB", result.entries.first().catalogListSubtitle())
        assertTrue(result.entries.none { it.catalogListSubtitle()!!.contains("\n") })
    }

    @Test
    fun catalogMetadataReachesTheManifest() {
        val result = parse(
            catalog(
                artifactJson(
                    entryId = "debian-13-trixie",
                    releaseVersion = "13",
                    codename = "trixie",
                    description = "Debian 13 ARM64 base system for Linexa Linux Workspace.",
                    publisher = "Linexa",
                    product = "Linexa Linux Workspace",
                    rootfsStandard = "LRS 1.0",
                    compatibilityNotes = "Build- and PRoot-validated. Not device-verified.",
                    buildId = "20261211-debian13-repro-10"
                )
            )
        )
        val manifest = result.entries.single()
        assertEquals("debian-13-trixie", manifest.catalogId)
        assertEquals("debian", manifest.id)
        assertEquals("13 (Trixie)", manifest.version)
        assertEquals("13", manifest.releaseVersion)
        assertEquals("trixie", manifest.codename)
        assertEquals("arm64", manifest.architecture)
        assertEquals(36_906_212L, manifest.downloadSizeBytes)
        assertEquals("20261211-debian13-repro-10", manifest.buildId)
        assertEquals("Linexa", manifest.publisher)
        assertEquals("Linexa Linux Workspace", manifest.product)
        assertEquals("LRS 1.0", manifest.rootfsStandard)
        assertEquals("linexa-compatible", manifest.compatibility)
        assertTrue(manifest.compatibilityNotes!!.contains("Not device-verified"))

        val subtitle = manifest.catalogSubtitle()!!
        assertTrue(subtitle, subtitle.contains("13 (Trixie)"))
        assertTrue(subtitle, subtitle.contains("arm64"))
        assertTrue(subtitle, subtitle.contains("20261211-debian13-repro-10"))
        assertTrue(subtitle, subtitle.contains("Debian 13 ARM64 base system"))
        assertTrue(subtitle, subtitle.contains("linexa-compatible"))
        assertTrue(subtitle, subtitle.contains("Built by Linexa for Linexa Linux Workspace."))
    }

    @Test
    fun aDuplicateEntryIdIsReportedAndTheFirstRecordKept() {
        val result = parse(
            catalog(
                artifactJson(artifactId = "debian-13-a", entryId = "debian-13-trixie", releaseVersion = "13"),
                artifactJson(artifactId = "debian-13-b", entryId = "debian-13-trixie", releaseVersion = "13", codename = "trixie")
            )
        )
        assertEquals(1, result.entries.size)
        assertTrue(result.problems.single().contains("duplicate entry_id"))
    }

    @Test
    fun aMismatchedDistroFamilyIsRejected() {
        val result = LrsCatalogParser("0.2.0")
            .parse(
                """{"schema_version":"lrs-catalog/1","artifacts":[${
                    artifactJson(entryId = "debian-13-trixie").replace(
                        "\"family\": \"debian\"",
                        "\"family\": \"ubuntu\""
                    )
                }]}"""
            )
            .getOrThrow()
        assertTrue(result.entries.isEmpty())
        assertTrue(result.problems.single().contains("does not match distro.id"))
    }

    @Test
    fun anUnsafeEntryIdIsRejected() {
        val result = parse(catalog(artifactJson(entryId = "Debian 13/../../etc")))
        assertTrue(result.entries.isEmpty())
        assertTrue(result.problems.single().contains("entry_id"))
    }

    @Test
    fun bundledEntriesKeepTheirFamilyIdAsTheSelectionKey() {
        val bundled = DistroCatalog.findById("debian")!!
        assertEquals("debian", bundled.selectionId)
        assertEquals(null, bundled.catalogId)
        assertEquals(null, bundled.catalogSubtitle())
    }

    @Test
    fun oneBadEntryDoesNotHideGoodOnes() {
        val result = parse(
            catalog(
                artifactJson(),
                artifactJson(artifactId = "bad-arch", distroId = "ubuntu", architecture = "x86_64")
            )
        )
        assertEquals(listOf("debian"), result.entries.map { it.id })
        assertTrue(result.problems.single().contains("bad-arch"))
    }

    @Test
    fun aDifferentSchemaIsRejectedWhole() {
        val rejected = LrsCatalogParser("0.2.0").parse("""{"schema_version":"lrs-catalog/2","artifacts":[]}""")
        assertTrue(rejected.isFailure)
    }

    @Test
    fun malformedJsonIsRejectedWhole() {
        assertTrue(LrsCatalogParser("0.2.0").parse("{not json").isFailure)
    }

    @Test
    fun aValidEmptyCatalogIsAcceptedAsAuthoritative() {
        val result = parse("""{"schema_version":"lrs-catalog/1","artifacts":[]}""")
        assertTrue(result.entries.isEmpty())
        assertTrue(result.declaredIds.isEmpty())
    }

    private fun parse(raw: String): LrsCatalogParseResult =
        LrsCatalogParser("0.2.0").parse(raw).getOrThrow()

    private fun catalog(vararg artifacts: String): String =
        """{"schema_version":"lrs-catalog/1","artifacts":[${artifacts.joinToString(",")}]}"""

    private fun artifactJson(
        artifactId: String = "debian-12-bookworm-arm64-20261210-debian12-poc-1",
        entryId: String? = null,
        distroId: String = "debian",
        releaseVersion: String = "12",
        codename: String = "bookworm",
        architecture: String = "arm64",
        channel: String = "experimental",
        compatibility: String = "linexa-compatible",
        draft: Boolean = false,
        deprecated: Boolean = false,
        url: String = "https://example.invalid/debian-12-bookworm-arm64.tar.xz",
        sha256: String = sha,
        stripComponents: Int = 0,
        archiveRoot: String = "./",
        minAppVersion: String = "0.2.0",
        description: String = "",
        publisher: String = "",
        product: String = "",
        rootfsStandard: String = "",
        compatibilityNotes: String = "",
        buildId: String = ""
    ): String = """
        {
          "artifact_id": "$artifactId",
          ${entryId?.let { "\"entry_id\": \"$it\"," } ?: ""}
          "description": "$description",
          "publisher": "$publisher",
          "product": "$product",
          "rootfs_standard": "$rootfsStandard",
          "compatibility_notes": "$compatibilityNotes",
          "distro": {"id": "$distroId", "name": "Debian GNU/Linux", "family": "$distroId"},
          "release": {"version": "$releaseVersion", "codename": "$codename"},
          "architecture": "$architecture",
          "channel": "$channel",
          "compatibility": "$compatibility",
          "draft": $draft,
          "deprecated": $deprecated,
          "artifact": {
            "file_name": "debian-12-bookworm-arm64.tar.xz",
            "url": "$url",
            "format": "tar.xz",
            "size_bytes": 36906212,
            "sha256": "$sha256",
            "uncompressed_size_bytes": 181504000,
            "strip_components": $stripComponents,
            "archive_root": "$archiveRoot"
          },
          "linexa": {
            "min_app_version": "$minAppVersion",
            "metadata_path": ".linexa.yaml",
            "checksum_required": true
          },
          "provenance": {
            "build_id": "$buildId",
            "build_report_url": "https://example.invalid/debian.build-report.json"
          },
          "notes": ""
        }
    """.trimIndent()
}
