package com.fem.linexa.ui.screens.settings

import com.fem.linexa.domain.whatsnew.ChangeCategory
import com.fem.linexa.domain.whatsnew.ReleaseChange
import com.fem.linexa.domain.whatsnew.ReleaseNotes
import com.fem.linexa.domain.whatsnew.ReleaseNotesCatalog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The pure half of Settings → What's New: how an uncurated release's catalog
 * changes turn into list/detail rows. Kept off Compose so the truncation and
 * duplicate-body rules are asserted on the JVM.
 */
class WhatsNewContentTest {

    @Test
    fun aShortChangeIsItsOwnTitleWithNoDuplicateBody() {
        val entries = fallbackEntries(
            releaseOf(ReleaseChange(ChangeCategory.NEW, "  Faster startup.  "))
        )
        val entry = entries.single()
        assertEquals("Faster startup.", entry.title)
        assertNull("a short change must not repeat itself as the body", entry.body)
        assertEquals(WhatsNewArt.GENERIC, entry.art)
    }

    @Test
    fun aLongChangeGetsACondensedTitleWhileKeepingTheFullBody() {
        val full = "Workspace re-entry after Stop is roughly ten times faster in device " +
            "testing: the previous size is shown immediately while a background " +
            "measurement refreshes it."
        val entry = fallbackEntries(
            releaseOf(ReleaseChange(ChangeCategory.IMPROVED, full))
        ).single()
        assertEquals(full, entry.body)
        assertTrue("title must be shortened for a list row", entry.title.length <= 57)
        assertTrue("condensed title ends in an ellipsis", entry.title.endsWith("…"))
        assertTrue("body keeps the catalog's complete text", entry.body == full)
    }

    @Test
    fun condensationCollapsesWhitespaceAndBreaksAtAWordBoundary() {
        assertEquals(
            "Short change.",
            condensedHighlightTitle("  Short   change.  ", limit = 20)
        )
        assertEquals(
            "one two three four…",
            condensedHighlightTitle("one two three four five six seven", limit = 20)
        )
    }

    @Test
    fun textAtTheLimitIsKeptAndLongerTextGetsAnEllipsis() {
        assertEquals("12345", condensedHighlightTitle("12345", limit = 5))
        assertEquals("12345…", condensedHighlightTitle("123456", limit = 5))
    }

    @Test
    fun fallbackKeepsCatalogOrderCategoriesAndPicksCategoryArt() {
        val entries = fallbackEntries(
            releaseOf(
                ReleaseChange(ChangeCategory.NEW, "New"),
                ReleaseChange(ChangeCategory.IMPROVED, "Improved"),
                ReleaseChange(ChangeCategory.FIXED, "Fixed"),
                ReleaseChange(ChangeCategory.CHANGED, "Changed"),
                ReleaseChange(ChangeCategory.PERFORMANCE, "Performance")
            )
        )
        assertEquals(
            listOf(
                ChangeCategory.NEW,
                ChangeCategory.IMPROVED,
                ChangeCategory.FIXED,
                ChangeCategory.CHANGED,
                ChangeCategory.PERFORMANCE
            ),
            entries.map { it.category }
        )
        assertEquals(
            listOf(
                WhatsNewArt.GENERIC,
                WhatsNewArt.SPEED,
                WhatsNewArt.TERMINAL,
                WhatsNewArt.GENERIC,
                WhatsNewArt.SPEED
            ),
            entries.map { it.art }
        )
    }

    @Test
    fun curatedHighlightsTargetThePublished020Build() {
        assertEquals(1002, CURATED_HIGHLIGHT_VERSION)
        assertTrue(
            "the curated release must exist in the catalog",
            ReleaseNotesCatalog.forVersion(CURATED_HIGHLIGHT_VERSION) != null
        )
    }

    private fun releaseOf(vararg changes: ReleaseChange): ReleaseNotes =
        ReleaseNotes(versionCode = 9999, versionName = "test", changes = changes.toList())
}
