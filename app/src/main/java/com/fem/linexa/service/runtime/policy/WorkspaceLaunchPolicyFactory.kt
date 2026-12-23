package com.fem.linexa.service.runtime.policy

import com.fem.linexa.data.WorkspaceFeatureResolution
import com.fem.linexa.domain.workspace.BindMount
import com.fem.linexa.domain.workspace.WorkspaceRepository
import com.fem.linexa.domain.workspace.access.EffectiveCapabilityState
import com.fem.linexa.domain.workspace.access.WorkspaceCapability
import com.fem.linexa.service.runtime.features.FeatureSettings
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException

/**
 * Builds the single [WorkspaceLaunchPolicy] every PRoot launch path consumes
 * (ADR-43,).
 *
 * The factory reads the workspace row exactly once, delegates the whole
 * profile/toggle decision to [WorkspaceFeatureResolution] (which in turn uses
 * the one authoritative `WorkspaceAccessPolicy.resolve`), and only then asks
 * [BindPathPolicy] to validate the requested `config.yaml` binds. There is no
 * second capability registry and no launch-path copy of the precedence rules:
 * a persisted toggle can never bypass a `PROFILE_POLICY` decision such as
 * `custom_bind_mounts`, because that capability has no feature-toggle id.
 *
 * A metadata read failure fails closed (no Shared Storage, no custom binds, no
 * GPU, no persistence) and is reported as an ERROR diagnostic. A missing row
 * is not a read failure: it resolves through the historical Legacy path, which
 * is what a pre-profile or freshly imported workspace already does.
 */
@Singleton
class WorkspaceLaunchPolicyFactory @Inject constructor(
    private val workspaceRepository: WorkspaceRepository,
    private val bindPathPolicy: BindPathPolicy
) {

    /**
     * Resolve the launch policy for [workspaceId].
     *
     * @param requestedBinds the persisted `linexa.launch.bindMounts` entries.
     *   They are validated only when the resolver says `custom_bind_mounts` is
     *   effective; otherwise each entry is reported as denied and dropped.
     * @param persistenceRequest: a per-launch request from an app's
     *   [com.fem.linexa.domain.launcher.AppLaunchProfile]. It is additive to
     *   the workspace's `feature.terminal.persistence` opt-in: it can turn the
     *   tmux backend on for one launch, but it can never turn a workspace-wide
     *   opt-in off.
     */
    suspend fun resolve(
        workspaceId: String,
        requestedBinds: List<BindMount> = emptyList(),
        persistenceRequest: Boolean = false
    ): WorkspaceLaunchPolicy {
        val metadata = try {
            workspaceRepository.getById(workspaceId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return WorkspaceLaunchPolicy.failClosed(
                workspaceId = workspaceId,
                detailCode = e::class.simpleName
            )
        }

        val resolution = WorkspaceFeatureResolution.resolve(metadata)
        val diagnostics = mutableListOf<LaunchDiagnostic>()

        // Preserve access-codec diagnostics (unknown profile, unsupported
        // schema, ignored overrides) as typed launch diagnostics. Only the
        // stable code name is carried; the raw profile id/detail is not.
        resolution.diagnostics.forEach { diagnostic ->
            diagnostics += LaunchDiagnostic(
                code = LaunchDiagnosticCode.ACCESS_POLICY_DIAGNOSTIC,
                severity = LaunchDiagnosticSeverity.DEGRADED,
                detailCode = diagnostic.code.name
            )
        }

        val storageDecision = resolution.decisions[WorkspaceCapability.SHARED_STORAGE]
        val sharedStorage = storageDecision?.effective == EffectiveCapabilityState.ENABLED
        if (storageDecision == null) {
            diagnostics += LaunchDiagnostic(
                code = LaunchDiagnosticCode.CAPABILITY_DECISION_MISSING,
                severity = LaunchDiagnosticSeverity.ERROR,
                detailCode = WorkspaceCapability.SHARED_STORAGE.id
            )
        } else if (!sharedStorage) {
            val unsupported = storageDecision.effective == EffectiveCapabilityState.UNSUPPORTED
            diagnostics += LaunchDiagnostic(
                code = if (unsupported) {
                    LaunchDiagnosticCode.SHARED_STORAGE_UNSUPPORTED
                } else {
                    LaunchDiagnosticCode.SHARED_STORAGE_DISABLED
                },
                severity = if (unsupported) {
                    LaunchDiagnosticSeverity.DEGRADED
                } else {
                    LaunchDiagnosticSeverity.INFO
                },
                detailCode = storageDecision.effective.name
            )
        }

        val gpuDecision = resolution.decisions[WorkspaceCapability.GPU_ACCELERATION]
        val gpu = gpuDecision?.effective == EffectiveCapabilityState.ENABLED
        if (gpuDecision == null) {
            diagnostics += LaunchDiagnostic(
                code = LaunchDiagnosticCode.CAPABILITY_DECISION_MISSING,
                severity = LaunchDiagnosticSeverity.ERROR,
                detailCode = WorkspaceCapability.GPU_ACCELERATION.id
            )
        } else if (!gpu) {
            val unsupported = gpuDecision.effective == EffectiveCapabilityState.UNSUPPORTED
            diagnostics += LaunchDiagnostic(
                code = if (unsupported) {
                    LaunchDiagnosticCode.GPU_UNSUPPORTED
                } else {
                    LaunchDiagnosticCode.GPU_DISABLED
                },
                severity = if (unsupported) {
                    LaunchDiagnosticSeverity.DEGRADED
                } else {
                    LaunchDiagnosticSeverity.INFO
                },
                detailCode = gpuDecision.effective.name
            )
        }

        val extraBindMounts = resolveCustomBinds(
            requestedBinds = requestedBinds,
            bindDecision = resolution.decisions[WorkspaceCapability.CUSTOM_BIND_MOUNTS],
            diagnostics = diagnostics
        )

        return WorkspaceLaunchPolicy(
            workspaceId = workspaceId,
            profile = resolution.profile,
            profileSource = resolution.access.profileSource,
            sharedStorage = sharedStorage,
            extraBindMounts = extraBindMounts,
            persistence = FeatureSettings.from(metadata?.attributes.orEmpty()).terminalPersistence ||
                persistenceRequest,
            gpu = gpu,
            diagnostics = diagnostics
        )
    }

    private fun resolveCustomBinds(
        requestedBinds: List<BindMount>,
        bindDecision: com.fem.linexa.domain.workspace.access.CapabilityDecision?,
        diagnostics: MutableList<LaunchDiagnostic>
    ): List<BindMount> {
        if (requestedBinds.isEmpty()) return emptyList()

        if (bindDecision == null) {
            diagnostics += LaunchDiagnostic(
                code = LaunchDiagnosticCode.CAPABILITY_DECISION_MISSING,
                severity = LaunchDiagnosticSeverity.ERROR,
                detailCode = WorkspaceCapability.CUSTOM_BIND_MOUNTS.id
            )
            return emptyList()
        }

        if (bindDecision.effective != EffectiveCapabilityState.ENABLED) {
            val unsupported = bindDecision.effective == EffectiveCapabilityState.UNSUPPORTED
            requestedBinds.forEachIndexed { index, bind ->
                diagnostics += LaunchDiagnostic(
                    code = if (unsupported) {
                        LaunchDiagnosticCode.BIND_DENIED_UNSUPPORTED
                    } else {
                        LaunchDiagnosticCode.BIND_DENIED_BY_PROFILE
                    },
                    severity = LaunchDiagnosticSeverity.DEGRADED,
                    bindIndex = index,
                    guestPath = bind.guest.takeIf { it.isNotBlank() }?.take(200),
                    sourceRef = BindPathPolicy.sourceRefFor(bind.host),
                    detailCode = bindDecision.effective.name
                )
            }
            return emptyList()
        }

        val validation = bindPathPolicy.validate(requestedBinds)
        diagnostics += validation.diagnostics
        return validation.accepted
    }
}
