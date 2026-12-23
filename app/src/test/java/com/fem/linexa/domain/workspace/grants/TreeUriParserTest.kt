package com.fem.linexa.domain.workspace.grants

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TreeUriParserTest {

    @Test
    fun encodedSlashStaysInsideOneDocumentId() {
        val parsed = valid(
            "content://com.android.externalstorage.documents/tree/primary%3ALinexa%2Fsub%2Fdir"
        )

        assertEquals("primary:Linexa/sub/dir", parsed.identity.documentId)
        assertEquals(GrantFixtures.treeUri("primary:Linexa/sub/dir"), parsed.canonicalUri)
    }

    @Test
    fun equivalentEncodingsProduceTheSameIdentity() {
        val upper = valid(
            "content://com.android.externalstorage.documents/tree/primary%3ALinexa%2Fsub"
        )
        val lower = valid(
            "content://com.android.externalstorage.documents/tree/primary%3aLinexa%2fsub"
        )

        assertEquals(upper.identity, lower.identity)
        assertEquals(upper.canonicalUri, lower.canonicalUri)
    }

    @Test
    fun plusIsALiteralPlusNotASpace() {
        val encoded = valid("content://com.android.externalstorage.documents/tree/a%2Bb")
        val literal = valid("content://com.android.externalstorage.documents/tree/a+b")

        assertEquals("a+b", encoded.identity.documentId)
        assertEquals("a+b", literal.identity.documentId)
    }

    @Test
    fun rejectsNonContentScheme() {
        assertEquals(TreeUriError.NOT_CONTENT, error("file:///tree/primary%3ALinexa"))
    }

    @Test
    fun rejectsNonTreeDocumentUri() {
        assertEquals(
            TreeUriError.NOT_A_TREE,
            error("content://com.android.externalstorage.documents/document/primary%3ALinexa")
        )
    }

    @Test
    fun rejectsRawSlashThatWouldSplitTheDocumentId() {
        assertEquals(
            TreeUriError.UNEXPECTED_SEGMENTS,
            error("content://com.android.externalstorage.documents/tree/primary:Linexa/sub")
        )
    }

    @Test
    fun rejectsTrailingSlashWithoutADocumentId() {
        assertEquals(
            TreeUriError.MISSING_DOCUMENT_ID,
            error("content://com.android.externalstorage.documents/tree/")
        )
    }

    @Test
    fun rejectsQueryAndFragment() {
        assertEquals(
            TreeUriError.QUERY_OR_FRAGMENT,
            error("content://com.android.externalstorage.documents/tree/a?x=1")
        )
        assertEquals(
            TreeUriError.QUERY_OR_FRAGMENT,
            error("content://com.android.externalstorage.documents/tree/a#fragment")
        )
    }

    @Test
    fun rejectsMalformedEscape() {
        assertEquals(
            TreeUriError.MALFORMED_ESCAPE,
            error("content://com.android.externalstorage.documents/tree/a%ZZ")
        )
    }

    @Test
    fun rejectsControlCharactersInTheDocumentId() {
        assertEquals(
            TreeUriError.CONTROL_CHARACTER,
            error("content://com.android.externalstorage.documents/tree/a%00b")
        )
    }

    @Test
    fun rejectsBlankAndMissingAuthority() {
        assertEquals(TreeUriError.BLANK, error("   "))
        assertEquals(TreeUriError.MISSING_AUTHORITY, error("content:///tree/a"))
        assertEquals(TreeUriError.INVALID_AUTHORITY, error("content://a:b/tree/a"))
    }

    @Test
    fun rejectsOverlongInputBeforeParsing() {
        val raw = "content://com.android.externalstorage.documents/tree/" + "a".repeat(5_000)
        assertEquals(TreeUriError.TOO_LONG, error(raw))
    }

    private fun valid(raw: String): TreeUriParseResult.Valid {
        val result = TreeUriParser.parse(raw)
        assertTrue("expected valid, got $result", result is TreeUriParseResult.Valid)
        return result as TreeUriParseResult.Valid
    }

    private fun error(raw: String): TreeUriError {
        val result = TreeUriParser.parse(raw)
        assertTrue("expected invalid, got $result", result is TreeUriParseResult.Invalid)
        return (result as TreeUriParseResult.Invalid).error
    }
}
