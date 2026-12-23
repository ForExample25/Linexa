package com.fem.linexa.ui.permissions

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * the notification permission has four UI states, and "not asked
 * yet" must never be shown as a permanent denial.
 */
class NotificationPermissionTest {

    @Test
    fun beforeApi33ThePermissionIsNotRequired() {
        assertFalse(notificationPermissionRequired(32))
        assertTrue(notificationPermissionRequired(33))
        assertTrue(notificationPermissionRequired(34))
        assertTrue(notificationPermissionRequired(35))
    }

    @Test
    fun belowApi33TheStateIsNotRequiredRegardlessOfTheGrant() {
        assertEquals(
            NotificationPermissionUiState.NOT_REQUIRED,
            notificationPermissionUiState(
                sdkInt = 32,
                granted = false,
                requested = true,
                canAskAgain = false
            )
        )
    }

    @Test
    fun grantWinsOverEverything() {
        assertEquals(
            NotificationPermissionUiState.GRANTED,
            notificationPermissionUiState(
                sdkInt = 34,
                granted = true,
                requested = false,
                canAskAgain = false
            )
        )
    }

    @Test
    fun neverRequestedIsNotADenial() {
        assertEquals(
            NotificationPermissionUiState.NOT_GRANTED,
            notificationPermissionUiState(
                sdkInt = 34,
                granted = false,
                requested = false,
                canAskAgain = false
            )
        )
    }

    @Test
    fun requestRefusedWithRationaleStillAskable() {
        assertEquals(
            NotificationPermissionUiState.NOT_GRANTED,
            notificationPermissionUiState(
                sdkInt = 34,
                granted = false,
                requested = true,
                canAskAgain = true
            )
        )
    }

    @Test
    fun requestRefusedWithoutRationaleIsPermanentDenial() {
        assertEquals(
            NotificationPermissionUiState.DENIED,
            notificationPermissionUiState(
                sdkInt = 34,
                granted = false,
                requested = true,
                canAskAgain = false
            )
        )
    }
}
