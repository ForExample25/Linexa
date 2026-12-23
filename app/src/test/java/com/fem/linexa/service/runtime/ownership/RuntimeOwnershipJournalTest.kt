package com.fem.linexa.service.runtime.ownership

import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure JVM tests for the dormant ownership-journal contract (schema v1).
 *
 * No Android API, filesystem, device, workspace, process, or signaling
 * operation is used. Corrupt input is supplied only as in-memory bytes.
 */
class RuntimeOwnershipJournalTest {

    private val workspaceId = "11111111-1111-1111-1111-111111111111"
    private val bootId = "22222222-2222-2222-2222-222222222222"
    private val ownerId = "33333333-3333-3333-3333-333333333333"
    private val runtimeId = "44444444-4444-4444-4444-444444444444"
    private val ptyId = "55555555-5555-5555-5555-555555555555"
    private val daemonId = "66666666-6666-6666-6666-666666666666"

    private val canonicalPayload =
        "{\"bootId\":\"$bootId\",\"components\":[" +
            "{\"componentKey\":\"pty:T0\",\"createdAtEpochMs\":1700000000100," +
            "\"identity\":{\"pgid\":4242,\"pid\":4242,\"startTimeTicks\":987654,\"uid\":10123}," +
            "\"kind\":\"PTY\",\"recordId\":\"$ptyId\",\"scratchScope\":\"$workspaceId/T0\",\"state\":\"OWNED\"}," +
            "{\"componentKey\":\"daemon:ssh\",\"createdAtEpochMs\":1700000000200," +
            "\"identity\":null,\"kind\":\"DAEMON\",\"recordId\":\"$daemonId\",\"scratchScope\":null," +
            "\"state\":\"INTENT\"}]," +
            "\"ownerRuntimeId\":\"$ownerId\",\"revision\":7," +
            "\"runtime\":{\"recordId\":\"$runtimeId\",\"startedAtEpochMs\":1700000000000,\"state\":\"ACTIVE\"}," +
            "\"workspaceId\":\"$workspaceId\"}"
    private val canonicalSha = "fd34662bf7d75f1050c8ba40ed64e8ed0479ff22c57c3415d7f18218a7d830bb"
    private val canonicalEnvelope =
        "{\"format\":\"linexa-runtime-ownership\",\"payload\":$canonicalPayload," +
            "\"sha256\":\"$canonicalSha\",\"version\":1}"

    private fun vectorSnapshot(): RuntimeOwnershipJournal.OwnershipSnapshot =
        RuntimeOwnershipJournal.OwnershipSnapshot(
            workspaceId = workspaceId,
            bootId = bootId,
            ownerRuntimeId = ownerId,
            revision = 7L,
            runtime = RuntimeOwnershipJournal.RuntimeRecord(
                recordId = runtimeId,
                state = RuntimeOwnershipJournal.RuntimeState.ACTIVE,
                startedAtEpochMs = 1_700_000_000_000L
            ),
            components = listOf(
                RuntimeOwnershipJournal.ComponentRecord(
                    recordId = ptyId,
                    componentKey = "pty:T0",
                    kind = RuntimeOwnershipJournal.ComponentKind.PTY,
                    state = RuntimeOwnershipJournal.ComponentState.OWNED,
                    createdAtEpochMs = 1_700_000_000_100L,
                    identity = RuntimeOwnershipJournal.OwnedIdentity(
                        pid = 4242,
                        startTimeTicks = 987654L,
                        uid = 10123,
                        pgid = 4242
                    ),
                    scratchScope = "$workspaceId/T0"
                ),
                RuntimeOwnershipJournal.ComponentRecord(
                    recordId = daemonId,
                    componentKey = "daemon:ssh",
                    kind = RuntimeOwnershipJournal.ComponentKind.DAEMON,
                    state = RuntimeOwnershipJournal.ComponentState.INTENT,
                    createdAtEpochMs = 1_700_000_000_200L,
                    identity = null,
                    scratchScope = null
                )
            )
        )

    private fun cleanSnapshot(
        revision: Long = 1L,
        owner: String = ownerId,
        boot: String = bootId,
        workspace: String = workspaceId
    ) = RuntimeOwnershipJournal.OwnershipSnapshot(
        workspaceId = workspace,
        bootId = boot,
        ownerRuntimeId = owner,
        revision = revision,
        runtime = null,
        components = emptyList()
    )

    private fun assertValid(value: RuntimeOwnershipJournal.ValidationResult) {
        assertTrue("expected Valid but was $value", value is RuntimeOwnershipJournal.ValidationResult.Valid)
    }

    private fun assertInvalid(value: RuntimeOwnershipJournal.ValidationResult) {
        assertTrue("expected Invalid but was $value", value is RuntimeOwnershipJournal.ValidationResult.Invalid)
    }

    private fun parse(text: String, expectedWorkspace: String = workspaceId) =
        RuntimeOwnershipJournal.parse(text.toByteArray(StandardCharsets.UTF_8), expectedWorkspace)

    private fun assertParseInvalid(text: String, expectedWorkspace: String = workspaceId) {
        val result = parse(text, expectedWorkspace)
        assertTrue("expected Invalid but was $result", result is RuntimeOwnershipJournal.ParseResult.Invalid)
    }

    private fun updated(result: RuntimeOwnershipJournal.UpdateResult): RuntimeOwnershipJournal.OwnershipSnapshot {
        assertTrue("expected Updated but was $result", result is RuntimeOwnershipJournal.UpdateResult.Updated)
        return (result as RuntimeOwnershipJournal.UpdateResult.Updated).snapshot
    }

    private fun rejected(result: RuntimeOwnershipJournal.UpdateResult) {
        assertTrue("expected Rejected but was $result", result is RuntimeOwnershipJournal.UpdateResult.Rejected)
    }

    private fun sha256(text: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(StandardCharsets.UTF_8))
        return digest.joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }
    }

    // ── Canonical codec ──────────────────────────────────────────────────

    @Test
    fun canonicalVectorIsStableAndRoundTrips() {
        val snapshot = vectorSnapshot()
        assertEquals(canonicalPayload, String(RuntimeOwnershipJournal.canonicalPayloadBytes(snapshot), StandardCharsets.UTF_8))
        assertEquals(canonicalEnvelope, String(RuntimeOwnershipJournal.serialize(snapshot), StandardCharsets.UTF_8))

        val parsed = parse(canonicalEnvelope)
        assertTrue("expected Valid but was $parsed", parsed is RuntimeOwnershipJournal.ParseResult.Valid)
        assertEquals(snapshot, (parsed as RuntimeOwnershipJournal.ParseResult.Valid).snapshot)
    }

    @Test
    fun cleanSnapshotIsValidAndSerializable() {
        val clean = cleanSnapshot()
        assertValid(RuntimeOwnershipJournal.validate(clean))
        assertEquals(clean, (parse(String(RuntimeOwnershipJournal.serialize(clean), StandardCharsets.UTF_8)) as RuntimeOwnershipJournal.ParseResult.Valid).snapshot)
    }

    @Test
    fun parserAcceptsInsignificantWhitespaceWhenChecksumMatchesCanonicalPayload() {
        val whitespaceOnly = canonicalEnvelope
            .replace("{", "{\n")
            .replace("}", "\n}")
            .replace(",", ",\n")
        val parsed = parse(whitespaceOnly)
        assertTrue("expected Valid but was $parsed", parsed is RuntimeOwnershipJournal.ParseResult.Valid)
        assertEquals(vectorSnapshot(), (parsed as RuntimeOwnershipJournal.ParseResult.Valid).snapshot)
    }

    @Test
    fun parserRejectsChecksumMismatch() {
        val bad = canonicalEnvelope.replace(canonicalSha, "0".repeat(64))
        assertParseInvalid(bad)
    }

    @Test
    fun parserRejectsUppercaseOrShortChecksum() {
        assertParseInvalid(canonicalEnvelope.replace(canonicalSha, canonicalSha.uppercase()))
        assertParseInvalid(canonicalEnvelope.replace(canonicalSha, "abc"))
    }

    @Test
    fun parserRejectsMalformedTruncatedAndInvalidUtf8Input() {
        assertParseInvalid("")
        assertParseInvalid(canonicalEnvelope.dropLast(1))
        assertParseInvalid(canonicalEnvelope + " trailing")
        assertParseInvalid("""{"format":"linexa-runtime-ownership"}""")
        assertParseInvalid("not json")
        val invalidUtf8 = byteArrayOf(0xC3.toByte(), 0x28)
        assertTrue(
            RuntimeOwnershipJournal.parse(invalidUtf8, workspaceId) is RuntimeOwnershipJournal.ParseResult.Invalid
        )
    }

    @Test
    fun parserRejectsDuplicateKeysAndUnknownFields() {
        val duplicateKey = canonicalEnvelope.replaceFirst(
            "\"format\":\"linexa-runtime-ownership\"",
            "\"format\":\"linexa-runtime-ownership\",\"format\":\"linexa-runtime-ownership\""
        )
        assertParseInvalid(duplicateKey)
        val unknown = canonicalEnvelope.replace(
            "\"payload\":{",
            "\"payload\":{\"unknown\":1,"
        )
        assertParseInvalid(unknown)
    }

    @Test
    fun parserRejectsWrongFormatAndVersion() {
        assertParseInvalid(canonicalEnvelope.replace("linexa-runtime-ownership", "other"))
        assertParseInvalid(canonicalEnvelope.replace("\"version\":1", "\"version\":2"))
    }

    @Test
    fun parserRejectsWorkspaceMismatch() {
        assertParseInvalid(canonicalEnvelope, "99999999-9999-9999-9999-999999999999")
    }

    @Test
    fun parserRejectsInvalidBootIdOwnerAndRecordIds() {
        assertInvalid(RuntimeOwnershipJournal.validate(vectorSnapshot().copy(bootId = "boot-1")))
        assertInvalid(RuntimeOwnershipJournal.validate(vectorSnapshot().copy(ownerRuntimeId = "owner")))
        assertInvalid(
            RuntimeOwnershipJournal.validate(
                vectorSnapshot().copy(runtime = vectorSnapshot().runtime!!.copy(recordId = "runtime"))
            )
        )
    }

    @Test
    fun parserRejectsInvalidComponentShapes() {
        val base = vectorSnapshot()
        val intent = base.components[1]
        val owned = base.components[0]

        assertInvalid(
            RuntimeOwnershipJournal.validate(
                base.copy(components = listOf(owned.copy(identity = null)))
            )
        )
        assertInvalid(
            RuntimeOwnershipJournal.validate(
                base.copy(components = listOf(intent.copy(identity = owned.identity)))
            )
        )
        assertInvalid(
            RuntimeOwnershipJournal.validate(
                base.copy(components = listOf(owned.copy(kind = RuntimeOwnershipJournal.ComponentKind.DAEMON)))
            )
        )
        assertInvalid(
            RuntimeOwnershipJournal.validate(
                base.copy(components = listOf(owned.copy(componentKey = "pty:")))
            )
        )
        assertInvalid(
            RuntimeOwnershipJournal.validate(
                base.copy(components = listOf(owned.copy(scratchScope = "bad\u0000scope")))
            )
        )
        assertInvalid(
            RuntimeOwnershipJournal.validate(
                base.copy(components = listOf(owned.copy(identity = owned.identity!!.copy(pid = 0))))
            )
        )
    }

    @Test
    fun parserRejectsDuplicateRecordIdsAndComponentKeys() {
        val base = vectorSnapshot()
        assertInvalid(
            RuntimeOwnershipJournal.validate(
                base.copy(components = listOf(base.components[0], base.components[0].copy(componentKey = "pty:T1")))
            )
        )
        assertInvalid(
            RuntimeOwnershipJournal.validate(
                base.copy(components = listOf(base.components[0], base.components[1].copy(componentKey = "pty:T0")))
            )
        )
        assertInvalid(
            RuntimeOwnershipJournal.validate(
                base.copy(runtime = base.runtime!!.copy(recordId = base.components[0].recordId))
            )
        )
    }

    @Test
    fun parserRejectsComponentsWithoutActiveRuntime() {
        val base = vectorSnapshot()
        assertInvalid(
            RuntimeOwnershipJournal.validate(
                base.copy(runtime = null)
            )
        )
    }

    @Test
    fun parserRejectsInvalidStateNamesAndUnknownNestedFields() {
        val badKind = canonicalPayload.replace("\"kind\":\"PTY\"", "\"kind\":\"PROBE\"")
        assertParseInvalid(envelopeForPayload(badKind))
        val badState = canonicalPayload.replace("\"state\":\"OWNED\"", "\"state\":\"RUNNING\"")
        assertParseInvalid(envelopeForPayload(badState))
        val unknownNested = canonicalPayload.replace(
            "\"runtime\":{",
            "\"runtime\":{\"unknown\":true,"
        )
        assertParseInvalid(envelopeForPayload(unknownNested))
    }

    @Test
    fun parserRejectsInvalidIdentityNumbers() {
        val zeroPid = canonicalPayload.replace("\"pid\":4242", "\"pid\":0")
        assertParseInvalid(envelopeForPayload(zeroPid))
        val negativeTicks = canonicalPayload.replace("\"startTimeTicks\":987654", "\"startTimeTicks\":-1")
        assertParseInvalid(envelopeForPayload(negativeTicks))
        val overflowUid = canonicalPayload.replace("\"uid\":10123", "\"uid\":9999999999999999999")
        assertParseInvalid(envelopeForPayload(overflowUid))
    }

    @Test
    fun parserRejectsTrailingCommasAndNonIntegerNumbers() {
        assertParseInvalid(canonicalEnvelope.replace("],", ",],"))
        assertParseInvalid(canonicalEnvelope.replace("\"revision\":7", "\"revision\":7.0"))
        assertParseInvalid(canonicalEnvelope.replace("\"revision\":7", "\"revision\":07"))
    }

    @Test
    fun parserRejectsWrongTypesAndMissingFields() {
        assertParseInvalid(canonicalEnvelope.replace("\"revision\":7", "\"revision\":\"7\""))
        assertParseInvalid(canonicalEnvelope.replace("\"components\":[", "\"components\":{"))
        assertParseInvalid(canonicalEnvelope.replace("\"format\":\"linexa-runtime-ownership\",", ""))
    }

    @Test
    fun serializeRejectsInvalidSnapshots() {
        val bad = vectorSnapshot().copy(revision = 0L)
        try {
            RuntimeOwnershipJournal.serialize(bad)
            throw AssertionError("expected IllegalArgumentException")
        } catch (_: IllegalArgumentException) {
            // expected
        }
    }

    private fun envelopeForPayload(payload: String): String {
        // Parser validates schema before checking the digest; a freshly
        // computed digest keeps the test focused on the intended invalid field.
        val digest = sha256(payload)
        return "{\"format\":\"linexa-runtime-ownership\",\"payload\":$payload," +
            "\"sha256\":\"$digest\",\"version\":1}"
    }

    // ── State transitions ────────────────────────────────────────────────

    @Test
    fun beginRuntimeCreatesRevisionOneAndReplacesOnlyCleanSnapshot() {
        val created = updated(
            RuntimeOwnershipJournal.beginRuntime(
                current = null,
                workspaceId = workspaceId,
                bootId = bootId,
                ownerRuntimeId = ownerId,
                runtimeRecordId = runtimeId,
                startedAtEpochMs = 1000L
            )
        )
        assertEquals(1L, created.revision)
        assertEquals(RuntimeOwnershipJournal.RuntimeState.ACTIVE, created.runtime?.state)
        assertValid(RuntimeOwnershipJournal.validate(created))

        val restarted = updated(
            RuntimeOwnershipJournal.beginRuntime(
                current = cleanSnapshot(revision = 4L),
                workspaceId = workspaceId,
                bootId = bootId,
                ownerRuntimeId = ownerId,
                runtimeRecordId = runtimeId,
                startedAtEpochMs = 2000L
            )
        )
        assertEquals(5L, restarted.revision)
        assertValid(RuntimeOwnershipJournal.validate(restarted))

        rejected(
            RuntimeOwnershipJournal.beginRuntime(
                current = restarted,
                workspaceId = workspaceId,
                bootId = bootId,
                ownerRuntimeId = ownerId,
                runtimeRecordId = runtimeId,
                startedAtEpochMs = 3000L
            )
        )
        rejected(
            RuntimeOwnershipJournal.beginRuntime(
                current = cleanSnapshot(),
                workspaceId = workspaceId,
                bootId = bootId,
                ownerRuntimeId = "77777777-7777-7777-7777-777777777777",
                runtimeRecordId = runtimeId,
                startedAtEpochMs = 1000L
            )
        )
    }

    @Test
    fun intentPromotionRemovalAndCleanTransitionAreMonotonic() {
        val active = updated(
            RuntimeOwnershipJournal.beginRuntime(
                null, workspaceId, bootId, ownerId, runtimeId, 1000L
            )
        )
        val withIntent = updated(
            RuntimeOwnershipJournal.addIntent(
                active, ownerId, ptyId, "pty:T0", RuntimeOwnershipJournal.ComponentKind.PTY, 1100L, "scope"
            )
        )
        assertEquals(2L, withIntent.revision)
        assertEquals(RuntimeOwnershipJournal.ComponentState.INTENT, withIntent.components.single().state)

        val owned = updated(
            RuntimeOwnershipJournal.promoteOwned(
                withIntent,
                ownerId,
                ptyId,
                RuntimeOwnershipJournal.OwnedIdentity(pid = 42, startTimeTicks = 7L, uid = 10123, pgid = 42)
            )
        )
        assertEquals(3L, owned.revision)
        assertEquals(RuntimeOwnershipJournal.ComponentState.OWNED, owned.components.single().state)

        val removed = updated(
            RuntimeOwnershipJournal.removeConfirmedOwned(owned, ownerId, ptyId)
        )
        assertEquals(4L, removed.revision)
        assertTrue(removed.components.isEmpty())

        val clean = updated(RuntimeOwnershipJournal.clearRuntime(removed, ownerId))
        assertEquals(5L, clean.revision)
        assertTrue(clean.isClean)
        assertValid(RuntimeOwnershipJournal.validate(clean))
    }

    @Test
    fun cancelIntentRequiresIntentAndRemovesOnlyThatRecord() {
        val active = updated(
            RuntimeOwnershipJournal.beginRuntime(null, workspaceId, bootId, ownerId, runtimeId, 1000L)
        )
        val withIntent = updated(
            RuntimeOwnershipJournal.addIntent(
                active, ownerId, ptyId, "pty:T0", RuntimeOwnershipJournal.ComponentKind.PTY, 1100L
            )
        )
        val cancelled = updated(RuntimeOwnershipJournal.cancelIntent(withIntent, ownerId, ptyId))
        assertTrue(cancelled.components.isEmpty())
        rejected(RuntimeOwnershipJournal.cancelIntent(cancelled, ownerId, ptyId))
    }

    @Test
    fun removeConfirmedOwnedRejectsIntentAndPromotionRejectsOwned() {
        val active = updated(
            RuntimeOwnershipJournal.beginRuntime(null, workspaceId, bootId, ownerId, runtimeId, 1000L)
        )
        val intent = updated(
            RuntimeOwnershipJournal.addIntent(
                active, ownerId, ptyId, "pty:T0", RuntimeOwnershipJournal.ComponentKind.PTY, 1100L
            )
        )
        rejected(RuntimeOwnershipJournal.removeConfirmedOwned(intent, ownerId, ptyId))

        val owned = updated(
            RuntimeOwnershipJournal.promoteOwned(
                intent, ownerId, ptyId,
                RuntimeOwnershipJournal.OwnedIdentity(1, 1L, 1000, 1)
            )
        )
        rejected(
            RuntimeOwnershipJournal.promoteOwned(
                owned, ownerId, ptyId,
                RuntimeOwnershipJournal.OwnedIdentity(2, 2L, 1000, 2)
            )
        )
    }

    @Test
    fun transitionsRejectWrongOwnerDuplicateIntentAndClearWithComponents() {
        val active = updated(
            RuntimeOwnershipJournal.beginRuntime(null, workspaceId, bootId, ownerId, runtimeId, 1000L)
        )
        rejected(
            RuntimeOwnershipJournal.addIntent(
                active,
                "77777777-7777-7777-7777-777777777777",
                ptyId,
                "pty:T0",
                RuntimeOwnershipJournal.ComponentKind.PTY,
                1100L
            )
        )
        val intent = updated(
            RuntimeOwnershipJournal.addIntent(
                active, ownerId, ptyId, "pty:T0", RuntimeOwnershipJournal.ComponentKind.PTY, 1100L
            )
        )
        val withDaemon = updated(
            RuntimeOwnershipJournal.addIntent(
                intent, ownerId, daemonId, "daemon:ssh", RuntimeOwnershipJournal.ComponentKind.DAEMON, 1200L
            )
        )
        assertEquals(2, withDaemon.components.size)
        rejected(
            RuntimeOwnershipJournal.addIntent(
                withDaemon, ownerId, "88888888-8888-8888-8888-888888888888", "pty:T0",
                RuntimeOwnershipJournal.ComponentKind.PTY, 1300L
            )
        )
        rejected(RuntimeOwnershipJournal.clearRuntime(withDaemon, ownerId))
    }

    @Test
    fun revisionOverflowAndInvalidTransitionsAreRejected() {
        val maxRevision = RuntimeOwnershipJournal.OwnershipSnapshot(
            workspaceId = workspaceId,
            bootId = bootId,
            ownerRuntimeId = ownerId,
            revision = Long.MAX_VALUE,
            runtime = RuntimeOwnershipJournal.RuntimeRecord(runtimeId, startedAtEpochMs = 1000L),
            components = emptyList()
        )
        assertValid(RuntimeOwnershipJournal.validate(maxRevision))
        rejected(
            RuntimeOwnershipJournal.addIntent(
                maxRevision, ownerId, ptyId, "pty:T0", RuntimeOwnershipJournal.ComponentKind.PTY, 1100L
            )
        )
        rejected(
            RuntimeOwnershipJournal.promoteOwned(
                maxRevision, ownerId, "not-a-record",
                RuntimeOwnershipJournal.OwnedIdentity(1, 1L, 1, 1)
            )
        )
    }
}
