package com.fem.linexa.ui.components

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * the shared activation rule and its effect edge detector.
 *
 * These are plain JVM tests: the Compose wrappers only read the lifecycle and
 * feed [ScreenEffectRunner], and the two rules they delegate to are here. That
 * keeps the activation contract verifiable on every host, including this
 * aarch64 device where Robolectric's Conscrypt native is unavailable.
 */
class ScreenActiveRuleTest {

    @Test
    fun startedAndVisibleActivatesTheScreen() {
        assertTrue(screenIsActive(lifecycleStarted = true, visible = true))
    }

    @Test
    fun stoppedDeactivatesTheScreen() {
        assertFalse(screenIsActive(lifecycleStarted = false, visible = true))
    }

    @Test
    fun aComposedButCoveredDestinationIsNotActive() {
        // Navigation-Compose moves a covered entry to CREATED while it is still
        // composed (retained with saveState). The lifecycle half must win.
        assertFalse(screenIsActive(lifecycleStarted = false, visible = true))
    }

    @Test
    fun anInactiveSegmentDoesNotExecuteUiOnlyWork() {
        // A segment can be STARTED (its entry is current) and still invisible:
        // the 220 ms AnimatedContent outgoing body, or the workspace body under
        // the terminal overlay.
        assertFalse(screenIsActive(lifecycleStarted = true, visible = false))
    }

    @Test
    fun repeatedTransitionsDoNotCreateDuplicateJobs() {
        var starts = 0
        var stops = 0
        val runner = ScreenEffectRunner()

        runner.update(active = true, onStart = { starts++ }, onStop = { stops++ })
        assertEquals(1, starts)
        assertEquals(0, stops)

        // A recomposition/effect re-run that leaves the screen active must not
        // start a second collector or poller.
        runner.update(active = true, onStart = { starts++ }, onStop = { stops++ })
        assertEquals(1, starts)
        assertEquals(0, stops)

        runner.update(active = false, onStart = { starts++ }, onStop = { stops++ })
        assertEquals(1, starts)
        assertEquals(1, stops)

        // A repeated inactive update is also a no-op.
        runner.update(active = false, onStart = { starts++ }, onStop = { stops++ })
        assertEquals(1, stops)

        runner.update(active = true, onStart = { starts++ }, onStop = { stops++ })
        assertEquals(2, starts)
        assertEquals(1, stops)
    }

    @Test
    fun leavingTheCompositionStopsActiveWorkOnce() {
        var starts = 0
        var stops = 0
        val runner = ScreenEffectRunner()

        runner.update(active = true, onStart = { starts++ }, onStop = { stops++ })
        runner.dispose { stops++ }
        runner.dispose { stops++ }

        assertEquals(1, starts)
        assertEquals("dispose must stop an active screen exactly once", 1, stops)
        assertFalse(runner.isRunning)
    }

    @Test
    fun disposingAnInactiveScreenDoesNotStopAnything() {
        var stops = 0
        val runner = ScreenEffectRunner()

        runner.update(active = false, onStart = {}, onStop = { stops++ })
        runner.dispose { stops++ }

        assertEquals(0, stops)
    }
}
