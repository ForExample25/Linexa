package com.fem.linexa.service.runtime.features

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure JVM contract for [MicBridgeProvisioner]: paths, FIFO preparation,
 * ALSA capture/combined config, PulseAudio source lifecycle, and the shared
 * `/etc/asound.conf` coordination with audio output.
 */
class MicBridgeProvisionerTest {

    @Test
    fun featureIdMatchesTheShippedToggleAndDefaultsOff() {
        assertEquals("mic", MicBridgeProvisioner.FEATURE_MIC)
        assertTrue(com.fem.linexa.data.WorkspaceContent.builtinFeatureDefaults.containsKey("mic"))
        assertEquals(false, com.fem.linexa.data.WorkspaceContent.builtinFeatureDefaults["mic"])
    }

    @Test
    fun guestAndHostPathsAreTheSameFileInTheAudioBridgeDirectory() {
        assertEquals(
            "/" + MicBridgeProvisioner.SOURCE_RELATIVE_PATH,
            MicBridgeProvisioner.SOURCE_GUEST_PATH
        )
        assertEquals(
            AudioBridgeProvisioner.BRIDGE_GUEST_DIR,
            MicBridgeProvisioner.SOURCE_GUEST_PATH.substringBeforeLast('/')
        )
    }

    @Test
    fun prepareCreatesTheFifoIdempotentlyAndReplacesRegularFiles() {
        val command = MicBridgeProvisioner.prepareCommand()
        assertTrue(command.contains("mkdir -p ${AudioBridgeProvisioner.BRIDGE_GUEST_DIR}"))
        assertTrue(command.contains("mkfifo ${MicBridgeProvisioner.SOURCE_GUEST_PATH}"))
        assertTrue(command.contains("[ -p ${MicBridgeProvisioner.SOURCE_GUEST_PATH} ]"))
        assertTrue(command.contains("rm -f ${MicBridgeProvisioner.SOURCE_GUEST_PATH}"))
        assertTrue(command.contains("chmod 0666"))
    }

    @Test
    fun captureAlsaConfigUsesTheFilePluginInfileVirtualMicrophone() {
        val config = AudioBridgeProvisioner.alsaCaptureConfigScript()
        assertTrue(config.contains("infile \"${MicBridgeProvisioner.SOURCE_GUEST_PATH}\""))
        assertTrue(config.contains("format raw"))
        assertTrue(config.contains("slave.pcm null"))
        assertTrue(config.contains("type plug"))
        assertTrue(config.contains("rate ${MicBridgeProvisioner.SAMPLE_RATE_HZ}"))
        assertTrue(config.contains("channels ${MicBridgeProvisioner.CHANNEL_COUNT}"))
        assertTrue(config.contains(AudioBridgeProvisioner.MARKER))
        // No playback `file` line should be present in the capture-only config.
        assertFalse(config.contains("file \"${AudioBridgeProvisioner.SINK_GUEST_PATH}\""))
    }

    @Test
    fun combinedConfigUsesAsymWithIndependentPlaybackAndCapturePaths() {
        val config = AudioBridgeProvisioner.alsaCombinedConfigScript()
        assertTrue(config.contains("type asym"))
        assertTrue(config.contains("playback.pcm"))
        assertTrue(config.contains("capture.pcm"))
        assertTrue(config.contains("file \"${AudioBridgeProvisioner.SINK_GUEST_PATH}\""))
        assertTrue(config.contains("infile \"${MicBridgeProvisioner.SOURCE_GUEST_PATH}\""))
        assertTrue(config.contains(AudioBridgeProvisioner.MARKER))
    }

    @Test
    fun installScriptSelectsCombinedPlaybackOrCaptureBasedOnExistingFifos() {
        val command = MicBridgeProvisioner.installAlsaCommand()
        // User config guard stays first.
        assertTrue(command.contains("[ -e ${MicBridgeProvisioner.ASOUND_CONF_GUEST_PATH} ]"))
        assertTrue(command.contains("! grep -q '${AudioBridgeProvisioner.MARKER}'"))
        // Both FIFOs -> combined asym.
        val both = command.indexOf("[ -p ${AudioBridgeProvisioner.SINK_GUEST_PATH} ] && [ -p ${MicBridgeProvisioner.SOURCE_GUEST_PATH} ]")
        val bothBody = command.indexOf("type asym")
        val playbackOnly = command.indexOf("elif [ -p ${AudioBridgeProvisioner.SINK_GUEST_PATH} ]")
        val captureOnly = command.indexOf("elif [ -p ${MicBridgeProvisioner.SOURCE_GUEST_PATH} ]")
        assertTrue(both in 0 until bothBody)
        assertTrue(bothBody < playbackOnly)
        assertTrue(playbackOnly < captureOnly)
        // The combined asym block wires capture too, so its `infile` comes
        // before the playback-only branch; the capture-only branch has the
        // final `infile` after its `elif`.
        val captureInfile = "infile \"${MicBridgeProvisioner.SOURCE_GUEST_PATH}\""
        assertTrue(command.indexOf(captureInfile) in both until playbackOnly)
        assertTrue(command.lastIndexOf(captureInfile) > captureOnly)
        assertTrue(command.contains("else rm -f ${MicBridgeProvisioner.ASOUND_CONF_GUEST_PATH}"))
    }

    @Test
    fun installNeverOverwritesAUserWrittenAlsaConfig() {
        val command = MicBridgeProvisioner.installAlsaCommand()
        assertTrue(command.indexOf("exit 0") < command.indexOf("cat > "))
    }

    @Test
    fun verifyRequiresBothOurMarkerAndTheCaptureInfileLine() {
        val command = MicBridgeProvisioner.verifyAlsaCommand()
        assertTrue(command.contains("grep -q '${AudioBridgeProvisioner.MARKER}'"))
        assertTrue(command.contains("infile \"${MicBridgeProvisioner.SOURCE_GUEST_PATH}\""))
        assertTrue(command.contains("echo ${MicBridgeProvisioner.ALSA_OK}"))
        assertTrue(command.contains("&&"))
    }

    @Test
    fun pulseSourceIsLoadedIdempotentlyAndMadeDefault() {
        val command = MicBridgeProvisioner.PACTL_LOAD_SOURCE_COMMAND
        assertTrue(command.contains("pactl list short sources"))
        assertTrue(command.contains("load-module module-pipe-source"))
        assertTrue(command.contains("file=${MicBridgeProvisioner.SOURCE_GUEST_PATH}"))
        assertTrue(command.contains("source_name=${MicBridgeProvisioner.PULSE_SOURCE_NAME}"))
        assertTrue(command.contains("rate=${MicBridgeProvisioner.SAMPLE_RATE_HZ}"))
        assertTrue(command.contains("channels=${MicBridgeProvisioner.CHANNEL_COUNT}"))
        assertTrue(command.contains("format=${AudioBridgeProvisioner.PULSE_FORMAT}"))
        assertTrue(command.contains("set-default-source ${MicBridgeProvisioner.PULSE_SOURCE_NAME}"))
    }

    @Test
    fun pulseUnloadQuotesShellVariablesCorrectlyAndTargetsOnlyOurModule() {
        val command = MicBridgeProvisioner.PACTL_UNLOAD_SOURCE_COMMAND
        // A raw backslash before the quote would pass a literal \" to sh.
        assertFalse("must not emit backslash-escaped quotes", command.contains("\\\""))
        assertTrue(command.contains("if [ \"\$name\" = \"module-pipe-source\" ] &&"))
        assertTrue(command.contains("printf '%s' \"\$args\""))
        assertTrue(command.contains("grep -q 'source_name=${MicBridgeProvisioner.PULSE_SOURCE_NAME}'"))
        assertTrue(command.contains("pactl unload-module \"\$id\""))
        assertTrue(command.contains("if command -v pactl >/dev/null 2>&1; then"))
        // Must not exit the shell: it is prepended to uninstallCommand(), whose
        // FIFO/ALSA cleanup follows it.
        assertFalse(command.contains("exit"))
    }

    @Test
    fun uninstallCleanupStillRunsOnAGuestWithoutPactl() {
        // Regression (device 2026-12-25): the old unload helper ended in
        // `exit 0`, so `sh -c uninstallCommand` returned before removing the
        // FIFO/config on a guest without pactl.
        assertFalse(MicBridgeProvisioner.uninstallCommand().contains("exit 0; rm"))
        val marker = java.io.File.createTempFile("linexa-mic-uninstall", ".fifo")
        try {
            val process = ProcessBuilder(
                "sh",
                "-c",
                MicBridgeProvisioner.PACTL_UNLOAD_SOURCE_COMMAND + "; rm -f '${marker.absolutePath}'; exit 0"
            ).redirectErrorStream(true).start()
            val output = process.inputStream.bufferedReader().readText()
            assertEquals("unexpected shell output: $output", 0, process.waitFor())
            assertFalse("cleanup after the pulse unload must still run", marker.exists())
        } finally {
            marker.delete()
        }
    }

    @Test
    fun pulseCommandsNeverEditTheGuestsPulseConfiguration() {
        listOf(
            MicBridgeProvisioner.PACTL_LOAD_SOURCE_COMMAND,
            MicBridgeProvisioner.PACTL_UNLOAD_SOURCE_COMMAND
        ).forEach { command ->
            assertFalse(command.contains("default.pa"))
            assertFalse(command.contains("/etc/pulse"))
        }
    }

    @Test
    fun uninstallRemovesTheFifoAndPreservesAudioOutputWhenStillEnabled() {
        val command = MicBridgeProvisioner.uninstallCommand()
        assertTrue(command.startsWith(MicBridgeProvisioner.PACTL_UNLOAD_SOURCE_COMMAND))
        assertTrue(command.contains("rm -f ${MicBridgeProvisioner.SOURCE_GUEST_PATH}"))
        assertTrue(command.contains("grep -q '${AudioBridgeProvisioner.MARKER}'"))
        // If the playback FIFO is still there, rewrite the shared config.
        assertTrue(command.contains("if [ -p ${AudioBridgeProvisioner.SINK_GUEST_PATH} ]"))
        assertTrue(command.contains("elif [ -p ${MicBridgeProvisioner.SOURCE_GUEST_PATH} ]"))
        assertTrue(command.trimEnd().endsWith("exit 0"))
    }

    @Test
    fun audioUninstallPreservesCaptureWhenMicrophoneIsStillEnabled() {
        val command = AudioBridgeProvisioner.uninstallCommand()
        assertTrue(command.contains("if [ -p ${MicBridgeProvisioner.SOURCE_GUEST_PATH} ]"))
        assertTrue(command.contains("type asym") || command.contains("infile"))
    }

    @Test
    fun noCommandInstallsPackages() {
        val commands = listOf(
            MicBridgeProvisioner.prepareCommand(),
            MicBridgeProvisioner.installAlsaCommand(),
            MicBridgeProvisioner.verifyAlsaCommand(),
            MicBridgeProvisioner.PACTL_PROBE_COMMAND,
            MicBridgeProvisioner.PACTL_LOAD_SOURCE_COMMAND,
            MicBridgeProvisioner.PACTL_UNLOAD_SOURCE_COMMAND,
            MicBridgeProvisioner.uninstallCommand()
        )
        commands.forEach { command ->
            listOf("apt-get", "apt ", "apk add", "pacman", "dnf install", "zypper").forEach { installer ->
                assertFalse("'$installer' in: $command", command.contains(installer))
            }
        }
    }

    @Test
    fun probeTokensUseTheSameContractAsAudio() {
        assertTrue(MicBridgeProvisioner.probeSucceeded("linexa-alsa-ok\n", MicBridgeProvisioner.ALSA_OK))
        assertTrue(MicBridgeProvisioner.probeSucceeded("linexa-pulse-ok\n", MicBridgeProvisioner.PULSE_OK))
        assertFalse(MicBridgeProvisioner.probeSucceeded("", MicBridgeProvisioner.ALSA_OK))
        assertFalse(MicBridgeProvisioner.probeSucceeded("noise linexa-alsa-ok", MicBridgeProvisioner.ALSA_OK))
    }
}
