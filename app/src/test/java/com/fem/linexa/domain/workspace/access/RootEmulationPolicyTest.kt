package com.fem.linexa.domain.workspace.access

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * emulated root is a permission-profile decision, not a guest
 * feature toggle and not a UI-only restriction. A Restricted or Recommended
 * workspace must never start a root-emulated session or the sudo mailbox;
 * only an explicitly selected Extended workspace (and pre-profile Legacy
 * workspaces, which keep their historic trust) may do so.
 */
class RootEmulationPolicyTest {

    @Test
    fun onlyExtendedAndLegacyAllowRootEmulation() {
        assertFalse(
            WorkspaceAccessPolicy.rootEmulationAllowed(WorkspaceAccessProfile.RESTRICTED)
        )
        assertFalse(
            WorkspaceAccessPolicy.rootEmulationAllowed(WorkspaceAccessProfile.RECOMMENDED)
        )
        assertTrue(
            WorkspaceAccessPolicy.rootEmulationAllowed(WorkspaceAccessProfile.EXTENDED)
        )
        assertTrue(
            WorkspaceAccessPolicy.rootEmulationAllowed(WorkspaceAccessProfile.LEGACY)
        )
    }

    @Test
    fun rootEmulationIsAProfilePolicyNotABypassToggle() {
        val policy = CapabilityPolicies.of(WorkspaceCapability.ROOT_EMULATION)
        assertEquals(CapabilityGovernance.PROFILE_POLICY, policy.governance)
        assertEquals(CapabilitySupport.IMPLEMENTED, policy.support)
        assertEquals(CapabilityApplyPolicy.WORKSPACE_RESTART, policy.applyPolicy)
        assertTrue(policy.sensitive)
        assertNull(WorkspaceCapability.ROOT_EMULATION.featureId)
        assertFalse(policy.requiresAndroidAuthorization)
    }

    @Test
    fun resolutionDeniesRootEmulationToRestrictedAndRecommended() {
        for (profile in listOf(
            WorkspaceAccessProfile.RESTRICTED,
            WorkspaceAccessProfile.RECOMMENDED
        )) {
            val result = WorkspaceAccessPolicy.resolve(
                access = WorkspaceAccessState(profile = profile),
                featureToggles = emptyMap(),
                builtinDefaults = emptyMap()
            )
            assertEquals(
                "$profile must not gain emulated root",
                EffectiveCapabilityState.DENIED_BY_PROFILE,
                result.effectiveFor(WorkspaceCapability.ROOT_EMULATION)
            )
        }
    }

    @Test
    fun resolutionEnablesRootEmulationOnlyForExtended() {
        val result = WorkspaceAccessPolicy.resolve(
            access = WorkspaceAccessState(profile = WorkspaceAccessProfile.EXTENDED),
            featureToggles = emptyMap(),
            builtinDefaults = emptyMap()
        )
        assertEquals(
            EffectiveCapabilityState.ENABLED,
            result.effectiveFor(WorkspaceCapability.ROOT_EMULATION)
        )
    }
}
