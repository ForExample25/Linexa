package com.fem.linexa.service.runtime.exec

import java.io.File
import java.io.InputStream
import java.time.Duration
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext

/**
 *  / CC-02: the one shared "start a process, drain output, enforce a
 * timeout, terminate" implementation.
 *
 * Before this, at least eight call sites hand-rolled the pattern with
 * different timeouts, kill rules and (often unnamed) drain executors. Every
 * new call site should use this interface rather than `ProcessBuilder`
 * directly, so timeout, containment, output bounds and thread naming stay in
 * one place.
 */
interface ProcessRunner {
    suspend fun run(spec: ProcessSpec): ProcessResult
}

/**
 * Blocking facade for the documented synchronous call sites
 * (`BootstrapManager.setup()` is intentionally not `suspend` — non-coroutine
 * callers such as `ManagementTerminalViewModel.start` exist, and its KDoc
 * records that decision).
 *
 * Production callers already run on `Dispatchers.IO`
 * (`PRootContainerRuntime.ensureBootstrap`), and the call sites must not be
 * reached on the main thread. This does not add a new thread: the child's
 * output still drains on `linexa-proc-*`, and the caller waits on its own.
 */
fun ProcessRunner.runAndWait(spec: ProcessSpec): ProcessResult =
    runBlocking { run(spec) }

/**
 * Terminates a child **and its descendants**. Returns true only when the whole
 * tree is confirmed gone.
 *
 * The seam exists because plain JVM tests cannot call
 * `android.system.Os.kill`; production uses [HostProcessTreeTermination],
 * tests record the call and may kill the direct child themselves.
 */
fun interface ProcessTermination {
    fun terminate(process: Process): Boolean
}

/**
 * Default [ProcessRunner].
 *
 * ## Behaviour contract
 *
 * - The child is started from typed [ProcessSpec.argv]; nothing here builds a
 *   shell string.
 * - [ProcessSpec.env] is installed as the **complete** environment when
 *   non-null (clear + putAll), or inherited when null.
 * - Output is drained on daemon threads named `linexa-proc-<purpose>-out`
 *   and `-err`, so a thread dump identifies the call site. Draining happens
 *   concurrently with the wait: reading only after `waitFor` would deadlock on
 *   a child that fills the pipe and then blocks.
 * - On timeout the process tree is terminated through [ProcessTermination]
 *   (the established `ProcessTreeContainment` path) and
 *   [ProcessResult.timedOut] is true.
 * - Coroutine cancellation terminates the tree and rethrows the
 *   [CancellationException]; it never leaves the child running.
 *
 * This first migration deliberately preserves the call site's observable
 * contract: a started-but-timed-out run still reports `timedOut`, and a
 * failure to start still reports the exception message instead of throwing.
 */
class DefaultProcessRunner(
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val termination: ProcessTermination = HostProcessTreeTermination()
) : ProcessRunner {

    override suspend fun run(spec: ProcessSpec): ProcessResult = withContext(ioDispatcher) {
        val process = try {
            ProcessBuilder(spec.argv).apply {
                spec.workingDirectory?.let { directory(File(it)) }
                if (spec.env != null) {
                    environment().clear()
                    environment().putAll(spec.env)
                }
                redirectErrorStream(spec.mergeErrorStream)
            }.start()
        } catch (e: Exception) {
            return@withContext ProcessResult(
                exitCode = null,
                stdout = "",
                stderr = "",
                timedOut = false,
                startFailure = e.message ?: e.javaClass.simpleName,
                startFailureKind = e.javaClass.simpleName,
                startFailureIsIo = e is java.io.IOException,
                startFailureDescription = e.toString()
            )
        }

        val streams = CapturedStreams(spec, process)
        var settled = false
        try {
            if (awaitExit(process, spec.timeout)) {
                streams.join()
                settled = true
                ProcessResult(
                    exitCode = process.exitValue(),
                    stdout = streams.stdout,
                    stderr = streams.stderr,
                    timedOut = false,
                    totalOutputBytes = streams.total
                )
            } else {
                val confirmed = termination.terminate(process)
                reap(process)
                streams.join()
                settled = true
                ProcessResult(
                    exitCode = null,
                    stdout = streams.stdout,
                    stderr = streams.stderr,
                    timedOut = true,
                    totalOutputBytes = streams.total,
                    containmentConfirmed = confirmed
                )
            }
        } finally {
            // Cancellation (or an unexpected interrupt) lands here: the child
            // must not outlive the coroutine that started it.
            if (!settled) {
                termination.terminate(process)
                reap(process)
                streams.join()
            }
        }
    }

    /**
     * Polls rather than blocking for the whole timeout so cancellation is
     * observed within [POLL_INTERVAL_MS]. `Process.waitFor` itself is not
     * cancellation-aware.
     */
    private suspend fun awaitExit(process: Process, timeout: Duration): Boolean {
        val timeoutNanos = runCatching { timeout.toNanos() }.getOrDefault(Long.MAX_VALUE)
        val deadline = System.nanoTime() + timeoutNanos
        while (true) {
            coroutineContext.ensureActive()
            val remainingNanos = deadline - System.nanoTime()
            if (remainingNanos <= 0) return process.waitFor(0, TimeUnit.MILLISECONDS)
            val sliceMs = (remainingNanos / NANOS_PER_MILLI).coerceIn(1, POLL_INTERVAL_MS)
            if (process.waitFor(sliceMs, TimeUnit.MILLISECONDS)) return true
        }
    }

    /** Reaps the JVM [Process] after containment; never blocks longer than a second. */
    private fun reap(process: Process) {
        runCatching { process.waitFor(REAP_TIMEOUT_MS, TimeUnit.MILLISECONDS) }
    }

    private class CapturedStreams(spec: ProcessSpec, process: Process) {
        private val stdoutBuffer = newBuffer(spec.capture, spec.maxOutputBytes)
        private val stderrBuffer =
            if (spec.mergeErrorStream) null else newBuffer(spec.capture, spec.maxOutputBytes)
        private val stdoutThread =
            drain(process.inputStream, stdoutBuffer, "linexa-proc-${spec.purpose}-out")
        private val stderrThread = stderrBuffer?.let {
            drain(process.errorStream, it, "linexa-proc-${spec.purpose}-err")
        }

        val stdout: String get() = stdoutBuffer.text()
        val stderr: String get() = stderrBuffer?.text() ?: ""
        val total: Long get() = stdoutBuffer.total + (stderrBuffer?.total ?: 0L)

        fun join() {
            stdoutThread.join(DRAIN_JOIN_TIMEOUT_MS)
            stderrThread?.join(DRAIN_JOIN_TIMEOUT_MS)
            // A descendant may still hold the pipe; the thread is a daemon, so
            // interrupting it only asks it to stop reading — never a leak.
            if (stdoutThread.isAlive) stdoutThread.interrupt()
            if (stderrThread?.isAlive == true) stderrThread.interrupt()
        }

        private fun drain(stream: InputStream, buffer: BoundedOutput, name: String): Thread =
            Thread({
                try {
                    stream.use { input ->
                        val chunk = ByteArray(DRAIN_CHUNK_BYTES)
                        while (true) {
                            val read = input.read(chunk)
                            if (read < 0) break
                            buffer.feed(chunk, read)
                        }
                    }
                } catch (_: Exception) {
                    // The process was killed under us; keep what was read.
                }
            }, name).apply {
                isDaemon = true
                start()
            }

        private companion object {
            const val DRAIN_CHUNK_BYTES = 8 * 1024
            const val DRAIN_JOIN_TIMEOUT_MS = 5_000L
        }
    }

    private companion object {
        const val POLL_INTERVAL_MS = 100L
        const val NANOS_PER_MILLI = 1_000_000L
        const val REAP_TIMEOUT_MS = 1_000L

        fun newBuffer(capture: OutputCapture, maxBytes: Int): BoundedOutput = when (capture) {
            OutputCapture.HEAD -> BoundedOutputHead(maxBytes)
            OutputCapture.TAIL -> BoundedOutputTail(maxBytes)
        }
    }
}
