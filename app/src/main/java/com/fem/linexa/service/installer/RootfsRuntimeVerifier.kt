package com.fem.linexa.service.installer

import com.fem.linexa.core.logging.Logger
import com.fem.linexa.domain.packagemanager.PackageManagerDetector
import com.fem.linexa.service.runtime.bootstrap.BootstrapManager
import com.fem.linexa.service.runtime.container.GuestIdentity
import com.fem.linexa.service.runtime.container.PRootLauncher
import com.fem.linexa.service.runtime.exec.OutputCapture
import com.fem.linexa.service.runtime.exec.ProcessRunner
import com.fem.linexa.service.runtime.exec.ProcessSpec
import com.fem.linexa.service.runtime.policy.WorkspaceLaunchPolicy
import java.io.File
import java.time.Duration
import javax.inject.Inject
import javax.inject.Singleton

/**
 * the pre-activation smoke test: prove the extracted tree can actually
 * execute under Linexa's PRoot before it replaces a working rootfs.
 *
 * ## Why this runs in staging
 *
 * Every existing check before activation was static: required directories
 * exist, a shell path exists, the archive boundary is safe. None of them can
 * catch the failure users actually report — "the install completed but the
 * terminal exits immediately" — because that is an *execution* failure: a
 * wrong-architecture binary, a missing ELF interpreter, a musl/glibc mismatch,
 * a rootfs whose `/bin/sh` is a dangling `--link2symlink` artifact.
 *
 * The test runs the resolved profile's login shell through the exact
 * [PRootLauncher] argv/env the terminal will use, with the extracted tree as
 * the guest root. It then starts the declared package manager binary with
 * `--version` (a harmless, non-mutating invocation) so "the shell works but
 * `apt` is missing" is caught at install time too.
 *
 * A failure discards staging and leaves the previous live rootfs untouched.
 * That is the entire point: a broken import must never be promoted over a
 * working one.
 */
@Singleton
class RootfsRuntimeVerifier @Inject constructor(
    private val launcher: PRootLauncher,
    private val bootstrapManager: BootstrapManager,
    private val processRunner: ProcessRunner
) {

    /**
     * Returns null when the staged rootfs boots, or a user-facing reason.
     *
     * @param staging the extracted, fixed-up tree (still `.staging-rootfs`).
     * @param analysis the resolved plan — supplies the declared shell and
     *   package manager, both of which are data from a validated profile.
     */
    suspend fun verify(
        staging: File,
        workspaceId: String,
        analysis: AnalyzeResult.Success
    ): String? = verifyTree(
        rootfs = staging,
        workspaceId = workspaceId,
        shellCandidates = buildList {
            analysis.loginShell?.let(::add)
            addAll(analysis.shellCandidates)
        },
        packageManager = analysis.packageManager,
        logLabel = "pre-activation smoke test",
        failureLabel = "pre-activation runtime smoke test",
        missingCopy = "Staged rootfs is missing before the runtime smoke test",
        noShellPrefix = "Runtime smoke test could not find a shell in the staged rootfs",
        context = "distro=${analysis.identity.distroName} version=${analysis.identity.version} " +
            "arch=${analysis.identity.arch.label} profile=${analysis.profileId}"
    )

    /**
     *  recovery entry point: the same boot proof, run against the live
     * installed tree instead of staging.
     *
     * Recovery has no [AnalyzeResult.Success] (it died with the process), so
     * the caller supplies the generic profile's shell candidates and no package
     * manager key. [verifyTree] still appends the universal shell fallbacks.
     *
     * @return null when the live rootfs boots, or a technical reason the
     *   finalizer wraps as `Rootfs runtime proof failed: …`.
     */
    suspend fun verifyInstalled(
        rootfs: File,
        workspaceId: String,
        shellCandidates: List<String>
    ): String? = verifyTree(
        rootfs = rootfs,
        workspaceId = workspaceId,
        shellCandidates = shellCandidates,
        packageManager = null,
        logLabel = "post-activation boot proof",
        failureLabel = "post-activation runtime boot proof",
        missingCopy = "Installed rootfs is missing before the runtime boot proof",
        noShellPrefix = "Runtime boot proof could not find a shell in the installed rootfs",
        context = "recovery"
    )

    private suspend fun verifyTree(
        rootfs: File,
        workspaceId: String,
        shellCandidates: List<String>,
        packageManager: String?,
        logLabel: String,
        failureLabel: String,
        missingCopy: String,
        noShellPrefix: String,
        context: String
    ): String? {
        if (!rootfs.isDirectory) return missingCopy

        val shell = resolveShell(rootfs, shellCandidates)
            ?: return "$noShellPrefix " +
                "(looked for ${shellCandidates.joinToString(", ") { "/${it.removePrefix("/")}" }})"

        val packageManagerPair = packageManager?.let { key ->
            PackageManagerDetector.binaryFor(key)?.let { binary -> key to binary }
        }
        val script = buildScript(packageManagerPair)

        Logger.i(
            TAG,
            "$logLabel for $workspaceId: shell=$shell " +
                "pm=${packageManagerPair?.second ?: "<none>"} ($context)"
        )
        val first = runOnce(rootfs, workspaceId, shell, script)
        if (first.exitCode == 0 && first.output.contains(MARKER)) {
            Logger.i(TAG, "$logLabel passed for $workspaceId ($context)")
            return null
        }

        // Same fallback the extractor/runtime use: a known kernel seccomp
        // incompatibility must be retried once with PROOT_NO_SECCOMP=1 rather
        // than reported as a broken rootfs. Only a genuine signature retries.
        if (!BootstrapManager.needsNoSeccomp && bootstrapManager.isSeccompKernelBugFailure(first.output)) {
            Logger.w(
                TAG,
                "$logLabel hit the known seccomp/kernel incompatibility for $workspaceId — " +
                    "retrying once with PROOT_NO_SECCOMP=1"
            )
            BootstrapManager.needsNoSeccomp = true
            val retry = runOnce(rootfs, workspaceId, shell, script)
            if (retry.exitCode == 0 && retry.output.contains(MARKER)) {
                Logger.i(TAG, "$logLabel passed on retry for $workspaceId ($context)")
                return null
            }
            return failure("retry", shell, packageManagerPair?.second, retry, context, failureLabel)
        }

        return failure("first attempt", shell, packageManagerPair?.second, first, context, failureLabel)
    }

    internal fun resolveShell(staging: File, analysis: AnalyzeResult.Success): String? =
        resolveShell(
            staging,
            buildList {
                analysis.loginShell?.let(::add)
                addAll(analysis.shellCandidates)
            }
        )

    private fun resolveShell(rootfs: File, shellCandidates: List<String>): String? {
        val candidates = buildList {
            addAll(shellCandidates)
            addAll(listOf("bin/sh", "usr/bin/sh", "bin/bash", "usr/bin/bash", "bin/ash"))
        }.map { it.removePrefix("/") }.distinct()
        return candidates.firstOrNull { relative ->
            val file = File(rootfs, relative)
            file.exists() && (!file.isDirectory)
        }?.let { "/$it" }
    }

    /**
     * A tiny POSIX script: busybox ash, dash and bash all accept it. `set -e` is
     * deliberately absent — each failure prints its own diagnosis and exits
     * with a distinct code, which makes the returned reason specific.
     */
    internal fun buildScript(packageManager: Pair<String, String>?): String = buildString {
        append("printf '").append(MARKER).append("\\n'\n")
        if (packageManager != null) {
            val (key, binary) = packageManager
            append("command -v ").append(binary).append(" >/dev/null 2>&1\n")
            append("if [ $? -ne 0 ]; then echo 'linexa-smoke: ").append(key)
                .append(" binary ").append(binary).append(" not found'; exit 42; fi\n")
            append(binary).append(" --version >/dev/null 2>&1\n")
            append("if [ $? -ne 0 ]; then echo 'linexa-smoke: ").append(key)
                .append(" did not start'; exit 43; fi\n")
        }
        append("exit 0\n")
    }

    private fun failure(
        attempt: String,
        shell: String,
        packageManager: String?,
        result: RunResult,
        context: String,
        failureLabel: String
    ): String {
        val tail = result.output.trim().takeLast(800).ifBlank { "<no output>" }
        val detail = when {
            result.output.contains("linexa-smoke:") ->
                result.output.lineSequence().firstOrNull { it.contains("linexa-smoke:") }?.trim()

            result.exitCode == null -> "the runtime did not finish within ${TIMEOUT_SECONDS}s"
            else -> "exit ${result.exitCode}"
        }
        Logger.w(
            TAG,
            "$failureLabel FAILED on $attempt: shell=$shell pm=${packageManager ?: "<none>"} " +
                "detail=$detail output=$tail ($context)"
        )
        return "Rootfs failed its $failureLabel ($detail). " +
            "Shell: $shell; package manager: ${packageManager ?: "none"}. Output: $tail ($context)"
    }

    private data class RunResult(val exitCode: Int?, val output: String)

    private suspend fun runOnce(staging: File, workspaceId: String, shell: String, script: String): RunResult {
        val scope = "smoke-$workspaceId-${java.util.UUID.randomUUID()}"
        val tmpDir = bootstrapManager.scopedProotTmpDir(scope)
        try {
            val spec = launcher.buildLaunchSpec(
                rootfsPath = staging.absolutePath,
                command = listOf(shell, "-c", script),
                workingDirectory = "/",
                homeDirectory = "/",
                prootTmpDir = tmpDir.absolutePath,
                launchPolicy = WorkspaceLaunchPolicy.requiredOnly(workspaceId),
                identity = GuestIdentity.root("/", shell),
                shellPathForEnv = shell
            )

            val env = spec.env.toMutableMap()
            if (BootstrapManager.needsNoSeccomp) env += BootstrapManager.NO_SECCOMP_ENV

            val argv = listOf(spec.executable) + spec.args
            Logger.i(TAG, "smoke argv: ${argv.joinToString(" ")}")
            val result = processRunner.run(
                ProcessSpec(
                    argv = argv,
                    // The smoke test has always run with a closed environment:
                    // PRootLauncher's filtered env is the complete child env,
                    // so no host variable leaks into the staged guest.
                    env = env,
                    timeout = Duration.ofSeconds(TIMEOUT_SECONDS),
                    maxOutputBytes = MAX_OUTPUT_BYTES,
                    mergeErrorStream = true,
                    // Historical semantics were readText().take(64K): the
                    // marker is printed first, so the head is what matters.
                    capture = OutputCapture.HEAD,
                    purpose = "rootfs-smoke"
                )
            )

            result.startFailure?.let { return RunResult(null, "Could not start PRoot: $it") }
            if (result.timedOut) {
                if (!result.containmentConfirmed) {
                    Logger.w(
                        TAG,
                        "smoke test timed out and its process tree could not be confirmed gone"
                    )
                }
                return RunResult(null, "Timed out after ${TIMEOUT_SECONDS}s")
            }
            return RunResult(result.exitCode, result.stdout)
        } finally {
            bootstrapManager.releaseProotTmpDir(scope)
        }
    }

    companion object {
        private const val TAG = "RootfsRuntimeVerifier"
        private const val MARKER = "linexa-smoke-ok"
        private const val TIMEOUT_SECONDS = 120L

        /**
         * Byte bound for the head capture. The old capture capped **chars**;
         * proot/shell output is ASCII, where the two are identical, and the
         * byte bound is the conservative choice for anything else.
         */
        private const val MAX_OUTPUT_BYTES = 64 * 1024
    }
}
