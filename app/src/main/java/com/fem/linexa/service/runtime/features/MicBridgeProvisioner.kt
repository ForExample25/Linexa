package com.fem.linexa.service.runtime.features

/**
 * Pure (JVM-testable) guest-side logic for the **Microphone** workspace feature
 * ([com.fem.linexa.data.WorkspaceContent] id `"mic"`).
 *
 * The capture bridge is deliberately independent from the playback bridge:
 * [AudioBridgeProvisioner] and [WorkspaceAudioSupervisor] never touch a
 * microphone, and [WorkspaceMicSupervisor] never starts a playback pump.
 * Enabling or disabling either feature leaves the other's FIFO, PulseAudio
 * module and PCM path alone.
 *
 * Transport mirrors the audio-output bridge: captured PCM is written by the
 * host into a FIFO inside the workspace rootfs at
 * [AudioBridgeProvisioner.MIC_SOURCE_GUEST_PATH]. No socket or port is opened,
 * so no other app on the device can connect to the microphone path.
 *
 * Guest routing:
 * - ALSA uses the `file` plugin's capture support (`infile STR`, i.e. a
 *   "virtual microphone"), wrapped in `plug` for rate/channel conversion, and
 *   shares `/etc/asound.conf` with audio output through a marker-aware
 *   writer/remover. A user-written `/etc/asound.conf` is never overwritten.
 * - PulseAudio, when a server is *already running*, gets a `module-pipe-source`
 *   loaded and made the default source. Nothing is auto-installed.
 *
 * Format on the wire is the same s16le/48000/stereo format as audio output.
 * [com.fem.linexa.service.runtime.features.AndroidAudioCapture] captures mono
 * from `AudioRecord` and duplicates it to stereo so mono-only microphone hardware
 * still produces the pinned wire format.
 */
object MicBridgeProvisioner {

    /** The workspace feature id this provisioner consumes (`WorkspaceContent`). */
    const val FEATURE_MIC = "mic"

    /** Guest-visible FIFO the host writes captured PCM into. */
    const val SOURCE_GUEST_PATH = AudioBridgeProvisioner.MIC_SOURCE_GUEST_PATH

    /** The same FIFO as the host resolves it, relative to the rootfs root. */
    const val SOURCE_RELATIVE_PATH = AudioBridgeProvisioner.MIC_SOURCE_RELATIVE_PATH

    /** Guest ALSA config path shared with audio output. */
    const val ASOUND_CONF_GUEST_PATH = AudioBridgeProvisioner.ASOUND_CONF_GUEST_PATH

    /** Pinned wire format, shared with the playback bridge. */
    const val SAMPLE_RATE_HZ = AudioBridgeProvisioner.SAMPLE_RATE_HZ
    const val CHANNEL_COUNT = AudioBridgeProvisioner.CHANNEL_COUNT
    const val BYTES_PER_SAMPLE = AudioBridgeProvisioner.BYTES_PER_SAMPLE

    /** Bytes read from Android capture per pass (~21 ms at the pinned format). */
    const val READ_BUFFER_BYTES = AudioBridgeProvisioner.READ_BUFFER_BYTES

    /** PulseAudio source name, so our module can be found and unloaded by name. */
    const val PULSE_SOURCE_NAME = "linexa_mic"

    /** Probe token printed by [verifyAlsaCommand]. */
    const val ALSA_OK = AudioBridgeProvisioner.ALSA_OK

    /** Probe token printed by [PACTL_PROBE_COMMAND]. */
    const val PULSE_OK = AudioBridgeProvisioner.PULSE_OK

    /**
     * Creates the bridge directory and the capture FIFO. The host pump opens
     * the write end (blocking until a guest reader appears); guest programs open
     * the read end through ALSA/Pulse. Idempotent, and a regular file at the
     * path is replaced because it would silently accumulate or serve stale data.
     */
    fun prepareCommand(
        fifo: String = SOURCE_GUEST_PATH,
        dir: String = AudioBridgeProvisioner.BRIDGE_GUEST_DIR
    ): String =
        "mkdir -p $dir && { [ -p $fifo ] || { rm -f $fifo && mkfifo $fifo; }; } && chmod 0666 $fifo"

    /**
     * Installs/refreshes the shared bridge ALSA config. The same script as
     * audio output chooses playback, capture, or asym based on which FIFOs
     * exist, and leaves a user-written config untouched.
     */
    fun installAlsaCommand(path: String = ASOUND_CONF_GUEST_PATH): String =
        AudioBridgeProvisioner.installAlsaCommand(path)

    /**
     * Verifies the shared config is ours **and** actually routes capture from
     * our FIFO. The audio-output check alone would pass on an old playback-only
     * config, so this additionally looks for the `infile` line.
     */
    fun verifyAlsaCommand(
        path: String = ASOUND_CONF_GUEST_PATH,
        fifo: String = SOURCE_GUEST_PATH
    ): String =
        "grep -q '${AudioBridgeProvisioner.MARKER}' $path 2>/dev/null && " +
            "grep -q 'infile \"$fifo\"' $path 2>/dev/null && echo $ALSA_OK"

    /** Probes for a running PulseAudio server without installing anything. */
    val PACTL_PROBE_COMMAND: String = AudioBridgeProvisioner.PACTL_PROBE_COMMAND

    /**
     * Loads a pipe source into the running PulseAudio server and makes it the
     * default source, idempotently. `pactl` rather than editing default.pa:
     * the guest's own audio configuration is never modified.
     */
    val PACTL_LOAD_SOURCE_COMMAND: String =
        "if pactl list short sources 2>/dev/null | grep -q '$PULSE_SOURCE_NAME'; then exit 0; fi; " +
            "pactl load-module module-pipe-source " +
            "file=$SOURCE_GUEST_PATH " +
            "source_name=$PULSE_SOURCE_NAME " +
            "rate=$SAMPLE_RATE_HZ " +
            "channels=$CHANNEL_COUNT " +
            "format=${AudioBridgeProvisioner.PULSE_FORMAT} && " +
            "pactl set-default-source $PULSE_SOURCE_NAME"

    /**
     * Unloads only our own pipe source module (identified by module name and
     * `source_name=linexa_mic`), never an unrelated module the user loaded.
     * Idempotent and safe when pulse/pactl is absent.
     */
    /**
     * Must not `exit` the shell: [uninstallCommand] appends FIFO and ALSA
     * cleanup after this command, and an early exit would skip all of it.
     */
    val PACTL_UNLOAD_SOURCE_COMMAND: String =
        "if command -v pactl >/dev/null 2>&1; then " +
            "pactl list short modules 2>/dev/null | while read -r id name args; do " +
            "if [ \"\$name\" = \"module-pipe-source\" ] && " +
            "printf '%s' \"\$args\" | grep -q 'source_name=$PULSE_SOURCE_NAME'; then " +
            "pactl unload-module \"\$id\"; fi; done; fi; true"

    /**
     * Removes the microphone bridge: unloads our pulse source, removes the
     * capture FIFO, and then either rewrites the shared ALSA config for audio
     * output (if the output FIFO still exists) or removes it **only when it
     * carries our marker**. A user-written config is never deleted. Idempotent
     * and succeeds on a guest that never had the bridge.
     */
    fun uninstallCommand(
        path: String = ASOUND_CONF_GUEST_PATH,
        fifo: String = SOURCE_GUEST_PATH
    ): String = buildString {
        append(PACTL_UNLOAD_SOURCE_COMMAND)
        append("; rm -f ")
        append(fifo)
        append(" 2>/dev/null; if [ -f ")
        append(path)
        append(" ] && grep -q '")
        append(AudioBridgeProvisioner.MARKER)
        append("' ")
        append(path)
        append(" 2>/dev/null; then if [ -p ")
        append(AudioBridgeProvisioner.SINK_GUEST_PATH)
        append(" ]; then ")
        // Audio output is still enabled: rewrite our shared config for playback.
        append(installAlsaCommand(path))
        append("; else rm -f ")
        append(path)
        append("; fi; fi; exit 0")
    }

    /** Matches a probe output token on its own line (same contract as audio). */
    fun probeSucceeded(output: String, token: String): Boolean =
        AudioBridgeProvisioner.probeSucceeded(output, token)
}
