package com.fem.linexa.domain.workspace.access

import com.fem.linexa.domain.runtime.FEATURE_DESKTOP
import com.fem.linexa.domain.runtime.FEATURE_GPU
import com.fem.linexa.domain.runtime.FEATURE_STORAGE

/**
 * Stable capability vocabulary shared by the access resolver, the future
 * Permissions UI and the bridge layer.
 *
 * This enum is a **vocabulary, not a claim**. Only capabilities whose
 * [CapabilityPolicy.support] is `IMPLEMENTED`/`PARTIAL` have a real backend;
 * everything else must stay `PLANNED`/`UNSUPPORTED` and must never be rendered
 * as a working switch.
 *
 * [featureId] is non-null only for `FEATURE_TOGGLE` capabilities, whose
 * explicit user decision continues to live in `WorkspaceMetadata.featureToggles`.
 * Capabilities without a toggle are gated by the profile policy or are
 * informational; see [CapabilityGovernance].
 */
enum class WorkspaceCapability(val id: String, val featureId: String?) {
    SHARED_STORAGE("shared_storage", FEATURE_STORAGE),
    CLIPBOARD("clipboard", "clipboard"),
    AUDIO_OUTPUT("audio_output", "audio"),
    NOTIFICATIONS_OUT("notifications_out", "notifications"),
    OPEN_URL("open_url", "open-url"),
    SSH_SERVER("ssh_server", "ssh"),
    DESKTOP("desktop", FEATURE_DESKTOP),
    GPU_ACCELERATION("gpu_acceleration", FEATURE_GPU),
    NETWORK_HOST("network_host", null),
    /**
     * Guest-internal privilege emulation (`proot -0` root terminal and the sudo
     * mailbox). This is NOT Android root and grants no host privilege. Root is
     * the default terminal identity (root-first policy, 2026-12-23), so this
     * capability is available in every workspace profile; profiles still gate
     * the optional integrations separately.
     */
    ROOT_EMULATION("root_emulation", null),
    CUSTOM_BIND_MOUNTS("custom_bind_mounts", null),
    BACKGROUND_SERVICES("background_services", null),
    AUDIO_INPUT("audio_input", "mic"),
    BLUETOOTH_SCAN("bluetooth_scan", null),
    BLUETOOTH_CONNECT("bluetooth_connect", null),
    BLUETOOTH_ADVERTISE("bluetooth_advertise", null),
    LOCATION("location", null),
    CAMERA("camera", null),
    USB("usb", null);

    companion object {
        /** Total lookup for persisted/diagnostic ids; null means unknown. */
        fun fromId(raw: String?): WorkspaceCapability? {
            val normalized = raw?.trim()?.lowercase() ?: return null
            return entries.firstOrNull { it.id == normalized }
        }

        /**
         * The capability backed by a `featureToggles` key, or null when the key
         * does not belong to a known toggle-backed capability.
         */
        fun forFeatureId(featureId: String?): WorkspaceCapability? {
            val normalized = featureId?.trim() ?: return null
            return entries.firstOrNull { it.featureId == normalized }
        }
    }
}
