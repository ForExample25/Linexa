package com.fem.linexa.service.runtime.features

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * [XdgOpenProvisioner] — the pure guest-side half of the Open URL
 * feature.
 *
 * Everything asserted here runs without Android and without a guest: the shim
 * is a string, the install/uninstall commands are strings, and the two pieces
 * that consume guest-controlled bytes ([decodeRecord] and [validateUrl]) are
 * pure functions. That is deliberate — the URL allowlist is the feature's
 * security boundary, so its whole rejection matrix belongs in fast JUnit tests
 * rather than in an on-device check.
 */
class XdgOpenProvisionerTest {

    @get:Rule
    val temp = TemporaryFolder()

    // ── the shim script ──

    @Test
    fun theShimIsAPosixShellScript() {
        val script = XdgOpenProvisioner.shimScript()

        assertTrue("must be runnable by exec", script.startsWith("#!/bin/sh\n"))
        assertTrue("the spool directory is baked in", script.contains("dir='${XdgOpenProvisioner.SPOOL_GUEST_DIR}'"))
        assertTrue("only http(s) is forwarded", script.contains("[Hh][Tt][Tt][Pp]://*"))
        assertTrue("only http(s) is forwarded", script.contains("[Hh][Tt][Tt][Pp][Ss]://*"))
        assertTrue("the record is written atomically", script.contains("mv "))
        assertTrue("records end with the committed extension", script.contains(XdgOpenProvisioner.RECORD_EXTENSION))
        assertTrue("the nonce is in the payload", script.contains("nonce="))
    }

    @Test
    fun theShimNeverFailsTheCallingScript() {
        val script = XdgOpenProvisioner.shimScript()

        // No `set -e`, no bare failing command as the last statement: every
        // error path in the shim is an explicit `exit 0`.
        assertFalse(script.contains("set -e"))
        assertTrue(script.trimEnd().endsWith("exit 0"))
        assertTrue("a missing argument is a no-op", script.contains("url=\"\$1\""))
    }

    @Test
    fun theInstallCommandDeliversTheScriptWithoutGuestExpansion() {
        val command = XdgOpenProvisioner.installCommand()

        assertTrue(command.contains("<<'LINEXA_EOF'"))
        assertTrue(command.contains("cat > ${XdgOpenProvisioner.SHIM_GUEST_PATH}"))
        assertTrue(command.contains("chmod 0755 ${XdgOpenProvisioner.SHIM_GUEST_PATH}"))
        assertTrue(command.contains("chmod 0777 ${XdgOpenProvisioner.SPOOL_GUEST_DIR}"))
        assertTrue(command.contains(XdgOpenProvisioner.shimScript()))
    }

    @Test
    fun theUninstallCommandRemovesTheShimAndPendingRecords() {
        val command = XdgOpenProvisioner.uninstallCommand()

        assertTrue(command.contains("rm -f ${XdgOpenProvisioner.SHIM_GUEST_PATH}"))
        assertTrue(command.contains("${XdgOpenProvisioner.SPOOL_GUEST_DIR}/*${XdgOpenProvisioner.RECORD_EXTENSION}"))
        assertTrue(command.contains("${XdgOpenProvisioner.SPOOL_GUEST_DIR}/*${XdgOpenProvisioner.RECORD_TEMP_EXTENSION}"))
        assertTrue("idempotent even on a guest with no shim", command.trim().endsWith("exit 0"))
    }

    // ── record decoding ──

    private fun record(nonce: String, url: String, trailingNul: Boolean = true): ByteArray =
        ("$nonce\u0000$url" + if (trailingNul) "\u0000" else "").toByteArray()

    @Test
    fun aWellFormedRecordDecodes() {
        val request = XdgOpenProvisioner.decodeRecord(record("1234-0", "https://example.com/callback?code=x"))

        assertNotNull(request)
        assertEquals("1234-0", request!!.nonce)
        assertEquals("https://example.com/callback?code=x", request.url)
    }

    @Test
    fun theTrailingSeparatorIsOptional() {
        // `printf` writes it; a hand-written or truncated record may not. Both
        // are unambiguous because the shim never emits more than two fields.
        assertNotNull(XdgOpenProvisioner.decodeRecord(record("1234-0", "https://example.com", trailingNul = false)))
    }

    @Test
    fun anEmptyRecordIsRejected() {
        assertNull(XdgOpenProvisioner.decodeRecord(ByteArray(0)))
    }

    @Test
    fun anOversizedRecordIsRejectedBeforeAllocating() {
        val oversized = ByteArray(XdgOpenProvisioner.MAX_RECORD_BYTES + 1) { 'a'.code.toByte() }
        assertNull(XdgOpenProvisioner.decodeRecord(oversized))
    }

    @Test
    fun aRecordWithoutExactlyTwoFieldsIsRejected() {
        assertNull(XdgOpenProvisioner.decodeRecord("just-a-nonce\u0000".toByteArray()))
        assertNull(XdgOpenProvisioner.decodeRecord("a\u0000b\u0000c\u0000".toByteArray()))
        assertNull(XdgOpenProvisioner.decodeRecord("\u0000https://example.com\u0000".toByteArray()))
    }

    @Test
    fun aNonceThatIsNotFilenameSafeIsRejected() {
        val nonce = "a".repeat(XdgOpenProvisioner.MAX_NONCE_CHARS + 1)
        assertNull(XdgOpenProvisioner.decodeRecord(record(nonce, "https://example.com")))
        assertNull(XdgOpenProvisioner.decodeRecord(record("../escape", "https://example.com")))
        assertNull(XdgOpenProvisioner.decodeRecord(record("has space", "https://example.com")))
    }

    @Test
    fun anEmptyUrlIsRejected() {
        assertNull(XdgOpenProvisioner.decodeRecord("1234-0\u0000\u0000".toByteArray()))
    }

    // ── URL validation: the scheme allowlist ──

    private fun assertRejected(url: String) {
        assertNull("must be rejected: $url", XdgOpenProvisioner.validateUrl(url))
    }

    @Test
    fun webUrlsAreAcceptedUnchanged() {
        val urls = listOf(
            "https://example.com",
            "http://example.com/",
            "https://example.com/oauth/callback?code=abc&state=xyz",
            "HTTPS://EXAMPLE.COM/PATH",
            "http://127.0.0.1:8080/health",
            "http://[::1]:8080/",
            "https://example.com:8443/a/b#fragment"
        )
        urls.forEach { assertEquals(it, XdgOpenProvisioner.validateUrl(it)) }
    }

    @Test
    fun nonWebSchemesAreRejectedEvenThoughTheyParse() {
        // The list is an ALLOWLIST: these are rejected because they are not
        // http/https, not because each one was individually blocklisted.
        listOf(
            "file:///etc/passwd",
            "file://host/path",
            "content://com.android.providers.media.documents/document/1",
            "javascript:alert(1)",
            "data:text/html,<script>alert(1)</script>",
            "intent://scan/#Intent;scheme=zxing;package=com.example;end",
            "ftp://example.com/file",
            "mailto:user@example.com",
            "tel:+15551234567",
            "chrome://settings",
            "linexa://workspace/1"
        ).forEach(::assertRejected)
    }

    @Test
    fun relativeAndOpaqueInputsAreRejected() {
        listOf(
            "",
            "example.com",
            "//example.com/path",
            "/etc/passwd",
            "https:example.com"
        ).forEach(::assertRejected)
    }

    @Test
    fun aUrlWithNoHostIsRejected() {
        listOf("http://", "https://", "https:///path", "http:///x").forEach(::assertRejected)
    }

    @Test
    fun embeddedUserInfoIsRejected() {
        // The classic deception: a human sees "trusted" and the browser goes to
        // evil.example.
        listOf(
            "https://trusted@evil.example",
            "https://user:pass@evil.example/",
            "http://a@b@c.example/"
        ).forEach(::assertRejected)
    }

    @Test
    fun whitespaceControlsAndBackslashesAreRejected() {
        listOf(
            "https://exa mple.com",
            "https://example.com/a\tb",
            "https://example.com/a\nb",
            "https://example.com/a\rb",
            "https://example.com/\u0000",
            "https://example.com\\@evil.example/",
            "https://example.com/a\\b"
        ).forEach(::assertRejected)
    }

    @Test
    fun anOverlongUrlIsRejected() {
        val prefix = "https://example.com/"
        val atLimit = prefix + "a".repeat(XdgOpenProvisioner.MAX_URL_CHARS - prefix.length)
        assertEquals(atLimit.length, XdgOpenProvisioner.MAX_URL_CHARS)
        assertEquals(atLimit, XdgOpenProvisioner.validateUrl(atLimit))

        assertRejected(atLimit + "a")
    }

    @Test
    fun aMalformedAuthorityIsRejected() {
        listOf(
            "https://example.com:bad/",
            "https://[::1/",
            "https://exa%zzmple.com/"
        ).forEach(::assertRejected)
    }

    // ── the record → URL chain ──

    @Test
    fun aDecodedRecordStillNeedsUrlValidation() {
        val directory = temp.newFolder("spool")
        // A record the shim itself would never write, but a guest can.
        val file = File(directory, "1234-0${XdgOpenProvisioner.RECORD_EXTENSION}")
        file.writeBytes(record("1234-0", "file:///etc/passwd"))

        val request = XdgOpenProvisioner.decodeRecord(file.readBytes())
        assertNotNull("the record is structurally valid", request)
        assertNull("but the URL is not allowed", XdgOpenProvisioner.validateUrl(request!!.url))
    }
}
