package com.fem.linexa.data.settings

import com.fem.linexa.domain.settings.ColorTheme
import com.fem.linexa.domain.settings.DesignStyle
import com.fem.linexa.domain.settings.ThemeMode
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.JUnit4

/**
 * Dual design system P1 — [SettingsRepositoryImpl] persists the design style
 * by stable key, defaults to Prompt Native, and never disturbs the other two
 * appearance axes. Plain JVM (in-memory [android.content.SharedPreferences]),
 * no Robolectric.
 */
@RunWith(JUnit4::class)
class DesignStylePersistenceTest {

    private val stored = mutableMapOf<String, Any?>()
    private val prefs = InMemoryPreferences(stored)

    /** A new instance reads the same backing map — the next process. */
    private fun repository() = SettingsRepositoryImpl(prefs.context)

    @Test
    fun withNothingStoredTheDefaultIsPromptNative() = runBlocking {
        val repository = repository()
        assertEquals(DesignStyle.PROMPT_NATIVE, repository.currentDesignStyle())
        assertEquals(DesignStyle.PROMPT_NATIVE, repository.observeDesignStyle().first())
    }

    @Test
    fun readingTheDefaultNeverWritesAPreference() {
        // "No preference yet" must stay distinguishable on disk from "chose the
        // default", so reading must not materialise the key.
        repository().currentDesignStyle()
        assertFalse(stored.containsKey(KEY_DESIGN_STYLE))
    }

    @Test
    fun aChosenStyleSurvivesANewRepositoryInstance() = runBlocking {
        repository().setDesignStyle(DesignStyle.HAVEN_EVOLVED)

        val next = repository()
        assertEquals(DesignStyle.HAVEN_EVOLVED, next.currentDesignStyle())
        assertEquals(DesignStyle.HAVEN_EVOLVED, next.observeDesignStyle().first())
    }

    @Test
    fun theStyleIsPersistedUnderItsStableKey() = runBlocking {
        val repository = repository()
        repository.setDesignStyle(DesignStyle.HAVEN_EVOLVED)
        assertEquals("haven_evolved", stored[KEY_DESIGN_STYLE])

        repository.setDesignStyle(DesignStyle.PROMPT_NATIVE)
        assertEquals("prompt_native", stored[KEY_DESIGN_STYLE])
    }

    @Test
    fun anUnknownPersistedValueFallsBackToTheDefault() {
        stored[KEY_DESIGN_STYLE] = "glassmorphism_v9"
        assertEquals(DesignStyle.PROMPT_NATIVE, repository().currentDesignStyle())
    }

    @Test
    fun changingTheStyleLeavesEveryOtherAppearancePreferenceUntouched() = runBlocking {
        val repository = repository()
        repository.setThemeMode(ThemeMode.LIGHT)
        repository.setColorTheme(ColorTheme.SUNSET)
        val before = HashMap(stored)

        repository.setDesignStyle(DesignStyle.HAVEN_EVOLVED)

        // Exactly one key changed, and it is the style's own.
        val changed = (stored.keys + before.keys).filter { stored[it] != before[it] }.toSet()
        assertEquals(setOf(KEY_DESIGN_STYLE), changed)
        assertEquals(ThemeMode.LIGHT, repository().observeThemeMode().first())
        assertEquals(ColorTheme.SUNSET, repository().currentColorTheme())
    }

    @Test
    fun changingThemeOrColourLeavesTheStyleUntouched() = runBlocking {
        val repository = repository()
        repository.setDesignStyle(DesignStyle.HAVEN_EVOLVED)

        repository.setThemeMode(ThemeMode.DARK)
        repository.setColorTheme(ColorTheme.LAVENDER)

        assertEquals(DesignStyle.HAVEN_EVOLVED, repository().currentDesignStyle())
        assertTrue(stored.containsKey(KEY_DESIGN_STYLE))
    }

    private companion object {
        const val KEY_DESIGN_STYLE = "design_style"
    }
}
