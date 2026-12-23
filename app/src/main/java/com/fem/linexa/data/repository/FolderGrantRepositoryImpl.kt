package com.fem.linexa.data.repository

import com.fem.linexa.domain.workspace.ReservedAttributeUpdate
import com.fem.linexa.domain.workspace.WorkspaceMetadata
import com.fem.linexa.domain.workspace.WorkspaceRepository
import com.fem.linexa.domain.workspace.grants.FolderGrant
import com.fem.linexa.domain.workspace.grants.FolderGrantCodec
import com.fem.linexa.domain.workspace.grants.FolderGrantLedger
import com.fem.linexa.domain.workspace.grants.FolderGrantRepository
import com.fem.linexa.domain.workspace.grants.FolderGrantValidator
import com.fem.linexa.domain.workspace.grants.GrantEncodeResult
import com.fem.linexa.domain.workspace.grants.GrantLedger
import com.fem.linexa.domain.workspace.grants.GrantLimits
import com.fem.linexa.domain.workspace.grants.GrantMutationCode
import com.fem.linexa.domain.workspace.grants.GrantMutationResult
import com.fem.linexa.domain.workspace.grants.GrantOverlapPolicy
import com.fem.linexa.domain.workspace.grants.GrantSnapshot
import com.fem.linexa.domain.workspace.grants.GrantValidationResult
import com.fem.linexa.domain.workspace.grants.OverlapCode
import com.fem.linexa.domain.workspace.grants.OverlapDecision
import com.fem.linexa.domain.workspace.grants.OverlapPeer
import com.fem.linexa.domain.workspace.grants.ProviderAncestry
import com.fem.linexa.domain.workspace.grants.ProviderAuthoritySource
import com.fem.linexa.domain.workspace.grants.TreeIdentity
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import javax.inject.Inject
import javax.inject.Singleton

/**
 * `attributes`-backed [FolderGrantRepository].
 *
 * No Room migration: the whole grant block is one versioned JSON value in
 * [FolderGrantCodec.KEY_GRANTS]. Reads are total; a malformed block yields an
 * empty grant list and a diagnostic rather than a partial grant.
 *
 * ## Write-path ownership
 *
 * The grant key is reserved. Generic `insert`/`update`/`updateAttributes`/
 * `mutate` calls cannot change it — `WorkspaceRepositoryImpl` rejects them with
 * `WorkspaceAttributeWriteDenied`. Every write below uses the dedicated
 * [WorkspaceRepository.mutateReservedAttribute] entry point, so a bypass would
 * have to call a method whose only production caller is this class (pinned by
 * a source-wiring test).
 *
 * ## Locking
 *
 * All grant mutations serialize on [grantMutex] because the duplicate/overlap
 * check is **global** across workspaces. Inside that lock the row write goes
 * through `mutateReservedAttribute`, which supplies the existing
 * `rowMutationMutex` and preserves unrelated attributes. Lock order is
 * therefore `grantMutex → rowMutationMutex`; nothing takes them in reverse.
 *
 * ## Ancestry
 *
 * Provider ancestry is supplied by the caller because only the SAF adapter can
 * query it. A missing, incomplete or inconsistent chain is
 * `OVERLAP_UNVERIFIABLE`, never an assumed-disjoint tree.
 */
@Singleton
class FolderGrantRepositoryImpl @Inject constructor(
    private val workspaces: WorkspaceRepository,
    providerAuthoritySource: ProviderAuthoritySource
) : FolderGrantRepository {

    private val grantMutex = Mutex()
    private val forbiddenAuthorities: Set<String> =
        setOf(providerAuthoritySource.authority())

    override fun observe(workspaceId: String): Flow<GrantSnapshot> =
        workspaces.observeById(workspaceId).map { row -> snapshotOf(workspaceId, row) }

    override suspend fun snapshot(workspaceId: String): GrantSnapshot =
        snapshotOf(workspaceId, workspaces.getById(workspaceId))

    override suspend fun get(workspaceId: String, grantId: String): FolderGrant? {
        val row = workspaces.getById(workspaceId) ?: return null
        val decoded = decode(row)
        if (decoded.diagnostics.isNotEmpty()) return null
        return decoded.grants.firstOrNull { it.id == grantId }
    }

    override suspend fun allGrants(): List<FolderGrant> =
        workspaces.observeAll().first().flatMap { row ->
            val decoded = decode(row)
            if (decoded.diagnostics.isEmpty()) decoded.grants else emptyList()
        }

    override suspend fun add(
        workspaceId: String,
        grant: FolderGrant,
        candidateAncestry: ProviderAncestry,
        existingAncestries: Map<TreeIdentity, ProviderAncestry>
    ): GrantMutationResult = grantMutex.withLock {
        val rows = workspaces.observeAll().first()
        if (rows.none { it.id == workspaceId }) return@withLock GrantMutationResult.WorkspaceMissing

        val decodedByWorkspace = rows.associate { row ->
            row.id to decode(row)
        }
        // A corrupt block anywhere hides an unknown tree. Never assume it is
        // disjoint from the candidate.
        if (decodedByWorkspace.values.any { it.diagnostics.isNotEmpty() }) {
            return@withLock GrantMutationResult.Rejected(GrantMutationCode.OVERLAP_UNVERIFIABLE)
        }

        val targetGrants = decodedByWorkspace.getValue(workspaceId).grants
        if (targetGrants.size >= GrantLimits.MAX_GRANTS_PER_WORKSPACE) {
            return@withLock GrantMutationResult.Rejected(GrantMutationCode.GRANT_LIMIT_REACHED)
        }
        if (targetGrants.any { it.guestSlug == grant.guestSlug }) {
            return@withLock GrantMutationResult.Rejected(GrantMutationCode.DUPLICATE_GUEST_SLUG)
        }

        val allGrants = decodedByWorkspace.values.flatMap { it.grants }
        if (allGrants.any { it.id == grant.id }) {
            return@withLock GrantMutationResult.Rejected(GrantMutationCode.DUPLICATE_GRANT_ID)
        }

        when (val validation = FolderGrantValidator.validateRecord(grant, forbiddenAuthorities)) {
            GrantValidationResult.Valid -> Unit
            is GrantValidationResult.Invalid -> {
                return@withLock GrantMutationResult.Rejected(GrantMutationCode.INVALID_GRANT)
            }
        }

        val candidatePath = when (val ancestry = candidateAncestry) {
            is ProviderAncestry.Verified -> ancestry.path
            is ProviderAncestry.Unverifiable ->
                return@withLock GrantMutationResult.Rejected(GrantMutationCode.OVERLAP_UNVERIFIABLE)
        }

        val overlap = GrantOverlapPolicy.evaluate(
            candidate = grant.identity,
            candidatePath = candidatePath,
            existing = allGrants.map { existing ->
                val ancestry = existingAncestries[existing.identity]
                OverlapPeer(
                    identity = existing.identity,
                    path = (ancestry as? ProviderAncestry.Verified)?.path
                )
            }
        )
        when (overlap) {
            OverlapDecision.Allowed -> Unit
            OverlapDecision.Duplicate -> {
                return@withLock GrantMutationResult.Rejected(GrantMutationCode.TREE_DUPLICATE)
            }
            is OverlapDecision.Rejected -> {
                val code = when (overlap.code) {
                    OverlapCode.TREE_OVERLAP -> GrantMutationCode.TREE_OVERLAP
                    OverlapCode.OVERLAP_UNVERIFIABLE -> GrantMutationCode.OVERLAP_UNVERIFIABLE
                    OverlapCode.PROVIDER_MIX_UNSUPPORTED -> GrantMutationCode.PROVIDER_MIX_UNSUPPORTED
                }
                return@withLock GrantMutationResult.Rejected(code)
            }
        }

        var outcome: GrantMutationResult =
            GrantMutationResult.Rejected(GrantMutationCode.ENCODE_FAILED)
        val updatedRow = workspaces.mutateReservedAttribute(
            workspaceId,
            FolderGrantCodec.KEY_GRANTS
        ) { raw ->
            val current = FolderGrantCodec.decode(raw, forbiddenAuthorities)
            if (current.diagnostics.isNotEmpty()) {
                outcome = GrantMutationResult.Rejected(GrantMutationCode.INVALID_STORED_GRANTS)
                return@mutateReservedAttribute ReservedAttributeUpdate.Keep
            }
            if (current.grants.size >= GrantLimits.MAX_GRANTS_PER_WORKSPACE) {
                outcome = GrantMutationResult.Rejected(GrantMutationCode.GRANT_LIMIT_REACHED)
                return@mutateReservedAttribute ReservedAttributeUpdate.Keep
            }

            val next = current.grants + grant
            when (val encoded = FolderGrantCodec.encode(next)) {
                is GrantEncodeResult.Encoded -> {
                    outcome = GrantMutationResult.Added(grant)
                    ReservedAttributeUpdate.Set(encoded.json)
                }
                is GrantEncodeResult.Rejected -> {
                    outcome = GrantMutationResult.Rejected(GrantMutationCode.INVALID_GRANT, encoded.diagnostic)
                    ReservedAttributeUpdate.Keep
                }
            }
        }

        if (updatedRow == null) GrantMutationResult.WorkspaceMissing else outcome
    }

    override suspend fun update(
        workspaceId: String,
        grantId: String,
        transform: (FolderGrant) -> FolderGrant
    ): GrantMutationResult = grantMutex.withLock {
        var outcome: GrantMutationResult = GrantMutationResult.GrantMissing

        val updatedRow = workspaces.mutateReservedAttribute(
            workspaceId,
            FolderGrantCodec.KEY_GRANTS
        ) { raw ->
            val decoded = FolderGrantCodec.decode(raw, forbiddenAuthorities)
            if (decoded.diagnostics.isNotEmpty()) {
                outcome = GrantMutationResult.Rejected(GrantMutationCode.INVALID_STORED_GRANTS)
                return@mutateReservedAttribute ReservedAttributeUpdate.Keep
            }

            val index = decoded.grants.indexOfFirst { it.id == grantId }
            if (index < 0) {
                outcome = GrantMutationResult.GrantMissing
                return@mutateReservedAttribute ReservedAttributeUpdate.Keep
            }

            val current = decoded.grants[index]
            val next = transform(current)
            if (!sameIdentity(current, next)) {
                outcome = GrantMutationResult.Rejected(GrantMutationCode.IMMUTABLE_IDENTITY)
                return@mutateReservedAttribute ReservedAttributeUpdate.Keep
            }

            val nextList = decoded.grants.toMutableList().apply { set(index, next) }
            when (FolderGrantValidator.validateCollection(nextList, forbiddenAuthorities)) {
                GrantValidationResult.Valid -> Unit
                is GrantValidationResult.Invalid -> {
                    outcome = GrantMutationResult.Rejected(GrantMutationCode.INVALID_GRANT)
                    return@mutateReservedAttribute ReservedAttributeUpdate.Keep
                }
            }

            when (val encoded = FolderGrantCodec.encode(nextList)) {
                is GrantEncodeResult.Encoded -> {
                    outcome = GrantMutationResult.Updated(next)
                    ReservedAttributeUpdate.Set(encoded.json)
                }
                is GrantEncodeResult.Rejected -> {
                    outcome = GrantMutationResult.Rejected(GrantMutationCode.ENCODE_FAILED, encoded.diagnostic)
                    ReservedAttributeUpdate.Keep
                }
            }
        }

        if (updatedRow == null) GrantMutationResult.WorkspaceMissing else outcome
    }

    override suspend fun remove(workspaceId: String, grantId: String): GrantMutationResult =
        grantMutex.withLock {
            var outcome: GrantMutationResult = GrantMutationResult.GrantMissing

            val updatedRow = workspaces.mutateReservedAttribute(
                workspaceId,
                FolderGrantCodec.KEY_GRANTS
            ) { raw ->
                val decoded = FolderGrantCodec.decode(raw, forbiddenAuthorities)
                if (decoded.diagnostics.isNotEmpty()) {
                    outcome = GrantMutationResult.Rejected(GrantMutationCode.INVALID_STORED_GRANTS)
                    return@mutateReservedAttribute ReservedAttributeUpdate.Keep
                }

                val remaining = decoded.grants.filterNot { it.id == grantId }
                if (remaining.size == decoded.grants.size) {
                    outcome = GrantMutationResult.GrantMissing
                    return@mutateReservedAttribute ReservedAttributeUpdate.Keep
                }

                if (remaining.isEmpty()) {
                    outcome = GrantMutationResult.Removed(grantId)
                    return@mutateReservedAttribute ReservedAttributeUpdate.Remove
                }

                when (val encoded = FolderGrantCodec.encode(remaining)) {
                    is GrantEncodeResult.Encoded -> {
                        outcome = GrantMutationResult.Removed(grantId)
                        ReservedAttributeUpdate.Set(encoded.json)
                    }
                    is GrantEncodeResult.Rejected -> {
                        outcome = GrantMutationResult.Rejected(GrantMutationCode.ENCODE_FAILED, encoded.diagnostic)
                        ReservedAttributeUpdate.Keep
                    }
                }
            }

            if (updatedRow == null) GrantMutationResult.WorkspaceMissing else outcome
        }

    private fun decode(row: WorkspaceMetadata) =
        FolderGrantCodec.decodeAttributes(row.attributes, forbiddenAuthorities)

    private fun snapshotOf(workspaceId: String, row: WorkspaceMetadata?): GrantSnapshot {
        if (row == null) {
            return GrantSnapshot(
                workspaceId = workspaceId,
                workspaceExists = false,
                grants = emptyList(),
                usage = GrantLedger.ZERO,
                diagnostics = emptyList()
            )
        }
        val decoded = decode(row)
        val grants = if (decoded.diagnostics.isEmpty()) decoded.grants else emptyList()
        return GrantSnapshot(
            workspaceId = workspaceId,
            workspaceExists = true,
            grants = grants,
            usage = FolderGrantLedger.from(grants),
            diagnostics = decoded.diagnostics
        )
    }

    private fun sameIdentity(current: FolderGrant, next: FolderGrant): Boolean =
        current.id == next.id &&
            current.treeUri == next.treeUri &&
            current.treeAuthority == next.treeAuthority &&
            current.treeDocumentId == next.treeDocumentId &&
            current.guestSlug == next.guestSlug &&
            current.createdAtEpochMs == next.createdAtEpochMs
}
