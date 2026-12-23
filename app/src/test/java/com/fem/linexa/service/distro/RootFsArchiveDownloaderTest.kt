package com.fem.linexa.service.distro

import com.fem.linexa.domain.distro.ChecksumFormat
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.Mockito

/**
 * Transport contract for [RootFsArchiveDownloader], the one implementation
 * shared by the foreground service and the in-process fallback.
 *
 * The important property is that "reuse" is decided by the durable store's
 * validated record, not by a filename: a corrupt/truncated completed file must
 * cause a fresh transfer, while a valid one must not touch the network at all.
 */
class RootFsArchiveDownloaderTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var store: RootFsDownloadStore
    private lateinit var hub: RootFsDownloadHub

    private val request = RootFsArchiveRequest(
        distroId = "debian",
        displayName = "Debian",
        version = "12",
        architecture = "arm64-v8a",
        downloadUrl = "https://example.test/debian-12-rootfs.tar.gz",
        checksumUrl = null,
        checksumFormat = ChecksumFormat.NONE,
        checksumLookupName = "debian-12-rootfs.tar.gz"
    )

    @Before
    fun setUp() {
        store = RootFsDownloadStore(tmp.newFolder("rootfs-downloads"))
        hub = RootFsDownloadHub()
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }

    private fun commitValid(bytes: ByteArray = "old archive".toByteArray()): String {
        val identity = store.identityFor(request)
        store.begin(request)
        val active = store.activeFile(identity)
        active.writeBytes(bytes)
        store.commit(
            identity = identity,
            activeFile = active,
            sha256 = sha256(bytes),
            expectedSha256 = null,
            totalBytes = bytes.size.toLong()
        )
        return identity
    }

    private fun downloaderWith(transport: DistroDownloader): RootFsArchiveDownloader =
        RootFsArchiveDownloader(
            store = store,
            downloader = transport,
            checksumResolver = Mockito.mock(ChecksumResolver::class.java),
            hub = hub
        )

    private class SuccessTransport(private val bytes: ByteArray) : DistroDownloader {
        var calls = 0
        override suspend fun download(
            url: String,
            destination: File,
            onProgress: suspend (Long, Long?) -> Unit
        ): DownloadResult {
            calls++
            destination.writeBytes(bytes)
            onProgress(bytes.size.toLong(), bytes.size.toLong())
            return DownloadResult.Success(destination, sha256(bytes))
        }

        private fun sha256(value: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(value)
                .joinToString("") { "%02x".format(it) }
    }

    private class FailureTransport(
        private val partialBytes: ByteArray?,
        private val reason: String = "network unavailable"
    ) : DistroDownloader {
        var calls = 0
        override suspend fun download(
            url: String,
            destination: File,
            onProgress: suspend (Long, Long?) -> Unit
        ): DownloadResult {
            calls++
            partialBytes?.let {
                destination.writeBytes(it)
                onProgress(it.size.toLong(), 4096L)
            }
            return DownloadResult.Failure(reason)
        }
    }

    @Test
    fun aValidatedArchiveIsReusedWithoutCallingTheNetwork() = runBlocking {
        val identity = commitValid("old archive".toByteArray())
        val transport = SuccessTransport("fresh archive".toByteArray())

        val outcome = downloaderWith(transport).download(request)

        assertTrue(outcome is RootFsDownloadHub.Outcome.Success)
        outcome as RootFsDownloadHub.Outcome.Success
        assertTrue("a validated archive must be reused", outcome.reused)
        assertEquals("old archive", outcome.file.readText())
        assertEquals("reuse must not touch the network", 0, transport.calls)
        assertEquals(RootFsArchiveState.READY_TO_INSTALL, store.readRecord(identity)?.state)
    }

    @Test
    fun theHubOutcomeIsAwaitableByIdentity() = runBlocking {
        val identity = commitValid()
        val expected = downloaderWith(SuccessTransport(ByteArray(0))).download(request)

        val awaited = hub.await(identity)

        assertTrue(expected is RootFsDownloadHub.Outcome.Success)
        assertTrue(awaited is RootFsDownloadHub.Outcome.Success)
        assertEquals(
            (expected as RootFsDownloadHub.Outcome.Success).file.absolutePath,
            (awaited as RootFsDownloadHub.Outcome.Success).file.absolutePath
        )
    }

    @Test
    fun forceReplacesTheReusableArchiveOnlyAfterTheNewBytesValidate() = runBlocking {
        val identity = commitValid("old archive".toByteArray())
        val transport = SuccessTransport("fresh archive".toByteArray())

        val outcome = downloaderWith(transport).download(request, force = true)

        assertTrue(outcome is RootFsDownloadHub.Outcome.Success)
        outcome as RootFsDownloadHub.Outcome.Success
        assertFalse("force must perform a fresh transfer", outcome.reused)
        assertEquals("fresh archive", outcome.file.readText())
        assertEquals(1, transport.calls)
        val record = store.findReady(identity)
        assertNotNull(record)
        assertEquals("fresh archive".length.toLong(), record!!.bytesDownloaded)
    }

    @Test
    fun aTruncatedCompletedArchiveIsNotReused() = runBlocking {
        val identity = commitValid("old archive".toByteArray())
        val completed = File(store.findReady(identity)!!.localPath!!)
        completed.writeBytes(ByteArray(2))
        val transport = FailureTransport(partialBytes = null)

        val outcome = downloaderWith(transport).download(request)

        assertTrue(outcome is RootFsDownloadHub.Outcome.Failure)
        assertEquals("a rejected archive must trigger a real download", 1, transport.calls)
    }

    @Test
    fun aFailedDownloadAgainLeavesThePreviousValidatedArchiveReusable() = runBlocking {
        val identity = commitValid("old archive".toByteArray())
        val transport = FailureTransport(partialBytes = ByteArray(24) { 9 })

        val outcome = downloaderWith(transport).download(request, force = true)

        assertTrue(outcome is RootFsDownloadHub.Outcome.Failure)
        val reusable = store.findReady(identity)
        assertNotNull(
            "a failed fresh transfer must not hide the archive that was already validated",
            reusable
        )
        assertEquals("old archive", store.completedFileFor(reusable!!)!!.readText())
    }

    @Test
    fun aTransferFailureKeepsTheResumablePartial() = runBlocking {
        val identity = store.identityFor(request)
        val transport = FailureTransport(partialBytes = ByteArray(32) { 3 })

        val outcome = downloaderWith(transport).download(request)

        assertTrue(outcome is RootFsDownloadHub.Outcome.Failure)
        assertEquals(32L, store.activeFile(identity).length())
        assertEquals(
            "resumable bytes must be marked INTERRUPTED, not discarded",
            RootFsArchiveState.INTERRUPTED,
            store.readRecord(identity)?.state
        )
    }

    @Test
    fun anExplicitCancelDiscardsThePartialInsteadOfPublishingIt() = runBlocking {
        val identity = store.identityFor(request)
        store.begin(request)
        store.activeFile(identity).writeBytes(ByteArray(16))
        store.cancelActive(identity)

        assertFalse(store.activeFile(identity).exists())
        assertEquals(RootFsArchiveState.CANCELLED, store.readRecord(identity)?.state)
    }

    @Test
    fun anInlineCatalogDigestIsVerifiedAndRecorded() = runBlocking {
        val bytes = "catalog archive".toByteArray()
        val expected = sha256(bytes)
        val inlineRequest = request.copy(sha256 = expected)
        val resolver = Mockito.mock(ChecksumResolver::class.java)

        val outcome = RootFsArchiveDownloader(
            store = store,
            downloader = SuccessTransport(bytes),
            checksumResolver = resolver,
            hub = hub
        ).download(inlineRequest)

        assertTrue(outcome is RootFsDownloadHub.Outcome.Success)
        val record = store.readRecord(store.identityFor(inlineRequest))!!
        assertEquals(expected, record.expectedSha256)
        assertTrue("the catalog digest must count as verification", record.checksumVerified)
        Mockito.verifyNoInteractions(resolver)
    }

    @Test
    fun aMismatchedInlineCatalogDigestFailsTheTransfer() = runBlocking {
        val inlineRequest = request.copy(sha256 = "0".repeat(64))

        val outcome = downloaderWith(SuccessTransport("catalog archive".toByteArray()))
            .download(inlineRequest)

        assertTrue(outcome is RootFsDownloadHub.Outcome.Failure)
        assertTrue(
            (outcome as RootFsDownloadHub.Outcome.Failure).reason.contains("SHA-256")
        )
        assertEquals(
            RootFsArchiveState.FAILED,
            store.readRecord(store.identityFor(inlineRequest))?.state
        )
    }

    @Test
    fun aMalformedInlineCatalogDigestRefusesBeforeDownloading() = runBlocking {
        val transport = SuccessTransport("catalog archive".toByteArray())

        val outcome = downloaderWith(transport).download(request.copy(sha256 = "not-a-digest"))

        assertTrue(outcome is RootFsDownloadHub.Outcome.Failure)
        assertEquals("nothing may be downloaded without a usable digest", 0, transport.calls)
    }

    @Test
    fun anInlineDigestTakesPrecedenceOverASidecar() = runBlocking {
        val bytes = "catalog archive".toByteArray()
        val inlineRequest = request.copy(
            checksumUrl = "https://example.test/SHA256SUMS",
            checksumFormat = ChecksumFormat.MULTI_HASH_LIST,
            sha256 = sha256(bytes)
        )
        val resolver = Mockito.mock(ChecksumResolver::class.java)

        val outcome = RootFsArchiveDownloader(
            store = store,
            downloader = SuccessTransport(bytes),
            checksumResolver = resolver,
            hub = hub
        ).download(inlineRequest)

        assertTrue(outcome is RootFsDownloadHub.Outcome.Success)
        Mockito.verifyNoInteractions(resolver)
    }

    @Test
    fun aCachedArchiveIsReusedOnlyForTheSameCatalogDigest() = runBlocking {
        val bytes = "catalog archive".toByteArray()
        commitVerified(bytes)
        val transport = SuccessTransport("other bytes".toByteArray())

        val outcome = downloaderWith(transport).download(request.copy(sha256 = sha256(bytes)))

        assertTrue(outcome is RootFsDownloadHub.Outcome.Success)
        assertTrue("matching digest must still reuse", (outcome as RootFsDownloadHub.Outcome.Success).reused)
        assertEquals("reuse must not touch the network", 0, transport.calls)
    }

    @Test
    fun aChangedCatalogDigestInvalidatesTheCachedArchive() = runBlocking {
        commitVerified("old archive".toByteArray())
        val fresh = "new archive".toByteArray()
        val transport = SuccessTransport(fresh)

        val outcome = downloaderWith(transport).download(request.copy(sha256 = sha256(fresh)))

        assertTrue(outcome is RootFsDownloadHub.Outcome.Success)
        outcome as RootFsDownloadHub.Outcome.Success
        assertFalse("a digest change must not inherit old validation", outcome.reused)
        assertEquals("new archive", outcome.file.readText())
        assertEquals(1, transport.calls)
    }

    @Test
    fun aMalformedCatalogDigestIsRefusedEvenWithACachedArchive() = runBlocking {
        commitVerified("old archive".toByteArray())
        val transport = SuccessTransport("old archive".toByteArray())

        val outcome = downloaderWith(transport).download(request.copy(sha256 = "not-a-digest"))

        assertTrue(outcome is RootFsDownloadHub.Outcome.Failure)
        assertEquals("a cached archive must not mask a malformed digest", 0, transport.calls)
    }

    @Test
    fun aCatalogSizeMismatchFailsEvenWhenTheDigestMatches() = runBlocking {
        val bytes = "catalog archive".toByteArray()
        // Digest matches the bytes the transport produced, so only the size
        // rule can reject this — exactly the case the catalog size exists for.
        val sizedRequest = request.copy(
            sha256 = sha256(bytes),
            expectedSizeBytes = bytes.size.toLong() + 1
        )

        val outcome = downloaderWith(SuccessTransport(bytes)).download(sizedRequest)

        val failure = outcome as? RootFsDownloadHub.Outcome.Failure
        assertNotNull(failure)
        assertTrue(failure!!.reason, failure.reason.contains("catalog"))
        assertEquals(
            RootFsArchiveState.FAILED,
            store.readRecord(store.identityFor(sizedRequest))?.state
        )
        assertFalse(
            "a wrong-size archive must not stay as resumable bytes",
            store.activeFile(store.identityFor(sizedRequest)).exists()
        )
    }

    @Test
    fun aCachedArchiveOfTheWrongCatalogSizeIsNotReused() = runBlocking {
        val bytes = "old archive".toByteArray()
        commitVerified(bytes)
        val transport = SuccessTransport(bytes)

        val outcome = downloaderWith(transport)
            .download(request.copy(sha256 = sha256(bytes), expectedSizeBytes = bytes.size + 5L))

        assertTrue(outcome is RootFsDownloadHub.Outcome.Failure)
        assertEquals("a size mismatch must not be served from cache", 1, transport.calls)
    }

    @Test
    fun theCatalogSizeIsPersistedAsTheTransferTotal() {
        val sized = request.copy(expectedSizeBytes = 36_888_720L)
        val record = store.begin(sized)
        assertEquals(36_888_720L, record.expectedBytes)
    }

    private fun commitVerified(
        bytes: ByteArray,
        expected: String = sha256(bytes)
    ): String {
        val identity = store.identityFor(request)
        store.begin(request)
        val active = store.activeFile(identity)
        active.writeBytes(bytes)
        store.commit(
            identity = identity,
            activeFile = active,
            sha256 = sha256(bytes),
            expectedSha256 = expected,
            totalBytes = bytes.size.toLong()
        )
        return identity
    }
}
