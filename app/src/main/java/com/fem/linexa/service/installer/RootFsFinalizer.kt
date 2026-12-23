package com.fem.linexa.service.installer

import android.app.Application
import com.fem.linexa.R
import com.fem.linexa.core.i18n.linexaString
import com.fem.linexa.core.logging.Logger
import com.fem.linexa.domain.workspace.WorkspaceMetadata
import com.fem.linexa.domain.workspace.WorkspaceRepository
import com.fem.linexa.domain.workspace.WorkspaceStatus
import com.fem.linexa.service.rootfs.DeclaredHealthCheck
import com.fem.linexa.service.rootfs.profile.RootFsProfileResolver
import com.fem.linexa.service.runtime.WorkspaceFileManager
import com.fem.linexa.service.runtime.container.ContainerRuntime
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException

/**
 * Where a workspace's declared health check came from.
 *
 * The install paths carry the archive's own analysis descriptor; recovery has
 * to rediscover the declaration from disk because no analysis object survives
 * process death. [label] is used verbatim in failure diagnostics so a log or
 * UI message names the exact source that could not be read.
 */
enum class RootFsDeclarationSource(val label: String) {
    INSTALL_ANALYSIS("install analysis"),
    WORKSPACE_CONFIG("{workspace}/config.yaml"),
    ROOTFS_DOT_LINEXA("rootfs/.linexa.yaml"),
    ROOTFS_LINEXA("rootfs/linexa.yaml"),
    BUNDLED_PROFILE("bundled profile"),
    NONE("none")
}

/**
 * The health-check declaration governing one finalization.
 *
 * [Invalid] is not the same as [None]: a source existed but could not be
 * trusted. The finalizer fails closed on [Invalid] instead of treating it as
 * "no check declared", because an unreadable declaration is exactly the state
 * in which a health check must not be silently skipped.
 */
sealed interface RootFsDeclaration {
    data class Declared(
        val healthCheck: DeclaredHealthCheck?,
        val source: RootFsDeclarationSource
    ) : RootFsDeclaration

    data class Invalid(
        val source: RootFsDeclarationSource,
        val reason: String
    ) : RootFsDeclaration

    data object None : RootFsDeclaration
}

/**
 * What already proves the extracted tree can boot.
 *
 * The install paths run [RootfsRuntimeVerifier.verify] against the staging tree
 * before activation, so re-running a guest process during finalization would be
 * duplicate work. Recovery has no such evidence and must run
 * [RootfsRuntimeVerifier.verifyInstalled] against the live tree.
 */
sealed interface RootFsVerificationEvidence {
    data object InstallerSmokePassed : RootFsVerificationEvidence
    data object None : RootFsVerificationEvidence
}

/**
 * Everything the finalizer needs to decide whether a workspace may become
 * [WorkspaceStatus.Ready]. Built by the caller because only the caller knows the
 * governing analysis (install) or has to rediscover the declaration (recovery).
 */
data class RootFsVerificationPlan(
    val workspaceId: String,
    val requiredDirectories: List<String>,
    val shellCandidates: List<String>,
    val declaration: RootFsDeclaration,
    val evidence: RootFsVerificationEvidence,
    /** distro/version/arch/profile context appended to every diagnostic. */
    val context: String
) {
    companion object {
        /** The plan the three install callers build from their analysis. */
        fun forInstall(
            workspaceId: String,
            analysis: AnalyzeResult.Success
        ): RootFsVerificationPlan {
            // A parsed native declaration with no health check is still a
            // readable declaration (`Declared(null)`), not `None`: the finalizer
            // only needs the distinction to fail closed on `Invalid`.
            val declaration = analysis.descriptor.metadata?.let {
                RootFsDeclaration.Declared(it.healthCheck, RootFsDeclarationSource.INSTALL_ANALYSIS)
            } ?: RootFsDeclaration.None
            return RootFsVerificationPlan(
                workspaceId = workspaceId,
                requiredDirectories = analysis.requiredDirectories,
                shellCandidates = analysis.shellCandidates,
                declaration = declaration,
                evidence = RootFsVerificationEvidence.InstallerSmokePassed,
                context = "distro=${analysis.identity.distroName} version=${analysis.identity.version} " +
                    "arch=${analysis.identity.arch.label} profile=${analysis.profileId}"
            )
        }

        /** The plan startup recovery builds after rediscovering the declaration. */
        fun forRecovery(
            workspaceId: String,
            metadata: WorkspaceMetadata,
            declaration: RootFsDeclaration
        ): RootFsVerificationPlan = RootFsVerificationPlan(
            workspaceId = workspaceId,
            requiredDirectories = RootFsProfileResolver.GENERIC_PROFILE.layout.requiredDirectories.toList(),
            shellCandidates = RootFsProfileResolver.GENERIC_PROFILE.layout.shellCandidates,
            declaration = declaration,
            evidence = RootFsVerificationEvidence.None,
            context = "recovery distro=${metadata.distro.name} version=${metadata.distro.version} " +
                "arch=${metadata.distro.arch}"
        )
    }
}

/** The terminal outcome of one finalization attempt. */
sealed interface RootFsFinalizationResult {
    data class Ready(val workspaceId: String) : RootFsFinalizationResult

    /** Verification failed; the finalizer has made a best-effort `Broken` write. */
    data class Failed(val reason: String) : RootFsFinalizationResult

    /** The workspace row disappeared; nothing could be written. */
    data object WorkspaceMissing : RootFsFinalizationResult

    /** Another writer moved the row out of `Importing`/`Installed`; never overwritten. */
    data class StatusConflict(val current: WorkspaceStatus) : RootFsFinalizationResult
}

/**
 * The one gate between an installed RootFS and [WorkspaceStatus.Ready].
 *
 * All four production writers of `Ready` call this interface:
 * `InstallCoordinator`, `DownloadService`, `ImportService`, and
 * `InstallRecoveryManager`. It is an interface so those callers can use a
 * deterministic fake without constructing the PRoot stack.
 */
interface RootFsFinalizer {
    suspend fun finalize(
        plan: RootFsVerificationPlan,
        metadata: (WorkspaceMetadata) -> WorkspaceMetadata = { it }
    ): RootFsFinalizationResult
}

/**
 * Default [RootFsFinalizer].
 *
 * ## Contract
 *
 * - The row is read before any disk or guest work. A missing row is
 *   [RootFsFinalizationResult.WorkspaceMissing]; an already-`Ready` row is an
 *   idempotent [RootFsFinalizationResult.Ready] without re-running a check that
 *   may not be idempotent; any other status is a
 *   [RootFsFinalizationResult.StatusConflict] and is never overwritten.
 * - Structural checks run before any guest process: directory, required dirs,
 *   declared shell, at least one regular file, readable declaration.
 * - Recovery evidence (`None`) runs the post-activation boot proof before the
 *   declared health check, so a runtime that cannot start the guest is
 *   diagnosed as a runtime failure.
 * - A declared health check with no available [ContainerRuntime] fails closed
 *   with the exact approved copy. It is never silently skipped.
 * - The success transform re-checks the status inside the atomic `mutate` and
 *   writes `Ready` plus the caller's metadata in one row write.
 * - Failures write `Broken` through the same atomic primitive and never
 *   overwrite `Ready`, `Deleting`, or `Repairing` rows.
 */
@Singleton
class DefaultRootFsFinalizer @Inject constructor(
    private val repository: WorkspaceRepository,
    private val fileManager: WorkspaceFileManager,
    private val runtimeVerifier: RootfsRuntimeVerifier,
    /**
     * Nullable only for the same reason [InstallCoordinator] used to be: JVM
     * tests and a graph without a runtime must still compile. Production Hilt
     * injects [com.fem.linexa.service.runtime.container.PRootContainerRuntime];
     * `null` is the exact I7 fail-closed case, never a silent success.
     */
    private val containerRuntime: ContainerRuntime?,
    private val application: Application
) : RootFsFinalizer {

    override suspend fun finalize(
        plan: RootFsVerificationPlan,
        metadata: (WorkspaceMetadata) -> WorkspaceMetadata
    ): RootFsFinalizationResult {
        val current = repository.getById(plan.workspaceId)
            ?: return RootFsFinalizationResult.WorkspaceMissing
        when (current.status) {
            is WorkspaceStatus.Ready -> return RootFsFinalizationResult.Ready(plan.workspaceId)
            is WorkspaceStatus.Importing,
            is WorkspaceStatus.Installed -> Unit
            else -> return RootFsFinalizationResult.StatusConflict(current.status)
        }

        val failure = verify(plan)
        if (failure != null) {
            Logger.w(TAG, "finalization failed for ${plan.workspaceId}: $failure")
            persistBroken(plan.workspaceId, failure)
            return RootFsFinalizationResult.Failed(failure)
        }

        val persisted = try {
            repository.mutate(plan.workspaceId) { row ->
                when (row.status) {
                    is WorkspaceStatus.Ready -> row
                    is WorkspaceStatus.Importing,
                    is WorkspaceStatus.Installed ->
                        applyMetadata(row, metadata).copy(status = WorkspaceStatus.Ready)
                    else -> row
                }
            }
        } catch (e: MetadataTransformException) {
            // A caller bug must not be disguised as a persistence failure: the
            // existing caller catch owns the failure path, and no Ready write
            // happened because `mutate` writes only after the transform returns.
            throw e.cause ?: e
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logger.e(TAG, "could not persist Ready for ${plan.workspaceId}", e)
            val copy = persistFailureCopy()
            persistBroken(plan.workspaceId, copy)
            return RootFsFinalizationResult.Failed(copy)
        } ?: return RootFsFinalizationResult.WorkspaceMissing

        return if (persisted.status is WorkspaceStatus.Ready) {
            Logger.i(TAG, "workspace ${plan.workspaceId} finalized Ready (${plan.context})")
            RootFsFinalizationResult.Ready(plan.workspaceId)
        } else {
            // A concurrent writer moved the row between the pre-read and the
            // mutate. The transform deliberately preserved that status.
            RootFsFinalizationResult.StatusConflict(persisted.status)
        }
    }

    /**
     * Applies the caller's metadata transform and wraps any throw so
     * [finalize] can distinguish "the caller's lambda failed" from "the row
     * write failed". The wrapper is never persisted; `mutate` only writes after
     * the transform returns.
     */
    private fun applyMetadata(
        row: WorkspaceMetadata,
        metadata: (WorkspaceMetadata) -> WorkspaceMetadata
    ): WorkspaceMetadata = try {
        metadata(row)
    } catch (e: Throwable) {
        throw MetadataTransformException(e)
    }

    /**
     * Fixed verification order. Returns a human-readable failure reason, or
     * null when the tree is verified.
     */
    private suspend fun verify(plan: RootFsVerificationPlan): String? {
        val context = plan.context
        val rootfs = fileManager.getRootfsPath(plan.workspaceId)
        if (!rootfs.isDirectory) {
            return "Extracted rootfs is missing ($context)"
        }
        val missing = plan.requiredDirectories.filter { !File(rootfs, it).exists() }
        if (missing.isNotEmpty()) {
            return "Extracted rootfs is missing essential dirs: " +
                "${missing.joinToString(", ")} ($context)"
        }
        if (plan.shellCandidates.isNotEmpty() &&
            plan.shellCandidates.none { File(rootfs, it.removePrefix("/")).exists() }
        ) {
            return "Extracted rootfs has no declared shell " +
                "(looked for ${plan.shellCandidates.joinToString(", ") { "/${it.removePrefix("/")}" }}) " +
                "($context)"
        }
        if (!fileManager.hasAnyRegularFile(plan.workspaceId)) {
            return "Extracted rootfs is empty ($context)"
        }

        when (val declaration = plan.declaration) {
            is RootFsDeclaration.Invalid -> {
                return "RootFS metadata could not be read (${declaration.source.label}): " +
                    "${declaration.reason} ($context)"
            }
            RootFsDeclaration.None -> Unit
            is RootFsDeclaration.Declared -> Unit
        }

        if (plan.evidence is RootFsVerificationEvidence.None) {
            val proof = try {
                runtimeVerifier.verifyInstalled(rootfs, plan.workspaceId, plan.shellCandidates)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Logger.e(TAG, "runtime boot proof threw for ${plan.workspaceId}", e)
                "the runtime verifier threw: ${e.message}"
            }
            if (proof != null) {
                return "Rootfs runtime proof failed: $proof ($context)"
            }
        }

        val healthCheck = (plan.declaration as? RootFsDeclaration.Declared)?.healthCheck
            ?: return null
        val runtime = containerRuntime ?: return runtimeUnavailableCopy()

        val rootfsPath = rootfs.absolutePath
        Logger.i(
            TAG,
            "running declared health check for ${plan.workspaceId}: " +
                "'${healthCheck.command}' ($context)"
        )
        val result = try {
            runtime.exec(plan.workspaceId, rootfsPath, healthCheck.command)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logger.e(TAG, "health check exec threw for ${plan.workspaceId}", e)
            return "Post-install health check could not run '${healthCheck.command}': " +
                "${e.message} ($context)"
        }
        if (result.exitCode != 0) {
            val tail = result.output.trim().takeLast(400).ifBlank { "<no output>" }
            Logger.w(
                TAG,
                "health check FAILED for ${plan.workspaceId}: cmd='${healthCheck.command}' " +
                    "exit=${result.exitCode} output=$tail ($context)"
            )
            return "Post-install health check failed (exit ${result.exitCode}): " +
                "'${healthCheck.command}' — $tail ($context)"
        }
        Logger.i(TAG, "health check passed for ${plan.workspaceId} ($context)")
        return null
    }

    /**
     * Best-effort `Broken` write for a failure. It never overwrites `Ready` or
     * a busy status, and it reports a missing row explicitly instead of letting
     * a silent no-op look like a successful failure record.
     */
    private suspend fun persistBroken(workspaceId: String, reason: String) {
        try {
            val written = repository.mutate(workspaceId) { row ->
                when (row.status) {
                    is WorkspaceStatus.Importing,
                    is WorkspaceStatus.Installed -> row.copy(status = WorkspaceStatus.Broken(reason))
                    else -> row
                }
            }
            if (written == null) {
                Logger.w(TAG, "cannot record Broken for $workspaceId: workspace row is missing")
            } else if (written.status !is WorkspaceStatus.Broken) {
                Logger.w(
                    TAG,
                    "not overwriting ${written.status} with Broken for $workspaceId"
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logger.e(TAG, "could not record Broken for $workspaceId", e)
        }
    }

    private fun runtimeUnavailableCopy(): String = runCatching {
        application.linexaString(R.string.rootfs_verify_runtime_unavailable)
    }.getOrDefault(ENGLISH_RUNTIME_UNAVAILABLE)

    private fun persistFailureCopy(): String = runCatching {
        application.linexaString(R.string.operation_error_workspace_persist_failed)
    }.getOrDefault(ENGLISH_PERSIST_FAILURE)

    /**
     * Marker for "the caller's metadata lambda threw". `mutate` writes only
     * after the transform returns, so throwing this leaves the row untouched.
     */
    private class MetadataTransformException(cause: Throwable) : Exception(cause)

    companion object {
        private const val TAG = "RootFsFinalizer"

        /** Must match `values/strings.xml` exactly; the JVM copy test enforces it. */
        internal const val ENGLISH_RUNTIME_UNAVAILABLE =
            "Declared health check could not run: the container runtime is unavailable. " +
                "The workspace was not marked Ready. Restart Linexa and retry the install."

        private const val ENGLISH_PERSIST_FAILURE = "Workspace record could not be persisted"
    }
}
