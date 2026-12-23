package com.fem.linexa.domain.workspace.grants

import java.nio.charset.StandardCharsets
import java.time.ZoneOffset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GrantSyncPolicyTest {

    private val baseline = SyncBaseline(
        source = fingerprint("source"),
        mirror = fingerprint("mirror")
    )

    @Test
    fun pullTableFollowsTheApprovedThreeWayRules() {
        assertEquals(PullAction.Nothing, pull("source", "mirror"))
        assertEquals(PullAction.KeepMirrorPendingUpload, pull("source", "mirror-new"))
        assertEquals(PullAction.PullSource, pull("source-new", "mirror"))
        assertEquals(PullAction.PullSourceAndKeepConflictCopy, pull("source-new", "mirror-new"))
        assertEquals(PullAction.RestoreFromSource, pull("source", null))
        assertEquals(PullAction.PullSource, pull("source-new", null))
        assertEquals(PullAction.RemoveMirrorEntry, pull(null, "mirror"))
        assertEquals(PullAction.KeepLocalSourceDeleted, pull(null, "mirror-new"))
        assertEquals(PullAction.RemoveManifestEntry, pull(null, null))
    }

    @Test
    fun pullHandlesFilesWithNoBaseline() {
        assertEquals(
            PullAction.PullSource,
            GrantSyncPolicy.pull(SyncSnapshot(null, fingerprint("source"), null))
        )
        assertEquals(
            PullAction.KeepMirrorPendingUpload,
            GrantSyncPolicy.pull(SyncSnapshot(null, null, fingerprint("mirror")))
        )
        assertEquals(
            PullAction.AdoptBaseline,
            GrantSyncPolicy.pull(
                SyncSnapshot(null, fingerprint("same"), fingerprint("same"))
            )
        )
        assertEquals(
            PullAction.PullSourceAndKeepConflictCopy,
            GrantSyncPolicy.pull(
                SyncSnapshot(null, fingerprint("source"), fingerprint("mirror"))
            )
        )
        assertEquals(
            PullAction.Nothing,
            GrantSyncPolicy.pull(SyncSnapshot(null, null, null))
        )
    }

    @Test
    fun pushTableFollowsTheApprovedNoDeleteRules() {
        assertEquals(PushAction.Nothing, push("source", "mirror"))
        assertEquals(PushAction.UploadGuest, push("source", "mirror-new"))
        assertEquals(PushAction.UploadGuestAsConflictCopy, push("source-new", "mirror-new"))
        assertEquals(PushAction.PullFirst, push("source-new", "mirror"))
        assertEquals(PushAction.DeletionNotPropagated, push("source", null))
        assertEquals(PushAction.PullSourceNoDelete, push("source-new", null))
        assertEquals(PushAction.KeepLocalSourceDeleted, push(null, "mirror-new"))
        assertEquals(PushAction.RemoveMirrorEntry, push(null, "mirror"))
        assertEquals(PushAction.RemoveManifestEntry, push(null, null))
    }

    @Test
    fun pushHandlesFilesWithNoBaseline() {
        assertEquals(
            PushAction.UploadGuest,
            GrantSyncPolicy.push(SyncSnapshot(null, null, fingerprint("mirror")))
        )
        assertEquals(
            PushAction.PullFirst,
            GrantSyncPolicy.push(SyncSnapshot(null, fingerprint("source"), null))
        )
        assertEquals(
            PushAction.AdoptBaseline,
            GrantSyncPolicy.push(
                SyncSnapshot(null, fingerprint("same"), fingerprint("same"))
            )
        )
        assertEquals(
            PushAction.UploadGuestAsConflictCopy,
            GrantSyncPolicy.push(
                SyncSnapshot(null, fingerprint("source"), fingerprint("mirror"))
            )
        )
    }

    @Test
    fun hashWinsOverSizeAndTimestamp() {
        val baselineWithOldMetadata = SyncBaseline(
            source = FileFingerprint("source", sizeBytes = 10, lastModifiedEpochMs = 100),
            mirror = FileFingerprint("mirror", sizeBytes = 10, lastModifiedEpochMs = 100)
        )
        val sameMetadataNewHash = FileFingerprint("source", sizeBytes = 10, lastModifiedEpochMs = 100)

        val action = GrantSyncPolicy.pull(
            SyncSnapshot(
                baseline = baselineWithOldMetadata,
                source = sameMetadataNewHash,
                mirror = FileFingerprint("mirror", sizeBytes = 10, lastModifiedEpochMs = 100)
            )
        )

        // The hash is identical to the baseline here: unchanged.
        assertEquals(PullAction.Nothing, action)

        val changedHash = GrantSyncPolicy.pull(
            SyncSnapshot(
                baseline = baselineWithOldMetadata,
                source = FileFingerprint("source-changed", sizeBytes = 10, lastModifiedEpochMs = 100),
                mirror = FileFingerprint("mirror", sizeBytes = 10, lastModifiedEpochMs = 100)
            )
        )
        assertEquals(PullAction.PullSource, changedHash)
    }

    @Test
    fun conflictNamesAreDeterministicAndSanitized() {
        assertEquals(
            "report (conflict 2026-12-08 123456).txt",
            ConflictCopyNames.name("report.txt", "2026-12-08 123456")
        )
        assertEquals(
            "a_b_c (conflict 2026-12-08 123456).txt",
            ConflictCopyNames.name("a/b:c.txt", "2026-12-08 123456")
        )
        assertEquals(
            "file (conflict 2026-12-08 123456)",
            ConflictCopyNames.name("   ", "2026-12-08 123456")
        )
    }

    @Test
    fun conflictNamesAppendOrdinalsOnCollision() {
        val first = ConflictCopyNames.name("report.txt", "2026-12-08 123456")
        val second = ConflictCopyNames.name(
            "report.txt",
            "2026-12-08 123456",
            existingNames = setOf(first)
        )

        assertEquals("report (conflict 2026-12-08 123456)-2.txt", second)
    }

    @Test
    fun conflictNamesRespectTheDisplayNameByteCap() {
        val name = ConflictCopyNames.name(
            "a".repeat(300) + ".txt",
            "2026-12-08 123456"
        )

        assertTrue(name.toByteArray(StandardCharsets.UTF_8).size <= GrantLimits.MAX_DISPLAY_NAME_BYTES)
        assertTrue(name.endsWith(".txt"))
    }

    @Test
    fun timestampsUseTheProvidedZone() {
        assertEquals("1970-01-01 000000", ConflictCopyNames.timestamp(0L, ZoneOffset.UTC))
    }

    @Test
    fun conflictBudgetStopsAtFifty() {
        val budget = ConflictCopyBudget()

        repeat(50) { assertTrue(budget.tryAcquire()) }

        assertFalse(budget.tryAcquire())
        assertEquals(50, budget.used)
        assertEquals(0, budget.remaining)
    }

    @Test
    fun pathPolicyRejectsHostileRelativePaths() {
        assertTrue(GrantPathPolicy.validate("a/b/c.txt") is PathValidationResult.Valid)
        assertEquals(
            PathValidationCode.ABSOLUTE,
            invalidCode("/a/b")
        )
        assertEquals(
            PathValidationCode.EMPTY_SEGMENT,
            invalidCode("a//b")
        )
        assertEquals(
            PathValidationCode.DOT_SEGMENT,
            invalidCode("a/../b")
        )
        assertEquals(
            PathValidationCode.SEPARATOR,
            invalidCode("a\\b")
        )
        assertEquals(
            PathValidationCode.CONTROL_CHARACTER,
            invalidCode("a/\u0000b")
        )
        assertEquals(
            PathValidationCode.TOO_DEEP,
            invalidCode((1..33).joinToString("/") { "d$it" })
        )
        assertEquals(
            PathValidationCode.TOO_LONG,
            invalidCode((1..11).joinToString("/") { "a".repeat(100) })
        )
        assertEquals(
            PathValidationCode.SEGMENT_TOO_LONG,
            invalidCode("a".repeat(201))
        )
    }

    private fun pull(sourceHash: String?, mirrorHash: String?): PullAction =
        GrantSyncPolicy.pull(
            SyncSnapshot(
                baseline = baseline,
                source = sourceHash?.let(::fingerprint),
                mirror = mirrorHash?.let(::fingerprint)
            )
        )

    private fun push(sourceHash: String?, mirrorHash: String?): PushAction =
        GrantSyncPolicy.push(
            SyncSnapshot(
                baseline = baseline,
                source = sourceHash?.let(::fingerprint),
                mirror = mirrorHash?.let(::fingerprint)
            )
        )

    private fun fingerprint(hash: String) = FileFingerprint(hash, sizeBytes = 1)

    private fun invalidCode(path: String): PathValidationCode {
        val result = GrantPathPolicy.validate(path)
        assertTrue("expected invalid, got $result", result is PathValidationResult.Invalid)
        return (result as PathValidationResult.Invalid).code
    }
}
