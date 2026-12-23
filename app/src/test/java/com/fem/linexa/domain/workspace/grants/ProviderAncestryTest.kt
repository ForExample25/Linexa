package com.fem.linexa.domain.workspace.grants

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ProviderAncestryTest {

    private val authority = GrantFixtures.AUTHORITY

    @Test
    fun verifyAcceptsAContiguousChain() {
        val identity = GrantFixtures.identity(documentId = "primary:Photos/Trip")
        val result = ProviderAncestryContract.verify(
            identity = identity,
            rootDocumentId = "root",
            ancestorIds = listOf("root", "primary:Photos", "primary:Photos/Trip")
        )
        assertTrue("expected Verified, got $result", result is ProviderAncestry.Verified)
        assertEquals(
            listOf("root", "primary:Photos", "primary:Photos/Trip"),
            (result as ProviderAncestry.Verified).path.documentIds
        )
    }

    @Test
    fun verifyRejectsEveryIncompleteOrInconsistentShape() {
        val identity = GrantFixtures.identity(documentId = "t")

        assertCode(
            AncestryFailureCode.EMPTY_CHAIN,
            ProviderAncestryContract.verify(identity, "root", emptyList())
        )
        assertCode(
            AncestryFailureCode.ROOT_MISMATCH,
            ProviderAncestryContract.verify(identity, "root", listOf("other-root", "t"))
        )
        assertCode(
            AncestryFailureCode.IDENTITY_MISMATCH,
            ProviderAncestryContract.verify(identity, "root", listOf("root", "other"))
        )
        assertCode(
            AncestryFailureCode.DUPLICATE_ANCESTOR,
            ProviderAncestryContract.verify(identity, "root", listOf("root", "a", "a", "t"))
        )
        assertCode(
            AncestryFailureCode.INVALID_ID,
            ProviderAncestryContract.verify(identity, "root", listOf("root", "", "t"))
        )
        assertCode(
            AncestryFailureCode.INVALID_ID,
            ProviderAncestryContract.verify(identity, "", listOf("", "t"))
        )
        assertCode(
            AncestryFailureCode.INVALID_ID,
            ProviderAncestryContract.verify(identity, "root", listOf("root", "bad\u0000id", "t"))
        )
        assertCode(
            AncestryFailureCode.INVALID_ID,
            ProviderAncestryContract.verify(
                identity,
                "root",
                listOf("root", "x".repeat(GrantLimits.MAX_DOCUMENT_ID_BYTES + 1), "t")
            )
        )
        val tooDeep = listOf("root") + (1..GrantLimits.MAX_DIRECTORY_DEPTH).map { "n$it" } + "t"
        assertCode(
            AncestryFailureCode.TOO_DEEP,
            ProviderAncestryContract.verify(identity, "root", tooDeep)
        )
    }

    @Test
    fun aProviderReportedPathIsPreferredOverTraversal() = runTest {
        val query = FakeQuery(
            reported = listOf("root", "A", "B"),
            roots = listOf("root"),
            edges = mapOf("root" to listOf("unrelated"))
        )
        val result = BoundedAncestrySearch().find(identity("B"), query)

        assertEquals(listOf("root", "A", "B"), verifiedPath(result))
        assertEquals(0, query.childCalls.size)
    }

    @Test
    fun aProviderFailureOtherThanUnsupportedIsNotRetriedByTraversal() = runTest {
        for (code in listOf(
            AncestryFailureCode.PERMISSION_DENIED,
            AncestryFailureCode.PROVIDER_UNAVAILABLE,
            AncestryFailureCode.QUERY_FAILED
        )) {
            val query = FakeQuery(reportedFailure = code, roots = listOf("root"))
            assertCode(code, BoundedAncestrySearch().find(identity("B"), query))
            assertEquals(0, query.rootCalls)
        }
    }

    @Test
    fun traversalFindsADirectChild() = runTest {
        val query = FakeQuery(roots = listOf("root"), edges = mapOf("root" to listOf("A")))
        assertEquals(listOf("root", "A"), verifiedPath(BoundedAncestrySearch().find(identity("A"), query)))
    }

    @Test
    fun traversalFindsANestedChild() = runTest {
        val query = FakeQuery(
            roots = listOf("root"),
            edges = mapOf(
                "root" to listOf("A", "sibling"),
                "A" to listOf("B")
            )
        )
        assertEquals(
            listOf("root", "A", "B"),
            verifiedPath(BoundedAncestrySearch().find(identity("B"), query))
        )
    }

    @Test
    fun aTreeThatIsItselfARootHasASingleElementAncestry() = runTest {
        val query = FakeQuery(roots = listOf("root"))
        assertEquals(
            listOf("root"),
            verifiedPath(BoundedAncestrySearch().find(identity("root"), query))
        )
    }

    @Test
    fun aMissingTargetIsIncompleteRatherThanDisjoint() = runTest {
        val query = FakeQuery(
            roots = listOf("root"),
            edges = mapOf("root" to listOf("A"), "A" to listOf("B"))
        )
        assertCode(
            AncestryFailureCode.INCOMPLETE,
            BoundedAncestrySearch().find(identity("C"), query)
        )
    }

    @Test
    fun aPrefixLikeSiblingIsNotAnAncestor() = runTest {
        val query = FakeQuery(
            roots = listOf("root"),
            edges = mapOf("root" to listOf("primary:Photos"))
        )
        assertCode(
            AncestryFailureCode.INCOMPLETE,
            BoundedAncestrySearch().find(identity("primary:Photos2"), query)
        )
    }

    @Test
    fun duplicateIdentityUnderTwoParentsIsAmbiguous() = runTest {
        val query = FakeQuery(
            roots = listOf("root"),
            edges = mapOf(
                "root" to listOf("A", "B"),
                "A" to listOf("shared"),
                "B" to listOf("shared")
            )
        )
        assertCode(
            AncestryFailureCode.AMBIGUOUS,
            BoundedAncestrySearch().find(identity("shared"), query)
        )
    }

    @Test
    fun theTargetReachableFromTwoRootsIsAmbiguous() = runTest {
        val query = FakeQuery(
            roots = listOf("root1", "root2"),
            edges = mapOf("root1" to listOf("t"), "root2" to listOf("t"))
        )
        assertCode(
            AncestryFailureCode.AMBIGUOUS,
            BoundedAncestrySearch().find(identity("t"), query)
        )
    }

    @Test
    fun theSameChildListedTwiceUnderOneParentIsNotAmbiguous() = runTest {
        val query = FakeQuery(roots = listOf("root"), edges = mapOf("root" to listOf("A", "A")))
        assertEquals(
            listOf("root", "A"),
            verifiedPath(BoundedAncestrySearch().find(identity("A"), query))
        )
    }

    @Test
    fun emptyRootsFailClosed() = runTest {
        val query = FakeQuery(roots = emptyList())
        assertCode(AncestryFailureCode.EMPTY_ROOTS, BoundedAncestrySearch().find(identity("A"), query))
    }

    @Test
    fun rootAndChildQueryFailuresPropagate() = runTest {
        assertCode(
            AncestryFailureCode.PROVIDER_UNAVAILABLE,
            BoundedAncestrySearch().find(
                identity("A"),
                FakeQuery(rootsFailure = AncestryFailureCode.PROVIDER_UNAVAILABLE)
            )
        )
        assertCode(
            AncestryFailureCode.PERMISSION_DENIED,
            BoundedAncestrySearch().find(
                identity("A"),
                FakeQuery(
                    roots = listOf("root"),
                    edges = mapOf("root" to listOf("A")),
                    childFailure = AncestryFailureCode.PERMISSION_DENIED
                )
            )
        )
    }

    @Test
    fun theDepthLimitFailsClosed() = runTest {
        val query = FakeQuery(
            roots = listOf("root"),
            edges = mapOf("root" to listOf("A"), "A" to listOf("B"))
        )
        assertCode(
            AncestryFailureCode.TOO_DEEP,
            BoundedAncestrySearch(maxDepth = 2).find(identity("B"), query)
        )
    }

    @Test
    fun theNodeLimitFailsClosed() = runTest {
        val query = FakeQuery(roots = listOf("root"), edges = mapOf("root" to listOf("A", "B", "C")))
        assertCode(
            AncestryFailureCode.INCOMPLETE,
            BoundedAncestrySearch(maxNodes = 2).find(identity("missing"), query)
        )
    }

    private fun identity(documentId: String): TreeIdentity =
        GrantFixtures.identity(documentId = documentId, authority = authority)

    private fun verifiedPath(result: ProviderAncestry): List<String> {
        assertTrue("expected Verified, got $result", result is ProviderAncestry.Verified)
        return (result as ProviderAncestry.Verified).path.documentIds
    }

    private fun assertCode(expected: AncestryFailureCode, result: ProviderAncestry) {
        assertTrue("expected Unverifiable, got $result", result is ProviderAncestry.Unverifiable)
        assertEquals(expected, (result as ProviderAncestry.Unverifiable).code)
    }

    private class FakeQuery(
        reported: List<String>? = null,
        reportedFailure: AncestryFailureCode? = null,
        private val roots: List<String>? = null,
        rootsFailure: AncestryFailureCode? = null,
        private val edges: Map<String, List<String>> = emptyMap(),
        childFailure: AncestryFailureCode? = null
    ) : AncestryTreeQuery {

        private val reportedResult: AncestryQueryResult = when {
            reported != null -> AncestryQueryResult.Found(reported)
            reportedFailure != null -> AncestryQueryResult.Failed(reportedFailure)
            else -> AncestryQueryResult.Failed(AncestryFailureCode.UNSUPPORTED)
        }
        private val rootsResult: AncestryQueryResult = when {
            roots != null -> AncestryQueryResult.Found(roots)
            rootsFailure != null -> AncestryQueryResult.Failed(rootsFailure)
            else -> AncestryQueryResult.Failed(AncestryFailureCode.UNSUPPORTED)
        }
        private val childFailure = childFailure

        var rootCalls = 0
        val childCalls = mutableListOf<String>()

        override suspend fun path(authority: String, documentId: String): AncestryQueryResult =
            reportedResult

        override suspend fun roots(authority: String): AncestryQueryResult {
            rootCalls++
            return rootsResult
        }

        override suspend fun children(
            authority: String,
            parentDocumentId: String
        ): AncestryQueryResult {
            childCalls += parentDocumentId
            childFailure?.let { return AncestryQueryResult.Failed(it) }
            return AncestryQueryResult.Found(edges[parentDocumentId].orEmpty())
        }
    }
}
