package com.fem.linexa.domain.workspace.access

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkspaceAccessProfileTest {

    @Test
    fun everyPersistedIdRoundTripsAndLegacyIsNotOfferedForNewInstalls() {
        WorkspaceAccessProfile.entries.forEach { profile ->
            assertEquals(profile, WorkspaceAccessProfile.fromStoredId(profile.id))
            assertEquals(profile, WorkspaceAccessProfile.fromId(profile.id))
        }
        assertFalse(WorkspaceAccessProfile.LEGACY.offeredForNewInstalls)
        assertTrue(
            WorkspaceAccessProfile.entries
                .filter { it != WorkspaceAccessProfile.LEGACY }
                .all { it.offeredForNewInstalls }
        )
    }

    @Test
    fun unknownOrAbsentOrBlankIdResolvesToLegacyNeverExtended() {
        assertEquals(WorkspaceAccessProfile.LEGACY, WorkspaceAccessProfile.fromId(null))
        assertEquals(WorkspaceAccessProfile.LEGACY, WorkspaceAccessProfile.fromId(""))
        assertEquals(WorkspaceAccessProfile.LEGACY, WorkspaceAccessProfile.fromId("  "))
        assertEquals(WorkspaceAccessProfile.LEGACY, WorkspaceAccessProfile.fromId("root"))
        assertNull(WorkspaceAccessProfile.fromStoredId(null))
        assertNull(WorkspaceAccessProfile.fromStoredId("root"))
    }

    @Test
    fun idsAreTrimmedAndCaseInsensitive() {
        assertEquals(
            WorkspaceAccessProfile.RECOMMENDED,
            WorkspaceAccessProfile.fromId("  RECOMMENDED ")
        )
        assertEquals(
            WorkspaceAccessProfile.EXTENDED,
            WorkspaceAccessProfile.fromStoredId(" Extended\n")
        )
    }

    @Test
    fun profileDefaultsCoverTheEightToggleBackedIntegrationsAndExcludeDesktop() {
        val expectedKeys = setOf("audio", "mic", "clipboard", "notifications", "open-url", "storage", "ssh", "gpu")
        for (profile in listOf(
            WorkspaceAccessProfile.RESTRICTED,
            WorkspaceAccessProfile.RECOMMENDED,
            WorkspaceAccessProfile.EXTENDED
        )) {
            val defaults = WorkspaceAccessPolicy.profileDefaults(profile)
            assertEquals("$profile default keys", expectedKeys, defaults.keys)
            assertFalse("$profile must not force Desktop", defaults.containsKey("desktop"))
        }
    }

    @Test
    fun restrictedDefaultsAreAllOffAndRecommendedExtendedShareTheImplementedDefaults() {
        assertTrue(WorkspaceAccessPolicy.profileDefaults(WorkspaceAccessProfile.RESTRICTED).values.none { it })

        val recommended = WorkspaceAccessPolicy.profileDefaults(WorkspaceAccessProfile.RECOMMENDED)
        val extended = WorkspaceAccessPolicy.profileDefaults(WorkspaceAccessProfile.EXTENDED)
        assertEquals(recommended, extended)
        assertEquals(
            mapOf(
                "audio" to true,
                "mic" to false,
                "clipboard" to true,
                "notifications" to true,
                "open-url" to true,
                "storage" to true,
                "ssh" to false,
                "gpu" to false
            ),
            recommended
        )
    }

    @Test
    fun legacyDefaultsAreTheCallersBuiltinAndArchiveLayer() {
        val legacyDefaults = mapOf("audio" to false, "storage" to true, "desktop" to false)
        assertEquals(
            legacyDefaults,
            WorkspaceAccessPolicy.profileDefaults(
                WorkspaceAccessProfile.LEGACY,
                legacyDefaults = legacyDefaults
            )
        )
    }

    @Test
    fun initialPersistedTogglesAreEmptyForAProfileAndFullForLegacy() {
        val legacyDefaults = mapOf("audio" to true, "storage" to true, "desktop" to false)
        assertEquals(
            emptyMap<String, Boolean>(),
            WorkspaceAccessPolicy.initialFeatureToggles(
                WorkspaceAccessProfile.RECOMMENDED,
                legacyDefaults
            )
        )
        assertEquals(
            legacyDefaults,
            WorkspaceAccessPolicy.initialFeatureToggles(
                WorkspaceAccessProfile.LEGACY,
                legacyDefaults
            )
        )
    }
}
