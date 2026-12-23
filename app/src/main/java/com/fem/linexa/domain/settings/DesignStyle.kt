package com.fem.linexa.domain.settings

/**
 * Dual design system — the app's *visual language* dimension.
 *
 * Three independent axes now decide how the app looks, and none of them may
 * reset another:
 *
 *  - [ThemeMode]  — light or dark.
 *  - [ColorTheme] — which accent palette.
 *  - [DesignStyle] — which design system draws every surface (geometry,
 *    borders, typography, navigation treatment, motion language).
 *
 * Every `(ThemeMode, ColorTheme, DesignStyle)` triple is a distinct visual.
 * Choosing a style changes **only** how things look: it never touches
 * workspaces, terminal sessions, files or any other application state.
 *
 * Persisted by its [key], never by [Enum.ordinal] or [Enum.name] — the same
 * rule as [ThemeMode] and [ColorTheme]. An ordinal is a list position
 * (reordering would silently repoint every user's stored preference) and `name`
 * would tie the on-disk format to Kotlin identifiers. The keys below are an
 * on-disk contract: do not rename them.
 *
 * An absent or unrecognised stored value resolves to [DEFAULT]
 * ([PROMPT_NATIVE]). That is deliberate and total: this value wraps the whole
 * app's UI, so it must never be a startup failure, and "no stored preference"
 * is exactly the state of a fresh install **and** of an existing install the
 * first time it runs a build that knows about this setting (decision D4).
 *
 * **Pure Kotlin** — no `androidx.compose` dependency, so the enum stays
 * JVM-testable and the domain layer stays free of UI types. The tokens each
 * style resolves to live in the UI layer (`com.fem.linexa.ui.theme`).
 */
enum class DesignStyle(val key: String) {
    /**
     * Version 05 — monospace, rectangular geometry, dashed hairlines,
     * block-fill progress, command-line navigation. The primary design system.
     */
    PROMPT_NATIVE("prompt_native"),

    /**
     * Version 01 — the rounded, layered Haven language, refined. Equal to the
     * app's design before this setting existed.
     */
    HAVEN_EVOLVED("haven_evolved");

    companion object {
        /** The style used when nothing has been chosen or the stored value is unreadable. */
        val DEFAULT: DesignStyle = PROMPT_NATIVE

        /**
         * Parse a persisted [key] back into a style, falling back to [DEFAULT].
         *
         * Deliberately total: it accepts null (nothing stored yet), an empty
         * string, and any value written by a future or older build. Nothing
         * here throws, because the caller is the theme wrapper around the whole
         * app.
         */
        fun fromKey(key: String?): DesignStyle =
            entries.firstOrNull { it.key == key } ?: DEFAULT
    }
}
