package com.fem.linexa.data

import com.fem.linexa.domain.workspace.WorkspaceMetadata
import com.fem.linexa.domain.workspace.access.EffectiveCapabilityState
import com.fem.linexa.domain.workspace.access.ProfileSource
import com.fem.linexa.domain.workspace.access.WorkspaceAccessPolicy
import com.fem.linexa.domain.workspace.access.WorkspaceAccessProfile
import com.fem.linexa.domain.workspace.access.WorkspaceCapability
import com.fem.linexa.test.support.buildWorkspaceMetadata
import com.fem.linexa.service.runtime.features.AudioBridgeProvisioner
import com.fem.linexa.service.runtime.features.ClipboardBridgeProvisioner
import com.fem.linexa.service.runtime.features.MicBridgeProvisioner
import com.fem.linexa.service.runtime.features.NotifySendProvisioner
import com.fem.linexa.service.runtime.features.SshdProvisioner
import com.fem.linexa.domain.runtime.FEATURE_DESKTOP
import com.fem.linexa.domain.runtime.FEATURE_GPU
import com.fem.linexa.domain.runtime.FEATURE_STORAGE
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Workspace Permission Profiles, — [WorkspaceFeatureResolution].
 *
 * This is the ONE read path every production reader now uses. The tests pin
 * the two contracts that make that safe:
 *
 * 1. A workspace without valid access metadata decodes as `Legacy` and
 *    reproduces `built-in < config.yaml < persisted featureToggles` exactly,
 *    including unknown legacy keys.
 * 2. A profiled workspace resolves `profile defaults < explicit persisted
 *    overrides` and never inherits archive defaults or profile defaults that
 *    were seeded into its map (they are not seeded at all).
 *
 * Desktop is asserted throughout because it is the capability-driven outlier:
 * a profile must never invent or hide it.
 */
class WorkspaceFeatureResolutionTest {

    private fun effective(
        profile: WorkspaceAccessProfile,
        persisted: Map<String, Boolean> = emptyMap(),
        extraAttributes: Map<String, String> = emptyMap()
    ): Map<String, Boolean> = WorkspaceFeatureResolution.effectiveToggles(
        attributes = extraAttributes + WorkspaceAccessPolicy.attributesFor(profile),
        featureToggles = persisted
    )

    @Test
    fun aWorkspaceWithoutAccessMetadataKeepsTheHistoricalDefaultsMergedMap() {
        val persisted = linkedMapOf(
            "ssh" to true,
            "audio" to false,
            "theme_pack" to true
        )

        val resolved = WorkspaceFeatureResolution.effectiveToggles(
            attributes = mapOf("sha256" to "deadbeef"),
            featureToggles = persisted
        )

        assertEquals(
            WorkspaceContent.builtinFeatureDefaults + persisted,
            resolved
        )
        assertTrue("a persisted override must win", resolved.getValue("ssh"))
        assertFalse("a persisted override must win", resolved.getValue("audio"))
        assertTrue("an unknown legacy key must be carried through", resolved.getValue("theme_pack"))
        assertFalse("Desktop stays at its capability-driven default", resolved.getValue(FEATURE_DESKTOP))
    }

    @Test
    fun aMissingWorkspaceStillResolvesTheBuiltInDefaults() {
        val resolved = WorkspaceFeatureResolution.effectiveToggles(null as WorkspaceMetadata?)

        assertEquals(WorkspaceContent.builtinFeatureDefaults, resolved)
        assertFalse(resolved.getValue(FEATURE_GPU))
    }

    @Test
    fun restrictedCreationResolvesEveryIntegrationOff() {
        val resolved = effective(WorkspaceAccessProfile.RESTRICTED)

        listOf(
            AudioBridgeProvisioner.FEATURE_AUDIO,
            MicBridgeProvisioner.FEATURE_MIC,
            ClipboardBridgeProvisioner.FEATURE_CLIPBOARD,
            NotifySendProvisioner.FEATURE_NOTIFICATIONS,
            SshdProvisioner.FEATURE_SSH,
            FEATURE_STORAGE,
            FEATURE_GPU,
            FEATURE_DESKTOP
        ).forEach { featureId ->
            assertFalse("Restricted must default $featureId off", resolved.getValue(featureId))
        }
    }

    @Test
    fun recommendedCreationResolvesTheDailyUseDefaults() {
        val resolved = effective(WorkspaceAccessProfile.RECOMMENDED)

        assertTrue(resolved.getValue(AudioBridgeProvisioner.FEATURE_AUDIO))
        assertFalse(
            "Microphone is opt-in and requires RECORD_AUDIO",
            resolved.getValue(MicBridgeProvisioner.FEATURE_MIC)
        )
        assertTrue(resolved.getValue(ClipboardBridgeProvisioner.FEATURE_CLIPBOARD))
        assertTrue(resolved.getValue(NotifySendProvisioner.FEATURE_NOTIFICATIONS))
        assertTrue(resolved.getValue(FEATURE_STORAGE))
        assertFalse(resolved.getValue(SshdProvisioner.FEATURE_SSH))
        assertFalse(resolved.getValue(FEATURE_GPU))
        assertFalse("Desktop is capability-driven and never profile-forced", resolved.getValue(FEATURE_DESKTOP))
    }

    @Test
    fun extendedCreationUsesTheSameImplementedDefaultsAsRecommended() {
        assertEquals(
            effective(WorkspaceAccessProfile.RECOMMENDED),
            effective(WorkspaceAccessProfile.EXTENDED)
        )
    }

    @Test
    fun anExplicitPersistedOverrideWinsOverTheProfileDefault() {
        val resolved = effective(
            profile = WorkspaceAccessProfile.RECOMMENDED,
            persisted = mapOf(
                AudioBridgeProvisioner.FEATURE_AUDIO to false,
                SshdProvisioner.FEATURE_SSH to true
            )
        )

        assertFalse("an explicit off must beat the profile default on", resolved.getValue(AudioBridgeProvisioner.FEATURE_AUDIO))
        assertTrue("an explicit on must beat the profile default off", resolved.getValue(SshdProvisioner.FEATURE_SSH))
        assertTrue("untouched defaults stay at the profile value", resolved.getValue(ClipboardBridgeProvisioner.FEATURE_CLIPBOARD))
    }

    @Test
    fun aProfiledWorkspaceDoesNotInheritUnknownOrArchiveKeys() {
        // Legacy persists the full defaults-merged map, so it keeps unknown
        // keys. A profiled workspace stores only explicit overrides, so an
        // unknown key must not become an effective integration (fail closed).
        val profiled = effective(
            profile = WorkspaceAccessProfile.RECOMMENDED,
            persisted = mapOf("theme_pack" to true, "removed_feature" to true)
        )

        assertNull(profiled["theme_pack"])
        assertNull(profiled["removed_feature"])
        assertTrue(profiled.getValue(AudioBridgeProvisioner.FEATURE_AUDIO))
    }

    @Test
    fun explicitDesktopIntentSurvivesButTheProfileNeverForcesIt() {
        // Desktop is capability-driven: the profile table excludes it. An
        // explicit persisted choice is still user intent and must be honored;
        // a profile alone must not change it.
        val explicit = effective(
            profile = WorkspaceAccessProfile.RESTRICTED,
            persisted = mapOf(FEATURE_DESKTOP to true)
        )
        assertTrue(explicit.getValue(FEATURE_DESKTOP))

        val derived = effective(WorkspaceAccessProfile.EXTENDED)
        assertFalse("Extended must not turn Desktop on", derived.getValue(FEATURE_DESKTOP))
    }

    @Test
    fun unrelatedAttributesDoNotDisturbResolution() {
        val attributes = mapOf(
            "sha256" to "deadbeef",
            "source.uri" to "content://archive",
            "desktop" to "true",
            "linexa.access.schema" to "1",
            "linexa.access.profile" to "recommended"
        )

        val state = WorkspaceFeatureResolution.accessState(attributes)
        assertEquals(WorkspaceAccessProfile.RECOMMENDED, state.profile)
        assertEquals(ProfileSource.PERSISTED, state.profileSource)

        val resolved = WorkspaceFeatureResolution.effectiveToggles(attributes, emptyMap())
        assertTrue(resolved.getValue(FEATURE_STORAGE))
        assertFalse("a raw desktop capability attribute is not a toggle", resolved.getValue(FEATURE_DESKTOP))
    }

    @Test
    fun anUnknownProfileIdFailsSafeToLegacy() {
        val attributes = mapOf(
            "linexa.access.schema" to "1",
            "linexa.access.profile" to "superuser"
        )

        val state = WorkspaceFeatureResolution.accessState(attributes)
        assertEquals(WorkspaceAccessProfile.LEGACY, state.profile)
        assertEquals(ProfileSource.UNKNOWN_PROFILE, state.profileSource)

        val resolved = WorkspaceFeatureResolution.effectiveToggles(
            attributes,
            mapOf("theme_pack" to true)
        )
        assertTrue("Legacy keeps unknown keys", resolved.getValue("theme_pack"))
        assertTrue("Legacy keeps the built-in audio default", resolved.getValue(AudioBridgeProvisioner.FEATURE_AUDIO))
    }

    @Test
    fun aCorruptProfileOrSchemaNeverResolvesToExtended() {
        val corruptProfile = WorkspaceFeatureResolution.accessState(
            mapOf(
                "linexa.access.schema" to "1",
                "linexa.access.profile" to "extended-but-broken"
            )
        )
        assertEquals(WorkspaceAccessProfile.LEGACY, corruptProfile.profile)

        val unsupportedSchema = WorkspaceFeatureResolution.accessState(
            mapOf(
                "linexa.access.schema" to "999",
                "linexa.access.profile" to "extended"
            )
        )
        assertEquals(WorkspaceAccessProfile.LEGACY, unsupportedSchema.profile)
        assertEquals(ProfileSource.UNSUPPORTED_SCHEMA, unsupportedSchema.profileSource)

        val profileWithoutSchema = WorkspaceFeatureResolution.accessState(
            mapOf("linexa.access.profile" to "extended")
        )
        assertEquals(WorkspaceAccessProfile.LEGACY, profileWithoutSchema.profile)
        assertEquals(ProfileSource.PROFILE_WITHOUT_SCHEMA, profileWithoutSchema.profileSource)

        // The effective map proves the fail-safe in behavior, not just metadata:
        // a corrupt "extended" block must not grant a profile default.
        val resolved = WorkspaceFeatureResolution.effectiveToggles(
            mapOf(
                "linexa.access.schema" to "1",
                "linexa.access.profile" to "unknown"
            ),
            mapOf("audio" to false, "theme_pack" to true)
        )
        assertFalse("explicit persisted off still wins under Legacy", resolved.getValue(AudioBridgeProvisioner.FEATURE_AUDIO))
        assertTrue(resolved.getValue("theme_pack"))
    }

    @Test
    fun legacyExplicitProfileStillUsesTheHistoricalMerge() {
        // `attributesFor(LEGACY)` is what Import/Download/any profile-unaware
        // caller persists. It must behave exactly like no metadata at all.
        val persisted = mapOf("ssh" to true, "theme_pack" to true)
        val resolved = effective(WorkspaceAccessProfile.LEGACY, persisted)

        assertEquals(WorkspaceContent.builtinFeatureDefaults + persisted, resolved)
        assertEquals(
            WorkspaceFeatureResolution.effectiveToggles(emptyMap(), persisted),
            resolved
        )
    }

    @Test
    fun anImportedOrRestoredWorkspaceWithoutAccessMetadataResolvesAsLegacy() {
        // The export format carries the rootfs and config.yaml, not
        // `WorkspaceMetadata.attributes`. A restored/imported workspace
        // therefore has no access block and must behave exactly like a
        // pre-profile workspace, never like a default profile.
        val attributes = mapOf(
            "source.uri" to "content://backup",
            "distro.id" to "debian"
        )
        val state = WorkspaceFeatureResolution.accessState(attributes)

        assertEquals(WorkspaceAccessProfile.LEGACY, state.profile)
        assertEquals(ProfileSource.ABSENT, state.profileSource)

        val persisted = WorkspaceContent.builtinFeatureDefaults + mapOf("ssh" to true)
        assertEquals(
            persisted,
            WorkspaceFeatureResolution.effectiveToggles(attributes, persisted)
        )
    }

    @Test
    fun creationNeverSeedsProfileDefaultsIntoFeatureToggles() {
        WorkspaceAccessProfile.entries.forEach { profile ->
            val seeded = WorkspaceAccessPolicy.initialFeatureToggles(
                profile = profile,
                legacyDefaults = mapOf("ssh" to true)
            )
            if (profile == WorkspaceAccessProfile.LEGACY) {
                assertEquals("Legacy keeps the historical full map", mapOf("ssh" to true), seeded)
            } else {
                assertTrue("$profile must start with no persisted overrides", seeded.isEmpty())
            }
        }
    }

    @Test
    fun resolveExposesTheSameDecisionTheToggleMapRepresents() {
        val metadata = buildWorkspaceMetadata(
            id = "ws-1",
            featureToggles = mapOf(FEATURE_STORAGE to false),
            attributes = WorkspaceAccessPolicy.attributesFor(WorkspaceAccessProfile.RECOMMENDED)
        )

        val resolved = WorkspaceFeatureResolution.resolve(metadata)

        assertEquals(WorkspaceAccessProfile.RECOMMENDED, resolved.profile)
        assertEquals(
            EffectiveCapabilityState.DISABLED_BY_USER,
            resolved.decisions.getValue(WorkspaceCapability.SHARED_STORAGE).effective
        )
        assertEquals(
            EffectiveCapabilityState.ENABLED,
            resolved.decisions.getValue(WorkspaceCapability.CUSTOM_BIND_MOUNTS).effective
        )
        assertEquals(
            WorkspaceFeatureResolution.effectiveToggles(metadata),
            resolved.effectiveToggles
        )
    }

    @Test
    fun resolveOfANullWorkspaceUsesTheLegacyDefaults() {
        val resolved = WorkspaceFeatureResolution.resolve(null as WorkspaceMetadata?)

        assertEquals(WorkspaceAccessProfile.LEGACY, resolved.profile)
        assertEquals(ProfileSource.ABSENT, resolved.access.profileSource)
        assertEquals(WorkspaceContent.builtinFeatureDefaults, resolved.effectiveToggles)
        assertEquals(
            EffectiveCapabilityState.ENABLED,
            resolved.decisions.getValue(WorkspaceCapability.CUSTOM_BIND_MOUNTS).effective
        )
    }
}
