package com.fem.linexa.service.rootfs.integrity

import java.security.MessageDigest
import java.time.Instant
import kotlinx.serialization.SerializationException
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive

/**
 * Canonical JSON codec for [RootfsManifest] and [ManifestAnchor].
 *
 * ## Determinism
 *
 * Every collection in the model has a documented sort order, and [encode]
 * canonicalizes before serializing. Decoding a stored manifest and re-encoding
 * it must produce the exact stored bytes; [RootfsIntegrityVerifier] treats a
 * mismatch as `MANIFEST_INVALID` (`NON_CANONICAL`). That catches hand-edited
 * field order, duplicate entries, and whitespace drift as well as accidental
 * corruption.
 *
 * ## Size and parse limits
 *
 * A manifest is metadata, not an archive. [MAX_MANIFEST_BYTES] bounds the read
 * so a malicious or corrupted file cannot exhaust memory before the structure
 * checks run. Unknown fields are rejected: a manifest from a newer schema must
 * be rejected as unsupported, not silently interpreted.
 */
object RootfsManifestCodec {

    const val MAX_MANIFEST_BYTES: Long = 16L * 1024L * 1024L

    private val json = Json {
        prettyPrint = true
        encodeDefaults = true
        ignoreUnknownKeys = false
        isLenient = false
        allowSpecialFloatingPointValues = false
    }

    private val policyJson = Json {
        prettyPrint = false
        encodeDefaults = true
        ignoreUnknownKeys = false
        isLenient = false
    }

    sealed interface DecodeResult {
        data class Valid(val manifest: RootfsManifest) : DecodeResult
        data class Unsupported(val schemaVersion: Int, val reason: String) : DecodeResult
        data class Invalid(val reason: String) : DecodeResult
    }

    fun encode(manifest: RootfsManifest): ByteArray {
        val text = json.encodeToString(RootfsManifest.serializer(), manifest.canonicalized())
        return (text + "\n").toByteArray(Charsets.UTF_8)
    }

    fun decode(bytes: ByteArray): DecodeResult {
        if (bytes.size.toLong() > MAX_MANIFEST_BYTES) {
            return DecodeResult.Invalid("manifest exceeds the $MAX_MANIFEST_BYTES-byte limit")
        }
        val text = try {
            String(bytes, Charsets.UTF_8)
        } catch (_: Exception) {
            return DecodeResult.Invalid("manifest is not valid UTF-8")
        }
        val root = try {
            Json.parseToJsonElement(text) as? JsonObject
        } catch (e: SerializationException) {
            return DecodeResult.Invalid("manifest is not valid JSON: ${e.message}")
        } catch (e: Exception) {
            return DecodeResult.Invalid("manifest is not valid JSON: ${e.message}")
        } ?: return DecodeResult.Invalid("manifest root is not a JSON object")

        val schema = root["schema"]?.jsonPrimitive?.contentOrNull
        if (schema != RootfsManifest.SCHEMA) {
            return DecodeResult.Invalid("unexpected manifest schema '$schema'")
        }
        val version = root["schemaVersion"]?.jsonPrimitive?.intOrNull
            ?: return DecodeResult.Invalid("manifest schemaVersion is missing or not an integer")
        if (version > RootfsManifest.SCHEMA_VERSION) {
            return DecodeResult.Unsupported(
                version,
                "manifest schema version $version is newer than the supported version " +
                    RootfsManifest.SCHEMA_VERSION
            )
        }
        if (version < 1) {
            return DecodeResult.Invalid("manifest schema version $version is not supported")
        }

        val manifest = try {
            json.decodeFromString(RootfsManifest.serializer(), text)
        } catch (e: Exception) {
            return DecodeResult.Invalid("manifest does not match schema v$version: ${e.message}")
        }
        val structural = validateStructure(manifest)
        if (structural != null) return DecodeResult.Invalid(structural)
        return DecodeResult.Valid(manifest)
    }

    fun encodeAnchor(anchor: ManifestAnchor): ByteArray {
        val text = json.encodeToString(ManifestAnchor.serializer(), anchor)
        return (text + "\n").toByteArray(Charsets.UTF_8)
    }

    fun decodeAnchor(bytes: ByteArray): ManifestAnchor? = try {
        if (bytes.size.toLong() > 1024L * 1024L) {
            null
        } else {
            val anchor = json.decodeFromString(
                ManifestAnchor.serializer(),
                String(bytes, Charsets.UTF_8)
            )
            anchor.takeIf {
                it.schema == ManifestAnchor.SCHEMA &&
                    it.schemaVersion == ManifestAnchor.SCHEMA_VERSION &&
                    isSafeWorkspaceId(it.workspaceId) &&
                    isSafeGenerationId(it.generationId) &&
                    it.manifestSha256.matches(Regex("[0-9a-f]{64}")) &&
                    it.manifestSize >= 0L &&
                    runCatching { Instant.parse(it.createdAt) }.isSuccess
            }
        }
    } catch (_: Exception) {
        null
    }

    fun encodePolicy(policy: OwnershipPolicy): ByteArray =
        policyJson.encodeToString(OwnershipPolicy.serializer(), policy.canonicalized())
            .toByteArray(Charsets.UTF_8)

    fun policySha256(policy: OwnershipPolicy): String = sha256(encodePolicy(policy))

    fun sha256(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.toHex()
    }

    fun sha256Hex(value: String): String = sha256(value.toByteArray(Charsets.UTF_8))

    /** True when [text] is a safe, guest-relative path for a manifest entry. */
    fun isSafeRelativePath(path: String): Boolean {
        if (path.isEmpty() || path.startsWith('/') || path.endsWith('/')) return false
        if (path.indexOf('\u0000') >= 0 || path.indexOf('\\') >= 0) return false
        val parts = path.split('/')
        return parts.isNotEmpty() && parts.none { it.isEmpty() || it == "." || it == ".." }
    }

    fun isSafeWorkspaceId(value: String): Boolean =
        value.isNotEmpty() &&
            value.length <= 128 &&
            value.none { it == '/' || it == '\\' || it == '\u0000' } &&
            value != "." &&
            value != ".."

    fun isSafeGenerationId(value: String): Boolean =
        value.matches(Regex("[A-Za-z0-9._-]{1,128}"))

    private fun validateStructure(manifest: RootfsManifest): String? {
        if (manifest.schema != RootfsManifest.SCHEMA) return "schema mismatch"
        if (manifest.schemaVersion != RootfsManifest.SCHEMA_VERSION) {
            return "schemaVersion mismatch"
        }
        if (!isSafeWorkspaceId(manifest.workspaceId)) return "workspaceId is not safe"
        if (!isSafeGenerationId(manifest.generationId)) return "generationId is not safe"
        if (manifest.manifestId.isBlank()) return "manifestId is blank"
        if (manifest.createdBy.isBlank()) return "createdBy is blank"
        if (manifest.manifestAlgorithm != RootfsManifest.HASH_ALGORITHM) {
            return "unsupported manifest algorithm '${manifest.manifestAlgorithm}'"
        }
        if (runCatching { Instant.parse(manifest.createdAt) }.isFailure) {
            return "createdAt is not an ISO-8601 instant"
        }
        if (manifest.baseline.entryCount != manifest.baseline.entries.size) {
            return "baseline.entryCount does not match the entry list"
        }
        if (manifest.validation.coverageComplete != manifest.baseline.coverageComplete) {
            return "validation.coverageComplete disagrees with the baseline"
        }
        if (manifest.validation.ownershipPolicySha256 !=
            policySha256(manifest.ownershipPolicy)
        ) {
            return "ownershipPolicySha256 does not match the policy"
        }

        if (manifest.baseline.totalHashedBytes < 0L) {
            return "baseline.totalHashedBytes is negative"
        }
        if (!manifest.validation.ownershipPolicySha256.matches(Regex("[0-9a-f]{64}"))) {
            return "validation.ownershipPolicySha256 is not SHA-256 hex"
        }
        val seen = HashSet<String>(manifest.baseline.entries.size)
        manifest.baseline.entries.forEach { entry ->
            if (!isSafeRelativePath(entry.path)) {
                return "entry path '${entry.path}' is not a safe relative path"
            }
            if (!seen.add(entry.path)) return "duplicate entry path '${entry.path}'"
            if (entry.mode != null && !entry.mode.matches(Regex("[0-7]{3,4}"))) {
                return "entry '${entry.path}' has an invalid mode '${entry.mode}'"
            }
            if (entry.size != null && entry.size < 0L) {
                return "entry '${entry.path}' has a negative size"
            }
            if (entry.sha256 != null && !entry.sha256.matches(Regex("[0-9a-f]{64}"))) {
                return "entry '${entry.path}' has a non-SHA-256 digest"
            }
            if (entry.linkTarget != null && entry.linkTarget.indexOf('\u0000') >= 0) {
                return "entry '${entry.path}' has a NUL in its link target"
            }
            if (entry.hardLinkGroup != null &&
                !entry.hardLinkGroup.matches(Regex("[A-Za-z0-9._-]{1,64}"))
            ) {
                return "entry '${entry.path}' has an invalid hard-link group"
            }
            when (entry.type) {
                EntryType.SYMLINK -> {
                    if (entry.linkTarget == null) return "symlink '${entry.path}' has no target"
                    if (entry.sha256 != null || entry.contentHashed) {
                        return "symlink '${entry.path}' must not carry a content hash"
                    }
                }
                EntryType.HARD_LINK -> {
                    if (entry.hardLinkGroup == null) {
                        return "hard link '${entry.path}' has no group"
                    }
                    if (entry.contentHashed && entry.sha256 == null) {
                        return "hard link '${entry.path}' is marked hashed without a digest"
                    }
                }
                EntryType.FILE -> {
                    if (entry.contentHashed && entry.sha256 == null) {
                        return "file '${entry.path}' is marked hashed without a digest"
                    }
                }
                EntryType.SPECIAL -> {
                    if (entry.specialKind == null) {
                        return "special file '${entry.path}' has no kind"
                    }
                }
                EntryType.DIRECTORY -> Unit
            }
        }
        manifest.baseline.exclusions.forEach { exclusion ->
            if (!isSafeRelativePath(exclusion.path)) {
                return "exclusion path '${exclusion.path}' is not a safe relative path"
            }
        }
        val policyLists = listOf(
            manifest.ownershipPolicy.linexaManagedPaths,
            manifest.ownershipPolicy.closedManagedDirectories,
            manifest.ownershipPolicy.userDataRoots,
            manifest.ownershipPolicy.mutableRuntimeRoots,
            manifest.ownershipPolicy.excludedRoots,
            manifest.ownershipPolicy.criticalSystemPaths
        )
        policyLists.forEach { list ->
            list.forEach { path ->
                if (!isSafeRelativePath(path)) {
                    return "ownership policy contains unsafe path '$path'"
                }
            }
        }
        return null
    }

    private fun ByteArray.toHex(): String = joinToString("") { byte ->
        "%02x".format(byte.toInt() and 0xff)
    }
}
