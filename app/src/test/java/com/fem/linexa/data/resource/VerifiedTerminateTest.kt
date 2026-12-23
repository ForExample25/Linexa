package com.fem.linexa.data.resource

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VerifiedTerminateTest {

    private val signalled = mutableListOf<Int>()
    private val signals = object : ProcessSignals {
        override fun terminate(pid: Int): Boolean = signalled.add(pid)
    }

    private fun procFs(startTime: Long = 500L, uid: Int = 10_000) = object : ProcFsReader {
        override fun listPids(): List<Int> = listOf(42)

        override fun readText(pid: Int, name: String): String? = when (name) {
            // Fields 3..22 of /proc/<pid>/stat; field 22 is the start time.
            "stat" -> "$pid (sh) S 1 $pid $pid 0 -1 0 0 0 0 0 0 0 0 0 20 0 1 0 $startTime 0 0"
            "status" -> "Name:\tsh\nUid:\t$uid\t$uid\t$uid\t$uid\n"
            else -> null
        }

        override fun selfPid(): Int = 7

        override fun selfUid(): Int = 10_000
    }

    @Test
    fun `the same process is signalled`() {
        assertTrue(signals.terminateIfSameProcess(procFs(), 42, 500L))
        assertEquals(listOf(42), signalled)
    }

    @Test
    fun `a recycled pid, foreign uid, unknown identity or own pid is not`() {
        assertFalse(signals.terminateIfSameProcess(procFs(startTime = 501L), 42, 500L))
        assertFalse(signals.terminateIfSameProcess(procFs(uid = 0), 42, 500L))
        assertFalse(signals.terminateIfSameProcess(procFs(), 42, 0L))
        assertFalse(signals.terminateIfSameProcess(procFs(), 7, 500L))
        assertTrue(signalled.isEmpty())
    }
}
