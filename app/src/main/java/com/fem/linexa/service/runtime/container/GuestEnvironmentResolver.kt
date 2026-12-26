package com.fem.linexa.service.runtime.container

import com.fem.linexa.service.rootfs.RootFsMetadata

/**
 * Resolves the guest environment a workspace launches into: the effective
 * `HOME`, the terminal's startup directory, and the declared normal-user
 * identity name, from the declared RootFS metadata.
 *
 * ## Root-first default (2026-12-23)
 *
 * The default environment is the guest root identity: `/root`, `root`, and
 * `/root` as startup directory. Every newly created interactive terminal runs
 * through [TerminalIdentityPolicy] as guest root regardless of an older
 * workspace's persisted declaration, so existing workspaces adopt the policy
 * without resetting their rootfs.
 *
 * The `linexa.environment.user` / `home` declaration still describes the
 * optional normal-user account (`linexa` / `/home/linexa` by default), which
 * remains provisioned with its data intact. The terminal's startup directory
 * is always the resolved home (a stale `linexa.workspace.directory` remains
 * ignored for the startup directory).
 *
 * ## Failure policy
 *
 * Pure and total: every input produces a usable environment, because a launch
 * must never fail over a declaration that is absent or even malformed (the
 * metadata was already validated fail-hard at install; a WorkspaceRootFsMetadata
 * read at launch is fail-open and may return null). The only caller-side
 * residual risk — the directory not existing inside the rootfs at exec time —
 * is handled by the runtime falling back to [GuestEnvironment.home] when
 * directory creation failed.
 */
object GuestEnvironmentResolver {

    /** The resolved launch environment for one workspace. */
    data class GuestEnvironment(
        /** Guest `HOME` — absolute, no trailing slash. */
        val home: String,
        /**
         * The directory interactive terminals open in — ALWAYS the home
         * since issue #2 (2026-09-04), so the prompt reads `~`.
         * Absolute, no trailing slash; guaranteed safe to pass to `proot -w`
         * after the caller has run the workspace ensure step.
         */
        val startupDirectory: String,
        /** Identity name exposed via `USER`. */
        val user: String,
        /**
         * True when the image declared a `linexa.workspace.directory`.
         * PURELY informational since issue #2 (2026-09-04): the declaration
         * no longer moves the terminal's startup directory.
         */
        val workspaceDeclared: Boolean
    )

    /**
     * Resolves from [metadata] (the installed workspace's declaration, or
     * null when undeclared/unreadable).
     *
     * Root-first (2026-12-23): the defaults are the guest root environment
     * (`root`, `/root`). A bundled profile declares the same values; existing
     * workspaces that still declare `linexa` in their persisted metadata keep
     * the normal account provisioned, while their interactive terminals are
     * launched as root through [TerminalIdentityPolicy].
     *
     * The startup directory is always the declared/resolved home, so the
     * prompt opens at `~`. A stale `linexa.workspace.directory` remains
     * ignored (issue #2), and the old `~/linexa` folder is cleaned up by
     * [com.fem.linexa.service.installer.GuestRootfsInitializer] at launch.
     */
    fun resolve(metadata: RootFsMetadata?): GuestEnvironment {
        val env = metadata?.environment
        val home = env?.home?.takeIf { it.isNotBlank() && it.startsWith("/") }
            ?.trimEnd('/')
            ?.takeIf { it.isNotEmpty() && it != "/" }
            ?: GuestIdentity.ROOT_HOME
        val user = env?.user?.takeIf { it.isNotBlank() } ?: GuestIdentity.ROOT_NAME
        // The flag keeps its historical meaning — a WELL-FORMED declaration
        // exists (absolute, non-root) — even though the declaration no longer
        // moves the startup directory.
        val usableDeclaration = metadata?.workspace?.directory
            ?.takeIf { it.isNotBlank() && it.startsWith("/") }
            ?.trimEnd('/')
            ?.takeIf { it.isNotEmpty() && it != "/" }
        return GuestEnvironment(
            home = home,
            // The home itself — never a subdirectory of it.
            startupDirectory = home,
            user = user,
            workspaceDeclared = usableDeclaration != null
        )
    }
}
