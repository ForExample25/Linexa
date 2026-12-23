package com.fem.linexa.core.filesystem

import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * regression tests for [RootfsPathGuard].
 *
 * These tests reproduce the exact lexical-prefix weakness the audit
 * found (`File(rootfs, home).startsWith(rootfs)`) and pin the component-wise
 * resolver that replaced it. Every negative case asserts real filesystem
 * state: no host file or directory may be created or modified outside the
 * canonical rootfs.
 */
class RootfsPathGuardTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun rootfs(name: String = "rootfs"): File = tmp.newFolder(name)

    /**
     * The Android shape: one real directory reached through a second host
     * path (a symlink) that persists in configuration. `/data/user/0/...`
     * and `/data/data/...` behave the same way on device.
     */
    private fun aliasedRootfs(name: String = "rootfs"): Pair<File, File> {
        val real = tmp.newFolder("$name-real")
        val alias = File(tmp.newFolder("$name-alias"), name)
        Files.createSymbolicLink(alias.toPath(), real.toPath())
        return real to alias
    }

    private fun inside(path: Path, rootfs: File): Boolean =
        path.toAbsolutePath().normalize().startsWith(rootfs.toPath().toRealPath())

    private fun resolve(rootfs: File, guestPath: String, allowFinalSymlink: Boolean = true) =
        RootfsPathGuard.resolveGuestPath(
            rootfs = rootfs,
            guestPath = guestPath,
            rejectDotDot = true,
            allowFinalSymlink = allowFinalSymlink
        )

    // ── guest home shapes required by the mission ─────────────────────────

    @Test
    fun `root home resolves inside the rootfs`() {
        val rootfs = rootfs()
        val result = resolve(rootfs, "/root")
        assertTrue(result is RootfsPathGuard.Resolution.Inside)
        result as RootfsPathGuard.Resolution.Inside
        assertEquals(File(rootfs, "root").toPath().toAbsolutePath().normalize(), result.resolvedPath)
        assertFalse("a missing home is not reported as existing", result.existed)
    }

    @Test
    fun `home user and hyphenated user resolve inside the rootfs`() {
        val rootfs = rootfs()
        listOf("/home/user", "/home/test-user").forEach { guestPath ->
            val result = resolve(rootfs, guestPath)
            assertTrue("$guestPath must be accepted", result is RootfsPathGuard.Resolution.Inside)
            assertTrue(
                "$guestPath must stay inside the rootfs",
                inside((result as RootfsPathGuard.Resolution.Inside).resolvedPath, rootfs)
            )
        }
    }

    @Test
    fun `dot dot traversal is rejected`() {
        val rootfs = rootfs()
        val result = resolve(rootfs, "/home/../data")
        assertTrue(result is RootfsPathGuard.Resolution.Rejected)
        assertTrue(
            (result as RootfsPathGuard.Resolution.Rejected).reason.contains("..")
        )
    }

    @Test
    fun `absolute host path cannot escape because guest absolute is rootfs relative`() {
        val rootfs = rootfs()
        // Inside PRoot `/data/...` is a GUEST path; the guard must resolve it
        // below the rootfs, never at the Android host path with that name.
        val hostLike = "/data/user/0/com.example.app/files/home/outside"
        val result = resolve(rootfs, hostLike)
        assertTrue(result is RootfsPathGuard.Resolution.Inside)
        result as RootfsPathGuard.Resolution.Inside
        assertTrue(inside(result.resolvedPath, rootfs))
        assertTrue(
            "the guest path must be re-rooted under the rootfs",
            result.resolvedPath.toString().startsWith(rootfs.toPath().toRealPath().toString())
        )
    }

    @Test
    fun `prefix collision sibling is not treated as inside`() {
        val rootfs = rootfs("rootfs")
        val sibling = tmp.newFolder("rootfs-evil")

        // The exact historical weakness: a string prefix check accepts the
        // traversal path because the unresolved text begins with the rootfs.
        val lexical = File(rootfs, "../rootfs-evil")
        assertTrue(
            "reproduction: the old startsWith check accepts a sibling",
            lexical.path.startsWith(rootfs.path)
        )
        assertFalse(
            "component-wise containment must reject the same sibling",
            RootfsPathGuard.isHostPathContained(rootfs, sibling)
        )

        val result = resolve(rootfs, "/../rootfs-evil")
        assertTrue(result is RootfsPathGuard.Resolution.Rejected)

        // Nothing may have been created in the sibling.
        assertEquals(0, sibling.list()?.size ?: 0)
    }

    @Test
    fun `symlink to an internal directory is followed`() {
        val rootfs = rootfs()
        val real = File(rootfs, "real-home")
        require(real.mkdirs())
        Files.createSymbolicLink(File(rootfs, "home-link").toPath(), Path.of("real-home"))

        val result = resolve(rootfs, "/home-link")
        assertTrue(result is RootfsPathGuard.Resolution.Inside)
        result as RootfsPathGuard.Resolution.Inside
        assertTrue(result.existed)
        assertTrue(result.isDirectory)
        assertTrue(result.finalIsSymlink)
        assertTrue(result.followedSymlink)
        assertEquals(real.toPath().toRealPath(), result.resolvedPath.toRealPath())
    }

    @Test
    fun `symlink that climbs outside the rootfs is rejected`() {
        val rootfs = rootfs()
        val outside = tmp.newFolder("outside")
        Files.createSymbolicLink(File(rootfs, "escape").toPath(), Path.of("../../outside"))

        val result = resolve(rootfs, "/escape")
        assertTrue(result is RootfsPathGuard.Resolution.Rejected)
        assertTrue(
            (result as RootfsPathGuard.Resolution.Rejected).reason.contains("above the rootfs")
        )
        assertEquals(0, outside.list()?.size ?: 0)
    }

    @Test
    fun `symlink chain is followed and a cycle is rejected`() {
        val rootfs = rootfs()
        val real = File(rootfs, "real")
        require(real.mkdirs())
        Files.createSymbolicLink(File(rootfs, "a").toPath(), Path.of("b"))
        Files.createSymbolicLink(File(rootfs, "b").toPath(), Path.of("real"))

        val chain = resolve(rootfs, "/a")
        assertTrue(chain is RootfsPathGuard.Resolution.Inside)
        assertEquals(real.toPath().toRealPath(), (chain as RootfsPathGuard.Resolution.Inside).resolvedPath.toRealPath())

        Files.createSymbolicLink(File(rootfs, "cycle-a").toPath(), Path.of("cycle-b"))
        Files.createSymbolicLink(File(rootfs, "cycle-b").toPath(), Path.of("cycle-a"))
        val cycle = resolve(rootfs, "/cycle-a")
        assertTrue(cycle is RootfsPathGuard.Resolution.Rejected)
        assertTrue(
            (cycle as RootfsPathGuard.Resolution.Rejected).reason.contains("hops")
        )
    }

    @Test
    fun `broken symlink is reported as missing and can be refused`() {
        val rootfs = rootfs()
        Files.createSymbolicLink(File(rootfs, "broken").toPath(), Path.of("missing-target"))

        val allowed = resolve(rootfs, "/broken")
        assertTrue(allowed is RootfsPathGuard.Resolution.Inside)
        allowed as RootfsPathGuard.Resolution.Inside
        assertFalse(allowed.existed)
        assertTrue(allowed.finalIsSymlink)

        val refused = resolve(rootfs, "/broken", allowFinalSymlink = false)
        assertTrue(refused is RootfsPathGuard.Resolution.Rejected)
    }

    @Test
    fun `final symlink is refused when the caller requires a real directory`() {
        val rootfs = rootfs()
        val real = File(rootfs, "real")
        require(real.mkdirs())
        Files.createSymbolicLink(File(rootfs, "link").toPath(), Path.of("real"))

        val result = resolve(rootfs, "/link", allowFinalSymlink = false)
        assertTrue(result is RootfsPathGuard.Resolution.Rejected)
        assertTrue((result as RootfsPathGuard.Resolution.Rejected).reason.contains("symlink"))
    }

    @Test
    fun `nonexistent nested home is returned lexically and created component by component`() {
        val rootfs = rootfs()
        val result = resolve(rootfs, "/home/alice")
        assertTrue(result is RootfsPathGuard.Resolution.Inside)
        result as RootfsPathGuard.Resolution.Inside
        assertFalse(result.existed)

        val created = RootfsPathGuard.createDirectoriesNoFollow(rootfs, result.resolvedPath)
        assertTrue(created is RootfsPathGuard.DirectoryResult.Ready)
        assertTrue(File(rootfs, "home/alice").isDirectory)
    }

    @Test
    fun `existing home directory is preserved`() {
        val rootfs = rootfs()
        val home = File(rootfs, "home/alice")
        require(home.mkdirs())
        File(home, "keep.txt").writeText("user data")

        val result = resolve(rootfs, "/home/alice")
        assertTrue(result is RootfsPathGuard.Resolution.Inside)
        result as RootfsPathGuard.Resolution.Inside
        assertTrue(result.existed)
        assertTrue(result.isDirectory)

        val created = RootfsPathGuard.createDirectoriesNoFollow(rootfs, result.resolvedPath)
        assertTrue(created is RootfsPathGuard.DirectoryResult.Ready)
        assertFalse("an existing home must not be re-created", (created as RootfsPathGuard.DirectoryResult.Ready).created)
        assertEquals("user data", File(home, "keep.txt").readText())
    }

    @Test
    fun `whitespace and unicode home components are preserved`() {
        val rootfs = rootfs()
        val guestPath = "/home/space user/ünïcode"
        val result = resolve(rootfs, guestPath)
        assertTrue(result is RootfsPathGuard.Resolution.Inside)
        result as RootfsPathGuard.Resolution.Inside
        val created = RootfsPathGuard.createDirectoriesNoFollow(rootfs, result.resolvedPath)
        assertTrue(created is RootfsPathGuard.DirectoryResult.Ready)
        assertTrue(File(rootfs, "home/space user/ünïcode").isDirectory)
    }

    @Test
    fun `directory creation refuses a symlinked component`() {
        val rootfs = rootfs()
        val outside = tmp.newFolder("outside")
        Files.createSymbolicLink(File(rootfs, "home").toPath(), Path.of("../../outside"))

        val result = RootfsPathGuard.createDirectoriesNoFollow(
            rootfs,
            rootfs.toPath().resolve("home/alice")
        )
        assertTrue(result is RootfsPathGuard.DirectoryResult.Rejected)
        assertEquals("the link target must not be written", 0, outside.list()?.size ?: 0)
        assertFalse(File(outside, "alice").exists())
    }

    @Test
    fun `directory creation outside the rootfs is rejected`() {
        val rootfs = rootfs()
        val outside = tmp.newFolder("outside")
        val result = RootfsPathGuard.createDirectoriesNoFollow(rootfs, outside.toPath())
        assertTrue(result is RootfsPathGuard.DirectoryResult.Rejected)
        assertEquals(0, outside.list()?.size ?: 0)
    }

    @Test
    fun `nul byte and relative guest paths are rejected`() {
        val rootfs = rootfs()
        assertTrue(resolve(rootfs, "/home/\u0000alice") is RootfsPathGuard.Resolution.Rejected)
        assertTrue(resolve(rootfs, "home/alice") is RootfsPathGuard.Resolution.Rejected)
    }

    @Test
    fun `symlink with an absolute target is interpreted as guest absolute`() {
        val rootfs = rootfs()
        val real = File(rootfs, "real")
        require(real.mkdirs())
        // A host absolute path would escape; PRoot semantics make it guest
        // absolute, so it must resolve under the rootfs.
        Files.createSymbolicLink(File(rootfs, "abs-link").toPath(), Path.of("/real"))

        val result = resolve(rootfs, "/abs-link")
        assertTrue(result is RootfsPathGuard.Resolution.Inside)
        result as RootfsPathGuard.Resolution.Inside
        assertEquals(real.toPath().toRealPath(), result.resolvedPath.toRealPath())
    }

    // ── I4-01: lexical/canonical root aliases ─────────────────────────────

    @Test
    fun `canonical host target rebases the root alias in both directions`() {
        val (real, alias) = aliasedRootfs()
        File(real, "etc").mkdirs()
        val canonical = real.toPath().toRealPath()
        val expected = canonical.resolve("etc/passwd")

        assertEquals(
            "canonical target under a lexical alias root",
            expected,
            RootfsPathGuard.canonicalHostTarget(alias, File(real, "etc/passwd").toPath())
        )
        assertEquals(
            "lexical alias target under a canonical root",
            expected,
            RootfsPathGuard.canonicalHostTarget(real, File(alias, "etc/passwd").toPath())
        )
    }

    @Test
    fun `a missing target uses the nearest existing canonical ancestor`() {
        val (real, alias) = aliasedRootfs()
        File(real, "home/linexa").mkdirs()
        val expected = real.toPath().toRealPath()
            .resolve("home/linexa/.config/user-dirs.dirs")

        assertEquals(
            expected,
            RootfsPathGuard.canonicalHostTarget(
                alias,
                File(real, "home/linexa/.config/user-dirs.dirs").toPath()
            )
        )
        assertEquals(
            expected,
            RootfsPathGuard.canonicalHostTarget(
                real,
                File(alias, "home/linexa/.config/user-dirs.dirs").toPath()
            )
        )
    }

    @Test
    fun `guest path mapping accepts both root spellings`() {
        val (real, alias) = aliasedRootfs()
        File(real, "etc").mkdirs()

        assertEquals("/etc/passwd", RootfsPathGuard.guestPathForHostTarget(alias, File(real, "etc/passwd")))
        assertEquals("/etc/passwd", RootfsPathGuard.guestPathForHostTarget(real, File(alias, "etc/passwd")))
    }

    @Test
    fun `an escaping symlink is rejected through either root spelling`() {
        val (real, alias) = aliasedRootfs()
        val outside = tmp.newFolder("outside")
        Files.createSymbolicLink(File(real, "escape").toPath(), outside.toPath())

        assertFalse(
            "leaf below an escaping link (alias root)",
            RootfsPathGuard.isHostPathContained(alias, File(real, "escape/file"))
        )
        assertFalse(
            "leaf below an escaping link (canonical root)",
            RootfsPathGuard.isHostPathContained(real, File(alias, "escape/file"))
        )
        assertFalse(
            "the escaping link itself",
            RootfsPathGuard.isHostPathContained(alias, File(real, "escape"))
        )
        assertEquals(0, outside.list()?.size ?: 0)
    }

    @Test
    fun `directory creation accepts an aliased root and creates the canonical tail`() {
        val (real, alias) = aliasedRootfs()

        val first = RootfsPathGuard.createDirectoriesNoFollow(
            alias,
            real.toPath().resolve("home/alice")
        )
        assertTrue(first is RootfsPathGuard.DirectoryResult.Ready)
        assertTrue(File(real, "home/alice").isDirectory)

        val second = RootfsPathGuard.createDirectoriesNoFollow(
            real,
            alias.toPath().resolve("srv/app")
        )
        assertTrue(second is RootfsPathGuard.DirectoryResult.Ready)
        assertTrue(File(real, "srv/app").isDirectory)
    }

    @Test
    fun `directory creation through an alias still refuses an escaping symlink`() {
        val (real, alias) = aliasedRootfs()
        val outside = tmp.newFolder("outside")
        Files.createSymbolicLink(File(real, "home").toPath(), outside.toPath())

        val result = RootfsPathGuard.createDirectoriesNoFollow(
            alias,
            real.toPath().resolve("home/alice")
        )
        assertTrue(result is RootfsPathGuard.DirectoryResult.Rejected)
        assertEquals("the link target must not be written", 0, outside.list()?.size ?: 0)
        assertFalse(File(outside, "alice").exists())
    }
}
