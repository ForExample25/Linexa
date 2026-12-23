package com.fem.linexa.service.runtime.container

import android.app.Application
import android.content.pm.ApplicationInfo
import com.fem.linexa.service.runtime.bootstrap.BootstrapManager
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.ArgumentMatchers.any
import org.mockito.Mockito

/**
 * EX-2026-12-14-2 regression tests for the `/sys/class/power_supply` mask in
 * [PRootLauncher.buildLaunchSpec].
 *
 * Contract: when `{rootfs}/run` exists, an EMPTY rootfs-owned directory is
 * prepared at `{rootfs}/run/.linexa/sys-empty/power_supply` and the argv gains
 * `-b {mask}:/sys/class/power_supply` AFTER the broad `-b /sys` — the vendored
 * PRoot resolves the longer guest path in favor of the later bind. jammy's
 * btop 1.2.3 aborts when `opendir` on that path is denied, which is what the
 * whole-`/sys` bind produces for the app UID.
 *
 * When guest `/run` is missing, or the mask path cannot be a directory, the
 * bind is omitted (fail-open) and the historical view is kept. The mask adds
 * no permission and no host path: it removes data from the guest view.
 */
class PRootLauncherSysPowerSupplyMaskTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var launcher: PRootLauncher
    private lateinit var rootfs: File

    @Before
    fun setUp() {
        val filesDir = tmp.newFolder("files")
        val app = Mockito.mock(Application::class.java)
        val appInfo = Mockito.mock(ApplicationInfo::class.java)
        appInfo.nativeLibraryDir = tmp.newFolder("native").absolutePath
        Mockito.`when`(app.applicationInfo).thenReturn(appInfo)
        Mockito.`when`(app.filesDir).thenReturn(filesDir)
        Mockito.`when`(app.cacheDir).thenReturn(tmp.newFolder("cache"))
        Mockito.`when`(app.getExternalFilesDir(any())).thenReturn(File(filesDir, "shared"))
        launcher = PRootLauncher(app, BootstrapManager(app))
        rootfs = tmp.newFolder("rootfs")
    }

    private fun buildArgs(): List<String> = launcher.buildLaunchSpec(
        rootfsPath = rootfs.absolutePath,
        prootTmpDir = tmp.newFolder("proot-tmp").absolutePath
    ).args

    private fun maskDir(): File = File(rootfs, "run/.linexa/sys-empty/power_supply")

    private fun maskToken(): String = "${maskDir().absolutePath}:/sys/class/power_supply"

    @Test
    fun maskBindIsEmittedAndFollowsTheBroadSysBind() {
        require(File(rootfs, "run").mkdirs())

        val args = buildArgs()

        val maskIndex = args.indexOf(maskToken())
        assertTrue("the power_supply mask bind must be present", maskIndex >= 0)
        val sysIndex = args.indexOf("/sys")
        assertTrue("the broad /sys bind must be present", sysIndex >= 0)
        assertTrue(
            "the mask must be declared after -b /sys so the longer guest path wins",
            sysIndex < maskIndex
        )
        assertEquals("the mask token must follow its own -b flag", "-b", args[maskIndex - 1])
    }

    @Test
    fun maskDirectoryIsPreparedEmpty() {
        require(File(rootfs, "run").mkdirs())

        buildArgs()

        val mask = maskDir()
        assertTrue("the mask directory must be a real directory", mask.isDirectory)
        assertEquals(
            "the mask must contain no entries — the guest sees 'no battery'",
            emptyList<String>(),
            mask.list()?.toList().orEmpty()
        )
        assertTrue(
            "the mask source must stay inside the rootfs, never a host path",
            mask.absolutePath.startsWith(rootfs.absolutePath + File.separator)
        )
    }

    @Test
    fun maskBindIsOmittedWhenGuestRunIsMissing() {
        // No /run yet: ensureGuestRun owns its creation and 1777 mode. The
        // mask must not invent a /run with an unverified mode.
        val args = buildArgs()

        assertFalse(
            "no guest /run means no power_supply mask",
            args.any { it.endsWith(":/sys/class/power_supply") }
        )
        assertTrue("the plain /sys bind is still there", args.contains("/sys"))
        assertFalse("nothing may be created outside /run", maskDir().exists())
    }

    @Test
    fun maskBindIsOmittedWhenTheMaskPathCannotBeADirectory() {
        require(File(rootfs, "run").mkdirs())
        val blocker = File(rootfs, "run/.linexa/sys-empty/power_supply")
        require(blocker.parentFile!!.mkdirs())
        blocker.writeText("not a directory")
        require(blocker.isFile)

        val args = buildArgs()

        assertFalse(
            "a file in the mask's place must fail open, never bind a non-directory",
            args.any { it.endsWith(":/sys/class/power_supply") }
        )
        assertTrue("the broad /sys bind is untouched", args.contains("/sys"))
    }
}
