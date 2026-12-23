package com.fem.linexa.data

import com.fem.linexa.domain.workspace.WorkspaceMetadata
import com.fem.linexa.domain.workspace.access.AndroidCapabilityState
import com.fem.linexa.domain.workspace.access.NoAndroidGates
import com.fem.linexa.domain.workspace.access.ProfileResolutionResult
import com.fem.linexa.domain.workspace.access.WorkspaceAccessPolicy
import com.fem.linexa.domain.workspace.access.WorkspaceAccessState

/**
 * The ONE profile-aware read path for a workspace's effective feature
 * toggles (Workspace Permission Profiles,).
 *
 * Every production reader — the workspace detail screen, the launch-time
 * feature reconciler and the runtime's Shared Storage/GPU checks — resolves
 * through this object, which in turn delegates the entire decision to
 * [WorkspaceAccessPolicy.resolve]. No reader re-implements precedence.
 *
 * The historical merge (`built-in < config.yaml < persisted toggles`) is
 * preserved for a workspace without valid access metadata: such a workspace
 * decodes as `Legacy`, and [WorkspaceAccessPolicy.resolve] reproduces that
 * merge exactly. A workspace with a persisted profile resolves
 * `profile defaults < explicit persisted overrides` instead; the persisted
 * map holds only explicit choices because creation never seeds profile
 * defaults into it.
 *
 * `archiveDefaults` is deliberately empty here. A persisted map written by
 * the pre-profile import/install paths already contains the archive/config
 * defaults merged in, so re-applying that layer at read time would duplicate
 * work and could resurrect archive values the profile is meant to replace.
 * The profile defaults are the live default layer for a profiled workspace.
 */
object WorkspaceFeatureResolution {

    /** Decodes the persisted access block for [attributes]. Total and fail-safe. */
    fun accessState(attributes: Map<String, String>): WorkspaceAccessState =
        WorkspaceAccessPolicy.fromAttributes(attributes)

    /** Decodes the persisted access block of [metadata]. */
    fun accessState(metadata: WorkspaceMetadata): WorkspaceAccessState =
        accessState(metadata.attributes)

    /**
     * The full resolution for [metadata], or the built-in/Legacy resolution
     * when it is null. This is the entry point the launch-policy factory uses:
     * it needs the per-capability decisions, not only the compatibility toggle
     * map, because `custom_bind_mounts` is a `PROFILE_POLICY` capability with
     * no feature-toggle id.
     */
    fun resolve(
        metadata: WorkspaceMetadata?,
        androidState: AndroidCapabilityState = NoAndroidGates
    ): ProfileResolutionResult =
        resolve(
            attributes = metadata?.attributes.orEmpty(),
            featureToggles = metadata?.featureToggles.orEmpty(),
            androidState = androidState
        )

    /**
     * The full resolution for an attributes/feature-toggle pair. Kept
     * map-based so callers that already hold the two fields (and tests) never
     * need to construct a whole [WorkspaceMetadata].
     */
    fun resolve(
        attributes: Map<String, String>,
        featureToggles: Map<String, Boolean>,
        androidState: AndroidCapabilityState = NoAndroidGates
    ): ProfileResolutionResult =
        WorkspaceAccessPolicy.resolve(
            access = accessState(attributes),
            featureToggles = featureToggles,
            builtinDefaults = WorkspaceContent.builtinFeatureDefaults,
            archiveDefaults = emptyMap(),
            androidState = androidState
        )

    /**
     * The effective toggle map for [metadata], or the built-in defaults when
     * it is null (the reconciler's fail-open path: a throwing repository read
     * means "apply built-in defaults", never "grant a profile").
     */
    fun effectiveToggles(
        metadata: WorkspaceMetadata?,
        androidState: AndroidCapabilityState = NoAndroidGates
    ): Map<String, Boolean> =
        resolve(metadata, androidState).effectiveToggles

    /**
     * The effective toggle map for an attributes/feature-toggle pair.
     *
     * Kept map-based so callers that already hold the two fields (and tests)
     * never need to construct a whole [WorkspaceMetadata].
     */
    fun effectiveToggles(
        attributes: Map<String, String>,
        featureToggles: Map<String, Boolean>,
        androidState: AndroidCapabilityState = NoAndroidGates
    ): Map<String, Boolean> =
        resolve(attributes, featureToggles, androidState).effectiveToggles
}
