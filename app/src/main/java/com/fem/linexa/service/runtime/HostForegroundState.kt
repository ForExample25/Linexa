package com.fem.linexa.service.runtime

import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * is at least one Linexa activity STARTED (visible)?
 *
 * One process-wide signal instead of one counter per owner. It feeds two
 * consumers that used to guess or duplicate the answer:
 *
 * - [com.fem.linexa.service.runtime.hostinfo.HostInfoRuntimeBridge]'s overlay
 *   ticker: foreground cadence vs. its background refresh;
 * - [com.fem.linexa.service.runtime.features.SpoolWatcher]: a spool poll backs
 *   off while the app is backgrounded, and returns to its foreground cadence
 *   immediately when a Linexa screen comes back;
 * - [com.fem.linexa.service.runtime.features.WorkspaceClipboardSupervisor]:
 *   Android 29+ only lets an app read the clipboard with window focus, so a
 *   background poll must not even attempt the read.
 *
 * **STARTED vs. window focus.** [isForeground] answers "is a screen on
 * display", which is exactly the cadence question. [isWindowFocused] is the
 * stricter clipboard prerequisite: the activity's window must actually have
 * focus. A visible app can fail the clipboard read (a system dialog or another
 * window has focus, the clipboard is empty, a vendor build is stricter), and
 * that remains the supervisor's null-read case — but the supervisor no longer
 * attempts the read unless both signals allow it.
 *
 * **Initialised `true` on purpose**, matching the behavior this replaces: a
 * process can observe its first frame before any callback fires, and guessing
 * "background" would degrade the first visible interval. The first
 * `onActivityStopped` settles it. Window focus starts `false` because no window
 * can have focus before an activity reports it; the first
 * `onWindowFocusChanged(true)` enables clipboard mirroring.
 *
 * Registered once in [com.fem.linexa.LinexaApplication] for the whole process,
 * so it is accurate even before `RuntimeService` exists.
 */
@Singleton
class HostForegroundState @Inject constructor() {

    private val lock = Any()
    private var startedActivities = 0

    private val _isForeground = MutableStateFlow(true)
    private val _isWindowFocused = MutableStateFlow(false)

    /** `true` while at least one Linexa activity is STARTED. */
    val isForeground: StateFlow<Boolean> = _isForeground.asStateFlow()

    /**
     * `true` while the current Linexa window has focus. This is the API 29+
     * prerequisite for reading the clipboard, not merely a visibility hint.
     */
    val isWindowFocused: StateFlow<Boolean> = _isWindowFocused.asStateFlow()

    fun onActivityStarted() {
        synchronized(lock) {
            startedActivities++
            _isForeground.value = true
        }
    }

    fun onActivityStopped() {
        synchronized(lock) {
            startedActivities = (startedActivities - 1).coerceAtLeast(0)
            if (startedActivities == 0) _isForeground.value = false
        }
    }

    fun onWindowFocusChanged(hasFocus: Boolean) {
        _isWindowFocused.value = hasFocus
    }
}
