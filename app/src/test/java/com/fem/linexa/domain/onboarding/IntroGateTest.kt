package com.fem.linexa.domain.onboarding

import org.junit.Assert.assertEquals
import org.junit.Test

class IntroGateTest {

    @Test
    fun `an installation without the flag shows the intro`() {
        assertEquals(
            IntroGate.Outcome.SHOW,
            IntroGate.decide(introSeen = false)
        )
    }

    @Test
    fun `a recorded flag always hides the intro`() {
        assertEquals(
            IntroGate.Outcome.HIDE,
            IntroGate.decide(introSeen = true)
        )
    }
}
