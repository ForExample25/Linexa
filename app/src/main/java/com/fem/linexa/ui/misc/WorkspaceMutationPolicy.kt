package com.fem.linexa.ui.misc

import android.content.Context
import androidx.annotation.StringRes
import com.fem.linexa.R
import com.fem.linexa.core.i18n.linexaString
import com.fem.linexa.ui.misc.LinexaDocumentsMapping.Decoded

/**
 * Answers "may a SAF client mutate this document right now?".
 *
 * ## Why this is a separate, framework-free object
 *
 * [LinexaDocumentsProvider] is an Android shell that needs a live Hilt graph.
 * The destructive policy is the part that must never drift between
 * `createDocument`, `deleteDocument`, `renameDocument` and writable
 * `openDocument`, so it lives here where every branch is a plain JVM test.
 *
 * ## Policy (2026-12 rework)
 *
 * The previous rule refused **every** mutation under a `Starting`, `Running`
 * or `Stopping` workspace. That made the Android Files integration useless
 * for its main purpose: copying a photo or a ZIP into a project while the
 * workspace is running. The restriction was protecting rootfs integrity and
 * the launch-time write window — but those concerns only apply to **system**
 * paths.
 *
 * Linexa's own rootfs integrity classifier (`RootfsOwnershipClassifier`)
 * treats `/home`, `/root`, `/tmp` and `/var/tmp` as user data / mutable
 * runtime state and skips their subtrees entirely, and PRoot's fake-id layer
 * maps app-owned host files to the guest identity (see
 * `WorkspaceHomeLayout`'s ownership note). Writing a user file into a running
 * workspace is therefore exactly what a terminal `cp` does — no ownership can
 * diverge and no verified system file changes.
 *
 * | Path | Inactive workspace | Active workspace |
 * |---|---|---|
 * | Workspace list root (virtual) | Refused | Refused |
 * | Workspace rootfs root (`containers:<id>`) | Refused (use the app) | Refused |
 * | `/home/...`, `/root/...`, `/tmp/...`, `/var/tmp/...` | Allowed | **Allowed** (user data) |
 * | Structural user-data root itself (`/home`, `/home/<user>`, `/root`, `/tmp`) | Delete/rename refused | Delete/rename refused |
 * | `/mnt/shared/...` | Allowed | Allowed (host-mapped shared folder) |
 * | Everything else (system) | Allowed | Refused (rootfs integrity) |
 * | Any PRoot bind-mounted prefix | Refused | Refused |
 * | `Public` root | Create allowed, rename/delete refused | Same |
 * | `Public` children | Allowed | Allowed |
 *
 * The rootfs root is refused even when the workspace is inactive: deleting it
 * through SAF would leave the database row behind and turn a healthy
 * workspace into `Broken`. The app's Delete action is the only path that
 * coordinates the runtime stop, the disk tree and the row.
 *
 * "Active" includes `Starting`, `Running` and `Stopping`; a teardown is still
 * touching the tree, so it is not safe to mutate system files inside it.
 *
 * ## Localization
 *
 * [Decision.Refused.reason] remains the canonical English text (the JVM tests
 * assert its wording). It also carries an optional [Decision.Refused.reasonRes]
 * and arguments so the provider can render the same refusal in the user's
 * selected language via [Decision.Refused.localizedReason].
 */
object WorkspaceMutationPolicy {

    /** The SAF operation being attempted. Reads are never checked here. */
    enum class Mutation { CREATE, DELETE, RENAME, WRITE }

    /** How a guest path is treated while its workspace is running. */
    enum class Scope {
        /** User data / mutable runtime state: safe to write while running. */
        USER_DATA,

        /** Rootfs-managed system state: requires a stopped workspace. */
        SYSTEM
    }

    sealed interface Decision {
        /** @param scope what the path was classified as (for diagnostics). */
        data class Allowed(val scope: Scope = Scope.USER_DATA) : Decision

        data class Refused(
            val reason: String,
            @StringRes val reasonRes: Int? = null,
            val args: List<Any> = emptyList()
        ) : Decision {
            /** Resource-backed text when available, English contract otherwise. */
            fun localizedReason(context: Context): String =
                reasonRes?.let { context.linexaString(it, *args.toTypedArray()) } ?: reason
        }
    }

    /** Liveness query, abstracted so the policy can be tested without a service. */
    fun interface WorkspaceLiveness {
        fun isActive(workspaceId: String): Boolean
    }

    /**
     * Whether a guest-relative path is served by a PRoot bind mount this app
     * cannot write host-side (excluding `/mnt/shared`, which is mapped to the
     * real external folder).
     */
    fun interface BindMountQuery {
        fun isBindMounted(workspaceId: String, relativeSegments: List<String>): Boolean
    }

    private val NO_BINDS = BindMountQuery { _, _ -> false }

    fun check(
        documentId: String,
        mutation: Mutation,
        liveness: WorkspaceLiveness,
        bindMounts: BindMountQuery = NO_BINDS
    ): Decision {
        val decoded = LinexaDocumentsMapping.decode(documentId)
            ?: return Decision.Refused(
                reason = "Unknown document ID: $documentId",
                reasonRes = R.string.saf_refused_unknown_document,
                args = listOf(documentId)
            )
        return when (decoded) {
            Decoded.ContainersRoot -> Decision.Refused(
                reason = "The Linexa workspace list is read-only; open a workspace to change its files.",
                reasonRes = R.string.saf_refused_workspace_list_read_only
            )

            is Decoded.Workspace -> {
                // The rootfs root itself is never deletable/renameable through
                // SAF: a delete here would orphan the database row, and a
                // rename would detach the runtime's rootfs path. Creating a
                // child *inside* it is a normal copy-into-workspace operation;
                // it lands in `/` (system scope), so it follows the same
                // running-workspace rule as any other system path.
                when {
                    mutation == Mutation.CREATE && liveness.isActive(decoded.workspaceId) ->
                        Decision.Refused(
                            reason = "This workspace is running. Files can only be added to its " +
                                "root while it is stopped — use a folder such as /home or /tmp instead.",
                            reasonRes = R.string.saf_refused_workspace_running_system
                        )
                    mutation == Mutation.CREATE -> Decision.Allowed(Scope.SYSTEM)
                    else -> Decision.Refused(
                        reason = "A workspace's root filesystem cannot be changed through Files. " +
                            "Use the Linexa app to delete or repair the workspace.",
                        reasonRes = R.string.saf_refused_rootfs_immutable
                    )
                }
            }

            is Decoded.ContainersFile -> {
                val segments = decoded.relativeSegments
                if (bindMounts.isBindMounted(decoded.workspaceId, segments)) {
                    Decision.Refused(
                        reason = "'/${segments.joinToString("/")}' is provided by the running " +
                            "Linux environment and cannot be changed through Files.",
                        reasonRes = R.string.saf_refused_bind_mount,
                        args = listOf("/" + segments.joinToString("/"))
                    )
                } else {
                    val scope = scopeOf(segments)
                    val active = liveness.isActive(decoded.workspaceId)
                    if (active && scope == Scope.SYSTEM) {
                        Decision.Refused(
                            reason = "This workspace is running. System files can only be changed " +
                                "while it is stopped — use your home folder or /tmp instead.",
                            reasonRes = R.string.saf_refused_workspace_running_system
                        )
                    } else if (isStructuralRoot(segments) &&
                        (mutation == Mutation.DELETE || mutation == Mutation.RENAME)
                    ) {
                        Decision.Refused(
                            reason = "Structural folders such as /${segments.joinToString("/")} " +
                                "cannot be renamed or deleted through Files.",
                            reasonRes = R.string.saf_refused_structural_directory,
                            args = listOf("/" + segments.joinToString("/"))
                        )
                    } else {
                        Decision.Allowed(scope)
                    }
                }
            }

            Decoded.PublicRoot -> {
                if (mutation == Mutation.CREATE) {
                    Decision.Allowed(Scope.USER_DATA)
                } else {
                    Decision.Refused(
                        reason = "The Public root cannot be renamed or deleted; change its contents instead.",
                        reasonRes = R.string.saf_refused_public_root_fixed
                    )
                }
            }

            is Decoded.PublicFile -> Decision.Allowed(Scope.USER_DATA)
        }
    }

    /**
     * Classifies a rootfs-relative path. The first matching rule wins, and the
     * rules are deliberately narrow: only prefixes the rootfs integrity
     * classifier already excludes from verification may be written live.
     */
    fun scopeOf(relativeSegments: List<String>): Scope {
        val first = relativeSegments.firstOrNull() ?: return Scope.SYSTEM
        return when {
            first == "home" || first == "root" || first == "tmp" -> Scope.USER_DATA
            first == "var" && relativeSegments.getOrNull(1) == "tmp" -> Scope.USER_DATA
            first == "mnt" && relativeSegments.getOrNull(1) == "shared" -> Scope.USER_DATA
            else -> Scope.SYSTEM
        }
    }

    /**
     * The user-data roots themselves are structure, not content: a SAF client
     * may add/remove/rename entries *inside* them, but renaming `/home` or
     * deleting `/root` breaks every guest session's home without any
     * coordinating code path.
     */
    fun isStructuralRoot(relativeSegments: List<String>): Boolean {
        if (relativeSegments.isEmpty()) return true
        val first = relativeSegments.first()
        if (relativeSegments.size == 1 && (first == "home" || first == "root" || first == "tmp")) {
            return true
        }
        // A user's home is its own structural root: deleting or renaming
        // `/home/<user>` strands the passwd entry every guest session starts
        // in, exactly like deleting `/home`.
        if (relativeSegments.size == 2 && first == "home") return true
        if (relativeSegments.size == 2 && first == "var" && relativeSegments[1] == "tmp") return true
        if (relativeSegments.size == 2 && first == "mnt" && relativeSegments[1] == "shared") return true
        return false
    }
}
