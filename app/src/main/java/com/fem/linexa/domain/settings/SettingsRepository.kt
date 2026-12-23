package com.fem.linexa.domain.settings

import kotlinx.coroutines.flow.Flow

/**
 * Repository for app-level user settings (persisted via SharedPreferences).
 *
 * Everything here is **app-scoped**, not workspace-scoped: a value belongs in this
 * interface only if it would be wrong for two workspaces to disagree about it.
 * Per-workspace state lives in the Room workspace row instead (`featureToggles`,
 * the distro fields, status), and per-workspace *guest* configuration lives in
 * that workspace's `config.yaml`. Values are kept small and typed; add new
 * keys here rather than reading SharedPreferences directly in composables.
 *
 * The **terminal font size is deliberately absent** (2026-08-29 terminal
 * migration): the terminal owns its appearance — size lives terminal-locally in
 * [TerminalFontPreference] (`linexa_terminal`/`font_size`) and is applied by the
 * terminal adapter itself, the way a real terminal emulator owns its own font.
 * A terminal rendering knob is not an app-scoped setting, and an appearance
 * layer in front of the terminal was the wrong owner.
 *
 * Note the two shapes of accessor, which are not redundant:
 *  * `observeX(): Flow<T>` — for anything rendered. Every consumer stays live, so
 *    changing a setting in one place updates every screen showing it.
 *  * `currentX(): T` — **non-suspend**, for the callers that must read a value
 *    at a point where there is no coroutine and no recomposition to wait for:
 *    `LinexaTheme` (before the first frame — a suspend read would flash the wrong
 *    scheme). Both are backed by an in-memory value that is seeded from prefs at
 *    construction, so neither does disk I/O on the main thread.
 */
interface SettingsRepository {

    // ── Diagnostics ────────────────────────────────────────────────────────

    fun observeDebugEnabled(): Flow<Boolean>
    suspend fun isDebugEnabled(): Boolean
    suspend fun setDebugEnabled(enabled: Boolean)

    // ── Appearance ─────────────────────────────────────────────────────────

    /** The chosen light/dark policy. See [ThemeMode] — the default is `SYSTEM`. */
    fun observeThemeMode(): Flow<ThemeMode>

    /**
     * The chosen policy, read synchronously.
     *
     * Exists for `LinexaTheme`, which must decide which `ColorScheme` to use
     * before composing the first frame. Reading this asynchronously would render
     * one frame in the wrong scheme and then correct it — a visible flash on every
     * cold start, for a setting whose entire purpose is which colors appear.
     */
    fun currentThemeMode(): ThemeMode

    suspend fun setThemeMode(mode: ThemeMode)

    /**
     * The chosen color-theme dimension. See [ColorTheme] — the default is
     * `ALPINE_BLUE`, and this is independent of [observeThemeMode] (the light/dark
     * axis). Changing one must not reset the other.
     */
    fun observeColorTheme(): Flow<ColorTheme>

    /**
     * The chosen color theme, read synchronously.
     *
     * Same rationale as [currentThemeMode]: `LinexaTheme` must resolve a
     * `ColorScheme` from `(colorTheme, darkTheme)` before the first frame — a
     * suspend read would flash the wrong palette on every cold start.
     */
    fun currentColorTheme(): ColorTheme

    suspend fun setColorTheme(theme: ColorTheme)

    // ── Design style ───────────────────────────────────────────────────────

    /**
     * The chosen design system. See [DesignStyle] — the default is
     * `PROMPT_NATIVE`, and this is independent of both [observeThemeMode] (the
     * light/dark axis) and [observeColorTheme] (the accent axis). Changing one
     * must never reset another, and changing the style never touches any
     * application data.
     */
    fun observeDesignStyle(): Flow<DesignStyle>

    /**
     * The chosen design style, read synchronously.
     *
     * Same rationale as [currentThemeMode] and [currentColorTheme]:
     * `LinexaTheme` must know the style before the first frame — a suspend read
     * would flash the wrong design on every cold start.
     */
    fun currentDesignStyle(): DesignStyle

    suspend fun setDesignStyle(style: DesignStyle)

    // ── Language ───────────────────────────────────────────────────────────

    /**
     * The app-language preference: system-following by default, or an explicit
     * language override (English, Persian, Chinese, Hindi or Russian).
     *
     * Observed so the root composable can re-render the whole UI — strings,
     * layout direction and the language selector itself — the moment the user
     * picks a language, without restarting the activity or the Linux runtime.
     */
    fun observeAppLanguage(): Flow<AppLanguage>

    /**
     * The preference, read synchronously.
     *
     * Same reason as [currentThemeMode]: the root composition and any
     * non-composition string lookup must know the language before the first
     * frame, and a suspend read would flash the wrong language.
     */
    fun currentAppLanguage(): AppLanguage

    suspend fun setAppLanguage(language: AppLanguage)

    // ── Terminal UI ────────────────────────────────────────────────────────

    /**
     * The Recent Sessions arrangement: a two-column vertical grid or one large
     * horizontal card per page. Observed so switching the layout from Settings
     * updates an already-open overview immediately, without recreating any
     * terminal session.
     */
    fun observeRecentSessionsLayout(): Flow<RecentSessionsLayout>

    suspend fun setRecentSessionsLayout(layout: RecentSessionsLayout)

    /**
     * The complete keyboard-shortcut-toolbar state (preset, row mode, saved
     * custom rows). The active rows are derived from the preset, so built-in
     * presets stay canonical and an edit never silently rewrites one.
     */
    fun observeTerminalToolbar(): Flow<TerminalToolbarSettings>

    suspend fun setTerminalToolbar(settings: TerminalToolbarSettings)

    // ── Terminal capacity ──────────────────────────────────────────────────

    /**
     * the configured per-workspace terminal cap. Observed so a changed
     * setting updates the `n/N` mirrors without restarting the workspace.
     */
    fun observeTerminalLimit(): Flow<Int>

    /**
     * The cap for a non-suspend caller (the manager's capacity check and the
     * UI's first frame), backed by the same in-memory value as the flow.
     */
    fun currentTerminalLimit(): Int

    /**
     * Persists [limit] after clamping it into
     * [com.fem.linexa.domain.runtime.TerminalLimits.MIN_PER_WORKSPACE]..
     * [com.fem.linexa.domain.runtime.TerminalLimits.MAX_PER_WORKSPACE].
     */
    suspend fun setTerminalLimit(limit: Int)

    // ── First-run Intro ────────────────────────────────────────────────────

    /**
     * Whether the first-run Intro has been completed or passed.
     *
     * A one-bit fact, not a "current step": the Intro is a gate that is either
     * behind the user or not. Observed rather than read once so completing it
     * removes the overlay through the same flow every other setting uses.
     */
    fun observeIntroSeen(): Flow<Boolean>

    /**
     * The flag, read synchronously for the first frame.
     *
     * The Intro overlay must be decided before the Home list paints, otherwise
     * a fresh install flashes the workspace screen for a frame and then covers
     * it. Backed by the same in-memory value as [observeIntroSeen], so this
     * never touches disk on the main thread.
     */
    fun currentIntroSeen(): Boolean

    suspend fun setIntroSeen(seen: Boolean)

}
