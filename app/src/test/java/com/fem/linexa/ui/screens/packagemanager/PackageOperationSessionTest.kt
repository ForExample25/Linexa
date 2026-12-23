package com.fem.linexa.ui.screens.packagemanager

import com.fem.linexa.domain.packagemanager.OperationEvent
import com.fem.linexa.domain.packagemanager.PackageOperation
import com.fem.linexa.domain.packagemanager.PackageOperationCoordinator
import com.fem.linexa.domain.process.OperationRegistry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * the process-wide operation session. These tests pin the state
 * projection, the terminal outcomes, cancel/dismiss semantics, and the one
 * property the old ViewModel-owned job lacked: the operation is not owned by
 * the coroutine that launched it.
 */
class PackageOperationSessionTest {

    private fun newSession() = PackageOperationSession(PackageOperationCoordinator(), OperationRegistry())

    @Test
    fun `start publishes WAITING and success records the full output`() = runBlocking {
        val session = newSession()
        val gate = CompletableDeferred<Unit>()
        val id = session.start(
            "ws",
            PackageOperation.INSTALL,
            "curl",
            "install curl"
        ) {
            flow {
                gate.await()
                emit(OperationEvent.Progress("Reading package lists…"))
                emit(OperationEvent.Success("Setting up curl …\nDone"))
            }
        }!!
        assertEquals(OperationStatus.WAITING, session.state.value?.status)

        val completion = async { withTimeout(10_000) { session.completions.first() } }
        gate.complete(Unit)
        val done = withTimeout(10_000) {
            session.state.first { it?.operationId == id && it.status == OperationStatus.SUCCESS }
        }!!
        assertEquals("Setting up curl …\nDone", done.output)
        assertEquals(id, completion.await().operationId)
    }

    @Test
    fun `a failure keeps the native lock holder diagnostic`() = runBlocking {
        val session = newSession()
        val id = session.start("ws", PackageOperation.INSTALL, "curl", "install curl") {
            flow {
                emit(
                    OperationEvent.Failure(
                        "Install failed",
                        "E: Could not get lock /var/lib/dpkg/lock-frontend. " +
                            "It is held by process 1234 (apt)"
                    )
                )
            }
        }!!
        val failed = withTimeout(10_000) {
            session.state.first { it?.operationId == id && it.status == OperationStatus.FAILED }
        }!!
        assertNotNull(failed.lockContention)
        assertEquals("apt", failed.lockContention?.process)
        assertEquals(1234, failed.lockContention?.pid)
    }

    @Test
    fun `cancelled and timed-out events map to distinct terminal states`() = runBlocking {
        val session = newSession()
        val id = session.start("ws", PackageOperation.INSTALL, "curl", "install curl") {
            flow { emit(OperationEvent.TimedOut("partial output")) }
        }!!
        val timedOut = withTimeout(10_000) {
            session.state.first { it?.operationId == id && it.status == OperationStatus.TIMED_OUT }
        }!!
        assertEquals("partial output", timedOut.output)

        val second = session.start("ws", PackageOperation.INSTALL, "curl", "install curl") {
            flow { emit(OperationEvent.Cancelled("stopped")) }
        }!!
        val cancelled = withTimeout(10_000) {
            session.state.first { it?.operationId == second && it.status == OperationStatus.CANCELLED }
        }!!
        assertEquals("stopped", cancelled.output)
    }

    @Test
    fun `cancel moves an active operation through CANCELLING to CANCELLED`() = runBlocking {
        val session = newSession()
        val gate = CompletableDeferred<Unit>()
        val id = session.start("ws", PackageOperation.INSTALL, "curl", "install curl") {
            flow {
                gate.await()
                emit(OperationEvent.Cancelled("cancelled by user"))
            }
        }!!
        withTimeout(10_000) { session.state.first { it?.operationId == id } }
        assertTrue(session.cancel(id))
        assertEquals(OperationStatus.CANCELLING, session.state.value?.status)

        gate.complete(Unit)
        val cancelled = withTimeout(10_000) {
            session.state.first { it?.operationId == id && it.status == OperationStatus.CANCELLED }
        }!!
        assertEquals("cancelled by user", cancelled.output)
    }

    @Test
    fun `a second start is refused while the first is active`() = runBlocking {
        val session = newSession()
        val gate = CompletableDeferred<Unit>()
        val first = session.start("ws", PackageOperation.INSTALL, "curl", "install curl") {
            flow {
                gate.await()
                emit(OperationEvent.Success("done"))
            }
        }!!
        assertNull(
            session.start("ws", PackageOperation.REMOVE, "curl", "remove curl") {
                flow { emit(OperationEvent.Success("should not run")) }
            }
        )
        gate.complete(Unit)
        withTimeout(10_000) {
            session.state.first { it?.operationId == first && it.status == OperationStatus.SUCCESS }
        }
        Unit
    }

    @Test
    fun `independent workspaces keep independent active operations`() = runBlocking {
        val session = newSession()
        val gateA = CompletableDeferred<Unit>()
        val gateB = CompletableDeferred<Unit>()
        val first = session.start("ws-a", PackageOperation.INSTALL, "curl", "install curl") {
            flow {
                gateA.await()
                emit(OperationEvent.Success("a done"))
            }
        }!!
        val second = session.start("ws-b", PackageOperation.INSTALL, "wget", "install wget") {
            flow {
                gateB.await()
                emit(OperationEvent.Success("b done"))
            }
        }!!

        assertTrue(session.stateFor("ws-a").value?.status?.isActive == true)
        assertTrue(session.stateFor("ws-b").value?.status?.isActive == true)

        gateA.complete(Unit)
        withTimeout(10_000) {
            session.stateFor("ws-a").first { it?.operationId == first && it.status == OperationStatus.SUCCESS }
        }
        // A's completion must not clear B's panel or settle B.
        assertTrue(session.stateFor("ws-b").value?.status?.isActive == true)

        gateB.complete(Unit)
        val doneB = withTimeout(10_000) {
            session.stateFor("ws-b").first { it?.operationId == second && it.status == OperationStatus.SUCCESS }
        }!!
        assertEquals("b done", doneB.output)
        assertEquals("a done", session.stateFor("ws-a").value?.output)
    }

    @Test
    fun `an active operation cannot be dismissed but a settled one can`() = runBlocking {
        val session = newSession()
        val gate = CompletableDeferred<Unit>()
        val id = session.start("ws", PackageOperation.INSTALL, "curl", "install curl") {
            flow {
                gate.await()
                emit(OperationEvent.Success("done"))
            }
        }!!
        session.dismiss(id)
        assertNotNull("an active operation must not disappear", session.state.value)

        gate.complete(Unit)
        withTimeout(10_000) {
            session.state.first { it?.operationId == id && it.status == OperationStatus.SUCCESS }
        }
        session.dismiss(id)
        assertNull(session.state.value)
    }

    @Test
    fun `bounded tail helper matches concatenation and truncation semantics`() {
        assertEquals("abc", appendBoundedTail("", "abc", 12_000))
        assertEquals("a\nb", appendBoundedTail("a", "b", 12_000))
        assertEquals("3456", appendBoundedTail("12", "3456", 4))
        assertEquals("\n345", appendBoundedTail("012", "345", 4))
        assertEquals("2\n345", appendBoundedTail("012", "345", 5))
        assertEquals("12\n345", appendBoundedTail("012", "345", 6))
        assertEquals("789", appendBoundedTail("012345", "789", 3))
        assertEquals("", appendBoundedTail("a", "b", 0))
    }

    @Test
    fun `a progress stream keeps only the bounded tail and still succeeds`() = runBlocking {
        val session = newSession()
        val id = session.start("ws", PackageOperation.INSTALL, "curl", "install curl") {
            flow {
                repeat(300) { emit(OperationEvent.Progress("line-$it-${"x".repeat(80)}")) }
                emit(OperationEvent.Success("done"))
            }
        }!!
        val done = withTimeout(10_000) {
            session.state.first { it?.operationId == id && it.status == OperationStatus.SUCCESS }
        }!!
        assertEquals("done", done.output)
    }

    @Test
    fun `the operation survives cancellation of the coroutine that started it`() = runBlocking {
        val session = newSession()
        val gate = CompletableDeferred<Unit>()
        val caller = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        caller.launch {
            session.start("ws", PackageOperation.INSTALL, "curl", "install curl") {
                flow {
                    gate.await()
                    emit(OperationEvent.Success("survived"))
                }
            }
        }
        withTimeout(10_000) { session.state.first { it != null } }
        caller.cancel()
        gate.complete(Unit)

        val done = withTimeout(10_000) {
            session.state.first { it?.status == OperationStatus.SUCCESS }
        }!!
        assertEquals("survived", done.output)
        assertFalse(done.status.isActive)
    }
}
