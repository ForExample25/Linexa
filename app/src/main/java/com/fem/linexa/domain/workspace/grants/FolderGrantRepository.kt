package com.fem.linexa.domain.workspace.grants

import kotlinx.coroutines.flow.Flow

/** A workspace-scoped read of the persisted grant block and its ledger. */
data class GrantSnapshot(
    val workspaceId: String,
    val workspaceExists: Boolean,
    val grants: List<FolderGrant>,
    val usage: GrantLedger,
    val diagnostics: List<GrantCodecDiagnostic>
)

enum class GrantMutationCode {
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
    IMMUTABLE_IDENTITY,
    ENCODE_FAILED
}

sealed interface GrantMutationResult {
    data class Added(val grant: FolderGrant) : GrantMutationResult
    data class Updated(val grant: FolderGrant) : GrantMutationResult
    data class Removed(val grantId: String) : GrantMutationResult
    data class Rejected(
        val code: GrantMutationCode,
        val diagnostic: GrantCodecDiagnostic? = null
    ) : GrantMutationResult
    data object WorkspaceMissing : GrantMutationResult
    data object GrantMissing : GrantMutationResult
}

/**
 * Workspace-scoped persistence port for folder grants.
 *
 * Every method takes a `workspaceId`; no method accepts a raw URI, document id,
 * host path or display name from the UI. A grant id that belongs to another
 * workspace resolves as missing rather than being operated on.
 *
 * [add] additionally performs the **global** duplicate/overlap/provider-mix
 * check before persistence. Provider ancestry is supplied by the caller
 * because only the SAF adapter can query it: a candidate or peer without a
 * verified full chain is `OVERLAP_UNVERIFIABLE` and the add is rejected.
 */
interface FolderGrantRepository {

    fun observe(workspaceId: String): Flow<GrantSnapshot>

    suspend fun snapshot(workspaceId: String): GrantSnapshot

    suspend fun get(workspaceId: String, grantId: String): FolderGrant?

    /**
     * Every valid persisted grant across all workspaces. Used for the global
     * duplicate/overlap decision and reconciliation; a corrupt block is
     * excluded here and makes [add] fail closed with
     * `OVERLAP_UNVERIFIABLE`.
     */
    suspend fun allGrants(): List<FolderGrant>

    suspend fun add(
        workspaceId: String,
        grant: FolderGrant,
        candidateAncestry: ProviderAncestry,
        existingAncestries: Map<TreeIdentity, ProviderAncestry> = emptyMap()
    ): GrantMutationResult

    /**
     * Atomic read-modify-write of one grant inside its workspace. The
     * identity fields (`id`, tree URI/authority/document id, slug, creation
     * time) are immutable.
     */
    suspend fun update(
        workspaceId: String,
        grantId: String,
        transform: (FolderGrant) -> FolderGrant
    ): GrantMutationResult

    suspend fun remove(workspaceId: String, grantId: String): GrantMutationResult
}
