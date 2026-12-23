package com.fem.linexa.ui.screens.workspace

import com.fem.linexa.domain.workspace.access.AuthorizationState
import com.fem.linexa.domain.workspace.access.CapabilityApplyPolicy
import com.fem.linexa.domain.workspace.access.CapabilityDecision
import com.fem.linexa.domain.workspace.access.CapabilityGovernance
import com.fem.linexa.domain.workspace.access.CapabilitySupport
import com.fem.linexa.domain.workspace.access.EffectiveCapabilityState
import com.fem.linexa.domain.workspace.access.FeatureToggleGovernance
import com.fem.linexa.domain.workspace.access.ProfileResolutionResult
import com.fem.linexa.domain.workspace.access.WorkspaceCapability

/**
 * The state a Permissions & Integrations row may show.
 *
 * These are deliberately not one boolean: "off because the profile says so",
 * "off because the user chose so", "on but waiting for an Android grant" and
 * "planned" are different facts, and collapsing them is how a UI ends up
 * telling the user to flip a switch that cannot help.
 */
enum class CapabilityRowState {
    ENABLED,
    DISABLED_BY_USER,
    DISABLED_BY_DEFAULT,
    DENIED_BY_PROFILE,
    WAITING_FOR_ANDROID_PERMISSION,
    ANDROID_PERMISSION_DENIED,
    UNSUPPORTED,
    PLANNED,
    RUNTIME_DEGRADED,
    RUNTIME_ERROR
}

/** The runtime layer's contribution to a row, kept separate from policy. */
enum class CapabilityRuntimeSignal {
    NONE,
    RUNNING,
    DEGRADED,
    ERROR
}

/**
 * One pure presentation row. Localization happens in the Compose layer from
 * these typed values; no prose is built here.
 */
data class CapabilityRowModel(
    val capability: WorkspaceCapability,
    val state: CapabilityRowState,
    val support: CapabilitySupport,
    val governance: CapabilityGovernance,
    val applyPolicy: CapabilityApplyPolicy,
    val profileDefault: Boolean?,
    val hasOverride: Boolean,
    val overrideValue: Boolean?,
    val androidAuthorization: AuthorizationState,
    val toggleVisible: Boolean,
    val toggleChecked: Boolean,
    val restartRequired: Boolean
)

/**
 * Pure mapping from the authoritative resolver decision + runtime signal to a
 * row. It never reads Android, Room or Compose, so every state above is
 * testable on the JVM.
 */
object PermissionsIntegrationsModel {

    fun rows(
        resolution: ProfileResolutionResult,
        runtimeSignals: Map<WorkspaceCapability, CapabilityRuntimeSignal> = emptyMap(),
        authorizationOverrides: Map<WorkspaceCapability, AuthorizationState> = emptyMap(),
        restartPending: Set<WorkspaceCapability> = emptySet(),
        workspaceRunning: Boolean = false,
        supportOverrides: Map<WorkspaceCapability, CapabilitySupport> = emptyMap()
    ): List<CapabilityRowModel> = resolution.decisions.values.map { decision ->
        val capability = decision.capability
        val restartRequired =
            workspaceRunning && capability in restartPending &&
                decision.applyPolicy == CapabilityApplyPolicy.WORKSPACE_RESTART
        val support = supportOverrides[capability] ?: decision.support
        CapabilityRowModel(
            capability = capability,
            state = stateFor(
                decision = decision,
                runtime = runtimeSignals[capability] ?: CapabilityRuntimeSignal.NONE,
                authorizationOverride = authorizationOverrides[capability],
                supportOverride = supportOverrides[capability]
            ),
            support = support,
            governance = decision.governance,
            applyPolicy = decision.applyPolicy,
            profileDefault = decision.profileDefault,
            hasOverride = decision.hasOverride,
            overrideValue = decision.persistedValue.takeIf { decision.hasOverride },
            androidAuthorization = authorizationOverrides[capability]
                ?: decision.androidAuthorization,
            toggleVisible = FeatureToggleGovernance.canToggle(capability.featureId),
            toggleChecked = decision.effectiveIntent,
            restartRequired = restartRequired
        )
    }

    /**
     * Precedence, in order:
     * 1. **Build support** — a planned/unsupported capability is never
     *    presented as a broken working one.
     * 2. **Policy intent** — "denied by profile" and "you turned it off" are
     *    the honest answer even if a stale runtime or permission state exists;
     *    a permission denial on a capability the user switched off would be a
     *    misleading call to action.
     * 3. **Runtime failure**, then **Android authorization**, then **runtime
     *    degradation**: when notifications are enabled but Android has not
     *    granted posting, "waiting for permission" explains more than a shim
     *    that is merely degraded.
     * 4. Otherwise the capability is reported as enabled/working.
     *
     * Restart is not a state: the capability is enabled, it just is not live
     * yet, so it is carried separately on the row.
     */
    fun stateFor(
        decision: CapabilityDecision,
        runtime: CapabilityRuntimeSignal = CapabilityRuntimeSignal.NONE,
        authorizationOverride: AuthorizationState? = null,
        supportOverride: CapabilitySupport? = null
    ): CapabilityRowState {
        val support = supportOverride ?: decision.support
        if (support == CapabilitySupport.PLANNED) return CapabilityRowState.PLANNED
        if (support == CapabilitySupport.UNSUPPORTED) return CapabilityRowState.UNSUPPORTED

        when (decision.effective) {
            EffectiveCapabilityState.DENIED_BY_PROFILE ->
                return CapabilityRowState.DENIED_BY_PROFILE
            EffectiveCapabilityState.DISABLED_BY_USER ->
                return CapabilityRowState.DISABLED_BY_USER
            EffectiveCapabilityState.DISABLED_BY_DEFAULT ->
                return CapabilityRowState.DISABLED_BY_DEFAULT
            else -> Unit
        }

        if (runtime == CapabilityRuntimeSignal.ERROR) return CapabilityRowState.RUNTIME_ERROR

        val authorization = authorizationOverride ?: decision.androidAuthorization
        if (decision.policy.requiresAndroidAuthorization) {
            when (authorization) {
                AuthorizationState.DENIED -> return CapabilityRowState.ANDROID_PERMISSION_DENIED
                AuthorizationState.NOT_GRANTED,
                AuthorizationState.UNKNOWN ->
                    return CapabilityRowState.WAITING_FOR_ANDROID_PERMISSION
                AuthorizationState.GRANTED,
                AuthorizationState.NOT_REQUIRED -> Unit
            }
        }

        if (runtime == CapabilityRuntimeSignal.DEGRADED) return CapabilityRowState.RUNTIME_DEGRADED

        return when (decision.effective) {
            EffectiveCapabilityState.WAITING_FOR_ANDROID_PERMISSION ->
                CapabilityRowState.WAITING_FOR_ANDROID_PERMISSION
            EffectiveCapabilityState.ANDROID_PERMISSION_DENIED ->
                CapabilityRowState.ANDROID_PERMISSION_DENIED
            EffectiveCapabilityState.UNSUPPORTED -> CapabilityRowState.UNSUPPORTED
            EffectiveCapabilityState.FAILED -> CapabilityRowState.RUNTIME_ERROR
            EffectiveCapabilityState.ENABLED,
            EffectiveCapabilityState.DENIED_BY_PROFILE,
            EffectiveCapabilityState.DISABLED_BY_USER,
            EffectiveCapabilityState.DISABLED_BY_DEFAULT,
            EffectiveCapabilityState.STARTING,
            EffectiveCapabilityState.RUNNING,
            EffectiveCapabilityState.STOPPING,
            EffectiveCapabilityState.RESTART_REQUIRED -> CapabilityRowState.ENABLED
        }
    }
}

/** A refused toggle write, surfaced instead of a silent no-op. */
enum class FeatureToggleError {
    NOT_TOGGLEABLE,
    PERSISTENCE_FAILED
}

/**
 * whether observing [currentRunning] must expire the pending-restart
 * note, given whether the runtime was running at the previous observation.
 *
 * [wasRunning] is seeded from the runtime state when the screen is composed, so
 * re-entering or re-creating the screen while the workspace is still running
 * never clears the note. Only a real stopped -> running transition does, which
 * is exactly "a new runtime process started".
 */
fun restartExpiredOnObservation(wasRunning: Boolean, currentRunning: Boolean): Boolean =
    currentRunning && !wasRunning
