package com.fem.linexa.service.installer

import android.app.Application
import android.content.pm.ApplicationInfo
import com.fem.linexa.core.logging.DiagnosticLogManager
import com.fem.linexa.service.runtime.bootstrap.BootstrapManager
import com.fem.linexa.service.runtime.container.GuestIdentity
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.Mockito

/**
 * launch-time guest-home containment tests.
 *
 * The audit's exploit was a passwd home such as `/../rootfs-evil` combined
 * with `File(rootfs, home).startsWith(rootfs)`: the string check passed and
 * `mkdirs()` / the skeleton copy landed in a sibling of the rootfs. These
 * tests reproduce that shape and assert the real filesystem stays untouched.
 */
class GuestHomeTraversalTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var initializer: GuestRootfsInitializer
    private lateinit var rootfs: File

    @Before
    fun setUp() {
        val filesDir = tmp.newFolder("files")
        val binDir = File(filesDir, "bootstrap/bin")
        require(binDir.mkdirs())
        val chmod = File(binDir, "chmod")
        chmod.writeText("#!/bin/sh\nexec /bin/chmod \"$@\"\n")
        require(chmod.setExecutable(true))

        val app = Mockito.mock(Application::class.java)
        val appInfo = Mockito.mock(ApplicationInfo::class.java)
        appInfo.nativeLibraryDir = tmp.newFolder("native").absolutePath
        Mockito.`when`(app.applicationInfo).thenReturn(appInfo)
        Mockito.`when`(app.filesDir).thenReturn(filesDir)
        Mockito.`when`(app.cacheDir).thenReturn(tmp.newFolder("cache"))
        initializer = GuestRootfsInitializer(BootstrapManager(app), DiagnosticLogManager(app))

        rootfs = tmp.newFolder("rootfs")
    }

    private fun etc(): File {
        val etc = File(rootfs, "etc")
        if (!etc.exists()) require(etc.mkdirs()) { "could not create $etc" }
        return etc
    }

    private fun writePasswd(vararg lines: String) {
        File(etc(), "passwd").writeText(lines.joinToString("\n", postfix = "\n"))
    }

    private fun writeGroup(vararg lines: String) {
        File(etc(), "group").writeText(lines.joinToString("\n", postfix = "\n"))
    }

    private fun identity(home: String, name: String = "linexa") = GuestIdentity(
        name = name,
        uid = 1000,
        gid = 1000,
        home = home,
        shell = "/bin/bash",
        isRoot = false
    )

    @Test
    fun `traversal home is refused and no sibling is written`() {
        val sibling = tmp.newFolder("rootfs-evil")

        val error = initializer.ensureGuestUserHome(
            rootfs,
            "ws-traversal",
            identity("/../rootfs-evil")
        )

        assertNotNull("a traversal home must be reported as unusable", error)
        assertEquals("the sibling rootfs must not be created", 0, sibling.list()?.size ?: 0)
        assertFalse(File(sibling, "linexa").exists())
    }

    @Test
    fun `dot dot inside a home path is refused`() {
        val error = initializer.ensureGuestUserHome(
            rootfs,
            "ws-dotdot",
            identity("/home/../data")
        )
        assertNotNull(error)
        assertFalse(File(rootfs, "data").exists())
    }

    @Test
    fun `prefix collision is rejected by the workspace writer`() {
        val sibling = tmp.newFolder("rootfs-evil")
        // The exact historical weakness: the lexical path starts with the
        // rootfs string, so the old check accepted it.
        assertTrue(
            File(rootfs, "../rootfs-evil").path.startsWith(rootfs.path)
        )

        val error = initializer.ensureGuestWorkspace(
            rootfs,
            "ws-prefix",
            "/../rootfs-evil/project"
        )

        assertNotNull(error)
        assertEquals(0, sibling.list()?.size ?: 0)
        assertFalse(File(sibling, "project").exists())
    }

    @Test
    fun `legitimate internal intermediate symlink is followed`() {
        val realHome = File(rootfs, "realhome")
        require(realHome.mkdirs())
        Files.createSymbolicLink(File(rootfs, "home").toPath(), Path.of("realhome"))

        val error = initializer.ensureGuestUserHome(
            rootfs,
            "ws-internal-link",
            identity("/home/alice")
        )

        assertNull(error)
        assertTrue(File(realHome, "alice").isDirectory)
        assertTrue(File(realHome, "alice/Documents").isDirectory)
    }

    @Test
    fun `final home symlink is refused instead of followed`() {
        val target = File(rootfs, "realhome/alice-target")
        require(target.mkdirs())
        Files.createSymbolicLink(File(rootfs, "home").toPath(), Path.of("realhome"))
        // The final component (`alice`) is itself a link. Following it would
        // write the standard directories into `alice-target`; the guard must
        // refuse because the account's home is not a real directory.
        Files.createSymbolicLink(File(rootfs, "home/alice").toPath(), Path.of("alice-target"))

        val error = initializer.ensureGuestUserHome(
            rootfs,
            "ws-final-link",
            identity("/home/alice")
        )

        assertNotNull("a symlinked home itself is not a usable home", error)
        assertFalse(
            "provisioning must not follow the final link",
            File(target, "Documents").exists()
        )
    }

    @Test
    fun `malicious passwd home is repaired before any host write`() {
        val sibling = tmp.newFolder("rootfs-evil")
        writePasswd(
            "root:x:0:0:root:/root:/bin/sh",
            "linexa:x:1000:1000:Linexa User:/../rootfs-evil:/bin/bash"
        )
        writeGroup("root:x:0:", "linexa:x:1000:")

        val resolved = initializer.ensureGuestUser(rootfs, "ws-passwd", "linexa", null)

        assertEquals("/home/linexa", resolved.home)
        assertFalse(
            "the sibling must never receive a home directory",
            File(sibling, "linexa").exists()
        )
        assertEquals(0, sibling.list()?.size ?: 0)
        assertTrue(File(rootfs, "home/linexa").isDirectory)
        assertTrue(
            "the passwd record must be repaired to the canonical home",
            File(rootfs, "etc/passwd").readText().contains("linexa:x:1000:1000:Linexa User:/home/linexa:/bin/bash")
        )
    }

    @Test
    fun `metadata preferred home with traversal falls back to the canonical home`() {
        writePasswd("root:x:0:0:root:/root:/bin/sh")
        writeGroup("root:x:0:")

        val resolved = initializer.ensureGuestUser(
            rootfs,
            "ws-preferred",
            "alice",
            "/home/../rootfs-evil"
        )

        assertEquals("/home/alice", resolved.home)
        assertFalse(File(rootfs, "rootfs-evil").exists())
        assertTrue(File(rootfs, "home/alice").isDirectory)
    }

    @Test
    fun `malformed passwd entries are skipped and the valid account resolves`() {
        writePasswd(
            "not-a-record",
            "short:x:1",
            "bad-uid:x:notanint:1000::/home/bad:/bin/sh",
            "linexa:x:1000:1000:Linexa User:/home/linexa:/bin/bash"
        )
        writeGroup("root:x:0:", "linexa:x:1000:")

        val resolved = initializer.ensureGuestUser(rootfs, "ws-malformed", "linexa", null)

        assertEquals("linexa", resolved.name)
        assertEquals("/home/linexa", resolved.home)
        assertTrue(File(rootfs, "home/linexa").isDirectory)
    }

    @Test
    fun `multiple passwd entries resolve the requested account only`() {
        writePasswd(
            "root:x:0:0:root:/root:/bin/sh",
            "alice:x:1001:1001:Alice:/home/alice:/bin/bash",
            "bob:x:1002:1002:Bob:/home/bob:/bin/bash"
        )
        writeGroup("root:x:0:", "alice:x:1001:", "bob:x:1002:")

        val resolved = initializer.ensureGuestUser(rootfs, "ws-multi", "bob", null)

        assertEquals("bob", resolved.name)
        assertEquals("/home/bob", resolved.home)
        assertTrue(File(rootfs, "home/bob").isDirectory)
        assertFalse("another account's home must not be provisioned", File(rootfs, "home/alice").exists())
    }

    @Test
    fun `whitespace and unicode home is created inside the rootfs`() {
        val error = initializer.ensureGuestUserHome(
            rootfs,
            "ws-unicode",
            identity("/home/space user/ünïcode")
        )

        assertNull(error)
        assertTrue(File(rootfs, "home/space user/ünïcode").isDirectory)
        assertTrue(File(rootfs, "home/space user/ünïcode/Documents").isDirectory)
    }

    @Test
    fun `skeleton copy skips symlinks and cannot write outside the rootfs`() {
        val outside = tmp.newFolder("outside")
        val victim = File(outside, "victim")
        victim.writeText("host")
        val skel = File(rootfs, "etc/skel")
        require(skel.mkdirs())
        File(skel, ".bashrc").writeText("# skel bashrc\n")
        Files.createSymbolicLink(File(skel, ".config").toPath(), Path.of("../../../outside"))

        writePasswd("root:x:0:0:root:/root:/bin/sh")
        writeGroup("root:x:0:")

        val resolved = initializer.ensureGuestUser(rootfs, "ws-skel", "linexa", null)

        assertEquals("/home/linexa", resolved.home)
        assertEquals("# skel bashrc\n", File(rootfs, "home/linexa/.bashrc").readText())
        assertEquals("host", victim.readText())
        assertFalse(
            "the skeleton symlink must not be materialized outside",
            File(outside, ".config").exists()
        )
    }

    @Test
    fun `workspace directory through an escaping symlink is refused`() {
        val outside = tmp.newFolder("outside")
        Files.createSymbolicLink(File(rootfs, "home").toPath(), Path.of("../../outside"))

        val error = initializer.ensureGuestWorkspace(rootfs, "ws-link", "/home/alice/project")

        assertNotNull(error)
        assertEquals(0, outside.list()?.size ?: 0)
    }

    @Test
    fun `existing home keeps its user content`() {
        val home = File(rootfs, "home/alice")
        require(home.mkdirs())
        File(home, "notes.txt").writeText("user notes")

        val error = initializer.ensureGuestUserHome(rootfs, "ws-existing", identity("/home/alice"))

        assertNull(error)
        assertEquals("user notes", File(home, "notes.txt").readText())
        assertTrue(File(home, "Documents").isDirectory)
    }
}
