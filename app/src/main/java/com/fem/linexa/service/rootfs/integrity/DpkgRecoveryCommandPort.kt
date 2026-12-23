package com.fem.linexa.service.rootfs.integrity

import com.fem.linexa.domain.runtime.CommandOutcome
import com.fem.linexa.service.runtime.container.ContainerRuntime
import java.io.File
import java.time.Instant
import javax.inject.Inject
import javax.inject.Provider
import javax.inject.Singleton
import kotlinx.coroutines.runBlocking

/**
 * the command seam between the synchronous recovery coordinator and
 * the suspend container runtime.
 *
 * The coordinator is deliberately synchronous (its journal/file protocol is
 * blocking); the runtime is suspend. This port keeps that mismatch in one
 * adapter instead of threading coroutines through the recovery state machine.
 */
fun interface DpkgRecoveryCommandPort {
    fun run(
        workspaceId: String,
        rootfs: File,
        command: List<String>,
        timeoutSeconds: Long
    ): DpkgCommandRecord
}

/**
 * Production adapter.
 *
 * [Provider] is used instead of a direct `ContainerRuntime` injection to keep
 * the Hilt graph acyclic: `PRootContainerRuntime` is a large service object
 * that the recovery adapter is not part of, and a direct injection would make
 * the adapter a construction dependency of the runtime's own graph.
 *
 * The runtime call is [ContainerRuntime.execRecoveryCommand], not `exec`:
 * recovery already owns the canonical package lock and must not re-enter the
 * package queue or the automatic dpkg preflight.
 */
@Singleton
class RuntimeDpkgRecoveryCommandPort @Inject constructor(
    private val runtime: Provider<ContainerRuntime>
) : DpkgRecoveryCommandPort {

    override fun run(
        workspaceId: String,
        rootfs: File,
        command: List<String>,
        timeoutSeconds: Long
    ): DpkgCommandRecord {
        val startedAt = Instant.now().toString()
        val argv = command.joinToString(" ")
        val result = runCatching {
            runBlocking {
                runtime.get().execRecoveryCommand(
                    workspaceId = workspaceId,
                    rootfsPath = rootfs.absolutePath,
                    command = argv,
                    timeoutSeconds = timeoutSeconds
                )
            }
        }.getOrElse { error ->
            return DpkgCommandRecord(
                command = command,
                exitCode = null,
                output = "command failed to start: ${error.message}",
                startedAt = startedAt,
                finishedAt = Instant.now().toString(),
                timedOut = false
            )
        }
        val output = buildString {
            append(result.output)
            if (result.error.isNotBlank() && result.error != result.output) {
                if (isNotEmpty()) append('\n')
                append(result.error)
            }
        }
        return DpkgCommandRecord(
            command = command,
            exitCode = result.exitCode,
            output = output,
            startedAt = startedAt,
            finishedAt = Instant.now().toString(),
            timedOut = result.outcome == CommandOutcome.TIMED_OUT
        )
    }
}
