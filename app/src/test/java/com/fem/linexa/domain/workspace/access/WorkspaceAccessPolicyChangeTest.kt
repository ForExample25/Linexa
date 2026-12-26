package com.fem.linexa.domain.workspace.access

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Profile-change planning is the non-destructive half of ADR-40: it computes
 * what would change, which explicit values would be written, and never mutates
 * or deletes anything by itself.
 */
class WorkspaceAccessPolicyChangeTest {

    private val builtin = AccessFixtures.builtinDefaults
    private val archive = AccessFixtures.archiveDefaults

    private fun plan(
        current: WorkspaceAccessState,
        target: WorkspaceAccessProfile,
        toggles: Map<String, Boolean>,
        clearOverrides: Boolean = false
    ): ProfileChangePlan = WorkspaceAccessPolicy.planProfileChange(
        current = current,
        targetProfile = target,
        featureToggles = toggles,
        builtinDefaults = builtin,
        archiveDefaults = archive,
        clearOverrides = clearOverrides
    )

    @Test
    fun changingProfileKeepsEveryExplicitOverrideAndShowsTheEffectiveDiff() {
        val toggles = linkedMapOf(
            "audio" to true,
            "ssh" to true,
            "camera" to true
        )
        val current = AccessFixtures.access(WorkspaceAccessProfile.RECOMMENDED)

        val result = plan(current, WorkspaceAccessProfile.RESTRICTED, toggles)

        assertEquals("nothing is deleted from storage", toggles, result.persistedToggles)
        assertFalse(result.inferredLegacyOverrides)
        assertEquals(WorkspaceAccessProfile.RESTRICTED, result.target.profile)
        assertEquals(ProfileSource.PERSISTED, result.target.profileSource)
        assertEquals(WorkspaceAccessPolicy.ACCESS_SCHEMA_VERSION, result.target.schemaVersion)
        assertTrue(result.hasChanges)

        val changed = result.changed.map { it.capability }.toSet()
        assertEquals(
            setOf(
                WorkspaceCapability.AUDIO_OUTPUT,
                WorkspaceCapability.CLIPBOARD,
                WorkspaceCapability.NOTIFICATIONS_OUT,
                WorkspaceCapability.SHARED_STORAGE,
                WorkspaceCapability.OPEN_URL,
                WorkspaceCapability.CUSTOM_BIND_MOUNTS
            ),
            changed
        )

        val audio = result.changed.single { it.capability == WorkspaceCapability.AUDIO_OUTPUT }
        assertEquals(EffectiveCapabilityState.ENABLED, audio.before.effective)
        assertEquals(EffectiveCapabilityState.ENABLED, audio.after.effective)
        assertFalse("it was equal to the old default", audio.before.customized)
        assertTrue("it now differs from the new default", audio.after.customized)

        val ssh = result.proposed.decisionFor(WorkspaceCapability.SSH_SERVER)
        assertTrue(ssh.hasOverride)
        assertTrue(ssh.customized)
        assertEquals(EffectiveCapabilityState.ENABLED, ssh.effective)

        assertEquals(mapOf("camera" to true), result.proposed.unrecognizedOverrides)
        assertTrue(
            result.proposed.diagnostics.any {
                it.code == AccessDiagnosticCode.UNKNOWN_FEATURE_OVERRIDE && it.detail == "camera"
            }
        )
        assertFalse(
            result.proposed.diagnostics.any { it.code == AccessDiagnosticCode.LEGACY_OVERRIDES_INFERRED }
        )
    }

    @Test
    fun clearOverridesAppliesEvenWhenTheProfileDoesNotChange() {
        val toggles = linkedMapOf(
            "audio" to false,
            "ssh" to true,
            "camera" to true
        )
        val current = AccessFixtures.access(WorkspaceAccessProfile.RECOMMENDED)

        val result = plan(
            current = current,
            target = WorkspaceAccessProfile.RECOMMENDED,
            toggles = toggles,
            clearOverrides = true
        )

        assertEquals(emptyMap<String, Boolean>(), result.persistedToggles)
        assertFalse(result.inferredLegacyOverrides)
        assertEquals(WorkspaceAccessProfile.RECOMMENDED, result.target.profile)
        assertTrue(result.hasChanges)

        assertEquals(EffectiveCapabilityState.DISABLED_BY_USER, result.current.effectiveFor(WorkspaceCapability.AUDIO_OUTPUT))
        assertEquals(EffectiveCapabilityState.ENABLED, result.proposed.effectiveFor(WorkspaceCapability.AUDIO_OUTPUT))
        assertEquals(EffectiveCapabilityState.ENABLED, result.current.effectiveFor(WorkspaceCapability.SSH_SERVER))
        assertEquals(EffectiveCapabilityState.DISABLED_BY_DEFAULT, result.proposed.effectiveFor(WorkspaceCapability.SSH_SERVER))
        assertTrue(result.proposed.unrecognizedOverrides.isEmpty())

        val changed = result.changed.map { it.capability }.toSet()
        assertEquals(
            setOf(WorkspaceCapability.AUDIO_OUTPUT, WorkspaceCapability.SSH_SERVER),
            changed
        )
    }

    @Test
    fun legacyChangeInfersOnlyValuesThatDifferFromTheLegacyDefaultLayer() {
        val legacyToggles = linkedMapOf(
            "audio" to true,
            "ssh" to false,
            "camera" to true,
            "clipboard" to true,
            "desktop" to false,
            "theme_pack" to true
        )
        // audio and ssh differ from builtin+archive; camera is unknown; the
        // other values are indistinguishable from seeded defaults.
        val current = AccessFixtures.access(WorkspaceAccessProfile.LEGACY)

        val result = plan(current, WorkspaceAccessProfile.RECOMMENDED, legacyToggles)

        assertEquals(
            mapOf("audio" to true, "ssh" to false, "camera" to true),
            result.persistedToggles
        )
        assertTrue(result.inferredLegacyOverrides)
        assertTrue(
            result.proposed.diagnostics.any {
                it.code == AccessDiagnosticCode.LEGACY_OVERRIDES_INFERRED
            }
        )
        assertTrue(
            result.proposed.diagnostics.any {
                it.code == AccessDiagnosticCode.UNKNOWN_FEATURE_OVERRIDE && it.detail == "camera"
            }
        )

        assertEquals(EffectiveCapabilityState.ENABLED, result.proposed.effectiveFor(WorkspaceCapability.AUDIO_OUTPUT))
        assertEquals(
            EffectiveCapabilityState.DISABLED_BY_USER,
            result.proposed.effectiveFor(WorkspaceCapability.SSH_SERVER)
        )
        assertFalse(
            "an explicit true equal to the new default is preserved but not Custom",
            result.proposed.decisionFor(WorkspaceCapability.AUDIO_OUTPUT).customized
        )
        assertFalse(
            "an explicit value equal to the new default is not Custom",
            result.proposed.decisionFor(WorkspaceCapability.SSH_SERVER).customized
        )
        assertFalse(result.proposed.effectiveToggles.containsKey("camera"))
        assertTrue(result.hasChanges)
        assertEquals(
            "audit/profile transitions keep root emulation enabled in every profile",
            setOf(WorkspaceCapability.SSH_SERVER),
            result.changed.map { it.capability }.toSet()
        )
    }

    @Test
    fun legacyClearOverridesDropsInferredValuesAndTheLegacyDiagnostic() {
        val legacyToggles = linkedMapOf(
            "audio" to true,
            "ssh" to false,
            "camera" to true
        )
        val current = AccessFixtures.access(WorkspaceAccessProfile.LEGACY)

        val result = plan(
            current = current,
            target = WorkspaceAccessProfile.RECOMMENDED,
            toggles = legacyToggles,
            clearOverrides = true
        )

        assertEquals(emptyMap<String, Boolean>(), result.persistedToggles)
        assertFalse(result.inferredLegacyOverrides)
        assertFalse(
            result.proposed.diagnostics.any {
                it.code == AccessDiagnosticCode.LEGACY_OVERRIDES_INFERRED
            }
        )
        assertEquals(EffectiveCapabilityState.ENABLED, result.proposed.effectiveFor(WorkspaceCapability.AUDIO_OUTPUT))
        assertEquals(
            EffectiveCapabilityState.DISABLED_BY_DEFAULT,
            result.proposed.effectiveFor(WorkspaceCapability.SSH_SERVER)
        )
        assertFalse(result.proposed.effectiveToggles.containsKey("camera"))
        // Root-first: the effective defaults now agree, so clearing the
        // persisted map changes no capability and removes no root trust.
        assertFalse("nothing differs from the Recommended defaults", result.hasChanges)
        assertTrue(result.changed.isEmpty())
        assertFalse(
            "root emulation is the default identity in every profile and never changes",
            result.changed.map { it.capability }.toSet().contains(WorkspaceCapability.ROOT_EMULATION)
        )
    }

    @Test
    fun aNoOpProfileChangeKeepsThePersistedMapExactly() {
        val toggles = linkedMapOf("audio" to false)
        val current = AccessFixtures.access(WorkspaceAccessProfile.RECOMMENDED)

        val result = plan(current, WorkspaceAccessProfile.RECOMMENDED, toggles)

        assertEquals(toggles, result.persistedToggles)
        assertFalse(result.inferredLegacyOverrides)
        assertFalse(result.hasChanges)
        assertTrue(result.changed.isEmpty())
        assertEquals(result.current.effectiveToggles, result.proposed.effectiveToggles)
    }

    @Test
    fun anExplicitFalseEqualToTheDefaultIsPreservedAsAnOverride() {
        val toggles = mapOf("ssh" to false)
        val current = AccessFixtures.access(WorkspaceAccessProfile.RECOMMENDED)

        val result = plan(current, WorkspaceAccessProfile.RESTRICTED, toggles)

        assertEquals(toggles, result.persistedToggles)
        val ssh = result.proposed.decisionFor(WorkspaceCapability.SSH_SERVER)
        assertTrue("the false is still explicit", ssh.hasOverride)
        assertFalse("it equals the Restricted default", ssh.customized)
        assertEquals(EffectiveCapabilityState.DISABLED_BY_USER, ssh.effective)
        assertTrue(
            "the profile change itself defaults other integrations differently",
            result.hasChanges
        )
    }

    @Test
    fun planningNeverMutatesTheInputsAndCarriesTheCurrentResult() {
        val toggles = linkedMapOf("audio" to false, "camera" to true)
        val togglesCopy = LinkedHashMap(toggles)
        val current = AccessFixtures.access(WorkspaceAccessProfile.RESTRICTED)
        val currentCopy = current.copy()

        val result = plan(current, WorkspaceAccessProfile.RECOMMENDED, toggles)

        assertEquals(togglesCopy, toggles)
        assertEquals(currentCopy, current)
        assertEquals(current, result.from)
        assertEquals(WorkspaceAccessPolicy.resolve(
            access = current,
            featureToggles = toggles,
            builtinDefaults = builtin,
            archiveDefaults = archive
        ), result.current)
    }

    @Test
    fun changingToExtendedPreservesOverridesAndKeepsDesktopCapabilityDriven() {
        val toggles = linkedMapOf("ssh" to true)
        val current = AccessFixtures.access(WorkspaceAccessProfile.RECOMMENDED)

        val result = WorkspaceAccessPolicy.planProfileChange(
            current = current,
            targetProfile = WorkspaceAccessProfile.EXTENDED,
            featureToggles = toggles,
            builtinDefaults = builtin,
            archiveDefaults = archive,
            capabilityDefaults = mapOf(WorkspaceCapability.DESKTOP to true)
        )

        assertEquals(toggles, result.persistedToggles)
        assertEquals(WorkspaceAccessProfile.EXTENDED, result.target.profile)
        assertEquals(EffectiveCapabilityState.ENABLED, result.proposed.effectiveFor(WorkspaceCapability.DESKTOP))
        assertFalse(result.proposed.decisionFor(WorkspaceCapability.DESKTOP).customized)
        assertFalse(
            "a profile change must not alter the capability-driven Desktop decision",
            result.changed.any { it.capability == WorkspaceCapability.DESKTOP }
        )
    }
}
