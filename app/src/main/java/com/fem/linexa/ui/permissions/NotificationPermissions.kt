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
import com.fem.linexa.core.i18n.findActivity

/**
 * The one implementation of the notification-permission flow.
 *
 * The workspace Features tab and Global Settings both need the same three
 * facts: whether API 33+ requires the grant, whether it is currently granted,
 * and how to ask for it or send the user to the system screen after a
 * permanent denial. Keeping the launcher here means a future change cannot
 * make one surface disagree with the other. Opening a workspace never asks;
 * only these explicit surfaces do.
 */
enum class NotificationPermissionUiState {
    /** Pre-API-33: the platform grants notification posting at install time. */
    NOT_REQUIRED,

    GRANTED,

    /** A permission is required and can still be requested. */
    NOT_GRANTED,

    /** The user denied it and the system will no longer show the dialog. */
    DENIED
}

fun notificationPermissionRequired(sdkInt: Int): Boolean = sdkInt >= 33

fun notificationPermissionGranted(context: Context): Boolean =
    !notificationPermissionRequired(android.os.Build.VERSION.SDK_INT) ||
        ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
        PackageManager.PERMISSION_GRANTED

/**
 * Pure classification of the UI state. [requested] is whether this screen has
 * already launched the system dialog; [canAskAgain] is
 * `Activity.shouldShowRequestPermissionRationale`. Before the first request
 * both are false, which must read as "not granted yet", not "permanently
 * denied".
 */
fun notificationPermissionUiState(
    sdkInt: Int,
    granted: Boolean,
    requested: Boolean,
    canAskAgain: Boolean
): NotificationPermissionUiState = when {
    !notificationPermissionRequired(sdkInt) -> NotificationPermissionUiState.NOT_REQUIRED
    granted -> NotificationPermissionUiState.GRANTED
    requested && !canAskAgain -> NotificationPermissionUiState.DENIED
    else -> NotificationPermissionUiState.NOT_GRANTED
}

/** Whether the system dialog can still be shown for [activity]. */
fun canRequestNotificationPermission(activity: Activity?): Boolean =
    activity == null ||
        activity.shouldShowRequestPermissionRationale(Manifest.permission.POST_NOTIFICATIONS)

/** The shared launcher; callers supply their own result handling. */
@Composable
fun rememberNotificationPermissionLauncher(
    onResult: (Boolean) -> Unit
): ManagedActivityResultLauncher<String, Boolean> {
    val current = rememberUpdatedState(onResult)
    return rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        current.value(granted)
    }
}

/**
 * Opens the app's notification settings, falling back to the app details page
 * if the OEM has no notification-settings activity.
 */
fun openAppNotificationSettings(context: Context) {
    val opened = runCatching {
        context.startActivity(
            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
            }
        )
    }.isSuccess
    if (!opened) {
        runCatching {
            context.startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                    data = Uri.parse("package:${context.packageName}")
                }
            )
        }
    }
}

/** The activity hosting [this] context, if any. */
fun Context.hostingActivity(): Activity? = findActivity()
