package com.fem.linexa.service.rootfs.integrity

import com.fem.linexa.domain.packagemanager.PackageOperationCoordinator
import com.fem.linexa.domain.packagemanager.RootfsOperationIdentity
import com.fem.linexa.domain.packagemanager.RootfsPackageLock
import com.fem.linexa.service.installer.DpkgLockSafety
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking

/**
 * the lifecycle adapter's preconditions.
 *
 * Every test here is a blocker test: the adapter must refuse before the
 * coordinator, before any guest command, and before any lock is touched. The
 * happy paths assert the one permitted repair and its audit trail.
 */
class DpkgRecoveryServiceTest {

    @get:Rule
    val temporary = TemporaryFolder()

    private lateinit var workspace: File
    private lateinit var rootfs: File
    private lateinit var manager: RootfsIntegrityManager
    private lateinit var generationId: String

    @Before
    fun setUp() {
        workspace = temporary.newFolder("ws-1")
        rootfs = File(workspace, "rootfs").apply { mkdirs() }
        writeFile(rootfs, "etc/passwd", "root:x:0:0:root:/root:/bin/sh\n")
        writeStatus("Status: install ok installed\n")
        manager = RootfsIntegrityManager(workspace)
        val capture = manager.captureTestRootfs(
            "ws-1",
            rootfs,
            policy = OwnershipPolicy.debianDefault()
        )
        assertTrue("capture failed: $capture", capture is RootfsIntegrityManager.CaptureResult.Success)
        generationId = (capture as RootfsIntegrityManager.CaptureResult.Success).generation.generationId
    }

    // ── identity ────────────────────────────────────────────────────────

    @Test
    fun `a missing workspace is blocked without a command`() = runBlocking {
        val port = RecordingPort()
        val snapshot = service(port, paths = pathsFor(base = null)).inspect("ws-1")

        assertEquals(DpkgRecoveryPhase.BLOCKED_IDENTITY, snapshot.phase)
        assertFalse(snapshot.canCheck)
        assertFalse(snapshot.canRepair)
        assertTrue(port.commands.isEmpty())
    }

    @Test
    fun `a workspace whose rootfs is a symlink is blocked`() = runBlocking {
        val alias = temporary.newFolder("ws-alias")
        Files.createSymbolicLink(File(alias, "rootfs").toPath(), rootfs.toPath())
        val port = RecordingPort()
        val snapshot = service(port, paths = pathsFor(base = alias)).inspect("ws-1")

        assertEquals(DpkgRecoveryPhase.BLOCKED_IDENTITY, snapshot.phase)
        assertTrue(port.commands.isEmpty())
    }

    @Test
    fun `a workspace with no generation is blocked`() = runBlocking {
        val unverified = temporary.newFolder("ws-legacy")
        File(unverified, "rootfs").mkdirs()
        writeStatus("Status: install ok installed\n", File(unverified, "rootfs"))
        val port = RecordingPort()
        val snapshot = service(port, paths = pathsFor(base = unverified)).inspect("ws-1")

        assertEquals(DpkgRecoveryPhase.BLOCKED_IDENTITY, snapshot.phase)
        assertTrue(snapshot.reason.contains("generation"))
        assertTrue(port.commands.isEmpty())
    }

    @Test
    fun `a missing manifest is blocked`() = runBlocking {
        assertTrue(manager.store.manifestFile.delete())
        val port = RecordingPort()
        val snapshot = service(port).inspect("ws-1")

        assertEquals(DpkgRecoveryPhase.BLOCKED_IDENTITY, snapshot.phase)
        assertTrue(port.commands.isEmpty())
    }

    @Test
    fun `an unsupported backend is reported as unsupported and never audited`() = runBlocking {
        File(rootfs, "var/lib/dpkg/status").delete()
        File(rootfs, "var/lib/dpkg").deleteRecursively()
        val port = RecordingPort()
        val snapshot = service(port).inspect("ws-1")

        assertEquals(DpkgRecoveryPhase.UNSUPPORTED, snapshot.phase)
        assertFalse(snapshot.canCheck)
        assertTrue(port.commands.isEmpty())

        val attempted = service(port).recover("ws-1", allowRepair = false)
        assertEquals(DpkgRecoveryPhase.UNSUPPORTED, attempted.phase)
        assertTrue("dpkg must never run in an APK rootfs", port.commands.isEmpty())
    }

    // ── live writers ────────────────────────────────────────────────────

    @Test
    fun `a live native lock blocks inspection and recovery`() = runBlocking {
        writeFile(rootfs, "var/lib/dpkg/lock", "")
        val port = RecordingPort()
        val live = service(port, lockSafety = lockSafety(LIVE_DPKG))
        val snapshot = live.inspect("ws-1")
        assertEquals(DpkgRecoveryPhase.BLOCKED_LIVE, snapshot.phase)
        assertTrue(snapshot.lockSummary.orEmpty().contains("var/lib/dpkg/lock=LIVE"))

        val attempted = live.recover("ws-1", allowRepair = true)
        assertEquals(DpkgRecoveryPhase.BLOCKED_LIVE, attempted.phase)
        assertTrue(port.commands.isEmpty())
        assertTrue("the lock must be preserved", File(rootfs, "var/lib/dpkg/lock").exists())
    }

    @Test
    fun `unknown lock ownership blocks recovery`() = runBlocking {
        writeFile(rootfs, "var/lib/dpkg/lock", "")
        val port = RecordingPort()
        val snapshot = service(port, lockSafety = lockSafety(null)).recover("ws-1", allowRepair = true)

        assertEquals(DpkgRecoveryPhase.BLOCKED_UNKNOWN, snapshot.phase)
        assertTrue(port.commands.isEmpty())
    }

    @Test
    fun `a held package lock blocks recovery`() = runBlocking {
        val canonical = RootfsOperationIdentity.canonicalRootfs(rootfs.absolutePath)!!
        val lock = RootfsPackageLock(RootfsOperationIdentity.packageLockFile(canonical)!!)
        assertTrue(lock.tryAcquire())
        try {
            val port = RecordingPort()
            val snapshot = service(port).recover("ws-1", allowRepair = true)
            assertEquals(DpkgRecoveryPhase.BLOCKED_LIVE, snapshot.phase)
            assertTrue(snapshot.reason.contains("package.lock"))
            assertTrue(port.commands.isEmpty())
        } finally {
            lock.close()
        }
    }

    @Test
    fun `a live package journal operation blocks and an interrupted one does not`() = runBlocking {
        createEntry("pkg-live", JournalState.RUNNING, JournalOperationType.PACKAGE_OPERATION)
        val liveLock = WorkspaceLock(File(manager.store.journalDir, "pkg-live.lock"))
        assertTrue(liveLock.tryAcquire())
        try {
            val port = RecordingPort()
            val blocked = service(port).inspect("ws-1")
            assertEquals(DpkgRecoveryPhase.BLOCKED_LIVE, blocked.phase)
            assertEquals("pkg-live", blocked.operationId)
            assertTrue(port.commands.isEmpty())
        } finally {
            liveLock.close()
        }

        // A dead writer's entry is reconciled to INTERRUPTED by the adapter's
        // record-keeping pass; that is a recovery trigger, not a blocker.
        val abandoned = temporary.newFolder("ws-2")
        File(abandoned, "rootfs").mkdirs()
        val manager2 = captureWorkspace("ws-2", abandoned)
        val entry = JournalEntry(
            operationId = "pkg-dead",
            workspaceId = "ws-2",
            generationId = manager2.generationId,
            operationType = JournalOperationType.PACKAGE_OPERATION,
            state = JournalState.PLANNED,
            startedAt = Instant.ofEpochMilli(1_700_000_000_000L).toString(),
            updatedAt = Instant.ofEpochMilli(1_700_000_000_000L).toString()
        )
        assertTrue(manager2.manager.journal.create(entry) is TransactionJournal.CreateResult.Created)

        val after = service(
            RecordingPort(),
            paths = pathsFor(base = abandoned, workspaceId = "ws-2")
        ).inspect("ws-2")
        assertEquals(DpkgRecoveryPhase.INTERRUPTED, after.phase)
        assertTrue(after.canCheck)
    }

    // ── inspection and repair ───────────────────────────────────────────

    @Test
    fun `a clean workspace inspects without running a guest command`() = runBlocking {
        val port = RecordingPort()
        val snapshot = service(port).inspect("ws-1")

        assertEquals(DpkgRecoveryPhase.CLEAN, snapshot.phase)
        assertTrue(snapshot.canCheck)
        assertFalse(snapshot.canRepair)
        assertEquals(generationId, snapshot.generationId)
        assertTrue("inspection must be host-only", port.commands.isEmpty())
    }

    @Test
    fun `a check runs only dpkg audit and offers repair without running it`() = runBlocking {
        writeStatus("Status: install ok installed\nTriggers-Pending: /usr/bin/pkg\n")
        val port = RecordingPort()
        val snapshot = service(port).recover("ws-1", allowRepair = false)

        assertEquals(listOf(DpkgRecoveryCoordinator.AUDIT), port.commands)
        assertEquals(DpkgRecoveryPhase.MANUAL_INTERVENTION_REQUIRED, snapshot.phase)
        assertTrue("a discovered problem must offer the repair action", snapshot.canRepair)
        assertTrue(snapshot.proposedCommands.contains("dpkg --configure -a"))
    }

    @Test
    fun `pending triggers repaired only with consent and verified by a second audit`() = runBlocking {
        writeStatus("Status: install ok installed\nTriggers-Pending: /usr/bin/pkg\n")
        val port = RecordingPort()

        val before = service(port).inspect("ws-1")
        assertEquals(DpkgRecoveryPhase.READY, before.phase)
        assertTrue(before.findings.any { it.contains("Triggers-Pending") })

        val repaired = service(port).recover("ws-1", allowRepair = true)
        assertEquals(DpkgRecoveryPhase.COMPLETED, repaired.phase)
        assertEquals(
            listOf(
                DpkgRecoveryCoordinator.AUDIT,
                DpkgRecoveryCoordinator.CONFIGURE_PENDING,
                DpkgRecoveryCoordinator.AUDIT
            ),
            port.commands
        )
    }

    @Test
    fun `a half-installed package is never repaired automatically`() = runBlocking {
        writeStatus("Status: install ok half-installed\n")
        val port = RecordingPort()
        val snapshot = service(port).recover("ws-1", allowRepair = true)

        assertEquals(DpkgRecoveryPhase.MANUAL_INTERVENTION_REQUIRED, snapshot.phase)
        assertFalse(snapshot.canRepair)
        assertFalse(port.commands.contains(DpkgRecoveryCoordinator.CONFIGURE_PENDING))
    }

    @Test
    fun `a failing audit requires manual review and is never reported clean`() = runBlocking {
        val port = RecordingPort(auditExit = 2, auditOutput = "dpkg: error: database is locked")
        val snapshot = service(port).recover("ws-1", allowRepair = true)

        assertTrue(
            "a failing audit must not be reported as a clean database",
            snapshot.phase != DpkgRecoveryPhase.CLEAN
        )
        assertTrue(snapshot.reason.isNotBlank())
        assertFalse(port.commands.contains(DpkgRecoveryCoordinator.CONFIGURE_PENDING))
    }

    @Test
    fun `a timed out audit is never treated as healthy or repaired`() = runBlocking {
        writeStatus("Status: install ok installed\nTriggers-Pending: /usr/bin/pkg\n")
        val port = RecordingPort(timedOut = true)
        val snapshot = service(port).recover("ws-1", allowRepair = true)

        // An audit that produced no proof cannot justify a repair.
        assertEquals(DpkgRecoveryPhase.MANUAL_INTERVENTION_REQUIRED, snapshot.phase)
        assertFalse(snapshot.canRepair)
        assertTrue(snapshot.reason.contains("timed out"))
        assertFalse(port.commands.contains(DpkgRecoveryCoordinator.CONFIGURE_PENDING))
    }

    @Test
    fun `the package lock is released after a completed recovery`() = runBlocking {
        val port = RecordingPort()
        service(port).recover("ws-1", allowRepair = false)

        val canonical = RootfsOperationIdentity.canonicalRootfs(rootfs.absolutePath)!!
        val lock = RootfsPackageLock(RootfsOperationIdentity.packageLockFile(canonical)!!)
        assertTrue("recovery must release package.lock", lock.tryAcquire())
        lock.close()
    }

    @Test
    fun `concurrent recovery for one workspace reports running`(): Unit = runBlocking {
        val service = service(RecordingPort(delayMillis = 1_500L))
        val first = async(Dispatchers.IO) {
            service.recover("ws-1", allowRepair = false)
        }
        // Give the first call time to take the per-workspace mutex; the port
        // then blocks so the window stays open.
        Thread.sleep(250)
        val second = service.recover("ws-1", allowRepair = false)
        assertEquals(DpkgRecoveryPhase.RUNNING, second.phase)
        assertEquals("a recovery check is already running for this workspace", second.reason)
        first.await()
    }

    @Test
    fun `startup projection logs candidates without running a command`() = runBlocking {
        writeFile(rootfs, "var/lib/dpkg/lock", "")
        val port = RecordingPort()
        service(port).logStartupCandidates()
        assertTrue(port.commands.isEmpty())
    }

    // ── helpers ─────────────────────────────────────────────────────────

    private data class Captured(val manager: RootfsIntegrityManager, val generationId: String)

    private fun captureWorkspace(workspaceId: String, base: File): Captured {
        val root = File(base, "rootfs")
        writeStatus("Status: install ok installed\n", root)
        val manager = RootfsIntegrityManager(base)
        val capture = manager.captureTestRootfs(
            workspaceId,
            root,
            policy = OwnershipPolicy.debianDefault()
        )
        assertTrue(capture is RootfsIntegrityManager.CaptureResult.Success)
        return Captured(
            manager,
            (capture as RootfsIntegrityManager.CaptureResult.Success).generation.generationId
        )
    }

    private fun service(
        port: DpkgRecoveryCommandPort,
        lockSafety: DpkgLockSafety = lockSafety(emptyList()),
        paths: DpkgRecoveryWorkspacePaths = pathsFor()
    ) = DpkgRecoveryService(
        paths = paths,
        commands = port,
        lockSafety = lockSafety,
        packageJournal = PackageOperationJournal(),
        packageQueue = PackageOperationCoordinator()
    )

    /** [base] is null when the workspace must look absent. */
    private fun pathsFor(
        base: File? = workspace,
        workspaceId: String = "ws-1"
    ): DpkgRecoveryWorkspacePaths = object : DpkgRecoveryWorkspacePaths {
        override fun workspaceBase(workspaceId: String): File? = base
        override fun rootfs(workspaceId: String): File? = base?.let { File(it, "rootfs") }
        override fun listWorkspaceIds(): List<String> = listOf(workspaceId)
    }

    private fun lockSafety(
        snapshots: List<DpkgLockSafety.ProcessSnapshot>?
    ): DpkgLockSafety = DpkgLockSafety(
        inventory = object : DpkgLockSafety.ProcessInventory {
            override fun snapshot(rootfs: Path): List<DpkgLockSafety.ProcessSnapshot>? = snapshots
            override fun openFileHolders(target: Path): Set<Int> = emptySet()
        },
        currentUid = 1000
    )

    private fun createEntry(
        operationId: String,
        state: JournalState,
        type: JournalOperationType
    ) {
        val entry = JournalEntry(
            operationId = operationId,
            workspaceId = "ws-1",
            generationId = generationId,
            operationType = type,
            state = state,
            startedAt = Instant.ofEpochMilli(1_700_000_000_000L).toString(),
            updatedAt = Instant.ofEpochMilli(1_700_000_000_000L).toString()
        )
        assertTrue(manager.journal.create(entry) is TransactionJournal.CreateResult.Created)
    }

    private fun writeStatus(statusLine: String, root: File = rootfs) {
        writeFile(
            root,
            "var/lib/dpkg/status",
            "Package: pkg\n$statusLine" + "Version: 1.0\n\n"
        )
    }

    private fun writeFile(root: File, relative: String, body: String): File {
        val file = File(root, relative)
        file.parentFile?.mkdirs()
        file.writeText(body)
        return file
    }

    /** Records every command; never executes anything. */
    private class RecordingPort(
        private val auditExit: Int = 0,
        private val auditOutput: String = "",
        private val timedOut: Boolean = false,
        private val delayMillis: Long = 0L
    ) : DpkgRecoveryCommandPort {
        val commands = mutableListOf<List<String>>()

        override fun run(
            workspaceId: String,
            rootfs: File,
            command: List<String>,
            timeoutSeconds: Long
        ): DpkgCommandRecord {
            commands += command
            if (delayMillis > 0) Thread.sleep(delayMillis)
            val isAudit = command == DpkgRecoveryCoordinator.AUDIT
            return DpkgCommandRecord(
                command = command,
                exitCode = if (isAudit) auditExit else 0,
                output = if (isAudit) auditOutput else "",
                startedAt = Instant.ofEpochMilli(1_700_000_000_000L).toString(),
                finishedAt = Instant.ofEpochMilli(1_700_000_001_000L).toString(),
                timedOut = isAudit && timedOut
            )
        }
    }

    private companion object {
        val LIVE_DPKG = listOf(
            DpkgLockSafety.ProcessSnapshot(
                pid = 42,
                uid = 1000,
                argv = listOf("dpkg", "--configure", "-a"),
                cwd = null,
                exe = null,
                ppid = 1,
                state = "R",
                isPackageManager = true,
                associatedWithRootfs = true
            )
        )
    }
}
