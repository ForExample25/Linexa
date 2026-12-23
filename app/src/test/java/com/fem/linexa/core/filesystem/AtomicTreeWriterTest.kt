package com.fem.linexa.core.filesystem

import com.fem.linexa.domain.filemanager.transfer.TransferNaming
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Paths
import java.security.MessageDigest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * The staging + atomic-rename core of every import.
 *
 * These are the guarantees a file manager is judged on, expressed as ordinary
 * filesystem assertions: the destination is either absent/untouched or
 * complete, the staging file never survives a failure, and a path/symlink
 * cannot redirect a write outside the tree.
 */
class AtomicTreeWriterTest {

    @get:Rule
    val temporary = TemporaryFolder()

    private lateinit var root: File
    private lateinit var home: File

    @Before
    fun setUp() {
        root = temporary.newFolder("rootfs")
        home = File(root, "home/linexa/Documents").apply { mkdirs() }
    }

    private fun write(
        name: String,
        payload: ByteArray,
        expectedSize: Long? = payload.size.toLong(),
        replaceExisting: Boolean = true
    ): AtomicTreeWriter.Result = AtomicTreeWriter.writeStream(
        root = root,
        guestPath = "/home/linexa/Documents/$name",
        input = ByteArrayInputStream(payload),
        expectedSize = expectedSize,
        replaceExisting = replaceExisting
    )

    @Test
    fun `writes a binary file exactly`() {
        val payload = ByteArray(4096) { (it * 7).toByte() }
        val result = write("image.png", payload)
        assertTrue(result is AtomicTreeWriter.Result.Committed)
        val target = File(home, "image.png")
        assertTrue(target.isFile)
        assertEquals(payload.size.toLong(), target.length())
        assertTrue(payload.contentEquals(target.readBytes()))
        assertEquals(sha256(payload), sha256(target.readBytes()))
    }

    @Test
    fun `writes a zero-byte file as a real file`() {
        val result = write("empty.bin", ByteArray(0))
        assertTrue(result is AtomicTreeWriter.Result.Committed)
        val target = File(home, "empty.bin")
        assertTrue(target.isFile)
        assertEquals(0L, target.length())
    }

    @Test
    fun `streams multi-megabyte content without a whole-file buffer`() {
        val size = 6 * 1024 * 1024 + 3
        val payload = ByteArray(size) { (it % 251).toByte() }
        val expected = sha256(payload)
        val result = write("archive.zip", payload)
        assertTrue(result is AtomicTreeWriter.Result.Committed)
        val target = File(home, "archive.zip")
        assertEquals(size.toLong(), target.length())
        assertEquals(expected, sha256(target.readBytes()))
    }

    @Test
    fun `keeps unicode and shell-sensitive names as one segment`() {
        val name = TransferNaming.sanitize("résumé — a&b;c\$d 'quoted'.txt")!!
        val result = write(name, "hello".toByteArray())
        assertTrue(result is AtomicTreeWriter.Result.Committed)
        assertTrue(File(home, name).isFile)
        assertEquals("hello", File(home, name).readText())
    }

    @Test
    fun `replaces an existing destination atomically and keeps permissions`() {
        val target = File(home, "notes.txt").apply { writeText("old") }
        Files.setPosixFilePermissions(target.toPath(), setOf(
            java.nio.file.attribute.PosixFilePermission.OWNER_READ,
            java.nio.file.attribute.PosixFilePermission.OWNER_WRITE,
            java.nio.file.attribute.PosixFilePermission.GROUP_READ,
            java.nio.file.attribute.PosixFilePermission.OTHERS_READ
        ))
        val result = write("notes.txt", "new".toByteArray())
        assertTrue(result is AtomicTreeWriter.Result.Committed)
        assertEquals("new", target.readText())
        assertEquals(
            setOf(
                java.nio.file.attribute.PosixFilePermission.OWNER_READ,
                java.nio.file.attribute.PosixFilePermission.OWNER_WRITE,
                java.nio.file.attribute.PosixFilePermission.GROUP_READ,
                java.nio.file.attribute.PosixFilePermission.OTHERS_READ
            ),
            Files.getPosixFilePermissions(target.toPath())
        )
    }

    @Test
    fun `an aborted write leaves neither destination nor staging file`() {
        val pending = AtomicTreeWriter.open(root, "/home/linexa/Documents/video.mp4")
        assertNotNull(pending)
        pending!!.stream.write(ByteArray(128 * 1024))
        pending.abort()

        assertFalse(File(home, "video.mp4").exists())
        assertTrue(stagingFiles(home).isEmpty())
    }

    @Test
    fun `a failed short read never installs the partial file`() {
        val payload = ByteArray(1024) { 1 }
        val result = AtomicTreeWriter.writeStream(
            root = root,
            guestPath = "/home/linexa/Documents/photo.jpg",
            input = ByteArrayInputStream(payload),
            expectedSize = 4096L
        )
        assertTrue(result is AtomicTreeWriter.Result.Failed)
        assertFalse(File(home, "photo.jpg").exists())
        assertTrue(stagingFiles(home).isEmpty())
    }

    @Test
    fun `cancellation deletes the staging file and keeps the previous content`() {
        val target = File(home, "doc.pdf").apply { writeText("previous") }
        var chunks = 0
        val result = AtomicTreeWriter.writeStream(
            root = root,
            guestPath = "/home/linexa/Documents/doc.pdf",
            input = object : InputStream() {
                override fun read(): Int = 0
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    b.fill(7, off, off + len)
                    return len
                }
            },
            isCancelled = { ++chunks > 2 }
        )
        assertEquals(AtomicTreeWriter.Result.Cancelled, result)
        assertEquals("previous", target.readText())
        assertTrue(stagingFiles(home).isEmpty())
    }

    @Test
    fun `cleans a stale staging file left by a previous process`() {
        val stale = File(home, stagingName()).apply { writeText("partial") }
        stale.setLastModified(System.currentTimeMillis() - 2 * 60 * 60 * 1000L)
        val fresh = File(home, stagingName()).apply { writeText("in flight") }

        val removed = AtomicTreeWriter.sweepStaleTemps(File(home, "."))
        assertEquals(1, removed)
        assertFalse(stale.exists())
        assertTrue(fresh.exists())
    }

    @Test
    fun `staging-name detection is exact`() {
        val valid = stagingName()
        assertTrue(AtomicTreeWriter.isStagingName(valid))
        assertFalse(
            "prefix/suffix alone is not enough",
            AtomicTreeWriter.isStagingName(AtomicTreeWriter.TEMP_PREFIX + "dead.tmp")
        )
        assertFalse(
            "a truncated UUID is not a staging file",
            AtomicTreeWriter.isStagingName(valid.removeSuffix(".tmp"))
        )
        assertFalse(
            "extra text after the UUID is not a staging file",
            AtomicTreeWriter.isStagingName(valid.removeSuffix(".tmp") + "-extra.tmp")
        )
        assertFalse(AtomicTreeWriter.isStagingName("ordinary.txt"))
    }

    @Test
    fun `sweep never deletes an old user file that only resembles staging`() {
        val nearMiss = File(home, AtomicTreeWriter.TEMP_PREFIX + "notes.tmp")
            .apply { writeText("keep me") }
        nearMiss.setLastModified(System.currentTimeMillis() - 2 * 60 * 60 * 1000L)

        val removed = AtomicTreeWriter.sweepStaleTemps(File(home, "."))

        assertEquals(0, removed)
        assertTrue(nearMiss.exists())
        assertEquals("keep me", nearMiss.readText())
    }

    @Test
    fun `never writes through a final symlink`() {
        val outside = File(root, "home/linexa/real.txt").apply { writeText("real") }
        File(home, "link.txt").toPath().let { link ->
            Files.createSymbolicLink(link, Paths.get("../../real.txt"))
        }
        assertTrue(Files.isSymbolicLink(File(home, "link.txt").toPath()))

        val result = write("link.txt", "payload".toByteArray())
        assertTrue(result is AtomicTreeWriter.Result.Committed)
        assertFalse(Files.isSymbolicLink(File(home, "link.txt").toPath()))
        assertEquals("payload", File(home, "link.txt").readText())
        // The link target itself was never modified.
        assertEquals("real", outside.readText())
    }

    @Test
    fun `rejects a dot-dot traversal and an absolute escape`() {
        val outside = File(root.parentFile, "escaped.txt")
        val traversal = AtomicTreeWriter.writeStream(
            root = root,
            guestPath = "/home/linexa/../../escaped.txt",
            input = ByteArrayInputStream(byteArrayOf(1))
        )
        assertTrue(traversal is AtomicTreeWriter.Result.Failed)
        assertFalse(outside.exists())

        val nonAbsolute = AtomicTreeWriter.writeStream(
            root = root,
            guestPath = "home/linexa/relative.txt",
            input = ByteArrayInputStream(byteArrayOf(1))
        )
        assertTrue(nonAbsolute is AtomicTreeWriter.Result.Failed)
    }

    @Test
    fun `refuses a destination whose parent does not exist`() {
        val result = AtomicTreeWriter.writeStream(
            root = root,
            guestPath = "/home/linexa/missing/photo.jpg",
            input = ByteArrayInputStream(byteArrayOf(1))
        )
        assertTrue(result is AtomicTreeWriter.Result.Failed)
        assertFalse(File(root, "home/linexa/missing").exists())
    }

    @Test
    fun `ensure directory creates nested real directories once`() {
        assertNull(AtomicTreeWriter.ensureDirectory(root, "/home/linexa/Pictures/2026/December"))
        val dir = File(root, "home/linexa/Pictures/2026/December")
        assertTrue(dir.isDirectory)
        // Idempotent: a second call is a no-op, not an error.
        assertNull(AtomicTreeWriter.ensureDirectory(root, "/home/linexa/Pictures/2026/December"))
        // A file blocks a directory of the same name.
        File(home, "blocked").writeText("x")
        assertNotNull(AtomicTreeWriter.ensureDirectory(root, "/home/linexa/Documents/blocked"))
    }

    @Test
    fun `createStaging supports random-access writes and installs on demand`() {
        val target = File(home, "config.bin").apply { writeText("0123456789") }
        val staging = AtomicTreeWriter.createStaging(
            root = root,
            guestPath = "/home/linexa/Documents/config.bin",
            copyExisting = true
        )
        assertNotNull(staging)
        // The staging file starts as a copy of the destination.
        assertEquals("0123456789", staging!!.file.toFile().readText())
        java.io.RandomAccessFile(staging.file.toFile(), "rw").use { raf ->
            raf.seek(4)
            raf.write("XX".toByteArray())
        }
        val result = staging.install()
        assertTrue(result is AtomicTreeWriter.Result.Committed)
        assertEquals("0123XX6789", target.readText())
        assertTrue(stagingFiles(home).isEmpty())
    }

    @Test
    fun `staging discard leaves the destination untouched`() {
        val target = File(home, "keep.txt").apply { writeText("keep") }
        val staging = AtomicTreeWriter.createStaging(
            root = root,
            guestPath = "/home/linexa/Documents/keep.txt",
            copyExisting = true
        )!!
        staging.discard()
        assertEquals("keep", target.readText())
        assertTrue(stagingFiles(home).isEmpty())
    }

    private fun stagingName(): String =
        AtomicTreeWriter.TEMP_PREFIX + java.util.UUID.randomUUID() + ".tmp"

    private fun stagingFiles(directory: File): List<File> =
        directory.listFiles().orEmpty().filter { AtomicTreeWriter.isStagingName(it.name) }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
