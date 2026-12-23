package com.fem.linexa.service.rootfs.integrity

import com.fem.linexa.domain.packagemanager.PackageOperationOutcome
import java.io.File
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * durable package-operation journal: generation capture, terminal
 * outcomes, duplicate completion, live-writer protection, abandoned-entry
 * reconciliation, and the type filter that keeps non-package journal entries
 * untouched.
 */
class PackageOperationJournalTest {

    @get:Rule
    val temporary = TemporaryFolder()

    private lateinit var workspace: File
    private lateinit var store: RootfsIntegrityStore
    private lateinit var journal: PackageOperationJournal

    @Before
    fun setUp() {
        workspace = temporary.newFolder("ws1")
        store = RootfsIntegrityStore(workspace)
        journal = PackageOperationJournal()
        assertNull(store.ensureLayout())
    }

    private fun writeGeneration(id: String) {
        assertNull(
            store.writeGeneration(
                GenerationRecord(
                    workspaceId = "ws1",
                    generationId = id,
                    source = GenerationSource.INSTALL,
                    status = GenerationStatus.ACTIVE,
                    createdAt = Instant.now().toString()
                )
            )
        )
    }

    private fun entries(): List<JournalEntry> = TransactionJournal(store)
        .list()
        .mapNotNull { (it as? TransactionJournal.ReadResult.Valid)?.entry }

    @Test
    fun `begin records a RUNNING package operation against the current generation`() {
        writeGeneration("gen-1")
        val handle = journal.begin(
            workspaceBase = workspace,
            workspaceId = "ws1",
            rootfsKey = "/canonical/rootfs",
            uiOperationId = "ui-op-1",
            command = "apt-get install -y curl"
        )
        assertNotNull(handle)
        val entry = entries().single()
        assertEquals(JournalOperationType.PACKAGE_OPERATION, entry.operationType)
        assertEquals(JournalState.RUNNING, entry.state)
        assertEquals("gen-1", entry.generationId)
        val facts = entry.facts.associate { it.key to it.value }
        assertEquals("/canonical/rootfs", facts["rootfs"])
        assertEquals("ui-op-1", facts["ui_operation_id"])
        assertEquals("apt-get", facts["package_manager"])
        handle!!.close()
    }

    @Test
    fun `completion is recorded exactly once`() {
        writeGeneration("gen-1")
        val handle = journal.begin(workspace, "ws1", "/rootfs", "ui-op", "apt-get update")!!
        assertEquals(JournalState.COMPLETED, handle.finish(PackageOperationOutcome.COMPLETED, 0))
        assertNull("a duplicate finish must be ignored", handle.finish(PackageOperationOutcome.FAILED, 1))
        val entry = entries().single()
        assertEquals(JournalState.COMPLETED, entry.state)
        assertEquals(2, entry.revision)
    }

    @Test
    fun `cancelled and timed-out outcomes are ABORTED with distinct failure codes`() {
        writeGeneration("gen-1")
        val cancelled = journal.begin(workspace, "ws1", "/rootfs", "ui-1", "apt-get update")!!
        cancelled.finish(PackageOperationOutcome.CANCELLED, -1)
        val timeout = journal.begin(workspace, "ws1", "/rootfs", "ui-2", "apt-get update")!!
        timeout.finish(PackageOperationOutcome.TIMED_OUT, -1)

        val byUi = entries().associateBy { entry ->
            entry.facts.first { it.key == "ui_operation_id" }.value
        }
        assertEquals(JournalState.ABORTED, byUi.getValue("ui-1").state)
        assertEquals("CANCELLED_BY_USER", byUi.getValue("ui-1").failure?.code)
        assertEquals(JournalState.ABORTED, byUi.getValue("ui-2").state)
        assertEquals("TIMEOUT", byUi.getValue("ui-2").failure?.code)
    }

    @Test
    fun `a live writer prevents reconciliation from mislabelling the operation`() {
        writeGeneration("gen-1")
        val handle = journal.begin(workspace, "ws1", "/rootfs", "ui-op", "apt-get update")!!
        assertTrue("a live writer holds the operation lock", journal.reconcile(workspace, "ws1").isEmpty())
        assertEquals(JournalState.RUNNING, entries().single().state)

        handle.close()
        val recovered = journal.reconcile(workspace, "ws1")
        assertEquals(1, recovered.size)
        val entry = entries().single()
        assertEquals(JournalState.INTERRUPTED, entry.state)
        assertEquals("PROCESS_TERMINATED", entry.failure?.code)
    }

    @Test
    fun `reconciliation only touches PACKAGE_OPERATION entries`() {
        writeGeneration("gen-1")
        val now = Instant.now().toString()
        val import = JournalEntry(
            operationId = "import-op",
            workspaceId = "ws1",
            operationType = JournalOperationType.IMPORT,
            state = JournalState.RUNNING,
            startedAt = now,
            updatedAt = now
        )
        assertTrue(
            TransactionJournal(store).create(import) is TransactionJournal.CreateResult.Created
        )
        val handle = journal.begin(workspace, "ws1", "/rootfs", "ui-op", "apt-get update")!!
        handle.close()

        val recovered = journal.reconcile(workspace, "ws1")
        assertEquals(1, recovered.size)
        val byType = entries().associateBy { it.operationType }
        assertEquals(JournalState.INTERRUPTED, byType.getValue(JournalOperationType.PACKAGE_OPERATION).state)
        assertEquals(
            "a non-package operation is never claimed by package reconciliation",
            JournalState.RUNNING,
            byType.getValue(JournalOperationType.IMPORT).state
        )
    }

    @Test
    fun `a generation replacement does not rewrite the generation the operation started against`() {
        writeGeneration("gen-1")
        val handle = journal.begin(workspace, "ws1", "/rootfs", "ui-op", "apt-get update")!!
        handle.close()
        writeGeneration("gen-2")

        assertEquals(1, journal.reconcile(workspace, "ws1").size)
        val entry = entries().single()
        assertEquals("gen-1", entry.generationId)
        assertEquals(JournalState.INTERRUPTED, entry.state)
    }

    @Test
    fun `duplicate registrations get distinct journal identities and both can finish`() {
        writeGeneration("gen-1")
        val first = journal.begin(workspace, "ws1", "/rootfs", "ui-1", "apt-get update")!!
        val second = journal.begin(workspace, "ws1", "/rootfs", "ui-2", "apt-get update")!!
        assertNotEquals(first.operationId, second.operationId)
        assertEquals(2, entries().size)

        first.finish(PackageOperationOutcome.COMPLETED, 0)
        second.finish(PackageOperationOutcome.FAILED, 100)
        val states = entries().associate { it.operationId to it.state }
        assertEquals(JournalState.COMPLETED, states.getValue(first.operationId))
        assertEquals(JournalState.FAILED, states.getValue(second.operationId))
    }

    @Test
    fun `reconciliation without a journal directory is a no-op`() {
        val fresh = temporary.newFolder("no-journal")
        assertTrue(PackageOperationJournal().reconcile(fresh, "ws1").isEmpty())
    }
}
