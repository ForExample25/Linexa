package com.fem.linexa.domain.workspace.grants

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GrantOverlapPolicyTest {

    private val candidate = GrantFixtures.identity("primary:Photos")
    private val candidatePath = GrantFixtures.path(
        documentId = "primary:Photos",
        documentIds = listOf("root", "primary:Photos")
    )

    @Test
    fun firstGrantWithAVerifiedPathIsAllowed() {
        assertEquals(
            OverlapDecision.Allowed,
            GrantOverlapPolicy.evaluate(candidate, candidatePath, emptyList())
        )
    }

    @Test
    fun firstGrantWithoutAVerifiedPathFailsClosed() {
        assertEquals(
            OverlapDecision.Rejected(OverlapCode.OVERLAP_UNVERIFIABLE),
            GrantOverlapPolicy.evaluate(candidate, null, emptyList())
        )
    }

    @Test
    fun exactDuplicateIsRejectedBeforeThePathCheck() {
        val existing = listOf(OverlapPeer(candidate, null))

        assertEquals(
            OverlapDecision.Duplicate,
            GrantOverlapPolicy.evaluate(candidate, null, existing)
        )
    }

    @Test
    fun candidateInsideAnExistingTreeOverlaps() {
        val parent = GrantFixtures.identity("primary:Photos")
        val existing = listOf(
            OverlapPeer(
                parent,
                GrantFixtures.path("primary:Photos", documentIds = listOf("root", "primary:Photos"))
            )
        )
        // The candidate's provider path carries its full ancestry, so the
        // existing parent id appears in it.
        val child = GrantFixtures.identity("primary:Photos/Trip")
        val childPath = GrantFixtures.path(
            "primary:Photos/Trip",
            documentIds = listOf("root", "primary:Photos", "primary:Photos/Trip")
        )

        assertEquals(
            OverlapDecision.Rejected(OverlapCode.TREE_OVERLAP),
            GrantOverlapPolicy.evaluate(child, childPath, existing)
        )
    }

    @Test
    fun existingTreeInsideTheCandidateOverlaps() {
        val child = GrantFixtures.identity("primary:Photos/Trip")
        val existing = listOf(
            OverlapPeer(
                child,
                GrantFixtures.path(
                    "primary:Photos/Trip",
                    documentIds = listOf("root", "primary:Photos", "primary:Photos/Trip")
                )
            )
        )

        assertEquals(
            OverlapDecision.Rejected(OverlapCode.TREE_OVERLAP),
            GrantOverlapPolicy.evaluate(candidate, candidatePath, existing)
        )
    }

    @Test
    fun providerRootOverlapsEveryOtherTree() {
        val root = GrantFixtures.identity("root")
        val rootPath = GrantFixtures.path("root", documentIds = listOf("root"))
        val existing = listOf(
            OverlapPeer(
                candidate,
                GrantFixtures.path("primary:Photos", documentIds = listOf("root", "primary:Photos"))
            )
        )

        assertEquals(
            OverlapDecision.Rejected(OverlapCode.TREE_OVERLAP),
            GrantOverlapPolicy.evaluate(root, rootPath, existing)
        )

        val existingRoot = listOf(
            OverlapPeer(root, rootPath)
        )
        assertEquals(
            OverlapDecision.Rejected(OverlapCode.TREE_OVERLAP),
            GrantOverlapPolicy.evaluate(candidate, candidatePath, existingRoot)
        )
    }

    @Test
    fun firstProviderRootHasNoOtherTreeToOverlap() {
        val root = GrantFixtures.identity("root")
        val rootPath = GrantFixtures.path("root", documentIds = listOf("root"))

        assertEquals(
            OverlapDecision.Allowed,
            GrantOverlapPolicy.evaluate(root, rootPath, emptyList())
        )
    }

    @Test
    fun mixingProviderAuthoritiesIsRejected() {
        val other = GrantFixtures.identity("primary:Photos", GrantFixtures.OTHER_AUTHORITY)
        val existing = listOf(
            OverlapPeer(
                other,
                GrantFixtures.path(
                    "primary:Photos",
                    GrantFixtures.OTHER_AUTHORITY,
                    listOf("other-root", "primary:Photos")
                )
            )
        )

        assertEquals(
            OverlapDecision.Rejected(OverlapCode.PROVIDER_MIX_UNSUPPORTED),
            GrantOverlapPolicy.evaluate(candidate, candidatePath, existing)
        )
    }

    @Test
    fun missingExistingPathIsUnverifiable() {
        val existing = listOf(OverlapPeer(GrantFixtures.identity("primary:Music"), null))

        assertEquals(
            OverlapDecision.Rejected(OverlapCode.OVERLAP_UNVERIFIABLE),
            GrantOverlapPolicy.evaluate(candidate, candidatePath, existing)
        )
    }

    @Test
    fun pathForAnotherIdentityIsUnverifiable() {
        val wrongPath = GrantFixtures.path(
            "primary:Other",
            documentIds = listOf("root", "primary:Other")
        )

        assertEquals(
            OverlapDecision.Rejected(OverlapCode.OVERLAP_UNVERIFIABLE),
            GrantOverlapPolicy.evaluate(candidate, wrongPath, emptyList())
        )
    }

    @Test
    fun disjointTreesAreAllowed() {
        val music = GrantFixtures.identity("primary:Music")
        val existing = listOf(
            OverlapPeer(
                music,
                GrantFixtures.path("primary:Music", documentIds = listOf("root", "primary:Music"))
            )
        )

        assertEquals(
            OverlapDecision.Allowed,
            GrantOverlapPolicy.evaluate(candidate, candidatePath, existing)
        )
    }

    @Test
    fun encodedSlashDocumentIdsRemainOneIdentity() {
        val nested = GrantFixtures.identity("primary:Photos/Trip")
        val nestedPath = GrantFixtures.path(
            "primary:Photos/Trip",
            documentIds = listOf("root", "primary:Photos", "primary:Photos/Trip")
        )
        val existing = listOf(
            OverlapPeer(
                nested,
                nestedPath
            )
        )

        assertEquals(
            OverlapDecision.Rejected(OverlapCode.TREE_OVERLAP),
            GrantOverlapPolicy.evaluate(candidate, candidatePath, existing)
        )
        assertEquals(
            OverlapDecision.Allowed,
            GrantOverlapPolicy.evaluate(
                GrantFixtures.identity("primary:Music"),
                GrantFixtures.path("primary:Music", documentIds = listOf("root", "primary:Music")),
                existing
            )
        )
    }

    @Test
    fun invalidProviderPathCannotBeConstructed() {
        val identity = GrantFixtures.identity("primary:Photos")
        assertEquals(
            null,
            ProviderDocumentPath.of(identity, listOf("root", "primary:Other"))
        )
        assertEquals(
            null,
            ProviderDocumentPath.of(identity, listOf("root", "root", "primary:Photos"))
        )
        assertEquals(
            null,
            ProviderDocumentPath.of(identity, emptyList())
        )
        assertTrue(ProviderDocumentPath.of(identity, listOf("root", "primary:Photos")) != null)
    }
}
