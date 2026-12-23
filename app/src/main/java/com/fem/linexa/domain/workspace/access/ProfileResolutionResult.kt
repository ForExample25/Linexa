package com.fem.linexa.domain.workspace.access

/**
 * Policy/availability state owned by the resolver.
 *
 * Runtime states (`STARTING`, `RUNNING`, `STOPPING`, `FAILED`,
 * `RESTART_REQUIRED`) are produced by the feature/bridge layer on top of this
 * decision; the resolver never invents them. The UI must render the
 * combination, not one enum pretending to be both (architecture).
 */
enum class EffectiveCapabilityState {
    /** Intent is on and every policy gate currently allows it. */
    ENABLED,

    /** No explicit choice; the selected profile (or capability probe) defaults it off. */
    DISABLED_BY_DEFAULT,

    /** An explicit persisted toggle is false. */
    DISABLED_BY_USER,

    /** Only for PROFILE_POLICY rows: the selected profile disallows the capability. */
    DENIED_BY_PROFILE,

    /** Intent is on but an Android permission/picker has not been granted yet. */
    WAITING_FOR_ANDROID_PERMISSION,

    /** Intent is on but Android authorization is explicitly denied. */
    ANDROID_PERMISSION_DENIED,

    /** The runtime adapter has started the capability. */
    STARTING,

    /** The runtime adapter reports the capability running. */
    RUNNING,

    /** The runtime adapter is stopping the capability. */
    STOPPING,

    /** The runtime adapter reported a failure; a retry is possible. */
    FAILED,

    /** The device/build cannot provide the capability, or it has no implementation. */
    UNSUPPORTED,

    /** The change affects argv/mounts and needs a new workspace process. */
    RESTART_REQUIRED
}

/**
 * Resolved decision for one capability.
 *
 * The three boolean sources stay separate on purpose:
 * - [profileDefault] is what the profile says (null for profile-policy,
 *   informational and unsupported rows, and for `Legacy`);
 * - [persistedValue] is the raw `featureToggles[id]` entry (null when absent);
 * - [hasOverride] says the entry is an explicit choice, not a seeded default;
 * - [customized] is derived and only true when an explicit value differs from
 *   the profile default. It is never stored.
 */
data class CapabilityDecision(
    val policy: CapabilityPolicy,
    val profileDefault: Boolean?,
    val capabilityDefault: Boolean?,
    val persistedValue: Boolean?,
    val hasOverride: Boolean,
    val customized: Boolean,
    val androidAuthorization: AuthorizationState,
    val effectiveIntent: Boolean,
    val effective: EffectiveCapabilityState
) {
    val capability: WorkspaceCapability
        get() = policy.capability

    val governance: CapabilityGovernance
        get() = policy.governance

    val support: CapabilitySupport
        get() = policy.support

    val applyPolicy: CapabilityApplyPolicy
        get() = policy.applyPolicy
}

/** One effective difference produced by a profile change. */
data class CapabilityChange(
    val capability: WorkspaceCapability,
    val before: CapabilityDecision,
    val after: CapabilityDecision
)

/**
 * Complete, pure resolution of a workspace's access state.
 *
 * [effectiveToggles] is the compatibility map existing readers can use:
 * - for `Legacy` it is exactly the historical
 *   `builtin < config.yaml < persisted` merge, including unknown keys;
 * - for a profiled workspace it is `profile defaults < known explicit
 *   overrides`, with all known toggle-backed ids present (off when absent).
 */
data class ProfileResolutionResult(
    val access: WorkspaceAccessState,
    val effectiveToggles: Map<String, Boolean>,
    val decisions: Map<WorkspaceCapability, CapabilityDecision>,
    val overrides: List<FeatureOverride>,
    val unrecognizedOverrides: Map<String, Boolean>,
    val customized: Boolean,
    val diagnostics: List<AccessDiagnostic>
) {
    val profile: WorkspaceAccessProfile
        get() = access.profile

    val isLegacy: Boolean
        get() = access.isLegacy

    fun decisionFor(capability: WorkspaceCapability): CapabilityDecision =
        decisions.getValue(capability)

    fun effectiveFor(capability: WorkspaceCapability): EffectiveCapabilityState =
        decisionFor(capability).effective
}

/**
 * A non-destructive "change profile" proposal. It carries the values to write
 * and the effective diff a confirmation dialog must show; it writes nothing.
 *
 * [persistedToggles] is the map that should be stored for the target profile:
 * explicit overrides are preserved, profile defaults are never copied into it.
 * For a `Legacy` source the overrides are inferred from values that differ from
 * the legacy default layer, because the historical map is defaults-merged and
 * cannot distinguish a seeded value from an explicit choice equal to it. That
 * limitation is reported through [inferredLegacyOverrides] and the
 * `LEGACY_OVERRIDES_INFERRED` diagnostic.
 */
data class ProfileChangePlan(
    val from: WorkspaceAccessState,
    val target: WorkspaceAccessState,
    val current: ProfileResolutionResult,
    val proposed: ProfileResolutionResult,
    val changed: List<CapabilityChange>,
    val persistedToggles: Map<String, Boolean>,
    val inferredLegacyOverrides: Boolean
) {
    val hasChanges: Boolean
        get() = changed.isNotEmpty()
}
