package com.fem.linexa.service.installer

import com.fem.linexa.service.runtime.WorkspaceFileManager
import com.fem.linexa.test.support.FakeAppPendingMarkerStore
import com.fem.linexa.ui.screens.workspace.AppInstallTracker
import com.fem.linexa.ui.screens.workspace.AppState
import com.fem.linexa.ui.screens.workspace.AppStates
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.mockito.Mockito

/**
 * startup reconciliation and the full interruption lifecycle.
 *
 * The coordinator writes a marker before the guest command; a process death
 * skips its `finally` clear; the next start reports the marker as interrupted;
 * the launcher maps it to [AppState.Interrupted]; the authoritative probe then
 * clears it and the measured state wins. These tests run that sequence against
 * the real [AppInstallRecoveryManager] and the in-memory marker store.
 */
class AppInstallRecoveryManagerTest {

    private val fileManager = Mockito.mock(WorkspaceFileManager::class.java)
    private val coordinator = Mockito.mock(AppInstallCoordinator::class.java)
    private val markers = FakeAppPendingMarkerStore()
    private val recovery = AppInstallRecoveryManager(fileManager, markers, coordinator)

    private fun marker(
        appId: String = "builtin:python",
        since: Long = 100L
    ) = PendingAppOperation(appId, PendingOperation.INSTALL, since)

    @Test
    fun `no workspaces is a no-op`() = runBlocking {
        Mockito.`when`(fileManager.listWorkspaceIds()).thenReturn(emptyList())

        assertEquals(0, recovery.reconcileAll { _, _ -> false })
    }

    @Test
    fun `a marker without a live job is reported and left for the probe`() = runBlocking {
        Mockito.`when`(fileManager.listWorkspaceIds()).thenReturn(listOf(WORKSPACE))
        val interrupted = marker()
        markers.seed(WORKSPACE, mapOf(interrupted.appId to interrupted))

        assertEquals(1, recovery.reconcileAll { _, _ -> false })
        assertEquals(
            "the probe, not reconciliation, clears the marker",
            mapOf(interrupted.appId to interrupted),
            markers.snapshot(WORKSPACE)
        )
    }

    @Test
    fun `a live job suppresses the interrupted report`() = runBlocking {
        Mockito.`when`(fileManager.listWorkspaceIds()).thenReturn(listOf(WORKSPACE))
        val live = marker()
        markers.seed(WORKSPACE, mapOf(live.appId to live))

        assertEquals(0, recovery.reconcileAll { _, _ -> true })
    }

    @Test
    fun `process death to interrupted to probe to cleared`() = runBlocking {
        Mockito.`when`(fileManager.listWorkspaceIds()).thenReturn(listOf(WORKSPACE))

        // 1. The coordinator starts a job and writes the durable marker.
        val started = marker(since = 100L)
        markers.put(WORKSPACE, started)

        // 2. The process dies: no terminal result, no clear.

        // 3. Startup reconciliation finds the abandoned operation.
        assertEquals(1, recovery.reconcileAll { _, _ -> false })

        // 4. The launcher maps the marker to Interrupted, not Unknown.
        assertEquals(
            AppState.Interrupted,
            AppStates.map(
                installed = AppInstallTracker.InstalledState.UNKNOWN,
                pending = markers.snapshot(WORKSPACE)[started.appId]
            )
        )

        // 5. The authoritative probe completes and clears the marker.
        markers.clear(WORKSPACE, listOf(started.appId), beforeEpochMs = 200L)
        assertEquals(
            AppState.Installed,
            AppStates.map(
                installed = AppInstallTracker.InstalledState.INSTALLED,
                pending = markers.snapshot(WORKSPACE)[started.appId]
            )
        )

        // 6. Nothing stale remains for the next start.
        assertEquals(0, recovery.reconcileAll { _, _ -> false })
    }

    @Test
    fun `a probe timestamp protects a job that started while the probe ran`() = runBlocking {
        val newer = marker(since = 300L)
        markers.put(WORKSPACE, newer)

        markers.clear(WORKSPACE, listOf(newer.appId), beforeEpochMs = 200L)

        assertEquals(
            mapOf(newer.appId to newer),
            markers.snapshot(WORKSPACE)
        )
    }

    private companion object {
        const val WORKSPACE = "ws-1"
    }
}
