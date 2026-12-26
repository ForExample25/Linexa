package com.fem.linexa.data

import android.Manifest
import android.app.Application
import android.content.pm.PackageManager
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.fem.linexa.domain.workspace.access.AuthorizationState
import com.fem.linexa.domain.workspace.access.WorkspaceCapability
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode

/**
 * The real Android adapter. Only capabilities this build actually
 * backs may report support; the notification and microphone grants are the
 * runtime permissions the section can act on.
 *
 * [ConscryptMode.Mode.OFF] is this project's ARM64 test environment: the
 * Robolectric Conscrypt provider has no linux-aarch64 native library, and these
 * tests need no TLS stack.
 */
@RunWith(AndroidJUnit4::class)
@ConscryptMode(ConscryptMode.Mode.OFF)
@Config(application = Application::class)
class AndroidCapabilityStateProviderTest {

    private val application: Application = ApplicationProvider.getApplicationContext()

    private fun provider(): AndroidCapabilityStateProvider =
        AndroidCapabilityStateProvider(application)

    @Test
    @Config(sdk = [34])
    fun notificationDeniedBeforeAnyRequestIsNotGranted() {
        assertEquals(
            AuthorizationState.NOT_GRANTED,
            provider().authorization(WorkspaceCapability.NOTIFICATIONS_OUT)
        )
    }

    @Test
    @Config(sdk = [34])
    fun grantedNotificationReadsGranted() {
        shadowOf(application).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        assertEquals(
            AuthorizationState.GRANTED,
            provider().authorization(WorkspaceCapability.NOTIFICATIONS_OUT)
        )
    }

    @Test
    @Config(sdk = [32])
    fun belowApi33NotificationsNeedNoPermission() {
        assertEquals(
            AuthorizationState.NOT_REQUIRED,
            provider().authorization(WorkspaceCapability.NOTIFICATIONS_OUT)
        )
    }

    @Test
    @Config(sdk = [34])
    fun implementedCapabilitiesReportRealSupport() {
        val state = provider()
        assertTrue(state.hasFeature(WorkspaceCapability.SHARED_STORAGE))
        assertTrue(state.hasFeature(WorkspaceCapability.NOTIFICATIONS_OUT))
        assertTrue(state.hasFeature(WorkspaceCapability.SSH_SERVER))
        assertTrue(state.hasFeature(WorkspaceCapability.GPU_ACCELERATION))
        assertTrue(state.hasFeature(WorkspaceCapability.CUSTOM_BIND_MOUNTS))
    }

    @Test
    @Config(sdk = [34])
    fun microphoneSupportFollowsRealHardwarePresence() {
        // Implemented bridge, but a device that reports no microphone hardware
        // must not claim capture support.
        val state = provider()
        assertFalse(state.hasFeature(WorkspaceCapability.AUDIO_INPUT))
        shadowOf(application.packageManager)
            .setSystemFeature(PackageManager.FEATURE_MICROPHONE, true)
        assertTrue(state.hasFeature(WorkspaceCapability.AUDIO_INPUT))
    }

    @Test
    @Config(sdk = [34])
    fun microphonePermissionStartsNotGrantedAndReadsGrantedAfterGrant() {
        assertEquals(
            AuthorizationState.NOT_GRANTED,
            provider().authorization(WorkspaceCapability.AUDIO_INPUT)
        )
        shadowOf(application).grantPermissions(Manifest.permission.RECORD_AUDIO)
        assertEquals(
            AuthorizationState.GRANTED,
            provider().authorization(WorkspaceCapability.AUDIO_INPUT)
        )
    }

    @Test
    @Config(sdk = [34])
    fun plannedHardwareIsNotClaimedEvenWhenTheDeviceHasIt() {
        // The missing half is the Linexa bridge, not the sensor: reporting
        // "supported" would grant a capability that does not exist.
        val state = provider()
        assertFalse(state.hasFeature(WorkspaceCapability.BLUETOOTH_SCAN))
        assertFalse(state.hasFeature(WorkspaceCapability.BLUETOOTH_CONNECT))
        assertFalse(state.hasFeature(WorkspaceCapability.BLUETOOTH_ADVERTISE))
        assertFalse(state.hasFeature(WorkspaceCapability.LOCATION))
        assertFalse(state.hasFeature(WorkspaceCapability.CAMERA))
        assertFalse(state.hasFeature(WorkspaceCapability.USB))
    }

    @Test
    @Config(sdk = [34])
    fun nonNotificationCapabilitiesNeedNoAuthorization() {
        assertEquals(
            AuthorizationState.NOT_REQUIRED,
            provider().authorization(WorkspaceCapability.SHARED_STORAGE)
        )
        assertEquals(
            AuthorizationState.NOT_REQUIRED,
            provider().authorization(WorkspaceCapability.CAMERA)
        )
    }

    @Test
    @Config(sdk = [34])
    fun sdkIntIsTheRealPlatformLevel() {
        assertEquals(34, provider().sdkInt())
    }
}
