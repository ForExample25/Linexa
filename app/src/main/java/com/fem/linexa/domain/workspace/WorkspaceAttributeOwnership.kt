package com.fem.linexa.domain.workspace

import com.fem.linexa.domain.workspace.grants.FolderGrantCodec

/**
 * Thrown when a caller tries to change a reserved workspace attribute through a
 * generic row write. The message names the key, never its value.
 */
class WorkspaceAttributeWriteDenied(message: String) : IllegalArgumentException(message)

/**
 * The one atomic operation a reserved-attribute owner can request.
 *
 * [Keep] is explicit because "no change" must not be confused with "remove":
 * a transform that discovers an unreadable stored block keeps it untouched
 * rather than rewriting it.
 */
sealed interface ReservedAttributeUpdate {
    data object Keep : ReservedAttributeUpdate
    data class Set(val value: String) : ReservedAttributeUpdate
    data object Remove : ReservedAttributeUpdate
}

/**
 * Workspace attribute ownership.
 *
 * `WorkspaceMetadata.attributes` is a shared map used by install, settings,
 * secrets and feature code. Every generic write path
 * ([WorkspaceRepository.update], [WorkspaceRepository.updateAttributes],
 * [WorkspaceRepository.mutate], [WorkspaceRepository.insert]) must preserve
 * unrelated keys, but the grant block is not a loose key: a writer that
 * bypasses [com.fem.linexa.domain.workspace.grants.FolderGrantRepository] would
 * skip the global duplicate/overlap check and the grant mutex.
 *
 * This registry therefore makes the grant key **reserved**:
 *
 *  - generic writes that add, change or remove it fail closed with
 *    [WorkspaceAttributeWriteDenied];
 *  - the only write path is
 *    [WorkspaceRepository.mutateReservedAttribute], which is atomic and
 *    validates the grant payload before persisting it.
 *
 * The guard is runtime enforcement, not a naming convention. A future writer
 * that tries `updateAttributes(mapOf(KEY_GRANTS to …))` fails the same way a
 * wrong key type would, and a source-wiring test pins the single dedicated
 * caller.
 */
object WorkspaceAttributeOwnership {

    /** Attribute keys with exactly one owning writer. */
    val RESERVED_KEYS: Set<String> = setOf(FolderGrantCodec.KEY_GRANTS)

    fun isReserved(key: String): Boolean = key in RESERVED_KEYS

    /** Inserting a row with a reserved key is never a generic operation. */
    fun requireInsertAllowed(attributes: Map<String, String>) {
        val reserved = attributes.keys.filter(::isReserved)
        if (reserved.isNotEmpty()) {
            deny(reserved, "insert")
        }
    }

    /** [WorkspaceRepository.updateAttributes] may add unrelated keys only. */
    fun requireMergeAllowed(incoming: Map<String, String>) {
        val reserved = incoming.keys.filter(::isReserved)
        if (reserved.isNotEmpty()) {
            deny(reserved, "attribute merge")
        }
    }

    /**
     * A whole-row transform may carry a reserved value through unchanged; it
     * may not add, modify or drop one.
     */
    fun requireGenericMutationAllowed(
        current: Map<String, String>,
        next: Map<String, String>
    ) {
        val changed = RESERVED_KEYS.filter { current[it] != next[it] }
        if (changed.isNotEmpty()) {
            deny(changed, "generic row mutation")
        }
    }

    private fun deny(keys: Collection<String>, operation: String): Nothing {
        val names = keys.sorted().joinToString()
        throw WorkspaceAttributeWriteDenied(
            "Reserved workspace attribute(s) $names cannot be changed by a $operation; " +
                "use the owning repository"
        )
    }
}
