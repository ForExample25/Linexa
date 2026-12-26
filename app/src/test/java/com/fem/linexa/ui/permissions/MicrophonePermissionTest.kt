package com.fem.linexa.ui.permissions

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The microphone permission has three UI states; "not asked yet" must never be
 * rendered as a permanent denial.
 */
class MicrophonePermissionTest {

    @Test
    fun grantWinsOverEverything() {
        assertEquals(
            MicrophonePermissionUiState.GRANTED,
            microphonePermissionUiState(granted = true, requested = false, canAskAgain = false)
        )
        assertEquals(
            MicrophonePermissionUiState.GRANTED,
            microphonePermissionUiState(granted = true, requested = true, canAskAgain = true)
        )
    }

    @Test
    fun beforeAnyRequestTheStateIsNotGrantedNotDenied() {
        assertEquals(
            MicrophonePermissionUiState.NOT_GRANTED,
            microphonePermissionUiState(granted = false, requested = false, canAskAgain = false)
        )
    }

    @Test
    fun denialWithRationaleStillOffersTheDialog() {
        assertEquals(
            MicrophonePermissionUiState.NOT_GRANTED,
            microphonePermissionUiState(granted = false, requested = true, canAskAgain = true)
        )
    }

    @Test
    fun denialWithoutRationaleAfterARequestIsPermanent() {
        assertEquals(
            MicrophonePermissionUiState.DENIED,
            microphonePermissionUiState(granted = false, requested = true, canAskAgain = false)
        )
    }
}
