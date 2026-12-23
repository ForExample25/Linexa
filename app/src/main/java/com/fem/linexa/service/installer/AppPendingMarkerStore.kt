package com.fem.linexa.service.installer

import com.fem.linexa.domain.workspace.WorkspaceRepository
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

/**
 * narrow port over the durable `app.pending` attribute.
 *
 * Keeping this behind an interface (instead of injecting
 * [WorkspaceRepository] into the coordinator) does two things:
 *
 *  - the coordinator stays testable with an in-memory fake instead of a Room
 *    repository;
 *  - every read-modify-write goes through one place, so concurrent jobs for
 *    different apps cannot drop each other's markers.
 *
 * All methods are fail-open: a workspace row that no longer exists is a no-op,
 * and the caller never treats marker persistence as a reason to abort the
 * package operation itself.
 */
interface AppPendingMarkerStore {

    /** The current markers for [workspaceId], re-emitted on every row change. */
    fun observe(workspaceId: String): Flow<Map<String, PendingAppOperation>>

    /** One-shot read of the current markers. */
    suspend fun snapshot(workspaceId: String): Map<String, PendingAppOperation>

    /** Adds/overwrites one app's marker; other apps' markers are preserved. */
    suspend fun put(workspaceId: String, marker: PendingAppOperation)

    /**
     * Removes the markers for [appIds]. When [beforeEpochMs] is non-null only
     * markers written at or before that instant are removed (see
     * [AppPendingMarkers.withoutAppsBefore]).
     */
    suspend fun clear(
        workspaceId: String,
        appIds: Collection<String>,
        beforeEpochMs: Long? = null
    )

    /**
     * Rewrites the attribute to the canonical form of [markers]. Used by
     * startup reconciliation to drop corrupt/unknown entries and to remove
     * the key entirely when nothing valid remains.
     */
    suspend fun rewrite(workspaceId: String, markers: Map<String, PendingAppOperation>)
}

/**
 * Room-backed implementation. Every mutation is a single
 * [WorkspaceRepository.mutate] transform, which the production repository
 * executes under its row mutex; two jobs finishing at once therefore merge
 * their removals instead of overwriting one another.
 *
 * `app.pending` is not a secret key, so the repository's secret codec passes
 * it through untouched (only the VNC password is protected).
 */
@Singleton
class WorkspaceAppPendingMarkerStore @Inject constructor(
    private val repository: WorkspaceRepository
) : AppPendingMarkerStore {

    override fun observe(workspaceId: String): Flow<Map<String, PendingAppOperation>> =
        repository.observeById(workspaceId)
            .map { row -> AppPendingMarkers.parse(rawOf(row?.attributes)) }
            .distinctUntilChanged()

    override suspend fun snapshot(workspaceId: String): Map<String, PendingAppOperation> =
        AppPendingMarkers.parse(rawOf(repository.getById(workspaceId)?.attributes))

    override suspend fun put(workspaceId: String, marker: PendingAppOperation) {
        repository.mutate(workspaceId) { row ->
            row.copy(
                attributes = row.attributes + (
                    AppPendingMarkers.ATTRIBUTE_KEY to
                        AppPendingMarkers.withMarker(rawOf(row.attributes), marker)
                    )
            )
        }
    }

    override suspend fun clear(
        workspaceId: String,
        appIds: Collection<String>,
        beforeEpochMs: Long?
    ) {
        if (appIds.isEmpty()) return
        repository.mutate(workspaceId) { row ->
            val raw = rawOf(row.attributes) ?: return@mutate row
            val remaining = if (beforeEpochMs == null) {
                AppPendingMarkers.withoutApps(raw, appIds)
            } else {
                AppPendingMarkers.withoutAppsBefore(raw, appIds, beforeEpochMs)
            }
            row.copy(attributes = withRaw(row.attributes, remaining))
        }
    }

    override suspend fun rewrite(
        workspaceId: String,
        markers: Map<String, PendingAppOperation>
    ) {
        repository.mutate(workspaceId) { row ->
            val raw = if (markers.isEmpty()) null else AppPendingMarkers.encode(markers)
            row.copy(attributes = withRaw(row.attributes, raw))
        }
    }

    private fun rawOf(attributes: Map<String, String>?): String? =
        attributes?.get(AppPendingMarkers.ATTRIBUTE_KEY)

    private fun withRaw(
        attributes: Map<String, String>,
        raw: String?
    ): Map<String, String> =
        if (raw == null) {
            attributes - AppPendingMarkers.ATTRIBUTE_KEY
        } else {
            attributes + (AppPendingMarkers.ATTRIBUTE_KEY to raw)
        }
}
