package com.fem.linexa.service.runtime.features

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Shared JVM test doubles for the microphone capture bridge. No Android
 * classes: the supervisor and provisioner stay deterministic under plain JUnit.
 */
internal class RecordingAudioCapture(
    @Volatile var availability: CaptureAvailability = CaptureAvailability.AVAILABLE,
    private val nextStreams: ArrayDeque<AudioCaptureStream?> = ArrayDeque()
) : AudioCapture {

    val openCount = AtomicInteger(0)

    fun enqueue(vararg streams: AudioCaptureStream?) = apply {
        nextStreams.addAll(streams)
    }

    override fun availability(): CaptureAvailability = availability

    override fun open(): AudioCaptureStream? {
        openCount.incrementAndGet()
        return nextStreams.removeFirstOrNull()
    }
}

/** Returns queued streams (null when empty), without blocking. */
internal class RecordingMicSink(
    private val nextStreams: ArrayDeque<OutputStream?> = ArrayDeque()
) : MicSink {

    val openCount = AtomicInteger(0)
    val unblockCount = AtomicInteger(0)

    fun enqueue(vararg streams: OutputStream?) = apply {
        nextStreams.addAll(streams)
    }

    override fun open(): OutputStream? {
        openCount.incrementAndGet()
        return nextStreams.removeFirstOrNull()
    }

    override fun unblock() {
        unblockCount.incrementAndGet()
    }
}

/** FIFO writer whose open() blocks until [unblock] or [releaseOpen] fires. */
internal class BlockingMicSink : MicSink {
    val openEntered = CountDownLatch(1)
    val releaseOpen = CountDownLatch(1)
    val openReturned = CountDownLatch(1)
    val unblocked = CountDownLatch(1)
    val openCount = AtomicInteger(0)

    override fun open(): OutputStream? {
        openCount.incrementAndGet()
        openEntered.countDown()
        releaseOpen.await(5, TimeUnit.SECONDS)
        openReturned.countDown()
        return null
    }

    override fun unblock() {
        unblocked.countDown()
        releaseOpen.countDown()
    }
}

internal class RecordingOutputStream(
    @Volatile var failWrites: Boolean = false
) : OutputStream() {

    private val bytes = ByteArrayOutputStream()
    val closed = AtomicBoolean(false)
    val writeCount = AtomicInteger(0)

    @Synchronized
    override fun write(b: Int) {
        if (failWrites) throw IOException("reader closed")
        bytes.write(b)
        writeCount.incrementAndGet()
    }

    @Synchronized
    override fun write(b: ByteArray, off: Int, len: Int) {
        if (failWrites) throw IOException("reader closed")
        bytes.write(b, off, len)
        writeCount.incrementAndGet()
    }

    @Synchronized
    fun snapshot(): ByteArray = bytes.toByteArray()

    override fun close() {
        closed.set(true)
    }
}

/** Emits the queued chunks in order, then -1 (EOF). */
internal class RecordingCaptureStream(
    private val chunks: List<ByteArray> = emptyList()
) : AudioCaptureStream {

    private var index = 0
    val closed = AtomicBoolean(false)
    val readCount = AtomicInteger(0)

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        readCount.incrementAndGet()
        if (closed.get()) return -1
        if (index >= chunks.size) return -1
        val chunk = chunks[index++]
        val n = minOf(length, chunk.size)
        System.arraycopy(chunk, 0, buffer, offset, n)
        return n
    }

    override fun close() {
        closed.set(true)
    }
}

/**
 * First read returns [first], subsequent reads block until [close] is called
 * (simulating a live microphone until the reader or feature goes away).
 */
internal class LatchedCaptureStream(
    private val first: ByteArray
) : AudioCaptureStream {

    private val firstDelivered = AtomicBoolean(false)
    private val blockLatch = CountDownLatch(1)
    val closed = AtomicBoolean(false)

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (!firstDelivered.compareAndSet(false, true)) {
            blockLatch.await(5, TimeUnit.SECONDS)
            return -1
        }
        val n = minOf(length, first.size)
        System.arraycopy(first, 0, buffer, offset, n)
        return n
    }

    override fun close() {
        closed.set(true)
        blockLatch.countDown()
    }
}
