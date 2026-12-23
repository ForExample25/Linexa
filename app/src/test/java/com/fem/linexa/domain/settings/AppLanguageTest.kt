package com.fem.linexa.domain.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The app-language preference is tri-state on purpose: SYSTEM must stay
 * distinguishable from an explicit English choice, otherwise a later device
 * language change would either be ignored or would overwrite a deliberate
 * choice. These tests pin that contract and the tolerant persisted-key parse.
 */
class AppLanguageTest {

    @Test
    fun `missing or unknown persisted keys degrade to system`() {
        assertEquals(AppLanguage.SYSTEM, AppLanguage.fromKey(null))
        assertEquals(AppLanguage.SYSTEM, AppLanguage.fromKey(""))
        assertEquals(AppLanguage.SYSTEM, AppLanguage.fromKey("xx"))
        assertEquals(AppLanguage.SYSTEM, AppLanguage.fromKey("SYSTEM"))
    }

    @Test
    fun `persisted keys round-trip`() {
        for (language in AppLanguage.entries) {
            assertEquals(language, AppLanguage.fromKey(language.key))
        }
    }

    @Test
    fun `only concrete languages are explicit`() {
        assertFalse(AppLanguage.SYSTEM.isExplicit)
        assertTrue(AppLanguage.ENGLISH.isExplicit)
        assertTrue(AppLanguage.PERSIAN.isExplicit)
        assertTrue(AppLanguage.CHINESE.isExplicit)
        assertTrue(AppLanguage.HINDI.isExplicit)
        assertTrue(AppLanguage.RUSSIAN.isExplicit)
        assertTrue(AppLanguage.ARABIC.isExplicit)
        assertTrue(AppLanguage.GERMAN.isExplicit)
        assertTrue(AppLanguage.FRENCH.isExplicit)
        assertTrue(AppLanguage.SPANISH.isExplicit)
        assertTrue(AppLanguage.PORTUGUESE.isExplicit)
        assertTrue(AppLanguage.JAPANESE.isExplicit)
    }

    @Test
    fun `every supported language is represented in the preference enum`() {
        val expected = mapOf(
            "en" to AppLanguage.ENGLISH,
            "fa" to AppLanguage.PERSIAN,
            "zh" to AppLanguage.CHINESE,
            "hi" to AppLanguage.HINDI,
            "ru" to AppLanguage.RUSSIAN,
            "ar" to AppLanguage.ARABIC,
            "de" to AppLanguage.GERMAN,
            "fr" to AppLanguage.FRENCH,
            "es" to AppLanguage.SPANISH,
            "pt" to AppLanguage.PORTUGUESE,
            "ja" to AppLanguage.JAPANESE
        )
        assertEquals("system", AppLanguage.SYSTEM.key)
        assertEquals(expected.size + 1, AppLanguage.entries.size)
        for ((tag, language) in expected) {
            assertEquals(tag, language.key)
            assertEquals(language, AppLanguage.fromKey(tag))
        }
    }

    @Test
    fun `existing persisted selections remain compatible with new languages`() {
        // Pre-expansion installs wrote exactly these keys. They must still
        // resolve to the same concrete preference and never be remapped.
        for ((key, language) in mapOf(
            "en" to AppLanguage.ENGLISH,
            "fa" to AppLanguage.PERSIAN,
            "zh" to AppLanguage.CHINESE,
            "hi" to AppLanguage.HINDI,
            "ru" to AppLanguage.RUSSIAN
        )) {
            assertEquals(language, AppLanguage.fromKey(key))
        }
        // A concrete choice is still explicit after a device language change.
        assertEquals(AppLanguage.GERMAN, AppLanguage.fromKey("de"))
        assertTrue(AppLanguage.fromKey("de").isExplicit)
    }

    @Test
    fun `persisted keys are the iso language tags`() {
        assertEquals("zh", AppLanguage.CHINESE.key)
        assertEquals("hi", AppLanguage.HINDI.key)
        assertEquals("ru", AppLanguage.RUSSIAN.key)
        assertEquals(AppLanguage.CHINESE, AppLanguage.fromKey("zh"))
        assertEquals(AppLanguage.HINDI, AppLanguage.fromKey("hi"))
        assertEquals(AppLanguage.RUSSIAN, AppLanguage.fromKey("ru"))
        assertEquals("ar", AppLanguage.ARABIC.key)
        assertEquals("de", AppLanguage.GERMAN.key)
        assertEquals("fr", AppLanguage.FRENCH.key)
        assertEquals("es", AppLanguage.SPANISH.key)
        assertEquals("pt", AppLanguage.PORTUGUESE.key)
        assertEquals("ja", AppLanguage.JAPANESE.key)
    }

    @Test
    fun `default is system so a fresh install follows the device`() {
        assertEquals(AppLanguage.SYSTEM, AppLanguage.DEFAULT)
    }
}
