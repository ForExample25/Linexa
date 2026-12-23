package com.fem.linexa.service.runtime.exec

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * pins the two bounded-capture windows that `ProcessRunner` (and the
 * extraction/fixup call sites) rely on. These are pure byte-buffer tests — no
 * child process is started.
 */
class BoundedOutputTest {

    @Test
    fun `head keeps the first bytes and still counts everything`() {
        val buffer = BoundedOutputHead(maxBytes = 4)
        buffer.feed("abcdef".toByteArray(), 6)
        assertEquals("abcd", buffer.text())
        assertEquals(6L, buffer.total)
    }

    @Test
    fun `head ignores bytes after the bound`() {
        val buffer = BoundedOutputHead(maxBytes = 4)
        buffer.feed("abcd".toByteArray(), 4)
        buffer.feed("efgh".toByteArray(), 4)
        assertEquals("abcd", buffer.text())
        assertEquals(8L, buffer.total)
    }

    @Test
    fun `head never grows past the configured bound`() {
        val buffer = BoundedOutputHead(maxBytes = 3)
        repeat(100) { buffer.feed("xyz".toByteArray(), 3) }
        assertEquals("xyz", buffer.text())
        assertEquals(300L, buffer.total)
    }

    @Test
    fun `tail keeps the most recent complete chunk`() {
        val buffer = BoundedOutputTail(maxBytes = 4)
        buffer.feed("abcd".toByteArray(), 4)
        buffer.feed("efgh".toByteArray(), 4)
        assertEquals("efgh", buffer.text())
        assertEquals(8L, buffer.total)
    }

    @Test
    fun `tail does not alias a reused drain buffer`() {
        val buffer = BoundedOutputTail(maxBytes = 8)
        val reused = ByteArray(4)
        "abcd".toByteArray().copyInto(reused)
        buffer.feed(reused, 4)
        // Callers (RootfsExtractor, ProcessRunner, RootfsFixupService) read
        // the next chunk into the SAME array before feeding it again.
        "efgh".toByteArray().copyInto(reused)
        buffer.feed(reused, 4)
        assertEquals("abcdefgh", buffer.text())
        assertEquals(8L, buffer.total)
    }

    @Test
    fun `tail retains only the newest maxBytes of an oversized feed`() {
        val buffer = BoundedOutputTail(maxBytes = 4)
        buffer.feed("abcdefghij".toByteArray(), 10)
        assertEquals("ghij", buffer.text())
        assertEquals(10L, buffer.total)
    }

    @Test
    fun `tail handles a read larger than the ring wrapping around`() {
        val buffer = BoundedOutputTail(maxBytes = 5)
        buffer.feed("abc".toByteArray(), 3)
        buffer.feed("123456".toByteArray(), 6)
        assertEquals("23456", buffer.text())
        assertEquals(9L, buffer.total)
    }

    @Test
    fun `tail maxChars keeps the suffix and marks the truncation`() {
        val buffer = BoundedOutputTail(maxBytes = 16)
        buffer.feed("abcdefgh".toByteArray(), 8)
        assertEquals("…gh", buffer.text(maxChars = 2))
    }

    @Test
    fun `an empty feed does not move the byte count`() {
        val buffer = BoundedOutputHead(maxBytes = 4)
        buffer.feed(ByteArray(0), 0)
        assertEquals("", buffer.text())
        assertEquals(0L, buffer.total)
    }
}
