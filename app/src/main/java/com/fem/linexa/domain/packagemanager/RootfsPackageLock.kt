package com.fem.linexa.domain.packagemanager

import java.io.Closeable
import java.io.File
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.nio.charset.StandardCharsets
import java.nio.file.StandardOpenOption
import kotlin.math.max
import kotlin.math.min

/**
 * a cross-process advisory lock scoped to one canonical rootfs.
 *
 * This is **not** a replacement for the native package-manager locks. It
 * orders Linexa's own package operations across process lifetimes (and any
 * future second process); apt/dpkg still own their database locks.
 *
 * The owner metadata written after acquisition is diagnostics only. A stale
 * file can remain after a crash; correctness always comes from the OS lock,
 * never from the file contents.
 *
 * Pure JDK, no Android imports, so the JVM tests exercise the same code the
 * device runs.
 */
class RootfsPackageLock(
    private val file: File,
    private val nanoTime: () -> Long = { System.nanoTime() }
) : Closeable {

    enum class AcquireResult { ACQUIRED, TIMEOUT, CANCELLED, ERROR }

    private var channel: FileChannel? = null
    private var lock: FileLock? = null

    val isHeld: Boolean get() = lock != null

    /** One non-blocking attempt. Returns false when another holder owns it. */
    fun tryAcquire(): Boolean {
        if (lock != null) return true
        return try {
            file.parentFile?.let { if (!it.exists()) it.mkdirs() }
            val opened = FileChannel.open(
                file.toPath(),
                StandardOpenOption.CREATE,
                StandardOpenOption.READ,
                StandardOpenOption.WRITE
            )
            val acquired = try {
                opened.tryLock()
            } catch (_: OverlappingFileLockException) {
                null
            }
            if (acquired == null) {
                runCatching { opened.close() }
                false
            } else {
                channel = opened
                lock = acquired
                true
            }
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Bounded acquisition. The wait is a real bound, not an infinite queue:
     * a package operation on another process may legitimately run for the
     * operation timeout, so the default is generous. Cancellation is checked
     * between polls and wins over the deadline.
     */
    fun acquireBounded(
        timeoutMs: Long = DEFAULT_WAIT_MS,
        pollMs: Long = DEFAULT_POLL_MS,
        isCancelled: () -> Boolean = { false }
    ): AcquireResult {
        if (lock != null) return AcquireResult.ACQUIRED
        val deadline = nanoTime() + timeoutMs * 1_000_000L
        while (true) {
            if (isCancelled()) return AcquireResult.CANCELLED
            if (tryAcquire()) return AcquireResult.ACQUIRED
            val remainingNanos = deadline - nanoTime()
            if (remainingNanos <= 0) return AcquireResult.TIMEOUT
            val sleepMs = min(pollMs, max(1L, remainingNanos / 1_000_000L))
            try {
                Thread.sleep(sleepMs)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return AcquireResult.CANCELLED
            }
        }
    }

    /**
     * Writes human-readable owner metadata into the already-locked file.
     * Best-effort: a failure never invalidates the lock.
     */
    fun writeOwner(metadata: String) {
        val ch = channel ?: return
        try {
            val bytes = metadata.toByteArray(StandardCharsets.UTF_8)
            ch.position(0)
            ch.truncate(0)
            var buffer = ByteBuffer.wrap(bytes)
            while (buffer.hasRemaining()) ch.write(buffer)
            ch.force(false)
        } catch (_: Exception) {
            // Diagnostics only.
        }
    }

    fun clearOwner() {
        val ch = channel ?: return
        try {
            ch.truncate(0)
            ch.force(false)
        } catch (_: Exception) {
            // Diagnostics only.
        }
    }

    override fun close() {
        runCatching { clearOwner() }
        runCatching { lock?.release() }
        runCatching { channel?.close() }
        lock = null
        channel = null
    }

    companion object {
        /**
         * Generous by design: a legitimate `apt-get upgrade` can hold the
         * rootfs for the 30-minute operation timeout. The bound exists to
         * fail a wedged/dead holder, not to cut a healthy operation short.
         */
        const val DEFAULT_WAIT_MS = 30L * 60L * 1_000L
        const val DEFAULT_POLL_MS = 100L
    }
}
