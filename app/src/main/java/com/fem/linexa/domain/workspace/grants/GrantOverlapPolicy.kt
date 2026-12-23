package com.fem.linexa.domain.workspace.grants

import java.nio.charset.StandardCharsets

/**
 * A provider-reported document path from the tree root down to the tree
 * document. It is the only input used to prove that two trees are disjoint.
 *
 * Construction is validated: the last id must be the tree's own document id,
 * no id may repeat, and no id may be blank. A provider that returns anything
 * else is treated as "cannot verify" by [GrantOverlapPolicy].
 */
data class ProviderDocumentPath private constructor(
    val identity: TreeIdentity,
    val documentIds: List<String>
) {
    val isProviderRoot: Boolean get() = documentIds.size == 1

    fun contains(documentId: String): Boolean = documentId in documentIds

    companion object {
        fun of(identity: TreeIdentity, documentIds: List<String>): ProviderDocumentPath? {
            if (documentIds.isEmpty()) return null
            if (documentIds.any { it.isBlank() || it.any(Char::isISOControl) }) return null
            if (documentIds.any { it.toByteArray(StandardCharsets.UTF_8).size > GrantLimits.MAX_DOCUMENT_ID_BYTES }) {
                return null
            }
            if (documentIds.toSet().size != documentIds.size) return null
            if (documentIds.last() != identity.documentId) return null
            return ProviderDocumentPath(identity, documentIds.toList())
        }
    }
}

/**
 * One existing grant as seen by the global overlap check. [path] is null when
 * the provider is unavailable or cannot answer for that tree.
 *
 * Every persisted state participates, including `REVOKED`, `UNAVAILABLE` and
 * `QUARANTINED`; nothing may be added over a retained tree.
 */
data class OverlapPeer(
    val identity: TreeIdentity,
    val path: ProviderDocumentPath?
)

enum class OverlapCode {
    TREE_OVERLAP,
    OVERLAP_UNVERIFIABLE,
    PROVIDER_MIX_UNSUPPORTED
}

sealed interface OverlapDecision {
    data object Allowed : OverlapDecision

    /** The exact canonical identity is already bound to some workspace. */
    data object Duplicate : OverlapDecision

    data class Rejected(val code: OverlapCode) : OverlapDecision
}

/**
 * Strict, fail-closed duplicate/nested/overlap policy (D5-4).
 *
 * The policy is pure: the caller supplies the candidate's provider path and
 * the paths of every existing grant. It never compares raw content URIs,
 * names, path prefixes or suffixes.
 */
object GrantOverlapPolicy {

    fun evaluate(
        candidate: TreeIdentity,
        candidatePath: ProviderDocumentPath?,
        existing: List<OverlapPeer>
    ): OverlapDecision {
        if (existing.any { it.identity == candidate }) {
            return OverlapDecision.Duplicate
        }
        if (existing.any { it.identity.authority != candidate.authority }) {
            return OverlapDecision.Rejected(OverlapCode.PROVIDER_MIX_UNSUPPORTED)
        }

        val candidateDocumentPath = candidatePath
            ?: return OverlapDecision.Rejected(OverlapCode.OVERLAP_UNVERIFIABLE)
        if (candidateDocumentPath.identity != candidate) {
            return OverlapDecision.Rejected(OverlapCode.OVERLAP_UNVERIFIABLE)
        }

        if (existing.isEmpty()) {
            return OverlapDecision.Allowed
        }

        for (peer in existing) {
            val peerPath = peer.path
                ?: return OverlapDecision.Rejected(OverlapCode.OVERLAP_UNVERIFIABLE)
            if (peerPath.identity != peer.identity) {
                return OverlapDecision.Rejected(OverlapCode.OVERLAP_UNVERIFIABLE)
            }

            if (candidateDocumentPath.isProviderRoot || peerPath.isProviderRoot) {
                return OverlapDecision.Rejected(OverlapCode.TREE_OVERLAP)
            }

            // Compare roots against paths, never every shared id: every
            // complete path starts at the same provider root, so a raw set
            // intersection would call any two folders overlapping.
            if (peerPath.contains(candidate.documentId) ||
                candidateDocumentPath.contains(peer.identity.documentId)
            ) {
                return OverlapDecision.Rejected(OverlapCode.TREE_OVERLAP)
            }
        }

        return OverlapDecision.Allowed
    }
}
