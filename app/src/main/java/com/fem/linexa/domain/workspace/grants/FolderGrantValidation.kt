package com.fem.linexa.domain.workspace.grants

import java.nio.charset.StandardCharsets
import java.util.UUID

/** Stable, path-free validation codes. */
enum class GrantValidationCode {
    TOO_MANY_GRANTS,
    DUPLICATE_GRANT_ID,
    DUPLICATE_TREE,
    DUPLICATE_GUEST_SLUG,
    INVALID_GRANT_ID,
    INVALID_TREE_URI,
    INVALID_TREE_AUTHORITY,
    INVALID_TREE_DOCUMENT_ID,
    TREE_IDENTITY_MISMATCH,
    OWN_PROVIDER_FORBIDDEN,
    INVALID_DISPLAY_NAME,
    INVALID_GUEST_SLUG,
    INVALID_ERROR_CODE,
    NEGATIVE_COUNTER,
    NEGATIVE_TIMESTAMP
}

/** The field a validation failure refers to; never carries a value. */
enum class GrantField {
    ID,
    TREE_URI,
    TREE_AUTHORITY,
    TREE_DOCUMENT_ID,
    DISPLAY_NAME,
    GUEST_SLUG,
    CREATED_AT,
    LAST_VERIFIED_AT,
    LAST_PULL_AT,
    LAST_PUSH_AT,
    STATE,
    LAST_ERROR_CODE,
    MIRROR_BYTES,
    PENDING_CHANGE_COUNT,
    CONFLICT_COUNT
}

data class GrantValidationFailure(
    val code: GrantValidationCode,
    val field: GrantField? = null,
    val index: Int? = null
)

sealed interface GrantValidationResult {
    data object Valid : GrantValidationResult
    data class Invalid(val failure: GrantValidationFailure) : GrantValidationResult
}

/**
 * Pure structural validation for one record and for the persisted block.
 *
 * The overlap/duplicate-**tree** check across workspaces is separate
 * ([GrantOverlapPolicy]); this validator covers the invariants that can be
 * decided from the record itself plus its own workspace list.
 */
object FolderGrantValidator {

    private val UUID_PATTERN = Regex(
        "^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$"
    )
    private val SLUG_PATTERN = Regex("^[a-z0-9][a-z0-9-]{0,47}$")
    private val ERROR_CODE_PATTERN = Regex("^[A-Z][A-Z0-9_]{0,63}$")

    fun validateRecord(
        grant: FolderGrant,
        forbiddenAuthorities: Set<String> = emptySet()
    ): GrantValidationResult {
        if (!UUID_PATTERN.matches(grant.id)) {
            return invalid(GrantValidationCode.INVALID_GRANT_ID, GrantField.ID)
        }

        val parsed = when (val result = TreeUriParser.parse(grant.treeUri)) {
            is TreeUriParseResult.Valid -> result
            is TreeUriParseResult.Invalid -> {
                return invalid(GrantValidationCode.INVALID_TREE_URI, GrantField.TREE_URI)
            }
        }

        if (grant.treeAuthority.isBlank()) {
            return invalid(GrantValidationCode.INVALID_TREE_AUTHORITY, GrantField.TREE_AUTHORITY)
        }
        if (grant.treeDocumentId.isBlank()) {
            return invalid(GrantValidationCode.INVALID_TREE_DOCUMENT_ID, GrantField.TREE_DOCUMENT_ID)
        }
        if (grant.treeAuthority != parsed.identity.authority ||
            grant.treeDocumentId != parsed.identity.documentId
        ) {
            return invalid(GrantValidationCode.TREE_IDENTITY_MISMATCH, GrantField.TREE_URI)
        }
        if (forbiddenAuthorities.any { it.equals(grant.treeAuthority, ignoreCase = true) }) {
            return invalid(GrantValidationCode.OWN_PROVIDER_FORBIDDEN, GrantField.TREE_AUTHORITY)
        }

        if (!validDisplayName(grant.displayName)) {
            return invalid(GrantValidationCode.INVALID_DISPLAY_NAME, GrantField.DISPLAY_NAME)
        }
        if (!SLUG_PATTERN.matches(grant.guestSlug)) {
            return invalid(GrantValidationCode.INVALID_GUEST_SLUG, GrantField.GUEST_SLUG)
        }

        grant.lastErrorCode?.let { code ->
            if (!ERROR_CODE_PATTERN.matches(code)) {
                return invalid(GrantValidationCode.INVALID_ERROR_CODE, GrantField.LAST_ERROR_CODE)
            }
        }

        if (grant.createdAtEpochMs < 0) {
            return invalid(GrantValidationCode.NEGATIVE_TIMESTAMP, GrantField.CREATED_AT)
        }
        if (grant.lastVerifiedAtEpochMs != null && grant.lastVerifiedAtEpochMs < 0) {
            return invalid(GrantValidationCode.NEGATIVE_TIMESTAMP, GrantField.LAST_VERIFIED_AT)
        }
        if (grant.lastPullAtEpochMs != null && grant.lastPullAtEpochMs < 0) {
            return invalid(GrantValidationCode.NEGATIVE_TIMESTAMP, GrantField.LAST_PULL_AT)
        }
        if (grant.lastPushAtEpochMs != null && grant.lastPushAtEpochMs < 0) {
            return invalid(GrantValidationCode.NEGATIVE_TIMESTAMP, GrantField.LAST_PUSH_AT)
        }

        if (grant.mirrorBytes < 0) {
            return invalid(GrantValidationCode.NEGATIVE_COUNTER, GrantField.MIRROR_BYTES)
        }
        if (grant.pendingChangeCount < 0) {
            return invalid(GrantValidationCode.NEGATIVE_COUNTER, GrantField.PENDING_CHANGE_COUNT)
        }
        if (grant.conflictCount < 0) {
            return invalid(GrantValidationCode.NEGATIVE_COUNTER, GrantField.CONFLICT_COUNT)
        }

        return GrantValidationResult.Valid
    }

    /**
     * Validates a complete workspace block. This is intentionally all-or-
     * nothing: a block with one bad record is rejected as a whole, so a
     * partially decoded grant can never be treated as effective.
     */
    fun validateCollection(
        grants: List<FolderGrant>,
        forbiddenAuthorities: Set<String> = emptySet()
    ): GrantValidationResult {
        if (grants.size > GrantLimits.MAX_GRANTS_PER_WORKSPACE) {
            return invalid(GrantValidationCode.TOO_MANY_GRANTS)
        }

        val ids = HashSet<String>(grants.size)
        val identities = HashSet<TreeIdentity>(grants.size)
        val slugs = HashSet<String>(grants.size)

        for ((index, grant) in grants.withIndex()) {
            when (val result = validateRecord(grant, forbiddenAuthorities)) {
                is GrantValidationResult.Invalid -> {
                    return result.copy(failure = result.failure.copy(index = index))
                }
                GrantValidationResult.Valid -> Unit
            }
            if (!ids.add(grant.id)) {
                return invalid(GrantValidationCode.DUPLICATE_GRANT_ID, GrantField.ID, index)
            }
            if (!identities.add(grant.identity)) {
                return invalid(GrantValidationCode.DUPLICATE_TREE, GrantField.TREE_URI, index)
            }
            if (!slugs.add(grant.guestSlug)) {
                return invalid(GrantValidationCode.DUPLICATE_GUEST_SLUG, GrantField.GUEST_SLUG, index)
            }
        }

        return GrantValidationResult.Valid
    }

    /** Creates a canonical UUID, or null for a non-canonical string. */
    fun canonicalUuidOrNull(value: String): String? = try {
        UUID.fromString(value).toString().takeIf { it.equals(value, ignoreCase = true) }
    } catch (_: IllegalArgumentException) {
        null
    }

    private fun validDisplayName(value: String): Boolean {
        if (value.isBlank() || value != value.trim()) return false
        if (value == "." || value == "..") return false
        if (value.any { it.isISOControl() || it == '/' || it == '\\' }) return false
        return value.toByteArray(StandardCharsets.UTF_8).size <= GrantLimits.MAX_DISPLAY_NAME_BYTES
    }

    private fun invalid(
        code: GrantValidationCode,
        field: GrantField? = null,
        index: Int? = null
    ): GrantValidationResult.Invalid =
        GrantValidationResult.Invalid(GrantValidationFailure(code, field, index))
}
