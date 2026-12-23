package com.fem.linexa.domain.filemanager

import com.fem.linexa.domain.runtime.CommandExecutor
import com.fem.linexa.domain.runtime.CommandResult
import java.io.File
import java.io.IOException
import java.nio.file.AccessDeniedException
import java.nio.file.Files
import java.nio.file.Paths
import java.nio.file.attribute.PosixFilePermissions
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** The host write route, and the bind-mount boundary it must not cross. */
class WorkspaceFileManagerHostWriteTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var rootfs: File
    private lateinit var subject: WorkspaceFileManagerImpl

    /** Records fallbacks; succeeds without touching anything. */
    private val guest = object : CommandExecutor {
        val commands = mutableListOf<String>()

        override suspend fun execCommand(workspaceId: String, command: String): CommandResult {
            commands += command
            return CommandResult(0, "")
        }

        override suspend fun execCommandStreaming(
            workspaceId: String,
            command: String,
            timeoutSeconds: Long,
            onLine: (String) -> Unit
        ): CommandResult = error("unexpected streaming exec")
    }

    @Before
    fun setUp() {
        rootfs = File(tmp.root, "rootfs").apply { mkdirs() }
        listOf("home", "mnt/shared", "opt").forEach { File(rootfs, it).mkdirs() }
        val view = RootfsView(rootfs, listOf("/mnt/shared"))
        subject = WorkspaceFileManagerImpl(object : WorkspaceRootfsLocator {
            override fun viewFor(workspaceId: String) = view
        })
    }

    private fun write(path: String, content: String) = runBlocking {
        subject.writeFile(guest, "ws", path, content)
    }

    private fun link(at: String, target: String) {
        Files.createSymbolicLink(File(rootfs, at).toPath(), Paths.get(target))
    }

    /**
     * Creates the hard link the test needs, or skips this test when the host refuses one.
     *
     * Android's SELinux policy for `untrusted_app_27` denies `link(2)` on `app_data_file`
     * (`avc: denied { link } ... tclass=file permissive=0`), so no hard link can be created
     * in the temporary folder on that host, whatever the filesystem. That is a host
     * limitation, not a defect in the code under test, so the test is skipped with the
     * kernel's own reason in the assumption message and on stdout.
     *
     * This is deliberately narrow: the catch wraps only link creation (test fixture setup),
     * never the write path under test, and only kernel refusals are treated as
     * environmental. On a non-Android host such as Linux CI a refused hard link is a
     * test-infrastructure failure and is rethrown, so the hard-link route is always
     * exercised there.
     */
    private fun hardLinkOrSkip(target: File, link: File) {
        try {
            Files.createLink(link.toPath(), target.toPath())
        } catch (e: UnsupportedOperationException) {
            skipOrFailHardLink(e)
        } catch (e: IOException) {
            if (!isEnvironmentalLinkRefusal(e)) throw e
            skipOrFailHardLink(e)
        }
    }

    private fun skipOrFailHardLink(e: Exception) {
        if (!isAndroidHost()) throw AssertionError("hard links must work on Linux CI: $e", e)
        val reason = "hard links denied by this Android host's SELinux policy: $e"
        println("SKIPPED hard-link test: $reason")
        Assume.assumeTrue(reason, false)
    }

    /** Kernel refusals that mean "this host cannot create hard links", not a code defect. */
    private fun isEnvironmentalLinkRefusal(e: IOException): Boolean =
        e is AccessDeniedException ||
            e.message?.contains("Operation not supported", ignoreCase = true) == true ||
            e.message?.contains("Function not implemented", ignoreCase = true) == true

    /** Android hosts carry `ANDROID_ROOT` and `/system/build.prop`; Linux CI does not. */
    private fun isAndroidHost(): Boolean =
        System.getenv("ANDROID_ROOT") != null || File("/system/build.prop").isFile

    @Test
    fun `large content is written byte exact without a guest process`() {
        val content = "apt update\n".repeat(50_000) + "no newline at end"
        assertEquals(FileOpResult.Ok(Unit), write("/home/big.sh", content))
        assertArrayEquals(content.toByteArray(), File(rootfs, "home/big.sh").readBytes())
        assertEquals(listOf("big.sh"), File(rootfs, "home").list()!!.toList())
        assertTrue(guest.commands.isEmpty())
    }

    @Test
    fun `replacing a file keeps its mode`() {
        val file = File(rootfs, "home/run").apply { writeText("old") }
        Files.setPosixFilePermissions(file.toPath(), PosixFilePermissions.fromString("rwxr-xr-x"))
        write("/home/run", "new")
        assertEquals("new", file.readText())
        assertTrue(file.canExecute())
    }

    @Test
    fun `a guest absolute symlink stays a link and its target is written`() {
        File(rootfs, "opt/real").writeText("old")
        link("home/link", "/opt/real")
        write("/home/link", "new")
        assertTrue(Files.isSymbolicLink(File(rootfs, "home/link").toPath()))
        assertEquals("new", File(rootfs, "opt/real").readText())
    }

    @Test
    fun `a symlink into a bind mount goes to the guest, not to the hidden folder`() = runBlocking {
        link("home/shared", "/mnt/shared")
        File(rootfs, "mnt/shared/hidden").writeText("under the mount")

        write("/home/shared/new.txt", "x")
        assertTrue(!File(rootfs, "mnt/shared/new.txt").exists())
        assertEquals(1, guest.commands.size)

        // Reads must not serve the hidden folder either.
        subject.readFile(guest, "ws", "/home/shared/hidden")
        assertEquals(2, guest.commands.size)
    }

    @Test
    fun `hard linked targets are left to the guest`() {
        val file = File(rootfs, "home/a").apply { writeText("old") }
        hardLinkOrSkip(file, File(rootfs, "home/b"))

        write("/home/a", "new")

        assertEquals("old", file.readText())
        assertEquals("old", File(rootfs, "home/b").readText())
        assertEquals(1, guest.commands.size)
    }

    @Test
    fun `dangling symlink targets are left to the guest`() {
        link("home/dangling", "/opt/missing")

        write("/home/dangling", "new")

        assertTrue(!File(rootfs, "opt/missing").exists())
        assertEquals(1, guest.commands.size)
    }
}
