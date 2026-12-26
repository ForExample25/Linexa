package com.fem.linexa.domain.workspace.access

import com.fem.linexa.data.resolveFeatureToggles
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 *  resolver contract tests.
 *
 * These tests are intentionally about policy, not wiring: no test starts a
 * workspace, touches Room, or calls Android. They pin the precedence promised
 * by ADR-40/ADR-42 and the fail-closed rules from the threat model.
 */
class WorkspaceAccessResolverTest {

    private val builtin = AccessFixtures.builtinDefaults
    private val archive = AccessFixtures.archiveDefaults

    @Test
    fun recommendedDefaultsResolveTheSevenIntegrationsAndLeaveDesktopCapabilityDriven() {
        val result = AccessFixtures.resolve(WorkspaceAccessProfile.RECOMMENDED)

        assertEquals(
            mapOf(
                "audio" to true,
                "mic" to false,
                "clipboard" to true,
                "notifications" to true,
                "open-url" to true,
                "storage" to true,
                "ssh" to false,
                "gpu" to false,
                "desktop" to false
            ),
            result.effectiveToggles
        )
        assertEquals(
            AccessFixtures.toggleFeatureIds,
            result.effectiveToggles.keys
        )
        assertEquals(EffectiveCapabilityState.ENABLED, result.effectiveFor(WorkspaceCapability.AUDIO_OUTPUT))
        assertEquals(
            "Microphone is implemented but off by default",
            EffectiveCapabilityState.DISABLED_BY_DEFAULT,
            result.effectiveFor(WorkspaceCapability.AUDIO_INPUT)
        )
        assertEquals(EffectiveCapabilityState.ENABLED, result.effectiveFor(WorkspaceCapability.CLIPBOARD))
        assertEquals(EffectiveCapabilityState.ENABLED, result.effectiveFor(WorkspaceCapability.NOTIFICATIONS_OUT))
        assertEquals(EffectiveCapabilityState.ENABLED, result.effectiveFor(WorkspaceCapability.SHARED_STORAGE))
        assertEquals(EffectiveCapabilityState.DISABLED_BY_DEFAULT, result.effectiveFor(WorkspaceCapability.SSH_SERVER))
        assertEquals(EffectiveCapabilityState.DISABLED_BY_DEFAULT, result.effectiveFor(WorkspaceCapability.GPU_ACCELERATION))

        val desktop = result.decisionFor(WorkspaceCapability.DESKTOP)
        assertNull("Desktop has no profile default", desktop.profileDefault)
        assertNull("No probe was supplied", desktop.capabilityDefault)
        assertFalse(desktop.effectiveIntent)
        assertEquals(EffectiveCapabilityState.DISABLED_BY_DEFAULT, desktop.effective)

        assertFalse(result.customized)
        assertTrue(result.overrides.isEmpty())
        assertTrue(result.diagnostics.isEmpty())
    }

    @Test
    fun restrictedDefaultsTurnAllToggleBackedIntegrationsOff() {
        val result = AccessFixtures.resolve(WorkspaceAccessProfile.RESTRICTED)

        AccessFixtures.toggleFeatureIds
            .filter { it != "desktop" }
            .forEach { featureId ->
                assertFalse("$featureId must default off in Restricted", result.effectiveToggles.getValue(featureId))
            }
        assertFalse("Desktop is capability-driven, not profile-forced", result.effectiveToggles.getValue("desktop"))

        assertEquals(EffectiveCapabilityState.DISABLED_BY_DEFAULT, result.effectiveFor(WorkspaceCapability.AUDIO_OUTPUT))
        assertEquals(EffectiveCapabilityState.DISABLED_BY_DEFAULT, result.effectiveFor(WorkspaceCapability.SHARED_STORAGE))
        assertEquals(EffectiveCapabilityState.DISABLED_BY_DEFAULT, result.effectiveFor(WorkspaceCapability.SSH_SERVER))
        assertFalse(result.customized)
    }

    @Test
    fun everyProfileUsesTheSameImplementedDefaultsIncludingRootEmulation() {
        val recommended = AccessFixtures.resolve(WorkspaceAccessProfile.RECOMMENDED)
        val extended = AccessFixtures.resolve(WorkspaceAccessProfile.EXTENDED)

        assertEquals(recommended.effectiveToggles, extended.effectiveToggles)
        // Root-first: guest root emulation is the default terminal identity in
        // every profile; profiles differ only in the optional bind policy now.
        assertEquals(
            recommended.decisions.mapValues { it.value.effectiveIntent },
            extended.decisions.mapValues { it.value.effectiveIntent }
        )
        assertEquals(
            EffectiveCapabilityState.ENABLED,
            recommended.effectiveFor(WorkspaceCapability.ROOT_EMULATION)
        )
        assertEquals(
            EffectiveCapabilityState.ENABLED,
            extended.effectiveFor(WorkspaceCapability.ROOT_EMULATION)
        )
        assertEquals(
            recommended.decisions.mapValues { it.value.customized },
            extended.decisions.mapValues { it.value.customized }
        )
    }

    @Test
    fun explicitTrueOverridesARestrictedDefaultAndBecomesCustom() {
        val result = AccessFixtures.resolve(
            WorkspaceAccessProfile.RESTRICTED,
            featureToggles = mapOf("ssh" to true)
        )
        val decision = result.decisionFor(WorkspaceCapability.SSH_SERVER)

        assertEquals(false, decision.profileDefault)
        assertEquals(true, decision.persistedValue)
        assertTrue(decision.hasOverride)
        assertTrue(decision.customized)
        assertTrue(decision.effectiveIntent)
        assertEquals(EffectiveCapabilityState.ENABLED, decision.effective)
        assertTrue(result.effectiveToggles.getValue("ssh"))
        assertTrue(result.customized)
        assertEquals(
            listOf(FeatureOverride("ssh", true)),
            result.overrides
        )
    }

    @Test
    fun explicitFalseOverridesAProfileDefaultOfTrueAndBecomesCustom() {
        val result = AccessFixtures.resolve(
            WorkspaceAccessProfile.RECOMMENDED,
            featureToggles = mapOf("audio" to false)
        )
        val decision = result.decisionFor(WorkspaceCapability.AUDIO_OUTPUT)

        assertEquals(true, decision.profileDefault)
        assertEquals(false, decision.persistedValue)
        assertTrue(decision.hasOverride)
        assertTrue(decision.customized)
        assertFalse(decision.effectiveIntent)
        assertEquals(EffectiveCapabilityState.DISABLED_BY_USER, decision.effective)
        assertFalse(result.effectiveToggles.getValue("audio"))
        assertTrue(result.customized)
    }

    @Test
    fun anExplicitValueEqualToTheProfileDefaultIsStillAnOverrideButIsNotCustom() {
        val recommended = AccessFixtures.resolve(
            WorkspaceAccessProfile.RECOMMENDED,
            featureToggles = mapOf("audio" to true)
        )
        val recommendedDecision = recommended.decisionFor(WorkspaceCapability.AUDIO_OUTPUT)
        assertTrue("the chosen value is persisted", recommendedDecision.hasOverride)
        assertFalse("it is not customized while it equals the profile default", recommendedDecision.customized)
        assertTrue(recommendedDecision.effectiveIntent)

        val restricted = AccessFixtures.resolve(
            WorkspaceAccessProfile.RESTRICTED,
            featureToggles = mapOf("audio" to false)
        )
        val restrictedDecision = restricted.decisionFor(WorkspaceCapability.AUDIO_OUTPUT)
        assertTrue(restrictedDecision.hasOverride)
        assertFalse(restrictedDecision.customized)
        assertEquals(EffectiveCapabilityState.DISABLED_BY_USER, restrictedDecision.effective)
    }

    @Test
    fun archiveDefaultsDoNotLeakIntoAProfiledWorkspace() {
        val result = AccessFixtures.resolve(WorkspaceAccessProfile.RECOMMENDED)

        assertTrue(
            "a config.yaml audio=false must not beat the Recommended profile",
            result.effectiveToggles.getValue("audio")
        )
        assertFalse(
            "a config.yaml ssh=true must not beat the Recommended profile",
            result.effectiveToggles.getValue("ssh")
        )
        assertFalse(
            "unknown archive feature keys are not effective for a profiled workspace",
            result.effectiveToggles.containsKey("theme_pack")
        )
    }

    @Test
    fun legacyReproducesTheHistoricalBuiltinArchivePersistedMergeExactly() {
        val persisted = linkedMapOf(
            "audio" to false,
            "camera" to true,
            "ssh" to true,
            "desktop" to true
        )

        val result = AccessFixtures.resolve(
            WorkspaceAccessProfile.LEGACY,
            featureToggles = persisted
        )
        val historical = resolveFeatureToggles(
            resolveFeatureToggles(builtin, archive),
            persisted
        )

        assertEquals(historical, result.effectiveToggles)
        assertTrue("unknown legacy keys stay in the effective map", result.effectiveToggles.containsKey("camera"))
        assertTrue(result.overrides.isEmpty())
        assertTrue(result.unrecognizedOverrides.isEmpty())
        assertFalse(result.customized)
        assertTrue(result.diagnostics.isEmpty())

        val ssh = result.decisionFor(WorkspaceCapability.SSH_SERVER)
        assertNull(ssh.profileDefault)
        assertFalse(ssh.hasOverride)
        assertFalse(ssh.customized)
        assertTrue(ssh.effectiveIntent)
        assertEquals(EffectiveCapabilityState.ENABLED, ssh.effective)

        val audio = result.decisionFor(WorkspaceCapability.AUDIO_OUTPUT)
        assertFalse(audio.effectiveIntent)
        assertEquals(EffectiveCapabilityState.DISABLED_BY_DEFAULT, audio.effective)
    }

    @Test
    fun legacyDoesNotUseCapabilityProbeDefaults() {
        val result = AccessFixtures.resolve(
            WorkspaceAccessProfile.LEGACY,
            featureToggles = mapOf("desktop" to false),
            capabilityDefaults = mapOf(WorkspaceCapability.DESKTOP to true)
        )
        val desktop = result.decisionFor(WorkspaceCapability.DESKTOP)

        assertEquals(true, desktop.capabilityDefault)
        assertFalse("Legacy keeps its persisted map authoritative", desktop.effectiveIntent)
        assertEquals(EffectiveCapabilityState.DISABLED_BY_DEFAULT, desktop.effective)
    }

    @Test
    fun corruptOrAbsentAccessNeverResolvesAsExtendedOrGainsAccess() {
        val states = listOf(
            WorkspaceAccessState(),
            WorkspaceAccessPolicy.fromAttributes(emptyMap()),
            WorkspaceAccessPolicy.fromAttributes(
                mapOf(WorkspaceAccessPolicy.KEY_PROFILE to WorkspaceAccessProfile.EXTENDED.id)
            ),
            WorkspaceAccessPolicy.fromAttributes(
                mapOf(
                    WorkspaceAccessPolicy.KEY_SCHEMA to "999",
                    WorkspaceAccessPolicy.KEY_PROFILE to WorkspaceAccessProfile.EXTENDED.id
                )
            ),
            WorkspaceAccessPolicy.fromAttributes(
                mapOf(
                    WorkspaceAccessPolicy.KEY_SCHEMA to "not-a-number",
                    WorkspaceAccessPolicy.KEY_PROFILE to WorkspaceAccessProfile.EXTENDED.id
                )
            ),
            WorkspaceAccessPolicy.fromAttributes(
                mapOf(WorkspaceAccessPolicy.KEY_SCHEMA to "1")
            ),
            WorkspaceAccessPolicy.fromAttributes(
                mapOf(
                    WorkspaceAccessPolicy.KEY_SCHEMA to "1",
                    WorkspaceAccessPolicy.KEY_PROFILE to "root"
                )
            )
        )
        val toggles = mapOf("audio" to false, "ssh" to true)
        val historical = resolveFeatureToggles(
            resolveFeatureToggles(builtin, archive),
            toggles
        )

        states.forEach { state ->
            assertTrue("$state must be Legacy", state.isLegacy)
            val result = WorkspaceAccessPolicy.resolve(
                access = state,
                featureToggles = toggles,
                builtinDefaults = builtin,
                archiveDefaults = archive
            )
            assertEquals(WorkspaceAccessProfile.LEGACY, result.profile)
            assertEquals(historical, result.effectiveToggles)
            assertFalse(result.customized)
        }
    }

    @Test
    fun unknownPersistedFeatureIdsAreDiagnosedButNeverEffectiveForAProfiledWorkspace() {
        val result = AccessFixtures.resolve(
            WorkspaceAccessProfile.RECOMMENDED,
            featureToggles = mapOf("camera" to true, "audio" to false)
        )

        assertFalse("an unknown capability must not become effective", result.effectiveToggles.containsKey("camera"))
        assertEquals(mapOf("camera" to true), result.unrecognizedOverrides)
        assertEquals(listOf(FeatureOverride("audio", false)), result.overrides)
        assertEquals(
            listOf(AccessDiagnosticCode.UNKNOWN_FEATURE_OVERRIDE),
            result.diagnostics.map { it.code }
        )
        assertEquals("camera", result.diagnostics.single().detail)
        assertFalse(result.effectiveToggles.getValue("audio"))
    }

    @Test
    fun desktopUsesTheCapabilityProbeOnlyWhenNoProfileDefaultApplies() {
        val off = AccessFixtures.resolve(WorkspaceAccessProfile.RECOMMENDED)
        val on = AccessFixtures.resolve(
            WorkspaceAccessProfile.RECOMMENDED,
            capabilityDefaults = mapOf(WorkspaceCapability.DESKTOP to true)
        )

        assertNull(off.decisionFor(WorkspaceCapability.DESKTOP).profileDefault)
        assertNull(off.decisionFor(WorkspaceCapability.DESKTOP).capabilityDefault)
        assertEquals(EffectiveCapabilityState.DISABLED_BY_DEFAULT, off.effectiveFor(WorkspaceCapability.DESKTOP))

        val onDecision = on.decisionFor(WorkspaceCapability.DESKTOP)
        assertNull(onDecision.profileDefault)
        assertEquals(true, onDecision.capabilityDefault)
        assertTrue(onDecision.effectiveIntent)
        assertEquals(EffectiveCapabilityState.ENABLED, onDecision.effective)
        assertFalse(onDecision.customized)
        assertFalse("Desktop never makes the whole workspace Custom", on.customized)
        assertTrue(on.effectiveToggles.getValue("desktop"))
    }

    @Test
    fun anExplicitDesktopToggleBeatsTheProbeWithoutBecomingCustom() {
        val persistedOn = AccessFixtures.resolve(
            WorkspaceAccessProfile.RESTRICTED,
            featureToggles = mapOf("desktop" to true),
            capabilityDefaults = mapOf(WorkspaceCapability.DESKTOP to false)
        )
        val onDecision = persistedOn.decisionFor(WorkspaceCapability.DESKTOP)
        assertTrue(onDecision.effectiveIntent)
        assertTrue(onDecision.hasOverride)
        assertNull(onDecision.profileDefault)
        assertFalse(onDecision.customized)

        val persistedOff = AccessFixtures.resolve(
            WorkspaceAccessProfile.RECOMMENDED,
            featureToggles = mapOf("desktop" to false),
            capabilityDefaults = mapOf(WorkspaceCapability.DESKTOP to true)
        )
        val offDecision = persistedOff.decisionFor(WorkspaceCapability.DESKTOP)
        assertFalse(offDecision.effectiveIntent)
        assertTrue(offDecision.hasOverride)
        assertFalse(offDecision.customized)
        assertEquals(EffectiveCapabilityState.DISABLED_BY_USER, offDecision.effective)
    }

    @Test
    fun notificationAuthorizationIsASubtractOnlyGate() {
        fun decision(authorization: AuthorizationState): CapabilityDecision =
            AccessFixtures.resolve(
                WorkspaceAccessProfile.RECOMMENDED,
                androidState = FakeAndroidCapabilityState(
                    authorizations = mapOf(WorkspaceCapability.NOTIFICATIONS_OUT to authorization)
                )
            ).decisionFor(WorkspaceCapability.NOTIFICATIONS_OUT)

        assertEquals(EffectiveCapabilityState.ENABLED, decision(AuthorizationState.GRANTED).effective)
        assertEquals(EffectiveCapabilityState.ENABLED, decision(AuthorizationState.NOT_REQUIRED).effective)
        assertEquals(
            EffectiveCapabilityState.WAITING_FOR_ANDROID_PERMISSION,
            decision(AuthorizationState.NOT_GRANTED).effective
        )
        assertEquals(
            EffectiveCapabilityState.WAITING_FOR_ANDROID_PERMISSION,
            decision(AuthorizationState.UNKNOWN).effective
        )
        assertEquals(
            EffectiveCapabilityState.ANDROID_PERMISSION_DENIED,
            decision(AuthorizationState.DENIED).effective
        )

        // Authorization never manufactures intent: an explicit user "off"
        // stays off even when Android would deny the permission anyway.
        val explicitlyOff = AccessFixtures.resolve(
            WorkspaceAccessProfile.RECOMMENDED,
            featureToggles = mapOf("notifications" to false),
            androidState = FakeAndroidCapabilityState(
                authorizations = mapOf(WorkspaceCapability.NOTIFICATIONS_OUT to AuthorizationState.DENIED)
            )
        ).decisionFor(WorkspaceCapability.NOTIFICATIONS_OUT)
        assertFalse(explicitlyOff.effectiveIntent)
        assertEquals(EffectiveCapabilityState.DISABLED_BY_USER, explicitlyOff.effective)
    }

    @Test
    fun aCapabilityThatNeedsNoAndroidAuthorizationIgnoresTheAdapter() {
        val result = AccessFixtures.resolve(
            WorkspaceAccessProfile.RECOMMENDED,
            androidState = FakeAndroidCapabilityState(
                authorizations = mapOf(WorkspaceCapability.CLIPBOARD to AuthorizationState.DENIED)
            )
        )
        val clipboard = result.decisionFor(WorkspaceCapability.CLIPBOARD)

        assertEquals(AuthorizationState.NOT_REQUIRED, clipboard.androidAuthorization)
        assertEquals(EffectiveCapabilityState.ENABLED, clipboard.effective)
    }

    @Test
    fun deviceSupportCanOnlySubtractFromIntent() {
        val result = AccessFixtures.resolve(
            WorkspaceAccessProfile.RECOMMENDED,
            androidState = FakeAndroidCapabilityState(
                supported = WorkspaceCapability.entries.toSet() - WorkspaceCapability.AUDIO_OUTPUT
            )
        )
        val audio = result.decisionFor(WorkspaceCapability.AUDIO_OUTPUT)

        assertTrue("intent still follows the profile", audio.effectiveIntent)
        assertEquals(EffectiveCapabilityState.UNSUPPORTED, audio.effective)
    }

    @Test
    fun plannedAndUnsupportedCapabilitiesAreNeverEnabledForAnyProfile() {
        val expectedSupport = mapOf(
            WorkspaceCapability.BLUETOOTH_SCAN to CapabilitySupport.PLANNED,
            WorkspaceCapability.BLUETOOTH_CONNECT to CapabilitySupport.PLANNED,
            WorkspaceCapability.BLUETOOTH_ADVERTISE to CapabilitySupport.PLANNED,
            WorkspaceCapability.LOCATION to CapabilitySupport.PLANNED,
            WorkspaceCapability.CAMERA to CapabilitySupport.UNSUPPORTED,
            WorkspaceCapability.USB to CapabilitySupport.UNSUPPORTED
        )

        AccessFixtures.allProfiles.forEach { profile ->
            val result = AccessFixtures.resolve(profile)
            expectedSupport.forEach { (capability, support) ->
                val decision = result.decisionFor(capability)
                assertEquals("$profile/$capability support", support, decision.support)
                assertEquals("$profile/$capability governance", CapabilityGovernance.UNSUPPORTED, decision.governance)
                assertFalse("$profile/$capability intent", decision.effectiveIntent)
                assertEquals("$profile/$capability effective", EffectiveCapabilityState.UNSUPPORTED, decision.effective)
                assertNull(decision.profileDefault)
                assertNull(decision.capabilityDefault)
                assertFalse(decision.hasOverride)
                assertFalse(decision.customized)
            }
        }
    }


    @Test
    fun microphoneIsImplementedButOptInAndGatedByAndroidPermission() {
        val offByDefault = AccessFixtures.resolve(WorkspaceAccessProfile.RECOMMENDED)
            .decisionFor(WorkspaceCapability.AUDIO_INPUT)
        assertEquals(CapabilitySupport.IMPLEMENTED, offByDefault.support)
        assertEquals(CapabilityGovernance.FEATURE_TOGGLE, offByDefault.governance)
        assertEquals(CapabilityApplyPolicy.LIVE, offByDefault.applyPolicy)
        assertEquals("mic", offByDefault.capability.featureId)
        assertFalse(offByDefault.effectiveIntent)
        assertEquals(EffectiveCapabilityState.DISABLED_BY_DEFAULT, offByDefault.effective)

        fun decision(
            persisted: Boolean? = true,
            authorization: AuthorizationState = AuthorizationState.GRANTED,
            supported: Boolean = true
        ): CapabilityDecision {
            val state = FakeAndroidCapabilityState(
                supported = if (supported) WorkspaceCapability.entries.toSet()
                else WorkspaceCapability.entries.toSet() - WorkspaceCapability.AUDIO_INPUT,
                authorizations = mapOf(WorkspaceCapability.AUDIO_INPUT to authorization),
                defaultAuthorization = AuthorizationState.NOT_REQUIRED
            )
            return AccessFixtures.resolve(
                WorkspaceAccessProfile.RECOMMENDED,
                featureToggles = persisted?.let { mapOf("mic" to it) } ?: emptyMap(),
                androidState = state
            ).decisionFor(WorkspaceCapability.AUDIO_INPUT)
        }

        assertEquals(EffectiveCapabilityState.ENABLED, decision().effective)
        assertEquals(
            EffectiveCapabilityState.WAITING_FOR_ANDROID_PERMISSION,
            decision(authorization = AuthorizationState.NOT_GRANTED).effective
        )
        assertEquals(
            EffectiveCapabilityState.ANDROID_PERMISSION_DENIED,
            decision(authorization = AuthorizationState.DENIED).effective
        )
        assertEquals(
            EffectiveCapabilityState.UNSUPPORTED,
            decision(supported = false).effective
        )
        // Explicit off stays off even with a grant.
        assertEquals(EffectiveCapabilityState.DISABLED_BY_USER, decision(persisted = false).effective)
    }

    @Test
    fun customBindMountsAreGatedByTheProfileAndHaveNoPerWorkspaceToggle() {
        val restricted = AccessFixtures.resolve(WorkspaceAccessProfile.RESTRICTED)
            .decisionFor(WorkspaceCapability.CUSTOM_BIND_MOUNTS)
        assertFalse(restricted.effectiveIntent)
        assertEquals(EffectiveCapabilityState.DENIED_BY_PROFILE, restricted.effective)
        assertNull(restricted.profileDefault)
        assertNull(restricted.capabilityDefault)
        assertFalse(restricted.hasOverride)

        listOf(
            WorkspaceAccessProfile.RECOMMENDED,
            WorkspaceAccessProfile.EXTENDED,
            WorkspaceAccessProfile.LEGACY
        ).forEach { profile ->
            val decision = AccessFixtures.resolve(profile)
                .decisionFor(WorkspaceCapability.CUSTOM_BIND_MOUNTS)
            assertTrue("$profile must allow custom binds until Phase 3 validates them", decision.effectiveIntent)
            assertEquals(EffectiveCapabilityState.ENABLED, decision.effective)
        }

        // A persisted key with this name is not a capability toggle and must
        // not override the profile policy.
        val withKey = AccessFixtures.resolve(
            WorkspaceAccessProfile.RESTRICTED,
            featureToggles = mapOf("custom_bind_mounts" to true)
        )
        assertEquals(
            EffectiveCapabilityState.DENIED_BY_PROFILE,
            withKey.effectiveFor(WorkspaceCapability.CUSTOM_BIND_MOUNTS)
        )
        assertEquals(mapOf("custom_bind_mounts" to true), withKey.unrecognizedOverrides)
    }

    @Test
    fun informationalCapabilitiesAreStatusOnlyAndNeverCustom() {
        val result = AccessFixtures.resolve(WorkspaceAccessProfile.RESTRICTED)

        listOf(
            WorkspaceCapability.NETWORK_HOST,
            WorkspaceCapability.BACKGROUND_SERVICES
        ).forEach { capability ->
            val decision = result.decisionFor(capability)
            assertNull("$capability has no feature toggle", decision.capability.featureId)
            assertEquals(CapabilityGovernance.INFORMATIONAL, decision.governance)
            assertTrue(decision.effectiveIntent)
            assertEquals(EffectiveCapabilityState.ENABLED, decision.effective)
            assertNull(decision.profileDefault)
            assertNull(decision.capabilityDefault)
            assertFalse(decision.hasOverride)
            assertFalse(decision.customized)
        }
        assertFalse(result.customized)
    }

    @Test
    fun customizedAggregatesOnlyDifferencesFromProfileDefaults() {
        val same = AccessFixtures.resolve(
            WorkspaceAccessProfile.RECOMMENDED,
            featureToggles = mapOf("audio" to true)
        )
        assertFalse(same.customized)

        val different = AccessFixtures.resolve(
            WorkspaceAccessProfile.RECOMMENDED,
            featureToggles = mapOf("audio" to true, "ssh" to true)
        )
        assertTrue(different.customized)

        val desktopOnly = AccessFixtures.resolve(
            WorkspaceAccessProfile.RECOMMENDED,
            featureToggles = mapOf("desktop" to true)
        )
        assertFalse(desktopOnly.customized)
    }

    @Test
    fun everyKnownToggleBackedCapabilityIsPresentInTheEffectiveMap() {
        val known = CapabilityPolicies.all
            .filter { it.governance == CapabilityGovernance.FEATURE_TOGGLE }
            .mapNotNull { it.capability.featureId }
            .toSet()

        assertEquals(AccessFixtures.toggleFeatureIds, known)
        AccessFixtures.nonLegacyProfiles.forEach { profile ->
            assertEquals(
                "$profile effective map",
                known,
                AccessFixtures.resolve(profile).effectiveToggles.keys
            )
        }
    }

    @Test
    fun resolutionIsDeterministicAndDoesNotMutateItsInputs() {
        val access = AccessFixtures.access(WorkspaceAccessProfile.RECOMMENDED)
        val toggles = linkedMapOf("audio" to false, "ssh" to true, "camera" to true)
        val accessCopy = access.copy()
        val togglesCopy = LinkedHashMap(toggles)

        val first = WorkspaceAccessPolicy.resolve(
            access = access,
            featureToggles = toggles,
            builtinDefaults = builtin,
            archiveDefaults = archive
        )
        val second = WorkspaceAccessPolicy.resolve(
            access = access,
            featureToggles = toggles,
            builtinDefaults = builtin,
            archiveDefaults = archive
        )

        assertEquals(first, second)
        assertEquals(accessCopy, access)
        assertEquals(togglesCopy, toggles)
    }
}
