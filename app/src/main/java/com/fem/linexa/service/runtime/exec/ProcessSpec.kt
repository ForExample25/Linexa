package com.fem.linexa.service.runtime.exec

import java.time.Duration

/**
 * Which end of a child's output a [ProcessRunner] keeps when the bound is
 * reached.
 *
 * [TAIL] is the general default: a failed command's diagnosis is its last
 * lines. [HEAD] exists for callers that assert on a marker printed first (the
 * rootfs smoke test) or on a preamble.
 */
enum class OutputCapture { HEAD, TAIL }

/**
 * One typed process invocation.
 *
 * ## Why argv, not a shell string
 *
 * Every field here is data: arguments are a [List], never a string assembled
 * by concatenation. Nothing in this package invokes a shell implicitly, so an
 * argument containing spaces, quotes or `;` stays one argument. Callers that
 * need a shell pass it explicitly as `argv = listOf("/bin/sh", "-c", script)`
 * with the script in its own element.
 *
 * ## Environment
 *
 * [env] is the **complete** child environment when non-null: the runner
 * clears the inherited environment and installs exactly these entries. This
 * is the existing behaviour of the migrated smoke-test call site, and it is
 * the safe default for PRoot hosts: no host variable leaks into a guest
 * unless a caller deliberately passes it. `null` inherits the parent
 * environment and is only for host-only helpers. Callers that expose a
 * filtered host environment (`BootstrapManager.HOST_ENV_KEYS`) pass the
 * already-filtered map.
 *
 * ## Timeout and capture
 *
 * [timeout] bounds the whole run; on expiry the runner terminates the process
 * **tree** through `ProcessTreeContainment` and reports `timedOut = true`.
 * [maxOutputBytes] bounds each retained stream window (stdout and stderr
 * separately when [mergeErrorStream] is false). [purpose] becomes part of the
 * drain-thread names (`linexa-proc-<purpose>-out`), so a thread dump names the
 * call site.
 */
data class ProcessSpec(
    val argv: List<String>,
    val env: Map<String, String>? = null,
    val workingDirectory: String? = null,
    val timeout: Duration = Duration.ofSeconds(120),
    val maxOutputBytes: Int = DEFAULT_MAX_OUTPUT_BYTES,
    val mergeErrorStream: Boolean = true,
    val capture: OutputCapture = OutputCapture.TAIL,
    val purpose: String = DEFAULT_PURPOSE
) {
    init {
        require(argv.isNotEmpty()) { "argv must not be empty" }
        require(!timeout.isZero && !timeout.isNegative) { "timeout must be positive" }
        require(maxOutputBytes > 0) { "maxOutputBytes must be positive" }
        require(PURPOSE_PATTERN.matches(purpose)) {
            "purpose must match ${PURPOSE_PATTERN.pattern}: '$purpose'"
        }
    }

    companion object {
        const val DEFAULT_MAX_OUTPUT_BYTES = 256 * 1024
        const val DEFAULT_PURPOSE = "exec"

        /** Thread names are diagnostics: keep them printable and grep-able. */
        private val PURPOSE_PATTERN = Regex("[a-z0-9][a-z0-9-]*")
    }
}

/**
 * Outcome of one [ProcessRunner.run].
 *
 * [exitCode] is null when the process never started ([startFailure]) or was
 * terminated at the timeout ([timedOut]); those two cases are distinct so a
 * caller can keep its historical user-facing reasons instead of guessing from
 * a missing exit code.
 *
 * [stdout] is the merged stream when [ProcessSpec.mergeErrorStream] is true,
 * in which case [stderr] is empty. [containmentConfirmed] is false when a
 * timeout/cancellation could not prove the whole process tree is gone (for
 * example because `/proc/<pid>/stat` was unreadable).
 */
data class ProcessResult(
    val exitCode: Int?,
    val stdout: String,
    val stderr: String,
    val timedOut: Boolean,
    val startFailure: String? = null,
    /** Simple class name of the start exception (`IOException`, `SecurityException`, …). */
    val startFailureKind: String? = null,
    /** True when [startFailure] came from an `IOException` (including subclasses). */
    val startFailureIsIo: Boolean = false,
    /** `Throwable.toString()` (`java.io.IOException: …`) for callers that reported it verbatim. */
    val startFailureDescription: String? = null,
    val totalOutputBytes: Long = 0,
    val containmentConfirmed: Boolean = true
)
