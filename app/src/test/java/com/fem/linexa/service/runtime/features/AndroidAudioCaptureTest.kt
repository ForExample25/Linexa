package com.fem.linexa.service.runtime.features

import android.Manifest
import android.app.Application
import android.content.pm.PackageManager
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode

/**
 * Android capture availability/permission gating, plus the pure mono→stereo
 * expansion that keeps the Android microphone on the pinned wire format.
 */
@RunWith(AndroidJUnit4::class)
@ConscryptMode(ConscryptMode.Mode.OFF)
@Config(application = Application::class, sdk = [34])
class AndroidAudioCaptureTest {

    private val application: Application = ApplicationProvider.getApplicationContext()

    @Test
    fun missingRecordAudioPermissionReportsPermissionDeniedAndOpenRefuses() {
        val capture = AndroidAudioCapture(application)
        assertEquals(CaptureAvailability.PERMISSION_DENIED, capture.availability())
        assertNull("open must not touch AudioRecord without permission", capture.open())
    }

    @Test
    fun grantedPermissionWithoutMicrophoneHardwareIsUnsupported() {
        shadowOf(application).grantPermissions(Manifest.permission.RECORD_AUDIO)
        val capture = AndroidAudioCapture(application)
        assertEquals(CaptureAvailability.UNSUPPORTED, capture.availability())
        assertNull(capture.open())
    }

    @Test
    fun grantedPermissionAndMicrophoneHardwareIsAvailable() {
        shadowOf(application).grantPermissions(Manifest.permission.RECORD_AUDIO)
        shadowOf(application.packageManager)
            .setSystemFeature(PackageManager.FEATURE_MICROPHONE, true)
        val capture = AndroidAudioCapture(application)
        assertEquals(CaptureAvailability.AVAILABLE, capture.availability())
    }

    @Test
    fun revokingTheGrantFlipsBackToPermissionDenied() {
        shadowOf(application).grantPermissions(Manifest.permission.RECORD_AUDIO)
        shadowOf(application.packageManager)
            .setSystemFeature(PackageManager.FEATURE_MICROPHONE, true)
        val capture = AndroidAudioCapture(application)
        assertEquals(CaptureAvailability.AVAILABLE, capture.availability())
        shadowOf(application).denyPermissions(Manifest.permission.RECORD_AUDIO)
        assertEquals(CaptureAvailability.PERMISSION_DENIED, capture.availability())
    }

    @Test
    fun monoPcmSampleIsDuplicatedIntoInterleavedStereo() {
        val mono = byteArrayOf(0x34, 0x12, 0x78, 0x56)
        val out = ByteArray(8)
        val written = expandMonoToStereo(mono, mono.size, out, 0)
        assertEquals(8, written)
        assertArrayEquals(
            byteArrayOf(
                0x34, 0x12, 0x34, 0x12,
                0x78, 0x56, 0x78, 0x56
            ),
            out
        )
    }

    @Test
    fun expansionRespectsOffsetAndIgnoresAPartialSample() {
        val mono = byteArrayOf(1, 2, 3)
        val out = ByteArray(6)
        val written = expandMonoToStereo(mono, mono.size, out, 1)
        assertEquals("one whole 16-bit sample -> 4 stereo bytes", 4, written)
        assertArrayEquals(byteArrayOf(0, 1, 2, 1, 2, 0), out)
    }
}
