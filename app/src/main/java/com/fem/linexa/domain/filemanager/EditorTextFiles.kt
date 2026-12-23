package com.fem.linexa.domain.filemanager

import java.io.File
import java.io.IOException

/** The text editor's direct I/O for Android-storage files. */
object EditorTextFiles {

    sealed interface Load {
        data class Text(val value: String) : Load
        data object NotUtf8 : Load

        /** Missing, unreadable, or larger than the editor accepts. */
        data object Unavailable : Load
    }

    fun load(file: File, maxBytes: Int): Load = try {
        if (!file.isFile || file.length() > maxBytes) {
            Load.Unavailable
        } else {
            StrictUtf8.decodeOrNull(file.readBytes())?.let { Load.Text(it) } ?: Load.NotUtf8
        }
    } catch (_: IOException) {
        Load.Unavailable
    } catch (_: SecurityException) {
        Load.Unavailable
    }

    /** Stages next to [target] and renames; the staging file never outlives the call. */
    fun save(target: File, text: String): Boolean {
        val parent = target.parentFile ?: return false
        var temp: File? = null
        return try {
            val staged = File.createTempFile(".linexa-edit-", ".tmp", parent).also { temp = it }
            staged.writeText(text)
            if (!staged.renameTo(target)) {
                staged.copyTo(target, overwrite = true)
            }
            true
        } catch (_: IOException) {
            false
        } catch (_: SecurityException) {
            false
        } finally {
            temp?.delete()
        }
    }
}
