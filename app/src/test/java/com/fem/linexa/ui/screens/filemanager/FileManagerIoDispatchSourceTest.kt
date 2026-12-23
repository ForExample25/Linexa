package com.fem.linexa.ui.screens.filemanager

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 *  (LNX037-) — structural guards for the file manager's
 * blocking I/O, adapted to the 2026-12 binary-transfer overhaul.
 *
 * `FileManagerViewModel` cannot be constructed in a plain JVM test (Android
 * `Application`, `Uri`, `ContentResolver`), so — like the repo's other
 * source-guard tests — these pin the shape of the code that was wrong. They
 * prove the structure, not the speed; frame impact needs a device.
 *
 *  (the Android listing) is unchanged. originally required the
 * ViewModel's own bounded string reader; the overhaul replaced that path with
 * [com.fem.linexa.service.transfer.FileTransferEngine] and
 * [com.fem.linexa.domain.filemanager.WorkspaceBinaryIo], so the import/export
 * guards now assert the delegation and the streaming engine instead of the
 * removed `readImportText` helper.
 */
class FileManagerIoDispatchSourceTest {

    private lateinit var source: String

    @Before
    fun load() {
        val marker = "src/main/java/com/fem/linexa/ui/screens/filemanager/FileManagerViewModel.kt"
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null && !File(dir, marker).exists()) dir = dir.parentFile
        source = File(requireNotNull(dir) { "module root not found" }, marker).readText()
    }

    /** Text from the first occurrence of [start] up to (excluding) [end]. */
    private fun slice(start: String, end: String): String {
        val from = source.indexOf(start)
        assertTrue("missing: $start", from >= 0)
        val to = source.indexOf(end, from + start.length)
        assertTrue("missing: $end", to > from)
        return source.substring(from, to)
    }

    @Test
    fun `android listing reads each file fact once and does not stat inside the comparator`() {
        val body = slice("private fun navigateAndroid(", "fun refreshAndroidStorage(")

        assertFalse(
            "the comparator must not call File.isDirectory (a syscall per comparison)",
            body.contains("compareByDescending<java.io.File>")
        )
        assertEquals(
            "one SimpleDateFormat per listing, not one per file",
            1, Regex("SimpleDateFormat\\(").findAll(body).count()
        )
        assertEquals("isFile is read once per entry", 1, Regex("\\.isFile\\b").findAll(body).count())
        assertEquals("isDirectory is read once per entry", 1, Regex("\\.isDirectory\\b").findAll(body).let {
            // `dir.isDirectory` guards the directory itself; the per-entry read is the other one.
            it.count() - 1
        })
        assertTrue(body.contains("withContext(Dispatchers.IO)"))
    }

    @Test
    fun `import delegates to the streaming engine and never buffers a whole file`() {
        val body = slice("fun startImport(", "fun startFolderImport(")

        assertTrue("multi-file import must use the engine", body.contains("transfers.importFiles("))
        assertFalse(
            "readBytes() allocates the whole stream before any cap",
            source.contains("readBytes()")
        )
        assertFalse(
            "the provider URI must not be decoded to a String path",
            source.contains("readImportText(")
        )
    }

    @Test
    fun `export delegates to the streaming engine`() {
        val body = slice("fun exportFileTo(", "private fun transferMessage(")

        assertTrue("export must use the engine", body.contains("transfers.exportFile("))
        assertFalse(
            "export must not round-trip bytes through a String",
            body.contains("toByteArray()")
        )
    }
}
