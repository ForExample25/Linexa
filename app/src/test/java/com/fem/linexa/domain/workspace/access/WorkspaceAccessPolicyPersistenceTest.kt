package com.fem.linexa.domain.workspace.access

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkspaceAccessPolicyPersistenceTest {

    @Test
    fun absentAccessBlockIsAPreProfileLegacyWorkspace() {
        val state = WorkspaceAccessPolicy.fromAttributes(emptyMap())

        assertEquals(WorkspaceAccessProfile.LEGACY, state.profile)
        assertEquals(ProfileSource.ABSENT, state.profileSource)
        assertEquals(WorkspaceAccessPolicy.ACCESS_SCHEMA_VERSION, state.schemaVersion)
        assertTrue(state.diagnostics.isEmpty())
        assertTrue(state.isLegacy)
    }

    @Test
    fun unrelatedAttributesDoNotCreateAProfile() {
        val state = WorkspaceAccessPolicy.fromAttributes(
            mapOf(
                "install.source" to "file",
                "desktop" to "true",
                WorkspaceAccessPolicy.KEY_PROFILE to WorkspaceAccessProfile.EXTENDED.id
            )
        )

        // The profile key without a schema is ignored, never trusted.
        assertEquals(WorkspaceAccessProfile.LEGACY, state.profile)
        assertEquals(ProfileSource.PROFILE_WITHOUT_SCHEMA, state.profileSource)
    }

    @Test
    fun everyProfileRoundTripsThroughItsAccessAttributes() {
        WorkspaceAccessProfile.entries.forEach { profile ->
            val attributes = WorkspaceAccessPolicy.attributesFor(profile)
            assertEquals(
                WorkspaceAccessPolicy.ACCESS_SCHEMA_VERSION.toString(),
                attributes[WorkspaceAccessPolicy.KEY_SCHEMA]
            )
            assertEquals(profile.id, attributes[WorkspaceAccessPolicy.KEY_PROFILE])

            val state = WorkspaceAccessPolicy.fromAttributes(attributes)
            assertEquals(profile, state.profile)
            assertEquals(ProfileSource.PERSISTED, state.profileSource)
            assertEquals(WorkspaceAccessPolicy.ACCESS_SCHEMA_VERSION, state.schemaVersion)
            assertTrue(state.diagnostics.isEmpty())
        }
    }

    @Test
    fun schemaAloneResolvesToLegacyWithoutInventingAProfile() {
        val state = WorkspaceAccessPolicy.fromAttributes(
            mapOf(WorkspaceAccessPolicy.KEY_SCHEMA to "1")
        )

        assertEquals(WorkspaceAccessProfile.LEGACY, state.profile)
        assertEquals(ProfileSource.ABSENT, state.profileSource)
    }

    @Test
    fun blankStoredProfileIsTreatedAsAbsentWhenTheSchemaIsValid() {
        val state = WorkspaceAccessPolicy.fromAttributes(
            mapOf(
                WorkspaceAccessPolicy.KEY_SCHEMA to "1",
                WorkspaceAccessPolicy.KEY_PROFILE to "   "
            )
        )

        assertEquals(WorkspaceAccessProfile.LEGACY, state.profile)
        assertEquals(ProfileSource.ABSENT, state.profileSource)
    }

    @Test
    fun unknownProfileResolvesToLegacyAndIsDiagnosed() {
        val state = WorkspaceAccessPolicy.fromAttributes(
            mapOf(
                WorkspaceAccessPolicy.KEY_SCHEMA to "1",
                WorkspaceAccessPolicy.KEY_PROFILE to "root"
            )
        )

        assertEquals(WorkspaceAccessProfile.LEGACY, state.profile)
        assertEquals(ProfileSource.UNKNOWN_PROFILE, state.profileSource)
        assertEquals(
            listOf(AccessDiagnosticCode.UNKNOWN_PROFILE),
            state.diagnostics.map { it.code }
        )
        assertEquals("root", state.diagnostics.single().detail)
    }

    @Test
    fun unknownSchemaResolvesToLegacyAndIsDiagnosed() {
        for (schema in listOf("2", "0", "-1", "1.0", "not-a-number")) {
            val state = WorkspaceAccessPolicy.fromAttributes(
                mapOf(
                    WorkspaceAccessPolicy.KEY_SCHEMA to schema,
                    WorkspaceAccessPolicy.KEY_PROFILE to WorkspaceAccessProfile.EXTENDED.id
                )
            )

            assertEquals("schema '$schema'", WorkspaceAccessProfile.LEGACY, state.profile)
            assertEquals(ProfileSource.UNSUPPORTED_SCHEMA, state.profileSource)
            assertEquals(
                listOf(AccessDiagnosticCode.UNSUPPORTED_SCHEMA),
                state.diagnostics.map { it.code }
            )
        }
    }

    @Test
    fun schemaIsTrimmedAndTheProfileLookupIsCaseInsensitive() {
        val state = WorkspaceAccessPolicy.fromAttributes(
            mapOf(
                WorkspaceAccessPolicy.KEY_SCHEMA to " 1 ",
                WorkspaceAccessPolicy.KEY_PROFILE to " Recommended "
            )
        )

        assertEquals(WorkspaceAccessProfile.RECOMMENDED, state.profile)
        assertEquals(ProfileSource.PERSISTED, state.profileSource)
    }

    @Test
    fun attributesForWritesOnlyTheTwoAccessKeys() {
        val attributes = WorkspaceAccessPolicy.attributesFor(WorkspaceAccessProfile.RESTRICTED)

        assertEquals(
            setOf(
                WorkspaceAccessPolicy.KEY_SCHEMA,
                WorkspaceAccessPolicy.KEY_PROFILE
            ),
            attributes.keys
        )
        assertEquals("1", attributes[WorkspaceAccessPolicy.KEY_SCHEMA])
        assertEquals("restricted", attributes[WorkspaceAccessPolicy.KEY_PROFILE])
    }
}
