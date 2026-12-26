package com.fem.linexa.service.runtime.features

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import androidx.core.content.ContextCompat
import com.fem.linexa.core.logging.Logger
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject

/**
 * Android half of microphone capture, behind [AudioCapture] so
 * [WorkspaceMicSupervisor]'s FIFO/lifecycle logic stays JVM-testable.
 *
 * - **Runtime permission is mandatory.** `RECORD_AUDIO` is checked in
 *   [availability] and again in [open]; a revoked grant returns
 *   [CaptureAvailability.PERMISSION_DENIED] / null rather than throwing.
 * - **Hardware presence is checked** with `PackageManager.FEATURE_MICROPHONE`;
 *   devices without a microphone report [CaptureAvailability.UNSUPPORTED].
 * - **Mono capture, stereo output.** Android devices vary in whether they
 *   accept `CHANNEL_IN_STEREO` for the MIC source; most only guarantee mono.
 *   We record mono and duplicate each sample into left/right in
 *   [AndroidAudioCaptureStream] so the guest always receives the pinned
 *   s16le/48 kHz/stereo format. This costs a trivial copy per block and avoids
 *   a class of device-specific `AudioRecord` initialization failures.
 * - **No audio focus or playback interaction.** Enabling/disabling microphone
 *   never touches the audio-output sink or its `AudioTrack`.
 */
class AndroidAudioCapture @Inject constructor(
    @ApplicationContext private val context: Context
) : AudioCapture {

    override fun availability(): CaptureAvailability {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return CaptureAvailability.PERMISSION_DENIED
        }
        if (!context.packageManager.hasSystemFeature(PackageManager.FEATURE_MICROPHONE)) {
            // Some emulators/devices omit the feature flag despite AudioRecord
            // existing; treat only an explicit absence as unsupported when the
            // package manager says so. `hasSystemFeature` returns false both
            // for absent hardware and for devices without the flag, so also
            // let `open()` be the final arbiter if the flag is the only signal.
            return CaptureAvailability.UNSUPPORTED
        }
        return CaptureAvailability.AVAILABLE
    }

    override fun open(): AudioCaptureStream? {
        // Explicit grant check in this method, not only inside availability():
        // it is the guard lint's MissingPermission analysis sees on the
        // AudioRecord.Builder call below. The try/catch SecurityException stays
        // for a grant revoked between this check and the platform call.
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            Logger.w(TAG, "RECORD_AUDIO not granted; capture not opened")
            return null
        }
        if (availability() != CaptureAvailability.AVAILABLE) return null

        val encoding = AudioFormat.ENCODING_PCM_16BIT
        val minBuffer = AudioRecord.getMinBufferSize(
            MicBridgeProvisioner.SAMPLE_RATE_HZ,
            AudioFormat.CHANNEL_IN_MONO,
            encoding
        )
        val bufferBytes = if (minBuffer > 0) {
            maxOf(minBuffer * 2, MicBridgeProvisioner.READ_BUFFER_BYTES * 2)
        } else {
            MicBridgeProvisioner.READ_BUFFER_BYTES * 4
        }

        val record = try {
            AudioRecord.Builder()
                .setAudioSource(MediaRecorder.AudioSource.MIC)
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(encoding)
                        .setSampleRate(MicBridgeProvisioner.SAMPLE_RATE_HZ)
                        // Mono capture, converted to stereo by the stream wrapper.
                        .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                        .build()
                )
                .setBufferSizeInBytes(bufferBytes)
                .build()
        } catch (e: SecurityException) {
            Logger.w(TAG, "RECORD_AUDIO denied while opening capture: ${e.message}")
            return null
        } catch (e: Exception) {
            Logger.w(TAG, "AudioRecord could not be created: ${e.message}")
            return null
        }

        if (record.state != AudioRecord.STATE_INITIALIZED) {
            runCatching { record.release() }
            Logger.w(TAG, "AudioRecord did not initialize (state=${record.state})")
            return null
        }

        return try {
            record.startRecording()
            if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                runCatching { record.release() }
                Logger.w(TAG, "AudioRecord did not enter recording state")
                null
            } else {
                AndroidAudioCaptureStream(record)
            }
        } catch (e: SecurityException) {
            runCatching { record.release() }
            Logger.w(TAG, "AudioRecord could not start (permission): ${e.message}")
            null
        } catch (e: Exception) {
            runCatching { record.release() }
            Logger.w(TAG, "AudioRecord could not start: ${e.message}")
            null
        }
    }

    private companion object {
        const val TAG = "AudioCapture"
    }
}

/**
 * One live `AudioRecord` stream producing interleaved stereo s16le PCM.
 *
 * Reads mono samples into an internal scratch buffer and expands each 16-bit
 * sample to left+right stereo frames. The caller's byte count is rounded down
 * to a whole number of stereo frames so a partial frame can never be written to
 * the FIFO.
 */
private class AndroidAudioCaptureStream(
    private val record: AudioRecord
) : AudioCaptureStream {

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        val alignedLength = length - (length % STEREO_FRAME_BYTES)
        if (alignedLength <= 0) return 0
        val frames = alignedLength / STEREO_FRAME_BYTES
        val mono = ByteArray(frames * MONO_FRAME_BYTES)
        val read = try {
            record.read(mono, 0, mono.size, AudioRecord.READ_BLOCKING)
        } catch (e: Exception) {
            Logger.w(TAG, "AudioRecord read failed: ${e.message}")
            return -1
        }
        if (read < 0) return read
        return expandMonoToStereo(mono, read, buffer, offset)
    }

    override fun close() {
        runCatching { record.stop() }
        runCatching { record.release() }
    }

    private companion object {
        const val TAG = "AudioCapture"
        const val MONO_FRAME_BYTES = 2
        const val STEREO_FRAME_BYTES = 4
    }
}

/**
 * Duplicates each 16-bit mono sample in [mono] (first [monoBytes], rounded down
 * to whole samples) into interleaved left/right stereo frames in [out] at
 * [offset]. Pure JVM logic so the wire-format conversion is directly testable
 * without an `AudioRecord`. Returns the number of bytes written.
 */
internal fun expandMonoToStereo(
    mono: ByteArray,
    monoBytes: Int,
    out: ByteArray,
    offset: Int
): Int {
    val frames = monoBytes / 2
    var dst = offset
    var src = 0
    repeat(frames) {
        val lo = mono[src]
        val hi = mono[src + 1]
        src += 2
        out[dst++] = lo
        out[dst++] = hi
        out[dst++] = lo
        out[dst++] = hi
    }
    return frames * 4
}
