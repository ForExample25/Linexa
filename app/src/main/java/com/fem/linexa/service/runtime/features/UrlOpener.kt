package com.fem.linexa.service.runtime.features

/**
 * the narrow seam [WorkspaceXdgOpenSupervisor] uses to hand a
 * validated guest URL to Android.
 *
 * Exists for the same reason [GuestNotificationBridge] does: the real
 * implementation needs `Context`, `Intent` and `PackageManager`, so a
 * supervisor that depended on it directly would be untestable off-device.
 * The spool → decode → validate → open chain is therefore driven by a plain
 * fake in JVM tests.
 *
 * Deliberately one-directional and one-shot: the guest can *ask the host to
 * open one http(s) URL* and nothing else. There is no API here to start an
 * arbitrary intent, to supply extras, to choose a target package, or to open a
 * `file:`/`content:` URI — the scheme was already allowlisted before this
 * interface is reached.
 */
interface UrlOpener {

    /**
     * Open [url] (already validated by [XdgOpenProvisioner.validateUrl]) on
     * behalf of [workspaceId].
     *
     * Must never throw: every outcome is an [OpenUrlResult] so a missing
     * browser is a reported condition, not a crashed poller.
     */
    fun open(workspaceId: String, url: String): OpenUrlResult
}

/** what happened to one validated URL. */
sealed interface OpenUrlResult {

    /** Android had a handler and the activity started. */
    data object Opened : OpenUrlResult

    /** No installed app can view http(s) links (or the user disabled them all). */
    data object NoHandler : OpenUrlResult

    /** The platform refused the start for another reason; [reason] is for logs. */
    data class Failed(val reason: String) : OpenUrlResult
}
