package com.fem.linexa.ui.screens.workspace

import androidx.annotation.StringRes
import com.fem.linexa.R
import com.fem.linexa.domain.workspace.access.AccessDiagnosticCode
import com.fem.linexa.service.runtime.policy.LaunchDiagnosticCode

/** One parsed launch-policy health entry; the bind index is optional. */
data class LaunchDiagnosticRef(
    val code: LaunchDiagnosticCode,
    val bindIndex: Int? = null
)

/**
 *  publishes launch-policy diagnostics as stable code names (plus a
 * bind index), never prose and never a host path. This parser turns that
 * health detail back into typed references; anything unrecognised is dropped
 * rather than shown raw.
 */
fun parseLaunchPolicyDetail(detail: String?): List<LaunchDiagnosticRef> {
    if (detail.isNullOrBlank()) return emptyList()
    return detail.split(',')
        .mapNotNull { raw ->
            val entry = raw.trim()
            if (entry.isEmpty()) return@mapNotNull null
            val name = entry.substringBefore('#')
            val code = LaunchDiagnosticCode.entries.firstOrNull { it.name == name }
                ?: return@mapNotNull null
            val index = entry.substringAfter('#', missingDelimiterValue = "")
                .toIntOrNull()
            LaunchDiagnosticRef(code = code, bindIndex = index)
        }
        .distinct()
}

/**
 * Localized explanation for a launch-policy code. The mapping is exhaustive so
 * a new code cannot silently render as a blank row.
 */
@StringRes
fun launchDiagnosticMessageRes(code: LaunchDiagnosticCode): Int = when (code) {
    LaunchDiagnosticCode.POLICY_RESOLUTION_FAILED ->
        R.string.workspace_permissions_diag_policy_failed
    LaunchDiagnosticCode.ACCESS_POLICY_DIAGNOSTIC ->
        R.string.workspace_permissions_diag_access_policy
    LaunchDiagnosticCode.CAPABILITY_DECISION_MISSING ->
        R.string.workspace_permissions_diag_capability_missing
    LaunchDiagnosticCode.SHARED_STORAGE_DISABLED ->
        R.string.workspace_permissions_diag_storage_off
    LaunchDiagnosticCode.SHARED_STORAGE_UNSUPPORTED ->
        R.string.workspace_permissions_diag_storage_unsupported
    LaunchDiagnosticCode.GPU_DISABLED ->
        R.string.workspace_permissions_diag_gpu_off
    LaunchDiagnosticCode.GPU_UNSUPPORTED ->
        R.string.workspace_permissions_diag_gpu_unsupported
    LaunchDiagnosticCode.BIND_DENIED_BY_PROFILE ->
        R.string.workspace_permissions_diag_bind_profile
    LaunchDiagnosticCode.BIND_DENIED_UNSUPPORTED ->
        R.string.workspace_permissions_diag_bind_unsupported
    LaunchDiagnosticCode.BIND_SOURCE_EMPTY,
    LaunchDiagnosticCode.BIND_SOURCE_NOT_ABSOLUTE,
    LaunchDiagnosticCode.BIND_SOURCE_INVALID ->
        R.string.workspace_permissions_diag_bind_source_invalid
    LaunchDiagnosticCode.BIND_SOURCE_TRAVERSAL ->
        R.string.workspace_permissions_diag_bind_traversal
    LaunchDiagnosticCode.BIND_SOURCE_MISSING ->
        R.string.workspace_permissions_diag_bind_missing
    LaunchDiagnosticCode.BIND_SOURCE_SPECIAL_FILE ->
        R.string.workspace_permissions_diag_bind_special
    LaunchDiagnosticCode.BIND_SOURCE_CREDENTIAL ->
        R.string.workspace_permissions_diag_bind_credential
    LaunchDiagnosticCode.BIND_SOURCE_APP_PRIVATE ->
        R.string.workspace_permissions_diag_bind_private
    LaunchDiagnosticCode.BIND_SOURCE_OTHER_WORKSPACE ->
        R.string.workspace_permissions_diag_bind_other_workspace
    LaunchDiagnosticCode.BIND_SOURCE_DENIED_ROOT ->
        R.string.workspace_permissions_diag_bind_denied_root
    LaunchDiagnosticCode.BIND_SOURCE_OUTSIDE_ALLOWED_ROOT ->
        R.string.workspace_permissions_diag_bind_outside_root
    LaunchDiagnosticCode.BIND_SOURCE_ALLOWLIST_UNAVAILABLE ->
        R.string.workspace_permissions_diag_bind_allowlist_unavailable
    LaunchDiagnosticCode.BIND_SOURCE_SYMLINK_ESCAPE ->
        R.string.workspace_permissions_diag_bind_symlink_escape
    LaunchDiagnosticCode.BIND_GUEST_INVALID ->
        R.string.workspace_permissions_diag_guest_invalid
    LaunchDiagnosticCode.BIND_GUEST_RESERVED ->
        R.string.workspace_permissions_diag_guest_reserved
    LaunchDiagnosticCode.BIND_DUPLICATE_GUEST ->
        R.string.workspace_permissions_diag_duplicate_guest
}

/** Localized explanation for an access-codec diagnostic. */
@StringRes
fun accessDiagnosticMessageRes(code: AccessDiagnosticCode): Int = when (code) {
    AccessDiagnosticCode.UNKNOWN_PROFILE ->
        R.string.workspace_permissions_access_unknown_profile
    AccessDiagnosticCode.UNSUPPORTED_SCHEMA ->
        R.string.workspace_permissions_access_unsupported_schema
    AccessDiagnosticCode.PROFILE_WITHOUT_SCHEMA ->
        R.string.workspace_permissions_access_profile_without_schema
    AccessDiagnosticCode.UNKNOWN_FEATURE_OVERRIDE ->
        R.string.workspace_permissions_access_unknown_override
    AccessDiagnosticCode.LEGACY_OVERRIDES_INFERRED ->
        R.string.workspace_permissions_access_legacy_inferred
}
