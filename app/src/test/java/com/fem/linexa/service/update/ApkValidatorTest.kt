package com.fem.linexa.service.update

import com.fem.linexa.domain.update.GithubRelease
import com.fem.linexa.domain.update.GithubReleaseAsset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.MessageDigest

/**
 * The pre-install identity gate. Each test names one rule and proves it fails
 * closed — a bad APK must never reach Android's installer with a "verified" label.
 */
class ApkValidatorTest {

    @get:Rule
    val temp = TemporaryFolder()

    private val expectedSigner = ReleaseSigningIdentity.SHA256
    private val sampleBytes = ByteArray(16) { 7 }
    private val sampleDigest = sha256(sampleBytes)

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256")
            .digest(bytes)
            .joinToString("") { "%02x".format(it) }

    private fun apkMetadata(
        packageName: String = "com.fem.linexa",
        versionCode: Long = 1002,
        versionName: String? = "0.2.0",
        minSdk: Int = 28,
        signerSha256: List<String> = listOf(expectedSigner)
    ) = ApkMetadata(
        packageName = packageName,
        versionCode = versionCode,
        versionName = versionName,
        minSdk = minSdk,
        targetSdk = 34,
        signerSha256 = signerSha256
    )

    private fun apkRelease(
        tag: String = "v0.2.0",
        declaredVersionCode: Int? = null
    ) = GithubRelease(tagName = tag, declaredVersionCode = declaredVersionCode)

    private fun apkAsset(
        sizeBytes: Long? = sampleBytes.size.toLong(),
        sha256Hex: String? = sampleDigest
    ) = GithubReleaseAsset(
        name = "app-release.apk",
        downloadUrl = "https://github.com/ForExample25/Linexa/releases/download/v0.2.0/app-release.apk",
        sizeBytes = sizeBytes,
        sha256Hex = sha256Hex
    )

    private fun validator(metadata: ApkMetadata?) = ApkValidator(
        metadataReader = object : ApkMetadataReader {
            override fun read(apkFile: File): ApkMetadata? = metadata
        },
        appPackageName = "com.fem.linexa",
        deviceSdk = 36,
        expectedSignerSha256 = ReleaseSigningIdentity.ACCEPTED_SHA256
    )

    private fun apk(bytes: ByteArray = sampleBytes): File =
        temp.newFile().apply { writeBytes(bytes) }

    private fun validate(
        metadata: ApkMetadata? = apkMetadata(),
        file: File = apk(),
        release: GithubRelease = apkRelease(),
        asset: GithubReleaseAsset? = apkAsset(),
        installedVersionCode: Long? = 1001
    ) = validator(metadata).validate(file, release, asset, installedVersionCode)

    private fun assertInvalid(expected: ApkValidator.ValidationKind, result: ApkValidator.ApkValidationResult) {
        assertEquals(expected, (result as ApkValidator.ApkValidationResult.Invalid).kind)
    }

    @Test
    fun aMatchingPackageVersionSizeDigestAndSignerIsValid() {
        val result = validate()
        assertTrue(result is ApkValidator.ApkValidationResult.Valid)
    }

    @Test
    fun anUnreadableArchiveIsRejected() {
        assertInvalid(ApkValidator.ValidationKind.UNREADABLE, validate(metadata = null))
    }

    @Test
    fun aMissingAssetMetadataIsRejected() {
        assertInvalid(ApkValidator.ValidationKind.MISSING_SIZE, validate(asset = null))
    }

    @Test
    fun aMissingDigestIsRejected() {
        assertInvalid(
            ApkValidator.ValidationKind.MISSING_DIGEST,
            validate(asset = apkAsset(sha256Hex = null))
        )
    }

    @Test
    fun aMalformedDigestIsRejected() {
        assertInvalid(
            ApkValidator.ValidationKind.MISSING_DIGEST,
            validate(asset = apkAsset(sha256Hex = "not-a-sha256"))
        )
        assertInvalid(
            ApkValidator.ValidationKind.MISSING_DIGEST,
            validate(asset = apkAsset(sha256Hex = "a".repeat(63)))
        )
    }

    @Test
    fun aMissingDeclaredSizeIsRejected() {
        assertInvalid(
            ApkValidator.ValidationKind.MISSING_SIZE,
            validate(asset = apkAsset(sizeBytes = null))
        )
    }

    @Test
    fun aNonPositiveDeclaredSizeIsRejected() {
        assertInvalid(
            ApkValidator.ValidationKind.MISSING_SIZE,
            validate(asset = apkAsset(sizeBytes = 0L))
        )
    }

    @Test
    fun aForeignPackageIsRejectedBeforeAnythingElse() {
        assertInvalid(
            ApkValidator.ValidationKind.WRONG_PACKAGE,
            validate(metadata = apkMetadata(packageName = "com.other.app"))
        )
    }

    @Test
    fun anArchiveWithNoReadableSignerFailsClosed() {
        assertInvalid(
            ApkValidator.ValidationKind.WRONG_SIGNATURE,
            validate(metadata = apkMetadata(signerSha256 = emptyList()))
        )
    }

    @Test
    fun aDifferentSigningCertificateIsRejected() {
        assertInvalid(
            ApkValidator.ValidationKind.WRONG_SIGNATURE,
            validate(metadata = apkMetadata(signerSha256 = listOf("00".repeat(32))))
        )
    }

    @Test
    fun theExpectedCertificateComparisonIsCaseInsensitive() {
        val result = validate(metadata = apkMetadata(signerSha256 = listOf(expectedSigner.uppercase())))
        assertTrue(result is ApkValidator.ApkValidationResult.Valid)
    }

    @Test
    fun anApkForANewerAndroidIsRejectedBeforeInstall() {
        assertInvalid(
            ApkValidator.ValidationKind.DEVICE_TOO_OLD,
            validate(metadata = apkMetadata(minSdk = 37))
        )
    }

    @Test
    fun aDeclaredSizeMismatchIsRejected() {
        assertInvalid(
            ApkValidator.ValidationKind.SIZE_MISMATCH,
            validate(asset = apkAsset(sizeBytes = sampleBytes.size + 1L))
        )
    }

    @Test
    fun aDigestMismatchIsRejected() {
        assertInvalid(
            ApkValidator.ValidationKind.DIGEST_MISMATCH,
            validate(asset = apkAsset(sha256Hex = "00".repeat(32)))
        )
    }

    @Test
    fun aDigestWithUpperCaseHexIsAccepted() {
        val result = validate(asset = apkAsset(sha256Hex = sampleDigest.uppercase()))
        assertTrue(result is ApkValidator.ApkValidationResult.Valid)
    }

    @Test
    fun aReleaseDeclaredVersionCodeMustMatchTheApk() {
        assertInvalid(
            ApkValidator.ValidationKind.VERSION_MISMATCH,
            validate(release = apkRelease(tag = "v0.2.0", declaredVersionCode = 1003))
        )
    }

    @Test
    fun aReleaseDeclaredVersionCodeIsAuthoritativeOverTheTagSpelling() {
        val result = validate(release = apkRelease(tag = "Linexa 2.0.0", declaredVersionCode = 1002))
        assertTrue(result is ApkValidator.ApkValidationResult.Valid)
    }

    @Test
    fun aReleaseTagMustMatchTheApkVersionNameWhenNoCodeIsDeclared() {
        assertInvalid(
            ApkValidator.ValidationKind.VERSION_MISMATCH,
            validate(release = apkRelease(tag = "v0.3.0"))
        )
    }

    @Test
    fun aMissingVersionNameIsRejectedWhenNoCodeIsDeclared() {
        assertInvalid(
            ApkValidator.ValidationKind.VERSION_MISMATCH,
            validate(metadata = apkMetadata(versionName = null))
        )
    }

    @Test
    fun anUnparseableReleaseTagIsRejected() {
        assertInvalid(
            ApkValidator.ValidationKind.VERSION_MISMATCH,
            validate(release = apkRelease(tag = "nightly"))
        )
    }

    @Test
    fun aDowngradeIsRejected() {
        assertInvalid(
            ApkValidator.ValidationKind.VERSION_DOWNGRADE,
            validate(
                metadata = apkMetadata(versionCode = 1001, versionName = "0.1.0"),
                release = apkRelease(tag = "v0.1.0", declaredVersionCode = 1001),
                installedVersionCode = 1002
            )
        )
    }

    @Test
    fun anEqualVersionCodeIsAllowed() {
        // Android permits reinstalling the same code; the updater may legitimately
        // repair a corrupted download of the running release.
        val result = validate(installedVersionCode = 1002)
        assertTrue(result is ApkValidator.ApkValidationResult.Valid)
    }
}
