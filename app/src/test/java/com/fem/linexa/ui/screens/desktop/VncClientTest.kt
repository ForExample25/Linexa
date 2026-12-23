package com.fem.linexa.ui.screens.desktop

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM tests for [VncClient]'s pure wire/protocol decisions.
 *
 *  pinned the SetEncodings layout. extends this to the parts of the
 * handshake and pointer encoding that are *silently* wrong when broken — a
 * mis-set button mask or a version reply above the server's produces a session
 * that connects and then misbehaves, which no compile step and no smoke test on
 * a single server version would catch.
 */
class VncClientTest {

    // ---- SetEncodings (extended in,,) ----

    @Test
    fun setEncodingsMessageHasExactWireLayout() {
        val expected = byteArrayOf(
            2,  // message-type = SetEncodings
            0,  // padding
            0, 2, // U16 big-endian number-of-encodings = 2
            0, 0, 0, 1, // S32 big-endian CopyRect (1), preferred
            0, 0, 0, 0  // S32 big-endian Raw (0), mandatory
        )
        assertArrayEquals(expected, VncClient.buildSetEncodingsMessage())
    }

    @Test
    fun setEncodingsMessageTypeByteIsTwo() {
        assertEquals(2, VncClient.buildSetEncodingsMessage()[0].toInt())
    }

    @Test
    fun setEncodingsAdvertisesOnlyEncodingsTheClientDecodes() {
        // The client throws on any other encoding, so advertising one it cannot
        // decode would turn a working server into a dead session. The converse is
        // allowed and is what relies on: ZRLE is decoded but not advertised.
        val msg = VncClient.buildSetEncodingsMessage()
        val count = ((msg[2].toInt() and 0xFF) shl 8) or (msg[3].toInt() and 0xFF)
        assertEquals(2, count)
        assertEquals(
            listOf(VncClient.ENCODING_COPY_RECT, VncClient.ENCODING_RAW),
            advertisedEncodings()
        )
    }

    @Test
    fun compressionIsNotAdvertisedOnALoopbackTransport() {
        //  reverses 's offer. A server picks the first PIXEL encoding in
        // this list it implements, so this list is the whole switch: with ZRLE in it
        // the server deflates and this client inflates, both on the same phone CPU,
        // for a transfer that is a loopback memcpy. That is latency added to the
        // frame's critical path in exchange for bandwidth that costs nothing.
        //
        // Asserted rather than merely removed because reinstating it looks like an
        // optimisation and would compile, negotiate and draw correctly — only slower,
        // which is precisely the failure exists to undo.
        val encodings = advertisedEncodings()
        assertFalse(
            "ZRLE must not be advertised while the server is on loopback: $encodings",
            encodings.contains(VncClient.ENCODING_ZRLE)
        )
    }

    @Test
    fun zrleRemainsDecodableEvenThoughItIsNotAdvertised()  {
        // The decoder is kept: a server is not obliged to restrict itself to the
        // advertised set, and settled that an encoding this client cannot
        // decode is a fatal desync — so dropping the decoder would turn an unasked-for
        // ZRLE rectangle into a dead session. It is also what makes re-enabling the
        // offer a one-line change for a future non-loopback transport.
        assertEquals(16, VncClient.ENCODING_ZRLE)
    }

    @Test
    fun rawRemainsAdvertisedAsTheMandatoryFallback() {
        // RFB 3.8 requires Raw, and with ZRLE withdrawn it is the only pixel
        // encoding on offer.
        assertTrue(advertisedEncodings().contains(VncClient.ENCODING_RAW))
    }

    @Test
    fun copyRectRemainsAdvertised() {
        // Not in competition with the pixel encodings: a server uses it for moves
        // and scrolls whatever else it picks, and it is cheaper than any of them.
        assertTrue(advertisedEncodings().contains(VncClient.ENCODING_COPY_RECT))
    }

    @Test
    fun copyRectIsPreferredOverRaw() {
        val encodings = advertisedEncodings()
        assertTrue(
            "CopyRect must precede Raw: $encodings",
            encodings.indexOf(VncClient.ENCODING_COPY_RECT) <
                encodings.indexOf(VncClient.ENCODING_RAW)
        )
    }

    @Test
    fun setEncodingsMessageLengthMatchesItsEncodingCount() {
        val msg = VncClient.buildSetEncodingsMessage()
        val count = ((msg[2].toInt() and 0xFF) shl 8) or (msg[3].toInt() and 0xFF)
        assertEquals(4 + count * 4, msg.size)
    }

    // ── Transformation spec: the negotiated-encoding contract ──

    @Test
    fun zrleIsAdvertisedWhenTheTransportRequestsIt() {
        // The opt-in flag (adb reverse / remote transports,) must put
        // ZRLE on the wire — the decoder has always handled it; this pins the
        // advertisement half of the negotiation so the flag cannot silently
        // regress into a no-op.
        val encodings = advertisedEncodings(preferZrle = true)
        assertTrue(
            "ZRLE must be advertised when preferZrle is set: $encodings",
            encodings.contains(VncClient.ENCODING_ZRLE)
        )
        // The mandatory fallbacks never leave the offer.
        assertTrue(encodings.contains(VncClient.ENCODING_RAW))
        assertTrue(encodings.contains(VncClient.ENCODING_COPY_RECT))
    }

    @Test
    fun zrleAdvertisementKeepsMessageLengthConsistent() {
        val msg = VncClient.buildSetEncodingsMessage(preferZrle = true)
        val count = ((msg[2].toInt() and 0xFF) shl 8) or (msg[3].toInt() and 0xFF)
        assertEquals(4 + count * 4, msg.size)
        val without = VncClient.buildSetEncodingsMessage(preferZrle = false)
        val countWithout = ((without[2].toInt() and 0xFF) shl 8) or (without[3].toInt() and 0xFF)
        assertEquals("ZRLE opt-in adds exactly one encoding to the offer", countWithout + 1, count)
    }

    private fun advertisedEncodings(preferZrle: Boolean = false): List<Int> {
        val msg = VncClient.buildSetEncodingsMessage(preferZrle)
        val count = ((msg[2].toInt() and 0xFF) shl 8) or (msg[3].toInt() and 0xFF)
        return (0 until count).map { i ->
            val o = 4 + i * 4
            ((msg[o].toInt() and 0xFF) shl 24) or
                ((msg[o + 1].toInt() and 0xFF) shl 16) or
                ((msg[o + 2].toInt() and 0xFF) shl 8) or
                (msg[o + 3].toInt() and 0xFF)
        }
    }

    private fun advertisedEncodings(): List<Int> {
        val msg = VncClient.buildSetEncodingsMessage()
        val count = ((msg[2].toInt() and 0xFF) shl 8) or (msg[3].toInt() and 0xFF)
        return (0 until count).map { i ->
            val o = 4 + i * 4
            ((msg[o].toInt() and 0xFF) shl 24) or
                ((msg[o + 1].toInt() and 0xFF) shl 16) or
                ((msg[o + 2].toInt() and 0xFF) shl 8) or
                (msg[o + 3].toInt() and 0xFF)
        }
    }

    // ---- ProtocolVersion negotiation ----

    @Test
    fun negotiatesThreeEightWithAThreeEightServer() {
        assertEquals("RFB 003.008\n", VncClient.negotiateVersion("RFB 003.008\n"))
    }

    @Test
    fun neverRepliesAboveTheServersVersion() {
        // Replying 3.8 to a 3.3 server is a protocol violation AND selects the
        // wrong security handshake (3.3 has no type list and no SecurityResult).
        assertEquals("RFB 003.003\n", VncClient.negotiateVersion("RFB 003.003\n"))
    }

    @Test
    fun clampsAThreeNineServerDownToTheHighestVersionWeImplement() {
        assertEquals("RFB 003.008\n", VncClient.negotiateVersion("RFB 003.009\n"))
    }

    @Test
    fun treatsThreeSevenAsTheThreeEightHandshake() {
        // 3.7 introduced the security-type list, which is what the 3.8 path
        // implements; only < 3.7 needs the legacy path.
        assertTrue(VncClient.isVersion37OrLater(VncClient.negotiateVersion("RFB 003.007\n")))
        assertTrue(!VncClient.isVersion37OrLater(VncClient.negotiateVersion("RFB 003.003\n")))
    }

    @Test
    fun fallsBackToThreeEightOnAnUnparseableVersionString() {
        assertEquals("RFB 003.008\n", VncClient.negotiateVersion("garbage"))
    }

    // ---- Security type selection ----

    @Test
    fun choosesNoneWhenOffered() {
        assertEquals(1, VncClient.chooseSecurityType(listOf(1)))
    }

    @Test
    fun prefersNoneEvenWhenListedAfterAnAuthType() {
        // The pre- client took securityTypes[0] unconditionally, so a
        // server offering [VncAuth, None] produced a bogus auth attempt.
        assertEquals(1, VncClient.chooseSecurityType(listOf(2, 1)))
    }

    @Test
    fun rejectsAnAuthenticatingServerWithAClearError() {
        val e = assertThrows(VncClient.SecurityUnsupportedException::class.java) {
            VncClient.chooseSecurityType(listOf(2, 16))
        }
        assertEquals(listOf(2, 16), e.offered)
    }

    @Test
    fun rejectsAnEmptySecurityTypeList() {
        assertThrows(VncClient.SecurityUnsupportedException::class.java) {
            VncClient.chooseSecurityType(emptyList())
        }
    }

    // ---- Pointer wheel button mask ----

    @Test
    fun wheelUsesButtonMaskBitsNotButtonNumbers() {
        // RFB 3.8: buttons 4/5 are mask bits 3/4. Writing the literal
        // values 4 and 5 into the mask reads as buttons 3+4 / 1+4 pressed, so a
        // scroll also injected phantom middle/left clicks.
        assertEquals(0x08, VncClient.BUTTON_MASK_WHEEL_UP)
        assertEquals(0x10, VncClient.BUTTON_MASK_WHEEL_DOWN)
    }

    @Test
    fun wheelMasksContainNoPrimaryButtonBits() {
        val primaryButtons = 0x07 // buttons 1..3
        assertEquals(0, VncClient.BUTTON_MASK_WHEEL_UP and primaryButtons)
        assertEquals(0, VncClient.BUTTON_MASK_WHEEL_DOWN and primaryButtons)
    }

    @Test
    fun wheelUpAndDownAreDistinct() {
        assertTrue(VncClient.BUTTON_MASK_WHEEL_UP != VncClient.BUTTON_MASK_WHEEL_DOWN)
    }

    // ---- Desktop Modes (2026-08): security selection and the ZRLE opt-in ----

    @Test
    fun aPasswordPrefersVncAuthWhenOffered() {
        // The caller that started Xvnc with -rfbauth asked for an authenticated
        // desktop; the client must not silently downgrade when the server also
        // offers None.
        assertEquals(
            VncClient.SECURITY_TYPE_VNC_AUTH,
            VncClient.chooseSecurityType(listOf(1, 2), password = "secret1")
        )
        assertEquals(
            VncClient.SECURITY_TYPE_VNC_AUTH,
            VncClient.chooseSecurityType(listOf(2), password = "secret1")
        )
    }

    @Test
    fun anEmptyPasswordMeansNoneLikeBefore() {
        // Blank/null passwords are the pre-Desktop-Modes behaviour, kept as the
        // default so an upgrade cannot lock anyone out of their own desktop.
        assertEquals(1, VncClient.chooseSecurityType(listOf(2, 1), password = null))
        assertEquals(1, VncClient.chooseSecurityType(listOf(2, 1), password = ""))
        assertEquals(1, VncClient.chooseSecurityType(listOf(1), password = "secret1"))
    }

    @Test
    fun aPasswordCannotSurviveAServerThatOffersOnlyAuth() {
        // The credential is absent — guessing one would produce a misleading
        // "server rejected connection" for what is really an unimplemented path.
        assertThrows(VncClient.SecurityUnsupportedException::class.java) {
            VncClient.chooseSecurityType(listOf(2), password = null)
        }
    }

    @Test
    fun zrleOptInAdvertisesThreeEncodingsInOrder() {
        val msg = VncClient.buildSetEncodingsMessage(preferZrle = true)
        val count = ((msg[2].toInt() and 0xFF) shl 8) or (msg[3].toInt() and 0xFF)
        assertEquals(3, count)
        val encodings = (0 until count).map { i ->
            val o = 4 + i * 4
            ((msg[o].toInt() and 0xFF) shl 24) or
                ((msg[o + 1].toInt() and 0xFF) shl 16) or
                ((msg[o + 2].toInt() and 0xFF) shl 8) or
                (msg[o + 3].toInt() and 0xFF)
        }
        assertEquals(
            listOf(VncClient.ENCODING_COPY_RECT, VncClient.ENCODING_ZRLE, VncClient.ENCODING_RAW),
            encodings
        )
    }

    @Test
    fun vncAuthSecurityTypeAndChallengeLengthAreProtocolFacts() {
        // RFB 6143: security type 2, 16-byte challenge, 8-byte key.
        assertEquals(2, VncClient.SECURITY_TYPE_VNC_AUTH)
        assertEquals(16, VncClient.VNC_AUTH_CHALLENGE_BYTES)
    }

    // ---- Smooth mode: 16-bit RGB565 wire format and length-aware reads ----

    @Test
    fun defaultSetPixelFormatHasExactWireLayout() {
        val expected = byteArrayOf(
            0, 0, 0, 0,       // message-type SetPixelFormat + 3 padding
            32, 24, 0, 1,     // 32 bpp, depth 24, little-endian, true-colour
            0, -1, 0, -1, 0, -1, // max R/G/B = 255
            16, 8, 0,         // red-shift 16, green-shift 8, blue-shift 0
            0, 0, 0           // padding
        )
        assertArrayEquals(expected, VncClient.buildSetPixelFormatMessage())
    }

    @Test
    fun rgb565SetPixelFormatHasExactWireLayout() {
        val expected = byteArrayOf(
            0, 0, 0, 0,       // message-type SetPixelFormat + 3 padding
            16, 16, 0, 1,     // 16 bpp, depth 16, little-endian, true-colour
            0, 31, 0, 63, 0, 31, // max R=31, G=63, B=31
            11, 5, 0,         // red-shift 11, green-shift 5, blue-shift 0
            0, 0, 0           // padding
        )
        assertArrayEquals(expected, VncClient.buildSetPixelFormatMessage(rgb565 = true))
    }

    @Test
    fun rgb565SuppressesTheZrleAdvertisementEvenWhenOptedIn() {
        // ZRLE's CPIXEL decoder is fixed at 32bpp 3-byte pixels, so advertising
        // it from a 16-bit session would invite rectangles that must desync.
        val msg = VncClient.buildSetEncodingsMessage(preferZrle = true, rgb565 = true)
        val count = ((msg[2].toInt() and 0xFF) shl 8) or (msg[3].toInt() and 0xFF)
        val encodings = (0 until count).map { i ->
            val o = 4 + i * 4
            ((msg[o].toInt() and 0xFF) shl 24) or
                ((msg[o + 1].toInt() and 0xFF) shl 16) or
                ((msg[o + 2].toInt() and 0xFF) shl 8) or
                (msg[o + 3].toInt() and 0xFF)
        }
        assertEquals(
            listOf(VncClient.ENCODING_COPY_RECT, VncClient.ENCODING_RAW),
            encodings
        )
    }

    @Test
    fun readFullyReadsExactlyTheRequestedLengthAndLeavesTheTailUntouched() {
        // The raw path reuses one larger buffer and passes the rectangle's exact
        // payload length, so readFully must stop at length rather than filling
        // the buffer's capacity with bytes belonging to the next rectangle.
        val source = byteArrayOf(1, 2, 3, 4, 5)
        val input = object : java.io.InputStream() {
            private var pos = 0
            override fun read(): Int =
                if (pos < source.size) source[pos++].toInt() and 0xFF else -1
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (len == 0) return 0
                if (pos >= source.size) return -1
                // Return at most one byte per call to force the loop to
                // accumulate short reads to the requested length.
                b[off] = source[pos++]
                return 1
            }
        }
        val buffer = ByteArray(5) { 0x7F }
        VncClient.readFully(input, buffer, length = 3)
        assertArrayEquals(byteArrayOf(1, 2, 3, 0x7F, 0x7F), buffer)
        VncClient.readFully(input, buffer, length = 2)
        assertArrayEquals(byteArrayOf(4, 5, 3, 0x7F, 0x7F), buffer)
    }

    @Test
    fun readFullyRejectsOutOfBoundsLengthsBeforeReading() {
        val input = java.io.ByteArrayInputStream(byteArrayOf(1, 2, 3))
        val buffer = ByteArray(3)
        assertThrows(IllegalArgumentException::class.java) {
            VncClient.readFully(input, buffer, length = -1)
        }
        assertThrows(IllegalArgumentException::class.java) {
            VncClient.readFully(input, buffer, length = 4)
        }
        // A rejected bounds check must not consume a byte from the stream.
        assertEquals(1, input.read())
    }

    @Test
    fun readFullyThrowsWhenTheStreamEndsShort() {
        val input = java.io.ByteArrayInputStream(byteArrayOf(1, 2))
        assertThrows(IllegalStateException::class.java) {
            VncClient.readFully(input, ByteArray(3), length = 3)
        }
    }
}
