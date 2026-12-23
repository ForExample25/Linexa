package com.fem.linexa.service.rootfs.integrity

import com.fem.linexa.service.runtime.WorkspaceFileManager
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * the narrow path port the recovery service needs.
 *
 * It exists so the service's decision logic is JVM-testable without Android's
 * `WorkspaceFileManager`, and so the production implementation is the same
 * path authority the rest of the app uses. Implementations must not create a
 * workspace or rootfs directory as a side effect of a lookup.
 */
interface DpkgRecoveryWorkspacePaths {
    fun workspaceBase(workspaceId: String): File?
    fun rootfs(workspaceId: String): File?
    fun listWorkspaceIds(): List<String>
}

@Singleton
class FileManagerDpkgRecoveryWorkspacePaths @Inject constructor(
    private val fileManager: WorkspaceFileManager
) : DpkgRecoveryWorkspacePaths {

    override fun workspaceBase(workspaceId: String): File? =
        if (RootfsManifestCodec.isSafeWorkspaceId(workspaceId)) {
            fileManager.getWorkspaceBasePath(workspaceId)
        } else {
            null
        }

    override fun rootfs(workspaceId: String): File? =
        if (RootfsManifestCodec.isSafeWorkspaceId(workspaceId)) {
            fileManager.getRootfsPath(workspaceId)
        } else {
            null
        }

    override fun listWorkspaceIds(): List<String> = fileManager.listWorkspaceIds()
}
