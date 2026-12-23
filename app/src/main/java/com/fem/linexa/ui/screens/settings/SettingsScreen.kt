package com.fem.linexa.ui.screens.settings

import android.os.Build
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.fem.linexa.R
import com.fem.linexa.domain.runtime.TerminalLimits
import com.fem.linexa.domain.settings.AppLanguage
import com.fem.linexa.domain.settings.ThemeMode
import com.fem.linexa.ui.components.ScreenEffect
import com.fem.linexa.ui.components.haven.HavenDestination
import com.fem.linexa.ui.components.haven.HavenScreen
import com.fem.linexa.ui.components.haven.HSheet
import com.fem.linexa.ui.components.haven.LocalHavenMotions
import com.fem.linexa.ui.components.rememberScreenActive
import com.fem.linexa.ui.settings.AppSettingsState
import com.fem.linexa.ui.settings.rememberAppSettingsState
import com.fem.linexa.ui.theme.haven.HavenTheme
import com.fem.linexa.ui.theme.haven.HavenDim
import com.fem.linexa.ui.components.haven.HPageHeader
import com.fem.linexa.ui.theme.haven.HavenType
import com.fem.linexa.ui.components.haven.HBottomNav
import com.fem.linexa.ui.components.haven.havenTabSwipe
import com.fem.linexa.ui.components.haven.HCard
import com.fem.linexa.ui.components.haven.HChevron
import com.fem.linexa.ui.components.haven.HHairline
import com.fem.linexa.ui.components.haven.HRic
import com.fem.linexa.ui.components.haven.HRow
import com.fem.linexa.ui.components.haven.HSectionHeader
import com.fem.linexa.ui.components.haven.HSegmented
import com.fem.linexa.ui.components.haven.HStepper
import com.fem.linexa.ui.components.haven.HToggle
import com.fem.linexa.ui.theme.ColorThemes
import kotlinx.coroutines.launch
import com.fem.linexa.ui.theme.haven.em
import com.fem.linexa.ui.theme.haven.HavenType as HType

/**
 * The Settings tab — HAVEN (concept section 08, `fr-set`).
 *
 * The real groups in one calm scroll, in the concept's order: Access first
 * (the only rows whose state can silently break a workspace), then Language as
 * a single row into a selection sheet, then Appearance (full-width theme
 * segment → Color theme hint → four-column circular swatch grid → Linexa's
 * design-style selector), Terminal, Diagnostics, Performance, Debug,
 * Application Updates, What's New, Help/Community and About — closed by the
 * app icon + version footer ([AppInfoFooter]), the single bottom brand block
 * (a second HFootBrand footer below it rendered the logo twice; removed
 * 2026-08-31).
 * The Terminal group holds only app-scoped presentation preferences —
 * Recent Sessions layout and the keyboard toolbar. Terminal appearance (font
 * size, colours) still belongs to the terminal itself: it is changed at the
 * terminal, not inferred here, and is deliberately not duplicated in Settings.
 * Packages deliberately do NOT appear here: in the Haven
 * architecture they are a workspace tool (Workspace → Tools), not a global
 * destination — matching the concept's information architecture.
 */
@Composable
fun SettingsScreen(
    onOpenAbout: () -> Unit,
    onOpenDeviceInfo: () -> Unit,
    onOpenTerminalLayout: () -> Unit,
    onOpenTerminalToolbar: () -> Unit,
    onOpenWhatsNew: () -> Unit,
    onSelectTab: (HavenDestination) -> Unit,
    appSettings: AppSettingsState = rememberAppSettingsState()
) {
    val h = HavenTheme.colors
    val debugEnabled by appSettings.debugEnabled.collectAsState()
    val themeMode by appSettings.themeMode.collectAsState()
    val colorTheme by appSettings.colorTheme.collectAsState()
    val designStyle by appSettings.designStyle.collectAsState()
    val appLanguage by appSettings.appLanguage.collectAsState()
    val recentSessionsLayout by appSettings.recentSessionsLayout.collectAsState()
    val terminalToolbar by appSettings.terminalToolbar.collectAsState()
    val terminalLimit by appSettings.terminalLimit.collectAsState()
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val logSizeBytes by appSettings.logSizeBytes.collectAsState()
    val logFileCount by appSettings.logFileCount.collectAsState()
    val lastCleared by appSettings.lastClearedBytes.collectAsState()

    // the log statistics are a query, not a construction side effect
    // (NAV-). Measuring them here — on activation, which is STARTED *and*
    // actually on screen — keeps the Diagnostics row honest on every visit
    // without paying for a file stat in `MainActivity`'s first composition.
    val active by rememberScreenActive()
    ScreenEffect(
        active = active,
        onStart = { appSettings.refreshLogStats() },
        onStop = {}
    )

    val content = remember(themeMode, colorTheme, logSizeBytes, logFileCount) {
        GlobalSettingsContent.from(
            themeMode = themeMode,
            colorTheme = colorTheme,
            logSizeBytes = logSizeBytes,
            logFileCount = logFileCount
        )
    }

    LaunchedEffect(lastCleared) {
        if (lastCleared == null) return@LaunchedEffect
        kotlinx.coroutines.delay(CLEAR_CONFIRMATION_MS)
        appSettings.consumeClearResult()
    }

    var languageSheetOpen by rememberSaveable { mutableStateOf(false) }

    Scaffold(
        containerColor = h.bg,
        bottomBar = {
            HBottomNav(selected = HavenDestination.SETTINGS, onSelect = onSelectTab)
        }
    ) { padding ->
        HavenScreen(
            statusBarInsets = false,
            modifier = Modifier
                .padding(padding)
                .havenTabSwipe(
                    current = HavenDestination.SETTINGS,
                    onSelectTab = onSelectTab
                )
        ) {
            LazyColumn(state = listState, modifier = Modifier.fillMaxSize()) {
                item {
                    HPageHeader(eyebrow = "LINEXA", title = stringResource(R.string.haven_settings_title))
                }

                settingsSection {
                    // ── Language ──
                    // One row, not six: the full list made the first screen a
                    // language picker. The sheet keeps every language named in
                    // its own script, so the choice is still findable while
                    // the rest of the UI is in the language being left.
                    HSectionHeader(title = stringResource(R.string.global_settings_language_group))
                    HCard(tight = true) {
                        HRow(
                            title = stringResource(R.string.global_settings_language_group),
                            description = stringResource(languageLabelRes(appLanguage)),
                            onClick = { languageSheetOpen = true },
                            leading = { HRic(R.drawable.ic_haven_globe) },
                            trailing = { HChevron() }
                        )
                    }
                }

                settingsSection {
                    // ── Appearance ──
                    HSectionHeader(title = stringResource(R.string.global_settings_appearance_group))
                    HCard {
                        ThemeSegment(
                            selected = content.themeMode,
                            onSelect = appSettings::setThemeMode
                        )
                        // The concept's hierarchy is Theme → Color theme, with
                        // a hint and the four-column `.swat` grid. The
                        // design-style selector is a Linexa addition; it sits
                        // AFTER those two so it cannot push the reference's own
                        // controls apart.
                        Spacer(modifier = Modifier.height(18.dp))
                        Text(
                            text = stringResource(R.string.global_settings_color_theme_title),
                            style = HavenType.body.copy(fontWeight = FontWeight.Medium),
                            color = h.text
                        )
                        Text(
                            text = stringResource(R.string.global_settings_color_theme_desc),
                            style = HavenType.desc,
                            color = h.text2,
                            modifier = Modifier.padding(top = 4.dp)
                        )
                        Spacer(modifier = Modifier.height(12.dp))
                        ColorThemeGrid(
                            selected = content.colorTheme,
                            onSelect = appSettings::setColorTheme
                        )
                        com.fem.linexa.ui.components.haven.HDesignStyleSelector(
                            selected = designStyle,
                            colorTheme = colorTheme,
                            onSelect = appSettings::setDesignStyle,
                            modifier = Modifier.padding(top = 20.dp)
                        )
                    }
                }

                settingsSection {
                    // ── Access ──
                    // Third, after the two preference groups: these rows can
                    // silently break a workspace (foreground runtime, shared
                    // storage), so they stay ahead of Terminal, Diagnostics,
                    // Debug and Updates — but no longer above the user's
                    // language and appearance choices.
                    HSectionHeader(title = stringResource(R.string.settings_access))
                    AccessSettingsGroup()
                }

                settingsSection {
                    // ── Terminal ──
                    // The terminal owns its font (changed at the terminal,
                    // not here) — but these are genuinely app-scoped
                    // preferences: how Recent Sessions is arranged, which
                    // shortcuts sit above the keyboard, and how many terminal
                    // slots a workspace may use. The first two apply live to an
                    // already-open terminal without recreating a pty; the cap
                    // applies to the next open, never killing an existing pty.
                    HSectionHeader(title = stringResource(R.string.global_settings_terminal_group))
                    HCard(tight = true) {
                        HRow(
                            title = stringResource(R.string.terminal_settings_recent_layout_title),
                            description = recentSessionsLayoutSummary(recentSessionsLayout),
                            onClick = onOpenTerminalLayout,
                            leading = { HRic(R.drawable.ic_haven_layout_columns) },
                            trailing = { HChevron() }
                        )
                        HRow(
                            title = stringResource(R.string.terminal_settings_toolbar_title),
                            description = toolbarSummary(terminalToolbar),
                            onClick = onOpenTerminalToolbar,
                            leading = { HRic(R.drawable.ic_haven_keyboard) },
                            trailing = { HChevron() }
                        )
                        TerminalLimitRow(
                            value = terminalLimit,
                            onValueChange = appSettings::setTerminalLimit
                        )
                        if (showsTerminalLimitPhantomWarning(Build.VERSION.SDK_INT, terminalLimit)) {
                            HHairline()
                            // non-blocking warning. The row is a link to
                            // the existing Access → Process limit guidance
                            // rather than a duplicate block: one source of
                            // truth, and the user can read the current status
                            // and the copyable adb command there.
                            HRow(
                                title = stringResource(R.string.terminal_limit_phantom_title),
                                description = stringResource(R.string.terminal_limit_phantom_message),
                                onClick = {
                                    scope.launch {
                                        listState.animateScrollToItem(ACCESS_SETTINGS_ITEM_INDEX)
                                    }
                                },
                                leading = { HRic(R.drawable.ic_haven_warning, tinted = true) },
                                trailing = { HChevron() }
                            )
                        }
                    }
                }

                settingsSection {
                    // ── Diagnostics ──
                    HSectionHeader(title = stringResource(R.string.global_settings_diagnostics_group))
                    HCard(tight = true) {
                        HRow(
                            title = stringResource(R.string.global_settings_logs_title),
                            description = when (val summary = content.logSummary) {
                                GlobalSettingsContent.LogSummary.Empty ->
                                    stringResource(R.string.global_settings_logs_empty)
                                is GlobalSettingsContent.LogSummary.Present -> stringResource(
                                    R.string.global_settings_logs_present,
                                    summary.sizeLabel,
                                    summary.fileCount
                                )
                            },
                            onClick = null,
                            leading = { HRic(R.drawable.ic_haven_activity) }
                        )
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable(enabled = content.logSummary != GlobalSettingsContent.LogSummary.Empty) {
                                    appSettings.clearAppLogs()
                                }
                                .padding(horizontal = 20.dp, vertical = 10.dp)
                                .heightIn(min = HavenDim.rowMin),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(14.dp)
                        ) {
                            HRic(
                                R.drawable.ic_haven_trash,
                                danger = true
                            )
                            Text(
                                text = if (lastCleared != null) {
                                    stringResource(R.string.global_settings_logs_cleared, lastCleared!!)
                                } else {
                                    stringResource(R.string.global_settings_logs_clear)
                                },
                                style = HavenType.rowTitle,
                                color = h.red
                            )
                        }
                    }
                }

                settingsSection {
                    // ── Device ──
                    // UI/UX: the standalone Performance Dashboard was
                    // removed — Devices & System Information already carries the
                    // live host metrics (CPU/RAM/storage/battery), so a second
                    // destination for the same data was redundant. The device
                    // info screen and its route stay; the shared performance
                    // logic (WorkspacePerformance*, hostinfo providers) is
                    // untouched for the features that still use it.
                    HSectionHeader(title = stringResource(R.string.settings_group_performance))
                    HCard(tight = true) {
                        HRow(
                            title = stringResource(R.string.device_info_row_title),
                            onClick = onOpenDeviceInfo,
                            leading = { HRic(R.drawable.ic_haven_grid) },
                            trailing = { HChevron() }
                        )
                    }
                }

                settingsSection {
                    // ── Debug ──
                    HSectionHeader(title = stringResource(R.string.workspace_debug_title))
                    HCard {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(14.dp)
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = stringResource(R.string.global_settings_debug_title),
                                    style = HavenType.body.copy(fontWeight = FontWeight.Medium),
                                    color = h.text
                                )
                                Text(
                                    text = stringResource(R.string.global_settings_debug_desc),
                                    style = HavenType.desc,
                                    color = h.text2,
                                    modifier = Modifier.padding(top = 3.dp)
                                )
                            }
                            HToggle(checked = debugEnabled, onCheckedChange = appSettings::setDebugEnabled)
                        }
                    }
                }

                settingsSection {
                    // ── Application Updates (2026-11-16) ──
                    // Before Help/About: it is an action group
                    // (check → download → install), not an information group.
                    //  remainder (2026-11-24 continuation): the group
                    // owns its default `hiltViewModel()`, so creating it here
                    // defers the update coordinator window until this lazy item
                    // is actually scrolled into view.
                    AppUpdateGroup()
                }

                settingsSection {
                    // ── What's New ──
                    // Every catalog release and its changes, moved out of the
                    // Home workspace list into Settings so it is findable
                    // without a deck or acknowledgement state.
                    HSectionHeader(title = stringResource(R.string.whats_new_title))
                    HCard(tight = true) {
                        HRow(
                            title = stringResource(R.string.whats_new_title),
                            description = stringResource(R.string.global_settings_whats_new_desc),
                            onClick = onOpenWhatsNew,
                            leading = { HRic(R.drawable.ic_haven_star) },
                            trailing = { HChevron() }
                        )
                    }
                }

                settingsSection {
                    // ── Help / Community ──
                    // Access already sits at the top of the screen; only the
                    // two documentation/community groups remain here, next to
                    // About as the concept's closing information block.
                    HelpSettingsGroups()
                }

                settingsSection {
                    // ── About ──
                    HSectionHeader(title = stringResource(R.string.global_settings_about_group))
                    HCard(tight = true) {
                        HRow(
                            title = stringResource(R.string.global_settings_about_title),
                            description = stringResource(R.string.global_settings_about_desc),
                            onClick = onOpenAbout,
                            leading = { HRic(R.drawable.ic_haven_shield) },
                            trailing = { HChevron() }
                        )
                    }
                }

                settingsSection {
                    AppInfoFooter()
                }
            }
        }

        if (languageSheetOpen) {
            HSheet(
                onDismiss = { languageSheetOpen = false },
                title = stringResource(R.string.global_settings_language_group)
            ) {
                Column(modifier = Modifier.padding(horizontal = 12.dp)) {
                    HCard(tight = true) {
                        LanguageOptionRow(
                            title = stringResource(R.string.global_settings_language_system),
                            description = stringResource(R.string.global_settings_language_system_desc),
                            selected = appLanguage == AppLanguage.SYSTEM,
                            onClick = {
                                appSettings.setAppLanguage(AppLanguage.SYSTEM)
                                languageSheetOpen = false
                            }
                        )
                        LanguageOptionRow(
                            title = stringResource(R.string.global_settings_language_english),
                            selected = appLanguage == AppLanguage.ENGLISH,
                            onClick = {
                                appSettings.setAppLanguage(AppLanguage.ENGLISH)
                                languageSheetOpen = false
                            }
                        )
                        LanguageOptionRow(
                            title = stringResource(R.string.global_settings_language_persian),
                            selected = appLanguage == AppLanguage.PERSIAN,
                            onClick = {
                                appSettings.setAppLanguage(AppLanguage.PERSIAN)
                                languageSheetOpen = false
                            }
                        )
                        LanguageOptionRow(
                            title = stringResource(R.string.global_settings_language_chinese),
                            selected = appLanguage == AppLanguage.CHINESE,
                            onClick = {
                                appSettings.setAppLanguage(AppLanguage.CHINESE)
                                languageSheetOpen = false
                            }
                        )
                        LanguageOptionRow(
                            title = stringResource(R.string.global_settings_language_hindi),
                            selected = appLanguage == AppLanguage.HINDI,
                            onClick = {
                                appSettings.setAppLanguage(AppLanguage.HINDI)
                                languageSheetOpen = false
                            }
                        )
                        LanguageOptionRow(
                            title = stringResource(R.string.global_settings_language_russian),
                            selected = appLanguage == AppLanguage.RUSSIAN,
                            onClick = {
                                appSettings.setAppLanguage(AppLanguage.RUSSIAN)
                                languageSheetOpen = false
                            }
                        )
                        LanguageOptionRow(
                            title = stringResource(R.string.global_settings_language_arabic),
                            selected = appLanguage == AppLanguage.ARABIC,
                            onClick = {
                                appSettings.setAppLanguage(AppLanguage.ARABIC)
                                languageSheetOpen = false
                            }
                        )
                        LanguageOptionRow(
                            title = stringResource(R.string.global_settings_language_german),
                            selected = appLanguage == AppLanguage.GERMAN,
                            onClick = {
                                appSettings.setAppLanguage(AppLanguage.GERMAN)
                                languageSheetOpen = false
                            }
                        )
                        LanguageOptionRow(
                            title = stringResource(R.string.global_settings_language_french),
                            selected = appLanguage == AppLanguage.FRENCH,
                            onClick = {
                                appSettings.setAppLanguage(AppLanguage.FRENCH)
                                languageSheetOpen = false
                            }
                        )
                        LanguageOptionRow(
                            title = stringResource(R.string.global_settings_language_spanish),
                            selected = appLanguage == AppLanguage.SPANISH,
                            onClick = {
                                appSettings.setAppLanguage(AppLanguage.SPANISH)
                                languageSheetOpen = false
                            }
                        )
                        LanguageOptionRow(
                            title = stringResource(R.string.global_settings_language_portuguese),
                            selected = appLanguage == AppLanguage.PORTUGUESE,
                            onClick = {
                                appSettings.setAppLanguage(AppLanguage.PORTUGUESE)
                                languageSheetOpen = false
                            }
                        )
                        LanguageOptionRow(
                            title = stringResource(R.string.global_settings_language_japanese),
                            selected = appLanguage == AppLanguage.JAPANESE,
                            onClick = {
                                appSettings.setAppLanguage(AppLanguage.JAPANESE)
                                languageSheetOpen = false
                            }
                        )
                    }
                }
            }
        }
    }
}

private const val CLEAR_CONFIRMATION_MS = 4_000L

/**
 * the `LazyColumn` item index of the Access section the
 * terminal-limit phantom warning links to. Zero-based: 0 = page header,
 * 1 = access, 2 = language, 3 = appearance, 4 = terminal, 5 = diagnostics,
 * 6 = performance, 7 = debug, 8 = updates, 9 = help/community, 10 = about,
 * 11 = footer. A source test pins this against the section order; if a section
 * is inserted above Access, update both.
 */
/**
 * Lazy item index of the Access section, used by the terminal-limit warning to
 * scroll to the process-limit guidance. Header = 0, Language = 1, Appearance =
 * 2, Access = 3 (Task 4 order).
 */
private const val ACCESS_SETTINGS_ITEM_INDEX = 3

/**
 * the per-workspace terminal cap control.
 *
 * The current value is the middle text of the stepper; [TerminalLimits.MIN_PER_WORKSPACE]
 * and [TerminalLimits.MAX_PER_WORKSPACE] are the disabled boundaries. The write
 * is clamped again in [AppSettingsState] and the repository, and the runtime
 * manager reads the same key — so this row changes the next open, never an
 * already-running terminal.
 */
@Composable
private fun TerminalLimitRow(
    value: Int,
    onValueChange: (Int) -> Unit
) {
    val h = HavenTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = HavenDim.rowMin)
            .padding(horizontal = 20.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        HRic(R.drawable.ic_haven_cpu)
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = stringResource(R.string.terminal_limit_settings_title),
                style = HavenType.rowTitle,
                color = h.text
            )
            Text(
                text = stringResource(
                    R.string.terminal_limit_settings_desc,
                    TerminalLimits.MIN_PER_WORKSPACE,
                    TerminalLimits.MAX_PER_WORKSPACE
                ),
                style = HavenType.desc,
                color = h.text2,
                modifier = Modifier.padding(top = 3.dp)
            )
        }
        HStepper(
            value = value,
            onIncrement = { onValueChange(value + 1) },
            onDecrement = { onValueChange(value - 1) },
            canIncrement = value < TerminalLimits.MAX_PER_WORKSPACE,
            canDecrement = value > TerminalLimits.MIN_PER_WORKSPACE,
            valueLabel = value.toString(),
            decrementContentDescription = stringResource(R.string.terminal_limit_decrease),
            incrementContentDescription = stringResource(R.string.terminal_limit_increase)
        )
    }
}

/**
 * One Settings section as a single `LazyColumn` item.
 *
 * the body used to be a plain `Column` + `verticalScroll`, which
 * composes every section — including `AppUpdateGroup` and its view model —
 * on the first visit even though the lower half is below the fold. Lazy items
 * compose when scrolled into view. The wrapper keeps the old horizontal inset
 * (`HavenDim.screenH`) and, because sections stay whole, their internal
 * spacing and card grouping are unchanged.
 */
private fun LazyListScope.settingsSection(content: @Composable () -> Unit) {
    item {
        Column(modifier = Modifier.padding(horizontal = HavenDim.screenH)) {
            content()
        }
    }
}

/**
 * One language row. The check is a real trailing state (not a color-only
 * selection) and carries a translated content description, so the current
 * choice is visible and announced before the row is tapped.
 */
@Composable
private fun LanguageOptionRow(
    title: String,
    selected: Boolean,
    onClick: () -> Unit,
    description: String? = null
) {
    val h = HavenTheme.colors
    HRow(
        title = title,
        description = description,
        onClick = onClick,
        trailing = if (selected) {
            {
                Icon(
                    painter = androidx.compose.ui.res.painterResource(R.drawable.ic_haven_check),
                    contentDescription = stringResource(R.string.global_settings_language_selected),
                    tint = h.primary,
                    modifier = Modifier.size(18.dp)
                )
            }
        } else {
            null
        }
    )
}

/** Theme mode — the concept's full-width `.seg` inside the Appearance card. */
@Composable
private fun ThemeSegment(
    selected: ThemeMode,
    onSelect: (ThemeMode) -> Unit
) {
    val h = HavenTheme.colors
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Text(
            text = stringResource(R.string.global_settings_theme_title),
            style = HavenType.body.copy(fontWeight = FontWeight.Medium),
            color = h.text
        )
        HSegmented(
            options = ThemeMode.entries.map { stringResource(themeModeLabel(it)) },
            selected = ThemeMode.entries.indexOf(selected),
            onSelect = { index -> onSelect(ThemeMode.entries[index]) },
            modifier = Modifier.fillMaxWidth()
        )
    }
}

private fun themeModeLabel(mode: ThemeMode): Int = when (mode) {
    ThemeMode.SYSTEM -> R.string.global_settings_theme_system
    ThemeMode.LIGHT -> R.string.global_settings_theme_light
    ThemeMode.DARK -> R.string.global_settings_theme_dark
}

private fun languageLabelRes(language: AppLanguage): Int = when (language) {
    AppLanguage.SYSTEM -> R.string.global_settings_language_system
    AppLanguage.ENGLISH -> R.string.global_settings_language_english
    AppLanguage.PERSIAN -> R.string.global_settings_language_persian
    AppLanguage.CHINESE -> R.string.global_settings_language_chinese
    AppLanguage.HINDI -> R.string.global_settings_language_hindi
    AppLanguage.RUSSIAN -> R.string.global_settings_language_russian
    AppLanguage.ARABIC -> R.string.global_settings_language_arabic
    AppLanguage.GERMAN -> R.string.global_settings_language_german
    AppLanguage.FRENCH -> R.string.global_settings_language_french
    AppLanguage.SPANISH -> R.string.global_settings_language_spanish
    AppLanguage.PORTUGUESE -> R.string.global_settings_language_portuguese
    AppLanguage.JAPANESE -> R.string.global_settings_language_japanese
}

private fun colorThemeLabel(theme: com.fem.linexa.domain.settings.ColorTheme): Int = when (theme) {
    com.fem.linexa.domain.settings.ColorTheme.ALPINE_BLUE -> R.string.global_settings_color_theme_alpine_blue
    com.fem.linexa.domain.settings.ColorTheme.LAVENDER -> R.string.global_settings_color_theme_lavender
    com.fem.linexa.domain.settings.ColorTheme.FOREST -> R.string.global_settings_color_theme_forest
    com.fem.linexa.domain.settings.ColorTheme.SUNSET -> R.string.global_settings_color_theme_sunset
}

/**
 * The concept's `.swat` — a four-column grid of 44dp circular swatches with an
 * 11sp label under each. The selected swatch grows 5% and gains the concept's
 * double ring (3dp of surface, then 2dp of the swatch itself) via nested
 * circles, so it reads the same on any surface without a shadow.
 */
@Composable
private fun ColorThemeGrid(
    selected: com.fem.linexa.domain.settings.ColorTheme,
    onSelect: (com.fem.linexa.domain.settings.ColorTheme) -> Unit
) {
    val h = HavenTheme.colors
    val motions = LocalHavenMotions.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .selectableGroup(),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        com.fem.linexa.domain.settings.ColorTheme.entries.forEach { theme ->
            val isSelected = theme == selected
            val swatch = ColorThemes.swatch(theme)
            val scale by animateFloatAsState(
                targetValue = if (isSelected) 1.05f else 1f,
                animationSpec = motions.segmentSpec(),
                label = "color-theme-scale"
            )
            Column(
                modifier = Modifier
                    .weight(1f)
                    .selectable(
                        selected = isSelected,
                        role = Role.RadioButton,
                        onClick = { onSelect(theme) }
                    )
                    .padding(vertical = 4.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Box(
                    modifier = Modifier
                        .size(54.dp)
                        .graphicsLayer {
                            scaleX = scale
                            scaleY = scale
                        },
                    contentAlignment = Alignment.Center
                ) {
                    if (isSelected) {
                        // The concept's `.swat .on i` ring: 44dp swatch, 3dp of
                        // surface, then 2dp of the swatch itself (54dp total).
                        Box(Modifier.size(54.dp).clip(CircleShape).background(swatch))
                        Box(Modifier.size(50.dp).clip(CircleShape).background(h.surface))
                    }
                    Box(Modifier.size(44.dp).clip(CircleShape).background(swatch))
                }
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = stringResource(colorThemeLabel(theme)),
                    style = HavenType.desc.copy(fontSize = 11.sp),
                    color = if (isSelected) h.text else h.text2,
                    fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                    textAlign = TextAlign.Center,
                    maxLines = 2
                )
            }
        }
    }
}
