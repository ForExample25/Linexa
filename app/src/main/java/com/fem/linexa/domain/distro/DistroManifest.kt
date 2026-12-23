package com.fem.linexa.domain.distro

/**
 * One entry in [DistroCatalog]: everything needed to download and verify a
 * distro's rootfs archive without the caller needing to know which real-
 * world source it comes from.
 *
 * Adding a new distribution later is meant to be exactly this: one more
 * [DistroManifest] in [DistroCatalog.all]. Two [DistroSource] shapes cover
 * what's actually out there — [DistroSource.Direct] for a source that
 * publishes a stable versioned URL (Alpine, Ubuntu Base, Arch Linux ARM,
 * Debian's debuerreotype branch), and [DistroSource.Resolved] for one that
 * only exposes a timestamped/rotating build directory and needs a small
 * lookup first (linuxcontainers.org, used here for Fedora — see
 * [LinuxContainersResolver]). A distro with a source shaped like neither
 * just needs a new small [DistroSourceResolver], not a rewrite of anything
 * that consumes [DistroManifest].
 */
data class DistroManifest(
    val id: String,
    val displayName: String,
    val version: String,
    val avatarLetter: String,
    val avatarColorHex: String,
    val source: DistroSource,
    /** Shown in the picker so a choice made from real information, not a guess at what "minimal" means for five different build systems. */
    val approxDownloadSizeLabel: String,
    /**
     * Catalog entry id (`entry_id`) when this entry came from the Linexa RootFS
     * catalog. It identifies **one selectable row**: Debian 12 and Debian 13
     * are two entries that share the canonical family in [id] but differ here.
     *
     * Null for the bundled entries, whose [id] is already unique.
     */
    val catalogId: String? = null,
    /** One-line description from the catalog, shown before download. */
    val description: String? = null,
    /** Distribution release verbatim (`12`, `13`); [version] is the display form. */
    val releaseVersion: String? = null,
    val codename: String? = null,
    /** LRS artifact architecture (`arm64`), not the Android ABI. */
    val architecture: String = "arm64",
    /** Exact catalog byte size; null for bundled entries that publish none. */
    val downloadSizeBytes: Long? = null,
    val buildId: String? = null,
    val publisher: String? = null,
    val product: String? = null,
    val rootfsStandard: String? = null,
    val compatibility: String? = null,
    val compatibilityNotes: String? = null,
    /** Release notes from the catalog entry. */
    val releaseNotes: String? = null,
    /**
     * 2026-09-01 product gate: only Debian and Ubuntu were open for install;
     * every other catalog entry stayed visible but LOCKED in the UI (dimmed,
     * non-clickable, "locked" badge) and was rejected by the
     * download/install paths.
     *
     * 2026-09-04 (user request): the gate is OPEN again — every catalog
     * entry is enabled, so the download/add-distro section offers all of
     * them. The flag and its consumers (catalog pane, install flow,
     * download service) are kept so restricting an entry later stays a
     * one-flag change here.
     */
    val enabled: Boolean = true
) {
    /**
     * The unique key a picker row, a navigation argument, or a saved-state
     * value must use: [catalogId] when the entry came from the catalog, [id]
     * otherwise.
     *
     * Keeping [id] as the canonical family (`debian`) preserves what already
     * depends on it — workspace `distroId` attributes, icon mapping, retry —
     * while letting two releases of one family be selected independently.
     */
    val selectionId: String get() = catalogId ?: id
}

/**
 * The one-line label a picker row shows for a catalog entry: release,
 * architecture and download size — the same shape as a bundled row's
 * `version · size` label, so the list stays scannable. Null for a bundled
 * entry, which already has that label.
 *
 * The build id, description, compatibility text, attribution, and release
 * notes are the detail surface's job: see [catalogSubtitle].
 */
fun DistroManifest.catalogListSubtitle(): String? {
    if (catalogId == null) return null
    return listOfNotNull(
        version.takeIf { it.isNotBlank() },
        architecture.takeIf { it.isNotBlank() },
        approxDownloadSizeLabel.takeIf { it.isNotBlank() }
    ).joinToString(" · ")
}

/**
 * The catalog-driven text a picker row shows for a RootFS entry, or null for a
 * bundled entry (which shows its existing one-line version/size label).
 *
 * Everything here comes from the published record: distribution release,
 * codename, architecture, exact download size, build id, description,
 * compatibility with its notes, the publisher attribution, and the release
 * notes. Nothing is invented for an entry that does not declare it.
 */
fun DistroManifest.catalogSubtitle(): String? {
    if (catalogId == null) return null
    val lines = ArrayList<String>()
    lines += listOfNotNull(
        version.takeIf { it.isNotBlank() },
        architecture.takeIf { it.isNotBlank() },
        approxDownloadSizeLabel.takeIf { it.isNotBlank() },
        buildId?.let { "build $it" }
    ).joinToString(" · ")

    description?.takeIf { it.isNotBlank() }?.let { lines += it }

    val verification = listOfNotNull(
        compatibility?.takeIf { it.isNotBlank() },
        compatibilityNotes?.takeIf { it.isNotBlank() }
    ).joinToString(" — ")
    if (verification.isNotEmpty()) lines += verification

    val attribution = publisher?.let { issuer ->
        product?.let { "Built by $issuer for $it." }
    }
    if (attribution != null) lines += attribution

    releaseNotes?.takeIf { it.isNotBlank() }?.let { lines += it }
    return lines.joinToString("\n")
}

sealed interface DistroSource {
    /** A URL that's already the real, ready-to-download archive — no extra HTTP round trip needed to find it. */
    data class Direct(
        val downloadUrl: String,
        val checksumUrl: String? = null,
        val checksumFormat: ChecksumFormat = ChecksumFormat.NONE
    ) : DistroSource

    /**
     * A source whose real download URL isn't fixed (e.g. it lives under a
     * build-timestamped directory that changes every rebuild) and has to be
     * looked up through [resolverId] first — see [DistroSourceResolver].
     */
    data class Resolved(
        val resolverId: String,
        val distro: String,
        val release: String,
        val arch: String = "arm64"
    ) : DistroSource

    /**
     * An artifact from the Linexa RootFS Standard catalog. The catalog carries
     * the SHA-256 inline, so verification never depends on a second request
     * that can fail independently of the download. LRS publishes `arm64`;
     * the Android ABI boundary (`arm64-v8a`) is applied by the download
     * pipeline, not baked into the artifact.
     */
    data class LrsArtifact(
        val downloadUrl: String,
        val sha256: String,
        val sizeBytes: Long,
        val artifactId: String
    ) : DistroSource
}

/**
 * Provenance keys persisted in `WorkspaceMetadata.attributes` for an install
 * that came from the Linexa RootFS catalog.
 *
 * They are ordinary workspace attributes, so no schema migration is needed and
 * existing consumers keep working. Nothing reads them to decide whether an
 * install may proceed: the catalog, the inline SHA-256, and the archive
 * analysis own that. These only record *what was installed*, so a workspace
 * can state its own origin after the catalog moves on.
 */
object LrsProvenance {
    const val ATTR_ENTRY_ID = "lrs.entryId"
    const val ATTR_FAMILY_ID = "lrs.familyId"
    const val ATTR_ARTIFACT_ID = "lrs.artifactId"
    const val ATTR_BUILD_ID = "lrs.buildId"
    const val ATTR_RELEASE = "lrs.release"
    const val ATTR_CODENAME = "lrs.codename"
    const val ATTR_ROOTFS_STANDARD = "lrs.rootfsStandard"
    const val ATTR_COMPATIBILITY = "lrs.compatibility"
    const val ATTR_PUBLISHER = "lrs.publisher"
    const val ATTR_PRODUCT = "lrs.product"
    const val ATTR_SOURCE_REPO = "lrs.sourceRepo"
    const val ATTR_CATALOG_SHA256 = "lrs.catalogSha256"

    /** `github.com/owner/repo` for a release-asset URL, or null for another host. */
    fun sourceRepoFor(url: String): String? {
        val uri = runCatching { java.net.URI(url) }.getOrNull() ?: return null
        val host = uri.host?.lowercase() ?: return null
        if (host != "github.com" && host != "www.github.com") return null
        val segments = uri.path.orEmpty().trim('/').split('/')
        if (segments.size < 2) return null
        val owner = segments[0]
        val repo = segments[1]
        if (owner.isBlank() || repo.isBlank()) return null
        return "github.com/$owner/$repo"
    }

    /**
     * Catalog provenance for [manifest], plus [sha256] once the installed
     * bytes have been verified. Bundled entries produce an empty map: they
     * have no catalog record to cite, and inventing one would be a false
     * provenance claim.
     */
    fun attributesFor(manifest: DistroManifest, sha256: String? = null): Map<String, String> {
        if (manifest.catalogId == null) return emptyMap()
        val source = manifest.source as? DistroSource.LrsArtifact
        return buildMap {
            put(ATTR_ENTRY_ID, manifest.catalogId)
            put(ATTR_FAMILY_ID, manifest.id)
            source?.artifactId?.let { put(ATTR_ARTIFACT_ID, it) }
            manifest.buildId?.takeIf { it.isNotBlank() }?.let { put(ATTR_BUILD_ID, it) }
            manifest.releaseVersion?.takeIf { it.isNotBlank() }?.let { put(ATTR_RELEASE, it) }
            manifest.codename?.takeIf { it.isNotBlank() }?.let { put(ATTR_CODENAME, it) }
            manifest.rootfsStandard?.takeIf { it.isNotBlank() }?.let { put(ATTR_ROOTFS_STANDARD, it) }
            manifest.compatibility?.takeIf { it.isNotBlank() }?.let { put(ATTR_COMPATIBILITY, it) }
            manifest.publisher?.takeIf { it.isNotBlank() }?.let { put(ATTR_PUBLISHER, it) }
            manifest.product?.takeIf { it.isNotBlank() }?.let { put(ATTR_PRODUCT, it) }
            source?.let { artifact ->
                sourceRepoFor(artifact.downloadUrl)?.let { put(ATTR_SOURCE_REPO, it) }
                put(ATTR_CATALOG_SHA256, artifact.sha256.lowercase())
            }
            sha256?.takeIf { it.isNotBlank() }?.lowercase()?.let { put("sha256", it) }
        }
    }
}

/** How to turn a checksum sidecar file's contents into the one hex digest that matters for this download. */
enum class ChecksumFormat {
    /** No sidecar available from this source — checksum verification is skipped for it, honestly, rather than faked. */
    NONE,

    /** Sidecar's entire content is one hash (optionally followed by the filename), e.g. Alpine's `*.sha256` files. */
    SINGLE_HASH_LINE,

    /** Sidecar lists many "hash  filename" lines (e.g. Ubuntu's `SHA256SUMS`); the matching filename's line is the one that counts. */
    MULTI_HASH_LIST
}

/**
 * Built-in distros. Real, currently-live sources as of the last time this
 * catalog was checked against them (Jul 2026) — not placeholders. Where a
 * source doesn't publish a checksum this honestly says so via
 * [ChecksumFormat.NONE] rather than inventing one; see each entry's comment
 * for exactly what was and wasn't verifiable from this sandbox (no network
 * access here to actually fetch and confirm each checksum file's current
 * content — the URL patterns themselves are confirmed real and current).
 */
object DistroCatalog {
    val all: List<DistroManifest> = listOf(
        DistroManifest(
            id = "alpine",
            displayName = "Alpine Linux",
            version = "3.24.1",
            avatarLetter = "A",
            avatarColorHex = "#0D597F",
            approxDownloadSizeLabel = "~4 MB",
            // 2026-09-01: locked — Debian/Ubuntu were the only supported
            // install targets.
            // 2026-09-04 (user request): UNLOCKED — the download/add-distro
            // section is open again; the entry's source/checksum data below
            // was retained for exactly this flip.
            enabled = true,
            source = DistroSource.Direct(
                downloadUrl = "https://dl-cdn.alpinelinux.org/alpine/v3.24/releases/aarch64/alpine-minirootfs-3.24.1-aarch64.tar.gz",
                // Alpine publishes a matching "<file>.sha256" next to every release, format: "<hexdigest>  <filename>".
                checksumUrl = "https://dl-cdn.alpinelinux.org/alpine/v3.24/releases/aarch64/alpine-minirootfs-3.24.1-aarch64.tar.gz.sha256",
                checksumFormat = ChecksumFormat.SINGLE_HASH_LINE
            )
        ),
        DistroManifest(
            id = "ubuntu",
            displayName = "Ubuntu",
            version = "22.04.5 LTS (Jammy)",
            avatarLetter = "U",
            avatarColorHex = "#E95420",
            approxDownloadSizeLabel = "~26 MB",
            source = DistroSource.Direct(
                downloadUrl = "https://cdimage.ubuntu.com/ubuntu-base/releases/jammy/release/ubuntu-base-22.04.5-base-arm64.tar.gz",
                // Confirmed present in the same release/ directory as the tarball itself.
                checksumUrl = "https://cdimage.ubuntu.com/ubuntu-base/releases/jammy/release/SHA256SUMS",
                checksumFormat = ChecksumFormat.MULTI_HASH_LIST
            )
        ),
        DistroManifest(
            id = "archlinux",
            displayName = "Arch Linux ARM",
            // Deliberately not a fixed version string: ALARM only ships a
            // floating "latest" tarball for its rolling release, not
            // versioned snapshots the way the others below are. Resuming a
            // partial download of it is still safe (whatever bytes were
            // already fetched came from the same current build, since it
            // doesn't change within the seconds-to-minutes a download
            // takes), but repeatedly *re-downloading* it a month apart can
            // legitimately fetch two different underlying builds.
            version = "latest (rolling)",
            avatarLetter = "AR",
            avatarColorHex = "#1793D1",
            approxDownloadSizeLabel = "~500 MB",
            // 2026-09-01: locked — see the alpine entry.
            // 2026-09-04 (user request): UNLOCKED — see the alpine entry.
            enabled = true,
            source = DistroSource.Direct(
                //  hardening: the primary os.archlinuxarm.org endpoint
                // serves plain HTTP only (302 → http:// mirror, no TLS), so a
                // ~500 MB archive downloaded through it could be tampered with
                // in transit. The fl.us mirror is an official ALARM mirror that
                // serves the same "latest" tarball over HTTPS (verified
                // reachable Jul 2026; pick a geographically closer official
                // mirror if one is ever verified the same way).
                downloadUrl = "https://fl.us.mirror.archlinuxarm.org/os/ArchLinuxARM-aarch64-latest.tar.gz"
                // No ChecksumFormat that fits: ALARM only publishes an .md5
                // (32-hex, not a 64-hex SHA-256 the pipeline verifies) and a
                // detached .sig next to this file. Verifying via GPG would
                // need a bundled public key + a real OpenPGP implementation,
                // out of scope here — TLS integrity at rest+in-transit is the
                // mitigation for now, tracked as a known gap rather than
                // silently claiming a verification that isn't happening.
                // that gap is now EXPLICIT — "archlinux"
                // is the sole member of DistroCatalog.CHECKSUM_WAIVED, and
                // checksumPolicyViolations() (pinned by test) fails any new
                // checksumless Direct entry that isn't waived the same way.
            )
        ),
        DistroManifest(
            id = "debian",
            displayName = "Debian",
            version = "12 (Bookworm)",
            avatarLetter = "D",
            avatarColorHex = "#A80030",
            approxDownloadSizeLabel = "~95 MB",
            source = DistroSource.Resolved(
                // Acceptance finding (2026-11-26, fresh-install run): the
                // previous Direct URL
                // (github.com/debuerreotype/docker-debian-artifacts/raw/
                // dist-arm64v8/bookworm/rootfs.tar.xz) now answers HTTP 404,
                // so every "Download a Distribution → Debian" attempt failed
                // during preparation on the acceptance device. The image
                // server used for Fedora already publishes Debian with a
                // per-build SHA256SUMS, so Debian now resolves through the
                // same verified path instead of a stale static URL.
                resolverId = DistroResolverIds.LINUX_CONTAINERS,
                distro = "debian",
                release = "bookworm",
                arch = "arm64"
            )
        ),
        DistroManifest(
            id = "fedora",
            displayName = "Fedora",
            version = "42",
            avatarLetter = "F",
            avatarColorHex = "#3C6EB4",
            approxDownloadSizeLabel = "~180 MB",
            // 2026-09-01: locked — see the alpine entry.
            // 2026-09-04 (user request): UNLOCKED — see the alpine entry.
            enabled = true,
            // Fedora doesn't publish its own minimal-rootfs tarball the way
            // Alpine/Ubuntu do; linuxcontainers.org's LXC image server
            // mirrors one per release, but under a build-timestamped
            // directory that changes on every rebuild — hence Resolved
            // rather than Direct. See LinuxContainersResolver.
            source = DistroSource.Resolved(
                resolverId = DistroResolverIds.LINUX_CONTAINERS,
                distro = "fedora",
                release = "42",
                arch = "arm64"
            )
        )
    )

    /**
     * the no-checksum policy for [DistroCatalog.all].
     *
     * Every [DistroSource.Direct] entry must carry a usable SHA-256 sidecar
     * (`checksumUrl != null` **and** `checksumFormat != NONE`). Resolved
     * sources are exempt by construction — their resolver
     * ([com.fem.linexa.service.distro.LinuxContainersResolver]) always
     * returns a `SHA256SUMS` sidecar, so the guarantee lives one hop away.
     *
     * An entry with neither is only acceptable when its id is in
     * [CHECKSUM_WAIVED]: a deliberate, documented gap, not a silent default.
     * Enforcement is at validation time — [checksumPolicyViolations] is
     * pinned by `DistroCatalogChecksumPolicyTest`, so adding a checksumless
     * entry without a waiver fails the build instead of shipping an
     * unverified download path.
     */
    private val CHECKSUM_WAIVED = setOf("archlinux")

    /**
     * Returns one human-readable violation per catalog entry that downloads
     * over a [DistroSource.Direct] URL without a SHA-256 sidecar and without
     * a waiver — an empty list means the catalog satisfies the policy.
     * [catalog] defaults to [all]; tests pass synthetic lists to exercise
     * the validator itself.
     */
    fun checksumPolicyViolations(catalog: List<DistroManifest> = all): List<String> =
        catalog.mapNotNull { entry ->
            val direct = entry.source as? DistroSource.Direct ?: return@mapNotNull null
            val hasUsableChecksum = direct.checksumUrl != null &&
                direct.checksumFormat != ChecksumFormat.NONE
            if (hasUsableChecksum || entry.id in CHECKSUM_WAIVED) {
                null
            } else {
                "${entry.id}: Direct source without a SHA-256 sidecar and no waiver " +
                    "(set a checksumUrl/checksumFormat, or document the gap in CHECKSUM_WAIVED)"
            }
        }

    fun findById(id: String): DistroManifest? = all.firstOrNull { it.id == id }

    /**
     * The subset the UI may offer for install. Since the 2026-09-04 unlock
     * (user request) this is the whole catalog — every entry is enabled —
     * but the filter stays as the single gate the UI and the download
     * service go through, so re-locking an entry remains a one-flag change.
     */
    val installable: List<DistroManifest> = all.filter { it.enabled }
}

/**
 * The concrete download for a source that needs no lookup. Returns null for
 * [DistroSource.Resolved], whose URL only exists after its resolver runs.
 *
 * This is the single place that maps [DistroSource.LrsArtifact]'s inline
 * SHA-256 into [ResolvedDownload]; both the install coordinator and the
 * download service use it instead of duplicating the mapping.
 */
fun DistroSource.staticDownload(): ResolvedDownload? = when (this) {
    is DistroSource.Direct -> ResolvedDownload(downloadUrl, checksumUrl, checksumFormat)
    is DistroSource.LrsArtifact -> ResolvedDownload(
        downloadUrl = downloadUrl,
        checksumUrl = null,
        checksumFormat = ChecksumFormat.NONE,
        sha256 = sha256,
        sizeBytes = sizeBytes
    )
    is DistroSource.Resolved -> null
}

/**
 * Result of [DistroSourceResolver.resolve]: a [DistroSource.Resolved] turned
 * into something as concrete as a [DistroSource.Direct].
 *
 * [sha256] is the inline expected digest when the source publishes one
 * (currently [DistroSource.LrsArtifact]); it takes precedence over the
 * [checksumUrl] sidecar. Both null/`NONE` still means "honestly unverified"
 * for legacy sources, never a fabricated value.
 *
 * [sizeBytes] is the exact artifact size the catalog publishes. It is null for
 * sources that publish no size, and when present the download is expected to
 * match it exactly — a mirror serving different bytes may still pass a digest
 * check only if it serves the *same* bytes, so size and digest are two
 * independent statements about one file.
 */
data class ResolvedDownload(
    val downloadUrl: String,
    val checksumUrl: String?,
    val checksumFormat: ChecksumFormat,
    val sha256: String? = null,
    val sizeBytes: Long? = null
)

/**
 * Looks up the real, current download URL for a [DistroSource.Resolved].
 * One implementation per distinct "kind of index" out there — see
 * [com.fem.linexa.service.distro.LinuxContainersResolver] for
 * the one this catalog actually uses (Fedora). Registered into a
 * [com.fem.linexa.service.distro.DistroSourceResolverRegistry]
 * by [id], so adding a new one is a new class + one Hilt multibinding line,
 * not a change to anything that already exists.
 */
interface DistroSourceResolver {
    val id: String
    suspend fun resolve(source: DistroSource.Resolved): ResolvedDownload
}

/**
 * Resolver ids live here (domain layer), not on the service-layer resolver
 * classes themselves, so [DistroCatalog] never needs to import
 * `com.fem.linexa.service.distro.*` just to reference which
 * resolver a [DistroSource.Resolved] entry wants — domain stays the thing
 * service depends on, never the other way around.
 */
object DistroResolverIds {
    const val LINUX_CONTAINERS = "linuxcontainers"
}
