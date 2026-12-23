package com.fem.linexa.test.support

import com.fem.linexa.domain.runtime.TerminalLimits
import com.fem.linexa.domain.settings.AppLanguage
import com.fem.linexa.domain.settings.ColorTheme
import com.fem.linexa.domain.settings.DesignStyle
import com.fem.linexa.domain.settings.RecentSessionsLayout
import com.fem.linexa.domain.settings.SettingsRepository
import com.fem.linexa.domain.settings.TerminalToolbarSettings
import com.fem.linexa.domain.settings.ThemeMode
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * Minimal in-memory [SettingsRepository] for JVM tests.
 *
 * Only [terminalLimit] is fully meaningful: changed
 * [com.fem.linexa.service.runtime.WorkspaceTerminalManager] to read its cap from
 * settings, so every test that constructs the manager needs a repository. The
 * remaining keys return defaults; tests that exercise them use their own fakes
 * with recording/assertion behavior.
 */
class FakeSettingsRepository(
    terminalLimit: Int = TerminalLimits.DEFAULT_PER_WORKSPACE
) : SettingsRepository {

    private val debugEnabled = MutableStateFlow(false)
    private val themeMode = MutableStateFlow(ThemeMode.SYSTEM)
    private val colorTheme = MutableStateFlow(ColorTheme.DEFAULT)
    private val designStyle = MutableStateFlow(DesignStyle.DEFAULT)
    private val appLanguage = MutableStateFlow(AppLanguage.SYSTEM)
    private val recentSessionsLayout = MutableStateFlow(RecentSessionsLayout.DEFAULT)
    private val terminalToolbar = MutableStateFlow(TerminalToolbarSettings.DEFAULT)
    private val introSeen = MutableStateFlow(false)

    /** The live cap; assignment is clamped exactly like a write through [setTerminalLimit]. */
    val terminalLimit = MutableStateFlow(TerminalLimits.clampPerWorkspace(terminalLimit))

    override fun observeDebugEnabled(): Flow<Boolean> = debugEnabled

    override suspend fun isDebugEnabled(): Boolean = debugEnabled.value

    override suspend fun setDebugEnabled(enabled: Boolean) {
        debugEnabled.value = enabled
    }

    override fun observeThemeMode(): Flow<ThemeMode> = themeMode

    override fun currentThemeMode(): ThemeMode = themeMode.value

    override suspend fun setThemeMode(mode: ThemeMode) {
        themeMode.value = mode
    }

    override fun observeColorTheme(): Flow<ColorTheme> = colorTheme

    override fun currentColorTheme(): ColorTheme = colorTheme.value

    override suspend fun setColorTheme(theme: ColorTheme) {
        colorTheme.value = theme
    }

    override fun observeDesignStyle(): Flow<DesignStyle> = designStyle

    override fun currentDesignStyle(): DesignStyle = designStyle.value

    override suspend fun setDesignStyle(style: DesignStyle) {
        designStyle.value = style
    }

    override fun observeAppLanguage(): Flow<AppLanguage> = appLanguage

    override fun currentAppLanguage(): AppLanguage = appLanguage.value

    override suspend fun setAppLanguage(language: AppLanguage) {
        appLanguage.value = language
    }

    override fun observeRecentSessionsLayout(): Flow<RecentSessionsLayout> = recentSessionsLayout

    override suspend fun setRecentSessionsLayout(layout: RecentSessionsLayout) {
        recentSessionsLayout.value = layout
    }

    override fun observeTerminalToolbar(): Flow<TerminalToolbarSettings> = terminalToolbar

    override suspend fun setTerminalToolbar(settings: TerminalToolbarSettings) {
        terminalToolbar.value = settings
    }

    override fun observeTerminalLimit(): Flow<Int> = terminalLimit

    override fun currentTerminalLimit(): Int = terminalLimit.value

    override suspend fun setTerminalLimit(limit: Int) {
        terminalLimit.value = TerminalLimits.clampPerWorkspace(limit)
    }

    override fun observeIntroSeen(): Flow<Boolean> = introSeen

    override fun currentIntroSeen(): Boolean = introSeen.value

    override suspend fun setIntroSeen(seen: Boolean) {
        introSeen.value = seen
    }
}
