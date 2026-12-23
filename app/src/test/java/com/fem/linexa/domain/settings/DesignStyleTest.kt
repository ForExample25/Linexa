package com.fem.linexa.domain.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Dual design system P1 — the design-style preference's persistence contract.
 *
 * Two properties carry real risk and are asserted rather than trusted: the
 * stored representation is the stable [DesignStyle.key] (an ordinal would
 * silently repoint every user's preference if entries were reordered), and
 * parsing is **total** — the value wraps the whole app's UI, so an unreadable
 * one must degrade to the default, never throw during startup.
 */
class DesignStyleTest {

    @Test
    fun promptNativeIsTheDefault() {
        // Decision D4: no stored preference — a fresh install, or an existing
        // install on the first run of a build that knows this setting — is
        // Prompt Native.
        assertEquals(DesignStyle.PROMPT_NATIVE, DesignStyle.DEFAULT)
        assertEquals(DesignStyle.PROMPT_NATIVE, DesignStyle.fromKey(null))
    }

    @Test
    fun theStoredKeysAreTheOnDiskContract() {
        // Asserted as literals: renaming one silently resets every user's style.
        assertEquals("prompt_native", DesignStyle.PROMPT_NATIVE.key)
        assertEquals("haven_evolved", DesignStyle.HAVEN_EVOLVED.key)
    }

    @Test
    fun everyStyleRoundTripsThroughItsStoredKey() {
        DesignStyle.entries.forEach { style ->
            assertEquals(style, DesignStyle.fromKey(style.key))
        }
    }

    @Test
    fun keysAreUnique() {
        val keys = DesignStyle.entries.map { it.key }
        assertEquals(keys.size, keys.toSet().size)
    }

    @Test
    fun parsingIsTotal() {
        listOf(null, "", " ", "PROMPT_NATIVE", "haven", "future_style", "0", "1").forEach { raw ->
            // Case-sensitive on purpose: the key is the contract, not the enum name.
            val parsed = DesignStyle.fromKey(raw)
            assertTrue("unreadable '$raw' must resolve to a real style", parsed in DesignStyle.entries)
            assertEquals("unreadable '$raw' must fall back to the default", DesignStyle.DEFAULT, parsed)
        }
    }

    @Test
    fun theStyleAxisIsIndependentOfTheOtherTwoPreferenceKeys() {
        // The three appearance axes live in separate on-disk entries.
        assertTrue(
            "no design-style key may collide with a colour-theme key",
            DesignStyle.entries.none { style -> ColorTheme.entries.any { it.key == style.key } }
        )
        assertTrue(
            "no design-style key may collide with a theme-mode key",
            DesignStyle.entries.none { style -> ThemeMode.entries.any { it.key == style.key } }
        )
    }
}
