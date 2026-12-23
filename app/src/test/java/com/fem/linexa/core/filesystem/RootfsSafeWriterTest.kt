package com.fem.linexa.core.filesystem

import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * regression tests for [RootfsSafeWriter].
 *
 * The writer is the shared host-side write primitive: a unique `CREATE_NEW`
 * temporary in the validated parent, a re-validation immediately before the
 * atomic rename, and no-follow directory creation. These tests assert real
 * filesystem state around every escape shape (final symlink, symlinked parent,
 * pre-planted fixed temp name, `..` traversal) and prove the host-side target
 * is never touched.
 */
class RootfsSafeWriterTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun rootfs(): File = tmp.newFolder("rootfs")

    /** The Android shape: one real tree with a second host spelling. */
    private fun aliasedRootfs(): Pair<File, File> {
        val real = tmp.newFolder("rootfs-real")
        val alias = File(tmp.newFolder("rootfs-alias"), "rootfs")
        Files.createSymbolicLink(alias.toPath(), real.toPath())
        return real to alias
    }

    private fun write(
        rootfs: File,
        guestPath: String,
        content: String,
        permissions: Set<PosixFilePermission>? = RootfsSafeWriter.DEFAULT_FILE_PERMISSIONS,
        onlyIfAbsent: Boolean = false,
        replaceSymlink: Boolean = true
    ) = RootfsSafeWriter.writeAtomically(
        rootfs = rootfs,
        guestPath = guestPath,
        bytes = content.toByteArray(Charsets.UTF_8),
        permissions = permissions,
        onlyIfAbsent = onlyIfAbsent,
        replaceSymlink = replaceSymlink
    )

    @Test
    fun `write creates nested parents and the file atomically`() {
        val rootfs = rootfs()
        val result = write(rootfs, "/home/alice/.config/linexa/config", "hello")
        assertTrue(result is RootfsSafeWriter.WriteResult.Written)
        assertEquals("hello", File(rootfs, "home/alice/.config/linexa/config").readText())
    }

    @Test
    fun `write applies the requested permissions`() {
        val rootfs = rootfs()
        write(
            rootfs,
            "/etc/sudoers.d/linexa",
            "linexa ALL=(ALL) NOPASSWD:ALL\n",
            permissions = setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.GROUP_READ)
        )
        assertEquals(
            setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.GROUP_READ),
            Files.getPosixFilePermissions(File(rootfs, "etc/sudoers.d/linexa").toPath())
        )
    }

    @Test
    fun `onlyIfAbsent leaves an existing user file byte identical`() {
        val rootfs = rootfs()
        val file = File(rootfs, "home/alice/.bashrc")
        require(file.parentFile.mkdirs())
        file.writeText("user content")

        val result = write(rootfs, "/home/alice/.bashrc", "managed", onlyIfAbsent = true)
        assertTrue(result is RootfsSafeWriter.WriteResult.Unchanged)
        assertEquals("user content", file.readText())
    }

    @Test
    fun `onlyIfAbsent replaces a symlink instead of treating it as the file`() {
        val rootfs = rootfs()
        val real = File(rootfs, "home/alice/real")
        require(real.parentFile.mkdirs())
        real.writeText("real content")
        val link = File(rootfs, "home/alice/.bashrc")
        Files.createSymbolicLink(link.toPath(), Path.of("real"))

        val result = write(rootfs, "/home/alice/.bashrc", "managed", onlyIfAbsent = true)
        assertTrue(result is RootfsSafeWriter.WriteResult.Written)
        assertFalse("the link must be replaced by a regular file", Files.isSymbolicLink(link.toPath()))
        assertEquals("managed", link.readText())
        assertEquals("the link target must not be written through", "real content", real.readText())
    }

    @Test
    fun `replaceSymlink true replaces an internal link and never follows it`() {
        val rootfs = rootfs()
        val real = File(rootfs, "home/alice/real")
        require(real.parentFile.mkdirs())
        real.writeText("real content")
        val link = File(rootfs, "home/alice/managed")
        Files.createSymbolicLink(link.toPath(), Path.of("real"))

        val result = write(rootfs, "/home/alice/managed", "managed", replaceSymlink = true)
        assertTrue(result is RootfsSafeWriter.WriteResult.Written)
        assertFalse(Files.isSymbolicLink(link.toPath()))
        assertEquals("managed", link.readText())
        assertEquals("real content", real.readText())
    }

    @Test
    fun `replaceSymlink false updates an internal link target and keeps the link`() {
        val rootfs = rootfs()
        val real = File(rootfs, "etc/real-account")
        require(real.parentFile.mkdirs())
        real.writeText("old")
        val link = File(rootfs, "etc/account")
        Files.createSymbolicLink(link.toPath(), Path.of("real-account"))

        val result = write(rootfs, "/etc/account", "new", replaceSymlink = false)
        assertTrue(result is RootfsSafeWriter.WriteResult.Written)
        assertTrue("a legitimate internal account symlink must be preserved", Files.isSymbolicLink(link.toPath()))
        assertEquals("new", real.readText())
    }

    @Test
    fun `escaping final symlink is refused and the host target is untouched`() {
        val rootfs = rootfs()
        val outside = tmp.newFolder("outside")
        val hostFile = File(outside, "host.txt")
        hostFile.writeText("host secret")
        Files.createSymbolicLink(File(rootfs, "escape").toPath(), Path.of("../../outside/host.txt"))

        val result = write(rootfs, "/escape", "attacker", replaceSymlink = true)
        assertTrue(result is RootfsSafeWriter.WriteResult.Failed)
        assertEquals("host secret", hostFile.readText())
    }

    @Test
    fun `symlinked parent directory is refused and the host directory stays empty`() {
        val rootfs = rootfs()
        val outside = tmp.newFolder("outside")
        Files.createSymbolicLink(File(rootfs, "home").toPath(), Path.of("../../outside"))

        val result = write(rootfs, "/home/alice/.bashrc", "managed")
        assertTrue(result is RootfsSafeWriter.WriteResult.Failed)
        assertEquals(0, outside.list()?.size ?: 0)
        assertFalse(File(outside, "alice").exists())
    }

    @Test
    fun `pre-planted fixed temporary symlink is never used`() {
        val rootfs = rootfs()
        val outside = tmp.newFolder("outside")
        val hostFile = File(outside, "victim.txt")
        hostFile.writeText("host")
        val parent = File(rootfs, "home/alice")
        require(parent.mkdirs())
        // The historical writer used exactly this fixed name. A guest could
        // pre-plant it as a symlink; the new writer uses a UUID + CREATE_NEW.
        Files.createSymbolicLink(
            File(parent, ".config.linexa-tmp").toPath(),
            Path.of("../../outside/victim.txt")
        )

        val result = write(rootfs, "/home/alice/config", "managed")
        assertTrue(result is RootfsSafeWriter.WriteResult.Written)
        assertEquals("host", hostFile.readText())
        assertEquals("managed", File(parent, "config").readText())
    }

    @Test
    fun `dot dot traversal is refused`() {
        val rootfs = rootfs()
        val sibling = tmp.newFolder("rootfs-evil")
        val result = write(rootfs, "/../rootfs-evil/pwn", "attacker")
        assertTrue(result is RootfsSafeWriter.WriteResult.Failed)
        assertEquals(0, sibling.list()?.size ?: 0)
    }

    @Test
    fun `internal symlinked etc is followed and stays inside the rootfs`() {
        val rootfs = rootfs()
        val realEtc = File(rootfs, "etc-real")
        require(realEtc.mkdirs())
        Files.createSymbolicLink(File(rootfs, "etc").toPath(), Path.of("etc-real"))

        // An internal `/etc -> etc-real` is legitimate (merged layout). The
        // writer follows it component-wise, but the final file must still be
        // created below the canonical rootfs.
        val result = write(rootfs, "/etc/profile.d/linexa.sh", "managed")
        assertTrue(result is RootfsSafeWriter.WriteResult.Written)
        assertEquals("managed", File(realEtc, "profile.d/linexa.sh").readText())
        assertFalse(File(rootfs, "profile.d/linexa.sh").exists())
        assertTrue(Files.isSymbolicLink(File(rootfs, "etc").toPath()))
    }

    @Test
    fun `rewrite preserves existing permissions when none are requested`() {
        val rootfs = rootfs()
        val file = File(rootfs, "etc/secret")
        require(file.parentFile.mkdirs())
        file.writeText("old")
        val mode = setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE)
        Files.setPosixFilePermissions(file.toPath(), mode)

        val result = write(rootfs, "/etc/secret", "new", permissions = null)
        assertTrue(result is RootfsSafeWriter.WriteResult.Written)
        assertEquals(mode, Files.getPosixFilePermissions(file.toPath()))
    }

    @Test
    fun `no temporary file is left behind after a successful or failed write`() {
        val rootfs = rootfs()
        write(rootfs, "/home/alice/file", "ok")
        assertTrue(
            File(rootfs, "home/alice").listFiles().orEmpty().none { it.name.contains(".linexa-") }
        )

        val outside = tmp.newFolder("outside")
        Files.createSymbolicLink(File(rootfs, "bad").toPath(), Path.of("../../outside/nope"))
        assertTrue(write(rootfs, "/bad", "no") is RootfsSafeWriter.WriteResult.Failed)
        assertTrue(rootfs.listFiles().orEmpty().none { it.name.contains(".linexa-") })
    }

    @Test
    fun `large write is complete`() {
        val rootfs = rootfs()
        val payload = ByteArray(1_000_000) { (it % 251).toByte() }
        val result = RootfsSafeWriter.writeAtomically(
            rootfs = rootfs,
            guestPath = "/var/lib/payload.bin",
            bytes = payload
        )
        assertTrue(result is RootfsSafeWriter.WriteResult.Written)
        assertArrayEquals(payload, File(rootfs, "var/lib/payload.bin").readBytes())
    }

    @Test
    fun `ensureDirectory refuses a symlinked component`() {
        val rootfs = rootfs()
        val outside = tmp.newFolder("outside")
        Files.createSymbolicLink(File(rootfs, "opt").toPath(), Path.of("../../outside"))

        val result = RootfsSafeWriter.ensureDirectory(rootfs, "/opt/app/bin")
        assertTrue(result is RootfsPathGuard.DirectoryResult.Rejected)
        assertEquals(0, outside.list()?.size ?: 0)
    }

    @Test
    fun `ensureDirectory creates a real nested chain`() {
        val rootfs = rootfs()
        val result = RootfsSafeWriter.ensureDirectory(rootfs, "/usr/local/bin")
        assertTrue(result is RootfsPathGuard.DirectoryResult.Ready)
        assertTrue(File(rootfs, "usr/local/bin").isDirectory)
        assertFalse(Files.isSymbolicLink(File(rootfs, "usr/local/bin").toPath()))
    }

    // ── I4-01: lexical/canonical root aliases ─────────────────────────────

    @Test
    fun `host target write accepts the lexical root alias`() {
        val (real, alias) = aliasedRootfs()
        File(real, "etc").mkdirs()

        val result = RootfsSafeWriter.writeAtomicallyToHostTarget(
            rootfs = alias,
            target = File(real, "etc/passwd"),
            bytes = "linexa:x:1000:1000::/home/linexa:/bin/bash\n".toByteArray()
        )
        assertTrue(result is RootfsSafeWriter.WriteResult.Written)
        assertEquals(
            "linexa:x:1000:1000::/home/linexa:/bin/bash\n",
            File(real, "etc/passwd").readText()
        )
        assertEquals("the canonical target", File(real, "etc/passwd").toPath().toRealPath(), (result as RootfsSafeWriter.WriteResult.Written).path)
    }

    @Test
    fun `host target write accepts a lexical alias target with a canonical root`() {
        val (real, alias) = aliasedRootfs()
        File(real, "etc").mkdirs()

        val result = RootfsSafeWriter.writeAtomicallyToHostTarget(
            rootfs = real,
            target = File(alias, "etc/passwd"),
            bytes = "root:x:0:0:root:/root:/bin/sh\n".toByteArray()
        )
        assertTrue(result is RootfsSafeWriter.WriteResult.Written)
        assertEquals("root:x:0:0:root:/root:/bin/sh\n", File(real, "etc/passwd").readText())
    }

    @Test
    fun `host target write creates a missing tail below an existing alias root`() {
        val (real, alias) = aliasedRootfs()
        File(real, "home/linexa").mkdirs()

        val result = RootfsSafeWriter.writeAtomicallyToHostTarget(
            rootfs = alias,
            target = File(real, "home/linexa/.config/user-dirs.dirs"),
            bytes = "XDG_DESKTOP_DIR=\"\$HOME/Desktop\"\n".toByteArray()
        )
        assertTrue(result is RootfsSafeWriter.WriteResult.Written)
        assertEquals(
            "XDG_DESKTOP_DIR=\"\$HOME/Desktop\"\n",
            File(real, "home/linexa/.config/user-dirs.dirs").readText()
        )
    }

    @Test
    fun `host target write refuses an escaping symlink through an alias`() {
        val (real, alias) = aliasedRootfs()
        val outside = tmp.newFolder("outside")
        Files.createSymbolicLink(File(real, "escape").toPath(), outside.toPath())

        val result = RootfsSafeWriter.writeAtomicallyToHostTarget(
            rootfs = alias,
            target = File(real, "escape/pwn"),
            bytes = "attacker".toByteArray()
        )
        assertTrue(result is RootfsSafeWriter.WriteResult.Failed)
        assertEquals(0, outside.list()?.size ?: 0)
    }

    @Test
    fun `host target write replaces a final symlink instead of following it`() {
        val (real, alias) = aliasedRootfs()
        val home = File(real, "home/alice").apply { mkdirs() }
        val realFile = File(home, "real").apply { writeText("real content") }
        val link = File(home, ".bashrc")
        Files.createSymbolicLink(link.toPath(), Path.of("real"))

        val result = RootfsSafeWriter.writeAtomicallyToHostTarget(
            rootfs = alias,
            target = File(real, "home/alice/.bashrc"),
            bytes = "managed".toByteArray(),
            onlyIfAbsent = true
        )
        assertTrue(result is RootfsSafeWriter.WriteResult.Written)
        assertFalse("the link must be replaced", Files.isSymbolicLink(link.toPath()))
        assertEquals("managed", link.readText())
        assertEquals("real content", realFile.readText())
    }

    @Test
    fun `guest path writes still work when the rootfs is an alias`() {
        val (real, alias) = aliasedRootfs()
        val result = write(alias, "/etc/profile.d/linexa.sh", "managed")
        assertTrue(result is RootfsSafeWriter.WriteResult.Written)
        assertEquals("managed", File(real, "etc/profile.d/linexa.sh").readText())
    }

    @Test
    fun `a containment change before the rename aborts the replacement`() {
        val (real, alias) = aliasedRootfs()
        val parent = File(real, "home/alice").apply { mkdirs() }
        val target = File(parent, "file").apply { writeText("original") }
        val outside = tmp.newFolder("outside")
        var revalidated = false

        val result = RootfsSafeWriter.writeToValidatedTarget(
            rootfs = alias,
            target = target.toPath(),
            bytes = "attacker".toByteArray(),
            permissions = RootfsSafeWriter.DEFAULT_FILE_PERMISSIONS,
            revalidate = {
                revalidated = true
                // Simulate the parent being moved out of the rootfs and
                // replaced by a symlink between validation and the rename.
                val moved = File(outside, "alice")
                Files.move(parent.toPath(), moved.toPath())
                Files.createSymbolicLink(parent.toPath(), moved.toPath())
                assertFalse(RootfsPathGuard.isHostPathContained(alias, parent))
                "parent escaped the rootfs before replacement"
            }
        )

        assertTrue("the pre-rename check must run", revalidated)
        assertTrue(result is RootfsSafeWriter.WriteResult.Failed)
        assertEquals("original", File(outside, "alice/file").readText())
        assertTrue(
            "the replaced parent must stay a link, not be accepted as the directory",
            Files.isSymbolicLink(parent.toPath())
        )
        assertTrue(
            "no temporary file may survive the abort",
            File(outside, "alice").listFiles().orEmpty().none { it.name.contains(".linexa-") }
        )
    }
}
