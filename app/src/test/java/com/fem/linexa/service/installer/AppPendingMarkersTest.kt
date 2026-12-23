package com.fem.linexa.service.installer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * the `app.pending` attribute codec is pure and tolerant.
 *
 * The marker is the only durable evidence that a package operation was in
 * flight when the process died, so the tests pin both directions: a valid
 * marker round-trips exactly, and a corrupt/partial value can never crash
 * startup or resurrect an app forever.
 */
class AppPendingMarkersTest {

    private fun marker(
        appId: String = "builtin:python",
        operation: PendingOperation = PendingOperation.INSTALL,
        since: Long = 1_700_000_000_000L
    ) = PendingAppOperation(appId, operation, since)

    @Test
    fun `absent or corrupt values parse as no markers`() {
        listOf(
            null,
            "",
            "   ",
            "{",
            "[]",
            "null",
            "\"install\"",
            """{"a":1}""",
            """{"a":{"op":"install"}}""",
            """{"a":{"op":"bogus","since":1}}""",
            """{"a":{"op":"install","since":"soon"}}"""
        ).forEach { raw ->
            assertTrue("raw=$raw", AppPendingMarkers.parse(raw).isEmpty())
        }
    }

    @Test
    fun `encode then parse round-trips every operation`() {
        val markers = mapOf(
            "builtin:python" to marker(operation = PendingOperation.INSTALL),
            "builtin:git" to marker("builtin:git", PendingOperation.REMOVE, 42L)
        )

        assertEquals(markers, AppPendingMarkers.parse(AppPendingMarkers.encode(markers)))
    }

    @Test
    fun `withMarker preserves other apps and overwrites the same app`() {
        val first = marker("a", since = 1L)
        val other = marker("b", operation = PendingOperation.REMOVE, since = 2L)
        val replacement = marker("a", operation = PendingOperation.REMOVE, since = 3L)

        val raw = AppPendingMarkers.withMarker(AppPendingMarkers.withMarker(null, first), other)
        val afterReplace = AppPendingMarkers.withMarker(raw, replacement)

        assertEquals(
            mapOf("a" to replacement, "b" to other),
            AppPendingMarkers.parse(afterReplace)
        )
    }

    @Test
    fun `withoutApps removes only the named apps and nulls an empty map`() {
        val a = marker("a", since = 1L)
        val b = marker("b", since = 2L)
        val raw = AppPendingMarkers.encode(mapOf("a" to a, "b" to b))

        assertEquals(
            mapOf("b" to b),
            AppPendingMarkers.parse(AppPendingMarkers.withoutApps(raw, listOf("a")))
        )
        assertNull(AppPendingMarkers.withoutApps(raw, listOf("a", "b")))
        assertNull(AppPendingMarkers.withoutApps(null, listOf("a")))
    }

    @Test
    fun `withoutAppsBefore never clears a marker written after the probe started`() {
        val old = marker("a", since = 100L)
        val newer = marker("a", since = 300L)
        val raw = AppPendingMarkers.encode(mapOf("a" to old))

        // Probe started at 200: the old marker is resolved.
        assertNull(AppPendingMarkers.withoutAppsBefore(raw, listOf("a"), 200L))

        // A job started at 300 (after the probe) keeps its marker.
        val afterNewJob = AppPendingMarkers.encode(mapOf("a" to newer))
        assertEquals(
            mapOf("a" to newer),
            AppPendingMarkers.parse(
                AppPendingMarkers.withoutAppsBefore(afterNewJob, listOf("a"), 200L)
            )
        )
    }

    @Test
    fun `canonical encoding is stable and lower-case`() {
        val raw = """{"a":{"op":"INSTALL","since":7,"ignored":true}}"""

        val parsed = AppPendingMarkers.parse(raw)
        assertEquals(PendingOperation.INSTALL, parsed.getValue("a").operation)
        assertEquals(
            """{"a":{"op":"install","since":7}}""",
            AppPendingMarkers.encode(parsed)
        )
    }
}
