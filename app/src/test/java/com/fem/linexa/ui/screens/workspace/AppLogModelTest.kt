package com.fem.linexa.ui.screens.workspace

import com.fem.linexa.domain.launcher.LauncherApp
import com.fem.linexa.service.installer.AppInstallCoordinator
import com.fem.linexa.service.installer.AppInstallJobLifecycle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * the log label, redaction boundary and copy/error model.
 *
 * The buffer is bounded, so the UI must say "recent"; the tests cross-check the
 * label's number against the coordinator's real constant. Redaction is
 * pattern-based and tested for every credential shape the model claims to
 * remove, plus an untouched real apt transcript (no over-redaction) and
 * idempotence.
 */
class AppLogModelTest {

    private val app = LauncherApp(
        id = "builtin:test",
        name = "Test",
        description = null,
        iconKey = null,
        category = null,
        launchCommand = "test",
        installCommand = "apt-get install -y test",
        removeCommand = null,
        verificationPackages = emptyList(),
        verificationExecutables = emptyList(),
        launchAsRoot = false
    )

    private fun job(
        output: String = "",
        message: String? = null,
        result: AppInstallCoordinator.JobState.Result? = null
    ) = AppInstallCoordinator.JobState(
        jobId = "job-1",
        app = app,
        operation = AppInstallCoordinator.JobState.Operation.INSTALL,
        phase = AppInstallCoordinator.JobState.Phase.INSTALLING,
        output = output,
        result = result,
        message = message
    )

    private fun redact(text: String) = AppLogRedactor.redact(text)

    @Test
    fun `the label is bounded by the coordinators real tail`() {
        assertEquals(2_000, AppInstallJobLifecycle.MAX_OUTPUT_CHARS)
        assertEquals(
            AppInstallJobLifecycle.MAX_OUTPUT_CHARS,
            AppLogModel.BOUNDED_TAIL_CHARS
        )
    }

    @Test
    fun `url userinfo is redacted`() {
        val out = redact("Fetching https://alice:s3cr3t@example.com/pkg.deb now")
        assertFalse(out.contains("s3cr3t"))
        assertFalse(out.contains("alice"))
        assertTrue(out.contains("https://<redacted>@example.com/pkg.deb"))
    }

    @Test
    fun `query credentials are redacted and keep the rest of the url`() {
        val out = redact(
            "GET https://example.com/f?token=abc123&arch=amd64&access_token=xyz"
        )
        assertFalse(out.contains("abc123"))
        assertFalse(out.contains("xyz"))
        assertTrue(out.contains("?token=<redacted>&arch=amd64&access_token=<redacted>"))
    }

    @Test
    fun `bearer headers are redacted`() {
        val out = redact("Authorization: Bearer eyJhbGciOiJIUzI1NiJ9.payload.sig")
        assertFalse(out.contains("eyJhbGciOiJIUzI1NiJ9"))
        assertTrue(out.contains("Authorization: Bearer <redacted>"))
    }

    @Test
    fun `environment assignments are redacted`() {
        val out = redact(
            "GITHUB_TOKEN=ghp_abcdefghijklmnopqrstuvwxyz0123456789\n" +
                "MY_API_KEY = super-secret-value"
        )
        assertFalse(out.contains("ghp_"))
        assertFalse(out.contains("super-secret-value"))
        assertTrue(out.contains("GITHUB_TOKEN=<redacted>"))
        assertTrue(out.contains("MY_API_KEY = <redacted>"))
    }

    @Test
    fun `explicit cli password flags are redacted`() {
        val out = redact("tool --password hunter2 --verbose")
        assertFalse(out.contains("hunter2"))
        assertTrue(out.contains("--password <redacted> --verbose"))
    }

    @Test
    fun `known token shapes are redacted without surrounding context`() {
        val github = redact("leaked ghp_abcdefghijklmnopqrstuvwxyz0123456789 here")
        val aws = redact("key AKIAIOSFODNN7EXAMPLE rotated")
        val jwt = redact(
            "value eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMjM0NTY3ODkwIn0." +
                "dozjgNryP4J3jVmNHl0w5N_XgL0n3I9PlFUP0THsR8U end"
        )
        assertFalse(github.contains("ghp_"))
        assertFalse(aws.contains("AKIAIOSFODNN7EXAMPLE"))
        assertFalse(jwt.contains("eyJhbGciOiJIUzI1NiJ9"))
        listOf(github, aws, jwt).forEach { assertTrue(it.contains("<redacted>")) }
    }

    @Test
    fun `private key blocks are redacted as a whole`() {
        val out = redact(
            "-----BEGIN OPENSSH PRIVATE KEY-----\n" +
                "b3BlbnNzaC1rZXktdjEAAAAABG5vbmUAAAA=\n" +
                "-----END OPENSSH PRIVATE KEY-----"
        )
        assertFalse(out.contains("b3BlbnNzaC1rZXktdjEAAAAABG5vbmUAAAA="))
        assertTrue(out.contains("<redacted>"))
    }

    @Test
    fun `normal package manager output is untouched`() {
        val transcript = """
            Reading package lists... Done
            Building dependency tree... Done
            Get:1 http://deb.debian.org/debian bookworm/main amd64 libssl3 amd64 3.0.11-1~deb12u2
            Unpacking libssl3:amd64 (3.0.11-1~deb12u2) ...
            Setting up libssl3:amd64 (3.0.11-1~deb12u2) ...
        """.trimIndent()
        assertEquals(transcript, redact(transcript))
    }

    @Test
    fun `redaction is idempotent`() {
        val once = redact(
            "https://u:p@host/x?token=abc password=hunter2 --token xyz GITHUB_TOKEN=ghp_abcdefghijklmnopqrstuvwxyz0123456789"
        )
        assertEquals(once, redact(once))
        assertFalse(once.contains("hunter2"))
        assertFalse(once.contains("abc"))
        assertFalse(once.contains("xyz"))
    }

    @Test
    fun `multiple secrets on one line are all redacted`() {
        val out = redact(
            "curl -H 'Authorization: Bearer abc123' https://u:p@host/x?a=1&secret=shh"
        )
        listOf("abc123", "shh", "u:p").forEach { assertFalse("leaked $it", out.contains(it)) }
    }

    @Test
    fun `recent output is redacted and trimmed`() {
        val out = AppLogModel.recentOutput(
            job(output = "line one\nTOKEN=abc123\n\n")
        )
        assertEquals("line one\nTOKEN=<redacted>", out)
        assertEquals("", AppLogModel.recentOutput(null))
    }

    @Test
    fun `the failure reason is redacted too`() {
        val out = AppLogModel.reason(job(message = "failed at https://u:p@host/x"))
        assertEquals("failed at https://<redacted>@host/x", out)
        assertNull(AppLogModel.reason(job(message = "   ")))
        assertNull(AppLogModel.reason(null))
    }

    @Test
    fun `copy text carries the reason before the output`() {
        val text = AppLogModel.copyText(
            job(output = "apt output", message = "verification failed")
        )
        assertEquals("verification failed\n\napt output", text)
        assertEquals("apt output", AppLogModel.copyText(job(output = "apt output")))
        assertEquals("only reason", AppLogModel.copyText(job(message = "only reason")))
        assertEquals("", AppLogModel.copyText(null))
    }

    @Test
    fun `has content requires a job with output or a reason`() {
        assertFalse(AppLogModel.hasContent(null))
        assertFalse(AppLogModel.hasContent(job()))
        assertTrue(AppLogModel.hasContent(job(output = "line")))
        assertTrue(AppLogModel.hasContent(job(message = "failed")))
    }
}
