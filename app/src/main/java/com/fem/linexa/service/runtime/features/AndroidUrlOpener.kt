package com.fem.linexa.service.runtime.features

import android.app.Application
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import com.fem.linexa.core.logging.Logger
import javax.inject.Inject
import javax.inject.Singleton

/**
 * opens a guest-requested, host-validated http(s) URL with Android's
 * default browser.
 *
 * Kept separate from [WorkspaceXdgOpenSupervisor] so all Android types live
 * behind [UrlOpener] and the spool → decode → validate → open chain stays
 * JVM-testable.
 *
 * ## Why it never uses `Intent.parseUri`
 *
 * The guest supplies a *URL*, never an intent. `Intent.parseUri` would let the
 * caller smuggle an explicit component, an action or extras through the same
 * string; building `Intent(ACTION_VIEW, Uri.parse(url))` here means the only
 * thing a guest controls is the `data` of a view request, on a scheme that was
 * already restricted to http/https. No target package is chosen either: the
 * user's default browser is the correct handler and the app has no business
 * overriding it.
 *
 * ## Why `startActivity` instead of `resolveActivity`
 *
 * On Android 11+ package visibility can hide a browser from
 * `resolveActivity`/`queryIntentActivities` unless the manifest declares a
 * `<queries>` entry. The implicit start itself is not restricted, so resolving
 * first would falsely report "no browser" on a perfectly working device.
 * Catching [ActivityNotFoundException] is both simpler and accurate.
 */
@Singleton
class AndroidUrlOpener @Inject constructor(
    private val application: Application
) : UrlOpener {

    private val limiter = UrlOpenRateLimiter { SystemClock.elapsedRealtime() }

    override fun open(workspaceId: String, url: String): OpenUrlResult {
        if (!limiter.tryAcquire(workspaceId)) {
            Logger.w(TAG, "$workspaceId: too many open-url requests; dropped ${describe(url)}")
            return OpenUrlResult.Failed("too many requests")
        }
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            application.startActivity(intent)
            Logger.i(TAG, "$workspaceId: opened ${describe(url)} in the browser")
            OpenUrlResult.Opened
        } catch (e: ActivityNotFoundException) {
            // Not a failure: the user may simply have no browser installed.
            Logger.w(TAG, "$workspaceId: no activity can view ${describe(url)}")
            OpenUrlResult.NoHandler
        } catch (e: SecurityException) {
            Logger.w(TAG, "$workspaceId: the platform refused to open ${describe(url)}: ${e.message}")
            OpenUrlResult.Failed(e.message ?: "SecurityException")
        } catch (e: Exception) {
            Logger.w(TAG, "$workspaceId: opening ${describe(url)} failed: ${e.message}")
            OpenUrlResult.Failed(e.message ?: e.javaClass.simpleName)
        }
    }

    /**
     * Log-safe rendering: scheme + host only. OAuth URLs carry `code`,
     * `state` and sometimes tokens in their query string, and those must not
     * land in logcat.
     */
    private fun describe(url: String): String = try {
        val uri = Uri.parse(url)
        "${uri.scheme}://${uri.host}"
    } catch (e: Exception) {
        "the URL"
    }

    private companion object {
        const val TAG = "UrlOpener"
    }
}
