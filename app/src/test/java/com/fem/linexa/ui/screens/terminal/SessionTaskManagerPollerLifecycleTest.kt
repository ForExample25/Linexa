package com.fem.linexa.ui.screens.terminal

import com.fem.linexa.data.resource.ProcessSignals
import com.fem.linexa.domain.resource.ResourceMonitor
import com.fem.linexa.domain.resource.WorkspaceProcessSample
import com.fem.linexa.domain.resource.WorkspaceSnapshot
import com.fem.linexa.ui.misc.ProcessPolling
import com.fem.linexa.ui.misc.WorkspaceProcessSampler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.mockito.ArgumentMatchers
import org.mockito.Mockito

/**
 * the `stop`-named poller contract, driven
 * through the test dispatcher ([DeviceInfoPollerLifecycleTest] carries the
 * `pause()`-named variant; the two cover the Part D criteria together).
 *
 * [SessionTaskManagerViewModel] is the cheapest `stop()` poller to drive: its
 * only sampling dependency is the shared [WorkspaceProcessSampler], backed here
 * by a [ResourceMonitor] stubbed as an unreadable `/proc` (a real honest
 * reading — nothing is fabricated, the state ends `unavailable`) so the
 * sampler's reads are exactly countable.
 *
 *  moved the cadence into the sampler. `stop` still cancels the
 * ViewModel's collection immediately, but `WhileSubscribed(5_000)` allows the
 * shared read to finish its grace window (so a fast screen recreation does not
 * throw away the monitor's CPU baseline). The test therefore asserts that no
 * read survives that grace, not that the next tick vanishes instantly.
 *
 * Asserted:
 *  - `start` samples immediately, then every [ProcessPolling.INTERVAL_MS];
 *  - `stop()` ends collection; after the five-second grace no further read
 *    happens, ever;
 *  - a double `start()` does not create two jobs;
 *  - restarting after `stop()` reuses the same shared series, not a second one.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SessionTaskManagerPollerLifecycleTest {

    private class RecordingProcessSignals : ProcessSignals {
        var terminated = mutableListOf<Int>()
        override fun terminate(pid: Int): Boolean {
            terminated += pid
            return true
        }
    }

    private lateinit var dispatcher: TestDispatcher
    private lateinit var monitor: ResourceMonitor
    private lateinit var sampler: WorkspaceProcessSampler
    private lateinit var processSignals: RecordingProcessSignals
    private lateinit var viewModel: SessionTaskManagerViewModel

    /** Counts real sampling passes on the stubbed monitor. */
    private var snapshotCalls = 0

    @Before
    fun setUp() {
        dispatcher = StandardTestDispatcher()
        Dispatchers.setMain(dispatcher)
        snapshotCalls = 0
        monitor = Mockito.mock(ResourceMonitor::class.java)
        sampler = WorkspaceProcessSampler(
            resourceMonitor = monitor,
            scope = CoroutineScope(dispatcher),
            intervalMs = ProcessPolling.INTERVAL_MS
        )
        processSignals = RecordingProcessSignals()
        viewModel = SessionTaskManagerViewModel(sampler, processSignals)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    /** Stub [ResourceMonitor.snapshot] as unreadable `/proc`, counting real passes. */
    private fun givenAnUnreadableProcSnapshot() {
        runBlocking {
            Mockito.`when`(monitor.snapshot(ArgumentMatchers.anyCollection()))
                .thenAnswer {
                    snapshotCalls++
                    WorkspaceSnapshot.unavailable()
                }
        }
    }

    private fun sample(pid: Int) = WorkspaceProcessSample(
        pid = pid,
        name = "sh",
        stateChar = 'S',
        cpuPercentOfDevice = null,
        memKb = null
    )

    @Test
    fun startSamplesImmediatelyThenEveryInterval() {
        givenAnUnreadableProcSnapshot()
        viewModel.start(rootPid = 42)
        dispatcher.scheduler.advanceTimeBy(4_100)
        assertEquals("one series ticks at 0, 2000, 4000", 3, snapshotCalls)
        assertTrue(viewModel.state.value.unavailable)
    }

    @Test
    fun stopEndsCollectionAndNoReadSurvivesTheSharedGrace() {
        givenAnUnreadableProcSnapshot()
        viewModel.start(rootPid = 42)
        dispatcher.scheduler.advanceTimeBy(2_100)
        assertEquals(2, snapshotCalls)

        viewModel.stop()
        // Ticks at 4 s and 6 s may still complete inside the 5 s grace; the
        // sharing coroutine stops at 7.1 s and must never read again.
        dispatcher.scheduler.advanceTimeBy(10_000)
        assertEquals("the grace may finish the in-flight tick only", 4, snapshotCalls)

        dispatcher.scheduler.advanceTimeBy(60_000)
        assertEquals("no read may survive the grace period", 4, snapshotCalls)
    }

    @Test
    fun aPopulatedSnapshotReachesTheState() {
        runBlocking {
            Mockito.`when`(monitor.snapshot(ArgumentMatchers.anyCollection())).thenReturn(
                WorkspaceSnapshot(
                    processes = listOf(sample(7), sample(9)),
                    topology = WorkspaceSnapshot.unavailable().topology,
                    readable = true
                )
            )
        }
        viewModel.start(rootPid = 42)
        dispatcher.scheduler.advanceTimeBy(1_100)
        assertEquals(
            listOf(7, 9),
            viewModel.state.value.processes.map { it.pid }
        )
        assertEquals(false, viewModel.state.value.unavailable)
        assertEquals(false, viewModel.state.value.loading)
    }

    @Test
    fun doubleStartDoesNotCreateTwoPollingJobs() {
        givenAnUnreadableProcSnapshot()
        viewModel.start(rootPid = 42)
        viewModel.start(rootPid = 42)
        // Two series would tick at 0/0, 2000/2000, 4000/4000 → 6 samples.
        // One idempotent series ticks at 0, 2000, 4000 → 3.
        dispatcher.scheduler.advanceTimeBy(4_100)
        assertEquals(3, snapshotCalls)
    }

    @Test
    fun restartingAfterStopReusesOneSharedSeries() {
        givenAnUnreadableProcSnapshot()
        viewModel.start(rootPid = 42)
        dispatcher.scheduler.advanceTimeBy(2_100)
        assertEquals(2, snapshotCalls)

        viewModel.stop()
        viewModel.start(rootPid = 42)
        // The sampler's stream is still inside its grace, so the restart
        // re-attaches to the SAME series: ticks at 4 s and 6 s add two reads.
        // A second series would add its own 2 s/4 s ticks and double this.
        dispatcher.scheduler.advanceTimeBy(4_100)
        assertEquals(4, snapshotCalls)
    }
}
