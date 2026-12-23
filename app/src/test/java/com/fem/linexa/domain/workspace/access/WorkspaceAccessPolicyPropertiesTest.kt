package com.fem.linexa.domain.workspace.access

import com.fem.linexa.data.resolveFeatureToggles
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Exhaustive, table-driven checks for the parts of the resolver where a
 * single missed combination would be a security or compatibility regression.
 *
 *  deliberately does not add a property-testing dependency; enumerating
 * the finite toggle space is deterministic, fast, and leaves the exact failing
 * combination in the JUnit failure message.
 */
class WorkspaceAccessPolicyPropertiesTest {

    private val builtin = AccessFixtures.builtinDefaults
    private val archive = AccessFixtures.archiveDefaults
    private val togglePolicies = CapabilityPolicies.all
        .filter { it.governance == CapabilityGovernance.FEATURE_TOGGLE }
    private val toggleFeatureIds = togglePolicies.mapNotNull { it.capability.featureId }

    private fun everyToggleMap(): List<Map<String, Boolean>> =
        (0 until (1 shl toggleFeatureIds.size)).map { mask ->
            linkedMapOf<String, Boolean>().apply {
                toggleFeatureIds.forEachIndexed { index, featureId ->
                    this[featureId] = (mask shr index) and 1 == 1
                }
            }
        }

    @Test
    fun legacyAlwaysEqualsTheHistoricalMergeAndClaimsNoOverrides() {
        val base = resolveFeatureToggles(builtin, archive)

        everyToggleMap().forEach { toggles ->
            val result = AccessFixtures.resolve(
                WorkspaceAccessProfile.LEGACY,
                featureToggles = toggles
            )
            val expected = resolveFeatureToggles(base, toggles)

            assertEquals("Legacy effective map for $toggles", expected, result.effectiveToggles)
            assertTrue("Legacy never reports explicit overrides", result.overrides.isEmpty())
            assertTrue("Legacy never diagnoses unknown keys", result.unrecognizedOverrides.isEmpty())
            assertFalse("Legacy never becomes Custom", result.customized)

            togglePolicies.forEach { policy ->
                val featureId = policy.capability.featureId!!
                val decision = result.decisionFor(policy.capability)
                assertEquals(
                    "Legacy intent for $featureId",
                    toggles.getValue(featureId),
                    decision.effectiveIntent
                )
                assertFalse(decision.hasOverride)
                assertFalse(decision.customized)
            }
        }
    }

    @Test
    fun profiledResolutionFollowsTheDocumentedPrecedenceForEveryCombination() {
        AccessFixtures.nonLegacyProfiles.forEach { profile ->
            val defaults = WorkspaceAccessPolicy.profileDefaults(profile)

            togglePolicies.forEach { policy ->
                val featureId = policy.capability.featureId!!
                listOf(null, true, false).forEach { persisted ->
                    val toggles = if (persisted == null) {
                        emptyMap()
                    } else {
                        mapOf(featureId to persisted)
                    }
                    val capabilityDefaults = if (policy.capability == WorkspaceCapability.DESKTOP) {
                        mapOf(WorkspaceCapability.DESKTOP to true)
                    } else {
                        emptyMap()
                    }
                    val result = AccessFixtures.resolve(
                        profile = profile,
                        featureToggles = toggles,
                        capabilityDefaults = capabilityDefaults
                    )
                    val decision = result.decisionFor(policy.capability)
                    val profileDefault = defaults[featureId]
                    val capabilityDefault = capabilityDefaults[policy.capability]
                    val expectedIntent = persisted ?: profileDefault ?: capabilityDefault ?: false

                    assertEquals(
                        "$profile/$featureId/$persisted intent",
                        expectedIntent,
                        decision.effectiveIntent
                    )
                    assertEquals(
                        "$profile/$featureId/$persisted effective map",
                        expectedIntent,
                        result.effectiveToggles.getValue(featureId)
                    )
                    assertEquals(
                        "$profile/$featureId/$persisted hasOverride",
                        persisted != null,
                        decision.hasOverride
                    )
                    assertEquals(
                        "$profile/$featureId/$persisted customized",
                        persisted != null && profileDefault != null && persisted != profileDefault,
                        decision.customized
                    )
                }
            }
        }
    }

    @Test
    fun corruptAccessBlocksAlwaysResolveToLegacyAndNeverGainAccess() {
        val corrupt = listOf(
            emptyMap(),
            mapOf(WorkspaceAccessPolicy.KEY_PROFILE to WorkspaceAccessProfile.EXTENDED.id),
            mapOf(WorkspaceAccessPolicy.KEY_SCHEMA to ""),
            mapOf(
                WorkspaceAccessPolicy.KEY_SCHEMA to "2",
                WorkspaceAccessPolicy.KEY_PROFILE to WorkspaceAccessProfile.EXTENDED.id
            ),
            mapOf(
                WorkspaceAccessPolicy.KEY_SCHEMA to "1.0",
                WorkspaceAccessPolicy.KEY_PROFILE to WorkspaceAccessProfile.EXTENDED.id
            ),
            mapOf(WorkspaceAccessPolicy.KEY_SCHEMA to "1"),
            mapOf(
                WorkspaceAccessPolicy.KEY_SCHEMA to "1",
                WorkspaceAccessPolicy.KEY_PROFILE to "root"
            ),
            mapOf(
                WorkspaceAccessPolicy.KEY_SCHEMA to "1",
                WorkspaceAccessPolicy.KEY_PROFILE to "recommended-corrupt"
            )
        )
        val base = resolveFeatureToggles(builtin, archive)

        corrupt.forEach { attributes ->
            val state = WorkspaceAccessPolicy.fromAttributes(attributes)
            assertTrue("$attributes must resolve as Legacy", state.isLegacy)
            everyToggleMap().forEach { toggles ->
                val result = WorkspaceAccessPolicy.resolve(
                    access = state,
                    featureToggles = toggles,
                    builtinDefaults = builtin,
                    archiveDefaults = archive
                )
                assertEquals(
                    "corrupt block $attributes with $toggles",
                    resolveFeatureToggles(base, toggles),
                    result.effectiveToggles
                )
                assertEquals(WorkspaceAccessProfile.LEGACY, result.profile)
                assertFalse(result.customized)
            }
        }
    }

    @Test
    fun unknownFeatureIdsAreNeverEffectiveForProfiledWorkspacesButSurviveLegacy() {
        val unknownIds = listOf("camera", "usb", "location", "mic", "bluetooth", "", "audio ")

        AccessFixtures.nonLegacyProfiles.forEach { profile ->
            unknownIds.forEach { featureId ->
                listOf(true, false).forEach { enabled ->
                    val result = AccessFixtures.resolve(
                        profile = profile,
                        featureToggles = mapOf(featureId to enabled)
                    )
                    assertFalse(
                        "$profile must not make '$featureId' effective",
                        result.effectiveToggles.containsKey(featureId)
                    )
                    assertEquals(
                        mapOf(featureId to enabled),
                        result.unrecognizedOverrides
                    )
                    assertEquals(
                        1,
                        result.diagnostics.count { it.code == AccessDiagnosticCode.UNKNOWN_FEATURE_OVERRIDE }
                    )
                }
            }
        }

        val legacy = AccessFixtures.resolve(
            WorkspaceAccessProfile.LEGACY,
            featureToggles = mapOf("camera" to true)
        )
        assertTrue("Legacy carries unknown keys losslessly", legacy.effectiveToggles.containsKey("camera"))
        assertTrue(legacy.unrecognizedOverrides.isEmpty())
        assertTrue(legacy.diagnostics.isEmpty())
    }

    @Test
    fun aCapabilityThatIsNotSupportedByTheDeviceOrBuildIsNeverEnabled() {
        val adapters = listOf(
            NoAndroidGates,
            FakeAndroidCapabilityState(supported = emptySet()),
            FakeAndroidCapabilityState(defaultAuthorization = AuthorizationState.DENIED),
            FakeAndroidCapabilityState(defaultAuthorization = AuthorizationState.UNKNOWN)
        )

        AccessFixtures.allProfiles.forEach { profile ->
            adapters.forEach { adapter ->
                val result = AccessFixtures.resolve(
                    profile = profile,
                    androidState = adapter
                )
                result.decisions.forEach { (capability, decision) ->
                    if (!adapter.hasFeature(capability)) {
                        assertEquals(
                            "$profile/$capability is unavailable on this device",
                            EffectiveCapabilityState.UNSUPPORTED,
                            decision.effective
                        )
                    }
                    if (decision.support == CapabilitySupport.PLANNED ||
                        decision.support == CapabilitySupport.UNSUPPORTED ||
                        decision.governance == CapabilityGovernance.UNSUPPORTED
                    ) {
                        assertEquals(
                            "$profile/$capability is not implemented",
                            EffectiveCapabilityState.UNSUPPORTED,
                            decision.effective
                        )
                    }
                }
            }
        }
    }

    @Test
    fun customizedIsExactlyTheDocumentedDerivationForEveryCombination() {
        AccessFixtures.allProfiles.forEach { profile ->
            everyToggleMap().forEach { toggles ->
                val result = AccessFixtures.resolve(
                    profile = profile,
                    featureToggles = toggles
                )
                var anyCustomized = false
                result.decisions.forEach { (capability, decision) ->
                    val expected = !result.isLegacy &&
                        decision.hasOverride &&
                        decision.profileDefault != null &&
                        decision.persistedValue != decision.profileDefault
                    assertEquals("$profile/$capability customized", expected, decision.customized)
                    anyCustomized = anyCustomized || decision.customized
                }
                assertEquals("$profile customized aggregate", anyCustomized, result.customized)
            }
        }
    }
}
