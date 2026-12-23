package com.fem.linexa.service.rootfs.integrity

import com.fem.linexa.service.installer.DpkgLockSafety
import java.io.File
import java.nio.file.Path
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Conservative DPKG recovery: lock deferral, generation binding, duplicate
 * suppression, interrupted recovery, and the single opt-in repair command.
 */
class DpkgRecoveryCoordinatorTest {

    @get:Rule
    val temporary = TemporaryFolder()

    private lateinit var workspace: File
    private lateinit var rootfs: File
    private lateinit var manager: RootfsIntegrityManager
    private lateinit var generationId: String

    @Before
    fun setUp() {
        workspace = temporary.newFolder("ws")
        rootfs = File(workspace, "rootfs").apply { mkdirs() }
        writeGuestFile(rootfs, "etc/passwd", "root:x:0:0:root:/root:/bin/sh\n")
        writeStatus("Status: install ok installed\n")
        writeGuestFile(rootfs, "var/lib/dpkg/info/pkg.list", "/usr/bin/pkg\n")
        manager = RootfsIntegrityManager(workspace)
        val capture = manager.captureTestRootfs(
            "ws-1",
            rootfs,
            policy = OwnershipPolicy.debianDefault()
        )
        assertTrue("capture failed: $capture", capture is RootfsIntegrityManager.CaptureResult.Success)
        generationId = (capture as RootfsIntegrityManager.CaptureResult.Success).generation.generationId
    }

    @Test
    fun `clean audit completes the journal`() {
        val runner = FakeRunner(auditOutputs = ArrayDeque(listOf(0 to "")))
        val result = coordinator(runner, emptyList()).recover(request("rec-1"))

        assertEquals(DpkgRecoveryStatus.HEALTHY, result.status)
        assertEquals(JournalState.COMPLETED, result.journalState)
        assertEquals(listOf(DpkgRecoveryCoordinator.AUDIT), runner.commands)
        assertFalse(result.recoveryPerformed)
        assertTrue(result.findings.isEmpty())
    }

    @Test
    fun `live lock defers and preserves every lock file`() {
        val lock = writeGuestFile(rootfs, "var/lib/dpkg/lock", "")
        val live = listOf(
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
        val runner = FakeRunner(auditOutputs = ArrayDeque(listOf(0 to "")))
        val result = coordinator(runner, live).recover(request("rec-2"))

        assertEquals(DpkgRecoveryStatus.DEFERRED_LOCK_LIVE, result.status)
        assertEquals(JournalState.ABORTED, result.journalState)
        assertTrue(lock.exists())
        assertTrue(runner.commands.isEmpty())
    }

    @Test
    fun `stale lock is preserved and does not block a clean audit`() {
        val lock = writeGuestFile(rootfs, "var/lib/dpkg/lock", "")
        val runner = FakeRunner(auditOutputs = ArrayDeque(listOf(0 to "")))
        val result = coordinator(runner, emptyList()).recover(request("rec-stale"))

        assertEquals(DpkgRecoveryStatus.HEALTHY, result.status)
        assertTrue(lock.exists())
        assertTrue(result.lockSummary.orEmpty().contains("var/lib/dpkg/lock=STALE"))
        assertEquals(listOf(DpkgRecoveryCoordinator.AUDIT), runner.commands)
    }

    @Test
    fun `unknown lock ownership defers and preserves the lock`() {
        val lock = writeGuestFile(rootfs, "var/lib/dpkg/lock", "")
        val runner = FakeRunner(auditOutputs = ArrayDeque(listOf(0 to "")))
        val result = coordinator(runner, snapshots = null).recover(request("rec-3"))

        assertEquals(DpkgRecoveryStatus.DEFERRED_LOCK_UNKNOWN, result.status)
        assertTrue(lock.exists())
        assertTrue(runner.commands.isEmpty())
    }

    @Test
    fun `generation mismatch is rejected before any command`() {
        val runner = FakeRunner(auditOutputs = ArrayDeque(listOf(0 to "")))
        val result = coordinator(runner, emptyList()).recover(
            request("rec-4").copy(expectedGenerationId = "gen-other")
        )

        assertEquals(DpkgRecoveryStatus.GENERATION_MISMATCH, result.status)
        assertTrue(runner.commands.isEmpty())
    }

    @Test
    fun `journal operation from another workspace is rejected`() {
        val entry = JournalEntry(
            operationId = "rec-foreign",
            workspaceId = "other-ws",
            generationId = generationId,
            operationType = JournalOperationType.DPKG_RECOVERY,
            state = JournalState.COMPLETED,
            startedAt = Instant.ofEpochMilli(1_700_000_000_000L).toString(),
            updatedAt = Instant.ofEpochMilli(1_700_000_000_000L).toString()
        )
        assertTrue(manager.journal.create(entry) is TransactionJournal.CreateResult.Created)

        val runner = FakeRunner(auditOutputs = ArrayDeque(listOf(0 to "")))
        val result = coordinator(runner, emptyList()).recover(request("rec-foreign"))
        assertEquals(DpkgRecoveryStatus.GENERATION_MISMATCH, result.status)
        assertTrue(runner.commands.isEmpty())
    }

    @Test
    fun `terminal operation is a duplicate and does not run twice`() {
        val runner = FakeRunner(auditOutputs = ArrayDeque(listOf(0 to "")))
        val coordinator = coordinator(runner, emptyList())
        assertEquals(DpkgRecoveryStatus.HEALTHY, coordinator.recover(request("rec-5")).status)
        val duplicate = coordinator.recover(request("rec-5"))
        assertEquals(DpkgRecoveryStatus.DUPLICATE_TERMINAL, duplicate.status)
        assertEquals(1, runner.commands.size)
    }

    @Test
    fun `concurrent recovery for the same generation is rejected`() {
        val entry = JournalEntry(
            operationId = "rec-6",
            workspaceId = "ws-1",
            generationId = generationId,
            operationType = JournalOperationType.DPKG_RECOVERY,
            state = JournalState.PLANNED,
            startedAt = Instant.ofEpochMilli(1_700_000_000_000L).toString(),
            updatedAt = Instant.ofEpochMilli(1_700_000_000_000L).toString()
        )
        assertTrue(manager.journal.create(entry) is TransactionJournal.CreateResult.Created)
        assertTrue(
            manager.journal.transition("rec-6", 1, JournalState.RUNNING)
                is TransactionJournal.TransitionResult.Success
        )

        // A live writer holds the operation lock; this is not an abandoned
        // entry and must not be reclassified as INTERRUPTED.
        val lock = WorkspaceLock(File(manager.store.journalDir, "rec-6.lock"))
        assertTrue(lock.tryAcquire())
        try {
            val runner = FakeRunner(auditOutputs = ArrayDeque(listOf(0 to "")))
            val result = coordinator(runner, emptyList()).recover(request(null))
            assertEquals(DpkgRecoveryStatus.CONCURRENT_RECOVERY, result.status)
            assertTrue(runner.commands.isEmpty())
        } finally {
            lock.close()
        }
    }

    @Test
    fun `interrupted recovery requires explicit resume and then completes`() {
        val entry = JournalEntry(
            operationId = "rec-7",
            workspaceId = "ws-1",
            generationId = generationId,
            operationType = JournalOperationType.DPKG_RECOVERY,
            state = JournalState.PLANNED,
            startedAt = Instant.ofEpochMilli(1_700_000_000_000L).toString(),
            updatedAt = Instant.ofEpochMilli(1_700_000_000_000L).toString()
        )
        assertTrue(manager.journal.create(entry) is TransactionJournal.CreateResult.Created)
        assertTrue(
            manager.journal.transition("rec-7", 1, JournalState.RUNNING)
                is TransactionJournal.TransitionResult.Success
        )

        val runner = FakeRunner(auditOutputs = ArrayDeque(listOf(0 to "")))
        val coordinator = coordinator(runner, emptyList())
        val interrupted = coordinator.recover(request(null))
        assertEquals(DpkgRecoveryStatus.INTERRUPTED_PREVIOUS, interrupted.status)
        assertTrue(runner.commands.isEmpty())

        val resumed = coordinator.recover(
            request("rec-7").copy(resumeInterrupted = true)
        )
        assertEquals(DpkgRecoveryStatus.HEALTHY, resumed.status)
        assertEquals(JournalState.COMPLETED, resumed.journalState)
        assertEquals(listOf(DpkgRecoveryCoordinator.AUDIT), runner.commands)
    }

    @Test
    fun `half-installed package requires manual intervention even with consent`() {
        writeStatus("Status: install ok half-installed\n")
        val runner = FakeRunner(auditOutputs = ArrayDeque(listOf(0 to "")))
        val result = coordinator(runner, emptyList()).recover(
            request("rec-8").copy(allowRepair = true)
        )

        assertEquals(DpkgRecoveryStatus.MANUAL_INTERVENTION_REQUIRED, result.status)
        assertTrue(result.proposedCommands.isNotEmpty())
        assertFalse(result.recoveryPerformed)
        assertEquals(listOf(DpkgRecoveryCoordinator.AUDIT), runner.commands)
    }

    @Test
    fun `pending triggers can be repaired only with explicit consent`() {
        writeStatus("Status: install ok installed\nTriggers-Pending: /usr/bin/pkg\n")
        val runner = FakeRunner(
            auditOutputs = ArrayDeque(listOf(0 to "pending triggers", 0 to ""))
        )
        val result = coordinator(runner, emptyList()).recover(
            request("rec-9").copy(allowRepair = true)
        )

        assertEquals(DpkgRecoveryStatus.RECOVERED, result.status)
        assertEquals(JournalState.RECOVERED, result.journalState)
        assertEquals(
            listOf(
                DpkgRecoveryCoordinator.AUDIT,
                DpkgRecoveryCoordinator.CONFIGURE_PENDING,
                DpkgRecoveryCoordinator.AUDIT
            ),
            runner.commands
        )
        assertTrue(result.recoveryPerformed)
    }

    @Test
    fun `forced or broad repair commands are never executed`() {
        writeStatus("Status: install ok installed\nTriggers-Pending: /usr/bin/pkg\n")
        val runner = FakeRunner(auditOutputs = ArrayDeque(listOf(0 to "pending triggers")))
        val result = coordinator(runner, emptyList()).recover(
            request("rec-10").copy(
                allowRepair = true,
                repairCommand = listOf("dpkg", "--force-all")
            )
        )

        assertEquals(DpkgRecoveryStatus.MANUAL_INTERVENTION_REQUIRED, result.status)
        assertEquals(listOf(DpkgRecoveryCoordinator.AUDIT), runner.commands)
        assertFalse(result.recoveryPerformed)
    }

    @Test
    fun `non active generation is rejected before any command`() {
        val current = (manager.generation("ws-1") as GenerationRead.Valid).record
        assertNull(
            manager.store.writeGeneration(current.copy(status = GenerationStatus.PENDING))
        )
        val runner = FakeRunner(auditOutputs = ArrayDeque(listOf(0 to "")))
        val result = coordinator(runner, emptyList()).recover(request("rec-pending"))
        assertEquals(DpkgRecoveryStatus.GENERATION_MISMATCH, result.status)
        assertTrue(result.reason.contains("PENDING"))
        assertTrue(runner.commands.isEmpty())
    }

    @Test
    fun `a lock that appears before repair stops the command`() {
        writeStatus("Status: install ok installed\nTriggers-Pending: /usr/bin/pkg\n")
        val live = listOf(
            DpkgLockSafety.ProcessSnapshot(
                pid = 77,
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
        var probes = 0
        val lockSafety = DpkgLockSafety(
            inventory = object : DpkgLockSafety.ProcessInventory {
                override fun snapshot(rootfs: Path): List<DpkgLockSafety.ProcessSnapshot>? {
                    probes++
                    return if (probes == 1) emptyList() else live
                }

                override fun openFileHolders(target: Path): Set<Int> = emptySet()
            },
            currentUid = 1000
        )
        val runner = FakeRunner(
            auditOutputs = ArrayDeque(listOf(0 to "pending triggers", 0 to ""))
        )
        val result = DpkgRecoveryCoordinator(
            store = manager.store,
            journal = manager.journal,
            lockSafety = lockSafety,
            clock = { 1_700_000_000_000L },
            runner = runner
        ).recover(request("rec-lock-race").copy(allowRepair = true))

        assertEquals(DpkgRecoveryStatus.DEFERRED_LOCK_LIVE, result.status)
        assertEquals(listOf(DpkgRecoveryCoordinator.AUDIT), runner.commands)
        assertFalse(result.recoveryPerformed)
        assertEquals(JournalState.MANUAL_INTERVENTION_REQUIRED, result.journalState)
        assertTrue(result.reason.contains("no command was run"))
        assertTrue(probes >= 2)
    }

    @Test
    fun `recovery pending requires explicit resume and then completes`() {
        val entry = JournalEntry(
            operationId = "rec-12",
            workspaceId = "ws-1",
            generationId = generationId,
            operationType = JournalOperationType.DPKG_RECOVERY,
            state = JournalState.PLANNED,
            startedAt = Instant.ofEpochMilli(1_700_000_000_000L).toString(),
            updatedAt = Instant.ofEpochMilli(1_700_000_000_000L).toString()
        )
        assertTrue(manager.journal.create(entry) is TransactionJournal.CreateResult.Created)
        assertTrue(
            manager.journal.transition("rec-12", 1, JournalState.RUNNING)
                is TransactionJournal.TransitionResult.Success
        )
        assertTrue(
            manager.journal.transition("rec-12", 2, JournalState.RECOVERY_PENDING)
                is TransactionJournal.TransitionResult.Success
        )

        val runner = FakeRunner(auditOutputs = ArrayDeque(listOf(0 to "")))
        val coordinator = coordinator(runner, emptyList())
        val blocked = coordinator.recover(request(null))
        assertEquals(DpkgRecoveryStatus.INTERRUPTED_PREVIOUS, blocked.status)
        assertTrue(blocked.reason.contains("RECOVERY_PENDING"))
        assertTrue(runner.commands.isEmpty())

        val resumed = coordinator.recover(
            request("rec-12").copy(resumeInterrupted = true)
        )
        assertEquals(DpkgRecoveryStatus.HEALTHY, resumed.status)
        assertEquals(JournalState.COMPLETED, resumed.journalState)
        assertEquals(listOf(DpkgRecoveryCoordinator.AUDIT), runner.commands)
    }

    @Test
    fun `command facts record argv exit timeout and output digest`() {
        val runner = FakeRunner(auditOutputs = ArrayDeque(listOf(0 to "")))
        val result = coordinator(runner, emptyList()).recover(request("rec-13"))
        assertEquals(DpkgRecoveryStatus.HEALTHY, result.status)

        val entry = (manager.journal.read("rec-13") as TransactionJournal.ReadResult.Valid).entry
        val facts = entry.facts.associate { it.key to it.value }
        assertEquals("dpkg --audit", facts["dpkg-audit.argv"])
        assertEquals("0", facts["dpkg-audit.exit"])
        assertEquals("false", facts["dpkg-audit.timedOut"])
        assertEquals(64, facts["dpkg-audit.outputSha256"]?.length)
        assertTrue(facts.containsKey("dpkg-audit.startedAt"))
        assertTrue(facts.containsKey("dpkg-audit.finishedAt"))
    }

    @Test
    fun `legacy workspace and missing manifest defer without commands`() {
        val legacyWorkspace = temporary.newFolder("legacy")
        val legacyRoot = File(legacyWorkspace, "rootfs").apply { mkdirs() }
        writeStatus("Status: install ok installed\n", legacyRoot)
        val legacyManager = RootfsIntegrityManager(legacyWorkspace)
        val runner = FakeRunner(auditOutputs = ArrayDeque(listOf(0 to "")))
        val legacy = DpkgRecoveryCoordinator(
            legacyManager.store,
            legacyManager.journal,
            lockSafety(emptyList()),
            clock = { 1_700_000_000_000L },
            runner = runner
        ).recover(
            DpkgRecoveryCoordinator.Request("legacy", legacyRoot)
        )
        assertEquals(DpkgRecoveryStatus.DEFERRED_LEGACY, legacy.status)

        assertTrue(manager.store.manifestFile.delete())
        val missing = coordinator(runner, emptyList()).recover(request("rec-11"))
        assertEquals(DpkgRecoveryStatus.DEFERRED_MANIFEST_MISSING, missing.status)
        assertTrue(runner.commands.isEmpty())
    }

    // ── hardening ───────────────────────────────────────────────

    @Test
    fun `request for a foreign rootfs is rejected before any command`() {
        val foreign = File(temporary.newFolder("foreign"), "rootfs").apply { mkdirs() }
        writeGuestFile(foreign, "var/lib/dpkg/status", "Package: pkg\nStatus: install ok installed\n")
        val runner = FakeRunner(auditOutputs = ArrayDeque(listOf(0 to "")))
        val result = coordinator(runner, emptyList()).recover(
            request("rec-rootfs").copy(rootfs = foreign)
        )

        assertEquals(DpkgRecoveryStatus.ROOTFS_MISMATCH, result.status)
        assertTrue(result.reason.contains("rootfs"))
        assertTrue(runner.commands.isEmpty())
        assertNull(result.journalState)
    }

    @Test
    fun `a symlink resolving to the canonical rootfs is accepted`() {
        val linked = File(temporary.root, "linked-rootfs")
        java.nio.file.Files.createSymbolicLink(linked.toPath(), rootfs.toPath())
        val runner = FakeRunner(auditOutputs = ArrayDeque(listOf(0 to "")))
        val result = coordinator(runner, emptyList()).recover(
            request("rec-symlink").copy(rootfs = linked)
        )

        // Identity is canonical, not literal: a link that resolves to this
        // workspace's rootfs describes the same tree and is not a foreign
        // rootfs. The service layer still refuses to *start* from a
        // non-canonical path; this check is defence in depth.
        assertEquals(DpkgRecoveryStatus.HEALTHY, result.status)
        assertEquals(listOf(DpkgRecoveryCoordinator.AUDIT), runner.commands)
    }

    @Test
    fun `a live package operation blocks recovery even with no native lock`() {
        createRecoveryEntry("pkg-live", JournalState.RUNNING, JournalOperationType.PACKAGE_OPERATION)

        // The writer holds the operation lock, so reconciliation must not
        // reclassify the entry: it is a live concurrent operation.
        val lock = WorkspaceLock(File(manager.store.journalDir, "pkg-live.lock"))
        assertTrue(lock.tryAcquire())
        try {
            val runner = FakeRunner(auditOutputs = ArrayDeque(listOf(0 to "")))
            val result = coordinator(runner, emptyList()).recover(request("rec-pkg-live"))

            assertEquals(DpkgRecoveryStatus.PACKAGE_OPERATION_ACTIVE, result.status)
            assertEquals("pkg-live", result.operationId)
            assertEquals(JournalState.RUNNING, result.journalState)
            assertTrue(runner.commands.isEmpty())
        } finally {
            lock.close()
        }
    }

    @Test
    fun `a planned package operation blocks recovery as an active operation`() {
        createRecoveryEntry("pkg-planned", JournalState.PLANNED, JournalOperationType.PACKAGE_OPERATION)

        val lock = WorkspaceLock(File(manager.store.journalDir, "pkg-planned.lock"))
        assertTrue(lock.tryAcquire())
        try {
            val runner = FakeRunner(auditOutputs = ArrayDeque(listOf(0 to "")))
            val result = coordinator(runner, emptyList()).recover(request("rec-pkg-planned"))

            assertEquals(DpkgRecoveryStatus.PACKAGE_OPERATION_ACTIVE, result.status)
            assertEquals(JournalState.PLANNED, result.journalState)
            assertTrue(runner.commands.isEmpty())
        } finally {
            lock.close()
        }
    }

    @Test
    fun `a dead package operation writer is reconciled and does not block`() {
        createRecoveryEntry("pkg-dead", JournalState.RUNNING, JournalOperationType.PACKAGE_OPERATION)

        val runner = FakeRunner(auditOutputs = ArrayDeque(listOf(0 to "")))
        val result = coordinator(runner, emptyList()).recover(request("rec-pkg-dead"))

        assertEquals(DpkgRecoveryStatus.HEALTHY, result.status)
        assertEquals(listOf(DpkgRecoveryCoordinator.AUDIT), runner.commands)
        val reconciled =
            (manager.journal.read("pkg-dead") as TransactionJournal.ReadResult.Valid).entry
        assertEquals(JournalState.INTERRUPTED, reconciled.state)
    }

    @Test
    fun `an interrupted package operation is a recovery trigger not a blocker`() {
        createRecoveryEntry(
            "pkg-interrupted",
            JournalState.INTERRUPTED,
            JournalOperationType.PACKAGE_OPERATION
        )

        val runner = FakeRunner(auditOutputs = ArrayDeque(listOf(0 to "")))
        val result = coordinator(runner, emptyList()).recover(request("rec-after-pkg"))

        assertEquals(DpkgRecoveryStatus.HEALTHY, result.status)
        assertEquals(listOf(DpkgRecoveryCoordinator.AUDIT), runner.commands)
    }

    @Test
    fun `a package operation recording another rootfs identity is rejected`() {
        val entry = JournalEntry(
            operationId = "pkg-foreign",
            workspaceId = "ws-1",
            generationId = generationId,
            operationType = JournalOperationType.PACKAGE_OPERATION,
            state = JournalState.RUNNING,
            startedAt = Instant.ofEpochMilli(1_700_000_000_000L).toString(),
            updatedAt = Instant.ofEpochMilli(1_700_000_000_000L).toString(),
            facts = listOf(JournalFact("rootfs", "/somewhere/else/rootfs"))
        )
        assertTrue(manager.journal.create(entry) is TransactionJournal.CreateResult.Created)

        val runner = FakeRunner(auditOutputs = ArrayDeque(listOf(0 to "")))
        val result = coordinator(runner, emptyList()).recover(request("rec-pkg-foreign"))

        assertEquals(DpkgRecoveryStatus.ROOTFS_MISMATCH, result.status)
        assertTrue(runner.commands.isEmpty())
    }

    @Test
    fun `a package operation from another generation does not block this one`() {
        createRecoveryEntry(
            "pkg-old-gen",
            JournalState.RUNNING,
            JournalOperationType.PACKAGE_OPERATION,
            generation = "gen-previous"
        )

        val runner = FakeRunner(auditOutputs = ArrayDeque(listOf(0 to "")))
        val result = coordinator(runner, emptyList()).recover(request("rec-old-gen"))

        assertEquals(DpkgRecoveryStatus.HEALTHY, result.status)
        assertEquals(listOf(DpkgRecoveryCoordinator.AUDIT), runner.commands)
    }

    @Test
    fun `a planned recovery entry abandoned by a dead writer is reconciled`() {
        createRecoveryEntry("rec-planned", JournalState.PLANNED, JournalOperationType.DPKG_RECOVERY)

        val runner = FakeRunner(auditOutputs = ArrayDeque(listOf(0 to "")))
        val result = coordinator(runner, emptyList()).recover(request(null))

        assertEquals(DpkgRecoveryStatus.INTERRUPTED_PREVIOUS, result.status)
        assertTrue(runner.commands.isEmpty())
        val reconciled =
            (manager.journal.read("rec-planned") as TransactionJournal.ReadResult.Valid).entry
        assertEquals(JournalState.INTERRUPTED, reconciled.state)
    }

    @Test
    fun `a timed out audit is never reported healthy and never repaired`() {
        writeStatus("Status: install ok installed\nTriggers-Pending: /usr/bin/pkg\n")
        val runner = FakeRunner(auditOutputs = ArrayDeque(listOf(0 to "")), auditTimedOut = true)
        val result = coordinator(runner, emptyList()).recover(
            request("rec-timeout").copy(allowRepair = true)
        )

        assertEquals(DpkgRecoveryStatus.MANUAL_INTERVENTION_REQUIRED, result.status)
        assertTrue(result.reason.contains("timed out"))
        assertFalse(result.recoveryPerformed)
        assertEquals(listOf(DpkgRecoveryCoordinator.AUDIT), runner.commands)
        assertTrue(result.findings.any { it.contains("timed out") })
    }

    @Test
    fun `a non zero audit exit is never repaired`() {
        writeStatus("Status: install ok installed\nTriggers-Pending: /usr/bin/pkg\n")
        val runner = FakeRunner(auditOutputs = ArrayDeque(listOf(2 to "dpkg: error")))
        val result = coordinator(runner, emptyList()).recover(
            request("rec-audit-fail").copy(allowRepair = true)
        )

        assertEquals(DpkgRecoveryStatus.MANUAL_INTERVENTION_REQUIRED, result.status)
        assertTrue(result.reason.contains("exited 2"))
        assertEquals(listOf(DpkgRecoveryCoordinator.AUDIT), runner.commands)
        assertFalse(result.recoveryPerformed)
    }

    private fun createRecoveryEntry(
        operationId: String,
        state: JournalState,
        type: JournalOperationType,
        generation: String = generationId
    ) {
        val entry = JournalEntry(
            operationId = operationId,
            workspaceId = "ws-1",
            generationId = generation,
            operationType = type,
            state = state,
            startedAt = Instant.ofEpochMilli(1_700_000_000_000L).toString(),
            updatedAt = Instant.ofEpochMilli(1_700_000_000_000L).toString()
        )
        assertTrue(
            "could not create $operationId",
            manager.journal.create(entry) is TransactionJournal.CreateResult.Created
        )
    }

    private fun coordinator(
        runner: DpkgCommandRunner,
        snapshots: List<DpkgLockSafety.ProcessSnapshot>?
    ): DpkgRecoveryCoordinator = DpkgRecoveryCoordinator(
        store = manager.store,
        journal = manager.journal,
        lockSafety = lockSafety(snapshots),
        clock = { 1_700_000_000_000L },
        runner = runner
    )

    private fun lockSafety(
        snapshots: List<DpkgLockSafety.ProcessSnapshot>?
    ): DpkgLockSafety = DpkgLockSafety(
        inventory = object : DpkgLockSafety.ProcessInventory {
            override fun snapshot(rootfs: Path): List<DpkgLockSafety.ProcessSnapshot>? = snapshots
            override fun openFileHolders(target: Path): Set<Int> = emptySet()
        },
        currentUid = 1000
    )

    private fun request(operationId: String?): DpkgRecoveryCoordinator.Request =
        DpkgRecoveryCoordinator.Request(
            workspaceId = "ws-1",
            rootfs = rootfs,
            operationId = operationId
        )

    private fun writeStatus(statusLine: String, root: File = rootfs) {
        writeGuestFile(
            root,
            "var/lib/dpkg/status",
            "Package: pkg\n$statusLine" + "Version: 1.0\n\n"
        )
    }

    private class FakeRunner(
        private val auditOutputs: ArrayDeque<Pair<Int, String>>,
        private val auditTimedOut: Boolean = false
    ) : DpkgCommandRunner {
        val commands = mutableListOf<List<String>>()

        override fun run(
            workspaceId: String,
            rootfs: File,
            command: List<String>,
            timeoutSeconds: Long
        ): DpkgCommandRecord {
            commands += command
            val (exit, output) = if (command == DpkgRecoveryCoordinator.AUDIT) {
                if (auditOutputs.isEmpty()) 0 to "" else auditOutputs.removeAt(0)
            } else {
                0 to ""
            }
            return DpkgCommandRecord(
                command = command,
                exitCode = exit,
                output = output,
                startedAt = Instant.ofEpochMilli(1_700_000_000_000L).toString(),
                finishedAt = Instant.ofEpochMilli(1_700_000_001_000L).toString(),
                timedOut = auditTimedOut && command == DpkgRecoveryCoordinator.AUDIT
            )
        }
    }
}
