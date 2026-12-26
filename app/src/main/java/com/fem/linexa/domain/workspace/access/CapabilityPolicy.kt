package com.fem.linexa.domain.workspace.access

/** How well a capability is actually backed by the current build. */
enum class CapabilitySupport {
    /** The mechanism exists and is exercised by production code. */
    IMPLEMENTED,

    /** A real mechanism exists but has a documented first-release limitation. */
    PARTIAL,

    /** Designed but not built; no control may be rendered yet. */
    PLANNED,

    /** No viable path on this platform; never a control. */
    UNSUPPORTED
}

/** When a change becomes effective. */
enum class CapabilityApplyPolicy {
    /** Starts/stops immediately through the feature reconciler. */
    LIVE,

    /** Needs the owning feature service to restart, not the whole workspace. */
    SERVICE_RESTART,

    /** Changes argv/env or mounts; needs a new PRoot process. */
    WORKSPACE_RESTART,

    /** Requires an Android runtime-permission or picker flow first. */
    ANDROID_PERMISSION_FLOW,

    /** No runtime application path exists (informational or unsupported). */
    UNSUPPORTED
}

/** Which mechanism owns the capability decision. */
enum class CapabilityGovernance {
    /** Profile default + persisted `featureToggles[id]` override (ADR-40). */
    FEATURE_TOGGLE,

    /** No per-workspace toggle; the profile itself is the gate. */
    PROFILE_POLICY,

    /** Status only; never rendered as a switch. */
    INFORMATIONAL,

    /** No control and no effective grant. */
    UNSUPPORTED
}

/**
 * Static definition of one capability. The default value of a capability is
 * deliberately not stored here: it is supplied by the selected profile, by an
 * explicit persisted toggle, or (for Desktop) by a live capability probe.
 */
data class CapabilityPolicy(
    val capability: WorkspaceCapability,
    val governance: CapabilityGovernance,
    val support: CapabilitySupport,
    val applyPolicy: CapabilityApplyPolicy,
    /** Whether the Android host must grant something before the capability works. */
    val requiresAndroidAuthorization: Boolean = false,
    /** Whether the capability exposes user-sensitive data or a remote surface. */
    val sensitive: Boolean = false
)

/**
 * The single registry of capability definitions.
 *
 * A capability in [WorkspaceCapability] without an entry here is a programming
 * error; the resolver iterates this registry, so unknown capabilities can never
 * become effective by accident.
 */
object CapabilityPolicies {

    val all: List<CapabilityPolicy> = listOf(
        CapabilityPolicy(
            capability = WorkspaceCapability.SHARED_STORAGE,
            governance = CapabilityGovernance.FEATURE_TOGGLE,
            support = CapabilitySupport.IMPLEMENTED,
            applyPolicy = CapabilityApplyPolicy.WORKSPACE_RESTART,
            sensitive = true
        ),
        CapabilityPolicy(
            capability = WorkspaceCapability.CLIPBOARD,
            governance = CapabilityGovernance.FEATURE_TOGGLE,
            support = CapabilitySupport.IMPLEMENTED,
            applyPolicy = CapabilityApplyPolicy.LIVE,
            sensitive = true
        ),
        CapabilityPolicy(
            capability = WorkspaceCapability.AUDIO_OUTPUT,
            governance = CapabilityGovernance.FEATURE_TOGGLE,
            support = CapabilitySupport.IMPLEMENTED,
            applyPolicy = CapabilityApplyPolicy.LIVE
        ),
        CapabilityPolicy(
            capability = WorkspaceCapability.NOTIFICATIONS_OUT,
            governance = CapabilityGovernance.FEATURE_TOGGLE,
            support = CapabilitySupport.IMPLEMENTED,
            applyPolicy = CapabilityApplyPolicy.LIVE,
            requiresAndroidAuthorization = true
        ),
        CapabilityPolicy(
            // a guest `xdg-open` request becomes a host browser open.
            // LIVE because installing/removing the shim happens immediately;
            // no Android runtime permission is involved (the host validates the
            // URL and then starts an implicit VIEW intent).
            capability = WorkspaceCapability.OPEN_URL,
            governance = CapabilityGovernance.FEATURE_TOGGLE,
            support = CapabilitySupport.IMPLEMENTED,
            applyPolicy = CapabilityApplyPolicy.LIVE
        ),
        CapabilityPolicy(
            capability = WorkspaceCapability.SSH_SERVER,
            governance = CapabilityGovernance.FEATURE_TOGGLE,
            support = CapabilitySupport.IMPLEMENTED,
            applyPolicy = CapabilityApplyPolicy.SERVICE_RESTART,
            sensitive = true
        ),
        CapabilityPolicy(
            capability = WorkspaceCapability.DESKTOP,
            governance = CapabilityGovernance.FEATURE_TOGGLE,
            support = CapabilitySupport.IMPLEMENTED,
            applyPolicy = CapabilityApplyPolicy.SERVICE_RESTART,
            sensitive = true
        ),
        CapabilityPolicy(
            capability = WorkspaceCapability.GPU_ACCELERATION,
            governance = CapabilityGovernance.FEATURE_TOGGLE,
            support = CapabilitySupport.IMPLEMENTED,
            applyPolicy = CapabilityApplyPolicy.WORKSPACE_RESTART
        ),
        CapabilityPolicy(
            capability = WorkspaceCapability.NETWORK_HOST,
            governance = CapabilityGovernance.INFORMATIONAL,
            support = CapabilitySupport.IMPLEMENTED,
            applyPolicy = CapabilityApplyPolicy.UNSUPPORTED
        ),
        CapabilityPolicy(
            capability = WorkspaceCapability.ROOT_EMULATION,
            governance = CapabilityGovernance.PROFILE_POLICY,
            support = CapabilitySupport.IMPLEMENTED,
            applyPolicy = CapabilityApplyPolicy.WORKSPACE_RESTART,
            sensitive = true
        ),
        CapabilityPolicy(
            capability = WorkspaceCapability.CUSTOM_BIND_MOUNTS,
            governance = CapabilityGovernance.PROFILE_POLICY,
            support = CapabilitySupport.PARTIAL,
            applyPolicy = CapabilityApplyPolicy.WORKSPACE_RESTART,
            sensitive = true
        ),
        CapabilityPolicy(
            capability = WorkspaceCapability.BACKGROUND_SERVICES,
            governance = CapabilityGovernance.INFORMATIONAL,
            support = CapabilitySupport.PARTIAL,
            applyPolicy = CapabilityApplyPolicy.UNSUPPORTED
        ),
        CapabilityPolicy(
            // WorkspaceMicSupervisor: Android `AudioRecord` capture into a guest
            // FIFO, with runtime `RECORD_AUDIO` permission. LIVE because enabling
            // or disabling installs/removes the guest routing immediately; the
            // Android permission is requested before enabling and re-checked by
            // both the resolver and the supervisor.
            capability = WorkspaceCapability.AUDIO_INPUT,
            governance = CapabilityGovernance.FEATURE_TOGGLE,
            support = CapabilitySupport.IMPLEMENTED,
            applyPolicy = CapabilityApplyPolicy.LIVE,
            requiresAndroidAuthorization = true,
            sensitive = true
        ),
        CapabilityPolicy(
            capability = WorkspaceCapability.BLUETOOTH_SCAN,
            governance = CapabilityGovernance.UNSUPPORTED,
            support = CapabilitySupport.PLANNED,
            applyPolicy = CapabilityApplyPolicy.ANDROID_PERMISSION_FLOW,
            requiresAndroidAuthorization = true,
            sensitive = true
        ),
        CapabilityPolicy(
            capability = WorkspaceCapability.BLUETOOTH_CONNECT,
            governance = CapabilityGovernance.UNSUPPORTED,
            support = CapabilitySupport.PLANNED,
            applyPolicy = CapabilityApplyPolicy.ANDROID_PERMISSION_FLOW,
            requiresAndroidAuthorization = true,
            sensitive = true
        ),
        CapabilityPolicy(
            capability = WorkspaceCapability.BLUETOOTH_ADVERTISE,
            governance = CapabilityGovernance.UNSUPPORTED,
            support = CapabilitySupport.PLANNED,
            applyPolicy = CapabilityApplyPolicy.ANDROID_PERMISSION_FLOW,
            requiresAndroidAuthorization = true,
            sensitive = true
        ),
        CapabilityPolicy(
            capability = WorkspaceCapability.LOCATION,
            governance = CapabilityGovernance.UNSUPPORTED,
            support = CapabilitySupport.PLANNED,
            applyPolicy = CapabilityApplyPolicy.ANDROID_PERMISSION_FLOW,
            requiresAndroidAuthorization = true,
            sensitive = true
        ),
        CapabilityPolicy(
            capability = WorkspaceCapability.CAMERA,
            governance = CapabilityGovernance.UNSUPPORTED,
            support = CapabilitySupport.UNSUPPORTED,
            applyPolicy = CapabilityApplyPolicy.UNSUPPORTED
        ),
        CapabilityPolicy(
            capability = WorkspaceCapability.USB,
            governance = CapabilityGovernance.UNSUPPORTED,
            support = CapabilitySupport.UNSUPPORTED,
            applyPolicy = CapabilityApplyPolicy.UNSUPPORTED
        )
    )

    private val byCapability: Map<WorkspaceCapability, CapabilityPolicy> =
        all.associateBy { it.capability }

    private val byFeatureId: Map<String, CapabilityPolicy> =
        all.mapNotNull { policy ->
            policy.capability.featureId?.let { it to policy }
        }.toMap()

    /** The definition for [capability]. Every enum entry must have one. */
    fun of(capability: WorkspaceCapability): CapabilityPolicy =
        byCapability.getValue(capability)

    /** The toggle-backed definition for a persisted feature id, or null. */
    fun forFeatureId(featureId: String?): CapabilityPolicy? =
        featureId?.let { byFeatureId[it] }
}
