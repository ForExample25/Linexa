package com.fem.linexa.domain.workspace.access

/** Why a feature id may not be changed through a user switch. */
enum class FeatureToggleRefusal {
    /** The id does not belong to any capability in the registry. */
    UNKNOWN_CAPABILITY,

    /** The capability is planned or unsupported, so a switch would be a lie. */
    NOT_SUPPORTED,

    /** The capability is controlled by the profile, not by a per-workspace toggle. */
    NOT_TOGGLE_GOVERNED
}

/**
 * The single guard between a UI switch and `featureToggles`.
 *
 * A switch may only write a capability that is genuinely toggle-governed and
 * backed by a mechanism. `custom_bind_mounts` is `PROFILE_POLICY` and must
 * never gain a bypass toggle; planned hardware must never render a working
 * switch. The ViewModel calls this before persisting, and the UI uses the same
 * predicate to decide whether a switch exists at all.
 *
 * Two id vocabularies reach this object: a `featureToggles` key
 * (`"notifications"`) and a capability id (`"notifications_out"`). Both are
 * resolved here so a caller cannot slip a profile-policy capability past the
 * guard by using its capability id.
 */
object FeatureToggleGovernance {

    private fun policyFor(id: String?): CapabilityPolicy? {
        val normalized = id?.trim()?.lowercase()
        if (normalized.isNullOrEmpty()) return null
        CapabilityPolicies.forFeatureId(normalized)?.let { return it }
        val capability = WorkspaceCapability.fromId(normalized) ?: return null
        return CapabilityPolicies.of(capability)
    }

    /** The refusal for [featureId], or null when the toggle may be written. */
    fun refusalFor(featureId: String?): FeatureToggleRefusal? {
        val policy = policyFor(featureId) ?: return FeatureToggleRefusal.UNKNOWN_CAPABILITY
        if (policy.support == CapabilitySupport.PLANNED ||
            policy.support == CapabilitySupport.UNSUPPORTED
        ) {
            return FeatureToggleRefusal.NOT_SUPPORTED
        }
        if (policy.governance != CapabilityGovernance.FEATURE_TOGGLE) {
            return FeatureToggleRefusal.NOT_TOGGLE_GOVERNED
        }
        return null
    }

    /** Whether a user switch may be rendered for [featureId]. */
    fun canToggle(featureId: String?): Boolean = refusalFor(featureId) == null

    /** The apply policy for [featureId], or null when it is not toggle-governed. */
    fun applyPolicyFor(featureId: String?): CapabilityApplyPolicy? {
        val policy = policyFor(featureId) ?: return null
        if (policy.governance != CapabilityGovernance.FEATURE_TOGGLE) return null
        return policy.applyPolicy
    }

    /**
     * Whether persisting a change to [featureId] while the workspace is
     * [workspaceRunning] leaves work that only a restart can apply.
     *
     * A stopped workspace is the key case: it applies the persisted value on
     * its next start, so reporting "restart required" would ask the user to
     * restart twice for one change. This is the single predicate behind the
     * ViewModel's pending-restart set.
     */
    fun restartRequiredAfterToggle(featureId: String?, workspaceRunning: Boolean): Boolean =
        workspaceRunning &&
            applyPolicyFor(featureId) == CapabilityApplyPolicy.WORKSPACE_RESTART
}
