package com.fem.linexa.service.installer

import com.fem.linexa.domain.launcher.LauncherApp
import com.fem.linexa.domain.runtime.CommandExecutor
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException

/**
 * the one update flow for a launcher app.
 *
 * It is the same architecture as [AppInstallCoordinator.install]:
 *
 *  1. the catalog's own `update` command is the only command that runs;
 *  2. declared `prerequisites` pass through [AppPrerequisiteManager] first;
 *  3. the version BEFORE the update is measured with the app's executable;
 *  4. the update command runs through the same streaming exec bridge;
 *  5. the version AFTER the update is measured again and compared.
 *
 * ## What "updated" means
 *
 * [Outcome.Updated] requires a measured post-update version that is at least
 * the pre-update version (and at least the caller's optional minimum). A zero
 * exit code alone is never success: an unmeasurable, unparseable or downgraded
 * version is [Outcome.Failed], because the app may be partially updated.
 *
 * Equal before/after versions are a valid success — the update command ran and
 * the app is already current. The coordinator reports that as "already up to
 * date", not as a fabricated version bump.
 *
 * ## What it does NOT do
 *
 *  - It never updates an app whose current version cannot be measured; there
 *    is no honest "before" to compare against.
 *  - It never builds a command from catalog text beyond the reviewed update
 *    command the parser accepted; prerequisites stay logical names resolved by
 *    the reviewed [AppPrerequisites] table.
 *  - It never writes the durable `app.pending` marker: an update leaves the
 *    app installed, and the install-state probe (not a marker) is authoritative
 *    after a process death. See ADR-30.
 */
@Singleton
class AppUpdateManager @Inject constructor(
    private val prerequisites: AppPrerequisiteManager,
    private val verifier: AppVersionVerifier
) {

    /** The honest stages of an update, mapped to job phases by the coordinator. */
    enum class Stage { UPDATING, VERIFYING }

    /** The terminal outcome of one update attempt. */
    sealed interface Outcome {
        data class Updated(
            val versionBefore: AppPrerequisites.Version,
            val versionAfter: AppPrerequisites.Version
        ) : Outcome

        /** The update must not be reported as successful; [message] is actionable. */
        data class Failed(val message: String) : Outcome
    }

    /**
     * Updates [app] in [workspaceId].
     *
     * [minimumVersion] is an optional inclusive floor in addition to the
     * measured pre-update version; the effective floor is the greater of the
     * two, so an update can never silently downgrade the app.
     */
    suspend fun update(
        executor: CommandExecutor,
        workspaceId: String,
        app: LauncherApp,
        minimumVersion: AppPrerequisites.Version? = null,
        onLine: (String) -> Unit,
        onStage: (Stage) -> Unit
    ): Outcome {
        val command = app.updateCommand
            ?: return Outcome.Failed("The catalog declares no update command for ${app.name}.")

        // The same gate the install path uses. A missing/too-old prerequisite
        // stops the update before the app command runs, with the gate's own
        // specific message.
        if (app.prerequisites.isNotEmpty()) {
            when (val gate = prerequisites.prepare(executor, workspaceId, app, onLine)) {
                is AppPrerequisiteManager.Outcome.Failed -> return Outcome.Failed(gate.message)
                is AppPrerequisiteManager.Outcome.Ready -> Unit
            }
        }

        val before = when (val measured = verifier.measure(executor, workspaceId, app)) {
            is AppVersionVerifier.Measurement.Measured -> measured.version
            else -> return Outcome.Failed(
                "Cannot update ${app.name}. ${AppVersionRules.describe(app.name, measured)} " +
                    "Install it first or repair the workspace, then retry."
            )
        }

        onStage(Stage.UPDATING)
        val result = try {
            executor.execCommandStreaming(workspaceId, command, onLine = onLine)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return Outcome.Failed(
                "The update command for ${app.name} could not run: " +
                    "${e.message ?: "unknown error"}."
            )
        }
        if (result.exitCode != 0) {
            return Outcome.Failed(
                "The update command exited with code ${result.exitCode}, so ${app.name} was not " +
                    "confirmed updated. Check the output and retry."
            )
        }

        onStage(Stage.VERIFYING)
        val floor = if (minimumVersion != null && minimumVersion > before) {
            minimumVersion
        } else {
            before
        }
        return when (val verdict = AppVersionRules.verdict(app.name, verifier.measure(executor, workspaceId, app), floor)) {
            is AppVersionVerifier.Verdict.Verified ->
                Outcome.Updated(versionBefore = before, versionAfter = verdict.version)

            is AppVersionVerifier.Verdict.Failed -> Outcome.Failed(
                "${verdict.message} The update command itself exited successfully, so " +
                    "${app.name} may be partially updated; retry the update or reinstall the app."
            )
        }
    }
}
