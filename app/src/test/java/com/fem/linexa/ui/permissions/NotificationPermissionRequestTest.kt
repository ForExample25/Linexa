package com.fem.linexa.ui.permissions

import android.Manifest
import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode

/**
 * .1 — the shared permission launcher must request only on an explicit
 * action. Merely composing a screen that owns the launcher must not call
 * `requestPermissions`; the workspace entry graph no longer launches it at all
 * (asserted in `WorkspaceNotificationRecheckSourceTest`), and this proves the
 * launcher itself stays inert until a user taps.
 */
@RunWith(AndroidJUnit4::class)
@ConscryptMode(ConscryptMode.Mode.OFF)
@Config(sdk = [34], application = Application::class)
class NotificationPermissionRequestTest {

    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun composingTheLauncherDoesNotRequestPermission() {
        rule.setContent {
            val launcher = rememberNotificationPermissionLauncher { }
            Text("idle")
            // Reference the launcher without invoking it: this is exactly what
            // a screen does on first composition.
            @Suppress("UNUSED_EXPRESSION")
            launcher
        }
        rule.waitForIdle()
        assertNull(
            "composing a screen must not launch a permission dialog",
            shadowOf(rule.activity).lastRequestedPermission
        )
    }

    @Test
    fun explicitActionRequestsPostNotifications() {
        rule.setContent {
            val launcher = rememberNotificationPermissionLauncher { }
            Button(onClick = { launcher.launch(Manifest.permission.POST_NOTIFICATIONS) }) {
                Text("Grant")
            }
        }
        rule.onNodeWithText("Grant").performClick()
        val request = shadowOf(rule.activity).lastRequestedPermission
        assertEquals(
            "the explicit action must request exactly POST_NOTIFICATIONS",
            listOf(Manifest.permission.POST_NOTIFICATIONS),
            request?.requestedPermissions?.toList()
        )
    }
}
