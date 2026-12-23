package com.fem.linexa.service.runtime.container

import com.fem.linexa.test.support.FakeProot
import com.fem.linexa.test.support.ProotRuntimeTestHarness
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * [PRootContainerRuntime.startupRecoverySweep] unit tests against
 * the REAL runtime and REAL on-disk artifacts through the fake-PRoot harness.
 *
 * a fresh process cannot prove that a previous process's scratch,
 * tmux socket or shutdown marker is unreferenced, so the sweep is strictly
 * non-destructive. It inventories and preserves every artifact, reports the
 * retained counts, and never throws. Each case seeds real files in the
 * harness's cache/files dirs and asserts both the report counts and the
 * on-disk truth.
 *
 * Covered:
 *  - no stale state ⇒ no-op (0/0/0);
 *  - stale PROOT_TMP_DIR scopes are retained and counted;
 *  - repeated sweeps are safe and preserve everything;
 *  - stale tmux socket files are retained and counted;
 *  - `.shutdown-pending` markers are counted as unresolved and preserved;
 *  - live workspace files (rootfs, .download-cache) are never touched.
 */
class PRootContainerRuntimeStartupSweepTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var prootDir: File
    private lateinit var harness: ProotRuntimeTestHarness

    @Before
    fun setUp() {
        ProotRuntimeTestHarness.resetSeccompMemo()
        val root = tmp.newFolder("fake-proot-root")
        prootDir = FakeProot.install(root, FakeProot.Scenario.CLEAN_ALWAYS)
        harness = ProotRuntimeTestHarness(
            prootDir = prootDir,
            filesDir = tmp.newFolder("files"),
            cacheDir = tmp.newFolder("cache")
        )
        harness.create()
    }

    private val prootTmpParent: File get() = harness.bootstrapManager.prootTmpDir

    private fun seedStaleScope(scope: String, marker: String = "stale") {
        val dir = File(prootTmpParent, scope)
        require(dir.mkdirs()) { "could not seed stale scope $scope" }
        File(dir, marker).writeText("left behind by a dead process")
    }

    private fun seedStaleTmuxSocket(workspaceId: String) {
        val workspaceDir = File(harness.filesDir, "workspaces/$workspaceId")
        require(workspaceDir.mkdirs()) { "could not seed workspace dir $workspaceId" }
        File(workspaceDir, ".tmux.sock").writeText("stale socket")
    }

    private fun seedShutdownMarker(workspaceId: String) {
        val workspaceDir = File(harness.filesDir, "workspaces/$workspaceId")
        require(workspaceDir.mkdirs()) { "could not seed workspace dir $workspaceId" }
        File(workspaceDir, ".shutdown-pending").writeText("$workspaceId pending")
    }

    private suspend fun sweep() = harness.runtime.startupRecoverySweep()

    @Test
    fun sweepWithNoStaleStateIsNoOp() = runBlocking {
        val report = sweep()

        assertEquals(0, report.releasedScopes)
        assertEquals(0, report.staleSocketsCleaned)
        assertEquals(0, report.failures)
        assertEquals(0, report.retainedScopes)
        assertEquals(0, report.retainedSockets)
        assertEquals(0, report.unresolvedMarkers)
    }

    @Test
    fun sweepRetainsStaleProotTmpScopesAndCountsThem() = runBlocking {
        // ws-1/T0 and ws-1/T1 live under the SAME top-level child (ws-1);
        // one-shot-uuid is its own top-level child.
        seedStaleScope("ws-1/T0")
        seedStaleScope("ws-1/T1")
        seedStaleScope("one-shot-uuid")

        val report = sweep()

        assertEquals("no scope can be confirmed safe to delete", 0, report.releasedScopes)
        assertEquals("two unverified top-level scopes (ws-1 and one-shot-uuid) must be retained", 2, report.retainedScopes)
        assertEquals(0, report.staleSocketsCleaned)
        assertEquals(0, report.failures)
        assertTrue("ws-1/T0 must be preserved", File(prootTmpParent, "ws-1/T0").exists())
        assertTrue("ws-1/T1 must be preserved", File(prootTmpParent, "ws-1/T1").exists())
        assertTrue("one-shot scope must be preserved", File(prootTmpParent, "one-shot-uuid").exists())
    }

    @Test
    fun sweepCanRunRepeatedlyWithoutDeletingAnything() = runBlocking {
        seedStaleScope("ws-1/T0")

        val first = sweep()
        val second = sweep()

        assertEquals(0, first.releasedScopes)
        assertEquals(1, first.retainedScopes)
        assertEquals("a repeated sweep still inventories the same artifact", 1, second.retainedScopes)
        assertEquals(0, second.failures)
        assertTrue("repeated sweeps must not delete the scope", File(prootTmpParent, "ws-1/T0").exists())
    }

    @Test
    fun sweepRetainsStaleTmuxSocketFilesAndCountsThem() = runBlocking {
        seedStaleTmuxSocket("ws-1")

        val report = sweep()

        assertEquals("no stale socket may be deleted unverified", 0, report.staleSocketsCleaned)
        assertEquals("the retained socket must be counted", 1, report.retainedSockets)
        assertTrue(
            "the stale .tmux.sock file must be preserved",
            File(harness.filesDir, "workspaces/ws-1/.tmux.sock").exists()
        )
        assertEquals(0, report.failures)
    }

    @Test
    fun sweepCountsUnresolvedShutdownMarkersWithoutConsumingThem() = runBlocking {
        seedShutdownMarker("ws-1")

        val report = sweep()

        assertEquals("the unresolved marker must be counted", 1, report.unresolvedMarkers)
        assertEquals(0, report.failures)
        assertTrue(
            "the unresolved shutdown marker must be preserved",
            File(harness.filesDir, "workspaces/ws-1/.shutdown-pending").exists()
        )
    }

    @Test
    fun sweepNeverTouchesLiveWorkspaceFiles() = runBlocking {
        // A workspace with a real rootfs and a (kept-across-death) download
        // cache: none of it is runtime scratch, and neither is the stale
        // runtime scope/socket next to it — this sweep must leave it all be.
        val workspaceDir = File(harness.filesDir, "workspaces/ws-1")
        require(workspaceDir.mkdirs()) { "could not seed workspace" }
        val rootfsFile = File(File(workspaceDir, "rootfs"), "bin/bash")
        require(rootfsFile.parentFile.mkdirs()) { "could not seed rootfs" }
        rootfsFile.writeText("#fake")
        val cacheFile = File(File(workspaceDir, ".download-cache"), "distro.tar.gz")
        require(cacheFile.parentFile.mkdirs()) { "could not seed download cache" }
        cacheFile.writeText("partial download")
        seedStaleScope("ws-1/T0")
        seedStaleTmuxSocket("ws-2")

        val report = sweep()

        assertEquals(0, report.releasedScopes)
        assertEquals(0, report.staleSocketsCleaned)
        assertEquals(1, report.retainedScopes)
        assertEquals(1, report.retainedSockets)
        assertTrue("live rootfs must be untouched", rootfsFile.exists())
        assertTrue("download cache must be untouched (resume across death)", cacheFile.exists())
        assertTrue("workspace dir must still exist", workspaceDir.exists())
        assertTrue("seeded stale scope must be preserved", File(prootTmpParent, "ws-1/T0").exists())
        assertTrue(
            "seeded stale socket must be preserved",
            File(harness.filesDir, "workspaces/ws-2/.tmux.sock").exists()
        )
        assertEquals(0, report.failures)
    }
}
