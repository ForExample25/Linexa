package com.fem.linexa.ui.misc

import com.fem.linexa.domain.resource.CpuTopology
import com.fem.linexa.domain.resource.ResourceMonitor
import com.fem.linexa.domain.resource.WorkspaceProcessSample
import com.fem.linexa.domain.resource.WorkspaceResourceSample
import com.fem.linexa.domain.resource.WorkspaceSnapshot
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 *  / CC-04 — one `/proc` read per interval, shared by every consumer of
 * the same root set, and no reads after the last consumer plus the grace.
 *
 * The monitor is a deterministic fake: every snapshot contains a process whose
 * pid is the read number, so a collected sequence proves how many reads
 * happened and that every consumer saw the same emission.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class WorkspaceProcessSamplerTest {

    private class CountingMonitor : ResourceMonitor {
        var reads = 0
        val requestedRoots = mutableListOf<Set<Int>>()

        override suspend fun sample(pid: Int): WorkspaceResourceSample =
            WorkspaceResourceSample.unavailable(cpuCores = 1)

        override suspend fun processes(pid: Int): List<WorkspaceProcessSample> = emptyList()

        override suspend fun snapshot(rootPids: Collection<Int>): WorkspaceSnapshot {
            reads++
            requestedRoots += rootPids.toSet()
            return WorkspaceSnapshot(
                processes = listOf(
                    WorkspaceProcessSample(
                        pid = reads,
                        name = "sh",
                        stateChar = 'S',
                        cpuPercentOfDevice = null,
                        memKb = null
                    )
                ),
                topology = CpuTopology.fallback(),
                readable = true
            )
        }

        override fun forget(pid: Int) = Unit
    }

    private fun sampler(
        monitor: ResourceMonitor,
        scope: kotlinx.coroutines.CoroutineScope,
        intervalMs: Long = ProcessPolling.INTERVAL_MS,
        maxStreams: Int = WorkspaceProcessSampler.DEFAULT_MAX_STREAMS
    ) = WorkspaceProcessSampler(monitor, scope, intervalMs, maxStreams)

    @Test
    fun `two consumers of one root set share one read per interval`() = runTest {
        val monitor = CountingMonitor()
        val sampler = sampler(monitor, backgroundScope)
        val stream = sampler.snapshots(listOf(42))
        val seenA = mutableListOf<Int?>()
        val seenB = mutableListOf<Int?>()

        val jobA = backgroundScope.launch { stream.collect { seenA += it?.processes?.single()?.pid } }
        val jobB = backgroundScope.launch { stream.collect { seenB += it?.processes?.single()?.pid } }
        runCurrent()
        assertEquals("one shared read at subscription time", 1, monitor.reads)

        advanceTimeBy(2_100)
        runCurrent()
        assertEquals("two consumers must not double the /proc walk", 2, monitor.reads)

        advanceTimeBy(2_000)
        runCurrent()
        assertEquals(3, monitor.reads)
        assertEquals(
            "both consumers observe the same series",
            seenA,
            seenB
        )
        assertEquals(listOf(null, 1, 2, 3), seenA)

        jobA.cancel()
        jobB.cancel()
    }

    @Test
    fun `reads stop after the last consumer leaves and the grace elapses`() = runTest {
        val monitor = CountingMonitor()
        val sampler = sampler(monitor, backgroundScope)
        val stream = sampler.snapshots(listOf(7))
        val job = backgroundScope.launch { stream.collect {} }
        runCurrent()
        advanceTimeBy(2_100)
        runCurrent()
        assertEquals(2, monitor.reads)

        job.cancel()
        // WhileSubscribed(5_000): an in-flight delay may still complete, so
        // reads at 4 s and 6 s happen before the sharing coroutine stops at
        // 7.1 s. Nothing may happen after that.
        advanceTimeBy(10_000)
        runCurrent()
        assertEquals("grace ticks are bounded", 4, monitor.reads)

        advanceTimeBy(60_000)
        runCurrent()
        assertEquals("no read may survive the grace period", 4, monitor.reads)
    }

    @Test
    fun `the same root set in any order returns the same stream`() = runTest {
        val sampler = sampler(CountingMonitor(), backgroundScope)
        val first = sampler.snapshots(listOf(2, 1, 2))
        val second = sampler.snapshots(setOf(1, 2))

        assertSame(first, second)
        assertEquals(1, sampler.registeredStreamCount())
    }

    @Test
    fun `empty roots answer unavailable without touching proc`() = runTest {
        val monitor = CountingMonitor()
        val sampler = sampler(monitor, backgroundScope)
        val empty = sampler.snapshots(emptyList())

        assertNotNull(empty.value)
        assertFalse(empty.value!!.readable)
        advanceTimeBy(10_000)
        runCurrent()
        assertEquals(0, monitor.reads)
    }

    @Test
    fun `different root sets are independent queries`() = runTest {
        val monitor = CountingMonitor()
        val sampler = sampler(monitor, backgroundScope)
        val first = sampler.snapshots(listOf(1))
        val second = sampler.snapshots(listOf(2))

        val jobA = backgroundScope.launch { first.collect {} }
        val jobB = backgroundScope.launch { second.collect {} }
        runCurrent()
        assertEquals("one read per distinct query", 2, monitor.reads)
        assertEquals(setOf(setOf(1), setOf(2)), monitor.requestedRoots.toSet())

        advanceTimeBy(2_100)
        runCurrent()
        assertEquals(4, monitor.reads)
        jobA.cancel()
        jobB.cancel()
    }

    @Test
    fun `the stream registry is bounded`() = runTest {
        val sampler = sampler(CountingMonitor(), backgroundScope, maxStreams = 2)
        sampler.snapshots(listOf(1))
        sampler.snapshots(listOf(2))
        sampler.snapshots(listOf(3))

        assertTrue(
            "session pid churn must not grow the registry without bound",
            sampler.registeredStreamCount() <= 2
        )
    }

    @Test
    fun `non-positive intervals and capacities are rejected`() {
        val monitor = CountingMonitor()
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined)
        assertThrows(IllegalArgumentException::class.java) {
            WorkspaceProcessSampler(monitor, scope, intervalMs = 0L)
        }
        assertThrows(IllegalArgumentException::class.java) {
            WorkspaceProcessSampler(monitor, scope, maxStreams = 0)
        }
    }
}
