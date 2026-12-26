package com.fem.linexa.domain.workspace.access

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Root-first terminal policy: guest root emulation is the default interactive
 * terminal identity in every workspace profile. It remains guest UID 0 inside
 * PRoot, not Android root, and grants no host privilege. Profiles continue to
 * gate optional integrations (audio, clipboard, SSH, binds, GPU).
 */
class RootEmulationPolicyTest {

    @Test
    fun everyProfileAllowsGuestRootEmulation() {
        WorkspaceAccessProfile.entries.forEach { profile ->
            assertTrue(
                "$profile must allow the root-first default terminal identity",
                WorkspaceAccessPolicy.rootEmulationAllowed(profile)
            )
        }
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
    fun resolutionEnablesRootEmulationForEveryProfile() {
        for (profile in WorkspaceAccessProfile.entries) {
            val result = WorkspaceAccessPolicy.resolve(
                access = WorkspaceAccessState(profile = profile),
                featureToggles = emptyMap(),
                builtinDefaults = emptyMap()
            )
            assertEquals(
                "$profile must resolve root emulation as the default terminal capability",
                EffectiveCapabilityState.ENABLED,
                result.effectiveFor(WorkspaceCapability.ROOT_EMULATION)
            )
        }
    }
}
