package com.fem.linexa.service.runtime.policy

import com.fem.linexa.domain.workspace.BindMount
import com.fem.linexa.domain.workspace.access.ProfileSource
import com.fem.linexa.domain.workspace.access.WorkspaceAccessProfile

/**
 * The ONE launch policy for a workspace (ADR-43).
 *
 *  makes every PRoot launch path — interactive terminal, one-shot exec,
 * guest daemon (including the desktop), installer smoke test and the guest
 * filesystem probe — consume this value instead of resolving feature toggles
 * on its own. [extraBindMounts] is already validated and canonicalized by
 * [BindPathPolicy]; a rejected bind is represented only by a diagnostic and
 * can never reach PRoot argv.
 *
 * Required Runtime binds (`/dev`, `/proc`, `/sys`, fd binds, the rootfs
 * `/dev/shm` and `/run`) are NOT permissions and are not represented here:
 * [com.fem.linexa.service.runtime.container.PRootLauncher] always emits them.
 * A null policy means exactly that required set — see [requiredOnly].
 */
data class WorkspaceLaunchPolicy(
    val workspaceId: String,
    val profile: WorkspaceAccessProfile,
    val profileSource: ProfileSource,
    /** Whether the optional `{externalFilesDir}/shared:/mnt/shared` bind is allowed. */
    val sharedStorage: Boolean,
    /** Validated, canonical custom binds. Empty when denied or invalid. */
    val extraBindMounts: List<BindMount>,
    /** Session Persistence (tmux backend) for new terminals. */
    val persistence: Boolean,
    /** Whether the GPU host server/env may be provisioned for this launch. */
    val gpu: Boolean,
    val diagnostics: List<LaunchDiagnostic>
) {
    /** True when at least one diagnostic is DEGRADED or ERROR (INFO is normal). */
    val degraded: Boolean
        get() = diagnostics.any { it.severity != LaunchDiagnosticSeverity.INFO }

    companion object {
        /**
         * The mandatory-binds-only policy: no Shared Storage, no custom bind,
         * no persistence and no GPU. Used by the installer smoke test and any
         * caller that must not exceed the normal Runtime bind set.
         */
        fun requiredOnly(workspaceId: String): WorkspaceLaunchPolicy = WorkspaceLaunchPolicy(
            workspaceId = workspaceId,
            profile = WorkspaceAccessProfile.LEGACY,
            profileSource = ProfileSource.ABSENT,
            sharedStorage = false,
            extraBindMounts = emptyList(),
            persistence = false,
            gpu = false,
            diagnostics = emptyList()
        )

        /**
         * Fail-closed policy for a metadata read failure: every optional launch
         * feature is off and the failure is explicit. Required binds still run,
         * because they are Runtime infrastructure, not a permission.
         */
        fun failClosed(
            workspaceId: String,
            code: LaunchDiagnosticCode = LaunchDiagnosticCode.POLICY_RESOLUTION_FAILED,
            detailCode: String? = null
        ): WorkspaceLaunchPolicy = WorkspaceLaunchPolicy(
            workspaceId = workspaceId,
            profile = WorkspaceAccessProfile.LEGACY,
            profileSource = ProfileSource.ABSENT,
            sharedStorage = false,
            extraBindMounts = emptyList(),
            persistence = false,
            gpu = false,
            diagnostics = listOf(
                LaunchDiagnostic(
                    code = code,
                    severity = LaunchDiagnosticSeverity.ERROR,
                    detailCode = detailCode
                )
            )
        )
    }
}
