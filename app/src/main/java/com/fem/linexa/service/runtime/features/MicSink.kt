package com.fem.linexa.service.runtime.features

import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import com.fem.linexa.core.logging.Logger
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream

/**
 * Host-side write seam for the microphone capture FIFO.
 *
 * The mirror of [AudioSource], but for the opposite direction: opening a FIFO
 * for writing blocks until a guest reader (ALSA `infile` / PulseAudio pipe
 * source) exists. [WorkspaceMicSupervisor] resolves one of these per workspace
 * so the blocking-open behavior is fakeable in JVM tests.
 *
 * - [open] blocks until a guest reader appears and returns null when the FIFO
 *   is absent / not usable.
 * - The returned stream's `write` pushes backpressure to the host capture loop
 *   when the guest stops reading; an `IOException` means the reader closed,
 *   which ends that capture session until the next reader appears.
 */
interface MicSink {

    /** Block until a guest reader opens the FIFO, then return its write stream. */
    fun open(): OutputStream?

    /** Wake an [open] waiting for a reader. Harmless when nothing is waiting. */
    fun unblock() {}
}

/**
 * Real [MicSink] over the workspace rootfs FIFO. Refuses a non-empty regular
 * file, exactly like [FifoAudioSource], because writing into a regular file
 * would quietly grow the workspace storage and replay nothing into the guest.
 */
class FifoMicSink(
    private val fifo: File
) : MicSink {

    override fun open(): OutputStream? {
        if (!fifo.exists()) return null
        return try {
            if (fifo.length() > 0L) {
                Logger.w(TAG, "mic path ${fifo.path} is a regular file, not a FIFO — refusing to write")
                return null
            }
            FileOutputStream(fifo)
        } catch (e: Exception) {
            Logger.d(TAG, "mic FIFO open failed (${fifo.path}): ${e.message}")
            null
        }
    }

    override fun unblock() {
        try {
            // Opening the read end with O_NONBLOCK releases a writer parked in
            // open(2) without blocking ourselves (and returns ENXIO if no writer
            // is waiting).
            Os.close(Os.open(fifo.path, OsConstants.O_RDONLY or OsConstants.O_NONBLOCK, 0))
        } catch (e: ErrnoException) {
            Logger.d(TAG, "mic FIFO unblock skipped (${fifo.path}): ${e.message}")
        }
    }

    private companion object {
        const val TAG = "MicSink"
    }
}
