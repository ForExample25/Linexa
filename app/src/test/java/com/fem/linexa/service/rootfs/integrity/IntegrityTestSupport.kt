package com.fem.linexa.service.rootfs.integrity

import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions

internal fun writeGuestFile(rootfs: File, relative: String, content: String): File {
    val file = File(rootfs, relative)
    file.parentFile?.mkdirs()
    file.writeText(content)
    return file
}

internal fun testDistribution(): DistributionIdentity = DistributionIdentity(
    id = "debian",
    name = "Debian GNU/Linux",
    version = "12",
    codename = "bookworm",
    architecture = "arm64",
    source = IdentitySource.DETECTED
)

internal fun testProvenance(): ImageProvenance = ImageProvenance(
    kind = ProvenanceKind.ARCHIVE_IMPORT,
    imageName = "debian-12-arm64.tar.zst",
    sourceDigest = "a".repeat(64),
    sourceDigestAlgorithm = "sha256",
    archiveSha256 = "a".repeat(64)
)

internal fun genericPolicy(vararg managedPaths: String): OwnershipPolicy =
    OwnershipPolicy.genericDefault().copy(
        linexaManagedPaths = managedPaths.toList(),
        closedManagedDirectories = listOf("etc/linexa")
    )

internal fun setMode(file: File, mode: String) {
    Files.setPosixFilePermissions(file.toPath(), PosixFilePermissions.fromString(mode))
}

internal fun modeOf(file: File): String {
    val permissions: Set<PosixFilePermission> = Files.getPosixFilePermissions(file.toPath())
    return PosixFilePermissions.toString(permissions)
}

internal fun RootfsVerification.kinds(): Set<DifferenceKind> = differences.map { it.kind }.toSet()

internal fun RootfsVerification.paths(kind: DifferenceKind): List<String> =
    differences.filter { it.kind == kind }.mapNotNull { it.path }

internal fun RootfsIntegrityManager.captureTestRootfs(
    workspaceId: String,
    rootfs: File,
    policy: OwnershipPolicy = genericPolicy(),
    source: GenerationSource = GenerationSource.INSTALL
): RootfsIntegrityManager.CaptureResult = captureInstalled(
    workspaceId = workspaceId,
    rootfs = rootfs,
    distribution = testDistribution(),
    provenance = testProvenance(),
    source = source,
    policy = policy
)

internal fun RootfsIntegrityManager.verifyTestRootfs(
    workspaceId: String,
    rootfs: File
): RootfsVerification {
    val result = verify(workspaceId, rootfs)
    check(result is RootfsIntegrityVerifier.Result.Success) { "verification failed to run" }
    return result.verification
}
