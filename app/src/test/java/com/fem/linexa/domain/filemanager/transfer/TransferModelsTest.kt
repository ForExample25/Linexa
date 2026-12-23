package com.fem.linexa.domain.filemanager.transfer

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * The byte pipeline the File Manager's import/export runs on.
 *
 * This is the class of test the old text-only importer could not have: it
 * asserted `readBytes().decodeToString()` behavior, so every case here
 * (binary payloads, null bytes, invalid UTF-8, multi-megabyte streams) was
 * impossible to represent. The copy is now size- and content-agnostic, so the
 * tests are ordinary byte/hash comparisons.
 */
class TransferModelsTest {

    // ── naming ──────────────────────────────────────────────────────────────

    @Test
    fun `sanitize keeps ordinary unicode names and extensions`() {
        assertEquals("photo (1).jpeg", TransferNaming.sanitize("photo (1).jpeg"))
        assertEquals("résumé — سالنامه.pdf", TransferNaming.sanitize("résumé — سالنامه.pdf"))
        assertEquals("a&b;c\$d[e].txt", TransferNaming.sanitize("a&b;c\$d[e].txt"))
    }

    @Test
    fun `sanitize turns separators into a single segment`() {
        val safe = TransferNaming.sanitize("../../etc/passwd")
        assertEquals(".._.._etc_passwd", safe)
        assertFalse(safe.orEmpty().contains('/'))
    }

    @Test
    fun `sanitize refuses dot segments and blanks`() {
        assertNull(TransferNaming.sanitize(null))
        assertNull(TransferNaming.sanitize("   "))
        assertNull(TransferNaming.sanitize("."))
        assertNull(TransferNaming.sanitize(".."))
        assertNull(TransferNaming.sanitize("..."))
    }

    @Test
    fun `sanitize caps very long names but keeps the extension`() {
        val long = "a".repeat(400) + ".tar.gz"
        val safe = TransferNaming.sanitize(long)!!
        assertTrue(safe.length <= TransferNaming.MAX_NAME_CHARS)
        assertTrue(safe.endsWith(".gz"))
    }

    @Test
    fun `unique name picks the first free variant`() {
        val taken = setOf("photo.jpg", "photo (1).jpg", "photo (2).jpg")
        assertEquals(
            "photo (3).jpg",
            TransferNaming.uniqueName("photo.jpg") { it in taken }
        )
    }

    @Test
    fun `unique name preserves dotfiles and extension-less names`() {
        assertEquals(".bashrc (1)", TransferNaming.uniqueName(".bashrc") { it == ".bashrc" })
        assertEquals("README (1)", TransferNaming.uniqueName("README") { it == "README" })
        assertEquals("archive.tar (1).gz", TransferNaming.uniqueName("archive.tar.gz") { it == "archive.tar.gz" })
    }

    // ── budget ──────────────────────────────────────────────────────────────

    @Test
    fun `required bytes is only known when every size is`() {
        assertEquals(30L, StorageBudget.requiredBytes(listOf(10L, 20L)))
        assertNull(StorageBudget.requiredBytes(listOf(10L, null)))
        assertNull(StorageBudget.requiredBytes(emptyList()))
    }

    @Test
    fun `insufficient storage requires both numbers`() {
        assertTrue(StorageBudget.isInsufficient(required = 100, available = 99))
        assertFalse(StorageBudget.isInsufficient(required = 100, available = 100))
        assertFalse(StorageBudget.isInsufficient(required = null, available = 1))
        assertFalse(StorageBudget.isInsufficient(required = 100_000, available = null))
    }

    // ── progress ────────────────────────────────────────────────────────────

    @Test
    fun `progress is indeterminate without a total and determinate with one`() {
        val unknown = TransferProgress(bytesTransferred = 500)
        assertNull(unknown.percent)

        val known = TransferProgress(bytesTransferred = 512, totalBytes = 1024)
        assertEquals(50, known.percent)

        val complete = TransferProgress(bytesTransferred = 1024, totalBytes = 1024)
        assertEquals(100, complete.percent)

        val empty = TransferProgress(bytesTransferred = 0, totalBytes = 0)
        assertEquals(100, empty.percent)
    }

    @Test
    fun `speed needs an elapsed window`() {
        assertNull(TransferProgress(startedAtMillis = 100, updatedAtMillis = 200).bytesPerSecond)
        val speed = TransferProgress(
            bytesTransferred = 2_000_000,
            startedAtMillis = 1_000,
            updatedAtMillis = 3_000
        ).bytesPerSecond
        assertEquals(1_000_000L, speed)
    }

    @Test
    fun `a skipped file is neither reported as imported nor as a failure`() {
        val summary = TransferSummary(completedFiles = 2, skippedFiles = 1)

        assertTrue("the batch itself succeeded", summary.isComplete)
        assertTrue("the skip must be reportable", summary.hasSkips)
        assertFalse("skip is a user choice, not a failure", summary.isFailure)
        assertFalse(summary.isPartial)
        assertEquals(1, summary.skippedFiles)
    }

    // ── the streaming copy ──────────────────────────────────────────────────

    @Test
    fun `copy preserves a zero-byte payload`() {
        val out = ByteArrayOutputStream()
        val bytes = StreamCopy.copy(ByteArrayInputStream(ByteArray(0)), out)
        assertEquals(0L, bytes)
        assertEquals(0, out.size())
    }

    @Test
    fun `copy preserves null bytes and invalid utf-8 exactly`() {
        // 0x00, 0xC3 0x28 (invalid UTF-8), 0xFF, 0xFE and the bytes of a PNG
        // header: this is what the old decodeToString() path corrupted or
        // rejected.
        val payload = byteArrayOf(
            0x00, 0x01, 0x02, 0x7F,
            0xC3.toByte(), 0x28,
            0xFF.toByte(), 0xFE.toByte(),
            0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A
        )
        val out = ByteArrayOutputStream()
        val count = StreamCopy.copy(ByteArrayInputStream(payload), out)
        assertEquals(payload.size.toLong(), count)
        assertTrue(payload.contentEquals(out.toByteArray()))
    }

    @Test
    fun `copy stream preserves five megabytes and reports every chunk`() {
        val size = 5 * 1024 * 1024 + 17
        val payload = pattern(size)
        val digestBefore = sha256(payload)
        val out = ByteArrayOutputStream(size)
        val chunks = ArrayList<Long>()
        val copied = StreamCopy.copy(
            input = ByteArrayInputStream(payload),
            output = out,
            onBytes = { chunks += it }
        )
        assertEquals(size.toLong(), copied)
        assertEquals(size / StreamCopy.BUFFER_BYTES + 1, chunks.size)
        assertEquals(digestBefore, sha256(out.toByteArray()))
    }

    @Test
    fun `copy honours cancellation before committing a full payload`() {
        var chunks = 0
        val out = ByteArrayOutputStream()
        try {
            StreamCopy.copy(
                input = InfiniteStream(),
                output = out,
                isCancelled = { ++chunks > 3 }
            )
            fail("expected TransferCancelledException")
        } catch (_: TransferCancelledException) {
            // Expected: the caller aborts and never installs the file.
        }
        assertTrue(out.size() <= 4 * StreamCopy.BUFFER_BYTES)
    }

    @Test
    fun `copy propagates a source read failure`() {
        val out = ByteArrayOutputStream()
        try {
            StreamCopy.copy(
                input = object : InputStream() {
                    override fun read(): Int = throw IOException("provider died")
                },
                output = out
            )
            fail("expected IOException")
        } catch (e: IOException) {
            assertEquals("provider died", e.message)
        }
    }

    private fun pattern(size: Int): ByteArray {
        val data = ByteArray(size)
        for (i in data.indices) data[i] = (i * 31 + i / 7).toByte()
        return data
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }

    /** Endless stream used to prove cancellation interrupts the loop. */
    private class InfiniteStream : InputStream() {
        private var index = 0L
        override fun read(): Int {
            index++
            return (index % 251).toInt()
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            for (i in 0 until len) b[off + i] = ((index + i) % 251).toByte()
            index += len
            return len
        }
    }
}
