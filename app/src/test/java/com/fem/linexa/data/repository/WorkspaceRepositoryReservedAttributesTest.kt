package com.fem.linexa.data.repository

import com.fem.linexa.data.room.WorkspaceDao
import com.fem.linexa.domain.security.SecretAttributeCodec
import com.fem.linexa.domain.security.SecretAttributeCodecTest
import com.fem.linexa.domain.workspace.DistroInfo
import com.fem.linexa.domain.workspace.ReservedAttributeUpdate
import com.fem.linexa.domain.workspace.RuntimeConfig
import com.fem.linexa.domain.workspace.TerminalSettings
import com.fem.linexa.domain.workspace.WorkspaceAttributeWriteDenied
import com.fem.linexa.domain.workspace.WorkspaceMetadata
import com.fem.linexa.domain.workspace.WorkspaceStatus
import com.fem.linexa.domain.workspace.grants.FolderGrantCodec
import com.fem.linexa.domain.workspace.grants.GrantEncodeResult
import com.fem.linexa.domain.workspace.grants.GrantFixtures
import com.fem.linexa.domain.workspace.grants.GrantMutationResult
import com.fem.linexa.domain.workspace.grants.ProviderAncestry
import com.fem.linexa.domain.workspace.grants.ProviderAuthoritySource
import com.fem.linexa.service.runtime.WorkspaceFileManager
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.mockito.Mockito

/**
 * The reserved-attribute guard against the **real** repository, not a fake:
 * every generic write path must refuse the grant key even when the payload is
 * structurally valid, and the dedicated atomic path must be the only one that
 * changes it.
 */
class WorkspaceRepositoryReservedAttributesTest {

    private val key = FolderGrantCodec.KEY_GRANTS
    private val dao = FakeDao()

    private val repository = WorkspaceRepositoryImpl(
        dao,
        Mockito.mock(WorkspaceFileManager::class.java),
        WorkspaceSecretAttributes(
            SecretAttributeCodec(SecretAttributeCodecTest.SoftwareAesGcmCipher())
        )
    )

    @Before
    fun seedRows() = runBlocking {
        dao.insert(row("w1"))
        dao.insert(row("w2"))
    }

    @Test
    fun insertRejectsTheReservedKeyBeforeAnyPersistence() = runTest {
        val insertedBefore = dao.inserts

        val error = runCatching {
            repository.insert(row("w3", mapOf(key to validPayload())))
        }.exceptionOrNull()

        assertTrue("expected WorkspaceAttributeWriteDenied, got $error", error is WorkspaceAttributeWriteDenied)
        assertEquals(insertedBefore, dao.inserts)
        assertNull(dao.rows.value["w3"])
    }

    @Test
    fun updateAttributesRejectsTheReservedKeyAndWritesNothing() = runTest {
        val before = storedAttributes("w1")

        val error = runCatching {
            repository.updateAttributes(
                "w1",
                mapOf(key to validPayload(), "install.source" to "import")
            )
        }.exceptionOrNull()

        assertTrue("expected WorkspaceAttributeWriteDenied, got $error", error is WorkspaceAttributeWriteDenied)
        assertEquals(before, storedAttributes("w1"))
    }

    @Test
    fun aGenericRowMutationMayNotAddChangeOrRemoveTheReservedKey() = runTest {
        assertTrue(
            repository.mutateReservedAttribute("w1", key) {
                ReservedAttributeUpdate.Set(validPayload())
            } != null
        )

        val add = runCatching {
            repository.mutate("w2") {
                it.copy(attributes = it.attributes + (key to validPayload()))
            }
        }.exceptionOrNull()
        assertTrue(add is WorkspaceAttributeWriteDenied)

        val change = runCatching {
            repository.mutate("w1") {
                it.copy(attributes = it.attributes + (key to validPayload() + " "))
            }
        }.exceptionOrNull()
        assertTrue(change is WorkspaceAttributeWriteDenied)

        val remove = runCatching {
            repository.mutate("w1") { it.copy(attributes = it.attributes - key) }
        }.exceptionOrNull()
        assertTrue(remove is WorkspaceAttributeWriteDenied)

        assertNotNull(storedAttributes("w1")[key])
    }

    @Test
    fun aGenericRowMutationMayCarryTheReservedValueThroughUnchanged() = runTest {
        val payload = validPayload()
        repository.mutateReservedAttribute("w1", key) { ReservedAttributeUpdate.Set(payload) }

        val updated = repository.mutate("w1") {
            it.copy(displayName = "renamed")
        }

        assertEquals("renamed", updated?.displayName)
        assertEquals(payload, storedAttributes("w1")[key])
    }

    @Test
    fun theAtomicPathSetsKeepsAndRemovesExactlyOneKey() = runTest {
        val payload = validPayload()

        val set = repository.mutateReservedAttribute("w1", key) {
            ReservedAttributeUpdate.Set(payload)
        }
        assertEquals(payload, set?.attributes?.get(key))
        assertEquals("catalog", storedAttributes("w1")["install.source"])

        val updatesBefore = dao.updates
        val kept = repository.mutateReservedAttribute("w1", key) {
            ReservedAttributeUpdate.Keep
        }
        assertEquals(payload, kept?.attributes?.get(key))
        assertEquals("Keep must not write", updatesBefore, dao.updates)

        val removed = repository.mutateReservedAttribute("w1", key) {
            ReservedAttributeUpdate.Remove
        }
        assertNull(removed?.attributes?.get(key))
        assertNull(storedAttributes("w1")[key])
        assertEquals("catalog", storedAttributes("w1")["install.source"])
    }

    @Test
    fun theAtomicPathRejectsNonReservedKeys() = runTest {
        val error = runCatching {
            repository.mutateReservedAttribute("w1", "install.source") {
                ReservedAttributeUpdate.Set("import")
            }
        }.exceptionOrNull()

        assertTrue(error is WorkspaceAttributeWriteDenied)
        assertEquals("catalog", storedAttributes("w1")["install.source"])
    }

    @Test
    fun theAtomicPathRejectsMalformedGrantPayloadsWithoutWriting() = runTest {
        val updatesBefore = dao.updates

        for (bad in listOf("{not-json", "{\"version\":99}", "{\"version\":1}", "42")) {
            val error = runCatching {
                repository.mutateReservedAttribute("w1", key) {
                    ReservedAttributeUpdate.Set(bad)
                }
            }.exceptionOrNull()
            assertTrue("expected rejection for $bad, got $error", error is WorkspaceAttributeWriteDenied)
        }

        assertEquals(updatesBefore, dao.updates)
        assertNull(storedAttributes("w1")[key])
    }

    @Test
    fun racingGenericWritersCannotCorruptTheGrantBlock() = runTest {
        val grants = FolderGrantRepositoryImpl(
            repository,
            ProviderAuthoritySource { "com.fem.linexa.docs" }
        )
        val grant = GrantFixtures.grant(documentId = "primary:Photos")
        val payload = validPayload()

        val results = coroutineScope {
            listOf(
                async { grants.add("w1", grant, verified(grant)) },
                async {
                    runCatching {
                        repository.mutate("w1") {
                            it.copy(attributes = it.attributes + (key to payload))
                        }
                    }.exceptionOrNull()
                }
            ).awaitAll()
        }

        assertTrue(results[0] is GrantMutationResult.Added)
        assertTrue(results[1] is WorkspaceAttributeWriteDenied)
        assertEquals(1, globalGrantCount())
        assertEquals(grant.identity, grants.snapshot("w1").grants.single().identity)
    }

    @Test
    fun twoWorkspacesRacingForTheSameTreeThroughTheRealRowStoreAdmitExactlyOne() = runTest {
        val grants = FolderGrantRepositoryImpl(
            repository,
            ProviderAuthoritySource { "com.fem.linexa.docs" }
        )
        val first = GrantFixtures.grant(documentId = "primary:Shared")
        val second = GrantFixtures.grant(documentId = "primary:Shared")

        val results = coroutineScope {
            listOf(
                async { grants.add("w1", first, verified(first)) },
                async { grants.add("w2", second, verified(second)) }
            ).awaitAll()
        }

        assertEquals(1, results.count { it is GrantMutationResult.Added })
        assertEquals(1, results.count { it is GrantMutationResult.Rejected })
        assertEquals(1, globalGrantCount())
    }

    private fun globalGrantCount(): Int =
        dao.rows.value.values.sumOf { row ->
            FolderGrantCodec.decode(row.attributes[key]).grants.size
        }

    private fun storedAttributes(id: String): Map<String, String> =
        dao.rows.value.getValue(id).attributes

    private fun validPayload(): String {
        val grant = GrantFixtures.grant(documentId = "primary:Photos")
        return (FolderGrantCodec.encode(listOf(grant)) as GrantEncodeResult.Encoded).json
    }

    private fun verified(grant: com.fem.linexa.domain.workspace.grants.FolderGrant): ProviderAncestry =
        ProviderAncestry.Verified(
            GrantFixtures.path(
                documentId = grant.treeDocumentId,
                authority = grant.treeAuthority,
                documentIds = listOf("root", grant.treeDocumentId)
            )
        )

    private fun row(id: String, attributes: Map<String, String> = emptyMap()) = WorkspaceMetadata(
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
        attributes = mapOf("install.source" to "catalog") + attributes
    )

    private class FakeDao : WorkspaceDao {
        private val json = Json { ignoreUnknownKeys = true }
        val rows = MutableStateFlow<Map<String, WorkspaceMetadata>>(emptyMap())
        var inserts = 0
        var updates = 0

        override fun observeAll(): Flow<List<WorkspaceMetadata>> = rows.map { it.values.toList() }
        override fun observeById(id: String): Flow<WorkspaceMetadata?> = rows.map { it[id] }
        override suspend fun getById(id: String): WorkspaceMetadata? = rows.value[id]
        override suspend fun insert(workspace: WorkspaceMetadata) {
            inserts++
            rows.value = rows.value + (workspace.id to workspace)
        }
        override suspend fun update(workspace: WorkspaceMetadata) {
            updates++
            rows.value = rows.value + (workspace.id to workspace)
        }
        override suspend fun deleteById(id: String) {
            rows.value = rows.value - id
        }
        override suspend fun updateStatus(id: String, status: String) {
            val current = rows.value[id] ?: return
            rows.value = rows.value + (
                id to current.copy(status = json.decodeFromString<WorkspaceStatus>(status))
                )
        }
    }
}
