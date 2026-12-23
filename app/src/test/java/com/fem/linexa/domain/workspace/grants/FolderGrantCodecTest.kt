package com.fem.linexa.domain.workspace.grants

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FolderGrantCodecTest {

    @Test
    fun absentAndBlankValuesAreEmptyWithoutDiagnostics() {
        for (raw in listOf(null, "", "   ", "\n\t")) {
            val decoded = FolderGrantCodec.decode(raw)
            assertTrue(decoded.isValid)
            assertTrue(decoded.grants.isEmpty())
        }
    }

    @Test
    fun roundTripsARecordAndItsState() {
        val original = GrantFixtures.grant(
            state = GrantState.ACTIVE,
            mirrorBytes = 1234,
            pendingChangeCount = 2,
            conflictCount = 1,
            lastErrorCode = "DEGRADED_TEST"
        ).copy(
            lastVerifiedAtEpochMs = 10,
            lastPullAtEpochMs = 11,
            lastPushAtEpochMs = 12
        )

        val encoded = encoded(listOf(original))
        val decoded = FolderGrantCodec.decode(encoded)

        assertTrue(decoded.isValid)
        assertEquals(listOf(original), decoded.grants)
    }

    @Test
    fun acceptsTheVersionedEnvelope() {
        val grant = GrantFixtures.grant()
        val array = encoded(listOf(grant))
        val envelope = """{"version":1,"grants":$array}"""

        val decoded = FolderGrantCodec.decode(envelope)

        assertTrue(decoded.isValid)
        assertEquals(listOf(grant), decoded.grants)
    }

    @Test
    fun rejectsAnUnknownEnvelopeVersion() {
        val decoded = FolderGrantCodec.decode("""{"version":2,"grants":[]}""")

        assertFalse(decoded.isValid)
        assertEquals(GrantCodecCode.UNSUPPORTED_VERSION, decoded.diagnostics.single().code)
        assertTrue(decoded.grants.isEmpty())
    }

    @Test
    fun ignoresUnknownFieldsForForwardCompatibility() {
        val grant = GrantFixtures.grant()
        val array = encoded(listOf(grant))
        val withFutureField = array.replaceFirst("{", """{"futureField":42,""")

        val decoded = FolderGrantCodec.decode(withFutureField)

        assertTrue(decoded.isValid)
        assertEquals(listOf(grant), decoded.grants)
    }

    @Test
    fun rejectsMalformedJsonAndNonPayloads() {
        val malformed = FolderGrantCodec.decode("[{")
        assertEquals(GrantCodecCode.MALFORMED_JSON, malformed.diagnostics.single().code)
        assertTrue(malformed.grants.isEmpty())

        val notPayload = FolderGrantCodec.decode("""{"hello":true}""")
        assertEquals(GrantCodecCode.INVALID_PAYLOAD, notPayload.diagnostics.single().code)
    }

    @Test
    fun rejectsOverlargePayloadBeforeParsing() {
        val decoded = FolderGrantCodec.decode("[" + " ".repeat(129 * 1024) + "]")

        assertEquals(GrantCodecCode.TOO_LARGE, decoded.diagnostics.single().code)
        assertTrue(decoded.grants.isEmpty())
    }

    @Test
    fun rejectsTooManyGrantsAndDuplicatesAsAWhole() {
        val tooMany = (1..9).map { GrantFixtures.grant(documentId = "primary:$it") }
        val tooManyDecoded = FolderGrantCodec.decode(Json.encodeToString(tooMany))
        assertEquals(GrantCodecCode.TOO_MANY_GRANTS, tooManyDecoded.diagnostics.single().code)
        assertTrue(tooManyDecoded.grants.isEmpty())

        val duplicateTree = listOf(
            GrantFixtures.grant(documentId = "primary:Same"),
            GrantFixtures.grant(documentId = "primary:Same")
        )
        val duplicateDecoded = FolderGrantCodec.decode(Json.encodeToString(duplicateTree))
        assertEquals(GrantCodecCode.DUPLICATE_TREE, duplicateDecoded.diagnostics.single().code)
        assertTrue(duplicateDecoded.grants.isEmpty())
    }

    @Test
    fun diagnosticsNeverCarryTheRawUriOrJson() {
        val grant = GrantFixtures.grant(documentId = "primary:Secret")
        val duplicateTree = listOf(grant, grant.copy(id = java.util.UUID.randomUUID().toString()))

        val decoded = FolderGrantCodec.decode(Json.encodeToString(duplicateTree))

        val diagnostic = decoded.diagnostics.single()
        assertEquals(GrantCodecCode.DUPLICATE_TREE, diagnostic.code)
        assertFalse(diagnostic.toString().contains("content://"))
        assertFalse(diagnostic.toString().contains("primary:Secret"))
    }

    @Test
    fun encodeRejectsAnInvalidBlock() {
        val duplicateTree = listOf(
            GrantFixtures.grant(documentId = "primary:Same"),
            GrantFixtures.grant(documentId = "primary:Same")
        )

        val result = FolderGrantCodec.encode(duplicateTree)

        assertTrue(result is GrantEncodeResult.Rejected)
        assertEquals(
            GrantCodecCode.DUPLICATE_TREE,
            (result as GrantEncodeResult.Rejected).diagnostic.code
        )
    }

    @Test
    fun decodeAttributesUsesTheOneVersionedKey() {
        val grant = GrantFixtures.grant()
        val attributes = mapOf(FolderGrantCodec.KEY_GRANTS to encoded(listOf(grant)))

        val decoded = FolderGrantCodec.decodeAttributes(attributes)

        assertTrue(decoded.isValid)
        assertEquals(listOf(grant), decoded.grants)
    }

    private fun encoded(grants: List<FolderGrant>): String {
        val result = FolderGrantCodec.encode(grants)
        assertTrue("expected encode, got $result", result is GrantEncodeResult.Encoded)
        return (result as GrantEncodeResult.Encoded).json
    }
}
