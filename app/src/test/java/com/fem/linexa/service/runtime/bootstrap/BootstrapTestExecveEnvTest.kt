package com.fem.linexa.service.runtime.bootstrap

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regression pin for the fresh-install acceptance finding (2026-11-26):
 * `BootstrapManager.testExecve()` cleared the child environment and executed a
 * bundled dynamic binary with no `LD_LIBRARY_PATH`. On a clean install that
 * produced a real linker abort in the system crash buffer
 * (`CANNOT LINK EXECUTABLE .../busybox: library "libbusybox.so.1.38.0" not
 * found`), i.e. a false negative for the probe plus a native crash entry for a
 * binary that works perfectly with the normal bootstrap environment.
 *
 *  moved the launch itself into the shared `ProcessRunner`, so the pin is
 * now what the source hands the runner: the **complete** [BootstrapManager]
 * `processEnv()` (a non-null spec env replaces the inherited environment) and
 * no hand-rolled `ProcessBuilder`/executor left behind. The runtime behaviour
 * of the same contract is exercised with a fake runner in
 * `BootstrapProcessRunnerMigrationTest`.
 */
class BootstrapTestExecveEnvTest {

    private fun bootstrapSource(): String {
        val file = File("src/main/java/com/fem/linexa/service/runtime/bootstrap/BootstrapManager.kt")
        assertTrue("missing ${file.absolutePath}", file.isFile)
        return file.readText()
    }

    private fun testExecveBody(): String {
        val source = bootstrapSource()
        val start = source.indexOf("fun testExecve(")
        assertTrue("testExecve not found", start >= 0)
        val end = source.indexOf("\n    fun ", start + 1)
        assertTrue("testExecve body not delimited", end > start)
        return source.substring(start, end)
    }

    @Test
    fun `the execve probe runs with the real bootstrap environment`() {
        val body = testExecveBody()
        assertTrue(
            "testExecve must pass the complete processEnv() to the runner",
            body.contains("env = processEnv()")
        )
        assertTrue(
            "the probe must keep its documented 5 s bound",
            body.contains("Duration.ofSeconds(5)")
        )
        assertTrue(
            "the probe must keep merged stdout+stderr reporting",
            body.contains("mergeErrorStream = true")
        )
    }

    @Test
    fun `no bootstrap process launch bypasses the shared runner`() {
        val source = bootstrapSource()
        assertFalse(
            "BootstrapManager must not hand-roll ProcessBuilder anymore",
            source.contains("ProcessBuilder(")
        )
        assertFalse(
            "no unnamed single-thread executor may remain",
            source.contains("newSingleThreadExecutor")
        )
        listOf("busybox-install", "busybox-list", "execve-probe").forEach { purpose ->
            assertTrue(
                "missing a ProcessSpec purpose for $purpose",
                source.contains("purpose = \"$purpose\"")
            )
        }
    }
}
