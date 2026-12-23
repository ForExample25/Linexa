package com.fem.linexa.domain.distro

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * Wire model for the Linexa RootFS Standard catalog (`lrs-catalog/1`).
 *
 * This is deliberately a *document* model, not the in-memory catalog: the
 * app consumes artifacts through [DistroManifest], exactly like the built-in
 * entries. [LrsCatalogParser] is the only place that translates one into the
 * other, so every rule that protects the install pipeline lives in one
 * testable class.
 */
@Serializable
data class LrsCatalogDocument(
    @SerialName("schema_version") val schemaVersion: String,
    @SerialName("catalog_version") val catalogVersion: String = "",
    @SerialName("generated_at") val generatedAt: String = "",
    val artifacts: List<LrsArtifact> = emptyList()
)

@Serializable
data class LrsArtifact(
    @SerialName("artifact_id") val artifactId: String,
    /**
     * Unique selectable entry (`debian-13-trixie`). Optional so an older
     * `lrs-catalog/1` document still validates; when absent the app falls back
     * to one entry per [LrsDistro.id], which is the pre-`entry_id` behaviour.
     */
    @SerialName("entry_id") val entryId: String? = null,
    val description: String = "",
    val publisher: String = "",
    val product: String = "",
    @SerialName("rootfs_standard") val rootfsStandard: String = "",
    @SerialName("compatibility_notes") val compatibilityNotes: String = "",
    val distro: LrsDistro,
    val release: LrsRelease,
    val architecture: String,
    val channel: String = "experimental",
    val compatibility: String = "experimental",
    val draft: Boolean = false,
    val artifact: LrsArtifactFile,
    val linexa: LrsLinexa,
    val provenance: LrsArtifactProvenance = LrsArtifactProvenance(),
    val deprecated: Boolean = false,
    val notes: String = ""
)

@Serializable
data class LrsDistro(
    val id: String,
    val name: String,
    /** Canonical family id; must equal [id] when present. */
    val family: String? = null
)

@Serializable
data class LrsArtifactProvenance(
    @SerialName("build_id") val buildId: String = "",
    @SerialName("build_report_url") val buildReportUrl: String = ""
)

@Serializable
data class LrsRelease(
    val version: String,
    val codename: String = "",
    val rolling: Boolean = false
)

@Serializable
data class LrsArtifactFile(
    @SerialName("file_name") val fileName: String,
    val url: String,
    val format: String,
    @SerialName("size_bytes") val sizeBytes: Long,
    val sha256: String,
    @SerialName("uncompressed_size_bytes") val uncompressedSizeBytes: Long = 0,
    @SerialName("strip_components") val stripComponents: Int = 0,
    @SerialName("archive_root") val archiveRoot: String = "./"
)

@Serializable
data class LrsLinexa(
    @SerialName("min_app_version") val minAppVersion: String = "0.0.0",
    @SerialName("metadata_path") val metadataPath: String = "",
    @SerialName("checksum_required") val checksumRequired: Boolean = false
)

/** One accepted catalog document: installable entries plus the ids it declared. */
data class LrsCatalogParseResult(
    val entries: List<DistroManifest>,
    /** Every distro id the document declared, including drafts and rejected entries. */
    val declaredIds: Set<String>,
    val problems: List<String>
)

/** Static policy for the catalog channel; see docs/APP_INTEGRATION.md in linexa-rootfs. */
object LrsCatalogConfig {
    const val SCHEMA_VERSION = "lrs-catalog/1"

    /**
     * Catalog document URL. The catalog is committed to `main` and generated
     * from the reviewed per-artifact records, so it is a stable URL that
     * survives release changes; every artifact URL inside it is an immutable
     * release asset. An empty value keeps the app on its bundled catalog and
     * performs no network request.
     */
    const val CATALOG_URL =
        "https://raw.githubusercontent.com/ForExample25/linexa-rootfs/main/catalog/catalog.json"

    /** The catalog is refreshed when the cached copy is older than this. */
    const val REFRESH_INTERVAL_MS = 24L * 60L * 60L * 1000L

    /**
     * A catalog artifact is only offered for install when its compatibility
     * level includes a completed Linexa-shaped acceptance run. Lower levels
     * are build evidence, not an install promise.
     */
    val INSTALLABLE_COMPATIBILITY = setOf("linexa-compatible", "device-verified")

    val SUPPORTED_FORMATS = setOf("tar.xz", "tar.zst", "tar.gz", "tar")
}

/**
 * Parses one `lrs-catalog/1` document into [DistroManifest] entries.
 *
 * Fail-closed rules:
 *  - draft, deprecated, wrong-architecture, under-validated, or malformed
 *    entries are not installable;
 *  - an entry whose declared minimum app version is newer than this build is
 *    skipped rather than guessed at;
 *  - an artifact that would need extraction semantics the app does not apply
 *    (`strip_components`, a nested archive root) is skipped;
 *  - one installable entry per `entry_id`, so two releases of one distribution
 *    (Debian 12 and Debian 13) are independently selectable instead of one
 *    hiding the other. A document without `entry_id` keeps the older rule:
 *    exactly one entry per `distro.id` (stable channel first, then highest
 *    release version, then newest artifact id);
 *  - a malformed document is rejected whole, so the caller keeps its previous
 *    last-known-good catalog instead of caching a bad one.
 *
 * Rejected entries are reported in [LrsCatalogParseResult.problems] but do not
 * invalidate the document: one bad future entry must not hide every good one.
 */
class LrsCatalogParser(private val runningAppVersion: String?) {

    private val json = Json { ignoreUnknownKeys = true }

    fun parse(raw: String): Result<LrsCatalogParseResult> {
        val document = try {
            json.decodeFromString<LrsCatalogDocument>(raw)
        } catch (e: Exception) {
            return Result.failure(IllegalArgumentException("catalog is not valid lrs-catalog JSON: ${e.message}", e))
        }
        if (document.schemaVersion != LrsCatalogConfig.SCHEMA_VERSION) {
            return Result.failure(
                IllegalArgumentException(
                    "unsupported catalog schema '${document.schemaVersion}' (expected ${LrsCatalogConfig.SCHEMA_VERSION})"
                )
            )
        }

        val problems = ArrayList<String>()
        val declaredIds = LinkedHashSet<String>()
        // One group per selectable entry. With `entry_id` present a group holds
        // exactly one artifact; without it, the pre-entry_id rule still
        // reduces a family's versions to one preferred entry.
        val candidates = LinkedHashMap<String, MutableList<LrsArtifact>>()
        val declaredEntries = LinkedHashSet<String>()

        // Sorted so selection is deterministic regardless of the publisher's
        // ordering.
        for (artifact in document.artifacts.sortedBy { it.artifactId }) {
            val family = artifact.distro.id
            if (!DISTRO_ID_PATTERN.matches(family)) {
                problems += "${artifact.artifactId}: invalid distro id '$family'"
                continue
            }
            val declaredFamily = artifact.distro.family?.trim()
            if (!declaredFamily.isNullOrEmpty() && declaredFamily != family) {
                problems += "${artifact.artifactId}: distro.family '$declaredFamily' does not match distro.id '$family'"
                continue
            }
            declaredIds += family
            if (artifact.draft) {
                // A draft is a valid declaration that must not be offered.
                continue
            }
            if (artifact.deprecated) {
                problems += "${artifact.artifactId}: deprecated artifact is not installable"
                continue
            }
            val problem = validate(artifact)
            if (problem != null) {
                problems += "${artifact.artifactId}: $problem"
                continue
            }
            val key = entryKey(artifact)
            if (artifact.entryId != null) {
                // An explicit entry_id must identify exactly one artifact; two
                // of them is a publisher error, not a version list.
                if (!declaredEntries.add(key)) {
                    problems += "${artifact.artifactId}: duplicate entry_id '$key' — keeping the first entry"
                    continue
                }
            } else {
                declaredEntries += key
            }
            candidates.getOrPut(key) { ArrayList() } += artifact
        }

        val chosen = candidates.values.map { selectPreferred(it) }
        // A family's preferred entry sorts first so an id that names only the
        // family (`debian`) still resolves to the newest acceptable release.
        val preferredByFamily = chosen
            .groupBy { it.distro.id }
            .mapValues { (_, artifacts) -> selectPreferred(artifacts) }
        val accepted = chosen
            .sortedWith(
                compareBy<LrsArtifact> { it.distro.id }
                    .thenByDescending { preferredByFamily[it.distro.id] === it }
                    .thenBy { entryKey(it) }
            )
            .map { toManifest(it) }

        return Result.success(
            LrsCatalogParseResult(
                entries = accepted,
                declaredIds = declaredIds,
                problems = problems
            )
        )
    }

    /** The unique selectable key: `entry_id` when published, family id otherwise. */
    private fun entryKey(artifact: LrsArtifact): String =
        artifact.entryId?.trim()?.takeIf { it.isNotEmpty() } ?: artifact.distro.id

    /**
     * One artifact per group: prefer the stable channel, then the highest
     * release version (numeric segments compare numerically, so `3.20` beats
     * `3.9`), then the lexicographically greatest artifact id (build ids carry
     * a date suffix).
     */
    private fun selectPreferred(artifacts: List<LrsArtifact>): LrsArtifact =
        artifacts.sortedWith(
            compareByDescending<LrsArtifact> { it.channel == "stable" }
                .thenComparator { a, b -> compareVersions(b.release.version, a.release.version) }
                .thenByDescending { it.artifactId }
        ).first()

    private fun compareVersions(a: String, b: String): Int {
        val left = splitVersion(a)
        val right = splitVersion(b)
        for (index in 0 until maxOf(left.size, right.size)) {
            val x = left.getOrNull(index) ?: "0"
            val y = right.getOrNull(index) ?: "0"
            val xNumber = x.toIntOrNull()
            val yNumber = y.toIntOrNull()
            val order = when {
                xNumber != null && yNumber != null -> xNumber.compareTo(yNumber)
                // A numeric segment is newer than a textual suffix (`13.1`
                // over `13-rc1`).
                xNumber != null -> 1
                yNumber != null -> -1
                else -> x.compareTo(y)
            }
            if (order != 0) return order
        }
        return 0
    }

    private fun splitVersion(value: String): List<String> =
        value.lowercase().split(NON_ALPHANUMERIC).filter { it.isNotEmpty() }

    private fun validate(artifact: LrsArtifact): String? {
        if (artifact.artifactId.length !in 3..128) return "artifact_id length is outside 3..128"
        if (!ARTIFACT_ID_PATTERN.matches(artifact.artifactId)) return "artifact_id is not URL-safe"
        val entryId = artifact.entryId?.trim()
        if (!entryId.isNullOrEmpty() && !ENTRY_ID_PATTERN.matches(entryId)) {
            return "entry_id '$entryId' is not URL-safe"
        }
        if (artifact.distro.name.isBlank()) return "distro.name is blank"
        if (artifact.release.version.isBlank()) return "release.version is blank"
        if (artifact.architecture != "arm64") {
            return "architecture '${artifact.architecture}' is not arm64 (this build supports arm64 only)"
        }
        if (artifact.compatibility !in LrsCatalogConfig.INSTALLABLE_COMPATIBILITY) {
            return "compatibility '${artifact.compatibility}' is below linexa-compatible"
        }
        if (artifact.channel !in setOf("experimental", "stable")) {
            return "unknown channel '${artifact.channel}'"
        }
        if (artifact.linexa.metadataPath != ".linexa.yaml") {
            return "metadata_path '${artifact.linexa.metadataPath}' is not .linexa.yaml"
        }
        if (!artifact.linexa.checksumRequired) {
            return "checksum_required must be true"
        }
        if (!versionAtLeast(artifact.linexa.minAppVersion)) {
            return "requires app ${artifact.linexa.minAppVersion}; running ${runningAppVersion ?: "unknown"}"
        }

        val file = artifact.artifact
        if (!HTTPS_URL_PATTERN.matches(file.url)) return "artifact URL is not HTTPS"
        if (!FILE_NAME_PATTERN.matches(file.fileName)) return "file_name is not URL-safe"
        if (file.format !in LrsCatalogConfig.SUPPORTED_FORMATS) return "unsupported format '${file.format}'"
        if (file.sizeBytes !in 1..MAX_ASSET_BYTES) return "size_bytes is outside 1..2 GiB"
        if (!SHA256_PATTERN.matches(file.sha256)) return "sha256 is not a 64-character hex digest"
        if (file.uncompressedSizeBytes <= 0) return "uncompressed_size_bytes is not positive"
        if (file.stripComponents != 0) return "strip_components=${file.stripComponents} is not supported"
        if (file.archiveRoot != "." && file.archiveRoot != "./") {
            return "archive_root '${file.archiveRoot}' is not a root-level archive"
        }
        return null
    }

    private fun toManifest(artifact: LrsArtifact): DistroManifest {
        val codename = artifact.release.codename.trim()
        val version = if (codename.isEmpty()) {
            artifact.release.version
        } else {
            "${artifact.release.version} (${codename.replaceFirstChar { it.uppercase() }})"
        }
        return DistroManifest(
            id = artifact.distro.id,
            catalogId = artifact.entryId?.trim()?.takeIf { it.isNotEmpty() },
            displayName = artifact.distro.name,
            version = version,
            avatarLetter = avatarLetter(artifact.distro.name),
            avatarColorHex = avatarColor(artifact.distro.id),
            source = DistroSource.LrsArtifact(
                downloadUrl = artifact.artifact.url,
                sha256 = artifact.artifact.sha256.lowercase(),
                sizeBytes = artifact.artifact.sizeBytes,
                artifactId = artifact.artifactId
            ),
            approxDownloadSizeLabel = downloadSizeLabel(artifact.artifact.sizeBytes),
            description = artifact.description.trim().takeIf { it.isNotEmpty() },
            releaseVersion = artifact.release.version.trim().takeIf { it.isNotEmpty() },
            codename = codename.takeIf { it.isNotEmpty() },
            architecture = artifact.architecture,
            downloadSizeBytes = artifact.artifact.sizeBytes,
            buildId = artifact.provenance.buildId.trim().takeIf { it.isNotEmpty() },
            publisher = artifact.publisher.trim().takeIf { it.isNotEmpty() },
            product = artifact.product.trim().takeIf { it.isNotEmpty() },
            rootfsStandard = artifact.rootfsStandard.trim().takeIf { it.isNotEmpty() },
            compatibility = artifact.compatibility.trim().takeIf { it.isNotEmpty() },
            compatibilityNotes = artifact.compatibilityNotes.trim().takeIf { it.isNotEmpty() },
            releaseNotes = artifact.notes.trim().takeIf { it.isNotEmpty() }
        )
    }

    private fun versionAtLeast(required: String): Boolean {
        val running = parseVersion(runningAppVersion) ?: return false
        val minimum = parseVersion(required) ?: return false
        for (index in 0..2) {
            if (running[index] != minimum[index]) return running[index] > minimum[index]
        }
        return true
    }

    private fun parseVersion(value: String?): IntArray? {
        if (value == null) return null
        val parts = value.trim().split('.')
        if (parts.size !in 1..3) return null
        val numbers = IntArray(3)
        for (index in parts.indices) {
            numbers[index] = parts[index].toIntOrNull() ?: return null
        }
        return numbers
    }

    private fun avatarLetter(name: String): String =
        name.firstOrNull { it.isLetterOrDigit() }?.uppercase() ?: "?"

    private fun avatarColor(id: String): String =
        AVATAR_COLORS[(id.hashCode().toLong() and 0x7FFFFFFFL).mod(AVATAR_COLORS.size.toLong()).toInt()]

    private fun downloadSizeLabel(bytes: Long): String {
        val megabytes = ((bytes + 500_000L) / 1_000_000L).coerceAtLeast(1L)
        return "~$megabytes MB"
    }

    companion object {
        private const val MAX_ASSET_BYTES = 2L * 1024L * 1024L * 1024L
        private val ARTIFACT_ID_PATTERN = Regex("[a-z0-9][a-z0-9.-]{2,127}")
        private val ENTRY_ID_PATTERN = Regex("[a-z0-9][a-z0-9.-]{2,127}")
        private val DISTRO_ID_PATTERN = Regex("[a-z0-9][a-z0-9-]*")
        private val NON_ALPHANUMERIC = Regex("[^a-z0-9]+")
        private val FILE_NAME_PATTERN = Regex("[A-Za-z0-9][A-Za-z0-9._+-]*")
        private val SHA256_PATTERN = Regex("[a-fA-F0-9]{64}")
        private val HTTPS_URL_PATTERN = Regex("https://[^\\s]+")
        private val AVATAR_COLORS = listOf(
            "#A80030", "#0D597F", "#E95420", "#1793D1",
            "#3C6EB4", "#6D4C9F", "#2E7D32", "#00695C"
        )
    }
}
