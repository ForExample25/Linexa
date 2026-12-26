package com.fem.linexa.service.runtime.container

import com.fem.linexa.core.filesystem.AccountFileAccess
import java.io.File

/**
 * The resolved Linux account a session runs as — the thing
 * `proot --change-id=<uid>:<gid>` / `proot -0`, `USER`, `LOGNAME`, `HOME`,
 * `SHELL` and the shell prompt (`\u@\h:\w\$`) are all derived from.
 *
 * ## Root-first terminal policy (2026-12-23)
 *
 * Every newly created interactive terminal launches as the PRoot guest root
 * identity (`-0`, uid/gid 0, home `/root`). This is guest root inside PRoot,
 * not Android root: the kernel still runs every process under the app's
 * Android uid. See [TerminalIdentityPolicy].
 *
 * The `linexa` account remains provisioned and its data is preserved as the
 * optional normal-user identity (`--change-id=<uid>:<gid>`). It is no longer
 * the default for new interactive sessions; callers that explicitly select it
 * still use the normal-account path below.
 *
 * `id -u` / `whoami` / the bash prompt all resolve through `/etc/passwd`,
 * so an account must really exist there with the uid the launcher fakes.
 * [GuestRootfsInitializer.ensureGuestUser] guarantees the `linexa` account
 * (creating it when the rootfs lacks it); this class is the pure read/parse
 * side, JVM-testable, that resolves accounts from the account files.
 *
 * All parsing is deliberately tolerant: a malformed or missing account
 * database never blocks a launch — the caller can fall back to the root
 * identity.
 */
data class GuestIdentity(
    /** Account name as it must appear in `USER`/`LOGNAME` and the prompt. */
    val name: String,
    /** The uid `--change-id` fakes; 0 for the root identity. */
    val uid: Int,
    /** The primary gid `--change-id` fakes. */
    val gid: Int,
    /** Account home — `HOME` for the session, absolute, no trailing slash. */
    val home: String,
    /** Account login shell (from passwd); used for `SHELL` and the launch argv. */
    val shell: String,
    /** True for the emulated-root identity (launched with `-0`). */
    val isRoot: Boolean
) {
    /** Proot identity flag for this account: `-0` for root, `--change-id=u:g` otherwise. */
    val prootIdentityArgs: List<String>
        get() = if (isRoot) listOf("-0") else listOf("--change-id=$uid:$gid")

    companion object {
        /** Optional normal-user identity preserved for explicit normal-user paths. */
        const val DEFAULT_USER_NAME = "linexa"
        const val DEFAULT_USER_HOME = "/home/linexa"
        const val DEFAULT_USER_SHELL = "/bin/bash"
        const val DEFAULT_USER_GECOS = "Linexa User"

        /** Root-first default terminal identity (guest root, PRoot `-0`). */
        const val ROOT_NAME = "root"
        const val ROOT_HOME = "/root"
        const val ROOT_SHELL = "/bin/bash"

        /** The emulated-root identity used by the default terminal. */
        fun root(home: String = ROOT_HOME, shell: String = ROOT_SHELL) = GuestIdentity(
            name = ROOT_NAME,
            uid = 0,
            gid = 0,
            home = home,
            shell = shell,
            isRoot = true
        )

        /**
         * Resolves the guest's real root passwd record (home/shell included)
         * and falls back to [root] when the image has no usable root entry.
         */
        fun resolveRoot(rootfs: File?): GuestIdentity =
            rootfs?.let { resolveNamedUser(it, ROOT_NAME)?.takeIf { resolved -> resolved.isRoot } }
                ?: root()

        // ── /etc/passwd + /etc/group reading (host-side, JVM-pure) ────────

        /**
         * One passwd line: `name:x:uid:gid:gecos:home:shell`. Returns null
         * for malformed lines instead of throwing — a rootfs with a broken
         * entry must not take the whole account resolution down.
         */
        fun parsePasswdLine(line: String): PasswdEntry? {
            val f = line.split(":")
            if (f.size < 7) return null
            val uid = f[2].trim().toIntOrNull() ?: return null
            val gid = f[3].trim().toIntOrNull() ?: return null
            if (f[0].isEmpty()) return null
            return PasswdEntry(
                name = f[0],
                uid = uid,
                gid = gid,
                gecos = f[4],
                home = f[5].ifEmpty { "/" },
                shell = f[6]
            )
        }

        /** One group line: `name:x:gid:members`. */
        fun parseGroupLine(line: String): GroupEntry? {
            val f = line.split(":")
            if (f.size < 3) return null
            val gid = f[2].trim().toIntOrNull() ?: return null
            if (f[0].isEmpty()) return null
            return GroupEntry(
                name = f[0],
                gid = gid,
                members = f.getOrNull(3)?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }
                    ?: emptyList()
            )
        }

        /**
         * reads through [AccountFileAccess], which
         * refuses a symlinked `/etc`, a symlink escaping the rootfs, and any
         * non-regular account file. A missing or unsafe database resolves to
         * the empty list, so the caller falls back to the root identity
         * instead of ingesting a host file into the guest.
         */
        fun readPasswd(rootfs: File): List<PasswdEntry> {
            val file = File(rootfs, "etc/passwd")
            val text = AccountFileAccess.readTextOrNull(rootfs, file) ?: return emptyList()
            return text.lineSequence().mapNotNull { parsePasswdLine(it) }.toList()
        }

        fun readGroup(rootfs: File): List<GroupEntry> {
            val file = File(rootfs, "etc/group")
            val text = AccountFileAccess.readTextOrNull(rootfs, file) ?: return emptyList()
            return text.lineSequence().mapNotNull { parseGroupLine(it) }.toList()
        }

        /**
         * Resolves [userName] in [rootfs]'s passwd. When the account exists
         * its own record wins (home/shell included) — the declaration in
         * metadata picked the NAME, the account database owns the details.
         */
        fun resolveNamedUser(rootfs: File, userName: String): GuestIdentity? {
            val entry = readPasswd(rootfs).firstOrNull { it.name == userName } ?: return null
            return GuestIdentity(
                name = entry.name,
                uid = entry.uid,
                gid = entry.gid,
                home = entry.home.trimEnd('/').ifEmpty { "/" },
                shell = entry.shell.ifBlank { DEFAULT_USER_SHELL },
                isRoot = entry.uid == 0
            )
        }

        /**
         * Finds the first free uid (and matching personal-group gid) at or
         * above [startAt], skipping every uid/gid already taken in the
         * account databases. Imported images sometimes ship a stock
         * uid-1000 user (Ubuntu cloud images carry `ubuntu`), so the
         * created Linexa account moves to the next free pair instead of
         * colliding.
         */
        fun firstFreeUidGid(rootfs: File, startAt: Int = 1000): Int {
            val takenUids = readPasswd(rootfs).map { it.uid }.toSet()
            val takenGids = readGroup(rootfs).map { it.gid }.toSet()
            var candidate = startAt
            while (candidate in takenUids || candidate in takenGids) candidate++
            return candidate
        }
    }

    /** Parsed `/etc/passwd` record. */
    data class PasswdEntry(
        val name: String,
        val uid: Int,
        val gid: Int,
        val gecos: String,
        val home: String,
        val shell: String
    )

    /** Parsed `/etc/group` record. */
    data class GroupEntry(val name: String, val gid: Int, val members: List<String>)
}
