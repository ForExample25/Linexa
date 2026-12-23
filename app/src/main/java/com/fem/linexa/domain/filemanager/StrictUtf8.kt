package com.fem.linexa.domain.filemanager

import java.nio.charset.CharacterCodingException

/**
 * Decoding for text that will be written back. The default decoder replaces
 * invalid bytes with U+FFFD, which is harmless in a preview and destructive in
 * an editor.
 */
object StrictUtf8 {
    fun decodeOrNull(bytes: ByteArray): String? = try {
        bytes.decodeToString(throwOnInvalidSequence = true)
    } catch (_: CharacterCodingException) {
        null
    }
}
