package com.fem.linexa.service.runtime.features

import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * [WorkspaceXdgOpenSupervisor] — the host half of the Open URL feature,
 * driven against a real temp-folder spool and the fake guest/opener seams.
 *
 * The drain is exercised directly ([WorkspaceXdgOpenSupervisor.drainOnce])
 * rather than through the poller: the poll interval is not the contract, the
 * "one complete record becomes exactly one browser open, then is deleted"
 * cycle is. The watcher is started with a one-minute interval so it cannot
 * race these assertions, and its *existence* (zero or one per workspace) is
 * asserted directly — that resource invariant is invisible through opened
 * URLs, because a duplicate poll would be hidden by nonce dedupe.
 */
class WorkspaceXdgOpenSupervisorTest {

    @get:Rule
    val temp = TemporaryFolder()

    private val ws = "ws-1"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val guest = RecordingGuestFeatureHost()
    private val opener = RecordingUrlOpener()

    private lateinit var spool: File
    private lateinit var supervisor: WorkspaceXdgOpenSupervisor

    @Before
    fun setUp() {
        spool = temp.newFolder("openurl-spool")
        supervisor = supervisorFor(spool)
    }

    @After
    fun tearDown() {
        scope.cancel()
    }

    private fun supervisorFor(directory: File) = WorkspaceXdgOpenSupervisor(
        host = guest,
        opener = opener,
        scope = scope,
        spoolDirFor = { directory },
        pollIntervalMillis = 60_000L
    )

    private fun writeRecord(
        name: String,
        nonce: String,
        url: String,
        extension: String = XdgOpenProvisioner.RECORD_EXTENSION
    ): File {
        val file = File(spool, "$name$extension")
        file.writeBytes("$nonce\u0000$url\u0000".toByteArray())
        return file
    }

    // ── reconciliation ──

    @Test
    fun enablingInstallsTheShimAndStartsExactlyOneWatcher() = runBlocking {
        val state = supervisor.reconcileOpenUrl(ws, true)

        assertEquals(OpenUrlFeatureState.Active, state)
        assertTrue(
            "the shim must be installed: ${guest.execCalls}",
            guest.execCalls.contains(XdgOpenProvisioner.installCommand())
        )
        assertEquals(1, supervisor.activeWatcherCount(ws))
    }

    @Test
    fun enablingWithBackgroundedAppBacksOffUntilForegroundReturns() = runBlocking {
        // Start foreground so the warm-up first tick is observable at the 20ms
        // test cadence, then background the app before writing the real record.
        val visible = kotlinx.coroutines.flow.MutableStateFlow(true)
        val supervisor = WorkspaceXdgOpenSupervisor(
            host = guest,
            opener = opener,
            scope = scope,
            spoolDirFor = { spool },
            pollIntervalMillis = 20L,
            foreground = visible,
            backgroundIntervalMillis = 60_000L
        )
        supervisor.reconcileOpenUrl(ws, true)

        val warmup = writeRecord("warm", "4321-9", "https://example.com/warmup")
        val warmDeadline = System.nanoTime() + 2_000_000_000L
        while (warmup.exists() && System.nanoTime() < warmDeadline) {
            kotlinx.coroutines.delay(20)
        }
        assertFalse("foreground watcher must poll and open the warm-up record", warmup.exists())

        // Let the watcher observe background and enter its long backoff window
        // before a new record exists, so the test does not race the last tick.
        visible.value = false
        kotlinx.coroutines.delay(120)

        val pending = writeRecord("bg", "4321-0", "https://example.com/background")
        kotlinx.coroutines.delay(150)
        assertTrue("a backgrounded watcher must not poll every 20ms", pending.exists())
        assertFalse(opener.urls.contains("https://example.com/background"))

        visible.value = true
        val deadline = System.nanoTime() + 2_000_000_000L
        while (pending.exists() && System.nanoTime() < deadline) {
            kotlinx.coroutines.delay(20)
        }
        assertFalse("returning to the foreground wakes the watcher immediately", pending.exists())
        assertEquals("https://example.com/background", opener.urls.last())
        supervisor.releaseHostState(ws)
    }

    @Test
    fun enablingTwiceKeepsOneWatcher() = runBlocking {
        supervisor.reconcileOpenUrl(ws, true)
        supervisor.reconcileOpenUrl(ws, true)

        assertEquals(1, supervisor.activeWatcherCount(ws))
        // The shim refresh is idempotent; running it again is harmless.
        assertEquals(2, guest.execCalls.count { it == XdgOpenProvisioner.installCommand() })
    }

    @Test
    fun enablingWithoutASessionReportsUnavailableAndInstallsNothing() = runBlocking {
        guest.sessionAlive = false

        val state = supervisor.reconcileOpenUrl(ws, true)

        assertEquals(OpenUrlFeatureState.Unavailable, state)
        assertTrue(guest.execCalls.isEmpty())
        assertEquals(0, supervisor.activeWatcherCount(ws))
    }

    @Test
    fun aFailedInstallIsReportedAndDoesNotStartTheWatcher() = runBlocking {
        guest.responses[XdgOpenProvisioner.installCommand()] =
            com.fem.linexa.domain.runtime.CommandResult(1, "", "read-only file system")

        val state = supervisor.reconcileOpenUrl(ws, true)

        assertTrue(state is OpenUrlFeatureState.Failed)
        assertTrue((state as OpenUrlFeatureState.Failed).reason.contains("read-only file system"))
        assertEquals(0, supervisor.activeWatcherCount(ws))
    }

    @Test
    fun disablingDrainsTheSpoolThenRemovesTheShim() = runBlocking {
        supervisor.reconcileOpenUrl(ws, true)
        val file = writeRecord("pending", "1234-0", "https://example.com/oauth")

        val state = supervisor.reconcileOpenUrl(ws, false)

        assertEquals(OpenUrlFeatureState.Disabled, state)
        assertEquals(listOf("https://example.com/oauth"), opener.urls)
        assertFalse("the pending record was consumed", file.exists())
        assertTrue(
            "the shim must be removed: ${guest.execCalls}",
            guest.execCalls.contains(XdgOpenProvisioner.uninstallCommand())
        )
        assertEquals(0, supervisor.activeWatcherCount(ws))
    }

    @Test
    fun disablingWithoutASessionStillStopsTheWatcher() = runBlocking {
        supervisor.reconcileOpenUrl(ws, true)
        guest.sessionAlive = false
        guest.execCalls.clear()

        val state = supervisor.reconcileOpenUrl(ws, false)

        assertEquals(OpenUrlFeatureState.Disabled, state)
        assertEquals(0, supervisor.activeWatcherCount(ws))
        assertTrue("no guest command is safe without a session", guest.execCalls.isEmpty())
    }

    @Test
    fun releaseStopsTheWatcherWithoutTouchingTheGuest() = runBlocking {
        supervisor.reconcileOpenUrl(ws, true)
        guest.execCalls.clear()

        supervisor.releaseHostState(ws)

        assertEquals(0, supervisor.activeWatcherCount(ws))
        assertTrue("teardown after the guest is gone runs no command", guest.execCalls.isEmpty())
    }

    // ── the spool drain ──

    @Test
    fun aValidRecordIsOpenedOnceAndDeleted() {
        val file = writeRecord("a", "1234-0", "https://example.com/callback?code=abc")

        supervisor.drainOnce(ws)

        assertEquals(listOf(ws to "https://example.com/callback?code=abc"), opener.opened)
        assertFalse(file.exists())
    }

    @Test
    fun recordsAreOpenedInEmissionOrder() {
        val first = writeRecord("a", "1234-0", "https://example.com/1")
        val second = writeRecord("b", "1234-1", "https://example.com/2")
        val third = writeRecord("c", "1234-2", "https://example.com/3")
        first.setLastModified(1_000L)
        second.setLastModified(2_000L)
        third.setLastModified(3_000L)

        supervisor.drainOnce(ws)

        assertEquals(
            listOf(
                "https://example.com/1",
                "https://example.com/2",
                "https://example.com/3"
            ),
            opener.urls
        )
    }

    @Test
    fun aReplayedNonceIsOpenedOnlyOnce() {
        val first = writeRecord("a", "1234-0", "https://example.com/once")
        val copy = writeRecord("b", "1234-0", "https://example.com/once")

        supervisor.drainOnce(ws)

        assertEquals(listOf("https://example.com/once"), opener.urls)
        assertFalse(first.exists())
        assertFalse("a rejected replay is still deleted", copy.exists())
    }

    @Test
    fun aNonHttpSchemeIsRejectedAndDeleted() {
        val file = writeRecord("a", "1234-0", "file:///etc/passwd")

        supervisor.drainOnce(ws)

        assertTrue(opener.opened.isEmpty())
        assertFalse(file.exists())
    }

    @Test
    fun anOversizedRecordIsDroppedWithoutReadingIt() {
        val file = File(spool, "huge${XdgOpenProvisioner.RECORD_EXTENSION}")
        file.writeBytes(ByteArray(XdgOpenProvisioner.MAX_RECORD_BYTES + 1) { 'a'.code.toByte() })

        supervisor.drainOnce(ws)

        assertTrue(opener.opened.isEmpty())
        assertFalse(file.exists())
    }

    @Test
    fun aMalformedRecordIsDroppedAndDoesNotStopTheNextRecord() {
        val malformed = File(spool, "bad${XdgOpenProvisioner.RECORD_EXTENSION}")
        malformed.writeBytes("not-a-record".toByteArray())
        val valid = writeRecord("good", "1234-1", "https://example.com/good")
        malformed.setLastModified(1_000L)
        valid.setLastModified(2_000L)

        supervisor.drainOnce(ws)

        assertEquals(listOf("https://example.com/good"), opener.urls)
        assertFalse(malformed.exists())
        assertFalse(valid.exists())
    }

    @Test
    fun aRecordStillBeingWrittenIsIgnored() {
        val tempRecord = writeRecord(
            "in-progress",
            "1234-0",
            "https://example.com/partial",
            extension = XdgOpenProvisioner.RECORD_TEMP_EXTENSION
        )

        supervisor.drainOnce(ws)

        assertTrue(opener.opened.isEmpty())
        assertTrue("a .tmp file is not a committed record", tempRecord.exists())
    }

    @Test
    fun oneDrainIsBoundedAndTheRemainderIsPickedUpLater() {
        repeat(40) { index ->
            writeRecord("r$index", "1234-$index", "https://example.com/$index")
        }

        supervisor.drainOnce(ws)

        assertEquals(32, opener.urls.size)
        assertEquals(8, spool.listFiles()!!.count {
            it.name.endsWith(XdgOpenProvisioner.RECORD_EXTENSION)
        })

        supervisor.drainOnce(ws)

        assertEquals(40, opener.urls.size)
        assertEquals(0, spool.listFiles()!!.size)
    }

    @Test
    fun aThrowingOpenerDoesNotEscapeOrLeaveTheRecordBehind() {
        opener.throwOnOpen = IllegalStateException("binder died")
        val file = writeRecord("a", "1234-0", "https://example.com/boom")

        supervisor.drainOnce(ws)

        assertFalse("a record is deleted before it is opened", file.exists())
        // A second drain must not retry it (and must not throw either).
        supervisor.drainOnce(ws)
        assertTrue(opener.opened.isEmpty())
    }

    @Test
    fun aNoHandlerResultIsANormalOutcome() {
        opener.result = OpenUrlResult.NoHandler
        val file = writeRecord("a", "1234-0", "https://example.com")

        supervisor.drainOnce(ws)

        assertEquals(1, opener.opened.size)
        assertFalse(file.exists())
    }

    @Test
    fun aMissingSpoolDirectoryIsHarmless() {
        val missing = File(temp.root, "never-created")
        val isolated = supervisorFor(missing)

        isolated.drainOnce(ws)

        assertTrue(opener.opened.isEmpty())
    }

    @Test
    fun disablingClearsNonceMemorySoANewSessionMayReuseItsPid() = runBlocking {
        val url = "https://example.com/again"
        supervisor.reconcileOpenUrl(ws, true)
        writeRecord("a", "1234-0", url)
        supervisor.drainOnce(ws)
        assertEquals(1, opener.opened.size)

        supervisor.reconcileOpenUrl(ws, false)
        supervisor.reconcileOpenUrl(ws, true)
        writeRecord("b", "1234-0", url)
        supervisor.drainOnce(ws)

        // The shim derives its nonce from the guest pid, which is reused across
        // sessions; remembering nonces forever would silently stop a new
        // session's first link from opening.
        assertEquals(2, opener.opened.size)
    }
}
