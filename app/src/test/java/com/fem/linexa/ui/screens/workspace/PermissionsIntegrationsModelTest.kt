package com.fem.linexa.ui.screens.workspace

import com.fem.linexa.domain.workspace.access.AuthorizationState
import com.fem.linexa.domain.workspace.access.CapabilityDecision
import com.fem.linexa.domain.workspace.access.CapabilityPolicies
import com.fem.linexa.domain.workspace.access.CapabilitySupport
import com.fem.linexa.domain.workspace.access.EffectiveCapabilityState
import com.fem.linexa.domain.workspace.access.WorkspaceAccessPolicy
import com.fem.linexa.domain.workspace.access.WorkspaceAccessProfile
import com.fem.linexa.domain.workspace.access.WorkspaceAccessState
import com.fem.linexa.domain.workspace.access.WorkspaceCapability
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 *  presentation model: every state the Permissions & Integrations
 * section can show must come from the resolver decision plus an explicit
 * runtime/permission signal — never from a single boolean.
 */
class PermissionsIntegrationsModelTest {

    private fun decision(
        capability: WorkspaceCapability,
        effective: EffectiveCapabilityState,
        effectiveIntent: Boolean = effective == EffectiveCapabilityState.ENABLED,
        androidAuthorization: AuthorizationState = AuthorizationState.NOT_REQUIRED,
        profileDefault: Boolean? = null,
        hasOverride: Boolean = false,
        persistedValue: Boolean? = null
    ): CapabilityDecision = CapabilityDecision(
        policy = CapabilityPolicies.of(capability),
        profileDefault = profileDefault,
        capabilityDefault = null,
        persistedValue = persistedValue,
        hasOverride = hasOverride,
        customized = false,
        androidAuthorization = androidAuthorization,
        effectiveIntent = effectiveIntent,
        effective = effective
    )

    @Test
    fun plannedCapabilityIsPlannedEvenThoughTheDomainCallsItUnsupported() {
        // PLANNED support maps to EffectiveCapabilityState.UNSUPPORTED in the
        // domain; the UI must still say "Planned", not "broken".
        val row = PermissionsIntegrationsModel.stateFor(
            decision(
                WorkspaceCapability.BLUETOOTH_SCAN,
                EffectiveCapabilityState.UNSUPPORTED,
                effectiveIntent = false
            )
        )
        assertEquals(CapabilityRowState.PLANNED, row)
    }

    @Test
    fun unsupportedCameraIsUnsupported() {
        val row = PermissionsIntegrationsModel.stateFor(
            decision(
                WorkspaceCapability.CAMERA,
                EffectiveCapabilityState.UNSUPPORTED,
                effectiveIntent = false
            )
        )
        assertEquals(CapabilityRowState.UNSUPPORTED, row)
    }

    @Test
    fun profileDenialOutranksRuntimeAndPermissionSignals() {
        val row = PermissionsIntegrationsModel.stateFor(
            decision(
                WorkspaceCapability.SHARED_STORAGE,
                EffectiveCapabilityState.DENIED_BY_PROFILE,
                effectiveIntent = false
            ),
            runtime = CapabilityRuntimeSignal.ERROR
        )
        assertEquals(CapabilityRowState.DENIED_BY_PROFILE, row)
    }

    @Test
    fun userDisableOutranksRuntimeError() {
        val row = PermissionsIntegrationsModel.stateFor(
            decision(
                WorkspaceCapability.SSH_SERVER,
                EffectiveCapabilityState.DISABLED_BY_USER,
                effectiveIntent = false
            ),
            runtime = CapabilityRuntimeSignal.ERROR
        )
        assertEquals(CapabilityRowState.DISABLED_BY_USER, row)
    }

    @Test
    fun defaultOffIsItsOwnState() {
        val row = PermissionsIntegrationsModel.stateFor(
            decision(
                WorkspaceCapability.GPU_ACCELERATION,
                EffectiveCapabilityState.DISABLED_BY_DEFAULT,
                effectiveIntent = false
            )
        )
        assertEquals(CapabilityRowState.DISABLED_BY_DEFAULT, row)
    }

    @Test
    fun enabledNotificationWithoutGrantWaitsForAndroid() {
        val row = PermissionsIntegrationsModel.stateFor(
            decision(
                WorkspaceCapability.NOTIFICATIONS_OUT,
                EffectiveCapabilityState.ENABLED,
                effectiveIntent = true,
                androidAuthorization = AuthorizationState.NOT_GRANTED
            )
        )
        assertEquals(CapabilityRowState.WAITING_FOR_ANDROID_PERMISSION, row)
    }

    @Test
    fun unknownAuthorizationFailsClosedAsWaiting() {
        val row = PermissionsIntegrationsModel.stateFor(
            decision(
                WorkspaceCapability.NOTIFICATIONS_OUT,
                EffectiveCapabilityState.ENABLED,
                effectiveIntent = true,
                androidAuthorization = AuthorizationState.UNKNOWN
            )
        )
        assertEquals(CapabilityRowState.WAITING_FOR_ANDROID_PERMISSION, row)
    }

    @Test
    fun deniedNotificationIsAndroidPermissionDenied() {
        val row = PermissionsIntegrationsModel.stateFor(
            decision(
                WorkspaceCapability.NOTIFICATIONS_OUT,
                EffectiveCapabilityState.ENABLED,
                effectiveIntent = true,
                androidAuthorization = AuthorizationState.DENIED
            )
        )
        assertEquals(CapabilityRowState.ANDROID_PERMISSION_DENIED, row)
    }

    @Test
    fun permanentDenialOverrideReachesTheRow() {
        val row = PermissionsIntegrationsModel.stateFor(
            decision = decision(
                WorkspaceCapability.NOTIFICATIONS_OUT,
                EffectiveCapabilityState.ENABLED,
                effectiveIntent = true,
                androidAuthorization = AuthorizationState.NOT_GRANTED
            ),
            authorizationOverride = AuthorizationState.DENIED
        )
        assertEquals(CapabilityRowState.ANDROID_PERMISSION_DENIED, row)
    }

    @Test
    fun permissionWaitingOutranksRuntimeDegraded() {
        val row = PermissionsIntegrationsModel.stateFor(
            decision = decision(
                WorkspaceCapability.NOTIFICATIONS_OUT,
                EffectiveCapabilityState.ENABLED,
                effectiveIntent = true,
                androidAuthorization = AuthorizationState.NOT_GRANTED
            ),
            runtime = CapabilityRuntimeSignal.DEGRADED
        )
        assertEquals(CapabilityRowState.WAITING_FOR_ANDROID_PERMISSION, row)
    }

    @Test
    fun runtimeErrorOutranksPermissionWaiting() {
        val row = PermissionsIntegrationsModel.stateFor(
            decision = decision(
                WorkspaceCapability.NOTIFICATIONS_OUT,
                EffectiveCapabilityState.ENABLED,
                effectiveIntent = true,
                androidAuthorization = AuthorizationState.NOT_GRANTED
            ),
            runtime = CapabilityRuntimeSignal.ERROR
        )
        assertEquals(CapabilityRowState.RUNTIME_ERROR, row)
    }

    @Test
    fun grantedNotificationIsEnabled() {
        val row = PermissionsIntegrationsModel.stateFor(
            decision(
                WorkspaceCapability.NOTIFICATIONS_OUT,
                EffectiveCapabilityState.ENABLED,
                effectiveIntent = true,
                androidAuthorization = AuthorizationState.NOT_REQUIRED
            ),
            runtime = CapabilityRuntimeSignal.RUNNING
        )
        assertEquals(CapabilityRowState.ENABLED, row)
    }

    @Test
    fun degradedAndFailedRuntimeAreDistinct() {
        assertEquals(
            CapabilityRowState.RUNTIME_DEGRADED,
            PermissionsIntegrationsModel.stateFor(
                decision(WorkspaceCapability.AUDIO_OUTPUT, EffectiveCapabilityState.RUNNING),
                runtime = CapabilityRuntimeSignal.DEGRADED
            )
        )
        assertEquals(
            CapabilityRowState.RUNTIME_ERROR,
            PermissionsIntegrationsModel.stateFor(
                decision(WorkspaceCapability.AUDIO_OUTPUT, EffectiveCapabilityState.FAILED),
                runtime = CapabilityRuntimeSignal.NONE
            )
        )
    }

    @Test
    fun restartIsCarriedOnTheRowWithoutReplacingTheState() {
        val resolution = WorkspaceAccessPolicy.resolve(
            access = WorkspaceAccessState(profile = WorkspaceAccessProfile.RECOMMENDED),
            featureToggles = mapOf("storage" to false),
            builtinDefaults = mapOf("storage" to true),
            androidState = com.fem.linexa.domain.workspace.access.NoAndroidGates
        )
        val rows = PermissionsIntegrationsModel.rows(
            resolution = resolution,
            restartPending = setOf(WorkspaceCapability.SHARED_STORAGE),
            workspaceRunning = true
        )
        val storage = rows.single { it.capability == WorkspaceCapability.SHARED_STORAGE }
        assertEquals(CapabilityRowState.DISABLED_BY_USER, storage.state)
        assertTrue(storage.restartRequired)
        assertFalse(storage.toggleChecked)
        assertTrue(storage.toggleVisible)
        assertEquals(false, storage.overrideValue)
        assertTrue(storage.hasOverride)
    }

    @Test
    fun restartIsNotReportedWhileTheWorkspaceIsStopped() {
        val resolution = WorkspaceAccessPolicy.resolve(
            access = WorkspaceAccessState(profile = WorkspaceAccessProfile.RECOMMENDED),
            featureToggles = mapOf("storage" to false),
            builtinDefaults = mapOf("storage" to true),
            androidState = com.fem.linexa.domain.workspace.access.NoAndroidGates
        )
        val rows = PermissionsIntegrationsModel.rows(
            resolution = resolution,
            restartPending = setOf(WorkspaceCapability.SHARED_STORAGE),
            workspaceRunning = false
        )
        assertFalse(rows.single { it.capability == WorkspaceCapability.SHARED_STORAGE }.restartRequired)
    }

    @Test
    fun profilePolicyCapabilityNeverRendersASwitch() {
        val resolution = WorkspaceAccessPolicy.resolve(
            access = WorkspaceAccessState(profile = WorkspaceAccessProfile.EXTENDED),
            featureToggles = emptyMap(),
            builtinDefaults = mapOf("storage" to true),
            androidState = com.fem.linexa.domain.workspace.access.NoAndroidGates
        )
        val customBinds = PermissionsIntegrationsModel
            .rows(resolution)
            .single { it.capability == WorkspaceCapability.CUSTOM_BIND_MOUNTS }
        assertFalse(customBinds.toggleVisible)
        assertNull(customBinds.profileDefault)
        assertNull(customBinds.overrideValue)
    }

    @Test
    fun aBuildSupportOverrideWinsOverTheDomainSupport() {
        // GPU: the resolver's build support is IMPLEMENTED, but the shipped APK
        // may lack VirGL binaries. The row must read Unsupported, not Enabled.
        val row = PermissionsIntegrationsModel.rows(
            resolution = WorkspaceAccessPolicy.resolve(
                access = WorkspaceAccessState(profile = WorkspaceAccessProfile.RECOMMENDED),
                featureToggles = mapOf("gpu" to true),
                builtinDefaults = mapOf("gpu" to false),
                androidState = com.fem.linexa.domain.workspace.access.NoAndroidGates
            ),
            supportOverrides = mapOf(
                WorkspaceCapability.GPU_ACCELERATION to CapabilitySupport.UNSUPPORTED
            )
        ).single { it.capability == WorkspaceCapability.GPU_ACCELERATION }
        assertEquals(CapabilityRowState.UNSUPPORTED, row.state)
        assertEquals(CapabilitySupport.UNSUPPORTED, row.support)
    }

    @Test
    fun legacyRowsCarryNoProfileDefaultAndKeepHistoricalToggles() {
        val resolution = WorkspaceAccessPolicy.resolve(
            access = WorkspaceAccessState(),
            featureToggles = mapOf("ssh" to true, "no_such_legacy_key" to false),
            builtinDefaults = mapOf("ssh" to false, "notifications" to true),
            androidState = com.fem.linexa.domain.workspace.access.NoAndroidGates
        )
        assertTrue(resolution.isLegacy)
        val rows = PermissionsIntegrationsModel.rows(resolution)
        val ssh = rows.single { it.capability == WorkspaceCapability.SSH_SERVER }
        assertEquals(CapabilityRowState.ENABLED, ssh.state)
        assertNull(ssh.profileDefault)
        // Legacy keeps the historical merged map: a persisted value is not an
        // "override" relative to a profile, so no override line is claimed.
        assertFalse(ssh.hasOverride)
        assertNull(ssh.overrideValue)
        assertTrue(ssh.toggleVisible)
    }

    @Test
    fun aPendingRestartExpiresOnlyOnARealStoppedToRunningTransition() {
        assertTrue(
            "a fresh start is the restart the note was waiting for",
            restartExpiredOnObservation(wasRunning = false, currentRunning = true)
        )
        assertFalse(
            "re-creating or re-entering the screen while the same process runs must keep the note",
            restartExpiredOnObservation(wasRunning = true, currentRunning = true)
        )
        assertFalse(
            "a stop on its own has not applied anything yet",
            restartExpiredOnObservation(wasRunning = true, currentRunning = false)
        )
        assertFalse(
            restartExpiredOnObservation(wasRunning = false, currentRunning = false)
        )
    }
}
