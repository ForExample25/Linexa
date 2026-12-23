package com.fem.linexa.data.settings

import android.content.Context
import android.content.SharedPreferences
import com.fem.linexa.core.i18n.AppLocale
import com.fem.linexa.domain.settings.AppLanguage
import com.fem.linexa.domain.settings.ColorTheme
import com.fem.linexa.domain.settings.DesignStyle
import com.fem.linexa.domain.runtime.TerminalLimits
import com.fem.linexa.domain.settings.RecentSessionsLayout
import com.fem.linexa.domain.settings.SettingsRepository
import com.fem.linexa.domain.settings.TerminalFontPreference
import com.fem.linexa.domain.settings.TerminalToolbarSettings
import com.fem.linexa.domain.settings.ThemeMode
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject
import javax.inject.Singleton

/**
 * SharedPreferences-backed [SettingsRepository].
 *
 * One prefs file, `linexa_settings`, for settings introduced through this
 * repository (Debug, theme mode, appearance, intro state). The
 * terminal font size is deliberately NOT here (2026-08-29 terminal migration):
 * the terminal owns its appearance, persisted terminal-locally in
 * [TerminalFontPreference.PREFS_FILE] by the terminal adapter itself — a
 * terminal rendering knob is not an app-scoped setting.
 *
 * Every value is mirrored into a `MutableStateFlow` seeded from prefs at
 * construction. That is what lets the interface offer non-suspend `currentX()`
 * readers for the callers that have no coroutine to wait in (`LinexaTheme`
 * before the first frame) without touching the disk on the main thread. Because
 * the class is `@Singleton`, every consumer observes the same flows — so
 * changing a setting in one place updates every screen showing it.
 */
@Singleton
class SettingsRepositoryImpl @Inject constructor(
    @ApplicationContext context: Context
) : SettingsRepository {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_FILE, Context.MODE_PRIVATE)

    private val debugEnabledState = MutableStateFlow(
        prefs.getBoolean(KEY_DEBUG_ENABLED, DEBUG_DEFAULT)
    )

    private val themeModeState = MutableStateFlow(
        // Read by key, never by ordinal — see ThemeMode. An absent or unrecognized
        // value resolves to SYSTEM rather than throwing: this wraps the whole app's
        // color scheme, so it must not be able to fail startup.
        ThemeMode.fromKey(prefs.getString(KEY_THEME_MODE, null))
    )

    private val colorThemeState = MutableStateFlow(
        // Same rationale as themeMode: parsed by stable key, falls back to the
        // default on null/unrecognized — the on-disk format is decoupled from
        // both enum ordinals and Kotlin identifiers, and an unreadable value can
        // never crash the app's startup.
        ColorTheme.fromKey(prefs.getString(KEY_COLOR_THEME, null))
    )

    private val designStyleState = MutableStateFlow(
        // Same shape as the two axes above: parsed by stable key, total. A fresh
        // install, an existing install on its first run of a build that knows
        // this setting (no stored value), and an unreadable value all resolve to
        // DesignStyle.DEFAULT (Prompt Native — decision D4). It is only ever
        // *written* when the user picks a style, so "no preference yet" stays
        // distinguishable on disk from "chose the default".
        DesignStyle.fromKey(prefs.getString(KEY_DESIGN_STYLE, null))
    )

    /**
     * The app-language preference. Defaults to SYSTEM: a fresh install follows
     * the device when it is English, Persian, Chinese, Hindi or Russian, and
     * every other device language falls back to English. An explicit choice is
     * written under a stable key,
     * so it survives updates, reboots and every workspace lifecycle event.
     */
    private val appLanguageState = MutableStateFlow(
        AppLanguage.fromKey(prefs.getString(KEY_APP_LANGUAGE, null))
    )

    private val recentSessionsLayoutState = MutableStateFlow(
        // Parsed by stable key, never ordinal: a renamed enum or a value from a
        // newer build must degrade to the default, not break the overview.
        RecentSessionsLayout.fromKey(prefs.getString(KEY_RECENT_SESSIONS_LAYOUT, null))
    )

    private val terminalToolbarState = MutableStateFlow(
        // Four small values: preset key, row-mode key and the two saved custom
        // rows. Built-in preset content is derived in the domain type, so there
        // is only one place where "Compact" is defined.
        TerminalToolbarSettings.decode(
            presetKey = prefs.getString(KEY_TOOLBAR_PRESET, null),
            rowModeKey = prefs.getString(KEY_TOOLBAR_ROW_MODE, null),
            customRow1 = prefs.getString(KEY_TOOLBAR_CUSTOM_ROW_1, null),
            customRow2 = prefs.getString(KEY_TOOLBAR_CUSTOM_ROW_2, null)
        )
    )

    /**
     * the per-workspace terminal cap. Seeded from prefs here so both the
     * manager's non-suspend capacity check and the UI's first frame read the
     * same in-memory value. Corrupt/out-of-range persisted values are clamped
     * rather than rejecting the whole settings file.
     */
    private val terminalLimitState = MutableStateFlow(
        TerminalLimits.clampPerWorkspace(
            prefs.getInt(KEY_TERMINAL_LIMIT, TerminalLimits.DEFAULT_PER_WORKSPACE)
        )
    )

    /**
     * The first-run Intro's one-bit gate. Absent means "not seen"; the screen
     * decides whether to render from that alone
     * ([com.fem.linexa.domain.onboarding.IntroGate]).
     *
     * The `_v2` suffix is deliberate. The first Intro build wrote `intro_seen`
     * for existing installations *without showing anything*, so that key would
     * hide the deck from exactly the people reviewing this build. A new key
     * means "has seen the Intro" once more; it is written only when the final
     * page's call to action completes the overlay.
     */
    private val introSeenState = MutableStateFlow(
        prefs.getBoolean(KEY_INTRO_SEEN, false)
    )

    // ── Diagnostics ────────────────────────────────────────────────────────

    // No `distinctUntilChanged` on any of the three observers: a StateFlow already
    // conflates equal consecutive values, so the operator is a no-op there (and
    // deprecated for exactly that reason). It matters that this is stated, because a
    // repeated identical emission is what would make a terminal re-measure its
    // character grid or the whole app recompose its color scheme for nothing.
    override fun observeDebugEnabled(): Flow<Boolean> = debugEnabledState.asStateFlow()

    override suspend fun isDebugEnabled(): Boolean = debugEnabledState.value

    override suspend fun setDebugEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_DEBUG_ENABLED, enabled).apply()
        debugEnabledState.value = enabled
    }

    // ── Appearance ─────────────────────────────────────────────────────────

    override fun observeThemeMode(): Flow<ThemeMode> = themeModeState.asStateFlow()

    override fun currentThemeMode(): ThemeMode = themeModeState.value

    override suspend fun setThemeMode(mode: ThemeMode) {
        prefs.edit().putString(KEY_THEME_MODE, mode.key).apply()
        themeModeState.value = mode
    }

    override fun observeColorTheme(): Flow<ColorTheme> = colorThemeState.asStateFlow()

    override fun currentColorTheme(): ColorTheme = colorThemeState.value

    override suspend fun setColorTheme(theme: ColorTheme) {
        prefs.edit().putString(KEY_COLOR_THEME, theme.key).apply()
        colorThemeState.value = theme
    }

    // ── Design style ───────────────────────────────────────────────────────

    override fun observeDesignStyle(): Flow<DesignStyle> = designStyleState.asStateFlow()

    override fun currentDesignStyle(): DesignStyle = designStyleState.value

    override suspend fun setDesignStyle(style: DesignStyle) {
        // Writes exactly one key. It must not touch theme_mode, color_theme or
        // any other preference: the three appearance axes are independent.
        prefs.edit().putString(KEY_DESIGN_STYLE, style.key).apply()
        designStyleState.value = style
    }

    // ── Language ───────────────────────────────────────────────────────────

    override fun observeAppLanguage(): Flow<AppLanguage> = appLanguageState.asStateFlow()

    override fun currentAppLanguage(): AppLanguage = appLanguageState.value

    override suspend fun setAppLanguage(language: AppLanguage) {
        // SYSTEM is stored explicitly too, so "follow the device" can be chosen
        // after an override. Absence and SYSTEM therefore mean the same thing,
        // and the selector can present a real selected row in both cases.
        prefs.edit().putString(KEY_APP_LANGUAGE, language.key).apply()
        appLanguageState.value = language
    }

    // ── Terminal UI ────────────────────────────────────────────────────────

    override fun observeRecentSessionsLayout(): Flow<RecentSessionsLayout> =
        recentSessionsLayoutState.asStateFlow()

    override suspend fun setRecentSessionsLayout(layout: RecentSessionsLayout) {
        prefs.edit().putString(KEY_RECENT_SESSIONS_LAYOUT, layout.key).apply()
        recentSessionsLayoutState.value = layout
    }

    override fun observeTerminalToolbar(): Flow<TerminalToolbarSettings> =
        terminalToolbarState.asStateFlow()

    override suspend fun setTerminalToolbar(settings: TerminalToolbarSettings) {
        val repaired = settings.sanitized()
        prefs.edit()
            .putString(KEY_TOOLBAR_PRESET, repaired.preset.key)
            .putString(KEY_TOOLBAR_ROW_MODE, repaired.rowMode.key)
            .putString(KEY_TOOLBAR_CUSTOM_ROW_1, TerminalToolbarSettings.encodeRow(repaired.customRow1))
            .putString(KEY_TOOLBAR_CUSTOM_ROW_2, TerminalToolbarSettings.encodeRow(repaired.customRow2))
            .apply()
        terminalToolbarState.value = repaired
    }

    // ── Terminal capacity ──────────────────────────────────────────────────

    override fun observeTerminalLimit(): Flow<Int> = terminalLimitState.asStateFlow()

    override fun currentTerminalLimit(): Int = terminalLimitState.value

    override suspend fun setTerminalLimit(limit: Int) {
        val clamped = TerminalLimits.clampPerWorkspace(limit)
        prefs.edit().putInt(KEY_TERMINAL_LIMIT, clamped).apply()
        terminalLimitState.value = clamped
    }

    // ── First-run Intro ────────────────────────────────────────────────────

    override fun observeIntroSeen(): Flow<Boolean> = introSeenState.asStateFlow()

    override fun currentIntroSeen(): Boolean = introSeenState.value

    override suspend fun setIntroSeen(seen: Boolean) {
        prefs.edit().putBoolean(KEY_INTRO_SEEN, seen).apply()
        introSeenState.value = seen
    }

    private companion object {
        const val PREFS_FILE = AppLocale.PREFS_FILE
        const val KEY_DEBUG_ENABLED = "debug_enabled"
        const val KEY_THEME_MODE = "theme_mode"
        const val KEY_COLOR_THEME = "color_theme"
        const val KEY_DESIGN_STYLE = "design_style"
        const val KEY_APP_LANGUAGE = AppLocale.KEY_APP_LANGUAGE
        const val KEY_RECENT_SESSIONS_LAYOUT = "recent_sessions_layout"
        const val KEY_TOOLBAR_PRESET = "terminal_toolbar_preset"
        const val KEY_TOOLBAR_ROW_MODE = "terminal_toolbar_row_mode"
        const val KEY_TOOLBAR_CUSTOM_ROW_1 = "terminal_toolbar_custom_row_1"
        const val KEY_TOOLBAR_CUSTOM_ROW_2 = "terminal_toolbar_custom_row_2"
        const val KEY_TERMINAL_LIMIT = "terminal_limit"
        const val KEY_INTRO_SEEN = "intro_seen_v2"
        const val DEBUG_DEFAULT = false
    }
}
