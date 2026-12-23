package com.fem.linexa.service.update

import java.io.File
import java.security.MessageDigest

/**
 * SHA-256 helpers shared by the APK downloader and the pre-install validator.
 *
 * The digest is part of the update trust chain: a release asset must carry a
 * well-formed 64-hex SHA-256 digest, the downloaded bytes must hash to it,
 * and the same digest is re-checked every time an APK is restored or handed
 * to the installer. Missing or malformed values fail closed (null), never
 * "skip verification".
 */
internal object ApkDigest {

    private val HEX_64 = Regex("^[0-9a-fA-F]{64}$")

    /** Normalizes a declared digest to lowercase 64-hex, or null if absent/malformed. */
    fun normalizeSha256Hex(raw: String?): String? {
        val value = raw?.trim() ?: return null
        return value.takeIf { HEX_64.matches(it) }?.lowercase()
    }

    /** SHA-256 of [file] as lowercase hex, or null when the file cannot be read. */
    fun sha256Hex(file: File): String? = runCatching {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                if (read > 0) digest.update(buffer, 0, read)
            }
        }
        digest.digest().joinToString(separator = "") { "%02x".format(it.toInt() and 0xff) }
    }.getOrNull()
}
