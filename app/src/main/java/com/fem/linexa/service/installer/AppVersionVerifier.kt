package com.fem.linexa.service.installer

import com.fem.linexa.domain.launcher.LauncherApp
import com.fem.linexa.domain.runtime.CommandExecutor
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException

/**
 * measures the REAL version of an installed app by running the app's
 * own executable (`command -v <exe>` + `<exe> --version`).
 *
 * ## Why not the package manager
 *
 * The launcher verifies package-installed apps through the workspace's
 * package provider, but a self-updating tool installed by `npm` (Claude Code)
 * is not a dpkg/apt package. Its own executable is the only authoritative
 * answer to "which version will the user actually run?" — so this verifier
 * asks the executable, never the catalog and never a fabricated number.
 *
 * ## Verdicts, not exit codes
 *
 * [measure] distinguishes every honest failure (no executable declared, the
 * executable is missing, `--version` failed, its output carries no parseable
 * version, the probe itself threw). [AppVersionRules.verdict] turns that
 * measurement plus an optional inclusive minimum into [Verdict.Verified] or
 * [Verdict.Failed] with an actionable message. A successful install/update
 * command is never treated as proof of a version.
 *
 * ## Safety
 *
 * The executable comes from the catalog's launch command via
 * [InstallCommandParser.executablesOf]; it must still pass
 * [AppInstallMeasurements.isSafeExecutable] before it is interpolated into a
 * command. An unsafe token is [Measurement.NoExecutable] — never escaped and
 * never run.
 */
@Singleton
class AppVersionVerifier @Inject constructor() {

    /** One honest outcome of measuring an app's version. */
    sealed interface Measurement {
        /** The executable ran and reported a parseable version. */
        data class Measured(
            val executable: String,
            val version: AppPrerequisites.Version,
            val output: String
        ) : Measurement

        /** The app declares no safe executable, so no version can be measured. */
        data object NoExecutable : Measurement

        /** `command -v` did not resolve the declared executable. */
        data class ExecutableMissing(val executable: String) : Measurement

        /** The executable resolved, but `<exe> --version` exited non-zero. */
        data class CommandFailed(val executable: String, val exitCode: Int) : Measurement

        /** The version command ran, but its output has no recognisable version. */
        data class Unparseable(val executable: String, val output: String) : Measurement

        /** The guest probe threw before it could answer. */
        data class ProbeError(val executable: String, val message: String?) : Measurement
    }

    /** The comparison of one measurement against an optional minimum. */
    sealed interface Verdict {
        data class Verified(val version: AppPrerequisites.Version) : Verdict
        data class Failed(val message: String) : Verdict
    }

    /**
     * Measures [app]'s version in [workspaceId].
     *
     * Two one-shot guest commands run, both built only from a safe executable:
     * `command -v <exe> >/dev/null 2>&1` and `<exe> --version 2>&1`. A missing
     * executable is reported before the version command is attempted, so the
     * failure text can name the real problem.
     */
    suspend fun measure(
        executor: CommandExecutor,
        workspaceId: String,
        app: LauncherApp
    ): Measurement {
        val executable = app.verificationExecutables
            .asSequence()
            .map(String::trim)
            .firstOrNull(AppInstallMeasurements::isSafeExecutable)
            ?: return Measurement.NoExecutable

        val presence = AppVersionProbes.presenceCommand(executable)
            ?: return Measurement.NoExecutable
        val present = try {
            executor.execCommand(workspaceId, presence).exitCode == 0
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return Measurement.ProbeError(executable, e.message)
        }
        if (!present) return Measurement.ExecutableMissing(executable)

        val command = AppVersionProbes.versionCommand(executable)
            ?: return Measurement.NoExecutable
        val result = try {
            executor.execCommand(workspaceId, command)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return Measurement.ProbeError(executable, e.message)
        }
        if (result.exitCode != 0) {
            return Measurement.CommandFailed(executable, result.exitCode)
        }

        // `2>&1` already merges stderr in the guest, but a runtime may still
        // deliver the two streams separately; consult both.
        val output = listOf(result.output, result.error)
            .filter { it.isNotBlank() }
            .joinToString("\n")
            .trim()
        val version = AppPrerequisites.parseVersionOutput(output)
            ?: return Measurement.Unparseable(executable, output)
        return Measurement.Measured(executable, version, output)
    }
}

/**
 * The shell commands and comparison rules of [AppVersionVerifier], kept pure
 * and JVM-tested.
 */
object AppVersionProbes {

    /** `command -v <exe>` or null when [executable] fails the safety gate. */
    fun presenceCommand(executable: String): String? =
        safeExecutable(executable)?.let { "command -v $it >/dev/null 2>&1" }

    /** `<exe> --version 2>&1` or null when [executable] fails the safety gate. */
    fun versionCommand(executable: String): String? =
        safeExecutable(executable)?.let { "$it --version 2>&1" }

    private fun safeExecutable(executable: String): String? =
        executable.trim().takeIf(AppInstallMeasurements::isSafeExecutable)
}

/**
 * the pure verdict rules shared by install-time verification and the
 * update flow.
 *
 * [verdict] is deliberately strict: anything except a measured version is a
 * failure, and a measured version below [minimum] is a failure. That is what
 * keeps "the command exited 0" from being reported as "verified".
 */
object AppVersionRules {

    fun verdict(
        appName: String,
        measurement: AppVersionVerifier.Measurement,
        minimum: AppPrerequisites.Version?
    ): AppVersionVerifier.Verdict = when (measurement) {
        is AppVersionVerifier.Measurement.Measured ->
            if (minimum != null && measurement.version < minimum) {
                AppVersionVerifier.Verdict.Failed(
                    "$appName reports version ${measurement.version}, but $minimum or newer is required."
                )
            } else {
                AppVersionVerifier.Verdict.Verified(measurement.version)
            }
        else -> AppVersionVerifier.Verdict.Failed(describe(appName, measurement))
    }

    /** One actionable sentence explaining why a measurement is not a pass. */
    fun describe(
        appName: String,
        measurement: AppVersionVerifier.Measurement
    ): String = when (measurement) {
        is AppVersionVerifier.Measurement.Measured ->
            "$appName reports version ${measurement.version}."

        AppVersionVerifier.Measurement.NoExecutable ->
            "$appName declares no launch executable, so its version cannot be measured."

        is AppVersionVerifier.Measurement.ExecutableMissing ->
            "'${measurement.executable}' was not found in this workspace, so $appName's version " +
                "cannot be measured."

        is AppVersionVerifier.Measurement.CommandFailed ->
            "'${measurement.executable} --version' exited with code ${measurement.exitCode}, so " +
                "$appName's version cannot be measured."

        is AppVersionVerifier.Measurement.Unparseable ->
            "'${measurement.executable} --version' printed no recognisable version " +
                "(output: \"${quotedOutput(measurement.output)}\"), so $appName's version cannot " +
                "be measured."

        is AppVersionVerifier.Measurement.ProbeError ->
            "The version probe for $appName failed: ${measurement.message ?: "unknown error"}."
    }

    /** First non-blank line, bounded, so a long banner cannot flood the UI. */
    private fun quotedOutput(output: String): String {
        val line = output.lineSequence().map(String::trim).firstOrNull { it.isNotEmpty() }.orEmpty()
        val bounded = if (line.length <= MAX_OUTPUT_IN_MESSAGE) {
            line
        } else {
            line.take(MAX_OUTPUT_IN_MESSAGE - 1) + "…"
        }
        return bounded.ifEmpty { "<empty>" }
    }

    private const val MAX_OUTPUT_IN_MESSAGE = 160
}
