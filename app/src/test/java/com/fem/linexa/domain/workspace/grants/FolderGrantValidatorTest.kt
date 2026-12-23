package com.fem.linexa.domain.workspace.grants

import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FolderGrantValidatorTest {

    @Test
    fun validRecordPasses() {
        assertEquals(GrantValidationResult.Valid, FolderGrantValidator.validateRecord(GrantFixtures.grant()))
    }

    @Test
    fun rejectsNonCanonicalUuid() {
        assertEquals(
            GrantValidationCode.INVALID_GRANT_ID,
            failure(FolderGrantValidator.validateRecord(GrantFixtures.grant(id = "not-a-uuid"))).code
        )
    }

    @Test
    fun rejectsIdentityThatDoesNotMatchTheTreeUri() {
        val grant = GrantFixtures.grant().copy(treeDocumentId = "primary:Other")
        assertEquals(
            GrantValidationCode.TREE_IDENTITY_MISMATCH,
            failure(FolderGrantValidator.validateRecord(grant)).code
        )
    }

    @Test
    fun rejectsTheAppsOwnDocumentsProvider() {
        val ownAuthority = "com.fem.linexa.docs"
        val grant = GrantFixtures.grant(authority = ownAuthority)
        assertEquals(
            GrantValidationCode.OWN_PROVIDER_FORBIDDEN,
            failure(
                FolderGrantValidator.validateRecord(grant, forbiddenAuthorities = setOf(ownAuthority))
            ).code
        )
    }

    @Test
    fun theOwnProviderRuleIsCallerSuppliedRatherThanHardcoded() {
        // The running package resolves the authority, so the pure validator
        // must not assume the production id.
        val recoveryAuthority = "com.fem.linexa.recoverytest.docs"
        val grant = GrantFixtures.grant(authority = recoveryAuthority)
        assertEquals(
            GrantValidationResult.Valid,
            FolderGrantValidator.validateRecord(grant)
        )
        assertEquals(
            GrantValidationCode.OWN_PROVIDER_FORBIDDEN,
            failure(
                FolderGrantValidator.validateRecord(
                    grant,
                    forbiddenAuthorities = setOf(recoveryAuthority)
                )
            ).code
        )
    }

    @Test
    fun rejectsUnsafeDisplayName() {
        val slash = GrantFixtures.grant(displayName = "Linexa/other")
        assertEquals(
            GrantValidationCode.INVALID_DISPLAY_NAME,
            failure(FolderGrantValidator.validateRecord(slash)).code
        )

        val overlong = GrantFixtures.grant(displayName = "a".repeat(201))
        assertEquals(
            GrantValidationCode.INVALID_DISPLAY_NAME,
            failure(FolderGrantValidator.validateRecord(overlong)).code
        )
    }

    @Test
    fun rejectsInvalidSlugAndErrorCode() {
        assertEquals(
            GrantValidationCode.INVALID_GUEST_SLUG,
            failure(FolderGrantValidator.validateRecord(GrantFixtures.grant(guestSlug = "Grant"))).code
        )

        val badCode = GrantFixtures.grant(lastErrorCode = "lowercase")
        assertEquals(
            GrantValidationCode.INVALID_ERROR_CODE,
            failure(FolderGrantValidator.validateRecord(badCode)).code
        )
    }

    @Test
    fun rejectsNegativeCountersAndTimestamps() {
        assertEquals(
            GrantValidationCode.NEGATIVE_COUNTER,
            failure(FolderGrantValidator.validateRecord(GrantFixtures.grant(mirrorBytes = -1))).code
        )
        assertEquals(
            GrantValidationCode.NEGATIVE_COUNTER,
            failure(FolderGrantValidator.validateRecord(GrantFixtures.grant(pendingChangeCount = -1))).code
        )
        assertEquals(
            GrantValidationCode.NEGATIVE_TIMESTAMP,
            failure(FolderGrantValidator.validateRecord(GrantFixtures.grant(createdAtEpochMs = -1))).code
        )
    }

    @Test
    fun rejectsMoreThanTheGrantLimit() {
        val grants = (1..9).map { GrantFixtures.grant(documentId = "primary:$it") }
        assertEquals(
            GrantValidationCode.TOO_MANY_GRANTS,
            failure(FolderGrantValidator.validateCollection(grants)).code
        )
    }

    @Test
    fun rejectsDuplicateIdsTreesAndSlugs() {
        val id = UUID.randomUUID().toString()
        val duplicateId = listOf(
            GrantFixtures.grant(id = id, documentId = "primary:A"),
            GrantFixtures.grant(id = id, documentId = "primary:B")
        )
        assertEquals(
            GrantValidationCode.DUPLICATE_GRANT_ID,
            failure(FolderGrantValidator.validateCollection(duplicateId)).code
        )

        val duplicateTree = listOf(
            GrantFixtures.grant(documentId = "primary:A"),
            GrantFixtures.grant(documentId = "primary:A")
        )
        assertEquals(
            GrantValidationCode.DUPLICATE_TREE,
            failure(FolderGrantValidator.validateCollection(duplicateTree)).code
        )

        val duplicateSlug = listOf(
            GrantFixtures.grant(documentId = "primary:A", guestSlug = "same"),
            GrantFixtures.grant(documentId = "primary:B", guestSlug = "same")
        )
        assertEquals(
            GrantValidationCode.DUPLICATE_GUEST_SLUG,
            failure(FolderGrantValidator.validateCollection(duplicateSlug)).code
        )
    }

    @Test
    fun canonicalUuidAcceptsOnlyTheCanonicalForm() {
        val uuid = UUID.randomUUID().toString()
        assertEquals(uuid, FolderGrantValidator.canonicalUuidOrNull(uuid))
        assertEquals(uuid, FolderGrantValidator.canonicalUuidOrNull(uuid.uppercase()))
        assertEquals(null, FolderGrantValidator.canonicalUuidOrNull("nope"))
    }

    private fun failure(result: GrantValidationResult): GrantValidationFailure {
        assertTrue("expected invalid, got $result", result is GrantValidationResult.Invalid)
        return (result as GrantValidationResult.Invalid).failure
    }
}
