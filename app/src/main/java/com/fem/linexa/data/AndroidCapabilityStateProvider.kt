package com.fem.linexa.data

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import com.fem.linexa.domain.workspace.access.AndroidCapabilityState
import com.fem.linexa.domain.workspace.access.AuthorizationState
import com.fem.linexa.domain.workspace.access.WorkspaceCapability
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The real Android adapter for the access-policy port (Workspace Permission
 * Profiles,).
 *
 * The policy resolver is pure and may not import `android.*` (ADR-41), so it
 * asks this object for the two host facts it cannot know: whether the device
 * can provide a capability at all, and whether Android has authorized it.
 *
 * **Conservative by contract.** A capability is reported as supported only
 * when this build has a real backend for it. Planned hardware (Bluetooth,
 * location, camera, USB) is reported unsupported even on a device that
 * physically has the hardware: the missing half is the Linexa bridge, not the
 * sensor. That keeps a planned row from ever looking like a working capability
 * merely because an Android API exists.
 *
 * Microphone input has a real backend (`WorkspaceMicSupervisor` + Android
 * `AudioRecord`) but still depends on the device actually exposing microphone
 * hardware, so it is supported only when `FEATURE_MICROPHONE` is present.
 *
 * Two capabilities have a real Android runtime gate: notifications
 * (`POST_NOTIFICATIONS`, API 33+) and microphone capture (`RECORD_AUDIO`, every
 * supported API level since 28). Before API 33 notification posting is granted
 * at install time, so the adapter reports [AuthorizationState.NOT_REQUIRED]
 * rather than a misleading "granted".
 */
@Singleton
class AndroidCapabilityStateProvider @Inject constructor(
    @ApplicationContext private val context: Context
) : AndroidCapabilityState {

    override fun sdkInt(): Int = Build.VERSION.SDK_INT

    override fun hasFeature(capability: WorkspaceCapability): Boolean = when (capability) {
        // Implemented host/guest mechanisms with no extra hardware bridge.
        WorkspaceCapability.SHARED_STORAGE,
        WorkspaceCapability.CLIPBOARD,
        WorkspaceCapability.AUDIO_OUTPUT,
        WorkspaceCapability.NOTIFICATIONS_OUT,
        WorkspaceCapability.OPEN_URL,
        WorkspaceCapability.SSH_SERVER,
        WorkspaceCapability.DESKTOP,
        WorkspaceCapability.GPU_ACCELERATION,
        WorkspaceCapability.NETWORK_HOST,
        WorkspaceCapability.CUSTOM_BIND_MOUNTS,
        WorkspaceCapability.ROOT_EMULATION,
        WorkspaceCapability.BACKGROUND_SERVICES -> true

        // Implemented capture bridge, but only on hardware that actually has a
        // microphone input: an emulator/tablet without one cannot capture.
        WorkspaceCapability.AUDIO_INPUT ->
            context.packageManager.hasSystemFeature(PackageManager.FEATURE_MICROPHONE)

        // Designed vocabulary without a Linexa bridge in this build. Reporting
        // the device sensor as "supported" would grant a capability that does
        // not exist.
        WorkspaceCapability.BLUETOOTH_SCAN,
        WorkspaceCapability.BLUETOOTH_CONNECT,
        WorkspaceCapability.BLUETOOTH_ADVERTISE,
        WorkspaceCapability.LOCATION,
        WorkspaceCapability.CAMERA,
        WorkspaceCapability.USB -> false
    }

    override fun authorization(capability: WorkspaceCapability): AuthorizationState =
        when (capability) {
            WorkspaceCapability.NOTIFICATIONS_OUT -> notificationAuthorization()
            WorkspaceCapability.AUDIO_INPUT -> microphoneAuthorization()
            else -> AuthorizationState.NOT_REQUIRED
        }

    private fun microphoneAuthorization(): AuthorizationState {
        val granted = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        return if (granted) AuthorizationState.GRANTED else AuthorizationState.NOT_GRANTED
    }

    private fun notificationAuthorization(): AuthorizationState {
        if (Build.VERSION.SDK_INT < 33) {
            // The permission does not exist before API 33; the platform grants
            // notification posting at install time. A blocked channel is a
            // runtime health state, not a permission denial.
            return AuthorizationState.NOT_REQUIRED
        }
        val granted = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.POST_NOTIFICATIONS
        ) == PackageManager.PERMISSION_GRANTED
        return if (granted) AuthorizationState.GRANTED else AuthorizationState.NOT_GRANTED
    }
}
