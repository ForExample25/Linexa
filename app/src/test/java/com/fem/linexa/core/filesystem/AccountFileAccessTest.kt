package com.fem.linexa.core.filesystem

import com.fem.linexa.service.runtime.container.GuestIdentity
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * regression tests for [AccountFileAccess].
 *
 * The launch-time account database is guest-writable input. These tests prove
 * that reads and rewrites never follow a symlink out of the rootfs, never
 * write through a symlinked `/etc`, preserve a legitimate internal account
 * symlink, preserve permissions, and leave the host filesystem untouched on
 * every rejected shape.
 */
class AccountFileAccessTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun rootfs(): File = tmp.newFolder("rootfs")

    private fun etc(rootfs: File): File {
        val etc = File(rootfs, "etc")
        require(etc.mkdirs()) { "could not create $etc" }
        return etc
    }

    private fun passwdFile(rootfs: File) = File(etc(rootfs), "passwd")

    /**
     * The Android shape: one real tree reached through a second host path.
     * `/data/user/0/<pkg>` and `/data/data/<pkg>` behave the same way.
     */
    private fun aliasedRootfs(): Pair<File, File> {
        val real = tmp.newFolder("rootfs-real")
        val alias = File(tmp.newFolder("rootfs-alias"), "rootfs")
        Files.createSymbolicLink(alias.toPath(), real.toPath())
        return real to alias
    }

    @Test
    fun `regular account file is read`() {
        val rootfs = rootfs()
        val passwd = passwdFile(rootfs)
        passwd.writeText("root:x:0:0:root:/root:/bin/sh\n")

        assertEquals(
            "root:x:0:0:root:/root:/bin/sh\n",
            AccountFileAccess.readTextOrNull(rootfs, passwd)
        )
        assertTrue(AccountFileAccess.exists(rootfs, passwd))
        assertTrue(AccountFileAccess.inspect(rootfs, passwd) is AccountFileAccess.Inspection.Regular)
    }

    @Test
    fun `missing account file is reported missing and never created`() {
        val rootfs = rootfs()
        val passwd = passwdFile(rootfs)

        assertFalse(AccountFileAccess.exists(rootfs, passwd))
        assertNull(AccountFileAccess.readTextOrNull(rootfs, passwd))
        assertTrue(AccountFileAccess.inspect(rootfs, passwd) is AccountFileAccess.Inspection.Missing)
        assertFalse(passwd.exists())
    }

    @Test
    fun `symlinked etc is rejected and the host file is never read`() {
        val rootfs = rootfs()
        val outside = tmp.newFolder("outside")
        val hostPasswd = File(outside, "passwd")
        hostPasswd.writeText("host:x:0:0:host:/host:/bin/sh\n")
        Files.createSymbolicLink(File(rootfs, "etc").toPath(), outside.toPath())

        val passwd = File(rootfs, "etc/passwd")
        assertFalse(AccountFileAccess.exists(rootfs, passwd))
        assertNull(AccountFileAccess.readTextOrNull(rootfs, passwd))
        val inspection = AccountFileAccess.inspect(rootfs, passwd)
        assertTrue(inspection is AccountFileAccess.Inspection.Unsafe)
        assertTrue((inspection as AccountFileAccess.Inspection.Unsafe).reason.contains("symlink"))
        assertEquals("host:x:0:0:host:/host:/bin/sh\n", hostPasswd.readText())
    }

    @Test
    fun `legitimate internal account symlink is preserved and read`() {
        val rootfs = rootfs()
        val etc = etc(rootfs)
        val real = File(etc, "passwd.real")
        real.writeText("linexa:x:1000:1000:Linexa User:/home/linexa:/bin/bash\n")
        val link = File(etc, "passwd")
        Files.createSymbolicLink(link.toPath(), Path.of("passwd.real"))

        val inspection = AccountFileAccess.inspect(rootfs, link)
        assertTrue(inspection is AccountFileAccess.Inspection.InternalSymlink)
        assertEquals(
            "linexa:x:1000:1000:Linexa User:/home/linexa:/bin/bash\n",
            AccountFileAccess.readTextOrNull(rootfs, link)
        )
    }

    @Test
    fun `account symlink escaping the rootfs is rejected`() {
        val rootfs = rootfs()
        val outside = tmp.newFolder("outside")
        val hostPasswd = File(outside, "passwd")
        hostPasswd.writeText("host secret\n")
        require(File(rootfs, "etc").mkdirs())
        Files.createSymbolicLink(
            File(rootfs, "etc/passwd").toPath(),
            Path.of("../../../outside/passwd")
        )

        val passwd = File(rootfs, "etc/passwd")
        assertNull(AccountFileAccess.readTextOrNull(rootfs, passwd))
        val inspection = AccountFileAccess.inspect(rootfs, passwd)
        assertTrue(inspection is AccountFileAccess.Inspection.Unsafe)
        assertEquals("host secret\n", hostPasswd.readText())
    }

    @Test
    fun `broken account symlink is rejected`() {
        val rootfs = rootfs()
        val etc = etc(rootfs)
        Files.createSymbolicLink(File(etc, "passwd").toPath(), Path.of("missing"))
        val inspection = AccountFileAccess.inspect(rootfs, File(etc, "passwd"))
        assertTrue(inspection is AccountFileAccess.Inspection.Unsafe)
        assertTrue((inspection as AccountFileAccess.Inspection.Unsafe).reason.contains("broken"))
    }

    @Test
    fun `non regular account file is rejected`() {
        val rootfs = rootfs()
        val etc = etc(rootfs)
        require(File(etc, "passwd").mkdirs())
        val inspection = AccountFileAccess.inspect(rootfs, File(etc, "passwd"))
        assertTrue(inspection is AccountFileAccess.Inspection.Unsafe)
    }

    @Test
    fun `unknown account file name is rejected`() {
        val rootfs = rootfs()
        val etc = etc(rootfs)
        val file = File(etc, "hosts")
        file.writeText("127.0.0.1 localhost\n")
        assertTrue(AccountFileAccess.inspect(rootfs, file) is AccountFileAccess.Inspection.Unsafe)
        assertNull(AccountFileAccess.readTextOrNull(rootfs, file))
    }

    @Test
    fun `rewrite updates a regular file and preserves its permissions`() {
        val rootfs = rootfs()
        val shadow = File(etc(rootfs), "shadow")
        shadow.writeText("root:*:19700:0:99999:7:::\n")
        val mode = setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE)
        Files.setPosixFilePermissions(shadow.toPath(), mode)

        val result = AccountFileAccess.rewrite(rootfs, shadow) { current ->
            current + "linexa:*:19700:0:99999:7:::\n"
        }
        assertTrue(result is AccountFileAccess.RewriteResult.Written)
        assertEquals(
            "root:*:19700:0:99999:7:::\nlinexa:*:19700:0:99999:7:::\n",
            shadow.readText()
        )
        assertEquals(mode, Files.getPosixFilePermissions(shadow.toPath()))
    }

    @Test
    fun `rewrite preserves an internal account symlink and updates its target`() {
        val rootfs = rootfs()
        val etc = etc(rootfs)
        val real = File(etc, "group.real")
        real.writeText("root:x:0:\n")
        val link = File(etc, "group")
        Files.createSymbolicLink(link.toPath(), Path.of("group.real"))

        val result = AccountFileAccess.rewrite(rootfs, link) { current ->
            current + "linexa:x:1000:linexa\n"
        }
        assertTrue(result is AccountFileAccess.RewriteResult.Written)
        assertTrue("the legitimate internal link must be preserved", Files.isSymbolicLink(link.toPath()))
        assertEquals("root:x:0:\nlinexa:x:1000:linexa\n", real.readText())
    }

    @Test
    fun `rewrite refuses an escaping symlink and leaves the host file unchanged`() {
        val rootfs = rootfs()
        val outside = tmp.newFolder("outside")
        val host = File(outside, "passwd")
        host.writeText("host\n")
        val etc = etc(rootfs)
        Files.createSymbolicLink(
            File(etc, "passwd").toPath(),
            Path.of("../../../outside/passwd")
        )

        val result = AccountFileAccess.rewrite(rootfs, File(etc, "passwd")) { "attacker\n" }
        assertTrue(result is AccountFileAccess.RewriteResult.Failed)
        assertEquals("host\n", host.readText())
    }

    @Test
    fun `rewrite refuses a missing file and never creates it`() {
        val rootfs = rootfs()
        val passwd = passwdFile(rootfs)
        val result = AccountFileAccess.rewrite(rootfs, passwd) { "linexa:x:1000:1000::/home/linexa:/bin/sh\n" }
        assertTrue(result is AccountFileAccess.RewriteResult.Failed)
        assertFalse(passwd.exists())
    }

    @Test
    fun `a throwing edit leaves the original byte identical`() {
        val rootfs = rootfs()
        val passwd = passwdFile(rootfs)
        val original = "root:x:0:0:root:/root:/bin/sh\n"
        passwd.writeText(original)

        val result = AccountFileAccess.rewrite(rootfs, passwd) {
            throw IllegalStateException("simulated interrupted edit")
        }
        assertTrue(result is AccountFileAccess.RewriteResult.Failed)
        assertEquals(original, passwd.readText())
        assertTrue(
            "no temporary file may survive a failed edit",
            File(rootfs, "etc").listFiles().orEmpty().none { it.name.contains(".linexa-") }
        )
    }

    @Test
    fun `malformed passwd entries are ignored while valid entries survive`() {
        val rootfs = rootfs()
        val passwd = passwdFile(rootfs)
        passwd.writeText(
            "not-a-passwd-line\n" +
                "short:x:1\n" +
                "root:x:0:0:root:/root:/bin/sh\n" +
                "linexa:x:1000:1000:Linexa User:/home/linexa:/bin/bash\n" +
                "bad-uid:x:notanint:1000::/home/bad:/bin/sh\n"
        )

        val entries = GuestIdentity.readPasswd(rootfs)
        assertEquals(listOf("root", "linexa"), entries.map { it.name })
        assertEquals("/home/linexa", entries[1].home)
    }

    @Test
    fun `multiple passwd entries with whitespace and unicode homes are parsed`() {
        val rootfs = rootfs()
        val passwd = passwdFile(rootfs)
        passwd.writeText(
            "alice:x:1001:1001:Alice:/home/space user:/bin/bash\n" +
                "bob:x:1002:1002:Bob:/home/ünïcode:/bin/sh\n"
        )

        val entries = GuestIdentity.readPasswd(rootfs)
        assertEquals(listOf("alice", "bob"), entries.map { it.name })
        assertEquals("/home/space user", entries[0].home)
        assertEquals("/home/ünïcode", entries[1].home)
    }

    @Test
    fun `launch security issues report a symlinked etc and internal links`() {
        val rootfs = rootfs()
        val etc = etc(rootfs)
        val real = File(etc, "passwd.real")
        real.writeText("root:x:0:0:root:/root:/bin/sh\n")
        Files.createSymbolicLink(File(etc, "passwd").toPath(), Path.of("passwd.real"))

        val issues = AccountFileAccess.launchSecurityIssues(rootfs)
        assertTrue(issues.any { it.startsWith("ACCOUNT_FILE_INTERNAL_SYMLINK") })
        assertTrue(issues.none { it.startsWith("ACCOUNT_FILE_UNSAFE") })
    }

    @Test
    fun `launch security issues report a symlinked etc`() {
        val rootfs = rootfs()
        val outside = tmp.newFolder("outside")
        Files.createSymbolicLink(File(rootfs, "etc").toPath(), outside.toPath())

        val issues = AccountFileAccess.launchSecurityIssues(rootfs)
        assertTrue(issues.any { it.startsWith("ACCOUNT_FILE_ETC_SYMLINK") })
    }

    @Test
    fun `readPrefixOrNull reads only the requested prefix`() {
        val rootfs = rootfs()
        val passwd = passwdFile(rootfs)
        passwd.writeText("0123456789abcdef\n")
        val prefix = AccountFileAccess.readPrefixOrNull(rootfs, passwd, 5)
        assertNotNull(prefix)
        assertEquals("01234", prefix)
    }

    // ── I4-01: lexical/canonical root aliases ─────────────────────────────

    @Test
    fun `rewrite accepts a lexical root alias with a canonical account target`() {
        val (real, alias) = aliasedRootfs()
        val passwd = File(etc(real), "passwd")
        passwd.writeText("root:x:0:0:root:/root:/bin/sh\n")

        val result = AccountFileAccess.rewrite(alias, File(real, "etc/passwd")) { current ->
            current + "linexa:x:1000:1000:Linexa User:/home/linexa:/bin/bash\n"
        }

        assertTrue(result is AccountFileAccess.RewriteResult.Written)
        assertEquals(
            "root:x:0:0:root:/root:/bin/sh\n" +
                "linexa:x:1000:1000:Linexa User:/home/linexa:/bin/bash\n",
            passwd.readText()
        )
    }

    @Test
    fun `rewrite accepts a lexical alias target with a canonical root`() {
        val (real, alias) = aliasedRootfs()
        File(real, "etc").mkdirs()
        val passwd = File(real, "etc/passwd")
        passwd.writeText("root:x:0:0:root:/root:/bin/sh\n")

        val result = AccountFileAccess.rewrite(real, File(alias, "etc/passwd")) { current ->
            current + "linexa:x:1000:1000:Linexa User:/home/linexa:/bin/bash\n"
        }

        assertTrue(result is AccountFileAccess.RewriteResult.Written)
        assertEquals(
            "root:x:0:0:root:/root:/bin/sh\n" +
                "linexa:x:1000:1000:Linexa User:/home/linexa:/bin/bash\n",
            passwd.readText()
        )
    }

    @Test
    fun `rewrite through an aliased root preserves an internal account symlink`() {
        val (real, alias) = aliasedRootfs()
        val etc = etc(real)
        val shadowReal = File(etc, "shadow.real")
        shadowReal.writeText("root:*:19000:0:99999:7:::\n")
        val link = File(etc, "shadow")
        Files.createSymbolicLink(link.toPath(), Path.of("shadow.real"))

        val result = AccountFileAccess.rewrite(alias, File(alias, "etc/shadow")) { current ->
            current + "linexa:*:19000:0:99999:7:::\n"
        }

        assertTrue(result is AccountFileAccess.RewriteResult.Written)
        assertTrue("the legitimate internal link must be preserved", Files.isSymbolicLink(link.toPath()))
        assertEquals(
            "root:*:19000:0:99999:7:::\nlinexa:*:19000:0:99999:7:::\n",
            shadowReal.readText()
        )
    }

    @Test
    fun `rewrite through an aliased root still refuses an escaping account symlink`() {
        val (real, alias) = aliasedRootfs()
        val outside = tmp.newFolder("outside")
        val host = File(outside, "passwd")
        host.writeText("host\n")
        require(File(real, "etc").mkdirs())
        Files.createSymbolicLink(
            File(real, "etc/passwd").toPath(),
            Path.of("../../outside/passwd")
        )

        val result = AccountFileAccess.rewrite(alias, File(real, "etc/passwd")) { "attacker\n" }

        assertTrue(result is AccountFileAccess.RewriteResult.Failed)
        assertEquals("host\n", host.readText())
    }

    @Test
    fun `a second rewrite through the other root spelling is idempotent and keeps permissions`() {
        val (real, alias) = aliasedRootfs()
        val etc = etc(real)
        val shadow = File(etc, "shadow")
        shadow.writeText("root:*:19000:0:99999:7:::\n")
        val mode = setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE)
        Files.setPosixFilePermissions(shadow.toPath(), mode)

        val first = AccountFileAccess.rewrite(alias, File(real, "etc/shadow")) { current ->
            current + "linexa:*:19000:0:99999:7:::\n"
        }
        val afterFirst = shadow.readText()
        val second = AccountFileAccess.rewrite(real, File(alias, "etc/shadow")) { it }

        assertTrue(first is AccountFileAccess.RewriteResult.Written)
        assertTrue(second is AccountFileAccess.RewriteResult.Written)
        assertEquals(afterFirst, shadow.readText())
        assertEquals(
            "no duplicate account line",
            1,
            shadow.readText().lines().count { it.startsWith("linexa:") }
        )
        assertEquals(mode, Files.getPosixFilePermissions(shadow.toPath()))
    }
}
