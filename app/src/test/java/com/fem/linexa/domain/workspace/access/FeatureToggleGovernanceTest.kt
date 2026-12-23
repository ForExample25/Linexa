package com.fem.linexa.domain.workspace.access

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * the single guard that keeps a switch from writing a capability the
 * profile owns, or one this build cannot provide.
 */
class FeatureToggleGovernanceTest {

    @Test
    fun everyImplementedToggleGovernedFeatureIsWritable() {
        val ids = CapabilityPolicies.all
            .filter { it.governance == CapabilityGovernance.FEATURE_TOGGLE }
            .filter { it.support == CapabilitySupport.IMPLEMENTED || it.support == CapabilitySupport.PARTIAL }
            .mapNotNull { it.capability.featureId }
        assertTrue(ids.isNotEmpty())
        ids.forEach { id ->
            assertTrue("$id must be toggleable", FeatureToggleGovernance.canToggle(id))
        }
    }

    @Test
    fun customBindMountsIsProfilePolicyAndNeverGetsABypassToggle() {
        assertEquals(
            FeatureToggleRefusal.NOT_TOGGLE_GOVERNED,
            FeatureToggleGovernance.refusalFor("custom_bind_mounts")
        )
        // The capability id is accepted as well, so a caller cannot slip past
        // the guard by using a different vocabulary.
        assertEquals(
            FeatureToggleRefusal.NOT_TOGGLE_GOVERNED,
            FeatureToggleGovernance.refusalFor(WorkspaceCapability.CUSTOM_BIND_MOUNTS.id)
        )
        assertFalse(FeatureToggleGovernance.canToggle("custom_bind_mounts"))
        assertNull(FeatureToggleGovernance.applyPolicyFor("custom_bind_mounts"))
    }

    @Test
    fun plannedHardwareIsRefusedAsNotSupported() {
        assertEquals(
            FeatureToggleRefusal.NOT_SUPPORTED,
            FeatureToggleGovernance.refusalFor("bluetooth_scan")
        )
        assertEquals(
            FeatureToggleRefusal.NOT_SUPPORTED,
            FeatureToggleGovernance.refusalFor("location")
        )
        assertEquals(
            FeatureToggleRefusal.NOT_SUPPORTED,
            FeatureToggleGovernance.refusalFor("camera")
        )
    }

    @Test
    fun informationalCapabilitiesAreNotToggles() {
        assertEquals(
            FeatureToggleRefusal.NOT_TOGGLE_GOVERNED,
            FeatureToggleGovernance.refusalFor("network_host")
        )
        assertEquals(
            FeatureToggleRefusal.NOT_TOGGLE_GOVERNED,
            FeatureToggleGovernance.refusalFor("background_services")
        )
    }

    @Test
    fun unknownOrMissingIdsAreRefused() {
        assertEquals(
            FeatureToggleRefusal.UNKNOWN_CAPABILITY,
            FeatureToggleGovernance.refusalFor(null)
        )
        assertEquals(
            FeatureToggleRefusal.UNKNOWN_CAPABILITY,
            FeatureToggleGovernance.refusalFor("")
        )
        assertEquals(
            FeatureToggleRefusal.UNKNOWN_CAPABILITY,
            FeatureToggleGovernance.refusalFor("definitely_not_a_capability")
        )
    }

    @Test
    fun applyPolicyIsOnlyReportedForRealToggles() {
        assertEquals(
            CapabilityApplyPolicy.WORKSPACE_RESTART,
            FeatureToggleGovernance.applyPolicyFor("storage")
        )
        assertEquals(
            CapabilityApplyPolicy.LIVE,
            FeatureToggleGovernance.applyPolicyFor("notifications")
        )
        assertEquals(
            CapabilityApplyPolicy.SERVICE_RESTART,
            FeatureToggleGovernance.applyPolicyFor("ssh")
        )
        assertNull(FeatureToggleGovernance.applyPolicyFor("not_a_capability"))
    }

    @Test
    fun aRestartIsOnlyRequiredForAChangeMadeWhileRunning() {
        assertTrue(
            FeatureToggleGovernance.restartRequiredAfterToggle("storage", workspaceRunning = true)
        )
        assertFalse(
            "a stopped workspace applies the value on its next start",
            FeatureToggleGovernance.restartRequiredAfterToggle("storage", workspaceRunning = false)
        )
    }

    @Test
    fun onlyWorkspaceRestartPoliciesLeaveAPendingRestart() {
        assertFalse(
            "a LIVE change is already applied",
            FeatureToggleGovernance.restartRequiredAfterToggle("notifications", true)
        )
        assertFalse(
            "a SERVICE_RESTART is handled by the service, not a workspace restart",
            FeatureToggleGovernance.restartRequiredAfterToggle("ssh", true)
        )
        assertFalse(
            "custom binds are profile policy, so no workspace toggle can queue a restart",
            FeatureToggleGovernance.restartRequiredAfterToggle("custom_bind_mounts", true)
        )
        assertFalse(
            FeatureToggleGovernance.restartRequiredAfterToggle("not_a_capability", true)
        )
    }
}
