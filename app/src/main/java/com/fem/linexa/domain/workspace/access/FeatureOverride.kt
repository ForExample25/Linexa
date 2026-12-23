package com.fem.linexa.domain.workspace.access

/**
 * One **explicit** per-workspace feature choice.
 *
 * This type does not replace `WorkspaceMetadata.featureToggles`: it is a typed
 * view of an entry that the resolver has established is an intentional
 * override, not a profile default or a seeded value. For a non-Legacy
 * workspace the persisted map contains only these entries (ADR-40); a
 * `Legacy` workspace keeps the historical full defaults-merged map, so the
 * resolver deliberately reports no [FeatureOverride]s for it.
 */
data class FeatureOverride(
    val featureId: String,
    val enabled: Boolean
) {
    init {
        // This is a programming-value type, not a parser for untrusted data:
        // the persistence codec is where unknown/blank ids are tolerated and
        // diagnosed. An empty id here is a bug.
        require(featureId.isNotBlank()) { "featureId must not be blank" }
    }

    fun asToggleEntry(): Pair<String, Boolean> = featureId to enabled

    companion object {
        /** Typed entries for a map that is already known to contain overrides only. */
        fun fromExplicitToggles(toggles: Map<String, Boolean>): List<FeatureOverride> =
            toggles.map { (featureId, enabled) -> FeatureOverride(featureId, enabled) }
    }
}
