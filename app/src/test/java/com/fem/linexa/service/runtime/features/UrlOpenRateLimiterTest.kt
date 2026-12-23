package com.fem.linexa.service.runtime.features

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class UrlOpenRateLimiterTest {

    @Test
    fun `a burst is capped per workspace and recovers after the window`() {
        var now = 0L
        val limiter = UrlOpenRateLimiter(maxOpens = 3, windowMillis = 1_000L) { now }

        assertEquals(3, (1..10).count { limiter.tryAcquire("a") })
        assertTrue(limiter.tryAcquire("b"))
        now = 999L
        assertEquals(0, (1..2).count { limiter.tryAcquire("a") })
        now = 1_000L
        assertTrue(limiter.tryAcquire("a"))
    }
}
