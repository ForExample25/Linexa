package com.fem.linexa.ui.screens.settings

import com.fem.linexa.domain.runtime.PhantomLimitPolicy
import com.fem.linexa.domain.runtime.PhantomLimitStatus

internal enum class PhantomLimitStatusText {
    MONITOR_ON,
    MONITOR_OFF,
    UNKNOWN,
    NOT_APPLICABLE
}

internal enum class PhantomLimitDescriptionText {
    ON,
    OFF,
    UNKNOWN_ANDROID_12,
    UNKNOWN_ANDROID_12L_13,
    UNKNOWN_MODERN,
    NOT_APPLICABLE
}

internal fun phantomLimitStatusText(status: PhantomLimitStatus): PhantomLimitStatusText =
    when (status) {
        PhantomLimitStatus.MONITORING_ON -> PhantomLimitStatusText.MONITOR_ON
        PhantomLimitStatus.MONITORING_OFF -> PhantomLimitStatusText.MONITOR_OFF
        PhantomLimitStatus.UNKNOWN -> PhantomLimitStatusText.UNKNOWN
        PhantomLimitStatus.NOT_APPLICABLE -> PhantomLimitStatusText.NOT_APPLICABLE
    }

internal fun phantomLimitDescriptionText(
    sdkInt: Int,
    status: PhantomLimitStatus
): PhantomLimitDescriptionText =
    when (status) {
        PhantomLimitStatus.MONITORING_ON -> PhantomLimitDescriptionText.ON
        PhantomLimitStatus.MONITORING_OFF -> PhantomLimitDescriptionText.OFF
        PhantomLimitStatus.UNKNOWN -> when {
            sdkInt < PhantomLimitPolicy.GLOBAL_SETTING_API ->
                PhantomLimitDescriptionText.UNKNOWN_ANDROID_12
            sdkInt < PhantomLimitPolicy.READABLE_API ->
                PhantomLimitDescriptionText.UNKNOWN_ANDROID_12L_13
            else -> PhantomLimitDescriptionText.UNKNOWN_MODERN
        }
        PhantomLimitStatus.NOT_APPLICABLE -> PhantomLimitDescriptionText.NOT_APPLICABLE
    }

internal fun phantomLimitShowsRuntimeCaveat(status: PhantomLimitStatus): Boolean =
    status == PhantomLimitStatus.MONITORING_ON || status == PhantomLimitStatus.MONITORING_OFF

/**
 * the per-workspace value at which raising the cap deserves a phantom
 * warning. `7` is the first setting above the conservative default `5` at
 * which several independent PRoot trees per workspace, multiplied by several
 * workspaces, can plausibly reach the OS phantom-process budget that the P0
 * baseline could not read reliably. It is an advisory threshold, not a runtime
 * limit — the runtime ceiling remains [com.fem.linexa.domain.runtime.TerminalLimits.GLOBAL_CEILING].
 */
internal const val PHANTOM_WARNING_MIN_TERMINALS = 7

/**
 * Whether the Settings screen must show the non-blocking phantom warning:
 * Android 12 (API 31) is where the platform starts limiting phantom processes,
 * and only a cap of [PHANTOM_WARNING_MIN_TERMINALS] or more is worth warning
 * about. The check takes `sdkInt` as a parameter so the JVM tests can pin both
 * sides of every boundary without an Android device.
 */
internal fun showsTerminalLimitPhantomWarning(sdkInt: Int, terminalLimit: Int): Boolean =
    sdkInt >= PhantomLimitPolicy.PHANTOM_MONITOR_API &&
        terminalLimit >= PHANTOM_WARNING_MIN_TERMINALS
