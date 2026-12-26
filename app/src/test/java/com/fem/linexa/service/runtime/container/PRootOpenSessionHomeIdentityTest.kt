package com.fem.linexa.service.runtime.container

import com.fem.linexa.core.logging.DebugCapture
import com.fem.linexa.domain.runtime.DEFAULT_TERMINAL_ID
import com.fem.linexa.service.runtime.bootstrap.BootstrapManager.TerminfoTestSeam
import com.fem.linexa.test.support.FakeProot
import com.fem.linexa.test.support.ProotRuntimeTestHarness
import com.fem.linexa.test.support.TerminfoTestFixture
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Root-first terminal identity (2026-12-23) — the launch-side contract for
 * every interactive terminal:
 *
 *  - default sessions launch as guest root with `-0`, `HOME=/root`,
 *    `USER=LOGNAME=root`, and working directory `/root`;
 *  - the old `linexa` metadata/home declaration no longer silently selects
 *    UID 1000, while the account and its data stay intact;
 *  - a second terminal (repair-skip path) and an explicit Root Shell stay root.
 *
 * Runs the REAL [PRootContainerRuntime] against the fake PRoot stand-in.
 */
class PRootOpenSessionHomeIdentityTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var harness: ProotRuntimeTestHarness

    @Before
    fun setUp() {
        ProotRuntimeTestHarness.resetSeccompMemo()
        val prootDir = FakeProot.install(tmp.newFolder("fake-proot-root"), FakeProot.Scenario.CLEAN_ALWAYS)
        harness = ProotRuntimeTestHarness(
            prootDir = prootDir,
            filesDir = tmp.newFolder("files"),
            cacheDir = tmp.newFolder("cache")
        )
        TerminfoTestSeam.overrideBytes = TerminfoTestFixture.validEntries
        harness.create()
        DebugCapture.setEnabled(true)
    }

    @After
    fun tearDown() {
        TerminfoTestSeam.overrideBytes = null
        DebugCapture.resetForTesting()
    }

    private fun rootfs(
        userHome: String = "/home/linexa",
        uid: Int = 1000,
        shell: String = "/bin/bash"
    ): File {
        val rootfs = harness.fakeRootfs()
        File(rootfs, "etc").mkdirs()
        File(rootfs, "etc/passwd").writeText(
            "root:x:0:0:root:/root:/bin/bash\n" +
                "linexa:x:$uid:$uid:Linexa User:$userHome:$shell\n"
        )
        File(rootfs, "etc/group").writeText("root:x:0:\nlinexa:x:$uid:\n")
        File(rootfs, "etc/shadow").writeText(
            "root:*:19000:0:99999:7:::\nlinexa:*:19000:0:99999:7:::\n"
        )
        return rootfs
    }

    private fun writeLegacyLinexaMetadata(workspaceId: String) {
        val dir = File(harness.filesDir, "workspaces/$workspaceId")
        dir.mkdirs()
        File(dir, "config.yaml").writeText(
            """
            linexa:
              schema_version: 2
              distro:
                id: debian
                name: Debian
              architecture: arm64
              environment:
                shell: /bin/bash
                user: linexa
                home: /home/linexa
              workspace:
                directory: /home/linexa
            """.trimIndent()
        )
    }

    private fun open(rootfs: File, asRoot: Boolean, workspaceId: String = "ws-home"): com.fem.linexa.test.support.RecordingPtySessionFactory.CreateCall =
        runBlocking {
            harness.runtime.openTerminal(
                workspaceId,
                rootfs.absolutePath,
                DEFAULT_TERMINAL_ID,
                asRoot = asRoot
            )
            harness.createCalls.last()
        }

    private fun assertRootLaunch(call: com.fem.linexa.test.support.RecordingPtySessionFactory.CreateCall) {
        val w = call.args.indexOf("-w")
        assertTrue("the launch spec must carry a guest cwd", w >= 0)
        assertEquals("default terminal cwd must be /root", "/root", call.args[w + 1])
        assertEquals("HOME must be /root", "/root", call.env["HOME"])
        assertEquals("USER must be root", "root", call.env["USER"])
        assertEquals("LOGNAME must be root", "root", call.env["LOGNAME"])
        assertTrue("root terminal must use PRoot -0", call.args.contains("-0"))
        assertFalse(
            "default terminal must not use --change-id",
            call.args.any { it.startsWith("--change-id=") }
        )
    }

    @Test
    fun `a default session runs as guest root in root home`() {
        val rootfs = rootfs()
        val call = open(rootfs, asRoot = false)

        assertRootLaunch(call)
        assertTrue("the root home must exist before launch", File(rootfs, "root").isDirectory)
        val passwd = File(rootfs, "etc/passwd").readText()
        assertTrue(
            "the optional linexa account must remain in passwd",
            passwd.contains("linexa:x:1000:1000:Linexa User:/home/linexa:/bin/bash")
        )
        assertTrue("the optional linexa home must remain", File(rootfs, "home/linexa").isDirectory)
    }

    @Test
    fun `a legacy linexa workspace metadata declaration still opens as root and keeps linexa data`() {
        val rootfs = rootfs(userHome = "/home/linexa", uid = 1000)
        val keep = File(rootfs, "home/linexa/Documents/keep.txt")
        keep.parentFile.mkdirs()
        keep.writeText("preserve me\n")
        writeLegacyLinexaMetadata("ws-legacy")

        val call = open(rootfs, asRoot = false, workspaceId = "ws-legacy")

        assertRootLaunch(call)
        assertEquals("/root", call.args[call.args.indexOf("-w") + 1])
        assertTrue("existing linexa user data must survive adoption", keep.isFile)
        assertEquals("preserve me\n", keep.readText())
        val passwd = File(rootfs, "etc/passwd").readText()
        assertTrue(passwd.contains("linexa:x:1000:1000:Linexa User:/home/linexa:/bin/bash"))
    }

    @Test
    fun `an explicit optional normal user terminal launches linexa with change-id`() = runBlocking {
        val rootfs = rootfs(userHome = "/home/linexa", uid = 1000)
        val keep = File(rootfs, "home/linexa/keep.txt")
        keep.parentFile.mkdirs()
        keep.writeText("linexa data\n")

        harness.runtime.openNormalUserTerminal(
            workspaceId = "ws-normal",
            rootfsPath = rootfs.absolutePath,
            terminalId = "T0",
            persistenceRequest = false
        )

        val call = harness.createCalls.single()
        val w = call.args.indexOf("-w")
        assertTrue(w >= 0)
        assertEquals("/home/linexa", call.args[w + 1])
        assertEquals("/home/linexa", call.env["HOME"])
        assertEquals("linexa", call.env["USER"])
        assertEquals("linexa", call.env["LOGNAME"])
        assertTrue(call.args.contains("--change-id=1000:1000"))
        assertFalse("optional normal-user shell must not run as -0", call.args.contains("-0"))
        assertEquals("linexa data\n", keep.readText())
    }

    @Test
    fun `root-first tmux-persistent launch wraps the root inner spec`() = runBlocking {
        val fakeProotRoot = tmp.newFolder("fake-proot-persist")
        val persistedProotDir = FakeProot.install(fakeProotRoot, FakeProot.Scenario.CLEAN_ALWAYS)
        FakeProot.writeFakeTmux(persistedProotDir)
        val persistedHarness = ProotRuntimeTestHarness(
            prootDir = persistedProotDir,
            filesDir = tmp.newFolder("files-persist"),
            cacheDir = tmp.newFolder("cache-persist")
        )
        persistedHarness.create()
        persistedHarness.workspaceRepository.add(
            com.fem.linexa.test.support.buildWorkspaceMetadata(
                id = "ws-persist-root",
                attributes = mapOf(com.fem.linexa.service.runtime.features.FeatureSettings.KEY_TERMINAL_PERSISTENCE to "true")
            )
        )
        val rootfs = rootfs()

        persistedHarness.runtime.openTerminal(
            "ws-persist-root",
            rootfs.absolutePath,
            DEFAULT_TERMINAL_ID,
            asRoot = false
        )

        val call = persistedHarness.createCalls.single()
        assertEquals(persistedHarness.launcher.tmuxBinaryPath, call.executable)
        val inner = call.args.drop(7)
        assertTrue("persistent root session must carry -0", inner.contains("-0"))
        assertEquals("/root", inner[inner.indexOf("-w") + 1])
        assertEquals("/root", call.env["HOME"])
        assertEquals("root", call.env["USER"])
        assertFalse(inner.any { it.startsWith("--change-id=") })
    }

    @Test
    fun `root-first launch still provisions linexa on a rootfs without it`() {
        val rootfs = harness.fakeRootfs()
        File(rootfs, "etc").mkdirs()
        File(rootfs, "etc/passwd").writeText("root:x:0:0:root:/root:/bin/bash\n")
        File(rootfs, "etc/group").writeText("root:x:0:\n")
        File(rootfs, "etc/shadow").writeText("root:*:19000:0:99999:7:::\n")

        val call = open(rootfs, asRoot = false)

        assertRootLaunch(call)
        val passwd = File(rootfs, "etc/passwd").readText()
        assertTrue(
            "the optional linexa account must still be created:\n$passwd",
            passwd.contains("linexa:x:1000:1000:Linexa User:/home/linexa:/bin/bash")
        )
        assertTrue("the optional linexa home must still be created", File(rootfs, "home/linexa").isDirectory)
    }

    @Test
    fun `a second concurrent default session also stays root on the repair-skip path`() = runBlocking {
        val rootfs = rootfs(userHome = "/home/linexa", uid = 1000)
        harness.runtime.openTerminal("ws-home", rootfs.absolutePath, "T0", asRoot = false)
        harness.runtime.openTerminal("ws-home", rootfs.absolutePath, "T1", asRoot = false)

        assertEquals("both opens must reach the pty factory", 2, harness.createCalls.size)
        assertRootLaunch(harness.createCalls[0])
        assertRootLaunch(harness.createCalls[1])
        val trace = harness.runtimeTrace.render("ws-home")
        assertTrue(
            "the second open must use the converged-session skip:\n$trace",
            trace.contains("guest repair pipeline SKIP")
        )
        assertTrue(
            "the skipped path must resolve the root identity:\n$trace",
            trace.contains("launchIdentity (repair skipped): user=root")
        )
    }

    @Test
    fun `an explicit root shell and a default terminal both resolve to root`() = runBlocking {
        val rootfs = rootfs(userHome = "/home/linexa", uid = 1000)
        harness.runtime.openTerminal("ws-home", rootfs.absolutePath, "T0", asRoot = false)
        harness.runtime.openTerminal("ws-home", rootfs.absolutePath, "T1", asRoot = true)

        assertEquals(2, harness.createCalls.size)
        assertRootLaunch(harness.createCalls[0])
        assertRootLaunch(harness.createCalls[1])
        assertTrue(
            "a root terminal on the skip path still needs its terminal colors",
            File(rootfs, "root/.termux/colors.properties").isFile
        )
    }
}
