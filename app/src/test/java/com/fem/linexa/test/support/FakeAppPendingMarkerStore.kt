package com.fem.linexa.test.support

import com.fem.linexa.service.installer.AppPendingMarkerStore
import com.fem.linexa.service.installer.PendingAppOperation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update

/**
 *  test double for [AppPendingMarkerStore].
 *
 * Mirrors the production merge semantics (put preserves other apps, clear
 * removes only the named apps and drops the key when empty) without Room or
 * Android. [puts] and [clears] record the calls so lifecycle tests can assert
 * that the coordinator writes before the guest command and clears on every
 * terminal path.
 */
class FakeAppPendingMarkerStore : AppPendingMarkerStore {

    private val state =
        MutableStateFlow<Map<String, Map<String, PendingAppOperation>>>(emptyMap())

    val puts = mutableListOf<Pair<String, PendingAppOperation>>()
    val clears = mutableListOf<Triple<String, Collection<String>, Long?>>()

    fun seed(workspaceId: String, markers: Map<String, PendingAppOperation>) {
        state.update { it + (workspaceId to markers) }
    }

    fun markers(workspaceId: String): Map<String, PendingAppOperation> =
        state.value[workspaceId].orEmpty()

    override fun observe(workspaceId: String): Flow<Map<String, PendingAppOperation>> =
        state.map { it[workspaceId].orEmpty() }.distinctUntilChanged()

    override suspend fun snapshot(workspaceId: String): Map<String, PendingAppOperation> =
        markers(workspaceId)

    override suspend fun put(workspaceId: String, marker: PendingAppOperation) {
        puts += workspaceId to marker
        state.update { all ->
            all + (workspaceId to (all[workspaceId].orEmpty() + (marker.appId to marker)))
        }
    }

    override suspend fun clear(
        workspaceId: String,
        appIds: Collection<String>,
        beforeEpochMs: Long?
    ) {
        clears += Triple(workspaceId, appIds.toList(), beforeEpochMs)
        val ids = appIds.toSet()
        state.update { all ->
            val remaining = all[workspaceId].orEmpty().filterNot { (appId, marker) ->
                appId in ids && (beforeEpochMs == null || marker.sinceEpochMs <= beforeEpochMs)
            }
            if (remaining.isEmpty()) all - workspaceId else all + (workspaceId to remaining)
        }
    }

    override suspend fun rewrite(
        workspaceId: String,
        markers: Map<String, PendingAppOperation>
    ) {
        state.update { all ->
            if (markers.isEmpty()) all - workspaceId else all + (workspaceId to markers)
        }
    }
}
