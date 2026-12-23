package com.fem.linexa.service.runtime.policy

/**
 * Stable, non-localized diagnostic vocabulary for the workspace launch policy.
 *
 *  keeps every reason a capability or a custom bind was not applied as
 * a typed value. The service layer must never build an English sentence for
 * these: the UI/localization layer maps [code] to a string resource, while
 * logs and the health registry carry only the code name, the bind index, the
 * guest path and a hashed source reference. A raw host path is never stored
 * here, so a diagnostic cannot leak the app's private storage layout.
 */
enum class LaunchDiagnosticCode {
    /** The workspace metadata read failed; optional launch features fail closed. */
    POLICY_RESOLUTION_FAILED,

    /** The access codec/resolver produced a diagnostic (unknown profile, bad schema, ...). */
    ACCESS_POLICY_DIAGNOSTIC,

    /** A capability the launch path needs has no decision in the registry. */
    CAPABILITY_DECISION_MISSING,

    /** Shared Storage resolved off (profile default or explicit user choice). */
    SHARED_STORAGE_DISABLED,

    /** Shared Storage resolved to an unsupported state; the mount is omitted. */
    SHARED_STORAGE_UNSUPPORTED,

    /** GPU acceleration resolved off (profile default or explicit user choice). */
    GPU_DISABLED,

    /** GPU acceleration resolved to an unsupported state; no GPU env is merged. */
    GPU_UNSUPPORTED,

    /** The selected profile denies custom bind mounts. */
    BIND_DENIED_BY_PROFILE,

    /** Custom bind mounts have no supported implementation in this build. */
    BIND_DENIED_UNSUPPORTED,

    /** The configured host path was blank. */
    BIND_SOURCE_EMPTY,

    /** The configured host path was not absolute. */
    BIND_SOURCE_NOT_ABSOLUTE,

    /** The configured host path was malformed (NUL, whitespace, colon, invalid path). */
    BIND_SOURCE_INVALID,

    /** The configured host path contained a `..` segment. */
    BIND_SOURCE_TRAVERSAL,

    /** The configured host path does not exist or cannot be resolved. */
    BIND_SOURCE_MISSING,

    /** The source exists but is not a regular file or directory (socket, FIFO, ...). */
    BIND_SOURCE_SPECIAL_FILE,

    /** The source is a credential/key path and is never exposed to a guest. */
    BIND_SOURCE_CREDENTIAL,

    /** The source is inside the app's private files/cache tree. */
    BIND_SOURCE_APP_PRIVATE,

    /** The source is inside the app's workspaces tree (another or the same workspace). */
    BIND_SOURCE_OTHER_WORKSPACE,

    /** The source is under a denied system root (`/data`, `/storage`, `/sdcard`, `/mnt`, ...). */
    BIND_SOURCE_DENIED_ROOT,

    /** The source is outside the single allowed bind root. */
    BIND_SOURCE_OUTSIDE_ALLOWED_ROOT,

    /** The allowed bind root is unavailable, so no custom source can be accepted. */
    BIND_SOURCE_ALLOWLIST_UNAVAILABLE,

    /** A path lexically inside the allowed root resolved outside it through a symlink. */
    BIND_SOURCE_SYMLINK_ESCAPE,

    /** The guest destination was blank, relative, malformed or contained `..`. */
    BIND_GUEST_INVALID,

    /** The guest destination is `/` or a launch-owned mount point. */
    BIND_GUEST_RESERVED,

    /** A later bind reused a guest destination already accepted; the first wins. */
    BIND_DUPLICATE_GUEST
}

/** How much a diagnostic should affect the workspace's observable health. */
enum class LaunchDiagnosticSeverity {
    /** Normal state (for example Shared Storage off by profile); not degraded. */
    INFO,

    /** The launch proceeds, but an optional feature or bind was dropped. */
    DEGRADED,

    /** Policy resolution failed and every optional launch feature is off. */
    ERROR
}

/**
 * One typed launch-policy diagnostic.
 *
 * [bindIndex] is the index in the persisted `config.yaml` bind list, so a user
 * can find the offending entry. [guestPath] is a guest path (not host-private).
 * [sourceRef] is a short SHA-256 reference to the source path; it is stable
 * for correlation but cannot be reversed into the absolute host path.
 * [detailCode] carries an enum name from the domain resolver or the effective
 * capability state; it is never prose.
 */
data class LaunchDiagnostic(
    val code: LaunchDiagnosticCode,
    val severity: LaunchDiagnosticSeverity,
    val bindIndex: Int? = null,
    val guestPath: String? = null,
    val sourceRef: String? = null,
    val detailCode: String? = null
)
