package com.fem.linexa.ui

import com.fem.linexa.data.resource.ProcessSignals
import com.fem.linexa.domain.resource.CpuTopology
import com.fem.linexa.domain.resource.ResourceMonitor
import com.fem.linexa.domain.resource.WorkspaceProcessSample
import com.fem.linexa.domain.resource.WorkspaceResourceSample
import com.fem.linexa.domain.resource.WorkspaceSnapshot
import com.fem.linexa.service.runtime.WorkspaceFileManager
import com.fem.linexa.ui.components.WorkspacePerformanceViewModel
import com.fem.linexa.ui.misc.WorkspaceProcessSampler
import com.fem.linexa.ui.screens.terminal.SessionTaskManagerViewModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.mockito.Mockito

/**
 *  / CC-04 at the ViewModel boundary: the performance panel and the
 * session task manager both observe pid 42 through the SAME sampler stream, so
 * their two screens cause one `/proc` walk per interval, not two.
 *
 * The monitor returns a snapshot whose process pid is the read number, which
 * makes both the read count and the last value visible in each ViewModel's
 * state. Both ViewModels keep their own collection job; only the underlying
 * read is shared.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class WorkspacePollingSharingTest {

    private class CountingMonitor : ResourceMonitor {
        var reads = 0

        override suspend fun sample(pid: Int): WorkspaceResourceSample =
            WorkspaceResourceSample.unavailable(cpuCores = 1)

        override suspend fun processes(pid: Int): List<WorkspaceProcessSample> = emptyList()

        override suspend fun snapshot(rootPids: Collection<Int>): WorkspaceSnapshot {
            reads++
            return WorkspaceSnapshot(
                processes = listOf(
                    WorkspaceProcessSample(
                        pid = 100 + reads,
                        name = "sh",
                        stateChar = 'S',
                        cpuPercentOfDevice = 10f,
                        memKb = 100L,
                        memoryIsProportional = true
                    )
                ),
                topology = CpuTopology.fallback(configuredCores = 4),
                readable = true,
                deviceTotalKb = 1_000L
            )
        }

        override fun forget(pid: Int) = Unit
    }

    private class RecordingProcessSignals : ProcessSignals {
        override fun terminate(pid: Int): Boolean = true
    }

    private val dispatcher = StandardTestDispatcher()

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun twoConsumersOfOnePidShareTheReadAndStopAfterTheGrace() {
        Dispatchers.setMain(dispatcher)
        val monitor = CountingMonitor()
        val sampler = WorkspaceProcessSampler(
            resourceMonitor = monitor,
            scope = CoroutineScope(dispatcher)
        )
        val performance = WorkspacePerformanceViewModel(
            sampler = sampler,
            resourceMonitor = monitor,
            fileManager = Mockito.mock(WorkspaceFileManager::class.java)
        )
        val taskManager = SessionTaskManagerViewModel(
            sampler = sampler,
            processSignals = RecordingProcessSignals()
        )

        performance.start("ws-1", 42)
        taskManager.start(rootPid = 42)
        dispatcher.scheduler.advanceTimeBy(4_100)

        assertEquals(
            "two ViewModels of one pid must produce one read per tick",
            3,
            monitor.reads
        )
        assertNotNull("the performance panel must receive an aggregate", performance.state.value.sample)
        assertEquals(1, performance.state.value.sample?.processCount)
        assertEquals(listOf(103), taskManager.state.value.processes.map { it.pid })
        assertEquals(false, taskManager.state.value.loading)

        performance.pause()
        taskManager.stop()
        dispatcher.scheduler.advanceTimeBy(10_000)
        val afterGrace = monitor.reads
        dispatcher.scheduler.advanceTimeBy(30_000)
        assertEquals("no read may survive the shared grace", afterGrace, monitor.reads)
    }
}
