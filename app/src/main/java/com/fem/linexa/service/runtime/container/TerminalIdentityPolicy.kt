package com.fem.linexa.service.runtime.container

import java.io.File

/**
 * Single authority for the root-first terminal identity policy (2026-12-23).
 *
 * Every newly created interactive terminal launches as the PRoot guest root
 * identity: `-0`, uid/gid 0, `HOME=/root`, `USER=LOGNAME=root`, working
 * directory `/root`. This is **guest root inside PRoot**, not Android root:
 * the kernel still runs every process under the app's Android uid and the
 * Android app sandbox / SELinux boundaries are unchanged.
 *
 * The `linexa` account stays provisioned with its data untouched and remains
 * available as the optional normal-user identity (`--change-id=<uid>:<gid>`).
 * It is never selected implicitly by a default terminal, restored session,
 * restart, shortcut, or launcher path.
 */
object TerminalIdentityPolicy {

    /** The default interactive terminal identity name. */
    const val DEFAULT_TERMINAL_USER: String = GuestIdentity.ROOT_NAME

    /** The default interactive terminal home / startup directory. */
    const val DEFAULT_TERMINAL_HOME: String = GuestIdentity.ROOT_HOME

    /** Optional normal-user account name preserved for compatibility. */
    const val OPTIONAL_NORMAL_USER: String = GuestIdentity.DEFAULT_USER_NAME

    /** Optional normal-user home preserved for compatibility. */
    const val OPTIONAL_NORMAL_HOME: String = GuestIdentity.DEFAULT_USER_HOME

    /**
     * The identity every default interactive terminal launches with: the
     * guest's own root passwd record when present, otherwise the canonical
     * emulated root identity (`-0`, `/root`).
     */
    fun defaultTerminalIdentity(rootfs: File?): GuestIdentity =
        GuestIdentity.resolveRoot(rootfs)

    /**
     * Resolves the optional normal-user identity without making it the default.
     * Existing workspaces/images may declare a normal account through
     * `linexa.environment.user` / `home`; absent declarations resolve to
     * `linexa` / `/home/linexa`. This is used to keep that account and its
     * home provisioned while the terminal runs as root.
     */
    fun optionalNormalUserIdentity(
        rootfs: File?,
        declaredUser: String? = null,
        declaredHome: String? = null
    ): GuestIdentity {
        val name = declaredUser
            ?.trim()
            ?.takeIf { it.isNotEmpty() && it != DEFAULT_TERMINAL_USER }
            ?: OPTIONAL_NORMAL_USER
        rootfs?.let { GuestIdentity.resolveNamedUser(it, name)?.takeIf { resolved -> !resolved.isRoot } }
            ?.let { return it }
        val home = declaredHome
            ?.trim()
            ?.trimEnd('/')
            ?.takeIf {
                it.startsWith("/") &&
                    it != "/" &&
                    it != GuestIdentity.ROOT_HOME &&
                    !it.split('/').contains("..")
            }
            ?: OPTIONAL_NORMAL_HOME
        return GuestIdentity(
            name = name,
            uid = 1000,
            gid = 1000,
            home = home,
            shell = GuestIdentity.DEFAULT_USER_SHELL,
            isRoot = false
        )
    }
}
