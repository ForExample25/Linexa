package com.fem.linexa.domain.workspace.grants

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GrantOperationGuardTest {

    @Test
    fun aTokenFromTheCurrentGenerationCanCommit() {
        val guard = GrantOperationGuard("workspace", "grant")
        val token = guard.begin()

        assertTrue(guard.canCommit(token))
        assertEquals(0L, guard.currentGeneration())
        assertNull(guard.blockReason())
    }

    @Test
    fun revocationInvalidatesStaleTokensAndBlocksNewOperations() {
        val guard = GrantOperationGuard("workspace", "grant")
        val stale = guard.begin()

        val revocation = guard.revoke()

        assertEquals(1L, revocation.generation)
        assertFalse(revocation.alreadyBlocked)
        assertFalse(guard.canCommit(stale))
        assertNull(guard.begin())
        assertEquals(GrantBlockReason.REVOKED, guard.blockReason())

        val second = guard.revoke()
        assertTrue(second.alreadyBlocked)
        assertEquals(1L, second.generation)
    }

    @Test
    fun quarantineAndRemovalUseTheSameGenerationGate() {
        val guard = GrantOperationGuard("workspace", "grant")
        val stale = guard.begin()

        guard.block(GrantBlockReason.QUARANTINED)

        assertFalse(guard.canCommit(stale))
        assertNull(guard.begin())
        assertEquals(GrantBlockReason.QUARANTINED, guard.blockReason())

        val remove = guard.block(GrantBlockReason.REMOVED)
        assertTrue(remove.alreadyBlocked)
        assertEquals(1L, remove.generation)
    }

    @Test
    fun aTokenCannotBeReusedAcrossGrantsOrWorkspaces() {
        val first = GrantOperationGuard("workspace-a", "grant-a")
        val second = GrantOperationGuard("workspace-b", "grant-b")
        val firstToken = first.begin()
        val secondToken = second.begin()

        assertFalse(first.canCommit(secondToken))
        assertFalse(second.canCommit(firstToken))
        assertFalse(first.canCommit(firstToken?.copy(workspaceId = "workspace-b")))
        assertFalse(first.canCommit(firstToken?.copy(generation = 99)))
    }

    @Test
    fun onlyActiveAndDegradedGrantsAreExposedAtLaunch() {
        val grants = GrantState.entries.mapIndexed { index, state ->
            GrantFixtures.grant(documentId = "primary:$index", state = state)
        }

        val exposed = GrantExposurePolicy.launchable(grants)

        assertEquals(listOf(GrantState.ACTIVE, GrantState.DEGRADED), exposed.map { it.state })
        assertTrue(GrantExposurePolicy.isExposed(exposed.first()))
        assertFalse(GrantExposurePolicy.isExposed(exposed.first(), setOf(exposed.first().id)))
    }

    @Test
    fun blockedRuntimeIdIsExcludedBeforeThePersistedStateCatchesUp() {
        val active = GrantFixtures.grant(state = GrantState.ACTIVE)
        val degraded = GrantFixtures.grant(state = GrantState.DEGRADED)

        val launchable = GrantExposurePolicy.launchable(
            listOf(active, degraded),
            blockedGrantIds = setOf(active.id)
        )

        assertEquals(listOf(degraded), launchable)
    }
}
