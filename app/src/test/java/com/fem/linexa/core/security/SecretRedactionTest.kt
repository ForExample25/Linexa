package com.fem.linexa.core.security

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 *  device regression: the pty echoed the launch command
 * (`cd … && export NAME='value' && app`) and the transcript tail written to
 * `linexa.log` contained the secret value. These pins keep the diagnostic
 * command shape while removing the value.
 */
class SecretRedactionTest {

    private val secret = "secret-123"

    @Test
    fun echoedLaunchCommandKeepsItsShapeWithoutTheValue() {
        val line = "linexa@localhost:~$ cd '/tmp' && export LINEHA_TEST='secret-123' && btop 'debug'"

        val redacted = SecretRedaction.redact(line)

        assertEquals(
            "linexa@localhost:~$ cd '/tmp' && export LINEHA_TEST=*** && btop 'debug'",
            redacted
        )
        assertFalse(redacted.contains(secret))
    }

    @Test
    fun envListingLineIsRedacted() {
        val redacted = SecretRedaction.redact("LINEHA_TEST=secret-123")

        assertEquals("LINEHA_TEST=***", redacted)
        assertFalse(redacted.contains(secret))
    }

    @Test
    fun everyAssignmentInAMultiVariableExportIsRedacted() {
        val line = "export API_TOKEN='secret-123' OTHER='second' && app"

        val redacted = SecretRedaction.redact(line)

        assertFalse(redacted.contains(secret))
        assertFalse(redacted.contains("second"))
        assertTrue(redacted.startsWith("export API_TOKEN=***"))
        assertTrue(redacted.endsWith("&& app"))
    }

    @Test
    fun anEmbeddedSingleQuoteCannotLeaveAFragmentOfTheValue() {
        val line = """export KEY='it'\''s a secret' && app"""

        val redacted = SecretRedaction.redact(line)

        assertFalse(redacted.contains("secret"))
        assertTrue(redacted.contains("KEY=***"))
        assertTrue(redacted.endsWith("&& app"))
    }

    @Test
    fun ordinaryDiagnosticsAreUnchanged() {
        val text = """
            Unknown argument: debug
            Use -h or --help for help.
            ERROR: Exception in Shared::init() -> filesystem error
            linexa@localhost:/tmp$ pwd
        """.trimIndent()

        assertEquals(text, SecretRedaction.redact(text))
    }

    @Test
    fun lowercaseAssignmentsSurviveBecauseTheyAreNotEnv() {
        val line = "result=42 exit=failed"

        assertEquals(line, SecretRedaction.redact(line))
    }

    @Test
    fun emptyTextStaysEmpty() {
        assertEquals("", SecretRedaction.redact(""))
    }
}
