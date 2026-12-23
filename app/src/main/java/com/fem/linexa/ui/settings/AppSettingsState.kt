package com.fem.linexa.ui.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import com.fem.linexa.core.logging.AppLogStore
import com.fem.linexa.domain.runtime.TerminalLimits
import com.fem.linexa.domain.settings.AppLanguage
import com.fem.linexa.domain.settings.ColorTheme
import com.fem.linexa.domain.settings.DesignStyle
import com.fem.linexa.domain.settings.RecentSessionsLayout
import com.fem.linexa.domain.settings.SettingsRepository
import com.fem.linexa.domain.settings.TerminalShortcut
import com.fem.linexa.domain.settings.TerminalToolbarEditing
import com.fem.linexa.domain.settings.TerminalToolbarPreset
import com.fem.linexa.domain.settings.TerminalToolbarRowMode
import com.fem.linexa.domain.settings.TerminalToolbarSettings
import com.fem.linexa.domain.settings.ThemeMode
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * the ONE app-scoped settings holder (app-scoped settings design).
 *
 * Before this existed, the same persisted keys were observed by three different
 * ViewModels at once: `AppThemeViewModel` (theme + colour) in `MainActivity`,
 * `AppLocaleViewModel` (language) beside it, `GlobalSettingsViewModel` (theme,
 * colour, language, debug, layout, toolbar) on the Settings surface, and one
 * `TerminalUiSettingsViewModel` (layout + toolbar) per composed terminal panel.
 * A user on the Settings tab with a live terminal panel therefore had **three**
 * collectors on the toolbar key and **four** on the theme key, each with its own
 * seed and its own coroutine.
 *
 * This holder owns exactly one observation per key, for the process lifetime.
 * Every surface reads the same [StateFlow]s; nothing re-observes. It is
 * process-scoped rather than activity-scoped on purpose: a configuration change
 * recreates the activity, and an activity-scoped holder would restart all six
 * collectors and re-seed them mid-composition — the exact flash the synchronous
 * seeds exist to prevent. Settings outlive one activity.
 *
 * Scope discipline: this holds **app-wide** preferences only. Per-workspace
 * state (feature toggles, network settings, terminal persistence, VNC settings,
 * custom commands) stays on the workspace record and the workspace graph, and
 * is not mirrored here — see app-scoped settings design.
 *
 * Two behaviours are preserved deliberately:
 *
 *  - **Synchronous seeds.** Theme, colour, design style, language and the terminal limit are
 *    read with the repository's non-suspend readers, so the first frame is
 *    already correct instead of painting the default and correcting itself.
 *    Debug, layout and toolbar have no synchronous reader; they start at the
 *    same defaults the callers used, and the observed value arrives on the
 *    first emission.
 *  - **Optimistic writes.** Layout, toolbar and the terminal limit are written
 *    into the exposed flow before the persist coroutine runs, so the tapped
 *    control acknowledges the tap in the same frame. They are
 *    [MutableStateFlow]s owned here, not derived `stateIn` caches, which is why
 *    a write is visible immediately.
 *
 * Log statistics are NOT part of construction. The old holder ran
 * `totalSizeBytes()` + `fileCount()` in `init`, so opening Settings always paid
 * for diagnostics data even when the user only changed the theme (NAV-).
 * They are now a [refreshLogStats] query that the Diagnostics surface calls
 * while it is actually on screen.
 */
@Singleton
class AppSettingsState @Inject constructor(
    private val settingsRepository: SettingsRepository,
    private val appLogStore: AppLogStore
) {

    /**
     * Settings flows are plain preference emissions; nothing here touches views.
     * A private scope keeps the holder independent of any ViewModel lifetime (it
     * must survive activity recreation) without requiring a main dispatcher in
     * JVM tests.
     */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val _debugEnabled = MutableStateFlow(false)
    val debugEnabled: StateFlow<Boolean> = _debugEnabled.asStateFlow()

    private val _themeMode = MutableStateFlow(settingsRepository.currentThemeMode())
    val themeMode: StateFlow<ThemeMode> = _themeMode.asStateFlow()

    private val _colorTheme = MutableStateFlow(settingsRepository.currentColorTheme())
    val colorTheme: StateFlow<ColorTheme> = _colorTheme.asStateFlow()

    // Seeded synchronously like the two axes above, so the very first frame is
    // drawn in the persisted design style rather than flashing the default.
    private val _designStyle = MutableStateFlow(settingsRepository.currentDesignStyle())
    val designStyle: StateFlow<DesignStyle> = _designStyle.asStateFlow()

    private val _appLanguage = MutableStateFlow(settingsRepository.currentAppLanguage())
    val appLanguage: StateFlow<AppLanguage> = _appLanguage.asStateFlow()

    private val _recentSessionsLayout = MutableStateFlow(RecentSessionsLayout.DEFAULT)
    val recentSessionsLayout: StateFlow<RecentSessionsLayout> = _recentSessionsLayout.asStateFlow()

    private val _terminalToolbar = MutableStateFlow(TerminalToolbarSettings.DEFAULT)
    val terminalToolbar: StateFlow<TerminalToolbarSettings> = _terminalToolbar.asStateFlow()

    /**
     * the per-workspace terminal cap shown by the Settings stepper.
     *
     * Seeded synchronously from [SettingsRepository.currentTerminalLimit] and
     * clamped defensively, so the first frame shows the value the runtime will
     * actually enforce. The manager reads the same repository key; this holder
     * never enforces anything, it only displays and writes.
     */
    private val _terminalLimit = MutableStateFlow(
        TerminalLimits.clampPerWorkspace(settingsRepository.currentTerminalLimit())
    )
    val terminalLimit: StateFlow<Int> = _terminalLimit.asStateFlow()

    private val _logSizeBytes = MutableStateFlow(0L)
    val logSizeBytes: StateFlow<Long> = _logSizeBytes.asStateFlow()

    private val _logFileCount = MutableStateFlow(0)
    val logFileCount: StateFlow<Int> = _logFileCount.asStateFlow()

    /**
     * One-shot confirmation of the last clear, in bytes; null when there is
     * nothing to report.
     *
     * Reported rather than inferred from the size dropping to zero, because the
     * clear is best-effort per file ([AppLogStore.clear]) — a partial reclaim is
     * a real outcome and the number the user is told must be the number actually
     * removed. Consumed via [consumeClearResult] so it survives a recomposition
     * but not a second visit to the surface that showed it.
     */
    private val _lastClearedBytes = MutableStateFlow<Long?>(null)
    val lastClearedBytes: StateFlow<Long?> = _lastClearedBytes.asStateFlow()

    /** Serializes the on-demand log measurements against a clear. */
    private val logStatsMutex = Mutex()

    /**
     * A local write that was shown optimistically but has not yet been echoed
     * by the repository.
     *
     * The two optimistic keys are written into their flow before the persist
     * coroutine runs, but the first upstream emission of a fresh holder is the
     * persisted seed and can be delivered *after* the user's tap. Without this
     * guard that stale seed overwrote the tap (the full-suite regression this
     * type exists to prevent). While a write is pending, an upstream value that
     * differs from it is an older read; the echo is the value to accept.
     *
     * `@Volatile`: the write happens on the composition thread, the collector
     * reads on [Dispatchers.Default].
     */
    private class PendingWrite<T> {
        @Volatile
        var value: T? = null
    }

    private val pendingLayoutWrite = PendingWrite<RecentSessionsLayout>()
    private val pendingToolbarWrite = PendingWrite<TerminalToolbarSettings>()
    private val pendingTerminalLimitWrite = PendingWrite<Int>()

    init {
        observe(settingsRepository.observeDebugEnabled(), _debugEnabled)
        observe(settingsRepository.observeThemeMode(), _themeMode)
        observe(settingsRepository.observeColorTheme(), _colorTheme)
        observe(settingsRepository.observeDesignStyle(), _designStyle)
        observe(settingsRepository.observeAppLanguage(), _appLanguage)
        // These three have optimistic local writes, so they need the stale-seed
        // guard; the other five are collector-owned and have no local writer.
        observe(
            settingsRepository.observeRecentSessionsLayout(),
            _recentSessionsLayout,
            pendingLayoutWrite
        )
        observe(
            settingsRepository.observeTerminalToolbar(),
            _terminalToolbar,
            pendingToolbarWrite
        )
        // The seed above is synchronous; the collector keeps this holder aligned
        // with a change made elsewhere (the manager and the Settings screen read
        // and write the same repository key).
        observe(
            settingsRepository.observeTerminalLimit(),
            _terminalLimit,
            pendingTerminalLimitWrite
        )
    }

    /** One collector per key, for the life of the process. */
    private fun <T> observe(
        source: Flow<T>,
        target: MutableStateFlow<T>,
        pending: PendingWrite<T>? = null
    ) {
        scope.launch {
            source.collect { value ->
                if (pending != null) {
                    val awaited = pending.value
                    if (awaited != null && value != awaited) return@collect
                    pending.value = null
                }
                target.value = value
            }
        }
    }

    // ── Appearance ─────────────────────────────────────────────────────────

    fun setDebugEnabled(enabled: Boolean) {
        scope.launch { settingsRepository.setDebugEnabled(enabled) }
    }

    fun setThemeMode(mode: ThemeMode) {
        scope.launch { settingsRepository.setThemeMode(mode) }
    }

    /**
     * pick a colour theme. Independent of the Light/Dark axis: choosing
     * one does not reset the other (the repository keeps the two keys in separate
     * entries, with no cross-write).
     */
    fun setColorTheme(theme: ColorTheme) {
        scope.launch { settingsRepository.setColorTheme(theme) }
    }

    /**
     * Pick a design style. Independent of both the Light/Dark axis and the
     * colour theme — the repository keeps the three keys in separate entries
     * with no cross-write. Collector-owned like the other appearance axes: the
     * repository's flow is the single source of truth, so every surface
     * (including the root composition) updates from the same emission.
     */
    fun setDesignStyle(style: DesignStyle) {
        scope.launch { settingsRepository.setDesignStyle(style) }
    }

    /**
     * Persist a language choice. The write is the whole action: the root
     * composition and every settings surface observe the same flow, so the UI,
     * the selector's check mark and string resources all follow from the
     * repository value. No activity restart, no workspace or terminal teardown.
     */
    fun setAppLanguage(language: AppLanguage) {
        scope.launch { settingsRepository.setAppLanguage(language) }
    }

    // ── Terminal UI ────────────────────────────────────────────────────────

    /**
     * Applies a Recent Sessions layout immediately.
     *
     * The local flow is updated before the persist coroutine runs so the
     * settings preview acknowledges the tap in the same frame; the repository
     * write then reaches every live terminal panel through the shared flow.
     */
    fun setRecentSessionsLayout(layout: RecentSessionsLayout) {
        pendingLayoutWrite.value = layout
        _recentSessionsLayout.value = layout
        scope.launch { settingsRepository.setRecentSessionsLayout(layout) }
    }

    /**
     * persist a new per-workspace terminal cap.
     *
     * The value is clamped into [TerminalLimits.MIN_PER_WORKSPACE]..
     * [TerminalLimits.MAX_PER_WORKSPACE] here as well as in the repository, so a
     * stepper boundary bug cannot write an out-of-range value. The write is
     * optimistic (same-frame feedback) and reaches the runtime through the
     * shared repository flow; existing terminals are never touched.
     */
    fun setTerminalLimit(limit: Int) {
        val clamped = TerminalLimits.clampPerWorkspace(limit)
        pendingTerminalLimitWrite.value = clamped
        _terminalLimit.value = clamped
        scope.launch { settingsRepository.setTerminalLimit(clamped) }
    }

    fun selectToolbarPreset(preset: TerminalToolbarPreset) {
        updateToolbar { TerminalToolbarEditing.selectPreset(it, preset) }
    }

    fun setToolbarRowMode(mode: TerminalToolbarRowMode) {
        updateToolbar { TerminalToolbarEditing.setRowMode(it, mode) }
    }

    fun addToolbarShortcut(rowIndex: Int, shortcut: TerminalShortcut) {
        updateToolbar { TerminalToolbarEditing.add(it, rowIndex, shortcut) }
    }

    fun removeToolbarShortcut(rowIndex: Int, shortcut: TerminalShortcut) {
        updateToolbar { TerminalToolbarEditing.remove(it, rowIndex, shortcut) }
    }

    fun moveToolbarShortcut(rowIndex: Int, index: Int, delta: Int) {
        updateToolbar { TerminalToolbarEditing.move(it, rowIndex, index, delta) }
    }

    fun moveToolbarShortcutToOtherRow(rowIndex: Int, shortcut: TerminalShortcut) {
        updateToolbar { TerminalToolbarEditing.assignToOtherRow(it, rowIndex, shortcut) }
    }

    fun restoreToolbarDefaults() {
        updateToolbar { TerminalToolbarEditing.restoreDefaults() }
    }

    private fun updateToolbar(transform: (TerminalToolbarSettings) -> TerminalToolbarSettings) {
        val next = transform(_terminalToolbar.value).sanitized()
        pendingToolbarWrite.value = next
        _terminalToolbar.value = next
        scope.launch { settingsRepository.setTerminalToolbar(next) }
    }

    // ── Diagnostics (on demand) ────────────────────────────────────────────

    /**
     * Re-measure the log on disk.
     *
     * Called by the Diagnostics surface while it is visible — not from `init`.
     * The log grows while the user is elsewhere in the app, and a stale size next
     * to a Clear button would understate what clearing does. A call that arrives
     * while a measurement is already running is a no-op: that measurement is
     * about to publish, and serializing them would only add work.
     */
    fun refreshLogStats() {
        scope.launch {
            // A second caller while one measurement is in flight is a no-op: the
            // in-flight read is about to publish the same answers.
            if (!logStatsMutex.tryLock()) return@launch
            try {
                measureLogStats()
            } finally {
                logStatsMutex.unlock()
            }
        }
    }

    /**
     * Delete the app log and report what was reclaimed.
     *
     * Both the clear and the re-measure run on [Dispatchers.IO] — this is file
     * deletion behind a settings tap, and the stats are read back afterwards
     * rather than assumed to be zero, because [AppLogStore.clear] is best-effort
     * per file and the sink may legitimately have written a new line meanwhile.
     *
     * The re-measure waits for any in-flight measurement instead of skipping
     * (the old `isActive` guard did skip). Skip-and-return would let a read that
     * started before the clear publish the pre-clear size afterwards — a stale
     * number right next to the button that just reclaimed those bytes.
     */
    fun clearAppLogs() {
        scope.launch {
            val reclaimed = withContext(Dispatchers.IO) { appLogStore.clear() }
            _lastClearedBytes.value = reclaimed
            logStatsMutex.withLock { measureLogStats() }
        }
    }

    private suspend fun measureLogStats() {
        val (size, count) = withContext(Dispatchers.IO) {
            appLogStore.totalSizeBytes() to appLogStore.fileCount()
        }
        // Count first, size last: a collector woken by the size emission runs on
        // its own dispatcher and must already see the matching count, never a
        // fresh size beside a stale one (the settings row shows both).
        _logFileCount.value = count
        _logSizeBytes.value = size
    }

    /** Acknowledge the clear confirmation so it is shown once. */
    fun consumeClearResult() {
        _lastClearedBytes.value = null
    }
}

/** Hilt accessor for the app-scoped holder from any composition. */
@EntryPoint
@InstallIn(SingletonComponent::class)
interface AppSettingsEntryPoint {
    fun appSettings(): AppSettingsState
}

/**
 * Resolves the process-scoped settings holder.
 *
 * A plain `@Singleton` cannot be resolved with `hiltViewModel()`; this is the
 * standard Hilt entry-point access for composition code. The lookup is
 * `remember`ed, and the singleton component returns the same instance to every
 * caller, so no surface can accidentally create a second observation set.
 */
@Composable
fun rememberAppSettingsState(): AppSettingsState {
    val context = LocalContext.current.applicationContext
    return remember(context) {
        EntryPointAccessors.fromApplication(context, AppSettingsEntryPoint::class.java).appSettings()
    }
}
