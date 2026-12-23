package com.fem.linexa.service.update

import com.fem.linexa.domain.update.GithubReleaseAsset
import com.fem.linexa.service.distro.DownloadResult
import com.fem.linexa.service.distro.HttpDistroDownloader
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Downloads the selected release APK into the app's private updates folder.
 *
 * The heavy lifting is the project's own resumable
 * [HttpDistroDownloader] (Range+If-Range resume, SHA-256 of the streamed
 * bytes, connection-close detection) — this layer adds the checks that are
 * specific to a security-sensitive INSTALLABLE file:
 *
 *   * the asset must declare a positive size AND a well-formed 64-hex
 *     SHA-256 digest BEFORE any bytes are fetched (missing metadata fails
 *     closed instead of skipping verification);
 *   * the downloaded length must match the asset's declared size;
 *   * the downloaded content's SHA-256 must match the declared digest.
 *
 * Any precheck failure removes a stale file and performs no network request.
 * A mismatch after download DELETES the file before returning: a failed
 * verification never leaves an installable-looking artifact behind.
 */
interface ApkUpdateDownloader {

    /**
     * Download [asset] to [destination], reporting progress in bytes.
     * Success is returned only for a complete, size- and digest-verified
     * file.
     */
    suspend fun download(
        asset: GithubReleaseAsset,
        destination: File,
        onProgress: suspend (bytesDownloaded: Long, totalBytes: Long?) -> Unit
    ): Outcome

    sealed interface Outcome {
        data class Success(val file: File, val sha256: String?) : Outcome
        data class Failure(val kind: FailureKind, val detail: String? = null) : Outcome
    }

    enum class FailureKind {
        /** Network/server trouble — retry is meaningful. */
        NETWORK,

        /** Storage trouble (mkdirs/write failed). */
        DISK,

        /** Length or digest mismatch — the file was deleted. */
        VERIFY,

        /** The release asset URL is not a trusted Linexa GitHub download URL. */
        UNTRUSTED
    }
}

@Singleton
class HttpApkUpdateDownloader @Inject constructor(
    private val downloader: HttpDistroDownloader
) : ApkUpdateDownloader {

    /**
     * The URL trust rule applied before any bytes are fetched.
     *
     * A reassignable property rather than a constructor parameter because Hilt
     * constructs the production instance with only the downloader, while the
     * JVM tests exercise the size/digest layer against a localhost server. The
     * production value is never changed at runtime; the dedicated
     * `untrustedUrl` test covers the default rule.
     */
    internal var assetUrlPolicy: (String) -> Boolean = UpdateServerConfig::isTrustedAssetUrl

    override suspend fun download(
        asset: GithubReleaseAsset,
        destination: File,
        onProgress: suspend (Long, Long?) -> Unit
    ): ApkUpdateDownloader.Outcome {
        if (!assetUrlPolicy(asset.downloadUrl)) {
            return ApkUpdateDownloader.Outcome.Failure(
                ApkUpdateDownloader.FailureKind.UNTRUSTED,
                "Release asset URL is not a trusted ${UpdateServerConfig.REPO_OWNER}/" +
                    "${UpdateServerConfig.REPO_NAME} GitHub download URL"
            )
        }
        val expectedSize = asset.sizeBytes?.takeIf { it > 0L }
        if (expectedSize == null) {
            destination.delete()
            return ApkUpdateDownloader.Outcome.Failure(
                ApkUpdateDownloader.FailureKind.VERIFY,
                "Release asset has no positive declared size (${asset.sizeBytes})"
            )
        }
        val expectedDigest = ApkDigest.normalizeSha256Hex(asset.sha256Hex)
        if (expectedDigest == null) {
            destination.delete()
            return ApkUpdateDownloader.Outcome.Failure(
                ApkUpdateDownloader.FailureKind.VERIFY,
                "Release asset has no valid SHA-256 digest"
            )
        }
        val result = downloader.download(asset.downloadUrl, destination, onProgress)
        return when (result) {
            is DownloadResult.Failure ->
                ApkUpdateDownloader.Outcome.Failure(
                    ApkUpdateDownloader.FailureKind.NETWORK,
                    result.reason
                )
            is DownloadResult.Success -> {
                if (destination.length() != expectedSize) {
                    destination.delete()
                    return ApkUpdateDownloader.Outcome.Failure(
                        ApkUpdateDownloader.FailureKind.VERIFY,
                        "Downloaded ${destination.length()} bytes, release declared $expectedSize"
                    )
                }
                if (!result.sha256.equals(expectedDigest, ignoreCase = true)) {
                    destination.delete()
                    return ApkUpdateDownloader.Outcome.Failure(
                        ApkUpdateDownloader.FailureKind.VERIFY,
                        "SHA-256 of the download does not match the release digest"
                    )
                }
                ApkUpdateDownloader.Outcome.Success(destination, result.sha256)
            }
        }
    }
}
