package com.fem.linexa.ui.settings

import com.fem.linexa.core.logging.AppLogFiles
import com.fem.linexa.core.logging.AppLogStore
import com.fem.linexa.domain.runtime.TerminalLimits
import com.fem.linexa.domain.settings.AppLanguage
import com.fem.linexa.domain.settings.ColorTheme
import com.fem.linexa.domain.settings.DesignStyle
import com.fem.linexa.domain.settings.RecentSessionsLayout
import com.fem.linexa.domain.settings.SettingsRepository
import com.fem.linexa.domain.settings.TerminalToolbarSettings
import com.fem.linexa.domain.settings.ThemeMode
import java.io.File
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * [AppSettingsState] behaviour that the source pins cannot see.
 *
 * Three properties matter and each fails silently if broken:
 *
 *  - **Synchronous seeds.** A holder that only observed its keys would paint the
 *    default theme for one frame on every cold start. The seeds must be read
 *    before the first collection.
 *  - **One observation per key.** The consolidation exists because three holders
 *    observed the same key at once. The fake counts `observe*()` calls, so a
 *    second observation cannot slip in unnoticed.
 *  - **On-demand log stats.** Measuring the log in `init` put a file-system walk
 *  on every Settings entry (NAV-). The measurement must happen only after
 *    an explicit [AppSettingsState.refreshLogStats].
 */
class AppSettingsStateTest {

    @get:Rule
    val temp = TemporaryFolder()

    private val repository = FakeSettingsRepository()

    private fun logStore(files: Int = 0, bytesPerFile: Long = 0L): AppLogStore {
        val dir = temp.newFolder("logs")
        val names = AppLogFiles.names()
        repeat(files) { index ->
            File(dir, names[index]).writeBytes(ByteArray(bytesPerFile.toInt()) { 'x'.code.toByte() })
        }
        return AppLogStore(dir)
    }

    private fun stateWith(store: AppLogStore = logStore()) =
        AppSettingsState(repository, store)

    @Test
    fun appearanceSeedsAreReadSynchronously() {
        repository.themeMode.value = ThemeMode.DARK
        repository.colorTheme.value = ColorTheme.FOREST
        repository.designStyle.value = DesignStyle.HAVEN_EVOLVED
        repository.appLanguage.value = AppLanguage.PERSIAN

        val state = stateWith()

        // No collection, no dispatcher, no waiting: these are the values the
        // first frame must already be drawn with.
        assertEquals(ThemeMode.DARK, state.themeMode.value)
        assertEquals(ColorTheme.FOREST, state.colorTheme.value)
        assertEquals(DesignStyle.HAVEN_EVOLVED, state.designStyle.value)
        assertEquals(AppLanguage.PERSIAN, state.appLanguage.value)
    }

    @Test
    fun designStyleDefaultsToPromptNativeWhenNothingIsStored() {
        // A fresh repository holds the default; the holder must expose it on the
        // first read, with no collection needed (decision D4).
        val state = stateWith()
        assertEquals(DesignStyle.PROMPT_NATIVE, state.designStyle.value)
    }

    @Test
    fun designStyleIsIndependentOfThemeModeAndColorTheme() = runBlocking {
        val state = stateWith()
        repository.themeMode.value = ThemeMode.LIGHT
        repository.colorTheme.value = ColorTheme.SUNSET

        state.setDesignStyle(DesignStyle.HAVEN_EVOLVED)

        withTimeout(5_000) { state.designStyle.first { it == DesignStyle.HAVEN_EVOLVED } }
        assertEquals(DesignStyle.HAVEN_EVOLVED, repository.designStyle.value)
        // The other two axes must not have been touched by a style change.
        assertEquals(ThemeMode.LIGHT, repository.themeMode.value)
        assertEquals(ColorTheme.SUNSET, repository.colorTheme.value)
    }

    @Test
    fun eachKeyIsObservedExactlyOnce() = runBlocking {
        val state = stateWith()

        // Simulate every surface that reads the holder. Reading a StateFlow must
        // not open a new upstream observation.
        repeat(3) {
            state.themeMode.value
            state.colorTheme.value
            state.designStyle.value
            state.appLanguage.value
            state.debugEnabled.value
            state.recentSessionsLayout.value
            state.terminalToolbar.value
            state.terminalLimit.value
        }

        // Wait until the eight init collectors have all subscribed. Polling the
        // counters is the only honest barrier: they are started on a background
        // dispatcher, and a fixed sleep would be both slower and flakier.
        withTimeout(5_000) {
            while (repository.observeCounts().any { it < 1 }) {
                kotlinx.coroutines.delay(10)
            }
        }

        assertEquals(1, repository.observeDebugCount)
        assertEquals(1, repository.observeThemeCount)
        assertEquals(1, repository.observeColorCount)
        assertEquals(1, repository.observeDesignCount)
        assertEquals(1, repository.observeLanguageCount)
        assertEquals(1, repository.observeLayoutCount)
        assertEquals(1, repository.observeToolbarCount)
        assertEquals(1, repository.observeTerminalLimitCount)
    }

    @Test
    fun terminalLimitSeedsSynchronouslyAndPersistsClampedWrites() = runBlocking {
        repository.terminalLimitState.value = 7
        repository.terminalLimitObserved = 7
        val state = stateWith()

        // No collection yet: the first frame already shows the persisted value.
        assertEquals(7, state.terminalLimit.value)

        // the stepper writes optimistically and clamps at the same
        // boundary the runtime/repository use.
        state.setTerminalLimit(99)
        assertEquals(TerminalLimits.MAX_PER_WORKSPACE, state.terminalLimit.value)
        withTimeout(5_000) {
            repository.terminalLimitWrites.first { it == TerminalLimits.MAX_PER_WORKSPACE }
        }

        state.setTerminalLimit(1)
        assertEquals(TerminalLimits.MIN_PER_WORKSPACE, state.terminalLimit.value)
        withTimeout(5_000) {
            repository.terminalLimitWrites.first { it == TerminalLimits.MIN_PER_WORKSPACE }
        }
        assertEquals(TerminalLimits.MIN_PER_WORKSPACE, repository.terminalLimitState.value)
    }

    @Test
    fun terminalLimitChangedByTheRuntimeReachesTheSettingsHolder(): Unit = runBlocking {
        val state = stateWith()
        assertEquals(TerminalLimits.DEFAULT_PER_WORKSPACE, state.terminalLimit.value)

        repository.terminalLimitState.value = 6

        withTimeout(5_000) { state.terminalLimit.first { it == 6 } }
    }

    @Test
    fun repositoryWritesReachEveryReaderIncludingTheRootComposition() = runBlocking {
        val state = stateWith()

        repository.setThemeMode(ThemeMode.DARK)
        repository.setAppLanguage(AppLanguage.PERSIAN)

        withTimeout(5_000) {
            state.themeMode.first { it == ThemeMode.DARK }
            state.appLanguage.first { it == AppLanguage.PERSIAN }
        }
        assertEquals(ThemeMode.DARK, state.themeMode.value)
        assertEquals(AppLanguage.PERSIAN, state.appLanguage.value)
    }

    @Test
    fun layoutTapIsVisibleInTheSameFrameAndThenPersisted() = runBlocking {
        val state = stateWith()

        state.setRecentSessionsLayout(RecentSessionsLayout.HORIZONTAL)

        // The optimistic write is what makes the settings card acknowledge the
        // tap before the repository coroutine runs.
        assertEquals(RecentSessionsLayout.HORIZONTAL, state.recentSessionsLayout.value)
        withTimeout(5_000) {
            repository.layoutWrites.first { it == RecentSessionsLayout.HORIZONTAL }
        }
        assertEquals(RecentSessionsLayout.HORIZONTAL, repository.recentSessionsLayoutState.value)
    }

    @Test
    fun logStatsAreNotMeasuredUntilAsked() = runBlocking {
        // Two 8-byte files exist on disk before construction.
        val state = stateWith(logStore(files = 2, bytesPerFile = 8L))

        assertEquals("construction must not stat the log", 0L, state.logSizeBytes.value)
        assertEquals(0, state.logFileCount.value)

        state.refreshLogStats()

        withTimeout(5_000) {
            state.logSizeBytes.first { it == 16L }
        }
        assertEquals(2, state.logFileCount.value)
    }

    @Test
    fun clearingReportsWhatWasReclaimedAndRemovesTheFiles() = runBlocking {
        val store = logStore(files = 2, bytesPerFile = 8L)
        val state = stateWith(store)

        state.clearAppLogs()

        withTimeout(5_000) {
            state.lastClearedBytes.first { it != null }
        }
        assertEquals(16L, state.lastClearedBytes.value)
        assertTrue("the store must be empty after a clear", store.totalSizeBytes() == 0L)

        state.consumeClearResult()
        assertEquals(null, state.lastClearedBytes.value)
    }

    /** Minimal in-memory repository: only the keys this holder owns. */
    private class FakeSettingsRepository : SettingsRepository {
        val debugEnabled = MutableStateFlow(false)
        val themeMode = MutableStateFlow(ThemeMode.SYSTEM)
        val colorTheme = MutableStateFlow(ColorTheme.DEFAULT)
        val designStyle = MutableStateFlow(DesignStyle.DEFAULT)
        val appLanguage = MutableStateFlow(AppLanguage.SYSTEM)
        val recentSessionsLayoutState = MutableStateFlow(RecentSessionsLayout.DEFAULT)
        val terminalToolbarState = MutableStateFlow(TerminalToolbarSettings.DEFAULT)
        val terminalLimitState = MutableStateFlow(TerminalLimits.DEFAULT_PER_WORKSPACE)
        val terminalLimitWrites = MutableStateFlow<Int?>(null)
        var terminalLimitObserved = TerminalLimits.DEFAULT_PER_WORKSPACE

        val layoutWrites = MutableStateFlow<RecentSessionsLayout?>(null)

        var observeDebugCount = 0
        var observeThemeCount = 0
        var observeColorCount = 0
        var observeDesignCount = 0
        var observeLanguageCount = 0
        var observeLayoutCount = 0
        var observeToolbarCount = 0
        var observeTerminalLimitCount = 0

        fun observeCounts(): List<Int> = listOf(
            observeDebugCount,
            observeThemeCount,
            observeColorCount,
            observeDesignCount,
            observeLanguageCount,
            observeLayoutCount,
            observeToolbarCount,
            observeTerminalLimitCount
        )

        override fun observeDebugEnabled(): Flow<Boolean> {
            observeDebugCount++
            return debugEnabled
        }

        override suspend fun isDebugEnabled(): Boolean = debugEnabled.value
        override suspend fun setDebugEnabled(enabled: Boolean) {
            debugEnabled.value = enabled
        }

        override fun observeThemeMode(): Flow<ThemeMode> {
            observeThemeCount++
            return themeMode
        }

        override fun currentThemeMode(): ThemeMode = themeMode.value
        override suspend fun setThemeMode(mode: ThemeMode) {
            themeMode.value = mode
        }

        override fun observeColorTheme(): Flow<ColorTheme> {
            observeColorCount++
            return colorTheme
        }

        override fun currentColorTheme(): ColorTheme = colorTheme.value
        override suspend fun setColorTheme(theme: ColorTheme) {
            colorTheme.value = theme
        }

        override fun observeDesignStyle(): Flow<DesignStyle> {
            observeDesignCount++
            return designStyle
        }

        override fun currentDesignStyle(): DesignStyle = designStyle.value
        override suspend fun setDesignStyle(style: DesignStyle) {
            designStyle.value = style
        }

        override fun observeAppLanguage(): Flow<AppLanguage> {
            observeLanguageCount++
            return appLanguage
        }

        override fun currentAppLanguage(): AppLanguage = appLanguage.value
        override suspend fun setAppLanguage(language: AppLanguage) {
            appLanguage.value = language
        }

        override fun observeRecentSessionsLayout(): Flow<RecentSessionsLayout> {
            observeLayoutCount++
            return recentSessionsLayoutState
        }

        override suspend fun setRecentSessionsLayout(layout: RecentSessionsLayout) {
            recentSessionsLayoutState.value = layout
            layoutWrites.value = layout
        }

        override fun observeTerminalToolbar(): Flow<TerminalToolbarSettings> {
            observeToolbarCount++
            return terminalToolbarState
        }

        override suspend fun setTerminalToolbar(settings: TerminalToolbarSettings) {
            terminalToolbarState.value = settings
        }

        override fun observeTerminalLimit(): Flow<Int> {
            observeTerminalLimitCount++
            return terminalLimitState
        }

        override fun currentTerminalLimit(): Int = terminalLimitObserved

        override suspend fun setTerminalLimit(limit: Int) {
            terminalLimitState.value = limit
            terminalLimitObserved = limit
            terminalLimitWrites.value = limit
        }

        // The first-run Intro is owned by IntroViewModel, not this holder;
        // inert defaults keep the fake complete without affecting observeCounts().
        override fun observeIntroSeen(): Flow<Boolean> = MutableStateFlow(false)
        override fun currentIntroSeen(): Boolean = false
        override suspend fun setIntroSeen(seen: Boolean) = Unit
    }
}
