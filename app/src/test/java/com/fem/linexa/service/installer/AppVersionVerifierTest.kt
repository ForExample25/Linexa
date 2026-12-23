package com.fem.linexa.service.installer

import com.fem.linexa.domain.launcher.LauncherApp
import com.fem.linexa.domain.runtime.CommandExecutor
import com.fem.linexa.domain.runtime.CommandResult
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * the executable-based version verifier, tested without a guest.
 *
 * The fake answers exactly the two commands the verifier is allowed to send;
 * anything else is a test bug. These tests pin the contract that a version is
 * reported only when it was actually measured, and that every failure mode has
 * a distinct, actionable verdict instead of a generic success/failure.
 */
class AppVersionVerifierTest {

    private fun app(executables: List<String> = listOf("claude")) = LauncherApp(
        id = "builtin:claude-code",
        name = "Claude Code",
        description = null,
        iconKey = "terminal",
        category = "AI Agents",
        launchCommand = "claude",
        installCommand = "npm install -g @anthropic-ai/claude-code",
        removeCommand = "npm uninstall -g @anthropic-ai/claude-code",
        verificationPackages = emptyList(),
        verificationExecutables = executables,
        launchAsRoot = false,
        updateCommand = "npm install -g @anthropic-ai/claude-code@latest"
    )

    @Test
    fun `a version banner is measured through the two safe commands`() = runBlocking {
        val executor = FakeExecutor(versionResult = CommandResult(0, "2.0.36 (Claude Code)"))
        val measurement = AppVersionVerifier().measure(executor, WS, app())

        assertEquals(
            AppVersionVerifier.Measurement.Measured(
                executable = "claude",
                version = AppPrerequisites.Version(2, 0, 36),
                output = "2.0.36 (Claude Code)"
            ),
            measurement
        )
        assertEquals(
            listOf("command -v claude >/dev/null 2>&1", "claude --version 2>&1"),
            executor.commands
        )
    }

    @Test
    fun `no executable means no guest work`() = runBlocking {
        val executor = FakeExecutor()
        val measurement = AppVersionVerifier().measure(executor, WS, app(executables = emptyList()))

        assertEquals(AppVersionVerifier.Measurement.NoExecutable, measurement)
        assertTrue("nothing may run without an executable", executor.commands.isEmpty())
    }

    @Test
    fun `an unsafe executable is never interpolated`() = runBlocking {
        val executor = FakeExecutor()
        val measurement = AppVersionVerifier().measure(
            executor,
            WS,
            app(executables = listOf("claude; rm -rf /"))
        )

        assertEquals(AppVersionVerifier.Measurement.NoExecutable, measurement)
        assertTrue("an unsafe token must never reach the guest", executor.commands.isEmpty())
    }

    @Test
    fun `a missing executable is reported before the version command`() = runBlocking {
        val executor = FakeExecutor(presence = false)
        val measurement = AppVersionVerifier().measure(executor, WS, app())

        assertEquals(
            AppVersionVerifier.Measurement.ExecutableMissing("claude"),
            measurement
        )
        assertEquals(
            "the version command must not run for a missing executable",
            listOf("command -v claude >/dev/null 2>&1"),
            executor.commands
        )
    }

    @Test
    fun `a failing version command is a command failure`() = runBlocking {
        val executor = FakeExecutor(versionResult = CommandResult(127, "not found"))
        val measurement = AppVersionVerifier().measure(executor, WS, app())

        assertEquals(
            AppVersionVerifier.Measurement.CommandFailed("claude", 127),
            measurement
        )
    }

    @Test
    fun `output without a dotted version is unparseable`() = runBlocking {
        val executor = FakeExecutor(versionResult = CommandResult(0, "Claude Code"))
        val measurement = AppVersionVerifier().measure(executor, WS, app())

        assertEquals(
            AppVersionVerifier.Measurement.Unparseable("claude", "Claude Code"),
            measurement
        )
    }

    @Test
    fun `stderr is consulted when stdout is empty`() = runBlocking {
        val executor = FakeExecutor(versionResult = CommandResult(0, "", "v3.1.4"))
        val measurement = AppVersionVerifier().measure(executor, WS, app())

        assertEquals(
            AppVersionVerifier.Measurement.Measured(
                executable = "claude",
                version = AppPrerequisites.Version(3, 1, 4),
                output = "v3.1.4"
            ),
            measurement
        )
    }

    @Test
    fun `a thrown probe is a probe error, not a pass`() = runBlocking {
        val executor = FakeExecutor(failOn = "command -v")
        val measurement = AppVersionVerifier().measure(executor, WS, app())

        assertEquals(
            AppVersionVerifier.Measurement.ProbeError("claude", "guest bridge unavailable"),
            measurement
        )
    }

    @Test
    fun `a measured version at or above the minimum verifies`() {
        assertEquals(
            AppVersionVerifier.Verdict.Verified(AppPrerequisites.Version(2, 0, 36)),
            AppVersionRules.verdict(
                "Claude Code",
                measured(AppPrerequisites.Version(2, 0, 36)),
                minimum = AppPrerequisites.Version(2, 0)
            )
        )
    }

    @Test
    fun `a measured version below the minimum fails with both versions`() {
        val verdict = AppVersionRules.verdict(
            "Claude Code",
            measured(AppPrerequisites.Version(1, 9, 0)),
            minimum = AppPrerequisites.Version(2, 0)
        )
        val failed = verdict as AppVersionVerifier.Verdict.Failed
        assertTrue("must name the measured version: ${failed.message}", failed.message.contains("1.9"))
        assertTrue("must name the required version: ${failed.message}", failed.message.contains("2"))
    }

    @Test
    fun `an unmeasurable version never verifies even without a minimum`() {
        val failed = AppVersionRules.verdict(
            "Claude Code",
            AppVersionVerifier.Measurement.Unparseable("claude", "Claude Code"),
            minimum = null
        ) as AppVersionVerifier.Verdict.Failed
        assertTrue(
            "must explain the unparseable banner: ${failed.message}",
            failed.message.contains("no recognisable version")
        )
    }

    @Test
    fun `probe commands reject unsafe tokens`() {
        assertEquals("claude --version 2>&1", AppVersionProbes.versionCommand("claude"))
        assertEquals(
            "command -v claude >/dev/null 2>&1",
            AppVersionProbes.presenceCommand("claude")
        )
        assertEquals(null, AppVersionProbes.versionCommand("claude; reboot"))
        assertEquals(null, AppVersionProbes.presenceCommand("$(reboot)"))
    }

    private fun measured(version: AppPrerequisites.Version) =
        AppVersionVerifier.Measurement.Measured("claude", version, version.toString())

    private class FakeExecutor(
        private val presence: Boolean = true,
        private val versionResult: CommandResult = CommandResult(0, "2.0.36 (Claude Code)"),
        private val failOn: String? = null
    ) : CommandExecutor {
        val commands = mutableListOf<String>()

        override suspend fun execCommand(workspaceId: String, command: String): CommandResult {
            commands += command
            if (failOn != null && command.contains(failOn)) {
                throw IllegalStateException("guest bridge unavailable")
            }
            return when {
                command.startsWith("command -v ") -> CommandResult(if (presence) 0 else 1, "")
                command.endsWith(" --version 2>&1") -> versionResult
                else -> error("unexpected command: $command")
            }
        }

        override suspend fun execCommandStreaming(
            workspaceId: String,
            command: String,
            timeoutSeconds: Long,
            onLine: (String) -> Unit
        ): CommandResult = error("streaming is not part of version measurement")
    }

    private companion object {
        const val WS = "ws-version-test"
    }
}
