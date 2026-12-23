package com.fem.linexa.domain.onboarding

/**
 * The one decision the first-run Intro makes: show it, or leave it hidden.
 *
 * The persisted flag means "the user has seen the Intro". Nothing else is
 * inferred from it: an installation that has never written it has not seen the
 * Introduction yet, so it is shown — including installations that update to a
 * build carrying the Intro for the first time. The earlier version of this gate
 * silently marked those installs as seen, which meant the Intro could never be
 * reviewed on a device that already had Linexa installed.
 *
 *  - flag absent → show (the user has not seen it);
 *  - flag present → hide (completed or skipped earlier).
 */
object IntroGate {

    enum class Outcome {
        /** Render the Intro overlay. */
        SHOW,

        /** Already seen. Nothing to do. */
        HIDE
    }

    fun decide(introSeen: Boolean): Outcome =
        if (introSeen) Outcome.HIDE else Outcome.SHOW
}
