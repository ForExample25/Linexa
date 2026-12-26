package com.fem.linexa.ui.screens.desktop

import com.fem.linexa.core.logging.DebugCapture
import java.io.File
import java.util.Locale
import java.util.zip.Deflater
import java.util.zip.Inflater
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Measured, reproducible JVM evidence for the VNC render path (2026-12-26).
 *
 * The desktop mission asks for *measured* performance claims rather than
 * source-code assertions. This harness drives the production pure-JVM
 * components ([VncPixels], [VncZrle] and its zlib envelope, [VncDirtyRegion],
 * [VncRenderStats]) through fixed workloads and writes the observed numbers to
 * `build/reports/vnc-performance-harness.txt`.
 *
 * ## What this measures and what it does not
 *
 * - It measures **host-JVM decode and bookkeeping CPU** on the machine that runs
 *   the test (aarch64 Termux OpenJDK 17 for the recorded run). It does not
 *   measure an Android `Bitmap` upload, `Canvas` draw, ART JIT warmup, or
 *   end-to-end device FPS. Those remain `NOT TESTED` in
 *   `docs/engineering/PERFORMANCE.md` because no ADB device was attached.
 * - Correctness assertions are exact (decoded pixel counts/colours, dirty
 *   rectangles, snapshot arithmetic). Timing is reported, never asserted with a
 *   hardware-dependent threshold, so the test is not flaky on slow machines.
 */
class VncPerformanceHarnessTest {

    private companion object {
        const val FRAME_W = 1280
        const val FRAME_H = 720
        const val FRAME_PIXELS = FRAME_W * FRAME_H
        const val DIRTY_W = 1920
        const val DIRTY_H = 1080
        const val DIRTY_FRAMES = 60
    }

    private val log = StringBuilder()
    private val environment = "java=${System.getProperty("java.version")} " +
        "vm=${System.getProperty("java.vm.name")} " +
        "arch=${System.getProperty("os.arch")} " +
        "cpus=${Runtime.getRuntime().availableProcessors()}"

    @Before
    fun enableDebugCapture() {
        DebugCapture.setEnabled(true)
    }

    @After
    fun disableDebugCapture() {
        DebugCapture.setEnabled(false)
    }

    @Test
    fun measuredVncRenderPathEvidence() {
        log.appendLine("Linexa VNC JVM performance harness (2026-12-26)")
        log.appendLine("environment: $environment")
        log.appendLine("scope: host-JVM decode + dirty-region + stats bookkeeping; NOT device FPS/Bitmap upload")
        log.appendLine()

        warmUp()
        measureRawDecode()
        measureZrleDecode()
        measureZrleInflateAndDecode()
        measureDirtyRegions()
        measureRenderStats()

        val text = log.toString()
        println(text)
        val report = reportFile()
        report.parentFile?.mkdirs()
        report.writeText(text)
        assertTrue(report.isFile && report.length() > 0L)
    }

    /**
     * Resolves the repository root from the test working directory (Gradle's
     * unit-test worker runs in the module directory, so `user.dir` alone would
     * write under `app/build/reports`). The walk stops at `settings.gradle.kts`
     * and falls back to the working directory for an unusual layout.
     */
    private fun reportFile(): File {
        val start = File(System.getProperty("user.dir") ?: ".").absoluteFile
        var dir: File? = start
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").isFile) {
                return File(dir, "build/reports/vnc-performance-harness.txt")
            }
            dir = dir.parentFile
        }
        return File(start, "build/reports/vnc-performance-harness.txt")
    }

    // ── Raw encoding ────────────────────────────────────────────────────────

    /**
     * Drives every code path measured below before the timers start.
     *
     * Without one shared warm-up the first scenario paid the interpreter/C1
     * cost for all later ones: the initial run measured Raw decode at 52 ms
     * and the same decode (after inflate, later in the test) at 6 ms. Ten
     * rounds let the JIT settle so the per-scenario numbers describe the same
     * steady state. The dirty-region and render-stats paths are warmed the
     * same way; their measured loops are far shorter than 10 iterations.
     */
    private fun warmUp() {
        val wire = ByteArray(FRAME_PIXELS * 4) { i -> ((i * 17) and 0xFF).toByte() }
        val dest = IntArray(FRAME_PIXELS)
        val payloads = listOf(TileKind.SOLID, TileKind.RLE, TileKind.RAW).map { buildZrlePayload(it) }
        val compressed = payloads.map { deflate(it) }
        val region = VncDirtyRegion().apply { resize(640, 480) }
        val stats = VncRenderStats { System.nanoTime() }
        var generation = 0L
        repeat(10) { round ->
            VncPixels.decodeArgbInto(
                dest, FRAME_W, FRAME_H,
                x = 0, y = 0, srcWidth = FRAME_W, srcHeight = FRAME_H,
                bytes = wire
            )
            for (i in payloads.indices) {
                val payload = payloads[i]
                VncZrle.decode(
                    data = payload,
                    dataLength = payload.size,
                    dest = dest,
                    destWidth = FRAME_W,
                    destHeight = FRAME_H,
                    x = 0, y = 0,
                    width = FRAME_W, height = FRAME_H
                )
                val inflated = inflate(compressed[i], payload.size)
                VncZrle.decode(
                    data = inflated,
                    dataLength = payload.size,
                    dest = dest,
                    destWidth = FRAME_W,
                    destHeight = FRAME_H,
                    x = 0, y = 0,
                    width = FRAME_W, height = FRAME_H
                )
            }
            region.union(round * 4, round * 4, 32, 32)
            region.publish(++generation)
            region.acknowledge(generation)
            stats.recordServerUpdate(2)
            stats.recordAcknowledge(true)
            stats.recordUpload(512L, 640L * 480L)
        }
        stats.reset()
    }

    private fun measureRawDecode() {
        // 32bpp BGRX in, ARGB_8888 out — the exact [VncPixels.decodeArgbInto]
        // input shape. The pattern varies per pixel so the loop cannot be
        // optimised into a memset.
        val wire = ByteArray(FRAME_PIXELS * 4) { i ->
            ((i * 31 + (i ushr 8) * 17) and 0xFF).toByte()
        }
        val dest = IntArray(FRAME_PIXELS)
        var written = 0
        val ms = timeMs(warmup = 2, iterations = 5) {
            written += VncPixels.decodeArgbInto(
                dest, FRAME_W, FRAME_H,
                x = 0, y = 0, srcWidth = FRAME_W, srcHeight = FRAME_H,
                bytes = wire
            )
        }
        // One verification pass outside the timed loop (not accumulated).
        written = VncPixels.decodeArgbInto(
            dest, FRAME_W, FRAME_H,
            x = 0, y = 0, srcWidth = FRAME_W, srcHeight = FRAME_H,
            bytes = wire
        )
        assertEquals(FRAME_PIXELS, written)
        val expectedFirst = 0xFF000000.toInt() or
            ((wire[2].toInt() and 0xFF) shl 16) or
            ((wire[1].toInt() and 0xFF) shl 8) or
            (wire[0].toInt() and 0xFF)
        assertEquals(expectedFirst, dest[0])
        val lastByte = (FRAME_PIXELS - 1) * 4
        val expectedLast = 0xFF000000.toInt() or
            ((wire[lastByte + 2].toInt() and 0xFF) shl 16) or
            ((wire[lastByte + 1].toInt() and 0xFF) shl 8) or
            (wire[lastByte].toInt() and 0xFF)
        assertEquals(expectedLast, dest[FRAME_PIXELS - 1])

        log.appendLine(
            String.format(
                Locale.ROOT,
                "raw_decode: %.3f ms/frame, %.2f Mpix/s, %.2f MB wire/frame, %d px",
                ms, FRAME_PIXELS / (ms * 1000.0), wire.size / 1_000_000.0, FRAME_PIXELS
            )
        )
    }

    // ── ZRLE ────────────────────────────────────────────────────────────────

    /** Tiles for [FRAME_W]×[FRAME_H] with each tile filled by the chosen subencoding. */
    private enum class TileKind { SOLID, RLE, RAW }

    private fun buildZrlePayload(kind: TileKind): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        var r = 0x10
        var g = 0x20
        var b = 0x30
        var row = 0
        while (row < FRAME_H) {
            val h = minOf(VncZrle.TILE_SIZE, FRAME_H - row)
            var col = 0
            while (col < FRAME_W) {
                val w = minOf(VncZrle.TILE_SIZE, FRAME_W - col)
                when (kind) {
                    TileKind.SOLID -> {
                        out.write(1) // solid
                        out.write(b); out.write(g); out.write(r)
                    }
                    TileKind.RLE -> {
                        out.write(128) // plain RLE
                        out.write(b); out.write(g); out.write(r)
                        var remaining = w * h - 1
                        while (remaining >= 255) {
                            out.write(255)
                            remaining -= 255
                        }
                        out.write(remaining)
                    }
                    TileKind.RAW -> {
                        out.write(0) // raw tile
                        val total = w * h
                        for (i in 0 until total) {
                            out.write((b + i) and 0xFF)
                            out.write((g + i * 3) and 0xFF)
                            out.write((r + i * 7) and 0xFF)
                        }
                    }
                }
                r = (r + 1) and 0xFF
                g = (g + 2) and 0xFF
                b = (b + 3) and 0xFF
                col += VncZrle.TILE_SIZE
            }
            row += VncZrle.TILE_SIZE
        }
        return out.toByteArray()
    }

    private fun measureZrleDecode() {
        for (kind in listOf(TileKind.SOLID, TileKind.RLE, TileKind.RAW)) {
            val payload = buildZrlePayload(kind)
            val dest = IntArray(FRAME_PIXELS)
            var written = 0
            val warmup = if (kind == TileKind.RAW) 1 else 2
            val iterations = if (kind == TileKind.RAW) 3 else 6
            val ms = timeMs(warmup = warmup, iterations = iterations) {
                written = VncZrle.decode(
                    data = payload,
                    dataLength = payload.size,
                    dest = dest,
                    destWidth = FRAME_W,
                    destHeight = FRAME_H,
                    x = 0, y = 0,
                    width = FRAME_W, height = FRAME_H
                )
            }
            written = VncZrle.decode(
                data = payload,
                dataLength = payload.size,
                dest = dest,
                destWidth = FRAME_W,
                destHeight = FRAME_H,
                x = 0, y = 0,
                width = FRAME_W, height = FRAME_H
            )
            assertEquals("$kind must write every frame pixel", FRAME_PIXELS, written)
            // Solid/RLE fill the first tile with its first colour; RAW starts
            // with the first gradient byte triple.
            if (kind == TileKind.SOLID || kind == TileKind.RLE) {
                assertEquals(
                    (0xFF shl 24) or (0x10 shl 16) or (0x20 shl 8) or 0x30,
                    dest[0]
                )
            } else {
                assertEquals(
                    (0xFF shl 24) or (0x10 shl 16) or (0x20 shl 8) or 0x30,
                    dest[0]
                )
            }
            log.appendLine(
                String.format(
                    Locale.ROOT,
                    "zrle_%s: %.3f ms/frame, %.2f Mpix/s, %.1f KB inflated payload",
                    kind.name.lowercase(Locale.ROOT),
                    ms,
                    FRAME_PIXELS / (ms * 1000.0),
                    payload.size / 1000.0
                )
            )
        }
    }

    private fun measureZrleInflateAndDecode() {
        // The raw-tile stream is barely compressible, so this is the worst
        // case for the client's zlib envelope; the solid stream is the normal
        // case. Both are measured end-to-end (inflate + decode).
        for (kind in listOf(TileKind.SOLID, TileKind.RAW)) {
            val payload = buildZrlePayload(kind)
            val compressed = deflate(payload)
            val dest = IntArray(FRAME_PIXELS)
            var written = 0
            val iterations = if (kind == TileKind.RAW) 2 else 6
            val ms = timeMs(warmup = 1, iterations = iterations) {
                val inflated = inflate(compressed, payload.size)
                written = VncZrle.decode(
                    data = inflated,
                    dataLength = payload.size,
                    dest = dest,
                    destWidth = FRAME_W,
                    destHeight = FRAME_H,
                    x = 0, y = 0,
                    width = FRAME_W, height = FRAME_H
                )
            }
            assertEquals(FRAME_PIXELS, written)
            log.appendLine(
                String.format(
                    Locale.ROOT,
                    "zrle_%s_inflate+decode: %.3f ms/frame, %.2f Mpix/s, wire compressed %.1f KB",
                    kind.name.lowercase(Locale.ROOT),
                    ms,
                    FRAME_PIXELS / (ms * 1000.0),
                    compressed.size / 1000.0
                )
            )
        }
    }

    private fun deflate(input: ByteArray): ByteArray {
        val deflater = Deflater(Deflater.DEFAULT_COMPRESSION)
        deflater.setInput(input)
        deflater.finish()
        val out = java.io.ByteArrayOutputStream(input.size / 2 + 64)
        val buffer = ByteArray(64 * 1024)
        while (!deflater.finished()) {
            val n = deflater.deflate(buffer)
            if (n <= 0) break
            out.write(buffer, 0, n)
        }
        deflater.end()
        return out.toByteArray()
    }

    private fun inflate(compressed: ByteArray, expected: Int): ByteArray {
        val inflater = Inflater()
        inflater.setInput(compressed)
        val out = ByteArray(expected + 64)
        var total = 0
        while (!inflater.finished() && total < out.size) {
            val n = inflater.inflate(out, total, out.size - total)
            if (n == 0 && (inflater.needsInput() || inflater.needsDictionary())) break
            total += n
        }
        inflater.end()
        check(total >= expected) { "inflate produced $total bytes, expected at least $expected" }
        return out
    }

    // ── Dirty-region generations ────────────────────────────────────────────

    private fun measureDirtyRegions() {
        val framePixels = DIRTY_W.toLong() * DIRTY_H.toLong()

        // Scenario A: every published generation is acknowledged immediately —
        // the consumer keeps up, so each upload is exactly one 64×64 window.
        val immediate = VncDirtyRegion().apply { resize(DIRTY_W, DIRTY_H) }
        immediate.publish(1L)
        immediate.acknowledge(1L)
        var generation = 1L
        var immediatePixels = 0L
        val immediateNs = System.nanoTime()
        repeat(DIRTY_FRAMES) { i ->
            val x = (i * 8) % (DIRTY_W - 64)
            val y = (i * 4) % (DIRTY_H - 64)
            immediate.union(x, y, 64, 64)
            val rect = immediate.publish(++generation)
            assertEquals(VncRect(x, y, 64, 64), rect)
            assertTrue(immediate.acknowledge(generation))
            immediatePixels += rect.width.toLong() * rect.height
        }
        val immediateUs = (System.nanoTime() - immediateNs) / 1000.0 / DIRTY_FRAMES
        assertEquals(DIRTY_FRAMES * 64L * 64L, immediatePixels)
        assertEquals(0, immediate.pendingGenerations())
        log.appendLine(
            String.format(
                Locale.ROOT,
                "dirty_ack_every_frame: %.2f µs/update, mean uploaded fraction %.5f (64x64 of 1920x1080)",
                immediateUs,
                immediatePixels.toDouble() / DIRTY_FRAMES / framePixels
            )
        )

        // Scenario B: acknowledgement lags one generation (the common race the
        // per-generation release fixes). The union covers two windows,
        // never the whole framebuffer, and pending stays bounded at one entry
        // after each late acknowledgement.
        val lagging = VncDirtyRegion().apply { resize(DIRTY_W, DIRTY_H) }
        lagging.publish(1L)
        lagging.acknowledge(1L)
        generation = 1L
        var lagPixels = 0L
        var maxPending = 0
        var maxArea = 0L
        repeat(DIRTY_FRAMES) { i ->
            val x = (i * 8) % (DIRTY_W - 64)
            val y = (i * 4) % (DIRTY_H - 64)
            lagging.union(x, y, 64, 64)
            val rect = lagging.publish(++generation)
            maxPending = maxOf(maxPending, lagging.pendingGenerations())
            // Late acknowledgement: retire only the previous generation.
            lagging.acknowledge(generation - 1L)
            assertEquals("late ack must leave exactly the current generation", 1, lagging.pendingGenerations())
            lagPixels += rect.width.toLong() * rect.height
            maxArea = maxOf(maxArea, rect.width.toLong() * rect.height)
        }
        assertTrue("two-window union must not approach full frame: $maxArea", maxArea < framePixels / 2)
        assertEquals(2, maxPending)
        log.appendLine(
            String.format(
                Locale.ROOT,
                "dirty_ack_lags_one: mean uploaded fraction %.5f, max union %.4f of framebuffer, max pending %d",
                lagPixels.toDouble() / DIRTY_FRAMES / framePixels,
                maxArea.toDouble() / framePixels,
                maxPending
            )
        )

        // Scenario C: a 10-frame burst acknowledged only at the end (the
        // original ratchet path). Per-generation release means the very
        // next publish after the late acknowledgement is a single 64×64 window
        // again — the accumulated box cannot survive.
        val burst = VncDirtyRegion().apply { resize(DIRTY_W, DIRTY_H) }
        burst.publish(1L)
        burst.acknowledge(1L)
        generation = 1L
        repeat(3) { burstIndex ->
            repeat(10) { step ->
                burst.union(200 + step * 8, 300 + burstIndex * 40, 64, 64)
                burst.publish(++generation)
            }
            assertEquals(10, burst.pendingGenerations())
            assertTrue(burst.acknowledge(generation))
            assertEquals(0, burst.pendingGenerations())
            // After the late ack, a freshly dirtied window is reported alone.
            burst.union(500, 500, 64, 64)
            val fresh = burst.publish(++generation)
            assertEquals(VncRect(500, 500, 64, 64), fresh)
            burst.acknowledge(generation)
        }
        log.appendLine(
            "dirty_burst_release: 3 bursts x 10 generations, pending=10 during burst, 0 after late ack, next publish single 64x64 window"
        )
    }

    // ── Render stats (deterministic clock) ──────────────────────────────────

    private fun measureRenderStats() {
        var clock = 0L
        val stats = VncRenderStats { clock }
        stats.reset()
        val intervalNs = 16_666_667L // ~60 Hz
        var staleExpected = 0L
        repeat(120) { i ->
            clock += intervalNs
            stats.recordServerUpdate(3)
            val applied = i % 24 != 0
            if (!applied) staleExpected++
            stats.recordAcknowledge(applied)
            stats.recordUpload(64L * 64L, DIRTY_W.toLong() * DIRTY_H.toLong())
        }
        val snap = stats.snapshot()
        assertEquals(120L, snap.updates)
        assertEquals(360L, snap.rectangles)
        assertEquals(119L, snap.intervals)
        assertEquals(staleExpected, snap.staleAcknowledgements)
        assertEquals(120L - staleExpected, snap.releasedAcknowledgements)
        assertEquals(120L, snap.uploads)
        assertEquals(0L, snap.fullFrameUploads)
        assertEquals(3.0, snap.meanRectanglesPerUpdate, 1e-9)
        assertEquals(16.666667, snap.meanIntervalMillis, 1e-3)
        assertEquals(16.666667, snap.maxIntervalMillis, 1e-3)
        assertEquals(59.9999988, snap.updatesPerSecond, 1e-3)
        assertEquals(4096.0 / (DIRTY_W * DIRTY_H.toDouble()), snap.meanUploadedFraction, 1e-9)
        assertEquals(0.0, snap.fullFrameRate, 0.0)
        assertFalse(snap.elapsedMillis <= 0.0)

        val reading = VncRenderStatsRegistry.Reading(snapshot = snap, live = false)
        val rows = VncRenderStatsReport.rows(reading)
        assertTrue(rows.any { it.label == "Uploaded fraction" })
        assertTrue(rows.any { it.label == "Server updates" })
        log.appendLine(
            String.format(
                Locale.ROOT,
                "render_stats_60hz_fake_clock: updates=%d meanInterval=%.3fms updates/s=%.3f uploadedFraction=%.5f fullFrameRate=%.2f stale=%d released=%d window=%.1fms",
                snap.updates,
                snap.meanIntervalMillis,
                snap.updatesPerSecond,
                snap.meanUploadedFraction,
                snap.fullFrameRate,
                snap.staleAcknowledgements,
                snap.releasedAcknowledgements,
                snap.elapsedMillis
            )
        )
    }

    // ── Timing helper ──────────────────────────────────────────────────────

    private inline fun timeMs(warmup: Int, iterations: Int, crossinline block: () -> Unit): Double {
        repeat(warmup) { block() }
        val start = System.nanoTime()
        repeat(iterations) { block() }
        return (System.nanoTime() - start) / 1_000_000.0 / iterations
    }
}
