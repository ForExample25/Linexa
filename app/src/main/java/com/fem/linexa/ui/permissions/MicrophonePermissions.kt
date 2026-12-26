package com.fem.linexa.ui.permissions

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.ManagedActivityResultLauncher
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberUpdatedState
import androidx.core.content.ContextCompat

/**
 * The one implementation of the microphone-permission flow.
 *
 * `RECORD_AUDIO` is a dangerous runtime permission on every supported API level
 * (minSdk 28), so there is no "not required" state like notifications have
 * below API 33. The three states mirror the notification flow otherwise:
 *
 * - [GRANTED]: capture may be attempted (the device may still lack hardware;
 *   that is reported by the capability bridge, not here).
 * - [NOT_GRANTED]: required, not granted, and still requestable.
 * - [DENIED]: the user denied it and the system will no longer show the dialog,
 *   so the only route is the app's system settings page.
 *
 * The microphone is never requested on workspace open or tab entry; only an
 * explicit enable / "Allow microphone" action launches the system dialog.
 */
enum class MicrophonePermissionUiState {
    GRANTED,

    /** Required and can still be requested. */
    NOT_GRANTED,

    /** Permanently denied; the system dialog will no longer be shown. */
    DENIED
}

fun microphonePermissionGranted(context: Context): Boolean =
    ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
        PackageManager.PERMISSION_GRANTED

/**
 * Pure classification of the UI state. [requested] is whether this screen has
 * already launched the system dialog; [canAskAgain] is
 * `Activity.shouldShowRequestPermissionRationale`. Before the first request both
 * are false, which must read as "not granted yet", never as "permanently
 * denied".
 */
fun microphonePermissionUiState(
    granted: Boolean,
    requested: Boolean,
    canAskAgain: Boolean
): MicrophonePermissionUiState = when {
    granted -> MicrophonePermissionUiState.GRANTED
    requested && !canAskAgain -> MicrophonePermissionUiState.DENIED
    else -> MicrophonePermissionUiState.NOT_GRANTED
}

/** Whether the system dialog can still be shown for [activity]. */
fun canRequestMicrophonePermission(activity: Activity?): Boolean =
    activity == null ||
        activity.shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO)

/** The shared launcher; callers supply their own result handling. */
@Composable
fun rememberMicrophonePermissionLauncher(
    onResult: (Boolean) -> Unit
): ManagedActivityResultLauncher<String, Boolean> {
    val current = rememberUpdatedState(onResult)
    return rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        current.value(granted)
    }
}

/**
 * Opens the app's system details page, where the Microphone permission can be
 * re-enabled after a permanent denial. Android has no stable public action that
 * deep-links to a single runtime permission, so the app details page is the
 * documented destination.
 */
fun openAppMicrophoneSettings(context: Context) {
    runCatching {
        context.startActivity(
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.parse("package:${context.packageName}")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        )
    }
}
