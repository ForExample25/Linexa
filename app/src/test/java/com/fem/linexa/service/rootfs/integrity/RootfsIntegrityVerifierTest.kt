package com.fem.linexa.service.rootfs.integrity

import java.io.File
import java.nio.file.Files
import java.nio.file.Paths
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Verification levels and difference detection for manifest v1.
 */
class RootfsIntegrityVerifierTest {

    @get:Rule
    val temporary = TemporaryFolder()

    private lateinit var workspace: File
    private lateinit var rootfs: File
    private lateinit var manager: RootfsIntegrityManager

    @Before
    fun setUp() {
        workspace = temporary.newFolder("ws")
        rootfs = File(workspace, "rootfs").apply { mkdirs() }
        writeGuestFile(rootfs, "etc/passwd", "root:x:0:0:root:/root:/bin/sh\n")
        writeGuestFile(rootfs, "etc/group", "root:x:0:\n")
        writeGuestFile(rootfs, "etc/linexa/config", "managed=1\n")
        setMode(File(rootfs, "etc/passwd"), "rw-r--r--")
        manager = RootfsIntegrityManager(workspace)
        assertTrue(manager.captureTestRootfs("ws-1", rootfs) is RootfsIntegrityManager.CaptureResult.Success)
    }

    @Test
    fun `fresh capture verifies as valid and trusted`() {
        val verification = manager.verifyTestRootfs("ws-1", rootfs)
        assertEquals(VerificationLevel.VALID, verification.level)
        assertTrue(verification.trustedBaseline)
        assertTrue(verification.isTrusted)
        assertTrue(verification.coverageComplete)
        assertTrue(verification.recoveryPermitted)
        assertTrue(verification.launchPermitted)
        assertTrue(verification.generationId!!.startsWith("gen-"))
        assertTrue(verification.differences.isEmpty())
    }

    @Test
    fun `modified managed file is reported`() {
        writeGuestFile(rootfs, "etc/passwd", "root:x:0:0:root:/root:/bin/bash\n")
        val verification = manager.verifyTestRootfs("ws-1", rootfs)
        assertEquals(VerificationLevel.MODIFIED, verification.level)
        assertEquals(listOf("etc/passwd"), verification.paths(DifferenceKind.MODIFIED_MANAGED_FILE))
        assertTrue(verification.recoveryPermitted)
    }

    /**
     *  regression: `WorkspaceNetworkProvisioner` rewrites
     * `/etc/hosts` (content and, before the mode fix, permissions) on every
     * start. A mutable runtime file must not turn the whole rootfs MODIFIED.
     */
    @Test
    fun `runtime rewrite of the mutable hosts file stays valid`() {
        writeGuestFile(rootfs, "etc/hosts", "127.0.0.1 localhost\n")
        setMode(File(rootfs, "etc/hosts"), "rw-r--r--")
        recapture()

        writeGuestFile(
            rootfs,
            "etc/hosts",
            "# BEGIN Linexa managed entries\n127.0.0.1 localhost\n# END Linexa managed entries"
        )
        setMode(File(rootfs, "etc/hosts"), "rw-------")

        val verification = manager.verifyTestRootfs("ws-1", rootfs)
        assertEquals(VerificationLevel.VALID, verification.level)
        assertTrue("mutable hosts drift must not be a difference", verification.differences.isEmpty())
        assertTrue(verification.trustedBaseline)
    }

    @Test
    fun `missing managed file is reported`() {
        assertTrue(File(rootfs, "etc/passwd").delete())
        val verification = manager.verifyTestRootfs("ws-1", rootfs)
        assertEquals(VerificationLevel.MODIFIED, verification.level)
        assertEquals(listOf("etc/passwd"), verification.paths(DifferenceKind.MISSING_MANAGED_FILE))
    }

    @Test
    fun `added file in a closed managed directory is reported`() {
        writeGuestFile(rootfs, "etc/linexa/injected", "unexpected\n")
        val verification = manager.verifyTestRootfs("ws-1", rootfs)
        assertEquals(VerificationLevel.MODIFIED, verification.level)
        assertEquals(
            listOf("etc/linexa/injected"),
            verification.paths(DifferenceKind.ADDED_MANAGED_FILE)
        )
    }

    @Test
    fun `symlink target change and external escape are reported`() {
        Files.createSymbolicLink(File(rootfs, "etc/link").toPath(), Paths.get("passwd"))
        recapture()

        Files.delete(File(rootfs, "etc/link").toPath())
        Files.createSymbolicLink(
            File(rootfs, "etc/link").toPath(),
            Paths.get("../../../../../../etc/hostname")
        )
        val verification = manager.verifyTestRootfs("ws-1", rootfs)
        assertEquals(VerificationLevel.MODIFIED, verification.level)
        assertTrue(DifferenceKind.SYMLINK_TARGET_CHANGED in verification.kinds())
        assertTrue(DifferenceKind.EXTERNAL_SYMLINK in verification.kinds())
        assertFalse("unsafe symlink must not permit recovery", verification.recoveryPermitted)
    }

    @Test
    fun `replaced ancestor symlink cannot redirect hashing outside the rootfs`() {
        val outside = temporary.newFolder("outside")
        // The outside copy is byte-identical. If verification followed the
        // replaced ancestor it would hash this file and report VALID.
        File(outside, "passwd").writeText("root:x:0:0:root:/root:/bin/sh\n")
        File(outside, "group").writeText("root:x:0:\n")
        File(outside, "linexa").mkdirs()
        File(outside, "linexa/config").writeText("managed=1\n")

        Files.move(
            File(rootfs, "etc").toPath(),
            File(rootfs, "etc-real").toPath()
        )
        Files.createSymbolicLink(File(rootfs, "etc").toPath(), outside.toPath())

        val verification = manager.verifyTestRootfs("ws-1", rootfs)
        assertEquals(VerificationLevel.MODIFIED, verification.level)
        assertTrue(verification.paths(DifferenceKind.FILE_TYPE_CHANGED).contains("etc"))
        assertTrue(verification.paths(DifferenceKind.MISSING_MANAGED_FILE).contains("etc/passwd"))
        assertTrue(verification.paths(DifferenceKind.MODIFIED_MANAGED_FILE).isEmpty())
        assertFalse(verification.isTrusted)
    }

    @Test
    fun `file type change is reported`() {
        val passwd = File(rootfs, "etc/passwd")
        assertTrue(passwd.delete())
        assertTrue(passwd.mkdir())
        val verification = manager.verifyTestRootfs("ws-1", rootfs)
        assertEquals(VerificationLevel.MODIFIED, verification.level)
        assertEquals(listOf("etc/passwd"), verification.paths(DifferenceKind.FILE_TYPE_CHANGED))
    }

    @Test
    fun `permission change on a managed path is reported`() {
        setMode(File(rootfs, "etc/passwd"), "rw-------")
        val verification = manager.verifyTestRootfs("ws-1", rootfs)
        assertEquals(VerificationLevel.MODIFIED, verification.level)
        assertEquals(listOf("etc/passwd"), verification.paths(DifferenceKind.PERMISSION_CHANGED))
    }

    @Test
    fun `non canonical manifest bytes are rejected`() {
        val bytes = manager.store.manifestFile.readBytes()
        val text = String(bytes)
        val edited = text.replace("\"schemaVersion\": 1", "\"schemaVersion\":1")
        assertTrue("expected a canonical field to edit", edited != text)
        manager.store.manifestFile.writeText(edited)

        val verification = manager.verifyTestRootfs("ws-1", rootfs)
        assertEquals(VerificationLevel.MANIFEST_INVALID, verification.level)
        assertTrue(DifferenceKind.NON_CANONICAL in verification.kinds())
        assertFalse(verification.recoveryPermitted)
    }

    @Test
    fun `corrupt manifest is invalid`() {
        manager.store.manifestFile.writeText("{ not json")
        val verification = manager.verifyTestRootfs("ws-1", rootfs)
        assertEquals(VerificationLevel.MANIFEST_INVALID, verification.level)
        assertTrue(DifferenceKind.MANIFEST_CORRUPT in verification.kinds())
    }

    @Test
    fun `newer schema is unsupported and still launchable`() {
        manager.store.manifestFile.writeText(
            """{"schema":"linexa.rootfs.manifest","schemaVersion":99}"""
        )
        val verification = manager.verifyTestRootfs("ws-1", rootfs)
        assertEquals(VerificationLevel.VERIFICATION_UNSUPPORTED, verification.level)
        assertTrue(verification.launchPermitted)
        assertFalse(verification.recoveryPermitted)
        assertFalse(verification.isTrusted)
    }

    @Test
    fun `tampered anchor is rejected`() {
        val anchor = manager.store.anchorFile.readText()
        val tampered = anchor.replace(
            Regex("\"manifestSha256\": \"[0-9a-f]{64}\""),
            "\"manifestSha256\": \"" + "0".repeat(64) + "\""
        )
        assertTrue("anchor digest field not found", tampered != anchor)
        manager.store.anchorFile.writeText(tampered)

        val verification = manager.verifyTestRootfs("ws-1", rootfs)
        assertEquals(VerificationLevel.MANIFEST_INVALID, verification.level)
        assertTrue(DifferenceKind.ANCHOR_MISMATCH in verification.kinds())
    }

    @Test
    fun `missing anchor is rejected`() {
        assertTrue(manager.store.anchorFile.delete())
        val verification = manager.verifyTestRootfs("ws-1", rootfs)
        assertEquals(VerificationLevel.MANIFEST_INVALID, verification.level)
        assertTrue(DifferenceKind.ANCHOR_MISSING in verification.kinds())
    }

    @Test
    fun `manifest missing with a generation record is not legacy`() {
        assertTrue(manager.store.manifestFile.delete())
        val verification = manager.verifyTestRootfs("ws-1", rootfs)
        assertEquals(VerificationLevel.MANIFEST_MISSING, verification.level)
        assertTrue(verification.launchPermitted)
        assertFalse(verification.trustedBaseline)
    }

    @Test
    fun `workspace without integrity state is legacy unmanaged and usable`() {
        val legacyWorkspace = temporary.newFolder("legacy-ws")
        val legacyRoot = File(legacyWorkspace, "rootfs").apply { mkdirs() }
        writeGuestFile(legacyRoot, "etc/passwd", "root\n")
        val legacyManager = RootfsIntegrityManager(legacyWorkspace)
        val verification = legacyManager.verifyTestRootfs("legacy-ws", legacyRoot)
        assertEquals(VerificationLevel.LEGACY_UNMANAGED, verification.level)
        assertTrue(verification.launchPermitted)
        assertFalse(verification.trustedBaseline)
        assertFalse(verification.recoveryPermitted)
    }

    @Test
    fun `empty rootfs is incomplete rather than legacy`() {
        val emptyWorkspace = temporary.newFolder("empty-ws")
        val emptyRoot = File(emptyWorkspace, "rootfs").apply { mkdirs() }
        val emptyManager = RootfsIntegrityManager(emptyWorkspace)
        val verification = emptyManager.verifyTestRootfs("empty-ws", emptyRoot)
        assertEquals(VerificationLevel.INCOMPLETE, verification.level)
        assertFalse(verification.launchPermitted)
    }

    @Test
    fun `manifest from another workspace is never trusted`() {
        val verification = manager.verifyTestRootfs("ws-2", rootfs)
        assertEquals(VerificationLevel.INCOMPLETE, verification.level)
        assertTrue(DifferenceKind.GENERATION_MISMATCH in verification.kinds())
        assertFalse(verification.trustedBaseline)
    }

    @Test
    fun `forged hard link group over independent files is reported`() {
        val read = manager.store.readManifest()
        assertTrue(read is RootfsIntegrityStore.ManifestRead.Valid)
        val manifest = (read as RootfsIntegrityStore.ManifestRead.Valid).manifest
        val forged = manifest.copy(
            baseline = manifest.baseline.copy(
                entries = manifest.baseline.entries.map { entry ->
                    if (entry.path == "etc/passwd" || entry.path == "etc/group") {
                        entry.copy(type = EntryType.HARD_LINK, hardLinkGroup = "h1")
                    } else {
                        entry
                    }
                }
            )
        )
        val written = manager.store.writeManifest(forged)
        assertTrue(written is RootfsIntegrityStore.WriteResult.Success)
        val generation = manager.generation("ws-1")
        assertTrue(generation is GenerationRead.Valid)
        val record = (generation as GenerationRead.Valid).record
        assertNull(
            manager.store.writeGeneration(
                record.copy(
                    manifestSha256 = (written as RootfsIntegrityStore.WriteResult.Success).sha256,
                    manifestSize = written.size
                )
            )
        )

        val verification = manager.verifyTestRootfs("ws-1", rootfs)
        assertEquals(VerificationLevel.MODIFIED, verification.level)
        assertTrue(DifferenceKind.HARD_LINK_CHANGED in verification.kinds())
    }

    @Test
    fun `special file is excluded from verification`() {
        val fifo = File(rootfs, "etc/runtime.fifo")
        assumeTrue("mkfifo is unavailable", createFifo(fifo))
        recapture()
        val verification = manager.verifyTestRootfs("ws-1", rootfs)
        assertEquals(VerificationLevel.VALID, verification.level)
    }

    @Test
    fun `special file replaced by a regular file is reported`() {
        val fifo = File(rootfs, "etc/runtime.fifo")
        assumeTrue("mkfifo is unavailable", createFifo(fifo))
        recapture()

        assertTrue(fifo.delete())
        writeGuestFile(rootfs, "etc/runtime.fifo", "no longer a fifo\n")
        val verification = manager.verifyTestRootfs("ws-1", rootfs)
        assertEquals(VerificationLevel.MODIFIED, verification.level)
        assertEquals(
            listOf("etc/runtime.fifo"),
            verification.paths(DifferenceKind.SPECIAL_FILE_CHANGED)
        )
        assertTrue(verification.recoveryPermitted)
    }

    private fun recapture() {
        val result = manager.captureTestRootfs(
            "ws-1",
            rootfs,
            source = GenerationSource.REPLACEMENT
        )
        assertTrue("recapture failed: $result", result is RootfsIntegrityManager.CaptureResult.Success)
    }

    private fun createFifo(file: File): Boolean = try {
        file.parentFile?.mkdirs()
        ProcessBuilder("mkfifo", file.absolutePath).redirectErrorStream(true).start().waitFor() == 0
    } catch (_: Exception) {
        false
    }
}
