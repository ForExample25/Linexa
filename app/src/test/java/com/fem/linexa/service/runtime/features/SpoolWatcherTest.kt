package com.fem.linexa.service.runtime.features

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * [SpoolWatcher] is the one loop behind the notification and clipboard
 * spools. These tests pin the four properties that used to be copied into each
 * supervisor: exactly one loop per key, the configured cadence, the background
 * backoff (with an immediate wake on return), and survival of a throwing tick.
 *
 * The virtual clock makes the cadence assertions exact — no wall-clock sleeps,
 * so a slow CI machine cannot turn "three ticks" into four.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SpoolWatcherTest {

    private fun TestScope.newWatcher(
        foreground: MutableStateFlow<Boolean> = MutableStateFlow(true),
        intervalMillis: Long = 1_000L,
        backgroundIntervalMillis: Long = 5_000L
    ): SpoolWatcher = SpoolWatcher(
        scope = backgroundScope,
        intervalMillis = intervalMillis,
        backgroundIntervalMillis = backgroundIntervalMillis,
        foreground = foreground,
        dispatcher = StandardTestDispatcher(testScheduler)
    )

    @Test
    fun oneTickRunsImmediatelyThenOncePerConfiguredInterval() = runTest {
        val watcher = newWatcher(intervalMillis = 1_000L)
        var ticks = 0
        watcher.watch("clipboard:ws-1") { ticks++ }

        runCurrent()
        assertEquals("the first tick must not wait one period", 1, ticks)

        advanceTimeBy(999L)
        runCurrent()
        assertEquals("no tick before the interval elapses", 1, ticks)

        advanceTimeBy(1L)
        runCurrent()
        assertEquals(2, ticks)

        advanceTimeBy(3_000L)
        runCurrent()
        assertEquals("three more periods means three more ticks", 5, ticks)
    }

    @Test
    fun theIntervalIsConfigurablePerWatcher() = runTest {
        val watcher = newWatcher(intervalMillis = 250L, backgroundIntervalMillis = 250L)
        var ticks = 0
        watcher.watch("notifications:ws-1") { ticks++ }

        runCurrent()
        advanceTimeBy(1_000L)
        runCurrent()

        assertEquals("250 ms periods over one second", 5, ticks)
    }

    @Test
    fun watchingTheSameKeyTwiceKeepsOneLoop() = runTest {
        val watcher = newWatcher()
        var first = 0
        var replacement = 0
        watcher.watch("clipboard:ws-1") { first++ }
        watcher.watch("clipboard:ws-1") { replacement++ }

        runCurrent()
        advanceTimeBy(2_000L)
        runCurrent()

        assertEquals("the second call must not replace the running loop", 3, first)
        assertEquals("the replacement lambda must never run", 0, replacement)
        assertEquals(1, watcher.activeWatcherCount("clipboard:ws-1"))
    }

    @Test
    fun keysAreIndependentAndStoppingOneLeavesTheOtherRunning() = runTest {
        val watcher = newWatcher()
        var clipboard = 0
        var notifications = 0
        watcher.watch("clipboard:ws-1") { clipboard++ }
        watcher.watch("notifications:ws-1") { notifications++ }

        runCurrent()
        assertEquals(1, clipboard)
        assertEquals(1, notifications)

        watcher.stop("clipboard:ws-1")
        assertEquals(0, watcher.activeWatcherCount("clipboard:ws-1"))
        assertEquals(1, watcher.activeWatcherCount("notifications:ws-1"))

        advanceTimeBy(3_000L)
        runCurrent()
        assertEquals("a stopped key must never tick again", 1, clipboard)
        assertEquals(4, notifications)
    }

    @Test
    fun aBackgroundedAppPollsAtTheBackoffIntervalAndWakesImmediatelyOnReturn() = runTest {
        val foreground = MutableStateFlow(false)
        val watcher = newWatcher(foreground = foreground, intervalMillis = 1_000L, backgroundIntervalMillis = 5_000L)
        var ticks = 0
        watcher.watch("notifications:ws-1") { ticks++ }

        runCurrent()
        assertEquals("the first tick still runs immediately", 1, ticks)

        advanceTimeBy(4_999L)
        runCurrent()
        assertEquals("background must not use the foreground interval", 1, ticks)

        advanceTimeBy(1L)
        runCurrent()
        assertEquals("one tick per background interval", 2, ticks)

        // Returning to a Linexa screen wakes the loop instead of waiting out
        // another five seconds — the clipboard mirror depends on this.
        foreground.value = true
        runCurrent()
        assertEquals("a foreground transition must tick immediately", 3, ticks)

        advanceTimeBy(1_000L)
        runCurrent()
        assertEquals("and then resume the foreground cadence", 4, ticks)
    }

    @Test
    fun aThrowingTickIsLoggedAndTheLoopSurvives() = runTest {
        val watcher = newWatcher()
        var calls = 0
        watcher.watch("clipboard:ws-1") {
            calls++
            if (calls == 1) error("one bad drain must not disable the feature")
        }

        runCurrent()
        assertEquals(1, calls)

        advanceTimeBy(2_000L)
        runCurrent()
        assertEquals("the second and third ticks still run", 3, calls)
        assertEquals(1, watcher.activeWatcherCount("clipboard:ws-1"))
    }

    @Test
    fun stopIsIdempotentAndAllowsARestart() = runTest {
        val watcher = newWatcher()
        var ticks = 0
        watcher.watch("clipboard:ws-1") { ticks++ }

        runCurrent()
        watcher.stop("clipboard:ws-1")
        watcher.stop("clipboard:ws-1")

        advanceTimeBy(5_000L)
        runCurrent()
        assertEquals(1, ticks)

        watcher.watch("clipboard:ws-1") { ticks++ }
        runCurrent()
        assertEquals("a re-enable starts a fresh loop", 2, ticks)
    }

    @Test
    fun aZeroIntervalIsRejected() = runTest {
        try {
            newWatcher(intervalMillis = 0L)
            throw AssertionError("a zero interval would spin the poll loop")
        } catch (expected: IllegalArgumentException) {
            assertEquals(true, expected.message?.contains("intervalMillis") == true)
        }
    }

    @Test
    fun aBackgroundIntervalShorterThanTheForegroundOneIsRejected() = runTest {
        try {
            newWatcher(intervalMillis = 1_000L, backgroundIntervalMillis = 500L)
            throw AssertionError("background must be a backoff, not a speed-up")
        } catch (expected: IllegalArgumentException) {
            assertEquals(true, expected.message?.contains("backgroundIntervalMillis") == true)
        }
    }
}
