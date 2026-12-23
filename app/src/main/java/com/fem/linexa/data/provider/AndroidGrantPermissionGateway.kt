package com.fem.linexa.data.provider

import android.content.Context
import android.content.Intent
import android.net.Uri
import com.fem.linexa.domain.workspace.grants.GrantPermissionGateway
import com.fem.linexa.domain.workspace.grants.GrantPermissionState
import com.fem.linexa.domain.workspace.grants.ProviderAvailability
import com.fem.linexa.domain.workspace.grants.TreeIdentity
import com.fem.linexa.domain.workspace.grants.TreeUriParseResult
import com.fem.linexa.domain.workspace.grants.TreeUriParser
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Persists and verifies the read+write tree grant.
 *
 * `takePersistableUriPermission` is only the request; the result is always
 * re-read from [android.content.ContentResolver.getPersistedUriPermissions].
 * A provider that only offers read, or that silently drops the grant, is
 * reported as [GrantPermissionState.PERSIST_FAILED] rather than accepted for
 * the session.
 */
@Singleton
class AndroidGrantPermissionGateway @Inject constructor(
    @ApplicationContext context: Context,
    private val availability: ProviderAvailability
) : GrantPermissionGateway {

    private val resolver = context.contentResolver

    override suspend fun acquire(
        identity: TreeIdentity,
        treeUri: String
    ): GrantPermissionState = withContext(Dispatchers.IO) {
        val parsed = when (val result = TreeUriParser.parse(treeUri)) {
            is TreeUriParseResult.Valid -> result
            is TreeUriParseResult.Invalid -> return@withContext GrantPermissionState.MALFORMED_URI
        }
        if (parsed.identity != identity) {
            return@withContext GrantPermissionState.MALFORMED_URI
        }
        if (!availability.isAvailable(identity.authority)) {
            return@withContext GrantPermissionState.PROVIDER_UNAVAILABLE
        }

        val uri = Uri.parse(parsed.canonicalUri)
        try {
            resolver.takePersistableUriPermission(uri, PERSISTED_FLAGS)
        } catch (_: SecurityException) {
            return@withContext GrantPermissionState.PERSIST_FAILED
        } catch (_: Exception) {
            return@withContext GrantPermissionState.PERSIST_FAILED
        }

        when (persistedState(uri, identity.authority)) {
            GrantPermissionState.GRANTED -> GrantPermissionState.GRANTED
            GrantPermissionState.PROVIDER_UNAVAILABLE ->
                GrantPermissionState.PROVIDER_UNAVAILABLE
            else -> GrantPermissionState.PERSIST_FAILED
        }
    }

    override suspend fun verify(treeUri: String): GrantPermissionState =
        withContext(Dispatchers.IO) {
            val parsed = when (val result = TreeUriParser.parse(treeUri)) {
                is TreeUriParseResult.Valid -> result
                is TreeUriParseResult.Invalid -> return@withContext GrantPermissionState.MALFORMED_URI
            }
            persistedState(Uri.parse(parsed.canonicalUri), parsed.identity.authority)
        }

    override suspend fun release(treeUri: String): Boolean = withContext(Dispatchers.IO) {
        val parsed = when (val result = TreeUriParser.parse(treeUri)) {
            is TreeUriParseResult.Valid -> result
            is TreeUriParseResult.Invalid -> return@withContext false
        }
        val uri = Uri.parse(parsed.canonicalUri)
        try {
            resolver.releasePersistableUriPermission(uri, PERSISTED_FLAGS)
        } catch (_: SecurityException) {
            // Nothing persisted, or the provider already lost the grant.
        } catch (_: Exception) {
            // Best effort; the verification below is the real answer.
        }
        persistedState(uri, parsed.identity.authority) != GrantPermissionState.GRANTED
    }

    private suspend fun persistedState(
        uri: Uri,
        authority: String
    ): GrantPermissionState {
        if (!availability.isAvailable(authority)) {
            return GrantPermissionState.PROVIDER_UNAVAILABLE
        }
        val granted = resolver.persistedUriPermissions.any { permission ->
            permission.uri == uri &&
                permission.isReadPermission &&
                permission.isWritePermission
        }
        return if (granted) GrantPermissionState.GRANTED else GrantPermissionState.DENIED
    }

    private companion object {
        const val PERSISTED_FLAGS =
            Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
    }
}
