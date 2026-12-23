package com.fem.linexa.service.runtime

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * the process-wide visibility signal that backs off the spool watchers
 * and gates the clipboard read.
 *
 * The counting rule matters: a configuration change starts the replacement
 * activity before the old one stops, so START/STOP is not a toggle — only the
 * last stop means background.
 */
class HostForegroundStateTest {

    @Test
    fun startsVisibleBecauseTheProcessMayObserveAFirstFrameBeforeAnyCallback() {
        assertTrue(HostForegroundState().isForeground.value)
    }

    @Test
    fun aReplacementActivityStartsBeforeTheOldOneStopsAndTheAppStaysVisible() {
        val state = HostForegroundState()
        state.onActivityStarted() // MainActivity at process start
        state.onActivityStarted() // rotation: replacement is STARTED first
        state.onActivityStopped() // old activity stops

        assertTrue("one activity is still started", state.isForeground.value)

        state.onActivityStopped()
        assertFalse("the last one stopped: the app is backgrounded", state.isForeground.value)
    }

    @Test
    fun returningToAForegroundScreenTurnsItBackOn() {
        val state = HostForegroundState()
        state.onActivityStarted()
        state.onActivityStopped()
        assertFalse(state.isForeground.value)

        state.onActivityStarted()

        assertTrue(state.isForeground.value)
    }

    @Test
    fun anUnbalancedExtraStopCannotDriveTheCounterNegative() {
        val state = HostForegroundState()
        state.onActivityStopped()
        state.onActivityStarted()

        assertTrue(
            "a stray stop must not leave a later start in a half-background state",
            state.isForeground.value
        )

        state.onActivityStopped()
        assertFalse(state.isForeground.value)
    }
}
