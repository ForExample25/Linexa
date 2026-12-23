package com.fem.linexa.domain.workspace.grants

import java.nio.charset.StandardCharsets
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GrantDisplayNameTest {

    private val identity = GrantFixtures.identity(documentId = "primary:Linexa Docs")

    @Test
    fun keepsAnOrdinaryName() {
        assertEquals("Linexa Docs", GrantDisplayName.sanitize("Linexa Docs", "fallback"))
    }

    @Test
    fun replacesSeparatorsAndControlCharacters() {
        val name = GrantDisplayName.sanitize("  a/b\\c\u0000d  ", "fallback")
        assertEquals("a_b_c_d", name)
        assertFalse(name.contains('/'))
        assertFalse(name.contains('\\'))
        assertFalse(name.any(Char::isISOControl))
    }

    @Test
    fun rejectsDotNamesAndUsesTheFallback() {
        assertEquals("fallback", GrantDisplayName.sanitize(".", "fallback"))
        assertEquals("fallback", GrantDisplayName.sanitize("..", "fallback"))
        assertEquals("fallback", GrantDisplayName.sanitize("   ", "fallback"))
        assertEquals("fallback", GrantDisplayName.sanitize(null, "fallback"))
    }

    @Test
    fun truncatesOnCodePointBoundariesWithinTheByteCeiling() {
        val name = GrantDisplayName.sanitize("\uD83D\uDCC1".repeat(200), "fallback")
        assertTrue(
            name.toByteArray(StandardCharsets.UTF_8).size <= GrantLimits.MAX_DISPLAY_NAME_BYTES
        )
        assertFalse(name.contains('\uFFFD'))
        assertTrue(name.isNotEmpty())
    }

    @Test
    fun derivesAFallbackFromTheDocumentIdSuffix() {
        assertEquals("Linexa Docs", GrantDisplayName.fallbackFor(identity))
        assertEquals(
            "Linexa",
            GrantDisplayName.fallbackFor(TreeIdentity(GrantFixtures.AUTHORITY, "primary:Linexa"))
        )
    }

    @Test
    fun everySanitizedResultPassesTheGrantValidator() {
        val samples = listOf(
            "Photos",
            "  spaced  ",
            "a/b",
            "..",
            "",
            "\u0000",
            "x".repeat(500),
            "\uD83D\uDCC1".repeat(100)
        )
        for (sample in samples) {
            val name = GrantDisplayName.sanitize(sample, "fallback")
            val grant = GrantFixtures.grant(displayName = name)
            assertEquals(
                "sanitized '$sample' was rejected",
                GrantValidationResult.Valid,
                FolderGrantValidator.validateRecord(grant)
            )
        }
    }
}
