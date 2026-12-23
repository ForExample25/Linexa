package com.fem.linexa.ui.screens.workspace

import com.fem.linexa.domain.workspace.DistroInfo
import com.fem.linexa.domain.workspace.RuntimeConfig
import com.fem.linexa.domain.workspace.TerminalSettings
import com.fem.linexa.domain.workspace.WorkspaceMetadata
import com.fem.linexa.domain.workspace.WorkspaceReadiness
import com.fem.linexa.domain.workspace.WorkspaceStatus
import com.fem.linexa.service.rootfs.RootFsDescriptor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/**
 *  (NAV-) — the cheap/expensive split of the workspace-detail
 * derivation.
 *
 * The expensive half walks the rootfs, validates the launch and probes the
 * desktop capability. The property that matters is: a Room emission that cannot
 * change any of those answers must NOT pay for them, while every input that can
 * change them must invalidate the memo. Both directions are tested here,
 * because a cache that never invalidates is as wrong as one that never hits.
 */
class WorkspaceDetailDerivationTest {

    private fun metadata(
        status: WorkspaceStatus = WorkspaceStatus.Ready,
        attributes: Map<String, String> = mapOf("k" to "v"),
        toggles: Map<String, Boolean> = mapOf("desktop" to false),
        displayName: String = "Test",
        lastLaunchedAt: Long? = null
    ) = WorkspaceMetadata(
        id = "ws-1",
        status = status,
        distro = DistroInfo(name = "alpine", version = "3.20", arch = "aarch64"),
        displayName = displayName,
        avatarLetter = "T",
        avatarColorHex = "#FF8800",
        rootfsPath = "/data/ws",
        createdAt = 1L,
        lastLaunchedAt = lastLaunchedAt,
        runtimeConfig = RuntimeConfig(),
        terminalSettings = TerminalSettings(),
        featureToggles = toggles,
        attributes = attributes
    )

    private fun readyFacts(label: String = "12 MB") = WorkspaceDetailFacts.Ready(
        storageUsedLabel = label,
        storageUsedFraction = 0.04f,
        readiness = WorkspaceReadiness.Ready,
        descriptor = RootFsDescriptor(metadata = null, archiveFormat = null),
        desktopEnabled = false
    )

    private fun notReadyFacts() = WorkspaceDetailFacts.NotReady(
        storageUsedLabel = "0 B",
        storageUsedFraction = 0f,
        readiness = WorkspaceReadiness.Blocked("gone", canRetry = true),
        diagnostics = "=== Linexa Error Report ===",
        logPath = null
    )

    @Test
    fun anUnrelatedEmissionReusesTheDerivation() {
        val cache = WorkspaceDetailFactsCache()
        var computed = 0
        val row = metadata()

        repeat(5) {
            cache.get(WorkspaceDetailKey.of(row)) {
                computed++
                readyFacts()
            }
        }

        assertEquals("the expensive derivation must run once", 1, computed)
        assertEquals(1, cache.computations)
        assertEquals(4, cache.reuseCount)
    }

    @Test
    fun aColumnTheDerivationDoesNotReadDoesNotInvalidate() {
        val cache = WorkspaceDetailFactsCache()
        var computed = 0
        val before = metadata(displayName = "Before", lastLaunchedAt = 10L)
        val after = metadata(displayName = "After", lastLaunchedAt = 99L)

        cache.get(WorkspaceDetailKey.of(before)) { computed++; readyFacts() }
        cache.get(WorkspaceDetailKey.of(after)) { computed++; readyFacts("99 MB") }

        assertEquals("display name / launch time must not walk the rootfs", 1, computed)
        assertEquals(1, cache.computations)
    }

    @Test
    fun anAttributeWriteInvalidates() {
        val cache = WorkspaceDetailFactsCache()
        var computed = 0
        val before = metadata(attributes = mapOf("k" to "v"))
        val after = metadata(attributes = mapOf("k" to "v2"))

        cache.get(WorkspaceDetailKey.of(before)) { computed++; readyFacts() }
        cache.get(WorkspaceDetailKey.of(after)) { computed++; readyFacts("13 MB") }

        assertEquals(2, computed)
    }

    @Test
    fun aToggleWriteInvalidates() {
        val cache = WorkspaceDetailFactsCache()
        var computed = 0
        val before = metadata(toggles = mapOf("desktop" to false))
        val after = metadata(toggles = mapOf("desktop" to true))

        cache.get(WorkspaceDetailKey.of(before)) { computed++; readyFacts() }
        cache.get(WorkspaceDetailKey.of(after)) { computed++; readyFacts() }

        assertEquals(2, computed)
    }

    @Test
    fun aStatusChangeInvalidates() {
        val cache = WorkspaceDetailFactsCache()
        var computed = 0

        cache.get(WorkspaceDetailKey.of(metadata(status = WorkspaceStatus.Ready))) {
            computed++
            readyFacts()
        }
        cache.get(WorkspaceDetailKey.of(metadata(status = WorkspaceStatus.Broken("gone")))) {
            computed++
            notReadyFacts()
        }

        assertEquals(2, computed)
    }

    @Test
    fun aChangedBrokenReasonInvalidates() {
        // The reason IS the diagnosis text. Same branch, same maps, different
        // reason must not reuse the previous report.
        val first = WorkspaceDetailKey.of(metadata(status = WorkspaceStatus.Broken("rootfs missing")))
        val second = WorkspaceDetailKey.of(metadata(status = WorkspaceStatus.Broken("shell is not executable")))

        assertNotEquals(first, second)
    }

    @Test
    fun aBrokenWorkspaceRenameInvalidatesTheReport() {
        // The persisted diagnosis quotes the display name; reusing a report
        // that names the old workspace would be a stale, user-visible lie.
        val first = WorkspaceDetailKey.of(
            metadata(status = WorkspaceStatus.Broken("gone"), displayName = "Old name")
        )
        val second = WorkspaceDetailKey.of(
            metadata(status = WorkspaceStatus.Broken("gone"), displayName = "New name")
        )

        assertNotEquals(first, second)
    }

    @Test
    fun installProgressIsAGenuineDiskChangeAndInvalidates() {
        val cache = WorkspaceDetailFactsCache()
        var computed = 0

        cache.get(WorkspaceDetailKey.of(metadata(status = WorkspaceStatus.Importing(0.10f)))) {
            computed++
            notReadyFacts()
        }
        cache.get(WorkspaceDetailKey.of(metadata(status = WorkspaceStatus.Importing(0.42f)))) {
            computed++
            notReadyFacts()
        }

        assertEquals("the rootfs is being written; the disk facts must follow", 2, computed)
    }

    @Test
    fun progressNoiseBelowPermilleDoesNotInvalidate() {
        val a = WorkspaceDetailKey.of(metadata(status = WorkspaceStatus.Importing(0.10001f)))
        val b = WorkspaceDetailKey.of(metadata(status = WorkspaceStatus.Importing(0.10004f)))

        assertEquals("sub-permille float noise must not re-walk the disk", a, b)
        assertNotEquals(a, WorkspaceDetailKey.of(metadata(status = WorkspaceStatus.Importing(0.2f))))
    }

    @Test
    fun readinessFlavourIsPartOfTheKey() {
        // `Installed` and `Ready` both check the disk, but a transition between
        // them is a real launch-state change and must be reflected.
        assertNotEquals(
            WorkspaceDetailKey.of(metadata(status = WorkspaceStatus.Installed)),
            WorkspaceDetailKey.of(metadata(status = WorkspaceStatus.Ready))
        )
    }
}
