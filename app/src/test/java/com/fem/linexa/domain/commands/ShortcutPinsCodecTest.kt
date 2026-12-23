package com.fem.linexa.domain.commands

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * persistence and mutation rules for the launcher's hidden set.
 *
 * The hidden list lives in the existing pins payload. These tests pin the two
 * properties the UI relies on: old payloads (without `hidden`) still decode,
 * and hiding/unhiding never changes pins, favorites or install state.
 */
class ShortcutPinsCodecTest {

    @Test
    fun hiddenIdsRoundTripThroughTheCodec() {
        val pins = ShortcutPins(
            pinned = listOf("builtin:python"),
            favorites = listOf("builtin:firefox"),
            hidden = listOf("builtin:gimp", "builtin:inkscape")
        )
        assertEquals(pins, ShortcutPinsCodec.decode(ShortcutPinsCodec.encode(pins)))
    }

    @Test
    fun aLegacyPayloadWithoutHiddenDecodesWithAnEmptyHiddenSet() {
        val legacy = """{"pinned":["builtin:python"],"favorites":["builtin:firefox"]}"""
        assertEquals(
            ShortcutPins(
                pinned = listOf("builtin:python"),
                favorites = listOf("builtin:firefox"),
                hidden = emptyList()
            ),
            ShortcutPinsCodec.decode(legacy)
        )
    }

    @Test
    fun hidingDoesNotTouchPinnedOrFavorites() {
        val original = ShortcutPins(
            pinned = listOf("builtin:python"),
            favorites = listOf("builtin:firefox")
        )
        val hidden = original.withHidden("builtin:gimp", hidden = true)

        assertEquals(listOf("builtin:python"), hidden.pinned)
        assertEquals(listOf("builtin:firefox"), hidden.favorites)
        assertTrue(hidden.isHidden("builtin:gimp"))
        assertFalse(original.isHidden("builtin:gimp"))
    }

    @Test
    fun unhideRemovesOnlyTheHiddenId() {
        val hidden = ShortcutPins(
            pinned = listOf("builtin:python"),
            hidden = listOf("builtin:gimp", "builtin:inkscape")
        )
        val shown = hidden.withHidden("builtin:gimp", hidden = false)

        assertEquals(listOf("builtin:inkscape"), shown.hidden)
        assertEquals(listOf("builtin:python"), shown.pinned)
        assertFalse(shown.isHidden("builtin:gimp"))
        assertTrue(shown.isHidden("builtin:inkscape"))
    }

    @Test
    fun hidingAnAlreadyHiddenIdDoesNotReorderTheList() {
        val pins = ShortcutPins(hidden = listOf("builtin:gimp", "builtin:inkscape"))
        assertEquals(pins, pins.withHidden("builtin:gimp", hidden = true))
    }

    @Test
    fun blankHiddenIdsAreDroppedAndTheCapIsEnforced() {
        val ids = (1..30).map { "builtin:app-$it" }
        val payload = """{"hidden":["",${ids.joinToString(",") { "\"$it\"" }}]}"""
        val decoded = ShortcutPinsCodec.decode(payload)

        assertEquals(ShortcutPins.MAX_PER_LIST, decoded.hidden.size)
        assertEquals(ids.take(ShortcutPins.MAX_PER_LIST), decoded.hidden)
    }
}
