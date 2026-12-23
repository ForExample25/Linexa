package com.fem.linexa.domain.workspace

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Web Desktop activation is **intent-only**. These tests pin the canonical
 * resolver independently of VNC's RootFS capability path, including the
 * legacy/defaults-merged states that used to be misread by `desktopEnabled`.
 */
class WebDesktopActivationTest {

    private val intent = WorkspaceCapabilities.ATTR_DESKTOP_INTENT
    private val capability = WorkspaceCapabilities.ATTR_DESKTOP

    @Test
    fun `a fresh Web workspace starts disabled`() {
        assertFalse(WorkspaceCapabilities.webDesktopEnabled(emptyMap(), emptyMap()))
        // A defaults-merged import carries bare false: still not a choice.
        assertFalse(WorkspaceCapabilities.webDesktopEnabled(mapOf("desktop" to false), emptyMap()))
    }

    @Test
    fun `an explicit Web toggle enables activation`() {
        assertTrue(WorkspaceCapabilities.webDesktopEnabled(mapOf("desktop" to true), emptyMap()))
    }

    @Test
    fun `disabling writes a state that resolves back to disabled`() {
        val persisted = mapOf("desktop" to false)
        val attributes = mapOf(intent to "false")
        // Reloading the same row must keep the explicit choice.
        assertFalse(WorkspaceCapabilities.webDesktopEnabled(persisted, attributes))
        assertFalse(WorkspaceCapabilities.webDesktopEnabled(persisted, attributes))
    }

    @Test
    fun `Web activation needs no RootFS desktop capability`() {
        // The capability cache is deliberately ignored: Web mode needs no
        // X11/VNC/desktop packages and takes no `capable` argument.
        assertTrue(
            WorkspaceCapabilities.webDesktopEnabled(
                mapOf("desktop" to true),
                mapOf(capability to "false")
            )
        )
        assertFalse(
            WorkspaceCapabilities.webDesktopEnabled(
                emptyMap(),
                mapOf(capability to "true")
            )
        )
    }

    @Test
    fun `an explicit disabled intent stays disabled`() {
        assertFalse(
            WorkspaceCapabilities.webDesktopEnabled(
                mapOf("desktop" to true),
                mapOf(intent to "false")
            )
        )
    }

    @Test
    fun `legacy imported Web workspaces remain compatible`() {
        // Import persists the defaults-merged toggle map, so a valid explicit
        // activation marker must win over the bare default false.
        assertTrue(
            WorkspaceCapabilities.webDesktopEnabled(
                mapOf("desktop" to false),
                mapOf(intent to "true")
            )
        )
        // The old `desktop.enabled` toggle alias is still recognised.
        assertTrue(
            WorkspaceCapabilities.webDesktopEnabled(
                mapOf("desktop.enabled" to true),
                emptyMap()
            )
        )
    }

    @Test
    fun `VNC activation stays capability driven`() {
        // A toggle cannot conjure a desktop environment.
        assertFalse(
            WorkspaceCapabilities.desktopAvailable(
                mapOf("desktop" to true), emptyMap(), capable = false
            )
        )
        // No explicit choice means auto-detection decides.
        assertTrue(
            WorkspaceCapabilities.desktopAvailable(
                mapOf("desktop" to false), emptyMap(), capable = true
            )
        )
        // An explicit off is still honoured for VNC.
        assertFalse(
            WorkspaceCapabilities.desktopAvailable(
                mapOf("desktop" to false), mapOf(intent to "false"), capable = true
            )
        )
    }
}
