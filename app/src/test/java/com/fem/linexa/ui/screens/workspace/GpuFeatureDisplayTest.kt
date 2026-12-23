package com.fem.linexa.ui.screens.workspace

import com.fem.linexa.service.runtime.graphics.VirglHostServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * the GPU row must never claim "on" for a feature the shipped build
 * cannot provide, and a runtime failure must be visible with its reason.
 * [GpuFeatureDisplay.resolve] is pure, so these are real behavior tests rather
 * than source pins.
 */
class GpuFeatureDisplayTest {

    private fun available() = VirglHostServer.Availability(
        binaryPath = "/data/app/lib/lib__bin__virgl_test_server__.so",
        missing = emptyList()
    )

    private fun unavailable(vararg missing: String) = VirglHostServer.Availability(
        binaryPath = null,
        missing = missing.toList()
    )

    @Test
    fun `available and off renders off with an interactive switch`() {
        val display = GpuFeatureDisplay.resolve(
            enabled = false,
            availability = available()
        )
        assertEquals(GpuFeatureDisplay.State.OFF, display.state)
        assertFalse(display.checked)
        assertTrue(display.toggleEnabled)
        assertNull(display.detail)
    }

    @Test
    fun `available and on renders on`() {
        val display = GpuFeatureDisplay.resolve(
            enabled = true,
            availability = available()
        )
        assertEquals(GpuFeatureDisplay.State.ON, display.state)
        assertTrue(display.checked)
        assertTrue(display.toggleEnabled)
    }

    @Test
    fun `a recorded failure renders degraded with its reason`() {
        val display = GpuFeatureDisplay.resolve(
            enabled = true,
            availability = available(),
            degradedReason = "vtest server exited before binding its socket"
        )
        assertEquals(GpuFeatureDisplay.State.DEGRADED, display.state)
        assertEquals("vtest server exited before binding its socket", display.detail)
        assertTrue("the user's persisted intent stays on", display.checked)
        assertTrue(display.toggleEnabled)
    }

    @Test
    fun `a blank reason is not a degradation`() {
        val display = GpuFeatureDisplay.resolve(
            enabled = true,
            availability = available(),
            degradedReason = "   "
        )
        assertEquals(GpuFeatureDisplay.State.ON, display.state)
        assertNull(display.detail)
    }

    @Test
    fun `missing binaries win over an enabled toggle and are unrecoverable here`() {
        val display = GpuFeatureDisplay.resolve(
            enabled = true,
            availability = unavailable(
                VirglHostServer.BINARY_FILE,
                VirglHostServer.LIB_VIRGL_FILE,
                VirglHostServer.LIB_EPOXY_FILE
            ),
            degradedReason = "GPU binaries are not bundled in this build"
        )
        assertEquals(GpuFeatureDisplay.State.UNAVAILABLE, display.state)
        assertFalse("this build cannot honour the persisted on value", display.checked)
        assertFalse("and must not let the user turn it on", display.toggleEnabled)
        assertTrue(display.detail!!.contains(VirglHostServer.BINARY_FILE))
        assertTrue(display.detail!!.contains(VirglHostServer.LIB_VIRGL_FILE))
        assertTrue(display.detail!!.contains(VirglHostServer.LIB_EPOXY_FILE))
    }

    @Test
    fun `missing binaries also report unavailable while the toggle is off`() {
        val display = GpuFeatureDisplay.resolve(
            enabled = false,
            availability = unavailable(VirglHostServer.BINARY_FILE)
        )
        assertEquals(GpuFeatureDisplay.State.UNAVAILABLE, display.state)
        assertFalse(display.checked)
        assertFalse(display.toggleEnabled)
        assertEquals(VirglHostServer.BINARY_FILE, display.detail)
    }

    @Test
    fun `an off toggle beats a stale degradation`() {
        val display = GpuFeatureDisplay.resolve(
            enabled = false,
            availability = available(),
            degradedReason = "left over from the previous run"
        )
        assertEquals(GpuFeatureDisplay.State.OFF, display.state)
        assertNull(display.detail)
    }
}
