package com.fem.linexa.domain.process

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * JVM contract tests for the process-wide operation registry.
 *
 * These pin the properties the UI and every owner rely on: one RootFS owner,
 * rejected (not queued) conflicts, token-checked writes/releases, paused
 * operations retaining their reservation, and bounded history.
 */
class OperationRegistryTest {

    private lateinit var registry: OperationRegistry
    private var now = 1_000L

    @Before
    fun setUp() {
        registry = OperationRegistry()
        registry.clock = { now }
    }

    private fun spec(
        id: String = "op-1",
        token: String = "token-1",
        slot: String? = OperationRegistry.ROOTFS_SLOT,
        cancellable: Boolean = true,
        type: OperationRegistry.Type = OperationRegistry.Type.ROOTFS_DOWNLOAD
    ) = OperationRegistry.OperationSpec(
        id = id,
        ownerToken = token,
        type = type,
        policy = OperationRegistry.Policy.FOREGROUND_ONLY,
        title = "Debian 13",
        workspaceId = "ws-1",
        slot = slot,
        cancellable = cancellable
    )

    @Test
    fun secondRootFsRequestIsRejectedAndTheFirstStaysOwner() {
        val first = registry.claim(spec())
        assertTrue(first is OperationRegistry.Claim.Acquired)

        val second = registry.claim(spec(id = "op-2", token = "token-2"))
        assertTrue(second is OperationRegistry.Claim.Busy)
        assertEquals("op-1", (second as OperationRegistry.Claim.Busy).active.id)

        assertEquals(
            "a rejected request must not create a queued operation",
            1,
            registry.active.value.size
        )
        assertNotNull(registry.snapshot("op-1"))
        assertNull(registry.snapshot("op-2"))
    }

    @Test
    fun sameIdAndTokenIsAttachNotANewReservation() {
        registry.claim(spec())
        val again = registry.claim(spec())
        assertTrue(again is OperationRegistry.Claim.Existing)
        assertEquals(1, registry.active.value.size)
    }

    @Test
    fun onlyTheOwnerCanUpdateFinishOrRelease() {
        registry.claim(spec())
        assertFalse(
            registry.update("op-1", "stale-token") { it.copy(progress = 0.9f) }
        )
        assertFalse(
            registry.finish("op-1", "stale-token", OperationRegistry.State.CANCELLED) != null
        )
        assertNotNull("the real owner must still hold the operation", registry.snapshot("op-1"))

        assertTrue(registry.update("op-1", "token-1") { it.copy(progress = 0.4f) })
        assertEquals(0.4f, registry.snapshot("op-1")!!.progress)
        assertNotNull(registry.finish("op-1", "token-1", OperationRegistry.State.COMPLETED))
        assertNull(registry.snapshot("op-1"))
        assertEquals(1, registry.history.value.size)
    }

    @Test
    fun oneOperationCannotReleaseAnotherOperationsSlot() {
        registry.claim(spec())
        // A foreign operation id/token pair has no reservation.
        assertNull(registry.finish("op-2", "token-2", OperationRegistry.State.CANCELLED))
        assertEquals("op-1", registry.activeForSlot(OperationRegistry.ROOTFS_SLOT)?.id)
    }

    @Test
    fun pausedOperationKeepsTheReservationAndCanResume() {
        registry.claim(spec())
        registry.publish(
            id = "op-1",
            ownerToken = "token-1",
            state = OperationRegistry.State.PAUSED,
            currentActivity = "Paused"
        )
        assertEquals(OperationRegistry.State.PAUSED, registry.snapshot("op-1")!!.state)
        assertTrue(
            "a paused download must still block a second RootFS workflow",
            registry.claim(spec(id = "op-2", token = "token-2")) is OperationRegistry.Claim.Busy
        )

        registry.publish(
            id = "op-1",
            ownerToken = "token-1",
            state = OperationRegistry.State.RUNNING
        )
        assertEquals(OperationRegistry.State.RUNNING, registry.snapshot("op-1")!!.state)
        assertEquals("op-1", registry.activeForSlot(OperationRegistry.ROOTFS_SLOT)?.id)
    }

    @Test
    fun cancelHandlerRunsOnlyForAttachedOwnerAndRespectsCaps() {
        registry.claim(spec())
        val calls = AtomicInteger()
        registry.registerCancelHandler("op-1", "token-1") {
            calls.incrementAndGet()
            true
        }
        assertFalse("a foreign id cannot trigger the handler", registry.requestCancel("op-2"))
        assertTrue(registry.requestCancel("op-1"))
        assertEquals(1, calls.get())

        registry.publish(
            id = "op-1",
            ownerToken = "token-1",
            cancellable = false
        )
        assertFalse("a non-cancellable critical section must refuse", registry.requestCancel("op-1"))
        assertEquals(1, calls.get())
    }

    @Test
    fun historyIsBoundedNewestFirst() {
        repeat(OperationRegistry.HISTORY_LIMIT + 5) { index ->
            val id = "op-$index"
            registry.claim(spec(id = id, token = "token-$index"))
            registry.finish(id, "token-$index", OperationRegistry.State.COMPLETED)
        }
        assertEquals(OperationRegistry.HISTORY_LIMIT, registry.history.value.size)
        assertEquals(
            "the most recent operation must be first",
            "op-${OperationRegistry.HISTORY_LIMIT + 4}",
            registry.history.value.first().id
        )
    }

    @Test
    fun concurrentClaimsHaveExactlyOneWinner() {
        val pool = Executors.newFixedThreadPool(8)
        val start = CountDownLatch(1)
        val winners = AtomicInteger()
        val tasks = (0 until 8).map { index ->
            pool.submit {
                start.await()
                val result = registry.claim(
                    spec(id = "op-$index", token = "token-$index")
                )
                if (result is OperationRegistry.Claim.Acquired) winners.incrementAndGet()
            }
        }
        start.countDown()
        tasks.forEach { it.get(5, TimeUnit.SECONDS) }
        pool.shutdown()
        assertEquals("only one concurrent RootFS claim may win", 1, winners.get())
        assertEquals(1, registry.active.value.size)
    }

    @Test
    fun outputTailIsBounded() {
        registry.claim(spec())
        val huge = "x".repeat(OperationRegistry.MAX_OUTPUT_CHARS + 500)
        registry.publish(id = "op-1", ownerToken = "token-1", outputTail = huge)
        assertEquals(
            OperationRegistry.MAX_OUTPUT_CHARS,
            registry.snapshot("op-1")!!.outputTail.length
        )
    }

    @Test
    fun terminalStateIsNeverAcceptedAsRunningAgain() {
        registry.claim(spec())
        registry.finish("op-1", "token-1", OperationRegistry.State.COMPLETED)
        assertFalse(registry.update("op-1", "token-1") { it.copy(progress = 0.1f) })
        assertNull(registry.snapshot("op-1"))
    }

    // ---------------------------------------------------------------------
    // R2 hardening: maintenance claims (startup recovery) reserve the same
    // RootFS slot as user operations but never appear in active/history.
    // ---------------------------------------------------------------------

    private fun maintenanceSpec(
        id: String = "rootfs-recovery-1",
        token: String = "recovery-token"
    ) = OperationRegistry.OperationSpec(
        id = id,
        ownerToken = token,
        type = OperationRegistry.Type.ROOTFS_INSTALL,
        policy = OperationRegistry.Policy.NON_CANCELLABLE_CRITICAL,
        title = "Recovery",
        workspaceId = "ws-1",
        slot = OperationRegistry.ROOTFS_SLOT,
        phase = OperationRegistry.Phase.VERIFYING,
        cancellable = false
    )

    @Test
    fun maintenanceClaimOwnsTheSlotWithoutBeingPublished() {
        val claim = registry.claimMaintenance(maintenanceSpec())

        assertTrue(claim is OperationRegistry.Claim.Acquired)
        assertEquals("rootfs-recovery-1", registry.activeForSlot(OperationRegistry.ROOTFS_SLOT)?.id)
        assertEquals("startup recovery must not appear in the Activity feed", 0, registry.active.value.size)
        assertEquals("startup recovery must not leave history", 0, registry.history.value.size)

        assertTrue(registry.releaseMaintenance("rootfs-recovery-1", "recovery-token"))
        assertNull(registry.activeForSlot(OperationRegistry.ROOTFS_SLOT))
        assertNull(registry.snapshot("rootfs-recovery-1"))
        assertEquals(0, registry.active.value.size)
        assertEquals(0, registry.history.value.size)
    }

    @Test
    fun anInstallIsRejectedWhileMaintenanceOwnsTheSlot() {
        registry.claimMaintenance(maintenanceSpec())

        val rejected = registry.claim(spec())

        assertTrue(rejected is OperationRegistry.Claim.Busy)
        assertEquals(
            "the busy card must name the recovery reservation",
            "rootfs-recovery-1",
            (rejected as OperationRegistry.Claim.Busy).active.id
        )
        assertEquals(0, registry.active.value.size)
        assertNull(registry.snapshot("op-1"))
    }

    @Test
    fun maintenanceCannotTakeASlotAnInstallOwns() {
        registry.claim(spec())

        val rejected = registry.claimMaintenance(maintenanceSpec())

        assertTrue(rejected is OperationRegistry.Claim.Busy)
        assertEquals("op-1", (rejected as OperationRegistry.Claim.Busy).active.id)
        assertEquals("op-1", registry.activeForSlot(OperationRegistry.ROOTFS_SLOT)?.id)
        assertNull(registry.snapshot("rootfs-recovery-1"))
        assertEquals("the real install stays published", 1, registry.active.value.size)
    }

    @Test
    fun releaseMaintenanceIsOwnerCheckedAndIdempotent() {
        registry.claimMaintenance(maintenanceSpec())

        assertFalse(
            "a foreign token must not release the recovery reservation",
            registry.releaseMaintenance("rootfs-recovery-1", "stale-token")
        )
        assertNotNull(registry.snapshot("rootfs-recovery-1"))
        assertEquals("rootfs-recovery-1", registry.activeForSlot(OperationRegistry.ROOTFS_SLOT)?.id)

        assertTrue(registry.releaseMaintenance("rootfs-recovery-1", "recovery-token"))
        assertFalse("a second release is a no-op", registry.releaseMaintenance("rootfs-recovery-1", "recovery-token"))
        assertNull(registry.activeForSlot(OperationRegistry.ROOTFS_SLOT))
        assertEquals(0, registry.history.value.size)
    }

    @Test
    fun maintenanceClaimRequiresASlot() {
        assertThrows(IllegalArgumentException::class.java) {
            registry.claimMaintenance(maintenanceSpec().copy(slot = null))
        }
        assertTrue(registry.active.value.isEmpty())
        assertTrue(registry.history.value.isEmpty())
    }

    @Test
    fun concurrentMaintenanceAndInstallClaimsHaveExactlyOneWinner() {
        val pool = Executors.newFixedThreadPool(8)
        val start = CountDownLatch(1)
        val winners = java.util.Collections.synchronizedList(mutableListOf<String>())
        val tasks = (0 until 8).map { index ->
            pool.submit {
                start.await()
                val claim = if (index % 2 == 0) {
                    registry.claimMaintenance(
                        maintenanceSpec(id = "recovery-$index", token = "recovery-token-$index")
                    )
                } else {
                    registry.claim(spec(id = "install-$index", token = "install-token-$index"))
                }
                if (claim is OperationRegistry.Claim.Acquired) winners += claim.operation.id
            }
        }
        start.countDown()
        tasks.forEach { it.get(5, TimeUnit.SECONDS) }
        pool.shutdown()

        assertEquals("exactly one RootFS claimant may win", 1, winners.size)
        val winner = winners.single()
        assertTrue(
            "the loser must not be published",
            registry.active.value.size <= 1
        )
        if (winner.startsWith("recovery-")) {
            assertEquals(0, registry.active.value.size)
            assertTrue(registry.releaseMaintenance(winner, "recovery-token-${winner.removePrefix("recovery-")}"))
        } else {
            assertNotNull(registry.finish(winner, "install-token-${winner.removePrefix("install-")}", OperationRegistry.State.COMPLETED))
        }
        assertTrue(
            "the slot must be reusable after the winner releases it",
            registry.claim(spec(id = "after", token = "after-token")) is OperationRegistry.Claim.Acquired
        )
    }
}
