package com.fem.linexa.service.rootfs.integrity

import java.io.File
import kotlinx.serialization.Serializable

/**
 * RootFS integrity manifest v1.
 *
 * The manifest is a *declared* baseline, not a proof of arbitrary runtime
 * state. It records which parts of the tree Linexa is willing to verify, how
 * each path is owned, and the package-manager database fingerprint that makes
 * legitimate APT/DPKG changes distinguishable from tampering.
 *
 * Serialization is canonical: [RootfsManifestCodec] sorts every collection and
 * re-encodes the object, so two captures with the same inputs produce
 * byte-identical manifests. The manifest itself is protected by an anchor
 * stored outside the guest-visible rootfs (see [RootfsManifestStore]).
 */
@Serializable
data class RootfsManifest(
    val schema: String = SCHEMA,
    val schemaVersion: Int = SCHEMA_VERSION,
    val manifestId: String,
    val generationId: String,
    val workspaceId: String,
    val createdAt: String,
    val createdBy: String,
    val manifestAlgorithm: String = HASH_ALGORITHM,
    val distribution: DistributionIdentity,
    val provenance: ImageProvenance,
    val ownershipPolicy: OwnershipPolicy,
    val baseline: FilesystemBaseline,
    val validation: ValidationMetadata
) {
    fun canonicalized(): RootfsManifest = copy(
        ownershipPolicy = ownershipPolicy.canonicalized(),
        baseline = baseline.canonicalized(),
        validation = validation.canonicalized()
    )

    companion object {
        const val SCHEMA = "linexa.rootfs.manifest"
        const val SCHEMA_VERSION = 1
        const val HASH_ALGORITHM = "sha256"
        const val MANIFEST_FILE_NAME = "manifest.v1.json"
        const val ANCHOR_FILE_NAME = "manifest.v1.anchor.json"
    }
}

/** Distribution identity as declared by the image or detected by the probe. */
@Serializable
data class DistributionIdentity(
    val id: String,
    val name: String,
    val version: String? = null,
    val codename: String? = null,
    val architecture: String,
    val source: IdentitySource = IdentitySource.UNKNOWN
)

@Serializable
enum class IdentitySource {
    DECLARED,
    DETECTED,
    LEGACY_UNKNOWN,
    UNKNOWN
}

/** Where the installed bytes came from. */
@Serializable
data class ImageProvenance(
    val kind: ProvenanceKind = ProvenanceKind.UNKNOWN,
    val imageName: String? = null,
    val sourceDigest: String? = null,
    val sourceDigestAlgorithm: String? = null,
    val archiveSha256: String? = null,
    val note: String? = null
)

@Serializable
enum class ProvenanceKind {
    ARCHIVE_IMPORT,
    REMOTE_DOWNLOAD,
    LEGACY_CAPTURE,
    MANUAL_REBASELINE,
    UNKNOWN
}

/**
 * The ownership policy is part of the manifest so a verifier never has to
 * guess which files are allowed to change. It is versioned independently of
 * the manifest schema.
 */
@Serializable
data class OwnershipPolicy(
    val policyVersion: Int = POLICY_VERSION,
    val packageManager: PackageManagerKind = PackageManagerKind.DPKG,
    val linexaManagedPaths: List<String> = emptyList(),
    val closedManagedDirectories: List<String> = emptyList(),
    val userDataRoots: List<String> = emptyList(),
    val mutableRuntimeRoots: List<String> = emptyList(),
    val excludedRoots: List<String> = emptyList(),
    val criticalSystemPaths: List<String> = emptyList(),
    val maxHashedFileBytes: Long = DEFAULT_MAX_HASHED_FILE_BYTES,
    val maxManifestEntries: Int = DEFAULT_MAX_MANIFEST_ENTRIES,
    val compareOwnership: Boolean = false,
    val notes: List<String> = emptyList()
) {
    fun canonicalized(): OwnershipPolicy = copy(
        linexaManagedPaths = linexaManagedPaths.normalizedPaths(),
        closedManagedDirectories = closedManagedDirectories.normalizedPaths(),
        userDataRoots = userDataRoots.normalizedPaths(),
        mutableRuntimeRoots = mutableRuntimeRoots.normalizedPaths(),
        excludedRoots = excludedRoots.normalizedPaths(),
        criticalSystemPaths = criticalSystemPaths.normalizedPaths(),
        notes = notes.distinct().sorted()
    )

    companion object {
        const val POLICY_VERSION = 2
        const val DEFAULT_MAX_HASHED_FILE_BYTES = 64L * 1024L * 1024L
        const val DEFAULT_MAX_MANIFEST_ENTRIES = 50_000

        /**
         * The v2 policy for Debian/Ubuntu workspaces. Paths are guest-relative
         * and never start with `/`.
         *
         * `etc/resolv.conf` and `etc/hosts` are deliberately mutable: the
         * runtime's network provisioner owns both files and rewrites them on
         * start (device DNS changes, the workspace hostname block). Their
         * content cannot be a stable install-time baseline — hashing them made
         * every workspace report MODIFIED after its first start (*). They are still observed, so type and symlink-containment
         * checks keep running. Account files are Linexa managed because Linexa
         * is the only writer that must be verified; dpkg also owns the
         * original files, so Linexa ownership wins.
         */
        fun debianDefault(): OwnershipPolicy = OwnershipPolicy(
            packageManager = PackageManagerKind.DPKG,
            linexaManagedPaths = listOf(
                "etc/passwd",
                "etc/group",
                "etc/shadow",
                "etc/gshadow",
                "etc/hostname",
                "etc/profile.d/00-linexa-shell.sh",
                "etc/apt/apt.conf.d/99linexa-lock-wait"
            ),
            closedManagedDirectories = listOf("etc/linexa"),
            userDataRoots = listOf("home", "root"),
            mutableRuntimeRoots = listOf(
                "tmp",
                "run",
                "dev/shm",
                "var/tmp",
                "var/cache",
                "var/log",
                "var/lib/apt/lists",
                "var/lib/dpkg",
                "var/lib/systemd",
                "etc/resolv.conf",
                "etc/hosts",
                "etc/mtab",
                "etc/adjtime"
            ),
            excludedRoots = listOf(
                "proc",
                "sys",
                "dev",
                "lost+found",
                ".linexa"
            ),
            criticalSystemPaths = listOf(
                "bin/sh",
                "bin/bash",
                "usr/bin/env",
                "usr/bin/dpkg",
                "usr/bin/apt-get",
                "usr/bin/bash",
                "usr/bin/sudo"
            ),
            notes = listOf(
                "package-managed files are verified through the dpkg database, not by re-hashing every installed file",
                "user data is not hashed or compared",
                "mutable runtime roots are verified by type and symlink containment only"
            )
        )

        fun genericDefault(): OwnershipPolicy = debianDefault().copy(
            packageManager = PackageManagerKind.NONE,
            linexaManagedPaths = emptyList()
        )

        /**
         * the installer must not capture an APK-based rootfs
         * (Alpine) with the DPKG policy. Without a real `var/lib/dpkg` the
         * verifier can never load the package index and reports the whole
         * workspace INCOMPLETE, so the policy is selected from the rootfs
         * itself rather than from the distro label. DPKG-capable rootfs keep
         * the full Debian policy; everything else gets the generic policy
         * (package payloads are outside the baseline, `/etc` is still hashed).
         */
        fun forRootfs(rootfs: File): OwnershipPolicy =
            if (DpkgDatabaseInspector.hasDpkgDatabase(rootfs)) {
                debianDefault()
            } else {
                genericDefault()
            }
    }
}

@Serializable
enum class PackageManagerKind {
    DPKG,
    NONE
}

/** Installed filesystem baseline. */
@Serializable
data class FilesystemBaseline(
    val entries: List<ManifestEntry> = emptyList(),
    val exclusions: List<ExclusionRecord> = emptyList(),
    val packageDatabase: PackageDatabaseFingerprint? = null,
    val coverageComplete: Boolean = true,
    val coverageWarnings: List<String> = emptyList(),
    val entryCount: Int = 0,
    val totalHashedBytes: Long = 0L
) {
    fun canonicalized(): FilesystemBaseline = copy(
        entries = entries.sortedWith(compareBy({ it.path }, { it.category.name })),
        exclusions = exclusions.sortedWith(compareBy({ it.path }, { it.reason })),
        packageDatabase = packageDatabase?.canonicalized(),
        coverageWarnings = coverageWarnings.distinct().sorted(),
        entryCount = entries.size
    )
}

@Serializable
data class ManifestEntry(
    /** Guest-relative path, no leading slash, no `.`/`..` segments. */
    val path: String,
    val category: FileCategory,
    val type: EntryType,
    /** Octal string such as `0644`; null when the platform cannot report it. */
    val mode: String? = null,
    /** Host uid/gid. Recorded for forensics; compared only when the policy says so. */
    val uid: Int? = null,
    val gid: Int? = null,
    val size: Long? = null,
    val sha256: String? = null,
    /** Raw symlink target exactly as stored; never followed during capture. */
    val linkTarget: String? = null,
    /** Stable group label shared by hard-linked entries. */
    val hardLinkGroup: String? = null,
    val specialKind: SpecialFileKind? = null,
    val contentHashed: Boolean = false,
    val note: String? = null
)

@Serializable
enum class FileCategory {
    LINEXA_MANAGED,
    SYSTEM_BASELINE,
    PACKAGE_MANAGED,
    MUTABLE_RUNTIME,
    USER_DATA,
    EXCLUDED
}

@Serializable
enum class EntryType {
    FILE,
    DIRECTORY,
    SYMLINK,
    HARD_LINK,
    SPECIAL
}

@Serializable
enum class SpecialFileKind {
    FIFO,
    SOCKET,
    DEVICE,
    OTHER
}

@Serializable
data class ExclusionRecord(
    val path: String,
    val category: FileCategory,
    val reason: String
)

@Serializable
data class PackageDatabaseFingerprint(
    val manager: String,
    val statusSha256: String? = null,
    val statusSize: Long? = null,
    val packageCount: Int = 0,
    val installedPackageCount: Int = 0,
    val infoIndexSha256: String? = null,
    val listFileCount: Int = 0,
    val missingListFiles: Int = 0,
    val complete: Boolean = false,
    val statusStates: List<PackageStateCount> = emptyList()
) {
    fun canonicalized(): PackageDatabaseFingerprint = copy(
        statusStates = statusStates.sortedBy { it.state }
    )
}

@Serializable
data class PackageStateCount(
    val state: String,
    val count: Int
)

/** Static validation metadata. Verification results are never written here. */
@Serializable
data class ValidationMetadata(
    val policyVersion: Int = 1,
    val verificationLevels: List<String> = VERIFICATION_LEVELS,
    val packageDatabasePolicy: String = DEFAULT_PACKAGE_DATABASE_POLICY,
    val ownershipPolicySha256: String = "",
    val coverageComplete: Boolean = true,
    val notes: List<String> = emptyList()
) {
    fun canonicalized(): ValidationMetadata = copy(
        verificationLevels = verificationLevels.distinct().sorted(),
        notes = notes.distinct().sorted()
    )

    companion object {
        val VERIFICATION_LEVELS = listOf(
            "MANIFEST_MISSING",
            "MANIFEST_INVALID",
            "LEGACY_UNMANAGED",
            "VALID",
            "MODIFIED",
            "INCOMPLETE",
            "VERIFICATION_UNSUPPORTED"
        )
        const val DEFAULT_PACKAGE_DATABASE_POLICY =
            "package-database-change-is-informational; package-file-content-delegated-to-dpkg"
    }
}

/** Anchor written after the manifest. It binds the manifest bytes to the workspace/generation. */
@Serializable
data class ManifestAnchor(
    val schema: String = SCHEMA,
    val schemaVersion: Int = SCHEMA_VERSION,
    val workspaceId: String,
    val generationId: String,
    val manifestSha256: String,
    val manifestSize: Long,
    val createdAt: String
) {
    companion object {
        const val SCHEMA = "linexa.rootfs.manifest.anchor"
        const val SCHEMA_VERSION = 1
    }
}

internal fun List<String>.normalizedPaths(): List<String> =
    asSequence()
        .map { it.trim().trimStart('/').trimEnd('/') }
        .filter { it.isNotEmpty() }
        .distinct()
        .sorted()
        .toList()
