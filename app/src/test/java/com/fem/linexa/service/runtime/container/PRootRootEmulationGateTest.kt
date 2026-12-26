package com.fem.linexa.service.runtime.container

import com.fem.linexa.core.logging.DebugCapture
import com.fem.linexa.domain.runtime.DEFAULT_TERMINAL_ID
import com.fem.linexa.domain.workspace.access.WorkspaceAccessPolicy
import com.fem.linexa.domain.workspace.access.WorkspaceAccessProfile
import com.fem.linexa.service.runtime.bootstrap.BootstrapManager.TerminfoTestSeam
import com.fem.linexa.test.support.FakeProot
import com.fem.linexa.test.support.ProotRuntimeTestHarness
import com.fem.linexa.test.support.TerminfoTestFixture
import com.fem.linexa.test.support.buildWorkspaceMetadata
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Root-first terminal policy: every interactive terminal starts as guest root
 * (`-0`) in every profile, including the default Recommended profile, and the
 * guest sudo mailbox follows the same root-emulation policy.
 *
 * This remains guest UID 0 inside PRoot, not Android root; the profile still
 * gates optional integrations.
 */
class PRootRootEmulationGateTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var harness: ProotRuntimeTestHarness

    @Before
    fun setUp() {
        ProotRuntimeTestHarness.resetSeccompMemo()
        val prootDir = FakeProot.install(
            tmp.newFolder("fake-proot-root"),
            FakeProot.Scenario.CLEAN_ALWAYS
        )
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

    private fun addWorkspace(workspaceId: String, profile: WorkspaceAccessProfile) {
        harness.workspaceRepository.add(
            buildWorkspaceMetadata(
                id = workspaceId,
                attributes = WorkspaceAccessPolicy.attributesFor(profile)
            )
        )
    }

    private fun rootfs(): File {
        val root = harness.fakeRootfs()
        File(root, "etc").mkdirs()
        File(root, "etc/passwd").writeText(
            "root:x:0:0:root:/root:/bin/bash\n" +
                "linexa:x:1000:1000:Linexa User:/home/linexa:/bin/bash\n"
        )
        File(root, "etc/group").writeText("root:x:0:\nlinexa:x:1000:\n")
        File(root, "etc/shadow").writeText(
            "root:*:19000:0:99999:7:::\nlinexa:*:19000:0:99999:7:::\n"
        )
        return root
    }

    @Test
    fun everyProfileOpensTheDefaultRootTerminal() {
        for (profile in WorkspaceAccessProfile.entries) {
            val workspaceId = "ws-${profile.id}"
            val rootfs = rootfs()
            addWorkspace(workspaceId, profile)
            runBlocking {
                harness.runtime.openTerminal(
                    workspaceId,
                    rootfs.absolutePath,
                    DEFAULT_TERMINAL_ID,
                    asRoot = false
                )
            }
            val call = harness.createCalls.last()
            assertTrue("$profile default terminal must use PRoot -0", call.args.contains("-0"))
            assertTrue("$profile default terminal must open in /root", call.env["HOME"] == "/root")
        }
    }

    @Test
    fun everyProfileAllowsAnExplicitRootTerminal() {
        for (profile in WorkspaceAccessProfile.entries) {
            val workspaceId = "ws-root-${profile.id}"
            val rootfs = rootfs()
            addWorkspace(workspaceId, profile)
            runBlocking {
                harness.runtime.openTerminal(
                    workspaceId,
                    rootfs.absolutePath,
                    DEFAULT_TERMINAL_ID,
                    asRoot = true
                )
            }
            val call = harness.createCalls.last()
            assertTrue(call.args.contains("-0"))
        }
    }

    @Test
    fun recommendedWorkspaceStartsTheSudoMailboxAlongsideTheRootTerminal() {
        addWorkspace("ws-recommended", WorkspaceAccessProfile.RECOMMENDED)
        val root = rootfs()
        runBlocking {
            harness.runtime.openTerminal(
                "ws-recommended",
                root.absolutePath,
                DEFAULT_TERMINAL_ID,
                asRoot = false
            )
        }
        assertTrue(
            "the sudo mailbox uses the same root-emulated context as the default terminal",
            File(root, "run/linexa-root/bridge").exists()
        )
        // The terminal itself is root; sudo is no longer an elevation step.
        val call = harness.createCalls.last()
        assertTrue(call.args.contains("-0"))
        assertFalse(call.args.any { it.startsWith("--change-id=") })
    }
}
