package com.fem.linexa.service.installer

import android.app.Application
import android.content.pm.ApplicationInfo
import com.fem.linexa.core.logging.DiagnosticLogManager
import com.fem.linexa.service.runtime.bootstrap.BootstrapManager
import com.fem.linexa.service.runtime.exec.ProcessResult
import com.fem.linexa.service.runtime.exec.ProcessRunner
import com.fem.linexa.service.runtime.exec.ProcessSpec
import java.io.File
import java.time.Duration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.Mockito

/**
 * the two migrated `GuestRootfsInitializer` applet launches.
 *
 * The success path is already exercised end-to-end by the existing suites that
 * plant real `id`/`chmod` shell scripts (`GuestRootfsInitializerGuestGroupsTest`,
 * `GuestRootfsInitializerDevShmTest`, `GuestHomeTraversalTest`). This test pins
 * what the call sites hand the shared runner and the timeout/start-failure
 * branches that a real applet cannot easily produce.
 */
class GuestRootfsInitializerProcessRunnerMigrationTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var rootfs: File
    private lateinit var bootstrap: BootstrapManager
    private lateinit var initializer: GuestRootfsInitializer
    private val specs = mutableListOf<ProcessSpec>()
    private var nextResult = ProcessResult(0, "", "", false)

    private val runner = object : ProcessRunner {
        override suspend fun run(spec: ProcessSpec): ProcessResult {
            specs += spec
            return nextResult
        }
    }

    @Before
    fun setUp() {
        val filesDir = tmp.newFolder("files")
        val binDir = File(filesDir, "bootstrap/bin").apply { mkdirs() }
        // Presence gates only: the fake runner never executes these files.
        File(binDir, "id").writeText("stand-in")
        File(binDir, "chmod").writeText("stand-in")

        val app = Mockito.mock(Application::class.java)
        val appInfo = Mockito.mock(ApplicationInfo::class.java)
        appInfo.nativeLibraryDir = tmp.newFolder("native").absolutePath
        Mockito.`when`(app.applicationInfo).thenReturn(appInfo)
        Mockito.`when`(app.filesDir).thenReturn(filesDir)
        Mockito.`when`(app.cacheDir).thenReturn(tmp.newFolder("cache"))
        Mockito.`when`(app.getExternalFilesDir(Mockito.any())).thenReturn(File(filesDir, "shared"))

        bootstrap = BootstrapManager(app, runner)
        initializer = GuestRootfsInitializer(bootstrap, DiagnosticLogManager(app), runner)
        rootfs = tmp.newFolder("rootfs")
    }

    @Test
    fun `ensureGuestTmp chmods through the runner with the bootstrap env`() {
        // The fake runner cannot set the sticky bit, so put the expected mode
        // in place first; the call site still runs its chmod applet and then
        // verifies the mode.
        val tmpDir = File(rootfs, "tmp").apply { mkdirs() }
        assertEquals(
            0,
            ProcessBuilder("chmod", "1777", tmpDir.absolutePath).start().waitFor()
        )
        nextResult = ProcessResult(0, "chmod-ok\n", "", false)

        assertNull(initializer.ensureGuestTmp(rootfs, "ws-1"))

        val spec = specs.single()
        val chmod = File(bootstrap.binDir, "chmod")
        assertEquals(listOf(chmod.absolutePath, "1777", File(rootfs, "tmp").absolutePath), spec.argv)
        assertEquals(bootstrap.processEnv(), spec.env)
        assertEquals(Duration.ofSeconds(30), spec.timeout)
        assertTrue(spec.mergeErrorStream)
        assertEquals("guest-tmp-chmod", spec.purpose)
        assertTrue(File(rootfs, "tmp").isDirectory)
    }

    @Test
    fun `a timed-out chmod keeps the timeout failure and does not succeed`() {
        nextResult = ProcessResult(null, "", "", timedOut = true)

        val failure = initializer.ensureGuestTmp(rootfs, "ws-1")

        assertNotNull(failure)
        assertTrue("got: $failure", failure!!.contains("exit=timeout"))
    }

    @Test
    fun `a chmod start failure reports the verbatim exception description`() {
        nextResult = ProcessResult(
            exitCode = null,
            stdout = "",
            stderr = "",
            timedOut = false,
            startFailure = "boom",
            startFailureKind = "IOException",
            startFailureIsIo = true,
            startFailureDescription = "java.io.IOException: boom"
        )

        val failure = initializer.ensureGuestTmp(rootfs, "ws-1")

        assertNotNull(failure)
        assertTrue("got: $failure", failure!!.contains("startError='java.io.IOException: boom'"))
    }

    @Test
    fun `guest group reconciliation reads id -G through the runner`() {
        val etc = File(rootfs, "etc").apply { mkdirs() }
        File(etc, "group").writeText("root:x:0:\n")
        nextResult = ProcessResult(0, "10511\n", "", false)

        assertNull(initializer.ensureGuestGroups(rootfs, "ws-1"))

        // `-G` is the first probe; naming the resulting gid may also run
        // `-un`/`-u`, all through the same spec shape.
        val spec = specs.first()
        assertEquals(
            listOf(File(bootstrap.binDir, "id").absolutePath, "-G"),
            spec.argv
        )
        assertEquals(bootstrap.processEnv(), spec.env)
        assertEquals(Duration.ofSeconds(30), spec.timeout)
        assertTrue(spec.mergeErrorStream)
        assertEquals("guest-id", spec.purpose)
    }

    @Test
    fun `a failed id -G skips reconciliation without throwing`() {
        val etc = File(rootfs, "etc").apply { mkdirs() }
        File(etc, "group").writeText("root:x:0:\n")
        nextResult = ProcessResult(1, "id: rejected\n", "", false)

        assertNull(initializer.ensureGuestGroups(rootfs, "ws-1"))
        assertEquals("guest-id", specs.single().purpose)
    }

    @Test
    fun `no hand-rolled process launch remains in the initializer`() {
        val source = File(
            "src/main/java/com/fem/linexa/service/installer/GuestRootfsInitializer.kt"
        )
        assertTrue("missing ${source.absolutePath}", source.isFile)
        val text = source.readText()
        assertFalse(
            "GuestRootfsInitializer must not hand-roll ProcessBuilder anymore",
            text.contains("ProcessBuilder(")
        )
        assertFalse(
            "no unnamed single-thread executor may remain",
            text.contains("newSingleThreadExecutor")
        )
        assertFalse("the old waitFor/TimeUnit block must be gone", text.contains("TimeUnit"))
    }
}
