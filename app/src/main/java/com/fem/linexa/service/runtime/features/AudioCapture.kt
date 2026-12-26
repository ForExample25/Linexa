package com.fem.linexa.service.runtime.features

import java.io.Closeable

/** Whether this device can provide microphone capture right now. */
enum class CaptureAvailability {
    /** Capture may be attempted; [AudioCapture.open] can still fail and return null. */
    AVAILABLE,

    /** The device has microphone hardware but Android has not granted RECORD_AUDIO. */
    PERMISSION_DENIED,

    /** No microphone input is available on this device/build. */
    UNSUPPORTED
}

/**
 * The narrow seam [WorkspaceMicSupervisor] uses to receive PCM from Android's
 * microphone. Separate from [AudioSink] on purpose: playback and capture are
 * independent features and toggles, and the playback sink deliberately exposes
 * no recording API.
 *
 * [availability] is a cheap host-side check that does **not** activate the
 * microphone. [open] is called per guest reader (when a guest program opens the
 * capture FIFO) so the microphone is held only while a workspace is actually
 * recording.
 */
interface AudioCapture {

    /** Current host capability/authorization without opening the microphone. */
    fun availability(): CaptureAvailability

    /**
     * Open a capture stream in the format pinned by [MicBridgeProvisioner]
     * (s16le, 48 kHz, stereo), or null when Android refuses it. Null is a normal
     * outcome and must surface as [MicFeatureState.Unsupported], never a crash.
     */
    fun open(): AudioCaptureStream?
}

/**
 * One live microphone capture stream. Closing it releases the underlying
 * `AudioRecord`; a stream is never reused after [close].
 */
interface AudioCaptureStream : Closeable {

    /**
     * Read up to [length] bytes of s16le PCM from the microphone into [buffer]
     * at [offset]. Blocking by contract; returns the number of bytes read, or a
     * negative value on end-of-stream/fatal error.
     */
    fun read(buffer: ByteArray, offset: Int, length: Int): Int
}
