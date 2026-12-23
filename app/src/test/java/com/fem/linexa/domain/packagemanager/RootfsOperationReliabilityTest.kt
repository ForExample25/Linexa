package com.fem.linexa.domain.packagemanager

import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * deterministic JVM tests for the canonical rootfs identity, the
 * cross-process package lock, the cancellation handle, and the controlled
 * coordinator path. No Android dependency and no guest process: every gate is
 * a [CompletableDeferred], never a sleep.
 */
class RootfsOperationIdentityTest {

    @get:Rule
    val temporary = TemporaryFolder()

    @Test
    fun `symlink aliases resolve to one canonical rootfs`() {
        val workspace = temporary.newFolder("ws")
        val rootfs = File(workspace, "rootfs").apply { mkdirs() }
        val alias = File(workspace, "alias-rootfs")
        Files.createSymbolicLink(alias.toPath(), rootfs.toPath())

        val direct = RootfsOperationIdentity.canonicalRootfs(rootfs.absolutePath)
        val throughAlias = RootfsOperationIdentity.canonicalRootfs(alias.absolutePath)

        assertNotNull(direct)
        assertEquals(direct, throughAlias)
        assertEquals(rootfs.canonicalPath, direct)
    }

    @Test
    fun `missing path and regular file have no identity`() {
        val workspace = temporary.newFolder("ws")
        assertNull(RootfsOperationIdentity.canonicalRootfs(File(workspace, "absent").absolutePath))
        val file = File(workspace, "not-a-rootfs").apply { writeText("x") }
        assertNull(RootfsOperationIdentity.canonicalRootfs(file.absolutePath))
    }

    @Test
    fun `package lock lives beside the rootfs and aliases converge`() {
        val workspace = temporary.newFolder("ws")
        val rootfs = File(workspace, "rootfs").apply { mkdirs() }
        val alias = File(workspace, "alias-rootfs")
        Files.createSymbolicLink(alias.toPath(), rootfs.toPath())

        val canonical = RootfsOperationIdentity.canonicalRootfs(rootfs.absolutePath)!!
        val lock = RootfsOperationIdentity.packageLockFile(canonical)!!
        val aliasLock = RootfsOperationIdentity.packageLockFile(
            RootfsOperationIdentity.canonicalRootfs(alias.absolutePath)!!
        )!!

        assertEquals(lock, aliasLock)
        assertEquals(File(File(workspace, ".linexa"), "package.lock"), lock)
        assertFalse(
            "the lock must never live inside the guest-visible rootfs",
            lock.canonicalPath.startsWith(canonical + File.separator)
        )
    }
}

class RootfsPackageLockTest {

    @get:Rule
    val temporary = TemporaryFolder()

    private fun lockFile(): File = File(temporary.newFolder("locks"), "package.lock")

    @Test
    fun `second holder cannot acquire while the first holds`() {
        val file = lockFile()
        val first = RootfsPackageLock(file)
        val second = RootfsPackageLock(file)
        try {
            assertTrue(first.tryAcquire())
            assertFalse(second.tryAcquire())
            first.close()
            assertTrue(second.tryAcquire())
        } finally {
            first.close()
            second.close()
        }
    }

    @Test
    fun `bounded wait times out instead of blocking forever`() {
        val file = lockFile()
        val first = RootfsPackageLock(file)
        val second = RootfsPackageLock(file)
        try {
            assertTrue(first.tryAcquire())
            val started = System.nanoTime()
            val result = second.acquireBounded(timeoutMs = 150, pollMs = 10)
            val elapsedMs = (System.nanoTime() - started) / 1_000_000L
            assertEquals(RootfsPackageLock.AcquireResult.TIMEOUT, result)
            assertTrue("the wait must be bounded, not a spin", elapsedMs >= 100)
        } finally {
            first.close()
            second.close()
        }
    }

    @Test
    fun `cancellation wins over the deadline`() {
        val file = lockFile()
        val first = RootfsPackageLock(file)
        val second = RootfsPackageLock(file)
        try {
            assertTrue(first.tryAcquire())
            assertEquals(
                RootfsPackageLock.AcquireResult.CANCELLED,
                second.acquireBounded(timeoutMs = 60_000, pollMs = 10, isCancelled = { true })
            )
        } finally {
            first.close()
            second.close()
        }
    }

    @Test
    fun `a stale file without a live lock is acquirable`() {
        val file = lockFile()
        file.parentFile?.mkdirs()
        file.writeText("operationId=dead\nrootfs=/gone\n")
        val lock = RootfsPackageLock(file)
        try {
            assertTrue("correctness comes from the OS lock, not stale bytes", lock.tryAcquire())
        } finally {
            lock.close()
        }
    }

    @Test
    fun `owner metadata is diagnostics and is cleared on close`() {
        val file = lockFile()
        val lock = RootfsPackageLock(file)
        try {
            assertTrue(lock.tryAcquire())
            lock.writeOwner("operationId=op-1\nworkspaceId=ws-1\n")
            assertTrue(file.readText().contains("operationId=op-1"))
        } finally {
            lock.close()
        }
        assertEquals("", file.readText())
    }
}

class PackageOperationControlTest {

    @Test
    fun `wait policy gives a finished process precedence over a late cancel`() {
        assertEquals(
            ProcessWaitPolicy.Decision.EXITED,
            ProcessWaitPolicy.decide(exited = true, cancelRequested = true, remainingNanos = 5)
        )
        assertEquals(
            ProcessWaitPolicy.Decision.EXITED,
            ProcessWaitPolicy.decide(exited = true, cancelRequested = false, remainingNanos = 0)
        )
    }

    @Test
    fun `wait policy cancels before the timeout expires`() {
        assertEquals(
            ProcessWaitPolicy.Decision.CANCEL,
            ProcessWaitPolicy.decide(exited = false, cancelRequested = true, remainingNanos = 0)
        )
        assertEquals(
            ProcessWaitPolicy.Decision.CANCEL,
            ProcessWaitPolicy.decide(exited = false, cancelRequested = true, remainingNanos = 10_000)
        )
    }

    @Test
    fun `wait policy times out only a live, uncancelled process`() {
        assertEquals(
            ProcessWaitPolicy.Decision.TIMEOUT,
            ProcessWaitPolicy.decide(exited = false, cancelRequested = false, remainingNanos = 0)
        )
        assertEquals(
            ProcessWaitPolicy.Decision.WAIT,
            ProcessWaitPolicy.decide(exited = false, cancelRequested = false, remainingNanos = 1)
        )
    }

    @Test
    fun `state machine advances waiting to running`() {
        val control = PackageOperationControl("op-1", "ws", "apt-get update")
        assertEquals(PackageOperationState.WAITING, control.state.value)
        assertTrue(control.state.value.isActive)

        control.markAcquiringLock()
        assertEquals(PackageOperationState.ACQUIRING_LOCK, control.state.value)
        control.markRunning()
        assertEquals(PackageOperationState.RUNNING, control.state.value)
        assertFalse(control.isCancelRequested)
    }

    @Test
    fun `cancel before start keeps the operation out of RUNNING`() {
        val control = PackageOperationControl("op-1", "ws", "apt-get update")
        assertTrue(control.requestCancel())
        assertEquals(PackageOperationState.CANCELLING, control.state.value)
        assertTrue(control.isCancelRequested)

        control.markRunning()
        assertEquals(
            "a cancel that arrived first must not be overwritten by RUNNING",
            PackageOperationState.CANCELLING,
            control.state.value
        )
    }

    @Test
    fun `finish is recorded exactly once`() {
        val control = PackageOperationControl("op-1", "ws", "apt-get update")
        control.markRunning()
        assertTrue(control.finish(PackageOperationOutcome.CANCELLED))
        assertEquals(PackageOperationState.CANCELLED, control.state.value)
        assertEquals(PackageOperationOutcome.CANCELLED, control.outcome)

        assertFalse("a late success must not overwrite a cancel", control.finish(PackageOperationOutcome.COMPLETED))
        assertEquals(PackageOperationOutcome.CANCELLED, control.outcome)
        assertEquals(PackageOperationState.CANCELLED, control.state.value)
    }

    @Test
    fun `cancel after a terminal outcome is refused`() {
        val control = PackageOperationControl("op-1", "ws", "apt-get update")
        control.finish(PackageOperationOutcome.COMPLETED)
        assertFalse(control.requestCancel())
        assertFalse(control.isCancelRequested)
    }
}

class PackageOperationCoordinatorControlledTest {

    @get:Rule
    val temporary = TemporaryFolder()

    private fun newCoordinator(): PackageOperationCoordinator = PackageOperationCoordinator().apply {
        waitPollMs = 5
        packageLockWaitMs = 150
        packageLockPollMs = 10
    }

    @Test
    fun `aliases of one canonical rootfs serialize even across workspace ids`() = runBlocking {
        val coordinator = newCoordinator()
        val scope = "/canonical/rootfs"
        val order = java.util.Collections.synchronizedList(mutableListOf<String>())
        val firstStarted = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        withTimeout(15_000) {
            val first = launch(Dispatchers.Default) {
                coordinator.runExclusiveControlled("ws-a", scope, "op-a", "apt-get update", null) {
                    order += "first-start"
                    firstStarted.complete(Unit)
                    releaseFirst.await()
                    order += "first-end"
                }
            }
            firstStarted.await()
            val second = launch(Dispatchers.Default) {
                coordinator.runExclusiveControlled("ws-b", scope, "op-b", "apt-get upgrade", null) {
                    order += "second-start"
                }
            }
            var waited = 0L
            while (coordinator.currentOf(scope).waiting == 0 && waited < 10_000) {
                Thread.sleep(5)
                waited += 5
            }
            assertFalse(order.contains("second-start"))
            releaseFirst.complete(Unit)
            first.join()
            second.join()
        }
        assertTrue(order.indexOf("second-start") > order.indexOf("first-end"))
    }

    @Test
    fun `independent canonical rootfs scopes never block each other`() = runBlocking {
        val coordinator = newCoordinator()
        val releaseA = CompletableDeferred<Unit>()
        val bRan = CompletableDeferred<Unit>()
        withTimeout(15_000) {
            val a = launch(Dispatchers.Default) {
                coordinator.runExclusiveControlled("ws-a", "/rootfs-a", "op-a", "apt-get update", null) {
                    releaseA.await()
                }
            }
            val b = launch(Dispatchers.Default) {
                coordinator.runExclusiveControlled("ws-b", "/rootfs-b", "op-b", "apt-get update", null) {
                    bRan.complete(Unit)
                }
            }
            bRan.await()
            releaseA.complete(Unit)
            a.join()
            b.join()
        }
    }

    @Test
    fun `a cancel registered before the runtime is reached never runs the block`() = runBlocking {
        val coordinator = newCoordinator()
        val control = coordinator.registerPending("op-early", "ws", "apt-get install -y curl")
        assertTrue(coordinator.cancelOperation("op-early"))

        var ran = false
        val result = coordinator.runExclusiveControlled(
            "ws",
            "/canonical/rootfs",
            "op-early",
            "apt-get install -y curl",
            null
        ) {
            ran = true
        }
        assertTrue(result is PackageOperationCoordinator.ControlledResult.Cancelled)
        assertFalse(ran)
        assertEquals(PackageOperationState.CANCELLED, control.state.value)
    }

    @Test
    fun `cancelling a waiter removes it without starting it`() = runBlocking {
        val coordinator = newCoordinator()
        val scope = "/canonical/rootfs"
        val ownerStarted = CompletableDeferred<Unit>()
        val releaseOwner = CompletableDeferred<Unit>()
        withTimeout(15_000) {
            val owner = launch(Dispatchers.Default) {
                coordinator.runExclusiveControlled("ws", scope, "op-owner", "apt-get update", null) {
                    ownerStarted.complete(Unit)
                    releaseOwner.await()
                }
            }
            ownerStarted.await()
            val control = coordinator.registerPending("op-waiter", "ws", "apt-get install -y curl")
            val waiter = launch(Dispatchers.Default) {
                coordinator.runExclusiveControlled(
                    "ws",
                    scope,
                    "op-waiter",
                    "apt-get install -y curl",
                    null
                ) { error("cancelled waiter must never run") }
            }
            var waited = 0L
            while (coordinator.currentOf(scope).waiting == 0 && waited < 10_000) {
                Thread.sleep(5)
                waited += 5
            }
            assertTrue(coordinator.cancelOperation("op-waiter"))
            waiter.join()
            assertEquals(PackageOperationState.CANCELLED, control.state.value)
            assertEquals(0, coordinator.currentOf(scope).waiting)
            releaseOwner.complete(Unit)
            owner.join()
        }
    }

    @Test
    fun `one operation id cannot be reused against a different rootfs while active`() = runBlocking {
        val coordinator = newCoordinator()
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        withTimeout(15_000) {
            val first = launch(Dispatchers.Default) {
                coordinator.runExclusiveControlled("ws-a", "/rootfs-a", "op-1", "apt-get update", null) {
                    started.complete(Unit)
                    release.await()
                }
            }
            started.await()
            val second = coordinator.runExclusiveControlled(
                "ws-b",
                "/rootfs-b",
                "op-1",
                "apt-get update",
                null
            ) { error("a rejected duplicate must not run") }
            assertTrue(second is PackageOperationCoordinator.ControlledResult.Rejected)
            release.complete(Unit)
            first.join()
        }
    }

    @Test
    fun `cross-process lock contention fails boundedly and never runs the command`() = runBlocking {
        val coordinator = newCoordinator()
        val lockFile = File(temporary.newFolder("locks"), "package.lock")
        val holder = RootfsPackageLock(lockFile)
        try {
            assertTrue(holder.tryAcquire())
            var ran = false
            val result = coordinator.runExclusiveControlled(
                "ws",
                "/canonical/rootfs",
                "op-locked",
                "apt-get install -y curl",
                lockFile
            ) {
                ran = true
            }
            assertTrue(result is PackageOperationCoordinator.ControlledResult.LockFailed)
            assertFalse(ran)
            assertTrue("the failed operation must not steal or release the holder's lock", holder.isHeld)
        } finally {
            holder.close()
        }
        // The failed operation left no lock behind.
        val after = RootfsPackageLock(lockFile)
        try {
            assertTrue(after.tryAcquire())
        } finally {
            after.close()
        }
    }

    @Test
    fun `the rootfs lock is released when the block throws`() = runBlocking {
        val coordinator = newCoordinator()
        val lockFile = File(temporary.newFolder("locks"), "package.lock")
        val result = coordinator.runExclusiveControlled(
            "ws",
            "/canonical/rootfs",
            "op-throw",
            "apt-get update",
            lockFile
        ) {
            throw IllegalStateException("boom")
        }
        assertTrue(result is PackageOperationCoordinator.ControlledResult.Failed)
        val after = RootfsPackageLock(lockFile)
        try {
            assertTrue(after.tryAcquire())
        } finally {
            after.close()
        }
    }

    @Test
    fun `the completed control cannot be finished twice`() = runBlocking {
        val coordinator = newCoordinator()
        val result = coordinator.runExclusiveControlled(
            "ws",
            "/canonical/rootfs",
            "op-1",
            "apt-get update",
            null
        ) { }
        assertTrue(result is PackageOperationCoordinator.ControlledResult.Completed)
        val control = (result as PackageOperationCoordinator.ControlledResult.Completed).control
        assertEquals(PackageOperationState.COMPLETED, control.state.value)
        assertFalse(control.finish(PackageOperationOutcome.FAILED))
        assertEquals(PackageOperationState.COMPLETED, control.state.value)
    }
}
