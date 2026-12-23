package com.fem.linexa.domain.workspace.grants

import java.nio.charset.StandardCharsets

/**
 * Why an ancestry claim could not be verified.
 *
 * Every code maps to `OVERLAP_UNVERIFIABLE` at the repository boundary; the
 * finer value exists for diagnostics and tests, never for an "assume disjoint"
 * shortcut.
 */
enum class AncestryFailureCode {
    PROVIDER_UNAVAILABLE,
    QUERY_FAILED,
    PERMISSION_DENIED,
    EMPTY_ROOTS,
    EMPTY_CHAIN,
    ROOT_MISMATCH,
    IDENTITY_MISMATCH,
    DUPLICATE_ANCESTOR,
    INVALID_ID,
    TOO_DEEP,
    INCOMPLETE,
    AMBIGUOUS,
    UNSUPPORTED
}

/**
 * The result of asking a provider for a tree's full ancestry.
 *
 * [Verified] contains the ordered chain from the provider root to the tree,
 * inclusive. [Unverifiable] is terminal: the caller must reject the grant, not
 * fall back to URI string comparison or a partial path.
 */
sealed interface ProviderAncestry {
    data class Verified(val path: ProviderDocumentPath) : ProviderAncestry
    data class Unverifiable(val code: AncestryFailureCode) : ProviderAncestry
}

/**
 * One provider query result. A provider that does not implement the query, or
 * that throws, is a failure — never an empty success that could look like an
 * empty folder.
 */
sealed interface AncestryQueryResult {
    data class Found(val documentIds: List<String>) : AncestryQueryResult
    data class Failed(val code: AncestryFailureCode) : AncestryQueryResult
}

/**
 * The exact SAF reader contract for ancestry.
 *
 * Implementations must:
 *
 *  1. prefer [path], backed by `DocumentsContract.findDocumentPath`, which
 *     returns the provider's own root-to-document chain (document ids only);
 *  2. fall back to reading the provider's roots with
 *     `DocumentsContract.buildRootsUri` and walking **document ids**, starting
 *     at each root and using `buildChildDocumentsUriUsingTree`/
 *     `COLUMN_DOCUMENT_ID`, only when [path] is `UNSUPPORTED`;
 *  3. stop only when the target id is reached;
 *  4. map a missing provider to `PROVIDER_UNAVAILABLE`, a security refusal to
 *     `PERMISSION_DENIED`, an unsupported query to `UNSUPPORTED`, and any
 *     other query exception to `QUERY_FAILED`.
 *
 * They must **not** derive ancestry from `content://` string prefixes, document
 * id separators, display names or path-shaped ids. Those are provider-private
 * conventions, not a hierarchy proof.
 */
interface AncestryTreeQuery {

    /**
     * The provider-reported chain from the tree root to [documentId],
     * inclusive. The default is [AncestryFailureCode.UNSUPPORTED] so the
     * bounded search falls back to [roots]/[children]; a provider failure other
     * than `UNSUPPORTED` is terminal and must not be retried by traversal.
     */
    suspend fun path(authority: String, documentId: String): AncestryQueryResult =
        AncestryQueryResult.Failed(AncestryFailureCode.UNSUPPORTED)

    suspend fun roots(authority: String): AncestryQueryResult

    suspend fun children(authority: String, parentDocumentId: String): AncestryQueryResult
}

/**
 * A provider-backed ancestry source. The SAF adapter implements this; callers
 * see only a verified path or a typed refusal.
 */
fun interface ProviderAncestrySource {
    suspend fun read(identity: TreeIdentity): ProviderAncestry
}

/**
 * Validates a raw ancestry claim against the tree identity and the limits.
 *
 * The caller supplies [rootDocumentId] separately from the chain so a reader
 * cannot silently drop or reorder the root. Incomplete, ambiguous or
 * inconsistent input returns [ProviderAncestry.Unverifiable]; this object
 * never repairs a chain.
 */
object ProviderAncestryContract {

    fun verify(
        identity: TreeIdentity,
        rootDocumentId: String,
        ancestorIds: List<String>
    ): ProviderAncestry {
        if (rootDocumentId.isBlank() || !validId(rootDocumentId)) {
            return ProviderAncestry.Unverifiable(AncestryFailureCode.INVALID_ID)
        }
        if (ancestorIds.isEmpty()) {
            return ProviderAncestry.Unverifiable(AncestryFailureCode.EMPTY_CHAIN)
        }
        if (ancestorIds.size > GrantLimits.MAX_DIRECTORY_DEPTH) {
            return ProviderAncestry.Unverifiable(AncestryFailureCode.TOO_DEEP)
        }
        if (ancestorIds.first() != rootDocumentId) {
            return ProviderAncestry.Unverifiable(AncestryFailureCode.ROOT_MISMATCH)
        }
        if (ancestorIds.last() != identity.documentId) {
            return ProviderAncestry.Unverifiable(AncestryFailureCode.IDENTITY_MISMATCH)
        }
        if (ancestorIds.any { !validId(it) }) {
            return ProviderAncestry.Unverifiable(AncestryFailureCode.INVALID_ID)
        }
        if (ancestorIds.toSet().size != ancestorIds.size) {
            return ProviderAncestry.Unverifiable(AncestryFailureCode.DUPLICATE_ANCESTOR)
        }

        val path = ProviderDocumentPath.of(identity, ancestorIds)
            ?: return ProviderAncestry.Unverifiable(AncestryFailureCode.INVALID_ID)
        return ProviderAncestry.Verified(path)
    }

    private fun validId(id: String): Boolean =
        id.isNotBlank() &&
            id.none(Char::isISOControl) &&
            id.toByteArray(StandardCharsets.UTF_8).size <= GrantLimits.MAX_DOCUMENT_ID_BYTES
}

/**
 * Bounded breadth-first search for a tree's ancestry.
 *
 * The search is deliberately conservative:
 *
 *  - it queries document ids from provider roots, never URI prefixes;
 *  - if the target is not reached within [maxDepth]/[maxNodes], the result is
 *    [AncestryFailureCode.INCOMPLETE] (or `TOO_DEEP`), not "disjoint";
 *  - if a provider returns inconsistent data (a repeated id under a different
 *    parent), the result is [AncestryFailureCode.AMBIGUOUS];
 *  - if the target is reachable through two distinct paths, the result is
 *    [AncestryFailureCode.AMBIGUOUS].
 *
 * The bounds are the same order as the mirror limits, so a tree that could be
 * mirrored is also searchable. A larger tree is refused rather than guessed.
 */
class BoundedAncestrySearch(
    private val maxDepth: Int = GrantLimits.MAX_DIRECTORY_DEPTH,
    private val maxNodes: Int = GrantLimits.MAX_ENTRIES_PER_GRANT
) {

    suspend fun find(
        identity: TreeIdentity,
        query: AncestryTreeQuery
    ): ProviderAncestry {
        // The provider-reported chain is authoritative and cheap; traversal is
        // only a fallback for providers that do not implement it.
        when (val reported = query.path(identity.authority, identity.documentId)) {
            is AncestryQueryResult.Found -> {
                val chain = reported.documentIds
                if (chain.isEmpty()) {
                    return ProviderAncestry.Unverifiable(AncestryFailureCode.EMPTY_CHAIN)
                }
                return ProviderAncestryContract.verify(
                    identity = identity,
                    rootDocumentId = chain.first(),
                    ancestorIds = chain
                )
            }
            is AncestryQueryResult.Failed -> {
                if (reported.code != AncestryFailureCode.UNSUPPORTED) {
                    return ProviderAncestry.Unverifiable(reported.code)
                }
            }
        }

        val roots = when (val result = query.roots(identity.authority)) {
            is AncestryQueryResult.Found ->
                result.documentIds.distinct().filter(String::isNotBlank)
            is AncestryQueryResult.Failed -> return ProviderAncestry.Unverifiable(result.code)
        }
        if (roots.isEmpty()) {
            return ProviderAncestry.Unverifiable(AncestryFailureCode.EMPTY_ROOTS)
        }

        // A tree that is itself a provider root has a single-element ancestry.
        if (identity.documentId in roots) {
            return ProviderAncestryContract.verify(
                identity = identity,
                rootDocumentId = identity.documentId,
                ancestorIds = listOf(identity.documentId)
            )
        }

        data class Node(val id: String, val path: List<String>)

        val queue = ArrayDeque<Node>()
        val parentOf = HashMap<String, String?>()
        roots.forEach { root ->
            queue.add(Node(root, listOf(root)))
            parentOf[root] = null
        }
        var visited = roots.size
        var foundPath: List<String>? = null

        while (queue.isNotEmpty()) {
            if (visited > maxNodes) {
                return ProviderAncestry.Unverifiable(AncestryFailureCode.INCOMPLETE)
            }
            val node = queue.removeFirst()
            val children = when (val result = query.children(identity.authority, node.id)) {
                is AncestryQueryResult.Found -> result.documentIds
                is AncestryQueryResult.Failed -> return ProviderAncestry.Unverifiable(result.code)
            }

            for (childId in children.distinct()) {
                if (childId.isBlank()) continue
                if (parentOf.containsKey(childId)) {
                    if (parentOf[childId] != node.id) {
                        // The provider reports one document under two parents;
                        // the hierarchy is not a tree, so no ancestry claim is safe.
                        return ProviderAncestry.Unverifiable(AncestryFailureCode.AMBIGUOUS)
                    }
                    continue
                }
                parentOf[childId] = node.id

                val childPath = node.path + childId
                if (childPath.size > maxDepth) {
                    if (childId == identity.documentId) {
                        return ProviderAncestry.Unverifiable(AncestryFailureCode.TOO_DEEP)
                    }
                    // The target was not on this branch; deeper siblings are
                    // outside the mirror limit and cannot be searched safely.
                    continue
                }
                if (childId == identity.documentId) {
                    if (foundPath != null) {
                        // Two distinct paths reach the same tree.
                        return ProviderAncestry.Unverifiable(AncestryFailureCode.AMBIGUOUS)
                    }
                    when (
                        val verified = ProviderAncestryContract.verify(
                            identity = identity,
                            rootDocumentId = childPath.first(),
                            ancestorIds = childPath
                        )
                    ) {
                        is ProviderAncestry.Verified -> foundPath = childPath
                        is ProviderAncestry.Unverifiable -> return verified
                    }
                    // Do not enqueue the target: its ancestry is known and its
                    // own subtree cannot contain it again without a cycle.
                    continue
                }
                if (visited >= maxNodes) {
                    return ProviderAncestry.Unverifiable(AncestryFailureCode.INCOMPLETE)
                }
                queue.add(Node(childId, childPath))
                visited++
            }
        }

        val path = foundPath
            ?: return ProviderAncestry.Unverifiable(AncestryFailureCode.INCOMPLETE)
        return when (
            val verified = ProviderAncestryContract.verify(
                identity = identity,
                rootDocumentId = path.first(),
                ancestorIds = path
            )
        ) {
            is ProviderAncestry.Verified -> verified
            is ProviderAncestry.Unverifiable -> verified
        }
    }
}
