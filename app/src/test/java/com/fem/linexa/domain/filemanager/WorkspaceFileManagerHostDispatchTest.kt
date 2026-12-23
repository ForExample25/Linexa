package com.fem.linexa.domain.filemanager

import com.fem.linexa.domain.runtime.CommandExecutor
import com.fem.linexa.domain.runtime.CommandResult
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 *  (LNX037-) — the host-side fast path must not run on the
 * caller's thread.
 *
 * `FileManagerViewModel` launches on `viewModelScope` (Main) and calls
 * [WorkspaceFileManagerImpl] directly. Before this change the locator lookup
 * and every [HostFileAccess] call (directory stream, per-entry attribute
 * reads, file reads) executed inline on that thread; only the guest-command
 * fallback was off-Main.
 *
 * The locator is the cheapest honest probe: it is called from inside the
 * dispatch hop, so the thread it observes is the thread the disk work runs on.
 * A JVM test has no Main looper, so "off the caller thread" is the property
 * that can be asserted here; it is the same property that matters on Android.
 * This does NOT measure frame impact — that needs a device.
 */
class WorkspaceFileManagerHostDispatchTest {

    @get:Rule
    val tmp = TemporaryFolder()

    /** A guest executor that fails the test if the fast path falls through. */
    private val noGuest = object : CommandExecutor {
        override suspend fun execCommand(workspaceId: String, command: String): CommandResult =
            error("host fast path must answer; guest fallback used for: $command")

        override suspend fun execCommandStreaming(
            workspaceId: String,
            command: String,
            timeoutSeconds: Long,
            onLine: (String) -> Unit
        ): CommandResult = error("unexpected streaming exec")
    }

    private class RecordingLocator(private val view: RootfsView) : WorkspaceRootfsLocator {
        @Volatile var lookupThread: Thread? = null
        override fun viewFor(workspaceId: String): RootfsView? {
            lookupThread = Thread.currentThread()
            return view
        }
    }

    private fun fixture(): RecordingLocator {
        val rootfs = File(tmp.root, "rootfs").apply { mkdirs() }
        File(rootfs, "etc").mkdirs()
        File(rootfs, "etc/hostname").writeText("linexa\n")
        return RecordingLocator(RootfsView(rootfs))
    }

    @Test
    fun `listFiles reads the host directory off the calling thread`() = runBlocking {
        val locator = fixture()
        val caller = Thread.currentThread()

        val result = WorkspaceFileManagerImpl(locator).listFiles(noGuest, "ws", "/etc")

        assertTrue("expected Ok, got $result", result is FileOpResult.Ok)
        assertEquals(listOf("hostname"), (result as FileOpResult.Ok<List<FileInfo>>).value.map { it.name })
        assertNotEquals("locator lookup ran on the caller thread", caller, locator.lookupThread)
    }

    @Test
    fun `readFile reads the host file off the calling thread and stays byte exact`() = runBlocking {
        val locator = fixture()
        val caller = Thread.currentThread()

        val result = WorkspaceFileManagerImpl(locator).readFile(noGuest, "ws", "/etc/hostname")

        assertEquals("linexa\n", (result as FileOpResult.Ok<String>).value)
        assertNotEquals(caller, locator.lookupThread)
    }

    @Test
    fun `statFile exists and getSize use the host path off the calling thread`() = runBlocking {
        val locator = fixture()
        val caller = Thread.currentThread()
        val subject = WorkspaceFileManagerImpl(locator)

        val stat = subject.statFile(noGuest, "ws", "/etc/hostname")
        val exists = subject.exists(noGuest, "ws", "/etc/hostname")
        val missing = subject.exists(noGuest, "ws", "/etc/absent")
        val size = subject.getSize(noGuest, "ws", "/etc/hostname")

        assertEquals("hostname", (stat as FileOpResult.Ok<FileInfo>).value.name)
        assertTrue(exists)
        assertEquals(false, missing)
        assertEquals(7L, (size as FileOpResult.Ok<Long>).value)
        assertNotEquals(caller, locator.lookupThread)
    }
}
