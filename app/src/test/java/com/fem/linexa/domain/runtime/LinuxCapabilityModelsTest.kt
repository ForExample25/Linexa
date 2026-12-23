package com.fem.linexa.domain.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LinuxCapabilityModelsTest {

    private fun result(
        capability: String,
        probeResult: ProbeResult,
        group: CapabilityGroup = CapabilityGroup.ROOT
    ) = CapabilityProbeResult(
        capability = capability,
        group = group,
        method = "test",
        result = probeResult,
        timestampMillis = 1L
    )

    @Test
    fun `every probe result maps to exactly one ui status`() {
        assertEquals(CapabilityStatus.AVAILABLE, result("a", ProbeResult.PASS).status)
        assertEquals(CapabilityStatus.UNAVAILABLE, result("a", ProbeResult.FAIL).status)
        assertEquals(CapabilityStatus.PERMISSION_DENIED, result("a", ProbeResult.BLOCKED).status)
        assertEquals(CapabilityStatus.UNKNOWN, result("a", ProbeResult.UNKNOWN).status)
        assertEquals(CapabilityStatus.NOT_TESTED, result("a", ProbeResult.NOT_TESTED).status)
    }

    @Test
    fun `group status is available only when every check passed`() {
        val report = LinuxRuntimeCapabilityReport(
            results = listOf(result("a", ProbeResult.PASS), result("b", ProbeResult.PASS))
        )
        assertEquals(CapabilityStatus.AVAILABLE, report.groupStatus(CapabilityGroup.ROOT))
    }

    @Test
    fun `unknown sub check prevents an available headline`() {
        val report = LinuxRuntimeCapabilityReport(
            results = listOf(result("a", ProbeResult.PASS), result("b", ProbeResult.UNKNOWN))
        )
        assertEquals(CapabilityStatus.UNKNOWN, report.groupStatus(CapabilityGroup.ROOT))
    }

    @Test
    fun `denial takes precedence over failure and unknown`() {
        val report = LinuxRuntimeCapabilityReport(
            results = listOf(
                result("a", ProbeResult.FAIL),
                result("b", ProbeResult.BLOCKED),
                result("c", ProbeResult.UNKNOWN)
            )
        )
        assertEquals(CapabilityStatus.PERMISSION_DENIED, report.groupStatus(CapabilityGroup.ROOT))
    }

    @Test
    fun `empty group is not tested never available`() {
        val report = LinuxRuntimeCapabilityReport(results = emptyList())
        assertEquals(CapabilityStatus.NOT_TESTED, report.groupStatus(CapabilityGroup.ROOT))
        assertTrue(report.resultsFor(CapabilityGroup.ROOT).isEmpty())
    }

    @Test
    fun `unavailable facts are not fabricated as zero`() {
        val report = LinuxRuntimeCapabilityReport(device = ProbeDeviceFacts(sdk = null))
        val text = report.toPlainText()
        assertTrue(text.contains("SDK: unavailable"))
        assertFalse(text.contains("SDK: 0"))
    }

    @Test
    fun `codec rejects a foreign schema`() {
        val foreign = LinuxRuntimeCapabilityReport(schema = 99)
        val text = LinuxRuntimeCapabilityReportCodec.encode(foreign)
        var rejected = false
        try {
            LinuxRuntimeCapabilityReportCodec.decode(text)
        } catch (e: IllegalArgumentException) {
            rejected = true
        }
        assertTrue(rejected)
    }
}
