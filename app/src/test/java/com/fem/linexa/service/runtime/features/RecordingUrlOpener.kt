package com.fem.linexa.service.runtime.features

/**
 * a recording [UrlOpener] for the JVM tests.
 *
 * Lives next to [RecordingGuestFeatureHost]/[RecordingNotificationBridge] for
 * the same reason: it fakes the Android half of a workspace feature, so the
 * spool → decode → validate → open chain is assertable without a device.
 *
 * [result] and [throwOnOpen] model the two conditions the real opener has to
 * survive — no browser installed and a platform refusal — because "a guest URL
 * must never crash the poller" is only assertable with an opener that can fail.
 */
open class RecordingUrlOpener(
    var result: OpenUrlResult = OpenUrlResult.Opened
) : UrlOpener {

    /** Every `(workspaceId, url)` handed to the opener, in order. */
    val opened = mutableListOf<Pair<String, String>>()

    /** URLs only, for the common assertion. */
    val urls: List<String> get() = opened.map { it.second }

    /** When set, [open] throws instead of returning [result]. */
    var throwOnOpen: Exception? = null

    override fun open(workspaceId: String, url: String): OpenUrlResult {
        throwOnOpen?.let { throw it }
        opened += workspaceId to url
        return result
    }
}
