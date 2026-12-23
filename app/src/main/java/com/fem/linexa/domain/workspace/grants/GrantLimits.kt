package com.fem.linexa.domain.workspace.grants

/**
 * The provisional limits, kept in one place so policy, persistence and
 * the future sync engine cannot drift apart.
 *
 * These are ceilings, not entitlements. A caller that exceeds one receives a
 * typed refusal; nothing here evicts, deletes or compresses user data.
 */
object GrantLimits {

    /** Bounds the attribute JSON, mounts, UI rows and sync fan-out. */
    const val MAX_GRANTS_PER_WORKSPACE: Int = 8

    /** One provider file. Larger files are skipped, not partially copied. */
    const val MAX_FILE_BYTES: Long = 256L * 1024L * 1024L

    /** One grant's complete local footprint inside the workspace ledger. */
    const val MAX_GRANT_BYTES: Long = 2L * 1024L * 1024L * 1024L

    /**
     * One workspace's hard local ledger: active mirrors + quarantine +
     * manifest/journal + local temporary files. Provider-side staged upload
     * documents are tracked separately in the journal.
     */
    const val MAX_WORKSPACE_LEDGER_BYTES: Long = 4L * 1024L * 1024L * 1024L

    /** Bounds manifest size, scan time and cycle-detection memory. */
    const val MAX_ENTRIES_PER_GRANT: Int = 20_000

    /** Deeper provider trees are pathological; deeper entries are skipped. */
    const val MAX_DIRECTORY_DEPTH: Int = 32

    /** Stored display-name ceiling in UTF-8 bytes. */
    const val MAX_DISPLAY_NAME_BYTES: Int = 200

    /** One mirror-relative path ceiling in UTF-8 bytes. */
    const val MAX_PATH_BYTES: Int = 1_024

    /** One conflict storm is bounded; both sides are kept past the limit. */
    const val MAX_CONFLICT_COPIES_PER_SYNC: Int = 50

    /** Free-space headroom: the smaller of this and 5% of the volume. */
    const val FREE_SPACE_HEADROOM_BYTES: Long = 256L * 1024L * 1024L

    /** Free-space headroom percentage of the volume. */
    const val FREE_SPACE_HEADROOM_PERCENT: Long = 5L

    /** Defensive ceiling for a persisted tree URI. */
    const val MAX_TREE_URI_BYTES: Int = 4_096

    /** Defensive ceiling for a provider tree document id. */
    const val MAX_DOCUMENT_ID_BYTES: Int = 2_048
}
