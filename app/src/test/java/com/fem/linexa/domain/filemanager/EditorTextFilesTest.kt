package com.fem.linexa.domain.filemanager

import java.io.File
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class EditorTextFilesTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `utf8 with a BOM round trips byte for byte`() {
        val bytes = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + "héllo\r\n".toByteArray()
        val file = tmp.newFile("a.txt").apply { writeBytes(bytes) }
        val text = (EditorTextFiles.load(file, 1024) as EditorTextFiles.Load.Text).value
        assertTrue(EditorTextFiles.save(file, text))
        assertArrayEquals(bytes, file.readBytes())
        assertEquals(listOf("a.txt"), tmp.root.list()!!.toList())
    }

    @Test
    fun `invalid utf8 and oversized files are not offered for editing`() {
        val latin1 = tmp.newFile("l.txt").apply { writeBytes(byteArrayOf(0xE9.toByte())) }
        val big = tmp.newFile("b.txt").apply { writeText("12345") }
        assertEquals(EditorTextFiles.Load.NotUtf8, EditorTextFiles.load(latin1, 1024))
        assertEquals(EditorTextFiles.Load.Unavailable, EditorTextFiles.load(big, 4))
    }

    @Test
    fun `a failed save leaves no staging file behind`() {
        // A non-empty directory cannot be renamed or copied over.
        val target = File(tmp.root, "dir").apply { mkdirs() }
        File(target, "child").writeText("x")
        assertFalse(EditorTextFiles.save(target, "text"))
        assertEquals(listOf("dir"), tmp.root.list()!!.toList())
    }
}
