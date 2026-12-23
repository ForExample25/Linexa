package com.fem.linexa.domain.workspace.grants

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** Stable codec diagnostics. They never contain the raw JSON or a URI. */
enum class GrantCodecCode {
    MALFORMED_JSON,
    UNSUPPORTED_VERSION,
    INVALID_PAYLOAD,
    TOO_LARGE,
    TOO_MANY_GRANTS,
    DUPLICATE_GRANT_ID,
    DUPLICATE_TREE,
    DUPLICATE_GUEST_SLUG,
    INVALID_RECORD
}

data class GrantCodecDiagnostic(
    val code: GrantCodecCode,
    val index: Int? = null,
    val detail: String? = null
)

data class GrantDecodeResult(
    val grants: List<FolderGrant>,
    val diagnostics: List<GrantCodecDiagnostic>
) {
    val isValid: Boolean get() = diagnostics.isEmpty()
}

sealed interface GrantEncodeResult {
    data class Encoded(val json: String) : GrantEncodeResult
    data class Rejected(val diagnostic: GrantCodecDiagnostic) : GrantEncodeResult
}

/**
 * Versioned, total, fail-safe JSON codec for
 * `WorkspaceMetadata.attributes[linexa.storage.grants.v1]`.
 *
 * Rules:
 *  - absent/blank → empty list, no diagnostic;
 *  - malformed/unknown version/over-limit/duplicate → **empty list** plus one
 *    typed diagnostic; never a crash and never a partial effective grant;
 *  - unknown fields are ignored for forward compatibility;
 *  - the raw JSON is never logged or embedded in a diagnostic.
 *
 * The persisted form is a JSON array for v1. The decoder also accepts a
 * `{ "version": 1, "grants": [...] }` envelope so a future schema can be
 * rejected explicitly instead of being misread as an old array.
 */
object FolderGrantCodec {

    const val KEY_GRANTS: String = "linexa.storage.grants.v1"
    const val SCHEMA_VERSION: Int = 1

    /**
     * The 8-grant cap keeps the normal payload a few kilobytes. This larger
     * ceiling exists so a hostile or corrupted attribute cannot make the app
     * parse an unbounded string.
     */
    private const val MAX_ENCODED_BYTES = 128 * 1024

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = true
        isLenient = false
    }

    fun decode(
        raw: String?,
        forbiddenAuthorities: Set<String> = emptySet()
    ): GrantDecodeResult {
        if (raw.isNullOrBlank()) {
            return GrantDecodeResult(emptyList(), emptyList())
        }
        if (raw.toByteArray(Charsets.UTF_8).size > MAX_ENCODED_BYTES) {
            return rejected(GrantCodecCode.TOO_LARGE)
        }

        val grants = try {
            when (raw.trimStart().first()) {
                '[' -> json.decodeFromString<List<FolderGrant>>(raw)
                '{' -> {
                    val envelope = json.decodeFromString<GrantEnvelope>(raw)
                    if (envelope.version != SCHEMA_VERSION) {
                        return rejected(GrantCodecCode.UNSUPPORTED_VERSION)
                    }
                    envelope.grants ?: return rejected(GrantCodecCode.INVALID_PAYLOAD)
                }
                else -> return rejected(GrantCodecCode.INVALID_PAYLOAD)
            }
        } catch (_: Exception) {
            return rejected(GrantCodecCode.MALFORMED_JSON)
        }

        return when (val validation = FolderGrantValidator.validateCollection(grants, forbiddenAuthorities)) {
            GrantValidationResult.Valid -> GrantDecodeResult(grants, emptyList())
            is GrantValidationResult.Invalid -> {
                val failure = validation.failure
                rejected(
                    code = failure.code.toCodecCode(),
                    index = failure.index,
                    detail = failure.field?.name
                )
            }
        }
    }

    fun decodeAttributes(
        attributes: Map<String, String>,
        forbiddenAuthorities: Set<String> = emptySet()
    ): GrantDecodeResult =
        decode(attributes[KEY_GRANTS], forbiddenAuthorities)

    fun encode(grants: List<FolderGrant>): GrantEncodeResult {
        when (val validation = FolderGrantValidator.validateCollection(grants)) {
            GrantValidationResult.Valid -> Unit
            is GrantValidationResult.Invalid -> {
                val failure = validation.failure
                return GrantEncodeResult.Rejected(
                    GrantCodecDiagnostic(
                        code = failure.code.toCodecCode(),
                        index = failure.index,
                        detail = failure.field?.name
                    )
                )
            }
        }

        val encoded = try {
            json.encodeToString(grants)
        } catch (_: Exception) {
            return GrantEncodeResult.Rejected(GrantCodecDiagnostic(GrantCodecCode.INVALID_PAYLOAD))
        }
        if (encoded.toByteArray(Charsets.UTF_8).size > MAX_ENCODED_BYTES) {
            return GrantEncodeResult.Rejected(GrantCodecDiagnostic(GrantCodecCode.TOO_LARGE))
        }
        return GrantEncodeResult.Encoded(encoded)
    }

    private fun rejected(
        code: GrantCodecCode,
        index: Int? = null,
        detail: String? = null
    ): GrantDecodeResult =
        GrantDecodeResult(emptyList(), listOf(GrantCodecDiagnostic(code, index, detail)))

    private fun GrantValidationCode.toCodecCode(): GrantCodecCode = when (this) {
        GrantValidationCode.TOO_MANY_GRANTS -> GrantCodecCode.TOO_MANY_GRANTS
        GrantValidationCode.DUPLICATE_GRANT_ID -> GrantCodecCode.DUPLICATE_GRANT_ID
        GrantValidationCode.DUPLICATE_TREE -> GrantCodecCode.DUPLICATE_TREE
        GrantValidationCode.DUPLICATE_GUEST_SLUG -> GrantCodecCode.DUPLICATE_GUEST_SLUG
        else -> GrantCodecCode.INVALID_RECORD
    }

    @Serializable
    private data class GrantEnvelope(
        val version: Int = SCHEMA_VERSION,
        val grants: List<FolderGrant>? = null
    )
}
