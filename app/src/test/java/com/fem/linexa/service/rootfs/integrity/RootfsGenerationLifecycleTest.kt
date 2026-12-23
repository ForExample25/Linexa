package com.fem.linexa.service.rootfs.integrity

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Generation identity across install, replacement, reinstall, rollback,
 * duplication, and explicit legacy migration.
 */
class RootfsGenerationLifecycleTest {

    @get:Rule
    val temporary = TemporaryFolder()

    private lateinit var workspace: File
    private lateinit var rootfs: File
    private lateinit var manager: RootfsIntegrityManager

    @Before
    fun setUp() {
        workspace = temporary.newFolder("ws")
        rootfs = File(workspace, "rootfs").apply { mkdirs() }
        writeGuestFile(rootfs, "etc/passwd", "root:x:0:0:root:/root:/bin/sh\n")
        manager = RootfsIntegrityManager(workspace)
    }

    @Test
    fun `replacement and reinstall always create a new generation`() {
        val first = capture(GenerationSource.INSTALL)
        val second = capture(GenerationSource.REPLACEMENT)
        val third = capture(GenerationSource.REINSTALLATION)

        assertNotEquals(first.generation.generationId, second.generation.generationId)
        assertNotEquals(second.generation.generationId, third.generation.generationId)
        assertEquals(first.generation.generationId, second.generation.parentGenerationId)
        assertEquals(second.generation.generationId, third.generation.parentGenerationId)
        assertEquals(1L, first.generation.sequence)
        assertEquals(2L, second.generation.sequence)
        assertEquals(3L, third.generation.sequence)
        assertTrue(second.generation.lineage.contains(first.generation.generationId))
        assertTrue(third.generation.lineage.contains(second.generation.generationId))

        val current = manager.generation("ws-1")
        assertTrue(current is GenerationRead.Valid)
        assertEquals(
            third.generation.generationId,
            (current as GenerationRead.Valid).record.generationId
        )
        val verification = manager.verifyTestRootfs("ws-1", rootfs)
        assertEquals(VerificationLevel.VALID, verification.level)
        assertEquals(third.generation.generationId, verification.generationId)
    }

    @Test
    fun `rollback restores the archived manifest and reuses its generation deliberately`() {
        val first = capture(GenerationSource.INSTALL)
        val second = capture(GenerationSource.REPLACEMENT)

        val rollback = manager.rollback("ws-1", first.generation.generationId)
        assertTrue("rollback failed: $rollback", rollback is RootfsIntegrityManager.RollbackResult.Success)
        val restored = (rollback as RootfsIntegrityManager.RollbackResult.Success).generation
        assertEquals(first.generation.generationId, restored.generationId)
        assertEquals(GenerationSource.ROLLBACK, restored.source)
        assertEquals(second.generation.generationId, restored.parentGenerationId)
        assertEquals(3L, restored.sequence)
        assertEquals(GenerationStatus.ACTIVE, restored.status)

        val verification = manager.verifyTestRootfs("ws-1", rootfs)
        assertEquals(VerificationLevel.VALID, verification.level)
        assertEquals(first.generation.generationId, verification.generationId)
        assertTrue(verification.isTrusted)

        val missing = manager.rollback("ws-1", "gen-does-not-exist")
        assertTrue(missing is RootfsIntegrityManager.RollbackResult.Failure)
    }

    @Test
    fun `legacy migration is explicit, unverified, and never overwrites identity`() {
        val legacyWorkspace = temporary.newFolder("legacy")
        val legacyRoot = File(legacyWorkspace, "rootfs").apply { mkdirs() }
        writeGuestFile(legacyRoot, "etc/passwd", "root\n")
        val legacyManager = RootfsIntegrityManager(legacyWorkspace)

        val before = legacyManager.verifyTestRootfs("legacy", legacyRoot)
        assertEquals(VerificationLevel.LEGACY_UNMANAGED, before.level)

        val migration = legacyManager.migrateLegacy(
            workspaceId = "legacy",
            rootfs = legacyRoot,
            distribution = testDistribution().copy(source = IdentitySource.LEGACY_UNKNOWN),
            provenance = ImageProvenance(kind = ProvenanceKind.LEGACY_CAPTURE),
            policy = genericPolicy()
        )
        assertTrue("migration failed: $migration", migration is RootfsIntegrityManager.CaptureResult.Success)
        val record = (migration as RootfsIntegrityManager.CaptureResult.Success).generation
        assertEquals(GenerationSource.LEGACY_MIGRATION, record.source)
        assertEquals(GenerationStatus.LEGACY_UNVERIFIED, record.status)
        assertTrue(record.legacy)

        val after = legacyManager.verifyTestRootfs("legacy", legacyRoot)
        assertEquals(VerificationLevel.VALID, after.level)
        assertFalse(after.trustedBaseline)
        assertFalse(after.isTrusted)
        assertTrue(after.legacy)

        val second = legacyManager.migrateLegacy(
            workspaceId = "legacy",
            rootfs = legacyRoot,
            distribution = testDistribution()
        )
        assertTrue(second is RootfsIntegrityManager.CaptureResult.Failure)
        assertEquals(record.generationId, legacyManager.verifyTestRootfs("legacy", legacyRoot).generationId)
    }

    @Test
    fun `copied workspace adopts a fresh identity without breaking the source`() {
        val source = capture(GenerationSource.INSTALL)
        val sourceVerification = manager.verifyTestRootfs("ws-1", rootfs)
        assertEquals(VerificationLevel.VALID, sourceVerification.level)

        val copiedWorkspace = File(temporary.root, "copied")
        workspace.copyRecursively(copiedWorkspace, overwrite = true)
        val copiedRootfs = File(copiedWorkspace, "rootfs")
        val copiedManager = RootfsIntegrityManager(copiedWorkspace)

        val adoption = copiedManager.adoptRestoredWorkspace(
            workspaceId = "copied",
            rootfs = copiedRootfs,
            distribution = testDistribution(),
            provenance = testProvenance(),
            source = GenerationSource.DUPLICATION
        )
        assertTrue("adoption failed: $adoption", adoption is RootfsIntegrityManager.CaptureResult.Success)
        val adopted = (adoption as RootfsIntegrityManager.CaptureResult.Success).generation
        assertEquals("copied", adopted.workspaceId)
        assertNotEquals(source.generation.generationId, adopted.generationId)
        assertEquals(GenerationSource.DUPLICATION, adopted.source)

        val copiedVerification = copiedManager.verifyTestRootfs("copied", copiedRootfs)
        assertEquals(VerificationLevel.VALID, copiedVerification.level)
        assertEquals(adopted.generationId, copiedVerification.generationId)

        val sourceAfter = manager.verifyTestRootfs("ws-1", rootfs)
        assertEquals(VerificationLevel.VALID, sourceAfter.level)
        assertEquals(source.generation.generationId, sourceAfter.generationId)
    }

    @Test
    fun `capture and rollback are serialized by the operation lock`() {
        val first = capture(GenerationSource.INSTALL)
        capture(GenerationSource.REPLACEMENT)

        val lock = manager.store.operationLock()
        assertTrue(lock.tryAcquire())
        try {
            val blockedCapture = manager.captureTestRootfs(
                "ws-1",
                rootfs,
                source = GenerationSource.MANUAL_REBASELINE
            )
            assertTrue(blockedCapture is RootfsIntegrityManager.CaptureResult.Failure)
            assertTrue(
                (blockedCapture as RootfsIntegrityManager.CaptureResult.Failure)
                    .reason.contains("operation is in progress")
            )

            val blockedRollback = manager.rollback("ws-1", first.generation.generationId)
            assertTrue(blockedRollback is RootfsIntegrityManager.RollbackResult.Failure)
            assertEquals(
                first.generation.generationId,
                (manager.generation("ws-1") as GenerationRead.Valid).record.parentGenerationId
            )
        } finally {
            lock.close()
        }

        val rollback = manager.rollback("ws-1", first.generation.generationId)
        assertTrue("rollback failed: $rollback", rollback is RootfsIntegrityManager.RollbackResult.Success)
        assertEquals(
            first.generation.generationId,
            manager.verifyTestRootfs("ws-1", rootfs).generationId
        )
    }

    @Test
    fun `concurrent captures never leave a half written identity`() {
        capture(GenerationSource.INSTALL)
        val start = java.util.concurrent.CountDownLatch(1)
        val pool = java.util.concurrent.Executors.newFixedThreadPool(4)
        try {
            val futures = (1..4).map { index ->
                pool.submit<RootfsIntegrityManager.CaptureResult> {
                    start.await()
                    manager.captureTestRootfs(
                        "ws-1",
                        rootfs,
                        source = if (index % 2 == 0) {
                            GenerationSource.REPLACEMENT
                        } else {
                            GenerationSource.REINSTALLATION
                        }
                    )
                }
            }
            start.countDown()
            val results = futures.map { it.get(60, java.util.concurrent.TimeUnit.SECONDS) }
            assertTrue(
                "at least one concurrent capture must succeed",
                results.any { it is RootfsIntegrityManager.CaptureResult.Success }
            )
            results.filterIsInstance<RootfsIntegrityManager.CaptureResult.Failure>().forEach {
                assertTrue(it.reason.contains("operation is in progress"))
            }
        } finally {
            pool.shutdownNow()
        }

        val current = manager.generation("ws-1")
        assertTrue(current is GenerationRead.Valid)
        assertEquals(GenerationStatus.ACTIVE, (current as GenerationRead.Valid).record.status)
        val verification = manager.verifyTestRootfs("ws-1", rootfs)
        assertEquals(VerificationLevel.VALID, verification.level)
        assertTrue(verification.isTrusted)
    }

    @Test
    fun `legacy migration never adopts over an existing identity`() {
        val first = capture(GenerationSource.INSTALL)
        val forced = manager.capture(
            RootfsIntegrityManager.CaptureRequest(
                workspaceId = "ws-1",
                rootfs = rootfs,
                distribution = testDistribution(),
                provenance = testProvenance(),
                source = GenerationSource.LEGACY_MIGRATION,
                policy = genericPolicy(),
                requireLegacy = true
            )
        )
        assertTrue(forced is RootfsIntegrityManager.CaptureResult.Failure)
        assertTrue(
            (forced as RootfsIntegrityManager.CaptureResult.Failure)
                .reason.contains("legacy migration refused")
        )
        assertEquals(
            first.generation.generationId,
            (manager.generation("ws-1") as GenerationRead.Valid).record.generationId
        )
    }

    @Test
    fun `non canonical generation bytes are corrupt and block a new capture`() {
        capture(GenerationSource.INSTALL)
        val file = manager.store.generationFile
        val original = file.readBytes()
        file.writeText(String(original).replaceFirst("{", "{ "))

        assertTrue(manager.generation("ws-1") is GenerationRead.Corrupt)
        val blocked = manager.captureTestRootfs(
            "ws-1",
            rootfs,
            source = GenerationSource.REPLACEMENT
        )
        assertTrue(blocked is RootfsIntegrityManager.CaptureResult.Failure)
        assertTrue(
            (blocked as RootfsIntegrityManager.CaptureResult.Failure)
                .reason.contains("corrupt")
        )

        file.writeBytes(original)
        assertTrue(manager.generation("ws-1") is GenerationRead.Valid)
    }

    @Test
    fun `failed capture restores the previous generation record`() {
        val first = capture(GenerationSource.INSTALL)
        val manifestBytes = manager.store.manifestFile.readBytes()
        val anchorBytes = manager.store.anchorFile.readBytes()

        // Make the manifest target un-writable as a file: replace it with a
        // directory. The capture archives nothing (the manifest is unreadable),
        // quarantines the remaining state, then fails at the manifest write.
        assertTrue(manager.store.manifestFile.delete())
        assertTrue(manager.store.manifestFile.mkdir())

        val failed = manager.captureTestRootfs(
            "ws-1",
            rootfs,
            source = GenerationSource.REPLACEMENT
        )
        assertTrue(failed is RootfsIntegrityManager.CaptureResult.Failure)
        val current = manager.generation("ws-1")
        assertTrue(current is GenerationRead.Valid)
        assertEquals(
            first.generation.generationId,
            (current as GenerationRead.Valid).record.generationId
        )
        assertEquals(GenerationStatus.ACTIVE, current.record.status)

        val ledger = manager.store.readLedger()
        assertTrue(
            ledger.events.any {
                it.event == GenerationLedgerEventType.FAILED &&
                    it.generationId != first.generation.generationId
            }
        )
        assertTrue(
            manager.store.historyDir.listFiles().orEmpty()
                .any { it.name.startsWith("quarantine-replacement-") }
        )

        // Restore the saved bytes; the restored generation must verify again.
        assertTrue(manager.store.manifestFile.delete())
        manager.store.manifestFile.writeBytes(manifestBytes)
        manager.store.anchorFile.writeBytes(anchorBytes)
        val verification = manager.verifyTestRootfs("ws-1", rootfs)
        assertEquals(VerificationLevel.VALID, verification.level)
        assertEquals(first.generation.generationId, verification.generationId)
    }

    private fun capture(source: GenerationSource): RootfsIntegrityManager.CaptureResult.Success {
        val result = manager.captureTestRootfs("ws-1", rootfs, source = source)
        assertTrue("capture failed: $result", result is RootfsIntegrityManager.CaptureResult.Success)
        return result as RootfsIntegrityManager.CaptureResult.Success
    }
}
