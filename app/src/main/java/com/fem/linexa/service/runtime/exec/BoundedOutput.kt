package com.fem.linexa.service.runtime.exec

/**
 * Bounded capture of one process stream, shared by every [ProcessRunner]
 * call site (CC-02).
 *
 * A captured stream must never be able to OOM the app process: proot's
 * `-v 2` translation trace alone can reach hundreds of megabytes. [total]
 * still counts every byte the child wrote so diagnostics can say "the child
 * produced N bytes" even though only a bounded window was retained.
 *
 * Implementations are safe to [feed] from a drain thread while another thread
 * asks for [text].
 */
internal interface BoundedOutput {
    /** Every byte drained, including bytes later discarded by the bound. */
    val total: Long

    fun feed(data: ByteArray, length: Int)

    /** The retained window, optionally capped to its last [maxChars] characters. */
    fun text(maxChars: Int = Int.MAX_VALUE): String
}

/**
 * keeps at most [maxBytes] of the **most recent** output plus a running
 * [total] byte count. On failure the tail is exactly what matters — proot's
 * own assert message and the last `translate(...)` line land there.
 *
 * Shared between `RootfsExtractor` (merged proot output) and
 * `RootfsFixupService` (separate stdout/stderr tails). Those callers drain
 * stdout and stderr on two threads into one tail, so [feed] and [text] are
 * synchronized: the interleaving order of the two streams is unspecified but
 * every byte fed is retained and the tail is never torn.
 */
internal class BoundedOutputTail(private val maxBytes: Int = 256 * 1024) : BoundedOutput {
    init {
        require(maxBytes > 0) { "maxBytes must be positive, was $maxBytes" }
    }

    // One fixed ring buffer instead of a deque of copied chunks:
    //  - a reused caller buffer (ProcessRunner/RootfsExtractor drain 8 KiB
    //    chunks into one ByteArray) can never alias retained history;
    //  - a single huge feed still retains only its last maxBytes bytes;
    //  - steady-state feeding allocates nothing.
    private val ring = ByteArray(maxBytes)
    private var start = 0
    private var size = 0
    override var total: Long = 0
        private set

    override fun feed(data: ByteArray, length: Int) {
        synchronized(this) {
            total += length
            if (length <= 0) return
            var srcOffset = 0
            var remaining = length
            if (remaining > ring.size) {
                // Only the suffix that fits in the ring can ever be observed.
                srcOffset = remaining - ring.size
                remaining = ring.size
            }
            while (remaining > 0) {
                val writePos = (start + size) % ring.size
                val contiguous = minOf(remaining, ring.size - writePos)
                System.arraycopy(data, srcOffset, ring, writePos, contiguous)
                size += contiguous
                if (size > ring.size) {
                    val overflow = size - ring.size
                    start = (start + overflow) % ring.size
                    size = ring.size
                }
                srcOffset += contiguous
                remaining -= contiguous
            }
        }
    }

    override fun text(maxChars: Int): String = synchronized(this) {
        if (size == 0) return ""
        val bytes = ByteArray(size)
        val first = minOf(size, ring.size - start)
        System.arraycopy(ring, start, bytes, 0, first)
        if (first < size) {
            System.arraycopy(ring, 0, bytes, first, size - first)
        }
        val text = bytes.decodeToString()
        if (text.length > maxChars) "…${text.takeLast(maxChars)}" else text
    }
}

/**
 * Keeps the **first** [maxBytes] written and discards the rest.
 *
 * This is the shape the pre-activation rootfs smoke test has always had:
 * `readText().take(64K)`. It needs the **head** because the `linexa-smoke-ok`
 * marker is printed first, and a tail-only capture would drop it as soon as a
 * verbose shell/packet-manager probe filled the window. [total] still counts
 * the discarded bytes so a truncated capture is visible in diagnostics.
 */
internal class BoundedOutputHead(private val maxBytes: Int = 64 * 1024) : BoundedOutput {
    private var head = ByteArray(minOf(maxBytes, 8 * 1024))
    private var buffered = 0
    override var total: Long = 0
        private set

    override fun feed(data: ByteArray, length: Int) {
        synchronized(this) {
            total += length
            if (length <= 0) return
            val take = minOf(length, maxBytes - buffered)
            if (take <= 0) return
            if (buffered + take > head.size) {
                head = head.copyOf(minOf(maxBytes, maxOf(head.size * 2, buffered + take)))
            }
            System.arraycopy(data, 0, head, buffered, take)
            buffered += take
        }
    }

    override fun text(maxChars: Int): String = synchronized(this) {
        val text = head.decodeToString(0, buffered)
        if (text.length > maxChars) text.take(maxChars) else text
    }
}
