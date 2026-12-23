package com.fem.linexa.service.installer

import com.fem.linexa.core.logging.Logger
import com.fem.linexa.domain.workspace.WorkspaceMetadata
import com.fem.linexa.service.distro.DownloadService
import com.fem.linexa.service.rootfs.BundledRootfsMetadataProvider
import com.fem.linexa.service.rootfs.RootFsInspector
import com.fem.linexa.service.rootfs.RootFsMetadataFile
import com.fem.linexa.service.runtime.WorkspaceFileManager
import com.fem.linexa.service.workspaceconfig.WorkspaceConfigParser
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Rediscovering a workspace's health-check declaration after process death.
 *
 * The install paths never use this class: they build their plan from the
 * archive's own analysis descriptor, which is the exact declaration the
 * install consumed. Recovery has no analysis object, so it follows this fixed
 * priority:
 *
 * 1. `{workspace}/config.yaml` — the verbatim winning native metadata file the
 *    installer promoted after activation;
 * 2. `rootfs/.linexa.yaml` — an archive-carried declaration retained by
 *    extraction;
 * 3. `rootfs/linexa.yaml` — the older native spelling;
 * 4. the bundled profile for the row's distro/version;
 * 5. none.
 *
 * ## Deliberately not read: `rootfs/config.yaml`
 *
 * On an installed system that path is an ordinary guest file. The installer
 * treats a root-level `config.yaml` as a declaration only while scanning an
 * archive; reading it later could execute arbitrary guest data as a health
 * check. The cost of that safety rule is documented in the implementation plan:
 * an install killed after activation but before config promotion, whose only
 * declaration was a root-level `config.yaml`, falls back to the boot proof and
 * the bundled profile instead of rediscovering that check.
 *
 * ## Failure semantics
 *
 * A missing candidate is skipped. A candidate that exists but is not a regular
 * file, exceeds [WorkspaceConfigParser.MAX_CONFIG_BYTES], cannot be read, or
 * fails metadata validation is [RootFsDeclaration.Invalid] — never `None`.
 * Failing closed is deliberate: an unreadable declaration is worse than no
 * declaration because it silently removes the check that would have blocked
 * `Ready`.
 */
@Singleton
class RootFsDeclarationResolver @Inject constructor(
    private val fileManager: WorkspaceFileManager,
    private val inspector: RootFsInspector,
    private val bundledProfiles: BundledRootfsMetadataProvider
) {

    fun resolve(metadata: WorkspaceMetadata): RootFsDeclaration {
        readCandidate(
            file = fileManager.getWorkspaceConfigPath(metadata.id),
            source = RootFsDeclarationSource.WORKSPACE_CONFIG
        )?.let { return it }

        val rootfs = fileManager.getRootfsPath(metadata.id)
        readCandidate(
            file = File(rootfs, RootFsMetadataFile.NATIVE_DOT.fileName),
            source = RootFsDeclarationSource.ROOTFS_DOT_LINEXA
        )?.let { return it }
        readCandidate(
            file = File(rootfs, RootFsMetadataFile.NATIVE.fileName),
            source = RootFsDeclarationSource.ROOTFS_LINEXA
        )?.let { return it }

        return bundledDeclaration(metadata, rootfs)
    }

    private fun bundledDeclaration(
        metadata: WorkspaceMetadata,
        rootfs: File
    ): RootFsDeclaration {
        val distroId = metadata.attributes[DownloadService.ATTR_DISTRO_ID]
            ?.takeIf { it.isNotBlank() }
            ?: RootFsIdentityReader.catalogDistroId(rootfs)
            ?: return RootFsDeclaration.None
        val bytes = bundledProfiles.forDistro(distroId, metadata.distro.version)
            ?: return RootFsDeclaration.None
        return parse(bytes, RootFsDeclarationSource.BUNDLED_PROFILE)
    }

    /**
     * Returns null only when no entry exists at [file]. Every other outcome is
     * a declaration (valid or invalid).
     */
    private fun readCandidate(
        file: File,
        source: RootFsDeclarationSource
    ): RootFsDeclaration? {
        val path = file.toPath()
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return null

        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
            return RootFsDeclaration.Invalid(source, "not a regular file")
        }
        val size = try {
            Files.size(path)
        } catch (e: Exception) {
            return RootFsDeclaration.Invalid(source, "could not read size: ${e.message}")
        }
        if (size > WorkspaceConfigParser.MAX_CONFIG_BYTES) {
            return RootFsDeclaration.Invalid(
                source,
                "file exceeds ${WorkspaceConfigParser.MAX_CONFIG_BYTES} bytes ($size)"
            )
        }
        val bytes = try {
            file.readBytes()
        } catch (e: Exception) {
            return RootFsDeclaration.Invalid(source, "could not read: ${e.message}")
        }
        return parse(bytes, source)
    }

    private fun parse(bytes: ByteArray, source: RootFsDeclarationSource): RootFsDeclaration =
        when (val result = inspector.inspectFile(RootFsMetadataFile.NATIVE_DOT, bytes)) {
            is RootFsInspector.Result.Invalid ->
                RootFsDeclaration.Invalid(source, result.reason)

            is RootFsInspector.Result.Success -> {
                // A successfully parsed file that declares no metadata block is
                // still a readable declaration: it simply declares no check.
                Logger.i(
                    TAG,
                    "declaration from ${source.label}: " +
                        (result.descriptor.metadata?.healthCheck?.command?.let { "health check '$it'" }
                            ?: "no health check")
                )
                RootFsDeclaration.Declared(
                    healthCheck = result.descriptor.metadata?.healthCheck,
                    source = source
                )
            }
        }

    companion object {
        private const val TAG = "RootFsDeclaration"
    }
}
