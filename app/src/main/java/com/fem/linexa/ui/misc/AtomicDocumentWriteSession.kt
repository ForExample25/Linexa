package com.fem.linexa.ui.misc

import android.os.Handler
import android.os.HandlerThread
import android.os.ProxyFileDescriptorCallback
import android.os.storage.StorageManager
import android.system.ErrnoException
import com.fem.linexa.core.filesystem.AtomicTreeWriter
import com.fem.linexa.core.logging.Logger
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile

/**
 * Makes a SAF writable document atomic.
 *
 * ## The problem
 *
 * `openDocument(mode = "wt")` used to return a `ParcelFileDescriptor` opened
 * directly on the destination with `MODE_TRUNCATE`. A DocumentsUI copy that
 * fails halfway (provider error, user cancels the copy, the process is
 * background-killed) therefore left a truncated document under the *final*
 * name — a file that looks imported but is not. The File Manager's own import
 * path never had this problem because it stages + renames; Files-app copies
 * bypassed that guarantee entirely.
 *
 * ## The fix
 *
 * `StorageManager.openProxyFileDescriptor` hands the client a descriptor whose
 * reads/writes are served by this callback. Every byte goes to a staging file
 * beside the destination; `onRelease` (called when the client closes the
 * descriptor) atomically installs it. A client that dies before closing
 * leaves only a `.linexa-import-*.tmp`, reclaimed by the sweep — exactly the
 * same contract as [AtomicTreeWriter.writeStream].
 *
 * `rw`/partial-write modes copy the current content into the staging file
 * first, so a client that seeks and overwrites a byte range still reads back
 * the untouched prefix/suffix. `wa` (append) is deliberately NOT proxied: an
 * append client writes at `size()`, which would be the staging file's size,
 * and the semantics are additive by definition; the provider keeps a direct
 * append descriptor for it.
 */
internal class AtomicDocumentWriteSession(
    private val staging: AtomicTreeWriter.Staging,
    private val onReleased: () -> Unit
) : ProxyFileDescriptorCallback() {

    private val tag = "AtomicDocumentWrite"

    private val file: RandomAccessFile = try {
        RandomAccessFile(staging.file.toFile(), "rw")
    } catch (e: IOException) {
        staging.discard()
        throw e
    }

    @Volatile
    private var released = false

    /**
     * Set when a callback fails. The framework gives `onRelease` no error
     * argument, so this is the only way to distinguish "client finished" from
     * "client hit an I/O error and closed anyway": the staging file is
     * discarded instead of installing a partial document.
     */
    @Volatile
    private var failed = false

    private fun <T> guarded(block: () -> T): T =
        try {
            block()
        } catch (e: Exception) {
            failed = true
            throw e
        }

    override fun onGetSize(): Long = guarded { file.length() }

    override fun onRead(offset: Long, size: Int, data: ByteArray): Int = guarded {
        if (offset >= file.length()) return@guarded 0
        file.seek(offset)
        val read = file.read(data, 0, size)
        if (read < 0) 0 else read
    }

    override fun onWrite(offset: Long, size: Int, data: ByteArray): Int = guarded {
        file.seek(offset)
        file.write(data, 0, size)
        size
    }

    override fun onFsync() {
        guarded { file.fd.sync() }
    }

    override fun onRelease() {
        if (released) return
        released = true
        val closed = try {
            file.close()
            true
        } catch (e: IOException) {
            Logger.w(tag, "closing the staging file failed: ${e.message}")
            false
        }
        if (failed || !closed) {
            staging.discard()
            return
        }
        // Install even when the write was empty: an explicitly created
        // zero-byte document must become a real zero-byte file. `install`
        // fsyncs the staging file before the atomic rename.
        when (val result = staging.install()) {
            is AtomicTreeWriter.Result.Committed -> onReleased()
            is AtomicTreeWriter.Result.Failed ->
                Logger.w(tag, "atomic install failed: ${result.reason}")
            AtomicTreeWriter.Result.Cancelled -> Unit
        }
    }

    /** Abandons the write without touching the destination. */
    fun abort() {
        if (released) return
        released = true
        runCatching { file.close() }
        staging.discard()
    }

    companion object {
        /**
         * A single shared callback thread: `openProxyFileDescriptor` requires
         * a Looper, the provider runs on Binder threads without one, and a
         * per-open thread would leak. Serialising callbacks also matches the
         * single-writer-per-descriptor contract.
         */
        private val handler: Handler by lazy {
            val thread = HandlerThread("linexa-saf-write").apply { start() }
            Handler(thread.looper)
        }

        fun newDescriptor(
            storageManager: StorageManager,
            root: File,
            guestPath: String,
            copyExisting: Boolean,
            onReleased: () -> Unit
        ): android.os.ParcelFileDescriptor {
            val staging = AtomicTreeWriter.createStaging(
                root = root,
                guestPath = guestPath,
                copyExisting = copyExisting
            ) ?: throw IOException("cannot stage a write for '$guestPath'")
            val session = try {
                AtomicDocumentWriteSession(staging, onReleased)
            } catch (e: IOException) {
                throw e
            }
            return try {
                storageManager.openProxyFileDescriptor(
                    android.os.ParcelFileDescriptor.MODE_READ_WRITE,
                    session,
                    handler
                )
            } catch (e: IOException) {
                session.abort()
                throw e
            } catch (e: SecurityException) {
                session.abort()
                throw IOException(e.message, e)
            }
        }
    }
}
