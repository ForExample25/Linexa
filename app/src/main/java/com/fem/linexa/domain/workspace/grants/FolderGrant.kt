package com.fem.linexa.domain.workspace.grants

import kotlinx.serialization.Serializable

/**
 * The persisted folder-grant record.
 *
 * The record is deliberately small and contains no Android type. It is stored
 * as one versioned JSON attribute on the workspace row
 * ([FolderGrantCodec.KEY_GRANTS]); no Room migration is involved.
 *
 * There is intentionally **no `mode` field**. Read-only is deferred, and adding
 * it later must be a schema-version change rather than a silent
 * reinterpretation of stored data.
 *
 * @property id random UUID, never derived from the URI or the display name.
 * @property treeUri canonical tree URI. Never logged and never treated as a
 *   filesystem path.
 * @property treeAuthority provider authority, persisted and re-verified.
 * @property treeDocumentId provider tree document id, persisted and
 *   re-verified. Compared as an opaque value, never as a string prefix.
 * @property displayName last verified provider name, sanitized for display
 *   only. It is never used as a path.
 * @property guestSlug stable `[a-z0-9-]`, unique per workspace, immutable after
 *   creation.
 * @property state persisted subset only; runtime activity lives in
 *   [GrantRuntimeActivity].
 * @property lastErrorCode stable code only; never contains a path, URI or
 *   provider exception message.
 * @property mirrorBytes last measured local bytes, advisory until the sync
 *   engine measures again.
 */
@Serializable
data class FolderGrant(
    val id: String,
    val treeUri: String,
    val treeAuthority: String,
    val treeDocumentId: String,
    val displayName: String,
    val guestSlug: String,
    val createdAtEpochMs: Long,
    val lastVerifiedAtEpochMs: Long? = null,
    val lastPullAtEpochMs: Long? = null,
    val lastPushAtEpochMs: Long? = null,
    val state: GrantState,
    val lastErrorCode: String? = null,
    val mirrorBytes: Long = 0L,
    val pendingChangeCount: Int = 0,
    val conflictCount: Int = 0
) {
    /** Canonical identity used for every duplicate/overlap comparison. */
    val identity: TreeIdentity
        get() = TreeIdentity(treeAuthority, treeDocumentId)

    /** Whether this persisted state may be exposed at the next launch. */
    val isExposedAtLaunch: Boolean
        get() = state.isExposedAtLaunch
}

/**
 * The persisted states. `SYNCING`, `PUSHING`, `VERIFYING` and `REMOVING` are
 * runtime-only and deliberately absent here, so they can never be written as
 * an effective state by accident.
 */
@Serializable
enum class GrantState {
    /** Permission acquired; the initial pull has not completed. */
    PENDING,

    /** Permission verified; the last pull succeeded; no unrecovered journal. */
    ACTIVE,

    /** Last pull/push failed, but the permission and mirror are still valid. */
    DEGRADED,

    /**
     * Android persisted permission is missing or lacks write. Quarantine is
     * pending or retrying; the record is not exposed.
     */
    REVOKED,

    /**
     * Provider uninstalled/disabled, source missing, or removable volume
     * absent. The mirror is retained but not mounted.
     */
    UNAVAILABLE,

    /**
     * Mirror moved out of the bind path after revocation or explicit revoke.
     * The record is retained for Remove/Reconnect and still counts in the
     * workspace ledger.
     */
    QUARANTINED;

    /** Only a verified or explicitly stale-but-valid mirror is mountable. */
    val isExposedAtLaunch: Boolean
        get() = this == ACTIVE || this == DEGRADED
}

/**
 * Runtime activity is never persisted. A caller may show it, but it must not
 * be serialized into [FolderGrant.state].
 */
enum class GrantRuntimeActivity {
    IDLE,
    SYNCING,
    PUSHING,
    VERIFYING,
    REMOVING
}

/**
 * The canonical identity of a SAF tree.
 *
 * Provider document ids are opaque. Equality of this pair is the only valid
 * duplicate test; raw `content://` strings, path suffixes and string prefixes
 * are never compared.
 */
data class TreeIdentity(
    val authority: String,
    val documentId: String
) {
    init {
        require(authority.isNotBlank()) { "authority must not be blank" }
        require(documentId.isNotBlank()) { "documentId must not be blank" }
    }
}
