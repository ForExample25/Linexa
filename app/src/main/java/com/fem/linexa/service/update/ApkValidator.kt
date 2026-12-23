package com.fem.linexa.service.update

import android.content.Context
import android.content.pm.PackageManager
import com.fem.linexa.domain.update.AppVersionComparator
import com.fem.linexa.domain.update.GithubRelease
import com.fem.linexa.domain.update.GithubReleaseAsset
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Reads the identity of an APK FILE before it is ever offered for install —
 * an interface because `PackageManager.getPackageArchiveInfo` is a platform
 * call the JVM tests must fake.
 */
interface ApkMetadataReader {
    /** The APK's package identity, or null when the file is not a readable APK. */
    fun read(apkFile: File): ApkMetadata?
}

/** The slice of `PackageInfo`/`ApplicationInfo` the validator reasons about. */
data class ApkMetadata(
    val packageName: String,
    val versionCode: Long,
    val versionName: String?,
    val minSdk: Int,
    val targetSdk: Int,
    /**
     * SHA-256 of every signing certificate in the archive's current signer set,
     * lowercase hex. Empty when the archive carries no readable signer — which the
     * validator treats as unverifiable, never as trusted.
     */
    val signerSha256: List<String> = emptyList()
)

/**
 * A plain-JVM Android implementation — `getPackageArchiveInfo` parses the
 * archive's manifest off the file, no install required. API 28's
 * `versionCode` is the 64-bit `versionCodeCompat` view, and
 * `GET_SIGNING_CERTIFICATES` returns the APK Signing Block's signers.
 */
@Singleton
class AndroidApkMetadataReader @Inject constructor(
    @ApplicationContext private val context: Context
) : ApkMetadataReader {

    override fun read(apkFile: File): ApkMetadata? = runCatching {
        val info = context.packageManager.getPackageArchiveInfo(
            apkFile.absolutePath,
            PackageManager.GET_SIGNING_CERTIFICATES
        ) ?: return null
        val app = info.applicationInfo ?: return null
        val signers = info.signingInfo
            ?.apkContentsSigners
            ?.mapNotNull { signature -> signature.toByteArray().sha256Hex() }
            .orEmpty()
        ApkMetadata(
            packageName = info.packageName,
            versionCode = info.longVersionCode,
            versionName = info.versionName,
            minSdk = app.minSdkVersion,
            targetSdk = app.targetSdkVersion,
            signerSha256 = signers
        )
    }.getOrNull()

    private fun ByteArray.sha256Hex(): String =
        MessageDigest.getInstance("SHA-256")
            .digest(this)
            .joinToString(separator = "") { byte -> "%02x".format(byte.toInt() and 0xff) }
}

/**
 * Validates a downloaded APK BEFORE installation is offered. Each rule fails
 * closed, in order:
 *
 *   1. The release asset metadata must declare a positive byte size AND a
 *      well-formed 64-hex SHA-256 digest. Missing metadata is not "skip the
 *      check": it is a verification failure.
 *   2. The file must parse as an APK at all.
 *   3. It must be THIS application's package (`com.fem.linexa`) — a foreign
 *      APK is never offered, whatever it claims to be.
 *   4. Its signing certificate must be the published Linexa release identity.
 *      A checksum proves the bytes; this proves the publisher. Android would
 *      reject a mismatch anyway, but doing it here produces a clear failure
 *      instead of a late platform error.
 *   5. It must run on this device (`minSdkVersion` vs the OS level).
 *   6. Its length and recomputed SHA-256 must match the release asset's
 *      declared size and digest.
 *   7. Its version must be the release's version: exact equality with the
 *      release body's `linexa-version-code` marker when present, otherwise
 *      [AppVersionComparator.isSame] between the release tag and the APK's
 *      `versionName`.
 *   8. It must not be a downgrade (`versionCode` < the installed code) —
 *      Android's installer would refuse it; better to say so first.
 *
 * An archive with no readable signer, a file whose bytes cannot be read, or a
 * release that declares no digest/size also fails closed: "could not verify"
 * is never "verified".
 */
class ApkValidator(
    private val metadataReader: ApkMetadataReader,
    private val appPackageName: String,
    private val deviceSdk: Int,
    private val expectedSignerSha256: Set<String>
) {

    fun validate(
        apkFile: File,
        release: GithubRelease,
        asset: GithubReleaseAsset?,
        installedVersionCode: Long?
    ): ApkValidationResult {
        val expectedSize = asset?.sizeBytes?.takeIf { it > 0L }
            ?: return ApkValidationResult.Invalid(ValidationKind.MISSING_SIZE)
        val expectedDigest = ApkDigest.normalizeSha256Hex(asset.sha256Hex)
            ?: return ApkValidationResult.Invalid(ValidationKind.MISSING_DIGEST)

        val metadata = metadataReader.read(apkFile)
            ?: return ApkValidationResult.Invalid(ValidationKind.UNREADABLE)

        if (metadata.packageName != appPackageName) {
            return ApkValidationResult.Invalid(ValidationKind.WRONG_PACKAGE)
        }
        if (metadata.signerSha256.isEmpty() ||
            metadata.signerSha256.none { it.lowercase() in expectedSignerSha256 }
        ) {
            return ApkValidationResult.Invalid(ValidationKind.WRONG_SIGNATURE)
        }
        if (metadata.minSdk > deviceSdk) {
            return ApkValidationResult.Invalid(ValidationKind.DEVICE_TOO_OLD)
        }
        if (apkFile.length() != expectedSize) {
            return ApkValidationResult.Invalid(ValidationKind.SIZE_MISMATCH)
        }
        val actualDigest = ApkDigest.sha256Hex(apkFile)
            ?: return ApkValidationResult.Invalid(ValidationKind.UNREADABLE)
        if (actualDigest != expectedDigest) {
            return ApkValidationResult.Invalid(ValidationKind.DIGEST_MISMATCH)
        }
        if (!matchesReleaseVersion(release, metadata)) {
            return ApkValidationResult.Invalid(ValidationKind.VERSION_MISMATCH)
        }
        if (installedVersionCode != null && metadata.versionCode < installedVersionCode) {
            return ApkValidationResult.Invalid(ValidationKind.VERSION_DOWNGRADE)
        }
        return ApkValidationResult.Valid(metadata)
    }

    private fun matchesReleaseVersion(release: GithubRelease, metadata: ApkMetadata): Boolean {
        val declaredVersionCode = release.declaredVersionCode
        if (declaredVersionCode != null) {
            return metadata.versionCode == declaredVersionCode.toLong()
        }
        val versionName = metadata.versionName?.trim().orEmpty()
        if (!AppVersionComparator.isParseable(release.tagName) ||
            !AppVersionComparator.isParseable(versionName)
        ) {
            return false
        }
        return AppVersionComparator.isSame(release.tagName, versionName)
    }

    sealed interface ApkValidationResult {
        data class Valid(val metadata: ApkMetadata) : ApkValidationResult
        data class Invalid(val kind: ValidationKind) : ApkValidationResult
    }

    enum class ValidationKind {
        MISSING_SIZE,
        MISSING_DIGEST,
        UNREADABLE,
        WRONG_PACKAGE,
        WRONG_SIGNATURE,
        DEVICE_TOO_OLD,
        SIZE_MISMATCH,
        DIGEST_MISMATCH,
        VERSION_MISMATCH,
        VERSION_DOWNGRADE
    }
}
