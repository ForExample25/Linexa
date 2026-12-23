package com.fem.linexa.core.perf

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProgressPersistThrottleTest {

    @Test
    fun `first call and phase changes always persist`() {
        var now = 1_000L
        val throttle = ProgressPersistThrottle(minIntervalMs = 250L, nowMs = { now })

        assertTrue(throttle.shouldPersist(Phase.DOWNLOADING))
        now += 10
        assertFalse("same phase inside the window is throttled", throttle.shouldPersist(Phase.DOWNLOADING))
        assertTrue("a new phase always persists", throttle.shouldPersist(Phase.EXTRACTING))
        assertTrue("force bypasses the window", throttle.shouldPersist(Phase.EXTRACTING, force = true))
    }

    @Test
    fun `same phase persists again once the interval elapses`() {
        var now = 1_000L
        val throttle = ProgressPersistThrottle(minIntervalMs = 250L, nowMs = { now })

        assertTrue(throttle.shouldPersist(Phase.DOWNLOADING))
        now += 249
        assertFalse(throttle.shouldPersist(Phase.DOWNLOADING))
        now += 1
        assertTrue(throttle.shouldPersist(Phase.DOWNLOADING))
    }

    private enum class Phase { DOWNLOADING, EXTRACTING }
}
