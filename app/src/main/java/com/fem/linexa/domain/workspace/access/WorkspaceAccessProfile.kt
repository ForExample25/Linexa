package com.fem.linexa.domain.workspace.access

/**
 * A named starting point for a workspace's Linexa integration permissions.
 *
 * A profile is a **default layer**, not a second permission store: the existing
 * per-workspace `featureToggles` entry remains the user's explicit decision
 * wherever a toggle exists (ADR-40). [LEGACY] is the pre-profile state and must
 * reproduce today's built-in/archive defaults exactly (ADR-42).
 *
 * The ids are persisted in `WorkspaceMetadata.attributes` under
 * `linexa.access.profile`; they are stable and must not be renamed.
 */
enum class WorkspaceAccessProfile(
    val id: String,
    /**
     * Whether a new install may offer this profile. `Legacy` is deliberately
     * not offered: it exists only for workspaces created before profiles.
     */
    val offeredForNewInstalls: Boolean
) {
    /** Linexa integrations are off by default. Explicit opt-ins still win. */
    RESTRICTED("restricted", offeredForNewInstalls = true),

    /** Daily use: common integrations on, sensitive/server capabilities off. */
    RECOMMENDED("recommended", offeredForNewInstalls = true),

    /**
     * Advanced use. The implemented defaults are the same as [RECOMMENDED];
     * later phases add explicitly granted roots and capabilities.
     */
    EXTENDED("extended", offeredForNewInstalls = true),

    /**
     * A workspace created before access profiles existed, or one whose access
     * metadata is absent/unknown. Resolves to the current built-in/archive
     * defaults and persisted toggle map; never silently gains a profile.
     */
    LEGACY("legacy", offeredForNewInstalls = false);

    companion object {
        /**
         * Total, fail-safe lookup used on untrusted persisted data. An absent,
         * blank or unknown id resolves to [LEGACY], never to [EXTENDED].
         */
        fun fromId(raw: String?): WorkspaceAccessProfile =
            entries.firstOrNull { it.id == raw?.trim()?.lowercase() } ?: LEGACY

        /**
         * The lookup used by the persistence codec when it must distinguish a
         * recognised id from corrupt data. Returns null for absent/unknown;
         * callers then apply the documented fail-safe (Legacy).
         */
        fun fromStoredId(raw: String?): WorkspaceAccessProfile? {
            val normalized = raw?.trim()?.lowercase() ?: return null
            return entries.firstOrNull { it.id == normalized }
        }
    }
}
