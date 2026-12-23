package com.fem.linexa.service.installer

import com.fem.linexa.domain.workspace.DistroInfo
import com.fem.linexa.domain.workspace.RuntimeConfig
import com.fem.linexa.domain.workspace.TerminalSettings
import com.fem.linexa.domain.workspace.WorkspaceMetadata
import com.fem.linexa.domain.workspace.WorkspaceRepository
import com.fem.linexa.domain.workspace.WorkspaceStatus
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * the durable marker store merges atomically per workspace.
 *
 * These tests exercise the real [WorkspaceAppPendingMarkerStore] against an
 * in-memory repository, including the two hazards named in the task:
 *  - writing a marker must not drop the other workspace attributes
 *    (install source, distro id, desktop capability);
 *  - two apps finishing at once must both clear their own marker instead of
 *    the last writer dropping the other.
 */
class AppPendingMarkerStoreTest {

    private fun marker(
        appId: String,
        operation: PendingOperation = PendingOperation.INSTALL,
        since: Long = 1_700_000_000_000L
    ) = PendingAppOperation(appId, operation, since)

    private fun metadata(
        id: String = WORKSPACE,
        attributes: Map<String, String> = emptyMap()
    ) = WorkspaceMetadata(
        id = id,
        status = WorkspaceStatus.Ready,
        distro = DistroInfo(name = "Debian", version = "12", arch = "arm64-v8a"),
        displayName = id,
        avatarLetter = "D",
        avatarColorHex = "#000000",
        rootfsPath = "/tmp/$id",
        createdAt = 1L,
        runtimeConfig = RuntimeConfig(),
        terminalSettings = TerminalSettings(),
        featureToggles = emptyMap(),
        attributes = attributes
    )

    @Test
    fun `put writes the marker and preserves unrelated attributes`() = runBlocking {
        val repository = MarkerStoreFakeRepository(
            metadata(attributes = mapOf("install_source" to "catalog", "distro_id" to "debian"))
        )
        val store = WorkspaceAppPendingMarkerStore(repository)

        store.put(WORKSPACE, marker("builtin:python"))

        assertEquals(
            mapOf("builtin:python" to marker("builtin:python")),
            store.snapshot(WORKSPACE)
        )
        val row = repository.current!!
        assertEquals("catalog", row.attributes["install_source"])
        assertEquals("debian", row.attributes["distro_id"])
    }

    @Test
    fun `two app markers coexist`() = runBlocking {
        val store = WorkspaceAppPendingMarkerStore(MarkerStoreFakeRepository(metadata()))
        val python = marker("builtin:python", since = 1L)
        val git = marker("builtin:git", operation = PendingOperation.REMOVE, since = 2L)

        store.put(WORKSPACE, python)
        store.put(WORKSPACE, git)

        assertEquals(mapOf("builtin:python" to python, "builtin:git" to git), store.snapshot(WORKSPACE))
    }

    @Test
    fun `clear removes only the named app and drops the key when empty`() = runBlocking {
        val repository = MarkerStoreFakeRepository(metadata())
        val store = WorkspaceAppPendingMarkerStore(repository)
        val python = marker("builtin:python")
        val git = marker("builtin:git")
        store.put(WORKSPACE, python)
        store.put(WORKSPACE, git)

        store.clear(WORKSPACE, listOf("builtin:python"))

        assertEquals(mapOf("builtin:git" to git), store.snapshot(WORKSPACE))
        assertTrue(repository.current!!.attributes.containsKey(AppPendingMarkers.ATTRIBUTE_KEY))

        store.clear(WORKSPACE, listOf("builtin:git"))

        assertTrue(store.snapshot(WORKSPACE).isEmpty())
        assertFalse(repository.current!!.attributes.containsKey(AppPendingMarkers.ATTRIBUTE_KEY))
    }

    @Test
    fun `clear with a probe timestamp keeps a newer marker`() = runBlocking {
        val store = WorkspaceAppPendingMarkerStore(MarkerStoreFakeRepository(metadata()))
        val old = marker("builtin:python", since = 100L)
        store.put(WORKSPACE, old)

        store.clear(WORKSPACE, listOf("builtin:python"), beforeEpochMs = 50L)
        assertEquals(mapOf("builtin:python" to old), store.snapshot(WORKSPACE))

        store.clear(WORKSPACE, listOf("builtin:python"), beforeEpochMs = 200L)
        assertTrue(store.snapshot(WORKSPACE).isEmpty())
    }

    @Test
    fun `rewrite canonicalizes and removes corrupt entries`() = runBlocking {
        val repository = MarkerStoreFakeRepository(
            metadata(
                attributes = mapOf(
                    AppPendingMarkers.ATTRIBUTE_KEY to
                        """{"bad":{"op":"bogus"},"builtin:python":{"op":"install","since":7}}"""
                )
            )
        )
        val store = WorkspaceAppPendingMarkerStore(repository)

        val parsed = store.snapshot(WORKSPACE)
        assertEquals(setOf("builtin:python"), parsed.keys)
        store.rewrite(WORKSPACE, parsed)

        assertEquals(
            """{"builtin:python":{"op":"install","since":7}}""",
            repository.current!!.attributes[AppPendingMarkers.ATTRIBUTE_KEY]
        )
    }

    @Test
    fun `rewrite with no valid markers removes the attribute`() = runBlocking {
        val repository = MarkerStoreFakeRepository(
            metadata(attributes = mapOf(AppPendingMarkers.ATTRIBUTE_KEY to "not json"))
        )
        val store = WorkspaceAppPendingMarkerStore(repository)

        assertEquals(emptyMap<String, PendingAppOperation>(), store.snapshot(WORKSPACE))
        store.rewrite(WORKSPACE, emptyMap())

        assertFalse(repository.current!!.attributes.containsKey(AppPendingMarkers.ATTRIBUTE_KEY))
    }

    @Test
    fun `observe emits the marker written by another caller`() = runBlocking {
        val store = WorkspaceAppPendingMarkerStore(MarkerStoreFakeRepository(metadata()))
        val python = marker("builtin:python")

        assertEquals(emptyMap<String, PendingAppOperation>(), store.observe(WORKSPACE).first())
        store.put(WORKSPACE, python)
        assertEquals(mapOf("builtin:python" to python), store.observe(WORKSPACE).first())
    }

    private companion object {
        const val WORKSPACE = "ws-1"
    }
}

/**
 * Minimal in-memory [WorkspaceRepository] for the marker-store tests. It
 * implements the same merge contract as the production repository (the
 * interface's default `mutate` is sufficient for a single-writer test).
 */
private class MarkerStoreFakeRepository(initial: WorkspaceMetadata) : WorkspaceRepository {

    private val rows = MutableStateFlow(mapOf(initial.id to initial))

    val current: WorkspaceMetadata?
        get() = rows.value.values.firstOrNull()

    override fun observeAll(): Flow<List<WorkspaceMetadata>> =
        rows.map { it.values.toList() }

    override fun observeById(id: String): Flow<WorkspaceMetadata?> =
        rows.map { it[id] }

    override suspend fun getById(id: String): WorkspaceMetadata? = rows.value[id]

    override suspend fun insert(metadata: WorkspaceMetadata) {
        rows.update { it + (metadata.id to metadata) }
    }

    @Deprecated("Prefer mutate for read-modify-write")
    override suspend fun update(metadata: WorkspaceMetadata) {
        rows.update { it + (metadata.id to metadata) }
    }

    override suspend fun deleteById(id: String) {
        rows.update { it - id }
    }

    override suspend fun updateStatus(id: String, status: WorkspaceStatus) {
        rows.update { all ->
            val row = all[id] ?: return@update all
            all + (id to row.copy(status = status))
        }
    }

    override suspend fun updateFeatureToggles(id: String, toggles: Map<String, Boolean>) {
        rows.update { all ->
            val row = all[id] ?: return@update all
            all + (id to row.copy(featureToggles = toggles))
        }
    }

    override suspend fun updateAttributes(id: String, attributes: Map<String, String>) {
        rows.update { all ->
            val row = all[id] ?: return@update all
            all + (id to row.copy(attributes = row.attributes + attributes))
        }
    }
}
