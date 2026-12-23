package com.fem.linexa.design

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.fem.linexa.R
import com.fem.linexa.core.i18n.AppLayoutDirection
import com.fem.linexa.core.i18n.AppLocale
import com.fem.linexa.domain.settings.AppLanguage
import com.fem.linexa.domain.settings.ColorTheme
import com.fem.linexa.domain.settings.DesignStyle
import com.fem.linexa.ui.components.haven.HBadge
import com.fem.linexa.ui.components.haven.HBanner
import com.fem.linexa.ui.components.haven.HBlob
import com.fem.linexa.ui.components.haven.HBottomNav
import com.fem.linexa.ui.components.haven.HButton
import com.fem.linexa.ui.components.haven.HCatChip
import com.fem.linexa.ui.components.haven.HCatKindOf
import com.fem.linexa.ui.components.haven.HCard
import com.fem.linexa.ui.components.haven.HCheckbox
import com.fem.linexa.ui.components.haven.HChevron
import com.fem.linexa.ui.components.haven.HChip
import com.fem.linexa.ui.components.haven.HChipRow
import com.fem.linexa.ui.components.haven.HCoreBar
import com.fem.linexa.ui.components.haven.HCrumbs
import com.fem.linexa.ui.components.haven.HDesignStyleSelector
import com.fem.linexa.ui.components.haven.HDialog
import com.fem.linexa.ui.components.haven.HDot
import com.fem.linexa.ui.components.haven.HEmpty
import com.fem.linexa.ui.components.haven.HEmptyRail
import com.fem.linexa.ui.components.haven.HError
import com.fem.linexa.ui.components.haven.HExpandablePanel
import com.fem.linexa.ui.components.haven.HFactRow
import com.fem.linexa.ui.components.haven.HField
import com.fem.linexa.ui.components.haven.HFilterChip
import com.fem.linexa.ui.components.haven.HFootBrand
import com.fem.linexa.ui.components.haven.HGlyph
import com.fem.linexa.ui.components.haven.HHairline
import com.fem.linexa.ui.components.haven.HIconCircle
import com.fem.linexa.ui.components.haven.HIconGhost
import com.fem.linexa.ui.components.haven.HLoading
import com.fem.linexa.ui.components.haven.HMenu
import com.fem.linexa.ui.components.haven.HMenuItem
import com.fem.linexa.ui.components.haven.HMetricPair
import com.fem.linexa.ui.components.haven.HMiniStat
import com.fem.linexa.ui.components.haven.HMonoBlock
import com.fem.linexa.ui.components.haven.HPageHeader
import com.fem.linexa.ui.components.haven.HPill
import com.fem.linexa.ui.components.haven.HProgress
import com.fem.linexa.ui.components.haven.HResourceCard
import com.fem.linexa.ui.components.haven.HResourceMetric
import com.fem.linexa.ui.components.haven.HRic
import com.fem.linexa.ui.components.haven.HRow
import com.fem.linexa.ui.components.haven.HSearchField
import com.fem.linexa.ui.components.haven.HSearchMorphBar
import com.fem.linexa.ui.components.haven.HSectionHeader
import com.fem.linexa.ui.components.haven.HSegmented
import com.fem.linexa.ui.components.haven.HSheet
import com.fem.linexa.ui.components.haven.HSpark
import com.fem.linexa.ui.components.haven.HSpinner
import com.fem.linexa.ui.components.haven.HStatus
import com.fem.linexa.ui.components.haven.HStepper
import com.fem.linexa.ui.components.haven.HStorageBar
import com.fem.linexa.ui.components.haven.HSubHeader
import com.fem.linexa.ui.components.haven.HSwitch
import com.fem.linexa.ui.components.haven.HTextButton
import com.fem.linexa.ui.components.haven.HTile
import com.fem.linexa.ui.components.haven.HToggle
import com.fem.linexa.ui.components.haven.HTopBar
import com.fem.linexa.ui.components.haven.HVRow
import com.fem.linexa.ui.components.haven.HavenBadgeKind
import com.fem.linexa.ui.components.haven.HavenButtonSize
import com.fem.linexa.ui.components.haven.HavenButtonVariant
import com.fem.linexa.ui.components.haven.HavenCatKind
import com.fem.linexa.ui.components.haven.HavenDestination
import com.fem.linexa.ui.components.haven.HavenExtraKeys
import com.fem.linexa.ui.components.haven.HavenSessionDot
import com.fem.linexa.ui.components.haven.HavenSessionDotChip
import com.fem.linexa.ui.components.haven.HavenSidebar
import com.fem.linexa.ui.components.haven.HavenTerminalBar
import com.fem.linexa.ui.components.haven.HavenTerminalModifiers
import com.fem.linexa.ui.components.haven.HavenTerminalSheet
import com.fem.linexa.ui.components.haven.HavenTerminalSurface
import com.fem.linexa.ui.components.haven.HavenWindowControl
import com.fem.linexa.ui.components.haven.HavenWindowControlGroup
import com.fem.linexa.ui.components.haven.WindowControlType
import com.fem.linexa.ui.theme.LinexaTheme
import com.fem.linexa.ui.theme.Spacing
import com.fem.linexa.ui.theme.haven.HavenDim
import com.fem.linexa.ui.theme.haven.HavenStyle
import com.fem.linexa.ui.theme.haven.HavenTheme
import com.fem.linexa.ui.theme.haven.HavenType

/**
 * Debug-only primitive gallery for manual visual checks.
 *
 * Renders every public `H*` primitive in 2 styles × 2 themes × (en, fa). The
 * app's style and script bridges ([HavenStyle], [HavenScript]) are single global
 * snapshots published from `LinexaTheme`, so the combinations cannot be
 * composed side by side: the three selectors at the top switch the whole
 * gallery instead, which is also how a reviewer compares them.
 *
 * This file lives in `src/debug`, is registered in the debug manifest, and is
 * not part of a release build. The copy is hard-coded English deliberately —
 * it is tooling, not product UI — except the "Localized copy" section, which
 * reads real resources so the Persian script profile and RTL are exercised.
 */
class PrimitiveGalleryActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            var style by remember {
                mutableStateOf(DesignStyle.PROMPT_NATIVE)
            }
            var dark by remember { mutableStateOf(true) }
            var language by remember { mutableStateOf(AppLanguage.ENGLISH) }

            val baseContext = LocalContext.current
            val localizedContext = remember(baseContext, language) {
                AppLocale.localizedContext(baseContext, language)
            }
            val localizedConfiguration = remember(localizedContext) {
                localizedContext.resources.configuration
            }
            val direction =
                if (AppLocale.layoutDirectionFor(language) == AppLayoutDirection.RTL) {
                    LayoutDirection.Rtl
                } else {
                    LayoutDirection.Ltr
                }

            // LinexaTheme reads LocalConfiguration for the script profile, so the
            // locale wrapper must sit outside it (the app root does the same).
            CompositionLocalProvider(
                LocalContext provides localizedContext,
                LocalConfiguration provides localizedConfiguration,
                LocalLayoutDirection provides direction
            ) {
                LinexaTheme(
                    darkTheme = dark,
                    colorTheme = ColorTheme.ALPINE_BLUE,
                    designStyle = style
                ) {
                    GalleryContent(
                        style = style,
                        dark = dark,
                        language = language,
                        onStyleChange = { style = it },
                        onDarkChange = { dark = it },
                        onLanguageChange = { language = it }
                    )
                }
            }
        }
    }
}

@Composable
private fun GalleryContent(
    style: DesignStyle,
    dark: Boolean,
    language: AppLanguage,
    onStyleChange: (DesignStyle) -> Unit,
    onDarkChange: (Boolean) -> Unit,
    onLanguageChange: (AppLanguage) -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(HavenDim.cardPad)
    ) {
        Text(
            text = "Linexa primitive gallery",
            style = HavenType.titleLg,
            color = HavenTheme.colors.text
        )
        Text(
            text = "2 styles × 2 themes × (en, fa) — debug build only",
            style = HavenType.desc,
            color = HavenTheme.colors.text2
        )
        Spacer(modifier = Modifier.height(Spacing.sm))
        HSegmented(
            options = listOf("Prompt Native", "Haven Evolved"),
            selected = if (style == DesignStyle.PROMPT_NATIVE) 0 else 1,
            onSelect = { index ->
                onStyleChange(
                    if (index == 0) DesignStyle.PROMPT_NATIVE else DesignStyle.HAVEN_EVOLVED
                )
            }
        )
        Spacer(modifier = Modifier.height(Spacing.xs))
        HSegmented(
            options = listOf("Dark", "Light"),
            selected = if (dark) 0 else 1,
            onSelect = { index -> onDarkChange(index == 0) }
        )
        Spacer(modifier = Modifier.height(Spacing.xs))
        HSegmented(
            options = listOf("English", "فارسی"),
            selected = if (language == AppLanguage.ENGLISH) 0 else 1,
            onSelect = { index ->
                onLanguageChange(
                    if (index == 0) AppLanguage.ENGLISH else AppLanguage.PERSIAN
                )
            }
        )

        GalleryBody()
    }
}

@Composable
private fun GalleryBody() {
    val h = HavenTheme.colors
    val h1 = HavenTheme.colors
    var showDialog by remember { mutableStateOf(false) }
    var showSheet by remember { mutableStateOf(false) }
    var showMenu by remember { mutableStateOf(false) }
    var showTerminalSheet by remember { mutableStateOf(false) }
    var checked by remember { mutableStateOf(true) }
    var switched by remember { mutableStateOf(true) }
    var toggled by remember { mutableStateOf(true) }
    var chipSelected by remember { mutableStateOf(true) }
    var filterA by remember { mutableStateOf(true) }
    var filterB by remember { mutableStateOf(false) }
    var segment by remember { mutableIntStateOf(1) }
    var stepper by remember { mutableIntStateOf(3) }
    var field by remember { mutableStateOf("~/linexa") }
    var monoField by remember { mutableStateOf("proot-distro login alpine") }
    var search by remember { mutableStateOf("") }
    var morphActive by remember { mutableStateOf(false) }
    var morphQuery by remember { mutableStateOf("") }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(top = Spacing.md),
        verticalArrangement = Arrangement.spacedBy(Spacing.md)
    ) {
        GallerySection("Buttons") {
            Row(horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                HButton(label = "Primary", onClick = {})
                HButton(
                    label = "Secondary",
                    onClick = {},
                    variant = HavenButtonVariant.SECONDARY
                )
                HButton(label = "Ghost", onClick = {}, variant = HavenButtonVariant.GHOST)
            }
            Spacer(modifier = Modifier.height(Spacing.sm))
            Row(horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                HButton(label = "Danger", onClick = {}, variant = HavenButtonVariant.DANGER)
                HButton(label = "Small", onClick = {}, size = HavenButtonSize.SMALL)
                HButton(label = "Disabled", onClick = {}, enabled = false)
            }
            Spacer(modifier = Modifier.height(Spacing.sm))
            HButton(
                label = "Block button",
                onClick = {},
                block = true,
                icon = { HRic(R.drawable.ic_haven_terminal, size = 24.dp, iconSize = 13.dp) }
            )
            Spacer(modifier = Modifier.height(Spacing.xs))
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Spacing.xs)
            ) {
                HTextButton(label = "Text action", onClick = {})
                HTextButton(label = "Compact", onClick = {}, compact = true)
                HTextButton(label = "Delete", onClick = {}, danger = true)
                HTextButton(label = "Disabled text", onClick = {}, enabled = false)
            }
        }

        GallerySection("Icon actions") {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Spacing.md)
            ) {
                HIconCircle(
                    iconRes = R.drawable.ic_haven_settings,
                    contentDescription = "Settings",
                    onClick = {}
                )
                HIconCircle(
                    iconRes = R.drawable.ic_haven_terminal,
                    contentDescription = "Terminal",
                    onClick = {},
                    accent = true
                )
                HIconGhost(
                    iconRes = R.drawable.ic_haven_close,
                    contentDescription = "Close",
                    onClick = {}
                )
                HIconGhost(
                    imageVector = Icons.Outlined.Close,
                    contentDescription = "Close (vector)",
                    onClick = {},
                    small = true
                )
                HRic(R.drawable.ic_haven_cpu)
                HRic(R.drawable.ic_haven_memory, tinted = true)
                HRic(R.drawable.ic_custom_delete, danger = true)
            }
        }

        GallerySection("Selection controls") {
            Row(verticalAlignment = Alignment.CenterVertically) {
                HCheckbox(checked = checked, onCheckedChange = { checked = it })
                Spacer(modifier = Modifier.width(Spacing.sm))
                Text("Checkbox", style = HavenType.body, color = h.text)
                Spacer(modifier = Modifier.width(Spacing.lg))
                HCheckbox(checked = false, onCheckedChange = null)
                Spacer(modifier = Modifier.width(Spacing.sm))
                Text("Row-owned", style = HavenType.desc, color = h.text2)
            }
            Spacer(modifier = Modifier.height(Spacing.xs))
            Row(verticalAlignment = Alignment.CenterVertically) {
                HSwitch(checked = switched, onCheckedChange = { switched = it })
                Spacer(modifier = Modifier.width(Spacing.lg))
                HToggle(checked = toggled, onCheckedChange = { toggled = it })
                Spacer(modifier = Modifier.width(Spacing.sm))
                Text("Toggle", style = HavenType.body, color = h.text)
            }
            Spacer(modifier = Modifier.height(Spacing.sm))
            HSegmented(
                options = listOf("One", "Two", "Three"),
                selected = segment,
                onSelect = { segment = it }
            )
            Spacer(modifier = Modifier.height(Spacing.sm))
            HSegmented(
                options = listOf("Small", "Mini"),
                selected = 0,
                onSelect = {},
                mini = true
            )
            Spacer(modifier = Modifier.height(Spacing.sm))
            HStepper(
                value = stepper,
                onIncrement = { stepper += 1 },
                onDecrement = { stepper -= 1 },
                canDecrement = stepper > 0,
                decrementContentDescription = "Decrease",
                incrementContentDescription = "Increase"
            )
        }

        GallerySection("Chips and badges") {
            HChipRow {
                HChip(label = "Selected", selected = chipSelected, onClick = { chipSelected = !chipSelected })
                HChip(label = "Unselected", selected = false, onClick = {})
                HChip(label = "Disabled", selected = false, enabled = false, onClick = {})
                HFilterChip(selected = filterA, onClick = { filterA = !filterA }, label = "Filter A")
                HFilterChip(selected = filterB, onClick = { filterB = !filterB }, label = "Filter B")
            }
            Spacer(modifier = Modifier.height(Spacing.sm))
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Spacing.sm)
            ) {
                HPill(text = "pill")
                HBadge(label = "NEW", kind = HavenBadgeKind.PRIMARY)
                HBadge(label = "ERR", kind = HavenBadgeKind.DANGER)
                HBadge(label = "Checked", kind = HavenBadgeKind.PRIMARY, checked = true, onClick = {})
                HCatChip(kind = HavenCatKind.NEW)
                HCatChip(kind = HavenCatKind.IMPROVED)
                HCatChip(kind = HavenCatKind.FIXED)
                HCatChip(kind = HavenCatKind.CHANGED)
                HCatChip(kind = HavenCatKind.PERFORMANCE)
            }
            Spacer(modifier = Modifier.height(Spacing.sm))
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Spacing.sm)
            ) {
                HDot(color = h.primary)
                HDot(color = h.red, pulsing = true)
                HStatus(text = "Running", color = h.primary, coloredText = true)
                HStatus(text = "Stopped", color = h.muted, pulsing = true)
            }
        }

        GallerySection("Fields") {
            HField(
                value = field,
                onValueChange = { field = it },
                label = "Path",
                supportingText = "Single-line field",
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(modifier = Modifier.height(Spacing.sm))
            HField(
                value = monoField,
                onValueChange = { monoField = it },
                label = "Command",
                mono = true,
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(modifier = Modifier.height(Spacing.sm))
            HField(
                value = "90000",
                onValueChange = {},
                label = "Port",
                isError = true,
                supportingText = "Port must be between 1024 and 65535",
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(modifier = Modifier.height(Spacing.sm))
            HSearchField(
                value = search,
                onValueChange = { search = it },
                placeholder = "Search workspaces",
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(modifier = Modifier.height(Spacing.sm))
            HSearchMorphBar(
                active = morphActive,
                onActiveChange = { morphActive = it },
                query = morphQuery,
                onQueryChange = { morphQuery = it },
                placeholder = "Search morph",
                idleContent = {
                    Text("Idle content", style = HavenType.body, color = h.text2)
                }
            )
        }

        GallerySection("Data display") {
            HStorageBar(fraction = 0.62f)
            Spacer(modifier = Modifier.height(Spacing.sm))
            HProgress(fraction = 0.42f)
            Spacer(modifier = Modifier.height(Spacing.xs))
            HProgress(fraction = null, big = true)
            Spacer(modifier = Modifier.height(Spacing.sm))
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Spacing.md)
            ) {
                HSpinner()
                HSpinner(small = true)
                HBlob()
                HSpark(points = listOf(0.2f, 0.7f, 0.4f, 0.9f, 0.5f), modifier = Modifier.width(120.dp))
            }
            Spacer(modifier = Modifier.height(Spacing.sm))
            HTile(
                label = "CPU",
                value = "42%",
                sub = "8 cores · 2.4 GHz",
                history = listOf(0.2f, 0.5f, 0.3f, 0.8f, 0.4f, 0.6f),
                accent = h.blue
            )
            Spacer(modifier = Modifier.height(Spacing.sm))
            HCoreBar(label = "core 0", fraction = 0.42f)
            HCoreBar(label = "core 1", fraction = 0.71f)
            Spacer(modifier = Modifier.height(Spacing.sm))
            HFactRow(
                icon = { HRic(R.drawable.ic_haven_cpu, size = 22.dp, iconSize = 12.dp) },
                label = "Kernel",
                value = "6.6.30-linexa"
            )
            HVRow(label = "Uptime", value = "3h 12m")
            HVRow(label = "Last row", value = "no divider", divider = false)
            Spacer(modifier = Modifier.height(Spacing.sm))
            Row(horizontalArrangement = Arrangement.spacedBy(Spacing.md)) {
                HMiniStat(label = "Sessions", value = "3")
                HMiniStat(label = "Workspaces", value = "2")
            }
            Spacer(modifier = Modifier.height(Spacing.sm))
            HMetricPair(
                start = { HMiniStat(label = "In", value = "1.2 MB/s") },
                end = { HMiniStat(label = "Out", value = "340 KB/s") }
            )
            Spacer(modifier = Modifier.height(Spacing.sm))
            HResourceMetric(
                label = "Memory",
                value = "1.8 GB",
                fraction = 0.45f,
                accent = h.blue,
                detail = "of 4.0 GB",
                prominent = true
            )
            Spacer(modifier = Modifier.height(Spacing.sm))
            HResourceMetric(
                label = "Temperature",
                value = "—",
                fraction = null,
                accent = h.amber,
                detail = "not reported"
            )
            Spacer(modifier = Modifier.height(Spacing.sm))
            HEmptyRail()
            Spacer(modifier = Modifier.height(Spacing.sm))
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Spacing.sm)
            ) {
                HGlyph(letter = "L", color = h.blue)
                HGlyph(letter = "A", color = h.primary, darkText = true)
            }
        }

        GallerySection("Surfaces") {
            HResourceCard(
                title = "Device",
                iconRes = R.drawable.ic_haven_cpu,
                accent = h.blue,
                caption = "Shared resource card",
                status = "Measuring…",
                onClick = {}
            ) {
                HResourceMetric(
                    label = "CPU",
                    value = "42%",
                    fraction = 0.42f,
                    accent = h.blue
                )
            }
            Spacer(modifier = Modifier.height(Spacing.sm))
            HCard(tight = true) {
                HRow(
                    title = "Grouped row",
                    description = "Description in prose",
                    leading = { HRic(R.drawable.ic_haven_box) },
                    trailing = { HChevron() },
                    onClick = {}
                )
                HHairline()
                HRow(
                    title = "Mono description",
                    description = "/home/user/projects",
                    descriptionMono = true,
                    onClick = {}
                )
                HHairline()
                HRow(
                    title = "Locked row",
                    description = "enabled = false",
                    enabled = false,
                    trailing = { HPill(text = "locked") }
                )
            }
            Spacer(modifier = Modifier.height(Spacing.sm))
            HCard(grouped = true) {
                Text("Grouped card (solid border in Prompt Native)", style = HavenType.body, color = h.text)
            }
            Spacer(modifier = Modifier.height(Spacing.sm))
            HCard(color = h.tint, tint = true) {
                Text("Tint card", style = HavenType.body, color = h.text)
            }
            Spacer(modifier = Modifier.height(Spacing.sm))
            HExpandablePanel(expanded = true) {
                Text("Expanded panel body", style = HavenType.desc, color = h.text2)
            }
            Spacer(modifier = Modifier.height(Spacing.sm))
            HCrumbs(crumbs = listOf("Home", "Workspaces", "dev"), current = 2)
            Spacer(modifier = Modifier.height(Spacing.sm))
            HBanner {
                Text("Banner content", style = HavenType.body, color = h.primary)
            }
            Spacer(modifier = Modifier.height(Spacing.sm))
            HMonoBlock(
                text = "linexa@localhost:~$ uname -a\nLinux localhost 6.6.30-linexa aarch64",
                maxLines = 4,
                overflow = TextOverflow.Ellipsis
            )
        }

        GallerySection("States") {
            HEmpty(
                title = "No workspaces yet",
                description = "Create one to get started",
                actionLabel = "Create workspace",
                onAction = {}
            )
            Spacer(modifier = Modifier.height(Spacing.sm))
            HLoading(label = "Loading workspaces…")
            Spacer(modifier = Modifier.height(Spacing.sm))
            HError(
                title = "Could not load",
                detail = "Runtime unavailable",
                retryLabel = "Retry",
                onRetry = {}
            )
        }

        GallerySection("Chrome") {
            HPageHeader(
                eyebrow = "WORKSPACE",
                title = "Page header",
                count = "3",
                subtitle = "Subtitle text"
            )
            Spacer(modifier = Modifier.height(Spacing.sm))
            HTopBar(
                title = "Top bar",
                subtitle = "subtitle",
                subtitleMono = true,
                onBack = {},
                backContentDescription = "Back"
            )
            Spacer(modifier = Modifier.height(Spacing.sm))
            HSubHeader(
                title = "Sub header",
                subtitle = "subtitle",
                onBack = {},
                backContentDescription = "Back"
            )
            Spacer(modifier = Modifier.height(Spacing.sm))
            HSectionHeader(title = "Section header", trailing = { HPill(text = "trailing") })
            HFootBrand(versionLine = "Linexa v0.0.0 (debug)")
            Spacer(modifier = Modifier.height(Spacing.sm))
            HBottomNav(
                selected = HavenDestination.WORKSPACES,
                onSelect = {},
                workspaceCount = 2
            )
        }

        GallerySection("Navigation, menu and overlays") {
            Row(horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                HButton(label = "Open dialog", onClick = { showDialog = true })
                HButton(
                    label = "Open sheet",
                    onClick = { showSheet = true },
                    variant = HavenButtonVariant.SECONDARY
                )
                HButton(
                    label = "Open terminal sheet",
                    onClick = { showTerminalSheet = true },
                    variant = HavenButtonVariant.SECONDARY
                )
            }
            Spacer(modifier = Modifier.height(Spacing.sm))
            Box {
                HButton(
                    label = "Open menu",
                    onClick = { showMenu = true },
                    variant = HavenButtonVariant.SECONDARY
                )
                HMenu(
                    expanded = showMenu,
                    onDismiss = { showMenu = false },
                    items = listOf(
                        HMenuItem(
                            label = "Settings",
                            iconRes = R.drawable.ic_haven_settings,
                            onClick = { showMenu = false }
                        ),
                        HMenuItem(
                            label = "Delete",
                            iconRes = R.drawable.ic_haven_trash,
                            onClick = { showMenu = false },
                            danger = true,
                            description = "Removes the workspace"
                        )
                    )
                )
            }
            Spacer(modifier = Modifier.height(Spacing.sm))
            HDesignStyleSelector(
                selected = HavenStyle.style,
                colorTheme = ColorTheme.ALPINE_BLUE,
                onSelect = {}
            )
        }

        GallerySection("Terminal chrome") {
            HavenTerminalBar(
                workspaceName = "dev",
                sessions = listOf(
                    HavenSessionDot("t1", "T1", active = true, alive = true),
                    HavenSessionDot("t2", "T2", active = false, alive = true),
                    HavenSessionDot("t3", "T3", active = false, alive = false)
                ),
                onAllSessions = {},
                onKeyboard = {},
                onMore = {}
            )
            Spacer(modifier = Modifier.height(Spacing.sm))
            Row(horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                HavenSessionDotChip(label = "T1", active = true, alive = true, onClick = {})
                HavenSessionDotChip(label = "T2", active = false, alive = false, onClick = {})
            }
            Spacer(modifier = Modifier.height(Spacing.sm))
            HavenTerminalSurface(modifier = Modifier.height(120.dp)) {
                Text("Terminal surface", style = HavenType.mono12, color = HavenTheme.colors.text)
            }
            Spacer(modifier = Modifier.height(Spacing.sm))
            HavenExtraKeys(modifiers = remember { HavenTerminalModifiers() })
            Spacer(modifier = Modifier.height(Spacing.sm))
            HavenWindowControlGroup {
                HavenWindowControl(
                    type = WindowControlType.Minimize,
                    contentDescription = "Minimize",
                    onClick = {}
                )
                HavenWindowControl(
                    type = WindowControlType.Overview,
                    contentDescription = "Overview",
                    onClick = {}
                )
                HavenWindowControl(
                    type = WindowControlType.Close,
                    contentDescription = "Close",
                    onClick = {}
                )
                HavenWindowControl(
                    type = WindowControlType.MaximizeRestore,
                    contentDescription = "Maximize",
                    onClick = {},
                    compact = true
                )
            }
            Spacer(modifier = Modifier.height(Spacing.sm))
            Box(modifier = Modifier.height(320.dp).fillMaxWidth()) {
                HavenSidebar(
                    selected = HavenDestination.WORKSPACES,
                    onSelect = {},
                    workspaces = emptyList(),
                    onOpenWorkspace = {},
                    modifier = Modifier.fillMaxHeight()
                )
            }
        }

        GallerySection("Localized copy (follows the language selector)") {
            Row(horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                HButton(label = stringResource(R.string.common_ok), onClick = {})
                HButton(
                    label = stringResource(R.string.common_retry),
                    onClick = {},
                    variant = HavenButtonVariant.SECONDARY
                )
                HTextButton(
                    label = stringResource(R.string.common_cancel),
                    onClick = {}
                )
                HTextButton(
                    label = stringResource(R.string.common_delete),
                    onClick = {},
                    danger = true
                )
            }
            Spacer(modifier = Modifier.height(Spacing.sm))
            HChipRow {
                HChip(
                    label = stringResource(R.string.whats_new_title),
                    selected = true,
                    onClick = {}
                )
                HPill(text = stringResource(R.string.common_close))
            }
            Spacer(modifier = Modifier.height(Spacing.sm))
            HField(
                value = stringResource(R.string.common_ok),
                onValueChange = {},
                label = stringResource(R.string.whats_new_title),
                supportingText = stringResource(R.string.common_cancel),
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(modifier = Modifier.height(Spacing.sm))
            HVRow(
                label = stringResource(R.string.common_delete),
                value = stringResource(R.string.common_close)
            )
            Spacer(modifier = Modifier.height(Spacing.sm))
            HEmpty(
                title = stringResource(R.string.common_retry),
                description = stringResource(R.string.common_cancel),
                actionLabel = stringResource(R.string.common_ok),
                onAction = {}
            )
            Spacer(modifier = Modifier.height(Spacing.sm))
            HCard(color = h.tint) {
                Text(
                    text = stringResource(R.string.whats_new_title),
                    style = HavenType.titleLg,
                    color = h.text
                )
                Text(
                    text = stringResource(R.string.common_cancel),
                    style = HavenType.desc,
                    color = h.text2
                )
            }
        }

        HFootBrand(versionLine = "Primitive gallery · debug only")
        Spacer(modifier = Modifier.height(Spacing.huge))
    }

    if (showDialog) {
        HDialog(
            title = "Dialog",
            onDismiss = { showDialog = false },
            body = "The style-aware dialog host. Prompt Native draws a 4dp " +
                "hairline box; Haven Evolved keeps the 24dp surface.",
            actions = {
                HTextButton(label = "Cancel", onClick = { showDialog = false })
                HButton(
                    label = "Confirm",
                    onClick = { showDialog = false },
                    size = HavenButtonSize.SMALL
                )
            }
        )
    }

    if (showSheet) {
        HSheet(
            onDismiss = { showSheet = false },
            title = "Bottom sheet",
            subtitle = "Style-aware sheet host"
        ) {
            Text(
                text = "Sheet body content",
                style = HavenType.body,
                color = h1.text
            )
            Spacer(modifier = Modifier.height(Spacing.md))
            HButton(
                label = "Close",
                onClick = { showSheet = false },
                block = true
            )
        }
    }

    if (showTerminalSheet) {
        HavenTerminalSheet(
            sessionLabel = "T1",
            onDismiss = { showTerminalSheet = false },
            fontDp = 13,
            fontRange = 9..24,
            onFontChange = {},
            onCopy = {},
            onPaste = {},
            onNewTerminal = {},
            onCloseSession = {},
            extraRows = listOf(
                HMenuItem(
                    label = "Settings",
                    iconRes = R.drawable.ic_haven_settings,
                    onClick = { showTerminalSheet = false }
                )
            )
        )
    }
}

@Composable
private fun GallerySection(
    title: String,
    content: @Composable ColumnScope.() -> Unit
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        HSectionHeader(title = title)
        Spacer(modifier = Modifier.height(Spacing.sm))
        HCard(content = content)
    }
}
