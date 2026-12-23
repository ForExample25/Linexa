package com.fem.linexa.data.repository

import com.fem.linexa.domain.workspace.DistroInfo
import com.fem.linexa.domain.workspace.RuntimeConfig
import com.fem.linexa.domain.workspace.TerminalSettings
import com.fem.linexa.domain.workspace.WorkspaceMetadata
import com.fem.linexa.domain.workspace.WorkspaceRepository
import com.fem.linexa.domain.workspace.WorkspaceStatus
import com.fem.linexa.domain.workspace.grants.AncestryFailureCode
import com.fem.linexa.domain.workspace.grants.FolderGrant
import com.fem.linexa.domain.workspace.grants.FolderGrantCodec
import com.fem.linexa.domain.workspace.grants.GrantFixtures
import com.fem.linexa.domain.workspace.grants.GrantMutationCode
import com.fem.linexa.domain.workspace.grants.GrantMutationResult
import com.fem.linexa.domain.workspace.grants.GrantState
import com.fem.linexa.domain.workspace.grants.ProviderAncestry
import com.fem.linexa.domain.workspace.grants.ProviderAuthoritySource
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FolderGrantRepositoryTest {

    private val ownAuthority = "com.fem.linexa.docs"
    private val authoritySource = ProviderAuthoritySource { ownAuthority }

    @Test
    fun addsAndListsAGrantWithoutDroppingUnrelatedAttributes() = runTest {
        val workspaces = FakeWorkspaceRepository().apply { seed("w1") }
        val repo = FolderGrantRepositoryImpl(workspaces, authoritySource)
        val grant = GrantFixtures.grant(documentId = "primary:Photos", mirrorBytes = 1234)

        val result = repo.add("w1", grant, verified(grant))

        assertTrue("expected Added, got $result", result is GrantMutationResult.Added)
        val snapshot = repo.snapshot("w1")
        assertTrue(snapshot.workspaceExists)
        assertEquals(listOf(grant), snapshot.grants)
        assertEquals(1234L, snapshot.usage.activeMirrorBytes)
        assertEquals("catalog", workspaces.rowOf("w1")?.attributes?.get("install.source"))
        assertTrue(
            workspaces.rowOf("w1")?.attributes?.containsKey(FolderGrantCodec.KEY_GRANTS) == true
        )
    }

    @Test
    fun rejectsAnExactDuplicateAcrossWorkspaces() = runTest {
        val workspaces = FakeWorkspaceRepository().apply { seed("w1", "w2") }
        val repo = FolderGrantRepositoryImpl(workspaces, authoritySource)
        val first = GrantFixtures.grant(documentId = "primary:Photos")
        assertTrue(repo.add("w1", first, verified(first)) is GrantMutationResult.Added)

        val second = GrantFixtures.grant(documentId = "primary:Photos")
        val result = repo.add("w2", second, verified(second))

        assertEquals(
            GrantMutationCode.TREE_DUPLICATE,
            (result as GrantMutationResult.Rejected).code
        )
        assertTrue(repo.snapshot("w2").grants.isEmpty())
    }

    @Test
    fun rejectsNestedTreesAcrossWorkspaces() = runTest {
        val workspaces = FakeWorkspaceRepository().apply { seed("w1", "w2") }
        val repo = FolderGrantRepositoryImpl(workspaces, authoritySource)
        val parent = GrantFixtures.grant(documentId = "primary:Photos")
        val parentAncestry = verified(parent)
        assertTrue(repo.add("w1", parent, parentAncestry) is GrantMutationResult.Added)

        val child = GrantFixtures.grant(documentId = "primary:Photos/Trip")
        val result = repo.add(
            workspaceId = "w2",
            grant = child,
            candidateAncestry = verified(
                documentId = child.treeDocumentId,
                authority = child.treeAuthority,
                documentIds = listOf("root", parent.treeDocumentId, child.treeDocumentId)
            ),
            existingAncestries = mapOf(parent.identity to parentAncestry)
        )

        assertEquals(
            GrantMutationCode.TREE_OVERLAP,
            (result as GrantMutationResult.Rejected).code
        )
    }

    @Test
    fun failsClosedWhenAnExistingProviderPathIsUnknown() = runTest {
        val workspaces = FakeWorkspaceRepository().apply { seed("w1", "w2") }
        val repo = FolderGrantRepositoryImpl(workspaces, authoritySource)
        val first = GrantFixtures.grant(documentId = "primary:Photos")
        assertTrue(repo.add("w1", first, verified(first)) is GrantMutationResult.Added)

        val second = GrantFixtures.grant(documentId = "primary:Music")
        val result = repo.add("w2", second, verified(second))

        assertEquals(
            GrantMutationCode.OVERLAP_UNVERIFIABLE,
            (result as GrantMutationResult.Rejected).code
        )
    }

    @Test
    fun aCandidateWithoutVerifiedAncestryIsRejectedBeforeAnyWrite() = runTest {
        val workspaces = FakeWorkspaceRepository().apply { seed("w1") }
        val repo = FolderGrantRepositoryImpl(workspaces, authoritySource)
        val grant = GrantFixtures.grant(documentId = "primary:Photos")

        val result = repo.add(
            workspaceId = "w1",
            grant = grant,
            candidateAncestry = ProviderAncestry.Unverifiable(AncestryFailureCode.INCOMPLETE)
        )

        assertEquals(
            GrantMutationCode.OVERLAP_UNVERIFIABLE,
            (result as GrantMutationResult.Rejected).code
        )
        assertTrue(repo.snapshot("w1").grants.isEmpty())
        assertNull(workspaces.rowOf("w1")?.attributes?.get(FolderGrantCodec.KEY_GRANTS))
    }

    @Test
    fun anAmbiguousOrDeniedAncestryIsAlwaysUnverifiable() = runTest {
        val workspaces = FakeWorkspaceRepository().apply { seed("w1", "w2") }
        val repo = FolderGrantRepositoryImpl(workspaces, authoritySource)
        val first = GrantFixtures.grant(documentId = "primary:Photos")
        assertTrue(repo.add("w1", first, verified(first)) is GrantMutationResult.Added)

        for (code in listOf(
            AncestryFailureCode.AMBIGUOUS,
            AncestryFailureCode.PERMISSION_DENIED,
            AncestryFailureCode.PROVIDER_UNAVAILABLE
        )) {
            val candidate = GrantFixtures.grant(documentId = "primary:Music")
            val result = repo.add(
                workspaceId = "w2",
                grant = candidate,
                candidateAncestry = ProviderAncestry.Unverifiable(code),
                existingAncestries = mapOf(
                    first.identity to ProviderAncestry.Unverifiable(code)
                )
            )
            assertEquals(
                "expected fail-closed for $code",
                GrantMutationCode.OVERLAP_UNVERIFIABLE,
                (result as GrantMutationResult.Rejected).code
            )
        }
        assertTrue(repo.snapshot("w2").grants.isEmpty())
    }

    @Test
    fun rejectsMixingProviderAuthorities() = runTest {
        val workspaces = FakeWorkspaceRepository().apply { seed("w1", "w2") }
        val repo = FolderGrantRepositoryImpl(workspaces, authoritySource)
        val first = GrantFixtures.grant(documentId = "primary:Photos")
        val firstAncestry = verified(first)
        assertTrue(repo.add("w1", first, firstAncestry) is GrantMutationResult.Added)

        val other = GrantFixtures.grant(
            documentId = "primary:Photos",
            authority = GrantFixtures.OTHER_AUTHORITY
        )
        val result = repo.add(
            workspaceId = "w2",
            grant = other,
            candidateAncestry = verified(
                documentId = "primary:Photos",
                authority = GrantFixtures.OTHER_AUTHORITY,
                documentIds = listOf("other-root", "primary:Photos")
            ),
            existingAncestries = mapOf(first.identity to firstAncestry)
        )

        assertEquals(
            GrantMutationCode.PROVIDER_MIX_UNSUPPORTED,
            (result as GrantMutationResult.Rejected).code
        )
    }

    @Test
    fun rejectsAGrantFromTheRunningAppsOwnProvider() = runTest {
        val workspaces = FakeWorkspaceRepository().apply { seed("w1") }
        val repo = FolderGrantRepositoryImpl(workspaces, authoritySource)
        val own = GrantFixtures.grant(documentId = "primary:Linexa", authority = ownAuthority)

        val result = repo.add("w1", own, verified(own))

        assertEquals(
            GrantMutationCode.INVALID_GRANT,
            (result as GrantMutationResult.Rejected).code
        )
    }

    @Test
    fun aStoredGrantFromTheRunningAppsOwnProviderIsUnreadable() = runTest {
        val workspaces = FakeWorkspaceRepository().apply { seed("w1") }
        val repo = FolderGrantRepositoryImpl(workspaces, authoritySource)
        val own = GrantFixtures.grant(documentId = "primary:Linexa", authority = ownAuthority)
        val encoded = FolderGrantCodec.encode(listOf(own)) as com.fem.linexa.domain.workspace.grants.GrantEncodeResult.Encoded
        workspaces.forceAttributes("w1", mapOf(FolderGrantCodec.KEY_GRANTS to encoded.json))

        val snapshot = repo.snapshot("w1")
        assertTrue(snapshot.grants.isEmpty())
        assertFalse(snapshot.diagnostics.isEmpty())
    }

    @Test
    fun aGrantIdFromAnotherWorkspaceResolvesAsMissing() = runTest {
        val workspaces = FakeWorkspaceRepository().apply { seed("w1", "w2") }
        val repo = FolderGrantRepositoryImpl(workspaces, authoritySource)
        val grant = GrantFixtures.grant(documentId = "primary:Photos")
        assertTrue(repo.add("w1", grant, verified(grant)) is GrantMutationResult.Added)

        assertNull(repo.get("w2", grant.id))
        assertEquals(GrantMutationResult.GrantMissing, repo.remove("w2", grant.id))
        assertEquals(
            GrantMutationResult.GrantMissing,
            repo.update("w2", grant.id) { it.copy(state = GrantState.ACTIVE) }
        )
        assertTrue(repo.snapshot("w2").grants.isEmpty())
        assertEquals(grant.id, repo.get("w1", grant.id)?.id)
    }

    @Test
    fun aMalformedBlockAnywhereBlocksANewGlobalDecision() = runTest {
        val workspaces = FakeWorkspaceRepository().apply { seed("w1", "w2") }
        val repo = FolderGrantRepositoryImpl(workspaces, authoritySource)
        val first = GrantFixtures.grant(documentId = "primary:Photos")
        assertTrue(repo.add("w1", first, verified(first)) is GrantMutationResult.Added)

        workspaces.forceAttributes(
            "w2",
            mapOf(FolderGrantCodec.KEY_GRANTS to "{not-json")
        )

        val second = GrantFixtures.grant(documentId = "primary:Music")
        val result = repo.add(
            workspaceId = "w1",
            grant = second,
            candidateAncestry = verified(second),
            existingAncestries = mapOf(first.identity to verified(first))
        )

        assertEquals(
            GrantMutationCode.OVERLAP_UNVERIFIABLE,
            (result as GrantMutationResult.Rejected).code
        )
        assertFalse(repo.snapshot("w2").diagnostics.isEmpty())
    }

    @Test
    fun enforcesTheEightGrantCeiling() = runTest {
        val workspaces = FakeWorkspaceRepository().apply { seed("w1") }
        val repo = FolderGrantRepositoryImpl(workspaces, authoritySource)
        val added = mutableListOf<FolderGrant>()

        for (index in 0 until 8) {
            val grant = GrantFixtures.grant(documentId = "primary:Folder$index")
            val result = repo.add(
                workspaceId = "w1",
                grant = grant,
                candidateAncestry = verified(grant),
                existingAncestries = added.associate { it.identity to verified(it) }
            )
            assertTrue("add $index failed: $result", result is GrantMutationResult.Added)
            added += grant
        }

        val ninth = GrantFixtures.grant(documentId = "primary:Folder8")
        val result = repo.add(
            workspaceId = "w1",
            grant = ninth,
            candidateAncestry = verified(ninth),
            existingAncestries = added.associate { it.identity to verified(it) }
        )

        assertEquals(
            GrantMutationCode.GRANT_LIMIT_REACHED,
            (result as GrantMutationResult.Rejected).code
        )
    }

    @Test
    fun rejectsADuplicateGuestSlugInsideTheWorkspace() = runTest {
        val workspaces = FakeWorkspaceRepository().apply { seed("w1") }
        val repo = FolderGrantRepositoryImpl(workspaces, authoritySource)
        val first = GrantFixtures.grant(documentId = "primary:Photos", guestSlug = "same")
        assertTrue(repo.add("w1", first, verified(first)) is GrantMutationResult.Added)

        val second = GrantFixtures.grant(documentId = "primary:Music", guestSlug = "same")
        val result = repo.add(
            workspaceId = "w1",
            grant = second,
            candidateAncestry = verified(second),
            existingAncestries = mapOf(first.identity to verified(first))
        )

        assertEquals(
            GrantMutationCode.DUPLICATE_GUEST_SLUG,
            (result as GrantMutationResult.Rejected).code
        )
    }

    @Test
    fun updateIsAtomicAndKeepsTheIdentityImmutable() = runTest {
        val workspaces = FakeWorkspaceRepository().apply { seed("w1") }
        val repo = FolderGrantRepositoryImpl(workspaces, authoritySource)
        val grant = GrantFixtures.grant(documentId = "primary:Photos")
        assertTrue(repo.add("w1", grant, verified(grant)) is GrantMutationResult.Added)

        val activated = repo.update("w1", grant.id) {
            it.copy(state = GrantState.ACTIVE, mirrorBytes = 42, pendingChangeCount = 2)
        }
        assertTrue(activated is GrantMutationResult.Updated)
        assertEquals(42L, (activated as GrantMutationResult.Updated).grant.mirrorBytes)
        assertEquals(GrantState.ACTIVE, repo.get("w1", grant.id)?.state)

        val identityChange = repo.update("w1", grant.id) {
            it.copy(treeDocumentId = "primary:Other")
        }
        assertEquals(
            GrantMutationCode.IMMUTABLE_IDENTITY,
            (identityChange as GrantMutationResult.Rejected).code
        )

        val invalidChange = repo.update("w1", grant.id) {
            it.copy(displayName = "x".repeat(201))
        }
        assertEquals(
            GrantMutationCode.INVALID_GRANT,
            (invalidChange as GrantMutationResult.Rejected).code
        )
    }

    @Test
    fun removeDeletesOnlyTheTargetGrantAndItsKey() = runTest {
        val workspaces = FakeWorkspaceRepository().apply { seed("w1") }
        val repo = FolderGrantRepositoryImpl(workspaces, authoritySource)
        val grant = GrantFixtures.grant(documentId = "primary:Photos")
        assertTrue(repo.add("w1", grant, verified(grant)) is GrantMutationResult.Added)

        assertEquals(GrantMutationResult.Removed(grant.id), repo.remove("w1", grant.id))
        assertTrue(repo.snapshot("w1").grants.isEmpty())
        assertFalse(
            workspaces.rowOf("w1")?.attributes?.containsKey(FolderGrantCodec.KEY_GRANTS) == true
        )
        assertEquals("catalog", workspaces.rowOf("w1")?.attributes?.get("install.source"))
        assertEquals(GrantMutationResult.GrantMissing, repo.remove("w1", grant.id))
    }

    @Test
    fun allGrantsReturnsEveryValidGrantAcrossWorkspacesAndHidesCorruptBlocks() = runTest {
        val workspaces = FakeWorkspaceRepository().apply { seed("w1", "w2") }
        val repo = FolderGrantRepositoryImpl(workspaces, authoritySource)
        val first = GrantFixtures.grant(documentId = "primary:Photos")
        val second = GrantFixtures.grant(documentId = "primary:Music")
        assertTrue(repo.add("w1", first, verified(first)) is GrantMutationResult.Added)
        assertTrue(
            repo.add(
                "w2",
                second,
                verified(second),
                mapOf(first.identity to verified(first))
            ) is GrantMutationResult.Added
        )

        assertEquals(setOf(first, second), repo.allGrants().toSet())

        workspaces.forceAttributes("w2", mapOf(FolderGrantCodec.KEY_GRANTS to "{not-json"))
        assertEquals(listOf(first), repo.allGrants())
    }

    @Test
    fun missingWorkspaceIsExplicitRatherThanAnEmptySuccess() = runTest {
        val workspaces = FakeWorkspaceRepository()
        val repo = FolderGrantRepositoryImpl(workspaces, authoritySource)
        val grant = GrantFixtures.grant()

        val snapshot = repo.snapshot("missing")
        assertFalse(snapshot.workspaceExists)
        assertTrue(snapshot.grants.isEmpty())
        assertEquals(
            GrantMutationResult.WorkspaceMissing,
            repo.add("missing", grant, verified(grant))
        )
        assertEquals(GrantMutationResult.WorkspaceMissing, repo.remove("missing", grant.id))
    }

    @Test
    fun concurrentAddsFromTwoWorkspacesCannotBothCommitTheSameTree() = runTest {
        val workspaces = FakeWorkspaceRepository().apply { seed("w1", "w2") }
        val repo = FolderGrantRepositoryImpl(workspaces, authoritySource)
        val first = GrantFixtures.grant(documentId = "primary:Shared")
        val second = GrantFixtures.grant(documentId = "primary:Shared")

        val results = coroutineScope {
            listOf(
                async { repo.add("w1", first, verified(first)) },
                async { repo.add("w2", second, verified(second)) }
            ).awaitAll()
        }

        assertEquals(1, results.count { it is GrantMutationResult.Added })
        assertEquals(1, results.count { it is GrantMutationResult.Rejected })
    }

    @Test
    fun snapshotSplitsQuarantineFromActiveUsage() = runTest {
        val workspaces = FakeWorkspaceRepository().apply { seed("w1") }
        val repo = FolderGrantRepositoryImpl(workspaces, authoritySource)
        val active = GrantFixtures.grant(
            documentId = "primary:Active",
            state = GrantState.ACTIVE,
            mirrorBytes = 200
        )
        val quarantined = GrantFixtures.grant(
            documentId = "primary:Quarantined",
            state = GrantState.QUARANTINED,
            mirrorBytes = 100
        )
        assertTrue(repo.add("w1", active, verified(active)) is GrantMutationResult.Added)
        assertTrue(
            repo.add(
                "w1",
                quarantined,
                verified(quarantined),
                mapOf(active.identity to verified(active))
            ) is GrantMutationResult.Added
        )

        val snapshot = repo.snapshot("w1")

        assertEquals(200L, snapshot.usage.activeMirrorBytes)
        assertEquals(100L, snapshot.usage.quarantineBytes)
        assertEquals(300L, snapshot.usage.totalBytes)
    }

    @Test
    fun rejectsAnInvalidCandidateBeforeAnyWrite() = runTest {
        val workspaces = FakeWorkspaceRepository().apply { seed("w1") }
        val repo = FolderGrantRepositoryImpl(workspaces, authoritySource)
        val invalid = GrantFixtures.grant(guestSlug = "Invalid")

        val result = repo.add("w1", invalid, verified(invalid))

        assertEquals(
            GrantMutationCode.INVALID_GRANT,
            (result as GrantMutationResult.Rejected).code
        )
        assertTrue(repo.snapshot("w1").grants.isEmpty())
        assertNull(workspaces.rowOf("w1")?.attributes?.get(FolderGrantCodec.KEY_GRANTS))
    }

    private fun verified(grant: FolderGrant): ProviderAncestry =
        verified(
            documentId = grant.treeDocumentId,
            authority = grant.treeAuthority,
            documentIds = listOf("root", grant.treeDocumentId)
        )

    private fun verified(
        documentId: String,
        authority: String,
        documentIds: List<String>
    ): ProviderAncestry =
        ProviderAncestry.Verified(
            GrantFixtures.path(
                documentId = documentId,
                authority = authority,
                documentIds = documentIds
            )
        )

    private class FakeWorkspaceRepository : WorkspaceRepository {
        private val mutex = Mutex()
        private val rows = LinkedHashMap<String, WorkspaceMetadata>()
        private val state = MutableStateFlow<List<WorkspaceMetadata>>(emptyList())

        fun seed(vararg ids: String) {
            for (id in ids) rows[id] = metadata(id)
            publish()
        }

        suspend fun rowOf(id: String): WorkspaceMetadata? = mutex.withLock { rows[id] }

        suspend fun forceAttributes(id: String, attributes: Map<String, String>) {
            mutex.withLock {
                rows[id]?.let { rows[id] = it.copy(attributes = it.attributes + attributes) }
                publish()
            }
        }

        override fun observeAll(): Flow<List<WorkspaceMetadata>> = state.map { it.toList() }

        override fun observeById(id: String): Flow<WorkspaceMetadata?> =
            state.map { rows -> rows.firstOrNull { it.id == id } }

        override suspend fun getById(id: String): WorkspaceMetadata? =
            mutex.withLock { rows[id] }

        override suspend fun insert(metadata: WorkspaceMetadata) {
            mutex.withLock {
                rows[metadata.id] = metadata
                publish()
            }
        }

        override suspend fun update(metadata: WorkspaceMetadata) {
            mutex.withLock {
                rows[metadata.id] = metadata
                publish()
            }
        }

        override suspend fun deleteById(id: String) {
            mutex.withLock {
                rows.remove(id)
                publish()
            }
        }

        override suspend fun updateStatus(id: String, status: WorkspaceStatus) {
            mutex.withLock {
                rows[id]?.let { rows[id] = it.copy(status = status) }
                publish()
            }
        }

        override suspend fun updateFeatureToggles(id: String, toggles: Map<String, Boolean>) {
            mutex.withLock {
                rows[id]?.let { rows[id] = it.copy(featureToggles = toggles) }
                publish()
            }
        }

        override suspend fun updateAttributes(id: String, attributes: Map<String, String>) {
            mutex.withLock {
                rows[id]?.let { rows[id] = it.copy(attributes = it.attributes + attributes) }
                publish()
            }
        }

        override suspend fun mutate(
            id: String,
            transform: (WorkspaceMetadata) -> WorkspaceMetadata
        ): WorkspaceMetadata? = mutex.withLock {
            val current = rows[id] ?: return@withLock null
            val next = transform(current)
            rows[id] = next
            publish()
            next
        }

        private fun publish() {
            state.value = rows.values.toList()
        }

        private fun metadata(id: String): WorkspaceMetadata = WorkspaceMetadata(
            id = id,
            status = WorkspaceStatus.Ready,
            distro = DistroInfo("Debian", "12", "arm64"),
            displayName = id,
            avatarLetter = "L",
            avatarColorHex = "#000000",
            rootfsPath = "/workspaces/$id",
            createdAt = 1,
            runtimeConfig = RuntimeConfig(),
            terminalSettings = TerminalSettings(),
            featureToggles = emptyMap(),
            attributes = mapOf("install.source" to "catalog")
        )
    }
}
