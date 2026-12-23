package com.fem.linexa.ui.screens.settings

import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import com.fem.linexa.R
import com.fem.linexa.domain.whatsnew.ChangeCategory
import com.fem.linexa.domain.whatsnew.ReleaseNotes
import com.fem.linexa.domain.whatsnew.ReleaseNotesCatalog

/**
 * Which glyph illustrates a changelog entry in the Settings What's New screen.
 *
 * The icon is drawn from Haven tokens; both themes and every language get the
 * same vector mark with no bitmap and no localized text baked into it.
 */
enum class WhatsNewArt {
    UPDATE,
    SIZE,
    LANGUAGE,
    SPEED,
    TERMINAL,
    GENERIC
}

/**
 * One entry in the Settings What's New list.
 *
 * [body] is null when the condensed fallback title already is the whole change,
 * so the row and detail view never repeat the same sentence twice.
 */
data class WhatsNewEntry(
    val category: ChangeCategory,
    val title: String,
    val body: String?,
    val art: WhatsNewArt
)

/** One release's notes paired with the entries the UI renders for it. */
data class WhatsNewRelease(
    val notes: ReleaseNotes,
    val entries: List<WhatsNewEntry>
)

private data class HighlightSpec(
    val category: ChangeCategory,
    @StringRes val title: Int,
    @StringRes val body: Int,
    val art: WhatsNewArt
)

/**
 * The curated 0.2.0 highlights. Their copy is fully localized through the
 * existing `whats_new_highlight_*` resources, while older or future releases
 * fall back to their own catalog changes.
 */
private val Release1002Highlights = listOf(
    HighlightSpec(
        ChangeCategory.NEW,
        R.string.whats_new_highlight_update_title,
        R.string.whats_new_highlight_update_body,
        WhatsNewArt.UPDATE
    ),
    HighlightSpec(
        ChangeCategory.PERFORMANCE,
        R.string.whats_new_highlight_size_title,
        R.string.whats_new_highlight_size_body,
        WhatsNewArt.SIZE
    ),
    HighlightSpec(
        ChangeCategory.NEW,
        R.string.whats_new_highlight_language_title,
        R.string.whats_new_highlight_language_body,
        WhatsNewArt.LANGUAGE
    ),
    HighlightSpec(
        ChangeCategory.PERFORMANCE,
        R.string.whats_new_highlight_speed_title,
        R.string.whats_new_highlight_speed_body,
        WhatsNewArt.SPEED
    ),
    HighlightSpec(
        ChangeCategory.NEW,
        R.string.whats_new_highlight_terminal_title,
        R.string.whats_new_highlight_terminal_body,
        WhatsNewArt.TERMINAL
    )
)

/** Version code whose changelog copy is curated above. */
internal const val CURATED_HIGHLIGHT_VERSION = 1002

/**
 * Every catalog release, newest first, with its display entries resolved.
 *
 * Curated releases get the localized highlight copy; every other release maps
 * all of its catalog changes through [fallbackEntries].
 */
@Composable
fun whatsNewReleases(): List<WhatsNewRelease> =
    ReleaseNotesCatalog.entries
        .sortedByDescending { it.versionCode }
        .map { notes -> WhatsNewRelease(notes, entriesFor(notes)) }
        .filter { it.entries.isNotEmpty() }

@Composable
private fun entriesFor(notes: ReleaseNotes): List<WhatsNewEntry> =
    if (notes.versionCode == CURATED_HIGHLIGHT_VERSION) {
        Release1002Highlights.map { spec ->
            WhatsNewEntry(
                category = spec.category,
                title = stringResource(spec.title),
                body = stringResource(spec.body),
                art = spec.art
            )
        }
    } else {
        fallbackEntries(notes)
    }

/** Visible for tests: the release-agnostic mapping used by every uncurated version. */
internal fun fallbackEntries(notes: ReleaseNotes): List<WhatsNewEntry> =
    notes.changes.map { change ->
        val title = condensedHighlightTitle(change.text)
        WhatsNewEntry(
            category = change.category,
            title = title,
            body = change.text.trim().takeIf { it != title },
            art = artFor(change.category)
        )
    }

/** First clause / word-boundary suffix, short enough for a list row title. */
internal fun condensedHighlightTitle(text: String, limit: Int = 56): String {
    val clean = text.trim().replace(Regex("\\s+"), " ")
    if (clean.length <= limit) return clean
    val cut = clean.take(limit)
    val boundary = cut.lastIndexOf(' ')
    val base = (if (boundary >= limit / 2) cut.take(boundary) else cut)
        .trimEnd(' ', ',', ';', ':', '.', '…')
    return "$base…"
}

private fun artFor(category: ChangeCategory): WhatsNewArt = when (category) {
    ChangeCategory.NEW -> WhatsNewArt.GENERIC
    ChangeCategory.IMPROVED,
    ChangeCategory.PERFORMANCE -> WhatsNewArt.SPEED
    ChangeCategory.FIXED -> WhatsNewArt.TERMINAL
    ChangeCategory.CHANGED -> WhatsNewArt.GENERIC
}
