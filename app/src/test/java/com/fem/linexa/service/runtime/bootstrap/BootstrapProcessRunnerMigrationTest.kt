package com.fem.linexa.service.runtime.bootstrap

import android.app.Application
import android.content.pm.ApplicationInfo
import com.fem.linexa.service.runtime.exec.OutputCapture
import com.fem.linexa.service.runtime.exec.ProcessResult
import com.fem.linexa.service.runtime.exec.ProcessRunner
import com.fem.linexa.service.runtime.exec.ProcessSpec
import java.io.File
import java.time.Duration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.Mockito

/**
 * behaviour of the three migrated `BootstrapManager` exec sites.
 *
 * A recording [ProcessRunner] replaces the real one, so these tests pin the
 * spec each call site builds (argv, complete env, timeout, capture) and the
 * exact strings each call site derives from the result. No process is started.
 */
class BootstrapProcessRunnerMigrationTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val specs = mutableListOf<ProcessSpec>()
    private var nextResult = ProcessResult(0, "", "", false)

    private val runner = object : ProcessRunner {
        override suspend fun run(spec: ProcessSpec): ProcessResult {
            specs += spec
            return nextResult
        }
    }

    private lateinit var filesDir: File

    private fun manager(runnerOverride: ProcessRunner = runner): BootstrapManager {
        filesDir = File(tmp.root, "files")
        val nativeLib = File(tmp.root, "nativeLib").apply { mkdirs() }
        val app = Mockito.mock(Application::class.java)
        val appInfo = Mockito.mock(ApplicationInfo::class.java)
        appInfo.nativeLibraryDir = nativeLib.absolutePath
        Mockito.`when`(app.applicationInfo).thenReturn(appInfo)
        Mockito.`when`(app.filesDir).thenReturn(filesDir)
        Mockito.`when`(app.cacheDir).thenReturn(File(filesDir, "cache"))
        Mockito.`when`(app.getExternalFilesDir(Mockito.any())).thenReturn(File(filesDir, "shared"))
        return BootstrapManager(app, runnerOverride)
    }

    private fun executableProbe(): File =
        File(tmp.root, "probe-bin").apply {
            writeText("#!/bin/sh\nexit 0\n")
            setExecutable(true)
        }

    @Test
    fun `testExecve sends the complete bootstrap env and a 5s bound`() {
        val manager = manager()
        val probe = executableProbe()
        nextResult = ProcessResult(0, "usage: probe\n", "", false)

        val report = manager.testExecve(probe.absolutePath)

        val spec = specs.single()
        assertEquals(listOf(probe.absolutePath), spec.argv)
        assertEquals(
            "a non-null env must be exactly processEnv(), never the host env",
            manager.processEnv(),
            spec.env
        )
        assertEquals(Duration.ofSeconds(5), spec.timeout)
        assertTrue("the probe reports merged stdout+stderr", spec.mergeErrorStream)
        assertEquals("execve_OK exit=0 output=usage: probe\\n", report)
    }

    @Test
    fun `testExecve keeps the EXECVE_FAILED string for an IOException start failure`() {
        val manager = manager()
        val probe = executableProbe()
        nextResult = ProcessResult(
            exitCode = null,
            stdout = "",
            stderr = "",
            timedOut = false,
            startFailure = "Cannot run program \"probe-bin\"",
            startFailureKind = "IOException",
            startFailureIsIo = true
        )

        assertEquals(
            "EXECVE_FAILED: IOException: Cannot run program \"probe-bin\"",
            manager.testExecve(probe.absolutePath)
        )
    }

    @Test
    fun `testExecve keeps the ERROR string for a non-IO start failure`() {
        val manager = manager()
        val probe = executableProbe()
        nextResult = ProcessResult(
            exitCode = null,
            stdout = "",
            stderr = "",
            timedOut = false,
            startFailure = "permission denied by policy",
            startFailureKind = "SecurityException",
            startFailureIsIo = false
        )

        assertEquals(
            "ERROR: SecurityException: permission denied by policy",
            manager.testExecve(probe.absolutePath)
        )
    }

    @Test
    fun `testExecve keeps the EXECVE_FAILED string when the runner itself throws IOException`() {
        val throwing = object : ProcessRunner {
            override suspend fun run(spec: ProcessSpec): ProcessResult =
                throw java.io.IOException("launch ladder broke")
        }
        val manager = manager(throwing)
        val probe = executableProbe()

        assertEquals(
            "EXECVE_FAILED: IOException: launch ladder broke",
            manager.testExecve(probe.absolutePath)
        )
    }

    @Test
    fun `testExecve keeps the ERROR string when the runner itself throws`() {
        val throwing = object : ProcessRunner {
            override suspend fun run(spec: ProcessSpec): ProcessResult =
                throw IllegalStateException("unexpected")
        }
        val manager = manager(throwing)
        val probe = executableProbe()

        assertEquals(
            "ERROR: IllegalStateException: unexpected",
            manager.testExecve(probe.absolutePath)
        )
    }

    @Test
    fun `testExecve keeps the TIMEOUT_5S string`() {
        val manager = manager()
        val probe = executableProbe()
        nextResult = ProcessResult(null, "", "", timedOut = true)

        assertEquals(
            "TIMEOUT_5S (binary started but didn't exit — likely working)",
            manager.testExecve(probe.absolutePath)
        )
    }

    @Test
    fun `testExecve prechecks still short-circuit without running anything`() {
        val manager = manager()
        assertEquals("NOT_FOUND", manager.testExecve(File(tmp.root, "absent").absolutePath))

        val nonExecutable = File(tmp.root, "plain").apply { writeText("x"); setExecutable(false) }
        assertEquals("NOT_EXECUTABLE", manager.testExecve(nonExecutable.absolutePath))
        assertTrue(specs.isEmpty())
    }

    @Test
    fun `diagnoseApplets reads busybox --list through the runner`() {
        val manager = manager()
        manager.binDir.mkdirs()
        File(manager.binDir, "busybox").writeText("stand-in")
        nextResult = ProcessResult(0, "sh\nls\n\ntar\n", "", false)

        val report = manager.diagnoseApplets()

        val spec = specs.single()
        assertEquals(
            listOf(File(manager.binDir, "busybox").absolutePath, "--list"),
            spec.argv
        )
        assertEquals(System.getenv() + manager.processEnv(), spec.env)
        assertEquals(Duration.ofSeconds(10), spec.timeout)
        assertFalse("the old path read only stdout", spec.mergeErrorStream)
        assertEquals(OutputCapture.HEAD, spec.capture)
        assertTrue(report.contains("busybox --list: 3 applets compiled in"))
    }

    @Test
    fun `diagnoseApplets reports unavailable when busybox --list fails`() {
        val manager = manager()
        manager.binDir.mkdirs()
        File(manager.binDir, "busybox").writeText("stand-in")
        nextResult = ProcessResult(1, "", "", false)

        val report = manager.diagnoseApplets()

        assertTrue(report.contains("busybox --list: <unavailable>"))
        assertFalse(report.contains("applets compiled in"))
    }
}
