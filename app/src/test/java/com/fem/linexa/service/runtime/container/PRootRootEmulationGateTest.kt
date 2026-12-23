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
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * operation-layer enforcement of the permission profile over
 * guest privilege emulation. UI visibility is never the access control.
 *
 * Uses the real [PRootContainerRuntime] with the fake PRoot stand-in; the
 * profile comes from the workspace row the runtime actually reads.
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

    private fun addWorkspace(profile: WorkspaceAccessProfile) {
        harness.workspaceRepository.add(
            buildWorkspaceMetadata(
                id = "ws",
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
    fun recommendedProfileRefusesARootTerminal() {
        addWorkspace(WorkspaceAccessProfile.RECOMMENDED)
        try {
            runBlocking {
                harness.runtime.openTerminal(
                    "ws",
                    rootfs().absolutePath,
                    DEFAULT_TERMINAL_ID,
                    asRoot = true
                )
            }
            fail("Recommended must not open a root-emulated terminal")
        } catch (e: SecurityException) {
            assertTrue(e.message!!.contains("permission profile"))
        }
    }

    @Test
    fun restrictedProfileRefusesARootTerminal() {
        addWorkspace(WorkspaceAccessProfile.RESTRICTED)
        try {
            runBlocking {
                harness.runtime.openTerminal(
                    "ws",
                    rootfs().absolutePath,
                    DEFAULT_TERMINAL_ID,
                    asRoot = true
                )
            }
            fail("Restricted must not open a root-emulated terminal")
        } catch (e: SecurityException) {
            assertTrue(e.message!!.contains("permission profile"))
        }
    }

    @Test
    fun extendedProfileAllowsARootTerminal() {
        addWorkspace(WorkspaceAccessProfile.EXTENDED)
        runBlocking {
            harness.runtime.openTerminal(
                "ws",
                rootfs().absolutePath,
                DEFAULT_TERMINAL_ID,
                asRoot = true
            )
        }
    }

    @Test
    fun aRecommendedWorkspaceDoesNotStartTheSudoMailbox() {
        addWorkspace(WorkspaceAccessProfile.RECOMMENDED)
        val root = rootfs()
        runBlocking {
            harness.runtime.openTerminal(
                "ws",
                root.absolutePath,
                DEFAULT_TERMINAL_ID,
                asRoot = false
            )
        }
        assertFalse(
            "no bridge marker may exist for a workspace that disallows root emulation",
            File(root, "run/linexa-root/bridge").exists()
        )
    }
}
