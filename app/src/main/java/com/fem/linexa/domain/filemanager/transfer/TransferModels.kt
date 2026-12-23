package com.fem.linexa.domain.filemanager.transfer

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.Locale

/**
 * Binary-safe file-transfer primitives shared by every Linexa transfer path
 * (File Manager import/export, SAF document writes, folder imports).
 *
 * Everything in this file is pure JVM code: no Android framework types, no
 * filesystem access of its own. That is deliberate — the 512 KiB text-only
 * importer this replaces was impossible to test end-to-end because the
 * "transfer" was a heredoc string spliced into a shell command. Here the byte
 * pipeline is an ordinary `InputStream → OutputStream` copy that unit tests
 * can drive with a generated stream and verify against a SHA-256 digest.
 *
 * ## Design rules
 *
 *  - Never `readBytes()` a user file: the copy is a fixed-size buffered loop,
 *    so a 40 GB file costs the same 64 KiB of RAM as a 4 KiB file.
 *  - Never decode bytes as text: the payload is opaque, byte-exact data.
 *  - A destination name is validated as a single path segment and never
 *    comes from an unchecked provider string.
 *  - A collision is never resolved by silently overwriting user data; the
 *    caller states a [CollisionPolicy] and the default is [CollisionPolicy.KEEP_BOTH].
 */
enum class CollisionPolicy {
    /** Replace the existing destination file (explicit user choice only). */
    REPLACE,

    /**
     * Keep both: the incoming file is stored under the next free
     * "name (1).ext" variant. The default, because it can never destroy data.
     */
    KEEP_BOTH,

    /** Leave the existing file untouched and report the incoming one skipped. */
    SKIP
}

/** Thrown when the user cancels a transfer mid-stream. */
class TransferCancelledException : IOException("transfer cancelled")

/**
 * What one import source advertises. [sizeBytes] is null when the content
 * provider does not report a size — which is normal for cloud-backed
 * providers — and progress then falls back to a transferred-bytes counter.
 */
data class TransferFile(
    val displayName: String,
    val sizeBytes: Long? = null,
    val mimeType: String? = null,
    val isDirectory: Boolean = false
)

/**
 * A live snapshot of a transfer. Immutable so the Compose layer can skip
 * unchanged frames; [FileTransferEngine] (service layer) owns the mutable
 * state and publishes a new value at most every `PROGRESS_THROTTLE_MS`.
 */
data class TransferProgress(
    val currentName: String = "",
    val filesCompleted: Int = 0,
    val totalFiles: Int? = null,
    val bytesTransferred: Long = 0,
    val totalBytes: Long? = null,
    /** Bytes written for the file currently in flight (0 between files). */
    val currentFileBytes: Long = 0,
    /** Advertised size of the file in flight, null when unknown. */
    val currentFileSize: Long? = null,
    val startedAtMillis: Long = 0,
    val updatedAtMillis: Long = 0
) {
    /**
     * Byte-based completion percentage when both sides are known. Null means
     * "determinate progress is impossible" — the UI must show a spinner and
     * the byte counter instead of fabricating a bar.
     */
    val percent: Int?
        get() {
            val total = totalBytes ?: return null
            if (total <= 0L) return if (bytesTransferred >= 0L) 100 else null
            if (total < 0L) return null
            return ((bytesTransferred.toDouble() / total.toDouble()) * 100.0)
                .toInt()
                .coerceIn(0, 100)
        }

    /** Bytes per second since the transfer started; null until measurable. */
    val bytesPerSecond: Long?
        get() {
            val elapsed = updatedAtMillis - startedAtMillis
            if (elapsed < 250L) return null
            return (bytesTransferred * 1000L) / elapsed
        }

    /** Files-remaining label, or null when the total is unknown. */
    val filesLabel: Pair<Int, Int>?
        get() = totalFiles?.let { filesCompleted to it }
}

/** One item that could not be transferred, with a short user-facing reason. */
data class TransferFailure(val name: String, val reason: String)

/**
 * The final verdict of a transfer run.
 *
 * [failures] is a list rather than a single flag because a multi-file import
 * is genuinely partial: reporting "import failed" after eight of ten files
 * landed would be as wrong as reporting success.
 */
data class TransferSummary(
    val completedFiles: Int = 0,
    val skippedFiles: Int = 0,
    val bytesTransferred: Long = 0,
    val failures: List<TransferFailure> = emptyList(),
    val cancelled: Boolean = false
) {
    val isComplete: Boolean get() = !cancelled && failures.isEmpty()

    val isPartial: Boolean get() = !cancelled && failures.isNotEmpty() && completedFiles > 0

    val isFailure: Boolean get() = !cancelled && completedFiles == 0 && failures.isNotEmpty()

    /**
     * True when at least one item was deliberately left alone by
     * [CollisionPolicy.SKIP]. A skip is not a failure, but reporting the batch
     * as if every file was imported is wrong — the UI names the count.
     */
    val hasSkips: Boolean get() = skippedFiles > 0

    val firstFailure: TransferFailure? get() = failures.firstOrNull()
}

/**
 * Filename rules for imported documents.
 *
 * The source name comes from a third-party content provider, so it is
 * untrusted input. A name is only ever used as the final path segment:
 * separators and NUL/control characters are stripped or replaced, dot
 * segments are refused, and the length is capped (EXT4/NTFS/APFS all accept
 * 255 UTF-8 *bytes*; 180 characters is safely below that even in a 3-byte
 * script).
 */
object TransferNaming {

    const val MAX_NAME_CHARS = 180

    /** Replacement used when a source name cannot be represented at all. */
    const val FALLBACK_NAME = "imported-file"

    private const val MAX_VARIANT = 10_000

    /**
     * Returns a safe single path segment for [raw], or null when the provider
     * supplied nothing usable (the caller then uses [FALLBACK_NAME] plus the
     * MIME-derived extension, if any).
     */
    fun sanitize(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val cleaned = buildString(raw.length) {
            raw.forEach { c ->
                when {
                    c == '\u0000' || c.isISOControl() -> Unit
                    c == '/' || c == '\\' -> append('_')
                    else -> append(c)
                }
            }
        }.trim()
            .trimEnd('.') // Windows/SAF clients choke on trailing dots
        if (cleaned.isEmpty() || cleaned == "." || cleaned == "..") return null
        return capPreservingExtension(cleaned)
    }

    /**
     * Caps a name to [MAX_NAME_CHARS] without destroying its extension — an
     * imported `photo.jpeg` must stay a `.jpeg` file, not `photo.jp`.
     */
    fun capPreservingExtension(name: String): String {
        if (name.length <= MAX_NAME_CHARS) return name
        val dot = name.lastIndexOf('.')
        if (dot <= 0 || dot < name.length - 16) {
            return name.take(MAX_NAME_CHARS)
        }
        val extension = name.substring(dot)
        val stem = name.substring(0, dot)
        val room = (MAX_NAME_CHARS - extension.length).coerceAtLeast(1)
        return stem.take(room) + extension
    }

    /**
     * The next free name according to [exists]:
     * `photo.jpg`, `photo (1).jpg`, `photo (2).jpg`, …
     *
     * Dotfiles keep their leading dot (`".bashrc"` → `".bashrc (1)"`), and a
     * name with no extension gets the variant suffix at the end.
     */
    fun uniqueName(name: String, exists: (String) -> Boolean): String {
        if (!exists(name)) return name
        val dot = name.lastIndexOf('.')
        val hasExtension = dot > 0 && dot < name.length - 1
        val stem = if (hasExtension) name.substring(0, dot) else name
        val extension = if (hasExtension) name.substring(dot) else ""
        for (variant in 1..MAX_VARIANT) {
            val candidate = "$stem ($variant)$extension"
            if (!exists(candidate)) return candidate
        }
        // Astronomically unlikely; still unique and still a valid segment.
        return "$stem-${System.currentTimeMillis()}$extension"
    }

    /** `"archive.tar.gz"` → `".gz"`; a dotfile has no extension. */
    fun extensionOf(name: String): String {
        val dot = name.lastIndexOf('.')
        if (dot <= 0 || dot == name.lastIndex) return ""
        return name.substring(dot).lowercase(Locale.ROOT)
    }
}

/**
 * The byte-exact streaming copy every transfer shares.
 *
 * The buffer size is deliberately fixed: 64 KiB matches the kernel pipe
 * capacity and the SAF storage proxy's chunking, so a cloud provider read and
 * a local read both settle into one syscall per chunk without ballooning
 * allocation. [onBytes] is called with the *chunk* length (never accumulated
 * size) so the caller owns the counters and can throttle publications.
 */
object StreamCopy {

    const val BUFFER_BYTES = 64 * 1024

    /**
     * Copies [input] to [output] until EOF and returns the number of bytes
     * written.
     *
     * [isCancelled] is polled once per chunk. Cancellation *throws*
     * [TransferCancelledException] rather than returning early, so no caller
     * can accidentally commit a truncated file: the commit only happens on a
     * normal return.
     */
    fun copy(
        input: InputStream,
        output: OutputStream,
        bufferBytes: Int = BUFFER_BYTES,
        isCancelled: () -> Boolean = { false },
        onBytes: (Long) -> Unit = {}
    ): Long {
        require(bufferBytes > 0) { "bufferBytes must be positive" }
        val buffer = ByteArray(bufferBytes)
        var total = 0L
        while (true) {
            if (isCancelled()) throw TransferCancelledException()
            val read = input.read(buffer)
            if (read < 0) break
            if (read == 0) continue
            output.write(buffer, 0, read)
            total += read
            onBytes(read.toLong())
        }
        output.flush()
        return total
    }
}

/**
 * Free-space arithmetic, kept separate so the "insufficient storage" decision
 * is testable without a device.
 *
 * A size is only compared when it is known: a cloud provider that reports no
 * size must still be allowed to start, and a destination that reports no
 * available space (a filesystem quirk, not a full disk) must not be treated
 * as zero.
 */
object StorageBudget {

    /** How much room a transfer needs, when every item's size is known. */
    fun requiredBytes(sizes: List<Long?>): Long? {
        if (sizes.isEmpty() || sizes.any { it == null }) return null
        return sizes.sumOf { it ?: 0L }
    }

    /** True only when both numbers are known and the destination is too small. */
    fun isInsufficient(required: Long?, available: Long?): Boolean {
        if (required == null || available == null) return false
        return required > available
    }
}
