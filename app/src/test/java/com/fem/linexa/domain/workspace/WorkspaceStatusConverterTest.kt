package com.fem.linexa.domain.workspace

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * F15 (R2): an unreadable persisted status must never decode as `Ready`.
 * Valid rows keep their exact meaning; malformed rows become the retryable,
 * non-launchable `Broken` state with the stored value preserved in the reason.
 */
class WorkspaceStatusConverterTest {

    private val converter = WorkspaceStatusConverter()

    private val allStatuses = listOf(
        WorkspaceStatus.Created,
        WorkspaceStatus.Importing(0.5f),
        WorkspaceStatus.Installed,
        WorkspaceStatus.Ready,
        WorkspaceStatus.Broken("old failure"),
        WorkspaceStatus.Repairing,
        WorkspaceStatus.Deleting
    )

    @Test
    fun everyValidStatusRoundTripsUnchanged() {
        allStatuses.forEach { status ->
            assertEquals(status, converter.toStatus(converter.fromStatus(status)))
        }
    }

    @Test
    fun aGenuineReadyRowStaysReady() {
        val encoded = converter.fromStatus(WorkspaceStatus.Ready)

        assertEquals(WorkspaceStatus.Ready, converter.toStatus(encoded))
    }

    @Test
    fun unknownFieldsInAKnownStatusAreTolerated() {
        // Derived from the real encoding: the sealed-interface serial names are
        // fully qualified, so a hand-written {"type":"Ready"} would test the
        // unknown-TYPE path instead of unknown-field tolerance.
        val encoded = converter.fromStatus(WorkspaceStatus.Ready)
        val withUnknownField = encoded.dropLast(1) + ",\"fieldFromTheFuture\":1}"

        assertEquals(WorkspaceStatus.Ready, converter.toStatus(withUnknownField))
    }

    @Test
    fun malformedJsonBecomesBrokenWithTheRawExcerpt() {
        val status = converter.toStatus("not-json")

        assertTrue(status is WorkspaceStatus.Broken)
        assertTrue((status as WorkspaceStatus.Broken).reason.contains("not-json"))
    }

    @Test
    fun anUnknownStatusTypeBecomesBroken() {
        val encoded = converter.fromStatus(WorkspaceStatus.Ready)
        val unknownType = encoded.replace(
            Regex("\"type\":\"[^\"]*\""),
            "\"type\":\"Teleporting\""
        )
        val status = converter.toStatus(unknownType)

        assertTrue(status is WorkspaceStatus.Broken)
        assertTrue((status as WorkspaceStatus.Broken).reason.contains("Teleporting"))
    }

    @Test
    fun aWrongPayloadShapeBecomesBroken() {
        val encoded = converter.fromStatus(WorkspaceStatus.Importing(0.5f))
        val wrongShape = encoded.replace("\"progress\":0.5", "\"progress\":\"fast\"")

        assertTrue(wrongShape != encoded)
        assertTrue(converter.toStatus(wrongShape) is WorkspaceStatus.Broken)
    }

    @Test
    fun theEmptyStringBecomesBroken() {
        val status = converter.toStatus("")

        assertTrue(status is WorkspaceStatus.Broken)
        assertTrue((status as WorkspaceStatus.Broken).reason.contains("<empty>"))
    }

    @Test
    fun anObjectWithoutATypeBecomesBrokenAndKeepsTheExcerpt() {
        val status = converter.toStatus("{}")

        assertTrue(status is WorkspaceStatus.Broken)
        assertFalse(status is WorkspaceStatus.Ready)
        assertTrue(
            "the persisted value must remain visible in the reason",
            (status as WorkspaceStatus.Broken).reason.contains("{}")
        )
    }

    @Test
    fun anExplicitNullTypeBecomesBroken() {
        val status = converter.toStatus("""{"type":null}""")

        assertTrue(status is WorkspaceStatus.Broken)
        assertFalse(status is WorkspaceStatus.Ready)
        assertTrue((status as WorkspaceStatus.Broken).reason.contains("type"))
    }

    @Test
    fun jsonNullBecomesBrokenAndIsNotTreatedAsAbsent() {
        val status = converter.toStatus("null")

        assertTrue(status is WorkspaceStatus.Broken)
        assertFalse(status is WorkspaceStatus.Ready)
        assertTrue((status as WorkspaceStatus.Broken).reason.contains("null"))
    }

    @Test
    fun aBareReadyStringIsNotALegacyFormAndBecomesBroken() {
        val status = converter.toStatus("\"Ready\"")

        assertTrue("a bare string must never be promoted to Ready", status is WorkspaceStatus.Broken)
        assertFalse(status is WorkspaceStatus.Ready)
        assertTrue((status as WorkspaceStatus.Broken).reason.contains("Ready"))
    }

    @Test
    fun theExcerptIsBoundedAndControlCharactersAreEscaped() {
        val raw = "bad\n" + "x".repeat(300)
        val status = converter.toStatus(raw) as WorkspaceStatus.Broken

        assertTrue("the reason must show the newline escape", status.reason.contains("\\n"))
        val excerpt = status.reason.substringAfter("could not be read: ")
        assertTrue("the excerpt must be bounded", excerpt.length <= 161)
        assertTrue("a truncation marker must be visible", excerpt.endsWith("…"))
    }

    @Test
    fun anOversizedCorruptValueIsBoundedWithoutEscapingTheWholeInput() {
        // A multi-megabyte column must not be fully escaped before the
        // 160-character bound is applied. The exact length assertion also
        // proves the escape loop stops at the bound instead of walking the
        // whole value.
        val raw = "x".repeat(1_000_000)
        val status = converter.toStatus(raw) as WorkspaceStatus.Broken

        val excerpt = status.reason.substringAfter("could not be read: ")
        assertEquals("160 escaped characters plus the ellipsis", 161, excerpt.length)
        assertTrue(excerpt.endsWith("…"))
        assertEquals("the excerpt is pure ASCII here", raw.take(160), excerpt.dropLast(1))
    }

    @Test
    fun anEscapeOvershootingTheBoundIsTruncatedAndStillTerminated() {
        // 159 plain characters then a control character: escaping the control
        // char would push past 160, so the prefix is truncated instead.
        val raw = "x".repeat(159) + "\u0001" + "y".repeat(50)
        val status = converter.toStatus(raw) as WorkspaceStatus.Broken

        val excerpt = status.reason.substringAfter("could not be read: ")
        assertEquals(161, excerpt.length)
        assertTrue(excerpt.endsWith("…"))
        assertFalse("the unescaped control character must not leak", excerpt.contains("\u0001"))
    }
}
