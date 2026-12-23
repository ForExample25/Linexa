package com.fem.linexa.domain.workspace.grants

import com.fem.linexa.domain.workspace.WorkspaceRepository
import java.nio.charset.StandardCharsets
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.first

/** Stable, path-free codes for the SAF grant lifecycle. */
enum class GrantLifecycleCode {
    INVALID_TREE_URI,
    PERMISSION_DENIED,
    PERMISSION_PERSIST_FAILED,
    PERMISSION_RELEASE_FAILED,
    PROVIDER_UNAVAILABLE,
    WORKSPACE_MISSING,
    GRANT_MISSING,
    INVALID_GRANT,
    INVALID_STORED_GRANTS,
    GRANT_LIMIT_REACHED,
    DUPLICATE_GRANT_ID,
    DUPLICATE_GUEST_SLUG,
    TREE_DUPLICATE,
    TREE_OVERLAP,
    OVERLAP_UNVERIFIABLE,
    PROVIDER_MIX_UNSUPPORTED,
    ENCODE_FAILED
}

sealed interface GrantLifecycleResult {
    data class Added(val grant: FolderGrant) : GrantLifecycleResult
    data class Revoked(val grant: FolderGrant) : GrantLifecycleResult
    data class Removed(val grantId: String) : GrantLifecycleResult
    data class Rejected(val code: GrantLifecycleCode) : GrantLifecycleResult
}

/** Read/write persisted-permission state for one picked tree. */
enum class GrantPermissionState {
    GRANTED,
    DENIED,
    PERSIST_FAILED,
    PROVIDER_UNAVAILABLE,
    MALFORMED_URI
}

/**
 * The Android persisted-permission boundary.
 *
 * [acquire] must persist **both** read and write for the exact tree URI and
 * verify the persisted grant before returning [GrantPermissionState.GRANTED].
 * A transient grant is not enough: the app may be killed before the next use.
 */
interface GrantPermissionGateway {
    suspend fun acquire(identity: TreeIdentity, treeUri: String): GrantPermissionState

    suspend fun verify(treeUri: String): GrantPermissionState

    /** @return true when no read+write persisted grant remains for the URI. */
    suspend fun release(treeUri: String): Boolean
}

/** Whether a provider package is installed and enabled. */
fun interface ProviderAvailability {
    suspend fun isAvailable(authority: String): Boolean
}

/** Provider-reported name for a tree, used for display only. */
fun interface GrantDisplayNameSource {
    suspend fun displayName(identity: TreeIdentity): String?
}

fun interface GrantClock {
    fun nowEpochMs(): Long
}

fun interface GrantIdSource {
    fun newId(): String
}

@Singleton
class SystemGrantClock @Inject constructor() : GrantClock {
    override fun nowEpochMs(): Long = System.currentTimeMillis()
}

@Singleton
class UuidGrantIdSource @Inject constructor() : GrantIdSource {
    override fun newId(): String = UUID.randomUUID().toString()
}

/**
 * Turns a provider name or a document-id suffix into a name that passes
 * [FolderGrantValidator].
 *
 * This is display-only: the result is never used as a path, identity or key.
 */
object GrantDisplayName {

    private const val FALLBACK = "Shared folder"

    fun sanitize(raw: String?, fallback: String): String {
        val cleaned = clean(raw) ?: clean(fallback) ?: FALLBACK
        return truncateUtf8(cleaned)
    }

    fun fallbackFor(identity: TreeIdentity): String {
        val suffix = identity.documentId.substringAfterLast('/').substringAfterLast(':')
        return suffix.ifBlank { identity.documentId }
    }

    private fun clean(value: String?): String? {
        if (value == null) return null
        val replaced = buildString(value.length) {
            value.forEach { char ->
                append(if (char.isISOControl() || char == '/' || char == '\\') '_' else char)
            }
        }
        val trimmed = replaced.trim()
        if (trimmed.isEmpty() || trimmed == "." || trimmed == "..") return null
        return trimmed
    }

    private fun truncateUtf8(value: String): String {
        if (value.toByteArray(StandardCharsets.UTF_8).size <= GrantLimits.MAX_DISPLAY_NAME_BYTES) {
            return value
        }
        val out = StringBuilder(value.length)
        var bytes = 0
        var index = 0
        while (index < value.length) {
            val codePoint = value.codePointAt(index)
            val piece = String(Character.toChars(codePoint))
            val size = piece.toByteArray(StandardCharsets.UTF_8).size
            if (bytes + size > GrantLimits.MAX_DISPLAY_NAME_BYTES) break
            out.append(piece)
            bytes += size
            index += Character.charCount(codePoint)
        }
        return out.toString().trim().ifEmpty { FALLBACK }
    }
}

/** What one reconciliation pass changed. */
data class GrantReconcileReport(
    val checked: Int = 0,
    val restored: Int = 0,
    val permissionLost: Int = 0,
    val providerUnavailable: Int = 0,
    val unchanged: Int = 0,
    val corruptBlocks: Int = 0
)

/**
 * The SAF grant lifecycle, with Android behind ports.
 *
 * Scope is deliberately narrow (Stage 2):
 *
 *  - add a grant from an already-picked tree URI;
 *  - acquire and verify persisted read+write permission;
 *  - resolve the candidate and peer ancestries before the repository's global
 *    overlap decision;
 *  - reconcile persisted grants with Android's permission state;
 *  - revoke/remove and release the persisted permission.
 *
 * It does **not** mirror files, bind PRoot mounts, pull, push, resolve
 * conflicts or render UI. A successfully added grant stays [GrantState.PENDING]
 * until a later stage verifies it.
 */
@Singleton
class FolderGrantCoordinator @Inject constructor(
    private val workspaces: WorkspaceRepository,
    private val grants: FolderGrantRepository,
    private val permissions: GrantPermissionGateway,
    private val ancestry: ProviderAncestrySource,
    private val displayNames: GrantDisplayNameSource,
    private val clock: GrantClock,
    private val ids: GrantIdSource
) {

    /**
     * Adds the tree the user picked.
     *
     * Duplicate identity is checked **before** acquiring permission: releasing
     * the persisted grant for an already-bound tree would revoke the existing
     * grant's access. For every later failure the newly acquired permission is
     * released, because no grant references that tree.
     */
    suspend fun add(workspaceId: String, treeUri: String): GrantLifecycleResult {
        val parsed = when (val result = TreeUriParser.parse(treeUri)) {
            is TreeUriParseResult.Valid -> result
            is TreeUriParseResult.Invalid -> return rejected(GrantLifecycleCode.INVALID_TREE_URI)
        }
        val identity = parsed.identity
        val canonicalUri = parsed.canonicalUri

        val existing = grants.allGrants()
        if (existing.any { it.identity == identity }) {
            return rejected(GrantLifecycleCode.TREE_DUPLICATE)
        }

        when (permissions.acquire(identity, canonicalUri)) {
            GrantPermissionState.GRANTED -> Unit
            GrantPermissionState.DENIED -> return rejected(GrantLifecycleCode.PERMISSION_DENIED)
            GrantPermissionState.PERSIST_FAILED ->
                return rejected(GrantLifecycleCode.PERMISSION_PERSIST_FAILED)
            GrantPermissionState.PROVIDER_UNAVAILABLE ->
                return rejected(GrantLifecycleCode.PROVIDER_UNAVAILABLE)
            GrantPermissionState.MALFORMED_URI ->
                return rejected(GrantLifecycleCode.INVALID_TREE_URI)
        }

        val candidateAncestry = readAncestry(identity)
        if (candidateAncestry is ProviderAncestry.Unverifiable) {
            permissions.release(canonicalUri)
            return rejected(GrantLifecycleCode.OVERLAP_UNVERIFIABLE)
        }

        val peerAncestries = existing.associate { peer ->
            peer.identity to readAncestry(peer.identity)
        }

        val id = ids.newId()
        val now = clock.nowEpochMs()
        val grant = FolderGrant(
            id = id,
            treeUri = canonicalUri,
            treeAuthority = identity.authority,
            treeDocumentId = identity.documentId,
            displayName = GrantDisplayName.sanitize(
                raw = displayNames.displayName(identity),
                fallback = GrantDisplayName.fallbackFor(identity)
            ),
            guestSlug = guestSlug(id),
            createdAtEpochMs = now,
            lastVerifiedAtEpochMs = now,
            state = GrantState.PENDING
        )

        return when (val result = grants.add(workspaceId, grant, candidateAncestry, peerAncestries)) {
            is GrantMutationResult.Added -> GrantLifecycleResult.Added(result.grant)
            is GrantMutationResult.Rejected -> {
                permissions.release(canonicalUri)
                rejected(result.code.toLifecycleCode())
            }
            GrantMutationResult.WorkspaceMissing -> {
                permissions.release(canonicalUri)
                rejected(GrantLifecycleCode.WORKSPACE_MISSING)
            }
            is GrantMutationResult.Updated,
            is GrantMutationResult.Removed,
            GrantMutationResult.GrantMissing -> {
                permissions.release(canonicalUri)
                rejected(GrantLifecycleCode.GRANT_MISSING)
            }
        }
    }

    suspend fun reconcileAll(): GrantReconcileReport {
        val rows = workspaces.observeAll().first()
        return reconcile(rows.map { it.id })
    }

    suspend fun reconcile(workspaceId: String): GrantReconcileReport =
        reconcile(listOf(workspaceId))

    /**
     * Drops the Android permission, then marks the record [GrantState.REVOKED].
     * The record is retained until [remove] so no other workspace can bind the
     * same tree, and so the user can still Remove/Reconnect it.
     */
    suspend fun revoke(workspaceId: String, grantId: String): GrantLifecycleResult {
        val grant = grants.get(workspaceId, grantId)
            ?: return rejected(GrantLifecycleCode.GRANT_MISSING)

        if (!permissions.release(grant.treeUri)) {
            return rejected(GrantLifecycleCode.PERMISSION_RELEASE_FAILED)
        }

        return when (
            val result = grants.update(workspaceId, grantId) {
                it.copy(state = GrantState.REVOKED, lastErrorCode = null)
            }
        ) {
            is GrantMutationResult.Updated -> GrantLifecycleResult.Revoked(result.grant)
            is GrantMutationResult.Rejected -> rejected(result.code.toLifecycleCode())
            GrantMutationResult.GrantMissing -> rejected(GrantLifecycleCode.GRANT_MISSING)
            GrantMutationResult.WorkspaceMissing -> rejected(GrantLifecycleCode.WORKSPACE_MISSING)
            is GrantMutationResult.Added,
            is GrantMutationResult.Removed -> rejected(GrantLifecycleCode.GRANT_MISSING)
        }
    }

    /**
     * Removes the record and releases the permission. The release happens first
     * so a database failure cannot leave a live permission pointing at a tree
     * whose record the user wants gone; reconciliation can still mark the
     * retained record REVOKED.
     */
    suspend fun remove(workspaceId: String, grantId: String): GrantLifecycleResult {
        val grant = grants.get(workspaceId, grantId)
            ?: return rejected(GrantLifecycleCode.GRANT_MISSING)

        permissions.release(grant.treeUri)

        return when (val result = grants.remove(workspaceId, grantId)) {
            is GrantMutationResult.Removed -> GrantLifecycleResult.Removed(result.grantId)
            is GrantMutationResult.Rejected -> rejected(result.code.toLifecycleCode())
            GrantMutationResult.GrantMissing -> rejected(GrantLifecycleCode.GRANT_MISSING)
            GrantMutationResult.WorkspaceMissing -> rejected(GrantLifecycleCode.WORKSPACE_MISSING)
            is GrantMutationResult.Added,
            is GrantMutationResult.Updated -> rejected(GrantLifecycleCode.GRANT_MISSING)
        }
    }

    private suspend fun reconcile(workspaceIds: List<String>): GrantReconcileReport {
        var report = GrantReconcileReport()
        for (workspaceId in workspaceIds) {
            val snapshot = grants.snapshot(workspaceId)
            if (snapshot.diagnostics.isNotEmpty()) {
                report = report.copy(corruptBlocks = report.corruptBlocks + 1)
                continue
            }
            for (grant in snapshot.grants) {
                report = report.copy(checked = report.checked + 1)
                report = when (permissions.verify(grant.treeUri)) {
                    GrantPermissionState.GRANTED ->
                        if (grant.state == GrantState.REVOKED ||
                            grant.state == GrantState.UNAVAILABLE
                        ) {
                            if (persistState(workspaceId, grant, GrantState.PENDING, null)) {
                                report.copy(restored = report.restored + 1)
                            } else {
                                report.copy(unchanged = report.unchanged + 1)
                            }
                        } else {
                            report.copy(unchanged = report.unchanged + 1)
                        }

                    GrantPermissionState.DENIED,
                    GrantPermissionState.MALFORMED_URI,
                    GrantPermissionState.PERSIST_FAILED ->
                        if (grant.state == GrantState.QUARANTINED ||
                            grant.state == GrantState.REVOKED
                        ) {
                            report.copy(unchanged = report.unchanged + 1)
                        } else if (
                            persistState(workspaceId, grant, GrantState.REVOKED, "PERMISSION_LOST")
                        ) {
                            report.copy(permissionLost = report.permissionLost + 1)
                        } else {
                            report.copy(unchanged = report.unchanged + 1)
                        }

                    GrantPermissionState.PROVIDER_UNAVAILABLE ->
                        if (grant.state == GrantState.QUARANTINED ||
                            grant.state == GrantState.UNAVAILABLE
                        ) {
                            report.copy(unchanged = report.unchanged + 1)
                        } else if (
                            persistState(
                                workspaceId,
                                grant,
                                GrantState.UNAVAILABLE,
                                "PROVIDER_UNAVAILABLE"
                            )
                        ) {
                            report.copy(providerUnavailable = report.providerUnavailable + 1)
                        } else {
                            report.copy(unchanged = report.unchanged + 1)
                        }
                }
            }
        }
        return report
    }

    private suspend fun persistState(
        workspaceId: String,
        grant: FolderGrant,
        state: GrantState,
        errorCode: String?
    ): Boolean {
        val result = grants.update(workspaceId, grant.id) {
            it.copy(
                state = state,
                lastErrorCode = errorCode,
                lastVerifiedAtEpochMs = clock.nowEpochMs()
            )
        }
        return result is GrantMutationResult.Updated
    }

    private suspend fun readAncestry(identity: TreeIdentity): ProviderAncestry =
        runCatching { ancestry.read(identity) }
            .getOrElse { ProviderAncestry.Unverifiable(AncestryFailureCode.QUERY_FAILED) }

    private fun guestSlug(grantId: String): String =
        "grant-" + grantId.filter { it.isLetterOrDigit() }.take(8).lowercase()

    private fun rejected(code: GrantLifecycleCode) = GrantLifecycleResult.Rejected(code)

    private fun GrantMutationCode.toLifecycleCode(): GrantLifecycleCode = when (this) {
        GrantMutationCode.WORKSPACE_MISSING -> GrantLifecycleCode.WORKSPACE_MISSING
        GrantMutationCode.GRANT_MISSING -> GrantLifecycleCode.GRANT_MISSING
        GrantMutationCode.INVALID_GRANT -> GrantLifecycleCode.INVALID_GRANT
        GrantMutationCode.INVALID_STORED_GRANTS -> GrantLifecycleCode.INVALID_STORED_GRANTS
        GrantMutationCode.GRANT_LIMIT_REACHED -> GrantLifecycleCode.GRANT_LIMIT_REACHED
        GrantMutationCode.DUPLICATE_GRANT_ID -> GrantLifecycleCode.DUPLICATE_GRANT_ID
        GrantMutationCode.DUPLICATE_GUEST_SLUG -> GrantLifecycleCode.DUPLICATE_GUEST_SLUG
        GrantMutationCode.TREE_DUPLICATE -> GrantLifecycleCode.TREE_DUPLICATE
        GrantMutationCode.TREE_OVERLAP -> GrantLifecycleCode.TREE_OVERLAP
        GrantMutationCode.OVERLAP_UNVERIFIABLE -> GrantLifecycleCode.OVERLAP_UNVERIFIABLE
        GrantMutationCode.PROVIDER_MIX_UNSUPPORTED -> GrantLifecycleCode.PROVIDER_MIX_UNSUPPORTED
        GrantMutationCode.IMMUTABLE_IDENTITY -> GrantLifecycleCode.INVALID_GRANT
        GrantMutationCode.ENCODE_FAILED -> GrantLifecycleCode.ENCODE_FAILED
    }
}
