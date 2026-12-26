package com.fem.linexa.domain.workspace.access

import com.fem.linexa.data.WorkspaceContent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The capability registry is the single source of truth for what a capability
 * is, whether it exists, how it is governed and when a change applies. These
 * tests pin the whole table so adding a capability, or quietly promoting a
 * planned one to "working", is a deliberate, reviewed edit.
 */
class CapabilityPolicyRegistryTest {

    @Test
    fun everyCapabilityHasExactlyOnePolicy() {
        val capabilities = CapabilityPolicies.all.map { it.capability }
        assertEquals(
            "the registry must cover every enum entry exactly once",
            WorkspaceCapability.entries.toSet(),
            capabilities.toSet()
        )
        assertEquals("no duplicate policy entries", WorkspaceCapability.entries.size, capabilities.size)

        WorkspaceCapability.entries.forEach { capability ->
            assertEquals(capability, CapabilityPolicies.of(capability).capability)
        }
    }

    @Test
    fun theFeatureIdVocabularyMatchesTheShippedFeatureCatalog() {
        val registryFeatureIds = CapabilityPolicies.all
            .mapNotNull { it.capability.featureId }
            .toSet()

        assertEquals(AccessFixtures.toggleFeatureIds, registryFeatureIds)
        assertEquals(
            "every shipped feature toggle must map to exactly one capability",
            WorkspaceContent.builtinFeatureDefaults.keys,
            registryFeatureIds
        )
    }

    @Test
    fun onlyFeatureToggleCapabilitiesCarryAFeatureId() {
        CapabilityPolicies.all.forEach { policy ->
            val hasFeatureId = policy.capability.featureId != null
            assertEquals(
                "${policy.capability} governance/feature-id mismatch",
                policy.governance == CapabilityGovernance.FEATURE_TOGGLE,
                hasFeatureId
            )
            if (hasFeatureId) {
                val featureId = policy.capability.featureId!!
                assertEquals(policy, CapabilityPolicies.forFeatureId(featureId))
                assertEquals(policy.capability, WorkspaceCapability.forFeatureId(featureId))
            }
        }

        assertNull("an unknown feature id is not a capability", CapabilityPolicies.forFeatureId("camera"))
        assertNull(CapabilityPolicies.forFeatureId(null))
        assertNull(WorkspaceCapability.forFeatureId("camera"))
        assertNull(WorkspaceCapability.forFeatureId(""))
        assertNull(WorkspaceCapability.forFeatureId(null))
    }

    @Test
    fun theFullPolicyTableIsPinned() {
        val expected = mapOf(
            WorkspaceCapability.SHARED_STORAGE to CapabilityPolicy(
                capability = WorkspaceCapability.SHARED_STORAGE,
                governance = CapabilityGovernance.FEATURE_TOGGLE,
                support = CapabilitySupport.IMPLEMENTED,
                applyPolicy = CapabilityApplyPolicy.WORKSPACE_RESTART,
                requiresAndroidAuthorization = false,
                sensitive = true
            ),
            WorkspaceCapability.CLIPBOARD to CapabilityPolicy(
                capability = WorkspaceCapability.CLIPBOARD,
                governance = CapabilityGovernance.FEATURE_TOGGLE,
                support = CapabilitySupport.IMPLEMENTED,
                applyPolicy = CapabilityApplyPolicy.LIVE,
                requiresAndroidAuthorization = false,
                sensitive = true
            ),
            WorkspaceCapability.AUDIO_OUTPUT to CapabilityPolicy(
                capability = WorkspaceCapability.AUDIO_OUTPUT,
                governance = CapabilityGovernance.FEATURE_TOGGLE,
                support = CapabilitySupport.IMPLEMENTED,
                applyPolicy = CapabilityApplyPolicy.LIVE,
                requiresAndroidAuthorization = false,
                sensitive = false
            ),
            WorkspaceCapability.NOTIFICATIONS_OUT to CapabilityPolicy(
                capability = WorkspaceCapability.NOTIFICATIONS_OUT,
                governance = CapabilityGovernance.FEATURE_TOGGLE,
                support = CapabilitySupport.IMPLEMENTED,
                applyPolicy = CapabilityApplyPolicy.LIVE,
                requiresAndroidAuthorization = true,
                sensitive = false
            ),
            WorkspaceCapability.OPEN_URL to CapabilityPolicy(
                capability = WorkspaceCapability.OPEN_URL,
                governance = CapabilityGovernance.FEATURE_TOGGLE,
                support = CapabilitySupport.IMPLEMENTED,
                applyPolicy = CapabilityApplyPolicy.LIVE,
                requiresAndroidAuthorization = false,
                sensitive = false
            ),
            WorkspaceCapability.SSH_SERVER to CapabilityPolicy(
                capability = WorkspaceCapability.SSH_SERVER,
                governance = CapabilityGovernance.FEATURE_TOGGLE,
                support = CapabilitySupport.IMPLEMENTED,
                applyPolicy = CapabilityApplyPolicy.SERVICE_RESTART,
                requiresAndroidAuthorization = false,
                sensitive = true
            ),
            WorkspaceCapability.DESKTOP to CapabilityPolicy(
                capability = WorkspaceCapability.DESKTOP,
                governance = CapabilityGovernance.FEATURE_TOGGLE,
                support = CapabilitySupport.IMPLEMENTED,
                applyPolicy = CapabilityApplyPolicy.SERVICE_RESTART,
                requiresAndroidAuthorization = false,
                sensitive = true
            ),
            WorkspaceCapability.GPU_ACCELERATION to CapabilityPolicy(
                capability = WorkspaceCapability.GPU_ACCELERATION,
                governance = CapabilityGovernance.FEATURE_TOGGLE,
                support = CapabilitySupport.IMPLEMENTED,
                applyPolicy = CapabilityApplyPolicy.WORKSPACE_RESTART,
                requiresAndroidAuthorization = false,
                sensitive = false
            ),
            WorkspaceCapability.NETWORK_HOST to CapabilityPolicy(
                capability = WorkspaceCapability.NETWORK_HOST,
                governance = CapabilityGovernance.INFORMATIONAL,
                support = CapabilitySupport.IMPLEMENTED,
                applyPolicy = CapabilityApplyPolicy.UNSUPPORTED,
                requiresAndroidAuthorization = false,
                sensitive = false
            ),
            WorkspaceCapability.ROOT_EMULATION to CapabilityPolicy(
                capability = WorkspaceCapability.ROOT_EMULATION,
                governance = CapabilityGovernance.PROFILE_POLICY,
                support = CapabilitySupport.IMPLEMENTED,
                applyPolicy = CapabilityApplyPolicy.WORKSPACE_RESTART,
                requiresAndroidAuthorization = false,
                sensitive = true
            ),
            WorkspaceCapability.CUSTOM_BIND_MOUNTS to CapabilityPolicy(
                capability = WorkspaceCapability.CUSTOM_BIND_MOUNTS,
                governance = CapabilityGovernance.PROFILE_POLICY,
                support = CapabilitySupport.PARTIAL,
                applyPolicy = CapabilityApplyPolicy.WORKSPACE_RESTART,
                requiresAndroidAuthorization = false,
                sensitive = true
            ),
            WorkspaceCapability.BACKGROUND_SERVICES to CapabilityPolicy(
                capability = WorkspaceCapability.BACKGROUND_SERVICES,
                governance = CapabilityGovernance.INFORMATIONAL,
                support = CapabilitySupport.PARTIAL,
                applyPolicy = CapabilityApplyPolicy.UNSUPPORTED,
                requiresAndroidAuthorization = false,
                sensitive = false
            ),
            WorkspaceCapability.AUDIO_INPUT to CapabilityPolicy(
                capability = WorkspaceCapability.AUDIO_INPUT,
                governance = CapabilityGovernance.FEATURE_TOGGLE,
                support = CapabilitySupport.IMPLEMENTED,
                applyPolicy = CapabilityApplyPolicy.LIVE,
                requiresAndroidAuthorization = true,
                sensitive = true
            ),
            WorkspaceCapability.BLUETOOTH_SCAN to CapabilityPolicy(
                capability = WorkspaceCapability.BLUETOOTH_SCAN,
                governance = CapabilityGovernance.UNSUPPORTED,
                support = CapabilitySupport.PLANNED,
                applyPolicy = CapabilityApplyPolicy.ANDROID_PERMISSION_FLOW,
                requiresAndroidAuthorization = true,
                sensitive = true
            ),
            WorkspaceCapability.BLUETOOTH_CONNECT to CapabilityPolicy(
                capability = WorkspaceCapability.BLUETOOTH_CONNECT,
                governance = CapabilityGovernance.UNSUPPORTED,
                support = CapabilitySupport.PLANNED,
                applyPolicy = CapabilityApplyPolicy.ANDROID_PERMISSION_FLOW,
                requiresAndroidAuthorization = true,
                sensitive = true
            ),
            WorkspaceCapability.BLUETOOTH_ADVERTISE to CapabilityPolicy(
                capability = WorkspaceCapability.BLUETOOTH_ADVERTISE,
                governance = CapabilityGovernance.UNSUPPORTED,
                support = CapabilitySupport.PLANNED,
                applyPolicy = CapabilityApplyPolicy.ANDROID_PERMISSION_FLOW,
                requiresAndroidAuthorization = true,
                sensitive = true
            ),
            WorkspaceCapability.LOCATION to CapabilityPolicy(
                capability = WorkspaceCapability.LOCATION,
                governance = CapabilityGovernance.UNSUPPORTED,
                support = CapabilitySupport.PLANNED,
                applyPolicy = CapabilityApplyPolicy.ANDROID_PERMISSION_FLOW,
                requiresAndroidAuthorization = true,
                sensitive = true
            ),
            WorkspaceCapability.CAMERA to CapabilityPolicy(
                capability = WorkspaceCapability.CAMERA,
                governance = CapabilityGovernance.UNSUPPORTED,
                support = CapabilitySupport.UNSUPPORTED,
                applyPolicy = CapabilityApplyPolicy.UNSUPPORTED,
                requiresAndroidAuthorization = false,
                sensitive = false
            ),
            WorkspaceCapability.USB to CapabilityPolicy(
                capability = WorkspaceCapability.USB,
                governance = CapabilityGovernance.UNSUPPORTED,
                support = CapabilitySupport.UNSUPPORTED,
                applyPolicy = CapabilityApplyPolicy.UNSUPPORTED,
                requiresAndroidAuthorization = false,
                sensitive = false
            )
        )

        assertEquals(expected.keys, CapabilityPolicies.all.map { it.capability }.toSet())
        expected.forEach { (capability, policy) ->
            assertEquals("policy for $capability", policy, CapabilityPolicies.of(capability))
        }
    }

    @Test
    fun onlyNotificationsAndMicrophoneRequireAndroidAuthorizationAmongImplementedCapabilities() {
        val implementedWithAndroidGate = CapabilityPolicies.all
            .filter { it.support == CapabilitySupport.IMPLEMENTED }
            .filter { it.requiresAndroidAuthorization }
            .map { it.capability }
            .toSet()

        assertEquals(
            setOf(WorkspaceCapability.NOTIFICATIONS_OUT, WorkspaceCapability.AUDIO_INPUT),
            implementedWithAndroidGate
        )
    }

    @Test
    fun plannedAndUnsupportedCapabilitiesNeverExposeAToggle() {
        CapabilityPolicies.all.forEach { policy ->
            if (policy.support == CapabilitySupport.PLANNED ||
                policy.support == CapabilitySupport.UNSUPPORTED
            ) {
                assertNull("${policy.capability} must not have a feature toggle", policy.capability.featureId)
                assertEquals(
                    "${policy.capability} must not claim a governance mode that could enable it",
                    CapabilityGovernance.UNSUPPORTED,
                    policy.governance
                )
            }
        }

        assertEquals(
            "camera cannot be supported until a future feasibility audit proves a userspace path",
            CapabilitySupport.UNSUPPORTED,
            CapabilityPolicies.of(WorkspaceCapability.CAMERA).support
        )
        assertEquals(
            CapabilitySupport.UNSUPPORTED,
            CapabilityPolicies.of(WorkspaceCapability.USB).support
        )
        assertEquals(
            CapabilityApplyPolicy.UNSUPPORTED,
            CapabilityPolicies.of(WorkspaceCapability.CAMERA).applyPolicy
        )
        assertEquals(
            CapabilityApplyPolicy.UNSUPPORTED,
            CapabilityPolicies.of(WorkspaceCapability.USB).applyPolicy
        )
    }

    @Test
    fun profilePolicyRowsArePinned() {
        val profilePolicy = CapabilityPolicies.all
            .filter { it.governance == CapabilityGovernance.PROFILE_POLICY }

        assertEquals(
            listOf(WorkspaceCapability.ROOT_EMULATION, WorkspaceCapability.CUSTOM_BIND_MOUNTS),
            profilePolicy.map { it.capability }
        )
        assertEquals(CapabilitySupport.IMPLEMENTED, CapabilityPolicies.of(WorkspaceCapability.ROOT_EMULATION).support)
        assertEquals(CapabilitySupport.PARTIAL, CapabilityPolicies.of(WorkspaceCapability.CUSTOM_BIND_MOUNTS).support)
        profilePolicy.forEach { policy ->
            assertEquals(CapabilityApplyPolicy.WORKSPACE_RESTART, policy.applyPolicy)
            assertNull(policy.capability.featureId)
            assertTrue(policy.sensitive)
        }
    }

    @Test
    fun informationalRowsHaveNoToggleAndNoApplyPath() {
        val informational = CapabilityPolicies.all
            .filter { it.governance == CapabilityGovernance.INFORMATIONAL }

        assertEquals(
            setOf(WorkspaceCapability.NETWORK_HOST, WorkspaceCapability.BACKGROUND_SERVICES),
            informational.map { it.capability }.toSet()
        )
        informational.forEach { policy ->
            assertNull(policy.capability.featureId)
            assertEquals(
                "${policy.capability} is status-only",
                CapabilityApplyPolicy.UNSUPPORTED,
                policy.applyPolicy
            )
        }
        assertEquals(
            CapabilitySupport.IMPLEMENTED,
            CapabilityPolicies.of(WorkspaceCapability.NETWORK_HOST).support
        )
        assertEquals(
            CapabilitySupport.PARTIAL,
            CapabilityPolicies.of(WorkspaceCapability.BACKGROUND_SERVICES).support
        )
    }

    @Test
    fun capabilityIdsAreStableUniqueAndTotal() {
        val expectedIds = mapOf(
            WorkspaceCapability.SHARED_STORAGE to "shared_storage",
            WorkspaceCapability.CLIPBOARD to "clipboard",
            WorkspaceCapability.AUDIO_OUTPUT to "audio_output",
            WorkspaceCapability.NOTIFICATIONS_OUT to "notifications_out",
            WorkspaceCapability.OPEN_URL to "open_url",
            WorkspaceCapability.SSH_SERVER to "ssh_server",
            WorkspaceCapability.DESKTOP to "desktop",
            WorkspaceCapability.GPU_ACCELERATION to "gpu_acceleration",
            WorkspaceCapability.NETWORK_HOST to "network_host",
            WorkspaceCapability.ROOT_EMULATION to "root_emulation",
            WorkspaceCapability.CUSTOM_BIND_MOUNTS to "custom_bind_mounts",
            WorkspaceCapability.BACKGROUND_SERVICES to "background_services",
            WorkspaceCapability.AUDIO_INPUT to "audio_input",
            WorkspaceCapability.BLUETOOTH_SCAN to "bluetooth_scan",
            WorkspaceCapability.BLUETOOTH_CONNECT to "bluetooth_connect",
            WorkspaceCapability.BLUETOOTH_ADVERTISE to "bluetooth_advertise",
            WorkspaceCapability.LOCATION to "location",
            WorkspaceCapability.CAMERA to "camera",
            WorkspaceCapability.USB to "usb"
        )

        assertEquals(expectedIds, WorkspaceCapability.entries.associateWith { it.id })
        assertEquals("capability ids must be unique", expectedIds.size, expectedIds.values.toSet().size)
        WorkspaceCapability.entries.forEach { capability ->
            assertEquals(capability, WorkspaceCapability.fromId(capability.id))
            assertEquals(capability, WorkspaceCapability.fromId("  ${capability.id.uppercase()}  "))
        }
        assertNull(WorkspaceCapability.fromId(null))
        assertNull(WorkspaceCapability.fromId(""))
        assertNull(WorkspaceCapability.fromId("network"))
        assertNull(WorkspaceCapability.fromId("root"))
    }

    @Test
    fun sensitiveRowsArePinned() {
        val sensitive = CapabilityPolicies.all
            .filter { it.sensitive }
            .map { it.capability }
            .toSet()

        assertEquals(
            setOf(
                WorkspaceCapability.SHARED_STORAGE,
                WorkspaceCapability.CLIPBOARD,
                WorkspaceCapability.SSH_SERVER,
                WorkspaceCapability.DESKTOP,
                WorkspaceCapability.ROOT_EMULATION,
                WorkspaceCapability.CUSTOM_BIND_MOUNTS,
                WorkspaceCapability.AUDIO_INPUT,
                WorkspaceCapability.BLUETOOTH_SCAN,
                WorkspaceCapability.BLUETOOTH_CONNECT,
                WorkspaceCapability.BLUETOOTH_ADVERTISE,
                WorkspaceCapability.LOCATION
            ),
            sensitive
        )
        assertFalse(CapabilityPolicies.of(WorkspaceCapability.USB).sensitive)
        assertFalse(CapabilityPolicies.of(WorkspaceCapability.CAMERA).sensitive)
    }
}
