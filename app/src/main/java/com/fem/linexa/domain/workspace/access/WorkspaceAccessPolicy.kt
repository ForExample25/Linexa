package com.fem.linexa.domain.workspace.access

/**
 * The single pure access-policy entry point for workspace permission profiles.
 *
 *  scope: decode the persisted access block, resolve profile defaults
 * against explicit feature overrides, and produce a non-destructive profile
 * change plan. It does not read or write Room, talk to Android, build launch
 * argv, or render UI. Existing readers keep using `featureToggles`;
 * wires them to [resolve].
 *
 * Persistence is versioned in `WorkspaceMetadata.attributes` (ADR-41):
 * - [KEY_SCHEMA] = [ACCESS_SCHEMA_VERSION]
 * - [KEY_PROFILE] = one of [WorkspaceAccessProfile.id]
 *
 * A missing/unknown/corrupt block resolves to [WorkspaceAccessProfile.LEGACY],
 * never to [WorkspaceAccessProfile.EXTENDED] (ADR-42).
 */
object WorkspaceAccessPolicy {

    const val ACCESS_SCHEMA_VERSION: Int = 1

    const val KEY_SCHEMA: String = "linexa.access.schema"
    const val KEY_PROFILE: String = "linexa.access.profile"

    /**
     * The implemented profile defaults, in the existing `featureToggles`
     * vocabulary. Desktop is deliberately absent: it stays capability-driven
     * (`Auto (rootfs)`), not profile-forced. Legacy is not stored here because
     * its defaults are the built-in/archive layer supplied by the caller.
     */
    private val recommendedDefaults: Map<String, Boolean> = linkedMapOf(
        "audio" to true,
        "mic" to false,
        "clipboard" to true,
        "notifications" to true,
        "open-url" to true,
        "storage" to true,
        "ssh" to false,
        "gpu" to false
    )

    private val restrictedDefaults: Map<String, Boolean> =
        recommendedDefaults.mapValues { false }

    /** Decode the persisted access block. Total and fail-safe. */
    fun fromAttributes(attributes: Map<String, String>): WorkspaceAccessState {
        val schemaRaw = attributes[KEY_SCHEMA]
        val profileRaw = attributes[KEY_PROFILE]

        if (schemaRaw == null && profileRaw == null) {
            return WorkspaceAccessState()
        }

        if (schemaRaw == null) {
            if (profileRaw.isNullOrBlank()) return WorkspaceAccessState()
            return WorkspaceAccessState(
                profileSource = ProfileSource.PROFILE_WITHOUT_SCHEMA,
                diagnostics = listOf(
                    AccessDiagnostic(
                        AccessDiagnosticCode.PROFILE_WITHOUT_SCHEMA,
                        detail = profileRaw
                    )
                )
            )
        }

        val schema = schemaRaw.trim().toIntOrNull()
        if (schema != ACCESS_SCHEMA_VERSION) {
            return WorkspaceAccessState(
                profileSource = ProfileSource.UNSUPPORTED_SCHEMA,
                diagnostics = listOf(
                    AccessDiagnostic(
                        AccessDiagnosticCode.UNSUPPORTED_SCHEMA,
                        detail = schemaRaw
                    )
                )
            )
        }

        if (profileRaw.isNullOrBlank()) {
            // A schema alone is a half-written block, not a permission to
            // invent a profile. Resolve as Legacy.
            return WorkspaceAccessState(profileSource = ProfileSource.ABSENT)
        }

        val profile = WorkspaceAccessProfile.fromStoredId(profileRaw)
            ?: return WorkspaceAccessState(
                profileSource = ProfileSource.UNKNOWN_PROFILE,
                diagnostics = listOf(
                    AccessDiagnostic(
                        AccessDiagnosticCode.UNKNOWN_PROFILE,
                        detail = profileRaw
                    )
                )
            )

        return WorkspaceAccessState(
            schemaVersion = ACCESS_SCHEMA_VERSION,
            profile = profile,
            profileSource = ProfileSource.PERSISTED
        )
    }

    /**
     * Encode an explicit profile choice. Callers write the result through the
     * merge-preserving repository API; this object never writes a row.
     */
    fun attributesFor(profile: WorkspaceAccessProfile): Map<String, String> = mapOf(
        KEY_SCHEMA to ACCESS_SCHEMA_VERSION.toString(),
        KEY_PROFILE to profile.id
    )

    /**
     * Defaults for [profile] in the `featureToggles` vocabulary.
     *
     * [legacyDefaults] is required only for [WorkspaceAccessProfile.LEGACY]:
     * it is the built-in + `config.yaml` layer that pre-profile workspaces
     * already persist. For every other profile the result is the fixed
     * implemented table. Desktop is never included.
     */
    fun profileDefaults(
        profile: WorkspaceAccessProfile,
        legacyDefaults: Map<String, Boolean> = emptyMap()
    ): Map<String, Boolean> = when (profile) {
        WorkspaceAccessProfile.LEGACY -> LinkedHashMap(legacyDefaults)
        WorkspaceAccessProfile.RESTRICTED -> LinkedHashMap(restrictedDefaults)
        WorkspaceAccessProfile.RECOMMENDED,
        WorkspaceAccessProfile.EXTENDED -> LinkedHashMap(recommendedDefaults)
    }

    /**
     * The map a newly created workspace should persist.
     *
     * Non-Legacy profiles store **only explicit overrides**, so creation starts
     * empty: profile defaults are resolved at read time and are never copied
     * into `featureToggles` (ADR-40). Legacy stores the historical full
     * defaults-merged map unchanged (ADR-42). calls this from the
     * install/import paths; only defines and tests it.
     */
    fun initialFeatureToggles(
        profile: WorkspaceAccessProfile,
        legacyDefaults: Map<String, Boolean>
    ): Map<String, Boolean> =
        if (profile == WorkspaceAccessProfile.LEGACY) {
            LinkedHashMap(legacyDefaults)
        } else {
            emptyMap()
        }

    /**
     * Resolve effective intent and policy state for every known capability.
     *
     * Precedence for a toggle-backed capability is:
     * `built-in < config.yaml < profile < persisted explicit toggle`, then
     * Android authorization and device support as subtract-only gates. For
     * `Legacy`, the historical `built-in < config.yaml < persisted` merge is
     * reproduced exactly and no override is claimed.
     */
    fun resolve(
        access: WorkspaceAccessState,
        featureToggles: Map<String, Boolean>,
        builtinDefaults: Map<String, Boolean>,
        archiveDefaults: Map<String, Boolean> = emptyMap(),
        capabilityDefaults: Map<WorkspaceCapability, Boolean> = emptyMap(),
        androidState: AndroidCapabilityState = NoAndroidGates,
        policies: List<CapabilityPolicy> = CapabilityPolicies.all
    ): ProfileResolutionResult {
        val legacyDefaults = merge(builtinDefaults, archiveDefaults)
        val profileDefaults = profileDefaults(access.profile, legacyDefaults)
        val togglePolicies = policies.filter { it.governance == CapabilityGovernance.FEATURE_TOGGLE }
        val knownFeatureIds = togglePolicies
            .mapNotNull { it.capability.featureId }
            .toSet()

        val recognizedOverrides = LinkedHashMap<String, Boolean>()
        val unrecognizedOverrides = LinkedHashMap<String, Boolean>()
        if (!access.isLegacy) {
            // A profiled workspace stores only explicit overrides. A Legacy
            // workspace stores the historical full map, including keys from
            // other builds, so it is not split here (and is never diagnosed).
            featureToggles.forEach { (featureId, enabled) ->
                if (featureId in knownFeatureIds) {
                    recognizedOverrides[featureId] = enabled
                } else {
                    unrecognizedOverrides[featureId] = enabled
                }
            }
        }

        val effectiveToggles = if (access.isLegacy) {
            // Exact historical merge: built-in < config < persisted, unknown
            // keys carried through losslessly for backward compatibility.
            merge(legacyDefaults, featureToggles)
        } else {
            val resolved = LinkedHashMap<String, Boolean>(profileDefaults)
            // Keep every known toggle-backed id present, including Desktop
            // (capability-driven) and future ids not yet in profileDefaults.
            // An absent profile default is off, never inherited from an
            // archive (fail closed).
            togglePolicies.forEach { policy ->
                val featureId = policy.capability.featureId ?: return@forEach
                if (!resolved.containsKey(featureId)) {
                    resolved[featureId] = capabilityDefaults[policy.capability] ?: false
                }
            }
            // Only explicit overrides are persisted for a profiled workspace;
            // unknown keys are diagnosed and never become effective.
            resolved.putAll(recognizedOverrides)
            resolved
        }

        val decisions = LinkedHashMap<WorkspaceCapability, CapabilityDecision>()
        policies.forEach { policy ->
            val capability = policy.capability
            val featureId = capability.featureId
            val persistedValue = featureId?.let { featureToggles[it] }
            val hasOverride = !access.isLegacy && featureId != null && persistedValue != null
            val profileDefault =
                if (!access.isLegacy && policy.governance == CapabilityGovernance.FEATURE_TOGGLE) {
                    featureId?.let { profileDefaults[it] }
                } else {
                    null
                }
            val capabilityDefault =
                if (policy.governance == CapabilityGovernance.FEATURE_TOGGLE) {
                    capabilityDefaults[capability]
                } else {
                    null
                }

            val effectiveIntent = when (policy.governance) {
                CapabilityGovernance.FEATURE_TOGGLE -> when {
                    access.isLegacy -> featureId?.let { effectiveToggles[it] } ?: false
                    persistedValue != null -> persistedValue
                    profileDefault != null -> profileDefault
                    else -> capabilityDefault ?: false
                }

                CapabilityGovernance.PROFILE_POLICY -> profilePolicyAllows(
                    capability = capability,
                    profile = access.profile
                )

                CapabilityGovernance.INFORMATIONAL -> true
                CapabilityGovernance.UNSUPPORTED -> false
            }

            val authorization = if (policy.requiresAndroidAuthorization) {
                androidState.authorization(capability)
            } else {
                AuthorizationState.NOT_REQUIRED
            }
            val deviceSupported = androidState.hasFeature(capability)
            val customized = hasOverride &&
                profileDefault != null &&
                persistedValue != profileDefault

            decisions[capability] = CapabilityDecision(
                policy = policy,
                profileDefault = profileDefault,
                capabilityDefault = capabilityDefault,
                persistedValue = persistedValue,
                hasOverride = hasOverride,
                customized = customized,
                androidAuthorization = authorization,
                effectiveIntent = effectiveIntent,
                effective = effectiveState(
                    policy = policy,
                    intent = effectiveIntent,
                    hasOverride = hasOverride,
                    persistedValue = persistedValue,
                    authorization = authorization,
                    deviceSupported = deviceSupported
                )
            )
        }

        val diagnostics = buildList {
            addAll(access.diagnostics)
            unrecognizedOverrides.keys.forEach { featureId ->
                add(
                    AccessDiagnostic(
                        AccessDiagnosticCode.UNKNOWN_FEATURE_OVERRIDE,
                        detail = featureId
                    )
                )
            }
        }

        return ProfileResolutionResult(
            access = access,
            effectiveToggles = effectiveToggles,
            decisions = decisions,
            overrides = if (access.isLegacy) {
                emptyList()
            } else {
                FeatureOverride.fromExplicitToggles(recognizedOverrides)
            },
            unrecognizedOverrides = unrecognizedOverrides,
            customized = decisions.values.any { it.customized },
            diagnostics = diagnostics
        )
    }

    /**
     * Build a non-destructive profile change proposal.
     *
     * Explicit overrides are preserved; only the default layer changes. No
     * write happens here and no override is silently deleted. A `Legacy`
     * source has no way to mark seeded values as choices, so only entries that
     * differ from the legacy default layer are preserved; this is reported by
     * [ProfileChangePlan.inferredLegacyOverrides].
     *
     * [clearOverrides] is the explicit "reset to the new profile defaults"
     * action from the confirmation dialog. It applies to every source and to
     * a no-op profile change, because it is the user's explicit consent to
     * discard explicit choices. Without it, a Legacy source keeps only the
     * inferred values so a transition does not silently discard the only
     * evidence of a manual change.
     */
    fun planProfileChange(
        current: WorkspaceAccessState,
        targetProfile: WorkspaceAccessProfile,
        featureToggles: Map<String, Boolean>,
        builtinDefaults: Map<String, Boolean>,
        archiveDefaults: Map<String, Boolean> = emptyMap(),
        capabilityDefaults: Map<WorkspaceCapability, Boolean> = emptyMap(),
        androidState: AndroidCapabilityState = NoAndroidGates,
        clearOverrides: Boolean = false,
        policies: List<CapabilityPolicy> = CapabilityPolicies.all
    ): ProfileChangePlan {
        val legacyDefaults = merge(builtinDefaults, archiveDefaults)
        val changing = targetProfile != current.profile
        val inferred = changing && current.isLegacy && !clearOverrides
        val persistedToggles = when {
            clearOverrides -> emptyMap()
            current.isLegacy && changing ->
                inferredLegacyOverrides(featureToggles, legacyDefaults)
            else -> featureToggles
        }
        val target = WorkspaceAccessState(
            schemaVersion = ACCESS_SCHEMA_VERSION,
            profile = targetProfile,
            profileSource = ProfileSource.PERSISTED
        )

        val currentResult = resolve(
            access = current,
            featureToggles = featureToggles,
            builtinDefaults = builtinDefaults,
            archiveDefaults = archiveDefaults,
            capabilityDefaults = capabilityDefaults,
            androidState = androidState,
            policies = policies
        )
        val proposedResult = resolve(
            access = target,
            featureToggles = persistedToggles,
            builtinDefaults = builtinDefaults,
            archiveDefaults = archiveDefaults,
            capabilityDefaults = capabilityDefaults,
            androidState = androidState,
            policies = policies
        )

        val changed = (currentResult.decisions.keys + proposedResult.decisions.keys)
            .mapNotNull { capability ->
                val before = currentResult.decisions[capability] ?: return@mapNotNull null
                val after = proposedResult.decisions[capability] ?: return@mapNotNull null
                if (before.effective != after.effective ||
                    before.effectiveIntent != after.effectiveIntent ||
                    before.customized != after.customized
                ) {
                    CapabilityChange(capability, before, after)
                } else {
                    null
                }
            }

        val proposedDiagnostics = if (inferred) {
            proposedResult.diagnostics + AccessDiagnostic(
                AccessDiagnosticCode.LEGACY_OVERRIDES_INFERRED
            )
        } else {
            proposedResult.diagnostics
        }

        return ProfileChangePlan(
            from = current,
            target = target,
            current = currentResult,
            proposed = proposedResult.copy(diagnostics = proposedDiagnostics),
            changed = changed,
            persistedToggles = persistedToggles,
            inferredLegacyOverrides = inferred
        )
    }

    /**
     * Only the profile policy rows without a per-workspace toggle are decided
     * here. Everything else is toggle-backed, informational or unsupported.
     *
     * `Legacy` keeps the historical allow decision so an existing workspace is
     * not silently stripped of its configured binds. The actual host paths are
     * still validated by the launch policy's bind allowlist (ADR-43), so
     * "allowed by the profile" never means "any arbitrary host path".
     */
    private fun profilePolicyAllows(
        capability: WorkspaceCapability,
        profile: WorkspaceAccessProfile
    ): Boolean = when (capability) {
        WorkspaceCapability.CUSTOM_BIND_MOUNTS ->
            profile != WorkspaceAccessProfile.RESTRICTED
        WorkspaceCapability.ROOT_EMULATION ->
            // Root-first terminal policy (2026-12-23): every newly created
            // interactive terminal starts as guest root (`proot -0`), so
            // guest root emulation is available in every profile. This is
            // guest UID 0 inside PRoot, not Android root; it grants no host
            // privilege and does not change Android app sandboxing. The
            // profile still gates integrations (audio, clipboard, SSH, binds,
            // GPU, etc.) below.
            true
        else -> false
    }

    /** Operation-layer gate for root-emulated sessions and the sudo bridge. */
    fun rootEmulationAllowed(profile: WorkspaceAccessProfile): Boolean =
        profilePolicyAllows(WorkspaceCapability.ROOT_EMULATION, profile)

    /** Whether this profile may use custom bind mounts (still path-validated). */
    fun customBindMountsAllowed(profile: WorkspaceAccessProfile): Boolean =
        profilePolicyAllows(WorkspaceCapability.CUSTOM_BIND_MOUNTS, profile)

    private fun effectiveState(
        policy: CapabilityPolicy,
        intent: Boolean,
        hasOverride: Boolean,
        persistedValue: Boolean?,
        authorization: AuthorizationState,
        deviceSupported: Boolean
    ): EffectiveCapabilityState {
        if (!deviceSupported) return EffectiveCapabilityState.UNSUPPORTED
        if (policy.governance == CapabilityGovernance.UNSUPPORTED ||
            policy.support == CapabilitySupport.PLANNED ||
            policy.support == CapabilitySupport.UNSUPPORTED
        ) {
            return EffectiveCapabilityState.UNSUPPORTED
        }

        if (policy.governance == CapabilityGovernance.INFORMATIONAL) {
            return if (intent) {
                EffectiveCapabilityState.ENABLED
            } else {
                EffectiveCapabilityState.UNSUPPORTED
            }
        }

        if (!intent) {
            return when (policy.governance) {
                CapabilityGovernance.PROFILE_POLICY -> EffectiveCapabilityState.DENIED_BY_PROFILE
                CapabilityGovernance.FEATURE_TOGGLE ->
                    if (hasOverride && persistedValue == false) {
                        EffectiveCapabilityState.DISABLED_BY_USER
                    } else {
                        EffectiveCapabilityState.DISABLED_BY_DEFAULT
                    }

                else -> EffectiveCapabilityState.UNSUPPORTED
            }
        }

        if (!policy.requiresAndroidAuthorization) {
            return EffectiveCapabilityState.ENABLED
        }
        return when (authorization) {
            // NOT_REQUIRED is a valid answer from an adapter that knows the
            // current SDK needs no runtime permission (for example
            // notifications before API 33).
            AuthorizationState.GRANTED,
            AuthorizationState.NOT_REQUIRED -> EffectiveCapabilityState.ENABLED

            AuthorizationState.DENIED -> EffectiveCapabilityState.ANDROID_PERMISSION_DENIED
            AuthorizationState.NOT_GRANTED,
            AuthorizationState.UNKNOWN -> EffectiveCapabilityState.WAITING_FOR_ANDROID_PERMISSION
        }
    }

    private fun inferredLegacyOverrides(
        featureToggles: Map<String, Boolean>,
        legacyDefaults: Map<String, Boolean>
    ): Map<String, Boolean> = featureToggles.filter { (featureId, enabled) ->
        legacyDefaults[featureId] != enabled
    }

    private fun merge(
        defaults: Map<String, Boolean>,
        overrides: Map<String, Boolean>
    ): Map<String, Boolean> {
        val result = LinkedHashMap<String, Boolean>(defaults.size + overrides.size)
        result.putAll(defaults)
        result.putAll(overrides)
        return result
    }
}
