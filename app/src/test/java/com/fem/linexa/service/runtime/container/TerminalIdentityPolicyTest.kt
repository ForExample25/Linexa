package com.fem.linexa.service.runtime.container

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Root-first terminal identity policy (2026-12-23). */
class TerminalIdentityPolicyTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun rootfs(passwd: String?): File {
        val rootfs = tmp.newFolder("rootfs-${System.nanoTime()}")
        File(rootfs, "etc").mkdirs()
        passwd?.let { File(rootfs, "etc/passwd").writeText(it) }
        return rootfs
    }

    @Test
    fun `default terminal identity is guest root with -0 and root home`() {
        val identity = TerminalIdentityPolicy.defaultTerminalIdentity(null)
        assertEquals("root", identity.name)
        assertEquals(0, identity.uid)
        assertEquals(0, identity.gid)
        assertEquals("/root", identity.home)
        assertTrue(identity.isRoot)
        assertEquals(listOf("-0"), identity.prootIdentityArgs)
        assertFalse(identity.prootIdentityArgs.any { it.startsWith("--change-id=") })
    }

    @Test
    fun `default terminal identity follows the root passwd record`() {
        val identity = TerminalIdentityPolicy.defaultTerminalIdentity(
            rootfs("root:x:0:0:root:/root:/bin/bash\nlinexa:x:1000:1000:Linexa User:/home/linexa:/bin/bash\n")
        )
        assertEquals("root", identity.name)
        assertEquals(0, identity.uid)
        assertEquals("/root", identity.home)
        assertEquals(listOf("-0"), identity.prootIdentityArgs)
    }

    @Test
    fun `optional normal user identity stays linexa with change-id`() {
        val identity = TerminalIdentityPolicy.optionalNormalUserIdentity(
            rootfs("root:x:0:0:root:/root:/bin/bash\nlinexa:x:1001:1001:Linexa User:/home/linexa:/bin/bash\n"),
            declaredUser = "root",
            declaredHome = "/root"
        )
        assertEquals("linexa", identity.name)
        assertEquals(1001, identity.uid)
        assertEquals("/home/linexa", identity.home)
        assertFalse(identity.isRoot)
        assertEquals(listOf("--change-id=1001:1001"), identity.prootIdentityArgs)
    }

    @Test
    fun `legacy declared normal user is still resolved without becoming default`() {
        val identity = TerminalIdentityPolicy.optionalNormalUserIdentity(
            rootfs("root:x:0:0:root:/root:/bin/bash\nlinexa:x:1000:1000:Linexa User:/home/linexa:/bin/bash\n"),
            declaredUser = "linexa",
            declaredHome = "/home/linexa"
        )
        assertEquals("linexa", identity.name)
        assertEquals("/home/linexa", identity.home)
        assertFalse(identity.isRoot)
    }
}
