package com.fem.linexa.service.runtime.features

import com.fem.linexa.domain.runtime.CommandResult
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM contract for [WorkspaceMicSupervisor]: independent capture bridge,
 * permission/hardware gating, FIFO/guest safety, and single-owner pump.
 */
class WorkspaceMicSupervisorTest {

    private val ws = "ws-1"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @After
    fun tearDown() {
        scope.cancel()
    }

    private fun supervisor(
        guest: RecordingGuestFeatureHost = alsaOnly(),
        capture: RecordingAudioCapture = RecordingAudioCapture(),
        sink: MicSink = RecordingMicSink(),
        delayMs: Long = 10L
    ) = WorkspaceMicSupervisor(
        host = guest,
        capture = capture,
        scope = scope,
        sinkFor = { sink },
        reopenDelayMillis = delayMs
    )

    private fun alsaOnly() = RecordingGuestFeatureHost().apply {
        responses[MicBridgeProvisioner.ALSA_OK] =
            CommandResult(0, "${MicBridgeProvisioner.ALSA_OK}\n", "")
        responses["pactl info"] = CommandResult(1, "", "")
    }

    private fun bothMechanisms() = RecordingGuestFeatureHost().apply {
        responses[MicBridgeProvisioner.ALSA_OK] =
            CommandResult(0, "${MicBridgeProvisioner.ALSA_OK}\n", "")
        responses["pactl info"] =
            CommandResult(0, "${MicBridgeProvisioner.PULSE_OK}\n", "")
    }

    private fun await(what: String, timeoutMs: Long = 2_000L, predicate: () -> Boolean) {
        val deadlineNanos = System.nanoTime() + timeoutMs * 1_000_000L
        while (System.nanoTime() < deadlineNanos) {
            if (predicate()) return
            Thread.sleep(5)
        }
        throw AssertionError("timed out waiting for: $what")
    }

    // ── enable / disable ──

    @Test
    fun enablingCreatesTheFifoStartsThePumpAndWiresAlsa() = runBlocking {
        val guest = alsaOnly()
        val sink = RecordingMicSink()
        val state = supervisor(guest = guest, sink = sink).reconcileMic(ws, enabled = true)

        assertEquals(listOf("ALSA"), (state as MicFeatureState.Active).mechanisms)
        assertTrue(guest.execCalls.first() == MicBridgeProvisioner.prepareCommand())
        assertTrue(guest.execCalls.contains(MicBridgeProvisioner.installAlsaCommand()))
        assertTrue(guest.execCalls.contains(MicBridgeProvisioner.verifyAlsaCommand()))
        assertFalse(guest.execCalls.contains(MicBridgeProvisioner.PACTL_LOAD_SOURCE_COMMAND))
        await("pump waits on the FIFO") { sink.openCount.get() >= 1 }
    }

    @Test
    fun enablingReportsBothMechanismsWhenPulseIsAlreadyRunning() = runBlocking {
        val guest = bothMechanisms()
        val state = supervisor(guest).reconcileMic(ws, enabled = true)

        assertEquals(listOf("ALSA", "PulseAudio"), (state as MicFeatureState.Active).mechanisms)
        assertTrue(guest.execCalls.contains(MicBridgeProvisioner.PACTL_LOAD_SOURCE_COMMAND))
    }

    @Test
    fun aGuestWithoutPulseGetsAlsaOnlyAndNoPulseLoad() = runBlocking {
        val guest = alsaOnly()
        val state = supervisor(guest).reconcileMic(ws, enabled = true)

        assertEquals(listOf("ALSA"), (state as MicFeatureState.Active).mechanisms)
        assertTrue(guest.execCalls.contains(MicBridgeProvisioner.PACTL_PROBE_COMMAND))
        assertFalse(guest.execCalls.contains(MicBridgeProvisioner.PACTL_LOAD_SOURCE_COMMAND))
    }

    @Test
    fun enablingWithoutALiveSessionIsUnavailableAndRunsNothing() = runBlocking {
        val guest = RecordingGuestFeatureHost(sessionAlive = false)
        val state = supervisor(guest).reconcileMic(ws, enabled = true)

        assertEquals(MicFeatureState.Unavailable, state)
        assertTrue(guest.execCalls.isEmpty())
    }

    @Test
    fun permissionDeniedIsReportedWithoutTouchingTheGuestOrMicrophone() = runBlocking {
        val guest = alsaOnly()
        val capture = RecordingAudioCapture(availability = CaptureAvailability.PERMISSION_DENIED)
        val supervisor = supervisor(guest = guest, capture = capture)

        val state = supervisor.reconcileMic(ws, enabled = true)

        assertEquals(MicFeatureState.PermissionDenied, state)
        assertTrue("no guest command may run without permission: ${guest.execCalls}", guest.execCalls.isEmpty())
        assertEquals(0, capture.openCount.get())
        assertEquals(0, supervisor.activePumpCount(ws))
    }

    @Test
    fun unsupportedDeviceIsReportedWithoutTouchingTheGuest() = runBlocking {
        val guest = alsaOnly()
        val capture = RecordingAudioCapture(availability = CaptureAvailability.UNSUPPORTED)
        val state = supervisor(guest = guest, capture = capture).reconcileMic(ws, enabled = true)

        assertEquals(MicFeatureState.Unsupported, state)
        assertTrue(guest.execCalls.isEmpty())
        assertEquals(0, capture.openCount.get())
    }

    @Test
    fun failedFifoCreationFailsLoudlyAndInstallsNothing() = runBlocking {
        val guest = alsaOnly().apply {
            responses["mkfifo"] = CommandResult(1, "", "mkfifo: Operation not permitted")
        }
        val capture = RecordingAudioCapture()
        val supervisor = supervisor(guest = guest, capture = capture)

        val state = supervisor.reconcileMic(ws, enabled = true)

        assertTrue("expected Failed, was $state", state is MicFeatureState.Failed)
        assertTrue((state as MicFeatureState.Failed).reason.contains("not permitted"))
        assertFalse(guest.execCalls.contains(MicBridgeProvisioner.installAlsaCommand()))
        assertEquals(0, supervisor.activePumpCount(ws))
        assertEquals(0, capture.openCount.get())
    }

    @Test
    fun userAlsaConfigWithoutPulseIsConflictNotSuccess() = runBlocking {
        val guest = RecordingGuestFeatureHost().apply {
            responses[MicBridgeProvisioner.ALSA_OK] = CommandResult(1, "", "")
            responses["pactl info"] = CommandResult(1, "", "")
        }
        val state = supervisor(guest).reconcileMic(ws, enabled = true)

        assertEquals(MicFeatureState.Conflict, state)
        assertFalse(guest.execCalls.contains(MicBridgeProvisioner.PACTL_LOAD_SOURCE_COMMAND))
    }

    @Test
    fun userAlsaConfigPlusRunningPulseStillWorksThroughPulse() = runBlocking {
        val guest = RecordingGuestFeatureHost().apply {
            responses[MicBridgeProvisioner.ALSA_OK] = CommandResult(1, "", "")
            responses["pactl info"] =
                CommandResult(0, "${MicBridgeProvisioner.PULSE_OK}\n", "")
        }
        val state = supervisor(guest).reconcileMic(ws, enabled = true)

        assertEquals(listOf("PulseAudio"), (state as MicFeatureState.Active).mechanisms)
    }

    @Test
    fun throwingGuestBecomesFailedNotAnEscapingException() = runBlocking {
        val guest = alsaOnly().apply { execThrows = IllegalStateException("proot host died") }
        val state = supervisor(guest).reconcileMic(ws, enabled = true)

        assertTrue("expected Failed, was $state", state is MicFeatureState.Failed)
    }

    @Test
    fun disablingRemovesGuestRoutingAndStopsThePump() = runBlocking {
        val guest = alsaOnly()
        val supervisor = supervisor(guest)

        supervisor.reconcileMic(ws, enabled = true)
        await("pump to start") { supervisor.activePumpCount(ws) == 1 }

        val state = supervisor.reconcileMic(ws, enabled = false)

        assertEquals(MicFeatureState.Disabled, state)
        assertTrue(guest.execCalls.contains(MicBridgeProvisioner.uninstallCommand()))
        assertEquals(0, supervisor.activePumpCount(ws))
    }

    @Test
    fun disablingIsIdempotentAndDeadGuestGetsNoCommand() = runBlocking {
        val live = alsaOnly()
        val supervisor = supervisor(live)
        assertEquals(MicFeatureState.Disabled, supervisor.reconcileMic(ws, enabled = false))
        assertEquals(MicFeatureState.Disabled, supervisor.reconcileMic(ws, enabled = false))

        val dead = RecordingGuestFeatureHost(sessionAlive = false)
        supervisor(dead).reconcileMic(ws, enabled = false)
        assertTrue(dead.execCalls.isEmpty())
    }

    @Test
    fun enablingTwiceKeepsOnePumpPerWorkspace() = runBlocking {
        val guest = alsaOnly()
        val capture = RecordingAudioCapture()
        val sink = RecordingMicSink()
        val supervisor = supervisor(guest = guest, capture = capture, sink = sink)

        supervisor.reconcileMic(ws, enabled = true)
        supervisor.reconcileMic(ws, enabled = true)
        await("pump waiting on FIFO") { sink.openCount.get() >= 1 }

        assertEquals(1, supervisor.activePumpCount(ws))
        // Two enables must not double the capture pump.
        assertTrue(sink.openCount.get() >= 1)
    }

    // ── capture pump lifecycle ──

    @Test
    fun microphoneIsNotOpenedUntilAGuestReaderOpensTheFifo() = runBlocking {
        val guest = alsaOnly()
        val capture = RecordingAudioCapture()
        val sink = BlockingMicSink()
        val supervisor = supervisor(guest = guest, capture = capture, sink = sink)

        val state = supervisor.reconcileMic(ws, enabled = true)
        assertTrue(state is MicFeatureState.Active)
        assertTrue("pump must wait on FIFO open", sink.openEntered.await(2, TimeUnit.SECONDS))
        // The pump is parked in sink.open(); AudioRecord must not be opened yet.
        assertEquals(0, capture.openCount.get())
    }

    @Test
    fun releaseHostStateUnblocksAFifoOpenAndStopsThePump() = runBlocking {
        val capture = RecordingAudioCapture()
        val sink = BlockingMicSink()
        val supervisor = supervisor(guest = alsaOnly(), capture = capture, sink = sink)
        supervisor.reconcileMic(ws, enabled = true)
        assertTrue(sink.openEntered.await(2, TimeUnit.SECONDS))

        supervisor.releaseHostState(ws)

        assertTrue("unblock must be signalled", sink.unblocked.await(2, TimeUnit.SECONDS))
        assertTrue("blocked FIFO open must return", sink.openReturned.await(2, TimeUnit.SECONDS))
        await("pump job finished") { supervisor.activePumpCount(ws) == 0 }
        assertEquals(0, capture.openCount.get())
    }

    @Test
    fun capturedPcmIsWrittenToTheGuestFifoAndStreamsAreClosed() = runBlocking {
        val pcm = ByteArray(32) { (it + 1).toByte() }
        val captureStream = RecordingCaptureStream(listOf(pcm))
        val capture = RecordingAudioCapture().enqueue(captureStream)
        val output = RecordingOutputStream()
        val sink = RecordingMicSink().enqueue(output)
        val supervisor = supervisor(capture = capture, sink = sink)

        val state = supervisor.reconcileMic(ws, enabled = true)
        assertTrue(state is MicFeatureState.Active)

        await("PCM reaches the FIFO") {
            output.snapshot().contentEquals(pcm) && output.closed.get()
        }
        assertTrue(captureStream.closed.get())
        assertEquals(1, capture.openCount.get())
    }

    @Test
    fun captureIsReopenedForEachGuestReaderAndClosedWhenReaderLeaves() = runBlocking {
        val first = RecordingCaptureStream(listOf(ByteArray(8) { 1 }))
        val second = RecordingCaptureStream(listOf(ByteArray(8) { 2 }))
        val capture = RecordingAudioCapture().enqueue(first, second)
        val out1 = RecordingOutputStream()
        val out2 = RecordingOutputStream()
        val sink = RecordingMicSink().enqueue(out1, out2)
        val supervisor = supervisor(capture = capture, sink = sink)

        supervisor.reconcileMic(ws, enabled = true)
        await("both readers served") {
            out1.closed.get() && out2.closed.get() && capture.openCount.get() == 2
        }
        assertTrue(first.closed.get())
        assertTrue(second.closed.get())
        assertTrue(out1.writeCount.get() >= 1 && out2.writeCount.get() >= 1)
    }

    @Test
    fun ifAndroidRefusesCaptureTheWriterIsClosedSoTheGuestSeesEof() = runBlocking {
        // Permission/hardware were available at enable, but the device refuses
        // AudioRecord when the guest actually records. The reader must get EOF
        // rather than hang forever.
        val capture = RecordingAudioCapture() // open() returns null
        val output = RecordingOutputStream()
        val sink = RecordingMicSink().enqueue(output)
        val supervisor = supervisor(capture = capture, sink = sink)

        val state = supervisor.reconcileMic(ws, enabled = true)
        assertTrue(state is MicFeatureState.Active)

        await("writer closed after refused capture") {
            capture.openCount.get() >= 1 && output.closed.get()
        }
        assertEquals(0, output.writeCount.get())
    }

    @Test
    fun aClosedReaderEndsCaptureAndReleasesTheMicrophone() = runBlocking {
        val stream = LatchedCaptureStream(ByteArray(16) { 7 })
        val capture = RecordingAudioCapture().enqueue(stream)
        val output = RecordingOutputStream(failWrites = true)
        val sink = RecordingMicSink().enqueue(output)
        val supervisor = supervisor(capture = capture, sink = sink)

        supervisor.reconcileMic(ws, enabled = true)

        await("capture stream closed on write failure") {
            capture.openCount.get() >= 1 && stream.closed.get() && output.closed.get()
        }
        // Still enabled: only this reader session ended; the bridge remains
        // installed for the next guest program.
        assertEquals(1, supervisor.activePumpCount(ws))
    }

    @Test
    fun releasingHostStateClosesALiveCaptureStream() = runBlocking {
        val stream = LatchedCaptureStream(ByteArray(16) { 3 })
        val capture = RecordingAudioCapture().enqueue(stream)
        val output = RecordingOutputStream()
        val sink = RecordingMicSink().enqueue(output)
        val supervisor = supervisor(capture = capture, sink = sink)

        supervisor.reconcileMic(ws, enabled = true)
        await("first chunk written") { output.writeCount.get() >= 1 }

        supervisor.releaseHostState(ws)

        await("capture stream and writer closed") {
            stream.closed.get() && output.closed.get() && supervisor.activePumpCount(ws) == 0
        }
    }
}
