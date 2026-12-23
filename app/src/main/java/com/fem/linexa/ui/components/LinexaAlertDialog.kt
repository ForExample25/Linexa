package com.fem.linexa.ui.components

import com.fem.linexa.ui.components.haven.HButton
import com.fem.linexa.ui.components.haven.HDialog
import com.fem.linexa.ui.components.haven.HField
import com.fem.linexa.ui.components.haven.HTextButton
import com.fem.linexa.ui.components.haven.HavenButtonSize
import com.fem.linexa.ui.components.haven.HavenButtonVariant
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import com.fem.linexa.R

/**
 * The shared confirmation dialog for Linexa: a primary confirm button (the
 * danger variant when [destructive]) and a text dismiss button ([dismissLabel],
 * defaulting to the standard Cancel). Used by Home (delete), SettingsTab
 * (delete), WorkspaceNavGraph (exit), the diagnostic viewer (delete) and the
 * file manager (delete) so every destructive/confirm prompt looks and behaves
 * identically.
 *
 * D6: the host is the style-aware `HDialog`, so Prompt Native's 4dp hairline
 * box and Haven's 24dp surface come from the active tokens rather than from
 * Material 3 defaults.
 *
 * Transformation spec: the workspace-exit caller passes an explicit
 * [dismissLabel] ("Keep running") because its dismiss button is not a cancel
 * — it is a second, distinct outcome. Every other caller keeps the default
 * Cancel text and the original behaviour.
 *
 * Text-input dialogs (rename, create-folder, custom command) keep their own
 * [LinexaInputDialog]/form layout and are not routed through this.
 */
@Composable
fun LinexaAlertDialog(
    title: String,
    message: String,
    confirmLabel: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    destructive: Boolean = false,
    confirmEnabled: Boolean = true,
    dismissLabel: String? = null
) {
    // D6: the dialog host is the style-aware HDialog, so Prompt Native's 4dp
    // hairline box and Haven's 24dp surface are the token layer's decision.
    HDialog(
        title = title,
        onDismiss = onDismiss,
        modifier = modifier,
        body = message,
        actions = {
            HTextButton(
                label = dismissLabel ?: stringResource(R.string.common_cancel),
                onClick = onDismiss
            )
            HButton(
                label = confirmLabel,
                onClick = onConfirm,
                enabled = confirmEnabled,
                variant = if (destructive) HavenButtonVariant.DANGER else HavenButtonVariant.PRIMARY,
                size = HavenButtonSize.SMALL
            )
        }
    )
}

/**
 * An **acknowledgement** dialog: title, message, one OK button.
 *
 * deliberately not [LinexaAlertDialog]. That one always renders a
 * Cancel dismiss button, which is meaningless when there is nothing to cancel
 * — a refused delete already deleted nothing, so offering "OK / Cancel" would
 * imply the user is choosing between two outcomes when both just close the
 * dialog. Use this for reporting a result, and [LinexaAlertDialog] for asking
 * a question.
 */
@Composable
fun LinexaMessageDialog(
    title: String,
    message: String,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier
) {
    HDialog(
        title = title,
        onDismiss = onDismiss,
        modifier = modifier,
        body = message,
        actions = {
            HButton(
                label = stringResource(R.string.common_ok),
                onClick = onDismiss,
                size = HavenButtonSize.SMALL
            )
        }
    )
}

/**
 * UI/UX consistency pass — the shared single-line text-input dialog.
 *
 * The three previous callers (FileManager new-folder, FileManager rename,
 * Home rename-workspace, ShortcutsTab custom-command run) each opened a raw
 * `AlertDialog` and hand-wrote the same field boilerplate with the same
 * focus/IME/capitalization conventions. Wrapping them here removes ~30 lines
 * of duplication per caller and ensures the styling stays consistent with the
 * rest of the dialog family (the [LinexaAlertDialog] title, the
 * [common_cancel] dismiss button).
 *
 * D6: both the host (`HDialog`) and the field (`HField`) are the style-aware
 * primitives, so the dialog follows Prompt Native/Haven without a branch here.
 *
 * The caller owns the *commit semantics* via [isValid]; the dialog owns the
 * text state itself. The confirm button is enabled iff `isValid(text)` is
 * `true` for the current text, so the predicate re-evaluates on every
 * keystroke rather than being frozen at composition. The dialog calls
 * [onConfirm] only with the trimmed text and only when valid, and always
 * calls [onDismiss] afterwards. The keyboard's `Done` action is wired to
 * the same confirm path.
 *
 * The text field auto-focuses on first composition (via a `FocusRequester`
 * + `LaunchedEffect`), so the user can start typing immediately rather
 * than tapping the field first.
 *
 * @param initialValue seeded into the text field (e.g. the file's current
 *   name on rename). The dialog's own `mutableStateOf(initialValue)` keeps
 *   it stable across recompositions.
 * @param isValid predicate evaluated against the live text on every
 *   keystroke. Defaults to "non-blank" — the most common predicate. Pass
 *   a custom predicate to enforce rules like "not equal to the initial
 *   value" (rename) or "matches a port-number pattern".
 */
@Composable
fun LinexaInputDialog(
    title: String,
    initialValue: String,
    confirmLabel: String,
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    placeholder: String? = null,
    isError: Boolean = false,
    errorMessage: String? = null,
    isValid: (String) -> Boolean = { it.isNotBlank() },
    capitalization: KeyboardCapitalization = KeyboardCapitalization.None
) {
    val focusRequester = remember { FocusRequester() }
    var text by remember { mutableStateOf(initialValue) }
    val trimmed = remember(text) { text.trim() }
    val canConfirm = remember(text) { isValid(trimmed) }

    LaunchedEffect(Unit) {
        // Auto-focus the field so the keyboard appears with the dialog.
        // A `LaunchedEffect(Unit)` rather than `LaunchedEffect(focusRequester)`
        // because the requester is stable; this fires exactly once.
        runCatching { focusRequester.requestFocus() }
    }

    HDialog(
        title = title,
        onDismiss = onDismiss,
        modifier = modifier,
        content = {
            HField(
                value = text,
                onValueChange = { text = it },
                placeholder = placeholder.orEmpty(),
                singleLine = true,
                isError = isError,
                supportingText = errorMessage,
                keyboardOptions = KeyboardOptions(
                    capitalization = capitalization,
                    imeAction = ImeAction.Done
                ),
                keyboardActions = KeyboardActions(
                    onDone = {
                        if (canConfirm) {
                            onConfirm(trimmed)
                            onDismiss()
                        }
                    }
                ),
                focusRequester = focusRequester,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 16.dp)
            )
        },
        actions = {
            HTextButton(
                label = stringResource(R.string.common_cancel),
                onClick = onDismiss
            )
            HButton(
                label = confirmLabel,
                onClick = {
                    if (canConfirm) {
                        onConfirm(trimmed)
                        onDismiss()
                    }
                },
                enabled = canConfirm,
                size = HavenButtonSize.SMALL
            )
        }
    )
}

/**
 * The shared dialog family now routes through the style-aware `HDialog`, which
 * scrolls an over-tall body while pinning its action row (see
 * `HavenSurfaces.kt` and `AdaptiveLayoutSourceTest`).
 */
