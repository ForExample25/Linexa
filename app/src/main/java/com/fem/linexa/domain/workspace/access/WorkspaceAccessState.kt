package com.fem.linexa.domain.workspace.access

/** Where the effective profile came from. */
enum class ProfileSource {
    /** Neither access key is present: a pre-profile workspace. */
    ABSENT,

    /** A valid schema + known profile id were persisted. */
    PERSISTED,

    /** A profile key was present but its id is not recognised. */
    UNKNOWN_PROFILE,

    /** A schema key was present but its version is not understood by this build. */
    UNSUPPORTED_SCHEMA,

    /**
     * A profile key was present without a schema key. It is ignored rather than
     * trusted: a half-written access block must not grant a profile.
     */
    PROFILE_WITHOUT_SCHEMA
}

/** Stable diagnostic codes; the UI will map these to localized text later. */
enum class AccessDiagnosticCode {
    UNKNOWN_PROFILE,
    UNSUPPORTED_SCHEMA,
    PROFILE_WITHOUT_SCHEMA,
    UNKNOWN_FEATURE_OVERRIDE,
    LEGACY_OVERRIDES_INFERRED
}

/**
 * A non-localized diagnostic emitted while decoding or resolving access state.
 * No user-facing string is produced in the domain layer.
 */
data class AccessDiagnostic(
    val code: AccessDiagnosticCode,
    val detail: String? = null
)

/**
 * The decoded, persisted access metadata for one workspace.
 *
 * It intentionally contains no capability decisions: those depend on the
 * current feature-toggle map, profile defaults, Android authorization and
 * device support, and are produced by
 * [com.fem.linexa.domain.workspace.access.WorkspaceAccessPolicy.resolve].
 *
 * A missing or unreadable block never becomes [WorkspaceAccessProfile.EXTENDED];
 * [profile] is always [WorkspaceAccessProfile.LEGACY] unless a valid schema and
 * profile were persisted.
 */
data class WorkspaceAccessState(
    val schemaVersion: Int = WorkspaceAccessPolicy.ACCESS_SCHEMA_VERSION,
    val profile: WorkspaceAccessProfile = WorkspaceAccessProfile.LEGACY,
    val profileSource: ProfileSource = ProfileSource.ABSENT,
    val diagnostics: List<AccessDiagnostic> = emptyList()
) {
    val isLegacy: Boolean
        get() = profile == WorkspaceAccessProfile.LEGACY
}
