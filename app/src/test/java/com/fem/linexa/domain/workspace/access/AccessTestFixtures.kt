package com.fem.linexa.domain.workspace.access

/**
 * Shared fixtures for the access-policy tests.
 *
 * The built-in map mirrors `WorkspaceContent.builtinFeatureDefaults` at the
 * time of writing; `FeatureToggleResolutionTest` pins the production catalog,
 * and `CapabilityPolicyRegistryTest` pins the feature-id mapping back to it.
 */
internal object AccessFixtures {

    val builtinDefaults: Map<String, Boolean> = linkedMapOf(
        "audio" to true,
        "mic" to false,
        "clipboard" to true,
        "open-url" to true,
        "ssh" to false,
        "notifications" to true,
        "storage" to true,
        "desktop" to false,
        "gpu" to false
    )

    /** An archive layer that differs from both built-ins and profile defaults. */
    val archiveDefaults: Map<String, Boolean> = linkedMapOf(
        "audio" to false,
        "ssh" to true,
        "theme_pack" to true
    )

    val nonLegacyProfiles: List<WorkspaceAccessProfile> = listOf(
        WorkspaceAccessProfile.RESTRICTED,
        WorkspaceAccessProfile.RECOMMENDED,
        WorkspaceAccessProfile.EXTENDED
    )

    val allProfiles: List<WorkspaceAccessProfile> = WorkspaceAccessProfile.entries

    val toggleFeatureIds: Set<String> = setOf(
        "audio",
        "mic",
        "clipboard",
        "notifications",
        "open-url",
        "storage",
        "ssh",
        "desktop",
        "gpu"
    )

    fun access(
        profile: WorkspaceAccessProfile,
        source: ProfileSource = ProfileSource.PERSISTED
    ): WorkspaceAccessState = WorkspaceAccessState(
        schemaVersion = WorkspaceAccessPolicy.ACCESS_SCHEMA_VERSION,
        profile = profile,
        profileSource = source
    )

    fun resolve(
        profile: WorkspaceAccessProfile,
        featureToggles: Map<String, Boolean> = emptyMap(),
        capabilityDefaults: Map<WorkspaceCapability, Boolean> = emptyMap(),
        androidState: AndroidCapabilityState = NoAndroidGates
    ): ProfileResolutionResult = WorkspaceAccessPolicy.resolve(
        access = access(profile),
        featureToggles = featureToggles,
        builtinDefaults = builtinDefaults,
        archiveDefaults = archiveDefaults,
        capabilityDefaults = capabilityDefaults,
        androidState = androidState
    )
}

/**
 * A controllable [AndroidCapabilityState] for pure resolver tests. It is a
 * test double only: no production adapter exists in.
 */
internal class FakeAndroidCapabilityState(
    private val supported: Set<WorkspaceCapability> = WorkspaceCapability.entries.toSet(),
    private val authorizations: Map<WorkspaceCapability, AuthorizationState> = emptyMap(),
    private val defaultAuthorization: AuthorizationState = AuthorizationState.NOT_REQUIRED,
    private val sdk: Int = 34
) : AndroidCapabilityState {

    override fun sdkInt(): Int = sdk

    override fun hasFeature(capability: WorkspaceCapability): Boolean =
        capability in supported

    override fun authorization(capability: WorkspaceCapability): AuthorizationState =
        authorizations[capability] ?: defaultAuthorization
}
