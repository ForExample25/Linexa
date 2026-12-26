package com.fem.linexa.service.runtime.exec

import java.time.Duration
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 *  / CC-02 — the shared `ProcessRunner` contract, exercised with real
 * host processes (the same way the installer's extraction tests use a fake
 * proot). No Android API is touched: the tree terminator is replaced with a
 * recording fake, which is exactly the production seam.
 */
class DefaultProcessRunnerTest {

    private class RecordingTermination(private val confirmed: Boolean = true) : ProcessTermination {
        val calls = AtomicInteger()

        override fun terminate(process: Process): Boolean {
            calls.incrementAndGet()
            process.destroyForcibly()
            return confirmed
        }
    }

    private fun runner(termination: ProcessTermination = RecordingTermination()) =
        DefaultProcessRunner(Dispatchers.IO, termination)

    private fun shell(script: String) = listOf("sh", "-c", script)

    @Test
    fun `merged output and the exit code are reported`() = runBlocking {
        val result = runner().run(
            ProcessSpec(
                argv = shell("printf out; printf err >&2; exit 7"),
                purpose = "test"
            )
        )

        assertEquals(7, result.exitCode)
        assertFalse(result.timedOut)
        assertNull(result.startFailure)
        assertTrue("stdout must contain the stdout bytes", result.stdout.contains("out"))
        assertTrue("merged stdout must contain the stderr bytes", result.stdout.contains("err"))
        assertEquals("merged mode has no separate stderr", "", result.stderr)
        assertEquals(6L, result.totalOutputBytes)
    }

    @Test
    fun `head capture keeps the first marker when the output exceeds the bound`() = runBlocking {
        val script = "printf 'linexa-smoke-ok\\n'; " +
            "i=0; while [ \$i -lt 200 ]; do " +
            "printf 'padding-padding-padding-padding-padding\\n'; i=\$((i+1)); done"
        val result = runner().run(
            ProcessSpec(
                argv = shell(script),
                maxOutputBytes = 64,
                capture = OutputCapture.HEAD,
                purpose = "test"
            )
        )

        assertEquals(0, result.exitCode)
        assertTrue(
            "the head marker must survive truncation, got: ${result.stdout}",
            result.stdout.startsWith("linexa-smoke-ok\n")
        )
        assertTrue("expected the capture to be bounded", result.stdout.length <= 64)
        assertTrue(
            "expected more output than was retained",
            result.totalOutputBytes > result.stdout.length
        )
    }

    @Test
    fun `tail capture keeps the end when the output exceeds the bound`() = runBlocking {
        val script = "printf 'start\\n'; " +
            "i=0; while [ \$i -lt 5000 ]; do " +
            "echo padding-padding-padding-padding; i=\$((i+1)); done; " +
            "printf 'the-end\\n'"
        val result = runner().run(
            ProcessSpec(
                argv = shell(script),
                maxOutputBytes = 64,
                capture = OutputCapture.TAIL,
                purpose = "test"
            )
        )

        assertEquals(0, result.exitCode)
        assertTrue("the tail must keep the final line", result.stdout.endsWith("the-end\n"))
        assertFalse(
            "the tail must not retain the start of a large stream",
            result.stdout.contains("start\n")
        )
        assertTrue(result.totalOutputBytes > result.stdout.length)
    }

    @Test
    fun `separate streams are captured independently`() = runBlocking {
        val result = runner().run(
            ProcessSpec(
                argv = shell("printf out; printf err >&2"),
                mergeErrorStream = false,
                purpose = "test"
            )
        )

        assertEquals(0, result.exitCode)
        assertTrue(result.stdout.contains("out"))
        assertFalse("stdout must not contain stderr", result.stdout.contains("err"))
        assertTrue(result.stderr.contains("err"))
        assertFalse("stderr must not contain stdout", result.stderr.contains("out"))
    }

    @Test
    fun `a non-null env replaces the inherited environment`() = runBlocking {
        val result = runner().run(
            ProcessSpec(
                argv = shell("env"),
                env = mapOf("LINE_XA_ONLY" to "1"),
                purpose = "test"
            )
        )

        assertEquals(0, result.exitCode)
        assertTrue(
            "the provided variable must reach the child, got: ${result.stdout}",
            result.stdout.contains("LINE_XA_ONLY=1")
        )
        assertFalse(
            "no inherited host variable may leak into a closed env, got: ${result.stdout}",
            result.stdout.contains("JAVA_HOME=")
        )
    }

    @Test
    fun `a timeout reports timedOut and terminates the child`() = runBlocking {
        val termination = RecordingTermination()
        val result = runner(termination).run(
            ProcessSpec(
                argv = shell("sleep 30"),
                timeout = Duration.ofMillis(300),
                purpose = "test"
            )
        )

        assertTrue(result.timedOut)
        assertNull(result.exitCode)
        assertEquals(1, termination.calls.get())
    }

    @Test
    fun `a start failure is reported instead of thrown`() = runBlocking {
        val termination = RecordingTermination()
        val result = runner(termination).run(
            ProcessSpec(
                argv = listOf("/definitely/not/a/linexa-binary"),
                purpose = "test"
            )
        )

        assertNotNull(result.startFailure)
        assertFalse(result.timedOut)
        assertNull(result.exitCode)
        assertEquals("nothing was started, so nothing can be killed", 0, termination.calls.get())
    }

    @Test
    fun `cancellation terminates the child and rethrows`() = runBlocking {
        val termination = RecordingTermination()
        val job = launch(Dispatchers.Default) {
            runner(termination).run(
                ProcessSpec(
                    argv = shell("sleep 30"),
                    timeout = Duration.ofSeconds(60),
                    purpose = "test"
                )
            )
        }

        delay(400)
        job.cancelAndJoin()

        assertTrue(job.isCancelled)
        assertTrue(
            "cancellation must terminate the running child",
            termination.calls.get() >= 1
        )
    }

    @Test
    fun `drain threads carry the purpose in their name`() = runBlocking {
        val job = launch(Dispatchers.Default) {
            runner().run(
                ProcessSpec(
                    argv = shell("sleep 2"),
                    timeout = Duration.ofSeconds(30),
                    purpose = "thread-name-test"
                )
            )
        }

        val deadlineNanos = System.nanoTime() + 2_000 * 1_000_000L
        var names = emptyList<String>()
        while (System.nanoTime() < deadlineNanos) {
            names = Thread.getAllStackTraces().keys
                .map { it.name }
                .filter { it.startsWith("linexa-proc-thread-name-test") }
            if (names.isNotEmpty()) break
            delay(20)
        }
        job.cancelAndJoin()

        assertTrue(
            "expected linexa-proc-<purpose>-out, found: $names",
            names.contains("linexa-proc-thread-name-test-out")
        )
    }

    @Test
    fun `runAndWait hands a blocking caller the runner result`() {
        val expected = ProcessResult(3, "out", "", false)
        val fake = object : ProcessRunner {
            override suspend fun run(spec: ProcessSpec): ProcessResult = expected
        }

        assertEquals(expected, fake.runAndWait(ProcessSpec(argv = listOf("true"))))
    }

    @Test(expected = IllegalArgumentException::class)
    fun `a purpose with spaces is rejected before a thread is named`() {
        ProcessSpec(argv = listOf("true"), purpose = "Bad Name")
    }

    @Test(expected = IllegalArgumentException::class)
    fun `an empty argv is rejected`() {
        ProcessSpec(argv = emptyList())
    }
}
