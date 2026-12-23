package com.fem.linexa.service.distro

import com.fem.linexa.core.logging.Logger
import com.fem.linexa.domain.distro.ChecksumFormat
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/**
 * The one download-and-validate implementation for catalog RootFS archives.
 *
 * Both callers share it:
 *  - [DownloadService], as a foreground-service transfer (the install flow);
 *  - [DownloadService]'s existing workspace-retry pipeline.
 *
 * It owns the durable store, not a workspace: bytes land in
 * `filesDir/rootfs-downloads/active`, a validated archive is moved to
 * `completed`, and the metadata record carries the source identity,
 * checksum, size, and state. [HttpDistroDownloader] still owns HTTP Range /
 * If-Range resume semantics; this class never deletes resumable partial bytes
 * on an ordinary failure.
 */
@Singleton
class RootFsArchiveDownloader @Inject constructor(
    private val store: RootFsDownloadStore,
    private val downloader: DistroDownloader,
    private val checksumResolver: ChecksumResolver,
    private val hub: RootFsDownloadHub
) {

    suspend fun download(
        request: RootFsArchiveRequest,
        force: Boolean = false,
        onProgress: suspend (Long, Long?) -> Unit = { _, _ -> }
    ): RootFsDownloadHub.Outcome {
        val identity = store.identityFor(request)

        // The catalog digest and size are known before any network work, so a
        // malformed value must fail even when a previously validated archive
        // happens to be on disk. Otherwise a corrupted catalog could fall back
        // to reuse.
        val inlineSha256 = request.sha256?.trim()?.takeIf { it.isNotEmpty() }
        if (inlineSha256 != null && !ChecksumResolver.isSha256Hex(inlineSha256)) {
            val reason = "Catalog supplied a malformed SHA-256 for ${request.displayName} — " +
                "refusing to install an unverified download"
            Logger.w(TAG, reason)
            store.markState(identity, RootFsArchiveState.FAILED, reason)
            val outcome = RootFsDownloadHub.Outcome.Failure(reason)
            hub.complete(identity, outcome)
            return outcome
        }
        val expectedSize = request.expectedSizeBytes?.takeIf { it > 0L }

        if (!force) {
            store.findReady(identity)?.let { record ->
                // Reuse is only valid for the exact digest the file was
                // verified against. A catalog that republishes different bytes
                // at the same URL must not inherit yesterday's validation.
                val digestMatches = record.isVerifiedFor(inlineSha256)
                if (!digestMatches) {
                    Logger.w(
                        TAG,
                        "Cached archive $identity was verified against a different digest " +
                            "— downloading again"
                    )
                    return@let
                }
                val file = store.completedFileFor(record)
                if (file != null) {
                    // A catalog size is as authoritative as its digest: a file
                    // of another size is not the artifact being requested.
                    if (expectedSize != null && file.length() != expectedSize) {
                        Logger.w(
                            TAG,
                            "Cached archive $identity is ${file.length()} bytes but the catalog " +
                                "publishes $expectedSize — downloading again"
                        )
                        return@let
                    }
                    Logger.i(TAG, "Reusing validated RootFS archive $identity at ${file.absolutePath}")
                    if (record.state != RootFsArchiveState.READY_TO_INSTALL &&
                        record.state != RootFsArchiveState.COMPLETED
                    ) {
                        // The artifact is usable again after a failed fresh
                        // transfer; reflect that instead of leaving FAILED on
                        // a file that just passed validation.
                        store.markState(identity, RootFsArchiveState.READY_TO_INSTALL)
                    }
                    val outcome = RootFsDownloadHub.Outcome.Success(
                        file = file,
                        sha256 = record.actualSha256.orEmpty(),
                        expectedSha256 = record.expectedSha256.takeIf { record.checksumVerified },
                        reused = true
                    )
                    hub.publish(identity, transfer(identity, RootFsArchiveState.READY_TO_INSTALL, record.completedBytes ?: record.bytesDownloaded, record.expectedBytes))
                    hub.complete(identity, outcome)
                    return outcome
                }
            }
        }

        val record = store.begin(request)
        hub.publish(
            identity,
            transfer(identity, RootFsArchiveState.DOWNLOADING, record.bytesDownloaded, record.expectedBytes)
        )

        val declaresChecksum = inlineSha256 != null || (
            request.checksumUrl != null &&
                request.checksumFormat != ChecksumFormat.NONE
            )
        val expectedSha256 = inlineSha256 ?: if (declaresChecksum) {
            checksumResolver.resolve(
                request.checksumUrl,
                request.checksumFormat,
                request.checksumLookupName
            )
        } else {
            null
        }
        if (declaresChecksum && expectedSha256 == null) {
            val reason = "Could not fetch or parse the SHA-256 checksum for ${request.displayName} " +
                "(${request.checksumUrl}) — refusing to install an unverified download"
            Logger.w(TAG, reason)
            store.markState(identity, RootFsArchiveState.FAILED, reason)
            val outcome = RootFsDownloadHub.Outcome.Failure(reason)
            hub.complete(identity, outcome)
            return outcome
        }

        val active = store.activeFile(identity)
        var lastPersistedAt = 0L
        val result = try {
            downloader.download(request.downloadUrl, active) { downloaded, total ->
                val now = System.currentTimeMillis()
                if (now - lastPersistedAt >= PROGRESS_PERSIST_INTERVAL_MS || downloaded == total) {
                    lastPersistedAt = now
                    store.recordProgress(identity, downloaded, total)
                }
                hub.publish(
                    identity,
                    transfer(identity, RootFsArchiveState.DOWNLOADING, downloaded, total)
                )
                onProgress(downloaded, total)
            }
        } catch (e: CancellationException) {
            withContext(NonCancellable) {
                store.markState(identity, RootFsArchiveState.INTERRUPTED)
                // Publish the non-running state so a later install request does
                // not mistake a paused/aborted transfer for a live one and skip
                // the "use the archive already on disk" decision.
                hub.publish(
                    identity,
                    transfer(
                        identity,
                        RootFsArchiveState.INTERRUPTED,
                        active.length(),
                        store.readRecord(identity)?.expectedBytes
                    )
                )
            }
            throw e
        }

        return when (result) {
            is DownloadResult.Failure -> {
                val resumable = active.length() > 0L
                store.markState(
                    identity,
                    if (resumable) RootFsArchiveState.INTERRUPTED else RootFsArchiveState.FAILED,
                    result.reason
                )
                val outcome = RootFsDownloadHub.Outcome.Failure(result.reason)
                hub.complete(identity, outcome)
                outcome
            }
            is DownloadResult.Success -> {
                val actualSize = result.file.length()
                if (expectedSize != null && actualSize != expectedSize) {
                    // The bytes are not the artifact the catalog names. Drop
                    // the partial so a retry starts clean instead of trying to
                    // resume a file that can never validate.
                    val reason = "Downloaded archive is $actualSize bytes but the catalog " +
                        "publishes $expectedSize for ${request.displayName} — refusing to install it"
                    Logger.w(TAG, reason)
                    store.markState(identity, RootFsArchiveState.FAILED, reason)
                    store.discardActive(identity)
                    val outcome = RootFsDownloadHub.Outcome.Failure(reason)
                    hub.complete(identity, outcome)
                    return outcome
                }
                val committed = store.commit(
                    identity = identity,
                    activeFile = result.file,
                    sha256 = result.sha256,
                    expectedSha256 = expectedSha256,
                    totalBytes = active.length().takeIf { it > 0L }
                )
                if (committed == null) {
                    val reason = if (expectedSha256 != null) {
                        "Downloaded archive failed SHA-256 validation"
                    } else {
                        "Could not persist the downloaded RootFS archive"
                    }
                    val outcome = RootFsDownloadHub.Outcome.Failure(reason)
                    hub.complete(identity, outcome)
                    return outcome
                }
                val file = store.completedFileFor(committed)
                if (file == null) {
                    val outcome = RootFsDownloadHub.Outcome.Failure(
                        "Downloaded RootFS archive is missing after validation"
                    )
                    hub.complete(identity, outcome)
                    return outcome
                }
                val outcome = RootFsDownloadHub.Outcome.Success(
                    file = file,
                    sha256 = result.sha256,
                    expectedSha256 = if (committed.checksumVerified) committed.expectedSha256 else null,
                    reused = false
                )
                hub.publish(
                    identity,
                    transfer(identity, RootFsArchiveState.READY_TO_INSTALL, file.length(), file.length())
                )
                hub.complete(identity, outcome)
                outcome
            }
        }
    }

    private fun transfer(
        identity: String,
        state: RootFsArchiveState,
        done: Long,
        total: Long?
    ) = RootFsDownloadHub.Transfer(
        identity = identity,
        state = state,
        bytesDone = done,
        bytesTotal = total
    )

    companion object {
        private const val TAG = "RootFsArchiveDownloader"
        private const val PROGRESS_PERSIST_INTERVAL_MS = 2_000L
    }
}
