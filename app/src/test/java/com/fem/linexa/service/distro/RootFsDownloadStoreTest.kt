package com.fem.linexa.service.distro

import com.fem.linexa.domain.distro.ChecksumFormat
import java.io.File
import java.security.MessageDigest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Durable-store contract for downloaded RootFS archives.
 *
 * These tests use the real filesystem (TemporaryFolder), not a mocked store:
 * the defects being guarded against are *file lifecycle* defects — a completed
 * archive vanishing with a workspace, a truncated file being offered for
 * reuse, a cancel deleting a validated artifact, or a new app process being
 * unable to find yesterday's download.
 */
class RootFsDownloadStoreTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var root: File
    private lateinit var store: RootFsDownloadStore

    private val request = RootFsArchiveRequest(
        distroId = "debian",
        displayName = "Debian",
        version = "12",
        architecture = "arm64-v8a",
        downloadUrl = "https://example.test/debian-12-rootfs.tar.gz",
        checksumUrl = "https://example.test/SHA256SUMS",
        checksumFormat = ChecksumFormat.MULTI_HASH_LIST,
        checksumLookupName = "debian-12-rootfs.tar.gz"
    )

    @Before
    fun setUp() {
        root = tmp.newFolder("rootfs-downloads")
        store = RootFsDownloadStore(root)
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }

    private fun commitValid(
        archiveRequest: RootFsArchiveRequest = request,
        bytes: ByteArray = "valid archive bytes".toByteArray()
    ): String {
        val identity = store.identityFor(archiveRequest)
        store.begin(archiveRequest)
        val active = store.activeFile(identity)
        active.writeBytes(bytes)
        val committed = store.commit(
            identity = identity,
            activeFile = active,
            sha256 = sha256(bytes),
            expectedSha256 = sha256(bytes),
            totalBytes = bytes.size.toLong()
        )
        assertNotNull("a matching checksum must publish the archive", committed)
        return identity
    }

    @Test
    fun aCompletedArchiveIsDurableAcrossStoreInstances() {
        val identity = commitValid()
        val record = store.findReady(identity)
        assertNotNull(record)
        assertEquals(RootFsArchiveState.READY_TO_INSTALL, record!!.state)
        assertTrue(record.checksumVerified)
        assertEquals(sha256("valid archive bytes".toByteArray()), record.actualSha256)
        assertTrue("archive must live in completed/", record.localPath!!.contains("/completed/"))
        assertTrue(File(record.localPath!!).isFile)

        // A fresh instance over the same root models the next app process.
        val reopened = RootFsDownloadStore(root)
        val again = reopened.findReady(identity)
        assertNotNull("a completed archive must survive process death", again)
        assertEquals(record.localPath, again!!.localPath)
    }

    @Test
    fun findReadyRejectsAMissingOrTruncatedFile() {
        val identity = commitValid()
        val record = store.findReady(identity)!!
        val file = File(record.localPath!!)

        file.writeBytes(ByteArray(3))
        assertNull(
            "a file whose size no longer matches the record is not reusable",
            store.findReady(identity)
        )

        file.delete()
        assertNull("a missing file is not reusable", store.findReady(identity))
    }

    @Test
    fun identitySeparatesVersionArchitectureAndSource() {
        val base = store.identityFor(request)
        val otherVersion = store.identityFor(request.copy(version = "13"))
        val otherArch = store.identityFor(request.copy(architecture = "x86_64"))
        val otherUrl = store.identityFor(
            request.copy(downloadUrl = "https://mirror.test/debian-12-rootfs.tar.gz")
        )
        val otherDistro = store.identityFor(request.copy(distroId = "ubuntu"))

        assertNotEquals(base, otherVersion)
        assertNotEquals(base, otherArch)
        assertNotEquals(base, otherUrl)
        assertNotEquals(base, otherDistro)
        assertEquals(
            "the identity must be stable for identical source identity",
            base,
            RootFsDownloadStore(root).identityFor(request)
        )
    }

    @Test
    fun beginKeepsPartialBytesForRangeResume() {
        val identity = store.identityFor(request)
        val partial = store.activeFile(identity)
        partial.writeBytes(ByteArray(128) { 7 })
        store.sidecarFile(identity).writeText("etag")

        val record = store.begin(request)

        assertEquals("begin must not truncate the resumable partial", 128L, partial.length())
        assertEquals(128L, record.bytesDownloaded)
        assertEquals(RootFsArchiveState.DOWNLOADING, record.state)
        assertTrue("the validator sidecar must survive begin()", store.sidecarFile(identity).exists())
    }

    @Test
    fun cancellingADownloadDeletesOnlyThePartial() {
        val identity = commitValid()
        val completed = File(store.findReady(identity)!!.localPath!!)
        assertTrue(completed.isFile)

        // A "download again" leaves the old completed file in place while a
        // new partial is being transferred.
        store.activeFile(identity).writeBytes(ByteArray(64))
        store.cancelActive(identity)

        assertFalse("cancel must delete the unfinished bytes", store.activeFile(identity).exists())
        assertTrue(
            "cancel must never delete a validated archive",
            completed.isFile
        )
        assertNotNull(
            "the validated archive must stay offerable after an unrelated transfer is cancelled",
            store.findReady(identity)
        )
    }

    @Test
    fun invalidateRemovesThePoisonedArchiveAndMarksItFailed() {
        val identity = commitValid()
        val completed = File(store.findReady(identity)!!.localPath!!)

        store.invalidate(identity, "not a rootfs archive")

        assertFalse(completed.exists())
        assertNull(store.findReady(identity))
        val record = store.readRecord(identity)
        assertEquals(RootFsArchiveState.FAILED, record?.state)
        assertEquals("not a rootfs archive", record?.error)
    }

    @Test
    fun aChecksumMismatchNeverPublishesTheArchive() {
        val identity = store.identityFor(request)
        store.begin(request)
        val active = store.activeFile(identity)
        active.writeBytes("tampered".toByteArray())

        val committed = store.commit(
            identity = identity,
            activeFile = active,
            sha256 = sha256("tampered".toByteArray()),
            expectedSha256 = sha256("expected".toByteArray()),
            totalBytes = "tampered".length.toLong()
        )

        assertNull("a mismatched archive must never become READY_TO_INSTALL", committed)
        assertNull(store.findReady(identity))
        assertFalse(store.activeFile(identity).exists())
        assertEquals(RootFsArchiveState.FAILED, store.readRecord(identity)?.state)
    }

    @Test
    fun aFailedFreshTransferDoesNotHideThePreviousArchiveEvenIfItsSizeChanged() {
        val identity = commitValid()
        val record = store.findReady(identity)!!
        val completed = File(record.localPath!!)

        // Model "download again" against a changed upstream total: the
        // transfer's expected size moves, the completed artifact's does not.
        store.begin(request)
        store.recordProgress(identity, 3L, totalBytes = 9_999L)
        store.markState(identity, RootFsArchiveState.INTERRUPTED, "network lost")

        val reusable = store.findReady(identity)
        assertNotNull("the earlier validated archive must remain offerable", reusable)
        assertEquals(completed.length(), reusable!!.completedBytes ?: -1L)
        assertEquals(
            "the transfer's new expectation must not be mistaken for the archive's size",
            9_999L,
            reusable.expectedBytes
        )
        assertEquals(completed, store.completedFileFor(reusable))
    }

    @Test
    fun aChecksumMismatchOnDownloadAgainKeepsThePreviousArchiveReusable() {
        val identity = commitValid()
        val previous = store.findReady(identity)!!

        store.begin(request)
        val active = store.activeFile(identity)
        active.writeBytes("tampered".toByteArray())
        val committed = store.commit(
            identity = identity,
            activeFile = active,
            sha256 = sha256("tampered".toByteArray()),
            expectedSha256 = sha256("different".toByteArray()),
            totalBytes = "tampered".length.toLong()
        )

        assertNull("bad bytes must never be published", committed)
        assertFalse("the bad partial must be discarded", store.activeFile(identity).exists())
        val reusable = store.findReady(identity)
        assertNotNull(
            "the previously validated archive must stay usable after a bad fresh transfer",
            reusable
        )
        assertEquals(previous.localPath, reusable!!.localPath)
        assertEquals(RootFsArchiveState.FAILED, reusable.state)
        assertEquals("the failure must stay visible as diagnostics", "Downloaded archive failed SHA-256 validation", reusable.error)
    }

    @Test
    fun deleteArchiveRemovesOnlyTheRequestedIdentity() {
        val debian = commitValid()
        val ubuntuRequest = request.copy(
            distroId = "ubuntu",
            displayName = "Ubuntu",
            version = "22.04",
            downloadUrl = "https://example.test/ubuntu-22.04-rootfs.tar.gz"
        )
        val ubuntu = commitValid(ubuntuRequest)

        store.deleteArchive(debian)

        assertNull(store.findReady(debian))
        assertNull(store.readRecord(debian))
        assertNotNull(store.findReady(ubuntu))
    }

    @Test
    fun aCompletedArchiveWithNoPublishedChecksumIsStillReusable() {
        val identity = store.identityFor(request)
        store.begin(request)
        val active = store.activeFile(identity)
        active.writeBytes("unverified but complete".toByteArray())
        val committed = store.commit(
            identity = identity,
            activeFile = active,
            sha256 = sha256("unverified but complete".toByteArray()),
            expectedSha256 = null,
            totalBytes = "unverified but complete".length.toLong()
        )

        assertNotNull(committed)
        assertFalse(committed!!.checksumVerified)
        val ready = store.findReady(identity)
        assertNotNull("an honestly-unverified archive is still installable", ready)
        assertFalse(ready!!.checksumVerified)
        assertNull(
            "the flow must not claim a verification that never happened",
            ready.expectedSha256
        )
    }
}
