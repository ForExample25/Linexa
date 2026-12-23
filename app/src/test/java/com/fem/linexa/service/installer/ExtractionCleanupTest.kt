package com.fem.linexa.service.installer

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * extraction containment and staging cleanup tests.
 *
 * The audit's defect: a timed-out or uncontained extraction could leave PRoot
 * tracees writing into staging while `failAndCleanUp` deleted it recursively.
 * The typed `ExtractionResult.cleanupAllowed` plus the sibling marker make the
 * deletion decision explicit. These tests assert the policy on real trees:
 * only a proven-contained failure may delete staging.
 */
class ExtractionCleanupTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun staging(): File {
        val dir = File(tmp.newFolder("workspace"), ".staging-rootfs")
        require(dir.mkdirs()) { "could not create $dir" }
        File(dir, "etc").mkdirs()
        File(dir, "etc/passwd").writeText("root:x:0:0:root:/root:/bin/sh\n")
        return dir
    }

    @Test
    fun `proven containment deletes staging`() {
        val staging = staging()
        assertTrue(StagedRootFsInstaller.cleanupStagingAfterFailure(staging, cleanupAllowed = true))
        assertFalse(staging.exists())
    }

    @Test
    fun `unproven containment preserves staging and its contents`() {
        val staging = staging()
        assertFalse(StagedRootFsInstaller.cleanupStagingAfterFailure(staging, cleanupAllowed = false))
        assertTrue(staging.isDirectory)
        assertTrue(File(staging, "etc/passwd").isFile)
    }

    @Test
    fun `a containment unsafe marker preserves staging even when the caller allows cleanup`() {
        val staging = staging()
        val marker = RootfsExtractor.containmentMarkerFor(staging)
        requireNotNull(marker)
        marker.writeText("containment could not be confirmed\n")

        assertFalse(StagedRootFsInstaller.cleanupStagingAfterFailure(staging, cleanupAllowed = true))
        assertTrue(staging.isDirectory)
        assertTrue(marker.exists())
    }

    @Test
    fun `the marker is a sibling of staging and does not live inside it`() {
        val staging = staging()
        val marker = RootfsExtractor.containmentMarkerFor(staging)
        requireNotNull(marker)
        assertTrue(marker.parentFile == staging.parentFile)
        assertFalse(marker.toPath().startsWith(staging.toPath()))
        assertTrue(marker.name.endsWith(RootfsExtractor.CONTAINMENT_UNSAFE_SUFFIX))
    }

    @Test
    fun `typed extraction result distinguishes success from a cleanup unsafe failure`() {
        val success = RootfsExtractor.ExtractionResult(failure = null, cleanupAllowed = true)
        assertTrue(success.succeeded)

        val contained = RootfsExtractor.ExtractionResult(failure = "tar failed", cleanupAllowed = true)
        assertFalse(contained.succeeded)
        assertTrue(contained.cleanupAllowed)

        val uncontained = RootfsExtractor.ExtractionResult(
            failure = "containment could not be confirmed",
            cleanupAllowed = false
        )
        assertFalse(uncontained.succeeded)
        assertFalse(uncontained.cleanupAllowed)
    }
}
