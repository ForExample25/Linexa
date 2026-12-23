package com.fem.linexa.service.installer

import com.fem.linexa.core.logging.Logger
import com.fem.linexa.domain.launcher.LauncherApp
import com.fem.linexa.domain.packagemanager.OperationEvent
import com.fem.linexa.domain.packagemanager.PackageProvider
import com.fem.linexa.domain.runtime.CommandExecutor
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.collect

/**
 * checks an application's declared `prerequisites` before its own
 * install command runs, installing a missing package through the workspace's
 * own package manager, and refuses the install with a specific message when a
 * prerequisite cannot be provided or is too old.
 *
 * ## One decision path
 *
 * This gate is called by [AppInstallCoordinator.install] **before** the
 * catalog install command. It never builds a shell command from catalog text:
 * [AppPrerequisites] maps each logical name to a reviewed package name, and
 * only the [PackageProvider] turns that into a command. Provider operations
 * therefore go through the same package queue as every other surface.
 *
 * ## What "done" means
 *
 * After installing anything, the manager re-reads the provider's installed
 * set and re-measures the minimums it just installed. Success means the
 * package is present **and** the executable reports a satisfying version —
 * not merely that `apt-get` exited 0. A minimum that cannot be measured is a
 * failure ("could not verify"), never a pass.
 *
 * ## Failure text
 *
 * The message names the app, the prerequisite and the package, e.g.
 * `Claude Code requires Node.js 18+, but this workspace has Node.js 12.22.9.`
 * That text is published as the install job's terminal message, so the UI
 * shows the actual missing prerequisite instead of a generic install error.
 */
@Singleton
class AppPrerequisiteManager @Inject constructor(
    private val probe: AppInstallProbe
) {

    /** The gate's verdict before the app's own install command may run. */
    sealed interface Outcome {
        /** Every prerequisite is present and satisfies its declared minimum. */
        data class Ready(val installedPackages: List<String>) : Outcome

        /** The install must not start; [message] is user-facing and specific. */
        data class Failed(val message: String) : Outcome
    }

    /**
     * Ensures every prerequisite declared by [app] is available in
     * [workspaceId], streaming the manager's own output through [onLine].
     *
     * Returns [Outcome.Ready] immediately for an app that declares none, so
     * the overwhelmingly common case costs no guest command.
     */
    suspend fun prepare(
        executor: CommandExecutor,
        workspaceId: String,
        app: LauncherApp,
        onLine: (String) -> Unit
    ): Outcome {
        if (app.prerequisites.isEmpty()) return Outcome.Ready(emptyList())

        val invalid = AppPrerequisites.firstInvalid(app.prerequisites)
        if (invalid != null) {
            return Outcome.Failed(
                "${app.name} declares an unusable prerequisite '$invalid'. " +
                    "Prerequisites must be a package name with an optional >=version."
            )
        }

        val requirements = AppPrerequisites.parseAll(app.prerequisites)
        val provider = probe.provider(executor, workspaceId)
            ?: return Outcome.Failed(
                "${app.name} requires ${requirements.joinToString { it.label }}, but this workspace " +
                    "has no supported package manager to install prerequisites with."
            )

        var installed = provider.installedNames(executor, workspaceId)
            ?: return Outcome.Failed(
                "${app.name} requires ${requirements.joinToString { it.label }}, but the installed " +
                    "packages could not be read in this workspace."
            )

        // Decide first, install second: one pass over all requirements keeps
        // duplicate package requests (and therefore duplicate manager runs)
        // out of the install phase.
        val toInstall = LinkedHashMap<String, MutableList<AppPrerequisites.Requirement>>()
        for (requirement in requirements) {
            if (requirement.minimumVersion != null && AppPrerequisites.versionProbeCommand(requirement.name) == null) {
                return Outcome.Failed(
                    "${app.name} declares '${requirement.raw}', but ${requirement.displayName} has no " +
                        "version probe — the minimum cannot be verified."
                )
            }
            val evaluation = evaluate(executor, workspaceId, provider.key, installed, requirement)
            when (evaluation.status) {
                AppPrerequisites.Status.UNSUPPORTED -> return Outcome.Failed(
                    "${app.name} requires '${requirement.raw}', but there is no reviewed " +
                        "${provider.key} package mapping for '${requirement.name}'."
                )
                AppPrerequisites.Status.READY -> Unit
                AppPrerequisites.Status.NEEDS_INSTALL,
                AppPrerequisites.Status.VERSION_TOO_LOW,
                AppPrerequisites.Status.VERSION_UNMEASURED -> {
                    val packageName = evaluation.packageName
                        ?: return Outcome.Failed(
                            "${app.name} requires '${requirement.raw}', but no package name could be resolved."
                        )
                    toInstall.getOrPut(packageName) { mutableListOf() } += requirement
                }
            }
        }

        if (toInstall.isNotEmpty()) {
            onLine(
                "${app.name}: preparing prerequisite " +
                    toInstall.values.flatten().joinToString { it.label } + "…"
            )
            // Best-effort: a stale mirror must not prevent an install that can
            // still succeed from cached lists; the install itself carries the
            // authoritative failure if it cannot.
            refreshSources(provider, executor, workspaceId, onLine)

            for ((packageName, requirementsForPackage) in toInstall) {
                val requirement = requirementsForPackage.first()
                onLine("${app.name}: installing ${requirement.label} ($packageName)…")
                val failure = installPackage(provider, executor, workspaceId, packageName, onLine)
                if (failure != null) {
                    return Outcome.Failed(
                        "${app.name} requires ${requirement.label}, but installing '$packageName' failed: $failure"
                    )
                }
            }

            installed = provider.installedNames(executor, workspaceId)
                ?: return Outcome.Failed(
                    "${app.name}: prerequisite installation finished, but the installed packages " +
                        "could not be re-read to verify them."
                )
            val stillMissing = toInstall.keys.filterNot { it in installed }
            if (stillMissing.isNotEmpty()) {
                val labels = toInstall
                    .filterKeys { it in stillMissing }
                    .values.flatten()
                    .joinToString { it.label }
                return Outcome.Failed(
                    "${app.name} requires $labels, but ${stillMissing.joinToString()} did not appear " +
                        "as installed after the install command."
                )
            }

            // Presence alone is not enough for `name>=version`: the executable
            // the app will actually run is the source of truth for its version.
            // Only requirements that were actually (re)installed are re-probed;
            // a prerequisite already measured READY above is unchanged.
            for (requirement in toInstall.values.flatten().filter { it.minimumVersion != null }) {
                val evaluation = evaluate(executor, workspaceId, provider.key, installed, requirement)
                when (evaluation.status) {
                    AppPrerequisites.Status.READY -> Unit
                    AppPrerequisites.Status.VERSION_TOO_LOW -> return Outcome.Failed(
                        "${app.name} requires ${requirement.label}, but this workspace has " +
                            "${requirement.displayName} ${evaluation.measuredVersion}. Install " +
                            "${requirement.displayName} ${requirement.minimumText}+ and try again."
                    )
                    AppPrerequisites.Status.VERSION_UNMEASURED -> return Outcome.Failed(
                        "${app.name} requires ${requirement.label}, but the installed " +
                            "${requirement.displayName} version could not be measured."
                    )
                    AppPrerequisites.Status.NEEDS_INSTALL -> return Outcome.Failed(
                        "${app.name} requires ${requirement.label}, but package " +
                            "'${evaluation.packageName}' is still missing."
                    )
                    AppPrerequisites.Status.UNSUPPORTED -> return Outcome.Failed(
                        "${app.name} requires '${requirement.raw}', but there is no reviewed " +
                            "${provider.key} package mapping for '${requirement.name}'."
                    )
                }
            }
        }

        return Outcome.Ready(toInstall.keys.toList())
    }

    private suspend fun evaluate(
        executor: CommandExecutor,
        workspaceId: String,
        providerKey: String,
        installedNames: Set<String>,
        requirement: AppPrerequisites.Requirement
    ): AppPrerequisites.Evaluation {
        val packageName = AppPrerequisites.packageNameFor(providerKey, requirement.name)
        val versionOutput = if (
            requirement.minimumVersion != null &&
            packageName != null &&
            packageName in installedNames
        ) {
            measureVersion(executor, workspaceId, requirement)
        } else {
            null
        }
        return AppPrerequisites.evaluate(requirement, providerKey, installedNames, versionOutput)
    }

    private suspend fun measureVersion(
        executor: CommandExecutor,
        workspaceId: String,
        requirement: AppPrerequisites.Requirement
    ): String? {
        val command = AppPrerequisites.versionProbeCommand(requirement.name) ?: return null
        return try {
            val result = executor.execCommand(workspaceId, command)
            result.output.takeIf { result.exitCode == 0 }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logger.w(TAG, "version probe for ${requirement.raw} failed: ${e.message}")
            null
        }
    }

    private suspend fun refreshSources(
        provider: PackageProvider,
        executor: CommandExecutor,
        workspaceId: String,
        onLine: (String) -> Unit
    ) {
        onLine("Refreshing package sources for prerequisites…")
        try {
            provider.refreshSources(executor, workspaceId).collect { event ->
                when (event) {
                    is OperationEvent.Progress -> if (event.outputTail.isNotBlank()) onLine(event.outputTail)
                    is OperationEvent.Failure -> onLine("Source refresh failed: ${event.message}")
                    is OperationEvent.Cancelled -> onLine("Source refresh was cancelled; continuing with cached lists.")
                    is OperationEvent.TimedOut -> onLine("Source refresh timed out; continuing with cached lists.")
                    is OperationEvent.Success -> Unit
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            onLine("Source refresh failed: ${e.message ?: "unknown error"}")
        }
    }

    /**
     * Runs one provider install and returns a failure description, or null on
     * success. Cancellation is never converted into a failure string.
     */
    private suspend fun installPackage(
        provider: PackageProvider,
        executor: CommandExecutor,
        workspaceId: String,
        packageName: String,
        onLine: (String) -> Unit
    ): String? {
        var failure: String? = null
        try {
            provider.install(executor, workspaceId, packageName).collect { event ->
                when (event) {
                    is OperationEvent.Progress -> if (event.outputTail.isNotBlank()) onLine(event.outputTail)
                    is OperationEvent.Failure -> failure = event.message
                    is OperationEvent.Cancelled -> failure = "the package operation was cancelled"
                    is OperationEvent.TimedOut -> failure = "the package operation timed out"
                    is OperationEvent.Success -> Unit
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            failure = e.message ?: "the package operation failed"
        }
        return failure
    }

    private companion object {
        const val TAG = "AppPrerequisiteManager"
    }
}
