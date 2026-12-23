package com.fem.linexa.ui.screens.workspace

import com.fem.linexa.ui.components.haven.HFilterChip
import com.fem.linexa.ui.components.haven.HChip
import com.fem.linexa.ui.components.haven.HCheckbox
import com.fem.linexa.ui.components.haven.HField
import com.fem.linexa.ui.components.haven.HSegmented
import com.fem.linexa.ui.components.haven.HSwitch
import com.fem.linexa.ui.components.haven.HTextButton
import androidx.annotation.StringRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.fem.linexa.R
import com.fem.linexa.service.runtime.features.ClipboardAliasKind
import com.fem.linexa.service.runtime.features.DesktopInstallPolicy
import com.fem.linexa.service.runtime.features.DesktopResolution
import com.fem.linexa.service.runtime.features.DesktopScale
import com.fem.linexa.service.runtime.features.DesktopPreset
import com.fem.linexa.service.runtime.features.DesktopTouchMode
import com.fem.linexa.service.runtime.features.GuiBackend
import com.fem.linexa.service.runtime.features.DesktopRunMode
import com.fem.linexa.service.runtime.features.FeatureSettings
import com.fem.linexa.ui.components.haven.HavenButtonSize
import com.fem.linexa.ui.components.haven.HavenButtonVariant
import com.fem.linexa.ui.components.haven.HButton
import com.fem.linexa.ui.components.haven.HSpinner
import com.fem.linexa.ui.screens.desktop.DesktopVncAuthProvisioner
import com.fem.linexa.ui.screens.workspace.DesktopInstallPhase
import com.fem.linexa.ui.theme.Spacing
import com.fem.linexa.ui.theme.haven.HavenTheme
import com.fem.linexa.ui.theme.haven.HavenType

/**
 * The SSH row's settings panel (UI/UX): the guest sshd's listen port.
 *
 * ## Why the field holds its own text
 *
 * The committed value is an `Int` in [FeatureSettings], but a text field cannot
 * be driven from one: the user must be able to clear it to type a new number,
 * and "" is not an `Int`. So the *text* is local (`rememberSaveable`, keyed on
 * the committed port so an external change still reaches it) and every keystroke
 * is classified by the pure [FeatureConfig.editPort]. Only a
 * [FeatureConfig.PortEdit.Valid] is committed — the panel never persists a
 * rejected value and never silently rewrites what the user typed.
 *
 * ## Committing on every valid keystroke
 *
 * Deliberate, and it is why there is no Save button. The port only takes effect
 * when sshd next starts (see `WorkspaceFeatureSupervisor.reconcileSsh`), so an
 * intermediate valid value costs nothing — whereas a Save button in an
 * expandable panel is a button a user leaves unpressed, and the panel collapsing
 * would then discard their edit with no indication. `1024` on the way to `10240`
 * is a real port, briefly stored, and superseded before it is ever used.
 *
 * @param runningPort the port the *live* daemon is actually listening on, when
 *   there is one. Shown as a pending-change notice when it differs from the
 *   committed setting, because at that moment the setting and reality genuinely
 *   disagree and neither the field nor the status line alone can say so.
 */
@Composable
fun SshSettingsPanel(
    settings: FeatureSettings,
    onSettingsChange: (FeatureSettings) -> Unit,
    runningPort: Int?,
    modifier: Modifier = Modifier
) {
    var text by rememberSaveable(settings.sshPort) { mutableStateOf(settings.sshPort.toString()) }
    val edit = remember(text) { FeatureConfig.editPort(text) }
    val errorText = when (edit) {
        is FeatureConfig.PortEdit.Valid -> null
        // Mid-edit, not a mistake — see FeatureConfig.editPort.
        FeatureConfig.PortEdit.Empty -> null
        is FeatureConfig.PortEdit.Invalid -> when (edit.reason) {
            FeatureSettings.PortRejection.NOT_A_NUMBER ->
                stringResource(R.string.feature_settings_ssh_port_error_number)
            FeatureSettings.PortRejection.PRIVILEGED ->
                stringResource(R.string.feature_settings_ssh_port_error_privileged, FeatureSettings.MIN_PORT)
            FeatureSettings.PortRejection.OUT_OF_RANGE ->
                stringResource(R.string.feature_settings_ssh_port_error_range, FeatureSettings.MAX_PORT)
        }
    }

    Column(modifier = modifier.fillMaxWidth()) {
        HField(
            value = text,
            onValueChange = { raw ->
                text = raw
                val next = FeatureConfig.editPort(raw)
                if (next is FeatureConfig.PortEdit.Valid) {
                    onSettingsChange(settings.copy(sshPort = next.port))
                }
            },
            label = stringResource(R.string.feature_settings_ssh_port_label),
            singleLine = true,
            isError = errorText != null,
            keyboardOptions = KeyboardOptions(
                keyboardType = KeyboardType.Number,
                imeAction = ImeAction.Done
            ),
            supportingText = errorText
                ?: stringResource(R.string.feature_settings_ssh_port_help, settings.sshPort),
            modifier = Modifier.fillMaxWidth()
        )

        // The one case where the setting and the guest disagree: a daemon is up
        // on a different port than the one now saved. Stated plainly rather than
        // resolved by restarting sshd underneath the user's open connections.
        if (runningPort != null && runningPort != settings.sshPort) {
            Spacer(modifier = Modifier.height(Spacing.sm))
            Text(
                text = stringResource(R.string.feature_settings_ssh_port_pending, runningPort),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

/**
 * The Clipboard row's settings panel (UI/UX): which guest command names
 * the bridge provides.
 *
 * Rows come from [FeatureConfig.aliasRows], i.e. from
 * `ClipboardBridgeProvisioner.ALIASES` — never from a list written here, so a
 * name the backend cannot install cannot be offered. Each row states what the
 * alias *does*, because the catalog is asymmetric in a way a bare checkbox
 * hides: `xclip` writes unless given `-o`, `xsel` reads unless given `-i`.
 *
 * Unchecking everything is a legitimate end state, not an empty error — the
 * canonical `linexa-clip-copy`/`-paste` shims are always installed and are not
 * listed here, since they are not optional and a checkbox that cannot be
 * unchecked is furniture.
 */
@Composable
fun ClipboardSettingsPanel(
    settings: FeatureSettings,
    onSettingsChange: (FeatureSettings) -> Unit,
    modifier: Modifier = Modifier
) {
    Column(modifier = modifier.fillMaxWidth()) {
        Text(
            text = stringResource(R.string.feature_settings_clipboard_aliases_label),
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurface
        )
        Spacer(modifier = Modifier.height(Spacing.xs))
        Text(
            text = stringResource(R.string.feature_settings_clipboard_aliases_help),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(modifier = Modifier.height(Spacing.sm))

        FeatureConfig.aliasRows(settings).forEach { row ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    // The whole row toggles, so the label is part of the target
                    // rather than a 20dp box next to it.
                    // UI/UX a11y: announce as a Button (not plain "clickable")
                    // so TalkBack reads the alias row as a single actionable control.
                    .clickable(role = Role.Button, onClickLabel = row.name) {
                        onSettingsChange(FeatureConfig.withAlias(settings, row.name, !row.selected))
                    }
                    .padding(vertical = Spacing.xs),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Start
            ) {
                HCheckbox(
                    checked = row.selected,
                    // Handled by the row's clickable; a second handler here
                    // would fire twice on a tap that lands on the box.
                    onCheckedChange = null
                )
                Spacer(modifier = Modifier.width(Spacing.sm))
                Column(modifier = Modifier.fillMaxWidth()) {
                    Text(
                        text = row.name,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = aliasKindText(row.kind),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}

/** What an alias does, in the user's words. */
@Composable
private fun aliasKindText(kind: ClipboardAliasKind): String = when (kind) {
    ClipboardAliasKind.COPY -> stringResource(R.string.feature_settings_clipboard_kind_copy)
    ClipboardAliasKind.PASTE -> stringResource(R.string.feature_settings_clipboard_kind_paste)
    ClipboardAliasKind.DISPATCH_XCLIP -> stringResource(R.string.feature_settings_clipboard_kind_xclip)
    ClipboardAliasKind.DISPATCH_XSEL -> stringResource(R.string.feature_settings_clipboard_kind_xsel)
}

/**
 * The Desktop card's settings panel (Desktop Modes work, 2026-08): which run
 * mode the Desktop screen uses, and that mode's parameters. Web mode's explicit
 * activation switch lives here too; VNC mode continues to derive availability
 * from the RootFS and is not affected by it.
 *
 * Structure mirrors the other panels — every edit commits through
 * [onSettingsChange] the moment it is valid, because all of these values take
 * effect the *next* time the desktop starts ([DesktopViewModel] reads them at
 * start time, exactly like the SSH port at sshd-start time), so an intermediate
 * valid value costs nothing and there is no Save button to leave unpressed.
 *
 * The two modes expose different fields, and only the active mode's fields are
 * shown: a WebView port behind a VNC panel (or vice versa) would be a control
 * the backend does not read *in the state the user is looking at*. Switching
 * the mode chips is itself a committed setting — the mode is what the panel is
 * about, not a view filter.
 *
 * 2026-09-02 (guided desktop installer,): the VNC mode's preset
 * section is also where the guided Debian/Ubuntu + APT installation flow
 * lives. When [onStartInstall] is provided, selecting a preset reveals an
 * explicit "Install …" action that runs the preconditions + real apt quote
 * + confirmation flow ([DesktopInstallUiState]); without it the panel keeps
 * the pre-Phase-3 shape (the flow is additive, never automatic).
 */
@Composable
fun DesktopSettingsPanel(
    settings: FeatureSettings,
    onSettingsChange: (FeatureSettings) -> Unit,
    /**
     * Persisted Web Desktop activation. Rendered only by [WebModeSettings];
     * VNC mode keeps its own capability-driven activation and never sees it.
     */
    webEnabled: Boolean = false,
    onWebEnabledChange: (Boolean) -> Unit = {},
    modifier: Modifier = Modifier,
    installState: DesktopInstallUiState? = null,
    onStartInstall: (DesktopPreset) -> Unit = {},
    onConfirmInstall: () -> Unit = {},
    onCancelInstall: () -> Unit = {},
    onDismissInstall: () -> Unit = {}
) {
    Column(modifier = modifier.fillMaxWidth()) {
        DesktopFieldLabel(R.string.feature_settings_desktop_mode_label)
        Spacer(modifier = Modifier.height(6.dp))
        HSegmented(
            options = listOf(
                stringResource(R.string.feature_settings_desktop_mode_vnc),
                stringResource(R.string.feature_settings_desktop_mode_webview)
            ),
            selected = DesktopRunMode.entries.indexOf(settings.desktopMode).coerceAtLeast(0),
            onSelect = { index ->
                DesktopRunMode.entries.getOrNull(index)?.let { mode ->
                    onSettingsChange(settings.copy(desktopMode = mode))
                }
            }
        )
        Spacer(modifier = Modifier.height(Spacing.md))

        when (settings.desktopMode) {
            DesktopRunMode.VNC -> VncModeSettings(
                settings = settings,
                onSettingsChange = onSettingsChange,
                installState = installState,
                onStartInstall = onStartInstall,
                onConfirmInstall = onConfirmInstall,
                onCancelInstall = onCancelInstall,
                onDismissInstall = onDismissInstall
            )
            DesktopRunMode.WEBVIEW -> WebModeSettings(
                settings = settings,
                onSettingsChange = onSettingsChange,
                webEnabled = webEnabled,
                onWebEnabledChange = onWebEnabledChange
            )
        }
    }
}

/**
 * A quiet label above a Desktop control, matching the Features concept:
 * `.dsk label{color:var(--t2);font-size:12.5px;margin:12px 0 6px}`. The
 * concept's 12.5px is smaller than the app's 15sp body, which is what gives the
 * card its compact, control-dense rhythm.
 */
@Composable
private fun DesktopFieldLabel(@StringRes labelRes: Int) {
    Text(
        text = stringResource(labelRes),
        style = HavenType.desc.copy(
            fontSize = 12.5.sp,
            fontWeight = FontWeight.Medium
        ),
        color = HavenTheme.colors.text2
    )
}

/** The concept's hint paragraph: `.hint{color:var(--mu);font-size:12px}`. */
@Composable
private fun DesktopHint(@StringRes textRes: Int) {
    Text(
        text = stringResource(textRes),
        style = HavenType.small,
        color = HavenTheme.colors.muted
    )
}

/**
 * 2026-09-02 (guided desktop installer,): the guided
 * Debian/Ubuntu + APT desktop installation flow, inside the Features
 * screen's explicit opt-in surface.
 *
 * Reuses the install screen's shared progress language (spinner + phase
 * label + big rail + "Now processing" mono block) so the three progress
 * surfaces — RootFS install, export, desktop install — read identically.
 * Every value is real: the quote comes from `apt-get -s`, package names
 * from dpkg output, and phases from deterministic markers.
 */
@Composable
private fun DesktopInstallSection(
    selectedPreset: DesktopPreset,
    state: DesktopInstallUiState?,
    onStartInstall: (DesktopPreset) -> Unit,
    onConfirmInstall: () -> Unit,
    onCancelInstall: () -> Unit,
    onDismissInstall: () -> Unit
) {
    when (val s = state) {
        null, DesktopInstallUiState.Idle -> {
            // Entry point — only for a real preset (NONE has nothing to install).
            if (selectedPreset == DesktopPreset.NONE) return
            HButton(
                label = stringResource(R.string.desktop_install_check, selectedPreset.displayName),
                onClick = { onStartInstall(selectedPreset) },
                variant = HavenButtonVariant.SECONDARY,
                size = HavenButtonSize.SMALL
            )
        }

        is DesktopInstallUiState.Preparing -> {
            Row(verticalAlignment = Alignment.CenterVertically) {
                HSpinner(small = true)
                Spacer(modifier = Modifier.width(Spacing.sm))
                Text(
                    text = stringResource(R.string.desktop_install_checking, s.preset.displayName),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        is DesktopInstallUiState.Quote -> {
            DesktopInstallQuoteCard(s, onCancelInstall, onConfirmInstall, onDismissInstall)
        }

        is DesktopInstallUiState.Installing -> {
            DesktopInstallProgressCard(s, onCancelInstall)
        }

        is DesktopInstallUiState.Completed -> {
            Column {
                Text(
                    text = stringResource(R.string.desktop_install_complete, s.preset.displayName),
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = stringResource(
                        R.string.desktop_install_complete_body,
                        s.sessionPath ?: s.preset.displayName
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(Spacing.sm))
                HButton(
                    label = stringResource(R.string.common_done),
                    onClick = onDismissInstall,
                    variant = HavenButtonVariant.SECONDARY,
                    size = HavenButtonSize.SMALL
                )
            }
        }

        is DesktopInstallUiState.Failed -> {
            Column {
                Text(
                    text = stringResource(R.string.desktop_install_failed),
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.error
                )
                // The verify-failure case gets its own localized message;
                // every other failure shows the real captured output tail.
                Text(
                    text = s.verifyFailedPresetName?.let {
                        stringResource(R.string.desktop_install_verify_failed, it)
                    } ?: s.reason,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(Spacing.sm))
                HButton(
                    label = stringResource(R.string.common_close),
                    onClick = onDismissInstall,
                    variant = HavenButtonVariant.SECONDARY,
                    size = HavenButtonSize.SMALL
                )
            }
        }
    }
}

/** The confirmation card: real facts, then the explicit confirm action. */
@Composable
private fun DesktopInstallQuoteCard(
    quote: DesktopInstallUiState.Quote,
    onCancelInstall: () -> Unit,
    onConfirmInstall: () -> Unit,
    onDismissInstall: () -> Unit
) {
    val prereqs = quote.prerequisites
    Column {
        Text(
            text = stringResource(R.string.desktop_install_quote_title, quote.preset.displayName),
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurface
        )
        if (quote.alreadyInstalled) {
            // Phase-3 idempotency: installed and ready — no reinstall offered.
            Text(
                text = stringResource(
                    R.string.desktop_install_already,
                    prereqs.sessionPath ?: quote.preset.displayName
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(modifier = Modifier.height(Spacing.sm))
            HButton(
                label = stringResource(R.string.common_done),
                onClick = onDismissInstall,
                variant = HavenButtonVariant.SECONDARY,
                size = HavenButtonSize.SMALL
            )
            return
        }

        // The facts, each labeled as what it is (estimate vs measured).
        QuoteRow(stringResource(R.string.desktop_install_quote_download), quote.downloadBytes)
        QuoteRow(stringResource(R.string.desktop_install_quote_installed), quote.installedBytes)
        QuoteRow(
            stringResource(R.string.desktop_install_quote_free),
            prereqs.freeBytes.takeIf { it > 0 }
        )
        quote.newPackages?.let { count ->
            Text(
                text = stringResource(R.string.desktop_install_quote_packages, count),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        if (quote.downloadBytes == null && quote.installedBytes == null) {
            Text(
                text = stringResource(R.string.desktop_install_quote_unknown),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        when (quote.blockReason) {
            DesktopInstallPolicy.BlockReason.NO_SESSION ->
                Text(
                    text = stringResource(R.string.desktop_install_block_no_session),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error
                )
            DesktopInstallPolicy.BlockReason.NOT_APT_DISTRO ->
                Text(
                    text = stringResource(R.string.desktop_install_block_distro),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error
                )
            DesktopInstallPolicy.BlockReason.NO_APT ->
                Text(
                    text = stringResource(R.string.desktop_install_block_no_apt),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error
                )
            DesktopInstallPolicy.BlockReason.NO_ROOTFS ->
                Text(
                    text = stringResource(R.string.desktop_install_block_no_rootfs),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error
                )
            DesktopInstallPolicy.BlockReason.NO_PRESET ->
                Text(
                    text = stringResource(R.string.desktop_install_block_no_preset),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error
                )
            DesktopInstallPolicy.BlockReason.INSUFFICIENT_STORAGE ->
                Text(
                    text = stringResource(R.string.desktop_install_block_storage),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error
                )
            null -> Unit
        }

        Spacer(modifier = Modifier.height(Spacing.sm))
        Row(horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
            HButton(
                label = stringResource(R.string.common_cancel),
                onClick = onCancelInstall,
                variant = HavenButtonVariant.GHOST,
                size = HavenButtonSize.SMALL
            )
            if (quote.blockReason == null) {
                HButton(
                    label = stringResource(R.string.desktop_install_confirm, quote.preset.displayName),
                    onClick = onConfirmInstall,
                    variant = HavenButtonVariant.PRIMARY,
                    size = HavenButtonSize.SMALL
                )
            }
        }
    }
}

/** One labeled size row — real bytes or an explicit em dash. */
@Composable
private fun QuoteRow(label: String, bytes: Long?) {
    Row(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f)
        )
        Text(
            text = bytes?.let { com.fem.linexa.core.format.FileSizeFormatter.format(it) } ?: "—",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurface
        )
    }
}

/**
 * The live progress card — the shared idiom (spinner + phase + big rail +
 * "Now processing" mono block). The rail is indeterminate: apt prints no
 * parseable percentage, and a fabricated one is forbidden.
 */
@Composable
private fun DesktopInstallProgressCard(
    installing: DesktopInstallUiState.Installing,
    onCancelInstall: () -> Unit
) {
    Column {
        Row(verticalAlignment = Alignment.CenterVertically) {
            HSpinner(small = true)
            Spacer(modifier = Modifier.width(Spacing.sm))
            Text(
                text = when (installing.phase) {
                    DesktopInstallPhase.UPDATING_INDEX ->
                        stringResource(R.string.desktop_install_phase_updating)
                    DesktopInstallPhase.DOWNLOADING ->
                        stringResource(R.string.desktop_install_phase_downloading)
                    DesktopInstallPhase.INSTALLING ->
                        stringResource(R.string.desktop_install_phase_installing)
                },
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f)
            )
        }
        com.fem.linexa.ui.components.haven.HProgress(
            fraction = null,
            big = true,
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = Spacing.sm)
        )
        if (installing.currentPackage != null) {
            com.fem.linexa.ui.components.haven.HMonoBlock(
                text = stringResource(R.string.install_processing_label) + " " + installing.currentPackage.orEmpty(),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = Spacing.sm),
                maxLines = 1,
                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
            )
        }
        Spacer(modifier = Modifier.height(Spacing.sm))
        HButton(
            label = stringResource(R.string.desktop_install_cancel),
            onClick = onCancelInstall,
            variant = HavenButtonVariant.GHOST,
            size = HavenButtonSize.SMALL
        )
    }
}

@Composable
private fun desktopBackendLabel(backend: GuiBackend): String = when (backend) {
    GuiBackend.X11 -> stringResource(R.string.feature_settings_desktop_backend_x11)
    GuiBackend.VNC -> stringResource(R.string.feature_settings_desktop_backend_vnc)
}

@Composable
private fun desktopPresetLabel(preset: DesktopPreset): String = when (preset) {
    DesktopPreset.NONE -> stringResource(R.string.feature_settings_desktop_preset_none)
    DesktopPreset.XFCE -> stringResource(R.string.feature_settings_desktop_preset_xfce)
    DesktopPreset.LXQT -> stringResource(R.string.feature_settings_desktop_preset_lxqt)
    DesktopPreset.OPENBOX -> stringResource(R.string.feature_settings_desktop_preset_openbox)
}

@Composable
private fun VncModeSettings(
    settings: FeatureSettings,
    onSettingsChange: (FeatureSettings) -> Unit,
    installState: DesktopInstallUiState?,
    onStartInstall: (DesktopPreset) -> Unit,
    onConfirmInstall: () -> Unit,
    onCancelInstall: () -> Unit,
    onDismissInstall: () -> Unit
) {
    val h = HavenTheme.colors

    DesktopFieldLabel(R.string.feature_settings_desktop_resolution_label)
    Spacer(modifier = Modifier.height(6.dp))
    // The concept scrolls the chip row horizontally rather than wrapping it:
    // four resolution labels do not fit on a narrow phone once the card's own
    // padding is taken out, and a clipped "1080p" would be a dead control.
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(Spacing.sm)
    ) {
        DesktopResolution.entries.forEach { preset ->
            HChip(
                selected = settings.desktopResolution == preset,
                onClick = { onSettingsChange(settings.copy(desktopResolution = preset)) },
                label = desktopResolutionLabel(preset)
            )
        }
    }
    Spacer(modifier = Modifier.height(Spacing.md))

    // Smooth mode: percentage scale applied uniformly to the chosen geometry,
    // preserving its aspect ratio. 100% keeps the framebuffer 1:1 (the default);
    // 75%/67% trade sharpness for fewer wire pixels and less client work.
    DesktopFieldLabel(R.string.feature_settings_desktop_scale_label)
    Spacer(modifier = Modifier.height(6.dp))
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(Spacing.sm)
    ) {
        DesktopScale.entries.forEach { scale ->
            HChip(
                selected = settings.desktopScale == scale,
                onClick = { onSettingsChange(settings.copy(desktopScale = scale)) },
                label = desktopScaleLabel(scale)
            )
        }
    }
    Spacer(modifier = Modifier.height(6.dp))
    DesktopHint(R.string.feature_settings_desktop_scale_help)
    Spacer(modifier = Modifier.height(Spacing.md))

    // Desktop Touch work (2026-08): how touches map onto the remote pointer.
    // Live-applied by the viewer (no desktop restart needed), which is why the
    // help text says so — the only desktop setting that does not wait for the
    // next start.
    DesktopFieldLabel(R.string.feature_settings_desktop_touch_label)
    Spacer(modifier = Modifier.height(6.dp))
    HSegmented(
        options = listOf(
            stringResource(R.string.feature_settings_desktop_touch_relative),
            stringResource(R.string.feature_settings_desktop_touch_direct)
        ),
        selected = DesktopTouchMode.entries.indexOf(settings.desktopTouchMode).coerceAtLeast(0),
        onSelect = { index ->
            DesktopTouchMode.entries.getOrNull(index)?.let { mode ->
                onSettingsChange(settings.copy(desktopTouchMode = mode))
            }
        }
    )
    Spacer(modifier = Modifier.height(6.dp))
    DesktopHint(
        if (settings.desktopTouchMode == DesktopTouchMode.RELATIVE) {
            R.string.feature_settings_desktop_touch_relative_help
        } else {
            R.string.feature_settings_desktop_touch_direct_help
        }
    )
    Spacer(modifier = Modifier.height(Spacing.md))

    // The concept shows only the three primary controls. The real panel also
    // owns VNC security, backend/preset selection and the guided installer;
    // keeping those behind a disclosure preserves the screenshot's shape
    // without removing any wired setting.
    var advanced by rememberSaveable { mutableStateOf(false) }
    HButton(
        label = stringResource(
            if (advanced) R.string.feature_settings_collapse else R.string.feature_settings_more
        ),
        onClick = { advanced = !advanced },
        variant = HavenButtonVariant.GHOST,
        size = HavenButtonSize.SMALL,
        block = true
    )
    if (advanced) {
        Spacer(modifier = Modifier.height(Spacing.md))

        // The ZRLE opt-in: a deliberate default (off) with the
        // escape hatch stated in the help text, because "compression on loopback"
        // *looks* like an improvement and is not one — see buildSetEncodingsMessage.
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(role = Role.Switch) {
                    onSettingsChange(settings.copy(desktopVncPreferZrle = !settings.desktopVncPreferZrle))
                }
                .padding(vertical = Spacing.xs),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.feature_settings_desktop_zrle_label),
                    style = HavenType.body.copy(fontWeight = FontWeight.Medium),
                    color = h.text
                )
                Text(
                    text = stringResource(R.string.feature_settings_desktop_zrle_help),
                    style = HavenType.desc,
                    color = h.text2
                )
            }
            HSwitch(
                checked = settings.desktopVncPreferZrle,
                onCheckedChange = { onSettingsChange(settings.copy(desktopVncPreferZrle = it)) }
            )
        }
        Spacer(modifier = Modifier.height(Spacing.sm))

        // Smooth mode's 16-bit option: trades slight colour accuracy for half
        // the wire bytes and half the bitmap memory (VncClient/VncSurfaceView).
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(role = Role.Switch) {
                    onSettingsChange(settings.copy(desktopVncRgb565 = !settings.desktopVncRgb565))
                }
                .padding(vertical = Spacing.xs),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.feature_settings_desktop_rgb565_label),
                    style = HavenType.body.copy(fontWeight = FontWeight.Medium),
                    color = h.text
                )
                Text(
                    text = stringResource(R.string.feature_settings_desktop_rgb565_help),
                    style = HavenType.desc,
                    color = h.text2
                )
            }
            HSwitch(
                checked = settings.desktopVncRgb565,
                onCheckedChange = { onSettingsChange(settings.copy(desktopVncRgb565 = it)) }
            )
        }
        Spacer(modifier = Modifier.height(Spacing.sm))

        HField(
            value = settings.desktopVncPassword,
            // P11: any edit replaces the unreadable stored password, so it also clears the flag.
            onValueChange = { raw ->
                onSettingsChange(settings.copy(desktopVncPassword = raw, desktopVncPasswordUnreadable = false))
            },
            label = stringResource(R.string.feature_settings_desktop_password_label),
            singleLine = true,
            isError = settings.desktopVncPasswordUnreadable,
            supportingText = stringResource(
                if (settings.desktopVncPasswordUnreadable) {
                    R.string.feature_settings_desktop_password_unreadable
                } else {
                    R.string.feature_settings_desktop_password_help
                }
            ),
            modifier = Modifier.fillMaxWidth()
        )
        HTextButton(
            label = stringResource(R.string.feature_settings_desktop_password_generate),
            onClick = {
                onSettingsChange(
                    settings.copy(
                        desktopVncPassword = DesktopVncAuthProvisioner.generatePassword(),
                        desktopVncPasswordUnreadable = false
                    )
                )
            }
        )

        // Finding 007: no-password starts are fail-closed unless this explicit
        // consent is on. The help text says exactly what the risk is — loopback is
        // not an app boundary on Android — instead of presenting it as a neutral
        // toggle.
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(role = Role.Switch) {
                    onSettingsChange(
                        settings.copy(
                            desktopVncAllowUnauthenticated = !settings.desktopVncAllowUnauthenticated
                        )
                    )
                }
                .padding(vertical = Spacing.xs),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.feature_settings_desktop_allow_unauth_label),
                    style = HavenType.body.copy(fontWeight = FontWeight.Medium),
                    color = h.text
                )
                Text(
                    text = stringResource(R.string.feature_settings_desktop_allow_unauth_help),
                    style = HavenType.desc,
                    color = h.text2
                )
            }
            HSwitch(
                checked = settings.desktopVncAllowUnauthenticated,
                onCheckedChange = {
                    onSettingsChange(settings.copy(desktopVncAllowUnauthenticated = it))
                }
            )
        }
        Spacer(modifier = Modifier.height(Spacing.md))

        // Desktop Backends + Desktop Provisioning: only shown for
        // the VNC run mode — the WebView mode has neither an X backend nor a
        // desktop session. Every option here has a real consumer in
        // DesktopViewModel (backend dispatch, preset install); the panel
        // never exposes an unwired knob.
        DesktopFieldLabel(R.string.feature_settings_desktop_backend_label)
        Spacer(modifier = Modifier.height(Spacing.sm))
        Row(horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
            GuiBackend.entries.forEach { backend ->
                HFilterChip(
                    selected = settings.desktopBackend == backend,
                    onClick = { onSettingsChange(settings.copy(desktopBackend = backend)) },
                    label = desktopBackendLabel(backend)
                )
            }
        }
        Text(
            text = stringResource(R.string.feature_settings_desktop_backend_help),
            style = HavenType.desc,
            color = h.text2
        )
        Spacer(modifier = Modifier.height(Spacing.md))

        DesktopFieldLabel(R.string.feature_settings_desktop_preset_label)
        Spacer(modifier = Modifier.height(Spacing.sm))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(Spacing.xs)
        ) {
            DesktopPreset.entries.forEach { preset ->
                HFilterChip(
                    selected = settings.desktopPreset == preset,
                    onClick = { onSettingsChange(settings.copy(desktopPreset = preset)) },
                    label = desktopPresetLabel(preset)
                )
            }
        }
        Text(
            text = stringResource(R.string.feature_settings_desktop_preset_help),
            style = HavenType.desc,
            color = h.text2
        )

        // 2026-09-02 (guided desktop installer,): the explicit
        // opt-in flow. Reachable only for an installable preset; nothing
        // here runs without the user's tap and confirmation.
        if (settings.desktopPreset != DesktopPreset.NONE || installState != null) {
            Spacer(modifier = Modifier.height(Spacing.sm))
            DesktopInstallSection(
                selectedPreset = settings.desktopPreset,
                state = installState,
                onStartInstall = onStartInstall,
                onConfirmInstall = onConfirmInstall,
                onCancelInstall = onCancelInstall,
                onDismissInstall = onDismissInstall
            )
        }
    }
}

/**
 * Web mode's only activation surface. The switch writes the canonical
 * `desktop` toggle through [onWebEnabledChange] (→ `WorkspaceDetailViewModel`);
 * it is not a [FeatureSettings] field, so changing run mode never implicitly
 * enables Web Desktop. VNC's activation and its RootFS probe live elsewhere.
 */
@Composable
private fun WebModeSettings(
    settings: FeatureSettings,
    onSettingsChange: (FeatureSettings) -> Unit,
    webEnabled: Boolean,
    onWebEnabledChange: (Boolean) -> Unit
) {
    val h = HavenTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(role = Role.Switch) { onWebEnabledChange(!webEnabled) }
            .padding(vertical = Spacing.xs),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = stringResource(R.string.feature_settings_desktop_web_enable_label),
                style = HavenType.body.copy(fontWeight = FontWeight.Medium),
                color = h.text
            )
            Text(
                text = stringResource(R.string.feature_settings_desktop_web_enable_help),
                style = HavenType.desc,
                color = h.text2
            )
        }
        HSwitch(
            checked = webEnabled,
            onCheckedChange = onWebEnabledChange
        )
    }
    Spacer(modifier = Modifier.height(Spacing.sm))

    var portText by rememberSaveable(settings.desktopWebPort) {
        mutableStateOf(settings.desktopWebPort.toString())
    }
    val portEdit = remember(portText) { FeatureConfig.editPort(portText) }
    HField(
        value = portText,
        onValueChange = { raw ->
            portText = raw
            val next = FeatureConfig.editPort(raw)
            if (next is FeatureConfig.PortEdit.Valid) {
                onSettingsChange(settings.copy(desktopWebPort = next.port))
            }
        },
        label = stringResource(R.string.feature_settings_desktop_web_port_label),
        singleLine = true,
        keyboardOptions = KeyboardOptions(
            keyboardType = KeyboardType.Number,
            imeAction = ImeAction.Done
        ),
        supportingText = when (portEdit) {
            is FeatureConfig.PortEdit.Valid ->
                stringResource(
                    R.string.feature_settings_desktop_web_port_help,
                    FeatureSettings.DEFAULT_WEB_PORT
                )
            FeatureConfig.PortEdit.Empty ->
                stringResource(
                    R.string.feature_settings_desktop_web_port_help,
                    FeatureSettings.DEFAULT_WEB_PORT
                )
            is FeatureConfig.PortEdit.Invalid -> stringResource(
                R.string.feature_settings_desktop_web_port_error,
                FeatureSettings.MIN_PORT, FeatureSettings.MAX_PORT
            )
        },
        modifier = Modifier.fillMaxWidth()
    )
    Spacer(modifier = Modifier.height(Spacing.sm))

    HField(
        value = settings.desktopWebCommand,
        onValueChange = { raw -> onSettingsChange(settings.copy(desktopWebCommand = raw)) },
        label = stringResource(R.string.feature_settings_desktop_web_command_label),
        singleLine = true,
        supportingText = stringResource(R.string.feature_settings_desktop_web_command_help),
        modifier = Modifier.fillMaxWidth()
    )
}

@Composable
private fun desktopResolutionLabel(preset: DesktopResolution): String = when (preset) {
    DesktopResolution.AUTO -> stringResource(R.string.feature_settings_desktop_resolution_auto)
    DesktopResolution.P720 -> stringResource(R.string.feature_settings_desktop_resolution_720p)
    DesktopResolution.P900 -> stringResource(R.string.feature_settings_desktop_resolution_900p)
    DesktopResolution.P1080 -> stringResource(R.string.feature_settings_desktop_resolution_1080p)
}

@Composable
private fun desktopScaleLabel(scale: DesktopScale): String = when (scale) {
    DesktopScale.P100 -> stringResource(R.string.feature_settings_desktop_scale_100)
    DesktopScale.P75 -> stringResource(R.string.feature_settings_desktop_scale_75)
    DesktopScale.P67 -> stringResource(R.string.feature_settings_desktop_scale_67)
}
