package com.fem.linexa.ui.screens.workspace

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.fem.linexa.R
import com.fem.linexa.domain.launcher.AppRunSettingsDraft
import com.fem.linexa.domain.launcher.AppRunSettingsRules
import com.fem.linexa.domain.launcher.CwdProblem
import com.fem.linexa.domain.launcher.EnvNameProblem
import com.fem.linexa.domain.launcher.EnvValueProblem
import com.fem.linexa.domain.launcher.LauncherApp
import com.fem.linexa.ui.components.haven.HButton
import com.fem.linexa.ui.components.haven.HCard
import com.fem.linexa.ui.components.haven.HDialog
import com.fem.linexa.ui.components.haven.HField
import com.fem.linexa.ui.components.haven.HIconGhost
import com.fem.linexa.ui.components.haven.HToggle
import com.fem.linexa.ui.components.haven.HavenButtonSize
import com.fem.linexa.ui.components.haven.HavenButtonVariant
import com.fem.linexa.ui.components.haven.RestoreFocusAfterDialog
import com.fem.linexa.ui.theme.haven.HavenTheme
import com.fem.linexa.ui.theme.haven.HavenType
import kotlinx.coroutines.launch

/**
 * the per-app run settings editor.
 *
 * The form edits the non-secret half of [com.fem.linexa.domain.launcher.AppLaunchProfile]:
 * the working folder, the argument list (one argument per line, never a shell
 * string), the variable names, the emulated-root toggle and the fixed terminal
 * mode. Variable VALUES are written once and then never read back into this
 * composable: the list shows a stored name with "Stored securely", and an
 * unreadable ciphertext is shown by name so the user can leave it untouched.
 *
 * Validation is shared with the ViewModel ([AppRunSettingsRules]); the errors
 * here are the localized surface of the same rules. No action in this card
 * claims a sandbox: the folder is a cwd suggestion inside PRoot's confined
 * guest, and "run as root" is PRoot's emulated root, not Android root.
 */
@Composable
fun AppRunSettingsCard(
    app: LauncherApp,
    viewModel: AppLauncherViewModel,
    modifier: Modifier = Modifier
) {
    val h = HavenTheme.colors
    val scope = rememberCoroutineScope()

    var loaded by remember(app.id) { mutableStateOf(false) }
    var cwd by remember(app.id) { mutableStateOf("") }
    var argsText by remember(app.id) { mutableStateOf("") }
    var asRoot by remember(app.id) { mutableStateOf(false) }
    var storedNames by remember(app.id) { mutableStateOf<List<String>>(emptyList()) }
    var unreadableNames by remember(app.id) { mutableStateOf<Set<String>>(emptySet()) }
    var newEnv by remember(app.id) { mutableStateOf<Map<String, String>>(emptyMap()) }
    var removedNames by remember(app.id) { mutableStateOf<Set<String>>(emptySet()) }
    var envName by remember(app.id) { mutableStateOf("") }
    var envValue by remember(app.id) { mutableStateOf("") }
    var showEnvErrors by remember(app.id) { mutableStateOf(false) }
    var saving by remember(app.id) { mutableStateOf(false) }
    var confirmReset by remember(app.id) { mutableStateOf(false) }
    var noticeRes by remember(app.id) { mutableStateOf<Int?>(null) }
    var noticeIsError by remember(app.id) { mutableStateOf(false) }
    // focus returns to the Reset control after the dialog is dismissed.
    val resetFocus = remember { FocusRequester() }
    var restoreResetFocus by remember { mutableStateOf(false) }
    RestoreFocusAfterDialog(
        focus = resetFocus,
        restore = restoreResetFocus,
        onRestored = { restoreResetFocus = false }
    )

    LaunchedEffect(app.id, viewModel) {
        val stored = viewModel.readRunSettings(app)
        if (!loaded) {
            cwd = stored.cwd
            argsText = stored.argsText
            asRoot = stored.asRoot
            storedNames = stored.envNames
            unreadableNames = stored.unreadableEnvNames
            loaded = true
        }
    }

    val visibleStored = storedNames.filterNot { it in removedNames }
    val existingNames = (visibleStored + newEnv.keys).toSet()
    val nameProblem = if (showEnvErrors || envName.isNotEmpty()) {
        AppRunSettingsRules.envNameProblem(envName, existingNames)
    } else {
        null
    }
    val valueProblem = if (showEnvErrors || envValue.isNotEmpty()) {
        AppRunSettingsRules.envValueProblem(envValue)
    } else {
        null
    }
    val cwdProblem = cwd.trim()
        .takeIf { it.isNotEmpty() }
        ?.let { AppRunSettingsRules.cwdProblem(it) }
    val argsInvalid = AppRunSettingsRules.argsProblem(argsText)
    val canSave = loaded && !saving && cwdProblem == null && !argsInvalid

    fun addVariable() {
        showEnvErrors = true
        val problem = AppRunSettingsRules.envNameProblem(envName, existingNames)
        val value = AppRunSettingsRules.envValueProblem(envValue)
        if (problem != null || value != null) return
        newEnv = newEnv + (envName to envValue)
        envName = ""
        envValue = ""
        showEnvErrors = false
        noticeRes = null
    }

    HCard(modifier = modifier, tight = true) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(18.dp)
        ) {
            Text(
                text = stringResource(R.string.app_detail_run_settings),
                style = HavenType.title,
                color = h.text,
                modifier = Modifier.semantics { heading() }
            )
            Text(
                text = stringResource(R.string.app_detail_run_settings_subtitle),
                style = HavenType.small,
                color = h.text2,
                modifier = Modifier.padding(top = 6.dp)
            )

            if (!loaded) {
                Text(
                    text = stringResource(R.string.app_detail_run_loading),
                    style = HavenType.small,
                    color = h.muted,
                    modifier = Modifier.padding(top = 14.dp)
                )
                return@Column
            }

            // Working folder. An empty field means "the catalog command's own
            // cwd", so no attribute is written; the suggestion is a
            // convenience, not a silent default.
            HField(
                value = cwd,
                onValueChange = {
                    cwd = it
                    noticeRes = null
                },
                modifier = Modifier.padding(top = 14.dp),
                label = stringResource(R.string.app_detail_run_cwd),
                placeholder = viewModel.suggestedRunDirectory(app),
                mono = true,
                isError = cwdProblem != null,
                supportingText = when {
                    cwdProblem != null -> stringResource(cwdProblemText(cwdProblem))
                    cwd.isBlank() -> stringResource(
                        R.string.app_detail_run_cwd_suggest,
                        viewModel.suggestedRunDirectory(app)
                    )
                    else -> stringResource(R.string.app_detail_run_cwd_hint)
                }
            )

            // Arguments: one line = one argv element. Never re-parsed by a
            // shell; quoting inside the line is literal data.
            HField(
                value = argsText,
                onValueChange = {
                    argsText = it
                    noticeRes = null
                },
                modifier = Modifier.padding(top = 12.dp),
                label = stringResource(R.string.app_detail_run_args),
                placeholder = "--flag",
                mono = true,
                singleLine = false,
                height = 108.dp,
                isError = argsInvalid,
                supportingText = if (argsInvalid) {
                    stringResource(R.string.app_detail_run_args_invalid)
                } else {
                    stringResource(R.string.app_detail_run_args_hint)
                }
            )

            Text(
                text = stringResource(R.string.app_detail_run_env),
                style = HavenType.rowTitle,
                color = h.text,
                modifier = Modifier.padding(top = 18.dp)
            )
            if (visibleStored.isEmpty() && newEnv.isEmpty()) {
                Text(
                    text = stringResource(R.string.app_detail_run_env_empty),
                    style = HavenType.small,
                    color = h.muted,
                    modifier = Modifier.padding(top = 4.dp)
                )
            }
            for (name in visibleStored) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(text = name, style = HavenType.mono12, color = h.text)
                        Text(
                            text = if (name in unreadableNames) {
                                stringResource(R.string.app_detail_run_env_unreadable)
                            } else {
                                stringResource(R.string.app_detail_run_env_stored)
                            },
                            style = HavenType.small,
                            color = if (name in unreadableNames) h.red else h.text2
                        )
                    }
                    HIconGhost(
                        iconRes = R.drawable.ic_haven_close,
                        contentDescription = stringResource(
                            R.string.app_detail_run_env_remove_named,
                            name
                        ),
                        onClick = {
                            removedNames = removedNames + name
                            noticeRes = null
                        },
                        small = true,
                        tint = h.muted
                    )
                }
            }
            for (name in newEnv.keys) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(text = name, style = HavenType.mono12, color = h.text)
                        Text(
                            text = stringResource(R.string.app_detail_run_env_pending),
                            style = HavenType.small,
                            color = h.text2
                        )
                    }
                    HIconGhost(
                        iconRes = R.drawable.ic_haven_close,
                        contentDescription = stringResource(
                            R.string.app_detail_run_env_remove_named,
                            name
                        ),
                        onClick = { newEnv = newEnv - name },
                        small = true,
                        tint = h.muted
                    )
                }
            }

            HField(
                value = envName,
                onValueChange = {
                    envName = it
                    noticeRes = null
                },
                modifier = Modifier.padding(top = 12.dp),
                label = stringResource(R.string.app_detail_run_env_name),
                placeholder = "API_TOKEN",
                mono = true,
                isError = nameProblem != null,
                supportingText = nameProblem?.let { stringResource(envNameProblemText(it)) }
            )
            HField(
                value = envValue,
                onValueChange = {
                    envValue = it
                    noticeRes = null
                },
                modifier = Modifier.padding(top = 8.dp),
                label = stringResource(R.string.app_detail_run_env_value),
                placeholder = stringResource(R.string.app_detail_run_env_value_hint),
                mono = true,
                isError = valueProblem != null,
                supportingText = when (valueProblem) {
                    EnvValueProblem.EMPTY -> stringResource(R.string.app_detail_run_env_value_required)
                    EnvValueProblem.CONTROL_CHARACTER ->
                        stringResource(R.string.app_detail_run_env_value_invalid)
                    null -> stringResource(R.string.app_detail_run_env_value_note)
                }
            )
            HButton(
                label = stringResource(R.string.app_detail_run_env_add),
                onClick = { addVariable() },
                variant = HavenButtonVariant.SECONDARY,
                enabled = !saving,
                modifier = Modifier.padding(top = 10.dp)
            )

            // Emulated root. The note is mandatory: this is PRoot's uid 0
            // inside the guest, not an Android privilege escalation.
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 18.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.app_detail_run_root),
                        style = HavenType.rowTitle,
                        color = h.text
                    )
                    Text(
                        text = stringResource(R.string.app_detail_run_root_note),
                        style = HavenType.small,
                        color = h.text2
                    )
                }
                HToggle(
                    checked = asRoot,
                    onCheckedChange = {
                        asRoot = it
                        noticeRes = null
                    },
                    enabled = !saving
                )
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 14.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.app_detail_run_mode),
                        style = HavenType.rowTitle,
                        color = h.text
                    )
                    Text(
                        text = stringResource(R.string.app_detail_run_mode_note),
                        style = HavenType.small,
                        color = h.text2
                    )
                }
                Text(
                    text = stringResource(R.string.app_detail_run_mode_terminal),
                    style = HavenType.mono12,
                    color = h.text2
                )
            }

            noticeRes?.let { res ->
                Text(
                    text = stringResource(res),
                    style = HavenType.small,
                    color = if (noticeIsError) h.red else h.primary,
                    modifier = Modifier
                        .padding(top = 12.dp)
                        // save/reset outcomes are announced politely.
                        .semantics { liveRegion = LiveRegionMode.Polite }
                )
            }

            HButton(
                label = stringResource(R.string.common_save),
                onClick = {
                    saving = true
                    noticeRes = null
                    scope.launch {
                        val outcome = viewModel.saveRunSettings(
                            app = app,
                            draft = AppRunSettingsDraft(
                                cwd = cwd,
                                argsText = argsText,
                                asRoot = asRoot,
                                envWrites = newEnv,
                                envRemovals = removedNames
                            )
                        )
                        saving = false
                        when (outcome) {
                            RunSettingsOutcome.SAVED -> {
                                storedNames = (visibleStored + newEnv.keys)
                                    .distinct()
                                    .sorted()
                                unreadableNames = unreadableNames - removedNames
                                removedNames = emptySet()
                                newEnv = emptyMap()
                                envName = ""
                                envValue = ""
                                showEnvErrors = false
                                noticeIsError = false
                                noticeRes = R.string.app_detail_run_saved
                            }
                            RunSettingsOutcome.INVALID -> {
                                noticeIsError = true
                                noticeRes = R.string.app_detail_run_invalid
                            }
                            RunSettingsOutcome.NO_WORKSPACE,
                            RunSettingsOutcome.FAILED -> {
                                noticeIsError = true
                                noticeRes = R.string.app_detail_run_save_failed
                            }
                        }
                    }
                },
                variant = HavenButtonVariant.PRIMARY,
                size = HavenButtonSize.DEFAULT,
                enabled = canSave,
                block = true,
                modifier = Modifier.padding(top = 16.dp)
            )
            HButton(
                label = stringResource(R.string.app_detail_run_reset),
                onClick = {
                    // same hand-off as Uninstall — focus the trigger
                    // before the dialog takes the window focus away.
                    runCatching { resetFocus.requestFocus() }
                    confirmReset = true
                },
                variant = HavenButtonVariant.SECONDARY,
                enabled = !saving,
                modifier = Modifier
                    .padding(top = 8.dp)
                    .focusRequester(resetFocus)
            )
        }
    }

    if (confirmReset) {
        HDialog(
            title = stringResource(R.string.app_detail_run_reset_title),
            body = stringResource(R.string.app_detail_run_reset_message),
            onDismiss = {
                confirmReset = false
                restoreResetFocus = true
            },
            actions = {
                HButton(
                    label = stringResource(R.string.common_cancel),
                    onClick = {
                        confirmReset = false
                        restoreResetFocus = true
                    },
                    variant = HavenButtonVariant.SECONDARY
                )
                HButton(
                    label = stringResource(R.string.app_detail_run_reset_action),
                    onClick = {
                        confirmReset = false
                        saving = true
                        noticeRes = null
                        scope.launch {
                            when (viewModel.resetRunSettings(app)) {
                                RunSettingsOutcome.SAVED -> {
                                    cwd = ""
                                    argsText = ""
                                    asRoot = false
                                    storedNames = emptyList()
                                    unreadableNames = emptySet()
                                    newEnv = emptyMap()
                                    removedNames = emptySet()
                                    envName = ""
                                    envValue = ""
                                    showEnvErrors = false
                                    noticeIsError = false
                                    noticeRes = R.string.app_detail_run_reset_done
                                }
                                RunSettingsOutcome.NO_WORKSPACE,
                                RunSettingsOutcome.INVALID,
                                RunSettingsOutcome.FAILED -> {
                                    noticeIsError = true
                                    noticeRes = R.string.app_detail_run_reset_failed
                                }
                            }
                            saving = false
                        }
                    },
                    variant = HavenButtonVariant.DANGER
                )
            }
        )
    }
}

/** Localized message for a rejected launch folder. */
private fun cwdProblemText(problem: CwdProblem): Int = when (problem) {
    CwdProblem.TOO_LONG -> R.string.app_detail_run_cwd_too_long
    CwdProblem.CONTROL_CHARACTER -> R.string.app_detail_run_cwd_control
    CwdProblem.NOT_ABSOLUTE -> R.string.app_detail_run_cwd_relative
    CwdProblem.PARENT_SEGMENT -> R.string.app_detail_run_cwd_parent
}

/** Localized message for a rejected variable name. */
private fun envNameProblemText(problem: EnvNameProblem): Int = when (problem) {
    EnvNameProblem.EMPTY -> R.string.app_detail_run_env_name_required
    EnvNameProblem.INVALID -> R.string.app_detail_run_env_invalid
    EnvNameProblem.PROTECTED -> R.string.app_detail_run_env_protected
    EnvNameProblem.DUPLICATE -> R.string.app_detail_run_env_duplicate
}
