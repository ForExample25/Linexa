package com.fem.linexa.capability

import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.fem.linexa.domain.runtime.LinuxRuntimeCapabilityReportCodec
import com.fem.linexa.service.runtime.diagnostics.LinuxRuntimeCapabilityProbe
import com.fem.linexa.service.runtime.diagnostics.ProbeDeviceContext
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Device-side capture of the Diagnostics capability probe. It runs inside the
 * app process (app UID / app SELinux context) and writes both plain text and
 * structured JSON to app-specific external storage for `adb pull`.
 *
 * This is a read-only investigation harness: it uses the probe's default
 * configuration, so no privileged command, mount, chroot or namespace test is
 * executed.
 */
@RunWith(AndroidJUnit4::class)
class LinuxRuntimeCapabilityProbeDeviceTest {

    @Test
    fun captureCapabilityProbeReport() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val report = LinuxRuntimeCapabilityProbe(
            deviceContext = ProbeDeviceContext(
                sdk = Build.VERSION.SDK_INT,
                abi = Build.SUPPORTED_ABIS.firstOrNull(),
                disposableRoot = context.cacheDir.absolutePath
            )
        ).run()

        val dir = context.getExternalFilesDir(null) ?: context.filesDir
        val textFile = File(dir, "capability-probe-report.txt")
        val jsonFile = File(dir, "capability-probe-report.json")
        textFile.writeText(report.toPlainText())
        jsonFile.writeText(LinuxRuntimeCapabilityReportCodec.encode(report))

        assertTrue("probe produced no results", report.results.isNotEmpty())
        assertTrue("text report not written", textFile.isFile)
        assertTrue("json report not written", jsonFile.isFile)
    }
}
