package com.fem.linexa.domain.packagemanager

/**
 * the one decision the runtime's bounded process wait makes per
 * poll slice, extracted so the race ordering is unit-testable without an
 * Android device or a real guest process.
 *
 * The order is deliberate:
 *
 *  1. **Exit wins.** A process that already finished is a completed command
 *     even if the cancel flag arrived in the same instant; reporting it as
 *     cancelled would discard a real result.
 *  2. **Cancel next.** A user cancel is bounded by the grace period and must
 *     not wait for the operation timeout.
 *  3. **Timeout last.** Only a live process with no cancel and no remaining
 *     time is a timeout.
 *
 * The caller still owns the actual tree termination; this type never signals
 * anything.
 */
internal object ProcessWaitPolicy {

    enum class Decision { EXITED, CANCEL, TIMEOUT, WAIT }

    fun decide(
        exited: Boolean,
        cancelRequested: Boolean,
        remainingNanos: Long
    ): Decision = when {
        exited -> Decision.EXITED
        cancelRequested -> Decision.CANCEL
        remainingNanos <= 0L -> Decision.TIMEOUT
        else -> Decision.WAIT
    }
}
