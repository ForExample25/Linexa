package com.fem.linexa.service.rootfs.integrity

import java.io.File
import java.nio.file.Files
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Transaction journal foundation: explicit transitions, corruption handling,
 * duplicate/replay behavior, interrupted recovery, and path containment.
 */
class TransactionJournalTest {

    @get:Rule
    val temporary = TemporaryFolder()

    private lateinit var workspace: File
    private lateinit var store: RootfsIntegrityStore
    private lateinit var journal: TransactionJournal

    @Before
    fun setUp() {
        workspace = temporary.newFolder("ws")
        store = RootfsIntegrityStore(workspace)
        journal = TransactionJournal(store)
        assertNull(store.ensureLayout())
    }

    @Test
    fun `valid transitions advance revision and record previous state`() {
        val created = journal.create(entry()) as TransactionJournal.CreateResult.Created
        assertEquals(JournalState.PLANNED, created.entry.state)
        assertEquals(1, created.entry.revision)

        val running = journal.transition(
            "op-1",
            created.entry.revision,
            JournalState.RUNNING
        )
        assertTrue(running is TransactionJournal.TransitionResult.Success)
        val runningEntry = (running as TransactionJournal.TransitionResult.Success).entry
        assertEquals(JournalState.RUNNING, runningEntry.state)
        assertEquals(JournalState.PLANNED, runningEntry.previousState)
        assertEquals(2, runningEntry.revision)

        val completed = journal.transition(
            "op-1",
            runningEntry.revision,
            JournalState.COMPLETED
        )
        assertTrue(completed is TransactionJournal.TransitionResult.Success)
        val completedEntry = (completed as TransactionJournal.TransitionResult.Success).entry
        assertEquals(JournalState.COMPLETED, completedEntry.state)
        assertEquals(3, completedEntry.revision)

        val terminal = journal.transition(
            "op-1",
            completedEntry.revision,
            JournalState.RUNNING
        )
        assertTrue(terminal is TransactionJournal.TransitionResult.Terminal)
    }

    @Test
    fun `invalid transition and stale revision are rejected`() {
        journal.create(entry("op-2"))
        val running = journal.transition("op-2", 1, JournalState.RUNNING)
        assertTrue(running is TransactionJournal.TransitionResult.Success)
        val revision = (running as TransactionJournal.TransitionResult.Success).entry.revision

        val invalid = journal.transition("op-2", revision, JournalState.PLANNED)
        assertTrue(invalid is TransactionJournal.TransitionResult.InvalidTransition)

        val stale = journal.transition("op-2", 1, JournalState.COMPLETED)
        assertTrue(stale is TransactionJournal.TransitionResult.RevisionMismatch)
    }

    @Test
    fun `duplicate replay is idempotent and conflicting content is rejected`() {
        val first = journal.create(entry("op-3"))
        assertTrue(first is TransactionJournal.CreateResult.Created)
        val replay = journal.create(entry("op-3"))
        assertTrue(replay is TransactionJournal.CreateResult.Duplicate)
        assertEquals(
            (first as TransactionJournal.CreateResult.Created).entry.payloadSha256,
            (replay as TransactionJournal.CreateResult.Duplicate).entry.payloadSha256
        )

        val conflict = journal.create(entry("op-3", generation = "gen-2"))
        assertTrue(conflict is TransactionJournal.CreateResult.Conflict)
    }

    @Test
    fun `corrupt journal entry is reported and never overwritten`() {
        val file = store.journalFile("op-4")
        assertNotNull(file)
        Files.write(file!!.toPath(), "not json".toByteArray())

        val read = journal.read("op-4")
        assertTrue(read is TransactionJournal.ReadResult.Corrupt)
        val transition = journal.transition("op-4", 1, JournalState.RUNNING)
        assertTrue(transition is TransactionJournal.TransitionResult.Corrupt)
    }

    @Test
    fun `abandoned running operation is marked interrupted`() {
        journal.create(entry("op-5"))
        val running = journal.transition("op-5", 1, JournalState.RUNNING)
        assertTrue(running is TransactionJournal.TransitionResult.Success)

        val recovered = journal.recoverInterrupted("ws-1")
        assertEquals(1, recovered.size)
        assertEquals("op-5", recovered.first().operationId)
        assertEquals(JournalState.INTERRUPTED, recovered.first().state)
        assertEquals("PROCESS_TERMINATED", recovered.first().failure?.code)
    }

    @Test
    fun `operation whose lock is held is not declared interrupted`() {
        journal.create(entry("op-6"))
        val running = journal.transition("op-6", 1, JournalState.RUNNING)
        assertTrue(running is TransactionJournal.TransitionResult.Success)

        val lock = WorkspaceLock(File(store.journalDir, "op-6.lock"))
        assertTrue(lock.tryAcquire())
        try {
            val recovered = journal.recoverInterrupted("ws-1")
            assertTrue(recovered.isEmpty())
            val read = journal.read("op-6")
            assertTrue(read is TransactionJournal.ReadResult.Valid)
            assertEquals(
                JournalState.RUNNING,
                (read as TransactionJournal.ReadResult.Valid).entry.state
            )
        } finally {
            lock.close()
        }
    }

    @Test
    fun `non canonical bytes and a mismatched payload digest are corrupt`() {
        journal.create(entry("op-7"))
        val file = store.journalFile("op-7")!!
        val original = file.readBytes()

        file.writeText(String(original).replaceFirst("{", "{ "))
        val nonCanonical = journal.read("op-7")
        assertTrue(nonCanonical is TransactionJournal.ReadResult.Corrupt)
        assertTrue(
            (nonCanonical as TransactionJournal.ReadResult.Corrupt).reason.contains("not canonical")
        )

        val decoded = JournalCodec.decode(original)!!
        file.writeBytes(JournalCodec.encode(decoded.copy(payloadSha256 = "0".repeat(64))))
        val tampered = journal.read("op-7")
        assertTrue(tampered is TransactionJournal.ReadResult.Corrupt)
        assertTrue(
            (tampered as TransactionJournal.ReadResult.Corrupt).reason.contains("payload digest")
        )
        assertTrue(
            journal.transition("op-7", 1, JournalState.RUNNING)
                is TransactionJournal.TransitionResult.Corrupt
        )
    }

    @Test
    fun `schema state and fact validation rejects malformed entries`() {
        assertTrue(
            journal.create(entry("op-8").copy(schemaVersion = 2))
                is TransactionJournal.CreateResult.Failure
        )
        assertTrue(
            journal.create(entry("op-8").copy(previousState = JournalState.COMPLETED))
                is TransactionJournal.CreateResult.Failure
        )
        assertTrue(
            journal.create(
                entry("op-8").copy(facts = listOf(JournalFact("bad", "nul\u0000byte")))
            ) is TransactionJournal.CreateResult.Failure
        )
        assertTrue(
            journal.create(
                entry("op-8").copy(failure = JournalFailure("", "message"))
            ) is TransactionJournal.CreateResult.Failure
        )
        assertTrue(journal.read("op-8") is TransactionJournal.ReadResult.Missing)
    }

    @Test
    fun `recovery pending can be resumed through recovering to recovered`() {
        journal.create(entry("op-9"))
        val running = journal.transition("op-9", 1, JournalState.RUNNING)
        assertTrue(running is TransactionJournal.TransitionResult.Success)
        val pending = journal.transition(
            "op-9",
            (running as TransactionJournal.TransitionResult.Success).entry.revision,
            JournalState.RECOVERY_PENDING
        )
        assertTrue(pending is TransactionJournal.TransitionResult.Success)
        val recovering = journal.transition(
            "op-9",
            (pending as TransactionJournal.TransitionResult.Success).entry.revision,
            JournalState.RECOVERING
        )
        assertTrue(recovering is TransactionJournal.TransitionResult.Success)
        val recovered = journal.transition(
            "op-9",
            (recovering as TransactionJournal.TransitionResult.Success).entry.revision,
            JournalState.RECOVERED
        )
        assertTrue(recovered is TransactionJournal.TransitionResult.Success)
        assertEquals(
            JournalState.RECOVERED,
            (recovered as TransactionJournal.TransitionResult.Success).entry.state
        )
    }

    @Test
    fun `concurrent transitions cannot both commit the same revision`() {
        journal.create(entry("op-10"))
        val start = java.util.concurrent.CountDownLatch(1)
        val pool = java.util.concurrent.Executors.newFixedThreadPool(2)
        try {
            val futures = (1..2).map {
                pool.submit<TransactionJournal.TransitionResult> {
                    start.await()
                    journal.transition("op-10", 1, JournalState.RUNNING)
                }
            }
            start.countDown()
            val results = futures.map { it.get(60, java.util.concurrent.TimeUnit.SECONDS) }
            assertEquals(
                1,
                results.count { it is TransactionJournal.TransitionResult.Success }
            )
            assertTrue(
                results.any {
                    it is TransactionJournal.TransitionResult.RevisionMismatch ||
                        it is TransactionJournal.TransitionResult.Concurrent
                }
            )
        } finally {
            pool.shutdownNow()
        }
        val read = journal.read("op-10")
        assertTrue(read is TransactionJournal.ReadResult.Valid)
        assertEquals(2, (read as TransactionJournal.ReadResult.Valid).entry.revision)
    }

    @Test
    fun `journal path policy rejects traversal and keeps cleanup inside disposable roots`() {
        assertNotNull(JournalPathPolicy.validate("../rootfs"))
        assertNotNull(JournalPathPolicy.validate("/etc/passwd"))
        assertNotNull(JournalPathPolicy.validate("a/../b"))
        assertNotNull(JournalPathPolicy.validate("a/./b"))
        assertNull(JournalPathPolicy.validate(".staging-rootfs/abc"))
        assertFalse(JournalPathPolicy.isCleanupEligible("rootfs"))
        assertFalse(JournalPathPolicy.isCleanupEligible("rootfs/etc/passwd"))
        assertTrue(JournalPathPolicy.isCleanupEligible(".staging-rootfs/abc"))

        val staging = File(workspace, ".staging-rootfs/abc")
        assertTrue(staging.mkdirs())
        assertNotNull(JournalPathPolicy.resolveForCleanup(workspace, ".staging-rootfs/abc"))
        assertNull(JournalPathPolicy.resolveForCleanup(workspace, ".staging-rootfs/../rootfs"))
        assertNull(JournalPathPolicy.resolveForCleanup(workspace, "rootfs"))

        val outside = temporary.newFolder("outside")
        val link = File(workspace, ".staging-rootfs/link")
        Files.createSymbolicLink(link.toPath(), outside.toPath())
        assertNull(JournalPathPolicy.resolveForCleanup(workspace, ".staging-rootfs/link"))
    }

    private fun entry(
        operationId: String = "op-1",
        generation: String? = "gen-1"
    ): JournalEntry = JournalEntry(
        operationId = operationId,
        workspaceId = "ws-1",
        generationId = generation,
        operationType = JournalOperationType.DPKG_RECOVERY,
        state = JournalState.PLANNED,
        startedAt = Instant.ofEpochMilli(1_700_000_000_000L).toString(),
        updatedAt = Instant.ofEpochMilli(1_700_000_000_000L).toString()
    )
}
