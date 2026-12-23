package com.fem.linexa.domain.workspace.grants

import com.fem.linexa.domain.workspace.DistroInfo
import com.fem.linexa.domain.workspace.RuntimeConfig
import com.fem.linexa.domain.workspace.TerminalSettings
import com.fem.linexa.domain.workspace.WorkspaceMetadata
import com.fem.linexa.domain.workspace.WorkspaceRepository
import com.fem.linexa.domain.workspace.WorkspaceStatus
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GrantLifecycleTest {

    private val workspaceId = "w1"
    private val authority = GrantFixtures.AUTHORITY
    private val treeUri = "content://$authority/tree/primary%3APhotos"
    private val identity = TreeIdentity(authority, "primary:Photos")

    private val workspaces = FakeWorkspaces(workspaceId)
    private val grants = FakeGrants()
    private val permissions = FakePermissions()
    private val ancestry = FakeAncestry()
    private val displayNames = FakeDisplayNames()
    private val coordinator = FolderGrantCoordinator(
        workspaces = workspaces,
        grants = grants,
        permissions = permissions,
        ancestry = ancestry,
        displayNames = displayNames,
        clock = GrantClock { 1_000L },
        ids = GrantIdSource { "11111111-1111-1111-1111-111111111111" }
    )

    @Test
    fun addAcquiresVerifiesAndPersistsAPendingGrant() = runTest {
        val peer = GrantFixtures.grant(documentId = "primary:Music")
        grants.seed("w2", peer)
        val peerAncestry = verified("primary:Music", listOf("root", "primary:Music"))
        ancestry.results[peer.identity] = peerAncestry
        ancestry.results[identity] = verified("primary:Photos", listOf("root", "primary:Photos"))
        displayNames.names[identity] = "Photos"

        val result = coordinator.add(workspaceId, treeUri)

        val added = (result as GrantLifecycleResult.Added).grant
        assertEquals(identity, added.identity)
        assertEquals(treeUri, added.treeUri)
        assertEquals("Photos", added.displayName)
        assertEquals(GrantState.PENDING, added.state)
        assertEquals(1_000L, added.createdAtEpochMs)
        assertEquals(1_000L, added.lastVerifiedAtEpochMs)
        assertTrue(added.guestSlug.matches(Regex("^[a-z0-9][a-z0-9-]{0,47}$")))
        assertEquals(listOf(treeUri), permissions.acquired)
        assertEquals(
            ancestry.results.getValue(identity),
            grants.lastCandidateAncestry
        )
        assertEquals(peerAncestry, grants.lastPeerAncestries.getValue(peer.identity))
        assertTrue(permissions.released.isEmpty())
    }

    @Test
    fun duplicateIdentityIsRejectedBeforeTouchingTheExistingPermission() = runTest {
        val existing = GrantFixtures.grant(documentId = "primary:Photos")
        grants.seed("w2", existing)

        val result = coordinator.add(workspaceId, treeUri)

        assertEquals(
            GrantLifecycleCode.TREE_DUPLICATE,
            (result as GrantLifecycleResult.Rejected).code
        )
        assertTrue(permissions.acquired.isEmpty())
        assertTrue(permissions.released.isEmpty())
        assertEquals(0, grants.addCalls)
        assertTrue(ancestry.reads.isEmpty())
    }

    @Test
    fun aDeniedOrUnpersistablePermissionNeverReachesTheRepository() = runTest {
        ancestry.results[identity] = verified("primary:Photos", listOf("root", "primary:Photos"))

        for ((state, expected) in listOf(
            GrantPermissionState.DENIED to GrantLifecycleCode.PERMISSION_DENIED,
            GrantPermissionState.PERSIST_FAILED to GrantLifecycleCode.PERMISSION_PERSIST_FAILED,
            GrantPermissionState.PROVIDER_UNAVAILABLE to GrantLifecycleCode.PROVIDER_UNAVAILABLE
        )) {
            permissions.acquireState = state
            val result = coordinator.add(workspaceId, treeUri)
            assertEquals(expected, (result as GrantLifecycleResult.Rejected).code)
            assertEquals(0, grants.addCalls)
            assertTrue(permissions.released.isEmpty())
        }
    }

    @Test
    fun anInvalidTreeUriIsRejectedWithoutAcquiringPermission() = runTest {
        for (bad in listOf("https://example.com/tree/x", "content://$authority/document/x", "not a uri")) {
            val result = coordinator.add(workspaceId, bad)
            assertEquals(
                GrantLifecycleCode.INVALID_TREE_URI,
                (result as GrantLifecycleResult.Rejected).code
            )
        }
        assertTrue(permissions.acquired.isEmpty())
        assertTrue(grants.addCalls == 0)
    }

    @Test
    fun unverifiableCandidateAncestryReleasesTheNewPermissionAndFailsClosed() = runTest {
        ancestry.results[identity] = ProviderAncestry.Unverifiable(AncestryFailureCode.INCOMPLETE)

        val result = coordinator.add(workspaceId, treeUri)

        assertEquals(
            GrantLifecycleCode.OVERLAP_UNVERIFIABLE,
            (result as GrantLifecycleResult.Rejected).code
        )
        assertEquals(listOf(treeUri), permissions.released)
        assertEquals(0, grants.addCalls)
    }

    @Test
    fun aRepositoryOverlapRejectionReleasesTheNewPermission() = runTest {
        ancestry.results[identity] = verified("primary:Photos", listOf("root", "primary:Photos"))
        grants.addResult = {
            GrantMutationResult.Rejected(GrantMutationCode.TREE_OVERLAP)
        }

        val result = coordinator.add(workspaceId, treeUri)

        assertEquals(
            GrantLifecycleCode.TREE_OVERLAP,
            (result as GrantLifecycleResult.Rejected).code
        )
        assertEquals(listOf(treeUri), permissions.released)
    }

    @Test
    fun aMissingWorkspaceReleasesTheNewPermission() = runTest {
        ancestry.results[identity] = verified("primary:Photos", listOf("root", "primary:Photos"))
        grants.addResult = { GrantMutationResult.WorkspaceMissing }

        val result = coordinator.add(workspaceId, treeUri)

        assertEquals(
            GrantLifecycleCode.WORKSPACE_MISSING,
            (result as GrantLifecycleResult.Rejected).code
        )
        assertEquals(listOf(treeUri), permissions.released)
    }

    @Test
    fun theDisplayNameIsSanitizedAndFallsBackToTheDocumentId() = runTest {
        ancestry.results[identity] = verified("primary:Photos", listOf("root", "primary:Photos"))
        displayNames.names[identity] = "  My/Folder\u0000  "

        val sanitized = (coordinator.add(workspaceId, treeUri) as GrantLifecycleResult.Added).grant
        assertFalse(sanitized.displayName.contains('/'))
        assertFalse(sanitized.displayName.any(Char::isISOControl))

        grants.clear()
        displayNames.names.remove(identity)
        val fallbackIdentity = TreeIdentity(authority, "primary:Trip")
        val fallbackUri = "content://$authority/tree/primary%3ATrip"
        ancestry.results[fallbackIdentity] =
            verified("primary:Trip", listOf("root", "primary:Trip"))
        val fallback = (coordinator.add(workspaceId, fallbackUri) as GrantLifecycleResult.Added).grant
        assertEquals("Trip", fallback.displayName)
    }

    @Test
    fun reconcileMarksMissingPermissionAsRevoked() = runTest {
        val grant = GrantFixtures.grant(documentId = "primary:Photos")
        grants.seed(workspaceId, grant)
        permissions.verifyState[grant.treeUri] = GrantPermissionState.DENIED

        val report = coordinator.reconcile(workspaceId)

        assertEquals(1, report.permissionLost)
        val stored = grants.get(workspaceId, grant.id)!!
        assertEquals(GrantState.REVOKED, stored.state)
        assertEquals("PERMISSION_LOST", stored.lastErrorCode)
        assertEquals(1_000L, stored.lastVerifiedAtEpochMs)
    }

    @Test
    fun reconcileMarksProviderLossUnavailableAndKeepsQuarantine() = runTest {
        val unavailable = GrantFixtures.grant(documentId = "primary:Photos")
        val quarantined = GrantFixtures.grant(documentId = "primary:Music")
            .copy(state = GrantState.QUARANTINED)
        grants.seed(workspaceId, unavailable, quarantined)
        permissions.verifyState[unavailable.treeUri] = GrantPermissionState.PROVIDER_UNAVAILABLE

        val report = coordinator.reconcile(workspaceId)

        assertEquals(1, report.providerUnavailable)
        assertEquals(GrantState.UNAVAILABLE, grants.get(workspaceId, unavailable.id)?.state)
        assertEquals("PROVIDER_UNAVAILABLE", grants.get(workspaceId, unavailable.id)?.lastErrorCode)
        assertEquals(GrantState.QUARANTINED, grants.get(workspaceId, quarantined.id)?.state)
    }

    @Test
    fun reconcileRestoresARevokedGrantWhenPermissionReturns() = runTest {
        val grant = GrantFixtures.grant(documentId = "primary:Photos")
            .copy(state = GrantState.REVOKED, lastErrorCode = "PERMISSION_LOST")
        grants.seed(workspaceId, grant)
        permissions.verifyState[grant.treeUri] = GrantPermissionState.GRANTED

        val report = coordinator.reconcile(workspaceId)

        assertEquals(1, report.restored)
        assertEquals(GrantState.PENDING, grants.get(workspaceId, grant.id)?.state)
        assertEquals(null, grants.get(workspaceId, grant.id)?.lastErrorCode)
    }

    @Test
    fun reconcileLeavesActiveAndDegradedGrantsAlone() = runTest {
        val active = GrantFixtures.grant(documentId = "primary:Photos")
            .copy(state = GrantState.ACTIVE)
        val degraded = GrantFixtures.grant(documentId = "primary:Music")
            .copy(state = GrantState.DEGRADED)
        grants.seed(workspaceId, active, degraded)
        permissions.verifyState[active.treeUri] = GrantPermissionState.GRANTED
        permissions.verifyState[degraded.treeUri] = GrantPermissionState.GRANTED

        val report = coordinator.reconcile(workspaceId)

        assertEquals(2, report.unchanged)
        assertEquals(GrantState.ACTIVE, grants.get(workspaceId, active.id)?.state)
        assertEquals(GrantState.DEGRADED, grants.get(workspaceId, degraded.id)?.state)
    }

    @Test
    fun reconcileCountsCorruptBlocksWithoutGuessing() = runTest {
        grants.corruptWorkspace = workspaceId

        val report = coordinator.reconcile(workspaceId)

        assertEquals(1, report.corruptBlocks)
        assertEquals(0, report.checked)
        assertTrue(permissions.verified.isEmpty())
    }

    @Test
    fun reconcileAllWalksEveryWorkspace() = runTest {
        val first = GrantFixtures.grant(documentId = "primary:Photos")
        val second = GrantFixtures.grant(documentId = "primary:Music")
        grants.seed("w1", first)
        grants.seed("w2", second)
        workspaces.seed("w2")

        val report = coordinator.reconcileAll()

        assertEquals(2, report.checked)
        assertEquals(2, report.unchanged)
        assertEquals(setOf(first.treeUri, second.treeUri), permissions.verified.toSet())
    }

    @Test
    fun revokeReleasesFirstThenMarksRevoked() = runTest {
        val grant = GrantFixtures.grant(documentId = "primary:Photos")
        grants.seed(workspaceId, grant)

        val result = coordinator.revoke(workspaceId, grant.id)

        assertTrue(result is GrantLifecycleResult.Revoked)
        assertEquals(GrantState.REVOKED, grants.get(workspaceId, grant.id)?.state)
        assertEquals(listOf(grant.treeUri), permissions.released)
    }

    @Test
    fun revokeDoesNotPersistWhenThePermissionCannotBeReleased() = runTest {
        val grant = GrantFixtures.grant(documentId = "primary:Photos")
        grants.seed(workspaceId, grant)
        permissions.releaseResult = false

        val result = coordinator.revoke(workspaceId, grant.id)

        assertEquals(
            GrantLifecycleCode.PERMISSION_RELEASE_FAILED,
            (result as GrantLifecycleResult.Rejected).code
        )
        assertEquals(GrantState.PENDING, grants.get(workspaceId, grant.id)?.state)
    }

    @Test
    fun removeReleasesThenDeletesTheRecord() = runTest {
        val grant = GrantFixtures.grant(documentId = "primary:Photos")
        grants.seed(workspaceId, grant)

        val result = coordinator.remove(workspaceId, grant.id)

        assertEquals(GrantLifecycleResult.Removed(grant.id), result)
        assertEquals(listOf("remove:${grant.id}"), grants.mutations.takeLast(1))
        assertEquals(0, grants.snapshot(workspaceId).grants.size)
        assertEquals(listOf(grant.treeUri), permissions.released)
    }

    @Test
    fun aMissingGrantIsExplicitForRevokeAndRemove() = runTest {
        assertEquals(
            GrantLifecycleCode.GRANT_MISSING,
            (coordinator.revoke(workspaceId, "missing") as GrantLifecycleResult.Rejected).code
        )
        assertEquals(
            GrantLifecycleCode.GRANT_MISSING,
            (coordinator.remove(workspaceId, "missing") as GrantLifecycleResult.Rejected).code
        )
        assertTrue(permissions.released.isEmpty())
    }

    private fun verified(documentId: String, documentIds: List<String>): ProviderAncestry =
        ProviderAncestry.Verified(
            GrantFixtures.path(
                documentId = documentId,
                authority = authority,
                documentIds = documentIds
            )
        )

    private class FakePermissions : GrantPermissionGateway {
        val acquired = mutableListOf<String>()
        val released = mutableListOf<String>()
        val verified = mutableListOf<String>()
        val verifyState = mutableMapOf<String, GrantPermissionState>()
        var acquireState = GrantPermissionState.GRANTED
        var releaseResult = true

        override suspend fun acquire(
            identity: TreeIdentity,
            treeUri: String
        ): GrantPermissionState {
            acquired += treeUri
            return acquireState
        }

        override suspend fun verify(treeUri: String): GrantPermissionState {
            verified += treeUri
            return verifyState[treeUri] ?: GrantPermissionState.GRANTED
        }

        override suspend fun release(treeUri: String): Boolean {
            released += treeUri
            return releaseResult
        }
    }

    private class FakeAncestry : ProviderAncestrySource {
        val results = mutableMapOf<TreeIdentity, ProviderAncestry>()
        val reads = mutableListOf<TreeIdentity>()

        override suspend fun read(identity: TreeIdentity): ProviderAncestry {
            reads += identity
            return results[identity]
                ?: ProviderAncestry.Unverifiable(AncestryFailureCode.INCOMPLETE)
        }
    }

    private class FakeDisplayNames : GrantDisplayNameSource {
        val names = mutableMapOf<TreeIdentity, String?>()
        override suspend fun displayName(identity: TreeIdentity): String? = names[identity]
    }

    private class FakeGrants : FolderGrantRepository {
        private val rows = mutableMapOf<String, MutableList<FolderGrant>>()
        private val signals = mutableMapOf<String, MutableStateFlow<GrantSnapshot>>()
        var addResult: (() -> GrantMutationResult)? = null
        var addCalls = 0
        var lastCandidateAncestry: ProviderAncestry? = null
        var lastPeerAncestries: Map<TreeIdentity, ProviderAncestry> = emptyMap()
        var corruptWorkspace: String? = null
        val mutations = mutableListOf<String>()

        fun seed(workspaceId: String, vararg grants: FolderGrant) {
            rows.getOrPut(workspaceId) { mutableListOf() }.addAll(grants)
            publish(workspaceId)
        }

        fun clear() {
            rows.clear()
            signals.clear()
        }

        override fun observe(workspaceId: String): Flow<GrantSnapshot> =
            signal(workspaceId).map { it }

        override suspend fun snapshot(workspaceId: String): GrantSnapshot {
            val grants = rows[workspaceId].orEmpty()
            return GrantSnapshot(
                workspaceId = workspaceId,
                workspaceExists = true,
                grants = grants,
                usage = FolderGrantLedger.from(grants),
                diagnostics = if (corruptWorkspace == workspaceId) {
                    listOf(GrantCodecDiagnostic(GrantCodecCode.MALFORMED_JSON))
                } else {
                    emptyList()
                }
            )
        }

        override suspend fun get(workspaceId: String, grantId: String): FolderGrant? =
            rows[workspaceId]?.firstOrNull { it.id == grantId }

        override suspend fun allGrants(): List<FolderGrant> = rows.values.flatten()

        override suspend fun add(
            workspaceId: String,
            grant: FolderGrant,
            candidateAncestry: ProviderAncestry,
            existingAncestries: Map<TreeIdentity, ProviderAncestry>
        ): GrantMutationResult {
            addCalls++
            lastCandidateAncestry = candidateAncestry
            lastPeerAncestries = existingAncestries
            addResult?.let { return it() }
            rows.getOrPut(workspaceId) { mutableListOf() }.add(grant)
            mutations += "add:${grant.id}"
            publish(workspaceId)
            return GrantMutationResult.Added(grant)
        }

        override suspend fun update(
            workspaceId: String,
            grantId: String,
            transform: (FolderGrant) -> FolderGrant
        ): GrantMutationResult {
            mutations += "update:$grantId"
            val list = rows[workspaceId] ?: return GrantMutationResult.GrantMissing
            val index = list.indexOfFirst { it.id == grantId }
            if (index < 0) return GrantMutationResult.GrantMissing
            val next = transform(list[index])
            list[index] = next
            publish(workspaceId)
            return GrantMutationResult.Updated(next)
        }

        override suspend fun remove(workspaceId: String, grantId: String): GrantMutationResult {
            mutations += "remove:$grantId"
            val list = rows[workspaceId] ?: return GrantMutationResult.GrantMissing
            if (!list.removeAll { it.id == grantId }) return GrantMutationResult.GrantMissing
            publish(workspaceId)
            return GrantMutationResult.Removed(grantId)
        }

        private fun signal(workspaceId: String): MutableStateFlow<GrantSnapshot> =
            signals.getOrPut(workspaceId) { MutableStateFlow(snapshotOf(workspaceId)) }

        private fun publish(workspaceId: String) {
            signal(workspaceId).value = snapshotOf(workspaceId)
        }

        private fun snapshotOf(workspaceId: String): GrantSnapshot {
            val grants = rows[workspaceId].orEmpty()
            return GrantSnapshot(
                workspaceId = workspaceId,
                workspaceExists = true,
                grants = grants.toList(),
                usage = FolderGrantLedger.from(grants),
                diagnostics = emptyList()
            )
        }
    }

    private class FakeWorkspaces(vararg ids: String) : WorkspaceRepository {
        private val rows = linkedMapOf<String, WorkspaceMetadata>()
        private val state = MutableStateFlow<List<WorkspaceMetadata>>(emptyList())

        init {
            ids.forEach { rows[it] = metadata(it) }
            state.value = rows.values.toList()
        }

        fun seed(id: String) {
            rows[id] = metadata(id)
            state.value = rows.values.toList()
        }

        override fun observeAll(): Flow<List<WorkspaceMetadata>> = state

        override fun observeById(id: String): Flow<WorkspaceMetadata?> =
            flowOf(rows[id])

        override suspend fun getById(id: String): WorkspaceMetadata? = rows[id]

        override suspend fun insert(metadata: WorkspaceMetadata) {
            rows[metadata.id] = metadata
            state.value = rows.values.toList()
        }

        override suspend fun update(metadata: WorkspaceMetadata) {
            rows[metadata.id] = metadata
            state.value = rows.values.toList()
        }

        override suspend fun deleteById(id: String) {
            rows.remove(id)
            state.value = rows.values.toList()
        }

        override suspend fun updateStatus(id: String, status: WorkspaceStatus) {
            rows[id]?.let { rows[id] = it.copy(status = status) }
            state.value = rows.values.toList()
        }

        override suspend fun updateFeatureToggles(id: String, toggles: Map<String, Boolean>) {
            rows[id]?.let { rows[id] = it.copy(featureToggles = toggles) }
            state.value = rows.values.toList()
        }

        override suspend fun updateAttributes(id: String, attributes: Map<String, String>) {
            rows[id]?.let { rows[id] = it.copy(attributes = it.attributes + attributes) }
            state.value = rows.values.toList()
        }

        private fun metadata(id: String) = WorkspaceMetadata(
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
            attributes = emptyMap()
        )
    }
}
