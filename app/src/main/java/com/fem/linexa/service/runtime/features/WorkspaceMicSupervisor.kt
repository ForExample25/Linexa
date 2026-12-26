package com.fem.linexa.service.runtime.features

import com.fem.linexa.core.logging.Logger
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Guest-side provisioner + host capture pump for the `mic` workspace feature:
 * audio captured by Android's microphone is written into the workspace's
 * capture FIFO so guest programs (ALSA `arecord`, PulseAudio clients, browsers)
 * can record from it.
 *
 * **Independent of audio output.** This supervisor has no reference to
 * [AudioSink], [WorkspaceAudioSupervisor], or the playback FIFO. Enabling or
 * disabling microphone never starts/stops playback, and the two features share
 * only the marker-aware guest ALSA config writer in [AudioBridgeProvisioner]
 * and [MicBridgeProvisioner] (whose rewrite logic preserves the other
 * direction's FIFO).
 *
 * **Privacy and permission gating.**
 * - The persisted `mic` toggle is off by default in every profile; enabling it
 *   requires an explicit user action and a runtime `RECORD_AUDIO` grant.
 * - [reconcileMic] checks [AudioCapture.availability] without opening the
 *   microphone. A missing permission returns [MicFeatureState.PermissionDenied]
 *   and performs no guest changes; a device without microphone hardware returns
 *   [MicFeatureState.Unsupported].
 * - The microphone is opened only while a guest program is reading the FIFO,
 *   and is released as soon as that reader closes (or the feature is disabled /
 *   the session stops). No recording is persisted on the host.
 *
 * **Ordering.** The capture pump is started before guest routing is installed:
 * the pump blocks opening the FIFO for writing until a guest reader appears,
 * while ALSA's `infile` blocks opening for reading until the host writer exists
 * — the two rendezvous once a guest program records. The pump never blocks the
 * guest caller: if Android refuses a capture stream after the reader opened, the
 * host closes the write end so the guest observes EOF/failure instead of
 * hanging.
 *
 * **Fail-open.** Errors are converted into [MicFeatureState]; nothing throws
 * except [CancellationException].
 */
class WorkspaceMicSupervisor(
    private val host: GuestFeatureHost,
    private val capture: AudioCapture,
    private val scope: CoroutineScope,
    private val sinkFor: (String) -> MicSink,
    private val reopenDelayMillis: Long = DEFAULT_REOPEN_DELAY_MS
) {

    private class Pump(
        val job: Job,
        val sink: AtomicReference<MicSink?>,
        val activeCapture: AtomicReference<AudioCaptureStream?>
    )

    private val pumps = mutableMapOf<String, Pump>()
    private val stateLock = Any()

    /** Converge [workspaceId]'s microphone bridge to [enabled]. */
    suspend fun reconcileMic(
        workspaceId: String,
        enabled: Boolean
    ): MicFeatureState = try {
        if (!enabled) disable(workspaceId) else enable(workspaceId)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Logger.e(TAG, "Mic reconcile failed for $workspaceId (enabled=$enabled)", e)
        MicFeatureState.Failed(e.message ?: "Unknown error")
    }

    private suspend fun enable(workspaceId: String): MicFeatureState {
        if (!host.hasActiveSession(workspaceId)) {
            return MicFeatureState.Unavailable
        }

        when (capture.availability()) {
            CaptureAvailability.PERMISSION_DENIED -> {
                Logger.w(TAG, "$workspaceId: microphone permission not granted — mic bridge not installed")
                return MicFeatureState.PermissionDenied
            }
            CaptureAvailability.UNSUPPORTED -> {
                Logger.w(TAG, "$workspaceId: no microphone input available — mic bridge not installed")
                return MicFeatureState.Unsupported
            }
            CaptureAvailability.AVAILABLE -> Unit
        }

        val prepare = host.execCommand(workspaceId, MicBridgeProvisioner.prepareCommand())
        if (prepare.exitCode != 0) {
            val detail = prepare.error.ifBlank { prepare.output }.trim().take(DETAIL_CHARS)
            Logger.e(TAG, "mic FIFO creation failed for $workspaceId (rc=${prepare.exitCode}): $detail")
            return MicFeatureState.Failed("Could not create the microphone channel: $detail")
        }

        // Start the writer pump before installing guest routing (see class KDoc).
        startPump(workspaceId)

        val mechanisms = mutableListOf<String>()

        val alsaInstalled = runCatching {
            host.execCommand(workspaceId, MicBridgeProvisioner.installAlsaCommand())
            val verify = host.execCommand(workspaceId, MicBridgeProvisioner.verifyAlsaCommand())
            MicBridgeProvisioner.probeSucceeded(verify.output, MicBridgeProvisioner.ALSA_OK)
        }.getOrElse {
            Logger.w(TAG, "$workspaceId: ALSA mic config failed: ${it.message}")
            false
        }
        if (alsaInstalled) mechanisms += MECHANISM_ALSA

        val pulseWired = runCatching {
            val probe = host.execCommand(workspaceId, MicBridgeProvisioner.PACTL_PROBE_COMMAND)
            if (!MicBridgeProvisioner.probeSucceeded(probe.output, MicBridgeProvisioner.PULSE_OK)) {
                false
            } else {
                host.execCommand(workspaceId, MicBridgeProvisioner.PACTL_LOAD_SOURCE_COMMAND).exitCode == 0
            }
        }.getOrElse {
            Logger.w(TAG, "$workspaceId: PulseAudio source not wired: ${it.message}")
            false
        }
        if (pulseWired) mechanisms += MECHANISM_PULSE

        if (mechanisms.isEmpty()) {
            // A user-written /etc/asound.conf was left alone and no pulse server
            // is running: the FIFO and pump exist, but nothing in the guest can
            // reach them. Report Conflict rather than claiming Active.
            Logger.w(TAG, "$workspaceId: mic bridge is up but the guest has its own audio configuration")
            return MicFeatureState.Conflict
        }

        Logger.i(TAG, "Microphone bridge enabled for $workspaceId (${mechanisms.joinToString()})")
        return MicFeatureState.Active(mechanisms)
    }

    private suspend fun disable(workspaceId: String): MicFeatureState {
        stopPump(workspaceId)
        if (host.hasActiveSession(workspaceId)) {
            host.execCommand(workspaceId, MicBridgeProvisioner.uninstallCommand())
        }
        Logger.i(TAG, "Microphone bridge disabled for $workspaceId (routing removed)")
        return MicFeatureState.Disabled
    }

    /**
     * Stop the host pump when the session stops, without running guest commands
     * (the guest may already be gone). No captured audio is stored on disk; the
     * only state to release is the pump, the open capture stream, and any
     * blocked FIFO-open.
     */
    fun releaseHostState(workspaceId: String) {
        stopPump(workspaceId)
    }

    private fun stopPump(workspaceId: String) {
        val pump = synchronized(stateLock) { pumps.remove(workspaceId) } ?: return
        pump.job.cancel()
        // Closing the capture stream interrupts a blocked AudioRecord.read.
        runCatching { pump.activeCapture.get()?.close() }
        releaseBlockedOpen(pump)
    }

    private fun releaseBlockedOpen(pump: Pump) {
        scope.launch(Dispatchers.IO) {
            var attempts = 0
            while (!pump.job.isCompleted && attempts++ < UNBLOCK_ATTEMPTS) {
                runCatching { pump.sink.get()?.unblock() }
                delay(UNBLOCK_RETRY_MS)
            }
        }
    }

    private fun startPump(workspaceId: String) {
        synchronized(stateLock) {
            val existing = pumps[workspaceId]
            if (existing != null && existing.job.isActive) return
            val sinkRef = AtomicReference<MicSink?>()
            val captureRef = AtomicReference<AudioCaptureStream?>()
            val job = scope.launch(Dispatchers.IO) {
                Logger.i(TAG, "Microphone pump started for $workspaceId")
                val sink = try {
                    sinkFor(workspaceId)
                } catch (e: Exception) {
                    Logger.w(TAG, "$workspaceId: could not resolve the mic sink: ${e.message}")
                    return@launch
                }
                sinkRef.set(sink)
                val buffer = ByteArray(MicBridgeProvisioner.READ_BUFFER_BYTES)
                while (currentCoroutineContext().isActive) {
                    // Blocks until a guest program opens the capture FIFO for
                    // reading (ALSA infile / pulse pipe source).
                    val output = try {
                        sink.open()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Logger.d(TAG, "$workspaceId: mic sink open failed: ${e.message}")
                        null
                    }
                    if (output == null) {
                        delay(reopenDelayMillis)
                        continue
                    }
                    if (!currentCoroutineContext().isActive) {
                        runCatching { output.close() }
                        break
                    }
                    val captureStream = try {
                        capture.open()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Logger.w(TAG, "$workspaceId: microphone open failed: ${e.message}")
                        null
                    }
                    if (captureStream == null) {
                        // Close the writer so the guest reader sees EOF instead
                        // of hanging forever on a stream nothing feeds.
                        Logger.w(TAG, "$workspaceId: microphone unavailable for this reader — closing writer")
                        runCatching { output.close() }
                        delay(reopenDelayMillis)
                        continue
                    }
                    captureRef.set(captureStream)
                    try {
                        pumpUntilClosed(captureStream, output, buffer)
                    } finally {
                        captureRef.compareAndSet(captureStream, null)
                        runCatching { captureStream.close() }
                        runCatching { output.close() }
                    }
                }
            }
            pumps[workspaceId] = Pump(job, sinkRef, captureRef)
        }
    }

    /**
     * Copy captured PCM into the guest FIFO until the reader closes (write
     * throws) or capture ends/fails. The write is blocking, so a slow guest
     * reader naturally backpressures the capture loop; the device's AudioRecord
     * buffer absorbs scheduling jitter.
     */
    private fun pumpUntilClosed(
        captureStream: AudioCaptureStream,
        output: OutputStream,
        buffer: ByteArray
    ) {
        while (true) {
            val read = try {
                captureStream.read(buffer, 0, buffer.size)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Logger.d(TAG, "microphone read ended: ${e.message}")
                return
            }
            if (read <= 0) return
            try {
                output.write(buffer, 0, read)
            } catch (e: Exception) {
                Logger.d(TAG, "mic FIFO write ended (reader closed?): ${e.message}")
                return
            }
        }
    }

    /** 0 or 1 live pumps; visible for tests to assert single-reader ownership. */
    internal fun activePumpCount(workspaceId: String): Int =
        synchronized(stateLock) { pumps[workspaceId]?.job?.takeIf { it.isActive } }?.let { 1 } ?: 0

    private companion object {
        const val TAG = "MicSupervisor"
        const val DETAIL_CHARS = 300
        const val DEFAULT_REOPEN_DELAY_MS = 500L
        const val UNBLOCK_ATTEMPTS = 50
        const val UNBLOCK_RETRY_MS = 20L
        const val MECHANISM_ALSA = "ALSA"
        const val MECHANISM_PULSE = "PulseAudio"
    }
}

/** Observable condition of the workspace Microphone feature. */
sealed interface MicFeatureState {

    /** Toggle off: no capture FIFO writer, no guest routing. */
    data object Disabled : MicFeatureState

    /** Toggle on but no live workspace session yet. */
    data object Unavailable : MicFeatureState

    /** Android has not granted `RECORD_AUDIO` (or it was revoked). No guest work done. */
    data object PermissionDenied : MicFeatureState

    /** No usable microphone input on this device/build. */
    data object Unsupported : MicFeatureState

    /**
     * The workspace has its own ALSA configuration (never overwritten) and no
     * running PulseAudio server, so nothing in the guest routes from the bridge.
     */
    data object Conflict : MicFeatureState

    /** Microphone bridged; [mechanisms] lists what was actually wired. */
    data class Active(val mechanisms: List<String> = emptyList()) : MicFeatureState

    /** Enabling failed; [reason] is user-facing. */
    data class Failed(val reason: String) : MicFeatureState
}
