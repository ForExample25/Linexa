package com.fem.linexa.domain.workspace.grants

enum class GrantBlockReason {
    REVOKED,
    QUARANTINED,
    REMOVED
}

/** A permission-to-operate token tied to one grant generation. */
data class GrantOperationToken(
    val workspaceId: String,
    val grantId: String,
    val generation: Long
)

data class GrantRevocation(
    val generation: Long,
    val alreadyBlocked: Boolean
)

/**
 * The generation/revocation gate for one grant.
 *
 * A revocation or quarantine **increments the generation first** and only then
 * marks the grant blocked. Every operation takes a [begin] token and must call
 * [canCommit] before persisting a result. A result produced under an older
 * generation is discarded even if the provider call already completed: Linexa
 * cannot cancel a provider call in flight, but it can refuse to commit its
 * output.
 *
 * This is deliberately an in-memory runtime object. The generation is not
 * persisted; after process death the grant state and the permission
 * reconciliation are the authority.
 */
class GrantOperationGuard(
    val workspaceId: String,
    val grantId: String
) {
    private var generation: Long = 0L
    private var blocked: GrantBlockReason? = null

    /** Returns null when the grant is already blocked. */
    @Synchronized
    fun begin(): GrantOperationToken? {
        if (blocked != null) return null
        return GrantOperationToken(workspaceId, grantId, generation)
    }

    /**
     * Invalidates every outstanding token. A second revoke does not increment
     * again, so a retry cannot keep pushing the generation forward.
     */
    @Synchronized
    fun revoke(): GrantRevocation = blockLocked(GrantBlockReason.REVOKED)

    /** Blocks for a non-revocation reason (explicit quarantine or removal). */
    @Synchronized
    fun block(reason: GrantBlockReason): GrantRevocation = blockLocked(reason)

    /**
     * A token may commit only when it belongs to this grant, the guard is not
     * blocked, and the generation still matches.
     */
    @Synchronized
    fun canCommit(token: GrantOperationToken?): Boolean =
        token != null &&
            token.workspaceId == workspaceId &&
            token.grantId == grantId &&
            blocked == null &&
            token.generation == generation

    @Synchronized
    fun blockReason(): GrantBlockReason? = blocked

    @Synchronized
    fun currentGeneration(): Long = generation

    private fun blockLocked(reason: GrantBlockReason): GrantRevocation {
        val already = blocked != null
        if (!already) {
            generation++
            blocked = reason
        }
        return GrantRevocation(generation = generation, alreadyBlocked = already)
    }
}

/**
 * Launch-time exposure. Only `ACTIVE` and `DEGRADED` are mountable; a blocked
 * runtime guard removes a grant even before its persisted state catches up.
 */
object GrantExposurePolicy {

    fun isExposed(grant: FolderGrant, blockedGrantIds: Set<String> = emptySet()): Boolean =
        grant.state.isExposedAtLaunch && grant.id !in blockedGrantIds

    fun launchable(
        grants: List<FolderGrant>,
        blockedGrantIds: Set<String> = emptySet()
    ): List<FolderGrant> = grants.filter { isExposed(it, blockedGrantIds) }
}
